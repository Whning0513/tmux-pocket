import PWA_HTML from "../pwa/index.html";

const VIEWER_TTL_SECONDS = 20;
const AGENT_ONLINE_THRESHOLD_SECONDS = 90;
const MAX_QUEUE_LEN = 64;

const MANIFEST_JSON = JSON.stringify({
  name: "tmux-pocket",
  short_name: "tmux-pocket",
  start_url: "/",
  display: "standalone",
  background_color: "#0d1117",
  theme_color: "#0d1117",
  icons: [
    {
      src: "/icon.svg",
      sizes: "any",
      type: "image/svg+xml",
      purpose: "any maskable",
    },
  ],
});

const SW_JS = `self.addEventListener("install", () => self.skipWaiting());
self.addEventListener("activate", (e) => e.waitUntil(self.clients.claim()));
self.addEventListener("fetch", () => {});
`;

const ICON_SVG = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 128 128">
  <rect width="128" height="128" rx="28" fill="#0d1117"/>
  <rect x="14" y="14" width="100" height="100" rx="18" fill="#161b22" stroke="#58a6ff" stroke-width="6"/>
  <path d="M36 48 L56 64 L36 80" fill="none" stroke="#3fb950" stroke-width="8" stroke-linecap="round" stroke-linejoin="round"/>
  <line x1="64" y1="80" x2="92" y2="80" stroke="#58a6ff" stroke-width="8" stroke-linecap="round"/>
