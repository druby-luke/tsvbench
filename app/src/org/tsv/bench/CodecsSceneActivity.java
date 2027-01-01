package org.tsv.bench;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.SystemClock;
import android.util.Range;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Video codecs: what the device offers and how fast its decoders really are.
 *   1. list: every codec from MediaCodecList (name, encoder or decoder, hardware or software, types, largest
 *      size, highest frame rate at 1080p and 720p).
 *   2. decode: every clip in the app's files dir under clips/ (the runner generates royalty-free test patterns with
 *      ffmpeg and pushes them: H.264, HEVC, VP8, VP9 at 720p/1080p) is decoded once per decoder that accepts its
 *      format, as fast as possible to a SurfaceView. Result per clip and decoder: frames, decoded fps, whether it
 *      keeps up with the clip's own frame rate, errors. Rendering to the screen caps the rate near the refresh
 *      rate, so "realtime" (fps >= clip fps) is the useful verdict, not the top speed.
 *   3. parallel (only with intent extra "codecs_parallel" N, 2 to 6; replaces step 2): every clip in its hardware decoder, first
 *      alone, then in 2 to N decoders at the same time, and at the end one clip of every kind together. Every picture's checksum is compared with the software decoder's
 *      (decoding is bit exact for these kinds), so a wrong or missing picture shows. A second pass without checksums gives the speed.
 *   4. paced (only with intent extra "codecs_paced" S; replaces step 2): every clip is played for S seconds at its own
 *      frame rate, once in the hardware and once in the software decoder. A picture that is ready more than one frame
 *      time after its moment is dropped ("late"); more than 250 ms behind counts as a stall and the clock moves on.
 *      "codecs_only" (part of a clip name) and "codecs_decoder" (hw or sw) narrow it down.
 * Without pushed clips only the list is made.
 */
public class CodecsSceneActivity extends SceneActivity implements SurfaceHolder.Callback {
    private static final long PER_DECODE_MS = 8000;
    private static final int CHECK_FRAMES = 40, SPEED_FRAMES = 110;
    private static final long PARALLEL_LIMIT_MS = 60000;
    private SurfaceView sv;
    private volatile android.view.Surface surface;
    private final JSONObject out = new JSONObject();
    private volatile String failure;

    @Override
    protected View createContent() {
        sv = new SurfaceView(this);
        sv.getHolder().addCallback(this);
        return sv;
    }

    @Override
    protected boolean readyOnCreate() { return false; }

    @Override
    public void surfaceCreated(SurfaceHolder h) { surface = h.getSurface(); sceneReady(); }

