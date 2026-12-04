package com.kiiyba.editor

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Waveforms for the timeline: the loudest point in every 10 ms of a file's sound, stored
 * as one byte (0..255). Read once per file by decoding its audio, then kept on disk so it's
 * instant next time. 10 ms is finer than a frame, so cuts can be lined up with beats.
 */
object Waveforms {
    const val BUCKET_MS = 10

    /** Loaded waveforms. Compose watches this, so bars redraw when one arrives. */
    private val cache = mutableStateMapOf<Uri, ByteArray>()
    private val inFlight = mutableSetOf<Uri>()

    fun get(uri: Uri): ByteArray? = cache[uri]

    /** Start reading [uri]'s waveform in the background (once). */
    fun request(context: Context, uri: Uri, scope: CoroutineScope) {
        if (uri in cache || !inFlight.add(uri)) return
        scope.launch(Dispatchers.IO) {
            val peaks = runCatching { loadOrExtract(context.applicationContext, uri) }.getOrNull()
            withContext(Dispatchers.Main) {
                if (peaks != null) cache[uri] = peaks
                inFlight.remove(uri)
            }
        }
    }

    private fun loadOrExtract(context: Context, uri: Uri): ByteArray {
        val dir = File(context.filesDir, "waveforms").apply { mkdirs() }
        val name = MessageDigest.getInstance("SHA-1").digest(uri.toString().toByteArray()).joinToString("") { "%02x".format(it) }
        val f = File(dir, "$name.bin")
        if (f.exists()) return f.readBytes()
        val peaks = extract(context, uri)
        f.writeBytes(peaks)
        return peaks
    }

    /** Decode the file's audio track and collect peaks. */
    private fun extract(context: Context, uri: Uri): ByteArray {
        val ex = MediaExtractor()
        ex.setDataSource(context, uri, null)
        val track = (0 until ex.trackCount).firstOrNull {
            ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: run { ex.release(); return ByteArray(0) }
        ex.selectTrack(track)
        val format = ex.getTrackFormat(track)
        val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, null, null, 0)
        codec.start()
        var acc = PeakAccumulator(format.getInteger(MediaFormat.KEY_SAMPLE_RATE), format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        var floatPcm = false
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        try {
            while (true) {
                if (!inputDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance()
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val of = codec.outputFormat
                        floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                            of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                        acc = acc.withFormat(of.getInteger(MediaFormat.KEY_SAMPLE_RATE), of.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        buf.position(info.offset); buf.limit(info.offset + info.size)
                        if (floatPcm) {
                            val fb = buf.asFloatBuffer(); val a = FloatArray(fb.remaining()); fb.get(a)
                            acc.addFloat(a, info.presentationTimeUs)
                        } else {
                            val sb = buf.asShortBuffer(); val a = ShortArray(sb.remaining()); sb.get(a)
                            acc.add(a, info.presentationTimeUs)
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            codec.stop(); codec.release(); ex.release()
        }
        return acc.result()
    }
}

/** Turns decoded sound into one peak per 10 ms bucket. Kept separate so it can be tested. */
class PeakAccumulator(private val sampleRate: Int, private val channels: Int) {
    private val peaks = ArrayList<Float>()

    fun withFormat(rate: Int, ch: Int): PeakAccumulator =
        if (rate == sampleRate && ch == channels) this else PeakAccumulator(rate, ch).also { it.peaks.addAll(peaks) }

    /** [pcm] is interleaved 16-bit audio starting at [ptsUs]. */
    fun add(pcm: ShortArray, ptsUs: Long) = addSamples(pcm.size, ptsUs) { abs(pcm[it].toFloat()) / 32768f }

    fun addFloat(pcm: FloatArray, ptsUs: Long) = addSamples(pcm.size, ptsUs) { abs(pcm[it]) }

    private inline fun addSamples(count: Int, ptsUs: Long, level: (Int) -> Float) {
        val frames = count / channels
        val startFrame = ptsUs * sampleRate / 1_000_000
        for (f in 0 until frames) {
            val bucket = ((startFrame + f) * 1000 / sampleRate / Waveforms.BUCKET_MS).toInt()
            while (peaks.size <= bucket) peaks.add(0f)
            var m = peaks[bucket]
            for (c in 0 until channels) m = maxOf(m, level(f * channels + c))
            peaks[bucket] = m
        }
    }

    /** 0..255 per bucket. A square-root curve so quiet passages are still visible. */
    fun result(): ByteArray = ByteArray(peaks.size) { (sqrt(peaks[it].coerceIn(0f, 1f)) * 255f).toInt().toByte() }
}

/** Peak (0..1) at [ms] into the file. */
fun ByteArray.peakAt(ms: Long): Float {
    val i = (ms / Waveforms.BUCKET_MS).toInt()
    return if (i in indices) (this[i].toInt() and 0xFF) / 255f else 0f
}
