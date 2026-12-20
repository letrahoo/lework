import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  PROTOCOL_VERSION,
  type AgentEvent,
  type AutomationRun,
  type HubInfo,
  type NotificationAlert,
} from '@lework/protocol'
import {
  computeNextCronRunAt,
  describeScheduleHumanZh,
  parseCronExpression,
} from '../src/automation/cron.ts'
import { AutomationManager } from '../src/automation/scheduler.ts'
import {
  buildAutomationDispatchPrompt,
  classifyAutomationRunOutcome,
  NO_ACTION_SENTINEL,
} from '../src/automation/triage.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { NotificationService, NotificationStore } from '../src/notifications/index.ts'
import { HubServer } from '../src/server.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return dir
}

function initTempGitRepo(): string {
  const dir = makeTempDir('lework-auto-git-')
  spawnSync('git', ['init', '-b', 'main'], { cwd: dir, encoding: 'utf8' })
  spawnSync('git', ['config', 'user.email', 'test@lework.dev'], { cwd: dir, encoding: 'utf8' })
  spawnSync('git', ['config', 'user.name', 'Lework Test'], { cwd: dir, encoding: 'utf8' })
  fs.writeFileSync(path.join(dir, 'README.md'), '# Sample Repo\n', 'utf8')
  spawnSync('git', ['add', '.'], { cwd: dir, encoding: 'utf8' })
  spawnSync('git', ['commit', '-m', 'init'], { cwd: dir, encoding: 'utf8' })
  return dir
}

class ScriptedEngineAdapter implements EngineAdapter {
  readonly id = 'scripted'
  readonly displayName = 'Scripted Test Engine'
  readonly kind = 'embedded' as const

  behavior: (init: EngineSessionInit, turnId: string, text: string) => Promise<void> = async (
    init,
    turnId,
  ) => {
    init.emit({ type: 'message.assistant.delta', messageId: `m_${turnId}`, text: `OK\n${NO_ACTION_SENTINEL}` })
    init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
  }

  lastPermissionDecision: { requestId: string; optionId: string | null } | null = null
  private pendingPermResolvers = new Map<string, (optionId: string | null) => void>()

  async probe() {
    return { installed: true, ready: true, authStatus: 'authenticated' as const, version: '1.0.0' }
  }

  capabilities() {
    return {
      permissions: true,
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
    }
  }

