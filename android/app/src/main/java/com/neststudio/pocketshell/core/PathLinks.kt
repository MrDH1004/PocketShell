package com.neststudio.pocketshell.core

import com.neststudio.pocketshell.core.TerminalLinks.Link

/**
 * PC file paths in one line of text: absolute Windows paths (`C:\a\b.md`, `D:/x.png:12`, `/c/a/b`, `file:///C:/a`,
 * `\\server\share\a`), and relative ones with a known file type (`src/app.kt:40`, or a bare `README.md` / `shot.png`).
 * Quotes and backticks hold a path with spaces together. Where the text leaves it open where a path ends, the likeliest
 * reading is the link and the rest are [Link.others]: the tap asks the PC which of them exists (ui/PcLinks).
 * Paths of other machines (`/home/…`) are not links.
 */
internal object PathLinks {
    /** File types a bare name (no folder) is a link for: what the app shows, plays or runs. */
    private val NAME_TYPES = setOf(
        "md", "markdown", "txt", "log", "csv", "pdf", "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "svg", "html", "htm",
        "mp4", "m4v", "3gp", "mov", "mkv", "webm", "mp3", "m4a", "m4b", "aac", "wav", "flac", "ogg", "oga", "opus", "amr", "mka", "weba", "wma",
        "doc", "docx", "xls", "xlsx", "xlsm", "ppt", "pptx", "hwp", "hwpx", "odt", "ods", "odp", "rtf",
        "zip", "7z", "rar", "tar", "tgz", "gz", "bat", "cmd",
    )

    /** More types a relative path with a folder (`src/app.kt`) is a link for. */
    private val PATH_TYPES = NAME_TYPES + setOf(
        "kt", "kts", "java", "cs", "py", "js", "mjs", "ts", "tsx", "jsx", "json", "yaml", "yml", "toml", "xml",
        "css", "c", "h", "cpp", "hpp", "go", "rs", "rb", "php", "sh", "ps1", "sql", "gradle", "ini", "cfg",
        "conf",
    )

    /** Every type that ends a file name inside a longer run of text (`a.zip를`, `a.exe(3MB)`). */
    private val KNOWN = PATH_TYPES + setOf(
        "exe", "dll", "msi", "apk", "aab", "jar", "iso", "bin", "dat", "db", "sqlite", "lnk", "url",
        "tsv", "jsonl", "ndjson", "geojson", "ipynb", "vue", "svelte", "scss", "less", "lua", "dart", "swift", "cc", "cjs", "properties",
        "csproj", "sln", "vcxproj", "props", "targets", "lock", "env", "unity", "prefab", "asset", "meta", "fbx", "glb", "stl", "psd",
        "ico", "tif", "tiff", "avif", "ttf", "otf", "woff", "woff2", "avi", "aif", "aiff", "ape", "srt", "vtt", "smi", "tex", "pem", "reg",
    )

    private const val N = """A-Za-z0-9_\-가-힣"""
    private val REL = Regex(
        """(?<![A-Za-z0-9_./\\:@가-힣$%~}\-])(?:\.{1,2}[\\/]){0,8}(?:[$N.]+[\\/]){0,40}[$N][$N.]*\.([A-Za-z0-9]{1,8})(?::\d+(?::\d+)?)?(?![A-Za-z0-9_\\/\-]|\.[A-Za-z0-9])""",
    )
    private val DOMAIN = Regex("""^[A-Za-z0-9\-]+(?:\.[A-Za-z0-9\-]+)*\.(?:com|org|net|io|dev|co|kr|ai|app|gov|edu|me|jp|cn)[\\/]""", RegexOption.IGNORE_CASE)
    private val LINE = Regex(""":\d+(?::\d+)?(?![A-Za-z0-9_])""")
    private val DOTS = Regex("""[\\/]\.{3,}(?:[\\/]|$)""")
    private val SWITCH = Regex(""" [-/]""")
    private val QUOTED = Regex("""([`"])([^`"<>|*?:]{1,200})\1|“([^“”<>|*?:]{1,200})”|(?<![A-Za-z0-9])'([^'"<>|*?:]{1,200})'(?![A-Za-z])|「([^「」<>|*?:]{1,200})」""")
    private val NEW_START = Regex("""^(?:[A-Za-z]:[\\/]|https?://|file://|[\\/\-•*>])""", RegexOption.IGNORE_CASE)
    private val HANGUL_END = Regex("""(?<=[가-힣])(?:에서|으로|까지|부터|에|를|을|의|와|과|는|은|로|도|만|이|가)$""")
    private val STOP_WORD = Regex(
        """[가-힣A-Za-z0-9_.]*[가-힣](?:에서|으로|까지|부터|에|를|을|의|와|는|은)|에|를|을|의|와|과|는|은|로|도|이|가|및|또는|and|or|to|in|on|at|for|from|with|is|was|are|as|into""",
        RegexOption.IGNORE_CASE,
    )
    private const val MAX_WORDS = 8
    private const val MAX_OTHERS = 12

