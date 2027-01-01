import crypto from 'node:crypto'
import type {
  AgentEvent,
  HubInfo,
  NotificationAlert,
  NotificationAlertKind,
  NotificationChannelInput,
  NotificationChannelSummary,
  NotificationConfigSnapshot,
  NotificationDeliveryRecord,
  NotificationEventKind,
  NotificationSettingsPatch,
  NotificationTestResult,
  SessionMeta,
} from '@lework/protocol'
import { createDefaultChannelRegistry, type NotificationChannelRegistry } from './registry.ts'
import { NotificationStore } from './store.ts'
import { incompleteTurnMessage } from '../engines/turn-outcome.ts'
import {
  buildSessionDeepLink,
  type StoredNotificationChannel,
  type StoredNotificationConfig,
} from './types.ts'

const MAX_DELIVERY_HISTORY = 30
const MAX_NOTIFIED_REQUEST_IDS = 512

export interface NotificationServiceOptions {
  store?: NotificationStore
  registry?: NotificationChannelRegistry
  getHubInfo: () => HubInfo
  getSessionMeta: (sessionId: string) => SessionMeta | undefined
  getActiveSubscriberCount: (sessionId: string) => number
  getConnectedClientCount?: () => number
  getActiveWatchedHostSessionCount?: () => number
  /** Return true when an automation run owns turn-completion/failure notifications for this session. */
  isAutomationSession?: (sessionId: string) => boolean
  /** Return true when permission requests for this session are auto-rejected and should not notify. */
  shouldSuppressPermissionNotification?: (sessionId: string) => boolean
  /** Selects a single device belonging to `targetSubject` (defaults to owner) for the alert. */
  routeClientAlert?: (alert: NotificationAlert, targetSubject?: string) => number | Promise<number>
  /** Called whenever notification settings or channels change (used to sync host watchdog). */
  onConfigChanged?: () => void
  fetchImpl?: typeof fetch
}

export class NotificationService {
  readonly store: NotificationStore
  readonly registry: NotificationChannelRegistry

  private readonly pendingApprovalTimers = new Map<string, NodeJS.Timeout>()
  private readonly turnStartedAtBySession = new Map<string, number>()
  private readonly notifiedRequestIds = new Set<string>()
  private readonly recentDeliveries: NotificationDeliveryRecord[] = []
  private readonly lastDeliveryByTarget = new Map<string, NotificationDeliveryRecord>()
  private readonly fetchFn: typeof fetch
  private readonly inflightDispatches = new Set<Promise<void>>()

  constructor(private readonly opts: NotificationServiceOptions) {
    this.store = opts.store ?? new NotificationStore()
    this.registry = opts.registry ?? createDefaultChannelRegistry()
    const send = opts.fetchImpl ?? fetch
    this.fetchFn = (url, init) => send(url, { ...init, redirect: 'error' })
  }

  dispose(): void {
    for (const timer of this.pendingApprovalTimers.values()) {
      clearTimeout(timer)
    }
    this.pendingApprovalTimers.clear()
    this.turnStartedAtBySession.clear()
    this.notifiedRequestIds.clear()
  }

  /** Wait for all in-flight async notification deliveries (useful in tests & graceful shutdown). */
  async flush(): Promise<void> {
    if (this.inflightDispatches.size === 0) return
    await Promise.allSettled([...this.inflightDispatches])
  }

  getConfig(): StoredNotificationConfig {
    return this.store.getConfig()
  }

  hasEnabledExternalChannels(): boolean {
    const cfg = this.store.getConfig()
    return cfg.settings.enabled && cfg.channels.some(c => c.enabled)
  }

  shouldWatchHostSessions(connectedClientCount: number): boolean {
    const cfg = this.store.getConfig()
    if (!cfg.settings.enabled || !cfg.settings.watchHostSessions) return false
    const hasClientTarget = cfg.settings.clientPushEnabled && connectedClientCount > 0
    const hasExternalTarget = cfg.channels.some(c => c.enabled)
    return hasClientTarget || hasExternalTarget
  }

