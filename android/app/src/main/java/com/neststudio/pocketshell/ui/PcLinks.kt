package com.neststudio.pocketshell.ui

import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.LinkHistory
import com.neststudio.pocketshell.core.LinkTarget
import com.neststudio.pocketshell.core.LinkTargets
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.launch
import java.io.IOException

/** Opening a link from terminal text or a chat answer (0.2.202+): PC files in the app's viewer, web files too, pages in the 로컬창. */
object PcLinks {
    private const val TAG = "PcLinks"

    /** A tap on [link]: a relative file path is resolved against [cwd] (the session's or chat's folder). */
    fun open(activity: AppCompatActivity, api: ApiClient?, link: String, cwd: String?) {
        when (val t = LinkTargets.classify(link, cwd)) {
            is LinkTarget.PcFile -> if (api != null) openPcFile(activity, api, t.path, t.line)
            is LinkTarget.WebFile -> openWebFile(activity, t.url, t.name)
            is LinkTarget.Web -> openLocal(activity, t.url)
            null -> {}
        }
    }

    /** A PC file in its viewer (a folder: the file browser); a short message when the PC has no such file. */
    fun openPcFile(activity: AppCompatActivity, api: ApiClient, path: String, line: Int? = null) {
        val folder = PcPath.parentOrTop(path)
        val name = PcPath.name(path)
        activity.lifecycleScope.launch {
            val entry = try {
                if (folder.isEmpty()) null else api.listFiles(folder).entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
            } catch (e: IOException) {
                Log.w(TAG, "link file", e)
                null
            } catch (e: org.json.JSONException) {
                null
            }
            when {
                entry == null -> Toast.makeText(activity, activity.getString(R.string.term_link_no_file, path), Toast.LENGTH_LONG).show()
                entry.dir -> activity.startActivity(FileBrowserActivity.intent(activity, path, entry.name))
                else -> FileViewerActivity.open(activity, PcPath.child(folder, entry.name), entry.name, entry.size, line ?: 0, entry.modified)
            }
        }
    }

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
