package app.clearview.core

import kotlin.math.abs
import kotlin.math.ln

/** Picks a [Look] from the actual tones and colours in a few sampled frames. */
object AutoEnhance {
    /** @param pixels ARGB pixels taken from across the clip. */
    fun analyse(pixels: IntArray): Look {
        if (pixels.isEmpty()) return Look()
        val hist = IntArray(256)
        var chroma = 0.0
        var r = 0.0; var g = 0.0; var b = 0.0; var neutrals = 0
        for (p in pixels) {
            val pr = p shr 16 and 255; val pg = p shr 8 and 255; val pb = p and 255
            val luma = (pr * 54 + pg * 183 + pb * 19) shr 8
            hist[luma]++
            val spread = maxOf(pr, pg, pb) - minOf(pr, pg, pb)
            chroma += spread
            // Judge the white balance from near-grey midtones only, so a green lawn is not "corrected".
            if (spread < 40 && luma in 50..230) { r += pr; g += pg; b += pb; neutrals++ }
        }
        val low = percentile(hist, pixels.size, .01) / 255f
        val mid = percentile(hist, pixels.size, .50) / 255f
        val high = percentile(hist, pixels.size, .99) / 255f
        val range = high - low
        chroma /= pixels.size * 255.0

        // Move the median part of the way towards mid-grey; full correction would flatten night scenes.
        val exposure = (ln(.42f / mid.coerceAtLeast(.05f)) * .35f).coerceIn(-.2f, .4f)
        val contrast = ((.88f - range) * .8f).coerceIn(0f, .4f)
        val vibrance = ((.24 - chroma) * 2).toFloat().coerceIn(0f, .4f)
        var warmth = 0f; var tint = 0f
        if (neutrals > pixels.size / 20) {
            r /= neutrals; g /= neutrals; b /= neutrals
            warmth = (-(r - b) / 255 * 2.0).toFloat().coerceIn(-.25f, .25f)
            tint = ((g - (r + b) / 2) / 255 * 2.0).toFloat().coerceIn(-.2f, .2f)
        }
        return Look(
            exposure = snap(exposure), contrast = snap(contrast),
            shadows = snap(((.28f - mid) * 1.2f).coerceIn(0f, .35f)),
            highlights = if (high > .98f && mid > .5f) -.2f else 0f,
            vibrance = snap(vibrance), warmth = snap(warmth), tint = snap(tint),
            clarity = .12f, sharpness = .2f,
            denoise = if (mid < .2f) .4f else .1f,
        )
    }

    private fun snap(v: Float) = if (abs(v) < .03f) 0f else v

    private fun percentile(hist: IntArray, total: Int, q: Double): Int {
        var seen = 0
        for (i in hist.indices) { seen += hist[i]; if (seen >= total * q) return i }
        return 255
    }
}
