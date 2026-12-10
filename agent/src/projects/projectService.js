import fs from 'node:fs';
import path from 'node:path';
import http from 'node:http';
import net from 'node:net';
import crypto from 'node:crypto';
import { planHash } from '../deployment/stateMachine.js';
import { AppError, badRequest, conflict, notFound } from '../utils/errors.js';
import { REPO_RE } from './github.js';

const MAX_PROJECTS = 8;
const STATIC_DIRS = ['', 'dist', 'build', 'public', 'docs'];
const MIME = { '.html': 'text/html; charset=utf-8', '.css': 'text/css', '.js': 'text/javascript', '.mjs': 'text/javascript', '.json': 'application/json', '.svg': 'image/svg+xml', '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.gif': 'image/gif', '.webp': 'image/webp', '.ico': 'image/x-icon', '.txt': 'text/plain; charset=utf-8', '.woff2': 'font/woff2', '.woff': 'font/woff', '.map': 'application/json', '.xml': 'application/xml', '.wasm': 'application/wasm' };

const lastLines = (text) => String(text).trim().split(/[\r\n]+/).slice(-3).join(' ').slice(0, 300);

const freePort = () => new Promise((resolve, reject) => {
  const s = net.createServer();
  s.once('error', reject);
  s.listen(0, '127.0.0.1', () => { const { port } = s.address(); s.close(() => resolve(port)); });
});

/** Poll until the app answers HTTP on loopback (any status below 500 counts as up). */
async function defaultWaitHealthy(port, { timeoutMs = 60_000, signal } = {}) {
  const end = Date.now() + timeoutMs;
  let last = 'no response';
  while (Date.now() < end) {
    if (signal?.aborted) throw new AppError(499, 'CANCELLED', 'Cancelled');
    try {
      const res = await fetch(`http://127.0.0.1:${port}/`, { signal: AbortSignal.timeout(3000), redirect: 'manual' });
      if (res.status < 500) return `HTTP ${res.status}`;
      last = `HTTP ${res.status}`;
    } catch (err) { last = err.cause?.code ?? err.message; }
    await new Promise((r) => setTimeout(r, 500));
  }
  throw new AppError(500, 'HEALTH_FAILED', `The app did not become healthy on port ${port} (${last})`);
}

/** Tiny read-only static file server bound to loopback. Serves one directory; no listings, no symlink escape. */
function startStaticServer(root, port) {
  const real = fs.realpathSync(root);
  const server = http.createServer((req, res) => {
    try {
      if (req.method !== 'GET' && req.method !== 'HEAD') { res.writeHead(405, { allow: 'GET, HEAD' }); return res.end(); }
      let rel = decodeURIComponent(new URL(req.url, 'http://x').pathname);
      if (rel.includes('\0')) throw new Error('bad path');
      let file = path.join(real, path.normalize(rel));
      if (fs.existsSync(file) && fs.statSync(file).isDirectory()) file = path.join(file, 'index.html');
      let resolved;
      try { resolved = fs.realpathSync(file); } catch { resolved = null; }
      if (!resolved || (resolved !== real && !resolved.startsWith(real + path.sep))) {
        const fallback = path.join(real, '404.html');
        res.writeHead(404, { 'content-type': 'text/html; charset=utf-8', 'x-content-type-options': 'nosniff' });
        return res.end(fs.existsSync(fallback) ? fs.readFileSync(fallback) : '<h1>404 Not Found</h1>');
      }
      const st = fs.statSync(resolved);
      res.writeHead(200, { 'content-type': MIME[path.extname(resolved).toLowerCase()] ?? 'application/octet-stream', 'content-length': st.size, 'x-content-type-options': 'nosniff' });
      if (req.method === 'HEAD') return res.end();
      fs.createReadStream(resolved).pipe(res);
    } catch { res.writeHead(400); res.end(); }
  });
  return new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(port, '127.0.0.1', () => resolve({ stop: () => new Promise((r) => { server.closeAllConnections?.(); server.close(() => r()); }) }));
  });
}

