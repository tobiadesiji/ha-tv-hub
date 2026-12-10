package uk.co.tsasystems.tvhub.screensaver

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.web.HaWebView
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Screensaver content shared by [ScreensaverActivity] (started from HA) and [HubDreamService]
 * (the system screensaver). Modes:
 * - `clock`: large clock, date and weather, drifting slowly to avoid burn-in
 * - `url`: any web page, e.g. a fireplace web app
 * - `dashboard`: an HA dashboard path, signed in with the token
 */
class ScreensaverContent(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    fun build(): View = when (Prefs.screensaverMode) {
        "url" -> web(Prefs.screensaverUrl)
        "dashboard" -> web(Prefs.haUrl + Prefs.screensaverUrl.let { if (it.startsWith("/")) it else "/$it" })
        else -> clock()
    }

    fun dispose() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
    }

    private fun web(url: String): View {
        if (url.isBlank()) return clock()
        val wv = HaWebView.create(context)
        wv.isFocusable = false
        wv.loadUrl(url)
        return wv
    }

    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics,
    ).toInt()

    private fun clock(): View {
        val root = FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(4, 8, 18), Color.rgb(10, 22, 40), Color.rgb(2, 4, 10)),
            )
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val time = TextClock(context).apply {
            format12Hour = "HH:mm"
            format24Hour = "HH:mm"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 120f)
            typeface = Typeface.create("sans-serif-thin", Typeface.NORMAL)
        }
        val date = TextClock(context).apply {
            format12Hour = "EEEE d MMMM"
            format24Hour = "EEEE d MMMM"
            setTextColor(Color.argb(200, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
        }
        val weather = TextView(context).apply {
            setTextColor(Color.argb(190, 255, 255, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(0, dp(12), 0, 0)
        }
        column.addView(time)
        column.addView(date)
        column.addView(weather)
        root.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER,
        ))

        // Weather from HA, refreshed every 10 minutes.
        val entity = Prefs.weatherEntity.ifBlank { LauncherConfigStore.config.value.weatherEntity ?: "" }
        if (entity.isNotBlank()) scope.launch {
            while (true) {
                HaApi.getState(entity)?.let { s ->
                    val temp = s.attributes.optDouble("temperature", Double.NaN)
                    val unit = s.attributes.optString("temperature_unit", "°")
                    val cond = s.state.replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
                    weather.text = if (temp.isNaN()) cond else "${temp.roundToInt()}$unit  ·  $cond"
                }
                delay(10 * 60_000L)
            }
        }

        // Drift the clock around the screen once a minute.
        val drift = object : Runnable {
            override fun run() {
                val maxX = (root.width - column.width) / 2f
                val maxY = (root.height - column.height) / 2f
                if (maxX > 0 && maxY > 0) {
                    column.animate()
                        .translationX(Random.nextFloat() * 2 * maxX * 0.8f - maxX * 0.8f)
                        .translationY(Random.nextFloat() * 2 * maxY * 0.8f - maxY * 0.8f)
                        .setDuration(4000)
                        .start()
                }
                handler.postDelayed(this, 60_000)
            }
        }
        handler.postDelayed(drift, 60_000)
        return root
    }
}
