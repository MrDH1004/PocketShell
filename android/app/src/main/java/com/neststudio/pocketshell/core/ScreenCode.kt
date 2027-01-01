package com.neststudio.pocketshell.core

/** Code of an AI answer as it was written (`GET /api/sessions/{id}/code`). */
class CodeText(val text: String, val block: Boolean, val lang: String?) {
    /** Without prompt, blanks at the ends and hidden characters: what would run. */
    val command: String by lazy { CommandText.clean(Commands.withoutPrompt(text)).text }
    val shell: Commands.Shell? by lazy { Commands.shellOf(CommandText.clean(text).text, block, lang) }
    internal val visible: String by lazy { CommandText.visible(text) }

    /** Where each character of [visible] stands in [text]. */
    internal val places: IntArray by lazy {
        val out = IntArray(visible.length)
        var n = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val len = Character.charCount(cp)
            if (!CommandText.isSpace(cp) && !CommandText.invisible(cp)) for (k in 0 until len) out[n++] = i + k
            i += len
        }
        out
    }

    companion object {
        /** The cursor and the code of an answer of `GET …/code`; null when nothing changed or there is none. */
        fun parse(json: String): Pair<String, List<CodeText>>? {
            val o = org.json.JSONObject(json)
            val list = o.optJSONArray("code") ?: return null
            return o.getString("cursor") to (0 until list.length()).map { i ->
                list.getJSONObject(i).let { CodeText(it.getString("text"), it.optBoolean("block"), if (it.isNull("lang")) null else it.optString("lang").ifEmpty { null }) }
            }
        }
    }
}

/** The screen as cells with their colours, for finding code an AI CLI wrapped and indented. */
class ScreenRow(val cells: List<Cell>, val wrapped: Boolean) {
    /** [color]: as the emulator stores it. */
    class Cell(val text: String, val col: Int, val width: Int, val color: Int) {
        val blank = text.codePointAt(0).let { CommandText.isSpace(it) || CommandText.invisible(it) || it == 0 }
        val end get() = col + width
    }

    val used: List<Cell> by lazy { cells.filter { !it.blank } }
    val blank get() = used.isEmpty()
    val indent get() = used.firstOrNull()?.col ?: 0
    val end get() = used.lastOrNull()?.end ?: 0
    val text: String by lazy { textOf(0, Int.MAX_VALUE) }

    /** The characters from column [from] until [to], trailing blanks left out. */
    fun textOf(from: Int, to: Int): String = cells.filter { it.col in from until to }.joinToString("") { it.text }.trimEnd()

    companion object {
        /** [text] in cells, each character's colour from [color] (by column). */
        fun of(text: String, wrapped: Boolean, width: (Int) -> Int, color: (Int) -> Int): ScreenRow {
            val cells = ArrayList<Cell>(text.length)
            var col = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val s = text.substring(i, i + Character.charCount(cp))
                i += s.length
                val w = width(cp)
                if (w <= 0 && cells.isNotEmpty()) {
                    val c = cells.removeAt(cells.size - 1)
                    cells += Cell(c.text + s, c.col, c.width, c.color)
                    continue
                }
                cells += Cell(s, col, maxOf(1, w), color(col))
                col += maxOf(1, w)
            }
            return ScreenRow(cells, wrapped)
        }
    }
}

/** How a program's line goes on in the next row. */
enum class RowBreak { LINE, SPACE, NONE }

/** One row of a wrapped text, between the columns [left] and [right] it may fill. */
class WrapRow(val cells: List<ScreenRow.Cell>, val left: Int, val right: Int, private val wrapped: Boolean = false) {
    val start = cells.first().col
    val end = cells.last().end
    private val words: Pair<Int, Int> = run {
        var first = 0
        for (i in cells.indices) { if (i > 0 && cells[i].col > cells[i - 1].end) break; first += cells[i].width }
        var last = 0
        for (i in cells.indices.reversed()) { if (i < cells.size - 1 && cells[i].end < cells[i + 1].col) break; last += cells[i].width }
        first to last
    }