    @Override
    public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder h) { surface = null; }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() {
        int paced = getIntent().getIntExtra("codecs_paced", 0);
        if (paced > 0) return 300000 + 40000L * paced;
        return getIntent().getIntExtra("codecs_parallel", 0) >= 2 ? 900000 : 600000;
    }

    @Override
    protected void onMeasureStart() {
        new Thread(() -> {
            try {
                out.put("kind", "codecs");
                out.put("codecs", list());
                File dir = new File(getExternalFilesDir(null), "clips");
                File[] clips = dir.listFiles((d, n) -> n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv"));
                JSONArray dec = new JSONArray();
                inputSize = getIntent().getIntExtra("codecs_input_size", 0);
                int par = Math.min(6, getIntent().getIntExtra("codecs_parallel", 0));
                if (clips != null) Arrays.sort(clips);
                int paced = getIntent().getIntExtra("codecs_paced", 0);
                if (clips != null && paced > 0) {
                    paced(clips, paced, dec);
                    out.put("paced", dec);
                    dec = new JSONArray();
                } else if (clips != null && par < 1) {
                    for (File c : clips) for (JSONObject r : decodeAll(c)) dec.put(r);
                } else if (clips == null) {
                    out.put("note", "no clips pushed: codec list only");
                }
                out.put("decode", dec);
                if (par >= 1 && clips != null) {
                    JSONArray pa = new JSONArray();
                    parallel(clips, par, pa);
                    out.put("parallel", pa);
                }
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                main.post(this::endMeasureNow);
            }
        }, "tsvbench-codecs").start();
    }

    static boolean hardware(MediaCodecInfo ci) {
        if (Compat.SDK >= 29) return Compat.codecHardware(ci);
        String n = ci.getName().toLowerCase();
        return !(n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.contains(".sw."));
    }

    private JSONArray list() throws JSONException {
        JSONArray a = new JSONArray();
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            JSONObject o = new JSONObject().put("name", ci.getName()).put("encoder", ci.isEncoder())
                    .put("hardware", hardware(ci));
            JSONArray ts = new JSONArray();
            for (String t : ci.getSupportedTypes()) {
                JSONObject to = new JSONObject().put("type", t);
                try {
                    MediaCodecInfo.CodecCapabilities cc = ci.getCapabilitiesForType(t);
                    MediaCodecInfo.VideoCapabilities v = cc.getVideoCapabilities();
                    to.put("profiles", cc.profileLevels.length);
                    if (v != null) {
                        to.put("max_size", v.getSupportedWidths().getUpper() + "x" + v.getSupportedHeights().getUpper());
                        to.put("max_fps_1080p", fps(v, 1920, 1080));
                        to.put("max_fps_720p", fps(v, 1280, 720));
                    }
                } catch (Exception ignored) {
                }
                ts.put(to);
            }
            o.put("types", ts);
            a.put(o);
        }
        return a;
    }

    private static Object fps(MediaCodecInfo.VideoCapabilities v, int w, int h) {
        try {
            if (!v.isSizeSupported(w, h)) return JSONObject.NULL;
            Range<Double> r = v.getSupportedFrameRatesFor(w, h);
            return Math.round(r.getUpper());
        } catch (Exception e) {
            return JSONObject.NULL;
        }
    }

    /** By file descriptor: since Android 11 the media extractor process cannot open app-specific storage by path. */
    private static void setSource(MediaExtractor ex, File f) throws java.io.IOException {
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            ex.setDataSource(in.getFD());
        }
    }

    private java.util.List<JSONObject> decodeAll(File clip) throws JSONException {
        java.util.List<JSONObject> res = new java.util.ArrayList<>();
        MediaExtractor ex = new MediaExtractor();
        MediaFormat fmt = null;
        int track = -1;
        try {
            setSource(ex, clip);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                if (f.getString(MediaFormat.KEY_MIME).startsWith("video/")) { fmt = f; track = i; break; }
            }
        } catch (Exception e) {
            res.add(new JSONObject().put("clip", clip.getName()).put("error", "unreadable: " + e.getMessage()));
            ex.release();
            return res;
        }
        ex.release();
        if (fmt == null) return res;
        String mime = fmt.getString(MediaFormat.KEY_MIME);
        boolean any = false;
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (ci.isEncoder()) continue;
            boolean takes = false;
            for (String t : ci.getSupportedTypes()) takes |= t.equalsIgnoreCase(mime);
            if (!takes) continue;
            any = true;
            res.add(decode(clip, track, ci));
        }
        if (!any) res.add(new JSONObject().put("clip", clip.getName()).put("mime", mime).put("decoder", JSONObject.NULL)
                .put("error", "no decoder for " + mime));
        return res;
    }

    private JSONObject decode(File clip, int track, MediaCodecInfo ci) throws JSONException {
        JSONObject o = new JSONObject().put("clip", clip.getName()).put("decoder", ci.getName()).put("hardware", hardware(ci));
        MediaExtractor ex = new MediaExtractor();
        MediaCodec c = null;
        try {
            setSource(ex, clip);
            ex.selectTrack(track);
            MediaFormat f = ex.getTrackFormat(track);
            o.put("mime", f.getString(MediaFormat.KEY_MIME));
            o.put("size", f.getInteger(MediaFormat.KEY_WIDTH) + "x" + f.getInteger(MediaFormat.KEY_HEIGHT));
            int clipFps = f.containsKey(MediaFormat.KEY_FRAME_RATE) ? f.getInteger(MediaFormat.KEY_FRAME_RATE) : 30;
            o.put("clip_fps", clipFps);
            c = MediaCodec.createByCodecName(ci.getName());
            c.configure(f, surface, null, 0);
            c.start();
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long t0 = SystemClock.elapsedRealtime(), first = -1;
            int frames = 0;
            boolean inEos = false;
            while (SystemClock.elapsedRealtime() - t0 < PER_DECODE_MS) {
                if (!inEos) {
                    int ii = c.dequeueInputBuffer(5000);
                    if (ii >= 0) {
                        ByteBuffer b = c.getInputBuffer(ii);
                        int n = ex.readSampleData(b, 0);
                        if (n < 0) {
                            ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);   // loop the clip
                            n = ex.readSampleData(b, 0);
                        }
                        if (n < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                        else { c.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int oi = c.dequeueOutputBuffer(bi, 5000);
                if (oi >= 0) {
                    c.releaseOutputBuffer(oi, surface != null);
                    if (first < 0) first = SystemClock.elapsedRealtime();
                    else frames++;
                    if ((bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            long span = first < 0 ? 0 : SystemClock.elapsedRealtime() - first;
            o.put("frames", frames);
            o.put("first_frame_ms", first < 0 ? JSONObject.NULL : (Object) (first - t0));
            double fps = span > 0 ? frames * 1000.0 / span : 0;
            Stats.put(o, "fps", fps);
            o.put("realtime", fps >= clipFps * 0.97);
        } catch (Exception e) {
            o.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (c != null) { try { c.stop(); } catch (Exception ignored) { } c.release(); }
            ex.release();
        }
        return o;
    }

    private void paced(File[] clips, int seconds, JSONArray res) throws Exception {
        String only = getIntent().getStringExtra("codecs_only"), which = getIntent().getStringExtra("codecs_decoder");
        for (File clip : clips) {
            if (only != null && !clip.getName().contains(only)) continue;
            String m = mime(clip);
            if (m == null) continue;
            for (boolean hw : new boolean[] { true, false }) {
                if (which != null && !which.equals(hw ? "hw" : "sw")) continue;
                String name = decoder(m, hw);
                JSONObject o = new JSONObject().put("clip", clip.getName()).put("hardware", hw)
                        .put("decoder", name == null ? JSONObject.NULL : name);
                if (name != null) play(clip, name, seconds, o);
                res.put(o);
            }
        }
    }

    /** One clip in one decoder at the clip's own rate, looped for the given time. */
    private void play(File clip, String codec, int seconds, JSONObject o) throws JSONException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec c = null;
        try {
            setSource(ex, clip);
            int track = -1;
            for (int i = 0; i < ex.getTrackCount() && track < 0; i++)
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) track = i;
            ex.selectTrack(track);
            MediaFormat f = ex.getTrackFormat(track);
            int clipFps = f.containsKey(MediaFormat.KEY_FRAME_RATE) ? f.getInteger(MediaFormat.KEY_FRAME_RATE) : 30;
            long periodNs = 1_000_000_000L / clipFps, t0 = SystemClock.elapsedRealtime();
            o.put("clip_fps", clipFps);
            o.put("t_start_ms", t0);
            c = MediaCodec.createByCodecName(codec);
            c.configure(f, surface, null, 0);
            c.start();
            String render = getIntent().getStringExtra("codecs_render");   // ts (default), now, none
            MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
            long base = 0, first = -1, offsetUs = 0, lastUs = 0;
            int held = -1;   // picture waiting for its moment; the input keeps being fed meanwhile
            long heldPts = 0;
            int shown = 0, late = 0, stalls = 0, minutes = (seconds + 59) / 60;
            int[] shownMin = new int[minutes], lateMin = new int[minutes];
            JSONArray lateAt = new JSONArray();   // first late pictures: [picture number, ms behind]
            while (SystemClock.elapsedRealtime() - (first < 0 ? t0 : first) < seconds * 1000L) {
                if (first < 0 && SystemClock.elapsedRealtime() - t0 > 20000) throw new IllegalStateException("no picture in 20 s");
                for (int ii = c.dequeueInputBuffer(0); ii >= 0; ii = c.dequeueInputBuffer(0)) {
                    ByteBuffer b = c.getInputBuffer(ii);
                    int n = ex.readSampleData(b, 0);
                    if (n < 0) {
                        offsetUs = lastUs + periodNs / 1000;
                        ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
                        n = ex.readSampleData(b, 0);
                    }
                    if (n < 0) throw new IllegalStateException("empty clip");
                    long us = offsetUs + ex.getSampleTime();
                    lastUs = Math.max(lastUs, us);
                    c.queueInputBuffer(ii, 0, n, us, 0);
                    ex.advance();
                }
                if (held >= 0) {
                    if (System.nanoTime() < base + heldPts - periodNs) { Thread.sleep(1); continue; }
                    if ("now".equals(render)) c.releaseOutputBuffer(held, true);
                    else if ("none".equals(render)) c.releaseOutputBuffer(held, false);
                    else c.releaseOutputBuffer(held, base + heldPts);
                    held = -1;
                    continue;
                }
                int oi = c.dequeueOutputBuffer(bi, 2000);
                if (oi < 0) continue;
                long now = System.nanoTime(), pts = bi.presentationTimeUs * 1000;
                if (first < 0) {
                    first = SystemClock.elapsedRealtime();
                    base = now + 100_000_000L - pts;
                }
                int min = (int) Math.min(minutes - 1, (SystemClock.elapsedRealtime() - first) / 60000);
                long behind = now - (base + pts);
                if (behind > 250_000_000L) { stalls++; base += behind; }
                if (behind > periodNs) {
                    if (lateAt.length() < 40) lateAt.put(new JSONArray().put(shown + late).put(behind / 1_000_000));
                    late++; lateMin[min]++;
                    c.releaseOutputBuffer(oi, false);
                } else {
                    held = oi;
                    heldPts = pts;
                    shown++; shownMin[min]++;
                }
            }
            long end = SystemClock.elapsedRealtime();
            o.put("t_end_ms", end);
            o.put("first_frame_ms", first < 0 ? JSONObject.NULL : (Object) (first - t0));
            o.put("shown", shown).put("late", late).put("stalls", stalls);
            Stats.put(o, "late_pct", shown + late > 0 ? late * 100.0 / (shown + late) : 100);
            Stats.put(o, "fps_shown", first > 0 && end > first ? shown * 1000.0 / (end - first) : 0);
            JSONArray sm = new JSONArray(), lm = new JSONArray();
            for (int i = 0; i < minutes; i++) { sm.put(shownMin[i]); lm.put(lateMin[i]); }
            o.put("shown_per_min", sm).put("late_per_min", lm).put("late_at", lateAt);
        } catch (Exception e) {
            o.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (c != null) { try { c.stop(); } catch (Exception ignored) { } c.release(); }
            ex.release();
        }
    }

    /** max-input-size for the hardware decoders of the parallel test: 0 as the clip says, -1 left out, else this value. */
    private static volatile int inputSize;

    /** One decoder run without a surface. With check: checksum of every picture by timestamp; without: speed only. */
    private static final class Run extends Thread {
        final File clip; final String codec; final boolean check; final int maxFrames;
        final java.util.concurrent.CyclicBarrier gate;
        final java.util.TreeMap<Long, Long> sums = new java.util.TreeMap<>();
        int frames, biggest, hint = -1, capacity; long startMs = -1, spanMs; volatile String error;

        Run(File clip, String codec, boolean check, java.util.concurrent.CyclicBarrier gate) {
            super("tsvbench-parallel");
            this.clip = clip; this.codec = codec; this.check = check; this.gate = gate;
            this.maxFrames = check ? CHECK_FRAMES : SPEED_FRAMES;
        }

        @Override
        public void run() {
            MediaExtractor ex = new MediaExtractor();
            MediaCodec c = null;
            boolean waited = false;
            try {
                setSource(ex, clip);
                int track = -1;
                for (int i = 0; i < ex.getTrackCount() && track < 0; i++)
                    if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME).startsWith("video/")) track = i;
                ex.selectTrack(track);
                MediaFormat f = ex.getTrackFormat(track);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                long t0 = SystemClock.elapsedRealtime();
                c = MediaCodec.createByCodecName(codec);
                if (inputSize != 0 && hardware(c.getCodecInfo())) {
                    if (inputSize < 0) f.removeKey(MediaFormat.KEY_MAX_INPUT_SIZE);
                    else f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, inputSize);
                }
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) hint = f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                c.configure(f, null, null, 0);
                c.start();
                startMs = SystemClock.elapsedRealtime() - t0;
                waited = true;
                gate.await(20, java.util.concurrent.TimeUnit.SECONDS);   // all decoders exist before the first picture
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                long begin = SystemClock.elapsedRealtime();
                int fed = 0;
                boolean inEos = false, done = false;
                while (!done) {
                    if (SystemClock.elapsedRealtime() - begin > PARALLEL_LIMIT_MS) throw new IllegalStateException("time limit");
                    if (!inEos) {
                        int ii = c.dequeueInputBuffer(2000);
                        if (ii >= 0) {
                            ByteBuffer b = c.getInputBuffer(ii);
                            capacity = b.capacity();
                            long need = fed < maxFrames ? ex.getSampleSize() : -1;
                            if (need > capacity) throw new IllegalStateException("picture of " + need + " bytes, input buffer of " + capacity);
                            int n = need >= 0 ? ex.readSampleData(b, 0) : -1;
                            if (n < 0) { c.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inEos = true; }
                            else { biggest = Math.max(biggest, n); c.queueInputBuffer(ii, 0, n, ex.getSampleTime(), 0); ex.advance(); fed++; }
                        }
                    }
                    int oi = c.dequeueOutputBuffer(bi, 2000);
                    if (oi < 0) continue;
                    if (bi.size > 0) {
                        frames++;
                        if (check) {
                            android.media.Image im = c.getOutputImage(oi);
                            if (im == null) throw new IllegalStateException("no image");
                            sums.put(bi.presentationTimeUs, sum(im));
                            im.close();
                        }
                    }
                    done = (bi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    c.releaseOutputBuffer(oi, false);
                }
                spanMs = SystemClock.elapsedRealtime() - begin;
            } catch (Throwable t) {
                error = t.getClass().getSimpleName() + ": " + t.getMessage();
                if (!waited) gate.reset();
            } finally {
                if (c != null) { try { c.stop(); } catch (Exception ignored) { } c.release(); }
                ex.release();
            }
        }

        /** CRC over the visible part of Y, U and V, independent of stride and of planar or interleaved chroma. */
        private static long sum(android.media.Image im) {
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            android.graphics.Rect r = im.getCropRect();
            for (int p = 0; p < 3; p++) {
                android.media.Image.Plane pl = im.getPlanes()[p];
                ByteBuffer b = pl.getBuffer();
                int sh = p == 0 ? 0 : 1, w = r.width() >> sh, h = r.height() >> sh, ps = pl.getPixelStride();
                byte[] raw = new byte[(w - 1) * ps + 1], row = new byte[w];
                for (int y = 0; y < h; y++) {
                    b.position(((r.top >> sh) + y) * pl.getRowStride() + (r.left >> sh) * ps);
                    b.get(raw, 0, raw.length);
                    if (ps == 1) { crc.update(raw, 0, w); continue; }
                    for (int x = 0; x < w; x++) row[x] = raw[x * ps];
                    crc.update(row, 0, w);
                }
            }
            return crc.getValue();
        }
    }

    /** Decodes all clips at the same time, each with its own decoder. */
    private static java.util.List<Run> runs(java.util.List<File> clips, java.util.List<String> codecs, boolean check)
            throws InterruptedException {
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(clips.size());
        java.util.List<Run> l = new java.util.ArrayList<>();
        for (int i = 0; i < clips.size(); i++) { Run r = new Run(clips.get(i), codecs.get(i), check, gate); l.add(r); r.start(); }
        for (Run r : l) r.join();
        return l;
    }

    private static String mime(File clip) {
        MediaExtractor ex = new MediaExtractor();
        try {
            setSource(ex, clip);
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (m.startsWith("video/")) return m;
            }
        } catch (Exception ignored) {
        } finally {
            ex.release();
        }
        return null;
    }

    private static String decoder(String mime, boolean hw) {
        for (MediaCodecInfo ci : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (ci.isEncoder() || hardware(ci) != hw) continue;
            for (String t : ci.getSupportedTypes()) if (t.equalsIgnoreCase(mime)) return ci.getName();
        }
        return null;
    }

    private static Run reference(File clip) throws InterruptedException {
        String m = mime(clip), sw = decoder(m, false);
        return runs(java.util.Collections.singletonList(clip),
                java.util.Collections.singletonList(sw != null ? sw : decoder(m, true)), true).get(0);
    }

    private static JSONObject compare(String name, java.util.List<File> clips, java.util.List<Run> refs) throws Exception {
        java.util.List<String> hw = new java.util.ArrayList<>();
        for (File c : clips) hw.add(decoder(mime(c), true));
        int wrong = 0, missing = 0, big = 0, total = 0;
        JSONArray err = new JSONArray(), fps = new JSONArray(), start = new JSONArray();
        java.util.List<Run> got = runs(clips, hw, true);
        for (int i = 0; i < got.size(); i++) {
            Run r = got.get(i), ref = refs.get(i);
            total += ref.sums.size();
            for (java.util.Map.Entry<Long, Long> e : ref.sums.entrySet()) {
                Long v = r.sums.get(e.getKey());
                if (v == null) missing++; else if (!v.equals(e.getValue())) wrong++;
            }
            big = Math.max(big, r.biggest);
            if (r.error != null) err.put("check: " + r.error);
            if (ref.error != null) err.put("reference: " + ref.error);
        }
        for (Run r : runs(clips, hw, false)) {
            fps.put(r.spanMs > 0 ? Math.round(r.frames * 1000.0 / r.spanMs) : 0);
            start.put(r.startMs);
            if (r.error != null) err.put("speed: " + r.error);
        }
        return new JSONObject().put("clip", name).put("decoders", clips.size()).put("decoder", new JSONArray(hw))
                .put("reference", refs.get(0).codec).put("pictures", total).put("wrong_frames", wrong)
                .put("missing_frames", missing).put("biggest_input", big)
                .put("input_hint", got.get(0).hint).put("input_capacity", got.get(0).capacity).put("fps_each", fps).put("start_ms", start)
                .put("errors", err);
    }

    private void parallel(File[] clips, int max, JSONArray res) throws Exception {
        java.util.Map<String, File> kinds = new java.util.TreeMap<>();
        java.util.Map<File, Run> refs = new java.util.HashMap<>();
        for (File c : clips) {
            String m = mime(c);
            if (m == null || decoder(m, true) == null) {
                res.put(new JSONObject().put("clip", c.getName()).put("error", "no hardware decoder for " + m));
                continue;
            }
            Run ref = reference(c);
            refs.put(c, ref);
            if (!kinds.containsKey(m)) kinds.put(m, c);
            for (int n = 1; n <= max; n++)
                res.put(compare(c.getName(), java.util.Collections.nCopies(n, c), java.util.Collections.nCopies(n, ref)));
        }
        if (kinds.size() < 2) return;
        java.util.List<File> mix = new java.util.ArrayList<>(kinds.values());   // one clip of every kind at once
        if (mix.size() > max) mix = mix.subList(0, max);
        java.util.List<Run> mr = new java.util.ArrayList<>();
        for (File c : mix) mr.add(refs.get(c));
        res.put(compare("mix of " + mix.size() + " kinds", mix, mr));
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "codecs");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) {
        }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }
}
