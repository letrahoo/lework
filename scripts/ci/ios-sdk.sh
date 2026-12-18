#!/usr/bin/env bash
# Select the same SDK before tsnet, Gradle and Xcode on both PR and signing runners.
set -euo pipefail
if [[ -d /Applications/Xcode_26.3.app/Contents/Developer ]]; then
  export DEVELOPER_DIR=/Applications/Xcode_26.3.app/Contents/Developer
fi
xcodebuild -version
sdk="$(xcrun --sdk iphoneos --show-sdk-version)"
echo "iOS SDK $sdk"
if [[ ! "$sdk" =~ ^[0-9]+(\.[0-9]+)*$ ]] || [[ "${sdk%%.*}" -lt 26 ]]; then
  echo "::error::TestFlight requires iOS SDK 26 or later. Check the runner's Xcode version."
  exit 1
fi
echo "DEVELOPER_DIR=${DEVELOPER_DIR:-$(xcode-select -p)}" >> "$GITHUB_ENV"
