package com.kiiyba.editor

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** Adjustment layers, blend modes and the maths the preview and the export share. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdjustmentTest {
    private val W = 1080f
    private val H = 1920f

    private fun near(a: Float, b: Float, tol: Float = 1e-3f) = assertTrue("$a vs $b", abs(a - b) < tol)

    @Test
    fun movesCombineLikeDoingThemOneAfterTheOther() {
        val inner = Xform(100f, -40f, 1.5f, 30f)
        val outer = Xform(-20f, 60f, 0.8f, -75f)
        val both = inner.then(outer)
        for ((x, y) in listOf(0f to 0f, 50f to 10f, -300f to 220f)) {
            val (ix, iy) = inner.apply(x, y)
            val (ox, oy) = outer.apply(ix, iy)
            val (bx, by) = both.apply(x, y)
            near(ox, bx, 1e-2f); near(oy, by, 1e-2f)
        }
    }

    @Test
    fun gradeBasics() {
        assertTrue(gradeMatrix(0f, 1f, 1f, 0f, 0f).isIdentity())
        val brighter = gradeMatrix(1f, 1f, 1f, 0f, 0f)
        near(brighter[0], 2f); near(brighter[6], 2f); near(brighter[12], 2f) // +1 stop doubles
        val grey = gradeMatrix(0f, 1f, 0f, 0f, 0f) // no saturation: every channel reads the same mix
        for (c in 0..2) { near(grey[c], grey[5 + c]); near(grey[c], grey[10 + c]) }
        val warm = gradeMatrix(0f, 1f, 1f, 1f, 0f)
        assertTrue(warm[0] > 1f && warm[12] < 1f) // more red, less blue
        val flat = gradeMatrix(0f, 0f, 1f, 0f, 0f) // zero contrast: everything mid grey
        near(flat[0], 0f); near(flat[4], 0.5f)
    }

    @Test
    fun onlyAdjustmentLayersAboveAndOnCount() {
        val clip = Layer(1, LayerKind.VIDEO, "clip", 0, 10_000, uri = Uri.parse("file:///a.mp4"))
        val lower = Layer(2, LayerKind.ADJUST, "lower", 0, 5_000).withValue(Prop.X, 0.6f, 0)       // +108 px
        val upper = Layer(3, LayerKind.ADJUST, "upper", 0, 10_000).withValue(Prop.SCALE, 2f, 0)
            .withValue(Prop.EXPOSURE, 1f, 0)
        val below = Layer(4, LayerKind.ADJUST, "below", 0, 10_000).withValue(Prop.SCALE, 9f, 0)   // under the clip: no effect
        val layers = listOf(upper, lower, clip, below) // top first

        val a = adjustmentsAbove(layers, clip.id, 1_000, W, H)
        // lower moves it right first, then upper doubles everything about the centre
        near(a.move.tx, 216f, 0.5f); near(a.move.s, 2f)
        near(a.colour!![0], 2f) // upper's +1 stop

        val later = adjustmentsAbove(layers, clip.id, 7_000, W, H) // lower has ended
        near(later.move.tx, 0f, 0.5f); near(later.move.s, 2f)

        val hidden = adjustmentsAbove(layers.map { if (it.id == 3L) it.copy(visible = false) else it }, clip.id, 1_000, W, H)
        near(hidden.move.s, 1f); assertNull(hidden.colour)

        // opacity = strength of the grade
        val half = adjustmentsAbove(listOf(upper.withValue(Prop.OPACITY, 0.5f, 0), clip), clip.id, 1_000, W, H)
        near(half.colour!![0], 1.5f)
    }

    @Test
    fun exportPicksTheRightEngine() {
        val clip = Layer(1, LayerKind.VIDEO, "clip", 0, 10_000, uri = Uri.parse("file:///a.mp4"))
        assertFalse(needsCompositor(listOf(clip)))
        assertTrue(needsCompositor(listOf(clip.copy(blend = Blend.SCREEN))))
        assertTrue(needsCompositor(listOf(Layer(2, LayerKind.ADJUST, "a", 0, 1000), clip)))
        assertFalse(needsCompositor(listOf(Layer(2, LayerKind.ADJUST, "a", 0, 1000, visible = false), clip)))

        val sound = Layer(5, LayerKind.AUDIO, "s", 0, 10_000, uri = Uri.parse("file:///a.mp4"), parentId = 1)
        val c = Exporter.buildStackComposition(
            ApplicationProvider.getApplicationContext(),
            listOf(Layer(2, LayerKind.ADJUST, "a", 0, 1000), clip, sound), 10_000, 1080, 1920, 30f,
        )
        // one picture track (carrying our compositor) + the sound; nothing for the library to composite
        assertEquals(2, c.sequences.size)
        assertEquals(setOf(C.TRACK_TYPE_AUDIO), c.sequences[1].trackTypes)
        assertTrue(c.sequences[0].editedMediaItems[0].effects.videoEffects.any { it is StackEffect })
    }

    @Test
    fun cornersAndAdjustmentSamplingAgree() {
        val w = 1080; val h = 1920
        // a full-frame picture, not moved, fills clip space exactly
        val c = StackMaths.corners(w.toFloat(), h.toFloat(), Xform.NONE, w, h)
        assertEquals(listOf(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f), c.toList())

        // For an adjustment move: a point of the picture lands somewhere; reading back from
        // there must give the same point of the picture.
        val move = Xform(120f, -300f, 1.7f, 33f)
        val m = StackMaths.inverseUv(move, w, h)
        for ((u, v) in listOf(0.5f to 0.5f, 0.2f to 0.9f, 0.75f to 0.1f)) {
            val (qx, qy) = move.apply((u - 0.5f) * w, (0.5f - v) * h)
            val u2 = qx / w + 0.5f; val v2 = 0.5f - qy / h
            val ru = m[0] * u2 + m[3] * v2 + m[6]
            val rv = m[1] * u2 + m[4] * v2 + m[7]
            near(ru, u, 1e-3f); near(rv, v, 1e-3f)
        }
    }

    @Test
    fun blendAndAdjustmentLayersSurviveSaving() {
        val s = EditorState()
        s.addClip(ClipInfo(Uri.parse("file:///nope/a.mp4"), 1080, 1920, 5_000))
        val clip = s.layers.first { it.kind == LayerKind.VIDEO }
        s.setBlend(clip.id, Blend.MULTIPLY)
        val adj = s.addAdjustment(1_000)
        s.setProp(adj, Prop.SATURATION, 0.2f, 1_000)
        val back = ProjectStore.fromJson(ProjectStore.toJson(s.snapshot()))
        assertEquals(Blend.MULTIPLY, back.layers.first { it.id == clip.id }.blend)
        val a = back.layers.first { it.id == adj }
        assertEquals(LayerKind.ADJUST, a.kind)
        near(a.value(Prop.SATURATION, 0), 0.2f)
        assertEquals(0, back.layers.indexOf(a)) // added on top
    }

    @Test
    fun frameStepping() {
        val t = com.kiiyba.editor.ui.stepFrame(1_000, 30f, +1)
        assertEquals(1_033L, t)
        assertEquals(967L, com.kiiyba.editor.ui.stepFrame(1_000, 30f, -1))
        assertEquals(0L, com.kiiyba.editor.ui.stepFrame(0, 30f, -1)) // not before the start
        assertEquals(1_017L, com.kiiyba.editor.ui.stepFrame(1_000, 60f, +1))
    }
}
