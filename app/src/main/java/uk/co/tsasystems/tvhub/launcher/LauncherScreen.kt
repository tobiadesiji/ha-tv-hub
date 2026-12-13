@file:OptIn(ExperimentalTvMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)

package uk.co.tsasystems.tvhub.launcher

import android.graphics.BitmapFactory
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.blur
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.runtime.collectAsState
import androidx.tv.material3.Glow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.AppEntry
import uk.co.tsasystems.tvhub.core.HaTile
import uk.co.tsasystems.tvhub.core.LauncherConfig
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.EntityState
import uk.co.tsasystems.tvhub.ha.HaApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

@Composable
fun TvHubTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF5AC8FA))) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.tv.material3.LocalTextStyle provides androidx.tv.material3.LocalTextStyle.current.merge(
                androidx.compose.ui.text.TextStyle(fontFamily = Outfit),
            ),
            content = content,
        )
    }
}

/** Outfit (SIL Open Font License): a clean geometric sans that reads well from across the room. */
val Outfit = androidx.compose.ui.text.font.FontFamily(
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_extralight, FontWeight.ExtraLight),
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_light, FontWeight.Light),
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_regular, FontWeight.Normal),
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_medium, FontWeight.Medium),
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_semibold, FontWeight.SemiBold),
    androidx.compose.ui.text.font.Font(uk.co.tsasystems.tvhub.R.font.outfit_bold, FontWeight.Bold),
)

/**
 * Keeps the focused row (and card) about a quarter of the way in, gliding there with an eased
 * animation, like Google TV, instead of snapping to the edge.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
/**
 * Focus scrolling for the home screen. While the focused row still fits on screen with the list
 * scrolled right to the top, the list goes to the top so the clock and weather stay in view;
 * further down, the focused row glides to a fixed point a quarter of the way down.
 */
private class PivotScroll(
    private val list: androidx.compose.foundation.lazy.LazyListState,
) : androidx.compose.foundation.gestures.BringIntoViewSpec {
    private val sizes = HashMap<Int, Int>()

    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> =
        androidx.compose.animation.core.tween(320, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f))

    /** How far the list is scrolled from the very top, or null if it can't be worked out. */
    private fun scrolledFromTop(): Float? {
        val info = list.layoutInfo
        info.visibleItemsInfo.forEach { sizes[it.index] = it.size }
        val first = list.firstVisibleItemIndex
        var total = list.firstVisibleItemScrollOffset
        for (i in 0 until first) total += (sizes[i] ?: return null) + info.mainAxisItemSpacing
        return total.toFloat()
    }

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val fromTop = scrolledFromTop()
        if (fromTop != null && offset + fromTop + size <= containerSize * 0.94f) return -fromTop
        val target = containerSize * 0.26f
        val leading = if (size <= containerSize && containerSize - target < size) containerSize - size else target
        return offset - leading
    }
}

/** Side-to-side scrolling in a row: the focused card glides just far enough to be fully in view. */
private object RowScroll : androidx.compose.foundation.gestures.BringIntoViewSpec {
    override val scrollAnimationSpec: androidx.compose.animation.core.AnimationSpec<Float> =
        androidx.compose.animation.core.tween(260, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f))

    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        val margin = containerSize * 0.04f
        return when {
            offset < margin -> offset - margin
            offset + size > containerSize - margin -> offset + size - (containerSize - margin)
            else -> 0f
        }
    }
}

/** Rows reach to the screen edges, so focused (enlarged) cards and their outlines aren't clipped. */
private val RowBleed = 48.dp

private fun Modifier.bleed(x: Dp) = this.layout { measurable, constraints ->
    val extra = x.roundToPx()
    val placeable = measurable.measure(
        constraints.copy(
            minWidth = constraints.minWidth + extra * 2,
            maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + extra * 2 else constraints.maxWidth,
        ),
    )
    layout(placeable.width - extra * 2, placeable.height) { placeable.place(-extra, 0) }
}

private object AppArtCache {
    val map = ConcurrentHashMap<String, Pair<ImageBitmap?, Boolean>>()
}

private data class CardSize(val width: Dp, val height: Dp)

private fun cardSize(name: String) = when (name) {
    "small" -> CardSize(160.dp, 90.dp)
    "large" -> CardSize(240.dp, 135.dp)
    else -> CardSize(196.dp, 110.dp)
}

/** Everything the home screen draws with, resolved from the config. */
private class Look(val theme: HubTheme, val card: CardSize)

