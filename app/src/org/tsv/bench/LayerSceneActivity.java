package org.tsv.bench;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Random;

/**
 * Scene 2: composition. A static generated background bitmap (scaled to fit) under four
 * semi-transparent, independently moving layers:
 *   A: SurfaceView (media overlay, translucent), content redrawn every vsync on its own thread
 *   B, C: ordinary Views (drawn into the app window by HWUI)
 *   D: SurfaceView (on top, translucent), static content, only its position changes
 * The two SurfaceViews are separate SurfaceFlinger layers, so HWC has to place/blend
 * 3+ planes (window + 2 surfaces), or fall back to GPU (client) composition.
 */
public class LayerSceneActivity extends SceneActivity {
    private View layerA, layerB, layerC, layerD;
    private SurfaceRenderer rendererA;

    @Override
    protected View createContent() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        ImageView bg = new ImageView(this);
        bg.setImageBitmap(makeBackground(1024, 1024));
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        root.addView(bg, new FrameLayout.LayoutParams(-1, -1));

        SurfaceView svA = new SurfaceView(this);
        svA.setZOrderMediaOverlay(true);
        svA.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        rendererA = new SurfaceRenderer(svA.getHolder());
        layerA = svA;

        layerB = new PanelView(this, 0x6000A0FF, 0x2000FFC0, "View B");
        layerC = new PanelView(this, 0x50FF6040, 0x20FFFF00, "View C");

        SurfaceView svD = new SurfaceView(this);
        svD.setZOrderOnTop(true);
        svD.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        svD.getHolder().addCallback(new StaticSurface());
        layerD = svD;

