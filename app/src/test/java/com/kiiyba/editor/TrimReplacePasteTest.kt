package com.kiiyba.editor

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrimReplacePasteTest {
    // 30 fps so every value lands on a frame
    private fun clip(name: String, dur: Long, src: Long = 10_000, audio: Boolean = true) =
        ClipInfo(Uri.parse("file:///$name.mp4"), 1080, 1920, src, 30f, audio, name = name).let { it to dur }

    /** A 0–3 s, B 3–6 s (each from 10 s sources, with sound), plus a title spanning 2–4 s. */
    private fun edit(): EditorState = EditorState().apply {
        for ((info, dur) in listOf(clip("A", 3000), clip("B", 3000))) {
            val ref = addToPool(info)
            setMarks(ref.id, 0, dur)
            place(ref.id, 0, EditMode.APPEND)
        }
        val t = addText(2000)
        update(t) { it.copy(durationMs = 2000) }
        commit()
    }
    private fun EditorState.v(n: String) = layers.first { it.kind == LayerKind.VIDEO && it.name == n }
    private fun EditorState.sound(of: Layer) = layers.first { it.parentId == of.id }
    private fun EditorState.title() = layers.first { it.kind == LayerKind.TEXT }

    @Test
    fun rippleTailOutPushesEverythingAfter_andLeavesSpanningLayers() {
        val s = edit()
        val orig = s.layers.toList()
        val applied = s.rippleTrim(orig, s.v("A").id, head = false, requestedMs = 1000)
        assertEquals(1000L, applied)
        assertEquals(4000L, s.v("A").endMs)
        assertEquals(4000L, s.v("B").startMs)               // pushed, no overlap
        assertEquals(4000L, s.sound(s.v("A")).endMs)        // its sound trimmed with it
        assertEquals(4000L, s.sound(s.v("B")).startMs)      // the next clip's sound moved too
        assertEquals(2000L, s.title().startMs)              // spanning layer untouched
    }

    @Test
    fun rippleTailInPullsEverythingBack_noGap() {
        val s = edit()
        s.rippleTrim(s.layers.toList(), s.v("A").id, head = false, requestedMs = -1000)
        assertEquals(2000L, s.v("A").endMs)
        assertEquals(2000L, s.v("B").startMs)               // gap closed
    }

    @Test
    fun rippleHeadInCutsTheStartAndPullsTheRestIn() {
        val s = edit()
        s.rippleTrim(s.layers.toList(), s.v("A").id, head = true, requestedMs = 500)
        val a = s.v("A")
        assertEquals(0L, a.startMs)                         // stays where it starts
        assertEquals(500L, a.sourceInMs)                    // first frame is later
        assertEquals(2500L, a.endMs)
        assertEquals(2500L, s.v("B").startMs)               // pulled in, no gap
        assertEquals(500L, s.sound(a).sourceInMs)           // sound stays in sync
    }

    @Test
    fun rippleRespectsTheSource() {
        val s = edit()
        // A shows 0–3 s of a 10 s file: the head can't reveal frames before 0
        assertEquals(0L, s.rippleTrim(s.layers.toList(), s.v("A").id, head = true, requestedMs = -2000))
        // and the tail can't go past the end of the file
        assertEquals(7000L, s.rippleTrim(s.layers.toList(), s.v("A").id, head = false, requestedMs = 99_000))
    }

    @Test
    fun slipMovesTheFramesNotTheClip() {
        val s = edit()
        val orig = s.layers.toList()
        s.slip(orig, s.v("B").id, 2000)
        val b = s.v("B")
        assertEquals(3000L, b.startMs); assertEquals(3000L, b.durationMs)
        assertEquals(2000L, b.sourceInMs)
        assertEquals(2000L, s.sound(b).sourceInMs)          // sound slips with it
        s.slip(orig, s.v("B").id, 50_000)
        assertEquals(7000L, s.v("B").sourceInMs)            // stops at the end of the source
        s.slip(orig, s.v("B").id, -50_000)
        assertEquals(0L, s.v("B").sourceInMs)
    }

    @Test
    fun replaceKeepsEverythingButTheSource() {
        val s = edit()
        val a = s.v("A")
        s.update(a.id) { it.withValue(Prop.SCALE, 1.5f, 0).toggleKey(Prop.X, 0).withValue(Prop.X, 0.2f, 2000) }
        val (info, _) = clip("C", 0, src = 8000)
        val ref = s.addToPool(info)
        s.setMarks(ref.id, 1000, 8000)
        assertTrue(s.replace(a.id, ref.id))
        val r = s.find(a.id)!!
        assertEquals(info.uri, r.uri)
        assertEquals(1000L, r.sourceInMs)                   // from the pool's In point
        assertEquals(0L, r.startMs); assertEquals(3000L, r.durationMs)
        assertEquals(1.5f, r.value(Prop.SCALE, 0), 1e-4f)   // transforms and keyframes kept
        assertTrue(r.track(Prop.X).animated)
        assertEquals(info.uri, s.sound(r).uri)              // its sound swapped too
    }

    @Test
    fun replaceWithAShortSourceShortensTheClip() {
        val s = edit()
        val (info, _) = clip("Short", 0, src = 2000, audio = false)
        val ref = s.addToPool(info)
        s.replace(s.v("A").id, ref.id)
        val a = s.layers.first { it.uri == info.uri }
        assertEquals(2000L, a.durationMs)                   // filled what it could
        assertFalse(s.layers.any { it.parentId == a.id })   // new source has no sound
    }

    @Test
    fun pasteAppliesOnlyTickedPropertiesToEverySelectedLayer() {
        val s = edit()
        val a = s.v("A")
        s.update(a.id) { it.withValue(Prop.ROTATION, 30f, 0).toggleKey(Prop.OPACITY, 0).withValue(Prop.OPACITY, 0f, 3000) }
        s.copyProps(a.id)
        s.selectedId = s.v("B").id
        s.enterSelectMode(s.title().id)                      // paste onto clip B and the title
        s.pasteProps(setOf(Prop.ROTATION, Prop.OPACITY), stretch = false)
        for (l in listOf(s.v("B"), s.title())) {
            assertEquals(30f, l.value(Prop.ROTATION, 0), 1e-4f)
            assertEquals(3000L, l.track(Prop.OPACITY).keys.last().t) // keyframes kept as copied
            assertEquals(1f, l.value(Prop.SCALE, 0), 1e-4f)          // not ticked: unchanged
        }
    }

    @Test
    fun pasteCanStretchKeyframesToFit() {
        val s = edit()
        val a = s.v("A")                                     // 3 s long
        s.update(a.id) { it.toggleKey(Prop.OPACITY, 0).withValue(Prop.OPACITY, 0f, 3000) }
        s.copyProps(a.id)
        s.selectedId = s.title().id                          // 2 s long
        s.pasteProps(setOf(Prop.OPACITY), stretch = true)
        assertEquals(2000L, s.title().track(Prop.OPACITY).keys.last().t)
    }
}
