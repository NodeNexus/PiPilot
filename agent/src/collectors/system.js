import fs from 'node:fs';
import os from 'node:os';
import {
  readText, listDir, parseProcStat, cpuPercent, parseMeminfo, parseLoadavg, parseUptime,
  parseCpuinfo, parseNetDev, parseDiskstats, parseMounts, decodeThrottled, parseOsRelease, parsePidStat,
} from './procfs.js';
import { parsePasswd } from './network.js';

const CLK_TCK = 100; // USER_HZ on Linux (arm64 and x86_64)

/**
 * Reads real host telemetry. Stateful: keeps the previous raw counters so that
 * rates (CPU %, network/disk throughput) are computed over the measured interval.
 */
export class SystemCollector {
  constructor({ procRoot = '/proc', sysRoot = '/sys', etcRoot = '/etc', statfs = fs.statfsSync, clock = () => Date.now(),
    throttledRel = 'devices/platform/soc/soc:firmware/get_throttled' } = {}) {
    Object.assign(this, { procRoot, sysRoot, etcRoot, statfs, clock, throttledRel });
    this.prev = null;
    this.static = null;
  }

  /** Values that do not change while running. */
  staticInfo() {
    if (this.static) return this.static;
    const cpuinfo = parseCpuinfo(readText(this.procRoot, 'cpuinfo'));
    const dtModel = readText(this.procRoot, 'device-tree/model')?.replace(/\0/g, '').trim() ?? null;
    this.static = {
      hostname: os.hostname(),
      arch: typeof os.machine === 'function' ? os.machine() : os.arch(),
      kernel: readText(this.procRoot, 'sys/kernel/osrelease')?.trim() ?? os.release(),
      os: parseOsRelease(readText(this.etcRoot, 'os-release')),
      board: dtModel ?? cpuinfo.board ?? null,
      cpuModel: cpuinfo.model,
      cpuCores: cpuinfo.cores,
    };
    return this.static;
  }

  readThermal() {
    const zones = [];
    for (const z of listDir(this.sysRoot, 'class/thermal').filter((n) => n.startsWith('thermal_zone'))) {
      const t = Number(readText(this.sysRoot, `class/thermal/${z}/temp`));
      if (!Number.isFinite(t)) continue;
      zones.push({ zone: z, type: readText(this.sysRoot, `class/thermal/${z}/type`)?.trim() ?? null, celsius: t / 1000 });
    }
    const cpuZone = zones.find((z) => /cpu|soc/i.test(z.type ?? '')) ?? zones[0] ?? null;
    const throttledRaw = readText(this.sysRoot, this.throttledRel);
    return {
      cpuCelsius: cpuZone?.celsius ?? null,
      zones,
      throttling: throttledRaw == null ? null : decodeThrottled(parseInt(throttledRaw.trim(), 16)),
    };
  }

  readFrequencies(coreCount) {
    const freqs = [];
    for (let i = 0; i < coreCount; i++) {
      const khz = Number(readText(this.sysRoot, `devices/system/cpu/cpu${i}/cpufreq/scaling_cur_freq`));
      freqs.push(Number.isFinite(khz) && khz > 0 ? Math.round(khz / 1000) : null);
    }
    return freqs;
  }

  readFilesystems() {
    return parseMounts(readText(this.procRoot, 'mounts')).map((m) => {
      try {
        const s = this.statfs(m.mountpoint);
        const total = s.blocks * s.bsize;
        const free = s.bfree * s.bsize;
        const available = s.bavail * s.bsize;
        const used = total - free;
        return { ...m, total, used, available, usedPercent: total > 0 ? (used / (used + available)) * 100 : null };
      } catch {
        return { ...m, total: null, used: null, available: null, usedPercent: null };
      }
    });
  }

  readNetworkMeta() {
    const ifaces = os.networkInterfaces();
    const route = readText(this.procRoot, 'net/route');
    const hasDefaultRoute = route ? route.split('\n').slice(1).some((l) => l.split('\t')[1] === '00000000') : null;
    return { ifaces, hasDefaultRoute };
  }

