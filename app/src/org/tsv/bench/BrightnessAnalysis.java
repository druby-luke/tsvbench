package org.tsv.bench;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Recorded data of the brightness scene and its evaluation. All times are ms of
 * SystemClock.elapsedRealtime() relative to the scene start; brightness is 0..1.
 *
 * Verdict = worst finding (FAIL > WARN > PASS). INFO findings never change the verdict.
 */
final class BrightnessAnalysis {
    private BrightnessAnalysis() {}

    static final int PASS = 0, INFO = 0, WARN = 1, FAIL = 2;
    static final String[] LEVEL = {"PASS", "WARN", "FAIL"};

    /** A brightness move of this size (0..1) counts as a reaction / a swing. */
    static final float REACT = 0.02f;
    /** Lux is "stable" if (max+1)/(min+1) over the look-back stays below this. */
    static final float STABLE_RATIO = 1.3f;

    static final class Step {
        final String id, title, text;
        final int expect;           // -1 darker, +1 brighter, 0 baseline
        final long durMs;
        long startMs = -1, endMs = -1;
        JSONObject result;          // filled when the step ends

        Step(String id, String title, String text, int expect, long durMs) {
            this.id = id;
            this.title = title;
            this.text = text;
            this.expect = expect;
            this.durMs = durMs;
        }
    }

    static final class Data {
        boolean guided, partial;
        // sensor
        boolean sensorPresent, registered, continuous;
        JSONObject sensorInfo = new JSONObject();
        float maxRange = Float.NaN, minDelayUs;
        long registerMs = -1;
        final Stats.LongList evT = new Stats.LongList();
        final Stats.FloatList evLux = new Stats.FloatList();
        final Stats.FloatList evLatency = new Stats.FloatList();
        final Stats.LongList evTs = new Stats.LongList();
        int accuracyChanges = -1, lastAccuracy = -1;
        int flushRequested, flushCompleted;
        final Stats.FloatList flushLatency = new Stats.FloatList();
        // brightness samples (every SAMPLE_MS)
        final Stats.LongList sT = new Stats.LongList();
        final Stats.FloatList sBr = new Stats.FloatList();
        final Stats.FloatList sLux = new Stats.FloatList();   // last reported lux (held)
        final Stats.FloatList sSetting = new Stats.FloatList();
        final Stats.FloatList sMode = new Stats.FloatList();
        long measureStartMs = -1, measureEndMs = -1;
        // system
        int modeStart = -1, settingStart = -1, modeEnd = -1, settingEnd = -1;
        boolean canWrite, forceAuto, modeChangedByTest;
        long modeChangeMs = -1;
        String modeChangeError;
        Boolean restored;
        float windowOverride = -1f;
        String brSource = "setting";
        float quantum = 1f / 255f;
        JSONObject sources = new JSONObject();
        BrightnessProbe.Config config = new BrightnessProbe.Config();
        final List<Step> steps = new ArrayList<>();

        long winStart() { return measureStartMs >= 0 ? measureStartMs : 0; }

        long winEnd() {
            if (measureEndMs >= 0) return measureEndMs;
            return sT.size() > 0 ? sT.get(sT.size() - 1) : winStart();
        }
    }

    // ---- helpers -----------------------------------------------------------------------

    static float median(List<Float> v) {
        if (v.isEmpty()) return Float.NaN;
        float[] a = new float[v.size()];
        for (int i = 0; i < a.length; i++) a[i] = v.get(i);
        Arrays.sort(a);
        return Stats.pct(a, 50);
    }

    /** Held lux samples (non-NaN) in [from, to]. */
    static List<Float> luxIn(Data d, long from, long to) {
        List<Float> o = new ArrayList<>();
        for (int i = 0; i < d.sT.size(); i++) {
            long t = d.sT.get(i);
            if (t >= from && t <= to && !Float.isNaN(d.sLux.get(i))) o.add(d.sLux.get(i));
        }
        return o;
    }

    static List<Float> brIn(Data d, long from, long to) {
        List<Float> o = new ArrayList<>();
        for (int i = 0; i < d.sT.size(); i++) {
            long t = d.sT.get(i);
            if (t >= from && t <= to && !Float.isNaN(d.sBr.get(i))) o.add(d.sBr.get(i));
        }
        return o;
    }

    /** Brightness at (the last sample at or before) t; NaN if none. */
    static float brAt(Data d, long t) {
        float v = Float.NaN;
        for (int i = 0; i < d.sT.size() && d.sT.get(i) <= t; i++) if (!Float.isNaN(d.sBr.get(i))) v = d.sBr.get(i);
        return v;
    }

    static float ratio(float a, float b) {
        return (Math.max(a, 0) + 1f) / (Math.max(b, 0) + 1f);
    }

