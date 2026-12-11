#!/usr/bin/env bash
# Run an isolated local Dev/Beta Lework Hub (`127.0.0.1:64451`) + Desktop Preview Client alongside
# your daily Production Lework Hub (`:64450`) and `/Applications/Lework.app` without interfering with
# `~/.lework`, Bonjour discovery, Tailscale mesh, or the Production `Cmd+Shift+E` global hotkey.
#
# Usage:
#   ./scripts/dev-preview.sh                         # Start isolated Dev Hub + Dev Desktop Client
#   ./scripts/dev-preview.sh --hub-only              # Start only the isolated Dev Hub in foreground
#   ./scripts/dev-preview.sh --client-only           # Start only the isolated Dev Desktop Client
#   ./scripts/dev-preview.sh --package-app [--no-launch] [--no-sign]
#                                                    # Build standalone /Applications/Lework Dev.app
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_DIR="$REPO_ROOT/app"

MODE="both"
LAUNCH_APP=1
DO_SIGN=1
DEV_PORT="${LEWORK_DEV_PORT:-64451}"
DEV_HOME="${LEWORK_DEV_HOME:-$HOME/.lework-dev}"
DEV_DESKTOP_HOME="${LEWORK_DEV_DESKTOP_HOME:-$DEV_HOME/desktop}"
DEV_WORKTREES_DIR="${LEWORK_DEV_WORKTREES_DIR:-$HOME/.lework-dev-worktrees}"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --hub-only) MODE="hub"; shift ;;
    --client-only) MODE="client"; shift ;;
    --package-app) MODE="package"; shift ;;
    --no-launch) LAUNCH_APP=0; shift ;;
    --no-sign) DO_SIGN=0; shift ;;
    --port) DEV_PORT="${2:-64451}"; shift 2 ;;
    -h|--help)
      sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export PATH="$JAVA_HOME/bin:/opt/homebrew/bin:$HOME/.local/bin:$PATH"

export LEWORK_HOME="$DEV_HOME"
export LEWORK_DESKTOP_HOME="$DEV_DESKTOP_HOME"
export LEWORK_WORKTREES_DIR="$DEV_WORKTREES_DIR"
export LEWORK_DESKTOP_DEV=1
export LEWORK_ENV=dev
export LEWORK_DEV_PORT="$DEV_PORT"
export LEWORK_DEV_HUB_URL="https://127.0.0.1:$DEV_PORT"
export LEWORK_BUILD_CHANNEL=dev

ensure_dev_hub_config() {
  mkdir -p "$DEV_HOME" "$DEV_DESKTOP_HOME" "$DEV_WORKTREES_DIR"
  chmod 700 "$DEV_HOME" "$DEV_DESKTOP_HOME" || true

  local cfg_path="$DEV_HOME/config.json"
  node -e '
    const fs = require("node:fs");
    const cfgPath = process.argv[1];
    const port = Number(process.argv[2]);
    let cfg = {};
    try {
      cfg = JSON.parse(fs.readFileSync(cfgPath, "utf8"));
    } catch {}
    if (!cfg.name || !String(cfg.name).includes("[DEV]")) {
      cfg.name = `${cfg.name || "Local Mac"} [DEV]`.trim();
    }
    cfg.host = "127.0.0.1";
    cfg.port = port;
    cfg.tsnetEnabled = false;
    fs.writeFileSync(cfgPath, JSON.stringify(cfg, null, 2) + "\n", { mode: 0o600 });
    fs.chmodSync(cfgPath, 0o600);
  ' "$cfg_path" "$DEV_PORT"
}

wait_for_dev_hub() {
  local attempts=40
  local i
  for ((i = 1; i <= attempts; i++)); do
    if curl -skf --max-time 1 "https://127.0.0.1:$DEV_PORT/health" >/dev/null 2>&1; then
      return 0
    fi
    sleep 0.25
  done
  return 1
}

