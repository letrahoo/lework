#!/usr/bin/env bash
# Configure local iOS signing (`~/.lework/ios.env`) and optionally export the macOS
# `Developer ID Application` certificate + Apple Notarization credentials into GitHub Actions secrets.
#
# Usage:
#   ./scripts/apple-setup-secrets.sh --status
#   ./scripts/apple-setup-secrets.sh --update-ios-env [--team-id TEAM_ID] [--bundle-id dev.lework.app]
#   ./scripts/apple-setup-secrets.sh --upload-github-secrets [--api-key /path/to/AuthKey_XXXX.p8 --api-key-id XXXX --api-issuer YYYY]
set -euo pipefail

MODE="status"
TEAM_ID="${APPLE_TEAM_ID:-}"
BUNDLE_ID="${LEWORK_IOS_BUNDLE_ID:-dev.lework.app}"
API_KEY_PATH=""
API_KEY_ID=""
API_ISSUER_ID=""
APPLE_ID_VAL=""
APPLE_APP_PW=""
P12_INPUT=""
P12_PASSWORD=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --status) MODE="status"; shift ;;
    --update-ios-env) MODE="ios-env"; shift ;;
    --upload-github-secrets) MODE="github"; shift ;;
    --team-id) TEAM_ID="${2:-}"; shift 2 ;;
    --bundle-id) BUNDLE_ID="${2:-}"; shift 2 ;;
    --p12) P12_INPUT="${2:-}"; shift 2 ;;
    --p12-password) P12_PASSWORD="${2:-}"; shift 2 ;;
    --api-key) API_KEY_PATH="${2:-}"; shift 2 ;;
    --api-key-id) API_KEY_ID="${2:-}"; shift 2 ;;
    --api-issuer) API_ISSUER_ID="${2:-}"; shift 2 ;;
    --apple-id) APPLE_ID_VAL="${2:-}"; shift 2 ;;
    --app-password) APPLE_APP_PW="${2:-}"; shift 2 ;;
    -h|--help)
      sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
  esac
done

detect_paid_team_id() {
  # Prefer any Developer ID Application cert team (only paid Apple Developer accounts can issue one).
  local dev_id_team
  dev_id_team="$(security find-certificate -a -c "Developer ID Application" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true)"
  if [[ -n "$dev_id_team" ]]; then
    printf '%s' "$dev_id_team"
    return 0
  fi

  # Otherwise check Xcode cached teams for a non-free team.
  local xcode_paid
  xcode_paid="$(python3 - <<'PY' 2>/dev/null || true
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
  if [[ -n "$xcode_paid" ]]; then
    printf '%s' "$xcode_paid"
    return 0
  fi

  # Fallback to first Apple Development cert OU in Keychain.
  security find-certificate -a -c "Apple Development" -p 2>/dev/null | openssl x509 -noout -subject -nameopt RFC2253 2>/dev/null | sed -n 's/.*OU=\([A-Z0-9]\{10\}\).*/\1/p' | head -n 1 || true
}

if [[ "$MODE" == "status" ]]; then
  echo "==> Keychain Code Signing Identities:"
  security find-identity -v -p codesigning || true
  echo ""
  echo "==> Auto-detected preferred Team ID: $(detect_paid_team_id || echo 'none')"
  if [[ -f "$HOME/.lework/ios.env" ]]; then
    echo "==> Current ~/.lework/ios.env:"
    cat "$HOME/.lework/ios.env"
  else
    echo "==> ~/.lework/ios.env not present"
  fi
  echo ""
  if command -v gh >/dev/null 2>&1; then
    echo "==> Configured GitHub Repository Secrets:"
    gh secret list 2>/dev/null || echo "  (unable to query gh secret list)"
  fi
  exit 0
fi

