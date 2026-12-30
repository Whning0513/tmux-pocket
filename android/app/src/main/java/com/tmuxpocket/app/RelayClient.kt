package com.tmuxpocket.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class ScreenSnapshot(
    val screenEnc: String,
    val seq: Long,
)

data class GpuOwner(
    val user: String,
    val memMib: Int,
)

data class GpuInfo(
    val index: Int,
    val name: String,
    val memUsed: Int,
    val memTotal: Int,
    val util: Int,
    val temp: Int,
    val owners: List<GpuOwner> = emptyList(),
)

data class NodeSummary(
    val nodeId: String,
    val agentOnline: Boolean,
    val agentLagMs: Long,
)

data class PollResult(
    val activeSession: String,
    val availableSessions: List<String>,
    val agentOnline: Boolean,
    val agentLagMs: Long,
    val screenEnc: String,
    val screenSeq: Long,
    val screenUnchanged: Boolean = false,
    val pendingCmds: Int,
    val telemetryEnc: String = "",
    val telemetrySeq: Long = 0L,
    val telemetryUnchanged: Boolean = false,
    val ackedCmdIds: List<String> = emptyList(),
    val knownNodes: List<NodeSummary> = emptyList(),
    val allScreens: Map<String, ScreenSnapshot> = emptyMap(),
)

class RelayClient(
    private val relayUrl: String,
    private val nodeId: String,
    private val token: String,
) {
    private suspend fun postJson(path: String, body: JSONObject): JSONObject = withContext(Dispatchers.IO) {
        val base = relayUrl.trimEnd('/')
        val encodedNode = URLEncoder.encode(nodeId.ifBlank { "default" }, "UTF-8")
        val url = URL("$base$path?node_id=$encodedNode")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12000
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Connection", "keep-alive")
            setRequestProperty("User-Agent", "tmux-pocket-android/2.1")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }

        // Do NOT call conn.disconnect() on normal completion so Android's HTTP/1.1 Keep-Alive pool reuses TLS sockets!
        OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
            writer.write(body.toString())
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        if (code !in 200..299) {
            throw RuntimeException("HTTP $code: ${text.take(120)}")
        }
        JSONObject(text)
    }

    suspend fun poll(
        activeSession: String,
        extendViewer: Boolean,
        includeAll: Boolean = false,
        forceRefresh: Boolean = false,
        lastSeq: Long = 0L,
        lastTelemetrySeq: Long = 0L,
    ): PollResult {
        val req = JSONObject().apply {
            put("active_session", activeSession)
            put("extend_viewer", extendViewer)
            put("supports_v2", true)
            if (includeAll) put("include_all", true)
            if (forceRefresh) put("force_refresh", true)
            if (!forceRefresh && lastSeq > 0L) put("last_seq", lastSeq)
            if (!forceRefresh && lastTelemetrySeq > 0L) put("last_telemetry_seq", lastTelemetrySeq)
        }
        val res = postJson("/api/client/poll", req)
        val availArr = res.optJSONArray("available_sessions")
        val avail = buildList {
            if (availArr != null) {
                for (i in 0 until availArr.length()) {
                    val s = availArr.optString(i, "").trim()
                    if (s.isNotEmpty()) add(s)
                }
            }
        }
        val allMap = mutableMapOf<String, ScreenSnapshot>()
        val allObj = res.optJSONObject("all_screens")
        if (allObj != null) {
            val keys = allObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val item = allObj.optJSONObject(k) ?: continue
                val enc = item.optString("screen_enc", "")
                if (enc.isNotEmpty()) {
                    allMap[k] = ScreenSnapshot(enc, item.optLong("seq", 0L))
                }
            }
        }
        val ackList = buildList {
            val arr = res.optJSONArray("acked_cmd_ids")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i, "")
                    if (s.isNotEmpty()) add(s)
                }
            }
        }
        val nodesList = buildList {
            val arr = res.optJSONArray("known_nodes")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val nid = o.optString("node_id", "")
                    if (nid.isNotEmpty()) {
                        add(NodeSummary(nid, o.optBoolean("agent_online", false), o.optLong("agent_lag_ms", 0L)))
                    }
                }
            }
        }
        return PollResult(
            activeSession = res.optString("active_session", activeSession),
            availableSessions = avail,
            agentOnline = res.optBoolean("agent_online", false),
            agentLagMs = res.optLong("agent_lag_ms", 0L),
            screenEnc = res.optString("screen_enc", ""),
            screenSeq = res.optLong("screen_seq", 0L),
            screenUnchanged = res.optBoolean("screen_unchanged", false),
            pendingCmds = res.optInt("pending_cmds", 0),
            telemetryEnc = res.optString("telemetry_enc", ""),
            telemetrySeq = res.optLong("telemetry_seq", 0L),
            telemetryUnchanged = res.optBoolean("telemetry_unchanged", false),
            ackedCmdIds = ackList,
            knownNodes = nodesList,
            allScreens = allMap,
        )
    }

    suspend fun switchSession(session: String): JSONObject {
        val req = JSONObject().apply {
            put("active_session", session)
        }
        return postJson("/api/client/session", req)
    }

    suspend fun sendCommand(session: String, type: String, payloadEnc: String): JSONObject {
        val req = JSONObject().apply {
            put("session", session)
            put("type", type)
            put("payload_enc", payloadEnc)
        }
        return postJson("/api/client/command", req)
    }
}
