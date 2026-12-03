package com.kiiyba.editor.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.flow.collectLatest
import com.kiiyba.editor.ProjectStore
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.EditorState
import com.kiiyba.editor.Exporter
import com.kiiyba.editor.Layer
import com.kiiyba.editor.LayerKind
import com.kiiyba.editor.PreviewEngine
import com.kiiyba.editor.buildSegments
import com.kiiyba.editor.readClipInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Panel { LAYER, EXPORT }

/**
 * Opens one saved project in the editor. Every committed change is written straight back,
 * and leaving (projects button or system back) commits anything still pending first.
 */
@UnstableApi
@Composable
fun ProjectEditor(projectId: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val loaded = remember(projectId) { ProjectStore.load(context, projectId) }
    var name by remember { mutableStateOf(loaded?.first ?: "Untitled") }
    val state = remember(projectId) {
        EditorState(loaded?.second ?: com.kiiyba.editor.Project()).apply {
            onCommitted = { p -> runCatching { ProjectStore.save(context, projectId, p) } }
        }
    }
    val close = {
        state.commit()
        if (state.layers.isEmpty()) ProjectStore.delete(context, projectId) // don't keep empty projects
        onClose()
    }
    BackHandler(onBack = close)
    DisposableEffect(state) { onDispose { state.commit() } }
    EditorScreen(
        state = state,
        projectName = name,
        onRename = { new -> ProjectStore.rename(context, projectId, new); name = new.trim().ifEmpty { "Untitled" } },
        onOpenProjects = close,
    )
}

/**
 * Landscape layout:  [ timeline 2/3 over toolbar ][ preview 1/3 ]
 * Panels rise from the toolbar over the timeline; the preview keeps the full screen height.
 * Panels slide out from the rail over the timeline and tuck away again.
 */
