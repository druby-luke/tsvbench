package org.tsv.bench;

/**
 * WebGL in a WebView (assets/webgl.html): one full-screen fragment-shader draw per frame with CSS-animated cards
 * and a clock on top. The shader cost is a loop count: the extra "gl_iters" overrides the scene's default
 * (8 here: the GPU keeps headroom, so the scene measures the WebView/driver/compositor path like a dashboard
 * with a chart or map; webgl-heavy uses 24 and measures GPU throughput). Besides rAF intervals the page reports
 * GL frames drawn and WebGL context losses (a GPU reset or hang recovery shows up as a lost context).
 * Not part of "Run all".
 */
public class WebGlSceneActivity extends WebSceneActivity {
    /** Shader loop count when no gl_iters extra is given. */
    protected int defaultIters() { return 8; }

    @Override
    protected String pageUrl() {
        int iters = getIntent().getIntExtra("gl_iters", defaultIters());
        return "file:///android_asset/webgl.html?iters=" + Math.max(1, Math.min(iters, 400));
    }
}
