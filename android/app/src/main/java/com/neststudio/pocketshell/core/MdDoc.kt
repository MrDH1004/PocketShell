package com.neststudio.pocketshell.core

import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableHead
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.HardLineBreak
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.BulletList
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState
import java.io.BufferedReader
import java.io.StringReader
import java.util.IdentityHashMap

/** A piece of a markdown file the viewer shows as one row (or a few); [line] = where it starts in the source (0-based). */
sealed class MdPart {
    abstract val line: Int

    /** Any block the text renderer draws. [joined]: goes on with the list of the part before. */
    data class Block(override val line: Int, val node: Node, val joined: Boolean = false, val loose: Boolean = false) : MdPart()
    data class Code(override val line: Int, val lang: String, val code: String) : MdPart()
    /** Cells as paragraphs, every row as long as [header]; [align] per column: 'L', 'C' or 'R'. */
    data class Table(override val line: Int, val header: List<Node>, val align: List<Char>, val rows: List<List<Node>>) : MdPart()
}

enum class Callout { NOTE, TIP, IMPORTANT, WARNING, CAUTION }

/**
 * A markdown file cut into [parts] the viewer draws one by one (DESIGN §8.1). Parsing is commonmark's; on top of it:
 * YAML front matter, footnotes, GitHub callouts and task list items. Pure, so it is tested on the JVM.
 */
