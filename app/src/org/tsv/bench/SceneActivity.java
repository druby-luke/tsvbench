package org.tsv.bench;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Base for all scenes. Timeline: content created -> sceneReady() -> warm-up (not counted)
 * -> measure for duration -> collect extras -> store result in {@link Bench} -> finish().
 * Motion is a function of time since the first frame, so every run shows the same motion.
 */
abstract class SceneActivity extends Activity implements Choreographer.FrameCallback {
    interface ExtrasCallback {
        void done(JSONObject extras);
    }

    protected final Handler main = new Handler(Looper.getMainLooper());
    protected String sceneId;
    protected int warmupMs;
    protected int durationMs;
    /** Time the scene keeps running after the measured window (not counted); the runner takes its screencaps then. */
    protected int tailMs;
    protected float periodMs = 1000f / 60f;
    protected float refreshHz = 60f;

    private final FrameCollector collector = new FrameCollector();
    private long firstFrameNs;
    private boolean ticking;
    private boolean ready;
    private boolean delivered;
    private boolean interrupted;
    private String error;

    private final Runnable watchdog = () -> {
        if (!delivered) {
            error = "watchdog timeout";
            Log.w(Bench.TAG, "scene=" + sceneId + " watchdog fired");
            if (collector.isMeasuring()) collector.stop();
            deliver(failureExtras());
        }
    };

    /** Builds the scene's content view. */
    protected abstract View createContent();

    /** Return false if the scene calls {@link #sceneReady()} itself (e.g. after a page load). */
    protected boolean readyOnCreate() { return true; }

    /** Called once per vsync with seconds since the first frame. */
    protected void onTick(float t) {}

    protected void onMeasureStart() {}

    protected void onMeasureStop() {}

    /** Extra watchdog time for scenes with a long preparation step. */
    protected long extraTimeoutMs() { return 0; }

    /**
     * True if the scene ends the measurement itself with {@link #endMeasureNow()} instead of
     * after durationMs. The watchdog then allows warm-up + extraTimeoutMs() + 30 s.
     */
    protected boolean selfTimed() { return false; }

    /** How long collectExtras() may take before the result is delivered without extras. */
    protected long extrasTimeoutMs() { return 5000; }

    /** False for scenes that don't measure smoothness: frame stats are left out of the result. */
    protected boolean frameMetrics() { return true; }

    /** Keep every frame's numbers (windowStats and frames_raw). */
    protected boolean keepRawFrames() { return false; }

    protected final FrameCollector frames() { return collector; }

    /** Extras to keep when the scene fails or times out (e.g. which step got stuck). */
    protected JSONObject failureExtras() { return new JSONObject(); }

    /** Records an error without stopping the scene (reported as the result's "error"). */
    protected final void noteError(String why) {
        if (error == null) error = why;
        Log.w(Bench.TAG, "scene=" + sceneId + " error=" + why);
    }

    /** Scene-specific numbers, added to the result under "extra". */
    protected void collectExtras(ExtrasCallback cb) { cb.done(null); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sceneId = getIntent().getStringExtra(Bench.EXTRA_SCENE);
        warmupMs = getIntent().getIntExtra(Bench.EXTRA_WARMUP_MS, 2000);
        durationMs = getIntent().getIntExtra(Bench.EXTRA_DURATION_MS, 15000);
        tailMs = getIntent().getIntExtra(Bench.EXTRA_TAIL_MS, 0);
        collector.setKeepRaw(keepRawFrames() || getIntent().getBooleanExtra(Bench.EXTRA_RAW_FRAMES, false));
        applyOrientation(this, getIntent().getStringExtra(Bench.EXTRA_ORIENTATION));
        Display d = Compat.display(this);
        if (d != null && d.getRefreshRate() > 1f) {
            refreshHz = d.getRefreshRate();
            periodMs = 1000f / refreshHz;
        }
        collector.setPeriodMs(periodMs);
        setContentView(createContent());
        if (getIntent().getBooleanExtra(Bench.EXTRA_OVERLAY, false)) addOverlay();
        collector.attach(getWindow());
        ticking = true;
        Choreographer.getInstance().postFrameCallback(this);
        // createContent() may adjust warmupMs/durationMs (e.g. the brightness scene).
        main.postDelayed(watchdog, warmupMs + (selfTimed() ? 0L : durationMs) + 30000L + extraTimeoutMs() + tailMs);
        if (readyOnCreate()) main.post(this::sceneReady);
        Compat.onBack(this, () -> fail("cancelled"));
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        fail("cancelled");   // releases before 33 (no OnBackInvokedDispatcher)
    }

    // ---- optional overlay (off by default: it is an extra view that redraws once per second)

    private TextView overlay;
    private int ovFrames, ovMissed;

    private void addOverlay() {
        overlay = new TextView(this);
        overlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        overlay.setTypeface(Typeface.MONOSPACE);
        overlay.setTextColor(0xFFFFFFFF);
        overlay.setBackgroundColor(0x99000000);
        overlay.setPadding(dp(12), dp(6), dp(12), dp(6));
        overlay.setText("warm-up");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        lp.setMargins(dp(8), dp(8), dp(8), dp(48));
        addContentView(overlay, lp);
        main.postDelayed(overlayTick, 1000);
    }

