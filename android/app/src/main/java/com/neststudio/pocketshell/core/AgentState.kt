package com.neststudio.pocketshell.core

import org.json.JSONException
import org.json.JSONObject

/** What an AI CLI session is doing, as the PC host reports it (DESIGN.md §14). */
object AgentState {
    const val WORKING = "working"
    /** Stopped on a question with numbered choices (approval prompt). */
    const val WAITING = "waiting"
    /** Stopped with no question: the turn is finished. */
    const val DONE = "done"
}

/**
 * One choice of a prompt. [key] is what to type to pick it: its number, or arrow keys from the highlighted choice
 * (possibly none); [enter] says Enter must follow (lists picked with arrows).
 */
data class PromptOption(val key: String, val label: String, val enter: Boolean = false)

/**
 * A tool / command permission prompt (host ≥ 0.2.195): what is asked for and which choice allows once ([allow]),
 * from now on ([always], null when not offered) or refuses ([deny]), as indexes into the prompt's options.
 */
data class PermissionInfo(val tool: String, val detail: String, val allow: Int, val always: Int?, val deny: Int) {
    /** One answer button: [label] and the option it picks. */
    data class Button(val label: String, val option: Int)

    /** "Bash: git push origin main", or whichever half is known; empty when neither. */
    val summary: String get() = listOf(tool, detail).filter { it.isNotBlank() }.joinToString(": ")

    /** 허용 / 항상 허용 (when offered) / 거부. */
    fun buttons(): List<Button> = listOfNotNull(Button(ALLOW, allow), always?.let { Button(ALWAYS, it) }, Button(DENY, deny))

    companion object {
        const val ALLOW = "허용"
        const val ALWAYS = "항상 허용"
        const val DENY = "거부"

        fun fromJson(o: JSONObject?, optionCount: Int): PermissionInfo? {
            if (o == null) return null
            fun index(name: String): Int? = if (!o.has(name) || o.isNull(name)) null else o.optInt(name, -1).takeIf { it in 0 until optionCount }
            val allow = index("allow") ?: return null
            val deny = index("deny") ?: return null
            if (allow == deny) return null
            val always = index("always")?.takeIf { it != allow && it != deny }
            return PermissionInfo(o.optString("tool", "").trim(), o.optString("detail", "").trim(), allow, always, deny)
        }
    }
}

/**
 * The question an agent is waiting on. [id] names this asking of it (host ≥ 0.2.195; "" before): an answer through
 * `POST /api/sessions/{id}/answer` carries it so it can only land on this prompt.
 */
data class AgentPrompt(val question: String, val options: List<PromptOption>, val id: String = "", val permission: PermissionInfo? = null) {
    /** Answer buttons can be offered: a permission prompt from a host that checks the prompt id. */
    val answerable: Boolean get() = permission != null && id.isNotEmpty()

    companion object {
        fun fromJson(o: JSONObject?): AgentPrompt? {
            if (o == null) return null
            val arr = o.optJSONArray("options") ?: return null
            val options = (0 until arr.length()).mapNotNull { i ->
                val e = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = e.optString("key", "")
                val enter = e.optBoolean("enter", false)
                // The highlighted choice of an arrow list needs no key at all, only Enter.
                if (key.isEmpty() && !enter) null else PromptOption(key, e.optString("label", ""), enter)
            }
            if (options.isEmpty() || options.size != arr.length()) {
                // A choice was dropped: the permission indexes would point at the wrong ones.
                return if (options.isEmpty()) null else AgentPrompt(o.optString("question", ""), options)
            }
            return AgentPrompt(
                o.optString("question", ""), options, o.optString("id", ""),
                PermissionInfo.fromJson(o.optJSONObject("permission"), options.size),
            )
        }
    }
}