/** Decide how a checked-out repository can run. Pure and conservative: unknown shapes are refused with a reason. */
export function detectProject(dir) {
  const pkgFile = path.join(dir, 'package.json');
  let pkg = null;
  if (fs.existsSync(pkgFile)) {
    try { pkg = JSON.parse(fs.readFileSync(pkgFile, 'utf8')); } catch { throw badRequest('package.json is not valid JSON'); }
  }
  if (pkg?.scripts?.start && typeof pkg.scripts.start === 'string') {
    const lifecycle = ['preinstall', 'install', 'postinstall', 'prepare'].filter((k) => pkg.scripts[k]);
    return {
      kind: 'node', root: '', start: pkg.scripts.start.slice(0, 300),
      installs: Object.keys({ ...(pkg.dependencies ?? {}) }).length,
      skippedScripts: lifecycle,
    };
  }
  for (const d of STATIC_DIRS) {
    if (fs.existsSync(path.join(dir, d, 'index.html'))) return { kind: 'static', root: d, start: null, installs: 0, skippedScripts: [] };
  }
  const hasDockerfile = fs.existsSync(path.join(dir, 'Dockerfile'));
  throw badRequest(hasDockerfile
    ? 'This repository only ships a Dockerfile. Quick deploy supports Node apps (package.json with a "start" script) and static sites (an index.html). Use the Deployments screen for container images.'
    : 'Could not tell how to run this repository. Quick deploy supports Node apps (package.json with a "start" script) and static sites (an index.html in the root, dist, build, public or docs).');
}

