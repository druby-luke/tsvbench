package org.tsv.bench;

import android.content.Context;
import android.database.ContentObserver;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener2;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Scene "brightness": checks the ambient light sensor and adaptive brightness.
 *
 * Passive (autorun default): watches lux and brightness for the measure duration, no user
 * steps. Guided (from the app's button, or autorun with --ez guided true): a person follows
 * on-screen steps (baseline, cover the sensor, uncover, flashlight, flashlight off); each
 * step lasts long enough for the framework's debounce (darkening ~8 s, brightening ~4 s).
 *
 * The sensor is registered at scene start, before the warm-up, because an on-change sensor
 * may only send its first reading right after registration. Settings are never changed
 * unless force_auto is set (always in the guided UI) AND WRITE_SETTINGS was granted; then
 * adaptive mode is switched on and the original mode/brightness put back at the end (also
 * after a crash: see BrightnessProbe.restorePending).
 */
public class BrightnessSceneActivity extends SceneActivity implements SensorEventListener2 {
    /** True while a brightness scene exists in this process (blocks the startup restore). */
    static volatile boolean active;
    private static final int SAMPLE_MS = 200;

    private static final int BG = 0xFF101418, CARD = 0xFF1C232B, FG = 0xFFECEFF1, DIM = 0xFFB0BEC5,
            BTN = 0xFF2B3640, LUX = 0xFFFFD54F, BRI = 0xFF64B5F6,
            GOOD = 0xFF81C784, WARN = 0xFFFFD54F, BAD = 0xFFE57373;

    private final BrightnessAnalysis.Data data = new BrightnessAnalysis.Data();
    private BrightnessProbe probe;
    private SensorManager sm;
    private Sensor light;
    private ContentObserver observer;
    private boolean guided, finishedAll, measuring;
    private long t0, lastEventMs = -1, flushSentMs = -1;
    private float curLux = Float.NaN;
    private int stepIdx = -1;
    private long stepEndMs;

    private TextView stepTitle, stepText, countdown, luxView, brView, statusView, stepsView;
    private ChartView chart;
    private Button nextBtn, finishBtn;

    private long now() {
        return SystemClock.elapsedRealtime() - t0;
    }

    @Override
    protected boolean selfTimed() { return guided; }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected long extraTimeoutMs() {
        long s = 0;
        for (BrightnessAnalysis.Step st : data.steps) s += st.durMs;
        return s + 60000;
    }

    @Override
    protected View createContent() {
        active = true;
        t0 = SystemClock.elapsedRealtime();
        guided = getIntent().getBooleanExtra(Bench.EXTRA_GUIDED, false);
        data.guided = guided;
        data.forceAuto = getIntent().getBooleanExtra(Bench.EXTRA_FORCE_AUTO, false);
        data.config = BrightnessProbe.readConfig();
        if (guided) buildSteps();

        probe = new BrightnessProbe(this);
        data.modeStart = probe.mode();
        data.settingStart = probe.setting();
        data.canWrite = probe.canWrite();
        data.windowOverride = getWindow().getAttributes().screenBrightness;
        if (data.forceAuto && data.modeStart == BrightnessProbe.MANUAL) {
            if (!data.canWrite) {
                data.modeChangeError = "no WRITE_SETTINGS permission";
            } else {
                BrightnessProbe.saveRestore(this, data.modeStart, data.settingStart);
                if (probe.setMode(BrightnessProbe.AUTO)) {
                    data.modeChangedByTest = true;
                    data.modeChangeMs = now();
                    // Let the switch to auto (and its ramp) happen in the warm-up.
                    warmupMs = Math.max(warmupMs, 6000);
                    Log.i(Bench.TAG, "brightness: adaptive mode switched on temporarily");
                } else {
                    BrightnessProbe.clearRestore(this);
                    data.modeChangeError = "writing the setting failed";
                }
            }
        }
        probe.init(getDisplay());
        data.brSource = probe.source;
        data.quantum = probe.quantum();
        data.sources = probe.sources;

        View ui = buildUi();
        setupSensor();
        observer = new ContentObserver(main) {
            @Override public void onChange(boolean selfChange, Uri uri) { sample(); }
        };
        try {
            getContentResolver().registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, observer);
            getContentResolver().registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false, observer);
        } catch (Throwable t) {
            Log.w(Bench.TAG, "brightness: content observer failed", t);
        }
        main.post(sampler);
        return ui;
    }

    private void buildSteps() {
        BrightnessProbe.Config c = data.config;
        long darken = clamp(c.darkenMs + 7000L, 10000, 25000), brighten = clamp(c.brightenMs + 6000L, 8000, 20000);
        data.steps.add(new BrightnessAnalysis.Step("baseline", "Normal light",
                "Leave the device in normal room light. Don't touch or cover it.", 0, 6000));
        data.steps.add(new BrightnessAnalysis.Step("cover", "Cover the sensor",
                "Cover the top edge of the screen (the camera / sensor area) completely with your hand and hold it there.",
                -1, darken));
        data.steps.add(new BrightnessAnalysis.Step("uncover", "Uncover",
                "Take your hand away. Normal room light again.", 1, brighten));
        data.steps.add(new BrightnessAnalysis.Step("flash", "Flashlight on",
                "Shine a phone flashlight at the top edge (camera / sensor area) from about 10 cm and keep it there.",
                1, brighten));
        data.steps.add(new BrightnessAnalysis.Step("flash_off", "Flashlight off",
                "Switch the flashlight off (or take it away). Normal room light again.", -1, darken));
    }

    private static long clamp(long v, long lo, long hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private void setupSensor() {
        sm = getSystemService(SensorManager.class);
        light = sm == null ? null : sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        data.sensorPresent = light != null;
        if (light == null) return;
        JSONObject s = data.sensorInfo;
        try {
            s.put("name", light.getName());
            s.put("vendor", light.getVendor());
            s.put("version", light.getVersion());
            s.put("string_type", light.getStringType());
            Stats.put(s, "max_range", light.getMaximumRange());
            Stats.put(s, "resolution", light.getResolution());
            Stats.put(s, "power_ma", light.getPower());
            s.put("min_delay_us", light.getMinDelay());
            s.put("max_delay_us", light.getMaxDelay());
            int rm = light.getReportingMode();
            s.put("reporting_mode", rm == Sensor.REPORTING_MODE_CONTINUOUS ? "continuous"
                    : rm == Sensor.REPORTING_MODE_ON_CHANGE ? "on-change"
                    : rm == Sensor.REPORTING_MODE_ONE_SHOT ? "one-shot"
                    : rm == Sensor.REPORTING_MODE_SPECIAL_TRIGGER ? "special" : String.valueOf(rm));
            s.put("wake_up", light.isWakeUpSensor());
            s.put("fifo_max_events", light.getFifoMaxEventCount());
            s.put("dynamic", light.isDynamicSensor());
            data.continuous = rm == Sensor.REPORTING_MODE_CONTINUOUS;
            data.maxRange = light.getMaximumRange();
            data.minDelayUs = light.getMinDelay();
        } catch (JSONException ignored) {
        }
        data.registerMs = now();
        data.registered = sm.registerListener(this, light, SensorManager.SENSOR_DELAY_GAME, main);
        if (!data.registered) Log.w(Bench.TAG, "brightness: registerListener failed");
    }

    // ---- sensor ------------------------------------------------------------------------

    @Override
    public void onSensorChanged(SensorEvent e) {
        if (finishedAll || e.values == null || e.values.length == 0) return;
        long arrivalNs = SystemClock.elapsedRealtimeNanos();
        float v = e.values[0];
        data.evT.add(now());
        data.evLux.add(v);
        data.evTs.add(e.timestamp);
        data.evLatency.add((arrivalNs - e.timestamp) / 1e6f);
        curLux = v;
        lastEventMs = now();
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
        data.accuracyChanges++;
        data.lastAccuracy = accuracy;
    }

    @Override
    public void onFlushCompleted(Sensor sensor) {
        data.flushCompleted++;
        if (flushSentMs >= 0) data.flushLatency.add(now() - flushSentMs);
    }

    private void requestFlush() {
        if (sm == null || light == null || !data.registered || finishedAll) return;
        try {
            if (sm.flush(this)) {
                data.flushRequested++;
                flushSentMs = now();
            }
        } catch (Throwable t) {
            Log.w(Bench.TAG, "brightness: flush failed", t);
        }
    }

    // ---- sampling ----------------------------------------------------------------------

    private final Runnable sampler = new Runnable() {
        @Override public void run() {
            if (finishedAll) return;
            sample();
            long t = now();
            if (measuring && guided && stepIdx >= 0 && t >= stepEndMs) advanceStep();
            // Liveness probe while the sensor is quiet (normal for on-change in steady light).
            if (measuring && (lastEventMs < 0 || t - lastEventMs > 4000) && (flushSentMs < 0 || t - flushSentMs > 5000)) {
                requestFlush();
            }
            updateUi();
            main.postDelayed(this, SAMPLE_MS);
        }
    };

    private void sample() {
        if (finishedAll || probe == null) return;
        data.sT.add(now());
        data.sBr.add(probe.readNorm());
        data.sLux.add(curLux);
        data.sSetting.add(probe.setting());
        data.sMode.add(probe.mode());
    }

    // ---- measurement / steps -----------------------------------------------------------

    @Override
    protected void onMeasureStart() {
        data.measureStartMs = now();
        measuring = true;
        requestFlush();
        if (guided) {
            nextBtn.setEnabled(true);
            finishBtn.setEnabled(true);
            nextBtn.setAlpha(1f);
            finishBtn.setAlpha(1f);
            stepIdx = -1;
            advanceStep();
        } else {
            stepTitle.setText("Passive check");
            stepText.setText("Don't touch the device. Watching the light sensor and brightness for "
                    + durationMs / 1000 + " s.");
        }
    }

    private void advanceStep() {
        long t = now();
        if (stepIdx >= 0 && stepIdx < data.steps.size()) {
            BrightnessAnalysis.Step s = data.steps.get(stepIdx);
            s.endMs = t;
            s.result = BrightnessAnalysis.step(data, s, stepIdx > 0 ? data.steps.get(stepIdx - 1) : null,
                    probe.mode() == BrightnessProbe.AUTO);
            appendStepLine(s);
        }
        stepIdx++;
        if (stepIdx >= data.steps.size()) {
            stepTitle.setText("Finished");
            stepText.setText("Evaluating ...");
            countdown.setText("");
            endMeasureNow();
            return;
        }
        BrightnessAnalysis.Step s = data.steps.get(stepIdx);
        s.startMs = t;
        stepEndMs = t + s.durMs;
        stepTitle.setText("Step " + (stepIdx + 1) + " of " + data.steps.size() + ": " + s.title);
        stepText.setText(s.text);
        Log.i(Bench.TAG, "brightness: step " + s.id);
    }

    private void appendStepLine(BrightnessAnalysis.Step s) {
        JSONObject r = s.result;
        if (r == null) return;
        String res = r.optString("result");
        CharSequence prev = stepsView.getText();
        String line = String.format(Locale.US, "%-8s %s  %s", res, s.title, r.optString("note"));
        stepsView.setText(prev.length() == 0 ? line : prev + "\n" + line);
    }

    @Override
    protected void onMeasureStop() {
        measuring = false;
        data.measureEndMs = now();
        if (guided) {
            // Steps cut short by "Finish": close the running one.
            if (stepIdx >= 0 && stepIdx < data.steps.size()) {
                BrightnessAnalysis.Step s = data.steps.get(stepIdx);
                if (s.endMs < 0) s.endMs = data.measureEndMs;
                data.partial = true;
            }
            durationMs = (int) (data.measureEndMs - data.measureStartMs);
        }
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        finishAll();
        cb.done(BrightnessAnalysis.analyze(data));
    }

    @Override
    protected JSONObject failureExtras() {
        if (data.measureEndMs < 0) data.measureEndMs = now();
        data.partial = true;
        finishAll();
        return BrightnessAnalysis.analyze(data);
    }

    /** Stops sampling and the sensor, and restores the settings. Idempotent. */
    private void finishAll() {
        if (finishedAll) return;
        if (probe != null) sample();
        finishedAll = true;
        main.removeCallbacks(sampler);
        if (sm != null && light != null) {
            try { sm.unregisterListener(this); } catch (Throwable ignored) { }
        }
        if (observer != null) {
            try { getContentResolver().unregisterContentObserver(observer); } catch (Throwable ignored) { }
        }
        if (probe == null) return;
        data.modeEnd = probe.mode();
        data.settingEnd = probe.setting();
        if (data.modeChangedByTest) {
            data.restored = probe.restore(data.modeStart, data.settingStart);
            Log.i(Bench.TAG, "brightness: restored mode=" + data.modeStart + " brightness=" + data.settingStart
                    + (data.restored ? " ok" : " FAILED"));
        }
    }

    @Override
    protected void onDestroy() {
        finishAll();
        active = false;
        super.onDestroy();
    }

    // ---- UI ----------------------------------------------------------------------------

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        b.setTextColor(FG);
        b.setMinHeight(dp(72));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(BTN);
        b.setBackground(bg);
        b.setEnabled(false);
        b.setAlpha(0.5f);
        return b;
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        sv.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets b = insets.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(b.left, b.top, b.right, b.bottom);
            return WindowInsets.CONSUMED;
        });
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(12), dp(16), dp(16));
        sv.addView(l);

        TextView title = text(26, DIM);
        title.setText("Adaptive brightness" + (guided ? " (guided)" : " (passive)"));
        l.addView(title);

        stepTitle = text(30, FG);
        stepTitle.setTypeface(Typeface.DEFAULT_BOLD);
        stepTitle.setPadding(0, dp(8), 0, 0);
        stepTitle.setText("Get ready ...");
        l.addView(stepTitle);

        stepText = text(24, FG);
        stepText.setText(guided ? "The steps start in a few seconds. Each one shows a countdown."
                : "Warming up the light sensor ...");
        l.addView(stepText);

        countdown = text(24, LUX);
        l.addView(countdown);

        luxView = text(96, LUX);
        luxView.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        luxView.setGravity(Gravity.CENTER_HORIZONTAL);
        luxView.setSingleLine(true);
        luxView.setPadding(0, dp(8), 0, 0);
        l.addView(luxView, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        brView = text(30, BRI);
        brView.setGravity(Gravity.CENTER_HORIZONTAL);
        l.addView(brView, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        chart = new ChartView(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, dp(200));
        clp.topMargin = dp(10);
        l.addView(chart, clp);

        TextView legend = text(18, DIM);
        legend.setText("yellow = lux (log scale), blue = brightness, last 60 s");
        l.addView(legend);

        if (guided) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            nextBtn = button("Next step");
            nextBtn.setOnClickListener(v -> { if (measuring) advanceStep(); });
            finishBtn = button("Finish now");
            finishBtn.setOnClickListener(v -> { if (measuring) endMeasureNow(); });
            LinearLayout.LayoutParams a = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            a.setMargins(0, dp(12), dp(6), 0);
            LinearLayout.LayoutParams b = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            b.setMargins(dp(6), dp(12), 0, 0);
            row.addView(nextBtn, a);
            row.addView(finishBtn, b);
            l.addView(row);
        }

        stepsView = text(20, FG);
        stepsView.setTypeface(Typeface.MONOSPACE);
        stepsView.setPadding(0, dp(10), 0, 0);
        l.addView(stepsView);

        statusView = text(18, DIM);
        statusView.setPadding(0, dp(10), 0, 0);
        l.addView(statusView);
        return sv;
    }

    private void updateUi() {
        luxView.setText(Float.isNaN(curLux) ? (light == null ? "no sensor" : "- lux")
                : BrightnessAnalysis.fmtLux(curLux) + " lux");
        int n = data.sBr.size();
        float b = n > 0 ? data.sBr.get(n - 1) : Float.NaN;
        int mode = n > 0 ? (int) data.sMode.get(n - 1) : -1;
        int set = n > 0 ? (int) data.sSetting.get(n - 1) : -1;
        String auto = mode == BrightnessProbe.AUTO ? "auto ON" : mode == BrightnessProbe.MANUAL ? "auto OFF" : "auto ?";
        brView.setText("Brightness " + BrightnessAnalysis.pct(b) + "  (" + set + "/255)  " + auto
                + (data.modeChangedByTest ? " (for this test)" : ""));
        if (measuring && guided && stepIdx >= 0 && stepIdx < data.steps.size()) {
            long left = Math.max(0, stepEndMs - now());
            countdown.setText(String.format(Locale.US, "%d s left", (left + 999) / 1000));
        } else if (measuring && !guided) {
            long left = Math.max(0, data.measureStartMs + durationMs - now());
            countdown.setText(String.format(Locale.US, "%d s left", (left + 999) / 1000));
        }
        StringBuilder st = new StringBuilder();
        if (light == null) {
            st.append("No light sensor found.");
        } else {
            st.append(light.getName()).append(" (").append(data.sensorInfo.optString("reporting_mode")).append(")  ")
                    .append(data.evT.size()).append(" readings");
            if (lastEventMs >= 0) st.append(", last ").append(BrightnessAnalysis.sec(now() - lastEventMs)).append(" ago");
        }
        st.append("\nbrightness from: ").append(data.brSource);
        if (data.modeChangeError != null) {
            st.append("\nAdaptive brightness is off and could not be switched on (").append(data.modeChangeError)
                    .append("). Allow \"Modify system settings\" for TsvBench, or: adb shell appops set org.tsv.bench WRITE_SETTINGS allow");
        } else if (data.modeStart == BrightnessProbe.MANUAL && !data.forceAuto) {
            st.append("\nAdaptive brightness is off: only the sensor is checked.");
        }
        statusView.setText(st);
        chart.invalidate();
    }

    /** Lux (log scale) and brightness over the last 60 s. */
    final class ChartView extends View {
        private final Paint grid = new Paint(), luxP = new Paint(Paint.ANTI_ALIAS_FLAG),
                brP = new Paint(Paint.ANTI_ALIAS_FLAG), stepP = new Paint();
        private final Path path = new Path();

        ChartView(Context c) {
            super(c);
            setBackgroundColor(CARD);
            grid.setColor(0xFF37474F);
            grid.setStrokeWidth(1);
            luxP.setColor(LUX);
            luxP.setStyle(Paint.Style.STROKE);
            luxP.setStrokeWidth(dp(3));
            brP.setColor(BRI);
            brP.setStyle(Paint.Style.STROKE);
            brP.setStrokeWidth(dp(3));
            stepP.setColor(0xFF78909C);
            stepP.setStrokeWidth(dp(1));
        }

        private float luxY(float lux, float h) {
            // log10(lux + 1) over 0 .. log10(20001)
            double v = Math.log10(Math.max(lux, 0) + 1) / Math.log10(20001);
            return (float) (h - v * h);
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            for (int i = 1; i < 4; i++) c.drawLine(0, h * i / 4f, w, h * i / 4f, grid);
            long tEnd = now(), span = 60000, tStart = tEnd - span;
            for (BrightnessAnalysis.Step s : data.steps) {
                if (s.startMs >= tStart) {
                    float x = (s.startMs - tStart) * w / (float) span;
                    c.drawLine(x, 0, x, h, stepP);
                }
            }
            int n = data.sT.size();
            for (int pass = 0; pass < 2; pass++) {
                path.rewind();
                boolean started = false;
                for (int i = 0; i < n; i++) {
                    long t = data.sT.get(i);
                    if (t < tStart) continue;
                    float v = pass == 0 ? data.sLux.get(i) : data.sBr.get(i);
                    if (Float.isNaN(v)) { started = false; continue; }
                    float x = (t - tStart) * w / (float) span;
                    float y = pass == 0 ? luxY(v, h) : h - v * h;
                    if (!started) { path.moveTo(x, y); started = true; } else path.lineTo(x, y);
                }
                c.drawPath(path, pass == 0 ? luxP : brP);
            }
        }
    }
}
