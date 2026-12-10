package uk.co.tsasystems.tvhub.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

data class HaTile(val entity: String, val name: String?, val icon: String?)
data class DashboardLink(val name: String, val path: String)

/**
 * Home screen layout. Sent from Home Assistant as JSON (retained MQTT message, a `launcher_config`
 * command, or a URL), so every TV's home screen is managed from HA.
 *
 * ```json
 * {
 *   "title": "Living Room",
 *   "weather_entity": "weather.home",
 *   "tiles": [{"entity": "light.living_room_cob_strip_light", "name": "COB", "icon": "💡"}],
 *   "dashboards": [{"name": "Living room", "path": "/lovelace/living-room"}],
 *   "pinned_apps": ["com.google.android.youtube.tv", "com.netflix.ninja"],
 *   "hidden_apps": ["com.android.vending"]
 * }
 * ```
 */
data class LauncherConfig(
    val title: String? = null,
    val weatherEntity: String? = null,
    val tiles: List<HaTile> = emptyList(),
    val dashboards: List<DashboardLink> = emptyList(),
    val pinnedApps: List<String> = emptyList(),
    val hiddenApps: Set<String> = emptySet(),
) {
    companion object {
        fun parse(json: String): LauncherConfig {
            val o = JSONObject(json)
            return LauncherConfig(
                title = o.optString("title").ifBlank { null },
                weatherEntity = o.optString("weather_entity").ifBlank { null },
                tiles = o.optJSONArray("tiles").objects().mapNotNull {
                    val entity = it.optString("entity")
                    if (entity.isBlank()) null
                    else HaTile(entity, it.optString("name").ifBlank { null }, it.optString("icon").ifBlank { null })
                },
                dashboards = o.optJSONArray("dashboards").objects().mapNotNull {
                    val path = it.optString("path")
                    if (path.isBlank()) null else DashboardLink(it.optString("name").ifBlank { path }, path)
                },
                pinnedApps = o.optJSONArray("pinned_apps").strings(),
                hiddenApps = o.optJSONArray("hidden_apps").strings().toSet(),
            )
        }

        private fun JSONArray?.objects(): List<JSONObject> =
            if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun JSONArray?.strings(): List<String> =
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
}
