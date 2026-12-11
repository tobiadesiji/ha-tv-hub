package uk.co.tsasystems.tvhub.screensaver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.compose.ui.graphics.toArgb
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.EntityState
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.launcher.HubTheme
import uk.co.tsasystems.tvhub.web.HaWebView
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Screensaver content shared by [ScreensaverActivity] (started from HA or the idle timer) and
 * [HubDreamService] (the system screensaver). See [ScreensaverConfig] for the modes and options.
 */
class ScreensaverContent(private val context: Context) {

    private val cfg = ScreensaverConfig.load()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private val infoViews = mutableListOf<Pair<TextView, TextView>>() // weather, glance

    fun build(): View {
        val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
        val base: View = when (cfg.mode) {
            "photos" -> photos()
            "image" -> refreshingImage()
            "camera" -> camera()
            "web" -> web(cfg.url)
            "dashboard" -> web(Prefs.haUrl + cfg.url.let { if (it.startsWith("/")) it else "/$it" })
            "black" -> View(context).apply { setBackgroundColor(Color.BLACK) }
            else -> clock()
        }
        root.addView(base, FrameLayout.LayoutParams(MATCH, MATCH))
        // Corner overlays: the small clock and the now-playing card. Two in one place stack up.
        val places = LinkedHashMap<String, LinearLayout>()
        fun place(position: String): LinearLayout = places.getOrPut(position) {
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = horizontalGravity(position)
                root.addView(this, FrameLayout.LayoutParams(WRAP, WRAP, gravityFor(position)).apply {
                    setMargins(dp(40), dp(32), dp(40), dp(36))
                })
            }
        }
        if (cfg.mode !in setOf("clock", "black") && cfg.overlayClock) {
            place(cfg.overlayPosition).addView(overlay())
        }
        if (cfg.showMusic && cfg.mode != "black") {
            val box = place(cfg.musicPosition)
            val card = musicCard()
            val gap = LinearLayout.LayoutParams(WRAP, WRAP).apply {
                if (box.childCount > 0) {
                    if (cfg.musicPosition.startsWith("top")) topMargin = dp(18) else bottomMargin = dp(18)
                }
            }
            // At the top the card goes under the clock; at the bottom, above it.
            if (cfg.musicPosition.startsWith("top")) box.addView(card, gap) else box.addView(card, 0, gap)
        }
        if (cfg.dim > 0) {
            root.addView(View(context).apply { setBackgroundColor(Color.argb(cfg.dim * 255 / 100, 0, 0, 0)) }, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        startInfoUpdates()
        return root
    }

    fun dispose() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        player?.release()
        player = null
    }

    // ------------------------------------------------------------------ helpers

    private val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
    private val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()

    private fun horizontalGravity(p: String) = when {
        p.endsWith("left") -> Gravity.START
        p.endsWith("center") -> Gravity.CENTER_HORIZONTAL
        else -> Gravity.END
    }

    private fun gravityFor(p: String) = when (p) {
        "top_left" -> Gravity.TOP or Gravity.START
        "top_center" -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
        "top_right" -> Gravity.TOP or Gravity.END
        "bottom_left" -> Gravity.BOTTOM or Gravity.START
        "bottom_center" -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        else -> Gravity.BOTTOM or Gravity.END
    }

