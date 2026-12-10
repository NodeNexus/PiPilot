/**
 * Pure parsers for Linux /proc and /sys text formats, plus safe readers.
 * Parsers never invent values: missing fields become null.
 */
import fs from 'node:fs';
import path from 'node:path';

export function readText(root, rel) {
  try {
    return fs.readFileSync(path.join(root, rel), 'utf8');
  } catch {
    return null;
  }
}

export function listDir(root, rel) {
  try {
    return fs.readdirSync(path.join(root, rel));
  } catch {
    return [];
  }
}

/** /proc/stat → aggregate + per-core jiffies. */
export function parseProcStat(text) {
  if (!text) return null;
  const out = { total: null, cores: [] };
  for (const line of text.split('\n')) {
    const m = /^cpu(\d*)\s+(.+)$/.exec(line);
    if (!m) continue;
    const v = m[2].trim().split(/\s+/).map(Number);
    // user nice system idle iowait irq softirq steal (guest fields are included in user/nice)
    const [user, nice, system, idle, iowait = 0, irq = 0, softirq = 0, steal = 0] = v;
    const idleAll = idle + iowait;
    const total = user + nice + system + idle + iowait + irq + softirq + steal;
    const entry = { idle: idleAll, total, iowait };
    if (m[1] === '') out.total = entry;
    else out.cores[Number(m[1])] = entry;
  }
  return out.total ? out : null;
}

/** Utilisation % between two parseProcStat entries; null if not computable. */
export function cpuPercent(prev, cur) {
  if (!prev || !cur) return null;
  const dt = cur.total - prev.total;
  const di = cur.idle - prev.idle;
  if (dt <= 0) return null;
  return Math.min(100, Math.max(0, ((dt - di) / dt) * 100));
}

/** /proc/meminfo → bytes. */
export function parseMeminfo(text) {
  if (!text) return null;
  const kv = {};
  for (const line of text.split('\n')) {
    const m = /^(\w+(?:\(\w+\))?):\s+(\d+)(?:\s+kB)?/.exec(line);
    if (m) kv[m[1]] = Number(m[2]) * 1024;
  }
  if (kv.MemTotal == null) return null;
  const available = kv.MemAvailable ?? null; // kernels ≥3.14
  const cached = (kv.Cached ?? 0) + (kv.SReclaimable ?? 0);
  return {
    total: kv.MemTotal,
    free: kv.MemFree ?? null,
    available,
    used: available != null ? kv.MemTotal - available : null,
    buffers: kv.Buffers ?? null,
    cached,
    usedPercent: available != null ? ((kv.MemTotal - available) / kv.MemTotal) * 100 : null,
    swap: {
      total: kv.SwapTotal ?? 0,
      free: kv.SwapFree ?? 0,
      used: (kv.SwapTotal ?? 0) - (kv.SwapFree ?? 0),
    },
  };
}

export function parseLoadavg(text) {
  if (!text) return null;
  const [l1, l5, l15, procs] = text.trim().split(/\s+/);
  const [running, total] = (procs ?? '').split('/').map(Number);
  return { load1: Number(l1), load5: Number(l5), load15: Number(l15), runnable: running ?? null, threads: total ?? null };
}

export function parseUptime(text) {
  if (!text) return null;
  const s = Number(text.trim().split(/\s+/)[0]);
  return Number.isFinite(s) ? s : null;
}

/** /proc/cpuinfo → model description. Raspberry Pi arm64 lacks "model name", so map CPU part IDs. */
const ARM_PARTS = { '0xd03': 'Cortex-A53', '0xd04': 'Cortex-A35', '0xd05': 'Cortex-A55', '0xd07': 'Cortex-A57', '0xd08': 'Cortex-A72', '0xd0b': 'Cortex-A76', '0xb76': 'ARM1176' };
export function parseCpuinfo(text) {
  if (!text) return { model: null, cores: null, hardware: null };
  let modelName = null, part = null, hardware = null, model = null, cores = 0;
  for (const line of text.split('\n')) {
    const [k, ...rest] = line.split(':');
    const key = k?.trim();
    const val = rest.join(':').trim();
    if (key === 'processor') cores++;
    else if (key === 'model name' && !modelName) modelName = val;
    else if (key === 'CPU part' && !part) part = val.toLowerCase();
    else if (key === 'Hardware') hardware = val;
    else if (key === 'Model') model = val;
  }
  return { model: modelName ?? (part ? ARM_PARTS[part] ?? `ARM part ${part}` : null), cores: cores || null, hardware, board: model };
}

