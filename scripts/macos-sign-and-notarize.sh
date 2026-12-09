#!/usr/bin/env bash
# Sign a Lework macOS `.app` bundle (inside-out, including JAR-embedded Mach-O libraries and the
# bundled `lework-tsnet` helper), optionally create & sign a `.dmg`, and submit/staple Apple
# Notarization via `xcrun notarytool`.
#
# Usage:
#   ./scripts/macos-sign-and-notarize.sh --status
#   ./scripts/macos-sign-and-notarize.sh --app /path/to/Lework.app [--allow-dev-identity]
#   ./scripts/macos-sign-and-notarize.sh --app /path/to/Lework.app --create-dmg /path/to/Lework.dmg \
#     [--notarize] [--require-signing] [--identity "..."] [--keychain /path/to.keychain-db]
#
# Notarization authentication (auto-detected when --notarize is passed):
#   1. Keychain profile:  --keychain-profile <name>  (or NOTARYTOOL_KEYCHAIN_PROFILE)
#   2. App Store Connect API Key (recommended for CI):
#        APPLE_API_KEY_PATH + APPLE_API_KEY_ID + APPLE_API_ISSUER_ID
#   3. Apple ID + App-Specific Password:
#        APPLE_ID + APPLE_APP_PASSWORD + APPLE_TEAM_ID
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENTITLEMENTS_FILE="$REPO_ROOT/app/desktopApp/entitlements.plist"

MODE="sign"
APP_PATH=""
DMG_PATH=""
CREATE_DMG_PATH=""
DMG_VOLUME_NAME=""
SIGN_IDENTITY="${APPLE_DEVELOPER_ID_APPLICATION:-${LEWORK_MACOS_SIGN_IDENTITY:-}}"
KEYCHAIN_PATH="${LEWORK_MACOS_KEYCHAIN:-}"
ALLOW_DEV_IDENTITY=0
REQUIRE_SIGNING=0
DO_NOTARIZE=0
KEYCHAIN_PROFILE="${NOTARYTOOL_KEYCHAIN_PROFILE:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --status) MODE="status"; shift ;;
    --app) APP_PATH="${2:-}"; shift 2 ;;
    --dmg) DMG_PATH="${2:-}"; shift 2 ;;
    --create-dmg) CREATE_DMG_PATH="${2:-}"; shift 2 ;;
    --volume-name) DMG_VOLUME_NAME="${2:-}"; shift 2 ;;
    --identity) SIGN_IDENTITY="${2:-}"; shift 2 ;;
    --keychain) KEYCHAIN_PATH="${2:-}"; shift 2 ;;
    --entitlements) ENTITLEMENTS_FILE="${2:-}"; shift 2 ;;
    --allow-dev-identity) ALLOW_DEV_IDENTITY=1; shift ;;
    --require-signing) REQUIRE_SIGNING=1; shift ;;
    --notarize) DO_NOTARIZE=1; shift ;;
    --keychain-profile) KEYCHAIN_PROFILE="${2:-}"; shift 2 ;;
    -h|--help)
      sed -n '2,21p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

list_identities() {
  if [[ -n "$KEYCHAIN_PATH" ]]; then
    security find-identity -v -p codesigning "$KEYCHAIN_PATH" 2>/dev/null || true
  else
    security find-identity -v -p codesigning 2>/dev/null || true
  fi
}

