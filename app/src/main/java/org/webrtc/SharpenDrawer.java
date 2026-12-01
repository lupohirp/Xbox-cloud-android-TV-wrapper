package org.webrtc;

import android.opengl.GLES20;

import java.util.HashMap;
import java.util.Map;

/**
 * Video drawer with FSR 1 RCAS sharpening (and an EASU/GSR-style upscaler below screen size).
 *
 * Two passes, because sampling the decoder's external OES (YUV) texture is expensive on Mali
 * GPUs: pass 1 copies the OES frame once into an RGBA framebuffer texture; pass 2 runs the
 * 5-tap RCAS shader on that regular 2D texture straight to the screen (or, when the frame is
 * smaller than the screen, an FSR/GSR-style edge-directed upscaler). With strength 0 the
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

    /**
     * Edge-directed upscaler in the style of FSR 1 EASU / Snapdragon GSR (single pass, 12 taps):
     * flat areas are bilinear, edges are rebuilt with a Lanczos-like kernel whose taps are
     * de-weighted when they differ from the local mean, so edges stay crisp instead of blurry.
     * Works on luma (green) and adds the luma delta to the bilinear colour. Coordinates come
     * from gl_FragCoord in highp because the mediump `tc` varying is too coarse for texel math.
     */
    private static final String UPSCALE_FRAGMENT =
        "uniform highp vec4 srcSize;\n" // xy = source size, zw = 1/size
            + "uniform highp vec4 view;\n" // xy = viewport origin, zw = source/viewport scale
            + "uniform float edgeSharpness;\n"
            + "float fetchG(highp vec2 texel) { return sample((texel + 0.5) * srcSize.zw).g; }\n"
            + "float lanczos(float x) { float a = x - 4.0; float b = x * a - a; a *= a; return b * a; }\n"
            + "vec2 tapW(highp vec2 d, float c, float stdv) {\n"
            + "  float x = dot(d, d) * 0.5 + clamp(abs(c) * stdv, 0.0, 1.0);\n"
            + "  float w = lanczos(x);\n"
            + "  return vec2(w, w * c);\n"
            + "}\n"
            + "void main() {\n"
            + "  highp vec2 p = (gl_FragCoord.xy - view.xy) * view.zw - 0.5;\n"
            + "  highp vec2 ip = floor(p);\n"
            + "  highp vec2 f = p - ip;\n"
            // Bilinear base from `tc`: it must be used, or the compiler drops the vertex
            // shader's tex_mat uniform and GlGenericDrawer throws "Could not locate uniform".
            + "  vec3 color = sample(tc).rgb;\n"
            + "  float a = fetchG(ip);\n"
            + "  float b = fetchG(ip + vec2(1.0, 0.0));\n"
            + "  float c = fetchG(ip + vec2(0.0, 1.0));\n"
            + "  float d = fetchG(ip + vec2(1.0, 1.0));\n"
            + "  float mx = max(max(a, b), max(c, d));\n"
            + "  float mn = min(min(a, b), min(c, d));\n"
            + "  if (mx - mn > 8.0 / 255.0) {\n"
            + "    float n0 = fetchG(ip + vec2(0.0, -1.0));\n"
            + "    float n1 = fetchG(ip + vec2(1.0, -1.0));\n"
            + "    float w0 = fetchG(ip + vec2(-1.0, 0.0));\n"
            + "    float w1 = fetchG(ip + vec2(-1.0, 1.0));\n"
            + "    float e0 = fetchG(ip + vec2(2.0, 0.0));\n"
            + "    float e1 = fetchG(ip + vec2(2.0, 1.0));\n"
            + "    float s0 = fetchG(ip + vec2(0.0, 2.0));\n"
            + "    float s1 = fetchG(ip + vec2(1.0, 2.0));\n"
            + "    float mean = (a + b + c + d) * 0.25;\n"
            + "    a -= mean; b -= mean; c -= mean; d -= mean;\n"
            + "    n0 -= mean; n1 -= mean; w0 -= mean; w1 -= mean;\n"
            + "    e0 -= mean; e1 -= mean; s0 -= mean; s1 -= mean;\n"
            + "    float sum = abs(a) + abs(b) + abs(c) + abs(d) + abs(n0) + abs(n1) + abs(w0) + abs(w1)\n"
            + "      + abs(e0) + abs(e1) + abs(s0) + abs(s1);\n"
            + "    float stdv = 2.181818 / max(sum, 0.0001);\n"
            + "    vec2 acc = tapW(vec2(0.0, 0.0) - f, a, stdv);\n"
            + "    acc += tapW(vec2(1.0, 0.0) - f, b, stdv);\n"
            + "    acc += tapW(vec2(0.0, 1.0) - f, c, stdv);\n"
            + "    acc += tapW(vec2(1.0, 1.0) - f, d, stdv);\n"
            + "    acc += tapW(vec2(0.0, -1.0) - f, n0, stdv);\n"
            + "    acc += tapW(vec2(1.0, -1.0) - f, n1, stdv);\n"
            + "    acc += tapW(vec2(-1.0, 0.0) - f, w0, stdv);\n"
            + "    acc += tapW(vec2(-1.0, 1.0) - f, w1, stdv);\n"
            + "    acc += tapW(vec2(2.0, 0.0) - f, e0, stdv);\n"
            + "    acc += tapW(vec2(2.0, 1.0) - f, e1, stdv);\n"
            + "    acc += tapW(vec2(0.0, 2.0) - f, s0, stdv);\n"
            + "    acc += tapW(vec2(1.0, 2.0) - f, s1, stdv);\n"
            + "    if (acc.x > 0.0001) {\n"
            + "      float y = clamp(edgeSharpness * acc.y / acc.x, mn - mean, mx - mean);\n"
            + "      float delta = clamp(y - (color.g - mean), -23.0 / 255.0, 23.0 / 255.0);\n"
            + "      color = clamp(color + delta, 0.0, 1.0);\n"
            + "    }\n"
            + "  }\n"
            + "  gl_FragColor = vec4(color, 1.0);\n"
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
    private final UpscaleCallbacks upCallbacks = new UpscaleCallbacks();
    private final GlGenericDrawer upscale = new GlGenericDrawer(UPSCALE_FRAGMENT, upCallbacks);
    private GlTextureFrameBuffer fbo;

    /** 0 = off, 1 = maximum. Safe to change from any thread. */
    public void setStrength(float strength) {
        callbacks.strength = Math.max(0f, Math.min(1f, strength));
        upCallbacks.strength = callbacks.strength;
    }

    /**
     * Second pass from the RGBA copy: edge-directed upscaler when the frame is meaningfully
     * smaller than the viewport (e.g. 720p stream on a 1080p surface), CAS otherwise.
     */
    private void drawEnhanced(int texture, int frameWidth, int frameHeight,
                              int viewportX, int viewportY, int viewportWidth, int viewportHeight) {
        if (viewportWidth > frameWidth * 1.1f || viewportHeight > frameHeight * 1.1f) {
            upCallbacks.viewportX = viewportX;
            upCallbacks.viewportY = viewportY;
            upscale.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        } else {
            cas.drawRgb(texture, IDENTITY, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight);
        }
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
        upscale.release();
        if (fbo != null) {
            fbo.release();
            fbo = null;
        }
    }

    private static final class UpscaleCallbacks implements GlGenericDrawer.ShaderCallbacks {
        volatile float strength = 0f;
        int viewportX, viewportY;
        private final Map<GlShader, int[]> locations = new HashMap<>();

        @Override
        public void onNewShader(GlShader shader) {
            locations.put(shader, new int[] {
                shader.getUniformLocation("srcSize"),
                shader.getUniformLocation("view"),
                shader.getUniformLocation("edgeSharpness"),
            });
        }

        @Override
        public void onPrepareShader(GlShader shader, float[] texMatrix, int frameWidth, int frameHeight,
                                    int viewportWidth, int viewportHeight) {
            int[] loc = locations.get(shader);
            if (loc == null) return;
            int fw = Math.max(1, frameWidth), fh = Math.max(1, frameHeight);
            GLES20.glUniform4f(loc[0], fw, fh, 1f / fw, 1f / fh);
            GLES20.glUniform4f(loc[1], viewportX, viewportY,
                (float) fw / Math.max(1, viewportWidth), (float) fh / Math.max(1, viewportHeight));
            // 1 = pure edge reconstruction, 2 = Snapdragon GSR default (sharper edges).
            GLES20.glUniform1f(loc[2], 1f + strength);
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
