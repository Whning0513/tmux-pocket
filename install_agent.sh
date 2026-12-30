#!/usr/bin/env bash
# One-command installer & daemon setup for tmux-pocket server agent.
# Usage:
#   RELAY_URL="https://tmux-pocket-relay.<subdom>.workers.dev" ./install_agent.sh
# Optional env vars: NODE_ID, RELAY_TOKEN, E2E_PSK, DEFAULT_SESSION_CWD, http_proxy, https_proxy

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="$ROOT_DIR/.env"
WATCHDOG="$ROOT_DIR/agent_watchdog.sh"

echo "=== tmux-pocket v2.0 Agent Installer ==="

if ! command -v python3 >/dev/null 2>&1; then
  echo "[ERROR] python3 is required." >&2
  exit 1
fi
if ! command -v tmux >/dev/null 2>&1; then
  echo "[WARN] tmux not found in PATH. Install tmux before creating sessions." >&2
fi

if [[ -f "$ENV_FILE" ]]; then
  echo "[INFO] Found existing $ENV_FILE; loading defaults."
  set -a
  # shellcheck disable=SC1090
  source "$ENV_FILE"
  set +a
fi

if [[ -z "${RELAY_URL:-}" ]]; then
  read -r -p "Relay URL (e.g. https://tmux-pocket-relay.xxx.workers.dev): " RELAY_URL
fi
RELAY_URL="${RELAY_URL%/}"
if [[ -z "$RELAY_URL" ]]; then
  echo "[ERROR] RELAY_URL cannot be empty." >&2
  exit 1
fi

NODE_ID="${NODE_ID:-$(hostname -s 2>/dev/null || hostname)}"
if [[ -z "${RELAY_TOKEN:-}" ]]; then
  RELAY_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  echo "[INFO] Generated random RELAY_TOKEN (remember to set it via: wrangler secret put RELAY_TOKEN)"
fi
if [[ -z "${E2E_PSK:-}" ]]; then
  E2E_PSK="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  echo "[INFO] Generated random E2E_PSK"
fi
DEFAULT_SESSION_CWD="${DEFAULT_SESSION_CWD:-$HOME}"

cat > "$ENV_FILE" <<EOF
RELAY_URL="${RELAY_URL}"
NODE_ID="${NODE_ID}"
RELAY_TOKEN="${RELAY_TOKEN}"
E2E_PSK="${E2E_PSK}"
DEFAULT_SESSION_CWD="${DEFAULT_SESSION_CWD}"
MAX_UPTIME_SEC="${MAX_UPTIME_SEC:-7200}"
STALL_EXIT_SEC="${STALL_EXIT_SEC:-120}"
EOF

if [[ -n "${http_proxy:-}" ]]; then
  echo "http_proxy=\"${http_proxy}\"" >> "$ENV_FILE"
fi
if [[ -n "${https_proxy:-}" ]]; then
  echo "https_proxy=\"${https_proxy}\"" >> "$ENV_FILE"
fi
if [[ -n "${NOTIFY_WEBHOOK:-}" ]]; then
  echo "NOTIFY_WEBHOOK=\"${NOTIFY_WEBHOOK}\"" >> "$ENV_FILE"
fi

chmod 600 "$ENV_FILE"
chmod +x "$WATCHDOG" "$ROOT_DIR/agent/tmux_agent.py"

# Register user crontab (@reboot + every 5 min watchdog ensure)
if command -v crontab >/dev/null 2>&1; then
  CURRENT_CRON="$(crontab -l 2>/dev/null || true)"
  CLEAN_CRON="$(printf '%s\n' "$CURRENT_CRON" | grep -v "tmux-pocket/agent_watchdog.sh" || true)"
  {
    [[ -n "$CLEAN_CRON" ]] && printf '%s\n' "$CLEAN_CRON"
    echo "@reboot /usr/bin/env bash $WATCHDOG >/dev/null 2>&1 &"
    echo "*/5 * * * * /usr/bin/env bash $WATCHDOG >/dev/null 2>&1 &"
  } | crontab -
  echo "[OK] Registered user crontab (@reboot & */5 min self-healing)."
fi

# Start watchdog immediately in background
nohup setsid bash "$WATCHDOG" >/dev/null 2>&1 < /dev/null &
sleep 1

ONE_TAP_URL="$(python3 - "$RELAY_URL" "$NODE_ID" "$RELAY_TOKEN" "$E2E_PSK" <<'PY'
import sys, urllib.parse
relay, node, token, psk = sys.argv[1:5]
frag = urllib.parse.urlencode({"node": node, "token": token, "psk": psk})
print(f"{relay}/#{frag}")
PY
)"

echo ""
echo "========================================="
echo " tmux-pocket agent is running!"
echo " Log:  $ROOT_DIR/logs/agent.log"
echo " Node: $NODE_ID"
echo "========================================="
echo "One-Tap Provisioning URL (open in phone/desktop browser or paste into Android App):"
echo "$ONE_TAP_URL"
echo ""
