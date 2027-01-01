package com.neststudio.pocketshell.core

/**
 * Text selected on an AI CLI's screen, as it was before the program wrapped it: rows broken only for want of room are
 * joined, the margin goes. Tables, lists, code lines and anything that may be a real line break stay as they are.
 */
object SelectionText {
    private val MARKER = Regex("""^(?:[-*•●⏺⎿>›❯✻※]|\d{1,3}[.)])\s+""")
    /** A line of a log: the next one is another entry, or output of its own. */
    private val STAMP = Regex("""^[\[(]?\d[\d:.,/T-]{6,}[\])Z]?(?:\s|$)""")
    private const val MIN_MATCH = 8
    private const val CODE_ENDS = "{};\\`|,"

    /**
     * [rows]: the whole rows of the selection, from column [from] of the first to column [to] (inclusive) of the last.
     * [codes]: the code of the answers, for the breaks inside it.
     */
    fun of(rows: List<ScreenRow>, from: Int, to: Int, columns: Int, codes: List<CodeText>, slack: Int = 0, reflowed: Boolean = false): String {
        val parts = rows.mapIndexed { i, r -> r.used.filter { (i > 0 || it.end > from) && (i < rows.size - 1 || it.col <= to) } }
        original(parts, codes)?.let { return it }
        // Columns of a table or frame: their lines mean something together.
        val out = ArrayList<Pair<Int, StringBuilder>>() // indent, text
        var at = -1 // column the current line's text starts at
        var above = -1
        for ((i, cells) in parts.withIndex()) {
            if (cells.isEmpty()) {
                out += Int.MAX_VALUE to StringBuilder()
                above = -1
                continue
            }
            val row = rows[i]
            val text = ScreenCode.textOf(WrapRow(cells, cells[0].col, columns))
            val marker = MARKER.find(row.text.trimStart())?.value
            val how = if (above < 0 || marker != null || STAMP.containsMatchIn(out.last().second.trimStart()) || drawn(row) || drawn(rows[above])) RowBreak.LINE
                else breakOf(rows[above], row, at, columns, codes, slack, reflowed)
            if (how == RowBreak.LINE) {
                val inside = i == 0 && cells[0].col > row.indent
                out += (if (inside) Int.MAX_VALUE else if (marker != null && marker[0] in "●⏺") row.indent + marker.length else row.indent) to
                    StringBuilder(if (inside) "" else " ".repeat(row.indent)).append(text)
                at = row.indent + (marker?.length ?: 0)
            } else {
                if (how == RowBreak.SPACE) out.last().second.append(' ')
                out.last().second.append(text)
            }
            above = i
        }
        val margin = out.minOf { it.first }.takeIf { it != Int.MAX_VALUE } ?: 0
        return out.joinToString("\n") { (_, s) -> s.substring(minOf(margin, s.length - s.trimStart().length)) }
    }

    private fun drawn(row: ScreenRow) = row.used.any { it.text[0] in '\u2500'..'\u259F' }

    private fun breakOf(above: ScreenRow, row: ScreenRow, at: Int, columns: Int, codes: List<CodeText>, slack: Int, reflowed: Boolean): RowBreak {
        between(above, row, codes)?.let { return it }
        val a = WrapRow(above.used, above.indent, columns, above.wrapped)
        val b = WrapRow(row.used, row.indent, columns, row.wrapped)
        val how = a.to(b, slack, reflowed)
        if (above.wrapped && row.indent == 0 || how == RowBreak.LINE) return how
        if (row.indent != at) return RowBreak.LINE
        val color = above.used.last().color
        if (!ScreenCode.isBody(color) && row.used.first().color == color) return how // one piece of inline code
        val colors = (above.used + row.used).map { it.color }.filterNot(ScreenCode::isBody).distinct().size
        return if (above.used.last().text[0] in CODE_ENDS && above.used.last().text != "," || colors > 2) RowBreak.LINE else how
    }

    /** What the answer itself has between two rows, when they stand in its code. */
    private fun between(above: ScreenRow, row: ScreenRow, codes: List<CodeText>): RowBreak? {
        val colorA = above.used.last().color
        val colorB = row.used.first().color
        val whole = above.used.text() to row.used.text()
        val run = if (ScreenCode.isBody(colorA) || colorA != colorB) null
            else above.used.takeLastWhile { it.color == colorA }.text() to row.used.takeWhile { it.color == colorB }.text()
        val found = codes.flatMap { c -> (if (c.block) whole else run)?.let { (a, b) -> gaps(c, a, b) }.orEmpty() }.distinct()
        return found.singleOrNull()
    }

