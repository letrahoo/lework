import type { NotificationAlert, NotificationChannelInput } from '@lework/protocol'
import {
  assertHttpUrl,
  redactEndpointUrl,
  type ChannelSendResult,
  type NotificationChannelAdapter,
  type StoredNotificationChannel,
} from '../types.ts'

export const barkChannelAdapter: NotificationChannelAdapter = {
  meta: {
    type: 'bark',
    label: 'Bark',
    description: '适合 iOS / macOS 锁屏离线强触达，审批与异常通知自动使用 timeSensitive 级别并附带会话直达链接。',
    requiresUrl: true,
    supportsSecret: false,
    requiresBotToken: false,
  },

  validate(input: NotificationChannelInput): void {
    assertHttpUrl(input.url, 'Bark 推送地址')
  },

  formatPreview(channel: StoredNotificationChannel): string {
    return redactEndpointUrl(channel.url)
  },

  async send(
    channel: StoredNotificationChannel,
    alert: NotificationAlert,
    fetchFn: typeof fetch,
  ): Promise<ChannelSendResult> {
    const endpoint = (channel.url ?? '').trim().replace(/\/+$/, '')
    if (!endpoint) return { ok: false, error: '未配置 Bark 推送地址' }

    const res = await fetchFn(endpoint, {
      method: 'POST',
      headers: { 'content-type': 'application/json; charset=utf-8' },
      body: JSON.stringify({
        title: alert.title,
        body: alert.body,
        group: 'Lework',
        url: alert.deepLink,
        level: alert.urgency === 'high' ? 'timeSensitive' : 'active',
      }),
      signal: AbortSignal.timeout(8_000),
    })

    if (!res.ok) {
      return { ok: false, error: `Bark 返回 HTTP ${res.status}` }
    }

    const text = await res.text().catch(() => '')
    if (text) {
      try {
        const parsed = JSON.parse(text) as { code?: number; message?: string }
        if (typeof parsed.code === 'number' && parsed.code !== 200) {
          return { ok: false, error: `Bark 报错 (${parsed.code}): ${parsed.message ?? '发送失败'}` }
        }
      } catch {
        // ignore
      }
    }
    return { ok: true, detail: 'Bark 推送已送达' }
  },
}
