package org.tsv.bench;

import android.graphics.Color;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;

/**
 * Not a smoothness scene: offscreen OpenGL ES 2 microbenchmarks, so a driver or kernel change can be seen without the
 * 60 fps ceiling and without the UI stack. A private EGL context renders into framebuffer objects (no vsync, no
 * SurfaceFlinger). After the warm-up four steps run, each a fifth of the duration, split in 3 rounds (the median counts;
 * `spread_pct` is the largest relative distance of a round from the median):
 *   draws    many tiny draws with a uniform change each (CPU/driver overhead)     -> kdraws/s
 *   fill     full-target quads with blending in a 512x512 target                  -> Mpixel/s
 *   upload   glTexSubImage2D of 256x256 RGBA                                      -> MB/s
 *   fbo      switching between two framebuffer objects with a tiny draw each      -> kswitches/s
 */
public class GlBenchSceneActivity extends SceneActivity {
    private static final int ROUNDS = 3;
    private TextView text;
    private final JSONObject out = new JSONObject();
    private volatile String failure;

    @Override
    protected View createContent() {
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        text.setGravity(Gravity.CENTER);
        text.setText("glbench");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return durationMs + 30000L; }

    @Override
    protected void onMeasureStart() {
        final long slice = Math.max(1500L, durationMs / 4L) / ROUNDS;
        new Thread(() -> {
            EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            EGLContext ctx = EGL14.EGL_NO_CONTEXT;
            EGLSurface surf = EGL14.EGL_NO_SURFACE;
            try {
                int[] v = new int[2];
                if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new IllegalStateException("eglInitialize");
                EGLConfig[] cfg = new EGLConfig[1];
                int[] n = new int[1];
                EGL14.eglChooseConfig(dpy, new int[]{EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, cfg, 0, 1, n, 0);
                if (n[0] == 0) throw new IllegalStateException("no EGL config");
                ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
                        new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
                surf = EGL14.eglCreatePbufferSurface(dpy, cfg[0],
                        new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
                if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw new IllegalStateException("eglMakeCurrent");
                out.put("gl_renderer", GLES20.glGetString(GLES20.GL_RENDERER));
                out.put("slice_ms", slice * ROUNDS);
                run(slice);
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                try {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                    if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                } catch (Throwable ignored) { }
                main.post(this::endMeasureNow);
            }
        }, "TsvBench-glbench").start();
    }

    private void show(String s) { main.post(() -> text.setText("glbench: " + s)); }

    private interface Round { double run(long ms); }

    /** Median of ROUNDS rounds; also stores the spread. */
    private void step(String key, long slice, Round r) throws JSONException {
        show(key);
        double[] v = new double[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) v[i] = r.run(slice);
        double[] s = v.clone();
        Arrays.sort(s);
        double med = s[ROUNDS / 2], spread = 0;
        for (double x : v) spread = Math.max(spread, med > 0 ? Math.abs(x - med) / med * 100 : 0);
        JSONObject o = new JSONObject();
        Stats.put(o, "value", med);
        Stats.put(o, "spread_pct", spread);
        out.put(key, o);
    }

    private static int program() {
        int vs = shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p; uniform vec4 o; void main(){ gl_Position = vec4(p * o.zw + o.xy, 0.0, 1.0); }");
        int fs = shader(GLES20.GL_FRAGMENT_SHADER, "precision mediump float; uniform vec4 c; uniform sampler2D t; varying vec2 u; void main(){ gl_FragColor = c; }".replace("varying vec2 u; ", ""));
        int pr = GLES20.glCreateProgram();
        GLES20.glAttachShader(pr, vs);
        GLES20.glAttachShader(pr, fs);
        GLES20.glBindAttribLocation(pr, 0, "p");
        GLES20.glLinkProgram(pr);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(pr, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("link: " + GLES20.glGetProgramInfoLog(pr));
        return pr;
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static int[] target(int size) {
        int[] t = new int[1], f = new int[1];
        GLES20.glGenTextures(1, t, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, size, size, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glGenFramebuffers(1, f, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0);
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE)
            throw new IllegalStateException("framebuffer incomplete");
        return new int[]{f[0], t[0]};
    }

    private void run(long slice) throws JSONException {
        final int pr = program();
        GLES20.glUseProgram(pr);
        final int uo = GLES20.glGetUniformLocation(pr, "o"), uc = GLES20.glGetUniformLocation(pr, "c");
        FloatBuffer quad = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
        final int[] a = target(512), b = target(64);
        final int tex = a[1];
        // the upload source texture
        final int[] ut = new int[1];
        GLES20.glGenTextures(1, ut, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ut[0]);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 256, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        final ByteBuffer pix = ByteBuffer.allocateDirect(256 * 256 * 4);
        for (int i = 0; i < pix.capacity(); i++) pix.put(i, (byte) (i * 31));

        step("draws_kps", slice, ms -> {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, b[0]);
            GLES20.glViewport(0, 0, 64, 64);
            GLES20.glDisable(GLES20.GL_BLEND);
            long end = System.nanoTime() + ms * 1_000_000L, t0 = System.nanoTime(), n = 0;
            while (System.nanoTime() < end) {
                for (int i = 0; i < 500; i++) {
                    GLES20.glUniform4f(uo, (i % 20) / 10f - 1f, (i % 17) / 9f - 1f, 0.02f, 0.02f);
                    GLES20.glUniform4f(uc, (i & 7) / 8f, 0.5f, 0.25f, 1f);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                }
                GLES20.glFinish();
                n += 500;
            }
            return n / ((System.nanoTime() - t0) / 1e9) / 1000.0;
        });
        step("fill_mpix_s", slice, ms -> {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, a[0]);
            GLES20.glViewport(0, 0, 512, 512);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glUniform4f(uo, 0f, 0f, 1f, 1f);
            GLES20.glUniform4f(uc, 0.3f, 0.6f, 0.9f, 0.5f);
            long end = System.nanoTime() + ms * 1_000_000L, t0 = System.nanoTime(), n = 0;
            while (System.nanoTime() < end) {
                for (int i = 0; i < 20; i++) GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                GLES20.glFinish();
                n += 20;
            }
            GLES20.glDisable(GLES20.GL_BLEND);
            return n * 512.0 * 512.0 / 1e6 / ((System.nanoTime() - t0) / 1e9);
        });
        step("upload_mb_s", slice, ms -> {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ut[0]);
            long end = System.nanoTime() + ms * 1_000_000L, t0 = System.nanoTime(), n = 0;
            while (System.nanoTime() < end) {
                for (int i = 0; i < 32; i++)
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 256, 256, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pix);
                GLES20.glFinish();
                n += 32;
            }
            return n * 256.0 * 256.0 * 4 / 1048576.0 / ((System.nanoTime() - t0) / 1e9);
        });
        step("fbo_switch_kps", slice, ms -> {
            GLES20.glViewport(0, 0, 64, 64);
            GLES20.glUniform4f(uo, 0f, 0f, 0.05f, 0.05f);
            GLES20.glUniform4f(uc, 1f, 0f, 0f, 1f);
            long end = System.nanoTime() + ms * 1_000_000L, t0 = System.nanoTime(), n = 0;
            while (System.nanoTime() < end) {
                for (int i = 0; i < 100; i++) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, b[0]);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, a[0]);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                }
                GLES20.glFinish();
                n += 200;
            }
            return n / ((System.nanoTime() - t0) / 1e9) / 1000.0;
        });
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "glbench");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) { }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }
}
