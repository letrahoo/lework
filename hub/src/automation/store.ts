import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import type {
  AutomationDefinition,
  AutomationInput,
  AutomationRun,
  ViewerRole,
} from '@lework/protocol'
import { OWNER_SUBJECT } from '../config.ts'
import { defaultDataDir } from '../platform/index.ts'
import { computeNextScheduleRunAt, validateSchedule } from './cron.ts'

const MAX_STORED_RUNS = 300

export interface AutomationOwnerIdentity {
  role: ViewerRole
  subject: string
}

export type StoredAutomationDefinition = AutomationDefinition & {
  ownerRole?: ViewerRole
  ownerSubject?: string
}

export type StoredAutomationRun = AutomationRun & {
  ownerRole?: ViewerRole
  ownerSubject?: string
}

export function resolveStoredOwner(record: {
  ownerRole?: ViewerRole
  ownerSubject?: string
}): AutomationOwnerIdentity {
  const role: ViewerRole = record.ownerRole ?? 'owner'
  const rawSub = record.ownerSubject?.trim()
  const subject = role === 'owner' ? OWNER_SUBJECT : rawSub || `legacy:${role}`
  return { role, subject }
}

export function stripAutomationOwner(def: StoredAutomationDefinition): AutomationDefinition {
  const { ownerRole: _r, ownerSubject: _s, ...wire } = def
  return wire
}

export function stripRunOwner(run: StoredAutomationRun): AutomationRun {
  const { ownerRole: _r, ownerSubject: _s, ...wire } = run
  return wire
}

interface PersistedAutomationsFile {
  version: 1
  automations: StoredAutomationDefinition[]
}

interface PersistedRunsFile {
  version: 1
  runs: StoredAutomationRun[]
}

export class AutomationStore {
  private loadedAutomationsPath: string | null = null
  private loadedRunsPath: string | null = null
  private automations = new Map<string, StoredAutomationDefinition>()
  private runs: StoredAutomationRun[] = []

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

  listAutomations(ownerSubject?: string): StoredAutomationDefinition[] {
    this.ensureAutomationsLoaded()
    const target = ownerSubject?.trim()
    const items = target
      ? [...this.automations.values()].filter(def => resolveStoredOwner(def).subject === target)
      : [...this.automations.values()]
    return items.sort((a, b) => {
      if (a.enabled !== b.enabled) return a.enabled ? -1 : 1
      const aNext = a.nextRunAt ?? Number.MAX_SAFE_INTEGER
      const bNext = b.nextRunAt ?? Number.MAX_SAFE_INTEGER
      if (aNext !== bNext) return aNext - bNext
      return b.updatedAt - a.updatedAt
    })
  }

  getAutomation(id: string): StoredAutomationDefinition | undefined {
    this.ensureAutomationsLoaded()
    return this.automations.get(id)
  }

  upsertAutomation(
    input: AutomationInput,
    opts?: {
      resolvedCwd?: string
      nowMs?: number
      supportsAutoReviewEngine?: (engineId: string) => boolean
      owner?: AutomationOwnerIdentity
    },
  ): StoredAutomationDefinition {
    this.ensureAutomationsLoaded()
    const now = opts?.nowMs ?? Date.now()
    const cleanName = input.name.trim()
    const cleanPrompt = input.prompt.trim()
    if (!cleanName) throw new Error('定时任务名称不能为空')
    if (!cleanPrompt) throw new Error('任务内容描述不能为空')

    const validatedSchedule = validateSchedule(input.schedule)
    const existing = input.id ? this.automations.get(input.id) : undefined
    const owner = opts?.owner ?? (existing ? resolveStoredOwner(existing) : { role: 'owner' as ViewerRole, subject: OWNER_SUBJECT })
    const id = existing?.id ?? input.id?.trim() ?? `auto_${crypto.randomBytes(6).toString('hex')}`

    const enabled = input.enabled ?? existing?.enabled ?? true
    const defaultWorkspaceStrategy = owner.role === 'owner' ? 'worktree' : 'direct'
    const workspaceStrategy = input.workspaceStrategy ?? existing?.workspaceStrategy ?? defaultWorkspaceStrategy
    const mode =
      input.mode ??
      existing?.mode ??
      (workspaceStrategy === 'worktree' || owner.role !== 'owner' ? 'auto' : 'plan')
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

    const def: StoredAutomationDefinition = {
      id,
      ...(owner.role !== 'owner' ? { ownerRole: owner.role, ownerSubject: owner.subject } : {}),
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

  saveAutomation(def: StoredAutomationDefinition): StoredAutomationDefinition {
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
    ownerSubject?: string
  }): StoredAutomationRun[] {
    this.ensureRunsLoaded()
    let list = this.runs
    if (opts?.ownerSubject?.trim()) {
      const target = opts.ownerSubject.trim()
      list = list.filter(r => resolveStoredOwner(r).subject === target)
    }
    if (opts?.automationId) {
      list = list.filter(r => r.automationId === opts.automationId)
    }
    if (opts?.onlyInbox) {
      list = list.filter(r => r.needsReview && !r.reviewedAt)
    }
    const maxItems = Math.min(Math.max(opts?.limit ?? 80, 1), 200)
    return list.slice(0, maxItems)
  }

  getRun(runId: string): StoredAutomationRun | undefined {
    this.ensureRunsLoaded()
    return this.runs.find(r => r.id === runId)
  }

  saveRun(run: StoredAutomationRun): StoredAutomationRun {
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
    opts: { runId?: string; all?: boolean; ownerSubject?: string },
    nowMs = Date.now(),
  ): { updatedRunIds: string[]; inboxCount: number } {
    this.ensureRunsLoaded()
    const targetSubject = opts.ownerSubject?.trim()
    const updatedRunIds: string[] = []
    for (let i = 0; i < this.runs.length; i++) {
      const r = this.runs[i]!
      if (targetSubject && resolveStoredOwner(r).subject !== targetSubject) continue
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
      inboxCount: this.countInbox(targetSubject),
    }
  }

  reconcileInterruptedRuns(nowMs = Date.now()): StoredAutomationRun[] {
    this.ensureRunsLoaded()
    const interrupted: StoredAutomationRun[] = []
    for (let i = 0; i < this.runs.length; i++) {
      const r = this.runs[i]!
      if (r.status === 'running' || r.status === 'queued' || r.status === 'waiting_permission') {
        const updated: StoredAutomationRun = {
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

  countInbox(ownerSubject?: string): number {
    this.ensureRunsLoaded()
    const target = ownerSubject?.trim()
    let count = 0
    for (const r of this.runs) {
      if (target && resolveStoredOwner(r).subject !== target) continue
      if (r.needsReview && !r.reviewedAt) count++
    }
    return count
  }

  countRunning(ownerSubject?: string): number {
    this.ensureRunsLoaded()
    const target = ownerSubject?.trim()
    let count = 0
    for (const r of this.runs) {
      if (target && resolveStoredOwner(r).subject !== target) continue
      if (r.status === 'running' || r.status === 'waiting_permission' || r.status === 'queued') {
        count++
      }
    }
    return count
  }
}
