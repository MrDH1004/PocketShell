package com.neststudio.pocketshell.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.google.android.material.appbar.MaterialToolbar
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.net.ApiClient

/**
 * Plays a PC video in the app, streamed from `GET /api/files/content` with Range requests (plays while loading,
 * seeks without downloading the whole file). Requests go through the app's pinned OkHttp client with the device
 * token. The player lives from onStart to onStop; the position survives leaving and coming back.
 */
@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {

    private lateinit var api: ApiClient
    private lateinit var path: String
    private lateinit var name: String
    private lateinit var toolbar: MaterialToolbar
    private lateinit var playerView: PlayerView
    private lateinit var messageView: TextView

    private var player: ExoPlayer? = null
    private var position = 0L
    private var playWhenReady = true
    /** Shown error: the player is not restarted on onStart until the screen is reopened. */
    private var failed = false

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) FileTransfers.download(this, api, path, uri, name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val apiClient = (application as PkshellApp).api()
        path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        name = intent.getStringExtra(EXTRA_NAME).orEmpty()
        val size = intent.getLongExtra(EXTRA_SIZE, -1)
        if (apiClient == null || path.isEmpty()) {
            finish()
            return
        }
        api = apiClient
        savedInstanceState?.let {
            position = it.getLong(STATE_POSITION)
            playWhenReady = it.getBoolean(STATE_PLAYING, true)
        }

        toolbar = MaterialToolbar(this).apply {
            title = name
            subtitle = if (size >= 0) FilePreview.humanSize(size) else null
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, R.string.files_download).setIcon(R.drawable.ic_download)
                .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener { com.neststudio.pocketshell.net.TailscaleControl.holdForPicker(); save.launch(name); true }
        }
        playerView = PlayerView(this).apply {
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
            setFullscreenButtonClickListener { setFullscreen(it) }
        }
        messageView = TextView(this).apply {
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val pad = (resources.displayMetrics.density * 24).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        val body = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(messageView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        setContentView(root)
        root.applySystemInsets(includeIme = false)
    }

    override fun onStart() {
        super.onStart()
        if (!failed) startPlayer()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        player?.let {
            position = it.currentPosition
            playWhenReady = it.playWhenReady
        }
        outState.putLong(STATE_POSITION, position)
        outState.putBoolean(STATE_PLAYING, playWhenReady)
    }

    private fun startPlayer() {
        if (player != null) return
        val url = api.contentUrl(path)
        if (url == null) {
            showError(getString(R.string.video_no_host))
            return
        }
        // The app's own client: pinned PC certificate, no trust-all. The token rides on every (Range) request.
        val source = OkHttpDataSource.Factory(api.http).setDefaultRequestProperties(api.authHeaders())
        val p = ExoPlayer.Builder(this)
            // Other sound (a call, the music player) and the video take turns.
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                val unsupported = error.errorCode in UNSUPPORTED_CODES
                com.neststudio.pocketshell.DiagLog.add("video: ${error.errorCodeName}: ${error.message}")
                showError(getString(if (unsupported) R.string.video_unsupported else R.string.video_loading_failed, reason(error)))
            }

            override fun onTracksChanged(tracks: Tracks) {
                // The device has no decoder for the picture (e.g. some HEVC / AV1 files): ExoPlayer would play sound only.
                if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSupported(C.TRACK_TYPE_VIDEO)) {
                    showError(getString(R.string.video_unsupported, videoFormat(tracks)))
                }
            }
        })
        p.setMediaSource(ProgressiveMediaSource.Factory(source).createMediaSource(MediaItem.fromUri(url)))
        p.playWhenReady = playWhenReady
        p.seekTo(position)
        p.prepare()
        playerView.player = p
        player = p
    }

    private fun releasePlayer() {
        val p = player ?: return
        position = p.currentPosition
        playWhenReady = p.playWhenReady
        playerView.player = null
        p.release()
        player = null
    }

    private fun showError(text: String) {
        failed = true
        releasePlayer()
        playerView.visibility = View.GONE
        messageView.text = text
        messageView.visibility = View.VISIBLE
    }

    /** Fullscreen: landscape, system bars and the toolbar hidden (swipe from an edge shows the bars for a moment). */
    private fun setFullscreen(on: Boolean) {
        requestedOrientation = if (on) ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        toolbar.visibility = if (on) View.GONE else View.VISIBLE
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun reason(error: PlaybackException): String {
        val http = generateSequence(error.cause) { it.cause }
            .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        return if (http != null) "HTTP ${http.responseCode}" else error.errorCodeName
    }

    private fun videoFormat(tracks: Tracks): String =
        tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO }?.mediaTrackGroup?.getFormat(0)
            ?.let { it.codecs ?: it.sampleMimeType }.orEmpty()

    companion object {
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val STATE_POSITION = "position"
        private const val STATE_PLAYING = "playing"

        /** The phone cannot read the container or decode the streams: downloading and another app may still work. */
        internal val UNSUPPORTED_CODES = setOf(
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        )

        fun intent(context: Context, path: String, name: String, size: Long): Intent =
            Intent(context, VideoPlayerActivity::class.java)
                .putExtra(EXTRA_PATH, path)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_SIZE, size)
    }
}
