package uk.co.tsasystems.tvhub.cameras

import android.graphics.BitmapFactory
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Text
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaAuth

internal data class Watch(
    val feed: Feed, val period: Period? = null, val picture: String? = null,
    val fallback: String? = null,
)

// Only the recording MP4 receives a bearer header. Live HLS uses HA's signed stream URL.
private data class Source(val url: String, val auth: String? = null)

private fun resolve(watch: Watch): Source {
    val period = watch.period
    if (period != null) {
        val req = HaApi.resource(Review.video(watch.feed, period)).build()
        return Source(req.url.toString(), requireNotNull(req.header("Authorization")))
    }
    val command = JSONObject().put("type", "camera/stream")
        .put("entity_id", watch.feed.entity).put("format", "hls")
    val result = HaAuth.wsAll(listOf(command)).first() as JSONObject
    val path = result.getString("url")
    val base = Prefs.haUrl.toHttpUrl()
    val url = if (path.startsWith("/")) (Prefs.haUrl + path).toHttpUrl() else path.toHttpUrl()
    require(url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
        url.username.isBlank() && url.password.isBlank())
    return Source(url.toString())
}

private fun loadPicture(path: String, maxEdge: Int): ImageBitmap? = runCatching {
    val req = HaApi.resource(path).build()
    HaApi.signInClient.newCall(req).execute().use { response ->
        if (!response.isSuccessful) return@use null
        val limit = 6L * 1024 * 1024
        val body = response.body ?: return@use null
        if (body.contentLength() > limit || body.source().request(limit + 1)) return@use null
        val bytes = body.source().readByteArray()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return@use null
        opts.inJustDecodeBounds = false
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize.coerceAtLeast(1) > maxEdge)
            opts.inSampleSize = opts.inSampleSize.coerceAtLeast(1) * 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
}.getOrNull()

@Composable
internal fun Picture(path: String, large: Boolean = false, refresh: Boolean = false, alternate: String? = null) {
    var bitmap by remember(path, large) { mutableStateOf<ImageBitmap?>(null) }
    var pending by remember(path) { mutableStateOf(true) }
    LaunchedEffect(path, large, refresh) {
        do {
            bitmap = runInterruptible(Dispatchers.IO) {
                loadPicture(path, if (large) 1920 else 640) ?: alternate?.let { loadPicture(it, 640) }
            }
            pending = false
            if (refresh) delay(6000)
        } while (refresh)
    }
    Box(Modifier.fillMaxSize().background(Color(0xFF101C2A)), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            Image(image, null, Modifier.fillMaxSize(), contentScale = if (large) ContentScale.Fit else ContentScale.Crop)
        } else Text(if (pending) "Loading…" else "Image unavailable", color = Color.LightGray, fontSize = 15.sp)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun Video(watch: Watch, full: Boolean = false, low: Boolean = false) = key(watch, full, low) {
    val live = watch.period == null
    var failed by remember { mutableStateOf(false) }
    var source by remember { mutableStateOf<Source?>(null) }
    var waiting by remember { mutableStateOf(true) }
    var frame by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            source = runInterruptible(Dispatchers.IO) { resolve(watch) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LaunchedEffect(waiting, source, failed) {
        if (waiting && !failed && source != null) {
            delay(if (live) 18000L else 30000L)
            failed = true
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
        val stream = source
        if (failed) {
            val image = if (live) watch.feed.still else watch.fallback
            if (image != null) Picture(image, large = full, refresh = live)
            Text(if (live) "Stream unavailable · Snapshot mode" else "Footage unavailable or expired",
                color = Color.White, fontSize = 15.sp,
                modifier = Modifier.align(Alignment.TopCenter).padding(10.dp)
                    .background(Color(0xDA0C1724), RoundedCornerShape(10.dp)).padding(8.dp))
        } else {
            if (stream != null) {
                val context = androidx.compose.ui.platform.LocalContext.current
                val player = remember { ExoPlayer.Builder(context).build() }
                DisposableEffect(player) {
                    val listener = object : Player.Listener {
                        override fun onPlayerError(error: PlaybackException) { failed = true }
                        override fun onRenderedFirstFrame() { frame = true; waiting = false }
                        override fun onPlaybackStateChanged(state: Int) {
                            when (state) {
                                Player.STATE_BUFFERING -> waiting = true
                                Player.STATE_READY -> if (frame) waiting = false
                                Player.STATE_ENDED -> if (live) failed = true else waiting = false
                            }
                        }
                    }
                    player.addListener(listener)
                    runCatching {
                        if (live) player.volume = 0f
                        if (low) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setMaxVideoSize(854, 480).setForceLowestBitrate(true)
                            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true).build()
                        val factory = OkHttpDataSource.Factory(HaApi.signInClient)
                        val item = MediaItem.Builder().setUri(stream.url)
                            .setMimeType(if (live) MimeTypes.APPLICATION_M3U8 else MimeTypes.VIDEO_MP4).build()
                        if (live) player.setMediaSource(HlsMediaSource.Factory(factory).createMediaSource(item))
                        else {
                            factory.setDefaultRequestProperties(mapOf("Authorization" to requireNotNull(stream.auth)))
                            player.setMediaSource(ProgressiveMediaSource.Factory(factory).createMediaSource(item))
                        }
                        player.prepare()
                        player.play()
                    }.onFailure { failed = true }
                    onDispose {
                        player.removeListener(listener)
                        player.release()
                    }
                }
                AndroidView(
                    factory = { ctx -> PlayerView(ctx).apply {
                        useController = !live
                        if (live) {
                            isFocusable = false
                            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                        }
                        this.player = player
                        if (!live) post { requestFocus(); showController() }
                    } },
                    modifier = Modifier.fillMaxSize(),
                    onRelease = { it.player = null },
                )
            }
            if (waiting) Text(if (live) "Connecting…" else "Opening recording…", fontSize = 17.sp, color = Color.White)
        }
    }
}
