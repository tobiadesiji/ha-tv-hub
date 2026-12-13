package uk.co.tsasystems.tvhub.commands

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import org.json.JSONObject
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.launcher.LauncherActivity
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import uk.co.tsasystems.tvhub.overlay.OverlayManager
import uk.co.tsasystems.tvhub.remote.RemoteKeys
import uk.co.tsasystems.tvhub.screensaver.ScreensaverActivity
import uk.co.tsasystems.tvhub.setup.PairActivity
import uk.co.tsasystems.tvhub.web.WebActivity
import kotlin.math.roundToInt

/**
 * Turns MQTT messages into actions on the TV.
 *
 * JSON commands (topic `tvhub/<node>/cmd`) have an `action` and its fields, e.g.
 * `{"action": "notify", "title": "Bins", "message": "Blue bin out tonight"}`.
 */
object CommandRouter {
    private const val TAG = "CommandRouter"
    private val main = Handler(Looper.getMainLooper())

    /** Simple entity commands from `tvhub/<node>/set/<name>`. */
    fun handleSet(context: Context, name: String, payload: String) {
        val p = payload.trim()
        when (name) {
            "screensaver" -> run(context, JSONObject().put("action", "screensaver").put("state", p))
            "volume" -> run(context, JSONObject().put("action", "volume").put("level", p.toDoubleOrNull() ?: return))
            "launch_app" -> run(context, JSONObject().put("action", "launch_app").put("app", p))
            "dashboard" -> {
                val d = LauncherConfigStore.config.value.dashboards.firstOrNull { it.name == p }
                run(context, JSONObject().put("action", "open_dashboard").put("path", d?.path ?: "/"))
            }
            "open_url" -> if (p.isNotBlank()) run(context, JSONObject().put("action", "open_url").put("url", p))
            "notify" -> run(context, JSONObject().put("action", "notify").put("message", p))
            "button" -> run(context, JSONObject().put("action", p))
            "key" -> run(context, JSONObject().put("action", "key").put("key", p))
            else -> Log.w(TAG, "Unknown set topic: $name")
        }
    }

    /** JSON commands from `tvhub/<node>/cmd`. */
    fun handleJson(context: Context, payload: String) {
        try {
            run(context, JSONObject(payload))
        } catch (e: Exception) {
            Log.w(TAG, "Bad command: $payload", e)
        }
    }

    fun run(context: Context, cmd: JSONObject) {
        val app = context.applicationContext
        main.post {
            try {
                dispatch(app, cmd)
            } catch (e: Exception) {
                Log.w(TAG, "Command failed: $cmd", e)
            }
        }
    }

