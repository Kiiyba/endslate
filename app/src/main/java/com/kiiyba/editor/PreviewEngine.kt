package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.toMutableStateList
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.abs

/**
 * Plays the edit with two small POOLS of players:
 *
 *  - VIDEO players, one per clip on screen (stacked by the preview in row order). They're
 *    silent: a clip's sound is its own audio layer now.
 *  - AUDIO players, one per audio layer under the playhead (clip sound and music), mixed by
 *    the phone, each at its layer's (keyframeable) volume.
 *
 * In both pools, layers about to start are loaded early and paused at their first frame, so
 * cuts are instant. The TIMELINE CLOCK is in charge (real time): every player is kept in
 * step with it and nudged back if it drifts. When playback starts, or something had to be
 * loaded from cold, the clock waits briefly for it.
 */
@UnstableApi
class PreviewEngine(context: Context) {
    companion object {
        /** Phones can decode several videos at once; 4 keeps it smooth. */
        const val MAX_PLAYERS = 4
        const val MAX_AUDIO = 6
        private const val LOOKAHEAD_MS = 1500L
        private const val WAIT_MS = 600L

        /** Playback speed that pulls a player back in step: up to ±5 %, none if within ~1 frame. */
        fun driftSpeed(driftMs: Long): Float =
            if (abs(driftMs) < 30) 1f else (1f - driftMs / 1000f).coerceIn(0.95f, 1.05f)

        @androidx.compose.runtime.Composable
        fun remember(): PreviewEngine {
            val ctx = LocalContext.current
            return androidx.compose.runtime.remember { PreviewEngine(ctx) }
        }
    }

    /** A set of players and which layer each one holds. */
    inner class Pool(val count: Int, private val audioOnly: Boolean, context: Context) {
        val size get() = count
        val players: List<ExoPlayer> = List(count) {
            ExoPlayer.Builder(context).build().apply {
                if (audioOnly) { // don't decode pictures we won't show
                    trackSelectionParameters = trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true).build()
                } else {
                    volume = 0f // sound comes from the audio layers
                }
            }
        }
        val slotLayerId = MutableList<Long?>(count) { null }.toMutableStateList()
        val slotActive = MutableList(count) { false }.toMutableStateList()
        val slotReady = MutableList(count) { false }.toMutableStateList()
        private val loaded = arrayOfNulls<Key>(count)
        private val lastCorrection = LongArray(count)
        private val speed = FloatArray(count) { 1f }
        /** Set when a player had to load a clip from cold (so the clock may wait for it). */
        var loadedFromCold = false
        var layers: List<Layer> = emptyList()

