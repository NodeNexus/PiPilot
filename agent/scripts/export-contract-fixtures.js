#!/usr/bin/env node
/**
 * Records real API responses from the agent (running against the fake Raspberry Pi
 * host used by the test-suite) into android/data/src/test/resources/contract/.
 * The Android client's serialization tests parse these, so a contract drift between
 * agent and app fails a test instead of failing on the phone.
 *
 *   node scripts/export-contract-fixtures.js
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { buildTestApp, waitFor, approvalKey } from '../tests/helpers.js';

const OUT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../android/data/src/test/resources/contract');
fs.mkdirSync(OUT, { recursive: true });

const t = await buildTestApp();
const { app, ctx } = t;
const owner = await t.pair('owner');
const h = owner.headers;
const save = (name, body) => fs.writeFileSync(path.join(OUT, `${name}.json`), `${JSON.stringify(typeof body === 'string' ? JSON.parse(body) : body, null, 2)}\n`);
const get = async (url) => {
  const r = await app.inject({ method: 'GET', url: `/api/v1${url}`, headers: h });
  if (r.statusCode >= 400) throw new Error(`${url} → ${r.statusCode} ${r.body}`);
  return r.body;
};

// Pairing response (fresh device)
const { code } = ctx.auth.createPairingCode({ role: 'operator' });
save('auth_pair', (await app.inject({ method: 'POST', url: '/api/v1/auth/pair', payload: { code, deviceName: 'Pixel 9' } })).body);
save('auth_me', await get('/auth/me'));
save('auth_sessions', await get('/auth/sessions'));
save('auth_devices', await get('/auth/devices'));

ctx.sampler.tick();
await new Promise((r) => setTimeout(r, 50));
ctx.sampler.tick();
save('system_overview', await get('/system/overview'));
save('system_snapshot', await get('/system/snapshot'));
save('system_processes', await get('/system/processes?limit=5&sort=memory'));
save('system_history', await get('/system/metrics/history'));
save('health', (await app.inject({ method: 'GET', url: '/api/v1/health' })).body);

await app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: h, payload: { kind: 'systemd', ref: 'nginx.service', owner: 'external' } });
await app.inject({ method: 'POST', url: '/api/v1/services/registry', headers: h, payload: { kind: 'systemd', ref: 'pipilot-mc.service', owner: 'pipilot', permissions: ['start', 'stop', 'restart'], protected: false } });
save('services', await get('/services'));
save('services_discover', await get('/services/discover?kind=systemd'));
save('logs', await get('/logs?source=journal&ref=nginx.service&lines=5'));

ctx.alerts.raise({ kind: 'service_failure', severity: 'critical', message: 'systemd:nginx.service has failed (failed)' });
save('alerts', await get('/notifications/alerts'));
save('alert_rules', await get('/notifications/rules'));

save('deploy_templates', await get('/deployments/templates'));
const d = ctx.deployments.create({ name: 'minecraft', appKey: 'minecraft-java', version: '1.21.4', engine: 'docker' });
ctx.deployments.transition(d.id, 'INSPECTING', { message: 'Inspecting host resources, ports and runtimes' });
ctx.deployments.transition(d.id, 'PLANNING', { message: 'Resolving Minecraft 1.21.4' });
ctx.deployments.transition(d.id, 'VALIDATING', { message: 'Running admission control' });
const manifest = { apiVersion: 'pipilot/v1', name: 'minecraft', template: 'minecraft-java', engine: 'docker', version: '1.21.4', docker: { image: 'itzg/minecraft-server', tag: 'java21', digest: `sha256:${'ab'.repeat(32)}`, env: {}, ports: [{ host: 25565, container: 25565, protocol: 'tcp', hostIp: '0.0.0.0' }], volumes: [{ name: 'data', containerPath: '/data' }], restartPolicy: 'unless-stopped' }, resources: { memoryMb: 2560, cpus: 2, diskMb: 3072 }, health: { type: 'tcp', port: 25565, timeoutSec: 300, startPeriodSec: 30 }, backup: { schedule: 'daily' }, exposure: 'lan' };
const hash = ctx.deployments.setManifest(d.id, manifest);
ctx.deployments.update(d.id, { plan: { manifest, planHash: hash, checks: [{ name: 'version', status: 'pass', detail: 'Minecraft 1.21.4 (release) exists; requires Java 21' }, { name: 'memory', status: 'pass', detail: '2560 MiB limit; 5859 MiB available, 2048 MiB reserved' }, { name: 'cpu-load', status: 'warn', detail: 'load 3.40 on 4 cores' }], estimate: { memoryMb: 2560, cpus: 2, diskMb: 3072 }, notes: [], deploymentMethod: 'Docker container', source: `docker.io/itzg/minecraft-server:java21@sha256:${'ab'.repeat(32)}`, filesystemChanges: ['/var/lib/pipilot/deployments/minecraft/data (persistent, mounted at /data)'], networkExposure: 'Reachable from your LAN and tailnet on ports 25565', backupPlan: 'Daily backup of persistent data', rollbackPlan: 'On failure the new container is removed automatically.', conflicts: [], warnings: ['load 3.40 on 4 cores'] } });
const appr = ctx.approvals.request({ subject: 'deployment.execute', planHash: hash, deploymentId: d.id, requestedBy: 'ai', summary: { title: 'Deploy Minecraft Java Edition server 1.21.4', name: 'minecraft', engine: 'docker', version: '1.21.4', memoryMb: 2560, ports: 'Reachable from your LAN and tailnet on ports 25565' } });
ctx.deployments.transition(d.id, 'AWAITING_APPROVAL', { message: 'Plan ready for human approval', data: { approvalId: appr.id, planHash: hash } });
save('deployments', await get('/deployments'));
save('deployment', await get(`/deployments/${d.id}`));
save('deployment_events', await get(`/deployments/${d.id}/events`));
save('approvals', await get('/approvals?status=pending'));
save('approval', await get(`/approvals/${appr.id}`));

const key = approvalKey();
await app.inject({ method: 'PUT', url: '/api/v1/auth/device-key', headers: h, payload: { publicKey: key.publicKey } });
save('device_key', await get('/auth/device-key'));
const rej = await app.inject({ method: 'POST', url: `/api/v1/approvals/${appr.id}/decision`, headers: h, payload: { decision: 'reject', planHash: hash, signature: key.sign(appr.id, hash, 'reject') } });
save('approval_decision', rej.body);

const bj = await app.inject({ method: 'POST', url: '/api/v1/backups', headers: h, payload: { kind: 'database', label: 'manual' } });
save('job_accepted', bj.body);
const job = await waitFor(() => { const j = ctx.jobs.get(bj.json().data.id); return j.status === 'succeeded' && j; });
save('task', await get(`/tasks/${job.id}`));
save('backups', await get('/backups'));
save('backup_restore_plan', await get(`/backups/${job.result.backupId}/restore-plan`));

const conv = (await app.inject({ method: 'POST', url: '/api/v1/ai/conversations', headers: h, payload: { title: 'Server health' } })).json().data;
ctx.ai.addMessage(conv.id, { role: 'user', content: 'How is the Pi doing?' });
ctx.ai.addMessage(conv.id, { role: 'assistant', kind: 'tool_call', content: '', metadata: { toolCalls: [{ id: 'call_1', name: 'get_system_overview', arguments: '{}' }] } });
ctx.ai.addMessage(conv.id, { role: 'tool', kind: 'tool_result', content: '{"cpuPercent":12.5}', toolCallId: 'call_1', metadata: { name: 'get_system_overview', status: 'succeeded' } });
ctx.ai.addMessage(conv.id, { role: 'assistant', kind: 'approval', metadata: { approvalId: appr.id, subject: 'deployment.execute', deploymentId: d.id, summary: appr.summary } });
ctx.ai.addMessage(conv.id, { role: 'assistant', content: '### Observed\n- CPU **12.5 %**\n- Memory 31 % used' });
save('ai_status', await get('/ai/status'));
save('ai_conversations', await get('/ai/conversations'));
save('ai_messages', await get(`/ai/conversations/${conv.id}/messages`));
save('ai_tools', await get('/ai/tools'));

save('settings', await get('/settings'));
save('audit', await get('/audit?limit=5'));
save('docker_unavailable', (await app.inject({ method: 'GET', url: '/api/v1/docker/containers', headers: h })).body);
save('error_forbidden', (await app.inject({ method: 'GET', url: '/api/v1/system/overview' })).body);

await t.close();
console.log(`wrote ${fs.readdirSync(OUT).length} fixtures to ${OUT}`);
