import { hasCapability } from '../auth/capabilities.js';

export const TOPICS = Object.freeze({
  'system.metrics': { cap: 'system:read', lossy: true },
  'system.alerts': { cap: 'notifications:read', lossy: false },
  'services.status': { cap: 'services:read', lossy: false },
  'docker.events': { cap: 'docker:read', lossy: false },
  'logs.stream': { cap: 'logs:read', lossy: true, direct: true }, // per-client, see logFollow.js
  'ai.stream': { cap: 'ai:use', lossy: false },
  'tasks.progress': { cap: 'deployments:read', lossy: false },
  'deployments.progress': { cap: 'deployments:read', lossy: false },
  'approvals': { cap: 'deployments:read', lossy: false },
  'projects.update': { cap: 'deployments:read', lossy: false },
  'tunnels.update': { cap: 'deployments:read', lossy: false },
});

const SOFT_LIMIT = 1024 * 1024; // drop lossy messages above this
const HARD_LIMIT = 4 * 1024 * 1024; // disconnect above this (client resumes)

/**
 * Topic fan-out with sequence numbers, bounded replay buffers and backpressure.
 * Protocol (JSON text frames):
 *   client → {op:'subscribe', topics:[...], resume?:{topic:lastSeq}} | {op:'unsubscribe', topics} | {op:'ping'}
 *   server → {op:'event', topic, seq, ts, data} | {op:'subscribed', topics, seqs} | {op:'resync', topic, seq}
 *            {op:'error', code, message} | {op:'pong', ts}
 */
export class WsHub {
  constructor({ logger, bufferSize = 256, heartbeatMs = 30_000 } = {}) {
    this.logger = logger;
    this.bufferSize = bufferSize;
    this.topics = new Map(Object.keys(TOPICS).map((t) => [t, { seq: 0, ring: [] }]));
    this.clients = new Set();
    this.handlers = new Map(); // op -> fn(client, msg)
    this.heartbeat = setInterval(() => this.beat(), heartbeatMs);
    this.heartbeat.unref?.();
  }

  onOp(op, fn) { this.handlers.set(op, fn); }

  publish(topic, data) {
    const t = this.topics.get(topic);
    if (!t) throw new Error(`Unknown topic ${topic}`);
    const ev = { op: 'event', topic, seq: ++t.seq, ts: Date.now(), data };
    t.ring.push(ev);
    if (t.ring.length > this.bufferSize) t.ring.shift();
    const frame = JSON.stringify(ev);
    for (const c of this.clients) if (c.subs.has(topic)) this.send(c, frame, TOPICS[topic].lossy);
    return ev.seq;
  }

  /** Returns false if the frame was dropped. */
  send(client, frame, lossy = false) {
    const ws = client.socket;
    if (ws.readyState !== 1) return false;
    if (ws.bufferedAmount > HARD_LIMIT) {
      this.logger?.warn({ device: client.principal.deviceId }, 'websocket client too slow; closing');
      ws.close(1013, 'Backpressure: reconnect and resume');
      return false;
    }
    if (lossy && ws.bufferedAmount > SOFT_LIMIT) { client.dropped++; return false; }
    ws.send(typeof frame === 'string' ? frame : JSON.stringify(frame));
    return true;
  }

  attach(socket, principal) {
    const client = { socket, principal, subs: new Set(), dropped: 0, alive: true, cleanup: [] };
    this.clients.add(client);
    socket.on('pong', () => { client.alive = true; });
    socket.on('message', (raw) => this.handle(client, raw));
    socket.on('close', () => this.detach(client));
    socket.on('error', () => this.detach(client));
    // Close when the access token expires; the app refreshes and reconnects with resume.
    const ms = Math.max(0, principal.exp * 1000 - Date.now());
    client.expiry = setTimeout(() => socket.close(4001, 'Access token expired'), Math.min(ms, 2 ** 31 - 1));
    this.send(client, { op: 'hello', ts: Date.now(), topics: Object.keys(TOPICS).filter((t) => hasCapability(principal.capabilities, TOPICS[t].cap)) });
    return client;
  }

  detach(client) {
    if (!this.clients.delete(client)) return;
    clearTimeout(client.expiry);
    for (const fn of client.cleanup) { try { fn(); } catch { /* ignore */ } }
  }

  handle(client, raw) {
    let msg;
    try {
      if (raw.length > 64 * 1024) throw new Error('too large');
      msg = JSON.parse(raw.toString());
    } catch {
      return this.send(client, { op: 'error', code: 'BAD_MESSAGE', message: 'Invalid JSON message' });
    }
    // Re-validate the session for every client action (revocation takes effect immediately).
    if (client.revalidate && !client.revalidate()) return client.socket.close(4001, 'Session revoked');
    switch (msg.op) {
      case 'ping': return this.send(client, { op: 'pong', ts: Date.now() });
      case 'subscribe': return this.subscribe(client, msg);
      case 'unsubscribe':
        for (const t of msg.topics ?? []) client.subs.delete(t);
        return this.send(client, { op: 'unsubscribed', topics: msg.topics ?? [] });
      default: {
        const h = this.handlers.get(msg.op);
        if (h) return Promise.resolve().then(() => h(client, msg)).catch((err) => this.send(client, { op: 'error', code: err.code ?? 'ERROR', message: err.message, ref: msg.id }));
        return this.send(client, { op: 'error', code: 'UNKNOWN_OP', message: `Unknown op ${msg.op}` });
      }
    }
  }

  subscribe(client, msg) {
    const accepted = [];
    const seqs = {};
    for (const topic of Array.isArray(msg.topics) ? msg.topics : []) {
      const def = TOPICS[topic];
      if (!def || def.direct) { this.send(client, { op: 'error', code: 'UNKNOWN_TOPIC', message: topic }); continue; }
      if (!hasCapability(client.principal.capabilities, def.cap)) { this.send(client, { op: 'error', code: 'FORBIDDEN', message: `Missing ${def.cap} for ${topic}` }); continue; }
      client.subs.add(topic);
      accepted.push(topic);
      const t = this.topics.get(topic);
      seqs[topic] = t.seq;
      const last = msg.resume?.[topic];
      if (Number.isInteger(last) && last < t.seq) {
        const oldest = t.ring[0]?.seq ?? t.seq + 1;
        if (last + 1 < oldest) this.send(client, { op: 'resync', topic, seq: t.seq });
        else for (const ev of t.ring) if (ev.seq > last) this.send(client, ev);
      }
    }
    this.send(client, { op: 'subscribed', topics: accepted, seqs });
  }

  beat() {
    for (const c of this.clients) {
      if (!c.alive) { c.socket.terminate?.(); this.detach(c); continue; }
      c.alive = false;
      try { c.socket.ping(); } catch { /* ignore */ }
    }
  }

  close() {
    clearInterval(this.heartbeat);
    for (const c of this.clients) { c.socket.close(1001, 'Agent shutting down'); this.detach(c); }
  }
}
