import crypto from 'node:crypto';
import fs from 'node:fs';
import Fastify from 'fastify';
import websocket from '@fastify/websocket';
import rateLimit from '@fastify/rate-limit';
import swagger from '@fastify/swagger';

import { openDatabase, checkIntegrity } from './database/db.js';
import { loadSigningKey } from './auth/tokens.js';
import { createAuthService } from './auth/authService.js';
import { createAuditLog } from './security/audit.js';
import { createPathGuard } from './security/pathGuard.js';
import { SystemCollector } from './collectors/system.js';
import { MetricsSampler } from './collectors/sampler.js';
import { AlertEngine } from './collectors/alerts.js';
import { createSystemdAdapter } from './adapters/systemd.js';
import { createPm2Adapter } from './adapters/pm2.js';
import { createDockerAdapter } from './adapters/docker.js';
import { createServiceRegistry } from './adapters/registry.js';
import { createFileService } from './api/files.service.js';
import { JobQueue } from './utils/jobQueue.js';
import { createDeploymentStore } from './deployment/stateMachine.js';
import { WsHub } from './websocket/hub.js';
import { registerLogFollow } from './websocket/logFollow.js';
import { installZod, installErrorHandler, installAuth, installIdempotency, zodToOpenApi } from './api/plugins.js';

import authRoutes from './api/routes/auth.js';
import systemRoutes from './api/routes/system.js';
import serviceRoutes from './api/routes/services.js';
import dockerRoutes from './api/routes/docker.js';
import fileRoutes from './api/routes/files.js';
import opsRoutes from './api/routes/ops.js';
import aiRoutes from './api/routes/ai.js';
import deploymentRoutes from './api/routes/deployments.js';
import projectRoutes from './api/routes/projects.js';
import { createLanListener } from './lan/lanListener.js';
import { createGithub } from './projects/github.js';
import { createTunnelService } from './projects/tunnelService.js';
import { createProjectService } from './projects/projectService.js';
import approvalRoutes from './api/routes/approvals.js';
import backupRoutes from './api/routes/backups.js';
import settingsRoutes from './api/routes/settings.js';
import networkRoutes from './api/routes/network.js';
import updateRoutes from './api/routes/updates.js';
import { createUpdateService } from './updates/updateService.js';

import { safeExec, safeSpawn } from './adapters/exec.js';
import { createSettings, createSecretStore } from './settings/settings.js';
import { createApprovals } from './security/approvals.js';
import { createBackupService } from './backup/backupService.js';
import { createSources } from './deployment/sources.js';
import { createDockerEngine } from './deployment/dockerEngine.js';
import { createNativeEngine } from './deployment/nativeEngine.js';
import { createDeploymentService } from './deployment/deploymentService.js';
import { createOpenAICompatibleProvider } from './ai/provider.js';
import { createModelRouter } from './ai/modelRouter.js';
import { createContextManager } from './ai/contextManager.js';
import { createToolRegistry } from './ai/toolRegistry.js';
import { createOrchestrator } from './ai/orchestrator.js';
import { createTerminalService } from './terminal/terminalService.js';
import { createMaintenance } from './scheduler/maintenance.js';

const VERSION = JSON.parse(fs.readFileSync(new URL('../package.json', import.meta.url), 'utf8')).version;
const REQ_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;

/**
 * Build the agent. Everything host-specific can be replaced through `overrides`
 * (used by tests to run against fixtures and mocks instead of the real host).
 */
