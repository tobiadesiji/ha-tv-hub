package uk.co.tsasystems.tvhub.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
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
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The TV as a Home Assistant Assist satellite, over the ESPHome API:
 * wake word (on the TV) or push-to-talk → stream the mic to HA → show what was heard and the answer →
 * play HA's spoken reply (ducking whatever is playing) → listen again if HA asks a follow-up.
 * Also plays announcements sent with assist_satellite.announce / start_conversation.
 */
object VoiceAssistant {
    private const val TAG = "VoiceAssistant"

    enum class Phase { IDLE, WAITING, LISTENING, THINKING, SPEAKING, ERROR }

    // ESPHome VoiceAssistantEvent values
    private const val EV_ERROR = 0
    private const val EV_RUN_START = 1
    private const val EV_RUN_END = 2
    private const val EV_STT_END = 4
    private const val EV_INTENT_END = 6
    private const val EV_TTS_START = 7
    private const val EV_TTS_END = 8
    private const val EV_VAD_START = 11
    private const val EV_VAD_END = 12

    private val _phase = MutableStateFlow(Phase.IDLE)
    val phase: StateFlow<Phase> = _phase

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    private var capture: AudioCapture? = null
    private var frontend: MicroFrontend? = null
    private var detectors: List<WakeWordDetector> = emptyList()
    private val detectorLock = Any()
    @Volatile private var streaming = false
    private var captureForSessionOnly = false

    private var conversationId = ""
    private var continueConversation = false
    private var lastSpeech = ""
    private var ttsUrl: String? = null
    private var runEnded = false
    private var runFinished = false
    private var player: ExoPlayer? = null
    private var focus: AudioFocusRequest? = null
    private var announcing = false
    private var announceThenListen = false

    private val sendBuffer = ShortArray(512)
    private var sendFill = 0

    private val timeout = Runnable {
        Log.w(TAG, "Voice run timed out in ${_phase.value}")
        fail("Home Assistant didn't answer")
    }

    fun level(): Float = capture?.level ?: 0f

    /** Last wake word probability (0..1), for the admin page. */
    fun wakeProbability(): Float = detectors.maxOfOrNull { it.lastProbability } ?: 0f

    /** Per wake word: id to its last probability, for the admin meters. */
    fun wakeProbabilities(): Map<String, Float> = detectors.associate { it.model.id to it.lastProbability }

    /** Phrases the TV is listening for right now. */
    fun activePhrases(): List<String> = detectors.map { it.model.phrase }

    val listeningForWakeWord: Boolean get() = detectors.isNotEmpty() && capture?.isRunning == true && !captureForSessionOnly

    private fun setDetectors(next: List<WakeWordDetector>) {
        synchronized(detectorLock) {
            detectors.forEach { if (it !in next) it.close() }
            detectors = next
        }
    }

    @Volatile private var active = false
    private val checkCapture = Runnable {
        if (active && _phase.value == Phase.IDLE && capture?.isRunning != true) refresh()
        else if (active) scheduleCheck()
    }

    private fun scheduleCheck() {
        main.removeCallbacks(checkCapture)
        if (active && detectors.isNotEmpty()) main.postDelayed(checkCapture, 15_000)
    }

