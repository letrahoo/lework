import { spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import type { HubRole, ViewerRole } from '@lework/protocol'
import type { HubBrowserConfig } from './browser/types.ts'
import type { NotificationConfig } from './notifications/notifier.ts'
import { defaultDataDir, detectPlatform } from './platform/index.ts'

export const OWNER_SUBJECT = 'owner'
export type RestrictedViewerRole = Exclude<ViewerRole, 'owner'>

const RESTRICTED_VIEWER_ROLES = new Set<string>(['family_member', 'member', 'viewer'])

export interface TailscaleAllowlistEntry {
  loginName: string
  role: RestrictedViewerRole
  label?: string
  subject?: string
}

export function normalizeTailscaleLoginName(raw: string): string {
  return raw.trim().toLowerCase()
}

export function normalizeTailscaleAllowlist(raw: unknown): TailscaleAllowlistEntry[] | undefined {
  if (!Array.isArray(raw)) return undefined
  const byLogin = new Map<string, TailscaleAllowlistEntry>()
  for (const item of raw) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) continue
    const rec = item as Record<string, unknown>
    const rawLogin = typeof rec.loginName === 'string' ? normalizeTailscaleLoginName(rec.loginName) : ''
    if (!rawLogin || rawLogin.length > 160 || /\s/.test(rawLogin)) continue
    const rawRole = typeof rec.role === 'string' ? rec.role.trim() : ''
    // SECURITY: allowlist entries may never escalate a foreign Tailscale account to `owner`.
    if (!RESTRICTED_VIEWER_ROLES.has(rawRole)) continue
    const label =
      typeof rec.label === 'string' && rec.label.trim() ? rec.label.trim().slice(0, 64) : undefined
    const rawSubject = typeof rec.subject === 'string' ? rec.subject.trim().slice(0, 160) : ''
    const subject = rawSubject && rawSubject !== OWNER_SUBJECT ? rawSubject : undefined
    byLogin.set(rawLogin, {
      loginName: rawLogin,
      role: rawRole as RestrictedViewerRole,
      ...(label ? { label } : {}),
      ...(subject ? { subject } : {}),
    })
  }
  return [...byLogin.values()]
}

function normalizeHostnameForComparison(raw: string): string {
  return raw.trim().replace(/\.local$/i, '').toLowerCase()
}

function isSerialLikeHostname(raw: string): boolean {
  const candidate = raw.trim().replace(/\.local$/i, '')
  return /^[A-Z0-9]{8,16}$/.test(candidate) && /[A-Z]/.test(candidate) && /[0-9]/.test(candidate)
}

export interface HostNameResolutionOptions {
  hostname?: string
  platform?: NodeJS.Platform
  computerName?: string
  hwModel?: string
}

function mapMacHardwareModel(rawModel?: string): string | undefined {
  const model = rawModel?.trim() ?? ''
  if (!model) return undefined
  const lower = model.toLowerCase()
  if (lower.startsWith('macbookpro')) return 'MacBook Pro'
  if (lower.startsWith('macbookair')) return 'MacBook Air'
  if (lower.startsWith('macstudio')) return 'Mac Studio'
  if (lower.startsWith('macmini')) return 'Mac mini'
  if (lower.startsWith('imac')) return 'iMac'
  if (lower.startsWith('macpro')) return 'Mac Pro'
  return undefined
}

function readDarwinCommand(bin: string, args: string[]): string | undefined {
  try {
    const res = spawnSync(bin, args, { encoding: 'utf8', timeout: 1_500 })
    if (res.status === 0) {
      const out = (res.stdout ?? '').trim()
      return out || undefined
    }
  } catch {
    // ignore command errors on restricted environments
  }
  return undefined
}

/**
 * Resolves a human-friendly default Hub name when creating a fresh config.
 * Preserves readable hostnames while replacing serial-number-like macOS hostnames
 * (e.g. MDM-assigned `AB12CD34EF`) with ComputerName or hardware model label.
 */
export function resolveDefaultHostName(opts?: HostNameResolutionOptions): string {
  const rawHost = (opts?.hostname !== undefined ? opts.hostname : os.hostname()).trim()
  const platform = opts?.platform ?? process.platform

  if (rawHost && !isSerialLikeHostname(rawHost)) {
    return rawHost
  }

  if (platform === 'darwin') {
    const shouldProbeSystem =
      process.platform === 'darwin' && opts?.computerName === undefined && opts?.hwModel === undefined

    const computerName = (
      opts?.computerName !== undefined
        ? opts.computerName
        : shouldProbeSystem
          ? readDarwinCommand('/usr/sbin/scutil', ['--get', 'ComputerName']) ?? ''
          : ''
    ).trim()
    if (computerName && !isSerialLikeHostname(computerName)) {
      return computerName
    }

    const hwModel = (
      opts?.hwModel !== undefined
        ? opts.hwModel
        : shouldProbeSystem
          ? readDarwinCommand('/usr/sbin/sysctl', ['-n', 'hw.model']) ?? ''
          : ''
    ).trim()
    const mappedModel = mapMacHardwareModel(hwModel)
    if (mappedModel) {
      return mappedModel
    }

    return 'My Mac'
  }

  return rawHost || 'Lework Hub'
}

