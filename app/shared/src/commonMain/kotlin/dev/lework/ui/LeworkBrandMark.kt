package dev.lework.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

@Composable
fun LeworkBrandMark(
    size: Dp = 52.dp,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        drawLeworkBrandBadge()
    }
}

@Composable
fun rememberLeworkBrandPainter(): Painter = remember {
    object : Painter() {
        override val intrinsicSize: Size = Size(256f, 256f)

        override fun DrawScope.onDraw() {
            drawLeworkBrandBadge()
        }
    }
}

// Keep the 128-unit coordinates of assets/brand/lework-logo*.svg. Parse once, not on every draw.
private fun brandPath(data: String) = PathParser().parsePathString(data).toPath()

private val tile = brandPath("M38 0H90C117 0 128 11 128 38V90C128 117 117 128 90 128H38C11 128 0 117 0 90V38C0 11 11 0 38 0Z")
private val contour = brandPath(
    "M20 30.5A9.5 9.5 0 0 1 39 30.5V74C39 79.3 42.05 82.75 47.25 82.75C52.35 82.75 55.15 78.95 55.85 72.2" +
        "L57.1 60.2C58.33 48.4 75.25 48.96 75.25 61.15V73.5C75.25 79.35 78.2 82.75 83.2 82.75" +
        "C88.35 82.75 91.1 78.8 91.75 72.55L93.7 53.8C94.98 41.46 113.68 43.41 112.4 55.75L110.23 76.65" +
        "C108.64 91.95 98.43 101.75 83.35 101.75C75.8 101.75 69.55 98.44 64.95 91.75" +
        "C60.08 98.12 53.85 101.75 46.35 101.75C30.85 101.75 20 90.04 20 74Z",
)
private val stem = brandPath("M0 8H63L56.45 68.5C55 84.7 40.25 96.6 19 90.25L10 85Z")
private val turn = brandPath("M64.95 91.75C71.25 84.5 75.25 76.8 75.25 65.5H77V34H122V112H64.95Z")
private val contour16 = brandPath(
    "M20 30A10 10 0 0 1 40 30V73C40 85 55 85 56 73L57 60C57.95 47.5 76 48 76 60.5V73C76 85 91 85 92 73" +
        "L94 53C95.25 40.5 114 42 112.75 55L110.5 77C109 92 98 101 83 101C75 101 69 97 65 88" +
        "C60 97 54 101 46 101C30.5 101 20 90 20 74Z",
)
private val contour32 = brandPath(
    "M20 30A9.5 9.5 0 0 1 39 30V74C39 86 55 86 56 74L57 60C57.86 47.96 75 48.64 75 60.5V74" +
        "C75 85.75 90.75 86.2 92 74L94 53C95.2 40.5 113.85 42.5 112.6 55L110.3 77" +
        "C108.7 92.5 98 102 83 102C75.5 102 69 98.2 65 90C60 98.2 54.5 102 46 102C31 102 20 90 20 74Z",
)

private val pine = Brush.linearGradient(
    0f to Color(0xFF123D32), 0.6f to Color(0xFF0A2D26), 1f to Color(0xFF06231E),
    start = Offset(18f, 0f), end = Offset(102f, 128f),
)
private val face = Brush.linearGradient(
    0f to Color(0xFFB4FFD5), 0.5f to Color(0xFF94F8BD), 1f to Color(0xFF75EBA9),
    start = Offset(52f, 51f), end = Offset(64f, 102f),
)
private val stemFill = Brush.linearGradient(
    0f to Color(0xFFB2FFD1), 0.55f to Color(0xFF8BF6B7), 1f to Color(0xFF52CB89),
    start = Offset(25f, 22f), end = Offset(34f, 94f),
)
private val turnFill = Brush.linearGradient(
    0f to Color(0xFF50C688), 0.52f to Color(0xFF7CECAF), 1f to Color(0xFFA5FFCD),
    start = Offset(69f, 85f), end = Offset(102f, 66f),
)

internal fun DrawScope.drawLeworkBrandBadge() {
    val side = size.minDimension
    val scale = side / 128f
    withTransform({
        translate((size.width - side) / 2f, (size.height - side) / 2f)
        scale(scale, scale, pivot = Offset.Zero)
    }) {
        // Optical variants are selected by rendered pixels, including the desktop window icon.
        if (side <= 32f) {
            drawPath(tile, Color(0xFF092D25))
            if (side <= 16f) {
                drawPath(contour16, Color(0xFF9DFBC3))
            } else {
                drawPath(contour32, Color(0xFF99FCBF))
            }
        } else {
            drawPath(tile, pine)
            drawPath(contour, face)
            clipPath(contour) {
                drawPath(stem, stemFill)
                drawPath(turn, turnFill)
            }
        }
    }
}