    /** Restarts the app: the launcher comes back a moment later. */
    private fun restartApp(context: Context) {
        val intent = Intent(context, LauncherActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pi = android.app.PendingIntent.getActivity(
            context, 7, intent, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_CANCEL_CURRENT,
        )
        context.getSystemService(android.app.AlarmManager::class.java)
            ?.set(android.app.AlarmManager.ELAPSED_REALTIME, android.os.SystemClock.elapsedRealtime() + 1500, pi)
        Log.i(TAG, "Restarting")
        main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
    }

    private fun dispatch(context: Context, cmd: JSONObject) {
        when (val action = cmd.optString("action")) {
            "launch_app" -> {
                val query = cmd.optString("package").ifBlank { cmd.optString("app") }
                when {
                    query.equals("Home", ignoreCase = true) || query.isBlank() -> LauncherActivity.bringToFront(context)
                    else -> {
                        val pkg = AppCatalog.find(context, query)?.packageName ?: query
                        uk.co.tsasystems.tvhub.kiosk.Kiosk.allow(pkg)
                        if (!AppCatalog.launch(context, pkg)) Log.w(TAG, "Could not launch $query")
                    }
                }
            }

            "open_url" -> WebActivity.open(context, cmd.optString("url"))

            "open_dashboard" -> {
                val path = cmd.optString("path", "/").let { if (it.startsWith("/")) it else "/$it" }
                WebActivity.open(context, Prefs.haUrl + path)
            }

            "screensaver" -> {
                val on = when (val s = cmd.opt("state")) {
                    is Boolean -> s
                    else -> (s?.toString()?.lowercase() ?: "") in setOf("on", "true", "1")
                }
                if (on) ScreensaverActivity.start(context) else ScreensaverActivity.stop()
            }

            "notify" -> OverlayManager.showNotification(context, cmd)
            "show_popup" -> {
                // The message, title and duration set from Home Assistant's text and number entities.
                val message = cmd.optString("message").ifBlank { Prefs.getRaw("popup_message") }
                if (message.isBlank()) {
                    Log.w(TAG, "No pop-up message set")
                } else {
                    OverlayManager.showNotification(
                        context,
                        JSONObject().put("action", "notify")
                            .put("title", cmd.optString("title").ifBlank { Prefs.getRaw("popup_title") })
                            .put("message", message)
                            .put("duration", cmd.optInt("duration", Prefs.getRaw("popup_seconds").toIntOrNull() ?: 15)),
                    )
                }
            }
            "show_camera" -> {
                val list = uk.co.tsasystems.tvhub.overlay.CameraCatalog
                val last = Prefs.getRaw("last_camera")
                kotlin.concurrent.thread(isDaemon = true) {
                    list.refresh()
                    val target = last.ifBlank { list.cameras.firstOrNull()?.entityId ?: "" }
                    if (target.isNotBlank()) list.show(context, target)
                }
            }
            "camera" -> {
                // `entity` (or a stream given as camera.xxx) picks the best stream for an HA camera.
                val entity = cmd.optString("entity").ifBlank { cmd.optString("stream").takeIf { it.startsWith("camera.") } ?: "" }
                if (entity.isNotBlank() && cmd.optString("url").isBlank()) {
                    uk.co.tsasystems.tvhub.overlay.CameraCatalog.show(context, entity, cmd.optInt("duration", 60))
                } else {
                    OverlayManager.showCamera(context, cmd)
                }
            }
            "quick_controls" -> uk.co.tsasystems.tvhub.overlay.QuickControls.toggle(context)
            "close_camera" -> OverlayManager.closeCamera()
            "close_notification" -> OverlayManager.closeNotification()
            "close_overlays" -> OverlayManager.closeAll()

            "home" -> LauncherActivity.bringToFront(context)
            "back" -> HubAccessibilityService.instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                ?: Log.w(TAG, "Back needs the accessibility service")
            "reload" -> WebActivity.reloadCurrent()
            "go_to_dashboard" -> uk.co.tsasystems.tvhub.kiosk.Kiosk.goToDashboard(context)
            "bring_to_front" -> if (uk.co.tsasystems.tvhub.kiosk.Kiosk.enabled) {
                uk.co.tsasystems.tvhub.kiosk.Kiosk.goToDashboard(context)
            } else {
                LauncherActivity.bringToFront(context)
            }
            "restart_app" -> restartApp(context)
            "clear_cache" -> WebActivity.clearCache(context)
            "dismiss_notifications" -> uk.co.tsasystems.tvhub.media.MediaListener.instance?.cancelAllNotifications()
                ?: Log.w(TAG, "Dismissing notifications needs notification access")
            "now_playing" -> uk.co.tsasystems.tvhub.music.NowPlayingActivity.open(context)
            // The remote-friendly music screen; "show_music_assistant_app" opens Music Assistant's own web app.
            "show_music_assistant", "show_music_library" ->
                uk.co.tsasystems.tvhub.music.MusicActivity.open(context, cmd.optString("section").ifBlank { "home" })
            "show_music_assistant_app" -> uk.co.tsasystems.tvhub.music.MusicAssistant.openFullScreen(context)
            "kiosk" -> {
                val on = when (val s = cmd.opt("state")) {
                    is Boolean -> s
                    else -> (s?.toString()?.lowercase() ?: "") in setOf("on", "true", "1")
                }
                cmd.optString("page").takeIf { it.isNotBlank() }?.let { uk.co.tsasystems.tvhub.kiosk.Kiosk.page = it }
                uk.co.tsasystems.tvhub.kiosk.Kiosk.enabled = on
                if (on) uk.co.tsasystems.tvhub.kiosk.Kiosk.goToDashboard(context)
            }

            "volume" -> setVolume(context, cmd.optDouble("level", -1.0))

            "toast" -> Toast.makeText(context, cmd.optString("message"), Toast.LENGTH_LONG).show()

            "launcher_config" -> {
                val cfg = cmd.optJSONObject("config") ?: return
                if (LauncherConfigStore.update(cfg.toString())) MqttBridge.current?.publishDiscovery()
            }

            "refresh_apps" -> MqttBridge.current?.publishDiscovery()

            "pair" -> PairActivity.open(context)
            "setup" -> uk.co.tsasystems.tvhub.setup.SetupActivity.open(context)

            "voice_talk" -> uk.co.tsasystems.tvhub.voice.VoiceAssistant.startListening(null)
            "voice_stop" -> uk.co.tsasystems.tvhub.voice.VoiceAssistant.stop()
            "voice_toggle" -> uk.co.tsasystems.tvhub.voice.VoiceAssistant.toggle()

            // Change non-secret settings remotely, e.g. {"action":"config","integration":"esphome"}.
            "config" -> {
                val allowed = setOf(
                    Prefs.INTEGRATION, Prefs.DEVICE_NAME, Prefs.SCREENSAVER_MODE, Prefs.SCREENSAVER_URL,
                    Prefs.WEATHER_ENTITY, Prefs.HOME_OVERRIDE, Prefs.CAMERA_URL_TEMPLATE, Prefs.LAUNCHER_CONFIG_URL,
                )
                for (k in cmd.keys()) if (k in allowed) Prefs.setRaw(k, cmd.optString(k))
            }

            "key" -> {
                val keys = cmd.optJSONArray("keys")
                if (keys != null) {
                    for (i in 0 until keys.length()) RemoteKeys.send(context, keys.optString(i))
                } else if (!RemoteKeys.send(context, cmd.optString("key"))) {
                    Log.w(TAG, "Key not sent: ${cmd.optString("key")}")
                }
            }

            "type_text" -> if (!RemoteKeys.typeText(cmd.optString("text"), cmd.optBoolean("append", false))) {
                Log.w(TAG, "No focused text field to type into")
            }

            else -> Log.w(TAG, "Unknown action: $action")
        }
    }

    private fun setVolume(context: Context, level: Double) {
        if (level < 0) return
        val am = context.getSystemService(AudioManager::class.java) ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (level.coerceIn(0.0, 100.0) / 100.0 * max).roundToInt()
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        DeviceState.volumePercent.value = level.roundToInt()
        MqttBridge.current?.publishState()
    }

    /** Helper so other components can start activities from a non-activity context. */
    fun startActivity(context: Context, intent: Intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (uk.co.tsasystems.tvhub.access.HubAccessibilityService.instance == null &&
            !android.provider.Settings.canDrawOverlays(context) &&
            uk.co.tsasystems.tvhub.core.DeviceState.foregroundPackage.value != context.packageName
        ) {
            // Android blocks most activity starts from the background unless one of these is granted.
            Log.w(TAG, "Opening screens from the background needs the accessibility service or 'Display over other apps'; trying anyway")
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "startActivity failed: $intent", e)
        }
    }
}
