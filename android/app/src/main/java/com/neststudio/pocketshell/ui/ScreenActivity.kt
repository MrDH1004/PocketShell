package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.ScreenProtocol
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.ScreenRefusedException
import com.neststudio.pocketshell.net.ScreenSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * PC 화면: the PC desktop, live and view only (the phone sends nothing but key-frame requests). The PC captures and
 * encodes only while this screen is in front: the connection is closed in [onPause], which stops it there.
 * Pinch to zoom, one finger to pan while zoomed; follows the phone's rotation.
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

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_screen)
        api = (application as PkshellApp).api() ?: run {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        findViewById<View>(R.id.bar).applySystemInsets(includeIme = false)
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
                withContext(Dispatchers.IO) { opened = api.openScreen(maxSize, ScreenProtocol.DEFAULT_FPS, listener) }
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
                videoW = c.width
                videoH = c.height
                encoderLabel = if (c.encoder == "hw") "GPU" else "CPU"
                info.text = getString(R.string.screen_info, c.width, c.height, encoderLabel)
                fitVideo()
            }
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
    }

    private fun showStatus(text: String, busy: Boolean) {
        statusBox.visibility = View.VISIBLE
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        status.text = text
        retry.visibility = View.GONE
    }

    private fun hideStatus() {
        statusBox.visibility = View.GONE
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
