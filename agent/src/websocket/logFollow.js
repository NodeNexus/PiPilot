import fs from 'node:fs';
import { hasCapability } from '../auth/capabilities.js';
import { redactText } from '../security/redact.js';
import { forbidden, badRequest } from '../utils/errors.js';

const MAX_FOLLOWERS = 4;
const MAX_LINE = 8192;
const PIPILOT_UNIT = 'pipilot-agent.service';

/**
 * Registers the `logs.follow` / `logs.stop` ops on the hub. Each follower streams
 * redacted lines to one client as {op:'event', topic:'logs.stream', stream:id, data}.
 * Sources: journal (registered units), kernel, pipilot, docker (registered), pm2 (registered).
 */
export function registerLogFollow(hub, { systemd, docker, pm2, registry }) {
  hub.onOp('logs.follow', async (client, msg) => {
    if (!hasCapability(client.principal.capabilities, 'logs:read')) throw forbidden('Missing logs:read');
    const id = String(msg.id ?? '').slice(0, 64);
    if (!id) throw badRequest('Follow id required');
    client.followers ??= new Map();
    if (client.followers.size >= MAX_FOLLOWERS) throw badRequest(`At most ${MAX_FOLLOWERS} log streams per connection`);
    if (client.followers.has(id)) throw badRequest('Duplicate follow id');

    const emit = (level, message, ts = Date.now(), source = msg.source) => hub.send(client, {
      op: 'event', topic: 'logs.stream', stream: id,
      data: { ts, level, source, message: redactText(String(message).slice(0, MAX_LINE)) },
    }, true);

    let stop;
    switch (msg.source) {
      case 'kernel':
      case 'pipilot':
      case 'journal': {
        const unit = msg.source === 'kernel' ? '__kernel__' : msg.source === 'pipilot' ? PIPILOT_UNIT : msg.ref;
        if (msg.source === 'journal' && !registry.findByRef('systemd', unit)) throw forbidden('Unit is not registered with PiPilot');
        const child = systemd.follow(unit);
        let buf = '';
        child.stdout.setEncoding('utf8');
        child.stdout.on('data', (chunk) => {
          buf += chunk;
          let nl;
          while ((nl = buf.indexOf('\n')) >= 0) {
            const line = buf.slice(0, nl); buf = buf.slice(nl + 1);
            try {
              const j = JSON.parse(line);
              emit(['emerg', 'alert', 'crit', 'error', 'warning', 'notice', 'info', 'debug'][Number(j.PRIORITY)] ?? 'info',
                Array.isArray(j.MESSAGE) ? Buffer.from(j.MESSAGE).toString('utf8') : j.MESSAGE ?? '',
                Math.floor(Number(j.__REALTIME_TIMESTAMP) / 1000) || Date.now(), j.SYSLOG_IDENTIFIER ?? msg.source);
            } catch { /* partial */ }
          }
          if (buf.length > 1 << 20) buf = '';
        });
        child.on('error', (err) => emit('error', `log stream failed: ${err.message}`));
        stop = () => child.kill('SIGTERM');
        break;
      }
      case 'docker': {
        if (!registry.findByRef('docker', msg.ref)) throw forbidden('Container is not registered with PiPilot');
        let since = Date.now();
        let busy = false;
        const timer = setInterval(async () => {
          if (busy) return;
          busy = true;
          try {
            const lines = await docker.logs(msg.ref, { lines: 500, since });
            for (const l of lines) { if (l.ts && l.ts >= since) since = l.ts + 1; emit(l.level, l.message, l.ts ?? Date.now()); }
          } catch (err) { emit('error', `log stream failed: ${err.message}`); }
          busy = false;
        }, 2000);
        stop = () => clearInterval(timer);
        break;
      }
      case 'pm2': {
        if (!registry.findByRef('pm2', msg.ref)) throw forbidden('PM2 process is not registered with PiPilot');
        const p = await pm2.status(msg.ref);
        const files = [[p.outLog, 'info'], [p.errLog, 'error']].filter(([f]) => f);
        const offsets = new Map(files.map(([f]) => [f, safeSize(f)]));
        const timer = setInterval(() => {
          for (const [f, level] of files) {
            const size = safeSize(f);
            let off = offsets.get(f);
            if (size < off) off = 0; // rotated
            if (size > off) {
              const len = Math.min(size - off, 256 * 1024);
              const fd = fs.openSync(f, 'r');
              const b = Buffer.alloc(len);
              fs.readSync(fd, b, 0, len, off);
              fs.closeSync(fd);
              offsets.set(f, off + len);
              for (const line of b.toString('utf8').split('\n')) if (line) emit(level, line);
            } else offsets.set(f, off);
          }
        }, 1000);
        stop = () => clearInterval(timer);
        break;
      }
      default:
        throw badRequest('Unknown log source');
    }
    client.followers.set(id, stop);
    client.cleanup.push(() => stop());
    hub.send(client, { op: 'logs.following', id, source: msg.source, ref: msg.ref ?? null });
  });

  hub.onOp('logs.stop', (client, msg) => {
    const stop = client.followers?.get(msg.id);
    if (stop) { stop(); client.followers.delete(msg.id); }
    hub.send(client, { op: 'logs.stopped', id: msg.id });
  });
}

function safeSize(f) {
  try { return fs.statSync(f).size; } catch { return 0; }
}
