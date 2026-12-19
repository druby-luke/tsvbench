package org.tsv.bench;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.PixelCopy;
import android.view.View;
import android.webkit.WebView;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Scene webfling: unpainted areas during hard WebView flings. Loads assets/flingstripes.html (80000 CSS px of
 * gradient stripes on a black page), starts in the middle and flings it with WebView.flingScroll (the compositor
 * fling path a finger fling takes), alternating three flings down and three up, one every 1.5 s. Every 100 ms the
 * WebView area of the window is copied (PixelCopy, scaled to a quarter) and every second row is checked: a painted
 * row is a gradient, an unpainted (checkerboarded) row is one colour. Reports in extra.fling: copies, blank rows %,
 * copies with more than 2 % blank rows, the worst copy, the number of flings and how far and fast the page
 * actually scrolled (getScrollY sampled with the copies).
 * Use: WebView flags that shrink what Blink paints or rasters ahead of the viewport (cull rect, interest area,
 * tile sizes) must not raise the blank share.
 */
public class WebFlingSceneActivity extends WebSceneActivity {
    private static final int FLING_EVERY_MS = 1500;
    private static final int COPY_EVERY_MS = 100;
    private static final int VELOCITY = 15000;

    private HandlerThread copyThread;
    private Handler copyHandler;
    private volatile boolean running;
    private int flings;
    private int copies, badCopies;
    private long rows, blankRows;
    private float worst;
    private final Object lock = new Object();
    private int lastY = -1;
    private long travel;
    private int maxSpeed;

    @Override
    protected String pageUrl() {
        return "file:///android_asset/flingstripes.html";
    }

    private final Runnable fling = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            WebView w = webView();
            if (w != null) {
                int dir = (flings / 3) % 2 == 0 ? 1 : -1;
                w.flingScroll(0, dir * VELOCITY);
                flings++;
            }
            main.postDelayed(this, FLING_EVERY_MS);
        }
    };

    private final Runnable copy = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            WebView w = webView();
            if (w != null && w.getWidth() > 0 && w.getHeight() > 0) {
                int y = w.getScrollY();
                if (lastY >= 0) {
                    int d = Math.abs(y - lastY);
                    travel += d;
                    maxSpeed = Math.max(maxSpeed, d * 1000 / COPY_EVERY_MS);
                }
                lastY = y;
                int[] xy = new int[2];
                w.getLocationInWindow(xy);
                Rect src = new Rect(xy[0], xy[1], xy[0] + w.getWidth(), xy[1] + w.getHeight());
                Bitmap b = Bitmap.createBitmap(Math.max(1, w.getWidth() / 4), Math.max(1, w.getHeight() / 4),
                        Bitmap.Config.ARGB_8888);
                try {
                    PixelCopy.request(getWindow(), src, b, result -> {
                        if (result == PixelCopy.SUCCESS) analyse(b);
                        b.recycle();
                    }, copyHandler);
                } catch (IllegalArgumentException e) {
                    b.recycle();
                }
            }
            main.postDelayed(this, COPY_EVERY_MS);
        }
    };

    private void analyse(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] row = new int[w];
        int n = 0, blank = 0;
        for (int y = 1; y < h - 1; y += 2) {
            b.getPixels(row, 0, w, 0, y, w, 1);
            int r0 = (row[2] >> 16) & 0xff, g0 = (row[2] >> 8) & 0xff, b0 = row[2] & 0xff;
            boolean uniform = true;
            for (int x = 2; x < w - 2; x += 6) {
                int p = row[x];
                if (Math.abs(((p >> 16) & 0xff) - r0) > 12 || Math.abs(((p >> 8) & 0xff) - g0) > 12
                        || Math.abs((p & 0xff) - b0) > 12) { uniform = false; break; }
            }
            n++;
            if (uniform) blank++;
        }
        synchronized (lock) {
            copies++;
            rows += n;
            blankRows += blank;
            float f = n > 0 ? (float) blank / n : 0f;
            if (f > 0.02f) badCopies++;
            if (f > worst) worst = f;
        }
    }

    @Override
    protected void onMeasureStart() {
        copyThread = new HandlerThread("TsvBench-copy");
        copyThread.start();
        copyHandler = new Handler(copyThread.getLooper());
        running = true;
        main.post(fling);
        main.postDelayed(copy, COPY_EVERY_MS);
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        running = false;
        main.removeCallbacks(fling);
        main.removeCallbacks(copy);
        // let copies in flight finish on the copy thread, then report
        copyHandler.post(() -> main.post(() -> {
            JSONObject e = new JSONObject();
            JSONObject f = new JSONObject();
            try {
                synchronized (lock) {
                    f.put("copies", copies);
                    f.put("flings", flings);
                    Stats.put(f, "blank_rows_pct", rows > 0 ? 100f * blankRows / rows : 0f);
                    Stats.put(f, "copies_over2_pct", copies > 0 ? 100f * badCopies / copies : 0f);
                    Stats.put(f, "worst_copy_pct", 100f * worst);
                }
                f.put("velocity_px_s", VELOCITY);
                f.put("scroll_travel_px", travel);
                f.put("max_scroll_speed_px_s", maxSpeed);
                e.put("fling", f);
            } catch (JSONException ignored) { }
            copyThread.quitSafely();
            cb.done(e);
        }));
    }
}
