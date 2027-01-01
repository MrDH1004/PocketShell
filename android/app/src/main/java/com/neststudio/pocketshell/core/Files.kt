package com.neststudio.pocketshell.core

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** One entry of `GET /api/files`. */
data class FileEntry(val name: String, val dir: Boolean, val size: Long, val modified: String)

/** `GET /api/files` → `{path, entries:[{name, dir, size, modified}]}`. */
data class FileListing(val path: String, val entries: List<FileEntry>) {
    companion object {
        fun parse(text: String): FileListing {
            val o = JSONObject(text)
            val arr = o.optJSONArray("entries")
            val entries = if (arr == null) emptyList() else (0 until arr.length()).map {
                val e = arr.getJSONObject(it)
                FileEntry(e.getString("name"), e.optBoolean("dir"), e.optLong("size"), e.optString("modified"))
            }
            return FileListing(o.optString("path"), entries)
        }
    }
}

/**
 * `GET /api/files/search` (host ≥ 0.2.202) → `{path, hits:[{name, folder, size, modified}], more, timedOut}`. Each hit
 * becomes a [FileEntry] named by its path relative to the searched folder (`docs\img\shot.png`), so
 * `PcPath.child(folder, entry.name)` is the file's full path.
 */
data class FileSearchResult(val hits: List<FileEntry>, val more: Boolean, val timedOut: Boolean) {
    companion object {
        fun parse(text: String): FileSearchResult {
            val o = JSONObject(text)
            val arr = o.optJSONArray("hits")
            val hits = if (arr == null) emptyList() else (0 until arr.length()).map {
                val h = arr.getJSONObject(it)
                val folder = h.optString("folder").trim('\\')
                val name = h.getString("name")
                FileEntry(if (folder.isEmpty()) name else "$folder\\$name", false, h.optLong("size"), h.optString("modified"))
            }
            return FileSearchResult(hits, o.optBoolean("more"), o.optBoolean("timedOut"))
        }

        /** The folder part of a hit's relative name ("" when it is in the searched folder itself). */
        fun folderOf(name: String): String = name.substringBeforeLast('\\', "")
    }
}

/** One entry of `GET /api/drives` (host ≥ 0.2.73): a well-known folder or a drive the PC browser starts from. */
data class PcPlace(val name: String, val path: String, val drive: Boolean) {
    companion object {
        /** `{places:[{name, path, kind}]}`; entries without a path are skipped. */
        fun parseList(text: String): List<PcPlace> {
            val arr = JSONObject(text).optJSONArray("places") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val path = o.optString("path")
                if (path.isBlank()) null else PcPlace(o.optString("name").ifBlank { path }, path, o.optString("kind") == "drive")
            }
        }
    }
}

/** `POST /api/files/op` (host ≥ 0.2.76) → `{done, paths, errors}`. */
data class FileOpResult(val done: Int, val paths: List<String>, val errors: List<String>) {
    companion object {
        fun parse(text: String): FileOpResult {
            val o = JSONObject(text)
            fun strings(key: String): List<String> {
                val a = o.optJSONArray(key) ?: return emptyList()
                return (0 until a.length()).map { a.optString(it) }
            }
            return FileOpResult(o.optInt("done"), strings("paths"), strings("errors"))
        }
    }
}

/**
 * The file browser's copy / cut clipboard (app-wide, so it survives going to another folder or PC browser screen).
 * [pcId] keeps a paste on the PC the items came from.
 */
object FileClipboard {
    var pcId: String = ""
        private set
    var paths: List<String> = emptyList()
        private set
    var cut: Boolean = false
        private set

    val isEmpty get() = paths.isEmpty()

    fun put(pcId: String, paths: List<String>, cut: Boolean) {
        this.pcId = pcId
        this.paths = paths
        this.cut = cut
    }

    fun clear() {
        paths = emptyList()
        cut = false
    }

    /** True when every item already sits in [dir] (a cut pasted there would do nothing). */
    fun allIn(dir: String): Boolean = paths.isNotEmpty() && paths.all { PcPath.parentOrTop(it).trimEnd('\\').equals(dir.trimEnd('\\'), ignoreCase = true) }
}

/** Windows path helpers for the file browser (the host is a Windows PC). */
object PcPath {
    fun child(dir: String, name: String): String = if (dir.endsWith("\\")) dir + name else "$dir\\$name"

