package uk.co.tsasystems.tvhub.esphome

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.remote.RemoteKeys
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * ESPHome native API server (plaintext), so Home Assistant's ESPHome integration discovers the TV
 * over mDNS and adds it like any ESPHome device: no broker, no custom integration.
 *
 * Message ids and field numbers follow esphome/aioesphomeapi api.proto.
 */
class EspHomeServer(private val context: Context) {

    companion object {
        private const val TAG = "EspHomeServer"
        const val PORT = 6053

        // Reporting API 1.12 keeps Home Assistant on the DeviceInfo-based capability path
        // (1.15+ would make it ask for a DeviceCapabilities message).
        private const val API_MAJOR = 1
        // 1.15: capabilities come from DeviceCapabilitiesResponse, which also carries the
        // Sendspin client id Home Assistant hands to Music Assistant for pairing.
        private const val API_MINOR = 15
        private const val CAPABILITIES_REQ = 149; private const val CAPABILITIES_RESP = 150
        private const val SENDSPIN_TOKEN_REQ = 159; private const val SENDSPIN_TOKEN_RESP = 160
        private const val ESPHOME_VERSION = "2026.11.0"

        // Message type ids
        private const val HELLO_REQ = 1; private const val HELLO_RESP = 2
        private const val AUTH_REQ = 3
        private const val DISCONNECT_REQ = 5; private const val DISCONNECT_RESP = 6
        private const val PING_REQ = 7; private const val PING_RESP = 8
        private const val DEVICE_INFO_REQ = 9; private const val DEVICE_INFO_RESP = 10
        private const val LIST_ENTITIES_REQ = 11; private const val LIST_DONE = 19
        private const val LIST_BINARY_SENSOR = 12; private const val LIST_SWITCH = 17
        private const val LIST_TEXT_SENSOR = 18; private const val SUBSCRIBE_STATES = 20
        private const val BINARY_SENSOR_STATE = 21; private const val SWITCH_STATE = 26
        private const val TEXT_SENSOR_STATE = 27; private const val SWITCH_CMD = 33
        private const val SUBSCRIBE_HA_SERVICES = 34; private const val HA_ACTION = 35
        private const val LIST_SERVICES = 41; private const val EXECUTE_SERVICE = 42
        private const val LIST_NUMBER = 49; private const val NUMBER_STATE = 50; private const val NUMBER_CMD = 51
        private const val LIST_SELECT = 52; private const val SELECT_STATE = 53; private const val SELECT_CMD = 54
        private const val LIST_BUTTON = 61; private const val BUTTON_CMD = 62
        private const val LIST_TEXT = 97; private const val TEXT_STATE = 98; private const val TEXT_CMD = 99
        private const val LIST_EVENT = 107; private const val EVENT_RESP = 108

        // Voice assistant (Assist satellite)
        private const val SUBSCRIBE_VOICE = 89
        private const val VOICE_REQUEST = 90
        private const val VOICE_RESPONSE = 91
        private const val VOICE_EVENT = 92
        private const val VOICE_AUDIO = 106
        private const val VOICE_ANNOUNCE = 119
        private const val VOICE_ANNOUNCE_FINISHED = 120
        private const val VOICE_CONFIG_REQUEST = 121
        private const val VOICE_CONFIG_RESPONSE = 122
        private const val VOICE_SET_CONFIG = 123

        // VoiceAssistantFeature: VOICE_ASSISTANT | API_AUDIO | ANNOUNCE | START_CONVERSATION.
        // No SPEAKER flag: HA sends spoken replies as URLs, which the TV plays itself.
        private const val VOICE_FEATURES = 1 or 4 or 16 or 32

        private const val LIST_MEDIA_PLAYER = 63
        private const val MEDIA_PLAYER_STATE = 64
        private const val MEDIA_PLAYER_CMD = 65
        // PAUSE | VOLUME_SET | VOLUME_MUTE | PLAY_MEDIA | VOLUME_STEP | STOP | PLAY | BROWSE_MEDIA | MEDIA_ANNOUNCE
        // ... | TURN_ON | TURN_OFF
        private const val MEDIA_FEATURES = 1 or 4 or 8 or 128 or 256 or 512 or 1024 or 4096 or 16384 or 131072 or 1048576
        private const val LIST_UPDATE = 116
        private const val UPDATE_STATE = 117
        private const val UPDATE_CMD = 118
        private const val LIST_CAMERA = 43; private const val CAMERA_IMAGE = 44; private const val CAMERA_REQ = 45
        private const val NOISE_SET_KEY_REQ = 124
        private const val NOISE_SET_KEY_RESP = 125

        /** What a client can't do until Home Assistant has given the TV its encryption key. */
        private val KEY_SETUP_BLOCKED = setOf(
            SWITCH_CMD, NUMBER_CMD, SELECT_CMD, TEXT_CMD, BUTTON_CMD, MEDIA_PLAYER_CMD, UPDATE_CMD,
            EXECUTE_SERVICE, CAMERA_REQ, SENDSPIN_TOKEN_REQ,
            VOICE_REQUEST, VOICE_RESPONSE, VOICE_EVENT, VOICE_AUDIO, VOICE_ANNOUNCE, VOICE_SET_CONFIG,
        )

        private const val ARG_STRING = 3
        private const val ARG_INT = 1

        @Volatile
        var current: EspHomeServer? = null
            private set

        /** FNV-1a hash, as ESPHome uses for entity keys. Never 0. */
        fun keyFor(id: String): Int {
            var h = 0x811C9DC5.toInt()
            for (b in id.toByteArray()) {
                h = h xor (b.toInt() and 0xFF)
                h *= 0x01000193
            }
            return if (h == 0) 1 else h
        }
    }

    /** ESPHome-style device name (lowercase, hyphens), e.g. "living-room-tv". */
    val deviceName: String get() = Prefs.nodeId.replace('_', '-').lowercase()
    private val friendlyName: String get() = Prefs.deviceName.removeSuffix(" TV Hub")
    private val area: String get() = friendlyName.removeSuffix(" TV").removeSuffix(" Tv").trim()

