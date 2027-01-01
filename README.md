<p align="center">
  <img src="./assets/brand/lework-logo.svg" width="88" height="88" alt="Lework" />
</p>

<h1 align="center">Lework</h1>

<p align="center">
  Cross-platform console for local &amp; remote coding agents (Claude Code, Codex, AGY, Pi, ACP).<br/>
  <strong>English</strong> | <a href="./README.zh-CN.md">简体中文</a> | <a href="./CHANGELOG.md">Changelog</a>
</p>

---

## Overview

Lework pairs a lightweight **Host Hub** daemon (`hubd`, TypeScript / Node 22+) on your workstation or Linux devbox with native **macOS, iOS, and Android** clients (Kotlin Multiplatform + Compose Multiplatform).

- **Multi-engine**: Claude Code, Codex, AGY, built-in Pi engine, and generic ACP CLIs. The Claude bridge requires host Claude Code **2.1.327 or newer**; it does not install or update that CLI.
- **Claude session controls**: Right-click a previous **user prompt** (long-press on mobile), then choose **从这里开分支**. The draft starts with that prompt; sending it branches from just before the prompt without reverting files. Stop individual tasks from their details. Download the [interactive HTML demo](docs/session-controls-demo.html) to try both offline.
- **Terminal takeover**: Discover running/recent shell sessions on the host, approve `tmux` / `iTerm2` prompts remotely, queue follow-ups, and resume streams across disconnects.
- **Zero-config networking**:
  - **LAN**: Bonjour / mDNS / Android NSD (`_lework._tcp.local`).
  - **Remote**: Embedded user-space Tailscale `tsnet` (same-account auto-handshake, no system VPN or root required), SSH pairing on Desktop, or single-use QR pairing (`lework pair`).
- **Workspace tools**: Isolated Git worktree sessions, inline & workspace diffs, lossless `git stash create` checkpoints/rollback, `@file` mentions, and image inputs.
- **Telemetry & alerts**: Context window meter, incremental multi-engine usage/quota stats, desktop-first notifications, [iPhone background alerts](app/iosApp/APNS.md), and external alerts via Bark, Telegram, Feishu, WeCom, or a webhook.

## Share a conversation

Tap the share icon next to the conversation title on mobile, or click the current title on desktop and choose **分享对话**. Review the text, select messages, and choose **创建并复制链接**. Check for sensitive text before sharing. The snapshot includes only the selected preview text, not attachments, tool logs, reasoning events, or later replies. Long conversations may be shortened in the preview.

Recipients need the Lework app and an authorized connection to the same Hub. Tap the link or copy it and open Lework on mobile (which automatically detects valid share links on the clipboard and prompts to open them; can be toggled in mobile Settings), or paste it into the Lework sidebar search field. Forwarded links work for other authorized readers on that Hub. There is no public web page, and the link grants no access to the original session.

Snapshots stay on the originating Hub. Links expire after seven days. To revoke a link, the creator can reopen it, choose **撤销分享**, and confirm. This cannot recall text already viewed or copied. Both apps and the Hub must support sharing.

## Architecture

<p align="center">
  <img src="./assets/architecture/lework-architecture.en.png" alt="Lework System Architecture" width="100%" />
</p>

See [docs/ARCHITECTURE.md](./docs/ARCHITECTURE.md) for the full module breakdown, supported scenarios, capability matrix, and security invariants.

## Repository Layout

```text
lework/
├─ hub/               # Host Hub daemon & CLI (engines, terminal bridge, worktrees, usage)
├─ app/               # KMP + Compose Multiplatform clients (shared / desktopApp / iosApp / androidApp)
├─ protocol-schema/   # Shared Zod schema -> JSON Schema + Kotlin @Serializable codegen
├─ tsnet-bridge/      # Embedded Go Tailscale tsnet bridge (Host binary + iOS/Android libs)
├─ assets/            # Brand icons & architecture diagrams (assets/brand/, assets/architecture/)
├─ scripts/           # Setup, tsnet build, iOS/Desktop install, release helpers
└─ docs/              # Architecture overview & design notes (docs/ARCHITECTURE.md, docs/PLAN.md)
```

## Quick Start

### 1. Host Hub (macOS / Linux)

Requires **Node.js >= 22**, **pnpm**, and optionally **Go >= 1.24** (for embedded `tsnet`).

```bash
# Install deps, generate protocol models, build tsnet-bridge, link global `lework` / `hub` CLI
pnpm setup

# Check detected local engines
lework engines

# Start Host Hub (HTTPS/WSS on :64450, advertises _lework._tcp.local)
lework serve

# Generate a single-use QR pairing code (5 min TTL)
lework pair

# Optional: join same-account Tailscale / Headscale mesh
lework tsnet login
```

In an embedded Pi session, use `/skills` to list skills installed in the connected Hub's `~/.agents/skills`, or `/skill NAME` to read its `SKILL.md`. Each lookup reads the current installation, even in an existing session. Results appear in the session transcript; these commands do not send guides to the model, execute scripts, or grant permissions.

### 2. Clients

Pre-built **macOS Desktop (`.dmg`)** and **Android (`.apk`)** binaries are published in [GitHub Releases](https://github.com/letrahoo/lework/releases).

Build from source (requires **JDK 17**):

```bash
# macOS Desktop: build, auto-sign (Developer ID / Apple Development), & install to /Applications/Lework.app
pnpm desktop:install

# Android APK
./app/gradlew -p app :androidApp:assembleDebug

# iOS (requires macOS, Xcode, xcodegen; paid Apple Developer gives 1-year provisioning & TestFlight on com.letra.lework)
./scripts/ios-install.sh --simulator
APPLE_TEAM_ID=<YOUR_TEAM_ID> LEWORK_IOS_BUNDLE_ID=com.letra.lework ./scripts/ios-install.sh --install [DEVICE_UDID]
./scripts/ios-install.sh --testflight

# Configure ~/.lework/ios.env & optional GitHub Actions Apple signing / Notarization / TestFlight secrets
./scripts/apple-setup-secrets.sh --status
./scripts/apple-setup-secrets.sh --update-ios-env --bundle-id com.letra.lework
```

### 3. Verify locally

```bash
pnpm verify
```

This checks repository metadata, protocol output drift, TypeScript, JVM tests, and desktop compilation. For a docs-only change, run `pnpm verify:meta`. See [CI scopes](docs/CI.md) for platform builds and the [contributing guide](docs/CONTRIBUTING.md) for the PR workflow.

## Security

| Layer | Mechanism |
| --- | --- |
| Transport | HTTPS / WSS only (self-signed TLS in `~/.lework/tls/`). Relays and tunnels forward ciphertext end-to-end. |
| Trust | Certificate SHA-256 pinning (no custom CA needed). First connection requires HMAC token-bound attestation before credentials leave the client. |
| Storage | macOS/iOS Keychain (device-only, non-iCloud); Android Keystore AES-256-GCM. |
| Auth | Single-use QR pair codes, revocable device tokens (`lework tokens list \| revoke \| revoke-all`), optional pluggable RFC 8628 OAuth (`~/.lework/oauth.json`). |
| Guardrails | Rejects browser `Origin` headers; blocks `~/.ssh`, `~/.lework`, `.env`, and private keys in file APIs; terminal approval verifies screen hash and numeric option allowlist. |

## License

Licensed under [Apache License 2.0](./LICENSE). Third-party notices: [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md).
