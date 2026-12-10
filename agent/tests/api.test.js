import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { buildTestApp } from './helpers.js';
import { redactText } from '../src/security/redact.js';
import { AlertEngine } from '../src/collectors/alerts.js';
import { openDatabase } from '../src/database/db.js';
import { loadConfig } from '../src/config.js';

describe('API plumbing', () => {
  let t, owner;
  before(async () => { t = await buildTestApp(); owner = await t.pair('owner'); });
  after(async () => { await t.close(); });

  test('health is public and minimal', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/health' });
    assert.equal(r.statusCode, 200);
    assert.deepEqual(Object.keys(r.json().data).sort(), ['database', 'status', 'uptimeSec', 'version']);
  });

  test('request ids are generated or propagated, and security headers set', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/health', headers: { 'x-request-id': 'android-req-12345' } });
    assert.equal(r.headers['x-request-id'], 'android-req-12345');
    const bad = await t.app.inject({ method: 'GET', url: '/api/v1/health', headers: { 'x-request-id': 'bad id\n' } });
    assert.match(bad.headers['x-request-id'], /^[0-9a-f-]{36}$/);
    assert.equal(r.headers['cache-control'], 'no-store');
  });

  test('validation errors use the standard envelope', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/system/processes?limit=99999', headers: owner.headers });
    assert.equal(r.statusCode, 400);
    const e = r.json();
    assert.equal(e.ok, false);
    assert.equal(e.error.code, 'VALIDATION_ERROR');
    assert.ok(e.error.requestId);
  });

  test('system endpoints return real collector data', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/system/overview', headers: owner.headers });
    const d = r.json().data;
    assert.equal(d.system.board, 'Raspberry Pi 4 Model B Rev 1.4');
    assert.equal(d.memory.total, 7998548 * 1024);
    assert.equal(d.thermal.cpuCelsius, 52.123);
    const p = await t.app.inject({ method: 'GET', url: '/api/v1/system/processes?sort=memory', headers: owner.headers });
    assert.equal(p.json().data.processes[0].name, 'node (server)');
  });

  test('metric history persists samples and filters by time', async () => {
    t.ctx.sampler.persist({ ts: 1000, summary: { cpuPercent: 12.5, tempC: 50, rootDiskUsedPercent: 40, netRxBps: 1, netTxBps: 2 }, cpu: { load: { load1: 0.5 } }, memory: { used: 1, total: 2, swap: { used: 0 } } });
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/system/metrics/history?from=0&to=5000', headers: owner.headers });
    assert.equal(r.json().data.length, 1);
    assert.equal(r.json().data[0].cpu_pct, 12.5);
  });

  test('Idempotency-Key replays the original response and rejects mismatched reuse', async () => {
    const h = { ...owner.headers, 'idempotency-key': 'reg-key-000001' };
    const body = { kind: 'systemd', ref: 'pipilot-idem.service', owner: 'pipilot', permissions: ['restart'] };
    const a = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: h, payload: body });
    const b = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: h, payload: body });
    assert.equal(a.statusCode, 201);
    assert.equal(b.statusCode, 201, 'replayed, not 409 duplicate');
    assert.equal(b.headers['idempotent-replayed'], 'true');
    assert.equal(a.json().data.id, b.json().data.id);
    const c = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: h, payload: { ...body, ref: 'other.service' } });
    assert.equal(c.statusCode, 422);
  });

  test('tasks endpoint runs a real background integrity job', async () => {
    t.ctx.jobs.start();
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/tasks', headers: owner.headers, payload: { kind: 'maintenance.db_integrity' } });
    assert.equal(r.statusCode, 202);
    const id = r.json().data.id;
    let job;
    for (let i = 0; i < 100; i++) {
      job = (await t.app.inject({ method: 'GET', url: `/api/v1/tasks/${id}`, headers: owner.headers })).json().data;
      if (job.status === 'succeeded') break;
      await new Promise((res) => setTimeout(res, 20));
    }
    assert.equal(job.status, 'succeeded');
    assert.equal(job.result.ok, true);
  });

  test('OpenAPI document is generated from route schemas', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/openapi.json', headers: owner.headers });
    const doc = r.json();
    assert.equal(doc.openapi.startsWith('3'), true);
    assert.ok(doc.paths['/api/v1/services/{id}/actions'].post);
    assert.ok(doc.paths['/api/v1/auth/pair'].post.requestBody);
  });

  test('audit log is paginated and readable by owner', async () => {
    const r = await t.app.inject({ method: 'GET', url: '/api/v1/audit?limit=2', headers: owner.headers });
    assert.equal(r.json().data.length, 2);
    assert.ok(r.json().meta.nextCursor);
  });
});

