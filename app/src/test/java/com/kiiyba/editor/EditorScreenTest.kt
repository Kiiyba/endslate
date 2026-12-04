package com.kiiyba.editor

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.EditorScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** The whole screen (preview + player + timeline + toolbar), trimming like a person would. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class EditorScreenTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun trimWithFullScreen() {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 8_000))
        state.addClip(ClipInfo(Uri.parse("file:///nope/b.mp4"), 1080, 1920, 5_000))
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        // The editor redraws every frame (playhead clock), so it's never "idle": drive time by hand.
        rule.mainClock.autoAdvance = false
        rule.setContent { EditorScreen(state, engine) }
        rule.mainClock.advanceTimeBy(100)
        rule.mainClock.advanceTimeBy(500)
        ShadowLooper.idleMainLooper()

        // Timeline occupies the left 2/3, under the toolbar; rows begin under a 30dp ruler.
        for (row in 0..1) {
            val clip = state.layers[row]
            state.selectedId = clip.id
            rule.mainClock.advanceTimeBy(100)
            rule.onRoot().performTouchInput {
                val dp = density
                val rail = 46 * dp // vertical toolbar on the left
                val tlW = (width - rail - 14 * dp) * (1f - 0.33f) // divider 14dp, preview 33 %
                val labelW = 116 * dp
                val rowY = (30 + 46 * row + 23) * dp // timeline starts at the top now
                val px = (tlW - labelW) / (state.totalMs * 1.12f)
                val left = rail + labelW + clip.startMs * px + 4 * dp
                val right = rail + labelW + clip.endMs * px - 4 * dp
                swipe(Offset(right, rowY), Offset(right - 60 * dp, rowY), 300)
                swipe(Offset(left, rowY), Offset(left + 40 * dp, rowY), 300)
            }
            rule.mainClock.advanceTimeBy(500)
            ShadowLooper.idleMainLooper()
            rule.mainClock.advanceTimeBy(100)
            println("row $row after trim: ${state.find(clip.id)}")
        }
    }
}
