package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * An attachment of a question that is not sent yet. [path] = where it is in the chat folder once the PC has it
 * ("files/a.jpg"); until then [local] (a uri on the phone, also the preview) or [pc] (a path on the PC) is copied there.
 * [own]: the file at [path] was put there for this question only, so it goes when the attachment is removed.
 */
data class DraftFile(
    val id: String, val name: String, val path: String? = null, val local: String? = null, val pc: String? = null,
    val image: Boolean = false, val failed: Boolean = false, val own: Boolean = false,
) {
    val ready: Boolean get() = path != null
}

/**
 * A question with files on its way to the PC. The PC takes one [key] once, however often it is sent. [unsure]: an attempt
 * was cut off, so it may be there already.
 */
data class Outgoing(val key: String, val text: String, val ids: Set<String>, val unsure: Boolean = false)

/**
 * What was being written in a chat: kept on the phone until it is sent. Only [outgoing], for which 보내기 was pressed, goes
 * on after a restart of the app; [pc] and [chat] say where. A 보내기 that still waited for uploads is not kept: the
 * question is a draft again.
 */
data class DraftState(
    val text: String = "", val files: List<DraftFile> = emptyList(), val outgoing: Outgoing? = null,
    val pc: String = "", val chat: String = "",
) {
    val isEmpty: Boolean get() = text.isBlank() && files.isEmpty()
    /** Goes on without the user. */
    val pending: Boolean get() = outgoing != null

    fun toJson(): String = JSONObject().put("text", text).put(
        "files",
        JSONArray(files.map { f ->
            JSONObject().put("id", f.id).put("name", f.name).putOpt("path", f.path).putOpt("local", f.local).putOpt("pc", f.pc).put("image", f.image).put("failed", f.failed).put("own", f.own)
        }),
    ).put("pc", pc).put("chat", chat)
        .putOpt("outgoing", outgoing?.let { JSONObject().put("key", it.key).put("text", it.text).put("ids", JSONArray(it.ids.toList())).put("unsure", it.unsure) })
        .toString()

    companion object {
        /** An unreadable file is an empty draft. */
        fun parse(json: String): DraftState = try {
            val o = JSONObject(json)
            DraftState(
                o.optString("text"),
                o.optJSONArray("files").objects().filter { it.optString("id").isNotEmpty() }.map {
                    DraftFile(it.getString("id"), it.optString("name"), it.str("path"), it.str("local"), it.str("pc"), it.optBoolean("image"), it.optBoolean("failed"), it.optBoolean("own"))
                },
                o.optJSONObject("outgoing")?.let { g ->
                    val ids = g.getJSONArray("ids")
                    Outgoing(g.getString("key"), g.optString("text"), (0 until ids.length()).map(ids::getString).toSet(), g.optBoolean("unsure"))
                },
                o.optString("pc"), o.optString("chat"),
            )
        } catch (e: JSONException) {
            DraftState()
        }
    }
}

object DraftRules {
    enum class Send { OK, NOTHING, UPLOADING, FAILED, NEEDS_TEXT, NEEDS_FILE }

    /** Whether a question goes out now: never without 보내기 ([pressed]), and only with every one of its files. */
    fun due(pressed: Boolean, files: List<DraftFile>): Boolean = pressed && files.isNotEmpty() && files.all { it.ready }

    /**
     * Whether a question can go out now. [openStarters]: suggestions that end where the user's words belong (fine with a
     * file attached); [fileStarters]: suggestions about "this picture" / "this file".
     */
    fun check(text: String, files: List<DraftFile>, openStarters: List<String>, fileStarters: List<String>): Send {
        val t = text.trim()
        return when {
            t.isEmpty() && files.isEmpty() -> Send.NOTHING
            files.any { it.failed } -> Send.FAILED
            files.isEmpty() && openStarters.any { it.trim() == t } -> Send.NEEDS_TEXT
            files.isEmpty() && fileStarters.any { it.trim() == t } -> Send.NEEDS_FILE
            files.any { !it.ready } -> Send.UPLOADING
            else -> Send.OK
        }
    }
}