@Composable
fun LauncherScreen(
    title: String,
    config: LauncherConfig,
    apps: List<AppEntry>,
    states: Map<String, EntityState>,
    onApp: (AppEntry) -> Unit,
    onTile: (String) -> Unit,
    onService: ServiceCall,
    onDashboard: (String) -> Unit,
    onSettings: () -> Unit,
    onSystemSettings: () -> Unit,
    onQuickControls: () -> Unit,
    onRoomSetup: () -> Unit,
    onCameras: () -> Unit,
    onToggleFavourite: (String) -> Unit,
    onMoveFavourite: (String, Int) -> Unit,
    onSetHidden: (String, Boolean) -> Unit,
    onAppInfo: (String) -> Unit,
) {
    val theme = remember(config.theme, config.accent) { HubTheme.byId(config.theme).withAccent(config.accent) }
    val dusk = theme.id == "dusk"
    val look = Look(theme, if (dusk && config.cardSize == "medium") CardSize(157.dp, 88.dp) else cardSize(config.cardSize))

    val visibleApps = apps.filter { it.packageName !in config.hiddenApps }
    val hiddenApps = apps.filter { it.packageName in config.hiddenApps }
    val pinned = config.pinnedApps.mapNotNull { p -> visibleApps.firstOrNull { it.packageName == p } }
    val others = visibleApps.filter { it.packageName !in config.pinnedApps }
    val sections = config.sections

    var detailTile by remember { mutableStateOf<HaTile?>(null) }
    var ambient by remember { mutableStateOf<ImageBitmap?>(null) }
    // Only music playing on this TV or a speaker in its room, not every paused or remote session.
    val nowPlaying by uk.co.tsasystems.tvhub.media.RoomPlayback.shown.collectAsState()
    val roomSummaries by RoomSummaries.summaries.collectAsState()
    val musicShelves by uk.co.tsasystems.tvhub.music.MusicAssistant.shelves.collectAsState()
    val musicOn = "music" in config.sections
    LaunchedEffect(musicOn) {
        while (musicOn) {
            withContext(Dispatchers.IO) { uk.co.tsasystems.tvhub.music.MusicAssistant.refresh() }
            delay(15 * 60_000L)
        }
    }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val context = LocalContext.current
    var pickFor by remember { mutableStateOf<uk.co.tsasystems.tvhub.music.MusicAssistant.Item?>(null) }
    fun playMusic(item: uk.co.tsasystems.tvhub.music.MusicAssistant.Item, player: String?) {
        scope.launch {
            val ma = uk.co.tsasystems.tvhub.music.MusicAssistant
            val target = player ?: withContext(Dispatchers.IO) { ma.defaultTarget() }
            if (target == null) {
                // No default speaker and this TV isn't a Music Assistant player yet: ask where to play.
                pickFor = item
                return@launch
            }
            val ok = withContext(Dispatchers.IO) { ma.play(item, target) }
            val msg = if (ok) "Playing ${item.name}" else "Music Assistant couldn't play that"
            android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val roomAreas = config.rooms.mapNotNull { it.area }
    LaunchedEffect(roomAreas) {
        while (roomAreas.isNotEmpty()) {
            withContext(Dispatchers.IO) { RoomSummaries.refresh(roomAreas) }
            delay(60_000)
        }
    }
    var appOptions by remember { mutableStateOf<AppEntry?>(null) }
    var showHidden by remember { mutableStateOf(false) }

    // First focusable section, in the order the sections are shown.
    val firstFocus = remember { FocusRequester() }
    val focusSection = sections.firstOrNull {
        when (it) {
            "favourites" -> pinned.isNotEmpty()
            "rooms" -> config.rooms.isNotEmpty()
            "music" -> musicShelves.isNotEmpty()
            "tiles" -> config.tiles.isNotEmpty()
            "apps" -> others.isNotEmpty() || hiddenApps.isNotEmpty()
            "dashboards" -> true
            else -> false
        }
    } ?: "system"

    // Do not steal focus again when music or newly installed apps arrive.
    var initialFocusSet by remember { mutableStateOf(false) }
    LaunchedEffect(focusSection, apps.size) {
        if (!initialFocusSet) {
            delay(150)
            runCatching { firstFocus.requestFocus() }.onSuccess { initialFocusSet = true }
        }
    }

    fun Modifier.initialFocus(section: String, index: Int) =
        if (section == focusSection && index == 0) this.focusRequester(firstFocus) else this

    val weatherId = config.weatherEntity ?: Prefs.weatherEntity.ifBlank { null }

    Box(Modifier.fillMaxSize()) {
        ThemeBackground(theme, config.wallpaper)
        if (!dusk) AmbientArt(ambient)

        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        val pivot = remember(listState) { PivotScroll(listState) }
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides pivot) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 23.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Hero(title, weatherId?.let { states[it] }, nowPlaying, theme) }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (Prefs.haConfigured) {
                        LauncherAction("mdi:tune-variant", "Quick controls", theme, primary = true, onClick = onQuickControls)
                        LauncherAction("mdi:cctv", "Cameras", theme, onClick = onCameras)
                        LauncherAction("mdi:home-variant-outline", "Room setup", theme, onClick = onRoomSetup)
                    } else {
                        LauncherAction("mdi:home-assistant", "Connect Home Assistant", theme, primary = true, onClick = onRoomSetup)
                    }
                    Spacer(Modifier.weight(1f))
                    LauncherAction("mdi:cog-outline", "Settings", theme, onClick = onSettings)
                }
            }
            for (section in sections) when (section) {
                "glance" -> if (config.glance.isNotEmpty()) item { GlanceRow(config.glance, states, theme) }

                "favourites" -> if (pinned.isNotEmpty()) item {
                    Section("Favourite apps", theme) {
                        itemsIndexed(pinned) { i, app ->
                            AppCard(app, look, Modifier.initialFocus("favourites", i), { appOptions = app }, { ambient = it }) { onApp(app) }
                        }
                    }
                }

                "rooms" -> if (config.rooms.isNotEmpty()) item {
                    Section("Rooms", theme) {
                        itemsIndexed(config.rooms) { i, room ->
                            RoomCardView(room, room.area?.let { roomSummaries[it] }, theme, Modifier.initialFocus("rooms", i)) {
                                when {
                                    room.dashboard != null -> onDashboard(room.dashboard)
                                    room.area != null -> onDashboard("/config/areas/area/${room.area}")
                                }
                            }
                        }
                    }
                }

                "music" -> musicShelves.forEachIndexed { si, shelf ->
                    item {
                        Section(if (si == 0) "Music · ${shelf.title}" else shelf.title, theme, if (si == 0) "Hold OK to play on a speaker" else null) {
                            if (si == 0) item {
                                MusicOpenCard(theme, Modifier.initialFocus("music", 0)) {
                                    uk.co.tsasystems.tvhub.music.MusicActivity.open(context)
                                }
                            }
                            itemsIndexed(shelf.items) { _, m ->
                                MusicCard(m, theme, Modifier, onLongClick = { pickFor = m }) {
                                    // Albums and playlists open first (their songs, Play, Add to queue); radio plays at once.
                                    if (m.mediaType in setOf("album", "playlist", "artist")) uk.co.tsasystems.tvhub.music.MusicActivity.openItem(context, m)
                                    else playMusic(m, null)
                                }
                            }
                        }
                    }
                }

                "tiles" -> if (config.tiles.isNotEmpty()) item {
                    Section("Room controls", theme, hint = "Hold OK for more controls") {
                        itemsIndexed(config.tiles) { i, tile ->
                            val state = states[tile.entity]
                            TileCard(
                                name = tile.name ?: state?.friendlyName ?: tile.entity,
                                icon = HaIcons.resolve(tile.icon, tile.entity, state),
                                state = state,
                                look = look,
                                modifier = Modifier.initialFocus("tiles", i),
                                onLongClick = { detailTile = tile },
                            ) { onTile(tile.entity) }
                        }
                    }
                }

                "dashboards" -> item {
                    Section("Dashboards and settings", theme) {
                        itemsIndexed(config.dashboards) { i, d ->
                            ActionCard("mdi:view-dashboard-variant", d.name, look, Modifier.initialFocus("dashboards", i)) { onDashboard(d.path) }
                        }
                        item {
                            ActionCard("mdi:cog", "TV Hub settings", look, if (config.dashboards.isEmpty()) Modifier.initialFocus("dashboards", 0) else Modifier) { onSettings() }
                        }
                        item { ActionCard("mdi:android", "Android settings", look, Modifier) { onSystemSettings() } }
                    }
                }

                "apps" -> {
                    val perRow = if (dusk && config.cardSize == "medium") 5 else 6
                    val rows = others.chunked(perRow)
                    rows.forEachIndexed { rowIndex, row ->
                        item {
                            Section(if (rowIndex == 0) "Apps" else null, theme, hint = if (rowIndex == 0) "Hold OK to favourite or hide" else null) {
                                itemsIndexed(row) { i, app ->
                                    AppCard(app, look, Modifier.initialFocus("apps", rowIndex * perRow + i), { appOptions = app }, { ambient = it }) { onApp(app) }
                                }
                                if (rowIndex == rows.lastIndex && hiddenApps.isNotEmpty()) item {
                                    ActionCard("mdi:eye-off-outline", "Hidden apps (${hiddenApps.size})", look, Modifier) { showHidden = true }
                                }
                            }
                        }
                    }
                    if (rows.isEmpty() && hiddenApps.isNotEmpty()) item {
                        Section("Apps", theme) {
                            item {
                                ActionCard("mdi:eye-off-outline", "Hidden apps (${hiddenApps.size})", look, Modifier.initialFocus("apps", 0)) { showHidden = true }
                            }
                        }
                    }
                }
            }

            // Settings stay reachable even when the dashboards section is turned off.
            if ("dashboards" !in sections) item {
                Section(null, theme) {
                    item { ActionCard("mdi:cog", "TV Hub settings", look, Modifier.initialFocus("system", 0)) { onSettings() } }
                    item { ActionCard("mdi:android", "Android settings", look, Modifier) { onSystemSettings() } }
                }
            }
        }
        }

        pickFor?.let { item ->
            SpeakerPicker(item, theme, onDismiss = { pickFor = null }) { player ->
                pickFor = null
                playMusic(item, player)
            }
        }
        detailTile?.let { tile ->
            val state = states[tile.entity]
            TileDetailDialog(
                name = tile.name ?: state?.friendlyName ?: tile.entity,
                icon = HaIcons.resolve(tile.icon, tile.entity, state),
                entityId = tile.entity,
                state = state,
                onCall = onService,
                onDismiss = { detailTile = null },
            )
        }

        appOptions?.let { app ->
            val idx = config.pinnedApps.indexOf(app.packageName)
            AppOptionsDialog(
                app = app,
                favouriteIndex = idx,
                favouriteCount = config.pinnedApps.size,
                onFavourite = { onToggleFavourite(app.packageName); appOptions = null },
                onMove = { d -> onMoveFavourite(app.packageName, d) },
                onHide = { onSetHidden(app.packageName, true); appOptions = null },
                onAppInfo = { onAppInfo(app.packageName); appOptions = null },
                onDismiss = { appOptions = null },
            )
        }

        if (showHidden) {
            HiddenAppsDialog(
                apps = hiddenApps,
                onShow = { onSetHidden(it.packageName, false) },
                onOpen = { showHidden = false; onApp(it) },
                onDismiss = { showHidden = false },
            )
        }
    }
}

