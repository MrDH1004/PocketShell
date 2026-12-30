package com.neststudio.pocketshell.core

/**
 * Links in terminal text, for long-press: `https://…`, bare dev-server addresses such as `localhost:5173`,
 * `127.0.0.1:8000/docs` or `0.0.0.0:3000` (opened as http, 0.0.0.0 as localhost), and PC file paths (kept as written,
 * see [LinkTargets]): Windows absolute paths (`C:\a\b.md`, `D:/x.png:12`), and relative ones with a known file type
 * (`src/app.kt:40`, `.\docs\a.md`, or a bare `README.md` / `shot.png` for documents and images).
 */
object TerminalLinks {
    /** Ends an address: quotes, code marks, `|`, `\`, and CJK / typographic punctuation and brackets. */
    private const val STOP = """\s'"<>`|\\\u2018-\u201F\u3000-\u3002\u3008-\u3011\u3014-\u301F\uFF01\uFF08\uFF09\uFF0C\uFF1A\uFF1B\uFF1F"""
    private val URL = Regex("""https?://[^$STOP]+""", RegexOption.IGNORE_CASE)
    private val BARE = Regex(
        """(?<![\w./:-])(localhost|127\.0\.0\.1|0\.0\.0\.0|\[::1]|\d{1,3}(?:\.\d{1,3}){3}):\d{2,5}(?:/[^$STOP]*)?""",
        RegexOption.IGNORE_CASE,
    )
    private const val TRAILING = ".,;:!?'\"…>*"

    /** Korean particles and endings written right after an address (`https://a.com/x에서`). */
    private val PARTICLES = Regex(
        """(?<=[!-~])(?:에서는|에서도|에서|에게|에는|에도|에|으로|로|을|를|은|는|이나|이|가|의|와|과|도|만|까지|부터|처럼|보다|나|라고|이라고|""" +
            """입니다|이에요|예요|이다|이고|이며|인데|인)$""",
    )

    private val WIN_PATH = Regex("""(?<![\w\\/])[A-Za-z]:[\\/][^\s'"<>`|*?:]+(?::\d+(?::\d+)?)?""")

    /** File types a bare name (no folder) is a link for: documents, images, videos, music. */
    private val NAME_TYPES = setOf(
        "md", "markdown", "txt", "log", "csv", "pdf", "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif",
        "mp4", "mov", "mkv", "webm", "mp3", "m4a", "m4b", "aac", "wav", "flac", "ogg", "oga", "opus", "amr", "mka", "weba", "wma",
        "doc", "docx", "xls", "xlsx", "xlsm", "ppt", "pptx", "hwp", "hwpx", "odt", "ods", "odp", "rtf",
    )

    /** More types a relative path with a folder (`src/app.kt`) is a link for. */
    private val PATH_TYPES = NAME_TYPES + setOf(
        "kt", "kts", "java", "cs", "py", "js", "mjs", "ts", "tsx", "jsx", "json", "yaml", "yml", "toml", "xml", "html",
        "css", "c", "h", "cpp", "hpp", "go", "rs", "rb", "php", "sh", "ps1", "bat", "cmd", "sql", "gradle", "ini", "cfg",
        "conf", "svg",
    )
    private const val NAME_CHARS = """\w\-가-힣"""
    private val REL_PATH = Regex(
        """(?<![\w./\\:@가-힣-])(?:\.{1,2}[\\/])?(?:[$NAME_CHARS.]+[\\/])*[$NAME_CHARS][$NAME_CHARS.]*\.([A-Za-z0-9]{1,8})(?::\d+(?::\d+)?)?(?![\w\\/가-힣-]|\.\w)""",
    )

    /** True when [link] (from [all]) is a web address rather than a PC file path. */
    fun isWeb(link: String): Boolean = link.startsWith("http://", true) || link.startsWith("https://", true)

    data class Link(val start: Int, val end: Int, val url: String)

