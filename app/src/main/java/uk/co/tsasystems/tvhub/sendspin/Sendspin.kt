package uk.co.tsasystems.tvhub.sendspin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.core.Prefs
import java.security.SecureRandom

/**
 * This TV as a Sendspin player: Music Assistant finds it on the network (mDNS), connects, and
 * plays to it with no setup. It also shows what's playing (metadata and artwork roles) and
 * controls the music (controller role). Home Assistant can hand Music Assistant this TV's
 * pairing token over the ESPHome connection, so it pairs without anyone typing anything.
 */
object Sendspin : SendspinSession.Host {
    private const val TAG = "Sendspin"
    const val PORT = 8928
    const val PATH = "/sendspin"

    // Preferences (internal: never shown or exported as plain settings)
    private const val KEY_PRIVATE = "sendspin_private_key"
    private const val KEY_PAIRING_PSK = "sendspin_pairing_psk"
    private const val KEY_RECORDS = "sendspin_pairings"
    private const val KEY_VOLUME = "sendspin_volume"
    private const val KEY_MUTED = "sendspin_muted"
    const val KEY_ENABLED = "sendspin_enabled"
    const val KEY_UNPAIRED = "sendspin_unpaired_access"
    const val KEY_WAKE = "sendspin_wake_tv"
    const val KEY_DELAY = "sendspin_output_delay_ms"
    const val KEY_SERVER = "sendspin_server_url"
    private const val KEY_LAST_SERVER = "sendspin_last_server_url"

    /** What's playing through Sendspin, for the TV's screens. */
    data class Now(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
        val artworkUrl: String = "",
        val durationMs: Long = 0,
        val progressMs: Long = 0,
        /** Local monotonic time (ms) at which [progressMs] was true. */
        val progressAt: Long = 0,
        val speed: Int = 1000,
    )

    data class State(
        val enabled: Boolean = false,
        val listening: Boolean = false,
        val connected: Boolean = false,
        val serverName: String = "",
        val paired: Boolean = false,
        val playing: Boolean = false,
        val streaming: Boolean = false,
        val groupName: String = "",
        val now: Now = Now(),
        val commands: Set<String> = emptySet(),
        val groupVolume: Int = 0,
        val groupMuted: Boolean = false,
        val repeat: String = "off",
        val shuffle: Boolean = false,
        val volume: Int = 80,
        val muted: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val _art = MutableStateFlow<Bitmap?>(null)
    val art: StateFlow<Bitmap?> = _art

    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())
    private var server: WsServer? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private val discovered = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var running = false
    @Volatile private var generation = 0L
    @Volatile private var connecting: SendspinSession? = null
    private fun active(id: Long) = running && id == generation
    @Volatile private var guessedUrl: String? = null
    @Volatile private var current: SendspinSession? = null
    private var audio: AudioOut? = null
    private var mediaSession: MediaSession? = null
    private var focus: AudioFocusRequest? = null

    // ------------------------------------------------------------------ identity

    override val staticPrivate: ByteArray
        get() = Prefs.getRaw(KEY_PRIVATE).takeIf { it.isNotBlank() }?.let { SpCodec.fromB64url(it) }
            ?: NoiseKK.newPrivateKey().also { Prefs.setInternal(KEY_PRIVATE, SpCodec.b64url(it)) }

    override val pairingPsk: ByteArray
        get() = Prefs.getRaw(KEY_PAIRING_PSK).takeIf { it.isNotBlank() }?.let { SpCodec.fromB64url(it) }
            ?: ByteArray(32).also { SecureRandom().nextBytes(it); Prefs.setInternal(KEY_PAIRING_PSK, SpCodec.b64url(it)) }

    val clientId: String get() = SpCodec.b64url(NoiseKK.publicKey(staticPrivate))

    /** The token Music Assistant pairs with (handed over by Home Assistant, or pasted by hand). */
    val pairingToken: String get() = SpCodec.pairingToken(NoiseKK.publicKey(staticPrivate), pairingPsk)

