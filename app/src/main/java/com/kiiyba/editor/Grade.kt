package com.kiiyba.editor

import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/*
 * Maths shared by the preview and the export, so both agree on what an adjustment layer does.
 *
 * Colour is a 4×5 matrix (rows R, G, B, A; columns r, g, b, a, offset), in 0..1 units:
 *     out.r = m[0]*r + m[1]*g + m[2]*b + m[3]*a + m[4]   (and so on for g, b, a)
 * Any grade made of gains, mixes and offsets fits in one of these, and two of them combine
 * into one, which is why several stacked adjustment layers stay cheap.
 *
 * Movement is a "similarity" transform about the centre of the frame: scale, then rotate,
 * then shift (in pixels, y down, degrees clockwise). Two of these also combine into one.
 */

typealias ColourMatrix = FloatArray // 20 floats

val IDENTITY_COLOUR: ColourMatrix get() = floatArrayOf(
    1f, 0f, 0f, 0f, 0f,
    0f, 1f, 0f, 0f, 0f,
    0f, 0f, 1f, 0f, 0f,
    0f, 0f, 0f, 1f, 0f,
)

/** [a] after [b]: the result applies b first, then a. */
fun concat(a: ColourMatrix, b: ColourMatrix): ColourMatrix {
    val out = FloatArray(20)
    for (r in 0 until 4) {
        for (c in 0 until 4) {
            var s = 0f
            for (k in 0 until 4) s += a[r * 5 + k] * b[k * 5 + c]
            out[r * 5 + c] = s
        }
        var o = a[r * 5 + 4]
        for (k in 0 until 4) o += a[r * 5 + k] * b[k * 5 + 4]
        out[r * 5 + 4] = o
    }
    return out
}

fun lerp(a: ColourMatrix, b: ColourMatrix, f: Float) = FloatArray(20) { a[it] + (b[it] - a[it]) * f }

private fun diag(r: Float, g: Float, b: Float, offset: Float = 0f) = floatArrayOf(
    r, 0f, 0f, 0f, offset,
    0f, g, 0f, 0f, offset,
    0f, 0f, b, 0f, offset,
    0f, 0f, 0f, 1f, 0f,
)

/**
 * The grade of one adjustment layer at local time [lt], at full strength.
 * Order: exposure → white balance → saturation → contrast (like a simple Resolve node).
 */
fun gradeMatrix(l: Layer, lt: Long): ColourMatrix = gradeMatrix(
    l.value(Prop.EXPOSURE, lt), l.value(Prop.CONTRAST, lt), l.value(Prop.SATURATION, lt),
    l.value(Prop.TEMPERATURE, lt), l.value(Prop.TINT, lt),
)

fun gradeMatrix(exposure: Float, contrast: Float, saturation: Float, temperature: Float, tint: Float): ColourMatrix {
    val gain = 2f.pow(exposure)
    val exp = diag(gain, gain, gain)
    // warm = more red, less blue; magenta tint = less green
    val wb = diag(1f + 0.2f * temperature + 0.1f * tint, 1f - 0.2f * tint, 1f - 0.2f * temperature + 0.1f * tint)
    // saturation: mix between the grey (luma) version and the colour
    val lr = 0.2126f; val lg = 0.7152f; val lb = 0.0722f
    val s = saturation
    val sat = floatArrayOf(
        lr + (1 - lr) * s, lg - lg * s, lb - lb * s, 0f, 0f,
        lr - lr * s, lg + (1 - lg) * s, lb - lb * s, 0f, 0f,
        lr - lr * s, lg - lg * s, lb + (1 - lb) * s, 0f, 0f,
        0f, 0f, 0f, 1f, 0f,
    )
    // contrast pivots around mid grey
    val con = diag(contrast, contrast, contrast, 0.5f * (1f - contrast))
    return concat(con, concat(sat, concat(wb, exp)))
}

fun ColourMatrix.isIdentity(): Boolean {
    val id = IDENTITY_COLOUR
    return indices.all { kotlin.math.abs(this[it] - id[it]) < 1e-4f }
}

/** Android's ColorMatrix wants its offsets in 0..255 instead of 0..1. */
fun ColourMatrix.toAndroid255(): FloatArray = FloatArray(20) { if (it % 5 == 4) this[it] * 255f else this[it] }

/** Scale [s], then rotate [rot] degrees clockwise, then shift by ([tx], [ty]) px — about the frame centre. */
data class Xform(val tx: Float = 0f, val ty: Float = 0f, val s: Float = 1f, val rot: Float = 0f) {
    /** This, then [outer] on top of it. */
    fun then(outer: Xform): Xform {
        val r = Math.toRadians(outer.rot.toDouble())
        val c = cos(r).toFloat(); val sn = sin(r).toFloat()
        // y-down pixels: a positive angle turns clockwise on screen
        val x = (tx * c - ty * sn) * outer.s + outer.tx
        val y = (tx * sn + ty * c) * outer.s + outer.ty
        return Xform(x, y, s * outer.s, rot + outer.rot)
    }

    /** Where the point ([px], [py]) (pixels from the frame centre) ends up. */
    fun apply(px: Float, py: Float): Pair<Float, Float> {
        val r = Math.toRadians(rot.toDouble())
        val c = cos(r).toFloat(); val sn = sin(r).toFloat()
        return ((px * c - py * sn) * s + tx) to ((px * sn + py * c) * s + ty)
    }

    companion object { val NONE = Xform() }
}

/** A layer's own movement at local time [lt], for a [w]×[h] frame. */
fun Layer.xform(lt: Long, w: Float, h: Float) = Xform(
    (value(Prop.X, lt) - 0.5f) * w, (value(Prop.Y, lt) - 0.5f) * h, value(Prop.SCALE, lt), value(Prop.ROTATION, lt),
)

/** What the adjustment layers above a layer do to it at one moment. */
class Adjust(val move: Xform, val colour: ColourMatrix?)

/**
 * The adjustment layers above the layer [id] (rows are top first), at timeline time [t],
 * combined: the nearest one applies first, then the next one up, and so on.
 * Hidden or inactive adjustment layers do nothing. Opacity sets the strength of the colour.
 */
fun adjustmentsAbove(layers: List<Layer>, id: Long, t: Long, w: Float, h: Float): Adjust {
    val i = layers.indexOfFirst { it.id == id }
    if (i <= 0) return Adjust(Xform.NONE, null)
    var move = Xform.NONE
    var colour: ColourMatrix? = null
    for (k in i - 1 downTo 0) {
        val a = layers[k]
        if (a.kind != LayerKind.ADJUST || !a.visible || !a.activeAt(t)) continue
        val lt = a.local(t)
        move = move.then(a.xform(lt, w, h))
        val g = gradeMatrix(a, lt)
        if (!g.isIdentity()) {
            val m = lerp(IDENTITY_COLOUR, g, a.value(Prop.OPACITY, lt).coerceIn(0f, 1f))
            colour = if (colour == null) m else concat(m, colour)
        }
    }
    return Adjust(move, colour)
}

/** True if this edit needs the custom compositor to export (blends or adjustment layers). */
fun needsCompositor(layers: List<Layer>) =
    layers.any { it.visible && (it.kind == LayerKind.ADJUST || (it.kind != LayerKind.AUDIO && it.blend != Blend.NORMAL)) }
