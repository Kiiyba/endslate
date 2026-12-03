package com.kiiyba.editor

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Video is a stack of still frames (30 a second, say). Edits and the playhead should land
 * exactly on a frame, never between two, so cuts are clean and what you scrub to is a
 * real frame. All times are still stored in milliseconds; these helpers round them to frames.
 */
fun frameIndex(ms: Long, fps: Float): Long = (ms * fps / 1000.0).roundToLong()
fun frameToMs(frame: Long, fps: Float): Long = (frame * 1000.0 / fps).roundToLong()
fun snapToFrame(ms: Long, fps: Float): Long = frameToMs(frameIndex(ms, fps), fps)

/** "m:ss:ff": minutes, seconds, frame within the second. */
fun formatTimecode(ms: Long, fps: Float): String {
    val perSec = kotlin.math.round(fps).toLong().coerceAtLeast(1)
    val f = frameIndex(ms.coerceAtLeast(0), fps)
    // count whole seconds from real time, frames within the second from the frame number
    val secs = (frameToMs(f, fps) / 1000)
    val ff = (f - frameIndex(secs * 1000, fps)).coerceIn(0, perSec - 1)
    return "%d:%02d:%02d".format(secs / 60, secs % 60, ff)
}

val STANDARD_FPS = listOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)

/** Phones report slightly wobbly rates (29.98, 59.7…). Snap to the standard rate it's meant to be. */
fun normalizeFps(raw: Float): Float {
    if (raw <= 1f || raw.isNaN()) return 30f
    // Broadcast rates (29.97…) only when the file says so almost exactly; phones mean 30.
    listOf(23.976f, 29.97f, 59.94f).firstOrNull { abs(it - raw) < 0.005f }?.let { return it }
    val near = listOf(24f, 25f, 30f, 50f, 60f).minBy { abs(it - raw) }
    return if (abs(near - raw) < 0.6f) near else raw
}

fun fpsLabel(fps: Float): String =
    if (fps % 1f == 0f) fps.toInt().toString() else "%.3f".format(fps).trimEnd('0').trimEnd('.')

/** Frame rate of a video file's picture track (30 if it can't be read). */
fun readFrameRate(context: Context, uri: Uri): Float {
    val ex = MediaExtractor()
    return try {
        ex.setDataSource(context, uri, null)
        val fmt = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
            .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
        val raw = when {
            fmt == null || !fmt.containsKey(MediaFormat.KEY_FRAME_RATE) -> 30f
            else -> runCatching { fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                .getOrElse { runCatching { fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30f) }
        }
        normalizeFps(raw)
    } catch (e: Exception) {
        30f
    } finally {
        ex.release()
    }
}
