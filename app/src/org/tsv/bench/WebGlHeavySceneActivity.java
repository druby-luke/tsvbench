package org.tsv.bench;

/**
 * The webgl scene with a heavy shader (24 loop iterations per pixel, the webgl default before v3.11): the GPU is
 * saturated, so the result is GPU throughput, not the WebView path. For GPU load and soak tests (a GPU reset or
 * hang shows up as a lost WebGL context). Not part of "Run all".
 */
public class WebGlHeavySceneActivity extends WebGlSceneActivity {
    @Override
    protected int defaultIters() { return 24; }
}