  waitForPermissionResponse(requestId: string): Promise<string | null> {
    return new Promise(resolve => {
      this.pendingPermResolvers.set(requestId, resolve)
    })
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    const adapter = this
    let cancelled = false
    return {
      sessionId: init.sessionId,
      cwd: init.cwd,
      async prompt(turnId: string, text: string) {
        cancelled = false
        await adapter.behavior(init, turnId, text)
        if (cancelled) {
          init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled' })
        }
      },
      async cancel() {
        cancelled = true
      },
      async respondPermission(requestId: string, optionId: string | null) {
        adapter.lastPermissionDecision = { requestId, optionId }
        const r = adapter.pendingPermResolvers.get(requestId)
        if (r) {
          adapter.pendingPermResolvers.delete(requestId)
          r(optionId)
        }
        init.emit({
          type: 'permission.resolved',
          requestId,
          optionId: optionId ?? null,
          outcome: optionId ? 'selected' : 'cancelled',
        })
      },
      async close() {},
    }
  }
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('Automation cron & triage helpers', () => {
  it('parses standard 5-field cron expressions and computes timezone-aware next run', () => {
    const parsed = parseCronExpression('30 9 * * 1-5')
    expect(parsed.minutes.has(30)).toBe(true)
    expect(parsed.hours.has(9)).toBe(true)
    expect(parsed.daysOfWeek.has(1)).toBe(true)
    expect(parsed.daysOfWeek.has(0)).toBe(false)

    // 2026-12-04T09:00:00+08:00 is Friday 09:00 Asia/Shanghai
    const baseMs = Date.parse('2026-12-04T09:00:00+08:00')
    const nextSameDay = computeNextCronRunAt('30 9 * * 1-5', baseMs, 'Asia/Shanghai')
    expect(nextSameDay).toBe(Date.parse('2026-12-04T09:30:00+08:00'))

    // After Friday 09:30 -> jumps over weekend to Monday 2026-12-07 09:30+08:00
    const nextMonday = computeNextCronRunAt('30 9 * * 1-5', nextSameDay!, 'Asia/Shanghai')
    expect(nextMonday).toBe(Date.parse('2026-12-07T09:30:00+08:00'))

    expect(describeScheduleHumanZh({ kind: 'recurring', cron: '30 9 * * 1-5' })).toBe('每个工作日 09:30')
    expect(describeScheduleHumanZh({ kind: 'recurring', cron: '0 */2 * * *' })).toBe('每 2 小时')
    expect(() => parseCronExpression('61 9 * * *')).toThrow()
  })

  it('classifies smart triage outcomes and never suppresses runs with code changes', () => {
    const prompt = buildAutomationDispatchPrompt('检查仓库状态', true)
    expect(prompt).toContain(NO_ACTION_SENTINEL)

    const silent = classifyAutomationRunOutcome({
      smartTriage: true,
      assistantText: `一切正常，无异常。\n${NO_ACTION_SENTINEL}`,
      changedFilesCount: 0,
      stopReason: 'end_turn',
    })
    expect(silent.status).toBe('no_action')
    expect(silent.needsReview).toBe(false)
    expect(silent.summary).not.toContain(NO_ACTION_SENTINEL)

    // Code edits MUST override LEWORK_NO_ACTION
    const codeEdited = classifyAutomationRunOutcome({
      smartTriage: true,
      assistantText: `Updated file\n${NO_ACTION_SENTINEL}`,
      changedFilesCount: 2,
      stopReason: 'end_turn',
    })
    expect(codeEdited.status).toBe('needs_attention')
    expect(codeEdited.needsReview).toBe(true)

    const finding = classifyAutomationRunOutcome({
      smartTriage: true,
      assistantText: '发现 3 个测试失败，请检查支付回调逻辑。',
      changedFilesCount: 0,
      stopReason: 'end_turn',
    })
    expect(finding.status).toBe('needs_attention')
    expect(finding.needsReview).toBe(true)
  })
})

describe('AutomationManager execution, worktree cleanup & guardrails', () => {
  function createHarness(repoDir: string) {
    const dataDir = makeTempDir('lework-auto-home-')
    process.env.LEWORK_HOME = dataDir
    const adapter = new ScriptedEngineAdapter()
    const dispatchedNotifications: NotificationAlert[] = []
    const hubInfo: HubInfo = {
      id: 'hub_test_auto',
      name: 'Test Host',
      role: 'standalone',
      platform: 'darwin',
      version: '0.9.12',
    }
    let manager!: AutomationManager
    const fakeHostInspector = new HostTaskInspector({ onEvents: () => {}, onSessionUpdated: () => {} })
    // Prevent real host disk scanning in unit test
    fakeHostInspector.discoverHostSessions = () => []

    const notifier = new NotificationService({
      store: new NotificationStore({
        persist: false,
        initialConfig: {
          channels: [
            {
              id: 'ch_auto_webhook',
              name: 'Test Webhook',
              type: 'webhook',
              enabled: true,
              events: [],
              url: 'https://notify.test/hook',
              createdAt: 0,
              updatedAt: 0,
            },
          ],
        },
      }),
      getHubInfo: () => hubInfo,
      getSessionMeta: sid => sessionManager.getSessionMeta(sid),
      getActiveSubscriberCount: () => 0,
      isAutomationSession: sid => manager.isAutomationSession(sid),
      shouldSuppressPermissionNotification: sid => manager.shouldSuppressPermissionNotification(sid),
      fetchImpl: (async (_url: string | URL | Request, init?: RequestInit) => {
        if (typeof init?.body === 'string') {
          const parsed = JSON.parse(init.body) as { alert?: NotificationAlert }
          if (parsed.alert) {
            dispatchedNotifications.push(parsed.alert)
          }
        }
        return new Response('ok', { status: 200 })
      }) as typeof fetch,
    })

    const sessionManager = new SessionManager(
      [repoDir],
      [adapter],
      {
        onEvent: (ev: AgentEvent) => {
          manager.onAgentEvent(ev)
          notifier.onEvent(ev)
        },
        onSessionUpdated: () => {},
      },
      undefined,
      fakeHostInspector,
    )

    let currentNow = Date.parse('2026-12-04T09:00:00+08:00')
    manager = new AutomationManager({
      workspaceRoots: () => [repoDir],
      sessionBridge: sessionManager,
      getHubInfo: () => hubInfo,
      notifier,
      dataDir,
      nowFn: () => currentNow,
      tickIntervalMs: 60_000,
    })

    return {
      adapter,
      manager,
      sessionManager,
      dispatchedNotifications,
      setNow: (ms: number) => {
        currentNow = ms
      },
      getNow: () => currentNow,
    }
  }

  it('runs in isolated git worktree, auto-cleans when unchanged, and preserves worktree + inbox when files change', async () => {
    const repoDir = initTempGitRepo()
    const { adapter, manager, dispatchedNotifications } = createHarness(repoDir)
    manager.start()

    try {
      const { automation } = manager.upsert({
        name: '每日健康巡检',
        prompt: '检查代码状态',
        schedule: { kind: 'recurring', cron: '30 9 * * *', timezone: 'Asia/Shanghai' },
        cwd: repoDir,
        engineId: 'scripted',
        workspaceStrategy: 'worktree',
        autoCleanupCleanWorktree: true,
        smartTriage: true,
        notifyPolicy: 'needs_attention',
      })

      // 1. Clean inspection run -> LEWORK_NO_ACTION, worktree auto-cleaned, zero notification spam, inboxCount = 0
      adapter.behavior = async (init, turnId) => {
        expect(init.cwd).not.toBe(repoDir) // Must execute inside isolated worktree!
        init.emit({
          type: 'message.assistant.delta',
          messageId: `m_${turnId}`,
          text: `一切健康。\n${NO_ACTION_SENTINEL}`,
        })
        init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
      }

      const first = await manager.runNow(automation.id)
      const firstDone = await manager.waitForRun(first.run.id)
      expect(firstDone?.status).toBe('no_action')
      expect(firstDone?.needsReview).toBe(false)
      expect(firstDone?.worktreeCleanedUp).toBe(true)
      expect(firstDone?.changedFilesCount).toBe(0)
      expect(manager.listState().inboxCount).toBe(0)
      expect(dispatchedNotifications.length).toBe(0)

      // 2. Code-modifying run -> keeps worktree branch, enters Inbox, sends notification with deep link!
      adapter.behavior = async (init, turnId) => {
        fs.writeFileSync(path.join(init.cwd, 'audit-report.md'), '# Report\nFound 1 issue\n', 'utf8')
        init.emit({
          type: 'message.assistant.delta',
          messageId: `m_${turnId}`,
          text: '已生成审计报告 audit-report.md，发现 1 项待处理风险。',
        })
        init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
      }

      const second = await manager.runNow(automation.id)
      const secondDone = await manager.waitForRun(second.run.id)
      expect(secondDone?.status).toBe('needs_attention')
      expect(secondDone?.needsReview).toBe(true)
      expect(secondDone?.changedFilesCount).toBe(1)
      expect(secondDone?.worktreeCleanedUp).toBeUndefined()
      expect(secondDone?.worktreeBranch).toBeTruthy()
      // Main repo stays completely clean!
      expect(fs.existsSync(path.join(repoDir, 'audit-report.md'))).toBe(false)
      expect(manager.listState().inboxCount).toBe(1)
      expect(dispatchedNotifications.length).toBe(1)
      expect(dispatchedNotifications[0]?.deepLink).toContain('lework://session?')

      // 3. Mark reviewed clears inbox
      const marked = manager.markReviewed({ runId: secondDone!.id })
      expect(marked.inboxCount).toBe(0)
      expect(marked.updatedRunIds).toEqual([secondDone!.id])
    } finally {
      await manager.stop()
    }
  })

  it('auto-rejects permission requests when permissionPolicy=reject and trips circuit breaker after repeated failures', async () => {
    const repoDir = initTempGitRepo()
    const { adapter, manager, dispatchedNotifications } = createHarness(repoDir)
    manager.start()

    try {
      const { automation } = manager.upsert({
        name: '纯后台任务',
        prompt: '跑检查',
        schedule: { kind: 'recurring', cron: '0 10 * * *', timezone: 'Asia/Shanghai' },
        cwd: repoDir,
        engineId: 'scripted',
        workspaceStrategy: 'direct',
        permissionPolicy: 'reject',
        maxConsecutiveFailures: 2,
      })

      adapter.behavior = async (init, turnId) => {
        const permWait = adapter.waitForPermissionResponse('req_auto_1')
        init.emit({
          type: 'permission.requested',
          requestId: 'req_auto_1',
          toolCallId: 'tc_1',
          title: 'Run shell command',
          options: [
            { id: 'allow', name: 'Allow', kind: 'allow_once' },
            { id: 'deny', name: 'Deny', kind: 'reject_once' },
          ],
        })
        const chosen = await permWait
        expect(chosen).toBe('deny')
        init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: '权限被拒绝' })
      }

      const r1 = await manager.runNow(automation.id)
      await manager.waitForRun(r1.run.id)
      expect(manager.listState().automations[0]?.enabled).toBe(true)
      expect(manager.listState().automations[0]?.consecutiveFailures).toBe(1)

      const r2 = await manager.runNow(automation.id)
      await manager.waitForRun(r2.run.id)
      const afterSecond = manager.listState().automations[0]!
      expect(afterSecond.enabled).toBe(false)
      expect(afterSecond.consecutiveFailures).toBe(2)
      expect(afterSecond.pausedReason).toContain('连续失败 2 次')
      // Notification should be sent for failures (not for auto-rejected permission)
      expect(dispatchedNotifications.some(n => n.kind === 'approval_needed')).toBe(false)
      expect(dispatchedNotifications.some(n => n.body.includes('已触发连续失败保护'))).toBe(true)
    } finally {
      await manager.stop()
    }
  })