    /** The web addresses in [text] (`https://…`, `localhost:5173`…), in order. Line by line, so long texts stay cheap. */
    fun web(text: String): List<Link> {
        val out = mutableListOf<Link>()
        var from = 0
        while (from <= text.length) {
            var to = from
            var scheme = false
            var port = false
            while (to < text.length && text[to] != '\n') {
                if (text[to] == ':' && to + 1 < text.length) {
                    val next = text[to + 1]
                    if (next == '/') scheme = true else if (next in '0'..'9') port = true
                }
                to++
            }
            if (scheme || port) {
                val line = text.substring(from, to)
                val found = mutableListOf<Link>()
                if (scheme) for (m in URL.findAll(line)) trimmedWeb(m.range.first, m.value)?.let { found += it }
                if (port) for (m in BARE.findAll(line)) {
                    if (found.any { m.range.first in it.start until it.end }) continue
                    trimmedWeb(m.range.first, m.value)?.let { found += it }
                }
                found.sortBy { it.start }
                for (l in found) out += Link(from + l.start, from + l.end, normalize(l.url))
            }
            from = to + 1
        }
        return out
    }

    /** Every address in [text] with its character range (end exclusive). */
    fun all(text: String): List<Link> {
        val web = web(text)
        val files = mutableListOf<Link>()
        fun overlaps(r: IntRange) = (web + files).any { r.first < it.end && it.start <= r.last }
        for (m in WIN_PATH.findAll(text)) if (!overlaps(m.range)) files += trimmed(m.range.first, m.value)
        for (m in REL_PATH.findAll(text)) {
            if (overlaps(m.range)) continue
            val ext = m.groupValues[1].lowercase()
            val hasFolder = m.value.contains('/') || m.value.contains('\\')
            if (ext in (if (hasFolder) PATH_TYPES else NAME_TYPES)) files += trimmed(m.range.first, m.value)
        }
        return (web + files).sortedBy { it.start }
    }

    /**
     * The address under display column [column] of [text] (wide characters take [width] columns), or (unless [exact],
     * as for a tap) the only one on the line when the touch is beside it; null if there is none.
     */
    fun at(text: String, column: Int, width: (Int) -> Int = { 1 }, exact: Boolean = false): String? {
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
        return if (exact) null else links.singleOrNull()?.url
    }

    /**
     * The address under [column] of `rows[row]` when that spot is inside a box-drawn table cell (`│ … │`): the cell's
     * lines above and below (up to the row's ├/└ border) are joined first, so an address the table wrapped inside its
     * cell opens whole. A line that fills the cell was cut mid-word and joins the next one without a space. Null when
     * the spot is not in a table cell or the cell holds no address ([exact]: or the spot is beside the address).
     */
    fun inTableCell(rows: List<String>, row: Int, column: Int, width: (Int) -> Int = { 1 }, exact: Boolean = false): String? {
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
        return (links.firstOrNull { tapped in it.start until it.end } ?: if (exact) null else links.singleOrNull())?.url
    }

    internal data class Bar(val index: Int, val col: Int)

    /** Positions of the `│` cell borders of a table row (empty for any other line). */
    internal fun cellsOf(line: String, width: (Int) -> Int): List<Bar> {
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
        var s = cutAtUnbalancedClose(raw)
        // Brackets left after the cut are balanced (wiki-style URLs) and stay; only punctuation goes.
        while (s.isNotEmpty() && s.last() in TRAILING) s = s.dropLast(1)
        return Link(start, start + s.length, s)
    }

    /** [trimmed], also without a Korean particle right after the address; null when nothing follows the scheme. */
    private fun trimmedWeb(start: Int, raw: String): Link? {
        var s = trimmed(start, raw).url
        val host = s.indexOf("://").let { if (it < 0) 0 else it + 3 }
        val slash = s.indexOf('/', host).let { if (it < 0) s.length else it }
        // No bracket belongs in a host name (`https://a.com(예시)`); `[::1]` starts with one.
        s.indexOfAny(charArrayOf('(', '{', '['), host + 1).let { if (it in 0 until slash) s = s.substring(0, it) }
        while (true) {
            val m = PARTICLES.find(s) ?: break
            // A Korean name (`/사이트로`, `/제목-가`) keeps its ending: only a segment without other Korean loses it.
            if (m.range.first <= host || s.substring(s.lastIndexOf('/') + 1, m.range.first).any { it in '가'..'힣' }) break
            s = trimmed(start, s.substring(0, m.range.first)).url
        }
        return if (s.length > host) Link(start, start + s.length, s) else null
    }

