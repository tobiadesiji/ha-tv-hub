package uk.co.tsasystems.tvhub.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.esphome.EspHomeServer
import uk.co.tsasystems.tvhub.mqtt.MqttBridge

data class HaTile(val entity: String, val name: String?, val icon: String?)
data class DashboardLink(val name: String, val path: String)

/** A room card: a photo, a Home Assistant area for its live summary, and what OK opens. */
data class RoomCard(val name: String, val area: String?, val image: String?, val dashboard: String?)

/**
 * Home screen layout, sent from Home Assistant or the admin page as JSON:
 *
 * ```json
 * {
 *   "title": "Living Room",
 *   "theme": "glass",               // dusk, classic, glass, aurora, minimal, seasonal
 *   "wallpaper": "/local/tv/wall.jpg",
 *   "accent": "#F0A64A",
 *   "card_size": "medium",          // small, medium, large
 *   "sections": ["glance", "favourites", "tiles", "dashboards", "apps"],
 *   "weather_entity": "weather.home",
 *   "glance": [{"entity": "sensor.outside_temperature", "name": "Outside", "icon": "🌡"}],
 *   "tiles": [{"entity": "light.living_room_cob_strip_light", "name": "COB", "icon": "💡"}],
 *   "dashboards": [{"name": "Living room", "path": "/lovelace/living-room"}],
 *   "pinned_apps": ["com.google.android.youtube.tv", "com.netflix.ninja"],
 *   "hidden_apps": ["com.android.vending"]
 * }
 * ```
 */
data class LauncherConfig(
    val title: String? = null,
    /** The Home Assistant area this TV is in (set when a room is chosen during setup). */
    val roomArea: String? = null,
    val theme: String = "classic",
    val wallpaper: String? = null,
    val accent: String? = null,
    val cardSize: String = "medium",
    val sections: List<String> = DEFAULT_SECTIONS,
    val weatherEntity: String? = null,
    val glance: List<HaTile> = emptyList(),
    val tiles: List<HaTile> = emptyList(),
    val dashboards: List<DashboardLink> = emptyList(),
    val rooms: List<RoomCard> = emptyList(),
    /** Where the Music row plays: a Music Assistant player (default: this TV, if Music Assistant has it). */
    val musicPlayer: String? = null,
    val pinnedApps: List<String> = emptyList(),
    val hiddenApps: Set<String> = emptySet(),
) {
    companion object {
        val DEFAULT_SECTIONS = listOf("glance", "favourites", "rooms", "music", "tiles", "dashboards", "apps")
        /** Sections that existed before hidden sections were saved; anything else is new. */
        private val ORIGINAL_SECTIONS = setOf("glance", "favourites", "tiles", "dashboards", "apps")
        val ALL_SECTIONS = DEFAULT_SECTIONS

        fun parse(json: String): LauncherConfig {
            val o = JSONObject(json)
            val saved = o.optJSONArray("sections").strings().filter { it in ALL_SECTIONS }
            // Sections added in later versions appear in their default place unless hidden on purpose.
            val hidden = if (o.has("sections_hidden")) o.optJSONArray("sections_hidden").strings().toSet()
                else ORIGINAL_SECTIONS - saved.toSet()
            val sections = saved.toMutableList()
            for ((i, id) in DEFAULT_SECTIONS.withIndex()) {
                if (id in sections || id in hidden) continue
                val before = DEFAULT_SECTIONS.take(i).lastOrNull { it in sections }
                sections.add(if (before == null) 0 else sections.indexOf(before) + 1, id)
            }
            return LauncherConfig(
                title = o.optString("title").ifBlank { null },
                roomArea = o.optString("room_area").ifBlank { null },
                theme = o.optString("theme").ifBlank { "classic" },
                wallpaper = o.optString("wallpaper").ifBlank { null },
                accent = o.optString("accent").ifBlank { null },
                cardSize = o.optString("card_size").ifBlank { "medium" },
                sections = if (o.has("sections")) sections else DEFAULT_SECTIONS,
                weatherEntity = o.optString("weather_entity").ifBlank { null },
                glance = tiles(o.optJSONArray("glance")),
                tiles = tiles(o.optJSONArray("tiles")),
                dashboards = o.optJSONArray("dashboards").objects().mapNotNull {
                    val path = it.optString("path")
                    if (path.isBlank()) null else DashboardLink(it.optString("name").ifBlank { path }, path)
                },
                musicPlayer = o.optString("music_player").trim().ifBlank { null },
                rooms = o.optJSONArray("rooms").objects().mapNotNull {
                    val n = it.optString("name").trim()
                    if (n.isBlank()) null else RoomCard(
                        n,
                        it.optString("area").trim().ifBlank { null },
                        it.optString("image").trim().ifBlank { null },
                        it.optString("dashboard").trim().ifBlank { null },
                    )
                },
                pinnedApps = o.optJSONArray("pinned_apps").strings(),
                hiddenApps = o.optJSONArray("hidden_apps").strings().toSet(),
            )
        }

        private fun tiles(a: JSONArray?): List<HaTile> = a.objects().mapNotNull {
            val entity = it.optString("entity")
            if (entity.isBlank()) null
            else HaTile(entity, it.optString("name").ifBlank { null }, it.optString("icon").ifBlank { null })
        }

        internal fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        internal fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }
    }
}

