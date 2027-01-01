package com.neststudio.pocketshell.core

/** A colored run in code. Colors: [MdPalette.of]. */
data class CodeToken(val start: Int, val end: Int, val kind: Kind) {
    enum class Kind {
        KEYWORD, STRING, COMMENT, NUMBER,
        /** true / false / null. */
        CONSTANT,
        TYPE, FUNCTION, VARIABLE,
        /** XML / HTML element, CSS selector. */
        TAG,
        /** JSON / YAML / INI key, XML attribute, CSS property. */
        PROPERTY,
        /** Annotation, decorator, preprocessor line, diff hunk. */
        META,
        ADDED, REMOVED,
        /** Markdown source only ([MdSource]). */
        HEADING, LINK, MARKER, CODE,
    }
}

/**
 * Small syntax highlighter for code blocks (no dependency; Prism4j needs an annotation processor and grammar bundles).
 * One pass, left to right, never backtracking over a whole text, so time grows with the length. An unclosed string
 * ends at its line (or the text's end where the language allows line breaks). Unknown or missing language: no colors.
 */
object CodeHighlight {
    private class Lang(
        val line: List<String>,
        val block: Pair<String, String>?,
        val quotes: String,
        val keywords: Set<String>,
        /** Keywords in any letter case (SQL, batch, PowerShell). */
        val anyCase: Boolean = false,
        /** Capitalized names are types, `name(` is a call. */
        val names: Boolean = false,
        val triple: Boolean = false,
        /** Escape character inside strings. */
        val escape: Char? = '\\',
        /** Quotes whose strings may run over line ends. */
        val multiline: String = "",
        /** Quotes that take no escapes. */
        val literal: String = "",
        /** `$name` is a variable. */
        val dollar: Boolean = false,
        /** `@name` is an annotation / decorator. */
        val at: Boolean = false,
    )

    private fun words(s: String) = s.split(' ').filter { it.isNotEmpty() }.toSet()

    private val CONSTANTS = words("true false null nullptr NULL None True False undefined NaN Infinity nil TRUE FALSE \$true \$false \$null")

    private const val C_KEYWORDS = "if else for while do switch case default break continue return goto sizeof typedef struct union enum " +
        "const static extern inline void int char short long float double unsigned signed bool auto volatile register"
    private const val CPP_KEYWORDS = "$C_KEYWORDS class public private protected virtual override final template typename namespace using new " +
        "delete this try catch throw constexpr noexcept explicit friend mutable operator static_cast dynamic_cast " +
        "reinterpret_cast const_cast decltype concept requires co_await co_return co_yield wchar_t size_t"

