package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.TextUtils
import android.view.Gravity
import android.util.TypedValue
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatItem
import com.neststudio.pocketshell.core.AiChatLive
import com.neststudio.pocketshell.core.AiChatModel
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.AnswerFooter
import com.neststudio.pocketshell.core.ChatMessage
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.data.OutboxStore
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/**
 * One 챗 (general chat, DESIGN §16): the PC's Claude Code / Codex answers; the answer streams in through long polls
 * (`/api/chats/{id}/live`) and is saved on the PC even when this screen is closed. Top bar: 챗 폴더 (file browser) and
 * ⋮ (모델 변경, 터미널로 이어가기, 대화 내보내기, 이름 바꾸기, 고정, 삭제). Paths in answers open with one tap; answers render through
 * [ChatRenderer] (tables, highlighted code, long-press selection), tool runs fold into one line, pinch zooms the text.
 */
class AiChatActivity : AppCompatActivity() {
    private lateinit var chatId: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var send: ImageButton
    private lateinit var attachInfo: TextView
    private val adapter = Adapter()
    private var chat: AiChat? = null
    private var live: AiChatLive? = null
    private var rows: List<AiChatMessage> = emptyList()
    private var liveJob: Job? = null
    private var sending = false
    /** Uploaded attachments waiting for the next send (relative to the chat folder: "files/a.jpg"). */
    private val attached = ArrayList<String>()
    private var stickToEnd = true
    private var items: List<AiChatItem> = emptyList()
    private var footers: Map<String, AnswerFooter> = emptyMap()
    /** Tool runs opened by a tap ([AiChatItem.Tools.key]). */
    private val expanded = HashSet<String>()
    private lateinit var toBottom: View
    private val prefs by lazy { UiPrefs(this) }
    private val renderer by lazy { ChatRenderer(this) { openLink(it) }.also { it.scale = prefs.chatTextScale } }
    /** Pinch zoom of the chat text: armed when the gesture starts on the list, [pinching] once a second finger is down. */
    private var pinchArmed = false
    private var pinching = false
    private var pinchScale = 1f
    private val scaleDetector by lazy {
        ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                pinchScale = renderer.scale
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                pinchScale = (pinchScale * detector.scaleFactor).coerceIn(UiPrefs.MIN_CHAT_SCALE, UiPrefs.MAX_CHAT_SCALE)
                if (abs(pinchScale - renderer.scale) >= 0.05f) applyScale(pinchScale)
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                applyScale(pinchScale)
                prefs.chatTextScale = renderer.scale
            }
        }).apply { isQuickScaleEnabled = false } // double-tap-drag stays a scroll
    }

    private val api: ApiClient? get() = (application as PkshellApp).api()

    private val pickImages = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_ATTACH)) { uris ->
        if (uris.isNotEmpty()) upload(uris)
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) upload(uris.take(MAX_ATTACH))
    }
    private var dictation: VoiceDictation? = null
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) dictation?.start() else startVoiceInput()
    }
    private val voiceInput = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let(::insertText)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        chatId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        setContentView(R.layout.activity_ai_chat)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = true)
        toolbar = findViewById(R.id.toolbar)
        list = findViewById(R.id.chatList)
        status = findViewById(R.id.chatStatus)
        input = findViewById(R.id.chatInput)
        send = findViewById(R.id.chatSend)
        attachInfo = findViewById(R.id.attachInfo)

        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.menu.add(0, MENU_FILES, 0, R.string.aichat_files).setIcon(R.drawable.ic_folder_open)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_MODEL, 1, R.string.aichat_model)
        toolbar.menu.add(0, MENU_TERMINAL, 1, R.string.aichat_terminal)
        toolbar.menu.add(0, MENU_EXPORT, 1, R.string.aichat_export)
        toolbar.menu.add(0, MENU_RENAME, 2, R.string.aichat_rename)
        toolbar.menu.add(0, MENU_PIN, 3, R.string.aichat_pin)
        toolbar.menu.add(0, MENU_DELETE, 4, R.string.aichat_delete)
        toolbar.setOnMenuItemClickListener { onMenu(it.itemId); true }

        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        list.itemAnimator = null
        toBottom = findViewById(R.id.toBottom)
        toBottom.setOnClickListener { scrollToEnd() }
        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = updateToBottom()
        })
        send.setOnClickListener { if (live?.running == true) stopAnswer() else sendTyped() }
        findViewById<View>(R.id.attachButton).setOnClickListener { chooseAttach() }
        attachInfo.setOnClickListener { clearAttachments() }
        dictation = VoiceDictation(this, findViewById(R.id.voiceButton), toolbar) { insertText(it) }
        findViewById<View>(R.id.voiceButton).setOnClickListener { onVoiceButton() }
    }

    override fun onResume() {
        super.onResume()
        load()
        (application as PkshellApp).pairing()?.let { OutboxStore.flushLater(this, it.id) }
    }

    override fun onPause() {
        super.onPause()
        // The PC keeps answering and saves the result; coming back shows it.
        liveJob?.cancel()
        liveJob = null
        dictation?.cancel()
    }

    override fun onDestroy() {
        dictation?.release()
        super.onDestroy()
    }

    /** The whole chat from the PC; follows the answer if one is being written. */
    private fun load() {
        val a = api ?: return
        lifecycleScope.launch {
            try {
                val c = a.aiChat(chatId)
                chat = c
                live = c.live
                render()
                if (c.live?.running == true) follow(c.live.rev)
            } catch (e: ApiException) {
                if (e.code == 404) {
                    Toast.makeText(this@AiChatActivity, e.message, Toast.LENGTH_LONG).show()
                    finish()
                } else showStatus(getString(R.string.aichat_load_failed, e.message))
            } catch (e: IOException) {
                if (chat == null) showStatus(getString(R.string.aichat_load_failed, e.message ?: e.javaClass.simpleName))
                delay(RETRY_MS)
                if (liveJob == null && !isFinishing) load()
            } catch (e: JSONException) {
                showStatus(getString(R.string.aichat_old_host))
            }
        }
    }

    /** Long polls the answer from [from] until it is done, then reloads the saved chat. Survives short drops. */
    private fun follow(from: Long) {
        liveJob?.cancel()
        liveJob = lifecycleScope.launch {
            var rev = from
            while (true) {
                val a = api ?: break
                try {
                    val l = a.aiChatLive(chatId, rev)
                    rev = l.rev
                    live = l
                    if (!l.running) break
                    render()
                } catch (e: IOException) {
                    delay(RETRY_MS) // offline for a moment: the PC goes on, keep asking
                } catch (e: JSONException) {
                    break
                }
            }
            liveJob = null
            load()
            (application as PkshellApp).pairing()?.let { OutboxStore.flushLater(this@AiChatActivity, it.id) }
        }
    }

    private fun render() {
        val c = chat ?: return
        toolbar.title = c.title.ifBlank { getString(R.string.aichat_new) }
        toolbar.subtitle = AiChatView.subtitle(c)
        toolbar.menu.findItem(MENU_MODEL)?.isVisible = c.models.isNotEmpty()
        toolbar.menu.findItem(MENU_PIN)?.setTitle(if (c.pinned) R.string.aichat_unpin else R.string.aichat_pin)
        val running = live?.running == true
        val shown = AiChatView.rows(c.messages, live).toMutableList()
        // A run of tools at the end already says what is happening ("웹 검색 중: …").
        if (running && shown.lastOrNull()?.let { it.role == ChatMessage.ROLE_ASSISTANT || it.isTool } != true) {
            shown += AiChatMessage(THINKING_ID, ChatMessage.ROLE_TOOL, getString(R.string.aichat_thinking), null, emptyList())
        }
        // Follow the answer only for someone already at the end; reading further up is left alone (↓ jumps back).
        val atEnd = stickToEnd || !list.canScrollVertically(1)
        rows = shown
        items = AiChatView.items(shown, running)
        footers = AiChatView.footers(shown, running, ZoneId.systemDefault(), c.models)
        if (atEnd) adapter.notifyDataSetChanged() else keepPosition { adapter.notifyDataSetChanged() }
        if (rows.isEmpty()) {
            val hint = getString(R.string.aichat_start_hint, AiChatView.engineName(c.engine))
            showStatus(if (c.engine == AiChatView.ENGINE_CODEX) getString(R.string.aichat_notice_codex) + "\n\n" + hint else hint)
        }
        else status.visibility = View.GONE
        if (atEnd && items.isNotEmpty()) {
            scrollToEnd()
            stickToEnd = false
        }
        list.post { updateToBottom() }
        send.setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_arrow_upward)
        send.contentDescription = getString(if (running) R.string.aichat_stop else R.string.aichat_send)
    }

    /** The end of the last row (a tall answer shows its newest lines, not its top). */
    private fun scrollToEnd() {
        if (items.isEmpty()) return
        list.scrollToPosition(items.size - 1)
        // scrollToPosition only brings the row into view; the rest of a tall answer is a scroll away.
        list.post {
            if (list.canScrollVertically(1)) list.scrollBy(0, SCROLL_TO_END_PX)
            updateToBottom()
        }
    }

    private fun updateToBottom() {
        toBottom.visibility = if (items.isNotEmpty() && list.canScrollVertically(1)) View.VISIBLE else View.GONE
    }

    private fun applyScale(s: Float) {
        if (s == renderer.scale) return
        renderer.scale = s
        keepPosition { adapter.notifyDataSetChanged() }
    }

    /**
     * Runs [change] keeping the top row where it is. The list stacks from the end, so a growing answer would push the
     * text being read upwards; someone reading further up stays on the same lines.
     */
    private fun keepPosition(change: () -> Unit) {
        val lm = list.layoutManager as LinearLayoutManager
        val pos = lm.findFirstVisibleItemPosition()
        val top = if (pos == RecyclerView.NO_POSITION) null else lm.findViewByPosition(pos)?.top
        change()
        if (top != null && pos < items.size) lm.scrollToPositionWithOffset(pos, top - list.paddingTop)
    }

    /**
     * Two fingers on the list zoom the chat text (remembered in [UiPrefs.chatTextScale]). Seen before the list and
     * the selectable text: once the second finger lands, they get a cancel and the rest of the gesture is the pinch.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            pinching = false
            val r = android.graphics.Rect()
            pinchArmed = list.getGlobalVisibleRect(r) && r.contains(ev.rawX.toInt(), ev.rawY.toInt())
        }
        if (pinchArmed) scaleDetector.onTouchEvent(ev)
        if (pinchArmed && !pinching && ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            pinching = true
            val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        if (pinching) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinching = false
                pinchArmed = false
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showStatus(text: String) {
        status.text = text
        status.visibility = View.VISIBLE
    }

    private fun sendTyped() {
        if (sending) return
        val text = input.text.toString().trim()
        val files = attached.toList()
        if (text.isEmpty() && files.isEmpty()) return
        val a = api
        val pcId = (application as PkshellApp).pairing()?.id
        if (a == null || pcId == null) return
        sending = true
        send.isEnabled = false
        lifecycleScope.launch {
            try {
                val l = a.sendAiChat(chatId, text, files)
                input.setText("")
                clearAttachments()
                chat = chat?.let { c ->
                    c.copy(
                        title = c.title.ifBlank { AiChatView.titleFrom(text) },
                        messages = c.messages + AiChatMessage("local-${System.currentTimeMillis()}", ChatMessage.ROLE_USER, text, null, files),
                    )
                }
                live = l
                stickToEnd = true
                render()
                follow(l.rev)
            } catch (e: ApiException) {
                Toast.makeText(this@AiChatActivity, if (e.code == 409) getString(R.string.aichat_busy) else getString(R.string.aichat_send_failed, e.message), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                // Never reached the PC: the outbox sends it once the PC is back. Cut off after connecting: say so only.
                if (OutboxRules.undelivered(e) && files.isEmpty()) {
                    OutboxStore.enqueueChat(this@AiChatActivity, pcId, chatId, chat?.title.orEmpty(), text)
                    input.setText("")
                    Toast.makeText(this@AiChatActivity, R.string.outbox_queued, Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this@AiChatActivity, getString(R.string.aichat_send_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                }
            } catch (e: JSONException) {
                Toast.makeText(this@AiChatActivity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
            } finally {
                sending = false
                send.isEnabled = true
            }
        }
    }

    private fun stopAnswer() {
        val a = api ?: return
        lifecycleScope.launch {
            try {
                a.stopAiChat(chatId)
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onMenu(id: Int) {
        val c = chat ?: return
        when (id) {
            MENU_FILES -> if (c.folder.isNotBlank()) startActivity(FileBrowserActivity.intent(this, c.folder, c.title.ifBlank { getString(R.string.aichat_files) }))
            MENU_TERMINAL -> AiChatActions.terminal(this, api, chatId) { startActivity(TerminalActivity.intent(this, it)) }
            MENU_RENAME -> AiChatActions.rename(this, api, chatId, c.title) { title ->
                chat = chat?.copy(title = title)
                render()
            }
            MENU_PIN -> {
                val a = api ?: return
                lifecycleScope.launch {
                    try {
                        val updated = a.updateAiChat(chatId, pinned = !c.pinned)
                        chat = chat?.copy(pinned = updated.pinned)
                        render()
                    } catch (e: IOException) {
                        Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                    } catch (e: JSONException) {
                        Toast.makeText(this@AiChatActivity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
                    }
                }
            }
            MENU_DELETE -> AiChatActions.delete(this, api, chatId, c.title) { finish() }
            MENU_MODEL -> chooseModel(c)
            MENU_EXPORT -> AlertDialog.Builder(this)
                .setTitle(R.string.aichat_export)
                .setItems(arrayOf(getString(R.string.aichat_export_share), getString(R.string.aichat_export_save))) { _, which ->
                    if (which == 0) shareExport(c) else saveExport(c)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** ⋮ 모델 변경: one choice among the chat's models (the current one checked); applies from the next question. */
    private fun chooseModel(c: AiChat) {
        val models = c.models
        if (models.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_model)
            .setSingleChoiceItems(models.map { it.name }.toTypedArray(), models.indexOfFirst { it.id == c.model }) { d, which ->
                d.dismiss()
                val pick = models[which]
                if (pick.id != c.model) setModel(pick)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun setModel(pick: AiChatModel) {
        val a = api ?: return
        lifecycleScope.launch {
            try {
                val updated = a.updateAiChat(chatId, model = pick.id)
                chat = chat?.copy(model = updated.model, models = updated.models)
                render()
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_model_set, pick.name), Toast.LENGTH_SHORT).show()
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            } catch (e: JSONException) {
                Toast.makeText(this@AiChatActivity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** The whole chat as markdown text to the share sheet. */
    private fun shareExport(c: AiChat) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, c.title.ifBlank { getString(R.string.aichat_new) })
            .putExtra(Intent.EXTRA_TEXT, AiChatView.exportMarkdown(c, ZoneId.systemDefault()))
        startActivity(Intent.createChooser(send, getString(R.string.aichat_export)))
    }

    /** The whole chat as `files/chat-export-<yyyyMMdd-HHmm>.md` in the chat's PC folder (never overwrites). */
    private fun saveExport(c: AiChat) {
        val a = api ?: return
        val folder = c.folder.takeIf { it.isNotBlank() } ?: return
        val bytes = AiChatView.exportMarkdown(c, ZoneId.systemDefault()).toByteArray(Charsets.UTF_8)
        lifecycleScope.launch {
            try {
                val name = uploadUnique(a, PcPath.child(folder, "files"), AiChatView.exportFileName(LocalDateTime.now()), bytes)
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_export_saved, "files/$name"), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    // --- links -------------------------------------------------------------------------------------------------

    /** A path or address in an answer: relative paths are inside the chat folder. */
    private fun openLink(link: String) = PcLinks.open(this, api, link, chat?.folder)

    // --- attachments and voice ---------------------------------------------------------------------------------

    private fun chooseAttach() {
        val items = arrayOf(getString(R.string.aichat_attach_photo), getString(R.string.aichat_attach_file))
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_attach)
            .setItems(items) { _, which ->
                com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
                if (which == 0) pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                else pickFiles.launch(arrayOf("*/*"))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Uploads the picked files into the chat's files folder; they go with the next message. */
    private fun upload(uris: List<Uri>) {
        val a = api ?: return
        val folder = chat?.folder?.takeIf { it.isNotBlank() } ?: return
        val dir = PcPath.child(folder, "files")
        lifecycleScope.launch {
            for ((i, uri) in uris.withIndex()) {
                attachInfo.text = getString(R.string.aichat_uploading, i + 1, uris.size)
                attachInfo.visibility = View.VISIBLE
                try {
                    val (name, bytes) = withContext(Dispatchers.IO) {
                        val n = displayName(uri)
                        val data = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("파일을 열 수 없습니다")
                        n to data
                    }
                    attached += "files/" + uploadUnique(a, dir, name, bytes)
                } catch (e: IOException) {
                    Toast.makeText(this@AiChatActivity, getString(R.string.aichat_upload_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                } catch (e: SecurityException) {
                    Toast.makeText(this@AiChatActivity, getString(R.string.aichat_upload_failed, e.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
            }
            showAttached()
        }
    }

    /** Uploads under [name], or "name-2.ext" … when the folder has one already (never overwrites). */
    private suspend fun uploadUnique(a: ApiClient, dir: String, name: String, bytes: ByteArray): String {
        val base = name.substringBeforeLast('.')
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        while (true) {
            val candidate = if (n == 1) name else "$base-$n$ext"
            try {
                a.upload(dir, candidate, bytes.toRequestBody("application/octet-stream".toMediaType()), overwrite = false)
                return candidate
            } catch (e: ApiException) {
                if (e.code != 409 || n >= 50) throw e
                n++
            }
        }
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0)?.let { return safeName(it) }
        }
        return safeName(uri.lastPathSegment ?: "file")
    }

    /** A Windows file name: no path separators or reserved characters. */
    private fun safeName(name: String): String =
        name.substringAfterLast('/').replace(Regex("""[\\/:*?"<>|\x00-\x1f]"""), "_").trim().trimEnd('.').ifEmpty { "file" }

    private fun showAttached() {
        if (attached.isEmpty()) {
            attachInfo.visibility = View.GONE
            return
        }
        attachInfo.text = getString(R.string.aichat_attached, attached.size) + "\n" + AiChatView.attachLine(attached)
        attachInfo.visibility = View.VISIBLE
    }

    private fun clearAttachments() {
        attached.clear()
        showAttached()
    }

    private fun insertText(text: String) {
        val at = input.selectionStart.coerceAtLeast(0)
        input.text.insert(at, text)
    }

    private fun onVoiceButton() {
        val d = dictation ?: return
        when {
            d.active -> d.stop()
            !SpeechRecognizer.isRecognitionAvailable(this) -> startVoiceInput()
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED -> d.start()
            else -> {
                com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
                micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        try {
            com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
            voiceInput.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.voice_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("chat", text))
        Toast.makeText(this, R.string.chat_tool_copied, Toast.LENGTH_SHORT).show()
    }

    // --- list ----------------------------------------------------------------------------------------------------

    private inner class Holder(
        frame: FrameLayout,
        val text: TextView?,
        val body: LinearLayout? = null,
        val footer: TextView? = null,
        val footerRow: View? = null,
        val copyButton: View? = null,
    ) :
        RecyclerView.ViewHolder(frame)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (val it = items[position]) {
            is AiChatItem.Tools -> TYPE_TOOL
            is AiChatItem.Message -> when {
                it.m.isUser -> TYPE_USER
                it.m.isTool -> TYPE_TOOL // the "thinking" line
                else -> TYPE_AI
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val d = parent.resources.displayMetrics.density
            fun px(v: Int) = (v * d).toInt()
            val frame = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val side = px(10)
            when (viewType) {
                TYPE_AI -> {
                    // Answers take the full width: markdown's list / quote margins (LeadingMarginSpan) and tables need it.
                    val column = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
                    val body = LinearLayout(parent.context).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundResource(R.drawable.bg_bubble_ai)
                        setPadding(px(14), px(10), px(14), px(12))
                    }
                    column.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    val footerRow = LinearLayout(parent.context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(px(6), 0, 0, 0)
                    }
                    val footer = TextView(parent.context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                    }
                    val copyButton = ImageButton(parent.context).apply {
                        setImageResource(R.drawable.ic_copy)
                        setColorFilter(ContextCompat.getColor(context, R.color.text_muted))
                        contentDescription = getString(R.string.aichat_copy)
                        setBackgroundResource(R.drawable.bg_row)
                        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                        setPadding(px(9), px(9), px(9), px(9))
                    }
                    footerRow.addView(copyButton, LinearLayout.LayoutParams(px(36), px(36)))
                    footerRow.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    column.addView(footerRow)
                    frame.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(side, px(4), side, px(2))
                    })
                    return Holder(frame, null, body, footer, footerRow, copyButton)
                }
                TYPE_TOOL -> {
                    val tv = TextView(parent.context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                        setLineSpacing(0f, 1.1f)
                        setPadding(px(16), px(4), px(16), px(4))
                        setBackgroundResource(R.drawable.bg_row)
                    }
                    frame.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(px(4), 0, px(4), 0)
                    })
                    return Holder(frame, tv)
                }
                else -> {
                    val tv = TextView(parent.context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                        setLineSpacing(0f, ChatRenderer.LINE_SPACING)
                        setBackgroundResource(R.drawable.bg_bubble_user)
                        setPadding(px(14), px(10), px(14), px(10))
                        maxWidth = (parent.resources.displayMetrics.widthPixels * 0.86f).toInt()
                    }
                    frame.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        gravity = Gravity.END
                        setMargins(side, px(8), side, px(4))
                    })
                    return Holder(frame, tv)
                }
            }
        }

        override fun onViewAttachedToWindow(holder: Holder) {
            holder.body?.let(renderer::reattach)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val s = renderer.scale
            when (val item = items[position]) {
                is AiChatItem.Tools -> bindTools(h.text!!, item, s)
                is AiChatItem.Message -> {
                    val m = item.m
                    when {
                        m.isTool -> h.text!!.apply { // the "thinking" line
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.TOOL_SP * s)
                            setOnClickListener(null)
                            isClickable = false
                            maxLines = 1
                            text = m.text
                        }
                        m.isUser -> h.text!!.apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.BODY_SP * s)
                            setOnLongClickListener { copy(m.text); true }
                            text = if (m.files.isEmpty()) m.text else listOf(m.text, AiChatView.attachLine(m.files)).filter { it.isNotBlank() }.joinToString("\n")
                        }
                        else -> {
                            renderer.bind(h.body!!, m.text)
                            val f = footers[m.id]
                            if (f == null) h.footerRow!!.visibility = View.GONE
                            else {
                                h.footerRow!!.visibility = View.VISIBLE
                                val mark = when (f.status) {
                                    AiChatView.STATUS_STOPPED -> getString(R.string.aichat_stopped)
                                    AiChatView.STATUS_ERROR -> getString(R.string.aichat_error)
                                    else -> null
                                }
                                h.footer!!.setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.FOOTER_SP)
                                h.footer.text = AiChatView.footerLine(f, mark)
                                h.copyButton!!.setOnClickListener { copy(f.copy) }
                            }
                        }
                    }
                }
            }
        }

        /** A folded run of tools: one line ("도구 6개 사용 ▸", or "웹 검색 중: …" while it runs), a tap lists them all. */
        private fun bindTools(tv: TextView, item: AiChatItem.Tools, s: Float) {
            val open = item.key in expanded
            val head = if (item.live) AiChatView.liveToolLabel(item.tools.last().text) else AiChatView.toolsLabel(item.tools)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.TOOL_SP * s)
            val many = item.tools.size > 1
            tv.text = when {
                !open -> if (many || item.live) "$head  ▸" else head
                many -> "$head  ▾\n" + item.tools.joinToString("\n") { "· " + it.text }
                else -> item.tools[0].text
            }
            tv.maxLines = if (open) Int.MAX_VALUE else 1
            tv.ellipsize = if (open) null else TextUtils.TruncateAt.END
            tv.setOnClickListener {
                if (!expanded.add(item.key)) expanded.remove(item.key)
                notifyItemChanged(items.indexOf(item).takeIf { it >= 0 } ?: return@setOnClickListener)
            }
            tv.setOnLongClickListener { copy(item.tools.joinToString("\n") { it.text }); true }
        }
    }

    companion object {
        private const val EXTRA_ID = "chatId"
        private const val MENU_FILES = 1
        private const val MENU_TERMINAL = 2
        private const val MENU_RENAME = 3
        private const val MENU_PIN = 4
        private const val MENU_DELETE = 5
        private const val MENU_EXPORT = 6
        private const val MENU_MODEL = 7
        private const val TYPE_USER = 0
        private const val TYPE_AI = 1
        private const val TYPE_TOOL = 2
        private const val THINKING_ID = "thinking"
        private const val RETRY_MS = 2000L
        private const val SCROLL_TO_END_PX = 1_000_000
        private const val MAX_ATTACH = 10

        fun intent(context: Context, id: String): Intent = Intent(context, AiChatActivity::class.java).putExtra(EXTRA_ID, id)
    }
}