object LauncherConfigStore {
    private const val TAG = "LauncherConfig"
    private val _config = MutableStateFlow(LauncherConfig())
    val config: StateFlow<LauncherConfig> = _config

    /** Loads the last saved config (call after [Prefs.init]). */
    fun load() {
        val saved = Prefs.launcherConfigJson
        if (saved.isNotBlank()) runCatching { _config.value = LauncherConfig.parse(saved) }
    }

    /** Applies and saves a new config. Returns false if the JSON is invalid. */
    fun update(json: String): Boolean = try {
        _config.value = LauncherConfig.parse(json)
        Prefs.launcherConfigJson = json
        true
    } catch (e: Exception) {
        Log.w(TAG, "Invalid launcher config", e)
        false
    }

    /**
     * Saves a config made on this TV or in the admin page and tells the links: MQTT keeps a retained
     * copy (or it would overwrite this on reconnect) and ESPHome re-lists the dashboard select.
     */
    fun saveAndSync(json: String): Boolean {
        val oldDashboards = _config.value.dashboards
        if (!update(json)) return false
        MqttBridge.current?.let {
            it.publish("${it.base}/launcher/config", json, retain = true)
            it.publishDiscovery()
        }
        // The ESPHome dashboard select lists dashboards; HA only re-reads entities on reconnect.
        if (_config.value.dashboards != oldDashboards) EspHomeServer.current?.refreshEntities()
        return true
    }

    /** Edits the raw JSON (keeping fields this version doesn't know) and saves it. */
    @Synchronized
    fun edit(block: (JSONObject) -> Unit): Boolean {
        val o = runCatching { JSONObject(Prefs.launcherConfigJson.ifBlank { "{}" }) }.getOrElse { JSONObject() }
        block(o)
        return saveAndSync(o.toString())
    }

    private fun JSONObject.list(key: String): MutableList<String> {
        val a = optJSONArray(key) ?: return mutableListOf()
        return (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }.toMutableList()
    }

    // ---- app edits made on the TV ----

    fun toggleFavourite(pkg: String) = edit { o ->
        val pinned = o.list("pinned_apps")
        val hidden = o.list("hidden_apps")
        if (pkg in pinned) pinned.remove(pkg) else { pinned.add(pkg); hidden.remove(pkg) }
        o.put("pinned_apps", JSONArray(pinned)).put("hidden_apps", JSONArray(hidden))
    }

    fun moveFavourite(pkg: String, delta: Int) = edit { o ->
        val pinned = o.list("pinned_apps")
        val i = pinned.indexOf(pkg)
        val j = i + delta
        if (i >= 0 && j in pinned.indices) {
            pinned.removeAt(i)
            pinned.add(j, pkg)
            o.put("pinned_apps", JSONArray(pinned))
        }
    }

    fun setHidden(pkg: String, hidden: Boolean) = edit { o ->
        val h = o.list("hidden_apps")
        val pinned = o.list("pinned_apps")
        if (hidden) { if (pkg !in h) h.add(pkg); pinned.remove(pkg) } else h.remove(pkg)
        o.put("hidden_apps", JSONArray(h)).put("pinned_apps", JSONArray(pinned))
    }
}
