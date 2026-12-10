# Quick Deploy: GitHub → Pi → public link

Connect GitHub, pick a repository, approve with biometrics, and the Pi runs it and (optionally) opens a
**Cloudflare quick tunnel**: a public `https://<random>.trycloudflare.com` link that works from anywhere.

## One-time setup on the Pi (you do this; PiPilot never installs anything itself)

1. Install `cloudflared` (Raspberry Pi OS 64-bit):
   ```
   curl -L -o cloudflared.deb https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64.deb
   sudo dpkg -i cloudflared.deb
   cloudflared --version
   ```
   Quick tunnels need no Cloudflare account and do not touch your existing named tunnel for UniStick.Co.
2. Make sure `tar` and, for Node apps, `node`/`npm` are installed (`npm` is only needed for Node repositories).
3. Update the PiPilot agent so it has the new endpoints (INSTALLATION.md, "Upgrading"). The installer does not overwrite an
   existing unit file: copy the new `MemoryMax=1G`, `CPUQuota=200%` and `OOMPolicy=continue` lines from
   `pipilot-agent.service.pipilot-new` into the live unit, then `sudo systemctl daemon-reload && sudo systemctl restart pipilot-agent`.
   The old 300 MB cap is too small for deployed apps.
4. In the app: **Quick Deploy → GitHub**, paste a fine-grained personal access token with read-only *Contents* and *Metadata*
   permission. The agent validates it with GitHub, stores it in its secret store (mode 0600) and never returns it.
   Public repositories work without a token.

## What happens on a deploy

1. **Plan** (`POST /projects`): the agent resolves the branch to an exact commit SHA, downloads that commit's tarball
   (size-capped at 150 MB), unpacks it and inspects it. Nothing runs yet.
   * Node app: `package.json` with a `scripts.start` → `npm install --ignore-scripts --omit=dev`, then `npm start`.
   * Static site: `index.html` in the root, `dist`, `build`, `public` or `docs` → built-in read-only file server.
   * Anything else (including Dockerfile-only repos) is refused with a reason.
2. **Approval**: a `project.deploy` approval bound to the plan hash (repo, commit, tarball SHA-256, command, exposure).
   You approve it with the biometric-bound device key. The tarball is re-hashed at execution, so a changed download is refused.
3. **Execute**: install (Node only), start on a free loopback port, wait for HTTP health, then open the tunnel.
4. The app card shows the public link with Copy / Open / Close link, plus Start, Stop, Log and Remove.

## Safety properties

* The tunnel service can only point at a port PiPilot allocated to one of its own projects, bound to `127.0.0.1`.
  The management API cannot be exposed through it. The exec allowlist only accepts
  `cloudflared tunnel --no-autoupdate --url http://127.0.0.1:<port>`; no named tunnels, no other hosts.
* `npm install` runs with `--ignore-scripts`; lifecycle scripts in the repository never run. The plan lists the ones skipped.
* Project processes get a minimal environment (`PATH`, `PORT`, `HOST`, `NODE_ENV`, `HOME`). None of the agent's secrets or env vars.
* **Quick tunnels are public and unauthenticated**: anyone with the link can open the app. The URL is random and changes every
  time the tunnel restarts. Do not deploy anything private with a public link. Close the link when done.
* Cloudflare quick tunnels have no uptime guarantee and are meant for testing and demos.

## Limits and honest caveats

* Projects are child processes of the agent. If the agent restarts, they stop; the app shows them as *Stopped* with the reason
  and you press **Start**. Tunnel URLs are new after every restart.
* Max 8 projects. A redeploy of the same repository replaces the previous one.
* Build steps (`npm run build`) are not run. Commit the built output or give the repo a `start` script.
* The Node path is covered by unit tests of detection and the exec allowlist; the full `npm install` + `npm start` path and a
  real `cloudflared` have **not** been exercised (they need the Pi and were not run, by design).

## API

| Method | Path | Capability |
|---|---|---|
| GET | `/github/status` | deployments:read |
| PUT / DELETE | `/github/token` | settings:write |
| GET | `/github/repos` | deployments:read |
| GET / POST | `/projects` | read / deployments:approve |
| GET | `/projects/{id}`, `/projects/{id}/logs` | read |
| POST | `/projects/{id}/start`, `/stop`, `/cancel`, `/tunnel` | deployments:approve |
| DELETE | `/projects/{id}` | deployments:approve |
| GET | `/tunnels` | read |
| DELETE | `/tunnels/{id}` | deployments:approve |

WebSocket topics: `projects.update`, `tunnels.update`.
