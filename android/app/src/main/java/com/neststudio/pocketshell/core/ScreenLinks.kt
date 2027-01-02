package com.neststudio.pocketshell.core

/**
 * The web addresses and file paths on a terminal screen with the cells they cover, for painting them blue and for taps.
 * One is followed over the terminal's own line wrap, over lines a full-screen program broke itself (Claude Code), and
 * inside a table cell. Pure text in, positions out: nothing the PC sent is changed.
 */
object ScreenLinks {
    /** One screen row: its text, and whether the terminal wrapped it into the next row. */
    class Row(val text: String, val wrapped: Boolean)

    /** Columns [start] until [end] of row [row] (an index into the rows given to [find]). */
    data class Piece(val row: Int, val start: Int, val end: Int)

    data class ScreenLink(val url: String, val pieces: List<Piece>) {
        internal var more: () -> List<String> = { emptyList() }

        /** Where each piece after the first starts in [url] (empty when that is not known). */
        internal var cuts: List<Int> = emptyList()

        /** The links of the screen from row [Piece.row] on, as if nothing stood above; null: the terminal itself wrapped the line there. */
        internal var from: (Piece) -> List<ScreenLink>? = { null }

        /** What else the text may mean ([TerminalLinks.Link.others]); worked out when asked, not at every draw. */
        val others: List<String> get() = more().distinct() - url

        /** The link a tap on its piece number [piece] means: a path that ends above that row is not it. */
        fun link(piece: Int): TerminalLinks.Link {
            val all = others
            if (piece == 0 || cuts.size < piece) return TerminalLinks.Link(0, 0, url, all)
            val at = cuts[piece - 1]
            return TerminalLinks.Link(0, 0, url, all.filter { it.length > at }) {
                (1..piece).mapNotNull { i ->
                    val p = pieces[piece]
                    val alone = from(pieces[i])?.firstOrNull { l -> l.pieces.any { it.row == p.row && it.start < p.end && p.start < it.end } }
                    val cut = cuts[i - 1]
                    if (alone == null || TerminalLinks.isWeb(alone.url)) null
                    else TerminalLinks.Apart(
                        TerminalLinks.Link(0, 0, url.substring(0, cut).trimEnd(), all.filter { it.length <= cut }),
                        alone.link(alone.pieces.indexOfFirst { it.row == p.row }),
                    )
                }
            }
        }
    }

    /** Programs keep up to this many columns free at the right edge of the lines they break. */
    private const val EDGE = 4
    private const val MAX_WORDS = 8

    /** More paths than this are not asked of the PC for one tap. */
    private const val MAX_READINGS = 80

    /** No path goes on past one of these. */
    private const val ENDS = "\"'`<>|*?:"
    private val CONTINUES = Regex("""[A-Za-z0-9/?&=%#._~+\-][A-Za-z0-9/?&=%#._~+\-:,;@!()\[\]]*""")

    /** A path cut into more rows than this is not followed further. */
    private const val MAX_ROWS = 12
    private val NEW_LINK = Regex("""^(?:[A-Za-z]:[\\/]|https?://|file:)""", RegexOption.IGNORE_CASE)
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

        /** The links of this cell's lines from [p] on. */
        fun alone(p: Piece, detect: (String) -> List<TerminalLinks.Link>): List<ScreenLink> {
            val rest = Cells()
            for (i in text.indices) if (rows[i] >= p.row) rest.add(text[i], rows[i], cols[i], ends[i])
            return rest.links(detect)
        }

        /** What the last path may be with the next line, which did not surely belong to it. */
        var goesOn: () -> List<String> = { emptyList() }

        /** The end of this line that may be the start of a path ending in the next one. */
        var open: List<String> = emptyList()

