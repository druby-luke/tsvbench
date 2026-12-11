package org.tsv.bench;

import android.view.MotionEvent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Entry / first-fling scene: the list of the list scene, but driven by real touch input (the runner injects
 * flings with `input swipe` after a cold start of the app process, see `run-tsvbench.sh entry`) and measured from
 * the first frame, without warm-up. Every ACTION_DOWN starts a 1.5 s window; the result has the frame statistics
 * of each window, so the first fling after the start can be compared with the later ones. This is the case where a
 * native UI on Android 8.1 and our build differed (the first swipe), which warm, scripted scenes never see.
 */
public class EntrySceneActivity extends ListSceneActivity {
    private static final long WINDOW_NS = 1_500_000_000L;
    private final List<Long> downs = new ArrayList<>();

    @Override
    protected void onTick(float t) {}   // no scripted scrolling: the input comes from the runner

    @Override
    protected boolean keepRawFrames() { return true; }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && frames().isMeasuring())
            synchronized (downs) { downs.add(ev.getEventTime() * 1_000_000L); }   // uptime ms = CLOCK_MONOTONIC, like vsync
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "entry");
            JSONArray arr = new JSONArray();
            synchronized (downs) {
                for (long d : downs) arr.put(frames().windowStats(d, d + WINDOW_NS));
                o.put("flings", arr);
                if (!downs.isEmpty()) o.put("first", arr.get(0));
            }
        } catch (JSONException ignored) { }
        cb.done(o);
    }
}
