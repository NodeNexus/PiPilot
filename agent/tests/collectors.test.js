import { test } from 'node:test';
import assert from 'node:assert/strict';
import path from 'node:path';
import {
  parseProcStat, cpuPercent, parseMeminfo, parseNetDev, parseMounts, parseCpuinfo, decodeThrottled, parsePidStat, parseDiskstats, parseLoadavg,
} from '../src/collectors/procfs.js';
import { SystemCollector } from '../src/collectors/system.js';
import { tmpDir, writeFakeHost, fakeStatfs, THROTTLED_REL } from './helpers.js';

test('parseProcStat + cpuPercent compute utilisation from deltas', () => {
  const a = parseProcStat('cpu  100 0 100 800 0 0 0 0 0 0\ncpu0 100 0 100 800 0 0 0 0 0 0\n');
  const b = parseProcStat('cpu  150 0 150 900 0 0 0 0 0 0\ncpu0 150 0 150 900 0 0 0 0 0 0\n');
  assert.equal(cpuPercent(a.total, b.total), 50); // 100 busy of 200 total
  assert.equal(cpuPercent(null, b.total), null, 'first sample has no rate');
  assert.equal(cpuPercent(b.total, b.total), null, 'no elapsed jiffies → null, not 0');
  assert.equal(b.cores.length, 1);
});

test('parseMeminfo uses MemAvailable for used memory', () => {
  const m = parseMeminfo('MemTotal: 1000 kB\nMemFree: 100 kB\nMemAvailable: 600 kB\nCached: 300 kB\nSReclaimable: 20 kB\nSwapTotal: 50 kB\nSwapFree: 10 kB\n');
  assert.equal(m.total, 1000 * 1024);
  assert.equal(m.used, 400 * 1024);
  assert.equal(m.cached, 320 * 1024);
  assert.equal(m.swap.used, 40 * 1024);
  assert.equal(Math.round(m.usedPercent), 40);
  assert.equal(parseMeminfo(null), null);
});

test('parseCpuinfo maps Raspberry Pi 4 CPU part to Cortex-A72', () => {
  const c = parseCpuinfo('processor\t: 0\nCPU part\t: 0xd08\nprocessor\t: 1\nCPU part\t: 0xd08\nModel\t: Raspberry Pi 4 Model B Rev 1.4\n');
  assert.equal(c.model, 'Cortex-A72');
  assert.equal(c.cores, 2);
  assert.equal(c.board, 'Raspberry Pi 4 Model B Rev 1.4');
});

test('parseNetDev, parseMounts, parseDiskstats, parseLoadavg', () => {
  const n = parseNetDev('h1\nh2\n  eth0: 100 2 0 0 0 0 0 0 200 3 0 0 0 0 0 0\n');
  assert.deepEqual([n.eth0.rxBytes, n.eth0.txBytes], [100, 200]);
  const m = parseMounts('/dev/sda1 / ext4 rw 0 0\ntmpfs /tmp tmpfs rw 0 0\n/dev/sda1 /bind ext4 rw 0 0\n/dev/sdb1 /mnt/my\\040disk exfat ro 0 0\n');
  assert.deepEqual(m.map((x) => x.mountpoint), ['/', '/mnt/my disk']);
  assert.equal(m[1].readOnly, true);
  const d = parseDiskstats(' 179 0 mmcblk0 1 0 10 0 1 0 20 0 0 5 0 0 0 0 0 0 0\n 7 0 loop0 1 0 10 0 1 0 20 0 0 5 0\n');
  assert.equal(d.mmcblk0.readBytes, 5120);
  assert.equal(d.loop0, undefined);
  assert.equal(parseLoadavg('1.5 1.0 0.5 3/200 99\n').threads, 200);
});

test('decodeThrottled decodes firmware bits', () => {
  const t = decodeThrottled(0x50005);
  assert.equal(t.underVoltageNow, true);
  assert.equal(t.throttledNow, true);
  assert.equal(t.underVoltageOccurred, true);
  assert.equal(t.throttledOccurred, true);
  assert.equal(t.freqCappedNow, false);
  assert.equal(decodeThrottled(NaN), null);
});

