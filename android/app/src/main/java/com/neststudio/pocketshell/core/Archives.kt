package com.neststudio.pocketshell.core

import org.json.JSONArray
import org.json.JSONObject

/** `GET /api/archive` (DESIGN §18): what this PC can make ("zip", "7z", "tar.gz") and extract (file endings). */
data class ArchiveSupport(val create: List<String>, val extract: List<String>) {
    fun canExtract(name: String): Boolean = extract.any { name.length > it.length && name.endsWith(it, ignoreCase = true) }

    companion object {
        fun parse(text: String): ArchiveSupport {
            val o = JSONObject(text)
            return ArchiveSupport(o.optJSONArray("create").strings(), o.optJSONArray("extract").strings())
        }
    }
}

/**
 * `GET /api/archive/list`: counts of everything and the first entries (names with "/"). [partial]: reading took too long,
 * the counts are of a part. [problem]: why the PC will not extract it.
 */
data class ArchiveContents(
    val files: Int, val folders: Int, val size: Long, val packedSize: Long, val entries: List<FileEntry>,
    val more: Boolean, val partial: Boolean, val problem: String?,
) {
    companion object {
        fun parse(text: String): ArchiveContents {
            val o = JSONObject(text)
            val arr = o.optJSONArray("entries") ?: JSONArray()
            val entries = (0 until arr.length()).map { i ->
                val e = arr.getJSONObject(i)
                FileEntry(e.optString("name"), e.optBoolean("dir"), e.optLong("size"), "")
            }
            return ArchiveContents(
                o.optInt("files"), o.optInt("folders"), o.optLong("size"), o.optLong("packedSize"), entries,
                o.optBoolean("more"), o.optBoolean("partial"), o.text("problem"),
            )
        }
    }
}

/** One compression or extraction on the PC (`GET /api/archive/jobs`). It goes on without the phone. */
data class ArchiveJob(
    val id: String, val compress: Boolean, val name: String, val dir: String, val state: String, val phase: String,
    val done: Long, val total: Long, val items: Int, val result: String?, val error: String?, val notes: List<String>, val noteCount: Int,
) {
    val isOver: Boolean get() = state == DONE || state == FAILED || state == CANCELLED

    /** 0..1000, or null while there is nothing to measure (waiting, looking at the files, putting the result in place). */
    val permille: Int? get() = if (state == RUNNING && phase == WORKING && total > 0) (done * 1000.0 / total).toInt().coerceIn(0, 1000) else null

    companion object {
        const val QUEUED = "queued"
        const val RUNNING = "running"
        const val DONE = "done"
        const val FAILED = "failed"
        const val CANCELLED = "cancelled"
        const val WORKING = "working"

        fun parse(o: JSONObject): ArchiveJob = ArchiveJob(
            o.getString("id"), o.optString("kind") == "compress", o.optString("name"), o.optString("dir"), o.optString("state"), o.optString("phase"),
            o.optLong("done"), o.optLong("total"), o.optInt("items"), o.text("result"), o.text("error"), o.optJSONArray("notes").strings(), o.optInt("noteCount"),
        )

        fun parseList(text: String): List<ArchiveJob> {
            val arr = JSONObject(text).optJSONArray("jobs") ?: return emptyList()
            return (0 until arr.length()).map { parse(arr.getJSONObject(it)) }
        }
    }
}

object ArchiveNames {
    /** The name offered for a new archive: the one item's (a file without its ending), or the folder the items are in. */
    fun suggest(dir: String, names: List<String>, single: FileEntry?): String {
        val name = when {
            names.size != 1 -> PcPath.name(dir)
            single?.dir == true -> single.name
            else -> names[0].substringAfterLast('\\').let { n -> n.substringBeforeLast('.', "").ifBlank { n } }
        }
        return name.trimEnd(' ', '.', ':').ifBlank { "압축" }
    }
}

private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

private fun JSONObject.text(key: String): String? = if (isNull(key)) null else optString(key).ifBlank { null }
