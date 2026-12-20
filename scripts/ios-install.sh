#!/usr/bin/env bash
# Build, sign, verify, and install/upload the Lework iOS client.
# Usage:
#   ./scripts/ios-install.sh --simulator                       # Build for iOS Simulator (arm64)
#   ./scripts/ios-install.sh --device-compile                  # Compile & link for iphoneos arm64 (unsigned check)
#   ./scripts/ios-install.sh --install [DEVICE_UDID]           # Build, auto-sign, verify & install to paired iPhone
#   ./scripts/ios-install.sh --testflight [--export-only]      # Archive, sign & upload to TestFlight (or export .ipa)
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="$REPO_ROOT/app"
IOS_DIR="$APP_DIR/iosApp"
DERIVED_DATA="$APP_DIR/build/ios-derived"
[[ -f "$HOME/.lework/ios.env" ]] && source "$HOME/.lework/ios.env"
BUNDLE_ID="${LEWORK_IOS_BUNDLE_ID:-com.letra.lework}"
TEAM_ID="${APPLE_TEAM_ID:-}"

MODE="${1:---simulator}"
if [[ $# -gt 0 ]]; then
  shift
fi

case "$MODE" in
  --simulator|--device-compile|--install|--testflight) ;;
  -h|--help)
    sed -n '2,7p' "$0" | sed 's/^# \{0,1\}//'
    exit 0
    ;;
  *)
    echo "Usage: $0 [--simulator | --device-compile | --install [DEVICE_UDID] | --testflight [--export-only]]" >&2
    exit 1
    ;;
esac

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:/usr/local/go/bin:/opt/homebrew/bin:$HOME/.local/bin:$PATH"

resolve_team_id() {
  local prefer_dist="${1:-0}"
  if [[ -n "$TEAM_ID" ]]; then
    return 0
  fi

  if [[ "$prefer_dist" -eq 1 ]]; then
    TEAM_ID="$(security find-certificate -a -c "Apple Distribution" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    # Prefer a paid Apple Developer Team ID (Developer ID Application / Apple Distribution / non-free Xcode team)
    # when both a legacy Personal Team and a paid team exist on the same Mac.
    TEAM_ID="$(security find-certificate -a -c "Developer ID Application" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    TEAM_ID="$(security find-certificate -a -c "Apple Distribution" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    TEAM_ID="$(python3 - <<'PY' 2>/dev/null || true
import plistlib, subprocess
try:
    raw = subprocess.check_output(['defaults', 'export', 'com.apple.dt.Xcode', '-'])
    data = plistlib.loads(raw)
    teams_map = data.get('IDEProvisioningTeamByIdentifier') or {}
    for entries in teams_map.values():
        if isinstance(entries, list):
            for entry in entries:
                if isinstance(entry, dict) and not entry.get('isFreeProvisioningTeam', False):
                    tid = str(entry.get('teamID') or '').strip()
                    if len(tid) == 10:
                        print(tid)
                        raise SystemExit(0)
except SystemExit:
    raise
except Exception:
    pass
PY
)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    TEAM_ID="$(security find-certificate -a -c "Apple Development" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    TEAM_ID="$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.*Apple Development:.*(\([A-Z0-9]\{10\}\)).*/\1/p' | head -n 1 || true)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    echo "Error: APPLE_TEAM_ID is not set and could not be auto-detected from Keychain." >&2
    echo "Pass APPLE_TEAM_ID=<10-CHAR-TEAM-ID> or run ./scripts/apple-setup-secrets.sh --update-ios-env." >&2
    exit 1
  fi
}

TSNET_DEVICE_LIB="$REPO_ROOT/tsnet-bridge/build/ios-device/libtsnetbridge.a"
TSNET_SIM_LIB="$REPO_ROOT/tsnet-bridge/build/ios-sim/libtsnetbridge.a"
TSNET_STALE=0
if [[ ! -f "$TSNET_DEVICE_LIB" || ! -f "$TSNET_SIM_LIB" ]]; then
  TSNET_STALE=1
elif [[ -n "$(find "$REPO_ROOT/tsnet-bridge" -maxdepth 3 -name '*.go' -newer "$TSNET_DEVICE_LIB" -print -quit 2>/dev/null || true)" ]]; then
  TSNET_STALE=1
fi
if [[ "$TSNET_STALE" -eq 1 ]]; then
  "$REPO_ROOT/scripts/build-tsnet.sh" --ios