test('parsePidStat handles parentheses and spaces in comm', () => {
  const p = parsePidStat('4242 (node (server)) R 1 4242 4242 0 -1 4194560 5000 0 0 0 3000 700 0 0 20 0 11 0 900 900000000 30000 1\n');
  assert.equal(p.comm, 'node (server)');
  assert.equal(p.utime, 3000);
  assert.equal(p.stime, 700);
  assert.equal(p.threads, 11);
  assert.equal(p.rssPages, 30000);
});

test('SystemCollector: first sample has null rates, second computes real rates', () => {
  const dir = tmpDir();
  const root = path.join(dir, 'host');
  let t = 1_000_000;
  const host = writeFakeHost(root);
  const c = new SystemCollector({ procRoot: host.proc, sysRoot: host.sys, etcRoot: host.etc, statfs: fakeStatfs, clock: () => t, throttledRel: THROTTLED_REL });
  const s1 = c.sample();
  assert.equal(s1.cpu.usagePercent, null);
  assert.equal(s1.summary.netRxBps, null);
  assert.equal(s1.system.board, 'Raspberry Pi 4 Model B Rev 1.4');
  assert.equal(s1.system.os.codename, 'bookworm');
  assert.equal(s1.cpu.model, 'Cortex-A72');
  assert.equal(s1.cpu.perCore.length, 4);
  assert.equal(s1.cpu.perCore[0].mhz, 1800);
  assert.equal(s1.thermal.cpuCelsius, 52.123);
  assert.equal(s1.thermal.throttling.underVoltageOccurred, true);
  assert.equal(s1.thermal.throttling.underVoltageNow, false);
  assert.equal(s1.storage.filesystems.length, 2, 'tmpfs/overlay excluded, bind dedup');
  assert.equal(s1.storage.health, 'unknown');
  assert.ok(s1.summary.rootDiskUsedPercent > 0);
  assert.equal(s1.network.hasDefaultRoute, true);
  assert.equal(s1.network.tailscaleUp, true);
  assert.equal(s1.system.uptimeSec, 86400.5);

  // Advance counters by known amounts over 2 seconds.
  writeFakeHost(root, { cpu: [1300, 0, 700, 8500, 100], rx: 1_200_000, tx: 600_000, diskRead: 2048 + 4096, diskWrite: 4096 + 8192 });
  t += 2000;
  const s2 = c.sample();
  assert.equal(s2.intervalSec, 2);
  assert.equal(Math.round(s2.cpu.usagePercent), 50); // busy 500 of 1000 jiffies
  assert.equal(s2.network.interfaces.find((i) => i.name === 'eth0').rxBps, 100_000);
  assert.equal(s2.network.interfaces.find((i) => i.name === 'eth0').txBps, 50_000);
  const io = s2.storage.io.find((d) => d.device === 'mmcblk0');
  assert.equal(io.readBps, (4096 * 512) / 2);
  assert.equal(s2.storage.io.find((d) => d.device === 'mmcblk0p2'), undefined, 'partitions excluded from io');
});

test('SystemCollector reports unavailable sources as null instead of fabricating', () => {
  const c = new SystemCollector({ procRoot: path.join(tmpDir(), 'missing'), sysRoot: '/nonexistent', etcRoot: '/nonexistent' });
  const s = c.sample();
  assert.equal(s.cpu, null);
  assert.equal(s.memory, null);
  assert.equal(s.thermal.cpuCelsius, null);
  assert.equal(s.thermal.throttling, null);
  assert.equal(s.summary.cpuPercent, null);
});

test('process list computes per-process CPU% between calls', () => {
  const root = path.join(tmpDir(), 'host');
  const host = writeFakeHost(root);
  const c = new SystemCollector({ procRoot: host.proc, sysRoot: host.sys, etcRoot: host.etc, statfs: fakeStatfs, throttledRel: THROTTLED_REL });
  const first = c.processes();
  assert.equal(first.total, 2);
  assert.equal(first.processes[0].cpuPercent, null);
  assert.equal(first.processes.find((p) => p.pid === 4242).uid, 1000);
  assert.equal(first.processes.find((p) => p.pid === 4242).rssBytes, 30000 * 4096);
});
