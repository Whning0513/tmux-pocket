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
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from typing import Dict, List, Optional, Tuple

# ---------------------------------------------------------------------------
# End-to-End Encryption (tmux-pocket-e2e-v1)
# Wire format: "v1:" + base64(version(1) || salt(16) || nonce(16) || ct || tag(32))
# Key derivation: PBKDF2-HMAC-SHA256(psk_utf8, salt, 100_000, 64) -> enc_key(32), mac_key(32)
# Stream keystream: HMAC-SHA256(enc_key, nonce || uint32_be(counter))
# Integrity (Encrypt-then-MAC): HMAC-SHA256(mac_key, version || salt || nonce || ct)
# ---------------------------------------------------------------------------

E2E_VERSION = 1
E2E_VERSION_ZLIB = 2
E2E_PREFIX = "v1:"
E2E_PREFIX_V2 = "v2:"
PBKDF2_ITERATIONS = 100_000
SALT_LEN = 16
NONCE_LEN = 16
TAG_LEN = 32
_SAFE_SESSION_NAME_RE = re.compile(r"^[A-Za-z0-9_.-]{1,32}$")

ALLOWED_KEYS = {
    "Enter",
    "Escape",
    "C-c",
    "C-d",
    "C-z",
    "C-l",
    "C-o",
    "C-u",
    "C-a",
    "C-e",
    "C-r",
    "M-m",
    "M-Enter",
    "Up",
    "Down",
    "Left",
    "Right",
    "PageUp",
    "PageDown",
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
        compress: bool = False,
    ) -> str:
        use_salt = salt if salt is not None else self._send_salt
        use_nonce = nonce if nonce is not None else os.urandom(NONCE_LEN)
        if len(use_salt) != SALT_LEN or len(use_nonce) != NONCE_LEN:
            raise ValueError("Invalid salt or nonce length")
        version = E2E_VERSION
        prefix = E2E_PREFIX
        payload = plaintext
        if compress and len(plaintext) >= 128:
            compressed = zlib.compress(plaintext, level=6)
            if len(compressed) < len(plaintext):
                version = E2E_VERSION_ZLIB
                prefix = E2E_PREFIX_V2
                payload = compressed
        enc_key, mac_key = self._derive_keys(use_salt)
        ciphertext = self._xor_keystream(enc_key, use_nonce, payload)
        header_and_ct = bytes([version]) + use_salt + use_nonce + ciphertext
        tag = hmac.new(mac_key, header_and_ct, hashlib.sha256).digest()
        return prefix + base64.b64encode(header_and_ct + tag).decode("ascii")

    def encrypt_text(
        self,
        text: str,
        salt: Optional[bytes] = None,
        nonce: Optional[bytes] = None,
        compress: bool = False,
    ) -> str:
        return self.encrypt_bytes(text.encode("utf-8"), salt=salt, nonce=nonce, compress=compress)

    def decrypt_bytes(self, token: str) -> bytes:
        if not isinstance(token, str):
            raise ValueError("Unsupported ciphertext type")
        if token.startswith(E2E_PREFIX_V2):
            expected_ver = E2E_VERSION_ZLIB
            b64_part = token[len(E2E_PREFIX_V2) :]
        elif token.startswith(E2E_PREFIX):
            expected_ver = E2E_VERSION
            b64_part = token[len(E2E_PREFIX) :]
        else:
            raise ValueError("Unsupported ciphertext prefix")
        raw = base64.b64decode(b64_part, validate=True)
        min_len = 1 + SALT_LEN + NONCE_LEN + TAG_LEN
        if len(raw) < min_len:
            raise ValueError("Ciphertext too short")
        version = raw[0]
        if version != expected_ver or version not in (E2E_VERSION, E2E_VERSION_ZLIB):
            raise ValueError(f"Unsupported E2E version: {version}")
        salt = raw[1 : 1 + SALT_LEN]
        nonce = raw[1 + SALT_LEN : 1 + SALT_LEN + NONCE_LEN]
        ciphertext = raw[1 + SALT_LEN + NONCE_LEN : -TAG_LEN]
        tag = raw[-TAG_LEN:]
        enc_key, mac_key = self._derive_keys(salt)
        expected_tag = hmac.new(mac_key, raw[:-TAG_LEN], hashlib.sha256).digest()
        if not hmac.compare_digest(tag, expected_tag):
            raise ValueError("Authentication failed (invalid PSK or tampered payload)")
        plain = self._xor_keystream(enc_key, nonce, ciphertext)
        if version == E2E_VERSION_ZLIB:
            return zlib.decompress(plain)
        return plain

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
_AGY_FOOTER_RE = re.compile(r"\?\s*for\s+shortcuts", re.IGNORECASE)
_AGY_RULE_RE = re.compile(r"^[─━═\-–—]{10,}$")
_AGY_PROMPT_RE = re.compile(r"^[>❯](?:\s.*)?$")
_AGY_BUSY_RE = re.compile(
    r"(esc\s+to\s+(?:interrupt|cancel)|ctrl\+c\s+to\s+cancel|Thinking\.\.\.|Working\.\.\.|Loading\.\.\.|Generating\.\.\.|[⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏]\s+\S)",
    re.IGNORECASE,
)
_AGY_NONZERO_BG_RE = re.compile(
    r"(/tasks\b|[1-9]\d*\s*(?:task\(s\)|tasks?\b|background\s+shells?|bg\s+shells?|shells?\b|hooks?\b|timers?\b|crons?\b|subagents?\b|agents?\b|jobs?\b))",
    re.IGNORECASE,
)
_AGY_ZERO_ONLY_RE = re.compile(
    r"^(?:[●•·]\s*)?0\s*(?:background\s+shells?|bg\s+shells?|shells?|tasks?|task\(s\)|hooks?|timers?|crons?)\s*$",
    re.IGNORECASE,
)
_AGY_BG_ITEM_RE = re.compile(
    r"(\bcron\b|\btimer\b|\bhook\b|\brunning\b|\bbackground\b|\bwatching\b|\bscheduled\b|\bshell\b|\bsubagent\b|\btask\b|^[●⏺◉•]\s*\[)",
    re.IGNORECASE,
)