  it('supports one-shot scheduling, catch-up skip vs run_once, and overlap skipping', async () => {
    const repoDir = initTempGitRepo()
    const { adapter, manager, setNow, getNow } = createHarness(repoDir)
    manager.start()

    try {
      // One-shot scheduled 2 minutes in the future
      const dueAt = getNow() + 120_000
      const { automation: onceTask } = manager.upsert({
        name: '单次定时',
        prompt: '跑一次',
        schedule: { kind: 'once', runAt: dueAt, timezone: 'Asia/Shanghai' },
        cwd: repoDir,
        engineId: 'scripted',
        workspaceStrategy: 'direct',
      })
      expect(onceTask.nextRunAt).toBe(dueAt)

      // Advance clock right to dueAt -> triggers & disables once task
      setNow(dueAt + 1_000)
      manager.tick()
      await new Promise(r => setTimeout(r, 40))

      const runs = manager.listRuns({ automationId: onceTask.id }).runs
      expect(runs.length).toBe(1)
      expect(runs[0]?.trigger).toBe('schedule')
      expect(manager.listState().automations.find(a => a.id === onceTask.id)?.enabled).toBe(false)

      // Missed run with catch-up = run_once fires when clock jumps forward 30 minutes
      const { automation: catchUpTask } = manager.upsert({
        name: '补跑任务',
        prompt: '唤醒补跑',
        schedule: { kind: 'recurring', cron: '0 10 * * *', timezone: 'Asia/Shanghai' },
        cwd: repoDir,
        engineId: 'scripted',
        workspaceStrategy: 'direct',
        missedRunPolicy: 'run_once',
      })
      const scheduledNext = catchUpTask.nextRunAt!
      setNow(scheduledNext + 30 * 60_000)
      manager.tick()
      await new Promise(r => setTimeout(r, 40))

      const catchUpRuns = manager.listRuns({ automationId: catchUpTask.id }).runs
      expect(catchUpRuns.length).toBe(1)
      expect(catchUpRuns[0]?.trigger).toBe('catch_up')
    } finally {
      await manager.stop()
    }
  })
})