    private val KOTLIN = Lang(listOf("//"), "/*" to "*/", "\"'", words(
        "package import class interface object fun val var if else when for while do return break continue try catch " +
            "finally throw is as in out by data sealed enum open abstract override private public protected internal " +
            "companion inline suspend lateinit const this super typealias init get set vararg operator infix reified where",
    ), names = true, triple = true, at = true)
    private val JAVA = Lang(listOf("//"), "/*" to "*/", "\"'", words(
        "package import class interface enum extends implements new return if else for while do switch case default " +
            "break continue try catch finally throw throws public private protected static final abstract void int " +
            "long short byte char boolean float double this super var record instanceof synchronized volatile transient sealed permits",
    ), names = true, triple = true, at = true)
    private val JS = Lang(listOf("//"), "/*" to "*/", "\"'`", words(
        "const let var function return if else for while do switch case default break continue try catch finally " +
            "throw new class extends import export from as async await yield typeof instanceof in of this super interface " +
            "type enum implements public private protected readonly static void delete get set keyof infer namespace " +
            "declare abstract satisfies string number boolean any unknown never",
    ), names = true, multiline = "`", at = true)
    private val PYTHON = Lang(listOf("#"), null, "\"'", words(
        "def class return if elif else for while in not and or is import from as with try except finally raise " +
            "pass break continue lambda yield global nonlocal async await del assert self cls match case",
    ), names = true, triple = true, at = true)
    private val C = Lang(listOf("//"), "/*" to "*/", "\"'", words(CPP_KEYWORDS), names = true)
    private val CSHARP = Lang(listOf("//"), "/*" to "*/", "\"'", words(
        "if else for foreach while do switch case default break continue return goto sizeof struct enum const static extern void int " +
            "uint char short ushort long ulong float double decimal bool byte sbyte nint class public private protected internal " +
            "virtual override abstract sealed namespace using new this base var string object dynamic readonly partial async await in is as " +
            "out ref params get set init value record interface event delegate operator implicit explicit lock yield when where " +
            "nameof typeof try catch finally throw checked unchecked unsafe fixed stackalloc required file with and or not global",
    ), names = true, triple = true)
    private val GO = Lang(listOf("//"), "/*" to "*/", "\"'`", words(
        "package import func return if else for range switch case default break continue go defer select chan map " +
            "struct interface type var const string int int64 error bool byte rune",
    ), names = true, multiline = "`", literal = "`")
    private val RUST = Lang(listOf("//"), "/*" to "*/", "\"", words(
        "fn let mut pub use mod struct enum impl trait for in while loop if else match return break continue as " +
            "ref move self Self crate super where unsafe async await dyn const static type",
    ), names = true, multiline = "\"")
    private val SHELL = Lang(listOf("#"), null, "\"'", words(
        "if then else elif fi for in do done while until case esac function return export local echo exit set " +
            "unset source cd eval exec read shift trap select declare readonly",
    ), multiline = "\"'", literal = "'", dollar = true)
    private val POWERSHELL = Lang(listOf("#"), "<#" to "#>", "\"'", words(
        "function filter param if elseif else foreach for while do until switch return try catch finally throw begin process end " +
            "break continue exit trap class enum using in default",
    ), anyCase = true, escape = '`', multiline = "\"'", literal = "'", dollar = true)
    private val SQL = Lang(listOf("--"), "/*" to "*/", "'\"", words(
        "select from where and or not insert into values update set delete create table drop alter index join left " +
            "right inner outer cross full on group by order having limit offset as distinct is in like between union all primary " +
            "key foreign references default unique check constraint view trigger procedure function begin end commit rollback " +
            "transaction case when then else exists if add column with recursive over partition asc desc top declare exec go " +
            "int integer bigint smallint varchar nvarchar char text date datetime timestamp decimal numeric float boolean bit",
    ), anyCase = true, escape = null, multiline = "'")
    private val JSON = Lang(emptyList(), null, "\"", emptySet())
    private val JSONC = Lang(listOf("//"), "/*" to "*/", "\"", emptySet())
    private val BATCH = Lang(emptyList(), null, "\"", words(
        "if else goto call set echo exist not errorlevel for in do exit setlocal endlocal defined pause start cd chdir pushd popd " +
            "copy xcopy move del rd md mkdir rmdir type title cls shift equ neq lss leq gtr geq",
    ), anyCase = true, escape = null)

    private val LANGS: Map<String, (String, MutableList<CodeToken>) -> Unit> by lazy {
        val map = HashMap<String, (String, MutableList<CodeToken>) -> Unit>()
        fun put(names: String, run: (String, MutableList<CodeToken>) -> Unit) = words(names).forEach { map[it] = run }
        for ((names, l) in listOf(
            "kotlin kt kts swift" to KOTLIN,
            "java groovy gradle dart" to JAVA,
            "js javascript mjs cjs ts typescript jsx tsx node php" to JS,
            "python py python3" to PYTHON,
            "c cpp c++ h hpp cc cxx objc" to C,
            "cs csharp c#" to CSHARP,
            "go golang" to GO,
            "rust rs" to RUST,
            "sh bash shell zsh console dockerfile makefile" to SHELL,
            "powershell ps1 pwsh ps" to POWERSHELL,
            "sql mysql postgresql postgres sqlite tsql plsql" to SQL,
            "json json5" to JSON,
            "jsonc" to JSONC,
            "bat cmd batch dos" to BATCH,
        )) put(names) { code, out -> scan(code, 0, code.length, l, out) }
        put("yaml yml", ::yaml)
        put("toml ini properties conf cfg env dotenv", ::ini)
        put("xml html htm svg xaml vue xhtml csproj axml", ::xml)
        put("css scss less") { code, out -> css(code, 0, code.length, out) }
        put("diff patch", ::diff)
        put("md markdown") { code, out -> MdSource.scan(code, 0, code.length, null, out) }
        map
    }

