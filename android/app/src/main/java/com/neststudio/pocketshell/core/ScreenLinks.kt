package com.neststudio.pocketshell.core

/**
 * The web addresses on a terminal screen with the cells they cover, for painting them blue and for taps. An address
 * is followed over the terminal's own line wrap, over lines a full-screen program broke itself (Claude Code), and
 * inside a table cell. Pure text in, positions out: nothing the PC sent is changed.
 */
object ScreenLinks {
    /** One screen row: its text, and whether the terminal wrapped it into the next row. */
    class Row(val text: String, val wrapped: Boolean)

    /** Columns [start] until [end] of row [row] (an index into the rows given to [find]). */
    data class Piece(val row: Int, val start: Int, val end: Int)

    data class ScreenLink(val url: String, val pieces: List<Piece>)

    /** Programs keep up to this many columns free at the right edge of the lines they break. */
    private const val EDGE = 4
    private val CONTINUES = Regex("""[A-Za-z0-9/?&=%#._~+\-][A-Za-z0-9/?&=%#._~+\-:,;@!()\[\]]*""")
    private val DATE_OR_NUMBER = Regex("""[\d:.,\-/]+""")

    /** Characters joined from several places of the screen, each with its row and column. */
    private class Cells {
        val text = StringBuilder()
        private var rows = IntArray(256)
        private var cols = IntArray(256)
        private var ends = IntArray(256)

        fun add(c: Char, row: Int, col: Int, end: Int) {
            val n = text.length
            if (n == rows.size) { rows = rows.copyOf(n * 2); cols = cols.copyOf(n * 2); ends = ends.copyOf(n * 2) }
            text.append(c)
            rows[n] = row
            cols[n] = col
            ends[n] = end
        }

        fun trimEnd() { while (text.isNotEmpty() && text.last() == ' ') text.setLength(text.length - 1) }

        fun row(i: Int) = rows[i]
        fun col(i: Int) = cols[i]
        fun end(i: Int) = ends[i]

        fun links(detect: (String) -> List<TerminalLinks.Link>): List<ScreenLink> = detect(text.toString()).map { l ->
            val pieces = mutableListOf<Piece>()
            var i = l.start
            while (i < l.end) {
                val row = rows[i]
                val from = cols[i]
                var to = ends[i]
                while (i < l.end && rows[i] == row) { to = maxOf(to, ends[i]); i++ }
                pieces += Piece(row, from, to)
            }
            ScreenLink(l.url, pieces)
        }
    }

    /**
     * The addresses on [rows]; lines and tables that do not reach into [shown] (row indices) are left out, being only
     * context for the ones that do. [detect] finds the addresses in one line, so a caller can remember its answers.
     */
    fun find(
        rows: List<Row>,
        columns: Int,
        width: (Int) -> Int = { 1 },
        shown: IntRange = rows.indices,
        detect: (String) -> List<TerminalLinks.Link> = TerminalLinks::web,
    ): List<ScreenLink> {
        val found = mutableListOf<ScreenLink>()
        inTables(rows, width, shown, detect, found)
        val inTable = found.flatMap { it.pieces }
        var r = 0
        while (r < rows.size) {
            var end = r
            var colon = false
            while (true) {
                colon = colon || rows[end].text.indexOf(':') >= 0
                if (!rows[end].wrapped || end == rows.size - 1) break
                end++
            }
            if (!colon) { r = end + 1; continue } // no address starts here (most lines)
            val start = r
            val line = Cells()
            r = logicalLine(rows, r, columns, width, line, detect)
            if (r <= shown.first || start > shown.last) continue
            for (l in line.links(detect)) {
                if (l.pieces.none { p -> inTable.any { it.row == p.row && p.start < it.end && it.start < p.end } }) found += l
            }
        }
        return found
    }