// ------------------------------------------------------------------ background

@Composable
private fun ThemeBackground(theme: HubTheme, wallpaperUrl: String?) {
    val wallpaper by produceState<ImageBitmap?>(null, wallpaperUrl) {
        value = wallpaperUrl?.let { loadImage(it) }
    }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(theme.background))) {
        if (theme.id == "dusk" && wallpaper == null) Dusk()
        wallpaper?.let { img ->
            Image(
                img, null,
                Modifier.fillMaxSize().then(if (theme.glass) Modifier.blur(28.dp) else Modifier),
                contentScale = ContentScale.Crop,
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = theme.wallpaperScrim)))
        }
        if (theme.glows.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                for (g in theme.glows) {
                    val c = Offset(size.width * g.x, size.height * g.y)
                    val r = size.maxDimension * g.radius
                    drawCircle(Brush.radialGradient(listOf(g.color, Color.Transparent), center = c, radius = r), radius = r, center = c)
                }
            }
        }
        if (theme.snow) Snowfall()
    }
}

private class Flake(val x: Float, val y: Float, val r: Float, val speed: Float, val phase: Float)

@Composable
private fun Snowfall() {
    val flakes = remember { List(70) { Flake(Random.nextFloat(), Random.nextFloat(), 1.2f + Random.nextFloat() * 2.6f, 0.015f + Random.nextFloat() * 0.04f, Random.nextFloat() * 6.28f) } }
    var time by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                if (last != 0L) time += (now - last) / 1_000_000_000f
                last = now
            }
        }
    }
    Canvas(Modifier.fillMaxSize()) {
        val t = time
        for (f in flakes) {
            val y = ((f.y + t * f.speed) % 1f) * size.height
            val x = ((f.x + 0.015f * sin(t * 0.7f + f.phase)) % 1f) * size.width
            drawCircle(Color.White.copy(alpha = 0.55f), radius = f.r * density, center = Offset(x, y))
        }
    }
}

