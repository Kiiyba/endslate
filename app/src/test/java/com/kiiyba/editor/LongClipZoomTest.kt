package com.kiiyba.editor

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipe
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
 * The 1.0.1 bugs: a clip added after the timeline first appeared couldn't be zoomed
 * out to (the pinch remembered the empty project's length), and a bar wider than the
 * screen was squashed, so its end handle sat in the middle of the clip.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class LongClipZoomTest {
    @get:Rule val rule = createComposeRule()

    /** Time under the left and right ends of the ruler: the visible span. */
    private fun span(engine: PreviewEngine): Long {
        rule.onRoot().performTouchInput { click(Offset(116 * density + 2 * density, 15 * density)) }
        rule.waitForIdle()
        val a = engine.playhead
        rule.onRoot().performTouchInput { click(Offset(width - 2 * density, 15 * density)) }
        rule.waitForIdle()
        return engine.playhead - a
    }

    private fun pinch(zoomIn: Boolean) = rule.onRoot().performTouchInput {
        val dp = density
        val cx = 116 * dp + (width - 116 * dp) / 2
        val y = (30 + 46 * 3) * dp // empty rows, away from the clip
        val near = 15 * dp; val far = 220 * dp
        val (a, b) = if (zoomIn) near to far else far to near
        pinch(Offset(cx - a, y), Offset(cx - b, y), Offset(cx + a, y), Offset(cx + b, y), 300)
    }

    @Test
    fun longClipAddedLaterCanBeZoomedOutAndTrimmedAtItsRealEnd() {
        val state = EditorState()
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()

        // added while the timeline is already showing (empty project = 3 s)
        state.addClip(ClipInfo(Uri.parse("file:///nope/long.mp4"), 1080, 1920, 60_000))
        val clip = state.layers.first()
        engine.setLayers(state.layers)
        state.selectedId = clip.id
        rule.waitForIdle()

        pinch(zoomIn = true)
        rule.waitForIdle()
        val zoomedIn = span(engine)
        assertTrue("pinching out should zoom in (span $zoomedIn)", zoomedIn in 1..40_000)

        repeat(5) { pinch(zoomIn = false); rule.waitForIdle() }
        val zoomedOut = span(engine)
        assertTrue("pinching in should zoom back out to the whole clip (span $zoomedOut)", zoomedOut >= 55_000)

        // Now the clip's real end is on screen (fully zoomed out it sits a bit under half
        // way across). Feel for its end handle from the right, like a finger would.
        var f = 0.6f
        while (f > 0.3f && state.find(clip.id)!!.durationMs == 60_000L) {
            rule.onRoot().performTouchInput {
                val x = 116 * density + (width - 116 * density) * f
                swipe(Offset(x, (30 + 23) * density), Offset(x - 40 * density, (30 + 23) * density), 300)
            }
            rule.waitForIdle()
            f -= 0.02f
        }
        assertTrue("clip should still be selected", state.isSelected(clip.id))
        val after = state.find(clip.id)!!
        assertTrue("the end of a long clip should be trimmable (was ${after.durationMs})", after.durationMs < 60_000)
    }

    @Test
    fun zoomedInTheEndOfALongClipIsWhereItShouldBe() {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/long.mp4"), 1080, 1920, 30_000))
        val clip = state.layers.first()
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        engine.setLayers(state.layers)
        state.selectedId = clip.id
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()

        pinch(zoomIn = true)
        rule.waitForIdle()
        // scroll all the way to the right along the empty rows
        repeat(8) {
            rule.onRoot().performTouchInput {
                val y = (30 + 46 * 3) * density
                swipe(Offset(width - 20 * density, y), Offset(116 * density + 20 * density, y), 200)
            }
            rule.waitForIdle()
        }
        // where the clip's real end is on screen, read off the ruler
        rule.onRoot().performTouchInput { click(Offset(116 * density + 2 * density, 15 * density)) }
        rule.waitForIdle()
        val t0 = engine.playhead
        rule.onRoot().performTouchInput { click(Offset(116 * density + (width - 116 * density) * 0.25f, 15 * density)) }
        rule.waitForIdle()
        val perTrack = (engine.playhead - t0) * 4f // ms across the whole track
        val expected = (30_000f - t0) / perTrack
        assertTrue("the end should be on screen (from $t0, $perTrack ms wide)", expected in 0.05f..0.95f)
        engine.seek(0)
        rule.waitForIdle()
        // feel for its handle from the right
        var f = 0.98f
        while (f > 0.02f && state.find(clip.id)!!.durationMs == 30_000L) {
            rule.onRoot().performTouchInput {
                val x = 116 * density + (width - 116 * density) * f
                swipe(Offset(x, (30 + 23) * density), Offset(x - 40 * density, (30 + 23) * density), 300)
            }
            rule.waitForIdle()
            f -= 0.03f
        }
        val after = state.find(clip.id)!!
        assertTrue("trimmed (was ${after.durationMs})", after.durationMs < 30_000 && after.startMs == 0L)
        val foundAt = f + 0.03f
        assertTrue("handle found at $foundAt, the end is at $expected", kotlin.math.abs(foundAt - expected) < 0.06f)
    }
}