        // 80% of the screen each, centered; translation moves them by up to +-10%.
        root.addView(layerA, pctParams(0.8f, 0.8f));
        root.addView(layerB, pctParams(0.8f, 0.8f));
        root.addView(layerC, pctParams(0.8f, 0.8f));
        root.addView(layerD, pctParams(0.6f, 0.5f));
        return root;
    }

    private FrameLayout.LayoutParams pctParams(float w, float h) {
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.round(dm.widthPixels * w), Math.round(dm.heightPixels * h));
        lp.gravity = Gravity.CENTER;
        return lp;
    }

    @Override
    protected void onTick(float t) {
        int w = getWindow().getDecorView().getWidth();
        int h = getWindow().getDecorView().getHeight();
        float ax = 0.1f * w, ay = 0.1f * h;
        move(layerA, ax, ay, t, 5.0f, 7.0f, 0.0f);
        move(layerB, ax, ay, t, 6.3f, 4.1f, 1.3f);
        move(layerC, ax, ay, t, 3.7f, 5.9f, 2.6f);
        move(layerD, ax, ay, t, 4.4f, 3.3f, 3.9f);
    }

    private static void move(View v, float ax, float ay, float t, float tx, float ty, float ph) {
        double k = 2 * Math.PI;
        v.setTranslationX((float) (ax * Math.sin(k * t / tx + ph)));
        v.setTranslationY((float) (ay * Math.sin(k * t / ty + ph * 0.7)));
    }

    @Override
    protected void onMeasureStart() { rendererA.resetCount(); }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        JSONObject e = new JSONObject();
        try {
            e.put("surface_a_frames", rendererA.frames());
            Stats.put(e, "surface_a_fps", rendererA.frames() / (durationMs / 1000f));
        } catch (JSONException ignored) {
        }
        cb.done(e);
    }

    @Override
    protected void onDestroy() {
        rendererA.quit();
        super.onDestroy();
    }

    static Bitmap makeBackground(int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, w, h, 0xFF1D2B53, 0xFF7E2553, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, h, p);
        Random r = new Random(7);
        for (int i = 0; i < 60; i++) {
            float x = r.nextFloat() * w, y = r.nextFloat() * h, rad = 20 + r.nextFloat() * 120;
            int col = PALETTE[i % PALETTE.length];
            p.setShader(new RadialGradient(x, y, rad, (col & 0x00FFFFFF) | 0xA0000000,
                    col & 0x00FFFFFF, Shader.TileMode.CLAMP));
            c.drawCircle(x, y, rad, p);
        }
        p.setShader(null);
        p.setColor(0x30FFFFFF);
        for (int i = 0; i < w; i += 64) c.drawLine(i, 0, i, h, p);
        for (int i = 0; i < h; i += 64) c.drawLine(0, i, w, i, p);
        return b;
    }

    /** A translucent panel with a gradient, some text and a border. */
    static final class PanelView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int c0, c1;
        private final String label;

        PanelView(Context ctx, int c0, int c1, String label) {
            super(ctx);
            this.c0 = c0;
            this.c1 = c1;
            this.label = label;
            text.setColor(0xC0FFFFFF);
            text.setTextSize(48);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(6);
            stroke.setColor(0x80FFFFFF);
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            fill.setShader(new LinearGradient(0, 0, w, h, c0, c1, Shader.TileMode.CLAMP));
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawRoundRect(0, 0, getWidth(), getHeight(), 40, 40, fill);
            c.drawRoundRect(3, 3, getWidth() - 3, getHeight() - 3, 40, 40, stroke);
            c.drawText(label, 40, 90, text);
        }
    }

    /** Static translucent content, drawn once per surface (re)creation. */
    static final class StaticSurface implements SurfaceHolder.Callback {
        @Override public void surfaceCreated(SurfaceHolder h) {}

        @Override
        public void surfaceChanged(SurfaceHolder h, int format, int w, int hh) {
            Canvas c = h.lockHardwareCanvas();
            if (c == null) return;
            try {
                c.drawColor(0, PorterDuff.Mode.CLEAR);
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setColor(0x5080FF80);
                c.drawRoundRect(0, 0, w, hh, 60, 60, p);
                p.setColor(0xB0FFFFFF);
                p.setTextSize(48);
                c.drawText("SurfaceView D (static)", 40, 90, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(8);
                c.drawCircle(w / 2f, hh / 2f, Math.min(w, hh) / 3f, p);
            } finally {
                h.unlockCanvasAndPost(c);
            }
        }

        @Override public void surfaceDestroyed(SurfaceHolder h) {}
    }

    /** Redraws a SurfaceView every vsync on its own Looper thread. */
    static final class SurfaceRenderer implements SurfaceHolder.Callback, Choreographer.FrameCallback {
        private final HandlerThread thread = new HandlerThread("TsvBench-sv");
        private final Handler handler;
        private final SurfaceHolder holder;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Object lock = new Object();
        private Choreographer choreographer;
        private boolean valid;
        private int w, h;
        private long t0;
        private volatile int frames;

        SurfaceRenderer(SurfaceHolder holder) {
            this.holder = holder;
            thread.start();
            handler = new Handler(thread.getLooper());
            handler.post(() -> choreographer = Choreographer.getInstance());
            holder.addCallback(this);
        }

        void resetCount() { frames = 0; }

        int frames() { return frames; }

        void quit() {
            synchronized (lock) { valid = false; }
            thread.quitSafely();
        }

        @Override public void surfaceCreated(SurfaceHolder h) {}

        @Override
        public void surfaceChanged(SurfaceHolder sh, int format, int width, int height) {
            synchronized (lock) {
                w = width;
                h = height;
                boolean was = valid;
                valid = true;
                if (!was) handler.post(() -> choreographer.postFrameCallback(this));
            }
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder sh) {
            synchronized (lock) { valid = false; }
        }

        @Override
        public void doFrame(long ft) {
            synchronized (lock) {
                if (!valid) return;
                if (t0 == 0) t0 = ft;
                float t = (ft - t0) / 1e9f;
                Canvas c = holder.lockHardwareCanvas();
                if (c != null) {
                    try {
                        c.drawColor(0, PorterDuff.Mode.CLEAR);
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(0x60202060);
                        c.drawRoundRect(0, 0, w, h, 40, 40, paint);
                        c.save();
                        c.rotate(t * 45f, w / 2f, h / 2f);
                        for (int i = 0; i < 12; i++) {
                            paint.setColor((PALETTE[i % PALETTE.length] & 0x00FFFFFF) | 0x90000000);
                            c.drawRect(w / 2f - 12, h / 2f - Math.min(w, h) * 0.4f,
                                    w / 2f + 12, h / 2f, paint);
                            c.rotate(30f, w / 2f, h / 2f);
                        }
                        c.restore();
                        paint.setColor(0xC0FFFFFF);
                        paint.setTextSize(48);
                        c.drawText("SurfaceView A", 40, 90, paint);
                    } finally {
                        holder.unlockCanvasAndPost(c);
                    }
                    frames++;
                }
            }
            choreographer.postFrameCallback(this);
        }
    }
}
