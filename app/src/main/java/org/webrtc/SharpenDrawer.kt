package org.webrtc

import android.opengl.GLES20

/**
 * Video drawer with contrast-adaptive sharpening (AMD CAS-style, 5 taps) applied while the
 * decoded frame is drawn — no extra render pass or copy. Lives in `org.webrtc` because
 * [GlGenericDrawer] is package-private.
 *
 * GlGenericDrawer rewrites every `sample(` into the right texture lookup (OES/RGB) or a YUV
 * conversion, so the shader below is written against `sample()`.
 */
class SharpenDrawer private constructor(private val cb: Callbacks) : GlGenericDrawer(FRAGMENT, cb) {

    constructor() : this(Callbacks())

    /** 0 = off, 1 = maximum. Can be changed live from any thread. */
    var strength: Float
        get() = cb.strength
        set(value) { cb.strength = value.coerceIn(0f, 1f) }

    private class Callbacks : GlGenericDrawer.ShaderCallbacks {
        @Volatile var strength = 0f
        private val locations = HashMap<GlShader, IntArray>()

        override fun onNewShader(shader: GlShader) {
            locations[shader] = intArrayOf(
                shader.getUniformLocation("texelSize"),
                shader.getUniformLocation("sharpness"),
            )
        }

        override fun onPrepareShader(
            shader: GlShader, texMatrix: FloatArray,
            frameWidth: Int, frameHeight: Int, viewportWidth: Int, viewportHeight: Int,
        ) {
            val loc = locations[shader] ?: return
            GLES20.glUniform2f(loc[0], 1f / frameWidth.coerceAtLeast(1), 1f / frameHeight.coerceAtLeast(1))
            GLES20.glUniform1f(loc[1], strength)
        }
    }

    companion object {
        private const val FRAGMENT = """
uniform vec2 texelSize;
uniform float sharpness;
void main() {
  vec4 center = sample(tc);
  if (sharpness <= 0.0) {
    gl_FragColor = center;
    return;
  }
  vec3 c = center.rgb;
  vec3 n = sample(tc + vec2(0.0, -texelSize.y)).rgb;
  vec3 s = sample(tc + vec2(0.0, texelSize.y)).rgb;
  vec3 w = sample(tc + vec2(-texelSize.x, 0.0)).rgb;
  vec3 e = sample(tc + vec2(texelSize.x, 0.0)).rgb;
  vec3 mn = min(c, min(min(n, s), min(w, e)));
  vec3 mx = max(c, max(max(n, s), max(w, e)));
  vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(0.0001)), 0.0, 1.0);
  amp = sqrt(amp);
  float peak = -1.0 / mix(8.0, 5.0, sharpness);
  vec3 wgt = amp * peak;
  vec3 outc = (c + (n + s + w + e) * wgt) / (1.0 + 4.0 * wgt);
  gl_FragColor = vec4(clamp(outc, 0.0, 1.0), center.a);
}
"""
    }
}