    fun supports(lang: String): Boolean = lang.lowercase() in LANGS

    /** The colored runs of [code], in order and not overlapping. */
    fun tokens(code: String, lang: String): List<CodeToken> {
        val run = LANGS[lang.lowercase()] ?: return emptyList()
        return ArrayList<CodeToken>().also { run(code, it) }
    }

    private fun scan(code: String, from: Int, n: Int, l: Lang, out: MutableList<CodeToken>) {
        fun add(s: Int, e: Int, k: CodeToken.Kind) { if (e > s) out += CodeToken(s, e, k) }
        var i = from
        var lineStart = true // only blanks since the line began
        var last = '\n' // last character that is not blank (tells a JS regex from a division)
        while (i < n) {
            val ch = code[i]
            if (ch == '\n') { lineStart = true; last = '\n'; i++; continue }
            if (ch == ' ' || ch == '\t' || ch == '\r') { i++; continue }
            val first = lineStart
            lineStart = false
            val prev = if (i > from) code[i - 1] else '\n'
            val before = last
            last = ch
            val block = l.block
            if (block != null && code.startsWith(block.first, i)) {
                val end = after(code, block.second, i + block.first.length, n)
                add(i, end, CodeToken.Kind.COMMENT)
                i = end
                last = before
                continue
            }
            // "#" in the middle of a shell word ("a#b", "$#") is no comment.
            if (l.line.any { code.startsWith(it, i) } && (ch != '#' || first || prev in " \t;({[,)}]" || l === PYTHON)) {
                val end = lineEnd(code, i, n)
                add(i, end, CodeToken.Kind.COMMENT)
                i = end
                continue
            }
            if (l === BATCH) {
                if (first && code.startsWith("::", i) || (first || before in "&|@(") && isRem(code, i, n)) {
                    val end = lineEnd(code, i, n)
                    add(i, end, CodeToken.Kind.COMMENT)
                    i = end
                    continue
                }
                if (first && ch == ':') {
                    val end = lineEnd(code, i, n)
                    add(i, end, CodeToken.Kind.FUNCTION)
                    i = end
                    continue
                }
                if (ch == '%' || ch == '!') {
                    val end = batchVariable(code, i, n)
                    if (end > i) { add(i, end, CodeToken.Kind.VARIABLE); i = end; continue }
                }
            }
            if (ch == '#' && first && (l === C || l === CSHARP)) { // #include <x>, #region
                var j = i + 1
                while (j < n && (code[j] == ' ' || code[j].isLetter())) j++
                while (j > i && code[j - 1] == ' ') j--
                add(i, j, CodeToken.Kind.META)
                i = j
                if (l === C && code.regionMatches(i - 7, "include", 0, 7)) {
                    val open = code.indexOf('<', i)
                    val end = lineEnd(code, i, n)
                    if (open in i until end) {
                        add(open, code.indexOf('>', open).let { if (it < 0 || it >= end) end else it + 1 }, CodeToken.Kind.STRING)
                        i = end
                    }
                }
                continue
            }
            if (l === CSHARP && (ch == '@' || ch == '$')) { // @"a\b", $"..", $@".."
                var j = i
                while (j < n && (code[j] == '@' || code[j] == '$')) j++
                if (j < n && code[j] == '"') {
                    val end = when {
                        code.startsWith("\"\"\"", j) -> after(code, "\"\"\"", j + 3, n)
                        code.substring(i, j).contains('@') -> doubled(code, j, '"', n)
                        else -> stringEnd(code, j, '"', l, n)
                    }
                    add(i, end, CodeToken.Kind.STRING)
                    i = end
                    continue
                }
            }
            if (l === POWERSHELL && ch == '@' && i + 1 < n && (code[i + 1] == '"' || code[i + 1] == '\'')) { // here-string
                val end = after(code, "\n${code[i + 1]}@", i + 2, n)
                add(i, end, CodeToken.Kind.STRING)
                i = end
                continue
            }
            if (ch in l.quotes) {
                val end = when {
                    l.triple && i + 2 < n && code[i + 1] == ch && code[i + 2] == ch -> after(code, "$ch$ch$ch", i + 3, n)
                    l === SQL -> doubled(code, i, ch, n)
                    else -> stringEnd(code, i, ch, l, n)
                }
                // A JSON key reads differently from a JSON value.
                val key = (l === JSON || l === JSONC) && nextChar(code, end, n) == ':'
                add(i, end, if (key) CodeToken.Kind.PROPERTY else CodeToken.Kind.STRING)
                i = end
                continue
            }
            if (ch == '/' && l === JS && before in "\n(,=:[!&|?{};>") {
                val end = regexEnd(code, i, n)
                if (end > 0) { add(i, end, CodeToken.Kind.STRING); i = end; continue }
            }
            if (ch.isDigit() && !isWord(prev)) {
                var j = i + 1
                while (j < n && (code[j].isLetterOrDigit() || code[j] == '_' ||
                        (code[j] == '.' || code[j] == '\'' && l === C) && j + 1 < n && code[j + 1].isDigit())) j++
                add(i, j, CodeToken.Kind.NUMBER)
                i = j
                continue
            }
            if (ch == '@' && l.at && i + 1 < n && (code[i + 1].isLetter() || code[i + 1] == '_')) {
                var j = i + 1
                while (j < n && (isWord(code[j]) || code[j] == '.')) j++
                add(i, j, CodeToken.Kind.META)
                i = j
                continue
            }
            if (ch == '$' && l.dollar) {
                var j = i + 1
                if (j < n && code[j] == '{') {
                    val end = lineEnd(code, j, n)
                    j = code.indexOf('}', j).let { if (it < 0 || it >= end) end else it + 1 }
                } else if (j < n && (isWord(code[j]) || code[j] in "?!#*@$")) {
                    val word = isWord(code[j])
                    j++
                    while (word && j < n && (isWord(code[j]) || code[j] == ':' && l === POWERSHELL && j + 1 < n && code[j + 1].isLetter())) j++
                }
                if (j > i + 1) add(i, j, if (code.substring(i, minOf(j, i + 8)).lowercase() in CONSTANTS) CodeToken.Kind.CONSTANT else CodeToken.Kind.VARIABLE)
                i = j
                continue
            }
            if (isWord(ch)) {
                var j = i + 1
                while (j < n && isWord(code[j])) j++
                // Verb-Noun cmdlets are one name.
                if (l === POWERSHELL && ch.isLetter() && j + 1 < n && code[j] == '-' && code[j + 1].isLetter() && prev != '-') {
                    j++
                    while (j < n && (isWord(code[j]) || code[j] == '-')) j++
                    add(i, j, CodeToken.Kind.FUNCTION)
                } else if (j - i <= MAX_WORD) {
                    val word = code.substring(i, j)
                    val member = prev == '.'
                    when {
                        !member && word in CONSTANTS -> add(i, j, CodeToken.Kind.CONSTANT)
                        !member && (if (l.anyCase) word.lowercase() else word) in l.keywords && !(prev == '-' && l === POWERSHELL) ->
                            add(i, j, CodeToken.Kind.KEYWORD)
                        l === SQL && word.equals("null", ignoreCase = true) -> add(i, j, CodeToken.Kind.CONSTANT)
                        l.names && ch.isUpperCase() && word.any { it.isLowerCase() } &&
                            !(j < n && code[j] == '(' && (member || l === CSHARP || l === GO || l === C)) ->
                            if (!member) add(i, j, CodeToken.Kind.TYPE)
                        l.names && j < n && code[j] == '(' -> add(i, j, CodeToken.Kind.FUNCTION)
                    }
                }
                last = 'a'
                i = j
                continue
            }
            i++
        }
    }

