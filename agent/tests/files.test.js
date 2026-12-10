import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { buildTestApp, tmpDir } from './helpers.js';

describe('file manager sandbox', () => {
  let t, owner, operator, base, outside;
  before(async () => {
    base = tmpDir('pipilot-files-');
    outside = tmpDir('pipilot-outside-');
    fs.mkdirSync(path.join(base, 'rw', 'sub'), { recursive: true });
    fs.mkdirSync(path.join(base, 'ro'), { recursive: true });
    fs.writeFileSync(path.join(base, 'rw', 'hello.txt'), 'hello');
    fs.writeFileSync(path.join(base, 'rw', '.env'), 'API_KEY=x');
    fs.writeFileSync(path.join(base, 'rw', 'id_rsa'), 'key');
    fs.writeFileSync(path.join(base, 'ro', 'readme.md'), '# ro');
    fs.writeFileSync(path.join(outside, 'secret.txt'), 'outside');
    t = await buildTestApp({ configExtra: { files: { roots: [{ name: 'data', path: path.join(base, 'rw'), mode: 'rw' }, { name: 'docs', path: path.join(base, 'ro'), mode: 'ro' }], maxUploadBytes: 1024 } } });
    owner = await t.pair('owner');
    operator = await t.pair('operator');
  });
  after(async () => { await t.close(); });

  const get = (url, who = owner) => t.app.inject({ method: 'GET', url, headers: who.headers });

  test('lists and reads inside a root', async () => {
    const l = await get('/api/v1/files/list?root=data&path=');
    assert.equal(l.statusCode, 200);
    assert.deepEqual(l.json().data.entries.map((e) => e.name).filter((n) => !n.startsWith('.')).sort(), ['hello.txt', 'id_rsa', 'sub']);
    const r = await get('/api/v1/files/content?root=data&path=hello.txt', operator);
    assert.equal(r.json().data.content, 'hello');
    assert.equal(r.json().data.sha256, crypto.createHash('sha256').update('hello').digest('hex'));
  });

  test('blocks traversal, absolute paths and unknown roots', async () => {
    for (const p of ['../outside', '..%2F..%2Fetc%2Fpasswd', 'sub/../../ro/readme.md', '/etc/passwd', 'C:/Windows/win.ini', '\\\\server\\share']) {
      const r = await get(`/api/v1/files/content?root=data&path=${encodeURIComponent(decodeURIComponent(p))}`);
      assert.ok([400, 403].includes(r.statusCode), `${p} → ${r.statusCode}`);
    }
    assert.equal((await get('/api/v1/files/list?root=etc&path=')).statusCode, 404);
  });

  test('denies credential files even inside a permitted root', async () => {
    assert.equal((await get('/api/v1/files/content?root=data&path=.env')).statusCode, 403);
    assert.equal((await get('/api/v1/files/content?root=data&path=id_rsa')).statusCode, 403);
    assert.equal((await get('/api/v1/files/download?root=data&path=.env')).statusCode, 403);
  });

  test('directory symlink (junction) escape is blocked', async () => {
    // 'junction' needs no privileges on Windows and is a normal dir symlink on Linux.
    fs.symlinkSync(outside, path.join(base, 'rw', 'escape'), 'junction');
    assert.equal((await get('/api/v1/files/content?root=data&path=escape/secret.txt')).statusCode, 403);
    assert.equal((await get('/api/v1/files/list?root=data&path=escape')).statusCode, 403);
    const w = await t.app.inject({ method: 'PUT', url: '/api/v1/files/content', headers: owner.headers, payload: { root: 'data', path: 'escape/new.txt', content: 'x' } });
    assert.equal(w.statusCode, 403);
    assert.ok(!fs.existsSync(path.join(outside, 'new.txt')));
  });

  test('file symlink escape is blocked', async (ctx) => {
    try {
      fs.symlinkSync(path.join(outside, 'secret.txt'), path.join(base, 'rw', 'link.txt'));
    } catch (err) {
      if (err.code === 'EPERM') return ctx.skip('file symlinks need Developer Mode/admin on Windows; runs on Linux CI');
      throw err;
    }
    assert.equal((await get('/api/v1/files/content?root=data&path=link.txt')).statusCode, 403);
  });

  test('writes: rw roots only, atomic, optimistic concurrency', async () => {
    const put = (payload) => t.app.inject({ method: 'PUT', url: '/api/v1/files/content', headers: owner.headers, payload });
    assert.equal((await put({ root: 'docs', path: 'readme.md', content: 'x' })).statusCode, 403);
    const sha = crypto.createHash('sha256').update('hello').digest('hex');
    assert.equal((await put({ root: 'data', path: 'hello.txt', content: 'v2', expectedSha256: sha })).statusCode, 200);
    assert.equal(fs.readFileSync(path.join(base, 'rw', 'hello.txt'), 'utf8'), 'v2');
    const stale = await put({ root: 'data', path: 'hello.txt', content: 'v3', expectedSha256: sha });
    assert.equal(stale.statusCode, 409);
    assert.equal(fs.readFileSync(path.join(base, 'rw', 'hello.txt'), 'utf8'), 'v2');
    assert.ok(!fs.readdirSync(path.join(base, 'rw')).some((f) => f.endsWith('.tmp')), 'no temp files left');
  });

  test('mkdir, rename and upload limits', async () => {
    const post = (url, payload) => t.app.inject({ method: 'POST', url, headers: owner.headers, payload });
    assert.equal((await post('/api/v1/files/mkdir', { root: 'data', path: 'newdir' })).statusCode, 200);
    assert.equal((await post('/api/v1/files/rename', { root: 'data', from: 'hello.txt', to: 'newdir/hello.txt' })).statusCode, 200);
    assert.equal((await post('/api/v1/files/rename', { root: 'data', from: 'newdir/hello.txt', to: '../escaped.txt' })).statusCode, 403);
    const up = (body) => t.app.inject({ method: 'PUT', url: '/api/v1/files/upload?root=data&path=newdir/blob.bin', headers: { ...owner.headers, 'content-type': 'application/octet-stream' }, payload: body });
    const ok = await up(Buffer.alloc(100, 1));
    assert.equal(ok.statusCode, 200);
    assert.equal(ok.json().data.size, 100);
    assert.equal((await up(Buffer.alloc(10))).statusCode, 409, 'no silent overwrite');
    const big = await t.app.inject({ method: 'PUT', url: '/api/v1/files/upload?root=data&path=big.bin', headers: { ...owner.headers, 'content-type': 'application/octet-stream' }, payload: Buffer.alloc(5000) });
    assert.equal(big.statusCode, 413);
    assert.ok(!fs.existsSync(path.join(base, 'rw', 'big.bin')));
  });
});
