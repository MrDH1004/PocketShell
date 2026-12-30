package com.neststudio.pocketshell.ui

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.neststudio.pocketshell.DiagLog
import com.neststudio.pocketshell.PkshellApp
import com.neststudio.pocketshell.R
import com.neststudio.pocketshell.core.FileEntry
import com.neststudio.pocketshell.core.PcPath
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

/**
 * Plays PC music files for [AudioPlayerActivity], also with the screen off or another app in front (media notification with
 * a stop button). Streamed like the video player: `GET /api/files/content` with Range requests over the PC's pinned
 * client. It ends when the player screen is closed, 종료 is pressed, the app is swiped away, or after [IDLE_MS] without playing.
 */
@OptIn(UnstableApi::class)
class AudioService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private val main = Handler(Looper.getMainLooper())
    private val idle = Runnable { if (screenShown) watchIdle() else stopAll() }

    /** The current file came up by itself (the one before ended): a file that can not be played is skipped then. */
    private var auto = false
    private var skippedTo = C.INDEX_UNSET

    override fun onCreate() {
        super.onCreate()
        val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true) // .aac / .amr have no index
        val sources = ProgressiveMediaSource.Factory(OkHttpDataSource.Factory(Call.Factory(::pcCall)), extractors)
        player = ExoPlayer.Builder(this, sources)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setMaxSeekToPreviousPositionMs(Long.MAX_VALUE) // ⏮ is always the previous file, as in the image viewer
            .build()
        player.addListener(listener)
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).setChannelId("audio").setChannelName(R.string.audio_channel).build()
                .apply { setSmallIcon(R.drawable.ic_music) },
        )
        val stop = CommandButton.Builder(CommandButton.ICON_STOP)
            .setCustomIconResId(R.drawable.ic_close).setDisplayName(getString(R.string.audio_stop)).setSessionCommand(STOP).build()
        session = MediaSession.Builder(this, player)
            .setSessionActivity(PendingIntent.getActivity(this, 0, AudioPlayerActivity.showIntent(this), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setCustomLayout(listOf(stop))
            .setCallback(callback)
            .build()
        running = this
        watchIdle()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        return START_NOT_STICKY // killed by the system: not brought back with nothing to play
    }

    override fun onTaskRemoved(rootIntent: Intent?) = stopAll()

    override fun onDestroy() {
        running = null
        main.removeCallbacks(idle)
        player.release()
        session.release()
        super.onDestroy()
    }

    /** Playback, notification, connection and the service all end (the service once the player screen let go of it). */
    fun stopAll() {
        player.stop()
        player.clearMediaItems()
        stopSelf()
    }

    /** Puts the folder's other files around the one playing, which goes on undisturbed. */
    fun fill(path: String, pc: String, folder: String, songs: List<FileEntry>) {
        if (player.mediaItemCount != 1 || player.currentMediaItem?.mediaId != path) return
        val at = songs.indexOfFirst { it.name.equals(PcPath.name(path), ignoreCase = true) }
        if (at < 0) return
        val items = songs.map { item(pc, PcPath.child(folder, it.name), it.name, it.size, it.modified) }
        player.addMediaItems(items.drop(at + 1))
        player.addMediaItems(0, items.take(at))
    }

    private fun watchIdle() {
        main.removeCallbacks(idle)
        main.postDelayed(idle, IDLE_MS)
    }

    /** The PC address is looked up for every request, so playback goes on after the phone's network changed. */
    private fun pcCall(request: okhttp3.Request): Call {
        val app = application as PkshellApp
        val api = request.url.queryParameter("pc")?.let(app.store::get)?.let(app::apiFor)
        val url = api?.contentUrl(request.url.queryParameter("path").orEmpty()) ?: throw IOException("no PC")
        val real = request.newBuilder().url(url)
        api.authHeaders().forEach { (k, v) -> real.header(k, v) }
        return api.http.newCall(real.build())
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            auto = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || player.currentMediaItemIndex == skippedTo
            skippedTo = C.INDEX_UNSET
        }

        override fun onPlayerError(error: PlaybackException) {
            DiagLog.add("audio: ${error.errorCodeName}: ${error.cause?.message ?: error.message}")
            if (isUnplayable(error) || isMissing(error)) skipBad()
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (isUnplayable(tracks) && !skipBad()) player.pause()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) main.removeCallbacks(idle) else watchIdle()
            if (isPlaying && isUnplayable(player.currentTracks)) player.pause() // ▶ on such a file: no silent run
        }
    }

    private fun skipBad(): Boolean {
        if (!auto || !player.hasNextMediaItem()) return false
        skippedTo = player.nextMediaItemIndex
        player.seekToNextMediaItem()
        player.prepare()
        return true
    }

    private val callback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(STOP).build())
                .build()

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (customCommand == STOP) stopAll()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** The address does not travel with an item from the player screen: put back here. */
        override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { it.buildUpon().setUri(uri(it.mediaMetadata.extras?.getString(PC).orEmpty(), it.mediaId)).build() })
    }

    companion object {
        /** Not playing (paused, ended, failed) this long with the player screen away: the service ends. */
        private const val IDLE_MS = 10 * 60_000L
        private val STOP = SessionCommand("com.neststudio.pocketshell.AUDIO_STOP", Bundle.EMPTY)
        const val PC = "pc"
        const val SIZE = "size"
        const val MODIFIED = "modified"

        /** The service while it exists (main thread). */
        var running: AudioService? = null
            private set

        /** The player screen is on show. */
        var screenShown = false

        /** A file of PC [pc]: the path is the media id, the rest rides along for the player screen. */
        fun item(pc: String, path: String, name: String, size: Long, modified: String): MediaItem = MediaItem.Builder()
            .setMediaId(path)
            .setUri(uri(pc, path))
            .setMediaMetadata(
                MediaMetadata.Builder().setTitle(name)
                    .setExtras(Bundle().apply { putString(PC, pc); putLong(SIZE, size); putString(MODIFIED, modified) }).build(),
            )
            .build()

        /** Never requested as it is: [pcCall] turns it into the PC's current address. */
        private fun uri(pc: String, path: String): String =
            "https://pc.invalid/".toHttpUrl().newBuilder().addQueryParameter("pc", pc).addQueryParameter("path", path).build().toString()

        fun isUnplayable(e: PlaybackException): Boolean =
            e.errorCode in VideoPlayerActivity.UNSUPPORTED_CODES || e.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED

        /** The file opened, but the phone has no decoder for its sound (the player would run on in silence). */
        fun isUnplayable(tracks: Tracks): Boolean = !tracks.isEmpty && !tracks.isTypeSupported(C.TRACK_TYPE_AUDIO)

        fun isMissing(e: PlaybackException): Boolean =
            e.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS && e.cause?.message.orEmpty().contains("404")
    }
}
