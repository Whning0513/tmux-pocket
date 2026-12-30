package com.tmuxpocket.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

val DEFAULT_PHRASES = listOf(
    "继续",
    "总结一下目前进展、排队情况和卡点",
    "目前无人值守能跑到大概什么时候（UTC+8）？我最晚什么时候来看不会空转？",
    "预计还要多久？",
    "有没有需要我裁决的地方？",
    "检查一下 GPU 4567 占用和磁盘/内存余量",
    "留意空出来的 GPU，有机会就抢过来，任务结束也不要松卡",
    "写一份交接手册记叙当前进展和下一步，放在显眼位置",
    "把当前结果整理并推送到合适的 GitHub 分支，告诉我链接",
)

data class AppConfig(
    val relayUrl: String = "",
    val backupRelayUrl: String = "",
    val theme: String = "github-dark",
    val nodeId: String = "default",
    val token: String = "",
    val psk: String = "",
    val customRegex: String = "",
    val fontSizeSp: Int = 12,
    val pollSec: Int = 1, // 1 = 1s foreground (default), 0 = adaptive (0.8s/3s)
    val recentNodes: List<String> = emptyList(),
    val aliases: Map<String, String> = emptyMap(),
    val phrases: List<String> = DEFAULT_PHRASES,
)

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("tmux_pocket_prefs", Context.MODE_PRIVATE)

    fun load(): AppConfig {
        val recentRaw = prefs.getString("recent_nodes", "") ?: ""
        val recent = recentRaw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }

        val aliases = mutableMapOf<String, String>()
        try {
            val obj = JSONObject(prefs.getString("session_aliases", "{}") ?: "{}")
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (v.isNotEmpty()) aliases[k] = v
            }
        } catch (_: Exception) {}

        val phrases = mutableListOf<String>()
        try {
            val arr = JSONArray(prefs.getString("phrases_json", "") ?: "")
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) phrases.add(s)
            }
        } catch (_: Exception) {}

        return AppConfig(
            relayUrl = prefs.getString("relay_url", "") ?: "",
            backupRelayUrl = prefs.getString("backup_relay_url", "") ?: "",
            theme = prefs.getString("theme_id", "github-dark") ?: "github-dark",
            nodeId = prefs.getString("node_id", "default") ?: "default",
            token = prefs.getString("token", "") ?: "",
            psk = prefs.getString("psk", "") ?: "",
            customRegex = prefs.getString("custom_regex", "") ?: "",
            fontSizeSp = prefs.getInt("font_size_sp", 12).coerceIn(2, 24),
            pollSec = prefs.getInt("poll_sec", 1).coerceIn(0, 15),
            recentNodes = recent,
            aliases = aliases,
            phrases = if (phrases.isNotEmpty()) phrases else DEFAULT_PHRASES,
        )
    }

    fun save(cfg: AppConfig) {
        val mergedRecent = (listOf(cfg.nodeId) + cfg.recentNodes)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        val aliasObj = JSONObject()
        cfg.aliases.forEach { (k, v) ->
            if (v.isNotBlank()) aliasObj.put(k, v.trim())
        }
        val phraseArr = JSONArray()
        cfg.phrases.map { it.trim() }.filter { it.isNotEmpty() }.forEach { phraseArr.put(it) }

        prefs.edit()
            .putString("relay_url", cfg.relayUrl.trim())
            .putString("backup_relay_url", cfg.backupRelayUrl.trim())
            .putString("theme_id", cfg.theme.ifBlank { "github-dark" })
            .putString("node_id", cfg.nodeId.trim().ifEmpty { "default" })
            .putString("token", cfg.token.trim())
            .putString("psk", cfg.psk.trim())
            .putString("custom_regex", cfg.customRegex.trim())
            .putInt("font_size_sp", cfg.fontSizeSp.coerceIn(2, 24))
            .putInt("poll_sec", cfg.pollSec.coerceIn(0, 15))
            .putString("recent_nodes", mergedRecent.joinToString("\n"))
            .putString("session_aliases", aliasObj.toString())
            .putString("phrases_json", phraseArr.toString())
            .apply()
    }

    fun loadDraft(): String = prefs.getString("input_draft", "") ?: ""

    fun saveDraft(text: String) {
        prefs.edit().putString("input_draft", text).apply()
    }
}
