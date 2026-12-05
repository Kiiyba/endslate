package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Builds the real export plan (everything short of encoding) for an edit shaped like a real
 * one: a 4K clip on top of a tall screen recording, plus text and a gap.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExportPlanTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val clip4 = Uri.parse("file:///nope/clip4.mp4")
    private val clip1 = Uri.parse("file:///nope/clip1.mp4")
    private val sizes = mapOf(clip4 to (3840 to 2160), clip1 to (1080 to 2340))

    private fun layers(): List<Layer> = listOf( // top row first
        Layer(3, LayerKind.TEXT, "Text 1", 500, 3000, text = "hello"),
        Layer(2, LayerKind.VIDEO, "Clip 4", 2200, 6000, uri = clip4, sourceDurationMs = 40993)
            .toggleKey(Prop.SCALE, 0).withValue(Prop.SCALE, 0.5f, 2000)
            .withValue(Prop.X, 0.25f, 0),
        Layer(1, LayerKind.VIDEO, "Clip 1", 0, 3000, uri = clip1, sourceDurationMs = 22694),
    )

    private fun plan() = Exporter.buildComposition(
        ctx, layers(), 9000, 1080, 2340, 60f, mutableListOf<File>(),
    ) { sizes.getValue(it) }

    @Test
    fun planBuilds() {
        val c = plan() // threw "trackTypes must only contain…" in 0.7
        assertEquals(4, c.sequences.size) // timing track + 3 layers
        assertEquals(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO), c.sequences[0].trackTypes)
        assertEquals(setOf(C.TRACK_TYPE_VIDEO), c.sequences[1].trackTypes)          // text: picture only
        assertEquals(setOf(C.TRACK_TYPE_VIDEO), c.sequences[2].trackTypes)          // clip: its sound is an audio layer
    }

    @Test
    fun layersAreVisibleOnlyInTheirOwnTime() {
        val s = plan().videoCompositorSettings
        fun alpha(input: Int, ms: Long) = (s.getOverlaySettings(input, ms * 1000) as StaticOverlaySettings).alphaScale
        assertEquals(0f, alpha(0, 1000), 0f)        // timing track: never seen
        assertEquals(0f, alpha(1, 100), 0f)         // text before it starts
        assertEquals(1f, alpha(1, 1000), 0f)
        assertEquals(0f, alpha(1, 4000), 0f)        // and after it ends
        assertEquals(0f, alpha(2, 1000), 0f)        // clip 4 during its leading gap
        assertEquals(1f, alpha(2, 3000), 0f)
        assertEquals(1f, alpha(3, 1000), 0f)        // clip 1 at the bottom
        assertEquals(0f, alpha(3, 5000), 0f)        // clip 1 ended: no frozen last frame
    }

    @Test
    fun transformsFollowKeyframesAndStayInsideTheFrame() {
        val s = plan().videoCompositorSettings
        val start = s.getOverlaySettings(2, 2_200_000) as StaticOverlaySettings
        val mid = s.getOverlaySettings(2, 3_200_000) as StaticOverlaySettings
        assertEquals(1f, start.scale.first, 1e-4f)
        assertTrue(mid.scale.first < 1f)            // animating down towards 0.5
        assertEquals(-0.5f, start.backgroundFrameAnchor.first, 1e-4f) // x = 0.25 of the frame
        for (input in 0..3) for (ms in 0L..9000L step 250) {
            val a = (s.getOverlaySettings(input, ms * 1000) as StaticOverlaySettings).backgroundFrameAnchor
            assertTrue(a.first in -1f..1f && a.second in -1f..1f)
        }
    }

    /** Every picture track runs to the very end, so none finishes early and gets its last frame held. */
    @Test
    fun everyPictureTrackLastsTheWholeVideo() {
        val c = plan()
        val ls = layers()
        for (i in 1..3) {
            val items = c.sequences[i].editedMediaItems
            val gaps = items.filter { it.mediaItem.localConfiguration == null } // gaps have no file
            val gapUs = gaps.sumOf { it.durationUs }
            assertEquals("track $i", 9_000_000L, gapUs + ls[i - 1].durationMs * 1000)
            assertTrue("track $i ends blank", items.last().mediaItem.localConfiguration == null)
        }
    }
}
