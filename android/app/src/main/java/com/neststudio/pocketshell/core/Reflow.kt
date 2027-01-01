package com.neststudio.pocketshell.core

import com.termux.terminal.WcWidth

/**
 * Lays PC console rows out for the phone's width. An external console keeps the PC window's size (a maximized
 * window is 200+ columns), so instead of shrinking the font until it fits, the phone shows it at the user's font and
 * re-flows the rows:
 *
 * 1. Text the PC program word-wrapped at the PC width (a paragraph split over several rows, continuation rows
 *    indented) is joined back into one logical line ([joins]), so it can be wrapped again at the phone width instead
 *    of leaving a short tail per PC row.
 * 2. A single row wider than the phone first loses padding: the longest run of one repeated filler cell (spaces,
 *    box-drawing horizontals) is shortened, so window-wide rules and boxes ("╭────╮", "│ > text        │") fit.
 * 3. Whatever is still too wide wraps at word boundaries onto further lines, with a hanging indent (the text column
 *    after a "- " / "● " / "⎿" marker, or the PC continuation indent), colors carried over.
 *
 * Row bodies are host VtFrame text: full SGR runs (`ESC[0;fg;bg…m`) followed by one character per cell (a wide char
 * once, 2 cells wide). The PC cursor column is mapped through every step.
 */
object Reflow {
    /**
     * [cursorLine] is the index in [lines] holding the cursor (-1 = none), [cursorCol] its 1-based column. [from]: for a
     * side question panel, the index of the PC row each line came from.
     */
    class Result(val lines: List<String>, val cursorLine: Int, val cursorCol: Int, val from: List<Int>? = null)

    /** What [joins] needs to know about one row, cheap to cache per row body. */
    class RowInfo(
        /** Width in cells without trailing blanks. */
        val width: Int,
        /** Leading blank cells (= width when the row is blank). */
        val indent: Int,
        /** Column where the text starts after a list/tool marker ("- ", "● ", "⎿  "), else [indent]. */
        val textStart: Int,
        val firstWord: Int,
        val lastWord: Int,
        /** Starts with a marker or box-drawing char: a new item, never a continuation. */
        val startsBlock: Boolean,
        /** Ends with a box-drawing char (a box or rule row). */
        val endsBlock: Boolean,
        /** Starts with a line number (code / diff view): whitespace matters, never joined onto. */
        val numbered: Boolean = false,
        /** First word is a diff sign glued to text ("+parent)"): a diff view's own wrapped continuation. */
        val gutter: Boolean = false,
        /** The last word holds a wide (CJK) character: an ordinary word, however many cells it takes. */
        val lastWordWide: Boolean = false,
        /**
         * Diff / code view row with a line number: the sign after "number " ('+', '-', or ' ' for context) and its
         * column; -1 when the row has none. Rows of that source line the PC program wrapped follow without a number.
         */
        val headSign: Char = ' ',
        val headSignCol: Int = -1,
        /** First non-blank character (0 when blank). */
        val lead: Char = '\u0000',
    ) {
        val blank: Boolean get() = indent >= width
    }

    private class Cell(var text: String, val width: Int, val sgr: String, val pcCol: Int) {
        var cursor = false
        val space: Boolean get() = text == " " || text == " "
    }

    private const val FILLERS = "  ─━═-"
    private val MARKERS = setOf("-", "*", "+", "•", "●", "⏺", "⎿", "└", "├", ">", "❯", "✻", "※", "✓", "✗")
    private val NUMBERED = Regex("\\d{1,3}[.)]")
    private val LINE_NUMBER = Regex("\\d{1,5}")

    /** The PC program may wrap a little short of the window edge (right padding). */
    private const val WRAP_SLACK = 2

    /** [cursorCol] = 1-based PC column of the cursor on this row, 0 when the cursor is not on it. */
    fun layout(body: String, cols: Int, cursorCol: Int = 0): Result =
        layoutGroup(listOf(body), cols, if (cursorCol > 0) 0 else -1, cursorCol)