    /**
     * Cuts at the first `)`, `]` or `}` that closes nothing opened inside the address: it belongs to the text around
     * it, and so does whatever follows it (`(http://host:8767/)에` → `http://host:8767/`). Balanced ones stay
     * (`…/wiki/Foo_(bar)`), and so does a Korean path (`/사이트`).
     */
    internal fun cutAtUnbalancedClose(raw: String): String {
        val depth = IntArray(3)
        for ((i, c) in raw.withIndex()) {
            val k = "([{".indexOf(c)
            if (k >= 0) { depth[k]++; continue }
            val j = ")]}".indexOf(c)
            if (j < 0) continue
            if (depth[j] == 0) return raw.substring(0, i)
            depth[j]--
        }
        return raw
    }

    private fun normalize(url: String): String {
        val withScheme = if (url.startsWith("http://", true) || url.startsWith("https://", true)) url else "http://$url"
        return withScheme.replaceFirst(Regex("""^(https?://)0\.0\.0\.0(?=[:/]|$)""", RegexOption.IGNORE_CASE), "$1localhost")
    }
}

/** What opening a terminal link does. */
sealed interface LinkTarget {
    /** A PC file or folder (absolute Windows path), with the `:line` the link carried. */
    data class PcFile(val path: String, val line: Int?) : LinkTarget

    /** A web address of an image or document: shown in the app's viewer, fetched through the PC. */
    data class WebFile(val url: String, val name: String) : LinkTarget

    /** Any other web address: the 로컬창. */
    data class Web(val url: String) : LinkTarget
}

object LinkTargets {
    /** Web files the viewer shows (images, PDF, text documents); a page (`.html`, no extension) stays in the 로컬창. */
    private val WEB_FILES = setOf(
        "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "pdf", "md", "markdown", "txt", "log", "csv",
    )
    private val LINE = Regex(""":(\d+)(?::\d+)?$""")
    private val DRIVE = Regex("""^[A-Za-z]:\\""")

    /**
     * [link] from [TerminalLinks.all]; a relative file path is resolved against [cwd] (the session's folder). Null
     * for a relative path without [cwd].
     */
    fun classify(link: String, cwd: String?): LinkTarget? {
        if (TerminalLinks.isWeb(link)) return webFileName(link)?.let { LinkTarget.WebFile(link, it) } ?: LinkTarget.Web(link)
        val m = LINE.find(link)
        val bare = if (m != null) link.substring(0, m.range.first) else link
        val path = resolve(bare, cwd) ?: return null
        return LinkTarget.PcFile(path, m?.groupValues?.get(1)?.toIntOrNull())
    }

    /** True when [link] needs the session's folder to [classify] (a relative file path). */
    fun needsFolder(link: String): Boolean =
        !TerminalLinks.isWeb(link) && !DRIVE.containsMatchIn(link.replace('/', '\\'))

    /** The file name of a web address that points at an image or document, else null. */
    internal fun webFileName(url: String): String? {
        val path = url.substringAfter("://").substringBefore('#').substringBefore('?')
        if (!path.contains('/')) return null
        val name = runCatching { java.net.URLDecoder.decode(path.substringAfterLast('/').replace("+", "%2B"), "UTF-8") }
            .getOrNull() ?: return null
        return name.takeIf { FilePreview.extension(it) in WEB_FILES }
    }

    /** [path] as an absolute Windows path (`.` and `..` folded), relative ones under [cwd]. */
    internal fun resolve(path: String, cwd: String?): String? {
        val p = path.replace('/', '\\')
        val full = when {
            DRIVE.containsMatchIn(p) -> p
            cwd.isNullOrBlank() || !DRIVE.containsMatchIn(cwd.replace('/', '\\') + "\\") -> return null
            else -> cwd.replace('/', '\\').trimEnd('\\') + "\\" + p
        }
        val drive = full.substring(0, 2)
        val parts = ArrayDeque<String>()
        for (seg in full.substring(3).split('\\')) {
            when (seg) {
                "", "." -> {}
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(seg)
            }
        }
        return "$drive\\" + parts.joinToString("\\")
    }
}
