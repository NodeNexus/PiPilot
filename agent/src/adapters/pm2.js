import fs from 'node:fs';
import { safeExec, PM2_NAME_RE } from './exec.js';
import { AppError, badRequest, notFound } from '../utils/errors.js';

/** Map `pm2 jlist` output to a compact, non-secret view (pm2_env contains env vars — never forwarded). */
export function mapJlist(list) {
  return list.map((p) => ({
    name: p.name,
    pmId: p.pm_id,
    pid: p.pid || null,
    status: p.pm2_env?.status ?? null,
    restarts: p.pm2_env?.restart_time ?? null,
    unstableRestarts: p.pm2_env?.unstable_restarts ?? null,
    uptimeSince: p.pm2_env?.pm_uptime ?? null,
    execMode: p.pm2_env?.exec_mode ?? null,
    cpuPercent: p.monit?.cpu ?? null,
    memoryBytes: p.monit?.memory ?? null,
    unexpectedExit: ['errored', 'stopped'].includes(p.pm2_env?.status) && (p.pm2_env?.restart_time ?? 0) > 0,
    outLog: p.pm2_env?.pm_out_log_path ?? null,
    errLog: p.pm2_env?.pm_err_log_path ?? null,
  }));
}

/** Read the last `lines` lines of a file without loading the whole file. */
export function tailFile(file, lines = 200, maxBytes = 1024 * 1024) {
  let fd;
  try {
    fd = fs.openSync(file, 'r');
    const { size } = fs.fstatSync(fd);
    const len = Math.min(size, maxBytes);
    const buf = Buffer.alloc(len);
    fs.readSync(fd, buf, 0, len, size - len);
    const all = buf.toString('utf8').split('\n');
    if (len < size) all.shift(); // partial first line
    if (all.at(-1) === '') all.pop();
    return all.slice(-lines);
  } catch {
    return [];
  } finally {
    if (fd !== undefined) fs.closeSync(fd);
  }
}

export function createPm2Adapter({ bin = 'pm2', home = null, exec = safeExec } = {}) {
  const env = home ? { PM2_HOME: home } : undefined;
  async function list() {
    const r = await exec(bin, ['jlist'], { env, timeoutMs: 15_000 });
    if (r.code !== 0) throw new AppError(502, 'ADAPTER_ERROR', 'pm2 jlist failed');
    // pm2 may print warnings before the JSON array.
    const start = r.stdout.indexOf('[');
    try {
      return mapJlist(JSON.parse(r.stdout.slice(start)));
    } catch {
      throw new AppError(502, 'ADAPTER_ERROR', 'Could not parse pm2 output');
    }
  }
  async function status(name) {
    if (!PM2_NAME_RE.test(name)) throw badRequest('Invalid PM2 process name');
    const p = (await list()).find((x) => x.name === name);
    if (!p) throw notFound(`PM2 process ${name} not found`);
    return p;
  }
  return {
    kind: 'pm2',
    discover: list,
    status,
    async action(name, action) {
      if (!PM2_NAME_RE.test(name)) throw badRequest('Invalid PM2 process name');
      if (!['start', 'stop', 'restart'].includes(action)) throw badRequest(`Action ${action} is not supported for PM2`);
      const r = await exec(bin, [action, name], { env, timeoutMs: 60_000 });
      if (r.code !== 0) throw new AppError(502, 'ADAPTER_ERROR', `pm2 ${action} failed`);
      return { ok: true };
    },
    async logs(name, { lines = 200 } = {}) {
      const p = await status(name);
      const read = (f, level) => (f ? tailFile(f, lines).map((message) => ({ ts: null, level, source: name, message })) : []);
      return [...read(p.outLog, 'info'), ...read(p.errLog, 'error')];
    },
  };
}
