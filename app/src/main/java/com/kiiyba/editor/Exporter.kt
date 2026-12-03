package com.kiiyba.editor

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import android.graphics.Matrix
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.util.Size
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.RgbMatrix
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.Presentation
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Export pipeline:
 *   segments (clip / clip / black gap / clip…) played back to back
 *   -> scale every frame to the canvas size
 *   -> draw whichever text layers are active at that moment
 *   -> encode H.264 -> save to the gallery
 */
@UnstableApi
object Exporter {

    /** What a source clip actually is (for deciding whether to convert it, and for error reports). */
    data class ClipProbe(val fps: Float, val width: Int, val height: Int, val mime: String, val hdr: Boolean, val durationMs: Long)

    /** Thrown when an export fails; [report] is a full, copyable description of what went wrong. */
    class ExportFailure(val report: String, cause: Throwable) : Exception(cause.message, cause)

    /**
     * Must be called on the main thread. Returns the gallery Uri.
     *
     * If every clip already matches the project frame rate, it's one pass. If not, each
     * mismatched clip is first CONVERTED on its own (to the project frame rate, frame size,
     * and standard colour), then everything is assembled from the converted copies. Because
     * every piece then matches, mixed-rate footage can't trip up the final assembly.
     */
    suspend fun export(
        context: Context,
        layers: List<Layer>,
        canvasW: Int,
        canvasH: Int,
        fps: Float,
        onProgress: (Int) -> Unit,
        onStage: (String) -> Unit = {},
    ): Uri {
        val segments = buildSegments(layers)
        require(segments.isNotEmpty()) { "Nothing to export" }
        val probes = withContext(Dispatchers.IO) {
            segments.mapNotNull { it.layer?.uri }.distinct().associateWith { probe(context, it) }
        }
        val temps = mutableListOf<File>()
        try {
            val mismatched = segments.indices.filter { i ->
                val u = segments[i].layer?.uri ?: return@filter false
                kotlin.math.abs((probes[u]?.fps ?: fps) - fps) > 0.5f
            }
            var finalSegments = segments
            val convertShare = if (mismatched.isEmpty()) 0 else 60 // % of the progress bar
            if (mismatched.isNotEmpty()) {
                val replaced = segments.toMutableList()
                mismatched.forEachIndexed { k, i ->
                    val seg = segments[i]
                    val src = probes[seg.layer!!.uri]!!
                    onStage("Converting clip ${k + 1} of ${mismatched.size} (${fpsLabel(src.fps)} → ${fpsLabel(fps)} fps)")
                    val f = File(context.cacheDir, "conform_${k}_${System.currentTimeMillis()}.mp4")
                    temps += f
                    conform(context, seg, src.fps, fps, canvasW, canvasH, f) { p ->
                        onProgress((k * 100 + p) * convertShare / (mismatched.size * 100))
                    }
                    replaced[i] = seg.copy(layer = seg.layer.copy(uri = Uri.fromFile(f), sourceInMs = 0), sourceStartMs = 0)
                }
                finalSegments = replaced
            }
            onStage("Exporting")
            val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")
            temps += out
            runTransformer(context, assemble(context, layers, finalSegments, canvasW, canvasH, fps), out) { p ->
                onProgress(convertShare + p * (100 - convertShare) / 100)
            }
            return withContext(Dispatchers.IO) { saveToGallery(context, out) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            throw ExportFailure(report(e, segments, probes, canvasW, canvasH, fps), e)
        } finally {
            temps.forEach { it.delete() }
        }
    }

    /** The final edit: clips and black gaps back to back, plus every effect. */
    private fun assemble(
        context: Context, layers: List<Layer>, segments: List<Segment>, canvasW: Int, canvasH: Int, fps: Float,
    ): Composition {
        val black = blackFrame(context, canvasW, canvasH)
        val items = segments.map { s ->
            val l = s.layer
            if (l?.uri != null) {
                EditedMediaItem.Builder(clipped(l.uri, s.sourceStartMs, s.lengthMs)).build()
            } else {
                // Gaps are a black still image held for the gap's length.
                val item = MediaItem.Builder()
                    .setUri(Uri.fromFile(black))
                    .setImageDurationMs(s.lengthMs)
                    .build()
                EditedMediaItem.Builder(item).setFrameRate(kotlin.math.round(fps).toInt().coerceAtLeast(1)).build()
            }
        }
        val texts = layers.filter { it.kind == LayerKind.TEXT && it.visible }
        val effects = Effects(
            listOf(),
            listOf(
                Presentation.createForWidthAndHeight(canvasW, canvasH, Presentation.LAYOUT_SCALE_TO_FIT),
                VideoTransform(segments, canvasW, canvasH),   // animated position/scale/rotation
                VideoOpacity(segments),                       // animated fade (over black)
                OverlayEffect(ImmutableList.copyOf<TextureOverlay>(texts.map { TextLayerOverlay(it, canvasW, canvasH) })),
            ),
        )
        return Composition.Builder(listOf(EditedMediaItemSequence(items)))
            .setEffects(effects)
            .experimentalSetForceAudioTrack(true) // silence for gaps / clips without sound
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
    }

    /** One clip on its own → project frame rate, frame size and standard (SDR) colour. */
    private suspend fun conform(
        context: Context, seg: Segment, srcFps: Float, fps: Float, w: Int, h: Int, out: File, onProgress: (Int) -> Unit,
    ) {
        val effects = buildList<androidx.media3.common.Effect> {
            add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT))
            // e.g. 60 → 30: keep every other frame, evenly. (Slower clips can't gain frames.)
            if (srcFps > fps + 0.5f) add(FrameDropEffect.createSimpleFrameDropEffect(srcFps, fps))
        }
        val item = EditedMediaItem.Builder(clipped(seg.layer!!.uri!!, seg.sourceStartMs, seg.lengthMs))
            .setEffects(Effects(listOf(), effects))
            .build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence(listOf(item))))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        runTransformer(context, composition, out, onProgress)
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
    private suspend fun runTransformer(context: Context, composition: Composition, out: File, onProgress: (Int) -> Unit) =
        coroutineScope {
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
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
        e: Throwable, segments: List<Segment>, probes: Map<Uri, ClipProbe>, w: Int, h: Int, fps: Float,
    ): String = buildString {
        appendLine("Endslate ${BuildConfig.VERSION_NAME} export failed")
        val code = (e as? ExportException)?.errorCodeName
        appendLine("Error: ${code ?: e.javaClass.simpleName}: ${e.message}")
        var c = e.cause
        while (c != null && c !== c.cause) { appendLine("Caused by: ${c.javaClass.simpleName}: ${c.message}"); c = c.cause }
        appendLine()
        appendLine("Project: ${w}x$h @ ${fpsLabel(fps)} fps, ${segments.size} segments")
        appendLine("Clips:")
        segments.mapNotNull { it.layer }.distinctBy { it.uri }.forEach { l ->
            val p = probes[l.uri]
            appendLine(" - ${l.name}: " + if (p == null) "?" else
                "${p.width}x${p.height}, ${fpsLabel(p.fps)} fps, ${p.mime}, ${if (p.hdr) "HDR" else "SDR"}, ${p.durationMs} ms")
        }
        appendLine()
        append(e.stackTraceToString().lineSequence().take(25).joinToString("\n"))
    }

    /** Which video layer is on screen at timeline time [t], and its own clock. */
    private fun videoAt(segments: List<Segment>, t: Long): Pair<Layer, Long>? {
        val s = segments.firstOrNull { t >= it.startMs && t < it.endMs } ?: segments.lastOrNull()
        val l = s?.layer ?: return null
        return l to l.local(t)
    }

    /**
     * Moves/scales/rotates the clip every frame. The GPU works in a -1..1 square, so we
     * convert to pixels, transform, and convert back; otherwise rotation would squash
     * a 9:16 frame.
     */
    private class VideoTransform(
        private val segments: List<Segment>,
        private val w: Int,
        private val h: Int,
    ) : MatrixTransformation {
        override fun configure(inputWidth: Int, inputHeight: Int) = Size(inputWidth, inputHeight) // keep frame size
        override fun getMatrix(presentationTimeUs: Long): Matrix {
            val m = Matrix()
            val (l, lt) = videoAt(segments, presentationTimeUs / 1000) ?: return m
            val s = l.value(Prop.SCALE, lt)
            val rot = l.value(Prop.ROTATION, lt)
            val dx = (l.value(Prop.X, lt) - 0.5f) * 2f
            val dy = -(l.value(Prop.Y, lt) - 0.5f) * 2f // GPU y points up
            m.setScale(w / 2f, h / 2f)
            m.postScale(s, s)
            m.postRotate(-rot) // clockwise on screen = negative with y up
            m.postScale(2f / w, 2f / h)
            m.postTranslate(dx, dy)
            return m
        }
    }

    /** Fades the clip toward black (there's nothing underneath a clip yet). */
    private class VideoOpacity(private val segments: List<Segment>) : RgbMatrix {
        override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
            val a = videoAt(segments, presentationTimeUs / 1000)?.let { (l, lt) -> l.value(Prop.OPACITY, lt).coerceIn(0f, 1f) } ?: 1f
            return floatArrayOf(a, 0f, 0f, 0f, 0f, a, 0f, 0f, 0f, 0f, a, 0f, 0f, 0f, 0f, 1f)
        }
    }

    /**
     * One overlay per text layer. The text is drawn once, at the largest size it ever
     * reaches (so it never gets blurry), then positioned/scaled/rotated/faded per frame.
     */
    private class TextLayerOverlay(private val layer: Layer, private val w: Int, private val h: Int) : BitmapOverlay() {
        private val maxPx: Float
        private val bitmap: Bitmap

        init {
            var m = 0f
            var t = 0L
            while (t <= layer.durationMs) {
                m = maxOf(m, effectivePx(t)); t += 33
            }
            maxPx = m.coerceAtLeast(1f)
            bitmap = renderText(layer.text, maxPx)
        }

        private fun effectivePx(lt: Long) = layer.value(Prop.TEXT_SIZE, lt) * w * layer.value(Prop.SCALE, lt)

        override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
            val t = presentationTimeUs / 1000
            if (!layer.activeAt(t) || layer.text.isBlank()) return OverlaySettings.Builder().setAlphaScale(0f).build()
            val lt = layer.local(t)
            val k = effectivePx(lt) / maxPx
            return OverlaySettings.Builder()
                .setBackgroundFrameAnchor(layer.value(Prop.X, lt) * 2f - 1f, 1f - layer.value(Prop.Y, lt) * 2f)
                .setScale(k, k)
                .setRotationDegrees(-layer.value(Prop.ROTATION, lt))
                .setAlphaScale(layer.value(Prop.OPACITY, lt).coerceIn(0f, 1f))
                .build()
        }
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