    /** (max+1)/(min+1) of held lux in [from, to]; 1 if no data. */
    static float luxSpread(Data d, long from, long to) {
        float lo = Float.MAX_VALUE, hi = -Float.MAX_VALUE;
        for (float v : luxIn(d, from, to)) {
            lo = Math.min(lo, v);
            hi = Math.max(hi, v);
        }
        return hi < lo ? 1f : ratio(hi, lo);
    }

    /** Share of window samples with adaptive mode on. */
    static float autoShare(Data d, long from, long to) {
        int n = 0, on = 0;
        for (int i = 0; i < d.sT.size(); i++) {
            long t = d.sT.get(i);
            if (t < from || t > to) continue;
            n++;
            if (d.sMode.get(i) == BrightnessProbe.AUTO) on++;
        }
        return n == 0 ? 0f : (float) on / n;
    }

    static String fmtLux(float v) {
        if (Float.isNaN(v)) return "-";
        return v < 10 ? String.format(Locale.US, "%.1f", v) : String.valueOf(Math.round(v));
    }

    static String pct(float v) {
        return Float.isNaN(v) ? "-" : Math.round(v * 100) + "%";
    }

    static String sec(double ms) {
        return Double.isNaN(ms) ? "-" : String.format(Locale.US, "%.1f s", ms / 1000.0);
    }

    // ---- per step (also used live by the UI) ---------------------------------------------

