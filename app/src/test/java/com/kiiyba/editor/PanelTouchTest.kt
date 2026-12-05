package com.kiiyba.editor

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.EditorScreen
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Panels: their own controls work, and touches on them don't reach the timeline below. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class PanelTouchTest {
    @get:Rule val rule = createComposeRule()

    private fun settle() { rule.mainClock.advanceTimeBy(400); ShadowLooper.idleMainLooper(); rule.mainClock.advanceTimeBy(100) }

    @Test
    fun exportPanelTapsWorkAndDontLeakToTheTimeline() {
        ApplicationProvider.getApplicationContext<android.content.Context>()
            .getSharedPreferences("export", 0).edit().clear().commit()
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1440, 2560, 8_000))
        state.addClip(ClipInfo(Uri.parse("file:///nope/b.mp4"), 1440, 2560, 5_000))
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()

        // Export is the last button on the rail
        rule.onRoot().performTouchInput { click(Offset(23 * density, height - 21 * density)) }
        settle()
        rule.onNodeWithText("1080 × 1920").assertExists() // default 1080p

        rule.onNodeWithText("720p").performClick()
        settle()
        rule.onNodeWithText("720 × 1280").assertExists()

        // Drag and tap on empty parts of the panel: the timeline must not react.
        val playhead = engine.playhead
        val scrollProbe = state.layers.map { it.startMs to it.durationMs }
        rule.onRoot().performTouchInput {
            val x = 46 * density + 200 * density
            val y = 200 * density
            swipe(Offset(x, y), Offset(x + 120 * density, y), 300)
            click(Offset(x, 250 * density))
            // over the ruler (a tap there would move the playhead) — but the panel is on top
            click(Offset(46 * density + 200 * density, 22 * density))
            swipe(Offset(46 * density + 150 * density, 22 * density), Offset(46 * density + 250 * density, 22 * density), 300)
        }
        settle()
        assertEquals(playhead, engine.playhead)
        assertEquals(scrollProbe, state.layers.map { it.startMs to it.durationMs })
        rule.onNodeWithText("720 × 1280").assertExists() // panel still open
    }

    @Test
    @Config(qualifiers = "w800dp-h280dp-land") // short screen, so the panel has to scroll
    fun layerPanelScrolls() {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 8_000, hasAudio = true))
        val clip = state.layers.first { it.kind == LayerKind.VIDEO }
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        // double-tap the clip to open its panel
        rule.onRoot().performTouchInput {
            val dp = density
            val row = state.rows().indexOfFirst { it.id == clip.id }
            val p = Offset(46 * dp + 116 * dp + 30 * dp, (30 + 46 * row + 23) * dp)
            click(p); advanceEventTime(120); click(p)
        }
        settle(); settle(); settle()
        val node = rule.onNodeWithText("Position X")
        val before = node.fetchSemanticsNode().boundsInRoot.top
        rule.onRoot().performTouchInput {
            val x = 46 * density + 160 * density
            swipe(Offset(x, height - 40 * density), Offset(x, 80 * density), 300)
        }
        settle()
        val after = node.fetchSemanticsNode().boundsInRoot.top
        org.junit.Assert.assertTrue("panel should scroll ($before -> $after)", after < before - 20)
    }
}