@UnstableApi
@Composable
fun EditorScreen(
    state: EditorState = remember { EditorState() },
    engine: PreviewEngine = PreviewEngine.remember(),
    projectName: String = "Untitled",
    onRename: (String) -> Unit = {},
    onOpenProjects: () -> Unit = {},
) {
    var renaming by remember { mutableStateOf(false) }
    if (renaming) RenameDialog(projectName, onDismiss = { renaming = false }) { onRename(it); renaming = false }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) { onDispose { engine.release() } }

    var panel by remember { mutableStateOf<Panel?>(null) }
    var lastPanel by remember { mutableStateOf(Panel.LAYER) }
    var exportProgress by remember { mutableIntStateOf(-1) }

    // Rebuild the playback list shortly after edits settle (not on every drag frame).
    val segments by remember { derivedStateOf { buildSegments(state.layers.toList()) } }
    LaunchedEffect(segments) {
        delay(120)
        engine.setSegments(segments)
    }
    // Undo checkpoint: once the edit has been still for a moment, record it.
    // (So a whole drag, or a burst of typing, becomes one undo step.)
    LaunchedEffect(Unit) {
        snapshotFlow { state.snapshot() }.collectLatest {
            delay(400)
            state.commit()
        }
    }
    // Make sure nothing is lost if the app is closed straight after an edit.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) state.commit() }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // Drive the playhead once per screen frame.
    LaunchedEffect(Unit) {
        var last = 0L
        while (true) {
            withFrameMillis { now ->
                if (last != 0L) engine.tick(now - last)
                last = now
            }
        }
    }

    val picker = rememberLauncherForActivityResult(PickMultipleVisualMedia(20)) { uris ->
        if (uris.isNotEmpty()) scope.launch {
            for (uri in uris) {
                // Ask to keep access to this clip after the app restarts (needed for saved projects).
                runCatching {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val info = runCatching { withContext(Dispatchers.IO) { readClipInfo(context, uri) } }.getOrNull()
                if (info == null || info.durationMs <= 0) {
                    Toast.makeText(context, "Couldn't read a clip", Toast.LENGTH_SHORT).show()
                } else state.addClip(info)
            }
        }
    }

    fun openPanel(p: Panel) {
        panel = if (panel == p) null else p
        if (panel != null) lastPanel = panel!!
    }

    Row(
        Modifier
            .fillMaxSize()
            .background(Palette.Bg)
            .safeDrawingPadding()
    ) {
        Box(Modifier.weight(2f).fillMaxHeight()) {
            Column(Modifier.fillMaxSize()) {
                Timeline(state, engine, Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)))

                // ---------- Toolbar ----------
                Row(
                    Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    RailButton(Glyph.GRID) { engine.pause(); onOpenProjects() }
                    ToolbarDivider()
                    RailButton(Glyph.ADD_VIDEO) {
                        picker.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly))
                    }
                    RailButton(Glyph.ADD_TEXT) {
                        engine.pause()
                        state.addText(engine.playhead)
                        panel = Panel.LAYER; lastPanel = Panel.LAYER
                    }
                    ToolbarDivider()
                    RailButton(Glyph.SPLIT, enabled = state.selected != null) {
                        val id = state.selectedId ?: return@RailButton
                        if (!state.split(id, engine.playhead)) {
                            Toast.makeText(context, "Move the playhead over the selected layer", Toast.LENGTH_SHORT).show()
                        }
                    }
                    RailButton(Glyph.TRASH, enabled = state.selected != null) {
                        state.selectedId?.let { state.delete(it) } // undoable like everything else
                    }
                    RailButton(Glyph.LAYER, active = panel == Panel.LAYER) { openPanel(Panel.LAYER) }
                    Text(
                        projectName,
                        color = Palette.TextLo, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { renaming = true }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    )
                    RailButton(Glyph.UNDO, enabled = state.canUndo || state.hasPendingChanges) { engine.pause(); state.undo() }
                    RailButton(Glyph.REDO, enabled = state.canRedo) { engine.pause(); state.redo() }
                    ToolbarDivider()
                    RailButton(Glyph.EXPORT, active = panel == Panel.EXPORT, accent = true) { openPanel(Panel.EXPORT) }
                }
            }

            // ---------- Sliding panel ----------
            SlidingPanel(
                visible = panel != null,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, top = 8.dp, bottom = 60.dp),
            ) {
                val shape = RoundedCornerShape(16.dp)
                Box(
                    Modifier
                        .width(320.dp)
                        .fillMaxHeight()
                        .clip(shape)
                        .background(Palette.Surface.copy(alpha = 0.97f))
                        .border(1.dp, Palette.Line, shape)
                        .padding(16.dp)
                ) {
                    when (panel ?: lastPanel) {
                        Panel.LAYER -> LayerPanel(state, onClose = { panel = null })
                        Panel.EXPORT -> ExportPanel(
                            state, engine.totalMs, exportProgress,
                            onClose = { panel = null },
                            onExport = {
                                engine.pause()
                                exportProgress = 0
                                scope.launch {
                                    try {
                                        Exporter.export(
                                            context, state.layers.toList(), state.canvasW, state.canvasH,
                                        ) { exportProgress = it }
                                        Toast.makeText(context, "Saved to Movies/Endslate", Toast.LENGTH_LONG).show()
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
                                    } finally {
                                        exportProgress = -1
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }

        PreviewPane(state, engine, Modifier.weight(1f).fillMaxHeight())
    }
}

@Composable
private fun ToolbarDivider() {
    Box(Modifier.padding(horizontal = 6.dp).width(1.dp).height(22.dp).background(Palette.Line))
}

@Composable
private fun SlidingPanel(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(tween(220)) { it / 5 } + fadeIn(tween(180)),
        exit = slideOutVertically(tween(180)) { it / 5 } + fadeOut(tween(140)),
        modifier = modifier,
    ) { content() }
}

@Composable
private fun RailButton(
    glyph: Glyph,
    enabled: Boolean = true,
    active: Boolean = false,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val bg = when {
        accent && active -> Palette.Accent.copy(alpha = 0.25f)
        active -> Palette.SurfaceHi
        else -> Color.Transparent
    }
    Box(
        Modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(
            glyph,
            tint = when {
                !enabled -> Palette.Line
                accent -> Palette.Accent
                else -> Palette.TextHi
            },
        )
    }
}

@Composable
private fun PanelHeader(title: String, onClose: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Palette.TextHi, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Box(Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
            GlyphIcon(Glyph.CLOSE, tint = Palette.TextLo, size = 16.dp)
        }
    }
}

@Composable
private fun LayerPanel(state: EditorState, onClose: () -> Unit) {
    val layer = state.selected
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PanelHeader(layer?.name ?: "Layer", onClose)
        Spacer(Modifier.height(14.dp))
        if (layer == null) {
            Text("Tap a layer in the timeline to edit it.", color = Palette.TextLo, fontSize = 13.sp)
            return@Column
        }

        if (layer.kind == LayerKind.TEXT) {
            OutlinedTextField(
                value = layer.text,
                onValueChange = { v -> state.update(layer.id) { it.copy(text = v) } },
                singleLine = true,
                label = { Text("Text") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Palette.Accent, unfocusedBorderColor = Palette.Line,
                    focusedLabelColor = Palette.Accent, unfocusedLabelColor = Palette.TextLo,
                    focusedTextColor = Palette.TextHi, unfocusedTextColor = Palette.TextHi, cursorColor = Palette.Accent,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(12.dp))
            Label("Size")
            Slider(
                value = layer.size,
                onValueChange = { v -> state.update(layer.id) { it.copy(size = v) } },
                valueRange = 0.03f..0.25f,
                colors = SliderDefaults.colors(
                    thumbColor = Palette.TextHi, activeTrackColor = Palette.Accent, inactiveTrackColor = Palette.Line,
                ),
            )
            Spacer(Modifier.height(4.dp))
        }

        TimingRow(layer)
        Spacer(Modifier.height(18.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelAction(if (layer.visible) Glyph.EYE else Glyph.EYE_OFF, if (layer.visible) "Hide" else "Show") {
                state.toggleVisible(layer.id)
            }
            PanelAction(Glyph.DUPLICATE, "Duplicate") { state.duplicate(layer.id) }
            PanelAction(Glyph.TRASH, "Delete") { state.delete(layer.id) }
        }
    }
}

@Composable
private fun TimingRow(layer: Layer) {
    Row(Modifier.fillMaxWidth()) {
        Stat("In", formatTime(layer.startMs), Modifier.weight(1f))
        Stat("Out", formatTime(layer.endMs), Modifier.weight(1f))
        Stat("Length", formatTime(layer.durationMs), Modifier.weight(1f))
    }
}

@Composable
private fun Stat(label: String, value: String, modifier: Modifier) {
    Column(modifier) {
        Label(label)
        Text(value, color = Palette.TextHi, fontSize = 14.sp)
    }
}

@Composable
private fun Label(text: String) = Text(text.uppercase(), color = Palette.TextLo, fontSize = 10.sp, letterSpacing = 1.2.sp)

@Composable
private fun PanelAction(glyph: Glyph, label: String, onClick: () -> Unit) {
    Column(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.SurfaceHi)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GlyphIcon(glyph, size = 18.dp)
        Spacer(Modifier.height(4.dp))
        Text(label, color = Palette.TextLo, fontSize = 11.sp)
    }
}

@Composable
private fun ExportPanel(
    state: EditorState,
    totalMs: Long,
    progress: Int,
    onClose: () -> Unit,
    onExport: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        PanelHeader("Export", onClose)
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth()) {
            Stat("Frame", "${state.canvasW} × ${state.canvasH}", Modifier.weight(1.4f))
            Stat("Length", formatTime(totalMs), Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Text("H.264 · saved to Movies/Endslate", color = Palette.TextLo, fontSize = 12.sp)
        Spacer(Modifier.weight(1f))

        if (progress >= 0) {
            Text("Exporting… $progress%", color = Palette.TextHi, fontSize = 13.sp)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { progress / 100f },
                color = Palette.Accent, trackColor = Palette.Line,
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
            )
        } else {
            val enabled = totalMs > 0
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(if (enabled) Palette.Accent else Palette.Line)
                    .clickable(enabled = enabled, onClick = onExport),
                contentAlignment = Alignment.Center,
            ) {
                Text("Export video", color = Color(0xFF0C0C0E), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