/** One "the agent stopped" event from `GET /api/events`. */
data class AgentEvent(
    val seq: Long,
    val sessionId: String,
    val title: String,
    val agent: String?,
    val state: String,
    val prompt: AgentPrompt?,
    /** "done" only: the last lines the agent wrote (hosts from 0.2.61). */
    val preview: String? = null,
    /** The session's folder (hosts from 0.2.85; "" before). */
    val cwd: String = "",
    /** An archive job ("arc-…") that failed or was interrupted. */
    val failed: Boolean = false,
) {
    /** Notification name: the project folder like the session list, else the title. */
    val displayTitle: String get() = SessionInfo.projectName(cwd) ?: title.ifBlank { sessionId }
}

/** Reply of `GET /api/events`: where the host's log is now and the events after the `after` we sent. */
data class AgentEvents(val epoch: String, val seq: Long, val events: List<AgentEvent>) {
    companion object {
        @Throws(JSONException::class)
        fun parse(json: String): AgentEvents {
            val o = JSONObject(json)
            val arr = o.optJSONArray("events")
            val events = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
                val e = arr?.optJSONObject(i) ?: return@mapNotNull null
                val state = e.optString("state", "")
                val id = e.optString("sessionId", "")
                if (state.isEmpty() || id.isEmpty()) return@mapNotNull null
                AgentEvent(
                    seq = e.optLong("seq", 0),
                    sessionId = id,
                    title = e.optString("title", ""),
                    agent = if (e.isNull("agent")) null else e.optString("agent"),
                    state = state,
                    prompt = AgentPrompt.fromJson(e.optJSONObject("prompt")),
                    preview = if (e.isNull("preview")) null else e.optString("preview").ifBlank { null },
                    cwd = e.optString("cwd", ""),
                    failed = e.optBoolean("failed"),
                )
            }
            return AgentEvents(o.optString("epoch", ""), o.optLong("seq", 0), events)
        }
    }
}

/** Where a phone is in one PC's event log. The host's seq starts over when it restarts (new epoch). */
data class EventCursor(val epoch: String, val seq: Long) {
    /** The cursor to continue from and the events to announce. [seq] is what to send as `after`. */
    data class Step(val cursor: EventCursor, val announce: List<AgentEvent>)

    fun accept(reply: AgentEvents): Step = when {
        // First contact (`after=-1`): only learn where the log is; what happened before is not ours to announce.
        this == START -> Step(EventCursor(reply.epoch, reply.seq), emptyList())
        // Host restarted: our seq meant its old log. Ask again from the start of the new one.
        reply.epoch != epoch -> Step(EventCursor(reply.epoch, 0), emptyList())
        else -> {
            val fresh = reply.events.filter { it.seq > seq }
            Step(EventCursor(epoch, maxOf(seq, fresh.maxOfOrNull { it.seq } ?: seq)), fresh)
        }
    }

    companion object {
        val START = EventCursor("", -1)
    }
}

/** How many AI sessions of a PC are in each state (`/api/info.agents`). */
data class AgentSummary(val working: Int, val waiting: Int, val done: Int) {
    val isEmpty: Boolean get() = working + waiting + done == 0

    companion object {
        fun fromJson(o: JSONObject?): AgentSummary? =
            if (o == null) null else AgentSummary(o.optInt("working", 0), o.optInt("waiting", 0), o.optInt("done", 0))
    }
}

/** What to tell the user when a permission answer was not sent. */
object PromptAnswerText {
    /** [code] = HTTP status (null: the PC was not reached), [serverText] = the host's own message. */
    fun failure(code: Int?, serverText: String?): String = when (code) {
        409 -> serverText?.takeIf { it.isNotBlank() } ?: "화면이 바뀌어 보내지 않았습니다. 세션을 열어 확인하세요"
        403 -> "공유받은 세션에서는 승인할 수 없습니다"
        404 -> "세션이 끝났거나 PC가 이 기능을 지원하지 않습니다(PC 업데이트 필요)"
        null -> "PC에 연결하지 못해 보내지 않았습니다" + (serverText?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
        else -> "보내지 못했습니다" + (serverText?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: "")
    }
}
