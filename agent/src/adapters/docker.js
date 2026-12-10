import http from 'node:http';
import { DOCKER_REF_RE } from './exec.js';
import { AppError, badRequest, notFound, unavailable } from '../utils/errors.js';

// API version is negotiated from the daemon's unversioned /version endpoint
// (Docker Engine 29 rejects versions below 1.44, older engines lack newer ones).

function assertRef(ref) {
  if (typeof ref !== 'string' || !DOCKER_REF_RE.test(ref)) throw badRequest('Invalid Docker resource reference');
}

/** Demultiplex the Docker log stream format (8-byte frame headers) when TTY is off. */
export function demuxDockerLogs(buf) {
  const out = [];
  let i = 0;
  const looksFramed = buf.length >= 8 && [0, 1, 2].includes(buf[0]) && buf[1] === 0 && buf[2] === 0 && buf[3] === 0;
  if (!looksFramed) return [{ stream: 'stdout', text: buf.toString('utf8') }];
  while (i + 8 <= buf.length) {
    const stream = buf[i] === 2 ? 'stderr' : 'stdout';
    const len = buf.readUInt32BE(i + 4);
    out.push({ stream, text: buf.subarray(i + 8, i + 8 + len).toString('utf8') });
    i += 8 + len;
  }
  return out;
}

export function computeContainerStats(s) {
  const cpuDelta = (s.cpu_stats?.cpu_usage?.total_usage ?? 0) - (s.precpu_stats?.cpu_usage?.total_usage ?? 0);
  const sysDelta = (s.cpu_stats?.system_cpu_usage ?? 0) - (s.precpu_stats?.system_cpu_usage ?? 0);
  const cpus = s.cpu_stats?.online_cpus ?? s.cpu_stats?.cpu_usage?.percpu_usage?.length ?? 1;
  const cache = s.memory_stats?.stats?.inactive_file ?? s.memory_stats?.stats?.cache ?? 0;
  const memUsed = s.memory_stats?.usage != null ? s.memory_stats.usage - cache : null;
  let rx = 0, tx = 0;
  for (const n of Object.values(s.networks ?? {})) { rx += n.rx_bytes; tx += n.tx_bytes; }
  return {
    cpuPercent: sysDelta > 0 && cpuDelta >= 0 ? (cpuDelta / sysDelta) * cpus * 100 : null,
    memoryBytes: memUsed,
    memoryLimitBytes: s.memory_stats?.limit ?? null,
    netRxBytes: s.networks ? rx : null,
    netTxBytes: s.networks ? tx : null,
    pids: s.pids_stats?.current ?? null,
  };
}

