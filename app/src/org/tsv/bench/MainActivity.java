package org.tsv.bench;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Launcher: "Run all" plus one button per scene. Also drives unattended runs:
 *   am start -n org.tsv.bench/.MainActivity --ez autorun true --es label NAME [--es runid ID]
 *      [--ei duration 15] [--ei warmup 2] [--es scenes list,layers,...]
 *      [--es orientation portrait] [--ez overlay true]
 *      [--ez guided true] [--ez force_auto true]          (brightness scene, see README)
 *      [--ei mem_target_mb 350] [--ei webviews 3] [--ei hold_s 30] ...  (memory scene)
 * When a run finishes: JSON in getExternalFilesDir(), logcat
 *   "TsvBench: DONE label=<label> run=<runid> file=<path>".
 */
public class MainActivity extends Activity {
    private static final int REQ = 1;

    // Colors (dark UI, light text).
    private static final int BG = 0xFF101418, CARD = 0xFF1C232B, FG = 0xFFECEFF1,
            DIM = 0xFFB0BEC5, ACCENT = 0xFF2E7D32, BTN = 0xFF2B3640,
            GOOD = 0xFF81C784, WARN = 0xFFFFD54F, BAD = 0xFFE57373;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayDeque<String> queue = new ArrayDeque<>();
    private final List<JSONObject> runResults = new ArrayList<>();
    private JSONObject envStart;
    private long sceneStartMs;
    private final Map<String, JSONObject> lastByScene = new HashMap<>();
    private final Map<String, Button> sceneButtons = new HashMap<>();
    private final List<Button> buttons = new ArrayList<>();
    private boolean running;
    private String current;
    private String label = "manual";
    private String runId = "";
    private String orientation = "portrait";
    private boolean overlay;
    private boolean guided = true, forceAuto = true;   // brightness scene: UI defaults
    private Button writeSettingsBtn;
    private int warmupMs = 2000, durationMs = 15000, tailMs = 0;
    private boolean rawFrames;
    private Bundle memArgs = new Bundle();   // memory scene extras (autorun only)
    private long runStartMs;
    private TextView info, status;
    private LinearLayout results;
    private LinearLayout storageBox;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // Undo a temporary adaptive-brightness switch left by a killed brightness test.
        if (!BrightnessSceneActivity.active) BrightnessProbe.restorePending(this);
        setContentView(buildUi());
        loadLastResults();
        if (savedInstanceState == null) handleIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        showStorage();
        if (writeSettingsBtn != null) {
            writeSettingsBtn.setVisibility(Settings.System.canWrite(this) ? View.GONE : View.VISIBLE);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    static String sanitize(String s) {
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private void handleIntent(Intent i) {
        if (i != null && i.hasExtra("storage_b64")) {
            boolean ok = StorageHealth.saveFromRunner(this, i.getStringExtra("storage_b64"));
            Log.i(Bench.TAG, "STORAGE from runner " + (ok ? "saved" : "unreadable"));
            i.removeExtra("storage_b64");
            showStorage();
        }
        if (i == null || !i.getBooleanExtra("autorun", false)) return;
        if (running) {
            Log.w(Bench.TAG, "autorun ignored: a run is already in progress");
            return;
        }
        String l = i.getStringExtra("label");
        label = sanitize((l == null || l.isEmpty()) ? "autorun" : l);
        String r = i.getStringExtra("runid");
        runId = sanitize(r == null || r.isEmpty() ? String.valueOf(System.currentTimeMillis()) : r);
        durationMs = 1000 * i.getIntExtra("duration", 15);
        tailMs = Math.max(0, i.getIntExtra("tail_ms", 0));
        rawFrames = i.getBooleanExtra("raw_frames", false);
        warmupMs = 1000 * i.getIntExtra("warmup", 2);
        overlay = i.getBooleanExtra("overlay", false);
        // Brightness scene: passive and observe-only unless asked otherwise.
        guided = i.getBooleanExtra("guided", false);
        forceAuto = i.getBooleanExtra("force_auto", false);
        memArgs = MemorySceneActivity.argsFrom(i, runId);
        // webgl scene: shader cost (loop count), passed through like the memory extras
        int glIters = i.getIntExtra("gl_iters", -1);
        if (glIters > 0) memArgs.putInt("gl_iters", glIters);
        if (i.hasExtra("hadash_scroll")) memArgs.putInt("hadash_scroll", i.getIntExtra("hadash_scroll", 300));
        if (i.hasExtra("hadash_glass")) memArgs.putInt("hadash_glass", i.getIntExtra("hadash_glass", 1));
        if (i.hasExtra("hadash_fixed")) memArgs.putInt("hadash_fixed", i.getIntExtra("hadash_fixed", 0));
        if (i.hasExtra("hadash_cards")) memArgs.putString("hadash_cards", i.getStringExtra("hadash_cards"));
        if (i.hasExtra("codecs_parallel")) memArgs.putInt("codecs_parallel", i.getIntExtra("codecs_parallel", 0));
        if (i.hasExtra("codecs_paced")) memArgs.putInt("codecs_paced", i.getIntExtra("codecs_paced", 0));
        if (i.hasExtra("codecs_only")) memArgs.putString("codecs_only", i.getStringExtra("codecs_only"));
        if (i.hasExtra("codecs_render")) memArgs.putString("codecs_render", i.getStringExtra("codecs_render"));
        if (i.hasExtra("codecs_decoder")) memArgs.putString("codecs_decoder", i.getStringExtra("codecs_decoder"));
        if (i.hasExtra("codecs_input_size")) memArgs.putInt("codecs_input_size", i.getIntExtra("codecs_input_size", 0));
        if (i.hasExtra("web_anims")) memArgs.putInt("web_anims", i.getIntExtra("web_anims", -1));
        if (i.hasExtra("web_raf")) memArgs.putInt("web_raf", i.getIntExtra("web_raf", 1));
        if (i.hasExtra("sp_iterations")) memArgs.putInt("sp_iterations", i.getIntExtra("sp_iterations", 10));
        if (i.hasExtra("wake_ms")) memArgs.putInt("wake_ms", i.getIntExtra("wake_ms", 0));
        if (i.hasExtra("net_host")) memArgs.putString("net_host", i.getStringExtra("net_host"));
        if (i.hasExtra("net_port")) memArgs.putInt("net_port", i.getIntExtra("net_port", 0));
        // drag scene: unbuffered dispatch mode (Flutter/Chromium-style)
        if (i.hasExtra("drag_unbuffered")) memArgs.putBoolean("drag_unbuffered", i.getBooleanExtra("drag_unbuffered", false));
        // web scenes: extra CSS appended to the page (base64, so any characters survive am start)
        String css = i.getStringExtra("web_css_b64");
        if (css != null && !css.isEmpty()) {
            try {
                memArgs.putString("web_css", new String(android.util.Base64.decode(css, 0), "UTF-8"));
            } catch (Exception ignored) { }
        }
        String o = i.getStringExtra("orientation");
        if (o != null) orientation = o;
        SceneActivity.applyOrientation(this, orientation);
        List<String> ids = new ArrayList<>();
        String sc = i.getStringExtra("scenes");
        if (sc == null || sc.isEmpty()) {
            for (Bench.Scene s : Bench.SCENES) if (s.inAll) ids.add(s.id);
        } else {
            for (String s : sc.split(",")) if (Bench.find(s.trim()) != null) ids.add(s.trim());
        }
        Log.i(Bench.TAG, "AUTORUN label=" + label + " run=" + runId + " scenes=" + String.join(",", ids)
                + " duration_ms=" + durationMs + " warmup_ms=" + warmupMs + " overlay=" + overlay
                + " guided=" + guided + " force_auto=" + forceAuto + memArgsLog());
        info.setText(buildInfo());
        // Let the launch animation and first layout settle before the first scene.
        main.postDelayed(() -> startRun(ids), 1500);
    }

    // ---- UI --------------------------------------------------------------------------

    private TextView text(float sp, int color) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        return t;
    }

    private Button button(CharSequence label, int color) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        b.setTextColor(FG);
        b.setMinHeight(dp(72));
        b.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(color);
        b.setBackground(bg);
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        return b;
    }

