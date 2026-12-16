package com.kiiyba.editor

import android.net.Uri
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Tracks: many clips per row, linked sound, ripple delete, multi-select helpers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TracksTest {
    private val clipA = ClipInfo(Uri.parse("file:///a.mp4"), 1080, 1920, 4000, 30f, hasAudio = true, name = "A")
    private val clipB = ClipInfo(Uri.parse("file:///b.mp4"), 1080, 1920, 3000, 30f, hasAudio = true, name = "B")
    private val song = ClipInfo(Uri.parse("file:///song.mp3"), 0, 0, 10_000, 30f, true, MediaKind.AUDIO, "Song")

    /** A 0–4 s then B 4–7 s, both on one track, each with linked sound. */
    private fun edit() = EditorState().apply { addClip(clipA); addClip(clipB) }
    private fun EditorState.video(name: String) = layers.first { it.kind == LayerKind.VIDEO && it.name.startsWith(name) && it.parentId == null }

    @Test
    fun appendedClipsShareATrack_andSplittingStaysOnIt() {
        val s = edit()
        assertEquals(1, s.lanes.size)
        val a = s.video("A")
        assertTrue(s.split(a.id, 2000))
        assertEquals(1, s.lanes.size)
        assertEquals(1, s.rows().size)
        assertTrue(s.layers.filter { it.parentId == null }.all { it.lane == a.lane })
    }

    @Test
    fun movingStopsAtTheNeighbour() {
        val s = edit()
        val a = s.video("A"); val b = s.video("B")
        s.moveGroup(s.withLinked(listOf(a.id)).associateWith { s.find(it)!!.startMs }, 2500)
        assertEquals(0L, s.find(a.id)!!.startMs)              // B is right after it: no room
        s.moveGroup(s.withLinked(listOf(b.id)).associateWith { s.find(it)!!.startMs }, 1500)
        assertEquals(5500L, s.find(b.id)!!.startMs)           // free to go later
        assertEquals(5500L, s.children(b.id)[0].startMs)      // its sound came along
        s.moveGroup(s.withLinked(listOf(b.id)).associateWith { s.find(it)!!.startMs }, -5000)
        assertEquals(4000L, s.find(b.id)!!.startMs)           // back, but not into A
    }

    @Test
    fun movingBetweenTracks() {
        val s = edit()
        val a = s.video("A"); val b = s.video("B")
        assertTrue(s.moveToLane(listOf(b.id), -1))           // up: a new track on top
        assertEquals(2, s.lanes.size)
        assertEquals(s.lanes[0].id, s.find(b.id)!!.lane)
        assertEquals(0, s.layers.indexOfFirst { it.id == b.id }) // drawn in front
        s.update(b.id) { it.copy(startMs = 1000) }
        assertFalse(s.moveToLane(listOf(b.id), +1))          // would land on A: refused
        s.update(b.id) { it.copy(startMs = 4000) }
        assertTrue(s.moveToLane(listOf(b.id), +1))
        s.commit()
        assertEquals(1, s.lanes.size)                         // the empty track went
        assertEquals(a.lane, s.find(b.id)!!.lane)
    }

    @Test
    fun trimmingAClipTrimsItsLinkedSound_unlessUnlinked() {
        val s = edit()
        val a = s.video("A")
        val snd = s.children(a.id)[0]
        s.trim(s.layers.toList(), a.id, head = false, edgeMs = 3000)
        assertEquals(3000L, s.find(a.id)!!.durationMs)
        assertEquals(3000L, s.find(snd.id)!!.durationMs)
        // grabbing the sound's edge trims the clip too
        s.trim(s.layers.toList(), snd.id, head = true, edgeMs = 500)
        assertEquals(500L, s.find(a.id)!!.startMs); assertEquals(500L, s.find(a.id)!!.sourceInMs)
        assertEquals(500L, s.find(snd.id)!!.startMs)
        // can't trim past the neighbour
        s.trim(s.layers.toList(), a.id, head = false, edgeMs = 6000)
        assertEquals(4000L, s.find(a.id)!!.endMs)

        s.setLaneLinked(a.lane, false)
        s.trim(s.layers.toList(), a.id, head = false, edgeMs = 2000)
        assertEquals(2000L, s.find(a.id)!!.endMs)
        assertEquals(4000L, s.find(snd.id)!!.endMs)          // unlinked: left alone
    }

    @Test
    fun rippleDeleteClosesTheGapOnItsTrackOnly() {
        val s = edit()
        val pool = s.addToPool(song)
        s.place(pool.id, 0, EditMode.ADD)                    // music on its own track, 0–10 s
        val a = s.video("A"); val b = s.video("B")
        val music = s.layers.first { it.kind == LayerKind.AUDIO && it.parentId == null }
        s.selectedId = a.id
        s.deleteSelected(ripple = true)
        assertNull(s.find(a.id))
        assertTrue(s.layers.none { it.parentId == a.id })    // its sound went too
        assertEquals(0L, s.find(b.id)!!.startMs)              // B slid back into the space
        assertEquals(0L, s.children(b.id)[0].startMs)
        assertEquals(0L, s.find(music.id)!!.startMs)          // other tracks untouched
        assertEquals(10_000L, s.find(music.id)!!.durationMs)
    }

    @Test
    fun plainDeleteLeavesTheGap_andUnlinkedSoundStays() {
        val s = edit()
        val a = s.video("A"); val b = s.video("B")
        val snd = s.children(a.id)[0]
        s.setLaneLinked(a.lane, false)
        s.selectedId = a.id
        s.deleteSelected()
        assertEquals(4000L, s.find(b.id)!!.startMs)           // gap left
        val left = s.find(snd.id)!!
        assertNull(left.parentId)                              // now a sound clip of its own
        assertTrue(s.lane(left.lane)!!.audio)
        assertEquals(0L, left.startMs)
    }

    @Test
    fun selectAfterBeforeAllAndDeselect() {
        val s = edit()
        val a = s.video("A"); val b = s.video("B")
        s.split(b.id, 5000)
        val b2 = s.layers.first { it.parentId == null && it.startMs == 5000L }
        s.selectFrom(4000, after = true)
        assertTrue(s.selectMode)
        assertEquals(setOf(b.id, b2.id), s.selection.toSet())
        s.selectFrom(4000, after = false)
        assertEquals(setOf(a.id, b.id), s.selection.toSet())
        s.selectAll()
        assertEquals(setOf(a.id, b.id, b2.id), s.selection.toSet()) // clips, not their linked sound
        s.clearSelection()
        assertFalse(s.selectMode)
    }

    @Test
    fun duplicateGoesOnANewTrackAbove() {
        val s = edit()
        val b = s.video("B")
        s.duplicate(b.id)
        val copy = s.selected!!
        assertEquals(2, s.lanes.size)
        assertEquals(s.lanes[0].id, copy.lane)
        assertEquals(b.startMs, copy.startMs)
        assertEquals(1, s.children(copy.id).size)
    }

    @Test
    fun oldProjectsGetATrackPerLayer() {
        val s = edit()
        val json = ProjectStore.toJson(s.snapshot())
        // what a 1.1 save looked like: no tracks, one row per layer
        json.remove("lanes")
        val layers = json.getJSONArray("layers")
        for (i in 0 until layers.length()) layers.getJSONObject(i).remove("lane")
        val loaded = EditorState(ProjectStore.fromJson(JSONObject(json.toString())))
        assertEquals(2, loaded.lanes.size)
        val order = loaded.layers.filter { it.parentId == null }.map { it.name }
        assertEquals(order, loaded.rows().map { r -> loaded.clipsIn(r.lane.id).single().name })
    }

    @Test
    fun tracksSurviveSaving() {
        val s = edit()
        val b = s.video("B")
        s.moveToLane(listOf(b.id), -1)
        s.setLaneLinked(s.find(b.id)!!.lane, false)
        s.commit()
        val back = EditorState(ProjectStore.fromJson(ProjectStore.toJson(s.snapshot())))
        assertEquals(s.lanes.toList(), back.lanes.toList())
        assertEquals(s.find(b.id)!!.lane, back.find(b.id)!!.lane)
        assertFalse(back.children(b.id)[0].linked)
    }
}
