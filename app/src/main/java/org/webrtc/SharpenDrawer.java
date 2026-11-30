package org.webrtc;

import android.opengl.GLES20;

import java.util.HashMap;
import java.util.Map;

/**
 * Video drawer with contrast-adaptive sharpening (AMD CAS-style, 5 taps) applied while the
 * decoded frame is drawn: no extra render pass or copy. Written in Java and placed in
 * {@code org.webrtc} because {@link GlGenericDrawer} is package-private.
 *
 * GlGenericDrawer rewrites every {@code sample(} into the right texture lookup (OES/RGB) or a
 * YUV conversion, so the shader is written against {@code sample()}.
 */
public class SharpenDrawer extends GlGenericDrawer {

    private static final String FRAGMENT =
        "uniform vec2 texelSize;\n"
            + "uniform float sharpness;\n"
            + "void main() {\n"
            + "  vec4 center = sample(tc);\n"
            + "  if (sharpness <= 0.0) {\n"
            + "    gl_FragColor = center;\n"
            + "    return;\n"
            + "  }\n"
            + "  vec3 c = center.rgb;\n"
            + "  vec3 n = sample(tc + vec2(0.0, -texelSize.y)).rgb;\n"
            + "  vec3 s = sample(tc + vec2(0.0, texelSize.y)).rgb;\n"
            + "  vec3 w = sample(tc + vec2(-texelSize.x, 0.0)).rgb;\n"
            + "  vec3 e = sample(tc + vec2(texelSize.x, 0.0)).rgb;\n"
            + "  vec3 mn = min(c, min(min(n, s), min(w, e)));\n"
            + "  vec3 mx = max(c, max(max(n, s), max(w, e)));\n"
            + "  vec3 amp = clamp(min(mn, 1.0 - mx) / max(mx, vec3(0.0001)), 0.0, 1.0);\n"
            + "  amp = sqrt(amp);\n"
            + "  float peak = -1.0 / mix(8.0, 5.0, sharpness);\n"
            + "  vec3 wgt = amp * peak;\n"
            + "  vec3 outc = (c + (n + s + w + e) * wgt) / (1.0 + 4.0 * wgt);\n"
            + "  gl_FragColor = vec4(clamp(outc, 0.0, 1.0), center.a);\n"
            + "}\n";

    private final Callbacks callbacks;

    public SharpenDrawer() {
        this(new Callbacks());
    }

    private SharpenDrawer(Callbacks callbacks) {
        super(FRAGMENT, callbacks);
        this.callbacks = callbacks;
    }

    /** 0 = off, 1 = maximum. Safe to change from any thread. */
    public void setStrength(float strength) {
        callbacks.strength = Math.max(0f, Math.min(1f, strength));
    }

    public float getStrength() {
        return callbacks.strength;
    }

    private static final class Callbacks implements GlGenericDrawer.ShaderCallbacks {
        volatile float strength = 0f;
        private final Map<GlShader, int[]> locations = new HashMap<>();

        @Override
        public void onNewShader(GlShader shader) {
            locations.put(shader, new int[] {
                shader.getUniformLocation("texelSize"),
                shader.getUniformLocation("sharpness"),
            });
        }

        @Override
        public void onPrepareShader(GlShader shader, float[] texMatrix, int frameWidth, int frameHeight,
                                    int viewportWidth, int viewportHeight) {
            int[] loc = locations.get(shader);
            if (loc == null) return;
            GLES20.glUniform2f(loc[0], 1f / Math.max(1, frameWidth), 1f / Math.max(1, frameHeight));
            GLES20.glUniform1f(loc[1], strength);
        }
    }
}