export function createProjectService({ db, config, approvals, jobs, github, exec, spawn, tunnels, hub, alerts, audit, logger, clock = () => Date.now(), waitHealthy = defaultWaitHealthy }) {
  const base = path.join(config.dataDir, 'projects');
  const runtime = new Map(); // project id -> { stop(), logs: [] }

  const dirOf = (id) => path.join(base, id);
  const row = (id) => { const r = db.prepare('SELECT * FROM projects WHERE id = ?').get(id); if (!r) throw notFound('Project not found'); return r; };
  const tunnelOf = (id) => tunnels.list(id).find((t) => ['starting', 'active'].includes(t.status)) ?? null;
  const view = (r) => ({
    id: r.id, repo: r.repo, ref: r.ref, sha: r.sha, kind: r.kind, state: r.state, port: r.port, wantTunnel: Boolean(r.want_tunnel),
    error: r.error, createdAt: r.created_at, updatedAt: r.updated_at, startedAt: r.started_at,
    plan: JSON.parse(r.plan), tunnel: tunnelOf(r.id), lastTunnel: tunnels.list(r.id)[0] ?? null,
  });
  const set = (id, patch) => {
    const p = { ...patch, updated_at: clock() };
    const keys = Object.keys(p);
    db.prepare(`UPDATE projects SET ${keys.map((k) => `${k} = ?`).join(', ')} WHERE id = ?`).run(...keys.map((k) => p[k]), id);
    hub?.publish('projects.update', { id, state: row(id).state });
  };
  const note = (id, line) => { const rt = runtime.get(id); if (rt) { rt.logs.push(`${new Date(clock()).toISOString()} ${line}`.slice(0, 400)); if (rt.logs.length > 200) rt.logs.shift(); } };

  const list = () => db.prepare('SELECT * FROM projects ORDER BY created_at DESC LIMIT 50').all().map(view);
  const get = (id) => view(row(id));

  function tarballOk(r) {
    const f = path.join(dirOf(r.id), 'src.tgz');
    if (!fs.existsSync(f)) throw conflict('The downloaded source is gone; plan the deployment again');
    const h = crypto.createHash('sha256').update(fs.readFileSync(f)).digest('hex');
    if (h !== r.tarball_sha) throw conflict('The downloaded source changed since you reviewed it; plan the deployment again');
  }

  // ---------- Plan: fetch the exact commit, inspect it, ask a human ----------
  async function requestPlan({ repo, ref, tunnel = true }, principal, { signal } = {}) {
    if (!REPO_RE.test(repo)) throw badRequest('Repository must look like owner/name');
    if (db.prepare("SELECT COUNT(*) n FROM projects WHERE state IN ('PLANNED','DEPLOYING','RUNNING','STOPPED')").get().n >= MAX_PROJECTS) {
      throw conflict(`At most ${MAX_PROJECTS} projects can exist; remove one first`);
    }
    const info = await github.resolve(repo, ref);
    const id = crypto.randomUUID();
    const dir = dirOf(id);
    const app = path.join(dir, 'app');
    fs.mkdirSync(app, { recursive: true, mode: 0o750 });
    try {
      const dl = await github.downloadTarball(info.fullName, info.sha, path.join(dir, 'src.tgz'), { signal });
      const untar = await exec('tar', ['-xzf', 'src.tgz', '-C', 'app', '--strip-components=1'], { cwd: dir, timeoutMs: 120_000, isolate: true });
      if (untar.code !== 0) throw badRequest(`Could not unpack the repository archive: ${String(untar.stderr).trim().slice(0, 200) || `tar exited ${untar.code}`}`);
      const found = detectProject(app);
      const plan = {
        action: 'project.deploy', repo: info.fullName, ref: info.ref, sha: info.sha, private: info.private, tarballSha256: dl.sha256, sizeBytes: dl.size,
        kind: found.kind, root: found.root, run: found.kind === 'node' ? `npm start  (runs: ${found.start})` : 'Built-in static file server',
        install: found.kind === 'node' ? (found.installs ? `npm install --ignore-scripts --omit=dev (${found.installs} dependencies)` : 'none') : 'none',
        ignoredLifecycleScripts: found.skippedScripts, tunnel: Boolean(tunnel),
        exposure: tunnel ? 'Public https://*.trycloudflare.com URL, no login. Anyone with the link can open it.' : 'Pi loopback only',
        isolation: 'Runs as the agent user with a minimal environment: no agent secrets are passed to it.',
      };
      const hash = planHash(plan);
      const t = clock();
      db.prepare(`INSERT INTO projects (id, repo, ref, sha, kind, state, want_tunnel, plan, plan_hash, tarball_sha, created_by, created_at, updated_at)
        VALUES (?, ?, ?, ?, ?, 'PLANNED', ?, ?, ?, ?, ?, ?, ?)`)
        .run(id, info.fullName, info.ref, info.sha, found.kind, tunnel ? 1 : 0, JSON.stringify(plan), hash, dl.sha256, principal?.deviceId ?? null, t, t);
      const approval = approvals.request({
        subject: 'project.deploy', planHash: hash, targetId: id, requestedBy: principal?.deviceId ?? principal?.type,
        summary: { title: `Deploy ${info.fullName}@${info.sha.slice(0, 7)}`, effect: plan.run, exposure: plan.exposure, install: plan.install, kind: found.kind },
      });
      return { project: get(id), approvalId: approval.id, planHash: hash };
    } catch (err) {
      fs.rmSync(dir, { recursive: true, force: true });
      throw err;
    }
  }

  // ---------- Execute (after a signed approval) ----------
  function execute(id, approvalId, principal) {
    const r = row(id);
    if (r.state !== 'PLANNED') throw conflict(`Project is ${r.state}`);
    tarballOk(r);
    approvals.consume(approvalId, { subject: 'project.deploy', planHash: r.plan_hash });
    const job = jobs.enqueue({ kind: 'project.deploy', payload: { projectId: id }, idempotencyKey: `project:${id}`, createdBy: principal?.deviceId });
    set(id, { state: 'DEPLOYING', job_id: job.id, error: null });
    return get(id);
  }

  async function startRuntime(r, port) {
    const app = path.join(dirOf(r.id), 'app');
    const rt = { logs: [], stop: async () => {} };
    runtime.set(r.id, rt);
    if (r.kind === 'static') {
      const plan = JSON.parse(r.plan);
      const srv = await startStaticServer(path.join(app, plan.root), port);
      rt.stop = srv.stop;
      note(r.id, `static server listening on 127.0.0.1:${port}`);
      return;
    }
    const child = spawn('npm', ['start'], { cwd: app, isolate: true, env: { PORT: String(port), HOST: '127.0.0.1', NODE_ENV: 'production', HOME: app } });
    const onData = (b) => String(b).split(/\r?\n/).filter(Boolean).forEach((l) => note(r.id, l));
    child.stdout?.on('data', onData);
    child.stderr?.on('data', onData);
    let intentional = false;
    rt.stop = () => new Promise((resolve) => {
      intentional = true;
      if (child.exitCode !== null || child.killed) return resolve();
      const t = setTimeout(() => { try { child.kill('SIGKILL'); } catch { /* gone */ } resolve(); }, 5000);
      child.once('exit', () => { clearTimeout(t); resolve(); });
      try { child.kill('SIGTERM'); } catch { clearTimeout(t); resolve(); }
    });
    child.on('exit', (code) => {
      if (intentional || runtime.get(r.id) !== rt) return;
      runtime.delete(r.id);
      tunnels.stopForProject(r.id);
      const cur = db.prepare('SELECT state FROM projects WHERE id = ?').get(r.id);
      if (cur && ['RUNNING', 'DEPLOYING'].includes(cur.state)) {
        set(r.id, { state: 'FAILED', error: `The app exited unexpectedly (code ${code}). See the project log.` });
        alerts?.raise({ kind: 'project_exit', severity: 'warning', message: `Project ${r.repo} exited (code ${code})` });
      }
    });
    child.on('error', (err) => note(r.id, `spawn error: ${err.message}`));
  }

  async function stopRuntime(id) {
    const rt = runtime.get(id);
    tunnels.stopForProject(id);
    if (rt) { runtime.delete(id); await rt.stop(); }
  }

  async function runDeploy({ projectId }, { signal } = {}) {
    const r = row(projectId);
    const plan = JSON.parse(r.plan);
    try {
      tarballOk(r);
      // A redeploy of the same repo replaces the previous one.
      for (const old of db.prepare("SELECT id FROM projects WHERE repo = ? AND id <> ? AND state IN ('RUNNING','STOPPED')").all(r.repo, r.id)) {
        await stopRuntime(old.id);
        set(old.id, { state: 'CANCELLED', error: `Superseded by ${projectId.slice(0, 8)}` });
      }
      if (r.kind === 'node' && plan.install !== 'none') {
        const inst = await exec('npm', ['install', '--ignore-scripts', '--omit=dev', '--no-audit', '--no-fund'], { cwd: path.join(dirOf(r.id), 'app'), timeoutMs: 10 * 60_000, isolate: true, env: { HOME: dirOf(r.id) } });
        if (inst.code !== 0) throw new AppError(500, 'INSTALL_FAILED', `npm install failed: ${lastLines(inst.stderr)}`);
      }
      const port = await freePort();
      set(r.id, { port });
      await startRuntime(r, port);
      await waitHealthy(port, { signal });
      set(r.id, { state: 'RUNNING', started_at: clock(), error: null });
      if (r.want_tunnel) {
        try { await tunnels.start(r.id, port); } catch (err) {
          // The app is healthy; only the public link failed. Say so rather than fail the deployment.
          set(r.id, { error: `Deployed, but the public link failed: ${err.message}` });
        }
      }
      audit?.record({ actorId: r.created_by, action: 'project.deployed', resource: `project:${r.id}`, detail: { repo: r.repo, sha: r.sha } });
      return get(r.id);
    } catch (err) {
      await stopRuntime(r.id).catch(() => {});
      set(r.id, { state: 'FAILED', error: err.message });
      alerts?.raise({ kind: 'deployment_failure', severity: 'warning', message: `Project ${r.repo} failed to deploy: ${err.message}` });
      throw err;
    }
  }

  // ---------- Day-2 operations ----------
  async function start(id) {
    const r = row(id);
    if (!['STOPPED', 'FAILED'].includes(r.state) || runtime.has(id)) throw conflict(`Project is ${r.state}`);
    if (!fs.existsSync(path.join(dirOf(id), 'app'))) throw conflict('Project files are gone; deploy it again');
    tarballOk(r);
    const port = await freePort();
    set(id, { state: 'DEPLOYING', port, error: null });
    try {
      await startRuntime(r, port);
      await waitHealthy(port);
      set(id, { state: 'RUNNING', started_at: clock() });
      if (r.want_tunnel) { try { await tunnels.start(id, port); } catch (err) { set(id, { error: `Running, but the public link failed: ${err.message}` }); } }
    } catch (err) {
      await stopRuntime(id).catch(() => {});
      set(id, { state: 'FAILED', error: err.message });
      throw err;
    }
    return get(id);
  }

  async function stop(id) {
    const r = row(id);
    if (!['RUNNING', 'DEPLOYING', 'FAILED'].includes(r.state)) throw conflict(`Project is ${r.state}`);
    await stopRuntime(id);
    set(id, { state: 'STOPPED' });
    return get(id);
  }

  async function openTunnel(id) {
    const r = row(id);
    if (r.state !== 'RUNNING' || !r.port) throw conflict('Project must be running to get a public link');
    return tunnels.start(id, r.port);
  }

  async function remove(id) {
    const r = row(id);
    if (r.state === 'DEPLOYING') throw conflict('Project is deploying; wait for it to finish or stop it first');
    await stopRuntime(id);
    db.prepare('DELETE FROM projects WHERE id = ?').run(id);
    fs.rmSync(dirOf(id), { recursive: true, force: true });
    hub?.publish('projects.update', { id, state: 'DELETED' });
  }

  function cancelPlan(id) {
    const r = row(id);
    if (r.state !== 'PLANNED') throw conflict(`Project is ${r.state}`);
    db.prepare("UPDATE approvals SET status = 'invalidated' WHERE target_id = ? AND subject = 'project.deploy' AND status IN ('pending','approved')").run(id);
    set(id, { state: 'CANCELLED' });
    fs.rmSync(dirOf(id), { recursive: true, force: true });
    return get(id);
  }

  const logs = (id) => { row(id); return runtime.get(id)?.logs ?? []; };

  /** Projects are child processes of the agent: after a restart none is running. Say so, never pretend. */
  function recover() {
    tunnels.recover();
    db.prepare("UPDATE projects SET state = 'STOPPED', updated_at = ?, error = 'The agent restarted, so this app stopped. Start it again.' WHERE state IN ('RUNNING','DEPLOYING')").run(clock());
  }

  async function stopAll() { for (const id of [...runtime.keys()]) await stopRuntime(id).catch(() => {}); }

  jobs.register('project.deploy', runDeploy, { timeoutMs: 20 * 60_000 });

  return { requestPlan, execute, start, stop, remove, openTunnel, cancelPlan, list, get, logs, recover, stopAll, runDeploy };
}