fi

cd "$IOS_DIR"
xcodegen generate

# Resolve effective SemVer (`max(latest reachable vX.Y.Z tag, package.json baseline)`) and fresh UTC build number
# (`YYYYMMDDHHmm`, pure 12-digit integer without leading zeros for App Store Connect / TestFlight) into a
# derived-data Info.plist copy without dirtying tracked `app/iosApp/iosApp/Info.plist`.
RESOLVED_IOS_META="$(node "$REPO_ROOT/scripts/resolve-version.mjs" --runtime --json | node -e '
  let raw = "";
  process.stdin.on("data", c => (raw += c));
  process.stdin.on("end", () => {
    const rt = JSON.parse(raw);
    process.stdout.write(`${rt.semver}\t${rt.iosBuildVersion}\t${rt.version}\t${rt.channel}`);
  });
')"
IFS=$'\t' read -r _IOS_VER _IOS_BUILD _IOS_DISPLAY_VER _IOS_CHANNEL <<< "$RESOLVED_IOS_META"
EFFECTIVE_IOS_VERSION="${LEWORK_IOS_VERSION:-$_IOS_VER}"
EFFECTIVE_IOS_BUILD="${LEWORK_IOS_BUILD_VERSION:-$_IOS_BUILD}"
if [[ "$MODE" == "--testflight" ]]; then
  EFFECTIVE_IOS_CHANNEL="${LEWORK_BUILD_CHANNEL:-release}"
else
  EFFECTIVE_IOS_CHANNEL="${LEWORK_BUILD_CHANNEL:-$_IOS_CHANNEL}"
fi
if [[ -n "${LEWORK_IOS_DISPLAY_VERSION:-}" ]]; then
  EFFECTIVE_IOS_DISPLAY_VERSION="$LEWORK_IOS_DISPLAY_VERSION"
elif [[ "$MODE" == "--testflight" || "$EFFECTIVE_IOS_CHANNEL" == "release" || -n "${LEWORK_IOS_VERSION:-}" ]]; then
  EFFECTIVE_IOS_DISPLAY_VERSION="$EFFECTIVE_IOS_VERSION"
else
  EFFECTIVE_IOS_DISPLAY_VERSION="$_IOS_DISPLAY_VER"
fi

mkdir -p "$DERIVED_DATA"
GENERATED_INFO_PLIST="$DERIVED_DATA/Generated-Info.plist"
cp "$IOS_DIR/iosApp/Info.plist" "$GENERATED_INFO_PLIST"
/usr/libexec/PlistBuddy -c "Set :CFBundleShortVersionString $EFFECTIVE_IOS_VERSION" "$GENERATED_INFO_PLIST"
/usr/libexec/PlistBuddy -c "Set :CFBundleVersion $EFFECTIVE_IOS_BUILD" "$GENERATED_INFO_PLIST"
/usr/libexec/PlistBuddy -c "Set :LeworkDisplayVersion $EFFECTIVE_IOS_DISPLAY_VERSION" "$GENERATED_INFO_PLIST" 2>/dev/null || \
  /usr/libexec/PlistBuddy -c "Add :LeworkDisplayVersion string $EFFECTIVE_IOS_DISPLAY_VERSION" "$GENERATED_INFO_PLIST"
/usr/libexec/PlistBuddy -c "Set :LeworkBuildChannel $EFFECTIVE_IOS_CHANNEL" "$GENERATED_INFO_PLIST" 2>/dev/null || \
  /usr/libexec/PlistBuddy -c "Add :LeworkBuildChannel string $EFFECTIVE_IOS_CHANNEL" "$GENERATED_INFO_PLIST"

EFFECTIVE_IOS_APP_STORE_ID="${LEWORK_IOS_APP_STORE_ID:-}"
EFFECTIVE_IOS_TESTFLIGHT_URL="${LEWORK_IOS_TESTFLIGHT_URL:-}"
apply_ios_update_meta() {
  if [[ -n "$EFFECTIVE_IOS_APP_STORE_ID" ]]; then
    plutil -replace LeworkAppleAppId -string "$EFFECTIVE_IOS_APP_STORE_ID" "$GENERATED_INFO_PLIST"
  fi
  if [[ -n "$EFFECTIVE_IOS_TESTFLIGHT_URL" ]]; then
    plutil -replace LeworkTestFlightUrl -string "$EFFECTIVE_IOS_TESTFLIGHT_URL" "$GENERATED_INFO_PLIST"
  fi
}
apply_ios_update_meta

