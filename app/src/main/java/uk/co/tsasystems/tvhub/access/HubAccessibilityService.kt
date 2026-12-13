package uk.co.tsasystems.tvhub.access

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import uk.co.tsasystems.tvhub.core.DeviceState
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.launcher.LauncherActivity
import uk.co.tsasystems.tvhub.service.HubService

/**
 * Enabled by the user in Android Accessibility settings. It:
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
        DeviceState.lastInputAt = android.os.SystemClock.elapsedRealtime()
        val panel = uk.co.tsasystems.tvhub.overlay.QuickControls
        if (panel.matches(event.keyCode)) {
            if (event.action == KeyEvent.ACTION_UP) panel.toggle(this)
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_HOME && Prefs.homeOverride) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                panel.close()
                LauncherActivity.bringToFront(this)
            }
            return true
        }
        if (panel.visible) return false
        if (Prefs.voiceRemoteKey && event.keyCode in setOf(KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_ASSIST, KeyEvent.KEYCODE_VOICE_ASSIST)) {
            if (event.action == KeyEvent.ACTION_UP) uk.co.tsasystems.tvhub.voice.VoiceAssistant.toggle()
            return true
        }
        if (uk.co.tsasystems.tvhub.remote.RemoteButtons.onKey(event)) return true
        return false
    }

    override fun onInterrupt() {}

    /** Captures the screen (Android 11+). Protected video (DRM) comes out black. */
    fun screenshot(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val bitmap = try {
                        Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)?.copy(Bitmap.Config.ARGB_8888, false)
                    } finally {
                        buffer.close()
                    }
                    callback(bitmap)
                }

                override fun onFailure(errorCode: Int) = callback(null)
            })
        } catch (e: Exception) {
            callback(null)
        }
    }

    override fun onDestroy() {
        uk.co.tsasystems.tvhub.overlay.QuickControls.closeFor(this)
        instance = null
        DeviceState.accessibilityActive.value = false
        super.onDestroy()
    }
}
