package org.tsv.bench;

import android.app.Activity;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/** Scene registry and in-process result hand-off between scene activities and MainActivity. */
final class Bench {
    private Bench() {}

    static final String TAG = "TsvBench";

    static final String EXTRA_SCENE = "scene";
    static final String EXTRA_WARMUP_MS = "warmup_ms";
    static final String EXTRA_DURATION_MS = "duration_ms";
    static final String EXTRA_RAW_FRAMES = "raw_frames";
    static final String EXTRA_TAIL_MS = "tail_ms";
    static final String EXTRA_ORIENTATION = "orientation";
    static final String EXTRA_OVERLAY = "overlay";
    static final String EXTRA_GUIDED = "guided";
    static final String EXTRA_FORCE_AUTO = "force_auto";

    static final class Scene {
        final String id;
        final String title;
        final Class<? extends Activity> cls;
        /** Part of "Run all" and of autorun without --es scenes (the smoothness scenes). */
        final boolean inAll;

        Scene(String id, String title, Class<? extends Activity> cls) {
            this(id, title, cls, true);
        }

        Scene(String id, String title, Class<? extends Activity> cls, boolean inAll) {
            this.id = id;
            this.title = title;
            this.cls = cls;
            this.inAll = inAll;
        }
    }

    static final Scene[] SCENES = {
        new Scene("list", "List scroll", ListSceneActivity.class),
        new Scene("layers", "Layer stack / composition", LayerSceneActivity.class),
        new Scene("stopgo", "Layer stack, stop and go", StopGoSceneActivity.class, false),
        new Scene("canvas", "Canvas 2D shapes", CanvasSceneActivity.class),
        new Scene("anim", "Animated UI cards", AnimSceneActivity.class),
        new Scene("web", "WebView dashboard", WebSceneActivity.class),
        // WebGL in a WebView: light shader (WebView/driver path) and heavy shader (GPU throughput, GPU soaks).
        new Scene("webgl", "WebGL in a WebView (light shader)", WebGlSceneActivity.class, false),
        new Scene("webgl-heavy", "WebGL heavy shader (GPU load)", WebGlHeavySceneActivity.class, false),
        // Not part of Run all: unpainted areas during hard WebView flings (guard for paint/raster-area flags).
        new Scene("webfling", "WebView fling: unpainted areas", WebFlingSceneActivity.class, false),
        // Heavy smart-home dashboard (shadow DOM, SVG, live updates, blur), for driver/OS A/B tests.
        new Scene("hadash", "Heavy home dashboard", HaDashSceneActivity.class, false),
        // wb-42: idle update latency (calm dashboard, scripted gaps); long duration, not in Run all.
        new Scene("idleupd", "Idle dashboard update latency", IdleUpdSceneActivity.class, false),
        new Scene("video", "Video decode (H.264)", VideoSceneActivity.class),
        // Not a smoothness scene: checks the light sensor and adaptive brightness.
        new Scene("brightness", "Adaptive brightness", BrightnessSceneActivity.class, false),
        // Memory-pressure workload for kernel memory A/B tests (smoothness under pressure).
        new Scene("memory", "Memory pressure", MemorySceneActivity.class, false),
        // Not a smoothness scene: still scaling/crop cases for a display CRC check.
        new Scene("tiles", "Still scaled tiles (CRC)", TilesSceneActivity.class, false),
        // Not a smoothness scene: first flings after a cold start (needs the runner: run-tsvbench.sh entry).
        new Scene("entry", "Entry / first fling", EntrySceneActivity.class, false),
        // Not a smoothness scene: offscreen OpenGL ES microbenchmarks (draw overhead, fill, upload, FBO switch).
        new Scene("glbench", "OpenGL microbench (offscreen)", GlBenchSceneActivity.class, false),
        // Not a smoothness scene: raw CPU, memory bandwidth and DRAM latency numbers.
        new Scene("compute", "CPU and memory", ComputeSceneActivity.class, false),
        // Not a smoothness scene: Speedometer 3 web-app score (needs a pushed copy, see the README).
        new Scene("speedometer", "Speedometer (web apps)", SpeedometerSceneActivity.class, false),
        // Responsiveness and voice-satellite hardware (named only). touch: guided, or unattended with the runner's
        // injected swipes; wake: driven by the runner (screen off / power key); audio: speaker and microphone.
        new Scene("touch", "Touch rate and latency", TouchSceneActivity.class, false),
        // perf-backlog 62: raw-sample drag measurement with the uinput robot (named only, runner-driven).
        new Scene("drag", "Drag: raw input samples per frame", DragSceneActivity.class, false),
        new Scene("wake", "Wake-up time (runner-driven)", WakeSceneActivity.class, false),
        new Scene("audio", "Speaker and microphone", AudioSceneActivity.class, false),
        // Storage speed in the app's files dir (the runner drops the page cache before the reads, root) and the
        // video codecs: list plus a decode test of the clips the runner pushes (H.264, HEVC, VP8, VP9).
        new Scene("io", "Storage read/write", IoSceneActivity.class, false),
        new Scene("codecs", "Video codecs", CodecsSceneActivity.class, false),
        // Peripherals (named only): sensors, Wi-Fi against a peer on the host (tools/netserver.py), Bluetooth LE scan.
        new Scene("sensors", "Sensors", SensorsSceneActivity.class, false),
        new Scene("net", "Wi-Fi and network", NetSceneActivity.class, false),
        new Scene("ble", "Bluetooth LE scan", BleSceneActivity.class, false),
    };

    static Scene find(String id) {
        for (Scene s : SCENES) if (s.id.equals(id)) return s;
        return null;
    }

    /** Last result per scene id, written by SceneActivity just before it finishes. */
    static final Map<String, JSONObject> results = new LinkedHashMap<>();

    static synchronized void put(String id, JSONObject r) {
        results.put(id, r);
    }

    static synchronized JSONObject take(String id) {
        return results.remove(id);
    }
}
