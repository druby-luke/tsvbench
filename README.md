# TsvBench

A small UI smoothness benchmark app for the **Lenovo ThinkSmart View** (CD-18781Y,
Qualcomm msm8953) running **LineageOS 24 (Android 17)** on the mainline-kernel port.

TsvBench (`org.tsv.bench`) runs six self-driven scenes and records frame timing for each:
list scrolling, layer composition, 2D canvas drawing, animated UI, a WebView dashboard and
H.264 video playback. You don't touch the screen and nothing is driven with `input swipe`.
Every run shows the same content with the same motion: motion is a function of the time
since the scene's first frame, and all random content comes from fixed seeds. That makes it
useful for comparing two builds, kernels or settings on the same device.

It was written for the ThinkSmart View LineageOS port at
[salaman/tsv-lineage](https://github.com/salaman/tsv-lineage). The app itself uses only public
SDK APIs (min SDK 34), so it should run on other Android 14+ devices too, but it has only
been tuned and tested on the ThinkSmart View.

## Scenes

Each scene runs in its own full-screen activity (status bar visible, portrait by default):
2 s of warm-up that isn't counted, then 15 s of measurement. Every scene changes its window
content on every vsync, so a vsync without a new frame is a real hitch, not an idle screen.

| id | scene | what it stresses |
|----|-------|------------------|
| `list` | ListView with 500 rows (colored icon, two text lines, a value), scrolled at a constant 2400 px/s, reversing every 4 s | UI thread: binding recycled rows, text layout, measure/layout; HWUI display-list updates |
| `layers` | Static background bitmap plus 4 semi-transparent moving layers: SurfaceView A (media overlay, redrawn every vsync on its own thread), Views B and C (in the app window), SurfaceView D (on top, static content, moving) | Composition: SurfaceFlinger/HWC with 3+ translucent layers that move every frame; blending; GPU fallback (client composition) when the HWC can't take them |
| `canvas` | One custom View drawing 300 alpha-blended circles, rects and rotated round-rects every frame | HWUI/Skia draw throughput, overdraw, GPU fill rate |
| `anim` | 5x8 grid of 40 elevated cards with staggered infinite ValueAnimators (scale, alpha, elevation), cross-fading every 3 s with a detail screen that has a sliding highlight and a progress bar | Typical app motion: property animations, elevation shadows, alpha layers, cross-fade |
| `web` | WebView with a bundled `dashboard.html` (CSS keyframe animations, transforms, a scrolling log, a clock, a sticky blurred header), scrolling itself from requestAnimationFrame at 600 px/s | Chromium/WebView rendering as in a kiosk or Home Assistant dashboard; rAF cadence |
| `video` | 1280x720@30 H.264 clip (3 s) generated in memory before the warm-up, decoded in a loop with the default `video/avc` decoder into a letterboxed SurfaceView, released with presentation timestamps | Decoder throughput, buffer queue to SurfaceFlinger, video-layer scaling (HWC or GPU) |

## Install

Download `TsvBench-v2.0.apk` from the [Releases](../../releases) page, check it against
`SHA256SUMS`, and install it with adb:

```sh
sha256sum -c SHA256SUMS
adb install -r TsvBench-v2.0.apk
```

The release APK is signed with the **AOSP default test key**. If you have a TsvBench build
signed with a different key installed, uninstall it first (`adb uninstall org.tsv.bench`).

## Run

### From the launcher

Open TsvBench and tap **Run all**, or tap a single scene. Each scene button shows that
scene's last fps and jank%, also from earlier runs. Below the buttons there is one result
card per scene: fps, jank%, missed vsyncs and frame interval p99 in large type, with the
secondary numbers underneath. The UI uses dp/sp, so it also works at other densities
(for example `wm density 240`).

### With adb (autorun)

```sh
adb shell am force-stop org.tsv.bench
adb shell am start -n org.tsv.bench/.MainActivity --ez autorun true --es label mybuild
```

Optional extras:

| extra | meaning | default |
|-------|---------|---------|
| `--es label NAME` | label stored in the results and the file name | `autorun` |
| `--es runid ID` | run id stored in the results and log lines | current time in ms |
| `--es scenes list,layers,canvas,anim,web,video` | which scenes to run, in this order | all |
| `--ei duration 15` | measured seconds per scene | 15 |
| `--ei warmup 2` | warm-up seconds per scene (not counted) | 2 |
| `--es orientation portrait\|landscape\|any` | requested orientation | `portrait` |
| `--ez overlay true` | live fps / missed-vsync overlay, updated once per second | off |

The overlay adds a view that redraws every second, so it's off by default. Results record
`"overlay": true` when it was on.

Progress and results go to logcat under the tag `TsvBench`:

```sh
adb logcat -s TsvBench
# RESULT label=.. run=.. scene=.. key=value ...   (one line per scene)
# DONE label=<label> run=<id> file=<path>
adb pull /sdcard/Android/data/org.tsv.bench/files/results-<timestamp>-<label>.json
```

The JSON (`"version": 2`) holds the label, run id, time, `Build.DISPLAY`, the build
fingerprint, refresh rate, density, the run settings, and one object per scene.

## Collect and compare with the script

`tools/run-tsvbench.sh` installs the APK, starts an unattended run, waits for it, pulls the
JSON and prints a summary table. It needs `adb`, `bash` and `python3` on the host.

```sh
tools/run-tsvbench.sh build-a                         # all scenes -> ./results/build-a.json
tools/run-tsvbench.sh quick --scenes list,web --duration 10 --no-install
tools/run-tsvbench.sh build-b --overlay
tools/run-tsvbench.sh summary results/build-a.json
tools/run-tsvbench.sh compare results/build-a.json results/build-b.json   # per scene: A, B, B-A, %
```

Environment variables: `APK` (default: the newest `TsvBench*.apk` in the current
directory, else next to the script), `OUTDIR` (default `./results`), `ADB` (default `adb`),
`ANDROID_SERIAL` (pick a device), `TIMEOUT` (seconds, default derived from the scene count
and duration). The logcat of each run is saved next to its JSON.

Each run passes a unique run id, and the script accepts only the `DONE` line and JSON file
that carry its own label and run id, so back-to-back runs can't pick up each other's
results. Lines replayed by logcat or stamped by a clock that went backwards are ignored.

To compare two builds, run them with the same settings and from a similar thermal state.
Run each one at least twice and treat differences under about 5% as noise.

## How the metrics are defined

All times are in ms. "Frames" are frames the scene's window produced (HWUI FrameMetrics,
first frame excluded). At 60 Hz one refresh period is 16.7 ms.

