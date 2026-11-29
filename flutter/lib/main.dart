// TsvBench Flutter: companion to TsvBench for the Flutter engine (Impeller vs Skia, platform views).
// Same protocol as TsvBench: started by tools/run-tsvbench.sh --app flutter with intent extras, logs
// "AUTORUN/RESULT/DONE label=.. run=.." under tag TsvBench and writes a TsvBench-format JSON file.
//
// Scenes (each: warm-up, then measured for `duration` s; every scene animates continuously):
//   flist   settings-style list (avatar, title, subtitle, section headers), auto-scrolled up and down
//   fcards  dashboard grid: animated numbers, arc gauges and sparklines (CustomPaint), fading chips
//   flayers saveLayer-heavy: Opacity, ClipRRect and a BackdropFilter blur over moving content
//   fweb    the bundled dashboard.html in a WebView platform view, Flutter overlay bar animating on top;
//           embedding from the `webview_mode` extra: hc (hybrid composition) or tlhc (texture layer)
import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/scheduler.dart';
import 'package:flutter/services.dart';
import 'package:webview_flutter/webview_flutter.dart';
import 'package:webview_flutter_android/webview_flutter_android.dart';

const _ch = MethodChannel('tsvbench');
const allScenes = ['flist', 'fcards', 'flayers', 'fweb'];

void log(String msg) => _ch.invokeMethod('log', msg);

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const BenchApp());
}

class BenchApp extends StatelessWidget {
  const BenchApp({super.key});
  @override
  Widget build(BuildContext context) => MaterialApp(
        debugShowCheckedModeBanner: false,
        theme: ThemeData(brightness: Brightness.dark, colorSchemeSeed: Colors.teal, useMaterial3: true),
        home: const Runner(),
      );
}

class Runner extends StatefulWidget {
  const Runner({super.key});
  @override
  State<Runner> createState() => _RunnerState();
}

class _RunnerState extends State<Runner> {
  Map<String, dynamic> args = {};
  String? scene;
  String status = 'TsvBench Flutter: start with tools/run-tsvbench.sh --app flutter';
  final results = <Map<String, dynamic>>[];
  final timings = <FrameTiming>[];
  bool recording = false;
  late final TimingsCallback _cb = (list) {
    if (recording) timings.addAll(list);
  };

  @override
  void initState() {
    super.initState();
    SchedulerBinding.instance.addTimingsCallback(_cb);
    _start();
  }

  Future<void> _start() async {
    args = Map<String, dynamic>.from(await _ch.invokeMethod('args') as Map);
    if (args['autorun'] != true) {
      setState(() => status = '$status\nrenderer ${args['renderer']}');
      return;
    }
    final label = args['label'] ?? 'manual', run = args['runid'] ?? '-';
    final scenes = ((args['scenes'] as String?)?.isNotEmpty == true ? args['scenes'] as String : allScenes.join(','))
        .split(',')
        .where(allScenes.contains)
        .toList();
    final warm = (args['warmup'] as int?) ?? 2, dur = (args['duration'] as int?) ?? 15;
    log('AUTORUN label=$label run=$run scenes=${scenes.join(',')} renderer=${args['renderer']}');
    final t0 = DateTime.now();
    for (final s in scenes) {
      setState(() => scene = s);
      await Future.delayed(Duration(seconds: warm + (s == 'fweb' ? 3 : 0))); // page load for fweb
      timings.clear();
      recording = true;
      final sw = Stopwatch()..start();
      await Future.delayed(Duration(seconds: dur));
      recording = false;
      await Future.delayed(const Duration(milliseconds: 300)); // late timing reports
      final r = summarize(s, sw.elapsedMilliseconds / 1000.0, List.of(timings), (args['refresh_hz'] as num?)?.toDouble() ?? 60);
      r['extra'] = {
        'renderer': args['renderer'],
        'impeller_backend': args['impeller_backend'],
        'engine_args': args['engine_args'],
        if (s == 'fweb') 'webview_mode': args['webview_mode'] ?? 'hc',
      };
      results.add(r);
      log('RESULT label=$label run=$run scene=$s fps=${r['fps']} jank=${r['jank_pct']} miss=${r['frame_gaps_missed_vsyncs']}');
    }
    setState(() => scene = null);
    final out = {
      'tool': 'TsvBenchFlutter',
      'version': 3,
      'label': label,
      'run_id': run,
      'time': t0.toIso8601String(),
      'time_ms': t0.millisecondsSinceEpoch,
      'build': args['build'],
      'refresh_hz': args['refresh_hz'],
      'density_dpi': args['density_dpi'],
      'warmup_ms': warm * 1000,
      'duration_ms': dur * 1000,
      'orientation': args['orientation'] ?? 'device',
      'overlay': false,
      'flutter': {'renderer': args['renderer'], 'impeller_backend': args['impeller_backend'], 'engine_args': args['engine_args']},
      'scenes': results,
    };
    final path = '${args['files_dir']}/$label.json';
    await File(path).writeAsString(const JsonEncoder.withIndent(' ').convert(out));
    log('DONE label=$label run=$run file=$path');
    setState(() => status = 'done: $path');
  }

