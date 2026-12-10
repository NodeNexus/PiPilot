import fs from 'node:fs';
import path from 'node:path';
import { waitHealthy } from './health.js';
import { AppError } from '../utils/errors.js';

/**
 * Docker deployment backend. Creates exactly one container named pipilot-<name>,
 * labelled as PiPilot-managed, with bind-mounted data under
 * <dataDir>/deployments/<name>/<volume> (so backups can read it), memory/CPU limits,
 * restart policy, bounded logs and no-new-privileges. An existing PiPilot container
 * of the same app (upgrade) is renamed aside and only removed after success.
 */
export function createDockerEngine({ docker, dataDir, waitHealthyFn = waitHealthy }) {
  const containerName = (m) => `pipilot-${m.name}`;
  const dataBase = (m) => path.join(dataDir, 'deployments', m.name);

  function containerBody(m, deploymentId) {
    const d = m.docker;
    const exposed = {};
    const bindings = {};
    for (const p of d.ports) {
      const k = `${p.container}/${p.protocol}`;
      exposed[k] = {};
      bindings[k] = [{ HostIp: p.hostIp, HostPort: String(p.host) }];
    }
    return {
      Image: `${d.image.includes('/') ? d.image : `library/${d.image}`}@${d.digest}`,
      Env: Object.entries(d.env ?? {}).map(([k, v]) => `${k}=${v}`),
      ExposedPorts: exposed,
      Labels: { 'ai.pipilot.managed': 'true', 'ai.pipilot.deployment': deploymentId, 'ai.pipilot.app': m.name, 'ai.pipilot.template': m.template, 'ai.pipilot.version': String(m.version) },
      HostConfig: {
        Binds: d.volumes.map((v) => `${path.posix.join(dataBase(m).split(path.sep).join('/'), v.name)}:${v.containerPath}`),
        PortBindings: bindings,
        RestartPolicy: { Name: d.restartPolicy ?? 'unless-stopped' },
        Memory: m.resources.memoryMb * 1048576,
        MemorySwap: m.resources.memoryMb * 1048576, // no extra swap beyond the limit
        NanoCpus: Math.round(m.resources.cpus * 1e9),
        PidsLimit: 1024,
        LogConfig: { Type: 'json-file', Config: { 'max-size': '10m', 'max-file': '3' } },
        SecurityOpt: ['no-new-privileges:true'],
        Init: true,
      },
    };
  }

  async function exists(name) {
    try { return await docker.containerState(name); } catch (e) { if (e.statusCode === 404) return null; throw e; }
  }

  return {
    containerBody,
    /** Returns a result object that `rollback` understands; `step` records progress events. */
    async deploy(m, { deploymentId, step, signal }) {
      if (!docker) throw new AppError(503, 'UNAVAILABLE', 'Docker is not enabled on this agent');
      const name = containerName(m);
      const result = { engine: 'docker', containerName: name, containerId: null, previousContainer: null, dataDir: dataBase(m) };

      step('pull', `Pulling ${m.docker.image}@${m.docker.digest}`);
      await docker.pullImage(m.docker.image.includes('/') ? m.docker.image : `library/${m.docker.image}`, m.docker.digest);
      signal?.throwIfAborted();

      for (const v of m.docker.volumes) {
        const dir = path.join(dataBase(m), v.name);
        const created = !fs.existsSync(dir);
        fs.mkdirSync(dir, { recursive: true });
        // Container users vary (uid 1000, root, …); the parent dir (0750, pipilot) keeps host users out.
        if (created) fs.chmodSync(dir, 0o777);
        step('storage', `${created ? 'Created' : 'Reusing'} persistent directory ${dir} → ${v.containerPath}`);
      }

      const current = await exists(name);
      if (current) {
        if (current.labels['ai.pipilot.managed'] !== 'true') throw new AppError(409, 'CONFLICT', `A container named ${name} exists and is not managed by PiPilot`);
        const aside = `${name}-prev-${Date.now().toString(36)}`;
        await docker.action(current.id, 'stop').catch(() => null);
        await docker.renameManagedContainer(current.id, aside);
        result.previousContainer = { id: current.id, name: aside };
        step('upgrade', `Previous container stopped and kept as ${aside} for rollback`);
      }

      const created = await docker.createContainer(name, containerBody(m, deploymentId));
      result.containerId = created.id;
      step('create', `Container ${name} created (${created.id.slice(0, 12)})`);
      await docker.action(created.id, 'start');
      step('start', `Container ${name} started`);
      return result;
    },

    async verify(m, result, { signal, step }) {
      return waitHealthyFn(m.health, {
        signal,
        onProgress: (r) => step?.('health', r.detail),
        alive: async () => {
          const s = await docker.containerState(result.containerId);
          if (!s.running) return { ok: false, detail: `${s.status} (exit ${s.exitCode})` };
          if (s.health === 'unhealthy') return { ok: false, detail: 'container healthcheck reports unhealthy' };
          return { ok: true, detail: `running${s.health ? `, ${s.health}` : ''}` };
        },
      });
    },

    /** After success: drop the kept previous container. */
    async finalize(result) {
      if (result.previousContainer) await docker.removeManagedContainer(result.previousContainer.id).catch(() => null);
    },

    /** Undo: remove the new container (data directories are never deleted), restore the previous one. */
    async rollback(m, result, { step }) {
      if (result?.containerId) {
        await docker.removeManagedContainer(result.containerId);
        step('rollback', `Removed container ${result.containerId.slice(0, 12)}`);
      }
      if (result?.previousContainer) {
        await docker.renameManagedContainer(result.previousContainer.id, containerName(m));
        await docker.action(result.previousContainer.id, 'start');
        step('rollback', `Restored previous container ${containerName(m)}`);
      }
      step('rollback', `Persistent data kept at ${dataBase(m)}`);
    },

    stop: (m) => docker.action(containerName(m), 'stop'),
    start: (m) => docker.action(containerName(m), 'start'),
  };
}
