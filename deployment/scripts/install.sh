#!/usr/bin/env bash
# PiPilot agent installer for Raspberry Pi OS (Bookworm, arm64).
#
# Safety properties:
#   * Never overwrites existing configuration: existing files are kept and the
#     new version is written next to them as *.pipilot-new for manual review.
#   * Never touches UniStick.Co, its PM2 setup, Cloudflare Tunnel or other containers.
#   * Refuses to install if the chosen port is already in use.
#   * Docker access and Tailscale Serve are explicit opt-ins.
#
# Usage: sudo ./install.sh [--with-docker] [--with-lan] [--tailscale-serve] [--port 7310] [--dry-run]
set -euo pipefail

PORT=7310
WITH_DOCKER=0
WITH_LAN=0
LAN_PORT=7843
TS_SERVE=0
TS_HTTPS_PORT=7443
DRY_RUN=0
SRC_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APP_DIR=/opt/pipilot
DATA_DIR=/var/lib/pipilot
LOG_DIR=/var/log/pipilot
CONF_DIR=/etc/pipilot
UNIT=/etc/systemd/system/pipilot-agent.service

while [[ $# -gt 0 ]]; do
  case "$1" in
    --with-docker) WITH_DOCKER=1 ;;
    --with-lan) WITH_LAN=1 ;;
    --tailscale-serve) TS_SERVE=1 ;;
    --port) PORT="$2"; shift ;;
    --dry-run) DRY_RUN=1 ;;
    -h|--help) sed -n '2,13p' "$0"; exit 0 ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

log()  { printf '\033[1;36m[pipilot]\033[0m %s\n' "$*"; }
warn() { printf '\033[1;33m[pipilot]\033[0m %s\n' "$*" >&2; }
die()  { printf '\033[1;31m[pipilot]\033[0m %s\n' "$*" >&2; exit 1; }
run()  { if [[ $DRY_RUN -eq 1 ]]; then echo "  (dry-run) $*"; else "$@"; fi; }

# Install a file only if absent; otherwise stage it as *.pipilot-new.
install_safe() { # src dst mode
  local src="$1" dst="$2" mode="$3"
  if [[ -e "$dst" ]]; then
    if cmp -s "$src" "$dst"; then log "unchanged: $dst"; return; fi
    warn "$dst exists and differs; writing ${dst}.pipilot-new for review (not overwriting)"
    run install -m "$mode" "$src" "${dst}.pipilot-new"
  else
    run install -m "$mode" "$src" "$dst"
    log "installed: $dst"
  fi
}

# ---------- Preflight ----------
[[ $EUID -eq 0 ]] || die "Run as root (sudo)."
[[ "$PORT" =~ ^[0-9]+$ ]] && (( PORT > 1024 && PORT < 65536 )) || die "Invalid port: $PORT"
command -v node >/dev/null || die "Node.js is not installed (need >= 22)."
NODE_MAJOR="$(node -p 'process.versions.node.split(".")[0]')"
(( NODE_MAJOR >= 22 )) || die "Node.js $NODE_MAJOR found; PiPilot requires Node.js >= 22."
command -v npm >/dev/null || die "npm is not installed."
command -v systemctl >/dev/null || die "systemd is required."
log "arch: $(uname -m), kernel: $(uname -r), node: $(node -v)"

# On an upgrade the running PiPilot agent itself holds the port: that is expected.
if ss -ltnH "sport = :$PORT" | grep -q . && ! systemctl is-active --quiet pipilot-agent; then
  die "Port $PORT is already in use. Choose another with --port (existing services are not touched)."
fi

MEM_AVAIL_MB=$(( $(awk '/MemAvailable/ {print $2}' /proc/meminfo) / 1024 ))
DISK_AVAIL_MB=$(( $(df --output=avail -k /opt | tail -1) / 1024 ))
log "available RAM: ${MEM_AVAIL_MB} MiB, free disk on /opt: ${DISK_AVAIL_MB} MiB"
(( MEM_AVAIL_MB > 400 )) || die "Less than 400 MiB RAM available; refusing to install alongside production services."
(( DISK_AVAIL_MB > 500 )) || die "Less than 500 MiB free disk."

# ---------- User & directories ----------
if ! id pipilot >/dev/null 2>&1; then
  run useradd --system --home-dir "$DATA_DIR" --shell /usr/sbin/nologin --user-group pipilot
  log "created system user pipilot"
fi
run install -d -o root -g root -m 0755 "$APP_DIR"
run install -d -o pipilot -g pipilot -m 0750 "$DATA_DIR" "$DATA_DIR/deployments" "$DATA_DIR/backups" "$LOG_DIR"
# Native app dirs must be traversable by DynamicUser services (read-only bind mounts).
run chmod 0751 "$DATA_DIR"
run install -d -o pipilot -g pipilot -m 0700 "$DATA_DIR/secrets"
run install -d -o root -g pipilot -m 0750 "$CONF_DIR"

# ---------- Application ----------
log "copying agent to $APP_DIR/agent"
run mkdir -p "$APP_DIR/agent"
if [[ $DRY_RUN -eq 0 ]]; then
  tar -C "$SRC_DIR/agent" --exclude=node_modules --exclude=tests -cf - . | tar -C "$APP_DIR/agent" -xf -
  cp -r "$SRC_DIR/docs" "$APP_DIR/" 2>/dev/null || true
  chown -R root:root "$APP_DIR"
  (cd "$APP_DIR/agent" && npm ci --omit=dev --no-audit --no-fund)