    /** Evaluates one finished guided step. Fields: see README. */
    static JSONObject step(Data d, Step s, Step prev, boolean autoOn) {
        JSONObject o = new JSONObject();
        try {
            o.put("id", s.id);
            o.put("expect", s.expect < 0 ? "darker" : s.expect > 0 ? "brighter" : "none");
            o.put("duration_ms", s.endMs - s.startMs);
            long refFrom = prev != null ? Math.max(prev.startMs, s.startMs - 2000) : s.startMs;
            long refTo = prev != null ? s.startMs : Math.min(s.endMs, s.startMs + 1500);
            float before = median(luxIn(d, refFrom, refTo));
            float reached = median(luxIn(d, Math.max(s.startMs, s.endMs - 2000), s.endMs));
            float r = ratio(reached, before);
            Stats.put(o, "lux_before", before);
            Stats.put(o, "lux_reached", reached);
            Stats.put(o, "lux_ratio", r);
            boolean seen = s.expect < 0 ? r <= 0.6f : s.expect > 0 ? r >= 1.6f : true;
            o.put("light_change_seen", seen);

            // When did the light change? First sample past the geometric midpoint.
            long change = s.startMs;
            if (seen && s.expect != 0) {
                double mid = Math.sqrt((Math.max(before, 0) + 1.0) * (Math.max(reached, 0) + 1.0));
                for (int i = 0; i < d.sT.size(); i++) {
                    long t = d.sT.get(i);
                    if (t < s.startMs || t > s.endMs) continue;
                    double v = Math.max(d.sLux.get(i), 0) + 1.0;
                    if (s.expect < 0 ? v <= mid : v >= mid) { change = t; break; }
                }
                o.put("light_change_ms", change - s.startMs);
            }
            float brBefore = brAt(d, change);
            List<Float> endBr = brIn(d, Math.max(change, s.endMs - 1000), s.endMs);
            float brReached = endBr.isEmpty() ? brAt(d, s.endMs) : median(endBr);
            Stats.put(o, "brightness_before", brBefore);
            Stats.put(o, "brightness_reached", brReached);
            float curve = d.config.curveAt(reached);
            Stats.put(o, "curve_brightness", curve);

            // Response: first move of REACT in the expected direction after the light change.
            double response = Double.NaN, settle = Double.NaN;
            float last = brBefore;
            for (int i = 0; i < d.sT.size(); i++) {
                long t = d.sT.get(i);
                float b = d.sBr.get(i);
                if (t < change || t > s.endMs || Float.isNaN(b) || Float.isNaN(brBefore)) continue;
                if (Double.isNaN(response) && s.expect != 0 && (b - brBefore) * s.expect >= REACT) response = t - change;
                if (!Float.isNaN(last) && Math.abs(b - last) >= d.quantum * 0.99f) settle = t - change;
                last = b;
            }
            Stats.put(o, "response_ms", response);
            Stats.put(o, "settle_ms", settle);
            boolean stillMoving = !Double.isNaN(settle) && change + settle > s.endMs - 800;
            o.put("still_changing_at_end", stillMoving);
            float delta = brReached - brBefore;
            Stats.put(o, "brightness_delta", delta);

            // Brightness seen earlier in the run at a similar light level (auto mode), if any.
            float ref = Float.NaN;
            for (int i = 0; i < d.sT.size() && d.sT.get(i) < s.startMs; i++) {
                float l = d.sLux.get(i), b = d.sBr.get(i);
                if (Float.isNaN(l) || Float.isNaN(b) || d.sMode.get(i) != BrightnessProbe.AUTO) continue;
                float q = ratio(l, reached);
                if (q > 0.67f && q < 1.5f) ref = b;
            }
            Stats.put(o, "reference_brightness", ref);

            int level = PASS;
            String note, reaction = "n/a";
            int debounce = s.expect > 0 ? d.config.brightenMs : d.config.darkenMs;
            if (s.expect == 0) {
                note = "baseline " + fmtLux(reached) + " lux, brightness " + pct(brReached);
            } else if (!seen) {
                level = WARN;
                reaction = "light_not_seen";
                note = "the sensor did not see the light change (lux " + fmtLux(before) + " -> "
                        + fmtLux(reached) + ")";
            } else if (!autoOn) {
                note = "sensor reacted (lux " + fmtLux(before) + " -> " + fmtLux(reached)
                        + "); adaptive brightness off, not judged";
            } else if (Float.isNaN(brBefore) || Float.isNaN(brReached)) {
                level = WARN;
                note = "brightness unreadable";
            } else if (delta * s.expect <= -REACT) {
                level = FAIL;
                reaction = "wrong_direction";
                note = "brightness went the WRONG way (" + pct(brBefore) + " -> " + pct(brReached) + ")";
            } else if (Double.isNaN(response) && s.endMs - change < debounce + 2500) {
                level = WARN;
                reaction = "inconclusive";
                note = "inconclusive: only " + sec(s.endMs - change) + " left after the light changed"
                        + " (the system waits ~" + sec(debounce) + "); do the step right when it starts";
            } else if (Double.isNaN(response)) {
                boolean atLimit = s.expect > 0
                        ? brBefore >= 0.97f || (!Float.isNaN(curve) && brBefore >= curve - 0.03f)
                        : brBefore <= 0.03f || (!Float.isNaN(curve) && brBefore <= curve + 0.03f);
                boolean asBefore = !Float.isNaN(ref) && Math.abs(brBefore - ref) <= 0.03f;
                if (atLimit || asBefore) {
                    reaction = "not_needed";
                    note = "no change needed: brightness already at " + pct(brBefore)
                            + (asBefore && !atLimit ? " (same as earlier at this light level)" : "");
                } else {
                    level = FAIL;
                    reaction = "none";
                    note = "brightness did not react within " + sec(s.endMs - change)
                            + " (stayed at " + pct(brBefore) + ")";
                }
            } else if (response > debounce + 3000) {
                level = WARN;
                reaction = "slow";
                note = "slow: reacted after " + sec(response) + " (expected within ~" + sec(debounce + 2000) + ")";
            } else {
                reaction = "ok";
                note = "reacted after " + sec(response) + ", " + pct(brBefore) + " -> " + pct(brReached);
            }
            if (level == PASS && stillMoving && s.expect != 0 && autoOn && seen) note += " (still changing at the end)";
            o.put("result", LEVEL[level]);
            o.put("reaction", reaction);
            o.put("note", note);
        } catch (JSONException ignored) {
        }
        return o;
    }

    // ---- whole run -------------------------------------------------------------------------

    private static final class Findings {
        final JSONArray arr = new JSONArray();
        int worst = PASS;
        final List<String> worstText = new ArrayList<>();

        void add(int level, boolean info, String code, String text) {
            JSONObject f = new JSONObject();
            try {
                f.put("level", info ? "INFO" : LEVEL[level]);
                f.put("code", code);
                f.put("text", text);
            } catch (JSONException ignored) {
            }
            arr.put(f);
            if (info) return;
            if (level > worst) {
                worst = level;
                worstText.clear();
            }
            if (level == worst && level > PASS) worstText.add(text);
        }

        void fail(String code, String text) { add(FAIL, false, code, text); }
        void warn(String code, String text) { add(WARN, false, code, text); }
        void info(String code, String text) { add(INFO, true, code, text); }
    }

