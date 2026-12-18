package com.kiiyba.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/*
 * Endslate's own compositor, used to export edits with blend modes or adjustment layers.
 *
 * The library's compositor can only lay pictures over each other normally, and it draws each
 * layer on its own, so it can't do "multiply with what's below" or "grade everything below".
 * This one builds each frame like Resolve / After Effects do:
 *
 *     start with black
 *     for each layer, bottom row first:
 *         picture layer  → draw it over the picture so far, with its blend mode
 *         adjustment     → move / scale / rotate the picture so far, and grade its colour
 *
 * It runs as one "effect" on the export's timing track: every timing frame asks for the
 * composite at that moment. Video layers are decoded here, by our own decoders, straight
 * into GPU textures; text layers are drawn once into a texture.
 *
 * "The picture so far" lives in two GPU textures used in turn (ping-pong): each step reads
 * one and writes the other, because a shader can't read the image it is drawing into.
 */

/** One layer of the plan, bottom first. */
internal class StackLayer(
    val layer: Layer,
    val textPx: Float = 1f, // text: the size the text bitmap is drawn at
)

@UnstableApi
internal class StackEffect(
    private val layers: List<StackLayer>, // bottom first
    private val w: Int,
    private val h: Int,
    private val fps: Float,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        StackProgram(context.applicationContext, layers, w, h, fps)
}

@UnstableApi
private class StackProgram(
    private val context: Context,
    private val layers: List<StackLayer>,
    private val w: Int,
    private val h: Int,
    fps: Float,
) : BaseGlShaderProgram(/* useHighPrecisionColorComponents= */ false, /* texturePoolCapacity= */ 1) {

    private val halfFrameUs = (500_000 / fps).toLong()
    private var gl: Gl? = null
    private val decoders = HashMap<Long, ClipDecoder>()
    private val textTextures = HashMap<Long, TextTexture>()

    override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(w, h)

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        try {
            val g = gl ?: Gl(w, h).also { gl = it }
            val t = presentationTimeUs / 1000
            val target = g.outputFramebuffer()

            g.clearAccumulator()
            for (sl in layers) {
                val l = sl.layer
                if (!l.activeAt(t) || t >= l.endMs) {
                    // finished: let its decoder go, so only clips on screen hold a decoder
                    if (t >= l.endMs) decoders.remove(l.id)?.release()
                    continue
                }
                val lt = l.local(t)
                when (l.kind) {
                    LayerKind.VIDEO -> {
                        val d = decoders.getOrPut(l.id) {
                            ClipDecoder(context, l.uri!!, l.sourceInMs * 1000, (l.sourceInMs + l.durationMs) * 1000)
                        }
                        if (!d.advanceTo((l.sourceInMs + lt) * 1000, halfFrameUs)) continue
                        // fit inside the frame (scale 1 = fits), like the preview
                        val fit = min(w.toFloat() / d.displayW, h.toFloat() / d.displayH)
                        g.drawLayer(
                            oes = true, tex = d.texId, texMatrix = d.texMatrix,
                            boxW = d.displayW * fit, boxH = d.displayH * fit,
                            move = l.xform(lt, w.toFloat(), h.toFloat()),
                            alpha = l.value(Prop.OPACITY, lt).coerceIn(0f, 1f), blend = l.blend,
                        )
                    }
                    LayerKind.TEXT -> {
                        val tt = textTextures.getOrPut(l.id) { TextTexture(Exporter.renderText(l.text, sl.textPx)) }
                        val own = l.xform(lt, w.toFloat(), h.toFloat())
                        // the bitmap is drawn at textPx; scale it to the size wanted right now
                        val s = l.value(Prop.TEXT_SIZE, lt) * w * l.value(Prop.SCALE, lt) / sl.textPx
                        g.drawLayer(
                            oes = false, tex = tt.texId, texMatrix = FLIP_Y,
                            boxW = tt.width.toFloat(), boxH = tt.height.toFloat(),
                            move = own.copy(s = s),
                            alpha = l.value(Prop.OPACITY, lt).coerceIn(0f, 1f), blend = l.blend,
                        )
                    }
                    LayerKind.ADJUST -> {
                        val strength = l.value(Prop.OPACITY, lt).coerceIn(0f, 1f)
                        val grade = lerp(IDENTITY_COLOUR, gradeMatrix(l, lt), strength)
                        g.adjust(l.xform(lt, w.toFloat(), h.toFloat()), grade)
                    }
                    LayerKind.AUDIO, LayerKind.COMPOUND -> Unit
                }
            }
            g.present(target)
        } catch (e: Exception) {
            throw VideoFrameProcessingException(e, presentationTimeUs)
        }
    }

    override fun release() {
        super.release()
        decoders.values.forEach { it.release() }; decoders.clear()
        textTextures.values.forEach { it.release() }; textTextures.clear()
        gl?.release(); gl = null
    }

    companion object {
        /** Texture coordinates for a bitmap upload: its first row is the top of the picture. */
        val FLIP_Y = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, -1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 1f, 0f, 1f,
        )
    }
}

