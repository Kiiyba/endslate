package com.kiiyba.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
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
 * Space: positions and sizes are fractions of the frame (0..1), so the same numbers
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
    // everything animatable: position, scale, rotation, opacity, text size… (see Animation.kt)
    val tracks: Map<Prop, Track> = emptyMap(),
) {
    val endMs: Long get() = startMs + durationMs
    fun activeAt(t: Long) = visible && t >= startMs && t < endMs
}

/** A frozen copy of the whole edit. Used for undo history and for saving to disk. */
data class Project(
    val layers: List<Layer> = emptyList(),
    val canvasW: Int = 1080,
    val canvasH: Int = 1920,
    val hasCanvas: Boolean = false,
    val nextId: Long = 1,
    val clipCount: Int = 0,
    val textCount: Int = 0,
    val fps: Float = 30f,
)

/**
 * The live, editable edit. Layer list order = row order: index 0 is the top row (in front).
 *
 * Undo works by snapshots: after each change settles, [commit] stores a frozen [Project].
 * Undo/redo just move along that list and copy a snapshot back in. Because layers are
 * immutable data, snapshots are cheap (they share all the unchanged layers).
 */
class EditorState(initial: Project = Project()) {
    val layers = mutableStateListOf<Layer>()
    // ---------- selection ----------
    // Normal mode: tapping a layer selects just that one.
    // Select mode (entered by touch-and-hold): taps add/remove layers; nothing else deselects.
    /** Every selected layer. */
    val selection = mutableStateListOf<Long>()
    var selectMode by mutableStateOf(false); private set
    private var primary by mutableStateOf<Long?>(null)

    /** The layer the layer panel edits (the most recently selected one). */
    var selectedId: Long?
        get() = primary
        set(id) {
            if (id == null) { clearSelection(); return }
            if (!selectMode) selection.clear()
            if (id !in selection) selection.add(id)
            primary = id
        }

    fun isSelected(id: Long) = id in selection

    fun enterSelectMode(id: Long) {
        if (!selectMode) { selectMode = true; selection.clear(); primary?.let { selection.add(it) } }
        if (id !in selection) selection.add(id)
        primary = id
    }

    /** Select mode: a tap adds the layer, or removes it if it's already selected. */
    fun toggleSelect(id: Long) {
        if (id in selection) {
            selection.remove(id)
            if (primary == id) primary = selection.lastOrNull()
            if (selection.isEmpty()) selectMode = false
        } else {
            selection.add(id); primary = id
        }
    }

    fun clearSelection() {
        selection.clear(); primary = null; selectMode = false
    }
    var canvasW by mutableIntStateOf(1080)
    var canvasH by mutableIntStateOf(1920)
    /** Project frame rate: set from the first clip, changeable in the export panel. */
    var fps by mutableFloatStateOf(30f)
    private var hasCanvas = false
    private var nextId = 1L
    private var clipCount = 0
    private var textCount = 0

    // ---------- history ----------
    private val history = mutableListOf<Project>()
    private var index = -1
    var canUndo by mutableStateOf(false); private set
    var canRedo by mutableStateOf(false); private set
    /** Called with every new committed snapshot (used for autosave). */
    var onCommitted: ((Project) -> Unit)? = null

    init {
        restore(initial)
        history += snapshot(); index = 0
    }

    /** True if there are edits not yet recorded as an undo step. */
    val hasPendingChanges: Boolean get() = history[index] != snapshot()

    fun snapshot() = Project(layers.toList(), canvasW, canvasH, hasCanvas, nextId, clipCount, textCount, fps)

    private fun restore(p: Project) {
        layers.clear(); layers.addAll(p.layers)
        canvasW = p.canvasW; canvasH = p.canvasH; hasCanvas = p.hasCanvas
        nextId = maxOf(nextId, p.nextId); clipCount = p.clipCount; textCount = p.textCount; fps = p.fps
        selection.removeAll { id -> layers.none { it.id == id } }
        if (layers.none { it.id == primary }) primary = selection.lastOrNull()
        if (selection.isEmpty()) selectMode = false
    }

    private fun refresh() {
        canUndo = index > 0
        canRedo = index < history.lastIndex
    }

    /** Record the current state as an undo step (if anything changed since the last one). */
    fun commit() {
        val s = snapshot()
        if (history[index] == s) return
        while (history.lastIndex > index) history.removeAt(history.lastIndex) // drop redo branch
        history += s
        if (history.size > 100) history.removeAt(0)
        index = history.lastIndex
        refresh()
        onCommitted?.invoke(s)
    }

    fun undo() {
        commit() // capture anything not yet committed, so it can be redone
        if (index == 0) return
        index--
        restore(history[index]); refresh(); onCommitted?.invoke(history[index])
    }

    fun redo() {
        if (index >= history.lastIndex) return
        index++
        restore(history[index]); refresh(); onCommitted?.invoke(history[index])
    }

    /** Clear everything. Undoable, like any other edit. */
    fun newProject() {
        commit()
        restore(Project(nextId = nextId))
        commit()
    }

    // ---------- editing ----------
    val totalMs: Long get() = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
    val selected: Layer? get() = layers.firstOrNull { it.id == selectedId }

    fun find(id: Long) = layers.firstOrNull { it.id == id }

