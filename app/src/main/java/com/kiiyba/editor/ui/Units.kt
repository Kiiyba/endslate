package com.kiiyba.editor.ui

import com.kiiyba.editor.Prop
import kotlin.math.roundToInt

/**
 * How a property is SHOWN and TYPED, separate from how it's stored.
 *
 * Positions and sizes are stored as fractions of the frame (so a layout survives a change
 * of frame size), but shown in pixels: position is the layer's centre, with 0,0 at the centre
 * of the frame, X to the right and Y up.
 */
class PropUnit(
    val toDisplay: (Float) -> Float,
    val fromDisplay: (Float) -> Float,
    private val decimals: Int,
    private val suffix: String,
) {
    fun format(stored: Float): String {
        val d = toDisplay(stored)
        if (d.isInfinite()) return "-∞$suffix" // silence, in decibels
        val n = if (decimals == 0) d.roundToInt().toString() else "%.${decimals}f".format(d)
        return n + suffix
    }

    /** Text to pre-fill when typing a value (no unit). */
    fun editText(stored: Float): String {
        val d = toDisplay(stored).let { if (it.isInfinite()) -60f else it }
        return if (decimals == 0) d.roundToInt().toString() else "%.${decimals}f".format(d)
    }
}

fun unitFor(p: Prop, canvasW: Int, canvasH: Int): PropUnit = when (p) {
    Prop.X -> PropUnit({ (it - 0.5f) * canvasW }, { it / canvasW + 0.5f }, 0, " px")
    Prop.Y -> PropUnit({ (0.5f - it) * canvasH }, { 0.5f - it / canvasH }, 0, " px") // up = positive
    Prop.SCALE -> PropUnit({ it }, { it.coerceAtLeast(0f) }, 2, "")
    Prop.ROTATION -> PropUnit({ it }, { it }, 1, "°")
    Prop.OPACITY -> PropUnit({ it * 100f }, { (it / 100f).coerceIn(0f, 1f) }, 0, "%")
    Prop.TEXT_SIZE -> PropUnit({ it * canvasW }, { (it / canvasW).coerceAtLeast(0f) }, 0, " px")
    Prop.EXPOSURE -> PropUnit({ it }, { it.coerceIn(-5f, 5f) }, 2, " EV")
    // shown as -100…+100 around "unchanged"
    Prop.CONTRAST, Prop.SATURATION -> PropUnit({ (it - 1f) * 100f }, { (1f + it / 100f).coerceIn(0f, 3f) }, 0, "")
    Prop.TEMPERATURE, Prop.TINT -> PropUnit({ it * 100f }, { (it / 100f).coerceIn(-1f, 1f) }, 0, "")
    // Decibels: 0 dB = as recorded, -6 dB ≈ half as loud, -∞ = silent.
    Prop.VOLUME -> PropUnit(
        { if (it <= 0f) Float.NEGATIVE_INFINITY else 20f * kotlin.math.log10(it) },
        { if (it <= -60f) 0f else Math.pow(10.0, it / 20.0).toFloat().coerceIn(0f, 1f) },
        1, " dB",
    )
}
