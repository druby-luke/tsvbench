package org.tsv.bench;

import android.os.Handler;
import android.os.HandlerThread;
import android.view.Choreographer;
import android.view.FrameMetrics;
import android.view.Window;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Collects per-frame data for one window while {@link #start()}ed.
 *
 * Jank ("the user saw a hitch"), per produced frame, either of:
 *  - gap:      its VSYNC_TIMESTAMP is >= 1.5 refresh periods after the previous produced
 *              frame's, i.e. the previous frame stayed on screen for 2+ vsyncs. Scenes animate
 *              continuously, so every vsync should produce a frame.
 *  - deadline: TOTAL_DURATION > DEADLINE. DEADLINE is the frame-timeline deadline from
 *              SurfaceFlinger (already includes the normal pipelining), the same check
 *              gfxinfo's "Janky frames" uses on Android 12+.
 * TOTAL_DURATION itself is reported as latency (intended vsync -> GPU done), not as jank:
 * with 2-3 buffers in flight it is normally 2-3 periods even when every frame is on time.
 */
final class FrameCollector implements Window.OnFrameMetricsAvailableListener, Choreographer.FrameCallback {
    static final int VERSION = 2;

    private final HandlerThread thread = new HandlerThread("TsvBench-fm");
    private Handler handler;
    private Window window;
    private volatile boolean measuring;
    private boolean ticking;
    private long startNs, stopNs;
    private volatile float periodMs = 1000f / 60f;

    // Guarded by this.
    private final Stats.FloatList latency = new Stats.FloatList(); // TOTAL_DURATION
    private final Stats.FloatList gpu = new Stats.FloatList();
    private final Stats.FloatList cpu = new Stats.FloatList();     // UI thread + RenderThread work
    private final Stats.FloatList uiT = new Stats.FloatList();     // input+animation+layout+draw
    private final Stats.FloatList rtT = new Stats.FloatList();     // sync+command issue
    private final Stats.FloatList swap = new Stats.FloatList();    // swap buffers (includes waits)
    private final Stats.FloatList draw = new Stats.FloatList();
    private final Stats.FloatList sync = new Stats.FloatList();
    private final Stats.FloatList rawT = new Stats.FloatList();     // raw frames (opt-in): ms since start, total, cpu, gpu
    private final Stats.FloatList rawTotal = new Stats.FloatList();
    private final Stats.FloatList rawCpu = new Stats.FloatList();
    private final Stats.FloatList rawGpu = new Stats.FloatList();
    private volatile boolean keepRaw;
    // SurfaceFlinger jank classification (API 36+), per frame keyed by vsync id; guarded by this.
    private Compat.JankHandle jankHandle;
    private final java.util.HashMap<Long, Integer> jankTypes = new java.util.HashMap<>();
    private long firstId = Long.MAX_VALUE, lastId = -1;
    private long rawBase;
    private final Stats.LongList rawVs = new Stats.LongList();
    private final Stats.FloatList cpuOver = new Stats.FloatList();  // UI thread + sync minus one period (signed); no command issue, it includes buffer waits
    private final Stats.FloatList dlOver = new Stats.FloatList();   // TOTAL_DURATION minus deadline (signed)
    private final Stats.FloatList interval = new Stats.FloatList(); // vsync gap between produced frames
    private long lastVsync;
    private int frames, jankFrames, gapJank, deadlineJank, deadlineKnown, missedVsyncs, longGaps;
    private int droppedReports, unknownGaps;

    // Main thread only.
    private final Stats.LongList vsyncs = new Stats.LongList();

    void setPeriodMs(float p) { periodMs = p; }

    /** Keep every frame's numbers and write them to the result as frames_raw (opt-in, ~30 bytes per frame). */
    void setKeepRaw(boolean k) { keepRaw = k; }

    void attach(Window w) {
        window = w;
        thread.start();
        handler = new Handler(thread.getLooper());
        w.addOnFrameMetricsAvailableListener(this, handler);
        ticking = true;
        Choreographer.getInstance().postFrameCallback(this);
    }

    void detach() {
        ticking = false;
        Choreographer.getInstance().removeFrameCallback(this);
        if (window != null) {
            try {
                window.removeOnFrameMetricsAvailableListener(this);
            } catch (RuntimeException ignored) {
            }
            window = null;
        }
        thread.quitSafely();
    }

    void start() {
        synchronized (this) {
            latency.clear(); gpu.clear(); cpu.clear(); uiT.clear(); rtT.clear(); swap.clear();
            draw.clear(); sync.clear(); interval.clear(); cpuOver.clear(); dlOver.clear(); rawBase = 0; rawVs.clear(); rawT.clear(); rawTotal.clear(); rawCpu.clear(); rawGpu.clear();
            lastVsync = 0;
            frames = jankFrames = gapJank = deadlineJank = deadlineKnown = missedVsyncs = longGaps = 0;
            droppedReports = unknownGaps = 0;
        }
        vsyncs.clear();
        synchronized (this) { jankTypes.clear(); firstId = Long.MAX_VALUE; lastId = -1; }
        if (jankHandle == null && window != null && handler != null)
            jankHandle = Compat.jankListen(window, handler, (id, type) -> { synchronized (FrameCollector.this) { jankTypes.put(id, type); } });
        startNs = System.nanoTime();
        measuring = true;
    }

    void stop() {
        measuring = false;
        stopNs = System.nanoTime();
        if (jankHandle != null) {
            try { jankHandle.flush(); } catch (Throwable ignored) { }
        }
    }

    boolean isMeasuring() { return measuring; }

    synchronized int liveFrames() { return frames; }

    synchronized int liveMissed() { return missedVsyncs; }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (measuring) vsyncs.add(frameTimeNanos);
        if (ticking) Choreographer.getInstance().postFrameCallback(this);
    }

    private static float ms(long ns) { return ns / 1e6f; }

    @Override
    public void onFrameMetricsAvailable(Window w, FrameMetrics fm, int dropCountSinceLastInvocation) {
        if (!measuring) return;
        if (fm.getMetric(FrameMetrics.FIRST_DRAW_FRAME) == 1) return;
        long totalNs = fm.getMetric(FrameMetrics.TOTAL_DURATION);
        long deadline = Compat.deadline(fm);
        long vsync = fm.getMetric(FrameMetrics.VSYNC_TIMESTAMP);
        long uiNs = fm.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)
                + fm.getMetric(FrameMetrics.ANIMATION_DURATION)
                + fm.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)
                + fm.getMetric(FrameMetrics.DRAW_DURATION);
        long rtNs = fm.getMetric(FrameMetrics.SYNC_DURATION)
                + fm.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION);
        float p = periodMs;
        synchronized (this) {
            frames++;
            long tid = Compat.timelineId(fm);
            if (tid > 0) { if (tid < firstId) firstId = tid; if (tid > lastId) lastId = tid; }
            latency.add(ms(totalNs));
            long gpuNs = Compat.gpuDuration(fm);
            if (gpuNs >= 0) gpu.add(ms(gpuNs));
            uiT.add(ms(uiNs));
            rtT.add(ms(rtNs));
            cpu.add(ms(uiNs + rtNs));
            cpuOver.add(ms(uiNs + fm.getMetric(FrameMetrics.SYNC_DURATION)) - p);
            if (keepRaw) {
                if (rawBase == 0) rawBase = vsync;
                rawVs.add(vsync);
                rawT.add(ms(vsync - rawBase));
                rawTotal.add(ms(totalNs));
                rawCpu.add(ms(uiNs + rtNs));
                rawGpu.add(gpuNs >= 0 ? ms(gpuNs) : Float.NaN);
            }
            if (deadline > 0) dlOver.add(ms(totalNs - deadline));
            swap.add(ms(fm.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)));
            draw.add(ms(fm.getMetric(FrameMetrics.DRAW_DURATION)));
            sync.add(ms(fm.getMetric(FrameMetrics.SYNC_DURATION)));

            boolean late = false;
            if (deadline > 0) {
                deadlineKnown++;
                late = totalNs > deadline;
                if (late) deadlineJank++;
            }
            boolean gapped = false;
            droppedReports += dropCountSinceLastInvocation;
            if (dropCountSinceLastInvocation > 0) {
                // Reports were lost in between: this gap isn't a frame-to-frame interval.
                unknownGaps++;
            } else if (lastVsync != 0 && vsync > lastVsync) {
                float gap = ms(vsync - lastVsync);
                interval.add(gap);
                if (gap >= 1.5f * p) {
                    gapped = true;
                    gapJank++;
                    longGaps++;
                    missedVsyncs += Math.max(1, Math.round(gap / p) - 1);
                }
            }
            lastVsync = vsync;
            if (gapped || late) jankFrames++;
        }
    }

    /** Frame statistics for the frames whose vsync lies in [fromNs, toNs) (needs setKeepRaw(true)). */
    synchronized JSONObject windowStats(long fromNs, long toNs) throws JSONException {
        Stats.FloatList cp = new Stats.FloatList();
        int n = 0, longGaps = 0, missed = 0, over = 0;
        long prev = 0;
        float p = periodMs;
        for (int i = 0; i < rawVs.size(); i++) {
            long v = rawVs.get(i);
            if (v < fromNs || v >= toNs) continue;
            n++;
            float c = rawCpu.get(i);
            cp.add(c);
            if (c > p) over++;
            if (prev != 0) {
                float gap = ms(v - prev);
                if (gap >= 1.5f * p) { longGaps++; missed += Math.max(1, Math.round(gap / p) - 1); }
            }
            prev = v;
        }
        float[] s = cp.sorted();
        JSONObject o = new JSONObject();
        o.put("frames", n);
        o.put("long_gaps", longGaps);
        o.put("missed_vsyncs", missed);
        o.put("cpu_over_period", over);
        Stats.put(o, "cpu_p50_ms", Stats.pct(s, 50));
        Stats.put(o, "cpu_p90_ms", Stats.pct(s, 90));
        Stats.put(o, "cpu_max_ms", s.length == 0 ? Float.NaN : s[s.length - 1]);
        return o;
    }

    /** SurfaceFlinger's classification of the frames of this window (API 36+), or {"available": false}. */
    private JSONObject jankResult() throws JSONException {
        JSONObject j = new JSONObject();
        if (jankHandle == null) { j.put("available", false); return j; }
        try { jankHandle.flush(); } catch (Throwable ignored) { }
        try { Thread.sleep(200); } catch (InterruptedException ignored) { }   // delivery is batched on our handler thread
        int[] bits = Compat.jankBits();
        int n = 0, app = 0, comp = 0, other = 0, any = 0;
        synchronized (this) {
            for (java.util.Map.Entry<Long, Integer> e : jankTypes.entrySet()) {
                long id = e.getKey();
                if (id < firstId || id > lastId) continue;
                int ty = e.getValue();
                n++;
                if ((ty & bits[1]) != 0) app++;
                if ((ty & bits[2]) != 0) comp++;
                if ((ty & bits[3]) != 0) other++;
                if (ty != bits[0]) any++;
            }
        }
        try { jankHandle.removeAfter(lastId); } catch (Throwable ignored) { }
        jankHandle = null;
        j.put("available", true);
        j.put("frames", n);
        j.put("jank_any", any);
        j.put("jank_app", app);
        j.put("jank_composer", comp);
        j.put("jank_other", other);
        Stats.put(j, "jank_any_pct", n > 0 ? 100.0 * any / n : Double.NaN);
        return j;
    }

    /** Builds the per-scene result. */
    JSONObject result() throws JSONException {
        float p = periodMs;
        JSONObject o = new JSONObject();
        float seconds = (stopNs - startNs) / 1e9f;
        int n, jf, gj, dj, dk, mv, lg, dr, ug;
        float[] lat, g, c, u, r, sw, d, s, iv, co, dlo;
        synchronized (this) {
            n = frames; jf = jankFrames; gj = gapJank; dj = deadlineJank; dk = deadlineKnown;
            mv = missedVsyncs; lg = longGaps; dr = droppedReports; ug = unknownGaps;
            lat = latency.sorted(); g = gpu.sorted(); c = cpu.sorted(); u = uiT.sorted();
            r = rtT.sorted(); sw = swap.sorted(); d = draw.sorted(); s = sync.sorted();
            iv = interval.sorted();
            co = cpuOver.sorted(); dlo = dlOver.sorted();
        }
        Stats.put(o, "seconds", seconds);
        o.put("frames", n);
        Stats.put(o, "fps", seconds > 0 ? n / seconds : Float.NaN);
        // Jank: frames the user saw as a hitch (see class comment).
        Stats.put(o, "jank_pct", n > 0 ? 100f * jf / n : Float.NaN);
        o.put("jank_frames", jf);
        Stats.put(o, "gap_jank_pct", n > 0 ? 100f * gj / n : Float.NaN);
        Stats.put(o, "over_deadline_pct", dk > 0 ? 100f * dj / dk : Float.NaN);
        o.put("missed_vsyncs", mv);
        // Same definition as v1's frame_gaps_* (kept so old and new files compare directly).
        o.put("frame_gaps_long", lg);
        o.put("frame_gaps_missed_vsyncs", mv);
        o.put("frame_interval_ms", Stats.summary(iv));
        o.put("cpu_ms", Stats.summary(c));
        o.put("work_overrun_ms", Stats.summary(co));
        if (dlo.length > 0) o.put("deadline_overrun_ms", Stats.summary(dlo));
        o.put("ui_thread_ms", Stats.summary(u));
        o.put("render_thread_ms", Stats.summary(r));
        o.put("gpu_ms", Stats.summary(g));
        o.put("swap_ms", Stats.summary(sw));
        o.put("draw_ms", Stats.summary(d));
        o.put("sync_ms", Stats.summary(s));
        o.put("latency_ms", Stats.summary(lat));
        o.put("fm_dropped_reports", dr);
        o.put("fm_unknown_gaps", ug);
        o.put("jankdata", jankResult());
        if (keepRaw) {
            org.json.JSONArray rows = new org.json.JSONArray();
            float[] rt, rto, rc, rg;
            synchronized (this) { rt = rawT.raw(); rto = rawTotal.raw(); rc = rawCpu.raw(); rg = rawGpu.raw(); }
            for (int i = 0; i < rt.length; i++) {
                org.json.JSONArray row = new org.json.JSONArray();
                row.put(Math.round(rt[i] * 100.0) / 100.0).put(Math.round(rto[i] * 100.0) / 100.0)
                        .put(Math.round(rc[i] * 100.0) / 100.0);
                if (Float.isNaN(rg[i])) row.put(org.json.JSONObject.NULL); else row.put(Math.round(rg[i] * 100.0) / 100.0);
                rows.put(row);
            }
            JSONObject raw = new JSONObject();
            raw.put("cols", new org.json.JSONArray().put("t_ms").put("total_ms").put("cpu_ms").put("gpu_ms"));
            raw.put("rows", rows);
            o.put("frames_raw", raw);
        }

        // Choreographer: main-thread vsync-to-vsync intervals (main-thread stalls/back-pressure).
        int nv = vsyncs.size();
        float[] cv = new float[Math.max(0, nv - 1)];
        int longIv = 0, missed = 0;
        for (int i = 1; i < nv; i++) {
            float gap = ms(vsyncs.get(i) - vsyncs.get(i - 1));
            cv[i - 1] = gap;
            if (gap >= 1.5f * p) {
                longIv++;
                missed += Math.max(1, Math.round(gap / p) - 1);
            }
        }
        JSONObject v = new JSONObject();
        Stats.put(v, "period_ms", p);
        v.put("callbacks", nv);
        Stats.put(v, "expected", seconds * 1000f / p);
        Stats.put(v, "fps", seconds > 0 ? nv / seconds : Float.NaN);
        v.put("long_intervals", longIv);
        v.put("missed_vsyncs", missed);
        java.util.Arrays.sort(cv);
        v.put("interval_ms", Stats.summary(cv));
        o.put("choreographer", v);
        return o;
    }
}
