package org.tsv.bench;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.content.res.TypedArray;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reads the system brightness state for the brightness scene, and (only with WRITE_SETTINGS,
 * which the user or `appops` must grant) switches adaptive brightness on temporarily and back.
 *
 * Brightness sources, best first; the first one that works is used for the whole run:
 *   "brightness_info": Display.getBrightnessInfo() (hidden API, usually blocked for apps):
 *                      the actual, ramped display brightness.
 *   "sysfs":           /sys/class/backlight/X/actual_brightness (usually denied by SELinux).
 *   "setting_float":   Settings.System screen_brightness_float.
 *   "setting":         Settings.System SCREEN_BRIGHTNESS (0-255).
 * Since Android 12 the framework writes the auto-brightness target into the setting, so the
 * setting follows adaptive brightness, but only as the target value (the ramp isn't visible).
 */
final class BrightnessProbe {
    static final int MANUAL = Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL;
    static final int AUTO = Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC;
    private static final String FLOAT_KEY = "screen_brightness_float";
    private static final String PREFS = "brightness_restore";

    private final Context ctx;
    private final ContentResolver cr;
    String source = "setting";
    final JSONObject sources = new JSONObject();

    private boolean floatOk = true;
    private Method infoMethod;
    private Field infoB, infoMin, infoMax;
    private Display display;
    private File sysActual;
    private float sysMaxVal = Float.NaN;

    BrightnessProbe(Context c) {
        ctx = c;
        cr = c.getContentResolver();
    }

    // ---- reading ---------------------------------------------------------------------

    int mode() {
        return Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, -1);
    }

    int setting() {
        return Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, -1);
    }

    float settingFloat() {
        if (!floatOk) return Float.NaN;
        try {
            return Settings.System.getFloat(cr, FLOAT_KEY, Float.NaN);
        } catch (Throwable t) {
            floatOk = false;
            return Float.NaN;
        }
    }

    boolean canWrite() {
        try {
            return Settings.System.canWrite(ctx);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Tries each source once and picks the best working one. */
    void init(Display d) {
        display = d;
        try {
            // Hidden API: expected to fail on a normal app (hidden API policy).
            infoMethod = Display.class.getMethod("getBrightnessInfo");
            Object bi = infoMethod.invoke(d);
            if (bi == null) throw new IllegalStateException("null BrightnessInfo");
            Class<?> c = bi.getClass();
            infoB = c.getField("brightness");
            infoMin = c.getField("brightnessMinimum");
            infoMax = c.getField("brightnessMaximum");
            if (Float.isNaN(readInfo())) throw new IllegalStateException("no value");
            put("brightness_info", "ok");
            source = "brightness_info";
        } catch (Throwable t) {
            infoMethod = null;
            put("brightness_info", t.getClass().getSimpleName());
        }
        try {
            File dir = new File("/sys/class/backlight");
            String[] names = dir.list();
            if (names == null || names.length == 0) throw new IllegalStateException("not listable");
            File base = new File(dir, names[0]);
            File a = new File(base, "actual_brightness");
            sysMaxVal = readNum(new File(base, "max_brightness"));
            if (!(sysMaxVal > 0)) throw new IllegalStateException("max_brightness unreadable");
            if (Float.isNaN(readNum(a))) a = new File(base, "brightness");
            if (Float.isNaN(readNum(a))) throw new IllegalStateException("brightness unreadable");
            sysActual = a;
            put("sysfs", "ok " + names[0] + "/" + a.getName() + " max " + (int) sysMaxVal);
            if ("setting".equals(source)) source = "sysfs";
        } catch (Throwable t) {
            sysActual = null;
            put("sysfs", t.getClass().getSimpleName() + (t.getMessage() != null ? ": " + t.getMessage() : ""));
        }
        float f = settingFloat();
        put("setting_float", Float.isNaN(f) ? "unavailable" : "ok");
        if ("setting".equals(source) && !Float.isNaN(f)) source = "setting_float";
        put("setting", setting() >= 0 ? "ok" : "unavailable");
        put("used", source);
    }

    private void put(String k, String v) {
        try {
            sources.put(k, v);
        } catch (JSONException ignored) {
        }
    }

    private float readInfo() {
        try {
            Object bi = infoMethod.invoke(display);
            float b = infoB.getFloat(bi), lo = infoMin.getFloat(bi), hi = infoMax.getFloat(bi);
            if (!(hi > lo)) return Float.NaN;
            return clamp01((b - lo) / (hi - lo));
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    private static float readNum(File f) {
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String l = r.readLine();
            return l == null ? Float.NaN : Float.parseFloat(l.trim());
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /** Current brightness normalized to 0..1 from the chosen source; NaN if unknown. */
    float readNorm() {
        switch (source) {
            case "brightness_info":
                return readInfo();
            case "sysfs":
                float v = readNum(sysActual);
                return Float.isNaN(v) ? Float.NaN : clamp01(v / sysMaxVal);
            case "setting_float":
                float f = settingFloat();
                if (!Float.isNaN(f)) return clamp01(f);
                // fall through to the int setting
            default:
                int s = setting();
                return s < 0 ? Float.NaN : clamp01(s / 255f);
        }
    }

    /** Smallest change of readNorm() that is a real change (quantization of the source). */
    float quantum() {
        switch (source) {
            case "sysfs":
                return Math.max(1f / sysMaxVal, 0.001f);
            case "brightness_info":
            case "setting_float":
                return 0.002f;
            default:
                return 1f / 255f;
        }
    }

    static float clamp01(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    // ---- writing (temporary) -----------------------------------------------------------

    boolean setMode(int m) {
        try {
            return Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, m);
        } catch (Throwable t) {
            Log.w(Bench.TAG, "brightness: setting mode failed", t);
            return false;
        }
    }

    boolean setSetting(int v) {
        try {
            return Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, v);
        } catch (Throwable t) {
            Log.w(Bench.TAG, "brightness: setting brightness failed", t);
            return false;
        }
    }

    /** Remembered before changing anything, so a crash or kill can still be undone later. */
    static void saveRestore(Context c, int mode, int brightness) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("pending", true).putInt("mode", mode).putInt("brightness", brightness)
                .commit();
    }

    static void clearRestore(Context c) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit();
    }

    /** Puts mode and brightness back; true if both read back as the original values. */
    boolean restore(int mode, int brightness) {
        boolean ok = true;
        if (mode >= 0 && mode() != mode) ok = setMode(mode);
        // Adaptive brightness wrote its own value into the setting meanwhile.
        if (brightness >= 0 && mode == MANUAL && setting() != brightness) ok &= setSetting(brightness);
        ok = ok && (mode < 0 || mode() == mode) && (brightness < 0 || mode != MANUAL || setting() == brightness);
        if (ok) clearRestore(ctx);
        return ok;
    }

    /** Called at app start: undoes a temporary change left by a killed brightness scene. */
    static void restorePending(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean("pending", false)) return;
        int mode = p.getInt("mode", -1), b = p.getInt("brightness", -1);
        boolean ok = new BrightnessProbe(c).restore(mode, b);
        Log.w(Bench.TAG, "brightness: restored settings left by an interrupted test: mode=" + mode
                + " brightness=" + b + (ok ? " ok" : " FAILED"));
        if (!ok) clearRestore(c);   // don't retry forever (permission may be gone)
    }

    // ---- framework configuration (read-only, informational) ----------------------------

    static final class Config {
        float[] levels = new float[0];        // lux thresholds
        float[] values = new float[0];        // backlight 0-255, one more than levels
        int brightenMs = 4000, darkenMs = 8000;
        final JSONObject json = new JSONObject();

        /** Approximate brightness (0..1) of the configured curve at this lux; NaN if none. */
        float curveAt(float lux) {
            if (values.length == 0 || values.length != levels.length + 1 || Float.isNaN(lux)) return Float.NaN;
            float prevLux = 0, prevVal = values[0];
            if (lux <= 0) return values[0] / 255f;
            for (int i = 0; i < levels.length; i++) {
                float l = levels[i], v = values[i + 1];
                if (lux <= l) {
                    float f = l > prevLux ? (lux - prevLux) / (l - prevLux) : 1f;
                    return clamp01((prevVal + f * (v - prevVal)) / 255f);
                }
                prevLux = l;
                prevVal = v;
            }
            return clamp01(values[values.length - 1] / 255f);
        }
    }

    static Config readConfig() {
        Config c = new Config();
        Resources r = Resources.getSystem();
        c.levels = array(r, "config_autoBrightnessLevels");
        c.values = array(r, "config_autoBrightnessLcdBacklightValues");
        c.brightenMs = integer(r, "config_autoBrightnessBrighteningLightDebounce", 4000);
        c.darkenMs = integer(r, "config_autoBrightnessDarkeningLightDebounce", 8000);
        try {
            c.json.put("available", bool(r, "config_automatic_brightness_available"));
            c.json.put("levels_lux", toJson(c.levels));
            c.json.put("backlight_values", toJson(c.values));
            c.json.put("brightening_debounce_ms", c.brightenMs);
            c.json.put("darkening_debounce_ms", c.darkenMs);
            c.json.put("note", "framework resources; a display device config may override them");
        } catch (JSONException ignored) {
        }
        return c;
    }

    private static float[] array(Resources r, String name) {
        try {
            int id = r.getIdentifier(name, "array", "android");
            if (id == 0) return new float[0];
            try {
                int[] a = r.getIntArray(id);
                float[] f = new float[a.length];
                for (int i = 0; i < a.length; i++) f[i] = a[i];
                return f;
            } catch (Throwable t) {
                TypedArray ta = r.obtainTypedArray(id);
                float[] f = new float[ta.length()];
                for (int i = 0; i < f.length; i++) f[i] = ta.getFloat(i, Float.NaN);
                ta.recycle();
                return f;
            }
        } catch (Throwable t) {
            return new float[0];
        }
    }

    private static int integer(Resources r, String name, int def) {
        try {
            int id = r.getIdentifier(name, "integer", "android");
            return id == 0 ? def : r.getInteger(id);
        } catch (Throwable t) {
            return def;
        }
    }

    private static Object bool(Resources r, String name) {
        try {
            int id = r.getIdentifier(name, "bool", "android");
            return id == 0 ? JSONObject.NULL : (Object) r.getBoolean(id);
        } catch (Throwable t) {
            return JSONObject.NULL;
        }
    }

    private static JSONArray toJson(float[] a) throws JSONException {
        JSONArray j = new JSONArray();
        for (float f : a) j.put(Float.isNaN(f) ? JSONObject.NULL : (Object) (double) f);
        return j;
    }
}
