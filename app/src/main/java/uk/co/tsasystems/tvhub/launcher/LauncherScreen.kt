@file:OptIn(ExperimentalTvMaterial3Api::class)

package uk.co.tsasystems.tvhub.launcher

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import uk.co.tsasystems.tvhub.core.AppCatalog
import uk.co.tsasystems.tvhub.core.AppEntry
import uk.co.tsasystems.tvhub.core.HaTile
import uk.co.tsasystems.tvhub.core.LauncherConfig
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.EntityState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

private val Accent = Color(0xFF5AC8FA)
private val CardIdle = Color(0x26FFFFFF)
private val CardOn = Color(0xFF2B6CB0)

@Composable
fun TvHubTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Accent), content = content)
}

private object ArtCache {
    val map = ConcurrentHashMap<String, Pair<ImageBitmap?, Boolean>>()
}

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
) {
    val visibleApps = apps.filter { it.packageName !in config.hiddenApps }
    val pinned = config.pinnedApps.mapNotNull { p -> visibleApps.firstOrNull { it.packageName == p } }
    val others = visibleApps.filter { it.packageName !in config.pinnedApps }
    val firstFocus = remember { FocusRequester() }
    var detailTile by remember { mutableStateOf<HaTile?>(null) }
    val focusSection = when {
        pinned.isNotEmpty() -> "pinned"
        config.tiles.isNotEmpty() -> "tiles"
        others.isNotEmpty() -> "apps"
        else -> "dashboards"
    }

    LaunchedEffect(focusSection, apps.size) {
        delay(150)
        runCatching { firstFocus.requestFocus() }
    }

    fun Modifier.initialFocus(section: String, index: Int) =
        if (section == focusSection && index == 0) this.focusRequester(firstFocus) else this

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF0B1424), Color(0xFF060A12))))
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 48.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            item { Header(title, (config.weatherEntity ?: Prefs.weatherEntity.ifBlank { null })?.let { states[it] }) }

            if (pinned.isNotEmpty()) item {
                Section("Favourites") {
                    itemsIndexed(pinned) { i, app ->
                        AppCard(app, Modifier.initialFocus("pinned", i)) { onApp(app) }
                    }
                }
            }

            if (config.tiles.isNotEmpty()) item {
                Section("Home  ·  hold OK for more controls") {
                    itemsIndexed(config.tiles) { i, tile ->
                        val state = states[tile.entity]
                        TileCard(
                            name = tile.name ?: state?.friendlyName ?: tile.entity,
                            icon = tile.icon ?: iconFor(tile.entity),
                            state = state,
                            modifier = Modifier.initialFocus("tiles", i),
                            onLongClick = { detailTile = tile },
                        ) { onTile(tile.entity) }
                    }
                }
            }

            item {
                Section("Dashboards & settings") {
                    itemsIndexed(config.dashboards) { i, d ->
                        ActionCard("▦", d.name, Modifier.initialFocus("dashboards", i)) { onDashboard(d.path) }
                    }
                    item {
                        ActionCard(
                            "⚙", "TV Hub settings",
                            if (config.dashboards.isEmpty()) Modifier.initialFocus("dashboards", 0) else Modifier,
                        ) { onSettings() }
                    }
                    item { ActionCard("☰", "Android settings", Modifier) { onSystemSettings() } }
                }
            }

            others.chunked(6).forEachIndexed { rowIndex, row ->
                item {
                    Section(if (rowIndex == 0) "Apps" else null) {
                        itemsIndexed(row) { i, app ->
                            AppCard(app, Modifier.initialFocus("apps", rowIndex * 6 + i)) { onApp(app) }
                        }
                    }
                }
            }
        }

        detailTile?.let { tile ->
            val state = states[tile.entity]
            TileDetailDialog(
                name = tile.name ?: state?.friendlyName ?: tile.entity,
                icon = tile.icon ?: iconFor(tile.entity),
                entityId = tile.entity,
                state = state,
                onCall = onService,
                onDismiss = { detailTile = null },
            )
        }
    }
}