  @override
  Widget build(BuildContext context) {
    switch (scene) {
      case 'flist':
        return const ListScene();
      case 'fcards':
        return const CardsScene();
      case 'flayers':
        return const LayersScene();
      case 'fweb':
        return WebScene(hybrid: (args['webview_mode'] ?? 'hc') != 'tlhc');
    }
    return Scaffold(body: Center(child: Text(status, textAlign: TextAlign.center)));
  }
}

// ---- statistics (TsvBench field names) -------------------------------------------------------------
Map<String, dynamic> stats(List<double> v) {
  if (v.isEmpty) return {'n': 0};
  final s = List.of(v)..sort();
  double p(double q) => s[math.min(s.length - 1, (q * (s.length - 1)).round())];
  double r(double x) => (x * 100).roundToDouble() / 100;
  return {
    'n': s.length,
    'avg': r(s.reduce((a, b) => a + b) / s.length),
    'p50': r(p(.5)),
    'p90': r(p(.9)),
    'p95': r(p(.95)),
    'p99': r(p(.99)),
    'max': r(s.last),
  };
}

Map<String, dynamic> summarize(String scene, double secs, List<FrameTiming> t, double hz) {
  final period = 1000.0 / hz;
  ms(Duration d) => d.inMicroseconds / 1000.0;
  final build = t.map((f) => ms(f.buildDuration)).toList();
  final raster = t.map((f) => ms(f.rasterDuration)).toList();
  final total = t.map((f) => ms(f.totalSpan)).toList();
  final ends = t.map((f) => f.timestampInMicroseconds(ui.FramePhase.rasterFinish) / 1000.0).toList()..sort();
  final iv = <double>[];
  for (var i = 1; i < ends.length; i++) {
    iv.add(ends[i] - ends[i - 1]);
  }
  var missed = 0, long = 0, overDeadline = 0;
  for (final x in iv) {
    final m = (x / period).round() - 1;
    if (m > 0) missed += m;
    if (x >= 1.5 * period) long++;
  }
  for (var i = 0; i < t.length; i++) {
    if (build[i] + raster[i] > period) overDeadline++;
  }
  double pct(int n, int of) => of == 0 ? 0 : (1000.0 * n / of).roundToDouble() / 10;
  final r1 = (double x) => (x * 10).roundToDouble() / 10;
  return {
    'scene': scene,
    'version': 3,
    'seconds': r1(secs),
    'frames': t.length,
    'fps': r1(t.length / secs),
    'jank_pct': pct(long, iv.length),
    'jank_frames': long,
    'gap_jank_pct': pct(long, iv.length),
    'over_deadline_pct': pct(overDeadline, t.length),
    'missed_vsyncs': missed,
    'frame_gaps_long': long,
    'frame_gaps_missed_vsyncs': missed,
    'frame_interval_ms': stats(iv),
    'ui_thread_ms': stats(build), // Flutter build phase (UI thread)
    'render_thread_ms': stats(raster), // Flutter raster thread incl. eglSwapBuffers
    'cpu_ms': stats([for (var i = 0; i < t.length; i++) build[i] + raster[i]]),
    'latency_ms': stats(total), // vsync -> raster finished
  };
}

// ---- scenes ----------------------------------------------------------------------------------------
/// Settings-style list, auto-scrolled at constant speed up and down (like flinging KS settings).
class ListScene extends StatefulWidget {
  const ListScene({super.key});
  @override
  State<ListScene> createState() => _ListSceneState();
}

class _ListSceneState extends State<ListScene> with SingleTickerProviderStateMixin {
  final sc = ScrollController();
  late final Ticker ticker;
  Duration last = Duration.zero;
  double dir = 1;
  static const icons = [Icons.home, Icons.wifi, Icons.mic, Icons.light_mode, Icons.nightlight, Icons.public,
    Icons.music_note, Icons.cast, Icons.videocam, Icons.alarm, Icons.lock, Icons.settings];