    private fun gaps(code: CodeText, a: String, b: String): List<RowBreak> {
        val both = a + b
        if (a.isEmpty() || b.isEmpty() || both.length < 4) return emptyList()
        return occurrences(code.visible, both).map { i ->
            val gap = code.text.substring(code.places[i + a.length - 1] + 1, code.places[i + a.length])
            if ('\n' in gap) RowBreak.LINE else if (gap.isEmpty()) RowBreak.NONE else RowBreak.SPACE
        }
    }

    /** The selection as it stands in the code of an answer, when that says it in one way only. */
    private fun original(parts: List<List<ScreenRow.Cell>>, codes: List<CodeText>): String? {
        if (parts.size < 2) return null
        val s = parts.joinToString("") { it.text() }
        if (s.length < MIN_MATCH) return null
        return codes.flatMap { c ->
            occurrences(c.visible, s).map { i -> CommandText.clean(c.text.substring(c.places[i], c.places[i + s.length - 1] + 1)).text }
        }.distinct().singleOrNull()
    }

    private fun List<ScreenRow.Cell>.text() = CommandText.visible(joinToString("") { it.text })

    private fun occurrences(text: String, s: String): List<Int> {
        val out = ArrayList<Int>()
        var i = text.indexOf(s)
        while (i >= 0) { out += i; i = text.indexOf(s, i + 1) }
        return out
    }
}

/** Text with line breaks going into a plain shell, which runs every line it is given. */
object PasteText {
    /** [text] for a shell: no hidden characters, nothing after the last word (no Enter of its own). */
    fun forShell(text: String): String = CommandText.clean(text).text

    /** One line for a shell: its spaces and tabs as they are, without line breaks at its ends or characters nobody sees. */
    fun line(text: String): String {
        val s = StringBuilder(text.length)
        text.codePoints().forEach { if (it == '\t'.code || !CommandText.invisible(it)) s.appendCodePoint(it) }
        return s.toString()
    }

    fun hasLines(text: String): Boolean = '\n' in forShell(text)

    /** [text] read as one line that a screen or a program broke over several. */
    fun oneLine(text: String): String {
        val rows = rows(text)
        if (rows.isEmpty()) return ""
        val right = rows.maxOf { it.end }
        val left = rows.drop(1).minOfOrNull { it.start } ?: 0
        val out = StringBuilder()
        rows.forEachIndexed { i, r ->
            val t = ScreenCode.textOf(r)
            if (i > 0) {
                val wide = WrapRow(rows[i - 1].cells, left, right)
                // The first row may have lost its margin when it was copied: no measure for the others then.
                val cut = rows[i - 1].end == right && rows.size > 2 && i > 1 && wide.to(r) == RowBreak.NONE
                if (!cut) out.append(' ')
            }
            // A line that says itself that it goes on below.
            out.append(if (i < rows.size - 1 && t.length > 1 && t.last() in "`^\\" && t[t.length - 2] == ' ') t.dropLast(1).trimEnd() else t)
        }
        return out.toString()
    }

    private fun rows(text: String): List<WrapRow> = forShell(text).split('\n').mapNotNull { l ->
        ScreenRow.of(l, false, { com.termux.terminal.WcWidth.width(it) }, { 256 }).used.takeIf { it.isNotEmpty() }?.let { WrapRow(it, it[0].col, Int.MAX_VALUE) }
    }

    /** Does [text] look like one command that was only wrapped: the first line begins one and no other line does. */
    fun looksWrapped(text: String): Boolean {
        val lines = forShell(text).split('\n')
        if (lines.size < 2 || lines.size > 15 || lines.any { it.isBlank() }) return false
        val first = lines[0].trim()
        val open = first.count { it == '"' } % 2 == 1
        // Half a quoted path is still the beginning of a command.
        if (Commands.shellOf(oneLine(text)) == null) return false
        if (first.last() in "{|(" || lines.drop(1).any { l -> l.trim().let { Commands.shellOf(it) != null || it.startsWith("#") || it.startsWith("}") } }) return false
        return open || first.last() in "`^\\" || lines.drop(1).all { it.startsWith("  ") } || lines.dropLast(1).all { it.length >= 30 }
    }
}
