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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Export pipeline:
 *   decode clip -> cut to trim range -> GPU: draw text layer on top -> encode H.264 -> save to gallery
 *
 * Media3 Transformer does the decode/encode; we supply the "effects" in the middle.
 * Later, every new feature (colour, keying, more layers) is just another effect in that list.
 */
@UnstableApi
object Exporter {

    /** Must be called on the main thread (Transformer requires it). Returns the gallery Uri. */
    suspend fun export(
        context: Context,
        clip: ClipInfo,
        startMs: Long,
        endMs: Long,
        layer: TextLayer,
        onProgress: (Int) -> Unit,
    ): Uri = coroutineScope {
        val out = File(context.cacheDir, "export_${System.currentTimeMillis()}.mp4")

        // Draw the text into a transparent image the exact size of the video frame,
        // then lay that image over every frame.
        val overlay = BitmapOverlay.createStaticBitmapOverlay(
            renderTextLayer(clip.width, clip.height, layer)
        )
        val effects = Effects(
            /* audioProcessors = */ listOf(),
            /* videoEffects = */ listOf(OverlayEffect(ImmutableList.of<TextureOverlay>(overlay))),
        )

        val item = MediaItem.Builder()
            .setUri(clip.uri)
            .setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
            )
            .build()

        val edited = EditedMediaItem.Builder(item).setEffects(effects).build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence(listOf(edited))))
            // S22 can shoot HDR10+. Social apps expect normal (SDR) video, so convert.
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264) // plays everywhere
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

    /** Same maths as the on-screen preview, so what you see is what you get. */
    fun renderTextLayer(width: Int, height: Int, layer: TextLayer): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (layer.text.isBlank()) return bmp
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = android.graphics.Color.WHITE
            textSize = layer.size * width
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.CENTER
            setShadowLayer(textSize * 0.08f, 0f, textSize * 0.04f, 0x99000000.toInt())
        }
        val fm = paint.fontMetrics
        val cx = layer.x * width
        val baseline = layer.y * height - (fm.ascent + fm.descent) / 2f
        Canvas(bmp).drawText(layer.text, cx, baseline, paint)
        return bmp
    }

    private fun saveToGallery(context: Context, file: File): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "edit_${System.currentTimeMillis()}.mp4")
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
