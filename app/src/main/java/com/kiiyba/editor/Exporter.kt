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

    /** Must be called on the main thread. Returns the gallery Uri. */
    suspend fun export(
        context: Context,
        layers: List<Layer>,
        canvasW: Int,
        canvasH: Int,
        fps: Float,
        onProgress: (Int) -> Unit,
    ): Uri = coroutineScope {
        val segments = buildSegments(layers)
        require(segments.isNotEmpty()) { "Nothing to export" }

        val black = blackFrame(context, canvasW, canvasH)
        val items = segments.map { s ->
            val l = s.layer
            if (l?.uri != null) {
                val item = MediaItem.Builder()
                    .setUri(l.uri)
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(s.sourceStartMs)
                            .setEndPositionMs(s.sourceStartMs + s.lengthMs)
                            .build()
                    ).build()
                EditedMediaItem.Builder(item).build()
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
                // One steady frame rate for the whole video. Mixing 30 and 60 fps clips
                // (or phones' slightly uneven timing) is a classic cause of judder.
                FrameDropEffect.createDefaultFrameDropEffect(fps),
            ),
        )

        val composition = Composition.Builder(listOf(EditedMediaItemSequence(items)))
            .setEffects(effects)
            .experimentalSetForceAudioTrack(true) // silence for gaps / clips without sound
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .build()

        val progressJob = launch {
            val holder = ProgressHolder()
            while (true) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress)
                }
                delay(200)
            }
        }

        try {
            suspendCancellableCoroutine { cont ->
                transformer.addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        cont.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        cont.resumeWithException(exportException)
                    }
                })
                cont.invokeOnCancellation { transformer.cancel() }
                transformer.start(composition, out.absolutePath)
            }
        } finally {
            progressJob.cancel()
        }

        val uri = withContext(Dispatchers.IO) { saveToGallery(context, out) }
        out.delete()
        uri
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
