@file:OptIn(ExperimentalTvMaterial3Api::class, ExperimentalLayoutApi::class)

package uk.co.tsasystems.tvhub.launcher

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import uk.co.tsasystems.tvhub.ha.EntityState
import kotlin.math.roundToInt

/** Calls an HA service: domain, service, data (entity_id is added automatically). */
typealias ServiceCall = (domain: String, service: String, data: JSONObject) -> Unit

private val Panel = Color(0xF0121A2B)
private val Chip = Color(0x26FFFFFF)
private val ChipFocused = Color(0x59FFFFFF)
private val ChipActive = Color(0xFF2B6CB0)

/**
 * Opened by holding OK on a tile. Shows controls that fit the entity:
 * lights (brightness, white temperature, colours, effects), climate (target temperature, modes,
 * presets), media players, covers and fans. Everything else gets on/off.
 */
@Composable
fun TileDetailDialog(
    name: String,
    icon: String,
    entityId: String,
    state: EntityState?,
    onCall: ServiceCall,
    onDismiss: () -> Unit,
) {
    val domain = entityId.substringBefore('.')
    val call: ServiceCall = { d, s, data -> onCall(d, s, JSONObject(data.toString()).put("entity_id", entityId)) }
    val firstFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(100)
        runCatching { firstFocus.requestFocus() }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color(0x99000000)), contentAlignment = Alignment.Center) {
            Column(
                Modifier
                    .widthIn(min = 520.dp, max = 860.dp)
                    .background(Panel, RoundedCornerShape(24.dp))
                    .padding(28.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(icon, fontSize = 34.sp)
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(name, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
                        Text(summary(domain, state), fontSize = 16.sp, color = Color.White.copy(alpha = 0.7f))
                    }
                }

                when (domain) {
                    "light" -> LightControls(state, call, firstFocus)
                    "climate" -> ClimateControls(state, call, firstFocus)
                    "media_player" -> MediaControls(state, call, firstFocus)
                    "cover" -> CoverControls(call, firstFocus)
                    "fan" -> FanControls(state, call, firstFocus)
                    else -> DetailSection("Power") {
                        ChipButton("Toggle", Modifier.focusRequester(firstFocus)) {
                            onCall("homeassistant", "toggle", JSONObject().put("entity_id", entityId))
                        }
                        ChipButton("On") { onCall("homeassistant", "turn_on", JSONObject().put("entity_id", entityId)) }
                        ChipButton("Off") { onCall("homeassistant", "turn_off", JSONObject().put("entity_id", entityId)) }
                    }
                }

                Text(
                    "Back to close",
                    fontSize = 13.sp,
                    color = Color.White.copy(alpha = 0.45f),
                    modifier = Modifier.align(Alignment.End),
                )
            }
        }
    }
}

// ------------------------------------------------------------------ lights

