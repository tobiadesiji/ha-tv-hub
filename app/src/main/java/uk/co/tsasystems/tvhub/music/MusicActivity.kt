@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package uk.co.tsasystems.tvhub.music

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uk.co.tsasystems.tvhub.commands.CommandRouter
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.launcher.ArtCache
import uk.co.tsasystems.tvhub.launcher.HaIcon
import uk.co.tsasystems.tvhub.launcher.HubTheme
import uk.co.tsasystems.tvhub.launcher.TvHubTheme
import uk.co.tsasystems.tvhub.music.MusicAssistant.Item

/**
 * Music Assistant made for the remote: a rail of sections on the left (Home, Search, Artists,
 * Albums, Songs, Playlists, Radio, Now playing) and pages that move one card at a time with the
 * D-pad. Albums, playlists and artists open their own page; songs and stations play straight away
 * on the chosen speaker. Hold OK on anything for Play next, Add to queue, Radio and Play on.
 */
class MusicActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SECTION = "section"

        fun open(context: Context, section: String = "home") {
            CommandRouter.startActivity(
                context,
                Intent(context, MusicActivity::class.java)
                    .putExtra(EXTRA_SECTION, section)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }

        /** Opens one album, playlist or artist; Back returns to where it was opened from. */
        fun openItem(context: Context, item: Item) {
            CommandRouter.startActivity(
                context,
                Intent(context, MusicActivity::class.java)
                    .putExtra("uri", item.uri).putExtra("type", item.mediaType).putExtra("name", item.name)
                    .putExtra("subtitle", item.subtitle).putExtra("image", item.image),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = intent.getStringExtra(EXTRA_SECTION) ?: "home"
        val item = intent.getStringExtra("uri")?.let { uri ->
            Item(uri, intent.getStringExtra("type").orEmpty(), intent.getStringExtra("name").orEmpty(),
                intent.getStringExtra("subtitle").orEmpty(), intent.getStringExtra("image"))
        }
        setContent { TvHubTheme { MusicScreen(start, item, onExit = { finish() }) } }
    }
}

private data class Section(val id: String, val title: String, val icon: String)

private val SECTIONS = listOf(
    Section("home", "Home", "mdi:home-variant"),
    Section("search", "Search", "mdi:magnify"),
    Section("artist", "Artists", "mdi:account-music"),
    Section("album", "Albums", "mdi:album"),
    Section("track", "Songs", "mdi:music-note"),
    Section("playlist", "Playlists", "mdi:playlist-music"),
    Section("radio", "Radio", "mdi:radio"),
    Section("now", "Now playing", "mdi:play-circle-outline"),
)

private val SORTS = listOf("name" to "A–Z", "timestamp_added_desc" to "Recently added", "last_played_desc" to "Recently played")

private const val PAGE = 60
private const val TARGET_KEY = "ma_browse_target"

/** A library list kept while you open things from it, so Back returns to the same card. */
private class Library(val type: String) {
    val items = mutableStateListOf<Item>()
    var order by mutableStateOf("name")
    var loading by mutableStateOf(false)
    var end by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var focusIndex by mutableIntStateOf(0)
    val grid = LazyGridState()
    val list = LazyListState()

    fun reset(newOrder: String) {
        order = newOrder
        items.clear()
        end = false
        failed = false
        focusIndex = 0
    }
}

private sealed interface Page {
    data class Browse(val section: String) : Page
    data class Detail(val item: Item) : Page
}

@Composable
private fun MusicScreen(start: String, openItem: Item?, onExit: () -> Unit) {
    val config by LauncherConfigStore.config.collectAsState()
    val theme = remember(config.theme, config.accent) { HubTheme.byId(config.theme).withAccent(config.accent) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val stack = remember {
        mutableStateListOf<Page>(Page.Browse(start.takeIf { s -> SECTIONS.any { it.id == s } } ?: "home"))
            .apply { openItem?.let { add(Page.Detail(it)) } }
    }
    val page = stack.last()
    val section = (stack.last { it is Page.Browse } as Page.Browse).section
    val libraries = remember { HashMap<String, Library>() }

    var target by remember { mutableStateOf<String?>(null) }
    var targetName by remember { mutableStateOf("Choose a speaker") }
    var players by remember { mutableStateOf<List<MusicAssistant.Player>>(emptyList()) }
    var tvPlayer by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            players = MusicAssistant.players()
            tvPlayer = MusicAssistant.tvPlayer()
            val saved = Prefs.getRaw(TARGET_KEY).takeIf { id -> players.any { it.entityId == id } }
            target = saved ?: MusicAssistant.defaultTarget()
        }
    }
    LaunchedEffect(target, players, tvPlayer) {
        val t = target
        targetName = when {
            t == null -> "Choose a speaker"
            t == tvPlayer -> "This TV"
            else -> players.firstOrNull { it.entityId == t }?.name ?: t.substringAfter('.')
        }
    }

    var options by remember { mutableStateOf<Item?>(null) }
    var picking by remember { mutableStateOf<((String) -> Unit)?>(null) }

    fun chooseTarget(id: String) {
        target = id
        Prefs.setRaw(TARGET_KEY, id)
    }

    fun play(item: Item, enqueue: String = "replace", radio: Boolean = false, on: String? = null) {
        val t = on ?: target
        if (t == null) {
            picking = { chosen -> chooseTarget(chosen); play(item, enqueue, radio, chosen) }
            return
        }
        scope.launch {
            val ok = withContext(Dispatchers.IO) { MusicAssistant.playOn(t, item.uri, item.mediaType, enqueue, radio) }
            val where = if (t == tvPlayer) "this TV" else players.firstOrNull { it.entityId == t }?.name ?: "the speaker"
            val msg = when {
                !ok -> "Music Assistant couldn't play ${item.name}"
                radio -> "Starting radio from ${item.name} on $where"
                enqueue == "next" -> "${item.name} plays next on $where"
                enqueue == "add" -> "Added ${item.name} to the queue on $where"
                else -> "Playing ${item.name} on $where"
            }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun open(item: Item) {
        if (item.mediaType in setOf("album", "playlist", "artist", "podcast", "audiobook")) stack.add(Page.Detail(item))
        else play(item)
    }

    // Focus: the rail's current section, and where content should land after a page change.
    val railFocus = remember { FocusRequester() }
    val contentFocus = remember { FocusRequester() }
    var railHasFocus by remember { mutableStateOf(false) }
    var focusedRail by remember { mutableStateOf<String?>(null) }

    // Moving through the rail shows each section after a short pause, so the D-pad never waits on a load.
    LaunchedEffect(focusedRail) {
        val id = focusedRail ?: return@LaunchedEffect
        delay(350)
        if (id != section || stack.size > 1) {
            stack.clear()
            stack.add(Page.Browse(id))
        }
    }

    BackHandler {
        when {
            // Opened straight onto an album or playlist from the home screen: Back goes back there.
            openItem != null && stack.size == 2 && stack.last() == Page.Detail(openItem) -> onExit()
            stack.size > 1 -> stack.removeAt(stack.lastIndex)
            !railHasFocus -> runCatching { railFocus.requestFocus() }
            else -> onExit()
        }
    }

    Box(Modifier.fillMaxSize().background(Brush.linearGradient(theme.background.let { if (it.size >= 2) it else listOf(it.firstOrNull() ?: Color(0xFF0B1220), Color(0xFF16233A)) }))) {
        Row(Modifier.fillMaxSize()) {
            // ------------------------------------------------------------ rail
            Column(
                Modifier.width(250.dp).fillMaxHeight().background(Color.Black.copy(alpha = 0.28f))
                    .padding(horizontal = 18.dp, vertical = 28.dp)
                    // Coming back to the rail lands on the current section, not whichever row is nearest.
                    .focusProperties { enter = { railFocus } }
                    .focusGroup()
                    .onFocusChanged { railHasFocus = it.hasFocus },
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 10.dp, bottom = 18.dp)) {
                    HaIcon("mdi:music-circle", 30.sp, theme.accent)
                    Spacer(Modifier.width(10.dp))
                    Text("Music", fontSize = 24.sp, fontWeight = FontWeight.SemiBold, color = theme.text)
                }
                SECTIONS.forEach { s ->
                    RailItem(
                        s.title, s.icon, selected = s.id == section, theme = theme,
                        modifier = if (s.id == section) Modifier.focusRequester(railFocus) else Modifier,
                        onFocus = { focusedRail = s.id },
                    ) {
                        if (s.id != section || stack.size > 1) {
                            stack.clear()
                            stack.add(Page.Browse(s.id))
                        }
                        scope.launch { delay(120); runCatching { contentFocus.requestFocus() } }
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("Playing to", fontSize = 13.sp, color = theme.muted, modifier = Modifier.padding(start = 10.dp))
                RailItem(targetName, if (target != null && target == tvPlayer) "mdi:television" else "mdi:speaker", false, theme) {
                    picking = { chooseTarget(it) }
                }
                RailItem("Music Assistant app", "mdi:open-in-new", false, theme) { MusicAssistant.openFullScreen(context) }
            }

            // ------------------------------------------------------------ content
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (val p = page) {
                    is Page.Detail -> DetailPage(p.item, theme, contentFocus, ::play, ::open) { options = it }
                    is Page.Browse -> when (p.section) {
                        "home" -> HomePage(theme, contentFocus, ::open) { options = it }
                        "search" -> SearchPage(theme, contentFocus, ::open) { options = it }
                        "now" -> NowPage(target, targetName, theme, contentFocus) { picking = { chooseTarget(it) } }
                        else -> LibraryPage(libraries.getOrPut(p.section) { Library(p.section) }, theme, contentFocus, ::open) { options = it }
                    }
                }
            }
        }

        options?.let { item ->
            OptionsDialog(item, theme, onDismiss = { options = null }) { action ->
                options = null
                when (action) {
                    "open" -> open(item)
                    "play" -> play(item)
                    "next" -> play(item, "next")
                    "add" -> play(item, "add")
                    "radio" -> play(item, radio = true)
                    "on" -> picking = { chosen -> play(item, on = chosen) }
                }
            }
        }
        picking?.let { onPick ->
            SpeakerDialog(players, tvPlayer, target, theme, onDismiss = { picking = null }) { id ->
                picking = null
                onPick(id)
            }
        }
    }

    LaunchedEffect(Unit) { delay(200); runCatching { contentFocus.requestFocus() }.onFailure { runCatching { railFocus.requestFocus() } } }
}

// -------------------------------------------------------------------- pages

@Composable
private fun HomePage(theme: HubTheme, entry: FocusRequester, open: (Item) -> Unit, more: (Item) -> Unit) {
    val shelves by produceState<List<MusicAssistant.Shelf>?>(null) {
        value = withContext(Dispatchers.IO) {
            listOf(
                MusicAssistant.Shelf("Recently played", MusicAssistant.page("album", 0, 20, "last_played_desc")),
                MusicAssistant.Shelf("Playlists", MusicAssistant.page("playlist", 0, 20, "last_played_desc")),
                MusicAssistant.Shelf("Favourite albums", MusicAssistant.page("album", 0, 20, "name", favourites = true)),
                MusicAssistant.Shelf("Recently added", MusicAssistant.page("album", 0, 20, "timestamp_added_desc")),
                MusicAssistant.Shelf("Radio", MusicAssistant.page("radio", 0, 20, "name", favourites = true)
                    .ifEmpty { MusicAssistant.page("radio", 0, 20, "name") }),
                MusicAssistant.Shelf("Artists you play", MusicAssistant.page("artist", 0, 20, "last_played_desc")),
            ).filter { it.items.isNotEmpty() }
        }
    }
    val list = shelves
    when {
        list == null -> Centered("Loading your music…", theme)
        list.isEmpty() -> Centered("Music Assistant has nothing in its library yet, or isn't set up in Home Assistant.", theme)
        else -> {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 32.dp, bottom = 48.dp), verticalArrangement = Arrangement.spacedBy(26.dp)) {
                itemsIndexed(list) { si, shelf ->
                    Column {
                        Text(shelf.title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = theme.text, modifier = Modifier.padding(start = 40.dp, bottom = 12.dp))
                        LazyRow(contentPadding = PaddingValues(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                            itemsIndexed(shelf.items) { i, item ->
                                ArtCard(item, theme, if (si == 0 && i == 0) Modifier.focusRequester(entry) else Modifier, { open(item) }) { more(item) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryPage(lib: Library, theme: HubTheme, entry: FocusRequester, open: (Item) -> Unit, more: (Item) -> Unit) {
    val title = SECTIONS.first { it.id == lib.type }.title
    suspend fun loadMore() {
        if (lib.loading || lib.end) return
        lib.loading = true
        val order = lib.order
        val next = withContext(Dispatchers.IO) { runCatching { MusicAssistant.page(lib.type, lib.items.size, PAGE, order) }.getOrNull() }
        if (order != lib.order) { lib.loading = false; return } // the sort changed meanwhile
        if (next == null) lib.failed = true else {
            lib.items.addAll(next.filter { n -> lib.items.none { it.uri == n.uri } })
            if (next.size < PAGE) lib.end = true
        }
        lib.loading = false
    }
    LaunchedEffect(lib, lib.order) { if (lib.items.isEmpty()) loadMore() }

    val restore = remember { FocusRequester() }
    LaunchedEffect(lib, lib.items.isNotEmpty()) {
        if (lib.items.isNotEmpty()) { delay(60); runCatching { restore.requestFocus() } }
    }

    Column(Modifier.fillMaxSize().padding(top = 28.dp)) {
        Row(Modifier.padding(horizontal = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = theme.text)
            Spacer(Modifier.width(24.dp))
            SORTS.forEach { (id, label) ->
                Chip(label, selected = lib.order == id, theme = theme, modifier = Modifier.padding(end = 10.dp)) {
                    if (lib.order != id) lib.reset(id)
                }
            }
            Spacer(Modifier.weight(1f))
            if (lib.items.isNotEmpty()) Text("${lib.items.size}${if (lib.end) "" else "+"}", fontSize = 16.sp, color = theme.muted)
        }
        Spacer(Modifier.height(18.dp))
        when {
            lib.items.isEmpty() && (lib.loading || !lib.end && !lib.failed) -> Centered("Loading $title…", theme)
            lib.items.isEmpty() -> Centered(if (lib.failed) "Couldn't load $title from Music Assistant." else "No ${title.lowercase()} in your library yet.", theme)
            lib.type == "track" -> {
                LaunchedEffect(lib.list) {
                    snapshotFlow { lib.list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
                        .distinctUntilChanged().collect { last -> if (last >= lib.items.size - 15) loadMore() }
                }
                LazyColumn(Modifier.fillMaxSize(), state = lib.list, contentPadding = PaddingValues(start = 40.dp, end = 40.dp, bottom = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(lib.items, key = { _, it -> it.uri }) { i, item ->
                        TrackRow(null, item, theme,
                            Modifier.then(if (i == lib.focusIndex) Modifier.focusRequester(restore) else Modifier)
                                .then(if (i == 0) Modifier.focusRequester(entry) else Modifier)
                                .onFocusChanged { if (it.isFocused) lib.focusIndex = i },
                            { open(item) }) { more(item) }
                    }
                }
            }
            else -> {
                LaunchedEffect(lib.grid) {
                    snapshotFlow { lib.grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
                        .distinctUntilChanged().collect { last -> if (last >= lib.items.size - 18) loadMore() }
                }
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(176.dp),
                    state = lib.grid,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 40.dp, end = 40.dp, bottom = 48.dp, top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    itemsIndexed(lib.items, key = { _, it -> it.uri }) { i, item ->
                        ArtCard(item, theme,
                            Modifier.then(if (i == lib.focusIndex) Modifier.focusRequester(restore) else Modifier)
                                .then(if (i == 0) Modifier.focusRequester(entry) else Modifier)
                                .onFocusChanged { if (it.isFocused) lib.focusIndex = i },
                            { open(item) }) { more(item) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailPage(
    item: Item,
    theme: HubTheme,
    entry: FocusRequester,
    play: (Item, String, Boolean, String?) -> Unit,
    open: (Item) -> Unit,
    more: (Item) -> Unit,
) {
    val children by produceState<List<Item>?>(null, item.uri) {
        value = withContext(Dispatchers.IO) { MusicAssistant.browse(item) } ?: emptyList()
    }
    val art by produceState(item.image?.let { ArtCache.cached(it, 480) }, item.image) {
        if (value == null) value = item.image?.let { ArtCache.load(it, 480) }
    }
    val kids = children
    val isArtist = item.mediaType == "artist"
    LaunchedEffect(item.uri) { delay(150); runCatching { entry.requestFocus() } }

    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 40.dp, end = 40.dp, top = 32.dp, bottom = 48.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(bottom = 22.dp)) {
                Box(
                    Modifier.size(220.dp).clip(if (isArtist) CircleShape else RoundedCornerShape(16.dp)).background(theme.card),
                    contentAlignment = Alignment.Center,
                ) {
                    val a = art ?: kids?.firstOrNull()?.image?.let { ArtCache.cached(it, 480) }
                    if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else HaIcon(typeIcon(item.mediaType), 72.sp, theme.muted)
                }
                Spacer(Modifier.width(32.dp))
                Column(Modifier.weight(1f)) {
                    Text(typeLabel(item.mediaType), fontSize = 15.sp, color = theme.accent)
                    Text(item.name, fontSize = 38.sp, lineHeight = 44.sp, fontWeight = FontWeight.SemiBold, color = theme.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (item.subtitle.isNotBlank() && item.subtitle != typeLabel(item.mediaType)) {
                        Text(item.subtitle, fontSize = 20.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    kids?.let { k ->
                        if (k.isNotEmpty()) Text(if (isArtist) "${k.size} albums" else "${k.size} songs", fontSize = 15.sp, color = theme.muted)
                    }
                    Spacer(Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        ActionButton(if (isArtist) "Play" else "Play", "mdi:play", theme, primary = true, modifier = Modifier.focusRequester(entry)) { play(item, "replace", false, null) }
                        if (!isArtist) ActionButton("Play next", "mdi:playlist-play", theme) { play(item, "next", false, null) }
                        if (!isArtist) ActionButton("Add to queue", "mdi:playlist-plus", theme) { play(item, "add", false, null) }
                        ActionButton("Radio", "mdi:radio-tower", theme) { play(item, "replace", true, null) }
                    }
                }
            }
        }
        when {
            kids == null -> item { Text("Loading…", fontSize = 18.sp, color = theme.muted, modifier = Modifier.padding(top = 12.dp)) }
            kids.isEmpty() -> item { Text("Nothing to show here.", fontSize = 18.sp, color = theme.muted, modifier = Modifier.padding(top = 12.dp)) }
            isArtist -> {
                val rows = kids.chunked(5)
                itemsIndexed(rows) { _, row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.padding(bottom = 16.dp)) {
                        row.forEach { album -> ArtCard(album.copy(subtitle = ""), theme, Modifier, { open(album) }) { more(album) } }
                    }
                }
            }
            else -> itemsIndexed(kids) { i, track ->
                TrackRow(i + 1, track, theme, Modifier, { play(track, "replace", false, null) }) { more(track) }
            }
        }
    }
}

@Composable
private fun SearchPage(theme: HubTheme, entry: FocusRequester, open: (Item) -> Unit, more: (Item) -> Unit) {
    var query by remember { mutableStateOf(lastQuery) }
    var results by remember { mutableStateOf(lastResults) }
    var searching by remember { mutableStateOf(false) }
    var runNow by remember { mutableIntStateOf(0) }
    LaunchedEffect(query, runNow) {
        val q = query.trim()
        if (q.length < 2) { results = emptyList(); return@LaunchedEffect }
        if (q == lastQuery && results.isNotEmpty()) return@LaunchedEffect
        if (runNow == 0) delay(700)
        searching = true
        val r = withContext(Dispatchers.IO) { runCatching { MusicAssistant.search(q) }.getOrDefault(emptyList()) }
        results = r
        lastQuery = q
        lastResults = r
        searching = false
    }
    Column(Modifier.fillMaxSize().padding(top = 28.dp)) {
        Text("Search", fontSize = 30.sp, fontWeight = FontWeight.SemiBold, color = theme.text, modifier = Modifier.padding(horizontal = 40.dp))
        Spacer(Modifier.height(14.dp))
        var fieldFocused by remember { mutableStateOf(false) }
        BasicTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            textStyle = TextStyle(color = theme.text, fontSize = 22.sp),
            cursorBrush = SolidColor(theme.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { runNow++ }),
            modifier = Modifier.padding(horizontal = 40.dp).fillMaxWidth(0.7f).focusRequester(entry)
                .onFocusChanged { fieldFocused = it.isFocused }
                .background(theme.card, RoundedCornerShape(14.dp))
                .border(2.dp, if (fieldFocused) theme.accent else Color.Transparent, RoundedCornerShape(14.dp))
                .padding(horizontal = 20.dp, vertical = 14.dp),
            decorationBox = { inner ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HaIcon("mdi:magnify", 24.sp, theme.muted)
                    Spacer(Modifier.width(12.dp))
                    Box {
                        if (query.isEmpty()) Text("Artists, albums, songs, playlists, radio", fontSize = 22.sp, color = theme.muted)
                        inner()
                    }
                }
            },
        )
        Spacer(Modifier.height(20.dp))
        when {
            searching && results.isEmpty() -> Centered("Searching…", theme)
            query.trim().length < 2 -> Centered("Press OK on the box above to type, or use the remote's microphone if your keyboard has one.", theme)
            results.isEmpty() && !searching -> Centered("Nothing found for \"${query.trim()}\".", theme)
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 48.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                itemsIndexed(results) { _, shelf ->
                    Column {
                        Text(shelf.title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = theme.text, modifier = Modifier.padding(start = 40.dp, bottom = 10.dp))
                        if (shelf.items.firstOrNull()?.mediaType == "track") {
                            Column(Modifier.padding(horizontal = 40.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                shelf.items.take(6).forEach { t -> TrackRow(null, t, theme, Modifier, { open(t) }) { more(t) } }
                            }
                        } else {
                            LazyRow(contentPadding = PaddingValues(horizontal = 40.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                                itemsIndexed(shelf.items) { _, item -> ArtCard(item, theme, Modifier, { open(item) }) { more(item) } }
                            }
                        }
                    }
                }
            }
        }
    }
}

// Keeps the last search while the screen is open, so Back from a result returns to it.
private var lastQuery = ""
private var lastResults: List<MusicAssistant.Shelf> = emptyList()

@Composable
private fun NowPage(target: String?, targetName: String, theme: HubTheme, entry: FocusRequester, pickSpeaker: () -> Unit) {
    if (target == null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Choose a speaker to see what it's playing.", fontSize = 20.sp, color = theme.muted)
            Spacer(Modifier.height(16.dp))
            ActionButton("Choose a speaker", "mdi:speaker", theme, primary = true, modifier = Modifier.focusRequester(entry)) { pickSpeaker() }
        }
        return
    }
    var sp by remember(target) { mutableStateOf<MusicAssistant.Speaker?>(null) }
    var showQueue by remember { mutableStateOf(false) }
    val queueButton = remember { FocusRequester() }
    var queueWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showQueue) {
        if (showQueue) queueWasOpen = true
        else if (queueWasOpen) { delay(60); runCatching { queueButton.requestFocus() } }
    }
    var poke by remember { mutableIntStateOf(0) }
    LaunchedEffect(target, poke) {
        while (true) {
            sp = withContext(Dispatchers.IO) { MusicAssistant.speaker(target) }
            delay(3_000)
        }
    }
    val tick by produceState(System.currentTimeMillis()) { while (true) { value = System.currentTimeMillis(); delay(1_000) } }
    val scope = rememberCoroutineScope()
    fun send(service: String, extra: JSONObject = JSONObject()) {
        scope.launch {
            withContext(Dispatchers.IO) { MusicAssistant.controlOn(target, service, extra) }
            delay(400)
            poke++
        }
    }
    val s = sp
    val art by produceState(s?.image?.let { ArtCache.cached(it, 640) }, s?.image) {
        value = s?.image?.let { ArtCache.load(it, 640) }
    }
    Box(Modifier.fillMaxSize()) {
    Row(Modifier.fillMaxSize().padding(horizontal = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(340.dp).clip(RoundedCornerShape(20.dp)).background(theme.card), contentAlignment = Alignment.Center) {
            val a = art
            if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else HaIcon("mdi:music", 96.sp, theme.muted)
        }
        Spacer(Modifier.width(48.dp))
        Column(Modifier.weight(1f)) {
            Text("On $targetName", fontSize = 16.sp, color = theme.accent)
            Text(
                s?.title?.ifBlank { null } ?: if (s == null) "Loading…" else "Nothing playing",
                fontSize = 40.sp, lineHeight = 46.sp, fontWeight = FontWeight.SemiBold, color = theme.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (!s?.artist.isNullOrBlank()) Text(s!!.artist, fontSize = 22.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(22.dp))
            if (s != null && s.durationS > 0) {
                val pos = (s.positionS + if (s.playing) (tick - s.positionAtMs) / 1000.0 else 0.0).coerceIn(0.0, s.durationS)
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(theme.text.copy(alpha = 0.18f))) {
                    Box(Modifier.fillMaxWidth((pos / s.durationS).toFloat()).height(6.dp).background(theme.accent))
                }
                Row(Modifier.padding(top = 6.dp)) {
                    Text(clockText(pos), fontSize = 14.sp, color = theme.muted)
                    Spacer(Modifier.weight(1f))
                    Text(clockText(s.durationS), fontSize = 14.sp, color = theme.muted)
                }
            }
            Spacer(Modifier.height(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                RoundButton("mdi:shuffle-variant", 52, theme, on = s?.shuffle == true) { send("shuffle_set", JSONObject().put("shuffle", !(s?.shuffle ?: false))) }
                RoundButton("mdi:skip-previous", 60, theme) { send("media_previous_track") }
                RoundButton(if (s?.playing == true) "mdi:pause" else "mdi:play", 76, theme, modifier = Modifier.focusRequester(entry)) { send("media_play_pause") }
                RoundButton("mdi:skip-next", 60, theme) { send("media_next_track") }
                RoundButton(
                    when (s?.repeat) { "one" -> "mdi:repeat-once"; "all" -> "mdi:repeat"; else -> "mdi:repeat-off" }, 52, theme,
                    on = s?.repeat == "all" || s?.repeat == "one",
                ) {
                    val next = when (s?.repeat) { "off", null -> "all"; "all" -> "one"; else -> "off" }
                    send("repeat_set", JSONObject().put("repeat", next))
                }
                Spacer(Modifier.width(18.dp))
                RoundButton("mdi:volume-minus", 52, theme) { send("volume_set", JSONObject().put("volume_level", ((s?.volume ?: 0.3) - 0.05).coerceIn(0.0, 1.0))) }
                Text(s?.let { "${(it.volume * 100).toInt()}%" } ?: "", fontSize = 16.sp, color = theme.muted, modifier = Modifier.width(48.dp))
                RoundButton("mdi:volume-plus", 52, theme) { send("volume_set", JSONObject().put("volume_level", ((s?.volume ?: 0.3) + 0.05).coerceIn(0.0, 1.0))) }
            }
            Spacer(Modifier.height(28.dp))
            s?.upNext?.let { next ->
                Text("Up next" + if (s.queueSize > 0) " · ${s.queueSize} in the queue" else "", fontSize = 15.sp, color = theme.muted)
                Spacer(Modifier.height(8.dp))
                TrackRow(null, next, theme, Modifier.fillMaxWidth(0.8f), { send("media_next_track") }) {}
            }
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ActionButton("Queue", "mdi:playlist-music", theme, modifier = Modifier.focusRequester(queueButton)) { showQueue = true }
                ActionButton("Change speaker", "mdi:speaker-multiple", theme) { pickSpeaker() }
            }
        }
    }
    if (showQueue) {
        BackHandler { showQueue = false }
        QueuePanel(target, QueueColors(theme.card.copy(alpha = 1f), theme.text, theme.muted, theme.accent, theme.text.copy(alpha = 0.06f))) { showQueue = false }
    }
    }
    LaunchedEffect(Unit) { delay(200); runCatching { entry.requestFocus() } }
}

// -------------------------------------------------------------------- building blocks

@Composable
private fun RailItem(
    title: String,
    icon: String,
    selected: Boolean,
    theme: HubTheme,
    modifier: Modifier = Modifier,
    onFocus: () -> Unit = {},
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(50.dp).onFocusChanged { if (it.isFocused) onFocus() },
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) theme.accent.copy(alpha = 0.22f) else Color.Transparent,
            contentColor = theme.text,
            focusedContainerColor = theme.accent,
            focusedContentColor = onAccent(theme),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.03f),
    ) {
        Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            HaIcon(icon, 22.sp, LocalContentColor.current)
            Spacer(Modifier.width(14.dp))
            Text(title, fontSize = 17.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun ArtCard(item: Item, theme: HubTheme, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    val art by produceState(item.image?.let { ArtCache.cached(it, 352) }, item.image) {
        if (value == null) value = item.image?.let { ArtCache.load(it, 352) }
    }
    val round = item.mediaType == "artist"
    Column(Modifier.width(176.dp)) {
        Surface(
            onClick = onClick,
            onLongClick = onLongClick,
            modifier = modifier.size(176.dp),
            shape = ClickableSurfaceDefaults.shape(if (round) CircleShape else RoundedCornerShape(theme.radius)),
            colors = ClickableSurfaceDefaults.colors(containerColor = theme.card, focusedContainerColor = theme.cardFocused),
            border = ClickableSurfaceDefaults.border(
                focusedBorder = Border(androidx.compose.foundation.BorderStroke(3.dp, Color.White), shape = if (round) CircleShape else RoundedCornerShape(theme.radius)),
            ),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val a = art
                if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else HaIcon(typeIcon(item.mediaType), 48.sp, theme.muted)
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(item.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = if (round) Modifier.align(Alignment.CenterHorizontally) else Modifier)
        if (item.subtitle.isNotBlank()) {
            Text(item.subtitle, fontSize = 14.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = if (round) Modifier.align(Alignment.CenterHorizontally) else Modifier)
        }
    }
}

@Composable
private fun TrackRow(number: Int?, item: Item, theme: HubTheme, modifier: Modifier, onClick: () -> Unit, onLongClick: () -> Unit) {
    val art by produceState(item.image?.let { ArtCache.cached(it, 96) }, item.image) {
        if (value == null && number == null) value = item.image?.let { ArtCache.load(it, 96) }
    }
    Surface(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = modifier.fillMaxWidth().height(60.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = theme.card.copy(alpha = 0.55f), contentColor = theme.text,
            focusedContainerColor = theme.cardFocused, focusedContentColor = theme.text,
        ),
        border = ClickableSurfaceDefaults.border(focusedBorder = Border(androidx.compose.foundation.BorderStroke(2.dp, theme.accent), shape = RoundedCornerShape(12.dp))),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f),
    ) {
        Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            if (number != null) {
                Text("$number", fontSize = 16.sp, color = theme.muted, modifier = Modifier.width(34.dp))
            } else {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)).background(theme.card), contentAlignment = Alignment.Center) {
                    val a = art
                    if (a != null) Image(a, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else HaIcon(typeIcon(item.mediaType), 20.sp, theme.muted)
                }
                Spacer(Modifier.width(14.dp))
            }
            Text(item.name, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (item.subtitle.isNotBlank()) {
                Spacer(Modifier.width(16.dp))
                Text(item.subtitle, fontSize = 15.sp, color = theme.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.6f))
            }
        }
    }
}

@Composable
private fun ActionButton(title: String, icon: String, theme: HubTheme, primary: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val pill = RoundedCornerShape(28.dp)
    Surface(
        onClick = onClick,
        modifier = modifier.height(50.dp),
        shape = ClickableSurfaceDefaults.shape(pill),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (primary) theme.accent else theme.card,
            contentColor = if (primary) onAccent(theme) else theme.text,
            focusedContainerColor = Color.White,
            focusedContentColor = Color(0xFF0D1B32),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f),
    ) {
        Row(Modifier.fillMaxHeight().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            HaIcon(icon, 22.sp, LocalContentColor.current)
            Spacer(Modifier.width(8.dp))
            Text(title, fontSize = 17.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

@Composable
private fun Chip(title: String, selected: Boolean, theme: HubTheme, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(40.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(20.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) theme.accent.copy(alpha = 0.3f) else theme.card.copy(alpha = 0.6f),
            contentColor = theme.text,
            focusedContainerColor = Color.White,
            focusedContentColor = Color(0xFF0D1B32),
        ),
    ) {
        Box(Modifier.fillMaxHeight().padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
            Text(title, fontSize = 15.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
        }
    }
}

@Composable
private fun RoundButton(icon: String, size: Int, theme: HubTheme, on: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.size(size.dp),
        shape = ClickableSurfaceDefaults.shape(CircleShape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (on) theme.accent.copy(alpha = 0.45f) else theme.text.copy(alpha = 0.12f),
            contentColor = theme.text,
            focusedContainerColor = Color.White,
            focusedContentColor = Color.Black,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.1f),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            HaIcon(icon, (size * 0.45f).sp, LocalContentColor.current)
        }
    }
}

@Composable
private fun Centered(text: String, theme: HubTheme) {
    Box(Modifier.fillMaxSize().padding(48.dp), contentAlignment = Alignment.Center) {
        Text(text, fontSize = 19.sp, color = theme.muted)
    }
}

@Composable
private fun OptionsDialog(item: Item, theme: HubTheme, onDismiss: () -> Unit, onAction: (String) -> Unit) {
    // The OK press that opened this dialog may still repeat or release here: ignore it briefly.
    val openedAt = remember { System.currentTimeMillis() }
    fun act(a: String) { if (System.currentTimeMillis() - openedAt > 450) onAction(a) }
    val container = item.mediaType in setOf("album", "playlist", "artist", "podcast", "audiobook")
    val actions = buildList {
        if (container) add(Triple("open", "Open", "mdi:folder-open-outline"))
        add(Triple("play", "Play now", "mdi:play"))
        if (item.mediaType != "artist" && item.mediaType != "radio") {
            add(Triple("next", "Play next", "mdi:playlist-play"))
            add(Triple("add", "Add to queue", "mdi:playlist-plus"))
        }
        if (item.mediaType != "radio") add(Triple("radio", "Start radio from this", "mdi:radio-tower"))
        add(Triple("on", "Play on…", "mdi:speaker-multiple"))
    }
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(460.dp).background(theme.card.copy(alpha = 1f), RoundedCornerShape(20.dp)).padding(24.dp)) {
            Text(item.name, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = theme.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (item.subtitle.isNotBlank()) Text(item.subtitle, fontSize = 16.sp, color = theme.muted, maxLines = 1)
            Spacer(Modifier.height(16.dp))
            val first = remember { FocusRequester() }
            actions.forEachIndexed { i, (id, label, icon) ->
                DialogRow(label, icon, theme, if (i == 0) Modifier.focusRequester(first) else Modifier) { act(id) }
                Spacer(Modifier.height(8.dp))
            }
            LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
        }
    }
}

@Composable
private fun SpeakerDialog(
    players: List<MusicAssistant.Player>,
    tvPlayer: String?,
    current: String?,
    theme: HubTheme,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    val openedAt = remember { System.currentTimeMillis() }
    var list by remember { mutableStateOf(players) }
    LaunchedEffect(Unit) { if (list.isEmpty()) list = withContext(Dispatchers.IO) { MusicAssistant.players() } }
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.width(520.dp).background(theme.card.copy(alpha = 1f), RoundedCornerShape(20.dp)).padding(24.dp)) {
            Text("Play on", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = theme.text)
            Spacer(Modifier.height(14.dp))
            if (list.isEmpty()) {
                Text("Music Assistant has no speakers in Home Assistant.", color = theme.muted)
            } else {
                val first = remember { FocusRequester() }
                // This TV first, then the rest by name.
                val sorted = list.sortedWith(compareBy({ it.entityId != tvPlayer }, { it.name.lowercase() }))
                val focusIndex = sorted.indexOfFirst { it.entityId == current }.coerceAtLeast(0)
                LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(sorted) { i, p ->
                        val label = if (p.entityId == tvPlayer) "${p.name} (this TV)" else p.name
                        DialogRow(
                            label + if (p.entityId == current) "  ✓" else "",
                            if (p.entityId == tvPlayer) "mdi:television" else "mdi:speaker",
                            theme,
                            if (i == focusIndex) Modifier.focusRequester(first) else Modifier,
                        ) { if (System.currentTimeMillis() - openedAt > 450) onPick(p.entityId) }
                    }
                }
                LaunchedEffect(sorted) { delay(50); runCatching { first.requestFocus() } }
            }
        }
    }
}

@Composable
private fun DialogRow(label: String, icon: String, theme: HubTheme, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(12.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = theme.text.copy(alpha = 0.06f), contentColor = theme.text,
            focusedContainerColor = theme.accent, focusedContentColor = onAccent(theme),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            HaIcon(icon, 22.sp, LocalContentColor.current)
            Spacer(Modifier.width(14.dp))
            Text(label, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun onAccent(theme: HubTheme): Color =
    if (androidx.core.graphics.ColorUtils.calculateLuminance(
            android.graphics.Color.argb(255, (theme.accent.red * 255).toInt(), (theme.accent.green * 255).toInt(), (theme.accent.blue * 255).toInt()),
        ) > 0.4
    ) Color(0xFF081320) else Color.White

private fun typeIcon(type: String) = when (type) {
    "artist" -> "mdi:account-music"
    "album" -> "mdi:album"
    "playlist" -> "mdi:playlist-music"
    "radio" -> "mdi:radio"
    "podcast" -> "mdi:podcast"
    "audiobook" -> "mdi:book-music"
    else -> "mdi:music-note"
}

private fun typeLabel(type: String) = when (type) {
    "artist" -> "Artist"
    "album" -> "Album"
    "playlist" -> "Playlist"
    "radio" -> "Radio"
    "podcast" -> "Podcast"
    "audiobook" -> "Audiobook"
    else -> "Song"
}

private fun clockText(s: Double): String {
    val t = s.toInt()
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}