    private var serverSocket: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null

    // ------------------------------------------------------------------ entity keys

    private val kForeground = keyFor("foreground_app")
    private val kScreen = keyFor("screen")
    private val kScreensaver = keyFor("screensaver")
    private val kVolume = keyFor("volume")
    private val kLaunchApp = keyFor("launch_app")
    private val kDashboard = keyFor("dashboard")
    private val kShowCamera = keyFor("show_camera")
    private val kOpenUrl = keyFor("open_url")
    private val kPopupTitle = keyFor("popup_title")
    private val kPower = keyFor("power")
    private val kStayConnected = keyFor("stay_connected")
    private val kPopupMessage = keyFor("popup_message")
    private val kPopupSeconds = keyFor("popup_seconds")
    private val kEvent = keyFor("notification_action")
    private val kAdminUrl = keyFor("admin_url")
    private val kWakeWord = keyFor("wake_word")
    private val kUpdate = keyFor("app_update")
    private val kMissing = keyFor("missing_permissions")
    private val kMedia = keyFor("media")
    private val kMediaTitle = keyFor("media_title")
    private val kMediaArtist = keyFor("media_artist")
    private val kMediaApp = keyFor("media_app")
    private val kRemoteButton = keyFor("remote_button")
    private val kKiosk = keyFor("kiosk_mode")
    private val kSsMusic = keyFor("screensaver_now_playing")
    private val kSsMusicPos = keyFor("screensaver_now_playing_position")
    private val kKioskPage = keyFor("kiosk_page")
    private val kCurrentPage = keyFor("current_page")
    private val kScreenshot = keyFor("screenshot")
    private val extraButtons = listOf(
        Triple("reload", "Reload web view", "mdi:refresh"),
        Triple("close_overlays", "Close pop-ups", "mdi:close-box-multiple"),
        Triple("show_popup", "Show pop-up", "mdi:message-badge"),
        Triple("show_camera", "Show camera", "mdi:cctv"),
        Triple("close_camera", "Close camera", "mdi:cctv-off"),
        Triple("pair", "Pair with phone", "mdi:qrcode"),
        Triple("go_to_dashboard", "Go to dashboard", "mdi:view-dashboard-outline"),
        Triple("bring_to_front", "Bring to front", "mdi:flip-to-front"),
        Triple("restart_app", "Restart app", "mdi:restart"),
        Triple("clear_cache", "Clear cache", "mdi:broom"),
        Triple("dismiss_notifications", "Dismiss notifications", "mdi:bell-cancel-outline"),
        Triple("show_music_assistant", "Show Music Assistant", "mdi:music-box-multiple"),
        Triple("voice_talk", "Talk to Assist", "mdi:microphone"),
    )
    private val buttonKeys: Map<Int, String> =
        (RemoteKeys.KEYS.map { "remote_${it.first}" } + extraButtons.map { it.first }).associateBy { keyFor(it) }

    private data class Service(val name: String, val args: List<Pair<String, Int>>)

    private val services = listOf(
        Service("send_key", listOf("key" to ARG_STRING)),
        Service("type_text", listOf("text" to ARG_STRING)),
        Service("launch_app", listOf("app" to ARG_STRING)),
        Service("open_url", listOf("url" to ARG_STRING)),
        Service("open_dashboard", listOf("path" to ARG_STRING)),
        Service("notify", listOf("title" to ARG_STRING, "message" to ARG_STRING, "duration" to ARG_INT)),
        Service("show_camera", listOf("stream" to ARG_STRING, "title" to ARG_STRING, "duration" to ARG_INT)),
        Service("command", listOf("json" to ARG_STRING)),
        Service("listen", emptyList()),
    )
    private val serviceByKey = services.associateBy { keyFor("service_${it.name}") }

    // ------------------------------------------------------------------ lifecycle