    /** Tags, attributes, values and comments; `<script>` / `<style>` bodies in their own language. */
    private fun xml(code: String, out: MutableList<CodeToken>) {
        val n = code.length
        var i = 0
        while (i < n) {
            val lt = code.indexOf('<', i)
            if (lt < 0) return
            if (code.startsWith("<!--", lt)) {
                val end = after(code, "-->", lt + 4, n)
                out += CodeToken(lt, end, CodeToken.Kind.COMMENT)
                i = end
                continue
            }
            if (code.startsWith("<![CDATA[", lt)) {
                val end = after(code, "]]>", lt + 9, n)
                out += CodeToken(lt, end, CodeToken.Kind.STRING)
                i = end
                continue
            }
            var j = lt + 1
            if (j < n && code[j] in "/?!") j++
            if (j >= n || !(code[j].isLetter() || code[j] == '_')) { i = lt + 1; continue }
            val nameAt = j
            while (j < n && (isWord(code[j]) || code[j] in "-:.")) j++
            val name = code.substring(nameAt, j).lowercase()
            out += CodeToken(lt, j, CodeToken.Kind.TAG)
            while (j < n && code[j] != '>' && code[j] != '<') {
                val c = code[j]
                if (c == '"' || c == '\'') {
                    val end = after(code, c.toString(), j + 1, n)
                    out += CodeToken(j, end, CodeToken.Kind.STRING)
                    j = end
                } else if (isWord(c)) {
                    val s = j
                    while (j < n && (isWord(code[j]) || code[j] in "-:.")) j++
                    out += CodeToken(s, j, CodeToken.Kind.PROPERTY)
                } else if (c in "/?" && j + 1 < n && code[j + 1] == '>') {
                    break
                } else j++
            }
            if (j < n && code[j] != '<') {
                val end = code.indexOf('>', j) + 1
                out += CodeToken(j, end, CodeToken.Kind.TAG)
                j = end
            }
            i = j
            if (code[lt + 1] != '/' && (name == "script" || name == "style")) {
                val close = code.indexOf("</$name", i, ignoreCase = true).let { if (it < 0) n else it }
                if (name == "script") scan(code, i, close, JS, out) else css(code, i, close, out)
                i = close
            }
        }
    }

