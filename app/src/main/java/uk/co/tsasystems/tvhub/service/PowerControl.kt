package uk.co.tsasystems.tvhub.service

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * Turning the TV on and off from Home Assistant.
 *
 * On wakes the box; with HDMI-CEC on (most TVs call it Anynet+, Bravia Sync, SimpLink…) the TV
 * turns on with it. Off puts the box to sleep through the accessibility service, and CEC turns the
 * TV off. While the screen is off the app holds a partial wake lock (setting "stay_connected", on by
 * default) so Home Assistant can still reach it to turn it back on.
 */
object PowerControl {
    private const val TAG = "PowerControl"
    private var standbyLock: PowerManager.WakeLock? = null

    var stayConnected: Boolean
        get() = Prefs.getRaw("stay_connected") != "false"
        set(v) = Prefs.setInternal("stay_connected", v.toString())

    @Suppress("DEPRECATION")
    @SuppressLint("WakelockTimeout")
    fun turnOn(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        if (pm.isInteractive) return
        // A full wake lock with ACQUIRE_CAUSES_WAKEUP turns the screen on, which wakes the TV over CEC.
        val wl = pm.newWakeLock(
            PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "tvhub:power-on",
        )
        wl.acquire(5_000)
        Log.i(TAG, "Woke the screen")
    }

    /** Returns false if the accessibility service (needed to sleep the box) isn't on. */
    fun turnOff(): Boolean {
        val svc = HubAccessibilityService.instance
        if (svc == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            Log.w(TAG, "Turning the TV off needs the accessibility service (Android 9+)")
            return false
        }
        return svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
    }

    /** Called when the screen turns off or on. */
    @SuppressLint("WakelockTimeout")
    fun onScreen(context: Context, on: Boolean) {
        if (on || !stayConnected) {
            standbyLock?.let { if (it.isHeld) it.release() }
            standbyLock = null
            return
        }
        if (standbyLock?.isHeld == true) return
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        standbyLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvhub:standby").apply {
            setReferenceCounted(false)
            acquire()
        }
        Log.i(TAG, "Screen off: staying connected for Home Assistant")
    }
}
