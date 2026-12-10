import { execFile, spawn } from 'node:child_process';
import { AppError, badRequest } from '../utils/errors.js';

/** Only these binaries can ever be executed by the agent. No shell is ever used. */
export const ALLOWED_BINARIES = new Set(['systemctl', 'journalctl', 'pm2', 'java', 'tailscale', 'tar', 'npm', 'cloudflared']);

/** Binaries that are allowed only with an exact argument shape. */
const ARG_RULES = {
  java: (a) => a.length === 1 && a[0] === '-version',
  tailscale: (a) => a.length === 2 && a[0] === 'status' && a[1] === '--json',
  // Project deploys: extract a downloaded tarball into a directory, install without lifecycle scripts, run `npm start`.
  tar: (a) => a.length === 5 && a[0] === '-xzf' && a[2] === '-C' && a[4] === '--strip-components=1' && !a[1].startsWith('-') && !a[3].startsWith('-'),
  npm: (a) => (a.length === 1 && a[0] === 'start')
    || (a.length === 5 && a.join(' ') === 'install --ignore-scripts --omit=dev --no-audit --no-fund'),
  // Quick tunnel to a loopback port only; never a named tunnel, never a non-loopback target.
  cloudflared: (a) => a.length === 4 && a[0] === 'tunnel' && a[1] === '--no-autoupdate' && a[2] === '--url' && /^http:\/\/127\.0\.0\.1:\d{2,5}$/.test(a[3]),
};

/** isolate=true gives untrusted project code only PATH plus what the caller passes: none of the agent's own environment. */
function childEnv(env, isolate) {
  if (isolate) return { PATH: process.env.PATH, ...(env ?? {}) };
  return env ? { ...process.env, ...env } : process.env;
}

function check(bin, args) {
  const base = bin.split('/').pop();
  if (!ALLOWED_BINARIES.has(base)) throw new AppError(500, 'EXEC_DENIED', `Binary not allowed: ${base}`);
  if (!Array.isArray(args) || args.some((a) => typeof a !== 'string' || a.includes('\0'))) {
    throw badRequest('Invalid command arguments');
  }
  if (ARG_RULES[base] && !ARG_RULES[base](args)) throw new AppError(500, 'EXEC_DENIED', `Arguments not allowed for ${base}`);
}

/** Run a command with an argument array; resolves { stdout, stderr, code }. */
export function safeExec(bin, args, { timeoutMs = 15_000, maxBuffer = 4 * 1024 * 1024, env, cwd, isolate = false } = {}) {
  try { check(bin, args); } catch (err) { return Promise.reject(err); }
  return new Promise((resolve, reject) => {
    execFile(bin, args, { shell: false, cwd, timeout: timeoutMs, maxBuffer, env: childEnv(env, isolate), windowsHide: true }, (err, stdout, stderr) => {
      if (err && err.code === 'ENOENT') return reject(new AppError(503, 'UNAVAILABLE', `${bin} is not installed on this host`));
      if (err && err.killed) return reject(new AppError(504, 'TIMEOUT', `${bin} timed out`));
      resolve({ stdout: String(stdout), stderr: String(stderr), code: err ? (typeof err.code === 'number' ? err.code : 1) : 0 });
    });
  });
}

/** Long-running command (log following). Caller must kill the child. */
export function safeSpawn(bin, args, { env, cwd, isolate = false } = {}) {
  check(bin, args);
  return spawn(bin, args, { shell: false, cwd, stdio: ['ignore', 'pipe', 'pipe'], env: childEnv(env, isolate), windowsHide: true });
}

/** Identifier validators — no leading '-', no whitespace, no shell metacharacters. */
export const SYSTEMD_UNIT_RE = /^[A-Za-z0-9][A-Za-z0-9:_.@\\-]{0,200}\.(service|timer|socket|target|path)$/;
export const PM2_NAME_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,100}$/;
export const DOCKER_REF_RE = /^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/;