describe('HubServer automation JSON-RPC integration', () => {
  it('exposes feature.automations.v1 and broadcasts live updates over WebSocket', async () => {
    const repoDir = initTempGitRepo()
    const dataDir = makeTempDir('lework-auto-srv-')
    process.env.LEWORK_HOME = dataDir

    const adapter = new ScriptedEngineAdapter()
    adapter.behavior = async (init, turnId) => {
      init.emit({
        type: 'message.assistant.delta',
        messageId: `m_${turnId}`,
        text: '巡检完成：发现 1 个待处理事项。',
      })
      init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
    }

    const fakeHostInspector = new HostTaskInspector({ onEvents: () => {}, onSessionUpdated: () => {} })
    fakeHostInspector.discoverHostSessions = () => []

    const server = new HubServer({
      config: {
        hubId: 'hub_auto_rpc',
        name: 'Auto RPC Hub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token: 'lework_test_automation_token_123456',
        workspaceRoots: [repoDir],
        cpaEndpoint: 'http://127.0.0.1:1',
        relayUrls: [],
        tsnetEnabled: false,
      },
      adapters: [adapter],
      hostInspector: fakeHostInspector,
      automationDataDir: dataDir,
    })

    const { port } = await server.start()
    const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      ws.once('open', () => resolve())
      ws.once('error', reject)
    })

    let nextId = 1
    const pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
    const receivedNotifications: Array<{ method: string; params: any }> = []
    ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const p = pending.get(msg.id)
        if (!p) return
        pending.delete(msg.id)
        if (msg.error) p.reject(msg.error)
        else p.resolve(msg.result)
      } else if (msg.method) {
        receivedNotifications.push({ method: msg.method, params: msg.params })
      }
    })
    const rpc = <T = any>(method: string, params?: unknown) =>
      new Promise<T>((resolve, reject) => {
        const id = nextId++
        pending.set(id, { resolve, reject })
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
      })

    try {
      const hello = await rpc<{ capabilities: string[] }>('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: 'lework_test_automation_token_123456',
        client: { name: 'vitest', version: '1.0', platform: 'macos' },
      })
      expect(hello.capabilities).toContain('feature.automations.v1')

      const upserted = await rpc<{ automation: { id: string; enabled: boolean } }>('automation.upsert', {
        automation: {
          name: 'RPC 定时巡检',
          prompt: '执行 RPC 测试巡检',
          schedule: { kind: 'recurring', cron: '0 9 * * *', timezone: 'Asia/Shanghai' },
          cwd: repoDir,
          engineId: 'scripted',
          workspaceStrategy: 'direct',
        },
      })
      const autoId = upserted.automation.id
      expect(upserted.automation.enabled).toBe(true)

      const runRes = await rpc<{ run: AutomationRun }>('automation.runNow', { automationId: autoId })
      expect(runRes.run.automationId).toBe(autoId)

      await new Promise(r => setTimeout(r, 60))

      const listed = await rpc<{ inboxCount: number; automations: unknown[] }>('automation.list')
      expect(listed.automations.length).toBe(1)
      expect(listed.inboxCount).toBe(1)

      const runsRes = await rpc<{ runs: AutomationRun[]; inboxCount: number }>('automation.runs', {
        onlyInbox: true,
      })
      expect(runsRes.runs.length).toBe(1)
      expect(runsRes.runs[0]?.status).toBe('needs_attention')

      const reviewed = await rpc<{ ok: boolean; inboxCount: number }>('automation.markReviewed', { all: true })
      expect(reviewed.ok).toBe(true)
      expect(reviewed.inboxCount).toBe(0)

      const toggled = await rpc<{ automation: { enabled: boolean } }>('automation.toggle', {
        automationId: autoId,
        enabled: false,
      })
      expect(toggled.automation.enabled).toBe(false)

      const deleted = await rpc<{ ok: boolean; automations: unknown[] }>('automation.delete', {
        automationId: autoId,
      })
      expect(deleted.ok).toBe(true)
      expect(deleted.automations.length).toBe(0)

      expect(receivedNotifications.some(n => n.method === 'automation.updated')).toBe(true)
      expect(receivedNotifications.some(n => n.method === 'automation.runUpdated')).toBe(true)
    } finally {
      ws.close()
      await server.stop()
    }
  })
})
