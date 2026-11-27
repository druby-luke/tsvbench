package org.tsv.bench;

import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.Locale;

/**
 * Scene 1: ListView with 500 rows (colored icon + two text lines), scrolled at a constant
 * 2400 px/s, reversing direction every 4 s (0 -> 9600 px -> 0 ...). Rows are recycled, so
 * this measures bind + layout + draw of newly exposed rows every frame.
 */
public class ListSceneActivity extends SceneActivity {
    private static final int ROWS = 500;
    private static final float SPEED_PX_S = 2400f;
    private static final float LEG_S = 4f;

    private ListView list;
    private int lastPos;

    private static final String[] ROOMS = {
        "Living room", "Kitchen", "Hallway", "Bedroom", "Office", "Garage", "Garden", "Bathroom",
    };
    private static final String[] THINGS = {
        "temperature", "humidity", "motion", "light", "door", "window", "power", "CO2",
    };

    @Override
    protected View createContent() {
        list = new ListView(this);
        list.setBackgroundColor(0xFF121212);
        list.setDivider(new android.graphics.drawable.ColorDrawable(0xFF2A2A2A));
        list.setDividerHeight(1);
        list.setVerticalScrollBarEnabled(true);
        list.setOverScrollMode(View.OVER_SCROLL_NEVER);
        list.setAdapter(new Adapter());
        return list;
    }

    @Override
    protected void onTick(float t) {
        // Constant-velocity triangle path, a function of time only.
        float pos = SPEED_PX_S * LEG_S * tri(t, 2f * LEG_S);
        int p = Math.round(pos);
        int dy = p - lastPos;
        if (dy != 0 && list.canScrollList(dy > 0 ? 1 : -1)) list.scrollListBy(dy);
        lastPos = p;
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return ROWS; }
        @Override public Object getItem(int i) { return i; }
        @Override public long getItemId(int i) { return i; }

        @Override
        public View getView(int i, View convert, ViewGroup parent) {
            Holder h;
            if (convert == null) {
                LinearLayout row = new LinearLayout(ListSceneActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(16), dp(10), dp(16), dp(10));
                row.setLayoutParams(new AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(72)));
                h = new Holder();
                h.icon = new View(ListSceneActivity.this);
                h.iconBg = new GradientDrawable();
                h.iconBg.setShape(GradientDrawable.OVAL);
                h.icon.setBackground(h.iconBg);
                row.addView(h.icon, new LinearLayout.LayoutParams(dp(40), dp(40)));
                LinearLayout texts = new LinearLayout(ListSceneActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(16), 0, 0, 0);
                h.title = new TextView(ListSceneActivity.this);
                h.title.setTextColor(Color.WHITE);
                h.title.setTextSize(17);
                h.title.setSingleLine(true);
                h.sub = new TextView(ListSceneActivity.this);
                h.sub.setTextColor(0xFFAAAAAA);
                h.sub.setTextSize(13);
                h.sub.setSingleLine(true);
                texts.addView(h.title);
                texts.addView(h.sub);
                row.addView(texts, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                h.value = new TextView(ListSceneActivity.this);
                h.value.setTextColor(0xFFDDDDDD);
                h.value.setTextSize(18);
                row.addView(h.value);
                row.setTag(h);
                convert = row;
            } else {
                h = (Holder) convert.getTag();
            }
            h.iconBg.setColor(PALETTE[i % PALETTE.length]);
            h.title.setText(String.format(Locale.US, "%s %s #%d",
                    ROOMS[i % ROOMS.length], THINGS[(i / 3) % THINGS.length], i));
            h.sub.setText(String.format(Locale.US, "sensor.tsv_%03d  ·  updated %d min ago",
                    i, (i * 7) % 60));
            h.value.setText(String.format(Locale.US, "%.1f", ((i * 37) % 400) / 10f));
            return convert;
        }
    }

    private static final class Holder {
        View icon;
        GradientDrawable iconBg;
        TextView title, sub, value;
    }
}
