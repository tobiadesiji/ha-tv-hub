package uk.co.tsasystems.tvhub.web

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.kiosk.Kiosk
import java.lang.ref.WeakReference

/**
 * Full-screen web page or Home Assistant dashboard, driven by the remote with a pointer:
 * arrows move it, OK taps (hold for a long press), pushing past the top or bottom scrolls whatever
 * is under the pointer, channel up/down scrolls a page. Back goes back in history, then closes.
 */
class WebActivity : Activity() {

    companion object {
        private const val EXTRA_URL = "url"
        private var current: WeakReference<WebActivity>? = null

        fun open(context: Context, url: String) {
            if (url.isBlank()) return
            val intent = Intent(context, WebActivity::class.java).putExtra(EXTRA_URL, url)
            CommandRouter.startActivity(context, intent)
        }

        fun reloadCurrent() {
            current?.get()?.webView?.reload()
        }

        /** The address of the page on screen, or "" when no web page is open. */
        val currentUrl: String get() = current?.get()?.let { a -> if (a.isFinishing) null else a.webView.url } ?: ""

        /** Clears the web view's cache (pages and images); sign-ins and settings stay. */
        fun clearCache(context: Context) {
            val open = current?.get()?.webView
            if (open != null) {
                open.clearCache(true)
                open.reload()
            } else {
                runCatching { WebView(context.applicationContext).apply { clearCache(true); destroy() } }
            }
        }
    }

    private lateinit var webView: WebView
    private lateinit var pointer: PointerView
    private val main = Handler(Looper.getMainLooper())
    private var px = 0f
    private var py = 0f
    private var okDownAt = 0L

