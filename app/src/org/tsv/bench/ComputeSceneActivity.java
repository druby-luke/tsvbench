package org.tsv.bench;

import android.graphics.Color;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Not a smoothness scene: raw CPU and memory numbers, so devices, kernels, clocks and Android
 * versions can be compared with the same code. After the warm-up, five steps run one after the
 * other on background threads, each for a fifth of the duration (3 rounds, the median counts):
 *   cpu1     integer work in a 16 KiB array (stays in L1), one thread       -> Mops/s
 *   cpuN     the same on every core                                         -> Mops/s (sum)
 *   copy1    System.arraycopy between two 32 MiB arrays, one thread         -> MB/s copied
 *   copyN    the same with 4 MiB arrays per thread on every core            -> MB/s (sum)
 *   latency  dependent random loads through a 32 MiB index ring             -> ns per load
 * copy and latency are far beyond the caches, so they show DRAM bandwidth and latency. The
 * screen only shows progress (the UI thread is idle while a step runs).
 */
public class ComputeSceneActivity extends SceneActivity {
    private static final int ROUNDS = 3;
    private static final int CPU_WORDS = 4096;              // 16 KiB of ints
    private static final int COPY1_BYTES = 32 << 20, COPYN_BYTES = 4 << 20;
    private static final int LAT_INTS = 8 << 20;            // 32 MiB of ints

    private TextView text;
    private final JSONObject out = new JSONObject();
    private volatile boolean done;
    private volatile String failure;
    private Thread worker;

    @Override
    protected View createContent() {
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        text.setGravity(Gravity.CENTER);
        text.setText("compute: warming up");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return durationMs + 20000L; }

    @Override
    protected void onMeasureStart() {
        final long slice = Math.max(500L, durationMs / 5L);
        worker = new Thread(() -> {
            try {
                int n = Runtime.getRuntime().availableProcessors();
                out.put("threads", n);
                out.put("slice_ms", slice);
                show("cpu, 1 thread");
                out.put("cpu1_mops", median(() -> cpu(1, slice / ROUNDS)));
                show("cpu, " + n + " threads");
                out.put("cpuN_mops", median(() -> cpu(n, slice / ROUNDS)));
                show("memory copy, 1 thread");
                out.put("copy1_mbs", median(() -> copy(1, COPY1_BYTES, slice / ROUNDS)));
                show("memory copy, " + n + " threads");
                out.put("copyN_mbs", median(() -> copy(n, COPYN_BYTES, slice / ROUNDS)));
                show("memory latency");
                out.put("latency_ns", latency(slice));
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            }
            done = true;
            main.post(this::endMeasureNow);
        }, "TsvBench-compute");
        worker.start();
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "compute");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) { }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }

    private void show(String step) {
        main.post(() -> text.setText("compute: " + step));
    }

    private interface Step { double run() throws InterruptedException; }

    private static double median(Step s) throws InterruptedException {
        double[] v = new double[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) v[i] = s.run();
        Arrays.sort(v);
        return Math.round(v[ROUNDS / 2] * 10) / 10.0;
    }

    /** Runs body on n threads for ms; returns the summed count per second. */
    private interface Body { long run(long untilNs); }

    private static double parallel(int n, long ms, Body body) throws InterruptedException {
        AtomicLong total = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1), end = new CountDownLatch(n);
        long[] t0 = new long[1];
        for (int i = 0; i < n; i++) {
            new Thread(() -> {
                try {
                    start.await();
                    total.addAndGet(body.run(t0[0] + ms * 1_000_000L));
                } catch (InterruptedException ignored) {
                } finally {
                    end.countDown();
                }
            }).start();
        }
        t0[0] = System.nanoTime();
        start.countDown();
        end.await();
        double s = (System.nanoTime() - t0[0]) / 1e9;
        return total.get() / s;
    }

    /** One op = one array update (xorshift + rotate + add). */
    private static double cpu(int n, long ms) throws InterruptedException {
        return parallel(n, ms, until -> {
            int[] a = new int[CPU_WORDS];
            int x = 0x9e3779b9;
            long ops = 0;
            while (System.nanoTime() < until) {
                for (int i = 0; i < CPU_WORDS; i++) {
                    x ^= x << 13; x ^= x >>> 17; x ^= x << 5;
                    a[i] = Integer.rotateLeft(a[i] + x, 7) ^ a[(i + 1) & (CPU_WORDS - 1)];
                }
                ops += CPU_WORDS;
            }
            if (a[x & (CPU_WORDS - 1)] == 42) ops++;   // keep the work observable
            return ops;
        }) / 1e6;
    }

    private static double copy(int n, int bytes, long ms) throws InterruptedException {
        return parallel(n, ms, until -> {
            byte[] src = new byte[bytes], dst = new byte[bytes];
            Arrays.fill(src, (byte) 1);
            long copied = 0;
            while (System.nanoTime() < until) {
                System.arraycopy(src, 0, dst, 0, bytes);
                copied += bytes;
            }
            return copied;
        }) / 1e6;
    }

    /** Random single cycle through LAT_INTS slots; ns per dependent load (median of 3). */
    private static double latency(long ms) {
        int[] next = new int[LAT_INTS];
        int[] order = new int[LAT_INTS];
        for (int i = 0; i < LAT_INTS; i++) order[i] = i;
        long seed = 12345;
        for (int i = LAT_INTS - 1; i > 0; i--) {             // Fisher-Yates, fixed seed
            seed = seed * 6364136223846793005L + 1442695040888963407L;
            int j = (int) ((seed >>> 33) % (i + 1));
            int t = order[i]; order[i] = order[j]; order[j] = t;
        }
        for (int i = 0; i < LAT_INTS; i++) next[order[i]] = order[(i + 1) % LAT_INTS];
        double[] v = new double[ROUNDS];
        int p = 0;
        for (int r = 0; r < ROUNDS; r++) {
            long until = System.nanoTime() + ms * 1_000_000L / ROUNDS;
            long loads = 0, t0 = System.nanoTime();
            while (System.nanoTime() < until) {
                for (int k = 0; k < 100_000; k++) p = next[p];
                loads += 100_000;
            }
            v[r] = (System.nanoTime() - t0) / (double) loads;
        }
        if (p == -1) v[0] = 0;
        Arrays.sort(v);
        return Math.round(v[ROUNDS / 2] * 10) / 10.0;
    }
}
