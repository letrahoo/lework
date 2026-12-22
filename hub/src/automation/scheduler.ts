import { spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import type {
  AgentEvent,
  AutomationDefinition,
  AutomationInput,
  AutomationRun,
  AutomationSessionRef,
  AutomationTriggerSource,
  EngineInfo,
  HubInfo,
  ReasoningEffort,
  SessionMeta,
  SessionMode,
  SessionWorktreeInfo,
} from '@lework/protocol'
import { ErrorCode } from '@lework/protocol'
import { HubRpcError, resolveAllowedWorkspacePath } from '../security/path-guard.ts'
import {
  buildSessionDeepLink,
  type NotificationService,
} from '../notifications/index.ts'
import {
  cleanupSessionWorktree,
  inspectWorkspaceGitStatus,
} from '../storage/workspace-fs.ts'
import { computeNextScheduleRunAt, getHostTimezone } from './cron.ts'
import { AutomationStore } from './store.ts'
import { buildAutomationDispatchPrompt, classifyAutomationRunOutcome } from './triage.ts'

const TICK_INTERVAL_MS = 15_000
const NORMAL_DUE_GRACE_MS = 90_000
const CATCH_UP_MAX_WINDOW_MS = 6 * 60 * 60_000

export interface AutomationSessionBridge {
  listEngines(): Promise<EngineInfo[]>
  getEngineFamily?(engineId: string | undefined): string | undefined
  getSessionMeta(sessionId: string): SessionMeta | undefined
  createSession(opts: {
    engineId: string
    cwd: string
    workspaces?: string[]
    useWorktree?: boolean
    worktreeBranch?: string
    title?: string
    providerId?: string
    modelId?: string
    reasoningEffort?: ReasoningEffort
    mode?: SessionMode
    automation?: AutomationSessionRef
  }): Promise<SessionMeta>
  prompt(
    sessionId: string,
    text: string,
    overrides?: {
      providerId?: string
      modelId?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
    },
  ): Promise<{ turnId: string }>
  cancel(sessionId: string): Promise<void>
  respondPermission(
    sessionId: string,
    requestId: string,
    optionId: string | null,
    customInput?: string,
  ): Promise<void>
  markWorktreeCleanedUp?(sessionId: string, worktree: SessionWorktreeInfo): void
}

export interface AutomationManagerOptions {
  workspaceRoots: () => string[]
  sessionBridge: AutomationSessionBridge
  getHubInfo: () => HubInfo
  notifier?: NotificationService
  onAutomationsUpdated?: (payload: {
    automations: AutomationDefinition[]
    inboxCount: number
    runningCount: number
  }) => void
  onRunUpdated?: (payload: {
    run: AutomationRun
    inboxCount: number
    runningCount: number
  }) => void
  dataDir?: string
  nowFn?: () => number
  tickIntervalMs?: number
}

interface ActiveRunContext {
  run: AutomationRun
  automation: AutomationDefinition
  sessionId: string
  turnId?: string
  worktree?: SessionWorktreeInfo
  usedWorktree: boolean
  preRunDirtyFiles: Set<string>
  preRunHeadSha?: string
  assistantText: string
  lastAssistantMessageId?: string
  inputTokens: number
  outputTokens: number
  runTimer?: ReturnType<typeof setTimeout>
  approvalTimer?: ReturnType<typeof setTimeout>
  pendingPermissionRequestId?: string
  timedOut: boolean
  approvalTimedOut: boolean
  cancelled: boolean
  finalized: boolean
  donePromise: Promise<AutomationRun>
  resolveDone: (run: AutomationRun) => void
}

function slugifyBranchPart(name: string): string {
  const ascii = name
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 28)
  return ascii || 'task'
}

function readGitHeadSha(cwd: string): string | undefined {
  const res = spawnSync('git', ['rev-parse', 'HEAD'], {
    cwd,
    encoding: 'utf8',
    timeout: 3_000,
  })
  return res.status === 0 && res.stdout.trim() ? res.stdout.trim() : undefined
}

function listCommittedFilesSince(cwd: string, baseSha: string): string[] {
  const res = spawnSync('git', ['diff', '--name-only', `${baseSha}..HEAD`], {
    cwd,
    encoding: 'utf8',
    timeout: 4_000,
  })
  if (res.status !== 0 || !res.stdout) return []
  return res.stdout
    .split('\n')
    .map(l => l.trim())
    .filter(Boolean)
}

export class AutomationManager {
  private readonly store: AutomationStore
  private readonly activeByRunId = new Map<string, ActiveRunContext>()
  private readonly activeBySessionId = new Map<string, ActiveRunContext>()
  private readonly activeByAutomationId = new Map<string, ActiveRunContext>()
  private readonly recentlyFinalizedSessionIds = new Set<string>()
  private readonly queuedNextByAutomationId = new Map<
    string,
    { trigger: AutomationTriggerSource; scheduledFor?: number }
  >()
  private readonly nowFn: () => number
  private tickTimer: ReturnType<typeof setInterval> | null = null
  private nextWakeTimer: ReturnType<typeof setTimeout> | null = null
  private started = false
  private stopped = false

