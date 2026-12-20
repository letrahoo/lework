import { describe, expect, it } from 'vitest'
import {
  Methods,
  Notifications,
  NotificationAlert,
  NotificationChannelInput,
  NotificationConfigSnapshot,
  NotificationSettings,
} from '../src/index.ts'

describe('Notification Center v2 protocol schemas', () => {
  it('validates notification.push alert payloads', () => {
    const parsed = Notifications['notification.push'].parse({
      alert: {
        id: 'ntf_abc123',
        kind: 'approval_needed',
        urgency: 'high',
        title: '等待确认 · 重构通知中心',
        body: 'Allow bash: pnpm test\n主机：MacBook-Pro',
        hubId: 'hub_01',
        hubName: 'MacBook-Pro',
        sessionId: 'host:claude:s1',
        sessionTitle: '重构通知中心',
        engineId: 'claude',
        requestId: 'perm_1',
        deepLink: 'lework://session?id=host%3Aclaude%3As1&hubId=hub_01',
        ts: 1700000000000,
      },
    })
    expect(parsed.alert.kind).toBe('approval_needed')
    expect(parsed.alert.urgency).toBe('high')
    expect(NotificationAlert.parse(parsed.alert).sessionId).toBe('host:claude:s1')
  })

  it('validates all notification RPC methods and channel types', () => {
    const settings = NotificationSettings.parse({
      enabled: true,
      clientPushEnabled: true,
      events: ['approval_needed', 'turn_completed', 'turn_failed'],
      approvalDelayMs: 12_000,
      minTurnDurationMs: 15_000,
      watchHostSessions: true,
    })
    expect(settings.watchHostSessions).toBe(true)

    const channel = NotificationChannelInput.parse({
      name: '企业微信研发群',
      type: 'wecom',
      enabled: true,
      url: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=demo',
    })
    expect(channel.type).toBe('wecom')

    expect(Methods['notification.updateSettings'].params.parse({ watchHostSessions: false })).toEqual({
      watchHostSessions: false,
    })
    expect(Methods['notification.upsertChannel'].params.parse({ channel })).toBeTruthy()
    expect(Methods['notification.removeChannel'].params.parse({ channelId: 'ch_1' })).toEqual({
      channelId: 'ch_1',
    })
    expect(Methods['notification.test'].params.parse({ channelId: 'ch_1', includeClientPush: true })).toEqual({
      channelId: 'ch_1',
      includeClientPush: true,
    })

    const snap = NotificationConfigSnapshot.parse({
      settings,
      channels: [],
      supportedChannelTypes: [
        {
          type: 'wecom',
          label: '企业微信机器人',
          description: 'Webhook Markdown 推送',
          requiresUrl: true,
          supportsSecret: false,
          requiresBotToken: false,
        },
      ],
      activeWatchedHostSessions: 2,
      connectedClientCount: 1,
      recentDeliveries: [],
    })
    expect(snap.activeWatchedHostSessions).toBe(2)
  })
})
