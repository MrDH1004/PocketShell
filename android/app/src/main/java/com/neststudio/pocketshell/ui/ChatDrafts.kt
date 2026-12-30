package com.neststudio.pocketshell.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.DraftFile
import com.neststudio.pocketshell.core.DraftRules
import com.neststudio.pocketshell.core.DraftState
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.Outgoing
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.PreviewKind
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * The unsent question of one chat: its text and attachments. Files go up to the PC at once, the question only after
 * 보내기 ([send]). Not tied to the screen: uploads go on when it is left, and everything is there again when the user
 * comes back, also after Android ended the app ([dir] keeps it; null: a question being edited, forgotten with the
 * screen). Used on the main thread only.
 */
class ChatDraft internal constructor(private val app: PkshellApp, private val pcId: String, private val chatId: String, private val dir: File?) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val oneByOne = Mutex()
    private val jobs = HashMap<String, Job>()
    private var folder: String? = null

    var text: String = ""
    var files: List<DraftFile> = emptyList()
        private set
    /** Percent uploaded, by file id. */
    val progress = HashMap<String, Int>()
    /** 보내기 was pressed during the upload: the question goes out once all files are up, unless it is changed before. */
    var waiting = false
        private set
    /** The question that left the message field and is not on the PC yet; [files] still has its files. */
    var outgoing: Outgoing? = null
        private set
    var delivery = Delivery.SENDING
        private set
    /** [outgoing] is being sent, or may be on the PC already: too late to take it or a file of it back. */
    private val locked: Boolean get() = outgoing?.let { delivery == Delivery.SENDING || it.unsure } == true
    /** [cancel] does something. */
    val cancellable: Boolean get() = waiting || (outgoing != null && !locked)
    /** The files of the question being written, without those of [outgoing]. */
    val open: List<DraftFile> get() = files.filterNot { it.id in outgoing?.ids.orEmpty() }
    /** The screen showing it, told on every change. */
    var onChange: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null
    var onSent: (() -> Unit)? = null
    private var deliverJob: Job? = null

    enum class Delivery { SENDING, BUSY, OFFLINE }

    init {
        if (dir != null) {
            val s = File(dir, STATE).takeIf { it.isFile }?.let { DraftState.parse(it.readText()) } ?: DraftState()
            text = s.text
            files = s.files
            outgoing = s.outgoing
            files.filter { !it.ready && !it.failed }.forEach(::start) // the app ended in the middle of it
            advance()
        }
    }

    private val api: ApiClient? get() = app.store.get(pcId)?.let(app::apiFor)

    /** Files of this phone, uploaded at once; [camera]: the app's own picture, taken over. */
    suspend fun addPhone(uris: List<Uri>, camera: Boolean = false) {
        val resolver = app.contentResolver
        val new = withContext(Dispatchers.IO) {
            uris.map { uri ->
                val name = ChatWith.displayName(resolver, uri)
                val image = camera || FilePreview.kind(name, 0) == PreviewKind.IMAGE || resolver.getType(uri)?.startsWith("image/") == true
                DraftFile(newId(), name, local = uri.toString(), image = image)
            }
        }
        add(new)
    }

    /** Files on the PC: copied into the chat folder. */
    fun addPc(paths: List<String>) = add(paths.map { DraftFile(newId(), PcPath.name(it), pc = it, image = FilePreview.kind(PcPath.name(it), 0) == PreviewKind.IMAGE) })

    /** Files that are in the chat folder already ("이것으로 챗", a question being edited); [own]: see [DraftFile]. */
    fun addReady(paths: List<String>, own: Boolean = false) = add(
        paths.filter { p -> files.none { it.path == p } }
            .map { DraftFile(newId(), it.substringAfterLast('/'), path = it, image = FilePreview.kind(it.substringAfterLast('/'), 0) == PreviewKind.IMAGE, own = own) },
    )

    private fun add(new: List<DraftFile>) {
        if (new.isEmpty()) return
        waiting = false
        files = files + new
        changed()
        new.filter { !it.ready }.forEach(::start)
    }

    /** The user typed: a question that waits for its uploads does not go out half written. */
    fun type(now: String) {
        if (now == text) return
        text = now
        if (waiting) {
            waiting = false
            onChange?.invoke()
        }
    }

    /** 보내기: the question goes out as soon as its files are up, once. */
    fun send() {
        waiting = true
        changed()
    }

    /** The question is not sent after all and is in the message field again. */
    fun cancel() {
        waiting = false
        if (outgoing != null && !locked) giveBack() else changed()
    }

    fun removable(id: String): Boolean = !locked || id !in outgoing?.ids.orEmpty()

    fun remove(id: String) {
        val f = files.firstOrNull { it.id == id } ?: return
        if (!removable(id)) return
        outgoing = outgoing?.let { it.copy(ids = it.ids - id) }
        waiting = false
        // A copy on the PC goes on without us: its job takes the file away again.
        if (f.pc == null) jobs.remove(id)?.cancel()
        progress -= id
        forget(f)
        if (f.own && f.path != null) scope.launch { recycle(f.path) }
        files = files.filterNot { it.id == id }
        if (outgoing?.ids?.isEmpty() == true) giveBack() else changed()
    }

    fun retry(id: String) {
        val f = files.firstOrNull { it.id == id && it.failed } ?: return
        update(id) { it.copy(failed = false) }
        start(f)
    }

    fun save() {
        val d = dir ?: return
        try {
            if (text.isBlank() && files.isEmpty()) {
                d.deleteRecursively()
                return
            }
            d.mkdirs()
            val tmp = File(d, "$STATE.tmp")
            tmp.writeText(DraftState(text, files, outgoing, pcId, chatId).toJson())
            if (!tmp.renameTo(File(d, STATE))) throw IOException("rename failed")
        } catch (e: IOException) {
            Log.w(TAG, "draft of $chatId not saved", e)
        }
    }

    /** The chat is gone, or the edit was given up: uploads stop. */
    fun discard() {
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        deliverJob?.cancel()
        outgoing = null
        files.forEach(::forget)
        files = emptyList()
        text = ""
        waiting = false
        save()
    }

    private fun changed() {
        save()
        onChange?.invoke()
        advance()
    }

    /** Sends what is due: the question of a 보내기 once its files are up, or one that did not reach the PC yet. */
    private fun advance() {
        if (dir == null) return // the screen sends an edited question
        if (outgoing == null && DraftRules.due(waiting, files)) {
            outgoing = Outgoing(newId(), text.trim(), files.map { it.id }.toSet())
            delivery = Delivery.SENDING
            text = ""
            waiting = false
            return changed()
        }
        if (outgoing != null && deliverJob?.isActive != true) deliverJob = scope.launch { deliver() }
    }

    /** The screen is back: no waiting for the next try. */
    fun retryNow() {
        if (outgoing != null && delivery == Delivery.OFFLINE) {
            deliverJob?.cancel()
            deliverJob = null
        }
        advance()
    }

    private fun update(id: String, change: (DraftFile) -> DraftFile) {
        files = files.map { if (it.id == id) change(it) else it }
        changed()
    }

    /** The phone's own copy of a picture; anything else stays where it is. */
    private fun forget(f: DraftFile) {
        val d = dir ?: File(app.cacheDir, TEMP)
        f.local?.let(Uri::parse)?.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf { it.parentFile == d }?.delete()
    }

    private fun start(f: DraftFile) {
        jobs[f.id] = scope.launch {
            try {
                val local = keep(f)
                oneByOne.withLock {
                    if (files.none { it.id == f.id }) return@launch // removed while it waited
                    val a = api ?: throw IOException(app.getString(R.string.aichat_upload_no_pc))
                    val to = PcPath.child(folder ?: a.aiChat(chatId).folder.also { folder = it }, "files")
                    val item = if (f.pc != null) ChatWith.Item.PcFiles(listOf(f.pc)) else ChatWith.Item.Phone(listOf(Uri.parse(local)))
                    val path = overDrops {
                        ChatWith.copyIn(app.contentResolver, a, to, item, f.name) { percent ->
                            scope.launch {
                                if (jobs.containsKey(f.id) && progress[f.id] != percent) {
                                    progress[f.id] = percent
                                    onChange?.invoke()
                                }
                            }
                        }.first()
                    }
                    jobs -= f.id
                    progress -= f.id
                    // A file picked from this very folder was there before.
                    val own = f.pc == null || !PcPath.parentOrTop(f.pc).equals(to, ignoreCase = true)
                    if (files.none { it.id == f.id }) {
                        if (own) recycle(path)
                    } else update(f.id) { it.copy(path = path, own = own) }
                }
            } catch (e: IOException) {
                failed(f.id, e)
            } catch (e: SecurityException) {
                failed(f.id, e)
            } catch (e: JSONException) {
                failed(f.id, e)
            }
        }
    }

    private fun failed(id: String, e: Exception) {
        Log.w(TAG, "attachment not uploaded", e)
        jobs -= id
        progress -= id
        if (files.none { it.id == id }) return
        waiting = false // not without this file
        update(id) { it.copy(failed = true) }
        onError?.invoke(app.getString(R.string.aichat_upload_failed, e.message ?: e.javaClass.simpleName))
    }

    /** A removed attachment leaves the chat folder too (to the Recycle Bin), so the AI does not come across it. */
    private suspend fun recycle(path: String) {
        try {
            val a = api ?: return
            val base = folder ?: a.aiChat(chatId).folder.also { folder = it }
            a.fileOp("delete", listOf(PcPath.child(base, path.replace('/', '\\'))))
        } catch (e: IOException) {
            Log.w(TAG, "removed attachment left on the PC", e)
        } catch (e: JSONException) {
            Log.w(TAG, "removed attachment left on the PC", e)
        }
    }

    /**
     * A picture is copied into the draft first: the picker's permission ends with the app, and the preview, a retry and
     * an upload after a restart need it. Other files are read where they are. Returns the uri to upload.
     */
    private suspend fun keep(f: DraftFile): String? {
        val local = f.local ?: return null
        val d = dir ?: File(app.cacheDir, TEMP)
        val from = Uri.parse(local)
        if (!f.image || (from.scheme == "file" && File(from.path.orEmpty()).parentFile == d)) return local
        val to = File(d, f.id)
        withContext(Dispatchers.IO) {
            d.mkdirs()
            val part = File(d, f.id + ".part")
            val input = app.contentResolver.openInputStream(from) ?: throw IOException("cannot open")
            input.use { i -> part.outputStream().use { i.copyTo(it) } }
            if (!part.renameTo(to)) throw IOException("rename failed")
            if (from.scheme == "file") File(from.path.orEmpty()).delete() // the camera's file
        }
        val uri = Uri.fromFile(to).toString()
        if (files.none { it.id == f.id }) to.delete() else update(f.id) { it.copy(local = uri) }
        return uri
    }

    /** A connection that drops for a moment is no failure yet. */
    private suspend fun overDrops(upload: suspend () -> String): String {
        for (wait in UPLOAD_RETRY_MS) {
            try {
                return upload()
            } catch (e: ApiException) {
                throw e // the PC's answer
            } catch (e: IOException) {
                Log.w(TAG, "upload cut off, again in $wait ms", e)
                delay(wait)
            }
        }
        return upload()
    }

    /** Until the PC has [outgoing]: waits for the answer in progress, and for the connection. */
    private suspend fun deliver() {
        var offline = OFFLINE_MS
        while (true) {
            val a = api ?: return
            var tried: Outgoing? = null
            var wait: Long
            try {
                // Looking for the PC first: until it is back, the question can still be taken back.
                val there = if (delivery == Delivery.OFFLINE || outgoing?.unsure == true) a.aiChat(chatId) else null
                val out = outgoing ?: return
                val paths = files.filter { it.id in out.ids }.mapNotNull { it.path }
                val wasOffline = delivery == Delivery.OFFLINE
                delivery = Delivery.SENDING
                if (wasOffline) onChange?.invoke()
                // A host before 0.2.218 does not know the key: look whether the question is there.
                if (out.unsure && there?.messages?.lastOrNull { it.isUser }?.let { it.text == out.text && it.files == paths } == true) return delivered(out)
                tried = out
                outgoing = out.copy(unsure = true)
                save()
                a.sendAiChat(chatId, out.text, paths, out.key)
                return delivered(out)
            } catch (e: JSONException) {
                Log.w(TAG, "question of $chatId: unexpected answer", e)
                tried?.let { return delivered(it) }
                delivery = Delivery.OFFLINE
                wait = OFFLINE_MAX_MS
            } catch (e: ApiException) {
                when (e.code) {
                    409 -> { // an answer is being made
                        outgoing = outgoing?.copy(unsure = false)
                        delivery = Delivery.BUSY
                        wait = BUSY_MS
                    }
                    404 -> return ChatDrafts.chatDeleted(app, pcId, chatId)
                    in 502..504 -> {
                        delivery = Delivery.OFFLINE
                        wait = offline
                    }
                    else -> if (tried == null) { // only looked for the PC
                        delivery = Delivery.OFFLINE
                        wait = OFFLINE_MAX_MS
                    } else {
                        giveBack()
                        onError?.invoke(app.getString(R.string.aichat_send_failed, e.message))
                        return
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "question of $chatId not sent yet", e)
                if (tried?.unsure == false && OutboxRules.undelivered(e)) outgoing = tried // surely not there: may be taken back
                delivery = Delivery.OFFLINE
                wait = offline
                offline = (offline * 2).coerceAtMost(OFFLINE_MAX_MS)
            }
            save()
            onChange?.invoke()
            delay(wait)
        }
    }

    private fun delivered(out: Outgoing) {
        files.filter { it.id in out.ids }.forEach(::forget)
        files = files.filterNot { it.id in out.ids }
        outgoing = null
        deliverJob = null
        changed()
        onSent?.invoke()
    }

    /** Not sent after all: the text is in the message field again, the user decides. */
    private fun giveBack() {
        val out = outgoing ?: return
        deliverJob?.cancel()
        deliverJob = null
        outgoing = null
        waiting = false
        text = listOf(out.text, text).filter { it.isNotBlank() }.joinToString("\n")
        changed()
    }

    private fun newId() = UUID.randomUUID().toString()

    companion object {
        private const val TAG = "ChatDraft"
        internal const val STATE = "draft.json"
        private const val TEMP = "edit"
        private val UPLOAD_RETRY_MS = longArrayOf(1500, 4000)
        private const val BUSY_MS = 1500L
        private const val OFFLINE_MS = 2000L
        private const val OFFLINE_MAX_MS = 30_000L
    }
}

