import fs from 'node:fs'
import path from 'node:path'
import type {
  NotificationChannelType,
  NotificationEventKind,
  NotificationSettings,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import {
  ALL_NOTIFICATION_EVENTS,
  DEFAULT_NOTIFICATION_SETTINGS,
  type StoredNotificationChannel,
  type StoredNotificationConfig,
} from './types.ts'

const VALID_EVENT_SET = new Set<string>(ALL_NOTIFICATION_EVENTS)
const VALID_CHANNEL_TYPES = new Set<string>(['feishu', 'wecom', 'telegram', 'bark', 'webhook'])

function sanitizeEvents(raw: unknown, fallback: NotificationEventKind[]): NotificationEventKind[] {
  if (!Array.isArray(raw)) return [...fallback]
  const out: NotificationEventKind[] = []
  for (const item of raw) {
    if (typeof item === 'string' && VALID_EVENT_SET.has(item) && !out.includes(item as NotificationEventKind)) {
      out.push(item as NotificationEventKind)
    }
  }
  return out
}

function sanitizeSettings(raw: unknown): NotificationSettings {
  const obj = raw && typeof raw === 'object' ? (raw as Record<string, unknown>) : {}
  const approvalDelayMs =
    typeof obj.approvalDelayMs === 'number' && Number.isFinite(obj.approvalDelayMs)
      ? Math.max(0, Math.min(300_000, Math.round(obj.approvalDelayMs)))
      : DEFAULT_NOTIFICATION_SETTINGS.approvalDelayMs
  const minTurnDurationMs =
    typeof obj.minTurnDurationMs === 'number' && Number.isFinite(obj.minTurnDurationMs)
      ? Math.max(0, Math.min(3_600_000, Math.round(obj.minTurnDurationMs)))
      : DEFAULT_NOTIFICATION_SETTINGS.minTurnDurationMs

  return {
    enabled: typeof obj.enabled === 'boolean' ? obj.enabled : DEFAULT_NOTIFICATION_SETTINGS.enabled,
    clientPushEnabled:
      typeof obj.clientPushEnabled === 'boolean'
        ? obj.clientPushEnabled
        : DEFAULT_NOTIFICATION_SETTINGS.clientPushEnabled,
    events: sanitizeEvents(obj.events, DEFAULT_NOTIFICATION_SETTINGS.events),
    approvalDelayMs,
    minTurnDurationMs,
    watchHostSessions:
      typeof obj.watchHostSessions === 'boolean'
        ? obj.watchHostSessions
        : DEFAULT_NOTIFICATION_SETTINGS.watchHostSessions,
  }
}

function sanitizeChannel(raw: unknown): StoredNotificationChannel | null {
  if (!raw || typeof raw !== 'object') return null
  const obj = raw as Record<string, unknown>
  const id = typeof obj.id === 'string' ? obj.id.trim() : ''
  const name = typeof obj.name === 'string' ? obj.name.trim() : ''
  const type = typeof obj.type === 'string' ? obj.type.trim() : ''
  if (!id || !name || !VALID_CHANNEL_TYPES.has(type)) return null

  const now = Date.now()
  return {
    id,
    name: name.slice(0, 80),
    type: type as NotificationChannelType,
    enabled: typeof obj.enabled === 'boolean' ? obj.enabled : true,
    events: sanitizeEvents(obj.events, []),
    url: typeof obj.url === 'string' && obj.url.trim() ? obj.url.trim() : undefined,
    secret: typeof obj.secret === 'string' && obj.secret.trim() ? obj.secret.trim() : undefined,
    botToken: typeof obj.botToken === 'string' && obj.botToken.trim() ? obj.botToken.trim() : undefined,
    chatId: typeof obj.chatId === 'string' && obj.chatId.trim() ? obj.chatId.trim() : undefined,
    apiBaseUrl: typeof obj.apiBaseUrl === 'string' && obj.apiBaseUrl.trim() ? obj.apiBaseUrl.trim() : undefined,
    createdAt: typeof obj.createdAt === 'number' && Number.isFinite(obj.createdAt) ? obj.createdAt : now,
    updatedAt: typeof obj.updatedAt === 'number' && Number.isFinite(obj.updatedAt) ? obj.updatedAt : now,
  }
}

function createDefaultStoredConfig(): StoredNotificationConfig {
  return {
    version: 2,
    settings: {
      ...DEFAULT_NOTIFICATION_SETTINGS,
      events: [...DEFAULT_NOTIFICATION_SETTINGS.events],
    },
    channels: [],
  }
}

/** Keep the original single-channel config intact until the first v2 save. */
export interface LegacyNotificationConfig {
  enabled: boolean
  provider: 'bark' | 'feishu' | 'telegram' | 'webhook'
  url?: string
  secret?: string
  telegramBotToken?: string
  telegramChatId?: string
  approvalDelayMs?: number
  minTurnDurationMs?: number
}

function fromLegacyConfig(legacy: LegacyNotificationConfig): StoredNotificationConfig {
  const channel = sanitizeChannel({
    id: 'ch_legacy',
    name: legacy.provider,
    type: legacy.provider,
    enabled: true,
    url: legacy.url,
    secret: legacy.secret,
    botToken: legacy.telegramBotToken,
    chatId: legacy.telegramChatId,
  })
  return {
    version: 2,
    settings: sanitizeSettings({
      enabled: legacy.enabled === true,
      approvalDelayMs: legacy.approvalDelayMs,
      minTurnDurationMs: legacy.minTurnDurationMs,
    }),
    channels: channel ? [channel] : [],
  }
}

export interface NotificationStoreOptions {
  legacy?: LegacyNotificationConfig
  /** Override storage path (defaults to `<LEWORK_HOME>/notifications.json`). */
  filePath?: string
  /** Optional initial config for in-memory tests (skips disk read when persist=false). */
  initialConfig?: Partial<StoredNotificationConfig>
  /** Set false in pure unit tests to keep state strictly in memory. */
  persist?: boolean
}

/**
 * Dedicated atomic persistence store for Notification Center v2 (`~/.lework/notifications.json`).
 * Keeps authoritative config in memory (zero per-event disk I/O) and writes atomically with 0600 permissions.
 */
export class NotificationStore {
  private readonly filePath: string
  private readonly persist: boolean
  private config: StoredNotificationConfig
  private lastKnownMtimeMs = 0

  constructor(opts: NotificationStoreOptions = {}) {
    this.filePath = opts.filePath ?? path.join(defaultDataDir(), 'notifications.json')
    this.persist = opts.persist ?? true
    if (opts.initialConfig) {
      this.config = {
        version: 2,
        settings: sanitizeSettings(opts.initialConfig.settings),
        channels: Array.isArray(opts.initialConfig.channels)
          ? opts.initialConfig.channels.map(sanitizeChannel).filter((c): c is StoredNotificationChannel => c !== null)
          : [],
      }
    } else if (this.persist) {
      this.config = opts.legacy && !fs.existsSync(this.filePath)
        ? fromLegacyConfig(opts.legacy)
        : this.readFromDisk()
    } else {
      this.config = createDefaultStoredConfig()
    }
  }

  getFilePath(): string {
    return this.filePath
  }

  getConfig(): StoredNotificationConfig {
    return this.config
  }

  /**
   * Checks file mtime and reloads from disk ONLY if another process (e.g. CLI) modified the file.
   * Never writes back to disk.
   */
  reloadIfChangedOnDisk(): boolean {
    if (!this.persist) return false
    try {
      const stat = fs.statSync(this.filePath)
      if (stat.mtimeMs > this.lastKnownMtimeMs) {
        this.config = this.readFromDisk()
        return true
      }
    } catch {
      // file does not exist yet
    }
    return false
  }

  update(mutator: (draft: StoredNotificationConfig) => StoredNotificationConfig): StoredNotificationConfig {
    const cloned: StoredNotificationConfig = {
      version: 2,
      settings: {
        ...this.config.settings,
        events: [...this.config.settings.events],
      },
      channels: this.config.channels.map(c => ({ ...c, events: [...c.events] })),
    }
    const next = mutator(cloned)
    const sanitized: StoredNotificationConfig = {
      version: 2,
      settings: sanitizeSettings(next.settings),
      channels: next.channels.map(sanitizeChannel).filter((c): c is StoredNotificationChannel => c !== null),
    }
    if (this.persist) {
      this.writeAtomically(sanitized)
    }
    this.config = sanitized
    return this.config
  }

  private readFromDisk(): StoredNotificationConfig {
    try {
      if (!fs.existsSync(this.filePath)) {
        return createDefaultStoredConfig()
      }
      const stat = fs.statSync(this.filePath)
      const raw = fs.readFileSync(this.filePath, 'utf8')
      const parsed = JSON.parse(raw) as Record<string, unknown>
      this.lastKnownMtimeMs = stat.mtimeMs
      return {
        version: 2,
        settings: sanitizeSettings(parsed.settings),
        channels: Array.isArray(parsed.channels)
          ? parsed.channels.map(sanitizeChannel).filter((c): c is StoredNotificationChannel => c !== null)
          : [],
      }
    } catch {
      return createDefaultStoredConfig()
    }
  }

  private writeAtomically(data: StoredNotificationConfig): void {
    const dir = path.dirname(this.filePath)
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
    const tmp = path.join(dir, `.notifications.json.tmp.${process.pid}.${Date.now()}`)
    try {
      fs.writeFileSync(tmp, JSON.stringify(data, null, 2) + '\n', { encoding: 'utf8', mode: 0o600, flag: 'wx' })
      fs.renameSync(tmp, this.filePath)
    } catch (cause) {
      try { fs.unlinkSync(tmp) } catch { /* no temporary file */ }
      throw new Error('未能保存通知设置，请检查主机目录的写入权限', { cause })
    }
    try {
      this.lastKnownMtimeMs = fs.statSync(this.filePath).mtimeMs
    } catch {
      this.lastKnownMtimeMs = 0
    }
  }
}
