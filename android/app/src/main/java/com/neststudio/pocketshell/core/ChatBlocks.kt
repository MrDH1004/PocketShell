package com.neststudio.pocketshell.core

/**
 * A chat answer cut into the parts the chat screens draw differently (DESIGN §16.1): markdown text (Markwon), fenced
 * code blocks (highlighted, scrolled sideways) and GitHub pipe tables (a real table view). Pure, so it is tested on
 * the JVM; an answer still streaming in works too (an open fence runs to the end, a table needs its delimiter row).
 */
sealed class MdBlock {
    data class Text(val md: String) : MdBlock()
    data class Code(val lang: String, val code: String) : MdBlock()
    /** [align] per column: 'L', 'C' or 'R'. Every row has exactly as many cells as [header]. */
    data class Table(val header: List<String>, val align: List<Char>, val rows: List<List<String>>) : MdBlock()
}

object ChatBlocks {
    private val FENCE = Regex("""^(\s*)(`{3,}|~{3,})(.*)$""")
    private val DELIM_CELL = Regex("""^:?-+:?$""")

    fun split(md: String): List<MdBlock> {
        val lines = md.replace("\r\n", "\n").split('\n')
        val out = ArrayList<MdBlock>()
        val text = StringBuilder()
        fun flush() {
            val t = text.toString().trim('\n')
            if (t.isNotBlank()) out += MdBlock.Text(t)
            text.setLength(0)
        }
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val fence = FENCE.matchEntire(line)?.takeUnless { it.groupValues[2][0] == '`' && it.groupValues[3].contains('`') }
            if (fence != null) {
                flush()
                val indent = fence.groupValues[1].length
                val mark = fence.groupValues[2]
                val code = ArrayList<String>()
                i++
                while (i < lines.size) {
                    val t = lines[i].trim()
                    if (t.length >= mark.length && t.all { it == mark[0] }) {
                        i++
                        break
                    }
                    code += dropIndent(lines[i], indent)
                    i++
                }
                out += MdBlock.Code(fence.groupValues[3].trim().substringBefore(' ').lowercase(), code.joinToString("\n"))
                continue
            }
            if (i + 1 < lines.size && line.contains('|')) {
                val header = cells(line)
                val align = delimiter(lines[i + 1])
                if (align != null && align.size == header.size) {
                    flush()
                    val rows = ArrayList<List<String>>()
                    i += 2
                    while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) {
                        val c = cells(lines[i])
                        rows += List(header.size) { c.getOrElse(it) { "" } }
                        i++
                    }
                    out += MdBlock.Table(header, align, rows)
                    continue
                }
            }
            text.append(line).append('\n')
            i++
        }
        flush()
        return out
    }

    /** The cells of a table row: outer pipes dropped, `\|` is a literal pipe, pipes inside `code` do not split. */
    fun cells(line: String): List<String> {
        var s = line.trim()
        if (s.startsWith("|")) s = s.substring(1)
        if (s.endsWith("|") && !s.endsWith("\\|")) s = s.dropLast(1)
        val out = ArrayList<String>()
        val cell = StringBuilder()
        var inCode = false
        var k = 0
        while (k < s.length) {
            val c = s[k]
            when {
                c == '\\' && k + 1 < s.length && s[k + 1] == '|' -> {
                    cell.append('|')
                    k++
                }
                c == '`' -> {
                    inCode = !inCode
                    cell.append(c)
                }
                c == '|' && !inCode -> {
                    out += cell.toString().trim()
                    cell.setLength(0)
                }
                else -> cell.append(c)
            }
            k++
        }
        out += cell.toString().trim()
        return out
    }

    /** The column alignments of a delimiter row (`|---|:-:|--:|`), or null when [line] is not one. */
    fun delimiter(line: String): List<Char>? {
        if (!line.contains('-')) return null
        val c = cells(line)
        if (c.isEmpty() || c.any { !DELIM_CELL.matches(it) }) return null
        return c.map {
            when {
                it.startsWith(":") && it.endsWith(":") -> 'C'
                it.endsWith(":") -> 'R'
                else -> 'L'
            }
        }
    }

    /** A table cell as markdown for Markwon: `<br>` (common in AI tables) becomes a line break. */
    fun cellMarkdown(cell: String): String = cell.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")

    private fun dropIndent(line: String, indent: Int): String {
        var n = 0
        while (n < indent && n < line.length && line[n] == ' ') n++
        return line.substring(n)
    }
}