        fun links(detect: (String) -> List<TerminalLinks.Link>): List<ScreenLink> = detect(text.toString()).map { l ->
            val pieces = mutableListOf<Piece>()
            val file = !TerminalLinks.isWeb(l.url)
            val cuts = mutableListOf<Int>()
            var i = l.start
            while (i < l.end) {
                val row = rows[i]
                val from = cols[i]
                var to = ends[i]
                while (i < l.end && rows[i] == row) { to = maxOf(to, ends[i]); i++ }
                pieces += Piece(row, from, to)
                if (i < l.end) cuts += i - l.start
            }
            // A name with spaces is a link up to where it surely goes; the rest of the line may belong to it all the same.
            val next = if (l.end >= text.trimEnd().length - 1 || (file && PathLinks.openAt(text.toString().trimEnd()) == l.start)) goesOn else null
            ScreenLink(l.url, pieces).apply {
                if (file && l.url.length == l.end - l.start) this.cuts = cuts
                if (file) more = {
                    val names = l.others + next?.invoke().orEmpty()
                    if (l.url.length != l.end - l.start) names
                    else {
                        // Breaks in the rest of the line count too, for the readings that reach over it.
                        val n = text.trimEnd().length
                        val own = text.substring(l.start, n)
                        val all = (l.start + 1 until n).filter { rows[it] != rows[it - 1] }.map { it - l.start }
                        (ends(l.url, cuts) + (listOf(l.url) + names).flatMap { if (it.commonPrefixWith(own).length >= minOf(it.length, own.length)) ways(it, all) else listOf(it) }).distinct().take(MAX_READINGS)
                    }
                }
            }
        }

        /** [link] may be the end of a path that began in the line above, which ends in one of [open]. */
        fun reachBack(link: ScreenLink, open: List<String>) {
            val p = link.pieces[0]
            if (p.row != rows[0] || TerminalLinks.isWeb(link.url)) return
            val first = text.indexOfFirst { it != ' ' }
            val at = (first until text.length).firstOrNull { rows[it] == p.row && cols[it] == p.start } ?: return
            val head = text.substring(first, at)
            if (PathLinks.openAt(text.substring(first)) == 0 || head.count { it == ' ' } > MAX_WORDS || head.any { it in ENDS }) return
            val more = link.more
            link.more = { open.flatMap { listOf("$it $head${link.url}", it + head + link.url) } + more() }
        }

        /** The line above ended in one of [open] and this one is full of more words: the name may go on below. */
        fun stillOpen(open: List<String>, columns: Int): List<String> {
            val t = text.toString().trim()
            if (t.isEmpty() || open.size > 16 || t.any { it in ENDS } || t.count { it == ' ' } > MAX_WORDS || PathLinks.finished(t) ||
                PathLinks.openAt(t) >= 0 || (ends[text.trimEnd().length - 1] - 1) % columns + 1 < columns / 2) return emptyList()
            return open.flatMap { listOf("$it $t", it + t) }
        }

        /** Lines read as one path [url]: it may also end where two of them met. */
        private fun ends(url: String, cuts: List<Int>): List<String> = cuts.mapNotNull { at ->
            val before = url.substring(0, at).trimEnd()
            // A file whose row starts with its `\`: the folder before it is not what the text names.
            before.takeIf { it.last() != '\\' && it.last() != '/' && !(url[at] == '\\' && PathLinks.finished(url)) }
        }

        /** [name] with each of the line breaks at [cuts] read as a space and as nothing (with many of them: one at a time, and all). */
        private fun ways(name: String, cuts: List<Int>): List<String> {
            val open = cuts.filter { at -> at < name.length && name[at] !in "\\/ " && name.substring(0, at).trimEnd().last() !in "\\/" }
            if (open.isEmpty()) return listOf(name)
            val sets = if (open.size <= 3) 0 until (1 shl open.size) else listOf(0, (1 shl open.size.coerceAtMost(30)) - 1) + open.indices.map { 1 shl it }
            return sets.map { set ->
                val s = StringBuilder(name)
                for (k in open.indices.reversed()) if (set shr k and 1 == 1) {
                    if (s[open[k] - 1] == ' ') s.deleteCharAt(open[k] - 1) else s.insert(open[k], ' ')
                }
                s.toString()
            }
        }

