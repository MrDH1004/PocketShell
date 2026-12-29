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

/** A colored run in a code block. */
data class CodeToken(val start: Int, val end: Int, val kind: Kind) {
    enum class Kind { KEYWORD, STRING, COMMENT, NUMBER }
}

/**
 * Small syntax highlighter for fenced code blocks (no dependency; Prism4j needs an annotation processor and grammar
 * bundles): keywords, strings, comments and numbers for the languages AI answers use most. Unknown or missing
 * language: no colors.
 */
object CodeHighlight {
    private class Lang(val line: List<String>, val block: Pair<String, String>?, val quotes: String, val keywords: Set<String>, val triple: Boolean = false)

    private fun words(s: String) = s.split(' ').filter { it.isNotEmpty() }.toSet()

    private val C_KEYWORDS = "if else for while do switch case default break continue return goto sizeof typedef struct union enum " +
        "const static extern inline void int char short long float double unsigned signed bool true false nullptr NULL " +
        "class public private protected virtual override template typename namespace using new delete this auto"
    private val LANGS: Map<String, Lang> by lazy {
        val kotlin = Lang(listOf("//"), "/*" to "*/", "\"'", words(
            "package import class interface object fun val var if else when for while do return break continue try catch " +
                "finally throw is as in out by data sealed enum open abstract override private public protected internal " +
                "companion inline suspend lateinit const null true false this super typealias init get set vararg",
        ), triple = true)
        val java = Lang(listOf("//"), "/*" to "*/", "\"'", words(
            "package import class interface enum extends implements new return if else for while do switch case default " +
                "break continue try catch finally throw throws public private protected static final abstract void int " +
                "long short byte char boolean float double null true false this super var record instanceof synchronized",
        ))
        val js = Lang(listOf("//"), "/*" to "*/", "\"'`", words(
            "const let var function return if else for while do switch case default break continue try catch finally " +
                "throw new class extends import export from as async await yield typeof instanceof in of null undefined " +
                "true false this super interface type enum implements public private protected readonly static void",
        ))
        val py = Lang(listOf("#"), null, "\"'", words(
            "def class return if elif else for while in not and or is import from as with try except finally raise " +
                "pass break continue lambda yield global nonlocal None True False async await del assert self",
        ), triple = true)
        val c = Lang(listOf("//"), "/*" to "*/", "\"'", words(C_KEYWORDS))
        val cs = Lang(listOf("//"), "/*" to "*/", "\"'", words(
            "$C_KEYWORDS var string object readonly sealed internal partial async await foreach in is as out ref " +
                "params get set value record interface event delegate lock base null yield",
        ))
        val go = Lang(listOf("//"), "/*" to "*/", "\"'`", words(
            "package import func return if else for range switch case default break continue go defer select chan map " +
                "struct interface type var const nil true false",
        ))
        val rust = Lang(listOf("//"), "/*" to "*/", "\"", words(
            "fn let mut pub use mod struct enum impl trait for in while loop if else match return break continue as " +
                "ref move self Self crate super where unsafe async await dyn const static true false None Some Ok Err",
        ))
        val sh = Lang(listOf("#"), null, "\"'", words(
            "if then else elif fi for in do done while until case esac function return export local echo exit set " +
                "unset source true false",
        ))
        val ps = Lang(listOf("#"), "<#" to "#>", "\"'", words(
            "function param if elseif else foreach for while do switch return try catch finally throw begin process end " +
                "\$true \$false \$null",
        ))
        val sql = Lang(listOf("--"), "/*" to "*/", "'\"", words(
            "select from where and or not insert into values update set delete create table drop alter index join left " +
                "right inner outer on group by order having limit as distinct null is in like between union all primary " +
                "key foreign references default SELECT FROM WHERE AND OR NOT INSERT INTO VALUES UPDATE SET DELETE CREATE " +
                "TABLE DROP ALTER INDEX JOIN LEFT RIGHT INNER OUTER ON GROUP BY ORDER HAVING LIMIT AS DISTINCT NULL IS IN " +
                "LIKE BETWEEN UNION ALL PRIMARY KEY FOREIGN REFERENCES DEFAULT",
        ))
        val json = Lang(emptyList(), null, "\"", words("true false null"))
        val yaml = Lang(listOf("#"), null, "\"'", words("true false null yes no"))
        val xml = Lang(emptyList(), "<!--" to "-->", "\"'", emptySet())
        val css = Lang(emptyList(), "/*" to "*/", "\"'", words("important"))
        val bat = Lang(listOf("REM ", "rem ", "::"), null, "\"", words(
            "if else goto call set echo exist not errorlevel for in do exit setlocal endlocal defined IF ELSE GOTO CALL " +
                "SET ECHO EXIST NOT ERRORLEVEL FOR IN DO EXIT SETLOCAL ENDLOCAL DEFINED",
        ))
        mapOf(
            "kotlin" to kotlin, "kt" to kotlin, "kts" to kotlin, "java" to java, "groovy" to java, "gradle" to java,
            "js" to js, "javascript" to js, "ts" to js, "typescript" to js, "jsx" to js, "tsx" to js,
            "python" to py, "py" to py, "c" to c, "cpp" to c, "c++" to c, "h" to c, "hpp" to c, "cc" to c,
            "cs" to cs, "csharp" to cs, "c#" to cs, "go" to go, "golang" to go, "rust" to rust, "rs" to rust,
            "swift" to kotlin, "dart" to java, "php" to js,
            "sh" to sh, "bash" to sh, "shell" to sh, "zsh" to sh, "console" to sh,
            "powershell" to ps, "ps1" to ps, "pwsh" to ps, "sql" to sql, "json" to json, "jsonc" to js,
            "yaml" to yaml, "yml" to yaml, "toml" to yaml, "ini" to yaml, "xml" to xml, "html" to xml, "svg" to xml,
            "css" to css, "scss" to css, "bat" to bat, "cmd" to bat, "batch" to bat,
        )
    }