    /**
     * Lays out [bodies], consecutive PC rows that [joins] says form one logical line (a single row is a group of
     * one). [cursorRow] is the index in [bodies] holding the cursor (-1 = none), [cursorCol] its 1-based PC column.
     */
    fun layoutGroup(bodies: List<String>, cols: Int, cursorRow: Int = -1, cursorCol: Int = 0): Result {
        if (cols <= 0) return Result(listOf(bodies.joinToString("")), if (cursorRow >= 0) 0 else -1, cursorCol)
        if (bodies.size >= 5 && bodies[0].contains('╭')) layoutPanel(bodies, cols, cursorRow, cursorCol)?.let { return it }
        if (bodies.size >= 2 && bodies.all { isTableRow(info(it)) }) {
            if (cursorRow < 0) layoutTable(bodies, cols)?.let { return it }
            // Not a table that needs (or can take) a new layout: each row on its own, as before.
            val lines = ArrayList<String>()
            var cl = -1
            var cc = 0
            bodies.forEachIndexed { r, b ->
                val res = layoutGroup(listOf(b), cols, if (r == cursorRow) 0 else -1, if (r == cursorRow) cursorCol else 0)
                if (res.cursorLine >= 0) {
                    cl = lines.size + res.cursorLine
                    cc = res.cursorCol
                }
                lines.addAll(res.lines)
            }
            return Result(lines, cl, cc)
        }
        val first = parse(bodies[0])
        if (cursorRow == 0 && cursorCol > 0) markCursor(first, cursorCol - 1)
        if (bodies.size == 1) {
            val inf0 = info(first)
            // A diff / code row's text starts after its sign (its own indentation is code, not a hanging indent).
            val textCol = if (inf0.blank) 0 else if (inf0.headSign != ' ' && inf0.headSignCol >= 0) inf0.headSignCol + 1 else inf0.textStart
            val hang = minOf(textCol, cols / 3)
            squeeze(first, cols)
            return wrap(first, cols, hang, textCol)
        }
        var head = info(first)
        if (head.headSignCol < 0 && !head.numbered && head.indent >= 4 && (head.lead == '+' || head.lead == '-')) {
            val dh = asDiffHead(head) // a headless diff run (ConsoleHistory only groups those that qualify)
            if (diffContinues(dh, info(bodies[1]))) head = dh
        }
        if (head.headSignCol >= 0 && diffContinues(head, info(bodies[1]))) {
            val rows = ArrayList<ArrayList<Cell>>()
            rows.add(first)
            for (r in 1 until bodies.size) {
                val row = parse(bodies[r])
                if (cursorRow == r && cursorCol > 0) markCursor(row, cursorCol - 1)
                rows.add(row)
            }
            return layoutDiff(head, rows, cols)
        }
        val cells = ArrayList(first)
        var prev = head
        for (r in 1 until bodies.size) {
            val row = parse(bodies[r])
            if (cursorRow == r && cursorCol > 0) markCursor(row, cursorCol - 1)
            val inf = info(row)
            while (cells.isNotEmpty() && cells.last().space && !cells.last().cursor) cells.removeAt(cells.size - 1)
            // A long token (path, URL) cut at the window edge continues without a space; words get one back. Korean
            // words reach that many cells quickly (two per syllable) and are words all the same.
            if (prev.lastWord < LONG_TOKEN || prev.lastWordWide) cells.add(Cell(" ", 1, "", -1))
            var k = 0
            while (k < row.size && row[k].space && !row[k].cursor) k++
            for (i in k until row.size) cells.add(row[i])
            prev = inf
        }
        val hang = minOf(info(parse(bodies[1])).indent, cols / 3)
        return wrap(cells, cols, hang)
    }

    private const val LONG_TOKEN = 12

    /**
     * True when [next] continues [prev]: the PC program word-wrapped one line over both rows. That is the case when
     * [prev] is long and [next]'s first word would not have fitted after it on a [pcCols]-wide row, neither row is
     * part of a box or rule, [next] is not a new list item and is indented at least as far as [prev].
     */
    fun joins(prev: RowInfo, next: RowInfo, pcCols: Int): Boolean {
        if (pcCols <= 0 || prev.blank || next.blank) return false
        if (prev.endsBlock || next.startsBlock) return false
        if (prev.numbered || next.gutter) return false // code: a wrapped code line keeps its own rows
        if (prev.width * 4 < pcCols * 3) return false
        if (next.indent < prev.indent) return false
        return prev.width + 1 + next.firstWord > pcCols - WRAP_SLACK
    }