    private fun css(code: String, from: Int, n: Int, out: MutableList<CodeToken>) {
        var i = from
        var depth = 0
        while (i < n) {
            val c = code[i]
            when {
                code.startsWith("/*", i) -> { val e = after(code, "*/", i + 2, n); out += CodeToken(i, e, CodeToken.Kind.COMMENT); i = e }
                c == '"' || c == '\'' -> { val e = stringEnd(code, i, c, JS, n); out += CodeToken(i, e, CodeToken.Kind.STRING); i = e }
                c == '{' -> { depth++; i++ }
                c == '}' -> { if (depth > 0) depth--; i++ }
                c == '@' -> { val e = cssWord(code, i + 1, n); out += CodeToken(i, e, CodeToken.Kind.KEYWORD); i = e }
                c == '#' && depth > 0 || c.isDigit() -> {
                    var e = cssWord(code, i + 1, n)
                    while (e < n && (code[e] == '.' || code[e] == '%')) e = cssWord(code, e + 1, n)
                    out += CodeToken(i, e, CodeToken.Kind.NUMBER); i = e
                }
                c.isLetter() || c == '-' || c == '.' || c == '#' || c == ':' && depth == 0 -> {
                    val e = cssWord(code, i + 1, n)
                    val next = if (e < n) code[e] else ' '
                    // "a:hover {" nested in a rule (scss, @media) is a selector; "a: b;" a property.
                    when {
                        depth == 0 || c == '.' || c == '#' -> if (e > i + 1 || c.isLetter()) out += CodeToken(i, e, CodeToken.Kind.TAG)
                        next == '(' -> out += CodeToken(i, e, CodeToken.Kind.FUNCTION)
                        nextChar(code, e, n) == ':' && startsDeclaration(code, i, from) -> out += CodeToken(i, e, CodeToken.Kind.PROPERTY)
                        nextChar(code, e, n) == '{' -> out += CodeToken(i, e, CodeToken.Kind.TAG)
                    }
                    i = e
                }
                else -> i++
            }
        }
    }

