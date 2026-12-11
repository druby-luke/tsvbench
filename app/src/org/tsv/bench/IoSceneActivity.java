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
 * Storage speed in the app's internal files dir (the filesystem stack apps use: FBE, f2fs/ext4, eMMC/UFS; not the
 * emulated/FUSE/sdcardfs path of external storage). A 256 MiB file is written sequentially (1 MiB blocks, fsync at
 * the end), then read sequentially, then read at random 4 KiB offsets with 1, 4 and 8 reads in flight, then written
 * at random 4 KiB offsets (fsync every 32). Random steps walk a shuffled list of all 65536 blocks, so no block is
 * read twice in a step (a repeated offset is served from RAM and says nothing about the storage); a step ends after
 * one full pass or `step` seconds (duration / 4, at most 20 s). Before each read step the app logs "IO drop-caches"
 * and waits 3 s: the runner drops the page cache then (needs root) and records whether it could. Reads faster than
 * 50 us cannot come from flash and are counted as cache hits (hit_share). Reports MB/s, IOPS, p50/p99 latency.
 * The file is deleted at the end.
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
    protected long extraTimeoutMs() { return 6 * 20000L + 150000L; }

    @Override
    protected void onMeasureStart() {
        final long step = Math.min(20000L, Math.max(3000L, durationMs / 4L));
        new Thread(() -> {
            File f = new File(getFilesDir(), "storage-test.bin");
            try {
                out.put("kind", "io");
                out.put("file_mb", FILE >> 20);
                out.put("dir", "internal");
                out.put("io_version", 2);
                out.put("step_ms", step);
                out.put("free_mb_before", f.getParentFile().getUsableSpace() >> 20);
                if (f.getParentFile().getUsableSpace() < FILE * 2) throw new IllegalStateException("not enough free space");
                show("sequential write");
                out.put("seq_write", seqWrite(f));
                drop();
                show("sequential read");
                out.put("seq_read", seqRead(f, step));
                drop();
                show("random 4 KiB read QD1");
                out.put("rand_read", random(f, step, false, 1));
                drop();
                show("random 4 KiB read QD4");
                out.put("rand_read_qd4", random(f, step, false, 4));
                drop();
                show("random 4 KiB read QD8");
                out.put("rand_read_qd8", random(f, step, false, 8));
                show("random 4 KiB write");
                out.put("rand_write", random(f, step, true, 1));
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

    /** Random 4 KiB reads or writes over a shuffled list of all blocks (no block twice); qd threads share the list. */
    private static JSONObject random(File f, long stepMs, boolean write, int qd) throws Exception {
        final int blocks = (int) (FILE / 4096);
        final int[] order = new int[blocks];
        for (int i = 0; i < blocks; i++) order[i] = i;
        Random rnd = new Random(2 + qd);
        for (int i = blocks - 1; i > 0; i--) { int j = rnd.nextInt(i + 1); int t = order[i]; order[i] = order[j]; order[j] = t; }
        final long[][] lat = new long[qd][blocks / qd + 1];
        final int[] cnt = new int[qd];
        final long t0 = SystemClock.elapsedRealtimeNanos(), end = SystemClock.elapsedRealtime() + stepMs;
        final Throwable[] err = new Throwable[1];
        Thread[] th = new Thread[qd];
        for (int k = 0; k < qd; k++) {
            final int id = k;
            th[k] = new Thread(() -> {
                ByteBuffer b = ByteBuffer.allocateDirect(4096);
                try (RandomAccessFile raf = new RandomAccessFile(f, write ? "rw" : "r"); FileChannel ch = raf.getChannel()) {
                    int n = 0;
                    for (int i = id; i < blocks && SystemClock.elapsedRealtime() < end; i += qd) {
                        long off = (long) order[i] * 4096;
                        b.clear();
                        long a = System.nanoTime();
                        if (write) {
                            ch.write(b, off);
                            if (n % 32 == 31) ch.force(false);
                        } else {
                            ch.read(b, off);
                        }
                        lat[id][n++] = System.nanoTime() - a;
                    }
                    if (write) ch.force(false);
                    cnt[id] = n;
                } catch (Throwable t) {
                    err[0] = t;
                }
            }, "tsvbench-io-" + k);
            th[k].start();
        }
        for (Thread t : th) t.join();
        if (err[0] != null) throw new Exception(err[0]);
        double s = (SystemClock.elapsedRealtimeNanos() - t0) / 1e9;
        int n = 0;
        for (int c : cnt) n += c;
        long[] l = new long[n];
        int o = 0, hits = 0;
        for (int k = 0; k < qd; k++) {
            System.arraycopy(lat[k], 0, l, o, cnt[k]);
            o += cnt[k];
        }
        Arrays.sort(l);
        for (long v : l) if (v < 50000L) hits++;
        JSONObject r = new JSONObject();
        Stats.put(r, "iops", n / s);
        Stats.put(r, "mb_s", n * 4096 / 1048576.0 / s);
        if (n > 0) {
            Stats.put(r, "p50_us", l[n / 2] / 1000.0);
            Stats.put(r, "p99_us", l[(int) (n * 0.99)] / 1000.0);
            if (!write) Stats.put(r, "hit_share", hits / (double) n);
        }
        r.put("ops", n);
        r.put("qd", qd);
        r.put("pass_complete", n >= blocks);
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
