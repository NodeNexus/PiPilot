import fs from 'node:fs';
import crypto from 'node:crypto';
import { getTemplate } from './templates.js';
import { checkAdmission } from './admission.js';
import { VersionNotFoundError } from './sources.js';
import { planHash, TERMINAL } from './stateMachine.js';
import { listeningPorts } from '../collectors/network.js';
import { AppError, badRequest, conflict } from '../utils/errors.js';

const ACTIVE = ['EXECUTING', 'VERIFYING', 'COMPLETED', 'ROLLING_BACK', 'AWAITING_MANUAL_RECOVERY'];

/**
 * Deployment orchestration. Every phase runs inside a durable job so it continues
 * when the phone disconnects; every transition and progress step is persisted.
 */
export function createDeploymentService(ctx) {
  const {
    db, config, store, approvals, jobs, sources, sampler, settings, docker, engines, registry, alerts, logger, exec,
    statfs = fs.statfsSync, clock = () => Date.now(),
  } = ctx;

  // ---------- Host inspection ----------
  async function hostJavaMajor() {
    try {
      const r = await exec('java', ['-version'], { timeoutMs: 10_000 });
      const m = /version "(\d+)(?:\.(\d+))?/.exec(r.stderr + r.stdout);
      if (!m) return null;
      return m[1] === '1' ? Number(m[2]) : Number(m[1]);
    } catch { return null; }
  }

  async function inspectHost({ needJava = false } = {}) {
    const snapshot = sampler.latest ?? sampler.tick();
    let dockerAvailable = false;
    let dockerPorts = [];
    if (docker) {
      try {
        const list = await docker.listContainers();
        dockerAvailable = true;
        dockerPorts = list.flatMap((c) => c.ports.filter((p) => p.publicPort).map((p) => ({ port: p.publicPort, container: c.name })));
      } catch { dockerAvailable = false; }
    }
    let dataDirFree = null;
    try { const s = statfs(config.dataDir); dataDirFree = s.bavail * s.bsize; } catch { /* unknown */ }
    return {
      snapshot, dockerAvailable, dockerPorts, dataDirFree,
      listening: listeningPorts(config.procRoot),
      hostArch: snapshot?.system?.arch ?? process.arch,
      hostJavaMajor: needJava ? await hostJavaMajor() : null,
    };
  }

  function reservations(excludeId) {
    return db.prepare(`SELECT id, name, manifest FROM deployments WHERE state IN (${ACTIVE.map(() => '?').join(',')}) AND id <> ?`)
      .all(...ACTIVE, excludeId ?? '')
      .map((r) => {
        const m = r.manifest ? JSON.parse(r.manifest) : null;
        return { name: m?.name, memoryMb: m?.resources?.memoryMb ?? 0, ports: m?.docker?.ports?.map((p) => p.host) ?? (m?.health?.port ? [m.health.port] : []) };
      })
      .filter((r) => r.name);
  }

  function connectionDetails(m, snapshot) {
    const ports = m.docker?.ports?.map((p) => ({ port: p.host, protocol: p.protocol })) ?? (m.health?.port ? [{ port: m.health.port, protocol: 'tcp' }] : []);
    const ifaces = snapshot?.network?.interfaces ?? [];
    const addrs = ifaces.flatMap((i) => i.addresses.filter((a) => a.family === 'IPv4').map((a) => ({ iface: i.name, address: a.address })));
    const lan = m.exposure === 'localhost' ? [{ iface: 'lo', address: '127.0.0.1' }] : addrs;
    return { ports, endpoints: lan.flatMap((a) => ports.map((p) => `${a.address}:${p.port} (${a.iface}, ${p.protocol})`)) };
  }

  // ---------- Planning ----------
  function requestPlan({ template, engine, params, idempotencyKey = null }, principal) {
    const tpl = getTemplate(template);
    if (!tpl.engines.includes(engine)) throw badRequest(`${tpl.name} supports: ${tpl.engines.join(', ')}`);
    const parsed = tpl.params.safeParse(params ?? {});
    if (!parsed.success) throw new AppError(400, 'VALIDATION_ERROR', 'Invalid deployment parameters', parsed.error.issues.map((i) => ({ path: i.path.join('.'), message: i.message })));
    const p = parsed.data;
    const d = store.create({ name: p.name, appKey: template, version: p.version, engine, idempotencyKey, createdBy: principal?.deviceId ?? principal?.type ?? null });
    if (d.state !== 'CREATED' || d.job_id) return store.get(d.id); // idempotent replay
    store.update(d.id, { request: { template, engine, params: p } });
    const job = jobs.enqueue({ kind: 'deployment.plan', payload: { deploymentId: d.id }, idempotencyKey: `plan:${d.id}` });
    store.update(d.id, { job_id: job.id });
    return store.get(d.id);
  }

  async function runPlan({ deploymentId }, { signal }) {
    const d = store.get(deploymentId);
    if (d.state !== 'CREATED') return { skipped: d.state };
    const { template, engine, params } = d.request;
    const tpl = getTemplate(template);
    try {
      store.transition(deploymentId, 'INSPECTING', { message: 'Inspecting host resources, ports and runtimes' });
      const host = await inspectHost({ needJava: engine === 'native' });
      store.note(deploymentId, `Host ${host.hostArch}, ${Math.round((host.snapshot?.memory?.available ?? 0) / 1048576)} MiB RAM available, Docker ${host.dockerAvailable ? 'available' : 'unavailable'}`);
      signal?.throwIfAborted();

      store.transition(deploymentId, 'PLANNING', { message: `Resolving ${tpl.name} ${params.version} against upstream sources` });
      let built;
      try {
        built = await tpl.build(params, { engine, sources, hostArch: host.hostArch, hostJavaMajor: host.hostJavaMajor });
      } catch (err) {
        if (err instanceof VersionNotFoundError || err.code === 'ARCH_UNSUPPORTED' || err.code === 'UNVERIFIABLE_ARTIFACT' || err.code === 'ENGINE_UNSUPPORTED') {
          const available = err.details?.available ?? [];
          store.update(deploymentId, { error: err.message, plan: { checks: [{ name: 'version', status: 'fail', detail: err.message }], available } });
          store.transition(deploymentId, 'FAILED', { message: `${err.message}${available.length ? `. Available: ${available.join(', ')}` : ''}. No alternative version was selected; choose one explicitly.`, data: { available } });
          return { failed: err.code };
        }
        throw err;
      }
      const m = built.manifest;

      // Same-name deployment: allowed only as an upgrade of the same template/engine.
      const prev = db.prepare(`SELECT id, app_key, engine FROM deployments WHERE name = ? AND id <> ? AND state IN ('COMPLETED','AWAITING_MANUAL_RECOVERY') ORDER BY created_at DESC LIMIT 1`).get(m.name, deploymentId);
      const notes = [...built.notes];
      if (prev) {
        if (prev.app_key !== template || prev.engine !== engine) {
          store.transition(deploymentId, 'FAILED', { message: `Name "${m.name}" is already used by a ${prev.app_key} (${prev.engine}) deployment; choose another name` });
          return { failed: 'NAME_CONFLICT' };
        }
        store.update(deploymentId, { previous_deployment_id: prev.id });
        notes.push(`Upgrade of existing deployment ${m.name}: the current version keeps running until the new one is created, and is restored automatically if the upgrade fails.`);
      }

      store.transition(deploymentId, 'VALIDATING', { message: 'Running admission control' });
      const admission = checkAdmission(m, { ...host, settings, reservations: reservations(prev?.id).filter((r) => r.name !== m.name) });
      const hash = store.setManifest(deploymentId, m);
      const checks = [...built.checks, ...admission.checks];
      const plan = {
        manifest: m, planHash: hash, checks, estimate: admission.estimate, notes,
        deploymentMethod: engine === 'docker' ? 'Docker container' : 'Native systemd service',
        source: m.docker ? `docker.io/${m.docker.image}:${m.docker.tag}@${m.docker.digest}` : m.native.artifact.url,
        filesystemChanges: engine === 'docker'
          ? m.docker.volumes.map((v) => `${config.dataDir}/deployments/${m.name}/${v.name} (persistent, mounted at ${v.containerPath})`)
          : [`${config.dataDir}/native/${m.name}/app (application files, read-only to the service)`, `/var/lib/pipilot-${m.name} (service state, persistent)`, `/etc/systemd/system/pipilot-${m.name}.service`],
        networkExposure: m.exposure === 'lan' ? `Reachable from your LAN and tailnet on ports ${connectionDetails(m, host.snapshot).ports.map((p) => p.port).join(', ')}` : 'Bound to localhost only',
        backupPlan: m.backup?.schedule === 'daily' ? 'Daily backup of persistent data, kept per backup retention settings' : 'No scheduled backups',
        rollbackPlan: engine === 'docker'
          ? 'On failure the new container is removed automatically (a previous version is restored if this is an upgrade). Persistent data is never deleted.'
          : 'On failure the unit is removed and previous application files are restored. Service state is never deleted.',
        conflicts: checks.filter((c) => c.status === 'fail').map((c) => c.detail),
        warnings: checks.filter((c) => c.status === 'warn').map((c) => c.detail),
      };
      store.update(deploymentId, { plan });
      if (!admission.ok || built.checks.some((c) => c.status === 'fail')) {
        store.transition(deploymentId, 'FAILED', { message: `Plan rejected: ${plan.conflicts.join('; ')}` });
        return { failed: 'ADMISSION' };
      }
      const approval = approvals.request({
        subject: 'deployment.execute', planHash: hash, deploymentId, requestedBy: d.created_by,
        summary: { title: `Deploy ${tpl.name} ${m.version}`, name: m.name, engine, version: m.version, memoryMb: m.resources.memoryMb, ports: plan.networkExposure },
      });
      store.transition(deploymentId, 'AWAITING_APPROVAL', { message: 'Plan ready for human approval', data: { approvalId: approval.id, planHash: hash } });
      return { approvalId: approval.id, planHash: hash };
    } catch (err) {
      const cur = store.get(deploymentId);
      if (!TERMINAL.has(cur.state) && cur.state !== 'FAILED') store.transition(deploymentId, signal?.aborted ? 'CANCELLED' : 'FAILED', { message: `Planning failed: ${err.message}` });
      throw err;
    }
  }

  // ---------- Execution ----------
  function execute(deploymentId, approvalId, principal) {
    const d = store.get(deploymentId);
    if (d.state !== 'AWAITING_APPROVAL') throw conflict(`Deployment is ${d.state}`);
    approvals.consume(approvalId, { subject: 'deployment.execute', planHash: d.plan_hash });
    const job = jobs.enqueue({ kind: 'deployment.execute', payload: { deploymentId }, idempotencyKey: `exec:${deploymentId}`, createdBy: principal?.deviceId });
    store.update(deploymentId, { job_id: job.id });
    return store.get(deploymentId);
  }

  async function runExecute({ deploymentId }, { signal }) {
    const d = store.get(deploymentId);
    const m = d.manifest;
    const engine = engines[d.engine];
    const step = (k, msg) => store.note(deploymentId, msg, { step: k });
    let result = null;
    try {
      // Re-check admission at execution time: resources may have changed since planning.
      const host = await inspectHost();
      const again = checkAdmission(m, { ...host, settings, reservations: reservations(d.previous_deployment_id).filter((r) => r.name !== m.name) });
      if (!again.ok) {
        store.transition(deploymentId, 'FAILED', { message: `Resources changed since approval: ${again.checks.filter((c) => c.status === 'fail').map((c) => c.detail).join('; ')}` });
        return { failed: 'ADMISSION' };
      }
      store.transition(deploymentId, 'EXECUTING', { message: `Deploying with the ${d.engine} engine` });
      result = await engine.deploy(m, { deploymentId, step, signal });
      store.update(deploymentId, { result });
      store.transition(deploymentId, 'VERIFYING', { message: `Health check (${m.health.type}${m.health.port ? ` :${m.health.port}` : ''}, up to ${m.health.timeoutSec}s)` });
      const health = await engine.verify(m, result, { signal, step });
      if (!health.ok) throw new AppError(500, 'HEALTH_FAILED', `Health verification failed: ${health.detail}`);
      await engine.finalize(result);
      const ref = d.engine === 'docker' ? `pipilot-${m.name}` : `pipilot-${m.name}.service`;
      const kind = d.engine === 'docker' ? 'docker' : 'systemd';
      if (!registry.findByRef(kind, ref)) registry.register({ kind, ref, displayName: `${m.name} (${m.template})`, owner: 'pipilot', permissions: ['start', 'stop', 'restart'], protected: false });
      if (d.engine === 'docker') {
        db.prepare(`INSERT INTO container_registry (id, node_id, container_name, container_id, image, managed_by, protected, permissions, deployment_id, created_at, updated_at)
          VALUES (?, ?, ?, ?, ?, 'pipilot', 0, '["start","stop","restart"]', ?, ?, ?)
          ON CONFLICT(node_id, container_name) DO UPDATE SET container_id = excluded.container_id, image = excluded.image, deployment_id = excluded.deployment_id, updated_at = excluded.updated_at`)
          .run(crypto.randomUUID(), config.nodeId, ref, result.containerId, `${m.docker.image}@${m.docker.digest}`, deploymentId, clock(), clock());
      }
      if (d.previous_deployment_id) {
        try { store.transition(d.previous_deployment_id, 'ROLLING_BACK', { message: `Superseded by ${deploymentId}` }); store.transition(d.previous_deployment_id, 'ROLLED_BACK', { message: 'Replaced by upgrade' }); } catch { /* already terminal */ }
      }
      const details = connectionDetails(m, sampler.latest);
      const final = { ...result, health: health.detail, connection: details };
      store.update(deploymentId, { result: final });
      store.transition(deploymentId, 'COMPLETED', { message: `${m.name} is healthy. ${details.endpoints.slice(0, 3).join(', ')}`, data: final });
      return final;
    } catch (err) {
      const message = signal?.aborted ? `Cancelled during execution: ${signal.reason?.message ?? 'aborted'}` : err.message;
      await rollbackAfterFailure(deploymentId, m, engine, result, message);
      throw err;
    }
  }

  async function rollbackAfterFailure(deploymentId, m, engine, result, message) {
    const cur = store.get(deploymentId);
    try {
      if (['EXECUTING', 'VERIFYING'].includes(cur.state)) store.transition(deploymentId, 'FAILED', { message });
      else if (cur.state !== 'FAILED') return; // failed before execution started: nothing to undo
      store.update(deploymentId, { error: message });
      alerts?.raise({ kind: 'deployment_failure', severity: 'critical', message: `Deployment ${m.name} failed: ${message}` });
      if (!result) {
        // The engine failed before recording a result; anything partial is still cleaned by rollback.
        result = { containerId: null };
      }
      store.transition(deploymentId, 'ROLLING_BACK', { message: 'Rolling back automatically' });
      await engine.rollback(m, result, { step: (k, msg) => store.note(deploymentId, msg, { step: k }) });
      store.transition(deploymentId, 'ROLLED_BACK', { message: 'Rollback complete; persistent data was kept' });
    } catch (rbErr) {
      logger?.error({ err: rbErr, deploymentId }, 'rollback failed');
      try { store.transition(deploymentId, 'AWAITING_MANUAL_RECOVERY', { message: `Automatic rollback failed: ${rbErr.message}. Inspect the host manually.` }); } catch { /* ignore */ }
    }
  }

  // ---------- Removal / rollback of a completed deployment ----------
  const rollbackHash = (d) => planHash({ action: 'rollback', deploymentId: d.id, manifestHash: d.plan_hash });

  function requestRollback(deploymentId, principal) {
    const d = store.get(deploymentId);
    if (!['COMPLETED', 'AWAITING_MANUAL_RECOVERY'].includes(d.state)) throw conflict(`Deployment is ${d.state}; only completed deployments can be rolled back`);
    return approvals.request({
      subject: 'deployment.rollback', planHash: rollbackHash(d), deploymentId, requestedBy: principal?.deviceId ?? principal?.type,
      summary: { title: `Roll back ${d.manifest.name}`, effect: d.engine === 'docker' ? `Stops and removes container pipilot-${d.manifest.name}; data kept` : `Stops and removes pipilot-${d.manifest.name}.service; state kept` },
    });
  }

  function rollback(deploymentId, approvalId, principal) {
    const d = store.get(deploymentId);
    approvals.consume(approvalId, { subject: 'deployment.rollback', planHash: rollbackHash(d) });
    const job = jobs.enqueue({ kind: 'deployment.rollback', payload: { deploymentId }, idempotencyKey: `rollback:${deploymentId}:${approvalId}`, createdBy: principal?.deviceId });
    store.update(deploymentId, { job_id: job.id });
    return store.get(deploymentId);
  }

  async function runRollback({ deploymentId }) {
    const d = store.get(deploymentId);
    const engine = engines[d.engine];
    store.transition(deploymentId, 'ROLLING_BACK', { message: 'Rolling back on user request' });
    try {
      await engine.rollback(d.manifest, { ...(d.result ?? {}), previousContainer: null, previousAppDir: null }, { step: (k, msg) => store.note(deploymentId, msg, { step: k }) });
      const kind = d.engine === 'docker' ? 'docker' : 'systemd';
      const entry = registry.findByRef(kind, d.engine === 'docker' ? `pipilot-${d.manifest.name}` : `pipilot-${d.manifest.name}.service`);
      if (entry) registry.remove(entry.id);
      store.transition(deploymentId, 'ROLLED_BACK', { message: 'Deployment removed; persistent data kept' });
    } catch (err) {
      store.transition(deploymentId, 'AWAITING_MANUAL_RECOVERY', { message: `Rollback failed: ${err.message}` });
      throw err;
    }
  }

  // ---------- Cancellation ----------
  function cancel(deploymentId) {
    const d = store.get(deploymentId);
    if (['CREATED', 'INSPECTING', 'PLANNING', 'VALIDATING', 'AWAITING_APPROVAL'].includes(d.state)) {
      if (d.job_id) jobs.cancel(d.job_id);
      db.prepare("UPDATE approvals SET status = 'invalidated' WHERE deployment_id = ? AND status IN ('pending','approved')").run(deploymentId);
      store.transition(deploymentId, 'CANCELLED', { message: 'Cancelled before any change was made to the host' });
      return { ...store.get(deploymentId), note: 'Nothing had been executed; no changes were made.' };
    }
    if (['EXECUTING', 'VERIFYING'].includes(d.state)) {
      jobs.cancel(d.job_id);
      return { ...d, note: 'Cancellation requested: execution stops and the partial deployment is rolled back. Already-pulled images and created directories are kept.' };
    }
    throw conflict(`Deployment is ${d.state} and cannot be cancelled`);
  }

  /** After an agent restart: never resume half-executed work silently. */
  function recover() {
    for (const r of db.prepare("SELECT id, state, job_id FROM deployments WHERE state IN ('CREATED','INSPECTING','PLANNING','VALIDATING','EXECUTING','VERIFYING','ROLLING_BACK')").all()) {
      const job = r.job_id ? jobs.get(r.job_id) : null;
      if (job && ['queued', 'running'].includes(job.status)) continue;
      try {
        if (['EXECUTING', 'VERIFYING', 'ROLLING_BACK'].includes(r.state)) store.transition(r.id, 'AWAITING_MANUAL_RECOVERY', { message: 'Agent restarted during execution; check the deployment and roll back if needed' });
        else if (r.state !== 'CREATED') store.transition(r.id, 'FAILED', { message: 'Agent restarted during planning; plan again' });
      } catch { /* ignore */ }
    }
  }

  // Engine stop/start used by backup restore of deployment data.
  const stopDeployment = (id) => { const d = store.get(id); return engines[d.engine].stop(d.manifest); };
  const startDeployment = (id) => { const d = store.get(id); return engines[d.engine].start(d.manifest); };

  jobs.register('deployment.plan', runPlan, { timeoutMs: 5 * 60_000 });
  jobs.register('deployment.execute', runExecute, { timeoutMs: 30 * 60_000 });
  jobs.register('deployment.rollback', runRollback, { timeoutMs: 10 * 60_000 });

  return { requestPlan, execute, requestRollback, rollback, cancel, recover, inspectHost, stopDeployment, startDeployment, reservations, runPlan, runExecute };
}
