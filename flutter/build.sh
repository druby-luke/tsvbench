#!/usr/bin/env bash
# Builds TsvBenchFlutter.apk in a Flutter container (podman or docker), pinned to the Flutter version
# Kiosk Satellite ships with, so Impeller/Skia results match what that app runs.
# Usage: flutter/build.sh [image]   (default localhost/flutter-tsv:3.44.6; any cirruslabs/flutter image works)
# Output: flutter/build/TsvBenchFlutter.apk
set -euo pipefail
D="$(cd "$(dirname "$0")" && pwd)"
IMG="${1:-localhost/flutter-tsv:3.44.6}"
RT="$(command -v podman || command -v docker)"
cp "$D/../app/assets/dashboard.html" "$D/assets/dashboard.html"
"$RT" run --rm -v "$D:/src:Z" -v flutter-tsv-gradle:/root/.gradle -v flutter-tsv-sdk:/opt/android-sdk-linux -v flutter-tsv-android:/root/.android "$IMG" bash -lc 'mkdir -p /work && cd /work && 
  set -e
  git config --global --add safe.directory "*"
  flutter create --org org.tsv.bench --project-name tsvbench_flutter --platforms android tsvbench_flutter >/dev/null
  cd tsvbench_flutter
  cp -r /src/lib /src/assets /src/pubspec.yaml .
  sed -i "s/applicationId = \".*\"/applicationId = \"org.tsv.bench.flutter\"/; s/namespace = \".*\"/namespace = \"org.tsv.bench.flutter\"/" android/app/build.gradle.kts
  rm -rf android/app/src/main/kotlin && mkdir -p android/app/src/main/kotlin/org/tsv/bench/flutter
  cp /src/android-src/MainActivity.kt android/app/src/main/kotlin/org/tsv/bench/flutter/
  sed -i "s/android:label=\"[^\"]*\"/android:label=\"TsvBench Flutter\"/" android/app/src/main/AndroidManifest.xml
  flutter pub get >/dev/null
  flutter build apk --release --target-platform android-arm64 --no-tree-shake-icons
  mkdir -p /src/build && cp build/app/outputs/flutter-apk/app-release.apk /src/build/TsvBenchFlutter.apk
  flutter --version | head -1 > /src/build/flutter-version.txt'
sha256sum "$D/build/TsvBenchFlutter.apk"
