import crypto from 'node:crypto';
import path from 'node:path';
import { spawn as nodeSpawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { hasCapability } from '../auth/capabilities.js';
import { AppError, forbidden, badRequest } from '../utils/errors.js';

const HELPER = path.join(path.dirname(fileURLToPath(import.meta.url)), 'pty_helper.py');
const MAX_SESSIONS_PER_DEVICE = 3;

/**
 * Human-only interactive terminal over the WebSocket.
 * Requirements to open a session:
 *   - principal is a paired device (never the AI actor) with `terminal:use` (owner role);
 *   - `terminal.enabled` setting is on (off by default);
 * The shell runs as the unprivileged `pipilot` service user inside the agent's systemd
 * sandbox (read-only system, no new privileges). Sessions time out when idle.
 * Opening/closing and byte counts are audited (keystrokes are not stored).
 *
 * WS ops: terminal.open {cols, rows} → terminal.opened {sessionId}
 *         terminal.input {sessionId, data} · terminal.resize {sessionId, cols, rows} · terminal.close {sessionId}
 * Server: terminal.output {sessionId, data} · terminal.exit {sessionId, reason}
 */
export function createTerminalService({ hub, settings, audit, spawn = nodeSpawn, python = 'python3', shell = ['/bin/bash', '-l'], cwd, clock = () => Date.now() }) {
  const sessions = new Map();

  function close(id, reason) {
    const s = sessions.get(id);
    if (!s) return;
    sessions.delete(id);
    clearInterval(s.idleTimer);
    try { s.child.kill('SIGHUP'); } catch { /* ignore */ }
    audit.record({ actorId: s.deviceId, action: 'terminal.close', resource: `terminal:${id}`, detail: { reason, bytesIn: s.bytesIn, bytesOut: s.bytesOut, durationSec: Math.round((clock() - s.startedAt) / 1000) } });
    hub.send(s.client, { op: 'terminal.exit', sessionId: id, reason });
  }

  function own(client, id) {
    const s = sessions.get(id);
    if (!s || s.client !== client) throw badRequest('Unknown terminal session');
    return s;
  }

  hub.onOp('terminal.open', (client, msg) => {
    const p = client.principal;
    if (p.type !== 'device' || !hasCapability(p.capabilities, 'terminal:use')) throw forbidden('Terminal requires the terminal:use capability');
    if (!settings.get('terminal.enabled')) throw new AppError(423, 'TERMINAL_DISABLED', 'Terminal is disabled; enable it in Settings → Security');
    const mine = [...sessions.values()].filter((s) => s.deviceId === p.deviceId).length;
    if (mine >= MAX_SESSIONS_PER_DEVICE) throw badRequest(`At most ${MAX_SESSIONS_PER_DEVICE} terminal sessions per device`);
    const cols = Math.min(Math.max(Number(msg.cols) || 80, 10), 500);
    const rows = Math.min(Math.max(Number(msg.rows) || 24, 5), 300);
    const id = crypto.randomUUID();
    const child = spawn(python, [HELPER, ...shell], {
      cwd, stdio: ['pipe', 'pipe', 'pipe', 'pipe'],
      env: { PATH: '/usr/local/bin:/usr/bin:/bin', LANG: 'C.UTF-8', HOME: cwd ?? '/tmp', PIPILOT_COLS: String(cols), PIPILOT_ROWS: String(rows) },
    });
    const s = { id, child, client, deviceId: p.deviceId, startedAt: clock(), lastActive: clock(), bytesIn: 0, bytesOut: 0 };
    sessions.set(id, s);
    child.stdout.on('data', (buf) => {
      s.bytesOut += buf.length;
      s.lastActive = clock();
      hub.send(client, { op: 'terminal.output', sessionId: id, data: buf.toString('base64') });
    });
    child.stderr.on('data', () => { /* helper diagnostics are not forwarded */ });
    child.on('exit', (code) => close(id, `shell exited (${code ?? 'signal'})`));
    child.on('error', (err) => close(id, `failed to start: ${err.message}`));
    const idleSec = settings.get('terminal.idleTimeoutSec');
    s.idleTimer = setInterval(() => { if (clock() - s.lastActive > idleSec * 1000) close(id, 'idle timeout'); }, 10_000);
    s.idleTimer.unref?.();
    client.cleanup.push(() => close(id, 'connection closed'));
    audit.record({ actorId: p.deviceId, action: 'terminal.open', resource: `terminal:${id}`, detail: { cols, rows } });
    hub.send(client, { op: 'terminal.opened', sessionId: id, cols, rows, idleTimeoutSec: idleSec });
  });

  hub.onOp('terminal.input', (client, msg) => {
    const s = own(client, msg.sessionId);
    const data = Buffer.from(String(msg.data ?? ''), 'base64');
    if (data.length > 64 * 1024) throw badRequest('Input too large');
    s.bytesIn += data.length;
    s.lastActive = clock();
    s.child.stdin.write(data);
  });

  hub.onOp('terminal.resize', (client, msg) => {
    const s = own(client, msg.sessionId);
    const cols = Math.min(Math.max(Number(msg.cols) || 80, 10), 500);
    const rows = Math.min(Math.max(Number(msg.rows) || 24, 5), 300);
    s.child.stdio[3]?.write(`resize ${cols} ${rows}\n`);
  });

  hub.onOp('terminal.close', (client, msg) => { own(client, msg.sessionId); close(msg.sessionId, 'closed by user'); });

  return {
    list: () => [...sessions.values()].map((s) => ({ id: s.id, deviceId: s.deviceId, startedAt: s.startedAt, lastActive: s.lastActive })),
    closeAll: (reason = 'agent shutdown') => { for (const id of [...sessions.keys()]) close(id, reason); },
    kill: (id) => close(id, 'terminated by administrator'),
  };
}
