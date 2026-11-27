package org.tsv.bench;

import android.animation.ValueAnimator;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Scene 4: typical app motion. Screen A is a 5x8 grid of 40 elevated cards, each running a
 * staggered infinite ValueAnimator on scale, alpha and elevation (shadows). Every 3 s the
 * scene cross-fades (400 ms) between screen A and a detail screen B. Screen B has a
 * time-driven highlight sliding over its rows and a progress bar, so the window has new
 * content on every vsync in both phases (a static screen would produce no frames, which
 * would look like missed vsyncs).
 */
public class AnimSceneActivity extends SceneActivity {
    private static final int COLS = 5, ROWS = 8;
    private static final float SWITCH_S = 3f;
    private static final long FADE_MS = 400;

    private final List<ValueAnimator> animators = new ArrayList<>();
    private View screenA, screenB, highlight, progress;
    private int shownPhase;

    @Override
    protected View createContent() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFFECEFF1);
        screenA = buildGrid();
        screenB = buildDetail();
        screenB.setAlpha(0f);
        root.addView(screenA, new FrameLayout.LayoutParams(-1, -1));
        root.addView(screenB, new FrameLayout.LayoutParams(-1, -1));
        return root;
    }

    private View buildGrid() {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(dp(8), dp(32), dp(8), dp(8));
        int idx = 0;
        for (int r = 0; r < ROWS; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int c = 0; c < COLS; c++) {
                final View card = card(idx);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
                lp.setMargins(dp(6), dp(6), dp(6), dp(6));
                row.addView(card, lp);
                ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
                a.setDuration(900);
                a.setStartDelay(idx * 60L);
                a.setRepeatCount(ValueAnimator.INFINITE);
                a.setRepeatMode(ValueAnimator.REVERSE);
                a.setInterpolator(new AccelerateDecelerateInterpolator());
                final float e0 = dp(2), e1 = dp(16);
                a.addUpdateListener(an -> {
                    float v = (float) an.getAnimatedValue();
                    float s = 1f - 0.12f * v;
                    card.setScaleX(s);
                    card.setScaleY(s);
                    card.setAlpha(1f - 0.4f * v);
                    card.setElevation(e0 + (e1 - e0) * v);
                });
                animators.add(a);
                idx++;
            }
            grid.addView(row, new LinearLayout.LayoutParams(-1, 0, 1f));
        }
        return grid;
    }

    private View card(int i) {
        FrameLayout f = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(PALETTE[i % PALETTE.length]);
        f.setBackground(bg);
        f.setElevation(dp(2));
        TextView t = new TextView(this);
        t.setText(String.format(Locale.US, "%d\n%.1f°", i + 1, 18 + (i * 13 % 70) / 10f));
        t.setTextColor(Color.WHITE);
        t.setTextSize(16);
        t.setGravity(Gravity.CENTER);
        f.addView(t, new FrameLayout.LayoutParams(-1, -1));
        return f;
    }

    private View buildDetail() {
        FrameLayout f = new FrameLayout(this);
        highlight = new View(this);
        GradientDrawable hb = new GradientDrawable();
        hb.setCornerRadius(dp(8));
        hb.setColor(0x3380CBC4);
        highlight.setBackground(hb);
        progress = new View(this);
        progress.setBackgroundColor(0xFF80CBC4);
        progress.setPivotX(0f);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setBackgroundColor(0xFF263238);
        l.setPadding(dp(24), dp(48), dp(24), dp(24));
        TextView h = new TextView(this);
        h.setText("Living room");
        h.setTextSize(34);
        h.setTextColor(Color.WHITE);
        l.addView(h);
        for (int i = 0; i < 10; i++) {
            TextView row = new TextView(this);
            row.setText(String.format(Locale.US, "Entity %d  ·  %s  ·  %.1f", i + 1,
                    i % 2 == 0 ? "on" : "off", 20 + i * 0.7f));
            row.setTextSize(20);
            row.setTextColor(0xFFCFD8DC);
            row.setPadding(0, dp(14), 0, dp(14));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(8));
            bg.setColor(0xFF37474F);
            row.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(10);
            l.addView(row, lp);
        }
        f.addView(l, new FrameLayout.LayoutParams(-1, -1));
        // Highlight bar over the rows (moved in onTick), progress bar at the top.
        f.addView(highlight, new FrameLayout.LayoutParams(-1, dp(56)));
        f.addView(progress, new FrameLayout.LayoutParams(-1, dp(6)));
        return f;
    }

    @Override
    protected void onTick(float t) {
        if (animators.isEmpty()) return;
        int h = screenB.getHeight();
        if (h > 0) {
            highlight.setTranslationY(dp(110) + (h - dp(200)) * tri(t, 2.4f));
            progress.setScaleX((t % 1.5f) / 1.5f);
        }
        if (!animators.get(0).isStarted()) for (ValueAnimator a : animators) a.start();
        int phase = (int) (t / SWITCH_S) % 2;
        if (phase != shownPhase) {
            shownPhase = phase;
            View in = phase == 1 ? screenB : screenA;
            View out = phase == 1 ? screenA : screenB;
            in.setTranslationY(dp(40));
            in.animate().alpha(1f).translationY(0f).setDuration(FADE_MS).start();
            out.animate().alpha(0f).setDuration(FADE_MS).start();
        }
    }

    @Override
    protected void onDestroy() {
        for (ValueAnimator a : animators) a.cancel();
        super.onDestroy();
    }
}
