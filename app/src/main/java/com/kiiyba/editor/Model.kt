package com.kiiyba.editor

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri

/**
 * A video clip as it will appear on screen.
 * width/height are the *displayed* size, i.e. after the phone's rotation
 * flag is applied (phones often store portrait video sideways plus a "rotate 90" note).
 */
data class ClipInfo(
    val uri: Uri,
    val width: Int,
    val height: Int,
    val durationMs: Long,
)

/**
 * A text layer. Position and size are stored as fractions of the frame
 * (0..1) rather than pixels, so the same layer works for the small preview
 * on screen and the full-resolution export.
 */
data class TextLayer(
    val text: String = "Your text",
    val x: Float = 0.5f,      // centre, as a fraction of frame width
    val y: Float = 0.5f,      // centre, as a fraction of frame height
    val size: Float = 0.08f,  // text height, as a fraction of frame width
)

fun readClipInfo(context: Context, uri: Uri): ClipInfo {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(context, uri)
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1080
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1920
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val dur = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        return if (rot == 90 || rot == 270) ClipInfo(uri, h, w, dur) else ClipInfo(uri, w, h, dur)
    } finally {
        r.release()
    }
}
