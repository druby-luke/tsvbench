package org.tsv.bench;

import android.os.Environment;
import android.os.StatFs;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;

/**
 * Health of the built-in flash storage (eMMC or UFS) plus free space.
 *
 * Wear figures come from the kernel's sysfs view of the device's own health registers:
 * - eMMC (JEDEC 5.0+): life_time = two wear estimates (type A and type B memory), each in 10 %
 *   steps of the rated erase cycles used (0x01 = 0-10 %, ..., 0x0A = 90-100 %, 0x0B = beyond the
 *   rated life); pre_eol_info = reserved (spare) blocks: 0x01 normal, 0x02 warning (80 % used),
 *   0x03 urgent (90 % used). 0x00 = not reported.
 * - UFS: health_descriptor/life_time_estimation_a/_b and eol_info, same encoding.
 * Apps are usually not allowed to read these nodes (SELinux); then "readable" is false and only
 * free space is reported. The adb runner (tools/run-tsvbench.sh) fills the same fields in from a
 * root shell when it can.
 */
final class StorageHealth {
    private StorageHealth() {}

    private static final String[] EMMC_DIRS = {"/sys/block/mmcblk0/device"};
    private static final String[] UFS_DIRS = {
            "/sys/devices/platform/soc/1d84000.ufshc/health_descriptor",
            "/sys/devices/platform/soc/1d84000.ufs/health_descriptor",
            "/sys/bus/platform/drivers/ufshcd/*/health_descriptor"};

    static JSONObject collect() {
        JSONObject o = new JSONObject();
        try {
            StatFs data = new StatFs(Environment.getDataDirectory().getPath());
            o.put("data_total_mb", data.getTotalBytes() / (1024 * 1024));
            o.put("data_free_mb", data.getAvailableBytes() / (1024 * 1024));
            o.put("source", "app");
            boolean done = false;
            for (String dir : EMMC_DIRS) {
                String life = read(dir + "/life_time");
                String eol = read(dir + "/pre_eol_info");
                if (life == null && eol == null) continue;
                o.put("type", "emmc");
                putEmmc(o, dir, life, eol);
                done = true;
                break;
            }
            if (!done) {
                for (String dir : UFS_DIRS) {
                    if (dir.contains("*")) continue; // globbing needs a shell; the runner covers it
                    String a = read(dir + "/life_time_estimation_a");
                    String b = read(dir + "/life_time_estimation_b");
                    String eol = read(dir + "/eol_info");
                    if (a == null && b == null && eol == null) continue;
                    o.put("type", "ufs");
                    putLife(o, a, b, eol);
                    done = true;
                    break;
                }
            }
            o.put("readable", done);
            if (!done) {
                o.put("type", new File("/sys/block/mmcblk0").exists() ? "emmc" : "unknown");
                o.put("note", "wear registers not readable by apps; run with tools/run-tsvbench.sh (adb root) to add them");
            }
        } catch (JSONException ignored) {
        }
        return o;
    }

    private static void putEmmc(JSONObject o, String dir, String life, String eol) throws JSONException {
        String a = null, b = null;
        if (life != null) {
            String[] p = life.trim().split("\\s+");
            if (p.length >= 2) { a = p[0]; b = p[1]; }
        }
        putLife(o, a, b, eol);
        putIf(o, "name", read(dir + "/name"));
        putIf(o, "manfid", read(dir + "/manfid"));
        putIf(o, "date", read(dir + "/date"));
        putIf(o, "fwrev", read(dir + "/fwrev"));
    }

    private static void putLife(JSONObject o, String a, String b, String eol) throws JSONException {
        Integer la = parse(a), lb = parse(b), e = parse(eol);
        if (la != null) { o.put("life_a", la); o.put("life_a_text", lifeText(la)); }
        if (lb != null) { o.put("life_b", lb); o.put("life_b_text", lifeText(lb)); }
        if (e != null) { o.put("pre_eol", e); o.put("pre_eol_text", eolText(e)); }
        o.put("verdict", verdict(la, lb, e));
    }

    static String lifeText(int v) {
        if (v == 0) return "not reported";
        if (v >= 1 && v <= 10) return String.format(Locale.US, "%d-%d %% used", (v - 1) * 10, v * 10);
        if (v == 11) return "beyond rated life";
        return "reserved value";
    }

    static String eolText(int v) {
        switch (v) {
            case 0: return "not reported";
            case 1: return "normal";
            case 2: return "warning (80 % of spare blocks used)";
            case 3: return "urgent (90 % of spare blocks used)";
            default: return "reserved value";
        }
    }

    /** OK / WARN / FAIL from the worst wear estimate and the spare-block state. */
    static String verdict(Integer a, Integer b, Integer eol) {
        int worst = Math.max(a == null ? 0 : a, b == null ? 0 : b);
        if ((eol != null && eol >= 3) || worst >= 10) return "FAIL";
        if ((eol != null && eol == 2) || worst >= 8) return "WARN";
        if (worst == 0 && (eol == null || eol == 0)) return "UNKNOWN";
        return "OK";
    }

    /** One line for the main screen. */
    static String summary(JSONObject o) {
        StringBuilder sb = new StringBuilder("storage: ");
        sb.append(o.optString("type", "?"));
        if (o.has("data_free_mb")) {
            sb.append(String.format(Locale.US, ", data %.1f of %.1f GB free",
                    o.optLong("data_free_mb") / 1024.0, o.optLong("data_total_mb") / 1024.0));
        }
        if (o.optBoolean("readable")) {
            sb.append(", wear A ").append(o.optString("life_a_text", "-"))
              .append(", B ").append(o.optString("life_b_text", "-"))
              .append(", spare blocks ").append(o.optString("pre_eol_text", "-"))
              .append(" -> ").append(o.optString("verdict"));
        } else {
            sb.append(", wear: not readable by apps (use the adb runner)");
        }
        return sb.toString();
    }

    private static void putIf(JSONObject o, String k, String v) throws JSONException {
        if (v != null && !v.trim().isEmpty()) o.put(k, v.trim());
    }

    private static Integer parse(String s) {
        if (s == null) return null;
        s = s.trim();
        try {
            return s.startsWith("0x") || s.startsWith("0X") ? Integer.parseInt(s.substring(2), 16) : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String read(String path) {
        try (BufferedReader r = new BufferedReader(new FileReader(path))) {
            String l = r.readLine();
            return l == null ? null : l.trim();
        } catch (Exception e) {
            return null;
        }
    }
}
