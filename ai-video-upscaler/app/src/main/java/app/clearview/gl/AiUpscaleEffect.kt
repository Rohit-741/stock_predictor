package app.clearview.gl

import android.content.Context
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import app.clearview.ai.TfModel
import app.clearview.core.Engine
import app.clearview.core.Planner
import app.clearview.core.Target
import app.clearview.core.Tiling
import app.clearview.core.UpscalePlan
import kotlin.math.abs
import kotlin.math.min

/** Media3 effect that enlarges each frame with a super-resolution network, one tile at a time. */
@OptIn(UnstableApi::class)
class AiUpscaleEffect(
    private val engine: Engine,
    private val target: Target,
    private val control: Control,
    private val tryGpu: Boolean = true,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): BaseGlShaderProgram {
        if (useHdr) throw VideoFrameProcessingException("HDR must be tone-mapped before AI upscaling")
        return AiUpscaleProgram(context, engine, target, control, tryGpu)
    }
}

@OptIn(UnstableApi::class)
private class AiUpscaleProgram(
    private val context: Context,
    private val engine: Engine,
    private val target: Target,
    private val control: Control,
    private val tryGpu: Boolean,
) : BaseGlShaderProgram(false, 1) {

    private class Tile(val x: Int, val y: Int, val left: Int, val top: Int, val right: Int, val bottom: Int) {
        /** Pixels the current contents of the enlarged frame were computed from. */
        var seen: ByteArray? = null
    }

    private lateinit var plan: UpscalePlan
    private val resampler = Resampler()
    private val paste = Shader("""
        uniform sampler2D uTile;
        uniform ivec2 uOrigin;
        void main() { oColor = vec4(clamp(texelFetch(uTile, ivec2(gl_FragCoord.xy) - uOrigin, 0).rgb, 0.0, 1.0), 1.0); }
        """)

    private var model: TfModel? = null
    private var work: Canvas? = null
    private var enlarged: Canvas? = null
    private var tileTexture: FloatTexture? = null
    private var tiles = emptyList<Tile>()
    private var frame = ByteArray(0)
    private val floats = FloatArray(TILE * TILE * 3)
    private var firstRun = true

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        plan = Planner.plan(inputWidth, inputHeight, target, engine, maxTextureSize())
        val asset = plan.modelAsset
        if (asset != null) preservingTarget {
            releaseBuffers()
            val m = try { TfModel(context, asset, tryGpu) } catch (e: Exception) { throw VideoFrameProcessingException(e) }
            model = m
            control.usingGpu = m.onGpu
            firstRun = true
            work = Canvas(plan.work.width, plan.work.height)
            enlarged = Canvas(plan.work.width * plan.scale, plan.work.height * plan.scale)
            tileTexture = FloatTexture(TILE * plan.scale, TILE * plan.scale)
            frame = ByteArray(plan.work.width * plan.work.height * 4)
            // Deeper networks look further around each pixel, so their tiles need more shared context.
            val overlap = if (engine == Engine.FAST) 8 else 16
            val xs = Tiling.starts(plan.work.width, TILE, overlap)
            val ys = Tiling.starts(plan.work.height, TILE, overlap)
            val cx = Tiling.cuts(xs, plan.work.width, TILE)
            val cy = Tiling.cuts(ys, plan.work.height, TILE)
            tiles = ys.indices.flatMap { j -> xs.indices.map { i -> Tile(xs[i], ys[j], cx[i], cy[j], cx[i + 1], cy[j + 1]) } }
        }
        return Size(plan.output.width, plan.output.height)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
        val network = model
        if (network == null) {
            resampler.draw(inputTexId, plan.output.width, plan.output.height, flip = false)
            return
        }
        val started = SystemClock.elapsedRealtime()
        val work = work!!
        val enlarged = enlarged!!
        val texture = tileTexture!!
        preservingTarget {
            work.target()
            resampler.draw(inputTexId, work.width, work.height, flip = true)
            work.read(frame)
            for (tile in tiles) {
                if (control.cancelled) break
                if (isUnchanged(tile)) continue
                loadTile(tile, network)
                try {
                    if (firstRun) network.runChecked() else network.run()
                } catch (e: Exception) {
                    throw VideoFrameProcessingException(e)
                }
                firstRun = false
                texture.upload(network.output)
                val s = plan.scale
                enlarged.target()
                android.opengl.GLES30.glViewport(tile.left * s, tile.top * s, (tile.right - tile.left) * s, (tile.bottom - tile.top) * s)
                paste.use().texture("uTile", texture.id, 0).set("uOrigin", tile.x * s, tile.y * s).draw()
            }
        }
        control.usingGpu = network.onGpu
        resampler.draw(enlarged.texture, plan.output.width, plan.output.height, flip = true)
        val took = SystemClock.elapsedRealtime() - started
        control.aiMillis += took
        control.restIfHot(took)
    }

    /**
     * True if this part of the picture still matches what was last enlarged, in which case that result stays.
     * Saves a lot on static shots and screen recordings, and stops still backgrounds from shimmering.
     */
    private fun isUnchanged(t: Tile): Boolean {
        val w = plan.work.width; val h = plan.work.height
        val cols = min(TILE, w - t.x); val rows = min(TILE, h - t.y)
        val seen = t.seen ?: ByteArray(cols * rows * 4).also { t.seen = it; copyTile(t, it, cols, rows); return false }
        for (y in 0 until rows) {
            var a = ((t.y + y) * w + t.x) * 4
            var b = y * cols * 4
            for (x in 0 until cols * 4) {
                if (abs((frame[a++].toInt() and 255) - (seen[b++].toInt() and 255)) > STILL_TOLERANCE) {
                    copyTile(t, seen, cols, rows)
                    return false
                }
            }
        }
        return true
    }

    private fun copyTile(t: Tile, into: ByteArray, cols: Int, rows: Int) {
        for (y in 0 until rows) System.arraycopy(frame, ((t.y + y) * plan.work.width + t.x) * 4, into, y * cols * 4, cols * 4)
    }

    private fun loadTile(t: Tile, network: TfModel) {
        val w = plan.work.width; val h = plan.work.height
        var o = 0
        for (y in 0 until TILE) {
            val row = min(t.y + y, h - 1) * w
            for (x in 0 until TILE) {
                val p = (row + min(t.x + x, w - 1)) * 4
                floats[o++] = UNIT[frame[p].toInt() and 255]
                floats[o++] = UNIT[frame[p + 1].toInt() and 255]
                floats[o++] = UNIT[frame[p + 2].toInt() and 255]
            }
        }
        network.inputs[0].asFloatBuffer().put(floats)
    }

    override fun flush() {
        super.flush()
        tiles.forEach { it.seen = null }
    }

    private fun releaseBuffers() {
        model?.close(); model = null
        work?.release(); work = null
        enlarged?.release(); enlarged = null
        tileTexture?.release(); tileTexture = null
    }

    override fun release() {
        super.release()
        releaseBuffers()
        resampler.release()
        paste.release()
    }

    private companion object {
        /** Input size the networks were converted for; see tools/convert_models.py. */
        const val TILE = 288
        const val STILL_TOLERANCE = 2
        val UNIT = FloatArray(256) { it / 255f }
    }
}
