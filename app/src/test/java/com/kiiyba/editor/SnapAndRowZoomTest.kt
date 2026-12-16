package com.kiiyba.editor

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipe
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class SnapAndRowZoomTest {
    @get:Rule val rule = createComposeRule()

    private fun setUp(): Pair<EditorState, PreviewEngine> {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 6_000, hasAudio = true))
        state.addClip(ClipInfo(Uri.parse("file:///nope/b.mp4"), 1080, 1920, 6_000))
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        engine.setLayers(state.layers)
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()
        return state to engine
    }

    /** A slow drag used to "stick": the clip kept snapping back to its own audio's position. */
    @Test
    fun slowDragOfAClipWithSoundMovesSmoothly() {
        val (state, _) = setUp()
        val clip = state.layers.first { it.kind == LayerKind.VIDEO && it.startMs == 0L }
        // the other clip butts up against this one on the same track; give it its own track
        state.moveToLane(listOf(state.layers.first { it.kind == LayerKind.VIDEO && it.id != clip.id }.id), -1)
        state.commit()
        state.selectedId = clip.id
        rule.waitForIdle()
        rule.onRoot().performTouchInput {
            val dp = density
            val labelW = 116 * dp
            val px = (width - labelW) / (state.totalMs * 1.12f)
            val rowY = (30 + 46 * state.rowOf(clip.id) + 23) * dp
            down(Offset(labelW + 1_500 * px, rowY))
            moveBy(Offset(40 * dp, 0f)) // past the touch slop and off the 0:00 snap
        }
        rule.waitForIdle()
        // now creep along in small steps, each well inside the snap distance
        val seen = mutableListOf<Long>()
        repeat(20) {
            rule.onRoot().performTouchInput { moveBy(Offset(4 * density, 0f)) }
            rule.waitForIdle()
            seen += state.find(clip.id)!!.startMs
        }
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertTrue("clip should follow every small step, positions were $seen", seen.distinct().size >= 15)
        val moved = state.find(clip.id)!!.startMs
        // and its sound came along
        assertEquals(moved, state.children(clip.id).first().startMs)
    }

    /** Spreading two fingers up/down makes rows taller. */
    @Test
    fun verticalPinchMakesRowsTaller() {
        val (state, _) = setUp()
        // put the second clip on its own track above, at the start
        val b = state.layers.first { it.kind == LayerKind.VIDEO && it.startMs > 0 }
        state.moveToLane(listOf(b.id), -1)
        state.update(b.id) { it.copy(startMs = 0) }
        state.commit()
        rule.waitForIdle()
        val second = state.layers.first { it.kind == LayerKind.VIDEO && it.id != b.id }
        val y = (30 + 46 + 40) * 1f // near the bottom of row 1 (dp)
        // before: that spot is on row 1
        rule.onRoot().performTouchInput { click(Offset(116 * density + 10 * density, y * density)) }
        rule.waitForIdle()
        assertEquals(second.id, state.selectedId)

        rule.onRoot().performTouchInput {
            val dp = density
            val x = width - 80 * dp
            val cy = (30 + 46 * 3) * dp // below the clips, near the top of the empty rows
            pinch(Offset(x, cy - 40 * dp), Offset(x, cy - 90 * dp), Offset(x, cy + 40 * dp), Offset(x, cy + 90 * dp), 400)
        }
        rule.waitForIdle()
        // rows are taller now, so the same spot is still on a row — the first one — or row 1 shifted down
        rule.onRoot().performTouchInput { click(Offset(116 * density + 10 * density, y * density)) }
        rule.waitForIdle()
        assertTrue("rows should have grown", state.selectedId != second.id)
    }
}
