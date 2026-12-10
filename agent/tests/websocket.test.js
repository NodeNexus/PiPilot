import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { buildTestApp, wsConnect as connect } from './helpers.js';

describe('websocket hub', () => {
  let t, url, owner, viewer;
  before(async () => {
    t = await buildTestApp();
    await t.app.listen({ host: '127.0.0.1', port: 0 });
    url = `ws://127.0.0.1:${t.app.server.address().port}/api/v1/ws`;
    owner = await t.pair('owner');
    viewer = await t.pair('viewer');
  });
  after(async () => { await t.close(); });

  test('upgrade without a valid token is refused with 401', async () => {
    await assert.rejects(connect(url, {}), (e) => e.status === 401);
    await assert.rejects(connect(url, { authorization: 'Bearer nope' }), (e) => e.status === 401);
  });

  test('subscribe and receive real metric events with sequence numbers', async () => {
    const ws = await connect(url, owner.headers);
    const hello = await ws.next((m) => m.op === 'hello');
    assert.ok(hello.topics.includes('system.metrics'));
    ws.send(JSON.stringify({ op: 'subscribe', topics: ['system.metrics'] }));
    await ws.next((m) => m.op === 'subscribed');
    t.ctx.sampler.tick();
    t.ctx.sampler.tick();
    const e1 = await ws.next((m) => m.op === 'event' && m.topic === 'system.metrics');
    const e2 = await ws.next((m) => m.op === 'event' && m.topic === 'system.metrics');
    assert.equal(e2.seq, e1.seq + 1);
    assert.equal(e1.data.system.board, 'Raspberry Pi 4 Model B Rev 1.4');
    ws.send(JSON.stringify({ op: 'ping' }));
    assert.ok((await ws.next((m) => m.op === 'pong')).ts);
    ws.close();
  });

  test('resume replays missed events; too-old resume gets resync', async () => {
    const seqs = [];
    for (let i = 0; i < 3; i++) seqs.push(t.ctx.hub.publish('tasks.progress', { i }));
    const ws = await connect(url, owner.headers);
    ws.send(JSON.stringify({ op: 'subscribe', topics: ['tasks.progress'], resume: { 'tasks.progress': seqs[0] } }));
    const r1 = await ws.next((m) => m.op === 'event' && m.topic === 'tasks.progress');
    const r2 = await ws.next((m) => m.op === 'event' && m.topic === 'tasks.progress');
    assert.deepEqual([r1.seq, r2.seq], [seqs[1], seqs[2]]);
    ws.close();
    for (let i = 0; i < 300; i++) t.ctx.hub.publish('tasks.progress', { i }); // overflow ring buffer
    const ws2 = await connect(url, owner.headers);
    ws2.send(JSON.stringify({ op: 'subscribe', topics: ['tasks.progress'], resume: { 'tasks.progress': seqs[0] } }));
    const rs = await ws2.next((m) => m.op === 'resync');
    assert.equal(rs.topic, 'tasks.progress');
    ws2.close();
  });

  test('topics are capability-gated; bad messages get errors, not crashes', async () => {
    const ws = await connect(url, viewer.headers);
    ws.send(JSON.stringify({ op: 'subscribe', topics: ['ai.stream', 'nope', 'system.metrics'] }));
    const err = await ws.next((m) => m.op === 'error' && m.code === 'FORBIDDEN');
    assert.match(err.message, /ai:use/);
    const sub = await ws.next((m) => m.op === 'subscribed');
    assert.deepEqual(sub.topics, ['system.metrics']);
    assert.equal((await ws.next((m) => m.op === 'error' && m.code === 'UNKNOWN_TOPIC')).message, 'nope');
    ws.send('not json');
    assert.ok(await ws.next((m) => m.op === 'error' && m.code === 'BAD_MESSAGE'));
    ws.send(JSON.stringify({ op: 'logs.follow', id: 'x', source: 'journal', ref: 'ssh.service' }));
    assert.match((await ws.next((m) => m.op === 'error' && m.code === 'FORBIDDEN')).message, /not registered/, 'unregistered unit cannot be followed');
    ws.close();
  });

  test('revoked session is disconnected on next message', async () => {
    const dev = await t.pair('viewer');
    const ws = await connect(url, dev.headers);
    await ws.next((m) => m.op === 'hello');
    t.ctx.auth.revokeSession(dev.device && t.ctx.auth.authenticate(dev.accessToken).sessionId, 'test');
    const closed = new Promise((res) => ws.once('close', (code) => res(code)));
    ws.send(JSON.stringify({ op: 'ping' }));
    assert.equal(await closed, 4001);
  });
});