/** Minimal Docker Engine API client over the local unix socket (never exposed to clients). */
export function createDockerAdapter({ socketPath = '/var/run/docker.sock', timeoutMs = 15_000 } = {}) {
  let apiPrefix = null;
  async function negotiate() {
    if (apiPrefix) return apiPrefix;
    const v = await rawRequest('GET', '/version', {});
    apiPrefix = /^\d+\.\d+$/.test(v?.ApiVersion ?? '') ? `/v${v.ApiVersion}` : '';
    return apiPrefix;
  }
  async function request(method, path, opts = {}) {
    return rawRequest(method, (await negotiate()) + path, opts);
  }
  function rawRequest(method, path, { body, raw = false, timeout = timeoutMs } = {}) {
    return new Promise((resolve, reject) => {
      const payload = body ? JSON.stringify(body) : null;
      const req = http.request({
        socketPath, method, path, timeout,
        headers: { Host: 'docker', ...(payload ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) } : {}) },
      }, (res) => {
        const chunks = [];
        let size = 0;
        res.on('data', (c) => {
          size += c.length;
          if (size > 16 * 1024 * 1024) { req.destroy(new Error('Docker response too large')); return; }
          chunks.push(c);
        });
        res.on('end', () => {
          const buf = Buffer.concat(chunks);
          if (res.statusCode === 404) return reject(notFound(safeMessage(buf) ?? 'Docker resource not found'));
          if (res.statusCode === 304) return resolve(null); // already started/stopped
          if (res.statusCode >= 400) return reject(new AppError(502, 'DOCKER_ERROR', safeMessage(buf) ?? `Docker API error ${res.statusCode}`));
          if (raw) return resolve(buf);
          if (!buf.length) return resolve(null);
          try { resolve(JSON.parse(buf.toString('utf8'))); } catch { reject(new AppError(502, 'DOCKER_ERROR', 'Invalid Docker API response')); }
        });
      });
      req.on('timeout', () => req.destroy(new AppError(504, 'TIMEOUT', 'Docker API timed out')));
      req.on('error', (err) => {
        if (['ENOENT', 'ECONNREFUSED', 'EACCES'].includes(err.code)) reject(unavailable(`Docker is not reachable (${err.code})`));
        else reject(err instanceof AppError ? err : new AppError(502, 'DOCKER_ERROR', err.message));
      });
      if (payload) req.write(payload);
      req.end();
    });
  }

  const summarize = (c) => ({
    id: c.Id, shortId: c.Id.slice(0, 12), name: (c.Names?.[0] ?? '').replace(/^\//, ''), image: c.Image,
    state: c.State, status: c.Status, created: c.Created * 1000,
    ports: (c.Ports ?? []).map((p) => ({ ip: p.IP ?? null, privatePort: p.PrivatePort, publicPort: p.PublicPort ?? null, type: p.Type })),
    labels: c.Labels ?? {},
  });

  return {
    async info() {
      const [v, i] = await Promise.all([request('GET', '/version'), request('GET', '/info')]);
      return { version: v.Version, apiVersion: v.ApiVersion, arch: v.Arch, os: v.Os, containers: i.Containers, running: i.ContainersRunning, images: i.Images, memTotal: i.MemTotal, ncpu: i.NCPU, storageDriver: i.Driver };
    },
    // ---- Deployment-engine operations (PiPilot-owned resources only; enforced by callers + labels) ----
    /** Pull repo@digest. Docker streams progress with HTTP 200 and reports failures inline. */
    async pullImage(repo, digest) {
      if (!/^[a-z0-9]+(?:[._\/-][a-z0-9]+)*$/.test(repo) || !/^sha256:[a-f0-9]{64}$/.test(digest)) throw badRequest('Invalid image reference');
      const buf = await request('POST', `/images/create?fromImage=${encodeURIComponent(repo)}&tag=${encodeURIComponent(digest)}`, { raw: true, timeout: 15 * 60_000 });
      for (const line of buf.toString('utf8').split('\n')) {
        if (!line.trim()) continue;
        try { const j = JSON.parse(line); if (j.error) throw new AppError(502, 'DOCKER_PULL_FAILED', j.error); } catch (e) { if (e instanceof AppError) throw e; }
      }
      return { ok: true };
    },
    async createContainer(name, body) {
      if (!/^pipilot-[a-z0-9-]{1,40}$/.test(name)) throw badRequest('PiPilot can only create containers named pipilot-*');
      if (body?.Labels?.['ai.pipilot.managed'] !== 'true') throw badRequest('Managed label required');
      const r = await request('POST', `/containers/create?name=${encodeURIComponent(name)}`, { body });
      return { id: r.Id, warnings: r.Warnings ?? [] };
    },
    /** Remove a container only if it carries the PiPilot managed label (never touches other containers). */
    async removeManagedContainer(ref) {
      assertRef(ref);
      const c = await request('GET', `/containers/${encodeURIComponent(ref)}/json`);
      if (c.Config?.Labels?.['ai.pipilot.managed'] !== 'true') throw new AppError(403, 'FORBIDDEN', 'Refusing to remove a container not created by PiPilot');
      await request('POST', `/containers/${encodeURIComponent(c.Id)}/stop?t=20`, { timeout: 60_000 }).catch(() => null);
      await request('DELETE', `/containers/${encodeURIComponent(c.Id)}?v=false`);
      return { ok: true };
    },
    async renameManagedContainer(ref, newName) {
      assertRef(ref);
      if (!/^pipilot-[a-z0-9-]{1,60}$/.test(newName)) throw badRequest('Invalid container name');
      const c = await request('GET', `/containers/${encodeURIComponent(ref)}/json`);
      if (c.Config?.Labels?.['ai.pipilot.managed'] !== 'true') throw new AppError(403, 'FORBIDDEN', 'Refusing to rename a container not created by PiPilot');
      await request('POST', `/containers/${encodeURIComponent(c.Id)}/rename?name=${encodeURIComponent(newName)}`);
      return { ok: true, id: c.Id };
    },
    async containerState(ref) {
      assertRef(ref);
      const c = await request('GET', `/containers/${encodeURIComponent(ref)}/json`);
      return { id: c.Id, running: c.State?.Running ?? false, status: c.State?.Status, health: c.State?.Health?.Status ?? null, exitCode: c.State?.ExitCode ?? null, restartCount: c.RestartCount ?? 0, labels: c.Config?.Labels ?? {} };
    },
    async listContainers() {
      return (await request('GET', '/containers/json?all=true')).map(summarize);
    },
    async inspectContainer(ref) {
      assertRef(ref);
      const c = await request('GET', `/containers/${encodeURIComponent(ref)}/json`);
      // Strip environment variables: they frequently contain secrets.
      const envCount = c.Config?.Env?.length ?? 0;
      return {
        id: c.Id, name: c.Name?.replace(/^\//, ''), image: c.Config?.Image, imageId: c.Image, created: c.Created,
        state: c.State, restartCount: c.RestartCount, restartPolicy: c.HostConfig?.RestartPolicy,
        mounts: (c.Mounts ?? []).map((m) => ({ type: m.Type, source: m.Source, destination: m.Destination, rw: m.RW, name: m.Name ?? null })),
        ports: c.NetworkSettings?.Ports ?? {}, networks: Object.keys(c.NetworkSettings?.Networks ?? {}),
        resources: { memory: c.HostConfig?.Memory ?? 0, nanoCpus: c.HostConfig?.NanoCpus ?? 0, cpuShares: c.HostConfig?.CpuShares ?? 0 },
        labels: c.Config?.Labels ?? {}, healthcheck: c.Config?.Healthcheck ?? null, envVarCount: envCount,
      };
    },
    async stats(ref) {
      assertRef(ref);
      return computeContainerStats(await request('GET', `/containers/${encodeURIComponent(ref)}/stats?stream=false`, { timeout: 20_000 }));
    },
    async action(ref, action) {
      assertRef(ref);
      if (!['start', 'stop', 'restart'].includes(action)) throw badRequest('Invalid container action');
      const q = action === 'start' ? '' : '?t=20';
      await request('POST', `/containers/${encodeURIComponent(ref)}/${action}${q}`, { timeout: 60_000 });
      return { ok: true };
    },
    async logs(ref, { lines = 200, since } = {}) {
      assertRef(ref);
      const tail = Math.min(Math.max(lines, 1), 5000);
      const buf = await request('GET', `/containers/${encodeURIComponent(ref)}/logs?stdout=true&stderr=true&timestamps=true&tail=${tail}${since ? `&since=${Math.floor(since / 1000)}` : ''}`, { raw: true });
      return demuxDockerLogs(buf).flatMap((f) => f.text.split('\n').filter(Boolean).map((line) => {
        const sp = line.indexOf(' ');
        const ts = Date.parse(line.slice(0, sp));
        return { ts: Number.isNaN(ts) ? null : ts, level: f.stream === 'stderr' ? 'error' : 'info', source: ref, message: Number.isNaN(ts) ? line : line.slice(sp + 1) };
      }));
    },
    async listImages() {
      return (await request('GET', '/images/json')).map((i) => ({ id: i.Id, tags: i.RepoTags ?? [], size: i.Size, created: i.Created * 1000 }));
    },
    async inspectImage(ref) {
      if (typeof ref !== 'string' || !/^[A-Za-z0-9][A-Za-z0-9_.\/:@-]{0,255}$/.test(ref)) throw badRequest('Invalid image reference');
      const i = await request('GET', `/images/${encodeURIComponent(ref)}/json`);
      return { id: i.Id, tags: i.RepoTags ?? [], architecture: i.Architecture, variant: i.Variant ?? null, os: i.Os, size: i.Size, created: i.Created, exposedPorts: Object.keys(i.Config?.ExposedPorts ?? {}), volumes: Object.keys(i.Config?.Volumes ?? {}) };
    },
    async listVolumes() {
      return ((await request('GET', '/volumes')).Volumes ?? []).map((v) => ({ name: v.Name, driver: v.Driver, mountpoint: v.Mountpoint, labels: v.Labels ?? {}, createdAt: v.CreatedAt ?? null }));
    },
    async listNetworks() {
      return (await request('GET', '/networks')).map((n) => ({ id: n.Id, name: n.Name, driver: n.Driver, scope: n.Scope, internal: n.Internal }));
    },
    /** Subscribe to the Docker event stream; returns a stop() function. Reconnects with backoff. */
    watchEvents(onEvent, onError) {
      let req, stopped = false, delay = 1000;
      const connect = async () => {
        if (stopped) return;
        let prefix;
        try { prefix = await negotiate(); } catch (err) { onError?.(err); retry(); return; }
        req = http.request({ socketPath, method: 'GET', path: `${prefix}/events?filters=${encodeURIComponent(JSON.stringify({ type: ['container'] }))}`, headers: { Host: 'docker' } }, (res) => {
          delay = 1000;
          let buf = '';
          res.setEncoding('utf8');
          res.on('data', (chunk) => {
            buf += chunk;
            let nl;
            while ((nl = buf.indexOf('\n')) >= 0) {
              const line = buf.slice(0, nl); buf = buf.slice(nl + 1);
              try {
                const e = JSON.parse(line);
                onEvent({ action: e.Action, id: e.Actor?.ID, name: e.Actor?.Attributes?.name, image: e.Actor?.Attributes?.image, exitCode: e.Actor?.Attributes?.exitCode ?? null, ts: Math.floor((e.timeNano ?? 0) / 1e6) || Date.now() });
              } catch { /* ignore */ }
            }
          });
          res.on('end', retry);
        });
        req.on('error', (err) => { onError?.(err); retry(); });
        req.end();
      };
      const retry = () => { if (!stopped) { setTimeout(connect, delay).unref?.(); delay = Math.min(delay * 2, 60_000); } };
      connect();
      return () => { stopped = true; req?.destroy(); };
    },
  };
}

function safeMessage(buf) {
  try { return JSON.parse(buf.toString('utf8')).message; } catch { return null; }
}
