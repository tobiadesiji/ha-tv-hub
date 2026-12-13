package uk.co.tsasystems.tvhub.core

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.util.Locale
import java.util.UUID

/**
 * All user settings. Values can be set from the on-TV settings screen, or over ADB
 * through [uk.co.tsasystems.tvhub.service.ProvisionReceiver] using the same keys.
 */
object Prefs {
    const val HA_URL = "ha_url"
    const val HA_TOKEN = "ha_token"
    const val MQTT_HOST = "mqtt_host"
    const val MQTT_PORT = "mqtt_port"
    const val MQTT_USER = "mqtt_user"
    const val MQTT_PASS = "mqtt_pass"
    const val MQTT_TLS = "mqtt_tls"
    const val DEVICE_NAME = "device_name"
    const val NODE_ID = "node_id"
    const val CAMERA_URL_TEMPLATE = "camera_url_template"
    const val LAUNCHER_CONFIG_URL = "launcher_config_url"
    const val SCREENSAVER_MODE = "screensaver_mode"
    const val SCREENSAVER_URL = "screensaver_url"
    const val WEATHER_ENTITY = "weather_entity"
    const val HOME_OVERRIDE = "home_override"
    const val LAUNCHER_CONFIG_JSON = "launcher_config_json"
    const val INTEGRATION = "integration"
    const val ADMIN_PORT = "admin_port"
    const val VOICE_ENABLED = "voice_enabled"
    const val WAKE_WORD_ENABLED = "wake_word_enabled"
    const val WAKE_WORD = "wake_word"
    const val WAKE_WORDS = "wake_words"
    const val WAKE_SENSITIVITY = "wake_sensitivity"
    const val VOICE_REMOTE_KEY = "voice_remote_key"
    const val VOICE_CHIME = "voice_chime"
    const val UPDATE_CHANNEL = "update_channel"
    const val AUTO_UPDATE = "auto_update"
    const val REMOTE_EVENTS = "remote_events"
    const val REMOTE_CAPTURE = "remote_capture"
    const val DASHBOARD_KIOSK = "dashboard_kiosk"
    const val DASHBOARD_ZOOM = "dashboard_zoom"

    /** Keys that can be provisioned/edited (string form). */
    val EDITABLE_KEYS = listOf(
        HA_URL, HA_TOKEN, MQTT_HOST, MQTT_PORT, MQTT_USER, MQTT_PASS, MQTT_TLS,
        DEVICE_NAME, NODE_ID, CAMERA_URL_TEMPLATE, LAUNCHER_CONFIG_URL,
        SCREENSAVER_MODE, SCREENSAVER_URL, WEATHER_ENTITY, HOME_OVERRIDE, INTEGRATION, ADMIN_PORT,
        VOICE_ENABLED, WAKE_WORD_ENABLED, WAKE_WORD, WAKE_WORDS, WAKE_SENSITIVITY, VOICE_REMOTE_KEY, VOICE_CHIME,
        UPDATE_CHANNEL, AUTO_UPDATE, REMOTE_EVENTS, REMOTE_CAPTURE, DASHBOARD_KIOSK, DASHBOARD_ZOOM,
    )

    private lateinit var sp: SharedPreferences
    private val _changes = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Emits the key of every setting that changes. */
    val changes: SharedFlow<String> = _changes

    /** The name the TV was given in its own settings (Settings > System > About > Device name). */
    private var systemName = ""

    fun init(context: Context) {
        sp = context.applicationContext.getSharedPreferences("tvhub", Context.MODE_PRIVATE)
        systemName = runCatching {
            android.provider.Settings.Global.getString(context.contentResolver, "device_name")
        }.getOrNull()?.trim().orEmpty().takeUnless { it.equals(Build.MODEL, ignoreCase = true) }.orEmpty()
        if (!sp.contains(NODE_ID)) {
            val id = slug(deviceName).ifBlank { "tv" } + "_" + UUID.randomUUID().toString().take(4)
            sp.edit().putString(NODE_ID, id)
                .putString(HOME_OVERRIDE, "false")
                .putString(LAUNCHER_CONFIG_JSON, """{"theme":"dusk"}""")
                .putString("sendspin_unpaired_access", "false")
                .apply()
        }
    }

