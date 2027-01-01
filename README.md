# TsvBench

A small UI smoothness benchmark app for the **Lenovo ThinkSmart View** (CD-18781Y,
Qualcomm msm8953) running **LineageOS 24 (Android 17)** on the mainline-kernel port.

TsvBench (`org.tsv.bench`) runs self-driven scenes and records frame timing for each. The default set is six smoothness
scenes: list scrolling, layer composition, 2D canvas drawing, animated UI, a WebView dashboard and
H.264 video playback; more scenes (hadash, webgl, touch, wake, audio, io, codecs, sensors, net, ble, memory,
speedometer, ...) run when named, see the scene table below. You don't touch the screen and nothing is driven with `input swipe`.
Every run shows the same content with the same motion: motion is a function of the time
since the scene's first frame, and all random content comes from fixed seeds. That makes it
useful for comparing two builds, kernels or settings on the same device.

It also has a separate **adaptive brightness check** (`brightness`) that tests the ambient
light sensor and automatic brightness, with a guided mode where you cover the sensor and
shine a flashlight at it. See [Adaptive brightness check](#adaptive-brightness-check).

A third kind of scene, **memory pressure** (`memory`), builds up a repeatable memory load
(WebViews with a heavy local page, Java heap, bitmaps) while an animation keeps running, and
measures smoothness before, during and after. It is meant for A/B tests of kernel memory
settings (transparent huge pages, MGLRU, zram). See [Memory pressure scene](#memory-pressure-scene).

A companion app, **TsvBench Flutter** (`org.tsv.bench.flutter`), runs Flutter scenes (a list,
an animated dashboard, blurred layers, a WebView platform view) with Flutter's renderer chosen
per run: **Impeller** or **Skia**. Many kiosk apps are written in Flutter, and Impeller can behave
very differently from Android's own renderer on an older GPU. The same runner drives it
(`--app flutter`) and writes results in the same format. See [flutter/README.md](flutter/README.md).

It was written for the ThinkSmart View LineageOS port at
[salaman/tsv-lineage](https://github.com/salaman/tsv-lineage). The app itself uses only public
SDK APIs (min SDK 27, target SDK 37), so it should run on other Android 8.1+ devices too, but it has only
been tuned and tested on the ThinkSmart View.

## Scenes

Each scene runs in its own full-screen activity (status bar visible, portrait by default):
2 s of warm-up that isn't counted, then 15 s of measurement. Every scene changes its window
content on every vsync, so a vsync without a new frame is a real hitch, not an idle screen.

| id | scene | what it stresses |
|----|-------|------------------|
| `list` | ListView with 500 rows (colored icon, two text lines, a value), scrolled at a constant 2400 px/s, reversing every 4 s | UI thread: binding recycled rows, text layout, measure/layout; HWUI display-list updates |
| `layers` | Static background bitmap plus 4 semi-transparent moving layers: SurfaceView A (media overlay, redrawn every vsync on its own thread), Views B and C (in the app window), SurfaceView D (on top, static content, moving) | Composition: SurfaceFlinger/HWC with 3+ translucent layers that move every frame; blending; GPU fallback (client composition) when the HWC can't take them |
| `webgl` | Not part of "Run all": a WebView with a full-screen WebGL canvas (one fragment-shader draw per frame, light shader: 8 loop iterations, override with the `gl_iters` extra) under CSS-animated cards and a clock. Reports rAF intervals plus GL frames drawn and WebGL context losses (`page` in the JSON) | Web content with a chart or map as in a kiosk dashboard: the GPU keeps headroom, so the result shows the WebView, driver and compositor path |
| `webgl-heavy` | Not part of "Run all": the `webgl` scene with a heavy shader (24 loop iterations, the `webgl` default before v3.11) | GPU throughput and GPU soak tests, where a GPU reset or hang recovery shows up as a lost WebGL context. Driver or compositor changes hardly move it |
| `webfling` | Not part of "Run all": a WebView with 80000 CSS px of gradient stripes on a black page, flung hard with `WebView.flingScroll` (15000 px/s, three down and three up, one every 1.5 s). Every 100 ms the app copies the WebView area (PixelCopy) and counts rows of one colour, i.e. rows the WebView has not painted yet. Reports `extra.fling`: `blank_rows_pct`, `copies_over2_pct`, `worst_copy_pct`, `copies`, `flings` | Checkerboarding during flings: whether Blink paints and the compositor rasters far enough ahead of the viewport. A guard for WebView flags or builds that shrink the painted or rastered area (cull rect, interest area, tile size); app fps here is the fling's frame rate |
| `stopgo` | Not part of "Run all": the `layers` stack, but the layers move for 1 s (smoothstep between whole-pixel positions) and then rest for 3 s at whole pixels; SurfaceView A keeps redrawing while resting. Logs `stopgo phase=move\|rest cycle=N elapsed_ms=<elapsedRealtime>` at every phase change | Composition when layers stop: whether a compositor that sends moving layers to the GPU puts them back on hardware planes once they rest, and whether that switch causes a hitch |
| `tiles` | Not a smoothness scene and not part of "Run all": four still SurfaceView tiles with a per-pixel pattern (r = x, g = y, b = x xor y): a 600x200 buffer shown 600x201 directly above an unscaled tile, a 2x-scaled tile 101 px off the left edge (source crop starts at 50.5), a 600x150 buffer shown 601x150 1 px off the left edge; system bars hidden. Logs `tiles ready` | For a display CRC check (planes vs forced GPU composition): a lost, added or shifted row or column of a scaled or fractionally cropped layer changes the scanned-out frame |
| `canvas` | One custom View drawing 300 alpha-blended circles, rects and rotated round-rects every frame | HWUI/Skia draw throughput, overdraw, GPU fill rate |
| `anim` | 5x8 grid of 40 elevated cards pulsing staggered in scale, alpha and elevation (time-driven, independent of the animator duration scale since v3.9), cross-fading every 3 s with a detail screen that has a sliding highlight and a progress bar | Typical app motion: property animations, elevation shadows, alpha layers, cross-fade |
| `web` | WebView with a bundled `dashboard.html` (CSS keyframe animations, transforms, a scrolling log, a clock, a sticky blurred header), scrolling itself from requestAnimationFrame at 600 px/s | Chromium/WebView rendering as in a kiosk or Home Assistant dashboard; rAF cadence. Also reports load times in `extra.load`: WebView creation (the first WebView of the process includes loading the WebView provider, flagged `first_webview_in_process`), first visible and page finished after `loadUrl` (bundled page, no network). Runner options `--web-anims N` (keep only the first N of the about 222 CSS animations running) and `--web-raf 0` (no requestAnimationFrame scroll loop) give the cost per running animation; `extra.page` reports `animations` and `raf` |
| `hadash` | Not part of "Run all": a deliberately heavy smart-home dashboard in a WebView (`hadash.html`, own code, seeded fake data, no network): 36 cards as custom elements with shadow DOM and an adopted style sheet, about 830 elements, many inline SVG icons, a batch of state changes every 250 ms, six SVG history graphs and a canvas chart redrawn every second, gauges with transitions, an energy-flow diagram with moving dots (SVG animateMotion), two floor plans with drop-shadow glows, a camera canvas at 15 fps plus a JPEG snapshot every 2 s, a log that gets a row every second, a fixed background image, and translucent cards with backdrop blur. Extras: `hadash_scroll` (px/s, 0 = static view; runner `--hadash-scroll`, default 300) and `hadash_glass` (1/0; runner `--hadash-glass`, default 1). Reports rAF intervals plus `page`: element count, updates and their average/max script time, long tasks | A heavy, realistic kiosk-dashboard load for driver and OS A/B tests; on a 2017-class SoC it runs well below 60 fps, so gains show up |
| `video` | 1280x720@30 H.264 clip (3 s) generated in memory before the warm-up, decoded in a loop with the default `video/avc` decoder into a letterboxed SurfaceView, released with presentation timestamps | Decoder throughput, buffer queue to SurfaceFlinger, video-layer scaling (HWC or GPU) |
| `brightness` | Not a smoothness scene and not part of "Run all": light sensor and adaptive brightness check, see below | Light sensor HAL/driver, the framework's auto-brightness loop |
| `entry` | Not part of "Run all"; run with `tools/run-tsvbench.sh entry [repeats] [label]`: force-stop, cold start of the app process, a fling-driven list measured from the first frame (no warm-up) with 3 injected flings (`input swipe`); result per fling window (1.5 s after each touch-down): frames, CPU p50/p90/max, frames over one period, long gaps; the runner prints the first fling against the later ones over all repeats | The first-swipe-after-start case that warm, scripted scenes never see (injected input is a lower bound) |
| `glbench` | Not part of "Run all": offscreen OpenGL ES 2 microbenchmarks in a private EGL context (no vsync, no UI): many tiny draws (kdraws/s, CPU and driver overhead), blended full-target fill (Mpixel/s), 256x256 texture upload (MB/s), FBO switching (k/s); 3 rounds each, median and spread in `extra.<name>.value` / `spread_pct` | Driver and kernel A/Bs below the 60 fps ceiling |
| `compute` | Not a smoothness scene and not part of "Run all": five steps of a fifth of the duration each, median of 3 rounds: integer work in a 16 KiB array on 1 thread and on every core (Mops/s), `System.arraycopy` between 32 MiB arrays on 1 thread and 4 MiB arrays per thread on every core (MB/s copied), and dependent random loads through a 32 MiB ring (ns per load). JSON `extra`: `cpu1_mops`, `cpuN_mops`, `copy1_mbs`, `copyN_mbs`, `latency_ns`, `threads` | CPU clock and core scaling, DRAM bandwidth and latency (bus/DDR frequency scaling); compares kernels, clocks and devices with the same code. Numbers include the ART JIT, so compare across Android versions with care |
| `speedometer` | Not a smoothness scene and not part of "Run all": [Speedometer 3](https://github.com/WebKit/Speedometer) (BrowserBench; BSD-2-Clause, copyright Apple, Google, Mozilla, Microsoft) in a WebView, started automatically with `sp_iterations` iterations (runner `--sp-iterations`, default 10, Speedometer's own default). The scene does not use the network and the app does not ship Speedometer: `run-tsvbench.sh` fetches a pinned commit once (git, cached in `~/.cache/tsvbench`, `SP_COMMIT` to change it) and pushes it into the app's files dir (`/sdcard/Android/data/org.tsv.bench/files/speedometer`, ~100 MB, once per version); the scene serves that copy from a private origin. JSON `extra`: `score`, `delta` (95 % confidence, needs 2+ iterations), `scores` (per iteration), `valid`, `version`, `metrics` (mean ms per suite). Takes several minutes on slow devices | How fast the WebView runs web-app work (JavaScript, DOM, style, layout): the page main-thread cost behind slow dashboards, which the smoothness scenes only show as a low rAF rate. Compare devices and builds; not meant for quick A/B loops |
| `touch` | Not part of "Run all": a swipe phase (the measurement duration), 10 s without input, then one tap. Guided (`--guided`): a person swipes and taps; unattended: the runner injects swipes and the tap with `input` (`extra.injected`, a lower bound: it skips the touchscreen and its driver). JSON `extra`: `report_rate_hz`, `report_interval_p50/p90_ms`, `report_jitter_ms`, `input_to_draw_p50/p90_ms` (event time to the draw that shows it), `first_touch_after_idle_ms`. NOTE: the unattended `touch` numbers are injected-input numbers, NOT touch-path facts (the touchscreen, its driver and the I2C bus are skipped); use `drag` for real touch-path measurements | Touch report rate and jitter, input-to-draw latency, the first touch after idle (input boost, CPU idle exit) — injected lower bound only |
| `drag` | Not part of "Run all", runner-driven by a uinput robot (`tools/robot.c`, built by `tools/build-robot.sh` with the NDK; pushed to `/data/local/tmp/robot` with IDC `device.internal = 1` so events are NOT injected): a vertical drag in the middle of the screen at `--drag-rate` Hz (default 60), `--drag-jitter` ms, `--drag-phase` ms. The scene records per Choreographer frame the raw (non-resampled) samples consumed and the drawn position. `--drag-unbuffered` requests unbuffered dispatch (Flutter/Chromium-style). JSON `extra`: `raw_samples`, `resampled_events`, `raw_rate_hz`, `raw_interval_p50/p90/max_ms`, `raw_phase_vs_vsync_p50/p90_ms`, `raw_per_frame_hist`, `share_exactly_1`, `drawn_disp_p50/p90_px`, `drawn_disp_cv`, `draw_lag_p50/p90_px` | Real touch-path drag metrics: raw samples per frame (0/1/2), displacement CV, raw interval and vsync phase — the measurement for input-pipeline A/Bs (resampling, SF durations, touch bus speed) |
| `wake` | Not part of "Run all", runner-driven: the screen goes off (power key), stays off `--wake-wait` s (default 30), the power key wakes it; `--wake-repeats` times (default 5). The scene shows over the keyguard and logs the wall-clock time of its first frame after each wake. JSON `extra`: `key_to_frame_ms` (from just before the runner's key; on old releases this includes the `input` tool's own start-up), `wake_to_frame_ms` (from the system's "Waking up from" log line), p50 of each | Screen-on latency: power HAL, display and panel power-up, first composition |
| `audio` | Not part of "Run all" (needs RECORD_AUDIO; the runner grants it): per capture source (mic, voice_recognition, voice_communication, camcorder, unprocessed) mono and stereo: opens?, 3 s room level (dBFS RMS: the noise floor in a quiet room), peak, all-zero samples (`muted`: hardware mute switch or silenced by another app), whether AEC/NS/AGC attach; mono recordings saved as WAV (the runner pulls them to `<label>-audio/`). Then a 1 kHz tone from the speaker (level, SNR) and a click round trip warm and after 5 s silence (`cold_start_extra_ms`: delay or lost start of the first sound after silence). Plays at the current media volume | Microphone path and capture sources, speaker-to-mic latency, amplifier/HAL standby behaviour (voice satellites) |
| `io` | Not part of "Run all": a 256 MiB file in the app's internal files dir: sequential write (fsync), sequential read, random 4 KiB reads (1, 4 and 8 in flight, each block read once per step; `hit_share` = reads under 50 us, i.e. from RAM) and random writes (fsync every 32), each up to 20 s (duration / 4). The runner drops the page cache before each read step (root; `cache_dropped`) | Storage stack speed as apps see it (filesystem, encryption, eMMC/UFS, I/O scheduler) |
| `codecs` | Not part of "Run all": every codec from MediaCodecList (hardware/software, sizes, max fps at 720p/1080p), and a decode test of test clips (H.264 720p30/1080p30/1080p60, HEVC 1080p30, VP8 720p30, VP9 720p30/1080p30) with every decoder that takes them, as fast as possible to a SurfaceView; `realtime` = keeps up with the clip's frame rate. The runner makes the clips once with ffmpeg (test pattern `testsrc2`, no third-party content) and pushes them once | Which formats decode in hardware and in real time (e.g. VP9 for web video) |
| `sensors` | Not part of "Run all": the sensor list, and light, proximity and accelerometer recorded at SENSOR_DELAY_GAME: delivered rate, event latency, mean/stdev, proximity transitions (guided: a hand over the sensor) | Sensor HAL and driver behaviour; run two units side by side in the same light |
| `net` | Not part of "Run all": Wi-Fi RSSI/link speed/frequency (no SSID or addresses stored), DNS lookup times, and against `tools/netserver.py` that the runner starts on its host: 10 TCP connects, 3 x 10 s download and upload, 200 UDP echoes (RTT, jitter, loss) | Wi-Fi driver and firmware quality on the real network. Do not run on two units at once |
| `ble` | Not part of "Run all": Bluetooth LE scan (low latency) for the measurement duration (e.g. `--duration 60`): devices, results/s, RSSI. Addresses are only counted, never stored. The runner grants the scan permission | Bluetooth LE reception. Do not run on two units at once |
| `memory` | Not part of "Run all": baseline, then WebViews + Java heap + bitmaps up to a target, hold, release; an animated canvas runs throughout, see below | Kernel reclaim (kswapd, zram, THP, compaction), lmkd, smoothness under memory pressure |

## Android versions

TsvBench runs on Android 8.1 (API 27) and newer, so the same hardware can be compared across
Android releases. Newer APIs are used only where they exist (`Compat.java`). On releases before
Android 12 the frame deadline and GPU time are not reported: `deadline-late %` and `gpu` stay empty
and jank counts vsync gaps only, so compare `gap jank %`, `missed vsyncs`, `interval` and `cpu`
across releases. Before Android 13, back cancels a scene through `onBackPressed()`.

## Install

On a screen with a smallest width of 600 dp or more, an app with target SDK 37 ignores the requested
orientation on Android 17 (the ThinkSmart View at density 160 is 800 dp wide; at 260 it is 492 dp and the request holds).
The audio scene saves its recordings as WAV files; they stay in the app's files dir until the app data is cleared.

Download `TsvBench-<version>.apk` from the [Releases](../../releases) page, check it against
`SHA256SUMS`, and install it with adb:

```sh
sha256sum -c SHA256SUMS
adb install -r TsvBench-<version>.apk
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
| `--ei codecs_paced <seconds>` (runner: `--codecs-paced`), with `--es codecs_only <part of clip name>`, `--es codecs_decoder hw\|sw`, `--es codecs_render ts\|now\|none` | `codecs` scene: plays every test clip at its own frame rate and counts late pictures and stalls, with time to first picture. The runner keeps the screen on during every run except the `wake` scene; a screen that is off makes hardware decoding look much slower |
| `--ei codecs_parallel <1 to 6>` (runner: `--codecs-parallel`) | `codecs` scene: instead of the decode test, 1 to N hardware decoders at the same time for every clip, then one clip of every kind together; every picture is compared with the software decoder's (`wrong_frames`, `missing_frames`), plus the speed of each decoder (`fps_each`) and its start time (`start_ms`); default off |
| `--ei codecs_input_size <n>` (runner: `--codecs-input-size`) | with `codecs_parallel`: the `max-input-size` the hardware decoders get; -1 leaves it out, 0 (default) is what the clip says. The result has the value given (`input_hint`) and the size of the input buffer (`input_capacity`) |
| `--es hadash_cards <plain, layer, skip or both>` (runner: `--hadash-cards`) | `hadash` scene: every card its own compositing layer, cards out of view not laid out or painted (25 % margin), or both; default plain |
| `--ei hadash_scroll <px/s>`, `--ei hadash_glass <0 or 1>` (runner: `--hadash-scroll`, `--hadash-glass`) | scroll speed (0 = static) and translucent blurred cards for the `hadash` scene | 300, 1 |
| `--ei sp_iterations <n>` (runner: `--sp-iterations`) | Speedometer iterations for the `speedometer` scene | 10 |
| `--es web_css_b64 <base64 CSS>` (runner: `--web-css CSS`) | style sheet appended to the page of the `web` and `webgl` scenes, to A/B page features (for example `*{animation:none!important}`); stored as `extra.web_css` | none |
| `--ei duration 15` | measured seconds per scene | 15 |
| `--ei warmup 2` | warm-up seconds per scene (not counted) | 2 |
| runner only: `--raw-frames` (extra `raw_frames true`) | store every frame as `frames_raw` (`cols` t_ms, total_ms, cpu_ms, gpu_ms; ~30 bytes per frame); `run-tsvbench.sh frames-csv <json> [scene]` prints CSV | off |
| runner only: `--compile FILTER|none` | compile the app with this filter (`pm compile -m`) before the run so background dexopt cannot move it; recorded in `env.runner.dexopt` | speed |
| `--es orientation portrait\|landscape\|any` | requested orientation | `portrait` |
| `--ez overlay true` | live fps / missed-vsync overlay, updated once per second | off |
| `--ez guided true` | brightness: guided test (a person follows the steps on screen, about 1 min, `duration` is ignored) | passive |
| `--ez force_auto true` | brightness: switch adaptive brightness on for the test if it is off (needs WRITE_SETTINGS, see below), and back afterwards | observe only |
| `--ei mem_target_mb 350` etc. | memory scene workload, see [Memory pressure scene](#memory-pressure-scene) | see there |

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
tools/run-tsvbench.sh thp-always --scenes memory --no-install         # memory pressure, defaults
tools/run-tsvbench.sh oc --scenes compute --duration 20 --no-install   # CPU, memory bandwidth, DRAM latency
tools/run-tsvbench.sh sp --scenes speedometer --no-install               # Speedometer 3 score (pushes a pinned copy once)
tools/run-tsvbench.sh thp-madvise --scenes memory --mem-target 400 --webviews 3 --hold 60 --no-install
tools/run-tsvbench.sh flag-x --scenes hadash,web --no-install --motion-check  # also check that the screen really moves
tools/run-tsvbench.sh summary results/build-a.json
tools/run-tsvbench.sh compare results/build-a.json results/build-b.json   # per scene: A, B, B-A, %
tools/run-tsvbench.sh storage                                         # eMMC/UFS wear + spare blocks (adb root)
tools/run-tsvbench.sh b --require-same results/build-a.json           # warn if the conditions differ from run a
tools/run-tsvbench.sh precheck results/build-a.json results/build-b.json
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

The results file on the device is rewritten after every scene (`"partial": true` until the last scene), so a scene that kills the app, such as `memory`, does not lose the scenes before it.

With `--motion-check` the runner takes 8 screenshots (`MOTION_FRAMES`) in a 6 s tail after the measured window of each animated
scene (`tail_ms`). The scene keeps running, but all its counters stop at the end of the measured window, so the screenshots do
not affect the numbers. Up to v3.29 the video, layers and web counters ran on in the tail: with `--motion-check` those versions
report 42 fps for the 30 fps clip and about 83 fps for surface A at 15 s, and their rAF numbers include the screenshots.
The runner stores `motion` per scene in the JSON: the share of changed pixels between the first two
(0.5 s apart; status and navigation bar excluded), the number of colours, how far the share of near-white
and pure-black pixels varies between the frames (`flash_pct`, in points) and a verdict (`OK`, `FROZEN`
below 0.2 % change, `BLANK` with three colours or fewer, `FLASH` when the white or black share varies by
more than 15 points: some frames draw with missing content). The screenshots are deleted right away; only
the numbers are kept. Use it for every driver or flag A/B: an app can composite 60 fps while its WebView
draws nothing or flickers, and the fps column alone does not show that. For the WebView scenes the page's own rate (`web rAF`) is what a user sees; the app
fps only says how often the app composited.

On devices whose composer is drm_hwcomposer, the runner also records its statistics for exactly the
run (it resets them with one `dumpsys SurfaceFlinger` before starting the app) as `hwc` in the JSON:
frames, composition efficiency, the share of pixels composed on the GPU, failed test commits and
flattened frames. The summary prints them on one line. This shows whether a change moved work
between the GPU and the display hardware.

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

## Memory pressure scene

Scene id `memory`, not part of "Run all". It creates a controllable, repeatable memory load
and keeps measuring smoothness, so two kernel memory configurations (for example
transparent huge pages `always` vs `madvise`, or MGLRU on/off) can be compared. The app
records its own view (ActivityManager, its own PSS, frame stats); the system side
(`/proc/meminfo`, `/proc/vmstat`, PSI, kswapd CPU, lmkd kills) is best collected from the
host over adb, using the phase markers below to cut the run into phases. No special
permission is needed.

Screen: phase and countdown in large type, allocated MB, ActivityManager `availMem`, trim
events and renderer state, an animated canvas (48 shapes and a sweep, redrawn every vsync),
and the WebViews in a row at the bottom.

**Phases** (each starts with a logcat marker):

1. **baseline** (`baseline_s`, 10 s): animation only, nothing allocated.
2. **ramp**: the WebViews load `assets/memload.html` one after the other. Each page fills
   `web_mb` / 4 CPU-backed 1024x1024 canvases with seeded noise and builds a long DOM
   (`web_rows` rows), then reports back. All WebViews share the app's single WebView
   renderer process, so this memory is in that process, not in the app. Then Java heap
   chunks (4 MB `byte[]`, up to `mem_java_mb`), then one `Bitmap` of `mem_step_mb` every
   `mem_step_ms` (bitmap pixels live in native memory) until `mem_target_mb`. The first
   WebView also loads Chromium itself, which shows up as a hitch in the ramp.
3. **hold** (`hold_s`, 30 s): everything stays allocated and attached. With `mem_touch` on,
   one bitmap is read back every 500 ms (one pixel per 4 KB page), so the allocation stays
   a working set and swapped-out pages come back. **The scene's top-level frame stats are
   this phase.**
4. **release**: bitmaps recycled, Java chunks dropped (plus one GC), the WebView renderer
   terminated and the WebViews destroyed; then `release_s` (10 s) of idle animation so
   the host can measure the recovery.
5. **end**: final marker, the result is delivered.

All allocated memory is written: every page holds seeded noise (each value used for two
neighbouring pixels, 6 bits per channel), so pages are never zero or same-filled and
compress roughly like ordinary app memory in zram. The same settings give the same content.

**The ramp stops early** (recorded as `allocated.stop_reason`) when any of these happen:
ActivityManager reports `lowMemory`, `availMem` minus the next step would fall under
`max(mem_min_avail_mb, threshold)` (`min_avail`), `onTrimMemory` RUNNING_LOW or higher
(Android 14+ normally no longer sends these to a foreground app; recorded anyway), an
`OutOfMemoryError` (`oom`), the WebView renderer died (`renderer_gone`), the Java heap
limit (only stops the Java part: `java_heap_limit`), or the ramp took longer than
`ramp_max_s` (`ramp_timeout`). Otherwise it is `target`. The app declares `largeHeap`; Java
chunks stay 48 MB below the heap limit. lmkd may still kill other apps (that is the point)
or, under extreme settings, the WebView renderer; a renderer death is recorded
(`renderer.gone`) and the scene carries on without it.

**Nothing is left behind**: at the end, on Back, on a watchdog timeout and when the
activity is destroyed, all bitmaps and Java chunks are freed, the WebViews destroyed and the
renderer process terminated.

### Memory options

Autorun extras (integers, `--ei`); the script options are in brackets:

| extra | meaning | default |
|-------|---------|---------|
| `mem_target_mb` (`--mem-target`) | bitmap memory to allocate | 350 |
| `mem_step_mb` (`--mem-step`) | bitmap size per step (1-64) | 16 |
| `mem_step_ms` (`--mem-step-ms`) | time between steps | 1000 |
| `mem_java_mb` (`--mem-java`) | Java heap to allocate (4 MB `byte[]` chunks), before the bitmaps | 32 |
| `mem_min_avail_mb` (`--mem-min-avail`) | stop the ramp when `availMem` would fall below this (or below ActivityManager's threshold if higher) | 200 |
| `mem_touch` (`--no-mem-touch` = 0) | 1 = read one bitmap back every 500 ms during hold | 1 |
| `webviews` (`--webviews`) | number of WebViews (0-6) | 3 |
| `web_mb` (`--web-mb`) | canvas memory per page (4 MB per canvas) | 40 |
| `web_rows` | DOM rows per page | 2000 |
| `baseline_s` (`--baseline`) | baseline phase | 10 |
| `hold_s` (`--hold`) | hold phase (the measured window; `duration` is ignored) | 30 |
| `release_s` (`--release`) | recovery wait after the release | 10 |
| `ramp_max_s` | hard limit for the ramp | 120 |

The normal `warmup` (2 s) is used as a settle time before the baseline. With the defaults
the scene takes about 1.5-2 minutes and allocates about 350 MB of bitmaps + 32 MB Java heap
+ 120 MB of page canvases (plus the renderer's own memory).

```sh
adb shell am start -n org.tsv.bench/.MainActivity --ez autorun true --es label thp-always \
    --es scenes memory --ei mem_target_mb 350 --ei webviews 3 --ei hold_s 30
```

### Logcat markers

All under the tag `TsvBench`, one line each:

```
TSVBENCH_MEM config t=<ms> run=<id> mem_target_mb=350 ... ramp_max_s=120
TSVBENCH_MEM phase=<baseline|ramp|hold|release> t=<ms> boot_ms=<ms> run=<id>
TSVBENCH_MEM event=<name> t=<ms> boot_ms=<ms> run=<id> [key=value ...]
TSVBENCH_MEM phase=end t=<ms> boot_ms=<ms> run=<id> summary="..."
```

`t` is milliseconds since the scene started, `boot_ms` is `SystemClock.elapsedRealtime()`
(CLOCK_BOOTTIME, the clock behind `/proc/uptime` on recent kernels), `run` is the run id
of the autorun. Events: `webview_load`, `webview_ready` (load_ms, canvas_mb, dom_nodes),
`webview_error`, `java_alloc`, `java_done`, `step` (n, bitmap_mb, total_mb), `stop`
(reason), `ramp_end` (reason and MB per kind), `trim` (level, name),
`low_memory_callback`, `renderer_gone` (did_crash, priority), `released`, `freed` (mb).
Example host-side split: `adb logcat -v epoch -s TsvBench | grep TSVBENCH_MEM`.

### Memory JSON fields

The scene's result has the usual frame stats (for the **hold** phase) and under `extra`:

| field | meaning |
|-------|---------|
| `kind`, `summary`, `partial` | `"memory"`, one-line summary, true if the scene ended early (Back, watchdog) |
| `config` | all options above as used, plus `settle_ms` |
| `system` | `large_heap`, `memory_class_mb`, `large_memory_class_mb`, `java_max_heap_mb`, `low_ram_device`, `total_mem_mb`, `threshold_mb`, `avail_at_start_mb`, `webview_package` |
| `phases[]` | per phase: `name`, `start_ms`, `end_ms`, `duration_ms`, `pss_kb` / `native_heap_kb` / `java_used_kb` of the app process at the end of the phase (`Debug.getPss()`), `avail_first_mb` / `avail_last_mb` / `avail_min_mb`, and `frames` (fps, jank_pct, gap_jank_pct, over_deadline_pct, missed_vsyncs, frame_interval_ms, cpu_p50/p90_ms, main_missed_vsyncs) |
| `allocated` | `bitmap_mb`, `bitmap_steps`, `java_mb`, `java_chunks`, `web_canvas_mb` (as reported by the pages), `total_mb`, `target_mb`, `reached_target`, `stop_reason`, `freed_mb`, `touches` |
| `webviews[]`, `webviews_loaded` | per WebView: `ok`, `load_ms`, `canvases`, `canvas_mb`, `dom_nodes`, `build_ms`, `error` |
| `renderer` | `gone` (any `onRenderProcessGone` before the release), `events[]` (`t_ms`, `phase`, `did_crash`, `priority_at_exit`), `at_release` (`terminated`, `terminate_refused`, `no_handle`, `not_needed`, ...) |
| `trim_events[]`, `low_memory_callbacks` | every `onTrimMemory` with `t_ms`, `phase`, `level`, `name`; `onLowMemory` count |
| `mem_info` | ActivityManager.MemoryInfo: `threshold_mb`, `total_mb`, `low_memory_seen`, `avail_min_mb` (+ `avail_min_t_ms`), `avail_baseline_mb`, `avail_hold_end_mb`, `avail_release_end_mb`, and `samples[]` every 500 ms: `t_ms`, `phase`, `avail_mb`, `low`, `alloc_mb` |
| `events[]` | the logcat events above with `t_ms`, `phase`, `detail` |

The `RESULT` line adds `mem_alloc_mb`, `mem_bitmap_mb`, `mem_java_mb`, `mem_web_mb`,
`mem_webviews`, `mem_avail_min_mb`, `mem_avail_base_mb`, `mem_avail_end_mb`, `mem_stop`,
`mem_trims` and `mem_renderer_gone`. `run-tsvbench.sh summary` prints the hold row in the
table plus a memory block with one line per phase; `compare` adds the memory numbers and
per-phase jank.

## Reliability soak, launch times and parity

```sh
tools/run-tsvbench.sh soak 2h nightly          # scene mix + 5 min idle per round, hourly health table
tools/run-tsvbench.sh launch 10 rel-a          # start times of the same APK (empty activity cold/warm, main cold)
tools/run-tsvbench.sh parity ref/ cand/ --md parity.md --csv parity.csv   # several rounds per side
```

`soak` (tools/soak.sh) loops `SOAK_SCENES` (default web, hadash, list, anim, video, compute; `SOAK_DUR` s each)
and `SOAK_IDLE` s idle, then pings the gateway. Per hour it reports scene completions, stalls (a frame interval over
500 ms), app crashes, ANRs, GPU faults, kernel oopses, low-memory kills, Wi-Fi disconnects, ping loss, lowest
available memory and highest temperature. A reboot (boot id changes) or the device leaving adb is a FAIL with its
time. The patterns per driver and log are in `tools/soak-patterns.conf` (kernel log needs adb root on recent
releases; the report says whether it was readable). Touch `<outdir>/<label>/STOP` to stop after the round.

`launch` starts an empty activity inside TsvBench (cold after force-stop and a dropped page cache, and warm) and
the main screen cold, `am start -W` each, and prints median and p90. The same APK on two releases gives a fair
comparison, unlike a system app that differs per release.

`parity` reads every run JSON under two directories (e.g. 3 rounds per unit) and prints per metric: ref and cand
mean, ratio, noise band (run-to-run spread per side, at least `--floor` %, default 3; `--noise <dir>` adds an A/A
set) and a verdict: parity, cand better, cand worse, inconclusive (rounds disagree), or info (context metrics such
as GPU clock). The metric table in `tools/parity.py` holds the direction and an area per metric.

## Run conditions and system samples

Two numbers are only comparable when the runs happened under the same conditions. Every run JSON has
an `env` block with a `start` and an `end` snapshot taken by the app: SDK, fingerprint, ABIs, WebView
package and version, GL renderer and version, the three animation scales, screen brightness and auto
mode, display size, refresh rate, density, uptime, available and total memory, low-memory flag and
the thermal status (API 29+, else -1). The runner adds `env.ks_running` (whether Kiosk Satellite is
running, a common wall-panel app) and `env.runner` (read over adb at the end of the run: kernel, boot id,
CPU governors and limits per policy, GPU devfreq governor and limits, `vendor.mesa.*`, `debug.hwui.*`,
`debug.renderengine.*`, `debug.sf.*` properties, hash of the Mesa driver, the app's compile filter and version).
The app adds `kernel` and `app_version` to the snapshots.

`precheck <a.json> <b.json>` (or `--require-same <a.json>` on a new run) compares the animation
scales, brightness, display, density, refresh rate, orientation, WebView major version and
`ks_running` and every `env.runner` entry except the boot id (a stale property, another governor or driver, a
different compile filter), and prints a loud warning per difference (exit code 1). It also says whether both
runs were in the same boot.

The app cannot read clocks or temperatures on recent Android (SELinux), so the runner samples them
over adb about once per second while the run lasts (`--no-sampler` switches this off). The raw
samples land in `sys` (`t` device wall clock in ms, `cpu_khz` per core, `idle_usage` cpuidle entries
per state summed over the cores, `gpu_hz`, `gpu_busy_pct` where the driver exposes it (the kgsl
driver of older vendor kernels), `ddr_vote` (kgsl-era `cpubw` devfreq), `mem_avail_kb`, `temp_c` per
thermal zone, normalised to degrees C). Each scene carries `t_start_ms` / `t_end_ms` and a `sys`
summary over its span: `cpu_mhz_mean`, `gpu_mhz_mean`, `gpu_busy_pct`, `max_temp_c` (CPU, GPU and
tsens zones), `mem_avail_min_mb` and `idle_entries_per_s`, plus, where the kernel has them, the stall time
per scene from PSI (`psi_cpu_stall_ms`, `psi_memory_stall_ms`, `psi_io_stall_ms`) and the deltas of major faults
and swap in/out (`vm_*_delta`). The sampler uses shell builtins only (one `date` and one `sleep` per sample, interval
~1.09 s; the earlier version forked ~40 processes and ran at ~2.1 s). Missing nodes are skipped. The summary
prints one `sys` line per scene and one `env` line.

## Storage health

Every run records the built-in storage's health in the JSON (`storage`), and the main screen shows it:

| field | meaning |
|---|---|
| `type` | `emmc` or `ufs` |
| `life_a`, `life_b` (+ `_text`) | the device's own wear estimates for its two memory types, in 10 % steps of the rated erase cycles: 1 = 0-10 % used ... 10 = 90-100 %, 11 = beyond the rated life, 0 = not reported |
| `pre_eol` (+ `_text`) | spare (reserved) blocks: 1 normal, 2 warning (80 % used), 3 urgent (90 % used) |
| `verdict` | OK, WARN (estimate 8+ or spare blocks warning), FAIL (estimate 10+ or urgent), UNKNOWN |
| `data_total_mb`, `data_free_mb` | size and free space of /data |
| `name`, `manfid`, `date`, `fwrev` | eMMC model, manufacturer id, manufacturing date, firmware (no serial number or CID) |
| `source` | `adb` (read by the runner) or `app` |

The main screen has a **Storage health** card: verdict (OK / WARN / FAIL), both wear estimates, the
spare-block state, chip model, free space, and where the values came from.

Apps are normally not allowed to read the wear registers (SELinux), so the app alone usually reports
only free space. `tools/run-tsvbench.sh` reads them through adb (needs `adb root`, i.e. a userdebug or
eng build) after each run, and `tools/run-tsvbench.sh storage` prints them without running scenes.
Both hand the values to the app (`am start ... --es storage_b64 <base64 JSON>`); the app keeps the last
values with their time, shows them on the card and puts them in later runs' JSON
(`source: "adb (last runner read)"`, `measured_at_ms`). Free space is always read live.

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
- **cpu** (`cpu_ms`): UI thread plus RenderThread time per frame (the command-issue part includes waiting for a free buffer, so it
  moves with the buffer-queue depth, 3-4x between runs at identical fps and jank; do not read it as work): input, animation,
  measure/layout and draw (`ui_thread_ms`) plus sync and command issue
  (`render_thread_ms`). Swap buffers is kept separate (`swap_ms`) because it includes
  blocking waits for a free buffer and GPU fences (back-pressure), not work.
- **gpu** (`gpu_ms`): `GPU_DURATION`.
- **SF jank** (`jankdata`, API 36+): SurfaceFlinger's own per-frame classification of this window's frames
  (`AttachedSurfaceControl.registerOnJankDataListener`): `jank_any`, `jank_app` (the app missed its deadline),
  `jank_composer`, `jank_other`, `jank_any_pct`. It sees the presented frame, so it separates app from composer
  misses without perfetto. Not available before API 36 (`available: false`); SurfaceView and video content are not
  in the app window's data.
- **overrun** (`work_overrun_ms`, `deadline_overrun_ms`): signed headroom per frame. `work_overrun_ms` is UI thread plus
  sync time minus one refresh period (the render thread's command issue is left out: it includes the wait for a free
  buffer, which depends on how many frames are in flight and flips between runs, see `cpu_ms`); `deadline_overrun_ms` is TOTAL_DURATION minus the frame deadline (API 31+ only). Negative
  means headroom. A scene at the 60 fps ceiling shows no fps or jank change, but its overrun percentiles still move,
  so use these to see small gains (p90 and p99 are the tail). `compare` marks a change inside the noise band
  (3 % relative and 0.2 absolute, 1 point for % metrics; env `COMPARE_NOISE_PCT`) with `~` instead of better/worse.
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

`app/` is a plain Java app without Gradle: an AOSP `android_app` module (`Android.bp`) that can also be
built with the Android SDK alone. Two routes give the same APK contents.

### Route A: inside an AOSP or LineageOS tree (how the releases are built)

Copy `app/` into the source tree, for example as `packages/apps/TsvBench` or
`device/<vendor>/<device>/apps/TsvBench`, then:

```sh
source build/envsetup.sh
lunch <your-target>
m TsvBench
adb install -r out/target/product/<device>/system/app/TsvBench/TsvBench.apk
```

It doesn't need to be in `PRODUCT_PACKAGES`; it's meant to be installed separately with adb. The
build signs it with the tree's default key; in a test-keys tree that is the public AOSP test key,
which is what the release APKs carry (certificate SHA-256 `a40da80a...5dc`). The version code is the
tree's platform SDK level. The releases so far were built in a LineageOS 24 tree by putting `app/`
temporarily in place of the device tree's own `apps/TsvBench` copy, running `m TsvBench`, and putting
the original back.

### Route B: Android SDK only (`tools/build-apk-local.sh`)

```sh
tools/build-apk-local.sh TsvBench-local.apk
```

Needs the Android SDK (`~/Android/Sdk` or `ANDROID_SDK`: build-tools with aapt2/d8/zipalign/apksigner,
and a `platforms/android-NN`). It uses `javac` if a JDK is installed, otherwise a JDK container
(`podman run eclipse-temurin:21-jdk`). Steps: aapt2 compile/link (manifest, resources, assets,
R.java), javac against `android.jar`, d8, zipalign, apksigner. By default it signs with the public AOSP
test key (downloaded once from AOSP into `~/.cache/tsvbench-testkey/`) and version code 37, so the
result installs over a release with `adb install -r`. Set `KEY_PK8`/`KEY_PEM` for your own key,
`VERSION_CODE`/`VERSION_NAME`/`TARGET_SDK`/`PLATFORM` to override the defaults.

An APK signed with a different key than the installed one has to replace it: `adb uninstall
org.tsv.bench` first (results stored in the app are lost).

### Making a release

`tools/release.sh` does it in one go: next version (v3.4 -> v3.5, or give `vX.Y`), APK built with
`tools/build-apk-local.sh`, `SHA256SUMS`, annotated tag, push of `main` and the tag, and the GitHub
release with the APK, the checksum and notes (the commit subjects since the previous tag, or
`--notes-file`). `--dry-run` builds and shows everything without publishing. Install and run the APK
on a device before releasing.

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
- `animator_duration_scale` is recorded per scene. Since v3.9 the `anim` scene drives all motion from
  scene time, so it does the same work with animations turned off (scale 0); up to v3.8 its cards stood
  still at scale 0 and its numbers are not comparable with later versions on such devices.
- Portrait is requested, but if the window manager ignores orientation requests
  (large-screen rules) the scene runs in the current orientation. The JSON records the
  window size per scene.
- The video clip is generated on the device with the AVC encoder. If both generation paths
  fail, the scene ends with an `error` naming each path's codec and last step; the other
  scenes still run, and every scene has a watchdog.
- Memory scene: `availMem` is the framework's estimate, not `MemAvailable`; use the host
  side for kernel numbers. The renderer's memory isn't in the app's PSS. Results depend
  on what else is running (cached apps get killed first), so start both sides of an A/B
  from the same state (for example right after boot, after the same idle time). If lmkd
  kills TsvBench itself, the run produces no result and the script times out.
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
