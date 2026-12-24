package dev.lework

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.lework.ui.drawLeworkBrandBadge
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import org.jetbrains.skia.Data
import org.jetbrains.skia.svg.SVGDOM

class LeworkBrandMarkTest {
    @Test
    fun badgeMatchesBrandArtworkAtWindowAndPairingSizes() {
        assertMatchesSvg(16, "lework-logo-16.svg", 16)
        assertMatchesSvg(24, "lework-logo-32.svg", 32)
        assertMatchesSvg(32, "lework-logo-32.svg", 32)
        assertMatchesSvg(54, "lework-logo.svg", 1024)
        assertMatchesSvg(256, "lework-logo.svg", 1024)
    }

    private fun assertMatchesSvg(side: Int, fileName: String, svgSize: Int) {
        val actual = ImageBitmap(side, side)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(actual), Size(side.toFloat(), side.toFloat())) {
            drawLeworkBrandBadge()
        }

        val expected = ImageBitmap(side, side)
        val file = generateSequence(File(".").absoluteFile) { it.parentFile }
            .map { it.resolve("assets/brand/$fileName") }
            .first { it.isFile }
        Data.makeFromBytes(file.readBytes()).use { data ->
            SVGDOM(data).use { svg ->
                val canvas = Canvas(expected).nativeCanvas
                val scale = side.toFloat() / svgSize
                canvas.scale(scale, scale)
                svg.render(canvas)
            }
        }

        // Compose approximates SVG arcs with cubics, so allow subpixel differences at edges.
        val a = actual.toPixelMap()
        val b = expected.toPixelMap()
        var difference = 0.0
        for (y in 0 until side) {
            for (x in 0 until side) {
                val p = a[x, y]
                val q = b[x, y]
                difference += maxOf(abs(p.red - q.red), abs(p.green - q.green), abs(p.blue - q.blue), abs(p.alpha - q.alpha))
            }
        }
        val meanError = difference / (side * side)
        assertTrue(meanError < 0.005, "Badge deviates from $fileName at ${side}px (mean error $meanError)")
    }
}
