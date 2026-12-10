import crypto from 'node:crypto';
import { EventEmitter } from 'node:events';
import { conflict, badRequest } from './errors.js';

/**
 * Durable in-process job queue backed by SQLite.
 * - Jobs survive client disconnects and agent restarts.
 * - Idempotency keys de-duplicate submissions.
 * - On startup, jobs left 'running' are re-queued if their handler is declared
 *   idempotent, otherwise marked 'interrupted' (never silently re-executed).
 * Emits 'update' with the job row on every state change.
 */
export class JobQueue extends EventEmitter {
  constructor({ db, logger, concurrency = 2, pollMs = 1000, clock = () => Date.now() }) {
    super();
    Object.assign(this, { db, logger, concurrency, pollMs, clock });
    this.handlers = new Map();
    this.running = new Map(); // id -> AbortController
    this.timer = null;
  }

  register(kind, handler, { idempotent = false, timeoutMs = 30 * 60_000 } = {}) {
    this.handlers.set(kind, { handler, idempotent, timeoutMs });
  }

  enqueue({ kind, payload = {}, idempotencyKey = null, maxAttempts = 1, createdBy = null, runAfter = null }) {
    if (!this.handlers.has(kind)) throw badRequest(`Unknown job kind: ${kind}`);
    if (idempotencyKey) {
      const existing = this.db.prepare('SELECT * FROM jobs WHERE idempotency_key = ?').get(idempotencyKey);
      if (existing) {
        if (existing.kind !== kind || existing.payload !== JSON.stringify(payload)) throw conflict('Idempotency key reused with a different request');
        return this.decode(existing);
      }
    }
    const t = this.clock();
    const id = crypto.randomUUID();
    this.db.prepare(`INSERT INTO jobs (id, kind, status, idempotency_key, payload, max_attempts, run_after, created_by, created_at)
      VALUES (?, ?, 'queued', ?, ?, ?, ?, ?, ?)`).run(id, kind, idempotencyKey, JSON.stringify(payload), maxAttempts, runAfter ?? t, createdBy, t);
    const job = this.get(id);
    this.emit('update', job);
    setImmediate(() => this.pump());
    return job;
  }

  decode(r) {
    return r && { ...r, payload: JSON.parse(r.payload), result: r.result ? JSON.parse(r.result) : null };
  }

  get(id) {
    return this.decode(this.db.prepare('SELECT * FROM jobs WHERE id = ?').get(id));
  }

  list({ status, limit = 50 } = {}) {
    return this.db.prepare(`SELECT * FROM jobs ${status ? 'WHERE status = ?' : ''} ORDER BY created_at DESC LIMIT ?`)
      .all(...(status ? [status, limit] : [limit])).map((r) => this.decode(r));
  }

  recover() {
    const stale = this.db.prepare("SELECT * FROM jobs WHERE status = 'running'").all();
    for (const j of stale) {
      const h = this.handlers.get(j.kind);
      if (h?.idempotent && j.attempts < j.max_attempts) {
        this.db.prepare("UPDATE jobs SET status = 'queued' WHERE id = ?").run(j.id);
      } else {
        this.db.prepare("UPDATE jobs SET status = 'interrupted', error = ?, finished_at = ? WHERE id = ?")
          .run('Agent restarted while the job was running; it was not re-executed automatically.', this.clock(), j.id);
      }
      this.emit('update', this.get(j.id));
    }
    return stale.length;
  }

  start() {
    this.stopped = false;
    this.recover();
    this.timer = setInterval(() => this.pump(), this.pollMs);
    this.timer.unref?.();
    this.pump();
  }

  /** Stop pumping, abort running handlers and wait (bounded) for them to settle. */
  async stop({ waitMs = 5000 } = {}) {
    this.stopped = true;
    clearInterval(this.timer);
    for (const ac of this.running.values()) ac.abort(new Error('Agent shutting down'));
    const pending = [...(this.inflight ?? [])];
    if (pending.length) await Promise.race([Promise.allSettled(pending), new Promise((r) => setTimeout(r, waitMs).unref?.())]);
  }

  cancel(id) {
    const job = this.get(id);
    if (!job) return null;
    if (job.status === 'queued') {
      this.db.prepare("UPDATE jobs SET status = 'cancelled', finished_at = ? WHERE id = ? AND status = 'queued'").run(this.clock(), id);
    } else if (job.status === 'running') {
      // Handlers receive the abort signal and decide how to stop safely.
      this.running.get(id)?.abort(new Error('Cancelled by user'));
    }
    const updated = this.get(id);
    this.emit('update', updated);
    return updated;
  }

  pump() {
    if (this.stopped) return;
    while (this.running.size < this.concurrency) {
      const t = this.clock();
      const next = this.db.prepare("SELECT * FROM jobs WHERE status = 'queued' AND run_after <= ? ORDER BY created_at LIMIT 1").get(t);
      if (!next) return;
      const claimed = this.db.prepare("UPDATE jobs SET status = 'running', attempts = attempts + 1, started_at = ? WHERE id = ? AND status = 'queued'").run(t, next.id);
      if (!claimed.changes) continue;
      this.inflight ??= new Set();
      const p = this.execute(this.get(next.id)).finally(() => this.inflight.delete(p));
      this.inflight.add(p);
    }
  }

  async execute(job) {
    const h = this.handlers.get(job.kind);
    const ac = new AbortController();
    this.running.set(job.id, ac);
    this.emit('update', job);
    const timer = setTimeout(() => ac.abort(new Error('Job timed out')), h.timeoutMs);
    try {
      const result = await h.handler(job.payload, { signal: ac.signal, jobId: job.id, logger: this.logger });
      this.db.prepare("UPDATE jobs SET status = 'succeeded', result = ?, finished_at = ? WHERE id = ?").run(JSON.stringify(result ?? null), this.clock(), job.id);
    } catch (err) {
      const fresh = this.get(job.id);
      const cancelled = ac.signal.aborted && /Cancelled/.test(String(ac.signal.reason?.message));
      const retry = !cancelled && h.idempotent && fresh.attempts < fresh.max_attempts;
      this.db.prepare('UPDATE jobs SET status = ?, error = ?, finished_at = ?, run_after = ? WHERE id = ?')
        .run(cancelled ? 'cancelled' : retry ? 'queued' : 'failed', String(err?.message ?? err), retry ? null : this.clock(), this.clock() + 2 ** fresh.attempts * 1000, job.id);
      this.logger?.warn({ err, jobId: job.id, kind: job.kind }, 'job failed');
    } finally {
      clearTimeout(timer);
      this.running.delete(job.id);
      this.emit('update', this.get(job.id));
      setImmediate(() => this.pump());
    }
  }
}
