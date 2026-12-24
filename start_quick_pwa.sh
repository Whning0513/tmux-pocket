#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOG_DIR="$ROOT_DIR/logs"
ENV_FILE="$ROOT_DIR/.env"
mkdir -p "$LOG_DIR"

if [[ -f "$ENV_FILE" ]]; then
  # shellcheck disable=SC1090
  source "$ENV_FILE"
else
  RELAY_PORT=8787
  NODE_ID="$(hostname)"
  RELAY_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  E2E_PSK="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  cat > "$ENV_FILE" <<EOF
RELAY_PORT=$RELAY_PORT
NODE_ID=$NODE_ID
RELAY_TOKEN=$RELAY_TOKEN
E2E_PSK=$E2E_PSK
EOF
  chmod 600 "$ENV_FILE"
fi

# Stop any previous instances cleanly
pkill -f "$ROOT_DIR/relay/relay_fastapi.py" 2>/dev/null || true
pkill -f "$ROOT_DIR/agent/tmux_agent.py" 2>/dev/null || true
pkill -f "$ROOT_DIR/bin/cloudflared tunnel --url http://127.0.0.1:$RELAY_PORT" 2>/dev/null || true
sleep 0.5

# 1. Start local relay
nohup env CUDA_VISIBLE_DEVICES="" RELAY_TOKEN="$RELAY_TOKEN" \
  python3 "$ROOT_DIR/relay/relay_fastapi.py" --host 127.0.0.1 --port "$RELAY_PORT" \
  > "$LOG_DIR/relay.log" 2>&1 < /dev/null &

# 2. Start tmux agent pointing to local relay
nohup env CUDA_VISIBLE_DEVICES="" \
  RELAY_URL="http://127.0.0.1:$RELAY_PORT" \
  NODE_ID="$NODE_ID" \
  RELAY_TOKEN="$RELAY_TOKEN" \
  E2E_PSK="$E2E_PSK" \
  python3 "$ROOT_DIR/agent/tmux_agent.py" \
  > "$LOG_DIR/agent.log" 2>&1 < /dev/null &

# 3. Start Cloudflare Quick Tunnel (HTTPS public URL, no login required)
rm -f "$LOG_DIR/tunnel.log"
nohup env CUDA_VISIBLE_DEVICES="" \
  "$ROOT_DIR/bin/cloudflared" tunnel --no-autoupdate --url "http://127.0.0.1:$RELAY_PORT" \
  > "$LOG_DIR/tunnel.log" 2>&1 < /dev/null &

# Wait for public trycloudflare.com URL
PUBLIC_URL=""
for _ in $(seq 1 40); do
  PUBLIC_URL="$(grep -oE 'https://[a-zA-Z0-9-]+\.trycloudflare\.com' "$LOG_DIR/tunnel.log" 2>/dev/null | head -n 1 || true)"
  if [[ -n "$PUBLIC_URL" ]]; then
    break
  fi
  sleep 0.5
done

if [[ -z "$PUBLIC_URL" ]]; then
  echo "ERROR: cloudflared did not return a public URL within 20s" >&2
  tail -n 30 "$LOG_DIR/tunnel.log" >&2 || true
  exit 1
fi

echo "PUBLIC_URL=$PUBLIC_URL"
echo "NODE_ID=$NODE_ID"
echo "RELAY_TOKEN=$RELAY_TOKEN"
echo "E2E_PSK=$E2E_PSK"
echo "ONE_TAP_URL=${PUBLIC_URL}/#node=${NODE_ID}&token=${RELAY_TOKEN}&psk=${E2E_PSK}"
