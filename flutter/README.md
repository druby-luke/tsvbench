# TsvBench Flutter

A companion app to TsvBench for the **Flutter engine**. TsvBench measures the Android platform itself
(HWUI, SurfaceView, MediaCodec, the system WebView). Many kiosk apps, though, are written in Flutter and
draw through Flutter's own renderer: **Impeller** (the default) or **Skia** (being phased out). How a
device's GPU driver copes with Impeller can differ a lot from how it copes with HWUI, so this app runs
Flutter scenes with the renderer chosen per run.

The app is built with the same Flutter version as [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite)
(3.44.6), so its results match what that app runs.

## Scenes

| Scene | What it does | What it exercises |
| --- | --- | --- |
| `flist` | Settings-style list (avatars, titles, subtitles, section headers, switches), scrolled at 1400 px/s up and down | Text, simple shapes, scrolling: the everyday case |
| `fcards` | Dashboard grid of 12 cards: counters, arc gauges and sparklines redrawn every frame, shadows, fading chips | CustomPaint paths, shadows, opacity |
| `flayers` | Ten translucent, clipped, gradient layers moving under two frosted (blurred) panels | saveLayer, clips, BackdropFilter blur |
| `fweb` | The `dashboard.html` page from TsvBench's `web` scene in a WebView platform view, with a Flutter bar animating on top | Platform views: hybrid composition (`hc`) or texture layer (`tlhc`) |

Each scene runs a warm-up, then is measured for `duration` seconds. The results use TsvBench's JSON
format and field names, from Flutter's own `FrameTiming`:

- `frame_interval_ms`, `fps`, `jank_pct`, `frame_gaps_missed_vsyncs`: from the raster-finish times.
- `ui_thread_ms`: the build phase (Dart, UI thread).
- `render_thread_ms`: the raster phase (Flutter's raster thread, including `eglSwapBuffers`).
  On a GPU-bound device the GPU wait shows up here, as Android throttles a GL producer on the
  previous frame's GPU fence.
- `cpu_ms`: build + raster per frame.
- `latency_ms`: vsync to raster finished.

Flutter gives no GPU timing, so the `gpu` columns stay empty.

## Install

Download `TsvBenchFlutter-v3.2.apk` from the [Releases](../../../releases) page (check it against
`SHA256SUMS`) and `adb install -r` it, or let the runner install it (`APK=... --app flutter`).

## Run

```sh
tools/run-tsvbench.sh impeller --app flutter --renderer impeller
tools/run-tsvbench.sh skia     --app flutter --renderer skia --no-install
tools/run-tsvbench.sh compare results/impeller.json results/skia.json
# platform view embedding, other engine switches:
tools/run-tsvbench.sh web-tlhc --app flutter --scenes fweb --webview-mode tlhc --no-install
tools/run-tsvbench.sh sdf --app flutter --renderer impeller --engine-args "--impeller-use-sdfs" --no-install
```

| Option | Meaning |
| --- | --- |
| `--renderer impeller\|skia` | Engine renderer for this run (default: the engine default, Impeller) |
| `--impeller-backend opengles\|vulkan` | Impeller backend (default: Vulkan when usable, else OpenGL ES) |
| `--webview-mode hc\|tlhc` | `fweb` embedding: hybrid composition (default) or texture layer |
| `--engine-args "..."` | Any other engine switches, space separated |
| `--scenes`, `--duration`, `--warmup` | As in TsvBench |

The renderer is chosen by creating the Flutter engine with the switches from the launch intent (the
runner restarts the app for every run), the same way Kiosk Satellite chooses its renderer. The
JSON records the renderer and switches under `flutter`.

## Build

```sh
flutter/build.sh            # needs podman or docker; output flutter/build/TsvBenchFlutter.apk
```

`build.sh` runs `flutter create` in a container, copies in `lib/`, `pubspec.yaml`, the Android
`MainActivity.kt` and the shared `dashboard.html`, and builds a release APK for arm64. The default
image `localhost/flutter-tsv:3.44.6` is `ghcr.io/cirruslabs/flutter:3.44.0` with the SDK checked out
at tag 3.44.6; any cirruslabs image works (`flutter/build.sh ghcr.io/cirruslabs/flutter:3.44.0`).
The APK is signed with the Flutter debug key: uninstall it before installing a build signed
differently.
