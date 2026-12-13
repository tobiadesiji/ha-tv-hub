package uk.co.tsasystems.tvhub.music

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.LauncherConfigStore
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.HaApi
import uk.co.tsasystems.tvhub.ha.HaAuth
import uk.co.tsasystems.tvhub.web.WebActivity

/**
 * Music Assistant, through Home Assistant's music_assistant integration: the library for the
 * home screen's Music rows, playing to a speaker or to this TV, what this TV is playing, and
 * opening Music Assistant's own app full screen. Network calls block; use them off the main thread.
 */
object MusicAssistant {
    private const val TAG = "MusicAssistant"

    /** What the TV does when music starts playing on it: "player" (full screen) or "home" (stay, show the card). */
    const val KEY_ON_TV = "music_on_tv"
    val onTv: String get() = if (Prefs.getRaw(KEY_ON_TV) == "home") "home" else "player"
    private val JSON = "application/json".toMediaType()

    data class Item(val uri: String, val mediaType: String, val name: String, val subtitle: String, val image: String?)
    data class Shelf(val title: String, val items: List<Item>)
    data class Player(val entityId: String, val name: String, val model: String = "", val maker: String = "", val queue: String = "")

    /** What a Music Assistant player is playing (used for this TV's now-playing screen). */
    data class Now(
        val entityId: String,
        val state: String,
        val title: String,
        val artist: String,
        val album: String,
        val image: String?,
        val durationS: Double,
        val positionS: Double,
        val positionAtMs: Long,
    ) {
        val playing get() = state == "playing"
    }

    private val _shelves = MutableStateFlow<List<Shelf>>(emptyList())
    val shelves: StateFlow<List<Shelf>> = _shelves

    private val _now = MutableStateFlow<Now?>(null)
    /** This TV's Music Assistant player, while it has something loaded. */
    val now: StateFlow<Now?> = _now

    @Volatile private var entryId: String? = null
    @Volatile private var players: List<Player> = emptyList()
    @Volatile private var playersAt = 0L

    /** The music_assistant config entry, or null if Music Assistant isn't set up in Home Assistant. */
    private fun configEntry(): String? {
        entryId?.let { return it }
        val res = runCatching {
            HaAuth.wsAll(listOf(JSONObject().put("type", "config_entries/get").put("domain", "music_assistant"))).first()
        }.getOrNull() as? JSONArray ?: return null
        for (i in 0 until res.length()) {
            val e = res.optJSONObject(i) ?: continue
            if (e.optString("state") == "loaded") return e.optString("entry_id").also { entryId = it }
        }
        return null
    }

