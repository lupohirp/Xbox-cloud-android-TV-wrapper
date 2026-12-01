package org.webrtc;

import android.opengl.GLES20;

import java.util.HashMap;
import java.util.Map;

/**
 * Video drawer with FSR 1 RCAS sharpening.
 *
 * Two passes, because sampling the decoder's external OES (YUV) texture is expensive on Mali
 * GPUs: pass 1 copies the OES frame once into an RGBA framebuffer texture; pass 2 runs the
 * 5-tap RCAS shader on that regular 2D texture straight to the screen. The surface has the
 * stream size (hardware scaler), so this runs at stream resolution. With strength 0 the
 * frame is drawn directly (identical to the default drawer).
 *
 * Java + package {@code org.webrtc} because {@link GlGenericDrawer} is package-private.
 */
public class SharpenDrawer implements RendererCommon.GlDrawer {

    /**
     * AMD FidelityFX FSR 1 RCAS (robust contrast-adaptive sharpening), the sharpening half of FSR:
     * per-channel negative lobe limited so the result never leaves the local min/max (no halos),
     * plus FSR's noise term that backs off on isolated pixels (compression noise / blocks).
     * `sharpness` 0..1 maps to FSR's 2..0 stops (1 = maximum sharpness).
     */
    private static final String CAS_FRAGMENT =
        "uniform vec2 texelSize;\n"
            + "uniform float sharpness;\n"
            + "float luma2(vec3 c) { return c.b * 0.5 + (c.r * 0.5 + c.g); }\n"
            + "void main() {\n"
            + "  vec3 b = sample(tc + vec2(0.0, -texelSize.y)).rgb;\n"
            + "  vec3 d = sample(tc + vec2(-texelSize.x, 0.0)).rgb;\n"
            + "  vec3 e = sample(tc).rgb;\n"
            + "  vec3 f = sample(tc + vec2(texelSize.x, 0.0)).rgb;\n"
            + "  vec3 h = sample(tc + vec2(0.0, texelSize.y)).rgb;\n"
            + "  float bL = luma2(b); float dL = luma2(d); float eL = luma2(e);\n"
            + "  float fL = luma2(f); float hL = luma2(h);\n"
            + "  float range = max(max(max(bL, dL), max(eL, fL)), hL) - min(min(min(bL, dL), min(eL, fL)), hL);\n"
            + "  float nz = clamp(abs(0.25 * (bL + dL + fL + hL) - eL) / max(range, 0.0001), 0.0, 1.0);\n"
            + "  nz = -0.5 * nz + 1.0;\n"
            + "  vec3 mn4 = min(min(b, d), min(f, h));\n"
            + "  vec3 mx4 = max(max(b, d), max(f, h));\n"
            + "  vec3 hitMin = mn4 / max(4.0 * mx4, vec3(0.0001));\n"
            + "  vec3 hitMax = (1.0 - mx4) / min(4.0 * mn4 - 4.0, vec3(-0.0001));\n"
            + "  vec3 lobeRGB = max(-hitMin, hitMax);\n"
            + "  float lobe = max(-0.1875, min(max(max(lobeRGB.r, lobeRGB.g), lobeRGB.b), 0.0))\n"
            + "    * exp2(-(1.0 - sharpness) * 2.0);\n"
            + "  lobe *= nz;\n"
            + "  vec3 c = (lobe * (b + d + f + h) + e) / (4.0 * lobe + 1.0);\n"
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

    /** Second pass: RCAS from the RGBA copy to the screen. */
    private void drawEnhanced(int texture, int frameWidth, int frameHeight,
                              int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        cas.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
    }

    @Override
    public void drawOes(int oesTextureId, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (callbacks.strength <= 0f) {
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
        if (callbacks.strength <= 0f) {
            plain.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        } else {
            cas.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        }
    }

    @Override
    public void drawYuv(int[] yuvTextures, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (callbacks.strength <= 0f) {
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
