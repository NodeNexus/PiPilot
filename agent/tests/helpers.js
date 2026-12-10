import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import crypto from 'node:crypto';
import WebSocket from 'ws';
import { loadConfig } from '../src/config.js';
import { openDatabase } from '../src/database/db.js';
import { buildApp } from '../src/app.js';
import { SystemCollector } from '../src/collectors/system.js';

// The real sysfs node is soc:firmware; ':' is not a legal file name character on Windows dev machines.
export const THROTTLED_REL = process.platform === 'win32' ? 'devices/platform/soc/soc_firmware/get_throttled' : 'devices/platform/soc/soc:firmware/get_throttled';

export function tmpDir(prefix = 'pipilot-test-') {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function put(root, rel, content) {
  const p = path.join(root, rel);
  fs.mkdirSync(path.dirname(p), { recursive: true });
  fs.writeFileSync(p, content);
}

/**
 * Writes a fake /proc + /sys tree in the exact kernel formats of a Raspberry Pi 4
 * (arm64, Raspberry Pi OS Bookworm). Counters are parameters so tests can advance them.
 */
export function writeFakeHost(root, { cpu = [1000, 0, 500, 8000, 100], cores = [[250, 0, 125, 2000, 25], [250, 0, 125, 2000, 25], [250, 0, 125, 2000, 25], [250, 0, 125, 2000, 25]], rx = 1_000_000, tx = 500_000, diskRead = 2048, diskWrite = 4096, tempMilli = 52_123, throttled = '0x50000' } = {}) {
  const proc = path.join(root, 'proc');
  const sys = path.join(root, 'sys');
  const etc = path.join(root, 'etc');
  const line = (name, v) => `${name} ${v.join(' ')} 0 0 0 0 0`;
  put(proc, 'stat', [line('cpu ', cpu), ...cores.map((c, i) => line(`cpu${i}`, c)), 'intr 1 2 3', 'ctxt 123', 'btime 1700000000', 'processes 999', 'procs_running 1', 'procs_blocked 0'].join('\n') + '\n');
  put(proc, 'meminfo', `MemTotal:        7998548 kB\nMemFree:         4096000 kB\nMemAvailable:    6000000 kB\nBuffers:          100000 kB\nCached:          1500000 kB\nSwapCached:            0 kB\nSReclaimable:     100000 kB\nSwapTotal:        204796 kB\nSwapFree:         102398 kB\n`);
  put(proc, 'loadavg', '0.52 0.48 0.40 2/345 12345\n');
  put(proc, 'uptime', '86400.50 300000.00\n');
  put(proc, 'net/dev', `Inter-|   Receive                                                |  Transmit
 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
    lo:   12345      10    0    0    0     0          0         0    12345      10    0    0    0     0       0          0
  eth0: ${rx}    1000    0    0    0     0          0         0 ${tx}     800    0    0    0     0       0          0
tailscale0:    5000      50    0    0    0     0          0         0     4000      40    0    0    0     0       0          0
`);
  put(proc, 'net/route', 'Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\neth0\t00000000\t0101A8C0\t0003\t0\t0\t100\t00000000\t0\t0\t0\n');
  put(proc, 'diskstats', `   1       0 ram0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0
 179       0 mmcblk0 5000 100 ${diskRead} 3000 2000 50 ${diskWrite} 4000 0 5000 7000 0 0 0 0 0 0
 179       2 mmcblk0p2 4000 100 ${diskRead} 3000 2000 50 ${diskWrite} 4000 0 5000 7000 0 0 0 0 0 0
`);
  put(proc, 'mounts', `/dev/mmcblk0p2 / ext4 rw,noatime 0 0
/dev/mmcblk0p1 /boot/firmware vfat rw,relatime 0 0
tmpfs /run tmpfs rw,nosuid 0 0
overlay /var/lib/docker/overlay2/x/merged overlay rw 0 0
/dev/mmcblk0p2 /var/lib/docker ext4 rw 0 0
`);
  put(proc, 'cpuinfo', [0, 1, 2, 3].map((i) => `processor\t: ${i}\nBogoMIPS\t: 108.00\nFeatures\t: fp asimd evtstrm crc32 cpuid\nCPU implementer\t: 0x41\nCPU part\t: 0xd08\n`).join('\n') + '\nRevision\t: d03114\nModel\t\t: Raspberry Pi 4 Model B Rev 1.4\n');
  put(proc, 'device-tree/model', 'Raspberry Pi 4 Model B Rev 1.4\0');
  put(proc, 'sys/kernel/osrelease', '6.6.51+rpt-rpi-v8\n');
  put(proc, '1/stat', '1 (systemd) S 0 1 1 0 -1 4194560 1000 0 0 0 100 50 0 0 20 0 1 0 5 170000000 3000 18446744073709551615\n');
  put(proc, '1/status', 'Name:\tsystemd\nUid:\t0\t0\t0\t0\n');
  put(proc, '4242/stat', '4242 (node (server)) R 1 4242 4242 0 -1 4194560 5000 0 0 0 3000 700 0 0 20 0 11 0 900 900000000 30000 18446744073709551615\n');
  put(proc, '4242/status', 'Name:\tnode\nUid:\t1000\t1000\t1000\t1000\n');
  put(sys, 'class/thermal/thermal_zone0/temp', `${tempMilli}\n`);
  put(sys, 'class/thermal/thermal_zone0/type', 'cpu-thermal\n');
  put(sys, THROTTLED_REL, `${throttled}\n`);
  for (let i = 0; i < 4; i++) put(sys, `devices/system/cpu/cpu${i}/cpufreq/scaling_cur_freq`, '1800000\n');
  put(sys, 'class/net/eth0/operstate', 'up\n');
  put(sys, 'class/net/tailscale0/operstate', 'unknown\n');
  put(etc, 'os-release', 'PRETTY_NAME="Debian GNU/Linux 12 (bookworm)"\nID=debian\nVERSION_ID="12"\nVERSION_CODENAME=bookworm\n');
  return { proc, sys, etc };
}

export const fakeStatfs = () => ({ bsize: 4096, blocks: 7_500_000, bfree: 5_000_000, bavail: 4_600_000 });

export function testConfig(dir, extra = {}) {
  return loadConfig({ file: null, env: {}, overrides: { env: 'test', dataDir: dir, ...extra } });
}

/** Build an app wired to fakes. Returns { app, db, ctx, pair(role) }. */
export async function buildTestApp({ configExtra = {}, systemd, pm2, docker, clock, overrides = {} } = {}) {
  const dir = tmpDir();
  const host = writeFakeHost(path.join(dir, 'host'));
  const config = testConfig(dir, { procRoot: host.proc, sysRoot: host.sys, etcRoot: host.etc, rateLimit: { pairMax: 1000 }, ...configExtra });
  const db = openDatabase(config.dbPath);
  const collector = new SystemCollector({ procRoot: host.proc, sysRoot: host.sys, etcRoot: host.etc, statfs: fakeStatfs, throttledRel: THROTTLED_REL });
  const app = await buildApp(config, {
    db, collector, signingKey: crypto.randomBytes(32), clock,
    systemd: systemd ?? fakeSystemd(), pm2: pm2 ?? fakePm2(), docker: docker ?? null,
    statfs: fakeStatfs, exec: async () => { throw Object.assign(new Error('exec disabled in tests'), { code: 'UNAVAILABLE' }); },
    secrets: memorySecrets(), configFile: null,
    ...overrides,
  });
  await app.ready();
  const ctx = app.pipilot;

  async function pair(role = 'owner', deviceName = `test-${role}`) {
    const { code } = ctx.auth.createPairingCode({ role });
    const res = await app.inject({ method: 'POST', url: '/api/v1/auth/pair', payload: { code, deviceName } });
    if (res.statusCode !== 200) throw new Error(`pairing failed: ${res.body}`);
    const data = res.json().data;
    return { ...data, headers: { authorization: `Bearer ${data.accessToken}` } };
  }

  const close = async () => { await app.close(); db.close(); fs.rmSync(dir, { recursive: true, force: true }); };
  return { app, db, ctx, config, dir, host, pair, close };
}

/** In-memory secret store (never writes key material in tests). */
export function memorySecrets(initial = {}) {
  const m = new Map(Object.entries(initial));
  return { get: (n) => m.get(n) ?? null, has: (n) => m.has(n), set: (n, v) => m.set(n, v), delete: (n) => m.delete(n) };
}

/** Polls until fn() returns a truthy value. */
export async function waitFor(fn, { timeoutMs = 5000, intervalMs = 10 } = {}) {
  const end = Date.now() + timeoutMs;
  for (;;) {
    const v = await fn();
    if (v) return v;
    if (Date.now() > end) throw new Error('waitFor timed out');
    await new Promise((r) => setTimeout(r, intervalMs));
  }
}

/** ECDSA P-256 approval key like the Android Keystore one; sign() returns base64 DER. */
export function approvalKey() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  return {
    publicKey: publicKey.export({ type: 'spki', format: 'der' }).toString('base64'),
    sign: (approvalId, planHash, decision) => crypto.sign('sha256', Buffer.from(`pipilot-approval:v1:${approvalId}:${planHash}:${decision}`), privateKey).toString('base64'),
  };
}

