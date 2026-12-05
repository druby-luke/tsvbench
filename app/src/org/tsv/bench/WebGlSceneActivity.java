package org.tsv.bench;

/**
 * WebGL in a WebView (assets/webgl.html): one full-screen fragment-shader draw per frame, the
 * cost set with the extra "gl_iters" (loop count, default 24), with CSS-animated cards and a
 * clock on top. Besides rAF intervals the page reports GL frames drawn and WebGL context
 * losses (a GPU reset or hang recovery shows up as a lost context). Not part of "Run all".
 */
public class WebGlSceneActivity extends WebSceneActivity {
    @Override
    protected String pageUrl() {
        int iters = getIntent().getIntExtra("gl_iters", 24);
        return "file:///android_asset/webgl.html?iters=" + Math.max(1, Math.min(iters, 400));
    }
}
