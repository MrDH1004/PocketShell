package com.neststudio.pocketshell.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** What a link in a shown page does. */
sealed interface PageLink {
    /** Another page of the same site folder: shown in the same view. */
    data class Page(val path: String) : PageLink

    /** Any other PC file: the app's viewer for its type. */
    data class PcFile(val path: String) : PageLink

    /** A web address: the 로컬창 (or the image / document viewer). */
    data class Web(val url: String) : PageLink

    /** Nothing this screen opens (`file:`, `intent:`, a folder, a path that is not one). */
    data object None : PageLink
}

/**
 * Rules of the HTML viewer (HtmlViewerActivity). A PC page is shown on a made-up origin whose "/" is [root]; only these
 * functions turn an address of that origin into a PC path. The pages are untrusted: they get an opaque origin ([CSP]
 * `sandbox` without `allow-same-origin`), so scripts can show files of the folder but not read their bytes. The one
 * exception is data files next to the opened page ([mayRead], 0.2.215+).
 */
object HtmlPage {
    /** `.invalid` never resolves (RFC 2606): a request that slipped past the viewer would go nowhere. */
    const val ORIGIN = "https://pocketshell-page.invalid/"

    /** One page or one resource of a page. */
    const val MAX_BYTES = 50L * 1024 * 1024

    /** How many folders above the page `../` reaches. */
    private const val MAX_UP = 2

    /**
     * No `allow-same-origin`: fetch / XHR, canvas, style sheets and frames of the PC's files are cross-origin to the page,
     * so the browser refuses to hand their content to a script. Forms fire their events but never submit.
     */
    const val CSP = "sandbox allow-scripts allow-forms allow-modals allow-popups allow-downloads; " +
        "form-action 'none'; object-src 'none'; connect-src https: data: blob:"

    /** Only what a page shows or runs; everything else (.json, .env, .txt, no extension …) is never asked of the PC. */
    private val MIME = mapOf(
        "html" to "text/html", "htm" to "text/html", "css" to "text/css", "js" to "text/javascript", "mjs" to "text/javascript",
        "png" to "image/png", "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp",
        "bmp" to "image/bmp", "ico" to "image/x-icon", "avif" to "image/avif", "svg" to "image/svg+xml",
        "woff" to "font/woff", "woff2" to "font/woff2", "ttf" to "font/ttf", "otf" to "font/otf",
        "mp4" to "video/mp4", "m4v" to "video/mp4", "webm" to "video/webm", "mp3" to "audio/mpeg", "m4a" to "audio/mp4",
        "wav" to "audio/wav", "ogg" to "audio/ogg",
    )

    /** Files a script may read (fetch / XHR) where [mayRead] allows it. */
    private val DATA = mapOf(
        "json" to "application/json", "geojson" to "application/geo+json", "jsonl" to "application/x-ndjson",
        "ndjson" to "application/x-ndjson", "csv" to "text/csv", "tsv" to "text/tab-separated-values",
    )

    /** Folders where unrelated things pile up: a page there reads data files beside it, not in subfolders. */
    private val PILES = setOf(
        "desktop", "documents", "my documents", "downloads", "pictures", "music", "videos", "appdata", "temp", "tmp",
        "바탕 화면", "문서", "내 문서", "다운로드", "사진", "음악", "동영상",
    )

    /** Harmless words around "key" and "auth", taken out before [SECRET] looks. */
    private val HARMLESS = Regex("keyword|keyboard|keyframe|keynote|monkey|turkey|hockey|author(?!i)")
    private val SECRET = Regex(
        "credential|secret|token|auth|pass[^a-z0-9]*(w|phrase|code)|pwd|key|jwt|cookie|service[^a-z0-9]*account|비밀|암호|토큰|인증|" +
            // Settings files that usually hold keys or connection strings.
            "^config\\.json$|appsettings|launchsettings|local[^a-z0-9]*settings|settings[^a-z0-9]*local|google[^a-z0-9]*services|" +
            "firebase|adminsdk|tfvars|mcp|claude_desktop_config",
    )
    private val SHORT_NAME = Regex("~\\d")

