import fs from 'node:fs';
import path from 'node:path';
import crypto from 'node:crypto';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { waitHealthy } from './health.js';
import { AppError, badRequest } from '../utils/errors.js';

export const HELPER_PATH = '/usr/local/lib/pipilot/pipilot-unit-helper'; // run only via pipilot-unit-*@.service

const ARG_RE = /^[A-Za-z0-9_./:=@%+,-]{1,200}$/;
const ENV_KEY_RE = /^[A-Z_][A-Z0-9_]{0,63}$/;
const ENV_VAL_RE = /^[A-Za-z0-9_./:@%+,-]{0,300}$/;

/**
 * Generate the systemd unit from the manifest. No free text from the AI reaches this
 * file: every value is validated against strict patterns. The privileged helper
 * re-validates the result against a directive allow-list before installing it.
 */
export function renderUnit(m, { dataDir }) {
  const n = m.name;
  if (!/^[a-z][a-z0-9-]{1,30}$/.test(n)) throw badRequest('Invalid deployment name');
  for (const a of m.native.exec) if (!ARG_RE.test(a)) throw badRequest(`Unsafe argument in exec line: ${a}`);
  const env = Object.entries(m.native.env ?? {});
  for (const [k, v] of env) if (!ENV_KEY_RE.test(k) || !ENV_VAL_RE.test(v)) throw badRequest(`Unsafe environment entry ${k}`);
  const appDir = path.posix.join(dataDir.split(path.sep).join('/'), 'native', n, 'app');
  const hasSeed = Object.keys(m.native.files ?? {}).length > 0;
  return [
    '# managed-by: pipilot',
    `# deployment: ${m.template} ${m.version}`,
    '[Unit]',
    `Description=PiPilot deployment ${n}`,
    'After=network-online.target',
    'Wants=network-online.target',
    '',
    '[Service]',
    'Type=simple',
    'DynamicUser=yes',
    `StateDirectory=pipilot-${n}`,
    `WorkingDirectory=/var/lib/pipilot-${n}`,
    `BindReadOnlyPaths=${appDir}:/opt/app`,
    ...env.map(([k, v]) => `Environment=${k}=${v}`),
    ...(hasSeed ? ["ExecStartPre=/bin/sh -c 'for f in /opt/app/seed/*; do [ -e \"$(basename \"$f\")\" ] || cp \"$f\" .; done'"] : []),
    `ExecStart=${m.native.exec.join(' ')}`,
    `Restart=${m.native.restart === 'always' ? 'always' : 'on-failure'}`,
    'RestartSec=5',
    `MemoryMax=${m.resources.memoryMb}M`,
    'MemorySwapMax=0',
    `CPUQuota=${Math.round(m.resources.cpus * 100)}%`,
    'TasksMax=512',
    'NoNewPrivileges=yes',
    'ProtectSystem=strict',
    'ProtectHome=yes',
    'PrivateTmp=yes',
    'PrivateDevices=yes',
    'ProtectKernelTunables=yes',
    'ProtectKernelModules=yes',
    'ProtectControlGroups=yes',
    'RestrictSUIDSGID=yes',
    'LockPersonality=yes',
    'RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX',
    '',
    '[Install]',
    'WantedBy=multi-user.target',
    '',
  ].join('\n');
}