/** Loads an image from a URL; HA paths (starting with /) are fetched with the TV's token. */
internal suspend fun loadImage(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
    runCatching {
        val req = HaApi.resource(url)
        HaApi.http.newCall(req.build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            r.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }?.asImageBitmap()
        }
    }.getOrNull()
}

// ------------------------------------------------------------------ header & glance

@Composable
private fun Hero(title: String, weather: EntityState?, np: uk.co.tsasystems.tvhub.media.NowPlaying?, theme: HubTheme) {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(10_000)
        }
    }
    val time = remember(now) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now)) }
    val date = remember(now) { SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date(now)) }
    val hour = remember(now) { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) }
    val greeting = when (hour) {
        in 5..11 -> "Good morning"
        in 12..17 -> "Good afternoon"
        else -> "Good evening"
    }

    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title.uppercase(Locale.getDefault()), fontSize = 14.sp, letterSpacing = 2.sp,
                color = theme.accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 12.dp))
            if (weather != null && weather.state !in listOf("unknown", "unavailable")) {
                HaIcon(HaIcons.resolve(null, weather.entityId, weather), 23.sp, theme.accent)
                Spacer(Modifier.width(7.dp))
                Text(weatherLine(weather), fontSize = 16.sp, color = theme.text, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 210.dp))
                Spacer(Modifier.width(20.dp))
            }
            Text(date, fontSize = 16.sp, color = theme.text, maxLines = 1)
            Spacer(Modifier.width(16.dp))
            Text(time, fontSize = 23.sp, fontWeight = FontWeight.Medium, color = theme.text)
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(greeting, fontSize = 46.sp, lineHeight = 54.sp, letterSpacing = (-1.5).sp,
                fontWeight = FontWeight.Medium, color = theme.text, maxLines = 1, modifier = Modifier.weight(1f))
            if (np != null) NowPlayingCard(np, theme)
        }
    }
}

