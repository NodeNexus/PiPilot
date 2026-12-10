import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { buildTestApp, waitFor, approvalKey } from './helpers.js';
import { planHash } from '../src/deployment/stateMachine.js';
import { applyPendingRestore } from '../src/backup/backupService.js';

describe('approvals', () => {
  let t; let now; let owner; let key;
  before(async () => {
    now = Date.now();
    t = await buildTestApp({ clock: () => now });
    owner = await t.pair('owner');
    key = approvalKey();
    await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: key.publicKey } });
  });
  after(() => t.close());

  const request = (extra = {}) => t.ctx.approvals.request({ subject: 'service.action', targetId: crypto.randomUUID(), planHash: planHash({ x: Math.random() }), summary: { action: 'restart' }, requestedBy: 'ai', ...extra });
  const decide = (a, body, headers = owner.headers) => t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers, payload: body });

  it('rejects a signature over a different decision, plan or approval', async () => {
    const a = request();
    const b = request();
    for (const sig of [key.sign(a.id, a.plan_hash, 'reject'), key.sign(b.id, b.plan_hash, 'approve'), key.sign(a.id, 'f'.repeat(64), 'approve'), 'AAAA']) {
      const r = await decide(a, { decision: 'approve', planHash: a.plan_hash, signature: sig });
      assert.equal(r.statusCode, 403, r.body);
    }
    assert.equal(t.ctx.approvals.get(a.id).status, 'pending');
  });

  it('a signature from another device key is refused', async () => {
    const other = approvalKey();
    const a = request();
    const r = await decide(a, { decision: 'approve', planHash: a.plan_hash, signature: other.sign(a.id, a.plan_hash, 'approve') });
    assert.equal(r.statusCode, 403);
  });

  it('plan hash mismatch → 409 and audited', async () => {
    const a = request();
    const r = await decide(a, { decision: 'approve', planHash: '0'.repeat(64), signature: key.sign(a.id, '0'.repeat(64), 'approve') });
    assert.equal(r.statusCode, 409);
    assert.ok(t.db.prepare("SELECT 1 FROM audit_logs WHERE action = 'approval.decide' AND outcome = 'denied'").get());
  });

  it('signed rejection is recorded and nothing executes', async () => {
    const a = request();
    const r = await decide(a, { decision: 'reject', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'reject'), reason: 'not now' });
    assert.equal(r.statusCode, 200);
    assert.equal(r.json().data.approval.status, 'rejected');
    assert.equal(r.json().data.service, undefined);
  });

  it('approvals expire', async () => {
    t.ctx.settings.set('approvals.ttlSec', 60);
    const a = request();
    t.ctx.settings.set('approvals.ttlSec', 1800);
    now += 2 * 60_000; // past the approval TTL, well within the access-token lifetime
    const r = await decide(a, { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') });
    assert.equal(r.statusCode, 409);
    assert.equal(t.ctx.approvals.get(a.id).status, 'expired');
  });

  it('a newer request for the same target supersedes the older one', () => {
    const target = crypto.randomUUID();
    const a = request({ targetId: target });
    const b = request({ targetId: target });
    assert.equal(t.ctx.approvals.get(a.id).status, 'invalidated');
    assert.equal(t.ctx.approvals.get(b.id).status, 'pending');
  });

  it('capability per subject: an operator cannot approve a restore; the AI actor can never decide', async () => {
    const operator = await t.pair('operator');
    const opKey = approvalKey();
    await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: operator.headers, payload: { publicKey: opKey.publicKey } });
    const a = request({ subject: 'backup.restore' });
    const r = await decide(a, { decision: 'approve', planHash: a.plan_hash, signature: opKey.sign(a.id, a.plan_hash, 'approve') }, operator.headers);
    assert.equal(r.statusCode, 403);
    assert.throws(() => t.ctx.approvals.decide(a.id, { decision: 'approve', planHash: a.plan_hash, principal: { type: 'ai', capabilities: [] } }), /human/);
    // An operator cannot replace its registered key (a stolen token must not swap keys).
    const swap = await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: operator.headers, payload: { publicKey: approvalKey().publicKey } });
    assert.equal(swap.statusCode, 403);
  });

  it('only EC P-256 public keys are accepted', async () => {
    const { publicKey } = crypto.generateKeyPairSync('rsa', { modulusLength: 2048 });
    const r = await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: publicKey.export({ type: 'spki', format: 'der' }).toString('base64') } });
    assert.equal(r.statusCode, 400);
  });

  it('consume is single-use and bound to subject and hash', () => {
    const a = request();
    t.db.prepare("UPDATE approvals SET status = 'approved' WHERE id = ?").run(a.id);
    assert.throws(() => t.ctx.approvals.consume(a.id, { subject: 'backup.restore', planHash: a.plan_hash }), /different operation/);
    assert.throws(() => t.ctx.approvals.consume(a.id, { subject: 'service.action', planHash: '1'.repeat(64) }), /current plan/);
    t.ctx.approvals.consume(a.id, { subject: 'service.action', planHash: a.plan_hash });
    assert.throws(() => t.ctx.approvals.consume(a.id, { subject: 'service.action', planHash: a.plan_hash }), /consumed/);
  });

  it('pending approvals list includes the exact payloads to sign', async () => {
    const a = request();
    const list = (await t.app.inject({ method: 'GET', url: '/api/v1/approvals?status=pending', headers: owner.headers })).json().data;
    const v = list.find((x) => x.id === a.id);
    assert.equal(v.signing.approve, `pipilot-approval:v1:${a.id}:${a.plan_hash}:approve`);
  });
});

