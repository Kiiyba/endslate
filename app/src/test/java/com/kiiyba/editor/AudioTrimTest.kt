package com.kiiyba.editor

import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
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

/** Trimming the start of the second half of a split song used to restart it from 0:00. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w800dp-h360dp-land", sdk = [34])
class AudioTrimTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun trimmingTheHeadOfASplitSongKeepsItsPlaceInTheSong() {
        val state = EditorState()
        val ref = state.addToPool(ClipInfo(Uri.parse("file:///song.mp3"), 0, 0, 10_000, 30f, true, MediaKind.AUDIO, "Song"), commitAfter = false)
        state.place(ref.id, 0, EditMode.APPEND)
        val song = state.layers.first()
        state.split(song.id, 5_000)
        val second = state.layers.first { it.id != song.id && it.kind == LayerKind.AUDIO && it.startMs >= 4_900 }
        assertTrue(second.sourceInMs >= 4_900)
        state.selectedId = second.id
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        rule.setContent { Timeline(state, engine, Modifier.fillMaxSize()) }
        rule.waitForIdle()

        rule.onRoot().performTouchInput {
            val dp = density
            val labelW = 116 * dp
            val px = (width - labelW) / (state.totalMs * 1.12f)
            val row = state.rows().indexOfFirst { it.id == second.id }
            val y = (30 + 46 * row + 23) * dp
            val x = labelW + second.startMs * px + 5 * dp // on its left handle
            swipe(Offset(x, y), Offset(x + 60 * dp, y), 300)
        }
        rule.waitForIdle()

        val after = state.find(second.id)!!
        val cut = after.startMs - second.startMs
        assertTrue("head should have been trimmed", cut > 0)
        // the song carries on from where it was, not from the start of the file
        assertEquals(second.sourceInMs + cut, after.sourceInMs)
    }
}
