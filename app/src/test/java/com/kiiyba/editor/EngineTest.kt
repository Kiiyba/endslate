package com.kiiyba.editor

import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The timeline clock on its own (a text-only edit = all gaps, no video decoding needed). */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EngineTest {
    private fun engineFor(vararg texts: Pair<Long, Long>): PreviewEngine {
        val layers = texts.mapIndexed { i, (start, dur) -> Layer(i + 1L, LayerKind.TEXT, "T$i", start, dur, text = "x") }
        return PreviewEngine(ApplicationProvider.getApplicationContext()).apply {
            fps = 30f
            setLayers(layers)
        }
    }

    @Test
    fun clockAdvancesWithRealTimeAndStaysOnFrames() {
        val e = engineFor(0L to 3000L)
        e.play()
        repeat(60) { e.tick(16) } // ~1 second of 60 Hz screen frames
        assertEquals(snapToFrame(960, 30f), e.playhead)
        assertEquals(e.playhead, snapToFrame(e.playhead, 30f))
        e.release()
    }

    @Test
    fun aStalledFrameDoesNotFlingThePlayhead() {
        val e = engineFor(0L to 10_000L)
        e.play()
        e.tick(5_000) // app was frozen for 5 s
        assertTrue("jumped to ${e.playhead}", e.playhead <= 100)
        e.release()
    }

    @Test
    fun crossesSegmentsAndLoopsAtTheEnd() {
        // 0–1 s text, 1–2 s nothing, 2–3 s text: three segments
        val e = engineFor(0L to 1000L, 2000L to 1000L)
        e.play()
        repeat(150) { e.tick(16) } // 2.4 s
        assertEquals(snapToFrame(2400, 30f), e.playhead)
        repeat(50) { e.tick(16) }  // past 3 s: loops back to the start
        assertTrue("expected a loop, at ${e.playhead}", e.playhead < 500)
        e.release()
    }

    @Test
    fun longPlaybackKeepsRealTime() {
        val e = engineFor(0L to 20_000L)
        e.play()
        repeat(600) { e.tick(16) } // 9.6 s of screen frames
        assertEquals(snapToFrame(9_600, 30f), e.playhead)
        e.release()
    }

    @Test
    fun pauseStopsTheClock() {
        val e = engineFor(0L to 3000L)
        e.play(); repeat(10) { e.tick(16) }
        e.pause()
        val at = e.playhead
        repeat(30) { e.tick(16) }
        assertEquals(at, e.playhead)
        e.release()
    }

    /** Stepping one frame must actually move the picture (60 fps: 17 ms steps). */
    @Test
    fun oneFrameStepsReachThePlayer() {
        val e = PreviewEngine(androidx.test.core.app.ApplicationProvider.getApplicationContext())
        e.fps = 60f
        val clip = Layer(1, LayerKind.VIDEO, "clip", 0, 5_000, uri = android.net.Uri.parse("file:///nope/a.mp4"))
        e.setLayers(listOf(clip))
        e.seek(1_000)
        val k = (0 until PreviewEngine.MAX_PLAYERS).first { e.slotLayerId[it] == clip.id }
        e.players[k].seekTo(1_000) // as a real, loaded clip would be: sitting exactly on the frame
        val before = e.players[k].currentPosition
        assertTrue("set up: $before", before == 1_000L)
        e.seek(com.kiiyba.editor.ui.stepFrame(e.playhead, 60f, +1))
        val after = e.players[k].currentPosition
        assertTrue("player moved $before → $after", after - before in 10..25)
    }
}


class DriftTest {
    @org.junit.Test
    fun driftIsCorrectedGentlyBySpeed() {
        org.junit.Assert.assertEquals(1f, PreviewEngine.driftSpeed(10), 0f)      // within a frame: leave it
        org.junit.Assert.assertEquals(0.95f, PreviewEngine.driftSpeed(300), 1e-4f) // ahead: slow down, at most 5 %
        org.junit.Assert.assertEquals(1.05f, PreviewEngine.driftSpeed(-300), 1e-4f) // behind: speed up
        org.junit.Assert.assertEquals(0.96f, PreviewEngine.driftSpeed(40), 1e-4f)
    }
}
