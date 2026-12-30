#!/usr/bin/env python3
"""
Local end-to-end verification suite for tmux-pocket:
  1. Verifies Python E2ECipher against the shared cross-platform golden vector.
  2. Runs Node.js Web Crypto interop test (Python <-> PWA JS bidirectional encrypt/decrypt).
  3. Starts relay/relay_fastapi.py on a local port and verifies:
     - Bearer authentication (401 without token, 200 with token)
     - PWA static assets (/, /manifest.webmanifest, /sw.js, /icon.svg)
     - Adaptive viewer_online polling (8.0s idle -> 0.8s active when client polls)
     - Session switching (0 -> 2)
     - E2E encrypted command queue -> tmux_agent.py execution -> encrypted screen capture
     - Missing tmux session returns friendly "[Session X 未运行]" message
"""

from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "agent"))

from tmux_agent import E2ECipher, TmuxPocketAgent, capture_tmux_pane, classify_session_status  # noqa: E402

GOLDEN_PSK = "pocket-secret-密钥-2026!"
GOLDEN_PLAINTEXT = "你好 tmux-pocket! ⏺ Loss=0.1234\nLine 2"
GOLDEN_TOKEN = (
    "v1:AQECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gGG6CbcXGqJZfaIRyiWst"
    "+KHwWat+uoOVji4g/xAW84GU56vDtTvaRZ/GMKgPrGm8YcTKEkRYqJHqwmxVRkQkUmYIHwqfzZLXkRU="
)


def pick_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def http_json(url: str, body: dict | None = None, token: str | None = None) -> tuple[int, dict]:
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = f"Bearer {token}"
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method="POST" if data is not None else "GET")
    try:
        with urllib.request.urlopen(req, timeout=5) as resp:
            return resp.status, json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read().decode("utf-8"))


def test_python_and_js_crypto() -> None:
    salt = bytes(range(1, 17))
    nonce = bytes(range(17, 33))
    cipher = E2ECipher(GOLDEN_PSK, salt=salt)
    assert cipher.encrypt_text(GOLDEN_PLAINTEXT, salt=salt, nonce=nonce) == GOLDEN_TOKEN
    assert cipher.decrypt_text(GOLDEN_TOKEN) == GOLDEN_PLAINTEXT

    # Wrong PSK must fail
    bad = E2ECipher("wrong-psk")
    try:
        bad.decrypt_text(GOLDEN_TOKEN)
        raise AssertionError("Expected decryption failure with wrong PSK")
    except ValueError:
        pass

    # Run Node.js Web Crypto interop test and decrypt a fresh JS-encrypted token in Python
    proc = subprocess.run(
        ["node", str(ROOT / "tests" / "test_web_crypto_interop.mjs"), "--emit-token"],
        capture_output=True,
        text=True,
        check=True,
    )
    js_token = proc.stdout.strip()
    assert js_token.startswith("v1:")
    assert cipher.decrypt_text(js_token) == GOLDEN_PLAINTEXT

    # Verify v2: zlib compression shrinks repetitive terminal output & decrypts in both Python and Web Crypto
    large_screen = (
        "\x1b[32m[epoch 12/50]\x1b[0m loss=0.1421 acc=0.9412 lr=3e-5 throughput=182.4 tok/s\n"
    ) * 40
    v1_tok = cipher.encrypt_text(large_screen, compress=False)
    v2_tok = cipher.encrypt_text(large_screen, compress=True)
    assert v2_tok.startswith("v2:"), f"Expected v2: prefix, got {v2_tok[:12]}"
    assert len(v2_tok) * 3 < len(v1_tok), f"Expected >3x compression, v1={len(v1_tok)} v2={len(v2_tok)}"
    assert cipher.decrypt_text(v2_tok) == large_screen

    v2_proc = subprocess.run(
        ["node", str(ROOT / "tests" / "test_web_crypto_interop.mjs"), "--decrypt-token", v2_tok],
        capture_output=True,
        text=True,
        check=True,
    )
    assert v2_proc.stdout == large_screen, "Web Crypto failed to decrypt Python v2: zlib token"
    print(
        f"[PASS] Python <-> Web Crypto bidirectional E2E v1 & v2(zlib) verified "
        f"({len(v1_tok)}B -> {len(v2_tok)}B)."
    )


