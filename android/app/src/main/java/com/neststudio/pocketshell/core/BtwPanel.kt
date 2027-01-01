package com.neststudio.pocketshell.core

import com.termux.terminal.WcWidth

/**
 * Claude Code's side question panel (`/btw`), found on a screen's rows (pure logic, unit tested on captured screens).
 * Above the prompt, or, from 110 columns in fullscreen, beside the conversation:
 * ```
 * ╭──────────────────────────────✕─╮      conversation      │                    ✕
 * │ ❯ question                     │                        │ ❯ question
 * │ ● answer                       │                        │ ● answer
 * │ ↑ 3 more · ↓ 38 more           │                        │ ↓ 38 more
 * │ ────────────────────────────── │                        │────────────────────
 * │ ❯ Ask a side question ⏎        │                        │ ❯ Ask a side question ⏎
 * │   esc to go back · ctrl+x …    │                        │────────────────────
 * ╰────────────────────────────────╯                        │   esc to go back · …
 *
 * ──────────── (the main prompt)         ──────────────────────────────────────────
 * ```
 * Measured with 2.1.358: the wheel scrolls the panel under the pointer whether or not it has the focus, a click on
 * ✕ hides it (fullscreen), a click on "N more" does nothing but focus the panel, PgUp / PgDn move the focused panel by
 * exactly a page. All of it is checked strictly: text that only looks like "↓ 5 more" is no panel.
 */
object BtwPanel {
    /**
     * Rows are screen rows, columns cells, both from 0. [left]..[right]: the border columns. [close]: the ✕'s column.
     * [more]: the "N more" row or -1, [up] / [down]: its counts, [split]: the column between the two when both are
     * there. [inputEnd]: the row after the input. [top] and [close] are -1 for a panel whose top is off the screen.
     */
    data class Panel(
        val top: Int, val bottom: Int, val left: Int, val right: Int, val close: Int,
        val more: Int, val up: Int, val down: Int, val split: Int,
        val rule: Int, val input: Int, val inputEnd: Int, val hint: Int, val side: Boolean,
    ) {
        /** Text rows that scroll (at most; a row of tabs stays). */
        val page: Int get() = maxOf(1, more - top - 1)

        operator fun contains(row: Int) = row in top..bottom

        /** The panel's input has the cursor (screen cells from 0), so keys go to the panel. */
        fun focused(cursorRow: Int, cursorCol: Int) = cursorRow in input until inputEnd && cursorCol in left..right
    }

    private const val CLOSE = "✕×✖"
    private val MORE = Regex("""^(?:↑ (\d{1,6}) more)?(?: · )?(?:↓ (\d{1,6}) more)?$""")
    private val HINT = Regex("""^(?:esc to |ctrl\+x )""")
    /** The Enter sign at the end of the input's first row: only there while the panel has the focus. */
    private const val ENTER = '⏎'
    /** Blank rows between the panel and the main prompt's upper rule. */
    private const val GAP = 3

    /** A row by cells: the second cell of a wide character holds 0. */
    private fun grid(row: String): CharArray {
        val out = StringBuilder(row.length + 16)
        var i = 0
        while (i < row.length) {
            val cp = row.codePointAt(i)
            when (WcWidth.width(cp)) {
                1 -> out.append(row[i])
                2 -> out.append(row[i]).append('\u0000')
            }
            i += Character.charCount(cp)
        }
        return out.toString().toCharArray()
    }

    private fun CharArray.at(i: Int) = if (i in indices) this[i] else ' '
    private fun CharArray.text(from: Int, to: Int) = buildString { for (i in from until to) at(i).let { if (it != '\u0000') append(it) } }.trim()
    private fun CharArray.rule(from: Int, to: Int) = to - from >= 5 && (from until to).all { at(it) == '─' }

    /** The panel on [rows] (the whole screen), or null. [partial]: also one whose upper part is above the first row. */
    fun find(rows: List<String>, partial: Boolean = false): Panel? {
        if (rows.none { "─" in it && it.length >= 10 }) return null
        val cells = rows.map(::grid)
        return boxed(cells, partial) ?: beside(cells)
    }

    /** [rows] when they are a panel from its upper to its lower border and nothing else. */
    fun inner(rows: List<String>): Panel? =
        boxed(rows.map(::grid) + listOf("─".repeat(8).toCharArray()), false)?.takeIf { it.top == 0 && it.bottom == rows.size - 1 }

    private fun boxed(rows: List<CharArray>, partial: Boolean): Panel? {
        val bottom = rows.indexOfLast { it.at(0) == '╰' }
        if (bottom < 4) return null
        val end = rows[bottom].text(0, rows[bottom].size)
        val right = end.length - 1
        if (right < 20 || end[right] != '╯' || !rows[bottom].rule(1, right)) return null
        // The main prompt (or the dialog in its place) is right below: a panel quoted in the conversation is not.
        // Between them only blank rows, or a short notice at the right.
        val next = (bottom + 1..bottom + GAP + 1).firstOrNull { it < rows.size && rows[it].rule(0, 5) } ?: return null
        if ((bottom + 1 until next).any { r -> (0 until 10).any { rows[r].at(it) != ' ' } }) return null
        var top = bottom - 1
        while (top >= 0 && rows[top].at(0) == '│' && rows[top].at(right) == '│') top--
        var close = -1
        if (top >= 0) {
            val r = rows[top]
            if (r.at(0) != '╭' || r.at(right) != '╮') return null
            close = (1 until right).singleOrNull { r.at(it) != '─' } ?: return null
            if (r.at(close) !in CLOSE || right - close > 4) return null
        } else if (!partial) return null
        return inside(rows, top, bottom, 0, right, close, false)
    }

