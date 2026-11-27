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
    static final String EXTRA_ORIENTATION = "orientation";
    static final String EXTRA_OVERLAY = "overlay";

    static final class Scene {
        final String id;
        final String title;
        final Class<? extends Activity> cls;

        Scene(String id, String title, Class<? extends Activity> cls) {
            this.id = id;
            this.title = title;
            this.cls = cls;
        }
    }

    static final Scene[] SCENES = {
        new Scene("list", "List scroll", ListSceneActivity.class),
        new Scene("layers", "Layer stack / composition", LayerSceneActivity.class),
        new Scene("canvas", "Canvas 2D shapes", CanvasSceneActivity.class),
        new Scene("anim", "Animated UI cards", AnimSceneActivity.class),
        new Scene("web", "WebView dashboard", WebSceneActivity.class),
        new Scene("video", "Video decode (H.264)", VideoSceneActivity.class),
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
