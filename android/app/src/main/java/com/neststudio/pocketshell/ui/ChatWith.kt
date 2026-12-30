package com.neststudio.pocketshell.ui

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.ChatSource
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.source
import org.json.JSONException
import java.io.IOException
import java.time.LocalDateTime

/**
 * "이것으로 챗" (DESIGN §16): a PC file, text from the terminal, the PC screen's picture or something shared from another
 * app is copied into the files of a new or recent chat, which opens with it attached. The user writes the question:
 * nothing is sent from here.
 */
object ChatWith {
    /** What goes into the chat. */
    sealed class Item {
        data class PcFiles(val paths: List<String>) : Item()
        data class Text(val text: String, val prefix: String) : Item()
        class Bytes(val name: String, val bytes: ByteArray) : Item()
        /** Files on the phone the app may read now (a share, the picker). */
        data class Phone(val uris: List<Uri>) : Item()
        /** Goes into the message field, not into a file. */
        data class Link(val url: String) : Item()
    }

    private const val RECENT = 6

    /** Not for someone else's PC: its chats are refused there. */
    fun offered(activity: AppCompatActivity): Boolean = (activity.application as PkshellApp).pairing()?.let { it.share == null } == true

    /** Asks which chat, copies [item] in and opens it; [done] runs once the chat opened or the user gave up. */
    fun start(activity: AppCompatActivity, item: Item, done: () -> Unit = {}) {
        val api = (activity.application as PkshellApp).api() ?: return done()
        activity.lifecycleScope.launch {
            val list = try {
                api.aiChats("")
            } catch (e: IOException) {
                val old = (e as? ApiException)?.code == 404
                toast(activity, if (old) activity.getString(R.string.aichat_old_host) else activity.getString(R.string.aichat_load_failed, e.message ?: ""))
                return@launch done()
            } catch (e: JSONException) {
                toast(activity, activity.getString(R.string.aichat_old_host))
                return@launch done()
            }
            if (activity.isFinishing) return@launch
            val recent = list.chats.sortedByDescending { it.updated }.take(RECENT)
            val labels = list.engines.map { activity.getString(R.string.chatwith_new, AiChatView.engineName(it)) } + recent.map { it.title }
            if (labels.isEmpty()) {
                toast(activity, activity.getString(R.string.aichat_no_engine))
                return@launch done()
            }
            var picked = false
            AlertDialog.Builder(activity)
                .setTitle(R.string.chatwith)
                .setItems(labels.toTypedArray()) { _, which ->
                    picked = true
                    put(activity, api, item, list.engines.getOrNull(which), recent.getOrNull(which - list.engines.size)?.id, done)
                }
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener { if (!picked) done() }
                .show()
        }
    }

    private fun put(activity: AppCompatActivity, api: ApiClient, item: Item, engine: String?, chatId: String?, done: () -> Unit) {
        val progress = AlertDialog.Builder(activity).setMessage(R.string.chatwith_copying).setCancelable(false).create()
        val job = activity.lifecycleScope.launch {
            var created: String? = null
            try {
                val chat = if (engine != null) api.createAiChat(engine).also { created = it.id } else api.aiChat(chatId.orEmpty())
                val files = copyIn(activity.contentResolver, api, PcPath.child(chat.folder, "files"), item)
                created = null // from here on it is the user's
                // A PC file may be one of this chat's folder: not ours to take away.
                activity.startActivity(AiChatActivity.intent(activity, chat.id, files, (item as? Item.Link)?.url, own = item !is Item.PcFiles))
            } catch (e: IOException) {
                toast(activity, activity.getString(R.string.chatwith_failed, e.message ?: e.javaClass.simpleName))
            } catch (e: SecurityException) {
                toast(activity, activity.getString(R.string.chatwith_failed, e.message.orEmpty()))
            } catch (e: JSONException) {
                toast(activity, activity.getString(R.string.aichat_old_host))
            } finally {
                progress.dismiss()
                // Nothing was put in: no empty chat stays behind.
                created?.let { id ->
                    withContext(NonCancellable) {
                        try { api.deleteAiChat(id) } catch (e: IOException) { android.util.Log.w("ChatWith", "empty chat left: $id", e) }
                    }
                }
                done()
            }
        }
        // Small files are in before the message would show: no flash.
        activity.window.decorView.postDelayed({ if (job.isActive && !activity.isFinishing && !activity.isDestroyed) progress.show() }, 400)
    }

    /** Copies [item] into the chat's files folder [dir] on the PC; returns the names as attachments ("files/a.txt"). */
    suspend fun copyIn(
        resolver: ContentResolver, api: ApiClient, dir: String, item: Item,
        /** For a file of the phone whose uri does not say it. */
        name: String? = null,
        /** Percent of a phone file sent. */
        progress: ((Int) -> Unit)? = null,
    ): List<String> = when (item) {
        is Item.PcFiles -> {
            // A file of this chat (from its folder or a card) is there already.
            val (here, others) = item.paths.partition { PcPath.parentOrTop(it).equals(dir, ignoreCase = true) }
            val copied = if (others.isEmpty()) emptyList() else {
                val r = api.fileOp("copy", others, dest = dir)
                if (r.paths.isEmpty()) throw IOException(r.errors.firstOrNull() ?: "복사하지 못했습니다")
                r.paths
            }
            (here + copied).map { PcPath.name(it) }
        }
        is Item.Text -> listOf(api.uploadUnique(dir, ChatSource.fileName(item.prefix, "txt", LocalDateTime.now()), item.text.toByteArray(Charsets.UTF_8).toRequestBody(BINARY)))
        is Item.Bytes -> listOf(api.uploadUnique(dir, item.name, item.bytes.toRequestBody(BINARY)))
        is Item.Phone -> item.uris.map { uri -> api.uploadUnique(dir, name ?: withContext(Dispatchers.IO) { displayName(resolver, uri) }, uriBody(resolver, uri, progress)) }
        is Item.Link -> emptyList()
    }.map { "files/$it" }

    private val BINARY = "application/octet-stream".toMediaType()

    /** Streamed, so a large video is never held in memory; reopened when the upload is tried again. */
    private fun uriBody(resolver: ContentResolver, uri: Uri, progress: ((Int) -> Unit)?): RequestBody = object : RequestBody() {
        override fun contentType() = BINARY
        override fun writeTo(sink: BufferedSink) {
            val input = resolver.openInputStream(uri) ?: throw IOException("파일을 열 수 없습니다")
            val size = if (progress == null) 0 else resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0
            if (progress == null || size <= 0) return input.source().use { sink.writeAll(it) }
            var sent = 0L
            var told = -1
            input.source().use { from ->
                while (true) {
                    val n = from.read(sink.buffer, 16 * 1024L)
                    if (n < 0) break
                    sink.emitCompleteSegments()
                    sent += n
                    val percent = (sent * 100 / size).toInt().coerceAtMost(100)
                    if (percent != told) { told = percent; progress(percent) }
                }
            }
        }
    }

    fun displayName(resolver: ContentResolver, uri: Uri): String {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return ChatSource.safeName(it) }
        }
        return ChatSource.safeName(uri.lastPathSegment ?: "file")
    }

    private fun toast(activity: AppCompatActivity, text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
