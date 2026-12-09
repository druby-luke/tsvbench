package org.tsv.bench;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.graphics.Color;
import android.location.LocationManager;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Bluetooth LE scan for the measurement duration (the runner uses 60 s), low-latency mode. Reports devices found,
 * scan results per second and RSSI (mean, p10, p90 over the strongest reading per device). Device addresses are
 * only counted in memory, never stored. Permissions: location on Android 8-11 (and location switched on),
 * BLUETOOTH_SCAN on 12+; the runner grants them. Two units should not scan at the same time.
 */
public class BleSceneActivity extends SceneActivity {
    private BluetoothLeScanner scanner;
    private final Map<String, Integer> best = new HashMap<>();
    private int results;
    private String problem;
    private long startMs;
    private TextView text;

    private final ScanCallback cb = new ScanCallback() {
        @Override
        public void onScanResult(int type, ScanResult r) {
            results++;
            String k = r.getDevice().getAddress();
            Integer b = best.get(k);
            if (b == null || r.getRssi() > b) best.put(k, r.getRssi());
        }

        @Override
        public void onScanFailed(int code) { problem = "scan failed, code " + code; }
    };

    @Override
    protected View createContent() {
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        text.setGravity(Gravity.CENTER);
        text.setText("ble: scanning");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    @SuppressWarnings("MissingPermission")
    protected void onMeasureStart() {
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null) { problem = "no Bluetooth adapter"; return; }
        if (!a.isEnabled()) { problem = "Bluetooth is off"; return; }
        scanner = a.getBluetoothLeScanner();
        if (scanner == null) { problem = "no LE scanner"; return; }
        try {
            startMs = android.os.SystemClock.elapsedRealtime();
            scanner.startScan(null, new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb);
        } catch (SecurityException e) {
            problem = "permission missing: " + e.getMessage();
            scanner = null;
        }
    }

    @Override
    @SuppressWarnings("MissingPermission")
    protected void onMeasureStop() {
        if (scanner != null) {
            try { scanner.stopScan(cb); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void collectExtras(ExtrasCallback done) {
        JSONObject o = new JSONObject();
        try {
            o.put("kind", "ble");
            LocationManager lm = getSystemService(LocationManager.class);
            if (Compat.SDK < 31 && lm != null) o.put("location_enabled", lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.GPS_PROVIDER));
            if (problem != null) o.put("error", problem);
            double secs = startMs > 0 ? (android.os.SystemClock.elapsedRealtime() - startMs) / 1000.0 : 0;
            o.put("devices", best.size());
            o.put("results", results);
            if (secs > 0) Stats.put(o, "results_per_s", results / secs);
            List<Integer> r = new ArrayList<>(best.values());
            java.util.Collections.sort(r);
            if (!r.isEmpty()) {
                double sum = 0;
                for (int v : r) sum += v;
                Stats.put(o, "rssi_mean_dbm", sum / r.size());
                o.put("rssi_p10_dbm", r.get((int) (r.size() * 0.1)));
                o.put("rssi_p90_dbm", r.get(Math.min(r.size() - 1, (int) (r.size() * 0.9))));
            }
        } catch (JSONException ignored) {
        }
        done.done(o);
    }
}
