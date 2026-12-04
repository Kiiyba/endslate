package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProxiesTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val big = Uri.parse("file:///nope/4k.mp4")

    @Test
    fun onlyClipsBiggerThan1080pNeedOne() {
        assertTrue(Proxies.needsProxy(3840, 2160))
        assertTrue(Proxies.needsProxy(2160, 3840))   // portrait 4K
        assertFalse(Proxies.needsProxy(1920, 1080))
        assertFalse(Proxies.needsProxy(1080, 2340))  // tall phone screen recording: short side 1080
    }

    @Test
    fun previewPlaysTheCopyOnlyWhenReadyAndSwitchedOn() {
        Proxies.states.clear()
        Proxies.setUseProxies(ctx, true)
        assertEquals(big, Proxies.playbackUri(ctx, big))                 // not made yet: original
        Proxies.states[big] = Proxies.State(Proxies.Status.READY)
        assertEquals(Uri.fromFile(Proxies.file(ctx, big)), Proxies.playbackUri(ctx, big))
        Proxies.setUseProxies(ctx, false)                                // "Full"
        assertEquals(big, Proxies.playbackUri(ctx, big))
        Proxies.setUseProxies(ctx, true)
        Proxies.states.clear()
    }

    @Test
    fun videoPlayerGetsTheCopy_soundStaysOriginal() {
        val proxy = Uri.parse("file:///nope/4k_proxy.mp4")
        val clip = Layer(1, LayerKind.VIDEO, "C", 0, 3000, uri = big, sourceDurationMs = 3000)
        val sound = Layer(2, LayerKind.AUDIO, "S", 0, 3000, uri = big, sourceDurationMs = 3000, parentId = 1)
        val e = PreviewEngine(ctx)
        e.mapVideoUri = { if (it == big) proxy else it }
        e.fps = 30f
        e.setLayers(listOf(clip, sound))
        e.seek(1000)
        val videoUris = e.video.players.mapNotNull { it.currentMediaItem?.localConfiguration?.uri }
        val audioUris = e.audio.players.mapNotNull { it.currentMediaItem?.localConfiguration?.uri }
        assertEquals(listOf(proxy), videoUris)
        assertEquals(listOf(big), audioUris)
        e.release()
    }

    @Test
    fun switchingOffStopsNewCopiesAndDeleteFreesSpace() {
        Proxies.setAutoProxies(ctx, false)
        assertFalse(Proxies.autoProxies)
        Proxies.file(ctx, big).writeBytes(ByteArray(1000))
        assertTrue(Proxies.storageBytes(ctx) >= 1000)
        Proxies.deleteAll(ctx)
        assertEquals(0L, Proxies.storageBytes(ctx))
        Proxies.setAutoProxies(ctx, true)
    }
}