    static JSONObject analyze(Data d) {
        JSONObject x = new JSONObject();
        Findings f = new Findings();
        try {
            long w0 = d.winStart(), w1 = d.winEnd(), dur = Math.max(1, w1 - w0);
            x.put("mode", d.guided ? "guided" : "passive");
            if (d.partial) x.put("partial", true);
            x.put("measured_ms", dur);

            // ---- sensor ----
            x.put("sensor", d.sensorInfo);
            JSONObject lux = new JSONObject();
            int total = d.evT.size(), inWin = 0, changes = 0, backwards = 0, negative = 0, overRange = 0;
            Set<Float> distinct = new HashSet<>();
            Stats.FloatList iv = new Stats.FloatList(), winVals = new Stats.FloatList(), diffs = new Stats.FloatList();
            long prevT = -1, maxGap = 0;
            float prevV = Float.NaN;
            int luxReversals = 0, lastSign = 0;
            boolean allZero = total > 0;
            for (int i = 0; i < total; i++) {
                long t = d.evT.get(i);
                float v = d.evLux.get(i);
                distinct.add(v);
                if (v != 0f) allZero = false;
                if (v < 0) negative++;
                if (!Float.isNaN(d.maxRange) && d.maxRange > 0 && v > d.maxRange * 1.01f) overRange++;
                if (i > 0 && d.evTs.get(i) < d.evTs.get(i - 1)) backwards++;
                if (i > 0 && v != d.evLux.get(i - 1)) changes++;
                if (t >= w0 && t <= w1) {
                    inWin++;
                    winVals.add(v);
                    if (prevT >= w0) iv.add(t - prevT);
                    maxGap = Math.max(maxGap, t - Math.max(prevT, w0));
                    if (!Float.isNaN(prevV)) {
                        float dv = v - prevV;
                        diffs.add(Math.abs(dv));
                        if (Math.abs(dv) > Math.max(1f, 0.05f * Math.abs(prevV))) {
                            int sg = dv > 0 ? 1 : -1;
                            if (lastSign != 0 && sg != lastSign) luxReversals++;
                            lastSign = sg;
                        }
                    }
                }
                prevT = t;
                prevV = v;
            }
            long lastEvent = total > 0 ? d.evT.get(total - 1) : -1;
            maxGap = Math.max(maxGap, w1 - Math.max(lastEvent, w0));
            lux.put("events_total", total);
            lux.put("events", inWin);
            Stats.put(lux, "rate_hz", inWin * 1000.0 / dur);
            if (d.registerMs >= 0 && total > 0) lux.put("first_event_ms", d.evT.get(0) - d.registerMs);
            List<Float> held = luxIn(d, w0, w1);
            float[] hs = new float[held.size()];
            for (int i = 0; i < hs.length; i++) hs[i] = held.get(i);
            Arrays.sort(hs);
            double mean = Stats.avg(hs), sd = Double.NaN;
            if (hs.length > 1) {
                double s2 = 0;
                for (float v : hs) s2 += (v - mean) * (v - mean);
                sd = Math.sqrt(s2 / (hs.length - 1));
            }
            float med = Stats.pct(hs, 50);
            Stats.put(lux, "min", hs.length == 0 ? Double.NaN : hs[0]);
            Stats.put(lux, "max", hs.length == 0 ? Double.NaN : hs[hs.length - 1]);
            Stats.put(lux, "median", med);
            Stats.put(lux, "mean", mean);
            Stats.put(lux, "stddev", sd);
            lux.put("distinct_values", distinct.size());
            lux.put("changes", changes);
            boolean stuck = total > 0 && distinct.size() == 1;
            lux.put("constant", stuck);
            lux.put("stuck_at_zero", allZero);
            // Noise: median successive change relative to the level; guided runs use the baseline.
            float noise = Float.NaN;
            Stats.FloatList nd = diffs;
            float nlevel = med;
            if (d.guided && !d.steps.isEmpty() && d.steps.get(0).endMs > 0) {
                Step b = d.steps.get(0);
                nd = new Stats.FloatList();
                List<Float> bl = new ArrayList<>();
                for (int i = 1; i < total; i++) {
                    long t = d.evT.get(i);
                    if (t >= b.startMs && t <= b.endMs) {
                        nd.add(Math.abs(d.evLux.get(i) - d.evLux.get(i - 1)));
                        bl.add(d.evLux.get(i));
                    }
                }
                nlevel = median(bl);
            }
            if (nd.size() >= 5 && !Float.isNaN(nlevel)) {
                noise = 100f * Stats.pct(nd.sorted(), 50) / Math.max(nlevel, 1f);
            }
            Stats.put(lux, "noise_pct", noise);
            lux.put("reversals", luxReversals);
            float[] ivs = iv.sorted();
            JSONObject ivj = new JSONObject();
            Stats.put(ivj, "p50", Stats.pct(ivs, 50));
            Stats.put(ivj, "p90", Stats.pct(ivs, 90));
            Stats.put(ivj, "max", ivs.length == 0 ? Double.NaN : ivs[ivs.length - 1]);
            lux.put("interval_ms", ivj);
            lux.put("max_gap_ms", maxGap);
            // The first event right after registerListener() is usually the framework's cached
            // last value (on-change sensors replay it), carrying the timestamp of when that value was
            // measured, possibly hours ago. Judge latency only on fresh readings.
            Stats.FloatList fresh = new Stats.FloatList();
            for (int k = 0; k < d.evLatency.size(); k++) {
                boolean initial = k == 0 && d.registerMs >= 0 && d.evT.get(0) - d.registerMs < 1000;
                if (!initial) fresh.add(d.evLatency.get(k));
            }
            if (d.evLatency.size() > 0 && d.registerMs >= 0 && d.evT.get(0) - d.registerMs < 1000)
                Stats.put(lux, "initial_event_age_ms", d.evLatency.get(0));
            lux.put("fresh_events", fresh.size());
            float[] lat = fresh.sorted();
            JSONObject latj = new JSONObject();
            Stats.put(latj, "p50", Stats.pct(lat, 50));
            Stats.put(latj, "p90", Stats.pct(lat, 90));
            lux.put("event_latency_ms", latj);
            lux.put("timestamps_backwards", backwards);
            JSONObject fl = new JSONObject();
            fl.put("requested", d.flushRequested);
            fl.put("completed", d.flushCompleted);
            Stats.put(fl, "latency_ms_p50", Stats.pct(d.flushLatency.sorted(), 50));
            lux.put("flush", fl);
            if (d.accuracyChanges >= 0) lux.put("accuracy", d.lastAccuracy);
            x.put("lux", lux);

            String state;
            if (!d.sensorPresent) {
                state = "missing";
                f.fail("no_sensor", "No light sensor (TYPE_LIGHT) found, so adaptive brightness can't work.");
            } else if (!d.registered) {
                state = "register_failed";
                f.fail("register_failed", "The light sensor exists but could not be started.");
            } else if (total == 0) {
                state = "no_data";
                f.fail("no_data", "The light sensor sent no readings at all in " + sec(w1 - d.registerMs)
                        + " (flush " + d.flushCompleted + "/" + d.flushRequested + " answered): the sensor or its driver is dead.");
            } else {
                state = "ok";
                if (negative > 0 || overRange > 0) {
                    f.fail("invalid_values", "The sensor reported impossible values (" + negative + " negative, "
                            + overRange + " above its max range).");
                }
                if (d.continuous && lastEvent >= 0 && w1 - lastEvent > 5000 && dur > 6000) {
                    state = "stopped";
                    f.fail("stopped", "The sensor stopped reporting: last reading " + sec(w1 - lastEvent) + " before the end.");
                } else if (d.continuous && maxGap > 3000) {
                    f.warn("gaps", "The sensor paused for " + sec(maxGap) + " (it should report continuously).");
                }
                if (d.continuous && d.minDelayUs > 0 && dur > 5000) {
                    double expected = Math.min(1e6 / d.minDelayUs, 50.0);
                    double rate = inWin * 1000.0 / dur;
                    if (rate < 0.5 * expected) {
                        f.warn("low_rate", String.format(Locale.US,
                                "The sensor reports %.1f times/s, expected about %.0f.", rate, expected));
                    }
                }
                if (allZero) {
                    state = "zero";
                    if (d.guided) f.fail("stuck_zero", "The sensor always reads 0 lux, even with a flashlight: it is broken or covered.");
                    else f.warn("stuck_zero", "The sensor reads 0 lux the whole time (very dark room, covered sensor, or broken). Run the guided test.");
                } else if (stuck) {
                    state = "constant";
                    if (d.guided) f.fail("stuck", "The lux value never changed (" + fmtLux(d.evLux.get(0)) + " lux) although you covered and lit the sensor: it is stuck.");
                    else if (inWin >= 20) f.warn("stuck", "The lux value did not change at all over " + inWin + " readings: constant light or a stuck sensor. Run the guided test.");
                    else f.info("constant", "Lux stayed at " + fmtLux(d.evLux.get(0)) + " (only " + total + " reading"
                            + (total == 1 ? "" : "s") + "): normal for an on-change sensor in constant light.");
                }
                if (!Float.isNaN(noise) && noise > 25f && nlevel > 5f) {
                    f.warn("noisy", String.format(Locale.US, "The lux reading is noisy: it jumps by %.0f%% between readings in steady light.", noise));
                }
                if (backwards > 0) f.warn("timestamps", "Sensor timestamps went backwards " + backwards + " times (HAL bug).");
                float latP50 = Stats.pct(lat, 50);
                if (lat.length >= 3 && !Float.isNaN(latP50) && (latP50 > 1000f || latP50 < -100f)) {
                    f.warn("timestamps", String.format(Locale.US, "Sensor timestamps are off by %.0f ms from the arrival time (HAL clock bug).", latP50));
                }
            }
            x.put("sensor_state", state);

            // ---- system / brightness ----
            JSONObject sys = new JSONObject();
            sys.put("auto_mode_at_start", modeName(d.modeStart));
            float share = autoShare(d, w0, w1);
            boolean autoOn = share >= 0.5f;
            sys.put("auto_mode_during", autoOn ? "auto" : "manual");
            sys.put("auto_mode_end", modeName(d.modeEnd));
            sys.put("can_write_settings", d.canWrite);
            sys.put("force_auto_requested", d.forceAuto);
            sys.put("auto_enabled_by_test", d.modeChangedByTest);
            if (d.modeChangeError != null) sys.put("auto_enable_error", d.modeChangeError);
            if (d.restored != null) sys.put("restored", d.restored.booleanValue());
            sys.put("brightness_setting_start", d.settingStart);
            sys.put("brightness_setting_end", d.settingEnd);
            Stats.put(sys, "window_brightness_override", d.windowOverride);
            sys.put("brightness_sources", d.sources);
            x.put("system", sys);
            x.put("config", d.config.json);

            JSONObject br = new JSONObject();
            br.put("source", d.brSource);
            List<Float> bw = brIn(d, w0, w1);
            float bmin = Float.NaN, bmax = Float.NaN;
            for (float v : bw) {
                bmin = Float.isNaN(bmin) ? v : Math.min(bmin, v);
                bmax = Float.isNaN(bmax) ? v : Math.max(bmax, v);
            }
            Stats.put(br, "start", bw.isEmpty() ? Float.NaN : bw.get(0));
            Stats.put(br, "end", bw.isEmpty() ? Float.NaN : bw.get(bw.size() - 1));
            Stats.put(br, "min", bmin);
            Stats.put(br, "max", bmax);

            // Changes, change episodes, and direction reversals (hysteresis REACT).
            int brChanges = 0, reversals = 0, revStable = 0, unexplained = 0, maxRev20 = 0;
            List<Long> revTimes = new ArrayList<>();
            float prev = Float.NaN, ext = Float.NaN, anchor = Float.NaN;
            int dir = 0;
            long lastChangeT = -100000;
            long ignoreUntil = d.modeChangeMs >= 0 ? d.modeChangeMs + 10000 : -1;
            long lookback = Math.max(d.config.brightenMs, d.config.darkenMs) + 7000L;
            // A reaction comes up to one debounce after the light change: look back further.
            long stableLookback = Math.max(d.config.brightenMs, d.config.darkenMs) + 4000L;
            for (int i = 0; i < d.sT.size(); i++) {
                long t = d.sT.get(i);
                float b = d.sBr.get(i);
                if (t < w0 || t > w1 || Float.isNaN(b)) continue;
                if (!Float.isNaN(prev) && Math.abs(b - prev) >= d.quantum * 0.99f) {
                    brChanges++;
                    if (t - lastChangeT > 1500 && t > ignoreUntil) {
                        // New change episode: was there a light change shortly before?
                        if (luxSpread(d, t - lookback, t) < 1.15f) unexplained++;
                    }
                    lastChangeT = t;
                }
                prev = b;
                if (Float.isNaN(anchor)) { anchor = b; continue; }
                boolean rev = false;
                if (dir == 0) {
                    if (b - anchor >= REACT) { dir = 1; ext = b; }
                    else if (anchor - b >= REACT) { dir = -1; ext = b; }
                } else if (dir > 0) {
                    if (b > ext) ext = b;
                    else if (ext - b >= REACT) { rev = true; dir = -1; ext = b; }
                } else {
                    if (b < ext) ext = b;
                    else if (b - ext >= REACT) { rev = true; dir = 1; ext = b; }
                }
                if (rev && t > ignoreUntil) {
                    reversals++;
                    revTimes.add(t);
                    if (luxSpread(d, t - stableLookback, t) < STABLE_RATIO) revStable++;
                }
            }
            for (int i = 0; i < revTimes.size(); i++) {
                int n = 0;
                for (int j = i; j < revTimes.size() && revTimes.get(j) - revTimes.get(i) <= 20000; j++) n++;
                maxRev20 = Math.max(maxRev20, n);
            }
            br.put("changes", brChanges);
            br.put("reversals", reversals);
            br.put("reversals_lux_stable", revStable);
            br.put("max_reversals_20s", maxRev20);
            br.put("changes_without_light_change", unexplained);
            Stats.put(br, "curve_at_median_lux", d.config.curveAt(med));
            x.put("brightness", br);

            String scope = autoOn ? "sensor+brightness" : "sensor";
            if (bw.isEmpty()) {
                f.warn("brightness_unreadable", "The screen brightness could not be read.");
            }
            if (!autoOn) {
                String why = d.modeChangeError != null ? " The test could not switch it on (" + d.modeChangeError
                        + "; allow \"Modify system settings\" for TsvBench)." : "";
                if (d.guided) f.warn("auto_off", "Adaptive brightness is off, so only the sensor was tested." + why);
                else f.info("auto_off", "Adaptive brightness is off: only the sensor was checked." + why);
            }
            if (d.modeChangedByTest) {
                f.info("auto_temp", "Adaptive brightness was switched on for this test only.");
                if (d.restored == null || !d.restored) {
                    f.warn("restore_failed", "Could not put your brightness settings back (mode "
                            + modeName(d.modeStart) + ", brightness " + d.settingStart + "/255). Check Settings > Display.");
                }
            }
            if (!"brightness_info".equals(d.brSource) && !"sysfs".equals(d.brSource)) {
                f.info("source", "Brightness was read from the system setting (the target the framework sets), "
                        + "not from the panel; the fade between values isn't visible.");
            }
            if (d.windowOverride >= 0) f.info("window_override", "This window overrides the brightness; adaptive brightness can't act.");

            if (autoOn && !bw.isEmpty()) {
                // The guided steps cause at most one reversal per 20 s; more is oscillation.
                // If lux bounces along, the sensor probably sees the screen's own light.
                String fb = luxReversals * 2 >= reversals && reversals >= 3
                        ? " The lux reading bounces along with it: the sensor probably sees the screen's own light (feedback loop)." : "";
                if (revStable >= 3 || maxRev20 >= 3) {
                    f.fail("oscillation", "Brightness bounces up and down (" + reversals + " reversals, "
                            + maxRev20 + " within 20 s, " + revStable + " in steady light): adaptive brightness oscillates." + fb);
                } else if (revStable == 2 || (!d.guided && maxRev20 == 2)) {
                    f.warn("oscillation", "Brightness reversed direction " + reversals
                            + " times (" + revStable + " in steady light): possible oscillation." + fb);
                }
                if (unexplained > 0) {
                    f.warn("change_without_light", "Brightness changed " + unexplained
                            + " time" + (unexplained == 1 ? "" : "s") + " without a change in light (the slider, another app, or a bug).");
                }
            }

            // ---- guided steps ----
            JSONArray steps = new JSONArray();
            List<String[]> stepFindings = new ArrayList<>();
            int stimSteps = 0, seenSteps = 0, noReaction = 0;
            Step prevStep = null;
            for (Step s : d.steps) {
                if (s.startMs < 0 || s.endMs < 0) break;
                JSONObject so = s.result != null ? s.result : step(d, s, prevStep, autoOn);
                steps.put(so);
                prevStep = s;
                if (s.expect == 0) continue;
                stimSteps++;
                if (so.optBoolean("light_change_seen")) seenSteps++;
                if ("none".equals(so.optString("reaction"))) noReaction++;
                String res = so.optString("result");
                String txt = s.title + ": " + so.optString("note");
                if ("FAIL".equals(res) || ("WARN".equals(res) && so.optBoolean("light_change_seen"))) {
                    stepFindings.add(new String[]{res, "step_" + s.id, txt});
                }
            }
            if (d.guided && autoOn && noReaction > 0 && brChanges == 0 && !bw.isEmpty()) {
                f.fail("ignores_light", "Adaptive brightness is on and the sensor saw the light change (lux "
                        + fmtLux(hs[0]) + " to " + fmtLux(hs[hs.length - 1]) + "), but the screen brightness never changed.");
            }
            for (String[] sf : stepFindings) {
                if ("FAIL".equals(sf[0])) f.fail(sf[1], sf[2]);
                else f.warn(sf[1], sf[2]);
            }
            if (stimSteps > 0 && "ok".equals(state)) {
                if (seenSteps == 0) {
                    f.fail("no_light_response", "The sensor did not see any of the light changes (cover / flashlight). "
                            + "Either the steps weren't done or the sensor doesn't react.");
                } else if (seenSteps < stimSteps) {
                    f.warn("steps_not_seen", (stimSteps - seenSteps) + " of " + stimSteps
                            + " light changes were not seen by the sensor (step skipped, or the sensor area was missed).");
                }
            }
            x.put("steps", steps);

            // ---- passive: lux moved a lot but brightness stayed put ----
            if (!d.guided && autoOn && "ok".equals(state) && brChanges == 0 && !held.isEmpty()) {
                float l0 = held.get(0);
                long upMs = 0, downMs = 0;
                for (int i = 1; i < d.sT.size(); i++) {
                    long t = d.sT.get(i);
                    if (t < w0 || t > w1 || Float.isNaN(d.sLux.get(i))) continue;
                    float r = ratio(d.sLux.get(i), l0);
                    long dt = t - d.sT.get(i - 1);
                    if (r >= 2f) upMs += dt;
                    if (r <= 0.5f) downMs += dt;
                }
                if (upMs >= d.config.brightenMs + 4000 || downMs >= d.config.darkenMs + 4000) {
                    f.warn("no_follow", "The light changed a lot (lux " + fmtLux(hs[0]) + "-" + fmtLux(hs[hs.length - 1])
                            + ") for several seconds, but the brightness never changed.");
                }
            }

            if (d.partial) f.info("partial", "The test was stopped early; results cover only the part that ran.");

            x.put("verdict", LEVEL[f.worst]);
            x.put("verdict_scope", scope);
            x.put("summary", summary(d, f, state, autoOn, med, brChanges));
            x.put("findings", f.arr);
            x.put("timeline", timeline(d));
        } catch (JSONException e) {
            try { x.put("analysis_error", e.toString()); } catch (JSONException ignored) { }
        }
        return x;
    }

