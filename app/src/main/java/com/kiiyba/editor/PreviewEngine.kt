package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.abs

/**
 * Plays the flattened timeline using TWO video players, like a pro editor:
 *
 *  - The ACTIVE player shows the current clip.
 *  - The STANDBY player already has the NEXT clip loaded and paused on its first frame.
 *  - At a cut the two simply swap, so the next picture is on screen instantly. Starting a
 *    clip from cold (spinning up a decoder, finding the frame) takes a moment, and with one
 *    player that moment shows up as a frozen frame, a flash, or the wrong clip.
 *
 * The TIMELINE CLOCK is in charge: in gaps it counts real time; in a clip it follows the
 * active player while it's playing, ignoring any position report that doesn't make sense.
 *
 * A player's picture is only shown once it has drawn a frame of the clip it's been given,
 * so scrubbing to a clip that isn't loaded shows black for a moment, never the wrong clip.
 */
@UnstableApi
class PreviewEngine(context: Context) {
    val players: List<ExoPlayer> = List(2) { ExoPlayer.Builder(context).build() }

    /** Project frame rate; the playhead always sits on a frame of this rate. */
    var fps: Float = 30f
        set(value) { field = value; playhead = snapToFrame(clock.toLong(), value) }

    // Precise internal clock (ms). The visible playhead is this, rounded to a frame.
    private var clock = 0.0
        set(value) { field = value; playhead = snapToFrame(value.toLong(), fps) }

    var playhead by mutableLongStateOf(0L); private set
    var playing by mutableStateOf(false); private set
    /** False in gaps (the preview shows black). */
    var videoVisible by mutableStateOf(false); private set
    /** Which player's picture is showing (0 or 1). */
    var activeSlot by mutableIntStateOf(0); private set
    /** Per player: has it drawn a frame of the clip it currently holds? */
    val slotReady = mutableStateListOf(false, false)
    /** Per player: which video layer it's showing (for that layer's transform). */
    val slotLayerId = mutableStateListOf<Long?>(null, null)
    /** The video layer on screen right now. */
    val currentLayerId: Long? get() = if (videoVisible) slotLayerId[activeSlot] else null

    private var segs: List<Segment> = emptyList()
    private var current = -1
    private var lastCorrection = 0L

    /** What each player has loaded: clip file + which part of it. */
    private data class Key(val uri: Uri, val startMs: Long, val lengthMs: Long)
    private val loaded = arrayOfNulls<Key>(2)

    init {
        players.forEachIndexed { k, p ->
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { slotReady[k] = true }
            })
        }
    }

    val totalMs: Long get() = segs.lastOrNull()?.endMs ?: 0L

    private val active get() = players[activeSlot]
    private val standbySlot get() = 1 - activeSlot

    private fun keyOf(i: Int): Key? = segs.getOrNull(i)?.let { s -> s.layer?.uri?.let { Key(it, s.sourceStartMs, s.lengthMs) } }
    private fun isVideo(i: Int) = keyOf(i) != null

    fun setSegments(new: List<Segment>) {
        if (new == segs) return
        segs = new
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
        players.forEach { it.pause() }
    }

    private fun segAt(t: Long): Int {
        val i = segs.indexOfFirst { t >= it.startMs && t < it.endMs }
        return if (i < 0 && segs.isNotEmpty() && t >= totalMs) segs.lastIndex else i
    }

    /** Put segment [seg]'s clip into player [slot] at [offsetMs]. Reuses what's loaded if it can. */
    private fun load(slot: Int, seg: Int, offsetMs: Long, play: Boolean) {
        val key = keyOf(seg) ?: return
        val p = players[slot]
        if (loaded[slot] != key) {
            p.setMediaItem(
                MediaItem.Builder()
                    .setUri(key.uri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(key.startMs)
                            .setEndPositionMs(key.startMs + key.lengthMs)
                            .build()
                    ).build(),
                offsetMs,
            )
            p.prepare()
            loaded[slot] = key
            slotReady[slot] = false // hide until it has drawn this clip
        } else if (abs(p.currentPosition - offsetMs) > 60) { // within ~2 frames: already there
            p.seekTo(offsetMs)
        }
        slotLayerId[slot] = segs[seg].layer?.id
        p.volume = if (slot == activeSlot) 1f else 0f
        p.playWhenReady = play
    }

    /** Make segment [i] current: swap to the standby player if it already holds it. */
    private fun enter(i: Int) {
        current = i
        if (!isVideo(i)) {
            videoVisible = false
            players.forEach { it.pause() }
        } else {
            if (loaded[standbySlot] == keyOf(i) && loaded[activeSlot] != keyOf(i)) {
                activeSlot = standbySlot // the cut: next clip is already waiting
            }
            videoVisible = true
            players[standbySlot].pause()
            load(activeSlot, i, (clock - segs[i].startMs).toLong().coerceAtLeast(0), playing)
        }
        // Get the next clip ready on the other player, paused on its first frame.
        // (In a gap, the idle active player may already hold it; then there's nothing to do.)
        val next = ((i + 1) until segs.size).firstOrNull { isVideo(it) } ?: return
        val activeHasIt = !isVideo(i) && loaded[activeSlot] == keyOf(next)
        if (!activeHasIt) load(standbySlot, next, 0, false)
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
            val p = active
            when {
                p.isPlaying -> {
                    val pos = s.startMs + p.currentPosition
                    if (abs(pos - clock) < 400) {
                        clock = pos.toDouble().coerceIn(s.startMs.toDouble(), s.endMs.toDouble())
                    } else {
                        // Implausible report: keep our clock, nudge the player back in line.
                        clock += dt
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - lastCorrection > 500) {
                            lastCorrection = now
                            p.seekTo((clock - s.startMs).toLong().coerceAtLeast(0))
                        }
                    }
                }
                p.playbackState == Player.STATE_ENDED -> clock = s.endMs.toDouble()
                else -> Unit // still loading: the clock waits for the picture
            }
        }

        if (clock >= s.endMs - 1) {
            if (i + 1 >= segs.size) { // end of timeline: loop
                clock = 0.0
                enter(segAt(0))
            } else {
                clock = clock.coerceAtLeast(s.endMs.toDouble())
                enter(i + 1)
            }
        }
    }

    fun release() = players.forEach { it.release() }

    companion object {
        @androidx.compose.runtime.Composable
        fun remember(): PreviewEngine {
            val ctx = LocalContext.current
            return androidx.compose.runtime.remember { PreviewEngine(ctx) }
        }
    }
}
