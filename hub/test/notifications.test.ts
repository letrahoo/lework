import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import {
  ErrorCode,
  PROTOCOL_VERSION,
  type AgentEvent,
  type NotificationAlert,
  type NotificationConfigSnapshot,
  type NotificationTestResult,
  type SessionMeta,
} from '@lework/protocol'
import {
  HostNotificationWatchdog,
  NotificationService,
  NotificationStore,
  buildSessionDeepLink,
} from '../src/notifications/index.ts'
import { loadOrCreateHubTls } from '../src/security/tls.ts'
import { HubServer } from '../src/server.ts'

class NotificationWsClient {
  private ws!: WebSocket
  private nextId = 1
  private pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
  readonly alerts: NotificationAlert[] = []
  readonly events: AgentEvent[] = []

  async connect(url: string): Promise<void> {
    this.ws = new WebSocket(url, { rejectUnauthorized: false })
    this.ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const waiter = this.pending.get(msg.id)
        if (waiter) {
          this.pending.delete(msg.id)
          if (msg.error) waiter.reject(msg.error)
          else waiter.resolve(msg.result)
        }
      } else if (msg.method === 'notification.push' && msg.params?.alert) {
        this.alerts.push(msg.params.alert as NotificationAlert)
      } else if (msg.method === 'stream.event' && msg.params?.event) {
        this.events.push(msg.params.event as AgentEvent)
      }
    })
    await new Promise<void>((resolve, reject) => {
      this.ws.once('open', () => resolve())
      this.ws.once('error', reject)
    })
  }

  call<T = any>(method: string, params: Record<string, unknown> = {}): Promise<T> {
    const id = this.nextId++
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
    })
  }

  close(): void {
    this.ws?.close()
  }
}

function adminRequest<T>(opts: {
  port: number
  token: string
  method: 'GET' | 'POST' | 'DELETE'
  pathname: string
  body?: unknown
}): Promise<{ status: number; json: T }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port: opts.port,
        method: opts.method,
        path: opts.pathname,
        rejectUnauthorized: false,
        headers: {
          authorization: `Bearer ${opts.token}`,
          ...(opts.body !== undefined ? { 'content-type': 'application/json' } : {}),
        },
      },
      res => {
        const chunks: Buffer[] = []
        res.on('data', c => chunks.push(Buffer.from(c)))
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8')
          resolve({ status: res.statusCode ?? 0, json: JSON.parse(text) as T })
        })
      },
    )
    req.on('error', reject)
    if (opts.body !== undefined) {
      req.write(JSON.stringify(opts.body))
    }
    req.end()
  })
}

