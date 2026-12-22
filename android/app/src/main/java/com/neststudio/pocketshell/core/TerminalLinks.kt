package com.neststudio.pocketshell.core

/**
 * Web addresses in terminal text, for long-press: `https://…`, and bare dev-server addresses such as
 * `localhost:5173`, `127.0.0.1:8000/docs` or `0.0.0.0:3000` (opened as http, 0.0.0.0 as localhost).
 */
object TerminalLinks {
    private val URL = Regex("""https?://[^\s'"<>`]+""", RegexOption.IGNORE_CASE)
    private val BARE = Regex(
        """(?<![\w./:-])(localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1]|\d{1,3}(?:\.\d{1,3}){3}):\d{2,5}(?:/[^\s'"<>`]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private const val TRAILING = ".,;:!?)]}'\"…>"

    data class Link(val start: Int, val end: Int, val url: String)

    /** Every address in [text] with its character range (end exclusive). */
    fun all(text: String): List<Link> {
        val found = mutableListOf<Link>()
        for (m in URL.findAll(text)) found += trimmed(m.range.first, m.value)
        for (m in BARE.findAll(text)) {
            if (found.any { m.range.first in it.start until it.end }) continue
            found += trimmed(m.range.first, m.value)
        }
        return found.sortedBy { it.start }.map { it.copy(url = normalize(it.url)) }
    }

    /**
     * The address under display column [column] of [text] (wide characters take [width] columns), or the only one on
     * the line when the touch is beside it; null if there is none.
     */
    fun at(text: String, column: Int, width: (Int) -> Int = { 1 }): String? {
        val links = all(text)
        if (links.isEmpty()) return null
        var col = 0
        var index = text.length
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val w = width(cp).coerceAtLeast(1)
            if (column < col + w) { index = i; break }
            col += w
            i += Character.charCount(cp)
        }
        links.firstOrNull { index in it.start until it.end }?.let { return it.url }
        return links.singleOrNull()?.url
    }

    /**
     * The address under [column] of `rows[row]` when that spot is inside a box-drawn table cell (`│ … │`): the cell's
     * lines above and below (up to the row's ├/└ border) are joined first, so an address the table wrapped inside its
     * cell opens whole. A line that fills the cell was cut mid-word and joins the next one without a space. Null when
     * the spot is not in a table cell or the cell holds no address.
     */
    fun inTableCell(rows: List<String>, row: Int, column: Int, width: (Int) -> Int = { 1 }): String? {
        val cells = rows.map { cellsOf(it, width) }
        val (left, right) = cells.getOrNull(row)?.zipWithNext()?.firstOrNull { (l, r) -> column > l.col && column < r.col }
            ?.let { it.first.col to it.second.col } ?: return null
        fun segment(r: Int): String? {
            val bars = cells[r]
            val l = bars.firstOrNull { it.col == left } ?: return null
            val rr = bars.firstOrNull { it.col == right } ?: return null
            return rows[r].substring(l.index + 1, rr.index)
        }
        var first = row
        while (first > 0 && segment(first - 1) != null) first--
        var last = row
        while (last < rows.size - 1 && segment(last + 1) != null) last++
        val full = right - left - 3 // inner width minus one space of padding on each side
        val sb = StringBuilder()
        var tapped = -1
        for (r in first..last) {
            val seg = segment(r)!!
            val body = seg.trim()
            if (r == row) {
                val inSeg = indexAt(seg, column - left - 1, width)
                val leading = seg.length - seg.trimStart().length
                tapped = sb.length + (inSeg - leading).coerceIn(0, body.length)
            }
            sb.append(body)
            if (r < last && columns(body, width) < full) sb.append(' ')
        }
        val links = all(sb.toString())
        return (links.firstOrNull { tapped in it.start until it.end } ?: links.singleOrNull())?.url
    }

    private data class Bar(val index: Int, val col: Int)

    /** Positions of the `│` cell borders of a table row (empty for any other line). */
    private fun cellsOf(line: String, width: (Int) -> Int): List<Bar> {
        val bars = mutableListOf<Bar>()
        var col = 0
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            if (cp == '│'.code) bars += Bar(i, col)
            col += width(cp).coerceAtLeast(1)
            i += Character.charCount(cp)
        }
        return if (bars.size >= 2) bars else emptyList()
    }

    private fun columns(s: String, width: (Int) -> Int): Int {
        var col = 0
        var i = 0
        while (i < s.length) { val cp = s.codePointAt(i); col += width(cp).coerceAtLeast(1); i += Character.charCount(cp) }
        return col
    }

    private fun indexAt(s: String, column: Int, width: (Int) -> Int): Int {
        var col = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            val w = width(cp).coerceAtLeast(1)
            if (column < col + w) return i
            col += w
            i += Character.charCount(cp)
        }
        return s.length
    }

    private fun trimmed(start: Int, raw: String): Link {
        var s = raw
        while (s.isNotEmpty() && s.last() in TRAILING) {
            // keep a closing bracket that has its opening one inside the address (wiki-style URLs)
            if (s.last() == ')' && s.count { it == '(' } >= s.count { it == ')' }) break
            s = s.dropLast(1)
        }
        return Link(start, start + s.length, s)
    }

    private fun normalize(url: String): String {
        val withScheme = if (url.startsWith("http://", true) || url.startsWith("https://", true)) url else "http://$url"
        return withScheme.replaceFirst(Regex("""^(https?://)0\.0\.0\.0(?=[:/]|$)""", RegexOption.IGNORE_CASE), "$1localhost")
    }
}