if [[ "$MODE" == "package" ]]; then
  ensure_dev_hub_config
  TARGET_APP="/Applications/Lework Dev.app"
  BUILT_APP="$APP_DIR/desktopApp/build/compose/binaries/main/app/Lework Dev.app"

  if command -v go >/dev/null 2>&1 || [[ -x /opt/homebrew/bin/go ]] || [[ -x /usr/local/go/bin/go ]]; then
    "$REPO_ROOT/scripts/build-tsnet.sh" --host
  fi

  echo "==> Building standalone macOS Dev Preview app ($TARGET_APP, bundleID=com.letra.lework.desktop.dev)..."
  "$APP_DIR/gradlew" -p "$APP_DIR" :desktopApp:createDistributable \
    -PleworkDesktopVariant=dev \
    -PleworkBuildChannel=dev

  if [[ ! -d "$BUILT_APP" ]]; then
    echo "Error: Built Dev app bundle not found at $BUILT_APP" >&2
    exit 1
  fi

  if [[ "$DO_SIGN" -eq 1 && -x "$REPO_ROOT/scripts/macos-sign-and-notarize.sh" ]]; then
    "$REPO_ROOT/scripts/macos-sign-and-notarize.sh" --app "$BUILT_APP" --allow-dev-identity
  fi

  echo "==> Stopping any running Lework Dev instance..."
  osascript -e 'tell application "Lework Dev" to quit' >/dev/null 2>&1 || true
  pkill -f "Lework Dev.app/Contents/MacOS/[L]ework Dev" >/dev/null 2>&1 || true
  sleep 0.4

  echo "==> Installing to $TARGET_APP (Production /Applications/Lework.app is untouched)..."
  mkdir -p "$TARGET_APP"
  rsync -a --delete "$BUILT_APP/" "$TARGET_APP/"
  xattr -dr com.apple.quarantine "$TARGET_APP" >/dev/null 2>&1 || true
  touch "$TARGET_APP"
  echo "==> Installed $TARGET_APP"
  echo "    Start its isolated Dev Hub with: ./scripts/dev-preview.sh --hub-only"

  if [[ "$LAUNCH_APP" -eq 1 ]]; then
    open "$TARGET_APP"
  fi
  exit 0
fi

ensure_dev_hub_config

if [[ "$MODE" == "hub" ]]; then
  echo "==> Starting isolated Dev Hub on https://127.0.0.1:$DEV_PORT (LEWORK_HOME=$DEV_HOME)..."
  echo "    Production ~/.lework (:64450), Bonjour mDNS, and Tailscale tsnet are untouched."
  exec node "$REPO_ROOT/hub/bin/hub.js" serve --port "$DEV_PORT"
fi

if [[ "$MODE" == "client" ]]; then
  echo "==> Launching isolated Dev Desktop Client (LEWORK_DESKTOP_HOME=$DEV_DESKTOP_HOME -> https://127.0.0.1:$DEV_PORT)..."
  exec "$APP_DIR/gradlew" -p "$APP_DIR" :desktopApp:run \
    -PleworkDesktopVariant=dev \
    -PleworkBuildChannel=dev
fi

HUB_PID=""
cleanup() {
  if [[ -n "$HUB_PID" ]] && kill -0 "$HUB_PID" >/dev/null 2>&1; then
    echo ""
    echo "==> Stopping isolated Dev Hub (pid=$HUB_PID)..."
    kill "$HUB_PID" >/dev/null 2>&1 || true
    wait "$HUB_PID" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT INT TERM

if wait_for_dev_hub; then
  echo "==> Reusing already-running Dev Hub on https://127.0.0.1:$DEV_PORT"
else
  DEV_HUB_LOG="$DEV_HOME/dev-hub.log"
  echo "==> Starting isolated Dev Hub on https://127.0.0.1:$DEV_PORT (log: $DEV_HUB_LOG)..."
  node "$REPO_ROOT/hub/bin/hub.js" serve --port "$DEV_PORT" >"$DEV_HUB_LOG" 2>&1 &
  HUB_PID=$!
  if ! wait_for_dev_hub; then
    echo "Error: Isolated Dev Hub failed to become ready on https://127.0.0.1:$DEV_PORT" >&2
    tail -n 30 "$DEV_HUB_LOG" >&2 || true
    exit 1
  fi
fi

echo "==> Launching isolated Dev Desktop Client ([DEV] badge, hotkey disabled, bound to 127.0.0.1:$DEV_PORT)..."
"$APP_DIR/gradlew" -p "$APP_DIR" :desktopApp:run \
  -PleworkDesktopVariant=dev \
  -PleworkBuildChannel=dev
