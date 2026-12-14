package org.tsv.bench;

/**
 * Heavy smart-home dashboard in a WebView (assets/hadash.html): shadow-DOM cards, many SVG icons,
 * live state updates every 250 ms, SVG/canvas graphs, gauges, an energy-flow diagram, a floor plan
 * with glows, a camera canvas and JPEG snapshots, a growing log, a fixed background and (by default)
 * translucent cards with backdrop blur. Extras: "hadash_scroll" (px/s, 0 = static view, default 300)
 * and "hadash_glass" (1/0, default 1). Reports rAF intervals plus page stats (`page` in the JSON).
 * Not part of "Run all".
 */
public class HaDashSceneActivity extends WebSceneActivity {
    @Override
    protected String pageUrl() {
        int scroll = getIntent().getIntExtra("hadash_scroll", 300);
        int glass = getIntent().getIntExtra("hadash_glass", 1);
        int fixed = getIntent().getIntExtra("hadash_fixed", 0);
        return "file:///android_asset/hadash.html?scroll=" + Math.max(0, Math.min(scroll, 3000))
                + "&glass=" + (glass != 0 ? 1 : 0) + "&fixed=" + (fixed != 0 ? 1 : 0);
    }
}