    /** Appends the line starting at row [first] to [out], with the lines its last address goes on in; the next row. */
    private fun logicalLine(rows: List<Row>, first: Int, columns: Int, width: (Int) -> Int, out: Cells, detect: (String) -> List<TerminalLinks.Link>): Int {
        var r = wrappedLine(rows, first, 0, width, out)
        var edge = -1
        while (r < rows.size) {
            out.trimEnd()
            val n = out.text.length
            if (n == 0) break
            val end = out.end(n - 1)
            if (end < columns - EDGE || (edge >= 0 && end != edge)) break
            val tokenStart = out.text.lastIndexOf(" ") + 1
            val last = detect(out.text.substring(tokenStart)).lastOrNull() ?: break
            if (tokenStart + last.end < n - 1) break // the address ended before the edge (one trimmed `.` or `-` may stay)
            val next = rows[r].text
            val indent = next.indexOfFirst { it != ' ' }
            if (indent < 0 || indent > out.col(tokenStart + last.start)) break
            val rest = next.trim()
            val token = rest.substringBefore(' ')
            if (!CONTINUES.matches(token) || token.startsWith("http", true)) break
            val alone = token == rest
            val looksLikeOne = token.any { it in "/?&=%#_" } || token.any { it in '0'..'9' } ||
                token.dropLast(1).any { it in ".-" } || out.text[n - 1] in "/?&=%#_-."
            if (token.none { it.isLetterOrDigit() } || !(alone || (looksLikeOne && !DATE_OR_NUMBER.matches(token)))) break
            edge = end
            r = wrappedLine(rows, r, indent, width, out)
        }
        return r
    }

    /** Appends row [first] (from character [skip]) and the rows the terminal wrapped it into; the next row. */
    private fun wrappedLine(rows: List<Row>, first: Int, skip: Int, width: (Int) -> Int, out: Cells): Int {
        var r = first
        while (true) {
            val row = rows[r]
            append(out, row.text, r, if (r == first) skip else 0, row.text.length, 0, width)
            r++
            if (!row.wrapped || r >= rows.size) return r
            val next = rows[r].text
            // An indented line is a program's own (it filled the line above to the edge, which counts as a wrap).
            if (next.startsWith(' ')) return r
            // A wide character that did not fit leaves the last cell empty.
            if (row.text.endsWith(' ') && next.isNotEmpty() && width(next.codePointAt(0)) == 2) out.text.setLength(out.text.length - 1)
        }
    }

    /** `text[from, to)`, which starts at column [startCol] when [from] is 0; box-drawing characters become spaces. */
    private fun append(out: Cells, text: String, row: Int, from: Int, to: Int, startCol: Int, width: (Int) -> Int) {
        var col = startCol
        var i = 0
        while (i < to) {
            val cp = text.codePointAt(i)
            val n = Character.charCount(cp)
            val w = if (cp in 0x20..0x7E) 1 else width(cp).coerceAtLeast(0)
            if (i >= from) {
                if (cp in 0x2500..0x257F) out.add(' ', row, col, col + w)
                else for (k in 0 until n) out.add(text[i + k], row, col, col + w)
            }
            col += w
            i += n
        }
    }

    /** Addresses inside the cells of box-drawn tables: a cell's lines are joined as in [TerminalLinks.inTableCell]. */
    private fun inTables(rows: List<Row>, width: (Int) -> Int, shown: IntRange, detect: (String) -> List<TerminalLinks.Link>, found: MutableList<ScreenLink>) {
        var first = 0
        while (first < rows.size) {
            val bars = bars(rows[first], width)
            if (bars.isEmpty()) { first++; continue }
            val cols = bars.map { it.col }
            val group = mutableListOf(bars)
            while (first + group.size < rows.size) {
                val b = bars(rows[first + group.size], width)
                if (b.map { it.col } != cols) break
                group += b
            }
            if (first + group.size <= shown.first || first > shown.last) { first += group.size; continue }
            for (c in 0 until cols.size - 1) {
                val full = cols[c + 1] - cols[c] - 3 // inner width minus one space of padding on each side
                val cell = Cells()
                for ((k, b) in group.withIndex()) {
                    val text = rows[first + k].text
                    var from = b[c].index + 1
                    var to = b[c + 1].index
                    while (to > from && text[to - 1] == ' ') to--
                    val inner = from
                    while (from < to && text[from] == ' ') from++
                    if (from == to) { cell.add(' ', first + k, cols[c] + 1, cols[c] + 1); continue }
                    val col = cols[c] + 1 + (from - inner)
                    val before = cell.text.length
                    append(cell, text.substring(from, to), first + k, 0, to - from, col, width)
                    if (cell.text.length > before && cell.end(cell.text.length - 1) - col < full) {
                        cell.add(' ', first + k, cell.end(cell.text.length - 1), cell.end(cell.text.length - 1))
                    }
                }
                found += cell.links(detect)
            }
            first += group.size
        }
    }

    private fun bars(row: Row, width: (Int) -> Int) =
        if (row.text.indexOf('│') < 0) emptyList() else TerminalLinks.cellsOf(row.text, width)
}
