package com.kiiyba.editor.ui

import android.content.Intent
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.kiiyba.editor.EditMode
import com.kiiyba.editor.EditorState
import com.kiiyba.editor.MediaKind
import com.kiiyba.editor.MediaRef
import com.kiiyba.editor.PreviewEngine
import com.kiiyba.editor.R
import com.kiiyba.editor.Waveforms
import com.kiiyba.editor.formatTimecode
import com.kiiyba.editor.peakAt
import com.kiiyba.editor.readAudioInfo
import com.kiiyba.editor.readClipInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The media pool: every file in the project. Pick one to play it in the pool's own viewer,
 * set In/Out points, then Insert or Overwrite it into the timeline at the playhead.
 */
@UnstableApi
@Composable
fun MediaPoolPanel(state: EditorState, engine: PreviewEngine, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var current by remember { mutableStateOf<Long?>(state.media.lastOrNull()?.id) }
    val item = state.media.firstOrNull { it.id == current }

    fun importAll(uris: List<android.net.Uri>, audio: Boolean) = scope.launch {
        for (uri in uris) {
            // Keep access after the app restarts (needed for saved projects).
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val info = runCatching {
                withContext(Dispatchers.IO) { if (audio) readAudioInfo(context, uri) else readClipInfo(context, uri) }
            }.getOrNull()
            if (info == null || info.durationMs <= 0) {
                Toast.makeText(context, "Couldn't read a file", Toast.LENGTH_SHORT).show()
            } else {
                current = state.addToPool(info).id
            }
        }
    }
    val videoPicker = rememberLauncherForActivityResult(PickMultipleVisualMedia(20)) { importAll(it, audio = false) }
    val audioPicker = rememberLauncherForActivityResult(OpenMultipleDocuments()) { importAll(it, audio = true) }

    Row(Modifier.fillMaxSize()) {
        // ---------- the pool ----------
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Media", color = Palette.TextHi, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Pill(Glyph.ADD_VIDEO, "Video") { videoPicker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly)) }
                Spacer(Modifier.width(6.dp))
                Pill(Glyph.MUSIC, "Audio") { audioPicker.launch(arrayOf("audio/*")) }
            }
            Spacer(Modifier.height(10.dp))
            if (state.media.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Import video or audio to start", color = Palette.TextLo, fontSize = 13.sp)
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(86.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 8.dp),
                ) {
                    items(state.media.toList(), key = { it.id }) { m ->
                        PoolTile(m, selected = m.id == current) { current = m.id }
                    }
                }
            }
        }

        Spacer(Modifier.width(12.dp))

        // ---------- the viewer ----------
        Column(Modifier.width(250.dp).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(item?.name?.ifBlank { null } ?: "Viewer", color = Palette.TextHi, fontSize = 13.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Box(Modifier.size(30.dp).clip(CircleShape).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.CLOSE, tint = Palette.TextLo, size = 15.dp)
                }
            }
            Spacer(Modifier.height(6.dp))
            if (item == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Pick something to view", color = Palette.TextLo, fontSize = 12.sp)
                }
            } else {
                Viewer(state, engine, item)
            }
        }
    }
}

