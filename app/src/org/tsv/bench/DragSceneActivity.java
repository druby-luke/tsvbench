package org.tsv.bench;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Drag scene (perf-backlog 62, "Measuring it" in the touch research): measures how the input pipeline
 * consumes RAW touch samples while a robot (uinput virtual touchscreen, device.internal=1) drags the
 * screen. Never use `input swipe` for these numbers: injected events skip the touchscreen and its
 * driver and are synthetic, so they are a lower bound only.
 *
 * Per Choreographer frame it records the frame time, how many raw (non-resampled) samples were
 * consumed since the previous frame, and the drawn position; from the raw samples it builds the
 * interval and vsync-phase histograms. With extra unbuffered=true the view requests unbuffered
 * dispatch (Flutter/Chromium-style). Logcat markers for the runner: "DRAG phase=measure".
 */
public class DragSceneActivity extends SceneActivity {
    private DragView view;
    private boolean unbuffered;
    private int phase;                                    // 0 warm-up, 1 measure, 2 done

    // All samples seen in the measure phase. Raw = !resampled.
    private final List<Long> rawNs = new ArrayList<>();   // event time (ns, uptime base) of raw samples
    private final List<Float> rawX = new ArrayList<>();
    private final List<Float> rawY = new ArrayList<>();
    private int resampledEvents;
    private int consumedCursor;                           // raw samples already attributed to a frame
    private final int[] perFrameHist = new int[5];       // 0,1,2,3,4+ raw samples consumed per frame
    private final List<Float> frameDrawnX = new ArrayList<>();  // position drawn in each frame
    private final List<Float> frameDrawnY = new ArrayList<>();
    private final List<Long> frameNs = new ArrayList<>();     // Choreographer frame time (ns)
    private final Stats.FloatList lagPx = new Stats.FloatList(); // drawn pos vs newest raw sample, per frame

