package org.tsv.bench;

import android.os.SystemClock;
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
    /** First WebView of this process: its creation includes loading the WebView provider. */
    private static boolean webViewCreatedBefore;
    private boolean firstInProcess;
    private long tCreate, tCreated, tLoad, tVisible, tFinished;
    private boolean cssApplied;

    @Override
    protected boolean readyOnCreate() { return false; }

    @Override
    protected View createContent() {
        tCreate = SystemClock.elapsedRealtimeNanos();
        firstInProcess = !webViewCreatedBefore;
        webViewCreatedBefore = true;
        web = new WebView(this);
        tCreated = SystemClock.elapsedRealtimeNanos();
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
            public void onPageCommitVisible(WebView v, String url) {
                if (tVisible == 0) tVisible = SystemClock.elapsedRealtimeNanos();
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (tFinished == 0) tFinished = SystemClock.elapsedRealtimeNanos();
                String css = getIntent().getStringExtra("web_css");
                if (css != null && !css.isEmpty() && !cssApplied) {
                    cssApplied = true;
                    v.evaluateJavascript("(function(){var s=document.createElement('style');s.textContent="
                            + JSONObject.quote(css) + ";document.head.appendChild(s);})()", r -> sceneReady());
                    return;
                }
                sceneReady();
            }
        });
        tLoad = SystemClock.elapsedRealtimeNanos();
        web.loadUrl(pageUrl());
        return web;
    }

    /** The scene's WebView (null after onDestroy). */
    protected WebView webView() {
        return web;
    }

    /** Page to load; subclasses show another bundled page. */
    protected String pageUrl() {
        // web_anims: keep only the first N CSS animations running (-1 = all, about 222); web_raf 0: no
        // requestAnimationFrame loop (no JS scroll, no rAF intervals; for traces of compositor-only animation).
        int anims = getIntent().getIntExtra("web_anims", -1);
        int raf = getIntent().getIntExtra("web_raf", 1);
        if (anims < 0 && raf != 0) return "file:///android_asset/dashboard.html";
        return "file:///android_asset/dashboard.html?anims=" + anims + "&raf=" + (raf != 0 ? 1 : 0);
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
            try {
                e.put("load", loadTimes());
                String css = getIntent().getStringExtra("web_css");
                if (css != null && !css.isEmpty()) e.put("web_css", css);
            } catch (JSONException ignored) { }
            cb.done(e);
        }
    }

    /** WebView creation and page load times (ms); the page is bundled, so no network is involved. */
    private JSONObject loadTimes() throws JSONException {
        JSONObject l = new JSONObject();
        l.put("first_webview_in_process", firstInProcess);
        Stats.put(l, "webview_create_ms", (tCreated - tCreate) / 1e6f);
        if (tVisible > 0) Stats.put(l, "first_visible_ms", (tVisible - tLoad) / 1e6f);
        if (tFinished > 0) Stats.put(l, "page_finished_ms", (tFinished - tLoad) / 1e6f);
        if (tFinished > 0) Stats.put(l, "create_to_finished_ms", (tFinished - tCreate) / 1e6f);
        return l;
    }
}
