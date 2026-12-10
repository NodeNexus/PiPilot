import { z } from 'zod';
import { AppError } from '../utils/errors.js';

/**
 * Reviewed deployment templates. The AI (or user) chooses a template and fills
 * validated parameters; it can never supply commands, scripts or unit files.
 * Each template resolves versions against real upstream sources and produces a
 * declarative manifest consumed by the Docker or native engine.
 */
const Name = z.string().regex(/^[a-z][a-z0-9-]{1,30}$/, 'lowercase letters, digits and dashes (2–31 chars)')
  .refine((n) => n !== 'agent' && !n.startsWith('unit-'), 'this name is reserved for PiPilot itself');
const Port = z.number().int().min(1024).max(65535);

const dockerArch = (hostArch) => ({ aarch64: 'arm64', arm64: 'arm64', x86_64: 'amd64', x64: 'amd64', armv7l: 'arm' }[hostArch] ?? hostArch);

function assertPlatform(img, hostArch) {
  if (!img.platforms) return { status: 'warn', detail: 'Single-platform image; architecture could not be confirmed from the registry index' };
  const arch = dockerArch(hostArch);
  const ok = img.platforms.some((p) => p.os === 'linux' && p.architecture === arch);
  if (!ok) throw new AppError(422, 'ARCH_UNSUPPORTED', `${img.repo}:${img.tag} has no linux/${arch} build (available: ${img.platforms.map((p) => `${p.os}/${p.architecture}${p.variant ? `/${p.variant}` : ''}`).join(', ')})`);
  return { status: 'pass', detail: `linux/${arch} available` };
}

/** Generic Docker Hub image template builder for simple single-container web apps. */
function simpleDockerApp({ key, name, description, repo, containerPort, dataPath, defaultMemoryMb, defaultPort, health, diskMb }) {
  return {
    key, name, description, engines: ['docker'], category: 'apps',
    params: z.object({
      name: Name, version: z.string().min(1).max(64), port: Port.default(defaultPort),
      memoryMb: z.number().int().min(64).max(4096).default(defaultMemoryMb), cpus: z.number().min(0.1).max(4).default(1),
      exposure: z.enum(['lan', 'localhost']).default('lan'), backup: z.enum(['daily', 'none']).default('daily'),
    }),
    async build(p, { engine, sources, hostArch }) {
      if (engine !== 'docker') throw new AppError(422, 'ENGINE_UNSUPPORTED', `${name} is only available as a Docker deployment`);
      const img = await sources.dockerHubImage(repo, p.version);
      const arch = assertPlatform(img, hostArch);
      return {
        manifest: {
          apiVersion: 'pipilot/v1', name: p.name, template: key, engine: 'docker', version: p.version,
          docker: {
            image: repo, tag: p.version, digest: img.digest, env: {},
            ports: [{ host: p.port, container: containerPort, protocol: 'tcp', hostIp: p.exposure === 'lan' ? '0.0.0.0' : '127.0.0.1' }],
            volumes: dataPath ? [{ name: 'data', containerPath: dataPath }] : [],
            restartPolicy: 'unless-stopped',
          },
          resources: { memoryMb: p.memoryMb, cpus: p.cpus, diskMb },
          health: { ...health, port: p.port },
          backup: { schedule: dataPath ? p.backup : 'none' },
          exposure: p.exposure,
        },
        checks: [{ name: 'image', status: 'pass', detail: `${repo}:${p.version} → ${img.digest?.slice(0, 19)}…` }, { name: 'architecture', ...arch }],
        notes: [],
      };
    },
  };
}

