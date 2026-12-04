package com.kiiyba.editor

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * PROXIES: lightweight 1080p copies of clips that are bigger than 1080p, made once in the
 * background. The preview plays the copy (decoding 4K is what makes phones struggle, and
 * video can only be decoded at the size it was recorded); EXPORT ALWAYS USES THE ORIGINAL.
 *
 * Copies have no sound (the preview's sound comes from the audio layers, which use the
 * originals) and a keyframe every half second, so scrubbing is snappy.
 */
@UnstableApi
object Proxies {
    const val SHORT_SIDE = 1080

    enum class Status { NOT_NEEDED, QUEUED, MAKING, READY, FAILED }
    data class State(val status: Status, val progress: Int = 0)

    /** Per clip file. Compose watches this, so the UI updates as copies are made. */
    val states = mutableStateMapOf<Uri, State>()

    /** The playback setting: true = play 1080p copies when they exist ("1080p"), false = "Full". */
    var useProxies by mutableStateOf(true)
        private set

    /** Settings switch: make copies automatically. Off = no new copies (saves phone storage). */
    var autoProxies by mutableStateOf(true)
        private set

    private const val PREFS = "playback"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main) // outlives any one screen
    private val queue = ArrayDeque<Uri>()
    private var running = false

    fun load(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        useProxies = prefs.getBoolean("useProxies", true)
        autoProxies = prefs.getBoolean("autoProxies", true)
    }

    fun setAutoProxies(context: Context, on: Boolean) {
        autoProxies = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("autoProxies", on).apply()
        if (on) {
            // look at everything again (clips skipped while it was off)
            states.entries.filter { it.value.status != Status.READY && it.value.status != Status.MAKING }.map { it.key }.forEach { states.remove(it) }
        } else {
            queue.clear()
            states.entries.filter { it.value.status == Status.QUEUED }.map { it.key }.forEach { states.remove(it) }
        }
    }

    /** Space taken by copies, in bytes. */
    fun storageBytes(context: Context): Long =
        File(context.filesDir, "proxies").listFiles().orEmpty().sumOf { it.length() }

    /** Delete every finished copy (one being made right now is left to finish). */
    fun deleteAll(context: Context) {
        queue.clear()
        File(context.filesDir, "proxies").listFiles().orEmpty().filter { !it.name.endsWith(".part") }.forEach { it.delete() }
        states.entries.filter { it.value.status != Status.MAKING }.map { it.key }.forEach { states.remove(it) }
    }

    /** Any copies to switch between (for the Full / 1080p chip)? */
    val anyReady: Boolean get() = states.values.any { it.status == Status.READY }

    fun setUseProxies(context: Context, on: Boolean) {
        useProxies = on
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("useProxies", on).apply()
    }

    /** Clips with a short side above 1080 px get a copy. */
    fun needsProxy(width: Int, height: Int) = minOf(width, height) > SHORT_SIDE

    /** What the preview should play for [uri]. */
    fun playbackUri(context: Context, uri: Uri): Uri =
        if (useProxies && states[uri]?.status == Status.READY) Uri.fromFile(file(context, uri)) else uri

    fun file(context: Context, uri: Uri): File {
        val dir = File(context.filesDir, "proxies").apply { mkdirs() }
        val name = MessageDigest.getInstance("SHA-1").digest(uri.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, "${name}_$SHORT_SIDE.mp4")
    }

    /** Make sure [uri] has a copy if it needs one (queued in the background; safe to call often). */
    fun ensure(context: Context, uri: Uri) {
        if (uri in states) return
        states[uri] = State(Status.QUEUED)
        val app = context.applicationContext
        scope.launch {
            val needed = withContext(Dispatchers.IO) {
                if (file(app, uri).exists()) null
                else runCatching { readClipInfo(app, uri) }.getOrNull()?.let { needsProxy(it.width, it.height) } ?: false
            }
            when {
                needed == null -> states[uri] = State(Status.READY)
                needed == false -> states[uri] = State(Status.NOT_NEEDED)
                !autoProxies -> states[uri] = State(Status.NOT_NEEDED) // switched off: skip (re-checked if switched on)
                else -> { queue.addLast(uri); runNext(app) }
            }
        }
    }

    private fun runNext(context: Context) {
        if (running) return
        val uri = queue.removeFirstOrNull() ?: return
        running = true
        states[uri] = State(Status.MAKING, 0)
        scope.launch {
            val out = file(context, uri)
            val tmp = File(out.parentFile, out.name + ".part")
            try {
                val item = EditedMediaItem.Builder(MediaItem.fromUri(uri))
                    .setRemoveAudio(true)
                    .setEffects(Effects(listOf(), listOf(Presentation.createForShortSide(SHORT_SIDE))))
                    .build()
                val composition = Composition.Builder(listOf(EditedMediaItemSequence.Builder(item).build()))
                    .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                    .build()
                Exporter.runTransformer(context, composition, tmp, { p -> states[uri] = State(Status.MAKING, p) }) { b ->
                    b.setEncoderFactory(
                        DefaultEncoderFactory.Builder(context)
                            .setRequestedVideoEncoderSettings(
                                VideoEncoderSettings.Builder()
                                    .setBitrate(8_000_000)
                                    .setiFrameIntervalSeconds(0.5f)
                                    .build()
                            ).build()
                    )
                }
                withContext(Dispatchers.IO) { tmp.renameTo(out) }
                states[uri] = State(Status.READY)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                tmp.delete()
                states[uri] = State(Status.FAILED) // the original still plays
            } finally {
                running = false
                runNext(context)
            }
        }
    }
}
