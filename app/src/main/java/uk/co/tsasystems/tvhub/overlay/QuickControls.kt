package uk.co.tsasystems.tvhub.overlay

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import org.json.JSONObject
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.EntityState
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaEntityStream
import uk.co.tsasystems.tvhub.remote.RemoteButtons

/** One focusable window. A normal activity window needs no special permission. */
object QuickControls {
    private var panel: Panel? = null
    val visible get() = panel != null

    fun matches(code: Int): Boolean {
        val key = Prefs.getRaw("panel_key")
        return key in setOf("red", "green", "yellow", "blue", "menu") &&
            RemoteButtons.BUTTONS[key]?.contains(code) == true
    }

    fun toggle(context: Context) {
        if (visible) return close()
        val host = if (context is Activity) context else HubAccessibilityService.instance ?: context
        val type = when {
            host is Activity -> WindowManager.LayoutParams.TYPE_APPLICATION_PANEL
            host is HubAccessibilityService -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(host) -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> {
                android.widget.Toast.makeText(host, "Open HA TV Hub → Quick controls", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
        }
        val next = Panel(host)
        panel = next
        try {
            next.show(type)
        } catch (e: RuntimeException) {
            android.util.Log.w("QuickControls", "Panel unavailable", e)
            close()
        }
    }

    fun closeFor(owner: Context) {
        if (panel?.host === owner) close()
    }

    fun close() {
        val old = panel ?: return
        panel = null
        old.dispose()
    }

    private class Panel(val host: Context) {
        private val wm = host.getSystemService(WindowManager::class.java)
        private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        private val stream = HaEntityStream()
        private val cfg = LauncherConfigStore.config.value
        private var camera: ExoPlayer? = null
        private var lookup: Job? = null
        private val rows = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        private val scroll = object : ScrollView(host) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) close()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.parseColor("#FA0D192B"))
            addView(rows)
        }

        private fun dp(n: Int) = (n * host.resources.displayMetrics.density).toInt()
        private fun label(value: String, size: Float) = TextView(host).apply {
            text = value
            textSize = size
            setTextColor(Color.parseColor("#C5DFFA"))
            setPadding(dp(6), dp(4), dp(6), dp(8))
            rows.addView(this)
        }

