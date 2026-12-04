package com.kiiyba.editor

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The player pool: every clip under the playhead gets a player; upcoming clips are preloaded. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LayerStackTest {
    private fun clip(id: Long, start: Long, dur: Long) =
        Layer(id, LayerKind.VIDEO, "C$id", start, dur, uri = Uri.parse("file:///nope/$id.mp4"), sourceDurationMs = dur)

    private fun engine(vararg layers: Layer) = PreviewEngine(ApplicationProvider.getApplicationContext()).apply {
        fps = 30f
        setLayers(layers.toList())
    }

    private fun PreviewEngine.onScreen() =
        (0 until PreviewEngine.MAX_PLAYERS).filter { slotActive[it] }.mapNotNull { slotLayerId[it] }.toSet()
    private fun PreviewEngine.loaded() = slotLayerId.filterNotNull().toSet()

    @Test
    fun overlappingClipsAreBothOnScreen() {
        // Clip 4 on top, starting inside clip 1: both should play where they overlap.
        val e = engine(clip(4, 2200, 3000), clip(1, 0, 3000))
        e.seek(1000); assertEquals(setOf(1L), e.onScreen())
        e.seek(2500); assertEquals(setOf(1L, 4L), e.onScreen())
        e.seek(4000); assertEquals(setOf(4L), e.onScreen())
        e.release()
    }

    @Test
    fun upcomingClipIsPreloadedButNotShown() {
        val e = engine(clip(1, 0, 2000), clip(2, 2000, 2000))
        e.seek(1000)
        assertEquals(setOf(1L), e.onScreen())
        assertTrue(2L in e.loaded())   // waiting on its first frame
        e.release()
    }

    @Test
    fun gapShowsNothing() {
        val e = engine(clip(1, 0, 1000), clip(2, 3000, 1000))
        e.seek(1500)
        assertTrue(e.onScreen().isEmpty())
        e.release()
    }

    @Test
    fun hiddenLayersAreIgnoredAndPoolIsCapped() {
        val many = (1L..6L).map { clip(it, 0, 3000) } + clip(9, 0, 3000).copy(visible = false)
        val e = engine(*many.toTypedArray())
        e.seek(1000)
        assertEquals(PreviewEngine.MAX_PLAYERS, e.onScreen().size)
        assertFalse(9L in e.loaded())
        e.release()
    }
}
