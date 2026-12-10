import { z } from 'zod';
import { redactText } from '../security/redact.js';
import { AppError, forbidden } from '../utils/errors.js';
import { AI_CAPABILITIES, hasCapability } from '../auth/capabilities.js';
import { TEMPLATES, getTemplate } from '../deployment/templates.js';
import { checkAdmission } from '../deployment/admission.js';
import { planHash } from '../deployment/stateMachine.js';
import { tcpCheck, httpCheck } from '../deployment/health.js';

const MB = 1048576;
const round = (v, d = 1) => (v == null ? null : Math.round(v * 10 ** d) / 10 ** d);
const Uuid = z.uuid();

/**
 * Typed AI tool registry. Every tool declares:
 *   - input: strict Zod schema (unknown keys rejected) → JSON Schema for the model
 *   - capability: must be in the fixed AI capability set
 *   - kind: 'read' | 'write' (non-destructive) | 'approval' (only creates a pending human approval)
 *   - timeoutMs
 * There is deliberately no shell/exec tool and no tool can decide approvals.
 */
export function createToolRegistry(deps) {
  const { sampler, collector, registry, adapters, deploymentService, store, backups, approvals, alerts, sources, settings, db } = deps;
  const snap = () => sampler.latest ?? sampler.tick();

  const svcStatus = async (entry) => {
    try {
      const a = adapters[entry.kind];
      if (!a) return { error: `${entry.kind} disabled` };
      const s = entry.kind === 'docker' ? await a.inspectContainer(entry.ref) : await a.status(entry.ref);
      return entry.kind === 'docker' ? { state: s.state?.Status, restartCount: s.restartCount } : s;
    } catch (e) { return { error: e.message }; }
  };

  const tools = [
    {
      name: 'get_system_overview', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'Current health summary: CPU, memory, temperature, root disk, network rates, uptime.',
      input: z.object({}).strict(),
      handler: () => {
        const s = snap();
        return { board: s.system?.board, arch: s.system?.arch, os: s.system?.os?.prettyName, uptimeSec: s.system?.uptimeSec, cpuPercent: round(s.summary.cpuPercent), load: s.cpu?.load, memUsedPercent: round(s.summary.memUsedPercent), tempC: s.summary.tempC, rootDiskUsedPercent: round(s.summary.rootDiskUsedPercent), netRxBps: s.summary.netRxBps, netTxBps: s.summary.netTxBps, throttling: s.thermal?.throttling };
      },
    },
    {
      name: 'get_cpu_stats', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'CPU model, per-core usage and frequency, load averages, iowait.', input: z.object({}).strict(),
      handler: () => snap().cpu,
    },
    {
      name: 'get_memory_stats', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'Memory and swap in MiB.', input: z.object({}).strict(),
      handler: () => {
        const m = snap().memory;
        if (!m) return { available: false };
        return { totalMb: Math.round(m.total / MB), availableMb: Math.round(m.available / MB), usedMb: Math.round(m.used / MB), cachedMb: Math.round(m.cached / MB), usedPercent: round(m.usedPercent), swapUsedMb: Math.round(m.swap.used / MB), swapTotalMb: Math.round(m.swap.total / MB) };
      },
    },
    {
      name: 'get_disk_stats', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'Filesystems (MiB) and disk I/O rates.', input: z.object({}).strict(),
      handler: () => {
        const st = snap().storage;
        return { filesystems: st.filesystems.map((f) => ({ mountpoint: f.mountpoint, fstype: f.fstype, totalMb: f.total && Math.round(f.total / MB), availableMb: f.available && Math.round(f.available / MB), usedPercent: round(f.usedPercent) })), io: st.io };
      },
    },
    {
      name: 'get_network_stats', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'Interfaces, addresses, current rates, Tailscale state.', input: z.object({}).strict(),
      handler: () => {
        const n = snap().network;
        return n && { tailscaleUp: n.tailscaleUp, hasDefaultRoute: n.hasDefaultRoute, totals: n.totals, interfaces: n.interfaces.map((i) => ({ name: i.name, operstate: i.operstate, addresses: i.addresses.map((a) => a.address), rxBps: i.rxBps, txBps: i.txBps })) };
      },
    },
    {
      name: 'get_process_list', kind: 'read', capability: 'system:read', timeoutMs: 5000,
      description: 'Top processes by CPU or memory (name, pid, user, RSS MiB, CPU%).',
      input: z.object({ sort: z.enum(['cpu', 'memory']).default('memory'), limit: z.number().int().min(1).max(30).default(15) }).strict(),
      handler: ({ sort, limit }) => collector.processes({ sort, limit }).processes.map((p) => ({ pid: p.pid, name: p.name, user: p.user ?? p.uid, rssMb: round(p.rssBytes / MB), cpuPercent: round(p.cpuPercent) })),
    },
    {
      name: 'list_services', kind: 'read', capability: 'services:read', timeoutMs: 20_000,
      description: 'Services registered with PiPilot (systemd, PM2, Docker) with status and protection flag.',
      input: z.object({}).strict(),
      handler: async () => Promise.all(registry.list().map(async (e) => ({ id: e.id, kind: e.kind, ref: e.ref, owner: e.owner, protected: e.protected, permissions: e.permissions, status: await svcStatus(e) }))),
    },
    {
      name: 'get_service_status', kind: 'read', capability: 'services:read', timeoutMs: 15_000,
      description: 'Status of one registered service.', input: z.object({ serviceId: Uuid }).strict(),
      handler: async ({ serviceId }) => { const e = registry.get(serviceId); return { ...e, status: await svcStatus(e) }; },
    },
    {
      name: 'get_service_logs', kind: 'read', capability: 'logs:read', timeoutMs: 20_000,
      description: 'Recent redacted log lines of a registered service.',
      input: z.object({ serviceId: Uuid, lines: z.number().int().min(1).max(200).default(60) }).strict(),
      handler: async ({ serviceId, lines }) => {
        const e = registry.get(serviceId);
        const out = await adapters[e.kind].logs(e.ref, { lines });
        return out.slice(-lines).map((l) => `${l.level} ${redactText(l.message).slice(0, 400)}`);
      },
    },
    {
      name: 'restart_service', kind: 'approval', capability: 'services:read', timeoutMs: 5000,
      description: 'Request a restart of a registered, unprotected service. Creates an approval the user must confirm on their phone; does not restart anything by itself.',
      input: z.object({ serviceId: Uuid, reason: z.string().min(3).max(300) }).strict(),
      handler: ({ serviceId, reason }, ctx) => {
        const e = registry.get(serviceId);
        if (e.protected) throw forbidden(`${e.kind}:${e.ref} is protected (observe-only); it cannot be restarted through PiPilot`);
        if (!e.permissions.includes('restart')) throw forbidden(`restart is not permitted on ${e.ref}`);
        const a = approvals.request({ subject: 'service.action', targetId: serviceId, taskId: ctx.taskId, requestedBy: 'ai', planHash: planHash({ serviceId, action: 'restart' }), summary: { title: `Restart ${e.ref}`, kind: e.kind, ref: e.ref, action: 'restart', reason } });
        return { approvalRequired: true, approvalId: a.id, message: 'Approval requested; nothing has been restarted yet.' };
      },
    },
    {
      name: 'list_docker_containers', kind: 'read', capability: 'docker:read', timeoutMs: 15_000,
      description: 'All containers with state, image, ports and whether PiPilot may control them.', input: z.object({}).strict(),
      handler: async () => {
        if (!adapters.docker) return { available: false };
        return (await adapters.docker.listContainers()).map((c) => { const reg = registry.findByRef('docker', c.name); return { name: c.name, image: c.image, state: c.state, status: c.status, ports: c.ports, managedByPipilot: c.labels?.['ai.pipilot.managed'] === 'true', protected: reg ? reg.protected : true }; });
      },
    },
    {
      name: 'inspect_container', kind: 'read', capability: 'docker:read', timeoutMs: 15_000,
      description: 'Container configuration (no environment values), resources, restart policy, live stats.',
      input: z.object({ container: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/) }).strict(),
      handler: async ({ container }) => {
        const c = await adapters.docker.inspectContainer(container);
        let stats = null;
        if (c.state?.Running) stats = await adapters.docker.stats(c.id).catch(() => null);
        return { ...c, stats };
      },
    },
    {
      name: 'get_container_logs', kind: 'read', capability: 'logs:read', timeoutMs: 20_000,
      description: 'Recent redacted logs of a registered container.',
      input: z.object({ container: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9_.-]{0,127}$/), lines: z.number().int().min(1).max(200).default(60) }).strict(),
      handler: async ({ container, lines }) => {
        const c = await adapters.docker.inspectContainer(container);
        if (!registry.findByRef('docker', c.name)) throw forbidden(`Container ${c.name} is not registered with PiPilot; its logs are not available to the assistant`);
        return (await adapters.docker.logs(c.id, { lines })).map((l) => `${l.level} ${redactText(l.message).slice(0, 400)}`);
      },
    },
    {
      name: 'inspect_host', kind: 'read', capability: 'system:read', timeoutMs: 30_000,
      description: 'Deployment-relevant host facts: architecture, free RAM/disk, Docker availability, occupied ports, Java runtime, resource reservations.',
      input: z.object({}).strict(),
      handler: async () => {
        const h = await deploymentService.inspectHost({ needJava: true });
        return {
          arch: h.hostArch, memAvailableMb: h.snapshot?.memory && Math.round(h.snapshot.memory.available / MB), memTotalMb: h.snapshot?.memory && Math.round(h.snapshot.memory.total / MB),
          dataDiskFreeMb: h.dataDirFree && Math.round(h.dataDirFree / MB), dockerAvailable: h.dockerAvailable, javaMajor: h.hostJavaMajor,
          listeningPorts: [...new Set(h.listening.map((s) => s.port))], dockerPublishedPorts: h.dockerPorts.map((p) => p.port),
          reservedMemoryMb: settings.get('resources.reserveMemoryMb'), pipilotDeployments: deploymentService.reservations(),
        };
      },
    },
    {
      name: 'list_deployment_templates', kind: 'read', capability: 'deployments:read', timeoutMs: 2000,
      description: 'Reviewed deployment templates with their parameters (JSON Schema).', input: z.object({}).strict(),
      handler: () => TEMPLATES.map((t) => ({ key: t.key, name: t.name, engines: t.engines, description: t.description, params: z.toJSONSchema(t.params, { io: 'input', unrepresentable: 'any' }) })),
    },
    {
      name: 'check_application_version', kind: 'read', capability: 'deployments:read', timeoutMs: 30_000,
      description: 'Verify that a specific version exists upstream (Mojang, Docker Hub, GitHub releases). Lists available versions when it does not.',
      input: z.object({ template: z.string().max(40), version: z.string().min(1).max(64), image: z.string().max(128).optional() }).strict(),
      handler: async ({ template, version, image }) => {
        try {
          if (template === 'minecraft-java') { const r = await sources.minecraftJava(version); return { exists: true, version: r.version, javaMajor: r.javaMajor }; }
          if (template === 'gitea') { const r = await sources.githubRelease('go-gitea/gitea', `v${version}`, `gitea-${version}-linux-arm64`); return { exists: true, url: r.url }; }
          const repo = template === 'generic-docker' ? image : { 'uptime-kuma': 'louislam/uptime-kuma', 'node-red': 'nodered/node-red', 'nginx-static': 'nginx' }[template];
          if (!repo) throw new AppError(400, 'BAD_REQUEST', 'Unknown template (or image required for generic-docker)');
          const r = await sources.dockerHubImage(repo, version);
          return { exists: true, image: `${repo}:${version}`, digest: r.digest, platforms: r.platforms };
        } catch (e) {
          if (e.code === 'VERSION_NOT_FOUND') return { exists: false, message: e.message, available: e.details?.available ?? [] };
          throw e;
        }
      },
    },
    {
      name: 'validate_deployment_plan', kind: 'read', capability: 'deployments:read', timeoutMs: 60_000,
      description: 'Dry run: resolve versions and run admission control for a template without creating anything.',
      input: z.object({ template: z.string().max(40), engine: z.enum(['docker', 'native']), params: z.record(z.string(), z.unknown()) }).strict(),
      handler: async ({ template, engine, params }) => {
        const tpl = getTemplate(template);
        const p = tpl.params.safeParse(params);
        if (!p.success) return { valid: false, errors: p.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`) };
        const host = await deploymentService.inspectHost({ needJava: engine === 'native' });
        const built = await tpl.build(p.data, { engine, sources, hostArch: host.hostArch, hostJavaMajor: host.hostJavaMajor });
        const adm = checkAdmission(built.manifest, { ...host, settings, reservations: deploymentService.reservations() });
        return { valid: adm.ok && !built.checks.some((c) => c.status === 'fail'), checks: [...built.checks, ...adm.checks], estimate: adm.estimate, notes: built.notes };
      },
    },
    {
      name: 'request_deployment_approval', kind: 'approval', capability: 'deployments:read', timeoutMs: 120_000,
      description: 'Create a deployment plan for a template. Runs version checks and admission control, then asks the user to approve the exact plan on their phone. Nothing is installed until they approve.',
      input: z.object({ template: z.string().max(40), engine: z.enum(['docker', 'native']), params: z.record(z.string(), z.unknown()) }).strict(),
      handler: async ({ template, engine, params }, ctx) => {
        const d = deploymentService.requestPlan({ template, engine, params, idempotencyKey: `ai:${ctx.taskId}:${template}:${JSON.stringify(params).length}` }, { type: 'ai' });
        // Wait for the durable planning job (bounded) so the model can report the outcome.
        const end = Date.now() + 100_000;
        let cur = store.get(d.id);
        while (!['AWAITING_APPROVAL', 'FAILED', 'CANCELLED'].includes(cur.state) && Date.now() < end) {
          ctx.signal?.throwIfAborted();
          await new Promise((r) => setTimeout(r, 500));
          cur = store.get(d.id);
        }
        const approval = db.prepare("SELECT id FROM approvals WHERE deployment_id = ? AND status = 'pending' ORDER BY requested_at DESC LIMIT 1").get(d.id);
        return { deploymentId: d.id, state: cur.state, approvalId: approval?.id ?? null, planHash: cur.plan_hash, checks: cur.plan?.checks ?? [], error: cur.state === 'FAILED' ? store.events(d.id).at(-1)?.message : null, approvalRequired: Boolean(approval) };
      },
    },
    {
      name: 'execute_deployment', kind: 'read', capability: 'deployments:read', timeoutMs: 5000,
      description: 'Execution starts only when the user approves the plan on their phone. This tool reports whether that has happened and the current state; it cannot start execution itself.',
      input: z.object({ deploymentId: Uuid }).strict(),
      handler: ({ deploymentId }) => {
        const d = store.get(deploymentId);
        return { state: d.state, message: d.state === 'AWAITING_APPROVAL' ? 'Waiting for the user to approve in the PiPilot app. The assistant cannot start execution.' : `Deployment is ${d.state}.` };
      },
    },
    {
      name: 'verify_deployment', kind: 'read', capability: 'deployments:read', timeoutMs: 20_000,
      description: 'Current state, recent events and a live health probe of a deployment.',
      input: z.object({ deploymentId: Uuid }).strict(),
      handler: async ({ deploymentId }) => {
        const d = store.get(deploymentId);
        const h = d.manifest?.health;
        let probe = null;
        if (d.state === 'COMPLETED' && h?.port) probe = h.type === 'http' ? await httpCheck(h.port, h.path) : await tcpCheck(h.port);
        return { state: d.state, version: d.version, engine: d.engine, result: d.result, probe, events: store.events(deploymentId).slice(-8).map((e) => `${e.to_state}: ${e.message}`) };
      },
    },
    {
      name: 'rollback_deployment', kind: 'approval', capability: 'deployments:read', timeoutMs: 5000,
      description: 'Request rollback/removal of a completed PiPilot deployment (data is kept). Requires user approval.',
      input: z.object({ deploymentId: Uuid }).strict(),
      handler: ({ deploymentId }, ctx) => { const a = deploymentService.requestRollback(deploymentId, { type: 'ai' }); db.prepare('UPDATE approvals SET task_id = ? WHERE id = ?').run(ctx.taskId, a.id); return { approvalRequired: true, approvalId: a.id }; },
    },
    {
      name: 'create_backup', kind: 'write', capability: 'backups:create', timeoutMs: 600_000,
      description: 'Create a new backup (never overwrites existing backups). kind: database | config | manifests | deployment-data (requires deploymentId).',
      input: z.object({ kind: z.enum(['database', 'config', 'manifests', 'deployment-data']), deploymentId: Uuid.optional() }).strict(),
      handler: async ({ kind, deploymentId }, ctx) => { const b = await backups.create({ kind, deploymentId, label: 'requested via assistant', signal: ctx.signal }); return { id: b.id, kind: b.kind, sizeBytes: b.size_bytes, files: b.file_count, status: b.status }; },
    },
    {
      name: 'list_backups', kind: 'read', capability: 'backups:read', timeoutMs: 5000,
      description: 'Recent backups with status.', input: z.object({ limit: z.number().int().min(1).max(50).default(20) }).strict(),
      handler: ({ limit }) => backups.list({ limit }).map((b) => ({ id: b.id, kind: b.kind, status: b.status, createdAt: new Date(b.created_at).toISOString(), sizeBytes: b.size_bytes, verifiedAt: b.verified_at })),
    },
    {
      name: 'verify_backup', kind: 'read', capability: 'backups:read', timeoutMs: 600_000,
      description: 'Re-hash a backup and integrity-check database copies.', input: z.object({ backupId: Uuid }).strict(),
      handler: async ({ backupId }) => { const r = await backups.verify(backupId); return { status: r.status, problems: r.problems }; },
    },
    {
      name: 'request_restore_approval', kind: 'approval', capability: 'backups:read', timeoutMs: 5000,
      description: 'Request restoring a backup. Shows the user exactly what will be replaced; requires approval on their phone.',
      input: z.object({ backupId: Uuid }).strict(),
      handler: ({ backupId }, ctx) => {
        const plan = backups.restorePlan(backupId);
        const a = approvals.request({ subject: 'backup.restore', targetId: backupId, taskId: ctx.taskId, requestedBy: 'ai', planHash: planHash(plan), summary: { title: `Restore ${plan.kind} backup`, ...plan } });
        return { approvalRequired: true, approvalId: a.id, plan };
      },
    },
    {
      name: 'get_alerts', kind: 'read', capability: 'notifications:read', timeoutMs: 3000,
      description: 'Open and recent alerts.', input: z.object({ openOnly: z.boolean().default(true) }).strict(),
      handler: ({ openOnly }) => alerts.list({ open: openOnly, limit: 30 }).map((a) => ({ severity: a.severity, kind: a.kind, message: a.message, since: new Date(a.started_at).toISOString(), resolved: Boolean(a.resolved_at) })),
    },
  ];

  const byName = new Map(tools.map((t) => [t.name, t]));

  // Integrity: every tool's capability must belong to the fixed AI set.
  for (const t of tools) if (!AI_CAPABILITIES.includes(t.capability)) throw new Error(`Tool ${t.name} requires ${t.capability}, which the AI does not have`);

  return {
    tools,
    /** OpenAI "tools" array. */
    definitions: () => tools.map((t) => {
      const schema = z.toJSONSchema(t.input, { io: 'input', unrepresentable: 'any' });
      delete schema.$schema;
      return { type: 'function', function: { name: t.name, description: t.description, parameters: schema } };
    }),
    /** Validate untrusted model output; returns { tool, args } or throws a 400 with readable issues. */
    validate(name, rawArgs) {
      const tool = byName.get(name);
      if (!tool) throw new AppError(400, 'UNKNOWN_TOOL', `Unknown tool ${name}`);
      if (!hasCapability(AI_CAPABILITIES, tool.capability)) throw forbidden(`Tool ${name} not permitted for the assistant`);
      let parsed;
      try { parsed = rawArgs ? JSON.parse(rawArgs) : {}; } catch { throw new AppError(400, 'INVALID_ARGUMENTS', 'Tool arguments are not valid JSON'); }
      const r = tool.input.safeParse(parsed);
      if (!r.success) throw new AppError(400, 'INVALID_ARGUMENTS', r.error.issues.map((i) => `${i.path.join('.') || '(root)'}: ${i.message}`).join('; '));
      return { tool, args: r.data };
    },
    get: (name) => byName.get(name),
  };
}