  getSnapshot(): NotificationConfigSnapshot {
    this.store.reloadIfChangedOnDisk()
    const cfg = this.store.getConfig()
    return {
      settings: {
        ...cfg.settings,
        events: [...cfg.settings.events],
      },
      channels: cfg.channels.map(ch => this.toChannelSummary(ch)),
      supportedChannelTypes: this.registry.listMeta(),
      activeWatchedHostSessions: this.opts.getActiveWatchedHostSessionCount?.() ?? 0,
      connectedClientCount: this.opts.getConnectedClientCount?.() ?? 0,
      recentDeliveries: [...this.recentDeliveries],
    }
  }

  updateSettings(patch: NotificationSettingsPatch): NotificationConfigSnapshot {
    this.store.reloadIfChangedOnDisk()
    this.store.update(draft => ({
      ...draft,
      settings: {
        enabled: patch.enabled ?? draft.settings.enabled,
        clientPushEnabled: patch.clientPushEnabled ?? draft.settings.clientPushEnabled,
        events: patch.events !== undefined ? [...patch.events] : draft.settings.events,
        approvalDelayMs: patch.approvalDelayMs ?? draft.settings.approvalDelayMs,
        minTurnDurationMs: patch.minTurnDurationMs ?? draft.settings.minTurnDurationMs,
        watchHostSessions: patch.watchHostSessions ?? draft.settings.watchHostSessions,
      },
    }))
    if (!this.isEventEnabled('approval_needed')) {
      for (const timer of this.pendingApprovalTimers.values()) clearTimeout(timer)
      this.pendingApprovalTimers.clear()
    }
    this.opts.onConfigChanged?.()
    return this.getSnapshot()
  }

  upsertChannel(input: NotificationChannelInput): {
    channel: NotificationChannelSummary
    snapshot: NotificationConfigSnapshot
  } {
    this.store.reloadIfChangedOnDisk()
    const adapter = this.registry.get(input.type)
    if (!adapter) {
      throw new Error(`暂不支持该推送通道类型: ${input.type}`)
    }

    const existing = input.id
      ? this.store.getConfig().channels.find(c => c.id === input.id)
      : undefined
    if (existing && input.type !== existing.type) throw new Error('更换通道类型请先新建通道')
    if (existing?.botToken && !input.botToken?.trim() &&
        (input.apiBaseUrl?.trim() || undefined) !== existing.apiBaseUrl) {
      throw new Error('修改 Telegram API 地址时请重新填写 Bot Token')
    }
    adapter.validate({ ...input, url: input.url ?? existing?.url }, existing)

    const now = Date.now()
    const id = existing?.id || input.id?.trim() || `ch_${crypto.randomBytes(5).toString('hex')}`
    const cleanName = input.name.trim().slice(0, 80)
    if (!cleanName) {
      throw new Error('请填写通道名称')
    }

    const nextSecret = input.clearSecret
      ? undefined
      : input.secret !== undefined && input.secret.trim() !== ''
        ? input.secret.trim()
        : existing?.secret

    const nextBotToken =
      input.botToken !== undefined && input.botToken.trim() !== ''
        ? input.botToken.trim()
        : existing?.botToken

    const stored: StoredNotificationChannel = {
      id,
      name: cleanName,
      type: input.type,
      enabled: input.enabled ?? true,
      events: input.events ? [...input.events] : existing?.events ?? [],
      url: input.url !== undefined ? input.url.trim() || undefined : existing?.url,
      secret: nextSecret,
      botToken: nextBotToken,
      chatId: input.chatId !== undefined ? input.chatId.trim() || undefined : existing?.chatId,
      apiBaseUrl: input.apiBaseUrl !== undefined ? input.apiBaseUrl.trim() || undefined : existing?.apiBaseUrl,
      createdAt: existing?.createdAt ?? now,
      updatedAt: now,
    }

    this.store.update(draft => {
      const idx = draft.channels.findIndex(c => c.id === id)
      if (idx >= 0) {
        draft.channels[idx] = stored
      } else {
        draft.channels.push(stored)
      }
      return draft
    })

    this.opts.onConfigChanged?.()
    const snapshot = this.getSnapshot()
    const summary = snapshot.channels.find(c => c.id === id) ?? this.toChannelSummary(stored)
    return { channel: summary, snapshot }
  }

