import { readText } from './procfs.js';

const STATES = { '01': 'ESTABLISHED', '0A': 'LISTEN', '06': 'TIME_WAIT', '08': 'CLOSE_WAIT' };

function hexToIpv4(hex) {
  const n = parseInt(hex, 16);
  return [n & 255, (n >> 8) & 255, (n >> 16) & 255, (n >>> 24) & 255].join('.');
}
function hexToIpv6(hex) {
  // /proc/net/tcp6 stores four little-endian 32-bit words.
  const words = hex.match(/.{8}/g).map((w) => w.match(/../g).reverse().join(''));
  const groups = words.join('').match(/.{4}/g).map((g) => g.replace(/^0+(?=.)/, ''));
  return groups.join(':').replace(/(^|:)0(:0)+(:|$)/, '::');
}

/** Parse /proc/net/{tcp,tcp6,udp,udp6}. */
export function parseProcNet(text, proto) {
  if (!text) return [];
  const out = [];
  for (const line of text.split('\n').slice(1)) {
    const f = line.trim().split(/\s+/);
    if (f.length < 10) continue;
    const [lip, lport] = f[1].split(':');
    const v6 = lip.length > 8;
    out.push({
      proto, address: v6 ? hexToIpv6(lip) : hexToIpv4(lip), port: parseInt(lport, 16),
      state: STATES[f[3]] ?? f[3], uid: Number(f[7]), inode: Number(f[9]),
    });
  }
  return out;
}

/** Listening TCP sockets + bound UDP sockets on the host. */
export function listeningPorts(procRoot) {
  const all = [
    ...parseProcNet(readText(procRoot, 'net/tcp'), 'tcp'),
    ...parseProcNet(readText(procRoot, 'net/tcp6'), 'tcp6'),
    ...parseProcNet(readText(procRoot, 'net/udp'), 'udp'),
    ...parseProcNet(readText(procRoot, 'net/udp6'), 'udp6'),
  ];
  const seen = new Set();
  return all
    .filter((s) => (s.proto.startsWith('tcp') ? s.state === 'LISTEN' : s.port > 0))
    .filter((s) => { const k = `${s.proto}:${s.address}:${s.port}`; if (seen.has(k)) return false; seen.add(k); return true; })
    .sort((a, b) => a.port - b.port);
}

/** uid → user name from /etc/passwd (for process and socket owners). */
export function parsePasswd(text) {
  const m = new Map();
  for (const line of (text ?? '').split('\n')) {
    const f = line.split(':');
    if (f.length >= 3 && /^\d+$/.test(f[2])) m.set(Number(f[2]), f[0]);
  }
  return m;
}
