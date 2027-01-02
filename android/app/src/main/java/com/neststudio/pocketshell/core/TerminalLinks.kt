package com.neststudio.pocketshell.core

/**
 * Links in text: `https://…`, bare dev-server addresses such as `localhost:5173`, `127.0.0.1:8000/docs` or
 * `0.0.0.0:3000` (opened as http, 0.0.0.0 as localhost), and PC file paths ([PathLinks]; kept as written, see
 * [LinkTargets]).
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
    internal val PARTICLES = Regex(
        """(?<=[!-~])(?:에서는|에서도|에서|에게|에는|에도|에|으로|로|을|를|은|는|이나|이|가|의|와|과|도|만|까지|부터|처럼|보다|나|라고|이라고|""" +
            """입니다|이에요|예요|이다|이고|이며|인데|인)$""",
    )

    /** True when [link] (from [all]) is a web address rather than a PC file path. */
    fun isWeb(link: String): Boolean = link.startsWith("http://", true) || link.startsWith("https://", true)

    /**
     * [others]: what else the text may mean, when it does not say where a file path ends ([PathLinks]). [apart]: for a
     * tap on a later line of a path read over several lines, the same lines read as paths of their own. [near]: the
     * file paths named above the one tapped, nearest first: a bare name is often in a folder written there.
     */
    data class Link(val start: Int, val end: Int, val url: String, val others: List<String> = emptyList(), val near: List<String> = emptyList(), val apart: () -> List<Apart> = NONE)

    /** The lines are two paths when the one that ends before the tapped line ([before]) exists: [link] is the other. */
    class Apart(val before: Link, val link: Link)

    private val NONE: () -> List<Apart> = { emptyList() }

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

    /** The PC file a markdown link points at, or null for anything else. */
    fun href(target: String): Link? = PathLinks.href(target)

    /** [md] with the marks inside its Windows paths escaped, so rendering does not eat them. */
    fun protectMarkdown(md: String): String = PathLinks.protectMarkdown(md)

    /** Every web address and PC file path in [text], in order. Line by line, like [web]. */
    fun all(text: String): List<Link> {
        val web = web(text)
        val out = ArrayList<Link>(web.size)
        var w = 0
        var from = 0
        while (from <= text.length) {
            val to = text.indexOf('\n', from).let { if (it < 0) text.length else it }
            val first = w
            while (w < web.size && web[w].start < to) w++
            val line = text.substring(from, to)
            val here = web.subList(first, w)
            val files = PathLinks.find(line, if (from == 0) here else here.map { it.copy(start = it.start - from, end = it.end - from) })
            if (files.isEmpty()) out += here
            else out += (here + files.map { if (from == 0) it else it.copy(start = it.start + from, end = it.end + from) }).sortedBy { it.start }
            from = to + 1
        }
        return out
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

    private fun trimmed(start: Int, raw: String): Link {
        val s = trimEnd(raw)
        return Link(start, start + s.length, s)
    }

    /** [raw] without the brackets and punctuation that belong to the text around it. */
    internal fun trimEnd(raw: String): String {
        var s = cutAtUnbalancedClose(raw)
        // Brackets left after the cut are balanced (wiki-style URLs) and stay; only punctuation goes.
        while (s.isNotEmpty() && s.last() in TRAILING) s = s.dropLast(1)
        return s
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
    private val UNC = Regex("""^\\\\[^\\?.][^\\]*\\[^\\]+""")

    /** [path] with backslashes; Git Bash's `/c/x` as `c:\x`. */
    private fun windows(path: String): String {
        val p = path.replace('/', '\\')
        return if (p.length > 3 && p[0] == '\\' && p[1].isLetter() && p[2] == '\\') "${p[1].uppercaseChar()}:" + p.substring(2) else p
    }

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

    /** The PC files [link] may mean, the longest path first: the one to open is the first that exists. */
    fun readings(link: TerminalLinks.Link, cwd: String?): List<LinkTarget.PcFile> =
        (listOf(link.url) + link.others).mapNotNull { classify(it, cwd) as? LinkTarget.PcFile }
            .distinctBy { it.path.lowercase() }.sortedByDescending { it.path.length }

    /** Is [path] (from [classify]) a drive or a network share itself? */
    fun isRoot(path: String): Boolean = path.length <= 3 || UNC.find(path)?.value?.length == path.trimEnd('\\').length

    /** Are [a] and [b] on the same network share? */
    fun sameShare(a: String, b: String): Boolean = UNC.find(windows(a))?.value?.let { it.equals(UNC.find(windows(b))?.value, ignoreCase = true) } == true

    /** True when [link] needs the session's folder to [classify] (a relative file path). */
    fun needsFolder(link: String): Boolean =
        !TerminalLinks.isWeb(link) && windows(link).let { !DRIVE.containsMatchIn(it) && !UNC.containsMatchIn(it) }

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
        val p = windows(path)
        val base = cwd?.let(::windows).orEmpty().trimEnd('\\')
        val full = when {
            DRIVE.containsMatchIn(p) || UNC.containsMatchIn(p) -> p
            DRIVE.containsMatchIn("$base\\") || UNC.containsMatchIn(base) -> "$base\\$p"
            else -> return null
        }
        // `..` stops at the drive or the network share.
        val root = UNC.find(full)?.value ?: full.substring(0, 2)
        val parts = ArrayDeque<String>()
        for (seg in full.substring(root.length).split('\\')) {
            when (seg) {
                "", "." -> {}
                ".." -> parts.removeLastOrNull()
                // Windows opens no name that ends in a space, yet lists the folder `a ` as `a`: one comes from a line break.
                else -> seg.trimEnd(' ').let { if (it.isNotEmpty()) parts.addLast(it) }
            }
        }
        return if (parts.isEmpty() && root.length > 2) root else "$root\\" + parts.joinToString("\\")
    }
}