describe('secret redaction', () => {
  test('redacts common credential formats', () => {
    const samples = [
      ['Authorization: Bearer abcdefghijklmnop123', 'abcdefghijklmnop123'],
      ['jwt eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTYifQ.c2lnbmF0dXJlLXZhbHVl', 'eyJzdWIiOiIxMjM0NTYifQ'],
      ['OPENAI_API_KEY=sk-proj-abcdefghijklmnopqrstuv', 'abcdefghijklmnopqrstuv'],
      ['{"password":"hunter2hunter2"}', 'hunter2hunter2'],
      ['postgres://admin:s3cr3tpw@db:5432/app', 's3cr3tpw'],
      ['key AKIAABCDEFGHIJKLMNOP', 'AKIAABCDEFGHIJKLMNOP'],
      ['-----BEGIN OPENSSH PRIVATE KEY-----\nabc\n-----END OPENSSH PRIVATE KEY-----', 'abc\n'],
      ['tskey-auth-kAbCdEf123456-XYZ', 'kAbCdEf123456'],
      ['DB_PASSWORD: correct-horse', 'correct-horse'],
    ];
    for (const [input, secret] of samples) assert.ok(!redactText(input).includes(secret), `leaked: ${input} → ${redactText(input)}`);
    assert.equal(redactText('normal log line, 200 OK in 12ms'), 'normal log line, 200 OK in 12ms');
  });
});

describe('alerts', () => {
  test('fire after the configured duration and resolve when cleared', () => {
    const db = openDatabase(':memory:');
    let now = 0;
    const a = new AlertEngine({ db, clock: () => now });
    const events = [];
    a.on('alert', (e) => events.push(e.type));
    const s = (temp) => ({ summary: { cpuPercent: 10, tempC: temp, memUsedPercent: 10, rootDiskUsedPercent: 10 } });
    a.evaluate(s(80));
    now = 30_000; a.evaluate(s(80));
    assert.deepEqual(events, [], 'default temp rule requires 60s');
    now = 61_000; a.evaluate(s(80));
    assert.deepEqual(events, ['opened']);
    now = 62_000; a.evaluate(s(80));
    assert.equal(a.list({ open: true }).length, 1, 'no duplicate alerts');
    now = 63_000; a.evaluate(s(60));
    assert.deepEqual(events, ['opened', 'resolved']);
    a.evaluate({ summary: { cpuPercent: null, tempC: null, memUsedPercent: null, rootDiskUsedPercent: null } });
    assert.equal(a.list({ open: true }).length, 0, 'missing data never raises alerts');
  });
});

describe('configuration', () => {
  test('refuses to bind publicly in production and validates values', () => {
    assert.throws(() => loadConfig({ file: null, env: {}, overrides: { host: '0.0.0.0' } }), /non-loopback/);
    assert.throws(() => loadConfig({ file: null, env: {}, overrides: { port: 99999 } }), /port/);
    const c = loadConfig({ file: null, env: { PIPILOT_PORT: '7400' } });
    assert.equal(c.port, 7400);
    assert.equal(c.telemetry.intervalMs, 2000);
    assert.equal(c.dbPath.replace(/\\/g, '/'), '/var/lib/pipilot/pipilot.db');
  });
});
