# Installing the PiPilot agent on the Raspberry Pi

> PiPilot is installed **alongside** UniStick.Co and never modifies it. The installer
> never overwrites existing files: when a target exists it writes `*.pipilot-new` next to it.

## 1. Prerequisites

* Raspberry Pi 4 (8 GB) with Raspberry Pi OS Bookworm 64-bit (`uname -m` → `aarch64`).
* Node.js ≥ 22 (`node -v`). UniStick.Co already uses Node; check its version first and
  **do not replace the system Node** if UniStick depends on it. If it is older than 22,
  install Node 22 under `/opt/node22` and change `ExecStart` in the unit to that binary.
* Build tools are not needed on arm64: `better-sqlite3` downloads a prebuilt binary.
  If that fails (offline), install `build-essential python3` and re-run `npm ci`.
* Tailscale installed and logged in (`tailscale status`).
* At least 400 MiB available RAM and 500 MiB free disk (the installer checks).

## 2. Inspect first (read-only)

```bash
ss -ltnp                                 # ports in use — default PiPilot port is 7310
free -m; df -h /                         # capacity
sudo -u <unistick-user> pm2 ls           # UniStick processes (do not change them)
docker ps                                # existing containers (they stay protected)
tailscale serve status                   # make sure 7443 is free
```

## 3. Install

```bash
git clone <your repo> ~/pipilot-ai && cd ~/pipilot-ai
sudo ./deployment/scripts/install.sh --dry-run            # shows every action, changes nothing
sudo ./deployment/scripts/install.sh --with-docker        # real install (omit --with-docker to skip Docker access)
```

What it does:
1. Creates the system user `pipilot` (no shell, no home login).
2. Copies `agent/` to `/opt/pipilot/agent` (root-owned, read-only to the service) and runs `npm ci --omit=dev`.
3. Creates `/var/lib/pipilot` (DB, secrets, backups) and `/var/log/pipilot`, and an empty `/etc/pipilot/secrets.env` (0600).
4. Writes `/etc/pipilot/config.json` from `deployment/templates/config.example.json` **if absent**.
5. Installs `pipilot-agent.service` and the polkit rule `60-pipilot.rules` **if absent**.
6. Installs the native-deployment root helper `/usr/local/lib/pipilot/pipilot-unit-helper` and its oneshot
   template units `pipilot-unit-{install,remove,snapshot}@.service`. The agent can only *start* these
   (through polkit). It has no sudo rights.
7. Installs `/usr/local/bin/pipilot-pair` (creates pairing codes).
8. Checks for `python3` (needed by the optional terminal) and `java` (needed only for native Minecraft).
   It does **not** install packages.
9. `--with-docker`: adds a drop-in granting the `docker` group (root-equivalent; see SECURITY.md).
   `--tailscale-serve`: also runs the Tailscale Serve command from step 5. `--port N`: change the local port (default 7310).
10. Starts the service and checks `GET /api/v1/health` on 127.0.0.1.

## 4. Configure

Edit `/etc/pipilot/config.json` and `sudo systemctl restart pipilot-agent`.

* `files.roots` — the only directories the file manager can see. Paths under `/home`
  are read-only to the service (`ProtectHome=read-only`); to allow writes add a drop-in
  with `ReadWritePaths=/path`.
* `pm2` — to *observe* UniStick's PM2 processes set `"enabled": true` and
  `"home": "/home/<user>/.pm2"`, and give `pipilot` read access to that directory
  (`setfacl -R -m u:pipilot:rX /home/<user>/.pm2`). PM2 processes registered as
  `external` are observe-only.
* Invalid config makes the service exit with code 78 (no restart loop); see
  `journalctl -u pipilot-agent`.

## 5. Tailscale Serve (private HTTPS)

```bash
sudo tailscale serve --bg --https=7443 http://127.0.0.1:7310
tailscale serve status
```
The API is then at `https://<hostname>.<tailnet>.ts.net:7443`, reachable only from
devices on your tailnet. **Do not** use `tailscale funnel` and do not add a
Cloudflare Tunnel route for PiPilot. To remove: `sudo tailscale serve --https=7443 off`.

Recommended tailnet ACL: allow only your phone (tag or user) to reach `pi:7443`.

## 6. Install and pair the Android app

1. Install the APK on the phone (`adb install app-debug.apk`, or copy it and allow "install unknown apps").
   The phone must be on the same tailnet (Tailscale app signed in).
2. On the Pi: `sudo pipilot-pair owner` (or `operator` / `viewer`). It prints a code `XXXX-XXXX`
   (valid 10 minutes, single use).
