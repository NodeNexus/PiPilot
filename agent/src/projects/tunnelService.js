import crypto from 'node:crypto';
import { AppError, notFound } from '../utils/errors.js';

export const TUNNEL_URL_RE = /https:\/\/[a-z0-9-]+\.trycloudflare\.com/;

/**
 * Cloudflare quick tunnels (`cloudflared tunnel --url http://127.0.0.1:PORT`).
 * A tunnel can only target a port that PiPilot itself allocated to a deployed project, so the
 * management API (or anything else on the Pi) can never be exposed through this service.
 * Quick tunnels are anonymous, unauthenticated, and get a new random URL every time.
 */
export function createTunnelService({ db, spawn, clock = () => Date.now(), hub, logger, startTimeoutMs = 45_000 }) {
  const live = new Map(); // tunnel id -> { child, timer }

  const view = (r) => r && { id: r.id, projectId: r.project_id, url: r.url, status: r.status, error: r.error, startedAt: r.started_at, stoppedAt: r.stopped_at };
  const get = (id) => { const r = db.prepare('SELECT * FROM tunnels WHERE id = ?').get(id); if (!r) throw notFound('Tunnel not found'); return r; };
  const emit = (id) => { const r = db.prepare('SELECT * FROM tunnels WHERE id = ?').get(id); if (r) hub?.publish('tunnels.update', view(r)); };
  const set = (id, patch) => {
    const keys = Object.keys(patch);
    db.prepare(`UPDATE tunnels SET ${keys.map((k) => `${k} = ?`).join(', ')} WHERE id = ?`).run(...keys.map((k) => patch[k]), id);
    emit(id);
  };

  const list = (projectId) => db.prepare(`SELECT * FROM tunnels ${projectId ? 'WHERE project_id = ?' : ''} ORDER BY started_at DESC LIMIT 100`).all(...(projectId ? [projectId] : [])).map(view);
  const activeFor = (projectId) => db.prepare("SELECT * FROM tunnels WHERE project_id = ? AND status IN ('starting','active') ORDER BY started_at DESC").all(projectId);

  /** Resolves once cloudflared prints its public URL. Rejects (and cleans up) on timeout or exit. */
  function start(projectId, port) {
    if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new AppError(400, 'BAD_REQUEST', 'Invalid tunnel port');
    for (const old of activeFor(projectId)) stop(old.id); // one live tunnel per project
    const id = crypto.randomUUID();
    db.prepare("INSERT INTO tunnels (id, project_id, status, started_at) VALUES (?, ?, 'starting', ?)").run(id, projectId, clock());
    emit(id);
    return new Promise((resolve, reject) => {
      let child;
      try { child = spawn('cloudflared', ['tunnel', '--no-autoupdate', '--url', `http://127.0.0.1:${port}`]); } catch (err) {
        set(id, { status: 'failed', error: err.message, stopped_at: clock() });
        return reject(err);
      }
      let settled = false;
      const tail = [];
      const fail = (message) => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        live.delete(id);
        try { child.kill('SIGTERM'); } catch { /* already gone */ }
        set(id, { status: 'failed', error: message, stopped_at: clock() });
        reject(new AppError(502, 'TUNNEL_FAILED', message));
      };
      const timer = setTimeout(() => fail(`cloudflared did not report a URL within ${Math.round(startTimeoutMs / 1000)}s. ${tail.slice(-2).join(' ')}`.trim()), startTimeoutMs);
      const onData = (buf) => {
        const text = String(buf);
        for (const line of text.split(/\r?\n/)) if (line.trim()) { tail.push(line.trim().slice(0, 200)); if (tail.length > 20) tail.shift(); }
        const m = text.match(TUNNEL_URL_RE);
        if (m && !settled) {
          settled = true;
          clearTimeout(timer);
          set(id, { status: 'active', url: m[0] });
          resolve(view(get(id)));
        }
      };
      child.stdout?.on('data', onData);
      child.stderr?.on('data', onData);
      child.on('error', (err) => fail(err.code === 'ENOENT' ? 'cloudflared is not installed on this Pi. Install it once (see docs/TUNNELS.md), then try again.' : err.message));
      child.on('exit', (code) => {
        live.delete(id);
        if (!settled) return fail(`cloudflared exited (code ${code}). ${tail.slice(-2).join(' ')}`.trim());
        const cur = db.prepare('SELECT status FROM tunnels WHERE id = ?').get(id); // gone if its project was deleted meanwhile
        if (cur?.status === 'active') set(id, { status: 'stopped', stopped_at: clock(), error: `cloudflared exited (code ${code})` });
      });
      live.set(id, { child });
      logger?.info({ tunnelId: id, projectId, port }, 'quick tunnel starting');
    });
  }

  function stop(id) {
    const r = get(id);
    const l = live.get(id);
    live.delete(id);
    try { l?.child.kill('SIGTERM'); } catch { /* ignore */ }
    if (['starting', 'active'].includes(r.status)) set(id, { status: 'stopped', stopped_at: clock() });
    return view(get(id));
  }

  const stopForProject = (projectId) => { for (const t of activeFor(projectId)) stop(t.id); };

  /** Tunnels never survive an agent restart (they are child processes): mark leftovers honestly. */
  function recover() {
    db.prepare("UPDATE tunnels SET status = 'stopped', stopped_at = ?, error = 'Agent restarted' WHERE status IN ('starting','active')").run(clock());
  }

  function stopAll() { for (const id of [...live.keys()]) stop(id); }

  return { start, stop, stopForProject, list, get: (id) => view(get(id)), recover, stopAll, view };
}
