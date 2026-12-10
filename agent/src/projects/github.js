import fs from 'node:fs';
import crypto from 'node:crypto';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { AppError, badRequest, notFound, unavailable } from '../utils/errors.js';

export const REPO_RE = /^[A-Za-z0-9_.-]{1,100}\/[A-Za-z0-9_.-]{1,100}$/;
const REF_RE = /^[A-Za-z0-9._/-]{1,200}$/;
const SHA_RE = /^[0-9a-f]{40}$/;

/**
 * Minimal GitHub REST client. The personal access token lives only in the secret store; it is sent
 * to api.github.com and never logged or returned. Without a token only public repositories work.
 */
export function createGithub({ secrets, fetchImpl = globalThis.fetch, apiBase = 'https://api.github.com' }) {
  const token = () => secrets.get('github-token', 'PIPILOT_GITHUB_TOKEN');

  async function call(path, { tokenOverride, signal } = {}) {
    const t = tokenOverride ?? token();
    let res;
    try {
      res = await fetchImpl(`${apiBase}${path}`, {
        signal: signal ?? AbortSignal.timeout(20_000),
        redirect: 'follow',
        headers: {
          accept: 'application/vnd.github+json', 'x-github-api-version': '2022-11-28', 'user-agent': 'pipilot-agent',
          ...(t ? { authorization: `Bearer ${t}` } : {}),
        },
      });
    } catch (err) {
      throw unavailable(`Cannot reach GitHub: ${err.name === 'TimeoutError' ? 'timed out' : err.message}`);
    }
    return res;
  }

  async function json(path, opts) {
    const res = await call(path, opts);
    if (res.ok) return res.json();
    if (res.status === 401) throw new AppError(401, 'GITHUB_AUTH', 'GitHub rejected the token. Reconnect GitHub with a valid token.');
    if (res.status === 404) throw notFound('Repository or ref not found (or the token cannot see it)');
    if (res.status === 403 || res.status === 429) throw new AppError(429, 'GITHUB_RATE', 'GitHub refused the request (rate limit or missing permission)');
    throw unavailable(`GitHub returned ${res.status}`);
  }

  return {
    hasToken: () => Boolean(token()),

    /** Validates a candidate token without storing it. */
    async whoami(tokenOverride) {
      const u = await json('/user', { tokenOverride });
      return { login: u.login, name: u.name ?? null };
    },

    async status() {
      if (!token()) return { connected: false, login: null };
      try { return { connected: true, ...(await this.whoami()) }; } catch (err) {
        return { connected: false, login: null, error: err.message };
      }
    },

    async repos() {
      const list = await json('/user/repos?per_page=100&sort=pushed&affiliation=owner,collaborator,organization_member');
      return list.map((r) => ({ fullName: r.full_name, private: r.private, description: r.description ?? null, defaultBranch: r.default_branch, pushedAt: r.pushed_at, language: r.language ?? null, size: r.size }));
    },

    /** Resolve owner/name + optional ref to a commit sha: the plan pins exactly this commit. */
    async resolve(repo, ref) {
      if (!REPO_RE.test(repo)) throw badRequest('Repository must look like owner/name');
      if (ref && (!REF_RE.test(ref) || ref.includes('..'))) throw badRequest('Invalid branch or tag name');
      const info = await json(`/repos/${repo}`);
      const useRef = ref || info.default_branch;
      const commit = await json(`/repos/${repo}/commits/${encodeURIComponent(useRef)}`);
      if (!SHA_RE.test(commit.sha)) throw unavailable('GitHub returned an unexpected commit id');
      return { fullName: info.full_name, private: info.private, ref: useRef, sha: commit.sha, sizeKb: info.size };
    },

    /** Stream the tarball of an exact commit to disk with a hard size cap; returns its sha256. */
    async downloadTarball(repo, sha, file, { maxBytes = 150 * 1024 * 1024, signal } = {}) {
      if (!REPO_RE.test(repo) || !SHA_RE.test(sha)) throw badRequest('Invalid repository or commit');
      const res = await call(`/repos/${repo}/tarball/${sha}`, { signal: signal ?? AbortSignal.timeout(120_000) });
      if (!res.ok || !res.body) throw unavailable(`GitHub tarball download failed (${res.status})`);
      const hash = crypto.createHash('sha256');
      let size = 0;
      const counter = async function* (src) {
        for await (const chunk of src) {
          size += chunk.length;
          if (size > maxBytes) throw badRequest(`Repository is larger than the ${Math.round(maxBytes / 1048576)} MB limit`);
          hash.update(chunk);
          yield chunk;
        }
      };
      try {
        await pipeline(Readable.fromWeb(res.body), counter, fs.createWriteStream(file, { mode: 0o600 }));
      } catch (err) {
        fs.rmSync(file, { force: true });
        throw err;
      }
      return { sha256: hash.digest('hex'), size };
    },
  };
}
