package uk.co.tsasystems.tvhub.music

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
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
    private val JSON = "application/json".toMediaType()

    data class Item(val uri: String, val mediaType: String, val name: String, val subtitle: String, val image: String?)
    data class Shelf(val title: String, val items: List<Item>)
    data class Player(val entityId: String, val name: String)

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
            HaAuth.wsAll(Prefs.haToken, listOf(JSONObject().put("type", "config_entries/get").put("domain", "music_assistant"))).first()
        }.getOrNull() as? JSONArray ?: return null
        for (i in 0 until res.length()) {
            val e = res.optJSONObject(i) ?: continue
            if (e.optString("state") == "loaded") return e.optString("entry_id").also { entryId = it }
        }
        return null
    }

    private fun serviceResponse(service: String, data: JSONObject): JSONObject? = runCatching {
        val req = Request.Builder()
            .url(Prefs.haUrl.trimEnd('/') + "/api/services/music_assistant/$service?return_response")
            .header("Authorization", "Bearer ${Prefs.haToken}")
            .post(data.toString().toRequestBody(JSON))
            .build()
        HaApi.http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) { Log.w(TAG, "$service: HTTP ${r.code}"); return@use null }
            JSONObject(r.body!!.string()).optJSONObject("service_response")
        }
    }.onFailure { Log.w(TAG, "$service failed: ${it.message}") }.getOrNull()

    private fun library(type: String, limit: Int, favourites: Boolean = false): List<Item> {
        val entry = configEntry() ?: return emptyList()
        val data = JSONObject().put("config_entry_id", entry).put("media_type", type).put("limit", limit)
            .put("order_by", if (favourites) "name" else "last_played_desc")
        if (favourites) data.put("favorite", true)
        val items = serviceResponse("get_library", data)?.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val o = items.optJSONObject(i) ?: return@mapNotNull null
            val artists = o.optJSONArray("artists")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name") } }
            Item(
                uri = o.optString("uri"),
                mediaType = o.optString("media_type", type),
                name = o.optString("name"),
                subtitle = artists?.joinToString(", ")?.ifBlank { null } ?: when (type) {
                    "playlist" -> "Playlist"; "radio" -> "Radio"; else -> ""
                },
                image = o.optString("image").takeIf { it.startsWith("http") },
            )
        }.filter { it.uri.isNotBlank() && it.name.isNotBlank() }
    }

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
              {% set ns.l = ns.l + [[e, state_attr(e, 'friendly_name') or e]] %}
            {% endfor %}
            {{ ns.l | tojson }}
        """.trimIndent()
        val text = HaApi.templateBlocking(t) ?: return players
        players = runCatching {
            val a = JSONArray(text)
            (0 until a.length()).map { val p = a.getJSONArray(it); Player(p.getString(0), p.getString(1)) }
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
        return players().firstOrNull { it.name.lowercase().trim() in wanted }?.entityId
    }

    /** Where the Music row plays: the chosen speaker, else this TV. */
    fun defaultTarget(): String? = LauncherConfigStore.config.value.musicPlayer ?: tvPlayer()

    fun play(item: Item, player: String?): Boolean {
        val target = player ?: return false
        return runCatching {
            val req = Request.Builder()
                .url(Prefs.haUrl.trimEnd('/') + "/api/services/music_assistant/play_media")
                .header("Authorization", "Bearer ${Prefs.haToken}")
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
            val req = Request.Builder()
                .url(Prefs.haUrl.trimEnd('/') + "/api/services/media_player/$service")
                .header("Authorization", "Bearer ${Prefs.haToken}")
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
            val req = Request.Builder().url(Prefs.haUrl.trimEnd('/') + "/api/states/$id")
                .header("Authorization", "Bearer ${Prefs.haToken}").build()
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
            HaAuth.wsAll(Prefs.haToken, listOf(JSONObject().put("type", "get_panels"))).first()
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
