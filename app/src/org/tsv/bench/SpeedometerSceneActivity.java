package org.tsv.bench;

import android.util.Log;
import android.view.View;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Speedometer 3.x (BrowserBench, BSD-2-Clause, WebKit/Apple, Google, Mozilla, Microsoft) in a WebView: how fast
 * the WebView runs web-app work (JavaScript, DOM, style, layout) as a score, the main-thread cost that the
 * smoothness scenes do not show. Not a smoothness scene and not part of "Run all"; one run takes several minutes.
 *
 * TsvBench has no network permission, so the benchmark is not bundled and not downloaded by the app: the runner
 * pushes a pinned copy into the app's own files dir (getExternalFilesDir()/speedometer, see the README), and this
 * scene serves it from a private origin through shouldInterceptRequest. Extras: "sp_iterations" (default 10,
 * Speedometer's own default). Result in extra: score, its 95 % confidence delta, the score per iteration,
 * validity, the copy's version file and the mean time per suite (ms).
 */
public class SpeedometerSceneActivity extends SceneActivity {
    static final String ORIGIN = "https://speedometer.tsvbench.invalid/";
    private static final boolean DEBUG = false;
    private WebView web;
    private File root;
    private final JSONObject out = new JSONObject();
    private volatile boolean finished;

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    /** Up to 30 min on a slow device (10 iterations of ~1-3 min each). */
    @Override
    protected long extraTimeoutMs() { return 30L * 60_000L; }

    @Override
    protected View createContent() {
        File ext = getExternalFilesDir(null);
        root = ext == null ? null : new File(ext, "speedometer");
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        web.setBackgroundColor(0xFFFFFFFF);
        web.addJavascriptInterface(new Bridge(), "TsvBenchSp");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR || m.messageLevel() == ConsoleMessage.MessageLevel.WARNING)
                    Log.w(Bench.TAG, "speedometer console: " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                WebResourceResponse r = serve(req.getUrl().toString());
                if (DEBUG) Log.i(Bench.TAG, "sp " + r.getStatusCode() + " " + r.getMimeType() + " " + req.getUrl());
                return r;
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                if (!url.startsWith(ORIGIN + "index.html")) return;
                // Report when the benchmark finishes (its own "SpeedometerDone" event) or fails.
                v.evaluateJavascript("(function(){"
                        + "function rep(){var c=globalThis.benchmarkClient;var o={};"
                        + "try{var r=c._computeResults(c._measuredValuesList,'score');o.score=r.mean;"
                        + "if(r.formattedDelta)o.delta=parseFloat(r.formattedDelta);"
                        + "o.scores=c._measuredValuesList.map(function(v){return Math.round(v.score*1000)/1000;});"
                        + "o.valid=r.isValid;var m={};for(var k in c._metrics){if(k.indexOf('/')<0)"
                        + "m[k]=Math.round(c._metrics[k].mean*100)/100;}o.metrics=m;}catch(e){o.error=String(e);}"
                        + "TsvBenchSp.done(JSON.stringify(o));}"
                        + "addEventListener('SpeedometerDone',rep);"
                        + "addEventListener('error',function(e){TsvBenchSp.done(JSON.stringify({error:String(e.message)}));});"
                        + "})()", null);
            }
        });
        return web;
    }

    @Override
    protected void onMeasureStart() {
        if (root == null || !new File(root, "index.html").isFile()) {
            fail("Speedometer copy missing: push it to " + (root == null ? "the app's external files dir" : root)
                    + "/ (run-tsvbench.sh does this for --scenes speedometer)");
            return;
        }
        try {
            File ver = new File(root, "VERSION.txt");
            if (ver.isFile()) out.put("version", new String(readAll(ver), "UTF-8").trim());
        } catch (IOException | JSONException ignored) { }
        int it = getIntent().getIntExtra("sp_iterations", 10);
        try { out.put("iterations", it); } catch (JSONException ignored) { }
        web.loadUrl(ORIGIN + "index.html?startAutomatically=true&iterationCount=" + it);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try { out.put("kind", "speedometer"); } catch (JSONException ignored) { }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }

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
        public void done(String json) {
            if (finished) return;
            finished = true;
            try {
                JSONObject o = new JSONObject(json);
                for (java.util.Iterator<String> k = o.keys(); k.hasNext(); ) {
                    String key = k.next();
                    out.put(key, o.get(key));
                }
                Log.i(Bench.TAG, "speedometer: " + json);
            } catch (JSONException e) {
                try { out.put("error", "bad report: " + e.getMessage()); } catch (JSONException ignored) { }
            }
            main.post(SpeedometerSceneActivity.this::endMeasureNow);
        }
    }

    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html"); MIME.put("htm", "text/html");
        MIME.put("js", "text/javascript"); MIME.put("mjs", "text/javascript");
        MIME.put("css", "text/css"); MIME.put("json", "application/json");
        MIME.put("svg", "image/svg+xml"); MIME.put("png", "image/png"); MIME.put("jpg", "image/jpeg");
        MIME.put("jpeg", "image/jpeg"); MIME.put("gif", "image/gif"); MIME.put("webp", "image/webp");
        MIME.put("ico", "image/x-icon"); MIME.put("woff", "font/woff"); MIME.put("woff2", "font/woff2");
        MIME.put("ttf", "font/ttf"); MIME.put("otf", "font/otf"); MIME.put("txt", "text/plain");
        MIME.put("wasm", "application/wasm"); MIME.put("map", "application/json");
    }

    /** Serves the pushed copy for the private origin; everything else is refused (no network). */
    private WebResourceResponse serve(String url) {
        if (!url.startsWith(ORIGIN) || root == null) return refuse();
        String path = url.substring(ORIGIN.length());
        int cut = path.length();
        for (char c : new char[] {'?', '#'}) { int p = path.indexOf(c); if (p >= 0 && p < cut) cut = p; }
        path = android.net.Uri.decode(path.substring(0, cut));
        if (path.isEmpty() || path.endsWith("/")) path += "index.html";
        try {
            File f = new File(root, path).getCanonicalFile();
            if (!f.getPath().startsWith(root.getCanonicalPath() + File.separator) || !f.isFile()) return notFound();
            String ext = f.getName().contains(".") ? f.getName().substring(f.getName().lastIndexOf('.') + 1) : "";
            String mime = MIME.get(ext.toLowerCase(java.util.Locale.ROOT));
            if (mime == null) mime = "application/octet-stream";
            String enc = mime.startsWith("text/") || mime.endsWith("json") || mime.endsWith("xml") ? "utf-8" : null;
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-store");
            h.put("Access-Control-Allow-Origin", "*");
            return new WebResourceResponse(mime, enc, 200, "OK", h, new FileInputStream(f));
        } catch (IOException e) {
            return notFound();
        }
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(),
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse refuse() {
        return new WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", new HashMap<>(),
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] b = new byte[(int) f.length()];
            int n = 0;
            while (n < b.length) { int r = in.read(b, n, b.length - n); if (r < 0) break; n += r; }
            return b;
        }
    }
}