def test_agy_idle_star_classifier() -> None:
    # 1. Pure AGY 大停 (even if report mentions ImportError -> must NOT be red error!)
    agy_stalled = "\n".join([
        "  • 0/191 contributes 来自超时/崩溃/ImportError",
        "──────────────────────────────",
        ">",
        "──────────────────────────────",
        "? for shortcuts                                         auto · Gemini Neon · high",
    ])
    assert classify_session_status(agy_stalled) == "idle_star"

    # 2. AGY with explicit 0 background shells -> still 大停
    agy_zero_bg = "\n".join([
        "  Done.",
        "──────────────────────────────",
        ">",
        "──────────────────────────────",
        "  0 background shells",
        "? for shortcuts                                         auto · Gemini Neon · high · 0 task(s)",
    ])
    assert classify_session_status(agy_zero_bg) == "idle_star"

    # 3. AGY with cron/timer below input box & 1 task(s) -> NOT 大停
    agy_cron = "\n".join([
        "  等待下轮巡检",
        "──────────────────────────────",
        ">",
        "──────────────────────────────",
        "  ● [15:32:39] cron (every hour) running",
        "──────────────────────────────",
        "? for shortcuts                    auto · Gemini Carbon · high · 1 task(s) · /tasks",
    ])
    assert classify_session_status(agy_cron) == "normal"

    # 4. AGY actively loading/streaming -> NOT 大停
    agy_busy = "\n".join([
        "⣯ Loading...",
        "──────────────────────────────",
        ">",
        "──────────────────────────────",
        "esc to cancel                                           auto · Gemini Carbon · high",
    ])
    assert classify_session_status(agy_busy) == "normal"

    # 5. Non-AGY raw terminal OOM -> error
    assert classify_session_status("RuntimeError: CUDA out of memory") == "error"
    print("[PASS] AGY idle_star (大停) classifier verified across all 5 cases.")