    private fun startsDeclaration(code: String, i: Int, from: Int): Boolean {
        var k = i - 1
        while (k >= from && code[k].isWhitespace()) k--
        return k < from || code[k] in "{;}/"
    }

    private fun cssWord(code: String, from: Int, n: Int): Int {
        var j = from
        while (j < n && (isWord(code[j]) || code[j] == '-')) j++
        return j
    }

    private val YAML_KEY = Regex("""[ \t]*(?:- +)*("[^"\n]*"|'[^'\n]*'|[^\s#&*!|>'"%@`\[\]{},:-][^:#\n]*|-[^\s:#][^:#\n]*) *:(?=[ \t\r]|$)""")

    private fun yaml(code: String, out: MutableList<CodeToken>) = lines(code) { s, e ->
        var i = s
        val line = if (e - s > MAX_LINE) code.substring(s, s + MAX_LINE) else code.substring(s, e)
        if (line.startsWith("---") || line.startsWith("...")) {
            out += CodeToken(s, e, CodeToken.Kind.META)
            return@lines
        }
        YAML_KEY.matchAt(line, 0)?.groups?.get(1)?.let {
            out += CodeToken(s + it.range.first, s + it.range.last + 1, CodeToken.Kind.PROPERTY)
            i = s + it.range.last + 1
        }
        values(code, i, e, out, "#")
    }

    private fun ini(code: String, out: MutableList<CodeToken>) = lines(code) { s, e ->
        var i = s
        while (i < e && (code[i] == ' ' || code[i] == '\t')) i++
        if (i >= e) return@lines
        if (code[i] == '#' || code[i] == ';') { out += CodeToken(i, e, CodeToken.Kind.COMMENT); return@lines }
        if (code[i] == '[') {
            val close = code.lastIndexOf(']', e - 1)
            if (close > i) { out += CodeToken(i, close + 1, CodeToken.Kind.TYPE); i = close + 1 }
        } else {
            var eq = i
            while (eq < e && code[eq] != '=' && code[eq] != ':') eq++
            if (eq < e) {
                out += CodeToken(i, eq, CodeToken.Kind.PROPERTY)
                i = eq + 1
            }
        }
        values(code, i, e, out, "#;")
    }

    /** Strings, numbers, constants and a comment in one line of YAML / INI. */
    private fun values(code: String, from: Int, end: Int, out: MutableList<CodeToken>, comment: String) {
        var i = from
        while (i < end) {
            val c = code[i]
            val starts = i == 0 || code[i - 1].isWhitespace() || code[i - 1] in ",[{:="
            if (c in comment && (i == 0 || code[i - 1].isWhitespace())) { out += CodeToken(i, end, CodeToken.Kind.COMMENT); return }
            if (starts && (c == '"' || c == '\'')) {
                val e = code.indexOf(c, i + 1).let { if (it < 0 || it >= end) end else it + 1 }
                out += CodeToken(i, e, CodeToken.Kind.STRING)
                i = e
            } else if (starts && (c == '&' || c == '*' || c == '!') && i + 1 < end && code[i + 1].isLetter()) {
                var e = i + 1
                while (e < end && !code[e].isWhitespace() && code[e] != ',') e++
                out += CodeToken(i, e, CodeToken.Kind.VARIABLE)
                i = e
            } else if (starts && !c.isWhitespace()) {
                var e = i
                while (e < end && code[e] !in ",]} \t\r") e++
                if (e > i && e - i <= MAX_WORD) {
                    val w = code.substring(i, e)
                    if (w.lowercase() in YAML_WORDS) out += CodeToken(i, e, CodeToken.Kind.CONSTANT)
                    else if (w[0].isDigit() || w.length > 1 && w[0] in "-+." && w[1].isDigit()) out += CodeToken(i, e, CodeToken.Kind.NUMBER)
                }
                i = maxOf(e, i + 1)
            } else i++
        }
    }

