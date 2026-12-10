import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { buildTestApp } from './helpers.js';
import { signToken, verifyToken, normalizePairingCode } from '../src/auth/tokens.js';
import { AI_CAPABILITIES, ROLE_CAPABILITIES } from '../src/auth/capabilities.js';

describe('authentication', () => {
  let t;
  before(async () => { t = await buildTestApp(); });
  after(async () => { await t.close(); });

  test('pairing issues tokens; code is single-use; stored only as hash', async () => {
    const { code } = t.ctx.auth.createPairingCode({ role: 'owner' });
    assert.match(code, /^[0-9A-Z]{4}-[0-9A-Z]{4}$/);
    const stored = t.db.prepare('SELECT code_hash FROM pairing_codes').all().map((r) => r.code_hash);
    assert.ok(!stored.some((h) => h.includes(code.replace('-', ''))));
    const r1 = await t.app.inject({ method: 'POST', url: '/api/v1/auth/pair', payload: { code: code.toLowerCase(), deviceName: 'Pixel' } });
    assert.equal(r1.statusCode, 200);
    const d = r1.json().data;
    assert.ok(d.accessToken && d.refreshToken);
    assert.equal(d.device.role, 'owner');
    const r2 = await t.app.inject({ method: 'POST', url: '/api/v1/auth/pair', payload: { code, deviceName: 'Other' } });
    assert.equal(r2.statusCode, 401);
    // Refresh token is never stored in plaintext.
    const rows = t.db.prepare('SELECT refresh_token_hash FROM sessions').all();
    assert.ok(rows.every((r) => r.refresh_token_hash !== d.refreshToken && r.refresh_token_hash.length === 64));
  });

  test('missing, malformed, forged and wrong-type tokens are rejected', async () => {
    for (const authorization of [undefined, 'Bearer', 'Bearer abc', 'Basic xyz', `Bearer ${signToken({ iss: 'pipilot', typ: 'access', sub: 'x', sid: 'y', exp: 9e9 }, crypto.randomBytes(32))}`]) {
      const r = await t.app.inject({ method: 'GET', url: '/api/v1/system/overview', headers: authorization ? { authorization } : {} });
      assert.equal(r.statusCode, 401, `accepted ${authorization}`);
      assert.equal(r.json().error.code, 'UNAUTHORIZED');
    }
  });

  test('token verification: expiry, tamper, alg confusion', () => {
    const key = crypto.randomBytes(32);
    const tok = signToken({ iss: 'pipilot', typ: 'access', sub: 'd', sid: 's', exp: 1000 }, key);
    assert.ok(verifyToken(tok, key, { nowSec: 999 }));
    assert.equal(verifyToken(tok, key, { nowSec: 1000 }), null);
    const [h, p, s] = tok.split('.');
    const evil = Buffer.from(JSON.stringify({ iss: 'pipilot', typ: 'access', sub: 'admin', sid: 's', exp: 1000 })).toString('base64url');
    assert.equal(verifyToken(`${h}.${evil}.${s}`, key, { nowSec: 1 }), null);
    const none = Buffer.from(JSON.stringify({ alg: 'none', typ: 'JWT' })).toString('base64url');
    assert.equal(verifyToken(`${none}.${p}.`, key, { nowSec: 1 }), null);
    assert.equal(verifyToken(signToken({ iss: 'pipilot', typ: 'refresh', exp: 1000 }, key), key, { nowSec: 1 }), null);
  });

  test('refresh rotates; reusing an old refresh token revokes the whole family', async () => {
    const t = await buildTestApp({ configExtra: { auth: { refreshReuseGraceSec: 0 } } }); // grace disabled = strict theft detection
    const dev = await t.pair('operator');
    const r1 = await t.app.inject({ method: 'POST', url: '/api/v1/auth/refresh', payload: { refreshToken: dev.refreshToken } });
    assert.equal(r1.statusCode, 200);
    const next = r1.json().data;
    assert.notEqual(next.refreshToken, dev.refreshToken);
    // Old access token still valid until revocation event:
    const ok1 = await t.app.inject({ method: 'GET', url: '/api/v1/auth/me', headers: { authorization: `Bearer ${next.accessToken}` } });
    assert.equal(ok1.statusCode, 200);
    // Replay the rotated token (theft scenario) → whole family revoked.
    const replay = await t.app.inject({ method: 'POST', url: '/api/v1/auth/refresh', payload: { refreshToken: dev.refreshToken } });
    assert.equal(replay.statusCode, 401);
    const later = await t.app.inject({ method: 'POST', url: '/api/v1/auth/refresh', payload: { refreshToken: next.refreshToken } });
    assert.equal(later.statusCode, 401, 'legit token of the same family also revoked');
    const me = await t.app.inject({ method: 'GET', url: '/api/v1/auth/me', headers: { authorization: `Bearer ${next.accessToken}` } });
    assert.equal(me.statusCode, 401, 'access tokens of revoked sessions stop working immediately');
    const audit = t.db.prepare("SELECT * FROM audit_logs WHERE action = 'auth.refresh' AND outcome = 'denied'").all();
    assert.ok(audit.some((a) => a.detail.includes('reuse')));
    await t.close();
  });

  test('a replay inside the grace window recovers a lost refresh response instead of signing the device out', async () => {
    let now = 1_800_000_000_000;
    const t = await buildTestApp({ clock: () => now });
    const dev = await t.pair('operator');
    const refresh = (rt) => t.app.inject({ method: 'POST', url: '/api/v1/auth/refresh', payload: { refreshToken: rt } });
    const r1 = await refresh(dev.refreshToken); // server rotated, client "lost" this response
    assert.equal(r1.statusCode, 200);
    now += 30_000;
    const r2 = await refresh(dev.refreshToken); // client retries with the old token
    assert.equal(r2.statusCode, 200, 'recovered');
    const next = r2.json().data;
    assert.notEqual(next.refreshToken, r1.json().data.refreshToken);
    assert.equal((await refresh(next.refreshToken)).statusCode, 200, 'chain continues');
    // The superseded successor must not be a second live chain after grace.
    now += 3_600_000;
    assert.equal((await refresh(r1.json().data.refreshToken)).statusCode, 401);
    await t.close();
  });

  test('logout and device revocation invalidate access immediately', async () => {
    const a = await t.pair('viewer');
    const out = await t.app.inject({ method: 'POST', url: '/api/v1/auth/logout', headers: a.headers });
    assert.equal(out.statusCode, 200);
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/auth/me', headers: a.headers })).statusCode, 401);

    const owner = await t.pair('owner');
    const b = await t.pair('viewer');
    const rev = await t.app.inject({ method: 'DELETE', url: `/api/v1/auth/devices/${b.device.id}`, headers: owner.headers });
    assert.equal(rev.statusCode, 200);
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/auth/me', headers: b.headers })).statusCode, 401);
    assert.equal((await t.app.inject({ method: 'POST', url: '/api/v1/auth/refresh', payload: { refreshToken: b.refreshToken } })).statusCode, 401);
  });

  test('pairing code normalisation tolerates ambiguous characters', () => {
    assert.equal(normalizePairingCode('ab0o-1il-'), 'AB00111');
  });
});

