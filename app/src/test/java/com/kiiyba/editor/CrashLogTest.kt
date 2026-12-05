package com.kiiyba.editor

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrashLogTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun appKilledMidExportIsReportedNextTime() {
        CrashLog.doing(ctx, "exporting 1080×1920 at 60.0 fps")
        // (app dies here without any Java error)
        val report = CrashLog.take(ctx)
        assertTrue(report!!.contains("exporting 1080×1920"))
        assertNull("shown once", CrashLog.take(ctx))
    }

    @Test
    fun finishedWorkLeavesNoReport() {
        CrashLog.doing(ctx, "exporting")
        CrashLog.doing(ctx, null)
        assertNull(CrashLog.take(ctx))
    }

    @Test
    fun nativeCrashRecordKeepsTheReadableClues() {
        val junk = byteArrayOf(0, 1, 2) + "signal 11 (SIGSEGV)".toByteArray() + byteArrayOf(0, 9, 0) +
            "#00 pc 0004 /vendor/lib64/libcodec2_hidl.so".toByteArray() + byteArrayOf(7, 0) + "xyz".toByteArray()
        val text = CrashLog.readable(junk)
        assertTrue(text, text.contains("SIGSEGV") && text.contains("libcodec2"))
    }
}