    /** First row of the logical line (joined PC rows) that row [idx] belongs to. */
    fun groupStart(idx: Int, pcCols: Int, row: (Int) -> RowInfo): Int {
        tableStart(idx, row).let { if (it >= 0) return it }
        diffHead(idx, pcCols, row).let { if (it >= 0) return it }
        var s = idx
        while (s > 0 && idx - s < MAX_GROUP && joins(row(s - 1), row(s), pcCols)) s--
        return s
    }

    /**
     * First row of the box-drawn table that row [idx] belongs to (rows above it with the same indent and width, up to
     * its top border), so the table is laid out as a whole (layoutTable). -1 when [idx] is not a table row.
     */
    private fun tableStart(idx: Int, info: (Int) -> RowInfo): Int {
        val row = info(idx)
        if (!isTableRow(row)) return -1
        var s = idx
        while (s > 0 && idx - s < MAX_TABLE && !isTableTop(info(s))) {
            val above = info(s - 1)
            if (!isTableRow(above) || above.indent != row.indent || above.width != row.width) break
            s--
        }
        return if (s < idx) s else -1
    }

    /**
     * First row of the diff / code line that row [idx] continues (diffContinues): its numbered row, or, when
     * that has left the history (Claude Code redraws its screen), the first of a run of rows with the same sign in
     * the same column cut at the same width (headlessDiff). -1 when none.
     */
    private fun diffHead(idx: Int, pcCols: Int, info: (Int) -> RowInfo): Int {
        val row = info(idx)
        if (row.blank || row.numbered) return -1
        val signed = row.lead == '+' || row.lead == '-'
        var k = idx
        while (k > 0 && idx - k < MAX_GROUP) {
            val above = info(k - 1)
            if (above.numbered) {
                if (above.headSignCol >= 0 && (k..idx).all { diffContinues(above, info(it)) }) return k - 1
                break
            }
            if (above.blank || above.indent != row.indent || (signed && above.lead != row.lead)) break
            k--
        }
        if (k == idx) return -1
        return if (headlessDiff((k..idx).map { info(it) }, pcCols)) k else -1
    }

    private const val MAX_GROUP = 60
    private const val MAX_TABLE = 200

    fun info(body: String): RowInfo = info(parse(body))

    private fun info(cells: List<Cell>): RowInfo {
        var end = cells.size
        while (end > 0 && cells[end - 1].space) end--
        var width = 0
        for (i in 0 until end) width += cells[i].width
        var k = 0
        var indent = 0
        while (k < end && cells[k].space) {
            indent += cells[k].width
            k++
        }
        var firstWord = 0
        var m = k
        val word = StringBuilder()
        while (m < end && !cells[m].space) {
            firstWord += cells[m].width
            word.append(cells[m].text)
            m++
        }
        var lastWord = 0
        var e = end - 1
        var lastWordWide = false
        while (e >= k && !cells[e].space) {
            lastWord += cells[e].width
            if (cells[e].width == 2) lastWordWide = true
            e--
        }
        val w = word.toString()
        val numbered = LINE_NUMBER.matches(w)
        val gutter = w.length >= 2 && (w[0] == '+' || w[0] == '-') && w[1] != w[0]
        val isMarker = w in MARKERS || NUMBERED.matches(w) || numbered
        val firstBox = k < end && isBox(cells[k].text)
        val lastBox = end > 0 && isBox(cells[end - 1].text)
        var textStart = indent
        if (isMarker && m < end) {
            var col = indent + firstWord
            var n = m
            while (n < end && cells[n].space) {
                col += cells[n].width
                n++
            }
            textStart = col
        }
        var headSign = ' '
        var headSignCol = -1
        if (numbered && m + 1 < end && cells[m].space && cells[m + 1].text.let { it == "+" || it == "-" || it == " " }) {
            headSign = cells[m + 1].text[0]
            headSignCol = indent + firstWord + 1
        }
        val lead = if (k < end) cells[k].text[0] else '\u0000'
        return RowInfo(width, indent, textStart, firstWord, lastWord, isMarker || firstBox, lastBox, numbered, gutter, lastWordWide,
            headSign, headSignCol, lead)
    }

