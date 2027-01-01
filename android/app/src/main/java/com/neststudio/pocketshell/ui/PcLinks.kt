package com.neststudio.pocketshell.ui

import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.BatchFiles
import com.neststudio.pocketshell.core.FileCategory
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FileKinds
import com.neststudio.pocketshell.core.LinkHistory
import com.neststudio.pocketshell.core.LinkTarget
import com.neststudio.pocketshell.core.LinkTargets
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.TerminalLinks
import com.neststudio.pocketshell.core.TerminalLinks.Link
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Opening a link from terminal text or a chat answer (0.2.202+): PC files in the app's viewer, web files too, pages in the 로컬창. */
object PcLinks {
    private const val MENU_WAIT_MS = 1500L
    private const val TAG = "PcLinks"

    /** The link being looked up on the PC: a newer tap takes its place (a dead network drive can answer very late). */
    private var looking: Job? = null

    /**
     * A tap on [link], or with [ask] a long press (열기 / 복사). A relative file path is looked for in [folders] (the
     * session's or chat's folder), asked only then.
     */
    fun open(activity: AppCompatActivity, api: ApiClient?, link: Link, ask: Boolean = false, folders: suspend () -> List<String> = { emptyList() }) {
        if (TerminalLinks.isWeb(link.url)) {
            if (ask) WebLinks.menu(activity, link.url) { openWeb(activity, it) } else openWeb(activity, link.url)
            return
        }
        if (api == null) return
        looking?.cancel()
        looking = activity.lifecycleScope.launch {
            // The menu does not wait long for the PC: the path as it reads will do.
            val found = if (ask) withTimeoutOrNull(MENU_WAIT_MS) { find(api, link, folders) } else find(api, link, folders)
            if (activity.isFinishing) return@launch
            when {
                ask -> WebLinks.menu(activity, found?.file?.path ?: link.url) {
                    if (found?.entry != null) activity.lifecycleScope.launch { show(activity, api, found, view = true) } else open(activity, api, link, folders = folders)
                }
                found?.file == null -> Toast.makeText(activity, R.string.files_no_folder, Toast.LENGTH_LONG).show()
                found.entry != null -> show(activity, api, found)
                found.error != null -> Toast.makeText(activity, ErrorText.of(activity, R.string.term_link_failed, found.error), Toast.LENGTH_LONG).show()
                else -> missing(activity, found.file.path)
            }
        }
    }

    /** The folder the session is in now (the shell may have cd'd), or null. */
    suspend fun sessionFolder(api: ApiClient, id: String): String? = try {
        api.session(id).cwd.ifBlank { null }
    } catch (e: IOException) {
        Log.w(TAG, "session cwd", e)
        null
    } catch (e: org.json.JSONException) {
        null
    }

    private fun openWeb(activity: AppCompatActivity, url: String) {
        when (val t = LinkTargets.classify(url, null)) {
            is LinkTarget.WebFile -> openWebFile(activity, t.url, t.name)
            else -> openLocal(activity, url)
        }
    }

    /** [entry] null: the PC has no such file, or could not say ([error]). [file] null: relative, and no folder known. */
    private class Found(val file: LinkTarget.PcFile?, val entry: FileEntry?, val error: Exception?)

    /** Of everything [link] may mean, the longest path the PC has; else the likeliest one, without an entry. */
    private suspend fun find(api: ApiClient, link: Link, folders: suspend () -> List<String>): Found = coroutineScope {
        val bases = if (LinkTargets.needsFolder(link.url)) folders() else listOf("")
        var first: LinkTarget.PcFile? = null
        var error: Exception? = null
        val lists = HashMap<String, Deferred<Result<List<FileEntry>>>>()
        for (base in bases) {
            val files = LinkTargets.readings(link, base)
            if (first == null) first = LinkTargets.classify(link.url, base) as? LinkTarget.PcFile
            for (f in files) lists.getOrPut(folderOf(f.path).lowercase()) { async { list(api, folderOf(f.path)) } }
            for (f in files) {
                val r = lists.getValue(folderOf(f.path).lowercase()).await()
                r.exceptionOrNull()?.let { e -> if (f == first) error = (e as? Exception)?.takeIf { (it as? ApiException)?.code != 404 } }
                val name = PcPath.name(f.path)
                val entry = if (LinkTargets.isRoot(f.path)) { if (r.isSuccess) FileEntry(name, true, 0, "") else null }
                    else r.getOrNull()?.firstOrNull { it.name.equals(name, ignoreCase = true) }
                if (entry != null) return@coroutineScope Found(f, entry, null).also { lists.values.forEach { it.cancel() } }
            }
        }
        Found(first, null, error)
    }

