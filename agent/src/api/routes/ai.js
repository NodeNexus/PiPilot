import { z } from 'zod';
import { ok } from '../plugins.js';
import { forbidden } from '../../utils/errors.js';

/**
 * AI assistant. Messages create durable tasks (202 + task); progress streams on the
 * `ai.stream` WebSocket topic and everything is persisted for reconnects.
 */
export default async function aiRoutes(app, { ai, tools, audit }) {
  const Id = z.object({ id: z.uuid() });
  const use = (extra = {}) => ({ config: { cap: 'ai:use', ...extra }, schema: { tags: ['ai'] } });

  // Conversations belong to the device that created them (owners may read all).
  const own = (req, id) => {
    const c = ai.getConversation(id);
    if (c.device_id !== req.principal.deviceId && req.principal.role !== 'owner') throw forbidden('Conversation belongs to another device');
    return c;
  };

  app.get('/ai/status', use(), async () => ok(ai.status()));

  /** Selectable models with live availability (never any key material). */
  app.get('/ai/models', use(), async () => ok({ defaultModel: ai.status().defaultModel, models: ai.status().models }));

  app.get('/ai/tools', use(), async () => ok(tools.tools.map((t) => ({ name: t.name, kind: t.kind, capability: t.capability, description: t.description }))));

  app.get('/ai/conversations', { ...use(), schema: { tags: ['ai'], querystring: z.object({ limit: z.coerce.number().int().min(1).max(200).default(50) }) } },
    async (req) => ok(ai.listConversations(req.query).filter((c) => req.principal.role === 'owner' || c.device_id === req.principal.deviceId)));

  app.post('/ai/conversations', { ...use(), schema: { tags: ['ai'], body: z.object({ title: z.string().min(1).max(120).optional() }).prefault({}) } },
    async (req, reply) => reply.status(201).send(ok(ai.createConversation(req.principal, req.body?.title))));

  app.get('/ai/conversations/:id', { ...use(), schema: { tags: ['ai'], params: Id } }, async (req) => ok(own(req, req.params.id)));

  app.delete('/ai/conversations/:id', { ...use(), schema: { tags: ['ai'], params: Id } }, async (req) => {
    own(req, req.params.id);
    ai.archive(req.params.id);
    return ok({ archived: true });
  });

  app.get('/ai/conversations/:id/messages', {
    ...use(),
    schema: { tags: ['ai'], params: Id, querystring: z.object({ after: z.coerce.number().int().min(0).default(0), limit: z.coerce.number().int().min(1).max(1000).default(500) }) },
  }, async (req) => {
    const c = own(req, req.params.id);
    const last = c.last_task_id ? ai.getTask(c.last_task_id) : null;
    return ok(ai.messages(req.params.id, req.query), { activeTask: last && ['queued', 'running'].includes(last.status) ? { id: last.id, status: last.status } : null });
  });

  app.post('/ai/conversations/:id/messages', {
    config: { cap: 'ai:use', rateLimit: { max: 20, timeWindow: 60_000 } },
    schema: { tags: ['ai'], params: Id, body: z.object({ content: z.string().trim().min(1).max(8000), model: z.string().max(40).optional() }) },
  }, async (req, reply) => {
    own(req, req.params.id);
    const task = ai.startTurn(req.params.id, req.body.content, req.principal, { idempotencyKey: req.headers['idempotency-key'] ?? null, model: req.body.model ?? null });
    audit.fromRequest(req, 'ai.message', { resource: `conversation:${req.params.id}`, detail: { taskId: task.id, chars: req.body.content.length, model: req.body.model ?? 'default' } });
    return reply.status(202).send(ok(task));
  });

  app.get('/ai/tasks/:id', { ...use(), schema: { tags: ['ai'], params: Id } }, async (req) => {
    const t = ai.getTask(req.params.id);
    own(req, t.conversation_id);
    return ok(t);
  });

  app.post('/ai/tasks/:id/cancel', { ...use(), schema: { tags: ['ai'], params: Id } }, async (req) => {
    const t = ai.getTask(req.params.id);
    own(req, t.conversation_id);
    audit.fromRequest(req, 'ai.task.cancel', { resource: `ai_task:${t.id}` });
    return ok(ai.cancel(req.params.id));
  });

  app.post('/ai/tasks/:id/retry', { ...use(), schema: { tags: ['ai'], params: Id } }, async (req, reply) => {
    const t = ai.getTask(req.params.id);
    own(req, t.conversation_id);
    return reply.status(202).send(ok(ai.retry(req.params.id, req.principal)));
  });

  /** Emergency stop is available to anyone who can use the AI; clearing it needs settings:write. */
  app.post('/ai/emergency-stop', { ...use(), schema: { tags: ['ai'], body: z.object({ active: z.boolean() }) } }, async (req) => {
    if (!req.body.active && !req.principal.capabilities.includes('settings:write')) throw forbidden('Only an owner can clear the AI emergency stop');
    return ok(ai.emergencyStop(req.body.active, req.principal));
  });
}
