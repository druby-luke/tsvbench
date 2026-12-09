package org.tsv.bench;

import android.graphics.Color;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewTreeObserver;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Wake-up time, driven by the runner: it switches the screen off, waits, presses the power key and repeats.
 * This activity stays in front (shown over the keyguard, turns the screen on) and logs the wall-clock time
 * of its first drawn frame after each resume ("WAKE frame t=<ms>"). The runner pairs that with the system's
 * own wake-up log line and the moment it sent the key, so the result is key -> frame and wake -> frame.
 * The scene ends after durationMs (the runner sets it to fit its repeats) or when the runner logs enough.
 */
public class WakeSceneActivity extends SceneActivity {
    private TextView text;
    private boolean armed;
    private int resumes;
    private final JSONArray frames = new JSONArray();

    @Override
    protected View createContent() {
        int ms = getIntent().getIntExtra("wake_ms", 0);   // the runner sizes the scene to its repeats
        if (ms > 0) durationMs = ms;
        setShowWhenLocked(true);   // both API 27
        setTurnScreenOn(true);
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        text.setGravity(Gravity.CENTER);
        text.setText("wake: the runner switches the screen off and on");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected void onMeasureStart() {
        Log.i(Bench.TAG, "WAKE ready");
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumes++;
        if (resumes < 2) return;   // the first resume is the scene start, not a wake-up
        armed = true;
        text.setText("woke " + (resumes - 1) + "x");
        final ViewTreeObserver.OnDrawListener[] l = new ViewTreeObserver.OnDrawListener[1];
        l[0] = () -> {
            if (!armed) return;
            armed = false;
            long t = System.currentTimeMillis();
            frames.put(t);
            Log.i(Bench.TAG, "WAKE frame t=" + t);
            main.post(() -> text.getViewTreeObserver().removeOnDrawListener(l[0]));
        };
        text.getViewTreeObserver().addOnDrawListener(l[0]);
        text.invalidate();
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "wake");
            o.put("frame_times_ms", frames);   // the runner adds key/wake times and the latencies
        } catch (JSONException ignored) {
        }
        cb.done(o);
    }

    @Override
    protected boolean stopInterrupts() { return false; }   // the screen going off stops the activity: expected here
}
