package com.neststudio.pocketshell.ui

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
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.neststudio.pocketshell.DiagLog
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.AudioFiles
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.FilePreview
import com.neststudio.pocketshell.core.FileSort
import com.neststudio.pocketshell.core.PcPath
import com.neststudio.pocketshell.data.UiPrefs
import com.neststudio.pocketshell.net.ApiClient
import com.neststudio.pocketshell.net.TailscaleControl
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import java.io.IOException

/**
 * A PC music file: name, seek bar, previous / next in the same folder (the browser's order), playing on to the next. Streamed
 * like the video player: `GET /api/files/content` with Range requests over the PC's pinned client.
 *
 * It plays only while this screen is on show, by the user's choice: the player lives from onStart to onStop, so the power
 * button, Home, another app or closing ends the sound and the connection. Coming back it waits at the same place for ▶.
 * While it plays the screen stays on, so the screen timeout does not cut a song.
 */
@OptIn(UnstableApi::class)
class AudioPlayerActivity : AppCompatActivity() {
    private var pc = ""
    private var path = ""
    private var name = ""
    private var size = -1L
    private var modified = ""

    /** Only the first time on show: after that ▶ is pressed by hand. */
    private var autoplay = true
    private var position = 0L

    private var player: ExoPlayer? = null

    /** The folder's playable files, with this one in it; empty until listed (or when listing failed). */
    private var songs: List<FileEntry> = emptyList()
    private var listing: Job? = null

    /** The current file came up by itself (the one before ended): one that can not be played is skipped then. */
    private var auto = false
    private var skippedTo = C.INDEX_UNSET

