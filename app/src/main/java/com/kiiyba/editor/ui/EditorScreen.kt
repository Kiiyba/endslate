package com.kiiyba.editor.ui

import android.content.Intent
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import com.kiiyba.editor.Ease
import com.kiiyba.editor.Prop
import com.kiiyba.editor.local
import com.kiiyba.editor.nextKey
import com.kiiyba.editor.prevKey
import com.kiiyba.editor.track
import com.kiiyba.editor.appliesTo
import com.kiiyba.editor.fpsLabel
import androidx.compose.runtime.mutableLongStateOf
import kotlin.math.roundToInt
import androidx.activity.compose.BackHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.foundation.layout.BoxWithConstraints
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
import com.kiiyba.editor.Proxies
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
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
import com.kiiyba.editor.Blend
import com.kiiyba.editor.PreviewEngine
import com.kiiyba.editor.readClipInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Panel { LAYER, EXPORT, POOL }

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
 * Landscape layout:  [ toolbar over timeline 2/3 ][ preview 1/3 ]
 * Toolbar on top: thumbs rest there, and it keeps the ruler away from the
 * phone's pull-down shade. Panels drop down from the toolbar over the timeline; the preview keeps the full screen height.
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
    var trimMode by remember { mutableStateOf(false) } // DaVinci-style ripple trims + slip
    var lastPanel by remember { mutableStateOf(Panel.LAYER) }
    var exportProgress by remember { mutableIntStateOf(-1) }
    var exportStage by remember { mutableStateOf("") }
    var exportError by remember { mutableStateOf<String?>(null) }
    exportError?.let { report ->
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { exportError = null },
            containerColor = Palette.Surface,
            title = { Text("Export failed", color = Palette.TextHi, fontSize = 16.sp) },
            text = {
                Text(
                    report, color = Palette.TextLo, fontSize = 11.sp,
                    modifier = Modifier.height(220.dp).verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    clipboard.setText(androidx.compose.ui.text.AnnotatedString(report))
                    Toast.makeText(context, "Copied: paste it to Claude", Toast.LENGTH_SHORT).show()
                    exportError = null
                }) { Text("Copy report", color = Palette.Accent) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { exportError = null }) { Text("Close", color = Palette.TextLo) }
            },
        )
    }

    // Hand the layers to the player shortly after edits settle (not on every drag frame).
    val layersNow by remember { derivedStateOf { state.renderLayers() } } // compound clips opened up
    // Proxies: make 1080p copies of big clips (if switched on), and play them when ready.
    val readyProxies by remember { derivedStateOf { Proxies.states.filterValues { it.status == Proxies.Status.READY }.keys.toSet() } }
    LaunchedEffect(state.media.toList(), Proxies.autoProxies) {
        state.media.filter { it.kind == com.kiiyba.editor.MediaKind.VIDEO }.forEach { Proxies.ensure(context, it.uri) }
        state.renderLayers().filter { it.kind == LayerKind.VIDEO && it.uri != null }.forEach { Proxies.ensure(context, it.uri!!) }
    }
    LaunchedEffect(layersNow, readyProxies, Proxies.useProxies) {
        delay(120)
        engine.mapVideoUri = { Proxies.playbackUri(context, it) }
        engine.setLayers(layersNow)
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
    // The playhead snaps to the project's frame rate.
    LaunchedEffect(state) { snapshotFlow { state.fps }.collect { engine.fps = it } }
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


    fun openPanel(p: Panel) {
        panel = if (panel == p) null else p
        if (panel != null) lastPanel = panel!!
    }

    // Preview width, as a share of the space right of the rail (drag the divider; remembered).
    val layoutPrefs = remember { context.getSharedPreferences("layout", android.content.Context.MODE_PRIVATE) }
    var previewFrac by remember { mutableFloatStateOf(layoutPrefs.getFloat("previewFraction", 0.33f)) }
    var railHidden by remember { mutableStateOf(layoutPrefs.getBoolean("railHidden", false)) }
    var addMenu by remember { mutableStateOf(false) }
    var deleteMenu by remember { mutableStateOf(false) }
    // Full-screen preview (double-tap the preview). The timeline steps aside but keeps its
    // zoom and scroll for when you come back.
    var fullScreen by remember { mutableStateOf(false) }
    val keep = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    BackHandler(enabled = fullScreen) { fullScreen = false }
    val activity = context as? android.app.Activity
    LaunchedEffect(fullScreen) {
        val win = activity?.window ?: return@LaunchedEffect
        val bars = androidx.core.view.WindowCompat.getInsetsController(win, win.decorView)
        if (fullScreen) {
            bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        } else {
            bars.show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            val win = activity?.window ?: return@onDispose
            androidx.core.view.WindowCompat.getInsetsController(win, win.decorView)
                .show(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        }
    }

    Row(
        Modifier
            .fillMaxSize()
            .background(Palette.Bg)
            // Keep clear of the status/navigation bars, but not the camera hole: its inset
            // left a wide empty strip down one side in landscape.
            .windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical)
                    .union(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
            )
    ) {
        // ---------- Rail (vertical toolbar) ----------
        // Swipe it left to tuck it away (more room for the timeline), right to bring it back.
        val railW by animateDpAsState(
            when { fullScreen -> 0.dp; railHidden -> RAIL_HIDDEN_W; else -> RAIL_W }, tween(200), label = "railW",
        )
        Box(
            Modifier
                .width(railW)
                .fillMaxHeight()
                .clipToBounds()
                .pointerInput(Unit) {
                    var acc = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { acc = 0f },
                        onDragEnd = {
                            val hide = when {
                                acc < -24.dp.toPx() -> true
                                acc > 24.dp.toPx() -> false
                                else -> railHidden
                            }
                            if (hide != railHidden) {
                                railHidden = hide
                                layoutPrefs.edit().putBoolean("railHidden", hide).apply()
                            }
                        },
                    ) { change, dx -> change.consume(); acc += dx }
                },
        ) {
            if (railHidden) {
                // tucked away: a slim grip; tap or swipe right to open
                Box(
                    Modifier.fillMaxSize().clickable {
                        railHidden = false; layoutPrefs.edit().putBoolean("railHidden", false).apply()
                    },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.width(3.dp).height(36.dp).clip(RoundedCornerShape(2.dp)).background(Palette.TextLo))
                }
            } else Column(
                Modifier.width(RAIL_W).fillMaxHeight().padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // pinned at the top
                RailButton(Glyph.GRID) { engine.pause(); onOpenProjects() }
                if (state.selectMode) SelectionBadge(state.selection.size) { state.clearSelection() }
                RailDivider()
                // the middle scrolls when there are more tools than room
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (state.selectMode) {
                        // Select mode: tools for picking many clips at once.
                        // "Before/after" count from the last clip picked (or the playhead).
                        val from = state.selected?.startMs ?: engine.playhead
                        RailButton(Glyph.SELECT_AFTER, label = "Select all after") { state.selectFrom(from, after = true) }
                        RailButton(Glyph.SELECT_BEFORE, label = "Select all before") { state.selectFrom(from, after = false) }
                        RailButton(Glyph.SELECT_ALL, label = "Select all") { state.selectAll() }
                        RailButton(Glyph.DESELECT, label = "Deselect") { state.clearSelection() }
                    } else {
                    // Media pool: import video/audio, view, set in/out, insert/overwrite.
                    RailButton(Glyph.MEDIA, active = panel == Panel.POOL) { engine.pause(); openPanel(Panel.POOL) }
                    // New layer: a menu, so solids/adjustment layers can join text later.
                    Box {
                        RailButton(Glyph.PLUS, active = addMenu) { addMenu = !addMenu }
                        DropdownMenu(
                            expanded = addMenu,
                            onDismissRequest = { addMenu = false },
                            containerColor = Palette.SurfaceHi,
                            offset = androidx.compose.ui.unit.DpOffset(4.dp, 0.dp),
                        ) {
                            DropdownMenuItem(
                                text = { Text("Text", color = Palette.TextHi, fontSize = 14.sp) },
                                leadingIcon = { GlyphIcon(Glyph.ADD_TEXT, tint = Palette.TextHi, size = 18.dp) },
                                onClick = {
                                    addMenu = false
                                    engine.pause()
                                    state.addText(engine.playhead)
                                    panel = Panel.LAYER; lastPanel = Panel.LAYER
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Adjustment layer", color = Palette.TextHi, fontSize = 14.sp) },
                                leadingIcon = { GlyphIcon(Glyph.ADJUST, tint = Palette.Adjust, size = 18.dp) },
                                onClick = {
                                    addMenu = false
                                    engine.pause()
                                    state.addAdjustment(engine.playhead)
                                    panel = Panel.LAYER; lastPanel = Panel.LAYER
                                },
                            )
                        }
                    }
                    }
                    RailDivider()
                    // These act on every selected layer (one, or many in select mode).
                    val anySelected = state.selection.isNotEmpty()
                    RailButton(Glyph.SPLIT, enabled = anySelected) {
                        panel = null
                        if (!state.splitSelected(engine.playhead)) {
                            Toast.makeText(context, "Move the playhead over a selected layer", Toast.LENGTH_SHORT).show()
                        }
                    }
                    RailButton(Glyph.DUPLICATE, enabled = anySelected) { panel = null; state.duplicateSelected() }
                    // group several clips so they're picked and moved as one (or undo that)
                    if (state.canGroup) RailButton(Glyph.GROUP, label = "Group") { state.groupSelected() }
                    else if (state.canUngroup) RailButton(Glyph.UNGROUP, label = "Ungroup") { state.ungroupSelected() }
                    // fold the selected clips into one compound clip (or open one back up)
                    if (state.canCompound) RailButton(Glyph.COMPOUND, label = "Consolidate") { panel = null; state.compoundSelected() }
                    else if (state.selected?.kind == LayerKind.COMPOUND) {
                        RailButton(Glyph.DECOMPOSE, label = "Decompose") { panel = null; state.selected?.let { state.decompose(it.id) } }
                    }
                    // Delete: a small tray — ripple (close the gap) or leave the gap
                    Box {
                        RailButton(Glyph.TRASH, enabled = anySelected, active = deleteMenu, label = "Delete") { deleteMenu = true }
                        DropdownMenu(
                            expanded = deleteMenu,
                            onDismissRequest = { deleteMenu = false },
                            containerColor = Palette.SurfaceHi,
                            offset = androidx.compose.ui.unit.DpOffset(4.dp, 0.dp),
                        ) {
                            DropdownMenuItem(
                                text = { Text("Ripple delete", color = Palette.TextHi, fontSize = 14.sp) },
                                leadingIcon = { GlyphIcon(Glyph.RIPPLE_DELETE, tint = Palette.TextHi, size = 18.dp) },
                                onClick = { deleteMenu = false; panel = null; engine.pause(); state.deleteSelected(ripple = true) },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = Palette.TextHi, fontSize = 14.sp) },
                                leadingIcon = { GlyphIcon(Glyph.TRASH, tint = Palette.TextHi, size = 18.dp) },
                                onClick = { deleteMenu = false; panel = null; engine.pause(); state.deleteSelected() },
                            )
                        }
                    }
                    if (!state.selectMode) {
                        RailDivider()
                        RailButton(Glyph.TRIM, active = trimMode) { trimMode = !trimMode }
                    }
                    // marker at the playhead: on the selected clip, or on the timeline (tap again to remove)
                    RailButton(Glyph.MARKER, label = "Marker") { state.toggleMarker(engine.playhead) }
                }
                // pinned at the bottom
                RailDivider()
                RailButton(Glyph.UNDO, enabled = state.canUndo || state.hasPendingChanges) { engine.pause(); state.undo() }
                RailButton(Glyph.REDO, enabled = state.canRedo) { engine.pause(); state.redo() }
                RailDivider()
                RailButton(Glyph.EXPORT, active = panel == Panel.EXPORT, accent = true) { openPanel(Panel.EXPORT) }
            }
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
            val totalW = constraints.maxWidth.toFloat()
            Row(Modifier.fillMaxSize()) {
                if (!fullScreen) keep.SaveableStateProvider("timeline") { Timeline(
                    state, engine,
                    Modifier.weight(1f - previewFrac).fillMaxHeight().clip(RoundedCornerShape(12.dp)),
                    onTapOutsidePanel = { panel = null },
                    onOpenLayer = { panel = Panel.LAYER; lastPanel = Panel.LAYER },
                    trimMode = trimMode,
                    // top-left corner: the mode you're in, or the project name (tap to rename)
                    header = {
                        when {
                            trimMode && !state.selectMode -> ModeChip("Trim mode", Palette.Text) { trimMode = false }
                            state.selectMode -> ModeChip("${state.selection.size} selected", Palette.Accent) { state.clearSelection() }
                            else -> Text(
                                projectName, color = Palette.TextLo, fontSize = 12.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 6.dp).clip(RoundedCornerShape(6.dp))
                                    .clickable { renaming = true }.padding(horizontal = 6.dp, vertical = 6.dp),
                            )
                        }
                    },
                ) }
                // ---------- Divider: drag to resize the preview ----------
                if (!fullScreen) Box(
                    Modifier
                        .width(14.dp)
                        .fillMaxHeight()
                        .pointerInput(totalW) {
                            detectHorizontalDragGestures(
                                onDragEnd = { layoutPrefs.edit().putFloat("previewFraction", previewFrac).apply() },
                            ) { change, dx ->
                                change.consume()
                                previewFrac = (previewFrac - dx / totalW).coerceIn(0.18f, 0.65f)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.width(1.dp).fillMaxHeight(0.94f).background(Palette.Line))
                    Box(Modifier.width(4.dp).height(32.dp).clip(RoundedCornerShape(2.dp)).background(Palette.TextLo))
                }
                PreviewPane(
                    state, engine,
                    if (fullScreen) Modifier.weight(1f).fillMaxHeight() else Modifier.weight(previewFrac).fillMaxHeight(),
                    fullScreen = fullScreen,
                    onToggleFullScreen = { fullScreen = !fullScreen; if (fullScreen) panel = null },
                )
            }

            // ---------- Sliding panel ----------
            SlidingPanel(
                visible = panel != null,
                modifier = Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 8.dp, bottom = 8.dp),
            ) {
                val shape = RoundedCornerShape(16.dp)
                Box(
                    Modifier
                        .then(if ((panel ?: lastPanel) == Panel.POOL) Modifier.fillMaxWidth().padding(end = 8.dp) else Modifier.width(320.dp))
                        .fillMaxHeight()
                        .clip(shape)
                        .background(Palette.Surface.copy(alpha = 0.97f))
                        .border(1.dp, Palette.Line, shape)
                        // Make the whole panel "touchable" so touches on its empty parts stop
                        // here instead of reaching the timeline underneath. It only listens —
                        // it must not consume, or the panel's own buttons and scrolling break.
                        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }
                        .padding(16.dp)
                ) {
                    when (panel ?: lastPanel) {
                        Panel.LAYER -> LayerPanel(state, engine, onClose = { panel = null })
                        Panel.POOL -> MediaPoolPanel(state, engine, onClose = { panel = null })
                        Panel.EXPORT -> ExportPanel(
                            state, engine.totalMs, exportProgress, exportStage,
                            onClose = { panel = null },
                            onExport = { outW, outH ->
                                engine.hibernate() // free the decoders for the export
                                // Keep the screen on: if it sleeps, the app drops to the background
                                // and Android is much quicker to close it when memory runs short.
                                val window = (context as? android.app.Activity)?.window
                                window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                exportProgress = 0
                                scope.launch {
                                    try {
                                        Exporter.export(
                                            context, state.layers.toList(), outW, outH, state.fps,
                                            onProgress = { exportProgress = it },
                                            onStage = { exportStage = it },
                                        )
                                        Toast.makeText(context, "Saved to Movies/Endslate", Toast.LENGTH_LONG).show()
                                    } catch (e: Exporter.ExportFailure) {
                                        exportError = e.report
                                    } catch (e: Exception) {
                                        exportError = "Export failed: ${e.javaClass.simpleName}: ${e.message}\n\n" +
                                            e.stackTraceToString().lineSequence().take(25).joinToString("\n")
                                    } finally {
                                        exportStage = ""
                                        exportProgress = -1
                                        engine.wake()
                                        window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

private val RAIL_W = 46.dp
private val RAIL_HIDDEN_W = 14.dp

/** "Blend  Normal ▾": how this layer mixes with the layers below. */
@Composable
private fun BlendRow(current: Blend, onPick: (Blend) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Blend", color = Palette.TextLo, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Box {
            Text(
                current.label + "  ▾",
                color = if (current == Blend.NORMAL) Palette.TextHi else Palette.Accent, fontSize = 13.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Palette.SurfaceHi)
                    .clickable { open = true }.padding(horizontal = 10.dp, vertical = 6.dp),
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = Palette.SurfaceHi) {
                Blend.entries.forEach { b ->
                    DropdownMenuItem(
                        text = { Text(b.label, color = if (b == current) Palette.Accent else Palette.TextHi, fontSize = 14.sp) },
                        onClick = { open = false; onPick(b) },
                    )
                }
            }
        }
    }
}

/** "3 selected" for the rail: tap to clear the selection. */
@Composable
private fun SelectionBadge(count: Int, onClear: () -> Unit) {
    Box(
        Modifier.padding(top = 4.dp).size(30.dp).clip(CircleShape)
            .background(Palette.Accent.copy(alpha = 0.22f)).clickable(onClick = onClear),
        contentAlignment = Alignment.Center,
    ) {
        Text("$count", color = Palette.Accent, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
private fun RailDivider() {
    Box(Modifier.padding(vertical = 3.dp).height(1.dp).width(22.dp).background(Palette.Line))
}

/** A small "you're in a mode" chip; tap to leave the mode. */
@Composable
private fun ModeChip(label: String, color: Color, onClose: () -> Unit) {
    Row(
        Modifier.padding(start = 6.dp).clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.18f))
            .clickable(onClick = onClose).padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = color, fontSize = 11.sp, maxLines = 1)
        Spacer(Modifier.width(4.dp))
        GlyphIcon(Glyph.CLOSE, tint = color, size = 11.dp)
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
        enter = slideInVertically(tween(220)) { -it / 5 } + fadeIn(tween(180)),
        exit = slideOutVertically(tween(180)) { -it / 5 } + fadeOut(tween(140)),
        modifier = modifier,
    ) { content() }
}

@Composable
private fun RailButton(
    glyph: Glyph,
    enabled: Boolean = true,
    active: Boolean = false,
    accent: Boolean = false,
    label: String? = null, // read out by TalkBack (and used by tests)
    onClick: () -> Unit,
) {
    val bg = when {
        accent && active -> Palette.Accent.copy(alpha = 0.25f)
        active -> Palette.SurfaceHi
        else -> Color.Transparent
    }
    Box(
        Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .then(if (label != null) Modifier.semantics { contentDescription = label } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        GlyphIcon(
            glyph,
            tint = when {
                !enabled -> Palette.Line
                accent -> Palette.Accent
                else -> Palette.TextHi
            },
            size = 20.dp,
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

@UnstableApi
@Composable
private fun LayerPanel(state: EditorState, engine: PreviewEngine, onClose: () -> Unit) {
    val layer = state.selected
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PanelHeader(layer?.name ?: "Layer", onClose)
        Spacer(Modifier.height(12.dp))
        if (layer == null) {
            Text("Tap a layer in the timeline to edit it.", color = Palette.TextLo, fontSize = 13.sp)
            return@Column
        }
        // Follow the playhead only while paused, so playing doesn't rebuild the panel every frame.
        var t by remember { mutableLongStateOf(engine.playhead) }
        LaunchedEffect(engine) {
            snapshotFlow { engine.playing to engine.playhead }.collect { (playing, ph) -> if (!playing) t = ph }
        }
        val seekKey: (Long) -> Unit = { lt -> engine.pause(); engine.seek(layer.startMs + lt) }

        @Composable
        fun row(p: Prop, range: ClosedFloatingPointRange<Float>) = PropRow(
            layer, p, t, range, unitFor(p, state.canvasW, state.canvasH),
            onSet = { v -> state.setProp(layer.id, p, v, engine.playhead) },
            onToggleKey = { state.toggleKey(layer.id, p, engine.playhead) },
            onSeek = seekKey,
            onEase = { e -> state.setEase(layer.id, p, engine.playhead, e) },
            onReset = { state.resetProp(layer.id, p) },
        )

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
            Spacer(Modifier.height(10.dp))
            row(Prop.TEXT_SIZE, 0.02f..0.3f)
        }

        if (layer.kind == LayerKind.COMPOUND) {
            val n = layer.inner.count { it.parentId == null }
            Text(
                "A compound clip: $n clips folded into one. Move, trim, split or delete it like any clip; " +
                    "decompose it to get the clips back out.",
                color = Palette.TextLo, fontSize = 12.sp,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                "Decompose",
                color = Palette.Accent, fontSize = 14.sp,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Palette.SurfaceHi)
                    .clickable { state.decompose(layer.id) }.padding(horizontal = 14.dp, vertical = 8.dp),
            )
        } else if (layer.kind == LayerKind.AUDIO) {
            Label("Sound")
            Spacer(Modifier.height(4.dp))
            row(Prop.VOLUME, 0f..1f) // keyframe it for fades and ducking
        } else {
            if (layer.kind == LayerKind.ADJUST) {
                Text(
                    "Changes everything below it: moving it moves the layers underneath, and the colour grades them.",
                    color = Palette.TextLo, fontSize = 12.sp,
                )
                Spacer(Modifier.height(10.dp))
                Label("Colour")
                Spacer(Modifier.height(4.dp))
                row(Prop.EXPOSURE, -3f..3f)
                row(Prop.CONTRAST, 0f..2f)
                row(Prop.SATURATION, 0f..2f)
                row(Prop.TEMPERATURE, -1f..1f)
                row(Prop.TINT, -1f..1f)
                Spacer(Modifier.height(6.dp))
            } else {
                Spacer(Modifier.height(4.dp))
                BlendRow(layer.blend) { b -> state.setBlend(layer.id, b) }
            }
            Spacer(Modifier.height(6.dp))
            Label("Transform")
            Spacer(Modifier.height(4.dp))
            row(Prop.X, 0f..1f)
            row(Prop.Y, 0f..1f)
            row(Prop.SCALE, 0f..4f)
            row(Prop.ROTATION, -180f..180f)
            // on an adjustment layer, opacity = how strongly its colour applies
            row(Prop.OPACITY, 0f..1f)
        }

        Spacer(Modifier.height(12.dp))
        TimingRow(layer)
        Spacer(Modifier.height(16.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelAction(if (layer.visible) Glyph.EYE else Glyph.EYE_OFF, if (layer.visible) "Hide" else "Show") {
                state.toggleVisible(layer.id)
            }
            PanelAction(Glyph.DUPLICATE, "Duplicate") { state.duplicateSelected() }
            PanelAction(Glyph.TRASH, "Delete") { state.deleteSelected() }
        }
        Spacer(Modifier.height(8.dp))
        // Copy this layer's properties; paste them onto the selected layer(s) with a checklist.
        var pasting by remember { mutableStateOf(false) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PanelAction(Glyph.COPY, "Copy props") { state.copyProps(layer.id) }
            if (state.clipboard != null) PanelAction(Glyph.PASTE, "Paste props") { pasting = true }
        }
        state.clipboard?.let { c ->
            Spacer(Modifier.height(6.dp))
            Text("Copied from ${c.fromName}", color = Palette.TextLo, fontSize = 11.sp)
        }
        if (pasting) PasteDialog(state, onDismiss = { pasting = false })
    }
}

/**
 * Paste attributes, Resolve-style: tick which properties to apply to the selected layer(s).
 * Keyframes come along; their timing can be kept as copied or stretched to each layer's length.
 */
@Composable
private fun PasteDialog(state: EditorState, onDismiss: () -> Unit) {
    val c = state.clipboard ?: return
    val kinds = state.selection.mapNotNull { state.find(it)?.kind }.toSet()
    val offered = c.tracks.keys.filter { p -> kinds.any { p.appliesTo(it) } }
    var chosen by remember { mutableStateOf(offered.toSet()) }
    var stretch by remember { mutableStateOf(false) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Surface,
        title = {
            Text(
                "Paste onto ${state.selection.size} layer${if (state.selection.size == 1) "" else "s"}",
                color = Palette.TextHi, fontSize = 16.sp,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (offered.isEmpty()) {
                    Text("Nothing copied applies to the selected layers.", color = Palette.TextLo, fontSize = 13.sp)
                }
                offered.forEach { p ->
                    val on = p in chosen
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                            .clickable { chosen = if (on) chosen - p else chosen + p }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Checkbox(
                            checked = on, onCheckedChange = { chosen = if (on) chosen - p else chosen + p },
                            colors = androidx.compose.material3.CheckboxDefaults.colors(
                                checkedColor = Palette.Accent, uncheckedColor = Palette.TextLo, checkmarkColor = Palette.Bg,
                            ),
                        )
                        Text(p.label, color = Palette.TextHi, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        if (c.tracks[p]?.animated == true) {
                            Text("${c.tracks[p]!!.keys.size} keys", color = Palette.Accent, fontSize = 11.sp)
                        }
                    }
                }
                if (c.tracks.values.any { it.animated }) {
                    Spacer(Modifier.height(10.dp))
                    Label("Keyframe timing")
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(false to "Keep timing", true to "Stretch to fit").forEach { (v, label) ->
                            val on = stretch == v
                            Text(
                                label, color = if (on) Palette.Bg else Palette.TextHi, fontSize = 12.sp,
                                modifier = Modifier.clip(RoundedCornerShape(10.dp))
                                    .background(if (on) Palette.Accent else Palette.SurfaceHi)
                                    .clickable { stretch = v }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                enabled = chosen.isNotEmpty(),
                onClick = { state.pasteProps(chosen, stretch); onDismiss() },
            ) { Text("Paste", color = if (chosen.isNotEmpty()) Palette.Accent else Palette.Line) }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancel", color = Palette.TextLo) } },
    )
}

/**
 * One animatable property:   Label   value   ‹ ◆ ›
 *                            [slider]
 * ◆ hollow = not animated · outlined = animated · filled = keyframe at the playhead.
 */
@Composable
private fun PropRow(
    layer: Layer,
    prop: Prop,
    playhead: Long,
    range: ClosedFloatingPointRange<Float>,
    unit: PropUnit,
    onSet: (Float) -> Unit,
    onToggleKey: () -> Unit,
    onSeek: (Long) -> Unit,
    onEase: (Ease) -> Unit,
    onReset: () -> Unit,
) {
    val lt = layer.local(playhead)
    val tr = layer.track(prop)
    val v = tr.at(lt)
    val keyIndex = tr.keyAt(lt)
    val prev = tr.prevKey(lt)
    val next = tr.nextKey(lt)
    var typing by remember { mutableStateOf(false) }
    if (typing) ValueDialog(prop.label, unit.editText(v), onDismiss = { typing = false }) { typed ->
        typed.replace(',', '.').toFloatOrNull()?.let { onSet(unit.fromDisplay(it)) }
        typing = false
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(prop.label, color = Palette.TextHi, fontSize = 13.sp, modifier = Modifier.weight(1f))
            // tap the number to type an exact value
            Text(
                unit.format(v), color = Palette.TextHi, fontSize = 12.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Palette.SurfaceHi)
                    .clickable { typing = true }
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
            Spacer(Modifier.width(2.dp))
            // reset: back to the default, keyframes removed (dim when already default)
            val changed = tr.animated || kotlin.math.abs(tr.base - prop.default) > 1e-6f
            Box(
                Modifier.size(30.dp).clip(CircleShape).clickable(enabled = changed, onClick = onReset)
                    .semantics { contentDescription = "Reset ${prop.label}" },
                contentAlignment = Alignment.Center,
            ) { GlyphIcon(Glyph.RESET, tint = if (changed) Palette.TextHi else Palette.Line, size = 15.dp) }
            if (tr.animated) KeyNav(left = true, enabled = prev != null) { prev?.let(onSeek) }
            Box(
                Modifier.size(30.dp).clip(CircleShape).clickable(onClick = onToggleKey),
                contentAlignment = Alignment.Center,
            ) { KeyDiamond(animated = tr.animated, onKey = keyIndex >= 0) }
            if (tr.animated) KeyNav(left = false, enabled = next != null) { next?.let(onSeek) }
        }
        Slider(
            value = v.coerceIn(range.start, range.endInclusive),
            onValueChange = onSet,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Palette.TextHi,
                activeTrackColor = if (tr.animated) Palette.Accent else Palette.TextLo,
                inactiveTrackColor = Palette.Line,
            ),
            modifier = Modifier.height(28.dp),
        )
        if (keyIndex >= 0 && keyIndex < tr.keys.lastIndex) {
            // easing of the move from this keyframe to the next
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                Ease.entries.forEach { e ->
                    val on = tr.keys[keyIndex].ease == e
                    Text(
                        e.name.lowercase().replaceFirstChar { it.uppercase() },
                        color = if (on) Palette.Bg else Palette.TextLo, fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (on) Palette.Accent else Palette.SurfaceHi)
                            .clickable { onEase(e) }
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ValueDialog(label: String, initial: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(initial, androidx.compose.ui.text.TextRange(0, initial.length))) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Surface,
        title = { Text(label, color = Palette.TextHi, fontSize = 16.sp) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true,
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal,
                    imeAction = androidx.compose.ui.text.input.ImeAction.Done,
                ),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone(text.text) }),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Palette.Accent, unfocusedBorderColor = Palette.Line,
                    focusedTextColor = Palette.TextHi, unfocusedTextColor = Palette.TextHi, cursorColor = Palette.Accent,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = { onDone(text.text) }) { Text("Set", color = Palette.Accent) } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancel", color = Palette.TextLo) } },
    )
}

@Composable
private fun KeyDiamond(animated: Boolean, onKey: Boolean) {
    Canvas(Modifier.size(14.dp)) {
        val c = size.width / 2
        val path = Path().apply {
            moveTo(c, 0f); lineTo(size.width, c); lineTo(c, size.height); lineTo(0f, c); close()
        }
        when {
            onKey -> drawPath(path, Palette.Accent)
            animated -> drawPath(path, Palette.Accent, style = Stroke(1.6.dp.toPx()))
            else -> drawPath(path, Palette.TextLo, style = Stroke(1.4.dp.toPx()))
        }
    }
}

@Composable
private fun KeyNav(left: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(24.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(10.dp)) {
            val x0 = if (left) size.width * 0.7f else size.width * 0.3f
            val x1 = if (left) size.width * 0.3f else size.width * 0.7f
            val col = if (enabled) Palette.TextHi else Palette.Line
            drawLine(col, Offset(x0, 0f), Offset(x1, size.height / 2), 1.6.dp.toPx(), StrokeCap.Round)
            drawLine(col, Offset(x1, size.height / 2), Offset(x0, size.height), 1.6.dp.toPx(), StrokeCap.Round)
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
    stage: String,
    onClose: () -> Unit,
    onExport: (outW: Int, outH: Int) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("export", android.content.Context.MODE_PRIVATE) }
    // Resolution: by the short side, like "1080p". Never above the project's own size.
    val sourceShort = minOf(state.canvasW, state.canvasH)
    var wanted by remember { mutableIntStateOf(prefs.getInt("shortSide", 1080)) }
    val options = (listOf(720, 1080, 1440, 2160).filter { it < sourceShort } + sourceShort).distinct()
    val short = options.lastOrNull { it <= wanted } ?: options.first()
    val scale = short.toFloat() / sourceShort
    val outW = ((state.canvasW * scale).roundToInt() / 2 * 2).coerceAtLeast(2)
    val outH = ((state.canvasH * scale).roundToInt() / 2 * 2).coerceAtLeast(2)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        PanelHeader("Export", onClose)
        Spacer(Modifier.height(14.dp))
        Row(Modifier.fillMaxWidth()) {
            Stat("Frame", "$outW × $outH", Modifier.weight(1.4f))
            Stat("Length", formatTime(totalMs), Modifier.weight(1f))
        }
        Spacer(Modifier.height(10.dp))
        Text("H.264 · saved to Movies/Endslate", color = Palette.TextLo, fontSize = 12.sp)
        Spacer(Modifier.height(16.dp))
        Label("Resolution")
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { o ->
                val on = o == short
                val label = when (o) { 2160 -> "4K"; sourceShort -> if (o in listOf(720, 1080, 1440)) "${o}p" else "Full (${o}p)"; else -> "${o}p" }
                Text(
                    label,
                    color = if (on) Palette.Bg else Palette.TextHi, fontSize = 12.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) Palette.Accent else Palette.SurfaceHi)
                        .clickable { wanted = o; prefs.edit().putInt("shortSide", o).apply() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        Label("Frame rate")
        Spacer(Modifier.height(6.dp))
        // Set automatically from the first clip; change it here.
        val choices = (listOf(24f, 25f, 30f, 60f) + state.fps).distinct().sorted()
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            choices.forEach { f ->
                val on = f == state.fps
                Text(
                    fpsLabel(f),
                    color = if (on) Palette.Bg else Palette.TextHi, fontSize = 12.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (on) Palette.Accent else Palette.SurfaceHi)
                        .clickable { state.fps = f; state.commit() }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(20.dp))

        if (progress >= 0) {
            Text("${stage.ifEmpty { "Exporting" }}… $progress%", color = Palette.TextHi, fontSize = 13.sp)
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
                    .clickable(enabled = enabled) { onExport(outW, outH) },
                contentAlignment = Alignment.Center,
            ) {
                Text("Export video", color = Color(0xFF0C0C0E), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
