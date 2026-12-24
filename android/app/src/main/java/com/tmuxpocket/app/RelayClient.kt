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

data class PollResult(
    val activeSession: String,
    val availableSessions: List<String>,
    val agentOnline: Boolean,
    val agentLagMs: Long,
    val screenEnc: String,
    val screenSeq: Long,
    val pendingCmds: Int,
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
            connectTimeout = 8000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "tmux-pocket-android/1.0")
            if (token.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $token")
            }
        }

        try {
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
        } finally {
            conn.disconnect()
        }
    }

    suspend fun poll(activeSession: String, extendViewer: Boolean): PollResult {
        val req = JSONObject().apply {
            put("active_session", activeSession)
            put("extend_viewer", extendViewer)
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
        return PollResult(
            activeSession = res.optString("active_session", activeSession),
            availableSessions = avail,
            agentOnline = res.optBoolean("agent_online", false),
            agentLagMs = res.optLong("agent_lag_ms", 0L),
            screenEnc = res.optString("screen_enc", ""),
            screenSeq = res.optLong("screen_seq", 0L),
            pendingCmds = res.optInt("pending_cmds", 0),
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
