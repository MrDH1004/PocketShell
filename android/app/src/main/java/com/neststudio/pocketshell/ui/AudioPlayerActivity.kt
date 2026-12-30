package com.neststudio.pocketshell.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.common.util.concurrent.ListenableFuture
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AudioFiles
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.FileSort
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.launch
import org.json.JSONException
import java.io.IOException

/**
 * A PC music file: name, seek bar, previous / next in the same folder (the browser's order). [AudioService] does the playing, so
 * it goes on with the screen off or in another app; closing this screen ends it. One screen at a time ([intent]).
 */
@OptIn(UnstableApi::class)
class AudioPlayerActivity : AppCompatActivity() {
    private var pc = ""
    private var path = ""
    private var name = ""
    private var size = -1L
    private var modified = ""

    /** A file was asked for and not handed to the player yet. */
    private var pending = false
    private var autoplay = true
    private var position = 0L

    private var connecting: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    private lateinit var toolbar: MaterialToolbar
    private lateinit var cover: ImageView
    private lateinit var nameView: TextView
    private lateinit var infoView: TextView
    private lateinit var errorView: TextView
    private lateinit var retryButton: View
    private lateinit var externalButton: View
    private lateinit var seek: SeekBar
    private lateinit var times: View
    private lateinit var elapsedView: TextView
    private lateinit var totalView: TextView
    private lateinit var prevButton: ImageButton
    private lateinit var playButton: ImageButton
    private lateinit var nextButton: ImageButton
    private var dragging = false
    private val tick = object : Runnable {
        override fun run() {
            showTime()
            seek.postDelayed(this, TICK_MS)
        }
    }