    private View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        l.setPadding(pad, pad, pad, pad);
        sv.addView(l);
        Compat.padSystemBars(sv, 0, 0, 0, 0);

        TextView title = text(34, FG);
        title.setText("TsvBench");
        title.setTypeface(Typeface.DEFAULT_BOLD);
        l.addView(title);

        info = text(16, DIM);
        info.setText(buildInfo());
        l.addView(info);

        status = text(20, FG);
        status.setPadding(0, dp(8), 0, dp(8));
        status.setText("Ready");
        l.addView(status);

        Button all = button("Run all", ACCENT);
        all.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        all.setMinHeight(dp(80));
        all.setOnClickListener(v -> {
            label = "manual";
            runId = String.valueOf(System.currentTimeMillis());
            guided = true;
            forceAuto = true;
            memArgs = MemorySceneActivity.argsFrom(null, runId);
            List<String> ids = new ArrayList<>();
            for (Bench.Scene s : Bench.SCENES) if (s.inAll) ids.add(s.id);
            startRun(ids);
        });
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.bottomMargin = dp(12);
        l.addView(all, alp);
        buttons.add(all);

        // 2-column grid of scene buttons; each shows the scene's last result.
        LinearLayout row = null;
        for (int i = 0; i < Bench.SCENES.length; i++) {
            Bench.Scene s = Bench.SCENES[i];
            if (i % 2 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                l.addView(row, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            Button b = button(s.title, BTN);
            b.setMinHeight(dp(96));
            b.setOnClickListener(v -> {
                label = "manual-" + s.id;
                runId = String.valueOf(System.currentTimeMillis());
                guided = true;      // the brightness test from the UI is the guided one
                forceAuto = true;   // (adaptive mode on temporarily, if allowed)
                memArgs = MemorySceneActivity.argsFrom(null, runId);   // memory: defaults
                List<String> ids = new ArrayList<>();
                ids.add(s.id);
                startRun(ids);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
            lp.setMargins(i % 2 == 0 ? 0 : dp(6), dp(6), i % 2 == 0 ? dp(6) : 0, dp(6));
            row.addView(b, lp);
            buttons.add(b);
            sceneButtons.put(s.id, b);
            updateSceneButton(s.id);
        }

        writeSettingsBtn = button("Allow switching adaptive brightness on for the brightness test", BTN);
        writeSettingsBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        writeSettingsBtn.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                status.setText("Open Settings > Apps > Special app access > Modify system settings > TsvBench");
            }
        });
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = dp(6);
        l.addView(writeSettingsBtn, wlp);
        buttons.add(writeSettingsBtn);

        storageBox = new LinearLayout(this);
        storageBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(12);
        l.addView(storageBox, slp);
        showStorage();

        TextView rh = text(24, FG);
        rh.setText("Results");
        rh.setTypeface(Typeface.DEFAULT_BOLD);
        rh.setPadding(0, dp(20), 0, dp(4));
        l.addView(rh);

        results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        l.addView(results);

        TextView legend = text(16, DIM);
        legend.setPadding(0, dp(12), 0, 0);
        legend.setText("jank = frames the user saw as a hitch: produced 1.5+ refresh periods after "
                + "the previous frame, or finished after the frame-timeline deadline.\n"
                + "missed = vsyncs without a new frame. interval = time between produced frames "
                + "(16.7 ms ideal at 60 Hz).\n"
                + "cpu = UI thread + RenderThread work, gpu = GPU time, latency = intended vsync "
                + "to GPU done (pipelining included; NOT a jank measure).\n"
                + "Adaptive brightness: guided test of the light sensor and automatic brightness "
                + "(not part of Run all). It may switch adaptive brightness on for the test and "
                + "always switches it back.\n"
                + "Memory pressure: WebViews + bitmaps up to a target (default 350 MB) while an "
                + "animation runs; phases baseline, ramp, hold, release (not part of Run all). "
                + "The button shows the hold phase's fps and jank. Everything is freed at the end.");
        l.addView(legend);
        return sv;
    }