class MdDoc private constructor(val parts: List<MdPart>, val callouts: Map<Node, Callout>, val tasks: Map<Node, Boolean>, val lineCount: Int) {
    companion object {
        /** List items in one part: a long list is many rows, not one. */
        const val LIST_ITEMS = 8
        private const val FRONT_MATTER_MAX_LINES = 200

        private val CALLOUT = Regex("""\[!([A-Za-z]+)][+-]?[ \t]*(.*)""")
        private val TASK = Regex("""\[([ xX])][ \t\u00a0]+(.*)""", RegexOption.DOT_MATCHES_ALL)
        private val FOOTNOTE = Regex("""^( {0,3})\[(\^[^\]\s]+]:)""")

        /** GitHub's five, and the names Obsidian and others use for the same things. */
        private val CALLOUTS = mapOf(
            "note" to Callout.NOTE, "info" to Callout.NOTE, "todo" to Callout.NOTE, "abstract" to Callout.NOTE, "summary" to Callout.NOTE,
            "example" to Callout.NOTE, "quote" to Callout.NOTE, "question" to Callout.NOTE, "faq" to Callout.NOTE,
            "tip" to Callout.TIP, "hint" to Callout.TIP, "success" to Callout.TIP, "check" to Callout.TIP, "done" to Callout.TIP,
            "important" to Callout.IMPORTANT, "warning" to Callout.WARNING, "attention" to Callout.WARNING,
            "caution" to Callout.CAUTION, "danger" to Callout.CAUTION, "error" to Callout.CAUTION, "bug" to Callout.CAUTION, "failure" to Callout.CAUTION,
        )

        fun parse(source: String): MdDoc {
            val lines = source.split('\n').mapTo(ArrayList()) { it.removeSuffix("\r") }
            val parts = ArrayList<MdPart>()
            val front = frontMatter(lines)
            if (front > 0) {
                parts += MdPart.Code(0, "yaml", lines.subList(1, front).joinToString("\n"))
                for (i in 0..front) lines[i] = ""
            }
            escapeFootnotes(lines)
            val reader = LineReader(lines)
            val parser = Parser.builder()
                .extensions(listOf(TablesExtension.create(), StrikethroughExtension.create()))
                .customBlockParserFactory(reader)
                .build()
            val doc = parser.parseReader(reader)
            val callouts = IdentityHashMap<Node, Callout>()
            val tasks = IdentityHashMap<Node, Boolean>()
            var n = doc.firstChild?.next // the first one is LineReader's probe
            while (n != null) {
                val next = n.next
                mark(n, callouts, tasks)
                split(n, reader, parts)
                n = next
            }
            return MdDoc(parts, callouts, tasks, lines.size)
        }

        /** The line closing the YAML front matter at the top, or -1. Something like a key must be in it: `---` may be a rule. */
        fun frontMatter(lines: List<String>): Int {
            if (lines.firstOrNull()?.trimEnd() != "---") return -1
            for (i in 1 until minOf(lines.size, FRONT_MATTER_MAX_LINES)) {
                val t = lines[i].trimEnd()
                if (t == "---" || t == "...") return if (lines.subList(1, i).any { Regex("""^[\w"'-][^:]*:( .*)?$""").matches(it.trimEnd()) }) i else -1
            }
            return -1
        }

        /** `[^1]: word` would be read as a link definition and vanish. */
        private fun escapeFootnotes(lines: MutableList<String>) {
            var fence: String? = null
            for (i in lines.indices) {
                val l = lines[i]
                val t = l.trimStart()
                if (t.startsWith("```") || t.startsWith("~~~")) {
                    val mark = t.takeWhile { it == t[0] }
                    if (fence == null) fence = mark else if (mark.startsWith(fence) && t.trimEnd() == mark) fence = null
                } else if (fence == null && l.contains("[^")) {
                    lines[i] = FOOTNOTE.replace(l) { "${it.groupValues[1]}\\[${it.groupValues[2]}" }
                }
            }
        }

        private fun split(n: Node, lines: LineReader, out: MutableList<MdPart>) {
            val line = lines.startOf(n)
            when (n) {
                is FencedCodeBlock -> out += MdPart.Code(line, lang(n.info), n.literal.removeSuffix("\n"))
                is IndentedCodeBlock -> out += MdPart.Code(line, "", n.literal.removeSuffix("\n"))
                is TableBlock -> table(n, line)?.let { out += it }
                is ListBlock -> splitList(n, lines, line, out)
                else -> out += MdPart.Block(line, n)
            }
        }

        fun lang(info: String?): String = info.orEmpty().trim().trimStart('{', '.').takeWhile { !it.isWhitespace() && it != '{' && it != '}' && it != ',' && it != ':' }.lowercase()

        private fun splitList(list: ListBlock, lines: LineReader, line: Int, out: MutableList<MdPart>) {
            val items = children(list)
            val loose = !list.isTight
            if (items.size <= LIST_ITEMS) {
                out += MdPart.Block(line, list, loose = loose)
                return
            }
            var number = (list as? OrderedList)?.startNumber ?: 0
            for ((i, group) in items.chunked(LIST_ITEMS).withIndex()) {
                val part: ListBlock = if (list is OrderedList) OrderedList().also { it.startNumber = number; it.delimiter = list.delimiter }
                    else BulletList().also { it.bulletMarker = (list as BulletList).bulletMarker }
                part.isTight = list.isTight
                val start = lines.startOf(group[0])
                group.forEach { part.appendChild(it) }
                number += group.size
                out += MdPart.Block(if (i == 0) line else start, part, joined = i > 0, loose = loose)
            }
        }

        private fun table(t: TableBlock, line: Int): MdPart.Table? {
            val rows = ArrayList<List<Node>>()
            var header: List<Node> = emptyList()
            var align: List<Char> = emptyList()
            for (section in children(t)) for (row in children(section)) {
                if (row !is TableRow) continue
                val cells = children(row)
                if (section is TableHead) {
                    align = cells.map {
                        when ((it as? TableCell)?.alignment) {
                            TableCell.Alignment.CENTER -> 'C'
                            TableCell.Alignment.RIGHT -> 'R'
                            else -> 'L'
                        }
                    }
                    header = cells.map(::paragraph)
                } else rows += List(header.size) { cells.getOrNull(it)?.let(::paragraph) ?: Paragraph() }
            }
            return if (header.isEmpty()) null else MdPart.Table(line, header, align, rows)
        }

        private fun paragraph(cell: Node): Node = Paragraph().also { p -> children(cell).forEach { p.appendChild(it) } }

        /** Callouts and task items anywhere in [root]: their mark is taken out of the text and noted instead. */
        private fun mark(root: Node, callouts: MutableMap<Node, Callout>, tasks: MutableMap<Node, Boolean>) {
            val todo = ArrayDeque<Node>()
            todo += root
            while (todo.isNotEmpty()) {
                val n = todo.removeLast()
                if (n is BlockQuote || n is ListItem) {
                    val p = n.firstChild as? Paragraph
                    val first = p?.firstChild as? Text
                    if (p != null && first != null) {
                        if (n is ListItem) TASK.matchEntire(first.literal)?.let {
                            tasks[n] = it.groupValues[1] != " "
                            first.literal = it.groupValues[2]
                        } else CALLOUT.matchEntire(first.literal)?.let { m ->
                            val kind = CALLOUTS[m.groupValues[1].lowercase()] ?: return@let
                            callouts[n] = kind
                            takeTitle(n, p, first, m.groupValues[2].trim())
                        }
                    }
                }
                // Paragraphs and the like hold no blocks.
                if (n is ListBlock || n is ListItem || n is BlockQuote) todo += children(n)
            }
        }

        /** The callout's first line becomes a heading of its own ([CalloutTitle]); the rest stays as its text. */
        private fun takeTitle(quote: Node, p: Paragraph, first: Text, own: String) {
            val title = CalloutTitle()
            if (own.isEmpty()) first.unlink() else first.literal = own
            while (true) {
                val c = p.firstChild ?: break
                if (c is SoftLineBreak || c is HardLineBreak) { c.unlink(); break }
                title.appendChild(c)
            }
            quote.prependChild(title)
            if (p.firstChild == null) p.unlink()
        }

        fun children(n: Node): List<Node> {
            val out = ArrayList<Node>()
            var c = n.firstChild
            while (c != null) { out += c; c = c.next }
            return out
        }

        /** The text of [n] and what is in it, without marks. */
        fun text(n: Node): String {
            val sb = StringBuilder()
            fun walk(x: Node) {
                when (x) {
                    is Text -> sb.append(x.literal)
                    is Code -> sb.append(x.literal)
                    is SoftLineBreak, is HardLineBreak -> sb.append(' ')
                }
                var c = x.firstChild
                while (c != null) { walk(c); c = c.next }
            }
            walk(n)
            return sb.toString()
        }

        /** GitHub's anchor of a heading: lower case, punctuation dropped, blanks to `-`; [used] numbers the repeats. */
        fun slug(heading: String, used: MutableMap<String, Int>): String {
            val base = heading.trim().lowercase().filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }.replace(' ', '-')
            val times = used.getOrDefault(base, 0)
            used[base] = times + 1
            return if (times == 0) base else "$base-$times"
        }

    }
}