detect_signing_identity() {
  local raw="$1"
  local dev_id
  dev_id="$(printf '%s\n' "$raw" | sed -n 's/.*"\(Developer ID Application:[^"]*\)".*/\1/p' | head -n 1 || true)"
  if [[ -n "$dev_id" ]]; then
    printf '%s' "$dev_id"
    return 0
  fi
  if [[ "$ALLOW_DEV_IDENTITY" -eq 1 ]]; then
    local apple_dev
    apple_dev="$(printf '%s\n' "$raw" | sed -n 's/.*"\(Apple Development:[^"]*\)".*/\1/p' | head -n 1 || true)"
    if [[ -n "$apple_dev" ]]; then
      printf '%s' "$apple_dev"
      return 0
    fi
  fi
  return 1
}

if [[ "$MODE" == "status" ]]; then
  echo "==> Code Signing Identities (Keychain):"
  list_identities
  echo ""
  if [[ -d "/Applications/Lework.app" ]]; then
    echo "==> Installed /Applications/Lework.app signature:"
    codesign -dvv "/Applications/Lework.app" 2>&1 | grep -E '^(Executable|Identifier|Authority|TeamIdentifier|Signature|Timestamp|Runtime Version)=' || true
  else
    echo "==> /Applications/Lework.app not installed"
  fi
  exit 0
fi

if [[ "$(uname -s)" != "Darwin" ]]; then
  echo "Error: macOS code signing requires Darwin." >&2
  exit 1
fi

if [[ -z "$SIGN_IDENTITY" ]]; then
  IDENTITIES_RAW="$(list_identities)"
  SIGN_IDENTITY="$(detect_signing_identity "$IDENTITIES_RAW" || true)"
fi

if [[ -z "$SIGN_IDENTITY" ]]; then
  if [[ "$REQUIRE_SIGNING" -eq 1 ]]; then
    echo "Error: No valid macOS signing identity found in Keychain." >&2
    echo "Install a 'Developer ID Application' certificate in Xcode -> Settings -> Accounts -> Manage Certificates." >&2
    exit 1
  fi
  echo "==> Skipping macOS signing: no matching Developer ID / Apple Development identity in Keychain."
  exit 0
fi

IS_DEVELOPER_ID=0
if [[ "$SIGN_IDENTITY" == Developer\ ID\ Application:* ]]; then
  IS_DEVELOPER_ID=1
elif list_identities | grep -F "$SIGN_IDENTITY" | grep -q 'Developer ID Application:'; then
  IS_DEVELOPER_ID=1
fi

CODESIGN_BASE_ARGS=(--force --sign "$SIGN_IDENTITY")
if [[ -n "$KEYCHAIN_PATH" ]]; then
  CODESIGN_BASE_ARGS+=(--keychain "$KEYCHAIN_PATH")
fi
if [[ "$IS_DEVELOPER_ID" -eq 1 ]]; then
  CODESIGN_BASE_ARGS+=(--timestamp --options runtime)
else
  # Apple Development certs do not require external TSA network access for local dev builds.
  CODESIGN_BASE_ARGS+=(--options runtime)
fi

sign_macho_file() {
  local target="$1"
  local with_entitlements="${2:-0}"
  local args=("${CODESIGN_BASE_ARGS[@]}")
  if [[ "$with_entitlements" -eq 1 && -f "$ENTITLEMENTS_FILE" ]]; then
    args+=(--entitlements "$ENTITLEMENTS_FILE")
  fi
  codesign "${args[@]}" "$target"
}

is_macho_file() {
  local target="$1"
  [[ -f "$target" && ! -L "$target" ]] || return 1
  local desc
  desc="$(file -b "$target" 2>/dev/null || true)"
  [[ "$desc" == *"Mach-O"* ]]
}

sign_jar_embedded_natives() {
  local app_dir="$1"
  local jars_dir="$app_dir/Contents/app"
  [[ -d "$jars_dir" ]] || return 0

  local jar_file
  while IFS= read -r -d '' jar_file; do
    local native_entries
    native_entries="$(python3 - "$jar_file" <<'PY'
import sys, zipfile
path = sys.argv[1]
with zipfile.ZipFile(path, 'r') as zf:
    for name in zf.namelist():
        if name.endswith(('.dylib', '.jnilib', '.so')):
            print(name)
PY
)"
    [[ -n "$native_entries" ]] || continue

    local tmp_dir
    tmp_dir="$(mktemp -d)"
    echo "    Signing native binaries inside $(basename "$jar_file")..."
    while IFS= read -r entry; do
      [[ -n "$entry" ]] || continue
      python3 - "$jar_file" "$entry" "$tmp_dir" <<'PY'
import os, sys, zipfile
jar_path, entry_name, out_dir = sys.argv[1], sys.argv[2], sys.argv[3]
dest = os.path.join(out_dir, entry_name)
os.makedirs(os.path.dirname(dest), exist_ok=True)
with zipfile.ZipFile(jar_path, 'r') as zf:
    with open(dest, 'wb') as f:
        f.write(zf.read(entry_name))
PY
      local extracted="$tmp_dir/$entry"
      if is_macho_file "$extracted"; then
        sign_macho_file "$extracted" 0
      fi
    done <<< "$native_entries"

    # Rewrite only the signed entries back into the JAR while preserving all other entries & metadata.
    python3 - "$jar_file" "$tmp_dir" "$native_entries" <<'PY'
import os, sys, zipfile
jar_path, tmp_dir, raw_entries = sys.argv[1], sys.argv[2], sys.argv[3]
targets = {line.strip() for line in raw_entries.splitlines() if line.strip()}
tmp_jar = jar_path + '.signed.tmp'
with zipfile.ZipFile(jar_path, 'r') as zin, zipfile.ZipFile(tmp_jar, 'w') as zout:
    for item in zin.infolist():
        if item.filename in targets:
            new_info = zipfile.ZipInfo(item.filename, date_time=item.date_time)
            new_info.compress_type = item.compress_type
            new_info.external_attr = item.external_attr
            with open(os.path.join(tmp_dir, item.filename), 'rb') as f:
                zout.writestr(new_info, f.read())
        else:
            zout.writestr(item, zin.read(item.filename))
os.replace(tmp_jar, jar_path)
PY
    rm -rf "$tmp_dir"
  done < <(find "$jars_dir" -maxdepth 2 -type f -name '*.jar' -print0)
}

if [[ -n "$APP_PATH" ]]; then
  if [[ ! -d "$APP_PATH" ]]; then
    echo "Error: App bundle not found at $APP_PATH" >&2
    exit 1
  fi

  echo "==> Signing macOS app bundle: $APP_PATH"
  echo "    Identity     : $SIGN_IDENTITY"
  echo "    Entitlements : $ENTITLEMENTS_FILE"

  # Remove any stale quarantine / Finder metadata that breaks strict code signing seals.
  xattr -cr "$APP_PATH" >/dev/null 2>&1 || true

  # 1. Sign Mach-O libraries embedded inside Compose/Skiko/app JARs (required by Apple Notarization).
  sign_jar_embedded_natives "$APP_PATH"

  # 2. Sign all nested Mach-O files (JDK runtime dylibs/helpers, Skiko dylibs, bundled lework-tsnet).
  MAIN_EXEC="$APP_PATH/Contents/MacOS/$(/usr/libexec/PlistBuddy -c 'Print :CFBundleExecutable' "$APP_PATH/Contents/Info.plist" 2>/dev/null || basename "$APP_PATH" .app)"
  while IFS= read -r -d '' file_path; do
    if [[ "$file_path" == "$MAIN_EXEC" ]]; then
      continue
    fi
    if is_macho_file "$file_path"; then
      case "$file_path" in
        */jspawnhelper|*/Contents/runtime/Contents/Home/bin/*)
          sign_macho_file "$file_path" 1
          ;;
        *)
          sign_macho_file "$file_path" 0
          ;;
      esac
    fi
  done < <(find "$APP_PATH/Contents" -type f -print0)

  # 3. Sign embedded JVM runtime bundle if present.
  if [[ -d "$APP_PATH/Contents/runtime" ]]; then
    sign_macho_file "$APP_PATH/Contents/runtime" 1
  fi

  # 4. Sign the outer .app bundle with Hardened Runtime entitlements.
  sign_macho_file "$APP_PATH" 1

  echo "==> Verifying macOS app signature..."
  codesign --verify --deep --strict --verbose=2 "$APP_PATH"
  codesign -dvv "$APP_PATH" 2>&1 | grep -E '^(Identifier|Authority|TeamIdentifier|Timestamp|Runtime Version)=' || true
fi

if [[ -n "$CREATE_DMG_PATH" ]]; then
  if [[ -z "$APP_PATH" || ! -d "$APP_PATH" ]]; then
    echo "Error: --create-dmg requires --app <path/to/App.app>" >&2
    exit 1
  fi
  APP_BASENAME="$(basename "$APP_PATH")"
  VOL_NAME="${DMG_VOLUME_NAME:-${APP_BASENAME%.app}}"
  DMG_STAGE="$(mktemp -d)"
  trap 'rm -rf "$DMG_STAGE"' EXIT

  mkdir -p "$(dirname "$CREATE_DMG_PATH")"
  rm -f "$CREATE_DMG_PATH"
  ditto "$APP_PATH" "$DMG_STAGE/$APP_BASENAME"
  ln -s /Applications "$DMG_STAGE/Applications"

  echo "==> Creating DMG $CREATE_DMG_PATH (volume: $VOL_NAME)..."
  hdiutil create \
    -volname "$VOL_NAME" \
    -srcfolder "$DMG_STAGE" \
    -ov \
    -format UDZO \
    "$CREATE_DMG_PATH" >/dev/null
  DMG_PATH="$CREATE_DMG_PATH"
fi

if [[ -n "$DMG_PATH" ]]; then
  if [[ ! -f "$DMG_PATH" ]]; then
    echo "Error: DMG not found at $DMG_PATH" >&2
    exit 1
  fi
  echo "==> Signing DMG: $DMG_PATH"
  DMG_SIGN_ARGS=(--force --sign "$SIGN_IDENTITY")
  if [[ -n "$KEYCHAIN_PATH" ]]; then
    DMG_SIGN_ARGS+=(--keychain "$KEYCHAIN_PATH")
  fi
  if [[ "$IS_DEVELOPER_ID" -eq 1 ]]; then
    DMG_SIGN_ARGS+=(--timestamp)
  fi
  codesign "${DMG_SIGN_ARGS[@]}" "$DMG_PATH"
  codesign --verify --verbose=2 "$DMG_PATH"
fi

if [[ "$DO_NOTARIZE" -eq 1 ]]; then
  TARGET_TO_NOTARIZE="${DMG_PATH:-$APP_PATH}"
  if [[ -z "$TARGET_TO_NOTARIZE" ]]; then
    echo "Error: --notarize requires --dmg, --create-dmg, or --app" >&2
    exit 1
  fi
  if [[ "$IS_DEVELOPER_ID" -ne 1 ]]; then
    echo "Error: Apple Notarization requires a 'Developer ID Application' signing identity (got: $SIGN_IDENTITY)." >&2
    exit 1
  fi

  NOTARY_AUTH_ARGS=()
  if [[ -n "$KEYCHAIN_PROFILE" ]]; then
    NOTARY_AUTH_ARGS+=(--keychain-profile "$KEYCHAIN_PROFILE")
  elif [[ -n "${APPLE_API_KEY_PATH:-}" && -n "${APPLE_API_KEY_ID:-}" && -n "${APPLE_API_ISSUER_ID:-}" ]]; then
    NOTARY_AUTH_ARGS+=(--key "$APPLE_API_KEY_PATH" --key-id "$APPLE_API_KEY_ID" --issuer "$APPLE_API_ISSUER_ID")
  elif [[ -n "${APPLE_ID:-}" && -n "${APPLE_APP_PASSWORD:-}" && -n "${APPLE_TEAM_ID:-}" ]]; then
    NOTARY_AUTH_ARGS+=(--apple-id "$APPLE_ID" --password "$APPLE_APP_PASSWORD" --team-id "$APPLE_TEAM_ID")
  else
    echo "Error: --notarize specified but no notarytool credentials provided." >&2
    echo "Provide NOTARYTOOL_KEYCHAIN_PROFILE, or APPLE_API_KEY_PATH/ID/ISSUER_ID, or APPLE_ID/APPLE_APP_PASSWORD/APPLE_TEAM_ID." >&2
    exit 1
  fi

  SUBMIT_PATH="$TARGET_TO_NOTARIZE"
  TMP_NOTARY_ZIP=""
  if [[ -d "$TARGET_TO_NOTARIZE" ]]; then
    TMP_NOTARY_ZIP="$(mktemp -t lework-notarize).zip"
    ditto -c -k --keepParent "$TARGET_TO_NOTARIZE" "$TMP_NOTARY_ZIP"
    SUBMIT_PATH="$TMP_NOTARY_ZIP"
  fi

  echo "==> Submitting $(basename "$SUBMIT_PATH") to Apple Notary Service..."
  xcrun notarytool submit "$SUBMIT_PATH" "${NOTARY_AUTH_ARGS[@]}" --wait

  if [[ -n "$TMP_NOTARY_ZIP" ]]; then
    rm -f "$TMP_NOTARY_ZIP"
  fi

  echo "==> Stapling notarization ticket to $TARGET_TO_NOTARIZE..."
  xcrun stapler staple "$TARGET_TO_NOTARIZE"
  xcrun stapler validate "$TARGET_TO_NOTARIZE"

  if [[ "$TARGET_TO_NOTARIZE" == *.dmg ]]; then
    spctl -a -vv -t open --context context:primary-signature "$TARGET_TO_NOTARIZE"
  else
    spctl -a -vv -t exec "$TARGET_TO_NOTARIZE"
  fi
fi
