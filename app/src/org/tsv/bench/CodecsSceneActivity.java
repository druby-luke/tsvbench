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
 * Without pushed clips only the list is made.
 */
public class CodecsSceneActivity extends SceneActivity implements SurfaceHolder.Callback {
    private static final long PER_DECODE_MS = 8000;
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
    protected long extraTimeoutMs() { return 300000; }

    @Override
    protected void onMeasureStart() {
        new Thread(() -> {
            try {
                out.put("kind", "codecs");
                out.put("codecs", list());
                File dir = new File(getExternalFilesDir(null), "clips");
                File[] clips = dir.listFiles((d, n) -> n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv"));
                JSONArray dec = new JSONArray();
                if (clips != null) {
                    Arrays.sort(clips);
                    for (File c : clips) for (JSONObject r : decodeAll(c)) dec.put(r);
                } else {
                    out.put("note", "no clips pushed: codec list only");
                }
                out.put("decode", dec);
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