    private val api: ApiClient? get() = (application as PkshellApp).let { app -> app.store.get(pc)?.let(app::apiFor) }

    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val a = api
        if (uri != null && a != null) FileTransfers.download(this, a, savePath, uri, PcPath.name(savePath))
    }
    /** The file 다운로드 was pressed for: the next one may be playing by the time a place is picked. */
    private var savePath = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        buildViews()
        if (savedInstanceState == null) take(intent) else savedInstanceState.let {
            // Back after the system ended the app: the same file, waiting for ▶.
            read(it)
            position = it.getLong(STATE_POSITION)
            savePath = it.getString(STATE_SAVE).orEmpty()
            autoplay = false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
        controller?.let(::begin)
    }

    private fun take(intent: Intent) {
        val extras = intent.extras ?: return
        if (extras.getString(EXTRA_PATH).isNullOrEmpty()) return // the notification: what is playing
        read(extras)
        pending = true
        autoplay = true
        position = 0
    }

    private fun read(b: Bundle) {
        pc = b.getString(EXTRA_PC).orEmpty()
        path = b.getString(EXTRA_PATH).orEmpty()
        name = b.getString(EXTRA_NAME).orEmpty()
        size = b.getLong(EXTRA_SIZE, -1)
        modified = b.getString(EXTRA_MODIFIED).orEmpty()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putAll(extras(pc, path, name, size, modified))
        outState.putLong(STATE_POSITION, controller?.currentPosition ?: position)
        outState.putString(STATE_SAVE, savePath)
    }

    override fun onStart() {
        super.onStart()
        AudioService.screenShown = true
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, AudioService::class.java))).buildAsync()
        connecting = future
        future.addListener({
            if (connecting !== future || future.isCancelled) return@addListener
            val c = try {
                future.get()
            } catch (e: java.util.concurrent.ExecutionException) {
                com.neststudio.pocketshell.DiagLog.add("audio: no player: ${e.cause}")
                return@addListener
            }
            controller = c
            c.addListener(listener)
            begin(c)
            tick.run()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onPause() {
        super.onPause()
        // Closed: the music ends with the screen. Here and not in onStop, which may come after the next file has started.
        if (isFinishing) AudioService.running?.stopAll()
    }

    override fun onStop() {
        super.onStop()
        AudioService.screenShown = false
        controller?.let { position = it.currentPosition; it.removeListener(listener) }
        seek.removeCallbacks(tick)
        controller = null
        connecting?.let(MediaController::releaseFuture)
        connecting = null
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        update()
    }

    private fun begin(c: MediaController) {
        if (pending || c.mediaItemCount == 0) {
            if (path.isEmpty()) return finish() // from an old notification, nothing to play
            pending = false
            c.setMediaItem(AudioService.item(pc, path, name, size, modified), position)
            c.playWhenReady = autoplay
            c.prepare()
            autoplay = false
            loadFolder()
        }
        update()
    }

    /** The other music files of the folder, for previous / next and playing on. Without them the file itself still plays. */
    private fun loadFolder() {
        val folder = PcPath.parentOrTop(path).ifEmpty { return }
        val a = api ?: return
        val (wantedPc, wanted) = pc to path
        lifecycleScope.launch {
            val entries = try {
                a.listFiles(folder).entries
            } catch (e: IOException) {
                return@launch
            } catch (e: JSONException) {
                return@launch
            }
            val prefs = UiPrefs(this@AudioPlayerActivity)
            AudioService.running?.fill(wanted, wantedPc, folder, AudioFiles.inFolder(entries, FileSort.of(prefs.fileSort), prefs.fileSortReverse))
        }
    }

    /** Asks the PC first: that finds the address that works now (another Wi-Fi, Tailscale). */
    private fun retry() {
        val c = controller ?: return
        showError(null)
        infoView.setText(R.string.files_loading)
        val a = api
        lifecycleScope.launch {
            try {
                a?.listFiles(PcPath.parentOrTop(path))
            } catch (e: IOException) {
                // the player's own request reports it
            } catch (e: JSONException) {
            }
            c.prepare()
            c.play()
            if (c.mediaItemCount == 1) loadFolder()
        }
    }

    /** After a file that failed the player is stopped: the one stepped to has to be loaded. */
    private fun resume(c: MediaController) {
        if (c.playbackState == Player.STATE_IDLE) c.prepare()
        if (AudioService.isUnplayable(c.currentTracks)) c.play() // it was paused for that file only
    }

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = update()
    }

    private fun update() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            // 종료 in the notification while this screen shows: nothing left to control.
            if (!pending) finish()
            return
        }
        c.currentMediaItem?.let {
            val more = it.mediaMetadata.extras
            path = it.mediaId
            name = it.mediaMetadata.title?.toString() ?: PcPath.name(path)
            pc = more?.getString(AudioService.PC) ?: pc
            size = more?.getLong(AudioService.SIZE, -1) ?: -1
            modified = more?.getString(AudioService.MODIFIED).orEmpty()
        }
        toolbar.title = PcPath.name(PcPath.parentOrTop(path))
        toolbar.subtitle = if (c.mediaItemCount > 1) getString(R.string.files_image_position, c.currentMediaItemIndex + 1, c.mediaItemCount) else null
        nameView.text = name
        infoView.text = listOfNotNull(c.mediaMetadata.artist?.toString(), if (size >= 0) FilePreview.humanSize(size) else null).joinToString(" · ")
        val art = c.mediaMetadata.artworkData
        if (art !== shownArt) {
            shownArt = art
            val picture = art?.let(::decodeCover)
            showCover(picture)
        }
        val playing = !Util.shouldShowPlayButton(c)
        playButton.setImageResource(if (playing) androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play)
        playButton.contentDescription = getString(if (playing) R.string.audio_pause else R.string.audio_play)
        fun ImageButton.on(enabled: Boolean) { isEnabled = enabled; alpha = if (enabled) 1f else 0.35f }
        prevButton.on(c.hasPreviousMediaItem())
        nextButton.on(c.hasNextMediaItem())
        playButton.on(!AudioService.isUnplayable(c.currentTracks))
        showTime()
        val error = c.playerError
        when {
            error == null -> showError(if (AudioService.isUnplayable(c.currentTracks)) getString(R.string.audio_unsupported) else null, retry = false)
            AudioService.isUnplayable(error) -> showError(getString(R.string.audio_unsupported), retry = false)
            AudioService.isMissing(error) -> showError(getString(R.string.audio_missing), external = false)
            else -> showError(getString(R.string.audio_failed, error.errorCodeName), external = false)
        }
    }

    private fun showTime() {
        val c = controller ?: return
        val duration = c.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        seek.isEnabled = duration != null && c.isCurrentMediaItemSeekable && !AudioService.isUnplayable(c.currentTracks)
        totalView.text = duration?.let(::time) ?: "--:--"
        if (dragging) return
        seek.max = (duration ?: 1L).toInt()
        seek.keyProgressIncrement = KEY_STEP_MS
        seek.progress = if (duration != null) c.currentPosition.toInt() else 0
        elapsedView.text = time(c.currentPosition)
    }

    private fun time(ms: Long): String = android.text.format.DateUtils.formatElapsedTime(ms / 1000)

    private var shownArt: ByteArray? = null

    /** The file's own picture, or a small note. */
    private fun showCover(picture: android.graphics.Bitmap?) {
        if (picture != null) cover.setImageBitmap(picture) else cover.setImageResource(R.drawable.ic_music)
        cover.imageTintList = if (picture != null) null else ContextCompat.getColorStateList(this, R.color.text_muted)
        val pad = if (picture != null) 0 else (resources.displayMetrics.density * 64).toInt()
        cover.setPadding(pad, 0, pad, 0)
    }

    /** Cover pictures can be thousands of pixels wide: decoded at about the size they are shown. */
    private fun decodeCover(bytes: ByteArray): android.graphics.Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        var sample = 1
        while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= COVER_PX) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    private fun showError(text: String?, retry: Boolean = true, external: Boolean = true) {
        errorView.text = text
        errorView.visibility = if (text != null) View.VISIBLE else View.GONE
        retryButton.visibility = if (text != null && retry) View.VISIBLE else View.GONE
        externalButton.visibility = if (text != null && external) View.VISIBLE else View.GONE
        // A phone on its side has no room for the message as well as these.
        val tight = text != null && resources.configuration.screenHeightDp < 480
        for (v in listOf(cover, seek, times)) v.visibility = if (tight) View.GONE else View.VISIBLE
    }

    private fun openExternal() {
        controller?.pause()
        ExternalOpen.open(this, api ?: return, path, name, size, modified)
    }

    private fun buildViews() {
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (d * v).toInt()
        toolbar = MaterialToolbar(this).apply {
            setNavigationIcon(R.drawable.ic_arrow_back)
            setNavigationOnClickListener { finish() }
            menu.add(Menu.NONE, 1, 0, R.string.files_download).setIcon(R.drawable.ic_download).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(Menu.NONE, 2, 1, R.string.files_open_external).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
            setOnMenuItemClickListener {
                if (it.itemId == 2) openExternal() else {
                    TailscaleControl.holdForPicker()
                    savePath = path
                    save.launch(name)
                }
                true
            }
        }
        cover = ImageView(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun text(sp: Float, color: Int) = TextView(this).apply {
            textSize = sp
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(context, color))
            setPadding(dp(24), dp(4), dp(24), dp(4))
        }
        nameView = text(18f, R.color.text_primary).apply { maxLines = 3; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
        infoView = text(13f, R.color.text_secondary)
        errorView = text(14f, R.color.attention).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        fun button(label: Int, run: () -> Unit) = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            setText(label)
            setOnClickListener { run() }
        }
        retryButton = button(R.string.audio_retry, ::retry)
        externalButton = button(R.string.files_open_external, ::openExternal)
        seek = SeekBar(this).apply {
            contentDescription = getString(R.string.audio_position)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) { dragging = true }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    dragging = false
                    controller?.seekTo(bar.progress.toLong())
                }
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    elapsedView.text = time(progress.toLong())
                    if (!dragging) controller?.seekTo(progress.toLong()) // keyboard, TalkBack
                }
            })
        }
        elapsedView = text(13f, R.color.text_secondary)
        totalView = text(13f, R.color.text_secondary)
        times = LinearLayout(this).apply {
            addView(elapsedView)
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(totalView)
        }
        val touch = android.util.TypedValue().also { theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true) }.resourceId
        fun control(icon: Int, label: Int, run: (MediaController) -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = getString(label)
            imageTintList = ContextCompat.getColorStateList(context, R.color.text_primary)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundResource(touch)
            setOnClickListener { controller?.let(run) }
        }
        prevButton = control(androidx.media3.ui.R.drawable.exo_icon_previous, R.string.audio_prev) { it.seekToPreviousMediaItem(); resume(it) }
        playButton = control(androidx.media3.ui.R.drawable.exo_icon_play, R.string.audio_play) { Util.handlePlayPauseButtonAction(it) }
        nextButton = control(androidx.media3.ui.R.drawable.exo_icon_next, R.string.audio_next) { it.seekToNextMediaItem(); resume(it) }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            for (v in listOf(prevButton, playButton, nextButton)) {
                val side = dp(if (v === playButton) 72 else 56)
                addView(v, LinearLayout.LayoutParams(side, side).apply { marginStart = dp(12); marginEnd = dp(12) })
            }
        }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(toolbar, LinearLayout.LayoutParams(match, wrap))
            addView(cover, LinearLayout.LayoutParams(match, 0, 1f).apply { setMargins(dp(48), dp(16), dp(48), dp(16)) })
            for (v in listOf(nameView, infoView, errorView)) addView(v, LinearLayout.LayoutParams(match, wrap))
            for (v in listOf(retryButton, externalButton)) addView(v, LinearLayout.LayoutParams(wrap, wrap))
            addView(seek, LinearLayout.LayoutParams(match, dp(48)).apply { setMargins(dp(8), dp(8), dp(8), 0) })
            addView(times, LinearLayout.LayoutParams(match, wrap))
            addView(buttons, LinearLayout.LayoutParams(match, wrap).apply { bottomMargin = dp(16) })
        }
        showCover(null)
        showError(null)
        setContentView(root)
        root.applySystemInsets(includeIme = false)
    }

    companion object {
        private const val EXTRA_PC = "pc"
        private const val EXTRA_PATH = "path"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_SIZE = "size"
        private const val EXTRA_MODIFIED = "modified"
        private const val STATE_POSITION = "position"
        private const val STATE_SAVE = "save"
        private const val COVER_PX = 1024
        private const val TICK_MS = 500L
        private const val KEY_STEP_MS = 10_000

        private fun extras(pc: String, path: String, name: String, size: Long, modified: String) = Bundle().apply {
            putString(EXTRA_PC, pc)
            putString(EXTRA_PATH, path)
            putString(EXTRA_NAME, name)
            putLong(EXTRA_SIZE, size)
            putString(EXTRA_MODIFIED, modified)
        }

        /** Plays a file of the open PC; a player screen that is already there takes it over. */
        fun intent(context: Context, path: String, name: String, size: Long, modified: String): Intent =
            Intent(context, AudioPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .putExtras(extras((context.applicationContext as PkshellApp).pairing()?.id.orEmpty(), path, name, size, modified))

        /** The player screen as it is (from the notification). */
        fun showIntent(context: Context): Intent =
            Intent(context, AudioPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
    }
}
