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
                    pointer.pressed = true
                    showPointer()
                } else if (event.action == KeyEvent.ACTION_UP) {
                    touch(MotionEvent.ACTION_UP, okDownAt)
                    pointer.pressed = false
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
                if (event.action == KeyEvent.ACTION_UP) {
                    if (webView.canGoBack()) webView.goBack() else finish()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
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
        var pressed = false
            set(v) { field = v; invalidate() }
        private val d = context.resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(200, 20, 20, 20); style = Paint.Style.STROKE; strokeWidth = 2.5f * d
        }
        private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(70, 0, 0, 0) }

        init { isFocusable = false; isClickable = false }

        override fun onDraw(canvas: Canvas) {
            val r = (if (pressed) 9f else 12f) * d
            canvas.drawCircle(x0 + 1.5f * d, y0 + 2.5f * d, r + 2f * d, shadow)
            canvas.drawCircle(x0, y0, r, fill)
            canvas.drawCircle(x0, y0, r, ring)
        }
    }
}
