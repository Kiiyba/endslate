package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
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
 * Plays a stack of layers with a small POOL of video players (one per clip on screen).
 *
 *  - Every visible video layer under the playhead gets its own player, so overlapping
 *    clips play at the same time and the preview stacks them in row order.
 *  - Clips about to start are loaded early into spare players, paused on their first
 *    frame, so a cut is instant.
 *  - The TIMELINE CLOCK is in charge (real time). Each player is kept in step with it
 *    and nudged back if it drifts. When playback starts or a clip had to be loaded from
 *    cold, the clock waits briefly for the pictures to be ready.
 *  - A player's picture is only shown once it has drawn a frame of its clip, so you
 *    never see a stale frame from a different clip.
 */
@UnstableApi
class PreviewEngine(context: Context) {
    companion object {
        /** Phones can decode several videos at once; 4 keeps it smooth. */
        const val MAX_PLAYERS = 4
        private const val LOOKAHEAD_MS = 1500L

        @androidx.compose.runtime.Composable
        fun remember(): PreviewEngine {
            val ctx = LocalContext.current
            return androidx.compose.runtime.remember { PreviewEngine(ctx) }
        }
    }

    val players: List<ExoPlayer> = List(MAX_PLAYERS) { ExoPlayer.Builder(context).build() }

    /** Project frame rate; the playhead always sits on a frame of this rate. */
    var fps: Float = 30f
        set(value) { field = value; playhead = snapToFrame(clock.toLong(), value) }

    private var clock = 0.0
        set(value) { field = value; playhead = snapToFrame(value.toLong(), fps) }

    var playhead by mutableLongStateOf(0L); private set
    var playing by mutableStateOf(false); private set
    var totalMs by mutableLongStateOf(0L); private set

    /** Per player: which layer it holds, whether it's on screen now, and whether it has drawn it. */
    val slotLayerId = mutableStateListOf<Long?>().apply { repeat(MAX_PLAYERS) { add(null) } }
    val slotActive = mutableStateListOf<Boolean>().apply { repeat(MAX_PLAYERS) { add(false) } }
    val slotReady = mutableStateListOf<Boolean>().apply { repeat(MAX_PLAYERS) { add(false) } }

    private data class Key(val uri: Uri, val startMs: Long, val lengthMs: Long)
    private val loaded = arrayOfNulls<Key>(MAX_PLAYERS)
    private val lastCorrection = LongArray(MAX_PLAYERS)
    private var videos: List<Layer> = emptyList() // visible video layers, top row first
    private var waitedMs = 0L

    init {
        players.forEachIndexed { k, p ->
            p.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { slotReady[k] = true }
            })
        }
    }

    private fun keyOf(l: Layer) = Key(l.uri!!, l.sourceInMs, l.durationMs)

    /** Called whenever the edit changes. [layers] in row order (top first). */
    fun setLayers(layers: List<Layer>) {
        videos = layers.filter { it.kind == LayerKind.VIDEO && it.visible && it.uri != null }
        totalMs = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
        clock = clock.coerceIn(0.0, totalMs.toDouble())
        // Any player whose layer changed/vanished is freed.
        for (k in 0 until MAX_PLAYERS) {
            val l = videos.firstOrNull { it.id == slotLayerId[k] }
            if (l == null || keyOf(l) != loaded[k]) { slotLayerId[k] = null; slotActive[k] = false }
        }
        arrange(seeking = true)
    }

    fun seek(t: Long) {
        clock = snapToFrame(t, fps).coerceIn(0, totalMs).toDouble()
        arrange(seeking = true)
    }

    fun toggle() = if (playing) pause() else play()

    fun play() {
        if (totalMs <= 0) return
        if (clock >= totalMs - 40) clock = 0.0
        playing = true
        waitedMs = 0
        arrange(seeking = true)
    }

    fun pause() {
        playing = false
        players.forEach { it.pause() }
        arrange(seeking = false)
    }

    /** Decide which layers need a player right now, and line every player up with the clock. */
    private fun arrange(seeking: Boolean) {
        val t = clock.toLong()
        val active = videos.filter { t >= it.startMs && t < it.endMs }.take(MAX_PLAYERS)
        val upcoming = videos.filter { it.startMs > t && it.startMs - t <= LOOKAHEAD_MS }.sortedBy { it.startMs }
        val wanted = (active + upcoming).distinctBy { it.id }.take(MAX_PLAYERS)

        // Keep players that already hold a wanted layer; free the rest for reuse.
        val slotFor = mutableMapOf<Long, Int>()
        for (k in 0 until MAX_PLAYERS) {
            val id = slotLayerId[k]
            if (id != null && wanted.any { it.id == id }) slotFor[id] = k
        }
        val free = (0 until MAX_PLAYERS).filter { k -> slotFor.values.none { it == k } }.toMutableList()

        for (l in wanted) {
            val isActive = l in active
            val k = slotFor[l.id] ?: free.removeFirstOrNull()?.also { slotFor[l.id] = it } ?: continue
            val offset = if (isActive) (t - l.startMs).coerceAtLeast(0) else 0L
            load(k, l, offset, play = playing && isActive, forceSeek = seeking)
            slotActive[k] = isActive
        }
        for (k in free) { // not needed now
            players[k].pause()
            slotActive[k] = false
        }
    }

    private fun load(k: Int, l: Layer, offsetMs: Long, play: Boolean, forceSeek: Boolean) {
        val p = players[k]
        val key = keyOf(l)
        if (loaded[k] != key) {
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
            loaded[k] = key
            slotReady[k] = false // hide until it has drawn this clip
        } else if (forceSeek && abs(p.currentPosition - offsetMs) > 60) {
            p.seekTo(offsetMs)
        }
        slotLayerId[k] = l.id
        p.playWhenReady = play
    }

    /** Called once per screen frame. */
    fun tick(deltaMs: Long) {
        if (!playing) return
        val dt = deltaMs.coerceIn(0, 100) // a stalled frame mustn't fling the clock forward

        // Wait (briefly) for on-screen clips that are still loading, so they start in step.
        val loading = (0 until MAX_PLAYERS).any { k ->
            slotActive[k] && players[k].playbackState == Player.STATE_BUFFERING
        }
        if (loading && waitedMs < 600) { waitedMs += dt; return }
        waitedMs = 0

        val before = clock.toLong()
        clock += dt
        if (clock >= totalMs) { clock = 0.0; arrange(seeking = true); return } // loop

        // Clips starting/ending since the last frame → reassign players.
        val t = clock.toLong()
        val changed = videos.any {
            it.startMs in (before + 1)..t || it.endMs in (before + 1)..t ||
                (it.startMs - LOOKAHEAD_MS) in (before + 1)..t // coming up soon: preload it
        }
        if (changed) arrange(seeking = false)

        // Keep each on-screen player in step with the clock.
        for (k in 0 until MAX_PLAYERS) {
            if (!slotActive[k]) continue
            val l = videos.firstOrNull { it.id == slotLayerId[k] } ?: continue
            val p = players[k]
            if (!p.playWhenReady) p.playWhenReady = true
            if (p.isPlaying) {
                val expected = t - l.startMs
                val now = android.os.SystemClock.uptimeMillis()
                if (abs(p.currentPosition - expected) > 120 && now - lastCorrection[k] > 700) {
                    lastCorrection[k] = now
                    p.seekTo(expected.coerceAtLeast(0))
                }
            }
        }
    }

    fun release() = players.forEach { it.release() }
}
