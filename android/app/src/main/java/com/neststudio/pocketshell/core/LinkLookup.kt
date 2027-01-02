package com.neststudio.pocketshell.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/** Asks the PC which of the files a link may mean exists. */
object LinkLookup {
    /** Folders named above a relative link that are looked in for it, and how long they may take (a dead network drive). */
    private const val MAX_NEAR = 5
    private const val NEAR_WAIT_MS = 3000L

    /**
     * [entry] null: the PC has none of them, or could not say ([error]). [file] null: relative, and no folder known.
     * [tried]: every path asked for, [file] first.
     */
    class Found(val file: LinkTarget.PcFile?, val entry: FileEntry?, val error: Exception?, val tried: List<String> = emptyList())

    /** [files]: what the link may open: one, or several to choose from. [partial]: the search stopped before its end. */
    class Located(val files: List<Found>, val partial: Boolean = false)

    /**
     * [find] in [bases]; a relative link that is not there is looked for in the folders named above it
     * ([TerminalLinks.Link.near]), then by its name below the first of [bases] ([search]: folder, name).
     * Several files of that name, or one in [bases] and one in the folder named last, are all returned.
     */
    suspend fun locate(
        link: TerminalLinks.Link, bases: List<String>, notThere: (Throwable) -> Boolean,
        search: suspend (String, String) -> Result<FileSearchResult>, list: suspend (String) -> Result<List<FileEntry>>,
    ): Located {
        val first = find(link, bases, notThere, list)
        if (!LinkTargets.needsFolder(link.url)) return Located(listOf(first))
        val base = bases.firstOrNull { it.isNotBlank() }
        val near = nearFolders(link.near, base)
        if (first.entry != null) {
            val last = near.firstOrNull()?.takeIf { link.url.none { c -> c == '\\' || c == '/' } } ?: return Located(listOf(first))
            val other = withTimeoutOrNull(NEAR_WAIT_MS) { find(link, listOf(last), notThere, list) }?.takeIf { it.entry != null }
            return Located(listOfNotNull(first, other).distinctBy { it.file!!.path.lowercase() })
        }
        if (first.error != null) return Located(listOf(first))
        val others = near.filter { n -> bases.none { PcPath.same(it, n) } }
        if (others.isNotEmpty()) withTimeoutOrNull(NEAR_WAIT_MS) { find(link, others, notThere, list) }?.takeIf { it.entry != null }?.let { return Located(listOf(it)) }
        return if (base == null) Located(listOf(first)) else below(link, base, first, notThere, search)
    }

    /** [paths] to choose from, from the last folder they share on (`…\proj\a\notes.md`): what tells them apart comes first. */
    fun labels(paths: List<String>): List<String> {
        val folders = paths.map { it.split('\\').dropLast(1) }
        val same = folders.minOfOrNull { it.size }?.let { n -> (0 until n).takeWhile { i -> folders.all { it[i].equals(folders[0][i], ignoreCase = true) } }.size } ?: 0
        return if (paths.size < 2 || same < 2) paths else paths.map { "…\\" + it.split('\\').drop(same - 1).joinToString("\\") }
    }

    private suspend fun below(
        link: TerminalLinks.Link, base: String, missing: Found, notThere: (Throwable) -> Boolean,
        search: suspend (String, String) -> Result<FileSearchResult>,
    ): Located {
        // What the link says below an unknown folder: `..\docs\a.md:3` → `docs\a.md`.
        val ends = LinkTargets.readings(link, "X:\\").filter { it.path.startsWith("X:\\") }.map { it.path.substring(2) }
        val own = LinkTargets.classify(link.url, "X:\\") as? LinkTarget.PcFile ?: return Located(listOf(missing))
        val name = PcPath.name(own.path)
        fun matching(r: FileSearchResult) =
            ends.firstNotNullOfOrNull { end -> r.hits.filter { "\\${it.name}".endsWith(end, ignoreCase = true) }.ifEmpty { null } }.orEmpty()
        fun failed(r: Result<FileSearchResult>) = r.exceptionOrNull()?.let { e ->
            if (e is CancellationException) throw e
            // An older PC app has no search.
            Located(listOf(if (notThere(e)) missing else Found(missing.file, null, e as? Exception, missing.tried)))
        }
        var found = search(base, name).let { r -> failed(r)?.let { return it }; r.getOrThrow() }
        // Full of names that only contain this one (`a.md`): a wildcard is matched against the whole name.
        if (found.more && name.length > 1) found = search(base, name.dropLast(1) + "?").let { r -> failed(r)?.let { return it }; r.getOrThrow() }
        val partial = found.more || found.timedOut
        val hits = matching(found).map { h ->
            Found(LinkTarget.PcFile(PcPath.child(base, h.name), own.line), h.copy(name = PcPath.name(h.name)), null)
        }
        return Located(hits.ifEmpty { listOf(missing) }, partial)
    }