    private fun text(sp: Float, alpha: Int = 255, thin: Boolean = false, bold: Boolean = false) = TextView(context).apply {
        setTextColor(Color.argb(alpha, 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = when {
            thin -> Typeface.create("sans-serif-thin", Typeface.NORMAL)
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        setShadowLayer(8f, 0f, 1f, Color.argb(120, 0, 0, 0))
    }

    private fun clockView(sp: Float, thin: Boolean) = TextClock(context).apply {
        format12Hour = "HH:mm"
        format24Hour = "HH:mm"
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.create(if (thin) "sans-serif-thin" else "sans-serif-light", Typeface.NORMAL)
        setShadowLayer(10f, 0f, 2f, Color.argb(120, 0, 0, 0))
    }

    private fun dateView(sp: Float) = TextClock(context).apply {
        format12Hour = "EEEE d MMMM"
        format24Hour = "EEEE d MMMM"
        setTextColor(Color.argb(210, 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
    }

    // ------------------------------------------------------------------ clock

    private fun clock(): View {
        val theme = HubTheme.byId(LauncherConfigStore.config.value.theme)
        val root = FrameLayout(context).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                theme.background.map { it.toArgb() }.let { if (it.size == 1) listOf(it[0], it[0]) else it }.toIntArray(),
            )
        }
        val corner = cfg.clockStyle == "corner"
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (corner) Gravity.START else Gravity.CENTER_HORIZONTAL
        }
        val (timeSp, dateSp, infoSp) = when (cfg.clockStyle) {
            "minimal" -> Triple(80f, 20f, 18f)
            "corner" -> Triple(72f, 22f, 20f)
            else -> Triple(120f, 28f, 24f)
        }
        column.addView(clockView(timeSp, thin = cfg.clockStyle != "corner"))
        if (cfg.showDate) column.addView(dateView(dateSp))
        val weather = text(infoSp, 200).apply { setPadding(0, dp(12), 0, 0) }
        val glance = text(infoSp * 0.8f, 180).apply { setPadding(0, dp(8), 0, 0) }
        if (cfg.showWeather) column.addView(weather)
        if (cfg.showGlance) column.addView(glance)
        infoViews += weather to glance

        root.addView(
            column,
            if (corner) FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(64), dp(48), dp(64), dp(56)) }
            else FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER),
        )

