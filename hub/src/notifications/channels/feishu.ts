import crypto from 'node:crypto'
import type { NotificationAlert, NotificationChannelInput } from '@lework/protocol'
import {
  assertHttpUrl,
  redactEndpointUrl,
  type ChannelSendResult,
  type NotificationChannelAdapter,
  type StoredNotificationChannel,
} from '../types.ts'

export const feishuChannelAdapter: NotificationChannelAdapter = {
  meta: {
    type: 'feishu',
    label: '飞书机器人',
    description: '通过飞书群自定义机器人 Webhook 发送带跳转链接的交互卡片，支持可选加签密钥。',
    requiresUrl: true,
    supportsSecret: true,
    requiresBotToken: false,
  },

  validate(input: NotificationChannelInput): void {
    assertHttpUrl(input.url, '飞书 Webhook 地址')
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
    if (!url) return { ok: false, error: '未配置飞书 Webhook 地址' }

    const tsSec = String(Math.floor(alert.ts / 1000))
    let signFields: Record<string, string> = {}
    if (channel.secret) {
      const stringToSign = `${tsSec}\n${channel.secret}`
      const sign = crypto.createHmac('sha256', stringToSign).update('').digest('base64')
      signFields = { timestamp: tsSec, sign }
    }

    const template =
      alert.kind === 'approval_needed'
        ? 'orange'
        : alert.kind === 'turn_failed'
          ? 'red'
          : alert.kind === 'test'
            ? 'blue'
            : 'green'

    const payload = {
      ...signFields,
      msg_type: 'interactive',
      card: {
        header: {
          template,
          title: { tag: 'plain_text', content: alert.title },
        },
        elements: [
          {
            tag: 'div',
            text: {
              tag: 'lark_md',
              content: `${alert.body}\n\n[在 Lework 中打开该会话](${alert.deepLink})`,
            },
          },
        ],
      },
    }

    const res = await fetchFn(url, {
      method: 'POST',
      headers: { 'content-type': 'application/json; charset=utf-8' },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(8_000),
    })

    if (!res.ok) {
      return { ok: false, error: `飞书返回 HTTP ${res.status}` }
    }

    const text = await res.text().catch(() => '')
    if (text) {
      try {
        const parsed = JSON.parse(text) as { code?: number; StatusCode?: number; msg?: string }
        const code = parsed.code ?? parsed.StatusCode ?? 0
        if (code !== 0) {
          return { ok: false, error: `飞书接口报错 (${code}): ${parsed.msg ?? '发送失败'}` }
        }
      } catch {
        // non-JSON 2xx response
      }
    }
    return { ok: true, detail: '飞书卡片已送达' }
  },
}
