package com.kiiyba.editor

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Multi-layer export.
 *
 * Every visible layer becomes its own track ("sequence") and a compositor stacks them,
 * drawing each with its animated position / scale / rotation / opacity every frame.
 *
 *   track 0      an invisible TIMING TRACK, full length, at the project frame rate.
 *                (The compositor's first track is drawn on top AND sets the output timing,
 *                and output stops when it ends, so it must span the whole edit. Being
 *                invisible, it just gives a steady frame rate; clips at other frame rates
 *                are matched to it frame by frame.)
 *   track 1..n   the layers, top row first.
 *
 * A layer's track starts with a gap (filled with black by the library) until the layer
 * begins, and after it ends the compositor would keep showing its last frame. So outside
 * its own time range each layer is drawn fully transparent.
 */
@UnstableApi
object Exporter {

    /** What a source clip actually is (for sizing, and for error reports). */
    data class ClipProbe(val fps: Float, val width: Int, val height: Int, val mime: String, val hdr: Boolean, val durationMs: Long)

    /** Thrown when an export fails; [report] is a full, copyable description of what went wrong. */
    class ExportFailure(val report: String, cause: Throwable) : Exception(cause.message, cause)

    /** One layer's track, plus what the compositor needs to draw it. */
    private class Track(val layer: Layer, val sequence: EditedMediaItemSequence, val maxTextPx: Float = 1f)

    /** Must be called on the main thread. Returns the gallery Uri. */
    suspend fun export(
        context: Context,
        layers: List<Layer>,
        canvasW: Int,
        canvasH: Int,
        fps: Float,
        onProgress: (Int) -> Unit,
        onStage: (String) -> Unit = {},
    ): Uri {
        val visible = flattenAll(layers).filter { // compound clips → their insides
            it.visible && when (it.kind) {
                LayerKind.VIDEO, LayerKind.AUDIO -> it.uri != null
                LayerKind.TEXT -> it.text.isNotBlank()
                LayerKind.ADJUST -> true
                LayerKind.COMPOUND -> false
            }
        }
        require(visible.isNotEmpty()) { "Nothing to export" }
        val totalMs = layers.filter { it.visible }.maxOf { it.endMs }
        val probes = withContext(Dispatchers.IO) {
            visible.mapNotNull { it.uri }.distinct().associateWith { probe(context, it) }
        }
        val temps = mutableListOf<File>()
        CrashLog.doing(
            context,
            "exporting ${canvasW}×${canvasH} at ${fps} fps; " +
                "${visible.count { it.kind == LayerKind.VIDEO }} video, ${visible.count { it.kind == LayerKind.AUDIO }} audio, " +
                "${visible.count { it.kind == LayerKind.TEXT }} text layers; sources: " +
                probes.values.distinct().joinToString { "${it.width}×${it.height} ${"%.0f".format(it.fps)}fps ${it.mime}${if (it.hdr) " HDR" else ""}" }
        )
        try {
            onStage("Exporting")
            val composition = withContext(Dispatchers.IO) {
                if (needsCompositor(visible)) {
                    // blend modes / adjustment layers: our own compositor (Compositor.kt)
                    buildStackComposition(context, visible, totalMs, canvasW, canvasH, fps)
                } else {
                    buildComposition(context, visible, totalMs, canvasW, canvasH, fps, temps) { uri ->
                        readClipInfo(context, uri).let { it.width to it.height }
                    }
                }
            }
            val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4").also { temps += it }
            runTransformer(context, composition, out, onProgress)
            return withContext(Dispatchers.IO) { saveToGallery(context, out) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ExportFailure(report(e, visible, probes, canvasW, canvasH, fps), e)
        } finally {
            temps.forEach { it.delete() }
            CrashLog.doing(context, null)
        }
    }

    /** Builds the export plan. [clipSize] gives a clip's displayed width × height (swappable in tests). */
    internal fun buildComposition(
        context: Context, layers: List<Layer>, totalMs: Long, w: Int, h: Int, fps: Float, temps: MutableList<File>,
        clipSize: (Uri) -> Pair<Int, Int>,
    ): Composition {
        val frameRate = kotlin.math.round(fps).toInt().coerceAtLeast(1)

        // Track 0: invisible timing track. It also carries a silent audio track, so the
        // video always has sound even if no clip does. (Each track declares its own track
        // types; the library's old all-tracks "force audio" switch breaks on these tracks.)
        val timing = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO))
            .addItem(
                EditedMediaItem.Builder(
                    MediaItem.Builder().setUri(Uri.fromFile(blackFrame(context, w, h))).setImageDurationMs(totalMs).build()
                ).setFrameRate(frameRate).build()
            )
            .build()

