package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Where a queued message is. [label] is what the queue list shows. */
enum class OutboxState(val label: String) {
    PENDING("대기 중"),
    /** Being sent right now; found like this after a restart = it may or may not have arrived. */
    SENDING("보내는 중"),
    SENT("보냄"),
    FAILED("실패"),
}

/**
 * A message typed while the PC could not be reached (chat box, Git notes, terminal voice input), kept to be sent once
 * it can. It is for the session [sessionId] as it was then: [sessionCreatedAt] ("" when unknown) tells it from a
 * later session that got the same id (a PC console's pid used again).
 */
data class OutboxItem(
    val id: String,
    val pcId: String,
    val sessionId: String,
    val sessionCreatedAt: String,
    val sessionTitle: String,
    val text: String,
    val enter: Boolean,
    /** "chat" | "notes" | "voice": where it was typed. */
    val source: String,
    val createdAt: Long,
    val state: OutboxState = OutboxState.PENDING,
    val error: String? = null,
    val doneAt: Long? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("pcId", pcId).put("sessionId", sessionId).put("sessionCreatedAt", sessionCreatedAt)
        .put("sessionTitle", sessionTitle).put("text", text).put("enter", enter).put("source", source)
        .put("createdAt", createdAt).put("state", state.name).put("error", error ?: JSONObject.NULL)
        .put("doneAt", doneAt ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject): OutboxItem? {
            val id = o.optString("id")
            val pc = o.optString("pcId")
            val session = o.optString("sessionId")
            val text = o.optString("text")
            if (id.isEmpty() || pc.isEmpty() || session.isEmpty() || text.isEmpty()) return null
            val state = OutboxState.entries.firstOrNull { it.name == o.optString("state") } ?: return null
            return OutboxItem(
                id, pc, session, o.optString("sessionCreatedAt"), o.optString("sessionTitle"), text,
                o.optBoolean("enter", true), o.optString("source"), o.optLong("createdAt"), state,
                if (o.isNull("error")) null else o.optString("error"),
                if (o.isNull("doneAt")) null else o.optLong("doneAt"),
            )
        }
    }
}

/**
 * The queue's state machine, kept in order of typing: PENDING → SENDING → SENT, or FAILED (session ended, refused, or
 * not known to have arrived). Nothing is ever sent twice on its own: an item leaves SENDING only by a known outcome,
 * and one found SENDING after a restart becomes FAILED for the user to check. Not thread-safe (the store locks).
 */
class Outbox(items: List<OutboxItem> = emptyList()) {
    private val list = items.toMutableList()

    val items: List<OutboxItem> get() = list.toList()

    fun forPc(pcId: String): List<OutboxItem> = list.filter { it.pcId == pcId }

    fun add(item: OutboxItem): OutboxItem {
        val added = item.copy(state = OutboxState.PENDING, error = null, doneAt = null)
        list += added
        return added
    }

    /** The oldest message still to send to that PC. */
    fun next(pcId: String): OutboxItem? = list.firstOrNull { it.pcId == pcId && it.state == OutboxState.PENDING }

    /** PENDING → SENDING; false when it is not pending any more (cancelled in the meantime). */
    fun begin(id: String): Boolean = move(id, OutboxState.PENDING) { it.copy(state = OutboxState.SENDING) }

    fun sent(id: String, now: Long): Boolean = move(id, OutboxState.SENDING) { it.copy(state = OutboxState.SENT, error = null, doneAt = now) }

    /** SENDING → PENDING: only when it surely did not reach the PC (no connection at all). */
    fun notDelivered(id: String): Boolean = move(id, OutboxState.SENDING) { it.copy(state = OutboxState.PENDING) }

    fun failed(id: String, reason: String, now: Long): Boolean {
        val i = list.indexOfFirst { it.id == id && (it.state == OutboxState.PENDING || it.state == OutboxState.SENDING) }
        if (i < 0) return false
        list[i] = list[i].copy(state = OutboxState.FAILED, error = reason, doneAt = now)
        return true
    }

    /** The session ended (or is another one now): everything still waiting for it fails. */
    fun failSession(pcId: String, sessionId: String, reason: String, now: Long): Int {
        var n = 0
        for (i in list.indices) {
            val it = list[i]
            if (it.pcId == pcId && it.sessionId == sessionId && it.state == OutboxState.PENDING) {
                list[i] = it.copy(state = OutboxState.FAILED, error = reason, doneAt = now)
                n++
            }
        }
        return n
    }

