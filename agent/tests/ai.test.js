import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { buildTestApp, waitFor, approvalKey, fakeSystemd } from './helpers.js';

/**
 * A scripted OpenAI-compatible server on 127.0.0.1 (real HTTP + SSE streaming).
 * Each queued step is either {text} or {call:{name, arguments}} or {status, body}.
 */
function fakeLlm() {
  const script = [];
  const requests = [];
  const hanging = [];
  const server = http.createServer((req, res) => {
    let body = '';
    req.on('data', (c) => { body += c; });
    req.on('end', () => {
      const parsed = JSON.parse(body);
      requests.push({ headers: req.headers, body: parsed });
      const step = script.shift() ?? { text: 'Done.' };
      if (step.hang) { res.writeHead(200, { 'content-type': 'text/event-stream' }); res.write(': waiting\n\n'); hanging.push(res); return; }
      if (step.status) { res.writeHead(step.status, { 'content-type': 'application/json' }); return res.end(JSON.stringify(step.body ?? { error: { message: 'boom' } })); }
      res.writeHead(200, { 'content-type': 'text/event-stream' });
      const send = (o) => res.write(`data: ${JSON.stringify(o)}\n\n`);
      if (step.text) {
        for (const part of step.text.match(/.{1,7}/gs)) send({ choices: [{ index: 0, delta: { content: part } }] });
        send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 10, completion_tokens: 5 } });
      } else if (step.call) {
        const args = typeof step.call.arguments === 'string' ? step.call.arguments : JSON.stringify(step.call.arguments ?? {});
        send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, id: `call_${requests.length}`, type: 'function', function: { name: step.call.name, arguments: '' } }] } }] });
        for (const part of args.match(/.{1,5}/gs) ?? []) send({ choices: [{ index: 0, delta: { tool_calls: [{ index: 0, function: { arguments: part } }] } }] });
        send({ choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] });
      }
      res.write('data: [DONE]\n\n');
      res.end();
    });
  });
  return {
    script, requests,
    async start() { await new Promise((r) => server.listen(0, '127.0.0.1', r)); return `http://127.0.0.1:${server.address().port}/v1`; },
    stop: () => { for (const r of hanging) r.destroy(); server.closeAllConnections?.(); return new Promise((r) => server.close(r)); },
  };
}

