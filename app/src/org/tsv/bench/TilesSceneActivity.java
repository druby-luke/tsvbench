package org.tsv.bench;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.util.Log;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.FrameLayout;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Scene: still geometry cases for a compositor's scaling path, meant for a display CRC check
 * (compare the scanned-out frame with hardware planes against forced GPU composition). Nothing
 * moves; every tile shows a per-pixel pattern (r = x, g = y, b = x ^ y), so a lost, added or
 * shifted row or column changes the scanned-out frame.
 *
 *   T1: 600x200 buffer shown 600x201 (a deliberate 1 px scale)
 *   T2: 600x200 buffer, unscaled, directly below T1 (a gap after T1 would show)
 *   T3: 300x200 buffer shown 2x (600x400), 101 px off the left edge: source crop starts at 50.5
 *   T4: 600x150 buffer shown 601x150, 1 px off the left edge: fractional crop, ~1:1 size
 *
 * The system bars are hidden so no translucent layer is blended over the tiles. Positions are
 * in pixels, from the top-left of the window. Logs "tiles ready" once all four are drawn.
 */
public class TilesSceneActivity extends SceneActivity {
    private static final int[][] TILES = {
        // buffer w, h, view w, h, left, top
        {600, 200, 600, 201, 100, 100},
        {600, 200, 600, 200, 100, 301},
        {300, 200, 600, 400, -101, 560},
        {600, 150, 601, 150, -1, 980},
    };
    private int drawn;

    @Override
    protected View createContent() {
        FrameLayout root = new FrameLayout(this);
        // The decor view exists only after setContentView(): hide the bars once attached.
        root.post(() -> {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        });
        root.setBackgroundColor(Color.BLACK);
        for (int[] t : TILES) {
            SurfaceView sv = new SurfaceView(this);
            sv.getHolder().setFixedSize(t[0], t[1]);
            sv.getHolder().addCallback(new PatternSurface());
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(t[2], t[3]);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.leftMargin = Math.max(t[4], 0);
            lp.topMargin = t[5];
            root.addView(sv, lp);
            if (t[4] < 0) sv.setTranslationX(t[4]);
        }
        return root;
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject e = new JSONObject();
        try {
            e.put("tiles_drawn", drawn);
        } catch (JSONException ignored) {
        }
        cb.done(e);
    }

    /** Draws the per-pixel pattern once per surface (re)creation, without filtering. */
    private final class PatternSurface implements SurfaceHolder.Callback {
        @Override public void surfaceCreated(SurfaceHolder h) {}

        @Override
        public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
            int[] px = new int[w * hh];
            for (int y = 0; y < hh; y++) {
                for (int x = 0; x < w; x++) {
                    px[y * w + x] = Color.rgb(x & 0xFF, y & 0xFF, (x ^ y) & 0xFF);
                }
            }
            Bitmap b = Bitmap.createBitmap(px, w, hh, Bitmap.Config.ARGB_8888);
            Canvas c = h.lockCanvas();
            if (c == null) return;
            try {
                c.drawBitmap(b, 0, 0, null);
            } finally {
                h.unlockCanvasAndPost(c);
            }
            if (++drawn == TILES.length) Log.i(Bench.TAG, "tiles ready");
        }

        @Override public void surfaceDestroyed(SurfaceHolder h) {}
    }
}
