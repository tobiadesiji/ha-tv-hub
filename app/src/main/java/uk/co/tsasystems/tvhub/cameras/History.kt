package uk.co.tsasystems.tvhub.cameras

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.json.JSONObject
import uk.co.tsasystems.tvhub.ha.HaAuth
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun Long.display(pattern: String) = Instant.ofEpochSecond(this).atZone(ZoneId.systemDefault())
    .format(DateTimeFormatter.ofPattern(pattern, Locale.getDefault()))

private fun String.caption() = replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable
private fun <T> Results(
    query: JSONObject, refresh: Int, empty: String, parse: (Any?) -> List<T>,
    content: @Composable (List<T>) -> Unit,
) {
    var retry by remember { mutableIntStateOf(0) }
    key(query.toString(), refresh, retry) {
        var data by remember { mutableStateOf<List<T>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                data = runInterruptible(Dispatchers.IO) { parse(HaAuth.wsAll(listOf(query)).first()) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failed = true }
        }
        val rows = data
        when {
            failed -> Message("Couldn’t load Frigate history. Check your Home Assistant connection, Frigate integration version and camera access.") { retry++ }
            rows == null -> Message("Loading history…")
            rows.isEmpty() -> Message(empty)
            else -> content(rows)
        }
    }
}

@Composable
internal fun Events(
    history: List<Feed>, source: List<Feed>, current: Feed, refresh: Int,
    select: (Feed) -> Unit, open: (Watch) -> Unit,
) {
    var all by remember { mutableStateOf(true) }
    val ranges = listOf(1, 24, 168, 720)
    var range by remember { mutableIntStateOf(1) }
    var label by remember { mutableStateOf<String?>(null) }
    var labels by remember(current.instance) { mutableStateOf(listOf("person", "car", "dog", "cat")) }
    val cameras = if (all) source else listOf(current)
    val now = remember(refresh, range, cameras, label) { Instant.now().epochSecond }
    val after = now - ranges[range] * 3600
    var pages by remember(now, range, cameras, label) { mutableStateOf(listOf(now + 1)) }
    val before = pages.last()
    val distinctInstances = history.map { it.instance }.distinct().size > 1
    Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        val names = history.map { if (distinctInstances) it.title + " · " + it.instance else it.title }
        val collective = if (distinctInstances) "All · " + current.instance else "All cameras"
        Picker("Camera", listOf(collective) + names, if (all) 0 else history.indexOf(current) + 1) {
            all = it == 0
            if (!all) select(history[it - 1])
        }
        Picker("Time range", listOf("Last hour", "Last 24 hours", "Last 7 days", "Last 30 days"), range) { range = it }
        val objects = (labels + listOfNotNull(label)).distinct()
        Picker("Object", listOf("All objects") + objects.map { it.caption() }, objects.indexOf(label) + 1) {
            label = objects.getOrNull(it - 1)
        }
        if (pages.size > 1) Pill("Newer") { pages = pages.dropLast(1) }
    }
    Results(Review.eventsCommand(cameras, label, Period(after, before)), refresh,
        "No events for this selection. Try another camera, object or time range.",
        { Review.events(it, cameras, now) }) { rows ->
        LaunchedEffect(rows) { labels = (labels + rows.map { it.label }).distinct() }
        var focused by remember { mutableStateOf(rows.first()) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(focused.feed.title + "  ·  " + focused.time.display("EEE d MMM, HH:mm:ss"),
                Modifier.weight(1f), color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 17.sp)
            if (focused.clip != null && focused.snapshot) Pill("Snapshot") {
                open(Watch(focused.feed, picture = focused.image, fallback = focused.thumbnail))
            }
            Pill("Live") { open(Watch(focused.feed)) }
            if (rows.size >= 60 && rows.last().time in (after + 1) until before)
                Pill("Older") { pages = pages + rows.last().time }
        }
        LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(rows, key = { it.id }) { event ->
                CardButton(Modifier.width(232.dp).onFocusChanged { if (it.hasFocus) focused = event },
                    click = {
                        open(if (event.clip != null) Watch(event.feed, event.clip, fallback = event.image)
                            else Watch(event.feed, picture = event.image, fallback = event.thumbnail))
                    }) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(126.dp)) {
                            Picture(event.thumbnail, alternate = event.image.takeIf { event.snapshot })
                            Text(if (event.clip != null) "▶  Clip" else "Image", fontSize = 14.sp, color = Color.White,
                                modifier = Modifier.align(Alignment.BottomStart).padding(8.dp)
                                    .background(Color(0xCD081522), Corner).padding(horizontal = 10.dp, vertical = 4.dp))
                        }
                        Column(Modifier.padding(13.dp)) {
                            Text(event.label.caption(), fontSize = 20.sp, maxLines = 1, fontWeight = FontWeight.SemiBold)
                            Text(event.feed.title, color = Soft, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
                            Text(event.time.display("d MMM  ·  HH:mm:ss"), color = Mint, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
        Text("OK opens the selected clip or image   ·   Up for more options", fontSize = 15.sp, color = Soft)
    }
}

@Composable
internal fun Recordings(
    history: List<Feed>, current: Feed, refresh: Int, select: (Feed) -> Unit, open: (Watch) -> Unit,
) {
    val now = remember(refresh) { Instant.now() }
    val zone = ZoneId.systemDefault()
    val today = now.atZone(zone).toLocalDate()
    val dates = remember(today) { List(31) { today.minusDays(it.toLong()) } }
    var day by remember(today) { mutableIntStateOf(0) }
    val date: LocalDate = dates[day]
    // Use real elapsed hours so repeated clocks on the autumn transition remain selectable.
    val start = date.atStartOfDay(zone).toEpochSecond()
    val end = minOf(date.plusDays(1).atStartOfDay(zone).toEpochSecond(), now.epochSecond + 1)
    val hours = (start until end step 3600L).toList().reversed()
    var offset by remember(date, refresh) { mutableIntStateOf(0) }
    val from = hours[offset]
    val range = Period(from, minOf(from + 3600L, end))
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
        Picker("Camera", history.map { it.title }, history.indexOf(current)) { select(history[it]) }
        Picker("Recording date", dates.map { if (it == today) "Today" else it.format(DateTimeFormatter.ofPattern("EEE d MMM")) }, day) { day = it }
        Picker("Hour on this TV", hours.map { it.display("HH:mm z") }, offset) { offset = it }
        if (offset < hours.lastIndex) Pill("Earlier") { offset++ }
        if (offset > 0) Pill("Later") { offset-- }
    }
    Results(Review.recordingCommand(current, range), refresh,
        "No retained footage for this hour. Choose a different hour or date.",
        { Review.recordings(it, range) }) { runs ->
        var selected by remember { mutableStateOf(runs.first()) }
        Text(current.title + "  ·  " + from.display("EEE d MMMM"), color = Color.White, fontSize = 21.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
        Column {
            Canvas(Modifier.fillMaxWidth().height(30.dp).background(Panel, Corner)) {
                val px = size.width / 3600f
                runs.forEach {
                    drawRect(if (it == selected) Mint else Color(0xFF3F887E),
                        Offset((it.start - from) * px, 4.dp.toPx()),
                        Size(maxOf(1f, (it.end - it.start) * px - 1f), size.height - 8.dp.toPx()))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                repeat(5) { Text((from + it * 900).display("HH:mm"), color = Soft, fontSize = 14.sp) }
            }
        }
        LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(runs, key = { it.start }) { period ->
                CardButton(Modifier.width(175.dp).onFocusChanged { if (it.hasFocus) selected = period },
                    click = { open(Watch(current, period)) }) {
                    Column(Modifier.padding(16.dp)) {
                        Text("▶  " + period.start.display("HH:mm:ss"), fontSize = 20.sp, fontWeight = FontWeight.Medium)
                        Text("Until " + period.end.display("HH:mm:ss"), color = Soft, fontSize = 15.sp)
                    }
                }
            }
        }
        Text("OK to play   ·   Use the playback bar to seek   ·   Back to return", color = Soft, fontSize = 15.sp)
    }
}
