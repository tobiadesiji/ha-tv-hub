package uk.co.tsasystems.tvhub.admin

import android.app.AppOpsManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.BuildConfig
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Net
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaAuth
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import uk.co.tsasystems.tvhub.remote.RemoteKeys
import uk.co.tsasystems.tvhub.screensaver.ScreensaverConfig
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Remote admin: a web page served by the TV (default port 8124) to see and change everything from a
 * computer or phone. Sign-in is with a Home Assistant administrator account (HA's own login page), so
 * there is no separate password. Pairing is initiated on the TV.
 */
class AdminServer(private val context: Context, port: Int) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "AdminServer"
        private const val COOKIE = "tvhub_admin"
        private const val SESSION_SECONDS = 8 * 3600

        @Volatile
        var current: AdminServer? = null
            private set
    }

    private data class Pending(val clientId: String, val server: String, val created: Long)

    private val pending = ConcurrentHashMap<String, Pending>()
    private val startedAt = SystemClock.elapsedRealtime()

    fun startServer() {
        start(15_000, false)
        current = this
        Log.i(TAG, "Remote admin on port $listeningPort")
    }

    fun stopServer() {
        if (current === this) current = null
        stop()
    }

    // ------------------------------------------------------------------ routing

    override fun serve(session: IHTTPSession): Response = try {
        route(session)
    } catch (e: SecurityException) {
        json(Response.Status.UNAUTHORIZED, JSONObject().put("error", e.message ?: "Sign in first"))
    } catch (e: IllegalArgumentException) {
        json(Response.Status.BAD_REQUEST, JSONObject().put("error", e.message ?: "Bad request"))
    } catch (e: Exception) {
        Log.w(TAG, "Request failed: ${session.uri}", e)
        json(Response.Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: e.javaClass.simpleName))
    }

    private fun route(s: IHTTPSession): Response {
        val uri = s.uri
        return when {
            uri == "/" || uri == "/index.html" -> asset("index.html", "text/html; charset=utf-8", noStore = true)
            uri.startsWith("/static/") -> {
                val name = uri.removePrefix("/static/")
                require(name.matches(Regex("[a-z0-9_.-]+"))) { "Bad file name" }
                val type = when {
                    name.endsWith(".js") -> "application/javascript; charset=utf-8"
                    name.endsWith(".css") -> "text/css; charset=utf-8"
                    name.endsWith(".svg") -> "image/svg+xml"
                    name.endsWith(".woff2") -> "font/woff2"
                    name.endsWith(".txt") -> "text/plain; charset=utf-8"
                    else -> "application/octet-stream"
                }
                // The icon name map is shared with the TV's launcher.
                if (name == "mdi-map.txt") asset(name, type, root = "mdi/") else asset(name, type)
            }
            uri == "/auth/login" -> login(s)
            uri == "/auth/callback" -> callback(s)
            uri == "/auth/logout" -> logout()
            uri.startsWith("/api/") -> api(s, uri.removePrefix("/api/"))
            else -> NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
    }

    private fun api(s: IHTTPSession, path: String): Response {
        val user = sessionUser(s) ?: throw SecurityException("Sign in first")
        if (s.method == Method.POST) {
            // Custom header: a cross-site form or image can't send it, so this blocks CSRF.
            if (s.headers["x-tvhub"] != "1") throw SecurityException("Missing request header")
        }
        val body: JSONObject = if (s.method == Method.POST) readJson(s) else JSONObject()
        val q = s.parameters.mapValues { it.value.firstOrNull() ?: "" }

        return when (s.method to path) {
            Method.GET to "session" -> json(JSONObject().put("user", user))
            Method.GET to "status" -> json(status(user))
            Method.GET to "screenshot" -> screenshot(q["w"]?.toIntOrNull() ?: 960)
            Method.POST to "key" -> {
                val keys = body.optJSONArray("keys")
                val list = if (keys != null) (0 until keys.length()).map { keys.optString(it) } else listOf(body.optString("key"))
                CommandRouter.run(context, JSONObject().put("action", "key").put("keys", JSONArray(list)))
                ok()
            }
            Method.POST to "text" -> {
                CommandRouter.run(context, JSONObject().put("action", "type_text").put("text", body.optString("text")).put("append", body.optBoolean("append")))
                ok()
            }
            Method.POST to "command" -> {
                CommandRouter.run(context, body)
                ok()
            }
            Method.GET to "apps" -> json(apps())
            Method.GET to "apps/icon" -> appIcon(q["pkg"] ?: "")
            Method.GET to "settings" -> json(settings())
            Method.POST to "settings" -> {
                applySettings(body)
                json(settings())
            }
            Method.GET to "launcher" -> {
                val raw = JSONObject(Prefs.launcherConfigJson.ifBlank { "{}" })
                // The sections as the TV shows them, including ones added in newer versions.
                val effective = runCatching { uk.co.tsasystems.tvhub.core.LauncherConfig.parse(raw.toString()).sections }.getOrNull()
                if (effective != null) raw.put("sections", JSONArray(effective))
                json(raw)
            }
            Method.POST to "launcher" -> {
                saveLauncher(body)
                ok()
            }
            Method.GET to "screensaver" -> json(ScreensaverConfig.load().toJson())
            Method.POST to "screensaver" -> {
                ScreensaverConfig.save(body)
                uk.co.tsasystems.tvhub.screensaver.ScreensaverActivity.refresh()
                uk.co.tsasystems.tvhub.esphome.EspHomeServer.current?.pushStates()
                json(ScreensaverConfig.load().toJson())
            }
            Method.GET to "voice" -> json(voiceStatus())
            Method.POST to "voice" -> {
                body.optBoolean("enabled").let { if (body.has("enabled")) Prefs.voiceEnabled = it }
                if (body.has("wake_word_enabled")) Prefs.wakeWordEnabled = body.optBoolean("wake_word_enabled")
                if (body.has("sensitivity")) Prefs.wakeSensitivity = body.optInt("sensitivity")
                if (body.has("remote_key")) Prefs.voiceRemoteKey = body.optBoolean("remote_key")
                if (body.has("chime")) Prefs.voiceChime = body.optBoolean("chime")
                json(voiceStatus())
            }
            Method.GET to "remote" -> json(remoteJson())
            Method.POST to "remote" -> {
                if (body.has("events")) Prefs.remoteEvents = body.optBoolean("events")
                body.optJSONArray("capture")?.let { a ->
                    val valid = uk.co.tsasystems.tvhub.remote.RemoteButtons.BUTTONS.keys
                    Prefs.remoteCapture = (0 until a.length()).map { a.optString(it) }.filter { it in valid }.toSet()
                }
                json(remoteJson())
            }
            Method.GET to "update" -> json(uk.co.tsasystems.tvhub.update.Updater.toJson())
            Method.POST to "update" -> {
                if (BuildConfig.PLAY_STORE) throw SecurityException("Updates are managed by Google Play")
                if (body.has("channel")) Prefs.updateChannel = body.optString("channel")
                if (body.has("auto")) Prefs.autoUpdate = body.optBoolean("auto")
                when (body.optString("action")) {
                    "check" -> uk.co.tsasystems.tvhub.update.Updater.check()
                    "install" -> uk.co.tsasystems.tvhub.update.Updater.install()
                }
                json(uk.co.tsasystems.tvhub.update.Updater.toJson())
            }
            Method.GET to "encryption" -> json(
                JSONObject().put("enabled", uk.co.tsasystems.tvhub.esphome.EncryptionKey.get() != null)
                    .put("key", if (q["reveal"] == "1") uk.co.tsasystems.tvhub.esphome.EncryptionKey.base64() else ""),
            )
            Method.POST to "encryption" -> {
                require(body.optString("action") == "generate") { "Unknown action" }
                val key = uk.co.tsasystems.tvhub.esphome.EncryptionKey.generate()
                uk.co.tsasystems.tvhub.esphome.EspHomeServer.current?.restartConnections()
                json(JSONObject().put("enabled", true).put("key", key))
            }
            Method.GET to "voice/assist" -> json(uk.co.tsasystems.tvhub.voice.AssistSettings.load())
            Method.POST to "voice/assist" -> json(uk.co.tsasystems.tvhub.voice.AssistSettings.save(body))
            Method.POST to "voice/talk" -> {
                val action = if (body.optBoolean("stop")) "voice_stop" else "voice_talk"
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    CommandRouter.run(context, JSONObject().put("action", action))
                }
                ok()
            }
            Method.GET to "ha/entities" -> json(haEntities())
            Method.GET to "ha/dashboards" -> json(dashboards())
            Method.GET to "sendspin" -> json(
                uk.co.tsasystems.tvhub.sendspin.Sendspin.statusJson().apply {
                    if (q["reveal"] == "1") put("token", uk.co.tsasystems.tvhub.sendspin.Sendspin.pairingToken)
                },
            )
            Method.POST to "sendspin" -> {
                val ss = uk.co.tsasystems.tvhub.sendspin.Sendspin
                var restart = false
                if (body.has("enabled") && body.optBoolean("enabled") != ss.enabled) {
                    Prefs.setInternal(ss.KEY_ENABLED, body.optBoolean("enabled").toString()); restart = true
                }
                if (body.has("unpaired_access") && body.optBoolean("unpaired_access") != ss.unpairedAccess()) {
                    Prefs.setInternal(ss.KEY_UNPAIRED, body.optBoolean("unpaired_access").toString()); restart = true
                }
                if (body.has("wake_tv")) Prefs.setInternal(ss.KEY_WAKE, body.optBoolean("wake_tv").toString())
                if (body.has("output_delay_ms")) Prefs.setInternal(ss.KEY_DELAY, body.optInt("output_delay_ms").coerceIn(0, 5000).toString())
                if (body.has("server_url") && body.optString("server_url").trim() != Prefs.getRaw(ss.KEY_SERVER)) {
                    Prefs.setInternal(ss.KEY_SERVER, body.optString("server_url").trim()); restart = true
                }
                if (body.optString("action") == "forget") ss.forgetPairings()
                if (restart) ss.restart(context)
                json(ss.statusJson())
            }
            Method.GET to "music" -> json(musicJson())
            Method.POST to "music" -> {
                if (body.has("tv_player")) Prefs.setInternal("ma_tv_player", body.optString("tv_player").trim())
                if (body.has("url")) Prefs.setInternal("ma_url", body.optString("url").trim())
                if (body.has("on_tv")) Prefs.setInternal(uk.co.tsasystems.tvhub.music.MusicAssistant.KEY_ON_TV,
                    if (body.optString("on_tv") == "home") "home" else "player")
                // The token is write-only here: it is never sent back to the page.
                if (body.optBoolean("clear_token")) Prefs.setInternal(uk.co.tsasystems.tvhub.music.MaApi.KEY_TOKEN, "")
                body.optString("token").trim().takeIf { it.isNotBlank() }?.let {
                    Prefs.setInternal(uk.co.tsasystems.tvhub.music.MaApi.KEY_TOKEN, it)
                }
                json(musicJson().apply {
                    if (body.has("token") || body.optBoolean("test")) put("api_status", uk.co.tsasystems.tvhub.music.MaApi.test())
                })
            }
            Method.GET to "kiosk" -> json(kioskJson())
            Method.POST to "kiosk" -> {
                val k = uk.co.tsasystems.tvhub.kiosk.Kiosk
                if (body.has("page")) k.page = body.optString("page")
                body.optString("pin").takeIf { it.isNotBlank() }?.let { k.setPin(it) }
                if (body.has("enabled")) {
                    val on = body.optBoolean("enabled")
                    val was = k.enabled
                    k.enabled = on
                    if (on) CommandRouter.run(context, JSONObject().put("action", "go_to_dashboard"))
                    else if (was) uk.co.tsasystems.tvhub.launcher.LauncherActivity.bringToFront(context)
                }
                uk.co.tsasystems.tvhub.esphome.EspHomeServer.current?.pushStates()
                json(kioskJson())
            }
            Method.GET to "ha/areas" -> {
                val res = uk.co.tsasystems.tvhub.ha.HaAuth.wsAll(listOf(JSONObject().put("type", "config/area_registry/list"))).first() as? JSONArray ?: JSONArray()
                val out = JSONArray()
                for (i in 0 until res.length()) res.optJSONObject(i)?.let { a -> out.put(JSONObject().put("area_id", a.optString("area_id")).put("name", a.optString("name"))) }
                json(out)
            }
            Method.GET to "logs" -> NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "text/plain; charset=utf-8", logs())
            Method.GET to "export" -> json(exportConfig())
            Method.POST to "import" -> {
                importConfig(body)
                ok()
            }
            else -> json(Response.Status.NOT_FOUND, JSONObject().put("error", "Unknown endpoint"))
        }
    }

    private fun remoteJson(): JSONObject = JSONObject()
        .put("events", Prefs.remoteEvents)
        .put("capture", JSONArray(Prefs.remoteCapture.toList()))
        .put("buttons", JSONArray(uk.co.tsasystems.tvhub.remote.RemoteButtons.BUTTONS.keys.toList()))
        .put("last", uk.co.tsasystems.tvhub.remote.RemoteButtons.last.value)
        .put("accessibility", DeviceState.accessibilityActive.value)

    private fun voiceStatus(): JSONObject {
        val va = uk.co.tsasystems.tvhub.voice.VoiceAssistant
        val words = JSONArray()
        for (m in uk.co.tsasystems.tvhub.voice.WakeWordModel.all(context)) {
            words.put(JSONObject().put("id", m.id).put("phrase", m.phrase))
        }
        return JSONObject()
            .put("enabled", Prefs.voiceEnabled)
            .put("wake_word_enabled", Prefs.wakeWordEnabled)
            .put("wake_word", Prefs.wakeWord)
            .put("sensitivity", Prefs.wakeSensitivity)
            .put("remote_key", Prefs.voiceRemoteKey)
            .put("chime", Prefs.voiceChime)
            .put("wake_words", words)
            .put("permission", uk.co.tsasystems.tvhub.voice.AudioCapture.hasPermission(context))
            .put("microphone", uk.co.tsasystems.tvhub.voice.AudioCapture.hasMicrophone(context))
            .put("ha_connected", uk.co.tsasystems.tvhub.esphome.EspHomeServer.current?.voiceReady == true)
            .put("esphome", Prefs.esphomeEnabled)
            .put("listening", va.listeningForWakeWord)
            .put("phase", va.phase.value.name.lowercase())
            .put("level", va.level().toDouble())
            .put("probability", va.wakeProbability().toDouble())
            .put("active_wake_words", JSONArray(va.activePhrases()))
            .put("chosen_wake_words", JSONArray(Prefs.wakeWords))
    }

    // ------------------------------------------------------------------ sign-in

    private fun host(s: IHTTPSession): String = s.headers["host"] ?: "${Net.localIp(context)}:$listeningPort"

    private fun login(s: IHTTPSession): Response {
        if (!Prefs.haConfigured) return page(
            "Pair this TV first",
            "<p>Open HA TV Hub settings on the TV and choose Pair with phone. Then return here to sign in.</p>",
        )
        val server = Prefs.haUrl
        // Housekeeping: forget sign-ins that were never finished.
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now - it.value.created > 10 * 60_000 }

        val base = "http://${host(s)}"
        val state = randomToken(18)
        pending[state] = Pending("$base/", server, now)
        val authorize = HaAuth.authorizeUrl(server, "$base/", "$base/auth/callback", state)
        return redirectPage(authorize, "Opening Home Assistant…")
    }

    private fun callback(s: IHTTPSession): Response {
        val q = s.parameters.mapValues { it.value.firstOrNull() ?: "" }
        val p = pending.remove(q["state"] ?: "") ?: return page("Sign-in expired", "<p><a href=\"/auth/login\">Sign in again</a></p>")
        val code = q["code"] ?: ""
        require(code.isNotBlank()) { "Home Assistant didn't send a sign-in code" }

        require(System.currentTimeMillis() - p.created in 0L..600_000L && p.server == Prefs.haUrl && Prefs.haConfigured) {
            "Sign-in expired. Please start again."
        }
        val session = HaAuth.exchange(code, p.clientId, p.server)
        try {
            val user = HaAuth.currentUser(session.accessToken, p.server)
            if (!user.isAdmin) {
                return page("Administrators only", "<p>${esc(user.name)} isn't a Home Assistant administrator.</p>")
            }
            val cookie = synchronized(Prefs) {
                require(p.server == Prefs.haUrl && Prefs.haConfigured) { "Pairing changed. Sign in again." }
                issueSession(user.name)
            }
            return redirectPage("/", "Signed in").apply {
                addHeader("Set-Cookie", "$COOKIE=$cookie; Path=/; HttpOnly; SameSite=Lax; Max-Age=${SESSION_SECONDS}")
            }
        } finally {
            HaAuth.revoke(session.refreshToken, p.server)
        }
    }

    private fun logout(): Response = redirectPage("/", "Signed out").apply {
        Prefs.setInternal("admin_secret", randomToken(32))
        addHeader("Set-Cookie", "$COOKIE=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0")
    }

    private fun secret(): ByteArray {
        var s = Prefs.getRaw("admin_secret")
        if (s.isBlank()) {
            s = randomToken(32)
            Prefs.setInternal("admin_secret", s)
        }
        return s.toByteArray()
    }

    private fun sign(payload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret(), "HmacSHA256"))
        return b64(mac.doFinal(payload.toByteArray()))
    }

    private fun issueSession(user: String): String {
        val exp = System.currentTimeMillis() / 1000 + SESSION_SECONDS
        val payload = b64(JSONObject().put("u", user).put("exp", exp).toString().toByteArray())
        return "$payload.${sign(payload)}"
    }

    private fun sessionUser(s: IHTTPSession): String? {
        val raw = s.cookies.read(COOKIE) ?: return null
        val parts = raw.split('.')
        if (parts.size != 2) return null
        if (!java.security.MessageDigest.isEqual(sign(parts[0]).toByteArray(), parts[1].toByteArray())) return null
        val o = runCatching { JSONObject(String(Base64.decode(parts[0], Base64.URL_SAFE or Base64.NO_WRAP))) }.getOrNull() ?: return null
        if (o.optLong("exp") - System.currentTimeMillis() / 1000 !in 1L..SESSION_SECONDS.toLong()) return null
        return o.optString("u").ifBlank { "admin" }
    }

    // ------------------------------------------------------------------ API helpers

    private fun status(user: String): JSONObject {
        val pkg = DeviceState.foregroundPackage.value
        val ip = Net.localIp(context)
        return JSONObject()
            .put("user", user)
            .put("device", JSONObject()
                .put("name", Prefs.deviceName)
                .put("node_id", Prefs.nodeId)
                .put("esphome_name", Prefs.nodeId.replace('_', '-'))
                .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("android", Build.VERSION.RELEASE)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("app_version", BuildConfig.VERSION_NAME)
                .put("ip", ip ?: JSONObject.NULL)
                .put("admin_url", if (ip != null) "http://$ip:$listeningPort" else JSONObject.NULL)
                .put("uptime_s", (SystemClock.elapsedRealtime() - startedAt) / 1000))
            .put("ha", JSONObject()
                .put("url", Prefs.haUrl)
                .put("token", Prefs.haToken.isNotBlank()))
            .put("links", JSONObject()
                .put("integration", Prefs.integration)
                .put("esphome", Prefs.esphomeEnabled)
                .put("esphome_clients", EspHomeServer.current?.clientCount ?: 0)
                .put("mqtt", Prefs.mqttEnabled)
                .put("mqtt_connected", DeviceState.mqttConnected.value))
            .put("permissions", JSONObject()
                .put("accessibility", DeviceState.accessibilityActive.value)
                .put("overlay", Settings.canDrawOverlays(context))
                .put("usage_access", hasUsageAccess())
                .put("screenshots", HubAccessibilityService.instance != null && Build.VERSION.SDK_INT >= 30)
                .put("dpad", HubAccessibilityService.instance != null && Build.VERSION.SDK_INT >= 33))
            .put("permission_list", uk.co.tsasystems.tvhub.setup.Permissions.toJson(context))
            .put("media", uk.co.tsasystems.tvhub.media.MediaWatcher.now.value.let { m ->
                JSONObject().put("state", m.state.name.lowercase()).put("title", m.title).put("artist", m.artist).put("app", m.appLabel)
                    .put("available", uk.co.tsasystems.tvhub.media.MediaWatcher.available)
            })
            .put("state", JSONObject()
                .put("foreground_app", pkg ?: JSONObject.NULL)
                .put("foreground_label", AppCatalog.labelFor(context, pkg) ?: JSONObject.NULL)
                .put("screen", DeviceState.screenOn.value)
                .put("screensaver", DeviceState.screensaverActive.value)
                .put("volume", DeviceState.volumePercent.value ?: JSONObject.NULL))
    }

    @Volatile private var dashCache: Pair<Long, JSONArray>? = null

    /**
     * Home Assistant's dashboards and their views, for the page's pickers:
     * [{path, name, views: [{path, title}]}]. Cached for a minute.
     */
    private fun dashboards(): JSONArray {
        dashCache?.let { (at, list) -> if (System.currentTimeMillis() - at < 60_000) return list }
        val ws = uk.co.tsasystems.tvhub.ha.HaAuth
        val res = ws.wsAll(listOf(JSONObject().put("type", "lovelace/dashboards/list"))).first() as? JSONArray ?: JSONArray()
        val dashes = mutableListOf<Triple<String, String, String?>>(Triple("/lovelace", "Overview", null))
        for (i in 0 until res.length()) res.optJSONObject(i)?.let { d ->
            dashes += Triple("/" + d.optString("url_path"), d.optString("title").ifBlank { d.optString("url_path") }, d.optString("url_path"))
        }
        val out = JSONArray()
        for ((path, name, urlPath) in dashes) {
            val views = JSONArray()
            // Auto-generated dashboards have no stored config; they just have no views listed.
            val cfg = runCatching {
                ws.wsAll(listOf(JSONObject().put("type", "lovelace/config").put("url_path", urlPath ?: JSONObject.NULL))).first() as? JSONObject
            }.getOrNull()
            cfg?.optJSONArray("views")?.let { v ->
                for (i in 0 until v.length()) v.optJSONObject(i)?.let { view ->
                    val sub = view.optString("path").ifBlank { i.toString() }
                    views.put(JSONObject().put("path", "$path/$sub").put("title", view.optString("title").ifBlank { "View ${i + 1}" }))
                }
            }
            out.put(JSONObject().put("path", path).put("name", name).put("views", views))
        }
        dashCache = System.currentTimeMillis() to out
        return out
    }

    private fun musicJson(): JSONObject {
        val ma = uk.co.tsasystems.tvhub.music.MusicAssistant
        val players = ma.players()
        val out = JSONArray()
        players.forEach { out.put(JSONObject().put("entity_id", it.entityId).put("name", it.name)) }
        return JSONObject()
            .put("available", players.isNotEmpty())
            .put("players", out)
            .put("tv_player", ma.tvPlayer() ?: "")
            .put("tv_player_set", Prefs.getRaw("ma_tv_player"))
            .put("tv_entity", uk.co.tsasystems.tvhub.sendspin.Sendspin.name)
            .put("url", Prefs.getRaw("ma_url"))
            .put("on_tv", ma.onTv)
            .put("has_token", uk.co.tsasystems.tvhub.music.MaApi.hasToken)
    }

    private fun kioskJson() = uk.co.tsasystems.tvhub.kiosk.Kiosk.let { k ->
        JSONObject().put("enabled", k.enabled).put("page", k.page).put("has_pin", k.hasPin)
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun screenshot(width: Int): Response {
        val svc = HubAccessibilityService.instance
            ?: return json(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "Accessibility service is off"))
        val latch = CountDownLatch(1)
        var shot: Bitmap? = null
        svc.screenshot { shot = it; latch.countDown() }
        latch.await(5, TimeUnit.SECONDS)
        val bmp = shot ?: return json(Response.Status.SERVICE_UNAVAILABLE, JSONObject().put("error", "Screenshot not available"))
        val w = width.coerceIn(320, 1920)
        val scaled = if (bmp.width > w) Bitmap.createScaledBitmap(bmp, w, bmp.height * w / bmp.width, true) else bmp
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 78, out)
        val bytes = out.toByteArray()
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "no-store") }
    }

    private fun apps(): JSONArray {
        val cfg = LauncherConfigStore.config.value
        val arr = JSONArray()
        for (a in AppCatalog.list(context)) {
            arr.put(JSONObject()
                .put("package", a.packageName)
                .put("label", a.label)
                .put("pinned", a.packageName in cfg.pinnedApps)
                .put("hidden", a.packageName in cfg.hiddenApps))
        }
        return arr
    }

    private fun appIcon(pkg: String): Response {
        val entry = AppCatalog.list(context).firstOrNull { it.packageName == pkg }
            ?: return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
        val (drawable, isBanner) = AppCatalog.loadArt(context, entry)
        drawable ?: return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
        val bmp = if (isBanner) drawable.toBitmap(320, 180) else drawable.toBitmap(128, 128)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        val bytes = out.toByteArray()
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "image/png", ByteArrayInputStream(bytes), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "max-age=3600") }
    }

    /** Settings the admin page may read and change. Secrets are never returned. */
    private val adminKeys = listOf(
        Prefs.DEVICE_NAME, Prefs.HA_URL, Prefs.INTEGRATION, Prefs.MQTT_HOST, Prefs.MQTT_PORT, Prefs.MQTT_USER,
        Prefs.MQTT_TLS, Prefs.CAMERA_URL_TEMPLATE, Prefs.LAUNCHER_CONFIG_URL, Prefs.SCREENSAVER_MODE,
        Prefs.SCREENSAVER_URL, Prefs.WEATHER_ENTITY, Prefs.HOME_OVERRIDE, Prefs.ADMIN_PORT, Prefs.DASHBOARD_KIOSK,
        Prefs.DASHBOARD_ZOOM,
    )

    private fun settings(): JSONObject {
        val o = JSONObject()
        for (k in adminKeys) o.put(k, Prefs.effective(k))
        o.put("mqtt_pass_set", Prefs.mqttPass.isNotBlank())
        o.put("ha_token_set", Prefs.haToken.isNotBlank())
        return o
    }

    private fun applySettings(body: JSONObject) {
        for (k in body.keys()) {
            when {
                k == Prefs.HA_URL -> continue
                k in adminKeys -> Prefs.setRaw(k, body.optString(k))
                k == Prefs.MQTT_PASS && body.optString(k).isNotEmpty() -> Prefs.setRaw(k, body.optString(k))
                k == "clear_ha_token" && body.optBoolean(k) -> Prefs.haToken = ""
            }
        }
    }

    private fun saveLauncher(body: JSONObject) {
        require(LauncherConfigStore.saveAndSync(body.toString())) { "Invalid home screen layout" }
    }

    private fun haEntities(): JSONArray {
        require(Prefs.haConfigured) { "This TV isn't signed in to Home Assistant" }
        val req = HaApi.resource("/api/states").build()
        val states = HaApi.http.newCall(req).execute().use { r ->
            require(r.isSuccessful) { "Home Assistant answered ${r.code}" }
            JSONArray(r.body?.string() ?: "[]")
        }
        val out = ArrayList<JSONObject>()
        for (i in 0 until states.length()) {
            val st = states.getJSONObject(i)
            val id = st.optString("entity_id")
            val attrs = st.optJSONObject("attributes") ?: JSONObject()
            out += JSONObject()
                .put("entity_id", id)
                .put("name", attrs.optString("friendly_name").ifBlank { id })
                .put("state", st.optString("state"))
                .put("unit", attrs.optString("unit_of_measurement"))
                // The icon the TV would show for it, by Home Assistant's rules.
                .put("icon", uk.co.tsasystems.tvhub.launcher.HaIcons.resolve(null, id, uk.co.tsasystems.tvhub.ha.EntityState(id, st.optString("state"), attrs)))
        }
        return JSONArray(out.sortedBy { it.optString("entity_id") })
    }

    private fun logs(): String = try {
        val proc = ProcessBuilder("logcat", "-d", "-t", "600", "-v", "time", "--pid", Process.myPid().toString())
            .redirectErrorStream(true)
            .start()
        proc.inputStream.bufferedReader().use { it.readText() }
    } catch (e: Exception) {
        "Couldn't read logs: ${e.message}"
    }

    private fun exportConfig(): JSONObject = JSONObject()
        .put("app", "ha-tv-hub")
        .put("version", BuildConfig.VERSION_NAME)
        .put("screensaver", ScreensaverConfig.load().toJson())
        .put("voice", voiceStatus().let { v ->
            JSONObject().put("enabled", v.get("enabled")).put("wake_word_enabled", v.get("wake_word_enabled"))
                .put("wake_word", v.get("wake_word")).put("sensitivity", v.get("sensitivity"))
                .put("remote_key", v.get("remote_key")).put("chime", v.get("chime"))
        })
        .put("settings", JSONObject().apply { for (k in adminKeys) put(k, Prefs.effective(k)) })
        .put("launcher", JSONObject(Prefs.launcherConfigJson.ifBlank { "{}" }))

    private fun importConfig(body: JSONObject) {
        require(body.optString("app") == "ha-tv-hub") { "Not an HA TV Hub export" }
        body.optJSONObject("settings")?.let { s ->
            // Device identity stays with each TV.
            for (k in s.keys()) if (k in adminKeys && k != Prefs.DEVICE_NAME && k != Prefs.HA_URL) Prefs.setRaw(k, s.optString(k))
        }
        body.optJSONObject("launcher")?.let { if (it.length() > 0) saveLauncher(it) }
        body.optJSONObject("screensaver")?.let { ScreensaverConfig.save(it) }
        body.optJSONObject("voice")?.let { v ->
            if (v.has("enabled")) Prefs.voiceEnabled = v.optBoolean("enabled")
            if (v.has("wake_word_enabled")) Prefs.wakeWordEnabled = v.optBoolean("wake_word_enabled")
            v.optString("wake_word").takeIf { it in uk.co.tsasystems.tvhub.voice.WakeWordModel.IDS }?.let { Prefs.wakeWord = it }
            if (v.has("sensitivity")) Prefs.wakeSensitivity = v.optInt("sensitivity")
            if (v.has("remote_key")) Prefs.voiceRemoteKey = v.optBoolean("remote_key")
            if (v.has("chime")) Prefs.voiceChime = v.optBoolean("chime")
        }
    }

    // ------------------------------------------------------------------ responses

    private fun readJson(s: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        s.parseBody(files)
        val raw = files["postData"] ?: return JSONObject()
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    private fun ok() = json(JSONObject().put("ok", true))

    private fun json(o: Any, status: Response.Status = Response.Status.OK): Response = json(status, o)

    private fun json(status: Response.Status, o: Any): Response =
        NanoHTTPD.newFixedLengthResponse(status, "application/json; charset=utf-8", o.toString())
            .apply { addHeader("Cache-Control", "no-store") }

    private fun asset(name: String, type: String, noStore: Boolean = false, root: String = "admin/"): Response {
        val bytes = try {
            context.assets.open("$root$name").use { it.readBytes() }
        } catch (e: Exception) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not found")
        }
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, type, ByteArrayInputStream(bytes), bytes.size.toLong())
            .apply { addHeader("Cache-Control", if (noStore) "no-store" else "max-age=300") }
    }

    private fun redirectPage(to: String, title: String): Response = page(
        title,
        "<meta http-equiv=\"refresh\" content=\"0;url=${esc(to)}\">" +
            "<script>location.replace(${JSONObject.quote(to)})</script>" +
            "<p><a href=\"${esc(to)}\">Continue</a></p>",
    )

    private fun page(title: String, body: String): Response = NanoHTTPD.newFixedLengthResponse(
        Response.Status.OK,
        "text/html; charset=utf-8",
        """
        <!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <title>HA TV Hub</title><link rel="stylesheet" href="/static/admin.css"></head>
        <body class="plain"><main class="narrow"><div class="brand">HA TV Hub</div><h1>${esc(title)}</h1>$body</main></body></html>
        """.trimIndent(),
    )

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun randomToken(bytes: Int): String = b64(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
}