def test_relay_and_agent_integration() -> None:
    port = pick_free_port()
    base_url = f"http://127.0.0.1:{port}"
    relay_token = "test-bearer-token-9981"
    node_id = "test-gpu-node"
    env = os.environ.copy()
    env["RELAY_TOKEN"] = relay_token
    env["RELAY_QUIET"] = "1"

    relay_proc = subprocess.Popen(
        [sys.executable, str(ROOT / "relay" / "relay_fastapi.py"), "--host", "127.0.0.1", "--port", str(port)],
        env=env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    try:
        # Wait for relay health
        for _ in range(40):
            try:
                status, data = http_json(f"{base_url}/api/health")
                if status == 200 and data.get("ok"):
                    break
            except Exception:
                time.sleep(0.1)
        else:
            raise RuntimeError("Relay failed to start in time")

        # 1. Verify PWA static endpoints
        with urllib.request.urlopen(f"{base_url}/", timeout=5) as resp:
            html = resp.read().decode("utf-8")
            assert resp.status == 200 and "tmux-pocket" in html and "复制最新回复" in html
        with urllib.request.urlopen(f"{base_url}/manifest.webmanifest", timeout=5) as resp:
            assert resp.status == 200 and "tmux-pocket" in resp.read().decode("utf-8")

        # 2. Verify Bearer auth enforcement
        code, _ = http_json(f"{base_url}/api/client/poll?node_id={node_id}", {"active_session": "0"}, token="wrong")
        assert code == 401, f"Expected 401 for wrong token, got {code}"

        # 3. Agent sync when no viewer is online -> idle 8.0s interval
        agent = TmuxPocketAgent(
            relay_url=base_url,
            node_id=node_id,
            relay_token=relay_token,
            e2e_psk=GOLDEN_PSK,
            sessions=["0", "1", "2", "3"],
        )
        viewer_online, next_sleep, executed = agent.sync_once()
        assert viewer_online is False and next_sleep == 10.0 and executed == 0

        # 4. Phone client opens app -> viewer_online_until = now + 15s
        code, poll_data = http_json(
            f"{base_url}/api/client/poll?node_id={node_id}",
            {"active_session": "0", "extend_viewer": True},
            token=relay_token,
        )
        assert code == 200 and poll_data["agent_online"] is True

        # Agent wakes up on next sync -> immediate fast push, then 0.8s active polling
        viewer_online, next_sleep, _ = agent.sync_once()
        assert viewer_online is True and next_sleep == 0.05

        viewer_online, next_sleep, _ = agent.sync_once()
        assert viewer_online is True and next_sleep == 1.0

        # 5. Phone client polls with supports_v2=True -> verifies v1/v2 decryption & negotiation
        client_cipher = E2ECipher(GOLDEN_PSK)
        code, poll_data = http_json(
            f"{base_url}/api/client/poll?node_id={node_id}",
            {"active_session": "0", "extend_viewer": True, "supports_v2": True},
            token=relay_token,
        )
        assert code == 200 and (
            poll_data["screen_enc"].startswith("v1:") or poll_data["screen_enc"].startswith("v2:")
        )
        plain_screen = client_cipher.decrypt_text(poll_data["screen_enc"])
        assert isinstance(plain_screen, str) and len(plain_screen) > 0

        # Agent picks up use_v2=True on next sync
        viewer_online, _, _ = agent.sync_once(force_capture=True)
        assert viewer_online is True and agent._use_v2 is True

        # 5b. Conditional delta poll with matching last_seq -> screen_unchanged=True & empty screen_enc
        code, fresh_poll = http_json(
            f"{base_url}/api/client/poll?node_id={node_id}",
            {"active_session": "0", "extend_viewer": True, "supports_v2": True},
            token=relay_token,
        )
        assert code == 200 and fresh_poll["screen_seq"] > 0
        code, delta_poll = http_json(
            f"{base_url}/api/client/poll?node_id={node_id}",
            {
                "active_session": "0",
                "extend_viewer": True,
                "supports_v2": True,
                "last_seq": fresh_poll["screen_seq"],
            },
            token=relay_token,
        )
        assert code == 200 and delta_poll["screen_unchanged"] is True and delta_poll["screen_enc"] == ""

        # 6. Switch session to "3" (or test non-existent session friendly message)
        missing_msg = capture_tmux_pane("__nonexistent_tmux_pocket_session__")
        assert "未运行" in missing_msg, f"Unexpected missing session output: {missing_msg!r}"

        code, sess_data = http_json(
            f"{base_url}/api/client/session?node_id={node_id}",
            {"active_session": "3"},
            token=relay_token,
        )
        assert code == 200 and sess_data["active_session"] == "3"

        # 7. Enqueue an encrypted key command and a new_session command (invalid name rejected safely)
        enc_cmd = client_cipher.encrypt_text("Enter")
        code, cmd_resp = http_json(
            f"{base_url}/api/client/command?node_id={node_id}",
            {"session": "3", "type": "key", "payload_enc": enc_cmd},
            token=relay_token,
        )
        assert code == 200 and cmd_resp["queue_length"] == 1

        enc_bad_sess = client_cipher.encrypt_text("bad session name!")
        code, ns_resp = http_json(
            f"{base_url}/api/client/command?node_id={node_id}",
            {"session": "3", "type": "new_session", "payload_enc": enc_bad_sess},
            token=relay_token,
        )
        assert code == 200 and ns_resp["queue_length"] == 2

        # Agent sync drains command queue (must not crash on missing session or invalid new_session name)
        viewer_online, _, _ = agent.sync_once()
        assert viewer_online is True and agent.active_session == "3"

        code, poll_after = http_json(
            f"{base_url}/api/client/poll?node_id={node_id}",
            {"active_session": "3", "extend_viewer": True},
            token=relay_token,
        )
        assert code == 200 and poll_after["pending_cmds"] == 0

        print("[PASS] Relay + PWA + Auth + Adaptive Polling + tmux_agent integration verified.")
    finally:
        relay_proc.terminate()
        try:
            relay_proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            relay_proc.kill()


if __name__ == "__main__":
    test_python_and_js_crypto()
    test_agy_idle_star_classifier()
    test_relay_and_agent_integration()
    print("[ALL TESTS PASSED]")