    /** Cancel (pending) or discard (sent / failed). One being sent right now cannot be taken back. */
    fun remove(id: String): Boolean = list.removeAll { it.id == id && it.state != OutboxState.SENDING }

    fun clearSent(pcId: String): Int {
        val before = list.size
        list.removeAll { it.pcId == pcId && it.state == OutboxState.SENT }
        return before - list.size
    }

    /** After an app restart: a send that was under way may or may not have arrived, so it is not tried again. */
    fun recover(now: Long): Int {
        var n = 0
        for (i in list.indices) {
            if (list[i].state == OutboxState.SENDING) {
                list[i] = list[i].copy(state = OutboxState.FAILED, error = UNSURE, doneAt = now)
                n++
            }
        }
        return n
    }

    /** Sent items are kept a while so the list can show them; the oldest go when there are too many. */
    fun prune(now: Long) {
        list.removeAll { it.state == OutboxState.SENT && (it.doneAt ?: 0) < now - KEEP_SENT_MS }
        while (list.size > MAX_ITEMS) {
            val i = list.indexOfFirst { it.state != OutboxState.PENDING && it.state != OutboxState.SENDING }
            if (i < 0) break
            list.removeAt(i)
        }
    }

    fun toJson(): String = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }.toString()

    private inline fun move(id: String, from: OutboxState, change: (OutboxItem) -> OutboxItem): Boolean {
        val i = list.indexOfFirst { it.id == id && it.state == from }
        if (i < 0) return false
        list[i] = change(list[i])
        return true
    }

    companion object {
        const val MAX_ITEMS = 50
        const val KEEP_SENT_MS = 30 * 60 * 1000L
        const val UNSURE = "보내는 중에 앱이 종료되어 PC에 도착했는지 알 수 없음"

        fun parse(json: String?): Outbox {
            if (json.isNullOrBlank()) return Outbox()
            return try {
                val a = JSONArray(json)
                Outbox((0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(OutboxItem::fromJson) })
            } catch (e: JSONException) {
                Outbox()
            }
        }
    }
}

/** A request to the PC failed after it may have arrived (cut off after connecting): never sent again on its own. */
class MaybeDeliveredException(message: String, cause: Throwable?) : java.io.IOException(message, cause)

/** The decisions around sending a queued message. */
object OutboxRules {
    enum class Verdict { SEND, ENDED, OTHER_SESSION }

    const val ENDED_TEXT = "세션이 끝나 보내지 않음"
    const val OTHER_TEXT = "같은 세션이 아니라 보내지 않음"

    private val CONNECT_LINE = Regex("failed to connect|connect timed out|unable to resolve host|no route to host|econnrefused|enetunreach|network is unreachable|접속할 호스트가 없습니다", RegexOption.IGNORE_CASE)

    /** May it go to that session? [snapshot] = the PC's answer for the session id now, null when it has none. */
    fun check(item: OutboxItem, snapshot: SessionInfo?): Verdict = when {
        snapshot == null || snapshot.id != item.sessionId || snapshot.state != SessionInfo.STATE_RUNNING -> Verdict.ENDED
        item.sessionCreatedAt.isNotEmpty() && snapshot.createdAt.isNotEmpty() && snapshot.createdAt != item.sessionCreatedAt -> Verdict.OTHER_SESSION
        else -> Verdict.SEND
    }

    /**
     * True only when the request surely never reached the PC (no connection could be made to any address): then the
     * message can wait and go later. A timeout after connecting may have delivered it, so that is not queued or retried.
     * An HTTP error answer (the PC was reached) is caught by callers before this.
     */
    fun undelivered(e: Throwable): Boolean {
        if (e is MaybeDeliveredException) return false
        val chain = generateSequence(e) { it.cause }.take(6).toList()
        val connectFailure = chain.any {
            it is ConnectException || it is UnknownHostException || it is NoRouteToHostException ||
                (it is SocketTimeoutException && it.message?.contains("connect", ignoreCase = true) == true)
        } || CONNECT_LINE.containsMatchIn(e.message.orEmpty())
        if (!connectFailure) return false
        // Several addresses tried (one line each): every one of them must have failed to connect.
        val lines = e.message.orEmpty().lines().filter { it.isNotBlank() }
        return lines.size <= 1 || lines.all { CONNECT_LINE.containsMatchIn(it) }
    }
}
