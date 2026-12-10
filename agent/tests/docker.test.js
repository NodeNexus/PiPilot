import { test, describe, before, after } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import path from 'node:path';
import crypto from 'node:crypto';
import { createDockerAdapter, demuxDockerLogs, computeContainerStats } from '../src/adapters/docker.js';
import { buildTestApp, tmpDir } from './helpers.js';

/** A fake Docker Engine API served on a unix socket (or a named pipe on Windows). */
function startFakeDocker() {
  const calls = [];
  const containers = {
    web: { Id: 'a'.repeat(64), Name: '/web', State: { Status: 'running', Running: true }, Config: { Image: 'nginx:1.27', Env: ['SECRET=abc'], Labels: {} }, HostConfig: { RestartPolicy: { Name: 'unless-stopped' } }, NetworkSettings: { Ports: {}, Networks: { bridge: {} } }, Mounts: [] },
    unistick_db: { Id: 'b'.repeat(64), Name: '/unistick_db', State: { Status: 'running' }, Config: { Image: 'redis', Env: [] }, HostConfig: {}, NetworkSettings: {}, Mounts: [] },
  };
  const frame = (stream, text) => {
    const b = Buffer.alloc(8 + Buffer.byteLength(text));
    b[0] = stream; b.writeUInt32BE(Buffer.byteLength(text), 4); b.write(text, 8);
    return b;
  };
  const server = http.createServer((req, res) => {
    calls.push(`${req.method} ${req.url}`);
    const send = (code, body) => { res.writeHead(code, { 'content-type': 'application/json' }); res.end(body == null ? '' : JSON.stringify(body)); };
    if (req.url === '/version') return send(200, { Version: '29.1.0', ApiVersion: '1.52', Arch: 'arm64', Os: 'linux' });
    const m = /^\/v1\.52(\/.*)$/.exec(req.url);
    if (!m) return send(400, { message: 'client version too old' });
    const p = m[1];
    if (p === '/containers/json?all=true') return send(200, Object.values(containers).map((c) => ({ Id: c.Id, Names: [c.Name], Image: c.Config.Image, State: 'running', Status: 'Up', Created: 1700000000, Ports: [] })));
    const cm = /^\/containers\/([^/?]+)\/(json|start|stop|restart|logs|stats)/.exec(p);
    if (cm) {
      const c = Object.values(containers).find((x) => x.Id === cm[1] || x.Name === `/${cm[1]}` || x.Id.startsWith(cm[1]));
      if (!c) return send(404, { message: `No such container: ${cm[1]}` });
      if (cm[2] === 'json') return send(200, c);
      if (cm[2] === 'logs') { res.writeHead(200); return res.end(Buffer.concat([frame(1, '2026-01-01T00:00:00.000Z hello token=abcdefgh123\n'), frame(2, '2026-01-01T00:00:01.000Z oops\n')])); }
      if (cm[2] === 'stats') return send(200, { cpu_stats: { cpu_usage: { total_usage: 300 }, system_cpu_usage: 2000, online_cpus: 4 }, precpu_stats: { cpu_usage: { total_usage: 100 }, system_cpu_usage: 1000 }, memory_stats: { usage: 1000, limit: 5000, stats: { inactive_file: 200 } } });
      res.writeHead(204); return res.end();
    }
    send(404, { message: 'not found' });
  });
  const socketPath = process.platform === 'win32' ? `\\\\.\\pipe\\pipilot-test-${crypto.randomUUID()}` : path.join(tmpDir(), 'docker.sock');
  return new Promise((resolve) => server.listen(socketPath, () => resolve({ server, socketPath, calls })));
}

