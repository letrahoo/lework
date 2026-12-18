import type { NotificationAlert, NotificationChannelInput } from '@lework/protocol'
import {
  assertHttpUrl,
  type ChannelSendResult,
  type NotificationChannelAdapter,
  type StoredNotificationChannel,
} from '../types.ts'

export const telegramChannelAdapter: NotificationChannelAdapter = {
  meta: {
    type: 'telegram',
    label: 'Telegram Bot',
    description: '通过 Telegram Bot API 发送离线推送，支持可选自定义 API 反代地址。',
    requiresUrl: false,
    supportsSecret: false,
    requiresBotToken: true,
  },

  validate(input: NotificationChannelInput, existing?: StoredNotificationChannel): void {
    const token = (input.botToken ?? '').trim() || existing?.botToken?.trim()
    const chatId = (input.chatId ?? '').trim()
    if (!token) {
      throw new Error('请填写 Telegram Bot Token')
    }
    if (!chatId) {
      throw new Error('请填写 Telegram Chat ID')
    }
    if (input.apiBaseUrl?.trim()) {
      assertHttpUrl(input.apiBaseUrl, 'Telegram API 地址')
    }
  },

  formatPreview(channel: StoredNotificationChannel): string {
    const chat = channel.chatId?.trim() || '未填 Chat ID'
    const base = channel.apiBaseUrl?.trim()
    return base ? `Chat ${chat} · 自定义反代` : `Chat ${chat}`
  },

  async send(
    channel: StoredNotificationChannel,
    alert: NotificationAlert,
    fetchFn: typeof fetch,
  ): Promise<ChannelSendResult> {
    const token = (channel.botToken ?? '').trim()
    const chatId = (channel.chatId ?? '').trim()
    if (!token || !chatId) {
      return { ok: false, error: '缺少 Telegram Bot Token 或 Chat ID' }
    }

    const base = (channel.apiBaseUrl?.trim() || 'https://api.telegram.org').replace(/\/+$/, '')
    const endpoint = `${base}/bot${token}/sendMessage`
    const text = `${alert.title}\n\n${alert.body}\n\n${alert.deepLink}`

    const res = await fetchFn(endpoint, {
      method: 'POST',
      headers: { 'content-type': 'application/json; charset=utf-8' },
      body: JSON.stringify({
        chat_id: chatId,
        text,
        disable_web_page_preview: true,
      }),
      signal: AbortSignal.timeout(8_000),
    })

    const rawText = await res.text().catch(() => '')
    if (!res.ok) {
      let detail = `Telegram HTTP ${res.status}`
      try {
        const parsed = JSON.parse(rawText) as { description?: string }
        if (parsed.description) detail = `Telegram 报错: ${parsed.description}`
      } catch {
        // ignore
      }
      return { ok: false, error: detail }
    }

    if (rawText) {
      try {
        const parsed = JSON.parse(rawText) as { ok?: boolean; description?: string }
        if (parsed.ok === false) {
          return { ok: false, error: `Telegram 报错: ${parsed.description ?? '发送失败'}` }
        }
      } catch {
        // ignore
      }
    }
    return { ok: true, detail: `已发送至 Chat ${chatId}` }
  },
}
