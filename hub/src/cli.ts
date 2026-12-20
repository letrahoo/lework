import { spawn, spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import qrcode from 'qrcode-terminal'
import { WebSocket } from 'ws'
import type {
  ConnectedClientInfo,
  HubRole,
  NotificationChannelInput,
  NotificationChannelType,
  NotificationConfigSnapshot,
  NotificationSettingsPatch,
  NotificationTestResult,
} from '@lework/protocol'
import { collectLanIpv4Addresses, collectTailscaleIpv4Addresses } from './bonjour.ts'
import { callLocalHubAdmin, callLocalHubAdminDetailed, probeLocalHubStatus, type LocalHubAdminRequestOptions } from './cli-status.ts'
import {
  loadOrCreateConfig,
  normalizeTailscaleAllowlist,
  normalizeTailscaleLoginName,
  type RestrictedViewerRole,
  type TailscaleAllowlistEntry,
} from './config.ts'
import { HUB_BUILD_CHANNEL, HUB_VERSION } from './version.ts'
import {
  atomicSymlink,
  detectRuntimeContext,
  readPersistedUpdateStatus,
  readReleaseManifest,
  readUpdatePolicy,
  resolveRuntimeLayout,
} from './updates/runtime-paths.ts'
import { encodePairingDeepLink, type QrPairingPayload } from './auth/pair-manager.ts'
import { IssuedTokenStore } from './auth/token-store.ts'
import { TsnetManager, type TsnetStatusSnapshot } from './auth/tsnet-manager.ts'
import { describeScheduleHumanZh, getHostTimezone } from './automation/cron.ts'
import { AutomationStore } from './automation/store.ts'
import { NotificationService, NotificationStore } from './notifications/index.ts'
import {
  defaultDataDir,
  detectPlatform,
  ensureUserCliLinks,
  generateServiceDescriptor,
  listLanAddresses,
  resolveSshServerAddress,
} from './platform/index.ts'
import { installDarwinLaunchAgent, restartDarwinLaunchAgent } from './platform/launchd.ts'
import { loadOrCreateHubTls, shortFingerprint } from './security/tls.ts'

async function loadHubServer() {
  const { HubServer } = await import('./server.ts')
  return HubServer
}

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const repoRoot = path.resolve(__dirname, '../..')

function parseRoleFlag(args: string[]): HubRole | undefined {
  const idx = args.indexOf('--role')
  if (idx >= 0 && args[idx + 1]) {
    const r = args[idx + 1]
    if (r === 'master' || r === 'slave' || r === 'standalone') return r
  }
  return undefined
}

function parsePortFlag(args: string[]): number | undefined {
  const idx = args.indexOf('--port')
  if (idx >= 0 && args[idx + 1]) {
    const n = Number(args[idx + 1])
    if (Number.isInteger(n) && n > 0 && n < 65536) return n
  }
  return undefined
}

function parseStringFlag(args: string[], flag: string): string | undefined {
  const idx = args.indexOf(flag)
  if (idx >= 0 && args[idx + 1]) {
    return args[idx + 1]!.trim() || undefined
  }
  return undefined
}

function updateStoredConfig(patch: Record<string, unknown>): void {
  const cfgPath = path.join(defaultDataDir(), 'config.json')
  let stored: Record<string, unknown> = {}
  try {
    stored = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as Record<string, unknown>
  } catch {
    stored = {}
  }
  Object.assign(stored, patch)
  fs.mkdirSync(path.dirname(cfgPath), { recursive: true, mode: 0o700 })
  fs.writeFileSync(cfgPath, JSON.stringify(stored, null, 2) + '\n', { mode: 0o600 })
  fs.chmodSync(cfgPath, 0o600)
}

async function main(): Promise<void> {
  const args = process.argv.slice(2)
  const sub = args[0] ?? 'status'

  if (sub === '--version' || sub === '-v' || sub === 'version') {
    console.log(`v${HUB_VERSION}`)
    return
  }

  if (sub === 'install-cli') {
    const layout = resolveRuntimeLayout()
    const targetRoot = fs.existsSync(path.join(layout.currentLink, 'hub', 'bin', 'hub.js'))
      ? layout.runtimeDir
      : repoRoot
    const linked = ensureUserCliLinks(targetRoot)
    if (linked.length > 0) {
      console.log('Installed global CLI commands:')
      for (const p of linked) console.log(`  - ${p}`)
    } else {
      console.log('No CLI links updated (check permissions on ~/.local/bin).')
    }
    return
  }

  const roleOverride = parseRoleFlag(args)
  const portOverride = parsePortFlag(args)
  const cfg = loadOrCreateConfig({
    ...(roleOverride ? { role: roleOverride } : {}),
    ...(portOverride ? { port: portOverride } : {}),
  })

  if (sub === 'serve') {
    if (!process.env.VITEST && !process.env.LEWORK_HOME) {
      const layout = resolveRuntimeLayout()
      const targetRoot = fs.existsSync(path.join(layout.currentLink, 'hub', 'bin', 'hub.js'))
        ? layout.runtimeDir
        : repoRoot
      ensureUserCliLinks(targetRoot)
    }
    process.on('unhandledRejection', err => {
      console.error('[hubd] unhandled rejection:', err instanceof Error ? err.message : err)
    })
    const HubServer = await loadHubServer()
    const server = new HubServer({ config: cfg })
    const { port, host } = await server.start()
    const lanIps = listLanAddresses()
    console.log(`Lework hubd v${HUB_VERSION} [${HUB_BUILD_CHANNEL}] (${cfg.role}) listening on https://${host}:${port}`)
    console.log(`  Hub ID      : ${cfg.hubId} (${cfg.name})`)
    console.log(`  Fingerprint : ${shortFingerprint(server.tlsFingerprint)} (sha256 ${server.tlsFingerprint})`)
    console.log('  Token       : (hidden — run `lework pair` to display)')
    for (const ip of lanIps) {
      console.log(`  LAN URL     : https://${ip}:${port}`)
    }
    const shutdown = async () => {
      console.log('\nShutting down hubd...')
      await server.stop()
      process.exit(0)
    }
    process.on('SIGINT', () => void shutdown())
    process.on('SIGTERM', () => void shutdown())
    return
  }

  if (sub === 'status') {
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })
    const probe = await probeLocalHubStatus({
      port: cfg.port,
      expectedFp: tls.fingerprint,
      token: cfg.token,
    })
    const isLive = probe.state === 'online' || probe.state === 'online_degraded'
    const status =
      probe.state === 'online'
        ? probe.status
        : await new (await loadHubServer())({ config: cfg }).buildStatus()
    const hubInfo =
      probe.state === 'online'
        ? probe.status.hub
        : probe.state === 'online_degraded' && probe.health?.hub
          ? {
              ...status.hub,
              id: probe.health.hub.id ?? status.hub.id,
              name: probe.health.hub.name ?? status.hub.name,
              role: probe.health.hub.role ?? status.hub.role,
              platform: probe.health.hub.platform ?? status.hub.platform,
              version: probe.health.hub.version ?? probe.health.version ?? status.hub.version,
            }
          : status.hub
    const lanIps = listLanAddresses()
    const statusChannel = isLive
      ? hubInfo.version.includes('-dev')
        ? 'local'
        : 'release'
      : HUB_BUILD_CHANNEL
    const stateLabel =
      probe.state === 'online'
        ? 'ONLINE (live daemon)'
        : probe.state === 'online_degraded'
          ? `ONLINE (live daemon — /v1/status unavailable: ${probe.statusError ?? probe.statusFailureReason})`
          : probe.state === 'tls_mismatch'
            ? `PORT IN USE (TLS fingerprint mismatch on 127.0.0.1:${cfg.port})`
            : `OFFLINE (not listening on 127.0.0.1:${cfg.port})`
    console.log(`Hub: ${hubInfo.name} [${hubInfo.id}]`)
    console.log(`  State    : ${stateLabel}`)
    console.log(`  Role     : ${hubInfo.role}`)
    console.log(`  Platform : ${hubInfo.platform}`)
    console.log(`  Version  : ${hubInfo.version} (${statusChannel})`)
    console.log(`  Listen   : ${cfg.host}:${cfg.port}`)
    console.log(`  LAN IPs  : ${lanIps.join(', ') || 'none'}`)
    console.log(`  Token    : ${cfg.token.slice(0, 4)}…  (run \`lework pair\` to display)`)
    console.log(`  TLS FP   : ${shortFingerprint(tls.fingerprint)}`)
    const clients = probe.state === 'online' ? (probe.status.connectedClients ?? []) : []
    console.log(`\nConnected Clients (${clients.length}):`)
    if (probe.state === 'online_degraded') {
      console.log('  (hubd is online, but `/v1/status` timed out while probing engines; retry shortly)')
    } else if (!isLive) {
      console.log('  (hubd offline — start `lework serve` to inspect active clients)')
    } else if (clients.length === 0) {
      console.log('  (none)')
    } else {
      for (const c of clients) {
        const activeAgoSec = Math.max(0, Math.round((Date.now() - c.lastActiveAt) / 1000))
        const subs = c.subscribedSessionCount ?? 0
        console.log(
          `  - ${c.id} · ${c.name} [${c.platform}] v${c.version} (proto v${c.protocolVersion}) via ${c.channel} · active ${activeAgoSec}s ago · subs=${subs}`,
        )
      }
    }
    console.log('\nProviders:')
    for (const p of status.providers) {
      console.log(`  - [${p.healthy ? 'ONLINE ' : 'OFFLINE'}] ${p.name} (${p.type})`)
    }
    console.log('\nProfiles:')
    for (const prof of status.profiles) {
      console.log(`  - ${prof.name} [engine=${prof.engineId}, mode=${prof.mode}]`)
    }
    return
  }

  if (sub === 'clients') {
    const asJson = args.includes('--json')
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })
    const probe = await probeLocalHubStatus({
      port: cfg.port,
      expectedFp: tls.fingerprint,
      token: cfg.token,
      statusTimeoutMs: 10_000,
    })
    if (probe.state !== 'online') {
      if (probe.state === 'online_degraded') {
        if (asJson) {
          console.log(JSON.stringify({ online: true, degraded: true, clients: [], error: probe.statusError }, null, 2))
        } else {
          console.log(
            `Hub is online on 127.0.0.1:${cfg.port}, but /v1/status did not respond in time (${probe.statusError ?? probe.statusFailureReason}).`,
          )
        }
        return
      }
      if (asJson) {
        console.log(JSON.stringify({ online: false, clients: [] }, null, 2))
      } else if (probe.state === 'tls_mismatch') {
        console.log(probe.error)
      } else {
        console.log(`Hub is offline (not listening on 127.0.0.1:${cfg.port}).`)
      }
      return
    }
    const liveStatus = probe.status
    const clients: ConnectedClientInfo[] = liveStatus.connectedClients ?? []
    if (asJson) {
      console.log(JSON.stringify({ online: true, hub: liveStatus.hub, clients }, null, 2))
      return
    }
    console.log(`Connected Clients on ${liveStatus.hub.name} v${liveStatus.hub.version} (${clients.length}):`)
    if (clients.length === 0) {
      console.log('  (no active clients connected)')
      return
    }
    for (const c of clients) {
      const connectedStr = new Date(c.connectedAt).toLocaleTimeString()
      const activeAgoSec = Math.max(0, Math.round((Date.now() - c.lastActiveAt) / 1000))
      const subs = c.subscribedSessionCount ?? 0
      const remote = c.remoteAddress ? ` (${c.remoteAddress})` : ''
      console.log(
        `  - ${c.id.padEnd(5)} ${c.name} [${c.platform}] v${c.version} · proto v${c.protocolVersion} · ${c.channel}${remote} · since ${connectedStr} · active ${activeAgoSec}s ago · subs=${subs}`,
      )
    }
    return
  }

  if (sub === 'engines') {
    const HubServer = await loadHubServer()
    const server = new HubServer({ config: cfg })
    const status = await server.buildStatus()
    console.log('Engines on this host:')
    for (const e of status.engines) {
      const badge = e.status.ready ? 'READY    ' : e.status.installed ? 'INSTALLED' : 'MISSING  '
      const ver = e.status.version ? ` (${e.status.version})` : ''
      console.log(`  [${badge}] ${e.id.padEnd(8)} · ${e.displayName}${ver}`)
      if (e.status.detail) {
        console.log(`              ${e.status.detail}`)
      }
    }
    return
  }

  if (sub === 'slaves') {
    const HubServer = await loadHubServer()
    const server = new HubServer({ config: cfg })
    const status = await server.buildStatus()
    console.log('Registered Slaves:')
    for (const s of status.slaves) {
      console.log(`  - ${s.id} · ${s.name} [${s.platform}] engines=[${s.engines.join(', ')}]`)
    }
    return
  }

  if (sub === 'pair') {
    const explicitEndpoint = parseStringFlag(args, '--endpoint')
    const explicitHost = parseStringFlag(args, '--host')
    const pairRoleFlag = parseStringFlag(args, '--role')
    const pairLabelFlag = parseStringFlag(args, '--label')
    const pairSubjectFlag = parseStringFlag(args, '--subject')
    const allowedViewerRoles = new Set(['owner', 'family_member', 'member', 'viewer'])
    if (pairRoleFlag && !allowedViewerRoles.has(pairRoleFlag)) {
      console.error(
        `Invalid --role "${pairRoleFlag}". Expected one of: owner, family_member, member, viewer`,
      )
      process.exit(1)
    }
    const requestedPairRole = (pairRoleFlag ?? 'owner') as 'owner' | 'family_member' | 'member' | 'viewer'
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })
    const liveTicket = await callLocalHubAdmin<{
      pairCode: string
      expiresInSec: number
      role?: string
      label?: string
      subject?: string
      endpoints: string[]
      fingerprint: string
      hub: { id: string; name: string; role: string }
    }>({
      port: cfg.port,
      expectedFp: tls.fingerprint,
      token: cfg.token,
      method: 'POST',
      pathname: '/v1/auth/pair/create',
      body: {
        role: requestedPairRole,
        ...(pairLabelFlag ? { label: pairLabelFlag } : {}),
        ...(pairSubjectFlag ? { subject: pairSubjectFlag } : {}),
      },
    })
    if (!liveTicket && requestedPairRole !== 'owner') {
      console.error(
        `Cannot issue restricted "${requestedPairRole}" pairing ticket while hubd is offline. Start hubd first so a role-bound token is minted.`,
      )
      process.exit(1)
    }

    const prioritizedUrls: string[] = []
    if (explicitEndpoint) {
      prioritizedUrls.push(explicitEndpoint.replace(/^http:\/\//i, 'https://').replace(/\/+$/, ''))
    }
    if (explicitHost) {
      prioritizedUrls.push(`https://${explicitHost.replace(/^https?:\/\//i, '').replace(/\/+$/, '')}:${cfg.port}`)
    }
    const sshIp = resolveSshServerAddress()
    if (sshIp) {
      prioritizedUrls.push(`https://${sshIp}:${cfg.port}`)
    }

    const fallbackUrls: string[] = [...prioritizedUrls]
    for (const ip of collectLanIpv4Addresses()) fallbackUrls.push(`https://${ip}:${cfg.port}`)
    const cleanHost = (cfg.name || os.hostname())
      .replace(/\.local\.?$/i, '')
      .replace(/[^A-Za-z0-9_-]/g, '-')
      .replace(/-+/g, '-')
      .replace(/^-|-$/g, '')
    if (cleanHost && detectPlatform() === 'darwin') {
      fallbackUrls.push(`https://${cleanHost}.local:${cfg.port}`)
    }
    for (const tsIp of collectTailscaleIpv4Addresses()) fallbackUrls.push(`https://${tsIp}:${cfg.port}`)
    for (const r of cfg.relayUrls ?? []) fallbackUrls.push(r.replace(/^http:\/\//i, 'https://'))
    if (fallbackUrls.length === 0) fallbackUrls.push(`https://127.0.0.1:${cfg.port}`)

    const mergedRaw = liveTicket?.endpoints?.length
      ? [...prioritizedUrls, ...liveTicket.endpoints]
      : fallbackUrls
    const endpoints = [...new Set(mergedRaw.filter(Boolean))]
    const primaryUrl = endpoints[0] ?? `https://127.0.0.1:${cfg.port}`
    const payload: QrPairingPayload = {
      v: 2,
      hubId: cfg.hubId,
      name: cfg.name,
      role: cfg.role,
      urls: endpoints,
      url: primaryUrl,
      fp: tls.fingerprint,
      ...(liveTicket ? { pairCode: liveTicket.pairCode } : { token: cfg.token }),
    }
    const deepLink = encodePairingDeepLink(payload)

    console.log('Scan with Lework Mobile App OR paste Deep Link into Lework Desktop to pair this host:')
    for (const ep of endpoints) {
      console.log(`  Endpoint    : ${ep}`)
    }
    if (liveTicket) {
      console.log(`  Pair Code   : ${liveTicket.pairCode}  (single-use, expires in ${liveTicket.expiresInSec}s)`)
      console.log(
        `  Access Role : ${liveTicket.role ?? requestedPairRole}${liveTicket.label || pairLabelFlag ? ` (${liveTicket.label ?? pairLabelFlag})` : ''}`,
      )
    } else {
      console.log(`  Token       : ${cfg.token}  (hubd offline — static fallback token)`)
    }
    console.log(`  Fingerprint : ${shortFingerprint(tls.fingerprint)}  (App 「主机指纹」应与此一致)\n`)
    qrcode.generate(deepLink, { small: true })
    console.log(`\nDesktop / CLI Pairing Link (复制粘贴至桌面端「粘贴配对链接连接」):\n  ${deepLink}`)
    return
  }

  if (sub === 'tsnet') {
    const action = args[1] ?? 'status'
    const controlUrl = parseStringFlag(args, '--control-url')
    const authKey = parseStringFlag(args, '--auth-key')
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })

    const printStatus = (st: TsnetStatusSnapshot) => {
      console.log(`Tailscale Mesh (${st.mode}):`)
      console.log(`  State      : ${st.backendState}`)
      if (st.loginName) console.log(`  Account    : ${st.displayName ? `${st.displayName} <${st.loginName}>` : st.loginName}`)
      if (st.selfHostName) console.log(`  Node       : ${st.selfHostName}${st.selfDnsName ? ` (${st.selfDnsName})` : ''}`)
      if (st.tailscaleIps.length > 0) console.log(`  Mesh IPs   : ${st.tailscaleIps.join(', ')}`)
      if (st.controlUrl) console.log(`  Control    : ${st.controlUrl}`)
      if (st.authUrl) console.log(`  Login URL  : ${st.authUrl}`)
      if (st.error) console.log(`  Error      : ${st.error}`)
      if (st.peers.length > 0) {
        console.log('  Same-Account Peers:')
        for (const p of st.peers) {
          console.log(`    - [${p.online ? 'ONLINE ' : 'OFFLINE'}] ${p.hostName} (${p.tailscaleIp})`)
        }
      }
    }

    if (action === 'status') {
      const remote = await callLocalHubAdmin<TsnetStatusSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'GET',
        pathname: '/v1/tsnet/status',
      })
      if (remote) {
        printStatus(remote)
        return
      }
      const mgr = new TsnetManager({
        hubName: cfg.name,
        hubPort: cfg.port,
        controlUrl: controlUrl ?? cfg.tsnetControlUrl,
        autoStart: false,
      })
      const st = await mgr.getStatus()
      await mgr.stop()
      printStatus(st)
      return
    }

    if (action === 'login') {
      updateStoredConfig({
        tsnetEnabled: true,
        ...(controlUrl ? { tsnetControlUrl: controlUrl } : {}),
      })
      const remote = await callLocalHubAdmin<TsnetStatusSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'POST',
        pathname: '/v1/tsnet/login',
        body: { controlUrl, authKey },
        timeoutMs: 22_000,
      })
      if (remote) {
        printStatus(remote)
        if (remote.authUrl && remote.backendState !== 'Running') {
          console.log('\nOpen the URL above (or scan QR) with the SAME Tailscale account used on your phone:\n')
          qrcode.generate(remote.authUrl, { small: true })
          console.log('\nWaiting for Tailscale login confirmation (Ctrl+C to exit)...')
          for (let i = 0; i < 90; i++) {
            await new Promise(r => setTimeout(r, 2_000))
            const cur = await callLocalHubAdmin<TsnetStatusSnapshot>({
              port: cfg.port,
              expectedFp: tls.fingerprint,
              token: cfg.token,
              method: 'GET',
              pathname: '/v1/tsnet/status',
            })
            if (cur?.backendState === 'Running') {
              console.log('\nTailscale same-account mesh is ONLINE!\n')
              printStatus(cur)
              return
            }
          }
        }
        return
      }

      const mgr = new TsnetManager({
        hubName: cfg.name,
        hubPort: cfg.port,
        controlUrl: controlUrl ?? cfg.tsnetControlUrl,
        authKey,
        autoStart: true,
      })
      const st = await mgr.startLogin({ controlUrl, authKey })
      printStatus(st)
      if (st.authUrl && st.backendState !== 'Running') {
        console.log('\nOpen the URL above (or scan QR) with the SAME Tailscale account used on your phone:\n')
        qrcode.generate(st.authUrl, { small: true })
        console.log('\nWaiting for Tailscale login confirmation (Ctrl+C to exit)...')
        for (let i = 0; i < 90; i++) {
          await new Promise(r => setTimeout(r, 2_000))
          const cur = await mgr.getStatus()
          if (cur.backendState === 'Running') {
            console.log('\nTailscale same-account mesh is ONLINE!\n')
            printStatus(cur)
            await mgr.stop()
            return
          }
        }
      }
      await mgr.stop()
      return
    }

    if (action === 'logout') {
      updateStoredConfig({ tsnetEnabled: false })
      const remote = await callLocalHubAdmin<TsnetStatusSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'POST',
        pathname: '/v1/tsnet/logout',
      })
      if (remote) {
        printStatus(remote)
        return
      }
      const mgr = new TsnetManager({ hubName: cfg.name, hubPort: cfg.port, autoStart: false })
      const st = await mgr.logout()
      await mgr.stop()
      printStatus(st)
      return
    }

    if (action === 'allow') {
      const subAction = args[2] ?? 'list'
      const currentEntries: TailscaleAllowlistEntry[] = normalizeTailscaleAllowlist(cfg.tailscaleAllowlist) ?? []
      const printAllowlist = (entries: TailscaleAllowlistEntry[]) => {
        if (entries.length === 0) {
          console.log('Tailscale Allowlist: (empty — only same-account owner peers are permitted)')
          return
        }
        console.log('Tailscale Allowlist:')
        for (const e of entries) {
          const subject = e.subject ?? `tailscale:${e.loginName}`
          const labelPart = e.label ? ` (${e.label})` : ''
          console.log(`  - ${e.loginName}${labelPart}  role=${e.role}  subject=${subject}`)
        }
      }

      if (subAction === 'list') {
        const remote = await callLocalHubAdmin<{ entries: TailscaleAllowlistEntry[] }>({
          port: cfg.port,
          expectedFp: tls.fingerprint,
          token: cfg.token,
          method: 'GET',
          pathname: '/v1/tsnet/allowlist',
        })
        printAllowlist(remote?.entries ?? currentEntries)
        return
      }

      if (subAction === 'add') {
        const rawLogin = args[3]?.trim()
        if (!rawLogin || rawLogin.startsWith('--')) {
          console.error(
            'Usage: lework tsnet allow add <tailscale-login> [--role family_member|member|viewer] [--label <name>] [--subject <subject>]',
          )
          process.exit(1)
        }
        const loginName = normalizeTailscaleLoginName(rawLogin)
        const roleFlag = parseStringFlag(args, '--role') ?? 'family_member'
        if (roleFlag !== 'family_member' && roleFlag !== 'member' && roleFlag !== 'viewer') {
          console.error(
            `Invalid --role "${roleFlag}". Allowlist only permits restricted roles: family_member, member, viewer (owner is forbidden).`,
          )
          process.exit(1)
        }
        const labelFlag = parseStringFlag(args, '--label')?.trim()
        const subjectFlag = parseStringFlag(args, '--subject')?.trim()
        const nextEntries = [
          ...currentEntries.filter(e => e.loginName !== loginName),
          {
            loginName,
            role: roleFlag as RestrictedViewerRole,
            ...(labelFlag ? { label: labelFlag.slice(0, 64) } : {}),
            ...(subjectFlag && subjectFlag !== 'owner' ? { subject: subjectFlag.slice(0, 160) } : {}),
          },
        ]
        updateStoredConfig({ tailscaleAllowlist: nextEntries })
        const remote = await callLocalHubAdmin<{ ok: boolean; entries: TailscaleAllowlistEntry[] }>({
          port: cfg.port,
          expectedFp: tls.fingerprint,
          token: cfg.token,
          method: 'POST',
          pathname: '/v1/tsnet/allowlist',
          body: { entries: nextEntries },
        })
        console.log(
          remote?.ok
            ? `Added ${loginName} (${roleFlag}) and synced live to running hubd.`
            : `Added ${loginName} (${roleFlag}) to config.json (hubd offline; takes effect on next start).`,
        )
        printAllowlist(remote?.entries ?? nextEntries)
        return
      }

      if (subAction === 'remove' || subAction === 'rm') {
        const rawLogin = args[3]?.trim()
        if (!rawLogin || rawLogin.startsWith('--')) {
          console.error('Usage: lework tsnet allow remove <tailscale-login>')
          process.exit(1)
        }
        const loginName = normalizeTailscaleLoginName(rawLogin)
        const nextEntries = currentEntries.filter(e => e.loginName !== loginName)
        if (nextEntries.length === currentEntries.length) {
          console.log(`"${loginName}" was not in the Tailscale allowlist.`)
          return
        }
        updateStoredConfig({ tailscaleAllowlist: nextEntries.length > 0 ? nextEntries : undefined })
        const remote = await callLocalHubAdmin<{ ok: boolean; entries: TailscaleAllowlistEntry[] }>({
          port: cfg.port,
          expectedFp: tls.fingerprint,
          token: cfg.token,
          method: 'POST',
          pathname: '/v1/tsnet/allowlist',
          body: { entries: nextEntries },
        })
        console.log(
          remote?.ok
            ? `Removed ${loginName} and synced live to running hubd. (Also run \`lework tokens revoke\` to invalidate any existing device tokens.)`
            : `Removed ${loginName} from config.json (hubd offline).`,
        )
        printAllowlist(remote?.entries ?? nextEntries)
        return
      }

      console.log('Usage: lework tsnet allow <list|add|remove> ...')
      process.exit(1)
    }

    console.log('Usage: hub tsnet <status|login|logout|allow> [--control-url <url>] [--auth-key <key>]')
    process.exit(1)
  }

  if (sub === 'notify') {
    const action = args[1] ?? 'status'
    const secret = parseStringFlag(args, '--secret')
    const customName = parseStringFlag(args, '--name')
    const apiBaseUrl = parseStringFlag(args, '--api-base')
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })

    const createOfflineService = () =>
      new NotificationService({
        store: new NotificationStore({ legacy: cfg.notifications }),
        getHubInfo: () => ({
          id: cfg.hubId,
          name: cfg.name,
          role: cfg.role,
          platform: detectPlatform(),
          version: HUB_VERSION,
        }),
        getSessionMeta: () => undefined,
        getActiveSubscriberCount: () => 0,
      })

    const printSnapshot = (snap: NotificationConfigSnapshot) => {
      const s = snap.settings
      console.log(`Notification Center: ${s.enabled ? 'ENABLED' : 'DISABLED'}`)
      console.log(`  Client OS Push     : ${s.clientPushEnabled ? 'ON' : 'OFF'} (${snap.connectedClientCount} connected client(s))`)
      console.log(`  Host Session Watch : ${s.watchHostSessions ? 'ON' : 'OFF'} (${snap.activeWatchedHostSessions} active watched)`)
      console.log(`  Events             : ${s.events.length > 0 ? s.events.join(', ') : '(none)'}`)
      console.log(`  Approval Grace     : ${s.approvalDelayMs}ms (1500ms when unsubscribed/offline)`)
      console.log(`  Min Turn Duration  : ${s.minTurnDurationMs}ms`)
      if (snap.channels.length === 0) {
        console.log('  External Channels  : (none)')
        console.log('    Add Feishu   : lework notify add feishu <webhookUrl> [--name 飞书群] [--secret <SEC>]')
        console.log('    Add WeCom    : lework notify add wecom <webhookUrl> [--name 企业微信]')
        console.log('    Add Telegram : lework notify add telegram <botToken> <chatId> [--name Telegram]')
        console.log('    Add Bark     : lework notify add bark https://api.day.app/<KEY> [--name Bark]')
        console.log('    Add Webhook  : lework notify add webhook <https://...> [--name Webhook] [--secret <SEC>]')
      } else {
        console.log(`  External Channels  : ${snap.channels.length}`)
        for (const ch of snap.channels) {
          const last = ch.lastDelivery
            ? ` | last: ${ch.lastDelivery.ok ? 'OK' : `ERR(${ch.lastDelivery.error ?? 'failed'})`}`
            : ''
          console.log(`    - [${ch.enabled ? 'ON ' : 'OFF'}] ${ch.id} (${ch.type}) ${ch.name} -> ${ch.endpointPreview}${last}`)
        }
      }
    }

    // A timeout may mean the Hub already sent the test or saved the channel.
    // Only perform the operation offline when there was no connection at all.
    async function callNotificationAdmin<T>(options: LocalHubAdminRequestOptions): Promise<T | null> {
      const result = await callLocalHubAdminDetailed<T>({ timeoutMs: 12_000, ...options })
      if (result.ok) return result.data
      if (result.reason === 'connection_refused') return null
      throw new Error(`主机未确认通知操作（${result.error ?? result.reason}），请先检查通知设置。`)
    }

    if (action === 'status') {
      const liveSnap = await callNotificationAdmin<NotificationConfigSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'GET',
        pathname: '/v1/notify/config',
      })
      printSnapshot(liveSnap ?? createOfflineService().getSnapshot())
      return
    }

    if (action === 'enable' || action === 'disable') {
      const patch: NotificationSettingsPatch = { enabled: action === 'enable' }
      const liveSnap = await callNotificationAdmin<NotificationConfigSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'POST',
        pathname: '/v1/notify/settings',
        body: patch,
      })
      const snap = liveSnap ?? createOfflineService().updateSettings(patch)
      console.log(`Notification Center ${snap.settings.enabled ? 'enabled' : 'disabled'}.`)
      return
    }

    const isShorthandType =
      action === 'feishu' || action === 'wecom' || action === 'telegram' || action === 'bark' || action === 'webhook'
    if (action === 'add' || isShorthandType) {
      const typeArg = (isShorthandType ? action : args[2]) as NotificationChannelType | undefined
      const argOffset = isShorthandType ? 2 : 3
      const supportedTypes = new Set<string>(['feishu', 'wecom', 'telegram', 'bark', 'webhook'])
      if (!typeArg || !supportedTypes.has(typeArg)) {
        console.error(
          'Usage: lework notify add <feishu|wecom|telegram|bark|webhook> <url|botToken> [chatId] [--name N] [--secret S]',
        )
        process.exit(1)
      }

      const defaultLabels: Record<NotificationChannelType, string> = {
        feishu: '飞书机器人',
        wecom: '企业微信机器人',
        telegram: 'Telegram Bot',
        bark: 'Bark',
        webhook: '自定义 Webhook',
      }

      let channelInput: NotificationChannelInput
      if (typeArg === 'telegram') {
        const botToken = args[argOffset]?.trim()
        const chatId = args[argOffset + 1]?.trim()
        if (!botToken || !chatId) {
          console.error('Usage: lework notify add telegram <botToken> <chatId> [--name N] [--api-base URL]')
          process.exit(1)
        }
        channelInput = {
          name: customName ?? defaultLabels.telegram,
          type: 'telegram',
          enabled: true,
          botToken,
          chatId,
          ...(apiBaseUrl ? { apiBaseUrl } : {}),
        }
      } else {
        const targetUrl = args[argOffset]?.trim()
        if (!targetUrl || !/^https?:\/\//i.test(targetUrl)) {
          console.error(`Usage: lework notify add ${typeArg} <https://...> [--name N] [--secret S]`)
          process.exit(1)
        }
        channelInput = {
          name: customName ?? defaultLabels[typeArg],
          type: typeArg,
          enabled: true,
          url: targetUrl,
          ...(secret ? { secret } : {}),
        }
      }

      try {
        const liveRes = await callNotificationAdmin<{
          channel?: { id: string; name: string; type: string }
          error?: string
        }>({
          port: cfg.port,
          expectedFp: tls.fingerprint,
          token: cfg.token,
          method: 'POST',
          pathname: '/v1/notify/channels',
          body: channelInput,
        })
        if (liveRes?.error) {
          throw new Error(liveRes.error)
        }
        const saved = liveRes?.channel ?? createOfflineService().upsertChannel(channelInput).channel
        console.log(`Saved ${saved.type} channel "${saved.name}" (id=${saved.id}). Run 'lework notify test ${saved.id}' to verify.`)
      } catch (err) {
        console.error(`Failed to save notification channel: ${err instanceof Error ? err.message : String(err)}`)
        process.exit(1)
      }
      return
    }

    if (action === 'remove' || action === 'rm') {
      const channelId = args[2]?.trim()
      if (!channelId) {
        console.error('Usage: lework notify remove <channelId>')
        process.exit(1)
      }
      const liveSnap = await callNotificationAdmin<NotificationConfigSnapshot>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'DELETE',
        pathname: `/v1/notify/channels/${encodeURIComponent(channelId)}`,
      })
      if (!liveSnap) {
        createOfflineService().removeChannel(channelId)
      }
      console.log(`Removed notification channel: ${channelId}`)
      return
    }

    if (action === 'test') {
      const channelId = args[2]?.trim() || undefined
      const liveRes = await callNotificationAdmin<NotificationTestResult>({
        port: cfg.port,
        expectedFp: tls.fingerprint,
        token: cfg.token,
        method: 'POST',
        pathname: '/v1/notify/test',
        body: channelId ? { channelId } : {},
      })
      const res = liveRes ?? (await createOfflineService().sendTest({ channelId }))
      for (const item of res.results) {
        const badge = item.ok ? 'OK  ' : 'FAIL'
        console.log(`  [${badge}] ${item.targetName} (${item.targetType}): ${item.ok ? (item.detail ?? 'delivered') : (item.error ?? 'failed')}`)
      }
      if (res.ok) {
        console.log(`Test notification delivered (${res.deliveredCount}/${res.results.length}).`)
      } else {
        console.error(res.results.length === 0 ? 'No active notification targets configured or connected.' : 'One or more notification targets failed.')
        process.exit(1)
      }
      return
    }

    console.log(
      'Usage: lework notify <status | enable | disable | add <feishu|wecom|telegram|bark|webhook> ... | remove <id> | test [id]>',
    )
    process.exit(1)
  }

  if (sub === 'token') {
    // hub token rotate — invalidates the static access token (all paired phones must re-pair)
    if (args[1] !== 'rotate') {
      console.log('Usage: hub token rotate')
      process.exit(1)
    }
    const cfgPath = path.join(defaultDataDir(), 'config.json')
    const stored = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as Record<string, unknown>
    stored.token = crypto.randomBytes(24).toString('base64url')
    fs.writeFileSync(cfgPath, JSON.stringify(stored, null, 2) + '\n', { mode: 0o600 })
    fs.chmodSync(cfgPath, 0o600)
    console.log('Access token rotated. Restart hubd, then run `hub pair` to re-pair your phone.')
    return
  }

  if (sub === 'tokens') {
    // hub tokens [list] | revoke <kid> | revoke-all   — OAuth-issued device tokens
    const store = new IssuedTokenStore()
    const action = args[1] ?? 'list'
    if (action === 'list') {
      const rows = store.list()
      if (rows.length === 0) console.log('No issued device tokens.')
      for (const r of rows) {
        console.log(
          `  ${r.kid}  [${r.role ?? 'owner'}]  ${r.name} (${r.sub})  issued ${new Date(r.issuedAt).toISOString()}  expires ${new Date(r.expiresAt).toISOString()}`,
        )
      }
      return
    }
    if (action === 'revoke' && args[2]) {
      console.log(store.revoke(args[2]) ? `Revoked ${args[2]}` : `No token with kid ${args[2]}`)
      return
    }
    if (action === 'revoke-all') {
      console.log(`Revoked ${store.revokeAll()} token(s).`)
      return
    }
    console.log('Usage: hub tokens [list | revoke <kid> | revoke-all]')
    process.exit(1)
  }

  if (sub === 'slave-token') {
    const tls = loadOrCreateHubTls({ commonName: `lework-${cfg.hubId}` })
    console.log('On the slave machine run:')
    console.log(
      `  LEWORK_JOIN_TOKEN=${cfg.slaveJoinToken} hub join wss://<this-host>:${cfg.port}/v1/slave-ws --fingerprint ${tls.fingerprint}`,
    )
    return
  }

  if (sub === 'config') {
    const action = args[1] ?? 'show'
    if (action === 'show') {
      console.log(`Config File : ${path.join(defaultDataDir(), 'config.json')}`)
      console.log(`  Hub ID    : ${cfg.hubId}`)
      console.log(`  Name      : ${cfg.name}`)
      console.log(`  Role      : ${cfg.role}`)
      console.log(`  Listen    : ${cfg.host}:${cfg.port}`)
      console.log(`  Tailscale : ${cfg.tsnetEnabled ? 'enabled' : 'disabled'}${cfg.tsnetControlUrl ? ` (${cfg.tsnetControlUrl})` : ''}`)
      console.log('  Workspaces:')
      for (const w of cfg.workspaceRoots) {
        console.log(`    - ${w}`)
      }
      if (cfg.projects?.length) {
        console.log('  Projects:')
        for (const p of cfg.projects) console.log(`    - ${p}`)
      }
      if (cfg.relayUrls?.length) {
        console.log('  Relays:')
        for (const r of cfg.relayUrls) console.log(`    - ${r}`)
      }
      return
    }
    if (action === 'set-name') {
      const nextName = args.slice(2).join(' ').trim()
      if (!nextName) {
        console.error('Usage: lework config set-name <display-name>')
        process.exit(1)
      }
      updateStoredConfig({ name: nextName })
      console.log(`Updated host display name to "${nextName}". Restart hubd if running.`)
      return
    }
    if (action === 'add-workspace') {
      const rawDir = args[2]?.trim()
      if (!rawDir) {
        console.error('Usage: lework config add-workspace <directory>')
        process.exit(1)
      }
      const absDir = path.resolve(rawDir)
      if (!fs.existsSync(absDir) || !fs.statSync(absDir).isDirectory()) {
        console.error(`Directory does not exist: ${absDir}`)
        process.exit(1)
      }
      const realDir = fs.realpathSync(absDir)
      const nextRoots = [...new Set([...cfg.workspaceRoots, realDir])]
      updateStoredConfig({ workspaceRoots: nextRoots })
      console.log(`Added workspace root: ${realDir}`)
      return
    }
    if (action === 'remove-workspace') {
      const rawDir = args[2]?.trim()
      if (!rawDir) {
        console.error('Usage: lework config remove-workspace <directory>')
        process.exit(1)
      }
      const absDir = path.resolve(rawDir)
      const realDir = fs.existsSync(absDir) ? fs.realpathSync(absDir) : absDir
      const nextRoots = cfg.workspaceRoots.filter(w => w !== absDir && w !== realDir)
      updateStoredConfig({ workspaceRoots: nextRoots })
      console.log(`Removed workspace root: ${realDir}`)
      return
    }
    if (action === 'add-project') {
      const rawDir = args[2]?.trim()
      if (!rawDir) {
        console.error('Usage: lework config add-project <directory>')
        process.exit(1)
      }
      const absDir = path.resolve(rawDir)
      if (!fs.existsSync(absDir) || !fs.statSync(absDir).isDirectory()) {
        console.error(`Directory does not exist: ${absDir}`)
        process.exit(1)
      }
      const realDir = fs.realpathSync(absDir)
      const nextProjects = [...new Set([...(cfg.projects ?? []), realDir])]
      updateStoredConfig({ projects: nextProjects })
      console.log(`Added project directory: ${realDir}`)
      return
    }
    if (action === 'remove-project') {
      const rawDir = args[2]?.trim()
      if (!rawDir) {
        console.error('Usage: lework config remove-project <directory>')
        process.exit(1)
      }
      const absDir = path.resolve(rawDir)
      const realDir = fs.existsSync(absDir) ? fs.realpathSync(absDir) : absDir
      const nextProjects = (cfg.projects ?? []).filter(w => w !== absDir && w !== realDir)
      updateStoredConfig({ projects: nextProjects })
      console.log(`Removed project directory: ${realDir}`)
      return
    }
    if (action === 'add-relay') {
      const rawUrl = args[2]?.trim()
      if (!rawUrl || !/^https?:\/\//i.test(rawUrl)) {
        console.error('Usage: lework config add-relay <https://host:port>')
        process.exit(1)
      }
      const normalized = rawUrl.replace(/^http:\/\//i, 'https://').replace(/\/+$/, '')
      const nextRelays = [...new Set([...(cfg.relayUrls ?? []), normalized])]
      updateStoredConfig({ relayUrls: nextRelays })
      console.log(`Added relay endpoint: ${normalized}`)
      return
    }
    if (action === 'clear-relays') {
      updateStoredConfig({ relayUrls: [] })
      console.log('Cleared custom relay endpoints.')
      return
    }
    console.log(
      'Usage: lework config <show | set-name <name> | add-workspace <dir> | remove-workspace <dir> | add-project <dir> | remove-project <dir> | add-relay <https://...> | clear-relays>',
    )
    process.exit(1)
  }

  if (sub === 'runtime') {
    const action = args[1] ?? 'status'
    const layout = resolveRuntimeLayout()
    const ctx = detectRuntimeContext()

    if (action === 'status') {
      const currentTarget = (() => {
        try {
          return fs.realpathSync(layout.currentLink)
        } catch {
          return null
        }
      })()
      const previousTarget = (() => {
        try {
          return fs.realpathSync(layout.previousLink)
        } catch {
          return null
        }
      })()
      const currentManifest = currentTarget ? readReleaseManifest(currentTarget) : null
      const policy = readUpdatePolicy(layout.policyFile)
      const persisted = readPersistedUpdateStatus(layout.statusFile)
      console.log(`Lework Hub Runtime (${ctx.runtimeMode})`)
      console.log(`  Runtime Dir : ${layout.runtimeDir}`)
      console.log(`  Current     : ${currentTarget ? `${currentTarget}${currentManifest ? ` (v${currentManifest.version})` : ''}` : '(not installed)'}`)
      console.log(`  Previous    : ${previousTarget ?? '(none)'}`)
      console.log(`  Supervised  : ${ctx.supervised ? 'yes' : 'no'}`)
      console.log(`  RemoteUpd   : ${ctx.supported ? 'enabled' : `disabled (${ctx.unsupportedReason ?? 'unmanaged'})`}`)
      console.log(`  AutoOnIdle  : ${policy.autoUpdateOnIdle ? 'enabled' : 'disabled'}`)
      if (persisted?.phase) {
        console.log(`  Last Phase  : ${persisted.phase}${persisted.message ? ` — ${persisted.message}` : ''}`)
      }
      return
    }

    if (action === 'install' || action === 'upgrade') {
      const {
        defaultFetchChecksums,
        defaultFetchLatestRelease,
        installHubBundleIntoRuntime,
        parseSha256Sums,
      } = await import('./updates/manager.ts')
      const bundleArg = parseStringFlag(args, '--bundle')
      const localPack = args.includes('--local')
      const skipService = args.includes('--no-service')
      let archivePath = bundleArg ? path.resolve(bundleArg) : ''
      let expectedVersion: string | undefined
      let expectedSha256: string | undefined
      let cleanupArchive = false

      if (localPack) {
        const packScript = path.join(repoRoot, 'scripts', 'package-hub-bundle.mjs')
        if (!fs.existsSync(packScript)) {
          console.error(`Error: --local requires source checkout with ${packScript}`)
          process.exit(1)
        }
        const tmpOut = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-local-pack-'))
        const packRes = spawnSync(process.execPath, [packScript, '--current', '--out-dir', tmpOut, '--json'], {
          cwd: repoRoot,
          encoding: 'utf8',
          stdio: ['ignore', 'pipe', 'inherit'],
        })
        if (packRes.status !== 0) {
          fs.rmSync(tmpOut, { recursive: true, force: true })
          process.exit(packRes.status ?? 1)
        }
        const parsed = JSON.parse(packRes.stdout) as { artifacts?: Array<{ archivePath: string; sha256: string; version: string }> }
        const art = parsed.artifacts?.[0]
        if (!art) {
          fs.rmSync(tmpOut, { recursive: true, force: true })
          console.error('Error: Failed to locate packed local bundle.')
          process.exit(1)
        }
        archivePath = art.archivePath
        expectedSha256 = art.sha256
        expectedVersion = art.version
        cleanupArchive = true
      } else if (!archivePath) {
        console.log(`==> Checking latest Lework Hub release for ${process.platform}/${process.arch}...`)
        const release = await defaultFetchLatestRelease(process.platform, process.arch)
        if (!release || !release.asset) {
          console.error(
            `Error: No prebuilt Hub release bundle found for ${process.platform}/${process.arch}. ` +
              `Pass --bundle <tar.gz> or run from source checkout with --local.`,
          )
          process.exit(1)
        }
        expectedVersion = release.version
        expectedSha256 = release.asset.sha256
        if (!expectedSha256 && release.checksumsUrl) {
          const sums = await defaultFetchChecksums(release.checksumsUrl)
          expectedSha256 = parseSha256Sums(sums, release.asset.name)
        }
        if (!expectedSha256) {
          console.error(`Error: Missing SHA-256 checksum for ${release.asset.name}; refusing unverified install.`)
          process.exit(1)
        }
        const dlPath = path.join(os.tmpdir(), `lework-runtime-${release.version}-${Date.now()}.tar.gz`)
        console.log(`==> Downloading ${release.asset.name}...`)
        const dlRes = spawnSync('curl', ['-fsSL', '-o', dlPath, release.asset.downloadUrl], { stdio: 'inherit' })
        if (dlRes.status !== 0) {
          fs.rmSync(dlPath, { force: true })
          console.error('Error: Failed to download Hub release bundle.')
          process.exit(dlRes.status ?? 1)
        }
        archivePath = dlPath
        cleanupArchive = true
      }

      try {
        const installed = await installHubBundleIntoRuntime({
          archivePath,
          runtimeDir: layout.runtimeDir,
          expectedVersion,
          expectedSha256,
        })
        ensureUserCliLinks(layout.runtimeDir)
        console.log(`==> Installed managed Hub runtime v${installed.version}`)
        console.log(`    Release : ${installed.releaseDir}`)
        console.log(`    Launcher: ${installed.launcherScript}`)
        if (!skipService) {
          const svcRes = spawnSync(
            process.execPath,
            [path.join(installed.releaseDir, 'hub', 'bin', 'hub.js'), 'service', 'install', '--managed', '--role', roleOverride ?? cfg.role],
            { stdio: 'inherit', env: { ...process.env, LEWORK_RUNTIME_DIR: layout.runtimeDir } },
          )
          if (svcRes.status !== 0) {
            console.error(
              'Error: Service install/restart failed. Run `lework service install --managed` manually after checking launchd/systemd status.',
            )
            process.exit(svcRes.status ?? 1)
          }
        }
      } finally {
        if (cleanupArchive && archivePath) {
          fs.rmSync(archivePath, { force: true })
        }
      }
      return
    }

    if (action === 'rollback') {
      let prevTarget: string
      try {
        prevTarget = fs.realpathSync(layout.previousLink)
      } catch {
        console.error('No previous Hub runtime release found to roll back to.')
        process.exit(1)
      }
      if (!fs.existsSync(prevTarget)) {
        console.error(`Previous release directory does not exist: ${prevTarget}`)
        process.exit(1)
      }
      atomicSymlink(prevTarget, layout.currentLink)
      ensureUserCliLinks(layout.runtimeDir)
      const manifest = readReleaseManifest(prevTarget)
      console.log(`Rolled back current Hub runtime -> ${prevTarget}${manifest ? ` (v${manifest.version})` : ''}`)
      console.log('Run `lework service restart` to apply the rolled-back release.')
      return
    }

    console.log('Usage: lework runtime <status | install [--bundle <tar.gz> | --local] [--no-service] | upgrade | rollback>')
    process.exit(1)
  }

  if (sub === 'service') {
    const action = args[1] ?? 'status'
    const role: 'master' | 'slave' | 'standalone' = roleOverride ?? cfg.role
    const runtimeLayout = resolveRuntimeLayout()
    const forceSource = args.includes('--source')
    const forceManaged = args.includes('--managed')
    const hasManagedRuntime =
      fs.existsSync(runtimeLayout.launcherScript) && fs.existsSync(runtimeLayout.currentLink)
    const useManaged = !forceSource && (forceManaged || hasManagedRuntime)
    if (forceManaged && !hasManagedRuntime) {
      console.error(
        `Managed runtime not found at ${runtimeLayout.runtimeDir}. Run 'lework runtime install' (or 'lework runtime install --local') first.`,
      )
      process.exit(1)
    }
    const desc = generateServiceDescriptor({
      role,
      repoRoot,
      ...(useManaged ? { managedRuntimeDir: runtimeLayout.runtimeDir } : {}),
    })

    if (desc.platform === 'linux') {
      const unit = desc.unitOrLabel
      const runSysctl = (sysArgs: string[], inherit = true) =>
        spawnSync('systemctl', ['--user', ...sysArgs], {
          stdio: inherit ? 'inherit' : 'pipe',
          encoding: 'utf8',
        })

      if (action === 'install') {
        fs.mkdirSync(path.dirname(desc.pathHint), { recursive: true, mode: 0o755 })
        fs.writeFileSync(desc.pathHint, desc.content, { mode: 0o644 })
        console.log(`Wrote systemd user service: ${desc.pathHint}`)
        runSysctl(['daemon-reload'])
        const en = runSysctl(['enable', '--now', unit])
        if (en.status !== 0) {
          console.error(`Failed to enable/start ${unit}. Check 'systemctl --user status ${unit}'.`)
          process.exit(en.status ?? 1)
        }
        const user = os.userInfo().username
        const linger = spawnSync('loginctl', ['show-user', user, '-p', 'Linger', '--value'], {
          encoding: 'utf8',
        })
        if (linger.stdout?.trim() !== 'yes') {
          const tryEnable = spawnSync('loginctl', ['enable-linger', user], { encoding: 'utf8' })
          if (tryEnable.status === 0) {
            console.log(`Enabled systemd linger for "${user}" (hubd will keep running after SSH logout).`)
          } else {
            console.log(
              `\nTip: To keep hubd running after SSH logout on this Linux Devbox, run:\n  sudo loginctl enable-linger ${user}`,
            )
          }
        }
        console.log(`Lework background service (${unit}) is installed and running.`)
        return
      }
      if (action === 'uninstall') {
        runSysctl(['disable', '--now', unit], false)
        if (fs.existsSync(desc.pathHint)) fs.unlinkSync(desc.pathHint)
        runSysctl(['daemon-reload'], false)
        console.log(`Removed systemd user service: ${unit}`)
        return
      }
      if (action === 'start' || action === 'stop' || action === 'restart' || action === 'status') {
        const extra = action === 'status' ? ['--no-pager'] : []
        const res = runSysctl([action, unit, ...extra])
        process.exit(res.status ?? 0)
      }
      if (action === 'logs') {
        const follow = !args.includes('--no-follow')
        const jArgs = ['--user', '-u', unit, '-n', '80', ...(follow ? ['-f'] : ['--no-pager'])]
        const child = spawn('journalctl', jArgs, { stdio: 'inherit' })
        await new Promise<void>(resolve => child.on('exit', () => resolve()))
        return
      }
    } else if (desc.platform === 'darwin') {
      const label = desc.unitOrLabel
      const uid = typeof process.getuid === 'function' ? process.getuid() : 501
      const domain = `gui/${uid}`

      if (action === 'install') {
        const res = await installDarwinLaunchAgent({
          domain,
          label,
          plistPath: desc.pathHint,
          plistContent: desc.content,
        })
        if (!res.ok) {
          console.error(res.error ?? `Failed to install macOS LaunchAgent: ${label}`)
          process.exit(1)
        }
        if (res.mode === 'cutover') {
          console.log(
            `Updated macOS LaunchAgent plist (${desc.pathHint}) and scheduled detached cutover (${res.cutoverLabel}) so the active Hub session can finish cleanly.`,
          )
          console.log(`  Cutover log: ${res.cutoverLogPath}`)
          return
        }
        const pidSuffix = res.pid ? ` (pid ${res.pid})` : ''
        console.log(`Installed and started macOS LaunchAgent: ${label}${pidSuffix}`)
        return
      }
      if (action === 'uninstall') {
        spawnSync('launchctl', ['bootout', `${domain}/${label}`], { stdio: 'ignore' })
        if (fs.existsSync(desc.pathHint)) fs.unlinkSync(desc.pathHint)
        console.log(`Uninstalled macOS LaunchAgent: ${label}`)
        return
      }
      if (action === 'start' || action === 'restart') {
        const res = await restartDarwinLaunchAgent({
          domain,
          label,
          plistPath: desc.pathHint,
        })
        if (!res.ok) {
          console.error(res.error ?? `Failed to ${action} macOS LaunchAgent: ${label}`)
          process.exit(1)
        }
        if (res.mode === 'cutover') {
          console.log(
            `Scheduled detached ${action} (${res.cutoverLabel}) for ${label} so the active Hub session can finish cleanly.`,
          )
          console.log(`  Cutover log: ${res.cutoverLogPath}`)
          return
        }
        const pidSuffix = res.pid ? ` (pid ${res.pid})` : ''
        console.log(`Started macOS LaunchAgent: ${label}${pidSuffix}`)
        return
      }
      if (action === 'stop') {
        const res = spawnSync('launchctl', ['kill', 'SIGTERM', `${domain}/${label}`], { stdio: 'inherit' })
        process.exit(res.status ?? 0)
      }
      if (action === 'status') {
        const res = spawnSync('launchctl', ['print', `${domain}/${label}`], { stdio: 'inherit' })
        process.exit(res.status ?? 0)
      }
      if (action === 'logs') {
        const logFile = path.join(os.homedir(), 'Library', 'Logs', `${label}.log`)
        const errFile = path.join(os.homedir(), 'Library', 'Logs', `${label}.err.log`)
        const files = [logFile, errFile].filter(f => fs.existsSync(f))
        if (files.length === 0) {
          console.log(`No log files found yet at ${logFile}`)
          return
        }
        const follow = !args.includes('--no-follow')
        const child = spawn('tail', ['-n', '80', ...(follow ? ['-f'] : []), ...files], { stdio: 'inherit' })
        await new Promise<void>(resolve => child.on('exit', () => resolve()))
        return
      }
    }

    console.log('Usage: lework service <install|uninstall|start|stop|restart|status|logs> [--role master|slave]')
    process.exit(1)
  }

  if (sub === 'service-config') {
    const role: 'master' | 'slave' | 'standalone' = cfg.role
    const runtimeLayout = resolveRuntimeLayout()
    const hasManagedRuntime =
      !args.includes('--source') &&
      fs.existsSync(runtimeLayout.launcherScript) &&
      fs.existsSync(runtimeLayout.currentLink)
    const desc = generateServiceDescriptor({
      role,
      repoRoot,
      ...(hasManagedRuntime ? { managedRuntimeDir: runtimeLayout.runtimeDir } : {}),
    })
    console.log(`# Target path (${desc.platform}): ${desc.pathHint}\n`)
    console.log(desc.content)
    return
  }

  if (sub === 'join') {
    const masterUrl = args[1]
    const fpIdx = args.indexOf('--fingerprint')
    const expectedFp = fpIdx >= 0 ? (args[fpIdx + 1] ?? '').toLowerCase().replace(/[^0-9a-f]/g, '') : ''
    const token = process.env.LEWORK_JOIN_TOKEN ?? ''
    if (!masterUrl || !masterUrl.startsWith('wss://') || expectedFp.length !== 64 || !token) {
      console.error(
        'Usage: LEWORK_JOIN_TOKEN=<join-token> hub join <wss://master-host:64450/v1/slave-ws> --fingerprint <sha256>\n' +
          '       (run `hub slave-token` on the master to get both values)',
      )
      process.exit(1)
    }
    const HubServer = await loadHubServer()
    const server = new HubServer({ config: cfg })
    const status = await server.buildStatus()
    const s0 = status.slaves[0]!
    const selfSlave = { id: s0.id, name: s0.name, platform: s0.platform, engines: s0.engines }
    // Self-signed master certificate: CA validation is replaced by fingerprint pinning, and the
    // join token is only sent after the pinned fingerprint has been verified.
    const ws = new WebSocket(masterUrl, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      ws.once('upgrade', res => {
        const sock = res.socket as import('node:tls').TLSSocket
        const raw = sock.getPeerCertificate?.()?.raw
        const fp = raw ? crypto.createHash('sha256').update(raw).digest('hex') : ''
        if (fp !== expectedFp) {
          ws.terminate()
          reject(new Error(`Master certificate fingerprint mismatch (got ${fp || 'none'})`))
        }
      })
      ws.once('open', () => {
        ws.send(JSON.stringify({ token, slave: selfSlave }))
      })
      ws.once('message', raw => {
        console.log(`Registered Slave ${selfSlave.id} with Master: ${String(raw)}`)
        resolve()
      })
      ws.once('error', reject)
    })
    ws.close()
    return
  }

  if (sub === 'automations') {
    const action = args[1] ?? 'list'
    const store = new AutomationStore()
    if (action === 'list') {
      const items = store.listAutomations()
      if (items.length === 0) {
        console.log('暂无定时任务。请在 Lework 客户端中创建，或检查 ~/.lework/automations.json。')
        return
      }
      const hostTz = getHostTimezone()
      console.log(`定时任务列表 (${items.length} 项，待查看 ${store.countInbox()} 条，主机时区 ${hostTz}):`)
      for (const item of items) {
        const stateTag = item.enabled ? 'ENABLED ' : 'PAUSED  '
        const schedBase = describeScheduleHumanZh(item.schedule)
        const schedTz = item.schedule.timezone?.trim()
        const sched = schedTz && schedTz !== hostTz ? `${schedBase} (${schedTz})` : schedBase
        const nextStr = item.nextRunAt ? new Date(item.nextRunAt).toLocaleString() : '—'
        console.log(`  [${stateTag}] ${item.id} · ${item.name}`)
        console.log(`              周期: ${sched} · 下次: ${nextStr} · 目录: ${item.cwd}`)
        if (item.lastRunStatus) {
          console.log(
            `              上次: ${item.lastRunStatus}${item.lastRunSummary ? ` — ${item.lastRunSummary}` : ''}`,
          )
        }
        if (item.pausedReason) {
          console.log(`              暂停原因: ${item.pausedReason}`)
        }
      }
      return
    }
    if (action === 'runs') {
      const targetId = args[2]
      const runs = store.listRuns({ automationId: targetId, limit: 25 })
      if (runs.length === 0) {
        console.log('暂无运行记录。')
        return
      }
      for (const r of runs) {
        const reviewTag = r.needsReview ? ' [待查看]' : ''
        const time = new Date(r.startedAt).toLocaleString()
        console.log(`  ${r.id} · [${r.status}]${reviewTag} ${r.automationName} (${time})`)
        if (r.summary) console.log(`      ${r.summary}`)
      }
      return
    }
    if (action === 'pause' || action === 'resume') {
      const id = args[2]
      if (!id) {
        console.error(`Usage: lework automations ${action} <automation-id>`)
        process.exit(1)
      }
      const existing = store.getAutomation(id)
      if (!existing) {
        console.error(`Automation not found: ${id}`)
        process.exit(1)
      }
      const enabled = action === 'resume'
      store.saveAutomation({
        ...existing,
        enabled,
        ...(enabled ? { consecutiveFailures: 0, pausedReason: undefined } : {}),
        updatedAt: Date.now(),
      })
      console.log(`${enabled ? '已启用' : '已暂停'}定时任务：${existing.name} (${existing.id})`)
      return
    }
    console.log('Usage: lework automations <list|runs [id]|pause <id>|resume <id>>')
    process.exit(1)
  }

  console.log(
    'Usage: lework <serve|service|runtime|config|status|clients|engines|slaves|pair|tsnet|notify|automations|install-cli|token rotate|tokens|slave-token|join|service-config> [--role master|slave] [--port N]',
  )
}

void main()