    /** PC browser: the parent folder; a drive root (or a path without one) goes up to "" (= 내 PC). */
    fun parentOrTop(path: String): String {
        val trimmed = path.trimEnd('\\')
        val i = trimmed.lastIndexOf('\\')
        if (i < 0 || (i == 2 && trimmed.length == 2)) return ""
        return if (i == 2 && trimmed[1] == ':') trimmed.substring(0, 3) else if (i == 0) "" else trimmed.substring(0, i)
    }

    /** Folder name for a session title: last segment, or the drive ("C:") for a drive root. */
    fun name(path: String): String = path.trimEnd('\\').substringAfterLast('\\').ifEmpty { path }

    /** Parent of [path], or null at [root] (the browser does not leave the project folder) or a drive root. */
    fun parentWithin(path: String, root: String): String? {
        if (same(path, root)) return null
        val trimmed = path.trimEnd('\\')
        val i = trimmed.lastIndexOf('\\')
        if (i <= 0) return null
        val parent = if (i == 2 && trimmed[1] == ':') trimmed.substring(0, 3) else trimmed.substring(0, i)
        return if (inside(parent, root)) parent else null
    }

    /** "folder\sub" relative to [root] for the header ("" at the root). */
    fun relative(path: String, root: String): String {
        if (same(path, root)) return ""
        val r = root.trimEnd('\\') + "\\"
        return if (path.startsWith(r, ignoreCase = true)) path.substring(r.length) else path
    }

    fun inside(path: String, root: String): Boolean =
        same(path, root) || path.startsWith(root.trimEnd('\\') + "\\", ignoreCase = true)

    fun same(a: String, b: String) = a.trimEnd('\\').equals(b.trimEnd('\\'), ignoreCase = true)
}

/** How a file is previewed. */
enum class PreviewKind { TEXT, IMAGE, PDF, NONE }

object FilePreview {
    /** Text previews are capped (bigger files: download instead). */
    const val MAX_TEXT_BYTES = 2L * 1024 * 1024
    const val MAX_IMAGE_BYTES = 30L * 1024 * 1024
    const val MAX_PDF_BYTES = 100L * 1024 * 1024

    private val IMAGE = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif")
    private val BINARY = setOf(
        "exe", "dll", "pdb", "obj", "o", "a", "lib", "so", "class", "jar", "zip", "7z", "rar", "gz", "tar",
        "apk", "aab", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "hwp", "mp3", "mp4", "mov", "avi",
        "wav", "ttf", "otf", "woff", "woff2", "ico", "db", "sqlite", "bin", "iso", "msi",
    )

    /** Played in the app's video player, streamed from the PC (no full download). */
    private val VIDEO = setOf("mp4", "m4v", "webm", "mkv", "mov", "3gp", "ts")

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)

    fun isVideo(name: String): Boolean = extension(name) in VIDEO

    private val MARKDOWN = setOf("md", "markdown", "mdown", "mkd")

    /** Text previews of these are rendered as markdown (with a toggle back to the raw text). */
    fun isMarkdown(name: String): Boolean = extension(name) in MARKDOWN

    /** `/api/files/content?path=` for the PC file [path] (download, video streaming). */
    fun contentPath(path: String): String = "/api/files/content?path=" + java.net.URLEncoder.encode(path, "UTF-8")

    fun kind(name: String, size: Long): PreviewKind {
        val ext = extension(name)
        return when {
            ext in IMAGE -> if (size <= MAX_IMAGE_BYTES) PreviewKind.IMAGE else PreviewKind.NONE
            ext == "pdf" -> if (size <= MAX_PDF_BYTES) PreviewKind.PDF else PreviewKind.NONE
            ext in BINARY || AudioFiles.isAudio(name) -> PreviewKind.NONE
            size <= MAX_TEXT_BYTES -> PreviewKind.TEXT
            else -> PreviewKind.NONE
        }
    }

    /** True when the start of [bytes] has a NUL (binary data). */
    fun looksBinary(bytes: ByteArray): Boolean {
        val n = minOf(bytes.size, 8192)
        for (i in 0 until n) if (bytes[i] == 0.toByte()) return true
        return false
    }

    /** UTF-8 (BOM stripped) when valid, else CP949 (Korean Windows files), else lossy UTF-8. */
    fun decodeText(bytes: ByteArray): String {
        val start = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        strict(bytes, start, Charsets.UTF_8)?.let { return it }
        val cp949 = runCatching { Charset.forName("x-windows-949") }.getOrNull()
        if (cp949 != null) strict(bytes, start, cp949)?.let { return it }
        return String(bytes, start, bytes.size - start, Charsets.UTF_8)
    }

    private fun strict(bytes: ByteArray, start: Int, cs: Charset): String? = try {
        cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
    } catch (e: CharacterCodingException) {
        null
    }

    fun humanSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.ROOT, "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    /** A transfer's progress line: "40% · 2.0 MB / 5.0 MB", or just the bytes so far when [total] is unknown (-1). */
    fun progressText(done: Long, total: Long): String =
        if (total > 0) "${(done * 100 / total).coerceIn(0, 100)}% · ${humanSize(done)} / ${humanSize(total)}" else humanSize(done)
}

