#!/usr/bin/env bash
# Run from the downloaded release-assets directory.
set -euo pipefail
shopt -s nullglob
tag=${1:?expected release tag}
files=(*.apk *.dmg *.tar.gz)
if [[ ${#files[@]} != 6 ]]; then
  echo "Expected one APK, one DMG and four Hub bundles for $tag" >&2
  exit 1
fi

apk="lework-${tag}-android-release.apk"
if [[ ! -f "$apk" ]]; then
  apk="lework-${tag}-android-debug.apk"
fi
expected=("$apk" "Lework-${tag}-macos-arm64.dmg")
for platform in darwin-arm64 darwin-x64 linux-x64 linux-arm64; do
  expected+=("lework-hub-${tag}-$platform.tar.gz")
done
for file in "${expected[@]}"; do
  if [[ ! -f "$file" || ! -s "$file" || -L "$file" ]]; then
    echo "Invalid release asset: $file" >&2
    exit 1
  fi
done
sha256sum "${expected[@]}" > SHA256SUMS.txt
cat SHA256SUMS.txt
