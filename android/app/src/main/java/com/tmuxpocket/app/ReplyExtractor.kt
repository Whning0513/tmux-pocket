package com.tmuxpocket.app

/**
 * Extracts the latest AI assistant reply from captured tmux plain text.
 * Tailored for Claude Code, Codex CLI, Gemini CLI, and </think> reasoning outputs.
 * Mirrors extractLatestReply() in relay/pwa/index.html.
 */
object ReplyExtractor {
    private val DECORATION_RE = Regex("^[\\s─━═\\-–—_=~·•*│┃┆┊┌┐└┘├┤┬┴┼╭╮╰╯]+$")
    private val EMPTY_PROMPT_RE = Regex("^\\s*([>❯›$%#]|>>>)\\s*$")
    private val PLACEHOLDER_PROMPT_RE = Regex("^\\s*[>❯]\\s*(Try\\s+\"[^\"]*\"|Ask\\s+.*|Type\\s+.*)\\s*$", RegexOption.IGNORE_CASE)
    private val STATUS_FOOTER_RE = Regex(
        "^\\s*(\\?\\s+for shortcuts|shift\\+tab|ctrl\\+c|esc to interrupt|bypass permissions|accept edits|auto-accept|context left|\\d+%\\s+context|tokens?:?\\s+\\d+)",
        RegexOption.IGNORE_CASE
    )
    private val THOUGHT_END_RE = Regex(
        "^\\s*[⏺●•*✢✳✶✻✽·>\\s]*(Thought for\\s+\\d+|Thinking\\.\\.\\.|Finished thinking|Done thinking)",
        RegexOption.IGNORE_CASE
    )
    private val BULLET_START_RE = Regex("^\\s*[⏺●]\\s+")
    private val USER_INPUT_RE = Regex("^\\s*[>❯]\\s+\\S+")

    private fun trimEdgeBlankLines(lines: List<String>): List<String> {
        var s = 0
        var e = lines.lastIndex
        while (s <= e && lines[s].isBlank()) s++
        while (e >= s && lines[e].isBlank()) e--
        return if (s <= e) lines.subList(s, e + 1) else emptyList()
    }

    fun findContentEndIndex(lines: List<String>): Int {
        var endIdx = lines.lastIndex
        while (endIdx >= 0) {
            val line = lines[endIdx]
            if (
                line.isBlank() ||
                DECORATION_RE.matches(line) ||
                EMPTY_PROMPT_RE.matches(line) ||
                PLACEHOLDER_PROMPT_RE.matches(line) ||
                STATUS_FOOTER_RE.containsMatchIn(line)
            ) {
                endIdx--
                continue
            }
            break
        }
        return endIdx
    }

    fun extractFromLineToEnd(rawText: String, startLineIdx: Int): String {
        if (rawText.isEmpty()) return ""
        val lines = AnsiParser.stripAnsi(rawText).replace("\r\n", "\n").split("\n").map { it.trimEnd() }
        val endIdx = findContentEndIndex(lines)
        val from = startLineIdx.coerceIn(0, maxOf(0, endIdx))
        if (endIdx < from) return ""
        return trimEdgeBlankLines(lines.subList(from, endIdx + 1)).joinToString("\n")
    }

    fun extractLatestReply(rawText: String, customRegex: String? = null): String {
        if (rawText.isEmpty()) return ""
        val lines = AnsiParser.stripAnsi(rawText).replace("\r\n", "\n").split("\n").map { it.trimEnd() }

        // Step 1: Strip bottom blank lines, decoration bars, status footers, and empty prompt
        val endIdx = findContentEndIndex(lines)
        if (endIdx < 0) return ""

        // Custom regex override
        val customPattern = customRegex?.trim().orEmpty()
        if (customPattern.isNotEmpty()) {
            try {
                val re = Regex(customPattern)
                for (i in endIdx downTo 0) {
                    val m = re.find(lines[i])
                    if (m != null) {
                        val after = lines[i].substring(m.range.last + 1).trim()
                        val slice = buildList {
                            if (after.isNotEmpty()) add(after)
                            if (i + 1 <= endIdx) addAll(lines.subList(i + 1, endIdx + 1))
                        }
                        return trimEdgeBlankLines(slice).joinToString("\n")
                    }
                }
            } catch (_: Exception) {
                // Invalid regex: gracefully fall back to default rules
            }
        }

        // Priority 1: </think>
        for (i in endIdx downTo 0) {
            val idx = lines[i].lowercase().lastIndexOf("</think>")
            if (idx != -1) {
                val after = lines[i].substring(idx + "</think>".length).trim()
                val slice = buildList {
                    if (after.isNotEmpty()) add(after)
                    if (i + 1 <= endIdx) addAll(lines.subList(i + 1, endIdx + 1))
                }
                val cleaned = trimEdgeBlankLines(slice)
                if (cleaned.isNotEmpty()) return cleaned.joinToString("\n")
            }
        }

        // Priority 2: "Thought for ..." / "Thinking..."
        for (i in endIdx downTo 0) {
            if (THOUGHT_END_RE.containsMatchIn(lines[i])) {
                val cleaned = if (i + 1 <= endIdx) {
                    trimEdgeBlankLines(lines.subList(i + 1, endIdx + 1))
                } else {
                    emptyList()
                }
                if (cleaned.isNotEmpty()) return cleaned.joinToString("\n")
            }
        }

        // Priority 3: Bullet output block (⏺ / ●)
        for (i in endIdx downTo 0) {
            if (BULLET_START_RE.containsMatchIn(lines[i])) {
                val firstLine = BULLET_START_RE.replaceFirst(lines[i], "")
                val slice = buildList {
                    add(firstLine)
                    if (i + 1 <= endIdx) addAll(lines.subList(i + 1, endIdx + 1))
                }
                val cleaned = trimEdgeBlankLines(slice)
                if (cleaned.isNotEmpty()) return cleaned.joinToString("\n")
            }
        }

        // Priority 4: Previous user input prompt (> ... / ❯ ...)
        for (i in endIdx downTo 0) {
            if (USER_INPUT_RE.containsMatchIn(lines[i])) {
                val cleaned = if (i + 1 <= endIdx) {
                    trimEdgeBlankLines(lines.subList(i + 1, endIdx + 1))
                } else {
                    emptyList()
                }
                if (cleaned.isNotEmpty()) return cleaned.joinToString("\n")
            }
        }

        return trimEdgeBlankLines(lines.subList(0, endIdx + 1)).joinToString("\n")
    }
}
