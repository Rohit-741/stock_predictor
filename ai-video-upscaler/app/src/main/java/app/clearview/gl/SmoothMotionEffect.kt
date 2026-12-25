package app.clearview.gl

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import app.clearview.ai.TfModel
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.abs

/** Media3 effect that multiplies the frame rate by drawing AI in-between frames. */
@OptIn(UnstableApi::class)
class SmoothMotionEffect(private val multiplier: Int, private val control: Control) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        if (useHdr) throw VideoFrameProcessingException("HDR must be tone-mapped before frame interpolation")
        return SmoothMotionProgram(context, multiplier, control)
    }
}

/**
 * RIFE estimates, at low resolution, where every pixel of the in-between frame comes from in the previous and
 * the next frame. The full-resolution frames are then bent along that motion on the GPU, so no sharpness is lost.
 */
@OptIn(UnstableApi::class)
private class SmoothMotionProgram(
    private val context: Context,
    private val multiplier: Int,
    private val control: Control,
) : GlShaderProgram {
    private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var errorListener = GlShaderProgram.ErrorListener { }
    private var errorExecutor = Executor { it.run() }

    private val pool = FramePool(multiplier)
    private val resampler = Resampler()
    private val bend = Shader("""
        uniform sampler2D uPrev;
        uniform sampler2D uNext;
        uniform sampler2D uMotion;   // two RGB texels per cell: (next.xy, prev.x) (prev.y, mask, error)
        uniform int uTranspose;

        void cell(ivec2 p, out vec4 flow, out float mask) {
            p = clamp(p, ivec2(0), ivec2($WIDTH, $HEIGHT) - 1);
            vec3 a = texelFetch(uMotion, ivec2(p.x * 2, p.y), 0).rgb;
            vec3 b = texelFetch(uMotion, ivec2(p.x * 2 + 1, p.y), 0).rgb;
            flow = vec4(a.xy, a.z, b.x);
            mask = b.y;
        }

        vec2 toUv(vec2 f) {
            f /= vec2($WIDTH.0, $HEIGHT.0);
            if (uTranspose == 1) f = f.yx;
            return vec2(f.x, -f.y);
        }

        void main() {
            vec2 top = vec2(vUv.x, 1.0 - vUv.y);
            vec2 p = (uTranspose == 1 ? top.yx : top) * vec2($WIDTH.0, $HEIGHT.0) - 0.5;
            ivec2 i = ivec2(floor(p));
            vec2 f = fract(p);
            vec4 fa, fb, fc, fd; float ma, mb, mc, md;
            cell(i, fa, ma); cell(i + ivec2(1, 0), fb, mb);
            cell(i + ivec2(0, 1), fc, mc); cell(i + ivec2(1, 1), fd, md);
            vec4 flow = mix(mix(fa, fb, f.x), mix(fc, fd, f.x), f.y);
            float mask = mix(mix(ma, mb, f.x), mix(mc, md, f.x), f.y);
            vec3 prev = texture(uPrev, vUv + toUv(flow.zw)).rgb;
            vec3 next = texture(uNext, vUv + toUv(flow.xy)).rgb;
            oColor = vec4(mix(next, prev, mask), 1.0);
        }""")

    private val small = Canvas(WIDTH, HEIGHT)
    private val motion = FloatTexture(WIDTH * 2, HEIGHT)
    private var model: TfModel? = null
    private val pixels = ByteArray(WIDTH * HEIGHT * 4)
    private var previousSmall = FloatArray(WIDTH * HEIGHT * 3)
    private var currentSmall = FloatArray(WIDTH * HEIGHT * 3)

    private var previous: Canvas? = null
    private var previousTimeUs = C.TIME_UNSET

    override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
        this.inputListener = inputListener
        if (pool.isIdle) inputListener.onReadyToAcceptInputFrame()
    }

    override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) { this.outputListener = outputListener }

    override fun setErrorListener(executor: Executor, errorListener: GlShaderProgram.ErrorListener) {
        errorExecutor = executor
        this.errorListener = errorListener
    }

    override fun queueInputFrame(glObjectsProvider: GlObjectsProvider, inputTexture: GlTextureInfo, presentationTimeUs: Long) {
        try {
            process(glObjectsProvider, inputTexture, presentationTimeUs)
        } catch (e: Exception) {
            errorExecutor.execute { errorListener.onError(VideoFrameProcessingException.from(e)) }
        }
    }

    private fun process(gl: GlObjectsProvider, input: GlTextureInfo, timeUs: Long) {
        val w = input.width
        val h = input.height
        val transpose = h > w // the network is landscape, so portrait video goes through on its side
        pool.ensureSize(gl, w, h)
        if (previous?.width != w || previous?.height != h) {
            previous?.release()
            previous = Canvas(w, h)
            previousTimeUs = C.TIME_UNSET
        }
        val started = SystemClock.elapsedRealtime()

        currentSmall = previousSmall.also { previousSmall = currentSmall }
        small.target()
        // The network wants rows top first. Transposed, its rows are the video's columns, so flip along those.
        resampler.draw(input.texId, WIDTH, HEIGHT, flip = true, transpose = transpose)
        small.read(pixels)
        var o = 0
        for (p in 0 until WIDTH * HEIGHT) for (c in 0..2) currentSmall[o++] = (pixels[p * 4 + c].toInt() and 255) / 255f

        val outputs = ArrayList<Pair<GlTextureInfo, Long>>(multiplier)
        val gap = timeUs - previousTimeUs
        if (previousTimeUs != C.TIME_UNSET && gap in 1..MAX_GAP_US && !control.cancelled) {
            val moving = isMoving()
            for (i in 1 until multiplier) {
                val t = i.toFloat() / multiplier
                val out = pool.take()
                if (moving && !isCut(t)) {
                    target(out)
                    bend.use().texture("uPrev", previous!!.texture, 0).texture("uNext", input.texId, 1)
                        .texture("uMotion", motion.id, 2).set("uTranspose", if (transpose) 1 else 0).draw()
                } else {
                    target(out)
                    resampler.draw(if (t < .5f || !moving) previous!!.texture else input.texId, w, h, flip = false)
                }
                outputs += out to previousTimeUs + gap * i / multiplier
            }
            control.aiMillis += SystemClock.elapsedRealtime() - started
        }
        previous!!.target()
        resampler.draw(input.texId, w, h, flip = false)
        val out = pool.take()
        target(out)
        resampler.draw(input.texId, w, h, flip = false)
        outputs += out to timeUs
        previousTimeUs = timeUs

        inputListener.onInputFrameProcessed(input)
        outputs.forEach { (texture, time) -> outputListener.onOutputFrameAvailable(texture, time) }
    }

    private fun target(t: GlTextureInfo) {
        android.opengl.GLES30.glBindFramebuffer(android.opengl.GLES30.GL_FRAMEBUFFER, t.fboId)
        android.opengl.GLES30.glViewport(0, 0, t.width, t.height)
    }

    private fun isMoving(): Boolean {
        var i = 0
        while (i < currentSmall.size) {
            if (abs(currentSmall[i] - previousSmall[i]) > .012f) return true
            i++
        }
        return false
    }

    /** Runs the network for time [t]. True if the two frames cannot be matched up, i.e. the scene changed. */
    private fun isCut(t: Float): Boolean {
        val m = model ?: TfModel(context, "motion", tryGpu = false).also { model = it }
        m.inputs[0].asFloatBuffer().put(previousSmall)
        m.inputs[1].asFloatBuffer().put(currentSmall)
        m.inputs[2].asFloatBuffer().put(t)
        m.run()
        val out = m.output.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        var error = 0f
        for (i in 0 until WIDTH * HEIGHT) error += out.get(i * 6 + 5)
        if (error / (WIDTH * HEIGHT) > CUT_ERROR) return true
        motion.upload(m.output)
        return false
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        if (!pool.giveBack(outputTexture)) return
        // One input makes several outputs, so wait until there is room for all of them.
        if (pool.isIdle) inputListener.onReadyToAcceptInputFrame()
    }

    override fun signalEndOfCurrentInputStream() {
        previousTimeUs = C.TIME_UNSET
        outputListener.onCurrentOutputStreamEnded()
    }

    override fun flush() {
        previousTimeUs = C.TIME_UNSET
        pool.reclaimAll()
        inputListener.onFlush()
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun release() {
        model?.close()
        pool.release()
        previous?.release()
        small.release()
        motion.release()
        resampler.release()
        bend.release()
    }

    private companion object {
        const val WIDTH = 512
        const val HEIGHT = 288
        /** Longer pauses are deliberate (slideshows, dropped frames) and not worth inventing motion for. */
        const val MAX_GAP_US = 200_000L
        const val CUT_ERROR = .06f
    }
}
