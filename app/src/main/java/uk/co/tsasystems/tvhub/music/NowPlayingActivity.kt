@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package uk.co.tsasystems.tvhub.music

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.launcher.HaIcon
import uk.co.tsasystems.tvhub.launcher.TvHubTheme
import uk.co.tsasystems.tvhub.launcher.loadImage

/**
 * Full-screen "now playing" for music Music Assistant sends to this TV: artwork, song, artist,
 * progress, and previous / play-pause / next. Back closes it; the music keeps playing.
 */
class NowPlayingActivity : ComponentActivity() {

    companion object {
        fun open(context: Context) {
            CommandRouter.startActivity(
                context,
                Intent(context, NowPlayingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { TvHubTheme { NowPlayingScreen(onGone = { finish() }) } }
    }
}

/** What the screen shows, from Sendspin (preferred) or Home Assistant's Music Assistant player. */
private class Shown(
    val title: String,
    val artist: String,
    val album: String,
    val playing: Boolean,
    val durationS: Double,
    val positionS: Double,
    val canSkip: Boolean,
)

@Composable
private fun NowPlayingScreen(onGone: () -> Unit) {
    val ss by uk.co.tsasystems.tvhub.sendspin.Sendspin.state.collectAsState()
    val ssArt by uk.co.tsasystems.tvhub.sendspin.Sendspin.art.collectAsState()
    val haNow by MusicAssistant.now.collectAsState()
    val viaSendspin = ss.connected && ss.now.title.isNotBlank()
    LaunchedEffect(viaSendspin) {
        var emptyFor = 0
        while (true) {
            val s = uk.co.tsasystems.tvhub.sendspin.Sendspin.state.value
            val sendspinActive = s.connected && s.now.title.isNotBlank() && (s.playing || s.streaming)
            if (!sendspinActive) withContext(Dispatchers.IO) { MusicAssistant.refreshNow() }
            emptyFor = if (!sendspinActive && MusicAssistant.now.value == null) emptyFor + 1 else 0
            if (emptyFor >= 5) onGone() // nothing playing for ~10 seconds
            delay(2_000)
        }
    }
    val tick by produceState(System.currentTimeMillis()) {
        while (true) { value = System.currentTimeMillis(); delay(500) }
    }
    val ha = haNow
    val np: Shown? = when {
        viaSendspin -> Shown(
            ss.now.title, ss.now.artist, ss.now.album, ss.playing, ss.now.durationMs / 1000.0,
            // Read tick so the position moves on every half second.
            (if (tick > 0) uk.co.tsasystems.tvhub.sendspin.Sendspin.positionMs(ss.now) else 0L) / 1000.0,
            "next" in ss.commands,
        )
        ha != null -> Shown(
            ha.title, ha.artist, ha.album, ha.playing, ha.durationS,
            (ha.positionS + if (ha.playing) (tick - ha.positionAtMs) / 1000.0 else 0.0).coerceAtLeast(0.0),
            true,
        )
        else -> null
    }
    val haArt by produceState<ImageBitmap?>(null, ha?.image) { value = ha?.image?.let { uk.co.tsasystems.tvhub.launcher.ArtCache.load(it, 800) } }
    val art: ImageBitmap? = if (viaSendspin) ssArt?.asImageBitmap() else haArt
    // Sendspin carries the command when Music Assistant offers it there; otherwise Home Assistant sends it.
    fun control(sendspin: () -> Unit, haService: String, sendspinCommand: String? = null) {
        if (viaSendspin && (sendspinCommand == null || sendspinCommand in ss.commands)) sendspin()
        else kotlin.concurrent.thread(isDaemon = true) { MusicAssistant.control(haService); MusicAssistant.refreshNow() }
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    var queueFor by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    androidx.activity.compose.BackHandler(enabled = queueFor != null) { queueFor = null }
    val playFocus = remember { FocusRequester() }
    val queueFocus = remember { FocusRequester() }
    var queueWasOpen by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // Closing the queue puts the remote back on the Queue button.
    LaunchedEffect(queueFor) {
        if (queueFor != null) queueWasOpen = true
        else if (queueWasOpen) { kotlinx.coroutines.delay(60); runCatching { queueFocus.requestFocus() }.onFailure { runCatching { playFocus.requestFocus() } } }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        art?.let {
            Image(it, null, Modifier.fillMaxSize().blur(80.dp).alpha(0.55f), contentScale = ContentScale.Crop)
        }
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.25f), Color.Black.copy(alpha = 0.75f)))))
        if (np == null) {
            Text("Waiting for Music Assistant…", fontSize = 22.sp, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.align(Alignment.Center))
            return@Box
        }
        Row(Modifier.fillMaxSize().padding(horizontal = 96.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(400.dp).clip(RoundedCornerShape(20.dp)).background(Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                val a = art
                if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else HaIcon("mdi:music", 96.sp, Color.White.copy(alpha = 0.4f))
            }
            Spacer(Modifier.width(64.dp))
            Column(Modifier.weight(1f)) {
                Text(np.title, fontSize = 46.sp, lineHeight = 52.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (np.artist.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(np.artist, fontSize = 26.sp, color = Color.White.copy(alpha = 0.85f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (np.album.isNotBlank()) {
                    Text(np.album, fontSize = 20.sp, color = Color.White.copy(alpha = 0.55f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(36.dp))
                if (np.durationS > 0) {
                    val pos = np.positionS.coerceIn(0.0, np.durationS)
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.2f))) {
                        Box(Modifier.fillMaxWidth((pos / np.durationS).toFloat()).height(6.dp).background(Color.White))
                    }
                    Spacer(Modifier.height(8.dp))
                    Row {
                        Text(clock(pos), fontSize = 16.sp, color = Color.White.copy(alpha = 0.7f))
                        Spacer(Modifier.weight(1f))
                        Text(clock(np.durationS), fontSize = 16.sp, color = Color.White.copy(alpha = 0.7f))
                    }
                }
                Spacer(Modifier.height(32.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    Control("mdi:skip-previous", 64) {
                        control({ uk.co.tsasystems.tvhub.sendspin.Sendspin.previous() }, "media_previous_track", "previous")
                    }
                    Control(if (np.playing) "mdi:pause" else "mdi:play", 84, Modifier.focusRequester(playFocus)) {
                        control({ uk.co.tsasystems.tvhub.sendspin.Sendspin.playPause() }, "media_play_pause")
                    }
                    Control("mdi:skip-next", 64) {
                        control({ uk.co.tsasystems.tvhub.sendspin.Sendspin.next() }, "media_next_track", "next")
                    }
                    Spacer(Modifier.width(24.dp))
                    Control("mdi:playlist-music", 64, Modifier.focusRequester(queueFocus)) {
                        kotlin.concurrent.thread(isDaemon = true) {
                            val id = MusicAssistant.tvPlayer()
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                if (id != null) queueFor = id
                                else android.widget.Toast.makeText(context, "Music Assistant hasn't paired with this TV yet", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    Control("mdi:home", 64) {
                        uk.co.tsasystems.tvhub.launcher.LauncherActivity.bringToFront(context)
                        android.widget.Toast.makeText(context, "The music keeps playing", android.widget.Toast.LENGTH_SHORT).show()
                        onGone()
                    }
                }

                LaunchedEffect(Unit) { runCatching { playFocus.requestFocus() } }
            }
        }
        queueFor?.let { id ->
            QueuePanel(
                id,
                QueueColors(Color(0xF2101822), Color.White, Color.White.copy(alpha = 0.65f), Color(0xFF8AB4FF), Color.White.copy(alpha = 0.06f)),
                onClose = { queueFor = null },
            )
        }
    }
}

@Composable
private fun Control(icon: String, size: Int, modifier: Modifier = Modifier, action: () -> Unit) {
    Surface(
        onClick = action,
        modifier = modifier.size(size.dp),
        shape = ClickableSurfaceDefaults.shape(CircleShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Color.White.copy(alpha = 0.12f),
            focusedContainerColor = Color.White,
            contentColor = Color.White,
            focusedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.1f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            HaIcon(icon, (size * 0.45f).sp, androidx.tv.material3.LocalContentColor.current)
        }
    }
}

private fun clock(s: Double): String {
    val t = s.toInt()
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}
