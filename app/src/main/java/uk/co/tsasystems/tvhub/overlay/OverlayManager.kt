package uk.co.tsasystems.tvhub.overlay

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import okhttp3.Request
import org.json.JSONObject
import uk.co.tsasystems.tvhub.access.HubAccessibilityService
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.mqtt.MqttBridge
import kotlin.concurrent.thread

/**
 * Pop-ups drawn over whatever is playing: notification cards and a picture-in-picture camera.
 *
 * Drawn through the accessibility service (TYPE_ACCESSIBILITY_OVERLAY, no extra permission) when it
 * is running, otherwise as TYPE_APPLICATION_OVERLAY if "display over other apps" was granted.
 * All methods must be called on the main thread.
 */
object OverlayManager {
    private const val TAG = "OverlayManager"
    private val main = Handler(Looper.getMainLooper())

    private class Shown(val wm: WindowManager, val view: View)

    private var notification: Shown? = null
    private var notificationId: String? = null
    private val notificationTimeout = Runnable { dismissNotification("timeout") }

    private var camera: Shown? = null
    private var player: ExoPlayer? = null
    private val cameraTimeout = Runnable { closeCamera() }

    private data class Target(val context: Context, val wm: WindowManager, val type: Int)

    private fun target(context: Context): Target? {
        HubAccessibilityService.instance?.let { svc ->
            return Target(svc, svc.getSystemService(WindowManager::class.java), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        }
        if (Settings.canDrawOverlays(context)) {
            return Target(context, context.getSystemService(WindowManager::class.java), WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        }
        Log.w(TAG, "No way to draw overlays: enable the accessibility service or grant SYSTEM_ALERT_WINDOW")
        return null
    }

    private fun Context.dp(v: Number): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun gravityFor(position: String): Int = when (position) {
        "top_left" -> Gravity.TOP or Gravity.START
        "top" -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
        "bottom_left" -> Gravity.BOTTOM or Gravity.START
        "bottom" -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        "bottom_right" -> Gravity.BOTTOM or Gravity.END
        "center" -> Gravity.CENTER
        else -> Gravity.TOP or Gravity.END
    }

    private fun card(ctx: Context): GradientDrawable = GradientDrawable().apply {
        cornerRadius = ctx.dp(18).toFloat()
        setColor(Color.argb(235, 18, 24, 38))
        setStroke(ctx.dp(1), Color.argb(70, 255, 255, 255))
    }

    // ---------------------------------------------------------------- notifications

    /**
     * `{"action":"notify","title":"Front door","message":"Someone is at the door",
     *   "duration":10,"position":"top_right","image":"https://.../snapshot.jpg",
     *   "actions":[{"id":"show_camera","title":"Show camera"},{"id":"ignore","title":"Ignore"}],
     *   "tag":"front_door"}`
     */
    fun showNotification(context: Context, cmd: JSONObject) {
        val t = target(context) ?: return
        closeNotification()
        val ctx = t.context
        val actions = cmd.optJSONArray("actions")
        val hasActions = actions != null && actions.length() > 0
        val tag = cmd.optString("tag").ifBlank { null }

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = card(ctx)
            setPadding(ctx.dp(20), ctx.dp(16), ctx.dp(20), ctx.dp(16))
        }

        val image = cmd.optString("image")
        if (image.isNotBlank()) {
            val iv = ImageView(ctx).apply {
                adjustViewBounds = true
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            root.addView(iv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(170)).apply {
                bottomMargin = ctx.dp(12)
            })
            loadImage(image, iv)
        }

        cmd.optString("title").takeIf { it.isNotBlank() }?.let { title ->
            root.addView(TextView(ctx).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                typeface = Typeface.DEFAULT_BOLD
            })
        }
        cmd.optString("message").takeIf { it.isNotBlank() }?.let { msg ->
            root.addView(TextView(ctx).apply {
                text = msg
                setTextColor(Color.argb(230, 255, 255, 255))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setPadding(0, ctx.dp(4), 0, 0)
            })
        }

        if (hasActions) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, ctx.dp(12), 0, 0)
            }
            for (i in 0 until actions!!.length()) {
                val a = actions.optJSONObject(i) ?: continue
                val id = a.optString("id").ifBlank { "action_$i" }
                val button = Button(ctx).apply {
                    text = a.optString("title", id)
                    isAllCaps = false
                    setOnClickListener {
                        MqttBridge.current?.publishEvent(
                            "action",
                            JSONObject().put("action", id).put("tag", tag ?: JSONObject.NULL),
                        )
                        a.optJSONObject("command")?.let { inner ->
                            uk.co.tsasystems.tvhub.commands.CommandRouter.run(ctx, inner)
                        }
                        closeNotification()
                    }
                    setOnKeyListener { _, keyCode, event ->
                        if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                            dismissNotification("back")
                            true
                        } else {
                            false
                        }
                    }
                }
                row.addView(button, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = ctx.dp(8) })
            }
            root.addView(row)
        }

        val passThrough =
            if (hasActions) 0
            else (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or passThrough
        val lp = WindowManager.LayoutParams(
            ctx.dp(cmd.optInt("width", 420)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            t.type,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = gravityFor(cmd.optString("position", "top_right"))
            x = ctx.dp(32)
            y = ctx.dp(32)
        }

        try {
            t.wm.addView(root, lp)
        } catch (e: Exception) {
            Log.w(TAG, "addView failed", e)
            return
        }
        notification = Shown(t.wm, root)
        notificationId = tag
        if (hasActions) root.getChildAt(root.childCount - 1)?.let { (it as? LinearLayout)?.getChildAt(0)?.requestFocus() }

        val seconds = cmd.optInt("duration", if (hasActions) 30 else 8)
        main.removeCallbacks(notificationTimeout)
        if (seconds > 0) main.postDelayed(notificationTimeout, seconds * 1000L)
    }

    private fun dismissNotification(reason: String) {
        if (notification == null) return
        MqttBridge.current?.publishEvent(
            "dismissed",
            JSONObject().put("reason", reason).put("tag", notificationId ?: JSONObject.NULL),
        )
        closeNotification()
    }

    fun closeNotification() {
        main.removeCallbacks(notificationTimeout)
        notification?.let { runCatching { it.wm.removeView(it.view) } }
        notification = null
        notificationId = null
    }

    private fun loadImage(url: String, into: ImageView) {
        thread(name = "overlay-image") {
            try {
                val req = Request.Builder().url(if (url.startsWith("/")) Prefs.haUrl + url else url)
                if (url.startsWith("/") || url.startsWith(Prefs.haUrl)) {
                    req.header("Authorization", "Bearer ${Prefs.haToken}")
                }
                val bmp = HaApi.http.newCall(req.build()).execute().use { resp ->
                    resp.body?.byteStream()?.let { BitmapFactory.decodeStream(it) }
                }
                if (bmp != null) main.post { into.setImageBitmap(bmp) }
            } catch (e: Exception) {
                Log.w(TAG, "Image load failed: $url", e)
            }
        }
    }

    // ---------------------------------------------------------------- camera

    /**
     * `{"action":"camera","stream":"Front_door_low","title":"Front door","duration":60,
     *   "position":"top_right","size":"medium","audio":false}`
     * or `"url":"rtsp://..."` / an HLS `.m3u8` URL instead of `stream`.
     */
    @OptIn(UnstableApi::class)
    fun showCamera(context: Context, cmd: JSONObject) {
        val t = target(context) ?: return
        closeCamera()
        val ctx = t.context

        val url = cmd.optString("url").ifBlank {
            val stream = cmd.optString("stream")
            if (stream.isBlank()) {
                Log.w(TAG, "camera command needs stream or url")
                return
            }
            Prefs.cameraUrlTemplate.replace("{stream}", stream).replace("{ha_host}", Prefs.haHost)
        }

        val (w, h) = when (cmd.optString("size", "medium")) {
            "small" -> 320 to 180
            "large" -> 640 to 360
            "full" -> -1 to -1
            else -> 448 to 252
        }

        val frame = FrameLayout(ctx).apply {
            background = card(ctx)
            setPadding(ctx.dp(6), ctx.dp(6), ctx.dp(6), ctx.dp(6))
            clipToOutline = true
        }

        val exo = ExoPlayer.Builder(ctx)
            .setLoadControl(
                DefaultLoadControl.Builder()
                    .setBufferDurationsMs(500, 2000, 250, 500)
                    .build()
            )
            .build()
        exo.volume = if (cmd.optBoolean("audio", false)) 1f else 0f
        val item = MediaItem.fromUri(url)
        if (url.startsWith("rtsp")) {
            exo.setMediaSource(RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(item))
        } else {
            exo.setMediaItem(item)
        }
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Camera stream error: ${error.message}; retrying")
                main.postDelayed({
                    if (player === exo) {
                        exo.prepare()
                        exo.play()
                    }
                }, 3000)
            }
        })
        exo.playWhenReady = true
        exo.prepare()
        player = exo

        val pv = PlayerView(ctx).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            this.player = exo
            setShutterBackgroundColor(Color.BLACK)
        }
        frame.addView(pv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        cmd.optString("title").takeIf { it.isNotBlank() }?.let { title ->
            frame.addView(TextView(ctx).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                setBackgroundColor(Color.argb(140, 0, 0, 0))
                setPadding(ctx.dp(10), ctx.dp(4), ctx.dp(10), ctx.dp(4))
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START,
            ))
        }

        val lp = WindowManager.LayoutParams(
            if (w < 0) WindowManager.LayoutParams.MATCH_PARENT else ctx.dp(w),
            if (h < 0) WindowManager.LayoutParams.MATCH_PARENT else ctx.dp(h),
            t.type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = gravityFor(cmd.optString("position", "top_right"))
            x = if (w < 0) 0 else ctx.dp(32)
            y = if (h < 0) 0 else ctx.dp(32)
        }

        try {
            t.wm.addView(frame, lp)
        } catch (e: Exception) {
            Log.w(TAG, "addView failed", e)
            exo.release()
            player = null
            return
        }
        camera = Shown(t.wm, frame)

        val seconds = cmd.optInt("duration", 60)
        main.removeCallbacks(cameraTimeout)
        if (seconds > 0) main.postDelayed(cameraTimeout, seconds * 1000L)
    }

    fun closeCamera() {
        main.removeCallbacks(cameraTimeout)
        player?.release()
        player = null
        camera?.let { runCatching { it.wm.removeView(it.view) } }
        camera = null
    }

    fun closeAll() {
        closeNotification()
        closeCamera()
    }
}
