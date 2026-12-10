import { AppError } from '../utils/errors.js';

/**
 * Real upstream lookups used to verify that requested versions exist and are
 * compatible with the host. `fetchImpl` is injectable for offline tests.
 */
export class VersionNotFoundError extends AppError {
  constructor(message, available = []) {
    super(422, 'VERSION_NOT_FOUND', message, { available });
  }
}

const UA = 'PiPilot-Agent/1.0';

export function createSources({ fetchImpl = globalThis.fetch, timeoutMs = 15_000 } = {}) {
  async function getJson(url, headers = {}) {
    const res = await fetchImpl(url, { headers: { 'user-agent': UA, accept: 'application/json', ...headers }, signal: AbortSignal.timeout(timeoutMs) });
    if (res.status === 404) return { status: 404, body: null, headers: res.headers };
    if (!res.ok) throw new AppError(502, 'UPSTREAM_ERROR', `${new URL(url).host} returned HTTP ${res.status}`);
    return { status: res.status, body: await res.json(), headers: res.headers };
  }

  /** Docker Hub: does repo:tag exist, which digest, which platforms. */
  async function dockerHubImage(repo, tag) {
    if (!/^[a-z0-9]+(?:[._-][a-z0-9]+)*(?:\/[a-z0-9]+(?:[._-][a-z0-9]+)*)?$/.test(repo)) throw new AppError(400, 'BAD_REQUEST', `Invalid Docker Hub repository: ${repo}`);
    if (!/^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$/.test(tag)) throw new AppError(400, 'BAD_REQUEST', `Invalid image tag: ${tag}`);
    const full = repo.includes('/') ? repo : `library/${repo}`;
    const tok = await getJson(`https://auth.docker.io/token?service=registry.docker.io&scope=repository:${full}:pull`);
    const accept = [
      'application/vnd.oci.image.index.v1+json',
      'application/vnd.docker.distribution.manifest.list.v2+json',
      'application/vnd.docker.distribution.manifest.v2+json',
      'application/vnd.oci.image.manifest.v1+json',
    ].join(', ');
    const m = await getJson(`https://registry-1.docker.io/v2/${full}/manifests/${tag}`, { authorization: `Bearer ${tok.body.token}`, accept });
    if (m.status === 404) {
      let available = [];
      try {
        const tags = await getJson(`https://hub.docker.com/v2/repositories/${full}/tags?page_size=15&ordering=last_updated`);
        available = (tags.body?.results ?? []).map((t) => t.name);
      } catch { /* suggestions are best effort */ }
      throw new VersionNotFoundError(`Image ${repo}:${tag} does not exist on Docker Hub`, available);
    }
    const digest = m.headers.get('docker-content-digest');
    const platforms = Array.isArray(m.body.manifests)
      ? m.body.manifests.filter((x) => x.platform && x.platform.os !== 'unknown').map((x) => ({ os: x.platform.os, architecture: x.platform.architecture, variant: x.platform.variant ?? null }))
      : null; // single-arch manifest: platform requires a config blob fetch; reported as unknown
    return { repo, tag, digest, platforms };
  }

  /** Mojang: Java Edition server for an exact version id (or the explicit alias "latest-release"). */
  async function minecraftJava(version) {
    const idx = await getJson('https://piston-meta.mojang.com/mc/game/version_manifest_v2.json');
    const want = version === 'latest-release' ? idx.body.latest.release : version;
    const v = idx.body.versions.find((x) => x.id === want);
    if (!v) {
      const releases = idx.body.versions.filter((x) => x.type === 'release').slice(0, 10).map((x) => x.id);
      throw new VersionNotFoundError(`Minecraft Java Edition version "${version}" does not exist`, releases);
    }
    const detail = await getJson(v.url);
    const server = detail.body.downloads?.server;
    if (!server) throw new VersionNotFoundError(`Minecraft ${want} has no dedicated server download`, []);
    return { version: want, type: v.type, javaMajor: detail.body.javaVersion?.majorVersion ?? null, server: { url: server.url, sha1: server.sha1, size: server.size } };
  }

  /** GitHub release asset + published SHA-256 (e.g. Gitea publishes <asset>.sha256). */
  async function githubRelease(ownerRepo, tag, assetName) {
    const r = await getJson(`https://api.github.com/repos/${ownerRepo}/releases/tags/${encodeURIComponent(tag)}`, { accept: 'application/vnd.github+json' });
    if (r.status === 404) {
      let available = [];
      try { available = (await getJson(`https://api.github.com/repos/${ownerRepo}/releases?per_page=10`)).body.filter((x) => !x.prerelease).map((x) => x.tag_name); } catch { /* best effort */ }
      throw new VersionNotFoundError(`${ownerRepo} release ${tag} does not exist`, available);
    }
    const asset = r.body.assets.find((a) => a.name === assetName);
    if (!asset) throw new VersionNotFoundError(`${ownerRepo} ${tag} has no asset ${assetName} (no build for this architecture)`, r.body.assets.map((a) => a.name).slice(0, 20));
    const shaAsset = r.body.assets.find((a) => a.name === `${assetName}.sha256`);
    let sha256 = null;
    if (shaAsset) {
      const res = await fetchImpl(shaAsset.browser_download_url, { headers: { 'user-agent': UA }, signal: AbortSignal.timeout(timeoutMs) });
      if (res.ok) sha256 = (await res.text()).trim().split(/\s+/)[0];
    }
    if (!sha256 || !/^[a-f0-9]{64}$/.test(sha256)) throw new AppError(422, 'UNVERIFIABLE_ARTIFACT', `No published SHA-256 for ${assetName}; refusing to deploy an unverifiable binary`);
    return { tag, url: asset.browser_download_url, size: asset.size, sha256 };
  }

  return { dockerHubImage, minecraftJava, githubRelease, fetchImpl };
}