@Composable
private fun LightControls(state: EntityState?, call: ServiceCall, firstFocus: FocusRequester) {
    val attrs = state?.attributes ?: JSONObject()
    val on = state?.state == "on"
    val modes = attrs.optJSONArray("supported_color_modes").strings()
    val dimmable = modes.any { it != "onoff" } || modes.isEmpty()
    val hasTemp = "color_temp" in modes
    val hasColour = modes.any { it in setOf("hs", "rgb", "rgbw", "rgbww", "xy") }
    val effects = attrs.optJSONArray("effect_list").strings()
    val brightnessPct = (attrs.optInt("brightness", 0) * 100 / 255.0).roundToInt()

    DetailSection("Power") {
        ChipButton(if (on) "Turn off" else "Turn on", Modifier.focusRequester(firstFocus), active = on) {
            call("light", if (on) "turn_off" else "turn_on", JSONObject())
        }
    }

    if (dimmable) DetailSection("Brightness${if (on) " · $brightnessPct%" else ""}") {
        ChipButton("−") { call("light", "turn_on", JSONObject().put("brightness_step_pct", -10)) }
        ChipButton("+") { call("light", "turn_on", JSONObject().put("brightness_step_pct", 10)) }
        for (pct in listOf(10, 25, 50, 75, 100)) {
            ChipButton("$pct%", active = on && kotlin.math.abs(brightnessPct - pct) <= 3) {
                call("light", "turn_on", JSONObject().put("brightness_pct", pct))
            }
        }
    }

    if (hasTemp) {
        val min = attrs.optInt("min_color_temp_kelvin", 2000)
        val max = attrs.optInt("max_color_temp_kelvin", 6500)
        DetailSection("White") {
            for ((label, k) in listOf("Candle" to 2200, "Warm" to 2700, "Soft" to 3500, "Neutral" to 4000, "Daylight" to 5500, "Cool" to 6500)) {
                if (k < min - 200 || k > max + 200) continue
                ChipButton(label) {
                    call("light", "turn_on", JSONObject().put("color_temp_kelvin", k.coerceIn(min, max)))
                }
            }
        }
    }

    if (hasColour) DetailSection("Colour") {
        for ((label, hue) in listOf(
            "Red" to 0, "Orange" to 25, "Amber" to 40, "Yellow" to 55, "Green" to 120,
            "Cyan" to 180, "Blue" to 225, "Purple" to 275, "Pink" to 320,
        )) {
            ColourChip(label, Color.hsv(hue.toFloat(), 0.85f, 1f)) {
                call("light", "turn_on", JSONObject().put("hs_color", JSONArray(listOf(hue, 100))))
            }
        }
    }

    if (effects.isNotEmpty()) DetailSection("Effects") {
        val current = attrs.optString("effect")
        for (fx in effects.take(16)) {
            ChipButton(fx, active = fx == current) { call("light", "turn_on", JSONObject().put("effect", fx)) }
        }
    }
}

// ------------------------------------------------------------------ climate

@Composable
private fun ClimateControls(state: EntityState?, call: ServiceCall, firstFocus: FocusRequester) {
    val attrs = state?.attributes ?: JSONObject()
    val target = attrs.optDouble("temperature", Double.NaN)
    val step = attrs.optDouble("target_temp_step", 0.5).takeIf { it > 0 } ?: 0.5
    val min = attrs.optDouble("min_temp", 5.0)
    val max = attrs.optDouble("max_temp", 30.0)
    val hvacModes = attrs.optJSONArray("hvac_modes").strings()
    val presets = attrs.optJSONArray("preset_modes").strings()
    val base = if (target.isNaN()) 20.0 else target

    fun setTemp(t: Double) = call("climate", "set_temperature", JSONObject().put("temperature", t.coerceIn(min, max)))

    DetailSection("Target ${if (target.isNaN()) "–" else "${fmt(target)}°"}") {
        ChipButton("−", Modifier.focusRequester(firstFocus)) { setTemp(base - step) }
        ChipButton("+") { setTemp(base + step) }
        for (t in listOf(16.0, 18.0, 19.0, 20.0, 21.0, 22.0)) {
            if (t < min || t > max) continue
            ChipButton("${fmt(t)}°", active = t == target) { setTemp(t) }
        }
    }
    if (hvacModes.isNotEmpty()) DetailSection("Mode") {
        for (m in hvacModes) {
            ChipButton(pretty(m), active = m == state?.state) {
                call("climate", "set_hvac_mode", JSONObject().put("hvac_mode", m))
            }
        }
    }
    if (presets.isNotEmpty()) DetailSection("Preset") {
        val current = attrs.optString("preset_mode")
        for (p in presets) {
            ChipButton(pretty(p), active = p == current) {
                call("climate", "set_preset_mode", JSONObject().put("preset_mode", p))
            }
        }
    }
}

// ------------------------------------------------------------------ media, cover, fan

