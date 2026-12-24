#!/usr/bin/env bash
# Zero-source-code installer & migrator for Lework Managed Hub Runtime (~/.lework/runtime).
#
# Installs a prebuilt, self-contained Lework Hub release bundle (compiled ESM JS + prod deps +
# platform `lework-tsnet` binary + supervisor launcher) with NO git repo or source code required.
#
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/letrahoo/lework/main/scripts/install-hub-runtime.sh | bash
#   ./scripts/install-hub-runtime.sh [--version v0.9.24] [--bundle /path/to/bundle.tar.gz] [--role slave|master|standalone] [--no-service]
set -euo pipefail

REPO="letrahoo/lework"
LEWORK_HOME_DIR="${LEWORK_HOME:-$HOME/.lework}"
RUNTIME_DIR="${LEWORK_RUNTIME_DIR:-$LEWORK_HOME_DIR/runtime}"
REQ_VERSION=""
LOCAL_BUNDLE=""
HUB_ROLE=""
NO_SERVICE=false
NO_CLI_LINK=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --version)     REQ_VERSION="${2:-}"; shift 2 ;;
    --bundle)      LOCAL_BUNDLE="${2:-}"; shift 2 ;;
    --role)        HUB_ROLE="${2:-}"; shift 2 ;;
    --runtime-dir) RUNTIME_DIR="${2:-}"; shift 2 ;;
    --no-service)  NO_SERVICE=true; shift ;;
    --no-cli-link) NO_CLI_LINK=true; shift ;;
    -h|--help)
      echo "Usage: $0 [--version vX.Y.Z] [--bundle <tar.gz>] [--role slave|master|standalone] [--runtime-dir <dir>] [--no-service]"
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

# 1. Verify Node.js >= 22
NODE_BIN=""
for candidate in "$(command -v node 2>/dev/null || true)" "$HOME/.local/bin/node" /opt/homebrew/bin/node /usr/local/bin/node /usr/bin/node; do
  if [[ -n "$candidate" && -x "$candidate" ]]; then
    NODE_BIN="$candidate"
    break
  fi
done
if [[ -z "$NODE_BIN" ]]; then
  echo "Error: Node.js (>= 22) is required but was not found in PATH." >&2
  exit 1
fi
NODE_MAJOR="$("$NODE_BIN" -p 'Number(process.versions.node.split(".")[0])')"
if (( NODE_MAJOR < 22 )); then
  echo "Error: Node.js >= 22 is required (found $("$NODE_BIN" -v))." >&2
  exit 1
fi

# 2. Detect platform & arch
OS_RAW="$(uname -s)"
case "$OS_RAW" in
  Darwin) PLATFORM="darwin" ;;
  Linux)  PLATFORM="linux" ;;
  *)
    echo "Error: Unsupported platform: $OS_RAW (supported: macOS, Linux)." >&2
    exit 1
    ;;
esac

ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  arm64|aarch64) ARCH="arm64" ;;
  x86_64|amd64)  ARCH="x64" ;;
  *)
    echo "Error: Unsupported architecture: $ARCH_RAW (supported: arm64, x64)." >&2
    exit 1
    ;;
esac

TMP_DIR="$(mktemp -d)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT

sha256_file() {
  local f="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$f" | awk '{print tolower($1)}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$f" | awk '{print tolower($1)}'
  else
    "$NODE_BIN" -e 'const c=require("node:crypto"),f=require("node:fs");console.log(c.createHash("sha256").update(f.readFileSync(process.argv[1])).digest("hex"))' "$f"
  fi
}

ARCHIVE_PATH=""
TAG=""

if [[ -n "$LOCAL_BUNDLE" ]]; then
  if [[ ! -f "$LOCAL_BUNDLE" ]]; then
    echo "Error: Bundle file not found: $LOCAL_BUNDLE" >&2
    exit 1
  fi
  ARCHIVE_PATH="$LOCAL_BUNDLE"
