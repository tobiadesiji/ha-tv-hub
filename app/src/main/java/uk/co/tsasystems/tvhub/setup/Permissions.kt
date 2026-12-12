package uk.co.tsasystems.tvhub.setup

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.core.DeviceState

/**
 * Everything the app can be granted, what each one unlocks, how to grant it on the TV, and the
 * ADB command for TVs that hide the setting. The app works without any of them; each adds features.
 */
object Permissions {
    data class Item(
        val id: String,
        val title: String,
        val unlocks: String,
        /** Shown when the TV has no screen for it. */
        val adb: String,
        val granted: (Context) -> Boolean,
        /** Starts the settings screen or the runtime prompt; false if the TV has neither. */
        val request: (Activity) -> Boolean,
        val important: Boolean = false,
    )

    private const val PKG = "uk.co.tsasystems.tvhub"

    private fun start(a: Activity, vararg intents: Intent): Boolean {
        for (i in intents) {
            try {
                a.startActivity(i)
                return true
            } catch (e: ActivityNotFoundException) {
                // try the next one
            } catch (e: SecurityException) {
                // try the next one
            }
        }
        return false
    }

    private fun pkgUri(c: Context) = Uri.parse("package:${c.packageName}")

    private fun appOp(c: Context, op: String): Boolean {
        val ops = c.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) {
            ops.unsafeCheckOpNoThrow(op, Process.myUid(), c.packageName)
        } else {
            ops.checkOpNoThrow(op, Process.myUid(), c.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun requestAccessibility(a: android.app.Activity): Boolean {
        android.app.AlertDialog.Builder(a)
            .setTitle("Allow remote controls and overlays?")
            .setMessage("The optional HA TV Hub accessibility service can read screen content and remote key presses, " +
                "identify the active app, display overlays and perform actions such as pressing buttons or entering text. " +
                "App and button events can be sent to your configured home integrations. Authorised remote users can " +
                "request screenshots and control the TV. Only enable this on a trusted network. " +
                "You can disable the service at any time in Accessibility settings.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue to settings") { _, _ -> start(a, Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            .show()
        return true
    }

    fun accessibilityOn(c: Context): Boolean {
        if (DeviceState.accessibilityActive.value) return true
        val enabled = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(c, HubAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(me, ignoreCase = true) }
    }

    fun isDefaultHome(c: Context): Boolean {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return c.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == c.packageName
    }

    val all: List<Item> = buildList {
        add(
            Item(
                id = "accessibility",
                title = "Accessibility service",
                unlocks = "Catches the Home button, shows pop-ups over other apps, knows which app is open, " +
                    "and lets Home Assistant press remote buttons and show the live view.",
                adb = "adb shell settings put secure enabled_accessibility_services $PKG/$PKG.access.HubAccessibilityService",
                granted = ::accessibilityOn,
                request = ::requestAccessibility,
                important = true,
            ),
        )
        add(
            Item(
                id = "overlay",
                title = "Display over other apps",
                unlocks = "Camera and notification pop-ups while you watch something, without the accessibility service.",
                adb = "adb shell appops set $PKG SYSTEM_ALERT_WINDOW allow",
                granted = { Settings.canDrawOverlays(it) },
                request = { a ->
                    start(a, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri(a)), Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                },
            ),
        )
        add(
            Item(
                id = "usage",
                title = "Usage access",
                unlocks = "Reports which app is open to Home Assistant, without the accessibility service.",
                adb = "adb shell appops set $PKG GET_USAGE_STATS allow",
                granted = { appOp(it, AppOpsManager.OPSTR_GET_USAGE_STATS) },
                request = { a -> start(a, Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, pkgUri(a)), Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) },
            ),
        )
        add(
            Item(
                id = "notification_access",
                title = "Notification access",
                unlocks = "What's playing (title, artist, app) for Home Assistant's media player, and play/pause/next " +
                    "sent straight to the playing app. Notifications themselves aren't read.",
                adb = "adb shell cmd notification allow_listener $PKG/$PKG.media.MediaListener",
                granted = { c ->
                    androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(c).contains(c.packageName)
                },
                request = { a -> start(a, Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) },
            ),
        )
        add(
            Item(
                id = "microphone",
                title = "Microphone",
                unlocks = "Voice: wake words and push-to-talk with Assist.",
                adb = "adb shell pm grant $PKG android.permission.RECORD_AUDIO",
                granted = { it.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED },
                request = { a -> a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 41); true },
            ),
        )
        if (Build.VERSION.SDK_INT >= 33) {
            add(
                Item(
                    id = "notifications",
                    title = "Notifications",
                    unlocks = "Shows that HA TV Hub is running, which keeps Android from stopping it.",
                    adb = "adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS",
                    granted = { it.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED },
                    request = { a -> a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42); true },
                ),
            )
        }
        if (!uk.co.tsasystems.tvhub.BuildConfig.PLAY_STORE) add(
            Item(
                id = "install",
                title = "Install apps",
                unlocks = "Installs HA TV Hub updates by itself.",
                adb = "adb shell appops set $PKG REQUEST_INSTALL_PACKAGES allow",
                granted = { it.packageManager.canRequestPackageInstalls() },
                request = { a ->
                    start(a, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkgUri(a)), Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))
                },
            ),
        )
        if (Build.VERSION.SDK_INT >= 34) add(
            Item(
                id = "turn_screen_on",
                title = "Turn the TV on",
                unlocks = "Turns the TV on from Home Assistant and the admin page. Android 14 has no screen for it; " +
                    "the Update script on your computer grants it.",
                adb = "adb shell appops set $PKG TURN_SCREEN_ON allow",
                granted = { appOp(it, "android:turn_screen_on") },
                request = { false },
                important = true,
            ),
        )
        add(
            Item(
                id = "home",
                title = "Default home app",
                unlocks = "Makes HA TV Hub the home screen. Most Google TV devices don't allow this; the accessibility " +
                    "service catches the Home button instead.",
                adb = "adb shell cmd package set-home-activity $PKG/.launcher.LauncherActivity",
                granted = ::isDefaultHome,
                request = { a -> start(a, Intent(Settings.ACTION_HOME_SETTINGS)) },
            ),
        )
    }

    fun toJson(c: Context): JSONArray = JSONArray().apply {
        for (p in all) {
            put(
                JSONObject().put("id", p.id).put("title", p.title).put("unlocks", p.unlocks)
                    .put("granted", runCatching { p.granted(c) }.getOrDefault(false)).put("adb", p.adb)
                    .put("important", p.important),
            )
        }
    }
}
