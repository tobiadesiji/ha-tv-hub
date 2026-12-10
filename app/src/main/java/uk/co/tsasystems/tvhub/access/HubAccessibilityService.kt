package uk.co.tsasystems.tvhub.access

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.launcher.LauncherActivity
import uk.co.tsasystems.tvhub.service.HubService

/**
 * Enabled over ADB by scripts/setup-tv.sh. It:
 * - catches the remote's Home button so it opens this launcher (Google TV keeps Home wired to its own),
 * - reports which app is in front, instantly,
 * - lets overlays draw over other apps without the overlay permission (TYPE_ACCESSIBILITY_OVERLAY),
 * - provides Back / Home global actions for Home Assistant.
 * Being bound by the system also exempts the app from background activity-start limits.
 */
class HubAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HubAccessibilityService? = null
            private set
    }

    private val ignoredPackages = setOf("com.android.systemui", "android")

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        DeviceState.accessibilityActive.value = true
        HubService.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val cls = event.className?.toString() ?: return
        if (pkg in ignoredPackages) return
        // Only count real activities, not dialogs, toasts or the keyboard.
        val isActivity = try {
            @Suppress("DEPRECATION")
            packageManager.getActivityInfo(ComponentName(pkg, cls), 0)
            true
        } catch (e: Exception) {
            false
        }
        if (isActivity) DeviceState.foregroundPackage.value = pkg
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_HOME && Prefs.homeOverride) {
            if (event.action == KeyEvent.ACTION_UP) LauncherActivity.bringToFront(this)
            return true
        }
        return false
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        DeviceState.accessibilityActive.value = false
        super.onDestroy()
    }
}
