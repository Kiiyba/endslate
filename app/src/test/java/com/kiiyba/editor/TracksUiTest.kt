package com.kiiyba.editor

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.ui.EditorScreen
import com.kiiyba.editor.ui.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class TracksUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun settle() { repeat(3) { rule.mainClock.advanceTimeBy(300); ShadowLooper.idleMainLooper() } }

    private fun edit() = EditorState().apply {
        addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 4_000, hasAudio = true, name = "A"))
        addClip(ClipInfo(Uri.parse("file:///nope/b.mp4"), 1080, 1920, 3_000, hasAudio = true, name = "B"))
    }
    private fun EditorState.video(n: String) = layers.first { it.parentId == null && it.name == n }

    /** One drag: up onto a new track, then sideways — the gesture keeps going after the hop. */
    @Test
    fun dragAClipUpOntoANewTrackAndKeepMovingIt() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()
        val b = state.video("B")
        state.selectedId = b.id
        rule.waitForIdle()
        rule.onRoot().performTouchInput {
            val dp = density
            val labelW = 116 * dp
            val px = (width - labelW) / (state.totalMs * 1.12f)
            val y = (30 + 23) * dp
            down(Offset(labelW + 5_500 * px, y))
            repeat(12) { moveBy(Offset(0f, -6 * dp)) } // up ~1.5 rows
        }
        rule.waitForIdle()
        assertEquals(2, state.lanes.size)
        assertEquals(state.lanes[0].id, state.find(b.id)!!.lane)
        repeat(10) {
            rule.onRoot().performTouchInput { moveBy(Offset(-12 * density, 0f)) }
            rule.waitForIdle()
        }
        rule.onRoot().performTouchInput { up() }
        rule.waitForIdle()
        assertTrue("still moving after the hop: ${state.find(b.id)!!.startMs}", state.find(b.id)!!.startMs < 4_000)
        assertEquals(state.find(b.id)!!.startMs, state.children(b.id)[0].startMs) // sound followed
    }

    @Test
    fun deleteTrayOffersRippleDelete() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        state.selectedId = state.video("A").id
        settle()
        rule.onNodeWithContentDescription("Delete").performClick()
        settle()
        rule.onNodeWithText("Ripple delete").performClick()
        settle()
        assertTrue(state.layers.none { it.name == "A" })
        assertEquals(0L, state.video("B").startMs) // gap closed
    }

    @Test
    fun selectModeSwapsTheTools() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        rule.onNodeWithContentDescription("Select all").assertDoesNotExist()
        state.enterSelectMode(state.video("A").id)
        settle()
        rule.onNodeWithContentDescription("Select all").performClick()
        settle()
        assertEquals(setOf(state.video("A").id, state.video("B").id), state.selection.toSet())
        rule.onNodeWithContentDescription("Deselect").performClick()
        settle()
        assertFalse(state.selectMode)
        assertNull(state.selectedId)
        rule.onNodeWithContentDescription("Select all").assertDoesNotExist()
    }

    @Test
    fun linkIconOnTheSoundRow() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        state.toggleLaneAudio(state.lanes[0].id)
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Unlink sound").performClick()
        rule.waitForIdle()
        assertFalse(state.laneLinked(state.lanes[0].id))
        rule.onNodeWithContentDescription("Link sound").performClick()
        rule.waitForIdle()
        assertTrue(state.laneLinked(state.lanes[0].id))
    }

    /** One drag of a track's label can move it past several tracks. */
    @Test
    fun dragATrackLabelDownTwoPlaces() {
        val state = edit()
        state.moveToLane(listOf(state.video("B").id), -1)
        state.duplicate(state.video("A").id) // a third track, above A's
        state.commit()
        assertEquals(3, state.lanes.size)
        val top = state.lanes[0].id
        val engine = PreviewEngine(rule.activity)
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()
        rule.onRoot().performTouchInput {
            val dp = density
            down(Offset(60 * dp, (30 + 23) * dp))
            repeat(25) { moveBy(Offset(0f, 4 * dp)) } // ~2.2 rows down
            up()
        }
        rule.waitForIdle()
        assertEquals(top, state.lanes[2].id)
    }

    /** Hold the right of the preview: fast-forward; let go: stop. Left: rewind. */
    @Test
    fun holdThePreviewToShuttle() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        engine.setLayers(state.renderLayers())
        engine.seek(3_000)
        rule.onRoot().performTouchInput { down(Offset(width * 0.93f, height * 0.45f)) }
        rule.mainClock.advanceTimeBy(800); ShadowLooper.idleMainLooper()
        assertTrue("fast-forwarding: ${engine.shuttle}", engine.shuttle > 0f)
        rule.onRoot().performTouchInput { up() }
        settle()
        assertEquals(0f, engine.shuttle)
        assertFalse(engine.playing)
        rule.onRoot().performTouchInput { down(Offset(width * 0.78f, height * 0.45f)) }
        rule.mainClock.advanceTimeBy(800); ShadowLooper.idleMainLooper()
        assertTrue("rewinding: ${engine.shuttle}", engine.shuttle < 0f)
        rule.onRoot().performTouchInput { up() }
        settle()
        assertEquals(0f, engine.shuttle)
    }

    @Test
    @Config(qualifiers = "w1100dp-h640dp-land") // a taller screen: the whole rail fits without scrolling
    fun railOffersGroupConsolidateAndMarker() {
        val state = edit()
        val engine = PreviewEngine(rule.activity)
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        state.clearSelection()
        state.enterSelectMode(state.video("A").id); state.toggleSelect(state.video("B").id)
        settle()
        rule.onNodeWithContentDescription("Group").performClick()
        settle()
        assertTrue(state.video("A").group != 0L && state.video("A").group == state.video("B").group)
        rule.onNodeWithContentDescription("Consolidate").performClick()
        settle()
        val c = state.layers.single { it.parentId == null }
        assertEquals(LayerKind.COMPOUND, c.kind)
        rule.onNodeWithContentDescription("Decompose").performClick()
        settle()
        assertTrue(state.layers.none { it.kind == LayerKind.COMPOUND })
        state.clearSelection(); settle()
        rule.onNodeWithContentDescription("Marker").performClick()
        settle()
        assertEquals(1, state.markers.size)
    }
}
