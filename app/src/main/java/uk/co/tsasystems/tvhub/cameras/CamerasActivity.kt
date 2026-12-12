@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package uk.co.tsasystems.tvhub.cameras

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.tv.material3.*
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.launcher.TvHubTheme

class CamerasActivity : ComponentActivity() {
    private var cameraScreenStarted by mutableStateOf(false)
    override fun onStart() { super.onStart(); cameraScreenStarted = true }
    override fun onStop() { cameraScreenStarted = false; super.onStop() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)
        setContent { TvHubTheme { if (cameraScreenStarted) Cameras { finish() } } }
    }
}

internal val Mint = Color(0xFF8DE8CC)
internal val Soft = Color(0xFFB4C5D8)
internal val Ink = Color(0xFF091522)
internal val Panel = Color(0xFF172A3D)
internal val Corner = RoundedCornerShape(14.dp)

@Composable
internal fun CardButton(
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    click: () -> Unit,
    content: @Composable () -> Unit,
) {
    Surface(
        onClick = click,
        modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(Corner),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) Color(0xFF215349) else Panel,
            contentColor = if (selected) Mint else Color.White,
            focusedContainerColor = Color(0xFF305377), focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(2.dp, Mint), shape = Corner),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.015f),
    ) { content() }
}

@Composable
internal fun Pill(label: String, modifier: Modifier = Modifier, selected: Boolean = false, click: () -> Unit) {
    CardButton(modifier.height(40.dp), selected, click) {
        Box(Modifier.padding(horizontal = 15.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun Picker(title: String, options: List<String>, index: Int, modifier: Modifier = Modifier, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Pill(options[index] + "  ▾", modifier.widthIn(max = 224.dp)) { open = true }
    if (!open) return
    Dialog({ open = false }) {
        val focus = remember { FocusRequester() }
        val list = androidx.compose.foundation.lazy.rememberLazyListState(index)
        Column(Modifier.width(375.dp).background(Ink, Corner).padding(20.dp)) {
            Text(title, color = Mint, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
            LazyColumn(Modifier.heightIn(max = 315.dp), state = list, contentPadding = PaddingValues(6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(options) { i, name ->
                    Pill(name, Modifier.fillMaxWidth().then(if (index == i) Modifier.focusRequester(focus) else Modifier), i == index) {
                        open = false
                        select(i)
                    }
                    if (i == index) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                }
            }
        }
    }
}

@Composable
internal fun Message(text: String, retry: (() -> Unit)? = null) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        Text(text, color = Soft, fontSize = 18.sp, lineHeight = 25.sp, modifier = Modifier.widthIn(max = 590.dp))
        if (retry != null) {
            Spacer(Modifier.height(15.dp))
            Pill("Try again", click = retry)
        }
    }
}

@Composable
private fun Cameras(exit: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    val feeds by produceState<List<Feed>?>(null, refresh) {
        value = null
        val ids = runCatching { JSONObject(Prefs.launcherConfigJson).optJSONArray("room_cameras") }.getOrNull()
        val preferred = List(ids?.length() ?: 0) { ids!!.optString(it) }
        value = Review.feeds(HaApi.allStates(), preferred)
    }
    val choices = feeds.orEmpty()
    var tab by remember { mutableIntStateOf(0) }
    var selected by remember { mutableStateOf("") }
    var watch by remember { mutableStateOf<Watch?>(null) }
    val first = remember { FocusRequester() }
    val active = choices.firstOrNull { it.entity == selected } ?: choices.firstOrNull()
    val history = choices.filter { it.hasHistory }
    val previous = active?.takeIf { it.hasHistory } ?: history.firstOrNull()
    val background = Brush.linearGradient(listOf(Color(0xFF102938), Ink, Color(0xFF070D19)))
    Column(Modifier.fillMaxSize().background(background).padding(horizontal = 38.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Cameras", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 30.sp)
            Spacer(Modifier.weight(1f))
            listOf("Live", "Events", "Recordings").forEachIndexed { i, name ->
                Pill(name, if (i == 0) Modifier.focusRequester(first) else Modifier, tab == i) { tab = i }
            }
            Pill("Refresh") { refresh++ }
            Pill("Home", click = exit)
        }
        LaunchedEffect(Unit) { first.requestFocus() }
        when {
            !Prefs.haConfigured -> Message("Pair Home Assistant from Room setup to view your cameras.")
            feeds == null -> Message("Finding your cameras…")
            active == null -> Message("No cameras found. Check the Home Assistant connection and the TV account’s camera access.") { refresh++ }
            tab == 0 -> Live(choices, active, watch == null, refresh, { selected = it.entity }) { watch = Watch(it) }
            previous == null -> Message("History needs the Frigate integration in Home Assistant. Enable its camera entities, then refresh this screen.")
            else -> {
                val source = history.filter { it.instance == previous.instance }
                val select: (Feed) -> Unit = { selected = it.entity }
                if (tab == 1) Events(history, source, previous, refresh, select) { watch = it }
                else Recordings(history, previous, refresh, select) { watch = it }
            }
        }
    }
    watch?.let { item ->
        Dialog(onDismissRequest = { watch = null },
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false, securePolicy = SecureFlagPolicy.SecureOn)) {
            Box(Modifier.fillMaxSize().background(Color.Black)) {
                if (item.picture != null) Picture(item.picture, large = true, alternate = item.fallback)
                else Video(item, full = true)
                if (item.period == null) Text(item.feed.title, color = Color.White, fontSize = 16.sp,
                    modifier = Modifier.align(Alignment.BottomStart).padding(22.dp).background(Color(0xBD091522), Corner).padding(12.dp))
            }
        }
    }
}

@Composable
private fun Live(
    cameras: List<Feed>, selected: Feed, showVideo: Boolean, refresh: Int,
    choose: (Feed) -> Unit, expand: (Feed) -> Unit,
) {
    var size by remember { mutableIntStateOf(if (cameras.size > 1) 2 else 1) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Picker("Start with camera", cameras.map { it.title }, cameras.indexOf(selected)) { choose(cameras[it]) }
        listOf(1, 2, 4).filter { it <= cameras.size || (it == 4 && cameras.size == 3) }.forEach { count ->
            Pill(if (count == 1) "Single" else "$count views", selected = count == size) { size = count }
        }
        Spacer(Modifier.weight(1f))
        Text("OK to expand  ·  Back to return", color = Soft, fontSize = 15.sp)
    }
    val grid = Review.grid(cameras, selected, size)
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        grid.chunked(2).forEach { row ->
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { feed ->
                    CardButton(Modifier.weight(1f).fillMaxHeight(), click = { expand(feed) }) {
                        Box(Modifier.fillMaxSize()) {
                            if (showVideo) key(refresh) { Video(Watch(feed), low = grid.size > 1) }
                            Text(feed.title, color = Color.White, modifier = Modifier.align(Alignment.BottomStart)
                                .padding(10.dp).background(Color(0xCE081321), Corner).padding(horizontal = 12.dp, vertical = 5.dp),
                                maxLines = 1, fontSize = 16.sp, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (size == 4 && row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
