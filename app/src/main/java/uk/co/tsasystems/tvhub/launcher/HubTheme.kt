package uk.co.tsasystems.tvhub.launcher

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Calendar

/** A soft colour glow painted behind the content (x, y as fractions of the screen). */
data class Glow(val color: Color, val x: Float, val y: Float, val radius: Float)

data class HubTheme(
    val id: String,
    val name: String,
    val background: List<Color>,
    val glows: List<Glow> = emptyList(),
    val card: Color,
    val cardFocused: Color,
    val cardOn: Color,
    val border: Color? = null,
    val text: Color = Color.White,
    val muted: Color = Color.White.copy(alpha = 0.68f),
    val accent: Color,
    val radius: Dp = 14.dp,
    /** Frosted cards over a blurred wallpaper. */
    val glass: Boolean = false,
    val snow: Boolean = false,
    /** Scrim over a wallpaper so text stays readable. */
    val wallpaperScrim: Float = 0.45f,
) {
    fun withAccent(hex: String?): HubTheme {
        val c = parseColor(hex) ?: return this
        return copy(accent = c, cardOn = c.copy(alpha = if (glass) 0.55f else 0.9f))
    }

    companion object {
        val DUSK = HubTheme(
            id = "dusk", name = "Dusk",
            background = listOf(Color(0xFF162840), Color(0xFF090F1B)),
            card = Color(0xED192639), cardFocused = Color(0xFF304767), cardOn = Color(0xF12B4155),
            border = Color(0x20FFFFFF), accent = Color(0xFFBADFFF), radius = 13.dp,
        )
        val CLASSIC = HubTheme(
            id = "classic", name = "Classic",
            background = listOf(Color(0xFF0B1424), Color(0xFF060A12)),
            card = Color(0x26FFFFFF), cardFocused = Color(0x4DFFFFFF), cardOn = Color(0xFF2B6CB0),
            accent = Color(0xFF5AC8FA),
        )

        val GLASS = HubTheme(
            id = "glass", name = "Glass",
            background = listOf(Color(0xFF2B3A55), Color(0xFF151B2B)),
            glows = listOf(Glow(Color(0x665B8CFF), 0.15f, 0.2f, 0.55f), Glow(Color(0x55FF8FB1), 0.85f, 0.85f, 0.5f)),
            card = Color(0x29FFFFFF), cardFocused = Color(0x52FFFFFF), cardOn = Color(0x99FFFFFF),
            border = Color(0x40FFFFFF), accent = Color(0xFFFFFFFF), radius = 22.dp, glass = true,
            wallpaperScrim = 0.25f,
        )

        val AURORA = HubTheme(
            id = "aurora", name = "Aurora",
            background = listOf(Color(0xFF050B1A), Color(0xFF0A1630), Color(0xFF02040A)),
            glows = listOf(
                Glow(Color(0x7034D399), 0.2f, 0.15f, 0.6f),
                Glow(Color(0x608B5CF6), 0.75f, 0.1f, 0.55f),
                Glow(Color(0x4022D3EE), 0.55f, 0.95f, 0.6f),
            ),
            card = Color(0x1FFFFFFF), cardFocused = Color(0x40FFFFFF), cardOn = Color(0xCC10B981),
            border = Color(0x26FFFFFF), accent = Color(0xFF6EE7B7), radius = 18.dp,
        )

        val MINIMAL = HubTheme(
            id = "minimal", name = "Minimal black",
            background = listOf(Color.Black, Color.Black),
            card = Color(0xFF0E0E0E), cardFocused = Color(0xFF1C1C1C), cardOn = Color(0xFFF5F5F5),
            border = Color(0xFF2A2A2A), accent = Color.White, radius = 8.dp,
            muted = Color(0xFF9A9A9A),
        )

        private val CHRISTMAS = HubTheme(
            id = "seasonal", name = "Seasonal · Christmas",
            background = listOf(Color(0xFF0E2A1F), Color(0xFF0A1A14), Color(0xFF1C0A0C)),
            glows = listOf(Glow(Color(0x55E11D48), 0.85f, 0.1f, 0.5f), Glow(Color(0x44FBBF24), 0.15f, 0.9f, 0.5f)),
            card = Color(0x24FFFFFF), cardFocused = Color(0x45FFFFFF), cardOn = Color(0xCCB91C1C),
            border = Color(0x33FDE68A), accent = Color(0xFFFCD34D), radius = 16.dp, snow = true,
        )

        private val HALLOWEEN = HubTheme(
            id = "seasonal", name = "Seasonal · Halloween",
            background = listOf(Color(0xFF1A0B2E), Color(0xFF0B0612)),
            glows = listOf(Glow(Color(0x66F97316), 0.8f, 0.85f, 0.55f), Glow(Color(0x447C3AED), 0.2f, 0.15f, 0.5f)),
            card = Color(0x24FFFFFF), cardFocused = Color(0x45FFFFFF), cardOn = Color(0xCCEA580C),
            border = Color(0x33F97316), accent = Color(0xFFFB923C), radius = 16.dp,
        )

        /** Seasonal picks a look by date and falls back to Aurora. */
        private fun seasonal(): HubTheme {
            val c = Calendar.getInstance()
            val month = c.get(Calendar.MONTH)
            val day = c.get(Calendar.DAY_OF_MONTH)
            return when {
                month == Calendar.DECEMBER || (month == Calendar.JANUARY && day <= 6) -> CHRISTMAS
                month == Calendar.OCTOBER && day >= 15 -> HALLOWEEN
                else -> AURORA.copy(id = "seasonal", name = "Seasonal")
            }
        }

        val ALL_IDS = listOf("dusk", "classic", "glass", "aurora", "minimal", "seasonal")

        fun byId(id: String?): HubTheme = when (id) {
            "dusk" -> DUSK
            "glass" -> GLASS
            "aurora" -> AURORA
            "minimal" -> MINIMAL
            "seasonal" -> seasonal()
            else -> CLASSIC
        }

        fun parseColor(hex: String?): Color? {
            val h = hex?.trim()?.removePrefix("#") ?: return null
            val v = h.toLongOrNull(16) ?: return null
            return when (h.length) {
                6 -> Color(0xFF000000 or v)
                8 -> Color(v)
                else -> null
            }
        }
    }
}
