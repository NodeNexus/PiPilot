import { z } from 'zod';
import { ok } from '../plugins.js';
import { badRequest } from '../../utils/errors.js';
import { redactText } from '../../security/redact.js';

export default async function serviceRoutes(app, { registry, adapters, audit, hub }) {
  const adapterFor = (kind) => {
    const a = adapters[kind];
    if (!a) throw badRequest(`${kind} management is disabled`);
    return a;
  };
  const statusOf = async (entry) => {
    try {
      const a = adapterFor(entry.kind);
      const status = entry.kind === 'docker' ? await a.inspectContainer(entry.ref) : await a.status(entry.ref);
      return { ...entry, status };
    } catch (err) {
      return { ...entry, status: null, statusError: err.message };
    }
  };
  const Kind = z.enum(['systemd', 'pm2', 'docker']);
  const Id = z.object({ id: z.uuid() });

  app.get('/services', { config: { cap: 'services:read' }, schema: { tags: ['services'], querystring: z.object({ kind: Kind.optional() }) } },
    async (req) => ok(await Promise.all(registry.list(req.query.kind).map(statusOf))));

  /** Discover what exists on the host (read-only). Registration is a separate owner action. */
  app.get('/services/discover', { config: { cap: 'services:read' }, schema: { tags: ['services'], querystring: z.object({ kind: Kind }) } }, async (req) => {
    const a = adapterFor(req.query.kind);
    const items = req.query.kind === 'docker' ? await a.listContainers() : await a.discover();
    return ok(items.map((i) => {
      const ref = i.unit ?? i.name;
      const reg = registry.findByRef(req.query.kind, ref);
      return { ...i, ref, registered: Boolean(reg), registryId: reg?.id ?? null };
    }));
  });

  app.post('/services/registry', {
    config: { cap: 'services:register', idempotent: true },
    schema: {
      tags: ['services'],
      body: z.object({
        kind: Kind, ref: z.string().min(1).max(200), displayName: z.string().max(100).optional(),
        owner: z.enum(['pipilot', 'external']).default('external'),
        permissions: z.array(z.enum(['start', 'stop', 'restart', 'enable', 'disable'])).max(5).default([]),
        protected: z.boolean().optional(), notes: z.string().max(500).optional(),
      }),
    },
  }, async (req, reply) => {
    const entry = registry.register(req.body);
    audit.fromRequest(req, 'services.register', { resource: `${entry.kind}:${entry.ref}`, detail: { protected: entry.protected, permissions: entry.permissions } });
    return reply.status(201).send(ok(entry));
  });

  app.patch('/services/registry/:id', {
    config: { cap: 'services:register' },
    schema: {
      tags: ['services'], params: Id,
      body: z.object({ displayName: z.string().max(100).optional(), protected: z.boolean().optional(), permissions: z.array(z.enum(['start', 'stop', 'restart', 'enable', 'disable'])).max(5).optional(), notes: z.string().max(500).optional() }),
    },
  }, async (req) => {
    const entry = registry.update(req.params.id, req.body);
    audit.fromRequest(req, 'services.registry.update', { resource: `${entry.kind}:${entry.ref}`, detail: req.body });
    return ok(entry);
  });

  app.delete('/services/registry/:id', { config: { cap: 'services:register' }, schema: { tags: ['services'], params: Id } }, async (req) => {
    const entry = registry.get(req.params.id);
    registry.remove(req.params.id);
    audit.fromRequest(req, 'services.unregister', { resource: `${entry.kind}:${entry.ref}` });
    return ok({ removed: true });
  });

  app.get('/services/:id', { config: { cap: 'services:read' }, schema: { tags: ['services'], params: Id } },
    async (req) => ok(await statusOf(registry.get(req.params.id))));

  app.post('/services/:id/actions', {
    config: { cap: 'services:control', idempotent: true, rateLimit: { max: 20, timeWindow: 60_000 } },
    schema: { tags: ['services'], params: Id, body: z.object({ action: z.enum(['start', 'stop', 'restart', 'enable', 'disable']) }) },
  }, async (req) => {
    const entry = registry.get(req.params.id);
    const resource = `${entry.kind}:${entry.ref}`;
    try {
      registry.authorize(entry.kind, entry.ref, req.body.action);
    } catch (err) {
      audit.fromRequest(req, `services.${req.body.action}`, { resource, outcome: 'denied', detail: { reason: err.message } });
      throw err;
    }
    try {
      await adapterFor(entry.kind).action(entry.ref, req.body.action);
    } catch (err) {
      audit.fromRequest(req, `services.${req.body.action}`, { resource, outcome: 'failure', detail: { error: err.message } });
      throw err;
    }
    audit.fromRequest(req, `services.${req.body.action}`, { resource });
    const updated = await statusOf(entry);
    hub.publish('services.status', { id: entry.id, kind: entry.kind, ref: entry.ref, action: req.body.action, status: updated.status });
    return ok(updated);
  });

  app.get('/services/:id/logs', {
    config: { cap: 'logs:read' },
    schema: { tags: ['services'], params: Id, querystring: z.object({ lines: z.coerce.number().int().min(1).max(5000).default(200) }) },
  }, async (req) => {
    const entry = registry.get(req.params.id);
    const lines = await adapterFor(entry.kind).logs(entry.ref, { lines: req.query.lines });
    return ok(lines.map((l) => ({ ...l, message: redactText(l.message) })));
  });
}