    private fun beside(rows: List<CharArray>): Panel? {
        val first = rows.firstOrNull() ?: return null
        val left = first.indexOfLast { it == '│' }
        if (left < 40) return null
        val mark = first.text(left + 1, first.size)
        if (mark.length != 1 || mark[0] !in CLOSE) return null
        val close = first.indexOfLast { it in CLOSE }
        if (close - left < 20) return null
        var end = 0
        while (end < rows.size && rows[end].at(left) == '│') end++
        if (end >= rows.size || !rows[end].rule(0, left + 1)) return null
        return inside(rows, 0, end - 1, left, maxOf(rows[end].indexOfLast { it == '─' } + 1, close + 1), close, true)
    }

    /** The parts between the border columns, from the bottom: hints, input, rule, "N more". */
    private fun inside(rows: List<CharArray>, top: Int, bottom: Int, left: Int, right: Int, close: Int, side: Boolean): Panel? {
        fun text(r: Int) = rows[r].text(left + 1, right)
        fun isRule(r: Int) = rows[r].let { if (side) it.rule(left + 1, right - 1) else it.rule(left + 2, right - 1) }
        val last = if (side) bottom else bottom - 1
        var hint = (last downTo maxOf(top + 3, last - 6)).firstOrNull { HINT.containsMatchIn(text(it)) } ?: return null
        while (hint > top + 3 && HINT.containsMatchIn(text(hint - 1))) hint-- // wrapped hints
        var inputEnd = hint
        if (side) {
            if (!isRule(hint - 1)) return null
            inputEnd = hint - 1
        }
        val rule = (inputEnd - 2 downTo maxOf(0, top + 1)).firstOrNull { isRule(it) } ?: return null
        val input = rule + 1
        if (rows[input].at(left + 2) !in "❯>") return null
        val m = (rule - 1).takeIf { it > top }?.let { MORE.matchEntire(text(it)) }?.takeIf { it.value.isNotEmpty() }
        val up = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val down = m?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val split = if (up > 0 && down > 0) rows[rule - 1].indexOfLast { it == '·' } else -1
        return Panel(top, bottom, left, right, close, if (m == null) -1 else rule - 1, up, down, split, rule, input, inputEnd, hint, side)
    }

    /** The panel's input as the prompt typed text goes to, or null when there is no panel or the main prompt has the focus. */
    fun prompt(rows: List<String>): PromptBox.Box? {
        val p = find(rows, partial = true) ?: return null
        val text = (p.input until p.inputEnd).map { grid(rows[it]).text(p.left + 1, p.right) }
        if (text.none { it.endsWith(ENTER) }) return null
        return PromptBox.Box(p.rule, p.input, p.inputEnd - 1,
            text.joinToString("\n") { it.trimEnd(ENTER, ' ') }.drop(1).trim(), start = p.left + 4)
    }

    // ---------------------------------------------------------------- what is sent

    /**
     * Wheel reports over the panel for [rows] ([rows] < 0: up). Claude Code speeds up when reports come 10 to 80 ms apart
     * (6 of them moved 111 rows), while n in one piece move n + 2 rows and one alone 3: so they go in one piece, at least
     * [WHEEL_GAP_MS] after the last. They never type anything, whatever has the focus.
     */
    fun scroll(p: Panel, rows: Int): ByteArray = wheel(p, maxOf(1, kotlin.math.abs(rows) - 2) * if (rows > 0) 1 else -1)

    /** Rows [scroll] really moves for [rows]: one report is 3. */
    fun moved(rows: Int): Int = if (rows > 0) maxOf(3, rows) else minOf(-3, rows)

    const val WHEEL_GAP_MS = 120L

    private fun wheel(p: Panel, n: Int): ByteArray =
        "\u001b[<${if (n > 0) 65 else 64};${p.left + 4};${p.rule + 1}M".repeat(kotlin.math.abs(n)).toByteArray()

    fun click(row: Int, col: Int): ByteArray = "\u001b[<0;${col + 1};${row + 1}M\u001b[<0;${col + 1};${row + 1}m".toByteArray()

    /** Ctrl+X x. Only for a panel that has the focus. */
    val CLOSE_KEYS: ByteArray = byteArrayOf(0x18, 'x'.code.toByte())

    /**
     * About a page on ([down]) or back. With the focus in the panel PgDn / PgUp, which move it by exactly what it shows;
     * else the wheel, as those keys would scroll the conversation.
     */
    fun page(p: Panel, down: Boolean, focused: Boolean): ByteArray = when {
        focused -> (if (down) "\u001b[6~" else "\u001b[5~").toByteArray()
        else -> scroll(p, if (down) p.page else -p.page)
    }

    enum class Tap { CLOSE, UP, DOWN, NONE }

    /**
     * What a tap means, on the program's row [row] and [col] columns from the panel's left border as it is drawn
     * [width] cells wide (the phone may draw it narrower).
     */
    fun tap(p: Panel, row: Int, col: Int, width: Int): Tap = when {
        row in p.top - 1..p.top + 1 && p.close >= 0 && col in width - 1 - (p.right - p.close) - CLOSE_REACH until width + 1 -> Tap.CLOSE
        p.more < 0 || row != p.more && row != p.rule || col !in 0 until width -> Tap.NONE
        p.up > 0 && (p.down == 0 || col < p.split - p.left) -> Tap.UP
        p.down > 0 -> Tap.DOWN
        else -> Tap.NONE
    }

    /** The ✕ is one cell: a finger this many cells beside it still means it. */
    private const val CLOSE_REACH = 3
}
