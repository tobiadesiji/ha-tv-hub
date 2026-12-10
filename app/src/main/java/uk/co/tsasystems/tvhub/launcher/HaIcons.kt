package uk.co.tsasystems.tvhub.launcher

import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.tv.material3.Text
import org.json.JSONObject
import uk.co.tsasystems.tvhub.R
import uk.co.tsasystems.tvhub.core.Prefs
import uk.co.tsasystems.tvhub.ha.EntityState
import uk.co.tsasystems.tvhub.ha.HaAuth

/**
 * Entity icons the way Home Assistant picks them: the tile's own icon, then the entity's icon
 * (set in Home Assistant), then Home Assistant's defaults for the domain, device class and state
 * (fetched from Home Assistant with frontend/get_icons and cached). Drawn with Material Design Icons,
 * the icon set Home Assistant uses; emoji icons still work.
 */
object HaIcons {
    private const val TAG = "HaIcons"
    private const val CACHE = "ha_icon_rules"
    private const val CACHE_AT = "ha_icon_rules_at"

    val font = FontFamily(Font(R.font.materialdesignicons))

    @Volatile private var codepoints: Map<String, Int>? = null
    @Volatile private var rules: JSONObject? = null

    /** Used until Home Assistant's own rules have been fetched once. */
    private val FALLBACK = mapOf(
        "light" to "lightbulb", "switch" to "toggle-switch-variant", "fan" to "fan", "climate" to "thermostat",
        "media_player" to "cast", "cover" to "window-shutter", "lock" to "lock", "scene" to "palette",
        "script" to "script-text", "camera" to "video", "weather" to "weather-partly-cloudy", "calendar" to "calendar",
        "person" to "account", "sensor" to "eye", "binary_sensor" to "radiobox-blank", "input_boolean" to "toggle-switch",
        "automation" to "robot", "vacuum" to "robot-vacuum", "alarm_control_panel" to "shield", "button" to "button-pointer",
        "humidifier" to "air-humidifier", "water_heater" to "water-boiler", "remote" to "remote", "siren" to "bullhorn",
        "valve" to "valve-open", "update" to "package-up", "lawn_mower" to "robot-mower", "number" to "ray-vertex",
        "select" to "format-list-bulleted", "input_select" to "format-list-bulleted", "input_number" to "ray-vertex",
        "device_tracker" to "account", "sun" to "white-balance-sunny", "zone" to "map-marker-radius",
    )

    private fun loadCodepoints(context: Context): Map<String, Int> {
        codepoints?.let { return it }
        val map = HashMap<String, Int>(8000)
        try {
            context.assets.open("mdi/mdi-map.txt").bufferedReader().useLines { lines ->
                for (line in lines) {
                    val sp = line.indexOf(' ')
                    if (sp > 0) map[line.substring(0, sp)] = line.substring(sp + 1).trim().toInt(16)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Icon map missing: ${e.message}")
        }
        codepoints = map
        return map
    }

    private fun loadRules(): JSONObject? {
        rules?.let { return it }
        val cached = Prefs.getRaw(CACHE)
        if (cached.isNotBlank()) rules = runCatching { JSONObject(cached) }.getOrNull()
        return rules
    }

    /** Fetches Home Assistant's default icon rules (daily). Blocking; call off the main thread. */
    fun refresh(force: Boolean = false) {
        if (Prefs.haToken.isBlank()) return
        val at = Prefs.getRaw(CACHE_AT).toLongOrNull() ?: 0L
        if (!force && rules != null && System.currentTimeMillis() - at < 24 * 3600_000L) return
        try {
            val res = HaAuth.wsAll(
                Prefs.haToken,
                listOf(JSONObject().put("type", "frontend/get_icons").put("category", "entity_component")),
            ).first() as? JSONObject
            val resources = res?.optJSONObject("resources") ?: return
            rules = resources
            Prefs.setInternal(CACHE, resources.toString())
            Prefs.setInternal(CACHE_AT, System.currentTimeMillis().toString())
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't fetch icon rules: ${e.message}")
        }
    }

    /** Returns "mdi:name" (or the tile's emoji) for an entity in its current state. */
    fun resolve(custom: String?, entityId: String, st: EntityState?): String {
        custom?.takeIf { it.isNotBlank() }?.let { return it }
        st?.attributes?.optString("icon")?.takeIf { it.startsWith("mdi:") }?.let { return it }
        val domain = entityId.substringBefore('.')
        val state = st?.state ?: ""
        val deviceClass = st?.attributes?.optString("device_class").orEmpty()
        val forDomain = loadRules()?.optJSONObject(domain)
        if (forDomain != null) {
            val rule = forDomain.optJSONObject(deviceClass.ifBlank { "_" }) ?: forDomain.optJSONObject("_")
            if (rule != null) {
                rule.optJSONObject("state")?.optString(state)?.takeIf { it.isNotBlank() }?.let { return it }
                rule.optJSONObject("range")?.let { range ->
                    val v = state.toDoubleOrNull()
                    if (v != null) {
                        var best: String? = null
                        var bestKey = Double.NEGATIVE_INFINITY
                        for (k in range.keys()) {
                            val kv = k.toDoubleOrNull() ?: continue
                            if (kv <= v && kv > bestKey) { bestKey = kv; best = range.optString(k) }
                        }
                        best?.let { return it }
                    }
                }
                rule.optString("default").takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        if (domain == "light" && state == "off") return "mdi:lightbulb-off"
        return "mdi:" + (FALLBACK[domain] ?: "home")
    }

    /** The glyph for an "mdi:" icon, or null if it isn't one we know. */
    fun glyph(context: Context, icon: String): String? {
        if (!icon.startsWith("mdi:")) return null
        val cp = loadCodepoints(context)[icon.removePrefix("mdi:")] ?: return null
        return String(Character.toChars(cp))
    }
}

/** Draws an icon string: Material Design Icons for "mdi:…", the text itself otherwise (emoji). */
@Composable
fun HaIcon(icon: String, size: TextUnit, color: Color = Color.Unspecified, modifier: Modifier = Modifier) {
    val glyph = HaIcons.glyph(LocalContext.current, icon)
    if (glyph != null) {
        Text(glyph, fontFamily = HaIcons.font, fontSize = size, color = color, modifier = modifier)
    } else if (icon.startsWith("mdi:")) {
        Text("•", fontSize = size, color = color, modifier = modifier)
    } else {
        Text(icon, fontSize = size, color = color, modifier = modifier)
    }
}
