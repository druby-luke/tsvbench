# TsvBench

A small UI smoothness benchmark app for the **Lenovo ThinkSmart View** (CD-18781Y,
Qualcomm msm8953) running **LineageOS 24 (Android 17)** on the mainline-kernel port.

TsvBench (`org.tsv.bench`) runs six self-driven scenes and records frame timing for each:
list scrolling, layer composition, 2D canvas drawing, animated UI, a WebView dashboard and
H.264 video playback. You don't touch the screen and nothing is driven with `input swipe`.
Every run shows the same content with the same motion: motion is a function of the time
since the scene's first frame, and all random content comes from fixed seeds. That makes it
useful for comparing two builds, kernels or settings on the same device.

It also has a separate **adaptive brightness check** (`brightness`) that tests the ambient
light sensor and automatic brightness, with a guided mode where you cover the sensor and
shine a flashlight at it. See [Adaptive brightness check](#adaptive-brightness-check).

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
| `brightness` | Not a smoothness scene and not part of "Run all": light sensor and adaptive brightness check, see below | Light sensor HAL/driver, the framework's auto-brightness loop |

## Install

Download `TsvBench-v3.0.apk` from the [Releases](../../releases) page, check it against
`SHA256SUMS`, and install it with adb:

```sh
sha256sum -c SHA256SUMS
adb install -r TsvBench-v3.0.apk
```

The release APK is signed with the **AOSP default test key**. If you have a TsvBench build
signed with a different key installed, uninstall it first (`adb uninstall org.tsv.bench`).

## Run

### From the launcher

Open TsvBench and tap **Run all** (the six smoothness scenes), or tap a single scene. Each scene button shows that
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
| `--es scenes list,layers,canvas,anim,web,video` | which scenes to run, in this order (add `brightness` to include the brightness check) | all six smoothness scenes |
| `--ei duration 15` | measured seconds per scene | 15 |
| `--ei warmup 2` | warm-up seconds per scene (not counted) | 2 |
| `--es orientation portrait\|landscape\|any` | requested orientation | `portrait` |
| `--ez overlay true` | live fps / missed-vsync overlay, updated once per second | off |
| `--ez guided true` | brightness: guided test (a person follows the steps on screen, about 1 min, `duration` is ignored) | passive |
| `--ez force_auto true` | brightness: switch adaptive brightness on for the test if it is off (needs WRITE_SETTINGS, see below), and back afterwards | observe only |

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
tools/run-tsvbench.sh als --scenes brightness --no-install            # passive brightness check
tools/run-tsvbench.sh als-g --scenes brightness --guided --force-auto # someone follows the steps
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

## Adaptive brightness check

Scene id `brightness`. It checks whether the ambient light sensor works and whether the
screen brightness follows the light. Start it from its button in the app (guided) or with
autorun (passive by default).

**Guided** (the app button, or `--ez guided true`): the screen shows a big live lux
reading, the current brightness and adaptive mode, a lux/brightness chart of the last 60 s,
and one instruction at a time with a countdown:

1. *Normal light* (6 s): don't touch or cover the device.
2. *Cover the sensor* (about 15 s): cover the top edge of the screen (camera/sensor area)
   with your hand.
3. *Uncover* (about 10 s).
4. *Flashlight on* (about 10 s): shine a phone flashlight at the sensor area from ~10 cm.
5. *Flashlight off* (about 15 s).

The steps are this long on purpose: Android waits before it changes the brightness
(darkening debounce ~8 s, brightening ~4 s; read from the framework config). Do each step
right when it starts. **Next step** skips ahead, **Finish now** ends the test early and keeps
the results, Back cancels (results so far are still saved). Each step records the lux
before and reached, when the light changed, the response time (first brightness move of 2%
in the right direction), the settle time and the brightness reached. The result card shows
PASS / WARN / FAIL with a plain-language explanation.

**Passive** (autorun default): no user steps. It watches lux and brightness for
`duration` seconds and checks the sensor (data at all, stuck values, noise, gaps,
timestamps) and the brightness (oscillation, changes without a light change, no response
to a large light change).

**Settings are not changed permanently.** Without `force_auto` (autorun default) nothing is
written. The guided test from the app sets `force_auto`: if adaptive brightness is off and
TsvBench may modify system settings, it switches adaptive brightness on for the test and
then restores the original mode and brightness (also on the next app start if the test was
killed). TsvBench isn't a system app, so WRITE_SETTINGS has to be granted first:

```sh
adb shell appops set org.tsv.bench WRITE_SETTINGS allow
```

or use the **Allow switching adaptive brightness on** button in the app (Settings >
Modify system settings). Without it, a test with adaptive brightness off only checks the
sensor (`verdict_scope: "sensor"`).

**Brightness source.** Apps can't normally read the panel brightness. TsvBench tries, in
this order: `Display.getBrightnessInfo()` (hidden API, normally blocked), the
`/sys/class/backlight` files (normally denied by SELinux), the `screen_brightness_float`
setting, and the `SCREEN_BRIGHTNESS` setting. Since Android 12 the framework writes the
auto-brightness value into the setting, so it follows adaptive brightness, but only as the
target value: the fade isn't visible and the response time includes the framework's
debounce. `brightness.source` records which one was used.

### Verdict rules

The verdict is the worst finding. FAIL:

- no light sensor, it can't be started, or it sends no readings at all (a liveness `flush`
  is also recorded)