3. In the app: onboarding → **Pair** → URL `https://<hostname>.<tailnet>.ts.net:7443` → **Test connection** →
   enter the code and a device name.
4. The app then asks to create its **approval key**: a P-256 key in the Android Keystore that only
   works after fingerprint/face/PIN. Its public half is registered with the Pi. Without it you can
   read and chat, but you cannot approve deployments, restores or restarts.

See [ANDROID.md](ANDROID.md).

## 7. Register services you want PiPilot to see

Nothing is controllable until registered. Existing services should be registered as
`external` (observe-only):

```bash
curl -X POST https://<pi>:7443/api/v1/services/registry -H "authorization: Bearer $TOKEN" \
  -H 'content-type: application/json' -d '{"kind":"pm2","ref":"unistick","owner":"external"}'
```

## 8. Uninstall

```bash
sudo systemctl disable --now pipilot-agent
sudo tailscale serve --https=7443 off
# remove PiPilot deployments first from the app (or: sudo systemctl disable --now 'pipilot-*.service'; docker rm -f $(docker ps -aq --filter label=ai.pipilot.managed=true))
sudo rm -rf /opt/pipilot /etc/systemd/system/pipilot-agent.service{,.d} /etc/systemd/system/pipilot-unit-{install,remove,snapshot}@.service   /etc/polkit-1/rules.d/60-pipilot.rules /usr/local/lib/pipilot /usr/local/bin/pipilot-pair
sudo systemctl daemon-reload
# Data (keep unless you are sure): /var/lib/pipilot /var/log/pipilot /etc/pipilot
```

## 9. AI provider (optional)

In the app: **Settings → AI assistant** (owner). Set an OpenAI-compatible base URL and model, then
paste the API key. The key is sent once to the Pi and stored in `/var/lib/pipilot/secrets/llm-api-key.secret`
(0600). Alternatively put `PIPILOT_LLM_API_KEY=...` in `/etc/pipilot/secrets.env` and restart the agent.
Never put the key in `config.json`.

## Same Wi-Fi / local network access (optional)

By default the phone reaches the Pi only through Tailscale. To also reach it directly on your home network:

```bash
sudo ./deployment/scripts/install.sh --with-lan
```

This creates a self-signed certificate in `/var/lib/pipilot/lan/` and starts a second, HTTPS-only listener on port 7843
that drops any peer without a private address. The main listener stays on `127.0.0.1`. Do not forward this port on your router.
If a firewall is active, allow it from your subnet, e.g. `sudo ufw allow from 192.168.1.0/24 to any port 7843 proto tcp`.

Then open the app once while it can reach the Pi the normal way (Tailscale). It learns the LAN address and certificate
fingerprint over that trusted connection (Settings → Connection → *Local network*). From then on it uses whichever route
works, with Tailscale on or off. First-time pairing still needs Tailscale. If the Pi's IP changes while Tailscale is off,
connect once through Tailscale so the app learns the new one (a DHCP reservation on the router avoids this).

## 10. Upgrading

```bash
cd ~/pipilot-ai && git pull
sudo ./deployment/scripts/install.sh --dry-run    # review
sudo ./deployment/scripts/install.sh              # copies the new agent, keeps config/data; existing unit files get *.pipilot-new
sudo systemctl restart pipilot-agent              # migrations run automatically at start
```
Compare any `*.pipilot-new` file with the live one and merge by hand.

## 11. First-run verification checklist

None of these change existing services.

1. `systemctl status pipilot-agent` is active. `curl -s http://127.0.0.1:7310/api/v1/health` returns `"status":"ok"`.
2. `ss -ltnp | grep 7310` shows `127.0.0.1:7310` only, not `0.0.0.0`.
3. From a machine **outside** the tailnet, `https://<pi-public-hostname>:7443` is unreachable. No Funnel: `tailscale funnel status` is empty.
4. UniStick.Co is unchanged: `pm2 ls` (as its user), `systemctl status cloudflared`, `docker ps`. The same processes and uptime as before installation.
5. App: the dashboard shows the board as `Raspberry Pi 4 Model B…`, temperature, and charts that move every 2 s.
6. App → Security: create the approval key (biometric prompt appears).
7. App → Backups → New backup → `database` → completes. Verify → ok.
8. Request a restore of that backup, then **Reject** it with your fingerprint. The audit log shows the signed rejection.
9. Optional: Settings → AI assistant → set provider and key, ask "How hot is the Pi?". The answer quotes the real temperature.
10. Optional, low risk: deploy `nginx-static` (Docker) on a free port with `localhost` exposure, approve, check the health result,
    then roll it back from the app.
