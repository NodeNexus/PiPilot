import { z } from 'zod';
import { ok } from '../plugins.js';
import { badRequest, forbidden, notFound } from '../../utils/errors.js';
import { redactText } from '../../security/redact.js';

const LEVELS = ['emerg', 'alert', 'crit', 'error', 'warning', 'notice', 'info', 'debug'];

/** Logs, notifications, background tasks, deployment history (read side) and audit. */
export default async function opsRoutes(app, { adapters, registry, alerts, jobs, deployments, audit }) {
  // ---------- Logs ----------
  app.get('/logs/sources', { config: { cap: 'logs:read' }, schema: { tags: ['logs'] } }, async () => ok([
    { source: 'pipilot', description: 'PiPilot agent (journald unit pipilot-agent.service)' },
    { source: 'kernel', description: 'Kernel ring buffer via journal' },
    { source: 'journal', description: 'systemd journal for registered units', refs: registry.list('systemd').map((e) => e.ref) },
    { source: 'pm2', description: 'PM2 log files for registered processes', refs: registry.list('pm2').map((e) => e.ref) },
    { source: 'docker', description: 'Docker logs for registered containers', refs: registry.list('docker').map((e) => e.ref) },
  ]));

  app.get('/logs', {
    config: { cap: 'logs:read' },
    schema: {
      tags: ['logs'],
      querystring: z.object({
        source: z.enum(['pipilot', 'kernel', 'journal', 'pm2', 'docker']),
        ref: z.string().max(200).optional(),
        lines: z.coerce.number().int().min(1).max(5000).default(300),
        level: z.enum(LEVELS).optional(), // maximum severity number to include (like journalctl -p)
        q: z.string().max(200).optional(),
      }),
    },
  }, async (req) => {
    const { source, ref, lines, level, q } = req.query;
    let out;
    const need = (kind) => {
      if (!ref) throw badRequest('ref is required for this source');
      if (!registry.findByRef(kind, ref)) throw forbidden(`${kind}:${ref} is not registered with PiPilot`);
      if (!adapters[kind]) throw badRequest(`${kind} management is disabled`);
    };
    switch (source) {
      case 'pipilot': out = await adapters.systemd.logs('pipilot-agent.service', { lines }); break;
      case 'kernel': out = await adapters.systemd.logs('__kernel__', { lines }); break;
      case 'journal': need('systemd'); out = await adapters.systemd.logs(ref, { lines }); break;
      case 'pm2': need('pm2'); out = await adapters.pm2.logs(ref, { lines }); break;
      case 'docker': need('docker'); out = await adapters.docker.logs(ref, { lines }); break;
    }
    const maxLevel = level ? LEVELS.indexOf(level) : LEVELS.length;
    const needle = q?.toLowerCase();
    out = out.filter((l) => LEVELS.indexOf(l.level) <= maxLevel && (!needle || l.message.toLowerCase().includes(needle)));
    return ok(out.map((l) => ({ ...l, message: redactText(l.message) })));
  });

  // ---------- Notifications ----------
  app.get('/notifications/alerts', {
    config: { cap: 'notifications:read' },
    schema: { tags: ['notifications'], querystring: z.object({ open: z.enum(['true', 'false']).default('false'), limit: z.coerce.number().int().min(1).max(500).default(100) }) },
  }, async (req) => ok(alerts.list({ open: req.query.open === 'true', limit: req.query.limit })));

  app.post('/notifications/alerts/:id/ack', { config: { cap: 'notifications:read' }, schema: { tags: ['notifications'], params: z.object({ id: z.uuid() }) } }, async (req) => {
    const r = alerts.db.prepare('UPDATE alerts SET acknowledged_at = ? WHERE id = ? AND acknowledged_at IS NULL').run(Date.now(), req.params.id);
    return ok({ acknowledged: r.changes > 0 });
  });

  app.get('/notifications/rules', { config: { cap: 'notifications:read' }, schema: { tags: ['notifications'] } },
    async () => ok(alerts.db.prepare('SELECT * FROM notification_rules ORDER BY metric').all()));

  app.put('/notifications/rules/:id', {
    config: { cap: 'settings:write' },
    schema: {
      tags: ['notifications'], params: z.object({ id: z.string().max(64) }),
      body: z.object({ threshold: z.number().min(0).max(1000), durationSec: z.number().int().min(0).max(86_400), severity: z.enum(['info', 'warning', 'critical']), enabled: z.boolean() }),
    },
  }, async (req) => {
    const { threshold, durationSec, severity, enabled } = req.body;
    const r = alerts.db.prepare('UPDATE notification_rules SET threshold = ?, duration_sec = ?, severity = ?, enabled = ?, updated_at = ? WHERE id = ?')
      .run(threshold, durationSec, severity, enabled ? 1 : 0, Date.now(), req.params.id);
    if (!r.changes) throw notFound('Rule not found');
    alerts.reload();
    audit.fromRequest(req, 'notifications.rule.update', { resource: `rule:${req.params.id}`, detail: req.body });
    return ok(alerts.db.prepare('SELECT * FROM notification_rules WHERE id = ?').get(req.params.id));
  });

  // ---------- Background tasks (durable job queue) ----------
  app.get('/tasks', {
    config: { cap: 'deployments:read' },
    schema: { tags: ['tasks'], querystring: z.object({ status: z.enum(['queued', 'running', 'succeeded', 'failed', 'cancelled', 'interrupted']).optional(), limit: z.coerce.number().int().min(1).max(200).default(50) }) },
  }, async (req) => ok(jobs.list(req.query)));

  app.get('/tasks/:id', { config: { cap: 'deployments:read' }, schema: { tags: ['tasks'], params: z.object({ id: z.uuid() }) } }, async (req) => {
    const j = jobs.get(req.params.id);
    if (!j) throw notFound('Task not found');
    return ok(j);
  });

  app.post('/tasks', {
    config: { cap: 'audit:read', idempotent: true },
    schema: { tags: ['tasks'], body: z.object({ kind: z.enum(['maintenance.db_integrity']) }) },
  }, async (req, reply) => {
    const job = jobs.enqueue({ kind: req.body.kind, createdBy: req.principal.deviceId, idempotencyKey: req.headers['idempotency-key'] ?? null });
    audit.fromRequest(req, 'tasks.create', { resource: `job:${job.id}`, detail: { kind: job.kind } });
    return reply.status(202).send(ok(job));
  });

  app.post('/tasks/:id/cancel', { config: { cap: 'deployments:approve' }, schema: { tags: ['tasks'], params: z.object({ id: z.uuid() }) } }, async (req) => {
    const j = jobs.cancel(req.params.id);
    if (!j) throw notFound('Task not found');
    audit.fromRequest(req, 'tasks.cancel', { resource: `job:${j.id}`, detail: { status: j.status } });
    // Cancellation of a running job is a request: handlers stop at a safe point; completed work is not undone.
    return ok({ ...j, note: j.status === 'running' ? 'Cancellation requested; the task stops at the next safe point. Completed steps are not undone automatically.' : undefined });
  });

  // ---------- Deployment history (execution engines arrive in Milestone 4) ----------
  app.get('/deployments', { config: { cap: 'deployments:read' }, schema: { tags: ['deployments'], querystring: z.object({ limit: z.coerce.number().int().min(1).max(200).default(50) }) } },
    async (req) => ok(deployments.list(req.query)));
  app.get('/deployments/:id', { config: { cap: 'deployments:read' }, schema: { tags: ['deployments'], params: z.object({ id: z.uuid() }) } },
    async (req) => ok(deployments.get(req.params.id)));
  app.get('/deployments/:id/events', {
    config: { cap: 'deployments:read' },
    schema: { tags: ['deployments'], params: z.object({ id: z.uuid() }), querystring: z.object({ afterSeq: z.coerce.number().int().min(0).default(0) }) },
  }, async (req) => ok(deployments.events(req.params.id, req.query.afterSeq)));

  // ---------- Audit ----------
  app.get('/audit', {
    config: { cap: 'audit:read' },
    schema: { tags: ['audit'], querystring: z.object({ limit: z.coerce.number().int().min(1).max(500).default(100), before: z.coerce.number().int().optional() }) },
  }, async (req) => {
    const rows = audit.list(req.query);
    return ok(rows, { nextCursor: rows.length === req.query.limit ? rows.at(-1).id : null });
  });
}