  /** Full snapshot. Rates are null on the very first call. */
  sample() {
    const ts = this.clock();
    const stat = parseProcStat(readText(this.procRoot, 'stat'));
    const mem = parseMeminfo(readText(this.procRoot, 'meminfo'));
    const load = parseLoadavg(readText(this.procRoot, 'loadavg'));
    const uptime = parseUptime(readText(this.procRoot, 'uptime'));
    const net = parseNetDev(readText(this.procRoot, 'net/dev'));
    const disk = parseDiskstats(readText(this.procRoot, 'diskstats'));
    const info = this.staticInfo();
    const prev = this.prev;
    const dtSec = prev ? (ts - prev.ts) / 1000 : null;
    const rate = (cur, old) => (dtSec && dtSec > 0 && old != null && cur >= old ? (cur - old) / dtSec : null);

    const coreCount = stat?.cores.length ?? 0;
    const freqs = this.readFrequencies(coreCount);
    const cpu = stat ? {
      model: info.cpuModel,
      cores: coreCount,
      usagePercent: cpuPercent(prev?.stat?.total, stat.total),
      perCore: stat.cores.map((c, i) => ({ core: i, usagePercent: cpuPercent(prev?.stat?.cores[i], c), mhz: freqs[i] })),
      iowaitPercent: prev?.stat ? (() => {
        const dt = stat.total.total - prev.stat.total.total;
        return dt > 0 ? ((stat.total.iowait - prev.stat.total.iowait) / dt) * 100 : null;
      })() : null,
      load,
    } : null;

    const meta = this.readNetworkMeta();
    const network = net ? {
      hasDefaultRoute: meta.hasDefaultRoute,
      tailscaleUp: Boolean(net.tailscale0) && listDir(this.sysRoot, 'class/net').includes('tailscale0'),
      interfaces: Object.entries(net).filter(([n]) => n !== 'lo').map(([name, c]) => ({
        name,
        addresses: (meta.ifaces[name] ?? []).map((a) => ({ family: a.family, address: a.address, cidr: a.cidr })),
        operstate: readText(this.sysRoot, `class/net/${name}/operstate`)?.trim() ?? null,
        rxBytes: c.rxBytes, txBytes: c.txBytes, rxErrors: c.rxErrors, txErrors: c.txErrors,
        rxBps: rate(c.rxBytes, prev?.net?.[name]?.rxBytes),
        txBps: rate(c.txBytes, prev?.net?.[name]?.txBytes),
      })),
    } : null;
    if (network) {
      // Exclude virtual docker/veth bridges from totals to avoid double counting.
      const physical = network.interfaces.filter((i) => !/^(veth|br-|docker)/.test(i.name));
      network.totals = {
        rxBps: physical.length ? physical.reduce((a, i) => (i.rxBps == null || a == null ? null : a + i.rxBps), 0) : null,
        txBps: physical.length ? physical.reduce((a, i) => (i.txBps == null || a == null ? null : a + i.txBps), 0) : null,
      };
    }

    const thermal = this.readThermal();
    const filesystems = this.readFilesystems();
    const storage = {
      filesystems,
      io: disk ? Object.entries(disk).filter(([n]) => !/\d$/.test(n) || /^(mmcblk\d+|nvme\d+n\d+)$/.test(n)).map(([name, d]) => ({
        device: name,
        readBps: rate(d.readBytes, prev?.disk?.[name]?.readBytes),
        writeBps: rate(d.writeBytes, prev?.disk?.[name]?.writeBytes),
      })) : [],
      // SD cards and most USB bridges expose no SMART data via sysfs; reported as unknown, not "healthy".
      health: 'unknown',
    };
    const root = filesystems.find((f) => f.mountpoint === '/') ?? filesystems[0] ?? null;

    this.prev = { ts, stat, net, disk };
    return {
      ts,
      intervalSec: dtSec,
      system: { ...info, uptimeSec: uptime, bootTime: uptime != null ? Math.round(ts - uptime * 1000) : null, processes: this.countProcesses() },
      cpu,
      memory: mem,
      thermal,
      storage,
      network,
      summary: {
        cpuPercent: cpu?.usagePercent ?? null,
        memUsedPercent: mem?.usedPercent ?? null,
        tempC: thermal.cpuCelsius,
        rootDiskUsedPercent: root?.usedPercent ?? null,
        netRxBps: network?.totals?.rxBps ?? null,
        netTxBps: network?.totals?.txBps ?? null,
      },
    };
  }

  countProcesses() {
    const n = listDir(this.procRoot, '.').filter((d) => /^\d+$/.test(d)).length;
    return n || null;
  }

  /** Process list with CPU% computed against the previous call. */
  processes({ limit = 50, sort = 'cpu' } = {}) {
    const ts = this.clock();
    const stat = parseProcStat(readText(this.procRoot, 'stat'));
    const pageSize = 4096;
    const list = [];
    if (!this.users || ts - this.usersAt > 60_000) { this.users = parsePasswd(readText(this.etcRoot, 'passwd')); this.usersAt = ts; }
    const users = this.users;
    const up = Number((readText(this.procRoot, 'uptime') ?? '').split(' ')[0]);
    const bootTime = Number.isFinite(up) && up > 0 ? ts - up * 1000 : null;
    for (const pid of listDir(this.procRoot, '.').filter((d) => /^\d+$/.test(d))) {
      const p = parsePidStat(readText(this.procRoot, `${pid}/stat`));
      if (!p) continue;
      const status = readText(this.procRoot, `${pid}/status`) ?? '';
      const uid = /^Uid:\s+(\d+)/m.exec(status)?.[1];
      const cmdline = (readText(this.procRoot, `${pid}/cmdline`) ?? '').split('\0').filter(Boolean).join(' ').slice(0, 300);
      list.push({
        pid: p.pid, ppid: p.ppid, name: p.comm, state: p.state, threads: p.threads, rssBytes: p.rssPages * pageSize,
        uid: uid != null ? Number(uid) : null, user: uid != null ? users.get(Number(uid)) ?? null : null,
        startTime: bootTime != null && Number.isFinite(p.startTicks) ? Math.round(bootTime + (p.startTicks / CLK_TCK) * 1000) : null,
        command: cmdline || null, cpuTicks: p.utime + p.stime,
      });
    }
    const prev = this.prevProcs;
    const dTotal = prev && stat ? stat.total.total - prev.total : null;
    const cores = stat?.cores.length || 1;
    for (const p of list) {
      const old = prev?.ticks.get(p.pid);
      p.cpuPercent = dTotal && old != null ? Math.max(0, ((p.cpuTicks - old) / dTotal) * 100 * cores) : null;
    }
    this.prevProcs = stat ? { total: stat.total.total, ticks: new Map(list.map((p) => [p.pid, p.cpuTicks])), ts } : null;
    list.sort(sort === 'memory' ? (a, b) => b.rssBytes - a.rssBytes : (a, b) => (b.cpuPercent ?? -1) - (a.cpuPercent ?? -1) || b.rssBytes - a.rssBytes);
    return { total: list.length, processes: list.slice(0, limit) };
  }
}
