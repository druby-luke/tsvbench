#!/usr/bin/env bash
# Publish a TsvBench release: tag, build the APK (tools/build-apk-local.sh, AOSP test key), checksum,
# push main + tag, and create the GitHub release with the APK and SHA256SUMS.
#
# Usage: tools/release.sh [vX.Y] [--notes-file FILE] [--dry-run]
#   vX.Y          default: the next minor version after the newest vX.Y tag (v3.4 -> v3.5)
#   --notes-file  release text (Markdown); default: the commit subjects since the previous tag
#   --dry-run     build and show what would be published, without tagging or pushing
# Refuses to run with uncommitted changes or when HEAD is already tagged.
set -euo pipefail
HERE="$(cd "$(dirname "$0")/.." && pwd)"; cd "$HERE"
VER=""; NOTES=""; DRY=0
while [ $# -gt 0 ]; do case "$1" in
  --notes-file) NOTES="$2"; shift;; --dry-run) DRY=1;; v*) VER="$1";;
  *) echo "unknown arg $1" >&2; exit 2;; esac; shift; done
[ -z "$(git status --porcelain)" ] || { echo "uncommitted changes; commit first" >&2; exit 1; }
PREV="$(git tag --sort=-v:refname | grep -E '^v[0-9]+\.[0-9]+$' | head -1)"
if [ -z "$VER" ]; then
  maj="${PREV#v}"; maj="${maj%%.*}"; min="${PREV##*.}"; VER="v$maj.$((min + 1))"
fi
[[ "$VER" =~ ^v[0-9]+\.[0-9]+$ ]] || { echo "version must look like v3.5" >&2; exit 2; }
git rev-parse -q --verify "refs/tags/$VER" >/dev/null && { echo "tag $VER exists" >&2; exit 1; }
[ -z "$(git tag --points-at HEAD)" ] || { echo "HEAD is already tagged ($(git tag --points-at HEAD))" >&2; exit 1; }

OUT="$(mktemp -d)"; trap 'rm -rf "$OUT"' EXIT
APK="$OUT/TsvBench-$VER.apk"
VERSION_NAME="$VER" tools/build-apk-local.sh "$APK"
(cd "$OUT" && sha256sum "TsvBench-$VER.apk" > SHA256SUMS)
if [ -z "$NOTES" ]; then
  NOTES="$OUT/notes.md"
  { echo "Changes since $PREV:"; echo
    git log --no-merges --format='- %s' "$PREV"..HEAD; echo
    echo "\`TsvBench-$VER.apk\` is signed with the AOSP test key (same as earlier releases; installs over them with \`adb install -r\`)."
    git diff --quiet "$PREV"..HEAD -- flutter || echo "The Flutter companion app changed: build it with flutter/build.sh."
    git diff --quiet "$PREV"..HEAD -- flutter && echo "The Flutter companion app is unchanged; use the APK from its last release."
  } > "$NOTES"
fi
echo "== $VER  (previous $PREV)"; cat "$OUT/SHA256SUMS"; echo; cat "$NOTES"
[ "$DRY" = 1 ] && { echo "(dry run: nothing tagged or pushed)"; exit 0; }

git tag -a "$VER" -m "TsvBench $VER"
git push -q origin HEAD:main
git push -q origin "$VER"
gh release create "$VER" "$APK" "$OUT/SHA256SUMS" --verify-tag --title "TsvBench $VER" --notes-file "$NOTES"
