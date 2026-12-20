import crypto from 'node:crypto'
import type { NotificationAlert, NotificationChannelInput } from '@lework/protocol'
import {
  assertHttpUrl,
  redactEndpointUrl,
  type ChannelSendResult,
  type NotificationChannelAdapter,
  type StoredNotificationChannel,
} from '../types.ts'

export const webhookChannelAdapter: NotificationChannelAdapter = {
  meta: {
    type: 'webhook',
    label: '通用 Webhook',
    description: '向任意 HTTP POST 端点推送标准 JSON 事件，支持可选 HMAC-SHA256 签名，可自由对接微信/钉钉/自建中转。',
    requiresUrl: true,
    supportsSecret: true,
    requiresBotToken: false,
  },

  validate(input: NotificationChannelInput): void {
    assertHttpUrl(input.url, 'Webhook 地址')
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
    if (!url) return { ok: false, error: '未配置 Webhook 地址' }

    const raw = JSON.stringify({
      // Preserve top-level fields consumed by pre-v2 webhooks.
      kind: alert.kind,
      title: alert.title,
      body: alert.body,
      deepLink: alert.deepLink,
      hub: { id: alert.hubId, name: alert.hubName },
      sessionId: alert.sessionId,
      sessionTitle: alert.sessionTitle,
      timestamp: alert.ts,
      version: 2,
      event: alert.kind,
      alert,
    })
    const headers: Record<string, string> = {
      'content-type': 'application/json; charset=utf-8',
      'x-lework-event': alert.kind,
    }
    if (channel.secret) {
      const hex = crypto.createHmac('sha256', channel.secret).update(raw).digest('hex')
      headers['x-lework-signature'] = hex
      headers['x-lework-signature-256'] = `sha256=${hex}`
    }

    const res = await fetchFn(url, {
      method: 'POST',
      headers,
      body: raw,
      signal: AbortSignal.timeout(8_000),
    })

    if (!res.ok) {
      return { ok: false, error: `Webhook 返回 HTTP ${res.status}` }
    }
    return { ok: true, detail: `HTTP ${res.status}` }
  },
}
