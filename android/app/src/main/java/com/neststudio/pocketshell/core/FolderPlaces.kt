package com.neststudio.pocketshell.core

/**
 * Where the file browser was left, per session (and per PC for the whole-PC browser), as stored in the app's settings:
 * one line of text per key.
 */
object FolderPlaces {
    /** [root] = top folder of that browser, [top] = first shown entry ([index] in the list, [offset] px), [at] = when. */
    data class Place(val path: String, val root: String, val top: String = "", val index: Int = 0, val offset: Int = 0, val at: Long = 0)

    const val MAX = 200

    fun encode(p: Place): String = listOf(p.at, p.index, p.offset, p.path, p.root, p.top).joinToString("\t")

    fun decode(s: String?): Place? {
        val f = s?.split('\t') ?: return null
        if (f.size != 6) return null
        return Place(f[3], f[4], f[5], f[1].toIntOrNull() ?: return null, f[2].toIntOrNull() ?: return null, f[0].toLongOrNull() ?: return null)
    }

    /**
     * The top folder for showing [saved] of a session whose folder is now [cwd]: that folder when the place is inside
     * it, else the one it was browsed under (the shell moved since). Null = the place cannot be shown: start at [cwd].
     */
    fun rootFor(saved: Place, cwd: String): String? = when {
        PcPath.inside(saved.path, cwd) -> cwd
        PcPath.inside(saved.path, saved.root) -> saved.root
        else -> null
    }

    /** Keys to forget: the longest unused ones over [MAX]. */
    fun excess(all: Map<String, Place?>, max: Int = MAX): List<String> =
        all.entries.sortedByDescending { it.value?.at ?: 0 }.drop(max).map { it.key }
}
