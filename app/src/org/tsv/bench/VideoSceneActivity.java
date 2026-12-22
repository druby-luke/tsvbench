package org.tsv.bench;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Scene 6: H.264 playback to a SurfaceView. Nothing is bundled or downloaded. Before the
 * warm-up, a 3 s 1280x720@30 clip is generated in memory, then decoded in a loop (default
 * video/avc decoder) and released to the SurfaceView with presentation timestamps.
 *
 * Clip generation is bounded and has two paths, each in its own thread with a time budget:
 *   1. "yuv":     synthetic YUV frames written into the encoder's input Images/ByteBuffers
 *                 (COLOR_FormatYUV420Flexible; no GPU and no input surface involved)
 *   2. "surface": frames drawn with a Canvas into the encoder's input surface
 * A stuck attempt is abandoned (its codec released from another thread) and the next one is
 * tried. If all fail, the scene ends with an "error" naming the path and step.
 */
public class VideoSceneActivity extends SceneActivity implements SurfaceHolder.Callback {
    private static final String MIME = "video/avc";
    private static final int W = 1280, H = 720, FPS = 30, FRAMES = 90;
    private static final long FRAME_US = 1_000_000L / FPS;
    private static final long YUV_BUDGET_MS = 12_000, SURFACE_BUDGET_MS = 8_000;
    private static final long DECODER_START_MS = 5_000;

    private final HandlerThread codecThread = new HandlerThread("TsvBench-codec");
    private Handler ch;
    private Surface surface;
    private volatile Attempt clip;          // the attempt whose output is used
    private final List<Attempt> attempts = new ArrayList<>();
    private volatile boolean prepared;
    private volatile String decoderStep = "not started";
    private volatile boolean decoderStarted;
    private String decoderName = "?";
    private long prepMs;

    // Codec thread only.
    private MediaCodec dec;
    private long baseNs;
    private long inputCount;
    private final ArrayDeque<long[]> pending = new ArrayDeque<>();
    private boolean counting;
    private int decoded, queuedRender, droppedLate, rendered;
    private long lastRenderNs;
    private final Stats.FloatList renderIv = new Stats.FloatList();
    private volatile boolean released;

    /** One clip-generation attempt. Its fields are only trusted if it finished in time. */
    private static final class Attempt {
        final String path;
        volatile String step = "start";
        volatile String codecName = "?";
        volatile MediaCodec codec;
        volatile Surface input;
        volatile boolean abandoned;
        final List<byte[]> samples = new ArrayList<>();
        MediaFormat format;
        String error;
        String note;
        long ms;

        Attempt(String path) { this.path = path; }

