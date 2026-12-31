package com.neststudio.pocketshell.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AudioFiles
import com.neststudio.pocketshell.core.ExternalDocs
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.net.ApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * A PC document opened in an app on the phone (Collabora, ONLYOFFICE, MS Office, Polaris…): downloaded into
 * cache/open/<version>/<name>, then ACTION_VIEW with a read grant. View only: edits made there stay on the phone.
 * [download] also feeds the app's own document viewer.
 */
object ExternalOpen {
    /** Must match file_paths.xml. */
    private const val DIR = "open"
    private const val PROGRESS_TICK_MS = 200L
    private const val SHOW_PROGRESS_AFTER_MS = 300L
    private const val OTHER = "application/octet-stream"
    private const val STORE_QUERY = "Collabora Office"
    private const val STORE_QUERY_MUSIC = "VLC"

    fun open(activity: AppCompatActivity, api: ApiClient, path: String, name: String, size: Long, modified: String) {
        val known = ExternalDocs.mime(name) ?: AudioFiles.mime(name)
        // Another type: which apps take it is not visible beforehand (the manifest's <queries> name documents and music).
        val mime = known ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(FilePreview.extension(name)) ?: OTHER
        if (known != null && !canOpen(activity, mime)) return noApp(activity, mime)
        download(activity, api, path, name, size, modified, R.string.files_open_external) { launch(activity, it, mime) }
    }

    /** A copy already on the phone, in another app. */
    fun openFile(activity: AppCompatActivity, file: File) {
        val mime = ExternalDocs.mime(file.name) ?: "application/octet-stream"
        if (canOpen(activity, mime)) launch(activity, file, mime) else noApp(activity, mime)
    }

    /** The PC file as a cached copy (downloaded unless this version is there already), then [ready] with it. */
    fun download(
        activity: AppCompatActivity, api: ApiClient, path: String, name: String, size: Long, modified: String,
        @StringRes title: Int, ready: (File) -> Unit,
    ) {
        val root = File(activity.cacheDir, DIR)
        val dir = File(root, ExternalDocs.cacheKey(path, size, modified))
        val file = File(dir, ExternalDocs.safeName(name))
        if (file.isFile && (size < 0 || file.length() == size)) {
            dir.setLastModified(System.currentTimeMillis())
            return ready(file)
        }
        val progress = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(activity.getString(R.string.files_downloading, name))
            .setCancelable(false)
            .setNegativeButton(R.string.cancel, null)
            .create()
        val part = File(dir, file.name + ".part")
        val job = activity.lifecycleScope.launch {
            var lastDraw = 0L
            try {
                withContext(Dispatchers.IO) {
                    clean(root)
                    dir.mkdirs()
                    part.outputStream().use { out ->
                        api.download(path, out) { bytes, total ->
                            val now = SystemClock.uptimeMillis()
                            if (now - lastDraw >= PROGRESS_TICK_MS || bytes == total) {
                                lastDraw = now
                                val text = name + "\n" + FilePreview.progressText(bytes, total)
                                activity.runOnUiThread { if (progress.isShowing) progress.setMessage(text) }
                            }
                        }
                    }
                    if (!part.renameTo(file)) throw IOException("캐시에 저장하지 못했습니다")
                }
                progress.dismiss()
                if (!activity.isFinishing) ready(file)
            } catch (e: IOException) {
                progress.dismiss()
                fail(activity, "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                part.delete() // failed or cancelled: no half-written copy is left
            }
        }
        progress.setOnShowListener {
            progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                job.cancel()
                progress.dismiss()
                Toast.makeText(activity, R.string.files_download_cancelled_one, Toast.LENGTH_SHORT).show()
            }
        }
        // Small files open before the dialog would show: no flash.
        activity.window.decorView.postDelayed({ if (job.isActive && !activity.isFinishing) progress.show() }, SHOW_PROGRESS_AFTER_MS)
    }

    private fun viewIntent(uri: Uri, mime: String) =
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** An app takes [mime] (the manifest's <queries> makes them visible). */
    private fun canOpen(activity: AppCompatActivity, mime: String): Boolean {
        val probe = Uri.parse("content://${activity.packageName}.fileprovider/$DIR/x")
        return activity.packageManager.queryIntentActivities(viewIntent(probe, mime), 0).isNotEmpty()
    }

    /** The default app, or the system's app picker when there is none. */
    private fun launch(activity: AppCompatActivity, file: File, mime: String) {
        val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", file)
        try {
            activity.startActivity(viewIntent(uri, mime))
        } catch (e: ActivityNotFoundException) {
            noApp(activity, mime)
        }
    }

    private fun noApp(activity: AppCompatActivity, mime: String) {
        val music = mime.startsWith("audio/")
        if (activity.isFinishing) return
        if (!music && !ExternalDocs.isDocument(mime)) {
            AlertDialog.Builder(activity).setTitle(R.string.files_open_external).setMessage(R.string.files_no_app_other).setPositiveButton(R.string.confirm, null).show()
            return
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.files_open_external)
            .setMessage(if (music) R.string.files_no_app_music else R.string.files_no_app)
            .setPositiveButton(R.string.files_no_app_store) { _, _ -> openStore(activity, if (music) STORE_QUERY_MUSIC else STORE_QUERY) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openStore(activity: AppCompatActivity, query: String) {
        val q = Uri.encode(query)
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=$q&c=apps")))
        } catch (e: ActivityNotFoundException) {
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/search?q=$q&c=apps"))) }
        }
    }

    /** Cached versions unused for a week, then the oldest over the size cap, are deleted. */
    private fun clean(root: File) {
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        val items = dirs.map { d -> ExternalDocs.Cached(d.name, d.walkTopDown().filter { it.isFile }.sumOf { it.length() }, d.lastModified()) }
        val drop = ExternalDocs.evict(items, System.currentTimeMillis())
        dirs.filter { it.name in drop }.forEach { it.deleteRecursively() }
    }

    private fun fail(activity: AppCompatActivity, reason: String) {
        if (activity.isFinishing) return
        AlertDialog.Builder(activity)
            .setTitle(R.string.files_download_failed)
            .setMessage(activity.getString(R.string.retry_connect_hint) + ErrorText.cause(activity, reason))
            .setPositiveButton(R.string.confirm, null)
            .show()
    }
}
