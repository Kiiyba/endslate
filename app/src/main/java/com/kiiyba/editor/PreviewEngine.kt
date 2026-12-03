package com.kiiyba.editor

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Plays the flattened timeline.
 *
 * The timeline has its own clock (the playhead). During a video segment the clock follows
 * the player; during a gap the clock just counts frames while the screen shows black.
 * The player is told to pause at the end of every clip, so we decide what comes next
 * (another clip, or a gap) instead of it running straight on.
 */
@UnstableApi
class PreviewEngine(context: Context) {
    val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        pauseAtEndOfMediaItems = true
    }

    /** Project frame rate; the playhead always sits on a frame of this rate. */
    var fps: Float = 30f
        set(value) { field = value; playhead = snapToFrame(clock.toLong(), value) }

    // Precise internal clock (ms). The visible playhead is this, rounded to a frame,
    // so slow screen frames never make it creep or stall between frames.
    private var clock = 0.0
        set(value) { field = value; playhead = snapToFrame(value.toLong(), fps) }

    var playhead by mutableLongStateOf(0L); private set
    var playing by mutableStateOf(false); private set
    var videoVisible by mutableStateOf(false); private set
    /** The video layer currently on screen (so the preview can apply its transform). */
    var currentLayerId by mutableStateOf<Long?>(null); private set

    private var segs: List<Segment> = emptyList()
    private var playlistIndex = IntArray(0) // segment -> playlist item, or -1 for gaps
    private var current = -1

    val totalMs: Long get() = segs.lastOrNull()?.endMs ?: 0L

    fun setSegments(new: List<Segment>) {
        if (new == segs) return
        segs = new
        val items = mutableListOf<MediaItem>()
        playlistIndex = IntArray(new.size) { i ->
            val s = new[i]
            val l = s.layer
            if (l?.uri == null) -1 else {
                items += MediaItem.Builder()
                    .setUri(l.uri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(s.sourceStartMs)
                            .setEndPositionMs(s.sourceStartMs + s.lengthMs)
                            .build()
                    ).build()
                items.size - 1
            }
        }
        player.setMediaItems(items)
        player.prepare()
        clock = clock.coerceIn(0.0, totalMs.toDouble())
        sync(clock.toLong())
    }

    fun seek(t: Long) {
        clock = snapToFrame(t, fps).coerceIn(0, totalMs).toDouble()
        sync(clock.toLong())
    }

    fun toggle() = if (playing) pause() else play()

    fun play() {
        if (segs.isEmpty()) return
        if (clock >= totalMs - 40) clock = 0.0
        playing = true
        sync(clock.toLong())
    }

    fun pause() {
        playing = false
        player.pause()
    }

    private fun segAt(t: Long): Int {
        val i = segs.indexOfFirst { t >= it.startMs && t < it.endMs }
        return if (i < 0 && segs.isNotEmpty() && t >= totalMs) segs.lastIndex else i
    }

    private fun sync(t: Long) {
        current = segAt(t)
        val i = current
        currentLayerId = if (i >= 0) segs[i].layer?.id else null
        if (i < 0 || playlistIndex[i] < 0) {
            videoVisible = false
            player.pause()
            return
        }
        videoVisible = true
        player.seekTo(playlistIndex[i], (t - segs[i].startMs).coerceAtLeast(0))
        player.playWhenReady = playing
    }

    /** Called once per screen frame. */
    fun tick(deltaMs: Long) {
        if (!playing) return
        val i = current
        if (i !in segs.indices) { pause(); return }
        val s = segs[i]
        val idx = playlistIndex[i]

        val finished: Boolean
        if (idx < 0) {
            clock += deltaMs
            finished = clock >= s.endMs
        } else {
            val onItem = player.currentMediaItemIndex == idx
            if (onItem) clock = (s.startMs + player.currentPosition).coerceIn(s.startMs, s.endMs).toDouble()
            // pauseAtEndOfMediaItems flips playWhenReady off when the clip runs out.
            finished = (onItem && !player.playWhenReady) || clock >= s.endMs - 5
        }

        if (finished) {
            clock = if (i + 1 >= segs.size) 0.0 else s.endMs.toDouble() // end of timeline: loop
            sync(clock.toLong())
        }
    }

    fun release() = player.release()

    companion object {
        @androidx.compose.runtime.Composable
        fun remember(): PreviewEngine {
            val ctx = androidx.compose.ui.platform.LocalContext.current
            return androidx.compose.runtime.remember { PreviewEngine(ctx) }
        }
    }
}
