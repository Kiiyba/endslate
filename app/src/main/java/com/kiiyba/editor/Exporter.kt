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
import androidx.media3.effect.BitmapOverlay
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
                EditedMediaItem.Builder(item).setFrameRate(30).build()
            }
        }

        val texts = layers.filter { it.kind == LayerKind.TEXT && it.visible }
        val effects = Effects(
            listOf(),
            listOf(
                Presentation.createForWidthAndHeight(canvasW, canvasH, Presentation.LAYOUT_SCALE_TO_FIT),
                OverlayEffect(ImmutableList.of<TextureOverlay>(TimedTextOverlay(canvasW, canvasH, texts))),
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

    /**
     * An overlay that redraws itself only when the set of visible text layers changes.
     * The GPU re-uploads the image only when we hand it a different bitmap.
     */
    private class TimedTextOverlay(
        private val w: Int,
        private val h: Int,
        private val texts: List<Layer>,
    ) : BitmapOverlay() {
        private var key: String? = null
        private var bmp: Bitmap? = null

        override fun getBitmap(presentationTimeUs: Long): Bitmap {
            val t = presentationTimeUs / 1000
            val active = texts.filter { it.activeAt(t) }
            val k = active.joinToString(",") { it.id.toString() }
            if (k != key || bmp == null) {
                key = k
                bmp = renderTextLayers(w, h, active)
            }
            return bmp!!
        }
    }

    /** [active] is in row order (top first), so draw it in reverse: bottom row first. */
    fun renderTextLayers(width: Int, height: Int, active: List<Layer>): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        for (layer in active.asReversed()) {
            if (layer.text.isBlank()) continue
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = layer.size * width
                typeface = Typeface.DEFAULT_BOLD
                textAlign = Paint.Align.CENTER
                setShadowLayer(textSize * 0.08f, 0f, textSize * 0.04f, 0x99000000.toInt())
            }
            val fm = paint.fontMetrics
            canvas.drawText(
                layer.text,
                layer.x * width,
                layer.y * height - (fm.ascent + fm.descent) / 2f,
                paint,
            )
        }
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