@Composable
private fun LauncherAction(icon: String, title: String, theme: HubTheme, primary: Boolean = false, onClick: () -> Unit) {
    val pill = RoundedCornerShape(28.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(pill),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (primary) Color(0xFFF2F6FF) else Color(0xED19283A),
            contentColor = if (primary) Color(0xFF0D1B32) else Color.White,
            focusedContainerColor = theme.accent,
            focusedContentColor = if (androidx.core.graphics.ColorUtils.calculateLuminance(
                theme.accent.toArgb()) > 0.4) Color(0xFF081320) else Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(BorderStroke(2.dp, Color.White), shape = pill, inset = 3.dp),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) {
        Row(Modifier.padding(horizontal = 17.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
            HaIcon(icon, 20.sp, LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

/** Home Assistant's weather states in plain words ("partlycloudy" → "Partly cloudy"). */
internal fun conditionText(state: String): String = when (state) {
    "partlycloudy" -> "Partly cloudy"
    "clear-night" -> "Clear"
    "lightning" -> "Thunder"
    "lightning-rainy" -> "Thunderstorms"
    "snowy-rainy" -> "Sleet"
    "windy-variant" -> "Windy and cloudy"
    "exceptional" -> "Severe weather"
    else -> state.replace('-', ' ').replace('_', ' ').replaceFirstChar { it.uppercase() }
}

@Composable
private fun NowPlayingCard(np: uk.co.tsasystems.tvhub.media.NowPlaying, theme: HubTheme) {
    val playing = np.state == uk.co.tsasystems.tvhub.media.NowPlaying.State.PLAYING
    val sessionArt by uk.co.tsasystems.tvhub.media.MediaWatcher.art.collectAsState()
    val uriArt by produceState<ImageBitmap?>(null, np.artUri) {
        value = np.artUri.takeIf { it.startsWith("http") }?.let { ArtCache.load(it, 160) }
    }
    val art = sessionArt?.asImageBitmap() ?: uriArt
    val ctx = LocalContext.current
    Surface(
        // Music Assistant playing on this TV opens the player (with its queue); other apps just pause or play.
        onClick = {
            if (np.app == ctx.packageName) uk.co.tsasystems.tvhub.music.NowPlayingActivity.open(ctx)
            else uk.co.tsasystems.tvhub.media.MediaWatcher.command("play_pause")
        },
        onLongClick = { uk.co.tsasystems.tvhub.media.MediaWatcher.command("play_pause") },
        modifier = Modifier.width(400.dp).height(84.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius)),
        colors = surfaceColors(theme),
        border = surfaceBorder(theme),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) {
        Row(Modifier.fillMaxSize().padding(start = 10.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(64.dp).clip(RoundedCornerShape(theme.radius - 4.dp)).background(theme.text.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                if (art != null) Image(art, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                // Play or pause shows over the artwork.
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (art != null) 0.35f else 0f)))
                HaIcon(if (playing) "mdi:pause" else "mdi:play", 28.sp, if (art != null) Color.White else theme.accent)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    (if (playing) "Playing on " else "Paused on ") + np.appLabel,
                    fontSize = 12.sp, lineHeight = 15.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(np.title, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (np.artist.isNotBlank()) {
                    Text(np.artist, fontSize = 14.sp, lineHeight = 17.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Opens the remote-friendly music screen (all of Music Assistant's library, search and queue). */
@Composable
private fun MusicOpenCard(theme: HubTheme, modifier: Modifier, onClick: () -> Unit) {
    Column {
        Surface(
            onClick = onClick,
            modifier = modifier.size(176.dp),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius + 2.dp)),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = theme.accent.copy(alpha = 0.22f),
                focusedContainerColor = theme.accent.copy(alpha = 0.42f),
                contentColor = theme.text,
                focusedContentColor = theme.text,
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
            glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(theme.accent.copy(alpha = 0.5f), 18.dp)),
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
                HaIcon("mdi:music-box-multiple", 40.sp, theme.accent)
                Text("Browse all music", fontSize = 17.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 2)
            }
        }
    }
}

/** An album, playlist or station: square artwork with its name and artist underneath. */
@Composable
private fun MusicCard(
    item: uk.co.tsasystems.tvhub.music.MusicAssistant.Item,
    theme: HubTheme,
    modifier: Modifier,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val art by produceState(item.image?.let { ArtCache.cached(it, 352) }, item.image) {
        if (value == null) value = item.image?.let { ArtCache.load(it, 352) }
    }
    // Finish the gesture in the card's window. Otherwise the new dialog can receive
    // repeated OK events or the release and immediately select its first speaker.
    val press = remember(item.uri) { MusicPress() }
    Column(Modifier.width(176.dp).onFocusChanged { if (!it.hasFocus) press.cancel() }
        .onPreviewKeyEvent { key ->
            val e = key.nativeKeyEvent
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    when (e.action) {
                        KeyEvent.ACTION_DOWN -> press.down(e.keyCode, e.eventTime, e.repeatCount, e.isLongPress)
                        KeyEvent.ACTION_UP -> when (press.up(e.keyCode, e.eventTime, e.isCanceled,
                            ViewConfiguration.getLongPressTimeout())) {
                            MusicPress.Action.PICK -> onLongClick()
                            MusicPress.Action.PLAY -> onClick()
                            null -> Unit
                        }
                    }
                    true
                }
                else -> false
            }
        }) {
        Surface(
            onClick = onClick,
            onLongClick = onLongClick,
            modifier = modifier.size(176.dp),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius + 2.dp)),
            colors = surfaceColors(theme),
            border = surfaceBorder(theme),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
            glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(theme.accent.copy(alpha = 0.5f), 18.dp)),
        ) {
            val img = art
            if (img != null) {
                Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    HaIcon(
                        when (item.mediaType) { "playlist" -> "mdi:playlist-music"; "radio" -> "mdi:radio"; else -> "mdi:album" },
                        48.sp, theme.muted,
                    )
                }
            }
        }
        Text(item.name, fontSize = 15.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, maxLines = 1,
            overflow = TextOverflow.Ellipsis, color = theme.text, modifier = Modifier.padding(top = 10.dp, start = 2.dp))
        if (item.subtitle.isNotBlank()) {
            Text(item.subtitle, fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = theme.muted, modifier = Modifier.padding(start = 2.dp))
        }
    }
}

/** Choose where to play: this TV or any Music Assistant speaker. */
@Composable
private fun SpeakerPicker(
    item: uk.co.tsasystems.tvhub.music.MusicAssistant.Item,
    theme: HubTheme,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val players by produceState<List<uk.co.tsasystems.tvhub.music.MusicAssistant.Player>?>(null) {
        value = withContext(Dispatchers.IO) { uk.co.tsasystems.tvhub.music.MusicAssistant.players() }
    }
    val tv = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { tv.value = withContext(Dispatchers.IO) { uk.co.tsasystems.tvhub.music.MusicAssistant.tvPlayer() } }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.width(520.dp).background(theme.card.copy(alpha = 1f), RoundedCornerShape(20.dp)).padding(24.dp),
        ) {
            Text("Play ${item.name} on", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = theme.text, maxLines = 2)
            Spacer(Modifier.height(14.dp))
            val list = players
            if (list == null) {
                Text("Finding speakers…", color = theme.muted)
            } else if (list.isEmpty()) {
                Text("Music Assistant has no players in Home Assistant.", color = theme.muted)
            } else {
                val first = remember { FocusRequester() }
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(list) { i, p ->
                        Surface(
                            onClick = { onPick(p.entityId) },
                            modifier = Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(first) else Modifier),
                            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
                            colors = surfaceColors(theme),
                            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
                        ) {
                            Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                HaIcon(if (p.entityId == tv.value) "mdi:television" else "mdi:speaker", 22.sp, theme.accent)
                                Spacer(Modifier.width(14.dp))
                                Text(if (p.entityId == tv.value) "${p.name} (this TV)" else p.name, fontSize = 17.sp, color = theme.text)
                            }
                        }
                    }
                }
                LaunchedEffect(list) { runCatching { first.requestFocus() } }
            }
        }
    }
}

