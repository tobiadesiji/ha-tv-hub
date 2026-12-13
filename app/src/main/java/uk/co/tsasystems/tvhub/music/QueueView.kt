@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.co.tsasystems.tvhub.music

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.co.tsasystems.tvhub.launcher.ArtCache
import uk.co.tsasystems.tvhub.launcher.HaIcon

/** Colours the queue panel takes from the screen it opens over. */
internal data class QueueColors(val panel: Color, val text: Color, val muted: Color, val accent: Color, val row: Color)

/**
 * A speaker's queue as a panel on the right: the song playing is focused, the remote moves
 * through the rest, and OK plays the chosen song. Needs a Music Assistant token for the full
 * list; without one it shows the next song and how to add the token.
 */
@Composable
internal fun QueuePanel(target: String, colors: QueueColors, onClose: () -> Unit) {
    var refresh by remember { mutableIntStateOf(0) }
    val speaker by produceState<MusicAssistant.Speaker?>(null, target, refresh) {
        value = withContext(Dispatchers.IO) { MusicAssistant.speaker(target) }
    }
    val items by produceState<List<MaApi.QueueItem>?>(null, speaker?.queueId, refresh) {
        val q = speaker?.queueId
        value = if (q.isNullOrBlank()) null else withContext(Dispatchers.IO) { MaApi.queueItems(q, 0, 200) }
    }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val list = rememberLazyListState()

    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f))) {
        Column(
            Modifier.align(Alignment.CenterEnd).width(620.dp).fillMaxHeight().background(colors.panel)
                // Focus stays in the panel; Left (or Back) closes it and returns to the player's buttons.
                .onPreviewKeyEvent { e ->
                    if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft) { onClose(); true } else false
                }
                .focusProperties { exit = { FocusRequester.Cancel } }
                .focusGroup()
                .padding(start = 28.dp, end = 28.dp, top = 32.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HaIcon("mdi:playlist-music", 28.sp, colors.accent)
                Spacer(Modifier.width(12.dp))
                Text("Queue", fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = colors.text)
                Spacer(Modifier.weight(1f))
                val s = speaker
                if (s != null && s.queueSize > 0) Text("${s.queueSize} songs", fontSize = 16.sp, color = colors.muted)
            }
            Spacer(Modifier.height(16.dp))
            val s = speaker
            val list0 = items
            when {
                s == null -> Text("Loading…", fontSize = 18.sp, color = colors.muted)
                list0 == null -> {
                    // No token (or Music Assistant unreachable): what Home Assistant knows.
                    s.upNext?.let { next ->
                        Text("Up next", fontSize = 15.sp, color = colors.muted)
                        Spacer(Modifier.height(8.dp))
                        QueueRow(MaApi.QueueItem(-1, "", next.name, next.subtitle, next.image, 0), false, colors, Modifier.focusRequester(focus)) {
                            scope.launch { withContext(Dispatchers.IO) { MusicAssistant.controlOn(target, "media_next_track") }; delay(600); refresh++ }
                        }
                        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                        Spacer(Modifier.height(20.dp))
                    }
                    Text(
                        if (MaApi.hasToken || MaApi.viaHomeAssistant) "Couldn't load the whole queue from Music Assistant. The admin page (Music) shows why."
                        else "Couldn't reach Music Assistant for the whole queue. The admin page (Music) shows why, and takes a token if one is needed.",
                        fontSize = 17.sp, color = colors.muted,
                    )
                    if (s.upNext == null) {
                        Spacer(Modifier.height(20.dp))
                        QueueRow(MaApi.QueueItem(-1, "", "Close", "", null, 0), false, colors, Modifier.focusRequester(focus)) { onClose() }
                        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
                    }
                }
                list0.isEmpty() -> Text("The queue is empty.", fontSize = 18.sp, color = colors.muted)
                else -> {
                    val current = s.currentIndex.coerceIn(0, list0.lastIndex)
                    LaunchedEffect(list0) {
                        list.scrollToItem(maxOf(0, current - 2))
                        delay(80)
                        runCatching { focus.requestFocus() }
                    }
                    LazyColumn(state = list, contentPadding = PaddingValues(bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        itemsIndexed(list0, key = { _, it -> it.id.ifBlank { it.index.toString() } }) { i, q ->
                            QueueRow(q, i == current, colors, if (i == current) Modifier.focusRequester(focus) else Modifier) {
                                if (busy) return@QueueRow
                                busy = true
                                scope.launch {
                                    withContext(Dispatchers.IO) { MaApi.playIndex(s.queueId, q.index, q.id) }
                                    delay(800)
                                    busy = false
                                    refresh++
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueRow(item: MaApi.QueueItem, current: Boolean, colors: QueueColors, modifier: Modifier, onClick: () -> Unit) {
    val art by produceState(item.image?.let { ArtCache.cached(it, 96) }, item.image) {
        if (value == null) value = item.image?.let { ArtCache.load(it, 96) }
    }
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(64.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (current) colors.accent.copy(alpha = 0.25f) else colors.row,
            contentColor = colors.text,
            focusedContainerColor = Color.White,
            focusedContentColor = Color(0xFF0D1B32),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(colors.row), contentAlignment = Alignment.Center) {
                val a = art
                if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else HaIcon(if (current) "mdi:volume-high" else "mdi:music-note", 20.sp, LocalContentColor.current)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(item.title, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (item.artist.isNotBlank()) {
                    Text(item.artist, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = LocalContentColor.current.copy(alpha = 0.7f))
                }
            }
            if (current) {
                Spacer(Modifier.width(10.dp))
                Text("Now playing", fontSize = 13.sp, color = LocalContentColor.current.copy(alpha = 0.8f))
            } else if (item.durationS > 0) {
                Spacer(Modifier.width(10.dp))
                Text("%d:%02d".format(item.durationS / 60, item.durationS % 60), fontSize = 14.sp,
                    color = LocalContentColor.current.copy(alpha = 0.7f))
            }
        }
    }
}