if [[ "$MODE" == "--simulator" ]]; then
  echo "==> Building iosApp v$EFFECTIVE_IOS_VERSION ($EFFECTIVE_IOS_BUILD) for iOS Simulator (arm64)..."
  xcodebuild \
    -project "$IOS_DIR/iosApp.xcodeproj" \
    -scheme iosApp \
    -configuration Debug \
    -sdk iphonesimulator \
    -arch arm64 \
    -derivedDataPath "$DERIVED_DATA" \
    INFOPLIST_FILE="$GENERATED_INFO_PLIST" \
    CODE_SIGNING_ALLOWED=NO \
    build
  APP_BUNDLE="$DERIVED_DATA/Build/Products/Debug-iphonesimulator/iosApp.app"
  echo "==> Simulator app bundle ready: $APP_BUNDLE"
  exit 0
fi

if [[ "$MODE" == "--device-compile" ]]; then
  echo "==> Compiling & linking iosApp v$EFFECTIVE_IOS_VERSION ($EFFECTIVE_IOS_BUILD) for iphoneos (arm64, unsigned link check)..."
  xcodebuild \
    -project "$IOS_DIR/iosApp.xcodeproj" \
    -scheme iosApp \
    -configuration Debug \
    -sdk iphoneos \
    -destination "generic/platform=iOS" \
    -derivedDataPath "$DERIVED_DATA" \
    INFOPLIST_FILE="$GENERATED_INFO_PLIST" \
    ONLY_ACTIVE_ARCH=YES \
    ARCHS=arm64 \
    COMPILER_INDEX_STORE_ENABLE=NO \
    CODE_SIGNING_ALLOWED=NO \
    CODE_SIGNING_REQUIRED=NO \
    CODE_SIGN_IDENTITY="" \
    build
  APP_BUNDLE="$DERIVED_DATA/Build/Products/Debug-iphoneos/iosApp.app"
  echo "==> Device arm64 app bundle compiled & linked: $APP_BUNDLE"
  exit 0
fi

