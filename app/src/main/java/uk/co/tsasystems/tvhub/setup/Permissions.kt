package uk.co.tsasystems.tvhub.setup

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.app.AppOpsManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.app.AlertDialog
import android.widget.Toast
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
import uk.co.tsasystems.tvhub.media.MediaListener
import uk.co.tsasystems.tvhub.service.PowerControl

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

    fun appInfo(a: Activity) {
        if (!start(a, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri(a)), Intent(Settings.ACTION_SETTINGS))) {
            Toast.makeText(a, "Open Settings → Apps → HA TV Hub on your TV.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openOrExplain(a: Activity, hint: String, vararg intents: Intent): Boolean {
        if (!start(a, *intents)) {
            AlertDialog.Builder(a)
                .setTitle("No direct shortcut on this TV")
                .setMessage(hint)
                .setPositiveButton("TV settings") { _, _ ->
                    if (!start(a, Intent(Settings.ACTION_SETTINGS))) appInfo(a)
                }
                .setNegativeButton("Close", null)
                .show()
        }
        return true
    }

    private fun restrictedHint(): String = if (Build.VERSION.SDK_INT >= 33)
        " If Android says this setting is restricted, check App info → More → Allow restricted settings. " +
            "Only use this option for a trusted installation. Some TVs omit it."
    else ""

    fun requestAccessibility(a: Activity): Boolean {
        AlertDialog.Builder(a)
            .setTitle("Home button and overlays")
            .setMessage("In Accessibility, select HA TV Hub home button and overlays. " +
                "Return here to choose whether Home opens the hub." + restrictedHint() +
                "\n\nThis optional service can read screen content and remote keys, identify the active app, " +
                "show overlays, press buttons and enter text. App and button events can be sent to your home integrations. " +
                "Authorised remote users can request screenshots and control the TV. Use only on a trusted network. " +
                "You can switch it off in Accessibility at any time.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("App info") { _, _ -> appInfo(a) }
            .setPositiveButton("Accessibility") { _, _ ->
                openOrExplain(a, "Look under System or Device preferences → Accessibility → Services. " +
                    "If your TV has no service list, you can still use Quick controls in the hub.",
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.show()
        return true
    }

    private fun listenerSettings(a: Activity): Boolean {
        val detail = Intent("android.settings.NOTIFICATION_LISTENER_DETAIL_SETTINGS")
            .putExtra("android.provider.extra.NOTIFICATION_LISTENER_COMPONENT_NAME",
                ComponentName(a, MediaListener::class.java).flattenToString())
        return openOrExplain(a, "Look under Apps → Special app access → Notification access. " +
            "Choose HA TV Hub media." + restrictedHint(), detail, Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
    }

    private fun notificationSettings(a: Activity): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !a.getSharedPreferences("permission_prompts", Context.MODE_PRIVATE).getBoolean("notifications", false)) {
            a.getSharedPreferences("permission_prompts", Context.MODE_PRIVATE).edit().putBoolean("notifications", true).apply()
            a.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        } else if (!start(a, Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, a.packageName))) {
            appInfo(a)
        }
        return true
    }

    fun accessibilityOn(c: Context): Boolean {
        if (DeviceState.accessibilityActive.value) return true
        val enabled = Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val me = ComponentName(c, HubAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun requestDefaultHome(a: Activity): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            val roles = a.getSystemService(RoleManager::class.java)
            if (roles != null && roles.isRoleAvailable(RoleManager.ROLE_HOME) &&
                !roles.isRoleHeld(RoleManager.ROLE_HOME) && start(a, roles.createRequestRoleIntent(RoleManager.ROLE_HOME))) {
                return true
            }
        }
        return openOrExplain(a, "Look under Apps → Default apps → Home app. Some TVs keep the built-in launcher.",
            Intent(Settings.ACTION_HOME_SETTINGS))
    }

    fun isDefaultHome(c: Context): Boolean {
        if (Build.VERSION.SDK_INT >= 29 && c.getSystemService(RoleManager::class.java)
                ?.isRoleHeld(RoleManager.ROLE_HOME) == true) return true
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return c.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName == c.packageName
    }

    val all: List<Item> = buildList {
        add(
            Item(
                id = "accessibility",
                title = "Accessibility service",
                unlocks = "Enables optional Home button capture, shows pop-ups, identifies the active app, " +
                    "and lets Home Assistant press remote buttons and show the live view.",
                adb = "",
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
                    openOrExplain(a, "Look under Apps → Special app access → Display over other apps. " +
                        "If missing, the optional accessibility service can also show pop-ups.",
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, pkgUri(a)), Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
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
                request = ::listenerSettings,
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
        add(
            Item(
                id = "notifications",
                title = "App notifications",
                unlocks = "Manage HA TV Hub notifications, including the Home Assistant connection.",
                adb = if (Build.VERSION.SDK_INT >= 33) "adb shell pm grant $PKG android.permission.POST_NOTIFICATIONS" else "",
                granted = { androidx.core.app.NotificationManagerCompat.from(it).areNotificationsEnabled() },
                request = ::notificationSettings,
            ),
        )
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
                unlocks = "Wake from standby via Home Assistant. Availability depends on your TV and its power settings.",
                adb = "adb shell appops set $PKG TURN_SCREEN_ON allow",
                granted = PowerControl::canTurnScreenOn,
                request = { a ->
                    val action = "android.settings.TURN_SCREEN_ON_SETTINGS"
                    openOrExplain(a, "Check Apps → Special app access → Turn screen on. If missing, the hub will try " +
                        "to wake the screen using Android’s activity method. Some TVs block this in standby. " +
                        "For an external box, also check HDMI-CEC on both devices.",
                        Intent(action, pkgUri(a)), Intent(action))
                },
            ),
        )
        add(
            Item(
                id = "home",
                title = "Default home app",
                unlocks = "Choose the Android launcher. If your Chromecast still opens Google TV, set up Home button above.",
                adb = "adb shell cmd package set-home-activity $PKG/.launcher.LauncherActivity",
                granted = ::isDefaultHome,
                request = ::requestDefaultHome,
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