/** A room: its photo, name and live summary. OK opens its dashboard (or Home Assistant's area page). */
@Composable
private fun RoomCardView(
    room: uk.co.tsasystems.tvhub.core.RoomCard,
    summary: String?,
    theme: HubTheme,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val photo by produceState<ImageBitmap?>(null, room.image) { value = room.image?.let { ArtCache.load(it, 704) } }
    Surface(
        onClick = onClick,
        modifier = modifier.size(width = 352.dp, height = 198.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius + 4.dp)),
        colors = surfaceColors(theme),
        border = surfaceBorder(theme),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
        glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(theme.accent.copy(alpha = 0.5f), 20.dp)),
    ) {
        Box(Modifier.fillMaxSize()) {
            val img = photo
            if (img != null) {
                Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.linearGradient(listOf(theme.accent.copy(alpha = 0.35f), theme.card)),
                    ),
                )
            }
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.78f)),
                ),
            )
            Column(Modifier.align(Alignment.BottomStart).padding(18.dp)) {
                Text(room.name, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Color.White, maxLines = 1)
                if (!summary.isNullOrBlank()) {
                    Text(summary, fontSize = 16.sp, color = Color.White.copy(alpha = 0.82f), maxLines = 1)
                }
            }
        }
    }
}

/** The focused app's banner, blurred and darkened, behind the whole home screen. */
@Composable
private fun AmbientArt(img: ImageBitmap?) {
    androidx.compose.animation.Crossfade(
        targetState = img,
        animationSpec = androidx.compose.animation.core.tween(700),
        label = "ambient",
    ) { art ->
        if (art != null) {
            Box(Modifier.fillMaxSize()) {
                Image(
                    art, null,
                    Modifier.fillMaxSize().blur(60.dp).graphicsLayer { alpha = 0.5f },
                    contentScale = ContentScale.Crop,
                )
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.35f), Color.Black.copy(alpha = 0.8f))),
                    ),
                )
            }
        }
    }
}