/**
 * Resolves the effective Hub name from an optional override and persisted config.
 * Automatically migrates legacy serial-like macOS hostnames ONLY when they match
 * the current machine's raw `os.hostname()`, preserving any user-customized names.
 */
export function resolveStoredHostName(
  storedName: string | undefined,
  opts?: HostNameResolutionOptions & { overrideName?: string },
): string {
  const override = opts?.overrideName?.trim()
  if (override) {
    return override
  }

  const rawStored = typeof storedName === 'string' ? storedName : ''
  const trimmedStored = rawStored.trim()
  if (!trimmedStored) {
    return resolveDefaultHostName(opts)
  }

  if (isSerialLikeHostname(trimmedStored)) {
    const rawHost = (opts?.hostname !== undefined ? opts.hostname : os.hostname()).trim()
    const normalizedStored = normalizeHostnameForComparison(trimmedStored)
    const normalizedHost = normalizeHostnameForComparison(rawHost)

    if (normalizedHost && normalizedStored === normalizedHost) {
      const upgraded = resolveDefaultHostName({ ...opts, hostname: trimmedStored }).trim()
      if (
        upgraded &&
        !isSerialLikeHostname(upgraded) &&
        normalizeHostnameForComparison(upgraded) !== normalizedStored
      ) {
        return upgraded
      }
    }
  }

  return rawStored
}

export interface HubConfig {
  hubId: string
  name: string
  role: HubRole
  host: string
  port: number
  token: string
  workspaceRoots: string[]
  /** Explicitly registered project directories (always allowed & shown without expanding internal subdirs). */
  projects?: string[]
  relayUrls?: string[]
  masterUrl?: string
  /** Separate credential that Slaves use to register with this Master (never the admin token). */
  slaveJoinToken?: string
  /** Optional embedded Tailscale tsnet mesh configuration. */
  tsnetEnabled?: boolean
  tsnetControlUrl?: string
  /** Optional allowlist of non-owner Tailscale accounts permitted to access this Hub with restricted roles. */
  tailscaleAllowlist?: TailscaleAllowlistEntry[]
  /** Optional pluggable offline push / webhook notification configuration. */
  notifications?: NotificationConfig
  /** Optional pluggable browser capability & custom MCP providers configuration. */
  browser?: HubBrowserConfig
  cpaEndpoint: string
  cpaManagementKey?: string
  /** Trusted local filesystem plugin entry paths (loaded only from local disk config, never remote RPC). */
  plugins?: string[]
}