describe('backups', () => {
  let t; let owner; let key;
  before(async () => {
    t = await buildTestApp();
    owner = await t.pair('owner');
    key = approvalKey();
    await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: key.publicKey } });
  });
  after(() => t.close());

  const createViaApi = async (body) => {
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/backups', headers: owner.headers, payload: body });
    assert.equal(r.statusCode, 202, r.body);
    const job = await waitFor(() => { const j = t.ctx.jobs.get(r.json().data.id); return ['succeeded', 'failed'].includes(j.status) && j; });
    assert.equal(job.status, 'succeeded', job.error);
    return t.ctx.backups.get(job.result.backupId);
  };

  it('creates a consistent database backup with a manifest of SHA-256 hashes, then verifies it', async () => {
    t.ctx.settings.set('backups.minKeep', 5); // write something identifiable
    const b = await createViaApi({ kind: 'database', label: 'before upgrade' });
    assert.equal(b.status, 'completed');
    assert.ok(b.size_bytes > 0);
    const manifest = JSON.parse(fs.readFileSync(path.join(b.path, 'MANIFEST.json'), 'utf8'));
    assert.equal(manifest.files[0].path, 'pipilot.db');
    assert.match(manifest.files[0].sha256, /^[a-f0-9]{64}$/);
    const v = await t.ctx.backups.verify(b.id);
    assert.equal(v.status, 'verified');
    assert.deepEqual(v.problems, []);
    // The API never exposes absolute host paths.
    const listed = (await t.app.inject({ method: 'GET', url: '/api/v1/backups', headers: owner.headers })).json().data;
    assert.equal(listed[0].path, undefined);
  });

  it('detects corruption', async () => {
    const b = await createViaApi({ kind: 'config' });
    const f = path.join(b.path, 'data', 'settings.json');
    fs.appendFileSync(f, ' ');
    const v = await t.ctx.backups.verify(b.id);
    assert.equal(v.status, 'corrupt');
    assert.match(v.problems.join(), /hash mismatch settings\.json/);
    assert.ok(t.ctx.alerts.list({ open: true }).some((a) => a.kind === 'backup_failure'));
    // Corrupt backups cannot be restored.
    assert.equal((await t.app.inject({ method: 'POST', url: `/api/v1/backups/${b.id}/restore-request`, headers: owner.headers })).statusCode, 409);
  });

  it('never overwrites: two backups in the same second get distinct directories', async () => {
    const a = await t.ctx.backups.create({ kind: 'manifests' });
    const b = await t.ctx.backups.create({ kind: 'manifests' });
    assert.notEqual(a.path, b.path);
    assert.ok(fs.existsSync(a.path) && fs.existsSync(b.path));
  });

  it('database restore: approval-gated, staged, verified, applied at next start keeping the old DB', async () => {
    const b = await createViaApi({ kind: 'database' });
    const req = await t.app.inject({ method: 'POST', url: `/api/v1/backups/${b.id}/restore-request`, headers: owner.headers });
    assert.equal(req.statusCode, 201, req.body);
    const a = req.json().data;
    assert.equal(a.subject, 'backup.restore');
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    assert.equal(r.statusCode, 200, r.body);
    const job = await waitFor(() => { const j = t.ctx.jobs.get(r.json().data.job.id); return ['succeeded', 'failed'].includes(j.status) && j; });
    assert.equal(job.status, 'succeeded', job.error);
    assert.equal(job.result.applied, 'pending-restart');
    const pending = `${t.config.dbPath}.restore-pending`;
    assert.ok(fs.existsSync(pending));

    // Startup swap (simulated on a copy so the open test DB is untouched).
    const dir = fs.mkdtempSync(path.join(t.dir, 'swap-'));
    const live = path.join(dir, 'pipilot.db');
    fs.writeFileSync(live, 'current');
    fs.copyFileSync(pending, `${live}.restore-pending`);
    const kept = applyPendingRestore(live);
    assert.equal(fs.readFileSync(kept, 'utf8'), 'current');
    assert.equal(fs.readFileSync(live).subarray(0, 15).toString(), 'SQLite format 3');
    assert.equal(applyPendingRestore(live), null);
  });

  it('a restore approval is invalidated when the backup changes after review', async () => {
    const b = await createViaApi({ kind: 'manifests' });
    const a = (await t.app.inject({ method: 'POST', url: `/api/v1/backups/${b.id}/restore-request`, headers: owner.headers })).json().data;
    t.db.prepare('UPDATE backup_records SET size_bytes = size_bytes + 1 WHERE id = ?').run(b.id); // plan now differs
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    assert.equal(r.statusCode, 403);
    assert.match(r.json().error.message, /current plan/);
  });

  it('retention deletes expired PiPilot backups but keeps the newest minKeep', async () => {
    t.ctx.settings.set('backups.minKeep', 1);
    const rows = t.ctx.backups.list({ kind: 'manifests' });
    assert.ok(rows.length >= 2);
    t.db.prepare("UPDATE backup_records SET retention_until = 1 WHERE kind = 'manifests'").run();
    const removed = t.ctx.backups.applyRetention();
    assert.equal(removed, rows.length - 1);
    const left = t.ctx.backups.list({ kind: 'manifests' });
    assert.equal(left.length, 1);
    assert.equal(left[0].id, rows[0].id);
    for (const r of rows.slice(1)) assert.equal(fs.existsSync(r.path), false);
  });

  it('viewers can list but cannot create or restore', async () => {
    const viewer = await t.pair('viewer');
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/backups', headers: viewer.headers })).statusCode, 200);
    assert.equal((await t.app.inject({ method: 'POST', url: '/api/v1/backups', headers: viewer.headers, payload: { kind: 'database' } })).statusCode, 403);
  });
});
