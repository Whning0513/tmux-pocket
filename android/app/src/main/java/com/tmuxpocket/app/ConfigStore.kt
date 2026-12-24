package com.tmuxpocket.app

import android.content.Context

data class AppConfig(
    val relayUrl: String = "",
    val nodeId: String = "default",
    val token: String = "",
    val psk: String = "",
    val customRegex: String = "",
    val fontSizeSp: Int = 13,
    val recentNodes: List<String> = emptyList(),
)

class ConfigStore(context: Context) {
    private val prefs = context.getSharedPreferences("tmux_pocket_prefs", Context.MODE_PRIVATE)

    fun load(): AppConfig {
        val recentRaw = prefs.getString("recent_nodes", "") ?: ""
        val recent = recentRaw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        return AppConfig(
            relayUrl = prefs.getString("relay_url", "") ?: "",
            nodeId = prefs.getString("node_id", "default") ?: "default",
            token = prefs.getString("token", "") ?: "",
            psk = prefs.getString("psk", "") ?: "",
            customRegex = prefs.getString("custom_regex", "") ?: "",
            fontSizeSp = prefs.getInt("font_size_sp", 13).coerceIn(11, 18),
            recentNodes = recent,
        )
    }

    fun save(cfg: AppConfig) {
        val mergedRecent = (listOf(cfg.nodeId) + cfg.recentNodes)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
        prefs.edit()
            .putString("relay_url", cfg.relayUrl.trim())
            .putString("node_id", cfg.nodeId.trim().ifEmpty { "default" })
            .putString("token", cfg.token.trim())
            .putString("psk", cfg.psk.trim())
            .putString("custom_regex", cfg.customRegex.trim())
            .putInt("font_size_sp", cfg.fontSizeSp.coerceIn(11, 18))
            .putString("recent_nodes", mergedRecent.joinToString("\n"))
            .apply()
    }
}
