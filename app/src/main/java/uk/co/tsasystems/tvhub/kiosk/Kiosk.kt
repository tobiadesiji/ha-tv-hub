package uk.co.tsasystems.tvhub.kiosk

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.inputmethod.InputMethodManager
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.web.WebActivity

/**
 * Kiosk mode: the TV stays on one Home Assistant dashboard. Home, Back and other apps lead back to
 * it; leaving takes the PIN (or holding Back for 3 seconds when no PIN is set). Home Assistant can
 * still open apps, pages and cameras, and the screensaver, pop-ups and voice keep working.
 */
object Kiosk {
    private const val TAG = "Kiosk"
    const val KEY_ENABLED = "kiosk_enabled"
    const val KEY_PAGE = "kiosk_page"
    private const val KEY_PIN = "kiosk_pin"
    private const val UNLOCK_MS = 10 * 60_000L

    @Volatile private var unlockedUntil = 0L
    @Volatile private var allowedPackage: String? = null

    var enabled: Boolean
        get() = Prefs.getRaw(KEY_ENABLED) == "true"
        set(v) {
            Prefs.setRaw(KEY_ENABLED, v.toString())
            if (v) unlockedUntil = 0L
        }

    /** The dashboard path (such as /lovelace/home) or full address the kiosk shows. */
    var page: String
        get() = Prefs.getRaw(KEY_PAGE).ifBlank { "/" }
        set(v) = Prefs.setRaw(KEY_PAGE, v.trim())

    val hasPin: Boolean get() = Prefs.getRaw(KEY_PIN).isNotBlank()

    fun setPin(pin: String) = Prefs.setInternal(KEY_PIN, pin.filter { it.isDigit() }.take(8))

    fun checkPin(pin: String) = hasPin && pin == Prefs.getRaw(KEY_PIN)

    /** True while kiosk mode is on and nobody has unlocked it with the PIN. */
    val locked: Boolean get() = enabled && SystemClock.elapsedRealtime() > unlockedUntil

    fun startUrl(): String {
        val p = page
        return if (p.startsWith("http://") || p.startsWith("https://")) p
        else Prefs.haUrl.trimEnd('/') + (if (p.startsWith("/")) p else "/$p")
    }

    /** Opens the kiosk dashboard (or, outside kiosk mode, the same start page). */
    fun goToDashboard(context: Context) {
        allowedPackage = null
        WebActivity.open(context, startUrl())
    }

    /** Lets people leave kiosk mode for a while (after the PIN). */
    fun unlock() {
        unlockedUntil = SystemClock.elapsedRealtime() + UNLOCK_MS
        Log.i(TAG, "Unlocked for ${UNLOCK_MS / 60_000} minutes")
    }

    fun lockNow() {
        unlockedUntil = 0L
    }

    /** Home Assistant asked for this app: let it stay in front until the next app change. */
    fun allow(pkg: String) {
        allowedPackage = pkg
    }

    /** Called when the app in front changes; brings the dashboard back if kiosk mode is on. */
    fun onForeground(context: Context, pkg: String) {
        if (!locked || pkg.isBlank() || pkg == context.packageName) return
        if (pkg == allowedPackage || pkg == "com.android.systemui" || isKeyboard(context, pkg)) return
        allowedPackage = null
        Log.i(TAG, "$pkg came to the front: back to the kiosk dashboard")
        goToDashboard(context)
    }

    private fun isKeyboard(context: Context, pkg: String) = runCatching {
        context.getSystemService(InputMethodManager::class.java)?.enabledInputMethodList?.any { it.packageName == pkg } == true
    }.getOrDefault(false)
}
