package app.clearview.gl

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import app.clearview.core.Look
import kotlin.math.max

/** The adjustments being shown. Effects read it for every frame, so the preview follows the sliders. */
class LiveLook(@Volatile var look: Look = Look(), @Volatile var bypass: Boolean = false) {
    val current get() = if (bypass) Look() else look
}

@OptIn(UnstableApi::class)
private abstract class SimpleProgram(fragment: String) : BaseGlShaderProgram(false, 1) {
    protected val shader = Shader(fragment)
    protected var width = 0
    protected var height = 0

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
        width = inputWidth; height = inputHeight
        return Size(inputWidth, inputHeight)
    }

    override fun release() { super.release(); shader.release() }
}

/** Edge-preserving noise reduction. Goes before the AI so that it does not mistake noise for detail. */
@OptIn(UnstableApi::class)
class DenoiseEffect(private val live: LiveLook) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): BaseGlShaderProgram =
        object : SimpleProgram("""
            uniform sampler2D uTex;
            uniform float uStrength;
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy), last = textureSize(uTex, 0) - 1;
                vec3 c = texelFetch(uTex, p, 0).rgb;
                if (uStrength <= 0.0) { oColor = vec4(c, 1.0); return; }
                const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
                float l = dot(c, LUMA);
                // Colour noise is blotchier and less missed than fine brightness detail, so filter it harder.
                float kl = 1.0 / (2.0 * pow(0.01 + 0.07 * uStrength, 2.0));
                float kc = 1.0 / (2.0 * pow(0.02 + 0.12 * uStrength, 2.0));
                float sumL = 0.0, wL = 0.0, wC = 0.0; vec3 sumC = vec3(0.0);
                for (int y = -2; y <= 2; y++) for (int x = -2; x <= 2; x++) {
                    vec3 s = texelFetch(uTex, clamp(p + ivec2(x, y), ivec2(0), last), 0).rgb;
                    float sl = dot(s, LUMA), space = exp(-float(x * x + y * y) / 4.5);
                    float a = space * exp(-(sl - l) * (sl - l) * kl);
                    vec3 d = s - c;
                    float b = space * exp(-dot(d, d) * kc);
                    sumL += sl * a; wL += a;
                    sumC += (s - sl) * b; wC += b;
                }
                oColor = vec4(sumC / wC + sumL / wL, 1.0);
            }""") {
            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) =
                shader.use().texture("uTex", inputTexId, 0).set("uStrength", live.current.denoise).draw()
        }
}