@UnstableApi
@Composable
private fun Viewer(state: EditorState, engine: PreviewEngine, m: MediaRef) {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var pos by remember { mutableLongStateOf(m.inMs) }
    var playing by remember { mutableStateOf(false) }

    LaunchedEffect(m.uri) {
        engine.pause()
        player.setMediaItem(MediaItem.fromUri(m.uri), m.inMs)
        player.prepare()
        player.pause()
        pos = m.inMs
    }
    LaunchedEffect(Unit) { // keep the position readout and the scrub bar moving
        while (true) {
            withFrameMillis { }
            playing = player.isPlaying
            if (player.isPlaying) pos = player.currentPosition
        }
    }

    // picture (or the sound's shape, for audio)
    Box(
        Modifier
            .fillMaxWidth()
            .height(124.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black)
            .clickable { if (player.isPlaying) player.pause() else player.play() },
        contentAlignment = Alignment.Center,
    ) {
        if (m.kind == MediaKind.VIDEO) {
            AndroidView(
                factory = { ctx -> (LayoutInflater.from(ctx).inflate(R.layout.player_view, null) as PlayerView).apply { this.player = player } },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            WaveStrip(m, Modifier.fillMaxSize().padding(10.dp))
        }
    }
    Spacer(Modifier.height(6.dp))

    // scrub bar with the in→out range
    ScrubBar(m, pos) { t -> player.seekTo(t); pos = t }
    Spacer(Modifier.height(4.dp))
    Text(
        "${formatTimecode(pos, state.fps)}   In ${formatTimecode(m.inMs, state.fps)} · Out ${formatTimecode(m.outMs, state.fps)}",
        color = Palette.TextLo, fontSize = 11.sp, maxLines = 1,
    )
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(34.dp).clip(CircleShape).background(Palette.SurfaceHi)
                .clickable { if (player.isPlaying) player.pause() else player.play() },
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(if (playing) Glyph.PAUSE else Glyph.PLAY, size = 15.dp) }
        Chip("Set In", Modifier.weight(1f)) { state.setMarks(m.id, pos, m.outMs) }
        Chip("Set Out", Modifier.weight(1f)) { state.setMarks(m.id, m.inMs, pos) }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Chip("Insert", Modifier.weight(1f), strong = true) {
            player.pause(); state.place(m.id, engine.playhead, EditMode.INSERT)
        }
        Chip("Overwrite", Modifier.weight(1f), strong = true) {
            player.pause(); state.place(m.id, engine.playhead, EditMode.OVERWRITE)
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        // Add: drop it at the playhead on its own row, touching nothing else.
        Chip("Add", Modifier.weight(1f), strong = true) {
            player.pause(); state.place(m.id, engine.playhead, EditMode.ADD)
        }
        // Replace: swap the selected layer's source, keeping its place, length, transforms, keyframes.
        val target = state.selected?.takeIf {
            it.kind == (if (m.kind == MediaKind.VIDEO) com.kiiyba.editor.LayerKind.VIDEO else com.kiiyba.editor.LayerKind.AUDIO)
        }
        Chip("Replace", Modifier.weight(1f), strong = target != null) {
            if (target == null) {
                android.widget.Toast.makeText(context, "Select a ${if (m.kind == MediaKind.VIDEO) "clip" else "sound"} in the timeline to replace", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                player.pause()
                val before = target.durationMs
                state.replace(target.id, m.id)
                if ((state.find(target.id)?.durationMs ?: before) < before) {
                    android.widget.Toast.makeText(context, "New source was shorter, so the clip was shortened", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}

/** The whole file as a bar: the kept (in→out) part highlighted, a line where you are. Drag to scrub. */
@Composable
private fun ScrubBar(m: MediaRef, pos: Long, onSeek: (Long) -> Unit) {
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(26.dp)
            .pointerInput(m.id) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun at(x: Float) = (x / size.width * m.durationMs).toLong().coerceIn(0, m.durationMs)
                    onSeek(at(down.position.x))
                    do {
                        val e = awaitPointerEvent()
                        e.changes.forEach { if (it.pressed) { onSeek(at(it.position.x)); it.consume() } }
                    } while (e.changes.any { it.pressed })
                }
            },
    ) {
        val d = m.durationMs.coerceAtLeast(1).toFloat()
        val r = 4.dp.toPx()
        drawRoundRect(Palette.Line, Offset(0f, size.height * 0.3f), Size(size.width, size.height * 0.4f), androidx.compose.ui.geometry.CornerRadius(r))
        val a = m.inMs / d * size.width
        val b = m.outMs / d * size.width
        drawRoundRect(Palette.Accent.copy(alpha = 0.45f), Offset(a, size.height * 0.3f), Size(b - a, size.height * 0.4f), androidx.compose.ui.geometry.CornerRadius(r))
        val x = pos / d * size.width
        drawLine(Palette.TextHi, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
    }
}

@Composable
private fun PoolTile(m: MediaRef, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Column(Modifier.clip(shape).clickable(onClick = onClick)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(shape)
                .background(Palette.SurfaceHi)
                .then(if (selected) Modifier.border(2.dp, Palette.Accent, shape) else Modifier.border(1.dp, Palette.Line, shape)),
            contentAlignment = Alignment.Center,
        ) {
            if (m.kind == MediaKind.VIDEO) {
                val thumb = rememberThumbnail(m.uri, m.inMs + 300)
                if (thumb != null) Image(thumb, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else GlyphIcon(Glyph.ADD_VIDEO, tint = Palette.Line, size = 26.dp)
            } else {
                WaveStrip(m, Modifier.fillMaxSize().padding(8.dp))
            }
            // proxy being made for this clip
            com.kiiyba.editor.Proxies.states[m.uri]?.takeIf { it.status == com.kiiyba.editor.Proxies.Status.MAKING }?.let {
                Text(
                    "1080p ${it.progress}%", color = Palette.Accent, fontSize = 9.sp,
                    modifier = Modifier.align(Alignment.TopStart).padding(5.dp)
                        .clip(RoundedCornerShape(4.dp)).background(Color(0xCC0C0C0E)).padding(horizontal = 4.dp),
                )
            }
            Text(
                formatTimecode(m.outMs - m.inMs, 30f).substringBeforeLast(':'),
                color = Color.White, fontSize = 10.sp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp)
                    .clip(RoundedCornerShape(4.dp)).background(Color(0x990C0C0E)).padding(horizontal = 4.dp),
            )
        }
        Text(
            m.name.ifBlank { if (m.kind == MediaKind.VIDEO) "Clip" else "Audio" },
            color = if (selected) Palette.TextHi else Palette.TextLo, fontSize = 11.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp, start = 2.dp),
        )
    }
}

/** A whole audio file's waveform (or the sound of a clip), fitted to the box. */
@Composable
private fun WaveStrip(m: MediaRef, modifier: Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    LaunchedEffect(m.uri) { Waveforms.request(context, m.uri, scope) }
    val peaks = Waveforms.get(m.uri)
    Canvas(modifier) {
        val mid = size.height / 2
        if (peaks == null || peaks.isEmpty()) {
            drawLine(Palette.Line, Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx()); return@Canvas
        }
        val step = 2.dp.toPx()
        var x = 0f
        while (x < size.width) {
            val v = peaks.peakAt((x / size.width * m.durationMs).toLong()) * size.height * 0.48f
            drawLine(Palette.Audio, Offset(x, mid - v), Offset(x, mid + v), step * 0.6f)
            x += step
        }
    }
}

@Composable
private fun Pill(glyph: Glyph, label: String, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(16.dp)).background(Palette.SurfaceHi).clickable(onClick = onClick)
            .padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphIcon(glyph, size = 16.dp)
        Spacer(Modifier.width(6.dp))
        Text(label, color = Palette.TextHi, fontSize = 12.sp)
    }
}

@Composable
private fun Chip(label: String, modifier: Modifier = Modifier, strong: Boolean = false, onClick: () -> Unit) {
    Box(
        modifier
            .height(34.dp)
            .clip(RoundedCornerShape(17.dp))
            .background(if (strong) Palette.Accent else Palette.SurfaceHi)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (strong) Palette.Bg else Palette.TextHi, fontSize = 12.sp, fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal)
    }
}