    private val fade = Runnable { pointer.animate().alpha(0.35f).setDuration(400).start() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        webView = HaWebView.create(this)
        pointer = PointerView(this)
        val root = FrameLayout(this)
        root.addView(webView, FrameLayout.LayoutParams(-1, -1))
        root.addView(pointer, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        current = WeakReference(this)
        root.post {
            px = root.width / 2f
            py = root.height / 2f
            showPointer()
        }
        load(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        load(intent)
    }

    private fun load(intent: Intent?) {
        uk.co.tsasystems.tvhub.overlay.QuickControls.close()
        intent?.getStringExtra(EXTRA_URL)?.let { webView.loadUrl(it) }
        webView.requestFocus()
    }

    private fun showPointer() {
        pointer.x0 = px
        pointer.y0 = py
        pointer.invalidate()
        pointer.animate().cancel()
        pointer.alpha = 1f
        main.removeCallbacks(fade)
        main.postDelayed(fade, 4000)
    }

    /** Scrolls the scrollable element under the pointer (through shadow DOM), or the page. */
    private fun scrollBy(dy: Int) {
        val density = resources.displayMetrics.density
        val cssX = px / density
        val cssY = py / density
        val cssDy = dy / density
        webView.evaluateJavascript(
            """
            (function(x, y, dy) {
              let el = document.elementFromPoint(x, y);
              while (el && el.shadowRoot) {
                const inner = el.shadowRoot.elementFromPoint(x, y);
                if (!inner || inner === el) break;
                el = inner;
              }
              while (el) {
                const s = getComputedStyle(el);
                if ((s.overflowY === 'auto' || s.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 2) {
                  el.scrollBy({ top: dy, behavior: 'smooth' });
                  return;
                }
                el = el.parentElement || (el.getRootNode && el.getRootNode().host) || null;
              }
              window.scrollBy({ top: dy, behavior: 'smooth' });
            })($cssX, $cssY, $cssDy);
            """.trimIndent(),
            null,
        )
    }

    private fun touch(action: Int, downTime: Long) {
        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, px, py, 0)
        ev.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(ev)
        ev.recycle()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val w = pointer.width.toFloat()
        val h = pointer.height.toFloat()
        if (w <= 0f) return super.dispatchKeyEvent(event)
        val step = (12f + event.repeatCount * 6f).coerceAtMost(60f) * resources.displayMetrics.density / 2f
        val edge = 24f * resources.displayMetrics.density
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (event.action != KeyEvent.ACTION_DOWN) return true
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> if (py <= edge) scrollBy(-(h * 0.25f).toInt()) else py = (py - step).coerceAtLeast(edge / 2)
                    KeyEvent.KEYCODE_DPAD_DOWN -> if (py >= h - edge) scrollBy((h * 0.25f).toInt()) else py = (py + step).coerceAtMost(h - edge / 2)
                    KeyEvent.KEYCODE_DPAD_LEFT -> px = (px - step).coerceAtLeast(0f)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> px = (px + step).coerceAtMost(w)
                }
                showPointer()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    okDownAt = SystemClock.uptimeMillis()
                    touch(MotionEvent.ACTION_DOWN, okDownAt)
                    pointer.down = true
                    showPointer()
                } else if (event.action == KeyEvent.ACTION_UP) {
                    touch(MotionEvent.ACTION_UP, okDownAt)
                    pointer.down = false
                    showPointer()
                }
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (event.action == KeyEvent.ACTION_DOWN) scrollBy(-(h * 0.8f).toInt())
                return true
            }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (event.action == KeyEvent.ACTION_DOWN) scrollBy((h * 0.8f).toInt())
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (Kiosk.locked) {
                    // Kiosk mode: Back stays on the dashboard; holding it for 3 seconds asks to leave.
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) backDownAt = SystemClock.uptimeMillis()
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
                        SystemClock.uptimeMillis() - backDownAt > 3000 && !askingPin
                    ) {
                        askToLeave()
                    } else if (event.action == KeyEvent.ACTION_UP && SystemClock.uptimeMillis() - backDownAt < 1000) {
                        if (webView.canGoBack()) webView.goBack() else if (webView.url != Kiosk.startUrl()) webView.loadUrl(Kiosk.startUrl())
                    }
                    return true
                }
                if (event.action == KeyEvent.ACTION_UP) {
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
                return true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (Kiosk.locked) {
                    if (event.action == KeyEvent.ACTION_UP && !askingPin) askToLeave()
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private var backDownAt = 0L
    private var askingPin = false

    /** Kiosk mode: the PIN unlocks for 10 minutes and opens the launcher. */
    private fun askToLeave() {
        if (!Kiosk.hasPin) {
            leaveKiosk()
            return
        }
        askingPin = true
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "PIN"
            textSize = 24f
            gravity = android.view.Gravity.CENTER
        }
        val dialog = android.app.AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Leave kiosk mode")
            .setMessage("Enter the PIN to use the TV freely for 10 minutes.")
            .setView(input)
            .setPositiveButton("Unlock") { _, _ ->
                if (Kiosk.checkPin(input.text.toString())) leaveKiosk()
                else android.widget.Toast.makeText(this, "Wrong PIN", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { askingPin = false; webView.requestFocus() }
            .create()
        dialog.show()
        input.requestFocus()
    }

    private fun leaveKiosk() {
        Kiosk.unlock()
        uk.co.tsasystems.tvhub.launcher.LauncherActivity.bringToFront(this)
        finish()
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        main.removeCallbacksAndMessages(null)
        webView.destroy()
        super.onDestroy()
    }

    /** A round pointer with a soft shadow, drawn above the page. */
    private class PointerView(context: Context) : View(context) {
        var x0 = 0f
        var y0 = 0f
        var down = false
            set(v) { field = v; invalidate() }
        private val d = context.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 20, 20, 20); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) }

        init { isFocusable = false; isClickable = false }

        override fun onDraw(canvas: Canvas) {
            val r = (if (down) 9f else 12f) * d
            canvas.drawCircle(x0 + 1.5f * d, y0 + 2.5f * d, r + 2f * d, shadow)
            canvas.drawCircle(x0, y0, r, fill)
            canvas.drawCircle(x0, y0, r, ring)
        }
    }
}