    @Override
    protected View createContent() {
        unbuffered = getIntent().getBooleanExtra("drag_unbuffered", false);
        view = new DragView(this);
        return view;
    }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return durationMs + 10000; }

    @Override
    protected void onMeasureStart() {
        phase = 1;
        Log.i(Bench.TAG, "DRAG phase=measure unbuffered=" + unbuffered);
        view.invalidate();
        main.postDelayed(() -> {
            phase = 2;
            endMeasureNow();
        }, durationMs);
    }

    @Override
    protected void onTick(float t) {
        if (phase != 1) return;
        // Attribute raw samples that arrived since the last frame to this frame.
        int n = rawNs.size();
        int c = n - consumedCursor;
        perFrameHist[Math.min(c, 4)]++;
        consumedCursor = n;
        // Drawn position this frame = newest sample (the view draws the latest event position).
        if (c > 0) {
            frameDrawnX.add(rawX.get(n - 1));
            frameDrawnY.add(rawY.get(n - 1));
        } else if (!frameDrawnX.isEmpty()) {
            frameDrawnX.add(frameDrawnX.get(frameDrawnX.size() - 1));
            frameDrawnY.add(frameDrawnY.get(frameDrawnY.size() - 1));
        }
        // Lag of the drawn position behind the newest raw sample (px).
        if (n > 0) {
            float dx = view.drawX - rawX.get(n - 1);
            float dy = view.drawY - rawY.get(n - 1);
            lagPx.add((float) Math.hypot(dx, dy));
        }
        frameNs.add(System.nanoTime());
        view.invalidate();
    }

    void onSample(long eventTimeNs, float x, float y, boolean resampled) {
        if (phase != 1) return;
        if (resampled) { resampledEvents++; return; }
        rawNs.add(eventTimeNs);
        rawX.add(x);
        rawY.add(y);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "drag");
            o.put("unbuffered", unbuffered);
            int n = rawNs.size();
            o.put("raw_samples", n);
            o.put("resampled_events", resampledEvents);
            int frames = 0;
            for (int v : perFrameHist) frames += v;
            o.put("frames_with_input", frames);
            JSONObject h = new JSONObject();
            for (int k = 0; k < 5; k++) h.put(k < 4 ? String.valueOf(k) : "4+", perFrameHist[k]);
            o.put("raw_per_frame_hist", h);
            o.put("share_exactly_1", frames > 0 ? (double) perFrameHist[1] / frames : 0);
            if (n > 2) {
                double[] iv = new double[n - 1];
                for (int i = 1; i < n; i++) iv[i - 1] = (rawNs.get(i) - rawNs.get(i - 1)) / 1e6;
                java.util.Arrays.sort(iv);
                Stats.put(o, "raw_interval_p50_ms", iv[iv.length / 2]);
                Stats.put(o, "raw_interval_p90_ms", iv[(int) (iv.length * 0.9)]);
                Stats.put(o, "raw_interval_max_ms", iv[iv.length - 1]);
                Stats.put(o, "raw_rate_hz", 1000.0 / iv[iv.length / 2]);
                // Phase of raw samples against the vsync period (frame time base = nanoTime, event time = uptime ns).
                double[] ph = new double[n];
                double per = 1e9 / refreshHz;
                for (int i = 0; i < n; i++) ph[i] = ((rawNs.get(i) % (long) per) / 1e6);
                java.util.Arrays.sort(ph);
                Stats.put(o, "raw_phase_vs_vsync_p50_ms", ph[ph.length / 2]);
                Stats.put(o, "raw_phase_vs_vsync_p90_ms", ph[(int) (ph.length * 0.9)]);
            }
            // Per-frame displacement of the drawn position (px) and its CV.
            if (frameDrawnX.size() > 2) {
                double[] disp = new double[frameDrawnX.size() - 1];
                for (int i = 1; i < frameDrawnX.size(); i++)
                    disp[i - 1] = Math.hypot(frameDrawnX.get(i) - frameDrawnX.get(i - 1),
                            frameDrawnY.get(i) - frameDrawnY.get(i - 1));
                java.util.Arrays.sort(disp);
                double mean = 0; for (double d : disp) mean += d; mean /= disp.length;
                double sd = 0; for (double d : disp) sd += (d - mean) * (d - mean); sd = Math.sqrt(sd / disp.length);
                Stats.put(o, "drawn_disp_p50_px", disp[disp.length / 2]);
                Stats.put(o, "drawn_disp_p90_px", disp[(int) (disp.length * 0.9)]);
                Stats.put(o, "drawn_disp_cv", mean > 0 ? sd / mean : 0);
            }
            if (lagPx.size() > 0) {
                float[] s = lagPx.sorted();
                Stats.put(o, "draw_lag_p50_px", s[s.length / 2]);
                Stats.put(o, "draw_lag_p90_px", s[(int) (s.length * 0.9)]);
            }
        } catch (JSONException ignored) {
        }
        cb.done(o);
    }

    private final class DragView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint t = new Paint(Paint.ANTI_ALIAS_FLAG);
        float drawX = -1, drawY = -1;

        DragView(Context c) {
            super(c);
            setBackgroundColor(Color.BLACK);
            p.setColor(0xFF4E79A7);
            t.setColor(Color.WHITE);
            t.setTextSize(dp(20));
        }

        // MotionEvent.isResampled() is public only on API 37+; the local build SDK is 36, so reflect.
        private static boolean isResampled(MotionEvent e) {
            try {
                return (Boolean) MotionEvent.class.getMethod("isResampled").invoke(e);
            } catch (Exception ex) {
                return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (unbuffered) requestUnbufferedDispatch(e);
            boolean resampled = isResampled(e);
            for (int hIdx = 0; hIdx < e.getHistorySize(); hIdx++) {
                onSample(e.getHistoricalEventTime(hIdx) * 1000000L,
                        e.getHistoricalX(hIdx), e.getHistoricalY(hIdx), resampled);
            }
            onSample(e.getEventTime() * 1000000L, e.getX(), e.getY(), resampled);
            drawX = e.getX();
            drawY = e.getY();
            invalidate();
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            String msg = phase == 0 ? "drag: get ready" : phase == 1
                    ? "drag in progress (robot)" + (unbuffered ? " [unbuffered]" : "") : "done";
            c.drawText(msg, dp(24), dp(60), t);
            if (drawX >= 0) c.drawCircle(drawX, drawY, dp(28), p);
            if (phase == 1) postInvalidateDelayed(16);
        }
    }
}
