#!/usr/bin/env bash
# Persistent self-healing watchdog for tmux-pocket agent.
# - Singleton locked via flock (safe to invoke repeatedly from cron every 5 min)
# - Auto-restarts tmux_agent.py 1s after any exit or scheduled 2h recycle
# - Rotates agent.log when > 2MB so disk never fills

set -u
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LOG_DIR="$ROOT_DIR/logs"
LOCK_FILE="$LOG_DIR/watchdog.lock"
LOG_FILE="$LOG_DIR/agent.log"
mkdir -p "$LOG_DIR"

exec 9>"$LOCK_FILE"
if ! flock -n 9; then
  exit 0
fi

# Persist proxy env if present in caller shell and not yet in .env
if [[ -f "$ROOT_DIR/.env" ]]; then
  set -a
  # shellcheck disable=SC1091
  source "$ROOT_DIR/.env"
  set +a
fi

export CUDA_VISIBLE_DEVICES=""
export MAX_UPTIME_SEC="${MAX_UPTIME_SEC:-7200}"
export STALL_EXIT_SEC="${STALL_EXIT_SEC:-120}"

while true; do
  # Rotate log if > 2 MiB
  if [[ -f "$LOG_FILE" ]] && [[ $(stat -c%s "$LOG_FILE" 2>/dev/null || echo 0) -gt 2097152 ]]; then
    tail -n 200 "$LOG_FILE" > "$LOG_FILE.tmp" && mv "$LOG_FILE.tmp" "$LOG_FILE"
  fi
  echo "$(date -u '+%Y-%m-%d %H:%M:%S') [WATCHDOG] Launching tmux_agent.py (recycle every ${MAX_UPTIME_SEC}s)" >> "$LOG_FILE"
  python3 "$ROOT_DIR/agent/tmux_agent.py" >> "$LOG_FILE" 2>&1
  rc=$?
  echo "$(date -u '+%Y-%m-%d %H:%M:%S') [WATCHDOG] tmux_agent.py exited rc=$rc; restarting in 1s..." >> "$LOG_FILE"
  sleep 1
done
