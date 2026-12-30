#!/usr/bin/env python3
"""
tmux-pocket fallback public relay (single-file FastAPI server with stdlib HTTP fallback).

Usage (with FastAPI + Uvicorn):
  RELAY_TOKEN=my-secret python3 relay_fastapi.py --host 0.0.0.0 --port 8787
  # or:
  RELAY_TOKEN=my-secret uvicorn relay_fastapi:app --host 0.0.0.0 --port 8787

If fastapi/uvicorn are not installed, automatically falls back to Python 3 stdlib
ThreadingHTTPServer exposing the exact same REST API and PWA frontend.
"""

from __future__ import annotations

import argparse
import hmac
import json
import os
import threading
import time
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

VIEWER_TTL_SECONDS = 20.0
AGENT_ONLINE_THRESHOLD_SECONDS = 90.0
MAX_QUEUE_LEN = 64
ALLOWED_SESSIONS = ("0", "1", "2", "3", "4", "5", "6", "7")

MANIFEST_JSON = json.dumps(
    {
        "name": "tmux-pocket",
        "short_name": "tmux-pocket",
        "start_url": "/",
        "display": "standalone",
        "background_color": "#0d1117",
        "theme_color": "#0d1117",
        "icons": [
            {
                "src": "/icon.svg",
                "sizes": "any",
                "type": "image/svg+xml",
                "purpose": "any maskable",
            }
        ],
    }
)

SW_JS = (
    'self.addEventListener("install", () => self.skipWaiting());\n'
    'self.addEventListener("activate", (e) => e.waitUntil(self.clients.claim()));\n'
    'self.addEventListener("fetch", () => {});\n'
)

ICON_SVG = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <rect width="128" height="128" rx="28" fill="#0d1117"/>
  <rect x="14" y="14" width="100" height="100" rx="18" fill="#161b22" stroke="#58a6ff" stroke-width="6"/>
  <path d="M36 48 L56 64 L36 80" fill="none" stroke="#3fb950" stroke-width="8" stroke-linecap="round" stroke-linejoin="round"/>
  <line x1="64" y1="80" x2="92" y2="80" stroke="#58a6ff" stroke-width="8" stroke-linecap="round"/>
