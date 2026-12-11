package org.tsv.bench;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Display;
import android.view.FrameMetrics;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.WebView;
import android.webkit.WebViewRenderProcess;
import android.window.OnBackInvokedDispatcher;

/**
 * Version guards, so TsvBench also runs on old Android releases (down to 8.1, API 27) for
 * cross-version comparisons on the same hardware. Every call into an API newer than 27 lives
 * in a nested class that is only loaded on a release that has it.
 */
final class Compat {
    private Compat() {}

    static final int SDK = Build.VERSION.SDK_INT;

    /** MediaCodecInfo.isHardwareAccelerated (API 29). */
    static boolean codecHardware(android.media.MediaCodecInfo ci) { return Api29.hw(ci); }

    /** PowerManager thermal status (0 none .. 6 shutdown), -1 before API 29. */
    static int thermalStatus(PowerManager pm) {
        return SDK >= 29 && pm != null ? Api29.thermal(pm) : -1;
    }

    static Display display(Activity a) {
        return SDK >= 30 ? Api30.display(a) : a.getWindowManager().getDefaultDisplay();
    }

    /** Pads v by the system bars plus the given extra (px), and consumes the insets. */
    static void padSystemBars(View v, int l, int t, int r, int b) {
        v.setOnApplyWindowInsetsListener((view, insets) -> {
            if (SDK >= 30) return Api30.pad(view, insets, l, t, r, b);
            view.setPadding(insets.getSystemWindowInsetLeft() + l, insets.getSystemWindowInsetTop() + t,
                    insets.getSystemWindowInsetRight() + r, insets.getSystemWindowInsetBottom() + b);
            return insets.consumeSystemWindowInsets();
        });
    }

    /** Hides status and navigation bars; a swipe shows them for a moment. */
    @SuppressWarnings("deprecation")
    static void hideSystemBars(Window w) {
        if (SDK >= 30) {
            Api30.hideBars(w);
            return;
        }
        w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    /** Back gesture handler on 33+; older releases use Activity.onBackPressed(). */
    static void onBack(Activity a, Runnable r) {
        if (SDK >= 33) Api33.onBack(a, r);
    }

    static float animatorDurationScale(Activity a) {
        if (SDK >= 33) return Api33.durationScale();
        return Settings.Global.getFloat(a.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
    }

    /** FrameMetrics.DEADLINE (31+), or -1 when the release does not report it. */
    static long deadline(FrameMetrics fm) {
        return SDK >= 31 ? Api31.deadline(fm) : -1;
    }

    /** FrameMetrics.FRAME_TIMELINE_VSYNC_ID (31+), or -1. */
    static long timelineId(FrameMetrics fm) {
        return SDK >= 31 ? Api31.timelineId(fm) : -1;
    }

    interface JankSink { void on(long vsyncId, int type); }

    interface JankHandle {
        void flush();
        void removeAfter(long vsyncId);
    }

    /**
     * SurfaceFlinger's per-frame jank classification for this window (API 36+: AttachedSurfaceControl
     * .registerOnJankDataListener). Returns null where the release or the window does not offer it. Delivery is
     * batched; call flush() before reading. Bits of `type` (JANK_*): see jankBits().
     */
    static JankHandle jankListen(Window w, android.os.Handler h, JankSink sink) {
        if (SDK < 36) return null;
        try {
            return Api36.listen(w, h, sink);
        } catch (Throwable t) {
            return null;
        }
    }

    /** {JANK_NONE, JANK_APPLICATION, JANK_COMPOSER, JANK_OTHER} (API 36+; else zeros). */
    static int[] jankBits() { return SDK >= 36 ? Api36.bits() : new int[4]; }

    /** FrameMetrics.GPU_DURATION (31+), or -1 when the release does not report it. */
    static long gpuDuration(FrameMetrics fm) {
        return SDK >= 31 ? Api31.gpu(fm) : -1;
    }

    /**
     * Terminates the WebView renderer process through the first WebView that has a handle.
     * Returns "terminated", "terminate_refused", "terminate_failed", "unsupported" (before 29),
     * or null when no WebView had a handle.
     */
    static String terminateWebRenderer(WebView[] webs) {
        return SDK >= 29 ? Api29.terminate(webs) : "unsupported";
    }

    private static final class Api29 {
        static int thermal(PowerManager pm) { return pm.getCurrentThermalStatus(); }

        static boolean hw(android.media.MediaCodecInfo ci) { return ci.isHardwareAccelerated(); }

        static String terminate(WebView[] webs) {
            WebViewRenderProcess rp = null;
            for (WebView w : webs) {
                if (w == null) continue;
                try {
                    rp = w.getWebViewRenderProcess();
                } catch (RuntimeException ignored) {
                }
                if (rp != null) break;
            }
            if (rp == null) return null;
            try {
                return rp.terminate() ? "terminated" : "terminate_refused";
            } catch (RuntimeException e) {
                return "terminate_failed";
            }
        }
    }

    private static final class Api30 {
        static Display display(Activity a) { return a.getDisplay(); }

        static WindowInsets pad(View v, WindowInsets insets, int l, int t, int r, int b) {
            android.graphics.Insets s = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(s.left + l, s.top + t, s.right + r, s.bottom + b);
            return WindowInsets.CONSUMED;
        }

        static void hideBars(Window w) {
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    private static final class Api31 {
        static long deadline(FrameMetrics fm) { return fm.getMetric(FrameMetrics.DEADLINE); }

        static long gpu(FrameMetrics fm) { return fm.getMetric(FrameMetrics.GPU_DURATION); }

        static long timelineId(FrameMetrics fm) { return fm.getMetric(FrameMetrics.FRAME_TIMELINE_VSYNC_ID); }
    }

    private static final class Api36 {
        static int[] bits() {
            return new int[]{android.view.SurfaceControl.JankData.JANK_NONE, android.view.SurfaceControl.JankData.JANK_APPLICATION,
                    android.view.SurfaceControl.JankData.JANK_COMPOSER, android.view.SurfaceControl.JankData.JANK_OTHER};
        }

        static JankHandle listen(Window w, android.os.Handler h, JankSink sink) {
            android.view.AttachedSurfaceControl asc = w.getRootSurfaceControl();
            if (asc == null) return null;
            final android.view.SurfaceControl.OnJankDataListenerRegistration reg = asc.registerOnJankDataListener(h::post,
                    list -> {
                        for (android.view.SurfaceControl.JankData d : list) sink.on(d.getVsyncId(), d.getJankType());
                    });
            return new JankHandle() {
                @Override public void flush() { reg.flush(); }
                @Override public void removeAfter(long id) { reg.removeAfter(id); }
            };
        }
    }

    private static final class Api33 {
        static void onBack(Activity a, Runnable r) {
            a.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, r::run);
        }

        static float durationScale() { return ValueAnimator.getDurationScale(); }
    }
}