    fun shutdown() {
        active = false
        main.removeCallbacksAndMessages(null)
        finish(0)
        stopCapture()
        setDetectors(emptyList())
        synchronized(detectorLock) {
            frontend?.close()
            frontend = null
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        active = true
        main.post { refresh() }
    }

    /** Re-reads the voice settings: starts or stops the always-on wake word listener. */
    fun refresh() {
        if (!active) return
        val want = Prefs.voiceEnabled && Prefs.wakeWordEnabled && Prefs.esphomeEnabled && AudioCapture.hasPermission(app)
        val ids = if (want) Prefs.wakeWords else emptyList()
        // Custom models HA offered are fetched first; refresh runs again once they're here.
        CustomWakeWords.ensure(app, ids) { main.post { forceReload() } }
        if (ids.isNotEmpty()) {
            if (detectors.map { it.model.id } != ids) {
                val next = ids.mapNotNull { id ->
                    detectors.firstOrNull { it.model.id == id }
                        ?: WakeWordModel.load(app, id)?.let { runCatching { WakeWordDetector(app, it, Prefs.wakeSensitivity) }.getOrNull() }
                }
                setDetectors(next)
                Log.i(TAG, "Wake words: ${next.joinToString { it.model.phrase }} (wanted ${ids.joinToString()})")
            }
            if (detectors.isNotEmpty()) ensureCapture(sessionOnly = false)
            else if (_phase.value == Phase.IDLE) stopCapture()
        } else {
            setDetectors(emptyList())
            if (_phase.value == Phase.IDLE) stopCapture()
        }
        scheduleCheck()
    }

    /** Reloads the wake word model (after a change of word or sensitivity). */
    fun forceReload() {
        setDetectors(emptyList())
        refresh()
    }

    /** Restarts the microphone, e.g. once the service may use it in the background. */
    fun restartCapture() {
        if (!active || _phase.value != Phase.IDLE) return
        stopCapture()
        refresh()
    }

    private fun ensureCapture(sessionOnly: Boolean): Boolean {
        if (capture?.isRunning == true) {
            if (!sessionOnly) captureForSessionOnly = false
            return true
        }
        if (frontend == null) frontend = runCatching { MicroFrontend() }.getOrNull()
        val c = AudioCapture(::onFrame)
        if (!c.start(app)) return false
        capture = c
        captureForSessionOnly = sessionOnly
        return true
    }

    private fun stopCapture() {
        capture?.stop()
        capture = null
    }

    /** Runs on the capture thread for every 10 ms of audio. */
    private fun onFrame(samples: ShortArray, offset: Int) {
        if (streaming) {
            System.arraycopy(samples, offset, sendBuffer, sendFill, AudioCapture.FRAME)
            sendFill += AudioCapture.FRAME
            if (sendFill + AudioCapture.FRAME > sendBuffer.size) {
                val bytes = ByteBuffer.allocate(sendFill * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until sendFill) bytes.putShort(sendBuffer[i])
                EspHomeServer.current?.sendVoiceAudio(bytes.array())
                sendFill = 0
            }
            return
        }
        if (_phase.value != Phase.IDLE) return
        synchronized(detectorLock) {
            val features = frontend?.process(samples, offset) ?: return
            // Every model sees every frame; the first to fire wins. The phrase tells HA which
            // pipeline to run (Wake word 2 runs Assistant 2).
            var fired: WakeWordDetector? = null
            for (det in detectors) if (det.process(features) && fired == null) fired = det
            if (fired != null) {
                val phrase = fired.model.phrase
                detectors.forEach { it.reset() }
                frontend?.reset()
                main.post { if (_phase.value == Phase.IDLE) startListening(phrase) }
            }
        }
    }

    // ------------------------------------------------------------------ session

    /** Push-to-talk, the wake word, or HA's start_conversation all start here. */
    fun startListening(wakePhrase: String? = null) {
        if (!active) return
        if (_phase.value == Phase.WAITING || _phase.value == Phase.LISTENING) return
        stopPlayback()
        val server = EspHomeServer.current
        if (server == null || !server.voiceReady) {
            showError("Home Assistant isn't connected for voice yet")
            return
        }
        if (!AudioCapture.hasPermission(app)) {
            showError("Allow Microphone in Setup → Optional features")
            return
        }
        if (!ensureCapture(sessionOnly = detectors.isEmpty())) {
            showError("This TV's microphone couldn't be opened")
            return
        }
        if (Prefs.voiceChime) chime()
        duck()
        runEnded = false
        runFinished = false
        ttsUrl = null
        lastSpeech = ""
        sendFill = 0
        set(Phase.WAITING, if (wakePhrase != null) "Listening…" else "Listening…")
        server.sendVoiceRequest(start = true, conversationId = conversationId, wakeWordPhrase = wakePhrase ?: "")
        armTimeout(8_000)
    }

    /** Toggle for a remote button: start, or stop an active session. */
    fun toggle() {
        if (_phase.value == Phase.IDLE || _phase.value == Phase.ERROR) startListening(null) else stop()
    }

    fun stop() {
        EspHomeServer.current?.sendVoiceRequest(start = false)
        finish(0)
    }

    /** HA's answer to our start request. */
    fun onResponse(port: Int, error: Boolean) = main.post {
        if (_phase.value != Phase.WAITING) return@post
        if (error) {
            fail("Assist couldn't start")
            return@post
        }
        Log.i(TAG, "Streaming to HA (port $port)")
        streaming = true
        set(Phase.LISTENING, "Listening…")
        armTimeout(15_000)
    }

    fun onEvent(type: Int, data: Map<String, String>) = main.post {
        when (type) {
            EV_RUN_START -> armTimeout(20_000)
            EV_VAD_START -> set(Phase.LISTENING, "Listening…")
            EV_VAD_END -> {
                streaming = false
                set(Phase.THINKING, "…")
            }
            EV_STT_END -> {
                streaming = false
                val heard = data["text"].orEmpty()
                set(Phase.THINKING, if (heard.isBlank()) "…" else "“$heard”")
                armTimeout(30_000)
            }
            EV_INTENT_END -> {
                data["conversation_id"]?.let { conversationId = it }
                continueConversation = data["continue_conversation"] == "1"
                lastSpeech = data["speech"].orEmpty()
                if (lastSpeech.isNotBlank()) set(Phase.THINKING, lastSpeech)
            }
            EV_TTS_START -> data["text"]?.takeIf { it.isNotBlank() }?.let { lastSpeech = it; set(Phase.SPEAKING, it) }
            EV_TTS_END -> data["url"]?.takeIf { it.isNotBlank() }?.let { url ->
                ttsUrl = url
                play(listOf(url)) { afterSpeech() }
            }
            EV_RUN_END -> {
                streaming = false
                runEnded = true
                if (player == null) afterSpeech()
            }
            EV_ERROR -> {
                val code = data["code"].orEmpty()
                if (code == "stt-no-text-recognized" || code == "no_wake_word") finish(0)
                else fail(data["message"].orEmpty().ifBlank { "Something went wrong" })
            }
        }
    }

    private fun afterSpeech() {
        if (runFinished) return
        if (!runEnded && player == null && ttsUrl == null) return // still waiting for TTS
        runFinished = true
        if (continueConversation) {
            continueConversation = false
            main.postDelayed({ startListening(null) }, 300)
        } else {
            finish(4000)
        }
    }

    // ------------------------------------------------------------------ announcements

    /** assist_satellite.announce / start_conversation. */
    fun announce(mediaId: String, text: String, preannounce: String, startConversation: Boolean) = main.post {
        if (!active) return@post
        announcing = true
        announceThenListen = startConversation
        duck()
        set(Phase.SPEAKING, text.ifBlank { "Announcement" })
        val items = listOfNotNull(preannounce.takeIf { it.isNotBlank() }, mediaId.takeIf { it.isNotBlank() })
        if (items.isEmpty()) {
            announceDone(true)
            return@post
        }
        play(items) { announceDone(true) }
    }

    private fun announceDone(success: Boolean) {
        EspHomeServer.current?.sendAnnounceFinished(success)
        announcing = false
        if (announceThenListen) {
            announceThenListen = false
            main.postDelayed({ startListening(null) }, 300)
        } else {
            finish(3000)
        }
    }

    // ------------------------------------------------------------------ playback

    private fun play(urls: List<String>, onDone: () -> Unit) {
        stopPlayback()
        val exo = ExoPlayer.Builder(app).build()
        exo.setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_ASSISTANT)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                .build(),
            false,
        )
        exo.setMediaItems(urls.map { MediaItem.fromUri(it) })
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    stopPlayback()
                    onDone()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Playback failed: ${error.message}")
                stopPlayback()
                onDone()
            }
        })
        exo.prepare()
        exo.play()
        player = exo
        if (_phase.value != Phase.SPEAKING) set(Phase.SPEAKING, lastSpeech.ifBlank { "…" })
        armTimeout(5 * 60_000)
    }

    private fun stopPlayback() {
        player?.release()
        player = null
    }

    // ------------------------------------------------------------------ helpers

    private fun set(p: Phase, text: String) {
        _phase.value = p
        VoiceOverlay.show(app, p, text)
    }

    private fun armTimeout(ms: Long) {
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, ms)
    }

    private fun showError(text: String) {
        _phase.value = Phase.ERROR
        VoiceOverlay.show(app, Phase.ERROR, text)
        main.postDelayed({ if (_phase.value == Phase.ERROR) finish(0) }, 3000)
    }

    private fun fail(text: String) {
        streaming = false
        stopPlayback()
        if (announcing) {
            announcing = false
            EspHomeServer.current?.sendAnnounceFinished(false)
        }
        showError(text)
    }

    private fun finish(hideAfterMs: Long) {
        main.removeCallbacks(timeout)
        streaming = false
        stopPlayback()
        unduck()
        _phase.value = Phase.IDLE
        if (hideAfterMs <= 0) VoiceOverlay.hide(0) else VoiceOverlay.hide(hideAfterMs)
        if (captureForSessionOnly) stopCapture()
    }

    private fun chime() {
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 60)
            tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 120)
            main.postDelayed({ tone.release() }, 400)
        }
    }

    /** Lowers whatever is playing while we listen and speak. */
    private fun duck() {
        if (focus != null) return
        val am = app.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .build()
        am.requestAudioFocus(req)
        focus = req
    }

    private fun unduck() {
        val req = focus ?: return
        app.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req)
        focus = null
    }
}
