package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AiChat
import com.neststudio.pocketshell.core.AiChatFile
import com.neststudio.pocketshell.core.AiChatItem
import com.neststudio.pocketshell.core.AiChatLive
import com.neststudio.pocketshell.core.AiChatModel
import com.neststudio.pocketshell.core.AiChatMessage
import com.neststudio.pocketshell.core.AiChatOption
import com.neststudio.pocketshell.core.AiChatView
import com.neststudio.pocketshell.core.AnswerFooter
import com.neststudio.pocketshell.core.ChatMessage
import com.neststudio.pocketshell.core.ChatVoice
import com.neststudio.pocketshell.core.DraftRules
import com.neststudio.pocketshell.core.OutboxRules
import com.neststudio.pocketshell.core.Question
import com.neststudio.pocketshell.core.Questions
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.core.SpeechText
import com.neststudio.pocketshell.data.OutboxStore
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ApiException
import com.neststudio.pocketshell.net.TailscaleControl
import com.neststudio.pocketshell.notify.AgentWatchService
import com.neststudio.pocketshell.notify.Foreground
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs

/**
 * One 챗 (general chat, DESIGN §16): the PC's Claude Code / Codex answers; the answer streams in through long polls
 * (`/api/chats/{id}/live`) and is saved on the PC even when this screen is closed. Top bar: 새 챗, 내 질문
 * and ⋮ (챗 폴더, 모델, 생각 수준, 답변 스타일·지침, 프로젝트, 이전 버전, 터미널로 이어가기, 내보내기, …). Paths in answers open with one tap;
 * answers render through [ChatRenderer] (tables, highlighted code, long-press selection), files through [ChatMedia]
 * (thumbnails, cards), tool runs fold into one line, pinch zooms the text. Under an answer: 복사, 소리로 듣기, 다시 답변
 * (the last one); long press on a question: 복사, 질문 편집.
 */