internal fun weatherLine(it: EntityState): String {
    val t = it.attributes.optDouble("temperature", Double.NaN)
    val unit = it.attributes.optString("temperature_unit", "°")
    val cond = conditionText(it.state)
    return if (t.isNaN()) cond else "${t.roundToInt()}$unit · $cond"
}

@Composable
private fun GlanceRow(items: List<HaTile>, states: Map<String, EntityState>, theme: HubTheme) {
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides RowScroll) {
    LazyRow(
        modifier = Modifier.bleed(RowBleed),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(horizontal = RowBleed),
    ) {
        items(items) { t ->
            val st = states[t.entity]
            Row(
                Modifier
                    .background(theme.card, RoundedCornerShape(50))
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HaIcon(HaIcons.resolve(t.icon, t.entity, st), 18.sp, theme.accent)
                Spacer(Modifier.width(8.dp))
                Text(t.name ?: st?.friendlyName ?: t.entity, fontSize = 15.sp, color = theme.muted, maxLines = 1)
                Spacer(Modifier.width(8.dp))
                Text(describe(st), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = theme.text, maxLines = 1)
            }
        }
    }
    }
}

// ------------------------------------------------------------------ rows & cards

@Composable
private fun Section(title: String?, theme: HubTheme, hint: String? = null, content: LazyListScope.() -> Unit) {
    Column {
        if (title != null) {
            Row(Modifier.padding(start = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.Bottom) {
                Text(title, fontSize = 19.sp, fontWeight = FontWeight.Medium, color = theme.text.copy(alpha = 0.96f))
                if (hint != null) {
                    Spacer(Modifier.width(14.dp))
                    Text(hint, fontSize = 14.sp, color = theme.muted, modifier = Modifier.padding(bottom = 3.dp))
                }
            }
        }
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides RowScroll) {
        LazyRow(
            modifier = Modifier.bleed(RowBleed),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 10.dp, horizontal = RowBleed + 4.dp),
            content = content,
        )
        }
    }
}

@Composable
private fun surfaceColors(theme: HubTheme, on: Boolean = false) = ClickableSurfaceDefaults.colors(
    containerColor = if (on) theme.cardOn else theme.card,
    contentColor = if (on && theme.id == "minimal") Color.Black else theme.text,
    focusedContainerColor = if (on) theme.cardOn else theme.cardFocused,
    focusedContentColor = if (on && theme.id == "minimal") Color.Black else theme.text,
)