    /**
     * True when [row] is part of the source line [head] (a numbered diff / code row) that the PC program cut at its
     * own width (Claude Code cuts diff text at a fixed column, mid-word, and repeats the sign): an added / removed
     * line continues with the same sign in the sign column, a context line with text at the text column. Such rows
     * carry no line number of their own.
     */
    fun diffContinues(head: RowInfo, row: RowInfo): Boolean {
        if (head.headSignCol < 0 || row.blank || row.numbered) return false
        return if (head.headSign == ' ') row.indent == head.headSignCol + 1
        else row.indent == head.headSignCol && row.lead == head.headSign
    }

    /**
     * True when [rows] (same indent, same leading '+' / '-') look like the cut rows of one diff line whose numbered
     * row is gone: indented, and every row but the last long and within [WRAP_SLACK] cells of the longest (a list of
     * "- item" rows does not end at one column).
     */
    fun headlessDiff(rows: List<RowInfo>, pcCols: Int): Boolean {
        if (rows.size < 2 || pcCols <= 0) return false
        val first = rows[0]
        if (first.indent < 4 || (first.lead != '+' && first.lead != '-')) return false
        val full = rows.maxOf { it.width }
        return rows.dropLast(1).all { it.width >= full - WRAP_SLACK && it.width * 4 >= pcCols * 3 }
    }

    /** [info] of the first row of a headless diff run as if it were the numbered row (sign in its indent column). */
    private fun asDiffHead(i: RowInfo): RowInfo = RowInfo(i.width, i.indent, i.textStart, i.firstWord, i.lastWord,
        i.startsBlock, i.endsBlock, i.numbered, i.gutter, i.lastWordWide, i.lead, i.indent, i.lead)

    /**
     * Joins a diff / code line cut over [rows] (see [diffContinues]) back into one: continuation rows lose their
     * indent and sign, the pieces are put together as they were cut (a space only where the cut ate one, i.e. a row
     * ending short of the others), then wrapped at [cols] under the text column.
     */
    private fun layoutDiff(head: RowInfo, rows: List<ArrayList<Cell>>, cols: Int): Result {
        val content = head.headSignCol + 1
        fun width(r: List<Cell>): Int {
            var end = r.size
            while (end > 0 && r[end - 1].space && !r[end - 1].cursor) end--
            return r.subList(0, end).sumOf { it.width }
        }
        val widths = rows.map(::width)
        val full = widths.maxOrNull() ?: 0 // the cut width (a last row longer than the others shows it too)
        val cells = ArrayList(rows[0])
        for (r in 1 until rows.size) {
            val part = rows[r].filter { it.pcCol >= content }
            while (cells.isNotEmpty() && cells.last().space && !cells.last().cursor) cells.removeAt(cells.size - 1)
            val short = full - widths[r - 1]
            val first = part.firstOrNull()
            // One cell short before a wide char: either that char did not fit or a space was cut, the widths cannot
            // tell. After a narrow char (Latin, punctuation) it was a space; between wide chars it is mostly the middle
            // of a Korean word (measured on real Claude Code diffs), so no space: splitting a word reads worse.
            val ambiguous = short == 1 && first?.width == 2 && cells.lastOrNull()?.width == 2
            if (short > 0 && first != null && !first.space && !ambiguous) cells.add(Cell(" ", 1, "", -1))
            cells.addAll(part)
        }
        return wrap(cells, cols, minOf(content, cols / 3), content)
    }

    private fun isBox(text: String): Boolean = text.isNotEmpty() && text[0] in '─'..'▟'

    private const val TABLE_LEFT = "┌│├└"
    private const val TABLE_VERT = "│┌┐└┘├┤┬┴┼"

    /** A row of a box-drawn table (Claude Code markdown tables): starts with ┌ │ ├ └ and ends with a box char. */
    fun isTableRow(i: RowInfo): Boolean = i.startsBlock && i.endsBlock && i.lead in TABLE_LEFT

    /** A table's top border row. */
    fun isTableTop(i: RowInfo): Boolean = i.lead == '┌'