    /**
     * The folders [near] names, in order: a file's own folder, a folder itself. Relative ones are in [base]. Another
     * machine's share is left out: text on the screen must not make the PC sign in there without a tap on that path.
     */
    internal fun nearFolders(near: List<String>, base: String?): List<String> = near.asSequence()
        .mapNotNull { (LinkTargets.classify(it, base) as? LinkTarget.PcFile)?.path }
        .map { if (PathLinks.finished(it)) PcPath.parentOrTop(it) else it }
        .filter { it.isNotEmpty() && (!it.startsWith("\\\\") || base != null && LinkTargets.sameShare(it, base)) }
        .distinctBy { it.trimEnd('\\').lowercase() }.take(MAX_NEAR).toList()

    /**
     * The longest path [link] may mean that exists; else, when the text before the tapped line is a path of its own
     * ([TerminalLinks.Link.apart]), what that line says alone. [list]: a folder's entries; failing with a 404 means it is not there.
     */
    suspend fun find(
        link: TerminalLinks.Link, bases: List<String>, notThere: (Throwable) -> Boolean, list: suspend (String) -> Result<List<FileEntry>>,
    ): Found = coroutineScope {
        val lists = HashMap<String, Deferred<Result<List<FileEntry>>>>()
        fun listed(path: String) = folderOf(path).let { f -> lists.getOrPut(f.lowercase()) { async { list(f) } } }
        val tried = LinkedHashSet<String>()
        var error: Exception? = null

        suspend fun entry(path: String): FileEntry? {
            val r = listed(path).await()
            r.exceptionOrNull()?.let { e -> if (e is CancellationException) throw e; if (error == null && !notThere(e)) error = e as? Exception }
            val name = PcPath.name(path)
            return if (LinkTargets.isRoot(path)) { if (r.isSuccess) FileEntry(name, true, 0, "") else null }
                else r.getOrNull()?.firstOrNull { it.name.equals(name, ignoreCase = true) }
        }

        suspend fun look(l: TerminalLinks.Link, depth: Int): Pair<LinkTarget.PcFile, FileEntry>? {
            for (base in bases) {
                val files = LinkTargets.readings(l, base)
                (LinkTargets.classify(l.url, base) as? LinkTarget.PcFile)?.let { tried += it.path }
                files.forEach { listed(it.path) }
                for (f in files) { tried += f.path; entry(f.path)?.let { return f to it } }
            }
            if (depth < 2) for (a in l.apart()) {
                if (bases.any { b -> LinkTargets.readings(a.before, b).any { entry(it.path) != null } }) look(a.link, depth + 1)?.let { return it }
            }
            return null
        }

        val hit = look(link, 0)
        lists.values.forEach { it.cancel() }
        if (hit != null) Found(hit.first, hit.second, null)
        else Found(bases.firstNotNullOfOrNull { LinkTargets.classify(link.url, it) as? LinkTarget.PcFile }, null, error, tried.toList())
    }

    /** The folder whose list tells whether [path] exists (a drive or network share: its own). */
    private fun folderOf(path: String) = if (LinkTargets.isRoot(path)) path else PcPath.parentOrTop(path)
}