  @override
  void initState() {
    super.initState();
    ticker = createTicker((now) {
      final dt = (now - last).inMicroseconds / 1e6;
      last = now;
      if (!sc.hasClients || dt <= 0 || dt > .2) return;
      final max = sc.position.maxScrollExtent;
      var o = sc.offset + dir * 1400 * dt; // px/s
      if (o >= max) { o = max; dir = -1; }
      if (o <= 0) { o = 0; dir = 1; }
      sc.jumpTo(o);
    })..start();
  }

  @override
  void dispose() {
    ticker.dispose();
    sc.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final cs = Theme.of(context).colorScheme;
    return Scaffold(
      appBar: AppBar(title: const Text('Settings')),
      body: ListView.builder(
        controller: sc,
        itemCount: 400,
        itemBuilder: (c, i) {
          if (i % 9 == 0) {
            return Padding(
              padding: const EdgeInsets.fromLTRB(20, 20, 20, 6),
              child: Text('SECTION ${i ~/ 9 + 1}', style: TextStyle(color: cs.primary, letterSpacing: 1.2, fontSize: 13)),
            );
          }
          final col = Colors.primaries[i % Colors.primaries.length];
          return ListTile(
            leading: CircleAvatar(backgroundColor: col.shade400, child: Icon(icons[i % icons.length], color: Colors.white)),
            title: Text('Setting number $i'),
            subtitle: Text('Description of setting $i, with a second clause that wraps on narrow screens',
                maxLines: 1, overflow: TextOverflow.ellipsis),
            trailing: i % 3 == 0 ? Switch(value: i % 2 == 0, onChanged: (_) {}) : const Icon(Icons.chevron_right),
          );
        },
      ),
    );
  }
}

/// Dashboard grid that animates every frame: counters, arc gauges, sparklines.
class CardsScene extends StatefulWidget {
  const CardsScene({super.key});
  @override
  State<CardsScene> createState() => _CardsSceneState();
}

class _CardsSceneState extends State<CardsScene> with SingleTickerProviderStateMixin {
  late final AnimationController a = AnimationController(vsync: this, duration: const Duration(seconds: 4))..repeat();
  @override
  void dispose() {
    a.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        backgroundColor: const Color(0xff111418),
        body: SafeArea(
          child: AnimatedBuilder(
            animation: a,
            builder: (c, _) => GridView.count(
              padding: const EdgeInsets.all(10),
              crossAxisCount: 2,
              mainAxisSpacing: 10,
              crossAxisSpacing: 10,
              childAspectRatio: 1.25,
              physics: const NeverScrollableScrollPhysics(),
              children: List.generate(12, (i) => _card(i, a.value)),
            ),
          ),
        ),
      );

  Widget _card(int i, double t) {
    final ph = (t + i / 12) % 1.0;
    final v = (math.sin(ph * 2 * math.pi) * 0.5 + 0.5);
    final col = Colors.primaries[(i * 3) % Colors.primaries.length];
    return Container(
      decoration: BoxDecoration(
        color: const Color(0xff1c2229),
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: const Color(0xff2c343e)),
        boxShadow: const [BoxShadow(color: Colors.black54, blurRadius: 8, offset: Offset(0, 3))],
      ),
      padding: const EdgeInsets.all(12),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Row(children: [
          Icon(Icons.bolt, color: col),
          const SizedBox(width: 6),
          Text('Sensor $i', style: const TextStyle(fontSize: 15, fontWeight: FontWeight.w600)),
          const Spacer(),
          Opacity(opacity: 0.4 + 0.6 * v, child: Chip(label: Text(v > .5 ? 'high' : 'low'), visualDensity: VisualDensity.compact)),
        ]),
        Expanded(
          child: Row(children: [
            Text('${(v * 1000).round()}', style: const TextStyle(fontSize: 34, fontWeight: FontWeight.bold)),
            const Text(' W', style: TextStyle(color: Colors.white60)),
            const Spacer(),
            SizedBox(width: 64, height: 64, child: CustomPaint(painter: _Gauge(v, col))),
          ]),
        ),
        SizedBox(height: 26, child: CustomPaint(size: Size.infinite, painter: _Spark(ph, col))),
      ]),
    );
  }
}

class _Gauge extends CustomPainter {
  _Gauge(this.v, this.c);
  final double v;
  final Color c;
  @override
  void paint(Canvas canvas, Size s) {
    final r = Rect.fromLTWH(4, 4, s.width - 8, s.height - 8);
    final p = Paint()..style = PaintingStyle.stroke..strokeWidth = 7..strokeCap = StrokeCap.round;
    canvas.drawArc(r, math.pi * .75, math.pi * 1.5, false, p..color = Colors.white12);
    canvas.drawArc(r, math.pi * .75, math.pi * 1.5 * v, false, p..color = c);
  }