    private fun str(key: String, def: String = "") = sp.getString(key, def) ?: def

    private fun put(key: String, value: String) {
        sp.edit().putString(key, value).apply()
        _changes.tryEmit(key)
    }

    /** Rotate web sessions and persist both halves of a phone pairing in one edit. */
    @Synchronized
    fun pair(server: String, token: String) {
        require(token.isNotBlank())
        val editor = sp.edit().putString(HA_URL, server).putString(HA_TOKEN, token)
            .remove("admin_secret")
        if (haUrl.isNotBlank() && haUrl != server) {
            // A broker inferred from the old server must not inherit its credentials.
            if (str(MQTT_HOST).isBlank()) editor.remove(MQTT_USER).remove(MQTT_PASS)
        }
        editor.apply()
        _changes.tryEmit(HA_URL)
        _changes.tryEmit(HA_TOKEN)
    }

    var haUrl: String
        get() = str(HA_URL).trim().trimEnd('/')
        set(v) = put(HA_URL, v.trim().trimEnd('/'))

    var haToken: String
        get() = str(HA_TOKEN).trim()
        set(v) = put(HA_TOKEN, v.trim())

    var mqttHost: String
        get() = str(MQTT_HOST).trim().ifBlank { Uri.parse(haUrl).host ?: "" }
        set(v) = put(MQTT_HOST, v.trim())

    var mqttPort: Int
        get() = str(MQTT_PORT, "1883").toIntOrNull() ?: 1883
        set(v) = put(MQTT_PORT, v.toString())

    var mqttUser: String
        get() = str(MQTT_USER)
        set(v) = put(MQTT_USER, v)

    var mqttPass: String
        get() = str(MQTT_PASS)
        set(v) = put(MQTT_PASS, v)

    var mqttTls: Boolean
        get() = str(MQTT_TLS, "false").toBooleanStrictOrNull() ?: false
        set(v) = put(MQTT_TLS, v.toString())

    var deviceName: String
        get() = str(DEVICE_NAME).ifBlank { systemName.ifBlank { "${Build.MODEL} TV Hub" } }
        set(v) = put(DEVICE_NAME, v.trim())

    /** Stable id used in MQTT topics and HA unique_ids, e.g. "living_room_tv_ab12". */
    var nodeId: String
        get() = str(NODE_ID).ifBlank { "tv" }
        set(v) = put(NODE_ID, slug(v).ifBlank { nodeId })

    /**
     * Camera stream URL. `{stream}` is replaced by the go2rtc stream name and `{ha_host}` by the
     * host of the Home Assistant URL. Default is go2rtc's RTSP server.
     */
    var cameraUrlTemplate: String
        get() = str(CAMERA_URL_TEMPLATE).ifBlank { "rtsp://{ha_host}:8554/{stream}" }
        set(v) = put(CAMERA_URL_TEMPLATE, v.trim())

    var launcherConfigUrl: String
        get() = str(LAUNCHER_CONFIG_URL).trim()
        set(v) = put(LAUNCHER_CONFIG_URL, v.trim())

    /** "clock", "url" or "dashboard". */
    var screensaverMode: String
        get() = str(SCREENSAVER_MODE, "clock").ifBlank { "clock" }
        set(v) = put(SCREENSAVER_MODE, v.trim().lowercase(Locale.ROOT))

    /** For mode "url": any web page. For mode "dashboard": an HA path such as /lovelace/xmas. */
    var screensaverUrl: String
        get() = str(SCREENSAVER_URL).trim()
        set(v) = put(SCREENSAVER_URL, v.trim())

    var weatherEntity: String
        get() = str(WEATHER_ENTITY).trim()
        set(v) = put(WEATHER_ENTITY, v.trim())

