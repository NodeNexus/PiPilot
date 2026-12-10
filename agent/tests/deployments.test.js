import { describe, it, before, after } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { buildTestApp, waitFor, approvalKey, fakeSystemd } from './helpers.js';
import { createSources, VersionNotFoundError } from '../src/deployment/sources.js';
import { checkAdmission } from '../src/deployment/admission.js';
import { renderUnit } from '../src/deployment/nativeEngine.js';
import { safeExec } from '../src/adapters/exec.js';
import { createSettings } from '../src/settings/settings.js';
import { openDatabase } from '../src/database/db.js';

const JAR = Buffer.from('fake minecraft server jar contents');
const JAR_SHA1 = crypto.createHash('sha1').update(JAR).digest('hex');
const DIGEST = `sha256:${'ab'.repeat(32)}`;

/** Offline stand-in for Mojang piston-meta, Docker Hub and GitHub. Records every URL. */
function fakeUpstream() {
  const urls = [];
  const json = (body, status = 200, headers = {}) => new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json', ...headers } });
  const images = { 'louislam/uptime-kuma': ['1.23.16', '2.0.0'], 'library/nginx': ['1.27.3'], 'itzg/minecraft-server': ['java21'], 'library/amd64only': ['1.0'] };
  const fetchImpl = async (url) => {
    url = String(url);
    urls.push(url);
    const u = new URL(url);
    if (u.host === 'piston-meta.mojang.com' && u.pathname.endsWith('version_manifest_v2.json')) {
      return json({ latest: { release: '1.21.4' }, versions: [
        { id: '1.21.4', type: 'release', url: 'https://piston-meta.mojang.com/v1/packages/x/1.21.4.json' },
        { id: '1.21.3', type: 'release', url: 'https://piston-meta.mojang.com/v1/packages/x/1.21.3.json' },
        { id: '24w14a', type: 'snapshot', url: 'https://piston-meta.mojang.com/v1/packages/x/24w14a.json' },
      ] });
    }
    if (u.host === 'piston-meta.mojang.com') return json({ javaVersion: { majorVersion: 21 }, downloads: { server: { url: 'https://piston-data.mojang.com/v1/objects/abc/server.jar', sha1: JAR_SHA1, size: JAR.length } } });
    if (u.host === 'piston-data.mojang.com') return new Response(JAR);
    if (u.host === 'auth.docker.io') return json({ token: 'anon-token' });
    if (u.host === 'registry-1.docker.io') {
      const [, , repo1, repo2, , tag] = u.pathname.split('/');
      const repo = `${repo1}/${repo2}`;
      if (!images[repo]?.includes(tag)) return json({ errors: [{ code: 'MANIFEST_UNKNOWN' }] }, 404);
      const platforms = repo === 'library/amd64only' ? [{ os: 'linux', architecture: 'amd64' }] : [{ os: 'linux', architecture: 'amd64' }, { os: 'linux', architecture: 'arm64', variant: 'v8' }];
      return json({ manifests: platforms.map((p) => ({ digest: 'sha256:00', platform: p })) }, 200, { 'docker-content-digest': DIGEST });
    }
    if (u.host === 'hub.docker.com') {
      const repo = u.pathname.split('/').slice(3, 5).join('/');
      return json({ results: (images[repo] ?? []).map((name) => ({ name })) });
    }
    return json({ message: 'Not Found' }, 404);
  };
  return { fetchImpl, urls };
}

