package com.kiiyba.editor

import kotlin.math.abs

/**
 * Every editable number on a layer is a [Prop]. Each prop has a [Track]: a plain value,
 * or, once animated, a list of keyframes it interpolates between.
 *
 * Adding a new editable parameter later (skew, corner pin…) is just a new entry here,
 * and it's automatically keyframeable, saveable and undoable.
 */
enum class Prop(val key: String, val default: Float, val label: String) {
    X("x", 0.5f, "Position X"),        // centre, fraction of frame width
    Y("y", 0.5f, "Position Y"),        // centre, fraction of frame height
    SCALE("scale", 1f, "Scale"),
    ROTATION("rotation", 0f, "Rotation"), // degrees, clockwise
    OPACITY("opacity", 1f, "Opacity"),
    TEXT_SIZE("size", 0.08f, "Text size"), // fraction of frame width
    VOLUME("volume", 1f, "Volume"),        // 1 = as recorded, 0 = silent
    // colour (adjustment layers): see Grade.kt
    EXPOSURE("exposure", 0f, "Exposure"),     // stops: +1 = twice as bright
    CONTRAST("contrast", 1f, "Contrast"),     // 1 = unchanged
    SATURATION("saturation", 1f, "Saturation"), // 1 = unchanged, 0 = black and white
    TEMPERATURE("temp", 0f, "Temperature"),   // -1 cool (blue) … +1 warm (orange)
    TINT("tint", 0f, "Tint"),                 // -1 green … +1 magenta
}

/** The colour props, in panel order. */
val COLOUR_PROPS = listOf(Prop.EXPOSURE, Prop.CONTRAST, Prop.SATURATION, Prop.TEMPERATURE, Prop.TINT)

/** Which kinds of layer a property means something for. */
fun Prop.appliesTo(kind: LayerKind): Boolean = when (this) {
    Prop.VOLUME -> kind == LayerKind.AUDIO
    Prop.TEXT_SIZE -> kind == LayerKind.TEXT
    Prop.EXPOSURE, Prop.CONTRAST, Prop.SATURATION, Prop.TEMPERATURE, Prop.TINT -> kind == LayerKind.ADJUST
    else -> kind != LayerKind.AUDIO && kind != LayerKind.COMPOUND
}

/** How the value travels from this keyframe to the next. */
enum class Ease { SMOOTH, LINEAR, HOLD }

/** [t] is milliseconds from the start of the layer, so animation moves with the layer. */
data class Keyframe(val t: Long, val v: Float, val ease: Ease = Ease.SMOOTH)

data class Track(val base: Float, val keys: List<Keyframe> = emptyList()) {
    val animated: Boolean get() = keys.isNotEmpty()

    fun at(t: Long): Float {
        if (keys.isEmpty()) return base
        if (t <= keys.first().t) return keys.first().v
        if (t >= keys.last().t) return keys.last().v
        val i = keys.indexOfLast { it.t <= t }
        val a = keys[i]
        val b = keys[i + 1]
        val f = (t - a.t).toFloat() / (b.t - a.t)
        val e = when (a.ease) {
            Ease.LINEAR -> f
            Ease.HOLD -> 0f
            Ease.SMOOTH -> f * f * (3 - 2 * f) // gentle start and finish
        }
        return a.v + (b.v - a.v) * e
    }

    /** Index of a keyframe within [tol] ms of [t] (about one frame), or -1. */
    fun keyAt(t: Long, tol: Long = KEY_TOLERANCE_MS) = keys.indexOfFirst { abs(it.t - t) <= tol }
}

const val KEY_TOLERANCE_MS = 20L

fun Layer.track(p: Prop): Track = tracks[p] ?: Track(p.default)

/** Value of [p] at [localMs] (time since this layer started). */
fun Layer.value(p: Prop, localMs: Long): Float = track(p).at(localMs)

/** Converts a timeline time to this layer's own clock. */
fun Layer.local(timelineMs: Long): Long = (timelineMs - startMs).coerceIn(0, durationMs)

/**
 * Set [p] to [v] at [localMs]. Not animated: changes the plain value.
 * Animated: updates the keyframe there, or adds one (auto-key, like AE).
 */
fun Layer.withValue(p: Prop, v: Float, localMs: Long): Layer {
    val tr = track(p)
    val nt = if (!tr.animated) tr.copy(base = v) else {
        val keys = tr.keys.toMutableList()
        val i = tr.keyAt(localMs)
        if (i >= 0) keys[i] = keys[i].copy(v = v)
        else { keys += Keyframe(localMs, v); keys.sortBy { it.t } }
        tr.copy(keys = keys)
    }
    return copy(tracks = tracks + (p to nt))
}

/** The ◆ button: start animating / add a key here / remove the key here. */
fun Layer.toggleKey(p: Prop, localMs: Long): Layer {
    val tr = track(p)
    val nt = when {
        !tr.animated -> tr.copy(keys = listOf(Keyframe(localMs, tr.base)))
        tr.keyAt(localMs) >= 0 -> {
            val i = tr.keyAt(localMs)
            val keys = tr.keys.toMutableList().apply { removeAt(i) }
            // removing the last key stops animating, keeping the value it had
            if (keys.isEmpty()) Track(base = tr.keys[i].v) else tr.copy(keys = keys)
        }
        else -> tr.copy(keys = (tr.keys + Keyframe(localMs, tr.at(localMs))).sortedBy { it.t })
    }
    return copy(tracks = tracks + (p to nt))
}

fun Layer.setEase(p: Prop, localMs: Long, ease: Ease): Layer {
    val tr = track(p)
    val i = tr.keyAt(localMs)
    if (i < 0) return this
    val keys = tr.keys.toMutableList().apply { this[i] = this[i].copy(ease = ease) }
    return copy(tracks = tracks + (p to tr.copy(keys = keys)))
}

/** Move every keyframe by [dt] ms (used when trimming the start or splitting). */
fun Layer.shiftKeys(dt: Long): Layer {
    if (dt == 0L || (tracks.values.none { it.animated } && markers.isEmpty())) return this
    return copy(
        tracks = tracks.mapValues { (_, tr) -> tr.copy(keys = tr.keys.map { it.copy(t = it.t + dt) }) },
        markers = markers.map { it + dt }, // clip markers stay on the same moment of the clip
    )
}

/** All keyframe times on this layer (for the little diamonds on the timeline). */
fun Layer.keyTimes(): List<Long> = tracks.values.flatMap { tr -> tr.keys.map { it.t } }.distinct()

/** Jump targets for the ‹ › buttons. */
fun Track.prevKey(localMs: Long): Long? = keys.lastOrNull { it.t < localMs - KEY_TOLERANCE_MS }?.t
fun Track.nextKey(localMs: Long): Long? = keys.firstOrNull { it.t > localMs + KEY_TOLERANCE_MS }?.t