**Jank (`jank_pct`) = frames the user saw as a hitch**, i.e. a missed vsync or a missed
frame-timeline deadline. A produced frame counts as janky if either is true:

- **gap** (`gap_jank_pct`): its `VSYNC_TIMESTAMP` is at least 1.5 refresh periods after the
  previous produced frame's. The previous frame stayed on screen for 2+ vsyncs, which is a
  visible stutter in continuous motion.
- **deadline** (`over_deadline_pct`): `TOTAL_DURATION > DEADLINE`. `DEADLINE` comes from
  SurfaceFlinger's frame timeline and already includes the normal pipelining (about 2-3
  periods). This is the same test `dumpsys gfxinfo` uses for "Janky frames" on Android 12+.
  A frame that started on time but finished too late misses its present slot.

**Latency is not jank.** `latency_ms` is `TOTAL_DURATION`, the time from the intended vsync
until the GPU work is done. With 2-3 buffers in flight it is normally 2-3 periods even when
every frame is on time. It's useful as an input-lag indicator and for spotting deep queues,
not for smoothness.

Other numbers:

- **missed vsyncs** (`missed_vsyncs` = `frame_gaps_missed_vsyncs`): summed over all gaps of
  at least 1.5 periods, `round(gap / period) - 1` vsyncs without a new frame. A smooth run
  has 0.