/** In-memory Docker Engine with the adapter's surface. */
function fakeDocker() {
  const containers = new Map();
  const pulls = [];
  let n = 0;
  const find = (ref) => containers.get(ref) ?? [...containers.values()].find((c) => c.name === ref);
  return {
    containers, pulls, failNextStart: false, exitOnStart: false,
    async listContainers() {
      return [...containers.values()].map((c) => ({ id: c.id, name: c.name, image: c.body.Image, state: c.running ? 'running' : 'exited', status: '', labels: c.body.Labels ?? {}, ports: Object.values(c.body.HostConfig?.PortBindings ?? {}).flat().map((b) => ({ publicPort: Number(b.HostPort) })) }));
    },
    async pullImage(repo, digest) { pulls.push(`${repo}@${digest}`); },
    async createContainer(name, body) {
      if (!name.startsWith('pipilot-') || body.Labels?.['ai.pipilot.managed'] !== 'true') throw new Error('unmanaged create refused');
      if (find(name)) throw Object.assign(new Error('name in use'), { statusCode: 409 });
      const id = `c${++n}${'0'.repeat(20)}`;
      containers.set(id, { id, name, body, running: false });
      return { id };
    },
    async containerState(ref) {
      const c = find(ref);
      if (!c) throw Object.assign(new Error('no such container'), { statusCode: 404 });
      return { id: c.id, running: c.running, status: c.running ? 'running' : 'exited', health: null, exitCode: c.running ? 0 : 1, restartCount: 0, labels: c.body.Labels };
    },
    async action(ref, action) { const c = find(ref); if (!c) throw Object.assign(new Error('no such container'), { statusCode: 404 }); c.running = action === 'start' ? !this.exitOnStart : action === 'stop' ? false : c.running; },
    async renameManagedContainer(ref, newName) { find(ref).name = newName; },
    async removeManagedContainer(ref) { const c = find(ref); if (c) containers.delete(c.id); },
    async inspectContainer(ref) { const c = find(ref); return { id: c.id, name: c.name, state: { Status: c.running ? 'running' : 'exited', ExitCode: 0 }, labels: c.body.Labels }; },
    watchEvents() { return () => {}; },
  };
}

const settingsStub = (over = {}) => ({ get: (k) => ({ 'resources.reserveMemoryMb': 2048, 'resources.reserveDiskMb': 4096, 'resources.maxDeploymentMemoryPct': 50, ...over })[k] });

describe('upstream version verification', () => {
  const { fetchImpl, urls } = fakeUpstream();
  const sources = createSources({ fetchImpl });

  it('resolves exact Minecraft versions with Java requirement and server checksum', async () => {
    const r = await sources.minecraftJava('1.21.4');
    assert.equal(r.javaMajor, 21);
    assert.equal(r.server.sha1, JAR_SHA1);
    assert.equal((await sources.minecraftJava('latest-release')).version, '1.21.4');
  });

  it('a non-existent version is reported with real alternatives, never substituted', async () => {
    await assert.rejects(sources.minecraftJava('1.99.9'), (e) => e instanceof VersionNotFoundError && e.details.available.includes('1.21.4') && !e.details.available.includes('24w14a'));
    await assert.rejects(sources.dockerHubImage('louislam/uptime-kuma', '9.9.9'), (e) => e.code === 'VERSION_NOT_FOUND' && e.details.available.includes('1.23.16'));
  });

  it('Docker Hub lookups return digest and platforms; refs are validated before any request', async () => {
    const img = await sources.dockerHubImage('nginx', '1.27.3');
    assert.equal(img.digest, DIGEST);
    assert.ok(img.platforms.some((p) => p.architecture === 'arm64'));
    assert.ok(urls.some((u) => u.includes('/v2/library/nginx/manifests/1.27.3')));
    const before = urls.length;
    await assert.rejects(sources.dockerHubImage('../../etc', 'x'), /Invalid Docker Hub repository/);
    await assert.rejects(sources.dockerHubImage('nginx', 'a b'), /Invalid image tag/);
    assert.equal(urls.length, before);
  });
});

