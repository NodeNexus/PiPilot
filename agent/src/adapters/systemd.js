import { safeExec, safeSpawn, SYSTEMD_UNIT_RE } from './exec.js';
import { AppError, badRequest } from '../utils/errors.js';

const PROPS = ['Id', 'Description', 'LoadState', 'ActiveState', 'SubState', 'UnitFileState', 'MainPID',
  'ExecMainStartTimestamp', 'ActiveEnterTimestamp', 'NRestarts', 'Result', 'MemoryCurrent', 'CPUUsageNSec', 'FragmentPath'];

function assertUnit(unit) {
  if (typeof unit !== 'string' || !SYSTEMD_UNIT_RE.test(unit)) throw badRequest(`Invalid systemd unit name`);
}

export function parseShow(text) {
  const out = {};
  for (const line of text.split('\n')) {
    const i = line.indexOf('=');
    if (i > 0) out[line.slice(0, i)] = line.slice(i + 1);
  }
  const num = (v) => (v && /^\d+$/.test(v) ? Number(v) : null);
  return {
    unit: out.Id ?? null,
    description: out.Description ?? null,
    loadState: out.LoadState ?? null,
    activeState: out.ActiveState ?? null,
    subState: out.SubState ?? null,
    enabled: out.UnitFileState ?? null,
    mainPid: num(out.MainPID) || null,
    since: out.ActiveEnterTimestamp || null,
    restarts: num(out.NRestarts),
    result: out.Result ?? null,
    memoryBytes: num(out.MemoryCurrent),
    cpuNsec: num(out.CPUUsageNSec),
    // Unexpected exit: unit failed or last result was not success.
    unexpectedExit: out.ActiveState === 'failed' || (out.Result != null && out.Result !== 'success'),
  };
}

/** `systemctl list-units --plain --no-legend` → [{ unit, load, active, sub, description }] */
export function parseListUnits(text) {
  return text.split('\n').map((l) => l.trim()).filter(Boolean).map((l) => {
    const [unit, load, active, sub, ...desc] = l.replace(/^●\s*/, '').split(/\s+/);
    return { unit, load, active, sub, description: desc.join(' ') };
  }).filter((u) => SYSTEMD_UNIT_RE.test(u.unit));
}

export function createSystemdAdapter({ exec = safeExec, spawn = safeSpawn } = {}) {
  return {
    kind: 'systemd',
    async discover() {
      const r = await exec('systemctl', ['list-units', '--type=service', '--all', '--plain', '--no-legend', '--no-pager']);
      return parseListUnits(r.stdout);
    },
    async status(unit) {
      assertUnit(unit);
      const r = await exec('systemctl', ['show', unit, `--property=${PROPS.join(',')}`, '--no-pager']);
      if (r.code !== 0) throw new AppError(502, 'ADAPTER_ERROR', `systemctl show failed: ${r.stderr.trim()}`);
      return parseShow(r.stdout);
    },
    async action(unit, action) {
      assertUnit(unit);
      if (!['start', 'stop', 'restart', 'enable', 'disable'].includes(action)) throw badRequest('Invalid action');
      // Authorised by polkit for the pipilot user; never via sudo shell.
      const r = await exec('systemctl', [action, '--no-ask-password', unit], { timeoutMs: 60_000 });
      if (r.code !== 0) throw new AppError(502, 'ADAPTER_ERROR', `systemctl ${action} failed: ${r.stderr.trim() || `exit ${r.code}`}`);
      return { ok: true };
    },
    async logs(unit, { lines = 200, since, priority } = {}) {
      const args = ['--no-pager', '-o', 'json', '-n', String(Math.min(Math.max(lines, 1), 5000))];
      if (unit === '__kernel__') args.push('-k');
      else { assertUnit(unit); args.push('-u', unit); }
      if (since) args.push('--since', `@${Math.floor(since / 1000)}`);
      if (priority != null) args.push('-p', String(priority));
      const r = await exec('journalctl', args, { timeoutMs: 20_000 });
      return parseJournal(r.stdout);
    },
    follow(unit) {
      const args = ['--no-pager', '-o', 'json', '-f', '-n', '0'];
      if (unit === '__kernel__') args.push('-k');
      else { assertUnit(unit); args.push('-u', unit); }
      return spawn('journalctl', args);
    },
  };
}

const PRIORITY = ['emerg', 'alert', 'crit', 'error', 'warning', 'notice', 'info', 'debug'];
export function parseJournal(text) {
  const out = [];
  for (const line of text.split('\n')) {
    if (!line.trim()) continue;
    try {
      const j = JSON.parse(line);
      const msg = Array.isArray(j.MESSAGE) ? Buffer.from(j.MESSAGE).toString('utf8') : String(j.MESSAGE ?? '');
      out.push({
        ts: j.__REALTIME_TIMESTAMP ? Math.floor(Number(j.__REALTIME_TIMESTAMP) / 1000) : null,
        level: PRIORITY[Number(j.PRIORITY)] ?? 'info',
        source: j.SYSLOG_IDENTIFIER ?? j._SYSTEMD_UNIT ?? 'kernel',
        message: msg,
      });
    } catch { /* skip partial lines */ }
  }
  return out;
}
