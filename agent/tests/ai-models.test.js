import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { buildTestApp, waitFor } from './helpers.js';

const enc = new TextEncoder();
function sse(text, headers = {}) {
  const body = new ReadableStream({
    start(c) {
      c.enqueue(enc.encode(`data: ${JSON.stringify({ choices: [{ index: 0, delta: { content: text } }] })}\n\n`));
      c.enqueue(enc.encode(`data: ${JSON.stringify({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { total_tokens: 100 } })}\n\ndata: [DONE]\n\n`));
      c.close();
    },
  });
  return new Response(body, { status: 200, headers: { 'content-type': 'text/event-stream', ...headers } });
}

/** Two fake hosted providers. `plan[host]` = queue of {status?, headers?, text?}; calls records host+auth. */
function fakeNetwork() {
  const plan = { 'a.example': [], 'b.example': [], 'c.example': [] };
  const calls = [];
  const fetch = async (url, init) => {
    const host = new URL(url).host;
    const body = JSON.parse(init.body);
    calls.push({ host, auth: init.headers.authorization, model: body.model });
    const step = plan[host].shift() ?? { text: `hello from ${host}` };
    if (step.status) return new Response(JSON.stringify({ error: { message: `fail ${step.status}` } }), { status: step.status, headers: step.headers ?? {} });
    return sse(step.text ?? `hello from ${host}`, step.headers);
  };
  return { plan, calls, fetch };
}

