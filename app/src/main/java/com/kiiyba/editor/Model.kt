package com.kiiyba.editor

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class LayerKind { VIDEO, TEXT, AUDIO, ADJUST }

/**
 * How a layer mixes with what's underneath it (like the blend modes in Resolve / AE).
 * The maths lives in the export shader (Compositor.kt) and is mirrored in the preview.
 */
enum class Blend(val label: String) {
    NORMAL("Normal"), MULTIPLY("Multiply"), SCREEN("Screen"), OVERLAY("Overlay"),
    SOFT_LIGHT("Soft light"), ADD("Add"), DARKEN("Darken"), LIGHTEN("Lighten"), DIFFERENCE("Difference"),
}

/**
 * One row in the timeline. Everything is a layer, AE-style.
 *
 * Time: [startMs] is where the layer begins on the timeline, [durationMs] how long it lasts.
 * Video/audio layers also remember which part of the source file they use ([sourceInMs]),
 * which is how trimming works without ever touching the original file.
 *
 * Space: positions and sizes are fractions of the frame (0..1), so the same numbers
 * work in the small preview and the full-resolution export.
 *
 * Audio: a clip's sound is its own AUDIO layer linked to the clip by [parentId]
 * ("attached audio"). It's shown as a row under the clip when the clip's [audioOpen] is on.
 * Music and other imported sound are AUDIO layers with no parent: rows of their own.
 */
data class Layer(
    val id: Long,
    val kind: LayerKind,
    val name: String,
    val startMs: Long,
    val durationMs: Long,
    val visible: Boolean = true,
    // video / audio
    val uri: Uri? = null,
    val sourceInMs: Long = 0,
    val sourceDurationMs: Long = 0,
    // text
    val text: String = "",
    // everything animatable: position, scale, rotation, opacity, text size, volume… (see Animation.kt)
    val tracks: Map<Prop, Track> = emptyMap(),
    // audio linking
    val parentId: Long? = null,     // AUDIO: the clip this sound belongs to
    val audioOpen: Boolean = false, // VIDEO: show its attached audio row
    // picture layers: how it mixes with the layers below
    val blend: Blend = Blend.NORMAL,
) {
    val endMs: Long get() = startMs + durationMs
    fun activeAt(t: Long) = visible && t >= startMs && t < endMs
    val isAttachedAudio: Boolean get() = kind == LayerKind.AUDIO && parentId != null
}

enum class MediaKind { VIDEO, AUDIO }

/**
 * A file in the project's media pool. In/out marks are the part to use when it's
 * inserted or overwritten into the timeline.
 */
data class MediaRef(
    val id: Long,
    val uri: Uri,
    val kind: MediaKind,
    val name: String,
    val durationMs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val fps: Float = 30f,
    val hasAudio: Boolean = true,
    val inMs: Long = 0,
    val outMs: Long = durationMs,
)

enum class EditMode { INSERT, OVERWRITE, ADD, APPEND }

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
    val media: List<MediaRef> = emptyList(),
)

/**
 * The live, editable edit. Layer list order = row order: index 0 is the top row (in front).
 * Attached audio layers are kept at the end of the list; their rows are drawn under their clip.
 *
 * Undo works by snapshots: after each change settles, [commit] stores a frozen [Project].
 * Undo/redo just move along that list and copy a snapshot back in. Because layers are
 * immutable data, snapshots are cheap (they share all the unchanged layers).
 */
class EditorState(initial: Project = Project()) {
    val layers = mutableStateListOf<Layer>()
    val media = mutableStateListOf<MediaRef>()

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

    fun snapshot() = Project(layers.toList(), canvasW, canvasH, hasCanvas, nextId, clipCount, textCount, fps, media.toList())