    /**
     * Lays out the rows of a box-drawn table (every row [isTableRow], same column edges) again at [cols]: the PC
     * program sized the columns for the PC width, and squeezing each row on its own shrinks the border's longest
     * run but not the cells' inner padding, so the columns stop lining up and text rows wrap. The cell text of each
     * table row (the PC rows between two borders) is joined, the columns are narrowed widest first, and the text is
     * wrapped inside its column. Null when the table already fits, is not a table of 2+ columns, or cannot fit.
     */
    private fun layoutTable(bodies: List<String>, cols: Int): Result? {
        val rows = bodies.map(::parse)
        if (rows.all { r -> r.sumOf { it.width } <= cols }) return null
        val edges = rows[0].filter { it.text.length == 1 && it.text[0] in TABLE_VERT }.map { it.pcCol }
        if (edges.size < 3) return null
        val byCol = rows.map { r -> r.associateBy { it.pcCol } }
        if (byCol.any { m -> edges.any { e -> m[e]?.text?.let { it.length == 1 && it[0] in TABLE_VERT } != true } }) return null
        val n = edges.size - 1
        // Table rows: a border (its edge cells) or the joined text of each column; bar = the row's own edge cells.
        class TRow(val border: Boolean, val bar: List<Cell>, val text: List<ArrayList<Cell>>)
        val table = ArrayList<TRow>()
        var open = false
        for ((ri, r) in rows.withIndex()) {
            val bar = edges.map { byCol[ri][it]!! }
            val border = r.any { it.text == "─" } && r.all { it.space || isBox(it.text) }
            if (border) {
                table.add(TRow(true, bar, emptyList()))
                open = false
                continue
            }
            if (!open) table.add(TRow(false, bar, List(n) { ArrayList() }))
            open = true
            for (c in 0 until n) {
                val part = r.filter { it.pcCol > edges[c] && it.pcCol < edges[c + 1] }.dropWhile { it.space }.dropLastWhile { it.space }
                val text = table.last().text[c]
                if (part.isNotEmpty() && text.isNotEmpty()) text.add(Cell(" ", 1, part[0].sgr, -1))
                text.addAll(part)
            }
        }
        val natural = IntArray(n) { c -> maxOf(1, table.filter { !it.border }.maxOfOrNull { t -> t.text[c].sumOf { it.width } } ?: 1) }
        val fixed = 3 * n + 1 // edges and one space of padding on each side of a cell
        var indent = edges[0]
        if (indent + fixed + natural.sum() > cols) indent = 0
        val avail = cols - indent - fixed
        val w = natural.copyOf()
        while (w.sum() > avail) {
            val c = w.indices.maxByOrNull { w[it] }!!
            if (w[c] <= 2) return null // too many columns for the phone
            w[c]--
        }
        val lines = ArrayList<String>()
        val pad = " ".repeat(indent)
        for (t in table) {
            if (t.border) {
                val line = ArrayList<Cell>()
                for (c in 0 until n) {
                    line.add(t.bar[c])
                    repeat(w[c] + 2) { line.add(Cell("─", 1, t.bar[c].sgr, -1)) }
                }
                line.add(t.bar[n])
                lines.add(pad + emit(line))
                continue
            }
            val wrapped = (0 until n).map { wrapCell(t.text[it], w[it]) }
            for (k in 0 until wrapped.maxOf { it.size }) {
                val line = ArrayList<Cell>()
                for (c in 0 until n) {
                    val sgr = t.bar[c].sgr
                    line.add(Cell("│", 1, sgr, -1))
                    line.add(Cell(" ", 1, sgr, -1))
                    val part = wrapped[c].getOrElse(k) { emptyList() }
                    line.addAll(part)
                    repeat(w[c] - part.sumOf { it.width } + 1) { line.add(Cell(" ", 1, sgr, -1)) }
                }
                line.add(Cell("│", 1, t.bar[n].sgr, -1))
                lines.add(pad + emit(line))
            }
        }
        return Result(lines, -1, 0)
    }

