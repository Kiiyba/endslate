package com.kiiyba.editor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One small palette, used everywhere. Quiet greys, one accent, one colour per layer type. */
object Palette {
    val Bg = Color(0xFF0C0C0E)
    val Surface = Color(0xFF141417)
    val SurfaceHi = Color(0xFF1C1C21)
    val Line = Color(0xFF26262C)
    val RowAlt = Color(0xFF101013)
    val TextHi = Color(0xFFEDEDF1)
    val TextLo = Color(0xFF7D7D88)
    val Accent = Color(0xFF8EA6FF)
    val Video = Color(0xFF5876D6)
    val Text = Color(0xFFD7A143)
    val Audio = Color(0xFF3FA98C)
    val Adjust = Color(0xFF9B83D6)
    val Marker = Color(0xFFF2B33D)
    val Compound = Color(0xFF4F8FB8)
}

enum class Glyph { PLAY, PAUSE, ADD_VIDEO, ADD_TEXT, SPLIT, LAYER, EXPORT, TRASH, DUPLICATE, EYE, EYE_OFF, CLOSE, UNDO, REDO, NEW, GRID, MORE, MEDIA, MUSIC, SETTINGS, TRIM, COPY, PASTE, PLUS, ADJUST, STEP_BACK, STEP_FWD, RESET, LINK, UNLINK, SELECT_AFTER, SELECT_BEFORE, SELECT_ALL, DESELECT, RIPPLE_DELETE, GROUP, UNGROUP, MARKER, COMPOUND, DECOMPOSE }

/**
 * Hand-drawn line icons on a 24×24 grid. Drawing our own keeps the look consistent
 * (same stroke weight everywhere) and avoids pulling in a huge icon library.
 */
