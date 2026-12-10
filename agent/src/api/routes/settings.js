import { z } from 'zod';
import { ok } from '../plugins.js';
import { SETTINGS } from '../../settings/settings.js';
import { badRequest } from '../../utils/errors.js';
import { secretName } from '../../ai/modelRouter.js';

/** Runtime settings and the write-only AI provider key. */
export default async function settingsRoutes(app, { settings, secrets, terminal, ai, audit }) {
  app.get('/settings', { config: { cap: 'system:read' }, schema: { tags: ['settings'] } }, async () => ok({
    settings: settings.all(),
    secrets: {
      llmApiKey: { configured: secrets.has('llm-api-key', 'PIPILOT_LLM_API_KEY') },
      llmKeys: Object.fromEntries(settings.get('ai.models').map((m) => [m.id, { configured: secrets.has(secretName(m.id)) }])),
    },
  }));

  app.put('/settings/:key', {
    config: { cap: 'settings:write' },
    schema: { tags: ['settings'], params: z.object({ key: z.string().max(64) }), body: z.object({ value: z.unknown() }) },
  }, async (req) => {
    const { key } = req.params;
    if (!SETTINGS[key]) throw badRequest(`Unknown setting ${key}`);
    if (key === 'ai.emergencyStop') {
      // Routed through the orchestrator so in-flight tasks are cancelled too.
      return ok({ key, value: ai.emergencyStop(Boolean(req.body.value), req.principal).emergencyStop });
    }
    if (key === 'ai.defaultModel' && req.body.value !== 'auto' && !settings.get('ai.models').some((m) => m.id === req.body.value)) throw badRequest('Unknown model id (use "auto" or a saved model)');
    const before = key === 'ai.models' ? settings.get('ai.models') : null;
    const value = settings.set(key, req.body.value);
    if (before) for (const m of before) if (!value.some((v) => v.id === m.id)) secrets.delete(secretName(m.id));
    if (key === 'terminal.enabled' && value === false) terminal.closeAll('terminal disabled in settings');
    audit.fromRequest(req, 'settings.update', { resource: `setting:${key}`, detail: { value } });
    return ok({ key, value });
  });

  /** The key is stored in a 0600 file under the secrets directory; it is never returned. */
  app.put('/settings/secrets/llm-api-key', {
    config: { cap: 'settings:write', rateLimit: { max: 5, timeWindow: 60_000 } },
    schema: { tags: ['settings'], body: z.object({ value: z.string().trim().min(8).max(500).regex(/^[\x21-\x7e]+$/, 'printable ASCII without spaces') }) },
  }, async (req) => {
    secrets.set('llm-api-key', req.body.value);
    audit.fromRequest(req, 'settings.secret.set', { resource: 'secret:llm-api-key' });
    return ok({ configured: true });
  });

  app.delete('/settings/secrets/llm-api-key', { config: { cap: 'settings:write' }, schema: { tags: ['settings'] } }, async (req) => {
    secrets.delete('llm-api-key');
    audit.fromRequest(req, 'settings.secret.delete', { resource: 'secret:llm-api-key' });
    return ok({ configured: secrets.has('llm-api-key', 'PIPILOT_LLM_API_KEY') });
  });

  /** Per-model API keys: write-only, 0600 files named after the model id. The id must exist in ai.models. */
  const ModelParams = z.object({ id: z.string().regex(/^[a-z0-9][a-z0-9_-]{0,31}$/) });
  app.put('/settings/secrets/llm-key/:id', {
    config: { cap: 'settings:write', rateLimit: { max: 10, timeWindow: 60_000 } },
    schema: { tags: ['settings'], params: ModelParams, body: z.object({ value: z.string().trim().min(8).max(500).regex(/^[!-~]+$/, 'printable ASCII without spaces') }) },
  }, async (req) => {
    if (!settings.get('ai.models').some((m) => m.id === req.params.id)) throw badRequest('Save the model first, then set its key');
    secrets.set(secretName(req.params.id), req.body.value);
    audit.fromRequest(req, 'settings.secret.set', { resource: `secret:${secretName(req.params.id)}` });
    return ok({ configured: true });
  });

  app.delete('/settings/secrets/llm-key/:id', { config: { cap: 'settings:write' }, schema: { tags: ['settings'], params: ModelParams } }, async (req) => {
    secrets.delete(secretName(req.params.id));
    audit.fromRequest(req, 'settings.secret.delete', { resource: `secret:${secretName(req.params.id)}` });
    return ok({ configured: secrets.has(secretName(req.params.id)) });
  });

  app.get('/terminal/sessions', { config: { cap: 'terminal:use' }, schema: { tags: ['terminal'] } }, async () => ok({ enabled: settings.get('terminal.enabled'), sessions: terminal.list() }));
}