async function download(url, dest, { sha1, sha256, size }, fetchImpl, signal) {
  if (!/^https:\/\//.test(url)) throw badRequest('Artifacts must be downloaded over HTTPS');
  const res = await fetchImpl(url, { signal });
  if (!res.ok) throw new AppError(502, 'DOWNLOAD_FAILED', `Download failed: HTTP ${res.status}`);
  const h1 = crypto.createHash('sha1');
  const h256 = crypto.createHash('sha256');
  let n = 0;
  const tmp = `${dest}.partial`;
  await pipeline(Readable.fromWeb(res.body), async function* (src) {
    for await (const c of src) { n += c.length; h1.update(c); h256.update(c); yield c; }
  }, fs.createWriteStream(tmp, { mode: 0o644 }));
  const got1 = h1.digest('hex');
  const got256 = h256.digest('hex');
  if ((sha1 && got1 !== sha1) || (sha256 && got256 !== sha256) || (size && n !== size)) {
    fs.rmSync(tmp, { force: true });
    throw new AppError(422, 'CHECKSUM_MISMATCH', 'Downloaded artifact failed checksum verification; nothing was installed');
  }
  fs.renameSync(tmp, dest);
  return { bytes: n, sha256: got256 };
}

/**
 * Native Linux backend: verified artifact → read-only app dir → generated unit
 * (DynamicUser, StateDirectory, resource limits) installed by the privileged helper.
 */
export function createNativeEngine({ dataDir, exec, systemd, fetchImpl = globalThis.fetch, waitHealthyFn = waitHealthy }) {
  const base = (m) => path.join(dataDir, 'native', m.name);
  const unitName = (m) => `pipilot-${m.name}.service`;
  /**
   * Privileged steps run in root-owned oneshot template units (pipilot-unit-<cmd>@<name>.service)
   * that execute the reviewed helper. The agent only *starts* them through the polkit rule for
   * pipilot-* units, so it keeps NoNewPrivileges/ProtectSystem=strict and never needs sudo.
   */
  async function runHelper([cmd, unit]) {
    const name = /^pipilot-([a-z][a-z0-9-]{1,30})\.service$/.exec(unit)?.[1];
    if (!name || !['install', 'remove', 'snapshot'].includes(cmd)) throw badRequest('Invalid helper request');
    const job = `pipilot-unit-${cmd}@${name}.service`;
    const r = await exec('systemctl', ['start', '--no-ask-password', job], { timeoutMs: 180_000 });
    if (r.code !== 0) {
      let detail = (r.stderr || r.stdout).trim();
      try { detail = (await exec('journalctl', ['-u', job, '-n', '5', '--no-pager', '-o', 'cat'], { timeoutMs: 10_000 })).stdout.trim() || detail; } catch { /* keep systemctl's message */ }
      throw new AppError(502, 'HELPER_FAILED', `${job} failed: ${detail.slice(0, 300)}`);
    }
    return r;
  }

  return {
    renderUnit: (m) => renderUnit(m, { dataDir }),
    async deploy(m, { step, signal }) {
      const dir = base(m);
      const appDir = path.join(dir, 'app');
      const result = { engine: 'native', unit: unitName(m), appDir, previousAppDir: null, previousUnit: null };
      fs.mkdirSync(dir, { recursive: true, mode: 0o755 });
      if (fs.existsSync(appDir)) {
        const prev = path.join(dir, `app.prev-${Date.now().toString(36)}`);
        fs.renameSync(appDir, prev);
        result.previousAppDir = prev;
        const unitFile = path.join(dir, unitName(m));
        if (fs.existsSync(unitFile)) result.previousUnit = fs.readFileSync(unitFile, 'utf8');
        step('upgrade', `Previous application files kept at ${prev}`);
      }
      fs.mkdirSync(appDir, { mode: 0o755 });
      const a = m.native.artifact;
      step('download', `Downloading ${a.fileName} from ${new URL(a.url).host}`);
      const dl = await download(a.url, path.join(appDir, a.fileName), a, fetchImpl, signal);
      if (a.executable) fs.chmodSync(path.join(appDir, a.fileName), 0o755);
      step('verify-artifact', `${a.fileName}: ${dl.bytes} bytes, checksum verified`);
      const files = Object.entries(m.native.files ?? {});
      if (files.length) {
        fs.mkdirSync(path.join(appDir, 'seed'), { mode: 0o755 });
        for (const [name, content] of files) {
          if (!/^[a-z0-9._-]{1,40}$/i.test(name)) throw badRequest('Invalid seed file name');
          fs.writeFileSync(path.join(appDir, 'seed', name), content, { mode: 0o644 });
        }
      }
      const unitPath = path.join(dir, unitName(m));
      fs.writeFileSync(unitPath, renderUnit(m, { dataDir }), { mode: 0o644 });
      step('unit', `Generated ${unitName(m)} (DynamicUser, MemoryMax=${m.resources.memoryMb}M)`);
      await runHelper(['install', unitName(m)]);
      step('install', `Installed and started ${unitName(m)} via pipilot-unit-install@${m.name}.service`);
      return result;
    },

    async verify(m, result, { signal, step }) {
      return waitHealthyFn(m.health, {
        signal,
        onProgress: (r) => step?.('health', r.detail),
        alive: async () => {
          const s = await systemd.status(result.unit);
          return s.activeState === 'active' ? { ok: true, detail: `${s.activeState}/${s.subState}` } : { ok: false, detail: `${s.activeState}/${s.subState} (${s.result})` };
        },
      });
    },

    async finalize(result) {
      if (result.previousAppDir) fs.rmSync(result.previousAppDir, { recursive: true, force: true });
    },

    async rollback(m, result, { step }) {
      await runHelper(['remove', unitName(m)]).catch((e) => step('rollback', `Unit removal: ${e.message}`));
      if (result?.appDir) fs.rmSync(result.appDir, { recursive: true, force: true });
      if (result?.previousAppDir) {
        fs.renameSync(result.previousAppDir, result.appDir);
        if (result.previousUnit) {
          fs.writeFileSync(path.join(base(m), unitName(m)), result.previousUnit, { mode: 0o644 });
          await runHelper(['install', unitName(m)]);
        }
        step('rollback', 'Previous version restored');
      }
      step('rollback', `Service state directory /var/lib/pipilot-${m.name} is kept`);
    },

    /**
     * Copies the unit's DynamicUser state dir (/var/lib/private/pipilot-<name>, root-owned) into
     * PiPilot's native-staging directory through the snapshot helper unit; returns that path.
     * The caller copies it into a backup and deletes the staging copy.
     */
    async snapshotState(m) {
      const staging = path.join(dataDir, 'backups', 'native-staging');
      if (process.platform === 'linux' && path.resolve(dataDir) !== '/var/lib/pipilot') {
        throw new AppError(409, 'UNSUPPORTED', 'Native state snapshots need the default data directory /var/lib/pipilot (the root helper writes only there)');
      }
      const before = new Set(fs.existsSync(staging) ? fs.readdirSync(staging) : []);
      await runHelper(['snapshot', unitName(m)]);
      const created = (fs.existsSync(staging) ? fs.readdirSync(staging) : [])
        .filter((d) => d.startsWith(`${m.name}-`) && !before.has(d)).sort();
      if (!created.length) throw new AppError(502, 'HELPER_FAILED', 'Snapshot helper finished but produced no state copy');
      return path.join(staging, created.at(-1));
    },

    stop: (m) => systemd.action(unitName(m), 'stop'),
    start: (m) => systemd.action(unitName(m), 'start'),
  };
}