@Composable
fun GlyphIcon(g: Glyph, tint: Color = Palette.TextHi, size: Dp = 22.dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        val u = this.size.width / 24f
        val stroke = Stroke(width = 1.7f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun p(x: Float, y: Float) = Offset(x * u, y * u)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(tint, p(x1, y1), p(x2, y2), stroke.width, StrokeCap.Round)
        fun path(vararg pts: Pair<Float, Float>, close: Boolean = false, fill: Boolean = false) {
            val path = Path().apply {
                moveTo(pts[0].first * u, pts[0].second * u)
                pts.drop(1).forEach { lineTo(it.first * u, it.second * u) }
                if (close) close()
            }
            if (fill) drawPath(path, tint) else drawPath(path, tint, style = stroke)
        }
        fun rrect(x: Float, y: Float, w: Float, h: Float, r: Float) =
            drawRoundRect(tint, p(x, y), Size(w * u, h * u), CornerRadius(r * u), style = stroke)

        when (g) {
            Glyph.PLAY -> path(7f to 5f, 19f to 12f, 7f to 19f, close = true, fill = true)
            Glyph.PAUSE -> {
                drawRoundRect(tint, p(6.5f, 5f), Size(3.5f * u, 14f * u), CornerRadius(1f * u))
                drawRoundRect(tint, p(14f, 5f), Size(3.5f * u, 14f * u), CornerRadius(1f * u))
            }
            Glyph.ADD_VIDEO -> {
                rrect(3f, 6f, 13f, 12f, 2.5f)
                path(16f to 10.5f, 21f to 8f, 21f to 16f, 16f to 13.5f)
                line(9.5f, 9.5f, 9.5f, 14.5f); line(7f, 12f, 12f, 12f)
            }
            Glyph.ADD_TEXT -> {
                line(5f, 6f, 15f, 6f); line(10f, 6f, 10f, 18f)
                line(18f, 13f, 18f, 19f); line(15f, 16f, 21f, 16f)
            }
            Glyph.SPLIT -> {
                line(12f, 3.5f, 12f, 20.5f)
                rrect(3.5f, 8f, 6f, 8f, 1.5f); rrect(14.5f, 8f, 6f, 8f, 1.5f)
            }
            Glyph.LAYER -> {
                line(5f, 7f, 19f, 7f); line(5f, 12f, 19f, 12f); line(5f, 17f, 19f, 17f)
                drawCircle(tint, 2f * u, p(9f, 7f)); drawCircle(tint, 2f * u, p(15f, 12f)); drawCircle(tint, 2f * u, p(8f, 17f))
            }
            Glyph.EXPORT -> {
                line(12f, 4f, 12f, 15f); path(8f to 8f, 12f to 4f, 16f to 8f)
                path(5f to 13f, 5f to 19f, 19f to 19f, 19f to 13f)
            }
            Glyph.TRASH -> {
                line(4.5f, 7f, 19.5f, 7f); path(9f to 7f, 9.5f to 4.5f, 14.5f to 4.5f, 15f to 7f)
                path(6.5f to 7f, 7.5f to 19.5f, 16.5f to 19.5f, 17.5f to 7f)
            }
            Glyph.DUPLICATE -> { rrect(8f, 8f, 12f, 12f, 2f); path(16f to 5f, 16f to 4f, 4f to 4f, 4f to 16f, 5f to 16f) }
            Glyph.EYE, Glyph.EYE_OFF -> {
                path(2.5f to 12f, 7f to 6.5f, 12f to 5f, 17f to 6.5f, 21.5f to 12f, 17f to 17.5f, 12f to 19f, 7f to 17.5f, close = true)
                drawCircle(tint, 2.6f * u, p(12f, 12f), style = stroke)
                if (g == Glyph.EYE_OFF) line(4f, 20f, 20f, 4f)
            }
            Glyph.CLOSE -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            Glyph.UNDO, Glyph.REDO -> {
                // drawn as undo; redo is the mirror image
                fun mx(x: Float) = if (g == Glyph.UNDO) x else 24f - x
                path(mx(9f) to 6.5f, mx(4f) to 11.5f, mx(9f) to 16.5f)
                val curve = Path().apply {
                    moveTo(mx(4.5f) * u, 11.5f * u)
                    lineTo(mx(14f) * u, 11.5f * u)
                    cubicTo(mx(18f) * u, 11.5f * u, mx(20f) * u, 13.5f * u, mx(20f) * u, 18.5f * u)
                }
                drawPath(curve, tint, style = stroke)
            }
            Glyph.GRID -> {
                rrect(4f, 4f, 7f, 7f, 1.8f); rrect(13f, 4f, 7f, 7f, 1.8f)
                rrect(4f, 13f, 7f, 7f, 1.8f); rrect(13f, 13f, 7f, 7f, 1.8f)
            }
            Glyph.TRIM -> { // [ ]  trim brackets
                path(10f to 4.5f, 5.5f to 4.5f, 5.5f to 19.5f, 10f to 19.5f)
                path(14f to 4.5f, 18.5f to 4.5f, 18.5f to 19.5f, 14f to 19.5f)
            }
            Glyph.PLUS -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
            Glyph.ADJUST -> { // half-filled circle: "affects what's below"
                drawCircle(tint, radius = 7f * u, center = Offset(12f * u, 12f * u), style = stroke)
                drawArc(tint, 90f, 180f, true, topLeft = Offset(5f * u, 5f * u), size = Size(14f * u, 14f * u))
            }
            Glyph.LINK -> { // two chain links
                rrect(3.5f, 9f, 9f, 6f, 3f); rrect(11.5f, 9f, 9f, 6f, 3f)
            }
            Glyph.UNLINK -> {
                rrect(2.5f, 9f, 7.5f, 6f, 3f); rrect(14f, 9f, 7.5f, 6f, 3f)
                line(12f, 4f, 12f, 7f); line(12f, 17f, 12f, 20f)
            }
            Glyph.SELECT_AFTER -> { // |→ : from here on
                line(5f, 5f, 5f, 19f); line(8.5f, 12f, 19f, 12f); path(15f to 8f, 19f to 12f, 15f to 16f)
            }
            Glyph.SELECT_BEFORE -> { // ←| : up to here
                line(19f, 5f, 19f, 19f); line(5f, 12f, 15.5f, 12f); path(9f to 8f, 5f to 12f, 9f to 16f)
            }
            Glyph.SELECT_ALL -> { // dashed box
                rrect(4f, 5f, 16f, 14f, 2.5f); rrect(8f, 9f, 8f, 6f, 1.5f)
            }
            Glyph.DESELECT -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
            Glyph.RIPPLE_DELETE -> { // bin with a "close the gap" arrow
                rrect(7f, 7.5f, 10f, 12f, 2f); line(5f, 7.5f, 19f, 7.5f); line(10f, 5f, 14f, 5f)
                path(3f to 16.5f, 1.5f to 18f, 3f to 19.5f)
            }
            Glyph.GROUP -> { // two boxes inside a bracket
                rrect(3.5f, 4f, 17f, 16f, 3f); rrect(7f, 8f, 4.5f, 8f, 1f); rrect(12.5f, 8f, 4.5f, 8f, 1f)
            }
            Glyph.UNGROUP -> { rrect(3f, 8f, 7f, 8f, 1.5f); rrect(14f, 8f, 7f, 8f, 1.5f) }
            Glyph.MARKER -> { // a flag-shaped marker
                path(6f to 4f, 18f to 4f, 18f to 14f, 12f to 20f, 6f to 14f, close = true)
            }
            Glyph.COMPOUND -> { // stacked bars folding into one
                rrect(4f, 4f, 16f, 4f, 1.5f); rrect(4f, 10f, 16f, 4f, 1.5f); rrect(4f, 16f, 16f, 4f, 1.5f)
                line(2f, 6f, 2f, 18f)
            }
            Glyph.DECOMPOSE -> { // one bar opening into three
                rrect(3f, 10f, 6f, 4f, 1.5f); line(10f, 12f, 13f, 12f)
                rrect(14f, 4f, 7f, 4f, 1.5f); rrect(14f, 10f, 7f, 4f, 1.5f); rrect(14f, 16f, 7f, 4f, 1.5f)
            }
            Glyph.RESET -> { // ↺ an open circle with an arrowhead
                drawArc(tint, -60f, 300f, false, topLeft = Offset(5f * u, 5f * u), size = Size(14f * u, 14f * u), style = stroke)
                path(15f to 3.5f, 15.5f to 6.8f, 12f to 7.2f)
            }
            Glyph.STEP_BACK -> { path(17f to 6f, 9.5f to 12f, 17f to 18f, close = true, fill = true); line(7f, 6f, 7f, 18f) }
            Glyph.STEP_FWD -> { path(7f to 6f, 14.5f to 12f, 7f to 18f, close = true, fill = true); line(17f, 6f, 17f, 18f) }
            Glyph.COPY -> { rrect(8f, 8f, 12f, 12f, 2f); path(16f to 5f, 16f to 4f, 4f to 4f, 4f to 16f, 5f to 16f) }
            Glyph.PASTE -> { // clipboard
                rrect(5f, 5f, 14f, 16f, 2f)
                rrect(9f, 3f, 6f, 4f, 1.2f)
                line(8.5f, 12f, 15.5f, 12f); line(8.5f, 15.5f, 13f, 15.5f)
            }
            Glyph.SETTINGS -> { // sliders
                line(4f, 7f, 20f, 7f); line(4f, 17f, 20f, 17f)
                drawCircle(tint, 2.4f * u, p(9f, 7f)); drawCircle(tint, 2.4f * u, p(15f, 17f))
            }
            Glyph.MEDIA -> { // a stack of clips
                rrect(3.5f, 7f, 14f, 12f, 2f)
                path(7f to 4.5f, 18f to 4.5f, 20.5f to 4.5f, 20.5f to 15.5f)
                path(10f to 10f, 14.5f to 13f, 10f to 16f, close = true)
            }
            Glyph.MUSIC -> {
                line(9f, 17f, 9f, 5f); line(9f, 5f, 19f, 3.5f); line(19f, 3.5f, 19f, 15.5f)
                drawCircle(tint, 2.6f * u, p(6.5f, 17.5f), style = stroke); drawCircle(tint, 2.6f * u, p(16.5f, 16f), style = stroke)
            }
            Glyph.MORE -> {
                drawCircle(tint, 1.7f * u, p(6f, 12f)); drawCircle(tint, 1.7f * u, p(12f, 12f)); drawCircle(tint, 1.7f * u, p(18f, 12f))
            }
            Glyph.NEW -> {
                rrect(5f, 3f, 14f, 18f, 2.5f)
                line(12f, 9f, 12f, 15f); line(9f, 12f, 15f, 12f)
            }
        }
    }
}

fun formatTime(ms: Long): String {
    val tenths = (ms / 100).coerceAtLeast(0)
    val s = tenths / 10
    return "%d:%02d.%d".format(s / 60, s % 60, tenths % 10)
}

@Suppress("unused")
private fun DrawScope.noop() = Unit