        /** The text from character [from] on, which fills this line to its end, in all the [ways] its rows can be read. */
        fun endingAt(from: Int): List<String> {
            val n = text.trimEnd().length
            return ways(text.substring(from, n), (from + 1 until n).filter { rows[it] != rows[it - 1] }.map { it - from })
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
        /** The links from piece [p]'s row on, its table or the lines above left out. */
        fun alone(p: Piece): List<ScreenLink>? =
            if (p.row > 0 && rows[p.row - 1].wrapped && !rows[p.row].text.startsWith(' ')) null
            else find(rows.subList(p.row, minOf(rows.size, p.row + MAX_ROWS)), columns, width, detect = detect)
                .map { l -> l.copy(pieces = l.pieces.map { it.copy(row = it.row + p.row) }).also { it.more = l.more; it.cuts = l.cuts } }
        val inTable = found.flatMap { it.pieces }.groupBy { it.row }
        var r = 0
        var open = emptyList<String>()
        while (r < rows.size) {
            var end = r
            var some = false
            while (true) {
                some = some || rows[end].text.let { it.indexOf(':') >= 0 || PathLinks.mayHold(it) || cutWord(it) }
                // `docs` at the edge, `\guide.md` below it.
                some = some || rows.getOrNull(end + 1)?.text?.trimStart()?.firstOrNull().let { it == '\\' || it == '/' }
                if (!rows[end].wrapped || end == rows.size - 1) break
                end++
            }
            if (!some && open.isEmpty()) { r = end + 1; continue } // nothing starts here
            val start = r
            val line = Cells()
            r = logicalLine(rows, r, columns, width, line, detect)
            val before = open
            open = line.open.ifEmpty { if (before.isEmpty()) before else line.stillOpen(before, columns) }
            if (r <= shown.first || start > shown.last) continue
            for (l in line.links(detect)) {
                if (l.pieces.any { p -> inTable[p.row].orEmpty().any { p.start < it.end && it.start < p.end } }) continue
                if (before.isNotEmpty()) line.reachBack(l, before)
                l.from = ::alone
                found += l
            }
        }
        return found
    }

    /** A line that is one long word, or ends in a lone letter: a file name or `C:\` may have been cut there. */
    private fun cutWord(row: String): Boolean {
        val t = row.trim()
        return if (t.length < 2) false else t.indexOf(' ') < 0 && t.length > 8 || t[t.length - 2] == ' ' && t.last().let { it in 'A'..'Z' || it in 'a'..'z' }
    }

    /** Appends the line starting at row [first] to [out], with the lines its last link goes on in; the next row. */
    private fun logicalLine(rows: List<Row>, first: Int, columns: Int, width: (Int) -> Int, out: Cells, detect: (String) -> List<TerminalLinks.Link>): Int {
        var r = wrappedLine(rows, first, 0, width, out)
        var edge = -1
        while (r < rows.size) {
            out.trimEnd()
            val n = out.text.length
            if (n == 0) break
            // Text copied out of the terminal has the rows it wrapped itself as one long line.
            val end = (out.end(n - 1) - 1) % columns + 1
            val tokenStart = out.text.lastIndexOf(" ") + 1
            val next = rows[r].text
            val indent = next.indexOfFirst { it != ' ' }
            if (indent < 0) break
            val token = out.text.substring(tokenStart)
            if (end >= columns - EDGE && token.contains(':')) {
                val last = detect(token).lastOrNull()?.takeIf { TerminalLinks.isWeb(it.url) }
                if (last != null) {
                    if ((edge >= 0 && end != edge) || !addressGoesOn(out, tokenStart, last, next, indent)) break
                    edge = end
                    r = wrappedLine(rows, r, indent, width, out)
                    continue
                }
            }
            val space = pathGoesOn(rows, r, columns, width, out, end, edge, indent, detect) ?: break
            edge = if (space) -1 else end
            if (space) out.add(' ', r - 1, out.end(n - 1), out.end(n - 1))
            r = wrappedLine(rows, r, indent, width, out)
        }
        return r
    }

    private fun addressGoesOn(out: Cells, tokenStart: Int, last: TerminalLinks.Link, next: String, indent: Int): Boolean {
        val n = out.text.length
        if (tokenStart + last.end < n - 1) return false // the address ended before the edge (one trimmed `.` or `-` may stay)
        if (indent > out.col(tokenStart + last.start)) return false
        val rest = next.trim()
        val token = rest.substringBefore(' ')
        if (!CONTINUES.matches(token) || token.startsWith("http", true)) return false
        val alone = token == rest
        val looksLikeOne = token.any { it in "/?&=%#_" } || token.any { it in '0'..'9' } ||
            token.dropLast(1).any { it in ".-" } || out.text[n - 1] in "/?&=%#_-."
        return token.any { it.isLetterOrDigit() } && (alone || (looksLikeOne && !DATE_OR_NUMBER.matches(token)))
    }

