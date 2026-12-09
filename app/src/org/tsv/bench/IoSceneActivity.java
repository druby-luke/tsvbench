package org.tsv.bench;

import android.graphics.Color;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Random;

/**
 * Storage speed in the app's own files dir (the same filesystem stack apps use: FBE, f2fs/ext4, eMMC/UFS).
 * A 256 MiB file is written sequentially (1 MiB blocks, fsync at the end), then read sequentially, then read and
 * written at random 4 KiB offsets (writes fsync every 32), each step for up to `step` seconds (duration / 4,
 * at most 20 s). Before each read step the app logs "IO drop-caches" and waits 3 s: the runner drops the
 * page cache then (needs root) and records whether it could; without that the reads come partly from RAM.
 * Reports MB/s, IOPS and p99 latency per operation. The file is deleted at the end.
 */
public class IoSceneActivity extends SceneActivity {
    private static final long FILE = 256L << 20;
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
        text.setText("io");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return 4 * 20000L + 120000L; }

    @Override
    protected void onMeasureStart() {
        final long step = Math.min(20000L, Math.max(3000L, durationMs / 4L));
        new Thread(() -> {
            File f = new File(getExternalFilesDir(null) != null ? getExternalFilesDir(null) : getFilesDir(), "storage-test.bin");
            try {
                out.put("kind", "io");
                out.put("file_mb", FILE >> 20);
                out.put("step_ms", step);
                out.put("free_mb_before", f.getParentFile().getUsableSpace() >> 20);
                if (f.getParentFile().getUsableSpace() < FILE * 2) throw new IllegalStateException("not enough free space");
                show("sequential write");
                out.put("seq_write", seqWrite(f));
                drop();
                show("sequential read");
                out.put("seq_read", seqRead(f, step));
                drop();
                show("random 4 KiB read");
                out.put("rand_read", random(f, step, false));
                show("random 4 KiB write");
                out.put("rand_write", random(f, step, true));
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                f.delete();
                main.post(this::endMeasureNow);
            }
        }, "tsvbench-storage").start();
    }

    private void show(String s) { main.post(() -> text.setText("io: " + s)); }

    private static void drop() throws InterruptedException {
        Log.i(Bench.TAG, "IO drop-caches");
        Thread.sleep(3000);
    }

    private static JSONObject seqWrite(File f) throws Exception {
        byte[] b = new byte[1 << 20];
        new Random(1).nextBytes(b);   // incompressible
        long t0 = SystemClock.elapsedRealtimeNanos();
        try (FileOutputStream o = new FileOutputStream(f)) {
            for (long w = 0; w < FILE; w += b.length) o.write(b);
            o.getFD().sync();
        }
        double s = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        JSONObject r = new JSONObject();
        Stats.put(r, "mb_s", (FILE >> 20) / s);
        Stats.put(r, "seconds", s);
        return r;
    }

    private static JSONObject seqRead(File f, long stepMs) throws Exception {
        ByteBuffer b = ByteBuffer.allocateDirect(1 << 20);
        long bytes = 0, t0 = SystemClock.elapsedRealtimeNanos(), end = SystemClock.elapsedRealtime() + stepMs;
        try (RandomAccessFile raf = new RandomAccessFile(f, "r"); FileChannel ch = raf.getChannel()) {
            long pos = 0;
            while (SystemClock.elapsedRealtime() < end && pos < FILE) {
                b.clear();
                int n = ch.read(b, pos);
                if (n <= 0) break;
                pos += n; bytes += n;
            }
        }
        double s = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        JSONObject r = new JSONObject();
        Stats.put(r, "mb_s", bytes / 1048576.0 / s);
        r.put("mb_read", bytes >> 20);
        return r;
    }

    private static JSONObject random(File f, long stepMs, boolean write) throws Exception {
        ByteBuffer b = ByteBuffer.allocateDirect(4096);
        Random rnd = new Random(2);
        long blocks = FILE / 4096;
        long[] lat = new long[1 << 20];
        int n = 0;
        long t0 = SystemClock.elapsedRealtimeNanos(), end = SystemClock.elapsedRealtime() + stepMs;
        try (RandomAccessFile raf = new RandomAccessFile(f, write ? "rw" : "r"); FileChannel ch = raf.getChannel()) {
            while (SystemClock.elapsedRealtime() < end && n < lat.length) {
                long off = (Math.abs(rnd.nextLong()) % blocks) * 4096;
                b.clear();
                long a = System.nanoTime();
                if (write) {
                    ch.write(b, off);
                    if (n % 32 == 31) ch.force(false);
                } else {
                    ch.read(b, off);
                }
                lat[n++] = System.nanoTime() - a;
            }
            if (write) ch.force(false);
        }
        double s = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        long[] l = Arrays.copyOf(lat, n);
        Arrays.sort(l);
        JSONObject r = new JSONObject();
        Stats.put(r, "iops", n / s);
        Stats.put(r, "mb_s", n * 4096 / 1048576.0 / s);
        if (n > 0) {
            Stats.put(r, "p50_us", l[n / 2] / 1000.0);
            Stats.put(r, "p99_us", l[(int) (n * 0.99)] / 1000.0);
        }
        r.put("ops", n);
        if (write) r.put("fsync_every", 32);
        return r;
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "io");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) {
        }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }
}
