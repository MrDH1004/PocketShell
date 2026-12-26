package com.neststudio.pocketshell.core

import org.json.JSONObject

/** One line of the chat view (host `GET /api/sessions/{id}/chat`, 0.2.192+). [tool] is set for role "tool". */
data class ChatMessage(val id: String, val role: String, val text: String, val time: String?, val tool: String?) {
    val isUser: Boolean get() = role == ROLE_USER
    val isTool: Boolean get() = role == ROLE_TOOL

    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"
        const val ROLE_TOOL = "tool"
    }
}

/**
 * One answer of the chat API. [status]: "ok" (messages follow), "unknown" (an AI CLI runs but its conversation file
 * is not certain — nothing is shown rather than another session's), "none" (no AI CLI). [cursor] goes back as `since`;
 * [reset] = these messages replace what was shown (first read, or a new conversation); [more] = ask again right away.
 */
data class ChatPage(
    val status: String,
    val agent: String?,
    val reason: String?,
    val cursor: String?,
    val reset: Boolean,
    val more: Boolean,
    val messages: List<ChatMessage>,
) {
    val ok: Boolean get() = status == STATUS_OK

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_UNKNOWN = "unknown"
        /** Host reason when the CLI runs but has not written a conversation file yet. */
        const val REASON_NO_CONVERSATION = "no conversation yet"
        /** Host reason (start of it) when Claude has no session record yet: often a start prompt such as "Trust this folder?". */
        const val REASON_NOT_RECORDED = "Claude Code did not record this session"
        const val STATUS_NONE = "none"

        fun parse(text: String): ChatPage {
            val o = JSONObject(text)
            val arr = o.optJSONArray("messages")
            val list = ArrayList<ChatMessage>(arr?.length() ?: 0)
            if (arr != null) for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val id = m.optString("id")
                val role = m.optString("role")
                if (id.isEmpty() || role.isEmpty()) continue
                list += ChatMessage(id, role, m.optString("text"), m.str("time"), m.str("tool"))
            }
            return ChatPage(
                status = o.optString("status", STATUS_UNKNOWN),
                agent = o.str("agent"),
                reason = o.str("reason"),
                cursor = o.str("cursor"),
                reset = o.optBoolean("reset", false),
                more = o.optBoolean("more", false),
                messages = list,
            )
        }

        private fun JSONObject.str(name: String): String? = if (has(name) && !isNull(name)) optString(name) else null
    }
}

/** The messages shown, merged page by page; at most [limit] (the oldest drop off). */
class ChatLog(private val limit: Int = MAX_MESSAGES) {
    private val items = ArrayList<ChatMessage>()
    private val ids = HashSet<String>()

    /** Where the next read starts (`since`); null = from the tail again. */
    var cursor: String? = null
        private set

    val messages: List<ChatMessage> get() = items

    /** Applies [page]; true when what is shown changed. Not "ok" pages clear the log (another file may come next). */
    fun apply(page: ChatPage): Boolean {
        if (!page.ok) {
            cursor = null
            if (items.isEmpty()) return false
            clear()
            return true
        }
        var changed = false
        if (page.reset && items.isNotEmpty()) {
            clear()
            changed = true
        }
        cursor = page.cursor
        for (m in page.messages) {
            if (!ids.add(m.id)) continue // the same line read twice (a retry after a lost answer)
            items += m
            changed = true
        }
        if (items.size > limit) {
            val drop = items.size - limit
            items.subList(0, drop).forEach { ids.remove(it.id) }
            items.subList(0, drop).clear()
        }
        return changed
    }

    fun clear() {
        items.clear()
        ids.clear()
        cursor = null
    }

    companion object {
        const val MAX_MESSAGES = 1000
    }
}

object ChatView {
    /** The chat view is offered for sessions running an AI CLI whose conversation the PC reads (Claude Code, Codex). */
    fun offered(agent: String?): Boolean = agent == "claude" || agent == "gpt"
}
