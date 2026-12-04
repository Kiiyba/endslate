package com.kiiyba.editor.ui

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.Proxies
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@UnstableApi
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    BackHandler(onBack = onBack)
    var used by remember { mutableLongStateOf(0L) }
    var refresh by remember { mutableLongStateOf(0L) }
    LaunchedEffect(refresh, Proxies.states.size) { used = withContext(Dispatchers.IO) { Proxies.storageBytes(context) } }

    Box(Modifier.fillMaxSize().background(Palette.Bg).safeDrawingPadding()) {
        Column(
            Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).fillMaxWidth()
                .padding(horizontal = 24.dp).verticalScroll(rememberScrollState()),
        ) {
            Row(Modifier.fillMaxWidth().height(68.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(36.dp).clip(CircleShape).clickable(onClick = onBack), contentAlignment = Alignment.Center) {
                    GlyphIcon(Glyph.CLOSE, tint = Palette.TextLo, size = 18.dp)
                }
                Spacer(Modifier.width(8.dp))
                Text("Settings", color = Palette.TextHi, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            }

            Label("Playback")
            Spacer(Modifier.height(8.dp))
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Automatic 1080p proxies", color = Palette.TextHi, fontSize = 15.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Makes a lightweight 1080p copy of any clip bigger than 1080p, so the preview plays " +
                                "smoothly. Exports always use your original footage. Copies take up phone storage.",
                            color = Palette.TextLo, fontSize = 12.sp, lineHeight = 17.sp,
                        )
                    }
                    Spacer(Modifier.width(16.dp))
                    Switch(
                        checked = Proxies.autoProxies,
                        onCheckedChange = { Proxies.setAutoProxies(context, it) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Palette.Bg, checkedTrackColor = Palette.Accent,
                            uncheckedThumbColor = Palette.TextLo, uncheckedTrackColor = Palette.SurfaceHi,
                            uncheckedBorderColor = Palette.Line,
                        ),
                    )
                }
                Spacer(Modifier.height(14.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Palette.Line))
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Proxy storage", color = Palette.TextHi, fontSize = 15.sp)
                        Spacer(Modifier.height(4.dp))
                        Text(Formatter.formatShortFileSize(context, used), color = Palette.TextLo, fontSize = 12.sp)
                    }
                    Text(
                        "Delete proxies",
                        color = if (used > 0) Palette.TextHi else Palette.Line, fontSize = 13.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(Palette.SurfaceHi)
                            .clickable(enabled = used > 0) { Proxies.deleteAll(context); refresh++ }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                "With proxies off, big clips play from the original, which can be slow on 4K footage.",
                color = Palette.TextLo, fontSize = 12.sp,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Palette.Surface).padding(16.dp),
    ) { content() }
}

@Composable
private fun Label(text: String) = Text(text.uppercase(), color = Palette.TextLo, fontSize = 11.sp, letterSpacing = 1.2.sp)
