package com.neststudio.pocketshell.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.net.ConnectivityManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.Fling
import com.neststudio.pocketshell.core.ImeBridge
import com.neststudio.pocketshell.core.PointerSpeed
import com.neststudio.pocketshell.core.RemoteGestures
import com.neststudio.pocketshell.core.RemoteKeys
import com.neststudio.pocketshell.core.RemoteOut
import com.neststudio.pocketshell.core.RemoteViewport
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.core.ScreenQuality
import com.neststudio.pocketshell.core.StreamUse
import com.neststudio.pocketshell.core.TapSnap
import com.neststudio.pocketshell.core.TypingZoom
import com.neststudio.pocketshell.core.WheelAccumulator
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ScreenRefusedException
import com.neststudio.pocketshell.net.ScreenSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * PC 화면: the PC desktop, live, controlled by touch like Chrome Remote Desktop (DESIGN §19 has the gesture table).
 * [RemoteGestures] tells the gestures apart, [RemoteViewport] knows where the picture is; this screen turns them into
 * messages for the PC in touch mode (a tap clicks where it lands) or trackpad mode (the finger moves the pointer).
 * The phone keyboard types on the PC and opens by itself when a click lands in a text field. Control starts by itself
 * where the PC allows it unless 보기만 하기 is on. The PC captures and encodes only while this screen is in front: the
 * connection is closed in [onPause], which stops it there (and ends control: held buttons are released on the PC).
 */
class ScreenActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private lateinit var api: ApiClient
    private lateinit var video: TextureView
    private lateinit var statusBox: View
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var endSaver: Button
    /** The PC's screen saver is what it shows, and it can be ended from here. */
    private var saverOn = false
    private var surface: Surface? = null
    private var socket: ScreenSocket? = null
    private var decoder: ScreenDecoder? = null
    private val use = StreamUse()
    private var connectJob: Job? = null
    private var resumedNow = false
    /** Bumped on every start/stop: callbacks of an older connection are ignored. */
    private var generation = 0
    private var videoW = 0
    private var videoH = 0

    // ---- view and remote control
    private lateinit var prefs: UiPrefs
    private lateinit var root: View
    private lateinit var touch: View
    private lateinit var scrim: View
    private lateinit var ring: View
    private lateinit var bar: View
    private lateinit var handle: View
    private lateinit var cursorView: ImageView
    private lateinit var keyInput: RemoteKeyInput
    private lateinit var controlBox: View
    private lateinit var composingView: TextView
    private lateinit var monitorButton: ImageView
    private lateinit var controlButton: View
    private lateinit var keyboardButton: ImageView
    private lateinit var modeButton: ImageView
    private lateinit var keys: ScreenKeyRow
    private val handler = Handler(Looper.getMainLooper())
    private val viewport = RemoteViewport()
    private lateinit var gestures: RemoteGestures
    private lateinit var snap: TapSnap
    private lateinit var wheel: WheelAccumulator
    private lateinit var bridge: ImeBridge
    private val out = RemoteOut { socket?.send(it) }
    private val fling = Fling()
    private var density = 1f
    private var insets = Insets.NONE
    private var imeBottom = 0
    private var monitors: List<ScreenProtocol.Monitor> = emptyList()
    /** Zoom and place of each monitor, for coming back to it. */
    private val looks = HashMap<Int, RemoteViewport.Look>()
    /** Monitor index of the last hello (input coordinates are relative to it) and the one to ask for on reconnect. */
    private var monitorIndex = 0
    private var wantedMonitor = 0
    private var toast: Toast? = null
    private var features: Set<String> = emptySet()
    private var remoteActive = false
    private var allowed = false
    private var askedControl = false
    /** The PC refused or ended control: it is not asked again until the user does. */
    private var refused = false
    private var trackpad = false
    /** The PC pointer, 0..1 of the monitor: as the PC tells it, and ahead of it while the phone moves it. */
    private var pointerX = 0.5f
    private var pointerY = 0.5f
    private var pointerVisible = false
    private var pointerMovedAt = 0L
    /** Where the last click went (0..1): kept above the keyboard when the PC does not tell where its caret is. */
    private var lastClick: Pair<Float, Float>? = null
    private var lastClickAt = 0L
    private var caret: ScreenProtocol.PcRect? = null
    /** The PC text field that has the focus, when it is no whole page. */
    private var field: ScreenProtocol.PcRect? = null
    private val typing by lazy { TypingZoom(viewport, density) }
    private val typingLater = Runnable { showTyping() }
    /** The view on its way, and where to (asked again when the free area changes on the way). */
    private var glide: ValueAnimator? = null
    private var glideTo: (() -> RemoteViewport.Look)? = null
    /** A touch stopped the view on its way: it goes on afterwards, unless the finger moved the picture. */
    private var glideRest: (() -> RemoteViewport.Look)? = null
    private var area = emptyList<Float>()
    private var imeVisible = false
    /** Only a click (or a drag's release) opens the keyboard: the PC tells the focus after keys and shortcuts too. */
    private var mayOpen = false
    /** The keyboard was opened with a button: a click outside a text field does not close it. */
    private var keyboardManual = false
    private var dragging = false
    private var dragX = 0f
    private var dragY = 0f
    /** What a one-finger move does, decided when it starts. */
    private var oneFinger = OneFinger.NONE
    private enum class OneFinger { NONE, PAN, SCROLL, POINTER }
    private var flingPans = false
    private var downX = 0f
    private var downY = 0f
    /** 0..1 of the monitor: the wheel turns here. */
    private var wheelAt: Pair<Float, Float> = 0.5f to 0.5f
    private var wheelSentAt = 0L
    private var barsShown = true
    private var framing = false
    private var retries = 0
    private val holdCheck = Runnable { gestures.holdElapsed(SystemClock.uptimeMillis()) }
    private val hideBars = Runnable { showBars(false) }
    private val restCheck = Runnable { bridge.rest() }
    private val reconnect = Runnable { start() }
    private val frame = Choreographer.FrameCallback { onFrame() }

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT) // light icons: this screen is black whatever the theme
        enableEdgeToEdge(bars, bars)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_screen)
        api = (application as PkshellApp).api() ?: run {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        video = findViewById(R.id.video)
        statusBox = findViewById(R.id.status_box)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        retry = findViewById(R.id.retry)
        endSaver = findViewById(R.id.end_saver)
        endSaver.setOnClickListener { endSaver() }
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        retry.setOnClickListener {
            retries = 0
            start()
        }
        video.surfaceTextureListener = this
        prefs = UiPrefs(this)
        setUpControl()
    }

    @SuppressLint("ClickableViewAccessibility") // the surface stands for the PC's whole screen; its keys are on the key row
    private fun setUpControl() {
        root = findViewById(R.id.root)
        touch = findViewById(R.id.touch)
        scrim = findViewById(R.id.scrim)
        scrim.setOnClickListener { if (remoteActive) endSaver() }
        ring = findViewById(R.id.ring)
        bar = findViewById(R.id.bar)
        handle = findViewById(R.id.handle)
        cursorView = findViewById(R.id.cursor)
        keyInput = findViewById(R.id.key_input)
        controlBox = findViewById(R.id.control_box)
        composingView = findViewById(R.id.composing)
        monitorButton = findViewById(R.id.monitor)
        controlButton = findViewById(R.id.control)
        keyboardButton = findViewById(R.id.keyboard)
        modeButton = findViewById(R.id.mode)
        density = resources.displayMetrics.density
        trackpad = prefs.screenTrackpad
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        gestures = RemoteGestures(slop, gestureListener)
        snap = TapSnap(slop * 3)
        wheel = WheelAccumulator(pxPerNotch = 40 * density)
        touch.setOnTouchListener { _, ev -> onTouch(ev) }
        keys = ScreenKeyRow(
            findViewById(R.id.keys), findViewById(R.id.extra_scroll), findViewById(R.id.extra_keys),
            press = { vk, mods ->
                endComposing()
                sendKey(vk, mods.toSet())
            },
            keyboard = ::toggleKeyboard, extraChanged = ::layoutBars,
        )
        bridge = ImeBridge(
            send = { o ->
                when (o) {
                    is ImeBridge.Out.Text -> sendText(o.text)
                    is ImeBridge.Out.Key -> sendKey(o.vk, o.mods)
                }
            },
            preview = { text ->
                composingView.text = text
                composingView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
                handler.removeCallbacks(restCheck)
                if (text.isNotEmpty()) handler.postDelayed(restCheck, REST_MS)
            },
            shortcut = { (keys.mods.active - "shift").isNotEmpty() },
        )
        keyInput.bridge = bridge
        monitorButton.setOnClickListener { nextMonitor() }
        monitorButton.setOnLongClickListener {
            pickMonitor()
            true
        }
        keyboardButton.setOnClickListener { toggleKeyboard() }
        controlButton.setOnClickListener {
            prefs.screenViewOnly = false
            socket?.send(ScreenProtocol.controlMessage(true))
        }
        modeButton.setOnClickListener {
            trackpad = !trackpad
            prefs.screenTrackpad = trackpad
            stopTouch()
            showMode()
            say(getString(if (trackpad) R.string.screen_mode_trackpad_now else R.string.screen_mode_touch_now))
        }
        findViewById<View>(R.id.more).setOnClickListener { showMenu() }
        handle.setOnClickListener { showBars(true) }
        showMode()
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, all ->
            insets = all.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            imeBottom = all.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val visible = all.isVisible(WindowInsetsCompat.Type.ime())
            val opened = visible && !imeVisible
            if (imeVisible && !visible) {
                keyboardManual = false
                bridge.finishComposing()
            }
            if (opened) typing.opened() // the view before the keyboard covers it
            imeVisible = visible
            showOn(keyboardButton, visible, R.string.screen_keyboard)
            // In landscape a keyboard leaves little: the top bar makes room, the key row stays.
            if (opened && fullScreen) showBars(false) else layoutBars()
            if (opened) showTyping()
            if (!visible) typing.closed()?.let { back -> glide { back } }
            WindowInsetsCompat.CONSUMED
        }
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) root.post(::layoutBars) }
        bar.addOnLayoutChangeListener { _, _, t, _, b, _, ot, _, ob -> if (b - t != ob - ot) root.post(::layoutBars) }
        showBars(true)
        ViewCompat.requestApplyInsets(root)
    }

    // ---- bars

    /** Bars lie over the picture and hide by themselves: in landscape always, in portrait when chosen. */
    private val fullScreen: Boolean
        get() = prefs.screenFull || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        showBars(true)
    }

    private fun showBars(show: Boolean) {
        barsShown = show
        handler.removeCallbacks(hideBars)
        if (show && fullScreen) handler.postDelayed(hideBars, BARS_MS)
        WindowCompat.getInsetsController(window, root).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (fullScreen) hide(WindowInsetsCompat.Type.systemBars()) else show(WindowInsetsCompat.Type.systemBars())
        }
        layoutBars()
    }

    /** What is on screen now, and the area left for the picture. */
    private fun layoutBars() {
        val full = fullScreen
        val barOn = !full || barsShown
        bar.visibility = if (barOn) View.VISIBLE else View.GONE
        handle.visibility = if (barOn) View.GONE else View.VISIBLE
        handle.translationY = insets.top.toFloat()
        bar.setPadding(insets.left, insets.top, insets.right, 0)
        controlBox.visibility = if (remoteActive && (imeVisible || !full || barsShown)) View.VISIBLE else View.GONE
        controlBox.setPadding(insets.left, 0, insets.right, maxOf(insets.bottom, imeBottom))
        val rows = if (remoteActive) ((if (keys.extraOpen) 96 else 48) * density) else 0f
        viewport.setView(
            root.width.toFloat(), root.height.toFloat(), insets.left.toFloat(),
            // The bar's height without its place under the status bar, which is there from the start.
            if (full) 0f else insets.top + 48 * density, insets.right.toFloat(), if (full) 0f else insets.bottom + rows,
        )
        viewport.setCovered(if (imeVisible) imeBottom + rows else 0f)
        val now = listOf(root.width, root.height, imeBottom, insets.top, insets.bottom).map { it.toFloat() } + rows
        val to = glideTo
        if (now != area && to != null) glide(to) else place()
        area = now
    }

    private fun showMode() {
        modeButton.setImageResource(if (trackpad) R.drawable.ic_mouse else R.drawable.ic_touch)
        val label = getString(if (trackpad) R.string.screen_mode_trackpad else R.string.screen_mode_touch)
        modeButton.contentDescription = label
        modeButton.tooltipText = label
        placeCursor()
    }

    /** Puts the picture and the pointer where [viewport] says. */
    private fun place() {
        val vw = video.width.toFloat()
        val vh = video.height.toFloat()
        if (viewport.valid && vw > 0f && vh > 0f) {
            // TextureView stretches the picture over itself: this maps it onto its rectangle.
            val m = Matrix()
            m.setScale(viewport.width / vw, viewport.height / vh)
            m.postTranslate(viewport.x, viewport.y)
            video.setTransform(m)
            video.invalidate()
        }
        placeCursor()
    }

    /** The PC pointer over the picture (the video has none). */
    private fun placeCursor() {
        val shown = (pointerVisible || trackpad && remoteActive) && statusBox.visibility != View.VISIBLE
        val p = if (shown) viewport.toView(pointerX, pointerY) else null
        if (p == null) {
            cursorView.visibility = View.GONE
            return
        }
        cursorView.translationX = p.first - shape.hotX * density
        cursorView.translationY = p.second - shape.hotY * density
        cursorView.visibility = View.VISIBLE
    }

    private enum class PointerShape(val id: String, val icon: Int, val hotX: Float, val hotY: Float, val turn: Float = 0f) {
        ARROW("", R.drawable.ic_cursor, 2f, 1f),
        TEXT("text", R.drawable.ic_cursor_text, 10f, 10f),
        HAND("hand", R.drawable.ic_cursor_hand, 8f, 1.5f),
        EW("ew", R.drawable.ic_cursor_resize, 10f, 10f),
        NS("ns", R.drawable.ic_cursor_resize, 10f, 10f, 90f),
        NWSE("nwse", R.drawable.ic_cursor_resize, 10f, 10f, 45f),
        NESW("nesw", R.drawable.ic_cursor_resize, 10f, 10f, -45f),
    }

    private var shape = PointerShape.ARROW

    private fun setShape(id: String) {
        val s = PointerShape.entries.firstOrNull { it.id == id } ?: PointerShape.ARROW
        if (s == shape) return
        shape = s
        cursorView.setImageResource(s.icon)
        cursorView.rotation = s.turn
        placeCursor()
    }

    private fun phoneLeads() = remoteActive && (dragging || SystemClock.uptimeMillis() - pointerMovedAt < LEAD_MS)

    /** Brings the place being typed into above the keyboard. */
    private fun showTyping() {
        handler.removeCallbacks(typingLater)
        if (!imeVisible || glide != null) return // looked at again when the view has arrived
        // Not between the two taps of a double click, and not under a finger.
        val wait = lastClickAt + TapSnap.DOUBLE_TAP_MS - SystemClock.uptimeMillis()
        if (wait > 0 || gestures.state != RemoteGestures.State.IDLE) {
            handler.postDelayed(typingLater, maxOf(wait, 50))
            return
        }
        val f = field
        val click = lastClick
        val p = caret?.let { it.centerX to it.centerY }
            ?: f?.let { (click?.first ?: it.x).coerceIn(it.x, it.x + it.width) to it.centerY } ?: click ?: return
        // A field is somewhat taller than its line.
        val line = caret?.height ?: f?.let { it.height * 0.6f }
        val look = if (prefs.screenTypingZoom && (caret != null || f != null || !keyboardManual)) typing.look(p.first, p.second, line, f?.x) else null
        if (look != null) glide { look }
        else if (viewport.ensureVisible(p.first, p.second, 40 * density)) place()
    }

    /** Moves the view there smoothly. What is on screen and [viewport] agree on every frame, so taps land where they are seen. */
    private fun glide(to: () -> RemoteViewport.Look) {
        stopGlide()
        if (!viewport.valid) return
        val from = viewport.pose
        val target = viewport.poseOf(to())
        glideTo = to
        glide = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                viewport.glide(from, target, it.animatedValue as Float)
                place()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (glide !== animation) return // stopped
                    glide = null
                    glideTo = null
                    showTyping() // the caret may have moved meanwhile
                }
            })
            start()
        }
    }

    private fun stopGlide() {
        val g = glide
        glide = null
        glideTo = null
        glideRest = null
        g?.cancel()
    }

    // ---- touch

    private val inputOn: Boolean get() = remoteActive && statusBox.visibility != View.VISIBLE

    /** Like touching the PC itself: what ends the screen saver does nothing else there. */
    private fun endSaver() {
        if (!saverOn) return
        showStatus(getString(R.string.screen_saver_ending), busy = true)
        socket?.send(ScreenProtocol.SAVER_END)
    }

    /** Keys and the key row: input for the PC's desktop, or for its screen saver. */
    private fun keysOn(): Boolean {
        if (remoteActive) endSaver()
        return inputOn
    }

    private fun onTouch(ev: MotionEvent): Boolean {
        val now = ev.eventTime
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touch.requestUnbufferedDispatch(ev)
                val stopped = fling.running
                fling.stop()
                val rest = glideTo
                stopGlide() // the finger acts on what it sees
                glideRest = rest
                downX = ev.x
                downY = ev.y
                oneFinger = OneFinger.NONE
                gestures.down(ev.getPointerId(0), ev.x, ev.y, now, quiet = stopped)
                handler.postDelayed(holdCheck, RemoteGestures.HOLD_MS)
                if (fullScreen && barsShown) showBars(false)
                runFrames()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                handler.removeCallbacks(holdCheck)
                val i = ev.actionIndex
                gestures.down(ev.getPointerId(i), ev.getX(i), ev.getY(i), now)
            }
            MotionEvent.ACTION_MOVE ->
                gestures.move((0 until ev.pointerCount).map { RemoteGestures.Finger(ev.getPointerId(it), ev.getX(it), ev.getY(it)) }, now)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(holdCheck)
                val i = ev.actionIndex
                gestures.up(ev.getPointerId(i), ev.getX(i), ev.getY(i), now)
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    gestures.cancel()
                    glideRest?.let { glide(it) }
                }
            }
            MotionEvent.ACTION_CANCEL -> stopTouch()
        }
        return true
    }

    private fun stopTouch() {
        handler.removeCallbacks(holdCheck)
        fling.stop()
        if (::gestures.isInitialized) gestures.cancel()
    }

    private val gestureListener = object : RemoteGestures.Listener {
        override fun tap(fingers: Int, x: Float, y: Float) {
            val (tx, ty) = if (fingers == 1) snap.place(x, y, SystemClock.uptimeMillis()) else x to y
            // The view may have moved for the keyboard since the first tap: the same place on the PC counts.
            val again = if (fingers == 1 && snap.second && !trackpad) lastClick else null
            click(tx, ty, again = again, button = when (fingers) { 1 -> "left"; 2 -> "right"; else -> "middle" })
        }

        override fun held(x: Float, y: Float) {
            if (!inputOn) return
            touch.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            pointAt(x, y)?.let { ring(it, large = true) }
        }

        override fun holdRelease(x: Float, y: Float) = click(x, y, "right")

        override fun dragStart(x: Float, y: Float) {
            if (!inputOn) return
            val p = pointAt(x, y, clamp = true) ?: return
            endComposing()
            dragging = true
            dragX = x
            dragY = y
            lead(p)
            out.now(mouse("down", p, alive = "alive" in features), SystemClock.uptimeMillis())
        }

        override fun dragMove(x: Float, y: Float, dx: Float, dy: Float, dtMs: Long) {
            if (!dragging) return
            dragX = x
            dragY = y
            if (trackpad) movePointer(dx, dy, dtMs)
            else viewport.toPc(x, y, clamp = true)?.let { lead(it); sendMove() }
        }

        override fun dragEnd() {
            // Always release a button that went down (the PC takes the up even for an old monitor).
            if (!dragging) return
            dragging = false
            mayOpen = true
            out.now(mouse("up", pointerX to pointerY), SystemClock.uptimeMillis())
        }

        override fun move(dx: Float, dy: Float, dtMs: Long) {
            if (oneFinger == OneFinger.NONE) {
                oneFinger = when {
                    !remoteActive -> OneFinger.PAN
                    trackpad -> OneFinger.POINTER
                    viewport.canPan -> OneFinger.PAN
                    else -> OneFinger.SCROLL
                }
                if (oneFinger == OneFinger.SCROLL) startWheel(downX, downY)
            }
            when (oneFinger) {
                OneFinger.PAN -> pan(dx, dy)
                OneFinger.SCROLL -> scrollBy(dx, dy)
                OneFinger.POINTER -> if (inputOn) movePointer(dx, dy, dtMs)
                OneFinger.NONE -> Unit
            }
        }

        override fun moveEnd(vx: Float, vy: Float) {
            val was = oneFinger
            oneFinger = OneFinger.NONE
            if (was == OneFinger.PAN || was == OneFinger.SCROLL) startFling(vx, vy, pans = was == OneFinger.PAN)
        }

        override fun scrollStart(x: Float, y: Float) = startWheel(x, y)

        override fun scroll(dx: Float, dy: Float) = if (remoteActive) scrollBy(dx, dy) else pan(dx, dy)

        override fun scrollEnd(vx: Float, vy: Float) = startFling(vx, vy, pans = !remoteActive)

        override fun pinch(x: Float, y: Float, factor: Float, dx: Float, dy: Float) {
            glideRest = null
            typing.userZoomed()
            viewport.panBy(dx, dy)
            viewport.zoomBy(factor, x, y)
            place()
        }
    }

    /** Where a gesture at a touch point acts on the PC: there (touch mode), or at the pointer (trackpad mode). */
    private fun pointAt(x: Float, y: Float, clamp: Boolean = false): Pair<Float, Float>? =
        if (trackpad) pointerX to pointerY else viewport.toPc(x, y, clamp)

    private fun mouse(action: String, p: Pair<Float, Float>, button: String = "left", dx: Int = 0, dy: Int = 0, mods: Collection<String> = emptyList(), alive: Boolean = false) =
        ScreenProtocol.mouseMessage(action, p.first, p.second, monitorIndex, button = button, dx = dx, dy = dy, mods = mods, alive = alive)

    private fun mouseMods(): List<String> = if ("mouseMods" in features) RemoteKeys.ordered(keys.mods.active) else emptyList()

    private fun click(x: Float, y: Float, button: String, again: Pair<Float, Float>? = null) {
        if (!inputOn) return
        val p = again ?: pointAt(x, y) ?: return // beside the picture: nothing on the PC there
        endComposing()
        lead(p)
        lastClick = p
        lastClickAt = SystemClock.uptimeMillis()
        mayOpen = true
        ring(p)
        out.now(mouse("click", p, button = button, mods = mouseMods()), SystemClock.uptimeMillis())
        keys.used()
    }

    /** The phone puts the pointer there at once; the PC follows. */
    private fun lead(p: Pair<Float, Float>) {
        pointerX = p.first
        pointerY = p.second
        pointerMovedAt = SystemClock.uptimeMillis()
        placeCursor()
    }

    private fun movePointer(dx: Float, dy: Float, dtMs: Long) {
        if (!viewport.valid) return
        val gain = PointerSpeed.gain(dx, dy, dtMs, density)
        pointerVisible = true
        lead((pointerX + dx * gain / viewport.width).coerceIn(0f, 1f) to (pointerY + dy * gain / viewport.height).coerceIn(0f, 1f))
        glideRest = null
        if (viewport.ensureVisible(pointerX, pointerY, 48 * density)) place()
        sendMove()
    }

    private fun sendMove() = out.move(mouse("move", pointerX to pointerY), SystemClock.uptimeMillis())

    private fun pan(dx: Float, dy: Float) {
        glideRest = null
        viewport.panBy(dx, dy)
        place()
    }

    private fun startWheel(x: Float, y: Float) {
        if (!inputOn) return
        endComposing()
        wheel.reset()
        pointAt(x, y, clamp = true)?.let { wheelAt = it; lead(it) }
    }

    private fun scrollBy(dx: Float, dy: Float) {
        if (!inputOn) return
        wheel.add(dx, dy)
        flushWheel(SystemClock.uptimeMillis())
    }

    private fun flushWheel(now: Long) {
        if (now - wheelSentAt < WHEEL_MS) return
        val (h, v) = wheel.take()
        if (h == 0 && v == 0) return
        wheelSentAt = now
        out.now(mouse("wheel", wheelAt, dx = h, dy = v, mods = mouseMods()), now)
    }

    private fun startFling(vx: Float, vy: Float, pans: Boolean) {
        flingPans = pans
        fling.start(vx, vy, SystemClock.uptimeMillis(), minSpeed = 250 * density)
        runFrames()
    }

    /** Runs once per display frame while something moves: waiting moves, the wheel, flings, a drag at the edge. */
    private fun runFrames() {
        if (framing) return
        framing = true
        Choreographer.getInstance().postFrameCallback(frame)
    }

    private fun onFrame() {
        framing = false
        val now = SystemClock.uptimeMillis()
        fling.step(now)?.let { (dx, dy) -> if (flingPans) pan(dx, dy) else scrollBy(dx, dy) }
        if (dragging && !trackpad) {
            val (ex, ey) = viewport.edgePull(dragX, dragY, 32 * density)
            if (ex != 0f || ey != 0f) {
                val x = viewport.x
                val y = viewport.y
                viewport.panBy(ex * 10 * density, ey * 10 * density)
                if (x != viewport.x || y != viewport.y) {
                    place()
                    viewport.toPc(dragX, dragY, clamp = true)?.let { lead(it); sendMove() }
                }
            }
        }
        if (inputOn) {
            flushWheel(now)
            out.tick(now)
            if (dragging) out.keepAlive(now, ALIVE_MS)
        }
        if (gestures.state != RemoteGestures.State.IDLE || fling.running) runFrames()
        else if (inputOn) flushRest()
    }

    /** The last bit of a scroll and a move still waiting, after the fingers left. */
    private fun flushRest() {
        wheelSentAt = 0
        val now = SystemClock.uptimeMillis()
        flushWheel(now)
        out.tick(now + 1000)
    }

    /** Shows where a click went, at once: the PC's picture of it comes later. */
    private fun ring(p: Pair<Float, Float>, large: Boolean = false) {
        val (x, y) = viewport.toView(p.first, p.second) ?: return
        val half = 22 * density
        ring.animate().cancel()
        ring.translationX = x - half
        ring.translationY = y - half
        ring.alpha = 1f
        ring.scaleX = if (large) 1.6f else 0.4f
        ring.scaleY = ring.scaleX
        ring.visibility = View.VISIBLE
        val to = if (large) 1.3f else 1f
        ring.animate().scaleX(to).scaleY(to).alpha(0f).setDuration(if (large) 450 else 280).withEndAction { ring.visibility = View.GONE }.start()
    }

    private fun setControlMode(on: Boolean) {
        stopTouch()
        if (!on) {
            hideKeyboard()
            out.clear()
        }
        remoteActive = on
        keys.reset()
        keyboardButton.visibility = if (on) View.VISIBLE else View.GONE
        modeButton.visibility = if (on) View.VISIBLE else View.GONE
        if (on) keyInput.requestFocus() // a hardware keyboard types without the phone's keyboard open
        layoutBars()
    }

    /** A top-bar icon on (accent on the keycap background) or off; [label] = what a tap does now. */
    private fun showOn(button: ImageView, on: Boolean, label: Int) {
        button.setBackgroundResource(if (on) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
        button.imageTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, if (on) R.color.accent else R.color.keybar_text))
        button.contentDescription = getString(label)
        button.tooltipText = getString(label)
    }

    private fun say(text: String) {
        toast?.cancel()
        toast = Toast.makeText(this, text, Toast.LENGTH_LONG).apply { show() }
    }

    // ---- keyboard

    private fun sendKey(vk: Int, own: Set<String>) {
        if (!keysOn()) return
        out.now(ScreenProtocol.keyMessage(vk, RemoteKeys.ordered(own + keys.mods.active)), SystemClock.uptimeMillis())
        keys.used()
    }

    private fun sendText(text: String) {
        if (!keysOn()) return
        val shortcut = (keys.mods.active - "shift").isNotEmpty()
        // shortcut: the PC takes about 6000 characters at once (120 messages' worth); longer texts go by 폰 → PC 붙여넣기.
        var at = 0
        while (at < text.length) {
            var end = minOf(text.length, at + ScreenProtocol.MAX_TEXT)
            if (end < text.length && text[end - 1].isHighSurrogate()) end--
            out.now(RemoteKeys.forText(text.substring(at, end), keys.mods.active), SystemClock.uptimeMillis())
            at = end
        }
        keys.used()
        // Ctrl + C was no text: the phone's keyboard must not go on composing a word with that c.
        if (shortcut) handler.post(::restartIme)
    }

    private fun restartIme() {
        bridge.forget()
        getSystemService(InputMethodManager::class.java)?.restartInput(keyInput)
    }

    /** Before a click or a key of the key row: what is being composed goes first, and the IME starts afresh. */
    private fun endComposing() {
        if (bridge.composing.isEmpty()) return
        bridge.finishComposing()
        getSystemService(InputMethodManager::class.java)?.restartInput(keyInput)
    }

    private fun toggleKeyboard() {
        if (imeVisible) hideKeyboard() else showKeyboard(manual = true)
    }

    private fun showKeyboard(manual: Boolean) {
        keyboardManual = manual
        keyInput.requestFocus()
        // Right after requestFocus the IME is not bound to the view yet and a show request can be dropped (the
        // keyboard did not come up for a click into a PC text field): ask once the focus change went through.
        keyInput.post {
            val imm = getSystemService(InputMethodManager::class.java)
            if (imm?.showSoftInput(keyInput, InputMethodManager.SHOW_IMPLICIT) != true) {
                WindowCompat.getInsetsController(window, keyInput).show(WindowInsetsCompat.Type.ime())
            }
        }
    }

    private fun hideKeyboard() {
        keyboardManual = false
        bridge.finishComposing()
        WindowCompat.getInsetsController(window, keyInput).hide(WindowInsetsCompat.Type.ime())
    }

    // ---- clipboard: only when a button asks for it

    private fun pasteToPc() {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(this)?.toString().orEmpty() else ""
        when {
            text.isEmpty() -> say(getString(R.string.screen_phone_clip_empty))
            text.length > ScreenProtocol.MAX_CLIP -> say(getString(R.string.screen_phone_clip_long, ScreenProtocol.MAX_CLIP))
            else -> {
                endComposing()
                out.now(ScreenProtocol.clipSetMessage(text), SystemClock.uptimeMillis())
            }
        }
    }

    private fun copied(c: ScreenProtocol.Control.Clip) {
        if (c.error != null) return say(getString(R.string.screen_pc_clip_failed))
        if (c.text.isEmpty()) return say(getString(R.string.screen_pc_clip_empty))
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(getString(R.string.pc_screen), c.text))
        // Android 13+ shows the copied text itself.
        if (c.truncated) say(getString(R.string.screen_pc_clip_cut))
        else if (Build.VERSION.SDK_INT < 33) say(getString(R.string.screen_pc_clip_done))
    }

    // ---- menu

    private fun showMenu() {
        handler.removeCallbacks(hideBars)
        val sheet = BottomSheetDialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (density * 12).toInt(), 0, (density * 16).toInt())
        }
        fun row(icon: Int, label: String, action: () -> Unit) {
            val v = layoutInflater.inflate(R.layout.item_sheet_action, box, false)
            v.findViewById<ImageView>(R.id.actionIcon).setImageResource(icon)
            v.findViewById<TextView>(R.id.actionLabel).text = label
            v.setOnClickListener {
                sheet.dismiss()
                action()
            }
            box.addView(v)
        }
        if (remoteActive && "clipboard" in features) {
            row(R.drawable.ic_paste, getString(R.string.screen_paste_to_pc), ::pasteToPc)
            row(R.drawable.ic_copy, getString(R.string.screen_copy_from_pc)) { socket?.send(ScreenProtocol.clipGetMessage()) }
        }
        row(R.drawable.ic_fit_screen, getString(R.string.screen_fit), ::pickFit)
        row(R.drawable.ic_tune, getString(R.string.screen_quality, getString(qualityName(prefs.screenQuality)), videoW, videoH), ::pickQuality)
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        row(R.drawable.ic_rotate, getString(if (landscape) R.string.screen_rotate_port else R.string.screen_rotate_land)) {
            requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        if (!landscape) row(R.drawable.ic_fullscreen, getString(if (prefs.screenFull) R.string.screen_full_off else R.string.screen_full_on)) {
            prefs.screenFull = !prefs.screenFull
            showBars(true)
        }
        if (remoteActive) {
            row(R.drawable.ic_keyboard, getString(if (prefs.screenTypingZoom) R.string.screen_typing_zoom_on else R.string.screen_typing_zoom_off)) {
                prefs.screenTypingZoom = !prefs.screenTypingZoom
                if (prefs.screenTypingZoom) {
                    if (imeVisible) typing.opened()
                    showTyping()
                } else typing.closed()?.let { back -> glide { back } }
            }
            row(R.drawable.ic_visibility, getString(R.string.screen_view_only_on)) {
                prefs.screenViewOnly = true
                socket?.send(ScreenProtocol.controlMessage(false))
            }
            row(R.drawable.ic_help, getString(R.string.screen_help), ::showHelp)
        }
        if (ChatWith.offered(this)) row(R.drawable.ic_chat, getString(R.string.chatwith), ::chatWithFrame)
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
        // In landscape the sheet would open half way: all rows at once.
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.setOnDismissListener { if (barsShown) showBars(true) }
        sheet.show()
    }

    private fun qualityName(q: ScreenQuality) = when (q) {
        ScreenQuality.AUTO -> R.string.screen_quality_auto
        ScreenQuality.SHARP -> R.string.screen_quality_sharp
        ScreenQuality.SAVING -> R.string.screen_quality_saving
    }

    private fun pickQuality() {
        val all = ScreenQuality.entries
        fun title() = getString(R.string.screen_quality_use, use.mbPerMinute(SystemClock.elapsedRealtime()))
        val dialog = AlertDialog.Builder(this)
            .setTitle(title())
            .setSingleChoiceItems(all.map { getString(qualityName(it)) }.toTypedArray(), all.indexOf(prefs.screenQuality)) { dialog, which ->
                dialog.dismiss()
                if (prefs.screenQuality == all[which]) return@setSingleChoiceItems
                prefs.screenQuality = all[which]
                stop() // the PC takes it when the stream is opened
                start()
            }
            .show()
        lifecycleScope.launch {
            while (dialog.isShowing) {
                delay(1000)
                dialog.setTitle(title())
            }
        }
    }

    private fun pickFit() {
        AlertDialog.Builder(this)
            .setTitle(R.string.screen_fit)
            .setItems(arrayOf(getString(R.string.screen_fit_all), getString(R.string.screen_fit_fill), getString(R.string.screen_fit_actual))) { _, which ->
                stopGlide()
                typing.userZoomed()
                viewport.fitTo(RemoteViewport.Fit.entries[which])
                place()
            }
            .show()
    }

    /** What the fingers do in the mode that is on. */
    private fun showHelp() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((density * 24).toInt(), (density * 8).toInt(), (density * 24).toInt(), 0)
        }
        for (line in resources.getStringArray(if (trackpad) R.array.screen_help_trackpad else R.array.screen_help_touch)) {
            val (what, does) = line.split('|')
            val row = LinearLayout(this).apply { setPadding(0, (density * 7).toInt(), 0, (density * 7).toInt()) }
            fun cell(text: String, color: Int, weight: Float) = row.addView(TextView(this).apply {
                this.text = text
                textSize = 14f
                setTextColor(ContextCompat.getColor(context, color))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight))
            cell(what, R.color.text_secondary, 5f)
            cell(does, R.color.text_primary, 6f)
            box.addView(row)
        }
        AlertDialog.Builder(this)
            .setTitle(if (trackpad) R.string.screen_help_trackpad_title else R.string.screen_help_touch_title)
            .setView(androidx.core.widget.NestedScrollView(this).apply { addView(box) })
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    /** 이것으로 챗: the picture as it is now, whole. */
    private fun chatWithFrame() {
        val frame = if (decoder?.hasPicture == true && videoW > 0 && videoH > 0) {
            video.setTransform(null) // the copy takes the transform with it
            video.getBitmap(videoW, videoH).also { place() }
        } else null
        if (frame == null) {
            say(getString(R.string.screen_waiting))
            return
        }
        val out = java.io.ByteArrayOutputStream()
        frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        frame.recycle()
        val name = com.neststudio.pocketshell.core.ChatSource.fileName("screen", "jpg", java.time.LocalDateTime.now())
        ChatWith.start(this, ChatWith.Item.Bytes(name, out.toByteArray()))
    }

    /** The monitor button: straight to the next PC monitor (0 → 1 → … → 0), "모니터 2/3" briefly. */
    private fun nextMonitor() {
        // From the one asked for last: quick taps go on before the PC's hello for the previous one arrived.
        val next = ScreenProtocol.nextMonitor(monitors, wantedMonitor) ?: return
        switchMonitor(next.index)
        say(getString(R.string.screen_monitor_now, monitors.indexOf(next) + 1, monitors.size))
    }

    private fun switchMonitor(index: Int) {
        if (index == wantedMonitor) return
        wantedMonitor = index
        socket?.send(ScreenProtocol.monitorMessage(index))
    }

    private fun pickMonitor() {
        if (monitors.size < 2) return
        val labels = monitors.map { m ->
            val base = getString(R.string.screen_monitor_item, m.index + 1, m.width, m.height)
            if (m.primary) getString(R.string.screen_monitor_primary, base) else base
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.screen_monitor_pick)
            .setSingleChoiceItems(labels, monitors.indexOfFirst { it.index == monitorIndex }) { dialog, which ->
                dialog.dismiss()
                switchMonitor(monitors[which].index)
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        resumedNow = true
        start()
    }

    override fun onPause() {
        resumedNow = false
        handler.removeCallbacks(reconnect)
        stop()
        super.onPause()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(st)
        place()
        start()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = place()

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        stop() // the decoder lets go of the surface first
        surface?.release()
        surface = null
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit

    private fun start() {
        val out = surface ?: return
        if (!resumedNow || socket != null || connectJob?.isActive == true) return
        val gen = ++generation
        showStatus(if (retries > 0) getString(R.string.screen_reconnecting, retries, MAX_RETRIES) else getString(R.string.screen_connecting), busy = true)
        decoder = ScreenDecoder(
            out,
            requestKeyFrame = { socket?.requestKeyFrame() },
            onPicture = { runOnUiThread { if (gen == generation) {
                retries = 0
                hideStatus()
            } } },
            onError = { msg -> runOnUiThread { if (gen == generation) failed(getString(R.string.screen_decoder_failed), msg) } },
        )
        val listener = object : ScreenSocket.Listener {
            override fun onFrame(header: ScreenProtocol.FrameHeader, message: ByteArray): Int {
                use.add(message.size, SystemClock.elapsedRealtime())
                return if (gen == generation) decoder?.offer(header, message) ?: 0 else 0
            }

            override fun onControl(control: ScreenProtocol.Control) = runOnUiThread { if (gen == generation) handle(control) }

            override fun onEnded(reason: String, retry: Boolean) = runOnUiThread {
                if (gen == generation) lost(getString(R.string.screen_ended), reason, retry)
            }
        }
        val dm = resources.displayMetrics
        val metered = getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered == true
        val quality = prefs.screenQuality.ask(maxOf(dm.widthPixels, dm.heightPixels), ScreenDecoder.maxWidth(), metered)
        connectJob = lifecycleScope.launch {
            // Cancelling (stop) does not interrupt the blocking open, and withContext then drops its result: the socket
            // is kept here so that one opened for a screen already left is always closed (else the PC keeps streaming).
            var opened: ScreenSocket? = null
            try {
                withContext(Dispatchers.IO) { opened = api.openScreen(quality, wantedMonitor, listener) }
                if (gen != generation) return@launch
                socket = opened
                opened = null
                askControl()
                if (decoder?.hasPicture != true) showStatus(getString(R.string.screen_waiting), busy = true)
            } catch (e: ScreenRefusedException) {
                if (gen != generation) return@launch
                Log.w(TAG, "screen refused", e)
                if (e.code == 423) {
                    failed(getString(R.string.screen_locked), null)
                    showLockedDialog()
                } else {
                    failed(getString(R.string.screen_failed), e.message)
                }
            } catch (e: IOException) {
                if (gen != generation) return@launch
                Log.w(TAG, "screen connect failed", e)
                lost(getString(R.string.screen_failed), "${e.javaClass.simpleName}: ${e.message}", retry = retries > 0)
            } finally {
                opened?.close()
            }
        }
    }

    /** Closes the connection (the PC stops capturing when no one watches) and releases the decoder. */
    private fun stop() {
        generation++
        askedControl = false
        allowed = false
        pointerVisible = false
        if (::gestures.isInitialized) {
            setControlMode(false)
            leaveView()
            placeCursor()
        }
        connectJob?.cancel()
        connectJob = null
        socket?.close()
        socket = null
        decoder?.release()
        decoder = null
    }

    /** Remembers how this monitor was looked at; typing zoom is over. */
    private fun leaveView() {
        stopGlide()
        looks[monitorIndex] = typing.own()
        typing.closed()
    }

    /** Control starts by itself, once per connection; refused or ended by the PC, or 보기만 하기: only the button asks. */
    private fun askControl() {
        val s = socket ?: return // the PC's first messages may come before the connection is handed over
        if (remoteActive || !allowed || refused || askedControl || prefs.screenViewOnly) return
        askedControl = true
        s.send(ScreenProtocol.controlMessage(true))
    }

    private fun handle(c: ScreenProtocol.Control) {
        when (c) {
            is ScreenProtocol.Control.Hello -> {
                val moved = c.index != monitorIndex
                if (moved) {
                    // Another monitor: end a gesture in progress first (its button-up still goes out for the old one),
                    // then look at it the way it was left.
                    stopTouch()
                    leaveView()
                    if (imeVisible) typing.opened()
                    caret = null
                    field = null
                    lastClick = null
                }
                videoW = c.width
                videoH = c.height
                monitorIndex = c.index
                wantedMonitor = c.index
                monitors = c.monitors
                monitorButton.visibility = if (monitors.size > 1) View.VISIBLE else View.GONE
                viewport.setContent(c.width, c.height, c.monitors.firstOrNull { it.index == c.index }?.width ?: c.width)
                val look = looks[c.index] ?: RemoteViewport.Look(1f, 0.5f, 0.5f)
                viewport.show(look)
                if (moved) { // the pointer is still on the other monitor: a trackpad tap starts from the middle of what is seen
                    pointerX = look.cx
                    pointerY = look.cy
                    pointerVisible = false
                }
                place()
            }
            is ScreenProtocol.Control.Remote -> {
                features = c.features
                controlButton.visibility = if (c.allowed && !c.active) View.VISIBLE else View.GONE
                if (c.message != null) say(c.message)
                if (c.active != remoteActive) setControlMode(c.active)
                if (c.active && !prefs.screenHelpShown) {
                    prefs.screenHelpShown = true
                    showHelp()
                }
                allowed = c.allowed
                if (c.active) refused = false else if (c.message != null) refused = true
                askControl()
            }
            is ScreenProtocol.Control.Cursor -> {
                if (c.visible) setShape(c.shape) // what is under the pointer, also while the phone moves it
                if (phoneLeads()) return
                if (c.visible) { // hidden (an app hides it while typing) or on another monitor comes without a place
                    pointerX = c.x
                    pointerY = c.y
                }
                pointerVisible = c.visible
                placeCursor()
            }
            is ScreenProtocol.Control.Focus -> if (remoteActive) {
                // A whole-page field says little about where the typing goes: the click does then.
                caret = if (c.editable) c.caret else null
                field = if (c.editable) c.field?.takeIf { it.height < 0.2f } else null
                val open = mayOpen && c.editable && !imeVisible
                mayOpen = false
                if (open) showKeyboard(manual = false)
                else if (!c.editable && imeVisible && !keyboardManual) hideKeyboard()
                else showTyping()
            }
            is ScreenProtocol.Control.Caret -> if (remoteActive) {
                caret = c.caret
                if (gestures.state == RemoteGestures.State.IDLE && !fling.running) showTyping()
            }
            is ScreenProtocol.Control.Clip -> copied(c)
            is ScreenProtocol.Control.Notice -> say(c.message)
            is ScreenProtocol.Control.State -> when (c.state) {
                "live" -> if (decoder?.hasPicture == true) hideStatus() else showStatus(getString(R.string.screen_waiting), busy = true)
                "locked" -> showStatus(getString(R.string.screen_locked), busy = false)
                "paused" -> showStatus(getString(R.string.screen_paused), busy = false)
                "screensaver" -> {
                    val can = "saver" in features && allowed
                    showStatus(getString(if (!can) R.string.screen_saver else if (remoteActive) R.string.screen_saver_tap else R.string.screen_saver_on), busy = false)
                    saverOn = can
                    endSaver.visibility = if (can) View.VISIBLE else View.GONE
                }
                "nodisplay" -> showStatus(getString(R.string.screen_no_display), busy = false)
                "error" -> showStatus(getString(R.string.screen_host_error, c.message.orEmpty()), busy = true)
            }
        }
    }

    private fun showStatus(text: String, busy: Boolean) {
        covered()
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        status.text = text
        retry.visibility = View.GONE
    }

    /** No live picture: whatever was going on with fingers or keys is over. */
    private fun covered() {
        saverOn = false
        endSaver.visibility = View.GONE
        statusBox.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        stopTouch()
        placeCursor()
    }

    private fun hideStatus() {
        saverOn = false
        statusBox.visibility = View.GONE
        scrim.visibility = View.GONE
        placeCursor()
    }

    /** The connection is gone: tries again by itself a few times (the network changed, the PC restarted its server). */
    private fun lost(title: String, cause: String?, retry: Boolean) {
        if (!retry || !resumedNow || retries >= MAX_RETRIES) return failed(title, cause)
        stop()
        retries++
        showStatus(getString(R.string.screen_reconnecting, retries, MAX_RETRIES), busy = true)
        handler.postDelayed(reconnect, minOf(8000L, 500L shl retries))
    }

    /** The connection or the decoder failed: stop and offer 다시 연결. */
    private fun failed(title: String, cause: String?) {
        stop()
        retries = 0
        covered()
        progress.visibility = View.GONE
        status.text = if (cause.isNullOrBlank()) title else title + "\n" + cause
        retry.visibility = View.VISIBLE
    }

    private fun showLockedDialog() {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(R.string.pc_screen)
            .setMessage(R.string.screen_locked_msg)
            .setPositiveButton(R.string.confirm, null)
            .show()
    }

    companion object {
        private const val TAG = "ScreenActivity"
        private const val MAX_RETRIES = 6
        private const val BARS_MS = 4000L
        /** How long after the phone moved the pointer the PC's own reports of it (always a little late) are ignored. */
        private const val LEAD_MS = 500L
        private const val WHEEL_MS = 33L
        private const val ALIVE_MS = 1000L
        private const val REST_MS = 700L

        fun intent(context: Context) = Intent(context, ScreenActivity::class.java)
    }
}
