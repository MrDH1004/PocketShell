package com.neststudio.pocketshell.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AgentList
import com.neststudio.pocketshell.core.BtwPanel
import com.neststudio.pocketshell.core.ConsoleHistory
import com.neststudio.pocketshell.core.ImageSizing
import com.neststudio.pocketshell.core.KeyMapper
import com.neststudio.pocketshell.core.Reflow
import com.neststudio.pocketshell.core.ServerMessage
import com.neststudio.pocketshell.core.SessionInfo
import com.neststudio.pocketshell.core.SpecialKey
import com.neststudio.pocketshell.core.TerminalLinks.Link
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.TerminalConnection
import com.termux.terminal.RemoteTerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Terminal screen (AC-15..18): Termux TerminalView backed by [RemoteTerminalSession] over a WebSocket.
 * - history session → POST resume first, then attach to the new session.
 * - external session → mirrors a console opened on the PC (fit to the PC console size).
 */
class TerminalActivity : AppCompatActivity() {

    private lateinit var terminalView: TerminalView
    private lateinit var zoom: ZoomPanLayout
    private lateinit var statusView: TextView
    private lateinit var titleView: TextView
    private lateinit var session: RemoteTerminalSession
    private var connection: TerminalConnection? = null
    private var api: ApiClient? = null

    private var sessionId = ""
    private var sessionKind = SessionInfo.KIND_HOST
    /** Between connect and replay-end: old output, whose clipboard copies (OSC 52) must not reach the phone clipboard. */
    private var replaying = false
    private var externalPid: Int? = null