export async function buildApp(config, overrides = {}) {
  const logger = overrides.logger;
  const app = Fastify({
    loggerInstance: logger,
    trustProxy: config.trustProxy ? ['127.0.0.1', '::1'] : false,
    bodyLimit: 5 * 1024 * 1024,
    genReqId: (req) => {
      const h = req.headers['x-request-id'];
      return typeof h === 'string' && REQ_ID_RE.test(h) ? h : crypto.randomUUID();
    },
    requestIdHeader: false,
  });

  // ---- Core services ----
  const db = overrides.db ?? openDatabase(config.dbPath, { logger });
  const audit = createAuditLog(db, logger);
  const signingKey = overrides.signingKey ?? loadSigningKey(config.secretsDir);
  const auth = createAuthService({ db, config, signingKey, audit, clock: overrides.clock });
  const collector = overrides.collector ?? new SystemCollector({ procRoot: config.procRoot, sysRoot: config.sysRoot, etcRoot: config.etcRoot });
  const sampler = new MetricsSampler({ collector, db, config, logger });
  const alerts = new AlertEngine({ db });
  const hub = new WsHub({ logger, heartbeatMs: overrides.heartbeatMs });
  const registry = createServiceRegistry(db, { nodeId: config.nodeId });
  const adapters = {
    systemd: overrides.systemd ?? createSystemdAdapter(),
    pm2: config.pm2.enabled ? overrides.pm2 ?? createPm2Adapter({ bin: config.pm2.bin, home: config.pm2.home }) : null,
    docker: config.docker.enabled ? overrides.docker ?? createDockerAdapter({ socketPath: config.docker.socketPath }) : null,
  };
  const files = createFileService({ guard: createPathGuard(config.files.roots), maxReadBytes: config.files.maxReadBytes, maxUploadBytes: config.files.maxUploadBytes });
  const jobs = new JobQueue({ db, logger, concurrency: 4 });
  const clock = overrides.clock;
  const deployments = createDeploymentStore(db, { clock, onEvent: (e) => hub.publish('deployments.progress', e) });
  const exec = overrides.exec ?? safeExec;
  const fetchImpl = overrides.fetch ?? globalThis.fetch;

  // ---- Product services (settings, approvals, backups, deployments, AI, terminal) ----
  const settings = createSettings(db);
  const secrets = overrides.secrets ?? createSecretStore(config.secretsDir);
  const approvals = createApprovals({
    db, settings, audit, clock, requireSignature: config.auth.requireApprovalSignature,
    onChange: (a) => hub.publish('approvals', { id: a.id, subject: a.subject, status: a.status, deploymentId: a.deployment_id, targetId: a.target_id, summary: a.summary, expiresAt: a.expires_at }),
  });
  // engines is defined below; the closure is only called at backup time.
  const backups = createBackupService({ db, config, settings, deployments, alerts, logger, clock, configFile: overrides.configFile, nativeSnapshot: (m) => engines.native.snapshotState(m) });
  const sources = overrides.sources ?? createSources({ fetchImpl });
  const engines = overrides.engines ?? {
    docker: adapters.docker ? createDockerEngine({ docker: adapters.docker, dataDir: config.dataDir, waitHealthyFn: overrides.waitHealthy }) : null,
    native: createNativeEngine({ dataDir: config.dataDir, exec, systemd: adapters.systemd, fetchImpl, waitHealthyFn: overrides.waitHealthy }),
  };
  const deploymentService = createDeploymentService({
    db, config, store: deployments, approvals, jobs, sources, sampler, settings, docker: adapters.docker, engines, registry, alerts, logger, exec,
    statfs: overrides.statfs, clock,
  });
  const lan = createLanListener({ app, config, logger, interfaces: overrides.interfaces });
  const github = overrides.github ?? createGithub({ secrets, fetchImpl });
  const tunnels = createTunnelService({ db, spawn: overrides.spawn ?? safeSpawn, clock, hub, logger });
  const projects = createProjectService({
    db, config, approvals, jobs, github, exec, spawn: overrides.spawn ?? safeSpawn, tunnels, hub, alerts, audit, logger, clock, waitHealthy: overrides.waitHealthy,
  });
  const provider = overrides.provider ?? createOpenAICompatibleProvider({
    getConfig: () => settings.get('ai.provider'),
    getApiKey: () => secrets.get('llm-api-key', 'PIPILOT_LLM_API_KEY'),
    fetchImpl,
  });
  const tools = createToolRegistry({ sampler, collector, registry, adapters, deploymentService, store: deployments, backups, approvals, alerts, sources, settings, db });
  const context = createContextManager({ sampler, registry, db });
  const modelRouter = createModelRouter({ settings, secrets, provider, db, clock });
  const ai = createOrchestrator({ db, provider, router: modelRouter, tools, context, settings, hub, jobs, audit, logger, clock });
  const terminal = createTerminalService({ hub, settings, audit, spawn: overrides.spawn, python: config.terminal.python, shell: config.terminal.shell, cwd: config.dataDir, clock });
  const maintenance = createMaintenance({ db, jobs, backups, approvals, settings, registry, adapters, alerts, sampler, logger, clock, intervalMs: config.maintenanceIntervalMs });

  jobs.register('maintenance.db_integrity', async () => checkIntegrity(db), { idempotent: true, timeoutMs: 120_000 });
  jobs.register('backup.create', async ({ kind, deploymentId, label }, { signal }) => {
    const b = await backups.create({ kind, deploymentId, label, signal });
    return { backupId: b.id, sizeBytes: b.size_bytes, files: b.file_count };
  }, { timeoutMs: 60 * 60_000 });
  jobs.register('backup.verify', async ({ backupId }) => {
    const r = await backups.verify(backupId);
    return { backupId, status: r.status, problems: r.problems };
  }, { idempotent: true, timeoutMs: 60 * 60_000 });
  jobs.register('backup.restore', async ({ backupId }, { signal }) => backups.restore(backupId, {
    signal, stopDeployment: deploymentService.stopDeployment, startDeployment: deploymentService.startDeployment,
  }), { timeoutMs: 60 * 60_000 });
  jobs.on('update', (j) => hub.publish('tasks.progress', { id: j.id, kind: j.kind, status: j.status, error: j.error, result: j.result }));
  sampler.on('sample', (s) => {
    hub.publish('system.metrics', s);
    alerts.evaluate(s);
  });
  alerts.on('alert', (a) => hub.publish('system.alerts', a));
  registerLogFollow(hub, { ...adapters, registry });

  // ---- HTTP plumbing ----
  installZod(app);
  installErrorHandler(app);
  app.addHook('onSend', async (req, reply, payload) => {
    reply.header('x-request-id', req.id);
    reply.header('cache-control', 'no-store');
    reply.header('x-content-type-options', 'nosniff');
    return payload;
  });
  app.addContentTypeParser('application/octet-stream', (req, payload, done) => done(null, payload));

  await app.register(swagger, {
    openapi: {
      info: { title: 'PiPilot Agent API', version: VERSION },
      components: { securitySchemes: { bearer: { type: 'http', scheme: 'bearer', bearerFormat: 'JWT' } } },
      security: [{ bearer: [] }],
    },
    transform: zodToOpenApi,
  });
  await app.register(rateLimit, {
    global: true,
    max: config.rateLimit.max,
    timeWindow: config.rateLimit.windowMs,
    keyGenerator: (req) => {
      const h = req.headers.authorization;
      return typeof h === 'string' ? `tok:${crypto.createHash('sha256').update(h).digest('hex').slice(0, 24)}` : `ip:${req.ip}`;
    },
  });
  await app.register(websocket, { options: { maxPayload: 64 * 1024 } });

  const updates = createUpdateService({ config });
  const ctx = {
    config, db, auth, audit, collector, sampler, alerts, hub, registry, adapters, docker: adapters.docker, files, jobs, deployments, exec,
    lan, settings, secrets, approvals, github, projects, tunnels, backups, updates, sources, engines, deploymentService, provider, tools, ai, terminal, maintenance,
    version: VERSION, startedAt: Date.now(),
  };

  await app.register(async (api) => {
    installAuth(api, { auth, audit });
    installIdempotency(api, { db });
    await api.register(systemRoutes, ctx);
    await api.register(authRoutes, ctx);
    await api.register(serviceRoutes, ctx);
    await api.register(dockerRoutes, ctx);
    await api.register(fileRoutes, ctx);
    await api.register(opsRoutes, ctx);
    await api.register(aiRoutes, ctx);
    await api.register(deploymentRoutes, ctx);
    await api.register(projectRoutes, ctx);
    await api.register(approvalRoutes, ctx);
    await api.register(backupRoutes, ctx);
    await api.register(settingsRoutes, ctx);
    await api.register(networkRoutes, ctx);
    await api.register(updateRoutes, ctx);

    api.get('/openapi.json', { config: { cap: 'system:read' }, schema: { hide: true } }, async () => app.swagger());

    api.get('/ws', { websocket: true, schema: { hide: true } }, (socket, req) => {
      const client = hub.attach(socket, req.principal);
      // Revocation check on every client message.
      const token = req.headers.authorization.slice(7);
      client.revalidate = () => Boolean(auth.authenticate(token));
    });
  }, { prefix: '/api/v1' });

  // ---- Background lifecycle ----
  let stopDockerEvents = null;
  app.decorate('pipilot', {
    ...ctx,
    startBackground() {
      jobs.recover(); // running → interrupted
      deploymentService.recover();
      projects.recover();
      db.prepare(`UPDATE ai_tasks SET status = 'failed', error = 'Agent restarted while this task was running; retry it', updated_at = ?
        WHERE status IN ('queued','running') AND job_id IN (SELECT id FROM jobs WHERE status NOT IN ('queued','running'))`).run(Date.now());
      sampler.start();
      jobs.start();
      maintenance.start();
      if (adapters.docker) {
        stopDockerEvents = adapters.docker.watchEvents((e) => {
          hub.publish('docker.events', e);
          if (e.action === 'die' && e.exitCode && e.exitCode !== '0') {
            const reg = registry.findByRef('docker', e.name);
            if (reg) alerts.raise({ kind: 'container_failure', severity: 'critical', message: `Container ${e.name} exited with code ${e.exitCode}` });
          }
        }, (err) => logger?.debug({ err: err.message }, 'docker events unavailable'));
      }
    },
  });
  app.addHook('onClose', async () => {
    sampler.stop();
    maintenance.stop();
    terminal.closeAll();
    stopDockerEvents?.();
    await projects.stopAll();
    await lan.stop();
    await jobs.stop();
    hub.close();
    if (!overrides.db) db.close();
  });
  return app;
}