class AiChatActivity : AppCompatActivity() {
    private lateinit var chatId: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var list: RecyclerView
    private lateinit var status: TextView
    private lateinit var input: EditText
    private lateinit var send: ImageButton
    private val adapter = Adapter()
    private var chat: AiChat? = null
    private var live: AiChatLive? = null
    private var rows: List<AiChatMessage> = emptyList()
    private var liveJob: Job? = null
    private var sending = false
    /** The question being written: text and attachments, kept until it is sent ([ChatDrafts]). */
    private val written by lazy { ChatDrafts.of(this, pcId, chatId) }
    /** The question being edited: sending replaces it and what came after ([written] comes back on cancel). */
    private var editing: AiChatMessage? = null
    private var edited: ChatDraft? = null
    private val draft: ChatDraft get() = edited ?: written
    private val strip by lazy { AttachStrip(this, findViewById(R.id.attachStrip), media, ::openFile) }
    private lateinit var editInfo: TextView
    private lateinit var starters: LinearLayout
    private var startersScroll: View? = null
    private var photo: File? = null
    private var pcId = ""
    private val media by lazy { ChatMedia(this, chatId, { api }, { chat?.folder }, ::openFile, ::fileActions) }
    private val reader by lazy {
        SpeechReader(this, onChange = { keepPosition { adapter.notifyDataSetChanged() } }) {
            Toast.makeText(this, R.string.aichat_speak_unavailable, Toast.LENGTH_LONG).show()
        }
    }
    private val approval by lazy { ChatApprovalCard(findViewById(R.id.approval), ::answerApproval) }
    private var stickToEnd = true
    private var questions: QuestionsDialog? = null
    private var reopenQuestions: String? = null
    private val flash = QuestionFlash()
    private var items: List<AiChatItem> = emptyList()
    private var footers: Map<String, AnswerFooter> = emptyMap()
    /** Tool runs opened by a tap ([AiChatItem.Tools.key]). */
    private val expanded = HashSet<String>()
    private lateinit var toBottom: View
    private val prefs by lazy { UiPrefs(this) }
    private val renderer by lazy { ChatRenderer(this, filePaths = true, ::openLink).also { it.scale = prefs.chatTextScale } }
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
        attach(uris)
    }
    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        attach(uris)
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        val file = photo
        photo = null
        if (file == null) return@registerForActivityResult
        if (taken) attach(listOf(Uri.fromFile(file)), camera = true) else file.delete()
    }
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) openCamera() else Toast.makeText(this, R.string.aichat_no_camera, Toast.LENGTH_LONG).show()
    }
    private val pickPc = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val paths = r.data?.getStringArrayListExtra(FileBrowserActivity.RESULT_FILES).orEmpty()
        val fit = fitting(paths)
        if (fit.isEmpty()) return@registerForActivityResult
        suggest()
        draft.addPc(fit)
    }
    /** A starter's question (string id), put in once its file is picked. */
    private var suggested: Int? = null
    private var save: AiChatFile? = null
    private val saveFile = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val f = save
        val a = api
        val path = f?.let(::pcPath)
        save = null
        if (uri != null && a != null && path != null) FileTransfers.download(this, a, path, uri, f.name)
    }
    private var dictation: VoiceDictation? = null
    /** Above the message field: what it hears is sent. The one in the field only types. */
    private var mic: ChatMic? = null
    /** The permission was asked for [mic]. */
    private var micToSend = false
    private var micCheck: Job? = null
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            !granted -> startVoiceInput()
            micToSend -> mic?.start()
            else -> dictation?.start()
        }
    }
    private val voiceInput = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let(::insertText)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        chatId = intent.getStringExtra(EXTRA_ID) ?: run { finish(); return }
        val app = application as PkshellApp
        // From a notification: that PC's chat.
        intent.getStringExtra(EXTRA_PC_ID)?.let { id -> if (app.store.get(id) != null) app.select(id) }
        pcId = app.pairing()?.id.orEmpty()
        setContentView(R.layout.activity_ai_chat)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = true)
        toolbar = findViewById(R.id.toolbar)
        list = findViewById(R.id.chatList)
        status = findViewById(R.id.chatStatus)
        input = findViewById(R.id.chatInput)
        send = findViewById(R.id.chatSend)
        editInfo = findViewById(R.id.editInfo)
        starters = findViewById(R.id.chatStarters)
        editInfo.setOnClickListener { endEdit(restore = true) }

        toolbar.setNavigationIcon(R.drawable.ic_arrow_back)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.menu.add(0, MENU_NEW, 0, R.string.aichat_new).setIcon(R.drawable.ic_add)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_QUESTIONS, 0, R.string.questions_title).setIcon(R.drawable.ic_history)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.menu.add(0, MENU_FILES, 1, R.string.aichat_files) // in ⋮: a third icon leaves no room for the title
        toolbar.menu.add(0, MENU_MODEL, 1, R.string.aichat_model)
        toolbar.menu.add(0, MENU_EFFORT, 1, R.string.aichat_effort)
        toolbar.menu.add(0, MENU_STYLE, 1, R.string.aichat_style)
        toolbar.menu.add(0, MENU_PROJECT, 1, R.string.aichat_project_move)
        toolbar.menu.add(0, MENU_VERSIONS, 1, R.string.aichat_versions)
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
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                list.post { updateToBottom() } // this may come from the middle of a layout, where a view shown now would get no place
            }
        })
        send.setOnClickListener { if (live?.running == true) stopAnswer() else sendTyped() }
        findViewById<View>(R.id.attachButton).setOnClickListener { chooseAttach() }
        dictation = VoiceDictation(this, findViewById(R.id.voiceButton), toolbar) { insertText(it) }
        findViewById<View>(R.id.voiceButton).setOnClickListener { onVoiceButton() }
        mic = ChatMic(this, toolbar, micHost)
        dictation?.onActive = { mic?.update() }
        startersScroll = findViewById<View>(R.id.chatStartersScroll).apply {
            setOnScrollChangeListener { _, _, _, _, _ -> mic?.update() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> mic?.update() }
        }
        buildStarters()
        photo = savedInstanceState?.getString(STATE_PHOTO)?.let(::File)
        reopenQuestions = savedInstanceState?.getString(STATE_QUESTIONS)
        suggested = savedInstanceState?.getInt(STATE_SUGGESTED)?.takeIf { it != 0 }
        // The draft keeps the text, also when Android ends the app.
        input.isSaveEnabled = false
        if (savedInstanceState == null) {
            // "이것으로 챗": already in the chat's files, waiting for the question.
            intent.getStringArrayListExtra(EXTRA_FILES)?.let { written.addReady(it, own = intent.getBooleanExtra(EXTRA_OWN, false)) }
            intent.getStringExtra(EXTRA_TEXT)?.let { written.text = listOf(written.text.trimEnd(), it).filter(String::isNotEmpty).joinToString("\n") + "\n" }
        }
        input.setText(written.text)
        input.setSelection(input.length())
        val saveText = Runnable { written.save() }
        input.doAfterTextChanged {
            draft.type(it?.toString().orEmpty())
            mic?.update()
            input.removeCallbacks(saveText)
            input.postDelayed(saveText, SAVE_TEXT_MS)
        }
        savedInstanceState?.getString(STATE_SPOKEN)?.let { mic?.restore(it) }
        // Opened to ask about something: straight to the question.
        if (savedInstanceState == null && intent.hasExtra(EXTRA_FILES)) input.postDelayed({ if (!isFinishing) showKeyboard() }, 300)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        suggested?.let { outState.putInt(STATE_SUGGESTED, it) }
        photo?.let { outState.putString(STATE_PHOTO, it.path) }
        mic?.kept?.let { outState.putString(STATE_SPOKEN, it) }
        (questions?.takeIf { it.showing }?.query ?: reopenQuestions)?.let { outState.putString(STATE_QUESTIONS, it) }
    }

    /** 내 질문: the questions of this chat as it is now (이전 버전 have their own). */
    private fun showQuestions(query: String = "") {
        if (questions?.showing == true) return
        questions = QuestionsDialog(this, { QuestionsResult.Found(Questions.ofChat(chat?.messages.orEmpty())) }, ::goTo, { q ->
            draft.type(Questions.appended(input.text.toString(), Questions.again(q)))
            draftChanged()
            input.setSelection(input.length())
            input.postDelayed({ if (!isFinishing) showKeyboard() }, 200)
            if (q.files == 0) Toast.makeText(this, R.string.questions_again_done, Toast.LENGTH_SHORT).show()
        }, ::openLink, query).also { it.show() }
    }

    private fun goTo(q: Question) {
        val at = items.indexOfFirst { it is AiChatItem.Message && it.m.id == q.id }
        if (at < 0) return Toast.makeText(this, R.string.questions_moved, Toast.LENGTH_LONG).show()
        stickToEnd = false
        flash.start(q.id)
        adapter.notifyItemChanged(at)
        list.showAtTop(at)
        list.post { updateToBottom() }
    }

    override fun onResume() {
        super.onResume()
        written.onSent = {
            stickToEnd = true
            load()
        }
        listen(draft)
        written.retryNow()
        load()
        // Looking at the chat: its "answer finished" notification is not needed.
        Foreground.enter(pcId, AgentWatchService.CHAT_PREFIX + chatId)
        getSystemService(android.app.NotificationManager::class.java)
            ?.cancel(AgentWatchService.notificationId(pcId, AgentWatchService.CHAT_PREFIX + chatId))
        (application as PkshellApp).pairing()?.let { OutboxStore.flushLater(this, it.id) }
    }

    override fun onPause() {
        super.onPause()
        mic?.leave() // its words go into the draft
        micCheck?.let {
            it.cancel()
            mic?.keep(ChatVoice.Why.LEFT)
        }
        written.save()
        // An upload goes on without the screen.
        for (d in listOfNotNull(written, edited)) {
            d.onChange = null
            d.onError = null
            d.onSent = null
        }
        // The PC keeps answering and saves the result; coming back shows it.
        liveJob?.cancel()
        liveJob = null
        dictation?.cancel()
        reader.stop()
        Foreground.leave(pcId, AgentWatchService.CHAT_PREFIX + chatId)
    }

    override fun onDestroy() {
        questions?.dismiss()
        edited?.discard()
        dictation?.release()
        mic?.release()
        reader.release()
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
                    ChatDrafts.chatDeleted(this@AiChatActivity, pcId, chatId)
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
        // The question being edited is gone (answered again, another version): nothing left to replace.
        editing?.let { e -> if (!sending && c.messages.none { it.id == e.id }) endEdit(restore = true) }
        toolbar.title = c.title.ifBlank { getString(R.string.aichat_new) }
        toolbar.subtitle = AiChatView.subtitle(c)
        toolbar.menu.findItem(MENU_MODEL)?.isVisible = c.models.isNotEmpty()
        toolbar.menu.findItem(MENU_PIN)?.setTitle(if (c.pinned) R.string.aichat_unpin else R.string.aichat_pin)
        val running = live?.running == true
        toolbar.menu.findItem(MENU_EFFORT)?.isVisible = c.extended
        toolbar.menu.findItem(MENU_STYLE)?.isVisible = c.styles.isNotEmpty()
        toolbar.menu.findItem(MENU_PROJECT)?.isVisible = c.extended
        toolbar.menu.findItem(MENU_VERSIONS)?.isVisible = c.versions.isNotEmpty() && !running
        val shown = AiChatView.rows(c.messages, live)
        // Follow the answer only for someone already at the end; reading further up is left alone (↓ jumps back).
        val atEnd = stickToEnd || !list.canScrollVertically(1)
        rows = shown
        items = AiChatView.items(shown, running, live?.thinking == true)
        // Waiting for the user, not thinking.
        if (running && !live?.approvals.isNullOrEmpty()) items = items.filterNot { it is AiChatItem.Status }
        footers = AiChatView.footers(shown, running, ZoneId.systemDefault(), c.models)
        if (atEnd) adapter.notifyDataSetChanged() else keepPosition { adapter.notifyDataSetChanged() }
        if (rows.isEmpty()) {
            val hint = getString(R.string.aichat_start_hint, AiChatView.engineName(c.engine))
            showStatus((c.notice ?: getString(if (c.engine == AiChatView.ENGINE_CODEX) R.string.aichat_notice_codex else R.string.aichat_notice_claude)) + "\n\n" + hint)
        }
        else status.visibility = View.GONE
        starters.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        approval.show(live?.takeIf { running }?.approvals.orEmpty())
        if (atEnd && items.isNotEmpty()) {
            scrollToEnd()
            stickToEnd = false
        }
        list.post { updateToBottom() }
        updateSend()
        reopenQuestions?.let { // turned sideways with the list open
            reopenQuestions = null
            showQuestions(it)
        }
    }

    /** 멈추기 while an answer is written, else 보내기: off while a press of it is still being worked on. */
    private fun updateSend() {
        val running = live?.running == true
        send.setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_arrow_upward)
        send.contentDescription = getString(if (running) R.string.aichat_stop else R.string.aichat_send)
        send.isEnabled = !sending && (running || !draft.waiting)
        send.alpha = if (send.isEnabled) 1f else 0.4f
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
        mic?.update()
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

    /** [spoken]: by [mic], which keeps the text in the message field when it cannot go out now (never the outbox). */
    private fun sendTyped(spoken: Boolean = false) {
        if (sending) return
        val text = input.text.toString().trim()
        val going = draft
        when (DraftRules.check(text, going.open, listOf(getString(R.string.aichat_draft_web), getString(R.string.aichat_draft_doc)),
            listOf(getString(R.string.aichat_draft_photo), getString(R.string.aichat_draft_pc)))) {
            DraftRules.Send.NOTHING -> return
            DraftRules.Send.FAILED -> return Toast.makeText(this, R.string.aichat_attach_failed, Toast.LENGTH_LONG).show()
            DraftRules.Send.NEEDS_TEXT -> {
                Toast.makeText(this, R.string.aichat_starter_text, Toast.LENGTH_LONG).show()
                input.setSelection(input.length())
                return showKeyboard()
            }
            DraftRules.Send.NEEDS_FILE -> {
                Toast.makeText(this, R.string.aichat_starter_file, Toast.LENGTH_LONG).show()
                return chooseAttach()
            }
            DraftRules.Send.UPLOADING -> return going.send() // the draft sends it, for an edit draftChanged
            DraftRules.Send.OK -> Unit
        }
        if (editing == null && going.open.isNotEmpty()) return going.send()
        val files = going.files.mapNotNull { it.path }
        val a = api
        val pcId = (application as PkshellApp).pairing()?.id
        if (a == null || pcId == null) return
        editing?.let { return redo(a, it.id, text, files) }
        sending = true
        updateSend()
        lifecycleScope.launch {
            try {
                val l = a.sendAiChat(chatId, text, emptyList())
                if (input.text.toString().trim() == text) input.setText("")
                chat = chat?.let { c ->
                    c.copy(
                        title = c.title.ifBlank { AiChatView.titleFrom(text) },
                        messages = c.messages + AiChatMessage("${AiChatView.LOCAL}${System.currentTimeMillis()}", ChatMessage.ROLE_USER, text, null, emptyList()),
                    )
                }
                live = l
                stickToEnd = true
                render()
                follow(l.rev)
            } catch (e: ApiException) {
                if (spoken && e.code == 409) mic?.keep(ChatVoice.Why.RUNNING)
                else Toast.makeText(this@AiChatActivity, if (e.code == 409) getString(R.string.aichat_busy) else getString(R.string.aichat_send_failed, e.message), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                // Never reached the PC: the outbox sends it once the PC is back. Cut off after connecting: say so only.
                if (spoken && OutboxRules.undelivered(e)) mic?.keep(ChatVoice.Why.OFFLINE)
                else if (OutboxRules.undelivered(e)) {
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
                updateSend()
            }
        }
    }

    /** 질문 편집 / 다시 답변: the PC drops [messageId] and what follows (kept as 이전 버전) and answers [text], or the same question for null. */
    private fun redo(a: ApiClient, messageId: String, text: String?, files: List<String>) {
        sending = true
        updateSend()
        reader.stop()
        lifecycleScope.launch {
            try {
                a.redoAiChat(chatId, messageId, text, files)
                if (text != null) endEdit(restore = false)
                stickToEnd = true
                load()
            } catch (e: ApiException) {
                Toast.makeText(this@AiChatActivity, if (e.code == 409) getString(R.string.aichat_busy) else getString(R.string.aichat_send_failed, e.message), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_send_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
                load() // cut off after sending: the PC may be answering already
            } catch (e: JSONException) {
                Toast.makeText(this@AiChatActivity, R.string.aichat_old_host, Toast.LENGTH_LONG).show()
            } finally {
                sending = false
                updateSend()
            }
        }
    }

    /** The question goes back into the message field with its attachments. */
    private fun startEdit(m: AiChatMessage) {
        edited?.discard()
        editing = m
        editInfo.visibility = View.VISIBLE
        use(ChatDrafts.temporary(this, pcId, chatId).apply { type(m.text); addReady(m.files) })
        showKeyboard()
    }

    private fun endEdit(restore: Boolean) {
        editing = null
        editInfo.visibility = View.GONE
        edited?.discard()
        // Sent: what was being written before the edit comes back too, so nothing is lost.
        use(null)
        if (restore) hideKeyboard()
    }

    /** Shows [edit], or [written] for null, in the message field and the strip above it. */
    private fun use(edit: ChatDraft?) {
        written.onChange = null
        edited = edit
        strip.reset()
        listen(draft) // its text too
    }

    private fun listen(d: ChatDraft) {
        d.onChange = ::draftChanged
        d.onError = { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        draftChanged()
    }

    private fun draftChanged() {
        val d = draft
        // Text taken along by a question on its way, or given back.
        if (input.text.toString() != d.text) {
            input.setText(d.text)
            input.setSelection(input.length())
        }
        // 보내기 was pressed during the upload of an edited question, and everything is there now.
        if (d === edited && !sending && DraftRules.due(d.waiting, d.files)) {
            d.cancel() // the press is used up
            return sendTyped()
        }
        strip.show(d)
        updateSend()
    }

    private fun showKeyboard() {
        input.requestFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.showSoftInput(input, 0)
    }

    private fun hideKeyboard() {
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private fun questionActions(m: AiChatMessage) {
        if (chat?.extended != true || live?.running == true || m.id.startsWith(AiChatView.LOCAL)) return copy(m.text)
        AlertDialog.Builder(this)
            .setItems(arrayOf(getString(R.string.aichat_copy_question), getString(R.string.aichat_edit))) { _, which ->
                if (which == 0) copy(m.text) else startEdit(m)
            }
            .show()
    }

    private fun answerApproval(id: String, approve: Boolean) {
        val a = api ?: return
        lifecycleScope.launch {
            try {
                a.answerAiChat(chatId, id, approve) // the live answer takes the card away
            } catch (e: ApiException) {
                Toast.makeText(this@AiChatActivity, e.message, Toast.LENGTH_LONG).show()
                load()
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                approval.retry()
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
            MENU_NEW -> newChat(c)
            MENU_QUESTIONS -> showQuestions()
            MENU_EFFORT -> choose(R.string.aichat_effort, c.efforts, c.effort) { pick ->
                update(getString(R.string.aichat_effort_set, pick.name)) { it.updateAiChat(chatId, effort = pick.id) }
            }
            MENU_STYLE -> choose(R.string.aichat_style, c.styles, c.style, instructions = true) { pick ->
                update(getString(R.string.aichat_style_set, pick.name)) { it.updateAiChat(chatId, style = pick.id) }
            }
            MENU_PROJECT -> AiChatActions.moveToProject(this, api, chatId, c.project?.id) { applySettings(it) }
            MENU_VERSIONS -> chooseVersion(c)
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

    private fun setModel(pick: AiChatModel) =
        update(getString(R.string.aichat_model_set, pick.name)) { it.updateAiChat(chatId, model = pick.id) }

    /** One choice of a list the PC sent; [instructions] adds the way to 모든 챗 지침. */
    private fun choose(title: Int, options: List<AiChatOption>, current: String, instructions: Boolean = false, done: (AiChatOption) -> Unit) {
        val b = AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(options.map { it.name }.toTypedArray(), options.indexOfFirst { it.id == current }) { d, which ->
                d.dismiss()
                if (options[which].id != current) done(options[which])
            }
            .setNegativeButton(R.string.cancel, null)
        if (instructions) b.setNeutralButton(R.string.aichat_instructions) { _, _ -> editInstructions() }
        b.show()
    }

    /** 모든 챗 지침: one text for every chat on this PC. */
    private fun editInstructions() = call { a ->
        val now = a.aiChatInstructions()
        if (isFinishing) return@call
        val field = EditText(this).apply {
            setText(now)
            setHint(R.string.aichat_instructions_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            gravity = Gravity.TOP
            minLines = 4
            maxLines = 10
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_instructions)
            .setView(FrameLayout(this).apply { setPadding(pad, pad / 2, pad, 0); addView(field) })
            .setPositiveButton(R.string.save) { _, _ ->
                val text = field.text.toString().trim()
                call {
                    it.setAiChatInstructions(text)
                    Toast.makeText(this, R.string.aichat_saved, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** ⋮ 이전 버전: conversations kept by an edit or a new answer; picking one swaps it with the present one. */
    private fun chooseVersion(c: AiChat) {
        val labels = c.versions.map { v ->
            val at = try {
                java.time.OffsetDateTime.parse(v.time).atZoneSameInstant(ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("M/d HH:mm"))
            } catch (e: java.time.format.DateTimeParseException) {
                ""
            }
            getString(R.string.aichat_version_item, at, v.count, v.preview)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_versions)
            .setItems(labels.toTypedArray()) { _, which ->
                call {
                    chat = it.restoreAiChat(chatId, c.versions[which].id)
                    live = null
                    stickToEnd = true
                    render()
                    Toast.makeText(this, R.string.aichat_restored, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 새 챗 with the same AI, in the same project; an empty chat is already one. */
    private fun newChat(c: AiChat) {
        if (rows.isEmpty()) return showKeyboard()
        call {
            startActivity(intent(this, AiChatActions.unusedOrNew(this, it, c.engine, c.project?.id)))
            finish()
        }
    }

    private fun applySettings(updated: AiChat) {
        chat = chat?.copy(
            model = updated.model, models = updated.models, effort = updated.effort, efforts = updated.efforts,
            style = updated.style, styles = updated.styles, project = updated.project,
        )
        render()
    }

    private fun update(message: String, change: suspend (ApiClient) -> AiChat) = call {
        applySettings(change(it))
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun call(block: suspend (ApiClient) -> Unit) {
        val a = api ?: return
        lifecycleScope.launch {
            try {
                block(a)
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
                val name = a.uploadUnique(PcPath.child(folder, "files"), AiChatView.exportFileName(LocalDateTime.now()),
                    bytes.toRequestBody("application/octet-stream".toMediaType()))
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_export_saved, "files/$name"), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_failed, e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    // --- links -------------------------------------------------------------------------------------------------

    /** A path or address in an answer: relative paths are inside the chat folder. */
    private fun openLink(link: com.neststudio.pocketshell.core.TerminalLinks.Link, ask: Boolean) = PcLinks.open(this, api, link, ask) { listOfNotNull(chat?.folder) }

    private fun pcPath(f: AiChatFile): String? = if (f.isAbsolute) f.path else chat?.folder?.takeIf { it.isNotBlank() }?.let { PcPath.child(it, f.path.replace('/', '\\')) }

    /** A card or thumbnail: the file in its viewer. */
    private fun openFile(f: AiChatFile) {
        val a = api ?: return
        PcLinks.openPcFile(this, a, pcPath(f) ?: return)
    }

    private fun fileActions(f: AiChatFile) {
        // A picture sent without words has no text to press for 질문 편집.
        val question = chat?.takeIf { it.extended && live?.running != true }?.messages?.lastOrNull { it.isUser && it.text.isBlank() && f.path in it.files }
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(arrayOf(getString(R.string.aichat_file_open), getString(R.string.files_download), getString(R.string.aichat_file_share)) + listOfNotNull(question?.let { getString(R.string.aichat_edit) })) { _, which ->
                when (which) {
                    0 -> openFile(f)
                    1 -> {
                        save = f
                        TailscaleControl.holdForPicker()
                        saveFile.launch(f.name)
                    }
                    2 -> shareFile(f)
                    else -> startEdit(question!!)
                }
            }
            .show()
    }

    /** The file itself (as it is on the PC now) to another app. */
    private fun shareFile(f: AiChatFile) {
        val path = pcPath(f) ?: return
        call { a ->
            val e = a.listFiles(PcPath.parentOrTop(path)).entries.firstOrNull { it.name.equals(f.name, ignoreCase = true) }
            if (e == null) {
                Toast.makeText(this, getString(R.string.term_link_no_file, path), Toast.LENGTH_LONG).show()
                return@call
            }
            ExternalOpen.download(this, a, path, e.name, e.size, e.modified, R.string.aichat_file_share) { file ->
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
                val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                send.clipData = ClipData.newRawUri(null, uri) // the share sheet's preview may read it too
                startActivity(Intent.createChooser(send, null))
            }
        }
    }

    // --- empty chat ----------------------------------------------------------------------------------------------

    /** Suggestions of a chat without messages: each fills the message field or attaches something, never sends. */
    private fun buildStarters() {
        val d = resources.displayMetrics.density
        fun add(icon: Int, label: Int, run: () -> Unit) {
            val row = layoutInflater.inflate(R.layout.item_sheet_action, starters, false)
            row.findViewById<android.widget.ImageView>(R.id.actionIcon).setImageResource(icon)
            row.findViewById<TextView>(R.id.actionLabel).setText(label)
            row.setBackgroundResource(R.drawable.bg_card)
            row.setOnClickListener { run() }
            starters.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (52 * d).toInt()).apply { bottomMargin = (8 * d).toInt() })
        }
        fun write(text: Int) {
            input.setText(getString(text))
            input.setSelection(input.length())
            showKeyboard()
        }
        add(R.drawable.ic_image, R.string.aichat_start_photo) { choosePhoto() }
        add(R.drawable.ic_file, R.string.aichat_start_pc) { suggested = R.string.aichat_draft_pc; choosePcFile() }
        add(R.drawable.ic_language, R.string.aichat_start_web) { write(R.string.aichat_draft_web) }
        add(R.drawable.ic_edit, R.string.aichat_start_doc) { write(R.string.aichat_draft_doc) }
    }

    // --- attachments and voice ---------------------------------------------------------------------------------

    private fun chooseAttach() {
        suggested = null
        val items = arrayOf(R.string.aichat_attach_photo, R.string.aichat_attach_camera, R.string.aichat_attach_file, R.string.aichat_attach_pc)
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_attach)
            .setItems(items.map { getString(it) }.toTypedArray()) { _, which ->
                when (which) {
                    0 -> pickPhotos()
                    1 -> camera()
                    2 -> {
                        TailscaleControl.holdForPicker()
                        pickFiles.launch(arrayOf("*/*"))
                    }
                    else -> choosePcFile()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun choosePhoto() {
        AlertDialog.Builder(this)
            .setTitle(R.string.aichat_start_photo)
            .setItems(arrayOf(getString(R.string.aichat_attach_photo), getString(R.string.aichat_attach_camera))) { _, which ->
                suggested = R.string.aichat_draft_photo
                if (which == 0) pickPhotos() else camera()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun pickPhotos() {
        TailscaleControl.holdForPicker()
        pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    private fun choosePcFile() = pickPc.launch(FileBrowserActivity.pickFilesIntent(this, chat?.title.orEmpty()))

    /** The app declares CAMERA (the QR scanner), so Android wants it granted before another app may take the picture. */
    private fun camera() {
        if (checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) return openCamera()
        TailscaleControl.holdForPicker()
        cameraPermission.launch(android.Manifest.permission.CAMERA)
    }

    private fun openCamera() {
        val dir = File(cacheDir, PHOTO_DIR).apply { mkdirs() }
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > PHOTO_KEEP_MS) it.delete() }
        val file = File(dir, com.neststudio.pocketshell.core.ChatSource.fileName("photo", "jpg", LocalDateTime.now()))
        photo = file
        try {
            TailscaleControl.holdForPicker()
            takePhoto.launch(androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file))
        } catch (e: ActivityNotFoundException) {
            photo = null
            Toast.makeText(this, R.string.aichat_no_camera, Toast.LENGTH_LONG).show()
        }
    }

    /** Picked files show up at once and go up to the PC; they are sent with the question, by 보내기 only. */
    private fun attach(uris: List<Uri>, camera: Boolean = false) {
        val fit = fitting(uris)
        if (fit.isEmpty()) return
        val d = draft
        suggest()
        lifecycleScope.launch {
            try {
                d.addPhone(fit, camera)
            } catch (e: SecurityException) {
                Toast.makeText(this@AiChatActivity, getString(R.string.aichat_upload_failed, e.message.orEmpty()), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** As many of [picked] as still fit into one question. */
    private fun <T> fitting(picked: List<T>): List<T> {
        if (picked.isEmpty()) suggested = null
        val fit = picked.take((MAX_ATTACH - draft.open.size).coerceAtLeast(0))
        if (fit.size < picked.size) Toast.makeText(this, getString(R.string.aichat_attach_max, MAX_ATTACH), Toast.LENGTH_LONG).show()
        return fit
    }

    /** A starter's question goes into the empty message field. */
    private fun suggest() {
        val text = suggested ?: return
        suggested = null
        if (input.text.isBlank()) {
            input.setText(text)
            input.setSelection(input.length())
        }
    }

    private fun insertText(text: String) {
        val at = input.selectionStart.coerceAtLeast(0)
        input.text.insert(at, text)
    }

    private fun onVoiceButton() {
        val d = dictation ?: return
        when {
            d.active -> d.stop()
            mic?.active == true -> Toast.makeText(this, R.string.aichat_voice_busy, Toast.LENGTH_SHORT).show()
            else -> startMic(toSend = false)
        }
    }

    private fun startMic(toSend: Boolean) {
        micToSend = toSend
        when {
            !SpeechRecognizer.isRecognitionAvailable(this) -> startVoiceInput()
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED ->
                if (toSend) mic?.start() else dictation?.start()
            else -> {
                com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
                micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private val micHost = object : ChatMic.Host {
        override val busy get() = dictation?.active == true
        override val readingUp get() = items.isNotEmpty() && list.canScrollVertically(1)
        override val covering get() = items.isEmpty() && startersScroll?.canScrollVertically(1) == true
        override val text get() = input.text.toString()
        override fun now(online: Boolean) = ChatVoice.Now(
            online = online && api != null,
            running = live?.running == true,
            approval = live?.running == true && !live?.approvals.isNullOrEmpty(),
            uploading = draft.waiting || draft.open.any { !it.ready && !it.failed },
            failed = draft.open.any { it.failed },
            onWay = sending || draft.outgoing != null,
        )
        override fun requestStart() = startMic(toSend = true)
        override fun beforeListening() = reader.stop()
        override fun write(words: String) {
            // An edit is forgotten with the screen, the words are not.
            if (edited != null && (isFinishing || isChangingConfigurations)) return written.type(ChatVoice.appended(written.text, words))
            input.setText(ChatVoice.appended(input.text.toString(), words))
            input.setSelection(input.length())
        }
        override fun send() = checkAndSend()
    }

    /** What [mic] heard: the PC is asked first whether it is there and free, as what the screen knows may be old. */
    private fun checkAndSend() {
        val a = api ?: run { mic?.keep(ChatVoice.Why.OFFLINE); return }
        val going = draft
        val text = input.text.toString()
        sending = true
        updateSend()
        micCheck = lifecycleScope.launch {
            var found: AiChat? = null
            try {
                found = withTimeoutOrNull(CHECK_MS) { a.aiChat(chatId) }
            } catch (e: IOException) {
                android.util.Log.w("PshVoice", "chat not reached", e)
            } catch (e: JSONException) {
                android.util.Log.w("PshVoice", "chat not read", e)
            } finally {
                sending = false
                micCheck = null
                updateSend()
            }
            if (found != null) {
                chat = found
                live = found.live
                render()
                if (found.live?.running == true && liveJob == null) follow(found.live.rev)
            }
            val why = ChatVoice.place(micHost.now(online = found != null))
            when {
                why != null -> mic?.keep(why)
                // Changed or taken away meanwhile: the user is at it.
                draft !== going || input.text.toString() != text -> mic?.keep(ChatVoice.Why.READY)
                else -> sendTyped(spoken = true)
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
        val speakButton: ImageButton? = null,
        val redoButton: View? = null,
        /** Thumbnails and cards of the message's files. */
        val files: LinearLayout? = null,
    ) :
        RecyclerView.ViewHolder(frame)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int = when (val it = items[position]) {
            is AiChatItem.Tools, is AiChatItem.Status -> TYPE_TOOL
            is AiChatItem.Message -> if (it.m.isUser) TYPE_USER else TYPE_AI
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
                    val files = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
                    column.addView(files, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = px(6) })
                    val footerRow = LinearLayout(parent.context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(px(6), 0, 0, 0)
                    }
                    val footer = TextView(parent.context).apply {
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                    }
                    fun button(icon: Int, label: Int) = ImageButton(parent.context).apply {
                        setImageResource(icon)
                        setColorFilter(ContextCompat.getColor(context, R.color.text_muted))
                        contentDescription = getString(label)
                        setBackgroundResource(R.drawable.bg_row)
                        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                        setPadding(px(9), px(9), px(9), px(9))
                        footerRow.addView(this, LinearLayout.LayoutParams(px(40), px(36)))
                    }
                    val copyButton = button(R.drawable.ic_copy, R.string.aichat_copy)
                    val speakButton = button(R.drawable.ic_volume, R.string.aichat_speak)
                    val redoButton = button(R.drawable.ic_refresh, R.string.aichat_redo)
                    footerRow.addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    column.addView(footerRow)
                    frame.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(side, px(4), side, px(2))
                    })
                    return Holder(frame, null, body, footer, footerRow, copyButton, speakButton, redoButton, files)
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
                    val column = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
                    val files = LinearLayout(parent.context).apply { orientation = LinearLayout.VERTICAL }
                    column.addView(files, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    column.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.END })
                    frame.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        setMargins(side, px(8), side, px(4))
                    })
                    return Holder(frame, tv, files = files)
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
                is AiChatItem.Status -> h.text!!.apply {
                    setOnTouchListener(null)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.TOOL_SP * s)
                    setOnClickListener(null)
                    setOnLongClickListener(null)
                    isClickable = false
                    isLongClickable = false
                    maxLines = 1
                    setText(if (item.thinking) R.string.aichat_reasoning else R.string.aichat_thinking)
                }
                is AiChatItem.Message -> {
                    val m = item.m
                    when {
                        m.isUser -> {
                            // An older PC has no small pictures: the names, as before.
                            val shown = chat?.extended == true
                            media.bind(h.files!!, if (shown) m.files.map { AiChatFile(it) } else emptyList(), end = true)
                            h.text!!.apply {
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, ChatRenderer.BODY_SP * s)
                                WebLinks.touch(this, ::openLink) { questionActions(m) }
                                val plain = if (shown || m.files.isEmpty()) m.text else listOf(m.text, AiChatView.attachLine(m.files)).filter { it.isNotBlank() }.joinToString("\n")
                                text = WebLinks.mark(context, plain)
                                visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
                            }
                            flash.bind(h.itemView, m.id)
                        }
                        else -> {
                            renderer.bind(h.body!!, m.text)
                            h.body.visibility = if (m.text.isBlank() && m.outputs.isNotEmpty()) View.GONE else View.VISIBLE
                            media.bind(h.files!!, m.outputs, end = false)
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
                                val speaking = reader.speaking == m.id
                                h.speakButton!!.setImageResource(if (speaking) R.drawable.ic_stop else R.drawable.ic_volume)
                                h.speakButton.contentDescription = getString(if (speaking) R.string.aichat_speak_stop else R.string.aichat_speak)
                                h.speakButton.setOnClickListener {
                                    val text = SpeechText.of(f.copy)
                                    if (mic?.active == true) Toast.makeText(this@AiChatActivity, R.string.aichat_voice_busy, Toast.LENGTH_SHORT).show()
                                    else if (text.isEmpty()) Toast.makeText(this@AiChatActivity, R.string.aichat_speak_nothing, Toast.LENGTH_SHORT).show()
                                    else reader.toggle(m.id, text)
                                }
                                val question = if (position == items.size - 1 && live?.running != true && chat?.extended == true) AiChatView.lastQuestion(rows) else null
                                h.redoButton!!.visibility = if (question != null) View.VISIBLE else View.GONE
                                h.redoButton.setOnClickListener {
                                    val a = api
                                    if (question != null && a != null && !sending) redo(a, question.id, null, emptyList())
                                }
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
            val shown = when {
                !open -> if (many || item.live) "$head  ▸" else head
                many -> "$head  ▾\n" + item.tools.joinToString("\n") { "· " + it.text }
                else -> item.tools[0].text
            }
            tv.text = WebLinks.mark(tv.context, shown)
            tv.maxLines = if (open) Int.MAX_VALUE else 1
            tv.ellipsize = if (open) null else TextUtils.TruncateAt.END
            tv.setOnClickListener {
                if (!expanded.add(item.key)) expanded.remove(item.key)
                notifyItemChanged(items.indexOf(item).takeIf { it >= 0 } ?: return@setOnClickListener)
            }
            WebLinks.touch(tv, ::openLink) { copy(item.tools.joinToString("\n") { it.text }) }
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
        private const val MENU_NEW = 8
        private const val MENU_EFFORT = 9
        private const val MENU_STYLE = 10
        private const val MENU_PROJECT = 11
        private const val MENU_VERSIONS = 12
        private const val MENU_QUESTIONS = 13
        private const val STATE_QUESTIONS = "questions"
        private const val EXTRA_FILES = "files"
        private const val EXTRA_OWN = "own"
        private const val EXTRA_TEXT = "text"
        const val EXTRA_PC_ID = "pcId"
        private const val STATE_SUGGESTED = "suggested"
        private const val STATE_SPOKEN = "spoken"
        private const val STATE_PHOTO = "photo"
        /** Must match file_paths.xml. */
        private const val PHOTO_DIR = "photos"
        private const val PHOTO_KEEP_MS = 24 * 3_600_000L
        private const val CHECK_MS = 8000L
        private const val RETRY_MS = 2000L
        private const val SAVE_TEXT_MS = 1000L
        private const val SCROLL_TO_END_PX = 1_000_000
        private const val MAX_ATTACH = 10

        fun intent(context: Context, id: String): Intent = Intent(context, AiChatActivity::class.java).putExtra(EXTRA_ID, id)

        /**
         * Opens with [files] ("files/a.txt", already in the chat's folder) attached and [text] in the message field;
         * [own]: see [com.neststudio.pocketshell.core.DraftFile].
         */
        fun intent(context: Context, id: String, files: List<String>, text: String?, own: Boolean): Intent =
            intent(context, id).putStringArrayListExtra(EXTRA_FILES, ArrayList(files)).putExtra(EXTRA_TEXT, text).putExtra(EXTRA_OWN, own)
    }
}
