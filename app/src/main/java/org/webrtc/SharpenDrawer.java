package org.webrtc;

import android.opengl.GLES20;

import java.util.HashMap;
import java.util.Map;

/**
 * Video drawer with FSR 1 RCAS sharpening, debanding and brightness/contrast/saturation.
 *
 * Two passes, because sampling the decoder's external OES (YUV) texture is expensive on Mali
 * GPUs: pass 1 copies the OES frame once into an RGBA framebuffer texture; pass 2 runs the
 * 5-tap RCAS shader on that regular 2D texture straight to the screen. The surface has the
 * stream size (hardware scaler), so this runs at stream resolution. With every effect off the
 * frame is drawn directly (identical to the default drawer).
 *
 * Java + package {@code org.webrtc} because {@link GlGenericDrawer} is package-private.
 */
public class SharpenDrawer implements RendererCommon.GlDrawer {

    /**
     * AMD FidelityFX FSR 1 RCAS (robust contrast-adaptive sharpening), the sharpening half of FSR:
     * per-channel negative lobe limited so the result never leaves the local min/max (no halos),
     * plus FSR's noise term that backs off on isolated pixels (compression noise / blocks).
     * The lobe is computed on luma instead of per channel (FSR's per-channel version was too
     * heavy for the Mali-G52 at 1080p60). Strength 0..1 maps to FSR's 2..0 stops (1 = maximum).
     */
    private static final String CAS_FRAGMENT =
        "uniform vec2 texelSize;\n"
            + "uniform float con;\n"     // FSR RCAS sharpness exp2(-stops) from the CPU; 0 = off
            + "uniform float dbThr;\n"   // deband threshold (0 = off)
            + "uniform float dbRange;\n" // deband sample distance in texels
            + "uniform vec3 adj;\n"      // brightness, contrast, saturation (1 = neutral)
            + "float luma2(vec3 c) { return c.b * 0.5 + (c.r * 0.5 + c.g); }\n"
            // Interleaved gradient noise: cheap per-pixel random in [0,1).
            + "highp float ign(highp vec2 p) { return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715)))); }\n"
            + "void main() {\n"
            + "  vec3 e = sample(tc).rgb;\n"
            + "  vec3 c = e;\n"
            + "  if (con > 0.0 || dbThr > 0.0) {\n"
            // The 4 direct neighbours: RCAS ring, and also the cheap flatness test for deband.
            + "    vec3 b = sample(tc + vec2(0.0, -texelSize.y)).rgb;\n"
            + "    vec3 d = sample(tc + vec2(-texelSize.x, 0.0)).rgb;\n"
            + "    vec3 f = sample(tc + vec2(texelSize.x, 0.0)).rgb;\n"
            + "    vec3 h = sample(tc + vec2(0.0, texelSize.y)).rgb;\n"
            + "    float bL = luma2(b); float dL = luma2(d); float eL = luma2(e);\n"
            + "    float fL = luma2(f); float hL = luma2(h);\n"
            + "    float mn = min(min(bL, dL), min(fL, hL));\n"
            + "    float mx = max(max(bL, dL), max(fL, hL));\n"
            + "    if (con > 0.0) {\n"
            // Noise detection: back off on isolated pixels (compression noise).
            + "      float nz = clamp(abs(0.25 * (bL + dL + fL + hL) - eL) / max(max(mx, eL) - min(mn, eL), 0.0001), 0.0, 1.0);\n"
            + "      nz = -0.5 * nz + 1.0;\n"
            // Lobe limited so the output stays inside the ring's min/max (luma2 spans 0..2).
            + "      float hitMin = mn / max(4.0 * mx, 0.0001);\n"
            + "      float hitMax = (2.0 - mx) / min(4.0 * mn - 8.0, -0.0001);\n"
            + "      float lobe = max(-0.1875, min(max(-hitMin, hitMax), 0.0)) * con * nz;\n"
            + "      c = (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);\n"
            + "    }\n"
            // Deband, only where the 1-pixel ring is already flat (skies, shadows, fog): 2 more taps
            // on a diagonal at a fixed distance, the diagonal alternating in a checkerboard so that
            // neighbouring pixels average both directions. Each tap is half a texel off, so bilinear
            // filtering averages 4 pixels for free. Detailed areas cost nothing extra.
            + "    if (dbThr > 0.0 && max(mx, eL) - min(mn, eL) < 2.0 * dbThr) {\n"
            + "      vec2 o = (dbRange + 0.5) * texelSize;\n"
            + "      if (fract(0.5 * (floor(gl_FragCoord.x) + floor(gl_FragCoord.y))) > 0.25) o.y = -o.y;\n"
            + "      vec3 s1 = sample(tc + o).rgb;\n"
            + "      vec3 s2 = sample(tc - o).rgb;\n"
            + "      vec3 dv = max(abs(s1 - e), abs(s2 - e));\n"
            + "      if (max(dv.r, max(dv.g, dv.b)) < dbThr)\n"
            + "        c = 0.3 * (s1 + s2) + 0.1 * (b + d + f + h) + (ign(gl_FragCoord.xy) - 0.5) / 255.0;\n"
            + "    }\n"
            + "  }\n"
            // Picture adjustments (CSS-like): brightness multiplies, contrast around mid-grey,
            // saturation around Rec.709 luma.
            + "  c = (c * adj.x - 0.5) * adj.y + 0.5;\n"
            + "  c = mix(vec3(dot(c, vec3(0.2126, 0.7152, 0.0722))), c, adj.z);\n"
            + "  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);\n"
            + "}\n";

