import net from 'node:net';
import http from 'node:http';

export function tcpCheck(port, host = '127.0.0.1', timeoutMs = 3000) {
  return new Promise((resolve) => {
    const s = net.connect({ port, host });
    const done = (ok, detail) => { s.destroy(); resolve({ ok, detail }); };
    s.setTimeout(timeoutMs, () => done(false, 'timeout'));
    s.once('connect', () => done(true, `tcp ${host}:${port} accepting connections`));
    s.once('error', (e) => done(false, e.code ?? e.message));
  });
}

export function httpCheck(port, path = '/', timeoutMs = 5000) {
  return new Promise((resolve) => {
    const req = http.get({ host: '127.0.0.1', port, path, timeout: timeoutMs }, (res) => {
      res.resume();
      resolve({ ok: res.statusCode < 500, detail: `HTTP ${res.statusCode} on ${path}` });
    });
    req.on('timeout', () => { req.destroy(); resolve({ ok: false, detail: 'timeout' }); });
    req.on('error', (e) => resolve({ ok: false, detail: e.code ?? e.message }));
  });
}

const sleep = (ms, signal) => new Promise((res, rej) => {
  const t = setTimeout(res, ms);
  signal?.addEventListener('abort', () => { clearTimeout(t); rej(signal.reason ?? new Error('aborted')); }, { once: true });
});

/**
 * Poll until healthy or timeout. `alive()` reports whether the workload is still
 * running (container/unit); a dead workload fails fast instead of waiting out the timeout.
 */
export async function waitHealthy(health, { alive, signal, onProgress, pollMs = 3000, clock = Date.now, sleepFn = sleep } = {}) {
  const deadline = clock() + (health.timeoutSec ?? 120) * 1000;
  if (health.startPeriodSec) await sleepFn(Math.min(health.startPeriodSec * 1000, 60_000), signal);
  let last = 'not checked';
  while (clock() < deadline) {
    signal?.throwIfAborted();
    const a = await alive();
    if (!a.ok) return { ok: false, detail: `Workload is not running: ${a.detail}` };
    let r = { ok: true, detail: a.detail };
    if (health.type === 'tcp') r = await tcpCheck(health.port);
    else if (health.type === 'http') r = await httpCheck(health.port, health.path);
    last = r.detail;
    onProgress?.(r);
    if (r.ok) return r;
    await sleepFn(pollMs, signal);
  }
  return { ok: false, detail: `Health check timed out after ${health.timeoutSec}s (last: ${last})` };
}
