#!/usr/bin/env python3
"""
tmux-pocket agent: zero-dependency Linux daemon for remote tmux monitoring & control.

Runs inside an intranet server without public IP, actively connecting outward to
a public tmux-pocket relay (Cloudflare Workers or relay_fastapi.py).
Uses only Python 3 standard library.

Environment variables:
  RELAY_URL    - Public relay base URL, e.g. https://tmux-pocket.example.workers.dev
  NODE_ID      - Logical node identifier, default: hostname
  RELAY_TOKEN  - Bearer token for relay authentication
  E2E_PSK      - Pre-shared key for end-to-end encryption (required)
  SESSIONS     - Comma-separated allowed tmux session names, default: 0,1,2,3
  CAPTURE_LINES- Number of scrollback lines to capture, default: 400
  ACTIVE_POLL  - Poll interval (seconds) when viewer is online, default: 0.8
  IDLE_POLL    - Heartbeat interval (seconds) when viewer is offline, default: 8.0
  HTTP_TIMEOUT - HTTP request timeout (seconds), default: 10
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import logging
import os
import re
import signal
import socket
import struct
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Dict, List, Optional, Tuple

# ---------------------------------------------------------------------------
# End-to-End Encryption (tmux-pocket-e2e-v1)
# Wire format: "v1:" + base64(version(1) || salt(16) || nonce(16) || ct || tag(32))
# Key derivation: PBKDF2-HMAC-SHA256(psk_utf8, salt, 100_000, 64) -> enc_key(32), mac_key(32)
# Stream keystream: HMAC-SHA256(enc_key, nonce || uint32_be(counter))
# Integrity (Encrypt-then-MAC): HMAC-SHA256(mac_key, version || salt || nonce || ct)
# ---------------------------------------------------------------------------

E2E_VERSION = 1
E2E_PREFIX = "v1:"
PBKDF2_ITERATIONS = 100_000
SALT_LEN = 16
NONCE_LEN = 16
TAG_LEN = 32

ALLOWED_KEYS = {
    "Enter",
    "Escape",
    "C-c",
    "C-d",
    "C-z",
    "C-l",
    "Up",
    "Down",
    "Left",
    "Right",
    "Tab",
    "BTab",
    "BSpace",
    "Space",
    "y",
    "n",
    "Y",
    "N",
}


class E2ECipher:
    """Interoperable E2E cipher using only Python standard library."""

    def __init__(self, psk: str, salt: Optional[bytes] = None) -> None:
        if not psk:
            raise ValueError("E2E_PSK must not be empty")
        self._psk_bytes = psk.encode("utf-8")
        self._send_salt = salt if salt is not None else os.urandom(SALT_LEN)
        if len(self._send_salt) != SALT_LEN:
            raise ValueError(f"salt must be {SALT_LEN} bytes")
        self._key_cache: Dict[bytes, Tuple[bytes, bytes]] = {}

    def _derive_keys(self, salt: bytes) -> Tuple[bytes, bytes]:
        cached = self._key_cache.get(salt)
        if cached is not None:
            return cached
        master = hashlib.pbkdf2_hmac(
            "sha256",
            self._psk_bytes,
            salt,
            PBKDF2_ITERATIONS,
            dklen=64,
        )
        pair = (master[:32], master[32:64])
        if len(self._key_cache) >= 32:
            # Keep memory bounded if many distinct peer salts are seen
            self._key_cache.pop(next(iter(self._key_cache)))
        self._key_cache[salt] = pair
        return pair

    @staticmethod
    def _xor_keystream(enc_key: bytes, nonce: bytes, data: bytes) -> bytes:
        n = len(data)
        if n == 0:
            return b""
        out = bytearray(n)
        counter = 0
        offset = 0
        while offset < n:
            block = hmac.new(
                enc_key,
                nonce + struct.pack(">I", counter),
                hashlib.sha256,
            ).digest()
            take = min(32, n - offset)
            for i in range(take):
                out[offset + i] = data[offset + i] ^ block[i]
            offset += take
            counter += 1
        return bytes(out)

    def encrypt_bytes(
        self,
        plaintext: bytes,
        salt: Optional[bytes] = None,
        nonce: Optional[bytes] = None,
    ) -> str:
        use_salt = salt if salt is not None else self._send_salt
        use_nonce = nonce if nonce is not None else os.urandom(NONCE_LEN)
        if len(use_salt) != SALT_LEN or len(use_nonce) != NONCE_LEN:
            raise ValueError("Invalid salt or nonce length")
        enc_key, mac_key = self._derive_keys(use_salt)
        ciphertext = self._xor_keystream(enc_key, use_nonce, plaintext)
        header_and_ct = bytes([E2E_VERSION]) + use_salt + use_nonce + ciphertext
        tag = hmac.new(mac_key, header_and_ct, hashlib.sha256).digest()
        return E2E_PREFIX + base64.b64encode(header_and_ct + tag).decode("ascii")

    def encrypt_text(
        self,
        text: str,
        salt: Optional[bytes] = None,
        nonce: Optional[bytes] = None,
    ) -> str:
        return self.encrypt_bytes(text.encode("utf-8"), salt=salt, nonce=nonce)

    def decrypt_bytes(self, token: str) -> bytes:
        if not isinstance(token, str) or not token.startswith(E2E_PREFIX):
            raise ValueError("Unsupported ciphertext prefix")
        raw = base64.b64decode(token[len(E2E_PREFIX) :], validate=True)
        min_len = 1 + SALT_LEN + NONCE_LEN + TAG_LEN
        if len(raw) < min_len:
            raise ValueError("Ciphertext too short")
        version = raw[0]
        if version != E2E_VERSION:
            raise ValueError(f"Unsupported E2E version: {version}")
        salt = raw[1 : 1 + SALT_LEN]
        nonce = raw[1 + SALT_LEN : 1 + SALT_LEN + NONCE_LEN]
        ciphertext = raw[1 + SALT_LEN + NONCE_LEN : -TAG_LEN]
        tag = raw[-TAG_LEN:]
        enc_key, mac_key = self._derive_keys(salt)
        expected_tag = hmac.new(mac_key, raw[:-TAG_LEN], hashlib.sha256).digest()
        if not hmac.compare_digest(tag, expected_tag):
            raise ValueError("Authentication failed (invalid PSK or tampered payload)")
        return self._xor_keystream(enc_key, nonce, ciphertext)

    def decrypt_text(self, token: str) -> str:
        return self.decrypt_bytes(token).decode("utf-8")


# ---------------------------------------------------------------------------
# tmux Operations
# ---------------------------------------------------------------------------


_ANSI_CSI_RE = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]")
_LONG_RULE_RE = re.compile(r"^([ \t]*)([─━═\-–—_=~]{10,})([ \t]*)$")
_INLINE_HLINE_RE = re.compile(r"([─━═\-–—_=~])\1{9,}")
_BADGE_ERROR_RE = re.compile(r"(CUDA out of memory|\bOOM\b|Traceback \(most recent call last\)|\bFATAL\b|RuntimeError:|Exception:|显存不足|失败退出)", re.IGNORECASE)
_BADGE_DONE_RE = re.compile(r"(ALL TESTS PASSED|全部完赛|已全部跑完|V2_BATCH_DONE|已推送到远端|completed with 'success')", re.IGNORECASE)


def query_gpu_stats() -> List[dict]:
    """Read-only nvidia-smi telemetry (never allocates GPU memory)."""
    try:
        proc = subprocess.run(
            [
                "nvidia-smi",
                "--query-gpu=index,name,memory.used,memory.total,utilization.gpu,temperature.gpu",
                "--format=csv,noheader,nounits",
            ],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=3,
            check=False,
        )
        if proc.returncode != 0:
            return []
        gpus = []
        for line in proc.stdout.splitlines():
            parts = [p.strip() for p in line.split(",")]
            if len(parts) < 6:
                continue
            try:
                gpus.append(
                    {
                        "index": int(parts[0]),
                        "name": parts[1],
                        "mem_used": int(float(parts[2])),
                        "mem_total": int(float(parts[3])),
                        "util": int(float(parts[4])),
                        "temp": int(float(parts[5])),
                    }
                )
            except ValueError:
                continue
        return gpus
    except Exception:
        return []


def _tmux_target(session: str) -> str:
    """Exact tmux session target (=name:) to avoid matching window index of another session."""
    return f"={session}:"


def list_tmux_sessions() -> List[str]:
    """Return currently running tmux session names in order."""
    try:
        proc = subprocess.run(
            ["tmux", "list-sessions", "-F", "#{session_name}"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=5,
            check=False,
        )
        if proc.returncode != 0:
            return []
        return [line.strip() for line in proc.stdout.splitlines() if line.strip()]
    except Exception:
        return []


def _strip_ansi(text: str) -> str:
    return _ANSI_CSI_RE.sub("", text)


def clean_pane_text(raw: str) -> str:
    """Normalize wide-terminal ANSI tmux captures for crisp mobile rendering."""
    out: List[str] = []
    blank_run = 0
    for line in raw.replace("\r\n", "\n").split("\n"):
        s = line.rstrip()
        plain = _strip_ansi(s).rstrip()
        if not plain:
            blank_run += 1
            if blank_run <= 2:
                out.append("")
            continue
        blank_run = 0
        m = _LONG_RULE_RE.match(plain)
        if m:
            out.append("──────────")
        else:
            out.append(_INLINE_HLINE_RE.sub(lambda mm: mm.group(1) * 10, s))
    # Trim leading/trailing empty lines
    while out and not out[0]:
        out.pop(0)
    while out and not out[-1]:
        out.pop()
    return "\n".join(out)


def capture_tmux_pane(session: str, lines: int = 400) -> str:
    """Capture ANSI-colored text from a tmux session pane with wrapped lines joined."""
    cmd = ["tmux", "capture-pane", "-p", "-J", "-e", "-t", _tmux_target(session), "-S", f"-{lines}"]
    try:
        proc = subprocess.run(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=5,
            check=False,
        )
    except FileNotFoundError:
        return "[错误: 服务器未安装 tmux]"
    except subprocess.TimeoutExpired:
        return f"[Session {session} 抓取超时]"
    except Exception as exc:
        return f"[Session {session} 抓取异常: {exc}]"

    if proc.returncode != 0:
        err = (proc.stderr or "").strip()
        if (
            "can't find session" in err.lower()
            or "no server running" in err.lower()
            or "can't find pane" in err.lower()
            or "failed to connect to server" in err.lower()
        ):
            return f"[Session {session} 未运行]"
        return f"[Session {session} 未运行]\n({err})" if err else f"[Session {session} 未运行]"
    return clean_pane_text(proc.stdout)


def send_tmux_command(session: str, cmd_type: str, payload: str) -> Tuple[bool, str]:
    """Send text or special key to a tmux session."""
    target = _tmux_target(session)
    try:
        if cmd_type == "text":
            if payload:
                p1 = subprocess.run(
                    ["tmux", "send-keys", "-t", target, "-l", "--", payload],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    timeout=5,
                    check=False,
                )
                if p1.returncode != 0:
                    return False, (p1.stderr or "").strip() or f"exit {p1.returncode}"
            p2 = subprocess.run(
                ["tmux", "send-keys", "-t", target, "Enter"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=5,
                check=False,
            )
            if p2.returncode != 0:
                return False, (p2.stderr or "").strip() or f"exit {p2.returncode}"
            return True, "ok"

        if cmd_type == "key":
            if payload == "y_enter":
                # Convenience combo: send literal 'y' then Enter
                ok, msg = send_tmux_command(session, "text", "y")
                return ok, msg
            if payload not in ALLOWED_KEYS:
                return False, f"disallowed key: {payload}"
            p = subprocess.run(
                ["tmux", "send-keys", "-t", target, payload],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=5,
                check=False,
            )
            if p.returncode != 0:
                return False, (p.stderr or "").strip() or f"exit {p.returncode}"
            return True, "ok"

        return False, f"unknown cmd_type: {cmd_type}"
    except FileNotFoundError:
        return False, "tmux not installed"
    except subprocess.TimeoutExpired:
        return False, "tmux send-keys timed out"
    except Exception as exc:
        return False, str(exc)


# ---------------------------------------------------------------------------
# Relay HTTP Client & Daemon Loop
# ---------------------------------------------------------------------------


class TmuxPocketAgent:
    def __init__(
        self,
        relay_url: str,
        node_id: str,
        relay_token: str,
        e2e_psk: str,
        sessions: Optional[List[str]] = None,
        capture_lines: int = 400,
        active_poll: float = 2.5,
        idle_poll: float = 8.0,
        http_timeout: float = 10.0,
    ) -> None:
        self.relay_url = relay_url.rstrip("/")
        self.node_id = node_id
        self.relay_token = relay_token
        self.cipher = E2ECipher(e2e_psk)
        self.sessions = sessions  # None or ["*"] means auto-discover all running tmux sessions
        self.capture_lines = capture_lines
        self.active_poll = active_poll
        self.idle_poll = idle_poll
        self.http_timeout = http_timeout

        discovered = self._current_sessions()
        self.active_session = discovered[0] if discovered else "0"
        self.viewer_online = False
        self._running = True
        self._consecutive_errors = 0
        self._last_hashes: Dict[str, str] = {}
        self._last_tail_hashes: Dict[str, str] = {}
        self._pending_acks: List[str] = []
        self._need_preload_all = True

    def _current_sessions(self) -> List[str]:
        base = ["0", "1", "2", "3", "4", "5", "6", "7"]
        if self.sessions and self.sessions != ["*"]:
            return list(self.sessions)
        live = list_tmux_sessions()
        merged = list(base)
        for s in live:
            if s not in merged:
                merged.append(s)
        return merged

    def _is_session_allowed(self, session: str) -> bool:
        if not session or len(session) > 64 or any(ord(c) < 32 for c in session):
            return False
        if self.sessions and self.sessions != ["*"]:
            return session in self.sessions
        return True

    def stop(self) -> None:
        self._running = False

    def _post_sync(self, body: dict) -> dict:
        qs = urllib.parse.urlencode({"node_id": self.node_id})
        url = f"{self.relay_url}/api/agent/sync?{qs}"
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        headers = {
            "Content-Type": "application/json",
            "User-Agent": "tmux-pocket-agent/1.0",
        }
        if self.relay_token:
            headers["Authorization"] = f"Bearer {self.relay_token}"
        req = urllib.request.Request(url, data=data, headers=headers, method="POST")
        with urllib.request.urlopen(req, timeout=self.http_timeout) as resp:
            raw = resp.read().decode("utf-8")
            return json.loads(raw)

    def _execute_commands(self, commands: List[dict]) -> int:
        executed = 0
        for item in commands:
            cmd_id = str(item.get("id", "?"))
            session = str(item.get("session", self.active_session))
            cmd_type = str(item.get("type", ""))
            payload_enc = item.get("payload_enc", "")

            if not self._is_session_allowed(session):
                logging.warning("Ignoring command %s for disallowed session %r", cmd_id, session)
                continue
            try:
                payload = self.cipher.decrypt_text(payload_enc)
            except Exception as exc:
                logging.error("Failed to decrypt command %s: %s", cmd_id, exc)
                continue

            ok, detail = send_tmux_command(session, cmd_type, payload)
            if ok:
                executed += 1
                if cmd_id and cmd_id != "?":
                    self._pending_acks.append(cmd_id)
                logging.info(
                    "Executed cmd=%s session=%s type=%s len=%d",
                    cmd_id,
                    session,
                    cmd_type,
                    len(payload),
                )
            else:
                logging.warning(
                    "Command failed cmd=%s session=%s type=%s err=%s",
                    cmd_id,
                    session,
                    cmd_type,
                    detail,
                )
        return executed

    def _scan_session_meta(self, available: List[str]) -> Dict[str, dict]:
        """Lightweight tail scan of live tmux sessions for non-active tab badges."""
        meta: Dict[str, dict] = {}
        live = set(list_tmux_sessions())
        for s in available:
            if s not in live:
                continue
            tail = capture_tmux_pane(s, lines=25)
            plain = _strip_ansi(tail)
            h = hashlib.sha256(plain.encode("utf-8")).hexdigest()[:12]
            status = "normal"
            if _BADGE_ERROR_RE.search(plain):
                status = "error"
            elif _BADGE_DONE_RE.search(plain):
                status = "done"
            meta[s] = {"hash": h, "status": status}
            self._last_tail_hashes[s] = h
        return meta

    def _capture_if_changed(self, session: str, force: bool = False) -> Optional[str]:
        screen_text = capture_tmux_pane(session, self.capture_lines)
        digest = hashlib.sha256(screen_text.encode("utf-8")).hexdigest()
        if not force and self._last_hashes.get(session) == digest:
            return None
        self._last_hashes[session] = digest
        return self.cipher.encrypt_text(screen_text)

    def sync_once(self, force_capture: bool = False) -> Tuple[bool, float, int]:
        """Perform one sync round with the relay.

        Returns (viewer_online, next_sleep_seconds, commands_executed).
        """
        available = self._current_sessions()
        body: dict = {
            "session": self.active_session,
            "available_sessions": available,
        }
        if self._pending_acks:
            body["ack_cmd_ids"] = list(self._pending_acks)
            self._pending_acks.clear()

        if self.viewer_online or force_capture:
            if self._need_preload_all:
                screens_enc: Dict[str, str] = {}
                live_set = set(list_tmux_sessions())
                targets = [s for s in available if s in live_set or s == self.active_session]
                for s in targets:
                    enc = self._capture_if_changed(s, force=True)
                    if enc:
                        screens_enc[s] = enc
                if screens_enc:
                    body["screens_enc"] = screens_enc
                self._need_preload_all = False
            else:
                enc = self._capture_if_changed(self.active_session, force=force_capture)
                if enc:
                    body["screen_enc"] = enc

            # E2E-encrypted telemetry (GPU stats + per-session badge hashes/status)
            gpus = query_gpu_stats()
            session_meta = self._scan_session_meta(available)
            body["telemetry_enc"] = self.cipher.encrypt_text(
                json.dumps({"gpus": gpus, "sessions": session_meta}, ensure_ascii=False)
            )

        resp = self._post_sync(body)
        new_active = str(resp.get("active_session", self.active_session))
        session_changed = self._is_session_allowed(new_active) and new_active != self.active_session
        if self._is_session_allowed(new_active):
            self.active_session = new_active

        need_refresh = bool(resp.get("need_screen", False)) or bool(resp.get("force_refresh", False))
        if need_refresh:
            self._last_hashes.pop(self.active_session, None)

        was_online = self.viewer_online
        self.viewer_online = bool(resp.get("viewer_online", False))
        if not self.viewer_online:
            self._need_preload_all = True
        commands = resp.get("commands") or []
        executed = self._execute_commands(commands)

        # If viewer just woke up, switched session, relay lost memory, or manual refresh requested
        if self.viewer_online and not was_online:
            self._need_preload_all = True
            return True, 0.05, executed
        if self.viewer_online and (session_changed or need_refresh):
            return True, 0.05, executed
        if executed > 0:
            # Force re-capture soon after command execution
            self._last_hashes.pop(self.active_session, None)
            return self.viewer_online, 0.5, executed

        if self.viewer_online:
            return True, self.active_poll, 0
        return False, self.idle_poll, 0

    def run_forever(self) -> None:
        logging.info(
            "tmux-pocket agent started | node_id=%s | relay=%s | sessions=%s",
            self.node_id,
            self.relay_url,
            ",".join(self._current_sessions()),
        )
        next_sleep = 0.0
        while self._running:
            if next_sleep > 0:
                deadline = time.monotonic() + next_sleep
                while self._running and time.monotonic() < deadline:
                    time.sleep(min(0.25, max(0.0, deadline - time.monotonic())))
                if not self._running:
                    break

            try:
                _, next_sleep, _ = self.sync_once()
                if self._consecutive_errors > 0:
                    logging.info("Reconnected to relay after %d error(s)", self._consecutive_errors)
                    self._consecutive_errors = 0
            except urllib.error.HTTPError as exc:
                self._consecutive_errors += 1
                backoff = min(30.0, 2.0 * min(self._consecutive_errors, 15))
                if exc.code == 401:
                    logging.error("Relay auth failed (HTTP 401): check RELAY_TOKEN")
                else:
                    logging.warning("Relay HTTP %d, retrying in %.1fs", exc.code, backoff)
                next_sleep = backoff
            except Exception as exc:
                self._consecutive_errors += 1
                backoff = min(30.0, 2.0 * min(self._consecutive_errors, 15))
                logging.warning("Relay unreachable (%s), retrying in %.1fs", exc, backoff)
                next_sleep = backoff

        logging.info("tmux-pocket agent stopped cleanly.")


def main() -> int:
    logging.basicConfig(
        level=os.environ.get("LOG_LEVEL", "INFO").upper(),
        format="%(asctime)s [%(levelname)s] %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    )

    relay_url = os.environ.get("RELAY_URL", "").strip()
    relay_token = os.environ.get("RELAY_TOKEN", "").strip()
    e2e_psk = os.environ.get("E2E_PSK", "").strip()
    node_id = os.environ.get("NODE_ID", "").strip() or socket.gethostname()
    raw_sessions = os.environ.get("SESSIONS", "*").strip()
    sessions = ["*"] if raw_sessions in ("", "*") else [s.strip() for s in raw_sessions.split(",") if s.strip()]
    capture_lines = int(os.environ.get("CAPTURE_LINES", "400"))
    active_poll = float(os.environ.get("ACTIVE_POLL", "2.5"))
    idle_poll = float(os.environ.get("IDLE_POLL", "8.0"))
    http_timeout = float(os.environ.get("HTTP_TIMEOUT", "10"))

    if not relay_url:
        logging.error("Missing required environment variable: RELAY_URL")
        return 2
    if not e2e_psk:
        logging.error("Missing required environment variable: E2E_PSK")
        return 2

    agent = TmuxPocketAgent(
        relay_url=relay_url,
        node_id=node_id,
        relay_token=relay_token,
        e2e_psk=e2e_psk,
        sessions=sessions,
        capture_lines=capture_lines,
        active_poll=active_poll,
        idle_poll=idle_poll,
        http_timeout=http_timeout,
    )

    def _handle_sig(signum: int, _frame: object) -> None:
        logging.info("Received signal %d, shutting down...", signum)
        agent.stop()

    signal.signal(signal.SIGINT, _handle_sig)
    signal.signal(signal.SIGTERM, _handle_sig)

    agent.run_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
