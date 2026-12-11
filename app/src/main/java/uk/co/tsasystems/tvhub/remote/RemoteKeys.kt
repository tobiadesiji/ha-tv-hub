package uk.co.tsasystems.tvhub.remote

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.launcher.LauncherActivity

/**
 * Remote-control keys without ADB:
 * - D-pad, OK, Back, Home: accessibility global actions (D-pad needs Android 13+)
 * - Play/pause, next, previous, rewind, fast forward: media key events to the active media session
 * - Volume: the system volume (follows HDMI-CEC to the TV where the device supports it)
 */
object RemoteKeys {
    private val WAKE_KEYS = setOf(
        "up", "dpad_up", "down", "dpad_down", "left", "dpad_left", "right", "dpad_right",
        "select", "ok", "enter", "center", "dpad_center", "home", "back",
    )

    private const val TAG = "RemoteKeys"

    /** Keys offered to Home Assistant, in display order: id to (name, icon). */
    val KEYS: List<Triple<String, String, String>> = listOf(
        Triple("up", "Remote up", "mdi:chevron-up"),
        Triple("down", "Remote down", "mdi:chevron-down"),
        Triple("left", "Remote left", "mdi:chevron-left"),
        Triple("right", "Remote right", "mdi:chevron-right"),
        Triple("select", "Remote OK", "mdi:checkbox-blank-circle-outline"),
        Triple("back", "Remote back", "mdi:arrow-left"),
        Triple("home", "Remote home", "mdi:home"),
        Triple("play_pause", "Play / pause", "mdi:play-pause"),
        Triple("next", "Next", "mdi:skip-next"),
        Triple("previous", "Previous", "mdi:skip-previous"),
        Triple("rewind", "Rewind", "mdi:rewind"),
        Triple("fast_forward", "Fast forward", "mdi:fast-forward"),
        Triple("volume_up", "Volume up", "mdi:volume-plus"),
        Triple("volume_down", "Volume down", "mdi:volume-minus"),
        Triple("mute", "Mute", "mdi:volume-mute"),
    )

    fun send(context: Context, key: String): Boolean {
        val k = key.trim().lowercase().removePrefix("key_").replace('-', '_')
        val svc = HubAccessibilityService.instance
        when (k) {
            "power" -> return uk.co.tsasystems.tvhub.service.PowerControl.toggle(context)
            "power_on", "turn_on", "wake", "wakeup" -> { uk.co.tsasystems.tvhub.service.PowerControl.turnOn(context); return true }
            "power_off", "turn_off", "sleep" -> return uk.co.tsasystems.tvhub.service.PowerControl.turnOff()
        }
        // Like a real remote: while the TV is asleep, a navigation key wakes it instead.
        val asleep = context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false
        if (asleep && k in WAKE_KEYS) {
            uk.co.tsasystems.tvhub.service.PowerControl.turnOn(context)
            return true
        }
        return when (k) {
            "up", "dpad_up" -> dpad(svc, 16)
            "down", "dpad_down" -> dpad(svc, 17)
            "left", "dpad_left" -> dpad(svc, 18)
            "right", "dpad_right" -> dpad(svc, 19)
            "select", "ok", "enter", "center", "dpad_center" -> dpad(svc, 20)
            "back" -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
            "home" -> { LauncherActivity.bringToFront(context); true }
            "recents" -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS) ?: false
            "notifications" -> svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS) ?: false
            "settings" -> { CommandRouter.startActivity(context, Intent(Settings.ACTION_SETTINGS)); true }
            "play_pause", "media_play_pause" -> media(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
            "play", "media_play" -> media(context, KeyEvent.KEYCODE_MEDIA_PLAY)
            "pause", "media_pause" -> media(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
            "stop", "media_stop" -> media(context, KeyEvent.KEYCODE_MEDIA_STOP)
            "next", "media_next" -> media(context, KeyEvent.KEYCODE_MEDIA_NEXT)
            "previous", "media_previous" -> media(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "rewind", "media_rewind" -> media(context, KeyEvent.KEYCODE_MEDIA_REWIND)
            "fast_forward", "media_fast_forward" -> media(context, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
            "volume_up" -> volume(context, AudioManager.ADJUST_RAISE)
            "volume_down" -> volume(context, AudioManager.ADJUST_LOWER)
            "mute", "volume_mute" -> volume(context, AudioManager.ADJUST_TOGGLE_MUTE)
            else -> false.also { Log.w(TAG, "Unknown key: $key") }
        }
    }

    /** Global D-pad actions 16..20 (GLOBAL_ACTION_DPAD_*) exist from Android 13. */
    private fun dpad(svc: HubAccessibilityService?, action: Int): Boolean {
        if (svc == null) {
            Log.w(TAG, "D-pad keys need the accessibility service")
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Log.w(TAG, "D-pad keys need Android 13 or newer")
            return false
        }
        return svc.performGlobalAction(action)
    }

    private fun media(context: Context, keyCode: Int): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
        return true
    }

    private fun volume(context: Context, direction: Int): Boolean {
        val am = context.getSystemService(AudioManager::class.java) ?: return false
        am.adjustSuggestedStreamVolume(direction, AudioManager.USE_DEFAULT_STREAM_TYPE, AudioManager.FLAG_SHOW_UI)
        return true
    }

    /** Types text into the focused text field (search boxes etc.). */
    fun typeText(text: String, append: Boolean = false): Boolean {
        val svc = HubAccessibilityService.instance ?: return false
        val node = svc.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.isEditable) return false
        val value = if (append) (node.text?.toString() ?: "") + text else text
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
