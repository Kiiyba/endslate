package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.unitFor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioTest {
    private val clipA = ClipInfo(Uri.parse("file:///a.mp4"), 1080, 1920, 4000, 30f, hasAudio = true, name = "A")
    private val clipB = ClipInfo(Uri.parse("file:///b.mp4"), 1080, 1920, 3000, 30f, hasAudio = true, name = "B")
    private val song = ClipInfo(Uri.parse("file:///song.mp3"), 0, 0, 10_000, 30f, true, MediaKind.AUDIO, "Song")

    private fun twoClips() = EditorState().apply { addClip(clipA); addClip(clipB) }
    private fun EditorState.video(name: String) = layers.first { it.kind == LayerKind.VIDEO && it.name == name }

    @Test
    fun clipsGetAttachedAudioShownOnlyWhenOpen() {
        val s = twoClips()
        val a = s.video("A")
        assertEquals(1, s.children(a.id).size)
        assertEquals(1, s.rows().size)                        // both clips on one track; sound hidden
        s.toggleAudioOpen(a.id)
        val rows = s.rows()
        assertEquals(2, rows.size)
        assertTrue(rows[1].sound && rows[1].lane.id == a.lane) // the sound row, right under its track
        assertEquals(1, s.rowOf(s.children(a.id)[0].id))
    }

    @Test
    fun splitDuplicateDeleteCarryTheAudio() {
        val s = twoClips()
        val a = s.video("A")
        assertTrue(s.split(a.id, 2000))
        val right = s.layers.first { it.kind == LayerKind.VIDEO && it.startMs == 2000L && it.uri == clipA.uri }
        assertEquals(1, s.children(a.id).size)
        assertEquals(1, s.children(right.id).size)            // the sound was cut with it
        assertEquals(2000L, s.children(right.id)[0].startMs)

        s.duplicate(right.id)
        val copy = s.selected!!
        assertEquals(1, s.children(copy.id).size)
        s.delete(copy.id)
        assertTrue(s.layers.none { it.parentId == copy.id })   // no orphaned sound
    }

    @Test
    fun linkedSoundAndClipMoveTogether_unlinkedSoundMovesAlone() {
        val s = twoClips()
        val a = s.video("A")
        val snd = s.children(a.id)[0]
        assertEquals(setOf(a.id, snd.id), s.withLinked(listOf(a.id)))
        assertEquals(setOf(a.id, snd.id), s.withLinked(listOf(snd.id))) // grabbing the sound brings the clip
        s.setLaneLinked(a.lane, false)
        assertEquals(setOf(a.id), s.withLinked(listOf(a.id)))
        assertEquals(setOf(snd.id), s.withLinked(listOf(snd.id)))
    }

    @Test
    fun insertRipplesAndCutsWhatCrossesThePlayhead() {
        val s = twoClips()                                    // A 0–4 s, B 4–7 s
        val bId = s.video("B").id
        val pool = s.addToPool(clipB)
        s.setMarks(pool.id, 500, 1500)                        // a 1 s piece
        s.place(pool.id, 2000, EditMode.INSERT)
        val aParts = s.layers.filter { it.kind == LayerKind.VIDEO && it.uri == clipA.uri }.sortedBy { it.startMs }
        assertEquals(listOf(0L, 3000L), aParts.map { it.startMs }) // A cut at 2 s, second half pushed 1 s later
        val inserted = s.selected!!
        assertEquals(2000L, inserted.startMs)
        assertEquals(500L, inserted.sourceInMs)
        assertEquals(5000L, s.find(bId)!!.startMs)            // everything after moved by 1 s
    }

    @Test
    fun overwriteReplacesTheTargetRange() {
        val s = twoClips()
        val a = s.video("A")
        val bId = s.video("B").id
        s.selectedId = a.id
        val pool = s.addToPool(clipB)
        s.setMarks(pool.id, 0, 1000)
        s.place(pool.id, 1000, EditMode.OVERWRITE)
        val aParts = s.layers.filter { it.kind == LayerKind.VIDEO && it.uri == clipA.uri }.sortedBy { it.startMs }
        assertEquals(listOf(0L to 1000L, 2000L to 4000L), aParts.map { it.startMs to it.endMs }) // hole 1–2 s
        val aSound = s.layers.filter { it.kind == LayerKind.AUDIO && it.uri == clipA.uri }
        assertTrue(aSound.none { it.activeAt(1500) })         // its sound got the same hole
        assertEquals(4000L, s.find(bId)!!.startMs)            // nothing moved
    }

    @Test
    fun addDropsItInWithoutTouchingAnything() {
        val s = twoClips()
        val before = s.layers.toList()
        val pool = s.addToPool(clipB)
        s.setMarks(pool.id, 0, 1000)
        val id = s.place(pool.id, 1500, EditMode.ADD)!!
        val added = s.find(id)!!
        assertEquals(1500L, added.startMs)
        assertEquals(0, s.rowOf(added.id))                    // on a new track, on top
        before.forEach { assertEquals(it, s.find(it.id)) }    // everything else untouched
    }

    @Test
    fun musicIsItsOwnRow() {
        val s = twoClips()
        val pool = s.addToPool(song)
        s.place(pool.id, 0, EditMode.APPEND)
        val music = s.layers.first { it.kind == LayerKind.AUDIO && it.parentId == null }
        assertEquals(s.rows().lastIndex, s.rowOf(music.id))  // its own track, at the bottom
    }

    @Test
    fun peaksFollowTheSound() {
        // 1 s of 48 kHz stereo: silence, then a half-volume tone from 0.5 s.
        val rate = 48_000
        val pcm = ShortArray(rate * 2) { i ->
            val f = i / 2
            if (f < rate / 2) 0 else (sin(2 * PI * 440 * f / rate) * 16384).toInt().toShort()
        }
        val acc = PeakAccumulator(rate, 2)
        acc.add(pcm, 0)
        val w = acc.result()
        assertEquals(100, w.size)                             // one per 10 ms
        assertEquals(0f, w.peakAt(200), 0.01f)
        assertEquals(0.707f, w.peakAt(800), 0.03f)            // √0.5 on the display curve
    }

    @Test
    fun volumeKeyframesScaleTheSamples() {
        val layer = Layer(1, LayerKind.AUDIO, "x", 0, 2000, uri = Uri.EMPTY)
            .toggleKey(Prop.VOLUME, 0).withValue(Prop.VOLUME, 0f, 1000) // fade 1 → 0 over 1 s
        val p = Exporter.VolumeProcessor(layer)
        p.configure(AudioProcessor.AudioFormat(1000, 1, C.ENCODING_PCM_16BIT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val input = ByteBuffer.allocateDirect(2000 * 2).order(ByteOrder.nativeOrder())
        repeat(2000) { input.putShort(10_000) }
        input.flip()
        p.queueInput(input)
        val out = p.output.order(ByteOrder.nativeOrder())
        val samples = ShortArray(out.remaining() / 2).also { out.asShortBuffer().get(it) }
        assertEquals(10_000, samples[0].toInt())              // full at the start
        assertTrue(samples[500] in 4000..6000)                // about half way down
        assertTrue(samples[1500] < 100)                       // silent after the fade
    }

    @Test
    fun volumeShowsInDecibels() {
        val u = unitFor(Prop.VOLUME, 1080, 1920)
        assertEquals("0.0 dB", u.format(1f))
        assertEquals("-6.0 dB", u.format(0.5f))
        assertEquals("-∞ dB", u.format(0f))
        assertEquals(0.5f, u.fromDisplay(-6.0206f), 0.001f)
    }

    @Test
    fun oldProjectsGetClipAudioAndAPool() {
        val old = JSONObject(
            """{"layers":[{"id":1,"kind":"VIDEO","name":"Clip 1","start":0,"duration":3000,"uri":"file:///a.mp4","sourceDuration":5000}],"nextId":2}"""
        )
        val p = ProjectStore.fromJson(old)
        val snd = p.layers.firstOrNull { it.parentId == 1L }
        assertNotNull(snd)                                    // still has its sound
        assertEquals(LayerKind.AUDIO, snd!!.kind)
        assertEquals(1, p.media.size)
        assertTrue(p.nextId > snd.id)
        assertEquals(p, ProjectStore.fromJson(JSONObject(ProjectStore.toJson(p).toString()))) // and round-trips
    }

    @Test
    fun exportPlanPutsSoundAfterPictures() {
        val s = twoClips()
        s.place(s.addToPool(song).id, 0, EditMode.APPEND)
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val visible = s.layers.toList()
        val c = Exporter.buildComposition(ctx, visible, s.totalMs, 1080, 1920, 30f, mutableListOf<File>()) { 1080 to 1920 }
        val pictures = visible.count { it.kind != LayerKind.AUDIO }
        val sounds = visible.count { it.kind == LayerKind.AUDIO }
        assertEquals(1 + pictures + sounds, c.sequences.size)
        c.sequences.drop(1 + pictures).forEach { assertEquals(setOf(C.TRACK_TYPE_AUDIO), it.trackTypes) }
        c.sequences.subList(1, 1 + pictures).forEach { assertFalse(C.TRACK_TYPE_AUDIO in it.trackTypes) }
    }
}
