package org.tsv.bench;

import android.app.ActivityManager;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewRenderProcess;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Scene "memory": a repeatable memory-pressure workload that keeps measuring smoothness.
 * Meant for A/B tests of kernel memory settings; the system side (MemAvailable, vmstat, PSI,
 * kswapd, LMK kills) is collected from the host. Not part of "Run all".
 *
 * Phases (each starts with a logcat marker "TSVBENCH_MEM phase=<name> t=<ms> ..."):
 *   baseline  animation only, nothing allocated (baseline_s)
 *   ramp      N WebViews load assets/memload.html one after the other (CPU canvases + long
 *             DOM, all in the app's WebView renderer process), then Java heap chunks, then
 *             one Bitmap per step_ms until the target, a memory floor, onTrimMemory, OOM,
 *             a renderer death or ramp_max_s stops it
 *   hold      everything kept alive for hold_s; one bitmap per 500 ms is read back (one
 *             pixel per 4 KB page) so the allocation stays a working set. The scene's
 *             top-level frame stats are this phase
 *   release   bitmaps recycled, Java chunks dropped (+ one GC), WebViews destroyed and the
 *             renderer terminated; then release_s of idle animation so the host can watch
 *             the recovery
 *   end       final marker, result delivered
 * An animated canvas runs on screen the whole time; every phase has its own frame stats.
 * All allocations are filled with seeded, moderately compressible data (never zero pages).
 */
public class MemorySceneActivity extends SceneActivity implements ComponentCallbacks2 {
    static final String MARK = "TSVBENCH_MEM";
    static final String EXTRA_RUN = "mem_run";
    /** Integer intent extras forwarded from the autorun intent to this scene. */
    static final String[] INT_KEYS = {
        "mem_target_mb", "mem_step_mb", "mem_step_ms", "mem_java_mb", "mem_min_avail_mb",
        "mem_touch", "webviews", "web_mb", "web_rows", "baseline_s", "hold_s", "release_s",
        "ramp_max_s",
    };

    private static final long MB = 1024L * 1024L;
    private static final int BMP_W = 2048;
    private static final int SAMPLE_MS = 500;
    private static final int MAX_SAMPLES = 2400;
    private static final int WEB_TIMEOUT_MS = 30000;
    private static final int JAVA_CHUNK = 4 * 1024 * 1024;
    private static final long JAVA_MARGIN = 48 * MB;

    private static final int BG = 0xFF101418, FG = 0xFFECEFF1, DIM = 0xFFB0BEC5,
            GOOD = 0xFF81C784, WARN = 0xFFFFD54F, BAD = 0xFFE57373, ACCENT = 0xFF64B5F6;

    /** Copies the memory-scene extras of an autorun intent (ints, or strings holding ints). */
    static Bundle argsFrom(Intent i, String runId) {
        Bundle b = new Bundle();
        Bundle in = i == null ? null : i.getExtras();
        if (in != null) {
            for (String k : INT_KEYS) {
                @SuppressWarnings("deprecation")
                Object o = in.get(k);
                if (o instanceof Integer) {
                    b.putInt(k, (Integer) o);
                } else if (o instanceof Long) {
                    b.putInt(k, (int) (long) (Long) o);
                } else if (o instanceof String) {
                    try {
                        b.putInt(k, Integer.parseInt(((String) o).trim()));
                    } catch (NumberFormatException e) {
                        Log.w(Bench.TAG, "memory: ignoring " + k + "=" + o);
                    }
                }
            }
        }
        b.putString(EXTRA_RUN, runId);
        return b;
    }

    /** Workload settings; defaults suit a 2 GB device. */
    static final class Config {
        int targetMb = 350, stepMb = 16, stepMs = 1000, javaMb = 32, minAvailMb = 200;
        int webviews = 3, webMb = 40, webRows = 2000;
        int baselineS = 10, holdS = 30, releaseS = 10, rampMaxS = 120;
        boolean touch = true;
        int settleMs;

        static int get(Intent i, String k, int def, int lo, int hi) {
            int v = i.getIntExtra(k, def);
            return Math.max(lo, Math.min(hi, v));
        }

        static Config from(Intent i, int settleMs) {
            Config c = new Config();
            c.targetMb = get(i, "mem_target_mb", c.targetMb, 0, 1500);
            c.stepMb = get(i, "mem_step_mb", c.stepMb, 1, 64);
            c.stepMs = get(i, "mem_step_ms", c.stepMs, 100, 10000);
            c.javaMb = get(i, "mem_java_mb", c.javaMb, 0, 512);
            c.minAvailMb = get(i, "mem_min_avail_mb", c.minAvailMb, 50, 4000);
            c.touch = get(i, "mem_touch", 1, 0, 1) == 1;
            c.webviews = get(i, "webviews", c.webviews, 0, 6);
            c.webMb = get(i, "web_mb", c.webMb, 0, 200);
            c.webRows = get(i, "web_rows", c.webRows, 0, 20000);
            c.baselineS = get(i, "baseline_s", c.baselineS, 0, 600);
            c.holdS = get(i, "hold_s", c.holdS, 1, 1800);
            c.releaseS = get(i, "release_s", c.releaseS, 0, 600);
            c.rampMaxS = get(i, "ramp_max_s", c.rampMaxS, 10, 900);
            c.settleMs = settleMs;
            return c;
        }

        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("mem_target_mb", targetMb);
            o.put("mem_step_mb", stepMb);
            o.put("mem_step_ms", stepMs);
            o.put("mem_java_mb", javaMb);
            o.put("mem_min_avail_mb", minAvailMb);
            o.put("mem_touch", touch ? 1 : 0);
            o.put("webviews", webviews);
            o.put("web_mb", webMb);
            o.put("web_rows", webRows);
            o.put("baseline_s", baselineS);
            o.put("hold_s", holdS);
            o.put("release_s", releaseS);
            o.put("ramp_max_s", rampMaxS);
            o.put("settle_ms", settleMs);
            return o;
        }
    }

    private static final class Phase {
        final String name;
        final long startMs;
        long endMs = -1;
        long pssKb = -1, nativeHeapKb = -1, javaUsedKb = -1;
        long availFirst = -1, availLast = -1, availMin = Long.MAX_VALUE;
        JSONObject frames;

        Phase(String name, long startMs) {
            this.name = name;
            this.startMs = startMs;
        }
    }

    private static final class WebRec {
        final int index;
        final long startMs;
        long readyMs = -1;
        boolean done;
        String error;
        JSONObject info;

        WebRec(int index, long startMs) {
            this.index = index;
            this.startMs = startMs;
        }
    }

    private Config cfg;
    private ActivityManager am;
    private String runId = "";
    private long t0;

    private final FrameCollector phaseFc = new FrameCollector();
    private boolean phaseFcAttached;
    private HandlerThread memThread, sampleThread;
    private Handler memH, sampleH;

    // ---- owned by memThread
    private final List<Bitmap> bitmaps = new ArrayList<>();
    private final List<byte[]> chunks = new ArrayList<>();
    private int[] fillBuf;
    private int touchIdx;
    private volatile boolean abort;
    private volatile int touches;

    // ---- main thread
    private String phase = "init";
    private Phase cur;
    private final List<Phase> phases = new ArrayList<>();
    private long bitmapBytes, javaBytes, webCanvasBytes;
    private int bitmapSteps, javaChunks, stepIndex;
    private String stopReason;
    private boolean rampEnded, releaseStarted, closed, finalDone;
    private long rampDeadline;
    private long threshold = -1, totalMem = -1, availGlobalMin = Long.MAX_VALUE, availGlobalMinT = -1;
    private boolean lowMemorySeen;
    private int lowMemoryCallbacks;
    private final JSONArray trims = new JSONArray();
    private final JSONArray rendererEvents = new JSONArray();
    private final JSONArray samples = new JSONArray();
    private final JSONArray events = new JSONArray();
    private final List<WebRec> webRecs = new ArrayList<>();
    private WebRec pendingWeb;
    private Runnable pendingWebTimeout;
    private WebView[] webs = new WebView[0];
    private boolean rendererGone, rendererTerminated;
    private String rendererTerminateResult = "not_needed";
    private long freedBytes = -1;
    private JSONObject staticInfo;

    private TextView phaseView, statusView, eventView;
    private TextView[] keyVals;
    private LinearLayout webRow;
    private AnimView anim;

    private long now() {
        return SystemClock.elapsedRealtime() - t0;
    }

    // ---- SceneActivity hooks ----------------------------------------------------------------

    @Override
    protected boolean readyOnCreate() { return false; }

    @Override
    protected long extraTimeoutMs() {
        // Settle + baseline + ramp (hard cap) + release + margin; hold = durationMs.
        return cfg.settleMs + cfg.baselineS * 1000L + cfg.rampMaxS * 1000L
                + cfg.releaseS * 1000L + 60000L;
    }

    @Override
    protected long extrasTimeoutMs() {
        return cfg.releaseS * 1000L + 20000L;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        phaseFc.setPeriodMs(periodMs);
        phaseFc.attach(getWindow());
        phaseFcAttached = true;
    }

    @Override
    protected View createContent() {
        t0 = SystemClock.elapsedRealtime();
        String r = getIntent().getStringExtra(EXTRA_RUN);
        if (r != null) runId = r;
        // The scene schedules its own phases: the normal warm-up becomes the settle time
        // before the baseline, and the measured window (top-level frame stats) is the hold.
        cfg = Config.from(getIntent(), warmupMs);
        warmupMs = 0;
        durationMs = cfg.holdS * 1000;
        am = getSystemService(ActivityManager.class);
        staticInfo = readStaticInfo();

        memThread = new HandlerThread("TsvBench-mem");
        memThread.start();
        memH = new Handler(memThread.getLooper());
        sampleThread = new HandlerThread("TsvBench-memsample");
        sampleThread.start();
        sampleH = new Handler(sampleThread.getLooper());

        View ui = buildUi();
        Log.i(Bench.TAG, MARK + " config t=" + now() + " run=" + runId + " " + configLine());
        sampleH.post(sampler);
        main.postDelayed(this::startBaseline, cfg.settleMs);
        return ui;
    }

    @Override
    protected void onTick(float t) {
        if (anim != null) {
            anim.t = t;
            anim.invalidate();
        }
    }

    @Override
    protected void onMeasureStop() {
        // End of the hold phase (base class: durationMs after the hold started).
        main.removeCallbacks(toucher);
        endPhase();
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        beginPhase("release");
        releaseAll("release");
        main.postDelayed(() -> finishRelease(cb), cfg.releaseS * 1000L);
    }

    @Override
    protected JSONObject failureExtras() {
        closed = true;
        return buildExtras(true);
    }

    @Override
    protected void onDestroy() {
        closed = true;
        releaseAll("destroy");
        sampleH.removeCallbacksAndMessages(null);
        sampleThread.quitSafely();
        memThread.quitSafely();   // runs the queued freeAll first
        if (phaseFcAttached) {
            phaseFcAttached = false;
            phaseFc.detach();
        }
        super.onDestroy();
    }

    // ---- phases ---------------------------------------------------------------------------

    private void marker(String head, String kv) {
        Log.i(Bench.TAG, MARK + " " + head + " t=" + now() + " boot_ms=" + SystemClock.elapsedRealtime()
                + " run=" + runId + (kv == null || kv.isEmpty() ? "" : " " + kv));
    }

    private void event(String name, String kv) {
        marker("event=" + name, kv);
        try {
            JSONObject e = new JSONObject();
            e.put("t_ms", now());
            e.put("phase", phase);
            e.put("event", name);
            if (kv != null && !kv.isEmpty()) e.put("detail", kv);
            if (events.length() < 500) events.put(e);
        } catch (JSONException ignored) {
        }
        if (eventView != null) eventView.setText(name + (kv == null || kv.isEmpty() ? "" : "  " + kv));
    }

    private void beginPhase(String name) {
        phase = name;
        cur = new Phase(name, now());
        phaseFc.start();
        marker("phase=" + name, "");
        updateUi();
    }

    /** Ends the current phase: frame stats now, PSS on the mem thread (after its queued work). */
    private void endPhase() {
        final Phase p = cur;
        if (p == null) return;
        cur = null;
        if (phaseFc.isMeasuring()) phaseFc.stop();
        p.endMs = now();
        try {
            p.frames = compactFrames(phaseFc.result());
        } catch (JSONException ignored) {
        }
        phases.add(p);
        memH.post(() -> {
            long pss = Debug.getPss();
            long nat = Debug.getNativeHeapAllocatedSize() / 1024;
            Runtime rt = Runtime.getRuntime();
            long java = (rt.totalMemory() - rt.freeMemory()) / 1024;
            main.post(() -> {
                p.pssKb = pss;
                p.nativeHeapKb = nat;
                p.javaUsedKb = java;
            });
        });
    }

    private void startBaseline() {
        if (closed) return;
        beginPhase("baseline");
        main.postDelayed(this::startRamp, cfg.baselineS * 1000L);
    }

    private void startRamp() {
        if (closed) return;
        endPhase();
        beginPhase("ramp");
        rampDeadline = now() + cfg.rampMaxS * 1000L;
        webs = new WebView[cfg.webviews];
        loadWeb(0);
    }

    private void stopRamp(String reason) {
        if (stopReason == null) {
            stopReason = reason;
            event("stop", "reason=" + reason);
        }
    }

    private void endRamp() {
        if (rampEnded || closed) return;
        rampEnded = true;
        if (stopReason == null) stopReason = "target";
        marker("event=ramp_end", String.format(Locale.US, "reason=%s bitmap_mb=%.1f java_mb=%.1f web_mb=%.1f",
                stopReason, bitmapBytes / (double) MB, javaBytes / (double) MB, webCanvasBytes / (double) MB));
        endPhase();
        beginPhase("hold");
        if (cfg.touch) main.postDelayed(toucher, SAMPLE_MS);
        sceneReady();   // warmupMs is 0: the base measurement (= hold) starts right away
    }

    // ---- ramp: WebViews --------------------------------------------------------------------

    private void loadWeb(int idx) {
        if (closed || rampEnded) return;
        if (stopReason != null) { endRamp(); return; }
        if (idx >= cfg.webviews) { allocJava(); return; }
        long left = rampDeadline - now();
        if (left <= 0) { stopRamp("ramp_timeout"); endRamp(); return; }

        WebRec rec = new WebRec(idx, now());
        webRecs.add(rec);
        pendingWeb = rec;
        WebView w = new WebView(this);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        w.setBackgroundColor(0xFF12161B);
        w.setVerticalScrollBarEnabled(false);
        w.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        w.addJavascriptInterface(new Bridge(rec), "TsvMemJs");
        w.setWebViewClient(new WebViewClient() {
            private boolean started;

            @Override
            public void onPageFinished(WebView v, String url) {
                if (started || closed) return;
                started = true;
                v.evaluateJavascript(String.format(Locale.US, "window.tsvBuild && tsvBuild(%d, %d, %d)",
                        cfg.webMb, idx + 1, cfg.webRows), null);
            }

            @Override
            public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail d) {
                onRendererGone(v, d);
                return true;   // handled: the app keeps running
            }
        });
        webs[idx] = w;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        lp.setMargins(idx == 0 ? 0 : dp(3), 0, idx == cfg.webviews - 1 ? 0 : dp(3), 0);
        webRow.addView(w, lp);
        event("webview_load", "index=" + idx);
        pendingWebTimeout = () -> webDone(rec, "timeout", null);
        main.postDelayed(pendingWebTimeout, Math.min(WEB_TIMEOUT_MS, left));
        w.loadUrl("file:///android_asset/memload.html");
    }

    private void webDone(WebRec rec, String error, JSONObject info) {
        if (rec.done || closed) return;
        rec.done = true;
        rec.error = error;
        rec.info = info;
        if (pendingWebTimeout != null) main.removeCallbacks(pendingWebTimeout);
        pendingWebTimeout = null;
        pendingWeb = null;
        if (error == null) {
            rec.readyMs = now();
            long cb = info != null ? info.optLong("canvas_bytes", 0) : 0;
            webCanvasBytes += cb;
            event("webview_ready", String.format(Locale.US, "index=%d load_ms=%d canvas_mb=%.0f dom_nodes=%d",
                    rec.index, rec.readyMs - rec.startMs, cb / (double) MB,
                    info != null ? info.optInt("dom_nodes") : -1));
        } else {
            event("webview_error", "index=" + rec.index + " error=" + error);
        }
        updateUi();
        // Short pause so the page settles before the next one starts loading.
        main.postDelayed(() -> loadWeb(rec.index + 1), 500);
    }

    private final class Bridge {
        private final WebRec rec;

        Bridge(WebRec rec) { this.rec = rec; }

        @JavascriptInterface
        public void ready(String json) {
            JSONObject o;
            try {
                o = new JSONObject(json);
            } catch (JSONException e) {
                o = null;
            }
            final JSONObject info = o;
            main.post(() -> webDone(rec, info == null ? "bad report" : null, info));
        }
    }

    private void onRendererGone(WebView v, RenderProcessGoneDetail d) {
        if (closed || releaseStarted) return;
        rendererGone = true;
        try {
            JSONObject e = new JSONObject();
            e.put("t_ms", now());
            e.put("phase", phase);
            e.put("did_crash", d.didCrash());
            e.put("priority_at_exit", d.rendererPriorityAtExit());
            for (int i = 0; i < webs.length; i++) if (webs[i] == v) e.put("webview", i);
            rendererEvents.put(e);
        } catch (JSONException ignored) {
        }
        event("renderer_gone", "did_crash=" + d.didCrash() + " priority=" + d.rendererPriorityAtExit());
        // A WebView whose renderer is gone can't be used any more: drop it.
        for (int i = 0; i < webs.length; i++) {
            if (webs[i] == v) {
                webRow.removeView(v);
                v.destroy();
                webs[i] = null;
            }
        }
        if ("ramp".equals(phase)) {
            stopRamp("renderer_gone");
            if (pendingWeb != null) webDone(pendingWeb, "renderer_gone", null);
        }
        updateUi();
    }

    // ---- ramp: Java heap and bitmaps --------------------------------------------------------

    private void allocJava() {
        if (closed || rampEnded) return;
        if (stopReason != null) { endRamp(); return; }
        long want = cfg.javaMb * MB;
        if (want <= 0) { nextStep(); return; }
        event("java_alloc", "target_mb=" + cfg.javaMb);
        memH.post(() -> {
            long got = 0;
            int n = 0;
            String why = null;
            Runtime rt = Runtime.getRuntime();
            while (got < want && !abort) {
                long used = rt.totalMemory() - rt.freeMemory();
                if (rt.maxMemory() - used < JAVA_CHUNK + JAVA_MARGIN) { why = "java_heap_limit"; break; }
                try {
                    byte[] b = new byte[JAVA_CHUNK];
                    fillBytes(b, 7919 * (n + 1));
                    chunks.add(b);
                    got += b.length;
                    n++;
                } catch (OutOfMemoryError e) {
                    why = "java_oom";
                    break;
                }
            }
            final long g = got;
            final int fn = n;
            final String fw = why;
            main.post(() -> {
                if (closed) return;
                javaBytes += g;
                javaChunks += fn;
                event("java_done", String.format(Locale.US, "java_mb=%.0f chunks=%d%s", g / (double) MB, fn,
                        fw != null ? " limited=" + fw : ""));
                updateUi();
                nextStep();
            });
        });
    }

    private long stepDueUptime;

    private void nextStep() {
        if (closed || rampEnded) return;
        if (stopReason != null) { endRamp(); return; }
        long target = cfg.targetMb * MB;
        if (bitmapBytes >= target) { stopRamp("target"); endRamp(); return; }
        if (now() > rampDeadline) { stopRamp("ramp_timeout"); endRamp(); return; }
        long rowBytes = BMP_W * 4L;
        long size = Math.min(cfg.stepMb * MB, target - bitmapBytes);
        final int rows = (int) Math.max(1, (size + rowBytes - 1) / rowBytes);
        final int idx = stepIndex++;
        final long minAvail = cfg.minAvailMb * MB;
        stepDueUptime = SystemClock.uptimeMillis();
        memH.post(() -> {
            String why = allocBitmap(rows, idx, minAvail);
            long bytes = why == null ? bitmaps.get(bitmaps.size() - 1).getAllocationByteCount() : 0;
            main.post(() -> onStep(why, bytes));
        });
    }

    private void onStep(String why, long bytes) {
        if (closed || rampEnded) return;
        if (why == null) {
            bitmapBytes += bytes;
            bitmapSteps++;
            marker("event=step", String.format(Locale.US, "n=%d bitmap_mb=%.1f total_mb=%.1f",
                    bitmapSteps, bitmapBytes / (double) MB, allocatedBytes() / (double) MB));
        } else {
            stopRamp(why);
        }
        updateUi();
        if (stopReason != null) { endRamp(); return; }
        main.postAtTime(this::nextStep, stepDueUptime + cfg.stepMs);
    }

    /** memThread: checks the floor, allocates one bitmap and writes every page. Null = ok. */
    private String allocBitmap(int rows, int idx, long minAvail) {
        if (abort) return "aborted";
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        long bytes = (long) rows * BMP_W * 4L;
        long floor = Math.max(minAvail, mi.threshold);
        if (mi.lowMemory) return "low_memory";
        if (mi.availMem - bytes < floor) return "min_avail";
        Bitmap b = null;
        try {
            b = Bitmap.createBitmap(BMP_W, rows, Bitmap.Config.ARGB_8888);
            fillBitmap(b, 104729L * (idx + 1));
        } catch (OutOfMemoryError e) {
            if (b != null) b.recycle();
            return "oom";
        } catch (RuntimeException e) {
            if (b != null) b.recycle();
            Log.w(Bench.TAG, "memory: bitmap step failed", e);
            return "alloc_error";
        }
        bitmaps.add(b);
        return null;
    }

    /**
     * Seeded noise, each value used for two neighbouring pixels and limited to 6 bits per
     * channel: compresses roughly like ordinary app memory, never a zero/same-filled page.
     */
    private void fillBitmap(Bitmap b, long seed) {
        int w = b.getWidth(), h = b.getHeight();
        int band = 64;
        if (fillBuf == null) fillBuf = new int[w * band];
        int[] buf = fillBuf;
        int s = (int) (seed ^ (seed >>> 32)) | 1;
        int base = (int) ((seed * 0x9E3779B1L) & 0x7F7F7F);
        for (int y = 0; y < h; y += band) {
            int rows = Math.min(band, h - y);
            int n = rows * w;
            for (int k = 0; k < n; k += 2) {
                s = s * 1664525 + 1013904223;
                int v = 0xFF000000 | (base + ((s >>> 10) & 0x3F3F3F));
                buf[k] = v;
                if (k + 1 < n) buf[k + 1] = v;
            }
            b.setPixels(buf, 0, w, 0, y, w, rows);
        }
    }

    private static void fillBytes(byte[] a, int seed) {
        int s = seed | 1;
        for (int k = 0; k < a.length; k += 2) {
            s = s * 1664525 + 1013904223;
            byte v = (byte) (0x20 + ((s >>> 18) & 0x3F));
            a[k] = v;
            if (k + 1 < a.length) a[k + 1] = v;
        }
    }

    private long allocatedBytes() {
        return bitmapBytes + javaBytes + webCanvasBytes;
    }

    // ---- hold: keep the allocation a working set --------------------------------------------

    private final Runnable toucher = new Runnable() {
        @Override public void run() {
            if (closed || releaseStarted) return;
            memH.post(MemorySceneActivity.this::touchOne);
            main.postDelayed(this, SAMPLE_MS);
        }
    };

    /** memThread: reads one pixel per 4 KB page of the next bitmap (swaps it back in). */
    private void touchOne() {
        if (abort || bitmaps.isEmpty()) return;
        Bitmap b = bitmaps.get(touchIdx++ % bitmaps.size());
        if (b.isRecycled()) return;
        int w = b.getWidth(), px = w * b.getHeight(), sink = 0;
        for (int off = 0; off < px; off += 1024) sink ^= b.getPixel(off % w, off / w);
        if (sink == 42) Log.v(Bench.TAG, "memory: touch");   // keeps the reads
        touches++;
    }

    // ---- release ---------------------------------------------------------------------------

    /** Frees everything. Safe to call more than once; also used on abnormal exit. */
    private void releaseAll(String why) {
        if (releaseStarted) return;
        releaseStarted = true;
        main.removeCallbacks(toucher);
        if (pendingWebTimeout != null) main.removeCallbacks(pendingWebTimeout);
        abort = true;
        memH.post(() -> {
            long freed = 0;
            for (Bitmap b : bitmaps) {
                freed += b.getAllocationByteCount();
                b.recycle();
            }
            bitmaps.clear();
            for (byte[] c : chunks) freed += c.length;
            chunks.clear();
            fillBuf = null;
            Runtime.getRuntime().gc();
            final long f = freed;
            main.post(() -> {
                freedBytes = f;
                if (!closed) event("freed", String.format(Locale.US, "mb=%.1f", f / (double) MB));
            });
        });
        // The renderer process would otherwise stay alive (and keep memory) until the app
        // exits. Terminate it while the WebViews still hold a valid handle (its "gone"
        // callbacks are ignored once the release has started), then destroy the WebViews.
        WebViewRenderProcess rp = null;
        for (WebView w : webs) {
            if (w == null) continue;
            try {
                rp = w.getWebViewRenderProcess();
            } catch (RuntimeException ignored) {
            }
            if (rp != null) break;
        }
        int destroyed = 0;
        boolean anyWeb = false;
        for (WebView w : webs) anyWeb |= w != null;
        if (rp != null) {
            try {
                rendererTerminated = rp.terminate();
                rendererTerminateResult = rendererTerminated ? "terminated" : "terminate_refused";
            } catch (RuntimeException e) {
                rendererTerminateResult = "terminate_failed";
            }
        } else if (anyWeb) {
            rendererTerminateResult = "no_handle";
        }
        for (int i = 0; i < webs.length; i++) {
            WebView w = webs[i];
            if (w == null) continue;
            if (webRow != null) webRow.removeView(w);
            w.stopLoading();
            w.destroy();
            webs[i] = null;
            destroyed++;
        }
        if (!closed) {
            event("released", "webviews_destroyed=" + destroyed + " renderer=" + rendererTerminateResult
                    + " why=" + why);
        } else {
            Log.i(Bench.TAG, MARK + " event=released t=" + now() + " run=" + runId + " why=" + why
                    + " renderer=" + rendererTerminateResult);
        }
    }

    private void finishRelease(ExtrasCallback cb) {
        if (finalDone) return;
        final Phase p = cur;
        cur = null;
        if (p != null) {
            if (phaseFc.isMeasuring()) phaseFc.stop();
            p.endMs = now();
            try {
                p.frames = compactFrames(phaseFc.result());
            } catch (JSONException ignored) {
            }
            phases.add(p);
        }
        // PSS after the queued freeAll has run on the mem thread.
        memH.post(() -> {
            long pss = Debug.getPss();
            long nat = Debug.getNativeHeapAllocatedSize() / 1024;
            Runtime rt = Runtime.getRuntime();
            long java = (rt.totalMemory() - rt.freeMemory()) / 1024;
            main.post(() -> {
                if (finalDone) return;
                finalDone = true;
                if (p != null) {
                    p.pssKb = pss;
                    p.nativeHeapKb = nat;
                    p.javaUsedKb = java;
                }
                JSONObject ex = buildExtras(false);
                marker("phase=end", "summary=\"" + ex.optString("summary").replace('"', '\'') + "\"");
                closed = true;
                cb.done(ex);
            });
        });
    }

    // ---- memory callbacks and sampling ------------------------------------------------------

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        try {
            JSONObject e = new JSONObject();
            e.put("t_ms", now());
            e.put("phase", phase);
            e.put("level", level);
            e.put("name", trimName(level));
            if (trims.length() < 200) trims.put(e);
        } catch (JSONException ignored) {
        }
        if (closed) return;
        event("trim", "level=" + level + " name=" + trimName(level));
        // RUNNING_LOW / RUNNING_CRITICAL (if this Android still sends them) end the ramp.
        // UI_HIDDEN and higher mean the scene went to the background.
        if ("ramp".equals(phase) && level >= TRIM_MEMORY_RUNNING_LOW) stopRamp("trim_" + trimName(level));
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        lowMemoryCallbacks++;
        if (!closed) event("low_memory_callback", "");
        if ("ramp".equals(phase)) stopRamp("on_low_memory");
    }

    @SuppressWarnings("deprecation")
    static String trimName(int level) {
        switch (level) {
            case TRIM_MEMORY_RUNNING_MODERATE: return "RUNNING_MODERATE";
            case TRIM_MEMORY_RUNNING_LOW: return "RUNNING_LOW";
            case TRIM_MEMORY_RUNNING_CRITICAL: return "RUNNING_CRITICAL";
            case TRIM_MEMORY_UI_HIDDEN: return "UI_HIDDEN";
            case TRIM_MEMORY_BACKGROUND: return "BACKGROUND";
            case TRIM_MEMORY_MODERATE: return "MODERATE";
            case TRIM_MEMORY_COMPLETE: return "COMPLETE";
            default: return String.valueOf(level);
        }
    }

    private long nextSampleUptime;

    /** sampleThread, every 500 ms on a fixed grid: ActivityManager.MemoryInfo. */
    private final Runnable sampler = new Runnable() {
        @Override public void run() {
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            final long t = now();
            main.post(() -> onSample(t, mi));
            long u = SystemClock.uptimeMillis();
            if (nextSampleUptime == 0) nextSampleUptime = u;
            nextSampleUptime += SAMPLE_MS;
            while (nextSampleUptime <= u) nextSampleUptime += SAMPLE_MS;
            sampleH.postAtTime(this, nextSampleUptime);
        }
    };

    private void onSample(long t, ActivityManager.MemoryInfo mi) {
        if (closed) return;
        threshold = mi.threshold;
        totalMem = mi.totalMem;
        if (mi.lowMemory) lowMemorySeen = true;
        if (mi.availMem < availGlobalMin) {
            availGlobalMin = mi.availMem;
            availGlobalMinT = t;
        }
        Phase p = cur;
        if (p != null) {
            if (p.availFirst < 0) p.availFirst = mi.availMem;
            p.availLast = mi.availMem;
            p.availMin = Math.min(p.availMin, mi.availMem);
        }
        if (samples.length() < MAX_SAMPLES) {
            try {
                JSONObject s = new JSONObject();
                s.put("t_ms", t);
                s.put("phase", phase);
                s.put("avail_mb", mb(mi.availMem));
                s.put("low", mi.lowMemory);
                s.put("alloc_mb", mb(allocatedBytes()));
                samples.put(s);
            } catch (JSONException ignored) {
            }
        }
        if (keyVals != null) {
            keyVals[1].setText(String.valueOf(Math.round(mi.availMem / (double) MB)));
            keyVals[1].setTextColor(mi.lowMemory ? BAD : mi.availMem < 2 * cfg.minAvailMb * MB ? WARN : FG);
        }
        updateUi();
    }

    private static double mb(long b) {
        return Math.round(b * 10.0 / MB) / 10.0;
    }

    private JSONObject readStaticInfo() {
        JSONObject o = new JSONObject();
        try {
            ApplicationInfo ai = getApplicationInfo();
            o.put("large_heap", (ai.flags & ApplicationInfo.FLAG_LARGE_HEAP) != 0);
            o.put("memory_class_mb", am.getMemoryClass());
            o.put("large_memory_class_mb", am.getLargeMemoryClass());
            o.put("java_max_heap_mb", mb(Runtime.getRuntime().maxMemory()));
            o.put("low_ram_device", am.isLowRamDevice());
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            o.put("total_mem_mb", mb(mi.totalMem));
            o.put("threshold_mb", mb(mi.threshold));
            o.put("avail_at_start_mb", mb(mi.availMem));
            String pkg = WebView.getCurrentWebViewPackage() != null
                    ? WebView.getCurrentWebViewPackage().packageName + " "
                    + WebView.getCurrentWebViewPackage().versionName : "unknown";
            o.put("webview_package", pkg);
        } catch (JSONException | RuntimeException ignored) {
        }
        return o;
    }

    // ---- result ----------------------------------------------------------------------------

    private static JSONObject compactFrames(JSONObject r) throws JSONException {
        JSONObject o = new JSONObject();
        for (String k : new String[] {"seconds", "frames", "fps", "jank_pct", "jank_frames",
                "gap_jank_pct", "over_deadline_pct", "missed_vsyncs"}) {
            Object v = r.opt(k);
            if (v != null) o.put(k, v);
        }
        Object iv = r.opt("frame_interval_ms");
        if (iv != null) o.put("frame_interval_ms", iv);
        JSONObject cpu = r.optJSONObject("cpu_ms");
        if (cpu != null) {
            o.put("cpu_p50_ms", cpu.opt("p50"));
            o.put("cpu_p90_ms", cpu.opt("p90"));
        }
        JSONObject ch = r.optJSONObject("choreographer");
        if (ch != null) o.put("main_missed_vsyncs", ch.opt("missed_vsyncs"));
        return o;
    }

    private Phase findPhase(String name) {
        for (Phase p : phases) if (p.name.equals(name)) return p;
        return null;
    }

    private JSONObject buildExtras(boolean partial) {
        JSONObject e = new JSONObject();
        try {
            e.put("kind", "memory");
            if (partial) e.put("partial", true);
            e.put("config", cfg.json());
            e.put("system", staticInfo);

            JSONArray ph = new JSONArray();
            List<Phase> all = new ArrayList<>(phases);
            if (cur != null && !all.contains(cur)) all.add(cur);
            for (Phase p : all) {
                JSONObject o = new JSONObject();
                o.put("name", p.name);
                o.put("start_ms", p.startMs);
                long end = p.endMs >= 0 ? p.endMs : now();
                o.put("end_ms", end);
                o.put("duration_ms", end - p.startMs);
                if (p.pssKb >= 0) {
                    o.put("pss_kb", p.pssKb);
                    o.put("native_heap_kb", p.nativeHeapKb);
                    o.put("java_used_kb", p.javaUsedKb);
                }
                if (p.availFirst >= 0) {
                    o.put("avail_first_mb", mb(p.availFirst));
                    o.put("avail_last_mb", mb(p.availLast));
                    o.put("avail_min_mb", mb(p.availMin));
                }
                if (p.frames != null) o.put("frames", p.frames);
                ph.put(o);
            }
            e.put("phases", ph);

            JSONObject a = new JSONObject();
            a.put("bitmap_mb", mb(bitmapBytes));
            a.put("bitmap_steps", bitmapSteps);
            a.put("java_mb", mb(javaBytes));
            a.put("java_chunks", javaChunks);
            a.put("web_canvas_mb", mb(webCanvasBytes));
            a.put("total_mb", mb(allocatedBytes()));
            a.put("target_mb", cfg.targetMb);
            a.put("reached_target", "target".equals(stopReason));
            a.put("stop_reason", stopReason == null ? "none" : stopReason);
            if (freedBytes >= 0) a.put("freed_mb", mb(freedBytes));
            a.put("touches", touches);
            e.put("allocated", a);

            JSONArray wv = new JSONArray();
            int loaded = 0;
            for (WebRec r : webRecs) {
                JSONObject o = new JSONObject();
                o.put("index", r.index);
                o.put("ok", r.error == null && r.done);
                if (r.readyMs >= 0) o.put("load_ms", r.readyMs - r.startMs);
                if (r.error != null) o.put("error", r.error);
                if (r.info != null) {
                    o.put("canvases", r.info.optInt("canvases"));
                    o.put("canvas_mb", mb(r.info.optLong("canvas_bytes")));
                    o.put("dom_nodes", r.info.optInt("dom_nodes"));
                    o.put("build_ms", r.info.optLong("build_ms"));
                }
                if (r.error == null && r.done) loaded++;
                wv.put(o);
            }
            e.put("webviews", wv);
            e.put("webviews_loaded", loaded);

            JSONObject rd = new JSONObject();
            rd.put("gone", rendererGone);
            rd.put("events", rendererEvents);
            rd.put("at_release", rendererTerminateResult);
            e.put("renderer", rd);

            e.put("trim_events", trims);
            e.put("low_memory_callbacks", lowMemoryCallbacks);

            JSONObject mi = new JSONObject();
            if (threshold >= 0) mi.put("threshold_mb", mb(threshold));
            if (totalMem >= 0) mi.put("total_mb", mb(totalMem));
            mi.put("low_memory_seen", lowMemorySeen);
            if (availGlobalMinT >= 0) {
                mi.put("avail_min_mb", mb(availGlobalMin));
                mi.put("avail_min_t_ms", availGlobalMinT);
            }
            Phase b = findPhase("baseline"), h = findPhase("hold"), rl = findPhase("release");
            if (b != null && b.availLast >= 0) mi.put("avail_baseline_mb", mb(b.availLast));
            if (h != null && h.availLast >= 0) mi.put("avail_hold_end_mb", mb(h.availLast));
            if (rl != null && rl.availLast >= 0) mi.put("avail_release_end_mb", mb(rl.availLast));
            mi.put("sample_ms", SAMPLE_MS);
            mi.put("samples", samples);
            e.put("mem_info", mi);
            e.put("events", events);

            Phase hp = h;
            JSONObject hf = hp != null ? hp.frames : null;
            e.put("summary", summary(b, h, rl, hf, loaded));
        } catch (JSONException ignored) {
        }
        return e;
    }

    private String summary(Phase b, Phase h, Phase rl, JSONObject hf, int loaded) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "alloc %.0f MB (bitmaps %.0f/%d, java %.0f, web %.0f in %d/%d WebViews), stop %s",
                allocatedBytes() / (double) MB, bitmapBytes / (double) MB, cfg.targetMb,
                javaBytes / (double) MB, webCanvasBytes / (double) MB, loaded, cfg.webviews,
                stopReason == null ? "-" : stopReason));
        sb.append("; avail ");
        sb.append(b != null && b.availLast >= 0 ? Math.round(b.availLast / (double) MB) : "-").append(" -> min ");
        sb.append(availGlobalMinT >= 0 ? Math.round(availGlobalMin / (double) MB) : "-").append(" -> ");
        sb.append(rl != null && rl.availLast >= 0 ? Math.round(rl.availLast / (double) MB) : "-").append(" MB");
        if (lowMemorySeen) sb.append(" (lowMemory)");
        sb.append("; trims ").append(trims.length());
        sb.append("; renderer ").append(rendererGone ? "GONE" : "ok");
        if (hf != null) {
            sb.append(String.format(Locale.US, "; hold %s fps, jank %s%%, missed %s",
                    Stats.f1(hf.optDouble("fps", Double.NaN)), Stats.f1(hf.optDouble("jank_pct", Double.NaN)),
                    hf.has("missed_vsyncs") ? String.valueOf(hf.optInt("missed_vsyncs")) : "-"));
        }
        return sb.toString();
    }

    private String configLine() {
        return String.format(Locale.US,
                "mem_target_mb=%d mem_step_mb=%d mem_step_ms=%d mem_java_mb=%d mem_min_avail_mb=%d mem_touch=%d"
                + " webviews=%d web_mb=%d web_rows=%d baseline_s=%d hold_s=%d release_s=%d ramp_max_s=%d",
                cfg.targetMb, cfg.stepMb, cfg.stepMs, cfg.javaMb, cfg.minAvailMb, cfg.touch ? 1 : 0,
                cfg.webviews, cfg.webMb, cfg.webRows, cfg.baselineS, cfg.holdS, cfg.releaseS, cfg.rampMaxS);
    }

    // ---- UI --------------------------------------------------------------------------------

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private View buildUi() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(BG);
        l.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets b = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(b.left + dp(16), b.top + dp(10), b.right + dp(16), b.bottom + dp(10));
            return WindowInsets.CONSUMED;
        });

        TextView title = text(24, DIM);
        title.setText("Memory pressure");
        l.addView(title);

        phaseView = text(40, FG);
        phaseView.setTypeface(Typeface.DEFAULT_BOLD);
        phaseView.setSingleLine(true);
        phaseView.setText("Get ready ...");
        l.addView(phaseView);

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setPadding(0, dp(6), 0, dp(6));
        String[] names = {"allocated MB", "available MB", "trim events", "renderer"};
        keyVals = new TextView[names.length];
        for (int i = 0; i < names.length; i++) {
            LinearLayout c = new LinearLayout(this);
            c.setOrientation(LinearLayout.VERTICAL);
            TextView v = text(32, FG);
            v.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            v.setSingleLine(true);
            v.setText("-");
            TextView n = text(18, DIM);
            n.setText(names[i]);
            c.addView(v);
            c.addView(n);
            keyVals[i] = v;
            keys.addView(c, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        l.addView(keys);

        statusView = text(18, DIM);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setMaxLines(3);
        l.addView(statusView);

        eventView = text(18, ACCENT);
        eventView.setSingleLine(true);
        eventView.setPadding(0, dp(4), 0, dp(6));
        l.addView(eventView);

        anim = new AnimView(this);
        l.addView(anim, new LinearLayout.LayoutParams(-1, 0, 1f));

        TextView wl = text(16, DIM);
        wl.setText(cfg.webviews > 0 ? "WebViews (heavy local page, kept attached)" : "no WebViews");
        wl.setPadding(0, dp(6), 0, dp(2));
        l.addView(wl);
        webRow = new LinearLayout(this);
        webRow.setOrientation(LinearLayout.HORIZONTAL);
        webRow.setGravity(Gravity.CENTER_VERTICAL);
        l.addView(webRow, new LinearLayout.LayoutParams(-1, cfg.webviews > 0 ? dp(220) : 0));
        updateUi();
        return l;
    }

    private void updateUi() {
        if (phaseView == null) return;
        long t = now();
        String ph;
        Phase p = cur;
        long inPhase = p != null ? (t - p.startMs) / 1000 : 0;
        switch (phase) {
            case "baseline": ph = String.format(Locale.US, "BASELINE  %d / %d s", inPhase, cfg.baselineS); break;
            case "ramp": ph = String.format(Locale.US, "RAMP  %.0f / %d MB", bitmapBytes / (double) MB, cfg.targetMb); break;
            case "hold": ph = String.format(Locale.US, "HOLD  %d / %d s", inPhase, cfg.holdS); break;
            case "release": ph = String.format(Locale.US, "RELEASE  %d / %d s", inPhase, cfg.releaseS); break;
            default: ph = "Get ready ..."; break;
        }
        phaseView.setText(ph);
        keyVals[0].setText(String.valueOf(Math.round(allocatedBytes() / (double) MB)));
        keyVals[2].setText(String.valueOf(trims.length()));
        keyVals[2].setTextColor(trims.length() > 0 ? WARN : FG);
        keyVals[3].setText(rendererGone ? "GONE" : releaseStarted ? "freed" : "ok");
        keyVals[3].setTextColor(rendererGone ? BAD : GOOD);
        statusView.setText(String.format(Locale.US,
                "target %d MB in %d MB steps every %d ms, floor %d MB\n%d WebViews x %d MB, hold %d s%s",
                cfg.targetMb, cfg.stepMb, cfg.stepMs, cfg.minAvailMb, cfg.webviews, cfg.webMb, cfg.holdS,
                stopReason != null ? ", ramp stopped: " + stopReason : ""));
    }

    /** Light continuous animation (48 shapes + a sweep): smooth when memory is not a problem. */
    static final class AnimView extends View {
        static final int N = 48;
        final float[] x0 = new float[N], y0 = new float[N], vx = new float[N], vy = new float[N], size = new float[N];
        final int[] color = new int[N];
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float t;

        AnimView(Context c) {
            super(c);
            Random r = new Random(4321);
            for (int i = 0; i < N; i++) {
                x0[i] = r.nextFloat();
                y0[i] = r.nextFloat();
                float speed = 80 + r.nextFloat() * 240;
                double a = r.nextFloat() * Math.PI * 2;
                vx[i] = (float) (speed * Math.cos(a));
                vy[i] = (float) (speed * Math.sin(a));
                size[i] = 20 + r.nextFloat() * 50;
                color[i] = (0xA0 << 24) | (PALETTE[i % PALETTE.length] & 0x00FFFFFF);
            }
            setBackgroundColor(0xFF161B22);
        }

        private static float bounce(float p, float range) {
            if (range <= 0) return 0;
            float m = p % (2 * range);
            if (m < 0) m += 2 * range;
            return m < range ? m : 2 * range - m;
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            paint.setColor(0x3364B5F6);
            float sx = tri(t, 3f) * (w - w / 8f);
            c.drawRect(sx, 0, sx + w / 8f, h, paint);
            for (int i = 0; i < N; i++) {
                float s = size[i];
                float x = bounce(x0[i] * (w - s) + vx[i] * t, w - s);
                float y = bounce(y0[i] * (h - s) + vy[i] * t, h - s);
                paint.setColor(color[i]);
                if ((i & 1) == 0) c.drawCircle(x + s / 2, y + s / 2, s / 2, paint);
                else c.drawRoundRect(x, y, x + s, y + s, s * 0.2f, s * 0.2f, paint);
            }
        }
    }
}