  @override
  bool shouldRepaint(_Gauge o) => o.v != v;
}

class _Spark extends CustomPainter {
  _Spark(this.ph, this.c);
  final double ph;
  final Color c;
  @override
  void paint(Canvas canvas, Size s) {
    final path = Path();
    for (var x = 0.0; x <= s.width; x += 4) {
      final y = s.height * (0.5 + 0.4 * math.sin(x / 18 + ph * 2 * math.pi) * math.cos(x / 47));
      x == 0 ? path.moveTo(x, y) : path.lineTo(x, y);
    }
    canvas.drawPath(path, Paint()..style = PaintingStyle.stroke..strokeWidth = 2..color = c);
    final fill = Path.from(path)..lineTo(s.width, s.height)..lineTo(0, s.height)..close();
    canvas.drawPath(fill, Paint()..color = c.withValues(alpha: .15));
  }

  @override
  bool shouldRepaint(_Spark o) => o.ph != ph;
}

/// saveLayer-heavy composition: translucent, clipped and blurred layers over moving content.
class LayersScene extends StatefulWidget {
  const LayersScene({super.key});
  @override
  State<LayersScene> createState() => _LayersSceneState();
}

class _LayersSceneState extends State<LayersScene> with SingleTickerProviderStateMixin {
  late final AnimationController a = AnimationController(vsync: this, duration: const Duration(seconds: 3))..repeat();
  @override
  void dispose() {
    a.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
        body: AnimatedBuilder(
          animation: a,
          builder: (c, _) {
            final t = a.value * 2 * math.pi;
            return Stack(fit: StackFit.expand, children: [
              for (var i = 0; i < 10; i++)
                Positioned(
                  left: 180 + 170 * math.cos(t + i),
                  top: 300 + 260 * math.sin(t * 1.3 + i * .7),
                  child: Opacity(
                    opacity: .5 + .4 * math.sin(t + i),
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(30),
                      child: Container(
                        width: 200,
                        height: 140,
                        decoration: BoxDecoration(
                          gradient: LinearGradient(colors: [Colors.primaries[i % 18], Colors.primaries[(i + 5) % 18]]),
                        ),
                        child: Center(child: Text('Layer $i', style: const TextStyle(fontSize: 22))),
                      ),
                    ),
                  ),
                ),
              // frosted top bar and side panel (BackdropFilter blur, as in drawers and dialogs)
              Align(alignment: Alignment.topCenter, child: _frost(height: 140)),
              Align(alignment: Alignment.centerLeft, child: _frost(width: 220, height: 700)),
            ]);
          },
        ),
      );

  Widget _frost({double? width, required double height}) => ClipRect(
        child: BackdropFilter(
          filter: ui.ImageFilter.blur(sigmaX: 12, sigmaY: 12),
          child: Container(width: width ?? double.infinity, height: height, color: Colors.white10),
        ),
      );
}

/// dashboard.html (shared with TsvBench's web scene) in a WebView platform view; a Flutter bar animates
/// on top, as Flutter kiosk apps draw their own chrome over the page.
class WebScene extends StatefulWidget {
  const WebScene({super.key, required this.hybrid});
  final bool hybrid;
  @override
  State<WebScene> createState() => _WebSceneState();
}

class _WebSceneState extends State<WebScene> with SingleTickerProviderStateMixin {
  late final WebViewController wc;
  late final AnimationController a = AnimationController(vsync: this, duration: const Duration(seconds: 2))..repeat();

  @override
  void initState() {
    super.initState();
    wc = WebViewController()
      ..setJavaScriptMode(JavaScriptMode.unrestricted)
      ..loadFlutterAsset('assets/dashboard.html');
  }

  @override
  void dispose() {
    a.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final params = AndroidWebViewWidgetCreationParams(
      controller: wc.platform as AndroidWebViewController,
      displayWithHybridComposition: widget.hybrid,
    );
    return Scaffold(
      body: Stack(children: [
        Positioned.fill(child: WebViewWidget.fromPlatformCreationParams(params: params)),
        Positioned(
          left: 0,
          right: 0,
          bottom: 0,
          height: 56,
          child: AnimatedBuilder(
            animation: a,
            builder: (c, _) => Container(
              color: const Color(0xcc1c2229),
              alignment: Alignment(math.sin(a.value * 2 * math.pi), 0),
              child: const Icon(Icons.mic, size: 32),
            ),
          ),
        ),
      ]),
    );
  }
}