    /** The folder whose list tells whether [path] exists (a drive or network share: its own). */
    private fun folderOf(path: String) = if (LinkTargets.isRoot(path)) path else PcPath.parentOrTop(path)

    private suspend fun list(api: ApiClient, folder: String): Result<List<FileEntry>> = try {
        Result.success(api.listFiles(folder).entries)
    } catch (e: IOException) {
        Log.w(TAG, "link file", e)
        Result.failure(e)
    } catch (e: org.json.JSONException) {
        Result.failure(e)
    }

    /** [view]: 열기 was chosen from the long-press menu; a plain tap on a .bat / .cmd path asks what to do with it. */
    private suspend fun show(activity: AppCompatActivity, api: ApiClient, found: Found, view: Boolean = false) {
        val path = found.file!!.path
        val entry = found.entry!!
        if (!view && !entry.dir && BatchFiles.isBatch(entry.name)) batchMenu(activity, api, found)
        else if (entry.dir) activity.startActivity(FileBrowserActivity.intent(activity, path, entry.name))
        else if (FileKinds.category(entry) == FileCategory.ARCHIVE && opensArchive(api, entry.name)) {
            if (!activity.isFinishing) activity.startActivity(ArchiveActivity.linkIntent(activity, PcPath.child(PcPath.parentOrTop(path), entry.name), entry.size, entry.modified))
        } else openFile(activity, found)
    }

    private fun pathOf(found: Found) = PcPath.child(PcPath.parentOrTop(found.file!!.path), found.entry!!.name)

    private fun openFile(activity: AppCompatActivity, found: Found) {
        val entry = found.entry!!
        FileViewerActivity.open(activity, pathOf(found), entry.name, entry.size, found.file!!.line ?: 0, entry.modified)
    }

    /**
     * A .bat / .cmd path in a text that others may have written: nothing runs from the tap. The whole path is shown
     * (never cut off) and choosing 실행 is the confirmation.
     */
    private fun batchMenu(activity: AppCompatActivity, api: ApiClient, found: Found) {
        if (activity.isFinishing) return
        val path = pathOf(found)
        val actions = BatchFiles.linkActions(guest = !BatchRunner.offered(activity))
        val labels = actions.map {
            activity.getString(when (it) {
                BatchFiles.LinkAction.RUN -> R.string.batch_run_new
                BatchFiles.LinkAction.COPY -> R.string.link_copy
                BatchFiles.LinkAction.VIEW -> R.string.files_view_content
            })
        }
        val d = activity.resources.displayMetrics.density
        val title = TextView(activity).apply {
            text = path
            textSize = 16f
            setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
            setPadding((d * 24).toInt(), (d * 20).toInt(), (d * 24).toInt(), (d * 8).toInt())
        }
        AlertDialog.Builder(activity)
            .setCustomTitle(title)
            .setItems(labels.toTypedArray()) { _, which ->
                when (actions[which]) {
                    BatchFiles.LinkAction.RUN -> BatchRunner.run(activity, api, path)
                    BatchFiles.LinkAction.COPY -> WebLinks.copy(activity, path)
                    BatchFiles.LinkAction.VIEW -> openFile(activity, found)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** False on an older PC, for a kind it does not read, and when it does not answer: the viewer offers 다른 앱으로 열기. */
    private suspend fun opensArchive(api: ApiClient, name: String): Boolean = try {
        api.archiveSupport()?.canExtract(name) == true
    } catch (e: IOException) {
        false
    } catch (e: org.json.JSONException) {
        false
    }

    private fun missing(activity: AppCompatActivity, path: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.term_link_no_file)
            .setMessage(path)
            .setPositiveButton(R.string.confirm, null)
            .setNeutralButton(R.string.link_copy) { _, _ -> WebLinks.copy(activity, path) }
            .show()
    }

    /** A PC file in its viewer (a folder: the file browser); a message when the PC has no such file. */
    fun openPcFile(activity: AppCompatActivity, api: ApiClient, path: String) = open(activity, api, Link(0, 0, path))

    /** An image / document web address in the app's viewer (fetched through the PC). */
    fun openWebFile(activity: AppCompatActivity, url: String, name: String) {
        val prefs = UiPrefs(activity)
        prefs.linkHistory = LinkHistory.add(prefs.linkHistory, url)
        activity.startActivity(FileViewerActivity.webIntent(activity, url, name))
    }

    /** A web page in the 로컬창 (through the PC), put at the top of the address history. */
    fun openLocal(activity: AppCompatActivity, url: String) {
        val prefs = UiPrefs(activity)
        prefs.linkHistory = LinkHistory.add(prefs.linkHistory, url)
        activity.startActivity(WebActivity.intent(activity, url))
    }
}