describe('pairing brute force protection', () => {
  test('pair endpoint is rate limited', async () => {
    const t = await buildTestApp({ configExtra: { rateLimit: { pairMax: 5 } } });
    try {
      const codes = [];
      for (let i = 0; i < 7; i++) {
        const r = await t.app.inject({ method: 'POST', url: '/api/v1/auth/pair', payload: { code: `ZZZZ-ZZZ${i}`, deviceName: 'x' } });
        codes.push(r.statusCode);
      }
      assert.deepEqual(codes.slice(0, 5), [401, 401, 401, 401, 401]);
      assert.equal(codes[6], 429);
    } finally { await t.close(); }
  });
});

describe('authorization', () => {
  let t, viewer, operator, owner;
  before(async () => {
    t = await buildTestApp();
    [viewer, operator, owner] = [await t.pair('viewer'), await t.pair('operator'), await t.pair('owner')];
  });
  after(async () => { await t.close(); });

  test('viewer can read but not control, and denials are audited', async () => {
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/system/overview', headers: viewer.headers })).statusCode, 200);
    const reg = await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: owner.headers, payload: { kind: 'systemd', ref: 'pipilot-demo.service', owner: 'pipilot', permissions: ['restart'] } });
    assert.equal(reg.statusCode, 201);
    const id = reg.json().data.id;
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/services/${id}/actions`, headers: viewer.headers, payload: { action: 'restart' } });
    assert.equal(r.statusCode, 403);
    const denied = t.db.prepare("SELECT * FROM audit_logs WHERE outcome = 'denied' AND actor_id = ?").all(viewer.device.id);
    assert.ok(denied.length >= 1);
  });

  test('operator cannot register services, manage devices, use files:write or read audit', async () => {
    const tries = [
      ['POST', '/api/v1/services/registry', { kind: 'systemd', ref: 'x.service' }],
      ['GET', '/api/v1/auth/devices'],
      ['POST', '/api/v1/auth/pairing-codes', { role: 'owner' }],
      ['PUT', '/api/v1/files/content', { root: 'x', path: 'a', content: 'b' }],
      ['GET', '/api/v1/audit'],
    ];
    for (const [method, url, payload] of tries) {
      const r = await t.app.inject({ method, url, headers: operator.headers, payload });
      assert.equal(r.statusCode, 403, `${method} ${url}`);
    }
  });

  test('operator cannot escalate by pairing a new owner device', async () => {
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/auth/pairing-codes', headers: operator.headers, payload: { role: 'owner' } });
    assert.equal(r.statusCode, 403);
  });

  test('device restriction can only narrow role capabilities', () => {
    t.ctx.auth.restrictDevice(owner.device.id, ['system:read', 'terminal:use', 'not:a:cap']);
    const p = t.ctx.auth.authenticate(owner.accessToken);
    assert.deepEqual(p.capabilities.sort(), ['system:read', 'terminal:use']);
    t.ctx.auth.restrictDevice(owner.device.id, null);
  });

  test('AI capability set is read-only and contains no control or policy capability', () => {
    for (const forbidden of ['services:control', 'docker:control', 'files:write', 'terminal:use', 'devices:manage', 'settings:write', 'services:register', 'backups:restore', 'deployments:approve']) {
      assert.ok(!AI_CAPABILITIES.includes(forbidden), forbidden);
    }
    assert.ok(Object.isFrozen(AI_CAPABILITIES) && Object.isFrozen(ROLE_CAPABILITIES.owner));
  });
});