    private String memArgsLog() {
        StringBuilder sb = new StringBuilder();
        for (String k : MemorySceneActivity.INT_KEYS) {
            if (memArgs.containsKey(k)) sb.append(' ').append(k).append('=').append(memArgs.getInt(k));
        }
        return sb.toString();
    }

    private String buildInfo() {
        Display d = Compat.display(this);
        return Build.DISPLAY + "\nAndroid " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT
                + ")  " + (d != null ? String.format(Locale.US, "%.1f Hz", d.getRefreshRate()) : "")
                + "\nwarm-up " + warmupMs / 1000 + " s, measure " + durationMs / 1000 + " s per scene"
                + (overlay ? ", overlay on" : "");
    }

    private void updateSceneButton(String id) {
        Button b = sceneButtons.get(id);
        Bench.Scene s = Bench.find(id);
        if (b == null || s == null) return;
        SpannableStringBuilder sb = new SpannableStringBuilder(s.title);
        JSONObject r = lastByScene.get(id);
        if (r != null) {
            JSONObject e = r.optJSONObject("extra");
            String line;
            if (e != null && e.has("verdict")) {
                line = e.optString("verdict") + " · " + BrightnessAnalysis.fmtLux((float) num(e, "lux.median")) + " lux";
            } else if (e != null && "memory".equals(e.optString("kind"))) {
                line = fmtInt(num(e, "allocated.total_mb")) + " MB · jank " + Stats.f1(jank(r)) + "%";
            } else {
                line = r.has("error") && Double.isNaN(num(r, "fps")) ? "error"
                        : Stats.f1(num(r, "fps")) + " fps · jank " + Stats.f1(jank(r)) + "%";
            }
            int start = sb.length();
            sb.append('\n').append(line);
            sb.setSpan(new AbsoluteSizeSpan(18, true), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new ForegroundColorSpan(DIM), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        b.setText(sb);
    }

    /** One card per scene: 4 key numbers large, secondary numbers below. */
    /** Storage health card: wear estimates, spare blocks and free space (see StorageHealth). */
    private void showStorage() {
        if (storageBox == null) return;
        storageBox.removeAllViews();
        JSONObject o = StorageHealth.current(this);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(CARD);
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView h = text(22, FG);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        String type = o.optString("type", "?");
        h.setText("Storage health (" + ("emmc".equals(type) ? "eMMC" : "ufs".equals(type) ? "UFS" : type) + ")");
        c.addView(h);
        StringBuilder sb = new StringBuilder();
        if (o.optBoolean("readable")) {
            String v = o.optString("verdict", "UNKNOWN");
            TextView vt = text(32, "OK".equals(v) ? GOOD : "WARN".equals(v) ? WARN : "FAIL".equals(v) ? BAD : DIM);
            vt.setText(v);
            c.addView(vt);
            sb.append("Wear estimate A: ").append(o.optString("life_a_text", "-"))
              .append("\nWear estimate B: ").append(o.optString("life_b_text", "-"))
              .append("\nSpare blocks: ").append(o.optString("pre_eol_text", "-"));
            if (o.has("name")) {
                sb.append("\nChip: ").append(o.optString("name")).append(", made ").append(o.optString("date", "-"))
                  .append(", fw ").append(o.optString("fwrev", "-"));
            }
        } else {
            sb.append("Wear: not readable by apps on this build. Run tools/run-tsvbench.sh storage ")
              .append("(adb root) once; the values then show here.");
        }
        if (o.has("data_total_mb")) {
            sb.append(String.format(Locale.US, "\nData: %.1f of %.1f GB free",
                    o.optLong("data_free_mb") / 1024.0, o.optLong("data_total_mb") / 1024.0));
        }
        long at = o.optLong("measured_at_ms", 0);
        sb.append("\nSource: ").append(o.optString("source", "-"));
        if (at > 0) {
            sb.append(", ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(at)));
        }
        TextView d = text(16, DIM);
        d.setText(sb.toString());
        c.addView(d);
        storageBox.addView(c);
    }

    private View resultCard(JSONObject r) {
        JSONObject ex = r.optJSONObject("extra");
        if (ex != null && ex.has("verdict")) return brightnessCard(r, ex);
        if (ex != null && "memory".equals(ex.optString("kind"))) return memoryCard(r, ex);
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(CARD);
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));

        String id = r.optString("scene");
        Bench.Scene s = Bench.find(id);
        TextView h = text(22, FG);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setText(s != null ? s.title : id);
        c.addView(h);

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setPadding(0, dp(6), 0, dp(6));
        double fps = num(r, "fps"), jank = jank(r), missed = num(r, "frame_gaps_missed_vsyncs"),
                p99 = num(r, "frame_interval_ms.p99");
        keys.addView(keyCell(Stats.f1(fps), "fps", FG), keyLp());
        keys.addView(keyCell(Stats.f1(jank), "jank %", grade(jank, 1, 5)), keyLp());
        keys.addView(keyCell(fmtInt(missed), "missed", grade(missed, 5, 30)), keyLp());
        keys.addView(keyCell(Stats.f1(p99), "interval p99", grade(p99, 20, 34)), keyLp());
        c.addView(keys);

        StringBuilder sec = new StringBuilder();
        sec.append("interval p50/p90 ").append(Stats.f1(num(r, "frame_interval_ms.p50"))).append(" / ")
                .append(Stats.f1(num(r, "frame_interval_ms.p90"))).append(" ms\n")
                .append("cpu p50/p90 ").append(Stats.f1(num(r, "cpu_ms.p50"))).append(" / ")
                .append(Stats.f1(num(r, "cpu_ms.p90"))).append(" ms\ngpu p50/p90 ")
                .append(Stats.f1(num(r, "gpu_ms.p50"))).append(" / ")
                .append(Stats.f1(num(r, "gpu_ms.p90"))).append(" ms\n")
                .append("deadline-late ").append(Stats.f1(num(r, "over_deadline_pct"))).append(" %\n")
                .append("latency p50 ").append(Stats.f1(num(r, "latency_ms.p50"))).append(" ms (not jank)");
        JSONObject e = r.optJSONObject("extra");
        if (e != null && e.has("raf")) {
            sec.append("\nrAF ").append(Stats.f1(num(e, "raf.fps"))).append(" fps, >25 ms ")
                    .append(Stats.f1(num(e, "raf.over25_pct"))).append(" %\nrAF p50/90/99 ")
                    .append(Stats.f1(num(e, "raf.p50"))).append(" / ").append(Stats.f1(num(e, "raf.p90")))
                    .append(" / ").append(Stats.f1(num(e, "raf.p99"))).append(" ms");
        }
        if (e != null && e.has("rendered")) {
            sec.append("\nvideo ").append(Stats.f1(num(e, "render_fps"))).append(" fps shown\nlate-drop ")
                    .append(fmtInt(num(e, "dropped_late"))).append("  comp-drop ")
                    .append(fmtInt(num(e, "dropped_compositor"))).append("\n")
                    .append(e.optString("source")).append(": ").append(e.optString("encoder"))
                    .append("\n  -> ").append(e.optString("decoder"));
        }
        if (e != null && e.has("surface_a_fps")) {
            sec.append("\nSurfaceView A ").append(Stats.f1(num(e, "surface_a_fps"))).append(" fps");
        }
        TextView st = text(18, DIM);
        st.setTypeface(Typeface.MONOSPACE);
        st.setText(sec);
        c.addView(st);
        if (r.has("error")) {
            TextView err = text(18, BAD);
            err.setText("error: " + r.optString("error"));
            c.addView(err);
        }
        return c;
    }

    /** Brightness scene: verdict, plain-language summary, findings, steps. */
    private View brightnessCard(JSONObject r, JSONObject e) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(CARD);
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView h = text(22, FG);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setText("Adaptive brightness (" + e.optString("mode") + ")");
        c.addView(h);

        String verdict = e.optString("verdict");
        int vc = "PASS".equals(verdict) ? GOOD : "WARN".equals(verdict) ? WARN : BAD;
        TextView v = text(40, vc);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setText(verdict + "  ");
        c.addView(v);
        TextView scope = text(18, DIM);
        scope.setText("tested: " + e.optString("verdict_scope").replace("+", " + "));
        c.addView(scope);

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setPadding(0, dp(6), 0, dp(6));
        keys.addView(keyCell(BrightnessAnalysis.fmtLux((float) num(e, "lux.median")), "lux median", FG), keyLp());
        keys.addView(keyCell(fmtInt(num(e, "lux.events_total")), "readings", FG), keyLp());
        keys.addView(keyCell(fmtInt(num(e, "brightness.changes")), "bright. changes", FG), keyLp());
        double rev = num(e, "brightness.reversals_lux_stable");
        keys.addView(keyCell(fmtInt(rev), "flicker rev.", grade(rev, 1, 3)), keyLp());
        c.addView(keys);

        TextView sum = text(20, FG);
        sum.setText(e.optString("summary"));
        c.addView(sum);

        JSONArray fs = e.optJSONArray("findings");
        if (fs != null) {
            for (int i = 0; i < fs.length(); i++) {
                JSONObject f = fs.optJSONObject(i);
                if (f == null) continue;
                String lv = f.optString("level");
                TextView ft = text(18, "FAIL".equals(lv) ? BAD : "WARN".equals(lv) ? WARN : DIM);
                ft.setPadding(0, dp(4), 0, 0);
                ft.setText(lv + ": " + f.optString("text"));
                c.addView(ft);
            }
        }
        JSONArray st = e.optJSONArray("steps");
        if (st != null && st.length() > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < st.length(); i++) {
                JSONObject s = st.optJSONObject(i);
                if (s == null) continue;
                if (sb.length() > 0) sb.append('\n');
                sb.append(String.format(Locale.US, "%-4s %-9s lux %s->%s  bright %s->%s  resp %s",
                        s.optString("result"), s.optString("id"),
                        BrightnessAnalysis.fmtLux((float) num(s, "lux_before")),
                        BrightnessAnalysis.fmtLux((float) num(s, "lux_reached")),
                        BrightnessAnalysis.pct((float) num(s, "brightness_before")),
                        BrightnessAnalysis.pct((float) num(s, "brightness_reached")),
                        BrightnessAnalysis.sec(num(s, "response_ms"))));
            }
            TextView stv = text(16, FG);
            stv.setTypeface(Typeface.MONOSPACE);
            stv.setPadding(0, dp(8), 0, 0);
            stv.setText(sb);
            c.addView(stv);
        }
        JSONObject sen = e.optJSONObject("sensor");
        TextView sv = text(16, DIM);
        sv.setPadding(0, dp(8), 0, 0);
        JSONObject bri = e.optJSONObject("brightness");
        sv.setText((sen != null && sen.has("name") ? sen.optString("name") + " / " + sen.optString("vendor")
                + ", " + sen.optString("reporting_mode") + ", max " + sen.optString("max_range") + " lux"
                : "no light sensor")
                + "\nbrightness source: " + (bri != null ? bri.optString("source") : "-"));
        c.addView(sv);
        if (r.has("error")) {
            TextView err = text(18, BAD);
            err.setText("error: " + r.optString("error"));
            c.addView(err);
        }
        return c;
    }

    /** Memory scene: allocation and memory numbers, hold-phase smoothness, per-phase table. */
    private View memoryCard(JSONObject r, JSONObject e) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(CARD);
        c.setBackground(bg);
        c.setPadding(dp(14), dp(12), dp(14), dp(12));
        TextView h = text(22, FG);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setText("Memory pressure" + (e.optBoolean("partial") ? " (partial)" : ""));
        c.addView(h);

        LinearLayout keys = new LinearLayout(this);
        keys.setOrientation(LinearLayout.HORIZONTAL);
        keys.setPadding(0, dp(6), 0, dp(6));
        double jank = jank(r), missed = num(r, "frame_gaps_missed_vsyncs");
        keys.addView(keyCell(fmtInt(num(e, "allocated.total_mb")), "alloc MB", FG), keyLp());
        keys.addView(keyCell(fmtInt(num(e, "mem_info.avail_min_mb")), "min avail MB",
                e.optJSONObject("mem_info") != null && e.optJSONObject("mem_info").optBoolean("low_memory_seen")
                        ? BAD : FG), keyLp());
        keys.addView(keyCell(Stats.f1(jank), "hold jank %", grade(jank, 1, 5)), keyLp());
        keys.addView(keyCell(fmtInt(missed), "hold missed", grade(missed, 5, 30)), keyLp());
        c.addView(keys);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.US, "%-8s %6s %6s %6s %7s %6s", "phase", "s", "fps", "jank%", "avail", "pss"));
        JSONArray ph = e.optJSONArray("phases");
        if (ph != null) {
            for (int i = 0; i < ph.length(); i++) {
                JSONObject p = ph.optJSONObject(i);
                if (p == null) continue;
                sb.append('\n').append(String.format(Locale.US, "%-8s %6s %6s %6s %7s %6s", p.optString("name"),
                        Stats.f1(num(p, "duration_ms") / 1000.0), Stats.f1(num(p, "frames.fps")),
                        Stats.f1(num(p, "frames.jank_pct")), fmtInt(num(p, "avail_min_mb")),
                        fmtInt(num(p, "pss_kb") / 1024.0)));
            }
        }
        TextView tv = text(16, FG);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setText(sb);
        c.addView(tv);
        TextView leg = text(16, DIM);
        leg.setText("avail = lowest ActivityManager availMem in the phase (MB), pss = own process at phase end (MB)");
        c.addView(leg);

        TextView sum = text(18, FG);
        sum.setPadding(0, dp(6), 0, 0);
        sum.setText(e.optString("summary"));
        c.addView(sum);
        JSONObject a = e.optJSONObject("allocated");
        JSONObject rd = e.optJSONObject("renderer");
        TextView st = text(18, rd != null && rd.optBoolean("gone") ? BAD : DIM);
        st.setText("ramp stopped by: " + (a != null ? a.optString("stop_reason", "-") : "-")
                + "   trim events: " + (e.optJSONArray("trim_events") != null ? e.optJSONArray("trim_events").length() : 0)
                + "   renderer: " + (rd != null && rd.optBoolean("gone") ? "GONE" : "ok"));
        c.addView(st);
        if (r.has("error")) {
            TextView err = text(18, BAD);
            err.setText("error: " + r.optString("error"));
            c.addView(err);
        }
        return c;
    }

    private LinearLayout.LayoutParams keyLp() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    private View keyCell(String value, String name, int color) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        TextView v = text(28, color);
        v.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        v.setText(value);
        v.setSingleLine(true);
        TextView n = text(18, DIM);
        n.setText(name);
        c.addView(v);
        c.addView(n);
        return c;
    }

    private static int grade(double v, double ok, double bad) {
        if (Double.isNaN(v)) return DIM;
        return v < ok ? GOOD : v < bad ? WARN : BAD;
    }

    private void showResults(List<JSONObject> rs) {
        results.removeAllViews();
        for (JSONObject r : rs) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(10);
            results.addView(resultCard(r), lp);
        }
    }

    /** Fills the scene buttons from the newest results file (results survive app restarts). */
    private void loadLastResults() {
        try {
            File dir = getExternalFilesDir(null);
            File[] fs = dir == null ? null : dir.listFiles((d, n) -> n.startsWith("results-") && n.endsWith(".json"));
            if (fs == null) return;
            // newest first, and stop once every scene has a result (or after 100 files): a device that has run
            // thousands of tests would otherwise parse them all on every start (seconds on a slow device)
            java.util.Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            int read = 0;
            for (File f : fs) {
                if (read++ >= 100 || lastByScene.size() >= Bench.SCENES.length) break;
                byte[] buf = new byte[(int) f.length()];
                try (FileInputStream in = new FileInputStream(f)) {
                    int off = 0;
                    while (off < buf.length) {
                        int n = in.read(buf, off, buf.length - off);
                        if (n < 0) break;
                        off += n;
                    }
                }
                JSONObject root = new JSONObject(new String(buf, StandardCharsets.UTF_8));
                if (root.optInt("version", 1) < FrameCollector.VERSION) continue;
                JSONArray arr = root.optJSONArray("scenes");
                if (arr == null) continue;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject r = arr.getJSONObject(i);
                    if (!lastByScene.containsKey(r.optString("scene"))) lastByScene.put(r.optString("scene"), r);
                }
            }
            for (String id : sceneButtons.keySet()) updateSceneButton(id);
        } catch (Exception e) {
            Log.w(Bench.TAG, "could not load previous results", e);
        }
    }

    // ---- run control -----------------------------------------------------------------

    private void startRun(List<String> ids) {
        if (running || ids.isEmpty()) return;
        running = true;
        runResults.clear();
        queue.clear();
        queue.addAll(ids);
        runStartMs = System.currentTimeMillis();
        envStart = Env.snapshot(this);
        for (Button b : buttons) { b.setEnabled(false); b.setAlpha(0.5f); }
        results.removeAllViews();
        runNext();
    }

    private void runNext() {
        current = queue.poll();
        if (current == null) {
            finishRun();
            return;
        }
        Bench.Scene s = Bench.find(current);
        status.setText("Running " + s.title + " ...");
        sceneStartMs = System.currentTimeMillis();
        Log.i(Bench.TAG, "START label=" + label + " run=" + runId + " scene=" + s.id);
        Intent i = new Intent(this, s.cls);
        i.putExtra(Bench.EXTRA_SCENE, s.id);
        i.putExtra(Bench.EXTRA_WARMUP_MS, warmupMs);
        i.putExtra(Bench.EXTRA_DURATION_MS, durationMs);
        i.putExtra(Bench.EXTRA_TAIL_MS, tailMs);
        i.putExtra(Bench.EXTRA_RAW_FRAMES, rawFrames);
        i.putExtra(Bench.EXTRA_ORIENTATION, orientation);
        i.putExtra(Bench.EXTRA_OVERLAY, overlay);
        i.putExtra(Bench.EXTRA_GUIDED, guided);
        i.putExtra(Bench.EXTRA_FORCE_AUTO, forceAuto);
        i.putExtras(memArgs);
        i.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        startActivityForResult(i, REQ);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ || current == null) return;
        JSONObject r = Bench.take(current);
        if (r == null) {
            r = new JSONObject();
            try {
                r.put("scene", current);
                r.put("version", FrameCollector.VERSION);
                r.put("error", "no result (scene closed early?)");
            } catch (JSONException ignored) {
            }
        }
        try {  // wall-clock span of the scene, to line it up with the runner's system samples
            r.put("t_start_ms", sceneStartMs);
            r.put("t_end_ms", System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        runResults.add(r);
        writeResults(true);
        lastByScene.put(current, r);
        updateSceneButton(current);
        Log.i(Bench.TAG, logLine(label, runId, r));
        showResults(runResults);
        current = null;
        // Short pause so the previous window is gone and the system settles.
        main.postDelayed(this::runNext, 1000);
    }

    private void finishRun() {
        running = false;
        for (Button b : buttons) { b.setEnabled(true); b.setAlpha(1f); }
        String path = writeResults(false);
        status.setText("Done: " + label + (path != null ? "\nsaved " + path : "\nsaving failed"));
        showResults(runResults);
        Log.i(Bench.TAG, "DONE label=" + label + " run=" + runId + " file=" + path);
    }

    /**
     * Writes the results file (same name every time, overwritten). Called after every scene with partial=true, so a
     * scene that kills the app (the memory scene) does not lose the scenes before it; the file then says
     * "partial": true. The final call after the last scene writes the complete file.
     */
    private String writeResults(boolean partial) {
        String path = null;
        try {
            JSONObject root = new JSONObject();
            root.put("tool", "TsvBench");
            root.put("version", FrameCollector.VERSION);
            root.put("label", label);
            root.put("run_id", runId);
            if (partial) root.put("partial", true);
            SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            root.put("time", iso.format(new Date(runStartMs)));
            root.put("time_ms", runStartMs);
            JSONObject b = new JSONObject();
            b.put("display", Build.DISPLAY);
            b.put("fingerprint", Build.FINGERPRINT);
            b.put("model", Build.MODEL);
            b.put("release", Build.VERSION.RELEASE);
            b.put("sdk", Build.VERSION.SDK_INT);
            b.put("incremental", Build.VERSION.INCREMENTAL);
            root.put("build", b);
            root.put("storage", StorageHealth.current(this));
            JSONObject env = new JSONObject();
            env.put("start", envStart != null ? envStart : new JSONObject());
            env.put("end", Env.snapshot(this));
            root.put("env", env);
            Display d = Compat.display(this);
            if (d != null) Stats.put(root, "refresh_hz", d.getRefreshRate());
            root.put("density_dpi", getResources().getDisplayMetrics().densityDpi);
            root.put("warmup_ms", warmupMs);
            root.put("duration_ms", durationMs);
            root.put("orientation", orientation);
            root.put("overlay", overlay);
            JSONArray arr = new JSONArray();
            for (JSONObject r : runResults) arr.put(r);
            root.put("scenes", arr);

            File dir = getExternalFilesDir(null);
            if (dir == null) dir = getFilesDir();
            SimpleDateFormat ts = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
            File f = new File(dir, "results-" + ts.format(new Date(runStartMs)) + "-" + label + ".json");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            }
            path = f.getAbsolutePath();
        } catch (Exception e) {
            Log.e(Bench.TAG, "writing results failed", e);
        }
        return path;
    }

    // ---- formatting ------------------------------------------------------------------

    static double num(JSONObject o, String path) {
        Object cur = o;
        for (String k : path.split("\\.")) {
            if (!(cur instanceof JSONObject)) return Double.NaN;
            cur = ((JSONObject) cur).opt(k);
        }
        return cur instanceof Number ? ((Number) cur).doubleValue() : Double.NaN;
    }

    /** New-definition jank; v1 files' jank_pct meant something else and is ignored. */
    static double jank(JSONObject r) {
        return r.optInt("version", 1) >= 2 ? num(r, "jank_pct") : Double.NaN;
    }

    /** One key=value line per scene, for scripts. */
    static String logLine(String label, String runId, JSONObject r) {
        StringBuilder sb = new StringBuilder("RESULT label=").append(label).append(" run=").append(runId)
                .append(" scene=").append(r.optString("scene"));
        String[][] keys = {
            {"frames", "frames"}, {"fps", "fps"}, {"jank_pct", "jank_pct"},
            {"gap_jank_pct", "gap_jank_pct"}, {"over_deadline_pct", "over_deadline_pct"},
            {"missed_vsyncs", "missed_vsyncs"},
            {"iv_p50", "frame_interval_ms.p50"}, {"iv_p90", "frame_interval_ms.p90"},
            {"iv_p99", "frame_interval_ms.p99"}, {"iv_max", "frame_interval_ms.max"},
            {"cpu_p50", "cpu_ms.p50"}, {"cpu_p90", "cpu_ms.p90"},
            {"gpu_p50", "gpu_ms.p50"}, {"gpu_p90", "gpu_ms.p90"}, {"gpu_p99", "gpu_ms.p99"},
            {"latency_p50", "latency_ms.p50"}, {"latency_p99", "latency_ms.p99"},
            {"main_missed_vsyncs", "choreographer.missed_vsyncs"},
            {"raf_fps", "extra.raf.fps"}, {"raf_p50", "extra.raf.p50"}, {"raf_p90", "extra.raf.p90"},
            {"raf_p99", "extra.raf.p99"}, {"raf_over25_pct", "extra.raf.over25_pct"},
            {"raf_over33_pct", "extra.raf.over33_pct"},
            {"surface_a_fps", "extra.surface_a_fps"},
            {"video_rendered", "extra.rendered"}, {"video_dropped_late", "extra.dropped_late"},
            {"video_dropped_comp", "extra.dropped_compositor"}, {"video_fps", "extra.render_fps"},
        };
        for (String[] k : keys) {
            double v = num(r, k[1]);
            if (!Double.isNaN(v)) sb.append(' ').append(k[0]).append('=').append(Stats.f2(v));
        }
        JSONObject ex = r.optJSONObject("extra");
        if (ex != null && ex.has("verdict")) {
            sb.append(" verdict=").append(ex.optString("verdict")).append(" mode=").append(ex.optString("mode"))
                    .append(" sensor_state=").append(ex.optString("sensor_state"));
            String[][] bk = {
                {"lux_events", "lux.events_total"}, {"lux_rate", "lux.rate_hz"}, {"lux_min", "lux.min"},
                {"lux_median", "lux.median"}, {"lux_max", "lux.max"}, {"lux_noise_pct", "lux.noise_pct"},
                {"br_start", "brightness.start"}, {"br_end", "brightness.end"},
                {"br_changes", "brightness.changes"}, {"br_reversals", "brightness.reversals"},
                {"br_reversals_stable", "brightness.reversals_lux_stable"},
            };
            for (String[] k : bk) {
                double v = num(ex, k[1]);
                if (!Double.isNaN(v)) sb.append(' ').append(k[0]).append('=').append(Stats.f2(v));
            }
        }
        if (ex != null && "memory".equals(ex.optString("kind"))) {
            String[][] mk = {
                {"mem_alloc_mb", "allocated.total_mb"}, {"mem_bitmap_mb", "allocated.bitmap_mb"},
                {"mem_java_mb", "allocated.java_mb"}, {"mem_web_mb", "allocated.web_canvas_mb"},
                {"mem_webviews", "webviews_loaded"}, {"mem_avail_min_mb", "mem_info.avail_min_mb"},
                {"mem_avail_base_mb", "mem_info.avail_baseline_mb"},
                {"mem_avail_end_mb", "mem_info.avail_release_end_mb"},
            };
            for (String[] k : mk) {
                double v = num(ex, k[1]);
                if (!Double.isNaN(v)) sb.append(' ').append(k[0]).append('=').append(Stats.f2(v));
            }
            JSONObject a = ex.optJSONObject("allocated"), rd = ex.optJSONObject("renderer");
            JSONArray tr = ex.optJSONArray("trim_events");
            sb.append(" mem_stop=").append(a != null ? a.optString("stop_reason", "-") : "-")
                    .append(" mem_trims=").append(tr != null ? tr.length() : 0)
                    .append(" mem_renderer_gone=").append(rd != null && rd.optBoolean("gone"));
        }
        if (r.has("error")) sb.append(" error=\"").append(r.optString("error").replace('"', '\'')).append('"');
        return sb.toString();
    }

    private static String fmtInt(double v) {
        return Double.isNaN(v) ? "-" : String.valueOf(Math.round(v));
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }
}