/** /proc/net/dev → { iface: { rxBytes, txBytes, rxPackets, txPackets, rxErrors, txErrors } } */
export function parseNetDev(text) {
  if (!text) return null;
  const out = {};
  for (const line of text.split('\n').slice(2)) {
    const m = /^\s*([^:\s]+):\s*(.+)$/.exec(line);
    if (!m) continue;
    const f = m[2].trim().split(/\s+/).map(Number);
    out[m[1]] = { rxBytes: f[0], rxPackets: f[1], rxErrors: f[2], txBytes: f[8], txPackets: f[9], txErrors: f[10] };
  }
  return out;
}

/** /proc/diskstats → { dev: { readBytes, writeBytes } } (sectors are always 512 bytes here). */
export function parseDiskstats(text) {
  if (!text) return null;
  const out = {};
  for (const line of text.split('\n')) {
    const f = line.trim().split(/\s+/);
    if (f.length < 14) continue;
    const name = f[2];
    if (/^(loop|ram|zram)\d+/.test(name)) continue;
    out[name] = { readBytes: Number(f[5]) * 512, writeBytes: Number(f[9]) * 512, ioMs: Number(f[12]) };
  }
  return out;
}

const REAL_FS = new Set(['ext2', 'ext3', 'ext4', 'xfs', 'btrfs', 'f2fs', 'vfat', 'exfat', 'ntfs', 'ntfs3', 'fuseblk', 'zfs', 'nfs', 'nfs4', 'cifs']);
/** /proc/mounts → real (block/network) filesystems, de-duplicated by device. */
export function parseMounts(text) {
  if (!text) return [];
  const seen = new Set();
  const out = [];
  for (const line of text.split('\n')) {
    const [device, mountpoint, fstype, options] = line.split(' ');
    if (!device || !REAL_FS.has(fstype)) continue;
    const mp = mountpoint.replace(/\\040/g, ' ');
    if (seen.has(device)) continue;
    seen.add(device);
    out.push({ device, mountpoint: mp, fstype, readOnly: (options ?? '').split(',').includes('ro') });
  }
  return out;
}

/** Raspberry Pi firmware get_throttled bitmask decoding. */
export function decodeThrottled(value) {
  if (value == null || Number.isNaN(value)) return null;
  const bit = (n) => Boolean(value & (1 << n));
  return {
    raw: `0x${value.toString(16)}`,
    underVoltageNow: bit(0), freqCappedNow: bit(1), throttledNow: bit(2), softTempLimitNow: bit(3),
    underVoltageOccurred: bit(16), freqCappedOccurred: bit(17), throttledOccurred: bit(18), softTempLimitOccurred: bit(19),
  };
}

export function parseOsRelease(text) {
  if (!text) return null;
  const kv = {};
  for (const line of text.split('\n')) {
    const m = /^([A-Z_]+)=("?)(.*)\2$/.exec(line.trim());
    if (m) kv[m[1]] = m[3];
  }
  return { prettyName: kv.PRETTY_NAME ?? null, id: kv.ID ?? null, versionId: kv.VERSION_ID ?? null, codename: kv.VERSION_CODENAME ?? null };
}

/** /proc/<pid>/stat → fields (comm may contain spaces and parentheses). */
export function parsePidStat(text) {
  if (!text) return null;
  const open = text.indexOf('(');
  const close = text.lastIndexOf(')');
  if (open < 0 || close < 0) return null;
  const pid = Number(text.slice(0, open).trim());
  const comm = text.slice(open + 1, close);
  const f = text.slice(close + 2).split(' ');
  // f[i] is stat field (i + 3) in proc(5) numbering: utime=14, stime=15, nice=19, num_threads=20, starttime=22, rss=24.
  return {
    pid, comm, state: f[0], ppid: Number(f[1]),
    utime: Number(f[11]), stime: Number(f[12]), nice: Number(f[16]), threads: Number(f[17]),
    startTicks: Number(f[19]), rssPages: Number(f[21]),
  };
}