    /**
     * Was the line broken between this row and [next] only because it was full, and did that eat a space? A word is cut
     * only when it is longer than a whole row; [reflowed]: also when the line held little before it ([Reflow]).
     */
    fun to(next: WrapRow, slack: Int = 0, reflowed: Boolean = false): RowBreak {
        // The terminal's own wrap; a row that starts with a blank is the program's.
        if (wrapped && next.start == 0) return if (end + next.cells.first().width > right) RowBreak.NONE else RowBreak.SPACE
        if (end + 1 + next.words.first <= right - slack) return RowBreak.LINE
        val full = end + next.cells.first().width > right - slack
        val long = words.second + next.words.first > right - slack - next.start
        val little = reflowed && (end - words.second - left) * 3 < right - left
        return if (full && (long || little)) RowBreak.NONE else RowBreak.SPACE
    }
}

/** What a tap on a command in an AI answer means. */
data class CommandHit(
    val text: String,
    val shell: Commands.Shell,
    /** The answer's own text; else the rows put together, which may have a space too many or too few. */
    val exact: Boolean,
    /** Hidden characters that were left out. */
    val hidden: Int,
)

/**
 * The command under a tap on an AI CLI's screen. The rows do not say whether a line break stands for a space, so the
 * characters that can be seen are looked up in the answer as it was written; the rows are joined only when that fails.
 */
object ScreenCode {
    private const val REACH = 80
    private const val BARS = "▎▏▌│┃"
    private const val MIN_CUT = 12

    /** The rows a text can run over, each with the columns it may use: a table cell, or all of them. */
    private class Region(val rows: List<Pair<Int, WrapRow>>, val firstRow: Int)

    private class Glyphs(region: Region) {
        val cells = ArrayList<ScreenRow.Cell>()
        val rows = ArrayList<Int>()
        /** First and last cell of its row here. */
        val starts = ArrayList<Boolean>()
        val ends = ArrayList<Boolean>()
        private val at = ArrayList<Int>()
        val text: String

        init {
            val s = StringBuilder()
            for ((r, row) in region.rows) row.cells.forEachIndexed { i, c ->
                for (x in c.text) if (!CommandText.invisible(x.code) || x.isSurrogate()) { s.append(x); at += cells.size }
                cells += c
                rows += r
                starts += i == 0
                ends += i == row.cells.size - 1
            }
            text = s.toString()
        }

        fun glyph(char: Int) = at[char]
        fun char(glyph: Int) = at.binarySearch(glyph).let { var i = it; while (i > 0 && at[i - 1] == glyph) i--; i }
    }

    fun find(rows: List<ScreenRow>, columns: Int, row: Int, col: Int, codes: List<CodeText>, slack: Int = 0, reflowed: Boolean = false): CommandHit? {
        val region = region(rows, columns, row, col) ?: return null
        val g = Glyphs(region)
        // On a space: both neighbours belong to it.
        val right = g.cells.indices.firstOrNull { g.rows[it] == row && g.cells[it].end > col } ?: return null
        val left = if (g.cells[right].col <= col) right else (right - 1).takeIf { it >= 0 && g.rows[it] == row } ?: return null

        val found = codes.filter { it.shell != null && it.visible.isNotEmpty() }.mapNotNull { c -> at(g, region, c, left, right)?.let { c to it } }
        val longest = found.maxOfOrNull { it.second.last - it.second.first }
        val best = found.filter { it.second.last - it.second.first == longest }
        if (best.distinctBy { it.first.command }.size == 1) {
            val code = (best.firstOrNull { it.first.lang != null } ?: best.first()).first
            return CommandHit(code.command, code.shell ?: return null, true, CommandText.clean(code.text).removed)
        }
        val span = best.firstOrNull()?.second ?: run(g, region, left, right, slack, reflowed)
        val guess = span?.let { join(region, g, it, slack, reflowed) }
            ?.let { t -> Commands.shellOf(t)?.let { t to it } } ?: paragraph(region, row, slack, reflowed) ?: return null
        val clean = CommandText.clean(Commands.withoutPrompt(guess.first))
        return CommandHit(clean.text, guess.second, false, clean.removed)
    }