    fun update(id: Long, f: (Layer) -> Layer) {
        val i = layers.indexOfFirst { it.id == id }
        if (i >= 0) layers[i] = f(layers[i])
    }

    fun addClip(info: ClipInfo) {
        if (!hasCanvas) { // first clip decides the frame size and frame rate
            canvasW = info.width.even(); canvasH = info.height.even(); fps = info.fps; hasCanvas = true
        }
        val start = snapToFrame(layers.filter { it.kind == LayerKind.VIDEO }.maxOfOrNull { it.endMs } ?: 0L, fps)
        val l = Layer(
            id = nextId++, kind = LayerKind.VIDEO, name = "Clip ${++clipCount}",
            startMs = start,
            // whole frames only, so the clip's end lands on a frame too
            durationMs = frameToMs((info.durationMs * fps / 1000.0).toLong(), fps).coerceAtMost(info.durationMs),
            uri = info.uri, sourceDurationMs = info.durationMs,
        )
        layers.add(0, l)
        commit()
    }

    fun addText(atMs: Long): Long {
        val l = Layer(
            id = nextId++, kind = LayerKind.TEXT, name = "Text ${++textCount}",
            startMs = atMs, durationMs = 3000, text = "Text",
        )
        layers.add(0, l)
        selectedId = l.id
        commit()
        return l.id
    }

    /** Cut the selected layer at [t]. The second half becomes a new layer just above, like AE. */
    fun split(id: Long, t: Long, commitAfter: Boolean = true): Boolean {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return false
        val l = layers[i]
        if (t <= l.startMs + 50 || t >= l.endMs - 50) return false
        val cut = t - l.startMs
        layers[i] = l.copy(durationMs = cut)
        // Both halves keep the full set of keyframes, shifted so the motion is unchanged.
        val right = l.copy(
            id = nextId++, name = l.name + "·", startMs = t, durationMs = l.durationMs - cut,
            sourceInMs = l.sourceInMs + cut,
        ).shiftKeys(-cut)
        layers.add(i, right)
        if (commitAfter) { selectedId = right.id; commit() } else primary = right.id
        return true
    }

    fun duplicate(id: Long) {
        val c = duplicateOne(id) ?: return
        selectedId = c
        commit()
    }

    private fun duplicateOne(id: Long): Long? {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return null
        val copy = layers[i].copy(id = nextId++, name = layers[i].name + " copy")
        layers.add(i, copy)
        return copy.id
    }

    // ---------- acting on every selected layer ----------

    /** Split every selected layer under [t]; the right-hand halves become the selection. */
    fun splitSelected(t: Long): Boolean {
        val ids = selection.toList()
        val made = mutableListOf<Long>()
        val keepMode = selectMode
        for (id in ids) if (split(id, t, commitAfter = false)) made += primary!!
        if (made.isEmpty()) return false
        selection.clear(); selection.addAll(made); primary = made.last(); selectMode = keepMode && made.size > 0
        commit()
        return true
    }

    /** Duplicate every selected layer (each copy goes just above its original); copies become the selection. */
    fun duplicateSelected() {
        val ids = selection.toList()
        val copies = ids.mapNotNull { duplicateOne(it) }
        if (copies.isEmpty()) return
        selection.clear(); selection.addAll(copies); primary = copies.last()
        commit()
    }

    fun deleteSelected() {
        val ids = selection.toSet()
        layers.removeAll { it.id in ids }
        clearSelection()
        commit()
    }

    /** Move every layer in [origStarts] by the same amount (clamped so none goes before 0). */
    fun moveGroup(origStarts: Map<Long, Long>, deltaMs: Long) {
        val d = deltaMs.coerceAtLeast(-(origStarts.values.minOrNull() ?: 0L))
        origStarts.forEach { (id, start) -> update(id) { it.copy(startMs = snapToFrame(start + d, fps)) } }
    }

    fun delete(id: Long) {
        layers.removeAll { it.id == id }
        if (id in selection) toggleSelect(id)
        commit()
    }

    /** Set an animatable property at a timeline time (auto-keys if the property is animated). */
    fun setProp(id: Long, p: Prop, v: Float, timelineMs: Long) =
        update(id) { it.withValue(p, v, it.local(timelineMs)) }

    fun toggleKey(id: Long, p: Prop, timelineMs: Long) {
        update(id) { it.toggleKey(p, it.local(timelineMs)) }
        commit()
    }

    fun setEase(id: Long, p: Prop, timelineMs: Long, ease: Ease) {
        update(id) { it.setEase(p, it.local(timelineMs), ease) }
        commit()
    }

    fun toggleVisible(id: Long) {
        update(id) { it.copy(visible = !it.visible) }
        commit()
    }

    /** Move a row up (-1) or down (+1). Committed when the drag ends (auto-commit). */
    fun moveRow(id: Long, delta: Int) {
        val i = layers.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in layers.indices) return
        val l = layers.removeAt(i)
        layers.add(j, l)
    }
}

private fun Int.even() = this - (this % 2)

data class ClipInfo(val uri: Uri, val width: Int, val height: Int, val durationMs: Long, val fps: Float = 30f)

fun readClipInfo(context: Context, uri: Uri): ClipInfo {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val fps = readFrameRate(context, uri)
        return if (rot == 90 || rot == 270) ClipInfo(uri, h, w, dur, fps) else ClipInfo(uri, w, h, dur, fps)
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