    private val YAML_WORDS = words("true false null yes no on off ~")

    private fun diff(code: String, out: MutableList<CodeToken>) = lines(code) { s, e ->
        if (e == s) return@lines
        val kind = when {
            code.startsWith("+++", s) || code.startsWith("---", s) || code.startsWith("@@", s) ||
                code.startsWith("diff ", s) || code.startsWith("index ", s) -> CodeToken.Kind.META
            code[s] == '+' -> CodeToken.Kind.ADDED
            code[s] == '-' -> CodeToken.Kind.REMOVED
            else -> return@lines
        }
        out += CodeToken(s, e, kind)
    }

    private inline fun lines(code: String, each: (Int, Int) -> Unit) {
        var s = 0
        while (s < code.length) {
            val e = lineEnd(code, s, code.length)
            each(s, e)
            s = e + 1
        }
    }

    private fun lineEnd(code: String, from: Int, n: Int) = code.indexOf('\n', from).let { if (it < 0 || it > n) n else it }

    /** Just after the next [mark] from [from], or [n]. */
    private fun after(code: String, mark: String, from: Int, n: Int) = code.indexOf(mark, from).let { if (it < 0) n else minOf(n, it + mark.length) }

    private fun nextChar(code: String, from: Int, n: Int): Char {
        var j = from
        while (j < n && (code[j] == ' ' || code[j] == '\t')) j++
        return if (j < n) code[j] else '\n'
    }

    private fun isRem(code: String, i: Int, n: Int) = code.regionMatches(i, "rem", 0, 3, ignoreCase = true) && (i + 3 >= n || code[i + 3].isWhitespace())

    /** End of `%NAME%`, `%~dp0`, `%1`, `%%i` or `!NAME!` at [i]; [i] when it is none. */
    private fun batchVariable(code: String, i: Int, n: Int): Int {
        val c = code[i]
        if (c == '%' && i + 1 < n) {
            if (code[i + 1] == '~') {
                var j = i + 2
                while (j < n && code[j].isLetterOrDigit()) j++
                return j
            }
            if (code[i + 1].isDigit() || code[i + 1] == '*') return i + 2
            if (code[i + 1] == '%') return if (i + 2 < n && code[i + 2].isLetter()) i + 3 else i
        }
        var j = i + 1
        while (j < n && code[j] != c && code[j] != '\n' && code[j] != ' ' && code[j] != '"') j++
        return if (j < n && code[j] == c && j > i + 1) j + 1 else i
    }

    /** End of a string where the quote is written twice to mean itself; it may run over lines. */
    private fun doubled(code: String, start: Int, q: Char, n: Int): Int {
        var j = start + 1
        while (j < n) {
            if (code[j] == q) { if (j + 1 < n && code[j + 1] == q) j++ else return j + 1 }
            j++
        }
        return n
    }

    /** End (exclusive) of a quoted string from [start]; stops at the line end when unclosed. */
    private fun stringEnd(code: String, start: Int, q: Char, l: Lang, n: Int): Int {
        var j = start + 1
        while (j < n) {
            val c = code[j]
            if (c == l.escape && q !in l.literal) { j += 2; continue }
            if (c == q) return j + 1
            if (c == '\n' && q !in l.multiline) return j
            j++
        }
        return n
    }

    /** End of a JS regular expression at [start], or -1 when this line has none. */
    private fun regexEnd(code: String, start: Int, n: Int): Int {
        var j = start + 1
        var set = false
        while (j < n && code[j] != '\n') {
            when (code[j]) {
                '\\' -> j++
                '[' -> set = true
                ']' -> set = false
                '/' -> if (!set) {
                    j++
                    while (j < n && code[j].isLetter()) j++
                    return j
                }
            }
            j++
        }
        return -1
    }

    private fun isWord(c: Char) = c.isLetterOrDigit() || c == '_'

    private const val MAX_WORD = 64
    private const val MAX_LINE = 2000
}

