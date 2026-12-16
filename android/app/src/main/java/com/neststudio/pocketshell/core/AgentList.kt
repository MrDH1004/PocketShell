package com.neststudio.pocketshell.core

/**
 * Claude Code's agent list under the prompt while subagents run:
 * ```
 *   ● main                    ← the agent being viewed (bold)
 * > ( ) eval48  qwen4 vs …    ← ">" = the ↑/↓ cursor (only while the list has focus)
 *   ◯ gpt55     GPT 5.5 …
 * ```
 * Claude Code ignores mouse clicks there, so a tap is turned into ↑/↓ presses.
 */
object AgentList {
    // Optional ">" cursor, then the row mark (● ○ ◯ ◉, or "( )" on consoles without those glyphs) and the agent name.
    private val ROW = Regex("""^\s*(?:([>❯›])\s+)?(?:[●○◯◉]|\(.\))\s+(\S+)""")

    /** The list on screen: its first line index, row count, and the cursor's row in it (-1 = focus is in the prompt). */
    data class Rows(val first: Int, val count: Int, val cursor: Int) {
        operator fun contains(line: Int) = line in first until first + count
    }

    /** The lowest run of list rows that has a `main` row, in [lines] (screen lines top to bottom); null if none. */
    fun find(lines: List<String>): Rows? {
        var i = lines.size - 1
        while (i >= 0) {
            if (ROW.find(lines[i]) == null) { i--; continue }
            val last = i
            while (i > 0 && ROW.find(lines[i - 1]) != null) i--
            val rows = (i..last).map { ROW.find(lines[it])!! }
            if (rows.any { it.groupValues[2] == "main" }) {
                val cursors = rows.indices.filter { rows[it].groupValues[1].isNotEmpty() }
                return Rows(i, last - i + 1, if (cursors.size == 1) cursors[0] else -1)
            }
            i--
        }
        return null
    }

    /** ↑/↓ presses (negative = up) that take the cursor of [rows] to its row [target]; null when the cursor is not shown. */
    fun moves(rows: Rows, target: Int): Int? = if (rows.cursor < 0) null else target - rows.cursor
}
