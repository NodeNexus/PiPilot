import crypto from 'node:crypto';
import { AppError, conflict, notFound, unavailable } from '../utils/errors.js';
import { redactText } from '../security/redact.js';

const MAX_TOOL_RESULT = 12_000;

/**
 * AI turn orchestration. A user message creates an ai_task executed as a durable job:
 *   provider.chat → (tool calls → validate → authorise → execute with timeout → audit) → … → final answer.
 * The model only proposes tool calls; every call is validated by the agent.
 * Streams deltas and tool events on the `ai.stream` topic; everything is persisted so
 * the app can recover the conversation after reconnecting.
 */
export function createOrchestrator({ db, provider, router, tools, context, settings, hub, jobs, audit, logger, clock = () => Date.now() }) {
  const publish = (data) => hub.publish('ai.stream', data);

  function addMessage(conversationId, { role, kind = 'text', content = '', toolCallId = null, metadata = null }) {
    const id = crypto.randomUUID();
    const t = clock();
    db.prepare('INSERT INTO messages (id, conversation_id, role, kind, content, tool_call_id, metadata, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)')
      .run(id, conversationId, role, kind, content, toolCallId, metadata ? JSON.stringify(metadata) : null, t);
    db.prepare('UPDATE conversations SET updated_at = ? WHERE id = ?').run(t, conversationId);
    return { id, conversationId, role, kind, content, toolCallId, metadata, createdAt: t };
  }

  function status() {
    return {
      enabled: settings.get('ai.enabled'),
      emergencyStop: settings.get('ai.emergencyStop'),
      providerConfigured: router.isConfigured(),
      defaultModel: settings.get('ai.defaultModel'),
      models: router.view(),
      provider: (({ kind, baseUrl, model }) => ({ kind, baseUrl, model }))(settings.get('ai.provider')),
    };
  }

  function assertAvailable() {
    const s = status();
    if (s.emergencyStop) throw new AppError(423, 'AI_STOPPED', 'AI emergency stop is active');
    if (!s.enabled) throw new AppError(423, 'AI_DISABLED', 'AI assistant is disabled in settings');
    if (!s.providerConfigured) throw unavailable('AI provider is not configured (set the API key in Settings → AI). Manual management keeps working.');
  }

  // ---------- Conversations ----------
  function createConversation(principal, title = 'New conversation') {
    const id = crypto.randomUUID();
    const t = clock();
    db.prepare('INSERT INTO conversations (id, device_id, title, created_at, updated_at) VALUES (?, ?, ?, ?, ?)').run(id, principal.deviceId, title.slice(0, 120), t, t);
    return getConversation(id);
  }
  function getConversation(id) {
    const c = db.prepare('SELECT * FROM conversations WHERE id = ?').get(id);
    if (!c) throw notFound('Conversation not found');
    return c;
  }
  const listConversations = ({ limit = 50 } = {}) => db.prepare('SELECT * FROM conversations WHERE archived_at IS NULL ORDER BY updated_at DESC LIMIT ?').all(limit);
  const messages = (conversationId, { after = 0, limit = 500 } = {}) => db.prepare('SELECT * FROM messages WHERE conversation_id = ? AND created_at > ? ORDER BY created_at, rowid LIMIT ?').all(conversationId, after, limit)
    .map((m) => ({ ...m, metadata: m.metadata ? JSON.parse(m.metadata) : null }));
  const archive = (id) => db.prepare('UPDATE conversations SET archived_at = ? WHERE id = ?').run(clock(), id);

  // ---------- Tasks ----------
  function getTask(id) {
    const t = db.prepare('SELECT * FROM ai_tasks WHERE id = ?').get(id);
    if (!t) throw notFound('Task not found');
    const steps = db.prepare('SELECT * FROM task_steps WHERE task_id = ? ORDER BY seq').all(id).map((s) => ({ ...s, detail: s.detail ? JSON.parse(s.detail) : null }));
    const toolExecutions = db.prepare('SELECT id, tool_name, arguments, status, error, duration_ms, approval_id, created_at FROM tool_executions WHERE task_id = ? ORDER BY created_at').all(id)
      .map((x) => ({ ...x, arguments: x.arguments ? JSON.parse(x.arguments) : null }));
    return { ...t, input: t.input ? JSON.parse(t.input) : null, result: t.result ? JSON.parse(t.result) : null, steps, toolExecutions };
  }

  function startTurn(conversationId, content, principal, { idempotencyKey = null, model = null } = {}) {
    assertAvailable();
    if (model) router.candidates(model); // validates: unknown / unusable model is rejected before anything is queued
    getConversation(conversationId);
    const running = db.prepare("SELECT id FROM ai_tasks WHERE conversation_id = ? AND status IN ('queued','running')").get(conversationId);
    if (running) throw conflict('The assistant is still working on the previous message in this conversation');
    if (idempotencyKey) {
      const ex = db.prepare('SELECT id FROM ai_tasks WHERE idempotency_key = ?').get(idempotencyKey);
      if (ex) return getTask(ex.id);
    }
    const msg = addMessage(conversationId, { role: 'user', content });
    const first = db.prepare("SELECT COUNT(*) n FROM messages WHERE conversation_id = ? AND role = 'user'").get(conversationId).n === 1;
    if (first) db.prepare('UPDATE conversations SET title = ? WHERE id = ?').run(content.replace(/\s+/g, ' ').slice(0, 60), conversationId);
    return enqueueTask(conversationId, { messageId: msg.id, model }, principal, idempotencyKey);
  }

  function enqueueTask(conversationId, input, principal, idempotencyKey = null) {
    const id = crypto.randomUUID();
    const t = clock();
    db.prepare(`INSERT INTO ai_tasks (id, conversation_id, kind, status, idempotency_key, input, created_by, created_at, updated_at)
      VALUES (?, ?, 'chat', 'queued', ?, ?, ?, ?, ?)`).run(id, conversationId, idempotencyKey, JSON.stringify(input), principal?.deviceId ?? null, t, t);
    const job = jobs.enqueue({ kind: 'ai.respond', payload: { taskId: id }, idempotencyKey: `ai:${id}` });
    db.prepare('UPDATE ai_tasks SET job_id = ? WHERE id = ?').run(job.id, id);
    db.prepare('UPDATE conversations SET last_task_id = ? WHERE id = ?').run(id, conversationId);
    publish({ type: 'task', taskId: id, conversationId, status: 'queued' });
    return getTask(id);
  }

  function retry(taskId, principal) {
    assertAvailable();
    const t = getTask(taskId);
    if (!['failed', 'cancelled'].includes(t.status)) throw conflict(`Task is ${t.status}`);
    return enqueueTask(t.conversation_id, { retryOf: taskId, model: t.input?.model ?? null }, principal);
  }

  function cancel(taskId) {
    const t = getTask(taskId);
    if (!['queued', 'running'].includes(t.status)) return t;
    db.prepare('UPDATE ai_tasks SET cancel_requested = 1 WHERE id = ?').run(taskId);
    if (t.job_id) jobs.cancel(t.job_id);
    return getTask(taskId);
  }

  function setTask(id, fields) {
    const t = clock();
    db.prepare('UPDATE ai_tasks SET status = COALESCE(@status, status), result = COALESCE(@result, result), error = COALESCE(@error, error), updated_at = @t WHERE id = @id')
      .run({ id, t, status: fields.status ?? null, result: fields.result ? JSON.stringify(fields.result) : null, error: fields.error ?? null });
  }

  function addStep(taskId, name, status, detail) {
    const seq = db.prepare('SELECT COALESCE(MAX(seq),0)+1 n FROM task_steps WHERE task_id = ?').get(taskId).n;
    db.prepare('INSERT INTO task_steps (id, task_id, seq, name, status, detail, started_at, finished_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)')
      .run(crypto.randomUUID(), taskId, seq, name, status, detail ? JSON.stringify(detail) : null, clock(), clock());
  }

  async function executeTool(task, call, signal) {
    const started = clock();
    const execId = crypto.randomUUID();
    let status = 'succeeded';
    let result;
    let error = null;
    let argsForAudit = null;
    let toolMeta = null;
    try {
      const { tool, args } = tools.validate(call.name, call.arguments);
      argsForAudit = args;
      toolMeta = tool;
      publish({ type: 'tool', taskId: task.id, conversationId: task.conversation_id, callId: call.id, name: tool.name, kind: tool.kind, status: 'running', arguments: args });
      const ac = new AbortController();
      const onAbort = () => ac.abort(signal.reason);
      signal?.addEventListener('abort', onAbort, { once: true });
      const timer = setTimeout(() => ac.abort(new Error(`Tool ${tool.name} timed out after ${tool.timeoutMs} ms`)), tool.timeoutMs);
      try {
        result = await Promise.race([
          Promise.resolve(tool.handler(args, { taskId: task.id, signal: ac.signal })),
          new Promise((_, rej) => ac.signal.addEventListener('abort', () => rej(ac.signal.reason), { once: true })),
        ]);
      } finally {
        clearTimeout(timer);
        signal?.removeEventListener('abort', onAbort);
      }
    } catch (err) {
      status = err.code === 'INVALID_ARGUMENTS' || err.code === 'UNKNOWN_TOOL' ? 'rejected' : err.statusCode === 403 ? 'denied' : 'failed';
      error = err.message;
      result = { error: err.message, code: err.code ?? 'ERROR' };
    }
    const approvalId = result && typeof result === 'object' && result.approvalId ? result.approvalId : null;
    const duration = clock() - started;
    const redactedArgs = argsForAudit ? JSON.parse(redactText(JSON.stringify(argsForAudit))) : { raw: redactText(String(call.arguments).slice(0, 500)) };
    db.prepare(`INSERT INTO tool_executions (id, task_id, tool_name, arguments, status, result, error, approval_id, duration_ms, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`).run(execId, task.id, call.name, JSON.stringify(redactedArgs), status, JSON.stringify({ size: JSON.stringify(result ?? null).length }), error, approvalId, duration, started);
    audit.record({ actorType: 'ai', actorId: task.id, action: `ai.tool.${call.name}`, outcome: status === 'succeeded' ? 'success' : status === 'denied' ? 'denied' : 'failure', detail: { args: redactedArgs, error } });
    addStep(task.id, `tool:${call.name}`, status, { durationMs: duration, approvalId, error });
    publish({ type: 'tool', taskId: task.id, conversationId: task.conversation_id, callId: call.id, name: call.name, kind: toolMeta?.kind ?? null, status, error, approvalId, durationMs: duration });
    let text = redactText(JSON.stringify(result ?? null));
    if (text.length > MAX_TOOL_RESULT) text = `${text.slice(0, MAX_TOOL_RESULT)}…(truncated)`;
    return { text, status, approvalId, kind: toolMeta?.kind ?? null };
  }

  async function runTurn({ taskId }, { signal }) {
    const task = getTask(taskId);
    if (task.status !== 'queued') return { skipped: task.status };
    setTask(taskId, { status: 'running' });
    publish({ type: 'task', taskId, conversationId: task.conversation_id, status: 'running' });
    const cfg = settings.get('ai.provider');
    const defs = tools.definitions();
    try {
      for (let step = 0; step < (cfg.maxSteps ?? 8); step++) {
        if (settings.get('ai.emergencyStop')) throw new AppError(423, 'AI_STOPPED', 'AI emergency stop activated');
        signal?.throwIfAborted();
        const msgs = [{ role: 'system', content: context.systemPrompt() }, ...context.history(task.conversation_id)];
        addStep(taskId, `model:call-${step + 1}`, 'started', null);
        let usedModel = null;
        const res = await router.chat({
          messages: msgs, tools: defs, signal,
          onDelta: (text) => publish({ type: 'delta', taskId, conversationId: task.conversation_id, text }),
        }, {
          requested: task.input?.model ?? null,
          onModel: (m) => { usedModel = m; publish({ type: 'model', taskId, conversationId: task.conversation_id, model: m }); },
        });
        const assistant = addMessage(task.conversation_id, {
          role: 'assistant', kind: res.toolCalls.length ? 'tool_call' : 'text', content: res.content ?? '',
          metadata: res.toolCalls.length ? { toolCalls: res.toolCalls.map((c) => ({ id: c.id, name: c.name, arguments: c.arguments })), taskId, model: usedModel } : { taskId, model: usedModel },
        });
        publish({ type: 'message', taskId, conversationId: task.conversation_id, message: assistant });
        if (!res.toolCalls.length) {
          setTask(taskId, { status: 'completed', result: { messageId: assistant.id, steps: step + 1, usage: res.usage, model: usedModel } });
          publish({ type: 'task', taskId, conversationId: task.conversation_id, status: 'completed' });
          return { messageId: assistant.id };
        }
        for (const call of res.toolCalls) {
          signal?.throwIfAborted();
          const r = await executeTool(task, call, signal);
          const toolMsg = addMessage(task.conversation_id, { role: 'tool', kind: 'tool_result', content: r.text, toolCallId: call.id, metadata: { name: call.name, status: r.status, taskId } });
          publish({ type: 'message', taskId, conversationId: task.conversation_id, message: { ...toolMsg, content: undefined } });
          if (r.approvalId) {
            const a = db.prepare('SELECT * FROM approvals WHERE id = ?').get(r.approvalId);
            const card = addMessage(task.conversation_id, { role: 'assistant', kind: 'approval', content: '', metadata: { approvalId: r.approvalId, subject: a?.subject, deploymentId: a?.deployment_id, summary: a?.summary ? JSON.parse(a.summary) : null, taskId } });
            publish({ type: 'message', taskId, conversationId: task.conversation_id, message: card });
          }
        }
      }
      throw new AppError(500, 'AI_STEP_LIMIT', 'The assistant reached its step limit without a final answer');
    } catch (err) {
      const cancelled = signal?.aborted || getTask(taskId).cancel_requested;
      const message = cancelled ? 'Cancelled.' : err.message;
      setTask(taskId, { status: cancelled ? 'cancelled' : 'failed', error: message });
      const m = addMessage(task.conversation_id, { role: 'assistant', kind: 'error', content: message, metadata: { taskId, code: err.code ?? null } });
      publish({ type: 'message', taskId, conversationId: task.conversation_id, message: m });
      publish({ type: 'task', taskId, conversationId: task.conversation_id, status: cancelled ? 'cancelled' : 'failed', error: message });
      if (cancelled) return { cancelled: true };
      throw err;
    }
  }

  /** Emergency stop: block new AI work and abort everything in flight. */
  function emergencyStop(stop, principal) {
    settings.set('ai.emergencyStop', stop);
    let cancelled = 0;
    if (stop) {
      for (const t of db.prepare("SELECT id FROM ai_tasks WHERE status IN ('queued','running')").all()) { cancel(t.id); cancelled++; }
    }
    audit.record({ actorId: principal?.deviceId, action: stop ? 'ai.emergency_stop' : 'ai.emergency_stop.clear', detail: { cancelled } });
    publish({ type: 'emergency-stop', active: stop });
    return { emergencyStop: stop, cancelledTasks: cancelled };
  }

  jobs.register('ai.respond', runTurn, { timeoutMs: 10 * 60_000 });

  return { status, createConversation, getConversation, listConversations, messages, archive, startTurn, retry, cancel, getTask, emergencyStop, runTurn, addMessage };
}
