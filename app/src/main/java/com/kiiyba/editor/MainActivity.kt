package com.kiiyba.editor

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.ui.ProjectEditor
import com.kiiyba.editor.ui.ProjectsScreen
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.runtime.saveable.rememberSaveable
import com.kiiyba.editor.ui.Palette

@UnstableApi
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CrashLog.install(this)
        Proxies.load(this)
        val lastCrash = CrashLog.take(this)

        enableEdgeToEdge()
        // Full screen: hide status and nav bars; swipe from an edge to peek at them.
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Palette.Accent,
                    background = Palette.Bg,
                    surface = Palette.Surface,
                )
            ) {
                // Projects page <-> editor, with a soft crossfade between them.
                var openId by rememberSaveable { mutableStateOf<String?>(null) }
                var settings by rememberSaveable { mutableStateOf(false) }
                Crossfade(targetState = if (settings) "settings" else openId, animationSpec = tween(220), label = "screen") { id ->
                    when (id) {
                        "settings" -> com.kiiyba.editor.ui.SettingsScreen(onBack = { settings = false })
                        null -> ProjectsScreen(onOpen = { openId = it }, onSettings = { settings = true })
                        else -> ProjectEditor(id, onClose = { openId = null })
                    }
                }

                var crash by remember { mutableStateOf(lastCrash) }
                crash?.let { report ->
                    AlertDialog(
                        onDismissRequest = { crash = null },
                        title = { Text("Endslate crashed last time") },
                        text = {
                            Text(
                                report, fontSize = 11.sp,
                                modifier = Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val cm = getSystemService(ClipboardManager::class.java)
                                cm.setPrimaryClip(ClipData.newPlainText("Endslate crash", report))
                                Toast.makeText(this@MainActivity, "Copied: paste it to Claude", Toast.LENGTH_SHORT).show()
                                crash = null
                            }) { Text("Copy report") }
                        },
                        dismissButton = { TextButton(onClick = { crash = null }) { Text("Dismiss") } },
                    )
                }
            }
        }
    }
}
