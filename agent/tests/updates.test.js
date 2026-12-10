import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { buildTestApp } from './helpers.js';

/** A fake "APK": zip magic followed by random bytes (the agent only checks the zip header and size). */
const fakeApk = (n = 4096) => Buffer.concat([Buffer.from([0x50, 0x4b, 0x03, 0x04]), crypto.randomBytes(n)]);
const sha = (b) => crypto.createHash('sha256').update(b).digest('hex');

describe('android update channel', () => {
  let t; let owner; let viewer;
  before(async () => { t = await buildTestApp(); owner = await t.pair('owner'); viewer = await t.pair('viewer'); });
  after(() => t.close());

  const publish = (who, body, q = 'versionCode=2&versionName=1.0.1&notes=Fixes') => t.app.inject({
    method: 'PUT', url: `/api/v1/updates/android?${q}`, payload: body,
    headers: { ...who.headers, 'content-type': 'application/octet-stream' },
  });

  it('reports no update before anything is published', async () => {
    const r = await t.app.inject({ url: '/api/v1/updates/android', headers: viewer.headers });
    assert.equal(r.statusCode, 200);
    assert.equal(r.json().data.latest, null);
    assert.equal((await t.app.inject({ url: '/api/v1/updates/android/apk', headers: viewer.headers })).statusCode, 404);
  });

  it('only owners can publish; non-APK uploads are refused', async () => {
    assert.equal((await publish(viewer, fakeApk())).statusCode, 403);
    const bad = await publish(owner, Buffer.alloc(5000, 1));
    assert.equal(bad.statusCode, 400);
    assert.match(bad.json().error.message, /not an APK/);
    assert.equal((await publish(owner, fakeApk(), 'versionCode=2&versionName=bad name')).statusCode, 400);
    assert.equal(fs.readdirSync(path.join(t.config.dataDir, 'updates', 'android')).filter((f) => f.startsWith('.upload')).length, 0, 'temp files cleaned');
  });

  it('publishes, serves metadata and the exact bytes, and audits', async () => {
    const apk = fakeApk(20_000);
    const r = await publish(owner, apk);
    assert.equal(r.statusCode, 201, r.body);
    const latest = r.json().data.latest;
    assert.deepEqual([latest.versionCode, latest.versionName, latest.sha256, latest.size, latest.notes], [2, '1.0.1', sha(apk), apk.length, 'Fixes']);
    assert.equal(latest.file, undefined, 'server path is not exposed');

    const m = await t.app.inject({ url: '/api/v1/updates/android', headers: viewer.headers });
    assert.equal(m.json().data.latest.sha256, sha(apk));
    const dl = await t.app.inject({ url: '/api/v1/updates/android/apk', headers: viewer.headers });
    assert.equal(dl.statusCode, 200);
    assert.equal(dl.headers['x-sha256'], sha(apk));
    assert.equal(dl.headers['content-type'], 'application/vnd.android.package-archive');
    assert.ok(dl.rawPayload.equals(apk));
    const actions = t.db.prepare("SELECT action FROM audit_logs WHERE action LIKE 'updates.%'").all().map((a) => a.action);
    assert.ok(actions.includes('updates.publish') && actions.includes('updates.download'));
  });

  it('requires a higher versionCode and keeps only the newest two APKs', async () => {
    assert.equal((await publish(owner, fakeApk(), 'versionCode=2&versionName=1.0.1')).statusCode, 409);
    assert.equal((await publish(owner, fakeApk(), 'versionCode=3&versionName=1.0.2')).statusCode, 201);
    assert.equal((await publish(owner, fakeApk(), 'versionCode=4&versionName=1.0.3')).statusCode, 201);
    const apks = fs.readdirSync(path.join(t.config.dataDir, 'updates', 'android')).filter((f) => f.endsWith('.apk')).sort();
    assert.deepEqual(apks, ['pipilot-3.apk', 'pipilot-4.apk']);
  });

  it('requires authentication', async () => {
    assert.equal((await t.app.inject({ url: '/api/v1/updates/android' })).statusCode, 401);
    assert.equal((await t.app.inject({ url: '/api/v1/updates/android/apk' })).statusCode, 401);
  });
});