        init {
            players.forEachIndexed { k, p ->
                p.addListener(object : Player.Listener {
                    override fun onRenderedFirstFrame() { slotReady[k] = true }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (audioOnly && state == Player.STATE_READY) slotReady[k] = true
                    }
                })
            }
        }

        /** Unload everything so the decoders are free (see [PreviewEngine.hibernate]). */
        fun hibernate() {
            players.forEach { it.stop(); it.clearMediaItems() }
            loaded.fill(null)
            for (k in 0 until size) { slotLayerId[k] = null; slotActive[k] = false; slotReady[k] = false }
        }

        fun forgetChanged() {
            for (k in 0 until size) {
                val l = layers.firstOrNull { it.id == slotLayerId[k] }
                if (l == null || key(l) != loaded[k]) { slotLayerId[k] = null; slotActive[k] = false }
            }
        }

        /** Decide which layers need a player at [t], and line every player up with it. */
        fun arrange(t: Long, seeking: Boolean) {
            val active = layers.filter { t >= it.startMs && t < it.endMs }.take(size)
            val upcoming = layers.filter { it.startMs > t && it.startMs - t <= LOOKAHEAD_MS }.sortedBy { it.startMs }
            val wanted = (active + upcoming).distinctBy { it.id }.take(size)

            val slotFor = mutableMapOf<Long, Int>()
            for (k in 0 until size) {
                val id = slotLayerId[k]
                if (id != null && wanted.any { it.id == id }) slotFor[id] = k
            }
            val free = (0 until size).filter { k -> slotFor.values.none { it == k } }.toMutableList()
            for (l in wanted) {
                val isActive = l in active
                val k = slotFor[l.id] ?: free.removeFirstOrNull()?.also { slotFor[l.id] = it } ?: continue
                load(k, l, if (isActive) (t - l.startMs).coerceAtLeast(0) else 0L, playing && isActive, seeking)
                slotActive[k] = isActive
            }
            for (k in free) { players[k].pause(); slotActive[k] = false }
        }

        private fun load(k: Int, l: Layer, offsetMs: Long, play: Boolean, forceSeek: Boolean) {
            val p = players[k]
            val key = key(l)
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
                loadedFromCold = true
                loaded[k] = key
                slotReady[k] = false // video: hidden until it has drawn this clip
            } else if (forceSeek && abs(p.currentPosition - offsetMs) >= minSeekMs()) {
                // (This used to skip anything under 60 ms as "close enough" — which is more
                // than a frame, so stepping one frame often didn't change the picture.)
                p.seekTo(offsetMs)
            }
            slotLayerId[k] = l.id
            if (audioOnly) p.volume = l.value(Prop.VOLUME, offsetMs).coerceIn(0f, 1f)
            p.playWhenReady = play
        }

        fun isLoading() = (0 until size).any { slotActive[it] && players[it].playbackState == Player.STATE_BUFFERING }

        /** Keep on-screen players in step with the clock (and audio at its keyframed volume). */
        fun follow(t: Long) {
            for (k in 0 until size) {
                if (!slotActive[k]) continue
                val l = layers.firstOrNull { it.id == slotLayerId[k] } ?: continue
                val p = players[k]
                if (!p.playWhenReady) p.playWhenReady = true
                val expected = t - l.startMs
                if (audioOnly) p.volume = l.value(Prop.VOLUME, expected).coerceIn(0f, 1f)
                if (p.isPlaying) {
                    val drift = p.currentPosition - expected // + = player ahead of the clock
                    val now = android.os.SystemClock.uptimeMillis()
                    if (abs(drift) > 600 && now - lastCorrection[k] > 2000) {
                        // Way off: jump. (A jump on 4K footage means decoding from the last
                        // keyframe, which is slow, so it's a last resort.)
                        lastCorrection[k] = now
                        p.seekTo(expected.coerceAtLeast(0))
                    } else {
                        // Slightly off: play a touch faster/slower until it's back in step.
                        val want = driftSpeed(drift)
                        if (want != speed[k]) { speed[k] = want; p.setPlaybackSpeed(want) }
                    }
                }
            }
        }

        /** Video plays the 1080p copy when there is one; sound always uses the original. */
        private fun key(l: Layer) = Key(if (audioOnly) l.uri!! else mapVideoUri(l.uri!!), l.sourceInMs, l.durationMs)

        fun pauseAll() = players.forEach { it.pause() }
        fun release() = players.forEach { it.release() }
    }

    private data class Key(val uri: Uri, val startMs: Long, val lengthMs: Long)

    /** Which file the preview plays for a clip (its 1080p proxy, if one is ready). */
    var mapVideoUri: (Uri) -> Uri = { it }

    val video = Pool(MAX_PLAYERS, audioOnly = false, context)
    val audio = Pool(MAX_AUDIO, audioOnly = true, context)

    // Kept for the preview: the video pool's state.
    val players get() = video.players
    val slotLayerId get() = video.slotLayerId
    val slotActive get() = video.slotActive
    val slotReady get() = video.slotReady

    /** Project frame rate; the playhead always sits on a frame of this rate. */
    var fps: Float = 30f
        set(value) { field = value; playhead = snapToFrame(clock.toLong(), value) }

    /** A seek smaller than this changes nothing on screen: well under one frame. */
    private fun minSeekMs(): Long = (400.0 / fps).toLong().coerceAtLeast(1)

    private var clock = 0.0
        set(value) { field = value; playhead = snapToFrame(value.toLong(), fps) }

    var playhead by mutableLongStateOf(0L); private set
    var playing by mutableStateOf(false); private set
    var totalMs by mutableLongStateOf(0L); private set
    /**
     * How long the clock may still wait for loading players. Topped up once per EVENT
     * (play, seek, a clip loaded from cold), never per frame: a player that keeps
     * re-loading must not stall the clock over and over (that made playback crawl).
     */
    private var waitBudgetMs = 0L

    private fun topUpWait() {
        if (video.loadedFromCold || audio.loadedFromCold) waitBudgetMs = WAIT_MS
        video.loadedFromCold = false; audio.loadedFromCold = false
    }

    // ---------- scrub: live frames while slipping / trimming ----------
    // Re-cutting a clip's player on every finger movement would reload it each time, so the
    // picture only updated on release. A separate player holds the WHOLE file instead and
    // just jumps around in it, drawn in place of the clip until its own player has caught up.

    private val appContext = context.applicationContext
    private val scrubLazy = lazy {
        ExoPlayer.Builder(appContext).build().apply {
            volume = 0f
            setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC) // quick while dragging
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() { scrubReady = true }
            })
        }
    }
    val scrubPlayer: ExoPlayer by scrubLazy
    /** The layer being scrubbed (its normal picture is hidden while the scrub one shows). */
    var scrubLayerId by mutableStateOf<Long?>(null); private set
    var scrubReady by mutableStateOf(false); private set
    private var scrubUri: Uri? = null
    private var scrubReleasedAt = 0L

    fun beginScrub(layerId: Long) {
        scrubLayerId = layerId
        scrubReleasedAt = 0L
    }

    /** Show [layer]'s source at [sourceMs] (ms into the file). */
    fun scrubTo(layer: Layer, sourceMs: Long) {
        if (scrubLayerId != layer.id) return
        val uri = mapVideoUri(layer.uri ?: return)
        val p = scrubPlayer
        if (uri != scrubUri) {
            scrubUri = uri; scrubReady = false
            p.setMediaItem(MediaItem.fromUri(uri), sourceMs.coerceAtLeast(0))
            p.prepare()
        } else {
            p.seekTo(sourceMs.coerceAtLeast(0))
        }
    }

    /** Finger lifted: let the clip's own player show the exact frame, then hide the scrub one. */
    fun endScrub() {
        if (scrubLayerId == null) return
        scrubReleasedAt = android.os.SystemClock.uptimeMillis()
        scrubPlayer.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
        scrubPlayer.seekTo(scrubPlayer.currentPosition) // land exactly on the last frame asked for
        scrubPlayer.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC)
    }

    /** Hand back from the scrub picture once the clip's player has drawn (or after a moment). */
    private fun settleScrub() {
        val id = scrubLayerId ?: return
        if (scrubReleasedAt == 0L) return
        val k = (0 until video.size).firstOrNull { video.slotLayerId[it] == id }
        val onScreen = video.layers.any { it.id == id && it.activeAt(clock.toLong()) }
        val caughtUp = !onScreen || (k != null && video.slotActive[k] && video.slotReady[k])
        val waited = android.os.SystemClock.uptimeMillis() - scrubReleasedAt
        // (wait at least past the edit's 120 ms hand-over, so we don't hand back to the old cut)
        if ((caughtUp && waited > 400) || waited > 2500) { scrubLayerId = null; scrubReleasedAt = 0L }
    }

    /** Called whenever the edit changes. [layers] in row order (top first). */
    fun setLayers(layers: List<Layer>) {
        video.layers = layers.filter { it.kind == LayerKind.VIDEO && it.visible && it.uri != null }
        audio.layers = layers.filter { it.kind == LayerKind.AUDIO && it.visible && it.uri != null }
        totalMs = layers.filter { it.visible }.maxOfOrNull { it.endMs } ?: 0L
        clock = clock.coerceIn(0.0, totalMs.toDouble())
        video.forgetChanged(); audio.forgetChanged()
        arrange(seeking = true)
    }

    /**
     * Exporting needs the phone's video decoders (a 2K 60 fps clip per layer is a lot of
     * work), and the preview's players were holding several of them. While exporting the
     * preview lets go of everything; [wake] loads it back.
     */
    var hibernating = false; private set

    fun hibernate() {
        pause()
        hibernating = true
        video.hibernate(); audio.hibernate()
        if (scrubLazy.isInitialized()) { scrubPlayer.stop(); scrubPlayer.clearMediaItems(); scrubUri = null }
        scrubLayerId = null
    }

    fun wake() {
        if (!hibernating) return
        hibernating = false
        arrange(seeking = true)
    }

    private fun arrange(seeking: Boolean) {
        if (hibernating) return
        val t = clock.toLong()
        video.arrange(t, seeking)
        audio.arrange(t, seeking)
    }

    fun seek(t: Long) {
        clock = snapToFrame(t, fps).coerceIn(0, totalMs).toDouble()
        arrange(seeking = true)
    }

    fun toggle() = if (playing) pause() else play()

    fun play() {
        if (totalMs <= 0 || hibernating) return
        shuttle = 0f
        scrubLayerId = null
        if (clock >= totalMs - 40) clock = 0.0
        playing = true
        arrange(seeking = true)
        waitBudgetMs = WAIT_MS // starting: let everything on screen get ready together
        video.loadedFromCold = false; audio.loadedFromCold = false
    }

    fun pause() {
        playing = false
        video.pauseAll(); audio.pauseAll()
        arrange(seeking = false)
    }

    /** Called once per screen frame. */
    // ---------- shuttle: hold the preview to fast-forward / rewind ----------
    /** Current shuttle speed (×, negative = backwards); 0 when not shuttling. */
    var shuttle by mutableFloatStateOf(0f); private set
    private var shuttleHeldMs = 0L
    private var sinceShuttleSeekMs = 0L

    /** Start fast-forwarding (forward = true) or rewinding. It speeds up the longer it's held. */
    fun startShuttle(forward: Boolean) {
        pause()
        shuttleHeldMs = 0L; sinceShuttleSeekMs = 0L
        shuttle = if (forward) 2f else -2f
    }

    /** Finger lifted: stop dead, on an exact frame. */
    fun stopShuttle() {
        if (shuttle == 0f) return
        shuttle = 0f
        seek(clock.toLong())
    }

    private fun tickShuttle(dt: Long) {
        shuttleHeldMs += dt
        val speed = when { shuttleHeldMs > 3500 -> 8f; shuttleHeldMs > 1500 -> 4f; else -> 2f }
        shuttle = if (shuttle > 0) speed else -speed
        clock = (clock + dt * shuttle).coerceIn(0.0, totalMs.toDouble())
        // The playhead moves every frame; the pictures catch up a few times a second
        // (seeking every frame would just queue up seeks the decoders can't keep up with).
        sinceShuttleSeekMs += dt
        if (sinceShuttleSeekMs >= 120 || clock <= 0.0 || clock >= totalMs) {
            sinceShuttleSeekMs = 0
            arrange(seeking = true)
        }
        if (clock <= 0.0 || clock >= totalMs) stopShuttle()
    }

    fun tick(deltaMs: Long) {
        settleScrub()
        if (shuttle != 0f) { tickShuttle(deltaMs.coerceIn(0, 100)); return }
        if (!playing) return
        val dt = deltaMs.coerceIn(0, 100) // a stalled frame mustn't fling the clock forward

        // Wait (briefly) for anything on screen/in the mix that's still loading.
        topUpWait()
        if ((video.isLoading() || audio.isLoading()) && waitBudgetMs > 0) { waitBudgetMs -= dt; return }
        waitBudgetMs = 0

        val before = clock.toLong()
        clock += dt
        if (clock >= totalMs) { clock = 0.0; arrange(seeking = true); return } // loop

        // Something started, ended, or is coming up soon → reassign players.
        val t = clock.toLong()
        val changed = (video.layers + audio.layers).any {
            it.startMs in (before + 1)..t || it.endMs in (before + 1)..t ||
                (it.startMs - LOOKAHEAD_MS) in (before + 1)..t
        }
        if (changed) arrange(seeking = false)
        video.follow(t)
        audio.follow(t)
    }

    fun release() { video.release(); audio.release(); if (scrubLazy.isInitialized()) scrubPlayer.release() }
}