- impossible values (negative, above max range); a continuous sensor that stops reporting
- guided: the lux value never changes, or reads 0 even with a flashlight; none of the light
  changes is seen
- guided, adaptive on: the brightness doesn't react to a light change it should follow
  (the "auto on but brightness never changes" case), or goes the wrong way
- oscillation: 3+ brightness direction reversals within 20 s, or 3+ while the light is
  steady. If the lux reading bounces along, the report says the sensor probably sees the
  screen's own light (feedback loop)

WARN:

- adaptive brightness off in a guided test (only the sensor tested); settings couldn't be
  restored
- a step's response slower than the debounce + 3 s; a step inconclusive because the light
  changed too late in the step; some light changes not seen
- brightness changed without a light change ("brightness changes but lux constant")
- passive: the light changed a lot for longer than the debounce but the brightness never
  changed; the value never changed over 20+ readings, or always 0 lux
- noisy lux (>25% median step between readings in steady light), pauses over 3 s or a rate
  under half the expected one for a continuous sensor, timestamps that go backwards or are
  more than 1 s off

INFO findings (never change the verdict): adaptive off in a passive run, a single
unchanged reading from an on-change sensor in steady light (normal: on-change sensors only
report changes; "constant" vs "dead" is decided by whether any reading arrived at all),
the brightness source, a temporary mode switch.

### Brightness JSON fields

The scene's result has no frame stats; everything is under `extra`:

| field | meaning |
|-------|---------|
| `verdict`, `verdict_scope`, `summary`, `findings[]` | PASS/WARN/FAIL, `sensor` or `sensor+brightness`, plain-language summary, `{level, code, text}` |
| `mode`, `measured_ms`, `partial` | `guided` or `passive`; length; stopped early |
| `sensor` | name, vendor, version, max_range, resolution, power_ma, min/max_delay_us, reporting_mode, wake_up, fifo_max_events |
| `sensor_state` | `ok`, `missing`, `register_failed`, `no_data`, `stopped`, `constant`, `zero` |
| `lux` | events (in the window) and events_total (since registration), rate_hz, min/max/median/mean/stddev (of the held value), distinct_values, changes, constant, stuck_at_zero, noise_pct, reversals, interval_ms, max_gap_ms, event_latency_ms (arrival minus event timestamp, fresh readings only), fresh_events, initial_event_age_ms (age of the cached value Android replays on registration; not a fault), timestamps_backwards, flush {requested, completed} |
| `system` | adaptive mode at start / during / end, can_write_settings, auto_enabled_by_test, restored, brightness setting start/end, window override, brightness_sources |
| `brightness` | source, start/end/min/max (0..1), changes, reversals, reversals_lux_stable, max_reversals_20s, changes_without_light_change |
| `config` | the framework's lux levels, backlight values and debounce times (informational) |
| `steps[]` | guided: id, expect, lux_before/reached, light_change_seen, light_change_ms, brightness_before/reached, response_ms, settle_ms, reaction (`ok`, `slow`, `none`, `wrong_direction`, `not_needed`, `inconclusive`, `light_not_seen`), result, note |
| `timeline` | t_s / lux / brightness / setting / auto every 500 ms, raw `lux_events` `[t_s, lux]`, step boundaries |

The `RESULT` log line carries `verdict`, `sensor_state` and the main lux/brightness
numbers; `run-tsvbench.sh summary` prints a brightness block instead of a table row.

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
- Brightness check: without a readable panel brightness the brightness comes from the
  system setting (the target value), so ramps are invisible and very short flicker is not
  seen. Another app or the brightness slider moving the brightness during the test shows up
  as "changed without a light change". The sensor's position differs between devices; the
  guided text describes the ThinkSmart View (top edge, next to the camera).

## License

Apache License 2.0, see [LICENSE](LICENSE).
