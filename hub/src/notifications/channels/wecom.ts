import type { NotificationAlert, NotificationChannelInput } from '@lework/protocol'
import {
  assertHttpUrl,
  redactEndpointUrl,
  type ChannelSendResult,
  type NotificationChannelAdapter,
  type StoredNotificationChannel,
} from '../types.ts'

export const wecomChannelAdapter: NotificationChannelAdapter = {
  meta: {
    type: 'wecom',
    label: '企业微信机器人',
    description: '通过企业微信群机器人 Webhook 发送 Markdown 通知（个人微信也可通过通用 Webhook 接入中转服务）。',
    requiresUrl: true,
    supportsSecret: false,
    requiresBotToken: false,
  },

  validate(input: NotificationChannelInput): void {
    assertHttpUrl(input.url, '企业微信 Webhook 地址')
  },

  formatPreview(channel: StoredNotificationChannel): string {
    return redactEndpointUrl(channel.url)
  },

  async send(
    channel: StoredNotificationChannel,
    alert: NotificationAlert,
    fetchFn: typeof fetch,
  ): Promise<ChannelSendResult> {
    const url = (channel.url ?? '').trim()
    if (!url) return { ok: false, error: '未配置企业微信 Webhook 地址' }

    const color =
      alert.kind === 'approval_needed' || alert.kind === 'turn_failed'
        ? 'warning'
        : 'info'

    const lines = [
      `### <font color="${color}">${alert.title}</font>`,
      alert.body,
      `> 主机：**${alert.hubName}**`,
      `> 会话直达：\`${alert.deepLink}\``,
    ]

    const res = await fetchFn(url, {
      method: 'POST',
      headers: { 'content-type': 'application/json; charset=utf-8' },
      body: JSON.stringify({
        msgtype: 'markdown',
        markdown: { content: lines.join('\n') },
      }),
      signal: AbortSignal.timeout(8_000),
    })

    if (!res.ok) {
      return { ok: false, error: `企业微信返回 HTTP ${res.status}` }
    }

    const text = await res.text().catch(() => '')
    if (text) {
      try {
        const parsed = JSON.parse(text) as { errcode?: number; errmsg?: string }
        if (typeof parsed.errcode === 'number' && parsed.errcode !== 0) {
          return { ok: false, error: `企业微信报错 (${parsed.errcode}): ${parsed.errmsg ?? '发送失败'}` }
        }
      } catch {
        // ignore non-JSON 2xx
      }
    }
    return { ok: true, detail: '企业微信消息已送达' }
  },
}
