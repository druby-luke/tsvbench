package org.tsv.bench;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Speaker and microphone, for wall panels that are also voice satellites. Needs RECORD_AUDIO (the runner
 * grants it with `pm grant`; from the launcher Android asks). Self-timed, about 40 s:
 *   1. per capture source (MIC, VOICE_RECOGNITION, VOICE_COMMUNICATION, CAMCORDER, UNPROCESSED) and channel
 *      count (mono, stereo): does it open, level of 3 s of room sound (dBFS RMS = noise floor in a quiet
 *      room), all-zero samples (muted: hardware mute switch, or silenced by another app), whether echo
 *      canceller / noise suppressor / AGC attach. Mono recordings are saved as WAV in the app's files dir
 *      (audio-<source>.wav) for listening and host-side analysis.
 *   2. tone: 1 kHz from the speaker for 1 s while MIC records: tone level and SNR against the noise floor.
 *   3. round trip: a short click; time from the moment it leaves the speaker path (AudioTrack.play) to the
 *      moment the microphone hears it, using the recorder's own timestamps. "warm" right after other sound,
 *      "cold" after COLD_GAP_MS of silence with a new output stream: cold - warm = extra delay or lost start
 *      of the first sound after silence (amplifier or audio HAL standby).
 * The speaker plays at the current media volume; nothing is changed in the system settings.
 */
public class AudioSceneActivity extends SceneActivity {
    private static final int RATE = 48000, COLD_GAP_MS = 5000;
    private static final int[] SOURCES = {MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION, MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.UNPROCESSED};
    private static final String[] NAMES = {"mic", "voice_recognition", "voice_communication", "camcorder", "unprocessed"};

    private TextView text;
    private volatile String rtMethod = "-";
    private final JSONObject out = new JSONObject();
    private volatile String failure;
    private Thread worker;

    @Override
    protected View createContent() {
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        text.setGravity(Gravity.CENTER);
        text.setText("audio: keep the room quiet");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return 90000; }

