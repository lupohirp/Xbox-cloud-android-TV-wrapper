package org.webrtc;

import android.opengl.GLES20;

import java.util.HashMap;
import java.util.Map;

/**
 * Video drawer with contrast-adaptive sharpening (AMD CAS-style).
 *
 * Two passes, because sampling the decoder's external OES (YUV) texture is expensive on Mali
 * GPUs: pass 1 copies the OES frame once into an RGBA framebuffer texture; pass 2 runs the
 * 5-tap CAS shader on that regular 2D texture straight to the screen. With strength 0 the
 * frame is drawn directly (identical to the default drawer).
 *
 * Java + package {@code org.webrtc} because {@link GlGenericDrawer} is package-private.
 */
public class SharpenDrawer implements RendererCommon.GlDrawer {

    private static final String CAS_FRAGMENT =
        "uniform vec2 texelSize;\n"
            + "uniform float sharpness;\n"
            + "void main() {\n"
            + "  vec4 center = sample(tc);\n"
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
            + "  gl_FragColor = vec4(clamp(outc, 0.0, 1.0), 1.0);\n"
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

    @Override
    public void drawOes(int oesTextureId, float[] texMatrix, int frameWidth, int frameHeight,
                        int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (callbacks.strength <= 0f) {
            plain.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
            return;
        }
        int texture = copyToFramebuffer(frameWidth, frameHeight, () ->
            plain.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, 0, 0, frameWidth, frameHeight));
        cas.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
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
        cas.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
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