    /** Hosts that only hand out public files: still reachable once a page has read PC data ([isStaticCdn]). */
    private val CDN = setOf(
        "cdn.jsdelivr.net", "fastly.jsdelivr.net", "unpkg.com", "cdnjs.cloudflare.com", "ajax.googleapis.com",
        "fonts.googleapis.com", "fonts.gstatic.com", "www.gstatic.com", "code.jquery.com", "ajax.aspnetcdn.com",
        "maxcdn.bootstrapcdn.com", "stackpath.bootstrapcdn.com", "netdna.bootstrapcdn.com", "use.fontawesome.com",
        "cdn.tailwindcss.com", "cdn.plot.ly", "d3js.org", "cdn.datatables.net", "code.highcharts.com", "cdn.amcharts.com",
        "tile.openstreetmap.org", "a.tile.openstreetmap.org", "b.tile.openstreetmap.org", "c.tile.openstreetmap.org",
    )

    /** Names of the Korean Windows encoding that browsers do not know themselves. */
    private val CP949 = setOf("cp949", "ms949", "uhc", "x-windows-949", "euckr", "euc_kr")
    private val META_CHARSET = Regex("""<meta[^>]*?charset\s*=\s*["']?\s*([A-Za-z0-9_\-]+)""", RegexOption.IGNORE_CASE)
    private val CSS_CHARSET = Regex("""^@charset\s+"([A-Za-z0-9_\-]+)"""")

    fun isPage(name: String): Boolean = mime(name) == "text/html"

    fun mime(name: String): String? = MIME[FilePreview.extension(name)]

    fun dataMime(name: String): String? = DATA[FilePreview.extension(name)]

    /**
     * May scripts read the PC file [path]? Only data files in the folder of [opened] (the file the user tapped, not a page
     * reached by a link) or below it; only beside it in a broad folder. Hidden files, `node_modules` and names that
     * suggest secrets are refused, and so are 8.3 short names (`CREDEN~1`), which would hide such a name.
     */
    fun mayRead(path: String, opened: String): Boolean {
        val folder = PcPath.parentOrTop(opened)
        if (dataMime(path) == null || folder.isEmpty() || !PcPath.inside(path, folder)) return false
        val parts = PcPath.relative(path, folder).split('\\')
        if (parts.any { !plainName(it) || SHORT_NAME.containsMatchIn(it) || suggestsSecret(it) }) return false
        if ((folder.split('\\') + parts).any { it.startsWith('.') || it.equals("node_modules", ignoreCase = true) }) return false
        return parts.size == 1 || !(isBroad(folder) || isPile(PcPath.name(folder)))
    }

    private fun isPile(name: String) = name.lowercase(Locale.ROOT).let { it in PILES || it.startsWith("onedrive") }

    private fun suggestsSecret(name: String): Boolean {
        val plain = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        return SECRET.containsMatchIn(plain.replace(HARMLESS, " "))
    }

    fun isStaticCdn(host: String?): Boolean = host?.lowercase(Locale.ROOT) in CDN

    fun isFont(mime: String): Boolean = mime.startsWith("font/")

    /** Kinds whose bytes need a charset with them. */
    fun isText(mime: String): Boolean = mime.startsWith("text/")

    /**
     * The folder a page may load from: its own, or up to [MAX_UP] above it so `../css/a.css` works. It never widens to a
     * drive or share root, `C:\Users` or a user's folder: a page in Downloads stays in Downloads.
     */
    fun root(pagePath: String): String {
        var root = PcPath.parentOrTop(pagePath)
        repeat(MAX_UP) {
            val up = PcPath.parentOrTop(root)
            if (isBroad(up)) return root
            root = up
        }
        return root
    }

    private fun isBroad(dir: String): Boolean {
        val parts = dir.split('\\').filter { it.isNotEmpty() }
        if (dir.startsWith("\\\\")) return parts.size < 3 // \\server\share
        return parts.size < 2 || (parts[1].equals("Users", ignoreCase = true) && parts.size < 4)
    }

    /** The address of the PC file [path] under [root]. */
    fun url(path: String, root: String): String = ORIGIN + PcPath.relative(path, root).split('\\')
        .joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    /**
     * The PC path an address of [ORIGIN] stands for, or null. The browser has already folded plain and encoded `..`;
     * anything that could still leave [root] or name something else on Windows (`%5C`, `%2F`, `..`, `:`, a trailing dot
     * or space) is refused, not repaired.
     */
    fun resolve(url: String, root: String): String? {
        if (!url.startsWith(ORIGIN)) return null
        val segments = url.substring(ORIGIN.length).substringBefore('#').substringBefore('?').split('/').map { decode(it) ?: return null }
        if (segments.any { !plainName(it) }) return null
        return segments.fold(root) { dir, name -> PcPath.child(dir, name) }
    }

    private fun plainName(s: String) = s.isNotEmpty() && !s.endsWith('.') && !s.endsWith(' ') &&
        s.none { it < ' ' || it in "\\/:*?\"<>|" }

    /** Percent-decoding of one path segment as strict UTF-8 (`+` stays `+`). */
    private fun decode(s: String): String? {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            if (s[i] == '%') {
                val hex = s.substring(i + 1, minOf(i + 3, s.length))
                if (hex.length != 2 || hex.any { Character.digit(it, 16) < 0 }) return null
                out.write(hex.toInt(16))
                i += 3
            } else {
                val n = Character.charCount(s.codePointAt(i))
                out.write(s.substring(i, i + n).toByteArray(Charsets.UTF_8))
                i += n
            }
        }
        val bytes = out.toByteArray()
        return if (isUtf8(bytes)) String(bytes, Charsets.UTF_8) else null
    }