    private const val OPENERS = "\"'`“‘「『《<"
    private const val CLOSERS = "\"'`”’」』》>"

    /** Quote that closes the one right before [start] in [text], or null when there is none. */
    fun closer(text: String, start: Int): Char? = text.getOrNull(start - 1)?.let { OPENERS.indexOf(it) }?.takeIf { it >= 0 }?.let { CLOSERS[it] }

    /** May a line hold a path at all? Cheap, asked for every line shown. */
    fun mayHold(line: String): Boolean = line.any { it == '\\' || it == '/' || it == '.' }

    private fun legal(c: Char): Boolean = when {
        c <= ' ' || c == '\u00a0' || c == '\u007f' -> false
        c < '\u007f' -> c !in "\"'`<>|*?:"
        c in '\u2018'..'\u201F' || c == '…' || c in '\u2190'..'\u21FF' || c in '\u2500'..'\u257F' -> false
        c in '\u3000'..'\u3002' || c in '\u3008'..'\u3011' || c in '\u3014'..'\u301F' -> false
        c in "\uFF01\uFF08\uFF09\uFF0C\uFF1A\uFF1B\uFF1F" -> false
        else -> true
    }

    private fun tokenEnd(line: String, from: Int): Int {
        var i = from
        while (i < line.length && legal(line[i])) i++
        return i
    }

    private fun isSep(c: Char) = c == '\\' || c == '/'
    private fun hangul(c: Char) = c in '가'..'힣'

