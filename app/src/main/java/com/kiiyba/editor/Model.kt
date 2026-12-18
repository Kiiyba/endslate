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

enum class LayerKind { VIDEO, TEXT, AUDIO, ADJUST, COMPOUND }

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
    // which track (timeline row) it sits on; attached audio follows its clip's track
    val lane: Long = 0,
    // AUDIO with a parent: moves, trims, splits and deletes together with its clip
    val linked: Boolean = true,
    // clips grouped together (selected and moved as one); 0 = not grouped
    val group: Long = 0,
    // markers on this clip, in clip time (ms from its start), like keyframes
    val markers: List<Long> = emptyList(),
    // COMPOUND: the clips folded inside it, on its own little timeline starting at 0
    // (top first). Its sourceIn/sourceDuration work like a video's, over that timeline.
    val inner: List<Layer> = emptyList(),
) {
    /** Plays from something with its own length (a file, or a compound's insides). */
    val hasSource: Boolean get() = uri != null || kind == LayerKind.COMPOUND

    val endMs: Long get() = startMs + durationMs
    fun activeAt(t: Long) = visible && t >= startMs && t < endMs
    val isAttachedAudio: Boolean get() = kind == LayerKind.AUDIO && parentId != null
}

/**
 * A track: one row of the timeline, holding any number of clips that don't overlap.
 * Picture tracks (video, text, adjustment) sit above audio tracks; higher tracks are drawn
 * in front. Called "Lane" in code because "Track" already means a keyframed property.
 */
data class Lane(
    val id: Long,
    val audio: Boolean,
    val visible: Boolean = true,
    val audioOpen: Boolean = false, // picture track: show its clips' sound underneath
)

