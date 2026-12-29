package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.URLSpan
import android.view.Gravity
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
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
import com.neststudio.pocketshell.core.AiChatLive
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.ChatMessage
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.TerminalLinks
import com.neststudio.pocketshell.data.OutboxStore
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
import java.util.Locale

/**
 * One 챗 (general chat, DESIGN §16): the PC's Claude Code / Codex answers; the answer streams in through long polls
 * (`/api/chats/{id}/live`) and is saved on the PC even when this screen is closed. Top bar: 챗 폴더 (file browser) and
 * ⋮ (터미널로 이어가기, 이름 바꾸기, 고정, 삭제). Paths in answers open with one tap.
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
    private val rendered = HashMap<String, Spanned>()

    private val api: ApiClient? get() = (application as PkshellApp).api()

    private val markwon by lazy {
        io.noties.markwon.Markwon.builder(this)
            .usePlugin(io.noties.markwon.ext.tables.TablePlugin.create(this))
            .usePlugin(io.noties.markwon.ext.strikethrough.StrikethroughPlugin.create())
            // A single line break in an answer stays a line break (chat answers are not wrapped markdown prose).
            .usePlugin(io.noties.markwon.SoftBreakAddsNewLinePlugin.create())
            .usePlugin(object : io.noties.markwon.AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: io.noties.markwon.MarkwonConfiguration.Builder) {
                    builder.linkResolver { _, link -> openLink(link) }
                }
            })
            .build()
    }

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
        toolbar.menu.add(0, MENU_TERMINAL, 1, R.string.aichat_terminal)
        toolbar.menu.add(0, MENU_RENAME, 2, R.string.aichat_rename)
        toolbar.menu.add(0, MENU_PIN, 3, R.string.aichat_pin)
        toolbar.menu.add(0, MENU_DELETE, 4, R.string.aichat_delete)
        toolbar.setOnMenuItemClickListener { onMenu(it.itemId); true }

        list.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        list.adapter = adapter
        list.itemAnimator = null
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
        toolbar.subtitle = AiChatView.engineName(c.engine)
        toolbar.menu.findItem(MENU_PIN)?.setTitle(if (c.pinned) R.string.aichat_unpin else R.string.aichat_pin)
        val running = live?.running == true
        val shown = AiChatView.rows(c.messages, live).toMutableList()
        if (running && shown.lastOrNull()?.let { it.role == ChatMessage.ROLE_ASSISTANT && !it.isTool } != true) {
            shown += AiChatMessage(THINKING_ID, ChatMessage.ROLE_TOOL, getString(R.string.aichat_thinking), null, emptyList())
        }
        val atEnd = stickToEnd || !list.canScrollVertically(1)
        rows = shown
        adapter.notifyDataSetChanged()
        if (rows.isEmpty()) {
            val hint = getString(R.string.aichat_start_hint, AiChatView.engineName(c.engine))
            showStatus(if (c.engine == AiChatView.ENGINE_CODEX) getString(R.string.aichat_notice_codex) + "\n\n" + hint else hint)
        }
        else status.visibility = View.GONE
        if (atEnd && rows.isNotEmpty()) {
            list.scrollToPosition(rows.size - 1)
            stickToEnd = false
        }
        send.setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_arrow_upward)
        send.contentDescription = getString(if (running) R.string.aichat_stop else R.string.aichat_send)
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
        }
    }

    // --- links -------------------------------------------------------------------------------------------------

    /** A path or address in an answer: relative paths are inside the chat folder. */
    private fun openLink(link: String) = PcLinks.open(this, api, link, chat?.folder)

    /** Markdown, plus one-tap spans on the paths and addresses Markwon did not make links ([TerminalLinks]). */
    private fun markdown(text: String): Spanned {
        val md = SpannableStringBuilder(markwon.toMarkdown(text))
        val plain = md.toString()
        for (l in TerminalLinks.all(plain)) {
            if (md.getSpans(l.start, l.end, URLSpan::class.java).isNotEmpty()) continue
            md.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) = openLink(l.url)
            }, l.start, l.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return md
    }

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

    private inner class Holder(frame: FrameLayout, val text: TextView) : RecyclerView.ViewHolder(frame)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int {
            val m = rows[position]
            return when {
                m.isUser -> TYPE_USER
                m.isTool -> TYPE_TOOL
                else -> TYPE_AI
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val d = parent.resources.displayMetrics.density
            val frame = FrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val tv = TextView(parent.context).apply {
                setTextColor(ContextCompat.getColor(context, if (viewType == TYPE_TOOL) R.color.text_muted else R.color.text_primary))
                when (viewType) {
                    TYPE_TOOL -> {
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding((d * 16).toInt(), (d * 2).toInt(), (d * 16).toInt(), (d * 2).toInt())
                    }
                    else -> {
                        textSize = 15f
                        setTextIsSelectable(false)
                        setBackgroundResource(if (viewType == TYPE_USER) R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai)
                        setPadding((d * 12).toInt(), (d * 8).toInt(), (d * 12).toInt(), (d * 8).toInt())
                        maxWidth = (parent.resources.displayMetrics.widthPixels * 0.86f).toInt()
                        if (viewType == TYPE_AI) movementMethod = LinkMovementMethod.getInstance()
                    }
                }
            }
            // Answers take the full width: a wrap_content TextView is measured without markdown's list / quote margins
            // (LeadingMarginSpan), which cut off the ends of indented lines.
            val width = if (viewType == TYPE_AI) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            val lp = FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = if (viewType == TYPE_USER) Gravity.END else Gravity.START
                val side = (d * 10).toInt()
                val v = (d * if (viewType == TYPE_TOOL) 1 else 4).toInt()
                setMargins(side, v, side, v)
            }
            frame.addView(tv, lp)
            return Holder(frame, tv)
        }

        override fun onBindViewHolder(h: Holder, position: Int) {
            val m = rows[position]
            h.text.setOnLongClickListener { copy(m.text); true }
            when {
                m.isTool -> h.text.text = if (m.id == THINKING_ID) m.text else "▸ " + m.text
                m.isUser -> h.text.text = if (m.files.isEmpty()) m.text else listOf(m.text, AiChatView.attachLine(m.files)).filter { it.isNotBlank() }.joinToString("\n")
                else -> {
                    val body = rendered.getOrPut(m.id + ":" + m.text.length) { markdown(m.text) }
                    val mark = when (m.status) {
                        AiChatView.STATUS_STOPPED -> getString(R.string.aichat_stopped)
                        AiChatView.STATUS_ERROR -> getString(R.string.aichat_error)
                        else -> null
                    }
                    if (mark == null) h.text.text = body
                    else {
                        val sb = SpannableStringBuilder(body)
                        if (sb.isNotEmpty()) sb.append("\n")
                        val start = sb.length
                        sb.append("— ").append(mark)
                        sb.setSpan(ForegroundColorSpan(ContextCompat.getColor(this@AiChatActivity, R.color.text_muted)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        h.text.text = sb
                    }
                }
            }
        }
    }

    companion object {
        private const val EXTRA_ID = "chatId"
        private const val MENU_FILES = 1
        private const val MENU_TERMINAL = 2
        private const val MENU_RENAME = 3
        private const val MENU_PIN = 4
        private const val MENU_DELETE = 5
        private const val TYPE_USER = 0
        private const val TYPE_AI = 1
        private const val TYPE_TOOL = 2
        private const val THINKING_ID = "thinking"
        private const val RETRY_MS = 2000L
        private const val MAX_ATTACH = 10

        fun intent(context: Context, id: String): Intent = Intent(context, AiChatActivity::class.java).putExtra(EXTRA_ID, id)
    }
}
