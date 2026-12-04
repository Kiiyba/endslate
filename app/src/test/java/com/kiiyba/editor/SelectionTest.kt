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
class SelectionTest {
    private fun state(): EditorState = EditorState().apply {
        addClip(ClipInfo(Uri.parse("file:///a.mp4"), 1080, 1920, 3000, 30f))
        addClip(ClipInfo(Uri.parse("file:///b.mp4"), 1080, 1920, 3000, 30f))
        addText(500)
    }

    @Test
    fun normalTapSelectsOne_selectModeToggles() {
        val s = state()
        val (t, b, a) = s.layers.map { it.id }
        s.selectedId = a; s.selectedId = b
        assertEquals(listOf(b), s.selection.toList())       // normal mode: one at a time

        s.enterSelectMode(t)                                  // touch-and-hold
        assertTrue(s.selectMode)
        assertEquals(setOf(b, t), s.selection.toSet())        // keeps what was selected
        s.toggleSelect(a); assertEquals(setOf(a, b, t), s.selection.toSet())
        s.toggleSelect(b); assertEquals(setOf(a, t), s.selection.toSet())  // tap again = deselect
        s.toggleSelect(a); s.toggleSelect(t)
        assertFalse(s.selectMode)                             // nothing left: mode ends
    }

    @Test
    fun duplicateAllSelected() {
        val s = state()
        val ids = s.layers.map { it.id }
        s.enterSelectMode(ids[0]); s.toggleSelect(ids[1]); s.toggleSelect(ids[2])
        s.duplicateSelected()
        assertEquals(6, s.layers.size)
        assertEquals(3, s.selection.size)                     // the copies are selected now
        assertTrue(s.selection.none { it in ids })
        s.undo()
        assertEquals(3, s.layers.size)
    }

    @Test
    fun deleteAndSplitAllSelected() {
        val s = state()
        val (_, b, a) = s.layers.map { it.id }               // clip a 0–3 s, clip b 3–6 s
        s.clearSelection()                                    // (adding the text selected it)
        s.enterSelectMode(a); s.toggleSelect(b)
        assertTrue(s.splitSelected(1000))                     // only a is under 1 s
        assertEquals(4, s.layers.size)
        s.selectedId = null
        s.enterSelectMode(a); s.toggleSelect(b)
        s.deleteSelected()
        assertEquals(2, s.layers.size)
        assertTrue(s.selection.isEmpty())
    }

    @Test
    fun groupMoveKeepsSpacingAndStopsAtZero() {
        val s = state()
        val (t, b, a) = s.layers.map { it.id }
        val starts = listOf(a, b, t).associateWith { s.find(it)!!.startMs }
        s.moveGroup(starts, 1000)
        assertEquals(starts[a]!! + 1000, s.find(a)!!.startMs)
        assertEquals(starts[b]!! - starts[a]!!, s.find(b)!!.startMs - s.find(a)!!.startMs)
        s.moveGroup(starts, -99_999)                          // can't push anything before 0
        assertEquals(0L, listOf(a, b, t).minOf { s.find(it)!!.startMs })
    }
}
