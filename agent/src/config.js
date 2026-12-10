import fs from 'node:fs';
import path from 'node:path';
import { z } from 'zod';

const FileRoot = z.object({
  name: z.string().regex(/^[a-z0-9][a-z0-9_-]{0,31}$/),
  path: z.string().min(1),
  mode: z.enum(['ro', 'rw']).default('ro'),
});

export const ConfigSchema = z.object({
  env: z.enum(['production', 'development', 'test']).default('production'),
  nodeId: z.string().regex(/^[a-z0-9_-]{1,32}$/).default('local'),
  host: z.string().default('127.0.0.1'),
  port: z.number().int().min(1).max(65535).default(7310),
  dataDir: z.string().default('/var/lib/pipilot'),
  logLevel: z.enum(['fatal', 'error', 'warn', 'info', 'debug', 'trace']).default('info'),
  logFile: z.string().nullable().default(null),
  procRoot: z.string().default('/proc'),
  sysRoot: z.string().default('/sys'),
  etcRoot: z.string().default('/etc'),
  trustProxy: z.boolean().default(true), // tailscale serve proxies from 127.0.0.1
  /** Optional HTTPS listener for the same Wi-Fi/LAN (self-signed certificate pinned by the app). */
  lan: z.object({
    enabled: z.boolean().default(false),
    host: z.string().default('0.0.0.0'),
    port: z.number().int().min(0).max(65535).default(7843),
    certFile: z.string().nullable().default(null), // default: <dataDir>/lan/cert.pem
    keyFile: z.string().nullable().default(null),
  }).prefault({}),
  telemetry: z.object({
    intervalMs: z.number().int().min(500).max(60_000).default(2000),
    historyIntervalMs: z.number().int().min(10_000).default(60_000),
    retentionDays: z.number().int().min(1).max(365).default(7),
  }).prefault({}),
  auth: z.object({
    accessTokenTtlSec: z.number().int().min(60).max(3600).default(900),
    refreshTokenTtlDays: z.number().int().min(1).max(180).default(180),
    /** A just-rotated refresh token replayed within this window (lost response, app killed mid-refresh) is recovered, not treated as theft. 0 disables. */
    refreshReuseGraceSec: z.number().int().min(0).max(3600).default(600),
    pairingCodeTtlSec: z.number().int().min(60).max(3600).default(600),
    requireApprovalSignature: z.boolean().default(true), // biometric-bound device signature on approvals
  }).prefault({}),
  rateLimit: z.object({
    max: z.number().int().min(1).default(300),
    windowMs: z.number().int().min(1000).default(60_000),
    pairMax: z.number().int().min(1).default(5), // pairing attempts per minute per client
  }).prefault({}),
  docker: z.object({
    enabled: z.boolean().default(true),
    socketPath: z.string().default('/var/run/docker.sock'),
  }).prefault({}),
  pm2: z.object({
    enabled: z.boolean().default(true),
    bin: z.string().default('pm2'),
    home: z.string().nullable().default(null),
  }).prefault({}),
  terminal: z.object({
    python: z.string().default('python3'),
    shell: z.array(z.string()).min(1).default(['/bin/bash', '-l']),
  }).prefault({}),
  maintenanceIntervalMs: z.number().int().min(10_000).default(300_000),
  files: z.object({
    roots: z.array(FileRoot).default([]),
    maxReadBytes: z.number().int().default(2 * 1024 * 1024),
    maxUploadBytes: z.number().int().default(256 * 1024 * 1024),
  }).prefault({}),
});

/** Environment overrides (handy for systemd drop-ins and tests). */
function envOverrides(env) {
  const o = {};
  if (env.PIPILOT_ENV) o.env = env.PIPILOT_ENV;
  if (env.PIPILOT_HOST) o.host = env.PIPILOT_HOST;
  if (env.PIPILOT_LAN) o.lan = { enabled: env.PIPILOT_LAN === '1' };
  if (env.PIPILOT_PORT) o.port = Number(env.PIPILOT_PORT);
  if (env.PIPILOT_DATA_DIR) o.dataDir = env.PIPILOT_DATA_DIR;
  if (env.PIPILOT_LOG_LEVEL) o.logLevel = env.PIPILOT_LOG_LEVEL;
  if (env.PIPILOT_PROC_ROOT) o.procRoot = env.PIPILOT_PROC_ROOT;
  if (env.PIPILOT_SYS_ROOT) o.sysRoot = env.PIPILOT_SYS_ROOT;
  return o;
}

function deepMerge(a, b) {
  const out = { ...a };
  for (const [k, v] of Object.entries(b ?? {})) {
    out[k] = v && typeof v === 'object' && !Array.isArray(v) && a?.[k] && typeof a[k] === 'object'
      ? deepMerge(a[k], v)
      : v;
  }
  return out;
}

/**
 * Load configuration: defaults ← config file ← environment ← explicit overrides.
 * Throws a readable error when the configuration is invalid.
 */
export function loadConfig({ file = process.env.PIPILOT_CONFIG ?? '/etc/pipilot/config.json', env = process.env, overrides = {} } = {}) {
  let fromFile = {};
  if (file && fs.existsSync(file)) {
    try {
      fromFile = JSON.parse(fs.readFileSync(file, 'utf8'));
    } catch (err) {
      throw new Error(`Invalid JSON in ${file}: ${err.message}`);
    }
  }
  const merged = deepMerge(deepMerge(fromFile, envOverrides(env)), overrides);
  const parsed = ConfigSchema.safeParse(merged);
  if (!parsed.success) {
    const issues = parsed.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`).join('; ');
    throw new Error(`Invalid PiPilot configuration: ${issues}`);
  }
  const cfg = parsed.data;
  if (cfg.env === 'production' && cfg.host !== '127.0.0.1' && cfg.host !== '::1') {
    throw new Error('Refusing to bind the management API to a non-loopback address in production. Use Tailscale Serve.');
  }
  cfg.dbPath = path.join(cfg.dataDir, 'pipilot.db');
  cfg.secretsDir = path.join(cfg.dataDir, 'secrets');
  cfg.backupDir = path.join(cfg.dataDir, 'backups');
  return Object.freeze(cfg);
}