    val name: String get() = Prefs.deviceName.removeSuffix(" TV Hub").trim().ifBlank { "TV" }.take(64)

    private fun records(): JSONArray = runCatching { JSONArray(Prefs.getRaw(KEY_RECORDS).ifBlank { "[]" }) }.getOrDefault(JSONArray())

    override fun findLongTermPsk(pskId: String): SendspinSession.Psk? {
        val r = records()
        for (i in 0 until r.length()) {
            val o = r.getJSONObject(i)
            val psk = SpCodec.fromB64url(o.getString("psk"))
            if (SpCodec.pskId(psk) == pskId) return SendspinSession.Psk(psk, "lt", o.getString("server_id"))
        }
        return null
    }

    override fun savePairing(serverId: String, psk: ByteArray) {
        val r = records()
        val out = JSONArray()
        for (i in 0 until r.length()) r.getJSONObject(i).takeIf { it.optString("server_id") != serverId }?.let { out.put(it) }
        out.put(JSONObject().put("server_id", serverId).put("psk", SpCodec.b64url(psk)).put("at", System.currentTimeMillis()))
        // Keep the newest few; the spec asks for at least five.
        val trimmed = JSONArray()
        for (i in maxOf(0, out.length() - 8) until out.length()) trimmed.put(out.get(i))
        Prefs.setInternal(KEY_RECORDS, trimmed.toString())
        publish { it.copy(paired = true) }
    }

    override fun removePairing(serverId: String) {
        val r = records()
        val out = JSONArray()
        for (i in 0 until r.length()) r.getJSONObject(i).takeIf { it.optString("server_id") != serverId }?.let { out.put(it) }
        Prefs.setInternal(KEY_RECORDS, out.toString())
    }

    /** Forgets every pairing (Music Assistant then pairs again through Home Assistant). */
    fun forgetPairings() {
        Prefs.setInternal(KEY_RECORDS, "[]")
        current?.close("restart")
    }

    override fun unpairedAccess(): Boolean = Prefs.getRaw(KEY_UNPAIRED) != "false"

    val enabled: Boolean get() = Prefs.getRaw(KEY_ENABLED) != "false"

    private var volume: Int
        get() = Prefs.getRaw(KEY_VOLUME).toIntOrNull()?.coerceIn(0, 100) ?: 80
        set(v) = Prefs.setInternal(KEY_VOLUME, v.coerceIn(0, 100).toString())

    private var muted: Boolean
        get() = Prefs.getRaw(KEY_MUTED) == "true"
        set(v) = Prefs.setInternal(KEY_MUTED, v.toString())

    private val outputDelay: Int get() = Prefs.getRaw(KEY_DELAY).toIntOrNull()?.coerceIn(0, 5000) ?: 0

    // ------------------------------------------------------------------ lifecycle

    @Synchronized fun start(context: Context) {
        app = context.applicationContext
        if (running) return
        publish { it.copy(enabled = enabled, volume = volume, muted = muted) }
        if (!enabled) return
        val id = ++generation
        running = true
        // The TV finds Music Assistant (its _sendspin-server._tcp advertisement) and connects to it,
        // as Music Assistant can't always see players advertised from Android. A server that's
        // given this TV's address by hand can still connect in on PORT.
        try {
            server = WsServer(PORT, PATH, { ws ->
                if (active(id)) SendspinSession(ws, this, id).start() else ws.close()
            }, { log(it) }).also { it.start() }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't listen on $PORT: ${e.message}")
            server = null
        }
        startDiscovery(id)
        Thread({ connectLoop(id) }, "sendspin-connect").apply { isDaemon = true }.start()
        publish { it.copy(listening = server != null) }
        log("Started as $name ($clientId)")
    }