describe('multiple AI models and Auto routing', () => {
  let t; let net; let owner;
  const MODELS = [
    { id: 'alpha', label: 'Alpha', baseUrl: 'https://a.example/v1', model: 'a-1', dailyTokens: null, enabled: true },
    { id: 'beta', label: 'Beta', baseUrl: 'https://b.example/v1', model: 'b-1', dailyTokens: null, enabled: true },
  ];
  before(async () => {
    net = fakeNetwork();
    t = await buildTestApp({ overrides: { fetch: net.fetch } });
    owner = await t.pair('owner');
  });
  after(() => t.close());

  const api = (method, url, payload, headers = owner.headers) => t.app.inject({ method, url: `/api/v1${url}`, headers, payload });
  const chat = async (model) => {
    const conv = (await api('POST', '/ai/conversations', {})).json().data;
    const r = await api('POST', `/ai/conversations/${conv.id}/messages`, { content: 'hi', ...(model ? { model } : {}) });
    assert.equal(r.statusCode, 202, r.body);
    const task = await waitFor(() => { const x = t.ctx.ai.getTask(r.json().data.id); return ['completed', 'failed'].includes(x.status) && x; });
    const msgs = t.ctx.ai.messages(conv.id);
    return { task, last: msgs.filter((m) => m.role === 'assistant').at(-1) };
  };

  it('saves models, keys are write-only and never listed', async () => {
    assert.equal((await api('PUT', '/settings/ai.models', { value: MODELS })).statusCode, 200);
    assert.equal((await api('PUT', '/settings/secrets/llm-key/ghost', { value: 'sk-aaaaaaaa1111' })).statusCode, 400, 'unknown model id');
    assert.equal((await api('PUT', '/settings/secrets/llm-key/alpha', { value: 'KEY-ALPHA-1234' })).statusCode, 200);
    assert.equal((await api('PUT', '/settings/secrets/llm-key/beta', { value: 'KEY-BETA-5678' })).statusCode, 200);
    const s = (await api('GET', '/settings')).json().data;
    assert.deepEqual(s.secrets.llmKeys, { alpha: { configured: true }, beta: { configured: true } });
    const models = (await api('GET', '/ai/models')).json();
    assert.ok(!JSON.stringify(models).includes('KEY-'), 'no key material in responses');
    assert.deepEqual(models.data.models.map((m) => m.id), ['alpha', 'beta']);
    assert.equal(models.data.defaultModel, 'auto');
  });

  it('auto uses the model with the most tokens left, learning from rate-limit headers', async () => {
    net.plan['a.example'].push({ headers: { 'x-ratelimit-remaining-tokens': '800' } });
    net.plan['b.example'].push({ headers: { 'x-ratelimit-remaining-tokens': '9000' } });
    // Nothing known yet → list order → alpha, then beta is probed explicitly to learn its headers.
    let r = await chat();
    assert.equal(r.last.metadata.model.id, 'alpha');
    r = await chat('beta');
    assert.equal(r.last.metadata.model.id, 'beta');
    net.calls.length = 0;
    r = await chat(); // alpha 800-100=700 vs beta 9000-100=8900
    assert.equal(r.last.metadata.model.id, 'beta');
    assert.equal(net.calls[0].host, 'b.example');
    assert.equal(net.calls[0].auth, 'Bearer KEY-BETA-5678', 'each model uses its own key');
    const views = (await api('GET', '/ai/models')).json().data.models;
    assert.equal(views.find((m) => m.id === 'alpha').availableTokens, 700);
    assert.equal(views.find((m) => m.id === 'beta').availableTokens, 8800);
  });

  it('auto fails over when the best model is rate limited, and sits it out', async () => {
    net.calls.length = 0;
    net.plan['b.example'].push({ status: 429, headers: { 'retry-after': '120' } });
    const r = await chat();
    assert.equal(r.task.status, 'completed');
    assert.equal(r.last.metadata.model.id, 'alpha');
    assert.deepEqual(net.calls.map((c) => c.host), ['b.example', 'a.example']);
    const beta = (await api('GET', '/ai/models')).json().data.models.find((m) => m.id === 'beta');
    assert.ok(beta.cooldownUntil > Date.now(), 'beta on cooldown');
    net.calls.length = 0;
    await chat();
    assert.equal(net.calls[0].host, 'a.example', 'cooling model skipped next time');
  });

  it('a named model is used alone: no failover, error is shown', async () => {
    net.calls.length = 0;
    net.plan['a.example'].push({ status: 429 });
    const r = await chat('alpha');
    assert.equal(r.task.status, 'failed');
    assert.deepEqual(net.calls.map((c) => c.host), ['a.example']);
    assert.equal((await api('POST', '/ai/conversations', {})).statusCode, 201);
    const conv = (await api('POST', '/ai/conversations', {})).json().data;
    assert.equal((await api('POST', `/ai/conversations/${conv.id}/messages`, { content: 'x', model: 'nope' })).statusCode, 400);
  });

  it('daily budgets count down and removing a model deletes its key', async () => {
    assert.equal((await api('PUT', '/settings/ai.models', { value: [...MODELS, { id: 'gamma', label: 'Gamma', baseUrl: 'https://c.example/v1', model: 'c-1', dailyTokens: 1000, enabled: true }] })).statusCode, 200);
    assert.equal((await api('PUT', '/settings/secrets/llm-key/gamma', { value: 'KEY-GAMMA-0000' })).statusCode, 200);
    let g = (await api('GET', '/ai/models')).json().data.models.find((m) => m.id === 'gamma');
    assert.equal(g.availableTokens, 1000);
    await chat('gamma');
    g = (await api('GET', '/ai/models')).json().data.models.find((m) => m.id === 'gamma');
    assert.equal(g.availableTokens, 900);
    assert.equal(g.usedToday, 100);
    await api('PUT', '/settings/ai.models', { value: MODELS });
    assert.equal(t.ctx.secrets.has('llm-key-gamma'), false, 'key removed with the model');
    assert.equal((await api('PUT', '/settings/ai.defaultModel', { value: 'gamma' })).statusCode, 400);
    assert.equal((await api('PUT', '/settings/ai.defaultModel', { value: 'beta' })).statusCode, 200);
  });

  it('only owners can change models or keys', async () => {
    const viewer = await t.pair('viewer');
    assert.equal((await api('PUT', '/settings/ai.models', { value: [] }, viewer.headers)).statusCode, 403);
    assert.equal((await api('PUT', '/settings/secrets/llm-key/alpha', { value: 'KEY-EVIL-0000' }, viewer.headers)).statusCode, 403);
  });
});