    private fun restore(p: Project) {
        layers.clear(); layers.addAll(p.layers)
        media.clear(); media.addAll(p.media)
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

    // ---------- reading ----------
    val totalMs: Long get() = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
    val selected: Layer? get() = layers.firstOrNull { it.id == selectedId }

    fun find(id: Long) = layers.firstOrNull { it.id == id }
    fun children(videoId: Long) = layers.filter { it.parentId == videoId }

    /** Rows as drawn in the timeline: each top-level layer, with its audio under it when open. */
    fun rows(): List<Layer> = buildList {
        for (l in layers) {
            if (l.parentId != null) continue
            add(l)
            if (l.kind == LayerKind.VIDEO && l.audioOpen) addAll(children(l.id))
        }
    }

    /** [ids] plus the attached audio of any clips among them (so the sound moves with the picture). */
    fun withLinked(ids: Collection<Long>): Set<Long> =
        ids.toSet() + layers.filter { it.parentId != null && it.parentId in ids }.map { it.id }

    fun update(id: Long, f: (Layer) -> Layer) {
        val i = layers.indexOfFirst { it.id == id }
        if (i >= 0) layers[i] = f(layers[i])
    }

    // ---------- media pool ----------

    /** Add a file to the pool (once per file). Returns its pool entry. */
    fun addToPool(info: ClipInfo, commitAfter: Boolean = true): MediaRef {
        media.firstOrNull { it.uri == info.uri }?.let { return it }
        val ref = MediaRef(
            id = nextId++, uri = info.uri, kind = info.kind, name = info.name, durationMs = info.durationMs,
            width = info.width, height = info.height, fps = info.fps, hasAudio = info.hasAudio,
        )
        media.add(ref)
        if (commitAfter) commit()
        return ref
    }

    fun setMarks(mediaId: Long, inMs: Long, outMs: Long) {
        val i = media.indexOfFirst { it.id == mediaId }
        if (i < 0) return
        val m = media[i]
        val a = inMs.coerceIn(0, m.durationMs)
        val b = outMs.coerceIn(0, m.durationMs)
        media[i] = m.copy(inMs = minOf(a, b), outMs = maxOf(a, b).coerceAtLeast(minOf(a, b) + 100).coerceAtMost(m.durationMs))
        commit()
    }

    fun removeFromPool(mediaId: Long) {
        media.removeAll { it.id == mediaId }
        commit()
    }

    /** Old entry point (and tests): pool the clip and add it after the last clip. */
    fun addClip(info: ClipInfo) {
        val ref = addToPool(info, commitAfter = false)
        place(ref.id, 0, EditMode.APPEND)
    }

    /**
     * Put a pool item (its in→out part) into the timeline at [atMs].
     *  - INSERT: everything from [atMs] on moves later by the clip's length; layers that
     *    cross [atMs] are cut there first. The clip goes in on top.
     *  - OVERWRITE: the clip replaces that stretch of time on the target layer (the selected
     *    clip, or else the top clip under the playhead), taking its row.
     *  - ADD: dropped at [atMs] on a new top row; nothing else in the timeline changes.
     *  - APPEND: after the last clip, on top.
     * Returns the new layer's id.
     */
    fun place(mediaId: Long, atMs: Long, mode: EditMode): Long? {
        val m = media.firstOrNull { it.id == mediaId } ?: return null
        if (m.kind == MediaKind.VIDEO && !hasCanvas) { // first clip decides frame size and frame rate
            canvasW = m.width.even(); canvasH = m.height.even(); fps = m.fps; hasCanvas = true
        }
        // whole frames only, so the clip's end lands on a frame too
        val len = frameToMs(((m.outMs - m.inMs) * fps / 1000.0).toLong(), fps).coerceIn(100, m.outMs - m.inMs)
        var at = snapToFrame(atMs.coerceAtLeast(0), fps)
        var rowIndex = 0

        when (mode) {
            EditMode.ADD -> Unit // just place it
            EditMode.APPEND -> {
                at = snapToFrame(layers.filter { it.parentId == null && it.kind == m.kind.layerKind }.maxOfOrNull { it.endMs } ?: 0L, fps)
            }
            EditMode.INSERT -> {
                for (l in layers.toList()) if (l.startMs < at && l.endMs > at) splitRaw(l.id, at)
                val ids = layers.filter { it.startMs >= at }.map { it.id }
                ids.forEach { id -> update(id) { it.copy(startMs = it.startMs + len) } }
            }
            EditMode.OVERWRITE -> {
                val target = selected?.let { if (it.isAttachedAudio) find(it.parentId!!) else it }
                    ?.takeIf { it.kind == m.kind.layerKind && it.parentId == null }
                    ?: layers.firstOrNull { it.parentId == null && it.kind == m.kind.layerKind && it.activeAt(at) }
                if (target != null) {
                    rowIndex = layers.indexOfFirst { it.id == target.id }.coerceAtLeast(0)
                    for (id in withLinked(listOf(target.id))) removeRange(id, at, at + len)
                    // keep the row slot: re-find where the target's remains sit
                    rowIndex = layers.indexOfFirst { it.id == target.id }.let { if (it < 0) rowIndex else it }
                }
            }
        }

        val name = m.name.ifBlank { if (m.kind == MediaKind.VIDEO) "Clip ${++clipCount}" else "Audio" }
        val main = Layer(
            id = nextId++, kind = m.kind.layerKind, name = name, startMs = at, durationMs = len,
            uri = m.uri, sourceInMs = m.inMs, sourceDurationMs = m.durationMs,
        )
        if (m.kind == MediaKind.VIDEO) {
            layers.add(rowIndex.coerceIn(0, topLevelEnd()), main)
            if (m.hasAudio) {
                layers.add(main.copy(id = nextId++, kind = LayerKind.AUDIO, name = "$name audio", parentId = main.id))
            }
        } else {
            layers.add(topLevelEnd(), main) // music goes to the bottom row
        }
        selectedId = main.id
        commit()
        return main.id
    }

    private val MediaKind.layerKind get() = if (this == MediaKind.VIDEO) LayerKind.VIDEO else LayerKind.AUDIO
    private fun topLevelEnd() = layers.indexOfFirst { it.parentId != null }.let { if (it < 0) layers.size else it }

    /** Remove the part of a layer between [a] and [b] (timeline time). */
    private fun removeRange(id: Long, a: Long, b: Long) {
        val l = find(id) ?: return
        when {
            b <= l.startMs || a >= l.endMs -> Unit
            a <= l.startMs && b >= l.endMs -> layers.removeAll { it.id == id }
            a > l.startMs && b < l.endMs -> { // hole in the middle: keep both ends
                splitRaw(id, b) ?: return
                update(id) { it.copy(durationMs = a - it.startMs) }
            }
            a <= l.startMs -> { // cut the front off
                val cut = b - l.startMs
                update(id) { it.copy(startMs = b, durationMs = it.durationMs - cut, sourceInMs = it.sourceInMs + cut).shiftKeys(-cut) }
            }
            else -> update(id) { it.copy(durationMs = a - it.startMs) } // cut the end off
        }
    }

    /**
     * An adjustment layer: it has no picture of its own. While it's on, it takes the combined
     * picture of every layer BELOW it and moves/scales/rotates it and grades its colour,
     * like an adjustment clip in Resolve. Its opacity sets how strongly the colour applies.
     */
    fun addAdjustment(atMs: Long): Long {
        val l = Layer(
            id = nextId++, kind = LayerKind.ADJUST, name = "Adjustment ${layers.count { it.kind == LayerKind.ADJUST } + 1}",
            startMs = atMs, durationMs = 3000,
        )
        layers.add(0, l)
        selectedId = l.id
        commit()
        return l.id
    }

    fun setBlend(id: Long, blend: Blend) {
        update(id) { it.copy(blend = blend) }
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

    // ---------- cutting ----------

    /** Cut one layer at [t], nothing else. The right half goes just above it. Returns its id. */
    private fun splitRaw(id: Long, t: Long): Long? {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return null
        val l = layers[i]
        if (t <= l.startMs || t >= l.endMs) return null
        val cut = t - l.startMs
        layers[i] = l.copy(durationMs = cut)
        // Both halves keep the full set of keyframes, shifted so the motion is unchanged.
        val right = l.copy(
            id = nextId++, name = l.name + "·", startMs = t, durationMs = l.durationMs - cut,
            sourceInMs = l.sourceInMs + cut,
        ).shiftKeys(-cut)
        layers.add(i, right)
        // A clip's sound after the cut now belongs to the right half.
        if (l.kind == LayerKind.VIDEO) {
            layers.toList().forEach { c ->
                if (c.parentId == l.id && c.startMs >= t) update(c.id) { it.copy(parentId = right.id) }
            }
        }
        return right.id
    }

    /** Cut a layer at [t]. A clip's attached audio is cut at the same point. */
    fun split(id: Long, t: Long, commitAfter: Boolean = true): Boolean {
        val l = find(id) ?: return false
        if (t <= l.startMs + 50 || t >= l.endMs - 50) return false
        val kids = if (l.kind == LayerKind.VIDEO) children(id) else emptyList()
        val right = splitRaw(id, t) ?: return false
        for (k in kids) {
            val kr = splitRaw(k.id, t) ?: continue
            update(kr) { it.copy(parentId = right) }
        }
        if (commitAfter) { selectedId = right; commit() } else primary = right
        return true
    }

    fun duplicate(id: Long) {
        val c = duplicateOne(id) ?: return
        selectedId = c
        commit()
    }

    /** Copy a layer (just above the original); a clip's attached audio is copied with it. */
    private fun duplicateOne(id: Long): Long? {
        val i = layers.indexOfFirst { it.id == id }
        if (i < 0) return null
        val src = layers[i]
        val copy = src.copy(id = nextId++, name = src.name + " copy")
        layers.add(i, copy)
        if (src.kind == LayerKind.VIDEO) {
            children(id).forEach { c -> layers.add(c.copy(id = nextId++, parentId = copy.id)) }
        }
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

    /** Delete every selected layer (a clip takes its attached audio with it). */
    fun deleteSelected() {
        val ids = selection.toSet()
        layers.removeAll { it.id in ids || it.parentId in ids }
        clearSelection()
        commit()
    }

    /** Move every layer in [origStarts] by the same amount (clamped so none goes before 0). */
    fun moveGroup(origStarts: Map<Long, Long>, deltaMs: Long) {
        val d = deltaMs.coerceAtLeast(-(origStarts.values.minOrNull() ?: 0L))
        origStarts.forEach { (id, start) -> update(id) { it.copy(startMs = snapToFrame(start + d, fps)) } }
    }

    fun delete(id: Long) {
        layers.removeAll { it.id == id || it.parentId == id }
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

    /** Back to the default value, with every keyframe of [p] removed. */
    fun resetProp(id: Long, p: Prop) {
        update(id) { it.copy(tracks = it.tracks - p) }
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

    // ---------- trim mode (DaVinci-style) ----------
    //
    // Drags in trim mode work from a snapshot taken when the finger went down ([orig]), so
    // each frame of the drag is recomputed cleanly from where things started.

    /** A clip's attached audio that's still in step with it (same start, same source point). */
    private fun syncedChildren(orig: List<Layer>, l: Layer): List<Layer> {
        val tol = frameToMs(1, fps)
        return orig.filter {
            it.parentId == l.id && kotlin.math.abs(it.startMs - l.startMs) <= tol &&
                kotlin.math.abs(it.sourceInMs - l.sourceInMs) <= tol
        }
    }

    /**
     * Ripple trim. TAIL: drag the end out/in and every layer that starts at or after the old
     * end moves by the same amount. HEAD: drag the start in/out; the clip stays where it starts
     * (its first frame changes) and everything after it is pulled in / pushed out. Either way
     * no gap is left. Layers that span the edit point aren't touched. The clip's in-step audio
     * is trimmed with it. Returns the change actually applied (after limits), in ms.
     */
    fun rippleTrim(orig: List<Layer>, id: Long, head: Boolean, requestedMs: Long): Long {
        val l = orig.firstOrNull { it.id == id } ?: return 0
        val kids = syncedChildren(orig, l)
        val sourced = l.uri != null
        val minLen = frameToMs(3, fps)
        var d = snapToFrame(requestedMs, fps)
        if (!head) { // tail: d = how much longer
            d = d.coerceAtLeast(minLen - l.durationMs)
            if (sourced) d = d.coerceAtMost(l.sourceDurationMs - l.sourceInMs - l.durationMs)
            for (k in kids) d = d.coerceAtMost(k.sourceDurationMs - k.sourceInMs - k.durationMs)
        } else { // head: d = how many ms of the start are cut off (negative = more shown)
            d = d.coerceAtMost(l.durationMs - minLen)
            if (sourced) d = d.coerceAtLeast(-l.sourceInMs)
            for (k in kids) d = d.coerceAtLeast(-k.sourceInMs)
        }
        val pivot = l.endMs
        val shift = if (head) -d else d
        val trimmedIds = setOf(l.id) + kids.map { it.id }
        val result = orig.map { x ->
            when {
                x.id in trimmedIds ->
                    if (head) x.copy(sourceInMs = x.sourceInMs + d, durationMs = x.durationMs - d)
                    else x.copy(durationMs = x.durationMs + d)
                x.startMs >= pivot -> x.copy(startMs = (x.startMs + shift).coerceAtLeast(0))
                else -> x // before the edit, or spanning it: untouched
            }
        }
        applyList(result)
        return d
    }

    /**
     * Slip: the clip stays put (same place, same length) but shows an earlier/later part of
     * its source. Its in-step audio slips with it. [deltaMs] > 0 shows later frames.
     */
    fun slip(orig: List<Layer>, id: Long, deltaMs: Long) {
        val l = orig.firstOrNull { it.id == id } ?: return
        if (l.uri == null) return
        val kids = syncedChildren(orig, l)
        var d = snapToFrame(deltaMs, fps)
        for (x in kids + l) d = d.coerceIn(-x.sourceInMs, x.sourceDurationMs - x.durationMs - x.sourceInMs)
        val ids = setOf(l.id) + kids.map { it.id }
        applyList(orig.map { if (it.id in ids) it.copy(sourceInMs = it.sourceInMs + d) else it })
    }

    /** Swap in [result] (same layers, same order), touching only what changed. */
    private fun applyList(result: List<Layer>) {
        if (result.size != layers.size || result.indices.any { result[it].id != layers[it].id }) {
            layers.clear(); layers.addAll(result); return
        }
        for (i in result.indices) if (layers[i] != result[i]) layers[i] = result[i]
    }

    // ---------- replace clip ----------

    /**
     * Swap the selected layer's source for a pool item, keeping everything else: place in the
     * timeline, length in frames, transforms, keyframes, row, name. The new source starts at
     * the pool item's In point; if it's too short to fill the length, the layer is shortened.
     * A clip's attached audio becomes the new source's sound (or goes, if it has none).
     */
    fun replace(layerId: Long, mediaId: Long): Boolean {
        val target = find(layerId) ?: return false
        val m = media.firstOrNull { it.id == mediaId } ?: return false
        val kind = if (m.kind == MediaKind.VIDEO) LayerKind.VIDEO else LayerKind.AUDIO
        if (target.kind != kind) return false
        val available = m.durationMs - m.inMs
        val len = minOf(target.durationMs, frameToMs((available * fps / 1000.0).toLong(), fps)).coerceAtLeast(100)
        update(layerId) { it.copy(uri = m.uri, sourceInMs = m.inMs, sourceDurationMs = m.durationMs, durationMs = len) }
        if (kind == LayerKind.VIDEO) {
            val kids = children(layerId)
            if (!m.hasAudio) {
                layers.removeAll { it.parentId == layerId }
            } else if (kids.isEmpty()) {
                val v = find(layerId)!!
                layers.add(v.copy(id = nextId++, kind = LayerKind.AUDIO, name = v.name + " audio", parentId = v.id, tracks = emptyMap(), audioOpen = false))
            } else {
                for (k in kids) update(k.id) { it.copy(uri = m.uri, sourceInMs = m.inMs, sourceDurationMs = m.durationMs, startMs = target.startMs, durationMs = len) }
            }
        }
        commit()
        return true
    }

    // ---------- copy / paste layer properties ----------

    /** What Copy took: every property track of one layer (keyframes included). */
    data class PropClipboard(val tracks: Map<Prop, Track>, val durationMs: Long, val fromName: String)

    var clipboard by mutableStateOf<PropClipboard?>(null)
        private set

    fun copyProps(id: Long) {
        val l = find(id) ?: return
        // every prop that applies to this kind of layer, including ones left at their default
        val tracks = Prop.entries.filter { it.appliesTo(l.kind) }.associateWith { l.track(it) }
        clipboard = PropClipboard(tracks, l.durationMs, l.name)
    }

    /**
     * Paste the chosen properties onto every selected layer (where they apply).
     * [stretch]: keyframe timing is scaled to each layer's length; otherwise kept as copied.
     */
    fun pasteProps(props: Set<Prop>, stretch: Boolean) {
        val c = clipboard ?: return
        for (id in selection.toList()) update(id) { l ->
            var tracks = l.tracks
            for (p in props) {
                val tr = c.tracks[p] ?: continue
                if (!p.appliesTo(l.kind)) continue
                val k = if (stretch && c.durationMs > 0) l.durationMs.toDouble() / c.durationMs else 1.0
                tracks = tracks + (p to tr.copy(keys = tr.keys.map { it.copy(t = kotlin.math.round(it.t * k).toLong()) }))
            }
            l.copy(tracks = tracks)
        }
        commit()
    }

    /** Show/hide a clip's audio row. */
    fun toggleAudioOpen(id: Long) {
        update(id) { it.copy(audioOpen = !it.audioOpen) }
        commit()
    }

    /** Move a row up (-1) or down (+1) among the top-level rows. Committed when the drag ends. */
    fun moveRow(id: Long, delta: Int) {
        val top = layers.filter { it.parentId == null }
        val i = top.indexOfFirst { it.id == id }
        val j = i + delta
        if (i < 0 || j !in top.indices) return
        val a = layers.indexOfFirst { it.id == top[i].id }
        val b = layers.indexOfFirst { it.id == top[j].id }
        val la = layers[a]; layers[a] = layers[b]; layers[b] = la
    }
}

private fun Int.even() = this - (this % 2)

/** What we learn about a file when it's imported. */
data class ClipInfo(
    val uri: Uri,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val fps: Float = 30f,
    val hasAudio: Boolean = false,
    val kind: MediaKind = MediaKind.VIDEO,
    val name: String = "",
)

fun readClipInfo(context: Context, uri: Uri): ClipInfo {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        val audio = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
        val fps = readFrameRate(context, uri)
        val name = displayName(context, uri)
        return if (rot == 90 || rot == 270) ClipInfo(uri, h, w, dur, fps, audio, MediaKind.VIDEO, name)
        else ClipInfo(uri, w, h, dur, fps, audio, MediaKind.VIDEO, name)
    } finally {
        r.release()
    }
}

fun readAudioInfo(context: Context, uri: Uri): ClipInfo {
    val ex = MediaExtractor()
    var dur = 0L
    try {
        ex.setDataSource(context, uri, null)
        (0 until ex.trackCount).map { ex.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?.let { if (it.containsKey(MediaFormat.KEY_DURATION)) dur = it.getLong(MediaFormat.KEY_DURATION) / 1000 }
    } finally {
        ex.release()
    }
    if (dur <= 0) runCatching {
        val r = MediaMetadataRetriever()
        r.setDataSource(context, uri)
        dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        r.release()
    }
    return ClipInfo(uri, 0, 0, dur, 30f, true, MediaKind.AUDIO, displayName(context, uri))
}

/** The file's name as the phone shows it, without the extension. */
fun displayName(context: Context, uri: Uri): String = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()?.substringBeforeLast('.')?.take(40) ?: ""