    /** Keeps a connection to Music Assistant: the chosen, found, last or guessed address. */
    private fun connectLoop(id: Long) {
        var backoff = 2_000L
        var attempt = 0
        while (active(id)) {
            if (current != null) { Thread.sleep(2_000); continue }
            val candidates = listOfNotNull(
                Prefs.getRaw(KEY_SERVER).trim().takeIf { it.startsWith("ws") },
            ) + discovered.values.sorted() + listOfNotNull(Prefs.getRaw(KEY_LAST_SERVER).takeIf { it.startsWith("ws") }, guessedUrl)
            val list = candidates.distinct()
            if (list.isEmpty()) {
                if (guessedUrl == null) guessServerUrl()?.let { if (active(id)) guessedUrl = it }
                Thread.sleep(3_000)
                continue
            }
            val url = list[attempt % list.size]
            log("Connecting to Music Assistant at $url")
            val session = try {
                SendspinSession(OkSocket(url), this, id)
            } catch (e: Exception) {
                log("Could not connect to the Sendspin server")
                attempt++
                Thread.sleep(backoff)
                backoff = minOf(backoff * 2, 30_000L)
                continue
            }
            synchronized(this) {
                if (!active(id)) { session.close(); return }
                connecting = session
            }
            session.runBlocking()
            synchronized(this) { if (connecting === session) connecting = null }
            if (!active(id)) break
            if (session.admitted) {
                Prefs.setInternal(KEY_LAST_SERVER, url)
                backoff = 2_000L
            } else {
                attempt++
                backoff = minOf(backoff * 2, 30_000L)
            }
            Thread.sleep(backoff)
        }
    }

    /** Music Assistant's Sendspin address, from a player's artwork link in Home Assistant. */
    private fun guessServerUrl(): String? = runCatching {
        val t = "{{ integration_entities('music_assistant') | map('state_attr', 'entity_picture') | select('string') | select('match', 'http') | first | default('') }}"
        val pic = uk.co.tsasystems.tvhub.ha.HaApi.templateBlocking(t)?.trim().orEmpty()
        Regex("^https?://([^/:]+)").find(pic)?.groupValues?.get(1)?.let { "ws://$it:8927$PATH" }
    }.getOrNull()