else
  if [[ -n "$REQ_VERSION" ]]; then
    CLEAN_VER="${REQ_VERSION#v}"
    TAG="v${CLEAN_VER}"
  else
    echo "==> Detecting latest Lework Hub release for ${PLATFORM}/${ARCH}..."
    LATEST_URL="$(curl -fsSLI -o /dev/null -w '%{url_effective}' "https://github.com/${REPO}/releases/latest")"
    TAG="$(printf '%s' "$LATEST_URL" | sed -n 's#.*/releases/tag/\(v[0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\).*#\1#p')"
    if [[ -z "$TAG" ]]; then
      echo "Error: Failed to resolve latest release tag from GitHub." >&2
      exit 1
    fi
  fi

  ARCHIVE_NAME="lework-hub-${TAG}-${PLATFORM}-${ARCH}.tar.gz"
  BASE_URL="https://github.com/${REPO}/releases/download/${TAG}"
  ARCHIVE_PATH="${TMP_DIR}/${ARCHIVE_NAME}"
  SUMS_PATH="${TMP_DIR}/SHA256SUMS.txt"

  echo "==> Downloading ${ARCHIVE_NAME} and SHA256SUMS.txt..."
  curl -fsSL -o "$ARCHIVE_PATH" "${BASE_URL}/${ARCHIVE_NAME}"
  curl -fsSL -o "$SUMS_PATH" "${BASE_URL}/SHA256SUMS.txt"

  EXPECTED_SHA="$(awk -v name="$ARCHIVE_NAME" '$2 == name || $2 == "*"name { print tolower($1); exit }' "$SUMS_PATH")"
  if [[ -z "$EXPECTED_SHA" ]]; then
    echo "Error: ${ARCHIVE_NAME} not found in SHA256SUMS.txt; refusing unverified install." >&2
    exit 1
  fi
  ACTUAL_SHA="$(sha256_file "$ARCHIVE_PATH")"
  if [[ "$ACTUAL_SHA" != "$EXPECTED_SHA" ]]; then
    echo "Error: SHA-256 verification failed for ${ARCHIVE_NAME}!" >&2
    echo "  Expected: $EXPECTED_SHA" >&2
    echo "  Actual  : $ACTUAL_SHA" >&2
    exit 1
  fi
  echo "    [ok] SHA-256 verified (${ACTUAL_SHA:0:12}…)"
fi

# 3. Validate tar entries (reject absolute / '..' traversal) and unpack
if tar -tzf "$ARCHIVE_PATH" | grep -qE '(^/|^\.\./|/\.\./|/\.\.$)'; then
  echo "Error: Archive contains unsafe path traversal entries; aborting." >&2
  exit 1
fi

STAGE_DIR="${TMP_DIR}/stage"
mkdir -p "$STAGE_DIR"
tar -xzf "$ARCHIVE_PATH" -C "$STAGE_DIR"

EXTRACTED_ROOT="$STAGE_DIR"
if [[ ! -f "${EXTRACTED_ROOT}/RELEASE_MANIFEST.json" ]]; then
  SUB_DIR="$(find "$STAGE_DIR" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
  if [[ -n "$SUB_DIR" && -f "${SUB_DIR}/RELEASE_MANIFEST.json" ]]; then
    EXTRACTED_ROOT="$SUB_DIR"
  fi
fi

if [[ ! -f "${EXTRACTED_ROOT}/RELEASE_MANIFEST.json" || ! -f "${EXTRACTED_ROOT}/hub/dist/cli.js" ]]; then
  echo "Error: Extracted bundle is missing RELEASE_MANIFEST.json or hub/dist/cli.js." >&2
  exit 1
fi

BUNDLE_VER="$("$NODE_BIN" -e 'const fs=require("node:fs");const m=JSON.parse(fs.readFileSync(process.argv[1],"utf8"));console.log(String(m.version||"").replace(/^v/i,""))' "${EXTRACTED_ROOT}/RELEASE_MANIFEST.json")"
if [[ -z "$BUNDLE_VER" ]]; then
  echo "Error: Invalid version in RELEASE_MANIFEST.json." >&2
  exit 1
fi

# 4. Pre-flight smoke check before switching symlinks
echo "==> Running pre-flight smoke check for v${BUNDLE_VER}..."
SMOKE_OUT="$(LEWORK_HOME="${TMP_DIR}/smoke-home" "$NODE_BIN" "${EXTRACTED_ROOT}/hub/bin/hub.js" --version)"
echo "    [ok] ${SMOKE_OUT}"

