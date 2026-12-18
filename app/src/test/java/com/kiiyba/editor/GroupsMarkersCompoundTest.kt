package com.kiiyba.editor

import android.net.Uri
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

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GroupsMarkersCompoundTest {
    private val clipA = ClipInfo(Uri.parse("file:///a.mp4"), 1080, 1920, 4000, 30f, hasAudio = true, name = "A")
    private val clipB = ClipInfo(Uri.parse("file:///b.mp4"), 1080, 1920, 3000, 30f, hasAudio = true, name = "B")

    /** A 0–4 s and B 4–7 s on one track, plus text 1–4 s on a track above. */
    private fun edit() = EditorState().apply { addClip(clipA); addClip(clipB); addText(1000); clearSelection() }
    private fun EditorState.byName(n: String) = layers.first { it.parentId == null && it.name == n }

    // ---------- groups ----------

    @Test
    fun groupedClipsArePickedAndMovedTogether() {
        val s = edit()
        val a = s.byName("A"); val t = s.byName("Text 1")
        s.enterSelectMode(a.id); s.toggleSelect(t.id)
        assertTrue(s.canGroup)
        s.groupSelected()
        s.clearSelection()
        s.pick(t.id)                                          // one tap…
        assertEquals(setOf(a.id, t.id), s.selection.toSet())  // …picks the group
        val moving = s.withLinked(s.selection)
        assertTrue(s.children(a.id)[0].id in moving)          // with A's sound
        assertTrue(s.canUngroup && !s.canGroup)
        s.ungroupSelected()
        s.clearSelection(); s.pick(t.id)
        assertEquals(listOf(t.id), s.selection.toList())
    }

    @Test
    fun duplicatingAGroupMakesANewGroup() {
        val s = edit()
        val a = s.byName("A"); val t = s.byName("Text 1")
        s.enterSelectMode(a.id); s.toggleSelect(t.id); s.groupSelected()
        val g = s.find(a.id)!!.group
        s.duplicateSelected()
        val copies = s.selection.mapNotNull { s.find(it) }
        assertTrue(copies.all { it.group != 0L && it.group != g && it.group == copies[0].group })
    }

    // ---------- markers ----------

    @Test
    fun markersOnTheTimelineOrOnTheSelectedClip() {
        val s = edit()
        s.toggleMarker(2500)                                  // nothing selected → timeline
        assertEquals(listOf(2500L), s.markers.toList())
        s.toggleMarker(2500)                                  // again → removed
        assertTrue(s.markers.isEmpty())
        val b = s.byName("B")
        s.selectedId = b.id
        s.toggleMarker(5000)                                  // on B, 1 s in
        assertEquals(listOf(1000L), s.find(b.id)!!.markers)
        s.toggleMarker(2000)                                  // B selected but not under the playhead → timeline
        assertEquals(listOf(2000L), s.markers.toList())
        assertEquals(setOf(2000L, 5000L), s.markerTimes().toSet())
    }

    @Test
    fun clipMarkersStayOnTheirMomentThroughTrimsAndSplits() {
        val s = edit()
        val b = s.byName("B")
        s.selectedId = b.id
        s.toggleMarker(5000)                                  // 1 s into B
        s.trim(s.layers.toList(), b.id, head = true, edgeMs = 4500)
        assertEquals(listOf(500L), s.find(b.id)!!.markers)    // still at 5 s on the timeline
        assertEquals(listOf(5000L), s.markerTimes() - s.markers)
        s.split(b.id, 6000)
        assertEquals(listOf(5000L), s.markerTimes() - s.markers) // only the half that contains it shows it
    }

    @Test
    fun markersAreSaved() {
        val s = edit()
        s.toggleMarker(1500)
        s.selectedId = s.byName("B").id
        s.toggleMarker(6000)
        val back = EditorState(ProjectStore.fromJson(ProjectStore.toJson(s.snapshot())))
        assertEquals(listOf(1500L), back.markers.toList())
        assertEquals(listOf(2000L), back.byName("B").markers)
    }

    // ---------- compound clips ----------

    @Test
    fun consolidateFoldsClipsIntoOne_andOpensUpForPlayback() {
        val s = edit()
        val a = s.byName("A"); val b = s.byName("B")
        s.enterSelectMode(a.id); s.toggleSelect(b.id)
        val c = s.find(s.compoundSelected()!!)!!
        assertEquals(LayerKind.COMPOUND, c.kind)
        assertEquals(0L, c.startMs); assertEquals(7000L, c.durationMs)
        assertNull(s.find(a.id)); assertTrue(s.layers.none { it.parentId == a.id }) // folded away
        assertEquals(1, s.layers.count { it.parentId == null && it.kind != LayerKind.TEXT })
        // what plays: both clips and their sound, in place
        val shown = s.renderLayers()
        val videos = shown.filter { it.kind == LayerKind.VIDEO }.sortedBy { it.startMs }
        assertEquals(listOf(0L to 4000L, 4000L to 3000L), videos.map { it.startMs to it.durationMs })
        assertEquals(2, shown.count { it.kind == LayerKind.AUDIO && it.parentId != null })
        assertTrue(shown.filter { it.parentId != null }.all { k -> shown.any { it.id == k.parentId } })
    }

    @Test
    fun trimmingAndSplittingACompoundCutsWhatsInside() {
        val s = edit()
        val a = s.byName("A"); val b = s.byName("B")
        s.enterSelectMode(a.id); s.toggleSelect(b.id)
        val cId = s.compoundSelected()!!
        s.trim(s.layers.toList(), cId, head = true, edgeMs = 1000)
        var videos = s.renderLayers().filter { it.kind == LayerKind.VIDEO }.sortedBy { it.startMs }
        assertEquals(1000L, videos[0].startMs); assertEquals(1000L, videos[0].sourceInMs) // A starts 1 s in
        assertEquals(4000L, videos[1].startMs)                                          // B unchanged
        s.split(cId, 5000)
        videos = s.renderLayers().filter { it.kind == LayerKind.VIDEO }.sortedBy { it.startMs }
        assertEquals(listOf(1000L, 4000L, 5000L), videos.map { it.startMs })
        assertEquals(1000L, videos[2].sourceInMs)                                       // B from 1 s in
        // the halves can't be trimmed past what's inside
        s.trim(s.layers.toList(), cId, head = true, edgeMs = -500)
        assertEquals(0L, s.find(cId)!!.startMs)
    }

    @Test
    fun decomposePutsTheClipsBack() {
        val s = edit()
        val a = s.byName("A"); val b = s.byName("B")
        val laneBefore = a.lane
        s.enterSelectMode(a.id); s.toggleSelect(b.id)
        val cId = s.compoundSelected()!!
        s.moveGroup(mapOf(cId to 0L), 2000)                  // move the compound 2 s later
        s.decompose(cId)
        assertNull(s.find(cId))
        val vids = s.layers.filter { it.kind == LayerKind.VIDEO }.sortedBy { it.startMs }
        assertEquals(listOf(2000L, 6000L), vids.map { it.startMs })
        assertTrue(vids.all { s.children(it.id).size == 1 })  // sound back under each clip
        assertEquals(1, vids.map { it.lane }.distinct().size)
        assertTrue(s.lane(vids[0].lane) != null)
        assertTrue(laneBefore != 0L)
        s.undo()
        s.undo()
        assertTrue(s.find(cId) == null && s.find(a.id) != null) // undo goes back through it all
    }

    @Test
    fun compoundsAreSavedAndExportOpensThemUp() {
        val s = edit()
        val a = s.byName("A"); val b = s.byName("B")
        s.enterSelectMode(a.id); s.toggleSelect(b.id)
        val cId = s.compoundSelected()!!
        val back = EditorState(ProjectStore.fromJson(ProjectStore.toJson(s.snapshot())))
        assertEquals(s.find(cId), back.find(cId))
        assertEquals(s.renderLayers(), back.renderLayers())
        assertFalse(back.renderLayers().any { it.kind == LayerKind.COMPOUND })
    }

    // ---------- shuttle ----------

    @Test
    fun holdToShuttle() {
        val engine = PreviewEngine(ApplicationProvider.getApplicationContext())
        val s = edit()
        engine.setLayers(s.renderLayers())
        engine.seek(3000)
        engine.startShuttle(forward = true)
        repeat(10) { engine.tick(50) }                       // 0.5 s held at 2×
        assertEquals(4000L, engine.playhead, 40)
        engine.stopShuttle()
        assertEquals(0f, engine.shuttle)
        assertFalse(engine.playing)                          // let go = paused
        engine.startShuttle(forward = false)
        repeat(20) { engine.tick(100) }                      // back past the start: stops at 0
        assertEquals(0L, engine.playhead)
        assertEquals(0f, engine.shuttle)
    }

    private fun assertEquals(expected: Long, actual: Long, tol: Long) =
        assertTrue("$actual not within $tol of $expected", kotlin.math.abs(expected - actual) <= tol)
}