    fun start() {
        current = this
        thread(name = "esphome-accept", isDaemon = true) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(java.net.InetSocketAddress(PORT))
                serverSocket = ss
                Log.i(TAG, "Listening on $PORT as $deviceName")
                while (!ss.isClosed) {
                    val s = ss.accept()
                    if (clients.size >= 8) {
                        s.close()
                        continue
                    }
                    s.tcpNoDelay = true
                    s.soTimeout = 120_000
                    Client(s).also { clients += it }.start()
                }
            } catch (e: Exception) {
                if (serverSocket?.isClosed != true) Log.w(TAG, "Server stopped: ${e.message}")
            }
        }
        registerMdns()
    }

    fun stop() {
        if (current === this) current = null
        unregisterMdns()
        runCatching { serverSocket?.close() }
        clients.forEach { it.close() }
        clients.clear()
    }

    /** Drops every connection and re-announces on mDNS, e.g. after the encryption key changed. */
    fun restartConnections() {
        unregisterMdns()
        clients.forEach { it.close() }
        clients.clear()
        registerMdns()
    }

    private fun stableMac(): String {
        var mac = Prefs.getRaw("esphome_mac")
        if (mac.isBlank()) {
            val bytes = ByteArray(6).also { java.security.SecureRandom().nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte() // locally administered, unicast
            mac = bytes.joinToString(":") { "%02X".format(it) }
            Prefs.setInternal("esphome_mac", mac)
        }
        return mac
    }

    private fun networkType(): String {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "wifi"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "wifi"
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) "ethernet" else "wifi"
    }

    private fun registerMdns() {
        val nsd = context.getSystemService(NsdManager::class.java) ?: return
        val info = NsdServiceInfo().apply {
            serviceName = deviceName
            serviceType = "_esphomelib._tcp"
            port = PORT
            setAttribute("mac", stableMac().replace(":", "").lowercase())
            setAttribute("version", ESPHOME_VERSION)
            setAttribute("friendly_name", friendlyName)
            setAttribute("platform", "ANDROID")
            setAttribute("board", Build.MODEL)
            setAttribute("network", networkType())
            setAttribute("project_name", "tsasystems.ha_tv_hub")
            setAttribute("project_version", BuildConfig.VERSION_NAME)
            if (EncryptionKey.get() != null) setAttribute("api_encryption", Noise.PROTOCOL)
            else setAttribute("api_encryption_supported", Noise.PROTOCOL)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as ${serviceInfo.serviceName}")
            }
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            nsdManager = nsd
            nsdListener = listener
        } catch (e: Exception) {
            Log.w(TAG, "mDNS registration error", e)
        }
    }

    private fun unregisterMdns() {
        val l = nsdListener ?: return
        runCatching { nsdManager?.unregisterService(l) }
        nsdListener = null
    }

    // ------------------------------------------------------------------ state

    val clientCount: Int get() = clients.size

    // ------------------------------------------------------------------ voice

    /** True when Home Assistant has subscribed to this TV's voice assistant. */
    val voiceReady: Boolean get() = clients.any { it.voiceSubscribed }

    private fun voiceClient(): Client? = clients.firstOrNull { it.voiceSubscribed }

    fun sendVoiceRequest(start: Boolean, conversationId: String = "", wakeWordPhrase: String = "") {
        val w = ProtoWriter().bool(1, start)
        if (start) {
            w.string(2, conversationId)
                .uint32(3, 1) // USE_VAD
                .message(4, ProtoWriter().uint32(1, 0).uint32(2, 0).float(3, 1f))
                .string(5, wakeWordPhrase)
        }
        voiceClient()?.send(VOICE_REQUEST, w)
    }

    fun sendVoiceAudio(pcm: ByteArray) {
        voiceClient()?.send(VOICE_AUDIO, ProtoWriter().bytes(1, pcm))
    }

    fun sendAnnounceFinished(success: Boolean) {
        voiceClient()?.send(VOICE_ANNOUNCE_FINISHED, ProtoWriter().bool(1, success))
    }

    private fun voiceConfiguration(request: ProtoReader): ProtoWriter {
        // HA lists the custom wake words in its config/custom_wake_words folder (field 1).
        uk.co.tsasystems.tvhub.voice.CustomWakeWords.offer(request.messages(1).map { e ->
            uk.co.tsasystems.tvhub.voice.CustomWakeWords.Offer(
                id = e.string(1), phrase = e.string(2),
                languages = e.fields[3].orEmpty().mapNotNull { (it as? ByteArray)?.toString(Charsets.UTF_8) },
                type = e.string(4), size = e.varint(5).toInt(), hash = e.string(6), url = e.string(7),
            )
        })
        val words = LinkedHashMap<String, Triple<String, String, List<String>>>()
        for (m in uk.co.tsasystems.tvhub.voice.WakeWordModel.all(context)) words[m.id] = Triple(m.id, m.phrase, m.languages)
        for (o in uk.co.tsasystems.tvhub.voice.CustomWakeWords.offers.values) words[o.id] = Triple(o.id, o.phrase, o.languages)
        val w = ProtoWriter()
        for ((id, phrase, langs) in words.values) {
            w.message(1, ProtoWriter().string(1, id).string(2, phrase).strings(3, langs))
        }
        w.strings(2, Prefs.wakeWords.filter { it in words })
        w.uint32(3, 2)
        return w
    }

    /** Drops the HA connections so Home Assistant reconnects and re-reads the entity list. */
    fun refreshEntities() {
        clients.forEach { it.close() }
    }

    /** Sends current states to every subscribed connection. */
    fun pushStates() {
        for (c in clients) if (c.subscribedStates) c.sendStates()
    }

    /** Fires the event entity and an `esphome.tvhub_notification_action` HA event with the details. */
    fun fireEvent(type: String, data: JSONObject) {
        for (c in clients) {
            if (c.subscribedStates) c.send(EVENT_RESP, ProtoWriter().fixed32(1, kEvent).string(2, type))
            if (c.subscribedServices) {
                val w = ProtoWriter()
                    .string(1, "esphome.tvhub_notification_action")
                    .bool(5, true)
                val all = JSONObject(data.toString()).put("event_type", type).put("tv", deviceName)
                for (k in all.keys()) {
                    w.message(2, ProtoWriter().string(1, k).string(2, all.opt(k)?.takeIf { it != JSONObject.NULL }?.toString() ?: ""))
                }
                c.send(HA_ACTION, w)
            }
        }
    }

    /** A remote button press for HA: the event entity, plus an `esphome.tvhub_remote_button` event. */
    fun fireRemoteButton(button: String, action: String) {
        for (c in clients) {
            if (c.subscribedStates) c.send(EVENT_RESP, ProtoWriter().fixed32(1, kRemoteButton).string(2, "${button}_$action"))
            if (c.subscribedServices) {
                val w = ProtoWriter().string(1, "esphome.tvhub_remote_button").bool(5, true)
                for ((k, v) in listOf("button" to button, "action" to action, "tv" to deviceName)) {
                    w.message(2, ProtoWriter().string(1, k).string(2, v))
                }
                c.send(HA_ACTION, w)
            }
        }
    }

    private fun appLabels(): List<String> = AppCatalog.list(context).map { it.label }.distinct()

    private fun dashboardNames(): List<String> =
        LauncherConfigStore.config.value.dashboards.map { it.name }.ifEmpty { listOf("Home Assistant") }

    // ------------------------------------------------------------------ connection

    private inner class Client(private val socket: Socket) : Thread("esphome-client") {
        private val input: InputStream = BufferedInputStream(socket.getInputStream())
        private val output: OutputStream = socket.getOutputStream()
        @Volatile var subscribedStates = false
        @Volatile var subscribedServices = false
        @Volatile var voiceSubscribed = false
        @Volatile private var session: Noise.Session? = null
        /** Connected with the all-zeros key to receive the real one: only key setup is allowed. */
        @Volatile private var provisioning = false

        init { isDaemon = true }

        override fun run() {
            try {
                val first = input.read()
                if (first < 0) throw EOFException()
                val key = EncryptionKey.get()
                if (first == 0x01) {
                    // Encrypted client. With no key yet, only the all-zeros key is accepted: Home Assistant
                    // uses it to hand the TV its real key without sending it in the clear.
                    val s = Noise.accept(
                        input, output, first, key ?: Noise.ZERO_KEY,
                        deviceName, stableMac().replace(":", "").lowercase(),
                    )
                    if (s == null) {
                        Log.w(TAG, "Encrypted client used the wrong key")
                        return
                    }
                    session = s
                    provisioning = key == null
                    while (!socket.isClosed) {
                        val (type, payload) = s.read(input)
                        handle(type, ProtoReader(payload))
                    }
                    return
                }
                if (first != 0x00) return
                if (key != null) {
                    // Plaintext client but the TV has a key: answer with an encrypted-style frame so the
                    // client reports "requires encryption" (Home Assistant then asks for the key).
                    Log.w(TAG, "Plaintext client refused: encryption is on")
                    output.write(byteArrayOf(0x01, 0x00, 0x00))
                    output.flush()
                    return
                }
                // Discovery can run before key setup, but control requires a paired session.
                provisioning = true
                var preamble = first
                while (!socket.isClosed) {
                    if (preamble != 0) break
                    val len = readVarint()
                    require(len in 0..65535) { "Invalid ESPHome frame size" }
                    val type = readVarint()
                    val payload = ByteArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(payload, read, len - read)
                        if (n < 0) throw EOFException()
                        read += n
                    }
                    handle(type, ProtoReader(payload))
                    preamble = input.read()
                    if (preamble < 0) throw EOFException()
                }
            } catch (e: EOFException) {
                // client went away
            } catch (e: Exception) {
                Log.w(TAG, "Connection error: ${e.message}")
            } finally {
                close()
            }
        }

        private fun readVarint(): Int {
            var result = 0
            var shift = 0
            while (true) {
                val b = input.read()
                if (b < 0) throw EOFException()
                result = result or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
                if (shift > 28) throw IllegalStateException("varint too long")
            }
        }

        // Writes go through one background thread: callers include the main thread (voice, buttons),
        // where Android forbids network I/O, and frames must stay in order.
        private val writer = java.util.concurrent.ThreadPoolExecutor(
            1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            java.util.concurrent.ArrayBlockingQueue<Runnable>(512),
            java.util.concurrent.ThreadFactory { r -> Thread(r, "esphome-writer").apply { isDaemon = true } },
        )

        fun close() {
            runCatching { socket.close() }
            clients.remove(this)
            writer.shutdown()
        }

        fun send(type: Int, w: ProtoWriter) = send(type, w.toByteArray())

        fun send(type: Int, payload: ByteArray) {
            val plain: ByteArray? = if (session == null) {
                val frame = ByteArrayOutputStream(payload.size + 8)
                frame.write(0)
                writeVarint(frame, payload.size)
                writeVarint(frame, type)
                frame.write(payload)
                frame.toByteArray()
            } else null
            try {
                writer.execute {
                    try {
                        // Encryption happens on the writer thread so nonces follow the send order.
                        val bytes = plain ?: session!!.encode(type, payload)
                        output.write(bytes)
                        output.flush()
                    } catch (e: Exception) {
                        Log.w(TAG, "Send failed: ${e.javaClass.simpleName} ${e.message}")
                        close()
                    }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                close() // disconnected or too slow to keep up
            }
        }

        private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
            var v = value
            while (true) {
                if ((v and 0x7F.inv()) == 0) {
                    out.write(v)
                    return
                }
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
        }

        private fun handle(type: Int, msg: ProtoReader) {
            // Before Home Assistant has set a key, a plaintext client may discover the TV (device info,
            // entities, states) so Home Assistant can finish connecting and send the key, but it can't
            // control anything or read secrets. Home Assistant sends the key on that same connection.
            if (provisioning && type in KEY_SETUP_BLOCKED) {
                Log.w(TAG, "Ignoring message $type until Home Assistant sets the encryption key")
                return
            }
            when (type) {
                NOISE_SET_KEY_REQ -> {
                    // Only over an encrypted connection: the zero-key setup channel, or the current key
                    // (an empty key there clears it, which Home Assistant does when the TV is removed).
                    val raw = msg.bytes(1)
                    val ok = when {
                        // First key: over the zero-key channel, or the plaintext setup connection
                        // (how Home Assistant provisions devices that report api_encryption_provisionable).
                        provisioning -> raw.isNotEmpty() && EncryptionKey.get() == null && EncryptionKey.set(String(raw, Charsets.UTF_8))
                        session == null -> false
                        raw.isEmpty() -> EncryptionKey.clear()
                        else -> EncryptionKey.set(String(raw, Charsets.UTF_8))
                    }
                    Log.i(TAG, "Home Assistant ${if (raw.isEmpty()) "cleared" else "set"} the encryption key: $ok")
                    send(NOISE_SET_KEY_RESP, ProtoWriter().bool(1, ok))
                    if (ok) {
                        // Reconnect everyone with the new key once the reply has gone out.
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ restartConnections() }, 1500)
                    }
                }
                HELLO_REQ -> send(
                    HELLO_RESP,
                    ProtoWriter()
                        .uint32(1, API_MAJOR)
                        .uint32(2, API_MINOR)
                        .string(3, "HA TV Hub ${BuildConfig.VERSION_NAME} (Android)")
                        .string(4, deviceName),
                )
                AUTH_REQ -> Unit // no password: never answer (the client doesn't wait for it)
                PING_REQ -> send(PING_RESP, ByteArray(0))
                DISCONNECT_REQ -> {
                    send(DISCONNECT_RESP, ByteArray(0))
                    close()
                }
                DEVICE_INFO_REQ -> send(DEVICE_INFO_RESP, deviceInfo())
                CAPABILITIES_REQ -> send(CAPABILITIES_RESP, capabilities())
                SENDSPIN_TOKEN_REQ -> send(SENDSPIN_TOKEN_RESP, sendspinToken())
                LIST_ENTITIES_REQ -> listEntities()
                SUBSCRIBE_STATES -> {
                    subscribedStates = true
                    sendStates()
                }
                SUBSCRIBE_HA_SERVICES -> subscribedServices = true
                SUBSCRIBE_VOICE -> voiceSubscribed = msg.bool(1)
                VOICE_RESPONSE -> uk.co.tsasystems.tvhub.voice.VoiceAssistant.onResponse(msg.varint(1).toInt(), msg.bool(2))
                VOICE_EVENT -> {
                    val data = msg.messages(2).associate { it.string(1) to it.string(2) }
                    uk.co.tsasystems.tvhub.voice.VoiceAssistant.onEvent(msg.varint(1).toInt(), data)
                }
                VOICE_ANNOUNCE -> uk.co.tsasystems.tvhub.voice.VoiceAssistant.announce(
                    msg.string(1), msg.string(2), msg.string(3), msg.bool(4),
                )
                VOICE_CONFIG_REQUEST -> send(VOICE_CONFIG_RESPONSE, voiceConfiguration(msg))
                VOICE_SET_CONFIG -> {
                    // HA's Wake word selects are the source of truth for which words are active.
                    val active = msg.fields[1].orEmpty().mapNotNull { (it as? ByteArray)?.toString(Charsets.UTF_8) }
                    Log.i(TAG, "Home Assistant set wake words: $active")
                    Prefs.wakeWords = active
                    android.os.Handler(android.os.Looper.getMainLooper()).post { uk.co.tsasystems.tvhub.voice.VoiceAssistant.refresh() }
                }
                VOICE_AUDIO -> Unit // TTS audio only comes with the SPEAKER feature, which we don't use
                UPDATE_CMD -> if (!BuildConfig.PLAY_STORE && msg.fixed32(1) == kUpdate) {
                    when (msg.varint(2).toInt()) {
                        1 -> uk.co.tsasystems.tvhub.update.Updater.install()
                        2 -> kotlin.concurrent.thread(isDaemon = true) { uk.co.tsasystems.tvhub.update.Updater.check() }
                    }
                }
                SWITCH_CMD -> when (msg.fixed32(1)) {
                    kPower -> {
                        if (msg.bool(2)) uk.co.tsasystems.tvhub.service.PowerControl.turnOn(context)
                        else uk.co.tsasystems.tvhub.service.PowerControl.turnOff()
                        pushStates()
                    }
                    kStayConnected -> {
                        uk.co.tsasystems.tvhub.service.PowerControl.stayConnected = msg.bool(2)
                        uk.co.tsasystems.tvhub.service.PowerControl.onScreen(context, DeviceState.screenOn.value)
                        pushStates()
                    }
                    kScreensaver -> CommandRouter.handleSet(context, "screensaver", if (msg.bool(2)) "ON" else "OFF")
                    kSsMusic -> {
                        uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.save(JSONObject().put("show_music", msg.bool(2)))
                        uk.co.tsasystems.tvhub.screensaver.ScreensaverActivity.refresh()
                        pushStates()
                    }
                    kKiosk -> {
                        uk.co.tsasystems.tvhub.kiosk.Kiosk.enabled = msg.bool(2)
                        if (msg.bool(2)) CommandRouter.run(context, JSONObject().put("action", "go_to_dashboard"))
                        pushStates()
                    }
                    kWakeWord -> {
                        Prefs.wakeWordEnabled = msg.bool(2)
                        android.os.Handler(android.os.Looper.getMainLooper()).post { uk.co.tsasystems.tvhub.voice.VoiceAssistant.refresh() }
                        pushStates()
                    }
                }
                MEDIA_PLAYER_CMD -> if (msg.fixed32(1) == kMedia) handleMediaCommand(msg)
                NUMBER_CMD -> if (msg.fixed32(1) == kPopupSeconds) {
                    Prefs.setInternal("popup_seconds", msg.float(2).toInt().toString())
                    pushStates()
                } else if (msg.fixed32(1) == kVolume) {
                    CommandRouter.handleSet(context, "volume", msg.float(2).toString())
                }
                SELECT_CMD -> when (msg.fixed32(1)) {
                    kLaunchApp -> CommandRouter.handleSet(context, "launch_app", msg.string(2))
                    kDashboard -> CommandRouter.handleSet(context, "dashboard", msg.string(2))
                    kShowCamera -> uk.co.tsasystems.tvhub.overlay.CameraCatalog.show(context, msg.string(2))
                    kSsMusicPos -> {
                        val id = uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.POSITIONS.entries.firstOrNull { it.value == msg.string(2) }?.key
                        if (id != null) uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.save(JSONObject().put("music_position", id))
                        uk.co.tsasystems.tvhub.screensaver.ScreensaverActivity.refresh()
                        pushStates()
                    }
                }
                TEXT_CMD -> when (msg.fixed32(1)) {
                    kOpenUrl -> CommandRouter.handleSet(context, "open_url", msg.string(2))
                    kKioskPage -> {
                        uk.co.tsasystems.tvhub.kiosk.Kiosk.page = msg.string(2)
                        pushStates()
                        if (uk.co.tsasystems.tvhub.kiosk.Kiosk.locked) CommandRouter.run(context, JSONObject().put("action", "go_to_dashboard"))
                    }
                    kPopupTitle -> {
                        Prefs.setInternal("popup_title", msg.string(2))
                        pushStates()
                    }
                    kPopupMessage -> {
                        // Typing a message (and pressing Enter in HA) shows it right away.
                        Prefs.setInternal("popup_message", msg.string(2))
                        pushStates()
                        if (msg.string(2).isNotBlank()) CommandRouter.run(context, JSONObject().put("action", "show_popup"))
                    }
                }
                BUTTON_CMD -> buttonKeys[msg.fixed32(1)]?.let { id ->
                    if (id.startsWith("remote_")) {
                        CommandRouter.run(context, JSONObject().put("action", "key").put("key", id.removePrefix("remote_")))
                    } else {
                        CommandRouter.run(context, JSONObject().put("action", id))
                    }
                }
                EXECUTE_SERVICE -> executeService(msg)
                CAMERA_REQ -> sendScreenshot()
                else -> Unit // logs, HA states, time, etc.: not used
            }
        }

        private fun deviceInfo() = ProtoWriter()
            .string(2, deviceName)
            .string(3, stableMac())
            .string(4, ESPHOME_VERSION)
            .string(5, BuildConfig.VERSION_NAME)
            .string(6, Build.MODEL)
            .string(8, "tsasystems.ha_tv_hub")
            .string(9, BuildConfig.VERSION_NAME)
            .uint32(10, Prefs.adminPort.coerceAtLeast(0)) // HA's "Visit" link opens the admin page
            .string(12, Build.MANUFACTURER)
            .string(13, friendlyName)
            .uint32(17, if (Prefs.voiceEnabled) VOICE_FEATURES else 0)
            .bool(19, true) // api_encryption_supported
            .bool(26, EncryptionKey.get() == null) // api_encryption_provisionable

        private fun handleMediaCommand(msg: ProtoReader) {
            val own = uk.co.tsasystems.tvhub.media.UrlPlayer
            val watcher = uk.co.tsasystems.tvhub.media.MediaWatcher
            fun transport(action: String) {
                if (own.active) {
                    when (action) { "play" -> own.resume(); "pause" -> own.pause(); "stop" -> own.stop() }
                } else if (!watcher.command(action)) {
                    RemoteKeys.send(context, if (action == "play" || action == "pause") "play_pause" else action)
                }
            }
            if (msg.bool(6)) {
                own.play(msg.string(7), msg.bool(8) && msg.bool(9))
            } else if (msg.bool(4)) {
                CommandRouter.handleSet(context, "volume", (msg.float(5) * 100f).toString())
            } else if (msg.bool(2)) {
                val am = context.getSystemService(android.media.AudioManager::class.java)
                when (msg.varint(3).toInt()) {
                    0 -> transport("play")
                    1 -> transport("pause")
                    2 -> transport("stop")
                    3 -> am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)
                    4 -> am?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_UNMUTE, 0)
                    5 -> if (own.active) transport(if (own.state.value == uk.co.tsasystems.tvhub.media.UrlPlayer.State.PLAYING) "pause" else "play")
                    else if (!watcher.command("play_pause")) RemoteKeys.send(context, "play_pause")
                    6 -> RemoteKeys.send(context, "volume_up")
                    7 -> RemoteKeys.send(context, "volume_down")
                    12 -> uk.co.tsasystems.tvhub.service.PowerControl.turnOn(context)
                    13 -> uk.co.tsasystems.tvhub.service.PowerControl.turnOff()
                }
            }
            pushStates()
        }

        /** Home Assistant's Screenshot camera: what's on the TV now, as a JPEG, in chunks. */
        private fun sendScreenshot() {
            val svc = uk.co.tsasystems.tvhub.access.HubAccessibilityService.instance
            if (svc == null) {
                send(CAMERA_IMAGE, ProtoWriter().fixed32(1, kScreenshot).bool(3, true))
                return
            }
            svc.screenshot { bmp ->
                val jpeg = if (bmp == null) ByteArray(0) else {
                    val w = minOf(bmp.width, 1280)
                    val scaled = if (bmp.width > w) android.graphics.Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true) else bmp
                    ByteArrayOutputStream().also { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
                }
                if (jpeg.isEmpty()) {
                    send(CAMERA_IMAGE, ProtoWriter().fixed32(1, kScreenshot).bool(3, true))
                    return@screenshot
                }
                val chunk = 32 * 1024
                var off = 0
                while (off < jpeg.size) {
                    val end = minOf(off + chunk, jpeg.size)
                    send(CAMERA_IMAGE, ProtoWriter().fixed32(1, kScreenshot).bytes(2, jpeg.copyOfRange(off, end)).bool(3, end == jpeg.size))
                    off = end
                }
            }
        }

        /** API 1.15 capabilities: voice features (as in DeviceInfo) and Sendspin pairing. */
        private fun capabilities(): ProtoWriter {
            val w = ProtoWriter()
            if (Prefs.voiceEnabled) w.message(2, ProtoWriter().uint32(1, VOICE_FEATURES))
            if (uk.co.tsasystems.tvhub.sendspin.Sendspin.enabled) {
                w.message(6, ProtoWriter().uint32(1, 1).string(2, uk.co.tsasystems.tvhub.sendspin.Sendspin.clientId))
            }
            return w
        }

        /** The Sendspin pairing token, only over an encrypted connection. */
        private fun sendspinToken(): ProtoWriter {
            val ss = uk.co.tsasystems.tvhub.sendspin.Sendspin
            return when {
                !ss.enabled -> ProtoWriter().enumValue(1, 3)
                EncryptionKey.get() == null -> ProtoWriter().enumValue(1, 2)
                else -> ProtoWriter().enumValue(1, 1).string(2, ss.pairingToken)
            }
        }

        private fun listEntities() {
            fun base(objectId: String, name: String, icon: String) = ProtoWriter()
                .string(1, objectId)
                .fixed32(2, keyFor(objectId))
                .string(3, name)

            send(LIST_TEXT_SENSOR, base("foreground_app", "Foreground app", "").string(5, "mdi:application"))
            send(
                LIST_TEXT_SENSOR,
                base("admin_url", "Admin page", "").string(5, "mdi:web").enumValue(7, 2), // entity_category = diagnostic
            )
            send(LIST_BINARY_SENSOR, base("screen", "Screen", "").string(5, "power"))
            send(LIST_MEDIA_PLAYER, base("media", "Media", "").string(5, "mdi:television-play").bool(8, true).uint32(11, MEDIA_FEATURES))
            send(LIST_TEXT_SENSOR, base("media_title", "Media title", "").string(5, "mdi:music-note"))
            send(LIST_TEXT_SENSOR, base("media_artist", "Media artist", "").string(5, "mdi:account-music"))
            send(LIST_TEXT_SENSOR, base("media_app", "Media app", "").string(5, "mdi:application-outline"))
            send(
                LIST_EVENT,
                base("remote_button", "Remote button", "")
                    .string(5, "mdi:remote")
                    .string(8, "button")
                    .strings(9, uk.co.tsasystems.tvhub.remote.RemoteButtons.EVENT_TYPES),
            )
            send(
                LIST_TEXT_SENSOR,
                base("missing_permissions", "Missing permissions", "").string(5, "mdi:shield-alert-outline").enumValue(7, 2),
            )
            send(LIST_SWITCH, base("power", "Power", "").string(5, "mdi:television").string(9, "switch"))
            send(
                LIST_SWITCH,
                base("stay_connected", "Stay connected in standby", "").string(5, "mdi:lan-connect").enumValue(8, 1),
            )
            send(LIST_SWITCH, base("screensaver", "Screensaver", "").string(5, "mdi:fireplace"))
            send(LIST_SWITCH, base("screensaver_now_playing", "Screensaver now playing", "").string(5, "mdi:music-box-outline").enumValue(8, 1))
            send(
                LIST_SELECT,
                base("screensaver_now_playing_position", "Screensaver now playing position", "").string(5, "mdi:arrange-bring-to-front")
                    .strings(6, uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.POSITIONS.values.toList()).enumValue(8, 1),
            )
            if (!BuildConfig.PLAY_STORE) send(LIST_UPDATE, base("app_update", "App update", "").enumValue(7, 1).string(8, "firmware"))
            if (Prefs.voiceEnabled) {
                send(LIST_SWITCH, base("wake_word", "Wake word", "").string(5, "mdi:account-voice"))
            }
            send(
                LIST_NUMBER,
                base("volume", "Volume", "")
                    .string(5, "mdi:volume-high")
                    .float(6, 0f).float(7, 100f).float(8, 1f)
                    .string(11, "%")
                    .enumValue(12, 2),
            )
            send(LIST_TEXT, base("popup_title", "Pop-up title", "").string(5, "mdi:format-title").uint32(9, 120))
            send(LIST_TEXT, base("popup_message", "Pop-up message", "").string(5, "mdi:message-text").uint32(9, 255))
            send(
                LIST_NUMBER,
                base("popup_seconds", "Pop-up duration", "")
                    .string(5, "mdi:timer-outline")
                    .float(6, 3f).float(7, 600f).float(8, 1f)
                    .string(11, "s")
                    .enumValue(12, 1),
            )
            send(LIST_SELECT, base("launch_app", "Launch app", "").string(5, "mdi:apps").strings(6, appLabels()))
            send(LIST_SELECT, base("dashboard", "Dashboard", "").string(5, "mdi:view-dashboard").strings(6, dashboardNames()))
            uk.co.tsasystems.tvhub.overlay.CameraCatalog.refresh()
            send(
                LIST_SELECT,
                base("show_camera", "Show camera", "").string(5, "mdi:cctv")
                    .strings(6, uk.co.tsasystems.tvhub.overlay.CameraCatalog.options()),
            )
            send(LIST_TEXT, base("open_url", "Open URL", "").string(5, "mdi:web").uint32(9, 255))
            send(LIST_SWITCH, base("kiosk_mode", "Kiosk mode", "").string(5, "mdi:lock-outline"))
            send(LIST_TEXT, base("kiosk_page", "Kiosk page", "").string(5, "mdi:view-dashboard-edit-outline").uint32(9, 255).enumValue(7, 1))
            send(LIST_TEXT_SENSOR, base("current_page", "Current page", "").string(5, "mdi:web-box"))
            send(LIST_CAMERA, base("screenshot", "Screenshot", "").string(6, "mdi:monitor-screenshot"))
            send(
                LIST_EVENT,
                base("notification_action", "Notification action", "")
                    .string(5, "mdi:gesture-tap-button")
                    .strings(9, listOf("action", "dismissed")),
            )
            for ((id, name, icon) in RemoteKeys.KEYS) {
                send(LIST_BUTTON, base("remote_$id", name, "").string(5, icon))
            }
            for ((id, name, icon) in extraButtons) {
                if (id == "voice_talk" && !Prefs.voiceEnabled) continue
                send(LIST_BUTTON, base(id, name, "").string(5, icon))
            }
            for (s in services) {
                val w = ProtoWriter().string(1, s.name).fixed32(2, keyFor("service_${s.name}"))
                for ((argName, argType) in s.args) {
                    w.message(3, ProtoWriter().string(1, argName).enumValue(2, argType))
                }
                send(LIST_SERVICES, w)
            }
            send(LIST_DONE, ByteArray(0))
        }

        fun sendStates() {
            val pkg = DeviceState.foregroundPackage.value
            val label = AppCatalog.labelFor(context, pkg) ?: "Unknown"
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kForeground).string(2, label))
            val ip = uk.co.tsasystems.tvhub.core.Net.localIp(context)
            val adminUrl = if (ip != null && Prefs.adminPort > 0) "http://$ip:${Prefs.adminPort}" else ""
            send(
                TEXT_SENSOR_STATE,
                if (adminUrl.isNotEmpty()) ProtoWriter().fixed32(1, kAdminUrl).string(2, adminUrl)
                else ProtoWriter().fixed32(1, kAdminUrl).bool(3, true),
            )
            send(BINARY_SENSOR_STATE, ProtoWriter().fixed32(1, kScreen).bool(2, DeviceState.screenOn.value))
            send(SWITCH_STATE, ProtoWriter().fixed32(1, kScreensaver).bool(2, DeviceState.screensaverActive.value))
            uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.load().let { ss ->
                send(SWITCH_STATE, ProtoWriter().fixed32(1, kSsMusic).bool(2, ss.showMusic))
                send(SELECT_STATE, ProtoWriter().fixed32(1, kSsMusicPos).string(2, uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig.POSITIONS[ss.musicPosition] ?: "Bottom left"))
            }
            send(SWITCH_STATE, ProtoWriter().fixed32(1, kPower).bool(2, DeviceState.screenOn.value))
            send(SWITCH_STATE, ProtoWriter().fixed32(1, kStayConnected).bool(2, uk.co.tsasystems.tvhub.service.PowerControl.stayConnected))
            val np = uk.co.tsasystems.tvhub.media.MediaWatcher.now.value
            val own = uk.co.tsasystems.tvhub.media.UrlPlayer.state.value
            val mpState = when {
                own == uk.co.tsasystems.tvhub.media.UrlPlayer.State.ANNOUNCING -> 4
                own == uk.co.tsasystems.tvhub.media.UrlPlayer.State.PLAYING -> 2
                own == uk.co.tsasystems.tvhub.media.UrlPlayer.State.PAUSED -> 3
                !DeviceState.screenOn.value -> 5
                np.state == uk.co.tsasystems.tvhub.media.NowPlaying.State.PLAYING -> 2
                np.state == uk.co.tsasystems.tvhub.media.NowPlaying.State.PAUSED -> 3
                else -> 1
            }
            val am = context.getSystemService(android.media.AudioManager::class.java)
            send(
                MEDIA_PLAYER_STATE,
                ProtoWriter().fixed32(1, kMedia).enumValue(2, mpState)
                    .float(3, (DeviceState.volumePercent.value ?: 0) / 100f)
                    .bool(4, am?.isStreamMute(android.media.AudioManager.STREAM_MUSIC) == true),
            )
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kMediaTitle).string(2, np.title.take(250)))
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kMediaArtist).string(2, np.artist.take(250)))
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kMediaApp).string(2, np.appLabel.take(250)))
            val missing = uk.co.tsasystems.tvhub.setup.Permissions.all
                .filter { !runCatching { it.granted(context) }.getOrDefault(false) }
                .joinToString(", ") { it.title }
                .ifBlank { "None" }
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kMissing).string(2, missing.take(250)))
            if (!BuildConfig.PLAY_STORE) {
                val up = uk.co.tsasystems.tvhub.update.Updater.state.value
                val latest = up.latest?.takeIf { up.available }
                send(
                    UPDATE_STATE,
                    ProtoWriter().fixed32(1, kUpdate)
                        .bool(3, up.downloading)
                        .bool(4, up.downloading)
                        .float(5, up.progress.toFloat())
                        .string(6, BuildConfig.VERSION_NAME)
                        .string(7, latest?.versionName ?: BuildConfig.VERSION_NAME)
                        .string(8, "HA TV Hub")
                        .string(9, latest?.notes?.take(250) ?: "")
                        .string(10, latest?.pageUrl ?: "https://github.com/tobiadesiji/ha-tv-hub/releases"),
                )
            }
            if (Prefs.voiceEnabled) send(SWITCH_STATE, ProtoWriter().fixed32(1, kWakeWord).bool(2, Prefs.wakeWordEnabled))
            send(TEXT_STATE, ProtoWriter().fixed32(1, kPopupTitle).string(2, Prefs.getRaw("popup_title")))
            send(SWITCH_STATE, ProtoWriter().fixed32(1, kKiosk).bool(2, uk.co.tsasystems.tvhub.kiosk.Kiosk.enabled))
            send(TEXT_STATE, ProtoWriter().fixed32(1, kKioskPage).string(2, uk.co.tsasystems.tvhub.kiosk.Kiosk.page))
            send(TEXT_SENSOR_STATE, ProtoWriter().fixed32(1, kCurrentPage).string(2, uk.co.tsasystems.tvhub.web.WebActivity.currentUrl.take(250)))
            send(TEXT_STATE, ProtoWriter().fixed32(1, kPopupMessage).string(2, Prefs.getRaw("popup_message")))
            send(NUMBER_STATE, ProtoWriter().fixed32(1, kPopupSeconds).float(2, (Prefs.getRaw("popup_seconds").toIntOrNull() ?: 15).toFloat()))
            val vol = DeviceState.volumePercent.value
            send(
                NUMBER_STATE,
                if (vol != null) ProtoWriter().fixed32(1, kVolume).float(2, vol.toFloat())
                else ProtoWriter().fixed32(1, kVolume).bool(3, true),
            )
            val labels = appLabels()
            send(
                SELECT_STATE,
                if (label in labels) ProtoWriter().fixed32(1, kLaunchApp).string(2, label)
                else ProtoWriter().fixed32(1, kLaunchApp).bool(3, true),
            )
            send(SELECT_STATE, ProtoWriter().fixed32(1, kDashboard).bool(3, true))
            send(SELECT_STATE, ProtoWriter().fixed32(1, kShowCamera).string(2, uk.co.tsasystems.tvhub.overlay.CameraCatalog.showing))
            send(TEXT_STATE, ProtoWriter().fixed32(1, kOpenUrl).bool(3, true))
        }

        private fun executeService(msg: ProtoReader) {
            val service = serviceByKey[msg.fixed32(1)] ?: return
            val args = msg.messages(2)
            fun str(i: Int) = args.getOrNull(i)?.string(4) ?: ""
            fun int(i: Int): Int = args.getOrNull(i)?.let { a ->
                if (a.fields.containsKey(5)) a.sint32(5) else a.varint(2).toInt()
            } ?: 0

            val cmd = when (service.name) {
                "send_key" -> JSONObject().put("action", "key").put("key", str(0))
                "type_text" -> JSONObject().put("action", "type_text").put("text", str(0))
                "launch_app" -> JSONObject().put("action", "launch_app").put("app", str(0))
                "open_url" -> JSONObject().put("action", "open_url").put("url", str(0))
                "open_dashboard" -> JSONObject().put("action", "open_dashboard").put("path", str(0))
                "notify" -> JSONObject().put("action", "notify").put("title", str(0)).put("message", str(1))
                    .put("duration", int(2).takeIf { it > 0 } ?: 8)
                "show_camera" -> JSONObject().put("action", "camera").put("stream", str(0)).put("title", str(1))
                    .put("duration", int(2).takeIf { it > 0 } ?: 60)
                "command" -> runCatching { JSONObject(str(0)) }.getOrNull()
                "listen" -> JSONObject().put("action", "voice_talk")
                else -> null
            } ?: return
            CommandRouter.run(context, cmd)
        }
    }
}
