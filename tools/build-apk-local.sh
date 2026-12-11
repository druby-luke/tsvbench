#!/usr/bin/env bash
# Build TsvBench.apk without an AOSP tree: Android SDK (aapt2, d8, zipalign, apksigner, android.jar)
# on this machine, javac from a JDK container (podman) when no local JDK is installed.
#
# Usage: tools/build-apk-local.sh [out.apk]        (default: ./TsvBench-local.apk)
# Env:   ANDROID_SDK  (default ~/Android/Sdk), BUILD_TOOLS (default: newest in the SDK),
#        PLATFORM     (default: newest android-NN in the SDK; the API level to compile against),
#        VERSION_CODE (default 37), TARGET_SDK (default 37), VERSION_NAME (default: git describe),
#        KEY_PK8 / KEY_PEM: signing key. Default: the public AOSP test key (testkey), the same key
#        the release APKs built in an AOSP tree carry, so this APK installs over a release
#        (`adb install -r`). It is downloaded once from AOSP into ~/.cache/tsvbench-testkey/.
#        Use your own key for anything you distribute widely.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"; APP="$HERE/app"
OUT="$(realpath -m "${1:-TsvBench-local.apk}")"
SDK="${ANDROID_SDK:-$HOME/Android/Sdk}"
BT="${BUILD_TOOLS:-$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)}"
PLAT="${PLATFORM:-$(ls -d "$SDK"/platforms/android-* | sort -V | tail -1)}"
JAR="$PLAT/android.jar"
VCODE="${VERSION_CODE:-37}"
TSDK="${TARGET_SDK:-37}"   # independent of the version code
VNAME="${VERSION_NAME:-$(git -C "$HERE" describe --tags --always --dirty 2>/dev/null || echo dev)}"
for t in aapt2 d8 zipalign apksigner; do [ -x "$BT/$t" ] || { echo "missing $BT/$t" >&2; exit 1; }; done
[ -f "$JAR" ] || { echo "missing $JAR" >&2; exit 1; }

W="$(mktemp -d)"; trap 'rm -rf "$W"' EXIT
mkdir -p "$W/res" "$W/gen" "$W/classes" "$W/dex"

# 1. resources -> R.java + base APK with manifest, resources and assets
"$BT/aapt2" compile --dir "$APP/res" -o "$W/res/"
"$BT/aapt2" link -o "$W/base.apk" -I "$JAR" --manifest "$APP/AndroidManifest.xml" -A "$APP/assets" \
  --java "$W/gen" --min-sdk-version 27 --target-sdk-version "$TSDK" \
  --version-code "$VCODE" --version-name "$VNAME" "$W"/res/*.flat

# 2. javac (local JDK if there is one, else a JDK container)
SRCS=$(cd "$APP/src" && find . -name '*.java'; cd "$W/gen" && find . -name '*.java' | sed 's#^#GEN/#')
if command -v javac >/dev/null; then
  (cd "$APP/src" && javac -nowarn -encoding UTF-8 --release 17 -cp "$JAR" -d "$W/classes" \
    $(echo "$SRCS" | sed "s#^GEN/#$W/gen/#"))
else
  podman run --rm -v "$APP/src:/src:ro,z" -v "$W:/w:z" -v "$PLAT:/plat:ro,z" -w /src \
    docker.io/library/eclipse-temurin:21-jdk \
    javac -nowarn -encoding UTF-8 --release 17 -cp /plat/android.jar -d /w/classes \
    $(echo "$SRCS" | sed "s#^GEN/#/w/gen/#")
fi

# 3. dex, add to the APK, align, sign
"$BT/d8" --release --min-api 27 --lib "$JAR" --output "$W/dex" $(find "$W/classes" -name '*.class')
cp "$W/base.apk" "$W/unsigned.apk"
(cd "$W/dex" && zip -q -j "$W/unsigned.apk" classes*.dex)
"$BT/zipalign" -f -p 4 "$W/unsigned.apk" "$W/aligned.apk"
PK8="${KEY_PK8:-}"; PEM="${KEY_PEM:-}"
if [ -z "$PK8" ]; then
  K="$HOME/.cache/tsvbench-testkey"; mkdir -p "$K"
  U=https://android.googlesource.com/platform/build/+/refs/heads/main/target/product/security
  [ -s "$K/testkey.pk8" ] || curl -fsSL "$U/testkey.pk8?format=TEXT" | base64 -d > "$K/testkey.pk8"
  [ -s "$K/testkey.x509.pem" ] || curl -fsSL "$U/testkey.x509.pem?format=TEXT" | base64 -d > "$K/testkey.x509.pem"
  PK8="$K/testkey.pk8"; PEM="$K/testkey.x509.pem"
fi
"$BT/apksigner" sign --key "$PK8" --cert "$PEM" --out "$OUT" "$W/aligned.apk" 2>/dev/null
"$BT/apksigner" verify "$OUT" 2>/dev/null
echo "built $OUT ($VNAME, versionCode $VCODE, compiled against $(basename "$PLAT"))"
