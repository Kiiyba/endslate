package com.kiiyba.editor

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The A/B player hand-offs: the next clip should always be waiting on the other player. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DualPlayerTest {
    private fun clip(id: Long, start: Long, dur: Long) =
        Layer(id, LayerKind.VIDEO, "C$id", start, dur, uri = Uri.parse("file:///nope/$id.mp4"), sourceDurationMs = dur)

    private fun engine(vararg layers: Layer) = PreviewEngine(ApplicationProvider.getApplicationContext()).apply {
        fps = 30f
        setSegments(buildSegments(layers.toList()))
    }

    @Test
    fun nextClipIsPreloadedAndCutSwapsPlayers() {
        val e = engine(clip(1, 0, 2000), clip(2, 2000, 2000))
        val a = e.activeSlot
        assertEquals(1L, e.slotLayerId[a])          // showing clip 1
        assertEquals(2L, e.slotLayerId[1 - a])      // clip 2 already waiting
        e.seek(2500)
        assertNotEquals(a, e.activeSlot)            // cut = swap, no reload
        assertEquals(2L, e.currentLayerId)
        e.seek(500)
        assertEquals(a, e.activeSlot)               // and back again
        assertEquals(1L, e.currentLayerId)
        e.release()
    }

    @Test
    fun gapShowsNothingButNextClipIsReady() {
        val e = engine(clip(1, 0, 1000), clip(2, 2000, 1000))
        e.seek(1500)
        assertFalse(e.videoVisible)
        assertEquals(null, e.currentLayerId)
        assertTrue(2L in e.slotLayerId)             // clip 2 loaded during the gap
        e.seek(2100)
        assertTrue(e.videoVisible)
        assertEquals(2L, e.currentLayerId)
        e.release()
    }

    @Test
    fun higherRowWinsWhereClipsOverlap() {
        // layer list order = rows, first = top. Clip 4 on top, starting inside clip 1.
        val e = engine(clip(4, 2200, 3000), clip(1, 0, 3000))
        e.seek(1000); assertEquals(1L, e.currentLayerId)
        e.seek(2300); assertEquals(4L, e.currentLayerId)
        e.seek(2900); assertEquals(4L, e.currentLayerId)
        e.release()
    }
}
