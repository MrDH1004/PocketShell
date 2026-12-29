package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ImeBridge
import com.neststudio.pocketshell.core.RemoteKeys
import com.neststudio.pocketshell.core.ScreenGeometry
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.core.Throttle
import com.neststudio.pocketshell.core.TouchGestures
import com.neststudio.pocketshell.core.WheelAccumulator
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ScreenRefusedException
import com.neststudio.pocketshell.net.ScreenSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * PC 화면: the PC desktop, live. View only until 조작 is turned on (and the PC allows it): then one finger clicks /
 * drags / scrolls on the PC ([TouchGestures]), two fingers zoom and move the picture, an extra key row and the
 * phone keyboard type on the PC (opened by itself when a click lands in a text field, or with the keyboard icon). With
 * several PC monitors the monitor icon goes to the next one (long press: pick from the list). The PC captures and
 * encodes only while this screen is in front: the connection is closed in [onPause], which stops it there (and ends
 * control: held buttons are released on the PC).
 * Not in control mode: pinch to zoom, one finger to pan while zoomed; follows the phone's rotation.
 */
class ScreenActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    private lateinit var api: ApiClient
    private lateinit var video: TextureView
    private lateinit var statusBox: View
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var info: TextView
    private var surface: Surface? = null
    private var socket: ScreenSocket? = null
    private var decoder: ScreenDecoder? = null
    private var connectJob: Job? = null
    private var resumedNow = false
    /** Bumped on every start/stop: callbacks of an older connection are ignored. */
    private var generation = 0
    private var videoW = 0
    private var videoH = 0
    private var encoderLabel = ""

    // ---- remote control
    private lateinit var zoom: ZoomPanLayout
    private lateinit var cursorView: ImageView
    private lateinit var keyInput: RemoteKeyInput
    private lateinit var controlBox: View
    private lateinit var composingView: TextView
    private lateinit var monitorButton: ImageView
    private lateinit var controlButton: ImageView
    private lateinit var keyboardButton: ImageView
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var gestures: TouchGestures
    private lateinit var wheel: WheelAccumulator
    private lateinit var bridge: ImeBridge
    private val dragThrottle = Throttle(20)
    private val wheelThrottle = Throttle(33)
    private var monitors: List<ScreenProtocol.Monitor> = emptyList()
    /** Monitor index of the last hello (input coordinates are relative to it) and the one to ask for on reconnect. */
    private var monitorIndex = 0
    private var wantedMonitor = 0
    private var monitorToast: Toast? = null
    private var remoteAllowed = false
    private var remoteActive = false
    /** The user turned 조작 on: asked again after a reconnect (onResume), until turned off. */
    private var wantControl = false
    private var askedControl = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorVisible = false
    private val mods = linkedSetOf<String>()
    private val modButtons = HashMap<String, TextView>()
    private var imeVisible = false
    /** The keyboard was opened with the key button: a click outside a text field does not close it. */
    private var keyboardManual = false
    /** Last point sent during a drag (null = no button down on the PC from this phone). */
    private var dragLast: Pair<Float, Float>? = null
    private var scrollAnchorX = 0f
    private var scrollAnchorY = 0f
    private val holdCheck = Runnable { gestures.holdElapsed(SystemClock.uptimeMillis()) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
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
        info = findViewById(R.id.info)
        findViewById<View>(R.id.back).setOnClickListener { finish() }
        retry.setOnClickListener { start() }
        video.surfaceTextureListener = this
        video.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitVideo() }
        setUpControl()
    }

    private fun setUpControl() {
        zoom = findViewById(R.id.zoom)
        cursorView = findViewById(R.id.cursor)
        keyInput = findViewById(R.id.key_input)
        controlBox = findViewById(R.id.control_box)
        composingView = findViewById(R.id.composing)
        monitorButton = findViewById(R.id.monitor)
        controlButton = findViewById(R.id.control)
        keyboardButton = findViewById(R.id.keyboard)
        val d = resources.displayMetrics.density
        val slop = ViewConfiguration.get(this).scaledTouchSlop.toFloat()
        wheel = WheelAccumulator(pxPerNotch = 40 * d)
        gestures = TouchGestures(slop, object : TouchGestures.Listener {
            override fun tap(x: Float, y: Float) = click(x, y, "left")
            override fun held() { zoom.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
            override fun rightClick(x: Float, y: Float) = click(x, y, "right")
            override fun dragStart(x: Float, y: Float) {
                val p = geometry().toPc(x, y, clamp = true) ?: return
                dragThrottle.reset()
                dragLast = p
                send(ScreenProtocol.mouseMessage("down", p.first, p.second, monitorIndex))
            }
            override fun dragMove(x: Float, y: Float) {
                if (dragLast == null || !dragThrottle.ready(SystemClock.uptimeMillis())) return
                val p = geometry().toPc(x, y, clamp = true) ?: return
                dragLast = p
                send(ScreenProtocol.mouseMessage("move", p.first, p.second, monitorIndex))
            }
            override fun dragEnd(x: Float, y: Float) {
                // Always release a button that went down (the PC takes the up even for an old monitor).
                val last = dragLast ?: return
                dragLast = null
                val p = geometry().toPc(x, y, clamp = true) ?: last
                send(ScreenProtocol.mouseMessage("up", p.first, p.second, monitorIndex))
            }
            override fun scroll(dx: Float, dy: Float) {
                wheel.add(dx, dy)
                if (wheelThrottle.ready(SystemClock.uptimeMillis())) flushWheel()
            }
        })
        bridge = ImeBridge(
            send = { out ->
                when (out) {
                    is ImeBridge.Out.Text -> sendText(out.text)
                    is ImeBridge.Out.Key -> sendKey(out.vk)
                }
            },
            preview = { text ->
                composingView.text = text
                composingView.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
            },
        )
        keyInput.bridge = bridge
        findViewById<View>(R.id.chat).apply {
            visibility = if (ChatWith.offered(this@ScreenActivity)) View.VISIBLE else View.GONE
            setOnClickListener { chatWithFrame() }
        }
        monitorButton.setOnClickListener { nextMonitor() }
        monitorButton.setOnLongClickListener {
            pickMonitor()
            true
        }
        keyboardButton.setOnClickListener { toggleKeyboard() }
        controlButton.setOnClickListener {
            if (remoteActive) {
                wantControl = false
                send(ScreenProtocol.controlMessage(false))
                setControlMode(false)
            } else {
                wantControl = true
                send(ScreenProtocol.controlMessage(true))
            }
        }
        zoom.onTransformChanged = { placeCursor() }
        buildKeys()
        val bar = findViewById<View>(R.id.bar)
        // Top bar below the status bar; the key row above the navigation bar or the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            bar.setPadding(bars.left, bars.top, bars.right, 0)
            controlBox.setPadding(bars.left, 0, bars.right, maxOf(bars.bottom, ime))
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeVisible && !visible) {
                keyboardManual = false
                bridge.finishComposing()
            }
            imeVisible = visible
            showOn(keyboardButton, visible, R.string.screen_keyboard)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(findViewById(R.id.root))
    }

    private fun geometry() = ScreenGeometry(zoom.width.toFloat(), zoom.height.toFloat(), videoW, videoH, zoom.scale, zoom.panX, zoom.panY)

    private fun send(json: String) {
        socket?.send(json)
    }

    private fun click(x: Float, y: Float, button: String) {
        val p = geometry().toPc(x, y) ?: return // on the black bars: nothing on the PC there
        send(ScreenProtocol.mouseMessage("click", p.first, p.second, monitorIndex, button = button))
    }

    private fun flushWheel() {
        val (h, v) = wheel.take()
        if (h == 0 && v == 0) return
        val p = geometry().toPc(scrollAnchorX, scrollAnchorY, clamp = true) ?: return
        send(ScreenProtocol.mouseMessage("wheel", p.first, p.second, monitorIndex, dx = h, dy = v))
    }

    /** One finger in control mode (ZoomPanLayout hands it over; two fingers zoom / pan there). */
    private val controlTouch = object : ZoomPanLayout.ControlTouch {
        override fun onFinger(ev: MotionEvent) {
            val now = SystemClock.uptimeMillis()
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scrollAnchorX = ev.x
                    scrollAnchorY = ev.y
                    wheel.reset()
                    gestures.down(ev.x, ev.y, now)
                    handler.postDelayed(holdCheck, TouchGestures.HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> gestures.move(ev.x, ev.y)
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(holdCheck)
                    val scrolling = gestures.state == TouchGestures.State.SCROLL
                    gestures.up(ev.x, ev.y, now)
                    if (scrolling) flushWheel()
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(holdCheck)
                    gestures.cancel()
                }
            }
        }

        override fun multiTouch() {
            handler.removeCallbacks(holdCheck)
            gestures.cancel()
        }
    }

    private fun setControlMode(on: Boolean) {
        remoteActive = on
        zoom.controlTouch = if (on) controlTouch else null
        controlBox.visibility = if (on) View.VISIBLE else View.GONE
        showOn(controlButton, on, if (on) R.string.screen_control_on else R.string.screen_control)
        keyboardButton.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) {
            handler.removeCallbacks(holdCheck)
            gestures.cancel()
            hideKeyboard()
            clearMods()
        }
    }

    /** A top-bar icon on (accent on the keycap background) or off; [label] = what a tap does now. */
    private fun showOn(button: ImageView, on: Boolean, label: Int) {
        button.setBackgroundResource(if (on) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
        button.imageTintList = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this, if (on) R.color.accent else R.color.keybar_text))
        button.contentDescription = getString(label)
        button.tooltipText = getString(label)
    }

    /** Esc Tab Ctrl Alt Shift Win ← ↑ ↓ → Del Home End, and the keyboard button first. */
    private fun buildKeys() {
        val bar = findViewById<LinearLayout>(R.id.keys)
        val d = resources.displayMetrics.density
        fun key(label: String, onClick: () -> Unit): TextView {
            val tv = TextView(this)
            tv.text = label
            tv.gravity = Gravity.CENTER
            tv.setTextColor(ContextCompat.getColor(this, R.color.keybar_text))
            tv.textSize = 13f
            tv.typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            tv.setPadding((d * 12).toInt(), 0, (d * 12).toInt(), (d * 2).toInt())
            tv.minWidth = (d * 44).toInt()
            tv.isClickable = true
            tv.setBackgroundResource(R.drawable.bg_keycap)
            tv.setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
            lp.marginStart = (d * 1).toInt()
            lp.marginEnd = (d * 1).toInt()
            bar.addView(tv, lp)
            return tv
        }
        key("⌨") { toggleKeyboard() }.contentDescription = getString(R.string.screen_keyboard)
        key("Esc") { sendKey(RemoteKeys.VK_ESCAPE) }
        key("Tab") { sendKey(RemoteKeys.VK_TAB) }
        for ((label, mod) in listOf("Ctrl" to "ctrl", "Alt" to "alt", "Shift" to "shift", "Win" to "win")) {
            modButtons[mod] = key(label) { toggleMod(mod) }
        }
        key("←") { sendKey(RemoteKeys.VK_LEFT) }
        key("↑") { sendKey(RemoteKeys.VK_UP) }
        key("↓") { sendKey(RemoteKeys.VK_DOWN) }
        key("→") { sendKey(RemoteKeys.VK_RIGHT) }
        key("Del") { sendKey(RemoteKeys.VK_DELETE) }
        key("Home") { sendKey(RemoteKeys.VK_HOME) }
        key("End") { sendKey(RemoteKeys.VK_END) }
    }

    /** Sticky modifier for the next key / character. Win tapped again unused = the Win key alone (Start menu). */
    private fun toggleMod(mod: String) {
        if (mod in mods) {
            mods.remove(mod)
            if (mod == "win" && mods.isEmpty()) send(ScreenProtocol.keyMessage(RemoteKeys.VK_LWIN))
        } else {
            mods.add(mod)
        }
        refreshMods()
    }

    private fun clearMods() {
        mods.clear()
        refreshMods()
    }

    private fun refreshMods() {
        for ((mod, tv) in modButtons) tv.setBackgroundResource(if (mod in mods) R.drawable.bg_keycap_on else R.drawable.bg_keycap)
    }

    private fun sendKey(vk: Int) {
        send(ScreenProtocol.keyMessage(vk, RemoteKeys.ordered(mods)))
        if (mods.isNotEmpty()) clearMods()
    }

    private fun sendText(text: String) {
        send(RemoteKeys.forText(text, mods))
        if (mods.isNotEmpty()) clearMods()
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

    /** The monitor button: straight to the next PC monitor (0 → 1 → … → 0), "모니터 2/3" briefly. */
    /** 이것으로 챗: the picture as it is now. */
    private fun chatWithFrame() {
        val frame = if (decoder?.hasPicture == true && videoW > 0 && videoH > 0) video.getBitmap(videoW, videoH) else null
        if (frame == null) {
            Toast.makeText(this, R.string.screen_waiting, Toast.LENGTH_SHORT).show()
            return
        }
        val out = java.io.ByteArrayOutputStream()
        frame.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, out)
        frame.recycle()
        val name = com.neststudio.pocketshell.core.ChatSource.fileName("screen", "jpg", java.time.LocalDateTime.now())
        ChatWith.start(this, ChatWith.Item.Bytes(name, out.toByteArray()))
    }

    private fun nextMonitor() {
        // From the one asked for last: quick taps go on before the PC's hello for the previous one arrived.
        val next = ScreenProtocol.nextMonitor(monitors, wantedMonitor) ?: return
        switchMonitor(next.index)
        monitorToast?.cancel()
        monitorToast = Toast.makeText(this, getString(R.string.screen_monitor_now, monitors.indexOf(next) + 1, monitors.size), Toast.LENGTH_SHORT)
            .apply { show() }
    }

    private fun switchMonitor(index: Int) {
        if (index == wantedMonitor) return
        wantedMonitor = index
        send(ScreenProtocol.monitorMessage(index))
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

    /** The PC pointer over the picture (the video has none), moving with zoom / pan. */
    private fun placeCursor() {
        val p = if (cursorVisible && statusBox.visibility != View.VISIBLE) geometry().toView(cursorX, cursorY) else null
        if (p == null) {
            cursorView.visibility = View.GONE
            return
        }
        val tip = 2 * resources.displayMetrics.density // the arrow's tip in ic_cursor
        cursorView.translationX = p.first - tip
        cursorView.translationY = p.second - tip / 2
        cursorView.visibility = View.VISIBLE
    }

    override fun onResume() {
        super.onResume()
        resumedNow = true
        start()
    }

    override fun onPause() {
        resumedNow = false
        stop()
        super.onPause()
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(st)
        fitVideo()
        start()
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = fitVideo()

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
        showStatus(getString(R.string.screen_connecting), busy = true)
        decoder = ScreenDecoder(
            out,
            requestKeyFrame = { socket?.requestKeyFrame() },
            onPicture = { runOnUiThread { if (gen == generation) hideStatus() } },
            onError = { msg -> runOnUiThread { if (gen == generation) failed(getString(R.string.screen_decoder_failed), msg) } },
        )
        val listener = object : ScreenSocket.Listener {
            override fun onFrame(header: ScreenProtocol.FrameHeader, message: ByteArray) {
                if (gen == generation) decoder?.offer(header, message)
            }

            override fun onControl(control: ScreenProtocol.Control) = runOnUiThread { if (gen == generation) handle(control) }

            override fun onEnded(reason: String) = runOnUiThread {
                if (gen == generation) failed(getString(R.string.screen_ended), reason)
            }
        }
        // The phone's long side is enough: the PC scales down to it (and never above 1920).
        val dm = resources.displayMetrics
        val maxSize = maxOf(dm.widthPixels, dm.heightPixels).coerceIn(720, ScreenProtocol.DEFAULT_MAX_SIZE)
        connectJob = lifecycleScope.launch {
            // Cancelling (stop) does not interrupt the blocking open, and withContext then drops its result: the socket
            // is kept here so that one opened for a screen already left is always closed (else the PC keeps streaming).
            var opened: ScreenSocket? = null
            try {
                withContext(Dispatchers.IO) { opened = api.openScreen(maxSize, ScreenProtocol.DEFAULT_FPS, wantedMonitor, listener) }
                if (gen != generation) return@launch
                socket = opened
                opened = null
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
                failed(getString(R.string.screen_failed), "${e.javaClass.simpleName}: ${e.message}")
            } finally {
                opened?.close()
            }
        }
    }

    /** Closes the connection (the PC stops capturing when no one watches) and releases the decoder. */
    private fun stop() {
        generation++
        askedControl = false
        cursorVisible = false
        if (::zoom.isInitialized) {
            setControlMode(false)
            placeCursor()
        }
        connectJob?.cancel()
        connectJob = null
        socket?.close()
        socket = null
        decoder?.release()
        decoder = null
    }

    private fun handle(c: ScreenProtocol.Control) {
        when (c) {
            is ScreenProtocol.Control.Hello -> {
                if (c.index != monitorIndex) {
                    // Another monitor: end a gesture in progress first (its button-up still goes out for the old one),
                    // then start from the whole picture.
                    handler.removeCallbacks(holdCheck)
                    gestures.cancel()
                    zoom.reset()
                }
                videoW = c.width
                videoH = c.height
                monitorIndex = c.index
                wantedMonitor = c.index
                monitors = c.monitors
                monitorButton.visibility = if (monitors.size > 1) View.VISIBLE else View.GONE
                encoderLabel = if (c.encoder == "hw") "GPU" else "CPU"
                info.text = getString(R.string.screen_info, c.width, c.height, encoderLabel)
                fitVideo()
                placeCursor()
            }
            is ScreenProtocol.Control.Remote -> {
                remoteAllowed = c.allowed
                controlButton.visibility = if (c.allowed) View.VISIBLE else View.GONE
                if (c.message != null) Toast.makeText(this, c.message, Toast.LENGTH_SHORT).show()
                if (c.active != remoteActive) {
                    setControlMode(c.active)
                    if (c.active) Toast.makeText(this, R.string.screen_control_started, Toast.LENGTH_LONG).show()
                }
                if (!c.active) {
                    if (c.message != null) wantControl = false // refused: do not ask again on reconnect
                    else if (wantControl && c.allowed && !askedControl) {
                        askedControl = true // after a reconnect: control again, as the user left it
                        send(ScreenProtocol.controlMessage(true))
                    }
                }
            }
            is ScreenProtocol.Control.Cursor -> {
                cursorX = c.x
                cursorY = c.y
                cursorVisible = c.visible
                placeCursor()
            }
            is ScreenProtocol.Control.Focus -> if (remoteActive) {
                if (c.editable && !imeVisible) showKeyboard(manual = false)
                else if (!c.editable && imeVisible && !keyboardManual) hideKeyboard()
            }
            is ScreenProtocol.Control.Notice -> Toast.makeText(this, c.message, Toast.LENGTH_LONG).show()
            is ScreenProtocol.Control.State -> when (c.state) {
                "live" -> if (decoder?.hasPicture == true) hideStatus() else showStatus(getString(R.string.screen_waiting), busy = true)
                "locked" -> showStatus(getString(R.string.screen_locked), busy = false)
                "paused" -> showStatus(getString(R.string.screen_paused), busy = false)
                "screensaver" -> showStatus(getString(R.string.screen_saver), busy = false)
                "nodisplay" -> showStatus(getString(R.string.screen_no_display), busy = false)
                "error" -> showStatus(getString(R.string.screen_host_error, c.message.orEmpty()), busy = true)
            }
        }
    }

    /** Letterboxes the picture in the view (TextureView stretches it otherwise); zoom is applied on top by the parent. */
    private fun fitVideo() {
        val vw = video.width.toFloat()
        val vh = video.height.toFloat()
        if (videoW <= 0 || videoH <= 0 || vw <= 0f || vh <= 0f) return
        val scale = minOf(vw / videoW, vh / videoH)
        val m = Matrix()
        m.setScale(videoW * scale / vw, videoH * scale / vh, vw / 2f, vh / 2f)
        video.setTransform(m)
        if (::zoom.isInitialized) placeCursor()
    }

    private fun showStatus(text: String, busy: Boolean) {
        statusBox.visibility = View.VISIBLE
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        status.text = text
        retry.visibility = View.GONE
    }

    private fun hideStatus() {
        statusBox.visibility = View.GONE
        placeCursor()
    }

    /** The connection or the decoder failed: stop and offer 다시 연결. */
    private fun failed(title: String, cause: String?) {
        stop()
        statusBox.visibility = View.VISIBLE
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

        fun intent(context: Context) = Intent(context, ScreenActivity::class.java)
    }
}
