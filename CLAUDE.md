TsvBench: public benchmark app (app/, plain Java AOSP module) + runner (tools/run-tsvbench.sh) + Flutter companion (flutter/). README has the scenes, JSON fields, build routes and release steps.
After every change: build (tools/build-apk-local.sh), install and test on a device, commit, then release automatically with tools/release.sh (next version, APK, SHA256SUMS, tag, push, GitHub release). Release notes say which key signed the APK and whether the Flutter app changed.
Public repo: never commit personal data, device serials, IPs, test results from real homes, or screenshots of dashboards.
