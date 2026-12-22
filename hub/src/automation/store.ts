import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import type {
  AutomationDefinition,
  AutomationInput,
  AutomationRun,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import { computeNextScheduleRunAt, validateSchedule } from './cron.ts'

const MAX_STORED_RUNS = 300

interface PersistedAutomationsFile {
  version: 1
  automations: AutomationDefinition[]
}

interface PersistedRunsFile {
  version: 1
  runs: AutomationRun[]
}

export class AutomationStore {
  private loadedAutomationsPath: string | null = null
  private loadedRunsPath: string | null = null
  private automations = new Map<string, AutomationDefinition>()
  private runs: AutomationRun[] = []

  constructor(private readonly explicitDataDir?: string) {}

  private resolveDir(): string {
    return this.explicitDataDir ?? defaultDataDir()
  }

  private automationsFilePath(): string {
    return path.join(this.resolveDir(), 'automations.json')
  }

  private runsFilePath(): string {
    return path.join(this.resolveDir(), 'automation-runs.json')
  }

  private ensureAutomationsLoaded(): void {
    const target = this.automationsFilePath()
    if (this.loadedAutomationsPath === target) return
    this.loadedAutomationsPath = target
    this.automations.clear()
    try {
      if (!fs.existsSync(target)) return
      const raw = JSON.parse(fs.readFileSync(target, 'utf8')) as Partial<PersistedAutomationsFile>
      if (Array.isArray(raw?.automations)) {
        for (const item of raw.automations) {
          if (item && typeof item.id === 'string' && item.id.trim()) {
            this.automations.set(item.id, item)
          }
        }
      }
    } catch {
      // Corrupted or unreadable file: start clean without crashing hubd
    }
  }

  private ensureRunsLoaded(): void {
    const target = this.runsFilePath()
    if (this.loadedRunsPath === target) return
    this.loadedRunsPath = target
    this.runs = []
    try {
      if (!fs.existsSync(target)) return
      const raw = JSON.parse(fs.readFileSync(target, 'utf8')) as Partial<PersistedRunsFile>
      if (Array.isArray(raw?.runs)) {
        this.runs = raw.runs
          .filter(r => r && typeof r.id === 'string' && typeof r.automationId === 'string')
          .sort((a, b) => b.startedAt - a.startedAt)
          .slice(0, MAX_STORED_RUNS)
      }
    } catch {
      this.runs = []
    }
  }

  private persistAutomations(): void {
    const target = this.automationsFilePath()
    const dir = path.dirname(target)
    try {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
      const payload: PersistedAutomationsFile = {
        version: 1,
        automations: this.listAutomations(),
      }
      const tmp = `${target}.tmp.${process.pid}.${Date.now()}`
      fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + '\n', { mode: 0o600 })
      fs.renameSync(tmp, target)
    } catch {
      // Best-effort persistence in read-only sandboxes
    }
  }

  private persistRuns(): void {
    const target = this.runsFilePath()
    const dir = path.dirname(target)
    try {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
      const payload: PersistedRunsFile = {
        version: 1,
        runs: this.runs.slice(0, MAX_STORED_RUNS),
      }
      const tmp = `${target}.tmp.${process.pid}.${Date.now()}`
      fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + '\n', { mode: 0o600 })
      fs.renameSync(tmp, target)
    } catch {
      // Best-effort persistence
    }
  }

  listAutomations(): AutomationDefinition[] {
    this.ensureAutomationsLoaded()
    return [...this.automations.values()].sort((a, b) => {
      if (a.enabled !== b.enabled) return a.enabled ? -1 : 1
      const aNext = a.nextRunAt ?? Number.MAX_SAFE_INTEGER
      const bNext = b.nextRunAt ?? Number.MAX_SAFE_INTEGER
      if (aNext !== bNext) return aNext - bNext
      return b.updatedAt - a.updatedAt
    })
  }

  getAutomation(id: string): AutomationDefinition | undefined {
    this.ensureAutomationsLoaded()
    return this.automations.get(id)
  }

  upsertAutomation(
    input: AutomationInput,
    opts?: {
      resolvedCwd?: string
      nowMs?: number
      supportsAutoReviewEngine?: (engineId: string) => boolean
    },
  ): AutomationDefinition {
    this.ensureAutomationsLoaded()
    const now = opts?.nowMs ?? Date.now()
    const cleanName = input.name.trim()
    const cleanPrompt = input.prompt.trim()
    if (!cleanName) throw new Error('定时任务名称不能为空')
    if (!cleanPrompt) throw new Error('任务内容描述不能为空')

    const validatedSchedule = validateSchedule(input.schedule)
    const existing = input.id ? this.automations.get(input.id) : undefined
    const id = existing?.id ?? input.id?.trim() ?? `auto_${crypto.randomBytes(6).toString('hex')}`

    const enabled = input.enabled ?? existing?.enabled ?? true
    const workspaceStrategy = input.workspaceStrategy ?? existing?.workspaceStrategy ?? 'worktree'
    const mode =
      input.mode ??
      existing?.mode ??
      (workspaceStrategy === 'worktree' ? 'auto' : 'plan')
    if (mode === 'fullAccess') {
      throw new Error('请在交互式 Codex 会话中开启「完全访问」。')
    }
    const targetEngineId = input.engineId?.trim() ?? ''
    const supportsReview = targetEngineId
      ? opts?.supportsAutoReviewEngine
        ? opts.supportsAutoReviewEngine(targetEngineId)
        : targetEngineId === 'codex'
      : false
    if (mode === 'autoReview' && !supportsReview) {
      throw new Error('使用「由 Codex 审批」时，请指定 Codex 引擎。')
    }

    let nextRunAt: number | undefined
    if (enabled) {
      const computed = computeNextScheduleRunAt(validatedSchedule, now)
      if (validatedSchedule.kind === 'once' && computed === null) {
        throw new Error('单次执行时间必须晚于当前时间')
      }
      nextRunAt = computed ?? undefined
    }

    const def: AutomationDefinition = {
      id,
      name: cleanName,
      prompt: cleanPrompt,
      enabled,
      schedule: validatedSchedule,
      cwd: opts?.resolvedCwd ?? input.cwd.trim(),
      ...(input.workspaces?.length ? { workspaces: input.workspaces } : {}),
      ...(input.engineId?.trim() ? { engineId: input.engineId.trim() } : {}),
      ...(input.providerId?.trim() ? { providerId: input.providerId.trim() } : {}),
      ...(input.modelId?.trim() ? { modelId: input.modelId.trim() } : {}),
      ...(input.reasoningEffort ? { reasoningEffort: input.reasoningEffort } : {}),
      mode,
      workspaceStrategy,
      autoCleanupCleanWorktree:
        input.autoCleanupCleanWorktree ?? existing?.autoCleanupCleanWorktree ?? true,
      sessionStrategy: input.sessionStrategy ?? existing?.sessionStrategy ?? 'fresh',
      ...(existing?.persistentSessionId &&
      (input.sessionStrategy ?? existing.sessionStrategy) === 'reuse'
        ? { persistentSessionId: existing.persistentSessionId }
        : {}),
      permissionPolicy: input.permissionPolicy ?? existing?.permissionPolicy ?? 'remote_approval',
      approvalTimeoutSec: input.approvalTimeoutSec ?? existing?.approvalTimeoutSec ?? 600,
      timeoutSec: input.timeoutSec ?? existing?.timeoutSec ?? 900,
      overlapPolicy: input.overlapPolicy ?? existing?.overlapPolicy ?? 'skip',
      missedRunPolicy: input.missedRunPolicy ?? existing?.missedRunPolicy ?? 'skip',
      smartTriage: input.smartTriage ?? existing?.smartTriage ?? true,
      notifyPolicy: input.notifyPolicy ?? existing?.notifyPolicy ?? 'needs_attention',
      maxConsecutiveFailures:
        input.maxConsecutiveFailures ?? existing?.maxConsecutiveFailures ?? 3,
      consecutiveFailures: enabled ? 0 : existing?.consecutiveFailures ?? 0,
      ...(!enabled && existing?.pausedReason ? { pausedReason: existing.pausedReason } : {}),
      ...(nextRunAt !== undefined ? { nextRunAt } : {}),
      ...(existing?.lastRunAt !== undefined ? { lastRunAt: existing.lastRunAt } : {}),
      ...(existing?.lastRunId ? { lastRunId: existing.lastRunId } : {}),
      ...(existing?.lastRunStatus ? { lastRunStatus: existing.lastRunStatus } : {}),
      ...(existing?.lastRunSummary ? { lastRunSummary: existing.lastRunSummary } : {}),
      createdAt: existing?.createdAt ?? now,
      updatedAt: now,
    }

    this.automations.set(id, def)
    this.persistAutomations()
    return def
  }

  saveAutomation(def: AutomationDefinition): AutomationDefinition {
    this.ensureAutomationsLoaded()
    this.automations.set(def.id, def)
    this.persistAutomations()
    return def
  }

  deleteAutomation(id: string): boolean {
    this.ensureAutomationsLoaded()
    const removed = this.automations.delete(id)
    if (removed) {
      this.persistAutomations()
    }
    return removed
  }

  listRuns(opts?: {
    automationId?: string
    onlyInbox?: boolean
    limit?: number
  }): AutomationRun[] {
    this.ensureRunsLoaded()
    let list = this.runs
    if (opts?.automationId) {
      list = list.filter(r => r.automationId === opts.automationId)
    }
    if (opts?.onlyInbox) {
      list = list.filter(r => r.needsReview && !r.reviewedAt)
    }
    const maxItems = Math.min(Math.max(opts?.limit ?? 80, 1), 200)
    return list.slice(0, maxItems)
  }

  getRun(runId: string): AutomationRun | undefined {
    this.ensureRunsLoaded()
    return this.runs.find(r => r.id === runId)
  }

  saveRun(run: AutomationRun): AutomationRun {
    this.ensureRunsLoaded()
    const idx = this.runs.findIndex(r => r.id === run.id)
    if (idx >= 0) {
      this.runs[idx] = run
    } else {
      this.runs.unshift(run)
    }
    this.runs.sort((a, b) => b.startedAt - a.startedAt)
    if (this.runs.length > MAX_STORED_RUNS) {
      this.runs.length = MAX_STORED_RUNS
    }
    this.persistRuns()
    return run
  }

  markReviewed(
    opts: { runId?: string; all?: boolean },
    nowMs = Date.now(),
  ): { updatedRunIds: string[]; inboxCount: number } {
    this.ensureRunsLoaded()
    const updatedRunIds: string[] = []
    for (let i = 0; i < this.runs.length; i++) {
      const r = this.runs[i]!
      if (!r.needsReview || r.reviewedAt) continue
      if (opts.all || (opts.runId && r.id === opts.runId)) {
        this.runs[i] = { ...r, needsReview: false, reviewedAt: nowMs }
        updatedRunIds.push(r.id)
      }
    }
    if (updatedRunIds.length > 0) {
      this.persistRuns()
    }
    return {
      updatedRunIds,
      inboxCount: this.countInbox(),
    }
  }

  reconcileInterruptedRuns(nowMs = Date.now()): AutomationRun[] {
    this.ensureRunsLoaded()
    const interrupted: AutomationRun[] = []
    for (let i = 0; i < this.runs.length; i++) {
      const r = this.runs[i]!
      if (r.status === 'running' || r.status === 'queued' || r.status === 'waiting_permission') {
        const updated: AutomationRun = {
          ...r,
          status: 'failed',
          error: '主机服务重启导致该次运行中断',
          summary: '主机服务重启导致该次运行中断',
          needsReview: true,
          finishedAt: nowMs,
          durationMs: Math.max(0, nowMs - r.startedAt),
        }
        this.runs[i] = updated
        interrupted.push(updated)
      }
    }
    if (interrupted.length > 0) {
      this.persistRuns()
    }
    return interrupted
  }

  countInbox(): number {
    this.ensureRunsLoaded()
    let count = 0
    for (const r of this.runs) {
      if (r.needsReview && !r.reviewedAt) count++
    }
    return count
  }

  countRunning(): number {
    this.ensureRunsLoaded()
    let count = 0
    for (const r of this.runs) {
      if (r.status === 'running' || r.status === 'waiting_permission' || r.status === 'queued') {
        count++
      }
    }
    return count
  }
}
