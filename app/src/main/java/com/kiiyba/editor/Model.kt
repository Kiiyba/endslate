package com.kiiyba.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class LayerKind { VIDEO, TEXT }

/**
 * One row in the timeline. Everything is a layer, AE-style.
 *
 * Time: [startMs] is where the layer begins on the timeline, [durationMs] how long it lasts.
 * Video layers also remember which part of the source file they show ([sourceInMs]),
 * which is how trimming works without ever touching the original file.
 *
 * Space: text position/size are fractions of the frame (0..1), so the same numbers
 * work in the small preview and the full-resolution export.
 */
data class Layer(
    val id: Long,
    val kind: LayerKind,
    val name: String,
    val startMs: Long,
    val durationMs: Long,
    val visible: Boolean = true,
    // video
    val uri: Uri? = null,
    val sourceInMs: Long = 0,
    val sourceDurationMs: Long = 0,
    // text
    val text: String = "",
    val x: Float = 0.5f,
    val y: Float = 0.5f,
    val size: Float = 0.08f,
) {
    val endMs: Long get() = startMs + durationMs
    fun activeAt(t: Long) = visible && t >= startMs && t < endMs
}

/** The whole edit. Layer list order = row order: index 0 is the top row (in front). */
class EditorState {
    val layers = mutableStateListOf<Layer>()
    var selectedId by mutableStateOf<Long?>(null)
    var canvasW by mutableIntStateOf(1080)
    var canvasH by mutableIntStateOf(1920)
    private var hasCanvas = false
    private var nextId = 1L
    private var clipCount = 0
    private var textCount = 0

    val totalMs: Long get() = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
    val selected: Layer? get() = layers.firstOrNull { it.id == selectedId }

    fun find(id: Long) = layers.firstOrNull { it.id == id }

    fun update(id: Long, f: (Layer) -> Layer) {
        val i = layers.indexOfFirst { it.id == id }
        if (i >= 0) layers[i] = f(layers[i])
    }

    fun addClip(info: ClipInfo) {
        if (!hasCanvas) { // first clip decides the frame size
            canvasW = info.width.even(); canvasH = info.height.even(); hasCanvas = true
        }
        val start = layers.filter { it.kind == LayerKind.VIDEO }.maxOfOrNull { it.endMs } ?: 0L
        val l = Layer(
            id = nextId++, kind = LayerKind.VIDEO, name = "Clip ${++clipCount}",
            startMs = start, durationMs = info.durationMs,
            uri = info.uri, sourceDurationMs = info.durationMs,
        )
        layers.add(0, l)
    }

    fun addText(atMs: Long): Long {
        val l = Layer(
            id = nextId++, kind = LayerKind.TEXT, name = "Text ${++textCount}",
            startMs = atMs, durationMs = 3000, text = "Text",
        )
        layers.add(0, l)
        selectedId = l.id
        return l.id
    }

    /** Cut the selected layer at [t]. The second half becomes a new layer just above, like AE. */
    fun split(id: Long, t: Long): Boolean {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return false
        val l = layers[i]
        if (t <= l.startMs + 50 || t >= l.endMs - 50) return false
        val cut = t - l.startMs
        layers[i] = l.copy(durationMs = cut)
        val right = l.copy(
            id = nextId++, name = l.name + "·", startMs = t, durationMs = l.durationMs - cut,
            sourceInMs = l.sourceInMs + cut,
        )
        layers.add(i, right)
        selectedId = right.id
        return true
    }

    fun duplicate(id: Long) {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return
        val copy = layers[i].copy(id = nextId++, name = layers[i].name + " copy")
        layers.add(i, copy)
        selectedId = copy.id
    }

    fun delete(id: Long) {
        layers.removeAll { it.id == id }
        if (selectedId == id) selectedId = null
    }

    /** Move a row up (-1) or down (+1). */
    fun moveRow(id: Long, delta: Int) {
        val i = layers.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in layers.indices) return
        val l = layers.removeAt(i)
        layers.add(j, l)
    }
}

private fun Int.even() = this - (this % 2)

data class ClipInfo(val uri: Uri, val width: Int, val height: Int, val durationMs: Long)

fun readClipInfo(context: Context, uri: Uri): ClipInfo {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        return if (rot == 90 || rot == 270) ClipInfo(uri, h, w, dur) else ClipInfo(uri, w, h, dur)
    } finally {
        r.release()
    }
}

/**
 * A stretch of the final video where one thing is on screen: a specific video layer
 * (the highest visible one at that moment), or nothing (a gap → black).
 *
 * Why: the phone's video decoder plays one clip at a time, so we flatten the stacked
 * rows into a single run of segments. Both preview and export use this same list.
 */
data class Segment(val startMs: Long, val endMs: Long, val layer: Layer?, val sourceStartMs: Long) {
    val lengthMs get() = endMs - startMs
}

fun buildSegments(layers: List<Layer>): List<Segment> {
    val total = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
    if (total <= 0) return emptyList()
    val videos = layers.filter { it.kind == LayerKind.VIDEO && it.visible }
    val cuts = sortedSetOf(0L, total)
    videos.forEach { cuts += it.startMs.coerceIn(0, total); cuts += it.endMs.coerceIn(0, total) }

    val out = mutableListOf<Segment>()
    for ((a, b) in cuts.zipWithNext()) {
        if (b <= a) continue
        val top = videos.firstOrNull { it.startMs <= a && it.endMs >= b } // first = highest row
        val src = top?.let { it.sourceInMs + (a - it.startMs) } ?: 0L
        val last = out.lastOrNull()
        val continues = last != null && last.layer?.id == top?.id &&
            (top == null || last.sourceStartMs + last.lengthMs == src)
        if (continues) out[out.lastIndex] = last!!.copy(endMs = b)
        else out += Segment(a, b, top, src)
    }
    return out
}