def classify_session_status(plain_tail: str) -> str:
    """Classify a tmux pane tail into: 'idle_star' (AGY 大停), 'error', 'done', or 'normal'."""
    raw_lines = [ln.rstrip() for ln in plain_tail.replace("\r\n", "\n").splitlines()]
    while raw_lines and not raw_lines[-1].strip():
        raw_lines.pop()
    if not raw_lines:
        return "normal"

    bottom = raw_lines[-12:]
    footer_idx = -1
    for i in range(len(bottom) - 1, -1, -1):
        if _AGY_FOOTER_RE.search(bottom[i]):
            footer_idx = i
            break

    if footer_idx >= 0:
        footer_line = bottom[footer_idx]
        above_footer = "\n".join(bottom[max(0, footer_idx - 6) : footer_idx + 1])
        if _AGY_BUSY_RE.search(above_footer):
            return "normal"
        if _AGY_NONZERO_BG_RE.search(footer_line):
            return "normal"

        prompt_idx = -1
        for i in range(footer_idx - 1, -1, -1):
            st = bottom[i].strip()
            if _AGY_PROMPT_RE.match(st):
                prompt_idx = i
                break

        below_box_lines: List[str] = []
        if prompt_idx >= 0:
            scan_start = prompt_idx + 1
            if scan_start < footer_idx and _AGY_RULE_RE.match(bottom[scan_start].strip()):
                scan_start += 1
            for j in range(scan_start, footer_idx):
                st = bottom[j].strip()
                if not st or _AGY_RULE_RE.match(st):
                    continue
                below_box_lines.append(st)
        else:
            for j in range(max(0, footer_idx - 4), footer_idx):
                st = bottom[j].strip()
                if st and _AGY_BG_ITEM_RE.search(st):
                    below_box_lines.append(st)

        if below_box_lines:
            non_zero_below = [ln for ln in below_box_lines if not _AGY_ZERO_ONLY_RE.match(ln)]
            if non_zero_below:
                return "normal"

        if prompt_idx >= 0:
            return "idle_star"
        return "normal"

    if _BADGE_ERROR_RE.search(plain_tail):
        return "error"
    if _BADGE_DONE_RE.search(plain_tail):
        return "done"
    return "normal"