@Composable
private fun Header(title: String, weather: EntityState?) {
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(10_000)
        }
    }
    val time = remember(now) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now)) }
    val date = remember(now) { SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(Date(now)) }
    val weatherText = weather?.let {
        val t = it.attributes.optDouble("temperature", Double.NaN)
        val unit = it.attributes.optString("temperature_unit", "°")
        val cond = it.state.replace('-', ' ').replace('_', ' ').replaceFirstChar { c -> c.uppercase() }
        if (t.isNaN()) cond else "${t.roundToInt()}$unit · $cond"
    }

    Row(Modifier.fillMaxWidth().padding(bottom = 6.dp), verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 34.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(
                listOfNotNull(date, weatherText).joinToString("   ·   "),
                fontSize = 18.sp,
                color = Color.White.copy(alpha = 0.7f),
            )
        }
        Text(time, fontSize = 56.sp, fontWeight = FontWeight.Light, color = Color.White)
    }
}

@Composable
private fun Section(
    title: String?,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit,
) {
    Column {
        if (title != null) {
            Text(
                title,
                fontSize = 18.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White.copy(alpha = 0.85f),
                modifier = Modifier.padding(bottom = 4.dp),
            )
        }
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 10.dp, horizontal = 4.dp),
            content = content,
        )
    }
}

@Composable
private fun cardColors(on: Boolean = false) = ClickableSurfaceDefaults.colors(
    containerColor = if (on) CardOn else CardIdle,
    contentColor = Color.White,
    focusedContainerColor = if (on) CardOn else Color(0x4DFFFFFF),
    focusedContentColor = Color.White,
)

@Composable
private fun AppCard(app: AppEntry, modifier: Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    val art by produceState(ArtCache.map[app.packageName], app.packageName) {
        if (value == null) {
            value = withContext(Dispatchers.IO) {
                val (drawable, isBanner) = AppCatalog.loadArt(context, app)
                val bmp = drawable?.let {
                    if (isBanner) it.toBitmap(320, 180) else it.toBitmap(128, 128)
                }?.asImageBitmap()
                (bmp to isBanner).also { pair -> ArtCache.map[app.packageName] = pair }
            }
        }
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick,
            modifier = modifier.size(width = 196.dp, height = 110.dp),
            shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
            colors = cardColors(),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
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
        Text(
            app.label,
            fontSize = 13.sp,
            color = Color.White.copy(alpha = 0.6f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(196.dp).padding(top = 6.dp),
        )
    }
}

@Composable
private fun TileCard(
    name: String,
    icon: String,
    state: EntityState?,
    modifier: Modifier,
    onLongClick: () -> Unit,
    onClick: () -> Unit,
) {
    val on = state?.isOn == true
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.size(width = 196.dp, height = 110.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
        colors = cardColors(on),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(icon, fontSize = 26.sp)
            Column {
                Text(name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    describe(state),
                    fontSize = 13.sp,
                    color = Color.White.copy(alpha = 0.7f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ActionCard(icon: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.size(width = 196.dp, height = 110.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(16.dp)),
        colors = cardColors(),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) {
        Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text(icon, fontSize = 26.sp, color = Accent)
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun describe(state: EntityState?): String {
    if (state == null) return "…"
    val domain = state.entityId.substringBefore('.')
    return when {
        domain == "sensor" -> state.state + (state.attributes.optString("unit_of_measurement").let { if (it.isBlank()) "" else " $it" })
        domain == "climate" -> state.attributes.optDouble("current_temperature", Double.NaN)
            .let { if (it.isNaN()) state.state else "${it.roundToInt()}° · ${state.state}" }
        domain == "light" && state.isOn -> state.attributes.optInt("brightness", -1)
            .let { if (it < 0) "On" else "On · ${(it * 100 / 255)}%" }
        domain in setOf("script", "scene", "button", "input_button", "automation") -> "Run"
        else -> state.state.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}

private fun iconFor(entity: String): String = when (entity.substringBefore('.')) {
    "light" -> "💡"
    "switch" -> "⏻"
    "fan" -> "🌀"
    "climate" -> "🌡"
    "media_player" -> "🎵"
    "cover" -> "🪟"
    "lock" -> "🔒"
    "scene" -> "🎨"
    "script" -> "▶"
    "camera" -> "📷"
    "sensor", "binary_sensor" -> "📈"
    else -> "🏠"
}
