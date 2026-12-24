package com.tmuxpocket.app

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight

object AnsiParser {
    private val CSI_RE = Regex("\\u001B\\[([0-9;?]*)([ -/]*[@-~])")

    private val ANSI_16 = listOf(
        Color(0xFF484F58), Color(0xFFFF7B72), Color(0xFF3FB950), Color(0xFFD29922),
        Color(0xFF58A6FF), Color(0xFFBC8CFF), Color(0xFF39C5CF), Color(0xFFD0D7DE),
        Color(0xFF6E7681), Color(0xFFFFA198), Color(0xFF56D364), Color(0xFFE3B341),
        Color(0xFF79C0FF), Color(0xFFD2A8FF), Color(0xFF56D4DD), Color(0xFFF0F6FC),
    )

    private fun ansi256Color(n: Int): Color {
        if (n in 0..15) return ANSI_16[n]
        if (n in 16..231) {
            val idx = n - 16
            val r = idx / 36
            val g = (idx % 36) / 6
            val b = idx % 6
            fun v(x: Int) = if (x == 0) 0 else 55 + x * 40
            return Color(v(r), v(g), v(b))
        }
        val gray = (8 + (n - 232) * 10).coerceIn(0, 255)
        return Color(gray, gray, gray)
    }

    fun stripAnsi(text: String): String = CSI_RE.replace(text, "")

    fun parse(text: String): AnnotatedString {
        if (!text.contains('\u001B')) return AnnotatedString(text)
        return buildAnnotatedString {
            var fg: Color? = null
            var bg: Color? = null
            var bold = false
            var dim = false
            var lastIdx = 0

            fun emit(chunk: String) {
                if (chunk.isEmpty()) return
                val start = length
                append(chunk)
                val effFg = when {
                    fg != null && dim -> fg!!.copy(alpha = 0.65f)
                    fg != null -> fg!!
                    dim -> Color(0xFFD0D7DE).copy(alpha = 0.65f)
                    else -> Color.Unspecified
                }
                if (effFg != Color.Unspecified || bg != null || bold) {
                    addStyle(
                        SpanStyle(
                            color = effFg,
                            background = bg ?: Color.Unspecified,
                            fontWeight = if (bold) FontWeight.Bold else null,
                        ),
                        start,
                        length,
                    )
                }
            }

            for (m in CSI_RE.findAll(text)) {
                emit(text.substring(lastIdx, m.range.first))
                lastIdx = m.range.last + 1
                if (m.groupValues[2] != "m") continue
                val params = m.groupValues[1]
                val codes = if (params.isEmpty()) listOf(0) else params.split(";").map { it.toIntOrNull() ?: 0 }
                var i = 0
                while (i < codes.size) {
                    when (val c = codes[i]) {
                        0 -> { fg = null; bg = null; bold = false; dim = false }
                        1 -> bold = true
                        2 -> dim = true
                        22 -> { bold = false; dim = false }
                        39 -> fg = null
                        49 -> bg = null
                        in 30..37 -> fg = ANSI_16[c - 30]
                        in 90..97 -> fg = ANSI_16[c - 90 + 8]
                        in 40..47 -> bg = ANSI_16[c - 40]
                        in 100..107 -> bg = ANSI_16[c - 100 + 8]
                        38, 48 -> {
                            val isFg = c == 38
                            if (i + 2 < codes.size && codes[i + 1] == 5) {
                                val col = ansi256Color(codes[i + 2])
                                if (isFg) fg = col else bg = col
                                i += 2
                            } else if (i + 4 < codes.size && codes[i + 1] == 2) {
                                val col = Color(
                                    codes[i + 2].coerceIn(0, 255),
                                    codes[i + 3].coerceIn(0, 255),
                                    codes[i + 4].coerceIn(0, 255),
                                )
                                if (isFg) fg = col else bg = col
                                i += 4
                            }
                        }
                    }
                    i++
                }
            }
            emit(text.substring(lastIdx))
        }
    }
}