/**
 * Music files, played in the app and streamed from the PC. The value is the type another app on the phone is asked with.
 * [PLAYABLE]: containers Media3 reads with sound Android decodes (developer.android.com, "Supported formats" of both).
 */
object AudioFiles {
    private val PLAYABLE = mapOf(
        "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "m4b" to "audio/mp4", "aac" to "audio/aac", "wav" to "audio/x-wav",
        "flac" to "audio/flac", "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/ogg", "amr" to "audio/amr",
        "mka" to "audio/x-matroska", "weba" to "audio/webm",
    )

    /** Music the phone has no reader or decoder for: the player screen says so and offers another app; previous / next pass over it. */
    private val OTHER = mapOf(
        "wma" to "audio/x-ms-wma", "aif" to "audio/x-aiff", "aiff" to "audio/x-aiff", "ape" to "audio/x-ape",
        "wv" to "audio/x-wavpack", "mpc" to "audio/x-musepack", "dsf" to "audio/x-dsf", "dff" to "audio/x-dff",
        "mid" to "audio/midi", "midi" to "audio/midi",
    )

    fun mime(name: String): String? = FilePreview.extension(name).let { PLAYABLE[it] ?: OTHER[it] }

    fun isAudio(name: String): Boolean = mime(name) != null

    /** The folder's playable music in the browser's order (previous / next, playing on). */
    fun inFolder(entries: List<FileEntry>, sort: FileSort, reverse: Boolean): List<FileEntry> =
        sort.apply(entries.filter { !it.dir && FilePreview.extension(it.name) in PLAYABLE }, reverse)
}

/** Windows batch files: a tap in the file browser runs them on the PC (ui/BatchRunner). Not .ps1 or .exe. */
object BatchFiles {
    fun isBatch(name: String): Boolean = FilePreview.extension(name).let { it == "bat" || it == "cmd" }

    /** What the menu of a .bat path in a text offers, in order. Someone else's PC ([guest]): the path only. */
    enum class LinkAction { RUN, COPY, VIEW }

    fun linkActions(guest: Boolean): List<LinkAction> = if (guest) listOf(LinkAction.COPY) else LinkAction.entries
}

/** One run per tap: [take] says yes once, then not again until [free] and [QUIET_MS] later. */
class RunGate(private val now: () -> Long) {
    private var busy = false
    private var freedAt = Long.MIN_VALUE

    fun take(): Boolean {
        if (busy || (freedAt != Long.MIN_VALUE && now() - freedAt < QUIET_MS)) return false
        busy = true
        return true
    }

    fun free() {
        busy = false
        freedAt = now()
    }

    companion object {
        /** The terminal screen takes a moment to cover the list: taps meant for the first one do not start another. */
        const val QUIET_MS = 1000L
    }
}

/** Where a tap on a PC file goes. */
enum class OpenRoute { VIEWER, VIDEO, AUDIO, HTML, DOCUMENT, EXTERNAL }

/**
 * Office documents: downloaded into the app cache, then shown by the app itself ([viewer]) or, for the kinds it can not draw
 * (old .doc / .ppt, ODF, RTF), handed to an app installed on the phone by content URI. The cached copy is one version of the PC file (path, size, mtime).
 * PDF and CSV are not here: they keep the app's own viewer.
 */
object ExternalDocs {
    private val MIME = mapOf(
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "xlsm" to "application/vnd.ms-excel.sheet.macroEnabled.12",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "hwp" to "application/x-hwp",
        "hwpx" to "application/hwp+zip",
        "odt" to "application/vnd.oasis.opendocument.text",
        "ods" to "application/vnd.oasis.opendocument.spreadsheet",
        "odp" to "application/vnd.oasis.opendocument.presentation",
        "rtf" to "application/rtf",
    )