/** The title line of a callout: its own words, or none (then the kind's name is shown). */
class CalloutTitle : org.commonmark.node.CustomBlock()

/**
 * Feeds the parser line by line and watches which top-level block (or list item) each line began: commonmark 0.13
 * keeps no source positions. A probe line in front (a rule) hands over the document node, as a block parser factory
 * sees it; lines starting with a letter never reach the factories.
 */
private class LineReader(private val lines: List<String>) : BufferedReader(StringReader("")), org.commonmark.parser.block.BlockParserFactory {
    private var doc: Node? = null
    /** Next line to hand out; -2 and -1 are the probe and a blank line after it. */
    private var at = -2
    private val starts = IdentityHashMap<Node, Int>()
    private var last: Node? = null
    private var lastItem: Node? = null

    fun startOf(n: Node): Int = starts[n] ?: 0

    override fun tryStart(state: ParserState, matched: MatchedBlockParser): BlockStart? {
        if (doc == null) doc = matched.matchedBlockParser.block
        return BlockStart.none()
    }

    override fun readLine(): String? {
        note(at - 1)
        val i = at++
        return if (i < 0) (if (i == -2) "***" else "") else lines.getOrNull(i)
    }

    /** The parser has taken line [line]: a new last child began there. */
    private fun note(line: Int) {
        val top = doc?.lastChild ?: return
        if (top !== last) {
            // Replaced (a table, an underlined heading): it began where the paragraph before it did.
            val replaced = last?.takeIf { it.parent == null }
            starts[top] = (replaced?.let { starts[it] } ?: line).coerceAtLeast(0)
            last = top
            lastItem = null
        }
        val item = (top as? ListBlock)?.lastChild ?: return
        if (item !== lastItem) {
            starts[item] = line
            lastItem = item
        }
    }
}

/** An HTML tag in markdown: what [MdHtml.next] reads. */
data class MdTag(val name: String, val close: Boolean, val attrs: Map<String, String>, val selfClosed: Boolean)

/** The HTML that markdown files commonly carry. Names not in [KNOWN] are shown as written: `List<String>` is no tag. */
object MdHtml {
    private val TAG = Regex("""<(/?)([A-Za-z][A-Za-z0-9-]*)((?:\s+[A-Za-z_:@][\w:.@-]*(?:\s*=\s*(?:"[^"]*"|'[^']*'|[^\s"'=<>`]+))?)*)\s*(/?)>""")
    private val ATTR = Regex("""([A-Za-z_:@][\w:.@-]*)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+)))?""")