describe('admission control', () => {
  const GiB = 1024 ** 3;
  const snapshot = { memory: { total: 8 * GiB, available: 3 * GiB }, cpu: { cores: 4, load: { load1: 0.5 } }, thermal: { cpuCelsius: 50 } };
  const manifest = (over = {}) => ({ name: 'app', engine: 'docker', resources: { memoryMb: 512, cpus: 1, diskMb: 512 }, docker: { ports: [{ host: 8080, protocol: 'tcp' }] }, ...over });
  const base = { snapshot, settings: settingsStub(), dockerAvailable: true, dataDirFree: 50 * GiB };

  it('passes when resources and ports are free', () => {
    const r = checkAdmission(manifest(), base);
    assert.equal(r.ok, true, JSON.stringify(r.checks));
  });
  it('keeps the memory reserve for production services', () => {
    const r = checkAdmission(manifest({ resources: { memoryMb: 1500, cpus: 1, diskMb: 1 } }), base);
    assert.equal(r.ok, false);
    assert.match(r.checks.find((c) => c.name === 'memory').detail, /reserved/);
  });
  it('enforces the total PiPilot memory budget', () => {
    const r = checkAdmission(manifest(), { ...base, snapshot: { ...snapshot, memory: { total: 8 * GiB, available: 7 * GiB } }, reservations: [{ name: 'mc', memoryMb: 3800, ports: [] }] });
    assert.equal(r.checks.find((c) => c.name === 'memory-budget').status, 'fail');
  });
  it('refuses busy, published, reserved and protected ports', () => {
    assert.equal(checkAdmission(manifest(), { ...base, listening: [{ proto: 'tcp', address: '0.0.0.0', port: 8080 }] }).ok, false);
    assert.equal(checkAdmission(manifest(), { ...base, dockerPorts: [{ port: 8080, container: 'x' }] }).ok, false);
    assert.equal(checkAdmission(manifest(), { ...base, reservations: [{ name: 'other', memoryMb: 1, ports: [8080] }] }).ok, false);
    assert.equal(checkAdmission(manifest({ docker: { ports: [{ host: 7310, protocol: 'tcp' }] } }), base).ok, false);
  });
  it('refuses when memory or disk cannot be measured, and when Docker is down', () => {
    assert.equal(checkAdmission(manifest(), { ...base, snapshot: {} }).ok, false);
    assert.equal(checkAdmission(manifest(), { ...base, dataDirFree: null }).ok, false);
    assert.equal(checkAdmission(manifest(), { ...base, dockerAvailable: false }).ok, false);
  });
  it('high load and temperature are warnings, not blockers', () => {
    const r = checkAdmission(manifest(), { ...base, snapshot: { ...snapshot, cpu: { cores: 4, load: { load1: 8 } }, thermal: { cpuCelsius: 80 } } });
    assert.equal(r.ok, true);
    assert.deepEqual(r.checks.filter((c) => c.status === 'warn').map((c) => c.name).sort(), ['cpu-load', 'temperature']);
  });
});