describe('docker adapter', () => {
  let fake, docker;
  before(async () => { fake = await startFakeDocker(); docker = createDockerAdapter({ socketPath: fake.socketPath }); });
  after(() => fake.server.close());

  test('negotiates the API version from the daemon', async () => {
    const list = await docker.listContainers();
    assert.equal(list.length, 2);
    assert.ok(fake.calls.includes('GET /version'));
    assert.ok(fake.calls.some((c) => c.startsWith('GET /v1.52/containers/json')));
  });

  test('inspect strips environment variables', async () => {
    const c = await docker.inspectContainer('web');
    assert.equal(c.envVarCount, 1);
    assert.ok(!JSON.stringify(c).includes('SECRET=abc'));
  });

  test('rejects invalid references before calling Docker', async () => {
    const before = fake.calls.length;
    for (const ref of ['../../images', 'web/../x', '-x', 'a b', 'x?all=1']) await assert.rejects(docker.inspectContainer(ref), /Invalid Docker resource/);
    assert.equal(fake.calls.length, before);
  });

  test('logs are demultiplexed and timestamped', async () => {
    const logs = await docker.logs('web');
    assert.equal(logs.length, 2);
    assert.equal(logs[1].level, 'error');
    assert.equal(logs[0].ts, Date.parse('2026-01-01T00:00:00.000Z'));
  });

  test('stats math', () => {
    const s = computeContainerStats({ cpu_stats: { cpu_usage: { total_usage: 300 }, system_cpu_usage: 2000, online_cpus: 4 }, precpu_stats: { cpu_usage: { total_usage: 100 }, system_cpu_usage: 1000 }, memory_stats: { usage: 1000, limit: 5000, stats: { inactive_file: 200 } } });
    assert.equal(s.cpuPercent, 80);
    assert.equal(s.memoryBytes, 800);
    assert.equal(demuxDockerLogs(Buffer.from('plain tty output'))[0].text, 'plain tty output');
  });

  test('unreachable docker reports UNAVAILABLE', async () => {
    const d = createDockerAdapter({ socketPath: process.platform === 'win32' ? '\\\\.\\pipe\\nope-nope' : '/nonexistent/docker.sock' });
    await assert.rejects(d.listContainers(), (e) => e.statusCode === 503);
  });
});

describe('docker routes enforce container authorization', () => {
  let fake, t, owner;
  before(async () => {
    fake = await startFakeDocker();
    t = await buildTestApp({ docker: createDockerAdapter({ socketPath: fake.socketPath }) });
    owner = await t.pair('owner');
  });
  after(async () => { await t.close(); fake.server.close(); });

  const act = (ref, action) => t.app.inject({ method: 'POST', url: `/api/v1/docker/containers/${ref}/actions`, headers: owner.headers, payload: { action } });

  test('unregistered existing containers cannot be controlled, even by the owner', async () => {
    const r = await act('unistick_db', 'stop');
    assert.equal(r.statusCode, 403);
    assert.ok(!fake.calls.some((c) => c.includes('/stop')));
  });

  test('registered unprotected containers can be controlled by ID or name, with audit', async () => {
    await t.app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: owner.headers, payload: { kind: 'docker', ref: 'web', owner: 'pipilot', permissions: ['restart'] } });
    const r = await act('a'.repeat(12), 'restart');
    assert.equal(r.statusCode, 200);
    assert.ok(fake.calls.includes(`POST /v1.52/containers/${'a'.repeat(64)}/restart?t=20`));
    assert.equal((await act('web', 'stop')).statusCode, 403, 'stop not in permissions');
  });

  test('container list marks protection state; logs require registration and are redacted', async () => {
    const list = (await t.app.inject({ method: 'GET', url: '/api/v1/docker/containers', headers: owner.headers })).json().data;
    assert.equal(list.find((c) => c.name === 'unistick_db').protected, true);
    assert.equal(list.find((c) => c.name === 'web').protected, false);
    assert.equal((await t.app.inject({ method: 'GET', url: '/api/v1/docker/containers/unistick_db/logs', headers: owner.headers })).statusCode, 403);
    const logs = await t.app.inject({ method: 'GET', url: '/api/v1/docker/containers/web/logs', headers: owner.headers });
    assert.equal(logs.statusCode, 200);
    assert.ok(!logs.body.includes('abcdefgh123'));
  });
});