</svg>`;

function corsHeaders() {
  return {
    "Access-Control-Allow-Origin": "*",
    "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization",
  };
}

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      ...corsHeaders(),
    },
  });
}

function constantTimeEq(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

function checkAuth(request, env) {
  const expected = (env.RELAY_TOKEN || "").trim();
  if (!expected) return true;
  const header = request.headers.get("Authorization") || "";
  if (!header.startsWith("Bearer ")) return false;
  return constantTimeEq(header.slice(7).trim(), expected);
}

function isValidSessionName(s) {
  return typeof s === "string" && s.length > 0 && s.length <= 64 && !/[\x00-\x1f]/.test(s);
}

export class PocketRelayDO {
  constructor(state, env) {
    this.state = state;
    this.env = env;
    this.nodes = new Map();
    this._loaded = false;
    this._lastPersistAt = 0;
  }

  async _ensureLoaded() {
    if (this._loaded) return;
    this._loaded = true;
    try {
      const saved = await this.state.storage.get("nodes_meta");
      if (saved && typeof saved === "object") {
        for (const [id, meta] of Object.entries(saved)) {
          const sessions = {};
          const sessMap = await this.state.storage.list({ prefix: `scr:${id}:` });
          for (const [k, v] of sessMap.entries()) {
            const sname = k.slice(`scr:${id}:`.length);
            if (sname && v && typeof v.screen_enc === "string") {
              sessions[sname] = {
                screen_enc: v.screen_enc,
                updated_at: Number(v.updated_at) || 0,
                seq: Number(v.seq) || 0,
              };
            }
          }
          this.nodes.set(id, {
            node_id: id,
            active_session: meta.active_session || "0",
            available_sessions: Array.isArray(meta.available_sessions) ? meta.available_sessions : ["0", "1", "2", "3", "4", "5", "6", "7"],
            viewer_online_until: Number(meta.viewer_online_until) || 0,
            v2_until: 0,
            force_refresh_until: 0,
            agent_last_seen: Number(meta.agent_last_seen) || 0,
            telemetry_enc: typeof meta.telemetry_enc === "string" ? meta.telemetry_enc : "",
            telemetry_seq: Number(meta.telemetry_seq) || 0,
            acked_cmd_ids: [],
            sessions,
            cmd_queue: [],
          });
        }
      }
    } catch (_) {}
  }

  async _persistMeta(force = false) {
    const now = Date.now();
    if (!force && now - this._lastPersistAt < 10000) return;
    this._lastPersistAt = now;
    try {
      const out = {};
      for (const [id, n] of this.nodes.entries()) {
        out[id] = {
          active_session: n.active_session,
          available_sessions: n.available_sessions,
          viewer_online_until: n.viewer_online_until,
          agent_last_seen: n.agent_last_seen,
          telemetry_enc: n.telemetry_enc || "",
          telemetry_seq: n.telemetry_seq || 0,
        };
      }
      await this.state.storage.put("nodes_meta", out);
    } catch (_) {}
  }

  getNode(nodeId) {
    const id = (nodeId || "default").trim() || "default";
    let node = this.nodes.get(id);
    if (!node) {
      node = {
        node_id: id,
        active_session: "0",
        available_sessions: ["0", "1", "2", "3", "4", "5", "6", "7"],
        viewer_online_until: 0,
        v2_until: 0,
        force_refresh_until: 0,
        agent_last_seen: 0,
        telemetry_enc: "",
        telemetry_seq: 0,
        acked_cmd_ids: [],
        sessions: {},
        cmd_queue: [],
      };
      this.nodes.set(id, node);
    }
    return node;
  }

  async fetch(request) {
    await this._ensureLoaded();
    const url = new URL(request.url);
    const nodeId = url.searchParams.get("node_id") || "default";
    const node = this.getNode(nodeId);
    const now = Date.now() / 1000;

    if (request.method === "POST" && url.pathname === "/api/agent/sync") {
      const body = await request.json().catch(() => ({}));
      node.agent_last_seen = now;

      if (Array.isArray(body.available_sessions)) {
        const cleanList = body.available_sessions.map((x) => String(x)).filter(isValidSessionName).slice(0, 32);
        if (cleanList.length > 0) {
          node.available_sessions = cleanList;
          if (!cleanList.includes(node.active_session)) {
            node.active_session = cleanList[0];
          }
        }
      }

      const nowMs = Date.now();
      const dirtyScreens = [];
      if (body.screens_enc && typeof body.screens_enc === "object") {
        for (const [k, v] of Object.entries(body.screens_enc)) {
          if (isValidSessionName(k) && typeof v === "string" && v.length > 0) {
            if (!node.sessions[k]) {
              node.sessions[k] = { screen_enc: "", updated_at: 0, seq: 0 };
            }
            node.sessions[k].screen_enc = v;
            node.sessions[k].updated_at = now;
            node.sessions[k].seq = Math.max((node.sessions[k].seq || 0) + 1, nowMs);
            dirtyScreens.push([k, node.sessions[k]]);
          }
        }
      }

      const sess = String(body.session ?? node.active_session);
      if (isValidSessionName(sess) && typeof body.screen_enc === "string" && body.screen_enc.length > 0) {
        if (!node.sessions[sess]) {
          node.sessions[sess] = { screen_enc: "", updated_at: 0, seq: 0 };
        }
        const entry = node.sessions[sess];
        entry.screen_enc = body.screen_enc;
        entry.updated_at = now;
        entry.seq = Math.max((entry.seq || 0) + 1, nowMs);
        dirtyScreens.push([sess, entry]);
      }

      // Persist changed screens to DO storage so cold-start NEVER shows blank screens
      for (const [sk, sv] of dirtyScreens) {
        if (sv.screen_enc.length <= 120000) {
          this.state.storage.put(`scr:${node.node_id}:${sk}`, sv).catch(() => {});
        }
      }

      if (typeof body.telemetry_enc === "string" && body.telemetry_enc.length > 0) {
        node.telemetry_enc = body.telemetry_enc;
        node.telemetry_seq = Math.max((node.telemetry_seq || 0) + 1, nowMs);
      }
      if (Array.isArray(body.ack_cmd_ids) && body.ack_cmd_ids.length > 0) {
        for (const cid of body.ack_cmd_ids) {
          const s = String(cid || "");
          if (s && !node.acked_cmd_ids.includes(s)) {
            node.acked_cmd_ids.push(s);
          }
        }
        if (node.acked_cmd_ids.length > 32) {
          node.acked_cmd_ids = node.acked_cmd_ids.slice(-32);
        }
      }

      const commands = node.cmd_queue.splice(0, node.cmd_queue.length);
      const viewerOnline = now < node.viewer_online_until;
      const activeEntry = node.sessions[node.active_session];
      const needScreen = viewerOnline && (!activeEntry || !activeEntry.screen_enc);
      const forceRefresh = now < (node.force_refresh_until || 0);
      if (forceRefresh && typeof body.screen_enc === "string" && body.screen_enc.length > 0 && sess === node.active_session) {
        node.force_refresh_until = 0;
      }
      await this._persistMeta();
      return jsonResponse({
        ok: true,
        server_time: now,
        viewer_online: viewerOnline,
        viewer_online_until: node.viewer_online_until,
        active_session: node.active_session,
        available_sessions: node.available_sessions,
        need_screen: needScreen,
        force_refresh: forceRefresh,
        use_v2: now < (node.v2_until || 0),
        poll_interval: viewerOnline ? 1.0 : 10.0,
        commands,
      });
    }

    if (request.method === "POST" && url.pathname === "/api/client/poll") {
      const body = await request.json().catch(() => ({}));
      if (isValidSessionName(body.active_session)) {
        node.active_session = body.active_session;
      }
      if (body.extend_viewer !== false) {
        node.viewer_online_until = now + VIEWER_TTL_SECONDS;
        if (body.supports_v2 === true) {
          node.v2_until = now + VIEWER_TTL_SECONDS;
        } else {
          node.v2_until = 0;
        }
      }
      if (body.force_refresh) {
        node.force_refresh_until = now + 8;
      }
      await this._persistMeta();
      const sess = node.sessions[node.active_session] || { screen_enc: "", updated_at: 0, seq: 0 };
      const lagMs = node.agent_last_seen > 0 ? Math.max(0, (now - node.agent_last_seen) * 1000) : 0;
      const knownNodes = [];
      for (const n of this.nodes.values()) {
        if (n.agent_last_seen > 0 || n.node_id === node.node_id) {
          const nLag = n.agent_last_seen > 0 ? Math.max(0, (now - n.agent_last_seen) * 1000) : 0;
          knownNodes.push({
            node_id: n.node_id,
            agent_online: n.agent_last_seen > 0 && now - n.agent_last_seen < AGENT_ONLINE_THRESHOLD_SECONDS,
            agent_lag_ms: Math.round(nLag),
          });
        }
      }

      const lastSeq = Number(body.last_seq || 0);
      const lastTelSeq = Number(body.last_telemetry_seq || 0);
      const screenUnchanged = !body.force_refresh && lastSeq > 0 && sess.seq > 0 && sess.seq === lastSeq;
      const telSeq = Number(node.telemetry_seq || 0);
      const telUnchanged = !body.force_refresh && lastTelSeq > 0 && telSeq > 0 && telSeq === lastTelSeq;

      const resp = {
        ok: true,
        server_time: now,
        node_id: node.node_id,
        active_session: node.active_session,
        available_sessions: node.available_sessions,
        viewer_online_until: node.viewer_online_until,
        agent_last_seen: node.agent_last_seen,
        agent_online: node.agent_last_seen > 0 && now - node.agent_last_seen < AGENT_ONLINE_THRESHOLD_SECONDS,
        agent_lag_ms: Math.round(lagMs),
        screen_enc: screenUnchanged ? "" : sess.screen_enc,
        screen_unchanged: screenUnchanged,
        screen_updated_at: sess.updated_at,
        screen_seq: sess.seq,
        telemetry_enc: telUnchanged ? "" : (node.telemetry_enc || ""),
        telemetry_seq: telSeq,
        telemetry_unchanged: telUnchanged,
        acked_cmd_ids: node.acked_cmd_ids || [],
        known_nodes: knownNodes,
        pending_cmds: node.cmd_queue.length,
      };
      if (body.include_all) {
        const allScreens = {};
        for (const [k, entry] of Object.entries(node.sessions)) {
          if (entry && entry.screen_enc) {
            allScreens[k] = { screen_enc: entry.screen_enc, seq: entry.seq };
          }
        }
        resp.all_screens = allScreens;
      }
      return jsonResponse(resp);
    }

    if (request.method === "POST" && url.pathname === "/api/client/session") {
      const body = await request.json().catch(() => ({}));
      const target = String(body.active_session ?? "0");
      if (!isValidSessionName(target)) {
        return jsonResponse({ ok: false, error: "invalid session" }, 400);
      }
      node.active_session = target;
      node.viewer_online_until = now + VIEWER_TTL_SECONDS;
      const sess = node.sessions[target] || { screen_enc: "", updated_at: 0, seq: 0 };
      return jsonResponse({
        ok: true,
        active_session: node.active_session,
        available_sessions: node.available_sessions,
        viewer_online_until: node.viewer_online_until,
        screen_enc: sess.screen_enc,
        screen_seq: sess.seq,
      });
    }

    if (request.method === "POST" && url.pathname === "/api/client/command") {
      const body = await request.json().catch(() => ({}));
      const session = String(body.session ?? node.active_session);
      const type = String(body.type ?? "");
      const payloadEnc = String(body.payload_enc ?? "");
      if (!isValidSessionName(session)) {
        return jsonResponse({ ok: false, error: "invalid session" }, 400);
      }
      if (!["text", "key", "new_session"].includes(type) || !payloadEnc) {
        return jsonResponse({ ok: false, error: "invalid command payload" }, 400);
      }
      node.viewer_online_until = now + VIEWER_TTL_SECONDS;
      if (node.cmd_queue.length >= MAX_QUEUE_LEN) {
        node.cmd_queue.shift();
      }
      const cmd = {
        id: crypto.randomUUID(),
        session,
        type,
        payload_enc: payloadEnc,
        created_at: now,
      };
      node.cmd_queue.push(cmd);
      return jsonResponse({
        ok: true,
        id: cmd.id,
        queue_length: node.cmd_queue.length,
      });
    }

    return jsonResponse({ ok: false, error: "not found" }, 404);
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders() });
    }

    if (request.method === "GET" && url.pathname === "/api/health") {
      return jsonResponse({ ok: true, service: "tmux-pocket-relay", runtime: "cloudflare-workers" });
    }

    if (request.method === "GET" && (url.pathname === "/" || url.pathname === "/index.html")) {
      return new Response(PWA_HTML, {
        headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-cache" },
      });
    }

    if (request.method === "GET" && url.pathname === "/manifest.webmanifest") {
      return new Response(MANIFEST_JSON, {
        headers: { "Content-Type": "application/manifest+json; charset=utf-8" },
      });
    }

    if (request.method === "GET" && url.pathname === "/sw.js") {
      return new Response(SW_JS, {
        headers: { "Content-Type": "application/javascript; charset=utf-8" },
      });
    }

    if (request.method === "GET" && url.pathname === "/icon.svg") {
      return new Response(ICON_SVG, {
        headers: { "Content-Type": "image/svg+xml; charset=utf-8" },
      });
    }

    if (url.pathname.startsWith("/api/")) {
      if (!checkAuth(request, env)) {
        return jsonResponse({ ok: false, error: "unauthorized" }, 401);
      }
      // Single Durable Object holding in-memory state for all nodes
      const id = env.POCKET_DO.idFromName("global");
      const stub = env.POCKET_DO.get(id);
      return stub.fetch(request);
    }

    return new Response("Not Found", { status: 404 });
  },
};