    @Override
    protected void onMeasureStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
            main.postDelayed(this::startWorker, 8000);   // time to answer the dialog; checked again below
            return;
        }
        startWorker();
    }

    private void startWorker() {
        worker = new Thread(() -> {
            try {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    throw new IllegalStateException("RECORD_AUDIO not granted (adb shell pm grant org.tsv.bench android.permission.RECORD_AUDIO)");
                out.put("kind", "audio");
                out.put("rate_hz", RATE);
                AudioManager am = getSystemService(AudioManager.class);
                out.put("media_volume", am.getStreamVolume(AudioManager.STREAM_MUSIC));
                out.put("media_volume_max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                out.put("other_recordings_active", am.getActiveRecordingConfigurations().size());
                out.put("effects_available", new JSONObject().put("aec", AcousticEchoCanceler.isAvailable())
                        .put("ns", NoiseSuppressor.isAvailable()).put("agc", AutomaticGainControl.isAvailable()));
                JSONArray srcs = new JSONArray();
                double micFloor = Double.NaN;
                boolean anySound = false;
                for (int i = 0; i < SOURCES.length; i++) {
                    for (int ch = 1; ch <= 2; ch++) {
                        show("recording " + NAMES[i] + (ch == 2 ? " stereo" : " mono"));
                        JSONObject r = probe(SOURCES[i], NAMES[i], ch);
                        srcs.put(r);
                        if (r.optBoolean("opened") && !r.optBoolean("all_zero")) anySound = true;
                        if (i == 0 && ch == 1) micFloor = r.optDouble("rms_dbfs", Double.NaN);
                    }
                }
                out.put("sources", srcs);
                out.put("muted", !anySound);
                if (!anySound) {
                    out.put("note", "every source delivered only zeros: microphone muted (hardware switch?) or silenced");
                    return;
                }
                show("tone 1 kHz");
                double tone = tone(1000, 1000);
                Stats.put(out, "tone_dbfs", tone);
                if (!Double.isNaN(micFloor)) Stats.put(out, "tone_snr_db", tone - micFloor);
                show("round trip, warm");
                Stats.put(out, "roundtrip_warm_ms", roundTrip(false));
                show("round trip after " + COLD_GAP_MS / 1000 + " s silence");
                Thread.sleep(COLD_GAP_MS);
                Stats.put(out, "roundtrip_cold_ms", roundTrip(true));
                double w = out.optDouble("roundtrip_warm_ms", Double.NaN), c = out.optDouble("roundtrip_cold_ms", Double.NaN);
                if (!Double.isNaN(w) && !Double.isNaN(c)) Stats.put(out, "cold_start_extra_ms", c - w);
                out.put("roundtrip_method", rtMethod);
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                main.post(this::endMeasureNow);
            }
        }, "tsvbench-audio");
        worker.start();
    }

    private void show(String s) { main.post(() -> text.setText("audio: " + s)); }

    private AudioRecord open(int source, int ch) {
        int cfg = ch == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        int min = AudioRecord.getMinBufferSize(RATE, cfg, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) return null;
        try {
            AudioRecord r = new AudioRecord(source, RATE, cfg, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, RATE));
            if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); return null; }
            return r;
        } catch (Exception e) {
            return null;
        }
    }

    private JSONObject probe(int source, String name, int ch) throws JSONException {
        JSONObject o = new JSONObject().put("source", name).put("channels", ch);
        AudioRecord r = open(source, ch);
        o.put("opened", r != null);
        if (r == null) return o;
        try {
            int sid = r.getAudioSessionId();
            o.put("aec_attached", attached(AcousticEchoCanceler.isAvailable() ? AcousticEchoCanceler.create(sid) : null));
            o.put("ns_attached", attached(NoiseSuppressor.isAvailable() ? NoiseSuppressor.create(sid) : null));
            o.put("agc_attached", attached(AutomaticGainControl.isAvailable() ? AutomaticGainControl.create(sid) : null));
            short[] buf = record(r, RATE * 3 * ch);
            long sum = 0; int peak = 0; boolean zero = true;
            int skip = RATE / 4 * ch;   // the first 250 ms often holds the capture path start-up
            for (int i = skip; i < buf.length; i++) {
                int v = Math.abs(buf[i]);
                sum += (long) v * v; if (v > peak) peak = v; if (v != 0) zero = false;
            }
            int n = Math.max(1, buf.length - skip);
            o.put("all_zero", zero);
            Stats.put(o, "rms_dbfs", zero ? -120 : 20 * Math.log10(Math.sqrt((double) sum / n) / 32768.0));
            Stats.put(o, "peak_dbfs", peak == 0 ? -120 : 20 * Math.log10(peak / 32768.0));
            if (ch == 1) o.put("wav", wav("audio-" + name + ".wav", buf));
        } finally {
            r.release();
        }
        return o;
    }

    private static boolean attached(android.media.audiofx.AudioEffect e) {
        if (e == null) return false;
        e.release();
        return true;
    }

    private static short[] record(AudioRecord r, int samples) {
        short[] buf = new short[samples];
        r.startRecording();
        int off = 0;
        while (off < samples) {
            int n = r.read(buf, off, Math.min(4096, samples - off));
            if (n <= 0) break;
            off += n;
        }
        r.stop();
        return buf;
    }

    private AudioTrack track(short[] pcm) {
        AudioTrack t = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, pcm.length * 2, AudioTrack.MODE_STATIC);
        t.write(pcm, 0, pcm.length);
        return t;
    }

    /** Plays a sine tone while MIC records; returns the RMS level (dBFS) of the middle of the tone. */
    private double tone(int hz, int ms) throws InterruptedException {
        short[] pcm = new short[RATE * ms / 1000];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (12000 * Math.sin(2 * Math.PI * hz * i / RATE));
        AudioRecord r = open(MediaRecorder.AudioSource.MIC, 1);
        if (r == null) return Double.NaN;
        AudioTrack t = track(pcm);
        final short[][] got = new short[1][];
        Thread rec = new Thread(() -> got[0] = record(r, RATE * (ms + 1000) / 1000));
        rec.start();
        Thread.sleep(300);
        t.play();
        rec.join();
        t.release();
        r.release();
        // the loudest 0.5 s window is the tone
        short[] b = got[0];
        int w = RATE / 2; double best = 0;
        for (int s = 0; s + w <= b.length; s += RATE / 20) {
            long sum = 0;
            for (int i = s; i < s + w; i++) sum += (long) b[i] * b[i];
            best = Math.max(best, Math.sqrt((double) sum / w));
        }
        return best == 0 ? -120 : 20 * Math.log10(best / 32768.0);
    }

    /**
     * One click (10 ms of 1 kHz) through a new AudioTrack while MIC records. The recorder's timestamp maps
     * a frame position to System.nanoTime, so detection time - play() time is the acoustic round trip.
     */
    private double roundTrip(boolean cold) throws InterruptedException {
        short[] pcm = new short[RATE / 2];   // a static buffer of 0.5 s: very short ones do not play on some HALs
        // 10 ms of 1 kHz: short enough to time, long and low enough for a small panel speaker to reproduce
        for (int i = 0; i < RATE / 100; i++) pcm[i] = (short) (24000 * Math.sin(2 * Math.PI * 1000 * i / RATE));
        AudioRecord r = open(MediaRecorder.AudioSource.MIC, 1);
        if (r == null) return Double.NaN;
        short[] buf = new short[RATE * 2];
        r.startRecording();
        // read 300 ms first: the input path is running and its timestamp valid before the click
        int off = 0;
        while (off < RATE * 3 / 10) { int n = r.read(buf, off, 1024); if (n <= 0) break; off += n; }
        AudioTimestamp ts = new AudioTimestamp();
        boolean haveTs = r.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS;
        AudioTrack t = track(pcm);
        long playNs = System.nanoTime();
        int offAtPlay = off;
        t.play();
        while (off < buf.length) { int n = r.read(buf, off, Math.min(1024, buf.length - off)); if (n <= 0) break; off += n; }
        r.stop();
        t.release();
        r.release();
        wav(cold ? "audio-roundtrip-cold.wav" : "audio-roundtrip-warm.wav", Arrays.copyOf(buf, off));   // to check by ear/eye
        // threshold: 6x the RMS of the 300 ms before play()
        // noise level from 0.1 to 0.3 s: the first samples can hold a full-scale pop of the capture path starting
        long sum = 0; int pre = RATE * 3 / 10, from = RATE / 10;
        for (int i = from; i < pre; i++) sum += (long) buf[i] * buf[i];
        double thr = Math.max(150, 5 * Math.sqrt((double) sum / (pre - from)));
        for (int i = pre; i < off; i++) {
            if (Math.abs(buf[i]) > thr) {
                if (haveTs) {
                    long frameNs = ts.nanoTime + (long) ((i - ts.framePosition) * 1e9 / RATE);
                    rtMethod = "timestamp";
                    return (frameNs - playNs) / 1e6;
                }
                // no capture timestamp (some HALs): frames between the read position at play() and the click.
                // Leaves out the capture buffering, so it is a lower bound.
                rtMethod = "read-position (lower bound)";
                return (i - offAtPlay) * 1000.0 / RATE;
            }
        }
        return Double.NaN;   // not heard (volume 0, muted, or too quiet)
    }

    private String wav(String name, short[] pcm) {
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        File f = new File(dir, name);
        ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
        int data = pcm.length * 2;
        h.put("RIFF".getBytes()).putInt(36 + data).put("WAVE".getBytes()).put("fmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(RATE).putInt(RATE * 2).putShort((short) 2)
                .putShort((short) 16).put("data".getBytes()).putInt(data);
        ByteBuffer b = ByteBuffer.allocate(data).order(ByteOrder.LITTLE_ENDIAN);
        for (short s : pcm) b.putShort(s);
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(h.array());
            o.write(b.array());
            return f.getAbsolutePath();
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "audio");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) {
        }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }
}