describe('Notification Center v2 (Hub rewrite)', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('keeps a single legacy webhook across upgrades and never restores it after removal', async () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-legacy-channel-'))
    const filePath = path.join(dir, 'notifications.json')
    const legacy = {
      provider: 'webhook' as const,
      enabled: true,
      url: 'https://hooks.example.test/notify',
      secret: 'legacy-signing-key',
      minTurnDurationMs: 19000,
    }
    const send = vi.fn(async (_input: unknown, _init?: RequestInit) => new Response('ok'))
    const service = new NotificationService({
      store: new NotificationStore({ filePath, legacy }),
      getHubInfo: () => ({ id: 'hub_test', name: 'Test', platform: 'darwin', role: 'standalone', version: '1' }),
      getSessionMeta: () => undefined,
      getActiveSubscriberCount: () => 0,
      fetchImpl: send as typeof fetch,
    })
    try {
      const initial = service.getSnapshot()
      expect(initial.settings.minTurnDurationMs).toBe(19000)
      expect(initial.channels).toHaveLength(1)
      expect(initial.channels[0]?.hasSecret).toBe(true)
      expect(JSON.stringify(initial)).not.toContain(legacy.secret)
      expect(JSON.stringify(initial)).not.toContain(legacy.url)
      expect(fs.existsSync(filePath)).toBe(false)
      const event = { kind: 'turn_completed' as const, title: 'Done', body: 'Finished', ts: 7000 }
      await service.notifyCustom(event)
      expect(send).toHaveBeenCalledTimes(1)
      const init = send.mock.calls[0]![1]!
      const raw = String(init.body)
      expect(JSON.parse(raw)).toMatchObject({
        kind: event.kind, timestamp: 7000, hub: { id: 'hub_test' }, alert: { kind: event.kind },
      })
      expect(init.redirect).toBe('error')
      expect(init.headers).toMatchObject({
        'x-lework-signature': crypto.createHmac('sha256', legacy.secret).update(raw).digest('hex'),
      })
      service.updateSettings({ events: ['turn_failed'] })
      await service.notifyCustom(event)
      expect(send).toHaveBeenCalledTimes(1)
      expect(new NotificationStore({ filePath, legacy }).getConfig().channels).toHaveLength(1)
      service.removeChannel(initial.channels[0]!.id)
      expect(new NotificationStore({ filePath, legacy }).getConfig().channels).toEqual([])
      if (process.platform !== 'win32') expect(fs.statSync(filePath).mode & 0o777).toBe(0o600)
    } finally {
      service.dispose()
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('reports failed saves without changing in-memory settings', () => {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-channel-readonly-'))
    try {
      const store = new NotificationStore({ filePath: dir })
      expect(() => store.update(draft => {
        draft.settings.enabled = false
        return draft
      })).toThrow('未能保存通知设置')
      expect(store.getConfig().settings.enabled).toBe(true)
    } finally {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('fans out to connected clients and multi-provider external channels with secret preservation and zero hot-path disk I/O', async () => {
    vi.useFakeTimers()
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-notif-store-'))
    const storePath = path.join(tmpDir, 'notifications.json')

    const deliveredHttp: Array<{ url: string; headers: Record<string, string>; body: any }> = []
    const clientAlerts: NotificationAlert[] = []
    const fakeFetch = vi.fn(async (input: unknown, init?: RequestInit) => {
      const url = String(input)
      deliveredHttp.push({
        url,
        headers: (init?.headers as Record<string, string>) ?? {},
        body: init?.body ? JSON.parse(String(init.body)) : null,
      })
      if (url.includes('feishu')) {
        return new Response(JSON.stringify({ code: 0, msg: 'success' }), { status: 200 })
      }
      if (url.includes('qyapi.weixin.qq.com')) {
        return new Response(JSON.stringify({ errcode: 0, errmsg: 'ok' }), { status: 200 })
      }
      if (url.includes('api.telegram.org')) {
        return new Response(JSON.stringify({ ok: true, result: { message_id: 1 } }), { status: 200 })
      }
      return new Response(JSON.stringify({ code: 200, message: 'success' }), { status: 200 })
    }) as unknown as typeof fetch

    let subscribers = 1
    let configChangedCount = 0
    const service = new NotificationService({
      store: new NotificationStore({ filePath: storePath }),
      getHubInfo: () => ({
        id: 'hub_mac_v2',
        name: 'MacStudio',
        role: 'slave',
        platform: 'darwin',
        version: '0.9.9',
      }),
      getSessionMeta: sid => ({
        id: sid,
        engineId: 'claude',
        cwd: '/workspace/lework',
        title: '重写消息推送中心',
        state: 'running',
        createdAt: 1000,
        updatedAt: 2000,
        lastSeq: 8,
      }),
      getActiveSubscriberCount: () => subscribers,
      getConnectedClientCount: () => 2,
      routeClientAlert: alert => {
        clientAlerts.push(alert)
        return 2
      },
      onConfigChanged: () => {
        configChangedCount++
      },
      fetchImpl: fakeFetch,
    })

    try {
      // Configure 4 channels simultaneously (Feishu + WeCom + Telegram + Webhook)
      const feishu = service.upsertChannel({
        name: '飞书群',
        type: 'feishu',
        enabled: true,
        url: 'https://open.feishu.cn/open-apis/bot/v2/hook/secret_hook_id',
        secret: 'feishu_hmac_secret',
      }).channel
      const wecom = service.upsertChannel({
        name: '企业微信群',
        type: 'wecom',
        enabled: true,
        url: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=wecom_key_123',
      }).channel
      const tg = service.upsertChannel({
        name: 'Telegram',
        type: 'telegram',
        enabled: true,
        botToken: '123456:BOT_TOKEN',
        chatId: '-100999',
        events: ['approval_needed', 'turn_failed'], // filter out normal turn_completed
      }).channel
      const hook = service.upsertChannel({
        name: '通用中转',
        type: 'webhook',
        enabled: true,
        url: 'https://hooks.example.com/lework',
        secret: 'wh_secret',
      }).channel

      expect(configChangedCount).toBe(4)
      expect(feishu.hasSecret).toBe(true)
      expect(tg.hasBotToken).toBe(true)
      // Verify file written with 0600 permissions
      expect(fs.statSync(storePath).mode & 0o077).toBe(0)

      // Editing channel without re-sending secret preserves stored secret
      const updatedFeishu = service.upsertChannel({
        id: feishu.id,
        name: '飞书研发群',
        type: 'feishu',
        enabled: true,
        url: feishu.url,
      }).channel
      expect(updatedFeishu.name).toBe('飞书研发群')
      expect(updatedFeishu.hasSecret).toBe(true)

      // Streaming delta events must NOT touch disk at all
      const writeSpy = vi.spyOn(fs, 'writeFileSync')
      const readSpy = vi.spyOn(fs, 'readFileSync')
      for (let i = 0; i < 50; i++) {
        service.onEvent({
          seq: i,
          sessionId: 'host:claude:s1',
          ts: 1000 + i,
          type: 'message.assistant.delta',
          messageId: 'm1',
          text: 'token ',
        })
      }
      expect(writeSpy).not.toHaveBeenCalled()
      expect(readSpy).not.toHaveBeenCalled()
      writeSpy.mockRestore()
      readSpy.mockRestore()

      // 1. Approval resolved quickly while user is subscribed -> zero push noise
      service.onEvent({
        seq: 51,
        sessionId: 'host:claude:s1',
        ts: 10_000,
        type: 'permission.requested',
        requestId: 'perm_fast',
        title: 'Allow bash: git status',
        options: [{ id: '1', name: 'Allow', kind: 'allow_once' }],
      })
      vi.advanceTimersByTime(3_000)
      service.onEvent({
        seq: 52,
        sessionId: 'host:claude:s1',
        ts: 13_000,
        type: 'permission.resolved',
        requestId: 'perm_fast',
        optionId: '1',
        outcome: 'selected',
      })
      await vi.advanceTimersByTimeAsync(15_000)
      await service.flush()
      expect(clientAlerts).toHaveLength(0)
      expect(deliveredHttp).toHaveLength(0)

      // 2. Unanswered approval while unsubscribed (phone locked or viewing other session) -> all 4 channels + clients
      subscribers = 0
      service.onEvent({
        seq: 53,
        sessionId: 'host:claude:s1',
        ts: 20_000,
        type: 'permission.requested',
        requestId: 'perm_blocked',
        title: 'Allow bash: rm -rf dist && pnpm build',
        options: [{ id: '1', name: 'Allow', kind: 'allow_once' }],
      })
      await vi.advanceTimersByTimeAsync(1_600)
      await service.flush()

      expect(clientAlerts).toHaveLength(1)
      expect(clientAlerts[0]).toMatchObject({
        kind: 'approval_needed',
        urgency: 'high',
        sessionId: 'host:claude:s1',
        deepLink: buildSessionDeepLink('host:claude:s1', 'hub_mac_v2'),
      })
      expect(deliveredHttp).toHaveLength(4)

      const feishuCall = deliveredHttp.find(d => d.url.includes('feishu'))!
      expect(feishuCall.body.msg_type).toBe('interactive')
      expect(feishuCall.body.sign).toBeTruthy()
      const wecomCall = deliveredHttp.find(d => d.url.includes('qyapi.weixin.qq.com'))!
      expect(wecomCall.body.msgtype).toBe('markdown')
      expect(wecomCall.body.markdown.content).toContain('lework://session?id=host%3Aclaude%3As1')
      const tgCall = deliveredHttp.find(d => d.url.includes('api.telegram.org'))!
      expect(tgCall.body.chat_id).toBe('-100999')
      const hookCall = deliveredHttp.find(d => d.url.includes('hooks.example.com'))!
      expect(hookCall.headers['x-lework-event']).toBe('approval_needed')
      expect(hookCall.headers['x-lework-signature-256']).toMatch(/^sha256=[0-9a-f]{64}$/)

      // 3. Normal turn completion respects Telegram's per-channel event filter (should deliver to 3 HTTP channels + clients)
      deliveredHttp.length = 0
      service.onEvent({
        seq: 54,
        sessionId: 'host:claude:s1',
        ts: 30_000,
        type: 'message.user',
        messageId: 'u1',
        text: 'Run full test suite',
      })
      service.onEvent({
        seq: 55,
        sessionId: 'host:claude:s1',
        ts: 50_000,
        type: 'turn.done',
        turnId: 't1',
        stopReason: 'end_turn',
      })
      await vi.advanceTimersByTimeAsync(50)
      await service.flush()
      expect(clientAlerts).toHaveLength(2)
      expect(deliveredHttp).toHaveLength(3)
      expect(deliveredHttp.some(d => d.url.includes('api.telegram.org'))).toBe(false)

      // 4. Hot-disable works IMMEDIATELY without restarting Hub
      service.updateSettings({ enabled: false })
      deliveredHttp.length = 0
      service.onEvent({
        seq: 56,
        sessionId: 'host:claude:s1',
        ts: 60_000,
        type: 'turn.done',
        turnId: 't2',
        stopReason: 'error',
        error: 'Build failed',
      })
      await service.flush()
      expect(clientAlerts).toHaveLength(2)
      expect(deliveredHttp).toHaveLength(0)

      // 5. Remove channel cleans up cleanly
      const snapAfterRemove = service.removeChannel(wecom.id)
      expect(snapAfterRemove.channels.map(c => c.id)).not.toContain(wecom.id)
      expect(snapAfterRemove.channels.map(c => c.id)).toContain(hook.id)
    } finally {
      service.dispose()
      fs.rmSync(tmpDir, { recursive: true, force: true })
    }
  })

  it('surfaces upstream provider JSON API errors (Feishu code / WeCom errcode / Bark code)', async () => {
    const fakeFetch = vi.fn(async (input: unknown) => {
      const url = String(input)
      if (url.includes('feishu')) {
        return new Response(JSON.stringify({ code: 19021, msg: 'sign match fail' }), { status: 200 })
      }
      if (url.includes('qyapi.weixin.qq.com')) {
        return new Response(JSON.stringify({ errcode: 93000, errmsg: 'invalid webhook url' }), { status: 200 })
      }
      return new Response(JSON.stringify({ code: 400, message: 'invalid device key' }), { status: 200 })
    }) as unknown as typeof fetch

    const service = new NotificationService({
      store: new NotificationStore({ persist: false }),
      getHubInfo: () => ({
        id: 'hub_err',
        name: 'ErrHost',
        role: 'standalone',
        platform: 'darwin',
        version: '0.9.9',
      }),
      getSessionMeta: () => undefined,
      getActiveSubscriberCount: () => 0,
      fetchImpl: fakeFetch,
    })

    const feishu = service.upsertChannel({
      name: 'Feishu',
      type: 'feishu',
      enabled: true,
      url: 'https://open.feishu.cn/open-apis/bot/v2/hook/bad',
      secret: 'wrong',
    }).channel
    const wecom = service.upsertChannel({
      name: 'WeCom',
      type: 'wecom',
      enabled: true,
      url: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=bad',
    }).channel
    const bark = service.upsertChannel({
      name: 'Bark',
      type: 'bark',
      enabled: true,
      url: 'https://api.day.app/bad_key',
    }).channel

    const r1 = await service.sendTest({ channelId: feishu.id })
    expect(r1.ok).toBe(false)
    expect(r1.results[0]!.error).toContain('19021')

    const r2 = await service.sendTest({ channelId: wecom.id })
    expect(r2.ok).toBe(false)
    expect(r2.results[0]!.error).toContain('93000')

    const r3 = await service.sendTest({ channelId: bark.id })
    expect(r3.ok).toBe(false)
    expect(r3.results[0]!.error).toContain('400')

    service.dispose()
  })

  it('HostNotificationWatchdog retains active host:* sessions on demand and releases them after idle cooldown', () => {
    let nowMs = 10_000
    let shouldRun = true
    let discovered: SessionMeta[] = [
      {
        id: 'host:claude:running_1',
        engineId: 'claude',
        cwd: '/ws',
        title: '后台终端任务',
        state: 'running',
        createdAt: 1000,
        updatedAt: 9000,
        lastSeq: 3,
      },
      {
        id: 'host:codex:idle_1',
        engineId: 'codex',
        cwd: '/ws',
        title: '已空闲任务',
        state: 'idle',
        createdAt: 1000,
        updatedAt: 5000,
        lastSeq: 1,
      },
    ]
    const retained: string[] = []
    const released: string[] = []

    const watchdog = new HostNotificationWatchdog({
      shouldRun: () => shouldRun,
      discoverActiveHostSessions: () => discovered,
      retainHostWatch: sid => retained.push(sid),
      releaseHostWatch: sid => released.push(sid),
      idleCooldownMs: 5_000,
      now: () => nowMs,
    })

    // 1. Retains ONLY running host:* sessions
    watchdog.tick()
    expect(retained).toEqual(['host:claude:running_1'])
    expect(released).toEqual([])
    expect(watchdog.activeCount).toBe(1)

    // 2. Session transitions to idle -> stays watched during cooldown so final turn.done flushes
    discovered = [
      { ...discovered[0]!, state: 'idle' },
      discovered[1]!,
    ]
    nowMs = 12_000
    watchdog.tick()
    expect(released).toEqual([])
    expect(watchdog.activeCount).toBe(1)

    nowMs = 16_999
    watchdog.tick()
    expect(released).toEqual([])

    // 3. Past cooldown -> cleanly released
    nowMs = 17_000
    watchdog.tick()
    expect(released).toEqual(['host:claude:running_1'])
    expect(watchdog.activeCount).toBe(0)

    // 4. Re-acquires when running again, and immediately releases everything when disabled
    discovered = [{ ...discovered[0]!, state: 'waiting_permission' }]
    nowMs = 20_000
    watchdog.tick()
    expect(watchdog.activeCount).toBe(1)

    shouldRun = false
    watchdog.sync()
    expect(watchdog.activeCount).toBe(0)
    expect(released).toEqual(['host:claude:running_1', 'host:claude:running_1'])
  })

  it('wires notification.* RPC methods, notification.push routing, and /v1/notify/* admin endpoints on HubServer', async () => {
    const prevHome = process.env.LEWORK_HOME
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-hub-notif-home-'))
    process.env.LEWORK_HOME = tmpHome
    const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-hub-notif-ws-'))
    const tlsDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-hub-notif-tls-'))

    const token = crypto.randomBytes(18).toString('base64url')
    const hub = new HubServer({
      config: {
        hubId: 'hub_notif_rpc',
        name: 'NotifTestHost',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token,
        workspaceRoots: [tmpWs],
        cpaEndpoint: 'http://127.0.0.1:59999',
      },
      tls: loadOrCreateHubTls({ dir: tlsDir, commonName: 'lework-notif-test' }),
    })

    const { port } = await hub.start()
    const client = new NotificationWsClient()
    const member = new NotificationWsClient()

    try {
      await client.connect(`wss://127.0.0.1:${port}/v1/ws`)
      const hello = await client.call<{ capabilities: string[] }>('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token,
        client: { name: 'desktop-test', version: '0.9.9', platform: 'macOS' },
      })
      expect(hello.capabilities).toContain('notifications.v2')
      await client.call('client.registerAttention', { kind: 'desktop' })

      const ticket = await adminRequest<{ pairCode: string }>({
        port, token, method: 'POST', pathname: '/v1/auth/pair/create', body: { role: 'family_member' },
      })
      const paired = await adminRequest<{ accessToken: string }>({
        port, token: '', method: 'POST', pathname: '/v1/auth/pair',
        body: { pairCode: ticket.json.pairCode, nonce: crypto.randomBytes(24).toString('hex'), deviceName: 'member' },
      })
      expect(paired.status).toBe(200)
      await member.connect(`wss://127.0.0.1:${port}/v1/ws`)
      const familyHello = await member.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION, token: paired.json.accessToken,
        client: { name: 'member-test', version: '1', platform: 'macOS' },
      })
      expect(familyHello.viewerRole).toBe('family_member')
      expect(familyHello.capabilities).not.toContain('notifications.v2')
      for (const method of ['notification.getConfig', 'notification.updateSettings', 'notification.test']) {
        await expect(member.call(method)).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      }
      const invalidSettings = await adminRequest({
        port, token, method: 'POST', pathname: '/v1/notify/settings', body: { enabled: 'invalid' },
      })
      expect(invalidSettings.status).toBe(400)

      // 1. Fetch initial snapshot via RPC
      const snap0 = await client.call<NotificationConfigSnapshot>('notification.getConfig')
      expect(snap0.settings.enabled).toBe(true)
      expect(snap0.settings.clientPushEnabled).toBe(true)
      expect(snap0.connectedClientCount).toBe(1)
      expect(snap0.supportedChannelTypes.map(t => t.type)).toEqual(
        expect.arrayContaining(['feishu', 'wecom', 'telegram', 'bark', 'webhook']),
      )

      // 2. Update settings via RPC -> immediately persisted and reflected via HTTP Admin GET
      const snap1 = await client.call<NotificationConfigSnapshot>('notification.updateSettings', {
        minTurnDurationMs: 0,
        approvalDelayMs: 5_000,
      })
      expect(snap1.settings.minTurnDurationMs).toBe(0)
      expect(snap1.settings.approvalDelayMs).toBe(5_000)

      const adminGet = await adminRequest<NotificationConfigSnapshot>({
        port,
        token,
        method: 'GET',
        pathname: '/v1/notify/config',
      })
      expect(adminGet.status).toBe(200)
      expect(adminGet.json.settings.approvalDelayMs).toBe(5_000)

      // 3. Trigger notification.test via RPC -> live client receives `notification.push` frame!
      const testRes = await client.call<NotificationTestResult>('notification.test', {
        includeClientPush: true,
      })
      expect(testRes.ok).toBe(true)
      expect(testRes.deliveredCount).toBe(1)

      await vi.waitFor(() => {
        expect(client.alerts.some(a => a.kind === 'test' && a.hubId === 'hub_notif_rpc')).toBe(true)
      })

      // 4. Run a real mock session turn -> client receives `turn_completed` alert even across sessions!
      const { session } = await client.call<{ session: SessionMeta }>('session.create', {
        engineId: 'mock',
        cwd: tmpWs,
      })
      await client.call('session.prompt', {
        sessionId: session.id,
        text: 'Hello notification v2',
      })

      await vi.waitFor(() => {
        expect(client.alerts.some(a => a.kind === 'turn_completed' && a.sessionId === session.id)).toBe(true)
      })
      await member.call('hub.status')
      expect(member.alerts).toEqual([])
    } finally {
      member.close()
      client.close()
      await hub.stop()
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpHome, { recursive: true, force: true })
      fs.rmSync(tmpWs, { recursive: true, force: true })
      fs.rmSync(tlsDir, { recursive: true, force: true })
    }
  })
})