// ---------------------------------------------------------------------------------------------
// GPU side
// ---------------------------------------------------------------------------------------------

/** Geometry helpers kept free of GL so they can be unit-tested. */
internal object StackMaths {
    /**
     * The four corners (x, y in clip space, -1..1, y up) of a [boxW]×[boxH] picture centred in a
     * [w]×[h] frame and then moved by [move]. Order: top-left, top-right, bottom-left, bottom-right.
     */
    fun corners(boxW: Float, boxH: Float, move: Xform, w: Int, h: Int): FloatArray {
        val out = FloatArray(8)
        val pts = arrayOf(-boxW / 2 to -boxH / 2, boxW / 2 to -boxH / 2, -boxW / 2 to boxH / 2, boxW / 2 to boxH / 2)
        for ((i, p) in pts.withIndex()) {
            val (x, y) = move.apply(p.first, p.second)
            out[i * 2] = x / (w / 2f)
            out[i * 2 + 1] = -y / (h / 2f)
        }
        return out
    }

    /**
     * For an adjustment that moves the picture by [move]: a 3×3 matrix (column-major, for GL)
     * taking a position on the output (texture coords 0..1, y up) to where to read it from.
     */
    fun inverseUv(move: Xform, w: Int, h: Int): FloatArray {
        val r = Math.toRadians(move.rot.toDouble())
        val c = cos(r).toFloat(); val s = sin(r).toFloat()
        val k = 1f / move.s.coerceAtLeast(1e-4f)
        // uv → centred px (y down):  X = (u - 0.5) w,  Y = (0.5 - v) h
        // inverse move:              P = R(-rot) (Q - t) / s
        // centred px → uv:           u = X / w + 0.5,  v = 0.5 - Y / h
        // Written out as u' = a u + b v + e,  v' = c2 u + d v + f:
        val a = c * k                      // dX'/dX
        val b = s * k                      // dX'/dY
        val c2 = -s * k                    // dY'/dX
        val d = c * k                      // dY'/dY
        // X' = a (X - tx) + b (Y - ty);  Y' = c2 (X - tx) + d (Y - ty)
        // with X = (u - .5) w, Y = (.5 - v) h
        val uu = a                         // ∂u'/∂u = a w / w
        val uv = -b * h / w                // ∂u'/∂v
        val vu = -c2 * w / h               // ∂v'/∂u
        val vv = d                         // ∂v'/∂v
        val x0 = -a * move.tx - b * move.ty
        val y0 = -c2 * move.tx - d * move.ty
        // constant terms at u = v = 0: X = -w/2, Y = h/2
        val ue = (a * (-w / 2f) + b * (h / 2f) + x0) / w + 0.5f
        val ve = 0.5f - (c2 * (-w / 2f) + d * (h / 2f) + y0) / h
        return floatArrayOf(
            uu, vu, 0f, // column 0
            uv, vv, 0f, // column 1
            ue, ve, 1f, // column 2
        )
    }
}