- **frame interval** (`frame_interval_ms` p50/p90/p99/max): time between consecutive
  produced frames, which is what you see as smoothness. A perfect 60 Hz run has
  p50 = p99 = 16.7.
- **cpu** (`cpu_ms`): UI thread plus RenderThread work per frame: input, animation,
  measure/layout and draw (`ui_thread_ms`) plus sync and command issue
  (`render_thread_ms`). Swap buffers is kept separate (`swap_ms`) because it includes
  blocking waits for a free buffer and GPU fences (back-pressure), not work.
- **gpu** (`gpu_ms`): `GPU_DURATION`.
- **choreographer** (`choreographer.missed_vsyncs`, "main-thr missed" in `compare`): missed
  vsyncs seen by the main thread's Choreographer callbacks (main-thread stalls,
  RenderThread back-pressure).
- **web rAF**: intervals between requestAnimationFrame callbacks inside the page:
  p50/p90/p99 and the share over 16.7, 25 (1.5 periods, a real missed vsync) and 33 ms.
  Use `>25`; the `>16.7` share is noisy because 16.8 ms intervals count.
- **layers `surface_a_fps`**: how often SurfaceView A's render thread posted a buffer.
- **video**: `rendered` (frames SurfaceFlinger actually showed, from
  `OnFrameRenderedListener`), `dropped_late` (decoded too late and not rendered),
  `dropped_compositor` (queued but never shown), `render_fps` (about 30 when perfect),
  `render_long_intervals` (gaps of 50 ms or more between shown frames),
  `source`/`encoder`/`decoder`, and `attempts` (each clip-generation path with its last
  step, time and error). The video window itself is static, so ignore its window jank/fps.

The script also reads results from the first version of the app (format v1). In those,
`jank_pct` meant latency over 16.7 ms, so it is shown as `-`; frame interval and cpu are not
available.

## Build from source

`app/` is an AOSP `android_app` module (`Android.bp`). Copy it into an AOSP or LineageOS
source tree, for example as `packages/apps/TsvBench` or
`device/<vendor>/<device>/apps/TsvBench`, then build it:

```sh
source build/envsetup.sh
lunch <your-target>
m TsvBench
adb install -r out/target/product/<device>/system/app/TsvBench/TsvBench.apk
```

It doesn't need to be in `PRODUCT_PACKAGES`; it's meant to be installed separately with adb.
A build from a tree that uses its own release keys is signed differently from the release
APK, so uninstall one before installing the other.

## Known limits

- FrameMetrics covers only the app window's HWUI pipeline. SurfaceView content,
  SurfaceFlinger composition time and HWC/display latency are not in the window metrics.
  SurfaceView and video have their own counters (`surface_a_fps`, the video `rendered` /
  `dropped_*` numbers). Composition problems otherwise show up indirectly (back-pressure,
  missed vsyncs). Use `dumpsys SurfaceFlinger` or perfetto for the composition side. Gap
  jank is measured on the app side: a frame the app produced on time can still be dropped
  later by SurfaceFlinger (the deadline test catches most of those).
- WebView may draw part of its content outside the app's HWUI frame, so the window's
  FrameMetrics for `web` don't fully capture Chromium's GPU work. The rAF numbers are the
  page-side view.
- `animator_duration_scale` is recorded per scene. If animations are turned off in
  developer options (scale 0), the `anim` scene isn't meaningful.
- Portrait is requested, but if the window manager ignores orientation requests
  (large-screen rules) the scene runs in the current orientation. The JSON records the
  window size per scene.
- The video clip is generated on the device with the AVC encoder. If both generation paths
  fail, the scene ends with an `error` naming each path's codec and last step; the other
  scenes still run, and every scene has a watchdog.
- Thermal throttling isn't controlled. A full run takes about 2-3 minutes; check
  `dumpsys thermalservice` if results drift.
- The release APK is signed with the AOSP test key. Uninstall it before installing a
  build signed with another key, and the other way round.

## License

Apache License 2.0, see [LICENSE](LICENSE).
