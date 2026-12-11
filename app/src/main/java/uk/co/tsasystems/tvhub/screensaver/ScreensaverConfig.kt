package uk.co.tsasystems.tvhub.screensaver

import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.core.Prefs

/**
 * Screensaver settings, stored as JSON in the `screensaver_config` setting. The older
 * `screensaver_mode` / `screensaver_url` / `weather_entity` settings still apply as defaults.
 */
data class ScreensaverConfig(
    /** clock, photos, image, camera, web, dashboard, black */
    val mode: String,
    val url: String,
    val photos: List<String>,
    val photoSeconds: Int,
    val photoFit: String,
    val kenBurns: Boolean,
    val imageRefreshSeconds: Int,
    val cameraStream: String,
    /** large, minimal, corner */
    val clockStyle: String,
    val showDate: Boolean,
    val showWeather: Boolean,
    val showGlance: Boolean,
    /** Small clock and weather in a corner over photos, cameras and pages. */
    val overlayClock: Boolean,
    val overlayPosition: String,
    val dim: Int,
    /** Start after this many idle minutes (0 = leave it to the TV's own screensaver timer). */
    val idleMinutes: Int,
    val skipWhenPlaying: Boolean,
    /** Show what's playing: on this TV, or on a Home Assistant speaker. */
    val showMusic: Boolean = true,
    /** Media players to show; empty means any player that's playing music. */
    val musicPlayers: List<String> = emptyList(),
    /** Where the now-playing card goes: one of [POSITIONS]. */
    val musicPosition: String = "bottom_left",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("url", url)
        .put("photos", JSONArray(photos))
        .put("photo_seconds", photoSeconds)
        .put("photo_fit", photoFit)
        .put("ken_burns", kenBurns)
        .put("image_refresh_seconds", imageRefreshSeconds)
        .put("camera_stream", cameraStream)
        .put("clock_style", clockStyle)
        .put("show_date", showDate)
        .put("show_weather", showWeather)
        .put("show_glance", showGlance)
        .put("overlay_clock", overlayClock)
        .put("overlay_position", overlayPosition)
        .put("dim", dim)
        .put("idle_minutes", idleMinutes)
        .put("skip_when_playing", skipWhenPlaying)
        .put("show_music", showMusic)
        .put("music_players", JSONArray(musicPlayers))
        .put("music_position", musicPosition)
        .put("weather_entity", Prefs.weatherEntity)

    companion object {
        const val KEY = "screensaver_config"
        val MODES = listOf("clock", "photos", "image", "camera", "web", "dashboard", "black")
        val POSITIONS = linkedMapOf(
            "top_left" to "Top left", "top_center" to "Top centre", "top_right" to "Top right",
            "bottom_left" to "Bottom left", "bottom_center" to "Bottom centre", "bottom_right" to "Bottom right",
        )

        fun load(): ScreensaverConfig {
            val o = runCatching { JSONObject(Prefs.getRaw(KEY).ifBlank { "{}" }) }.getOrElse { JSONObject() }
            val legacyMode = when (Prefs.screensaverMode) {
                "url" -> "web"
                else -> Prefs.screensaverMode
            }
            val photos = o.optJSONArray("photos")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }
            return ScreensaverConfig(
                mode = o.optString("mode").ifBlank { legacyMode }.takeIf { it in MODES } ?: "clock",
                url = o.optString("url").ifBlank { Prefs.screensaverUrl },
                photos = photos ?: emptyList(),
                photoSeconds = o.optInt("photo_seconds", 20).coerceIn(5, 3600),
                photoFit = o.optString("photo_fit").ifBlank { "cover" },
                kenBurns = o.optBoolean("ken_burns", true),
                imageRefreshSeconds = o.optInt("image_refresh_seconds", 10).coerceIn(2, 3600),
                cameraStream = o.optString("camera_stream"),
                clockStyle = o.optString("clock_style").ifBlank { "large" },
                showDate = o.optBoolean("show_date", true),
                showWeather = o.optBoolean("show_weather", true),
                showGlance = o.optBoolean("show_glance", true),
                overlayClock = o.optBoolean("overlay_clock", true),
                overlayPosition = o.optString("overlay_position").ifBlank { "bottom_right" },
                dim = o.optInt("dim", 0).coerceIn(0, 85),
                idleMinutes = o.optInt("idle_minutes", 0).coerceIn(0, 240),
                skipWhenPlaying = o.optBoolean("skip_when_playing", true),
                showMusic = o.optBoolean("show_music", true),
                musicPosition = o.optString("music_position").takeIf { it in POSITIONS } ?: "bottom_left",
                musicPlayers = o.optJSONArray("music_players")?.let { a -> (0 until a.length()).map { a.optString(it).trim() }.filter { it.startsWith("media_player.") } } ?: emptyList(),
            )
        }

        /** Saves new settings (partial objects are merged into the current ones). */
        fun save(changes: JSONObject) {
            val merged = load().toJson()
            for (k in changes.keys()) merged.put(k, changes.get(k))
            merged.optString("weather_entity").let { if (it != Prefs.weatherEntity) Prefs.weatherEntity = it }
            merged.remove("weather_entity")
            Prefs.setInternal(KEY, merged.toString())
            // Keep the older settings in step for anything still reading them.
            Prefs.screensaverMode = merged.optString("mode")
            Prefs.screensaverUrl = merged.optString("url")
        }
    }
}
