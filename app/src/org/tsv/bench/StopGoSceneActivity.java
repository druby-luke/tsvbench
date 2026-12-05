package org.tsv.bench;

import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Random;

/**
 * Scene: stop-and-go composition. The layer stack of the "layers" scene, but the layers move
 * for MOVE_S seconds and then rest for REST_S seconds, over and over. Every move goes from one
 * whole-pixel position to the next (smoothstep), so a resting layer has integer geometry and a
 * compositor may put it back on a hardware plane. SurfaceView A and Views B and C keep
 * redrawing their content while they rest, so frames keep being composed every vsync.
 *
 * Phase changes are logged as "stopgo phase=move|rest cycle=N elapsed_ms=..." (elapsedRealtime,
 * the same clock as /proc/uptime) so a host script can line up compositor statistics with them.
 */
public class StopGoSceneActivity extends LayerSceneActivity {
    static final float MOVE_S = 1f, REST_S = 3f;
    private static final int WAYPOINTS = 64;

    private int[][] wx, wy;   // [layer][waypoint] offsets in whole pixels
    private int lastCycle = -1;
    private boolean lastMoving;
    private int cycles;

    private void makeWaypoints(int w, int h) {
        Random r = new Random(11);
        int ax = Math.round(0.1f * w), ay = Math.round(0.1f * h);
        wx = new int[4][WAYPOINTS];
        wy = new int[4][WAYPOINTS];
        for (int l = 0; l < 4; l++) {
            for (int i = 0; i < WAYPOINTS; i++) {
                wx[l][i] = i == 0 ? 0 : r.nextInt(2 * ax + 1) - ax;
                wy[l][i] = i == 0 ? 0 : r.nextInt(2 * ay + 1) - ay;
            }
        }
    }

    @Override
    protected void onTick(float t) {
        int w = getWindow().getDecorView().getWidth();
        int h = getWindow().getDecorView().getHeight();
        if (w == 0 || h == 0) return;
        if (wx == null) makeWaypoints(w, h);
        float period = MOVE_S + REST_S;
        int cycle = (int) (t / period);
        float inCycle = t - cycle * period;
        boolean moving = inCycle < MOVE_S;
        // progress of the move from waypoint `cycle` to `cycle + 1`; 1 while resting
        float p = moving ? inCycle / MOVE_S : 1f;
        float s = p * p * (3f - 2f * p);
        View[] layers = {layerA, layerB, layerC, layerD};
        int a = cycle % WAYPOINTS, b = (cycle + 1) % WAYPOINTS;
        for (int l = 0; l < 4; l++) {
            float x = wx[l][a] + (wx[l][b] - wx[l][a]) * s;
            float y = wy[l][a] + (wy[l][b] - wy[l][a]) * s;
            if (!moving) {   // exactly on the waypoint, no float residue
                x = wx[l][b];
                y = wy[l][b];
            }
            layers[l].setTranslationX(x);
            layers[l].setTranslationY(y);
        }
        // Keep the app window drawing every vsync while resting (as in the other scenes), so
        // frame metrics count real hitches and not idle vsyncs. Content only, no movement.
        layerB.invalidate();
        layerC.invalidate();
        if (cycle != lastCycle || moving != lastMoving) {
            Log.i(Bench.TAG, "stopgo phase=" + (moving ? "move" : "rest") + " cycle=" + cycle
                    + " elapsed_ms=" + SystemClock.elapsedRealtime());
            if (moving && cycle != lastCycle) cycles++;
            lastCycle = cycle;
            lastMoving = moving;
        }
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        super.collectExtras(extras -> {
            JSONObject e = extras != null ? extras : new JSONObject();
            try {
                e.put("move_s", MOVE_S);
                e.put("rest_s", REST_S);
                e.put("cycles", cycles);
            } catch (JSONException ignored) {
            }
            cb.done(e);
        });
    }
}