</svg>"""


def load_pwa_html() -> str:
    pwa_path = Path(__file__).resolve().parent / "pwa" / "index.html"
    if pwa_path.is_file():
        return pwa_path.read_text(encoding="utf-8")
    return "<!doctype html><html><body><h3>tmux-pocket relay running (pwa/index.html not found)</h3></body></html>"


def is_valid_session_name(s: Any) -> bool:
    return isinstance(s, str) and 0 < len(s) <= 64 and all(ord(c) >= 32 for c in s)


class RelayStore:
    """Thread-safe in-memory state store mirroring Cloudflare Durable Object PocketRelayDO."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._nodes: Dict[str, Dict[str, Any]] = {}

    def _get_node_unlocked(self, node_id: str) -> Dict[str, Any]:
        nid = (node_id or "default").strip() or "default"
        node = self._nodes.get(nid)
        if node is None:
            node = {
                "node_id": nid,
                "active_session": "0",
                "available_sessions": list(ALLOWED_SESSIONS),
                "viewer_online_until": 0.0,
                "v2_until": 0.0,
                "force_refresh_until": 0.0,
                "agent_last_seen": 0.0,
                "telemetry_enc": "",
                "telemetry_seq": 0,
                "acked_cmd_ids": [],
                "sessions": {
                    s: {"screen_enc": "", "updated_at": 0.0, "seq": 0}
                    for s in ALLOWED_SESSIONS
                },
                "cmd_queue": [],
            }
            self._nodes[nid] = node
        return node

    def agent_sync(self, node_id: str, body: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        now = time.time()
        with self._lock:
            node = self._get_node_unlocked(node_id)
            node["agent_last_seen"] = now

            avail = body.get("available_sessions")
            if isinstance(avail, list):
                clean_list = [str(x) for x in avail if is_valid_session_name(str(x))][:32]
                if clean_list:
                    node["available_sessions"] = clean_list
                    if node["active_session"] not in clean_list:
                        node["active_session"] = clean_list[0]

            now_ms = int(now * 1000)
            screens_enc = body.get("screens_enc")
            if isinstance(screens_enc, dict):
                for k, v in screens_enc.items():
                    ks = str(k)
                    if is_valid_session_name(ks) and isinstance(v, str) and len(v) > 0:
                        if ks not in node["sessions"]:
                            node["sessions"][ks] = {"screen_enc": "", "updated_at": 0.0, "seq": 0}
                        node["sessions"][ks]["screen_enc"] = v
                        node["sessions"][ks]["updated_at"] = now
                        node["sessions"][ks]["seq"] = max(node["sessions"][ks]["seq"] + 1, now_ms)

            sess = str(body.get("session", node["active_session"]))
            screen_enc = body.get("screen_enc")
            if is_valid_session_name(sess) and isinstance(screen_enc, str) and len(screen_enc) > 0:
                if sess not in node["sessions"]:
                    node["sessions"][sess] = {"screen_enc": "", "updated_at": 0.0, "seq": 0}
                entry = node["sessions"][sess]
                entry["screen_enc"] = screen_enc
                entry["updated_at"] = now
                entry["seq"] = max(entry["seq"] + 1, now_ms)

            telemetry_enc = body.get("telemetry_enc")
            if isinstance(telemetry_enc, str) and len(telemetry_enc) > 0:
                node["telemetry_enc"] = telemetry_enc
                node["telemetry_seq"] = max(int(node.get("telemetry_seq", 0)) + 1, now_ms)

            ack_ids = body.get("ack_cmd_ids")
            if isinstance(ack_ids, list):
                for cid in ack_ids:
                    cs = str(cid or "")
                    if cs and cs not in node["acked_cmd_ids"]:
                        node["acked_cmd_ids"].append(cs)
                if len(node["acked_cmd_ids"]) > 32:
                    node["acked_cmd_ids"] = node["acked_cmd_ids"][-32:]

            commands: List[Dict[str, Any]] = list(node["cmd_queue"])
            node["cmd_queue"].clear()
            viewer_online = now < node["viewer_online_until"]
            active_entry = node["sessions"].get(node["active_session"])
            need_screen = viewer_online and (not active_entry or not active_entry.get("screen_enc"))
            force_refresh = now < node.get("force_refresh_until", 0.0)
            if force_refresh and isinstance(screen_enc, str) and len(screen_enc) > 0 and sess == node["active_session"]:
                node["force_refresh_until"] = 0.0
            return 200, {
                "ok": True,
                "server_time": now,
                "viewer_online": viewer_online,
                "viewer_online_until": node["viewer_online_until"],
                "active_session": node["active_session"],
                "available_sessions": node["available_sessions"],
                "need_screen": need_screen,
                "force_refresh": force_refresh,
                "use_v2": now < node.get("v2_until", 0.0),
                "poll_interval": 1.0 if viewer_online else 10.0,
                "commands": commands,
            }

    def client_poll(self, node_id: str, body: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        now = time.time()
        with self._lock:
            node = self._get_node_unlocked(node_id)
            req_session = body.get("active_session")
            if is_valid_session_name(req_session):
                node["active_session"] = req_session
            if body.get("extend_viewer", True) is not False:
                node["viewer_online_until"] = now + VIEWER_TTL_SECONDS
                node["v2_until"] = (now + VIEWER_TTL_SECONDS) if body.get("supports_v2") is True else 0.0
            if body.get("force_refresh"):
                node["force_refresh_until"] = now + 8.0

            sess = node["sessions"].get(
                node["active_session"], {"screen_enc": "", "updated_at": 0.0, "seq": 0}
            )
            last_seen = node["agent_last_seen"]
            lag_ms = max(0.0, (now - last_seen) * 1000.0) if last_seen > 0 else 0.0
            known_nodes = []
            for n in self._nodes.values():
                if n["agent_last_seen"] > 0 or n["node_id"] == node["node_id"]:
                    n_lag = max(0.0, (now - n["agent_last_seen"]) * 1000.0) if n["agent_last_seen"] > 0 else 0.0
                    known_nodes.append(
                        {
                            "node_id": n["node_id"],
                            "agent_online": n["agent_last_seen"] > 0 and (now - n["agent_last_seen"]) < AGENT_ONLINE_THRESHOLD_SECONDS,
                            "agent_lag_ms": round(n_lag),
                        }
                    )

            last_seq = int(body.get("last_seq") or 0)
            last_tel_seq = int(body.get("last_telemetry_seq") or 0)
            screen_unchanged = (
                not body.get("force_refresh")
                and last_seq > 0
                and sess["seq"] > 0
                and sess["seq"] == last_seq
            )
            tel_seq = int(node.get("telemetry_seq") or 0)
            tel_unchanged = (
                not body.get("force_refresh")
                and last_tel_seq > 0
                and tel_seq > 0
                and tel_seq == last_tel_seq
            )

            resp: Dict[str, Any] = {
                "ok": True,
                "server_time": now,
                "node_id": node["node_id"],
                "active_session": node["active_session"],
                "available_sessions": node["available_sessions"],
                "viewer_online_until": node["viewer_online_until"],
                "agent_last_seen": last_seen,
                "agent_online": last_seen > 0 and (now - last_seen) < AGENT_ONLINE_THRESHOLD_SECONDS,
                "agent_lag_ms": round(lag_ms),
                "screen_enc": "" if screen_unchanged else sess["screen_enc"],
                "screen_unchanged": screen_unchanged,
                "screen_updated_at": sess["updated_at"],
                "screen_seq": sess["seq"],
                "telemetry_enc": "" if tel_unchanged else node["telemetry_enc"],
                "telemetry_seq": tel_seq,
                "telemetry_unchanged": tel_unchanged,
                "acked_cmd_ids": list(node["acked_cmd_ids"]),
                "known_nodes": known_nodes,
                "pending_cmds": len(node["cmd_queue"]),
            }
            if body.get("include_all"):
                resp["all_screens"] = {
                    k: {"screen_enc": e["screen_enc"], "seq": e["seq"]}
                    for k, e in node["sessions"].items()
                    if e.get("screen_enc")
                }
            return 200, resp

    def client_session(self, node_id: str, body: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        now = time.time()
        target = str(body.get("active_session", "0"))
        if not is_valid_session_name(target):
            return 400, {"ok": False, "error": "invalid session"}
        with self._lock:
            node = self._get_node_unlocked(node_id)
            node["active_session"] = target
            node["viewer_online_until"] = now + VIEWER_TTL_SECONDS
            sess = node["sessions"].get(target, {"screen_enc": "", "updated_at": 0.0, "seq": 0})
            return 200, {
                "ok": True,
                "active_session": node["active_session"],
                "available_sessions": node["available_sessions"],
                "viewer_online_until": node["viewer_online_until"],
                "screen_enc": sess["screen_enc"],
                "screen_seq": sess["seq"],
            }

    def client_command(self, node_id: str, body: Dict[str, Any]) -> Tuple[int, Dict[str, Any]]:
        now = time.time()
        with self._lock:
            node = self._get_node_unlocked(node_id)
            session = str(body.get("session", node["active_session"]))
            cmd_type = str(body.get("type", ""))
            payload_enc = str(body.get("payload_enc", ""))
            if not is_valid_session_name(session):
                return 400, {"ok": False, "error": "invalid session"}
            if cmd_type not in ("text", "key", "new_session") or not payload_enc:
                return 400, {"ok": False, "error": "invalid command payload"}

            node["viewer_online_until"] = now + VIEWER_TTL_SECONDS
            if len(node["cmd_queue"]) >= MAX_QUEUE_LEN:
                node["cmd_queue"].pop(0)
            cmd = {
                "id": str(uuid.uuid4()),
                "session": session,
                "type": cmd_type,
                "payload_enc": payload_enc,
                "created_at": now,
            }
            node["cmd_queue"].append(cmd)
            return 200, {
                "ok": True,
                "id": cmd["id"],
                "queue_length": len(node["cmd_queue"]),
            }


STORE = RelayStore()


def verify_bearer(auth_header: Optional[str]) -> bool:
    expected = os.environ.get("RELAY_TOKEN", "").strip()
    if not expected:
        return True
    if not auth_header or not auth_header.startswith("Bearer "):
        return False
    return hmac.compare_digest(auth_header[7:].strip(), expected)


# ---------------------------------------------------------------------------
# FastAPI App (active when fastapi is installed)
# ---------------------------------------------------------------------------
app = None
try:
    from fastapi import FastAPI, Header, Query, Request
    from fastapi.middleware.cors import CORSMiddleware
    from fastapi.responses import HTMLResponse, JSONResponse, Response

    app = FastAPI(title="tmux-pocket-relay")
    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["*"],
        allow_headers=["*"],
    )

    @app.get("/api/health")
    async def api_health() -> Dict[str, Any]:
        return {"ok": True, "service": "tmux-pocket-relay", "runtime": "fastapi"}

    @app.get("/", response_class=HTMLResponse)
    @app.get("/index.html", response_class=HTMLResponse)
    async def serve_pwa() -> HTMLResponse:
        return HTMLResponse(load_pwa_html(), headers={"Cache-Control": "no-cache"})

    @app.get("/manifest.webmanifest")
    async def serve_manifest() -> Response:
        return Response(MANIFEST_JSON, media_type="application/manifest+json")

    @app.get("/sw.js")
    async def serve_sw() -> Response:
        return Response(SW_JS, media_type="application/javascript")

    @app.get("/icon.svg")
    async def serve_icon() -> Response:
        return Response(ICON_SVG, media_type="image/svg+xml")

    @app.post("/api/agent/sync")
    async def api_agent_sync(
        request: Request,
        node_id: str = Query("default"),
        authorization: Optional[str] = Header(None),
    ) -> JSONResponse:
        if not verify_bearer(authorization):
            return JSONResponse({"ok": False, "error": "unauthorized"}, status_code=401)
        body = await request.json() if await request.body() else {}
        status, data = STORE.agent_sync(node_id, body)
        return JSONResponse(data, status_code=status)

    @app.post("/api/client/poll")
    async def api_client_poll(
        request: Request,
        node_id: str = Query("default"),
        authorization: Optional[str] = Header(None),
    ) -> JSONResponse:
        if not verify_bearer(authorization):
            return JSONResponse({"ok": False, "error": "unauthorized"}, status_code=401)
        body = await request.json() if await request.body() else {}
        status, data = STORE.client_poll(node_id, body)
        return JSONResponse(data, status_code=status)

    @app.post("/api/client/session")
    async def api_client_session(
        request: Request,
        node_id: str = Query("default"),
        authorization: Optional[str] = Header(None),
    ) -> JSONResponse:
        if not verify_bearer(authorization):
            return JSONResponse({"ok": False, "error": "unauthorized"}, status_code=401)
        body = await request.json() if await request.body() else {}
        status, data = STORE.client_session(node_id, body)
        return JSONResponse(data, status_code=status)

    @app.post("/api/client/command")
    async def api_client_command(
        request: Request,
        node_id: str = Query("default"),
        authorization: Optional[str] = Header(None),
    ) -> JSONResponse:
        if not verify_bearer(authorization):
            return JSONResponse({"ok": False, "error": "unauthorized"}, status_code=401)
        body = await request.json() if await request.body() else {}
        status, data = STORE.client_command(node_id, body)
        return JSONResponse(data, status_code=status)

except ImportError:
    app = None


# ---------------------------------------------------------------------------
# Zero-Dependency Stdlib Fallback HTTP Server
# ---------------------------------------------------------------------------
class StdlibRelayHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args: Any) -> None:
        if os.environ.get("RELAY_QUIET", "") != "1":
            super().log_message(fmt, *args)

    def _send_cors(self) -> None:
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, Authorization")

    def _send_json(self, status: int, payload: Dict[str, Any]) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self._send_cors()
        self.end_headers()
        self.wfile.write(raw)

    def _send_bytes(self, status: int, content_type: str, data: bytes) -> None:
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-cache")
        self._send_cors()
        self.end_headers()
        self.wfile.write(data)

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self._send_cors()
        self.end_headers()

    def do_GET(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path == "/api/health":
            self._send_json(200, {"ok": True, "service": "tmux-pocket-relay", "runtime": "stdlib-http"})
            return
        if parsed.path in ("/", "/index.html"):
            self._send_bytes(200, "text/html; charset=utf-8", load_pwa_html().encode("utf-8"))
            return
        if parsed.path == "/manifest.webmanifest":
            self._send_bytes(200, "application/manifest+json; charset=utf-8", MANIFEST_JSON.encode("utf-8"))
            return
        if parsed.path == "/sw.js":
            self._send_bytes(200, "application/javascript; charset=utf-8", SW_JS.encode("utf-8"))
            return
        if parsed.path == "/icon.svg":
            self._send_bytes(200, "image/svg+xml; charset=utf-8", ICON_SVG.encode("utf-8"))
            return
        self._send_json(404, {"ok": False, "error": "not found"})

    def do_POST(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        if not verify_bearer(self.headers.get("Authorization")):
            self._send_json(401, {"ok": False, "error": "unauthorized"})
            return

        qs = urllib.parse.parse_qs(parsed.query)
        node_id = (qs.get("node_id") or ["default"])[0]
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            body = json.loads(raw.decode("utf-8")) if raw else {}
        except json.JSONDecodeError:
            self._send_json(400, {"ok": False, "error": "invalid json"})
            return

        if parsed.path == "/api/agent/sync":
            status, data = STORE.agent_sync(node_id, body)
        elif parsed.path == "/api/client/poll":
            status, data = STORE.client_poll(node_id, body)
        elif parsed.path == "/api/client/session":
            status, data = STORE.client_session(node_id, body)
        elif parsed.path == "/api/client/command":
            status, data = STORE.client_command(node_id, body)
        else:
            status, data = 404, {"ok": False, "error": "not found"}
        self._send_json(status, data)


def run_server(host: str, port: int) -> None:
    if app is not None:
        try:
            import uvicorn

            print(f"[tmux-pocket] Starting FastAPI relay on http://{host}:{port}")
            uvicorn.run(app, host=host, port=port)
            return
        except ImportError:
            pass

    server = ThreadingHTTPServer((host, port), StdlibRelayHandler)
    print(f"[tmux-pocket] Starting stdlib fallback relay on http://{host}:{port}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


def main() -> None:
    parser = argparse.ArgumentParser(description="tmux-pocket fallback relay server")
    parser.add_argument("--host", default=os.environ.get("RELAY_HOST", "0.0.0.0"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("RELAY_PORT", "8787")))
    args = parser.parse_args()
    run_server(args.host, args.port)


if __name__ == "__main__":
    main()