    /** [cells] (one cell's text) word-wrapped at [width]; a word wider than that is cut. Always at least one line. */
    private fun wrapCell(cells: List<Cell>, width: Int): List<List<Cell>> {
        val out = ArrayList<List<Cell>>()
        var line = ArrayList<Cell>()
        var lw = 0
        var i = 0
        while (i < cells.size) {
            var j = i
            while (j < cells.size && !cells[j].space) j++
            val word = cells.subList(i, j)
            val ww = word.sumOf { it.width }
            if (line.isNotEmpty() && lw + 1 + ww <= width) {
                line.add(Cell(" ", 1, word[0].sgr, -1))
                line.addAll(word)
                lw += 1 + ww
            } else {
                if (line.isNotEmpty() && ww <= width) {
                    out.add(line)
                    line = ArrayList()
                    lw = 0
                } else if (line.isNotEmpty()) {
                    line.add(Cell(" ", 1, word[0].sgr, -1))
                    lw++
                }
                for (c in word) {
                    if (lw + c.width > width && line.isNotEmpty()) {
                        out.add(line)
                        line = ArrayList()
                        lw = 0
                    }
                    line.add(c)
                    lw += c.width
                }
            }
            i = j
            while (i < cells.size && cells[i].space) i++
        }
        if (line.isNotEmpty() || out.isEmpty()) out.add(line)
        return out
    }

    /** Cells as text with their SGR runs (like [wrap]). */
    private fun emit(cells: List<Cell>): String {
        val sb = StringBuilder()
        var sgr = ""
        for (c in cells) {
            if (c.sgr != sgr) {
                sb.append(c.sgr.ifEmpty { "\u001b[0m" })
                sgr = c.sgr
            }
            sb.append(c.text)
        }
        return sb.toString()
    }

    /**
     * Claude Code's side question panel ([BtwPanel]; [bodies] is exactly the panel) narrowed to [cols]: its text is laid
     * out again inside the border, so a row wraps inside the box instead of past its right edge.
     */
    private fun layoutPanel(bodies: List<String>, cols: Int, cursorRow: Int, cursorCol: Int): Result? {
        val p = BtwPanel.inner(bodies.map(TerminalText::strip)) ?: return null
        val width = p.right + 1
        if (width <= cols) return Result(bodies, cursorRow, cursorCol, bodies.indices.toList())
        if (cols < 12) return null
        val rows = bodies.map(::parse)
        val inner = rows.map { r -> emit(r.filter { it.pcCol in 2..p.right - 2 }) + "\u001b[0m" }
        val infos = inner.map(::info)
        val lines = ArrayList<String>()
        val from = ArrayList<Int>()
        var cl = -1
        var cc = 0
        fun edge(r: Int) {
            val row = ArrayList(rows[r].filter { it.pcCol <= p.right })
            squeeze(row, cols)
            lines.add(emit(row))
            from.add(r)
        }
        fun group(s: Int, e: Int) {
            val r = layoutGroup(inner.subList(s, e + 1), cols - 4, if (cursorRow in s..e) cursorRow - s else -1, cursorCol - 2)
            val border = rows[s].first().sgr
            val right = rows[s].last { !it.space }.sgr
            r.lines.forEachIndexed { k, l ->
                if (k == r.cursorLine) {
                    cl = lines.size
                    cc = r.cursorCol + 2
                }
                val pad = cols - 4 - parse(l).sumOf { it.width }
                lines.add(border + "│\u001b[0m " + l + "\u001b[0m" + " ".repeat(maxOf(0, pad) + 1) + right + "│")
                from.add(minOf(s + k, e))
            }
        }
        /** Rows [s] until [e] as logical lines; nothing joins over the ends. */
        fun part(s: Int, e: Int) {
            val starts = ArrayList<Int>()
            var i = e - 1
            while (i >= s) {
                val g = groupStart(i - s, p.right - 3) { infos[s + it] } + s
                starts.add(g)
                i = g - 1
            }
            starts.asReversed().forEachIndexed { n, g -> group(g, if (n + 1 < starts.size) starts[starts.size - 2 - n] - 1 else e - 1) }
        }
        edge(0)
        part(1, if (p.more > 0) p.more else p.rule)
        for (r in (if (p.more > 0) p.more else p.rule)..p.rule) group(r, r)
        for (r in p.input until p.inputEnd) group(r, r) // not joined: the first one ends with the Enter sign
        part(p.inputEnd, p.bottom)
        edge(p.bottom)
        return Result(lines, cl, cc, from)
    }

