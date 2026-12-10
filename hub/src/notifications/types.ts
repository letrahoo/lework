import type {
  NotificationAlert,
  NotificationChannelInput,
  NotificationChannelType,
  NotificationChannelTypeMeta,
  NotificationEventKind,
  NotificationSettings,
} from '@lework/protocol'

export const ALL_NOTIFICATION_EVENTS: NotificationEventKind[] = [
  'approval_needed',
  'turn_completed',
  'turn_failed',
]

export const DEFAULT_NOTIFICATION_SETTINGS: NotificationSettings = {
  enabled: true,
  clientPushEnabled: true,
  events: [...ALL_NOTIFICATION_EVENTS],
  approvalDelayMs: 12_000,
  minTurnDurationMs: 15_000,
  watchHostSessions: true,
}

export interface StoredNotificationChannel {
  id: string
  name: string
  type: NotificationChannelType
  enabled: boolean
  /** Empty array inherits global settings.events; non-empty restricts this channel. */
  events: NotificationEventKind[]
  url?: string
  secret?: string
  botToken?: string
  chatId?: string
  apiBaseUrl?: string
  createdAt: number
  updatedAt: number
}

export interface StoredNotificationConfig {
  version: 2
  settings: NotificationSettings
  channels: StoredNotificationChannel[]
}

export interface ChannelSendResult {
  ok: boolean
  detail?: string
  error?: string
}

/**
 * Pluggable channel adapter SPI.
 * Adding a new third-party provider (e.g. DingTalk, Slack, ntfy, WeChat MP) only requires
 * implementing this interface and registering it in NotificationChannelRegistry.
 */
export interface NotificationChannelAdapter {
  readonly meta: NotificationChannelTypeMeta
  validate(input: NotificationChannelInput, existing?: StoredNotificationChannel): void
  formatPreview(channel: StoredNotificationChannel): string
  send(
    channel: StoredNotificationChannel,
    alert: NotificationAlert,
    fetchFn: typeof fetch,
  ): Promise<ChannelSendResult>
}

export function buildSessionDeepLink(sessionId: string | undefined, hubId: string): string {
  if (!sessionId) {
    return `lework://session?hubId=${encodeURIComponent(hubId)}`
  }
  return `lework://session?id=${encodeURIComponent(sessionId)}&hubId=${encodeURIComponent(hubId)}`
}

export function redactEndpointUrl(rawUrl: string | undefined): string {
  const trimmed = (rawUrl ?? '').trim()
  if (!trimmed) return '未配置地址'
  try {
    const parsed = new URL(trimmed)
    return parsed.host
  } catch {
    return '地址格式有误'
  }
}

export function assertHttpUrl(rawUrl: string | undefined, fieldLabel: string): string {
  const trimmed = (rawUrl ?? '').trim()
  if (!trimmed) {
    throw new Error(`请填写${fieldLabel}`)
  }
  let parsed: URL
  try {
    parsed = new URL(trimmed)
  } catch {
    throw new Error(`${fieldLabel}格式不正确，请使用 http:// 或 https:// 开头`)
  }
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error(`${fieldLabel}仅支持 http:// 或 https:// 协议`)
  }
  return trimmed
}