    val BLOCKS = "p div h1 h2 h3 h4 h5 h6 li ul ol dl dt dd tr table thead tbody tfoot details summary center blockquote pre hr section article header footer main nav figure figcaption address".split(' ').toSet()
    val KNOWN = BLOCKS + "b strong i em u ins s del strike code tt samp var kbd sub sup mark small big br a img font span td th caption q cite abbr dfn time wbr picture source input label video audio iframe colgroup col".split(' ')

    /** The one tag [literal] is, or null (a comment, a declaration). */
    fun tag(literal: String): MdTag? = TAG.matchEntire(literal.trim())?.let(::read)

    private fun read(m: MatchResult) = MdTag(
        m.groupValues[2].lowercase(), m.groupValues[1].isNotEmpty(),
        ATTR.findAll(m.groupValues[3]).associate { a -> a.groupValues[1].lowercase() to unescape(a.groupValues[2] + a.groupValues[3] + a.groupValues[4]) },
        m.groupValues[4].isNotEmpty(),
    )

    fun isKnown(t: MdTag) = t.name in KNOWN

    /** [html] in pieces: [tag] for a tag, [text] for what is between (entities read, blanks folded); comments, scripts and styles dropped. */
    fun walk(html: String, tag: (MdTag, String) -> Unit, text: (String) -> Unit) {
        var i = 0
        var pre = 0
        fun flush(s: String) { if (s.isNotEmpty()) text(unescape(if (pre > 0) s else s.replace(BLANKS, " "))) }
        var from = 0
        while (i < html.length) {
            val lt = html.indexOf('<', i)
            if (lt < 0) break
            if (html.startsWith("<!--", lt) || html.startsWith("<!", lt) || html.startsWith("<?", lt)) {
                flush(html.substring(from, lt))
                val mark = if (html.startsWith("<!--", lt)) "-->" else ">"
                i = html.indexOf(mark, lt + 2).let { if (it < 0) html.length else it + mark.length }
                from = i
                continue
            }
            val m = TAG.matchAt(html, lt)
            if (m == null) { i = lt + 1; continue }
            flush(html.substring(from, lt))
            val t = read(m)
            i = m.range.last + 1
            if (!t.close && !t.selfClosed && (t.name == "script" || t.name == "style")) {
                i = html.indexOf("</${t.name}", i, ignoreCase = true).let { if (it < 0) html.length else html.indexOf('>', it).let { e -> if (e < 0) html.length else e + 1 } }
            } else {
                if (t.name == "pre") pre += if (t.close) -1 else 1
                tag(t, m.value)
            }
            from = i
        }
        flush(html.substring(from))
    }

    private val BLANKS = Regex("""[ \t\r\n]+""")
    private val ENTITY = Regex("""&(#\d{1,7}|#[xX][0-9A-Fa-f]{1,6}|[A-Za-z]{2,8});""")
    private val ENTITIES = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to "\u00a0", "copy" to "©",
        "reg" to "®", "trade" to "™", "hellip" to "…", "mdash" to "—", "ndash" to "–", "middot" to "·", "bull" to "•", "rarr" to "→",
        "larr" to "←", "times" to "×", "check" to "✓", "laquo" to "«", "raquo" to "»")

    fun unescape(s: String): String = if ('&' !in s) s else ENTITY.replace(s) { m ->
        val e = m.groupValues[1]
        if (e[0] != '#') ENTITIES[e] ?: m.value
        else (if (e[1] == 'x' || e[1] == 'X') e.substring(2).toInt(16) else e.substring(1).toInt()).let { if (Character.isValidCodePoint(it) && it != 0) String(Character.toChars(it)) else m.value }
    }

    /** `color` / `background` of a tag's style (or `<font color>`), as [MdPalette.parse] reads them. */
    fun colors(t: MdTag): Pair<Int?, Int?> {
        var fore = t.attrs["color"]?.takeIf { t.name == "font" }?.let(MdPalette::parse)
        var back: Int? = t.attrs["bgcolor"]?.let(MdPalette::parse)
        for (d in t.attrs["style"].orEmpty().split(';')) {
            val name = d.substringBefore(':').trim().lowercase()
            val value = d.substringAfter(':', "")
            if (name == "color") fore = MdPalette.parse(value) ?: fore
            if (name == "background" || name == "background-color") back = MdPalette.parse(value) ?: back
        }
        return fore to back
    }
}
