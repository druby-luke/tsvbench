package org.tsv.bench;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ContentResolver;
import android.content.pm.PackageInfo;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.webkit.WebView;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The conditions a run happened under (the "env" block, written at run start and end), so two
 * runs, e.g. on two units or two Android releases, can be checked for equal conditions before
 * their numbers are compared. Everything here is readable by a normal app on API 27 and newer.
 */
final class Env {
    private Env() {}

    private static String glRenderer, glVersion;

    static JSONObject snapshot(Activity a) {
        JSONObject o = new JSONObject();
        try {
            o.put("time_ms", System.currentTimeMillis());
            o.put("uptime_s", SystemClock.elapsedRealtime() / 1000);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("kernel", System.getProperty("os.version"));
            try {
                o.put("app_version", a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName);
            } catch (Exception ignored) {
            }
            o.put("fingerprint", Build.FINGERPRINT);
            o.put("abis", String.join(",", Build.SUPPORTED_ABIS));
            PackageInfo wv = WebView.getCurrentWebViewPackage();
            if (wv != null) {
                o.put("webview_package", wv.packageName);
                o.put("webview_version", wv.versionName);
            }
            gl();
            o.put("gl_renderer", glRenderer);
            o.put("gl_version", glVersion);
            ContentResolver cr = a.getContentResolver();
            o.put("window_animation_scale", Settings.Global.getFloat(cr, Settings.Global.WINDOW_ANIMATION_SCALE, 1f));
            o.put("transition_animation_scale", Settings.Global.getFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f));
            o.put("animator_duration_scale", Settings.Global.getFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 1f));
            o.put("brightness", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1));
            o.put("brightness_auto", Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == 1);
            Display d = Compat.display(a);
            if (d != null) {
                DisplayMetrics m = new DisplayMetrics();
                d.getRealMetrics(m);
                o.put("display", m.widthPixels + "x" + m.heightPixels);
                o.put("refresh_hz", Math.round(d.getRefreshRate() * 100) / 100.0);
            }
            o.put("density_dpi", a.getResources().getDisplayMetrics().densityDpi);
            ActivityManager am = a.getSystemService(ActivityManager.class);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            o.put("mem_avail_mb", mi.availMem >> 20);
            o.put("mem_total_mb", mi.totalMem >> 20);
            o.put("low_memory", mi.lowMemory);
            o.put("thermal_status", Compat.thermalStatus(a.getSystemService(PowerManager.class)));
        } catch (JSONException ignored) {
        }
        return o;
    }

    /** GL_RENDERER / GL_VERSION from a throwaway 1x1 pbuffer context, once per process. */
    private static void gl() {
        if (glRenderer != null) return;
        EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (dpy == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(dpy, null, 0, null, 0)) return;
        EGLConfig[] cfg = new EGLConfig[1];
        int[] n = new int[1];
        int[] attrs = {EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE,
                EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE};
        if (EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) && n[0] > 0) {
            EGLContext ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            EGLSurface s = EGL14.eglCreatePbufferSurface(dpy, cfg[0],
                    new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
            if (ctx != EGL14.EGL_NO_CONTEXT && s != EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(dpy, s, s, ctx)) {
                glRenderer = GLES20.glGetString(GLES20.GL_RENDERER);
                glVersion = GLES20.glGetString(GLES20.GL_VERSION);
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            }
            if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, s);
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
        }
        // no eglTerminate: the display is shared with the rest of the process (HWUI)
    }
}