# 5. Install into ~/.lework/runtime/releases/v<ver> and atomically flip current symlink
RELEASES_DIR="${RUNTIME_DIR}/releases"
BIN_DIR="${RUNTIME_DIR}/bin"
STATE_DIR="${RUNTIME_DIR}/state"
mkdir -p "$RELEASES_DIR" "$BIN_DIR" "$STATE_DIR"
chmod 700 "$STATE_DIR"

TARGET_DIR="${RELEASES_DIR}/v${BUNDLE_VER}"
if [[ -e "$TARGET_DIR" ]]; then
  TARGET_DIR="${RELEASES_DIR}/v${BUNDLE_VER}-$(date +%s)"
fi
mv "$EXTRACTED_ROOT" "$TARGET_DIR"

if [[ -f "${TARGET_DIR}/bin/lework-hub-launcher.mjs" ]]; then
  cp "${TARGET_DIR}/bin/lework-hub-launcher.mjs" "${BIN_DIR}/lework-hub-launcher.mjs.tmp"
  chmod 755 "${BIN_DIR}/lework-hub-launcher.mjs.tmp"
  mv "${BIN_DIR}/lework-hub-launcher.mjs.tmp" "${BIN_DIR}/lework-hub-launcher.mjs"
fi

atomic_symlink() {
  local target="$1"
  local link_path="$2"
  "$NODE_BIN" -e '
    const fs = require("node:fs");
    const path = require("node:path");
    const crypto = require("node:crypto");
    const [target, linkPath] = process.argv.slice(1);
    const dir = path.dirname(linkPath);
    fs.mkdirSync(dir, { recursive: true, mode: 0o755 });
    const tmp = path.join(dir, `.${path.basename(linkPath)}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`);
    try {
      fs.symlinkSync(target, tmp);
      fs.renameSync(tmp, linkPath);
    } catch (err) {
      try { fs.rmSync(tmp, { force: true }); } catch {}
      throw err;
    }
  ' "$target" "$link_path"
}

if [[ -L "${RUNTIME_DIR}/current" ]]; then
  PREV_TARGET="$("$NODE_BIN" -e 'const fs=require("node:fs");try{console.log(fs.realpathSync(process.argv[1]))}catch{}' "${RUNTIME_DIR}/current")"
  if [[ -n "$PREV_TARGET" && -d "$PREV_TARGET" && "$PREV_TARGET" != "$TARGET_DIR" ]]; then
    atomic_symlink "$PREV_TARGET" "${RUNTIME_DIR}/previous"
  fi
fi

atomic_symlink "$TARGET_DIR" "${RUNTIME_DIR}/current"

# 6. Link ~/.local/bin/lework & hub -> managed runtime current
if [[ "$NO_CLI_LINK" != "true" ]]; then
  mkdir -p "$HOME/.local/bin"
  atomic_symlink "${RUNTIME_DIR}/current/hub/bin/hub.js" "$HOME/.local/bin/lework"
  atomic_symlink "${RUNTIME_DIR}/current/hub/bin/hub.js" "$HOME/.local/bin/hub"
fi

echo "==> Installed Lework Managed Hub Runtime v${BUNDLE_VER}"
echo "    Runtime  : ${RUNTIME_DIR}"
echo "    Current  : ${TARGET_DIR}"
echo "    CLI      : $HOME/.local/bin/lework"

if [[ "$NO_SERVICE" != "true" ]]; then
  SVC_ARGS=(service install --managed)
  if [[ -n "$HUB_ROLE" ]]; then
    SVC_ARGS+=(--role "$HUB_ROLE")
  fi
  echo "==> Installing & starting managed background service..."
  LEWORK_RUNTIME_DIR="$RUNTIME_DIR" "$NODE_BIN" "${RUNTIME_DIR}/current/hub/bin/hub.js" "${SVC_ARGS[@]}"
fi

echo ""
echo "Done! Your Lework Hub now runs in zero-source-code managed mode and supports one-click remote upgrades from any Lework client."