export const TEMPLATES = [
  {
    key: 'minecraft-java',
    name: 'Minecraft Java Edition server',
    description: 'Vanilla Minecraft Java server with persistent world, automatic restarts and optional daily backups.',
    engines: ['docker', 'native'],
    category: 'games',
    params: z.object({
      name: Name.default('minecraft'),
      version: z.string().min(1).max(32).describe('Exact Minecraft version id, e.g. "1.21.4", or "latest-release" (resolved and shown before approval)'),
      acceptEula: z.literal(true, { message: 'The Minecraft EULA (https://aka.ms/MinecraftEULA) must be explicitly accepted' }),
      memoryMb: z.number().int().min(1024).max(6144).default(2048),
      port: Port.default(25565),
      maxPlayers: z.number().int().min(1).max(50).default(10),
      exposure: z.enum(['lan', 'localhost']).default('lan'),
      backup: z.enum(['daily', 'none']).default('daily'),
    }),
    async build(p, { engine, sources, hostArch, hostJavaMajor }) {
      const mc = await sources.minecraftJava(p.version);
      const checks = [{ name: 'version', status: 'pass', detail: `Minecraft ${mc.version} (${mc.type}) exists; requires Java ${mc.javaMajor ?? '?'}` }];
      const notes = p.version === 'latest-release' ? [`"latest-release" resolved to ${mc.version}; this exact version is what will be deployed.`] : [];
      const health = { type: 'tcp', port: p.port, timeoutSec: 300, startPeriodSec: 30 };
      const resources = { memoryMb: p.memoryMb + 512, cpus: 2, diskMb: 3072 }; // JVM heap + overhead
      if (engine === 'docker') {
        const tag = `java${mc.javaMajor ?? 21}`;
        const img = await sources.dockerHubImage('itzg/minecraft-server', tag);
        checks.push({ name: 'image', status: 'pass', detail: `itzg/minecraft-server:${tag} → ${img.digest?.slice(0, 19)}…` }, { name: 'architecture', ...assertPlatform(img, hostArch) });
        return {
          manifest: {
            apiVersion: 'pipilot/v1', name: p.name, template: 'minecraft-java', engine, version: mc.version,
            docker: {
              image: 'itzg/minecraft-server', tag, digest: img.digest,
              env: { EULA: 'TRUE', VERSION: mc.version, TYPE: 'VANILLA', MEMORY: `${p.memoryMb}M`, MAX_PLAYERS: String(p.maxPlayers), ENABLE_RCON: 'false' },
              ports: [{ host: p.port, container: 25565, protocol: 'tcp', hostIp: p.exposure === 'lan' ? '0.0.0.0' : '127.0.0.1' }],
              volumes: [{ name: 'data', containerPath: '/data' }],
              restartPolicy: 'unless-stopped',
            },
            resources, health, backup: { schedule: p.backup }, exposure: p.exposure, eulaAccepted: true,
          },
          checks, notes,
        };
      }
      // Native: verified server.jar + host Java runtime under a DynamicUser systemd unit.
      if (hostJavaMajor == null) checks.push({ name: 'runtime', status: 'fail', detail: `Java ${mc.javaMajor} runtime is not installed on the host (install it manually, e.g. openjdk-${mc.javaMajor}-jre-headless)` });
      else if (mc.javaMajor && hostJavaMajor < mc.javaMajor) checks.push({ name: 'runtime', status: 'fail', detail: `Host Java ${hostJavaMajor} is older than required Java ${mc.javaMajor}` });
      else checks.push({ name: 'runtime', status: 'pass', detail: `Host Java ${hostJavaMajor} satisfies Java ${mc.javaMajor}` });
      return {
        manifest: {
          apiVersion: 'pipilot/v1', name: p.name, template: 'minecraft-java', engine, version: mc.version,
          native: {
            artifact: { url: mc.server.url, sha1: mc.server.sha1, size: mc.server.size, fileName: 'server.jar' },
            runtime: { kind: 'java', minMajor: mc.javaMajor },
            exec: ['/usr/bin/java', `-Xms512M`, `-Xmx${p.memoryMb}M`, '-Dcom.mojang.eula.agree=true', '-jar', '/opt/app/server.jar', 'nogui'],
            files: { 'eula.txt': 'eula=true\n', 'server.properties': `server-port=${p.port}\nmax-players=${p.maxPlayers}\nenable-rcon=false\n${p.exposure === 'localhost' ? 'server-ip=127.0.0.1\n' : ''}` },
            restart: 'always',
          },
          resources, health, backup: { schedule: p.backup }, exposure: p.exposure, eulaAccepted: true,
        },
        checks, notes,
      };
    },
  },
  {
    key: 'gitea',
    name: 'Gitea (native binary)',
    description: 'Self-hosted Git service from the official signed release binary, run as an isolated systemd service.',
    engines: ['native'],
    category: 'apps',
    params: z.object({
      name: Name.default('gitea'), version: z.string().regex(/^\d+\.\d+\.\d+$/, 'exact version like 1.22.6'),
      port: Port.default(3000), memoryMb: z.number().int().min(128).max(2048).default(512),
      exposure: z.enum(['lan', 'localhost']).default('lan'), backup: z.enum(['daily', 'none']).default('daily'),
    }),
    async build(p, { engine, sources, hostArch }) {
      if (engine !== 'native') throw new AppError(422, 'ENGINE_UNSUPPORTED', 'Gitea template is native-only (use generic-docker for the Docker image)');
      const arch = dockerArch(hostArch);
      const asset = `gitea-${p.version}-linux-${arch === 'arm' ? 'arm-6' : arch}`;
      const rel = await sources.githubRelease('go-gitea/gitea', `v${p.version}`, asset);
      return {
        manifest: {
          apiVersion: 'pipilot/v1', name: p.name, template: 'gitea', engine, version: p.version,
          native: {
            artifact: { url: rel.url, sha256: rel.sha256, size: rel.size, fileName: 'gitea', executable: true },
            runtime: { kind: 'static-binary' },
            exec: ['/opt/app/gitea', 'web', '--port', String(p.port), '--work-path', '/var/lib/pipilot-' + p.name],
            env: { GITEA_WORK_DIR: `/var/lib/pipilot-${p.name}`, HOME: `/var/lib/pipilot-${p.name}` },
            files: {}, restart: 'always',
          },
          resources: { memoryMb: p.memoryMb, cpus: 1, diskMb: 2048 },
          health: { type: 'http', port: p.port, path: '/api/healthz', timeoutSec: 120, startPeriodSec: 5 },
          backup: { schedule: p.backup }, exposure: p.exposure,
        },
        checks: [{ name: 'artifact', status: 'pass', detail: `${asset} with published SHA-256` }],
        notes: [],
      };
    },
  },
  simpleDockerApp({ key: 'uptime-kuma', name: 'Uptime Kuma', description: 'Self-hosted uptime monitoring dashboard.', repo: 'louislam/uptime-kuma', containerPort: 3001, dataPath: '/app/data', defaultMemoryMb: 256, defaultPort: 3001, diskMb: 512, health: { type: 'http', path: '/', timeoutSec: 120, startPeriodSec: 10 } }),
  simpleDockerApp({ key: 'node-red', name: 'Node-RED', description: 'Flow-based automation editor.', repo: 'nodered/node-red', containerPort: 1880, dataPath: '/data', defaultMemoryMb: 256, defaultPort: 1880, diskMb: 512, health: { type: 'http', path: '/', timeoutSec: 120, startPeriodSec: 10 } }),
  simpleDockerApp({ key: 'nginx-static', name: 'Nginx static site', description: 'Serves files from a persistent directory.', repo: 'nginx', containerPort: 80, dataPath: '/usr/share/nginx/html', defaultMemoryMb: 64, defaultPort: 8080, diskMb: 256, health: { type: 'http', path: '/', timeoutSec: 60, startPeriodSec: 2 } }),
  {
    key: 'generic-docker',
    name: 'Docker Hub image',
    description: 'Any Docker Hub image pinned to an explicit tag and digest, with declared ports and volumes.',
    engines: ['docker'],
    category: 'custom',
    params: z.object({
      name: Name,
      image: z.string().regex(/^[a-z0-9]+(?:[._-][a-z0-9]+)*(?:\/[a-z0-9]+(?:[._-][a-z0-9]+)*)?$/, 'Docker Hub repository, e.g. "library/redis" or "redis"'),
      version: z.string().regex(/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/).refine((t) => t !== 'latest', 'Pin an explicit tag; "latest" is not allowed'),
      ports: z.array(z.object({ host: Port, container: z.number().int().min(1).max(65535), protocol: z.enum(['tcp', 'udp']).default('tcp') })).max(5).default([]),
      volumes: z.array(z.object({ name: z.string().regex(/^[a-z0-9-]{1,20}$/), containerPath: z.string().regex(/^\/[A-Za-z0-9._/-]{1,200}$/).refine((s) => !s.includes('..')) })).max(5).default([]),
      env: z.record(z.string().regex(/^[A-Z_][A-Z0-9_]{0,63}$/), z.string().max(500)).default({}),
      memoryMb: z.number().int().min(32).max(4096).default(256), cpus: z.number().min(0.1).max(4).default(1),
      exposure: z.enum(['lan', 'localhost']).default('lan'), backup: z.enum(['daily', 'none']).default('none'),
      healthPort: Port.optional(),
    }),
    async build(p, { engine, sources, hostArch }) {
      if (engine !== 'docker') throw new AppError(422, 'ENGINE_UNSUPPORTED', 'Generic images can only be deployed with Docker');
      const img = await sources.dockerHubImage(p.image, p.version);
      const arch = assertPlatform(img, hostArch);
      const healthPort = p.healthPort ?? p.ports.find((x) => x.protocol === 'tcp')?.host ?? null;
      return {
        manifest: {
          apiVersion: 'pipilot/v1', name: p.name, template: 'generic-docker', engine: 'docker', version: p.version,
          docker: {
            image: p.image, tag: p.version, digest: img.digest, env: p.env,
            ports: p.ports.map((x) => ({ ...x, hostIp: p.exposure === 'lan' ? '0.0.0.0' : '127.0.0.1' })),
            volumes: p.volumes, restartPolicy: 'unless-stopped',
          },
          resources: { memoryMb: p.memoryMb, cpus: p.cpus, diskMb: 1024 },
          health: healthPort ? { type: 'tcp', port: healthPort, timeoutSec: 120, startPeriodSec: 5 } : { type: 'container', timeoutSec: 60, startPeriodSec: 5 },
          backup: { schedule: p.volumes.length ? p.backup : 'none' }, exposure: p.exposure,
        },
        checks: [{ name: 'image', status: 'pass', detail: `${p.image}:${p.version} → ${img.digest?.slice(0, 19)}…` }, { name: 'architecture', ...arch }],
        notes: Object.keys(p.env).length ? ['Environment values are stored in the deployment manifest; do not put secrets in them.'] : [],
      };
    },
  },
];

export const getTemplate = (key) => {
  const t = TEMPLATES.find((x) => x.key === key);
  if (!t) throw new AppError(404, 'NOT_FOUND', `Unknown deployment template ${key}`);
  return t;
};

export function describeTemplates() {
  return TEMPLATES.map((t) => ({
    key: t.key, name: t.name, description: t.description, engines: t.engines, category: t.category,
    params: z.toJSONSchema(t.params, { io: 'input', unrepresentable: 'any' }),
  }));
}
