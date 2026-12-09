package org.tsv.bench;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Touch responsiveness. Two phases after the warm-up:
 *   1. swipe (durationMs): a finger (guided) or the runner's `input swipe` (unattended) moves over the
 *      screen. Measures the input report rate from the event timestamps (historical samples included),
 *      the interval jitter, and input-to-draw latency: event time -> the onDraw that draws that event.
 *   2. idle, then one touch: 10 s without input, then the first DOWN after that and the time to the draw
 *      that shows it (the "first touch after idle" a wall panel sees all day).
 * Logcat markers for the runner: "TOUCH phase=swipe", "TOUCH phase=tap-now". Injected events (unattended)
 * skip the touchscreen and its driver, so they give a lower bound only (extra.injected = true).
 */
public class TouchSceneActivity extends SceneActivity {
    private static final long IDLE_MS = 10000, TAP_WAIT_MS = 20000;

    private TouchView view;
    private boolean guided;
    private int phase;                                  // 0 warm-up, 1 swipe, 2 idle, 3 tap-now, 4 done
    private final List<Long> eventNs = new ArrayList<>(); // all sample times in the swipe phase (ns, uptime base)
    private final List<Float> drawMs = new ArrayList<>(); // input-to-draw per drawn event
    private long pendingEventMs = -1;                     // newest undrawn event time (uptime ms)
    private long tapDownMs = -1;
    private float tapToDrawMs = -1;
    private long idleStartMs;

    @Override
    protected View createContent() {
        guided = getIntent().getBooleanExtra(Bench.EXTRA_GUIDED, false);
        view = new TouchView(this);
        return view;
    }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return durationMs + IDLE_MS + TAP_WAIT_MS + 5000; }

    @Override
    protected void onMeasureStart() {
        phase = 1;
        Log.i(Bench.TAG, "TOUCH phase=swipe");
        view.invalidate();
        main.postDelayed(() -> {
            phase = 2;
            idleStartMs = SystemClock.uptimeMillis();
            view.invalidate();
            main.postDelayed(() -> {
                phase = 3;
                Log.i(Bench.TAG, "TOUCH phase=tap-now");
                view.invalidate();
                main.postDelayed(this::finishTouch, TAP_WAIT_MS);
            }, IDLE_MS);
        }, durationMs);
    }

    private void finishTouch() {
        if (phase == 4) return;
        phase = 4;
        endMeasureNow();
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "touch");
            o.put("injected", !guided);
            int n = eventNs.size();
            o.put("samples", n);
            if (n > 2) {
                double[] iv = new double[n - 1];
                for (int i = 1; i < n; i++) iv[i - 1] = (eventNs.get(i) - eventNs.get(i - 1)) / 1e6;
                java.util.Arrays.sort(iv);
                double med = iv[iv.length / 2];
                Stats.put(o, "report_interval_p50_ms", med);
                Stats.put(o, "report_interval_p90_ms", iv[(int) (iv.length * 0.9)]);
                Stats.put(o, "report_rate_hz", med > 0 ? 1000.0 / med : 0);
                double dev = 0;
                for (double v : iv) dev += Math.abs(v - med);
                Stats.put(o, "report_jitter_ms", dev / iv.length);
            }
            if (!drawMs.isEmpty()) {
                float[] d = new float[drawMs.size()];
                for (int i = 0; i < d.length; i++) d[i] = drawMs.get(i);
                java.util.Arrays.sort(d);
                Stats.put(o, "input_to_draw_p50_ms", d[d.length / 2]);
                Stats.put(o, "input_to_draw_p90_ms", d[(int) (d.length * 0.9)]);
            }
            if (tapToDrawMs >= 0) Stats.put(o, "first_touch_after_idle_ms", tapToDrawMs);
            else o.put("first_touch_after_idle_ms", JSONObject.NULL);
            o.put("idle_ms", IDLE_MS);
        } catch (JSONException ignored) {
        }
        cb.done(o);
    }

    private final class TouchView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), t = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float x = -1, y = -1;

        TouchView(Context c) {
            super(c);
            setBackgroundColor(Color.BLACK);
            p.setColor(0xFF59A14F);
            t.setColor(Color.WHITE);
            t.setTextSize(dp(20));
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (phase == 1) {
                for (int h = 0; h < e.getHistorySize(); h++) eventNs.add(e.getHistoricalEventTime(h) * 1000000L);
                eventNs.add(e.getEventTime() * 1000000L);
                pendingEventMs = e.getEventTime();
            } else if (phase == 3 && e.getActionMasked() == MotionEvent.ACTION_DOWN && tapDownMs < 0) {
                tapDownMs = e.getEventTime();
            }
            x = e.getX();
            y = e.getY();
            invalidate();
            return true;
        }

        @Override
        protected void onDraw(Canvas c) {
            long now = SystemClock.uptimeMillis();
            if (phase == 1 && pendingEventMs >= 0) {
                drawMs.add((float) (now - pendingEventMs));
                pendingEventMs = -1;
            }
            if (phase == 3 && tapDownMs >= 0 && tapToDrawMs < 0) {
                tapToDrawMs = now - tapDownMs;
                main.postDelayed(TouchSceneActivity.this::finishTouch, 300);
            }
            String msg = phase == 0 ? "touch: get ready" : phase == 1 ? (guided ? "Swipe around the screen" : "swipe phase")
                    : phase == 2 ? "Do not touch (" + Math.max(0, (IDLE_MS - (now - idleStartMs)) / 1000) + " s)"
                    : phase == 3 ? "Tap the screen once now" : "done";
            c.drawText(msg, dp(24), dp(60), t);
            if (x >= 0) c.drawCircle(x, y, dp(28), p);
            if (phase == 2) postInvalidateDelayed(500);
        }
    }
}
