package com.kiiyba.editor.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.kiiyba.editor.Row
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.EditorState
import com.kiiyba.editor.Layer
import com.kiiyba.editor.LayerKind
import com.kiiyba.editor.PreviewEngine
import com.kiiyba.editor.keyTimes
import com.kiiyba.editor.Waveforms
import com.kiiyba.editor.peakAt
import com.kiiyba.editor.snapToFrame
import com.kiiyba.editor.frameToMs
import com.kiiyba.editor.formatTimecode
import com.kiiyba.editor.shiftKeys
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private val RowH = 46.dp
internal const val ROW_SCALE_MIN = 0.65f // ~30 dp rows
internal const val ROW_SCALE_MAX = 2.2f  // ~100 dp rows
private val LabelW = 116.dp
private val RulerH = 30.dp
private const val MIN_LEN_MS = 100L

/**
 * AE-style timeline: one row per layer, time running left to right.
 *  - drag a bar sideways to move it in time (snaps to the playhead and other layers' edges)
 *  - drag a selected bar's edges to trim
 *  - drag a row's label up/down to reorder (higher = in front)
 *  - pinch to zoom, swipe to scroll, drag the ruler to scrub
 */
@UnstableApi
@Composable
fun Timeline(
    state: EditorState,
    engine: PreviewEngine,
    modifier: Modifier = Modifier,
    onTapOutsidePanel: () -> Unit = {},   // single taps on layers / empty space
    trimMode: Boolean = false,             // DaVinci-style: edges ripple, middle slips
    header: (@Composable () -> Unit)? = null, // top-left corner (default: the timecode)
    onOpenLayer: () -> Unit = {},          // double tap on a layer
) {
    // Double-tap detection done by hand so a single tap selects instantly
    // (the built-in double-tap detector delays every single tap by ~300 ms).
    var lastTapId by remember { mutableStateOf<Long?>(null) }
    var lastTapAt by remember { mutableStateOf(0L) }
    fun tapLayer(id: Long) {
        if (state.selectMode) { state.togglePick(id); return } // select mode: taps toggle (whole groups)
        val now = android.os.SystemClock.uptimeMillis()
        if (lastTapId == id && now - lastTapAt < 350) {
            state.pick(id); onOpenLayer(); lastTapId = null
        } else {
            state.pick(id); onTapOutsidePanel(); lastTapId = id; lastTapAt = now
        }
    }

    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    // Row height: pinch vertically to make rows taller/shorter (1 = 46 dp).
    var rowScale by rememberSaveable { mutableFloatStateOf(1f) }
    val rowH = RowH * rowScale
    val rowHpx = with(density) { rowH.toPx() }
    val rowHNow by rememberUpdatedState(rowHpx)
    val labelWpx = with(density) { LabelW.toPx() }
    val rulerHpx = with(density) { RulerH.toPx() }
    val snapPx = with(density) { 12.dp.toPx() }

    var zoom by rememberSaveable { mutableStateOf<Float?>(null) } // px per ms; null = fit to width
    var scrollX by rememberSaveable { mutableFloatStateOf(0f) }
    var scrollY by rememberSaveable { mutableFloatStateOf(0f) }
    var draggingRow by remember { mutableStateOf<Long?>(null) }
    var dragRowOffset by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(modifier.background(Palette.Bg)) {
        val trackW = constraints.maxWidth - labelWpx
        val areaH = constraints.maxHeight - rulerHpx
        val total = max(state.totalMs, 3000L)
        val fit = trackW / (total * 1.12f)
        val px = zoom ?: fit
        val maxScrollX = max(0f, total * px - trackW * 0.6f)
        val rows = state.rows() // tracks, each with its sound row under it when open
        val maxScrollY = max(0f, (rows.size + 1) * rowHpx - areaH)
        if (scrollX > maxScrollX) scrollX = maxScrollX
        if (scrollY > maxScrollY) scrollY = maxScrollY

        val pxNow by rememberUpdatedState(px)
        val maxX by rememberUpdatedState(maxScrollX)
        // Gesture handlers are set up once, so they must read these live, not the first values.
        val fitNow by rememberUpdatedState(fit)
        val trackWNow by rememberUpdatedState(trackW)
        val totalNow by rememberUpdatedState(total)
        val maxY by rememberUpdatedState(maxScrollY)

        fun xToMs(x: Float) = ((x + scrollX) / pxNow).toLong()

        // Follow the playhead while playing, a page at a time.
        LaunchedEffect(Unit) {
            snapshotFlow { engine.playhead }.collect { t ->
                if (engine.playing) {
                    val x = t * pxNow - scrollX
                    if (x > trackWNow * 0.92f || x < 0) scrollX = (t * pxNow - trackWNow * 0.15f).coerceIn(0f, maxX)
                }
            }
        }

        val hScroll = rememberScrollableState { d ->
            val old = scrollX; scrollX = (scrollX - d).coerceIn(0f, maxX); old - scrollX
        }
        val vScroll = rememberScrollableState { d ->
            val old = scrollY; scrollY = (scrollY - d).coerceIn(0f, maxY); old - scrollY
        }

        /**
         * Snap a time to nearby edges/the playhead; returns the adjustment in ms (0 if none).
         * [ignore] = everything moving in this drag, and [playheadAt] = where the playhead was
         * when the drag began. (Snapping to things that move with the finger, like a clip's own
         * audio or a playhead that follows the trim, made edits stick in place.)
         */
        fun snapDelta(times: List<Long>, ignore: Set<Long>, playheadAt: Long, among: List<Layer> = state.layers): Long {
            val candidates = buildList {
                add(0L); add(playheadAt)
                among.forEach { if (it.id !in ignore) { add(it.startMs); add(it.endMs) } }
                addAll(state.markerTimes(except = ignore)) // markers are snap points too
            }
            val limit = snapPx / pxNow
            var best: Long? = null
            for (t in times) for (c in candidates) {
                val d = c - t
                if (abs(d) <= limit && (best == null || abs(d) < abs(best))) best = d
            }
            return best ?: 0L
        }

        var lastSnapped by remember { mutableStateOf(false) }
        fun tick(snapped: Boolean) {
            if (snapped && !lastSnapped) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            lastSnapped = snapped
        }

        Column(Modifier.fillMaxSize()) {
            // ---------- Ruler ----------
            Row(Modifier.height(RulerH).fillMaxWidth()) {
                Box(
                    Modifier.width(LabelW).fillMaxHeight().background(Palette.Surface),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (header != null) header() else PlayheadClock(state, engine, Modifier.padding(start = 12.dp))
                }
                Ruler(
                    px = px, scrollX = scrollX, fps = state.fps, markers = state.markers,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown()
                                engine.pause()
                                engine.seek(xToMs(down.position.x))
                                down.consume()
                                do {
                                    val e = awaitPointerEvent()
                                    e.changes.forEach {
                                        if (it.pressed) { engine.seek(xToMs(it.position.x)); it.consume() }
                                    }
                                } while (e.changes.any { it.pressed })
                            }
                        },
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))

            // ---------- Rows ----------
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .scrollable(hScroll, Orientation.Horizontal)
                    .scrollable(vScroll, Orientation.Vertical)
                    .pointerInput(Unit) { // two-finger pinch: spread sideways = zoom time, up/down = row height
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var cur = -1f // this gesture's time zoom, kept here so fast events don't use a stale value
                            var curRow = -1f
                            val minSpan = 48.dp.toPx() // an axis the fingers barely spread along is ignored (too jumpy)
                            do {
                                val e = awaitPointerEvent()
                                val pressed = e.changes.filter { it.pressed && it.previousPressed }
                                if (pressed.size >= 2) {
                                    fun span(sel: (Offset) -> Float, now: Boolean): Float {
                                        val v = pressed.map { sel(if (now) it.position else it.previousPosition) }
                                        return v.max() - v.min()
                                    }
                                    val sx0 = span({ it.x }, false); val sx1 = span({ it.x }, true)
                                    val sy0 = span({ it.y }, false); val sy1 = span({ it.y }, true)
                                    val zx = if (sx0 > minSpan && sx1 > minSpan) sx1 / sx0 else 1f
                                    val zy = if (sy0 > minSpan && sy1 > minSpan) sy1 / sy0 else 1f
                                    if (zx != 1f) {
                                        val tw = trackWNow; val f = fitNow
                                        if (cur < 0f) cur = zoom ?: f
                                        // Zoom around the playhead: it stays put on screen
                                        // (or is brought to the middle if it was off-screen).
                                        val ph = engine.playhead.toFloat()
                                        val onScreen = ph * cur - scrollX
                                        val anchor = if (onScreen in 0f..tw) onScreen else tw / 2f
                                        val newPx = (cur * zx).coerceIn(f * 0.5f, max(1.5f, f))
                                        cur = newPx
                                        zoom = newPx
                                        scrollX = (ph * newPx - anchor).coerceIn(0f, max(0f, totalNow * newPx - tw * 0.6f))
                                    }
                                    if (zy != 1f) {
                                        if (curRow < 0f) curRow = rowScale
                                        val old = curRow
                                        curRow = (curRow * zy).coerceIn(ROW_SCALE_MIN, ROW_SCALE_MAX)
                                        // keep the rows between the fingers under the fingers
                                        val cy = pressed.map { it.position.y }.average().toFloat()
                                        scrollY = ((scrollY + cy) * (curRow / old) - cy).coerceAtLeast(0f)
                                        rowScale = curRow
                                    }
                                    e.changes.forEach { it.consume() }
                                }
                            } while (e.changes.any { it.pressed })
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures {
                            // In select mode only tapping a layer again deselects it.
                            if (!state.selectMode) state.selectedId = null
                            onTapOutsidePanel()
                        }
                    },
            ) {
                // empty-row backdrop so the label column reads as one strip
                Box(Modifier.width(LabelW).fillMaxHeight().background(Palette.Surface))

                if (state.layers.isEmpty()) {
                    Text(
                        "Add a clip from the sidebar  ›",
                        color = Palette.TextLo, fontSize = 14.sp,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }

                // Each clip's drag handlers: move (in time, and up/down between tracks),
                // trim its ends, or in trim mode slip and ripple-trim.
                fun gesturesFor(layer: Layer): Triple<Modifier, Modifier, Modifier> {
                    val barDrag = if (trimMode) Modifier.pointerInput(layer.id, "slip") {
                        // Trim mode: slide the middle to SLIP (same place, different frames).
                        var orig = emptyList<Layer>()
                        var acc = 0f
                        detectHorizontalDragGestures(
                            onDragStart = {
                                state.selectedId = layer.id; orig = state.layers.toList(); acc = 0f
                                engine.pause(); engine.beginScrub(layer.id)
                            },
                            onDragEnd = { engine.endScrub() },
                            onDragCancel = { engine.endScrub() },
                        ) { change, dx ->
                            change.consume()
                            acc += dx
                            // finger right = the picture moves right = earlier frames come into view
                            state.slip(orig, layer.id, -(acc / pxNow).toLong())
                            state.find(layer.id)?.let { l ->
                                val at = if (l.activeAt(engine.playhead)) engine.playhead - l.startMs else 0L
                                engine.scrubTo(l, l.sourceInMs + at)
                            }
                        }
                    } else Modifier.pointerInput(layer.id) {
                        var origStart = 0L
                        var group = emptyMap<Long, Long>()
                        var acc = 0f
                        var accY = 0f
                        var playheadAt = 0L
                        detectDragGestures(
                            onDragStart = {
                                // Dragging a selected clip moves every selected clip together,
                                // with whatever is linked to them.
                                if (!state.isSelected(layer.id)) state.pick(layer.id)
                                group = state.withLinked(state.selection).mapNotNull { id -> state.find(id)?.let { id to it.startMs } }.toMap()
                                origStart = state.find(layer.id)?.startMs ?: 0L
                                playheadAt = engine.playhead
                                acc = 0f; accY = 0f
                            },
                            onDragEnd = { state.commit() },
                            onDragCancel = { state.commit() },
                        ) { change, drag ->
                            change.consume()
                            acc += drag.x
                            accY += drag.y
                            // up/down past most of a row: hop to the next track (if there's room)
                            val hop = rowHNow * 0.6f
                            if (accY > hop || accY < -hop) {
                                val step = if (accY > 0) 1 else -1
                                if (state.moveToLane(group.keys, step)) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                accY -= step * rowHNow
                            }
                            val l = state.find(layer.id) ?: return@detectDragGestures
                            val raw = (origStart + acc / pxNow).toLong()
                            val s = snapDelta(listOf(raw, raw + l.durationMs), group.keys, playheadAt)
                            tick(s != 0L)
                            state.moveGroup(group, snapToFrame(max(0L, raw + s), state.fps) - origStart)
                        }
                    }
                    val leftHandle = if (trimMode) Modifier.pointerInput(layer.id, "rippleHead") {
                        var orig = emptyList<Layer>()
                        var acc = 0f
                        detectHorizontalDragGestures(
                            onDragStart = { orig = state.layers.toList(); acc = 0f; engine.pause(); engine.beginScrub(layer.id) },
                            onDragEnd = { engine.endScrub() },
                            onDragCancel = { engine.endScrub() },
                        ) { change, dx ->
                            change.consume()
                            acc += dx
                            state.rippleTrim(orig, layer.id, head = true, requestedMs = (acc / pxNow).toLong())
                            state.find(layer.id)?.let { l -> engine.scrubTo(l, l.sourceInMs) } // new first frame
                        }
                    } else Modifier.pointerInput(layer.id) {
                        var orig = emptyList<Layer>()
                        var acc = 0f
                        var playheadAt = 0L
                        detectHorizontalDragGestures(
                            onDragStart = {
                                orig = state.layers.toList(); acc = 0f; playheadAt = engine.playhead
                                if (state.find(layer.id)?.kind == LayerKind.VIDEO) { engine.pause(); engine.beginScrub(layer.id) }
                            },
                            onDragEnd = { engine.endScrub(); state.commit() },
                            onDragCancel = { engine.endScrub(); state.commit() },
                        ) { change, dx ->
                            change.consume()
                            acc += dx
                            val o = orig.firstOrNull { it.id == layer.id } ?: return@detectHorizontalDragGestures
                            val raw = (o.startMs + acc / pxNow).toLong()
                            val s = snapDelta(listOf(raw), state.withLinked(listOf(o.id)), playheadAt)
                            tick(s != 0L)
                            // the clip and its linked sound trim together
                            state.trim(orig, o.id, head = true, edgeMs = raw + s)
                            if (o.kind == LayerKind.VIDEO) state.find(o.id)?.let { l -> engine.scrubTo(l, l.sourceInMs) } // new first frame
                        }
                    }
                    val rightHandle = if (trimMode) Modifier.pointerInput(layer.id, "rippleTail") {
                        var orig = emptyList<Layer>()
                        var acc = 0f
                        var playheadAt = 0L
                        detectHorizontalDragGestures(
                            onDragStart = {
                                orig = state.layers.toList(); acc = 0f; playheadAt = engine.playhead
                                engine.pause(); engine.beginScrub(layer.id)
                            },
                            onDragEnd = { engine.endScrub() },
                            onDragCancel = { engine.endScrub() },
                        ) { change, dx ->
                            change.consume()
                            acc += dx
                            val o = orig.firstOrNull { it.id == layer.id } ?: return@detectHorizontalDragGestures
                            // snap the new end to things that stay put (not this clip, its
                            // audio, or the layers that ripple along after it)
                            val still = orig.filter { it.id != o.id && it.parentId != o.id && it.startMs < o.endMs }
                            val raw = (o.endMs + acc / pxNow).toLong()
                            val s = snapDelta(listOf(raw), emptySet(), playheadAt, still)
                            tick(s != 0L)
                            state.rippleTrim(orig, layer.id, head = false, requestedMs = raw + s - o.endMs)
                            state.find(layer.id)?.let { l -> engine.scrubTo(l, l.sourceInMs + l.durationMs - frameToMs(1, state.fps)) } // new last frame
                        }
                    } else Modifier.pointerInput(layer.id) {
                        var orig = emptyList<Layer>()
                        var acc = 0f
                        var playheadAt = 0L
                        detectHorizontalDragGestures(
                            onDragStart = {
                                orig = state.layers.toList(); acc = 0f; playheadAt = engine.playhead
                                if (state.find(layer.id)?.kind == LayerKind.VIDEO) { engine.pause(); engine.beginScrub(layer.id) }
                            },
                            onDragEnd = { engine.endScrub(); state.commit() },
                            onDragCancel = { engine.endScrub(); state.commit() },
                        ) { change, dx ->
                            change.consume()
                            acc += dx
                            val o = orig.firstOrNull { it.id == layer.id } ?: return@detectHorizontalDragGestures
                            val raw = (o.endMs + acc / pxNow).toLong()
                            val s = snapDelta(listOf(raw), state.withLinked(listOf(o.id)), playheadAt)
                            tick(s != 0L)
                            state.trim(orig, o.id, head = false, edgeMs = raw + s)
                            if (o.kind == LayerKind.VIDEO) state.find(o.id)?.let { l ->
                                engine.scrubTo(l, l.sourceInMs + l.durationMs - frameToMs(1, state.fps)) // new last frame
                            }
                        }
                    }
                    return Triple(barDrag, leftHandle, rightHandle)
                }

                val pictureLanes = state.lanes.count { !it.audio }
                // where each row is right now (animated), for drawing the clips on it
                val rowY = HashMap<Pair<Long, Boolean>, () -> Float>()
                // Rows are emitted in a fixed order and placed by their index, so dragging a
                // track's label to reorder it doesn't drop the drag when the order changes.
                val indexOf = rows.withIndex().associate { (i, r) -> (r.lane.id to r.sound) to i }
                for (row in rows.sortedWith(compareBy({ it.lane.id }, { it.sound }))) {
                    val index = indexOf[row.lane.id to row.sound]!!
                    val ln = row.lane
                    // DaVinci-style names: V1 is the bottom picture track, A1 the top audio track
                    val name = when {
                        row.sound -> "Audio"
                        ln.audio -> "A${state.lanes.filter { it.audio }.indexOfFirst { it.id == ln.id } + 1}"
                        else -> "V${pictureLanes - state.lanes.indexOfFirst { it.id == ln.id }}"
                    }
                    key(ln.id, row.sound) {
                        val target = index * rowHpx
                        val animY by animateFloatAsState(
                            target, spring(stiffness = Spring.StiffnessMediumLow), label = "rowY",
                        )
                        val dragged = draggingRow == ln.id
                        rowY[ln.id to row.sound] = { if (dragged) target + dragRowOffset else animY }
                        val y = if (dragged && !row.sound) target + dragRowOffset else animY
                        val clips = if (row.sound) state.soundIn(ln.id) else state.clipsIn(ln.id)
                        LaneRow(
                            row = row,
                            name = name,
                            index = index,
                            highlighted = clips.any { state.isSelected(it.id) },
                            visible = if (row.sound) clips.any { it.visible } else ln.visible,
                            hasSound = !row.sound && !ln.audio && state.soundIn(ln.id).isNotEmpty(),
                            linked = row.sound && state.laneLinked(ln.id),
                            rowH = rowH,
                            modifier = Modifier.offset { IntOffset(0, (y - scrollY).roundToInt()) },
                            onLabelTap = { if (!row.sound && !ln.audio) state.toggleLaneAudio(ln.id) },
                            onToggleVisible = { state.toggleLaneVisible(ln.id, sound = row.sound) },
                            onToggleLink = { state.setLaneLinked(ln.id, !state.laneLinked(ln.id)) },
                            labelDrag = if (row.sound) Modifier else Modifier.pointerInput(ln.id) {
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        draggingRow = ln.id; dragRowOffset = 0f
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                    },
                                    onDragEnd = { draggingRow = null; dragRowOffset = 0f; state.commit() },
                                    onDragCancel = { draggingRow = null; dragRowOffset = 0f; state.commit() },
                                ) { change, dy ->
                                    change.consume()
                                    dragRowOffset += dy
                                    // reorder among tracks of the same kind (its sound row travels with it)
                                    val i = state.lanes.indexOfFirst { it.id == ln.id }
                                    if (dragRowOffset > rowHNow / 2) {
                                        val before = state.lanes.toList()
                                        state.moveLane(ln.id, +1)
                                        if (state.lanes.toList() != before) dragRowOffset -= rowHNow
                                    } else if (dragRowOffset < -rowHNow / 2 && i > 0) {
                                        val before = state.lanes.toList()
                                        state.moveLane(ln.id, -1)
                                        if (state.lanes.toList() != before) dragRowOffset += rowHNow
                                    }
                                }
                            },
                        )
                    }
                }

                // The clips, all in one flat list (not inside their rows) so a clip keeps its
                // gesture going while it's dragged from one track to another.
                Box(Modifier.fillMaxSize().padding(start = LabelW).clipToBounds()) {
                    // (in a fixed order: if a clip changed place in this list mid-drag, as
                    // happens when it hops track, its drag would be dropped)
                    for (layer in state.layers.sortedBy { it.id }) {
                        val laneId = state.laneOf(layer)
                        val sound = layer.parentId != null
                        val yOf = rowY[laneId to sound] ?: continue // e.g. sound row closed
                        key(layer.id) {
                            val (barDrag, leftHandle, rightHandle) = gesturesFor(layer)
                            Box(
                                Modifier
                                    .offset { IntOffset(0, (yOf() - scrollY).roundToInt()) }
                                    .height(rowH)
                                    .fillMaxWidth()
                            ) {
                                ClipBar(
                                    layer = layer,
                                    selected = state.isSelected(layer.id),
                                    trimMode = trimMode,
                                    px = px,
                                    scrollX = scrollX,
                                    trackWidth = trackW,
                                    onSelect = { tapLayer(layer.id) },
                                    onLongPress = {
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        state.enterSelectMode(layer.id)
                                    },
                                    barDrag = barDrag, leftHandle = leftHandle, rightHandle = rightHandle,
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---------- Playhead ----------
        Canvas(Modifier.fillMaxSize()) {
            val x = labelWpx + engine.playhead * px - scrollX
            if (x >= labelWpx - 1) {
                drawLine(Palette.Accent, Offset(x, rulerHpx * 0.25f), Offset(x, size.height), 2.dp.toPx())
                val w = 10.dp.toPx()
                drawRoundRect(
                    Palette.Accent, Offset(x - w / 2, 3.dp.toPx()), Size(w, rulerHpx * 0.42f),
                    CornerRadius(3.dp.toPx()),
                )
            }
        }
    }
}

/** One timeline row: the label on the left, and the track with its clips. */
@Composable
private fun LaneRow(
    row: Row,
    name: String,
    index: Int,
    highlighted: Boolean,
    visible: Boolean,
    hasSound: Boolean,
    linked: Boolean,
    rowH: androidx.compose.ui.unit.Dp,
    modifier: Modifier,
    onLabelTap: () -> Unit,
    onToggleVisible: () -> Unit,
    onToggleLink: () -> Unit,
    labelDrag: Modifier,
) {
    val color = if (row.sound || row.lane.audio) Palette.Audio else Palette.Video
    Row(modifier.height(rowH).fillMaxWidth()) {
        // ----- label -----
        Row(
            Modifier
                .width(LabelW)
                .fillMaxHeight()
                .background(if (highlighted) Palette.SurfaceHi else Palette.Surface)
                .pointerInput(row) { detectTapGestures(onTap = { onLabelTap() }) }
                .then(labelDrag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (row.sound) Spacer(Modifier.width(14.dp)) // indent under its track
            Box(Modifier.width(3.dp).fillMaxHeight().padding(vertical = 10.dp).background(color.copy(alpha = if (highlighted) 1f else 0.5f)))
            Box(
                Modifier
                    .size(minOf(36.dp, rowH))
                    .pointerInput(row) { detectTapGestures { onToggleVisible() } },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(
                    if (visible) Glyph.EYE else Glyph.EYE_OFF,
                    tint = if (visible) Palette.TextLo else Palette.Line, size = 16.dp,
                )
            }
            Text(
                name,
                color = if (highlighted) Palette.TextHi else Palette.TextLo,
                fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 4.dp),
            )
            if (row.sound) {
                // link: the sound moves, trims, splits and deletes with its clips
                Box(
                    Modifier
                        .size(minOf(34.dp, rowH))
                        .semantics { contentDescription = if (linked) "Unlink sound" else "Link sound" }
                        .pointerInput(row) { detectTapGestures { onToggleLink() } },
                    contentAlignment = Alignment.Center,
                ) {
                    GlyphIcon(if (linked) Glyph.LINK else Glyph.UNLINK, tint = if (linked) Palette.Audio else Palette.TextLo, size = 17.dp)
                }
                Spacer(Modifier.width(4.dp))
            }
            if (hasSound) { // chevron: tap the label to show/hide the track's sound
                Text(if (row.lane.audioOpen) "▾" else "▸", color = Palette.Audio, fontSize = 12.sp, modifier = Modifier.padding(end = 8.dp))
            }
        }
        // ----- track -----
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .background(if (index % 2 == 0) Palette.Bg else Palette.RowAlt)
        )
    }
}

/** One clip on a track. */
@Composable
private fun ClipBar(
    layer: Layer,
    selected: Boolean,
    trimMode: Boolean,
    px: Float,
    scrollX: Float,
    trackWidth: Float,
    onSelect: () -> Unit,
    onLongPress: () -> Unit,
    barDrag: Modifier,
    leftHandle: Modifier,
    rightHandle: Modifier,
) {
    val density = LocalDensity.current
    val color = when (layer.kind) {
        LayerKind.VIDEO -> Palette.Video
        LayerKind.TEXT -> Palette.Text
        LayerKind.AUDIO -> Palette.Audio
        LayerKind.ADJUST -> Palette.Adjust
        LayerKind.COMPOUND -> Palette.Compound
    }
    val x = layer.startMs * px - scrollX
    // Only lay out the part of the bar near the screen. A bar wider than the track
    // used to get squashed to the track's width (so long clips looked short and the
    // end handle sat in the wrong place); very long bars could also exceed the
    // maximum size a layout allows.
    val pad = with(density) { 48.dp.toPx() }
    val fullW = layer.durationMs * px
    if (x + fullW < -pad || x > trackWidth + pad) return // off screen: nothing to draw
    val left = max(x, -pad)
    val right = kotlin.math.min(x + fullW, trackWidth + pad).coerceAtLeast(left + 1f)
    val shift = left - x // how much of the bar's start is cut off
    val showLeftEnd = shift <= 0.5f
    val showRightEnd = x + fullW <= right + 0.5f
    val w = with(density) { (right - left).toDp() }
    val shape = RoundedCornerShape(
        topStart = if (showLeftEnd) 7.dp else 0.dp, bottomStart = if (showLeftEnd) 7.dp else 0.dp,
        topEnd = if (showRightEnd) 7.dp else 0.dp, bottomEnd = if (showRightEnd) 7.dp else 0.dp,
    )
    Box(
        Modifier
            .offset { IntOffset(left.roundToInt(), 0) }
            .wrapContentWidth(Alignment.Start, unbounded = true)
            .requiredWidth(w)
            .fillMaxHeight()
            .padding(vertical = 7.dp)
            .clip(shape)
            .background(color.copy(alpha = if (layer.visible) 0.88f else 0.25f))
            .then(if (selected) Modifier.border(1.5.dp, Color.White, shape) else Modifier)
            .pointerInput(layer.id) { detectTapGestures(onTap = { onSelect() }, onLongPress = { onLongPress() }) }
            .then(barDrag),
    ) {
        if (layer.kind == LayerKind.AUDIO && layer.uri != null) {
            Waveform(layer, px, shift = shift, visibleFrom = -left, visibleTo = trackWidth - left)
        }
        if (layer.group != 0L || layer.markers.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                // grouped: a stripe along the top, one colour per group
                if (layer.group != 0L) {
                    drawRect(groupColour(layer.group), size = androidx.compose.ui.geometry.Size(size.width, 3.dp.toPx()))
                }
                // clip markers: little flags hanging from the top edge
                val m = 5.dp.toPx()
                layer.markers.forEach { t ->
                    val mx = t * px - shift
                    if (mx in -m..size.width + m) {
                        drawPath(androidx.compose.ui.graphics.Path().apply {
                            moveTo(mx - m, 0f); lineTo(mx + m, 0f); lineTo(mx, m * 1.4f); close()
                        }, Palette.Marker)
                    }
                }
            }
        }
        Text(
            if (layer.kind == LayerKind.TEXT) layer.text else layer.name,
            color = Color.White.copy(alpha = 0.92f), fontSize = 12.sp,
            maxLines = 1, overflow = TextOverflow.Clip,
            modifier = Modifier.align(Alignment.CenterStart)
                // keep the name on screen when the bar starts off to the left
                .offset { IntOffset((-left).coerceAtLeast(0f).roundToInt(), 0) }
                .padding(horizontal = if (selected) 18.dp else 8.dp),
        )
        // keyframe markers
        val keys = layer.keyTimes()
        if (keys.isNotEmpty()) {
            Canvas(Modifier.fillMaxSize()) {
                val d = 4.dp.toPx()
                val y = size.height - d - 2.dp.toPx()
                keys.forEach { k ->
                    val kx = k * px - shift
                    if (kx in 0f..size.width) {
                        val path = androidx.compose.ui.graphics.Path().apply {
                            moveTo(kx, y - d); lineTo(kx + d, y); lineTo(kx, y + d); lineTo(kx - d, y); close()
                        }
                        drawPath(path, Color.White)
                    }
                }
            }
        }
        if (selected) {
            if (showLeftEnd) Handle(leftHandle.align(Alignment.CenterStart), trimMode)
            if (showRightEnd) Handle(rightHandle.align(Alignment.CenterEnd), trimMode)
        }
    }
}

@Composable
private fun Handle(modifier: Modifier, trimMode: Boolean = false) {
    // Trim mode handles are amber: they ripple (everything after moves with them).
    val c = if (trimMode) Palette.Text else Color.White
    Box(modifier.width(16.dp).fillMaxHeight().background(c.copy(alpha = if (trimMode) 0.35f else 0.18f)), contentAlignment = Alignment.Center) {
        Box(Modifier.width(2.dp).height(14.dp).clip(RoundedCornerShape(1.dp)).background(c))
    }
}

@Composable
private fun Ruler(px: Float, scrollX: Float, fps: Float, markers: List<Long>, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    Canvas(modifier.background(Palette.Surface)) {
        drawRuler(px, scrollX, measurer, fps)
        // timeline markers: flags along the bottom of the ruler
        val m = 6.dp.toPx()
        for (t in markers) {
            val x = t * px - scrollX
            if (x < -m || x > size.width + m) continue
            drawPath(androidx.compose.ui.graphics.Path().apply {
                moveTo(x - m, size.height - m * 1.6f); lineTo(x + m, size.height - m * 1.6f); lineTo(x, size.height); close()
            }, Palette.Marker)
        }
    }
}

private val RulerLabelStyle = TextStyle(color = Palette.TextLo, fontSize = 10.sp)

/** Tick marks + time labels. Separate from the composable so it can be tested on its own. */
internal fun DrawScope.drawRuler(px: Float, scrollX: Float, measurer: TextMeasurer, fps: Float = 30f) {
    // Zoomed in far enough: a tick for every frame.
    val frameW = 1000f / fps * px
    if (frameW >= 7.dp.toPx()) {
        var f = (scrollX / px * fps / 1000f).toLong()
        while (true) {
            val x = f * 1000f / fps * px - scrollX
            if (x > size.width) break
            drawLine(Palette.Line, Offset(x, size.height * 0.88f), Offset(x, size.height), 1.dp.toPx())
            f++
        }
    }
    val steps = longArrayOf(100, 250, 500, 1000, 2000, 5000, 10000, 15000, 30000, 60000)
    val major = steps.firstOrNull { it * px >= 64.dp.toPx() } ?: 60000L
    val minor = major / 5
    val showMinor = minor * px >= 7.dp.toPx()
    val unit = if (showMinor) minor else major
    val firstMs = (scrollX / px / unit).toLong() * unit
    val lastMs = ((scrollX + size.width) / px).toLong() + unit
    var t = firstMs
    while (t <= lastMs) {
        val x = t * px - scrollX
        val isMajor = t % major == 0L
        val h = if (isMajor) size.height * 0.38f else size.height * 0.18f
        drawLine(
            if (isMajor) Palette.TextLo else Palette.Line,
            Offset(x, size.height - h), Offset(x, size.height), 1.dp.toPx(),
        )
        // Measure first, then only draw labels that fit on screen. (Asking the text
        // drawer to lay out a label past the edge gives it negative space -> crash.)
        val lx = x + 4.dp.toPx()
        if (isMajor && lx >= 0f && lx < size.width) {
            val label = if (major < 1000) formatTime(t) else formatTime(t).substringBefore('.')
            val layout = measurer.measure(label, RulerLabelStyle)
            if (lx + layout.size.width <= size.width) drawText(layout, topLeft = Offset(lx, 3.dp.toPx()))
        }
        t += unit
    }
}


/** Its own small composable, so only this label redraws as the playhead moves. */
@UnstableApi
@Composable
private fun PlayheadClock(state: EditorState, engine: PreviewEngine, modifier: Modifier) {
    Text(formatTimecode(engine.playhead, state.fps), color = Palette.Accent, fontSize = 13.sp, modifier = modifier)
}

/** The sound's shape, drawn only for the part of the bar that's on screen. */
@Composable
private fun Waveform(layer: Layer, px: Float, shift: Float, visibleFrom: Float, visibleTo: Float) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val uri = layer.uri!!
    LaunchedEffect(uri) { Waveforms.request(context, uri, scope) }
    val peaks = Waveforms.get(uri) ?: return
    Canvas(Modifier.fillMaxSize()) {
        val mid = size.height / 2
        val step = 2.dp.toPx()
        var x = visibleFrom.coerceAtLeast(0f)
        val end = visibleTo.coerceAtMost(size.width)
        while (x < end) {
            val ms = layer.sourceInMs + ((x + shift) / px).toLong()
            val v = peaks.peakAt(ms) * (size.height * 0.42f)
            drawLine(Color.White.copy(alpha = 0.55f), Offset(x, mid - v), Offset(x, mid + v), step * 0.6f)
            x += step
        }
    }
}

/** A colour for each group, so neighbouring groups can be told apart. */
private fun groupColour(g: Long): Color {
    val hues = listOf(0xFFF2C94C, 0xFF56CCF2, 0xFFBB6BD9, 0xFF6FCF97, 0xFFF2994A, 0xFFEB5757)
    return Color(hues[(g % hues.size).toInt()])
}