/**
 * Light coloring of markdown source: headings, code, links, list and quote marks. For the editor it runs over the
 * shown lines only; [fenceAt] tells how the first of them starts.
 */
object MdSource {
    private val HEADING = Regex("""[ ]{0,3}#{1,6}(?:[ \t].*)?""")
    private val LIST = Regex("""[ \t]*([-*+]|\d{1,9}[.)])(?:[ \t]+(\[[ xX]])(?=[ \t])|(?=[ \t]))""")
    private val QUOTE = Regex("""[ ]{0,3}(?:>[ ]?)+""")
    // Every part is bounded, so a huge line without a closing mark stays fast.
    private val INLINE = Regex("""(`+)(?!`)[^\n]{1,400}?(?<!`)\1(?!`)|!?\[[^\[\]\n]{0,300}]\([^()\s]{0,600}(?:[ ]"[^"\n]{0,200}")?\)|<?https?://[^\s<>)\]]{1,600}>?|</?[A-Za-z][A-Za-z0-9-]{0,30}(?:[ ][^<>\n]{0,300})?/?>|<!--[^\n]{0,400}?-->""")

    /** The fence (its marks, like "```") open at [pos], or null. */
    fun fenceAt(text: CharSequence, pos: Int): String? {
        var open: String? = null
        var s = 0
        while (s < pos) {
            var e = s
            while (e < pos && text[e] != '\n') e++
            open = next(text, s, e, open)
            s = e + 1
        }
        return open
    }

    /** The open fence after the line [s]..[e]. */
    private fun next(text: CharSequence, s: Int, e: Int, open: String?): String? {
        var i = s
        while (i < e && (text[i] == ' ' || text[i] == '\t' || text[i] in "-*+>")) i++
        val c = if (i < e) text[i] else return open
        if (c != '`' && c != '~') return open
        var j = i
        while (j < e && text[j] == c) j++
        if (j - i < 3) return open
        if (open == null) {
            if (c == '`') for (k in j until e) if (text[k] == '`') return null // ```code``` in one line
            return text.subSequence(i, j).toString()
        }
        if (c != open[0] || j - i < open.length) return open
        for (k in j until e) if (!text[k].isWhitespace()) return open
        return null
    }

    fun scan(text: CharSequence, from: Int, to: Int, fence: String?, out: MutableList<CodeToken>) {
        var open = fence
        var s = from
        while (s < to) {
            var e = s
            while (e < to && text[e] != '\n') e++
            val was = open
            open = next(text, s, e, open)
            if (was != null || open != null) {
                if (e > s) out += CodeToken(s, e, if (was != null && open != null) CodeToken.Kind.CODE else CodeToken.Kind.META)
            } else if (e > s) line(text.subSequence(s, minOf(e, s + MAX_LINE)).toString(), s, out)
            s = e + 1
        }
    }

    private fun line(line: String, at: Int, out: MutableList<CodeToken>) {
        if (HEADING.matches(line)) {
            out += CodeToken(at, at + line.length, CodeToken.Kind.HEADING)
            return
        }
        var i = 0
        QUOTE.matchAt(line, 0)?.let { out += CodeToken(at, at + it.value.trimEnd().length, CodeToken.Kind.MARKER); i = it.value.length }
        LIST.matchAt(line, i)?.let { m ->
            val g = m.groups[1]!!.range
            out += CodeToken(at + g.first, at + maxOf(g.last, m.groups[2]?.range?.last ?: 0) + 1, CodeToken.Kind.MARKER)
            i = m.range.last + 1
        }
        for (m in INLINE.findAll(line, i)) {
            val kind = when {
                m.value[0] == '`' -> CodeToken.Kind.CODE
                m.value.startsWith("<!--") -> CodeToken.Kind.COMMENT
                m.value[0] == '<' && !m.value.startsWith("<http") -> CodeToken.Kind.TAG
                else -> CodeToken.Kind.LINK
            }
            out += CodeToken(at + m.range.first, at + m.range.last + 1, kind)
        }
    }

    private const val MAX_LINE = 4000
}
