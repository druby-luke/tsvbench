package org.tsv.bench;

import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Sensors: every sensor the device lists (vendor, name, type, min delay, wake-up), and for the light, proximity and
 * accelerometer sensors (when present) a recording over the measurement: delivered event rate against the requested
 * one (SENSOR_DELAY_GAME), event latency (time of delivery - SensorEvent.timestamp), and per type: lux mean /
 * standard deviation, proximity near/far transitions (guided: hold a hand over the sensor three times), accelerometer
 * magnitude noise. Run it on two units side by side in the same light.
 */
public class SensorsSceneActivity extends SceneActivity implements SensorEventListener {
    private static final int[] TYPES = {Sensor.TYPE_LIGHT, Sensor.TYPE_PROXIMITY, Sensor.TYPE_ACCELEROMETER};
    private SensorManager sm;
    private TextView text;
    private final List<Rec> recs = new ArrayList<>();

    private static final class Rec {
        final Sensor s;
        int n, transitions;
        long firstNs, lastNs;
        double sum, sq, lastV = Double.NaN;
        final List<Double> lat = new ArrayList<>();
        Rec(Sensor s) { this.s = s; }
    }

    @Override
    protected View createContent() {
        sm = getSystemService(SensorManager.class);
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        text.setGravity(Gravity.CENTER);
        text.setText(getIntent().getBooleanExtra(Bench.EXTRA_GUIDED, false)
                ? "sensors: hold a hand over the top bezel three times, then wait" : "sensors: recording");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected void onMeasureStart() {
        for (int t : TYPES) {
            Sensor s = sm.getDefaultSensor(t);
            if (s == null) continue;
            Rec r = new Rec(s);
            recs.add(r);
            sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME);
        }
    }

    @Override
    protected void onMeasureStop() {
        sm.unregisterListener(this);
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        long now = SystemClock.elapsedRealtimeNanos();
        for (Rec r : recs) {
            if (r.s != e.sensor) continue;
            if (r.n == 0) r.firstNs = e.timestamp;
            r.lastNs = e.timestamp;
            r.n++;
            double v = e.sensor.getType() == Sensor.TYPE_ACCELEROMETER
                    ? Math.sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]) : e.values[0];
            r.sum += v;
            r.sq += v * v;
            if (e.sensor.getType() == Sensor.TYPE_PROXIMITY && !Double.isNaN(r.lastV) && v != r.lastV) r.transitions++;
            r.lastV = v;
            boolean cont = e.sensor.getReportingMode() == Sensor.REPORTING_MODE_CONTINUOUS;
            if (r.lat.size() < 20000 && (cont || r.n > 1)) r.lat.add((now - e.timestamp) / 1e6);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) {}

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "sensors");
            JSONArray all = new JSONArray();
            for (Sensor s : sm.getSensorList(Sensor.TYPE_ALL)) {
                all.put(new JSONObject().put("type", s.getStringType()).put("name", s.getName()).put("vendor", s.getVendor())
                        .put("min_delay_us", s.getMinDelay()).put("wakeup", s.isWakeUpSensor()));
            }
            o.put("list", all);
            JSONArray rs = new JSONArray();
            for (Rec r : recs) {
                boolean cont = r.s.getReportingMode() == Sensor.REPORTING_MODE_CONTINUOUS;
                JSONObject j = new JSONObject().put("type", r.s.getStringType()).put("events", r.n)
                        .put("reporting", cont ? "continuous" : "on-change");
                if (r.n > 1) {
                    // on-change sensors report only when the value changes: no rate, and the first event is the
                    // last known value (old timestamp), so latency counts from the second event on
                    if (cont) Stats.put(j, "rate_hz", (r.n - 1) / ((r.lastNs - r.firstNs) / 1e9));
                    double m = r.sum / r.n;
                    Stats.put(j, "mean", m);
                    Stats.put(j, "stdev", Math.sqrt(Math.max(0, r.sq / r.n - m * m)));
                    List<Double> l = new ArrayList<>(r.lat);
                    java.util.Collections.sort(l);
                    if (!l.isEmpty()) {
                        Stats.put(j, "latency_p50_ms", l.get(l.size() / 2));
                        Stats.put(j, "latency_p90_ms", l.get((int) (l.size() * 0.9)));
                    }
                }
                if (cont) j.put("requested_rate_hz", 50);   // SENSOR_DELAY_GAME = 20 ms
                if (r.s.getType() == Sensor.TYPE_PROXIMITY) j.put("transitions", r.transitions);
                rs.put(j);
            }
            o.put("recorded", rs);
        } catch (JSONException ignored) {
        }
        cb.done(o);
    }
}