/** Records calls; never touches the host. */
export function fakeSystemd() {
  const calls = [];
  return {
    calls,
    kind: 'systemd',
    async discover() { return [{ unit: 'nginx.service', load: 'loaded', active: 'active', sub: 'running', description: 'nginx' }]; },
    async status(unit) { calls.push(['status', unit]); return { unit, activeState: 'active', subState: 'running', restarts: 0, unexpectedExit: false }; },
    async action(unit, action) { calls.push([action, unit]); return { ok: true }; },
    async logs(unit) { return [{ ts: 1, level: 'info', source: unit, message: 'started with token=supersecretvalue123' }, { ts: 2, level: 'error', source: unit, message: 'boom' }]; },
    follow() { throw new Error('not in tests'); },
  };
}

export function fakePm2() {
  const calls = [];
  return {
    calls,
    async discover() { return [{ name: 'unistick', status: 'online', restarts: 0 }]; },
    async status(name) { return { name, status: 'online' }; },
    async action(name, action) { calls.push([action, name]); return { ok: true }; },
    async logs() { return []; },
  };
}

/** WebSocket client with a `next(predicate)` helper for awaiting specific frames. */
export function wsConnect(url, headers) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url, { headers });
    const inbox = [];
    const waiters = [];
    ws.on('message', (m) => {
      const msg = JSON.parse(m.toString());
      const i = waiters.findIndex((w) => w.pred(msg));
      if (i >= 0) waiters.splice(i, 1)[0].resolve(msg); else inbox.push(msg);
    });
    ws.next = (pred, ms = 3000) => {
      const i = inbox.findIndex(pred);
      if (i >= 0) return Promise.resolve(inbox.splice(i, 1)[0]);
      return new Promise((res, rej) => {
        const w = { pred, resolve: (v) => { clearTimeout(timer); res(v); } };
        const timer = setTimeout(() => { waiters.splice(waiters.indexOf(w), 1); rej(new Error('timeout waiting for message')); }, ms);
        waiters.push(w);
      });
    };
    ws.once('open', () => resolve(ws));
    ws.once('unexpected-response', (req, res) => reject(Object.assign(new Error(`HTTP ${res.statusCode}`), { status: res.statusCode })));
    ws.once('error', reject);
  });
}