  removeChannel(channelId: string): NotificationConfigSnapshot {
    this.store.reloadIfChangedOnDisk()
    const cleanId = channelId.trim()
    this.store.update(draft => ({
      ...draft,
      channels: draft.channels.filter(c => c.id !== cleanId),
    }))
    this.lastDeliveryByTarget.delete(cleanId)
    this.opts.onConfigChanged?.()
    return this.getSnapshot()
  }

  onEvent(event: AgentEvent): void {
    // Fast-path exit for high-frequency streaming deltas & tool updates (zero allocation, zero I/O).
    switch (event.type) {
      case 'message.user':
      case 'session.state':
      case 'permission.requested':
      case 'permission.resolved':
      case 'turn.done':
        break
      default:
        return
    }

    const cfg = this.store.getConfig()
    if (!cfg.settings.enabled) return

    switch (event.type) {
      case 'message.user': {
        this.turnStartedAtBySession.set(event.sessionId, event.ts || Date.now())
        break
      }

      case 'session.state': {
        if (event.state === 'running' && !this.turnStartedAtBySession.has(event.sessionId)) {
          this.turnStartedAtBySession.set(event.sessionId, event.ts || Date.now())
        }
        if (event.state === 'idle' || event.state === 'closed') {
          this.clearSessionApprovalTimers(event.sessionId)
        }
        break
      }

      case 'permission.requested': {
        if (this.opts.shouldSuppressPermissionNotification?.(event.sessionId)) return
        if (!this.isEventEnabled('approval_needed')) return
        if (this.notifiedRequestIds.has(event.requestId)) return

        const timerKey = this.approvalTimerKey(event.sessionId, event.requestId)
        this.clearApprovalTimerKey(timerKey)

        const subscribers = this.opts.getActiveSubscriberCount(event.sessionId)
        const delayMs =
          subscribers > 0
            ? Math.max(0, cfg.settings.approvalDelayMs)
            : Math.min(cfg.settings.approvalDelayMs, 1_500)

        const timer = setTimeout(() => {
          this.pendingApprovalTimers.delete(timerKey)
          if (!this.isEventEnabled('approval_needed')) return
          if (this.notifiedRequestIds.has(event.requestId)) return
          this.rememberNotifiedRequest(event.requestId)

          const meta = this.opts.getSessionMeta(event.sessionId)
          const hub = this.opts.getHubInfo()
          const sessionTitle = meta?.title?.trim() || event.sessionId
          const cleanPermTitle = event.title.replace(/\s+/g, ' ').trim().slice(0, 140)
          const alert = this.buildAlert({
            kind: 'approval_needed',
            urgency: 'high',
            title: `等待确认 · ${sessionTitle}`,
            body: `${cleanPermTitle}\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
            requestId: event.requestId,
          })
          this.trackDispatch(this.dispatchAlert(alert))
        }, delayMs)
        timer.unref?.()
        this.pendingApprovalTimers.set(timerKey, timer)
        break
      }

      case 'permission.resolved': {
        this.clearApprovalTimerKey(this.approvalTimerKey(event.sessionId, event.requestId))
        break
      }

      case 'turn.done': {
        this.clearSessionApprovalTimers(event.sessionId)
        const startedAt = this.turnStartedAtBySession.get(event.sessionId)
        this.turnStartedAtBySession.delete(event.sessionId)
        if (event.stopReason === 'cancelled') return
        if (this.opts.isAutomationSession?.(event.sessionId)) return

        const meta = this.opts.getSessionMeta(event.sessionId)
        const hub = this.opts.getHubInfo()
        const sessionTitle = meta?.title?.trim() || event.sessionId
        const subscribers = this.opts.getActiveSubscriberCount(event.sessionId)
        const durationMs = startedAt ? Math.max(0, (event.ts || Date.now()) - startedAt) : 0

        const incomplete = incompleteTurnMessage(event.stopReason)
        if (event.stopReason === 'error' || incomplete) {
          if (!this.isEventEnabled('turn_failed')) return
          const errText = (event.error || incomplete || '任务执行中断').replace(/\s+/g, ' ').trim().slice(0, 160)
          const alert = this.buildAlert({
            kind: 'turn_failed',
            urgency: 'high',
            title: `${incomplete ? '任务未完成' : '执行异常'} · ${sessionTitle}`,
            body: `${errText}\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
          })
          this.trackDispatch(this.dispatchAlert(alert))
          return
        }

        if (!this.isEventEnabled('turn_completed')) return
        if (subscribers === 0 || durationMs >= cfg.settings.minTurnDurationMs) {
          const secLabel = durationMs >= 1000 ? `（耗时 ${Math.round(durationMs / 1000)}s）` : ''
          const alert = this.buildAlert({
            kind: 'turn_completed',
            urgency: 'normal',
            title: `任务已完成 · ${sessionTitle}`,
            body: `当前轮次已执行完毕${secLabel}，点击查看结果。\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
          })
          this.trackDispatch(this.dispatchAlert(alert))
        }
        break
      }
    }
  }

  async notifyCustom(payload: {
    kind: NotificationEventKind
    title: string
    body: string
    deepLink?: string
    sessionId?: string
    sessionTitle?: string
    engineId?: string
    requestId?: string
    urgency?: 'high' | 'normal'
    ts?: number
  }): Promise<{ ok: boolean; error?: string }> {
    if (!this.isEventEnabled(payload.kind)) {
      return { ok: false, error: 'Notifications disabled' }
    }
    const alert = this.buildAlert({
      kind: payload.kind,
      urgency: payload.urgency ?? (payload.kind === 'turn_failed' ? 'high' : 'normal'),
      title: payload.title,
      body: payload.body,
      sessionId: payload.sessionId,
      sessionTitle: payload.sessionTitle,
      engineId: payload.engineId,
      requestId: payload.requestId,
      deepLink: payload.deepLink,
      ts: payload.ts,
    })
    const dispatchPromise = this.dispatchAlert(alert)
    this.trackDispatch(dispatchPromise)
    await dispatchPromise
    return { ok: true }
  }

  /**
   * Handles events for non-owner sessions with strict principal isolation:
   * routes ONLY to client push targets registered by `targetSubject` (never triggers owner's
   * external webhook channels or records private non-owner titles into owner's delivery history).
   */
  onScopedEvent(event: AgentEvent, targetSubject: string): void {
    const cleanSubject = targetSubject.trim()
    if (!cleanSubject || !this.opts.routeClientAlert) return
    switch (event.type) {
      case 'message.user': {
        this.turnStartedAtBySession.set(event.sessionId, event.ts || Date.now())
        return
      }
      case 'session.state': {
        if (event.state === 'running' && !this.turnStartedAtBySession.has(event.sessionId)) {
          this.turnStartedAtBySession.set(event.sessionId, event.ts || Date.now())
        }
        if (event.state === 'idle' || event.state === 'closed') {
          this.clearSessionApprovalTimers(event.sessionId)
        }
        return
      }
      case 'permission.requested': {
        if (this.opts.shouldSuppressPermissionNotification?.(event.sessionId)) return
        if (this.notifiedRequestIds.has(event.requestId)) return
        const timerKey = this.approvalTimerKey(event.sessionId, event.requestId)
        this.clearApprovalTimerKey(timerKey)
        const subscribers = this.opts.getActiveSubscriberCount(event.sessionId)
        const cfg = this.store.getConfig()
        const delayMs =
          subscribers > 0
            ? Math.max(0, cfg.settings.approvalDelayMs)
            : Math.min(cfg.settings.approvalDelayMs, 1_500)
        const timer = setTimeout(() => {
          this.pendingApprovalTimers.delete(timerKey)
          if (this.notifiedRequestIds.has(event.requestId)) return
          this.rememberNotifiedRequest(event.requestId)
          const meta = this.opts.getSessionMeta(event.sessionId)
          const hub = this.opts.getHubInfo()
          const sessionTitle = meta?.title?.trim() || event.sessionId
          const cleanPermTitle = event.title.replace(/\s+/g, ' ').trim().slice(0, 140)
          const alert = this.buildAlert({
            kind: 'approval_needed',
            urgency: 'high',
            title: `等待确认 · ${sessionTitle}`,
            body: `${cleanPermTitle}\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
            requestId: event.requestId,
          })
          this.trackDispatch(Promise.resolve(this.opts.routeClientAlert?.(alert, cleanSubject)).then(() => {}))
        }, delayMs)
        timer.unref?.()
        this.pendingApprovalTimers.set(timerKey, timer)
        return
      }
      case 'permission.resolved': {
        this.clearApprovalTimerKey(this.approvalTimerKey(event.sessionId, event.requestId))
        return
      }
      case 'turn.done': {
        this.clearSessionApprovalTimers(event.sessionId)
        const startedAt = this.turnStartedAtBySession.get(event.sessionId)
        this.turnStartedAtBySession.delete(event.sessionId)
        if (event.stopReason === 'cancelled') return
        if (this.opts.isAutomationSession?.(event.sessionId)) return
        const meta = this.opts.getSessionMeta(event.sessionId)
        const hub = this.opts.getHubInfo()
        const sessionTitle = meta?.title?.trim() || event.sessionId
        const subscribers = this.opts.getActiveSubscriberCount(event.sessionId)
        const durationMs = startedAt ? Math.max(0, (event.ts || Date.now()) - startedAt) : 0
        const cfg = this.store.getConfig()
        const incomplete = incompleteTurnMessage(event.stopReason)
        if (event.stopReason === 'error' || incomplete) {
          const errText = (event.error || incomplete || '任务执行中断').replace(/\s+/g, ' ').trim().slice(0, 160)
          const alert = this.buildAlert({
            kind: 'turn_failed',
            urgency: 'high',
            title: `${incomplete ? '任务未完成' : '执行异常'} · ${sessionTitle}`,
            body: `${errText}\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
          })
          this.trackDispatch(Promise.resolve(this.opts.routeClientAlert?.(alert, cleanSubject)).then(() => {}))
          return
        }
        if (subscribers === 0 || durationMs >= cfg.settings.minTurnDurationMs) {
          const secLabel = durationMs >= 1000 ? `（耗时 ${Math.round(durationMs / 1000)}s）` : ''
          const alert = this.buildAlert({
            kind: 'turn_completed',
            urgency: 'normal',
            title: `任务已完成 · ${sessionTitle}`,
            body: `当前轮次已执行完毕${secLabel}，点击查看结果。\n主机：${hub.name}`,
            sessionId: event.sessionId,
            sessionTitle,
            engineId: meta?.engineId,
          })
          this.trackDispatch(Promise.resolve(this.opts.routeClientAlert?.(alert, cleanSubject)).then(() => {}))
        }
        return
      }
      default:
        return
    }
  }

  async notifyScopedClient(
    payload: {
      kind: NotificationEventKind
      title: string
      body: string
      deepLink?: string
      sessionId?: string
      sessionTitle?: string
      engineId?: string
      requestId?: string
      urgency?: 'high' | 'normal'
      ts?: number
    },
    targetSubject: string,
  ): Promise<{ ok: boolean }> {
    const cleanSubject = targetSubject.trim()
    if (!cleanSubject || !this.opts.routeClientAlert) return { ok: false }
    const alert = this.buildAlert({
      kind: payload.kind,
      urgency: payload.urgency ?? (payload.kind === 'turn_failed' ? 'high' : 'normal'),
      title: payload.title,
      body: payload.body,
      sessionId: payload.sessionId,
      sessionTitle: payload.sessionTitle,
      engineId: payload.engineId,
      requestId: payload.requestId,
      deepLink: payload.deepLink,
      ts: payload.ts,
    })
    const dispatchPromise = Promise.resolve(this.opts.routeClientAlert(alert, cleanSubject)).then(() => {})
    this.trackDispatch(dispatchPromise)
    await dispatchPromise
    return { ok: true }
  }

  async sendTest(opts?: {
    channelId?: string
    includeClientPush?: boolean
  }): Promise<NotificationTestResult> {
    this.store.reloadIfChangedOnDisk()
    const hub = this.opts.getHubInfo()
    const alert = this.buildAlert({
      kind: 'test',
      urgency: 'normal',
      title: `Lework 通知测试 · ${hub.name}`,
      body: '桌面端与第三方通道通知已连通，点击可直接回到 Lework。',
    })

    const cfg = this.store.getConfig()
    const targetChannelId = opts?.channelId?.trim() || undefined
    const shouldPushClients = targetChannelId
      ? opts?.includeClientPush === true
      : opts?.includeClientPush ?? cfg.settings.clientPushEnabled

    const results: NotificationDeliveryRecord[] = []

    if (shouldPushClients && this.opts.routeClientAlert) {
      const reached = await this.opts.routeClientAlert(alert)
      const rec = this.recordDelivery({
        alertKind: alert.kind,
        targetId: 'client_push',
        targetName: '客户端系统通知',
        targetType: 'client',
        ok: reached > 0,
        title: alert.title,
        detail: reached > 0 ? `已发送至 ${reached} 台设备` : undefined,
        error: reached > 0 ? undefined : '没有可接收提醒的设备，或发送失败',
      })
      results.push(rec)
    }

    let channelsToTest: StoredNotificationChannel[]
    if (targetChannelId) {
      const matched = cfg.channels.find(c => c.id === targetChannelId)
      if (!matched) {
        const missing = this.recordDelivery({
          alertKind: 'test',
          targetId: targetChannelId,
          targetName: targetChannelId,
          targetType: 'unknown',
          ok: false,
          title: alert.title,
          error: `未找到推送通道: ${targetChannelId}`,
        })
        return {
          ok: false,
          deliveredCount: 0,
          results: [missing],
          snapshot: this.getSnapshot(),
        }
      }
      channelsToTest = [matched]
    } else {
      channelsToTest = cfg.channels.filter(c => c.enabled)
    }

    const channelResults = await this.deliverToChannels(channelsToTest, alert)
    results.push(...channelResults)

    const deliveredCount = results.filter(r => r.ok).length
    const ok = results.length > 0 && deliveredCount > 0 && results.every(r => r.ok)
    return {
      ok,
      deliveredCount,
      results,
      snapshot: this.getSnapshot(),
    }
  }

  private async dispatchAlert(alert: NotificationAlert): Promise<void> {
    const cfg = this.store.getConfig()
    if (!cfg.settings.enabled) return

    if (cfg.settings.clientPushEnabled && this.opts.routeClientAlert) {
      const reached = await this.opts.routeClientAlert(alert)
      if (reached > 0) {
        this.recordDelivery({
          alertKind: alert.kind,
          targetId: 'client_push',
          targetName: '客户端系统通知',
          targetType: 'client',
          ok: true,
          title: alert.title,
          detail: `已发送至 ${reached} 台设备`,
        })
      }
    }

    const matchingChannels = cfg.channels.filter(ch => {
      if (!ch.enabled) return false
      if (alert.kind === 'test') return true
      if (ch.events.length === 0) return true
      return ch.events.includes(alert.kind)
    })

    if (matchingChannels.length > 0) {
      await this.deliverToChannels(matchingChannels, alert)
    }
  }

  private async deliverToChannels(
    channels: StoredNotificationChannel[],
    alert: NotificationAlert,
  ): Promise<NotificationDeliveryRecord[]> {
    const settled = await Promise.all(
      channels.map(async ch => {
        const adapter = this.registry.get(ch.type)
        if (!adapter) {
          return this.recordDelivery({
            alertKind: alert.kind,
            targetId: ch.id,
            targetName: ch.name,
            targetType: ch.type,
            ok: false,
            title: alert.title,
            error: `未注册的通道适配器: ${ch.type}`,
          })
        }
        try {
          const outcome = await adapter.send(ch, alert, this.fetchFn)
          return this.recordDelivery({
            alertKind: alert.kind,
            targetId: ch.id,
            targetName: ch.name,
            targetType: ch.type,
            ok: outcome.ok,
            title: alert.title,
            detail: outcome.detail,
            error: outcome.error,
          })
        } catch (err) {
          return this.recordDelivery({
            alertKind: alert.kind,
            targetId: ch.id,
            targetName: ch.name,
            targetType: ch.type,
            ok: false,
            title: alert.title,
            error: err instanceof Error ? err.message : String(err),
          })
        }
      }),
    )
    return settled
  }

  private toChannelSummary(ch: StoredNotificationChannel): NotificationChannelSummary {
    const adapter = this.registry.get(ch.type)
    return {
      id: ch.id,
      name: ch.name,
      type: ch.type,
      enabled: ch.enabled,
      events: [...ch.events],
      endpointPreview: adapter ? adapter.formatPreview(ch) : ch.url ?? ch.chatId ?? '',
      // Webhook URLs frequently carry credentials in the path or query. Keep them on the Hub.
      chatId: ch.chatId,
      apiBaseUrl: ch.apiBaseUrl,
      hasSecret: Boolean(ch.secret),
      hasBotToken: Boolean(ch.botToken),
      lastDelivery: this.lastDeliveryByTarget.get(ch.id),
    }
  }

  private buildAlert(input: {
    kind: NotificationAlertKind
    urgency: 'high' | 'normal'
    title: string
    body: string
    sessionId?: string
    sessionTitle?: string
    engineId?: string
    requestId?: string
    deepLink?: string
    ts?: number
  }): NotificationAlert {
    const hub = this.opts.getHubInfo()
    return {
      id: `ntf_${crypto.randomBytes(6).toString('hex')}`,
      kind: input.kind,
      urgency: input.urgency,
      title: input.title,
      body: input.body,
      hubId: hub.id,
      hubName: hub.name,
      sessionId: input.sessionId,
      sessionTitle: input.sessionTitle,
      engineId: input.engineId,
      requestId: input.requestId,
      deepLink: input.deepLink ?? buildSessionDeepLink(input.sessionId, hub.id),
      ts: input.ts ?? Date.now(),
    }
  }

  private recordDelivery(input: Omit<NotificationDeliveryRecord, 'id' | 'ts'>): NotificationDeliveryRecord {
    const rec: NotificationDeliveryRecord = {
      id: `dlv_${crypto.randomBytes(5).toString('hex')}`,
      ts: Date.now(),
      ...input,
    }
    this.recentDeliveries.unshift(rec)
    if (this.recentDeliveries.length > MAX_DELIVERY_HISTORY) {
      this.recentDeliveries.length = MAX_DELIVERY_HISTORY
    }
    this.lastDeliveryByTarget.set(rec.targetId, rec)
    return rec
  }

  private isEventEnabled(kind: NotificationEventKind): boolean {
    const cfg = this.store.getConfig()
    return cfg.settings.enabled && cfg.settings.events.includes(kind)
  }

  private approvalTimerKey(sessionId: string, requestId: string): string {
    return `${sessionId}::${requestId}`
  }

  private clearApprovalTimerKey(key: string): void {
    const prev = this.pendingApprovalTimers.get(key)
    if (prev) {
      clearTimeout(prev)
      this.pendingApprovalTimers.delete(key)
    }
  }

  private clearSessionApprovalTimers(sessionId: string): void {
    const prefix = `${sessionId}::`
    for (const [key, timer] of this.pendingApprovalTimers.entries()) {
      if (key.startsWith(prefix)) {
        clearTimeout(timer)
        this.pendingApprovalTimers.delete(key)
      }
    }
  }

  private rememberNotifiedRequest(requestId: string): void {
    this.notifiedRequestIds.add(requestId)
    if (this.notifiedRequestIds.size > MAX_NOTIFIED_REQUEST_IDS) {
      const oldest = this.notifiedRequestIds.values().next().value
      if (oldest) this.notifiedRequestIds.delete(oldest)
    }
  }

  private trackDispatch(promise: Promise<void>): void {
    this.inflightDispatches.add(promise)
    void promise.finally(() => {
      this.inflightDispatches.delete(promise)
    })
  }
}