@Composable
private fun MediaControls(state: EntityState?, call: ServiceCall, firstFocus: FocusRequester) {
    val playing = state?.state == "playing"
    DetailSection("Playback") {
        ChipButton(if (playing) "Pause" else "Play", Modifier.focusRequester(firstFocus), active = playing) {
            call("media_player", "media_play_pause", JSONObject())
        }
        ChipButton("Previous") { call("media_player", "media_previous_track", JSONObject()) }
        ChipButton("Next") { call("media_player", "media_next_track", JSONObject()) }
    }
    DetailSection("Volume") {
        ChipButton("−") { call("media_player", "volume_down", JSONObject()) }
        ChipButton("+") { call("media_player", "volume_up", JSONObject()) }
        ChipButton("Mute") {
            val muted = state?.attributes?.optBoolean("is_volume_muted", false) ?: false
            call("media_player", "volume_mute", JSONObject().put("is_volume_muted", !muted))
        }
    }
    DetailSection("Power") {
        ChipButton("On") { call("media_player", "turn_on", JSONObject()) }
        ChipButton("Off") { call("media_player", "turn_off", JSONObject()) }
    }
}

@Composable
private fun CoverControls(call: ServiceCall, firstFocus: FocusRequester) {
    DetailSection("Position") {
        ChipButton("Open", Modifier.focusRequester(firstFocus)) { call("cover", "open_cover", JSONObject()) }
        ChipButton("Stop") { call("cover", "stop_cover", JSONObject()) }
        ChipButton("Close") { call("cover", "close_cover", JSONObject()) }
    }
}

@Composable
private fun FanControls(state: EntityState?, call: ServiceCall, firstFocus: FocusRequester) {
    val on = state?.state == "on"
    DetailSection("Power") {
        ChipButton(if (on) "Turn off" else "Turn on", Modifier.focusRequester(firstFocus), active = on) {
            call("fan", if (on) "turn_off" else "turn_on", JSONObject())
        }
    }
    DetailSection("Speed") {
        for (pct in listOf(25, 50, 75, 100)) {
            ChipButton("$pct%") { call("fan", "set_percentage", JSONObject().put("percentage", pct)) }
        }
    }
}

// ------------------------------------------------------------------ building blocks

@Composable
internal fun DetailSection(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Color.White.copy(alpha = 0.75f))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            content()
        }
    }
}

@Composable
internal fun ChipButton(label: String, modifier: Modifier = Modifier, active: Boolean = false, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(46.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(23.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) ChipActive else Chip,
            contentColor = Color.White,
            focusedContainerColor = if (active) ChipActive else ChipFocused,
            focusedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.1f),
    ) {
        Box(Modifier.padding(horizontal = 20.dp).fillMaxHeightCompat(), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun ColourChip(label: String, colour: Color, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = Modifier.height(46.dp),
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(23.dp)),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Chip,
            contentColor = Color.White,
            focusedContainerColor = ChipFocused,
            focusedContentColor = Color.White,
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.1f),
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp).fillMaxHeightCompat(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(18.dp).background(colour, CircleShape))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 16.sp)
        }
    }
}

private fun Modifier.fillMaxHeightCompat(): Modifier = this.then(Modifier.height(46.dp))

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

private fun fmt(t: Double): String = if (t % 1.0 == 0.0) t.toInt().toString() else "%.1f".format(t)

private fun pretty(s: String): String = s.replace('_', ' ').replaceFirstChar { it.uppercase() }

private fun summary(domain: String, state: EntityState?): String {
    if (state == null) return "Loading…"
    val a = state.attributes
    return when (domain) {
        "light" -> if (state.state == "on") {
            val b = a.optInt("brightness", -1)
            if (b >= 0) "On · ${(b * 100 / 255.0).roundToInt()}%" else "On"
        } else pretty(state.state)
        "climate" -> {
            val cur = a.optDouble("current_temperature", Double.NaN)
            listOfNotNull(
                if (cur.isNaN()) null else "Now ${fmt(cur)}°",
                pretty(state.state),
                a.optString("hvac_action").takeIf { it.isNotBlank() }?.let { pretty(it) },
            ).joinToString(" · ")
        }
        "media_player" -> listOfNotNull(
            pretty(state.state),
            a.optString("media_title").takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        else -> pretty(state.state)
    }
}