    private static String summary(Data d, Findings f, String state, boolean autoOn, float med, int brChanges) {
        if (f.worst > PASS) {
            List<String> t = f.worstText.size() > 3 ? f.worstText.subList(0, 3) : f.worstText;
            return (f.worst == FAIL ? "Problem: " : "Check: ") + String.join(" ", t)
                    + (f.worstText.size() > 3 ? " (+" + (f.worstText.size() - 3) + " more)" : "");
        }
        StringBuilder sb = new StringBuilder("The light sensor works (")
                .append(d.evT.size()).append(" readings, about ").append(fmtLux(med)).append(" lux). ");
        if (!autoOn) {
            sb.append("Adaptive brightness was off, so only the sensor was checked.");
        } else if (d.guided) {
            sb.append("The brightness followed the light: darker when covered, brighter with more light, no flicker.");
        } else {
            sb.append(brChanges == 0 ? "The brightness stayed steady, as expected in steady light. "
                    : "The brightness changes matched light changes, no flicker. ")
                    .append("Run the guided test in the app to check the response to light changes.");
        }
        return sb.toString();
    }

    private static String modeName(int m) {
        return m == BrightnessProbe.AUTO ? "auto" : m == BrightnessProbe.MANUAL ? "manual" : "unknown";
    }

    /** Down-sampled series (every 500 ms, at most 600 points) plus raw lux events (at most 2000). */
    private static JSONObject timeline(Data d) throws JSONException {
        JSONObject o = new JSONObject();
        long w0 = d.winStart();
        int n = d.sT.size();
        int stride = Math.max(1, (int) Math.ceil(n / 600.0));
        // ~500 ms at the 200 ms sample rate, more when the run is long.
        stride = Math.max(stride, 2);
        JSONArray t = new JSONArray(), lux = new JSONArray(), br = new JSONArray(), set = new JSONArray(), au = new JSONArray();
        for (int i = 0; i < n; i += stride) {
            t.put(Math.round((d.sT.get(i) - w0) / 100.0) / 10.0);
            float l = d.sLux.get(i), b = d.sBr.get(i);
            lux.put(Float.isNaN(l) ? JSONObject.NULL : (Object) (Math.round(l * 10) / 10.0));
            br.put(Float.isNaN(b) ? JSONObject.NULL : (Object) (Math.round(b * 1000) / 1000.0));
            set.put((int) d.sSetting.get(i));
            au.put(d.sMode.get(i) == BrightnessProbe.AUTO ? 1 : 0);
        }
        o.put("t_s", t);
        o.put("lux", lux);
        o.put("brightness", br);
        o.put("setting", set);
        o.put("auto", au);
        JSONArray ev = new JSONArray();
        int es = Math.max(1, (int) Math.ceil(d.evT.size() / 2000.0));
        for (int i = 0; i < d.evT.size(); i += es) {
            JSONArray p = new JSONArray();
            p.put(Math.round((d.evT.get(i) - w0) / 10.0) / 100.0);
            p.put(Math.round(d.evLux.get(i) * 100) / 100.0);
            ev.put(p);
        }
        o.put("lux_events", ev);
        JSONArray st = new JSONArray();
        for (Step s : d.steps) {
            if (s.startMs < 0) break;
            JSONArray p = new JSONArray();
            p.put(s.id);
            p.put(Math.round((s.startMs - w0) / 100.0) / 10.0);
            p.put(s.endMs < 0 ? JSONObject.NULL : (Object) (Math.round((s.endMs - w0) / 100.0) / 10.0));
            st.put(p);
        }
        o.put("steps", st);
        return o;
    }
}
