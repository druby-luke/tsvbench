package org.tsv.bench;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

import java.util.Random;

/**
 * Scene 3: one custom View redrawing 300 alpha-blended shapes (circles, rects, rotated
 * round-rects) every frame. Positions are a function of time (bouncing), seeded content.
 */
public class CanvasSceneActivity extends SceneActivity {
    private ShapesView view;

    @Override
    protected View createContent() {
        view = new ShapesView(this);
        return view;
    }

    @Override
    protected void onTick(float t) {
        view.t = t;
        view.invalidate();
    }

    static final class ShapesView extends View {
        static final int N = 300;
        final float[] x0 = new float[N], y0 = new float[N], vx = new float[N], vy = new float[N];
        final float[] size = new float[N], spin = new float[N];
        final int[] color = new int[N], kind = new int[N];
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        float t;

        ShapesView(Context c) {
            super(c);
            Random r = new Random(1234);
            for (int i = 0; i < N; i++) {
                x0[i] = r.nextFloat();
                y0[i] = r.nextFloat();
                float speed = 60 + r.nextFloat() * 300;
                double a = r.nextFloat() * Math.PI * 2;
                vx[i] = (float) (speed * Math.cos(a));
                vy[i] = (float) (speed * Math.sin(a));
                size[i] = 12 + r.nextFloat() * 56;
                spin[i] = (r.nextFloat() - 0.5f) * 360f;
                int alpha = 0x40 + r.nextInt(0x80);
                color[i] = (alpha << 24) | (PALETTE[r.nextInt(PALETTE.length)] & 0x00FFFFFF);
                kind[i] = r.nextInt(3);
            }
            setBackgroundColor(0xFF101018);
        }

        private static float bounce(float p, float range) {
            if (range <= 0) return 0;
            float m = p % (2 * range);
            if (m < 0) m += 2 * range;
            return m < range ? m : 2 * range - m;
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            for (int i = 0; i < N; i++) {
                float s = size[i];
                float x = bounce(x0[i] * (w - s) + vx[i] * t, w - s);
                float y = bounce(y0[i] * (h - s) + vy[i] * t, h - s);
                paint.setColor(color[i]);
                switch (kind[i]) {
                    case 0:
                        c.drawCircle(x + s / 2, y + s / 2, s / 2, paint);
                        break;
                    case 1:
                        c.drawRect(x, y, x + s, y + s, paint);
                        break;
                    default:
                        c.save();
                        c.rotate(spin[i] * t, x + s / 2, y + s / 2);
                        c.drawRoundRect(x, y, x + s, y + s * 0.6f, s * 0.2f, s * 0.2f, paint);
                        c.restore();
                        break;
                }
            }
        }
    }
}
