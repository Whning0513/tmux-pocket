package com.tmuxpocket.app

import androidx.compose.ui.text.AnnotatedString

sealed class TerminalBlock {
    data class Line(
        val lineIndex: Int,
        val rawText: String,
        val annotated: AnnotatedString,
        val plainLower: String,
    ) : TerminalBlock()

    data class Divider(val lineIndex: Int) : TerminalBlock()

    data class Table(
        val startLineIndex: Int,
        val rows: List<List<String>>,
        val annotatedRows: List<List<AnnotatedString>>,
        val plainLower: String,
        val hasHeader: Boolean,
    ) : TerminalBlock()
}

object TerminalBlocks {
    private val HR_LINE_RE = Regex("^[\\s]*[─━═\\-–—_=~]{8,}[\\s]*$")
    private val TABLE_SEP_RE = Regex("^[\\s┌┐└┘├┤┬┴┼╭╮╰╯─━═|+\\-:]+$")
    private val BOX_BORDER_CHARS = Regex("[┼├┤┬┴]")

    private fun isTableDataLine(plain: String): Boolean {
        var count = 0
        for (ch in plain) {
            if (ch == '│' || ch == '|') count++
        }
        return count >= 2
    }

    private fun isTableBorderLine(plain: String): Boolean {
        if (BOX_BORDER_CHARS.containsMatchIn(plain) && TABLE_SEP_RE.matches(plain)) return true
        return plain.contains('|') && plain.contains('-') && plain.all { it == ' ' || it == '|' || it == ':' || it == '-' }
    }

    private fun splitTableCells(rawLine: String): List<String> {
        var s = rawLine.trim()
        if (s.startsWith("│") || s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("│") || s.endsWith("|")) s = s.substring(0, s.length - 1)
        return s.split('│', '|').map { it.trim() }
    }

    fun parse(rawText: String): List<TerminalBlock> {
        val lines = rawText.replace("\r\n", "\n").split("\n")
        val plainLines = lines.map { AnsiParser.stripAnsi(it) }
        val blocks = mutableListOf<TerminalBlock>()
        var i = 0

        while (i < lines.size) {
            if (HR_LINE_RE.matches(plainLines[i])) {
                blocks.add(TerminalBlock.Divider(i))
                i++
                continue
            }
            if (isTableDataLine(plainLines[i]) || isTableBorderLine(plainLines[i])) {
                var j = i
                var dataRows = 0
                var hasBorder = false
                while (j < lines.size && (isTableDataLine(plainLines[j]) || isTableBorderLine(plainLines[j]))) {
                    if (isTableBorderLine(plainLines[j])) hasBorder = true else dataRows++
                    j++
                }
                if (dataRows >= 2 && (hasBorder || dataRows >= 3)) {
                    val parsedRows = mutableListOf<List<String>>()
                    var hasHeader = false
                    for (k in i until j) {
                        if (isTableBorderLine(plainLines[k])) {
                            if (parsedRows.size == 1) hasHeader = true
                            continue
                        }
                        parsedRows.add(splitTableCells(lines[k]))
                    }
                    if (parsedRows.size >= 2) {
                        val cols = parsedRows.maxOf { it.size }
                        val normalized = parsedRows.map { r ->
                            List(cols) { idx -> r.getOrElse(idx) { "" } }
                        }
                        val annotatedRows = normalized.map { r -> r.map { AnsiParser.parse(it) } }
                        val plainLower = annotatedRows.joinToString(" ") { r -> r.joinToString(" ") { it.text } }.lowercase()
                        blocks.add(
                            TerminalBlock.Table(
                                startLineIndex = i,
                                rows = normalized,
                                annotatedRows = annotatedRows,
                                plainLower = plainLower,
                                hasHeader = hasHeader || parsedRows.size >= 2,
                            )
                        )
                        i = j
                        continue
                    }
                }
            }
            val annotated = AnsiParser.parse(lines[i])
            blocks.add(TerminalBlock.Line(i, lines[i], annotated, plainLines[i].lowercase()))
            i++
        }
        return blocks
    }
}
