package com.kiiyba.editor

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.kiiyba.editor.ui.drawRuler
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draw the ruler onto an off-screen image at thousands of zoom/scroll combinations. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class RulerTest {
    @Test
    fun rulerDrawsAtEveryScale() {
        val density = Density(2.625f) // S22 screen density
        val measurer = TextMeasurer(
            createFontFamilyResolver(ApplicationProvider.getApplicationContext()), density, LayoutDirection.Ltr,
        )
        val w = 1200; val h = 80
        val canvas = Canvas(ImageBitmap(w, h))
        val scope = CanvasDrawScope()
        var px = 0.005f
        while (px < 1.6f) {
            for (scroll in listOf(0f, 13.7f, 250f, 999.3f, 5000f)) {
                scope.draw(density, LayoutDirection.Ltr, canvas, Size(w.toFloat(), h.toFloat())) {
                    drawRuler(px, scroll, measurer)
                }
            }
            px *= 1.013f
        }
    }
}