    private static final float[] IDENTITY = {
        1, 0, 0, 0,
        0, 1, 0, 0,
        0, 0, 1, 0,
        0, 0, 0, 1,
    };

    private final GlRectDrawer plain = new GlRectDrawer();
    private final CasCallbacks callbacks = new CasCallbacks();
    private final GlGenericDrawer cas = new GlGenericDrawer(CAS_FRAGMENT, callbacks);
    private GlTextureFrameBuffer fbo;

    /** 0 = off, 1 = maximum. Safe to change from any thread. */
    public void setStrength(float strength) {
        callbacks.strength = Math.max(0f, Math.min(1f, strength));
    }

    public float getStrength() {
        return callbacks.strength;
    }

    /** Deband: 0 = off, 1 = light, 2 = strong. */
    public void setDeband(int level) {
        callbacks.deband = Math.max(0, Math.min(2, level));
    }

    /** Brightness, contrast and saturation multipliers (1 = unchanged). */
    public void setAdjustments(float brightness, float contrast, float saturation) {
        callbacks.brightness = brightness;
        callbacks.contrast = contrast;
        callbacks.saturation = saturation;
    }

    private boolean active() {
        return callbacks.strength > 0f || callbacks.deband > 0
            || callbacks.brightness != 1f || callbacks.contrast != 1f || callbacks.saturation != 1f;
    }

    /** Second pass: RCAS from the RGBA copy to the screen. */
    private void drawEnhanced(int texture, int frameWidth, int frameHeight,
                              int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        cas.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
    }

    @Override
    public void drawOes(int oesTextureId, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (!active()) {
            plain.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
            return;
        }
        int texture = copyToFramebuffer(frameWidth, frameHeight, () ->
            plain.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, 0, 0, frameWidth, frameHeight));
        drawEnhanced(texture, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
    }

    @Override
    public void drawRgb(int textureId, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (!active()) {
            plain.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        } else {
            cas.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        }
    }

    @Override
    public void drawYuv(int[] yuvTextures, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (!active()) {
            plain.drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
            return;
        }
        int texture = copyToFramebuffer(frameWidth, frameHeight, () ->
            plain.drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, 0, 0, frameWidth, frameHeight));
        drawEnhanced(texture, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
    }

    private int copyToFramebuffer(int width, int height, Runnable draw) {
        if (fbo == null) fbo = new GlTextureFrameBuffer(GLES20.GL_RGBA);
        fbo.setSize(width, height);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo.getFrameBufferId());
        draw.run();
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return fbo.getTextureId();
    }

    @Override
    public void release() {
        plain.release();
        cas.release();
        if (fbo != null) {
            fbo.release();
            fbo = null;
        }
    }

    private static final class CasCallbacks implements GlGenericDrawer.ShaderCallbacks {
        volatile float strength = 0f;
        volatile int deband = 0;
        volatile float brightness = 1f;
        volatile float contrast = 1f;
        volatile float saturation = 1f;
        private final Map<GlShader, int[]> locations = new HashMap<>();

        @Override
        public void onNewShader(GlShader shader) {
            locations.put(shader, new int[] {
                shader.getUniformLocation("texelSize"),
                shader.getUniformLocation("con"),
                shader.getUniformLocation("dbThr"),
                shader.getUniformLocation("dbRange"),
                shader.getUniformLocation("adj"),
            });
        }

        @Override
        public void onPrepareShader(GlShader shader, float[] texMatrix, int frameWidth, int frameHeight,
                                    int viewportWidth, int viewportHeight) {
            int[] loc = locations.get(shader);
            if (loc == null) return;
            GLES20.glUniform2f(loc[0], 1f / Math.max(1, frameWidth), 1f / Math.max(1, frameHeight));
            float s = strength;
            GLES20.glUniform1f(loc[1], s > 0f ? (float) Math.pow(2.0, -(1.0 - s) * 2.0) : 0f);
            int db = deband;
            GLES20.glUniform1f(loc[2], db == 0 ? 0f : (db == 1 ? 3f : 6f) / 255f);
            GLES20.glUniform1f(loc[3], db == 2 ? 6f : 3f);
            GLES20.glUniform3f(loc[4], brightness, contrast, saturation);
        }
    }
}