    private fun startDiscovery(id: Long) {
        val manager = app.getSystemService(NsdManager::class.java) ?: return
        val resolving = java.util.concurrent.atomic.AtomicBoolean(false)
        val pending = java.util.concurrent.ConcurrentLinkedQueue<NsdServiceInfo>()
        fun resolveNext() {
            if (!active(id)) return
            if (!resolving.compareAndSet(false, true)) return
            val info = pending.poll() ?: run { resolving.set(false); return }
            @Suppress("DEPRECATION")
            manager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    resolving.set(false); resolveNext()
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = serviceInfo.host?.hostAddress
                    val path = serviceInfo.attributes["path"]?.let { String(it) }?.takeIf { it.startsWith("/") } ?: PATH
                    if (active(id) && host != null) {
                        val h = if (host.contains(':')) "[$host]" else host
                        discovered[serviceInfo.serviceName] = "ws://$h:${serviceInfo.port}$path"
                        log("Found Music Assistant at ${discovered[serviceInfo.serviceName]}")
                    }
                    resolving.set(false); resolveNext()
                }
            })
        }
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = log("Discovery failed: $errorCode")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!active(id)) return
                pending.add(serviceInfo); resolveNext()
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (active(id)) discovered.remove(serviceInfo.serviceName)
            }
        }
        discovery = l
        runCatching { manager.discoverServices("_sendspin-server._tcp", NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { log("Discovery couldn't start: ${it.message}") }
    }

    @Synchronized fun stop() {
        running = false
        generation++
        connecting?.takeIf { it !== current }?.close()
        connecting = null
        guessedUrl = null
        current?.close("shutdown")
        current = null
        server?.stop()
        server = null
        discovery?.let { l -> runCatching { app.getSystemService(NsdManager::class.java)?.stopServiceDiscovery(l) } }
        discovery = null
        discovered.clear()
        stopAudio()
        publish { State(enabled = enabled, volume = volume, muted = muted) }
    }

    @Synchronized fun restart(context: Context) {
        stop()
        start(context)
    }

    override fun log(message: String) {
        Log.i(TAG, message)
    }

    private fun publish(change: (State) -> State) {
        _state.value = change(_state.value)
    }

    // ------------------------------------------------------------------ session host

    override fun clientHello(): JSONObject = JSONObject()
        .put("name", name)
        .put(
            "device_info",
            JSONObject().put("product_name", Build.MODEL.take(64)).put("manufacturer", Build.MANUFACTURER.take(64))
                .put("software_version", "HA TV Hub ${BuildConfig.VERSION_NAME}".take(64)),
        )
        .put("supported_roles", JSONArray(listOf("player@v1", "controller@v1", "metadata@v1", "artwork@v1")))
        .put(
            "player@v1_support",
            JSONObject()
                .put(
                    "supported_formats",
                    JSONArray().put(JSONObject().put("codec", "pcm").put("channels", 2).put("sample_rate", 48000).put("bit_depth", 16)),
                )
                .put("buffer_capacity", 2_000_000),
        )
        .put("supported_pair_methods", JSONObject().put("pairing_psk", JSONObject().put("locations", JSONArray().put("device"))))
        .put("unpaired_access", JSONObject().put("enabled", unpairedAccess()))

    override fun clientState(roles: Set<String>): JSONObject {
        val o = JSONObject().put("available", true)
        if ("player@v1" in roles) {
            o.put(
                "player",
                JSONObject().put("volume", volume).put("muted", muted).put("output_delay_ms", outputDelay)
                    .put("required_lead_time_ms", 300).put("min_buffer_ms", 150)
                    .put("supported_commands", JSONArray(listOf("volume", "mute"))),
            )
        }
        if ("artwork@v1" in roles) {
            o.put(
                "artwork",
                JSONObject().put(
                    "channels",
                    JSONArray().put(JSONObject().put("source", "album").put("format", "jpeg").put("width", 512).put("height", 512)),
                ),
            )
        }
        return o
    }

    override fun admit(session: SendspinSession, activities: Set<String>): Boolean {
        synchronized(this) {
            if (!active(session.generation)) return false
            val cur = current
            if (cur != null && cur !== session) {
                // One server at a time: a reconnect from the same server, or one with a higher
                // purpose (playback), takes over; otherwise the newcomer is turned away.
                val same = cur.serverId == session.serverId
                val curRank = if (cur.playback) 2 else if ("pairing" in cur.activities) 1 else 0
                val newRank = if ("playback" in activities) 2 else if ("pairing" in activities) 1 else 0
                if (!same && newRank < curRank) return false
                cur.close("another_server")
            }
            current = session
        }
        publish { it.copy(connected = true, serverName = session.serverName, paired = session.paired) }
        return true
    }

    override fun onActivated(session: SendspinSession) {
        if (session !== current) return
        publish { it.copy(serverName = session.serverName, paired = session.paired) }
        if (!session.playback) stopAudio()
    }

    override fun onClosed(session: SendspinSession) {
        synchronized(this) {
            if (current !== session) return
            current = null
            stopAudio()
        }
        main.post {
            if (!active(session.generation) || current != null) return@post
            _art.value = null
            publish { it.copy(connected = false, playing = false, streaming = false, now = Now(), paired = false) }
            updateMediaSession()
        }
    }

    override fun onAudio(session: SendspinSession, serverTimestamp: Long, data: ByteArray, offset: Int) {
        if (session === current) audio?.enqueue(serverTimestamp, data, offset)
    }

    override fun onArtwork(session: SendspinSession, channel: Int, serverTimestamp: Long, image: ByteArray?) {
        if (session !== current || channel != 0) return
        val bmp = image?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
        at(session, serverTimestamp) {
            _art.value = bmp
            updateMediaSession()
        }
    }

    override fun onJson(session: SendspinSession, type: String, payload: JSONObject) {
        if (session !== current) return
        when (type) {
            "stream/start" -> payload.optJSONObject("player")?.let { p ->
                if (!session.playback) return@let
                if (p.optString("codec") != "pcm") {
                    log("Unsupported codec ${p.optString("codec")}")
                    return@let
                }
                val out = audio ?: AudioOut { session.toLocal(it) }.also { audio = it }
                out.setOutputDelay(outputDelay)
                out.setVolume(volume, muted)
                out.start(p.optInt("sample_rate", 48000), p.optInt("channels", 2), p.optInt("bit_depth", 16))
                main.post {
                    requestFocus()
                    publish { it.copy(streaming = true) }
                    if (Prefs.getRaw(KEY_WAKE) != "false") wakeTv()
                }
            }
            "stream/clear" -> {
                val roles = SendspinSession.strings(payload.optJSONArray("roles"))
                if (roles.isEmpty() || "player" in roles) {
                    audio?.clear(if (payload.has("from_timestamp")) payload.optLong("from_timestamp") else null)
                }
            }
            "stream/end" -> {
                val roles = SendspinSession.strings(payload.optJSONArray("roles"))
                if (roles.isEmpty() || "player" in roles) {
                    stopAudio()
                    main.post { publish { it.copy(streaming = false) } }
                }
                if (roles.isEmpty() || "artwork" in roles) main.post { _art.value = null; updateMediaSession() }
            }
            "group/update" -> main.post {
                publish { it.copy(playing = payload.optString("playback_state") == "playing", groupName = payload.optString("group_name")) }
                updateMediaSession()
            }
            "server/state" -> {
                payload.optJSONObject("metadata")?.let { m -> at(session, m.optLong("timestamp")) { applyMetadata(session, m) } }
                payload.optJSONObject("controller")?.let { c ->
                    main.post {
                        publish {
                            it.copy(
                                commands = SendspinSession.strings(c.optJSONArray("supported_commands")).toSet(),
                                groupVolume = c.optInt("volume"), groupMuted = c.optBoolean("muted"),
                                repeat = c.optString("repeat", "off"), shuffle = c.optBoolean("shuffle"),
                            )
                        }
                        updateMediaSession()
                    }
                }
            }
            "server/command" -> payload.optJSONObject("player")?.let { p ->
                when (p.optString("command")) {
                    "volume" -> volume = p.optInt("volume", volume)
                    "mute" -> muted = p.optBoolean("mute", muted)
                    else -> return@let
                }
                audio?.setVolume(volume, muted)
                publish { it.copy(volume = volume, muted = muted) }
                session.sendState()
            }
        }
    }

    /** Runs [block] on the main thread when [serverUs] comes round (now if it's past). */
    private fun at(session: SendspinSession, serverUs: Long, block: () -> Unit) {
        val delayMs = ((session.toLocal(serverUs) - SendspinSession.nowUs()) / 1000).coerceIn(0, 30_000)
        main.postDelayed(block, delayMs)
    }

    private fun applyMetadata(session: SendspinSession, m: JSONObject) {
        val progress = m.optJSONObject("progress")
        val localAtMs = session.toLocal(m.optLong("timestamp")) / 1000
        publish {
            it.copy(
                now = Now(
                    title = m.optString("title"),
                    artist = m.optString("artist").ifBlank { m.optString("album_artist") },
                    album = m.optString("album"),
                    artworkUrl = m.optString("artwork_url"),
                    durationMs = progress?.optLong("track_duration") ?: 0,
                    progressMs = progress?.optLong("track_progress") ?: 0,
                    progressAt = localAtMs,
                    speed = progress?.optInt("playback_speed", 1000) ?: 0,
                ),
            )
        }
        updateMediaSession()
    }

    /** Current position of the track, in ms. */
    fun positionMs(n: Now = _state.value.now): Long {
        if (n.durationMs <= 0 && n.progressMs <= 0) return 0
        val p = n.progressMs + (System.nanoTime() / 1_000_000 - n.progressAt) * n.speed / 1000
        return if (n.durationMs > 0) p.coerceIn(0, n.durationMs) else p.coerceAtLeast(0)
    }

    // ------------------------------------------------------------------ controls

    fun command(name: String, extra: JSONObject.() -> Unit = {}) {
        val s = current ?: return
        if (name !in _state.value.commands) return
        Thread { s.command(JSONObject().put("command", name).apply(extra)) }.start()
    }

    fun playPause() = command(if (_state.value.playing) "pause" else "play")
    fun next() = command("next")
    fun previous() = command("previous")
    fun seek(ms: Long) = command("seek") { put("position_ms", ms.coerceAtLeast(0)) }
    fun setGroupVolume(v: Int) = command("volume") { put("volume", v.coerceIn(0, 100)) }

    /** Stops taking part in the music (when something else plays on the TV). */
    fun leave() {
        val s = current ?: return
        if (_state.value.streaming) Thread { s.leave() }.start()
    }

    // ------------------------------------------------------------------ output

    private fun stopAudio() {
        audio?.stop()
        audio = null
        main.post { abandonFocus() }
    }

    private fun wakeTv() {
        val pm = app.getSystemService(PowerManager::class.java) ?: return
        if (!pm.isInteractive) uk.co.tsasystems.tvhub.service.PowerControl.turnOn(app)
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) {
            // Another app is playing now: step out of the group rather than play over it.
            log("Audio focus lost: leaving the group")
            leave()
        }
    }

    private fun requestFocus() {
        if (focus != null) return
        val am = app.getSystemService(AudioManager::class.java) ?: return
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
            )
            .setOnAudioFocusChangeListener(focusListener, main)
            .build()
        if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) focus = req
    }

    private fun abandonFocus() {
        val req = focus ?: return
        focus = null
        app.getSystemService(AudioManager::class.java)?.abandonAudioFocusRequest(req)
    }

    /** Publishes what's playing to Android, so the home screen, screensaver and remote see it. */
    private fun updateMediaSession() {
        main.post {
            val s = _state.value
            val active = s.connected && (s.streaming || s.playing) && s.now.title.isNotBlank()
            val ms = mediaSession ?: if (active) {
                MediaSession(app, "HA TV Hub music").also { m ->
                    m.setCallback(object : MediaSession.Callback() {
                        override fun onPlay() = command("play")
                        override fun onPause() = command("pause")
                        override fun onSkipToNext() = next()
                        override fun onSkipToPrevious() = previous()
                        override fun onSeekTo(pos: Long) = seek(pos)
                        override fun onStop() = command("stop")
                    })
                    mediaSession = m
                }
            } else {
                return@post
            }
            if (!active) {
                ms.isActive = false
                ms.release()
                mediaSession = null
                return@post
            }
            val md = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, s.now.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, s.now.artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, s.now.album)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, s.now.durationMs)
            _art.value?.let { md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
            if (s.now.artworkUrl.startsWith("http")) md.putString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI, s.now.artworkUrl)
            ms.setMetadata(md.build())
            var actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE
            if ("next" in s.commands) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
            if ("previous" in s.commands) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if ("seek" in s.commands) actions = actions or PlaybackState.ACTION_SEEK_TO
            ms.setPlaybackState(
                PlaybackState.Builder().setActions(actions)
                    .setState(
                        if (s.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                        positionMs(s.now), if (s.playing) s.now.speed / 1000f else 0f,
                    ).build(),
            )
            ms.isActive = true
        }
    }

    fun statusJson(): JSONObject {
        val s = _state.value
        return JSONObject()
            .put("enabled", enabled)
            .put("listening", s.listening)
            .put("connected", s.connected)
            .put("server", s.serverName)
            .put("paired", s.paired)
            .put("pairings", records().length())
            .put("playing", s.playing)
            .put("title", s.now.title)
            .put("artist", s.now.artist)
            .put("name", name)
            .put("client_id", clientId)
            .put("unpaired_access", unpairedAccess())
            .put("wake_tv", Prefs.getRaw(KEY_WAKE) != "false")
            .put("output_delay_ms", outputDelay)
            .put("server_url", Prefs.getRaw(KEY_SERVER))
            .put("found", JSONArray(discovered.values.toList()))
    }
}
