import fs from 'node:fs';
import path from 'node:path';
import { z } from 'zod';
import { badRequest, notFound } from '../utils/errors.js';

/**
 * Typed runtime settings stored in app_settings (JSON). Only keys declared here
 * can be read or written; values are validated. Secrets never live here.
 */
export const SETTINGS = {
  'ai.enabled': { schema: z.boolean(), default: true, description: 'Allow AI conversations' },
  'ai.emergencyStop': { schema: z.boolean(), default: false, description: 'Halts all AI activity immediately' },
  'ai.provider': {
    schema: z.object({
      kind: z.literal('openai-compatible'),
      baseUrl: z.url().refine((u) => /^https:\/\//.test(u) || /^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?\//.test(u + '/'), 'Provider URL must be HTTPS (or local)'),
      model: z.string().min(1).max(100),
      temperature: z.number().min(0).max(2).default(0.2),
      maxSteps: z.number().int().min(1).max(16).default(8),
    }),
    default: { kind: 'openai-compatible', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4.1-mini', temperature: 0.2, maxSteps: 8 },
    description: 'LLM provider (API key is stored separately)',
  },
  'ai.models': {
    schema: z.array(z.object({
      id: z.string().regex(/^[a-z0-9][a-z0-9_-]{0,31}$/, 'id: lowercase letters, digits, - and _ (max 32)'),
      label: z.string().trim().min(1).max(60),
      baseUrl: z.url().refine((u) => /^https:\/\//.test(u) || /^http:\/\/(127\.0\.0\.1|localhost)(:\d+)?\//.test(u + '/'), 'Provider URL must be HTTPS (or local)'),
      model: z.string().min(1).max(100),
      /** Optional daily token budget; Auto subtracts what PiPilot has used today. */
      dailyTokens: z.number().int().min(1000).max(1_000_000_000).nullable().default(null),
      enabled: z.boolean().default(true),
    })).max(12).refine((l) => new Set(l.map((m) => m.id)).size === l.length, 'model ids must be unique'),
    default: [],
    description: 'Selectable AI models (each has its own API key stored separately)',
  },
  'ai.defaultModel': { schema: z.string().max(40), default: 'auto', description: "Model used when a message names none: 'auto' or a model id" },
  'terminal.enabled': { schema: z.boolean(), default: false, description: 'Interactive terminal (owner only)' },
  'terminal.idleTimeoutSec': { schema: z.number().int().min(60).max(7200), default: 900, description: 'Terminal idle timeout' },
  'backups.retentionDays': { schema: z.number().int().min(1).max(365), default: 14, description: 'Delete PiPilot backups older than this' },
  'backups.minKeep': { schema: z.number().int().min(1).max(100), default: 3, description: 'Always keep at least this many backups per source' },
  'backups.dailyDatabase': { schema: z.boolean(), default: true, description: 'Daily backup of the PiPilot database' },
  'resources.reserveMemoryMb': { schema: z.number().int().min(256).max(16384), default: 2048, description: 'RAM kept free for the OS and existing services' },
  'resources.reserveDiskMb': { schema: z.number().int().min(512).max(1_000_000), default: 4096, description: 'Disk kept free' },
  'resources.maxDeploymentMemoryPct': { schema: z.number().int().min(5).max(80), default: 50, description: 'Max share of total RAM for all PiPilot deployments' },
  'approvals.ttlSec': { schema: z.number().int().min(60).max(86_400), default: 1800, description: 'Approval request lifetime' },
};

export function createSettings(db) {
  const get = (key) => {
    const def = SETTINGS[key];
    if (!def) throw notFound(`Unknown setting ${key}`);
    const row = db.prepare('SELECT value FROM app_settings WHERE key = ?').get(key);
    if (!row) return def.default;
    const parsed = def.schema.safeParse(JSON.parse(row.value));
    return parsed.success ? parsed.data : def.default;
  };
  const set = (key, value) => {
    const def = SETTINGS[key];
    if (!def) throw notFound(`Unknown setting ${key}`);
    const parsed = def.schema.safeParse(value);
    if (!parsed.success) throw badRequest(`Invalid value for ${key}`, parsed.error.issues.map((i) => i.message));
    db.prepare('INSERT INTO app_settings (key, value, updated_at) VALUES (?, ?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at')
      .run(key, JSON.stringify(parsed.data), Date.now());
    return parsed.data;
  };
  const all = () => Object.fromEntries(Object.entries(SETTINGS).map(([k, d]) => [k, { value: get(k), default: d.default, description: d.description }]));
  return { get, set, all };
}

/**
 * Secrets (LLM API key) live in files under the 0700 secrets directory, mode 0600.
 * They are write-only through the API: only presence is ever reported.
 */
export function createSecretStore(secretsDir, env = process.env) {
  const file = (name) => {
    if (!/^[a-z0-9_-]{1,40}$/.test(name)) throw badRequest('Invalid secret name');
    return path.join(secretsDir, `${name}.secret`);
  };
  return {
    get(name, envVar) {
      if (envVar && env[envVar]) return env[envVar];
      try { return fs.readFileSync(file(name), 'utf8').trim() || null; } catch { return null; }
    },
    has(name, envVar) { return Boolean(this.get(name, envVar)); },
    set(name, value) {
      fs.mkdirSync(secretsDir, { recursive: true, mode: 0o700 });
      const tmp = `${file(name)}.tmp`;
      fs.writeFileSync(tmp, value, { mode: 0o600 });
      fs.renameSync(tmp, file(name));
    },
    delete(name) { fs.rmSync(file(name), { force: true }); },
  };
}
