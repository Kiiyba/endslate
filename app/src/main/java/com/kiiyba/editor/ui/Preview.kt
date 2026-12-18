package com.kiiyba.editor.ui

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.LayoutInflater
import android.view.TextureView
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import com.kiiyba.editor.Blend
import com.kiiyba.editor.adjustmentsAbove
import com.kiiyba.editor.toAndroid255
import com.kiiyba.editor.xform
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.kiiyba.editor.EditorState
import com.kiiyba.editor.Layer
import com.kiiyba.editor.LayerKind
import com.kiiyba.editor.PreviewEngine
import com.kiiyba.editor.Prop
import com.kiiyba.editor.R
import com.kiiyba.editor.Proxies
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.width
import com.kiiyba.editor.local
import com.kiiyba.editor.track
import com.kiiyba.editor.formatTimecode
import androidx.compose.runtime.derivedStateOf
import com.kiiyba.editor.value
import kotlin.math.roundToInt

@UnstableApi
@Composable
fun PreviewPane(
    state: EditorState, engine: PreviewEngine, modifier: Modifier = Modifier,
    fullScreen: Boolean = false, onToggleFullScreen: () -> Unit = {},
) {
    Column(
        if (fullScreen) modifier.padding(8.dp)
        else modifier.padding(start = 2.dp, end = 6.dp, top = 6.dp, bottom = 4.dp) // the frame gets nearly all the space
    ) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            BoxWithConstraints(
                Modifier
                    .aspectRatio(state.canvasW.toFloat() / state.canvasH)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black)
                    // tap: play/pause · double-tap: full screen and back ·
                    // hold the left half to rewind, the right half to fast-forward (let go = pause)
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = { onToggleFullScreen() },
                            onLongPress = { at -> engine.startShuttle(forward = at.x > size.width / 2f) },
                            onPress = { tryAwaitRelease(); engine.stopShuttle() },
                        ) { engine.toggle() }
                    }
                    // Drag / pinch / twist with one or two fingers: moves, scales and
                    // rotates the selected layer. Keyframed props get a key at the playhead.
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, rotation ->
                            val sel = state.selected?.takeIf { it.kind != LayerKind.AUDIO && it.kind != LayerKind.COMPOUND } ?: return@detectTransformGestures
                            val t = engine.playhead
                            val lt = sel.local(t)
                            val w = size.width.toFloat(); val h = size.height.toFloat()
                            engine.pause()
                            state.setProp(sel.id, Prop.X, (sel.value(Prop.X, lt) + pan.x / w).coerceIn(0f, 1f), t)
                            state.setProp(sel.id, Prop.Y, (sel.value(Prop.Y, lt) + pan.y / h).coerceIn(0f, 1f), t)
                            if (zoom != 1f) state.setProp(sel.id, Prop.SCALE, (sel.value(Prop.SCALE, lt) * zoom).coerceIn(0.01f, 8f), t)
                            if (rotation != 0f) state.setProp(sel.id, Prop.ROTATION, sel.value(Prop.ROTATION, lt) + rotation, t)
                        }
                    },
            ) {
                val w = constraints.maxWidth.toFloat()
                val h = constraints.maxHeight.toFloat()
                // What's shown: the layers, with compound clips opened up into their insides.
                val shown by remember { derivedStateOf { state.renderLayers() } }
                fun findShown(id: Long) = shown.firstOrNull { it.id == id }

                // PERFORMANCE: nothing in this block reads the playhead directly. Per-frame
                // values are read inside graphicsLayer/offset lambdas, which re-run in the
                // cheap drawing stage instead of rebuilding the whole preview 60x a second.
                // Every layer is stacked in row order: the top row is drawn last (in front).
                // zIndex = how far up the stack a layer sits.
                fun zOf(id: Long?): Float {
                    val row = shown.indexOfFirst { it.id == id }
                    return if (row < 0) 0f else (shown.size - row).toFloat()
                }

                /**
                 * Position a clip's picture: its own movement, then that of any adjustment
                 * layers above it; blend mode and their colour go on the view's paint.
                 */
                fun androidx.compose.ui.graphics.GraphicsLayerScope.place(video: Layer, t: Long, look: LayerLook, minAlpha: Float) {
                    val vt = video.local(t)
                    val adj = adjustmentsAbove(shown, video.id, t, w, h)
                    val m = video.xform(vt, w, h).then(adj.move)
                    translationX = m.tx; translationY = m.ty
                    scaleX = m.s; scaleY = m.s
                    rotationZ = m.rot
                    var a = video.value(Prop.OPACITY, vt).coerceIn(0f, 1f)
                    if (!minAlpha.isNaN()) a = a.coerceAtLeast(minAlpha)
                    alpha = if (look.update(video.blend, adj.colour, a)) 1f else a
                }

                // One view per video player (see PreviewEngine). A player's picture shows only
                // while its clip is under the playhead and it has drawn a frame of it.
                for (slot in 0 until PreviewEngine.MAX_PLAYERS) {
                    val look = remember { LayerLook() }
                    AndroidView(
                        factory = { ctx ->
                            (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView)
                                .apply { player = engine.players[slot]; look.view = videoSurfaceView as? TextureView }
                        },
                        modifier = Modifier
                            .fillMaxSize()
                            .zIndex(zOf(engine.slotLayerId[slot]))
                            .graphicsLayer {
                                val shown = engine.slotActive[slot] && engine.slotReady[slot]
                                val video = engine.slotLayerId[slot]?.let { findShown(it) }
                                if (!shown || video == null) { alpha = 0f; return@graphicsLayer }
                                // being slipped/trimmed: the scrub picture stands in for it
                                if (engine.scrubLayerId == video.id && engine.scrubReady) { alpha = 0f; return@graphicsLayer }
                                place(video, engine.playhead, look, Float.NaN)
                            },
                    )
                }

                // Live frames while slipping or trimming a clip (see PreviewEngine.scrubTo).
                val scrubLook = remember { LayerLook() }
                AndroidView(
                    factory = { ctx ->
                        (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView)
                            .apply { player = engine.scrubPlayer; scrubLook.view = videoSurfaceView as? TextureView }
                    },
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(zOf(engine.scrubLayerId))
                        .graphicsLayer {
                            val video = engine.scrubLayerId?.let { findShown(it) }
                            if (video == null || !engine.scrubReady) { alpha = 0f; return@graphicsLayer }
                            place(video, engine.playhead, scrubLook, minAlpha = 0.35f) // always visible enough to aim
                        },
                )

                // shuttle speed, while holding
                if (engine.shuttle != 0f) {
                    Text(
                        (if (engine.shuttle < 0) "◀◀ " else "") + "${kotlin.math.abs(engine.shuttle).toInt()}×" + (if (engine.shuttle > 0) " ▶▶" else ""),
                        color = Color.White, fontSize = 14.sp,
                        modifier = Modifier
                            .align(if (engine.shuttle < 0) Alignment.CenterStart else Alignment.CenterEnd)
                            .zIndex(10_000f)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color.Black.copy(alpha = 0.55f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }

                if (state.layers.isEmpty()) {
                    Text("No clips yet", color = Palette.TextLo, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                }

                // Only rebuilt when a text layer appears/disappears, not every frame.
                val activeTexts by remember {
                    derivedStateOf {
                        shown.filter { it.kind == LayerKind.TEXT && it.activeAt(engine.playhead) }.asReversed()
                    }
                }
                activeTexts.forEach { layer ->
                    key(layer.id) {
                        PreviewText(layer, { engine.playhead }, { shown }, w, h, state.selectedId == layer.id, Modifier.zIndex(zOf(layer.id))) {
                            if (layer.id > 0) state.selectedId = layer.id // (not text inside a compound clip)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        // One plain line: timecode · 1080p · play, all the same small size.
        Row(Modifier.fillMaxWidth().height(24.dp), verticalAlignment = Alignment.CenterVertically) {
            PlayTime(state, engine, Modifier.weight(1f))
            ResolutionChip()
            SmallButton(Glyph.STEP_BACK) { engine.pause(); engine.seek(stepFrame(engine.playhead, state.fps, -1)) }
            SmallButton(if (engine.playing) Glyph.PAUSE else Glyph.PLAY) { engine.toggle() }
            SmallButton(Glyph.STEP_FWD) { engine.pause(); engine.seek(stepFrame(engine.playhead, state.fps, +1)) }
        }
    }
}

/**
 * Full / 1080p playback switch. Shown once there are 1080p copies (proxies) to switch to,
 * or while one is being made (with its progress).
 */
@UnstableApi
@Composable
private fun ResolutionChip() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val making = Proxies.states.values.firstOrNull { it.status == Proxies.Status.MAKING }
    if (!Proxies.anyReady && making == null) return
    val on = Proxies.useProxies
    Text(
        if (making != null && on) "1080p · ${making.progress}%" else if (on) "1080p" else "Full",
        color = if (on) Palette.Accent else Palette.TextLo, fontSize = 12.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable { Proxies.setUseProxies(context, !on) }
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** Its own small composable, so only this text redraws as the playhead moves. */
@UnstableApi
@Composable
private fun PlayTime(state: EditorState, engine: PreviewEngine, modifier: Modifier) {
    Text(
        "${formatTimecode(engine.playhead, state.fps)}  /  ${formatTimecode(engine.totalMs, state.fps)}",
        color = Palette.TextLo, fontSize = 12.sp, modifier = modifier,
    )
}

/**
 * Same maths as the exporter (size × scale, centred on x/y), so the preview matches the video.
 * The text is laid out once at its largest size; per-frame motion (position, scale, rotation,
 * fade, animated size) is applied in the cheap offset/graphicsLayer stages.
 */
@Composable
private fun PreviewText(
    layer: Layer, playhead: () -> Long, layers: () -> List<Layer>, w: Float, h: Float, selected: Boolean,
    modifier: Modifier, onSelect: () -> Unit,
) {
    val density = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    val sizeTrack = layer.track(Prop.TEXT_SIZE)
    val maxSize = (sizeTrack.keys.map { it.v } + sizeTrack.base).max().coerceAtLeast(0.001f)
    val fontPx = maxSize * w
    Text(
        text = layer.text,
        softWrap = false,
        style = TextStyle(
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = with(density) { fontPx.toSp() },
            shadow = Shadow(Color(0x99000000), Offset(0f, fontPx * 0.04f), fontPx * 0.08f),
        ),
        modifier = modifier
            .onSizeChanged { size = it }
            .offset {
                val t = playhead()
                val m = layer.xform(layer.local(t), w, h).then(adjustmentsAbove(layers(), layer.id, t, w, h).move)
                IntOffset((w / 2f + m.tx - size.width / 2f).roundToInt(), (h / 2f + m.ty - size.height / 2f).roundToInt())
            }
            .graphicsLayer {
                val t = playhead()
                val lt = layer.local(t)
                val m = layer.xform(lt, w, h).then(adjustmentsAbove(layers(), layer.id, t, w, h).move)
                val s = m.s * layer.value(Prop.TEXT_SIZE, lt) / maxSize
                scaleX = s; scaleY = s
                rotationZ = m.rot
                // with a blend mode or grade, the fade happens in the blended layer below instead
                val plain = layer.blend == Blend.NORMAL && adjustmentsAbove(layers(), layer.id, t, w, h).colour == null
                alpha = if (plain) layer.value(Prop.OPACITY, lt).coerceIn(0f, 1f) else 1f
            }
            .drawWithContent {
                val t = playhead()
                val colour = adjustmentsAbove(layers(), layer.id, t, w, h).colour
                if (layer.blend == Blend.NORMAL && colour == null) { drawContent(); return@drawWithContent }
                val paint = androidx.compose.ui.graphics.Paint().apply {
                    blendMode = layer.blend.compose()
                    alpha = layer.value(Prop.OPACITY, layer.local(t)).coerceIn(0f, 1f)
                    if (colour != null) colorFilter = androidx.compose.ui.graphics.ColorFilter.colorMatrix(
                        androidx.compose.ui.graphics.ColorMatrix(colour.toAndroid255())
                    )
                }
                val box = drawContext.size // (not the `size` above: that's the measured text size)
                val pad = box.height // room for the shadow
                drawIntoCanvas { c ->
                    c.saveLayer(androidx.compose.ui.geometry.Rect(-pad, -pad, box.width + pad, box.height + pad), paint)
                    drawContent()
                    c.restore()
                }
            }
            .then(if (selected) Modifier.border(1.dp, Palette.Accent.copy(alpha = 0.7f), RoundedCornerShape(3.dp)) else Modifier)
            .pointerInput(layer.id) { detectTapGestures { onSelect() } },
    )
}

/**
 * A clip view's blend mode and grade. Both go on the TextureView's "layer paint", which
 * Android applies when it draws the video onto whatever is below it. When the paint is in
 * use, it also carries the opacity (a faded Compose layer would be drawn on its own first,
 * and a blend mode would then only see transparency underneath).
 */
private class LayerLook {
    var view: TextureView? = null
    private var key: Any? = null

    /** Returns true if the paint is in use (and so is handling opacity). */
    fun update(blend: Blend, colour: FloatArray?, alpha: Float): Boolean {
        val needed = blend != Blend.NORMAL || colour != null
        val k = if (needed) Triple(blend, colour?.toList(), (alpha * 255).roundToInt()) else null
        if (k != key) {
            key = k
            view?.setLayerPaint(
                if (!needed) null else Paint().apply {
                    this.alpha = (alpha * 255).roundToInt()
                    blendMode = blend.android()
                    if (colour != null) colorFilter = ColorMatrixColorFilter(ColorMatrix(colour.toAndroid255()))
                }
            )
        }
        return needed
    }
}

private fun Blend.android(): android.graphics.BlendMode = when (this) {
    Blend.NORMAL -> android.graphics.BlendMode.SRC_OVER
    Blend.MULTIPLY -> android.graphics.BlendMode.MULTIPLY
    Blend.SCREEN -> android.graphics.BlendMode.SCREEN
    Blend.OVERLAY -> android.graphics.BlendMode.OVERLAY
    Blend.SOFT_LIGHT -> android.graphics.BlendMode.SOFT_LIGHT
    Blend.ADD -> android.graphics.BlendMode.PLUS
    Blend.DARKEN -> android.graphics.BlendMode.DARKEN
    Blend.LIGHTEN -> android.graphics.BlendMode.LIGHTEN
    Blend.DIFFERENCE -> android.graphics.BlendMode.DIFFERENCE
}

private fun Blend.compose(): androidx.compose.ui.graphics.BlendMode = when (this) {
    Blend.NORMAL -> androidx.compose.ui.graphics.BlendMode.SrcOver
    Blend.MULTIPLY -> androidx.compose.ui.graphics.BlendMode.Multiply
    Blend.SCREEN -> androidx.compose.ui.graphics.BlendMode.Screen
    Blend.OVERLAY -> androidx.compose.ui.graphics.BlendMode.Overlay
    Blend.SOFT_LIGHT -> androidx.compose.ui.graphics.BlendMode.Softlight
    Blend.ADD -> androidx.compose.ui.graphics.BlendMode.Plus
    Blend.DARKEN -> androidx.compose.ui.graphics.BlendMode.Darken
    Blend.LIGHTEN -> androidx.compose.ui.graphics.BlendMode.Lighten
    Blend.DIFFERENCE -> androidx.compose.ui.graphics.BlendMode.Difference
}

@Composable
private fun SmallButton(glyph: Glyph, onTap: () -> Unit) {
    Box(
        Modifier
            .size(30.dp)
            .clip(CircleShape)
            .clickable(onClick = onTap),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(glyph, tint = Palette.TextLo, size = 14.dp)
    }
}

/** The time of the frame [by] frames away from the one at [t]. */
internal fun stepFrame(t: Long, fps: Float, by: Int): Long {
    val frame = kotlin.math.round(t * fps / 1000.0).toLong() + by
    return com.kiiyba.editor.frameToMs(frame.coerceAtLeast(0), fps)
}