    private fun serviceResponse(service: String, data: JSONObject): JSONObject? = runCatching {
        val req = HaApi.resource("/api/services/music_assistant/$service?return_response")
            .post(data.toString().toRequestBody(JSON))
            .build()
        HaApi.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) { Log.w(TAG, "$service: HTTP ${r.code}"); return@use null }
            JSONObject(r.body!!.string()).optJSONObject("service_response")
        }
    }.onFailure { Log.w(TAG, "$service failed: ${it.message}") }.getOrNull()

    private fun library(type: String, limit: Int, favourites: Boolean = false): List<Item> =
        page(type, 0, limit, if (favourites) "name" else "last_played_desc", favourites)

    /** Reads one Music Assistant item from a service response. */
    private fun parseItem(o: JSONObject?, fallbackType: String = ""): Item? {
        if (o == null) return null
        val type = o.optString("media_type", fallbackType)
        val artists = o.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") } }
        val album = o.optJSONObject("album")?.optString("name").orEmpty()
        val item = Item(
            uri = o.optString("uri"),
            mediaType = type,
            name = o.optString("name") + o.optString("version").takeIf { it.isNotBlank() && type == "album" }?.let { " ($it)" }.orEmpty(),
            subtitle = artists?.joinToString(", ")?.ifBlank { null } ?: when (type) {
                "playlist" -> "Playlist"; "radio" -> "Radio"; "artist" -> "Artist"; "podcast" -> "Podcast"; else -> album
            },
            image = (o.optString("image").takeIf { it.startsWith("http") }
                ?: o.optJSONObject("album")?.optString("image")?.takeIf { it.startsWith("http") }),
        )
        return item.takeIf { it.uri.isNotBlank() && it.name.isNotBlank() }
    }

    /**
     * A page of the library. [type] is artist, album, track, playlist or radio; [order] is one of
     * Music Assistant's orderings (name, timestamp_added_desc, last_played_desc, ...).
     */
    fun page(type: String, offset: Int, limit: Int, order: String = "name", favourites: Boolean = false): List<Item> {
        val entry = configEntry() ?: return emptyList()
        val data = JSONObject().put("config_entry_id", entry).put("media_type", type).put("limit", limit)
            .put("offset", offset).put("order_by", order)
        if (favourites) data.put("favorite", true)
        val items = serviceResponse("get_library", data)?.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { parseItem(items.optJSONObject(it), type) }
    }

    /** Searches Music Assistant (library and providers): results by type, in display order. */
    fun search(query: String, limit: Int = 12): List<Shelf> {
        val entry = configEntry() ?: return emptyList()
        val r = serviceResponse("search", JSONObject().put("config_entry_id", entry).put("name", query).put("limit", limit))
            ?: return emptyList()
        return listOf("artists" to "Artists", "albums" to "Albums", "tracks" to "Songs", "playlists" to "Playlists", "radio" to "Radio")
            .map { (key, title) ->
                val a = r.optJSONArray(key) ?: JSONArray()
                Shelf(title, (0 until a.length()).mapNotNull { parseItem(a.optJSONObject(it)) })
            }.filter { it.items.isNotEmpty() }
    }

    /** What's inside an album, playlist or artist (tracks, or an artist's albums), via Home Assistant's media browser. */
    fun browse(item: Item): List<Item>? {
        val player = tvPlayer() ?: players().firstOrNull()?.entityId ?: return null
        val res = runCatching {
            HaAuth.wsAll(listOf(JSONObject().put("type", "media_player/browse_media").put("entity_id", player)
                .put("media_content_id", item.uri).put("media_content_type", item.mediaType))).first()
        }.onFailure { Log.w(TAG, "browse ${item.uri}: ${it.message}") }.getOrNull() as? JSONObject ?: return null
        val children = res.optJSONArray("children") ?: return emptyList()
        return (0 until children.length()).mapNotNull { i ->
            val c = children.optJSONObject(i) ?: return@mapNotNull null
            val title = c.optString("title")
            // Children are titled "Artist - Name"; split it so lists read naturally.
            val (artist, name) = title.split(" - ", limit = 2).let { if (it.size == 2) it[0] to it[1] else "" to title }
            val type = when (c.optString("media_class")) { "album" -> "album"; "track" -> "track"; "playlist" -> "playlist"; "artist" -> "artist"; else -> c.optString("media_content_type") }
            Item(c.optString("media_content_id"), type, name, artist, c.optString("thumbnail").takeIf { it.startsWith("http") })
        }.filter { it.uri.isNotBlank() }
    }

    /**
     * Plays [uri] on [target]. [enqueue] is replace (play now), play, next, replace_next or add;
     * [radio] starts Music Assistant's endless radio based on it.
     */
    fun playOn(target: String, uri: String, type: String, enqueue: String = "replace", radio: Boolean = false): Boolean = runCatching {
        val body = JSONObject().put("entity_id", target).put("media_id", uri).put("media_type", type).put("enqueue", enqueue)
        if (radio) body.put("radio_mode", true)
        val req = HaApi.resource("/api/services/music_assistant/play_media").post(body.toString().toRequestBody(JSON)).build()
        HaApi.http.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** A speaker's state for the queue screen. */
    data class Speaker(
        val entityId: String,
        val name: String,
        val state: String,
        val title: String,
        val artist: String,
        val image: String?,
        val volume: Double,
        val shuffle: Boolean,
        val repeat: String,
        val durationS: Double,
        val positionS: Double,
        val positionAtMs: Long,
        val upNext: Item?,
        val queueSize: Int,
        val queueId: String = "",
        val currentIndex: Int = -1,
    ) { val playing get() = state == "playing" }

    fun speaker(target: String): Speaker? {
        val s = runCatching {
            HaApi.http.newCall(HaApi.resource("/api/states/$target").build()).execute()
                .use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null }
        }.getOrNull() ?: return null
        val a = s.optJSONObject("attributes") ?: JSONObject()
        val q = serviceResponse("get_queue", JSONObject().put("entity_id", target))?.optJSONObject(target)
        val picture = a.optString("entity_picture")
        return Speaker(
            entityId = target,
            name = a.optString("friendly_name", target),
            state = s.optString("state"),
            title = a.optString("media_title"),
            artist = a.optString("media_artist"),
            image = when {
                picture.startsWith("http") -> picture
                picture.startsWith("/") -> Prefs.haUrl.trimEnd('/') + picture
                else -> null
            },
            volume = a.optDouble("volume_level", 0.0),
            shuffle = a.optBoolean("shuffle", q?.optBoolean("shuffle_enabled") ?: false),
            repeat = a.optString("repeat", q?.optString("repeat_mode") ?: "off"),
            durationS = a.optDouble("media_duration", 0.0),
            positionS = a.optDouble("media_position", 0.0),
            positionAtMs = runCatching { java.time.OffsetDateTime.parse(a.optString("media_position_updated_at")).toInstant().toEpochMilli() }
                .getOrDefault(System.currentTimeMillis()),
            upNext = parseItem(q?.optJSONObject("next_item")?.optJSONObject("media_item")),
            queueSize = q?.optInt("items") ?: 0,
            queueId = q?.optString("queue_id")?.ifBlank { null } ?: a.optString("active_queue"),
            currentIndex = q?.optInt("current_index", -1) ?: -1,
        )
    }

    /** Calls a media_player service on [target] (media_play_pause, shuffle_set, volume_set, ...). */
    fun controlOn(target: String, service: String, extra: JSONObject = JSONObject()): Boolean = runCatching {
        val req = HaApi.resource("/api/services/media_player/$service")
            .post(JSONObject(extra.toString()).put("entity_id", target).toString().toRequestBody(JSON)).build()
        HaApi.http.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** Refreshes the home screen's Music rows. */
    fun refresh() {
        if (!Prefs.haConfigured || configEntry() == null) {
            _shelves.value = emptyList()
            return
        }
        _shelves.value = listOf(
            Shelf("Recently played", library("album", 16)),
            Shelf("Playlists", library("playlist", 16)),
            Shelf("Radio", library("radio", 12, favourites = true).ifEmpty { library("radio", 12) }),
        ).filter { it.items.isNotEmpty() }
    }

    /** Music Assistant's players in Home Assistant (cached for a minute). */
    fun players(): List<Player> {
        if (System.currentTimeMillis() - playersAt < 60_000 && players.isNotEmpty()) return players
        val t = """
            {% set ns = namespace(l=[]) %}
            {% for e in integration_entities('music_assistant') | select('match', 'media_player[.]') %}
              {% set ns.l = ns.l + [[e, state_attr(e, 'friendly_name') or e, device_attr(e, 'model') or '', device_attr(e, 'manufacturer') or '', state_attr(e, 'active_queue') or '']] %}
            {% endfor %}
            {{ ns.l | tojson }}
        """.trimIndent()
        val text = HaApi.templateBlocking(t) ?: return players
        players = runCatching {
            val a = JSONArray(text)
            (0 until a.length()).map { val p = a.getJSONArray(it); Player(p.getString(0), p.getString(1), p.optString(2), p.optString(3), p.optString(4)) }
        }.getOrDefault(players)
        playersAt = System.currentTimeMillis()
        return players
    }

    /** This TV's own Music Assistant player: chosen on the admin page, else matched by name. */
    fun tvPlayer(): String? {
        Prefs.getRaw("ma_tv_player").takeIf { it.startsWith("media_player.") }?.let { return it }
        // This TV's own player, by its exact name: "Living Room TV" (Sendspin) or "Living Room TV Media"
        // (through Home Assistant). Never another player in the same room, such as the soundbar.
        val name = Prefs.deviceName.removeSuffix(" TV Hub").trim().lowercase()
        if (name.isBlank()) return null
        val wanted = setOf(name, "$name media", "$name tv", "$name tv media")
        val all = players()
        all.firstOrNull { it.name.lowercase().trim() in wanted }?.let { return it.entityId }
        // Music Assistant keeps the name a speaker first had ("Chromecast"); the TV's own model then
        // identifies it, as long as no other speaker shares it.
        val sameModel = all.filter { it.model.equals(android.os.Build.MODEL, true) && it.maker.equals(android.os.Build.MANUFACTURER, true) }
        return sameModel.singleOrNull()?.entityId
    }

    /** Where the Music row plays: the chosen speaker, else this TV. */
    fun defaultTarget(): String? = LauncherConfigStore.config.value.musicPlayer ?: tvPlayer()

    fun play(item: Item, player: String?): Boolean {
        val target = player ?: return false
        return runCatching {
            val req = HaApi.resource("/api/services/music_assistant/play_media")
                .post(
                    JSONObject().put("entity_id", target).put("media_id", item.uri).put("media_type", item.mediaType)
                        .put("enqueue", "replace").toString().toRequestBody(JSON),
                )
                .build()
            HaApi.http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /** Sends a transport command (media_play_pause, media_next_track, ...) to this TV's player. */
    fun control(service: String, extra: JSONObject = JSONObject()): Boolean {
        val target = _now.value?.entityId ?: tvPlayer() ?: return false
        return runCatching {
            val req = HaApi.resource("/api/services/media_player/$service")
                .post(extra.put("entity_id", target).toString().toRequestBody(JSON))
                .build()
            HaApi.http.newCall(req).execute().use { it.isSuccessful }
        }.getOrDefault(false)
    }

    /** Updates [now] from this TV's player. */
    fun refreshNow() {
        val id = tvPlayer()
        if (id == null) { _now.value = null; return }
        val s = runCatching {
            val req = HaApi.resource("/api/states/$id").build()
            HaApi.http.newCall(req).execute().use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null }
        }.getOrNull() ?: return
        val a = s.optJSONObject("attributes") ?: JSONObject()
        val state = s.optString("state")
        if (state !in setOf("playing", "paused", "buffering") || a.optString("media_title").isBlank()) {
            _now.value = null
            return
        }
        val updatedAt = runCatching { java.time.OffsetDateTime.parse(a.optString("media_position_updated_at")).toInstant().toEpochMilli() }
            .getOrDefault(System.currentTimeMillis())
        val picture = a.optString("entity_picture")
        _now.value = Now(
            entityId = id,
            state = state,
            title = a.optString("media_title"),
            artist = a.optString("media_artist"),
            album = a.optString("media_album_name"),
            image = when {
                picture.startsWith("http") -> picture
                picture.startsWith("/") -> Prefs.haUrl.trimEnd('/') + picture
                else -> null
            },
            durationS = a.optDouble("media_duration", 0.0),
            positionS = a.optDouble("media_position", 0.0),
            positionAtMs = updatedAt,
        )
    }

    /** Music Assistant's own app, full screen: the add-on's panel in Home Assistant, or its web address. */
    fun openFullScreen(context: Context) {
        kotlin.concurrent.thread(isDaemon = true, name = "ma-open") {
            val url = webUrl()
            if (url == null) {
                Log.w(TAG, "Couldn't find Music Assistant's address")
                return@thread
            }
            WebActivity.open(context, url)
        }
    }

    private fun webUrl(): String? {
        Prefs.getRaw("ma_url").trim().takeIf { it.startsWith("http") }?.let { return it }
        // The add-on's sidebar panel, if there is one (signed in already, and the kiosk style hides the sidebar).
        val panels = runCatching {
            HaAuth.wsAll(listOf(JSONObject().put("type", "get_panels"))).first()
        }.getOrNull() as? JSONObject
        panels?.keys()?.forEach { key ->
            val p = panels.optJSONObject(key) ?: return@forEach
            val path = p.optString("url_path")
            if (path.contains("music_assistant") || p.optString("title").equals("Music Assistant", ignoreCase = true)) {
                return Prefs.haUrl.trimEnd('/') + "/" + path
            }
        }
        // Else the server's own address, taken from a player's artwork link (http://host:8095/imageproxy/...).
        val t = "{{ integration_entities('music_assistant') | map('state_attr', 'entity_picture') | select('string') | select('match', 'http') | first | default('') }}"
        val pic = HaApi.templateBlocking(t)?.trim().orEmpty()
        return Regex("^(https?://[^/]+)/imageproxy").find(pic)?.groupValues?.get(1)
    }
}