describe('AI orchestrator', () => {
  let t; let llm; let owner; let systemd;
  before(async () => {
    llm = fakeLlm();
    const baseUrl = await llm.start();
    systemd = fakeSystemd();
    t = await buildTestApp({ systemd });
    t.ctx.settings.set('ai.provider', { kind: 'openai-compatible', baseUrl, model: 'test-model', temperature: 0, maxSteps: 6 });
    owner = await t.pair('owner');
  });
  after(async () => { await t.close(); await llm.stop(); });

  const newConversation = async () => (await t.app.inject({ method: 'POST', url: '/api/v1/ai/conversations', headers: owner.headers, payload: {} })).json().data;
  const send = (convId, content, headers = owner.headers) => t.app.inject({ method: 'POST', url: `/api/v1/ai/conversations/${convId}/messages`, headers, payload: { content } });
  const finished = (taskId) => waitFor(() => { const x = t.ctx.ai.getTask(taskId); return ['completed', 'failed', 'cancelled'].includes(x.status) && x; });

  it('reports status and exposes no shell/exec tool', async () => {
    const s = (await t.app.inject({ method: 'GET', url: '/api/v1/ai/status', headers: owner.headers })).json().data;
    assert.equal(s.providerConfigured, true);
    const tools = (await t.app.inject({ method: 'GET', url: '/api/v1/ai/tools', headers: owner.headers })).json().data;
    const names = tools.map((x) => x.name);
    assert.ok(names.includes('get_system_overview'));
    for (const n of names) assert.doesNotMatch(n, /shell|^exec_|command|approve|sudo|decide/);
    assert.ok(!names.includes('execute_command'));
  });

  it('runs a tool-calling turn with real telemetry and persists every step', async () => {
    const conv = await newConversation();
    llm.script.push({ call: { name: 'get_memory_stats', arguments: {} } }, { text: 'Observed: memory is fine.' });
    const before = llm.requests.length;
    const res = await send(conv.id, 'How much memory is free?');
    assert.equal(res.statusCode, 202);
    const task = await finished(res.json().data.id);
    assert.equal(task.status, 'completed', task.error);

    const reqs = llm.requests.slice(before);
    assert.equal(reqs.length, 2);
    assert.equal(reqs[0].body.model, 'test-model');
    assert.equal(reqs[0].body.messages[0].role, 'system');
    assert.match(reqs[0].body.messages[0].content, /cannot run shell commands/);
    assert.ok(reqs[0].body.tools.some((x) => x.function.name === 'get_memory_stats'));
    // Second call carries the tool result computed from the fake /proc/meminfo.
    const toolMsg = reqs[1].body.messages.find((m) => m.role === 'tool');
    assert.ok(toolMsg.tool_call_id);
    const result = JSON.parse(toolMsg.content);
    assert.equal(result.totalMb, Math.round(7998548 / 1024));

    const msgs = (await t.app.inject({ method: 'GET', url: `/api/v1/ai/conversations/${conv.id}/messages`, headers: owner.headers })).json().data;
    assert.deepEqual(msgs.map((m) => `${m.role}:${m.kind}`), ['user:text', 'assistant:tool_call', 'tool:tool_result', 'assistant:text']);
    assert.equal(msgs.at(-1).content, 'Observed: memory is fine.');
    assert.equal(task.toolExecutions.length, 1);
    assert.equal(task.toolExecutions[0].status, 'succeeded');
    const audit = t.db.prepare("SELECT * FROM audit_logs WHERE action = 'ai.tool.get_memory_stats'").get();
    assert.equal(audit.actor_type, 'ai');
    // Conversation title comes from the first message.
    assert.equal(t.ctx.ai.getConversation(conv.id).title, 'How much memory is free?');
  });

  it('rejects invalid tool arguments and unknown tools without executing anything', async () => {
    const conv = await newConversation();
    llm.script.push(
      { call: { name: 'get_process_list', arguments: { sort: 'cpu', limit: 9999, extra: 'x' } } },
      { call: { name: 'run_shell', arguments: { cmd: 'rm -rf /' } } },
      { call: { name: 'get_process_list', arguments: '{not json' } },
      { text: 'I could not do that.' },
    );
    const task = await finished((await send(conv.id, 'list processes')).json().data.id);
    assert.equal(task.status, 'completed');
    assert.deepEqual(task.toolExecutions.map((x) => x.status), ['rejected', 'rejected', 'rejected']);
    const toolResults = t.ctx.ai.messages(conv.id).filter((m) => m.role === 'tool').map((m) => JSON.parse(m.content));
    assert.equal(toolResults[0].code, 'INVALID_ARGUMENTS');
    assert.equal(toolResults[1].code, 'UNKNOWN_TOOL');
    assert.equal(toolResults[2].code, 'INVALID_ARGUMENTS');
  });

  it('approval tools only create pending approvals; a signed human approval executes the action', async () => {
    const reg = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: owner.headers, payload: { kind: 'systemd', ref: 'pipilot-demo.service', owner: 'pipilot', permissions: ['restart'], protected: false } });
    const serviceId = reg.json().data.id;
    const conv = await newConversation();
    llm.script.push({ call: { name: 'restart_service', arguments: { serviceId, reason: 'it is stuck' } } }, { text: 'Proposed: restart awaiting your approval.' });
    const task = await finished((await send(conv.id, 'restart the demo service')).json().data.id);
    assert.equal(task.status, 'completed');
    assert.equal(systemd.calls.filter((c) => c[0] === 'restart').length, 0, 'the AI must not restart anything by itself');

    const card = t.ctx.ai.messages(conv.id).find((m) => m.kind === 'approval');
    assert.ok(card, 'approval card message');
    const approvalId = card.metadata.approvalId;
    const a = (await t.app.inject({ method: 'GET', url: `/api/v1/approvals/${approvalId}`, headers: owner.headers })).json().data;
    assert.equal(a.status, 'pending');
    assert.equal(a.subject, 'service.action');
    assert.equal(a.requested_by, 'ai');

    // Without a registered key the decision is refused.
    const noKey = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${approvalId}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash } });
    assert.equal(noKey.statusCode, 403);

    const key = approvalKey();
    assert.equal((await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: key.publicKey } })).statusCode, 200);
    const okRes = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${approvalId}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(approvalId, a.plan_hash, 'approve') } });
    assert.equal(okRes.statusCode, 200, okRes.body);
    assert.equal(okRes.json().data.approval.status, 'consumed');
    assert.deepEqual(systemd.calls.filter((c) => c[0] === 'restart'), [['restart', 'pipilot-demo.service']]);

    // Single use.
    const again = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${approvalId}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(approvalId, a.plan_hash, 'approve') } });
    assert.equal(again.statusCode, 409);
  });

  it('the AI cannot request actions on protected services', async () => {
    const reg = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: owner.headers, payload: { kind: 'pm2', ref: 'unistick', owner: 'external' } });
    const conv = await newConversation();
    llm.script.push({ call: { name: 'restart_service', arguments: { serviceId: reg.json().data.id, reason: 'try it' } } }, { text: 'It is protected.' });
    const task = await finished((await send(conv.id, 'restart unistick')).json().data.id);
    assert.equal(task.toolExecutions[0].status, 'denied');
    assert.equal(t.db.prepare("SELECT COUNT(*) n FROM approvals WHERE summary LIKE '%unistick%'").get().n, 0);
  });

  it('provider errors fail the task visibly and the task can be retried', async () => {
    const conv = await newConversation();
    llm.script.push({ status: 500, body: { error: { message: 'upstream overloaded' } } });
    const task = await finished((await send(conv.id, 'hello')).json().data.id);
    assert.equal(task.status, 'failed');
    assert.match(task.error, /upstream overloaded/);
    assert.equal(t.ctx.ai.messages(conv.id).at(-1).kind, 'error');
    llm.script.push({ text: 'Hello again.' });
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/ai/tasks/${task.id}/retry`, headers: owner.headers });
    assert.equal(r.statusCode, 202);
    const t2 = await finished(r.json().data.id);
    assert.equal(t2.status, 'completed');
    assert.equal(t.ctx.ai.messages(conv.id).at(-1).content, 'Hello again.');
  });

  it('emergency stop blocks new turns; only an owner can clear it', async () => {
    const operator = await t.pair('operator');
    const conv = await newConversation();
    assert.equal((await t.app.inject({ method: 'POST', url: '/api/v1/ai/emergency-stop', headers: operator.headers, payload: { active: true } })).statusCode, 200);
    const blocked = await send(conv.id, 'anything');
    assert.equal(blocked.statusCode, 423);
    assert.equal(blocked.json().error.code, 'AI_STOPPED');
    assert.equal((await t.app.inject({ method: 'POST', url: '/api/v1/ai/emergency-stop', headers: operator.headers, payload: { active: false } })).statusCode, 403);
    assert.equal((await t.app.inject({ method: 'POST', url: '/api/v1/ai/emergency-stop', headers: owner.headers, payload: { active: false } })).statusCode, 200);
    llm.script.push({ text: 'ok' });
    assert.equal((await send(conv.id, 'anything')).statusCode, 202);
  });

  it('emergency stop aborts a task that is waiting on the provider', async () => {
    const conv = await newConversation();
    llm.script.push({ hang: true });
    const taskId = (await send(conv.id, 'long question')).json().data.id;
    await waitFor(() => t.ctx.ai.getTask(taskId).status === 'running');
    await waitFor(() => llm.requests.length && llm.requests.at(-1).body.messages.at(-1).content === 'long question');
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/ai/emergency-stop', headers: owner.headers, payload: { active: true } });
    assert.equal(r.json().data.cancelledTasks, 1);
    const task = await finished(taskId);
    assert.equal(task.status, 'cancelled');
    await t.app.inject({ method: 'POST', url: '/api/v1/ai/emergency-stop', headers: owner.headers, payload: { active: false } });
  });

  it('unconfigured provider → 503 while manual management keeps working', async () => {
    const prev = t.ctx.settings.get('ai.provider');
    t.ctx.settings.set('ai.provider', { ...prev, baseUrl: 'https://llm.example.com/v1' }); // no API key stored
    const conv = await newConversation();
    const r = await send(conv.id, 'hi');
    assert.equal(r.statusCode, 503);
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/system/overview', headers: owner.headers })).statusCode, 200);
    // Setting the key (write-only) makes it configured; the key is never returned.
    await t.app.inject({ method: 'PUT', url: '/api/v1/settings/secrets/llm-api-key', headers: owner.headers, payload: { value: 'sk-test-abcdefghijklmnop' } });
    const st = (await t.app.inject({ method: 'GET', url: '/api/v1/settings', headers: owner.headers }));
    assert.equal(st.json().data.secrets.llmApiKey.configured, true);
    assert.doesNotMatch(st.body, /sk-test/);
    t.ctx.settings.set('ai.provider', prev);
  });

  it('conversations are private to their device; viewers cannot use the AI', async () => {
    const conv = await newConversation();
    const operator = await t.pair('operator', 'other-phone');
    assert.equal((await t.app.inject({ method: 'GET', url: `/api/v1/ai/conversations/${conv.id}/messages`, headers: operator.headers })).statusCode, 403);
    const viewer = await t.pair('viewer');
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/ai/conversations', headers: viewer.headers })).statusCode, 403);
  });

  it('the API key is sent as a bearer token and never stored in the database', async () => {
    t.ctx.secrets.set('llm-api-key', 'sk-live-secretvalue-123456');
    const conv = await newConversation();
    llm.script.push({ text: 'hi' });
    await finished((await send(conv.id, 'hello')).json().data.id);
    assert.equal(llm.requests.at(-1).headers.authorization, 'Bearer sk-live-secretvalue-123456');
    const dump = JSON.stringify(t.db.prepare('SELECT * FROM app_settings').all()) + JSON.stringify(t.db.prepare('SELECT * FROM audit_logs').all()) + JSON.stringify(t.db.prepare('SELECT * FROM messages').all());
    assert.doesNotMatch(dump, /sk-live-secretvalue/);
    t.ctx.secrets.delete('llm-api-key');
  });
});