/** Colour, tone, sharpness and finishing. Always the last effect; [onFrame] hears about each finished frame. */
@OptIn(UnstableApi::class)
class GradeEffect(private val live: LiveLook, private val onFrame: ((Long) -> Unit)? = null) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): BaseGlShaderProgram =
        object : SimpleProgram(GRADE) {
            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                val l = live.current
                shader.use().texture("uTex", inputTexId, 0)
                    .set("uStep", max(1f, minOf(width, height) / 1080f))
                    .set("uExposure", l.exposure).set("uContrast", l.contrast)
                    .set("uHighlights", l.highlights).set("uShadows", l.shadows)
                    .set("uSaturation", l.saturation).set("uVibrance", l.vibrance)
                    .set("uWarmth", l.warmth).set("uTint", l.tint)
                    .set("uClarity", l.clarity).set("uSharpness", l.sharpness)
                    .set("uVignette", l.vignette).set("uGrain", l.grain)
                    .set("uSeed", (presentationTimeUs / 1000 % 9973).toFloat())
                    .draw()
                onFrame?.invoke(presentationTimeUs)
            }
        }

    private companion object {
        const val GRADE = """
            uniform sampler2D uTex;
            uniform float uStep, uExposure, uContrast, uHighlights, uShadows, uSaturation, uVibrance;
            uniform float uWarmth, uTint, uClarity, uSharpness, uVignette, uGrain, uSeed;
            const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);

            float hash(vec2 p) {
                vec3 q = fract(vec3(p.xyx) * 0.1031);
                q += dot(q, q.yzx + 33.33);
                return fract((q.x + q.y) * q.z);
            }

            void main() {
                vec2 size = vec2(textureSize(uTex, 0));
                vec2 px = uStep / size;
                vec3 c = texture(uTex, vUv).rgb;

                // Contrast-adaptive sharpening: eases off near strong edges, so no halos.
                if (uSharpness > 0.0) {
                    vec3 n = texture(uTex, vUv + vec2(0.0, px.y)).rgb, s = texture(uTex, vUv - vec2(0.0, px.y)).rgb;
                    vec3 e = texture(uTex, vUv + vec2(px.x, 0.0)).rgb, w = texture(uTex, vUv - vec2(px.x, 0.0)).rgb;
                    vec3 lo = min(c, min(min(n, s), min(e, w))), hi = max(c, max(max(n, s), max(e, w)));
                    vec3 amount = sqrt(clamp(min(lo, 1.0 - hi) / max(hi, 0.001), 0.0, 1.0)) * -0.2 * uSharpness;
                    c = clamp(((n + s + e + w) * amount + c) / (1.0 + 4.0 * amount), 0.0, 1.0);
                }

                // Clarity: local contrast against a wide blur, strongest in the midtones.
                if (uClarity != 0.0) {
                    float blur = 0.0;
                    vec2 r = min(size.x, size.y) / size;
                    for (int i = 0; i < 16; i++) {
                        float a = float(i) * 2.39996;
                        blur += dot(texture(uTex, vUv + vec2(cos(a), sin(a)) * r * 0.035 * sqrt((float(i) + 0.5) / 16.0)).rgb, LUMA);
                    }
                    float l = dot(c, LUMA), mid = 1.0 - pow(abs(2.0 * l - 1.0), 2.0);
                    c = clamp(c + (l - blur / 16.0) * uClarity * 0.7 * mid, 0.0, 1.0);
                }

                // Exposure as a curve through black and white, so nothing clips.
                float k = exp2(uExposure * 1.4);
                c = c * k / (1.0 + c * (k - 1.0));

                float l = max(dot(c, LUMA), 0.0001), inv = 1.0 - l;
                c *= (l + 1.5 * uShadows * l * inv * inv * inv + 1.5 * uHighlights * l * l * l * inv) / l;
                c = clamp(c, 0.0, 1.0);

                c = uContrast >= 0.0 ? mix(c, c * c * (3.0 - 2.0 * c), uContrast) : mix(c, 0.5 + (c - 0.5) * 0.5, -uContrast);

                c *= vec3(1.0 + 0.15 * uWarmth, 1.0 - 0.1 * uTint, 1.0 - 0.15 * uWarmth);
                c = clamp(c, 0.0, 1.0);

                // Vibrance mostly lifts muted colours and leaves already vivid ones and skin alone.
                l = dot(c, LUMA);
                float vivid = max(c.r, max(c.g, c.b)) - min(c.r, min(c.g, c.b));
                c = mix(vec3(l), c, max(0.0, 1.0 + uSaturation + uVibrance * (1.0 - vivid) * (1.0 - vivid)));

                vec2 d = vUv - 0.5;
                c *= 1.0 - uVignette * smoothstep(0.15, 0.6, dot(d, d) * 1.4) * 0.9;

                vec2 cell = floor(gl_FragCoord.xy / uStep);
                l = clamp(dot(c, LUMA), 0.0, 1.0);
                c += (hash(cell + uSeed) - 0.5) * uGrain * 0.16 * (1.0 - 0.6 * l);
                // Half a step of dither hides banding in skies when written as 8-bit.
                c += (hash(gl_FragCoord.xy + 17.0) - 0.5) / 255.0;
                oColor = vec4(clamp(c, 0.0, 1.0), 1.0);
            }"""
    }
}