@Composable
private fun surfaceBorder(theme: HubTheme) = ClickableSurfaceDefaults.border(
    border = theme.border?.let { Border(BorderStroke(1.dp, it), shape = RoundedCornerShape(theme.radius)) } ?: Border.None,
    focusedBorder = Border(BorderStroke(2.dp, theme.accent), shape = RoundedCornerShape(theme.radius)),
)

@Composable
private fun AppCard(
    app: AppEntry,
    look: Look,
    modifier: Modifier,
    onLongClick: () -> Unit,
    onAmbient: (ImageBitmap?) -> Unit = {},
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val theme = look.theme
    val art by produceState(AppArtCache.map[app.packageName], app.packageName) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                val (drawable, isBanner) = AppCatalog.loadArt(context, app)
                val bmp = drawable?.let { if (isBanner) it.toBitmap(320, 180) else it.toBitmap(128, 128) }?.asImageBitmap()
                (bmp to isBanner).also { pair -> AppArtCache.map[app.packageName] = pair }
            }
        }
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            onLongClick = onLongClick,
            modifier = modifier
                .size(width = look.card.width, height = look.card.height)
                // The focused app's banner tints the whole screen behind it.
                .onFocusChanged { if (it.isFocused) onAmbient(art?.first?.takeIf { art?.second == true }) },
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius)),
            colors = surfaceColors(theme),
            border = surfaceBorder(theme),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.055f),
            glow = ClickableSurfaceDefaults.glow(focusedGlow = Glow(theme.accent.copy(alpha = 0.35f), 12.dp)),
        ) {
            val bitmap = art?.first
            if (bitmap != null && art?.second == true) {
                Image(bitmap, app.label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Column(
                    Modifier.fillMaxSize().padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (bitmap != null) Image(bitmap, null, Modifier.size(48.dp))
                    Spacer(Modifier.height(6.dp))
                    Text(app.label, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (art?.second == true) Text(
            app.label,
            fontSize = 13.sp,
            color = theme.muted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(look.card.width).padding(top = 6.dp),
        )
    }
}

@Composable
private fun TileCard(
    name: String,
    icon: String,
    state: EntityState?,
    look: Look,
    modifier: Modifier,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val theme = look.theme
    val on = state?.isOn == true
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.size(width = look.card.width, height = look.card.height),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius)),
        colors = surfaceColors(theme, on),
        border = surfaceBorder(theme),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) {
        Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = if (look.card.height < 100.dp) 8.dp else 12.dp), verticalArrangement = Arrangement.SpaceBetween) {
            // Lights show their colour when on; anything off is dimmed, like Home Assistant's tiles.
            val rgb = state?.attributes?.optJSONArray("rgb_color")
            val iconColor = when {
                on && rgb != null && rgb.length() == 3 && theme.id != "minimal" ->
                    Color(rgb.optInt(0), rgb.optInt(1), rgb.optInt(2))
                on -> Color.Unspecified
                else -> theme.muted
            }
            val badge = if (iconColor == Color.Unspecified) theme.accent else iconColor
            val badgeSize = if (look.card.height < 100.dp) 28.dp else if (look.card.height < 125.dp) 36.dp else 44.dp
            Box(
                Modifier.size(badgeSize).background(if (on) badge.copy(alpha = 0.22f) else theme.text.copy(alpha = 0.07f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                HaIcon(icon, (badgeSize.value * 0.56f).sp, if (on) badge else theme.muted)
            }
            Column {
                Text(name, fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(describe(state), fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = LocalContentColor.current.copy(alpha = 0.75f))
            }
        }
    }
}

@Composable
private fun ActionCard(icon: String, label: String, look: Look, modifier: Modifier, onClick: () -> Unit) {
    val theme = look.theme
    Surface(
        onClick = onClick,
        modifier = modifier.size(width = look.card.width, height = look.card.height),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(theme.radius)),
        colors = surfaceColors(theme),
        border = surfaceBorder(theme),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            HaIcon(icon, 30.sp, theme.accent)
            Text(label, fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal fun describe(state: EntityState?): String {
    if (state == null) return "…"
    val domain = state.entityId.substringBefore('.')
    return when {
        domain == "sensor" -> state.state + (state.attributes.optString("unit_of_measurement").let { if (it.isBlank()) "" else " $it" })
        domain == "weather" -> weatherLine(state)
        domain == "climate" -> state.attributes.optDouble("current_temperature", Double.NaN)
            .let { if (it.isNaN()) state.state else "${it.roundToInt()}° · ${state.state}" }
        domain == "light" && state.isOn -> state.attributes.optInt("brightness", -1)
            .let { if (it < 0) "On" else "On · ${(it * 100 / 255)}%" }
        domain in setOf("script", "scene", "button", "input_button", "automation") -> "Run"
        else -> state.state.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