    fun classify(url: String, root: String): PageLink {
        if (TerminalLinks.isWeb(url) && !url.startsWith(ORIGIN, ignoreCase = true)) return PageLink.Web(url)
        val path = resolve(url, root) ?: return PageLink.None
        return if (isPage(path)) PageLink.Page(path) else PageLink.PcFile(path)
    }

    /**
     * Charset to send with a page, style sheet or script: byte order mark, then what the file declares, then UTF-8 when
     * the bytes are valid UTF-8, else EUC-KR (= CP949 to a browser).
     */
    fun charset(bytes: ByteArray, mime: String): String {
        fun at(i: Int) = bytes.getOrNull(i)?.toInt()?.and(0xFF)
        if (at(0) == 0xEF && at(1) == 0xBB && at(2) == 0xBF) return "utf-8"
        if (at(0) == 0xFF && at(1) == 0xFE) return "utf-16le"
        if (at(0) == 0xFE && at(1) == 0xFF) return "utf-16be"
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        val declared = when (mime) {
            "text/html" -> META_CHARSET.find(head)
            "text/css" -> CSS_CHARSET.find(head)
            else -> null
        }?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        return when {
            declared == null -> if (isUtf8(bytes)) "utf-8" else "euc-kr"
            declared in CP949 -> "euc-kr"
            declared.startsWith("utf-16") -> "utf-8" // readable as ASCII, so it is not (the HTML standard says the same)
            else -> declared
        }
    }

    /** Checked in pieces, so a large page is not decoded into memory. */
    private fun isUtf8(bytes: ByteArray): Boolean {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        val input = ByteBuffer.wrap(bytes)
        val piece = CharBuffer.allocate(8192)
        while (true) {
            val r = decoder.decode(input, piece, true)
            if (r.isError) return false
            if (r.isUnderflow) return true
            piece.clear()
        }
    }
}
