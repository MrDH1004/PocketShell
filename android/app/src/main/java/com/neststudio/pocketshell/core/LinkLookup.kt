package com.neststudio.pocketshell.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Asks the PC which of the files a link may mean exists. */
object LinkLookup {
    /**
     * [entry] null: the PC has none of them, or could not say ([error]). [file] null: relative, and no folder known.
     * [tried]: every path asked for, [file] first.
     */
    class Found(val file: LinkTarget.PcFile?, val entry: FileEntry?, val error: Exception?, val tried: List<String> = emptyList())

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
