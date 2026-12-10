package uk.co.tsasystems.tvhub.voice

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import uk.co.tsasystems.tvhub.access.HubAccessibilityService

/**
 * The voice pill at the bottom of the screen: a dot that breathes with your voice while listening,
 * and what you said / what Home Assistant answered. Drawn over any app.
 */
object VoiceOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: LinearLayout? = null
    private var dot: View? = null
    private var label: TextView? = null
    private val hideRunnable = Runnable { hideNow() }
    private val pulse = object : Runnable {
        override fun run() {
            val d = dot ?: return
            val lvl = VoiceAssistant.level()
            val s = 1f + lvl * 0.9f
            d.animate().scaleX(s).scaleY(s).setDuration(90).start()
            main.postDelayed(this, 100)
        }
    }

    private fun Context.dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun colorFor(phase: VoiceAssistant.Phase) = when (phase) {
        VoiceAssistant.Phase.LISTENING -> Color.rgb(90, 200, 250)
        VoiceAssistant.Phase.THINKING -> Color.rgb(250, 204, 21)
        VoiceAssistant.Phase.SPEAKING -> Color.rgb(74, 222, 128)
        VoiceAssistant.Phase.ERROR -> Color.rgb(248, 113, 113)
        else -> Color.rgb(148, 163, 184)
    }

    /** Shows or updates the pill. Call on the main thread. */
    fun show(context: Context, phase: VoiceAssistant.Phase, text: String) {
        main.removeCallbacks(hideRunnable)
        if (root == null && !create(context)) return
        dot?.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(colorFor(phase))
        }
        label?.text = text
        main.removeCallbacks(pulse)
        if (phase == VoiceAssistant.Phase.LISTENING) main.post(pulse) else dot?.animate()?.scaleX(1f)?.scaleY(1f)?.start()
        root?.visibility = View.VISIBLE
        root?.let { if (it.alpha < 1f) it.animate().alpha(1f).setDuration(150).start() }
    }

    /** Hides after a pause so the last answer can be read. */
    fun hide(delayMs: Long = 4000) {
        main.removeCallbacks(hideRunnable)
        main.postDelayed(hideRunnable, delayMs)
    }

    private fun hideNow() {
        main.removeCallbacks(pulse)
        val r = root ?: return
        runCatching { wm?.removeView(r) }
        root = null
        dot = null
        label = null
    }

    private fun create(context: Context): Boolean {
        val svc = HubAccessibilityService.instance
        val (ctx, type) = when {
            svc != null -> svc to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(context) -> context to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return false
        }
        val w = ctx.getSystemService(WindowManager::class.java) ?: return false
        val pill = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = ctx.dp(40).toFloat()
                setColor(Color.argb(232, 16, 20, 30))
                setStroke(ctx.dp(1), Color.argb(60, 255, 255, 255))
            }
            setPadding(ctx.dp(22), ctx.dp(14), ctx.dp(26), ctx.dp(14))
        }
        val d = View(ctx)
        pill.addView(d, LinearLayout.LayoutParams(ctx.dp(18), ctx.dp(18)).apply { marginEnd = ctx.dp(16) })
        val t = TextView(ctx).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            maxWidth = ctx.dp(760)
            maxLines = 3
        }
        pill.addView(t)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = ctx.dp(48)
        }
        return try {
            w.addView(pill, lp)
            wm = w
            root = pill
            dot = d
            label = t
            true
        } catch (e: Exception) {
            false
        }
    }
}