/** A timeline row: a track, or the sound row under a picture track. */
data class Row(val lane: Lane, val sound: Boolean = false)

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
    val lanes: List<Lane> = emptyList(),
    val markers: List<Long> = emptyList(), // timeline markers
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
    /** Tracks, top row first: picture tracks, then audio tracks. */
    val lanes = mutableStateListOf<Lane>()
    /** Timeline markers (ms), in order. */
    val markers = mutableStateListOf<Long>()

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
        lanes.removeAll { ln -> layers.none { it.parentId == null && it.lane == ln.id } }
        history += snapshot(); index = 0
    }

    /** True if there are edits not yet recorded as an undo step. */
    val hasPendingChanges: Boolean get() = !same(history[index], snapshot())

    /**
     * Same edit? (Ignores the id counter: undo keeps it where it is, so ids are never reused,
     * and that alone mustn't count as a change — it used to make a second undo bounce back.)
     */
    private fun same(a: Project, b: Project) = a.copy(nextId = 0) == b.copy(nextId = 0)

    fun snapshot() = Project(layers.toList(), lanes.toList(), markers.toList(), canvasW, canvasH, hasCanvas, nextId, clipCount, textCount, fps, media.toList())

    private fun restore(p: Project) {
        layers.clear(); layers.addAll(p.layers)
        lanes.clear(); lanes.addAll(p.lanes)
        markers.clear(); markers.addAll(p.markers)
        media.clear(); media.addAll(p.media)
        canvasW = p.canvasW; canvasH = p.canvasH; hasCanvas = p.hasCanvas
        nextId = maxOf(nextId, p.nextId, (p.layers.maxOfOrNull { it.id } ?: 0) + 1, (p.lanes.maxOfOrNull { it.id } ?: 0) + 1)
        clipCount = p.clipCount; textCount = p.textCount; fps = p.fps
        normalize()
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
        lanes.removeAll { ln -> layers.none { it.parentId == null && it.lane == ln.id } } // empty tracks go
        normalize()
        val s = snapshot()
        if (same(history[index], s)) return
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

    /** Rows as drawn in the timeline: each track, with its clips' sound under it when open. */
    fun rows(): List<Row> = buildList {
        for (ln in lanes) {
            add(Row(ln))
            if (!ln.audio && ln.audioOpen && soundIn(ln.id).isNotEmpty()) add(Row(ln, sound = true))
        }
    }

    /** Which timeline row a layer is drawn on (-1 if its row is hidden, e.g. closed sound). */
    fun rowOf(id: Long): Int {
        val l = find(id) ?: return -1
        val laneId = laneOf(l)
        return rows().indexOfFirst { it.lane.id == laneId && it.sound == (l.parentId != null) }
    }

    fun lane(id: Long) = lanes.firstOrNull { it.id == id }
    /** The clips on a track (not their attached sound). */
    fun clipsIn(laneId: Long) = layers.filter { it.parentId == null && it.lane == laneId }
    /** The attached sound of the clips on a track. */
    fun soundIn(laneId: Long): List<Layer> {
        val ids = clipsIn(laneId).map { it.id }.toSet()
        return layers.filter { it.parentId in ids }
    }
    /** The track a layer is on (attached audio: its clip's track). */
    fun laneOf(l: Layer): Long = l.parentId?.let { find(it)?.lane } ?: l.lane

    /**
     * [ids] plus everything linked to them: a clip's linked sound, and for linked sound, its
     * clip (and that clip's other linked sound). Unlinked sound is on its own.
     */
    fun withLinked(ids: Collection<Long>): Set<Long> {
        val out = ids.toMutableSet()
        // whole groups come along
        val groups = ids.mapNotNull { find(it)?.group?.takeIf { g -> g != 0L } }.toSet()
        if (groups.isNotEmpty()) out += layers.filter { it.group in groups }.map { it.id }
        for (id in ids) find(id)?.let { l -> if (l.parentId != null && l.linked) out += l.parentId }
        out += layers.filter { it.parentId != null && it.linked && it.parentId in out }.map { it.id }
        return out
    }

    // ---------- tracks ----------

    /** Make a new track at [index] in [lanes] (clamped to its group: picture above audio). */
    private fun newLane(audio: Boolean, index: Int, visible: Boolean = true): Lane {
        val firstAudio = lanes.indexOfFirst { it.audio }.let { if (it < 0) lanes.size else it }
        val at = if (audio) index.coerceIn(firstAudio, lanes.size) else index.coerceIn(0, firstAudio)
        val ln = Lane(nextId++, audio, visible)
        lanes.add(at, ln)
        return ln
    }

    private fun topOfGroup(audio: Boolean) = if (audio) lanes.indexOfFirst { it.audio }.let { if (it < 0) lanes.size else it } else 0
    private fun group(audio: Boolean) = lanes.filter { it.audio == audio }

    /** True if nothing on track [laneId] (other than [ignore]) overlaps [a, b). */
    private fun free(laneId: Long, a: Long, b: Long, ignore: Set<Long> = emptySet()) =
        layers.none { it.parentId == null && it.lane == laneId && it.id !in ignore && it.startMs < b && it.endMs > a }

    /**
     * Keep things tidy after any change: every clip on a real track (old projects get one
     * track per layer, in their old row order), picture tracks above audio tracks, and the
     * layer list in drawing order (top track first; attached sound at the end).
     */
    private fun normalize() {
        val known = lanes.map { it.id }.toMutableSet()
        for (l in layers.toList()) {
            if (l.parentId != null || l.lane in known) continue
            val ln = Lane(nextId++, l.kind == LayerKind.AUDIO, audioOpen = l.audioOpen)
            lanes.add(ln); known += ln.id
            update(l.id) { it.copy(lane = ln.id) }
        }
        val sortedLanes = lanes.filter { !it.audio } + lanes.filter { it.audio }
        if (sortedLanes != lanes.toList()) { lanes.clear(); lanes.addAll(sortedLanes) }
        val order = lanes.withIndex().associate { it.value.id to it.index }
        val sorted = layers.filter { it.parentId == null }.sortedBy { order[it.lane] ?: Int.MAX_VALUE } +
            layers.filter { it.parentId != null }
        if (sorted.map { it.id } != layers.map { it.id }) { layers.clear(); layers.addAll(sorted) }
    }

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
        val kind = m.kind.layerKind
        val audio = kind == LayerKind.AUDIO
        val inGroup = { l: Layer -> l.parentId == null && (l.kind == LayerKind.AUDIO) == audio }
        // the track the selected clip is on, if it's the right sort of track
        val selectedLane = selected?.let { find(it.parentId ?: it.id) }?.lane?.let(::lane)?.takeIf { it.audio == audio }

        val target: Lane = when (mode) {
            EditMode.ADD -> newLane(audio, if (audio) lanes.size else 0) // its own new track
            EditMode.APPEND -> {
                val last = layers.filter(inGroup).maxByOrNull { it.endMs }
                at = snapToFrame(last?.endMs ?: 0L, fps)
                last?.lane?.let(::lane) ?: group(audio).firstOrNull() ?: newLane(audio, topOfGroup(audio))
            }
            EditMode.INSERT -> {
                for (l in layers.toList()) if (l.startMs < at && l.endMs > at) splitRaw(l.id, at)
                val ids = layers.filter { it.startMs >= at }.map { it.id }
                ids.forEach { id -> update(id) { it.copy(startMs = it.startMs + len) } }
                selectedLane ?: group(audio).firstOrNull() ?: newLane(audio, topOfGroup(audio))
            }
            EditMode.OVERWRITE -> {
                val ln = selectedLane
                    ?: layers.firstOrNull { inGroup(it) && it.activeAt(at) }?.lane?.let(::lane)
                    ?: group(audio).firstOrNull() ?: newLane(audio, topOfGroup(audio))
                // clear that stretch of the track (and the sound linked to what's cut)
                val hit = clipsIn(ln.id).filter { it.startMs < at + len && it.endMs > at }.map { it.id }
                for (id in withLinked(hit)) removeRange(id, at, at + len)
                ln
            }
        }

        val name = m.name.ifBlank { if (m.kind == MediaKind.VIDEO) "Clip ${++clipCount}" else "Audio" }
        val main = Layer(
            id = nextId++, kind = kind, name = name, startMs = at, durationMs = len,
            uri = m.uri, sourceInMs = m.inMs, sourceDurationMs = m.durationMs, lane = target.id, visible = target.visible,
        )
        layers.add(main)
        if (m.kind == MediaKind.VIDEO && m.hasAudio) {
            layers.add(main.copy(id = nextId++, kind = LayerKind.AUDIO, name = "$name audio", parentId = main.id, visible = true))
        }
        selectedId = main.id
        commit()
        return main.id
    }

    private val MediaKind.layerKind get() = if (this == MediaKind.VIDEO) LayerKind.VIDEO else LayerKind.AUDIO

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
            startMs = atMs, durationMs = 3000, lane = newLane(false, 0).id,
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
            startMs = atMs, durationMs = 3000, text = "Text", lane = newLane(false, 0).id,
        )
        layers.add(0, l)
        selectedId = l.id
        commit()
        return l.id
    }

    // ---------- cutting ----------

    /** Cut one layer at [t], nothing else. The right half stays on the same track. Returns its id. */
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

    /** Cut a layer at [t]. A clip's linked sound is cut at the same point. */
    fun split(id: Long, t: Long, commitAfter: Boolean = true): Boolean {
        val l = find(id) ?: return false
        if (t <= l.startMs + 50 || t >= l.endMs - 50) return false
        val kids = if (l.kind == LayerKind.VIDEO) children(id).filter { it.linked } else emptyList()
        val right = splitRaw(id, t) ?: return false
        for (k in kids) {
            val kr = splitRaw(k.id, t) ?: continue
            update(kr) { it.copy(parentId = right) }
        }
        if (commitAfter) { selectedId = right; commit() } else primary = right
        return true
    }

    fun duplicate(id: Long) {
        selection.clear(); selection.add(id); primary = id
        duplicateSelected()
    }

    /** Copy a clip onto [laneId]; its sound is copied with it. */
    private fun duplicateOne(id: Long, laneId: Long): Long? {
        val src = find(id) ?: return null
        val copy = src.copy(id = nextId++, name = src.name + " copy", lane = laneId)
        layers.add(copy)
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

    /**
     * Duplicate every selected clip. The copies go on a new track just above each original's
     * track (same times), so they stack on top; they become the selection.
     */
    fun duplicateSelected() {
        val ids = selection.mapNotNull { find(it) }.map { it.parentId?.takeIf { _ -> it.linked } ?: it.id }.distinct()
        val tops = ids.mapNotNull { find(it) }.filter { it.parentId == null }
        if (tops.isEmpty()) return
        val copies = mutableListOf<Long>()
        // copies of a group form a new group of their own
        val newGroups = tops.map { it.group }.filter { it != 0L }.distinct().associateWith { nextId++ }
        for ((laneId, clips) in tops.groupBy { it.lane }) {
            val src = lane(laneId) ?: continue
            val ln = newLane(src.audio, lanes.indexOf(src), src.visible)
            clips.forEach { c ->
                duplicateOne(c.id, ln.id)?.let { id ->
                    copies += id
                    update(id) { it.copy(group = newGroups[c.group] ?: 0L) }
                }
            }
        }
        selection.clear(); selection.addAll(copies); primary = copies.last()
        commit()
    }

    /**
     * Delete every selected clip, with its linked sound. Sound that isn't linked stays, as a
     * clip of its own on an audio track.
     * [ripple]: also close the gaps — later clips on the same track move back to fill them.
     */
    fun deleteSelected(ripple: Boolean = false) {
        val gone = withLinked(selection)
        // sound left behind by a deleted clip becomes standalone
        for (k in layers.filter { it.parentId in gone && it.id !in gone }) {
            val home = group(true).firstOrNull { free(it.id, k.startMs, k.endMs) } ?: newLane(true, lanes.size)
            update(k.id) { it.copy(parentId = null, lane = home.id, linked = true) }
        }
        if (ripple) {
            val removed = layers.filter { it.id in gone && it.parentId == null }
            for ((laneId, holes) in removed.groupBy { it.lane }) {
                for (c in clipsIn(laneId).filter { it.id !in gone }) {
                    val back = holes.filter { it.endMs <= c.startMs }.sumOf { it.durationMs }
                    if (back == 0L) continue
                    for (id in withLinked(listOf(c.id))) update(id) { it.copy(startMs = (it.startMs - back).coerceAtLeast(0)) }
                }
            }
        }
        layers.removeAll { it.id in gone }
        clearSelection()
        commit()
    }

    /**
     * Move every layer in [origStarts] by the same amount — but not before 0:00, and not into
     * another clip on the same track (they stop at its edge).
     */
    fun moveGroup(origStarts: Map<Long, Long>, deltaMs: Long) {
        var lo = -(origStarts.values.minOrNull() ?: 0L)
        var hi = Long.MAX_VALUE
        for ((id, s0) in origStarts) {
            val l = find(id) ?: continue
            if (l.parentId != null) continue
            val e0 = s0 + l.durationMs
            for (o in clipsIn(l.lane)) {
                if (o.id in origStarts) continue
                if (o.endMs <= s0) lo = maxOf(lo, o.endMs - s0)
                else if (o.startMs >= e0) hi = minOf(hi, o.startMs - e0)
            }
        }
        val d = if (lo > hi) 0L else deltaMs.coerceIn(lo, hi)
        origStarts.forEach { (id, start) -> update(id) { it.copy(startMs = snapToFrame(start + d, fps)) } }
    }

    /**
     * Move the clips among [ids] [steps] tracks up (-) or down (+), keeping picture on picture
     * tracks and sound on audio tracks. Going past the top/bottom track makes a new one.
     * Refused (false) if a clip would land on another clip.
     */
    fun moveToLane(ids: Collection<Long>, steps: Int): Boolean {
        if (steps == 0) return false
        val moving = ids.mapNotNull { find(it) }.filter { it.parentId == null }
        if (moving.isEmpty()) return false
        val movingIds = moving.map { it.id }.toSet()
        // work out each clip's target position within its group, adding tracks if needed
        val plan = mutableMapOf<Long, Int>()
        for (audio in listOf(false, true)) {
            val g = group(audio)
            val mine = moving.filter { (it.kind == LayerKind.AUDIO) == audio }
            if (mine.isEmpty()) continue
            for (c in mine) plan[c.id] = g.indexOfFirst { it.id == c.lane } + steps
        }
        // check for collisions on existing tracks
        for (c in moving) {
            val g = group(c.kind == LayerKind.AUDIO)
            val target = plan[c.id]!!
            if (target in g.indices && !free(g[target].id, c.startMs, c.endMs, movingIds)) return false
        }
        // new tracks above / below where needed
        for (audio in listOf(false, true)) {
            val mine = moving.filter { (it.kind == LayerKind.AUDIO) == audio }
            if (mine.isEmpty()) continue
            val above = -(mine.minOf { plan[it.id]!! }).coerceAtMost(0)
            repeat(above) { newLane(audio, topOfGroup(audio)) }
            if (above > 0) mine.forEach { plan[it.id] = plan[it.id]!! + above }
            val g = group(audio)
            val below = mine.maxOf { plan[it.id]!! } - g.lastIndex
            repeat(below.coerceAtLeast(0)) { newLane(audio, if (audio) lanes.size else topOfGroup(true)) }
        }
        for (c in moving) {
            val g = group(c.kind == LayerKind.AUDIO)
            update(c.id) { it.copy(lane = g[plan[c.id]!!].id, visible = g[plan[c.id]!!].visible) }
        }
        normalize()
        return true
    }

    /**
     * Ordinary trim of one edge, from the state when the finger went down ([orig]).
     * The clip's linked partners whose same edge lines up (to within a frame) trim with it.
     * Stops at: a minimum length, the ends of the source file, 0:00, and the neighbouring
     * clip on the same track. [edgeMs] = where the finger wants the edge. Returns the change.
     */
    fun trim(orig: List<Layer>, id: Long, head: Boolean, edgeMs: Long): Long {
        val l = orig.firstOrNull { it.id == id } ?: return 0
        val tol = frameToMs(1, fps)
        val origIds = orig.associateBy { it.id }
        // linked group, as it was when the drag started
        val groupIds = mutableSetOf(l.id)
        if (l.parentId != null && l.linked) groupIds += l.parentId
        groupIds += orig.filter { it.parentId != null && it.linked && it.parentId in groupIds }.map { it.id }
        val members = groupIds.mapNotNull { origIds[it] }.filter {
            if (head) kotlin.math.abs(it.startMs - l.startMs) <= tol else kotlin.math.abs(it.endMs - l.endMs) <= tol
        }
        val minLen = MIN_CLIP_MS
        var d = snapToFrame(edgeMs, fps) - (if (head) l.startMs else l.endMs)
        for (m in members) {
            if (head) {
                d = d.coerceAtMost(m.durationMs - minLen).coerceAtLeast(-m.startMs)
                if (m.hasSource) d = d.coerceAtLeast(-m.sourceInMs)
            } else {
                d = d.coerceAtLeast(minLen - m.durationMs)
                if (m.hasSource) d = d.coerceAtMost(m.sourceDurationMs - m.sourceInMs - m.durationMs)
            }
            if (m.parentId == null) for (o in orig) {
                if (o.parentId != null || o.lane != m.lane || o.id in groupIds) continue
                if (head && o.endMs <= m.startMs) d = d.coerceAtLeast(o.endMs - m.startMs)
                if (!head && o.startMs >= m.endMs) d = d.coerceAtMost(o.startMs - m.endMs)
            }
        }
        for (m in members) update(m.id) {
            if (head) m.copy(
                startMs = m.startMs + d, durationMs = m.durationMs - d,
                sourceInMs = if (m.hasSource) m.sourceInMs + d else 0, text = it.text,
            ).shiftKeys(-d)
            else it.copy(durationMs = m.durationMs + d)
        }
        return d
    }

    fun delete(id: Long) {
        selection.clear(); selection.add(id); primary = id
        deleteSelected()
    }

    // ---------- groups ----------

    /** True if the selection is two or more clips that aren't already one group. */
    val canGroup: Boolean get() {
        val sel = selection.mapNotNull { find(it) }.filter { !(it.parentId != null && it.linked) }
        return sel.size >= 2 && !(sel.all { it.group != 0L && it.group == sel[0].group })
    }

    /** True if the selection includes a group. */
    val canUngroup: Boolean get() = selection.any { (find(it)?.group ?: 0L) != 0L }

    /** Group the selected clips: from now on, picking one picks them all, and they move together. */
    fun groupSelected() {
        if (!canGroup) return
        val g = nextId++
        selection.mapNotNull { find(it) }.filter { !(it.parentId != null && it.linked) }
            .forEach { c -> update(c.id) { it.copy(group = g) } }
        commit()
    }

    fun ungroupSelected() {
        val groups = selection.mapNotNull { find(it)?.group?.takeIf { g -> g != 0L } }.toSet()
        layers.filter { it.group in groups }.forEach { c -> update(c.id) { it.copy(group = 0) } }
        commit()
    }

    /** Pick a clip as a user would: a grouped clip brings its whole group. */
    fun pick(id: Long) {
        val g = find(id)?.group ?: 0L
        if (g == 0L) { selectedId = id; return }
        val members = layers.filter { it.group == g }.map { it.id }
        if (!selectMode) selection.clear()
        members.forEach { if (it !in selection) selection.add(it) }
        primary = id
    }

    /** Select mode: tap toggles a clip — or its whole group. */
    fun togglePick(id: Long) {
        val g = find(id)?.group ?: 0L
        if (g == 0L) { toggleSelect(id); return }
        val members = layers.filter { it.group == g }.map { it.id }
        if (id in selection) {
            selection.removeAll(members.toSet())
            if (primary in members) primary = selection.lastOrNull()
            if (selection.isEmpty()) selectMode = false
        } else {
            members.forEach { if (it !in selection) selection.add(it) }
            primary = id
        }
    }

    // ---------- compound clips ----------

    /** True if the selection can be folded into one compound clip. */
    val canCompound: Boolean get() = withLinked(selection).count { find(it)?.parentId == null } >= 2

    /**
     * Fold the selected clips (and their linked sound) into one compound clip: one clip on one
     * track, which moves, trims, splits and deletes as a unit. Nothing is rendered — the clips
     * are kept inside it, and [decompose] takes them out again.
     */
    fun compoundSelected(): Long? {
        val ids = withLinked(selection)
        val inside = layers.filter { it.id in ids } // keeps drawing order: top first
        val tops = inside.filter { it.parentId == null }
        if (tops.size < 2) return null
        val t0 = tops.minOf { it.startMs }
        val t1 = tops.maxOf { it.endMs }
        val laneId = tops.first().lane // the highest track among them
        layers.removeAll { it.id in ids }
        val home = lane(laneId)?.takeIf { free(it.id, t0, t1) } ?: newLane(false, lanes.indexOfFirst { it.id == laneId }.coerceAtLeast(0))
        val c = Layer(
            id = nextId++, kind = LayerKind.COMPOUND,
            name = "Compound ${layers.count { it.kind == LayerKind.COMPOUND } + 1}",
            startMs = t0, durationMs = t1 - t0, sourceInMs = 0, sourceDurationMs = t1 - t0,
            lane = home.id, visible = home.visible,
            inner = inside.map { it.copy(startMs = it.startMs - t0, group = 0) },
        )
        layers.add(c)
        selection.clear(); selection.add(c.id); primary = c.id; selectMode = false
        commit()
        return c.id
    }

    /** Take a compound clip's insides back out onto the timeline (as trimmed/moved now). */
    fun decompose(id: Long) {
        val c = find(id)?.takeIf { it.kind == LayerKind.COMPOUND } ?: return
        val out = unfold(c) { nextId++ }
        layers.removeAll { it.id == c.id }
        // back onto their old tracks where there's room, else onto new tracks by the compound
        val homeIndex = lanes.indexOfFirst { it.id == c.lane }.coerceAtLeast(0)
        val byOldLane = out.filter { it.parentId == null }.groupBy { it.lane }
        val laneFor = HashMap<Long, Long>()
        for ((old, clips) in byOldLane) {
            val audio = clips.first().kind == LayerKind.AUDIO
            val existing = lane(old)?.takeIf { ln -> ln.audio == audio && clips.all { free(ln.id, it.startMs, it.endMs) } }
            laneFor[old] = (existing ?: newLane(audio, if (audio) lanes.size else homeIndex)).id
        }
        layers.addAll(out.map { if (it.parentId == null) it.copy(lane = laneFor[it.lane] ?: it.lane) else it })
        selection.clear(); out.filter { it.parentId == null }.forEach { selection.add(it.id) }
        primary = selection.lastOrNull(); selectMode = selection.size > 1
        commit()
    }

    /**
     * The layers to show and export: compound clips replaced by what's inside them, placed and
     * trimmed to the compound's window (compounds inside compounds too). Inside layers get
     * stand-in ids (negative), so the real ones never clash.
     */
    fun renderLayers(): List<Layer> = flattenAll(layers)

    // ---------- markers ----------

    /**
     * Add a marker at [t] — on the selected clip if one is selected and under the playhead,
     * otherwise on the timeline. If there's already a marker there (within a frame), remove it.
     */
    fun toggleMarker(t: Long) {
        val tol = frameToMs(1, fps) / 2 + 1
        val clip = selected?.takeIf { it.activeAt(t) || it.endMs == t }
        if (clip != null) {
            val lt = t - clip.startMs
            val hit = clip.markers.firstOrNull { kotlin.math.abs(it - lt) <= tol }
            update(clip.id) { it.copy(markers = if (hit != null) it.markers - hit else (it.markers + lt).sorted()) }
        } else {
            val hit = markers.firstOrNull { kotlin.math.abs(it - t) <= tol }
            if (hit != null) markers.remove(hit) else { markers.add(t); markers.sort() }
        }
        commit()
    }

    /** Every marker's place on the timeline: timeline markers and clip markers (inside their clips). */
    fun markerTimes(except: Set<Long> = emptySet()): List<Long> =
        markers + layers.filter { it.id !in except }.flatMap { l ->
            l.markers.filter { it in 0..l.durationMs }.map { l.startMs + it }
        }

    // ---------- selecting several at once ----------

    /** Clips you'd pick by hand: everything except sound that's linked to a clip. */
    private fun pickable() = layers.filter { !(it.parentId != null && it.linked) }

    /** Select every clip starting at or after [fromMs] (after = true), or at or before it. */
    fun selectFrom(fromMs: Long, after: Boolean) {
        val ids = pickable().filter { if (after) it.startMs >= fromMs else it.startMs <= fromMs }.map { it.id }
        selectOnly(ids)
    }

    fun selectAll() = selectOnly(pickable().map { it.id })

    private fun selectOnly(ids: List<Long>) {
        val keep = primary?.takeIf { it in ids }
        selection.clear(); selection.addAll(ids)
        primary = keep ?: ids.lastOrNull()
        selectMode = true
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

    /** Show/hide a whole track (or, [sound] = true, the sound under a picture track). */
    fun toggleLaneVisible(laneId: Long, sound: Boolean = false) {
        if (sound) {
            val kids = soundIn(laneId)
            val on = kids.none { it.visible }
            kids.forEach { k -> update(k.id) { it.copy(visible = on) } }
        } else {
            val i = lanes.indexOfFirst { it.id == laneId }
            if (i < 0) return
            val on = !lanes[i].visible
            lanes[i] = lanes[i].copy(visible = on)
            clipsIn(laneId).forEach { c -> update(c.id) { it.copy(visible = on) } }
        }
        commit()
    }

    /** Link (or unlink) all the sound under a picture track to its clips. */
    fun setLaneLinked(laneId: Long, linked: Boolean) {
        soundIn(laneId).forEach { k -> update(k.id) { it.copy(linked = linked) } }
        commit()
    }

    fun laneLinked(laneId: Long) = soundIn(laneId).let { k -> k.isNotEmpty() && k.all { it.linked } }

    // ---------- trim mode (DaVinci-style) ----------
    //
    // Drags in trim mode work from a snapshot taken when the finger went down ([orig]), so
    // each frame of the drag is recomputed cleanly from where things started.

    /** A clip's attached audio that's still in step with it (same start, same source point). */
    private fun syncedChildren(orig: List<Layer>, l: Layer): List<Layer> {
        val tol = frameToMs(1, fps)
        return orig.filter {
            it.parentId == l.id && it.linked && kotlin.math.abs(it.startMs - l.startMs) <= tol &&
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
        val sourced = l.hasSource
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
        if (!l.hasSource) return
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

    /** Show/hide the sound row under a picture track. */
    fun toggleLaneAudio(laneId: Long) {
        val i = lanes.indexOfFirst { it.id == laneId }
        if (i < 0) return
        lanes[i] = lanes[i].copy(audioOpen = !lanes[i].audioOpen)
        commit()
    }

    /** Old name: show/hide the sound row of the track this clip is on. */
    fun toggleAudioOpen(id: Long) = find(id)?.let { toggleLaneAudio(laneOf(it)) }

    /** Move a track up (-1) or down (+1) among tracks of its kind. Committed when the drag ends. */
    fun moveLane(laneId: Long, delta: Int) {
        val i = lanes.indexOfFirst { it.id == laneId }
        val j = i + delta
        if (i < 0 || j !in lanes.indices || lanes[j].audio != lanes[i].audio) return
        val a = lanes[i]; lanes[i] = lanes[j]; lanes[j] = a
        normalize()
    }

    /** Old name: move the track this clip is on. */
    fun moveRow(id: Long, delta: Int) = find(id)?.let { moveLane(laneOf(it), delta) }
}

private fun Int.even() = this - (this % 2)

/** Shortest a clip can be trimmed to. */
const val MIN_CLIP_MS = 100L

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

/** Replace compound clips with their insides, recursively (see EditorState.renderLayers). */
internal fun flattenAll(list: List<Layer>): List<Layer> {
    if (list.none { it.kind == LayerKind.COMPOUND }) return list
    val out = ArrayList<Layer>()
    for (l in list) {
        if (l.kind != LayerKind.COMPOUND) { out += l; continue }
        if (!l.visible) continue
        out += flattenAll(unfold(l) { inner -> -(l.id * 1_000_003L + inner) })
    }
    return out
}

/**
 * A compound's insides on the outer timeline: shifted to where the compound is, cut to its
 * trimmed window (frames/keys/markers kept in step), with ids from [newId] (given the old id).
 */
internal fun unfold(c: Layer, newId: (Long) -> Long): List<Layer> {
    val ids = HashMap<Long, Long>()
    fun idOf(old: Long) = ids.getOrPut(old) { newId(old) }
    val result = ArrayList<Layer>()
    for (il in c.inner) {
        val start = c.startMs + il.startMs - c.sourceInMs
        val s = maxOf(start, c.startMs)
        val e = minOf(start + il.durationMs, c.endMs)
        if (e <= s) continue
        val cut = s - start
        result += il.copy(
            id = idOf(il.id),
            startMs = s, durationMs = e - s,
            sourceInMs = if (il.hasSource) il.sourceInMs + cut else il.sourceInMs,
            parentId = il.parentId?.let(::idOf),
            visible = il.visible,
        ).shiftKeys(-cut)
    }
    // drop sound whose clip fell outside the window
    val kept = result.map { it.id }.toSet()
    return result.filter { it.parentId == null || it.parentId in kept }
}