        // Tracks 1..n: one per picture layer, top row first.
        val tracks = layers.filter { it.kind != LayerKind.AUDIO }.map { layer ->
            if (layer.kind == LayerKind.VIDEO) {
                val (cw, ch) = clipSize(layer.uri!!)
                // Fit the clip inside the frame (no bars), so a scale of 1.00 = fits the frame.
                val s = min(w.toFloat() / cw, h.toFloat() / ch)
                val fitW = even((cw * s).roundToInt()); val fitH = even((ch * s).roundToInt())
                val item = EditedMediaItem.Builder(clipped(layer.uri, layer.sourceInMs, layer.durationMs))
                    .setRemoveAudio(true) // a clip's sound is its own audio layer
                    .setEffects(Effects(listOf(), listOf(Presentation.createForWidthAndHeight(fitW, fitH, Presentation.LAYOUT_SCALE_TO_FIT))))
                    .build()
                Track(layer, pictureSequence(layer, item, totalMs))
            } else {
                // Text: drawn once at the largest size it reaches, then shown as a still image.
                var maxPx = 1f
                var t = 0L
                while (t <= layer.durationMs) {
                    maxPx = maxOf(maxPx, layer.value(Prop.TEXT_SIZE, t) * w * layer.value(Prop.SCALE, t)); t += 33
                }
                val png = File(context.cacheDir, "text_${layer.id}_${System.currentTimeMillis()}.png").also { temps += it }
                png.outputStream().use { renderText(layer.text, maxPx).compress(Bitmap.CompressFormat.PNG, 100, it) }
                val item = EditedMediaItem.Builder(
                    MediaItem.Builder().setUri(Uri.fromFile(png)).setImageDurationMs(layer.durationMs).build()
                ).setFrameRate(frameRate).build()
                Track(layer, pictureSequence(layer, item, totalMs), maxPx)
            }
        }

        // Sound: one track per audio layer, after all the picture tracks (the compositor
        // numbers its inputs by track position, so this keeps the picture numbering).
        val sound = soundSequences(layers)