    private fun region(rows: List<ScreenRow>, columns: Int, row: Int, col: Int): Region? {
        val tapped = rows.getOrNull(row) ?: return null
        if (tapped.blank) return null
        val bars = tapped.cells.filter { it.text == "│" }
        val l = bars.lastOrNull { it.col < col }?.col
        val r = bars.firstOrNull { it.col > col }?.col
        if (l != null && r != null) {
            fun inCell(i: Int) = rows.getOrNull(i)?.takeIf { x -> x.cells.any { it.col == l && it.text == "│" } && x.cells.any { it.col == r && it.text == "│" } }
            var from = row
            while (inCell(from - 1) != null) from--
            val out = ArrayList<Pair<Int, WrapRow>>()
            var i = from
            while (true) {
                val x = inCell(i) ?: break
                val cells = x.used.filter { it.col > l && it.end <= r }
                if (cells.isNotEmpty()) out += i to WrapRow(cells, l + 2, r - 1)
                i++
            }
            return Region(out, from)
        }
        val from = maxOf(0, row - REACH)
        val out = (from..minOf(rows.size - 1, row + REACH)).mapNotNull { i ->
            val used = rows[i].used.let { u -> if (u.isNotEmpty() && u[0].text in BARS && rows[i].cells.count { it.text == u[0].text } == 1) u.drop(1) else u }
            if (used.isEmpty()) null else i to WrapRow(used, used[0].col, columns, rows[i].wrapped)
        }
        return Region(out, from)
    }

    /** Where [code] stands on the screen around the tapped glyphs, as a range of glyphs. */
    private fun at(g: Glyphs, region: Region, code: CodeText, left: Int, right: Int): IntRange? {
        val s = code.visible
        val a = g.char(left)
        val b = g.char(right)
        if (s.isEmpty()) return null
        var i = g.text.indexOf(s, maxOf(0, b - s.length + 1))
        while (i in 0..a) {
            val range = g.glyph(i)..g.glyph(i + s.length - 1)
            if (i + s.length > b && stands(g, region, range, code.block)) return range
            i = g.text.indexOf(s, i + 1)
        }
        // Its beginning is above the top of what there is.
        if (region.rows.firstOrNull()?.first != region.firstRow || region.firstRow != 0 || s.length <= MIN_CUT) return null
        val tail = s.takeLast(MIN_CUT)
        i = g.text.indexOf(tail)
        while (i >= 0) {
            val end = i + tail.length
            if (end > b && end < s.length && s.endsWith(g.text.substring(0, end)) && stands(g, region, 0..g.glyph(end - 1), code.block)) return 0..g.glyph(end - 1)
            i = g.text.indexOf(tail, i + 1)
        }
        return null
    }

    /** A block fills its rows. Inline code has a colour of its own, which ends where it does. */
    private fun stands(g: Glyphs, region: Region, range: IntRange, block: Boolean): Boolean {
        if (block) return (range.first == 0 || g.starts[range.first]) && g.ends[range.last]
        val color = g.cells[range.first].color
        if (isBody(color) || g.cells[range.last].color != color) return false
        fun goesOn(a: Int, b: Int) = a >= 0 && b < g.cells.size && g.cells[a].color == g.cells[b].color &&
            (g.rows[a] == g.rows[b] || g.rows[b] == g.rows[a] + 1 && rowOf(region, g.rows[a]).to(rowOf(region, g.rows[b])) != RowBreak.LINE)
        return !goesOn(range.first - 1, range.first) && !goesOn(range.last, range.last + 1)
    }

    private fun rowOf(region: Region, row: Int): WrapRow = region.rows.first { it.first == row }.second