    /** Size in cells reported by the view; null until the first layout. */
    private var viewCols = 0
    private var viewRows = 0
    private var resumed = false
    private var pcId = ""
    /** Someone else's PC shared this session with this phone (null = the phone's own PC). */
    private var guest: com.neststudio.pocketshell.core.ShareGrant? = null
    /** Shared for watching only: nothing is sent. */
    private var readOnly = false
    private lateinit var quickBar: LinearLayout
    private var quickPrompt: com.neststudio.pocketshell.core.AgentPrompt? = null
    /** What the AI CLI asks right now (last poll), shown as buttons only while [UiPrefs.quickReplies] is on. */
    private var askedPrompt: com.neststudio.pocketshell.core.AgentPrompt? = null
    /** The terminal's socket is open (set by the connection callbacks): otherwise typed messages are queued. */
    private var socketOpen = false
    /** The session as the PC last described it (state poll): its creation time tells it from a later one with the same id. */
    private var lastSnapshot: SessionInfo? = null
    /** The permission prompt this phone answered last (its buttons are not shown again). */
    private var answeredPromptId: String? = null
    private var statePoll: kotlinx.coroutines.Job? = null
    /** Chat view (⋮ → 채팅으로 보기): offered while the session runs Claude Code or Codex, shown instead of the terminal. */
    private var chat: ChatPane? = null
    private var chatOn = false
    private var chatOffered = false
    /** 내 질문 (⋮, while the session runs an AI CLI; never for a guest). */
    private var questionsOffered = false
    private val sessionQuestions by lazy { SessionQuestions(this, { api }, { sessionId }) }
    private var questions: QuestionsDialog? = null
    /** The chat view was opened by going to a question from the terminal: back returns there. */
    private val backToTerminal = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setChat(false, remember = false)
    }

    // Special key bar toggles.
    private var ctrlOn = false
    private var altOn = false
    private lateinit var ctrlButton: TextView
    private lateinit var altButton: TextView

    private lateinit var uiPrefs: UiPrefs
    /** New app version: floating pill under the top bar (the bottom is the key bar). */
    private val appUpdate = AppUpdateController(this, pillAtTop = true)
    private var fontSizeSp = UiPrefs.DEFAULT_FONT_SP
    private var typeface: Typeface = Typeface.MONOSPACE
    private var textPx = 0

    /** External console: lines scrolled off the PC window + the current window (scroll-back on the phone). */
    private val history = ConsoleHistory()
    /** Lines above the live bottom the user scrolled to (0 = live). */
    private var scroll = 0
    /** External console's row count from the last size notice (0 = unknown). */
    private var consoleRows = 0
    private var consoleCols = 0
    /** Phone grid (cols * 10000 + rows) the current screen content was drawn for; -1 forces a redraw. */
    private var drawnRows = 0
    private val main = Handler(Looper.getMainLooper())
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var pastingImage = false
    private val pickImage = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK)) { uris ->
        if (uris.isNotEmpty()) pasteImages(uris)
    }
    private var currentNetwork: Network? = null
    /** System speech recognizer (no RECORD_AUDIO needed here): the result is typed into the terminal, no Enter. */
    private val voiceInput = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
        if (text.isNotEmpty()) insertText(text)
    }
    private val adminFlow = AdminFlow(this)
    /** Admin terminal: its id at the PC (signed to type in it again after an app restart); null for a normal session. */
    private var adminSid: String? = null
    private var adminAttach: kotlinx.coroutines.Job? = null
    private var adminRefusedAt = 0L

    /** In-app voice input (tap to start, tap to stop); the system popup above stays the fallback without the mic permission. */
    private var dictation: VoiceDictation? = null
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        when {
            !granted -> startVoiceInput()
            micForPrompt -> promptMic?.start()
            else -> dictation?.start()
        }
    }
    /** The mic above the AI CLI's prompt, which also sends; null when watching only. */
    private var promptMic: PromptMic? = null
    /** The permission was asked for [promptMic]. */
    private var micForPrompt = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_terminal)
        findViewById<View>(R.id.root).applySystemInsets(includeIme = true)

        val app = application as PkshellApp
        // Opened from a notification: it names the PC, which may not be the one that was open last.
        intent.getStringExtra(EXTRA_PC_ID)?.let { id -> if (app.store.get(id) != null) app.select(id) }
        val pairing = app.pairing()
        val apiClient = app.api()
        if (pairing == null || apiClient == null) {
            startActivity(Intent(this, PairingActivity::class.java))
            finish()
            return
        }
        api = apiClient
        pcId = pairing.id
        guest = pairing.share
        readOnly = pairing.share?.readOnly == true
        quickBar = findViewById(R.id.quickBar)

        sessionId = intent.getStringExtra(EXTRA_ID).orEmpty()
        sessionKind = intent.getStringExtra(EXTRA_KIND) ?: SessionInfo.KIND_HOST
        externalPid = intent.getIntExtra(EXTRA_PID, -1).takeIf { it > 0 }

        titleView = findViewById(R.id.title)
        statusView = findViewById(R.id.status)
        terminalView = findViewById(R.id.terminal)
        zoom = findViewById(R.id.zoom)
        zoom.onOverscrollY = { terminalView.scrollByFinger(it) } // zoomed: dragging past the edge scrolls history
        // Pinch magnifies the picture (gallery zoom); the grid and the PC width change only with the font size
        // (view settings), which re-fits live.
        adminSid = intent.getStringExtra(EXTRA_ADMIN)
        titleView.text = titled(intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { sessionId })
        // Watching only: the keyboard never opens by itself (the window asks for it to be always visible otherwise).
        if (readOnly) window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)

        session = RemoteTerminalSession(TRANSCRIPT_ROWS, sessionClient, object : RemoteTerminalSession.Transport {
            override fun sendInput(data: ByteArray) {
                if (readOnly) return // watching only (the PC drops it too)
                if (scroll > 0) { // typing returns to the live view
                    scroll = 0
                    terminalView.resetRemoteOffset()
                    drawExternal()
                }
                if (adminSid != null && connection?.sealer == null) return attachAdmin()
                connection?.sendInput(data)
            }

            override fun onResize(columns: Int, rows: Int) {
                onViewResized(columns, rows)
            }
        })

        connection = TerminalConnection(apiClient.http, apiClient.hosts, pairing.port, pairing.token, com.neststudio.pocketshell.net.HandlerPoster, connectionListener) {
            if (viewCols > 0) viewCols to viewRows else 80 to 24
        }

        if (adminSid != null) showAsAdmin()

        terminalView.setTerminalViewClient(viewClient)
        terminalView.setLinkRanges(linkMarker)
        uiPrefs = UiPrefs(this)
        connection?.history = uiPrefs.terminalHistory
        terminalView.setScrollSensitivity(uiPrefs.scrollPercent / 100f)
        fontSizeSp = uiPrefs.fontSizeSp
        typeface = TerminalFont.of(uiPrefs.fontId).typeface(this)
        applyTextSize(spToPx(fontSizeSp))
        terminalView.setTypeface(typeface)
        terminalView.attachSession(session)
        terminalView.keepScreenOn = true

        buildKeyBar(findViewById(R.id.keyBar))
        findViewById<View>(R.id.keyboardButton).setOnClickListener { toggleKeyboard() }
        findViewById<View>(R.id.fitButton).setOnClickListener { resetSize() }
        applyFitButton()
        findViewById<View>(R.id.moreButton).setOnClickListener { showOptions(it) }
        findViewById<View>(R.id.filesButton).setOnClickListener { openFiles() }
        findViewById<View>(R.id.linkHistoryButton).setOnClickListener { showLinkHistory() }
        onBackPressedDispatcher.addCallback(this, backToTerminal)
        dictation = VoiceDictation(this, findViewById(R.id.voiceButton), findViewById(R.id.topBar)) { insertText(it) }
        findViewById<View>(R.id.voiceButton).setOnClickListener { onVoiceButton() }
        if (!readOnly) {
            promptMic = PromptMic(this, zoom, terminalView, promptMicHost)
            savedInstanceState?.getString(STATE_HELD_VOICE)?.let { promptMic?.hold(it, com.neststudio.pocketshell.core.VoiceSend.Why.LEFT) }
        }
        findViewById<View>(R.id.pasteImageButton).setOnClickListener {
            if (!pastingImage) {
                com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
                pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
        // A shared session on someone else's PC: their files stay theirs; watching only also means no input at all.
        if (guest != null) findViewById<View>(R.id.filesButton).visibility = View.GONE
        if (readOnly) {
            listOf(R.id.keyBar, R.id.keyboardButton, R.id.voiceButton, R.id.pasteImageButton).forEach { findViewById<View>(it).visibility = View.GONE }
        }

        if (sessionKind == SessionInfo.KIND_HISTORY) resumeHistory() else connection?.sessionId = sessionId
        if (savedInstanceState == null && !readOnly && adminSid == null) deliverShared()
        if (adminSid != null && connection?.sealer == null) main.post { attachAdmin() }
    }

    /** Red mark, sealed input. Only what the user types is sent: an image would be attached by a path the PC names. */
    private fun showAsAdmin() {
        titleView.apply {
            setTextColor(ContextCompat.getColor(context, R.color.diff_del))
            compoundDrawablePadding = (4 * resources.displayMetrics.density).toInt()
            setAdminShield(14)
        }
        findViewById<View>(R.id.pasteImageButton).visibility = View.GONE
        session.mMuteReplies = true
        connection?.admin = true
        connection?.sealer = AdminFlow.sealer(sessionId)
    }

    /** Admin terminal without its input key (the app was restarted): fingerprint or screen lock again, until then only the screen. */
    private fun attachAdmin() {
        val client = api ?: return
        val sid = adminSid ?: return
        if (adminAttach?.isActive == true || !session.isRunning) return
        adminAttach = lifecycleScope.launch {
            try {
                val s = adminFlow.attach(client, pcId, sessionId, sid)
                connection?.sealer = s
                if (s == null) Toast.makeText(this@TerminalActivity, R.string.admin_need_auth, Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Toast.makeText(this@TerminalActivity, e.message ?: getString(R.string.admin_err_open), Toast.LENGTH_LONG).show()
            } catch (e: org.json.JSONException) {
                Toast.makeText(this@TerminalActivity, R.string.admin_err_open, Toast.LENGTH_LONG).show()
            }
        }
    }

    /** The PC did not take what was typed: a new connection starts the count over; refused again at once, the key is wrong. */
    private fun onInputRefused() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - adminRefusedAt < ADMIN_REFUSED_TWICE_MS) {
            AdminFlow.forget(sessionId)
            connection?.sealer = null
            attachAdmin()
        } else connection?.reconnectNow()
        adminRefusedAt = now
    }

    /**
     * Opened from "share → PocketShell" ([ShareActivity]): the image is attached first (PC clipboard + Alt+V), then
     * the text is typed, without Enter. Both go over HTTP so they need not wait for the terminal connection.
     */
    private fun deliverShared() {
        val text = intent.getStringExtra(EXTRA_SHARE_TEXT)
        val image = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) intent.getParcelableExtra(EXTRA_SHARE_IMAGE, Uri::class.java)
        else @Suppress("DEPRECATION") (intent.getParcelableExtra(EXTRA_SHARE_IMAGE) as? Uri)
        val typeText: suspend () -> Unit = typeText@{
            val a = api ?: return@typeText
            if (text.isNullOrEmpty() || sessionId.isEmpty()) return@typeText
            val fitted = com.neststudio.pocketshell.core.ShareTargets.fit(text)
            try {
                // Lines for a plain shell would run one by one: asked first, like a paste.
                if (com.neststudio.pocketshell.core.PasteText.hasLines(fitted) && a.session(sessionId).let { it.agent == null && it.shell in LINE_SHELLS }) {
                    CommandSheet.askLines(this, fitted) { chosen ->
                        lifecycleScope.launch {
                            try { a.sendInput(sessionId, chosen.replace('\n', '\r'), false) }
                            catch (e: IOException) { showPasteError("${getString(R.string.share_text_failed)}: ${e.message}") }
                        }
                    }
                    return@typeText
                }
                a.sendInput(sessionId, fitted, false)
                val msg = if (fitted.length < text.length) getString(R.string.share_text_cut, fitted.length) else getString(R.string.share_text_sent)
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Log.w(TAG, "shared text not sent", e)
                showPasteError("${getString(R.string.share_text_failed)}: ${e.message}")
            }
        }
        when {
            image != null -> pasteImage(image, viaApi = true, then = typeText)
            text != null -> lifecycleScope.launch { typeText() }
        }
    }

    /** The key bar's '원래 크기로 맞춤' button, per [UiPrefs.showFitButton] (changed in settings or the ⋮ menu). */
    private fun applyFitButton() {
        findViewById<View>(R.id.fitButton).visibility = if (uiPrefs.showFitButton && !chatOn) View.VISIBLE else View.GONE
    }

    private fun showQuestions() {
        if (questions?.showing == true || sessionId.isEmpty()) return
        questions = QuestionsDialog(this, sessionQuestions::load, open = { q ->
            openChat()?.goTo(q.id, sessionQuestions.transcript) { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        }, reuse = { q ->
            // Into the chat view's box, not the terminal: there a line break or a waiting prompt could take it as an answer.
            openChat()?.write(com.neststudio.pocketshell.core.Questions.again(q))
            if (q.images == 0) Toast.makeText(this, R.string.questions_again_done, Toast.LENGTH_SHORT).show()
        }, ::onLink).also { it.show() }
    }

    /** The chat view for a question; from the terminal, back returns to it and the choice of view is not remembered. */
    private fun openChat(): ChatPane? {
        if (!chatOn) {
            setChat(true, remember = false)
            backToTerminal.isEnabled = true
        }
        return chat
    }

    /** The session runs an AI CLI (or stopped running one): offer the chat view, open it if that was the last choice. */
    private fun onAgentKnown(offered: Boolean) {
        chatOffered = offered
        if (offered && uiPrefs.chatView && !chatOn) setChat(true, remember = false)
        else if (!offered && chatOn) setChat(false, remember = false)
    }

    /** Shows the chat view ([on]) or the terminal; [remember] = the person chose it (the next AI session opens that way). */
    private fun setChat(on: Boolean, remember: Boolean) {
        if (remember) uiPrefs.chatView = on
        backToTerminal.isEnabled = false
        if (on == chatOn) return
        chatOn = on
        val pane = findViewById<View>(R.id.chatPane)
        val c = chat ?: ChatPane(this, pane, { api }, { sessionId }, readOnly, { socketOpen }, { text -> queueMessage(text, enter = true, source = "chat") }, guest == null, ::onLink).also { chat = it }
        pane.visibility = if (on) View.VISIBLE else View.GONE
        zoom.visibility = if (on) View.GONE else View.VISIBLE
        findViewById<View>(R.id.keyBarScroll).visibility = if (on) View.GONE else View.VISIBLE
        if (!readOnly) listOf(R.id.keyboardButton, R.id.voiceButton).forEach { findViewById<View>(it).visibility = if (on) View.GONE else View.VISIBLE }
        if (on) {
            dictation?.cancel()
            promptMic?.leave()
        }
        applyFitButton()
        showQuickReplies(quickShown()) // a permission banner also shows in the chat view
        val imm = getSystemService(InputMethodManager::class.java)
        if (on) {
            // The terminal asks for the keyboard all the time; the chat view only when its box is tapped.
            imm?.hideSoftInputFromWindow(terminalView.windowToken, 0)
            terminalView.clearFocus()
            window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            c.showLoading()
            if (resumed) c.start()
        } else {
            c.stop()
            val keyboard = if (readOnly) android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN else android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            window.setSoftInputMode(keyboard or android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (!readOnly) terminalView.requestFocus()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (viewOptionsOpened) {
            viewOptionsOpened = false
            applyViewSettings() // back from 폰트·크기 / 스크롤 감도
        }
        applyFitButton()
        registerNetworkCallback()
        appUpdate.autoCheck()
        // AC-18: reconnect immediately when coming back (screen on / app switch).
        maybeConnect()
        if (!readOnly && !chatOn) terminalView.requestFocus()
        if (chatOn) chat?.start()
        // Looking at the session: its "stopped" notification is answered by being here.
        com.neststudio.pocketshell.notify.Foreground.enter(pcId, sessionId)
        rememberScreen()
        getSystemService(android.app.NotificationManager::class.java)
            ?.cancel(com.neststudio.pocketshell.notify.AgentWatchService.notificationId(pcId, sessionId))
        startStatePoll()
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        dictation?.cancel()
        promptMic?.leave()
        rememberScreen()
        com.neststudio.pocketshell.notify.Foreground.leave(pcId, sessionId)
        statePoll?.cancel()
        statePoll = null
        chat?.stop()
    }

    /**
     * What a fresh start reopens ([com.neststudio.pocketshell.core.LastScreen]): this session while it is shown; once
     * closed, the PC's list below it, or nothing when this was the app's last screen (backed out of the app).
     */
    private fun rememberScreen() {
        if (pcId.isEmpty()) return
        uiPrefs.lastScreen = when {
            !isFinishing -> com.neststudio.pocketshell.core.LastScreen(pcId, sessionId.ifEmpty { null })
            isTaskRoot -> null
            else -> com.neststudio.pocketshell.core.LastScreen(pcId, null)
        }
    }

    // ---------------------------------------------------------------- quick replies (DESIGN.md §14)

    /** Asks the host what the AI CLI is doing every [STATE_POLL_MS] and offers its choices as buttons while it waits. */
    private fun startStatePoll() {
        statePoll?.cancel()
        if (sessionKind == SessionInfo.KIND_HISTORY) return
        statePoll = lifecycleScope.launch {
            while (true) {
                val client = api
                if (client != null && sessionId.isNotEmpty()) {
                    try {
                        val s = client.session(sessionId)
                        lastSnapshot = s
                        // Chat, questions and answering go through the PC's server: not for admin terminals.
                        val offers = s.state == SessionInfo.STATE_RUNNING && adminSid == null
                        onAgentKnown(offers && com.neststudio.pocketshell.core.ChatView.offered(s.agent))
                        questionsOffered = guest == null && offers && s.agent != null
                        refreshCode(s.agentState.orEmpty().takeIf { offers && com.neststudio.pocketshell.core.ChatView.offered(s.agent) })
                        askedPrompt = s.prompt.takeIf { offers && s.agentState == com.neststudio.pocketshell.core.AgentState.WAITING }
                        showQuickReplies(quickShown())
                    } catch (e: IOException) {
                        // offline or the session ended: the connection status already says so
                    } catch (e: org.json.JSONException) {
                    }
                }
                delay(STATE_POLL_MS)
            }
        }
    }

    /** The session's name, marked when it is shared with this phone for watching only. */
    private fun titled(name: CharSequence): String = if (readOnly) "$name · " + getString(R.string.guest_view_only)
        else if (adminSid != null) getString(R.string.admin_badge) + " · " + name else name.toString()

    /**
     * The prompt to offer as buttons: with [UiPrefs.quickReplies] on, and a permission prompt also in the chat view
     * (its 허용 / 거부 banner). One this phone just answered is not offered again by a poll that was already under way.
     */
    private fun quickShown(): com.neststudio.pocketshell.core.AgentPrompt? =
        askedPrompt?.takeIf { (uiPrefs.quickReplies || (chatOn && it.answerable)) && (it.id.isEmpty() || it.id != answeredPromptId) }

    /**
     * 허용 / 항상 허용 / 거부: the PC types the choice only if the session still waits on [promptId] with the same screen,
     * once (a second answer is refused there too); a refusal is said, nothing is retried.
     */
    private fun answerPrompt(promptId: String, option: Int) {
        val client = api ?: return
        answeredPromptId = promptId
        // Its notification is answered too: no second tap there.
        getSystemService(android.app.NotificationManager::class.java)
            ?.cancel(com.neststudio.pocketshell.notify.AgentWatchService.notificationId(pcId, sessionId))
        lifecycleScope.launch {
            try {
                client.answerPrompt(sessionId, promptId, option)
            } catch (e: com.neststudio.pocketshell.net.ApiException) {
                Toast.makeText(this@TerminalActivity, com.neststudio.pocketshell.core.PromptAnswerText.failure(e.code, e.message), Toast.LENGTH_LONG).show()
            } catch (e: IOException) {
                Toast.makeText(this@TerminalActivity, com.neststudio.pocketshell.core.PromptAnswerText.failure(null, e.message), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showQuickReplies(prompt: com.neststudio.pocketshell.core.AgentPrompt?) {
        if (readOnly) return
        // A shared session: no approving someone else's agent (the PC refuses it too).
        if (guest != null && prompt?.permission != null) return showQuickReplies(null)
        if (prompt == quickPrompt) return
        quickPrompt = prompt
        quickBar.removeAllViews()
        if (prompt == null) {
            quickBar.visibility = View.GONE
            return
        }
        val d = resources.displayMetrics.density
        fun button(label: String, action: () -> Unit) = TextView(this).apply {
            text = label
            setTextColor(ContextCompat.getColor(context, R.color.keybar_text))
            textSize = 15f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_keycap)
            minHeight = (48 * d).toInt()
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
            isClickable = true
            isFocusable = true
            setOnClickListener {
                action()
                showQuickReplies(null) // answered: the bar goes at once, the next poll confirms
            }
            quickBar.addView(this, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = (6 * d).toInt()
            })
        }
        val permission = prompt.permission?.takeIf { prompt.answerable }
        if (permission != null && permission.summary.isNotBlank()) {
            quickBar.addView(TextView(this).apply {
                text = permission.summary
                setTextColor(ContextCompat.getColor(context, R.color.keybar_text))
                typeface = android.graphics.Typeface.MONOSPACE
                textSize = 12f
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding((4 * d).toInt(), 0, (4 * d).toInt(), (6 * d).toInt())
            })
        }
        if (prompt.question.isNotBlank()) {
            quickBar.addView(TextView(this).apply {
                text = prompt.question
                setTextColor(ContextCompat.getColor(context, R.color.attention))
                textSize = 13f
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding((4 * d).toInt(), 0, (4 * d).toInt(), (6 * d).toInt())
            })
        }
        if (permission != null) {
            for (b in permission.buttons()) button(b.label) { answerPrompt(prompt.id, b.option) }
            quickBar.visibility = View.VISIBLE
            return
        }
        prompt.options.forEachIndexed { i, o ->
            button("${i + 1}.  ${o.label}") {
                val bytes = o.key.toByteArray(Charsets.UTF_8)
                if (bytes.isNotEmpty()) session.write(bytes, 0, bytes.size)
                // Enter goes separately, a moment later: a TUI reading keys and Enter in one chunk may take it for a paste.
                if (o.enter) main.postDelayed({ sendSpecial(SpecialKey.ENTER) }, if (bytes.isEmpty()) 0L else ENTER_DELAY_MS)
                terminalView.resetImeLine()
            }
        }
        button(getString(R.string.quick_reply_escape)) { sendSpecial(SpecialKey.ESC) }
        quickBar.visibility = View.VISIBLE
    }

    // ---------------------------------------------------------------- saved phrases

    /** The user's phrases as a menu on [anchor]: a tap types the phrase into the input line without Enter. */
    private fun showSnippets(anchor: View) {
        val snippets = uiPrefs.snippets
        val menu = android.widget.PopupMenu(this, anchor)
        snippets.forEachIndexed { i, s -> menu.menu.add(0, i, i, s) }
        if (snippets.isEmpty()) menu.menu.add(0, SNIPPET_NONE, 0, R.string.snippets_empty).isEnabled = false
        menu.menu.add(1, SNIPPET_EDIT, snippets.size + 1, R.string.snippets_edit)
        androidx.core.view.MenuCompat.setGroupDividerEnabled(menu.menu, true)
        menu.setOnMenuItemClickListener {
            if (it.itemId == SNIPPET_EDIT) editSnippets() else snippets.getOrNull(it.itemId)?.let(::sendSnippet)
            true
        }
        menu.show()
    }

    /** Types the phrase into the input line and waits: the user edits or sends it with Enter. */
    private fun sendSnippet(text: String) = pasteText(text) { typeSnippet(it) }

    private fun typeSnippet(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        session.write(bytes, 0, bytes.size)
        terminalView.resetImeLine()
    }

    /** All phrases in one text field, one per line. */
    private fun editSnippets() {
        val d = resources.displayMetrics.density
        val input = android.widget.EditText(this).apply {
            setText(com.neststudio.pocketshell.core.Snippets.toText(uiPrefs.snippets))
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
            gravity = android.view.Gravity.TOP
        }
        val hint = TextView(this).apply {
            setText(R.string.snippets_edit_hint)
            setPadding(0, 0, 0, (8 * d).toInt())
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0)
            addView(hint)
            addView(input)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.snippets_title)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                uiPrefs.snippets = com.neststudio.pocketshell.core.Snippets.parse(input.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun plainText(): String = if (sessionKind == SessionInfo.KIND_EXTERNAL) history.plainText()
        else com.neststudio.pocketshell.core.TerminalText.join(terminalView.mEmulator?.screen?.transcriptText.orEmpty().split('\n'))

    /** ⋮ 최근 출력으로 챗: the last lines as a file of a chat. */
    private fun chatWithOutput() {
        val text = com.neststudio.pocketshell.core.ChatSource.recentLines(plainText())
        if (text.isBlank()) Toast.makeText(this, R.string.chatwith_no_output, Toast.LENGTH_SHORT).show()
        else ChatWith.start(this, ChatWith.Item.Text(text, "terminal"))
    }

    /** Screen and history as text in [TerminalTextActivity]: select / copy, or search when [search]. */
    private fun openText(search: Boolean) {
        val text = plainText()
        if (text.isBlank()) {
            Toast.makeText(this, R.string.term_search_none, Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(TerminalTextActivity.intent(
            this, titleView.text.toString(), text, search,
            columns = if (sessionKind == SessionInfo.KIND_EXTERNAL) consoleCols else terminalView.mEmulator?.mColumns ?: 0,
            session = sessionId, files = guest == null,
        ))
    }

    override fun onStop() {
        super.onStop()
        unregisterNetworkCallback()
        connection?.disconnect()
        setStatus("연결 끊김 (백그라운드)")
    }

    override fun onDestroy() {
        super.onDestroy()
        dictation?.release()
        promptMic?.release()
        main.removeCallbacksAndMessages(null)
        connection?.disconnect()
    }

    // ---------------------------------------------------------------- connection

    private fun maybeConnect() {
        val c = connection ?: return
        if (!resumed || viewCols == 0 || c.sessionId.isEmpty()) return
        c.connectNow()
    }

    private fun applyTextSize(px: Int) {
        textPx = px
        terminalView.setTextSize(px) // re-measures synchronously → onViewResized if the cell grid changed
    }

    /**
     * ⋮ top-bar menu as a bottom sheet: the session (full title, connection and size — the top bar truncates them),
     * then grouped rows: 도구 / 이 세션 / 화면. Switches flip in place; other rows close the sheet first.
     */
    private fun showOptions(anchor: View) {
        val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val d = resources.displayMetrics.density
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (d * 8).toInt(), 0, (d * 24).toInt())
        }
        fun render() {
            box.removeAllViews()
            box.addView(TextView(this).apply {
                text = titleView.text
                textSize = 16f
                maxLines = 2
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
                setPadding((d * 20).toInt(), (d * 12).toInt(), (d * 20).toInt(), (d * 2).toInt())
            })
            val info = statusView.text.toString().split(" · ").filter { it.isNotBlank() }.joinToString(" · ")
            if (info.isNotEmpty()) box.addView(TextView(this).apply {
                text = info
                textSize = 12f
                setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                setPadding((d * 20).toInt(), 0, (d * 20).toInt(), 0)
            })
            val cards = SettingsCards(this, box)
            fun go(run: () -> Unit) { sheet.dismiss(); run() }
            cards.section(getString(R.string.term_options_tools)) {
                if (questionsOffered) row(getString(R.string.questions_title), null, icon = R.drawable.ic_history) { go { showQuestions() } }
                row(getString(R.string.term_select_copy), null) { go { openText(search = false) } }
                row(getString(R.string.term_search), null) { go { openText(search = true) } }
                if (guest == null) row(getString(R.string.chatwith_output), null) { go { chatWithOutput() } }
                // Someone else's PC: its project stays theirs.
                if (guest == null && sessionKind != SessionInfo.KIND_HISTORY) row(getString(R.string.git_menu), null) { go { openGit() } }
                if (!readOnly) row(getString(R.string.snippets_title), null) { go { showSnippets(anchor) } }
                val queued = com.neststudio.pocketshell.data.OutboxStore.items(this@TerminalActivity, pcId).size
                if (queued > 0) row(getString(R.string.outbox_menu, queued), null) { go { OutboxDialog.show(this@TerminalActivity, pcId) } }
            }
            cards.section(getString(R.string.term_options_session)) {
                if (chatOffered) row(getString(if (chatOn) R.string.chat_show_terminal else R.string.chat_show), getString(if (chatOn) R.string.chat_show_terminal_sub else R.string.chat_show_sub)) {
                    go { setChat(!chatOn, remember = true) }
                }
                if (!readOnly) switchRow(getString(R.string.quick_reply_toggle), null, uiPrefs.quickReplies) {
                    uiPrefs.quickReplies = !uiPrefs.quickReplies
                    showQuickReplies(quickShown())
                    render()
                }
                if (sessionKind != SessionInfo.KIND_HISTORY && pcId.isNotEmpty() && sessionId.isNotEmpty()) {
                    switchRow(getString(R.string.term_options_notify), getString(R.string.term_options_notify_sub), !uiPrefs.isMuted(pcId, sessionId)) {
                        uiPrefs.setMuted(pcId, sessionId, !uiPrefs.isMuted(pcId, sessionId))
                        render()
                    }
                }
            }
            cards.section(getString(R.string.term_options_screen)) {
                switchRow(getString(R.string.fit_screen), null, uiPrefs.showFitButton) {
                    uiPrefs.showFitButton = !uiPrefs.showFitButton
                    applyFitButton()
                    render()
                }
                row(getString(R.string.view_font_title), ViewOptionsActivity.fontSummary(uiPrefs, this@TerminalActivity)) {
                    go {
                        val note = if (sessionKind == SessionInfo.KIND_EXTERNAL) getString(R.string.view_external_note) else null
                        viewOptionsOpened = true
                        startActivity(ViewOptionsActivity.intent(this@TerminalActivity, ViewOptionsActivity.MODE_FONT, note))
                    }
                }
                row(getString(R.string.view_scroll_name), "${uiPrefs.scrollPercent}%") {
                    go {
                        viewOptionsOpened = true
                        startActivity(ViewOptionsActivity.intent(this@TerminalActivity, ViewOptionsActivity.MODE_SCROLL))
                    }
                }
                if (!readOnly) row(getString(R.string.keybar_settings), null) { go { showKeyBarSettings() } }
            }
        }
        render()
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
        // Sideways the collapsed sheet would show its title only.
        if (resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) {
            sheet.behavior.skipCollapsed = true
            sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        }
        sheet.show()
    }

    /** Opens the file browser where it was left in this session; the first time at its current folder (asked fresh). */
    private fun openFiles() = withSessionFolder { cwd ->
        // A PC console's id is its process number, used again by other windows later: its folder tells them apart.
        val key = if (sessionId.startsWith("ext-")) "$sessionId $cwd" else sessionId
        startActivity(FileBrowserActivity.sessionIntent(this@TerminalActivity, key, cwd, titleView.text.toString()))
    }

    /** The session's project changes (git), for the folder the shell is in now. */
    private fun openGit() = withSessionFolder { cwd ->
        startActivity(GitChangesActivity.intent(this@TerminalActivity, cwd, titleView.text.toString()))
    }

    /** Runs [then] with the session's current folder, asked fresh (the shell may have cd'd). */
    private fun withSessionFolder(then: (String) -> Unit) {
        val a = api ?: return
        val id = sessionId
        lifecycleScope.launch {
            val cwd = PcLinks.sessionFolder(a, id)
            if (cwd == null) {
                Toast.makeText(this@TerminalActivity, R.string.files_no_folder, Toast.LENGTH_LONG).show()
                return@launch
            }
            then(cwd)
        }
    }

    /** Top-bar button: undo the pinch zoom (1x, picture back in place) and go back to the saved font size. */
    private fun resetSize() {
        zoom.reset()
        fontSizeSp = uiPrefs.fontSizeSp
        refit()
    }

    /** Settings dialog changed the size or font: apply both (refitting an external console); the pinch zoom is kept. */
    /** 폰트·크기 / 스크롤 감도 screen was opened from ⋮: apply what changed when this screen shows again. */
    private var viewOptionsOpened = false

    private fun applyViewSettings() {
        fontSizeSp = uiPrefs.fontSizeSp
        typeface = TerminalFont.of(uiPrefs.fontId).typeface(this)
        terminalView.setTypeface(typeface)
        terminalView.setScrollSensitivity(uiPrefs.scrollPercent / 100f)
        refit()
    }

    /**
     * The user's font size, for every session kind. An external console keeps the PC window's size, but the phone
     * does not mirror it: its rows are re-flowed to the phone's columns (ConsoleHistory/Reflow, DESIGN §8).
     */
    private fun refit() {
        if (sessionKind == SessionInfo.KIND_EXTERNAL) fitExternal() else applyTextSize(spToPx(fontSizeSp))
        scroll = 0
        terminalView.resetRemoteOffset()
        drawnRows = -1
        redrawIfRowsChanged()
    }

    /** External console: the column count rows are laid out at (Reflow.fitCols), 0 = the view's columns. */
    private var reflowCols = 0
    /** View width [fitExternal] measured for (re-measured when it changes, e.g. rotation). */
    private var fittedWidth = 0

    private fun layoutCols(): Int = if (reflowCols in 1..viewCols) reflowCols else viewCols

    /**
     * External console font: the user's size, shrunk a little (Reflow.MAX_SHRINK at most) when that makes full PC
     * rows split into whole phone lines instead of leaving a few stray characters on an extra line. Columns are
     * measured the same way as TerminalRenderer: floor(width / width of "X").
     */
    private fun fitExternal() {
        val userPx = spToPx(fontSizeSp)
        val width = terminalView.width
        if (width <= 0 || consoleCols <= 0) {
            reflowCols = 0
            applyTextSize(userPx)
            return
        }
        fittedWidth = width
        val face = typeface
        val paint = Paint().apply { typeface = face; isAntiAlias = true }
        fun colsAt(px: Int): Int {
            paint.textSize = px.toFloat()
            return (width / paint.measureText("X")).toInt()
        }
        val phoneCols = colsAt(userPx)
        if (consoleCols < phoneCols) {
            // A PC window narrower than the phone: its programs (Claude Code diffs, tables) wrap at the PC width
            // themselves, which no re-flow can undo. Grow the font (up to Reflow.MAX_GROW) so those rows fill the
            // phone's width instead of leaving the right side empty.
            var px = userPx
            while (px < userPx * Reflow.MAX_GROW && colsAt(px + 1) >= consoleCols) px++
            if (colsAt(px) > consoleCols) {
                // The user's font is much smaller than the PC width needs (set small in view settings): keep it and re-flow the PC's
                // text to the phone's columns (wrapped paragraphs joined, then wrapped at the phone width) instead of
                // leaving the PC's 48 columns in part of the screen.
                reflowCols = 0
                px = userPx
            } else {
                reflowCols = consoleCols
            }
            if (px != textPx) {
                applyTextSize(px)
                drawnRows = -1
            }
            return
        }
        val target = Reflow.fitCols(consoleCols, phoneCols)
        var px = userPx
        while (px > MIN_TEXT_PX && colsAt(px) < target) px--
        reflowCols = target
        if (px != textPx) {
            applyTextSize(px)
            drawnRows = -1
        }
    }

    /** Draws (history + window) for the current phone rows and scroll position (external consoles). */
    private fun drawExternal() {
        if (!history.hasFrame) return
        val out = history.render(viewRows, scroll, layoutCols())
        session.appendRemoteOutput(out, 0, out.size)
        updateExternalStatus()
    }

    private fun updateExternalStatus() {
        if (consoleRows <= 0) return
        val where = if (scroll > 0) "기록 ${scroll}줄 위 (아래로 밀면 실시간)" else "화면 ${viewCols}×${viewRows}"
        setStatus("연결됨 · PC ${consoleCols}×${consoleRows} · $where")
    }

    /** The PC sends a frame only when its console changes: redraw after the phone's grid changed. */
    private fun redrawIfRowsChanged() {
        val grid = viewCols * 10_000 + viewRows
        if (grid == drawnRows) return
        drawnRows = grid
        if (sessionKind == SessionInfo.KIND_EXTERNAL) drawExternal()
    }

    private fun onViewResized(cols: Int, rows: Int) {
        // View size changed (keyboard shown/hidden, rotation, font): re-flow an external console to the new grid.
        if (sessionKind == SessionInfo.KIND_EXTERNAL) main.post {
            if (terminalView.width != fittedWidth && consoleCols > 0) fitExternal() // width changed (rotation)
            redrawIfRowsChanged()
        }
        val first = viewCols == 0
        viewCols = cols
        viewRows = rows
        if (sessionKind != SessionInfo.KIND_EXTERNAL && cols > 0 && rows > 0) uiPrefs.lastGrid = cols to rows
        if (first) maybeConnect() else connection?.sendResize(cols, rows)
    }

    private val connectionListener = object : TerminalConnection.Listener {
        override fun onConnected(host: String) {
            socketOpen = true
            if (!readOnly) com.neststudio.pocketshell.data.OutboxStore.flushLater(this@TerminalActivity, pcId)
            // The server replays the whole output.vt after hello: start from a blank emulator.
            session.resetForReplay() // external history survives reconnects (same console)
            replaying = true
            terminalView.onScreenUpdated()
            setStatus("연결됨 · $host · 재생 중…")
            // The size in the URL may be stale if the view changed while connecting.
            connection?.sendResize(viewCols, viewRows)
        }

        override fun onOutput(bytes: ByteArray) {
            if (sessionKind == SessionInfo.KIND_EXTERNAL) {
                val shifted = history.accept(bytes)
                if (shifted >= 0) {
                    if (scroll > 0) scroll += history.wrappedCount(shifted, layoutCols()) // keep the lines the user is reading in place
                    drawnRows = viewCols * 10_000 + viewRows
                    drawExternal()
                    return
                }
            }
            session.appendRemoteOutput(bytes, 0, bytes.size)
        }

        override fun onControl(message: ServerMessage) {
            when (message) {
                is ServerMessage.Hello -> message.session?.let { s ->
                    if (s.adminSid != null && adminSid == null) { // opened from a notification, which does not know
                        adminSid = s.adminSid
                        showAsAdmin()
                        if (connection?.sealer == null) attachAdmin()
                    }
                    titleView.text = titled(s.displayTitle)
                }
                is ServerMessage.Size -> {
                    if (sessionKind == SessionInfo.KIND_EXTERNAL) {
                        consoleRows = message.rows
                        consoleCols = message.cols
                        history.pcCols = message.cols
                        fitExternal()
                        drawnRows = -1 // new PC size: lay the rows out again
                        redrawIfRowsChanged()
                    }
                    setStatus("연결됨 · PC ${message.cols}×${message.rows} · 화면 ${viewCols}×${viewRows}")
                }
                is ServerMessage.History -> {
                    history.replaceHistory(message.lines)
                    drawnRows = -1
                    redrawIfRowsChanged()
                }
                is ServerMessage.ReplayEnd -> {
                    replaying = false
                    promptMic?.onScreenChanged()
                    typePending()
                    setStatus("연결됨 · 화면 ${viewCols}×${viewRows}")
                }
                is ServerMessage.InputRefused -> onInputRefused()
                is ServerMessage.Exit -> {
                    AdminFlow.forget(sessionId)
                    connection?.autoReconnect = false
                    session.markExited(message.code, "\r\n\u001b[0m[세션 종료 (코드 ${message.code})]\r\n")
                    setStatus("세션 종료 (코드 ${message.code})")
                }
                is ServerMessage.Unknown -> Log.d(TAG, "unknown control message: ${message.type}")
            }
        }

        override fun onReconnectScheduled(delayMillis: Long, reason: String) {
            socketOpen = false
            setStatus("연결 끊김: $reason · ${delayMillis / 1000}초 후 재연결")
        }

        override fun onFatal(reason: String, authFailure: Boolean) {
            socketOpen = false
            // A shared session: the token ending means the share ended (time up, stopped, session closed).
            val text = if (authFailure && guest != null) getString(R.string.guest_ended) else reason
            setStatus(text)
            Toast.makeText(this@TerminalActivity, text, Toast.LENGTH_LONG).show()
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post {
                    val previous = currentNetwork
                    currentNetwork = network
                    // AC-18: the default network changed (Wi-Fi <-> mobile, Tailscale up): the old socket is
                    // bound to the previous network, so reconnect right away instead of waiting for a timeout.
                    if (previous != null && previous != network) connection?.reconnectNow() else maybeConnect()
                }
            }

            override fun onLost(network: Network) {
                main.post { if (currentNetwork == network) currentNetwork = null }
            }
        }
        cm.registerDefaultNetworkCallback(cb)
        networkCallback = cb
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        networkCallback = null
        currentNetwork = null
    }

    private fun resumeHistory() {
        val a = api ?: return
        setStatus("이전 세션 재개 중…")
        lifecycleScope.launch {
            try {
                val s = a.resume(sessionId)
                switchTo(s)
            } catch (e: IOException) {
                setStatus(getString(R.string.err_resume, e.message.orEmpty()))
            } catch (e: org.json.JSONException) {
                setStatus(getString(R.string.err_resume, getString(R.string.err_hint_update_pc)))
            }
        }
    }

    private fun switchTo(s: SessionInfo) {
        promptMic?.leave()
        dictation?.cancel() // the words heard so far belong to the session they were spoken to
        sessionId = s.id
        sessionKind = s.kind
        titleView.text = titled(s.displayTitle)
        if (resumed) startStatePoll() // a resumed history entry is live now: AI state, chat view
        val c = connection ?: return
        if (resumed && viewCols > 0) c.switchSession(s.id) else c.sessionId = s.id
    }

    /**
     * Sends the picked image to the PC clipboard, then Alt+V (ESC v) on this session: Claude Code attaches the
     * clipboard image as [Image #N], the same as pressing Alt+V at the PC.
     */
    /**
     * Several picked images, one after another: the PC clipboard holds one image, so the next is set only after
     * Claude Code has taken the previous one (a new [Image #N] on screen, or [NEXT_IMAGE_WAIT_MS] at most).
     */
    private fun pasteImages(uris: List<Uri>) {
        if (uris.size == 1 || connection == null) return pasteImage(uris[0]) // no session for Alt+V: the first only
        val a = api ?: return
        pastingImage = true
        lifecycleScope.launch {
            var sent = 0
            try {
                for ((i, uri) in uris.withIndex()) {
                    Toast.makeText(this@TerminalActivity, getString(R.string.images_sending, i + 1, uris.size), Toast.LENGTH_SHORT).show()
                    val (png, jpeg) = withContext(Dispatchers.IO) { encodeImage(uri) }
                    val path = a.postClipboardImage(png, jpeg)
                    val before = imageMarks()
                    val c = connection ?: break
                    c.sendInput(if (path != null) "$path ".toByteArray() else KeyMapper.encodeCodePoint('v'.code, ctrl = false, alt = true))
                    sent++
                    if (i < uris.size - 1) {
                        val end = System.currentTimeMillis() + NEXT_IMAGE_WAIT_MS
                        delay(MIN_IMAGE_GAP_MS)
                        while (imageMarks() <= before && System.currentTimeMillis() < end) delay(150)
                        delay(MIN_IMAGE_GAP_MS)
                    }
                }
                Toast.makeText(this@TerminalActivity, getString(R.string.images_pasted, sent), Toast.LENGTH_SHORT).show()
            } catch (e: com.neststudio.pocketshell.net.ApiException) {
                Log.w(TAG, "image paste failed", e)
                if (e.code == 423) showPcLocked() else showPasteError(getString(R.string.images_partial, sent, uris.size) + NL + "${e.javaClass.simpleName}: ${e.message}")
            } catch (e: IOException) {
                Log.w(TAG, "image paste failed", e)
                showPasteError(getString(R.string.images_partial, sent, uris.size) + NL + "${e.javaClass.simpleName}: ${e.message}")
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "image paste failed", e)
                showPasteError(getString(R.string.images_partial, sent, uris.size) + NL + "이미지가 너무 큽니다 (메모리 부족)")
            } catch (e: SecurityException) {
                Log.w(TAG, "image paste failed", e)
                showPasteError(getString(R.string.images_partial, sent, uris.size) + NL + "이미지 파일 접근 권한이 없습니다: ${e.message}")
            } finally {
                pastingImage = false
            }
        }
    }

    /** How many "[Image #" marks the screen and history show (Claude Code adds one per attached image). */
    private fun imageMarks(): Int =
        com.neststudio.pocketshell.core.ImageSizing.countMarks(terminalView.mEmulator?.screen?.transcriptText.orEmpty())

    private fun pasteImage(uri: Uri, viaApi: Boolean = false, then: (suspend () -> Unit)? = null) {
        val a = api ?: return
        pastingImage = true
        Toast.makeText(this, "이미지를 PC로 보내는 중…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                val (png, jpeg) = withContext(Dispatchers.IO) { encodeImage(uri) }
                val path = a.postClipboardImage(png, jpeg) // non-null: PC clipboard blocked, image saved as a file there
                val c = connection
                if (viaApi && sessionId.isNotEmpty()) {
                    // Shared from another app: the terminal may still be connecting, so Alt+V goes over HTTP.
                    a.sendInput(sessionId, if (path != null) "$path " else "v", false)
                    Toast.makeText(this@TerminalActivity, "이미지를 붙였습니다 (${png.size / 1024} KB)", Toast.LENGTH_SHORT).show()
                } else if (c == null) {
                    Toast.makeText(this@TerminalActivity, "PC 클립보드에 넣었습니다 (세션 연결 없음: PC에서 Alt+V)", Toast.LENGTH_LONG).show()
                } else {
                    c.sendInput(if (path != null) "$path ".toByteArray() else KeyMapper.encodeCodePoint('v'.code, ctrl = false, alt = true))
                    val note = if (path != null) " (PC 클립보드 사용 불가: 파일 경로로 전달)" else ""
                    Toast.makeText(this@TerminalActivity, "이미지를 붙였습니다 (${png.size / 1024} KB)$note", Toast.LENGTH_SHORT).show()
                }
            } catch (e: com.neststudio.pocketshell.net.ApiException) {
                Log.w(TAG, "image paste failed", e)
                if (e.code == 423) showPcLocked() else showPasteError("${e.javaClass.simpleName}: ${e.message}")
            } catch (e: IOException) {
                Log.w(TAG, "image paste failed", e)
                showPasteError("${e.javaClass.simpleName}: ${e.message}")
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "image paste failed", e)
                showPasteError("이미지가 너무 큽니다 (메모리 부족)")
            } catch (e: SecurityException) {
                Log.w(TAG, "image paste failed", e)
                showPasteError("이미지 파일 접근 권한이 없습니다: ${e.message}")
            } finally {
                pastingImage = false
                // A shared image is a cache copy made by ShareActivity: done with it.
                if (viaApi && uri.scheme == "file") uri.path?.let { java.io.File(it).delete() }
            }
            then?.invoke()
        }
    }

    /** The PC session is locked (host answered 423): the clipboard cannot be used until someone unlocks it. */
    private fun showPcLocked() {
        if (isFinishing) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.err_paste_title)
            .setMessage(R.string.pc_locked_msg)
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    /** Shown in a dialog (not a toast) so the whole reason stays readable and can be reported. */
    private fun showPasteError(reason: String) {
        if (isFinishing) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.err_paste_title)
            .setMessage(getString(R.string.retry_connect_hint) + ErrorText.cause(this, reason))
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    /**
     * PNG (lossless, best for screenshots); a photo whose PNG is larger than [MAX_PNG_BYTES] is sent as JPEG instead
     * (a 2560 px photo is ~10 MB as PNG, under 1 MB as JPEG). Returns (bytes, isJpeg).
     */
    private fun encodeImage(uri: Uri): Pair<ByteArray, Boolean> {
        val png = encodePng(uri)
        if (png.size <= MAX_PNG_BYTES) return png to false
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return png to false
        return ByteArrayOutputStream().use { out ->
            val ok = bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            bitmap.recycle()
            if (ok) out.toByteArray() to true else png to false
        }
    }

    /** Decodes any image the picker returns (incl. HEIC/WebP) and re-encodes it as PNG, longest side ≤ MAX_SIDE. */
    private fun encodePng(uri: Uri): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // With inJustDecodeBounds decodeStream always returns null (only `bounds` is filled), so only a null
        // stream means the image could not be opened.
        val stream = contentResolver.openInputStream(uri) ?: throw IOException("이미지를 열 수 없습니다")
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("지원하지 않는 이미지 형식입니다")
        val opts = BitmapFactory.Options().apply { inSampleSize = ImageSizing.sampleSize(bounds.outWidth, bounds.outHeight) }
        val decoded = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("이미지를 읽을 수 없습니다")
        val (w, h) = ImageSizing.fit(decoded.width, decoded.height)
        val bitmap = if (w != decoded.width || h != decoded.height) {
            Bitmap.createScaledBitmap(decoded, w, h, true).also { decoded.recycle() }
        } else decoded
        return ByteArrayOutputStream().use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("PNG 변환 실패")
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun onVoiceButton() {
        val d = dictation ?: return
        when {
            d.active -> d.stop()
            promptMic?.active == true -> Toast.makeText(this, R.string.voice_send_busy, Toast.LENGTH_SHORT).show()
            else -> startMic(forPrompt = false)
        }
    }

    private fun startMic(forPrompt: Boolean) {
        micForPrompt = forPrompt
        when {
            !SpeechRecognizer.isRecognitionAvailable(this) -> startVoiceInput()
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED ->
                if (forPrompt) promptMic?.start() else dictation?.start()
            else -> {
                com.neststudio.pocketshell.net.TailscaleControl.holdForPicker()
                micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private val promptMicHost = object : PromptMic.Host {
        override val session get() = sessionId
        override val connected get() = connection?.isOpen == true && !replaying
        override val running get() = sessionKind != SessionInfo.KIND_HISTORY && this@TerminalActivity.session.isRunning
        override val agent get() = lastSnapshot?.takeIf { it.id == sessionId && it.state == SessionInfo.STATE_RUNNING }?.agent
        override val asking get() = askedPrompt != null
        override val scrolledBack get() = scroll > 0
        override val busy get() = dictation?.active == true
        override fun requestStart() = startMic(forPrompt = true)
        override fun write(bytes: ByteArray) = this@TerminalActivity.session.write(bytes, 0, bytes.size)
        override fun paste(text: String) = pasteText(text) { terminalView.mEmulator?.paste(it) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        promptMic?.held?.let { outState.putString(STATE_HELD_VOICE, it) }
    }

    private fun startVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
            .putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.voice_prompt))
        try {
            com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); voiceInput.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.voice_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    /** Same path as a clipboard paste (bracketed paste when the app asked for it), so nothing is executed. */
    /**
     * Keeps a typed message for later (the PC cannot be reached now): sent in order once it can, if this session still
     * runs. Only whole messages (chat box, voice input), never single keys.
     */
    private fun queueMessage(text: String, enter: Boolean, source: String) {
        val known = lastSnapshot?.takeIf { it.id == sessionId }
            ?: SessionInfo(sessionId, sessionKind, titleView.text.toString(), "", "", SessionInfo.STATE_RUNNING, "", "", 0, 0, null, null, null)
        com.neststudio.pocketshell.data.OutboxStore.enqueue(this, pcId, known, text, enter, source)
        Toast.makeText(this, R.string.outbox_queued, Toast.LENGTH_LONG).show()
    }

    private fun insertText(text: String) {
        // Not connected (reconnecting): the words are kept and typed once the session is back.
        if (!socketOpen && !readOnly && adminSid == null && sessionId.isNotEmpty() && sessionKind != SessionInfo.KIND_HISTORY) {
            queueMessage(text, enter = false, source = "voice")
            return
        }
        val emulator = terminalView.mEmulator
        if (emulator == null || connection?.sessionId.isNullOrEmpty()) {
            Toast.makeText(this, R.string.voice_not_connected, Toast.LENGTH_SHORT).show()
            return
        }
        pasteText(text)
    }

    /**
     * Every text that comes in at once. A plain shell runs each line it gets, so one with line breaks is shown first, and
     * nothing ends with an Enter of its own. AI CLIs and full-screen programs take a paste as one: as it is.
     */
    private fun pasteText(text: String, send: (String) -> Unit = { terminalView.mEmulator?.paste(it); terminalView.resetImeLine() }) {
        if (readOnly) return
        if (!atPlainShell()) return send(text)
        if (!com.neststudio.pocketshell.core.PasteText.hasLines(text)) return send(com.neststudio.pocketshell.core.PasteText.line(text))
        val id = sessionId
        CommandSheet.askLines(this, text) { if (sessionId == id) send(it) }
    }

    /** No AI CLI and no full-screen program: what is pasted goes to a shell that reads lines. */
    private fun atPlainShell(): Boolean {
        val emu = terminalView.mEmulator ?: return false
        val s = lastSnapshot?.takeIf { it.id == sessionId }
        return s?.agent == null && !emu.isAlternateBufferActive && (!emu.isBracketedPasteMode || s?.shell in LINE_SHELLS || adminSid != null)
    }

    // ---- commands in AI answers (ScreenCode)

    /** The code in this session's recent answers, as written. */
    private var codes: List<com.neststudio.pocketshell.core.CodeText> = emptyList()
    private var codesOf = ""
    private var codesCursor: String? = null
    private var codesAt = 0L
    private var codesState: String? = null

    /** Keeps [codes] up to date: when the AI starts or stops working, and every [CODE_POLL_MS]. [state] null: no AI CLI here. */
    private fun refreshCode(state: String?) {
        if (state == null) return
        val now = SystemClock.elapsedRealtime()
        if (codesOf == sessionId && state == codesState && now - codesAt < CODE_POLL_MS) return
        codesState = state
        lifecycleScope.launch { loadCode() }
    }

    private suspend fun loadCode() {
        val a = api ?: return
        val id = sessionId
        if (codesOf != id) {
            codesOf = id
            codes = emptyList()
            codesCursor = null
        }
        codesAt = SystemClock.elapsedRealtime()
        try {
            val (cursor, list) = a.sessionCode(id, codesCursor) ?: return
            if (codesOf != id) return
            codesCursor = cursor
            codes = list
        } catch (e: IOException) {
            // offline, or an older PC (404): the rows are joined then
        } catch (e: org.json.JSONException) {
        }
    }

    private fun agentHere(): String? = lastSnapshot?.takeIf { it.id == sessionId && it.state == SessionInfo.STATE_RUNNING }?.agent
        ?.takeIf { com.neststudio.pocketshell.core.ChatView.offered(it) }

    private fun screenColumns(): Int = if (sessionKind == SessionInfo.KIND_EXTERNAL) layoutCols() else terminalView.mEmulator?.mColumns ?: 0

    /** Columns the AI CLI leaves free at the right: Claude Code fills its rows, of others it is not known. */
    private fun screenSlack(agent: String): Int = if (agent == "claude") 0 else 2

    /** Rows [from]..[to] (negative = history) with their colours. */
    private fun colouredRows(from: Int, to: Int): List<com.neststudio.pocketshell.core.ScreenRow> {
        val emu = terminalView.mEmulator ?: return emptyList()
        return (from..to).map { r ->
            val line = emu.screen.allocateFullLineIfNecessary(emu.screen.externalToInternalRow(r))
            com.neststudio.pocketshell.core.ScreenRow.of(String(line.mText, 0, line.spaceUsed), emu.screen.getLineWrap(r), { com.termux.terminal.WcWidth.width(it) }) { c ->
                com.termux.terminal.TextStyle.decodeForeColor(line.getStyle(c.coerceIn(0, emu.mColumns - 1)))
            }
        }
    }

    /** A tap on a command of an answer shows it whole with what can be done; [link]: the path or address that was hit in it. */
    private fun tapCommand(e: MotionEvent, link: Link?): Boolean {
        val agent = agentHere() ?: return false
        val emu = terminalView.mEmulator ?: return false
        if (askedPrompt != null) return false // a question on the screen: its own rows
        val (col, row) = terminalView.getColumnAndRow(e, true).let { it[0] to it[1] }
        val first = maxOf(-emu.screen.activeTranscriptRows, row - CODE_ROWS)
        if (row < first || row >= emu.mRows || col < 0) return false
        val rows = colouredRows(first, minOf(emu.mRows - 1, row + CODE_ROWS))
        val columns = screenColumns()
        val external = sessionKind == SessionInfo.KIND_EXTERNAL
        fun find() = com.neststudio.pocketshell.core.ScreenCode.find(rows, columns, row - first, col, if (codesOf == sessionId) codes else emptyList(), screenSlack(agent), external)
        val hit = find() ?: return false
        val a = api
        val id = sessionId
        CommandSheet(this, a, pcId, runs = guest == null && !readOnly, adminFlow).show(hit, object : CommandSheet.Actions {
            override fun runNew(command: String, shell: com.neststudio.pocketshell.core.Commands.Shell) {
                if (a != null) BatchRunner.command(this@TerminalActivity, a, id, command, shell.id)
            }

            override fun runAdmin(command: String, shell: com.neststudio.pocketshell.core.Commands.Shell) {
                if (a != null) openAdminWith(a, command, shell.id)
            }
        }, link?.let { l -> { onLink(l, ask = false) } }) {
            loadCode()
            if (sessionId == id) find() else null
        }
        return true
    }

    /** A new admin terminal; [command] goes along only on this phone and is typed there ([typePending]). */
    private fun openAdminWith(api: ApiClient, command: String, shell: String) {
        lifecycleScope.launch {
            try {
                adminFlow.open(api, pcId, shell, null, uiPrefs.lastGrid, command)?.let { startActivity(intent(this@TerminalActivity, it)) }
            } catch (e: IOException) {
                showAdminError(e.message)
            } catch (e: org.json.JSONException) {
                showAdminError(null)
            }
        }
    }

    private fun showAdminError(why: String?) {
        if (!isFinishing) androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.admin_err_open)
            .setMessage(why?.takeIf { it.isNotBlank() } ?: getString(R.string.err_hint_rejected)).setPositiveButton(R.string.confirm, null).show()
    }

    /** Types the command confirmed for this new admin terminal once its prompt waits, in one sealed piece; not later than [PENDING_MS]. */
    private fun typePending() {
        if (adminSid == null || !AdminFlow.hasPending(sessionId)) return
        val id = sessionId
        lifecycleScope.launch {
            val end = SystemClock.elapsedRealtime() + PENDING_MS
            var ready = 0
            while (SystemClock.elapsedRealtime() < end && session.isRunning && ready < 3) {
                delay(150)
                ready = if (connection?.isOpen == true && connection?.sealer != null && !replaying && atEmptyPrompt()) ready + 1 else 0
            }
            val command = AdminFlow.takePending(id) ?: return@launch
            if (ready >= 3 && connection?.isOpen == true) {
                send((command.replace('\n', '\r') + "\r").toByteArray(Charsets.UTF_8))
                terminalView.resetImeLine()
            } else if (!isFinishing) androidx.appcompat.app.AlertDialog.Builder(this@TerminalActivity).setTitle(R.string.command_not_typed_title)
                .setMessage(getString(R.string.command_not_typed, command)).setPositiveButton(R.string.confirm, null)
                .setNeutralButton(R.string.link_copy) { _, _ -> getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("command", command)) }.show()
        }
    }

    /** The cursor stands right after a PowerShell or cmd prompt with nothing typed yet. */
    private fun atEmptyPrompt(): Boolean {
        val emu = terminalView.mEmulator ?: return false
        val (lines, at) = screenLines(emu.cursorRow) ?: return false
        return com.neststudio.pocketshell.core.Commands.emptyPrompt(lines[at]) && lines.drop(at + 1).all { it.isBlank() }
    }

    private fun copySelection(x1: Int, y1: Int, x2: Int, y2: Int, text: String): String {
        val agent = agentHere() ?: return text
        val emu = terminalView.mEmulator ?: return text
        if (y1 == y2) return text
        val rows = colouredRows(maxOf(y1, -emu.screen.activeTranscriptRows), minOf(y2, emu.mRows - 1))
        return com.neststudio.pocketshell.core.SelectionText.of(rows, x1, x2, screenColumns(), if (codesOf == sessionId) codes else emptyList(), screenSlack(agent), sessionKind == SessionInfo.KIND_EXTERNAL)
    }

    /**
     * Connected: the dot alone (green), the details live in the ⋮ menu. Anything else (connecting, disconnected,
     * reconnecting) is also written under the title, so the state never rests on the dot's color. The dot carries
     * the full text for TalkBack.
     */
    private fun setStatus(text: String) {
        statusView.text = text
        val live = text.startsWith("연결됨")
        val dot = findViewById<View>(R.id.connDot)
        dot.backgroundTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(this, if (live) R.color.live else R.color.text_muted),
        )
        dot.contentDescription = getString(R.string.conn_status_desc, text)
        statusView.visibility = if (live) View.GONE else View.VISIBLE
    }

    // ---------------------------------------------------------------- key bar

    private lateinit var keyBarView: LinearLayout

    /** Key id (KeyBarLayout) → the special key it sends; ids not listed here have their own action. */
    private fun specialOf(id: String): SpecialKey? = when (id) {
        "esc" -> SpecialKey.ESC
        "tab" -> SpecialKey.TAB
        "enter" -> SpecialKey.ENTER
        "left" -> SpecialKey.LEFT
        "up" -> SpecialKey.UP
        "down" -> SpecialKey.DOWN
        "right" -> SpecialKey.RIGHT
        "slash" -> SpecialKey.SLASH
        "home" -> SpecialKey.HOME
        "end" -> SpecialKey.END
        "pgup" -> SpecialKey.PGUP
        "pgdn" -> SpecialKey.PGDN
        else -> null
    }

    /** Name of a key in the key bar settings list. */
    private fun keyName(id: String): String = when (id) {
        "snippets" -> getString(R.string.snippets_key)
        "ctrl" -> "CTRL"
        "alt" -> "ALT"
        else -> specialOf(id)?.let { k -> if (k == SpecialKey.ENTER) "Enter" else "${k.label}  ${getString(spokenName(k))}" } ?: id
    }

    /** Key being dragged on the bar and whether it changed place (dropped in place = the key's menu). */
    private var draggedKey: View? = null
    private var dragMoved = false

    /**
     * Long-press a key and drag it: it moves among the other keys as the finger passes them and stays where it is
     * let go (the order is saved). Let go without moving: the key's menu (hide it, key bar settings).
     */
    private fun startKeyDrag(v: View) {
        draggedKey = v
        dragMoved = false
        v.alpha = 0.3f
        v.startDragAndDrop(android.content.ClipData.newPlainText("key", v.tag as String), View.DragShadowBuilder(v), null, 0)
    }

    private val keyDragListener = View.OnDragListener { target, e ->
        val dragged = draggedKey ?: return@OnDragListener false
        when (e.action) {
            android.view.DragEvent.ACTION_DRAG_STARTED -> true
            android.view.DragEvent.ACTION_DRAG_ENTERED, android.view.DragEvent.ACTION_DRAG_LOCATION -> {
                val bar = keyBarView
                if (target !== dragged && target.parent === bar) {
                    val to = bar.indexOfChild(target)
                    val from = bar.indexOfChild(dragged)
                    // Past the middle of the key under the finger → take its place.
                    val past = if (to > from) e.x > target.width / 2f else e.x < target.width / 2f
                    if (to >= 0 && from >= 0 && past) {
                        bar.removeView(dragged)
                        bar.addView(dragged, to)
                        dragMoved = true
                    }
                }
                true
            }
            android.view.DragEvent.ACTION_DROP -> true
            android.view.DragEvent.ACTION_DRAG_ENDED -> {
                if (draggedKey != null) {
                    draggedKey = null
                    dragged.alpha = 1f
                    if (dragMoved) {
                        val order = (0 until keyBarView.childCount).mapNotNull { keyBarView.getChildAt(it).tag as? String }
                        uiPrefs.keyBar = order
                    } else keyMenu(dragged, dragged.tag as String)
                }
                true
            }
            else -> true
        }
    }

    /** A key long-pressed and let go in place: hide it, or open the key bar settings. */
    private fun keyMenu(anchor: View, id: String) {
        val keys = uiPrefs.keyBar
        val menu = android.widget.PopupMenu(this, anchor)
        menu.menu.add(0, 3, 0, R.string.keybar_hide).isEnabled = keys.size > 1
        menu.menu.add(0, 4, 1, R.string.keybar_settings)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                3 -> setKeyBar(keys - id)
                4 -> showKeyBarSettings()
            }
            true
        }
        menu.show()
    }

    private fun setKeyBar(keys: List<String>) {
        uiPrefs.keyBar = keys
        buildKeyBar(keyBarView)
    }

    /** ⋮ > 키 바 설정: tick the keys to show (order = the bar's; move keys by long-pressing them on the bar). */
    private fun showKeyBarSettings() {
        val rows = com.neststudio.pocketshell.core.KeyBarLayout.settingsRows(uiPrefs.keyBar).toMutableList()
        val labels = rows.map { keyName(it.first) }.toTypedArray()
        val checked = rows.map { it.second }.toBooleanArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.keybar_settings_title)
            .setMultiChoiceItems(labels, checked) { _, which, on -> checked[which] = on }
            .setPositiveButton(R.string.confirm) { _, _ ->
                val picked = com.neststudio.pocketshell.core.KeyBarLayout.fromSettings(rows.mapIndexed { i, r -> r.first to checked[i] })
                if (picked.isEmpty()) Toast.makeText(this, R.string.keybar_empty, Toast.LENGTH_SHORT).show()
                else setKeyBar(picked)
            }
            .setNeutralButton(R.string.keybar_reset) { _, _ ->
                uiPrefs.resetKeyBar()
                buildKeyBar(keyBarView)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun buildKeyBar(bar: LinearLayout) {
        keyBarView = bar
        bar.removeAllViews()
        fun keyButton(label: String, spoken: Int? = null, id: String? = null, add: Boolean = true, onClick: () -> Unit): TextView {
            val tv = TextView(this)
            tv.text = label
            if (spoken != null) tv.contentDescription = getString(spoken)
            // Announced as a button by TalkBack (a plain clickable TextView has no role).
            androidx.core.view.ViewCompat.setAccessibilityDelegate(tv, object : androidx.core.view.AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: androidx.core.view.accessibility.AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            })
            tv.gravity = Gravity.CENTER
            tv.setTextColor(ContextCompat.getColor(this, R.color.keybar_text))
            tv.textSize = 13f
            tv.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            val d = resources.displayMetrics.density
            tv.setPadding((d * 12).toInt(), 0, (d * 12).toInt(), (d * 2).toInt()) // bottom = the keycap's lip
            tv.minWidth = (d * 44).toInt()
            tv.isClickable = true
            tv.setBackgroundResource(R.drawable.bg_keycap)
            tv.setOnClickListener { onClick() }
            if (id != null) {
                tv.tag = id
                tv.setOnLongClickListener { startKeyDrag(tv); true }
                tv.setOnDragListener(keyDragListener)
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
            lp.marginStart = (d * 1).toInt()
            lp.marginEnd = (d * 1).toInt()
            if (add) bar.addView(tv, lp)
            return tv
        }
        val keys = uiPrefs.keyBar
        // CTRL / ALT exist even when hidden (the toggle state is read when a key is sent).
        ctrlButton = keyButton("CTRL", id = "ctrl", add = false) { ctrlOn = !ctrlOn; refreshToggles() }
        altButton = keyButton("ALT", id = "alt", add = false) { altOn = !altOn; refreshToggles() }
        for (id in keys) {
            when (id) {
                "ctrl" -> bar.addView(ctrlButton, ctrlButton.layoutParams ?: keyParams())
                "alt" -> bar.addView(altButton, altButton.layoutParams ?: keyParams())
                "snippets" -> {
                    lateinit var snippetKey: TextView
                    snippetKey = keyButton(getString(R.string.snippets_key), id = id) { showSnippets(snippetKey) }
                }
                "enter" -> keyButton("", spokenName(SpecialKey.ENTER), id) { sendSpecial(SpecialKey.ENTER) }.apply {
                    // A drawn return icon (like the system keyboard's), not the font's tiny "↵" glyph.
                    val icon = ContextCompat.getDrawable(context, R.drawable.ic_key_enter)
                    setCompoundDrawablesRelativeWithIntrinsicBounds(icon, null, null, null)
                }
                else -> specialOf(id)?.let { k ->
                    val key = keyButton(k.label, spokenName(k), id) { sendSpecial(k) }
                    if (k in ARROWS) key.setOnTouchListener(arrowRepeat(k))
                }
            }
        }
        refreshToggles()
    }

    /**
     * Arrow keys in a full-screen program (vim, nano, less: alternate screen) repeat while held, like a keyboard.
     * In the normal screen (shell, AI CLI choice lists) the touch is left alone: one press = one step, and a long
     * press still moves the key on the bar.
     */
    private fun arrowRepeat(k: SpecialKey): View.OnTouchListener {
        val repeat = object : Runnable {
            override fun run() {
                sendSpecial(k)
                keyBarView.postDelayed(this, ARROW_REPEAT_MS)
            }
        }
        var holding = false
        return View.OnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (session.emulator?.isAlternateBufferActive != true) return@OnTouchListener false
                    holding = true
                    v.isPressed = true
                    v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    sendSpecial(k)
                    keyBarView.postDelayed(repeat, ARROW_REPEAT_DELAY_MS)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!holding) return@OnTouchListener false
                    holding = false
                    v.isPressed = false
                    keyBarView.removeCallbacks(repeat)
                    true
                }
                else -> holding
            }
        }
    }

    private fun keyParams(): LinearLayout.LayoutParams {
        val d = resources.displayMetrics.density
        return LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT).apply {
            marginStart = (d * 4).toInt()
            marginEnd = (d * 4).toInt()
        }
    }

    /** What TalkBack says for a key cap (symbols and abbreviations read badly). */
    private fun spokenName(k: SpecialKey): Int = when (k) {
        SpecialKey.ESC -> R.string.key_esc
        SpecialKey.TAB -> R.string.key_tab
        SpecialKey.ENTER -> R.string.key_enter
        SpecialKey.LEFT -> R.string.key_left
        SpecialKey.UP -> R.string.key_up
        SpecialKey.DOWN -> R.string.key_down
        SpecialKey.RIGHT -> R.string.key_right
        SpecialKey.HOME -> R.string.key_home
        SpecialKey.END -> R.string.key_end
        SpecialKey.PGUP -> R.string.key_pgup
        SpecialKey.PGDN -> R.string.key_pgdn
        SpecialKey.SLASH -> R.string.key_slash
    }

    private fun refreshToggles() {
        ctrlButton.setBackgroundResource(if (ctrlOn) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
        altButton.setBackgroundResource(if (altOn) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
    }

    private fun sendSpecial(key: SpecialKey) {
        val appCursor = session.emulator?.isCursorKeysApplicationMode ?: false
        val bytes = KeyMapper.bytesFor(key, ctrlOn, altOn, appCursor)
        clearToggles()
        session.write(bytes, 0, bytes.size)
        terminalView.resetImeLine() // the keyboard must not re-type the sent / moved-away line on backspace
    }

    private fun clearToggles() {
        if (ctrlOn || altOn) {
            ctrlOn = false
            altOn = false
            refreshToggles()
        }
    }

    private fun toggleKeyboard() {
        terminalView.requestFocus()
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        @Suppress("DEPRECATION")
        imm.toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, 0)
    }

    private fun spToPx(sp: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics).toInt()

    // ---------------------------------------------------------------- Termux callbacks

    private val sessionClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: RemoteTerminalSession) {
            terminalView.onScreenUpdated()
            promptMic?.onScreenChanged()
        }
        override fun onTitleChanged(changedSession: RemoteTerminalSession) {}
        override fun onSessionFinished(finishedSession: RemoteTerminalSession) {}
        override fun onCopyTextToClipboard(session: RemoteTerminalSession, text: String?) {
            if (text == null) return
            // A copy made at the PC earlier (Claude Code copies a selection with OSC 52) sits in the replayed output:
            // applying it put that old PC text on the phone clipboard each time this session was opened.
            if (replaying) {
                Log.i(TAG, "replayed clipboard copy ignored (${text.length} chars)")
                return
            }
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("terminal", text))
        }

        override fun onPasteTextFromClipboard(session: RemoteTerminalSession?) {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip ?: return
            val text = clip.getItemAt(0)?.coerceToText(this@TerminalActivity)?.toString() ?: return
            pasteText(text) { terminalView.mEmulator?.paste(it) }
        }

        override fun onBell(session: RemoteTerminalSession) {}
        override fun onColorsChanged(session: RemoteTerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
        override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
        override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
        override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message.orEmpty()) }
        override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message.orEmpty()) }
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message.orEmpty(), e) }
        override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "error", e) }
    }

    /** Links on the screen; a guest can open no files, so only web addresses are links then. */
    private val linkMarker = TerminalLinkMarker { guest == null }

    /** The link under a touch: the cells painted blue. Unless [exact] (a tap) also the only one on the row beside the touch. */
    private fun linkAt(e: MotionEvent, exact: Boolean = false): Link? {
        val emu = terminalView.mEmulator ?: return null
        val (col, row) = terminalView.getColumnAndRow(e, true).let { it[0] to it[1] }
        if (row < -emu.screen.activeTranscriptRows || row >= emu.mRows || col < 0) return null
        val link = linkMarker.at(emu, terminalView.topRow, row, col) ?: (if (exact) null else linkMarker.onlyOn(emu, terminalView.topRow, row)) ?: return null
        return if (com.neststudio.pocketshell.core.LinkTargets.needsFolder(link.url)) link.copy(near = linkMarker.above(emu, row, col)) else link
    }

    /** The live screen's rows as text. */
    private fun screenRows(): List<String> {
        val emu = terminalView.mEmulator ?: return emptyList()
        return (0 until emu.mRows).map { r -> emu.screen.allocateFullLineIfNecessary(emu.screen.externalToInternalRow(r)).let { String(it.mText, 0, it.spaceUsed) } }
    }

    /** The on-screen lines (wrapped rows joined) and the line holding screen row [row]; null if [row] is off screen. */
    private fun screenLines(row: Int): Pair<List<String>, Int>? {
        val emu = terminalView.mEmulator ?: return null
        if (row < 0 || row >= emu.mRows) return null
        val screen = emu.screen
        val lines = mutableListOf<String>()
        var at = -1
        var first = 0
        while (first < emu.mRows) {
            var last = first
            while (last < emu.mRows - 1 && screen.getLineWrap(last)) last++
            if (row in first..last) at = lines.size
            lines += screen.getSelectedText(0, first, emu.mColumns - 1, last, true, false).orEmpty()
            first = last + 1
        }
        return lines to at
    }

    // ---- Claude Code's side question panel (/btw, BtwPanel)

    /** The panel on the live screen in the program's own rows and columns; null unless Claude Code runs here. */
    private fun sidePanel(): BtwPanel.Panel? = when {
        readOnly || promptMicHost.agent != "claude" || !promptMicHost.connected -> null
        sessionKind == SessionInfo.KIND_EXTERNAL -> history.panel
        terminalView.topRow != 0 -> null
        else -> BtwPanel.find(screenRows())
    }

    /** Is the phone's screen cell on [p]; for a session of the phone's own size the cells are the program's. */
    private fun onPanel(p: BtwPanel.Panel, col: Int, row: Int): Boolean =
        if (sessionKind == SessionInfo.KIND_EXTERNAL) history.panelRowAt(row) >= 0 else row in p && col in p.left..p.right

    /** "N more" moves the answer on by a page, ✕ closes the panel; another tap on an unfocused panel gives it the focus. */
    private fun tapPanel(e: MotionEvent): Boolean {
        val p = sidePanel() ?: return false
        val external = sessionKind == SessionInfo.KIND_EXTERNAL
        val (col, row) = terminalView.getColumnAndRow(e, false).let { it[0] to it[1] }
        val on = onPanel(p, col, row)
        val at = when {
            !external -> row
            on -> history.panelRowAt(row)
            history.panelRowAt(row + 1) == p.top -> p.top - 1
            else -> return false
        }
        val cursor = if (external) history.pcCursor else terminalView.mEmulator?.let { it.cursorRow to it.cursorCol }
        val focused = cursor != null && p.focused(cursor.first, cursor.second)
        var tap = BtwPanel.tap(p, at, if (external) col else col - p.left, if (external) history.panelWidth(layoutCols()) else p.right - p.left + 1)
        if (tap == BtwPanel.Tap.UP || tap == BtwPanel.Tap.DOWN) {
            // After the first page "↑ 7 more" stands where "↓ 83 more" was: quick taps on the same spot keep going.
            val last = panelTap
            if (e.eventTime - panelTapAt < SAME_WAY_MS && (if (last == BtwPanel.Tap.UP) p.up else p.down) > 0) tap = last
            panelTap = tap
            panelTapAt = e.eventTime
        }
        when (tap) {
            // Without mouse reports (Claude Code's classic renderer) ✕ is only drawn: the key for it, if the panel has the keys.
            BtwPanel.Tap.CLOSE ->
                if (external || terminalView.mEmulator?.isMouseTrackingActive == true) send(BtwPanel.click(p.top, p.close))
                else if (focused) send(BtwPanel.CLOSE_KEYS)
                else return false
            BtwPanel.Tap.UP, BtwPanel.Tap.DOWN -> send(BtwPanel.page(p, tap == BtwPanel.Tap.DOWN, focused))
            BtwPanel.Tap.NONE -> {
                // A phone-sized session passes the click on by itself; the PC's window gets it from here.
                if (external && on && !focused) send(BtwPanel.click(p.input, p.left + 4))
                return false
            }
        }
        return true
    }

    /** The last "N more" tap. */
    private var panelTap = BtwPanel.Tap.NONE
    private var panelTapAt = 0L

    /** Rows of the finger not yet sent to the panel, and when the last ones were. */
    private var panelRows = 0
    private var panelSentAt = 0L
    private val panelScroll = Runnable {
        val rows = panelRows
        if (kotlin.math.abs(rows) < 2) return@Runnable // the next ones may add to it
        panelRows = rows - BtwPanel.moved(rows) // what it moves too far is owed by the next ones
        panelSentAt = SystemClock.uptimeMillis()
        sidePanel()?.let { send(BtwPanel.scroll(it, rows)) }
    }

    private fun send(bytes: ByteArray) = session.write(bytes, 0, bytes.size)

    private var agentListWait: Runnable? = null

    /** A tap on a row of Claude Code's agent list moves its ↑/↓ cursor there; true when the tap was on that list. */
    private fun tapAgentList(e: MotionEvent): Boolean {
        if (sessionKind == SessionInfo.KIND_EXTERNAL && scroll > 0) return false // reading history, not the live screen
        val (lines, line) = screenLines(terminalView.getColumnAndRow(e, true)[1]) ?: return false
        val rows = AgentList.find(lines)?.takeIf { line in it } ?: return false
        val target = line - rows.first
        agentListWait?.let { main.removeCallbacks(it) }
        agentListWait = null
        AgentList.moves(rows, target)?.let { sendArrows(it); return true }
        // Focus is in the prompt: ↓ moves it into the list; the rest once the cursor (">") shows.
        sendArrows(1)
        var tries = 0
        val wait = object : Runnable {
            override fun run() {
                val now = screenLines(0)?.first?.let { AgentList.find(it) }
                val n = now?.takeIf { it.count == rows.count }?.let { AgentList.moves(it, target) }
                when {
                    n != null -> { agentListWait = null; sendArrows(n) }
                    ++tries < AGENT_LIST_TRIES -> main.postDelayed(this, AGENT_LIST_POLL_MS)
                    else -> agentListWait = null // cursor never showed (↓ moved within a multi-line prompt): leave it
                }
            }
        }
        agentListWait = wait
        main.postDelayed(wait, AGENT_LIST_POLL_MS)
        return true
    }

    /** [n] ↓ presses ([n] < 0: ↑), without the CTRL/ALT toggles. */
    private fun sendArrows(n: Int) {
        if (n == 0) return
        val appCursor = session.emulator?.isCursorKeysApplicationMode ?: false
        val key = KeyMapper.bytesFor(if (n > 0) SpecialKey.DOWN else SpecialKey.UP, false, false, appCursor)
        val bytes = ByteArray(key.size * kotlin.math.abs(n)) { key[it % key.size] }
        session.write(bytes, 0, bytes.size)
    }

    /** A tap ([ask]: a long press) on a link of the terminal or the chat view; relative paths are in the session's folder. */
    private fun onLink(link: Link, ask: Boolean) = PcLinks.open(this, api, link, ask) {
        listOfNotNull(api?.let { PcLinks.sessionFolder(it, sessionId) })
    }

    /** The UP event [onTapHandled] last answered (TerminalView may ask twice for one tap in mouse mode) and its answer. */
    private var tapEventTime = -1L
    private var tapAnswer = false

    /** A tap on a link opens it (and is not passed on to the terminal); a tap that stopped a fling opens nothing. */
    private fun handleTap(e: MotionEvent): Boolean {
        if (e.eventTime == tapEventTime) return tapAnswer
        tapEventTime = e.eventTime
        val link = if (terminalView.isTouchDuringFling) null else linkAt(e, exact = true)
        tapAnswer = when {
            !terminalView.isTouchDuringFling && tapCommand(e, link) -> true
            link != null -> { onLink(link, ask = false); true }
            else -> !readOnly && (tapPanel(e) || tapAgentList(e))
        }
        return tapAnswer
    }

    /** Top bar web button: addresses opened before (tap = open again, long press = delete one). */
    private fun showLinkHistory() {
        val list = uiPrefs.linkHistory
        val builder = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.link_history)
            .setNegativeButton(R.string.cancel, null)
        if (list.isEmpty()) {
            builder.setMessage(R.string.link_history_empty).show()
            return
        }
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val items = list.toMutableList()
        // Each row: the address (tap = open) and a delete icon; deleting keeps the dialog open with the rest.
        // The row handles its own taps: a clickable child (the delete icon) stops ListView's item click.
        val adapter = object : android.widget.ArrayAdapter<String>(this, R.layout.item_link_history, R.id.url, items) {
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                val row = super.getView(position, convertView, parent)
                val url = getItem(position) ?: return row
                row.setOnClickListener {
                    dialog.dismiss()
                    onLink(Link(0, 0, url), ask = false)
                }
                row.setOnLongClickListener {
                    removeLink(this, url, dialog)
                    true
                }
                row.findViewById<View>(R.id.delete).setOnClickListener { removeLink(this, url, dialog) }
                return row
            }
        }
        dialog = builder
            .setAdapter(adapter, null)
            .setNeutralButton(R.string.link_history_clear) { _, _ -> uiPrefs.linkHistory = emptyList() }
            .show()
    }

    private fun removeLink(adapter: android.widget.ArrayAdapter<String>, url: String, dialog: androidx.appcompat.app.AlertDialog) {
        uiPrefs.linkHistory = com.neststudio.pocketshell.core.LinkHistory.remove(uiPrefs.linkHistory, url)
        adapter.remove(url)
        Toast.makeText(this, R.string.link_history_removed, Toast.LENGTH_SHORT).show()
        if (adapter.isEmpty) dialog.dismiss()
    }

    private val viewClient = object : TerminalViewClient {
        // Pinch is handled by ZoomPanLayout (picture zoom + drag); the font size is set in 보기 설정.
        override fun onScale(scale: Float): Float = 1.0f

        /** A swipe that starts on the side question panel scrolls its answer while there is more that way. */
        override fun onScrollStart(column: Int, row: Int, newer: Boolean): Boolean {
            val p = sidePanel()?.takeIf { onPanel(it, column, row) } ?: return false
            panelRows = 0
            // A tall panel of a PC window may not fit: the phone's own scrolling shows the rest of it first.
            if (sessionKind == SessionInfo.KIND_EXTERNAL && (if (newer) scroll > 0 else !history.panelTopShown)) return false
            return if (newer) p.down > 0 else p.up > 0
        }

        override fun onScrollTaken(rowsDown: Int) {
            panelRows += rowsDown
            main.removeCallbacks(panelScroll)
            main.postAtTime(panelScroll, maxOf(SystemClock.uptimeMillis(), panelSentAt + BtwPanel.WHEEL_GAP_MS))
        }

        override fun onRemoteScroll(rowsDown: Int): Boolean {
            if (sessionKind != SessionInfo.KIND_EXTERNAL || !history.hasFrame) return false
            val next = (scroll - rowsDown).coerceIn(0, history.maxScroll(viewRows, layoutCols()))
            if (next != scroll) {
                scroll = next
                drawExternal()
            }
            return true
        }

        override fun canRemoteScroll(rowsDown: Int): Boolean =
            if (rowsDown < 0) scroll < history.maxScroll(viewRows, layoutCols()) else scroll > 0

        override fun onSingleTapUp(e: MotionEvent?) {
            if (readOnly) {
                Toast.makeText(this@TerminalActivity, R.string.guest_view_only_toast, Toast.LENGTH_SHORT).show()
                return
            }
            terminalView.requestFocus()
            getSystemService(InputMethodManager::class.java)?.showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
        }

        override fun onTapHandled(e: MotionEvent?): Boolean = e != null && handleTap(e)

        override fun onCopySelection(x1: Int, y1: Int, x2: Int, y2: Int, text: String?): String = copySelection(x1, y1, x2, y2, text.orEmpty())

        override fun onLinesCommitted(text: String?): Boolean {
            if (text == null || !atPlainShell()) return false
            pasteText(text)
            return true
        }

        override fun shouldBackButtonBeMappedToEscape() = false
        override fun shouldEnforceCharBasedInput() = false
        override fun shouldUseCtrlSpaceWorkaround() = false
        override fun isTerminalViewSelected() = true
        override fun copyModeChanged(copyMode: Boolean) {}

        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: RemoteTerminalSession?): Boolean {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                finish()
                return true
            }
            return false
        }

        override fun onKeyUp(keyCode: Int, e: KeyEvent?) = false
        /** On a link: 열기 / 복사. Elsewhere: text selection. */
        override fun onLongPress(event: MotionEvent?): Boolean {
            onLink(event?.let { linkAt(it) } ?: return false, ask = true)
            return true
        }

        // CTRL/ALT toggles are applied in onCodePoint through KeyMapper, so Termux's own handling stays off.
        override fun readControlKey() = false
        override fun readAltKey() = false
        override fun readShiftKey() = false
        override fun readFnKey() = false

        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: RemoteTerminalSession?): Boolean {
            if (!ctrlOn && !altOn) return false
            val bytes = KeyMapper.encodeCodePoint(codePoint, ctrlOn || ctrlDown, altOn)
            clearToggles()
            this@TerminalActivity.session.write(bytes, 0, bytes.size)
            return true
        }

        override fun onEmulatorSet() {}
        override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
        override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
        override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
        override fun logDebug(tag: String?, message: String?) { Log.d(tag ?: TAG, message.orEmpty()) }
        override fun logVerbose(tag: String?, message: String?) { Log.v(tag ?: TAG, message.orEmpty()) }
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message.orEmpty(), e) }
        override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "error", e) }
    }

    companion object {
        /** Shells that run a pasted line at its line break. */
        private val LINE_SHELLS = setOf("cmd", "powershell", "pwsh")
        private const val CODE_POLL_MS = 10_000L
        private const val CODE_ROWS = 90
        private const val PENDING_MS = 20_000L
        private const val SAME_WAY_MS = 1500L
        private val ARROWS = setOf(SpecialKey.LEFT, SpecialKey.UP, SpecialKey.DOWN, SpecialKey.RIGHT)
        private const val ARROW_REPEAT_DELAY_MS = 400L
        private const val ARROW_REPEAT_MS = 50L
        private const val MIN_TEXT_PX = 8
        private const val TAG = "pkshell"
        private const val TRANSCRIPT_ROWS = 5000
        private const val MAX_PNG_BYTES = 2 * 1024 * 1024
        private const val MAX_PICK = 10
        private const val MIN_IMAGE_GAP_MS = 400L
        private const val NEXT_IMAGE_WAIT_MS = 5000L
        private const val NL = "\n"
        private const val SNIPPET_EDIT = 10_000
        private const val SNIPPET_NONE = 10_001
        private const val STATE_HELD_VOICE = "heldVoice"
        private const val STATE_POLL_MS = 2000L
        private const val ENTER_DELAY_MS = 150L
        private const val AGENT_LIST_POLL_MS = 50L
        private const val AGENT_LIST_TRIES = 30
        /** PC to select before opening (a notification may be for another PC than the open one). */
        const val EXTRA_PC_ID = "pcId"
        /** Text shared from another app, typed into the session once (no Enter). */
        const val EXTRA_SHARE_TEXT = "shareText"
        /** Image shared from another app (content Uri, read grant passed on), attached once. */
        const val EXTRA_SHARE_IMAGE = "shareImage"
        /** Below this the text is unreadable; a wider console is then cut off instead. */
        private const val EXTRA_ID = "id"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_PID = "pid"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_ADMIN = "adminSid"
        private const val ADMIN_REFUSED_TWICE_MS = 5000L

        fun intent(context: Context, s: SessionInfo): Intent =
            Intent(context, TerminalActivity::class.java)
                .putExtra(EXTRA_ID, s.id)
                .putExtra(EXTRA_KIND, if (s.isHistory) SessionInfo.KIND_HISTORY else s.kind)
                .putExtra(EXTRA_PID, s.pid ?: -1)
                .putExtra(EXTRA_TITLE, s.displayTitle)
                .putExtra(EXTRA_ADMIN, s.adminSid)
    }
}
