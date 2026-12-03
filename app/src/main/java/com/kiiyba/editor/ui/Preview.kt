package com.kiiyba.editor.ui

import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import com.kiiyba.editor.R
import kotlin.math.roundToInt

@UnstableApi
@Composable
fun PreviewPane(state: EditorState, engine: PreviewEngine, modifier: Modifier = Modifier) {
    Column(modifier.padding(start = 12.dp, end = 10.dp, top = 12.dp, bottom = 10.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            BoxWithConstraints(
                Modifier
                    .aspectRatio(state.canvasW.toFloat() / state.canvasH)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.Black)
                    .pointerInput(Unit) { detectTapGestures { engine.toggle() } },
            ) {
                val w = constraints.maxWidth.toFloat()
                val h = constraints.maxHeight.toFloat()

                AndroidView(
                    factory = { ctx ->
                        (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView)
                            .apply { player = engine.player }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (!engine.videoVisible) Box(Modifier.fillMaxSize().background(Color.Black))

                if (state.layers.isEmpty()) {
                    Text("No clips yet", color = Palette.TextLo, fontSize = 12.sp, modifier = Modifier.align(Alignment.Center))
                }

                // Text layers active at the playhead, bottom row first so the top row draws last.
                val t = engine.playhead
                state.layers.asReversed().forEach { layer ->
                    if (layer.kind == LayerKind.TEXT && layer.activeAt(t)) key(layer.id) {
                        PreviewText(layer, w, h, state.selectedId == layer.id,
                            onSelect = { state.selectedId = layer.id },
                            onMove = { dx, dy ->
                                state.update(layer.id) {
                                    it.copy(x = (it.x + dx / w).coerceIn(0f, 1f), y = (it.y + dy / h).coerceIn(0f, 1f))
                                }
                            })
                    }
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${formatTime(engine.playhead)}  /  ${formatTime(engine.totalMs)}",
                color = Palette.TextLo, fontSize = 12.sp,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Palette.SurfaceHi)
                    .pointerInput(Unit) { detectTapGestures { engine.toggle() } },
                contentAlignment = Alignment.Center,
            ) {
                GlyphIcon(if (engine.playing) Glyph.PAUSE else Glyph.PLAY, size = 18.dp)
            }
        }
    }
}

/** Same sizing maths as the exporter, so the preview matches the final video. */
@Composable
private fun PreviewText(
    layer: Layer, w: Float, h: Float, selected: Boolean,
    onSelect: () -> Unit, onMove: (Float, Float) -> Unit,
) {
    val density = LocalDensity.current
    var size by remember { mutableStateOf(IntSize.Zero) }
    val fontPx = layer.size * w
    Text(
        text = layer.text,
        softWrap = false,
        style = TextStyle(
            color = Color.White,
            fontWeight = FontWeight.Bold,
            fontSize = with(density) { fontPx.toSp() },
            shadow = Shadow(Color(0x99000000), Offset(0f, fontPx * 0.04f), fontPx * 0.08f),
        ),
        modifier = Modifier
            .onSizeChanged { size = it }
            .offset {
                IntOffset(
                    (layer.x * w - size.width / 2f).roundToInt(),
                    (layer.y * h - size.height / 2f).roundToInt(),
                )
            }
            .then(if (selected) Modifier.border(1.dp, Palette.Accent.copy(alpha = 0.7f), RoundedCornerShape(3.dp)) else Modifier)
            .pointerInput(layer.id) {
                detectDragGestures(onDragStart = { onSelect() }) { change, drag ->
                    change.consume(); onMove(drag.x, drag.y)
                }
            }
            .pointerInput(layer.id) { detectTapGestures { onSelect() } },
    )
}
