package app.clearview.gl

/**
 * High-quality resize: area averaging when shrinking, clamped Catmull-Rom when enlarging.
 *
 * GL textures from the video pipeline have y = 0 at the bottom, whereas the networks expect images top row
 * first, so frames are flipped on the way in and again on the way out.
 */
class Resampler {
    private val shader = Shader("""
        uniform sampler2D uTex;
        uniform vec2 uDst;
        uniform int uFlip;
        uniform int uTranspose;

        vec4 weights(float t) {
            float t2 = t * t, t3 = t2 * t;
            return vec4(-0.5*t3 + t2 - 0.5*t, 1.5*t3 - 2.5*t2 + 1.0, -1.5*t3 + 2.0*t2 + 0.5*t, 0.5*t3 - 0.5*t2);
        }

        void main() {
            vec2 uv = uTranspose == 1 ? vUv.yx : vUv;
            if (uFlip == 1) uv.y = 1.0 - uv.y;
            vec2 size = vec2(textureSize(uTex, 0));
            vec2 ratio = size / (uTranspose == 1 ? uDst.yx : uDst);
            if (max(ratio.x, ratio.y) >= 1.0) {
                int n = clamp(int(ceil(max(ratio.x, ratio.y) * 0.5)), 1, 8);
                vec3 sum = vec3(0.0);
                for (int y = 0; y < n; y++) for (int x = 0; x < n; x++) {
                    vec2 o = (vec2(x, y) + 0.5) / float(n) - 0.5;
                    sum += texture(uTex, uv + o * ratio / size).rgb;
                }
                oColor = vec4(sum / float(n * n), 1.0);
                return;
            }
            vec2 p = uv * size - 0.5;
            ivec2 base = ivec2(floor(p));
            ivec2 last = ivec2(size) - 1;
            vec4 wx = weights(fract(p.x)), wy = weights(fract(p.y));
            vec3 sum = vec3(0.0), lo = vec3(1.0), hi = vec3(0.0);
            for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
                vec3 c = texelFetch(uTex, clamp(base + ivec2(x, y) - 1, ivec2(0), last), 0).rgb;
                sum += c * wx[x] * wy[y];
                if ((x == 1 || x == 2) && (y == 1 || y == 2)) { lo = min(lo, c); hi = max(hi, c); }
            }
            oColor = vec4(clamp(sum, lo - 0.03, hi + 0.03), 1.0);
        }""")

    /** Draws [texture] over the current target, which is [width] x [height]. */
    fun draw(texture: Int, width: Int, height: Int, flip: Boolean, transpose: Boolean = false) =
        shader.use().texture("uTex", texture, 0).set("uDst", width.toFloat(), height.toFloat())
            .set("uFlip", if (flip) 1 else 0).set("uTranspose", if (transpose) 1 else 0).draw()

    fun release() = shader.release()
}