    /**
     * [bodies] of a screen with the panel beside the conversation ([p]) as if it lay above the prompt: a phone has no
     * room for two columns. Returns the rows and, for each, the row it came from and whether it is the panel's.
     */
    fun below(bodies: List<String>, p: BtwPanel.Panel): List<Triple<String, Int, Boolean>> {
        val out = ArrayList<Triple<String, Int, Boolean>>()
        val rows = bodies.subList(0, p.bottom + 1).map(::parse)
        val talk = rows.map { r -> emit(r.filter { it.pcCol < p.left }.dropLastWhile { it.space }) }
        val used = talk.indexOfLast { it.isNotEmpty() }
        for (r in 0..used) out.add(Triple(talk[r], r, false))
        val w = p.right - p.left - 1 // between the borders
        fun line(r: Int, s: String) = out.add(Triple(s, r, true))
        val sgr = rows[0].firstOrNull { it.pcCol == p.left }?.sgr.orEmpty()
        line(0, sgr + "╭" + "─".repeat(w - 2) + rows[0].first { it.pcCol == p.close }.text + "─╮")
        for (r in 1..p.bottom) {
            val cells = rows[r].filter { it.pcCol > p.left && it.pcCol < p.right }
            if (r == p.inputEnd || r > p.hint && cells.all { it.space }) continue // the rule under the input, blank rows at the end
            val text = if (r == p.rule) " " + "─".repeat(w - 2) + " " else emit(cells)
            line(r, sgr + "│" + text + "\u001b[0m" + " ".repeat(maxOf(0, w - if (r == p.rule) w else cells.sumOf { it.width })) + sgr + "│")
        }
        line(p.bottom, sgr + "╰" + "─".repeat(w) + "╯")
        for (r in p.bottom + 1 until bodies.size) out.add(Triple(bodies[r], r, false))
        return out
    }

    private fun hangOf(info: RowInfo, cols: Int): Int = if (info.blank) 0 else minOf(info.textStart, cols / 3)

    /** Most the font is shrunk (as a column ratio) to avoid stray wrapped characters, see [fitCols]. */
    const val MAX_SHRINK = 1.25

    /** Most the font is grown so a PC window narrower than the phone fills the phone's width (smaller fonts re-flow instead). */
    const val MAX_GROW = 1.35

    /**
     * Columns to lay an external console out at. A full PC row of [pcCols] wraps into several phone lines and the
     * last one is often just a few stray characters ("ps" alone on a line). When a slightly smaller font (at most
     * [MAX_SHRINK] times the columns) makes the PC width an exact multiple of the phone width, full rows split into
     * whole lines: that column count is returned. Otherwise (or when the PC row already fits) [phoneCols].
     */
    fun fitCols(pcCols: Int, phoneCols: Int): Int {
        if (pcCols <= phoneCols || phoneCols <= 0) return phoneCols
        val lines = pcCols / phoneCols
        // +1 per line when it wraps more than once: a wide char that would cross the edge moves to the next line,
        // and that lost cell must not push the row onto one more line.
        val target = (pcCols + lines - 1) / lines + if (lines >= 2) 1 else 0
        return if (target <= phoneCols * MAX_SHRINK) target else phoneCols
    }

    /** Number of phone lines [body] takes at [cols]. */
    fun lineCount(body: String, cols: Int): Int = layout(body, cols).lines.size

    private fun parse(body: String): ArrayList<Cell> {
        val cells = ArrayList<Cell>()
        var sgr = ""
        var col = 0
        var i = 0
        while (i < body.length) {
            if (body[i] == '\u001b' && i + 1 < body.length && body[i + 1] == '[') {
                var j = i + 2
                while (j < body.length && body[j] !in '@'..'~') j++
                if (j < body.length && body[j] == 'm') sgr = body.substring(i, j + 1)
                i = j + 1
                continue
            }
            val cp = body.codePointAt(i)
            val n = Character.charCount(cp)
            val w = WcWidth.width(cp)
            val text = body.substring(i, i + n)
            if (w == 0 && cells.isNotEmpty()) {
                cells.last().text += text // combining mark: stays with its base character
            } else {
                val width = if (w == 2) 2 else 1
                cells.add(Cell(text, width, sgr, col))
                col += width
            }
            i += n
        }
        return cells
    }