    private fun alnum(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
    private fun letter(c: Char) = c in 'a'..'z' || c in 'A'..'Z'

    /**
     * The next absolute path from [from] on: where it starts, and where its own characters do after the drive or server
     * (`file:///` first, so its body is the drive). By hand: this runs for every line on the screen while output comes.
     */
    private fun nextStart(line: String, from: Int): IntArray? {
        val n = line.length
        for (i in from until n) when (line[i]) {
            ':' -> if (i > from && i + 1 < n && isSep(line[i + 1]) && letter(line[i - 1]) &&
                (i == 1 || line[i - 2].let { !alnum(it) && it != '_' && !isSep(it) })) return intArrayOf(i - 1, i + 2)
            '/' -> if (i + 3 < n && letter(line[i + 1]) && line[i + 2] == '/' && line[i + 3] > ' ' && line[i + 3] != '/' &&
                (i == 0 || line[i - 1].let { !alnum(it) && !hangul(it) && it !in "_\\/.:~$%}-" })) return intArrayOf(i, i + 3)
            '\\' -> if (i + 2 < n && line[i + 1] == '\\' && (alnum(line[i + 2]) || line[i + 2] == '_') &&
                (i == 0 || line[i - 1].let { !alnum(it) && it !in "_\\:" })) {
                var j = i + 2
                while (j < n && (alnum(line[j]) || line[j] in "_.$-")) j++
                if (j + 1 < n && line[j] == '\\' && line[j + 1] > ' ' && line[j + 1] != '\\') return intArrayOf(i, j + 1)
            }
            'f' -> if (line.startsWith("file://", i)) {
                val local = i + 8
                if (local + 2 < n && line[local - 1] == '/' && letter(line[local]) && line[local + 1] == ':' && isSep(line[local + 2])) return intArrayOf(i, local)
                val slash = line.indexOf('/', i + 7)
                if (i + 7 < n && alnum(line[i + 7]) && slash in 0 until n - 1 && line.substring(i + 7, slash).none { it <= ' ' } && line[slash + 1] > ' ' && line[slash + 1] != '/') {
                    return intArrayOf(i, i + 7)
                }
            }
        }
        return null
    }

    /** End of the known file type in the name [seg] (`a.jpg를` → 5), or -1. */
    private fun knownEnd(seg: String): Int {
        var dot = seg.indexOf('.', 1)
        while (dot >= 0) {
            var e = dot + 1
            while (e < seg.length && alnum(seg[e])) e++
            val after = seg.getOrNull(e)
            val goesOn = after == '_' || after == '-' || (after == '.' && seg.getOrNull(e + 1)?.let(::alnum) == true)
            if (e - dot in 2..9 && !goesOn && seg.substring(dot + 1, e).lowercase() in KNOWN) return e
            dot = seg.indexOf('.', dot + 1)
        }
        return -1
    }

    /** Does [path] (maybe with `:line`) end in a known file type? */
    fun finished(path: String): Boolean {
        val bare = path.replace(Regex(""":\d+(?::\d+)?$"""), "")
        val seg = bare.substring(bare.indexOfLast(::isSep) + 1)
        return knownEnd(seg) == seg.length && seg.isNotEmpty()
    }

    /** Is [word], cut at the edge, the start of a relative path rather than `and/or` or a date? */
    fun surelyPath(word: String): Boolean = word.any(::letter) && (word.count(::isSep) >= 2 || word.any(::isSep) && word.substring(word.indexOfLast(::isSep) + 1).any { it in "_-." || it in '0'..'9' })

    private class Tidy(val end: Int, val known: Boolean, val trimmed: Boolean)

    /** Where the path `line[start, end)` really ends: at its file type, else without punctuation and particles. */
    private fun tidy(line: String, start: Int, end: Int): Tidy {
        var seg = end
        while (seg > start && !isSep(line[seg - 1])) seg--
        val k = knownEnd(line.substring(seg, end))
        if (k > 0) return Tidy(seg + k, known = true, trimmed = seg + k < end)
        var s = TerminalLinks.trimEnd(line.substring(start, end))
        while (true) {
            val m = TerminalLinks.PARTICLES.find(s) ?: break
            val name = s.substring(s.indexOfLast(::isSep) + 1, m.range.first.coerceAtLeast(s.indexOfLast(::isSep) + 1))
            // `결과-v2로` keeps its ending like a web address does; `보고서.zip을` does not.
            if (name.isEmpty() || (name.any(::hangul) && !Regex("""\.[A-Za-z0-9]{1,8}$""").containsMatchIn(name))) break
            s = TerminalLinks.trimEnd(s.substring(0, m.range.first))
        }
        return Tidy(start + s.length, known = false, trimmed = start + s.length < end)
    }

    /** The paths in [line] outside [taken] (its web addresses), in order. */
    fun find(line: String, taken: List<Link>): List<Link> {
        if (!mayHold(line)) return emptyList()
        val out = mutableListOf<Link>()
        fun free(from: Int, to: Int) = taken.none { from < it.end && it.start < to } && out.none { from < it.end && it.start < to }
        var at = 0
        while (at < line.length) {
            val (from, body) = nextStart(line, at) ?: break
            val l = if (free(from, body)) absolute(line, from, body) else null
            if (l != null) out += l
            at = l?.end ?: if (line.startsWith("file:", from)) from + 7 else body
        }
        // A relative name has a type: a dot with a letter or digit behind it.
        if ((1 until line.length).none { line[it - 1] == '.' && alnum(line[it]) }) return out
        val whole = quotedNames(line)
        for ((range, sure) in whole) {
            if (!sure || !free(range.first, range.last + 1)) continue
            val name = line.substring(range)
            out += Link(range.first, range.last + 1, name, REL.findAll(name).filter(::known).map { it.value }.toList().takeLast(1))
        }
        for (m in REL.findAll(line)) {
            val from = m.range.first
            if (!known(m) || !free(from, m.range.last + 1)) continue
            val others = whole.filter { from in it.first }.map { line.substring(it.first) } + wordsBefore(line, from).map { line.substring(it, m.range.last + 1) }
            out += Link(from, m.range.last + 1, m.value, others.distinct())
        }
        return out.sortedBy { it.start }
    }

    private fun known(m: MatchResult): Boolean {
        val folder = m.value.any(::isSep)
        return m.groupValues[1].lowercase() in (if (folder) PATH_TYPES else NAME_TYPES) && !(folder && DOMAIN.containsMatchIn(m.value))
    }

    /** Quoted relative names with spaces that end in a known type; second: surely one name, not a command (`cat a.md`). */
    private fun quotedNames(line: String): List<Pair<IntRange, Boolean>> {
        if (line.none { it in "`\"“'「" }) return emptyList()
        return QUOTED.findAll(line).mapNotNull { m ->
            val g = (2..5).firstNotNullOfOrNull { m.groups[it] } ?: return@mapNotNull null
            val s = g.value
            if (' ' !in s || s != s.trim() || s.any { it != ' ' && !legal(it) } || NEW_START.containsMatchIn(s) || !finished(s)) return@mapNotNull null
            val type = s.substringAfterLast('.').lowercase()
            if (type !in (if (s.any(::isSep)) PATH_TYPES else NAME_TYPES)) return@mapNotNull null
            val first = s.substringBefore(' ')
            val rest = s.substringAfter(' ')
            // More than one file in it, or it starts like a command or a sentence.
            val sure = !SWITCH.containsMatchIn(s) && !finished(first) && s.count { it == ' ' } <= 5 && !STOP_WORD.matches(first) &&
                !(first.all { it in 'a'..'z' } && !rest.any(::isSep)) && first.firstOrNull()?.let { it.isLetterOrDigit() || it == '.' } == true
            g.range to sure
        }.toList()
    }

    /** Starts of the up to three words before [from] that may belong to an unquoted name with spaces. */
    private fun wordsBefore(line: String, from: Int): List<Int> {
        val out = mutableListOf<Int>()
        var at = from
        while (out.size < 3 && at >= 2 && line[at - 1] == ' ' && legal(line[at - 2])) {
            var s = at - 1
            while (s > 0 && legal(line[s - 1])) s--
            val word = line.substring(s, at - 1)
            if (word.none { it.isLetterOrDigit() } || finished(word) || word.last() in ",;.!") break
            out += s
            at = s
        }
        return out
    }

    /** The absolute path that starts at [start], its own characters from [body]; null when it is not one. */
    private fun absolute(line: String, start: Int, body: Int): Link? {
        if (line.startsWith("file:", start)) return fileUrl(line, start, body)
        val e = tokenEnd(line, body)
        if (e == body) return null
        val plain = unquoted(line, start, e)
        val link = quoted(line, start, body, plain) ?: plain
        if (link.url.contains("...") && DOTS.containsMatchIn(link.url)) return null
        // A shell prompt (`C:\work>`, `PS C:\work>`): a tap there is for typing.
        val mark = line.indexOf('>', body)
        if (mark > body && line[mark - 1] !in " -=" && !finished(link.url) && (body until mark).all { line[it] == ' ' || legal(line[it]) } &&
            line.substring(0, start).trim().let { it.isEmpty() || it == "PS" }) return null
        if (line[start] == '/') { // `/c/a/b`; `/d/x` alone is as likely a web route
            val ok = finished(link.url) || line[start + 1] in "cC" || (line[start + 1].lowercaseChar() in 'd'..'h' && link.url.substring(3).any(::isSep))
            if (!ok) return null
        }
        return link
    }

    private fun fileUrl(line: String, start: Int, body: Int): Link? {
        val e = tokenEnd(line, if (line.getOrNull(body + 1) == ':') body + 2 else body)
        val end = tidy(line, body, e).end
        val raw = line.substring(body, end)
        val path = decode(raw.substringBefore('#').substringBefore('?'))
        if (path.length < 4) return null
        val lineNo = LINE.matchAt(line, end)?.value.orEmpty()
        return Link(start, end + lineNo.length, (if (path[1] == ':') path else "\\\\" + path.replace('/', '\\')) + lineNo)
    }

    /** `"C:\My Files\a b.txt"`: all of it, unless it reads as a command line or a sentence. */
    private fun quoted(line: String, start: Int, body: Int, plain: Link): Link? {
        val close = closer(line, start) ?: return null
        val end = line.indexOf(close, body)
        if (end < 0) return null
        val text = line.substring(start, end)
        val lineNo = LINE.find(text, body - start)?.takeIf { it.range.last == text.length - 1 }?.value.orEmpty()
        val path = text.dropLast(lineNo.length)
        if (path.length <= body - start || path.last() == ' ' || path.drop(body - start).any { it != ' ' && !legal(it) }) return null
        if (' ' in path) {
            val words = path.substring(path.indexOfLast(::isSep) + 1).count { it == ' ' }
            if (SWITCH.containsMatchIn(path) || finished(path.substringBefore(' ')) || (words > 3 && !finished(path))) {
                return plain.copy(others = (plain.others + text).distinct().filter { it != plain.url })
            }
        }
        return Link(start, end, text, listOf(plain.url).filter { it != text })
    }

    private fun unquoted(line: String, start: Int, e: Int): Link {
        val others = LinkedHashSet<String>()
        val first = tidy(line, start, e)
        var end = first.end
        if (first.trimmed && line.substring(end, e).any { it.isLetterOrDigit() }) others += line.substring(start, e)
        if (!first.trimmed && !first.known) {
            val sep = if ('\\' in line.substring(start, e)) '\\' else '/'
            var guessing = true
            var open = 0 // words since the last one that surely belongs to the path
            var at = e
            var words = 0
            while (at < line.length && line[at] == ' ' && words++ < MAX_WORDS) {
                val we = tokenEnd(line, at + 1)
                val w = line.substring(at + 1, we)
                if (w.none { it.isLetterOrDigit() } || NEW_START.containsMatchIn(w)) break
                val t = tidy(line, start, we)
                others += line.substring(start, at)
                others += line.substring(start, t.end)
                if (guessing) when {
                    w.indexOf(sep) > 0 -> { end = t.end; open = 0; guessing = !t.known && !t.trimmed }
                    t.known -> { end = t.end; guessing = false }
                    t.trimmed || STOP_WORD.matches(w) || ++open > 3 -> guessing = false
                }
                if (t.known || t.trimmed) break
                at = we
            }
        }
        val url = line.substring(start, end)
        HANGUL_END.find(url)?.let { others += url.substring(0, it.range.first) }
        val lineNo = LINE.matchAt(line, end)?.value.orEmpty()
        others -= url
        return Link(start, end + lineNo.length, url + lineNo, others.take(MAX_OTHERS))
    }

    /** Where a path that may go on in the next line starts in [text]: it runs to the end of the text. -1: none does. */
    fun openAt(text: String): Int {
        if (text.none(::isSep)) return -1
        var last: IntArray? = null
        var next = nextStart(text, 0)
        while (next != null) { last = next; next = nextStart(text, next[1]) }
        val (start, body) = last ?: return -1
        var words = 0
        for (i in body until text.length) {
            if (text[i] == ' ') { if (++words > MAX_WORDS) return -1 } else if (!legal(text[i])) return -1
        }
        return start
    }

    /** [path] with the word [next] of the following line, as one name and as two. */
    fun goneOn(path: String, next: String): List<String> = listOf(path + next, "$path $next").map { it.substring(0, tidy(it, 0, it.length).end) }.filter { it.length > path.length }

    private fun decode(s: String): String = runCatching { java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)

    /** The PC file a markdown link points at (`[a](docs/a%20b.md#L10)`), or null for anything else. */
    fun href(target: String): Link? {
        val hash = target.substringAfter('#', "")
        val path = decode(target.substringBefore('#'))
        if (path.isBlank() || path.startsWith("//") || Regex("""^(?!file:)[A-Za-z][A-Za-z0-9+.\-]+:""").containsMatchIn(path)) return null
        val abs = nextStart(path, 0)?.get(0) == 0
        if (!abs && (isSep(path[0]) || !finished(path))) return null
        val url = if (path.startsWith("file:")) find(path, emptyList()).singleOrNull()?.url ?: return null else path
        val lineNo = Regex("""^L(\d+)""").find(hash)?.groupValues?.get(1)
        return Link(0, 0, if (lineNo != null) "$url:$lineNo" else url)
    }

    private val MD_PATH = Regex("""(?<![A-Za-z0-9_\\/])(?:[A-Za-z]:\\(?!\\)|\\\\(?=[A-Za-z0-9_][A-Za-z0-9_.$\-]*\\[^\\]))[^\s`<>|]*""")

    /**
     * Markdown reads `\.` and `_x_` as marks, so `C:\a\.omc\__init__.py` would lose characters: escapes them in the
     * absolute paths of [md] outside code.
     */
    fun protectMarkdown(md: String): String {
        if (!md.contains(":\\") && !md.contains("\\\\")) return md
        var fence = false
        return md.split('\n').joinToString("\n") { line ->
            val t = line.trimStart()
            if (t.startsWith("```") || t.startsWith("~~~")) { fence = !fence; return@joinToString line }
            if (fence) return@joinToString line
            MD_PATH.replace(line) { m ->
                if (line.substring(0, m.range.first).count { it == '`' } % 2 == 1) m.value
                else m.value.replace("\\", "\\\\").replace("_", "\\_").replace("*", "\\*").replace("~", "\\~")
            }
        }
    }
}
