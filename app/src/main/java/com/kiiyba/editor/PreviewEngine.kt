package com.kiiyba.editor

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.abs

/**
 * Plays the flattened timeline.
 *
 * The TIMELINE CLOCK is in charge, not the video player:
 *  - In a gap, the clock just counts real time (the screen shows black).
 *  - In a clip, the clock follows the player while it's actually playing, but only if
 *    what the player reports makes sense (close to where the clock already is). A wild
 *    position (which phones occasionally report around a clip change) is ignored and the
 *    player is put back in line, instead of the playhead jumping.
 *  - While the player is still loading a clip, the clock waits for it.
 *
 * Clips that follow each other directly play straight through the player's playlist
 * (gapless, no seek, so no flash). The player is only told to stop at the end of a clip
 * when what comes next is a gap or the end of the timeline.
 */
@UnstableApi
class PreviewEngine(context: Context) {
    val player: ExoPlayer = ExoPlayer.Builder(context).build()

    /** Project frame rate; the playhead always sits on a frame of this rate. */
    var fps: Float = 30f
        set(value) { field = value; playhead = snapToFrame(clock.toLong(), value) }

    // Precise internal clock (ms). The visible playhead is this, rounded to a frame.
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
    private var lastCorrection = 0L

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
        enter(segAt(clock.toLong()))
    }

    fun seek(t: Long) {
        clock = snapToFrame(t, fps).coerceIn(0, totalMs).toDouble()
        enter(segAt(clock.toLong()))
    }

    fun toggle() = if (playing) pause() else play()

    fun play() {
        if (segs.isEmpty()) return
        if (clock >= totalMs - 40) clock = 0.0
        playing = true
        enter(segAt(clock.toLong()))
    }

    fun pause() {
        playing = false
        player.pause()
    }

    private fun segAt(t: Long): Int {
        val i = segs.indexOfFirst { t >= it.startMs && t < it.endMs }
        return if (i < 0 && segs.isNotEmpty() && t >= totalMs) segs.lastIndex else i
    }

    private fun isVideo(i: Int) = i in segs.indices && playlistIndex[i] >= 0

    /** Make segment [i] the current one and line the player up with the clock. */
    private fun enter(i: Int) {
        current = i
        currentLayerId = segs.getOrNull(i)?.layer?.id
        if (!isVideo(i)) {
            videoVisible = false
            player.pause()
            return
        }
        videoVisible = true
        // Run straight on into the next clip if one follows directly; stop if a gap/end does.
        player.pauseAtEndOfMediaItems = !isVideo(i + 1)
        val idx = playlistIndex[i]
        val target = (clock - segs[i].startMs).toLong().coerceAtLeast(0)
        val lined = player.currentMediaItemIndex == idx && abs(player.currentPosition - target) < 120
        if (!lined) player.seekTo(idx, target)
        player.playWhenReady = playing
    }

    /** Called once per screen frame. */
    fun tick(deltaMs: Long) {
        if (!playing) return
        val i = current
        if (i !in segs.indices) { pause(); return }
        val s = segs[i]
        val dt = deltaMs.coerceIn(0, 100) // a stalled frame mustn't fling the clock forward

        if (!isVideo(i)) {
            clock += dt
        } else {
            val idx = playlistIndex[i]
            val item = player.currentMediaItemIndex
            if (item != idx) {
                // The player moved on by itself: fine if it's the clip that comes next.
                if (isVideo(i + 1) && playlistIndex[i + 1] == item) {
                    val n = segs[i + 1]
                    val pos = n.startMs + player.currentPosition
                    clock = if (abs(pos - n.startMs) < 400) pos.toDouble() else n.startMs.toDouble()
                    enter(i + 1)
                } else {
                    enter(i) // somewhere unexpected: put it back
                }
                return
            }
            when {
                player.isPlaying -> {
                    val pos = s.startMs + player.currentPosition
                    if (abs(pos - clock) < 400) {
                        clock = pos.toDouble().coerceIn(s.startMs.toDouble(), s.endMs.toDouble())
                    } else {
                        // Implausible report: keep our clock, nudge the player back in line.
                        clock += dt
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastCorrection > 500) {
                            lastCorrection = now
                            player.seekTo(idx, (clock - s.startMs).toLong().coerceAtLeast(0))
                        }
                    }
                }
                // Stopped at the end of the clip (a gap or the end of the timeline follows).
                !player.playWhenReady -> clock = s.endMs.toDouble()
                // Still loading: the clock waits for the picture.
                else -> Unit
            }
        }

        // Clip into clip: let the player hand over by itself (seamless), don't force a seek.
        val seamless = isVideo(i) && isVideo(i + 1) && player.playWhenReady
        if (clock >= s.endMs - 1 && !seamless) {
            if (i + 1 >= segs.size) { // end of timeline: loop
                clock = 0.0
                enter(segAt(0))
            } else {
                clock = clock.coerceAtLeast(s.endMs.toDouble())
                enter(i + 1)
            }
        }
    }

    fun release() = player.release()

    companion object {
        @androidx.compose.runtime.Composable
        fun remember(): PreviewEngine {
            val ctx = LocalContext.current
            return androidx.compose.runtime.remember { PreviewEngine(ctx) }
        }
    }
}