    private val VIEWERS = mapOf("hwp" to "hwp", "hwpx" to "hwp", "docx" to "word", "xls" to "excel", "xlsx" to "excel", "xlsm" to "excel", "pptx" to "slides")

    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    const val CAP_BYTES = 500L * 1024 * 1024

    fun isDocument(mime: String): Boolean = mime in MIME.values

    fun mime(name: String): String? = MIME[FilePreview.extension(name)]

    /** The asset folder of the in-app viewer for [name] (DocViewerActivity), or null when there is none. */
    fun viewer(name: String): String? = VIEWERS[FilePreview.extension(name)]

    fun route(name: String): OpenRoute = when {
        FilePreview.isVideo(name) -> OpenRoute.VIDEO
        AudioFiles.isAudio(name) -> OpenRoute.AUDIO
        HtmlPage.isPage(name) -> OpenRoute.HTML
        viewer(name) != null -> OpenRoute.DOCUMENT
        mime(name) != null -> OpenRoute.EXTERNAL
        else -> OpenRoute.VIEWER
    }

    /** Cache folder name for one version of a PC file: a changed size or mtime gets a new folder (fresh download). */
    fun cacheKey(path: String, size: Long, modified: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        val bytes = md.digest("${path.lowercase(Locale.ROOT)}|$size|$modified".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** A file name the phone's file system takes (the PC name, Windows-invalid characters replaced). */
    fun safeName(name: String): String = name.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "file" }

    /** One cached version: its folder [name], [bytes] and when it was last used. */
    data class Cached(val name: String, val bytes: Long, val lastUsed: Long)

    /** Folders to delete: unused for [maxAgeMs], then the least recently used until the rest fit in [capBytes]. */
    fun evict(items: List<Cached>, now: Long, maxAgeMs: Long = MAX_AGE_MS, capBytes: Long = CAP_BYTES): Set<String> {
        val (old, fresh) = items.partition { now - it.lastUsed > maxAgeMs }
        val out = old.mapTo(HashSet()) { it.name }
        var total = fresh.sumOf { it.bytes }
        for (c in fresh.sortedBy { it.lastUsed }) {
            if (total <= capBytes) break
            out += c.name
            total -= c.bytes
        }
        return out
    }
}

/** What a browser row shows for an entry (icon). */
enum class FileCategory { FOLDER, CODE, IMAGE, TEXT, ARCHIVE, MEDIA, AUDIO, OTHER }

object FileKinds {
    private val CODE = setOf(
        "kt", "kts", "java", "cs", "csproj", "sln", "c", "h", "cpp", "hpp", "cc", "py", "js", "mjs", "cjs", "ts", "tsx",
        "jsx", "go", "rs", "rb", "php", "swift", "m", "sh", "bash", "ps1", "psm1", "bat", "cmd", "sql", "gradle", "xml",
        "html", "htm", "css", "scss", "vue", "svelte", "json", "yaml", "yml", "toml", "ini", "dart", "lua", "r",
    )
    private val TEXT = setOf("txt", "md", "markdown", "log", "csv", "tsv", "rst", "cfg", "conf", "env", "properties", "gitignore")
    private val ARCHIVE = setOf("zip", "7z", "rar", "gz", "tar", "tgz", "bz2", "xz", "apk", "aab", "jar", "msi", "iso")
    private val MEDIA = setOf("mp4", "m4v", "mov", "avi", "mkv", "webm", "3gp")
    private val IMAGE = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "svg", "ico")

    fun category(e: FileEntry): FileCategory {
        if (e.dir) return FileCategory.FOLDER
        val ext = FilePreview.extension(e.name).ifEmpty { e.name.removePrefix(".").lowercase(Locale.ROOT) }
        if (AudioFiles.isAudio(e.name)) return FileCategory.AUDIO
        return when (ext) {
            in IMAGE -> FileCategory.IMAGE
            in CODE -> FileCategory.CODE
            in TEXT -> FileCategory.TEXT
            in ARCHIVE -> FileCategory.ARCHIVE
            in MEDIA -> FileCategory.MEDIA
            else -> FileCategory.OTHER
        }
    }
}