        val settings = object : VideoCompositorSettings {
            override fun getOutputSize(inputSizes: List<Size>) = Size(w, h)
            override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
                if (inputId == 0) return HIDDEN // timing track
                val track = tracks.getOrNull(inputId - 1) ?: return HIDDEN
                return overlayFor(track, presentationTimeUs / 1000, w)
            }
        }

        return Composition.Builder(listOf(timing) + tracks.map { it.sequence } + sound)
            .setVideoCompositorSettings(settings)
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    /** One audio-only track per audio layer, with its volume. */
    private fun soundSequences(layers: List<Layer>) = layers.filter { it.kind == LayerKind.AUDIO }.map { layer ->
        val item = EditedMediaItem.Builder(clipped(layer.uri!!, layer.sourceInMs, layer.durationMs))
            .setRemoveVideo(true)
            .setEffects(Effects(listOf(VolumeProcessor(layer)), listOf()))
            .build()
        EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_AUDIO))
            .apply { if (layer.startMs > 0) addGap(layer.startMs * 1000) }
            .addItem(item)
            .build()
    }

    /**
     * The export plan for edits with blend modes or adjustment layers: just the timing track
     * (now carrying our compositor, which draws every picture layer itself) plus the sound.
     * With a single picture track the library's own compositor isn't involved at all.
     */
    internal fun buildStackComposition(
        context: Context, layers: List<Layer>, totalMs: Long, w: Int, h: Int, fps: Float,
    ): Composition {
        val frameRate = kotlin.math.round(fps).toInt().coerceAtLeast(1)
        val stack = layers.filter { it.kind != LayerKind.AUDIO }.asReversed().map { l -> // bottom first
            if (l.kind == LayerKind.TEXT) {
                var maxPx = 1f
                var t = 0L
                while (t <= l.durationMs) { maxPx = maxOf(maxPx, l.value(Prop.TEXT_SIZE, t) * w * l.value(Prop.SCALE, t)); t += 33 }
                StackLayer(l, maxPx)
            } else StackLayer(l)
        }
        val timing = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO))
            .addItem(
                EditedMediaItem.Builder(
                    MediaItem.Builder().setUri(Uri.fromFile(blackFrame(context, w, h))).setImageDurationMs(totalMs).build()
                ).setFrameRate(frameRate)
                    .setEffects(Effects(listOf(), listOf(StackEffect(stack, w, h, fps))))
                    .build()
            )
            .build()
        return Composition.Builder(listOf(timing) + soundSequences(layers)).build()
    }

    /**
     * One picture layer's track: blank until the layer starts, the layer, then blank to the
     * very end of the video. That last part matters: the compositor keeps drawing a finished
     * track's last frame (with the look it had at that moment) for the rest of the export,
     * which froze a shot over everything below it until something higher up covered it.
     * Padding every track to the full length means a track's last frame is always a blank one,
     * at a time when the layer is hidden.
     */
    private fun pictureSequence(layer: Layer, item: EditedMediaItem, totalMs: Long): EditedMediaItemSequence {
        val tailMs = totalMs - layer.endMs
        return EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO))
            .apply { if (layer.startMs > 0) addGap(layer.startMs * 1000) }
            .addItem(item)
            .apply { if (tailMs > 0) addGap(tailMs * 1000) }
            .build()
    }

    private val HIDDEN: OverlaySettings = StaticOverlaySettings.Builder().setAlphaScale(0f).build()

    /** How one layer is drawn at timeline time [t] (same maths as the preview). */
    private fun overlayFor(track: Track, t: Long, w: Int): OverlaySettings {
        val l = track.layer
        if (!l.activeAt(t)) return HIDDEN
        val lt = l.local(t)
        val scale = if (l.kind == LayerKind.TEXT) {
            l.value(Prop.TEXT_SIZE, lt) * w * l.value(Prop.SCALE, lt) / track.maxTextPx
        } else {
            l.value(Prop.SCALE, lt)
        }
        return StaticOverlaySettings.Builder()
            // The compositor only accepts a centre inside the frame.
            .setBackgroundFrameAnchor((l.value(Prop.X, lt) * 2f - 1f).coerceIn(-1f, 1f), (1f - l.value(Prop.Y, lt) * 2f).coerceIn(-1f, 1f))
            .setScale(scale.coerceAtLeast(0.0001f), scale.coerceAtLeast(0.0001f))
            .setRotationDegrees(-l.value(Prop.ROTATION, lt)) // compositor turns counter-clockwise
            .setAlphaScale(l.value(Prop.OPACITY, lt).coerceIn(0f, 1f))
            .build()
    }

    private fun even(v: Int) = (v - v % 2).coerceAtLeast(2)

    /**
     * Applies an audio layer's (keyframeable) volume, sample by sample. Time 0 is the start
     * of the layer, so keyframes line up with what the timeline shows.
     */
    internal class VolumeProcessor(private val layer: Layer) : BaseAudioProcessor() {
        private var frames = 0L

        override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
            return inputAudioFormat
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val bytes = inputBuffer.remaining()
            if (bytes == 0) return
            val ch = inputAudioFormat.channelCount
            val rate = inputAudioFormat.sampleRate
            val n = bytes / (2 * ch)
            val input = inputBuffer.order(ByteOrder.nativeOrder())
            val out = replaceOutputBuffer(bytes)
            var gain = 1f
            for (f in 0 until n) {
                if (f % 64 == 0) gain = layer.value(Prop.VOLUME, (frames + f) * 1000 / rate).coerceIn(0f, 1f)
                repeat(ch) {
                    val v = (input.getShort() * gain).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out.putShort(v.toShort())
                }
            }
            frames += n
            inputBuffer.position(inputBuffer.limit())
            out.flip()
        }

        override fun onFlush() { frames = 0 }
        override fun onReset() { frames = 0 }
    }

    private fun clipped(uri: Uri, startMs: Long, lengthMs: Long) = MediaItem.Builder()
        .setUri(uri)
        .setClippingConfiguration(
            MediaItem.ClippingConfiguration.Builder()
                .setStartPositionMs(startMs)
                .setEndPositionMs(startMs + lengthMs)
                .build()
        ).build()

    /** Runs one Transformer job to completion, reporting 0..100 progress. */
    internal suspend fun runTransformer(
        context: Context, composition: Composition, out: File, onProgress: (Int) -> Unit,
        configure: (Transformer.Builder) -> Unit = {},
    ) =
        coroutineScope {
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .also(configure)
                .build()
            val progressJob = launch {
                val holder = ProgressHolder()
                while (true) {
                    if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                    delay(200)
                }
            }
            try {
                suspendCancellableCoroutine { cont ->
                    transformer.addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            cont.resume(Unit)
                        }

                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            cont.resumeWithException(exportException)
                        }
                    })
                    cont.invokeOnCancellation { transformer.cancel() }
                    transformer.start(composition, out.absolutePath)
                }
            } finally {
                progressJob.cancel()
            }
        }

    fun probe(context: Context, uri: Uri): ClipProbe {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(context, uri, null)
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: return ClipProbe(30f, 0, 0, "no video track", false, 0)
            fun int(k: String) = if (f.containsKey(k)) runCatching { f.getInteger(k) }.getOrNull() else null
            val transfer = int(MediaFormat.KEY_COLOR_TRANSFER)
            ClipProbe(
                fps = readFrameRate(context, uri),
                width = int(MediaFormat.KEY_WIDTH) ?: 0,
                height = int(MediaFormat.KEY_HEIGHT) ?: 0,
                mime = f.getString(MediaFormat.KEY_MIME) ?: "?",
                hdr = transfer == MediaFormat.COLOR_TRANSFER_ST2084 || transfer == MediaFormat.COLOR_TRANSFER_HLG,
                durationMs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) / 1000 else 0,
            )
        } catch (e: Exception) {
            ClipProbe(30f, 0, 0, "unreadable: ${e.message}", false, 0)
        } finally {
            ex.release()
        }
    }

    private fun report(
        e: Throwable, layers: List<Layer>, probes: Map<Uri, ClipProbe>, w: Int, h: Int, fps: Float,
    ): String = buildString {
        appendLine("Endslate ${BuildConfig.VERSION_NAME} export failed")
        val code = (e as? ExportException)?.errorCodeName
        appendLine("Error: ${code ?: e.javaClass.simpleName}: ${e.message}")
        var c = e.cause
        while (c != null && c !== c.cause) { appendLine("Caused by: ${c.javaClass.simpleName}: ${c.message}"); c = c.cause }
        appendLine()
        appendLine("Project: ${w}x$h @ ${fpsLabel(fps)} fps, ${layers.size} layers")
        appendLine("Clips:")
        layers.filter { it.uri != null }.distinctBy { it.uri }.forEach { l ->
            val p = probes[l.uri]
            appendLine(" - ${l.name}: " + if (p == null) "?" else
                "${p.width}x${p.height}, ${fpsLabel(p.fps)} fps, ${p.mime}, ${if (p.hdr) "HDR" else "SDR"}, ${p.durationMs} ms")
        }
        appendLine()
        append(e.stackTraceToString().lineSequence().take(25).joinToString("\n"))
    }

    /** White bold text with a soft shadow, centred in a bitmap with room for the shadow. */
    fun renderText(text: String, px: Float): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = px
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            setShadowLayer(px * 0.08f, 0f, px * 0.04f, 0x99000000.toInt())
        }
        val fm = paint.fontMetrics
        val pad = (px * 0.25f).toInt() + 2
        val bw = (paint.measureText(text.ifEmpty { " " }) + pad * 2).toInt().coerceAtLeast(2)
        val bh = ((fm.descent - fm.ascent) + pad * 2).toInt().coerceAtLeast(2)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawText(text, bw / 2f, bh / 2f - (fm.ascent + fm.descent) / 2f, paint)
        return bmp
    }

    private fun blackFrame(context: Context, w: Int, h: Int): File {
        val f = File(context.cacheDir, "black_${w}x$h.png")
        if (!f.exists()) {
            val small = Bitmap.createBitmap((w / 8).coerceAtLeast(2), (h / 8).coerceAtLeast(2), Bitmap.Config.ARGB_8888)
            small.eraseColor(android.graphics.Color.BLACK)
            f.outputStream().use { small.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        return f
    }

    private fun saveToGallery(context: Context, file: File): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "endslate_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Endslate")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Couldn't create gallery entry")
        resolver.openOutputStream(uri)!!.use { os -> file.inputStream().use { it.copyTo(os) } }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
        return uri
    }
}
