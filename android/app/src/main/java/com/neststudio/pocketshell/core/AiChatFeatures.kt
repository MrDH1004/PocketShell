package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A choice the PC offers for a chat (생각 수준, 답변 스타일): [id] "" = default. */
data class AiChatOption(val id: String, val name: String)

/** A named group of chats. */
data class AiChatProjectRef(val id: String, val name: String)

/**
 * A file in a chat folder ([path] relative, '/'), or anywhere on the PC ([path] absolute, '\\'; host 0.2.217+): an
 * attachment, or a result of an answer ([size] in bytes, -1 = unknown).
 */
data class AiChatFile(val path: String, val size: Long = -1) {
    /** Outside the chat folder. */
    val isAbsolute: Boolean get() = path.length > 2 && path[1] == ':' && path[2] == '\\'
    val name: String get() = path.substringAfterLast(if (isAbsolute) '\\' else '/')
    val isImage: Boolean get() = FilePreview.kind(name, 0) == PreviewKind.IMAGE

    /** Under the name on a result card: "HTML · 12.3 KB". */
    val detail: String
        get() = listOfNotNull(
            FilePreview.extension(name).uppercase(Locale.ROOT).takeIf { it.isNotEmpty() },
            if (size >= 0) FilePreview.humanSize(size) else null,
            if (isAbsolute) path.substringBeforeLast('\\') else null,
        ).joinToString(" · ")
}

/**
 * A tool call of a Claude chat that waits for the user (host 0.2.217+). [text] is the whole command or path, [detail] what
 * would be written; the PC runs it only after an approval of exactly this [id].
 */
data class AiChatApproval(val id: String, val kind: String, val text: String, val folder: String, val detail: String?, val reason: String?) {
    val isCommand: Boolean get() = kind == "command"

    companion object {
        fun parse(o: JSONObject): AiChatApproval? {
            val id = o.optString("id")
            if (id.isEmpty()) return null
            return AiChatApproval(id, o.optString("kind"), o.optString("text"), o.optString("folder"), o.str("detail"), o.str("reason"))
        }
    }
}

/** A conversation kept by an edit or a new answer: [count] questions, [preview] the last of them. */
data class AiChatVersion(val id: String, val time: String, val count: Int, val preview: String)

/** `GET /api/chat-projects/{id}`: instructions and reference files ([folder] on the PC). */
data class AiChatProject(val id: String, val name: String, val instructions: String, val folder: String, val files: List<AiChatFile>) {
    companion object {
        fun parse(text: String): AiChatProject {
            val o = JSONObject(text)
            val files = o.optJSONArray("files").objects().map { AiChatFile(it.optString("name"), it.optLong("size", -1)) }
            return AiChatProject(o.getString("id"), o.optString("name"), o.optString("instructions"), o.optString("folder"), files)
        }
    }
}

internal fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONArray?.options(): List<AiChatOption> = objects().map { AiChatOption(it.optString("id"), it.optString("name")) }

/** An answer as spoken text (소리로 듣기): prose only, without markdown marks, code blocks, tables or addresses. */
object SpeechText {
    /** Android's engines take about 4000 characters at once. */
    const val MAX_CHUNK = 3000

    private val LINK = Regex("""!?\[([^\]]*)]\([^)\s]*(?:\s+"[^"]*")?\)""")
    private val URL = Regex("""<?https?://\S+""")
    private val RULE = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
    private val LEAD = Regex("""^\s*(?:>\s*)*(?:#{1,6}\s+|[-*+]\s+(?:\[[ xX]]\s+)?)?""")
    private val EMPHASIS = Regex("""\*{1,3}|~~|`+|(?<!\w)_{1,2}|_{1,2}(?!\w)""")

    fun of(md: String): String = ChatBlocks.split(md).filterIsInstance<MdBlock.Text>()
        .flatMap { it.md.split('\n') }
        .filterNot { RULE.matches(it) }
        .map { line -> EMPHASIS.replace(URL.replace(LINK.replace(LEAD.replaceFirst(line, ""), "$1"), ""), "").trim() }
        .filter { it.isNotEmpty() }
        .joinToString("\n")

    /** [text] in pieces of at most [max] characters, cut at line ends or sentence ends when there are any. */
    fun chunks(text: String, max: Int = MAX_CHUNK): List<String> {
        val out = ArrayList<String>()
        var rest = text.trim()
        while (rest.length > max) {
            val head = rest.substring(0, max)
            var cut = listOf(head.lastIndexOf('\n'), head.lastIndexOf(". ") + 1, head.lastIndexOf(' ')).firstOrNull { it > max / 3 } ?: max
            if (Character.isHighSurrogate(rest[cut - 1])) cut--
            out += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) out += rest
        return out
    }

    fun isKorean(text: String): Boolean = text.any { it in '가'..'힣' }
}

/** "이것으로 챗" (DESIGN §16): what goes into a chat's files, and what only becomes the draft of the question. */
object ChatSource {
    /** Terminal lines taken as "최근 출력". */
    const val RECENT_LINES = 200

    /** A single web address stays in the message the user is writing; any other text goes in as a file (data, not a question). */
    fun isLink(text: String): Boolean = text.trim().let { it.length <= 2000 && Regex("""https?://\S+""").matches(it) }

    /** "terminal-20261230-142530.txt". */
    fun fileName(prefix: String, ext: String, now: java.time.LocalDateTime): String = String.format(
        Locale.ROOT, "%s-%04d%02d%02d-%02d%02d%02d.%s", prefix, now.year, now.monthValue, now.dayOfMonth, now.hour, now.minute, now.second, ext,
    )

    fun recentLines(text: String, lines: Int = RECENT_LINES): String = text.trimEnd().split('\n').takeLast(lines).joinToString("\n")

    /** A Windows file name: no path separators or reserved characters. */
    fun safeName(name: String): String =
        name.substringAfterLast('/').replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").trim().trimEnd('.').ifEmpty { "file" }
}