        // Move around a little every minute so nothing burns in.
        val drift = object : Runnable {
            override fun run() {
                val range = if (corner) dp(24).toFloat() else 0f
                val maxX = if (corner) range else (root.width - column.width) / 2f * 0.8f
                val maxY = if (corner) range else (root.height - column.height) / 2f * 0.8f
                if (maxX > 0 && maxY > 0) {
                    column.animate()
                        .translationX(Random.nextFloat() * 2 * maxX - maxX)
                        .translationY(Random.nextFloat() * 2 * maxY - maxY)
                        .setDuration(4000)
                        .start()
                }
                handler.postDelayed(this, 60_000)
            }
        }
        handler.postDelayed(drift, 60_000)
        return root
    }

    /** Small clock + weather + glance in a corner, over photos, cameras and pages. */
    private fun overlay(): View {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(110, 0, 0, 0))
            }
            setPadding(dp(22), dp(14), dp(22), dp(16))
        }
        box.addView(clockView(48f, thin = false))
        if (cfg.showDate) box.addView(dateView(16f))
        val weather = text(16f, 210)
        val glance = text(14f, 190).apply { setPadding(0, dp(4), 0, 0) }
        if (cfg.showWeather) box.addView(weather)
        if (cfg.showGlance) box.addView(glance)
        infoViews += weather to glance
        return box
    }

    private fun startInfoUpdates() {
        if (infoViews.isEmpty()) return
        val weatherId = Prefs.weatherEntity.ifBlank { LauncherConfigStore.config.value.weatherEntity ?: "" }
        val glance = LauncherConfigStore.config.value.glance
        scope.launch {
            while (true) {
                val weather = if (cfg.showWeather && weatherId.isNotBlank()) HaApi.getState(weatherId) else null
                val glanceText = if (cfg.showGlance) glance.mapNotNull { g ->
                    HaApi.getState(g.entity)?.let { "${g.icon ?: ""} ${g.name ?: it.friendlyName} ${short(it)}".trim() }
                }.joinToString("     ") else ""
                for ((w, gl) in infoViews) {
                    w.text = weather?.let { weatherText(it) } ?: ""
                    w.visibility = if (w.text.isNullOrEmpty()) View.GONE else View.VISIBLE
                    gl.text = glanceText
                    gl.visibility = if (glanceText.isEmpty()) View.GONE else View.VISIBLE
                }
                delay(2 * 60_000L)
            }
        }
    }

    // ------------------------------------------------------------------ now playing

    private class Playing(val title: String, val artist: String, val source: String, val artKey: String, val art: suspend () -> Bitmap?)

    /** A card with the album art, title, artist and where it's playing; hidden when nothing is. */
    private fun musicCard(): View {
        val art = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.argb(60, 255, 255, 255)) }
        }
        val title = text(22f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val artist = text(17f, alpha = 215).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val source = text(14f, alpha = 150).apply { maxLines = 1 }
        val words = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(6), 0)
            addView(title); addView(artist); addView(source)
        }
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(22), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(18).toFloat(); setColor(Color.argb(150, 0, 0, 0)) }
            addView(art, LinearLayout.LayoutParams(dp(88), dp(88)))
            addView(words, LinearLayout.LayoutParams(dp(360), WRAP))
            visibility = View.GONE
            alpha = 0f
        }
        scope.launch {
            var shownArt = ""
            while (true) {
                val p = nowPlaying()
                if (p == null) {
                    if (card.visibility == View.VISIBLE) card.animate().alpha(0f).setDuration(600).withEndAction { card.visibility = View.GONE }.start()
                } else {
                    title.text = p.title
                    artist.text = p.artist
                    artist.visibility = if (p.artist.isBlank()) View.GONE else View.VISIBLE
                    source.text = p.source
                    if (p.artKey != shownArt) {
                        shownArt = p.artKey
                        val bmp = p.art()
                        art.setImageBitmap(bmp)
                        art.visibility = if (bmp == null) View.GONE else View.VISIBLE
                    }
                    if (card.visibility != View.VISIBLE) {
                        card.visibility = View.VISIBLE
                        card.animate().alpha(1f).setDuration(600).start()
                    }
                }
                delay(5_000)
            }
        }
        return card
    }

    /** What's playing on this TV, else on a Home Assistant media player. */
    private suspend fun nowPlaying(): Playing? {
        val local = uk.co.tsasystems.tvhub.media.MediaWatcher.now.value
        if (local.state == uk.co.tsasystems.tvhub.media.NowPlaying.State.PLAYING && local.title.isNotBlank()) {
            val bmp = uk.co.tsasystems.tvhub.media.MediaWatcher.art.value
            return Playing(
                local.title, local.artist, "On this TV" + if (local.appLabel.isNotBlank()) " · ${local.appLabel}" else "",
                local.title + local.artUri + (bmp?.generationId ?: 0),
            ) { bmp ?: local.artUri.takeIf { it.startsWith("http") }?.let { loadBitmap(it) } }
        }
        if (!Prefs.haConfigured) return null
        val players = withContext(Dispatchers.IO) { HaApi.allStates() }
            .filter { it.entityId.startsWith("media_player.") && it.state == "playing" && it.attributes.optString("media_title").isNotBlank() }
        val pick = if (cfg.musicPlayers.isNotEmpty()) {
            cfg.musicPlayers.firstNotNullOfOrNull { id -> players.firstOrNull { it.entityId == id } }
        } else {
            players.firstOrNull { it.attributes.optString("media_content_type") == "music" }
        } ?: return null
        val a = pick.attributes
        val picture = a.optString("entity_picture")
        return Playing(
            a.optString("media_title"),
            a.optString("media_artist").ifBlank { a.optString("media_album_name") },
            pick.friendlyName,
            picture,
        ) { picture.takeIf { it.isNotBlank() }?.let { loadBitmap(it) } }
    }

    private fun weatherText(s: EntityState): String {
        val temp = s.attributes.optDouble("temperature", Double.NaN)
        val unit = s.attributes.optString("temperature_unit", "°")
        val cond = uk.co.tsasystems.tvhub.launcher.conditionText(s.state)
        return if (temp.isNaN()) cond else "${temp.roundToInt()}$unit  ·  $cond"
    }

    private fun short(s: EntityState): String {
        val unit = s.attributes.optString("unit_of_measurement")
        return if (unit.isBlank()) s.state.replace('_', ' ') else "${s.state} $unit"
    }

    // ------------------------------------------------------------------ photos & images

    private fun photos(): View {
        val root = FrameLayout(context)
        if (cfg.photos.isEmpty()) return clock()
        val scale = if (cfg.photoFit == "contain") ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        val views = List(2) { ImageView(context).apply { scaleType = scale; alpha = 0f } }
        views.forEach { root.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
        val order = cfg.photos.shuffled().toMutableList()
        var index = 0
        var front = 0

        scope.launch {
            while (true) {
                val url = order[index % order.size]
                index++
                if (index % order.size == 0) order.shuffle()
                val bmp = loadBitmap(url)
                if (bmp != null) {
                    val next = views[1 - front]
                    val prev = views[front]
                    next.setImageBitmap(bmp)
                    next.scaleX = 1f; next.scaleY = 1f; next.translationX = 0f; next.translationY = 0f
                    next.animate().alpha(1f).setDuration(1200).start()
                    prev.animate().alpha(0f).setDuration(1200).start()
                    if (cfg.kenBurns && scale == ImageView.ScaleType.CENTER_CROP) {
                        val dx = (Random.nextFloat() - 0.5f) * dp(60)
                        val dy = (Random.nextFloat() - 0.5f) * dp(40)
                        next.animate().scaleX(1.08f).scaleY(1.08f).translationX(dx).translationY(dy)
                            .setDuration(cfg.photoSeconds * 1000L + 1200).start()
                    }
                    front = 1 - front
                }
                delay(cfg.photoSeconds * 1000L)
            }
        }
        return root
    }

    private fun refreshingImage(): View {
        val iv = ImageView(context).apply {
            scaleType = if (cfg.photoFit == "contain") ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.CENTER_CROP
        }
        if (cfg.url.isBlank()) return clock()
        scope.launch {
            while (true) {
                loadBitmap(cfg.url)?.let { iv.setImageBitmap(it) }
                delay(cfg.imageRefreshSeconds * 1000L)
            }
        }
        return iv
    }

    /** Downloads an image (HA paths with the TV's token), scaled down to about screen size. */
    private suspend fun loadBitmap(url: String): Bitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val full = if (url.startsWith("/")) Prefs.haUrl + url else url
            val sep = if (full.contains('?')) '&' else '?'
            val req = Request.Builder().url(if (cfg.mode == "image") "$full${sep}_t=${System.currentTimeMillis()}" else full)
            if (url.startsWith("/") || (Prefs.haUrl.isNotBlank() && full.startsWith(Prefs.haUrl))) {
                req.header("Authorization", "Bearer ${Prefs.haToken}")
            }
            val bytes = HaApi.http.newCall(req.build()).execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
                ?: return@runCatching null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 1920 && bounds.outHeight / (sample * 2) >= 1080) sample *= 2
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    // ------------------------------------------------------------------ camera & web

    @OptIn(UnstableApi::class)
    private fun camera(): View {
        val src = cfg.cameraStream.ifBlank { cfg.url }
        if (src.isBlank()) return clock()
        val url = if (src.contains("://")) src
        else Prefs.cameraUrlTemplate.replace("{stream}", src).replace("{ha_host}", Prefs.haHost)

        val exo = ExoPlayer.Builder(context)
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(500, 2000, 250, 500).build())
            .build()
        exo.volume = 0f
        val item = MediaItem.fromUri(url)
        if (url.startsWith("rtsp")) exo.setMediaSource(RtspMediaSource.Factory().setForceUseRtpTcp(true).createMediaSource(item))
        else exo.setMediaItem(item)
        exo.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                handler.postDelayed({ if (player === exo) { exo.prepare(); exo.play() } }, 4000)
            }
        })
        exo.playWhenReady = true
        exo.prepare()
        player = exo
        return PlayerView(context).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            this.player = exo
            setShutterBackgroundColor(Color.BLACK)
        }
    }

    private fun web(url: String): View {
        if (url.isBlank() || url == Prefs.haUrl + "/") return clock()
        val wv = HaWebView.create(context)
        wv.isFocusable = false
        wv.loadUrl(url)
        return wv
    }
}
