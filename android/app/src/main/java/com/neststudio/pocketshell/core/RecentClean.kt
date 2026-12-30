package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject

/** `GET /api/sessions`. */
data class SessionList(
    val sessions: List<SessionInfo>,
    /** Starred folders (host ≥ 0.2.133). */
    val favorites: List<String>,
    /** The host can clean 최근 (`/api/recents/…`). */
    val recentClean: Boolean = false,
) {
    companion object {
        fun parse(text: String) = SessionList(
            SessionInfo.listFromJson(text), SessionInfo.favoritesFromJson(text), JSONObject(text).optBoolean("recentClean", false),
        )
    }
}

/** A folder that may go to the PC's Recycle Bin, as the PC describes it for the confirmation. */
data class RecentFolder(
    val path: String,
    /** Why it cannot go to the Recycle Bin; null = the user may choose it. */
    val reason: String?,
    val files: Long = 0,
    val bytes: Long = 0,
    /** False: [files] and [bytes] are a lower bound. */
    val complete: Boolean = true,
    val uncommitted: Int = 0,
    val unpushed: Int = 0,
    val stashes: Int = 0,
    /** A git repository in it could not be checked. */
    val gitUnknown: Boolean = false,
    /** False: no git repository, so perhaps no other copy. */
    val repo: Boolean = true,
    /** Claude / Codex conversations that go with it (deleting one project). */
    val conversations: Int = 0,
)

/** One selected row as the PC sees it. */
data class RecentCheckItem(
    val id: String,
    val name: String,
    val cwd: String,
    /** Why it stays in the list (running session, favorite); null = can be cleaned. */
    val reason: String?,
    /** Null: not made by PocketShell, so only the list entry is up for cleaning. */
    val folder: RecentFolder?,
)

/** What a clean-up did. [undo]: records to bring back (rows whose folder stayed). */
data class RecentCleanResult(val cleaned: Int, val recycled: Int, val undo: List<String>, val undoRows: Int, val failed: List<Pair<String, String>>)

object RecentClean {
    fun parseCheck(text: String): List<RecentCheckItem> = JSONObject(text).optJSONArray("items").objects().map { o ->
        RecentCheckItem(o.getString("id"), o.optString("name", ""), o.optString("cwd", ""), o.text("reason"), o.optJSONObject("folder")?.let(::parseFolder))
    }

    fun parseFolder(f: JSONObject): RecentFolder {
        val git = f.optJSONObject("git")
        return RecentFolder(
            f.getString("path"), f.text("reason"), f.optLong("files"), f.optLong("bytes"), f.optBoolean("complete", true),
            git?.optInt("uncommitted") ?: 0, git?.optInt("unpushed") ?: 0, git?.optInt("stashes") ?: 0, git?.optBoolean("unknown") ?: false,
            f.optBoolean("repo", true), f.optInt("conversations"),
        )
    }

    fun parseResult(text: String): RecentCleanResult {
        val o = JSONObject(text)
        val cleaned = o.optJSONArray("cleaned").objects()
        val listOnly = cleaned.filterNot { it.optBoolean("folder") }
        return RecentCleanResult(
            cleaned.size, cleaned.size - listOnly.size,
            listOnly.flatMap { c -> c.optJSONArray("records")?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty() }, listOnly.size,
            o.optJSONArray("failed").objects().map { it.optString("name", "") to it.optString("error", "") },
        )
    }

    fun request(ids: List<String>, recycle: List<RecentCheckItem> = emptyList()): JSONObject {
        val folders = recycle.mapNotNull { i -> i.folder?.let { JSONObject().put("id", i.id).put("path", it.path) } }
        return JSONObject().put("ids", JSONArray(ids)).put("recycle", JSONArray(folders))
    }

    /** 최근 rows whose folder has a live session above: they stay, and cannot be selected. */
    fun blocked(s: SessionSections): Set<String> {
        val open = (s.running + s.external).map { SessionSections.dirKey(it.cwd) }.filter { it.isNotEmpty() }.toSet()
        return s.recent.filter { SessionSections.dirKey(it.cwd) in open }.map { it.id }.toSet()
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map(::getJSONObject)

    private fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).ifBlank { null }
}