    fun supports(lang: String): Boolean = lang.lowercase() in LANGS

    fun tokens(code: String, lang: String): List<CodeToken> {
        val l = LANGS[lang.lowercase()] ?: return emptyList()
        val out = ArrayList<CodeToken>()
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            val block = l.block
            if (block != null && code.startsWith(block.first, i)) {
                val end = code.indexOf(block.second, i + block.first.length).let { if (it < 0) n else it + block.second.length }
                out += CodeToken(i, end, CodeToken.Kind.COMMENT)
                i = end
                continue
            }
            if (l.line.any { code.startsWith(it, i) } && lineStartOk(code, i, l)) {
                val end = code.indexOf('\n', i).let { if (it < 0) n else it }
                out += CodeToken(i, end, CodeToken.Kind.COMMENT)
                i = end
                continue
            }
            if (ch in l.quotes) {
                val triple = l.triple && code.startsWith("$ch$ch$ch", i)
                val end = if (triple) {
                    code.indexOf("$ch$ch$ch", i + 3).let { if (it < 0) n else it + 3 }
                } else stringEnd(code, i, ch)
                out += CodeToken(i, end, CodeToken.Kind.STRING)
                i = end
                continue
            }
            if (ch.isDigit() && (i == 0 || !isWord(code[i - 1]))) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_' || (code[j] == '.' && j + 1 < n && code[j + 1].isDigit()))) j++
                out += CodeToken(i, j, CodeToken.Kind.NUMBER)
                i = j
                continue
            }
            if (isWord(ch) || ch == '$') {
                var j = i + 1
                while (j < n && isWord(code[j])) j++
                if (code.substring(i, j) in l.keywords && (i == 0 || code[i - 1] != '.')) out += CodeToken(i, j, CodeToken.Kind.KEYWORD)
                i = j
                continue
            }
            i++
        }
        return out
    }

    /** Batch `REM` / `::` count only at the start of a line; other line comments anywhere. */
    private fun lineStartOk(code: String, i: Int, l: Lang): Boolean {
        if (l.line.none { it == "::" }) return true
        var k = i - 1
        while (k >= 0 && (code[k] == ' ' || code[k] == '\t')) k--
        return k < 0 || code[k] == '\n'
    }

    /** End (exclusive) of a quoted string from [start]; stops at the line end when unclosed. */
    private fun stringEnd(code: String, start: Int, q: Char): Int {
        var j = start + 1
        while (j < code.length) {
            val c = code[j]
            if (c == '\\') { j += 2; continue }
            if (c == q) return j + 1
            if (c == '\n' && q != '`') return j
            j++
        }
        return code.length
    }

    private fun isWord(c: Char) = c.isLetterOrDigit() || c == '_'
}
