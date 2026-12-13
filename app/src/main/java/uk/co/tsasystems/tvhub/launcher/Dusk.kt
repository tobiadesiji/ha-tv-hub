package uk.co.tsasystems.tvhub.launcher

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import kotlin.math.sin
import kotlin.random.Random

/** Static artwork for the TV. Rebuild the ridge paths only when the viewport changes. */
@Composable
internal fun Dusk() {
    Box(Modifier.fillMaxSize().drawWithCache {
        val w = size.width
        val h = size.height
        val sky = Brush.verticalGradient(
            0f to Color(0xFF23395F), .21f to Color(0xFF93829A), .37f to Color(0xFFFFBC8C),
            .6f to Color(0xFF354668), 1f to Color(0xFF091220),
        )
        val sun = Offset(.736f * w, .273f * h)
        val glow = Brush.radialGradient(listOf(Color(0xA8FFDB9C), Color(0x00FFA17A)), sun, .21f * w)
        val random = Random(480)
        val colours = listOf(0xFF886B79, 0xFF5A536F, 0xFF353C5C, 0xFF1B2B48, 0xFF101D33)
        val layers = colours.mapIndexed { i, color ->
            val path = Path()
            path.moveTo(0f, h)
            for (step in 0..320) {
                val x = step / 320f
                val phase = 2.4f * i
                val y = .345f + .041f * i + .042f * sin(12f * x + phase) +
                    .018f * sin(37f * x - phase) + .008f * sin(94f * x + phase) +
                    .005f * random.nextFloat() - .042f * x * x
                path.lineTo(x * w, y * h)
            }
            path.lineTo(w, h)
            path.close()
            path to Color(color)
        }
        val shade = Brush.horizontalGradient(0f to Color(0xF2081123), .44f to Color(0x93091020), .84f to Color.Transparent)
        val fade = Brush.verticalGradient(0f to Color(0xA0081020), .21f to Color.Transparent,
            .33f to Color(0x1C09101E), .55f to Color(0xE009101E), .82f to Color(0xFF090F1B))
        onDrawBehind {
            drawRect(sky)
            drawRect(glow)
            drawCircle(Color(0xFFFFEBBD), .042f * w, sun)
            layers.forEach { (path, colour) -> drawPath(path, colour) }
            drawRect(shade)
            drawRect(fade)
        }
    })
}