    /** The terminal's own text colours: default, black, white and the greys. */
    internal fun isBody(color: Int): Boolean =
        if (color ushr 24 == 0xFF) { val r = color shr 16 and 255; val g = color shr 8 and 255; val b = color and 255; maxOf(r, g, b) - minOf(r, g, b) < 24 }
        else color == 0 || color == 7 || color == 8 || color == 15 || color in 232..255 || color >= 256

    /** The glyphs of one colour around the tap, over the rows the program wrapped. */
    private fun run(g: Glyphs, region: Region, left: Int, right: Int, slack: Int, reflowed: Boolean): IntRange? {
        val color = g.cells[left].color
        if (isBody(color) || g.cells[right].color != color) return null
        fun joined(a: Int, b: Int) = g.cells[a].color == color && g.cells[b].color == color &&
            (g.rows[a] == g.rows[b] || g.rows[b] == g.rows[a] + 1 && rowOf(region, g.rows[a]).to(rowOf(region, g.rows[b]), slack, reflowed) != RowBreak.LINE)
        var from = left
        while (from > 0 && joined(from - 1, from)) from--
        var to = right
        while (to < g.cells.size - 1 && joined(to, to + 1)) to++
        return from..to
    }

    private fun join(region: Region, g: Glyphs, range: IntRange, slack: Int, reflowed: Boolean): String {
        val out = StringBuilder()
        for (i in range) {
            if (i > range.first) {
                if (g.rows[i] == g.rows[i - 1]) repeat(g.cells[i].col - g.cells[i - 1].end) { out.append(' ') }
                else if (rowOf(region, g.rows[i - 1]).to(rowOf(region, g.rows[i]), slack, reflowed) != RowBreak.NONE) out.append(' ')
            }
            out.append(g.cells[i].text)
        }
        return out.toString()
    }

    private val MARKER = Regex("""^(?:[-*•●⏺⎿>›❯✻※]|\d{1,3}[.)])(?:\s|$)""")
    private val QUOTED = Regex(""""[^"]*"|'[^']*'""")

    /** Rows between two blank ones that hold nothing but commands: a code block, told by its words alone. */
    private fun paragraph(region: Region, row: Int, slack: Int, reflowed: Boolean): Pair<String, Commands.Shell>? {
        val at = region.rows.indexOfFirst { it.first == row }
        if (at < 0) return null
        var from = at
        while (from > 0 && region.rows[from - 1].first == region.rows[from].first - 1) from--
        var to = at
        while (to < region.rows.size - 1 && region.rows[to + 1].first == region.rows[to].first + 1) to++
        if (from == 0 && region.rows[0].first > 0 || to - from > 20) return null
        val rows = region.rows.subList(from, to + 1).map { it.second }
        val left = rows.minOf { it.start }
        val out = StringBuilder()
        rows.forEachIndexed { i, r ->
            val text = textOf(r)
            if (MARKER.containsMatchIn(text) || text.any { it in '\u2500'..'\u259F' }) return null
            when (if (i == 0) RowBreak.LINE else rows[i - 1].to(r, slack, reflowed)) {
                RowBreak.LINE -> { if (i > 0) out.append('\n'); out.append(" ".repeat(r.start - left)) }
                RowBreak.SPACE -> out.append(' ')
                RowBreak.NONE -> {}
            }
            out.append(text)
        }
        val text = out.toString()
        if (text.last() in ".:?!…" || QUOTED.replace(text, "").any { it in '가'..'힣' }) return null
        if (text.lines().any { !it.startsWith(" ") && Commands.shellOf(it) == null }) return null
        return Commands.shellOf(text)?.let { text to it }
    }

    internal fun textOf(r: WrapRow): String = buildString {
        r.cells.forEachIndexed { i, c ->
            if (i > 0) repeat(c.col - r.cells[i - 1].end) { append(' ') }
            append(c.text)
        }
    }
}
