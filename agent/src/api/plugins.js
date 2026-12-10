import crypto from 'node:crypto';
import { z } from 'zod';
import { AppError } from '../utils/errors.js';
import { hasCapability } from '../auth/capabilities.js';
import { canonicalJson } from '../deployment/stateMachine.js';

export const ok = (data, meta) => (meta ? { ok: true, data, meta } : { ok: true, data });

/** Fastify ⇄ Zod: route schemas are Zod objects; validation runs through safeParse. */
export function installZod(app) {
  app.setValidatorCompiler(({ schema }) => (data) => {
    const r = schema.safeParse(data);
    return r.success ? { value: r.data } : { error: Object.assign(new Error('Validation failed'), { validation: r.error.issues }) };
  });
  app.setSerializerCompiler(() => (data) => JSON.stringify(data));
}

/** Convert Zod route schemas to JSON Schema for OpenAPI output. */
export function zodToOpenApi({ schema, url }) {
  if (!schema) return { schema, url };
  const out = {};
  for (const [k, v] of Object.entries(schema)) {
    if (v instanceof z.ZodType) {
      try { out[k] = z.toJSONSchema(v, { io: 'input', unrepresentable: 'any' }); } catch { out[k] = {}; }
      delete out[k].$schema;
    } else out[k] = v;
  }
  return { schema: out, url };
}

export function installErrorHandler(app) {
  app.setErrorHandler((err, req, reply) => {
    let status = err.statusCode ?? 500;
    let body;
    if (err.validation) {
      status = 400;
      body = { code: 'VALIDATION_ERROR', message: 'Request validation failed', details: err.validation.map?.((i) => ({ path: i.path?.join?.('.') ?? i.instancePath, message: i.message })) };
    } else if (err instanceof AppError) {
      body = { code: err.code, message: err.message, details: err.details };
    } else if (status === 429) {
      body = { code: 'RATE_LIMITED', message: 'Too many requests' };
    } else if (status < 500) {
      body = { code: err.code ?? 'BAD_REQUEST', message: err.message };
    } else {
      req.log.error({ err }, 'unhandled error');
      body = { code: 'INTERNAL', message: 'Internal server error' };
    }
    reply.status(status).send({ ok: false, error: { ...body, requestId: req.id } });
  });
  app.setNotFoundHandler((req, reply) => reply.status(404).send({ ok: false, error: { code: 'NOT_FOUND', message: 'Route not found', requestId: req.id } }));
}

/**
 * Authentication + capability authorization.
 * Routes are authenticated by default; `config: { public: true }` opts out,
 * `config: { cap: 'x:y' }` requires a capability.
 */
export function installAuth(app, { auth, audit }) {
  app.decorateRequest('principal', null);
  app.addHook('onRequest', async (req) => {
    const cfg = req.routeOptions?.config ?? {};
    if (cfg.public || !req.routeOptions?.url) return;
    const header = req.headers.authorization;
    const token = typeof header === 'string' && header.startsWith('Bearer ') ? header.slice(7) : null;
    const principal = token ? auth.authenticate(token) : null;
    if (!principal) throw new AppError(401, 'UNAUTHORIZED', 'Invalid or missing access token');
    req.principal = principal;
    if (cfg.cap && !hasCapability(principal.capabilities, cfg.cap)) {
      audit.fromRequest(req, `${req.method} ${req.routeOptions.url}`, { outcome: 'denied', detail: { missing: cfg.cap } });
      throw new AppError(403, 'FORBIDDEN', `Missing capability ${cfg.cap}`);
    }
  });
}

const KEY_RE = /^[A-Za-z0-9_-]{8,128}$/;

/** Idempotency-Key support for mutating routes with `config: { idempotent: true }`. */
export function installIdempotency(app, { db }) {
  const q = {
    get: db.prepare('SELECT * FROM idempotency_keys WHERE actor_id = ? AND key = ?'),
    insert: db.prepare(`INSERT INTO idempotency_keys (actor_id, key, method, route, request_hash, status, created_at) VALUES (?, ?, ?, ?, ?, 'in_progress', ?)`),
    complete: db.prepare(`UPDATE idempotency_keys SET status = 'completed', status_code = ?, response = ? WHERE actor_id = ? AND key = ?`),
    remove: db.prepare('DELETE FROM idempotency_keys WHERE actor_id = ? AND key = ?'),
    prune: db.prepare('DELETE FROM idempotency_keys WHERE created_at < ?'),
  };
  const pruneTimer = setInterval(() => q.prune.run(Date.now() - 86_400_000), 3_600_000);
  pruneTimer.unref?.();
  app.addHook('onClose', async () => clearInterval(pruneTimer));

  app.addHook('preHandler', async (req, reply) => {
    if (!req.routeOptions?.config?.idempotent) return;
    const key = req.headers['idempotency-key'];
    if (key == null) return;
    if (typeof key !== 'string' || !KEY_RE.test(key)) throw new AppError(400, 'BAD_REQUEST', 'Invalid Idempotency-Key');
    const actor = req.principal?.deviceId ?? 'anonymous';
    const hash = crypto.createHash('sha256').update(`${req.method} ${req.url}\n${canonicalJson(req.body ?? null)}`).digest('hex');
    const existing = q.get.get(actor, key);
    if (existing) {
      if (existing.request_hash !== hash) throw new AppError(422, 'IDEMPOTENCY_MISMATCH', 'Idempotency-Key was used with a different request');
      if (existing.status === 'in_progress') throw new AppError(409, 'IN_PROGRESS', 'A request with this Idempotency-Key is still in progress');
      reply.header('idempotent-replayed', 'true').header('content-type', 'application/json; charset=utf-8');
      return reply.status(existing.status_code).send(existing.response);
    }
    q.insert.run(actor, key, req.method, req.routeOptions.url, hash, Date.now());
    req.idempotency = { actor, key };
  });

  app.addHook('onSend', async (req, reply, payload) => {
    if (!req.idempotency) return payload;
    const { actor, key } = req.idempotency;
    if (reply.statusCode >= 500) q.remove.run(actor, key); // allow retry after server errors
    else q.complete.run(reply.statusCode, typeof payload === 'string' ? payload : JSON.stringify(payload), actor, key);
    return payload;
  });
}
