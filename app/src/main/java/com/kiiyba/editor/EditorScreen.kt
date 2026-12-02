package com.kiiyba.editor

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.offset
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var clip by remember { mutableStateOf<ClipInfo?>(null) }
    var trim by remember { mutableStateOf(0f..1f) }      // milliseconds
    var layer by remember { mutableStateOf(TextLayer()) }
    var scrubbing by remember { mutableStateOf(false) }
    var position by remember { mutableFloatStateOf(0f) }
    var exportProgress by remember { mutableIntStateOf(-1) } // -1 = not exporting

    // The preview player. One instance for the life of the screen.
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }

    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            val info = withContext(Dispatchers.IO) { readClipInfo(context, uri) }
            clip = info
            trim = 0f..info.durationMs.toFloat()
            player.setMediaItem(MediaItem.fromUri(uri))
            player.prepare()
            player.play()
        }
    }

    // Keep playback looping inside the trim range.
    LaunchedEffect(clip) {
        while (clip != null) {
            if (!scrubbing) {
                val p = player.currentPosition
                if (p >= trim.endInclusive || p < trim.start - 200) player.seekTo(trim.start.toLong())
                position = player.currentPosition.toFloat()
            }
            delay(30)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(12.dp)
    ) {
        // ---------- Preview ----------
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            val c = clip
            if (c == null) {
                Text("Import a clip to start", color = Color.Gray)
            } else {
                // This box is exactly the shape of the video, so 0..1 coordinates
                // inside it line up with the exported frame.
                BoxWithConstraints(
                    Modifier
                        .aspectRatio(c.width.toFloat() / c.height)
                        .pointerInput(Unit) {
                            detectTapGestures { if (player.isPlaying) player.pause() else player.play() }
                        }
                ) {
                    val boxW = constraints.maxWidth.toFloat()
                    val boxH = constraints.maxHeight.toFloat()

                    AndroidView(
                        factory = {
                            PlayerView(it).apply {
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                this.player = player
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                    )

                    // ---------- Text layer (drag to move) ----------
                    var textSize by remember { mutableStateOf(IntSize.Zero) }
                    val density = LocalDensity.current
                    val fontPx = layer.size * boxW
                    Text(
                        text = layer.text,
                        softWrap = false,
                        style = TextStyle(
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = with(density) { fontPx.toSp() },
                            shadow = Shadow(
                                Color(0x99000000),
                                Offset(0f, fontPx * 0.04f),
                                fontPx * 0.08f,
                            ),
                        ),
                        modifier = Modifier
                            .onSizeChanged { textSize = it }
                            .offset {
                                IntOffset(
                                    (layer.x * boxW - textSize.width / 2f).roundToInt(),
                                    (layer.y * boxH - textSize.height / 2f).roundToInt(),
                                )
                            }
                            .pointerInput(boxW, boxH) {
                                detectDragGestures { change, drag ->
                                    change.consume()
                                    layer = layer.copy(
                                        x = (layer.x + drag.x / boxW).coerceIn(0f, 1f),
                                        y = (layer.y + drag.y / boxH).coerceIn(0f, 1f),
                                    )
                                }
                            },
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // ---------- Trim ----------
        val c = clip
        if (c != null) {
            Text(
                "Trim  ${fmt(trim.start)} – ${fmt(trim.endInclusive)}   (${fmt(trim.endInclusive - trim.start)})",
                style = androidx.compose.material3.MaterialTheme.typography.labelMedium,
            )
            RangeSlider(
                value = trim,
                valueRange = 0f..c.durationMs.toFloat(),
                onValueChange = { new ->
                    scrubbing = true
                    player.pause()
                    // Show whichever end you're dragging.
                    val seekTo = if (new.start != trim.start) new.start else new.endInclusive
                    trim = new
                    player.seekTo(seekTo.toLong())
                },
                onValueChangeFinished = {
                    scrubbing = false
                    player.seekTo(trim.start.toLong())
                    player.play()
                },
            )
            LinearProgressIndicator(
                progress = {
                    val len = (trim.endInclusive - trim.start).coerceAtLeast(1f)
                    ((position - trim.start) / len).coerceIn(0f, 1f)
                },
                modifier = Modifier.fillMaxWidth().height(2.dp),
            )

            // ---------- Text controls ----------
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                value = layer.text,
                onValueChange = { layer = layer.copy(text = it) },
                label = { Text("Text") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Size", style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
                Spacer(Modifier.width(8.dp))
                Slider(
                    value = layer.size,
                    onValueChange = { layer = layer.copy(size = it) },
                    valueRange = 0.03f..0.25f,
                )
            }
        }

        // ---------- Actions ----------
        if (exportProgress >= 0) {
            Text("Exporting… $exportProgress%")
            LinearProgressIndicator(
                progress = { exportProgress / 100f },
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { picker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly)) },
                    modifier = Modifier.weight(1f),
                ) { Text(if (c == null) "Import clip" else "Replace clip") }

                Button(
                    enabled = c != null,
                    onClick = {
                        val clipNow = c ?: return@Button
                        player.pause()
                        exportProgress = 0
                        scope.launch {
                            try {
                                Exporter.export(
                                    context, clipNow,
                                    trim.start.toLong(), trim.endInclusive.toLong(),
                                    layer,
                                ) { exportProgress = it }
                                Toast.makeText(context, "Saved to Movies/Endslate", Toast.LENGTH_LONG).show()
                            } catch (e: Exception) {
                                Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                exportProgress = -1
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("Export") }
            }
        }
    }
}

private fun fmt(ms: Float): String {
    val totalTenths = (ms / 100f).roundToInt()
    val s = totalTenths / 10
    return "%d:%02d.%d".format(s / 60, s % 60, totalTenths % 10)
}
