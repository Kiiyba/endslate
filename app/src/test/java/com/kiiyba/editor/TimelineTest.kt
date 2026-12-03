package com.kiiyba.editor

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.geometry.Offset
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.Timeline
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Drives the real timeline on a simulated landscape phone:
 * select a clip, drag its trim handles back and forth, move it, scrub.
 * If anything throws (like the ruler crash), the test fails.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class TimelineTest {
    @get:Rule val rule = createComposeRule()

    private fun setUp(): EditorState {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 8_000))
        state.addClip(ClipInfo(Uri.parse("file:///nope/b.mp4"), 1080, 1920, 5_000))
        state.addText(2_000)
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()
        return state
    }

    @Test
    fun trimMoveAndScrubDoNotCrash() {
        val state = setUp()
        // Select the second clip (row 1). Rows are 46dp tall under a 30dp ruler.
        val clip = state.layers[1]
        state.selectedId = clip.id
        rule.waitForIdle()

        rule.onRoot().performTouchInput {
            val dp = density
            val rowY = (30 + 46 + 23) * dp
            val labelW = 116 * dp
            // where the bar sits on screen right now
            val trackW = width - labelW
            val px = trackW / (state.totalMs * 1.12f)
            val left = labelW + clip.startMs * px + 4 * dp
            val right = labelW + clip.endMs * px - 4 * dp

            // trim from the right edge, in and out, several times (rescales the ruler)
            repeat(4) {
                swipe(Offset(right, rowY), Offset(right - 120 * dp, rowY), 300)
                swipe(Offset(right - 120 * dp, rowY), Offset(right + 60 * dp, rowY), 300)
            }
            // trim from the left edge
            swipe(Offset(left, rowY), Offset(left + 80 * dp, rowY), 300)
            // move the bar
            val mid = (left + right) / 2
            swipe(Offset(mid, rowY), Offset(mid + 150 * dp, rowY), 300)
            // scrub along the ruler
            swipe(Offset(labelW + 10 * dp, 15 * dp), Offset(width - 5 * dp, 15 * dp), 400)
        }
        rule.waitForIdle()

        val after = state.find(clip.id)!!
        assertTrue("clip should have been edited", after != clip)
    }

    @Test
    fun rulerSurvivesManyLengths() {
        val state = setUp()
        // Sweep the timeline length through lots of values: each one rescales the ruler.
        val id = state.layers.first { it.kind == LayerKind.TEXT }.id
        for (len in 100L..60_000L step 337) {
            state.update(id) { it.copy(durationMs = len, startMs = 0) }
            rule.waitForIdle()
        }
    }
}
