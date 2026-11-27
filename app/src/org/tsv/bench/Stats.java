package org.tsv.bench;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Locale;

/** Small numeric helpers: a growable float list and percentile summaries. */
final class Stats {
    private Stats() {}

    static final class FloatList {
        private float[] a = new float[1024];
        private int n;

        void add(float v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        int size() { return n; }

        float get(int i) { return a[i]; }

        float[] sorted() {
            float[] c = Arrays.copyOf(a, n);
            Arrays.sort(c);
            return c;
        }

        float[] raw() { return Arrays.copyOf(a, n); }

        void clear() { n = 0; }
    }

    static final class LongList {
        private long[] a = new long[1024];
        private int n;

        void add(long v) {
            if (n == a.length) a = Arrays.copyOf(a, n * 2);
            a[n++] = v;
        }

        int size() { return n; }

        long get(int i) { return a[i]; }

        void clear() { n = 0; }
    }

    /** Nearest-rank percentile of an ascending array; NaN if empty. */
    static float pct(float[] sorted, double p) {
        if (sorted.length == 0) return Float.NaN;
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.length) idx = sorted.length - 1;
        return sorted[idx];
    }

    static float avg(float[] v) {
        if (v.length == 0) return Float.NaN;
        double s = 0;
        for (float f : v) s += f;
        return (float) (s / v.length);
    }

    /** Share (percent) of values strictly greater than threshold. */
    static float pctOver(float[] v, float threshold) {
        if (v.length == 0) return Float.NaN;
        int c = 0;
        for (float f : v) if (f > threshold) c++;
        return 100f * c / v.length;
    }

    /** {n, avg, p50, p90, p95, p99, max} in ms. */
    static JSONObject summary(float[] sorted) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("n", sorted.length);
        put(o, "avg", avg(sorted));
        put(o, "p50", pct(sorted, 50));
        put(o, "p90", pct(sorted, 90));
        put(o, "p95", pct(sorted, 95));
        put(o, "p99", pct(sorted, 99));
        put(o, "max", sorted.length == 0 ? Float.NaN : sorted[sorted.length - 1]);
        return o;
    }

    /** JSON cannot hold NaN; store null instead, round to 0.01. */
    static void put(JSONObject o, String k, double v) throws JSONException {
        if (Double.isNaN(v) || Double.isInfinite(v)) o.put(k, JSONObject.NULL);
        else o.put(k, Math.round(v * 100.0) / 100.0);
    }

    static String f1(double v) {
        return Double.isNaN(v) ? "-" : String.format(Locale.US, "%.1f", v);
    }

    static String f2(double v) {
        return Double.isNaN(v) ? "-" : String.format(Locale.US, "%.2f", v);
    }
}