        JSONObject json() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("path", path);
            o.put("codec", codecName);
            o.put("step", step);
            o.put("ms", ms);
            synchronized (samples) { o.put("samples", samples.size()); }
            if (error != null) o.put("error", error);
            if (note != null) o.put("note", note);
            return o;
        }
    }

    private interface Encoder {
        void run(Attempt a) throws Exception;
    }

    @Override
    protected boolean readyOnCreate() { return false; }

    @Override
    protected long extraTimeoutMs() { return YUV_BUDGET_MS + SURFACE_BUDGET_MS + DECODER_START_MS; }

    @Override
    protected View createContent() {
        codecThread.start();
        ch = new Handler(codecThread.getLooper());
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        SurfaceView sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        int w = getResources().getDisplayMetrics().widthPixels;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, w * H / W);
        lp.gravity = Gravity.CENTER;
        root.addView(sv, lp);
        Thread t = new Thread(this::prepare, "TsvBench-prep");
        t.setDaemon(true);
        t.start();
        return root;
    }

    // ---- clip generation -------------------------------------------------------------

    private void prepare() {
        long t0 = SystemClock.elapsedRealtime();
        Attempt ok = runAttempt("yuv", YUV_BUDGET_MS, this::encodeYuv);
        if (ok == null && !isFinishing()) ok = runAttempt("surface", SURFACE_BUDGET_MS, this::encodeSurface);
        prepMs = SystemClock.elapsedRealtime() - t0;
        if (ok == null) {
            StringBuilder sb = new StringBuilder("clip generation failed:");
            synchronized (attempts) {
                for (Attempt a : attempts) sb.append(' ').append(a.path).append('(')
                        .append(a.codecName).append(") at ").append(a.step).append(": ")
                        .append(a.error).append(';');
            }
            final String msg = sb.toString();
            main.post(() -> fail(msg));
            return;
        }
        clip = ok;
        prepared = true;
        main.post(this::maybeStart);
    }

    /** Runs one encoder path on its own thread; returns it if it produced a usable clip in time. */
    private Attempt runAttempt(String path, long budgetMs, Encoder enc) {
        final Attempt a = new Attempt(path);
        synchronized (attempts) { attempts.add(a); }
        long t0 = SystemClock.elapsedRealtime();
        Thread t = new Thread(() -> {
            try {
                enc.run(a);
            } catch (Throwable e) {
                a.error = e.toString();
                Log.w(Bench.TAG, "video " + path + " failed at " + a.step, e);
            } finally {
                MediaCodec c = a.codec;
                if (c != null && !a.abandoned) {
                    try { c.stop(); } catch (Exception ignored) { }
                    try { c.release(); } catch (Exception ignored) { }
                }
                Surface s = a.input;
                if (s != null && !a.abandoned) s.release();
            }
        }, "TsvBench-enc-" + path);
        t.setDaemon(true);
        t.start();
        try {
            t.join(budgetMs);
        } catch (InterruptedException ignored) {
        }
        a.ms = SystemClock.elapsedRealtime() - t0;
        if (t.isAlive()) {
            a.abandoned = true;
            a.error = "timeout after " + budgetMs + " ms";
            Log.w(Bench.TAG, "video " + path + " stuck at step " + a.step + ", abandoning");
            t.interrupt();
            // Releasing may unblock the stuck thread; never wait for it here.
            final MediaCodec c = a.codec;
            if (c != null) {
                Thread r = new Thread(() -> {
                    try { c.release(); } catch (Exception ignored) { }
                }, "TsvBench-enc-release");
                r.setDaemon(true);
                r.start();
            }
            return null;
        }
        if (a.error != null) return null;
        if (a.format == null) { a.error = "no output format"; return null; }
        synchronized (a.samples) {
            if (a.samples.size() < FPS) { a.error = "only " + a.samples.size() + " samples"; return null; }
        }
        return a;
    }

    private static MediaFormat encoderFormat(int colorFormat) {
        MediaFormat f = MediaFormat.createVideoFormat(MIME, W, H);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
        f.setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        return f;
    }

    private static MediaCodec createEncoder(Attempt a) throws Exception {
        a.step = "create encoder";
        MediaCodec c;
        try {
            c = MediaCodec.createByCodecName("c2.android.avc.encoder");
        } catch (Exception e) {
            c = MediaCodec.createEncoderByType(MIME);
        }
        a.codec = c;
        a.codecName = c.getName();
        return c;
    }

    /** Stores one encoder output buffer; returns true at end of stream. */
    private static boolean takeOutput(Attempt a, MediaCodec c, int idx, MediaCodec.BufferInfo bi) {
        ByteBuffer b = c.getOutputBuffer(idx);
        if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bi.size > 0 && b != null) {
            byte[] d = new byte[bi.size];
            b.position(bi.offset);
            b.get(d);
            synchronized (a.samples) { a.samples.add(d); }
        }
        c.releaseOutputBuffer(idx, false);
        return (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
    }

    /** Path 1: synthetic YUV frames via ByteBuffer/Image input, fully non-blocking loop. */
    private void encodeYuv(Attempt a) throws Exception {
        MediaCodec c = createEncoder(a);
        a.step = "configure";
        c.configure(encoderFormat(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible),
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        a.step = "start";
        c.start();
        long deadline = SystemClock.elapsedRealtime() + YUV_BUDGET_MS - 1000;
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        byte[] row = new byte[W + 512];
        for (int i = 0; i < row.length; i++) row[i] = (byte) (40 + ((i * 3) & 0x7F) + ((i / 64) % 2) * 60);
        byte[] white = new byte[200];
        java.util.Arrays.fill(white, (byte) 235);
        int frame = 0;
        boolean inputDone = false;
        while (!a.abandoned) {
            if (SystemClock.elapsedRealtime() > deadline) {
                synchronized (a.samples) {
                    if (a.format != null && a.samples.size() >= FPS) {
                        a.note = "no end-of-stream from encoder, used " + a.samples.size() + " samples";
                        return;
                    }
                }
                throw new IllegalStateException("encode loop deadline (frame " + frame + ")");
            }
            if (!inputDone) {
                a.step = "dequeue input " + frame;
                int ii = c.dequeueInputBuffer(5_000);
                if (ii >= 0) {
                    if (frame < FRAMES) {
                        a.step = "fill " + frame;
                        int size = fillYuv(c, ii, frame, row, white);
                        c.queueInputBuffer(ii, 0, size, frame * FRAME_US, 0);
                        frame++;
                    } else {
                        c.queueInputBuffer(ii, 0, 0, frame * FRAME_US,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    }
                }
            }
            a.step = "dequeue output (in " + frame + ")";
            int oi = c.dequeueOutputBuffer(bi, 5_000);
            if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                a.format = c.getOutputFormat();
            } else if (oi >= 0) {
                if (takeOutput(a, c, oi, bi)) {
                    a.step = "done";
                    return;
                }
            }
        }
    }

    /** Writes one frame (moving stripes, a moving white box, slowly changing chroma). */
    private static int fillYuv(MediaCodec c, int idx, int frame, byte[] row, byte[] white) {
        int shift = (frame * 6) % 256;
        int bx = (frame * 14) % (W - white.length), by = 200;
        byte u = (byte) (128 + 40 * Math.sin(frame * 0.07)), v = (byte) (128 + 40 * Math.cos(frame * 0.05));
        Image img = c.getInputImage(idx);
        if (img != null) {
            Image.Plane[] pl = img.getPlanes();
            ByteBuffer yb = pl[0].getBuffer();
            int rs = pl[0].getRowStride(), ps = pl[0].getPixelStride();
            for (int y = 0; y < H; y++) {
                int off = (shift + y / 3) % 256;
                if (ps == 1) {
                    yb.position(y * rs);
                    yb.put(row, off, W);
                    if (y >= by && y < by + 200) {
                        yb.position(y * rs + bx);
                        yb.put(white, 0, white.length);
                    }
                } else {
                    for (int x = 0; x < W; x++) {
                        boolean box = y >= by && y < by + 200 && x >= bx && x < bx + white.length;
                        yb.put(y * rs + x * ps, box ? (byte) 235 : row[off + x]);
                    }
                }
            }
            for (int p = 1; p <= 2; p++) {
                ByteBuffer b = pl[p].getBuffer();
                int crs = pl[p].getRowStride(), cps = pl[p].getPixelStride();
                byte val = p == 1 ? u : v;
                for (int y = 0; y < H / 2; y++) {
                    for (int x = 0; x < W / 2; x++) b.put(y * crs + x * cps, val);
                }
            }
            return W * H * 3 / 2;
        }
        // No Image view: plain I420 in the ByteBuffer.
        ByteBuffer b = c.getInputBuffer(idx);
        b.clear();
        for (int y = 0; y < H; y++) {
            int off = (shift + y / 3) % 256;
            int start = b.position();
            b.put(row, off, W);
            if (y >= by && y < by + 200) {
                b.position(start + bx);
                b.put(white, 0, white.length);
                b.position(start + W);
            }
        }
        byte[] crow = new byte[W / 2];
        for (int p = 0; p < 2; p++) {
            java.util.Arrays.fill(crow, p == 0 ? u : v);
            for (int y = 0; y < H / 2; y++) b.put(crow);
        }
        return W * H * 3 / 2;
    }

    /** Path 2: Canvas drawing into the encoder's input surface (the v1 path). */
    private void encodeSurface(Attempt a) throws Exception {
        MediaCodec c = createEncoder(a);
        a.step = "configure";
        c.configure(encoderFormat(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface),
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        a.step = "create input surface";
        Surface in = c.createInputSurface();
        a.input = in;
        a.step = "start";
        c.start();
        final Exception[] drainErr = {null};
        final boolean[] eos = {false};
        final boolean[] stopDrain = {false};
        Thread drain = new Thread(() -> {
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            try {
                while (!a.abandoned && !stopDrain[0]) {
                    int idx = c.dequeueOutputBuffer(bi, 10_000);
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        a.format = c.getOutputFormat();
                    } else if (idx >= 0 && takeOutput(a, c, idx, bi)) {
                        eos[0] = true;
                        break;
                    }
                }
            } catch (Exception e) {
                drainErr[0] = e;
            }
        }, "TsvBench-drain");
        drain.setDaemon(true);
        drain.start();
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Paint bg = new Paint();
        for (int i = 0; i < FRAMES && !a.abandoned; i++) {
            a.step = "lock canvas " + i;
            Canvas cv;
            try {
                cv = in.lockHardwareCanvas();
            } catch (RuntimeException e) {
                cv = in.lockCanvas(null);
            }
            a.step = "draw " + i;
            float t = i / (float) FPS;
            bg.setShader(new LinearGradient(0, 0, W, H, 0xFF203040 + (i % 60) * 2,
                    0xFF402030, Shader.TileMode.MIRROR));
            cv.drawRect(0, 0, W, H, bg);
            for (int k = 0; k < 24; k++) {
                p.setColor(PALETTE[k % PALETTE.length]);
                float x = (float) (W / 2 + (W / 2.4) * Math.sin(t * (0.7 + k * 0.13) + k));
                float y = (float) (H / 2 + (H / 2.4) * Math.cos(t * (0.9 + k * 0.11) + k * 2));
                cv.drawCircle(x, y, 30 + (k % 5) * 10, p);
            }
            p.setColor(0xFFFFFFFF);
            p.setTextSize(64);
            cv.drawText("TsvBench frame " + i, 40, 90, p);
            a.step = "post " + i;
            in.unlockCanvasAndPost(cv);
        }
        a.step = "signal end of stream";
        c.signalEndOfInputStream();
        a.step = "drain";
        drain.join(3_000);
        if (drainErr[0] != null) throw drainErr[0];
        if (!eos[0]) {
            stopDrain[0] = true;
            drain.join(500);
            int got;
            synchronized (a.samples) { got = a.samples.size(); }
            if (a.format != null && got >= FPS) {
                a.note = "no end-of-stream from encoder, used " + got + " samples";
                return;
            }
            throw new IllegalStateException("no end-of-stream after drain (" + got + " samples)");
        }
        a.step = "done";
    }

    // ---- playback --------------------------------------------------------------------

    @Override public void surfaceCreated(SurfaceHolder h) {
        surface = h.getSurface();
        maybeStart();
    }

    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        stopDecoder();
        surface = null;
    }

    private final Runnable decoderTimeout = () -> {
        if (!decoderStarted) fail("decoder start timeout at step: " + decoderStep);
    };

    private void maybeStart() {
        if (!prepared || surface == null || isFinishing()) return;
        final Surface s = surface;
        main.removeCallbacks(decoderTimeout);
        main.postDelayed(decoderTimeout, DECODER_START_MS);
        ch.post(() -> {
            if (dec != null || released) return;
            try {
                startDecoder(s);
                decoderStarted = true;
                main.post(() -> {
                    main.removeCallbacks(decoderTimeout);
                    sceneReady();
                });
            } catch (Exception e) {
                Log.w(Bench.TAG, "decoder start failed", e);
                final String msg = "decoder start failed at " + decoderStep + ": " + e;
                main.post(() -> fail(msg));
            }
        });
    }

    private void startDecoder(Surface s) throws Exception {
        final Attempt a = clip;
        MediaFormat df = MediaFormat.createVideoFormat(MIME, W, H);
        if (a.format.containsKey("csd-0")) df.setByteBuffer("csd-0", a.format.getByteBuffer("csd-0"));
        if (a.format.containsKey("csd-1")) df.setByteBuffer("csd-1", a.format.getByteBuffer("csd-1"));
        decoderStep = "create decoder";
        dec = MediaCodec.createDecoderByType(MIME);
        decoderName = dec.getName();
        final List<byte[]> samples;
        synchronized (a.samples) { samples = new ArrayList<>(a.samples); }
        final int n = samples.size();
        dec.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(MediaCodec c, int idx) {
                if (released) return;
                int k = (int) (inputCount % n);
                byte[] d = samples.get(k);
                ByteBuffer b = c.getInputBuffer(idx);
                b.clear();
                b.put(d);
                c.queueInputBuffer(idx, 0, d.length, inputCount * FRAME_US,
                        k == 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                inputCount++;
            }

            @Override
            public void onOutputBufferAvailable(MediaCodec c, int idx, MediaCodec.BufferInfo info) {
                if (released) return;
                if (counting) decoded++;
                pending.add(new long[] {idx, info.presentationTimeUs});
                pump();
            }

            @Override
            public void onError(MediaCodec c, MediaCodec.CodecException e) {
                Log.w(Bench.TAG, "decoder error", e);
                final String msg = "decoder error: " + e.getDiagnosticInfo();
                main.post(() -> fail(msg));
            }

            @Override
            public void onOutputFormatChanged(MediaCodec c, MediaFormat f) {}
        }, ch);
        dec.setOnFrameRenderedListener((c, ptsUs, nanoTime) -> {
            if (!counting) return;
            rendered++;
            if (lastRenderNs != 0) renderIv.add((nanoTime - lastRenderNs) / 1e6f);
            lastRenderNs = nanoTime;
        }, ch);
        decoderStep = "configure decoder";
        dec.configure(df, s, null, 0);
        baseNs = System.nanoTime() + 150_000_000L;
        decoderStep = "start decoder";
        dec.start();
        decoderStep = "running";
        ch.post(pumpLoop);
    }

    private final Runnable pumpLoop = new Runnable() {
        @Override public void run() {
            if (released || dec == null) return;
            pump();
            ch.postDelayed(this, 4);
        }
    };

    /** Releases decoded frames ~2 vsyncs before they are due; drops ones already late. */
    private void pump() {
        long now = System.nanoTime();
        long periodNs = (long) (periodMs * 1e6);
        while (!pending.isEmpty()) {
            long[] head = pending.peek();
            long due = baseNs + head[1] * 1000L;
            if (due - now > 2 * periodNs) break;
            pending.poll();
            int idx = (int) head[0];
            try {
                if (now - due > periodNs) {
                    dec.releaseOutputBuffer(idx, false);
                    if (counting) droppedLate++;
                } else {
                    dec.releaseOutputBuffer(idx, due);
                    if (counting) queuedRender++;
                }
            } catch (IllegalStateException e) {
                return;
            }
        }
    }

    private void stopDecoder() {
        final CountDownLatch done = new CountDownLatch(1);
        ch.post(() -> {
            released = true;
            if (dec != null) {
                try { dec.stop(); } catch (Exception ignored) { }
                dec.release();
                dec = null;
            }
            pending.clear();
            done.countDown();
        });
        try { done.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
    }

    @Override
    protected void onMeasureStart() {
        ch.post(() -> {
            decoded = queuedRender = droppedLate = rendered = 0;
            lastRenderNs = 0;
            renderIv.clear();
            counting = true;
        });
    }

    @Override
    protected void onMeasureStop() {
        ch.post(() -> counting = false);
    }

    private void putPrep(JSONObject e) throws JSONException {
        Attempt a = clip;
        e.put("clip", W + "x" + H + "@" + FPS);
        e.put("prep_ms", prepMs);
        if (a != null) {
            e.put("source", a.path);
            e.put("encoder", a.codecName);
            synchronized (a.samples) { e.put("clip_frames", a.samples.size()); }
        }
        JSONArray arr = new JSONArray();
        synchronized (attempts) { for (Attempt x : attempts) arr.put(x.json()); }
        e.put("attempts", arr);
        e.put("decoder", decoderName);
        e.put("decoder_step", decoderStep);
    }

    @Override
    protected JSONObject failureExtras() {
        JSONObject e = new JSONObject();
        try { putPrep(e); } catch (JSONException ignored) { }
        return e;
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        // Give in-flight frames ~100 ms to report rendering before summarizing.
        ch.postDelayed(() -> {
            JSONObject e = new JSONObject();
            try {
                float secs = durationMs / 1000f;
                putPrep(e);
                Stats.put(e, "expected_frames", secs * FPS);
                e.put("decoded", decoded);
                e.put("queued_for_render", queuedRender);
                e.put("rendered", rendered);
                e.put("dropped_late", droppedLate);
                e.put("dropped_compositor", Math.max(0, queuedRender - rendered));
                // More frames than the clip has for this time: frames shown twice, or a counting window that is too long.
                e.put("extra_frames", Math.max(0, rendered - Math.round(secs * FPS)));
                Stats.put(e, "render_fps", rendered / secs);
                float[] iv = renderIv.sorted();
                e.put("render_interval_ms", Stats.summary(iv));
                int longIv = 0;
                for (float v : iv) if (v >= 1.5f * 1000f / FPS) longIv++;
                e.put("render_long_intervals", longIv);
            } catch (JSONException ignored) {
            }
            final int dcount = decoded, rcount = rendered;
            main.post(() -> {
                if (dcount == 0) noteError("decoder produced no frames (step: " + decoderStep + ")");
                else if (rcount == 0) noteError("decoded frames but none rendered");
            });
            cb.done(e);
        }, 100);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(decoderTimeout);
        stopDecoder();
        codecThread.quitSafely();
        super.onDestroy();
    }
}