export function loadOrCreateConfig(
  overrides: Partial<HubConfig> = {},
  hostNameOpts?: HostNameResolutionOptions,
): HubConfig {
  const dir = defaultDataDir()
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  const cfgPath = path.join(dir, 'config.json')

  let stored: Partial<HubConfig> = {}
  if (fs.existsSync(cfgPath)) {
    try {
      stored = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as Partial<HubConfig>
    } catch {
      stored = {}
    }
  }

  const platform = detectPlatform()
  const home = os.homedir()
  const defaultRoots = [
    path.join(home, 'Projects'),
    path.join(home, 'Developer'),
    path.join(home, 'code'),
    path.join(home, 'my-projects'),
    path.join(home, 'personal'),
    path.join(home, 'work'),
  ].filter(p => {
    try {
      return fs.statSync(p).isDirectory()
    } catch {
      return false
    }
  })

  const envRelays = process.env.LEWORK_RELAY_URLS
    ?.split(',')
    .map(s => s.trim())
    .filter(Boolean)

  const fallbackRoot = process.cwd() !== home ? process.cwd() : path.join(home, 'Projects')
  const workspaceRoots = resolveStoredWorkspaceRoots(stored.workspaceRoots, {
    homeDir: home,
    defaultRoots,
    fallbackRoot,
    overrideRoots: overrides.workspaceRoots,
  })
  const cfg: HubConfig = {
    hubId: overrides.hubId ?? stored.hubId ?? `hub_${crypto.randomBytes(6).toString('hex')}`,
    name: resolveStoredHostName(stored.name, { ...hostNameOpts, overrideName: overrides.name }),
    role: overrides.role ?? stored.role ?? (platform === 'linux' ? 'master' : 'slave'),
    host: overrides.host ?? stored.host ?? '0.0.0.0',
    port: overrides.port ?? stored.port ?? Number(process.env.LEWORK_PORT ?? 64450),
    token: overrides.token ?? stored.token ?? process.env.LEWORK_TOKEN ?? crypto.randomBytes(24).toString('base64url'),
    // $HOME is never used as a default root; legacy [$HOME]-only configs auto-migrate when project roots exist.
    workspaceRoots,
    ...(normalizeStringArray(overrides.projects ?? stored.projects)
      ? { projects: normalizeStringArray(overrides.projects ?? stored.projects) }
      : {}),
    relayUrls: overrides.relayUrls ?? stored.relayUrls ?? envRelays,
    masterUrl: overrides.masterUrl ?? stored.masterUrl,
    slaveJoinToken: overrides.slaveJoinToken ?? stored.slaveJoinToken ?? crypto.randomBytes(24).toString('base64url'),
    tsnetEnabled: overrides.tsnetEnabled ?? stored.tsnetEnabled,
    tsnetControlUrl: overrides.tsnetControlUrl ?? stored.tsnetControlUrl ?? (process.env.LEWORK_TSNET_CONTROL_URL?.trim() || undefined),
    ...(normalizeTailscaleAllowlist(overrides.tailscaleAllowlist ?? stored.tailscaleAllowlist)
      ? { tailscaleAllowlist: normalizeTailscaleAllowlist(overrides.tailscaleAllowlist ?? stored.tailscaleAllowlist) }
      : {}),
    notifications: overrides.notifications ?? stored.notifications,
    browser: overrides.browser ?? stored.browser,
    cpaEndpoint: overrides.cpaEndpoint ?? stored.cpaEndpoint ?? 'http://127.0.0.1:8317',
    cpaManagementKey:
      overrides.cpaManagementKey ??
      stored.cpaManagementKey ??
      (process.env.LEWORK_CPA_MANAGEMENT_KEY?.trim() || undefined),
    ...(normalizeStringArray(overrides.plugins ?? stored.plugins)
      ? { plugins: normalizeStringArray(overrides.plugins ?? stored.plugins) }
      : {}),
  }

  try {
    fs.writeFileSync(cfgPath, JSON.stringify(cfg, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 })
    fs.chmodSync(cfgPath, 0o600)
    fs.chmodSync(dir, 0o700)
  } catch {
    // ignore if read-only in test env
  }
  return cfg
}

function normalizeStringArray(raw: unknown): string[] | undefined {
  if (!Array.isArray(raw)) return undefined
  const out: string[] = []
  for (const item of raw) {
    if (typeof item !== 'string') continue
    const trimmed = item.trim()
    if (trimmed && !out.includes(trimmed)) out.push(trimmed)
  }
  return out
}

function isSameDirectoryPath(a: string, b: string): boolean {
  const normA = path.resolve(a)
  const normB = path.resolve(b)
  if (normA === normB) return true
  try {
    return fs.realpathSync(normA) === fs.realpathSync(normB)
  } catch {
    return false
  }
}

/**
 * Resolves `workspaceRoots` while auto-migrating legacy `["$HOME"]`-only configs
 * (written by early Hub versions before project container scanning existed) to discovered
 * project container directories whenever at least one default root exists on disk.
 */
export function resolveStoredWorkspaceRoots(
  storedRoots: string[] | undefined,
  opts: {
    homeDir?: string
    defaultRoots: string[]
    fallbackRoot: string
    overrideRoots?: string[]
  },
): string[] {
  if (opts.overrideRoots) return opts.overrideRoots
  const cleaned = normalizeStringArray(storedRoots)
  if (cleaned && cleaned.length > 0) {
    const homeDir = opts.homeDir ?? os.homedir()
    const isHomeOnly = cleaned.every(entry => entry === '~' || isSameDirectoryPath(entry, homeDir))
    if (isHomeOnly && opts.defaultRoots.length > 0) {
      return [...opts.defaultRoots]
    }
    return cleaned
  }
  return opts.defaultRoots.length > 0 ? [...opts.defaultRoots] : [opts.fallbackRoot]
}

/**
 * Merges a partial patch into `~/.lework/config.json` (or custom `configFilePath`) while preserving
 * all existing keys (including keys from newer/older Hub versions).
 */
export function persistConfigPatch(
  patch: Partial<HubConfig>,
  configFilePath: string = path.join(defaultDataDir(), 'config.json'),
): void {
  const dir = path.dirname(configFilePath)
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
  let stored: Record<string, unknown> = {}
  if (fs.existsSync(configFilePath)) {
    try {
      const parsed = JSON.parse(fs.readFileSync(configFilePath, 'utf8')) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        stored = parsed as Record<string, unknown>
      }
    } catch {
      stored = {}
    }
  }
  for (const [k, v] of Object.entries(patch)) {
    if (v === undefined) {
      delete stored[k]
    } else {
      stored[k] = v
    }
  }
  fs.writeFileSync(configFilePath, JSON.stringify(stored, null, 2) + '\n', { encoding: 'utf8', mode: 0o600 })
  fs.chmodSync(configFilePath, 0o600)
  fs.chmodSync(dir, 0o700)
}
