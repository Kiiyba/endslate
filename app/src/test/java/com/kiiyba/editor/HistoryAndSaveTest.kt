package com.kiiyba.editor

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HistoryAndSaveTest {
    private fun clip(name: String, ms: Long) = ClipInfo(Uri.parse("content://media/picker/0/$name"), 1080, 1920, ms)

    @Test
    fun undoRedoWalksThroughEdits() {
        val s = EditorState()
        assertFalse(s.canUndo)
        s.addClip(clip("a", 5000))
        s.addText(1000)
        val textId = s.layers[0].id
        assertEquals(2, s.layers.size)

        // a "drag": many small changes, then one commit (what the auto-commit does)
        repeat(30) { s.update(textId) { l -> l.copy(startMs = l.startMs + 10) } }
        s.commit()
        assertEquals(1300, s.find(textId)!!.startMs)

        s.undo(); assertEquals(1000, s.find(textId)!!.startMs) // whole drag undone in one step
        s.undo(); assertEquals(1, s.layers.size)               // text gone
        s.redo(); assertEquals(2, s.layers.size)               // text back
        s.redo(); assertEquals(1300, s.find(textId)!!.startMs) // drag back
        assertFalse(s.canRedo)
    }

    @Test
    fun undoCapturesUncommittedChange() {
        val s = EditorState()
        s.addText(0)
        val id = s.layers[0].id
        s.update(id) { it.copy(text = "hello") } // not committed yet
        assertTrue(s.hasPendingChanges)
        s.undo()
        assertEquals("Text", s.find(id)!!.text)
        s.redo()
        assertEquals("hello", s.find(id)!!.text)
    }

    @Test
    fun newEditAfterUndoDropsRedo() {
        val s = EditorState()
        s.addText(0); s.addText(500)
        s.undo()
        assertTrue(s.canRedo)
        s.addText(900)
        assertFalse(s.canRedo)
    }

    @Test
    fun newProjectIsUndoable() {
        val s = EditorState()
        s.addClip(clip("a", 4000)); s.addText(100)
        s.newProject()
        assertEquals(0, s.layers.size)
        s.undo()
        assertEquals(2, s.layers.size)
    }

    @Test
    fun saveAndLoadRoundTrip() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val s = EditorState()
        s.addClip(clip("a", 4000)); s.addClip(clip("b", 2500)); s.addText(700)
        val tid = s.layers[0].id
        s.update(tid) { it.copy(text = "Endslate ✨", x = 0.3f, y = 0.8f, size = 0.12f, visible = false) }
        s.split(s.layers[1].id, 5000)
        s.commit()

        ProjectStore.save(ctx, s.snapshot())
        val loaded = ProjectStore.load(ctx)!!
        assertEquals(s.snapshot(), loaded)

        // and a state rebuilt from it keeps working (ids don't collide)
        val s2 = EditorState(loaded)
        s2.addText(0)
        assertEquals(s2.layers.size, s2.layers.map { it.id }.toSet().size)
    }

    @Test
    fun autosaveHookFiresOnCommit() {
        var saves = 0
        val s = EditorState().apply { onCommitted = { saves++ } }
        s.addText(0)
        s.commit() // nothing changed: no extra save
        s.undo()
        assertEquals(2, saves)
    }
}