private class Gl(private val w: Int, private val h: Int) {
    private val copyProgram = program(VERTEX, COPY_FRAGMENT)
    private val layerOes = program(VERTEX, layerFragment(oes = true))
    private val layer2d = program(VERTEX, layerFragment(oes = false))
    private val adjustProgram = program(VERTEX, ADJUST_FRAGMENT)
    private val tex = IntArray(2)
    private val fbo = IntArray(2)
    private var cur = 0 // which of the two textures holds the picture so far
    private val quad = floatBuffer(8)
    private val uvs = floatBuffer(8).apply { put(floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)).position(0) } // TL TR BL BR
    private val full = floatBuffer(8).apply { put(floatArrayOf(-1f, 1f, 1f, 1f, -1f, -1f, 1f, -1f)).position(0) }

    init {
        GLES20.glGenTextures(2, tex, 0)
        GLES20.glGenFramebuffers(2, fbo, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            setLinearClamp(GLES20.GL_TEXTURE_2D)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[i], 0)
            check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer incomplete" }
        }
    }

    /** The framebuffer the library wants this frame in (bound before drawFrame is called). */
    fun outputFramebuffer(): Int {
        val v = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, v, 0)
        return v[0]
    }

    fun clearAccumulator() {
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[cur])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    }

    /** Draw one picture over the picture so far, with its blend mode. */
    fun drawLayer(
        oes: Boolean, tex: Int, texMatrix: FloatArray, boxW: Float, boxH: Float, move: Xform, alpha: Float, blend: Blend,
    ) {
        if (alpha <= 0f || move.s <= 0f) return
        val src = cur; val dst = 1 - cur
        // 1. carry the picture so far across (the layer only covers part of the frame)
        copy(from = this.tex[src], intoFbo = fbo[dst])
        // 2. draw the layer, reading what's underneath from the other texture
        val p = if (oes) layerOes else layer2d
        GLES20.glUseProgram(p)
        quad.position(0); quad.put(StackMaths.corners(boxW, boxH, move, w, h)).position(0)
        attrib(p, "aPos", quad); attrib(p, "aTex", uvs)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uTexMatrix"), 1, false, texMatrix, 0)
        bindTexture(p, "uSrc", 0, if (oes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES20.GL_TEXTURE_2D, tex)
        bindTexture(p, "uDst", 1, GLES20.GL_TEXTURE_2D, this.tex[src])
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uAlpha"), alpha)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uMode"), blend.ordinal.toFloat())
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        cur = dst
    }

    /** An adjustment layer: move and grade the picture so far. */
    fun adjust(move: Xform, colour: ColourMatrix) {
        val src = cur; val dst = 1 - cur
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[dst])
        GLES20.glViewport(0, 0, w, h)
        val p = adjustProgram
        GLES20.glUseProgram(p)
        attrib(p, "aPos", full); attrib(p, "aTex", uvs)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uTexMatrix"), 1, false, IDENTITY4, 0)
        bindTexture(p, "uDst", 1, GLES20.GL_TEXTURE_2D, tex[src])
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(p, "uInv"), 1, false, StackMaths.inverseUv(move, w, h), 0)
        // the 3×3 colour part (column-major) and the offsets
        val m3 = floatArrayOf(
            colour[0], colour[5], colour[10],
            colour[1], colour[6], colour[11],
            colour[2], colour[7], colour[12],
        )
        GLES20.glUniformMatrix3fv(GLES20.glGetUniformLocation(p, "uColour"), 1, false, m3, 0)
        GLES20.glUniform3f(GLES20.glGetUniformLocation(p, "uOffset"), colour[4], colour[9], colour[14])
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        cur = dst
    }

    /** Hand the finished picture to the library. */
    fun present(outputFbo: Int) {
        copy(from = tex[cur], intoFbo = outputFbo)
    }

    private fun copy(from: Int, intoFbo: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, intoFbo)
        GLES20.glViewport(0, 0, w, h)
        val p = copyProgram
        GLES20.glUseProgram(p)
        attrib(p, "aPos", full); attrib(p, "aTex", uvs)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(p, "uTexMatrix"), 1, false, IDENTITY4, 0)
        bindTexture(p, "uDst", 1, GLES20.GL_TEXTURE_2D, from)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    fun release() {
        GLES20.glDeleteFramebuffers(2, fbo, 0)
        GLES20.glDeleteTextures(2, tex, 0)
        listOf(copyProgram, layerOes, layer2d, adjustProgram).forEach { GLES20.glDeleteProgram(it) }
    }

    private fun attrib(p: Int, name: String, data: FloatBuffer) {
        val loc = GLES20.glGetAttribLocation(p, name)
        if (loc < 0) return
        data.position(0)
        GLES20.glEnableVertexAttribArray(loc)
        GLES20.glVertexAttribPointer(loc, 2, GLES20.GL_FLOAT, false, 0, data)
    }

    private fun bindTexture(p: Int, name: String, unit: Int, target: Int, texId: Int) {
        val loc = GLES20.glGetUniformLocation(p, name)
        if (loc < 0) return
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(target, texId)
        GLES20.glUniform1i(loc, unit)
    }

    companion object {
        val IDENTITY4 = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

        const val VERTEX = """
attribute vec2 aPos;
attribute vec2 aTex;
uniform mat4 uTexMatrix;
varying vec2 vTex;
varying vec2 vScreen;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;
    vScreen = aPos * 0.5 + 0.5;
}"""

        const val COPY_FRAGMENT = """
precision mediump float;
uniform sampler2D uDst;
varying vec2 vTex;
varying vec2 vScreen;
void main() { gl_FragColor = texture2D(uDst, vScreen); }"""

        /** Blend formulas, per channel, as in the W3C compositing spec (d = below, s = layer). */
        fun layerFragment(oes: Boolean) = (if (oes) "#extension GL_OES_EGL_image_external : require\n" else "") + """
precision mediump float;
uniform ${if (oes) "samplerExternalOES" else "sampler2D"} uSrc;
uniform sampler2D uDst;
uniform float uAlpha;
uniform float uMode;
varying vec2 vTex;
varying vec2 vScreen;

vec3 softLight(vec3 d, vec3 s) {
    vec3 dd = mix(sqrt(d), ((16.0 * d - 12.0) * d + 4.0) * d, step(d, vec3(0.25)));
    vec3 lo = d - (1.0 - 2.0 * s) * d * (1.0 - d);
    vec3 hi = d + (2.0 * s - 1.0) * (dd - d);
    return mix(hi, lo, step(s, vec3(0.5)));
}

vec3 blendOf(vec3 d, vec3 s) {
    if (uMode < 0.5) return s;                                   // normal
    if (uMode < 1.5) return d * s;                               // multiply
    if (uMode < 2.5) return s + d - s * d;                       // screen
    if (uMode < 3.5) return mix(1.0 - 2.0 * (1.0 - s) * (1.0 - d), 2.0 * s * d, step(d, vec3(0.5))); // overlay
    if (uMode < 4.5) return softLight(d, s);                     // soft light
    if (uMode < 5.5) return min(d + s, vec3(1.0));               // add
    if (uMode < 6.5) return min(d, s);                           // darken
    if (uMode < 7.5) return max(d, s);                           // lighten
    return abs(d - s);                                           // difference
}

void main() {
    vec4 s = texture2D(uSrc, vTex) * uAlpha;                     // premultiplied
    vec3 d = texture2D(uDst, vScreen).rgb;
    vec3 sc = s.a > 0.0 ? s.rgb / s.a : vec3(0.0);
    gl_FragColor = vec4(mix(d, blendOf(d, sc), s.a), 1.0);
}"""

        const val ADJUST_FRAGMENT = """
precision mediump float;
uniform sampler2D uDst;
uniform mat3 uInv;
uniform mat3 uColour;
uniform vec3 uOffset;
varying vec2 vTex;
varying vec2 vScreen;
void main() {
    vec2 uv = (uInv * vec3(vScreen, 1.0)).xy;
    vec3 c = vec3(0.0);
    if (uv.x >= 0.0 && uv.x <= 1.0 && uv.y >= 0.0 && uv.y <= 1.0) c = texture2D(uDst, uv).rgb;
    gl_FragColor = vec4(clamp(uColour * c + uOffset, 0.0, 1.0), 1.0);
}"""

        fun program(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "link failed: " + GLES20.glGetProgramInfoLog(p) }
            return p
        }

        private fun shader(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] == GLES20.GL_TRUE) { "shader failed: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }

        fun setLinearClamp(target: Int) {
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        fun floatBuffer(n: Int): FloatBuffer =
            ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}

/** A text layer's bitmap, uploaded once. */
private class TextTexture(bitmap: Bitmap) {
    val texId: Int
    val width = bitmap.width
    val height = bitmap.height

    init {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        Gl.setLinearClamp(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0) // premultiplied, like the blend shader expects
        bitmap.recycle()
    }

    fun release() = GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
}

// ---------------------------------------------------------------------------------------------
// Decoding
// ---------------------------------------------------------------------------------------------

/**
 * Decodes one clip, in order, into a GPU texture, handing over the frame due at each export
 * moment. It holds at most one decoded frame back, so it only ever draws the frame that's
 * actually needed (a 60 fps clip in a 30 fps export draws every other frame, not all of them).
 */
private class ClipDecoder(context: Context, uri: Uri, private val startUs: Long, private val endUs: Long) {
    val texId: Int
    val texMatrix = FloatArray(16)
    val displayW: Int
    val displayH: Int

    private val extractor = MediaExtractor()
    private val codec: MediaCodec
    private val surfaceTexture: SurfaceTexture
    private val surface: Surface
    private val thread = HandlerThread("endslate-frames").apply { start() }
    private val lock = Object()
    private var frameArrived = false
    private var inputDone = false
    private var outputDone = false
    private var haveFrame = false

    private class Out(val index: Int, val us: Long)
    private var pending: Out? = null

    init {
        extractor.setDataSource(context, uri, null)
        val track = (0 until extractor.trackCount).first {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        val fw = format.getInteger(MediaFormat.KEY_WIDTH)
        val fh = format.getInteger(MediaFormat.KEY_HEIGHT)
        val sideways = rotation % 180 != 0
        displayW = if (sideways) fh else fw
        displayH = if (sideways) fw else fh

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        Gl.setLinearClamp(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        surfaceTexture = SurfaceTexture(texId)
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(lock) { frameArrived = true; lock.notifyAll() }
        }, Handler(thread.looper))
        surface = Surface(surfaceTexture)

        // The decoder turns the picture upright itself when told the rotation (and the
        // texture matrix then includes it).
        codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(format, surface, null, 0)
        codec.start()
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
    }

    /**
     * Make the texture show the frame due at [targetUs] (source time). Returns false if there
     * is no frame at all yet. Frames a little after the target are kept for later.
     */
    fun advanceTo(targetUs: Long, halfFrameUs: Long): Boolean {
        val due = targetUs + halfFrameUs
        while (true) {
            val p = pending ?: nextOutput()?.also { pending = it } ?: break
            if (p.us > due) break                     // not yet: keep showing the current frame
            val next = nextOutput()
            if (next != null && next.us <= due) {    // a later frame is also due: skip this one
                codec.releaseOutputBuffer(p.index, false)
                pending = next
                continue
            }
            show(p)
            pending = next
            break
        }
        return haveFrame
    }

    private fun show(o: Out) {
        synchronized(lock) { frameArrived = false }
        codec.releaseOutputBuffer(o.index, true)
        synchronized(lock) {
            val until = SystemClock.uptimeMillis() + 1000
            while (!frameArrived) {
                val left = until - SystemClock.uptimeMillis()
                if (left <= 0) error("a decoded frame never arrived")
                lock.wait(left)
            }
        }
        surfaceTexture.updateTexImage()
        surfaceTexture.getTransformMatrix(texMatrix)
        haveFrame = true
    }

    /** The next decoded frame (skipping the run-up from the keyframe before the start), or null at the end. */
    private fun nextOutput(): Out? {
        if (outputDone) return null
        val info = MediaCodec.BufferInfo()
        val giveUp = SystemClock.uptimeMillis() + 5000
        while (true) {
            feed()
            val i = codec.dequeueOutputBuffer(info, 5_000)
            if (i >= 0) {
                val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0 && info.presentationTimeUs >= startUs - 1_000 && !end) return Out(i, info.presentationTimeUs)
                codec.releaseOutputBuffer(i, false)
                if (end) { outputDone = true; return null }
            } else if (SystemClock.uptimeMillis() > giveUp) {
                error("the video decoder stopped responding")
            }
        }
    }

    private fun feed() {
        while (!inputDone) {
            val i = codec.dequeueInputBuffer(0)
            if (i < 0) return
            val buf = codec.getInputBuffer(i)!!
            val n = extractor.readSampleData(buf, 0)
            // nothing more needed past the end of the clip (plus a margin for reordered frames)
            if (n < 0 || extractor.sampleTime > endUs + 500_000) {
                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0)
                extractor.advance()
            }
        }
    }

    fun release() {
        runCatching { pending?.let { codec.releaseOutputBuffer(it.index, false) } }
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { extractor.release() }
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        thread.quitSafely()
        GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
    }
}