    /** Catch the remote's Home button (needs the accessibility service). */
    var homeOverride: Boolean
        get() = str(HOME_OVERRIDE, "true").toBooleanStrictOrNull() ?: true
        set(v) = put(HOME_OVERRIDE, v.toString())

    var launcherConfigJson: String
        get() = str(LAUNCHER_CONFIG_JSON)
        set(v) = put(LAUNCHER_CONFIG_JSON, v)

    fun getRaw(key: String): String = str(key)

    /** Every stored value, secrets and identity included: only for moving to a reinstall over ADB. */
    fun dumpAll(): org.json.JSONObject {
        val o = org.json.JSONObject()
        for ((k, v) in sp.all) if (v is String) o.put(k, v)
        return o
    }

    /** Replaces all stored values with a [dumpAll] result. */
    fun restoreAll(o: org.json.JSONObject) {
        val e = sp.edit().clear()
        for (k in o.keys()) e.putString(k, o.optString(k))
        e.commit()
    }

    /** For values the app manages itself (not user settings): no change event. */
    fun setInternal(key: String, value: String) {
        sp.edit().putString(key, value).apply()
    }

    /**
     * How the TV shows up in Home Assistant: "esphome" (ESPHome integration, no broker),
     * "mqtt" (MQTT discovery), "both", or "none" (local controls only). Default: ESPHome, plus MQTT if an MQTT login was set.
     */
    var integration: String
        get() = str(INTEGRATION).trim().lowercase().ifBlank { if (mqttUser.isBlank()) "esphome" else "both" }
        set(v) = put(INTEGRATION, v.trim().lowercase())

    private fun bool(key: String, def: Boolean) = str(key, def.toString()).toBooleanStrictOrNull() ?: def

    /** Voice assistant (Assist satellite over ESPHome). */
    var voiceEnabled: Boolean
        get() = bool(VOICE_ENABLED, true)
        set(v) = put(VOICE_ENABLED, v.toString())

    /** Always-on wake word listening on the TV's microphone. */
    var wakeWordEnabled: Boolean
        get() = bool(WAKE_WORD_ENABLED, true)
        set(v) = put(WAKE_WORD_ENABLED, v.toString())

    /**
     * Active wake word model ids (at most two), as chosen in Home Assistant's Wake word selects.
     * Bundled: okay_nabu, hey_jarvis, hey_mycroft, alexa; others are custom models from HA.
     */
    var wakeWords: List<String>
        get() = when (val v = str(WAKE_WORDS)) {
            "" -> listOf(str(WAKE_WORD).ifBlank { "okay_nabu" })
            "none" -> emptyList()
            else -> v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(2)
        }
        set(v) = put(WAKE_WORDS, v.distinct().take(2).joinToString(",").ifBlank { "none" })

    /** The first active wake word (kept for older settings and exports). */
    var wakeWord: String
        get() = wakeWords.firstOrNull() ?: "okay_nabu"
        set(v) { wakeWords = listOf(v.trim()) }

    /** -10..+10: higher triggers more easily. */
    var wakeSensitivity: Int
        get() = (str(WAKE_SENSITIVITY, "0").toIntOrNull() ?: 0).coerceIn(-10, 10)
        set(v) = put(WAKE_SENSITIVITY, v.coerceIn(-10, 10).toString())

    /** Use the remote's voice/search button for push-to-talk instead of Google. */
    var voiceRemoteKey: Boolean
        get() = bool(VOICE_REMOTE_KEY, false)
        set(v) = put(VOICE_REMOTE_KEY, v.toString())

    var voiceChime: Boolean
        get() = bool(VOICE_CHIME, true)
        set(v) = put(VOICE_CHIME, v.toString())

    /** "stable" (published releases) or "beta" (every change). */
    var updateChannel: String
        get() = str(UPDATE_CHANNEL).takeIf { it == "stable" || it == "beta" } ?: uk.co.tsasystems.tvhub.BuildConfig.UPDATE_CHANNEL
        set(v) = put(UPDATE_CHANNEL, if (v == "stable") "stable" else "beta")

