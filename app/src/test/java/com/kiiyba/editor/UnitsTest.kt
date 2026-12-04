package com.kiiyba.editor

import com.kiiyba.editor.ui.unitFor
import org.junit.Assert.assertEquals
import org.junit.Test

class UnitsTest {
    private val w = 1080
    private val h = 1920

    @Test
    fun positionIsPixelsFromTheCentreYUp() {
        val x = unitFor(Prop.X, w, h)
        val y = unitFor(Prop.Y, w, h)
        assertEquals("0 px", x.format(0.5f))          // centred
        assertEquals("270 px", x.format(0.75f))       // right
        assertEquals("-540 px", x.format(0f))         // left edge
        assertEquals("480 px", y.format(0.25f))       // up is positive
        assertEquals("-960 px", y.format(1f))         // bottom edge
        assertEquals(0.75f, x.fromDisplay(270f), 1e-5f)
        assertEquals(0.25f, y.fromDisplay(480f), 1e-5f)
    }

    @Test
    fun scaleRotationOpacitySize() {
        assertEquals("1.00", unitFor(Prop.SCALE, w, h).format(1f))
        assertEquals("0.00", unitFor(Prop.SCALE, w, h).format(0f))
        assertEquals(0f, unitFor(Prop.SCALE, w, h).fromDisplay(-2f), 0f) // never below 0
        assertEquals("45.0°", unitFor(Prop.ROTATION, w, h).format(45f))
        assertEquals("-90.0°", unitFor(Prop.ROTATION, w, h).format(-90f))
        assertEquals("50%", unitFor(Prop.OPACITY, w, h).format(0.5f))
        assertEquals("86 px", unitFor(Prop.TEXT_SIZE, w, h).format(0.08f))
    }

    @Test
    fun everyUnitRoundTrips() {
        for (p in Prop.entries) {
            val u = unitFor(p, w, h)
            for (v in listOf(0f, 0.1f, 0.5f, 0.9f, 1f)) assertEquals("$p $v", v, u.fromDisplay(u.toDisplay(v)), 1e-4f)
        }
    }
}