if [[ "$MODE" == "ios-env" ]]; then
  if [[ -z "$TEAM_ID" ]]; then
    TEAM_ID="$(detect_paid_team_id)"
  fi
  if [[ -z "$TEAM_ID" ]]; then
    echo "Error: Could not detect Apple Team ID. Pass --team-id <10-CHAR-ID>." >&2
    exit 1
  fi
  EXISTING_UDID=""
  if [[ -f "$HOME/.lework/ios.env" ]]; then
    EXISTING_UDID="$(sed -n 's/^export IOS_DEVICE_UDID="\([^"]*\)".*/\1/p' "$HOME/.lework/ios.env" | head -n 1 || true)"
  fi
  mkdir -p "$HOME/.lework"
  {
    echo "export APPLE_TEAM_ID=\"$TEAM_ID\""
    if [[ -n "$EXISTING_UDID" ]]; then
      echo "export IOS_DEVICE_UDID=\"$EXISTING_UDID\""
    fi
    echo "export LEWORK_IOS_BUNDLE_ID=\"$BUNDLE_ID\""
  } > "$HOME/.lework/ios.env"
  chmod 600 "$HOME/.lework/ios.env"
  echo "==> Updated ~/.lework/ios.env:"
  cat "$HOME/.lework/ios.env"
  exit 0
fi

if [[ "$MODE" == "github" ]]; then
  if ! command -v gh >/dev/null 2>&1; then
    echo "Error: GitHub CLI (gh) is required." >&2
    exit 1
  fi

  TMP_EXPORT_DIR="$(mktemp -d)"
  trap 'rm -rf "$TMP_EXPORT_DIR"' EXIT

  if [[ -z "$P12_INPUT" ]]; then
    DEV_ID_LINE="$(security find-identity -v -p codesigning 2>/dev/null | grep 'Developer ID Application:' | head -n 1 || true)"
    if [[ -z "$DEV_ID_LINE" ]]; then
      echo "Error: No 'Developer ID Application' identity found in login keychain." >&2
      echo "Open Xcode -> Settings -> Accounts -> Manage Certificates -> '+' -> Developer ID Application first." >&2
      exit 1
    fi
    TOTAL_IDENTITIES="$(security find-identity -v -p codesigning 2>/dev/null | sed -n 's/.* \([0-9][0-9]*\) valid identities found.*/\1/p' | head -n 1 || echo 0)"
    if [[ "${TOTAL_IDENTITIES:-0}" -gt 1 ]]; then
      echo "Error: Multiple code-signing identities ($TOTAL_IDENTITIES) exist in login.keychain-db." >&2
      echo "To avoid exporting unrelated private keys, export ONLY the 'Developer ID Application' identity via Keychain Access:" >&2
      echo "  1. Open Keychain Access -> login -> My Certificates -> right-click 'Developer ID Application: ...' -> Export..." >&2
      echo "  2. Save as /tmp/dev-id-app.p12 with a strong password, then re-run:" >&2
      echo "     ./scripts/apple-setup-secrets.sh --upload-github-secrets --p12 /tmp/dev-id-app.p12 --p12-password '<PW>'" >&2
      exit 1
    fi
    P12_INPUT="$TMP_EXPORT_DIR/dev-id-app.p12"
    if [[ -z "$P12_PASSWORD" ]]; then
      P12_PASSWORD="$(openssl rand -base64 24 | tr -d '\r\n')"
    fi
    echo "==> Exporting 'Developer ID Application' identity from login keychain..."
    echo "    (macOS Keychain may prompt for your login password to authorize private key export)"
    security export \
      -k "$HOME/Library/Keychains/login.keychain-db" \
      -t identities \
      -f pkcs12 \
      -P "$P12_PASSWORD" \
      -o "$P12_INPUT"
  fi

  if [[ -z "$P12_PASSWORD" ]]; then
    echo "Error: --p12 requires --p12-password" >&2
    exit 1
  fi

  echo "==> Uploading LEWORK_MACOS_CERT_BASE64 and LEWORK_MACOS_CERT_PASSWORD to GitHub Secrets..."
  base64 -i "$P12_INPUT" | tr -d '\r\n' | gh secret set LEWORK_MACOS_CERT_BASE64
  printf '%s' "$P12_PASSWORD" | gh secret set LEWORK_MACOS_CERT_PASSWORD

  if [[ -n "$API_KEY_PATH" && -n "$API_KEY_ID" && -n "$API_ISSUER_ID" ]]; then
    echo "==> Uploading App Store Connect API Key notarization secrets..."
    base64 -i "$API_KEY_PATH" | tr -d '\r\n' | gh secret set LEWORK_APPLE_API_KEY_BASE64
    printf '%s' "$API_KEY_ID" | gh secret set LEWORK_APPLE_API_KEY_ID
    printf '%s' "$API_ISSUER_ID" | gh secret set LEWORK_APPLE_API_ISSUER_ID
  elif [[ -n "$APPLE_ID_VAL" && -n "$APPLE_APP_PW" ]]; then
    EFFECTIVE_TEAM="${TEAM_ID:-$(detect_paid_team_id)}"
    if [[ -z "$EFFECTIVE_TEAM" ]]; then
      echo "Error: --team-id is required alongside --apple-id / --app-password." >&2
      exit 1
    fi
    echo "==> Uploading Apple ID notarization secrets..."
    printf '%s' "$APPLE_ID_VAL" | gh secret set LEWORK_APPLE_ID
    printf '%s' "$APPLE_APP_PW" | gh secret set LEWORK_APPLE_APP_PASSWORD
    printf '%s' "$EFFECTIVE_TEAM" | gh secret set LEWORK_APPLE_TEAM_ID
  else
    echo "==> Note: Notarization secrets not provided in this invocation."
    echo "    To enable Apple Notarization in GitHub Release CI, re-run with:"
    echo "      --api-key /path/to/AuthKey_XXXX.p8 --api-key-id XXXX --api-issuer YYYY"
    echo "    or:"
    echo "      --apple-id you@example.com --app-password xxxx-xxxx-xxxx-xxxx --team-id TEAMID"
  fi

  echo "==> Done! Current GitHub Secrets:"
  gh secret list
  exit 0
fi
