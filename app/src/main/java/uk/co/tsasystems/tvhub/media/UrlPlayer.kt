package uk.co.tsasystems.tvhub.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import uk.co.tsasystems.tvhub.esphome.EspHomeServer

/**
 * Plays media that Home Assistant sends to the TV's media player (radio, TTS, files from media
 * sources). Announcements duck whatever else is playing and then let it carry on.
 */
object UrlPlayer {
    private const val TAG = "UrlPlayer"
    enum class State { IDLE, PLAYING, PAUSED, ANNOUNCING }

    private val _state = MutableStateFlow(State.IDLE)
    val state: StateFlow<State> = _state
    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var focus: AudioFocusRequest? = null
    private lateinit var app: Context

    fun init(context: Context) { app = context.applicationContext }

    fun play(url: String, announcement: Boolean) = main.post {
        if (!::app.isInitialized) return@post
        stopNow()
        val am = app.getSystemService(AudioManager::class.java)
        val req = AudioFocusRequest.Builder(
            if (announcement) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK else AudioManager.AUDIOFOCUS_GAIN,
        ).setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(if (announcement) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_MEDIA)
                .setContentType(if (announcement) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        ).build()
        am?.requestAudioFocus(req)
        focus = req
        val exo = ExoPlayer.Builder(app).build()
        exo.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(if (announcement) C.USAGE_ASSISTANT else C.USAGE_MEDIA)
                .setContentType(if (announcement) C.AUDIO_CONTENT_TYPE_SPEECH else C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            false,
        )
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(s: Int) {
                if (s == Player.STATE_ENDED) stopNow()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (player === exo && exo.playbackState != Player.STATE_ENDED) {
                    set(if (isPlaying) (if (announcement) State.ANNOUNCING else State.PLAYING) else State.PAUSED)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Can't play $url: ${error.message}")
                stopNow()
            }
        })
        exo.setMediaItem(MediaItem.fromUri(url))
        exo.prepare()
        exo.play()
        player = exo
        set(if (announcement) State.ANNOUNCING else State.PLAYING)
    }

    val active: Boolean get() = player != null

    fun pause() = main.post { player?.pause() }
    fun resume() = main.post { player?.play() }
    fun stop() = main.post { stopNow() }

    private fun stopNow() {
        player?.release()
        player = null
        focus?.let { app.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(it) }
        focus = null
        set(State.IDLE)
    }

    private fun set(s: State) {
        if (_state.value != s) {
            _state.value = s
            EspHomeServer.current?.pushStates()
        }
    }
}
