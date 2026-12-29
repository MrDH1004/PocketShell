package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * General chat (챗 tab, host `/api/chats`, 0.2.206+): a ChatGPT-like conversation answered by the PC's Claude Code
 * or Codex CLI, one PC folder per chat.
 */
data class AiChatSummary(
    val id: String,
    val title: String,
    val engine: String,
    val updated: String,
    val pinned: Boolean,
    val count: Int,
    val preview: String?,
    val running: Boolean,
)

/** `GET /api/chats`: the chats, the engines installed on the PC ("claude", "codex"). */
data class AiChatList(val chats: List<AiChatSummary>, val engines: List<String>) {
    companion object {
        fun parse(text: String): AiChatList {
            val o = JSONObject(text)
            val chats = ArrayList<AiChatSummary>()
            o.optJSONArray("chats")?.let { a ->
                for (i in 0 until a.length()) {
                    val c = a.optJSONObject(i) ?: continue
                    val id = c.optString("id")
                    if (id.isEmpty()) continue
                    chats += AiChatSummary(
                        id, c.optString("title"), c.optString("engine"), c.optString("updated"), c.optBoolean("pinned"),
                        c.optInt("count"), c.str("preview"), c.optBoolean("running"),
                    )
                }
            }
            return AiChatList(chats, o.optJSONArray("engines").strings())
        }

        /** The list order: pinned first, then the most recently updated (as the PC sorts; used after a local change). */
        fun ordered(list: List<AiChatSummary>): List<AiChatSummary> =
            list.sortedWith(compareByDescending<AiChatSummary> { it.pinned }.thenByDescending { it.updated })
    }
}

data class AiChatMessage(
    val id: String,
    val role: String,
    val text: String,
    /** null, "stopped" or "error". */
    val status: String?,
    val files: List<String>,
) {
    val isUser: Boolean get() = role == ChatMessage.ROLE_USER
    val isTool: Boolean get() = role == ChatMessage.ROLE_TOOL
}

/** The answer being written: [parts] are text pieces and tool lines in order; [rev] goes back as `since`. */
data class AiChatLive(val rev: Long, val running: Boolean, val parts: List<AiChatMessage>, val status: String?, val error: String?) {
    companion object {
        fun parse(o: JSONObject): AiChatLive {
            val parts = ArrayList<AiChatMessage>()
            o.optJSONArray("parts")?.let { a ->
                for (i in 0 until a.length()) {
                    val p = a.optJSONObject(i) ?: continue
                    parts += AiChatMessage("live-$i", p.optString("role"), p.optString("text"), null, emptyList())
                }
            }
            return AiChatLive(o.optLong("rev"), o.optBoolean("running"), parts, o.str("status"), o.str("error"))
        }

        fun parse(text: String): AiChatLive = parse(JSONObject(text))
    }
}

data class AiChat(
    val id: String,
    val title: String,
    val engine: String,
    val pinned: Boolean,
    val sessionId: String?,
    /** The chat's PC folder (files panel, relative links). */
    val folder: String,
    val messages: List<AiChatMessage>,
    val live: AiChatLive?,
) {
    companion object {
        fun parse(text: String): AiChat {
            val o = JSONObject(text)
            val msgs = ArrayList<AiChatMessage>()
            o.optJSONArray("messages")?.let { a ->
                for (i in 0 until a.length()) {
                    val m = a.optJSONObject(i) ?: continue
                    msgs += AiChatMessage(m.optString("id"), m.optString("role"), m.optString("text"), m.str("status"), m.optJSONArray("files").strings())
                }
            }
            val live = o.optJSONObject("live")?.let(AiChatLive::parse)
            return AiChat(
                o.getString("id"), o.optString("title"), o.optString("engine"), o.optBoolean("pinned"), o.str("sessionId"),
                o.optString("folder"), msgs, live,
            )
        }
    }
}

object AiChatView {
    const val ENGINE_CLAUDE = "claude"
    const val ENGINE_CODEX = "codex"
    const val STATUS_STOPPED = "stopped"
    const val STATUS_ERROR = "error"
    const val SOURCE = "aichat"

    /** What the screen shows: the saved messages, then the answer being written (if a run is under way). */
    fun rows(saved: List<AiChatMessage>, live: AiChatLive?): List<AiChatMessage> =
        if (live == null || !live.running) saved else saved + live.parts.filter { it.text.isNotEmpty() }

    /** The title the PC gives a new chat from its first question (shown at once, before the PC answers). */
    fun titleFrom(text: String): String {
        val line = text.replace("\r", "").split('\n').map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?.replace(Regex("\\s+"), " ") ?: return "새 챗"
        val cps = line.codePointCount(0, line.length)
        if (cps <= TITLE_CHARS) return line
        return line.substring(0, line.offsetByCodePoints(0, TITLE_CHARS)).trimEnd() + "…"
    }

    fun engineName(engine: String): String = if (engine == ENGINE_CODEX) "Codex" else "Claude"

    /** The text sent with attachments, as the user sees it in the bubble. */
    fun attachLine(files: List<String>): String = "첨부: " + files.joinToString(", ") { it.substringAfterLast('/') }

    const val TITLE_CHARS = 30
}

private fun JSONObject.str(name: String): String? = if (has(name) && !isNull(name)) optString(name) else null

private fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { i -> optString(i).takeIf { it.isNotEmpty() } }
}
