import { describe, expect, it } from 'vitest'
import {
  AutomationDefinition,
  AutomationInput,
  AutomationRun,
  Methods,
  Notifications,
  SessionMeta,
} from '../src/index.ts'

describe('Scheduled Automations protocol schema', () => {
  it('validates AutomationInput, AutomationDefinition, AutomationRun and SessionMeta.automation', () => {
    const input = AutomationInput.parse({
      name: '每日提交汇总',
      prompt: '汇总过去 24 小时提交与风险',
      schedule: { kind: 'recurring', cron: '30 9 * * 1-5', timezone: 'Asia/Shanghai' },
      cwd: '/Users/dev/lework',
      mode: 'plan',
      workspaceStrategy: 'worktree',
      smartTriage: true,
      permissionPolicy: 'remote_approval',
      notifyPolicy: 'needs_attention',
    })
    expect(input.name).toBe('每日提交汇总')

    const def = AutomationDefinition.parse({
      id: 'auto_daily01',
      name: input.name,
      prompt: input.prompt,
      enabled: true,
      schedule: input.schedule,
      cwd: input.cwd,
      mode: 'plan',
      workspaceStrategy: 'worktree',
      autoCleanupCleanWorktree: true,
      sessionStrategy: 'fresh',
      permissionPolicy: 'remote_approval',
      approvalTimeoutSec: 600,
      timeoutSec: 900,
      overlapPolicy: 'skip',
      missedRunPolicy: 'skip',
      smartTriage: true,
      notifyPolicy: 'needs_attention',
      maxConsecutiveFailures: 3,
      consecutiveFailures: 0,
      nextRunAt: 1764811800000,
      createdAt: 1764725400000,
      updatedAt: 1764725400000,
    })
    expect(def.id).toBe('auto_daily01')

    const run = AutomationRun.parse({
      id: 'run_01',
      automationId: def.id,
      automationName: def.name,
      trigger: 'schedule',
      status: 'needs_attention',
      sessionId: 'sess_auto_01',
      engineId: 'claude',
      cwd: def.cwd,
      worktreeBranch: 'auto/daily-01',
      changedFilesCount: 2,
      summary: '发现 2 个待修复测试失败',
      needsReview: true,
      startedAt: 1764811800000,
      finishedAt: 1764811845000,
      durationMs: 45_000,
    })
    expect(run.needsReview).toBe(true)

    const session = SessionMeta.parse({
      id: 'sess_auto_01',
      engineId: 'claude',
      cwd: def.cwd,
      title: '定时 · 每日提交汇总',
      state: 'idle',
      createdAt: 1764811800000,
      updatedAt: 1764811845000,
      lastSeq: 5,
      automation: {
        automationId: def.id,
        automationName: def.name,
        runId: run.id,
      },
    })
    expect(session.automation?.runId).toBe('run_01')
  })

  it('validates all automation RPC methods and server push notifications', () => {
    const listRes = Methods['automation.list'].result.parse({
      automations: [],
      inboxCount: 2,
      runningCount: 1,
      hostTimezone: 'Asia/Shanghai',
    })
    expect(listRes.inboxCount).toBe(2)

    const markParams = Methods['automation.markReviewed'].params.parse({ all: true })
    expect(markParams.all).toBe(true)

    const updatedNotif = Notifications['automation.updated'].parse({
      automations: [],
      inboxCount: 0,
      runningCount: 0,
    })
    expect(updatedNotif.runningCount).toBe(0)

    const runNotif = Notifications['automation.runUpdated'].parse({
      run: {
        id: 'run_silent',
        automationId: 'auto_1',
        automationName: '健康巡检',
        trigger: 'schedule',
        status: 'no_action',
        cwd: '/tmp/repo',
        summary: '本次检查无异常',
        needsReview: false,
        startedAt: 1764811800000,
        finishedAt: 1764811810000,
        durationMs: 10_000,
      },
      inboxCount: 0,
      runningCount: 0,
    })
    expect(runNotif.run.status).toBe('no_action')
  })
})