  constructor(private readonly opts: AutomationManagerOptions) {
    this.store = new AutomationStore(opts.dataDir)
    this.nowFn = opts.nowFn ?? (() => Date.now())
  }

  start(): void {
    if (this.started) return
    this.started = true
    this.stopped = false

    const now = this.nowFn()
    this.store.reconcileInterruptedRuns(now)
    this.reconcileSchedulesOnTick(now, { isStartup: true })

    const intervalMs = this.opts.tickIntervalMs ?? TICK_INTERVAL_MS
    this.tickTimer = setInterval(() => {
      if (!this.stopped) {
        this.reconcileSchedulesOnTick(this.nowFn(), { isStartup: false })
      }
    }, intervalMs)
    this.tickTimer.unref?.()
    this.scheduleExactNextWake()
  }

  async stop(): Promise<void> {
    this.stopped = true
    this.started = false
    if (this.tickTimer) {
      clearInterval(this.tickTimer)
      this.tickTimer = null
    }
    if (this.nextWakeTimer) {
      clearTimeout(this.nextWakeTimer)
      this.nextWakeTimer = null
    }
    this.queuedNextByAutomationId.clear()

    const actives = [...this.activeByRunId.values()]
    for (const ctx of actives) {
      this.clearTimers(ctx)
      ctx.cancelled = true
      await this.opts.sessionBridge.cancel(ctx.sessionId).catch(() => {})
      this.finalizeRun(ctx, { stopReason: 'cancelled', cancelled: true })
    }
  }

  /** Used by `NotificationDispatcher` to suppress duplicate generic turn notifications for automation runs. */
  isAutomationSession(sessionId: string): boolean {
    return this.activeBySessionId.has(sessionId) || this.recentlyFinalizedSessionIds.has(sessionId)
  }

  /** Used by `NotificationDispatcher` to suppress approval push when an automation auto-rejects permissions. */
  shouldSuppressPermissionNotification(sessionId: string): boolean {
    const ctx = this.activeBySessionId.get(sessionId)
    return Boolean(ctx && ctx.automation.permissionPolicy === 'reject')
  }

  countRunning(): number {
    return this.activeByRunId.size
  }

  listState(): {
    automations: AutomationDefinition[]
    inboxCount: number
    runningCount: number
    hostTimezone: string
  } {
    return {
      automations: this.store.listAutomations(),
      inboxCount: this.store.countInbox(),
      runningCount: this.activeByRunId.size,
      hostTimezone: getHostTimezone(),
    }
  }

  listRuns(opts?: {
    automationId?: string
    onlyInbox?: boolean
    limit?: number
  }): { runs: AutomationRun[]; inboxCount: number } {
    return {
      runs: this.store.listRuns(opts),
      inboxCount: this.store.countInbox(),
    }
  }