    /**
     * Does a file path at the end of [out] go on in row [r]? False: right there (it was cut at the edge), true: after a
     * space (the next word did not fit), null: no, or the text does not say ([Cells.goesOn] then holds what it may be).
     */
    private fun pathGoesOn(
        rows: List<Row>, r: Int, columns: Int, width: (Int) -> Int, out: Cells, end: Int, edge: Int, indent: Int,
        detect: (String) -> List<TerminalLinks.Link>,
    ): Boolean? {
        val text = out.text.toString()
        val cut = end >= columns - EDGE && (edge < 0 || kotlin.math.abs(end - edge) <= 1)
        val abs = PathLinks.openAt(text)
        if (!cut && abs < 0) { out.open = relativeOpen(text, rows[r].text, end, columns, width); return null }
        val from = if (abs >= 0) abs else text.lastIndexOf(' ') + 1
        val tail = text.substring(from)
        if (indent > out.col(from)) return null
        val rest = rows[r].text.trim()
        // The word as a whole, when it fills more rows.
        var token = rest.substringBefore(' ')
        if (token.isEmpty() || token[0].code in 0x2500..0x257F) return null
        var k = r
        while (token.length > 1 && k - r < MAX_ROWS && k + 1 < rows.size && rows[k].text.trim().let { ' ' !in it } && columnsOf(rows[k].text.trimEnd(), width) >= columns - EDGE) {
            token += rows[++k].text.trim().substringBefore(' ')
        }
        if (NEW_LINK.containsMatchIn(token) || (token[0] == '/' && '\\' in tail)) return null
        if (token.startsWith("\\\\") && !tail.substring(minOf(2, tail.length)).contains("\\\\")) return null // a network path of its own
        val b = tail.length
        val whole = PathLinks.finished(tail) // `a.md`: only a longer type (`a.js` + `on`) goes on
        val quote = PathLinks.closer(text, from)?.takeIf { it !in tail }
        val opener = if (quote != null) text.substring(from - 1, from) else ""

        /** The link over the line break when [tail] and [more] are read together. */
        fun over(more: String): TerminalLinks.Link? = detect(opener + tail + more).firstOrNull {
            !TerminalLinks.isWeb(it.url) && it.start - opener.length <= b && it.end - opener.length > b + (if (more[0] == ' ') 1 else 0)
        }
        fun closed(l: TerminalLinks.Link, more: String) = quote != null && (opener + tail + more).getOrNull(l.end) == quote
        fun beyond(l: TerminalLinks.Link, more: String) = (opener + tail + more).substring(opener.length + b, l.end)
        fun hasFolder(s: String) = if ('\\' in tail) '\\' in s else '/' in s || ('\\' in s && '/' !in tail)
        val wordBreak = abs >= 0 && end + 1 + columnsOf(token, width) > columns - EDGE
        // The next character would have fitted: the line was broken at a space rather than cut.
        val fits = columns - end >= columnsOf(token.substring(0, token.offsetByCodePoints(0, 1)), width)
        if (quote != null && abs >= 0 && (cut || wordBreak)) {
            var more = rest
            var j = r
            while (quote !in more && j - r < MAX_ROWS && j + 1 < rows.size) more += rows[++j].text.trim()
            if (quote in more && over(more)?.let { closed(it, more) } == true) return fits && wordBreak
        }

        val spaced = if (wordBreak && !whole) over(" $rest")?.takeIf { hasFolder(beyond(it, " $rest")) } else null
        if (spaced != null && fits) return true
        if (cut) {
            val l = over(token)
            if (l != null) {
                val sure = if (hasFolder(beyond(l, token))) !whole else PathLinks.finished(l.url)
                // A relative name only when the word is too long for one line (shorter ones are rarely cut) or is a path by its looks.
                val long = abs >= 0 || PathLinks.surelyPath(tail) || (columnsOf(tail, width) + columnsOf(token, width) > end - indent)
                if (sure && long) return false
            }
        }
        if (abs < 0) { out.open = relativeOpen(text, rows[r].text, end, columns, width); return null }
        if (spaced != null) return true
        if (!whole && (cut || wordBreak)) {
            out.open = out.endingAt(from)
            out.goesOn = {
                val names = PathLinks.goneOn(tail, token).toMutableList()
                // The name may have spaces and fill more rows: every way to read on, longest checked first.
                var ways = if (cut) listOf(" $rest", rest) else listOf(" $rest")
                for (j in r + 1..r + 3) {
                    for (w in ways) over(w)?.let { l -> names += (listOf(l.url) + l.others).map { it.removePrefix(opener) }.filter { it.length > b } }
                    val next = rows.getOrNull(j)?.text?.trim().orEmpty()
                    if (next.isEmpty() || columnsOf(rows[j - 1].text.trimEnd(), width) + 1 + columnsOf(next.substringBefore(' '), width) <= columns - EDGE) break
                    ways = ways.flatMap { listOf("$it $next", it + next) }
                }
                names
            }
        }
        return null
    }