/** The drafts of all chats, one object per chat while the app runs. */
object ChatDrafts {
    private const val DIR = "chat_drafts"
    private const val KEEP_MS = 60L * 24 * 3_600_000
    private val open = HashMap<String, ChatDraft>()

    private fun dir(context: Context, pcId: String, chatId: String) = File(File(context.filesDir, DIR), "${pcId}_$chatId".replace(Regex("[^A-Za-z0-9_-]"), "_"))

    fun of(context: Context, pcId: String, chatId: String): ChatDraft {
        val app = context.applicationContext as PkshellApp
        if (open.isEmpty()) File(app.filesDir, DIR).listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > KEEP_MS }?.forEach { it.deleteRecursively() }
        return open.getOrPut("$pcId/$chatId") { ChatDraft(app, pcId, chatId, dir(app, pcId, chatId)) }
    }

    /** The app starts: questions that were on their way go on. */
    fun resume(context: Context) {
        for (d in File(context.filesDir, DIR).listFiles().orEmpty()) {
            val s = try {
                DraftState.parse(File(d, ChatDraft.STATE).readText())
            } catch (e: IOException) {
                continue
            }
            if (s.pending && s.pc.isNotEmpty() && s.chat.isNotEmpty()) of(context, s.pc, s.chat)
        }
    }

    /** For a question being edited. */
    fun temporary(context: Context, pcId: String, chatId: String) = ChatDraft(context.applicationContext as PkshellApp, pcId, chatId, null)

    fun has(context: Context, pcId: String, chatId: String): Boolean = dir(context, pcId, chatId).exists()

    fun chatDeleted(context: Context, pcId: String, chatId: String) {
        if (has(context, pcId, chatId)) of(context, pcId, chatId).discard()
        open -= "$pcId/$chatId"
    }
}
