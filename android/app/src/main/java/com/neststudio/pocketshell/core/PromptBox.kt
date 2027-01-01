package com.neststudio.pocketshell.core

/**
 * The input row(s) of an AI CLI on a terminal screen (pure logic, unit tested on captured screens). Two looks:
 * ```
 * ──────────── /login (Branch) ─      › Ask Codex to do anything
 * ❯ typed text
 *   its wrapped rest                    model · status
 * ───────────────────────────────     (older Codex: no rules)
 *   status lines, agent list
 * ```
 * A dialog (permission, question, folder trust) replaces the box and has no rule under its choices: not a prompt.
 */
object PromptBox {
    /**
     * [top]: the row the mic sits on (the upper rule, or the input row when there is none). [first]..[last]: the input
     * rows. [text]: what they hold, without the mark. [shell]: Claude Code's "!" mode, which runs the text as a command.
     * [start]: the column where the text starts after the mark ("❯ ").
     */
    data class Box(val top: Int, val first: Int, val last: Int, val text: String, val shell: Boolean = false, val start: Int = 2)

    private val RULE = Regex("""^\s*[╭╰]?[─━═]{2,}(?:.*[─━═])?[╮╯❯›>]?\s*$""")
    private val INPUT = Regex("""^\s?[│┃]?\s?([❯›>!])(?:[\s\u00a0].*)?$""")
    private val CHOICE = Regex("""^\s*[│┃]?\s*[❯›>]\s*\d[.)]\s""")
    private val KEY_HINT = Regex("""\benter (?:to )?(?:select|confirm|continue)|\besc (?:to )?(?:cancel|back|dismiss|skip)""", RegexOption.IGNORE_CASE)
    private const val BORDER = "│┃"

    /**
     * The prompt in [rows] (screen rows, top to bottom), or null: a dialog, a plain shell, a full-screen program. With
     * a side question open ([BtwPanel]) it is the input that has the focus, the panel's or the main one.
     */
    fun find(rows: List<String>): Box? = BtwPanel.prompt(rows) ?: ruled(rows) ?: bare(rows)

    private fun isRule(row: String) = RULE.matches(row)

    private fun ruled(rows: List<String>): Box? {
        for (i in rows.indices.reversed()) {
            if (i == 0 || !isRule(rows[i - 1])) continue
            val mark = INPUT.find(rows[i])?.groupValues?.get(1) ?: continue
            val end = (i + 1 until rows.size).firstOrNull { isRule(rows[it]) } ?: continue
            // Choices under the box: the box is what an earlier run left on screen.
            if ((end + 1 until rows.size).any { CHOICE.containsMatchIn(rows[it]) }) return null
            return Box(i - 1, i, end - 1, text(rows, i, end - 1), shell = mark == "!")
        }
        return null
    }

    /** Codex without rules: the lowest "›" row, with nothing but its own rest and the indented status rows below. */
    private fun bare(rows: List<String>): Box? {
        val i = rows.indexOfLast { it == "›" || it.startsWith("› ") || it.startsWith("›\u00a0") }
        if (i < 0 || CHOICE.containsMatchIn(rows[i])) return null
        val below = rows.subList(i + 1, rows.size)
        if (below.any { it.isNotBlank() && !it[0].isWhitespace() || KEY_HINT.containsMatchIn(it) }) return null
        // A composer has its status row under it; a past message at the end of the output does not.
        val gap = below.indexOfFirst { it.isBlank() }
        if (gap < 0 || below.drop(gap).all { it.isBlank() }) return null
        return Box(i, i, i + gap, text(rows, i, i + gap))
    }

    private fun text(rows: List<String>, first: Int, last: Int): String = (first..last).joinToString("\n") { r ->
        val s = rows[r].trim().trim { it in BORDER }.trim()
        if (r == first) s.drop(1).trim() else s
    }.trim()

    /**
     * Where typed text would go: "" at an empty prompt, " " after what is there, and first Ctrl+E (end of line) when the
     * cursor was moved back into it. A cursor at the start means the text is only the CLI's grey suggestion.
     * [cursorCol] and [width] are in cells.
     */
    fun lead(rows: List<String>, box: Box, cursorRow: Int, cursorCol: Int, width: (Int) -> Int): Lead {
        if (box.text.isEmpty() || cursorRow !in box.first..box.last) return Lead(false, "")
        if (cursorRow == box.first && cursorCol <= box.start) return Lead(false, "")
        val end = cells(rows[cursorRow].trimEnd { it.isWhitespace() || it in BORDER || it == '⏎' }, width)
        val atEnd = cursorRow == box.last && cursorCol >= end
        return Lead(!atEnd, if (atEnd && cursorCol > end) "" else " ")
    }

    data class Lead(val toEnd: Boolean, val space: String)

    /** Width of [s] in cells. */
    fun cells(s: String, width: (Int) -> Int): Int {
        var n = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            n += maxOf(0, width(cp))
            i += Character.charCount(cp)
        }
        return n
    }
}
