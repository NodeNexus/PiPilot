import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import https from 'node:https';
import crypto from 'node:crypto';

/** Private, link-local and loopback ranges. Anything else (including a router port-forward from the internet) is dropped. */
export function isLocalAddress(addr) {
  const a = String(addr ?? '').toLowerCase().replace(/^::ffff:/, '');
  if (a === '::1' || a.startsWith('fe80:') || /^f[cd][0-9a-f]{2}:/.test(a)) return true;
  const m = a.match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)$/);
  if (!m) return false;
  const [x, y] = [Number(m[1]), Number(m[2])];
  return x === 10 || x === 127 || (x === 192 && y === 168) || (x === 172 && y >= 16 && y <= 31) || (x === 169 && y === 254);
}

/** The Pi's own Wi-Fi/Ethernet IPv4 addresses (not Docker bridges, tunnels or Tailscale). */
export function lanAddresses(interfaces = os.networkInterfaces()) {
  const out = [];
  for (const [name, list] of Object.entries(interfaces)) {
    if (/^(lo|docker|br-|veth|virbr|tailscale|tun|tap|wg|cni|flannel)/i.test(name)) continue;
    for (const i of list ?? []) if (!i.internal && i.family === 'IPv4' && isLocalAddress(i.address) && !i.address.startsWith('169.254.')) out.push(i.address);
  }
  return out;
}

/**
 * Optional HTTPS listener for phones on the same network as the Pi. It uses a self-signed certificate that the app
 * pins by SHA-256 fingerprint, learned over its already-trusted connection. Same API, same authentication.
 * Off unless `lan.enabled`; the main listener stays on loopback either way.
 */
export function createLanListener({ app, config, logger, interfaces }) {
  let server = null;
  let fingerprint = null;
  let error = null;
  const certFile = config.lan.certFile ?? path.join(config.dataDir, 'lan', 'cert.pem');
  const keyFile = config.lan.keyFile ?? path.join(config.dataDir, 'lan', 'key.pem');

  /** Clients on this listener are not behind a proxy: forwarded headers would let them forge their address. */
  const sanitize = (req) => {
    for (const h of Object.keys(req.headers)) if (h === 'forwarded' || h === 'x-real-ip' || h.startsWith('x-forwarded-')) delete req.headers[h];
  };

  async function start() {
    if (!config.lan.enabled || server) return;
    let cert;
    let key;
    try {
      cert = fs.readFileSync(certFile);
      key = fs.readFileSync(keyFile);
      fingerprint = crypto.createHash('sha256').update(new crypto.X509Certificate(cert).raw).digest('hex');
    } catch (err) {
      error = 'LAN access is enabled but its certificate is missing. Run the installer with --with-lan.';
      logger?.error({ err: err.message }, error);
      return;
    }
    const s = https.createServer({ cert, key, minVersion: 'TLSv1.2' }, (req, res) => { sanitize(req); app.server.emit('request', req, res); });
    s.on('upgrade', (req, socket, head) => { sanitize(req); app.server.emit('upgrade', req, socket, head); });
    s.on('connection', (socket) => { if (!isLocalAddress(socket.remoteAddress)) socket.destroy(); });
    try {
      await new Promise((resolve, reject) => { s.once('error', reject); s.listen(config.lan.port, config.lan.host, () => { s.off('error', reject); resolve(); }); });
    } catch (err) {
      error = `LAN listener could not start: ${err.message}`;
      logger?.error(error);
      return;
    }
    server = s;
    error = null;
    logger?.info({ port: s.address().port }, 'LAN listener started (HTTPS, local addresses only)');
  }

  async function stop() {
    const s = server;
    server = null;
    if (!s) return;
    s.closeAllConnections?.();
    await new Promise((resolve) => s.close(() => resolve()));
  }

  function info() {
    const port = server?.address().port ?? config.lan.port;
    return {
      enabled: config.lan.enabled, listening: Boolean(server), error,
      urls: server ? lanAddresses(interfaces?.()).map((a) => `https://${a}:${port}`) : [],
      fingerprint: server ? fingerprint : null,
    };
  }

  return { start, stop, info, port: () => server?.address().port ?? null };
}