        private fun button(value: String, action: () -> Unit): Button {
            fun shape(colour: String) = GradientDrawable().apply {
                setColor(Color.parseColor(colour))
                cornerRadius = dp(14).toFloat()
            }
            return Button(host).apply {
                isAllCaps = false
                text = value
                textSize = 16f
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(14), dp(6), dp(14), dp(6))
                setTextColor(Color.WHITE)
                background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), shape("#2464A5"))
                    addState(intArrayOf(), shape("#1D3048"))
                }
                setOnClickListener { action() }
                rows.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
        }

        fun show(type: Int) {
            label("Quick controls", 23f)
            val status = label(cfg.title ?: Prefs.deviceName, 14f)
            val tiles = cfg.tiles.distinctBy { it.entity }.filter {
                it.entity.substringBefore('.') in setOf("light", "switch", "fan", "scene", "script", "climate", "cover", "media_player")
            }
            val controls = tiles.associate { tile ->
                val id = tile.entity
                val btn = button(tile.name ?: id) {
                    val current = stream.states.value[id]
                    if (current == null || current.state == "unavailable" ||
                        (current.state == "unknown" && !id.startsWith("scene.") && !id.startsWith("script."))) {
                        status.text = "Waiting for Home Assistant"
                    } else perform(status) { activate(current) }
                }
                if (id.startsWith("climate.") || id.startsWith("light.")) {
                    btn.setOnKeyListener { _, code, event ->
                        if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return@setOnKeyListener false
                        val entity = stream.states.value[id]
                        if (entity != null && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)
                            perform(status) { adjust(entity, if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1) }
                        true
                    }
                }
                id to btn
            }
            val cameras = runCatching { JSONObject(Prefs.launcherConfigJson).optJSONArray("room_cameras") }.getOrNull()
            val preview = PlayerView(host).apply {
                useController = false
                visibility = View.GONE
                isFocusable = false
            }
            rows.addView(preview, LinearLayout.LayoutParams(-1, dp(146)))
            for (i in 0 until (cameras?.length() ?: 0)) {
                val id = cameras?.optString(i) ?: continue
                button("View  " + id.substringAfter('.').replace('_', ' ')) {
                    playCamera(id, preview, status)
                }
            }
            if (tiles.isEmpty() && (cameras?.length() ?: 0) == 0)
                label("Choose Room setup or add tiles on the admin page.", 16f)
            else label("Left / right adjusts brightness or temperature.", 14f)
            val done = button("Close") { close() }
            val lp = WindowManager.LayoutParams(dp(312), -1, type, WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.END or Gravity.TOP
            if (host is Activity) lp.token = host.window.decorView.windowToken
            wm.addView(scroll, lp)
            (controls.values.firstOrNull() ?: done).requestFocus()
            stream.watch(controls.keys)
            scope.launch {
                stream.states.collect { states ->
                    for (tile in tiles) {
                        val e = states[tile.entity]
                        val name = tile.name ?: e?.friendlyName ?: tile.entity.substringAfter('.').replace('_',' ')
                        val value = when {
                            e == null -> "…"
                            tile.entity.startsWith("scene.") || tile.entity.startsWith("script.") -> "Run"
                            tile.entity.startsWith("climate.") -> e.attributes.optString("temperature").takeIf { it.isNotBlank() && it != "null" }?.plus("°") ?: e.state
                            else -> e.state
                        }
                        controls[tile.entity]?.text = "$name   ·   $value"
                    }
                }
            }
        }

        private fun perform(status: TextView, action: suspend () -> Boolean) {
            scope.launch {
                status.text = if (action()) cfg.title ?: Prefs.deviceName else "Could not change this control"
            }
        }

        private suspend fun activate(e: EntityState): Boolean {
            val data = JSONObject().put("entity_id", e.entityId)
            return when (e.entityId.substringBefore('.')) {
                "media_player" -> HaApi.callService("media_player", "media_play_pause", data)
                "cover" -> HaApi.callService("cover", "toggle", data)
                else -> HaApi.activate(e.entityId)
            }
        }

        private suspend fun adjust(e: EntityState, direction: Int): Boolean {
            val data = JSONObject().put("entity_id", e.entityId)
            if (e.entityId.startsWith("light."))
                return HaApi.callService("light", "turn_on", data.put("brightness_step_pct", direction * 10))
            val a = e.attributes
            val temp = a.optDouble("temperature")
            if (!temp.isFinite()) return false
            val min = a.optDouble("min_temp", 7.0)
            val max = a.optDouble("max_temp", 35.0)
            if (min > max) return false
            val target = (temp + direction * a.optDouble("target_temp_step", 0.5)).coerceIn(min, max)
            return HaApi.callService("climate", "set_temperature", data.put("temperature", target))
        }

        private fun playCamera(id: String, view: PlayerView, status: TextView) {
            lookup?.cancel()
            view.player = null
            camera?.release()
            camera = null
            view.visibility = View.GONE
            status.text = "Opening camera…"
            lookup = scope.launch {
                val url = withContext(Dispatchers.IO) { runCatching { CameraCatalog.streamUrl(id) }.getOrNull() }
                if (url == null) {
                    status.text = "Camera unavailable"
                    return@launch
                }
                val player = ExoPlayer.Builder(host).build()
                camera = player
                player.volume = 0f
                view.visibility = View.VISIBLE
                view.player = player
                player.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        status.text = "Camera unavailable"
                        view.visibility = View.GONE
                    }
                    override fun onRenderedFirstFrame() { status.text = "Live camera" }
                })
                try {
                    player.setMediaItem(MediaItem.fromUri(url))
                    player.prepare()
                    player.play()
                } catch (e: RuntimeException) {
                    view.player = null
                    player.release()
                    camera = null
                    view.visibility = View.GONE
                    status.text = "Camera format unavailable"
                    return@launch
                }
                view.requestRectangleOnScreen(android.graphics.Rect(0, 0, dp(270), dp(146)))
            }
        }

        fun dispose() {
            scope.cancel()
            stream.stop()
            camera?.release()
            runCatching { wm.removeViewImmediate(scroll) }
        }
    }
}
