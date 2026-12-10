/**
 * Periodic maintenance, all of it scoped to PiPilot's own data:
 *  - daily PiPilot database backup (setting backups.dailyDatabase) and daily
 *    deployment-data backups for deployments whose manifest asks for them;
 *  - backup retention (never below backups.minKeep per source);
 *  - approval expiry;
 *  - watchdog alerts: registered service entered a failed state, Tailscale went down.
 * Backups run as durable jobs so they are visible in Tasks and survive disconnects.
 */
const DAY = 86_400_000;

export function createMaintenance({ db, jobs, backups, approvals, settings, registry, adapters, alerts, sampler, logger, clock = () => Date.now(), intervalMs = 5 * 60_000 }) {
  const failing = new Set(); // registry ids currently alerted as failed
  let tailscaleWasUp = null;
  let timer = null;
  let running = false;

  function backupDue(kind, deploymentId = null) {
    const last = backups.lastFor(kind, deploymentId);
    if (last && clock() - last.created_at < DAY) return false;
    const queued = jobs.list({ status: 'queued', limit: 200 }).concat(jobs.list({ status: 'running', limit: 200 }))
      .some((j) => j.kind === 'backup.create' && j.payload?.kind === kind && (j.payload?.deploymentId ?? null) === deploymentId);
    return !queued;
  }

  function scheduleBackups() {
    const day = new Date(clock()).toISOString().slice(0, 10);
    if (settings.get('backups.dailyDatabase') && backupDue('database')) {
      jobs.enqueue({ kind: 'backup.create', payload: { kind: 'database', label: 'scheduled daily' }, idempotencyKey: `sched:database:${day}` });
    }
    const rows = db.prepare("SELECT id, manifest FROM deployments WHERE state = 'COMPLETED' AND manifest IS NOT NULL").all();
    for (const r of rows) {
      let m;
      try { m = JSON.parse(r.manifest); } catch { continue; }
      if (m?.backup?.schedule === 'daily' && backupDue('deployment-data', r.id)) {
        jobs.enqueue({ kind: 'backup.create', payload: { kind: 'deployment-data', deploymentId: r.id, label: 'scheduled daily' }, idempotencyKey: `sched:data:${r.id}:${day}` });
      }
    }
  }

  async function watchServices() {
    for (const e of registry.list()) {
      const a = adapters[e.kind];
      if (!a) continue;
      let failed = false;
      let detail = '';
      try {
        if (e.kind === 'systemd') { const s = await a.status(e.ref); failed = s.activeState === 'failed'; detail = s.subState ?? ''; }
        else if (e.kind === 'pm2') { const s = await a.status(e.ref); failed = s.status === 'errored'; detail = s.status; }
        else if (e.kind === 'docker') { const s = await a.inspectContainer(e.ref); const st = s.state?.Status; failed = st === 'exited' && s.state?.ExitCode !== 0; detail = `${st} (exit ${s.state?.ExitCode})`; }
      } catch { continue; } // unavailable ≠ failed
      if (failed && !failing.has(e.id)) {
        failing.add(e.id);
        alerts.raise({ kind: 'service_failure', severity: e.protected ? 'critical' : 'warning', message: `${e.kind}:${e.ref} has failed (${detail})` });
      } else if (!failed) failing.delete(e.id);
    }
  }

  function watchTailscale() {
    const up = sampler.latest?.network?.tailscaleUp;
    if (up == null) return;
    if (tailscaleWasUp === true && up === false) alerts.raise({ kind: 'tailscale_down', severity: 'critical', message: 'Tailscale interface is down: remote access to PiPilot is unavailable' });
    tailscaleWasUp = up;
  }

  async function tick() {
    if (running) return;
    running = true;
    try {
      approvals.expireStale();
      scheduleBackups();
      backups.applyRetention();
      watchTailscale();
      await watchServices();
    } catch (err) {
      logger?.warn({ err: err.message }, 'maintenance tick failed');
    } finally { running = false; }
  }

  return {
    tick, scheduleBackups, watchServices, watchTailscale,
    start() { if (!timer) { timer = setInterval(tick, intervalMs); timer.unref?.(); setTimeout(tick, 5_000).unref?.(); } },
    stop() { clearInterval(timer); timer = null; },
  };
}