describe('Docker deployments end to end (fake Docker, real engine and state machine)', () => {
  let t; let owner; let key; let docker; let health;
  before(async () => {
    docker = fakeDocker();
    health = { ok: true };
    t = await buildTestApp({
      docker,
      overrides: {
        fetch: fakeUpstream().fetchImpl,
        waitHealthy: async (h, { alive, onProgress }) => { const a = await alive(); onProgress?.({ detail: 'probe' }); return a.ok && health.ok ? { ok: true, detail: 'healthy' } : { ok: false, detail: a.ok ? 'connection refused' : a.detail }; },
      },
    });
    owner = await t.pair('owner');
    key = approvalKey();
    await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: key.publicKey } });
  });
  after(() => t.close());

  const plan = async (body) => {
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/deployments', headers: owner.headers, payload: body });
    assert.equal(r.statusCode, 202, r.body);
    return r.json().data;
  };
  const settle = (id, states) => waitFor(() => { const d = t.ctx.deployments.get(id); return states.includes(d.state) && d; }, { timeoutMs: 8000 });
  const approve = async (d) => {
    const a = t.db.prepare("SELECT * FROM approvals WHERE deployment_id = ? AND status = 'pending'").get(d.id);
    assert.ok(a, 'pending approval');
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    assert.equal(r.statusCode, 200, r.body);
    return r.json().data;
  };

  it('lists templates with JSON-schema parameters', async () => {
    const r = (await t.app.inject({ method: 'GET', url: '/api/v1/deployments/templates', headers: owner.headers })).json().data;
    assert.deepEqual(r.map((x) => x.key).sort(), ['generic-docker', 'gitea', 'minecraft-java', 'nginx-static', 'node-red', 'uptime-kuma']);
    assert.equal(r.find((x) => x.key === 'minecraft-java').params.properties.acceptEula.const, true);
  });

  it('plan → approval → execute → healthy → registered service', async () => {
    const d0 = await plan({ template: 'uptime-kuma', engine: 'docker', params: { name: 'kuma', version: '1.23.16', port: 3001 } });
    const d = await settle(d0.id, ['AWAITING_APPROVAL', 'FAILED']);
    assert.equal(d.state, 'AWAITING_APPROVAL', JSON.stringify(d.plan?.conflicts));
    assert.equal(d.plan.manifest.docker.digest, DIGEST);
    assert.match(d.plan.source, /louislam\/uptime-kuma:1\.23\.16@sha256:/);
    assert.ok(d.plan.checks.every((c) => c.status !== 'fail'));
    assert.equal(docker.containers.size, 0, 'nothing is created before approval');

    await approve(d);
    const done = await settle(d.id, ['COMPLETED', 'ROLLED_BACK', 'FAILED', 'AWAITING_MANUAL_RECOVERY']);
    assert.equal(done.state, 'COMPLETED', JSON.stringify(t.ctx.deployments.events(d.id).map((e) => e.message)));
    const c = [...docker.containers.values()][0];
    assert.equal(c.name, 'pipilot-kuma');
    assert.equal(c.body.Labels['ai.pipilot.managed'], 'true');
    assert.equal(c.body.HostConfig.Memory, 256 * 1048576);
    assert.deepEqual(c.body.HostConfig.SecurityOpt, ['no-new-privileges:true']);
    assert.match(c.body.Image, /@sha256:/);
    assert.match(c.body.HostConfig.Binds[0], /deployments\/kuma\/data:\/app\/data$/);
    assert.ok(fs.existsSync(path.join(t.config.dataDir, 'deployments', 'kuma', 'data')));
    assert.deepEqual(docker.pulls, [`louislam/uptime-kuma@${DIGEST}`]);
    const svc = t.ctx.registry.findByRef('docker', 'pipilot-kuma');
    assert.equal(svc.owner, 'pipilot');
    assert.equal(svc.protected, false);
    const events = t.ctx.deployments.events(d.id).map((e) => e.to_state ?? e.state);
    for (const s of ['INSPECTING', 'PLANNING', 'VALIDATING', 'AWAITING_APPROVAL', 'EXECUTING', 'VERIFYING', 'COMPLETED']) assert.ok(events.includes(s), `missing ${s}`);
  });

  it('a non-existent version fails planning with alternatives and creates no approval', async () => {
    const d0 = await plan({ template: 'uptime-kuma', engine: 'docker', params: { name: 'kuma2', version: '9.9.9', port: 3010 } });
    const d = await settle(d0.id, ['FAILED', 'AWAITING_APPROVAL']);
    assert.equal(d.state, 'FAILED');
    assert.deepEqual(d.plan.available, ['1.23.16', '2.0.0']);
    assert.equal(t.db.prepare('SELECT COUNT(*) n FROM approvals WHERE deployment_id = ?').get(d.id).n, 0);
  });

  it('a port already published by another container is rejected at admission', async () => {
    const d0 = await plan({ template: 'nginx-static', engine: 'docker', params: { name: 'site', version: '1.27.3', port: 3001 } });
    const d = await settle(d0.id, ['FAILED', 'AWAITING_APPROVAL']);
    assert.equal(d.state, 'FAILED');
    assert.ok(d.plan.conflicts.some((c) => /3001/.test(c)));
  });

  it('images without a build for the host architecture are refused', async () => {
    const arch = t.ctx.sampler.tick().system.arch;
    const hostIsAmd64 = ['x64', 'x86_64', 'amd64'].includes(arch);
    const d0 = await plan({ template: 'generic-docker', engine: 'docker', params: { name: 'amdonly', image: 'library/amd64only', version: '1.0' } });
    const d = await settle(d0.id, ['FAILED', 'AWAITING_APPROVAL']);
    assert.equal(d.state, hostIsAmd64 ? 'AWAITING_APPROVAL' : 'FAILED');
    if (d.state === 'AWAITING_APPROVAL') await t.app.inject({ method: 'POST', url: `/api/v1/deployments/${d.id}/cancel`, headers: owner.headers });
  });

  it('a failed health check rolls back automatically and keeps data', async () => {
    health.ok = false;
    const d0 = await plan({ template: 'uptime-kuma', engine: 'docker', params: { name: 'kuma3', version: '2.0.0', port: 3020 } });
    const d = await settle(d0.id, ['AWAITING_APPROVAL', 'FAILED']);
    await approve(d);
    const done = await settle(d.id, ['ROLLED_BACK', 'AWAITING_MANUAL_RECOVERY', 'COMPLETED']);
    health.ok = true;
    assert.equal(done.state, 'ROLLED_BACK');
    assert.equal([...docker.containers.values()].some((c) => c.name === 'pipilot-kuma3'), false);
    assert.ok(fs.existsSync(path.join(t.config.dataDir, 'deployments', 'kuma3', 'data')), 'persistent data kept');
    assert.ok(t.ctx.alerts.list({ open: true }).some((a) => a.kind === 'deployment_failure'));
    assert.match(done.error, /Health verification failed/);
  });

  it('cancel before execution makes no changes and invalidates the approval', async () => {
    const d0 = await plan({ template: 'uptime-kuma', engine: 'docker', params: { name: 'kuma4', version: '2.0.0', port: 3030 } });
    const d = await settle(d0.id, ['AWAITING_APPROVAL']);
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/deployments/${d.id}/cancel`, headers: owner.headers });
    assert.equal(r.json().data.state, 'CANCELLED');
    assert.equal(t.db.prepare('SELECT status FROM approvals WHERE deployment_id = ?').get(d.id).status, 'invalidated');
  });

  it('an approval cannot be replayed against a re-planned manifest', async () => {
    const d0 = await plan({ template: 'uptime-kuma', engine: 'docker', params: { name: 'kuma5', version: '2.0.0', port: 3040 } });
    const d = await settle(d0.id, ['AWAITING_APPROVAL']);
    const a = t.db.prepare("SELECT * FROM approvals WHERE deployment_id = ? AND status = 'pending'").get(d.id);
    // Tamper: the stored manifest changes after the user reviewed the plan.
    t.db.prepare('UPDATE deployments SET plan_hash = ? WHERE id = ?').run('9'.repeat(64), d.id);
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    assert.equal(r.statusCode, 403);
    assert.equal(t.ctx.deployments.get(d.id).state, 'AWAITING_APPROVAL');
    await t.app.inject({ method: 'POST', url: `/api/v1/deployments/${d.id}/cancel`, headers: owner.headers });
  });

  it('rollback of a completed deployment requires its own approval and keeps data', async () => {
    const d = t.db.prepare("SELECT id FROM deployments WHERE name = 'kuma' AND state = 'COMPLETED'").get();
    const req = await t.app.inject({ method: 'POST', url: `/api/v1/deployments/${d.id}/rollback-request`, headers: owner.headers });
    assert.equal(req.statusCode, 201);
    const a = req.json().data;
    const r = await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    assert.equal(r.statusCode, 200, r.body);
    const done = await settle(d.id, ['ROLLED_BACK', 'AWAITING_MANUAL_RECOVERY']);
    assert.equal(done.state, 'ROLLED_BACK');
    assert.equal([...docker.containers.values()].some((c) => c.name === 'pipilot-kuma'), false);
    assert.ok(!t.ctx.registry.findByRef('docker', 'pipilot-kuma'));
    assert.ok(fs.existsSync(path.join(t.config.dataDir, 'deployments', 'kuma', 'data')));
  });

  it('restart recovery never resumes half-executed work', async () => {
    const id = t.ctx.deployments.create({ name: 'crash', appKey: 'uptime-kuma', version: '1', engine: 'docker' }).id;
    for (const s of ['INSPECTING', 'PLANNING', 'VALIDATING', 'AWAITING_APPROVAL', 'EXECUTING']) t.ctx.deployments.transition(id, s, { message: s });
    t.ctx.deploymentService.recover();
    assert.equal(t.ctx.deployments.get(id).state, 'AWAITING_MANUAL_RECOVERY');
  });

  it('viewers and operators without approval rights cannot plan', async () => {
    const viewer = await t.pair('viewer');
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/deployments', headers: viewer.headers, payload: { template: 'uptime-kuma', engine: 'docker', params: {} } });
    assert.equal(r.statusCode, 403);
  });
});

describe('native deployments', () => {
  let t; let owner; let key; let helperCalls; let systemd;
  before(async () => {
    helperCalls = [];
    systemd = fakeSystemd();
    t = await buildTestApp({
      systemd,
      overrides: {
        fetch: fakeUpstream().fetchImpl,
        waitHealthy: async (h, { alive }) => alive(),
        exec: async (bin, args) => {
          if (bin === 'java') return { code: 0, stdout: '', stderr: 'openjdk version "21.0.5" 2024-10-15\n' };
          if (bin === 'systemctl') { helperCalls.push(args); return { code: 0, stdout: '', stderr: '' }; }
          throw new Error(`unexpected exec ${bin}`);
        },
      },
    });
    owner = await t.pair('owner');
    key = approvalKey();
    await t.app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: owner.headers, payload: { publicKey: key.publicKey } });
  });
  after(() => t.close());

  it('Minecraft native: verified download, generated sandboxed unit, installed via the helper only', async () => {
    const r = await t.app.inject({ method: 'POST', url: '/api/v1/deployments', headers: owner.headers, payload: { template: 'minecraft-java', engine: 'native', params: { name: 'mc', version: '1.21.4', acceptEula: true, memoryMb: 1024 } } });
    assert.equal(r.statusCode, 202, r.body);
    const id = r.json().data.id;
    const d = await waitFor(() => { const x = t.ctx.deployments.get(id); return ['AWAITING_APPROVAL', 'FAILED'].includes(x.state) && x; });
    assert.equal(d.state, 'AWAITING_APPROVAL', JSON.stringify(d.plan?.conflicts));
    assert.ok(d.plan.checks.some((c) => c.name === 'runtime' && c.status === 'pass'));
    const a = t.db.prepare("SELECT * FROM approvals WHERE deployment_id = ? AND status = 'pending'").get(id);
    await t.app.inject({ method: 'POST', url: `/api/v1/approvals/${a.id}/decision`, headers: owner.headers, payload: { decision: 'approve', planHash: a.plan_hash, signature: key.sign(a.id, a.plan_hash, 'approve') } });
    const done = await waitFor(() => { const x = t.ctx.deployments.get(id); return ['COMPLETED', 'ROLLED_BACK', 'AWAITING_MANUAL_RECOVERY'].includes(x.state) && x; });
    assert.equal(done.state, 'COMPLETED', JSON.stringify(t.ctx.deployments.events(id).map((e) => e.message)));
    assert.deepEqual(helperCalls, [['start', '--no-ask-password', 'pipilot-unit-install@mc.service']]);
    const dir = path.join(t.config.dataDir, 'native', 'mc');
    assert.deepEqual(fs.readFileSync(path.join(dir, 'app', 'server.jar')), JAR);
    const unit = fs.readFileSync(path.join(dir, 'pipilot-mc.service'), 'utf8');
    for (const line of ['DynamicUser=yes', 'MemoryMax=1536M', 'NoNewPrivileges=yes', 'ProtectSystem=strict', 'ProtectHome=yes']) assert.ok(unit.includes(line), line);
    assert.ok(t.ctx.registry.findByRef('systemd', 'pipilot-mc.service'));
  });

  it('a checksum mismatch aborts before anything is installed', async () => {
    const before = helperCalls.length;
    const bad = { fetchImpl: async () => new Response(Buffer.from('tampered')) };
    const { createNativeEngine } = await import('../src/deployment/nativeEngine.js');
    const eng = createNativeEngine({ dataDir: t.dir, exec: async (b, a) => { helperCalls.push(a); return { code: 0, stdout: '', stderr: '' }; }, systemd, fetchImpl: bad.fetchImpl });
    const m = { name: 'evil', template: 'minecraft-java', version: '1', native: { artifact: { url: 'https://x.example/server.jar', sha1: JAR_SHA1, size: JAR.length, fileName: 'server.jar' }, exec: ['/usr/bin/java', '-jar', '/opt/app/server.jar'], files: {}, restart: 'always' }, resources: { memoryMb: 512, cpus: 1 } };
    await assert.rejects(eng.deploy(m, { step: () => {} }), /checksum/);
    assert.equal(helperCalls.length, before);
    assert.equal(fs.existsSync(path.join(t.dir, 'native', 'evil', 'app', 'server.jar')), false);
  });
});

describe('native unit rendering and privileged helper argument rules', () => {
  const m = { name: 'svc', template: 't', version: '1', native: { exec: ['/opt/app/bin', '--port', '3000'], env: { HOME: '/var/lib/pipilot-svc' }, files: {} }, resources: { memoryMb: 256, cpus: 0.5 } };

  it('renders only allow-listed directives', () => {
    const u = renderUnit(m, { dataDir: '/var/lib/pipilot' });
    assert.match(u, /^ExecStart=\/opt\/app\/bin --port 3000$/m);
    assert.match(u, /^CPUQuota=50%$/m);
    assert.doesNotMatch(u, /^User=/m);
  });

  it('refuses shell metacharacters, newlines and unsafe env', () => {
    for (const bad of ['a;b', '$(id)', 'x\nExecStartPost=/bin/sh', 'a b', '`id`']) {
      assert.throws(() => renderUnit({ ...m, native: { ...m.native, exec: ['/opt/app/bin', bad] } }, { dataDir: '/d' }), /Unsafe/);
    }
    assert.throws(() => renderUnit({ ...m, native: { ...m.native, env: { LD_PRELOAD: '/tmp/x.so ; y' } } }, { dataDir: '/d' }), /Unsafe/);
    assert.throws(() => renderUnit({ ...m, name: '../etc' }, { dataDir: '/d' }), /Invalid deployment name/);
  });

  it('sudo and shells are never executable; other binaries only with exact argument shapes', async () => {
    const H = '/usr/local/lib/pipilot/pipilot-unit-helper';
    for (const args of [['-n', '/bin/sh', '-c', 'id'], ['-n', H, 'install', 'nginx.service'], ['-n', H, 'exec', 'pipilot-x.service'], [H, 'install', 'pipilot-x.service'], ['-n', H, 'install', 'pipilot-x.service', 'extra'], ['-n', H, 'install', 'pipilot-x.service;id']]) {
      await assert.rejects(safeExec('sudo', args), (e) => e.code === 'EXEC_DENIED', JSON.stringify(args));
    }
    await assert.rejects(safeExec('java', ['-jar', 'x.jar']), (e) => e.code === 'EXEC_DENIED');
    await assert.rejects(safeExec('tailscale', ['up']), (e) => e.code === 'EXEC_DENIED');
    await assert.rejects(safeExec('bash', ['-c', 'id']), (e) => e.code === 'EXEC_DENIED');
  });

  it('settings validation rejects out-of-range and unknown values', () => {
    const db = openDatabase(':memory:');
    const s = createSettings(db);
    assert.throws(() => s.set('resources.reserveMemoryMb', 10), /Invalid value/);
    assert.throws(() => s.set('nope', 1), /Unknown setting/);
    assert.throws(() => s.set('ai.provider', { kind: 'openai-compatible', baseUrl: 'http://evil.example.com/v1', model: 'x' }), /Invalid value/);
    assert.equal(s.set('ai.provider', { kind: 'openai-compatible', baseUrl: 'http://127.0.0.1:11434/v1', model: 'llama3' }).baseUrl, 'http://127.0.0.1:11434/v1');
    db.close();
  });
});