    /** A relative path with a folder (`docs\새`) at the end of [text] whose next word did not fit in the line. */
    private fun relativeOpen(text: String, next: String, end: Int, columns: Int, width: (Int) -> Int): List<String> {
        val word = text.substring(text.lastIndexOf(' ') + 1).trimStart('`', '"', '\'', '(')
        val fits = end + 1 + columnsOf(next.trim().substringBefore(' '), width) <= columns - EDGE
        return if (fits || word.none { it == '\\' || it == '/' } || word.any { it in ENDS } || PathLinks.finished(word)) emptyList() else listOf(word)
    }

    private fun columnsOf(s: String, width: (Int) -> Int): Int {
        var col = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            col += if (cp in 0x20..0x7E) 1 else width(cp).coerceAtLeast(0)
            i += Character.charCount(cp)
        }
        return col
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
                    val free = full - (cell.end(cell.text.length - 1) - col)
                    // One column left before a wide character: it did not fit, a path was cut there too.
                    val cut = free == 1 && k + 1 < group.size && nextIsWide(rows[first + k + 1].text, group[k + 1][c].index, width) &&
                        cell.text.substring(cell.text.lastIndexOf(" ") + 1).let { '\\' in it || PathLinks.surelyPath(it) || ('/' in it && it.last() in '가'..'힣') }
                    if (cell.text.length > before && free > 0 && !cut) {
                        cell.add(' ', first + k, cell.end(cell.text.length - 1), cell.end(cell.text.length - 1))
                    }
                }
                for (l in cell.links(detect)) found += l.apply { from = { p -> cell.alone(p, detect) } }
            }
            first += group.size
        }
    }

    private fun nextIsWide(text: String, bar: Int, width: (Int) -> Int): Boolean {
        val i = (bar + 1 until text.length).firstOrNull { text[it] != ' ' } ?: return false
        return width(text.codePointAt(i)) == 2
    }

    /**
     * The links of [text] (terminal rows as lines, [columns] wide; 0: unknown, each line on its own) by character. A link
     * over several lines is one entry per line.
     */
    fun inText(text: String, columns: Int, width: (Int) -> Int, detect: (String) -> List<TerminalLinks.Link>): List<TerminalLinks.Link> {
        if (columns <= 0) return detect(text)
        val lines = text.split('\n')
        val starts = IntArray(lines.size)
        for (i in 1 until lines.size) starts[i] = starts[i - 1] + lines[i - 1].length + 1
        val out = ArrayList<TerminalLinks.Link>()
        for (l in find(lines.map { Row(it, false) }, columns, width, detect = detect)) for ((k, p) in l.pieces.withIndex()) {
            val line = lines[p.row]
            var col = 0
            var i = 0
            var from = -1
            while (i < line.length && col < p.end) {
                if (from < 0 && col >= p.start) from = i
                val cp = line.codePointAt(i)
                col += if (cp in 0x20..0x7E) 1 else width(cp).coerceAtLeast(0)
                i += Character.charCount(cp)
            }
            if (from >= 0) out += l.link(k).copy(start = starts[p.row] + from, end = starts[p.row] + i)
        }
        out.sortBy { it.start }
        return out
    }

    /** The file paths on [rows] that end before column [col] of row [row], nearest first ([TerminalLinks.Link.near]). */
    fun above(rows: List<Row>, columns: Int, row: Int, col: Int, width: (Int) -> Int, detect: (String) -> List<TerminalLinks.Link>): List<String> =
        find(rows, columns, width, detect = detect)
            .filter { l -> !TerminalLinks.isWeb(l.url) && l.pieces.last().let { it.row < row || (it.row == row && it.end <= col) } }
            .sortedWith(compareByDescending<ScreenLink> { it.pieces.last().row }.thenByDescending { it.pieces.last().end })
            .map { it.url }

    private fun bars(row: Row, width: (Int) -> Int) =
        if (row.text.indexOf('│') < 0) emptyList() else TerminalLinks.cellsOf(row.text, width)
}
