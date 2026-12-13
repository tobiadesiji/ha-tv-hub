package uk.co.tsasystems.tvhub.media

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.esphome.EspHomeServer

/** What's playing on the TV, from Android's media sessions. */
data class NowPlaying(
    val state: State = State.IDLE,
    val app: String = "",
    val appLabel: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0,
    val positionMs: Long = 0,
    val canSkip: Boolean = false,
    /** Album art as a web address, when the app gives one (the bitmap is in [MediaWatcher.art]). */
    val artUri: String = "",
    /**
     * False when the app only mirrors playback happening somewhere else, such as Spotify showing a
     * Spotify Connect speaker in another room. Those sessions say they play remotely.
     */
    val local: Boolean = true,
) {
    enum class State { IDLE, PLAYING, PAUSED }
}

/**
 * Follows the TV's active media session. Needs notification access (the listener below), which is
 * also what lets play/pause/next/previous go straight to the app that's playing.
 */
object MediaWatcher {
    private const val TAG = "MediaWatcher"
    private val _now = MutableStateFlow(NowPlaying())
    val now: StateFlow<NowPlaying> = _now
    private val _art = MutableStateFlow<android.graphics.Bitmap?>(null)
    /** Album art the playing app put in its session, if any. */
    val art: StateFlow<android.graphics.Bitmap?> = _art

    private val main = Handler(Looper.getMainLooper())
    private var manager: MediaSessionManager? = null
    private var controller: MediaController? = null
    private lateinit var app: Context

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onSessionDestroyed() {
            main.post { pick() }
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { main.post { pick() } }

    val available: Boolean get() = manager != null

    /** Called when the notification listener connects. */
    fun start(context: Context) {
        app = context.applicationContext
        val msm = app.getSystemService(MediaSessionManager::class.java) ?: return
        val component = ComponentName(app, MediaListener::class.java)
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, component, main)
            manager = msm
            pick()
        } catch (e: SecurityException) {
            Log.w(TAG, "No notification access: ${e.message}")
        }
    }

    fun stop() {
        runCatching { manager?.removeOnActiveSessionsChangedListener(sessionsListener) }
        controller?.unregisterCallback(callback)
        controller = null
        manager = null
        _now.value = NowPlaying()
        EspHomeServer.current?.pushStates()
    }

    /** Follows the playing session, else the most recent one. */
    private fun pick() {
        val msm = manager ?: return
        val sessions = try {
            msm.getActiveSessions(ComponentName(app, MediaListener::class.java))
        } catch (e: SecurityException) {
            emptyList()
        }
        val best = sessions.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: sessions.firstOrNull()
        if (best?.sessionToken != controller?.sessionToken) {
            controller?.unregisterCallback(callback)
            controller = best
            best?.registerCallback(callback, main)
        }
        publish()
    }

    private fun publish() {
        val c = controller
        val ps = c?.playbackState
        val md = c?.metadata
        val state = when (ps?.state) {
            PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING, PlaybackState.STATE_FAST_FORWARDING,
            PlaybackState.STATE_REWINDING -> NowPlaying.State.PLAYING
            PlaybackState.STATE_PAUSED -> NowPlaying.State.PAUSED
            else -> NowPlaying.State.IDLE
        }
        val pkg = c?.packageName.orEmpty()
        val next = NowPlaying(
            state = state,
            app = pkg,
            appLabel = when {
                pkg.isBlank() -> ""
                pkg == app.packageName -> "Music Assistant" // our own Sendspin player
                else -> AppCatalog.labelFor(app, pkg) ?: pkg
            },
            title = md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: "",
            artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: "",
            album = md?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: "",
            durationMs = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0,
            positionMs = ps?.position ?: 0,
            canSkip = ((ps?.actions ?: 0) and (PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)) != 0L,
            artUri = md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI) ?: md?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI) ?: "",
            local = c?.playbackInfo?.playbackType != MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE,
        )
        _art.value = md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
        if (next != _now.value) {
            _now.value = next
            EspHomeServer.current?.pushStates()
        }
    }

    /** Sends a transport command to the playing app; false if there's no session to send it to. */
    fun command(action: String, seekMs: Long = 0): Boolean {
        val t = controller?.transportControls ?: return false
        when (action) {
            "play" -> t.play()
            "pause" -> t.pause()
            "play_pause" -> if (controller?.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            "stop" -> t.stop()
            "next" -> t.skipToNext()
            "previous" -> t.skipToPrevious()
            "seek" -> t.seekTo(seekMs)
            "fast_forward" -> t.fastForward()
            "rewind" -> t.rewind()
            else -> return false
        }
        return true
    }
}

/** Notification access: grants media session access. Notifications themselves aren't read or stored. */
class MediaListener : NotificationListenerService() {
    companion object {
        @Volatile var instance: MediaListener? = null
            private set
    }

    override fun onListenerConnected() {
        instance = this
        MediaWatcher.start(this)
    }

    override fun onListenerDisconnected() {
        instance = null
        MediaWatcher.stop()
    }
}