/** Browser sort orders; folders always come first. Each has a natural direction that [apply]'s `reverse` flips. */
enum class FileSort(val id: String) {
    NAME("name"), MODIFIED("modified"), SIZE("size"), TYPE("type");

    fun apply(entries: List<FileEntry>, reverse: Boolean = false): List<FileEntry> {
        val byName = Comparator<FileEntry> { a, b -> NaturalOrder.compare(a.name, b.name) }
        val files = when (this) {
            NAME -> byName
            MODIFIED -> compareByDescending<FileEntry> { it.modified }.then(byName)
            SIZE -> compareByDescending<FileEntry> { it.size }.then(byName)
            TYPE -> compareBy<FileEntry, String>(String.CASE_INSENSITIVE_ORDER) { FilePreview.extension(it.name) }.then(byName)
        }
        val (dirs, rest) = entries.partition { it.dir }
        // Folders have no size or type: by name for those, by time for MODIFIED.
        val dirOrder = if (this == MODIFIED) files else byName
        // Reversing SIZE / TYPE leaves folders A→Z; reversing NAME / MODIFIED reverses them too.
        val dirSorted = dirs.sortedWith(if (reverse && (this == NAME || this == MODIFIED)) dirOrder.reversed() else dirOrder)
        return dirSorted + rest.sortedWith(if (reverse) files.reversed() else files)
    }

    companion object {
        fun of(id: String): FileSort = entries.firstOrNull { it.id == id } ?: NAME
    }
}

/** The image viewer's prev / next: a folder's previewable images in the browser's order, no wrap at the ends. */
object ImageNav {
    fun images(entries: List<FileEntry>, sort: FileSort, reverse: Boolean): List<FileEntry> =
        sort.apply(entries.filter { !it.dir && FilePreview.kind(it.name, it.size) == PreviewKind.IMAGE }, reverse)

    /** Index [delta] steps from [index] in a list of [count], or null when either is outside it. */
    fun step(index: Int, delta: Int, count: Int): Int? =
        (index + delta).takeIf { index in 0 until count && it in 0 until count }
}

/** Case-insensitive name order that compares digit runs as numbers: file2 before file10. */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isAsciiDigit() && cb.isAsciiDigit()) {
                val si = i
                val sj = j
                while (i < a.length && a[i].isAsciiDigit()) i++
                while (j < b.length && b[j].isAsciiDigit()) j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb)
                if (c != 0) return c
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        val rest = (a.length - i) - (b.length - j)
        return if (rest != 0) rest else String.CASE_INSENSITIVE_ORDER.compare(a, b).let { if (it != 0) it else a.compareTo(b) }
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'
}

/** Breadcrumb segments from the project root to [path]: (label, full path). */
object Crumbs {
    fun of(path: String, root: String): List<Pair<String, String>> {
        val rootLabel = root.trimEnd('\\').substringAfterLast('\\').ifEmpty { root }
        val out = mutableListOf(rootLabel to root)
        val rel = PcPath.relative(path, root)
        if (rel.isEmpty()) return out
        var cur = root
        for (part in rel.split('\\').filter { it.isNotEmpty() }) {
            cur = PcPath.child(cur, part)
            out += part to cur
        }
        return out
    }

    /** PC browser: [top] ("내 PC", path "") > drive > folders down to [path]. */
    fun ofPc(path: String, top: String): List<Pair<String, String>> {
        val out = mutableListOf(top to "")
        val parts = path.trimEnd('\\').split('\\').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return out
        var cur = parts[0] + "\\"
        out += parts[0] to cur
        for (part in parts.drop(1)) {
            cur = PcPath.child(cur, part)
            out += part to cur
        }
        return out
    }
}

/** "방금 / N분 전 / N시간 전 / N일 전" for the last week, then the date. */
object RelativeTime {
    fun format(modified: java.time.Instant, now: java.time.Instant, zone: java.time.ZoneId): String {
        val s = java.time.Duration.between(modified, now).seconds
        return when {
            s < 0 -> date(modified, zone)
            s < 60 -> "방금"
            s < 3600 -> "${s / 60}분 전"
            s < 86400 -> "${s / 3600}시간 전"
            s < 7 * 86400 -> "${s / 86400}일 전"
            else -> date(modified, zone)
        }
    }

    private fun date(t: java.time.Instant, zone: java.time.ZoneId): String =
        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(zone).format(t)
}
