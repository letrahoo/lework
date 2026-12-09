#!/usr/bin/env bash
# Incrementally build the local Lework macOS Desktop app and install it into /Applications/Lework.app.
# Preserves all user settings, paired hosts, TLS pins, and tokens stored under ~/.lework/.
#
# Usage:
#   ./scripts/desktop-install.sh                      # Build, auto-sign, install to /Applications/Lework.app, and relaunch
#   ./scripts/desktop-install.sh --no-launch          # Build, auto-sign, and install without launching
#   ./scripts/desktop-install.sh --no-sign            # Skip local Apple Developer / Developer ID signing
#   ./scripts/desktop-install.sh --sign-identity "..." # Sign with a specific Keychain identity
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="$REPO_ROOT/app"
BUILT_APP="$APP_DIR/desktopApp/build/compose/binaries/main/app/Lework.app"
TARGET_APP="/Applications/Lework.app"
LAUNCH=1
DO_SIGN=1
REQUIRE_SIGNING=0
SIGN_IDENTITY="${APPLE_DEVELOPER_ID_APPLICATION:-${LEWORK_MACOS_SIGN_IDENTITY:-}}"
EXPLICIT_VERSION="${LEWORK_VERSION:-}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-launch) LAUNCH=0; shift ;;
    --no-sign) DO_SIGN=0; shift ;;
    --require-signing) REQUIRE_SIGNING=1; shift ;;
    --sign-identity)
      SIGN_IDENTITY="${2:-}"
      shift 2
      ;;
    --version)
      EXPLICIT_VERSION="${2:-}"
      shift 2
      ;;
    -h|--help)
      echo "Usage: $0 [--no-launch] [--no-sign] [--require-signing] [--sign-identity <id>] [--version X.Y.Z]"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

BUILD_CHANNEL="${LEWORK_BUILD_CHANNEL:-local}"
if [[ -z "$EXPLICIT_VERSION" ]]; then
  RESOLVED_RT="$(node "$REPO_ROOT/scripts/resolve-version.mjs" --runtime --json 2>/dev/null | node -e '
    let raw = "";
    process.stdin.on("data", c => (raw += c));
    process.stdin.on("end", () => {
      try {
        const rt = JSON.parse(raw);
        if (rt && rt.version) process.stdout.write(`${rt.version}\t${rt.channel || "local"}`);
      } catch {}
    });
  ' 2>/dev/null || true)"
  if [[ -n "$RESOLVED_RT" ]]; then
    EXPLICIT_VERSION="${RESOLVED_RT%%$'\t'*}"
    if [[ -z "${LEWORK_BUILD_CHANNEL:-}" ]]; then
      BUILD_CHANNEL="${RESOLVED_RT#*$'\t'}"
    fi
  else
    LATEST_TAG="$(git -C "$REPO_ROOT" tag --merged HEAD --list 'v[0-9]*.[0-9]*.[0-9]*' --sort=-v:refname 2>/dev/null | head -n 1 || true)"
    if [[ -n "$LATEST_TAG" ]]; then
      EXPLICIT_VERSION="${LATEST_TAG#v}"
    fi
  fi
fi

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$HOME/.local/bin:$PATH"

if command -v go >/dev/null 2>&1 || [[ -x /opt/homebrew/bin/go ]] || [[ -x /usr/local/go/bin/go ]]; then
  echo "==> Ensuring embedded macOS lework-tsnet binary is up to date..."
  "$REPO_ROOT/scripts/build-tsnet.sh" --host
elif [[ -x "$REPO_ROOT/tsnet-bridge/bin/lework-tsnet" ]]; then
  echo "==> Go toolchain not found; reusing existing tsnet-bridge/bin/lework-tsnet"
else
  echo "Error: Go toolchain not found and tsnet-bridge/bin/lework-tsnet is missing." >&2
  echo "Install Go or run ./scripts/build-tsnet.sh --host first so Desktop Tailscale tsnet works." >&2
  exit 1
fi

GRADLE_VERSION_ARGS=("-PleworkBuildChannel=$BUILD_CHANNEL")
if [[ -n "$EXPLICIT_VERSION" ]]; then
  GRADLE_VERSION_ARGS+=("-PleworkVersion=$EXPLICIT_VERSION")
fi

echo "==> Building Lework macOS Desktop app (incremental, version=${EXPLICIT_VERSION:-auto})..."
"$APP_DIR/gradlew" -p "$APP_DIR" :desktopApp:createDistributable "${GRADLE_VERSION_ARGS[@]}"

if [[ ! -d "$BUILT_APP" ]]; then
  echo "Error: Built app bundle not found at $BUILT_APP" >&2
  exit 1
fi
if [[ ! -x "$BUILT_APP/Contents/app/resources/lework-tsnet" ]]; then
  echo "Error: Embedded lework-tsnet binary missing or not executable inside $BUILT_APP/Contents/app/resources/" >&2
  exit 1
fi

if [[ "$DO_SIGN" -eq 1 && -x "$REPO_ROOT/scripts/macos-sign-and-notarize.sh" ]]; then
  SIGN_ARGS=(--app "$BUILT_APP" --allow-dev-identity)
  if [[ -n "$SIGN_IDENTITY" ]]; then
    SIGN_ARGS+=(--identity "$SIGN_IDENTITY")
  fi
  if [[ "$REQUIRE_SIGNING" -eq 1 ]]; then
    SIGN_ARGS+=(--require-signing)
  fi
  "$REPO_ROOT/scripts/macos-sign-and-notarize.sh" "${SIGN_ARGS[@]}"
fi

echo "==> Stopping any running Lework Desktop instance..."
osascript -e 'tell application "Lework" to quit' >/dev/null 2>&1 || true
for _ in 1 2 3 4 5 6 7 8 9 10; do
  if ! pgrep -f "Lework.app/Contents/MacOS/Lework" >/dev/null 2>&1; then
    break
  fi
  sleep 0.3
done
if pgrep -f "Lework.app/Contents/MacOS/Lework" >/dev/null 2>&1; then
  pkill -f "Lework.app/Contents/MacOS/[L]ework" >/dev/null 2>&1 || true
  sleep 0.5
fi

echo "==> Installing to $TARGET_APP..."
mkdir -p "$TARGET_APP"
rsync -a --delete "$BUILT_APP/" "$TARGET_APP/"
xattr -dr com.apple.quarantine "$TARGET_APP" >/dev/null 2>&1 || true
touch "$TARGET_APP"

APP_VER="$(sed -n 's/.*-Dlework\.app\.version=//p' "$TARGET_APP/Contents/app/Lework.cfg" 2>/dev/null | head -n 1 || true)"
SIGN_AUTH="$(codesign -dvv "$TARGET_APP" 2>&1 | sed -n 's/^Authority=//p' | head -n 1 || true)"
SIGN_TEAM="$(codesign -dvv "$TARGET_APP" 2>&1 | sed -n 's/^TeamIdentifier=//p' | head -n 1 || true)"
echo "==> Installed $TARGET_APP (version: ${APP_VER:-unknown}, sign: ${SIGN_AUTH:-ad-hoc}, team: ${SIGN_TEAM:-none})"

if [[ "$LAUNCH" -eq 1 ]]; then
  echo "==> Launching $TARGET_APP..."
  open "$TARGET_APP"
fi
