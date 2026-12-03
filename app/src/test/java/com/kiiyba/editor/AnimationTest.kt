package com.kiiyba.editor

import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AnimationTest {
    private val eps = 1e-4f
    private fun text(start: Long = 0, dur: Long = 4000) =
        Layer(1, LayerKind.TEXT, "T", start, dur, text = "hi")

    @Test
    fun interpolation() {
        val tr = Track(0f, listOf(Keyframe(0, 0f, Ease.LINEAR), Keyframe(1000, 10f, Ease.SMOOTH), Keyframe(2000, 20f, Ease.HOLD), Keyframe(3000, 0f)))
        assertEquals(0f, tr.at(-50), eps)          // before first key: hold first
        assertEquals(5f, tr.at(500), eps)          // linear halfway
        assertEquals(15f, tr.at(1500), eps)        // smooth is symmetric at the midpoint
        assertTrue(tr.at(1250) < 12.5f)            // …and starts slow
        assertEquals(20f, tr.at(2999), eps)        // hold keeps the value until the next key
        assertEquals(0f, tr.at(5000), eps)         // after last key: hold last
    }

    @Test
    fun editingNotAnimatedChangesValue_animatedAutoKeys() {
        var l = text()
        l = l.withValue(Prop.X, 0.2f, 1000)
        assertFalse(l.track(Prop.X).animated)
        assertEquals(0.2f, l.value(Prop.X, 3000), eps)

        l = l.toggleKey(Prop.X, 0)                 // start animating: key at 0 with current value
        l = l.withValue(Prop.X, 0.8f, 2000)        // auto-key at 2s
        assertEquals(2, l.track(Prop.X).keys.size)
        assertEquals(0.2f, l.value(Prop.X, 0), eps)
        assertEquals(0.8f, l.value(Prop.X, 2000), eps)

        l = l.withValue(Prop.X, 0.9f, 2010)        // within a frame of the key: updates it
        assertEquals(2, l.track(Prop.X).keys.size)
        assertEquals(0.9f, l.value(Prop.X, 2000), eps)
    }

    @Test
    fun removingLastKeyStopsAnimatingAndKeepsValue() {
        var l = text().toggleKey(Prop.OPACITY, 500).withValue(Prop.OPACITY, 0.4f, 500)
        l = l.toggleKey(Prop.OPACITY, 500)
        assertFalse(l.track(Prop.OPACITY).animated)
        assertEquals(0.4f, l.value(Prop.OPACITY, 0), eps)
    }

    @Test
    fun splitKeepsMotionOnBothHalves() {
        val s = EditorState()
        s.addText(1000)
        val id = s.layers[0].id
        s.update(id) { it.copy(durationMs = 4000).toggleKey(Prop.X, 0).withValue(Prop.X, 1f, 4000) }
        val before = (0..5000L step 250).map { t -> s.find(id)!!.let { if (it.activeAt(t)) it.value(Prop.X, it.local(t)) else null } }

        assertTrue(s.split(id, 2500))
        val halves = s.layers.filter { it.kind == LayerKind.TEXT }
        val after = (0..5000L step 250).map { t -> halves.firstOrNull { it.activeAt(t) }?.let { it.value(Prop.X, it.local(t)) } }
        before.zip(after).forEach { (b, a) -> if (b == null) assertEquals(null, a) else assertEquals(b, a!!, eps) }
    }

    @Test
    fun trimmingStartKeepsKeysInPlace() {
        val l = text(start = 1000).toggleKey(Prop.SCALE, 2000).withValue(Prop.SCALE, 3f, 3000)
        val trimmed = l.copy(startMs = 1500, durationMs = l.durationMs - 500).shiftKeys(-500)
        // same timeline moment, same value
        for (t in listOf(3000L, 3500L, 4000L, 4900L)) {
            assertEquals(l.value(Prop.SCALE, l.local(t)), trimmed.value(Prop.SCALE, trimmed.local(t)), eps)
        }
    }

    @Test
    fun keyframesSaveAndLoad() {
        val s = EditorState()
        s.addClip(ClipInfo(Uri.parse("content://x/1"), 1080, 1920, 5000))
        val id = s.layers[0].id
        s.update(id) {
            it.toggleKey(Prop.ROTATION, 0).withValue(Prop.ROTATION, 45f, 1200).setEase(Prop.ROTATION, 0, Ease.HOLD)
                .withValue(Prop.OPACITY, 0.5f, 0)
        }
        val p = s.snapshot()
        assertEquals(p, ProjectStore.fromJson(JSONObject(ProjectStore.toJson(p).toString())))
    }

    @Test
    fun oldProjectsWithPlainXYSizeStillLoad() {
        val legacy = JSONObject(
            """{"layers":[{"id":3,"kind":"TEXT","name":"Text 1","start":0,"duration":3000,"text":"old","x":0.25,"y":0.75,"size":0.1}]}"""
        )
        val l = ProjectStore.fromJson(legacy).layers[0]
        assertEquals(0.25f, l.value(Prop.X, 0), eps)
        assertEquals(0.75f, l.value(Prop.Y, 0), eps)
        assertEquals(0.1f, l.value(Prop.TEXT_SIZE, 0), eps)
        assertEquals(1f, l.value(Prop.SCALE, 0), eps)
    }
}
