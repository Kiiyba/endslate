package com.kiiyba.editor

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FramesTest {
    @Test
    fun snapping() {
        assertEquals(1000L, snapToFrame(1010, 30f))
        assertEquals(1033L, snapToFrame(1020, 30f))
        assertEquals(1017L, snapToFrame(1010, 60f))
        assertEquals(1001L, snapToFrame(1000, 29.97f)) // frame 30 at 29.97 fps
        // every snapped time is a fixed point
        for (ms in 0L..5000L step 7) {
            val s = snapToFrame(ms, 29.97f)
            assertEquals(s, snapToFrame(s, 29.97f))
        }
    }

    @Test
    fun timecode() {
        assertEquals("0:00:00", formatTimecode(0, 30f))
        assertEquals("0:01:15", formatTimecode(1500, 30f))
        assertEquals("1:02:29", formatTimecode(62_960, 30f))
        assertEquals("1:03:00", formatTimecode(62_990, 30f)) // rounds to the nearest frame
        assertEquals("0:00:59", formatTimecode(990, 60f))
    }

    @Test
    fun wobblyPhoneRatesNormalize() {
        assertEquals(30f, normalizeFps(29.98f))
        assertEquals(60f, normalizeFps(59.7f))
        assertEquals(29.97f, normalizeFps(29.97f))
        assertEquals(30f, normalizeFps(0f))
        assertEquals(120f, normalizeFps(120f))
    }

    @Test
    fun playheadAlwaysOnAFrame() {
        val state = EditorState()
        state.addClip(ClipInfo(Uri.parse("file:///nope.mp4"), 1080, 1920, 5_000, 30f))
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        engine.fps = 30f
        engine.setSegments(buildSegments(state.layers.toList()))
        for (t in listOf(17L, 1010L, 2499L, 3333L, 4987L)) {
            engine.seek(t)
            assertEquals(snapToFrame(t, 30f), engine.playhead)
        }
        engine.release()
    }

    @Test
    fun firstClipSetsProjectFrameRate() {
        val s = EditorState()
        s.addClip(ClipInfo(Uri.parse("file:///a.mp4"), 1080, 1920, 4_000, 60f))
        s.addClip(ClipInfo(Uri.parse("file:///b.mp4"), 1080, 1920, 4_000, 30f))
        assertEquals(60f, s.fps)
        s.layers.forEach { assertEquals(it.startMs, snapToFrame(it.startMs, 60f)) }
    }
}