    private lateinit var root: View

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
        read(savedInstanceState ?: intent.extras ?: Bundle.EMPTY)
        if (path.isEmpty()) return finish()
        savedInstanceState?.let {
            // Back after the system ended the app: the same file, waiting for ▶.
            position = it.getLong(STATE_POSITION)
            savePath = it.getString(STATE_SAVE).orEmpty()
            autoplay = false
        }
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
        outState.putLong(STATE_POSITION, player?.currentPosition ?: position)
        outState.putString(STATE_SAVE, savePath)
    }

    override fun onStart() {
        super.onStart()
        if (path.isEmpty()) return
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true) // .aac / .amr have no index
        val sources = ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(Call.Factory(::pcCall)), extractors)
        val p = ExoPlayer.Builder(this, sources)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.addListener(listener)
        p.setMediaItem(item(path, name, size, modified), position)
        p.playWhenReady = autoplay
        autoplay = false
        player = p
        p.prepare()
        if (songs.isEmpty()) loadFolder() else fill()
        update()
        tick.run()
    }

    override fun onStop() {
        super.onStop()
        listing?.cancel()
        seek.removeCallbacks(tick)
        root.keepScreenOn = false
        val p = player ?: return
        position = p.currentPosition
        player = null
        p.release()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        update()
    }

    private fun item(path: String, name: String, size: Long, modified: String): MediaItem = MediaItem.Builder()
        .setMediaId(path)
        // Never requested as it is: pcCall turns it into the PC's current address.
        .setUri("https://pc.invalid/".toHttpUrl().newBuilder().addQueryParameter("path", path).build().toString())
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(name)
                .setExtras(Bundle().apply { putLong(EXTRA_SIZE, size); putString(EXTRA_MODIFIED, modified) }).build(),
        )
        .build()

    /** The PC address is looked up for every request, so playback goes on after the phone's network changed. */
    private fun pcCall(request: okhttp3.Request): Call {
        val a = api
        val url = a?.contentUrl(request.url.queryParameter("path").orEmpty()) ?: throw IOException("no PC")
        val real = request.newBuilder().url(url)
        a.authHeaders().forEach { (k, v) -> real.header(k, v) }
        return a.http.newCall(real.build())
    }

    /** The other music files of the folder, for previous / next and playing on. Without them the file itself still plays. */
    private fun loadFolder() {
        val folder = PcPath.parentOrTop(path).ifEmpty { return }
        val a = api ?: return
        listing?.cancel()
        listing = lifecycleScope.launch {
            val entries = try {
                a.listFiles(folder).entries
            } catch (e: IOException) {
                return@launch
            } catch (e: JSONException) {
                return@launch
            }
            val prefs = UiPrefs(this@AudioPlayerActivity)
            songs = AudioFiles.inFolder(entries, FileSort.of(prefs.fileSort), prefs.fileSortReverse)
            fill()
        }
    }

    /** Puts the folder's other files around the current one, which goes on undisturbed. */
    private fun fill() {
        val p = player ?: return
        val at = songs.indexOfFirst { it.name.equals(PcPath.name(path), ignoreCase = true) }
        if (at < 0 || p.mediaItemCount != 1) return
        val folder = PcPath.parentOrTop(path)
        val items = songs.map { item(PcPath.child(folder, it.name), it.name, it.size, it.modified) }
        p.addMediaItems(items.drop(at + 1))
        p.addMediaItems(0, items.take(at))
    }

    /** Asks the PC first: that finds the address that works now (another Wi-Fi, Tailscale). */
    private fun retry() {
        val c = player ?: return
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
            if (player !== c) return@launch // left meanwhile: back it waits for ▶
            c.prepare()
            c.play()
            if (c.mediaItemCount == 1) loadFolder()
        }
    }

    /** After a file that failed the player is stopped: the one stepped to has to be loaded. */
    private fun step(move: (Player) -> Unit) {
        val p = player ?: return
        val unplayable = isUnplayable(p.currentTracks) // it was paused for that file only
        move(p)
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        if (unplayable) p.play()
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || player?.currentMediaItemIndex == skippedTo
            skippedTo = C.INDEX_UNSET
        }

        override fun onPlayerError(error: PlaybackException) {
            DiagLog.add("audio: ${error.errorCodeName}: ${error.cause?.message ?: error.message}")
            if (isUnplayable(error) || isMissing(error)) skipBad()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (isUnplayable(tracks) && !skipBad()) player?.pause()
        }

        override fun onEvents(player: Player, events: Player.Events) = update()
    }

    private fun skipBad(): Boolean {
        val p = player ?: return false
        if (!auto || !p.hasNextMediaItem()) return false
        skippedTo = p.nextMediaItemIndex
        p.seekToNextMediaItem()
        p.prepare()
        return true
    }

    private fun update() {
        val c = player ?: return
        c.currentMediaItem?.let {
            val more = it.mediaMetadata.extras
            path = it.mediaId
            name = it.mediaMetadata.title?.toString() ?: PcPath.name(path)
            size = more?.getLong(EXTRA_SIZE, -1) ?: -1
            modified = more?.getString(EXTRA_MODIFIED).orEmpty()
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
        root.keepScreenOn = playing
        playButton.setImageResource(if (playing) androidx.media3.ui.R.drawable.exo_icon_pause else androidx.media3.ui.R.drawable.exo_icon_play)
        playButton.contentDescription = getString(if (playing) R.string.audio_pause else R.string.audio_play)
        fun ImageButton.on(enabled: Boolean) { isEnabled = enabled; alpha = if (enabled) 1f else 0.35f }
        prevButton.on(c.hasPreviousMediaItem())
        nextButton.on(c.hasNextMediaItem())
        playButton.on(!isUnplayable(c.currentTracks))
        showTime()
        val error = c.playerError
        when {
            error == null -> showError(if (isUnplayable(c.currentTracks)) getString(R.string.audio_unsupported) else null, retry = false)
            isUnplayable(error) -> showError(getString(R.string.audio_unsupported), retry = false)
            isMissing(error) -> showError(getString(R.string.audio_missing), external = false)
            else -> showError(getString(R.string.audio_failed, error.errorCodeName), external = false)
        }
    }

    private fun showTime() {
        val c = player ?: return
        val duration = c.duration.takeIf { it != C.TIME_UNSET && it > 0 }
        seek.isEnabled = duration != null && c.isCurrentMediaItemSeekable && !isUnplayable(c.currentTracks)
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
        player?.pause()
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
                    player?.seekTo(bar.progress.toLong())
                }
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    elapsedView.text = time(progress.toLong())
                    if (!dragging) player?.seekTo(progress.toLong()) // keyboard, TalkBack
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
        fun control(icon: Int, label: Int, run: () -> Unit) = ImageButton(this).apply {
            setImageResource(icon)
            contentDescription = getString(label)
            imageTintList = ContextCompat.getColorStateList(context, R.color.text_primary)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setBackgroundResource(touch)
            setOnClickListener { run() }
        }
        prevButton = control(androidx.media3.ui.R.drawable.exo_icon_previous, R.string.audio_prev) { step(Player::seekToPreviousMediaItem) }
        playButton = control(androidx.media3.ui.R.drawable.exo_icon_play, R.string.audio_play) { player?.let(Util::handlePlayPauseButtonAction) }
        nextButton = control(androidx.media3.ui.R.drawable.exo_icon_next, R.string.audio_next) { step(Player::seekToNextMediaItem) }
        val buttons = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            for (v in listOf(prevButton, playButton, nextButton)) {
                val side = dp(if (v === playButton) 72 else 56)
                addView(v, LinearLayout.LayoutParams(side, side).apply { marginStart = dp(12); marginEnd = dp(12) })
            }
        }
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val column = LinearLayout(this).apply {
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
        root = column
        setContentView(column)
        column.applySystemInsets(includeIme = false)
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

        private fun isUnplayable(e: PlaybackException): Boolean =
            e.errorCode in VideoPlayerActivity.UNSUPPORTED_CODES || e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED

        /** The file opened, but the phone has no decoder for its sound (the player would run on in silence). */
        private fun isUnplayable(tracks: Tracks): Boolean = !tracks.isEmpty && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)

        private fun isMissing(e: PlaybackException): Boolean =
            e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && e.cause?.message.orEmpty().contains("404")

        /** Plays a file of the open PC. */
        fun intent(context: Context, path: String, name: String, size: Long, modified: String): Intent =
            Intent(context, AudioPlayerActivity::class.java)
                .putExtras(extras((context.applicationContext as PkshellApp).pairing()?.id.orEmpty(), path, name, size, modified))
    }
}
