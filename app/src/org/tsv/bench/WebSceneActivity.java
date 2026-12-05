package org.tsv.bench;

import android.util.Log;
import android.view.View;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Scene 5: WebView with a bundled dashboard-like page (assets/dashboard.html): CSS-animated
 * cards, a scrolling list, a clock updated every second, transforms. The page scrolls itself
 * with a time-based triangle path from requestAnimationFrame and records rAF intervals,
 * which are returned through the TsvBenchJs interface when the measurement ends.
 */
public class WebSceneActivity extends SceneActivity {
    private WebView web;
    private volatile ExtrasCallback pending;

    @Override
    protected boolean readyOnCreate() { return false; }

    @Override
    protected View createContent() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBlockNetworkLoads(true);
        web.setBackgroundColor(0xFF111111);
        web.setVerticalScrollBarEnabled(false);
        web.addJavascriptInterface(new Bridge(), "TsvBenchJs");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                sceneReady();
            }
        });
        web.loadUrl(pageUrl());
        return web;
    }

    /** Page to load; subclasses show another bundled page. */
    protected String pageUrl() {
        return "file:///android_asset/dashboard.html";
    }

    @Override
    protected void onMeasureStart() {
        web.evaluateJavascript("window.tsvStart && tsvStart()", null);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        pending = cb;
        web.evaluateJavascript("window.tsvStop ? tsvStop() : TsvBenchJs.report('[]')", null);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private final class Bridge {
        @JavascriptInterface
        public void report(String json) {
            ExtrasCallback cb = pending;
            pending = null;
            if (cb == null) return;
            JSONObject e = new JSONObject();
            try {
                // Either an array of rAF intervals, or {iv: [...], extra: {...}} from pages that
                // report more (the extra fields are copied into the result as they are).
                JSONArray arr;
                if (json.trim().startsWith("{")) {
                    JSONObject o = new JSONObject(json);
                    arr = o.getJSONArray("iv");
                    JSONObject x = o.optJSONObject("extra");
                    if (x != null) e.put("page", x);
                } else {
                    arr = new JSONArray(json);
                }
                float[] iv = new float[arr.length()];
                for (int i = 0; i < iv.length; i++) iv[i] = (float) arr.getDouble(i);
                float[] sorted = iv.clone();
                java.util.Arrays.sort(sorted);
                JSONObject raf = Stats.summary(sorted);
                Stats.put(raf, "fps", iv.length / (durationMs / 1000f));
                Stats.put(raf, "over16_pct", Stats.pctOver(iv, 16.7f));
                Stats.put(raf, "over25_pct", Stats.pctOver(iv, 1.5f * periodMs));
                Stats.put(raf, "over33_pct", Stats.pctOver(iv, 33.4f));
                e.put("raf", raf);
            } catch (JSONException ex) {
                Log.w(Bench.TAG, "bad rAF report", ex);
                try { e.put("raf_error", String.valueOf(ex.getMessage())); } catch (JSONException ignored) { }
            }
            cb.done(e);
        }
    }
}