    private final Runnable overlayTick = new Runnable() {
        @Override public void run() {
            if (overlay == null || delivered) return;
            if (collector.isMeasuring()) {
                int f = collector.liveFrames(), m = collector.liveMissed();
                overlay.setText(String.format(java.util.Locale.US, "%s  %2d fps  missed %d (+%d)",
                        sceneId, f - ovFrames, m, m - ovMissed));
                ovFrames = f;
                ovMissed = m;
            }
            main.postDelayed(this, 1000);
        }
    };

    static void applyOrientation(Activity a, String o) {
        if (o == null || o.isEmpty() || "portrait".equals(o)) {
            a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        } else if ("landscape".equals(o)) {
            a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        } else {
            a.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!ticking) return;
        if (firstFrameNs == 0) firstFrameNs = frameTimeNanos;
        onTick((frameTimeNanos - firstFrameNs) / 1e9f);
        Choreographer.getInstance().postFrameCallback(this);
    }

    /** Seconds since the first frame, for code outside onTick. */
    protected float sceneSeconds() {
        return firstFrameNs == 0 ? 0f : (System.nanoTime() - firstFrameNs) / 1e9f;
    }

    protected final void sceneReady() {
        if (ready || delivered) return;
        ready = true;
        main.postDelayed(this::beginMeasure, warmupMs);
    }

    protected final void fail(String why) {
        if (delivered) return;
        error = why;
        Log.w(Bench.TAG, "scene=" + sceneId + " error=" + why);
        if (collector.isMeasuring()) collector.stop();
        deliver(failureExtras());
    }

    private final Runnable endRunnable = this::endMeasure;
    private boolean ended;

    private void beginMeasure() {
        if (delivered) return;
        collector.start();
        onMeasureStart();
        if (!selfTimed()) main.postDelayed(endRunnable, durationMs);
    }

    /** Whether the activity stopping during the measurement marks the result as interrupted. */
    protected boolean stopInterrupts() { return true; }

    /** Ends the measurement now (self-timed scenes, or a user "finish" button). */
    protected final void endMeasureNow() {
        main.removeCallbacks(endRunnable);
        if (collector.isMeasuring()) endMeasure();
    }

    private void endMeasure() {
        if (delivered || ended) return;
        ended = true;
        collector.stop();
        // The scene keeps running for tailMs (motion check), but its counters stop here: only the delivery waits.
        final long deliverAt = SystemClock.uptimeMillis() + (selfTimed() ? 0 : tailMs);
        onMeasureStop();
        final boolean[] once = {false};
        Runnable timeout = () -> {
            if (!once[0]) {
                once[0] = true;
                JSONObject e = new JSONObject();
                try { e.put("error", "extras timeout"); } catch (JSONException ignored) { }
                deliverAt(deliverAt, e);
            }
        };
        main.postDelayed(timeout, extrasTimeoutMs());
        collectExtras(extras -> main.post(() -> {
            if (once[0]) return;
            once[0] = true;
            main.removeCallbacks(timeout);
            deliverAt(deliverAt, extras);
        }));
    }

    private void deliverAt(long uptimeMs, JSONObject extras) {
        if (uptimeMs <= SystemClock.uptimeMillis()) deliver(extras);
        else main.postAtTime(() -> deliver(extras), uptimeMs);
    }

    private void deliver(JSONObject extras) {
        if (delivered) return;
        delivered = true;
        main.removeCallbacks(watchdog);
        JSONObject r;
        try {
            r = frameMetrics() ? collector.result() : new JSONObject();
            r.put("version", FrameCollector.VERSION);
            r.put("scene", sceneId);
            Bench.Scene s = Bench.find(sceneId);
            r.put("title", s != null ? s.title : sceneId);
            r.put("warmup_ms", warmupMs);
            r.put("duration_ms", durationMs);
            Stats.put(r, "refresh_hz", refreshHz);
            DisplayMetrics dm = getResources().getDisplayMetrics();
            View root = getWindow().getDecorView();
            r.put("window", root.getWidth() + "x" + root.getHeight());
            r.put("density_dpi", dm.densityDpi);
            Stats.put(r, "animator_duration_scale", Compat.animatorDurationScale(this));
            if (interrupted) r.put("interrupted", true);
            if (overlay != null) r.put("overlay", true);
            if (error != null) r.put("error", error);
            if (extras != null) r.put("extra", extras);
        } catch (JSONException e) {
            r = new JSONObject();
        }
        Bench.put(sceneId, r);
        ticking = false;
        Choreographer.getInstance().removeFrameCallback(this);
        collector.detach();
        setResult(RESULT_OK);
        finish();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!delivered && collector.isMeasuring() && stopInterrupts()) interrupted = true;
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (!delivered) {
            ticking = false;
            Choreographer.getInstance().removeFrameCallback(this);
            collector.detach();
        }
        super.onDestroy();
    }


    protected int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** Triangle wave in [0, 1] with the given period, starting at 0. */
    static float tri(float t, float period) {
        float x = (t / period) % 1f;
        return x < 0.5f ? x * 2f : 2f - x * 2f;
    }

    static final int[] PALETTE = {
        0xFF4E79A7, 0xFFF28E2B, 0xFFE15759, 0xFF76B7B2, 0xFF59A14F,
        0xFFEDC948, 0xFFB07AA1, 0xFFFF9DA7, 0xFF9C755F, 0xFFBAB0AC,
    };
}