def query_gpu_stats() -> List[dict]:
    """Read-only nvidia-smi telemetry with per-GPU user memory ownership."""
    try:
        proc = subprocess.run(
            [
                "nvidia-smi",
                "--query-gpu=index,uuid,name,memory.used,memory.total,utilization.gpu,temperature.gpu",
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
        gpus: List[dict] = []
        uuid_to_gpu: Dict[str, dict] = {}
        for line in proc.stdout.splitlines():
            parts = [p.strip() for p in line.split(",")]
            if len(parts) < 7:
                continue
            try:
                item = {
                    "index": int(parts[0]),
                    "name": parts[2],
                    "mem_used": int(float(parts[3])),
                    "mem_total": int(float(parts[4])),
                    "util": int(float(parts[5])),
                    "temp": int(float(parts[6])),
                    "owners": [],
                }
                gpus.append(item)
                uuid_to_gpu[parts[1]] = item
            except ValueError:
                continue

        # Query compute processes to attribute GPU memory by Linux username
        if uuid_to_gpu:
            apps = subprocess.run(
                [
                    "nvidia-smi",
                    "--query-compute-apps=gpu_uuid,pid,used_memory",
                    "--format=csv,noheader,nounits",
                ],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=3,
                check=False,
            )
            if apps.returncode == 0:
                raw_apps: List[Tuple[str, str, int]] = []
                pids: List[str] = []
                for line in apps.stdout.splitlines():
                    parts = [p.strip() for p in line.split(",")]
                    if len(parts) < 3 or parts[0] not in uuid_to_gpu:
                        continue
                    try:
                        mem = int(float(parts[2]))
                    except ValueError:
                        mem = 0
                    raw_apps.append((parts[0], parts[1], mem))
                    pids.append(parts[1])

                pid_to_user: Dict[str, str] = {}
                if pids:
                    ps_proc = subprocess.run(
                        ["ps", "-o", "pid=,user=", "-p", ",".join(set(pids))],
                        stdout=subprocess.PIPE,
                        stderr=subprocess.PIPE,
                        text=True,
                        timeout=3,
                        check=False,
                    )
                    if ps_proc.returncode == 0:
                        for pline in ps_proc.stdout.splitlines():
                            pp = pline.strip().split(None, 1)
                            if len(pp) == 2:
                                pid_to_user[pp[0]] = pp[1]

                per_gpu_owners: Dict[str, Dict[str, int]] = {}
                for guuid, pid, mem in raw_apps:
                    user = pid_to_user.get(pid, f"pid:{pid}")
                    bucket = per_gpu_owners.setdefault(guuid, {})
                    bucket[user] = bucket.get(user, 0) + mem

                for guuid, bucket in per_gpu_owners.items():
                    sorted_owners = sorted(bucket.items(), key=lambda kv: -kv[1])
                    uuid_to_gpu[guuid]["owners"] = [
                        {"user": u, "mem_mib": m} for u, m in sorted_owners
                    ]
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
            if payload == "n_enter":
                ok, msg = send_tmux_command(session, "text", "n")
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

        if cmd_type == "new_session":
            name = (payload or "").strip()
            if not _SAFE_SESSION_NAME_RE.match(name):
                return False, f"invalid session name: {name!r}"
            chk = subprocess.run(
                ["tmux", "has-session", "-t", f"={name}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                timeout=5,
                check=False,
            )
            if chk.returncode == 0:
                return True, "already exists"
            default_cwd = os.environ.get("DEFAULT_SESSION_CWD", os.path.expanduser("~"))
            if not os.path.isdir(default_cwd):
                default_cwd = os.path.expanduser("~")
            p = subprocess.run(
                ["tmux", "new-session", "-d", "-s", name, "-c", default_cwd],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=5,
                check=False,
            )
            if p.returncode != 0:
                return False, (p.stderr or "").strip() or f"exit {p.returncode}"
            return True, "created"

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
        active_poll: float = 1.0,
        steady_poll: float = 1.0,
        idle_poll: float = 10.0,
        http_timeout: float = 15.0,
        max_uptime_sec: float = 7200.0,
        stall_exit_sec: float = 120.0,
        notify_webhook: str = "",
    ) -> None:
        self.relay_url = relay_url.rstrip("/")
        self.node_id = node_id
        self.relay_token = relay_token
        self.cipher = E2ECipher(e2e_psk)
        self.sessions = sessions  # None or ["*"] means auto-discover all running tmux sessions
        self.capture_lines = capture_lines
        self.active_poll = active_poll
        self.steady_poll = steady_poll
        self.idle_poll = idle_poll
        self.http_timeout = http_timeout
        self.max_uptime_sec = max_uptime_sec
        self.stall_exit_sec = stall_exit_sec
        self.notify_webhook = notify_webhook.strip()

        discovered = self._current_sessions()
        self.active_session = discovered[0] if discovered else "0"
        self.viewer_online = False
        self._use_v2 = False
        self._running = True
        self._consecutive_errors = 0
        self._last_hashes: Dict[str, str] = {}
        self._last_tail_hashes: Dict[str, str] = {}
        self._last_session_status: Dict[str, str] = {}
        self._pending_acks: List[str] = []
        self._preload_queue: List[str] = []
        self._need_preload_all = True
        self._start_mono = time.monotonic()
        self._last_ok_mono = self._start_mono
        self._last_change_mono = self._start_mono
        self._last_telemetry_mono = 0.0
        self._telemetry_lock = threading.Lock()
        self._latest_telemetry_json = ""
        self._latest_telemetry_seq = 0
        self._sent_telemetry_seq = 0
        self._telemetry_wake = threading.Event()
        self._telemetry_thread: Optional[threading.Thread] = None

    def _current_sessions(self) -> List[str]:
        base = ["0", "1", "2", "3", "4", "5", "6", "7"]
        if self.sessions and self.sessions != ["*"]:
            return list(self.sessions)
        live = list_tmux_sessions()
        merged = list(base)
        for s in live:
            if s not in merged:
                merged.append(s)
        # Sort numeric sessions cleanly in integer order, followed by named sessions
        nums = sorted([x for x in merged if x.isdigit()], key=lambda x: int(x))
        named = sorted([x for x in merged if not x.isdigit()])
        return nums + named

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

    def _emit_webhook(self, session: str, status: str) -> None:
        """Pluggable webhook hook for idle_star/error/done transitions (no-op unless NOTIFY_WEBHOOK is set)."""
        if not self.notify_webhook:
            return
        try:
            label = {
                "idle_star": "AGY 大停（无后台任务）",
                "error": "异常告警",
                "done": "任务完赛",
            }.get(status, status)
            body = json.dumps(
                {
                    "node_id": self.node_id,
                    "session": session,
                    "status": status,
                    "text": f"[tmux-pocket] {self.node_id} Session {session}: {label}",
                },
                ensure_ascii=False,
            ).encode("utf-8")
            req = urllib.request.Request(
                self.notify_webhook,
                data=body,
                headers={"Content-Type": "application/json", "User-Agent": "tmux-pocket-agent/2.0"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=5):
                pass
        except Exception as exc:
            logging.debug("Webhook notify failed: %s", exc)

    def _scan_session_meta(self, available: List[str]) -> Dict[str, dict]:
        """Lightweight tail scan of live tmux sessions for tab status badges (incl. AGY 大停)."""
        meta: Dict[str, dict] = {}
        live = set(list_tmux_sessions())
        for s in available:
            if s not in live:
                continue
            tail = capture_tmux_pane(s, lines=25)
            plain = _strip_ansi(tail)
            h = hashlib.sha256(plain.encode("utf-8")).hexdigest()[:12]
            status = classify_session_status(plain)
            prev_status = self._last_session_status.get(s)
            if prev_status is not None and status != prev_status and status in ("idle_star", "error", "done"):
                self._emit_webhook(s, status)
            self._last_session_status[s] = status
            meta[s] = {"hash": h, "status": status}
            self._last_tail_hashes[s] = h
        return meta

    def _refresh_telemetry_snapshot(self) -> None:
        """Compute GPU + session status telemetry off the hot sync path."""
        try:
            available = self._current_sessions()
            gpus = query_gpu_stats()
            session_meta = self._scan_session_meta(available)
            payload = json.dumps({"gpus": gpus, "sessions": session_meta}, ensure_ascii=False)
            with self._telemetry_lock:
                if payload != self._latest_telemetry_json or self._latest_telemetry_seq == 0:
                    self._latest_telemetry_json = payload
                    self._latest_telemetry_seq += 1
        except Exception as exc:
            logging.debug("Background telemetry refresh failed: %s", exc)

    def _telemetry_worker(self) -> None:
        while self._running:
            if self.viewer_online:
                self._refresh_telemetry_snapshot()
                self._telemetry_wake.wait(timeout=4.0)
                self._telemetry_wake.clear()
            else:
                self._telemetry_wake.wait(timeout=2.0)
                self._telemetry_wake.clear()

    def _ensure_telemetry_thread(self) -> None:
        if self._telemetry_thread is None or not self._telemetry_thread.is_alive():
            self._telemetry_thread = threading.Thread(
                target=self._telemetry_worker, name="telemetry-worker", daemon=True
            )
            self._telemetry_thread.start()

    def _capture_if_changed(self, session: str, force: bool = False) -> Optional[str]:
        screen_text = capture_tmux_pane(session, self.capture_lines)
        digest = hashlib.sha256(screen_text.encode("utf-8")).hexdigest()
        cache_key = f"{digest}:{'v2' if self._use_v2 else 'v1'}"
        if not force and self._last_hashes.get(session) == cache_key:
            return None
        self._last_hashes[session] = cache_key
        return self.cipher.encrypt_text(screen_text, compress=self._use_v2)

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

        now_mono = time.monotonic()
        content_changed = False
        if self.viewer_online or force_capture:
            if self._need_preload_all:
                live_set = set(list_tmux_sessions())
                self._preload_queue = [
                    s for s in available if s in live_set and s != self.active_session
                ]
                self._need_preload_all = False
                # Always push active session FIRST in a small, fast POST (<60KB)
                enc = self._capture_if_changed(self.active_session, force=True)
                if enc:
                    body["screen_enc"] = enc
                    content_changed = True
            else:
                enc = self._capture_if_changed(self.active_session, force=force_capture)
                if enc:
                    body["screen_enc"] = enc
                    content_changed = True
                # Trickle-preload 1 background session per tick to avoid 450KB single-POST timeouts
                if self._preload_queue and "screen_enc" not in body:
                    bg_sess = self._preload_queue.pop(0)
                    bg_enc = self._capture_if_changed(bg_sess, force=True)
                    if bg_enc:
                        body["screens_enc"] = {bg_sess: bg_enc}
                elif self._preload_queue:
                    bg_sess = self._preload_queue.pop(0)
                    bg_enc = self._capture_if_changed(bg_sess, force=True)
                    if bg_enc:
                        body["screens_enc"] = {bg_sess: bg_enc}

            # Attach latest background-computed GPU + session badge telemetry (0ms on hot path)
            with self._telemetry_lock:
                tel_seq = self._latest_telemetry_seq
                tel_json = self._latest_telemetry_json
            if tel_json and (tel_seq != self._sent_telemetry_seq or now_mono - self._last_telemetry_mono >= 20.0):
                self._sent_telemetry_seq = tel_seq
                self._last_telemetry_mono = now_mono
                body["telemetry_enc"] = self.cipher.encrypt_text(tel_json, compress=self._use_v2)

        if content_changed:
            self._last_change_mono = now_mono

        resp = self._post_sync(body)
        want_v2 = bool(resp.get("use_v2", False))
        if want_v2 != self._use_v2:
            self._use_v2 = want_v2
            self._last_hashes.clear()
        new_active = str(resp.get("active_session", self.active_session))
        session_changed = self._is_session_allowed(new_active) and new_active != self.active_session
        if self._is_session_allowed(new_active):
            self.active_session = new_active

        need_refresh = bool(resp.get("need_screen", False)) or bool(resp.get("force_refresh", False))
        if need_refresh:
            self._last_hashes.pop(self.active_session, None)
            self._last_change_mono = now_mono

        was_online = self.viewer_online
        self.viewer_online = bool(resp.get("viewer_online", False))
        if not self.viewer_online:
            self._need_preload_all = True
        commands = resp.get("commands") or []
        executed = self._execute_commands(commands)

        if self.viewer_online and not was_online:
            self._need_preload_all = True
            self._last_change_mono = now_mono
            self._telemetry_wake.set()
            return True, 0.05, executed
        if self.viewer_online and (session_changed or need_refresh):
            self._last_hashes.pop(self.active_session, None)
            self._last_change_mono = now_mono
            return True, 0.05, executed
        if executed > 0:
            self._last_hashes.pop(self.active_session, None)
            self._last_change_mono = now_mono
            return self.viewer_online, 0.15, executed

        if self.viewer_online:
            burst = (now_mono - self._last_change_mono) < 20.0
            return True, (self.active_poll if burst else self.steady_poll), 0
        return False, self.idle_poll, 0

    def run_forever(self) -> None:
        logging.info(
            "tmux-pocket agent started | node_id=%s | relay=%s | sessions=%s",
            self.node_id,
            self.relay_url,
            ",".join(self._current_sessions()),
        )
        self._ensure_telemetry_thread()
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
                self._last_ok_mono = time.monotonic()
                if self._consecutive_errors > 0:
                    logging.info("Reconnected to relay after %d error(s)", self._consecutive_errors)
                    self._consecutive_errors = 0
                if self.max_uptime_sec > 0 and not self._pending_acks:
                    uptime = time.monotonic() - self._start_mono
                    if uptime >= self.max_uptime_sec:
                        logging.info("Scheduled periodic recycle after %.0fs uptime", uptime)
                        break
            except urllib.error.HTTPError as exc:
                self._consecutive_errors += 1
                backoff = 0.5 if self._consecutive_errors == 1 else min(15.0, 2.0 * self._consecutive_errors)
                if exc.code == 401:
                    logging.error("Relay auth failed (HTTP 401): check RELAY_TOKEN")
                else:
                    logging.warning("Relay HTTP %d, retrying in %.1fs", exc.code, backoff)
                next_sleep = backoff
            except Exception as exc:
                self._consecutive_errors += 1
                backoff = 0.5 if self._consecutive_errors == 1 else min(15.0, 2.0 * self._consecutive_errors)
                logging.warning("Relay unreachable (%s), retrying in %.1fs", exc, backoff)
                next_sleep = backoff

            if self.stall_exit_sec > 0 and (time.monotonic() - self._last_ok_mono) >= self.stall_exit_sec:
                logging.error("No successful sync for %.0fs; exiting for clean watchdog restart", self.stall_exit_sec)
                break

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
    active_poll = float(os.environ.get("ACTIVE_POLL", "1.0"))
    steady_poll = float(os.environ.get("STEADY_POLL", "1.0"))
    idle_poll = float(os.environ.get("IDLE_POLL", "10.0"))
    http_timeout = float(os.environ.get("HTTP_TIMEOUT", "15"))
    max_uptime_sec = float(os.environ.get("MAX_UPTIME_SEC", "7200"))
    stall_exit_sec = float(os.environ.get("STALL_EXIT_SEC", "120"))
    notify_webhook = os.environ.get("NOTIFY_WEBHOOK", "").strip()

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
        steady_poll=steady_poll,
        idle_poll=idle_poll,
        http_timeout=http_timeout,
        max_uptime_sec=max_uptime_sec,
        stall_exit_sec=stall_exit_sec,
        notify_webhook=notify_webhook,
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
