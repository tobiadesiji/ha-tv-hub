package uk.co.tsasystems.tvhub.screensaver

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.DeviceState
import java.lang.ref.WeakReference

/** Screensaver started on demand from Home Assistant (switch entity). Any key closes it. */
class ScreensaverActivity : Activity() {

    companion object {
        private var current: WeakReference<ScreensaverActivity>? = null

        fun start(context: Context) {
            CommandRouter.startActivity(context, Intent(context, ScreensaverActivity::class.java))
        }

        fun stop() {
            current?.get()?.finish()
        }

        /** Rebuilds the screensaver on screen, if it's showing, so new settings apply at once. */
        fun refresh() {
            current?.get()?.let { a -> a.runOnUiThread { a.rebuild() } }
        }
    }

    private var content: ScreensaverContent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        content = ScreensaverContent(this).also { setContentView(it.build()) }
        current = WeakReference(this)
    }

    private fun rebuild() {
        if (isFinishing) return
        content?.dispose()
        content = ScreensaverContent(this).also { setContentView(it.build()) }
    }

    override fun onStart() {
        super.onStart()
        DeviceState.screensaverActive.value = true
    }

    override fun onStop() {
        DeviceState.screensaverActive.value = false
        super.onStop()
        // A screensaver that is no longer visible has no reason to stay around.
        if (!isFinishing) finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        DeviceState.lastInputAt = android.os.SystemClock.elapsedRealtime()
        if (event.action == KeyEvent.ACTION_UP) finish()
        return true
    }

    override fun onDestroy() {
        content?.dispose()
        if (current?.get() === this) current = null
        super.onDestroy()
    }
}
