package app.clearview.core

import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/** Which neural network does the upscaling. */
enum class Engine(val label: String, val description: String) {
    OFF("Off", "No AI. Resizes with a standard filter and applies your colour settings. Quickest."),
    FAST("Fast", "Sharpens true detail from clean footage. Best for good 720p and 1080p video."),
    DETAIL("Detail", "Rebuilds texture and removes compression artefacts. Best for old or low-quality video. Very slow."),
    ANIMATION("Animation", "Tuned for anime and cartoons. About twice as quick as Detail."),
}

enum class Target(val label: String, val longSide: Int, val shortSide: Int) {
    SOURCE("Original", 0, 0),
    FULL_HD("1080p", 1920, 1080),
    QUAD_HD("1440p", 2560, 1440),
    UHD_4K("4K", 3840, 2160),
}

/** Adjustments run from -1..1 (0 = untouched), or 0..1 for the one-directional ones. */
data class Look(
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val highlights: Float = 0f,
    val shadows: Float = 0f,
    val saturation: Float = 0f,
    val vibrance: Float = 0f,
    val warmth: Float = 0f,
    val tint: Float = 0f,
    val clarity: Float = 0f,
    val sharpness: Float = 0f,
    val denoise: Float = 0f,
    val vignette: Float = 0f,
    val grain: Float = 0f,
)

enum class Preset(val label: String, val look: Look) {
    ORIGINAL("Original", Look()),
    VIVID("Vivid", Look(contrast = .2f, saturation = .12f, vibrance = .4f, clarity = .2f, sharpness = .25f)),
    CINEMATIC("Cinematic", Look(contrast = .22f, highlights = -.25f, shadows = .1f, saturation = -.12f, warmth = .12f, vignette = .3f, grain = .2f)),
    LOW_LIGHT("Low light", Look(exposure = .25f, shadows = .45f, contrast = .08f, vibrance = .2f, denoise = .6f)),
    OLD_VIDEO("Old video", Look(contrast = .15f, vibrance = .25f, clarity = .15f, sharpness = .35f, denoise = .5f)),
    BLACK_WHITE("Mono", Look(contrast = .2f, saturation = -1f, clarity = .2f)),
}

data class Dimensions(val width: Int, val height: Int) {
    override fun toString() = "$width × $height"
}

/** [work] is the size fed to the network, [scale] what the network multiplies it by, [output] the final size. */
data class UpscalePlan(val work: Dimensions, val scale: Int, val output: Dimensions, val modelAsset: String?)

object Planner {
    /** Largest even size that has the source's aspect ratio and fits the target box. Never shrinks. */
    fun outputSize(width: Int, height: Int, target: Target): Dimensions {
        val long = maxOf(width, height)
        val short = min(width, height)
        val ratio = if (target == Target.SOURCE) 1.0
        else min(target.longSide.toDouble() / long, target.shortSide.toDouble() / short).coerceAtLeast(1.0)
        return Dimensions(even(width * ratio), even(height * ratio))
    }

    fun plan(width: Int, height: Int, target: Target, engine: Engine, maxTexture: Int = 8192): UpscalePlan {
        val out = outputSize(width, height, target)
        val ratio = out.width.toDouble() / width
        val source = Dimensions(width, height)
        return when (engine) {
            Engine.OFF -> UpscalePlan(source, 1, out, null)
            // The fast networks add nothing without enlargement.
            Engine.FAST -> if (ratio < 1.05) UpscalePlan(source, 1, out, null) else {
                val scale = ceil(ratio - 0.05).toInt().coerceIn(2, 4)
                UpscalePlan(limit(source, scale, maxTexture), scale, out, "fast_x$scale")
            }
            // These always enlarge 4x, so larger sources are first reduced to a quarter of the output.
            Engine.DETAIL, Engine.ANIMATION -> {
                val shrink = min(1.0, ratio / 4)
                val work = Dimensions((width * shrink).roundToInt(), (height * shrink).roundToInt())
                val asset = if (engine == Engine.DETAIL) "detail_x4" else "animation_x4"
                UpscalePlan(limit(work, 4, maxTexture), 4, out, asset)
            }
        }
    }

    /** Sensible default: rebuild small sources, sharpen large ones. */
    fun recommendedEngine(width: Int, height: Int) = if (min(width, height) < 700) Engine.DETAIL else Engine.FAST

    /** Bits per second for a visually clean HEVC encode; H.264 needs about 1.6x as much. */
    fun bitrate(size: Dimensions, fps: Float, hevc: Boolean): Int {
        val rate = fps.coerceIn(24f, 120f)
        // Doubling the frame rate needs far less than double the bits, as neighbours are similar.
        val fpsFactor = Math.pow(rate / 30.0, 0.6)
        val base = size.width.toLong() * size.height * 4.0 * fpsFactor
        return (base * if (hevc) 1.0 else 1.6).toLong().coerceIn(2_000_000, 100_000_000).toInt()
    }

    private fun limit(d: Dimensions, scale: Int, max: Int): Dimensions {
        val k = min(1.0, max.toDouble() / (maxOf(d.width, d.height) * scale))
        return if (k == 1.0) d else Dimensions((d.width * k).toInt(), (d.height * k).toInt())
    }

    private fun even(v: Double) = ((v / 2).roundToInt() * 2).coerceAtLeast(2)
}

object Tiling {
    /**
     * Start positions of the tiles covering [length], each [tile] long with [overlap] pixels of context on
     * every inner side. A length shorter than a tile gives one tile, padded by the caller.
     */
    fun starts(length: Int, tile: Int, overlap: Int): IntArray {
        if (length <= tile) return intArrayOf(0)
        val step = tile - 2 * overlap
        val count = ceil((length - 2 * overlap).toDouble() / step).toInt()
        return IntArray(count) { ((length - tile).toLong() * it / (count - 1)).toInt() }
    }

    /** Boundaries between neighbouring tiles: halfway through each overlap. Size is starts.size + 1. */
    fun cuts(starts: IntArray, length: Int, tile: Int) = IntArray(starts.size + 1) {
        when (it) {
            0 -> 0
            starts.size -> length
            else -> (starts[it] + starts[it - 1] + tile) / 2
        }
    }
}