    /** Install updates by itself while the TV is idle. */
    var autoUpdate: Boolean
        get() = bool(AUTO_UPDATE, false)
        set(v) = put(AUTO_UPDATE, v.toString())

    /** Hide Home Assistant's header and sidebar on dashboards shown on the TV. */
    /**
     * How large Home Assistant dashboards are drawn, in percent (100 = as the TV reports its screen).
     * Lower values give the page more room, so a dashboard can fit more columns.
     */
    var dashboardZoom: Int
        get() = str(DASHBOARD_ZOOM, "100").toIntOrNull()?.coerceIn(40, 150) ?: 100
        set(v) = put(DASHBOARD_ZOOM, v.coerceIn(40, 150).toString())

    var dashboardKiosk: Boolean
        get() = bool(DASHBOARD_KIOSK, true)
        set(v) = put(DASHBOARD_KIOSK, v.toString())

    /** Send remote button presses to Home Assistant (needs the accessibility service). */
    var remoteEvents: Boolean
        get() = bool(REMOTE_EVENTS, false)
        set(v) = put(REMOTE_EVENTS, v.toString())

    /** Buttons that only go to Home Assistant, e.g. "red,green,yellow,blue". */
    var remoteCapture: Set<String>
        get() = str(REMOTE_CAPTURE).split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        set(v) = put(REMOTE_CAPTURE, v.joinToString(","))

    /** Remote admin web page port; 0 turns it off. */
    val adminPort: Int get() = str(ADMIN_PORT, "8124").toIntOrNull() ?: 8124

    /** The value in use for a setting, defaults included (for display). */
    fun effective(key: String): String = when (key) {
        NODE_ID -> nodeId
        MQTT_PORT -> mqttPort.toString()
        HOME_OVERRIDE -> homeOverride.toString()
        SCREENSAVER_MODE -> screensaverMode
        INTEGRATION -> integration
        DEVICE_NAME -> deviceName
        CAMERA_URL_TEMPLATE -> cameraUrlTemplate
        ADMIN_PORT -> adminPort.toString()
        MQTT_TLS -> mqttTls.toString()
        VOICE_ENABLED -> voiceEnabled.toString()
        WAKE_WORD_ENABLED -> wakeWordEnabled.toString()
        WAKE_WORD -> wakeWord
        WAKE_WORDS -> wakeWords.joinToString(",")
        WAKE_SENSITIVITY -> wakeSensitivity.toString()
        VOICE_REMOTE_KEY -> voiceRemoteKey.toString()
        VOICE_CHIME -> voiceChime.toString()
        UPDATE_CHANNEL -> updateChannel
        AUTO_UPDATE -> autoUpdate.toString()
        REMOTE_EVENTS -> remoteEvents.toString()
        DASHBOARD_KIOSK -> dashboardKiosk.toString()
        DASHBOARD_ZOOM -> dashboardZoom.toString()
        REMOTE_CAPTURE -> remoteCapture.joinToString(",")
        else -> getRaw(key)
    }

    val esphomeEnabled: Boolean get() = integration in setOf("esphome", "both")
    val mqttEnabled: Boolean get() = integration in setOf("mqtt", "both")

    /** Sets a value by key, as given by ADB provisioning or the settings screen. */
    fun setRaw(key: String, value: String) {
        when (key) {
            HA_URL -> haUrl = value
            HA_TOKEN -> haToken = value
            NODE_ID -> nodeId = value
            SCREENSAVER_MODE -> screensaverMode = value
            INTEGRATION -> integration = value
            in EDITABLE_KEYS -> put(key, value.trim())
        }
    }

    val haHost: String get() = Uri.parse(haUrl).host ?: ""

    val haConfigured: Boolean get() = haUrl.isNotBlank() && haToken.isNotBlank()

    val mqttConfigured: Boolean get() = mqttHost.isNotBlank()

    fun slug(s: String): String =
        s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
}