    /** Marks the cell at PC column [target], padding with plain spaces when the cursor sits past the row's text. */
    private fun markCursor(cells: ArrayList<Cell>, target: Int) {
        val hit = cells.firstOrNull { target >= it.pcCol && target < it.pcCol + it.width }
        if (hit != null) {
            hit.cursor = true
            return
        }
        var col = cells.lastOrNull()?.let { it.pcCol + it.width } ?: 0
        while (col < target) cells.add(Cell(" ", 1, "", col++))
        cells.add(Cell(" ", 1, "", col).also { it.cursor = true })
    }

    /** Shortens the longest filler runs (keeping one cell of each) until the row fits [cols] or nothing is left. */
    private fun squeeze(cells: ArrayList<Cell>, cols: Int) {
        var excess = cells.sumOf { it.width } - cols
        while (excess > 0) {
            var bestStart = -1
            var bestLen = 1
            var i = 0
            while (i < cells.size) {
                val c = cells[i]
                if (c.width != 1 || c.text.length != 1 || c.text[0] !in FILLERS) {
                    i++
                    continue
                }
                var j = i + 1
                while (j < cells.size && cells[j].text == c.text && cells[j].sgr == c.sgr) j++
                // Blanks only as padding before a box's right edge (or the row end): indentation inside text and
                // code ("140      outside…") keeps its width, or lines next to each other stop lining up.
                if (c.space && (j until cells.size).any { !cells[it].space && !isBox(cells[it].text) }) {
                    i = j
                    continue
                }
                if (j - i > bestLen) {
                    bestStart = i
                    bestLen = j - i
                }
                i = j
            }
            if (bestStart < 0) return
            val cut = minOf(excess, bestLen - 1)
            val from = bestStart + bestLen - cut // drop the end of the run, keep where the text (and cursor) starts
            if ((from until bestStart + bestLen).any { cells[it].cursor }) cells[from - 1].cursor = true
            repeat(cut) { cells.removeAt(from) }
            excess -= cut
        }
    }

    /**
     * Wraps [cells] at [cols], breaking after a word when the line is at least a third full (else mid-word, as a
     * terminal would). Continuation lines start with [hang] blank cells.
     */
    private fun wrap(cells: List<Cell>, cols: Int, hang: Int, textCol: Int = 0): Result {
        val lines = ArrayList<String>()
        var cursorLine = -1
        var cursorCol = 0
        val n = cells.size
        var i = 0
        while (true) {
            val indent = if (lines.isEmpty()) 0 else hang
            val avail = cols - indent
            var w = 0
            var j = i
            while (j < n && w + cells[j].width <= avail) {
                w += cells[j].width
                j++
            }
            if (j == i && j < n) j++ // one cell wider than the room left: place it anyway
            var end = j
            var next = j
            if (j < n) {
                if (!cells[j].space || cells[j].cursor) {
                    var k = j - 1
                    while (k > i && !(cells[k].space && !cells[k].cursor)) k--
                    var before = 0
                    for (x in i until k) before += cells[x].width
                    // Never break inside the leading indent / marker / line number (or a code line's own indentation
                    // after it): the first line must carry text.
                    var col = 0
                    var text = false
                    for (x in i until k) {
                        if (col >= textCol && !cells[x].space) {
                            text = true
                            break
                        }
                        col += cells[x].width
                    }
                    if (k > i && before * 3 >= avail && (lines.isNotEmpty() || text)) {
                        end = k
                        next = k
                    }
                }
                while (next < n && cells[next].space && !cells[next].cursor) next++ // the break eats the spaces
            }
            val line = StringBuilder()
            repeat(indent) { line.append(' ') }
            var sgr = ""
            var width = indent
            for (x in i until end) {
                val c = cells[x]
                if (c.sgr != sgr) {
                    line.append(c.sgr.ifEmpty { "\u001b[0m" })
                    sgr = c.sgr
                }
                if (c.cursor) {
                    cursorLine = lines.size
                    cursorCol = width + 1
                }
                line.append(c.text)
                width += c.width
            }
            lines.add(line.toString())
            if (next >= n) break
            i = next
        }
        return Result(lines, cursorLine, cursorCol)
    }
}
