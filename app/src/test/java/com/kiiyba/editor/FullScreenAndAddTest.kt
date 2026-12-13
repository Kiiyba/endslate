package com.kiiyba.editor

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.activity.ComponentActivity
import androidx.media3.common.util.UnstableApi
import com.kiiyba.editor.ui.EditorScreen
import org.junit.Assert.assertEquals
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
class FullScreenAndAddTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun settle() { repeat(3) { rule.mainClock.advanceTimeBy(300); ShadowLooper.idleMainLooper() } }

    private fun setUp(): Pair<EditorState, PreviewEngine> {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 8_000))
        val engine = PreviewEngine(rule.activity)
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        settle()
        return state to engine
    }

    @Test
    fun doubleTapPreviewGoesFullScreenAndBackReturns() {
        val (state, _) = setUp()
        val label = state.layers.first { it.kind == LayerKind.VIDEO }.name
        assertTrue(rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty())

        // the preview is the right-hand part of the screen
        rule.onRoot().performTouchInput { doubleClick(Offset(width * 0.84f, height * 0.45f)) }
        settle()
        assertTrue("timeline should step aside", rule.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty())

        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        settle()
        assertTrue("timeline is back", rule.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun plusMenuAddsAnAdjustmentLayerWithColourControls() {
        val (state, _) = setUp()
        // + is the third button on the rail (after Projects and Media)
        rule.onRoot().performTouchInput { click(Offset(23 * density, (4 + 34 + 7 + 34 + 17) * density)) }
        settle()
        rule.onNodeWithText("Adjustment layer").performClick()
        settle()
        assertEquals(LayerKind.ADJUST, state.layers.first().kind)
        rule.onNodeWithText("Exposure").assertExists()
        rule.onNodeWithText("Saturation").assertExists()
    }
}