if [[ "$MODE" == "--install" ]]; then
  DEVICE_ID="${1:-${IOS_DEVICE_UDID:-}}"
  if [[ -z "$DEVICE_ID" ]]; then
    DEVICE_ID="$(xcrun devicectl list devices --timeout 8 2>/dev/null | awk '/iPhone/ && (/available/ || /connected/) {for(i=1;i<=NF;i++) if ($i ~ /^[0-9A-F-]{20,}$/) {print $i; exit}}' || true)"
  fi
  if [[ -z "$DEVICE_ID" ]]; then
    DEVICE_ID="$(xcrun xctrace list devices 2>/dev/null | awk '/^== Devices ==/{on=1; next} /^==/{on=0} on && /iPhone/ {if (match($0, /\([0-9A-F-]{20,}\)$/)) {print substr($0, RSTART+1, RLENGTH-2); exit}}' || true)"
  fi
  if [[ -z "$DEVICE_ID" ]]; then
    OFFLINE_HINT="$(xcrun xctrace list devices 2>/dev/null | awk '/^== Devices Offline ==/{on=1; next} /^==/{on=0} on && /iPhone/ {print; exit}' || true)"
    if [[ -n "$OFFLINE_HINT" ]]; then
      echo "Error: Paired iPhone detected offline ($OFFLINE_HINT)." >&2
      echo "Unlock your iPhone on the same Wi-Fi (with Xcode 'Connect via network' enabled once) and re-run." >&2
    else
      echo "Error: No paired physical iPhone detected. Pass <DEVICE_UDID> explicitly." >&2
    fi
    exit 1
  fi

  resolve_team_id 0

  BOOTSTRAP_RELAY="${LEWORK_BOOTSTRAP_RELAY:-}"
  if [[ -z "$BOOTSTRAP_RELAY" && -f "$HOME/.lework/config.json" ]]; then
    BOOTSTRAP_RELAY="$(node -e '
      try {
        const fs = require("node:fs");
        const cfg = JSON.parse(fs.readFileSync(process.env.HOME + "/.lework/config.json", "utf8"));
        const raw = Array.isArray(cfg.relayUrls) && cfg.relayUrls[0] ? String(cfg.relayUrls[0]).trim() : "";
        process.stdout.write(raw.replace(/^https?:\/\//i, "").replace(/\/+$/, ""));
      } catch {}
    ')"
  fi

  IOS_BUILD_CONFIG="${LEWORK_IOS_CONFIGURATION:-Release}"
  echo "==> Building & signing Lework v$EFFECTIVE_IOS_VERSION ($EFFECTIVE_IOS_BUILD, $IOS_BUILD_CONFIG) for physical iPhone ($DEVICE_ID, Team $TEAM_ID, $BUNDLE_ID)..."
  XCODE_ARGS=(
    -project "$IOS_DIR/iosApp.xcodeproj"
    -scheme iosApp
    -configuration "$IOS_BUILD_CONFIG"
    -sdk iphoneos
    -destination "generic/platform=iOS"
    -derivedDataPath "$DERIVED_DATA"
    INFOPLIST_FILE="$GENERATED_INFO_PLIST"
    DEVELOPMENT_TEAM="$TEAM_ID"
    PRODUCT_BUNDLE_IDENTIFIER="$BUNDLE_ID"
    LEWORK_BOOTSTRAP_RELAY="$BOOTSTRAP_RELAY"
  )
  if ! xcodebuild "${XCODE_ARGS[@]}" build; then
    echo "==> Cached provisioning profile unavailable; retrying with -allowProvisioningUpdates..."
    xcodebuild "${XCODE_ARGS[@]}" -allowProvisioningUpdates build
  fi

  APP_BUNDLE="$DERIVED_DATA/Build/Products/${IOS_BUILD_CONFIG}-iphoneos/iosApp.app"
  echo "==> Verifying signature..."
  codesign --verify --deep --strict "$APP_BUNDLE"
  if [[ -f "$APP_BUNDLE/embedded.mobileprovision" ]]; then
    PROFILE_SUMMARY="$(security cms -D -i "$APP_BUNDLE/embedded.mobileprovision" 2>/dev/null | python3 -c '
import plistlib, sys
from datetime import datetime, timezone
try:
    p = plistlib.loads(sys.stdin.buffer.read())
    team_name = p.get("TeamName", "?")
    team_id = (p.get("TeamIdentifier") or ["?"])[0]
    app_id = (p.get("Entitlements") or {}).get("application-identifier", "?")
    exp = p.get("ExpirationDate")
    ttl = p.get("TimeToLive", "?")
    days_left = "?"
    exp_str = "?"
    if isinstance(exp, datetime):
        if exp.tzinfo is None:
            exp = exp.replace(tzinfo=timezone.utc)
        days_left = max(0, int((exp - datetime.now(timezone.utc)).total_seconds() // 86400))
        exp_str = exp.strftime("%Y-%m-%d")
    print(f"Team={team_name} ({team_id}), AppID={app_id}, TTL={ttl}d, Expires={exp_str} ({days_left}d left)")
except Exception:
    pass
' || true)"
    if [[ -n "$PROFILE_SUMMARY" ]]; then
      echo "==> Embedded Provisioning Profile: $PROFILE_SUMMARY"
    fi
  fi

  echo "==> Installing $APP_BUNDLE to device $DEVICE_ID..."
  xcrun devicectl device install app --device "$DEVICE_ID" "$APP_BUNDLE"
  echo "==> Verifying installed app on device..."
  xcrun devicectl device info apps --device "$DEVICE_ID" --bundle-id "$BUNDLE_ID"
  exit 0
fi

if [[ "$MODE" == "--testflight" ]]; then
  EXPORT_ONLY=0
  IOS_BUILD_CONFIG="${LEWORK_IOS_CONFIGURATION:-Release}"
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --export-only) EXPORT_ONLY=1; shift ;;
      --configuration) IOS_BUILD_CONFIG="${2:-Release}"; shift 2 ;;
      *)
        echo "Error: Unknown --testflight option: $1" >&2
        exit 1
        ;;
    esac
  done

  if [[ ! "$EFFECTIVE_IOS_BUILD" =~ ^[0-9]+(\.[0-9]+)*$ ]] || [[ "$EFFECTIVE_IOS_BUILD" =~ (^|\.)0[0-9] ]]; then
    echo "Error: Invalid App Store Connect CFBundleVersion '$EFFECTIVE_IOS_BUILD' (components must be non-negative integers without leading zeros)." >&2
    exit 1
  fi

  resolve_team_id 1

  AUTH_ARGS=()
  API_KEY_PATH="${APPLE_API_KEY_PATH:-}"
  API_KEY_ID="${APPLE_API_KEY_ID:-}"
  API_ISSUER_ID="${APPLE_API_ISSUER_ID:-}"
  API_KEY_COUNT=0
  [[ -n "$API_KEY_PATH" ]] && API_KEY_COUNT=$((API_KEY_COUNT + 1))
  [[ -n "$API_KEY_ID" ]] && API_KEY_COUNT=$((API_KEY_COUNT + 1))
  [[ -n "$API_ISSUER_ID" ]] && API_KEY_COUNT=$((API_KEY_COUNT + 1))
  if [[ "$API_KEY_COUNT" -gt 0 && "$API_KEY_COUNT" -lt 3 ]]; then
    echo "Error: Incomplete App Store Connect API Key configuration (set APPLE_API_KEY_PATH, APPLE_API_KEY_ID, and APPLE_API_ISSUER_ID together)." >&2
    exit 1
  fi
  if [[ "$API_KEY_COUNT" -eq 3 ]]; then
    if [[ ! -f "$API_KEY_PATH" ]]; then
      echo "Error: App Store Connect API Key file not found: $API_KEY_PATH" >&2
      exit 1
    fi
    API_KEY_ABS_PATH="$(python3 -c 'import os, sys; print(os.path.abspath(sys.argv[1]))' "$API_KEY_PATH")"
    AUTH_ARGS=(
      -authenticationKeyPath "$API_KEY_ABS_PATH"
      -authenticationKeyID "$API_KEY_ID"
      -authenticationKeyIssuerID "$API_ISSUER_ID"
    )
  fi

  ARCHIVE_PATH="$DERIVED_DATA/Lework.xcarchive"
  EXPORT_DIR="$DERIVED_DATA/TestFlightExport"
  EXPORT_OPTIONS_PLIST="$DERIVED_DATA/ExportOptions.plist"
  EXPORT_DESTINATION="upload"
  [[ "$EXPORT_ONLY" -eq 1 ]] && EXPORT_DESTINATION="export"
  BOOTSTRAP_RELAY="${LEWORK_BOOTSTRAP_RELAY:-}"

  rm -rf "$ARCHIVE_PATH" "$EXPORT_DIR"
  mkdir -p "$EXPORT_DIR"

  # Best-effort resolution of App Store Connect App ID & active TestFlight Public Link
  # so the iOS app can deep-link directly to its TestFlight app page when not yet on the App Store.
  if [[ "$API_KEY_COUNT" -eq 3 && ( -z "$EFFECTIVE_IOS_APP_STORE_ID" || -z "$EFFECTIVE_IOS_TESTFLIGHT_URL" ) && -f "$REPO_ROOT/scripts/apple-app-meta.mjs" ]]; then
    ASC_META="$(node "$REPO_ROOT/scripts/apple-app-meta.mjs" \
      --bundle-id "$BUNDLE_ID" \
      --api-key "$API_KEY_ABS_PATH" \
      --api-key-id "$API_KEY_ID" \
      --api-issuer "$API_ISSUER_ID" 2>/dev/null | node -e '
        let raw = "";
        process.stdin.on("data", c => (raw += c));
        process.stdin.on("end", () => {
          try {
            const m = JSON.parse(raw);
            process.stdout.write(`${m.appleAppId || ""}|${m.testFlightUrl || ""}`);
          } catch {}
        });
      ' || true)"
    if [[ -n "$ASC_META" && "$ASC_META" != "|" ]]; then
      IFS='|' read -r _ASC_APP_ID _ASC_TF_URL <<< "$ASC_META"
      [[ -z "$EFFECTIVE_IOS_APP_STORE_ID" && -n "${_ASC_APP_ID:-}" ]] && EFFECTIVE_IOS_APP_STORE_ID="$_ASC_APP_ID"
      [[ -z "$EFFECTIVE_IOS_TESTFLIGHT_URL" && -n "${_ASC_TF_URL:-}" ]] && EFFECTIVE_IOS_TESTFLIGHT_URL="$_ASC_TF_URL"
      apply_ios_update_meta
      _TF_LINK_STATE="none"
      [[ -n "$EFFECTIVE_IOS_TESTFLIGHT_URL" ]] && _TF_LINK_STATE="configured"
      echo "==> Resolved App Store Connect update metadata (appleAppId=${EFFECTIVE_IOS_APP_STORE_ID:-none}, testFlightPublicLink=${_TF_LINK_STATE})"
    fi
  fi

  # Prefer deterministic Manual App Store Distribution signing whenever an App Store Connect API Key
  # and a local/CI "Apple Distribution" identity are both available. This reuses the installed
  # distribution certificate + fetches/reuses an IOS_APP_STORE provisioning profile via API without
  # ever minting orphaned "Apple Development" certificates on ephemeral CI runners.
  HAS_LOCAL_DIST_IDENTITY=0
  if [[ -n "${LEWORK_IOS_KEYCHAIN:-}" ]]; then
    if security find-identity -v -p codesigning "$LEWORK_IOS_KEYCHAIN" 2>/dev/null | grep -q 'Apple Distribution:'; then
      HAS_LOCAL_DIST_IDENTITY=1
    fi
  else
    if security find-identity -v -p codesigning 2>/dev/null | grep -q 'Apple Distribution:'; then
      HAS_LOCAL_DIST_IDENTITY=1
    fi
  fi

  USE_MANUAL_DIST_PROFILE=0
  PROFILE_NAME=""
  PROFILE_UUID=""
  if [[ "$API_KEY_COUNT" -eq 3 && "$HAS_LOCAL_DIST_IDENTITY" -eq 1 && -f "$REPO_ROOT/scripts/apple-ensure-profile.mjs" ]]; then
    echo "==> Syncing App Store Distribution provisioning profile via App Store Connect API..."
    PROFILE_ARGS=(
      --bundle-id "$BUNDLE_ID"
      --api-key "$API_KEY_ABS_PATH"
      --api-key-id "$API_KEY_ID"
      --api-issuer "$API_ISSUER_ID"
    )
    if [[ -n "${LEWORK_IOS_KEYCHAIN:-}" ]]; then
      PROFILE_ARGS+=(--keychain "$LEWORK_IOS_KEYCHAIN")
    fi
    PROFILE_META="$(node "$REPO_ROOT/scripts/apple-ensure-profile.mjs" "${PROFILE_ARGS[@]}" | node -e '
        let raw = "";
        process.stdin.on("data", c => (raw += c));
        process.stdin.on("end", () => {
          const p = JSON.parse(raw);
          process.stdout.write(`${p.uuid}\t${p.name}\t${p.created ? "created" : "reused"}`);
        });
      ')"
    IFS=$'\t' read -r PROFILE_UUID PROFILE_NAME PROFILE_ACTION <<< "$PROFILE_META"
    echo "==> Provisioning profile ready ($PROFILE_ACTION): $PROFILE_NAME ($PROFILE_UUID)"
    USE_MANUAL_DIST_PROFILE=1
  fi

  prepare_internal_testflight() {
    [[ "${LEWORK_TESTFLIGHT_INTERNAL_ONLY:-0}" == 1 ]] || return 0
    local app="$ARCHIVE_PATH/Products/Applications/iosApp.app"
    codesign --verify --deep --strict "$app"
    test "$(plutil -extract CFBundleIdentifier raw "$app/Info.plist")" = "$BUNDLE_ID"
    test "$(plutil -extract CFBundleShortVersionString raw "$app/Info.plist")" = "$EFFECTIVE_IOS_VERSION"
    test "$(plutil -extract CFBundleVersion raw "$app/Info.plist")" = "$EFFECTIVE_IOS_BUILD"
    plutil -insert testFlightInternalTestingOnly -bool YES "$EXPORT_OPTIONS_PLIST"
  }

  echo "==> Archiving Lework v$EFFECTIVE_IOS_VERSION (build $EFFECTIVE_IOS_BUILD, $IOS_BUILD_CONFIG) for TestFlight (Team $TEAM_ID, $BUNDLE_ID)..."
  if [[ "$USE_MANUAL_DIST_PROFILE" -eq 1 ]]; then
    xcodebuild \
      -project "$IOS_DIR/iosApp.xcodeproj" \
      -scheme iosApp \
      -configuration "$IOS_BUILD_CONFIG" \
      -sdk iphoneos \
      -destination "generic/platform=iOS" \
      -derivedDataPath "$DERIVED_DATA" \
      -archivePath "$ARCHIVE_PATH" \
      INFOPLIST_FILE="$GENERATED_INFO_PLIST" \
      DEVELOPMENT_TEAM="$TEAM_ID" \
      PRODUCT_BUNDLE_IDENTIFIER="$BUNDLE_ID" \
      LEWORK_BOOTSTRAP_RELAY="$BOOTSTRAP_RELAY" \
      CODE_SIGN_STYLE=Manual \
      CODE_SIGN_IDENTITY="Apple Distribution" \
      PROVISIONING_PROFILE_SPECIFIER="$PROFILE_NAME" \
      archive

    cat > "$EXPORT_OPTIONS_PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>destination</key>
	<string>${EXPORT_DESTINATION}</string>
	<key>manageAppVersionAndBuildNumber</key>
	<false/>
	<key>method</key>
	<string>app-store-connect</string>
	<key>provisioningProfiles</key>
	<dict>
		<key>${BUNDLE_ID}</key>
		<string>${PROFILE_NAME}</string>
	</dict>
	<key>signingCertificate</key>
	<string>Apple Distribution</string>
	<key>signingStyle</key>
	<string>manual</string>
	<key>stripSwiftSymbols</key>
	<true/>
	<key>teamID</key>
	<string>${TEAM_ID}</string>
	<key>uploadSymbols</key>
	<true/>
</dict>
</plist>
EOF

    prepare_internal_testflight
    if [[ "$EXPORT_ONLY" -eq 1 ]]; then
      echo "==> Exporting signed App Store / TestFlight IPA..."
    else
      echo "==> Uploading Lework v$EFFECTIVE_IOS_VERSION (build $EFFECTIVE_IOS_BUILD) to App Store Connect / TestFlight..."
    fi
    xcodebuild \
      -exportArchive \
      -archivePath "$ARCHIVE_PATH" \
      -exportPath "$EXPORT_DIR" \
      -exportOptionsPlist "$EXPORT_OPTIONS_PLIST" \
      ${AUTH_ARGS[@]+"${AUTH_ARGS[@]}"}
  else
    xcodebuild \
      -project "$IOS_DIR/iosApp.xcodeproj" \
      -scheme iosApp \
      -configuration "$IOS_BUILD_CONFIG" \
      -sdk iphoneos \
      -destination "generic/platform=iOS" \
      -derivedDataPath "$DERIVED_DATA" \
      -archivePath "$ARCHIVE_PATH" \
      INFOPLIST_FILE="$GENERATED_INFO_PLIST" \
      DEVELOPMENT_TEAM="$TEAM_ID" \
      PRODUCT_BUNDLE_IDENTIFIER="$BUNDLE_ID" \
      LEWORK_BOOTSTRAP_RELAY="$BOOTSTRAP_RELAY" \
      -allowProvisioningUpdates \
      ${AUTH_ARGS[@]+"${AUTH_ARGS[@]}"} \
      archive

    cat > "$EXPORT_OPTIONS_PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>destination</key>
	<string>${EXPORT_DESTINATION}</string>
	<key>manageAppVersionAndBuildNumber</key>
	<false/>
	<key>method</key>
	<string>app-store-connect</string>
	<key>signingStyle</key>
	<string>automatic</string>
	<key>stripSwiftSymbols</key>
	<true/>
	<key>teamID</key>
	<string>${TEAM_ID}</string>
	<key>uploadSymbols</key>
	<true/>
</dict>
</plist>
EOF

    prepare_internal_testflight
    if [[ "$EXPORT_ONLY" -eq 1 ]]; then
      echo "==> Exporting signed App Store / TestFlight IPA..."
    else
      echo "==> Signing & uploading Lework v$EFFECTIVE_IOS_VERSION (build $EFFECTIVE_IOS_BUILD) to App Store Connect / TestFlight..."
    fi
    xcodebuild \
      -exportArchive \
      -archivePath "$ARCHIVE_PATH" \
      -exportPath "$EXPORT_DIR" \
      -exportOptionsPlist "$EXPORT_OPTIONS_PLIST" \
      -allowProvisioningUpdates \
      ${AUTH_ARGS[@]+"${AUTH_ARGS[@]}"}
  fi

  if [[ "$EXPORT_ONLY" -eq 1 ]]; then
    echo "==> Exported IPA artifacts:"
    ls -lh "$EXPORT_DIR"
  else
    echo "==> Uploaded Lework v$EFFECTIVE_IOS_VERSION (build $EFFECTIVE_IOS_BUILD, bundle $BUNDLE_ID) to App Store Connect / TestFlight!"
  fi
  exit 0
fi
