package uk.co.tsasystems.tvhub.remote

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.esphome.EspHomeServer

/**
 * Turns remote buttons into Home Assistant triggers: an event entity ("Remote button") with
 * `<button>_press`, `<button>_double_press` and `<button>_long_press`, plus an
 * `esphome.tvhub_remote_button` event with the button, the action and the TV.
 *
 * Buttons pass through to the TV as usual. Buttons listed as "taken over" (e.g. the colour buttons)
 * only go to Home Assistant, and get double and long presses.
 */
object RemoteButtons {
    /** Buttons that can be reported; name to key codes. */
    val BUTTONS: LinkedHashMap<String, IntArray> = linkedMapOf(
        "up" to intArrayOf(KeyEvent.KEYCODE_DPAD_UP),
        "down" to intArrayOf(KeyEvent.KEYCODE_DPAD_DOWN),
        "left" to intArrayOf(KeyEvent.KEYCODE_DPAD_LEFT),
        "right" to intArrayOf(KeyEvent.KEYCODE_DPAD_RIGHT),
        "ok" to intArrayOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER),
        "back" to intArrayOf(KeyEvent.KEYCODE_BACK),
        "menu" to intArrayOf(KeyEvent.KEYCODE_MENU),
        "play_pause" to intArrayOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE),
        "next" to intArrayOf(KeyEvent.KEYCODE_MEDIA_NEXT),
        "previous" to intArrayOf(KeyEvent.KEYCODE_MEDIA_PREVIOUS),
        "rewind" to intArrayOf(KeyEvent.KEYCODE_MEDIA_REWIND),
        "fast_forward" to intArrayOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD),
        "channel_up" to intArrayOf(KeyEvent.KEYCODE_CHANNEL_UP),
        "channel_down" to intArrayOf(KeyEvent.KEYCODE_CHANNEL_DOWN),
        "red" to intArrayOf(KeyEvent.KEYCODE_PROG_RED),
        "green" to intArrayOf(KeyEvent.KEYCODE_PROG_GREEN),
        "yellow" to intArrayOf(KeyEvent.KEYCODE_PROG_YELLOW),
        "blue" to intArrayOf(KeyEvent.KEYCODE_PROG_BLUE),
        "guide" to intArrayOf(KeyEvent.KEYCODE_GUIDE),
        "info" to intArrayOf(KeyEvent.KEYCODE_INFO),
        "captions" to intArrayOf(KeyEvent.KEYCODE_CAPTIONS),
        "bookmark" to intArrayOf(KeyEvent.KEYCODE_BOOKMARK),
        "input" to intArrayOf(KeyEvent.KEYCODE_TV_INPUT),
        "settings" to intArrayOf(KeyEvent.KEYCODE_SETTINGS),
        "user_1" to intArrayOf(KeyEvent.KEYCODE_BUTTON_1),
        "user_2" to intArrayOf(KeyEvent.KEYCODE_BUTTON_2),
        "user_3" to intArrayOf(KeyEvent.KEYCODE_BUTTON_3),
        "user_4" to intArrayOf(KeyEvent.KEYCODE_BUTTON_4),
    ).also { m -> for (d in 0..9) m["digit_$d"] = intArrayOf(KeyEvent.KEYCODE_0 + d) }

    private val byCode: Map<Int, String> = BUTTONS.flatMap { (name, codes) -> codes.map { it to name } }.toMap()

    val EVENT_TYPES: List<String> = BUTTONS.keys.flatMap { listOf("${it}_press", "${it}_double_press", "${it}_long_press") }

    private const val LONG_MS = 600L
    private const val DOUBLE_MS = 350L

    private val main = Handler(Looper.getMainLooper())
    private val longFired = HashSet<String>()
    private val pendingSingle = HashMap<String, Runnable>()
    private val lastUp = HashMap<String, Long>()

    /** For the admin page: the last button seen, so people can find the name of a button. */
    private val _last = MutableStateFlow("")
    val last: StateFlow<String> = _last

    fun takenOver(): Set<String> = Prefs.remoteCapture

    /**
     * Called by the accessibility service for every key. Returns true to stop the TV acting on it.
     */
    fun onKey(event: KeyEvent): Boolean {
        val name = byCode[event.keyCode] ?: return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) _last.value = name
        if (!Prefs.remoteEvents) return false
        val captured = name in takenOver()
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                longFired.remove(name)
                val r = Runnable {
                    if (!longFired.contains(name) && downAt[name] != null) {
                        longFired += name
                        fire(name, "long_press")
                    }
                }
                longTimers[name] = r
                main.postDelayed(r, LONG_MS)
                downAt[name] = SystemClock.uptimeMillis()
            }
            KeyEvent.ACTION_UP -> {
                downAt.remove(name)
                longTimers.remove(name)?.let { main.removeCallbacks(it) }
                if (longFired.remove(name)) return captured
                if (captured) {
                    // Wait briefly for a second press so a double press isn't also two single presses.
                    val now = SystemClock.uptimeMillis()
                    val pending = pendingSingle.remove(name)
                    if (pending != null && now - (lastUp[name] ?: 0) <= DOUBLE_MS) {
                        main.removeCallbacks(pending)
                        fire(name, "double_press")
                    } else {
                        val r = Runnable { pendingSingle.remove(name); fire(name, "press") }
                        pendingSingle[name] = r
                        main.postDelayed(r, DOUBLE_MS)
                    }
                    lastUp[name] = now
                } else {
                    // Passed-through buttons are reported straight away; two quick presses also give a double.
                    val now = SystemClock.uptimeMillis()
                    fire(name, "press")
                    if (now - (lastUp[name] ?: 0) <= DOUBLE_MS) fire(name, "double_press")
                    lastUp[name] = now
                }
            }
        }
        return captured
    }

    private val downAt = HashMap<String, Long>()
    private val longTimers = HashMap<String, Runnable>()

    private fun fire(button: String, action: String) {
        EspHomeServer.current?.fireRemoteButton(button, action)
        uk.co.tsasystems.tvhub.mqtt.MqttBridge.current?.publishEvent("remote_button", JSONObject().put("button", button).put("action", action))
    }
}
