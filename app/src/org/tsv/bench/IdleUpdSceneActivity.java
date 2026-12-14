package org.tsv.bench;

/**
 * wb-42 (workbench card #42): idle update latency on a calm dashboard. Loads hadash.html with
 * calm=1&idleupd=1 (static view, no ambient pushes); the page then fires single updates at
 * silence gaps [0.2, 1, 3, 10, 30] s, 4x each, and reports per-gap p50/p90/max of
 * upd_to_raf_ms plus frames-per-update. Needs a long duration (~200 s) to cover the gaps.
 * Not part of "Run all". No sound.
 */
public class IdleUpdSceneActivity extends WebSceneActivity {
    @Override
    protected String pageUrl() {
        return "file:///android_asset/hadash.html?calm=1&idleupd=1&scroll=0&glass=1";
    }
}
