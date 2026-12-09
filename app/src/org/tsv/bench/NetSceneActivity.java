package org.tsv.bench;

import android.graphics.Color;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Arrays;

/**
 * Wi-Fi quality against a peer on the local network: tools/netserver.py, started by the runner on the host, which
 * passes its address as extras (net_host, net_port). Measures:
 *   wifi      RSSI, link speed, frequency (no SSID, no addresses: they are never put in the result)
 *   connect   10 TCP connects to the peer: p50 / max ms
 *   download  3 x 10 s from the peer: MB/s per round
 *   upload    3 x 10 s to the peer: MB/s per round
 *   udp       200 echo packets 20 ms apart: RTT p50/p90, jitter (mean change between packets), loss
 *   dns       time of one lookup per name in NET_NAMES (no addresses kept)
 * Two units must not run this at the same time (they share the air): use the runner's alternating mode.
 */
public class NetSceneActivity extends SceneActivity {
    private static final String[] NET_NAMES = {"example.com", "wikipedia.org", "kernel.org"};
    private TextView text;
    private final JSONObject out = new JSONObject();
    private volatile String failure;

    @Override
    protected View createContent() {
        text = new TextView(this);
        text.setTextColor(Color.WHITE);
        text.setBackgroundColor(Color.BLACK);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        text.setGravity(Gravity.CENTER);
        text.setText("net");
        return text;
    }

    @Override
    protected boolean frameMetrics() { return false; }

    @Override
    protected boolean selfTimed() { return true; }

    @Override
    protected long extraTimeoutMs() { return 120000; }

    @Override
    protected void onMeasureStart() {
        final String host = getIntent().getStringExtra("net_host");
        final int port = getIntent().getIntExtra("net_port", 0);
        new Thread(() -> {
            try {
                out.put("kind", "net");
                WifiManager wm = getApplicationContext().getSystemService(WifiManager.class);
                WifiInfo wi = wm != null ? wm.getConnectionInfo() : null;
                if (wi != null) {
                    out.put("wifi", new JSONObject().put("rssi_dbm", wi.getRssi()).put("link_mbps", wi.getLinkSpeed())
                            .put("frequency_mhz", wi.getFrequency()));
                }
                show("dns");
                JSONArray dns = new JSONArray();
                for (String n : NET_NAMES) {
                    long t = SystemClock.elapsedRealtimeNanos();
                    boolean ok;
                    try { InetAddress.getAllByName(n); ok = true; } catch (Exception e) { ok = false; }
                    dns.put(new JSONObject().put("ok", ok).put("ms", (SystemClock.elapsedRealtimeNanos() - t) / 1e6));
                }
                out.put("dns", dns);
                if (host == null || port == 0) {
                    out.put("note", "no peer given (net_host/net_port): Wi-Fi info and DNS only");
                    return;
                }
                InetSocketAddress peer = new InetSocketAddress(host, port);
                show("tcp connect");
                double[] c = new double[10];
                for (int i = 0; i < c.length; i++) {
                    long t = System.nanoTime();
                    try (Socket s = new Socket()) {
                        s.connect(peer, 3000);
                        c[i] = (System.nanoTime() - t) / 1e6;
                        s.getOutputStream().write("PING\n".getBytes());
                    }
                }
                Arrays.sort(c);
                JSONObject co = new JSONObject();
                Stats.put(co, "p50_ms", c[c.length / 2]);
                Stats.put(co, "max_ms", c[c.length - 1]);
                out.put("connect", co);
                JSONArray dl = new JSONArray(), ul = new JSONArray();
                for (int r = 0; r < 3; r++) {
                    show("download " + (r + 1) + "/3");
                    dl.put(round(transfer(peer, false)));
                    show("upload " + (r + 1) + "/3");
                    ul.put(round(transfer(peer, true)));
                }
                out.put("download_mb_s", dl);
                out.put("upload_mb_s", ul);
                show("udp echo");
                out.put("udp", udp(host, port));
            } catch (Throwable t) {
                failure = t.getClass().getSimpleName() + ": " + t.getMessage();
            } finally {
                main.post(this::endMeasureNow);
            }
        }, "tsvbench-net").start();
    }

    private static double round(double v) { return Math.round(v * 100) / 100.0; }

    private void show(String s) { main.post(() -> text.setText("net: " + s)); }

    /** 10 s of download or upload over one TCP connection; MB/s counted on this side. */
    private static double transfer(InetSocketAddress peer, boolean up) throws Exception {
        byte[] b = new byte[64 * 1024];
        new java.util.Random(3).nextBytes(b);
        long bytes = 0, t0 = SystemClock.elapsedRealtime(), end = t0 + 10000;
        try (Socket s = new Socket()) {
            s.connect(peer, 3000);
            s.setSoTimeout(3000);
            OutputStream o = s.getOutputStream();
            o.write((up ? "POST /ul HTTP/1.0\r\n\r\n" : "GET /dl HTTP/1.0\r\n\r\n").getBytes());
            InputStream in = s.getInputStream();
            while (SystemClock.elapsedRealtime() < end) {
                if (up) { o.write(b); bytes += b.length; }
                else { int n = in.read(b); if (n < 0) break; bytes += n; }
            }
        }
        return bytes / 1048576.0 / ((SystemClock.elapsedRealtime() - t0) / 1000.0);
    }

    private static JSONObject udp(String host, int port) throws Exception {
        InetAddress a = InetAddress.getByName(host);
        double[] rtt = new double[200];
        int got = 0;
        try (DatagramSocket s = new DatagramSocket()) {
            s.setSoTimeout(500);
            byte[] rx = new byte[64];
            for (int i = 0; i < rtt.length; i++) {
                byte[] tx = String.valueOf(i).getBytes();
                long t = System.nanoTime();
                s.send(new DatagramPacket(tx, tx.length, a, port));
                try {
                    DatagramPacket p = new DatagramPacket(rx, rx.length);
                    s.receive(p);
                    rtt[got++] = (System.nanoTime() - t) / 1e6;
                } catch (SocketTimeoutException ignored) {
                }
                long left = 20 - (System.nanoTime() - t) / 1000000;
                if (left > 0) Thread.sleep(left);
            }
        }
        JSONObject o = new JSONObject();
        o.put("sent", rtt.length);
        o.put("lost", rtt.length - got);
        if (got > 1) {
            double j = 0;
            for (int i = 1; i < got; i++) j += Math.abs(rtt[i] - rtt[i - 1]);
            Stats.put(o, "jitter_ms", j / (got - 1));
            double[] r = Arrays.copyOf(rtt, got);
            Arrays.sort(r);
            Stats.put(o, "rtt_p50_ms", r[got / 2]);
            Stats.put(o, "rtt_p90_ms", r[(int) (got * 0.9)]);
            Stats.put(o, "rtt_max_ms", r[got - 1]);
        }
        return o;
    }

    @Override
    protected void collectExtras(ExtrasCallback cb) {
        try {
            out.put("kind", "net");
            if (failure != null) out.put("error", failure);
        } catch (JSONException ignored) {
        }
        cb.done(out);
    }

    @Override
    protected JSONObject failureExtras() { return out; }
}