  upsert(input: AutomationInput): {
    automation: AutomationDefinition
    automations: AutomationDefinition[]
  } {
    const resolvedCwd = resolveAllowedWorkspacePath(input.cwd, this.opts.workspaceRoots())
    const resolvedWorkspaces = input.workspaces?.map(w =>
      resolveAllowedWorkspacePath(w, this.opts.workspaceRoots()),
    )
    let def: AutomationDefinition
    try {
      def = this.store.upsertAutomation(
        { ...input, ...(resolvedWorkspaces ? { workspaces: resolvedWorkspaces } : {}) },
        {
          resolvedCwd,
          nowMs: this.nowFn(),
          supportsAutoReviewEngine: engineId =>
            (this.opts.sessionBridge.getEngineFamily?.(engineId) ?? engineId) === 'codex',
        },
      )
    } catch (err) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        err instanceof Error ? err.message : String(err),
      )
    }
    this.scheduleExactNextWake()
    this.emitAutomationsUpdated()
    return {
      automation: def,
      automations: this.store.listAutomations(),
    }
  }

  delete(automationId: string): { ok: true; automations: AutomationDefinition[] } {
    const existing = this.store.getAutomation(automationId)
    if (!existing) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到定时任务：${automationId}`)
    }
    this.queuedNextByAutomationId.delete(automationId)
    this.store.deleteAutomation(automationId)
    this.scheduleExactNextWake()
    this.emitAutomationsUpdated()
    return { ok: true, automations: this.store.listAutomations() }
  }

  toggle(automationId: string, enabled: boolean): { automation: AutomationDefinition } {
    const existing = this.store.getAutomation(automationId)
    if (!existing) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到定时任务：${automationId}`)
    }
    const now = this.nowFn()
    let nextRunAt: number | undefined
    if (enabled) {
      try {
        const computed = computeNextScheduleRunAt(existing.schedule, now)
        if (existing.schedule.kind === 'once' && computed === null) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            '该单次任务的执行时间已过，请编辑新的执行时间后再启用',
          )
        }
        nextRunAt = computed ?? undefined
      } catch (err) {
        if (err instanceof HubRpcError) throw err
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          err instanceof Error ? err.message : String(err),
        )
      }
    } else {
      this.queuedNextByAutomationId.delete(automationId)
    }

    const updated: AutomationDefinition = {
      ...existing,
      enabled,
      ...(enabled ? { consecutiveFailures: 0, pausedReason: undefined } : {}),
      nextRunAt,
      updatedAt: now,
    }
    if (enabled) {
      delete updated.pausedReason
    }
    if (nextRunAt === undefined) {
      delete updated.nextRunAt
    }

    this.store.saveAutomation(updated)
    this.scheduleExactNextWake()
    this.emitAutomationsUpdated()
    return { automation: updated }
  }

  async runNow(automationId: string): Promise<{ run: AutomationRun }> {
    const existing = this.store.getAutomation(automationId)
    if (!existing) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到定时任务：${automationId}`)
    }
    if (this.activeByAutomationId.has(automationId)) {
      if (existing.overlapPolicy === 'cancel_previous') {
        const active = this.activeByAutomationId.get(automationId)!
        await this.cancelRun(active.run.id).catch(() => {})
      } else {
        throw new HubRpcError(
          ErrorCode.Conflict,
          '该定时任务正在运行中，请等待完成或先停止当前运行',
        )
      }
    }
    const run = await this.launchRun(existing, 'manual')
    return { run }
  }

  async cancelRun(runId: string): Promise<{ run: AutomationRun }> {
    const ctx = this.activeByRunId.get(runId)
    if (!ctx) {
      const stored = this.store.getRun(runId)
      if (!stored) {
        throw new HubRpcError(ErrorCode.NotFound, `未找到运行记录：${runId}`)
      }
      return { run: stored }
    }
    ctx.cancelled = true
    this.clearTimers(ctx)
    await this.opts.sessionBridge.cancel(ctx.sessionId).catch(() => {})
    const finalized = this.finalizeRun(ctx, { stopReason: 'cancelled', cancelled: true })
    return { run: finalized }
  }

  markReviewed(opts: { runId?: string; all?: boolean }): {
    ok: true
    inboxCount: number
    updatedRunIds: string[]
  } {
    const res = this.store.markReviewed(opts, this.nowFn())
    for (const id of res.updatedRunIds) {
      const updated = this.store.getRun(id)
      if (updated) this.emitRunUpdated(updated)
    }
    this.emitAutomationsUpdated()
    return { ok: true, inboxCount: res.inboxCount, updatedRunIds: res.updatedRunIds }
  }

  /** Wait for an active run to finish (useful in tests & CLI run). */
  waitForRun(runId: string): Promise<AutomationRun | undefined> {
    const ctx = this.activeByRunId.get(runId)
    if (ctx) return ctx.donePromise
    return Promise.resolve(this.store.getRun(runId))
  }

  /** Hook called by HubServer for every SessionManager AgentEvent. */
  onAgentEvent(event: AgentEvent): void {
    const ctx = this.activeBySessionId.get(event.sessionId)
    if (!ctx || ctx.finalized) return

    switch (event.type) {
      case 'message.assistant.delta': {
        if (
          ctx.lastAssistantMessageId &&
          event.messageId &&
          event.messageId !== ctx.lastAssistantMessageId &&
          ctx.assistantText.length > 0 &&
          !ctx.assistantText.endsWith('\n')
        ) {
          ctx.assistantText += '\n\n'
        }
        if (event.messageId) {
          ctx.lastAssistantMessageId = event.messageId
        }
        ctx.assistantText += event.text
        break
      }
      case 'usage': {
        ctx.inputTokens += Math.max(0, event.inputTokens || 0)
        ctx.outputTokens += Math.max(0, event.outputTokens || 0)
        break
      }
      case 'permission.requested': {
        ctx.pendingPermissionRequestId = event.requestId
        if (ctx.automation.permissionPolicy === 'reject') {
          const rejectOpt = event.options.find(
            o => o.kind === 'reject_once' || o.kind === 'reject_always',
          )
          void this.opts.sessionBridge
            .respondPermission(event.sessionId, event.requestId, rejectOpt?.id ?? null)
            .catch(() => {})
          return
        }
        // Remote approval mode: surface waiting state & arm approval timeout
        ctx.run = this.store.saveRun({
          ...ctx.run,
          status: 'waiting_permission',
          summary: `等待确认：${event.title.replace(/\s+/g, ' ').trim().slice(0, 120)}`,
        })
        this.emitRunUpdated(ctx.run)
        this.armApprovalTimer(ctx, event.requestId, event.options)
        break
      }
      case 'permission.resolved': {
        if (ctx.pendingPermissionRequestId === event.requestId) {
          ctx.pendingPermissionRequestId = undefined
        }
        if (ctx.approvalTimer) {
          clearTimeout(ctx.approvalTimer)
          ctx.approvalTimer = undefined
        }
        if (!ctx.finalized && ctx.run.status === 'waiting_permission') {
          ctx.run = this.store.saveRun({
            ...ctx.run,
            status: 'running',
          })
          this.emitRunUpdated(ctx.run)
        }
        break
      }
      case 'turn.done': {
        if (ctx.turnId && event.turnId && event.turnId !== ctx.turnId) {
          return
        }
        this.finalizeRun(ctx, {
          stopReason: event.stopReason,
          error: event.error,
          timedOut: ctx.timedOut || ctx.approvalTimedOut,
          cancelled: ctx.cancelled || event.stopReason === 'cancelled',
        })
        break
      }
    }
  }

  /** Exposed for deterministic unit testing of due-tick & catch-up behavior. */
  tick(nowMs?: number): void {
    this.reconcileSchedulesOnTick(nowMs ?? this.nowFn(), { isStartup: false })
  }

  private reconcileSchedulesOnTick(now: number, opts: { isStartup: boolean }): void {
    const defs = this.store.listAutomations()
    let mutatedAny = false

    for (const def of defs) {
      if (!def.enabled) continue

      if (def.nextRunAt === undefined) {
        const computed = computeNextScheduleRunAt(def.schedule, now)
        if (computed !== null) {
          this.store.saveAutomation({ ...def, nextRunAt: computed, updatedAt: now })
          mutatedAny = true
        } else if (def.schedule.kind === 'once') {
          const paused: AutomationDefinition = {
            ...def,
            enabled: false,
            pausedReason: '单次执行时间已过期',
            updatedAt: now,
          }
          delete paused.nextRunAt
          this.store.saveAutomation(paused)
          mutatedAny = true
        }
        continue
      }

      if (def.nextRunAt > now) continue

      const dueAt = def.nextRunAt
      const lagMs = now - dueAt

      // Compute next occurrence strictly after `now` BEFORE launching to avoid double firing
      const nextAfterNow =
        def.schedule.kind === 'recurring'
          ? computeNextScheduleRunAt(def.schedule, now) ?? undefined
          : undefined

      const updatedDef: AutomationDefinition = {
        ...def,
        ...(def.schedule.kind === 'once'
          ? { enabled: false, pausedReason: '单次定时任务已触发' }
          : {}),
        updatedAt: now,
      }
      if (nextAfterNow !== undefined) {
        updatedDef.nextRunAt = nextAfterNow
      } else {
        delete updatedDef.nextRunAt
      }
      this.store.saveAutomation(updatedDef)
      mutatedAny = true

      if (lagMs <= NORMAL_DUE_GRACE_MS) {
        void this.handleScheduledTrigger(updatedDef, 'schedule', dueAt)
      } else if (
        def.missedRunPolicy === 'run_once' &&
        lagMs <= CATCH_UP_MAX_WINDOW_MS
      ) {
        void this.handleScheduledTrigger(updatedDef, 'catch_up', dueAt)
      } else if (opts.isStartup || lagMs > NORMAL_DUE_GRACE_MS) {
        // Missed while host slept or stopped and catch-up is disabled (or beyond window): skip silently.
        if (def.schedule.kind === 'once') {
          this.store.saveAutomation({
            ...updatedDef,
            pausedReason: '主机休眠期间错过了预定时间，已按策略跳过',
          })
        }
      }
    }

    if (mutatedAny) {
      this.emitAutomationsUpdated()
    }
    this.scheduleExactNextWake()
  }

  private scheduleExactNextWake(): void {
    if (this.nextWakeTimer) {
      clearTimeout(this.nextWakeTimer)
      this.nextWakeTimer = null
    }
    if (!this.started || this.stopped) return

    const now = this.nowFn()
    let earliest: number | null = null
    for (const def of this.store.listAutomations()) {
      if (!def.enabled || def.nextRunAt === undefined) continue
      if (earliest === null || def.nextRunAt < earliest) {
        earliest = def.nextRunAt
      }
    }
    if (earliest === null) return

    const delayMs = Math.min(Math.max(50, earliest - now + 20), 2_147_000_000)
    this.nextWakeTimer = setTimeout(() => {
      this.nextWakeTimer = null
      if (!this.stopped) {
        this.reconcileSchedulesOnTick(this.nowFn(), { isStartup: false })
      }
    }, delayMs)
    this.nextWakeTimer.unref?.()
  }

  private async handleScheduledTrigger(
    def: AutomationDefinition,
    trigger: AutomationTriggerSource,
    scheduledFor: number,
  ): Promise<void> {
    const active = this.activeByAutomationId.get(def.id)
    if (active) {
      if (def.overlapPolicy === 'skip') {
        const now = this.nowFn()
        const skippedRun: AutomationRun = {
          id: `run_${crypto.randomBytes(6).toString('hex')}`,
          automationId: def.id,
          automationName: def.name,
          trigger,
          status: 'skipped',
          cwd: def.cwd,
          summary: '上一次运行尚未结束，已按防重入策略跳过本次触发',
          needsReview: false,
          scheduledFor,
          startedAt: now,
          finishedAt: now,
          durationMs: 0,
        }
        this.store.saveRun(skippedRun)
        this.updateAutomationLastRun(def.id, skippedRun)
        this.emitRunUpdated(skippedRun)
        this.emitAutomationsUpdated()
        return
      }
      if (def.overlapPolicy === 'queue') {
        this.queuedNextByAutomationId.set(def.id, { trigger, scheduledFor })
        return
      }
      if (def.overlapPolicy === 'cancel_previous') {
        await this.cancelRun(active.run.id).catch(() => {})
      }
    }

    try {
      await this.launchRun(def, trigger, scheduledFor)
    } catch {
      // Launch failure already persisted & emitted as failed run inside launchRun
    }
  }

  private async selectEngineId(preferredEngineId?: string): Promise<string> {
    const engines = await this.opts.sessionBridge.listEngines()
    if (preferredEngineId?.trim()) {
      const exact = engines.find(e => e.id === preferredEngineId.trim())
      if (exact && exact.status.installed) return exact.id
      throw new Error(`指定的引擎「${preferredEngineId}」未安装或不可用`)
    }
    const nonMock = engines.filter(e => e.id !== 'mock')
    const order = ['claude', 'codex', 'agy', 'pi', 'dsh']
    for (const id of order) {
      const candidate = nonMock.find(e => e.id === id && e.status.installed && e.status.ready)
      if (candidate) return candidate.id
    }
    const anyReady = nonMock.find(e => e.status.installed && e.status.ready)
    if (anyReady) return anyReady.id
    const anyInstalled = nonMock.find(e => e.status.installed)
    if (anyInstalled) return anyInstalled.id
    const mockEngine = engines.find(e => e.id === 'mock' && e.status.ready)
    if (mockEngine) return mockEngine.id
    throw new Error('当前主机没有可用的编码引擎')
  }

  private async launchRun(
    def: AutomationDefinition,
    trigger: AutomationTriggerSource,
    scheduledFor?: number,
  ): Promise<AutomationRun> {
    const now = this.nowFn()
    const runId = `run_${crypto.randomBytes(6).toString('hex')}`

    let run: AutomationRun = {
      id: runId,
      automationId: def.id,
      automationName: def.name,
      trigger,
      status: 'running',
      cwd: def.cwd,
      ...(def.engineId ? { engineId: def.engineId } : {}),
      ...(def.modelId ? { modelId: def.modelId } : {}),
      needsReview: false,
      ...(scheduledFor !== undefined ? { scheduledFor } : {}),
      startedAt: now,
    }
    this.store.saveRun(run)
    this.updateAutomationLastRun(def.id, run)
    this.emitRunUpdated(run)
    this.emitAutomationsUpdated()

    let resolveDone!: (r: AutomationRun) => void
    const donePromise = new Promise<AutomationRun>(resolve => {
      resolveDone = resolve
    })

    try {
      const resolvedCwd = resolveAllowedWorkspacePath(def.cwd, this.opts.workspaceRoots())
      const engineId = await this.selectEngineId(def.engineId)

      let isGitRepo = false
      let preRunDirtyFiles = new Set<string>()
      let preRunHeadSha: string | undefined
      try {
        const st = inspectWorkspaceGitStatus(resolvedCwd, this.opts.workspaceRoots())
        isGitRepo = st.isGitRepo
        if (isGitRepo) {
          preRunDirtyFiles = new Set(st.files.map(f => f.path))
          preRunHeadSha = readGitHeadSha(resolvedCwd)
        }
      } catch {
        isGitRepo = false
      }

      const wantWorktree = def.workspaceStrategy === 'worktree' && isGitRepo
      const automationRef: AutomationSessionRef = {
        automationId: def.id,
        automationName: def.name,
        runId,
      }

      let sessionMeta: SessionMeta | undefined
      if (def.sessionStrategy === 'reuse' && def.persistentSessionId) {
        const existingSess = this.opts.sessionBridge.getSessionMeta(def.persistentSessionId)
        if (existingSess && existingSess.state !== 'closed' && existingSess.engineId === engineId) {
          sessionMeta = existingSess
        }
      }

      if (!sessionMeta) {
        const worktreeBranch = wantWorktree
          ? `auto/${slugifyBranchPart(def.name)}-${runId.slice(-6)}`
          : undefined
        sessionMeta = await this.opts.sessionBridge.createSession({
          engineId,
          cwd: resolvedCwd,
          ...(def.workspaces?.length ? { workspaces: def.workspaces } : {}),
          ...(wantWorktree ? { useWorktree: true, worktreeBranch } : {}),
          title: `定时 · ${def.name}`,
          ...(def.providerId ? { providerId: def.providerId } : {}),
          ...(def.modelId ? { modelId: def.modelId } : {}),
          ...(def.reasoningEffort ? { reasoningEffort: def.reasoningEffort } : {}),
          mode: def.mode,
          automation: automationRef,
        })
        if (def.sessionStrategy === 'reuse') {
          const latestDef = this.store.getAutomation(def.id)
          if (latestDef) {
            this.store.saveAutomation({
              ...latestDef,
              persistentSessionId: sessionMeta.id,
              updatedAt: this.nowFn(),
            })
          }
        }
      }

      run = this.store.saveRun({
        ...run,
        sessionId: sessionMeta.id,
        engineId: sessionMeta.engineId,
        ...(sessionMeta.model ? { modelId: sessionMeta.model } : {}),
        ...(sessionMeta.worktree?.branch ? { worktreeBranch: sessionMeta.worktree.branch } : {}),
      })

      const ctx: ActiveRunContext = {
        run,
        automation: def,
        sessionId: sessionMeta.id,
        worktree: sessionMeta.worktree,
        usedWorktree: Boolean(sessionMeta.worktree),
        preRunDirtyFiles,
        preRunHeadSha,
        assistantText: '',
        inputTokens: 0,
        outputTokens: 0,
        timedOut: false,
        approvalTimedOut: false,
        cancelled: false,
        finalized: false,
        donePromise,
        resolveDone,
      }

      this.activeByRunId.set(run.id, ctx)
      this.activeBySessionId.set(sessionMeta.id, ctx)
      this.activeByAutomationId.set(def.id, ctx)
      this.emitRunUpdated(run)
      this.emitAutomationsUpdated()

      // Arm run execution timeout
      const timeoutMs = Math.max(30, def.timeoutSec) * 1_000
      ctx.runTimer = setTimeout(() => {
        if (ctx.finalized) return
        ctx.timedOut = true
        void this.opts.sessionBridge.cancel(ctx.sessionId).catch(() => {})
        this.finalizeRun(ctx, {
          stopReason: 'error',
          timedOut: true,
          error: `执行超过 ${Math.round(def.timeoutSec / 60)} 分钟超时限制，已自动中止`,
        })
      }, timeoutMs)
      ctx.runTimer.unref?.()

      const dispatchText = buildAutomationDispatchPrompt(def.prompt, def.smartTriage)
      const { turnId } = await this.opts.sessionBridge.prompt(sessionMeta.id, dispatchText, {
        ...(def.providerId ? { providerId: def.providerId } : {}),
        ...(def.modelId ? { modelId: def.modelId } : {}),
        ...(def.reasoningEffort ? { reasoningEffort: def.reasoningEffort } : {}),
        mode: def.mode,
      })
      ctx.turnId = turnId
      return ctx.run
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err)
      const finishedAt = this.nowFn()
      const failedRun: AutomationRun = {
        ...run,
        status: 'failed',
        error: msg.slice(0, 400),
        summary: msg.slice(0, 220),
        needsReview: true,
        finishedAt,
        durationMs: Math.max(0, finishedAt - run.startedAt),
      }
      this.store.saveRun(failedRun)
      this.applyFailureCircuitBreaker(def.id, failedRun)
      this.emitRunUpdated(failedRun)
      this.emitAutomationsUpdated()
      this.dispatchRunNotification(def, failedRun)
      resolveDone(failedRun)
      return failedRun
    }
  }

  private armApprovalTimer(
    ctx: ActiveRunContext,
    requestId: string,
    options: Array<{ id: string; kind: string }>,
  ): void {
    if (ctx.approvalTimer) {
      clearTimeout(ctx.approvalTimer)
      ctx.approvalTimer = undefined
    }
    const timeoutMs = Math.max(30, ctx.automation.approvalTimeoutSec) * 1_000
    ctx.approvalTimer = setTimeout(() => {
      if (ctx.finalized) return
      ctx.approvalTimedOut = true
      const rejectOpt = options.find(
        o => o.kind === 'reject_once' || o.kind === 'reject_always',
      )
      void this.opts.sessionBridge
        .respondPermission(ctx.sessionId, requestId, rejectOpt?.id ?? null)
        .catch(() => {})
      void this.opts.sessionBridge.cancel(ctx.sessionId).catch(() => {})
      this.finalizeRun(ctx, {
        stopReason: 'error',
        timedOut: true,
        error: `等待远程权限审批超过 ${Math.round(ctx.automation.approvalTimeoutSec / 60)} 分钟，已自动拒绝并中止`,
      })
    }, timeoutMs)
    ctx.approvalTimer.unref?.()
  }

  private clearTimers(ctx: ActiveRunContext): void {
    if (ctx.runTimer) {
      clearTimeout(ctx.runTimer)
      ctx.runTimer = undefined
    }
    if (ctx.approvalTimer) {
      clearTimeout(ctx.approvalTimer)
      ctx.approvalTimer = undefined
    }
  }

  private inspectChangedFilesCount(ctx: ActiveRunContext): number {
    try {
      const targetDir = ctx.worktree?.worktreePath ?? ctx.run.cwd
      const roots = ctx.worktree?.worktreePath
        ? [ctx.worktree.worktreePath, ...this.opts.workspaceRoots()]
        : this.opts.workspaceRoots()
      const status = inspectWorkspaceGitStatus(targetDir, roots)
      if (!status.isGitRepo) return 0

      const changedSet = new Set<string>()
      if (ctx.usedWorktree) {
        for (const f of status.files) changedSet.add(f.path)
        if (ctx.worktree?.baseCommitSha) {
          for (const f of listCommittedFilesSince(targetDir, ctx.worktree.baseCommitSha)) {
            changedSet.add(f)
          }
        }
      } else {
        for (const f of status.files) {
          if (!ctx.preRunDirtyFiles.has(f.path)) {
            changedSet.add(f.path)
          }
        }
        if (ctx.preRunHeadSha) {
          for (const f of listCommittedFilesSince(targetDir, ctx.preRunHeadSha)) {
            changedSet.add(f)
          }
        }
      }
      return changedSet.size
    } catch {
      return 0
    }
  }

  private finalizeRun(
    ctx: ActiveRunContext,
    outcome: {
      stopReason?: string
      error?: string
      timedOut?: boolean
      cancelled?: boolean
    },
  ): AutomationRun {
    if (ctx.finalized) return ctx.run
    ctx.finalized = true
    this.clearTimers(ctx)

    this.activeByRunId.delete(ctx.run.id)
    if (this.activeBySessionId.get(ctx.sessionId) === ctx) {
      this.activeBySessionId.delete(ctx.sessionId)
    }
    this.recentlyFinalizedSessionIds.add(ctx.sessionId)
    const clearRecent = setTimeout(() => {
      this.recentlyFinalizedSessionIds.delete(ctx.sessionId)
    }, 1_000)
    clearRecent.unref?.()
    if (this.activeByAutomationId.get(ctx.automation.id) === ctx) {
      this.activeByAutomationId.delete(ctx.automation.id)
    }

    const changedFilesCount = this.inspectChangedFilesCount(ctx)
    const classified = classifyAutomationRunOutcome({
      smartTriage: ctx.automation.smartTriage,
      assistantText: ctx.assistantText,
      changedFilesCount,
      stopReason: outcome.stopReason,
      error: outcome.error,
      timedOut: outcome.timedOut,
      cancelled: outcome.cancelled,
    })

    // Auto-cleanup untouched worktree when no files were edited or committed
    let worktreeCleanedUp: boolean | undefined
    if (
      ctx.usedWorktree &&
      ctx.worktree &&
      ctx.automation.autoCleanupCleanWorktree &&
      changedFilesCount === 0 &&
      (classified.status === 'no_action' ||
        classified.status === 'needs_attention' ||
        classified.status === 'succeeded' ||
        classified.status === 'cancelled')
    ) {
      try {
        const res = cleanupSessionWorktree(ctx.worktree)
        if (res.cleanedUp) {
          worktreeCleanedUp = true
          this.opts.sessionBridge.markWorktreeCleanedUp?.(ctx.sessionId, {
            ...ctx.worktree,
            cleanedUp: true,
          })
        }
      } catch {
        // Non-fatal cleanup error
      }
    }

    const finishedAt = this.nowFn()
    const finalRun: AutomationRun = {
      ...ctx.run,
      status: classified.status,
      summary: classified.summary,
      ...(outcome.error ? { error: outcome.error.slice(0, 400) } : {}),
      changedFilesCount,
      ...(worktreeCleanedUp ? { worktreeCleanedUp: true } : {}),
      ...(ctx.inputTokens > 0 ? { inputTokens: ctx.inputTokens } : {}),
      ...(ctx.outputTokens > 0 ? { outputTokens: ctx.outputTokens } : {}),
      needsReview: classified.needsReview,
      finishedAt,
      durationMs: Math.max(0, finishedAt - ctx.run.startedAt),
    }
    ctx.run = this.store.saveRun(finalRun)

    const isFailure = finalRun.status === 'failed' || finalRun.status === 'timed_out'
    let circuitBreakerTripped = false
    if (isFailure) {
      circuitBreakerTripped = this.applyFailureCircuitBreaker(ctx.automation.id, finalRun)
    } else {
      const curDef = this.store.getAutomation(ctx.automation.id)
      if (curDef) {
        const nextDef: AutomationDefinition = {
          ...curDef,
          consecutiveFailures: 0,
          lastRunAt: finalRun.startedAt,
          lastRunId: finalRun.id,
          lastRunStatus: finalRun.status,
          lastRunSummary: finalRun.summary,
          updatedAt: finishedAt,
        }
        if (curDef.schedule.kind === 'once' && finalRun.status !== 'cancelled') {
          nextDef.enabled = false
          nextDef.pausedReason = '单次定时任务已执行完成'
          delete nextDef.nextRunAt
        } else if (curDef.enabled) {
          delete nextDef.pausedReason
        }
        this.store.saveAutomation(nextDef)
      }
    }

    this.emitRunUpdated(finalRun)
    this.emitAutomationsUpdated()
    this.dispatchRunNotification(ctx.automation, finalRun, circuitBreakerTripped)
    ctx.resolveDone(finalRun)

    // Drain coalesced queued run if overlapPolicy === 'queue'
    const queued = this.queuedNextByAutomationId.get(ctx.automation.id)
    if (queued && !this.stopped) {
      this.queuedNextByAutomationId.delete(ctx.automation.id)
      const latestDef = this.store.getAutomation(ctx.automation.id)
      if (latestDef && latestDef.enabled) {
        void this.launchRun(latestDef, queued.trigger, queued.scheduledFor)
      }
    }

    return finalRun
  }

  private updateAutomationLastRun(automationId: string, run: AutomationRun): void {
    const def = this.store.getAutomation(automationId)
    if (!def) return
    this.store.saveAutomation({
      ...def,
      lastRunAt: run.startedAt,
      lastRunId: run.id,
      lastRunStatus: run.status,
      ...(run.summary ? { lastRunSummary: run.summary } : {}),
      updatedAt: this.nowFn(),
    })
  }

  private applyFailureCircuitBreaker(automationId: string, run: AutomationRun): boolean {
    const def = this.store.getAutomation(automationId)
    if (!def) return false
    const nextFailures = def.consecutiveFailures + 1
    const shouldPause =
      def.maxConsecutiveFailures > 0 && nextFailures >= def.maxConsecutiveFailures
    const nextDef: AutomationDefinition = {
      ...def,
      consecutiveFailures: nextFailures,
      lastRunAt: run.startedAt,
      lastRunId: run.id,
      lastRunStatus: run.status,
      ...(run.summary ? { lastRunSummary: run.summary } : {}),
      updatedAt: this.nowFn(),
    }
    if (shouldPause) {
      nextDef.enabled = false
      nextDef.pausedReason = `连续失败 ${nextFailures} 次，已自动暂停以防持续消耗额度`
      delete nextDef.nextRunAt
    }
    this.store.saveAutomation(nextDef)
    return shouldPause
  }

  private dispatchRunNotification(
    def: AutomationDefinition,
    run: AutomationRun,
    circuitBreakerTripped = false,
  ): void {
    if (!this.opts.notifier) return
    if (def.notifyPolicy === 'never') return
    if (run.status === 'cancelled' || run.status === 'skipped') return

    const isAlert =
      run.status === 'needs_attention' ||
      run.status === 'failed' ||
      run.status === 'timed_out'
    if (def.notifyPolicy === 'needs_attention' && !isAlert) {
      return
    }

    const hub = this.opts.getHubInfo()
    const deepLink = run.sessionId
      ? buildSessionDeepLink(run.sessionId, hub.id)
      : `lework://session?hubId=${encodeURIComponent(hub.id)}`

    const isFailure = run.status === 'failed' || run.status === 'timed_out'
    const changeHint =
      (run.changedFilesCount ?? 0) > 0 ? `\n代码变更：${run.changedFilesCount} 个文件` : ''
    const breakerHint = circuitBreakerTripped
      ? '\n⚠️ 已触发连续失败保护并自动暂停该定时任务。'
      : ''

    const title = isFailure
      ? `定时任务失败 · ${def.name}`
      : run.status === 'needs_attention'
        ? `定时任务待查看 · ${def.name}`
        : `定时任务已完成 · ${def.name}`
    const body = `${run.summary || '点击查看本次运行详情'}${changeHint}${breakerHint}\n主机：${hub.name}`

    void this.opts.notifier.notifyCustom({
      kind: isFailure ? 'turn_failed' : 'turn_completed',
      title,
      body,
      deepLink,
      sessionId: run.sessionId,
      sessionTitle: def.name,
    })
  }

  private emitAutomationsUpdated(): void {
    this.opts.onAutomationsUpdated?.({
      automations: this.store.listAutomations(),
      inboxCount: this.store.countInbox(),
      runningCount: this.activeByRunId.size,
    })
  }

  private emitRunUpdated(run: AutomationRun): void {
    this.opts.onRunUpdated?.({
      run,
      inboxCount: this.store.countInbox(),
      runningCount: this.activeByRunId.size,
    })
  }
}
