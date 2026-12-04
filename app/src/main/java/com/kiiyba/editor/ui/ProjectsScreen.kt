package com.kiiyba.editor.ui

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.DateUtils
import android.util.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kiiyba.editor.ProjectMeta
import com.kiiyba.editor.ProjectStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The home page: every saved project as a card. Tap to open; ⋯ to rename, duplicate or delete. */
@Composable
fun ProjectsScreen(onOpen: (String) -> Unit, onSettings: () -> Unit = {}) {
    val context = LocalContext.current
    var version by remember { mutableIntStateOf(0) } // bump to reload the list
    val projects by produceState<List<ProjectMeta>?>(null, version) {
        value = withContext(Dispatchers.IO) { ProjectStore.list(context) }
    }
    var renaming by remember { mutableStateOf<ProjectMeta?>(null) }
    var deleted by remember { mutableStateOf<Triple<String, String, String>?>(null) } // id, raw, name

    // The undo pill disappears after a few seconds.
    LaunchedEffect(deleted) { if (deleted != null) { delay(5000); deleted = null } }

    Box(Modifier.fillMaxSize().background(Palette.Bg).safeDrawingPadding()) {
        Column(Modifier.fillMaxSize().padding(horizontal = 24.dp)) {
            // ---------- header ----------
            Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(androidx.compose.ui.res.painterResource(com.kiiyba.editor.R.drawable.logo_mark), contentDescription = null, modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(10.dp))
                Text("Endslate", color = Palette.TextHi, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp)
                Spacer(Modifier.width(12.dp))
                projects?.let {
                    if (it.isNotEmpty()) Text("${it.size} project${if (it.size == 1) "" else "s"}", color = Palette.TextLo, fontSize = 13.sp)
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(40.dp).clip(CircleShape).clickable(onClick = onSettings),
                    contentAlignment = Alignment.Center,
                ) { GlyphIcon(Glyph.SETTINGS, tint = Palette.TextLo, size = 20.dp) }
                Spacer(Modifier.width(10.dp))
                Row(
                    Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Palette.Accent)
                        .clickable { onOpen(ProjectStore.create(context)) }
                        .padding(start = 14.dp, end = 18.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(Glyph.NEW, tint = Palette.Bg, size = 18.dp)
                    Spacer(Modifier.width(8.dp))
                    Text("New project", color = Palette.Bg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // ---------- grid ----------
            val list = projects
            when {
                list == null -> Unit
                list.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No projects yet", color = Palette.TextHi, fontSize = 16.sp)
                        Spacer(Modifier.height(6.dp))
                        Text("Start one with New project", color = Palette.TextLo, fontSize = 13.sp)
                    }
                }
                else -> LazyVerticalGrid(
                    columns = GridCells.Adaptive(150.dp),
                    contentPadding = PaddingValues(bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(list, key = { it.id }) { meta ->
                        ProjectCard(
                            meta,
                            onOpen = { onOpen(meta.id) },
                            onRename = { renaming = meta },
                            onDuplicate = { ProjectStore.duplicate(context, meta.id); version++ },
                            onDelete = {
                                ProjectStore.delete(context, meta.id)?.let { deleted = Triple(meta.id, it, meta.name) }
                                version++
                            },
                        )
                    }
                }
            }
        }

        // ---------- undo delete ----------
        AnimatedVisibility(
            visible = deleted != null,
            enter = slideInVertically { it } + fadeIn(),
            exit = slideOutVertically { it } + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp),
        ) {
            val d = deleted
            Row(
                Modifier
                    .clip(RoundedCornerShape(24.dp))
                    .background(Palette.SurfaceHi)
                    .border(1.dp, Palette.Line, RoundedCornerShape(24.dp))
                    .padding(start = 18.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Deleted “${d?.third ?: ""}”", color = Palette.TextHi, fontSize = 13.sp)
                Spacer(Modifier.width(10.dp))
                Text(
                    "Undo", color = Palette.Accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .clickable {
                            d?.let { ProjectStore.restore(context, it.first, it.second) }
                            deleted = null; version++
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }

    renaming?.let { meta ->
        RenameDialog(meta.name, onDismiss = { renaming = null }) { name ->
            ProjectStore.rename(context, meta.id, name); renaming = null; version++
        }
    }
}

@Composable
private fun ProjectCard(
    meta: ProjectMeta,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    var menu by remember { mutableStateOf(false) }
    Box(
        Modifier
            .aspectRatio(0.72f)
            .clip(shape)
            .background(Palette.Surface)
            .border(1.dp, Palette.Line, shape)
            .clickable(onClick = onOpen)
    ) {
        val thumb = rememberThumbnail(meta.thumbUri, meta.thumbAtMs)
        if (thumb != null) {
            Image(thumb, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                GlyphIcon(Glyph.ADD_VIDEO, tint = Palette.Line, size = 34.dp)
            }
        }
        // legibility fade behind the text
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .height(84.dp)
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xE00C0C0E))))
        )
        Column(Modifier.align(Alignment.BottomStart).padding(12.dp)) {
            Text(meta.name, color = Palette.TextHi, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Text(
                "${formatTime(meta.durationMs).substringBefore('.')} · ${relative(meta.updatedAt)}",
                color = Palette.TextLo, fontSize = 11.sp, maxLines = 1,
            )
        }
        Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(Color(0x990C0C0E))
                    .clickable { menu = true },
                contentAlignment = Alignment.Center,
            ) { GlyphIcon(Glyph.MORE, size = 16.dp) }
            DropdownMenu(
                expanded = menu,
                onDismissRequest = { menu = false },
                modifier = Modifier.background(Palette.SurfaceHi),
            ) {
                DropdownMenuItem(text = { Text("Rename", color = Palette.TextHi) }, onClick = { menu = false; onRename() })
                DropdownMenuItem(text = { Text("Duplicate", color = Palette.TextHi) }, onClick = { menu = false; onDuplicate() })
                DropdownMenuItem(text = { Text("Delete", color = Color(0xFFFF8A80)) }, onClick = { menu = false; onDelete() })
            }
        }
    }
}

@Composable
fun RenameDialog(current: String, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Palette.Surface,
        title = { Text("Rename project", color = Palette.TextHi, fontSize = 16.sp) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Palette.Accent, unfocusedBorderColor = Palette.Line,
                    focusedTextColor = Palette.TextHi, unfocusedTextColor = Palette.TextHi, cursorColor = Palette.Accent,
                ),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = { onRename(text) }) { Text("Save", color = Palette.Accent) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Palette.TextLo) } },
    )
}

private fun relative(t: Long): String =
    if (t <= 0) "" else DateUtils.getRelativeTimeSpanString(t, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

/** Thumbnails come from a frame of the first clip, kept in memory so the grid scrolls smoothly. */
private object Thumbs {
    val cache = LruCache<String, ImageBitmap>(40)

    fun load(context: Context, uri: Uri, atMs: Long): ImageBitmap? {
        val key = "$uri@$atMs"
        cache.get(key)?.let { return it }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, uri)
            r.getScaledFrameAtTime(atMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 360, 640)
                ?.asImageBitmap()?.also { cache.put(key, it) }
        } catch (e: Exception) {
            null // clip deleted or no longer accessible
        } finally {
            r.release()
        }
    }
}

@Composable
internal fun rememberThumbnail(uri: Uri?, atMs: Long): ImageBitmap? {
    val context = LocalContext.current
    val image by produceState<ImageBitmap?>(null, uri, atMs) {
        value = uri?.let { withContext(Dispatchers.IO) { Thumbs.load(context, it, atMs) } }
    }
    return image
}