fi

# ---------- Configuration (never overwritten) ----------
TMP_CONF="$(mktemp)"
node -e "const c=require('$SRC_DIR/deployment/templates/config.example.json'); c.port=$PORT; process.stdout.write(JSON.stringify(c,null,2)+'\n')" > "$TMP_CONF"
install_safe "$TMP_CONF" "$CONF_DIR/config.json" 0640
rm -f "$TMP_CONF"
[[ $DRY_RUN -eq 1 ]] || chgrp pipilot "$CONF_DIR/config.json"
if [[ ! -e "$CONF_DIR/secrets.env" ]]; then
  run install -m 0600 -o root -g root /dev/null "$CONF_DIR/secrets.env"
  log "created empty $CONF_DIR/secrets.env (add PIPILOT_LLM_API_KEY later)"
fi

# ---------- systemd & polkit ----------
install_safe "$SRC_DIR/deployment/systemd/pipilot-agent.service" "$UNIT" 0644
install_safe "$SRC_DIR/deployment/templates/60-pipilot.rules" /etc/polkit-1/rules.d/60-pipilot.rules 0644

# Native deployments: the reviewed root helper + its oneshot template units. The agent
# can only start these units (polkit, pipilot-* names); it has no sudo rights at all.
run install -d -o root -g root -m 0755 /usr/local/lib/pipilot
run install -o root -g root -m 0755 "$SRC_DIR/deployment/scripts/pipilot-unit-helper" /usr/local/lib/pipilot/pipilot-unit-helper
run install -o root -g root -m 0755 "$SRC_DIR/deployment/scripts/pipilot-pair" /usr/local/bin/pipilot-pair
for t in install remove snapshot; do
  install_safe "$SRC_DIR/deployment/systemd/pipilot-unit-$t@.service" "/etc/systemd/system/pipilot-unit-$t@.service" 0644
done
run install -d -o pipilot -g pipilot -m 0755 "$DATA_DIR/native"

# Optional runtime dependencies (checked, never installed automatically).
command -v python3 >/dev/null || warn "python3 not found: the in-app terminal will be unavailable (it is off by default)."
command -v java >/dev/null || log "java not found: native Minecraft deployments will be refused until you install a JRE (Docker deployments are unaffected)."

if [[ $WITH_DOCKER -eq 1 ]]; then
  getent group docker >/dev/null || die "--with-docker given but no docker group exists."
  run install -d -m 0755 "$UNIT.d"
  TMP_DROP="$(mktemp)"
  printf '[Service]\nSupplementaryGroups=docker\n' > "$TMP_DROP"
  install_safe "$TMP_DROP" "$UNIT.d/10-docker.conf" 0644
  rm -f "$TMP_DROP"
  warn "Docker socket access granted to pipilot (root-equivalent). Existing containers stay protected by the PiPilot registry."
fi

# Same-network access: HTTPS with a self-signed certificate the app pins. Never reachable from non-local addresses.
if [[ $WITH_LAN -eq 1 ]]; then
  command -v openssl >/dev/null || die "--with-lan needs openssl."
  run install -d -o pipilot -g pipilot -m 0700 "$DATA_DIR/lan"
  if [[ ! -e "$DATA_DIR/lan/cert.pem" ]]; then
    run openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes -days 3650 -subj /CN=pipilot -keyout "$DATA_DIR/lan/key.pem" -out "$DATA_DIR/lan/cert.pem"
    run chown pipilot:pipilot "$DATA_DIR/lan/key.pem" "$DATA_DIR/lan/cert.pem"
    run chmod 0600 "$DATA_DIR/lan/key.pem"
  fi
  run install -d -m 0755 "$UNIT.d"
  TMP_LAN="$(mktemp)"
  printf '[Service]\nEnvironment=PIPILOT_LAN=1\n' > "$TMP_LAN"
  install_safe "$TMP_LAN" "$UNIT.d/20-lan.conf" 0644
  rm -f "$TMP_LAN"
  log "LAN access enabled on port $LAN_PORT. If a firewall is active, allow it from your local network only."
fi

run systemctl daemon-reload
run systemctl enable --now pipilot-agent.service
run systemctl restart pipilot-agent.service
sleep 2
if [[ $DRY_RUN -eq 0 ]]; then
  curl -fsS "http://127.0.0.1:$PORT/api/v1/health" && echo || die "Agent did not become healthy; check: journalctl -u pipilot-agent -n 100"
fi

# ---------- Tailscale Serve (tailnet-only HTTPS) ----------
if [[ $TS_SERVE -eq 1 ]]; then
  command -v tailscale >/dev/null || die "tailscale CLI not found."
  if tailscale serve status 2>/dev/null | grep -q ":$TS_HTTPS_PORT"; then
    warn "Tailscale Serve already uses port $TS_HTTPS_PORT; not changing it. Configure manually (see docs/INSTALLATION.md)."
  else
    run tailscale serve --bg --https="$TS_HTTPS_PORT" "http://127.0.0.1:$PORT"
    log "Tailscale Serve: https://$(tailscale status --json | node -e 'let s="";process.stdin.on("data",d=>s+=d).on("end",()=>console.log(JSON.parse(s).Self.DNSName.replace(/\.$/,"")))'):$TS_HTTPS_PORT"
  fi
else
  log "Next: expose privately with: sudo tailscale serve --bg --https=$TS_HTTPS_PORT http://127.0.0.1:$PORT"
fi

log "Pair your phone: sudo pipilot-pair owner"
