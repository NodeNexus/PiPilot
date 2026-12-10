import { test, describe } from 'node:test';
import assert from 'node:assert/strict';
import { openDatabase } from '../src/database/db.js';
import { JobQueue } from '../src/utils/jobQueue.js';
import { createDeploymentStore, canTransition, planHash, STATES, TERMINAL } from '../src/deployment/stateMachine.js';

const until = async (fn, ms = 3000) => {
  const end = Date.now() + ms;
  while (Date.now() < end) { const v = fn(); if (v) return v; await new Promise((r) => setTimeout(r, 10)); }
  throw new Error('condition not met');
};

describe('durable job queue', () => {
  test('runs jobs, persists results and honours idempotency keys', async () => {
    const db = openDatabase(':memory:');
    const q = new JobQueue({ db, pollMs: 20 });
    let runs = 0;
    q.register('demo', async (p) => { runs++; return { doubled: p.n * 2 }; });
    q.start();
    const a = q.enqueue({ kind: 'demo', payload: { n: 21 }, idempotencyKey: 'k-12345678' });
    const b = q.enqueue({ kind: 'demo', payload: { n: 21 }, idempotencyKey: 'k-12345678' });
    assert.equal(a.id, b.id);
    assert.throws(() => q.enqueue({ kind: 'demo', payload: { n: 1 }, idempotencyKey: 'k-12345678' }), /different request/);
    const done = await until(() => { const j = q.get(a.id); return j.status === 'succeeded' && j; });
    assert.deepEqual(done.result, { doubled: 42 });
    assert.equal(runs, 1);
    assert.throws(() => q.enqueue({ kind: 'unknown' }), /Unknown job kind/);
    await q.stop();
  });

  test('restart recovery: non-idempotent running jobs are interrupted, idempotent ones re-queued', async () => {
    const db = openDatabase(':memory:');
    const t = Date.now();
    db.prepare("INSERT INTO jobs (id, kind, status, payload, attempts, max_attempts, run_after, created_at) VALUES ('j1','unsafe','running','{}',1,1,?,?)").run(t, t);
    db.prepare("INSERT INTO jobs (id, kind, status, payload, attempts, max_attempts, run_after, created_at) VALUES ('j2','safe','running','{}',1,3,?,?)").run(t, t);
    const q = new JobQueue({ db, pollMs: 20 });
    let safeRuns = 0, unsafeRuns = 0;
    q.register('unsafe', async () => { unsafeRuns++; });
    q.register('safe', async () => { safeRuns++; }, { idempotent: true });
    q.start();
    await until(() => q.get('j2').status === 'succeeded');
    assert.equal(q.get('j1').status, 'interrupted');
    assert.match(q.get('j1').error, /not re-executed/);
    assert.equal(unsafeRuns, 0);
    assert.equal(safeRuns, 1);
    await q.stop();
  });

  test('cancellation of queued and running jobs', async () => {
    const db = openDatabase(':memory:');
    const q = new JobQueue({ db, pollMs: 20, concurrency: 1 });
    q.register('slow', (p, { signal }) => new Promise((res, rej) => signal.addEventListener('abort', () => rej(signal.reason))));
    q.start();
    const running = q.enqueue({ kind: 'slow' });
    const queued = q.enqueue({ kind: 'slow' });
    await until(() => q.get(running.id).status === 'running');
    assert.equal(q.cancel(queued.id).status, 'cancelled');
    q.cancel(running.id);
    await until(() => q.get(running.id).status === 'cancelled');
    await q.stop();
  });
});

describe('deployment state machine', () => {
  test('transition table covers every state and has no exits from final states', () => {
    for (const s of STATES) for (const s2 of STATES) canTransition(s, s2); // no throws
    assert.ok(!canTransition('CANCELLED', 'EXECUTING'));
    assert.ok(!canTransition('ROLLED_BACK', 'COMPLETED'));
    assert.ok(!canTransition('EXECUTING', 'CANCELLED'), 'cannot pretend an in-flight execution was simply cancelled');
    assert.ok(!canTransition('CREATED', 'EXECUTING'), 'cannot skip approval');
    assert.ok(!canTransition('VALIDATING', 'EXECUTING'), 'cannot skip approval');
    assert.ok(canTransition('AWAITING_APPROVAL', 'EXECUTING'));
    assert.ok(TERMINAL.has('COMPLETED'));
  });

  test('every transition is persisted with sequence numbers; illegal ones are rejected', () => {
    const db = openDatabase(':memory:');
    const events = [];
    const store = createDeploymentStore(db, { onEvent: (e) => events.push(e) });
    const d = store.create({ name: 'Minecraft', appKey: 'minecraft-java', version: '1.21.4', engine: 'docker', idempotencyKey: 'dep-123456' });
    assert.equal(store.create({ name: 'Minecraft', appKey: 'minecraft-java', engine: 'docker', idempotencyKey: 'dep-123456' }).id, d.id);
    for (const s of ['INSPECTING', 'PLANNING', 'VALIDATING', 'AWAITING_APPROVAL']) store.transition(d.id, s);
    assert.throws(() => store.transition(d.id, 'COMPLETED'), /Illegal deployment transition/);
    assert.throws(() => store.transition(d.id, 'EXECUTING', { expectedFrom: 'PLANNING' }), /expected PLANNING/);
    store.transition(d.id, 'EXECUTING');
    store.transition(d.id, 'VERIFYING');
    store.transition(d.id, 'COMPLETED', { message: 'healthy' });
    const ev = store.events(d.id);
    assert.deepEqual(ev.map((e) => e.seq), [1, 2, 3, 4, 5, 6, 7, 8]);
    assert.equal(ev.at(-1).to_state, 'COMPLETED');
    assert.ok(store.get(d.id).completed_at);
    assert.equal(events.length, 7);
  });

  test('plan hash is canonical and manifest changes invalidate approvals', () => {
    assert.equal(planHash({ a: 1, b: { c: [1, 2], d: 'x' } }), planHash({ b: { d: 'x', c: [1, 2] }, a: 1 }));
    assert.notEqual(planHash({ ports: [25565] }), planHash({ ports: [25566] }));
    const db = openDatabase(':memory:');
    const store = createDeploymentStore(db);
    const d = store.create({ name: 'x', appKey: 'x', engine: 'docker' });
    const h1 = store.setManifest(d.id, { image: 'itzg/minecraft-server:java21', ports: [25565] });
    db.prepare("INSERT INTO approvals (id, deployment_id, subject, plan_hash, status, requested_at, expires_at) VALUES ('ap1', ?, 'deployment.execute', ?, 'approved', 1, 9e12)").run(d.id, h1);
    assert.equal(store.setManifest(d.id, { ports: [25565], image: 'itzg/minecraft-server:java21' }), h1, 'same plan → same hash');
    assert.equal(db.prepare("SELECT status FROM approvals WHERE id='ap1'").get().status, 'approved');
    store.setManifest(d.id, { image: 'itzg/minecraft-server:java21', ports: [25565, 25575] });
    assert.equal(db.prepare("SELECT status FROM approvals WHERE id='ap1'").get().status, 'invalidated');
  });
});
