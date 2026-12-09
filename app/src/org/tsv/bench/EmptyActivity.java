package org.tsv.bench;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/**
 * Launch-time probe: the smallest possible activity (one TextView, no work in onCreate), so
 * `run-tsvbench.sh launch` measures the OS's own cost of starting an app: process fork, ART start,
 * window creation and the first frame. The same APK on two Android releases gives a fair comparison.
 */
public class EmptyActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("TsvBench launch probe");
        setContentView(t);
    }
}
