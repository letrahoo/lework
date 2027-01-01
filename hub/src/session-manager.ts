import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import {
  ErrorCode,
  type AgentEvent,
  type AgentEventBody,
  type ArtifactContentResult,
  type ArtifactInfo,
  type AutomationSessionRef,
  type CheckpointInfo,
  type EngineInfo,
  type EngineModelSpec,
  type GitApplyWorktreeMode,
  type GitApplyWorktreeResult,
  type GrantSpec,
  type ModelOption,
  type PlanEntry,
  type PromptFileAttachment,
  type PromptImageAttachment,
  type ReasoningEffort,
  type SessionCancelQueuedResult,
  type SessionEditQueuedResult,
  type SessionForkOrigin,
  type SessionForkParams,
  type SessionForkPreviewResult,
  type SessionForkResult,
  type SessionForkStrategy,
  type SessionMeta,
  type SessionMode,
  type SessionSearchParams,
  type SessionSearchResult,
  type SessionSendQueuedNowResult,
  type SessionWorktreeInfo,
  type TopicRole,
  type ViewerRole,
} from '@lework/protocol'
import { OWNER_SUBJECT } from './config.ts'
import { inferTopicRoleFromText, type TopicContextSnapshot } from './storage/topic-context.ts'
import type {
  EngineAdapter,
  EngineSession,
  StagedPromptFile,
  StagedPromptImage,
  TurnExecutionContext,
} from './engines/types.ts'

export interface ViewerIdentity {
  role: ViewerRole
  subject: string
  label?: string
}

export function normalizeViewerIdentity(viewer?: ViewerIdentity | ViewerRole): ViewerIdentity {
  if (!viewer) {
    return { role: 'owner', subject: OWNER_SUBJECT }
  }
  if (typeof viewer === 'string') {
    return {
      role: viewer,
      subject: viewer === 'owner' ? OWNER_SUBJECT : `legacy:${viewer}`,
    }
  }
  const trimmed = viewer.subject?.trim() ?? ''
  return {
    role: viewer.role,
    subject: trimmed || (viewer.role === 'owner' ? OWNER_SUBJECT : `legacy:${viewer.role}`),
    ...(viewer.label ? { label: viewer.label } : {}),
  }
}
import type { BrowserManager } from './browser/manager.ts'
import type { ControlMcpManager } from './control-mcp/manager.ts'
import { needsClaudeHistoryRecovery } from './engines/claude-history-recovery.ts'
import { CODEX_SUBAGENT_READ_ONLY } from './engines/codex-adapter.ts'
import { formatEngineTurnError } from './engines/network-error.ts'
import { discoverEngineSlashCommands } from './engines/slash-commands.ts'
import { defaultDataDir, SleepInhibitor } from './platform/index.ts'
import type { ModelRegistry } from './registry/model-registry.ts'
import { isExternalProviderId } from './registry/provider-adapters.ts'
import { assertNotSensitive, HubRpcError, isSensitivePath, resolveAllowedWorkspacePath } from './security/path-guard.ts'
import { IdleUpdateGate } from './updates/idle-gate.ts'
import {
  listSessionArtifacts,
  readSessionArtifact,
  type ArtifactSessionContext,
} from './storage/artifacts.ts'
import {
  buildTerminalImagePrompt,
  formatDisplayAttachmentSummary,
  linkSessionAttachmentAlias,
  removeSessionAttachments,
  stagePromptFilesForSession,
  stagePromptImagesForSession,
  sweepExpiredArchivedAttachments,
} from './storage/attachment-store.ts'
import { HostTaskInspector, TerminalApprovalError } from './storage/host-history.ts'
import { isFilesystemRoot } from './storage/host-history/common.ts'
import { ConversationSearchIndex, type SearchableSessionSource } from './storage/search-index.ts'
import { extractLatestPlanFromEvents } from './storage/host-history/plan-steps.ts'
import { hasCurrentAutoTitle, SessionMetadataStore } from './storage/session-metadata.ts'
import {
  extractSessionTitleSignals,
  generateHeuristicSessionTitle,
  generateLlmSessionTitle,
  resolveHostAutoTitleFallbackCandidate,
  shouldAttemptAutoTitleRefresh,
  type ResolvedTitleModelCandidate,
} from './storage/session-title.ts'
import {
  applySessionWorktreeToBase,
  CheckpointManager,
  cleanupSessionWorktree,
  createSessionWorktree,
  getManagedWorktreesRoot,
  restoreSessionWorktreeIfNeeded,
} from './storage/workspace-fs.ts'
import type { PreparedSessionTerminalContext } from './terminal/terminal-manager.ts'

import { HandoffHistory, handoffContext, type TaskRecord } from './storage/task-handoff.ts'
import {
  buildForkMemoryInjectionPrefix,
  buildForkMemoryTimelineEvent,
  buildStructuredFallbackMemory,
  compressSessionMemory,
  extractForkMemorySnapshot,
  suggestForkSessionTitle,
} from './storage/session-memory-fork.ts'

const MAX_EVENTS_PER_SESSION = 20_000

function checkModeForEngine(engineId: string | undefined, mode?: SessionMode, engineFamily?: string): void {
  const family = engineFamily?.trim().toLowerCase() || engineId
  if (mode === 'fullAccess' && family !== 'codex') {
    throw new HubRpcError(ErrorCode.InvalidParams, '「完全访问」仅适用于 Codex 会话。')
  }
  if (mode === 'autoReview' && family !== 'codex') {
    throw new HubRpcError(ErrorCode.InvalidParams, '「由 Codex 审批」仅适用于 Codex 会话。')
  }
}

interface QueuedTurnItem {
  topicSync?: TaskRecord['pendingTopic']
  engineId?: string
  turnId: string
  rawText: string
  displayUserText: string
  stagedImages: StagedPromptImage[]
  stagedFiles: StagedPromptFile[]
  providerId?: string
  modelId?: string
  reasoningEffort?: ReasoningEffort
  mode?: SessionMode
  turnContext?: TurnExecutionContext
  allowedWorkspaceRoots?: string[]
}

type HandoffOptions = Partial<QueuedTurnItem> & { recoverRejectedHistory?: boolean }

interface ManagedSession {
  meta: SessionMeta
  autoTitle: string
  originalCwd?: string
  originalWorkspaces?: string[]
  handoffPrefix?: string
  handle: EngineSession
  events: AgentEvent[]
  baseSeq: number
  queuedTurns: QueuedTurnItem[]
  turnGeneration: number
  activeTurnId?: string
  activeTurnDoneEmitted?: boolean
  activeTurnFailed?: boolean
  activeTurnPauseQueue?: boolean
  activeTopicGeneration?: number
  cancelInFlight?: Promise<void>
  cancelled?: boolean
  closed?: boolean
  nativeId?: string
  providerId?: string
  extraEnv?: NodeJS.ProcessEnv
  pendingProviderReopen?: boolean
  ownerRole?: ViewerRole
  ownerTokenKid?: string
  ownerSubject?: string
}

function hasWorkingSubagents(session: ManagedSession): boolean {
  return session.handle?.liveSubagents?.list().some(({ summary }) =>
    summary.state === 'running' || summary.state === 'waiting_permission') ?? false
}

const FORK_HOT_MIN_CHARS_FOR_LLM = 8_000
const FORK_HOT_MIN_MESSAGES_FOR_LLM = 6
const FORK_HOT_LLM_TIMEOUT_MS = 5_500
const FORK_PREVIEW_MIN_CHARS_FOR_LLM = 4_000
const FORK_PREVIEW_MIN_MESSAGES_FOR_LLM = 4
const FORK_PREVIEW_LLM_TIMEOUT_MS = 10_000

function isNativeForkUnsupportedError(err: unknown): boolean {
  const msg = (err instanceof Error ? err.message : String(err ?? '')).toLowerCase()
  return (
    msg.includes('暂不支持会话分支') ||
    msg.includes('尚无可供分支的消息节点') ||
    msg.includes('method not found') ||
    msg.includes('-32601') ||
    msg.includes('not supported') ||
    msg.includes('unsupported') ||
    msg.includes('does not support fork')
  )
}

export interface SessionManagerCallbacks {
  sessionTopic?: (meta: SessionMeta) => string | undefined
  onEvent: (event: AgentEvent) => void
  onSessionUpdated: (meta: SessionMeta) => void
}

export class SessionManager {
  private readonly adapters = new Map<string, EngineAdapter>()
  private readonly pluginAdapterIds = new Set<string>()
  private readonly sessions = new Map<string, ManagedSession>()
  private readonly history = new HandoffHistory()
  private readonly tasks = new Map<string, TaskRecord>()
  private readonly openingEngine = new Map<string, AbortController>()
  private readonly dispatching = new Set<string>()
  private readonly pendingCloses = new Map<string, Promise<void>>()
  private readonly sleepInhibitor = new SleepInhibitor()
  private readonly checkpoints = new CheckpointManager()
  private readonly metaStore = new SessionMetadataStore()
  private readonly explicitlyClearedTopicRoleIds = new Set<string>()
  private readonly hostInspector: HostTaskInspector
  private readonly searchIndex = new ConversationSearchIndex()
  private archivedAttachmentSweepTimer: ReturnType<typeof setInterval> | null = null
  private titleBackfillTimer: ReturnType<typeof setTimeout> | null = null
  private readonly titleRefreshInFlight = new Set<string>()
  private readonly titleAbortControllers = new Set<AbortController>()
  private titleActiveLlmCount = 0
  private readonly titlePendingQueue: string[] = []
  private claudeCliTitleBackoffUntil = 0
  private closedAll = false
  private terminalOccupancyChecker?: (sessionId: string) => boolean
  private browserManager?: BrowserManager
  private browserDataDir?: string
  private controlMcpManager?: ControlMcpManager

  private readonly workspaceRootsProvider: () => string[]

  constructor(
    workspaceRoots: string[] | (() => string[]),
    adapters: EngineAdapter[],
    private readonly callbacks: SessionManagerCallbacks,
    private readonly registry?: ModelRegistry,
    customHostInspector?: HostTaskInspector,
    readonly updateGate: IdleUpdateGate = new IdleUpdateGate(),
  ) {
    this.workspaceRootsProvider = typeof workspaceRoots === 'function' ? workspaceRoots : () => workspaceRoots
    const inspectorCallbacks = {
      onEvents: (events: AgentEvent[]) => {
        if (events.length > 0) this.updateGate.noteActivity()
        for (const ev of events) {
          // Only broadcast host-tailed events if not superseded by a Hub-managed session
          if (!this.isSupersededByHubSession(ev.sessionId)) {
            this.callbacks.onEvent(ev)
          }
        }
      },
      onSessionUpdated: (meta: SessionMeta) => {
        this.updateGate.noteActivity()
        if (!this.isSupersededByHubSession(meta.id)) {
          const decorated = this.metaStore.applyToMeta(meta)
          this.callbacks.onSessionUpdated(decorated)
          if (meta.state === 'idle' && !decorated.customTitle) {
            this.scheduleAutoTitleRefresh(meta.id)
          }
        }
      },
    }
    if (customHostInspector) {
      customHostInspector.setCallbacks(inspectorCallbacks)
      customHostInspector.setMetaStore(this.metaStore)
      this.hostInspector = customHostInspector
    } else {
      this.hostInspector = new HostTaskInspector(inspectorCallbacks)
      this.hostInspector.setMetaStore(this.metaStore)
    }
    for (const record of this.history.records()) {
      record.meta.state = 'idle'
      record.meta.queuedPrompts = undefined
      record.meta.turnStartedAt = undefined
      this.tasks.set(record.meta.id, record)
    }
    for (const adapter of adapters) {
      this.adapters.set(adapter.id, adapter)
    }
  }

  getWorkspaceRoots(): string[] {
    return this.workspaceRootsProvider()
  }

  setTerminalOccupancyChecker(checker: (sessionId: string) => boolean): void {
    this.terminalOccupancyChecker = checker
  }

  registerAdapter(adapter: EngineAdapter, opts?: { isPlugin?: boolean }): void {
    this.adapters.set(adapter.id, adapter)
    if (opts?.isPlugin) {
      this.pluginAdapterIds.add(adapter.id)
    }
    if (adapter.capabilities().requiresWorkspace === false) {
      for (const record of this.tasks.values()) {
        if (record.meta.engineId !== adapter.id) continue
        const rawCwd = record.meta.cwd?.trim() ?? ''
        if (!rawCwd) continue
        const stored = this.metaStore.get(record.meta.id)
        if (stored?.customCwd?.trim()) continue
        const ownerRole = this.resolveSessionOwnerRole(record.meta.id)
        if (rawCwd.startsWith('assistant://') || ownerRole !== 'owner') {
          record.meta = { ...record.meta, cwd: '', workspaces: undefined }
          this.history.save(record, [])
        }
      }
    }
  }

  getEngineFamily(engineId: string | undefined): string | undefined {
    if (!engineId) return undefined
    const adapter = this.adapters.get(engineId)
    return adapter?.engineFamily?.trim().toLowerCase() || adapter?.id || engineId
  }

  setBrowserManager(manager: BrowserManager, dataDir?: string): void {
    this.browserManager = manager
    this.browserDataDir = dataDir
  }

  setControlMcpManager(manager: ControlMcpManager): void {
    this.controlMcpManager = manager
  }

  private async resolveSessionMcpBindings(sessionId: string) {
    const [browserMcp, browserBridge] = this.browserManager
      ? await Promise.all([
          this.browserManager.getSessionMcpConfig(sessionId).catch(() => null),
          this.browserManager.getDirectToolBridge(sessionId).catch(() => null),
        ])
      : [null, null]
    const controlMcp = this.controlMcpManager?.getSessionMcpConfig(sessionId) ?? null
    const controlBridge = this.controlMcpManager?.getDirectToolBridge(sessionId) ?? null
    return {
      ...(browserMcp ? { browserMcp } : {}),
      ...(browserBridge ? { browserBridge } : {}),
      ...(controlMcp ? { controlMcp } : {}),
      ...(controlBridge ? { controlBridge } : {}),
    }
  }

  notifyBrowserArtifactCaptured(sessionId: string): void {
    const managed = this.sessions.get(sessionId)
    if (!managed || managed.closed) return
    try {
      const count = this.listArtifacts(sessionId).length
      if (managed.meta.artifactCount !== count) {
        managed.meta.artifactCount = count > 0 ? count : undefined
        managed.meta = this.decorateManagedMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
      }
    } catch {
      // ignore if session was closed concurrently
    }
  }

  private shouldPersistManagedSession(engineId: string, ownerRole: ViewerRole): boolean {
    return this.pluginAdapterIds.has(engineId) || ownerRole !== 'owner'
  }

  private buildTaskOwnershipFields(
    ownerRole: ViewerRole | undefined,
    ownerSubject: string | undefined,
    ownerTokenKid?: string,
  ): Pick<TaskRecord, 'ownerRole' | 'ownerSubject' | 'ownerTokenKid'> {
    const role: ViewerRole = ownerRole ?? 'owner'
    const subject = ownerSubject?.trim() || (role === 'owner' ? OWNER_SUBJECT : `legacy:${role}`)
    if (role === 'owner' && subject === OWNER_SUBJECT && !ownerTokenKid) {
      return {}
    }
    return {
      ownerRole: role,
      ownerSubject: subject,
      ...(ownerTokenKid ? { ownerTokenKid } : {}),
    }
  }

  private syncPersistedTaskMeta(managed: ManagedSession): void {
    const task = this.tasks.get(managed.meta.id)
    if (!task) return
    task.meta = managed.meta
    Object.assign(
      task,
      this.buildTaskOwnershipFields(managed.ownerRole, managed.ownerSubject, managed.ownerTokenKid),
    )
    this.history.save(task, [])
  }

  private resolveVirtualAssistantWorkspace(adapterId: string): string {
    const assistantRoot = path.join(defaultDataDir(), 'assistant-workspaces', adapterId)
    fs.mkdirSync(assistantRoot, { recursive: true, mode: 0o700 })
    return assistantRoot
  }

  private resolveAdapterOpenCwd(adapter: EngineAdapter, metaCwd: string): string {
    const trimmed = (metaCwd ?? '').trim()
    if (adapter.capabilities().requiresWorkspace === false && (!trimmed || trimmed.startsWith('assistant://'))) {
      return this.resolveVirtualAssistantWorkspace(adapter.id)
    }
    return trimmed
  }

  private resolveTaskResumeNativeId(
    sessionId: string,
    engineId: string,
    record?: TaskRecord,
    previous?: ManagedSession,
  ): string | undefined {
    if (previous?.meta.engineId === engineId && previous.nativeId?.trim()) {
      return previous.nativeId.trim()
    }
    const prefix = `host:${engineId}:`
    if (record?.aliases) {
      for (let i = record.aliases.length - 1; i >= 0; i--) {
        const alias = record.aliases[i]!
        if (alias.startsWith(prefix)) {
          const suffix = alias.slice(prefix.length).trim()
          if (suffix) return suffix
        }
      }
    }
    if (sessionId.startsWith(prefix)) {
      const suffix = sessionId.slice(prefix.length).trim()
      if (suffix) return suffix
    }
    const stored = this.metaStore.get(sessionId)
    const storedNative = stored?.nativeId?.trim()
    if (
      storedNative &&
      (!record?.aliases.length || record.aliases.some(a => a.startsWith(prefix))) &&
      (!stored?.snapshotMeta?.engineId || stored.snapshotMeta.engineId === engineId)
    ) {
      return storedNative
    }
    return undefined
  }

  private resolveSessionOwnerRole(sessionId: string): ViewerRole {
    const managed = this.sessions.get(sessionId)
    const task = this.tasks.get(sessionId)
    const stored = this.metaStore.get(sessionId)
    return managed?.ownerRole ?? task?.ownerRole ?? stored?.ownerRole ?? 'owner'
  }

  private resolveSessionOwnerSubject(sessionId: string): string {
    const managed = this.sessions.get(sessionId)
    const task = this.tasks.get(sessionId)
    const stored = this.metaStore.get(sessionId)
    const explicit = managed?.ownerSubject ?? task?.ownerSubject ?? stored?.ownerSubject
    if (explicit && explicit.trim()) return explicit.trim()
    const role = this.resolveSessionOwnerRole(sessionId)
    return role === 'owner' ? OWNER_SUBJECT : `legacy:${role}`
  }

  getSessionOwner(sessionId: string): { role: ViewerRole; subject: string } {
    if (sessionId.startsWith('host:')) {
      return { role: 'owner', subject: OWNER_SUBJECT }
    }
    return {
      role: this.resolveSessionOwnerRole(sessionId),
      subject: this.resolveSessionOwnerSubject(sessionId),
    }
  }

  canViewerAccessSession(sessionId: string, viewerInput: ViewerIdentity | ViewerRole = 'owner'): boolean {
    const viewer = normalizeViewerIdentity(viewerInput)
    if (sessionId.startsWith('live:claude-subagent:')) {
      const parent = this.liveSubagentParent(sessionId)
      return viewer.role === 'owner' && !!parent && this.canViewerAccessSession(parent.meta.id, viewer)
    }
    if (sessionId.startsWith('host:')) return viewer.role === 'owner'
    return this.resolveSessionOwnerSubject(sessionId) === viewer.subject
  }

  assertViewerCanAccessSession(sessionId: string, viewerInput: ViewerIdentity | ViewerRole = 'owner'): void {
    if (!this.canViewerAccessSession(sessionId, viewerInput)) {
      throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权访问该会话')
    }
  }

  async listEngines(opts?: {
    grantSpecsResolver?: (engineId: string) => GrantSpec[]
  }): Promise<EngineInfo[]> {
    return Promise.all(
      [...this.adapters.values()].map(async adapter => {
        const [status, supportsAutoReview] = await Promise.all([adapter.probe(), adapter.supportsAutoReview?.()])
        const externalModels = this.registry?.getExternalModelsForEngine(adapter.id) ?? []
        const externalKeys = new Set(externalModels.map(m => `${m.providerId}:${m.id}`))
        const catalog = status.installed
          ? await this.hostInspector.getModelsForEngine(adapter.id, externalModels, status.authStatus)
          : []
        const filteredCatalog = catalog.filter(m =>
          isExternalProviderId(m.providerId)
            ? externalKeys.has(`${m.providerId}:${m.id}`)
            : status.authStatus !== 'required',
        )
        const adapterModelsRaw = adapter.listModels ? await adapter.listModels() : []
        const seenModelIds = new Set(filteredCatalog.map(m => `${m.providerId ?? ''}:${m.id}`))
        const mergedModels: EngineModelSpec[] = [...filteredCatalog]
        for (const m of adapterModelsRaw) {
          const spec = m as EngineModelSpec
          const key = `${spec.providerId ?? ''}:${spec.id}`
          if (!seenModelIds.has(key) && !filteredCatalog.some(existing => existing.id === spec.id && (existing.providerId ?? '') === (spec.providerId ?? ''))) {
            seenModelIds.add(key)
            mergedModels.push({
              id: spec.id,
              name: spec.name,
              ...(spec.providerId ? { providerId: spec.providerId } : {}),
              ...(spec.providerName ? { providerName: spec.providerName } : {}),
              ...(Array.isArray(spec.efforts) && spec.efforts.length > 0 ? { efforts: spec.efforts } : {}),
              ...(spec.defaultEffort ? { defaultEffort: spec.defaultEffort } : {}),
            })
          }
        }
        const hasExternalRoute = mergedModels.some(m => isExternalProviderId(m.providerId))
        const hostDefaults = this.hostInspector.getEngineHostDefaults(adapter.id, supportsAutoReview, mergedModels)
        const adapterDefaults = await adapter.engineDefaults?.({
          supportsAutoReview: Boolean(supportsAutoReview),
          models: mergedModels,
        })
        const hostSlashCommands = status.installed
          ? discoverEngineSlashCommands(adapter.id, { cwd: this.getWorkspaceRoots()[0] })
          : []
        const slashCommands =
          adapterDefaults?.slashCommands && adapterDefaults.slashCommands.length > 0
            ? adapterDefaults.slashCommands
            : hostSlashCommands
        const grantSpecs = opts?.grantSpecsResolver?.(adapter.id) ?? []
        const resolvedDefaultModel =
          adapterDefaults?.defaultModel ??
          adapter.defaultModel?.() ??
          hostDefaults.defaultModel ??
          mergedModels[0]?.id
        const resolvedEngineFamily = adapter.engineFamily?.trim().toLowerCase() || undefined
        return {
          id: adapter.id,
          displayName: adapter.displayName,
          kind: adapter.kind,
          status: hasExternalRoute ? { ...status, ready: true } : status,
          capabilities: adapter.capabilities(),
          models: mergedModels,
          ...(resolvedDefaultModel ? { defaultModel: resolvedDefaultModel } : {}),
          defaultMode: adapterDefaults?.defaultMode ?? hostDefaults.defaultMode,
          defaultEffort: adapterDefaults?.defaultEffort ?? hostDefaults.defaultEffort,
          supportedModes: adapterDefaults?.supportedModes ?? hostDefaults.supportedModes,
          ...(slashCommands.length > 0 ? { slashCommands } : {}),
          ...(grantSpecs.length > 0 ? { grantSpecs } : {}),
          ...(this.pluginAdapterIds.has(adapter.id) ? { isPlugin: true } : {}),
          ...(resolvedEngineFamily ? { engineFamily: resolvedEngineFamily } : {}),
        }
      }),
    )
  }

  private trackHandleClose(sessionId: string, handle: ManagedSession['handle'] | undefined): void {
    if (!handle) return
    const prev = this.pendingCloses.get(sessionId)
    const closePromise = Promise.resolve(prev)
      .catch(() => undefined)
      .then(() => handle.close())
      .catch(() => undefined)
      .finally(() => {
        if (this.pendingCloses.get(sessionId) === closePromise) {
          this.pendingCloses.delete(sessionId)
        }
      })
    this.pendingCloses.set(sessionId, closePromise)
  }

  private releaseIdleHostWrapperIfDiskAdvanced(
    sessionId: string,
    diskLastSeq?: number,
    diskState?: SessionMeta['state'],
  ): void {
    if (!sessionId.startsWith('host:')) return
    const managed = this.sessions.get(sessionId)
    if (!managed || this.tasks.has(sessionId)) return
    if (
      managed.meta.state === 'running' ||
      managed.meta.state === 'waiting_permission' ||
      managed.queuedTurns.length > 0 || hasWorkingSubagents(managed)
    ) {
      return
    }
    const diskProgressed =
      (typeof diskLastSeq === 'number' && diskLastSeq > managed.meta.lastSeq) ||
      diskState === 'running' ||
      diskState === 'waiting_permission'
    if (diskProgressed) {
      managed.closed = true
      this.sessions.delete(sessionId)
      this.trackHandleClose(sessionId, managed.handle)
      this.hostInspector.retainWatch(sessionId)
    }
  }

  private isSupersededByHubSession(hostOrHubSessionId: string): boolean {
    if (this.sessions.has(hostOrHubSessionId) || this.tasks.has(hostOrHubSessionId)) return true
    for (const record of this.tasks.values()) {
      if (record.aliases.includes(hostOrHubSessionId)) return true
    }
    if (!hostOrHubSessionId.startsWith('host:')) return false
    for (const m of this.sessions.values()) {
      if (m.nativeId && `host:${m.meta.engineId}:${m.nativeId}` === hostOrHubSessionId) {
        return true
      }
    }
    return false
  }

  private liveSubagentCallbacks(parent: ManagedSession) {
    const current = () => !parent.closed && this.sessions.get(parent.meta.id) === parent
    return {
      onLiveSubagentsChanged: () => {
        if (!current() || !parent.handle) return
        parent.meta = this.decorateManagedMeta(parent)
        this.callbacks.onSessionUpdated(parent.meta)
      },
      onLiveSubagentEvent: (event: AgentEvent) => {
        if (current() && parent.handle?.liveSubagents?.snapshot(event.sessionId)) this.callbacks.onEvent(event)
      },
    }
  }

  private liveSubagentParent(id: string): ManagedSession | undefined {
    if (!id.startsWith('live:claude-subagent:')) return undefined
    return [...this.sessions.values()].find(s => !s.closed && s.handle?.liveSubagents?.snapshot(id))
  }

  private decorateManagedMeta(managed: ManagedSession): SessionMeta {
    const disk = managed.nativeId
      ? this.hostInspector.getDiscoveredSubagents(`host:${managed.meta.engineId}:${managed.nativeId}`) ?? [] : []
    const live = !managed.closed ? managed.handle?.liveSubagents?.list() ?? [] : []
    const replaced = new Set(live.map(s => s.historyId))
    const writable = managed.ownerRole === 'owner' && this.metaStore.get(managed.meta.id)?.archived !== true
    const diskById = new Map(disk.map(s => [s.id, s]))
    const subagents = [...live.map(({ summary, historyId }) => ({
      ...(historyId ? diskById.get(historyId) : undefined), // Retain host step counts when the RFD has none.
      ...summary, stopToken: writable ? summary.stopToken : undefined,
    })), ...disk.filter(s => !replaced.has(s.id))]
    const decorated = this.metaStore.applyToMeta({
      ...managed.meta,
      title: managed.autoTitle,
      cwd: managed.originalCwd ?? managed.meta.cwd,
      ...(managed.originalWorkspaces !== undefined ? { workspaces: managed.originalWorkspaces } : {}),
      subagents: subagents.length ? subagents : undefined,
    })
    if (!this.tasks.has(managed.meta.id)) return decorated
    return {
      ...decorated,
      providerId: managed.providerId,
      model: managed.meta.model,
      mode: managed.meta.mode,
      reasoningEffort: managed.meta.reasoningEffort,
    }
  }

  /**
   * Counts active sessions, queued prompts, pending closes, and active native host sessions
   * that would be interrupted by an immediate Hub restart.
   */
  countUpdateBlockingWork(): number {
    let count = this.pendingCloses.size
    const activeState = (st: SessionMeta['state']) => st === 'running' || st === 'waiting_permission'
    for (const managed of this.sessions.values()) {
      if (
        !managed.handle ||
        managed.queuedTurns.length > 0 ||
        activeState(managed.meta.state) ||
        Boolean(managed.meta.subagents?.some(sub => activeState(sub.state)))
      ) {
        count++
      }
    }
    try {
      for (const hostSess of this.hostInspector.discoverHostSessions(false)) {
        if (this.isSupersededByHubSession(hostSess.id)) continue
        if (
          activeState(hostSess.state) ||
          Boolean(hostSess.subagents?.some(sub => activeState(sub.state)))
        ) {
          count++
        }
      }
    } catch {
      // ignore host discovery errors during busy count inspection
    }
    return count
  }

  private decorateRestoredMeta(record: TaskRecord): SessionMeta {
    const meta = this.metaStore.applyToMeta(record.meta)
    // Persisted projections carry no authority; live IDs only resolve in their issuing process.
    if (meta.engineId === 'claude') {
      const native = this.resolveTaskResumeNativeId(meta.id, meta.engineId, record)
      return { ...meta, subagents: native ? this.hostInspector.getDiscoveredSubagents(`host:claude:${native}`) : undefined }
    }
    if (meta.engineId !== 'codex') return meta
    const nativeId = this.resolveTaskResumeNativeId(meta.id, meta.engineId, record)
    if (!nativeId) return meta
    const subagents = this.hostInspector.getDiscoveredSubagents(`host:codex:${nativeId}`)
    return { ...meta, subagents }
  }

  listSessions(engineId?: string, viewerInput: ViewerIdentity | ViewerRole = 'owner'): SessionMeta[] {
    const viewer = normalizeViewerIdentity(viewerInput)
    // Scan first so managed and restored forks see their children on the first list.
    const hostSessions =
      viewer.role === 'owner'
        ? this.hostInspector
            .discoverHostSessions()
            .filter(s => !this.isSupersededByHubSession(s.id))
            .map(s => this.metaStore.applyToMeta(s))
        : []

    const hubSessions = [...this.sessions.values()]
      .filter(s => this.canViewerAccessSession(s.meta.id, viewer))
      .map(s => this.decorateManagedMeta(s))
    const restored = [...this.tasks.values()]
      .filter(r => !this.sessions.has(r.meta.id) && this.canViewerAccessSession(r.meta.id, viewer))
      .map(r => this.decorateRestoredMeta(r))
    const merged = [...hubSessions, ...restored, ...hostSessions]
    const filtered = engineId ? merged.filter(s => s.engineId === engineId) : merged

    return filtered.sort((a, b) => {
      const aActive = !a.archived && (a.state === 'running' || a.state === 'waiting_permission') ? 1 : 0
      const bActive = !b.archived && (b.state === 'running' || b.state === 'waiting_permission') ? 1 : 0
      if (aActive !== bActive) return bActive - aActive
      if (aActive && bActive) {
        const aWaiting = a.state === 'waiting_permission' ? 0 : 1
        const bWaiting = b.state === 'waiting_permission' ? 0 : 1
        if (aWaiting !== bWaiting) return aWaiting - bWaiting
        const aCreated = a.createdAt > 0 ? a.createdAt : a.updatedAt
        const bCreated = b.createdAt > 0 ? b.createdAt : b.updatedAt
        return (bCreated - aCreated) || a.id.localeCompare(b.id)
      }
      return (b.updatedAt - a.updatedAt) || (b.createdAt - a.createdAt) || a.id.localeCompare(b.id)
    })
  }

  private async resolveEngine(params: { engineId: string; providerId?: string; modelId?: string }) {
    const adapter = this.adapters.get(params.engineId)
    if (!adapter) {
      throw new HubRpcError(ErrorCode.EngineUnavailable, `Unknown engine "${params.engineId}"`)
    }

    const requestedProviderId = params.providerId?.trim() || undefined
    const isExternalProvider = isExternalProviderId(requestedProviderId)
    const externalCliRoute = Boolean(
      this.registry && isExternalProvider && (adapter.id === 'claude' || adapter.id === 'codex'),
    )

    // Enforce compliance & provider/model guardrails BEFORE probing external providers or local
    // CLI binaries so invalid/disabled/incompatible combinations deterministically reject with InvalidParams.
    let extraEnv: NodeJS.ProcessEnv = {}
    if (this.registry) {
      try {
        extraEnv = this.registry.resolveSessionEnv(params.engineId, requestedProviderId, params.modelId)
      } catch (err) {
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          err instanceof Error ? err.message : String(err),
        )
      }
      if (externalCliRoute && requestedProviderId) {
        await this.registry.refreshProviders(requestedProviderId)
        if (!params.modelId?.trim()) {
          extraEnv = this.registry.resolveSessionEnv(params.engineId, requestedProviderId, params.modelId)
        }
      } else if (adapter.id === 'pi' && (isExternalProvider || adapter.kind === 'embedded')) {
        await this.registry.refreshProviders(isExternalProvider ? requestedProviderId : undefined)
      }
    }

    const formatExternalProviderUnavailable = (ext: {
      providerName?: string
      error?: string
    }): string => {
      if (!ext.error) return `Engine "${adapter.displayName}" is not ready`
      if (ext.providerName && !ext.error.includes(ext.providerName)) {
        return `模型服务「${ext.providerName}」不可用：${ext.error}`
      }
      return ext.error
    }

    const status = await adapter.probe()
    if (externalCliRoute && this.registry && requestedProviderId) {
      if (!status.installed) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          `Engine "${adapter.displayName}" is not ready`,
        )
      }
      const extStatus = this.registry.getExternalProviderStatus(requestedProviderId, adapter.id)
      if (!extStatus.ready) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          formatExternalProviderUnavailable(extStatus),
        )
      }
      return { adapter, extraEnv }
    }

    if (adapter.id === 'pi' && this.registry && isExternalProvider && requestedProviderId) {
      if (adapter.kind === 'cli' && !status.installed) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          `Engine "${adapter.displayName}" is not ready`,
        )
      }
      const extStatus = this.registry.getExternalProviderStatus(requestedProviderId, adapter.id)
      if (!extStatus.ready) {
        throw new HubRpcError(
          ErrorCode.EngineUnavailable,
          formatExternalProviderUnavailable(extStatus),
        )
      }
      return { adapter, extraEnv }
    }

    const canStart = status.ready || status.authStatus === 'unknown'
    if (!status.installed || !canStart) {
      throw new HubRpcError(
        ErrorCode.EngineUnavailable,
        status.authStatus === 'required' ? '请先在主机上完成授权' : `Engine "${adapter.displayName}" is not ready`,
      )
    }

    return { adapter, extraEnv }
  }

  async createSession(params: {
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
    forkedFrom?: SessionForkOrigin
    topicId?: string
    topicRole?: TopicRole
    initialTopic?: TaskRecord['pendingTopic']
    fixedSessionId?: string
    resumeNativeId?: string
    seedEvents?: AgentEvent[]
    viewerRole?: ViewerRole
    viewerSubject?: string
    tokenKid?: string
    /** Optional per-viewer jailed workspace roots (strictly replaces host workspace roots for non-owner roles). */
    allowedWorkspaceRoots?: string[]
    /** Internal: let `forkSessionDetailed` attach parallel-compressed memory before persisting and broadcasting. */
    deferPersistAndBroadcast?: boolean
  }): Promise<SessionMeta> {
    checkModeForEngine(params.engineId, params.mode, this.getEngineFamily(params.engineId))
    const { adapter, extraEnv } = await this.resolveEngine(params)
    const caps = adapter.capabilities()
    const requiresWorkspace = caps.requiresWorkspace !== false
    const isNonOwner = Boolean(params.viewerRole && params.viewerRole !== 'owner')
    if (isNonOwner && params.useWorktree) {
      throw new HubRpcError(ErrorCode.Unauthorized, '当前身份不支持开启独立分支工作区')
    }
    const allowedRoots =
      params.allowedWorkspaceRoots !== undefined
        ? [...new Set(params.allowedWorkspaceRoots)]
        : [...new Set([...this.getWorkspaceRoots(), getManagedWorktreesRoot()])]
    const sessionId = params.fixedSessionId ?? `sess_${crypto.randomBytes(8).toString('hex')}`
    const shortId = sessionId.replace(/^sess_/, '').slice(0, 6) || crypto.randomBytes(3).toString('hex')

    const trimmedCwd = (params.cwd ?? '').trim()
    const useVirtualAssistantWorkspace =
      !requiresWorkspace && (!trimmedCwd || trimmedCwd.startsWith('assistant://'))

    if (!requiresWorkspace && params.useWorktree) {
      throw new HubRpcError(ErrorCode.InvalidParams, '当前引擎无需代码目录，不支持开启独立分支工作区')
    }

    let requestedCwd: string
    if (useVirtualAssistantWorkspace) {
      requestedCwd = this.resolveVirtualAssistantWorkspace(adapter.id)
    } else {
      if (!trimmedCwd) {
        throw new HubRpcError(ErrorCode.InvalidParams, '请选择有效的工作区目录')
      }
      requestedCwd = resolveAllowedWorkspacePath(trimmedCwd, allowedRoots)
    }

    let realCwd = requestedCwd
    let worktreeInfo: SessionWorktreeInfo | undefined
    if (params.useWorktree && !params.fixedSessionId?.startsWith('host:')) {
      const createdWt = createSessionWorktree({
        cwd: requestedCwd,
        workspaceRoots: allowedRoots,
        requestedBranch: params.worktreeBranch,
        shortId,
      })
      realCwd = createdWt.sessionCwd
      worktreeInfo = createdWt.worktree
    }

    const resolvedWorkspaces = useVirtualAssistantWorkspace ? [] : [realCwd]
    if (!useVirtualAssistantWorkspace) {
      for (const extra of params.workspaces ?? []) {
        try {
          const w = resolveAllowedWorkspacePath(extra, allowedRoots)
          if (!resolvedWorkspaces.includes(w) && w !== requestedCwd) resolvedWorkspaces.push(w)
        } catch {
          // ignore invalid extra workspace
        }
      }
    }
    const now = Date.now()
    const seed = params.seedEvents ?? []
    const lastSeedSeq = seed.length > 0 ? seed[seed.length - 1]!.seq : -1

    const displayFolder = worktreeInfo ? path.basename(worktreeInfo.baseRepoPath) : path.basename(realCwd)
    const initialAutoTitle =
      params.title?.trim() ||
      (useVirtualAssistantWorkspace ? adapter.displayName : `${adapter.displayName} · ${displayFolder}`)
    const meta: SessionMeta = {
      id: sessionId,
      engineId: adapter.id,
      cwd: useVirtualAssistantWorkspace ? '' : realCwd,
      ...(resolvedWorkspaces.length > 0 ? { workspaces: resolvedWorkspaces } : {}),
      ...(worktreeInfo ? { worktree: worktreeInfo } : {}),
      ...(params.automation ? { automation: params.automation } : {}),
      ...(params.forkedFrom ? { forkedFrom: params.forkedFrom } : {}),
      ...(params.topicId ? { topicId: params.topicId } : {}),
      ...(params.topicId && params.topicRole ? { topicRole: params.topicRole } : {}),
      title: initialAutoTitle,
      state: 'idle',
      createdAt: now,
      updatedAt: now,
      lastSeq: lastSeedSeq,
      source: params.fixedSessionId?.startsWith('host:') ? 'host' : 'hub',
      ...(params.providerId ? { providerId: params.providerId } : {}),
      ...(params.modelId ? { model: params.modelId } : {}),
      ...(params.reasoningEffort ? { reasoningEffort: params.reasoningEffort } : {}),
      ...(params.mode ? { mode: params.mode } : {}),
    }

    if (worktreeInfo) {
      this.metaStore.setWorktree(sessionId, worktreeInfo, { baseMeta: meta })
    }
    if (params.automation) {
      this.metaStore.setAutomation(sessionId, params.automation, { baseMeta: meta })
    }
    if (params.forkedFrom) {
      this.metaStore.setForkedFrom(sessionId, params.forkedFrom, { baseMeta: meta })
    }
    if (params.topicId) {
      this.metaStore.setTopic(sessionId, params.topicId, params.topicRole, { baseMeta: meta })
    }
    const ownerRole: ViewerRole = params.viewerRole ?? 'owner'
    const ownerSubject =
      params.viewerSubject?.trim() || (ownerRole === 'owner' ? OWNER_SUBJECT : `legacy:${ownerRole}`)
    if (ownerRole !== 'owner' || params.tokenKid || ownerSubject !== OWNER_SUBJECT) {
      this.metaStore.setOwner(sessionId, ownerRole, params.tokenKid, ownerSubject)
    }

    const managed: ManagedSession = {
      meta,
      autoTitle: initialAutoTitle,
      originalCwd: meta.cwd,
      originalWorkspaces: resolvedWorkspaces.length > 0 ? [...resolvedWorkspaces] : undefined,
      handle: null as unknown as EngineSession,
      events: [...seed],
      baseSeq: seed[0]?.seq ?? 0,
      queuedTurns: [],
      turnGeneration: 0,
      ...(params.resumeNativeId ? { nativeId: params.resumeNativeId } : {}),
      ...(params.providerId ? { providerId: params.providerId } : {}),
      extraEnv,
      ownerRole,
      ownerSubject,
      ...(params.tokenKid ? { ownerTokenKid: params.tokenKid } : {}),
    }
    this.sessions.set(sessionId, managed)

    try {
      const mcpBindings = await this.resolveSessionMcpBindings(sessionId)
      const handle = await adapter.openSession({
        sessionId,
        cwd: realCwd,
        ...(resolvedWorkspaces.length > 1 ? { additionalWorkspaces: resolvedWorkspaces.slice(1) } : {}),
        providerId: params.providerId,
        modelId: params.modelId,
        reasoningEffort: params.reasoningEffort,
        mode: params.mode,
        resumeNativeId: params.resumeNativeId,
        env: extraEnv,
        ...mcpBindings,
        ...this.liveSubagentCallbacks(managed),
        emit: body => this.appendEvent(managed, body),
        onModelsChanged: (currentModel, models) => {
          if (managed.closed) return
          this.updateModels(managed, currentModel, models)
        },
        onNativeSessionLinked: nativeId => {
          if (managed.closed) return
          const clean = nativeId.trim()
          if (clean) {
            managed.nativeId = clean
            const aliasId = `host:${adapter.id}:${clean}`
            this.metaStore.linkAlias(sessionId, aliasId)
            linkSessionAttachmentAlias(sessionId, aliasId)
            const task = this.tasks.get(sessionId)
            if (task && !task.aliases.includes(aliasId)) {
              task.aliases.push(aliasId)
              this.history.save(task, [])
            }
          }
        },
        onSlashCommandsChanged: commands => {
          if (managed.closed) return
          managed.meta.slashCommands = commands.length > 0 ? commands : undefined
          managed.meta = this.decorateManagedMeta(managed)
          this.syncPersistedTaskMeta(managed)
          this.callbacks.onSessionUpdated(managed.meta)
        },
        onModeChanged: nextMode => {
          if (managed.closed) return
          if (managed.meta.mode !== nextMode) {
            managed.meta.mode = nextMode
            managed.meta = this.decorateManagedMeta(managed)
            this.syncPersistedTaskMeta(managed)
            this.callbacks.onSessionUpdated(managed.meta)
          }
        },
        onSubagentsHint: () => {
          if (managed.closed) return
          if (!managed.nativeId) return
          const prevJson = JSON.stringify(managed.meta.subagents ?? null)
          const hostKey = `host:${managed.meta.engineId}:${managed.nativeId}`
          this.hostInspector.refreshDiscoveredSubagents?.(hostKey)
          const refreshed = this.decorateManagedMeta(managed)
          managed.meta = refreshed
          if (JSON.stringify(refreshed.subagents ?? null) !== prevJson) {
            this.callbacks.onSessionUpdated(refreshed)
          }
        },
      })
      managed.handle = handle
    } catch (err) {
      this.sessions.delete(sessionId)
      if (worktreeInfo) {
        this.metaStore.setWorktree(sessionId, undefined)
        cleanupSessionWorktree(worktreeInfo)
      }
      throw new HubRpcError(
        ErrorCode.EngineError,
        err instanceof Error ? err.message : String(err),
      )
    }

    managed.meta = this.decorateManagedMeta(managed)
    if (!params.deferPersistAndBroadcast) {
      const hasPendingTopicContext = Boolean(params.initialTopic)
      if (
        !sessionId.startsWith('host:') &&
        (hasPendingTopicContext || this.shouldPersistManagedSession(adapter.id, ownerRole))
      ) {
        const aliases = managed.nativeId ? [`host:${adapter.id}:${managed.nativeId}`] : []
        const record: TaskRecord = {
          meta: managed.meta,
          aliases,
          ...(params.initialTopic ? { pendingTopic: params.initialTopic } : {}),
          ...this.buildTaskOwnershipFields(ownerRole, ownerSubject, params.tokenKid),
        }
        this.tasks.set(sessionId, record)
        managed.meta = this.decorateManagedMeta(managed)
        record.meta = managed.meta
        this.history.save(record, managed.events)
      }
      this.callbacks.onSessionUpdated(managed.meta)
    }
    return managed.meta
  }

  markWorktreeCleanedUp(sessionId: string, worktree: SessionWorktreeInfo): void {
    const managed = this.sessions.get(sessionId)
    const aliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    this.metaStore.setWorktree(sessionId, worktree, {
      hostAliasId: aliasId,
      nativeId: managed?.nativeId,
      baseMeta: managed ? { ...managed.meta, title: managed.autoTitle } : undefined,
    })
    if (managed) {
      managed.meta.worktree = worktree
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
    }
  }

  private assertThreadWritable(sessionId: string): void {
    if (sessionId.startsWith('host:claude-subagent:') || sessionId.startsWith('live:claude-subagent:')) {
      throw new HubRpcError(ErrorCode.Conflict, '子任务不能作为主会话操作。')
    }
    if (!sessionId.startsWith('host:codex:') || this.sessions.has(sessionId) || this.tasks.has(sessionId)) return
    // A stale sidebar can send before the first session.list after a Hub restart.
    if (this.hostInspector.getHostSession(sessionId) && this.hostInspector.isSubagentSession(sessionId)) {
      throw new HubRpcError(ErrorCode.Conflict, CODEX_SUBAGENT_READ_ONLY)
    }
  }

  async prompt(
    sessionId: string,
    text: string,
    overrides?: {
      answerTo?: string
      engineId?: string
      images?: PromptImageAttachment[]
      files?: PromptFileAttachment[]
      providerId?: string
      modelId?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
      topicSync?: TaskRecord['pendingTopic']
      turnContext?: TurnExecutionContext
      allowedWorkspaceRoots?: string[]
    },
  ): Promise<{ turnId: string }> {
    this.assertThreadWritable(sessionId)
    if (this.dispatching.has(sessionId)) {
      throw new HubRpcError(ErrorCode.Conflict, '上一条消息正在发送，请稍后重试。')
    }
    this.dispatching.add(sessionId)
    try {
      if (overrides?.answerTo) {
        if (!text.trim() || overrides.engineId || overrides.images?.length || overrides.files?.length) {
          throw new HubRpcError(ErrorCode.InvalidParams, '请用文字回答当前问题。')
        }
        const active = this.sessions.get(sessionId)
        const task = this.tasks.get(sessionId)
        const host = !active && !task ? this.hostInspector.readHostSessionEvents(sessionId) : undefined
        const meta = active?.meta ?? task?.meta ?? host?.session
        const events = active?.events ?? (task ? this.history.events(sessionId) : host?.events)
        // A second client may already have answered, or a later turn may have started.
        const latest = events?.findLast(e => e.type === 'message.user' ||
          (e.type === 'turn.done' && e.stopReason === 'cancelled') ||
          (e.type === 'message.assistant.delta' && e.questions?.length))
        if (!meta || this.getEngineFamily(meta.engineId) !== 'codex' || latest?.type !== 'message.assistant.delta' ||
            latest.messageId !== overrides.answerTo || active?.cancelInFlight || active?.cancelled) {
          throw new HubRpcError(ErrorCode.Conflict, '这个问题已过期，请查看最新消息。')
        }
        if (meta.state === 'running') {
          const turnId = active?.activeTurnId
          if (!active?.handle.steer || !turnId || active.activeTurnDoneEmitted) {
            throw new HubRpcError(ErrorCode.Conflict, '暂时无法向当前任务发送回答，请稍后重试。')
          }
          await active.handle.steer(text)
          this.appendEvent(active, { type: 'message.user', messageId: 'u_' + crypto.randomUUID(), text })
          return { turnId }
        }
        // An unanswered question can outlive the turn. Resume normally when idle.
        if (meta.state !== 'idle') {
          throw new HubRpcError(ErrorCode.Conflict, '请先处理当前会话的待确认操作。')
        }
      }
      return await this.dispatchPrompt(sessionId, text, overrides)
    } finally {
      this.dispatching.delete(sessionId)
    }
  }

  private async dispatchPrompt(
    sessionId: string,
    text: string,
    overrides?: {
      engineId?: string
      images?: PromptImageAttachment[]
      files?: PromptFileAttachment[]
      providerId?: string
      modelId?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
      topicSync?: TaskRecord['pendingTopic']
      turnContext?: TurnExecutionContext
      allowedWorkspaceRoots?: string[]
    },
  ): Promise<{ turnId: string }> {
    // A second sync would be computed against the receipt from before
    // the first turn, potentially losing subsequent removals.
    const running = this.sessions.get(sessionId)
    if (overrides?.topicSync && running && (
      running.activeTopicGeneration === running.turnGeneration ||
      running.queuedTurns.some(turn => turn.topicSync)
    )) {
      throw new HubRpcError(ErrorCode.Conflict, '上一次专题同步还未结束，请稍后重试。')
    }
    const rawImages = overrides?.images ?? []
    const rawFiles = overrides?.files ?? []
    if (overrides?.mode === 'autoReview' || overrides?.mode === 'fullAccess') {
      const targetEngineId = overrides.engineId ?? this.getSessionMeta(sessionId)?.engineId
      checkModeForEngine(targetEngineId, overrides.mode, this.getEngineFamily(targetEngineId))
    }
    if (!text.trim() && rawImages.length === 0 && rawFiles.length === 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, 'Prompt text or attachment is required.')
    }
    if (this.terminalOccupancyChecker?.(sessionId)) {
      throw new HubRpcError(
        ErrorCode.Conflict,
        '当前会话已在底部内置终端中运行交互任务，请直接在下方终端输入，或关闭该引擎终端标签页后切回对话模式。',
      )
    }

    const turnId = `turn_${crypto.randomBytes(6).toString('hex')}`
    const stagedImages = stagePromptImagesForSession(sessionId, turnId, rawImages)
    let stagedFiles: StagedPromptFile[]
    try {
      stagedFiles = stagePromptFilesForSession(sessionId, turnId, rawFiles)
    } catch (err) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        err instanceof Error ? err.message : String(err),
      )
    }
    const displayUserText =
      text.trim() || formatDisplayAttachmentSummary(stagedImages.length, stagedFiles.length)

    let managed = this.sessions.get(sessionId)

    // Automatically resurrect missing / archived-cleaned worktree checkouts before executing a follow-up turn
    const persistedWt = managed?.meta.worktree ?? this.metaStore.get(sessionId)?.worktree
    if (persistedWt && (persistedWt.cleanedUp || !fs.existsSync(path.join(persistedWt.worktreePath, '.git')))) {
      const desiredCwd = managed?.meta.cwd
      const restored = restoreSessionWorktreeIfNeeded(persistedWt, desiredCwd)
      const aliasId =
        managed?.nativeId && !sessionId.startsWith('host:')
          ? `host:${managed.meta.engineId}:${managed.nativeId}`
          : undefined
      this.metaStore.setWorktree(sessionId, restored.worktree, {
        hostAliasId: aliasId,
        nativeId: managed?.nativeId,
        baseMeta: managed ? { ...managed.meta, title: managed.autoTitle } : undefined,
      })
      if (managed) {
        managed.meta.cwd = restored.sessionCwd
        managed.meta.worktree = restored.worktree
        if (restored.restored && managed.meta.state === 'idle') {
          // Reopen engine session handle against the newly recreated worktree inode
          const prevEvents = [...managed.events]
          const prevNativeId = managed.nativeId
          const prevMeta = { ...managed.meta }
          await managed.handle.close().catch(() => {})
          this.sessions.delete(sessionId)
          await this.createSession({
            engineId: prevMeta.engineId,
            cwd: restored.sessionCwd,
            workspaces: prevMeta.workspaces,
            title: managed.autoTitle,
            providerId: prevMeta.providerId ?? managed.providerId,
            modelId: prevMeta.model,
            reasoningEffort: prevMeta.reasoningEffort,
            mode: prevMeta.mode,
            fixedSessionId: sessionId,
            resumeNativeId: prevNativeId,
            seedEvents: prevEvents,
          })
          managed = this.sessions.get(sessionId)
          if (managed) {
            managed.meta.worktree = restored.worktree
            managed.meta = this.decorateManagedMeta(managed)
          }
        } else {
          managed.meta = this.decorateManagedMeta(managed)
          this.callbacks.onSessionUpdated(managed.meta)
        }
      }
    }

    const record = this.tasks.get(sessionId)
    const source =
      managed?.meta ??
      (record ? this.metaStore.applyToMeta(record.meta) : undefined) ??
      (overrides?.engineId ? this.getSessionMeta(sessionId) : undefined)
    const recoverManaged = managed?.meta.state === 'idle' && needsClaudeHistoryRecovery(managed.meta.engineId, managed.events)
    if (source && (recoverManaged || (!managed && record) || (overrides?.engineId && overrides.engineId !== source.engineId))) {
      if (managed?.meta.state === 'running' || managed?.meta.state === 'waiting_permission') {
        if (managed.queuedTurns.length >= 8) throw new HubRpcError(ErrorCode.Conflict, '待执行消息队列已满')
        managed.queuedTurns.push({ ...overrides, turnId, rawText: text, displayUserText, stagedImages, stagedFiles })
        this.syncManagedQueuedMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
        return { turnId }
      }
      if (!managed && (source.state === 'running' || source.state === 'waiting_permission')) {
        throw new HubRpcError(ErrorCode.Conflict, '当前终端轮次仍在执行，请等待结束后发送。')
      }
      managed = await this.handoff(source, { ...overrides, recoverRejectedHistory: true }, managed)
    }

    const canProbeLiveTerminal = !this.tasks.has(sessionId) &&
      sessionId.startsWith('host:') &&
      (!managed || (managed.meta.state !== 'running' && managed.meta.state !== 'waiting_permission'))

    if (canProbeLiveTerminal) {
      const hostLoaded = this.hostInspector.readHostSessionEvents(sessionId)
      const hostEntry = this.hostInspector.getHostSession(sessionId)
      if (!managed && (!hostLoaded || !hostEntry)) {
        throw new HubRpcError(ErrorCode.NotFound, `Host session "${sessionId}" not found`)
      }

      if (!managed && hostLoaded?.session.state === 'idle' && needsClaudeHistoryRecovery(hostLoaded.session.engineId, hostLoaded.events)) {
        // Sending to the old terminal (or resuming its native ID) would replay the same rejected history.
        managed = await this.handoff(this.metaStore.applyToMeta(hostLoaded.session), { ...overrides, recoverRejectedHistory: true })
      } else if (hostLoaded && hostEntry) {
        // First: if this `host:*` conversation is actively open in a reachable local `tmux` / `iTerm2`
        // terminal, deliver the prompt directly into that live terminal so computer & phone stay in sync!
        const selection = overrides?.topicSync
        const terminalText = selection ? selection.prefix + '\n' + text : text
        const terminalPromptText = buildTerminalImagePrompt(stagedImages, terminalText, stagedFiles)
        let deliveredToTerminal = false
        try {
          deliveredToTerminal = await this.hostInspector.tryPromptLiveHostSession(
            sessionId,
            terminalPromptText,
            displayUserText,
            {
              modelId: overrides?.modelId,
              reasoningEffort: overrides?.reasoningEffort,
            },
          )
        } catch (err) {
          if (err instanceof TerminalApprovalError) {
            throw new HubRpcError(ErrorCode.Conflict, err.message)
          }
          throw err
        }

        const hubOwnsLiveHandle = Boolean(
          managed && (!managed.handle.isAlive || managed.handle.isAlive()),
        )
        if (!deliveredToTerminal && !hubOwnsLiveHandle && hostLoaded.session.engineId === 'agy') {
          const pendingClose = this.pendingCloses.get(sessionId)
          if (pendingClose) {
            await pendingClose
          }
          // Guardrail: never spawn a shadow `agy --conversation <id>` process if an interactive `agy`
          // terminal already holds `presence/<id>.lock` (spawning a duplicate deadlocks on the lock!).
          const lockCheck = await this.hostInspector.isAgyLockedInInteractiveTerminal(hostEntry.nativeId)
          if (lockCheck.locked) {
            deliveredToTerminal = await this.hostInspector.tryPromptLiveHostSession(
              sessionId,
              terminalPromptText,
              displayUserText,
              {
                modelId: overrides?.modelId,
                reasoningEffort: overrides?.reasoningEffort,
              },
            )
            if (!deliveredToTerminal) {
              const where = lockCheck.hostAppHint ? `${lockCheck.hostAppHint} 窗口` : '电脑其他终端窗口'
              throw new HubRpcError(
                ErrorCode.Conflict,
                `该 AGY 会话正在 ${where} 中打开并占用会话锁；请在 tmux 或 iTerm2 中运行以实现手机双向同步，或先关闭电脑上的该会话窗口。`,
              )
            }
          }
        }

        if (deliveredToTerminal) {
          // Live terminals acknowledge delivery outside the managed turn lifecycle.
          if (selection && this.callbacks.sessionTopic?.(this.metaStore.applyToMeta(hostLoaded.session)) === selection.snapshot.topicId) {
            this.metaStore.recordTopicDelivery(sessionId, selection.snapshot, [])
          }
          if (overrides?.providerId || overrides?.modelId || overrides?.reasoningEffort || overrides?.mode) {
            this.metaStore.setSessionPrefs(
              sessionId,
              {
                providerId: overrides.providerId,
                model: overrides.modelId,
                reasoningEffort: overrides.reasoningEffort,
                mode: overrides.mode,
              },
              {
                filePath: hostEntry.filePath,
                nativeId: hostEntry.nativeId,
                baseMeta: hostEntry.meta,
              },
            )
          }
          if (managed) {
            this.sessions.delete(sessionId)
            this.trackHandleClose(sessionId, managed.handle)
            this.hostInspector.retainWatch(sessionId)
          }
          try {
            const summary = displayUserText.replace(/\s+/g, ' ').trim().slice(0, 18)
            this.checkpoints.create(
              sessionId,
              hostLoaded.session.cwd,
              summary ? `对话前自动快照 · ${summary}` : '对话前自动快照',
              { deduplicateUnchanged: true },
            )
          } catch {
            // Non-git directories gracefully skip checkpointing
          }
          return { turnId }
        }

        if (!managed) {
          const pendingClose = this.pendingCloses.get(sessionId)
          if (pendingClose) {
            await pendingClose
          }
          const decoratedHost = this.metaStore.applyToMeta(hostLoaded.session)
          const materializeCwd = this.resolveHostMaterializeCwd(hostLoaded.session)
          await this.createSession({
            engineId: hostLoaded.session.engineId,
            cwd: materializeCwd,
            workspaces: hostLoaded.session.workspaces,
            title: hostLoaded.session.title,
            providerId: overrides?.providerId ?? decoratedHost.providerId,
            modelId: overrides?.modelId ?? decoratedHost.model,
            reasoningEffort: overrides?.reasoningEffort ?? decoratedHost.reasoningEffort,
            mode: overrides?.mode ?? decoratedHost.mode,
            fixedSessionId: sessionId,
            resumeNativeId: hostEntry.nativeId,
            seedEvents: hostLoaded.events,
          })
          managed = this.sessions.get(sessionId)
        }
      }
    }
    if (!managed) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }
    while (managed.cancelInFlight) {
      await managed.cancelInFlight.catch(() => undefined)
      if (managed.closed || !this.sessions.has(sessionId)) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
    }
    if (managed.meta.state === 'waiting_permission') {
      throw new HubRpcError(ErrorCode.Conflict, '当前会话正在等待权限确认，请先完成审批后再发送。')
    }
    if (overrides?.providerId || overrides?.modelId || overrides?.reasoningEffort || overrides?.mode) {
      const hostAliasId =
        managed.nativeId && !sessionId.startsWith('host:')
          ? `host:${managed.meta.engineId}:${managed.nativeId}`
          : undefined
      const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
        ? this.hostInspector.getHostSession(sessionId)
        : hostAliasId
          ? this.hostInspector.getHostSession(hostAliasId)
          : undefined
      this.metaStore.setSessionPrefs(
        sessionId,
        {
          providerId: overrides.providerId,
          model: overrides.modelId,
          reasoningEffort: overrides.reasoningEffort,
          mode: overrides.mode,
        },
        {
          hostAliasId,
          filePath: hostEntry?.filePath,
          nativeId: hostEntry?.nativeId ?? managed.nativeId,
          baseMeta: hostEntry?.meta ?? managed.meta,
        },
      )
    }

    if (managed.meta.state === 'running') {
      if (managed.queuedTurns.length >= 8) {
        throw new HubRpcError(ErrorCode.Conflict, '待执行消息队列已满（最多 8 条），请等待当前轮次完成。')
      }
      managed.queuedTurns.push({
        engineId: managed.meta.engineId,
        turnId,
        rawText: text,
        displayUserText,
        stagedImages,
        stagedFiles,
        providerId: overrides?.providerId,
        modelId: overrides?.modelId,
        reasoningEffort: overrides?.reasoningEffort,
        mode: overrides?.mode,
        topicSync: overrides?.topicSync,
        turnContext: overrides?.turnContext,
        allowedWorkspaceRoots: overrides?.allowedWorkspaceRoots,
      })
      this.syncManagedQueuedMeta(managed)
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return { turnId }
    }

    if (managed.handle.isAlive && !managed.handle.isAlive()) {
      await this.reopenManagedHandle(managed)
    }

    await this.applyTurnOverrides(managed, {
      providerId: overrides?.providerId,
      modelId: overrides?.modelId,
      reasoningEffort: overrides?.reasoningEffort,
      mode: overrides?.mode,
    })

    this.startManagedTurn(managed, {
      turnId,
      rawText: text,
      displayUserText,
      stagedImages,
      stagedFiles,
      topicSync: overrides?.topicSync,
      turnContext: overrides?.turnContext,
    })

    return { turnId }
  }

  private async handoff(source: SessionMeta, opts: HandoffOptions, previous?: ManagedSession): Promise<ManagedSession> {
    if (this.openingEngine.has(source.id)) throw new HubRpcError(ErrorCode.Conflict, '正在切换引擎')
    const controller = new AbortController()
    this.openingEngine.set(source.id, controller)
    try {
      return await this.openHandoff(source, opts, controller.signal, previous)
    } finally {
      this.openingEngine.delete(source.id)
    }
  }

  private async openHandoff(source: SessionMeta, opts: HandoffOptions, signal: AbortSignal, previous?: ManagedSession): Promise<ManagedSession> {
    const generation = previous?.turnGeneration
    const lastSeq = source.lastSeq
    const id = source.id
    const engineId = opts.engineId ?? source.engineId
    const record = this.tasks.get(id)
    const disk = this.history.events(id)
    const tail = previous?.events ?? (record ? [] : this.hostInspector.readHostSessionEvents(id)?.events ?? [])
    const events = [...disk, ...tail.filter(e => e.seq > (disk.at(-1)?.seq ?? -1))]
    const restoring = engineId === source.engineId
    const providerId = opts.providerId ?? (restoring ? source.providerId : undefined)
    const model = opts.modelId ?? (restoring ? source.model : undefined)
    const { adapter, extraEnv: env } = await this.resolveEngine({ engineId, providerId, modelId: model })
    const requiresWorkspace = adapter.capabilities().requiresWorkspace !== false
    const allowedRoots =
      opts.allowedWorkspaceRoots !== undefined
        ? [...new Set(opts.allowedWorkspaceRoots)]
        : [...new Set([...this.getWorkspaceRoots(), getManagedWorktreesRoot()])]

    const candidateCwd = (previous?.meta.cwd ?? source.cwd ?? '').trim()
    let openCwd: string
    let metaCwd: string
    let metaWorkspaces: string[] | undefined

    if (!requiresWorkspace) {
      if (!candidateCwd || candidateCwd.startsWith('assistant://')) {
        openCwd = this.resolveVirtualAssistantWorkspace(adapter.id)
        metaCwd = ''
        metaWorkspaces = undefined
      } else {
        try {
          const resolved = resolveAllowedWorkspacePath(candidateCwd, allowedRoots)
          openCwd = resolved
          metaCwd = resolved
          const resolvedWorkspaces = [resolved]
          for (const extra of previous?.meta.workspaces ?? source.workspaces ?? []) {
            try {
              const w = resolveAllowedWorkspacePath(extra, allowedRoots)
              if (!resolvedWorkspaces.includes(w)) resolvedWorkspaces.push(w)
            } catch {
              // ignore disallowed extra workspace
            }
          }
          metaWorkspaces = resolvedWorkspaces
        } catch {
          openCwd = this.resolveVirtualAssistantWorkspace(adapter.id)
          metaCwd = ''
          metaWorkspaces = undefined
        }
      }
    } else {
      const resolved = previous?.meta.cwd?.trim()
        ? resolveAllowedWorkspacePath(previous.meta.cwd, allowedRoots)
        : this.resolveHostMaterializeCwd(source, opts.allowedWorkspaceRoots)
      openCwd = resolved
      metaCwd = resolved
      const resolvedWorkspaces = [resolved]
      for (const extra of previous?.meta.workspaces ?? source.workspaces ?? []) {
        try {
          const w = resolveAllowedWorkspacePath(extra, allowedRoots)
          if (!resolvedWorkspaces.includes(w)) resolvedWorkspaces.push(w)
        } catch {
          // ignore disallowed extra workspace
        }
      }
      metaWorkspaces = resolvedWorkspaces
    }

    const storedMeta = this.metaStore.get(id)
    const ownerRole: ViewerRole =
      previous?.ownerRole ?? record?.ownerRole ?? storedMeta?.ownerRole ?? 'owner'
    const ownerSubject =
      previous?.ownerSubject ??
      record?.ownerSubject ??
      storedMeta?.ownerSubject ??
      (ownerRole === 'owner' ? OWNER_SUBJECT : `legacy:${ownerRole}`)
    const ownerTokenKid =
      previous?.ownerTokenKid ?? record?.ownerTokenKid ?? storedMeta?.ownerTokenKid
    if (ownerRole !== 'owner' || ownerTokenKid || ownerSubject !== OWNER_SUBJECT) {
      this.metaStore.setOwner(id, ownerRole, ownerTokenKid, ownerSubject)
    }

    const meta: SessionMeta = {
      ...source,
      id,
      engineId,
      cwd: metaCwd,
      workspaces: metaWorkspaces,
      providerId,
      model,
      models: undefined,
      reasoningEffort: opts.reasoningEffort ?? (restoring ? source.reasoningEffort : undefined),
      mode: opts.mode ?? (restoring ? source.mode : undefined),
      state: 'idle',
      updatedAt: Date.now(),
      lastSeq: events.at(-1)?.seq ?? -1,
      slashCommands: undefined,
      subagents: undefined,
      liveStatusText: undefined,
      turnStartedAt: undefined,
    }
    const aliases = new Set(record?.aliases ?? [])
    if (previous?.nativeId) aliases.add('host:' + source.engineId + ':' + previous.nativeId)
    if (id.startsWith('host:')) aliases.add(id)
    const hasUserTurn = events.some(e => e.type === 'message.user')
    const hasPriorContext = events.some(
      e =>
        e.type === 'message.user' ||
        e.type === 'message.assistant.delta' ||
        e.type === 'tool.call' ||
        e.type === 'plan.updated',
    )
    const recoverHistory = restoring && opts.recoverRejectedHistory && needsClaudeHistoryRecovery(engineId, events)
    const resumeNativeId = restoring && !recoverHistory
      ? this.resolveTaskResumeNativeId(id, engineId, record, previous)
      : undefined
    const pendingMemoryPrefix = restoring && !hasUserTurn ? record?.pendingMemoryPrefix : undefined

    const next: ManagedSession = {
      meta,
      autoTitle: previous?.autoTitle ?? storedMeta?.autoTitle ?? source.autoTitle ?? source.title,
      originalCwd: metaCwd,
      originalWorkspaces: metaWorkspaces ? [...metaWorkspaces] : undefined,
      handle: undefined as unknown as EngineSession,
      events: events.slice(-MAX_EVENTS_PER_SESSION),
      baseSeq: events.at(-MAX_EVENTS_PER_SESSION)?.seq ?? events[0]?.seq ?? 0,
      queuedTurns: previous?.queuedTurns ?? [],
      turnGeneration: 0,
      ...(resumeNativeId ? { nativeId: resumeNativeId } : {}),
      providerId,
      extraEnv: env,
      ownerRole,
      ownerSubject,
      ...(ownerTokenKid ? { ownerTokenKid } : {}),
    }
    let committed = false
    const pending: AgentEventBody[] = []
    const publishMeta = () => {
      if (!committed || next.closed) return
      next.meta.updatedAt = Date.now()
      next.meta = this.decorateManagedMeta(next)
      const activePendingMemory = this.tasks.get(id)?.pendingMemoryPrefix
      const current: TaskRecord = {
        meta: next.meta,
        aliases: [...aliases],
        pendingTopic: this.tasks.get(id)?.pendingTopic,
        ...(activePendingMemory ? { pendingMemoryPrefix: activePendingMemory } : {}),
        ...this.buildTaskOwnershipFields(ownerRole, ownerSubject, ownerTokenKid),
      }
      this.history.save(current, [])
      this.tasks.set(id, current)
      this.callbacks.onSessionUpdated(next.meta)
    }
    const mcpBindings = await this.resolveSessionMcpBindings(id)
    const handle = await adapter.openSession({
      sessionId: id,
      cwd: openCwd,
      ...(metaWorkspaces && metaWorkspaces.length > 1 ? { additionalWorkspaces: metaWorkspaces.slice(1) } : {}),
      providerId,
      modelId: model,
      mode: meta.mode,
      reasoningEffort: meta.reasoningEffort,
      ...(resumeNativeId ? { resumeNativeId } : {}),
      env,
      ...mcpBindings,
      ...this.liveSubagentCallbacks(next),
      emit: body => {
        if (next.closed) return
        if (committed) this.appendEvent(next, body)
        else pending.push(body)
      },
      onNativeSessionLinked: nativeId => {
        if (next.closed) return
        const clean = nativeId.trim()
        if (!clean) return
        next.nativeId = clean
        const aliasId = 'host:' + engineId + ':' + clean
        aliases.add(aliasId)
        this.metaStore.linkAlias(id, aliasId)
        linkSessionAttachmentAlias(id, aliasId)
        publishMeta()
      },
      onModelsChanged: (current, models) => {
        if (next.closed) return
        next.meta.model ??= current
        next.meta.models = models
        publishMeta()
      },
      onSlashCommandsChanged: commands => {
        if (next.closed) return
        next.meta.slashCommands = commands
        publishMeta()
      },
      onModeChanged: mode => {
        if (next.closed) return
        if (next.meta.mode === mode) return
        next.meta.mode = mode
        publishMeta()
      },
    })
    next.handle = handle
    if (recoverHistory) {
      // Only quote visible dialogue. No native history, thinking, tool data, or attachments are replayed.
      next.handoffPrefix = handoffContext(events.filter(e => e.type === 'message.user' || e.type === 'message.assistant.delta'))
    } else if (pendingMemoryPrefix) {
      next.handoffPrefix = pendingMemoryPrefix
    } else if (restoring && (Boolean(resumeNativeId) || handle.hasRestoredHistory === true)) {
      next.handoffPrefix = undefined
    } else if (hasPriorContext) {
      next.handoffPrefix = handoffContext(events)
    } else {
      next.handoffPrefix = undefined
    }
    try {
      if (signal.aborted || this.closedAll || previous?.closed || this.sessions.get(id) !== previous ||
          previous?.turnGeneration !== generation || source.lastSeq !== lastSeq || this.tasks.get(id) !== record) {
        throw new HubRpcError(ErrorCode.Conflict, '任务已更新或取消，请重新发送。')
      }
      const updated: TaskRecord = {
        meta: next.meta,
        aliases: [...aliases],
        pendingTopic: record?.pendingTopic,
        ...(pendingMemoryPrefix ? { pendingMemoryPrefix } : {}),
        ...this.buildTaskOwnershipFields(ownerRole, ownerSubject, ownerTokenKid),
      }
      this.tasks.set(id, updated)
      next.meta = this.decorateManagedMeta(next)
      updated.meta = next.meta
      this.history.save(updated, tail)
    } catch (err) {
      if (record) this.tasks.set(id, record)
      else this.tasks.delete(id)
      next.closed = true
      await handle.close().catch(() => undefined)
      throw err
    }
    if (previous) {
      previous.closed = true
      this.trackHandleClose(id, previous.handle)
    }
    committed = true
    this.sessions.set(id, next)
    for (const body of pending) this.appendEvent(next, body)
    this.callbacks.onSessionUpdated(next.meta)
    return next
  }

  private async reopenManagedHandle(managed: ManagedSession): Promise<void> {
    const adapter = this.adapters.get(managed.meta.engineId)
    if (!adapter) return
    const sessionId = managed.meta.id
    const prevHandle = managed.handle
    await prevHandle?.close().catch(() => undefined)
    try {
      const mcpBindings = await this.resolveSessionMcpBindings(sessionId)
      const freshHandle = await adapter.openSession({
        sessionId,
        cwd: this.resolveAdapterOpenCwd(adapter, managed.meta.cwd),
        ...(managed.meta.workspaces && managed.meta.workspaces.length > 1
          ? { additionalWorkspaces: managed.meta.workspaces.slice(1) }
          : {}),
        providerId: managed.providerId,
        modelId: managed.meta.model,
        reasoningEffort: managed.meta.reasoningEffort,
        mode: managed.meta.mode,
        resumeNativeId: managed.nativeId,
        env: managed.extraEnv,
        ...mcpBindings,
        ...this.liveSubagentCallbacks(managed),
        emit: body => this.appendEvent(managed, body),
        onModelsChanged: (currentModel, models) => {
          if (managed.closed) return
          this.updateModels(managed, currentModel, models)
        },
        onNativeSessionLinked: nativeId => {
          if (managed.closed) return
          const clean = nativeId.trim()
          if (clean) {
            managed.nativeId = clean
            const aliasId = `host:${adapter.id}:${clean}`
            this.metaStore.linkAlias(sessionId, aliasId)
            linkSessionAttachmentAlias(sessionId, aliasId)
            const task = this.tasks.get(sessionId)
            if (task && !task.aliases.includes(aliasId)) {
              task.aliases.push(aliasId)
              this.history.save(task, [])
            }
          }
        },
        onSlashCommandsChanged: commands => {
          if (managed.closed) return
          managed.meta.slashCommands = commands.length > 0 ? commands : undefined
          managed.meta = this.decorateManagedMeta(managed)
          this.syncPersistedTaskMeta(managed)
          this.callbacks.onSessionUpdated(managed.meta)
        },
        onModeChanged: nextMode => {
          if (managed.closed) return
          if (managed.meta.mode !== nextMode) {
            managed.meta.mode = nextMode
            managed.meta = this.decorateManagedMeta(managed)
            this.syncPersistedTaskMeta(managed)
            this.callbacks.onSessionUpdated(managed.meta)
          }
        },
        onSubagentsHint: () => {
          if (managed.closed) return
          if (!managed.nativeId) return
          const prevJson = JSON.stringify(managed.meta.subagents ?? null)
          const hostKey = `host:${managed.meta.engineId}:${managed.nativeId}`
          this.hostInspector.refreshDiscoveredSubagents?.(hostKey)
          const refreshed = this.decorateManagedMeta(managed)
          managed.meta = refreshed
          if (JSON.stringify(refreshed.subagents ?? null) !== prevJson) {
            this.callbacks.onSessionUpdated(refreshed)
          }
        },
      })
      managed.handle = freshHandle
    } catch (err) {
      const msg = formatEngineTurnError(err)
      managed.meta.state = 'error'
      managed.meta.turnStartedAt = undefined
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      throw new HubRpcError(ErrorCode.EngineError, msg)
    }
  }

  private async applyTurnOverrides(
    managed: ManagedSession,
    overrides: {
      providerId?: string
      modelId?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
      forceApply?: boolean
    },
  ): Promise<void> {
    const requestedProvider = overrides.providerId?.trim() || undefined
    const providerChanged = Boolean(requestedProvider && requestedProvider !== managed.providerId)
    const needsReopen = providerChanged || Boolean(managed.pendingProviderReopen)

    if (needsReopen) {
      const nextProvider = requestedProvider ?? managed.providerId
      const nextModel = overrides.modelId ?? managed.meta.model
      if (this.registry) {
        try {
          managed.extraEnv = this.registry.resolveSessionEnv(
            managed.meta.engineId,
            nextProvider,
            nextModel,
          )
        } catch (err) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            err instanceof Error ? err.message : String(err),
          )
        }
      }
      managed.providerId = nextProvider
      managed.meta.providerId = nextProvider
      if (overrides.modelId) managed.meta.model = overrides.modelId
      if (overrides.reasoningEffort) managed.meta.reasoningEffort = overrides.reasoningEffort
      if (overrides.mode) managed.meta.mode = overrides.mode
      managed.pendingProviderReopen = false
      await this.reopenManagedHandle(managed)
      return
    }

    const force = overrides.forceApply === true
    if (overrides.modelId && (force || overrides.modelId !== managed.meta.model)) {
      if (managed.handle.setModel) {
        await managed.handle.setModel(overrides.modelId).catch(() => undefined)
      }
      managed.meta.model = overrides.modelId
    }
    if (overrides.reasoningEffort && (force || overrides.reasoningEffort !== managed.meta.reasoningEffort)) {
      if (managed.handle.setEffort) {
        await managed.handle.setEffort(overrides.reasoningEffort).catch(() => undefined)
      }
      managed.meta.reasoningEffort = overrides.reasoningEffort
    }
    // A queued turn can leave Codex using a different policy from the saved picker preference.
    // Always apply the explicit per-message mode to its handle before turn/start.
    if (overrides.mode && this.getEngineFamily(managed.meta.engineId) === 'codex') {
      await managed.handle.setMode?.(overrides.mode)
      managed.meta.mode = overrides.mode
    } else if (overrides.mode && (force || overrides.mode !== managed.meta.mode)) {
      if (managed.handle.setMode) {
        await managed.handle.setMode(overrides.mode).catch(() => undefined)
      }
      managed.meta.mode = overrides.mode
    }
  }

  private startManagedTurn(managed: ManagedSession, item: QueuedTurnItem): void {
    const { turnId, rawText, displayUserText, stagedImages, stagedFiles } = item
    const sessionId = managed.meta.id

    const previews = stagedImages
      .map(i => i.previewBase64)
      .filter((v): v is string => Boolean(v && v.length > 0))
    const fileSummaries = stagedFiles.map(f => ({
      fileName: f.fileName,
      mimeType: f.mimeType,
      sizeBytes: f.sizeBytes,
      stagedPath: f.stagedPath,
    }))

    managed.turnGeneration++
    const myGen = managed.turnGeneration
    managed.activeTurnId = turnId
    managed.activeTurnDoneEmitted = false
    managed.activeTurnFailed = false
    managed.activeTurnPauseQueue = false
    managed.cancelled = false
    managed.meta.state = 'running'
    managed.meta.liveStatusText = undefined
    managed.meta.turnStartedAt = Date.now()
    managed.meta.updatedAt = managed.meta.turnStartedAt
    managed.meta = this.decorateManagedMeta(managed)
    this.callbacks.onSessionUpdated(managed.meta)

    this.appendEvent(managed, {
      type: 'message.user',
      messageId: `u_${turnId}`,
      text: displayUserText,
      ...(stagedImages.length > 0 ? { imageCount: stagedImages.length } : {}),
      ...(previews.length > 0 ? { imagePreviews: previews } : {}),
      ...(fileSummaries.length > 0 ? { files: fileSummaries } : {}),
    })
    const existingRec = this.metaStore.get(sessionId)
    if (!existingRec?.customTitle) {
      const hasCurrentLlmAuto =
        hasCurrentAutoTitle(existingRec) && existingRec?.autoTitleSource === 'llm'
      const heuristic = generateHeuristicSessionTitle(
        managed.meta,
        managed.events,
        this.hostInspector.getHomeDir(),
      )
      if (heuristic && !hasCurrentLlmAuto) {
        managed.autoTitle = heuristic.title
        const hostAliasId =
          managed.nativeId && !sessionId.startsWith('host:')
            ? `host:${managed.meta.engineId}:${managed.nativeId}`
            : undefined
        const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
          ? this.hostInspector.getHostSession(sessionId)
          : hostAliasId
            ? this.hostInspector.getHostSession(hostAliasId)
            : undefined
        this.metaStore.setAutoTitle(
          sessionId,
          heuristic.title,
          { source: 'heuristic', signalCount: heuristic.signals.signalCount },
          {
            hostAliasId,
            filePath: hostEntry?.filePath,
            nativeId: hostEntry?.nativeId ?? managed.nativeId,
            baseMeta: hostEntry?.meta ?? managed.meta,
          },
        )
        managed.meta = this.decorateManagedMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
      } else if (managed.meta.lastSeq <= 2 && managed.autoTitle.includes(' · ')) {
        managed.autoTitle =
          displayUserText.slice(0, 48).replace(/\s+/g, ' ').trim() || managed.autoTitle
        managed.meta = this.decorateManagedMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
      }
      // Kick off Claude-style AI naming immediately in parallel with the turn so the crisp title
      // appears within 1-2s instead of waiting for a long coding turn to finish.
      if (!hasCurrentLlmAuto) {
        this.scheduleAutoTitleRefresh(sessionId)
      }
    }

    // Auto-snapshot working tree right before launching a new turn so the user can always roll back
    try {
      const summary = displayUserText.replace(/\s+/g, ' ').trim().slice(0, 18)
      this.checkpoints.create(
        sessionId,
        managed.meta.cwd,
        summary ? `对话前自动快照 · ${summary}` : '对话前自动快照',
        { deduplicateUnchanged: true },
      )
    } catch {
      // Non-git directories gracefully skip checkpointing
    }

    this.sleepInhibitor.acquire()
    // Keep topic delivery independent of native handoff/fork memory. A queued
    // message owns its selection, so intervening turns cannot consume it.
    const initial = this.tasks.get(sessionId)?.pendingTopic
    const selected = item.topicSync ?? initial
    const topicSync = selected && this.callbacks.sessionTopic?.(managed.meta) === selected.snapshot.topicId
      ? selected : undefined
    managed.activeTopicGeneration = topicSync ? myGen : undefined
    const promptText = [managed.handoffPrefix, topicSync?.prefix, rawText].filter(v => v !== undefined).join('\n')
    let turnHadError = false
    void managed.handle
      .prompt(
        turnId,
        promptText,
        stagedImages.length > 0 ? stagedImages : undefined,
        stagedFiles.length > 0 ? stagedFiles : undefined,
        item.turnContext,
      )
      .catch(err => {
        if (managed.closed || managed.cancelled || managed.turnGeneration !== myGen) {
          return
        }
        turnHadError = true
        managed.activeTurnFailed = true
        const msg = formatEngineTurnError(err)
        this.appendEvent(managed, { type: 'error', message: msg })
        this.appendEvent(managed, { type: 'turn.done', turnId, stopReason: 'error', error: msg })
        this.appendEvent(managed, { type: 'session.state', state: 'idle', detail: msg }, { allowIdleWithQueued: true })
      })
      .finally(() => {
        this.sleepInhibitor.release()
        if (managed.closed || !this.sessions.has(sessionId) || managed.turnGeneration !== myGen) {
          return
        }
        managed.activeTopicGeneration = undefined
        if (managed.cancelled) {
          managed.meta.state = 'idle'
          managed.meta.liveStatusText = undefined
          managed.meta.turnStartedAt = undefined
          managed.meta.queuedPrompts = undefined
          managed.meta.queuedPromptsEditable = undefined
          managed.meta = this.decorateManagedMeta(managed)
          this.callbacks.onSessionUpdated(managed.meta)
          return
        }
        if (!turnHadError) {
          managed.handoffPrefix = undefined
          const task = this.tasks.get(sessionId)
          if (topicSync && !managed.activeTurnFailed && this.callbacks.sessionTopic?.(managed.meta) === topicSync.snapshot.topicId) {
            const alias = managed.nativeId ? ['host:' + managed.meta.engineId + ':' + managed.nativeId] : []
            this.metaStore.recordTopicDelivery(sessionId, topicSync.snapshot, [...(task?.aliases ?? []), ...alias])
          }
          if (task && (task.pendingMemoryPrefix || task.pendingTopic)) {
            if (!managed.activeTurnFailed) delete task.pendingTopic
            task.pendingMemoryPrefix = undefined
            this.history.save(task, [])
          }
        }
        const nextQueued = this.canAutoDrainQueued(managed, turnHadError) ? managed.queuedTurns.shift() : undefined
        this.syncManagedQueuedMeta(managed)
        if (nextQueued) {
          this.dispatching.add(sessionId)
          void this.dispatchQueued(managed, nextQueued).catch(err => {
            const active = this.sessions.get(sessionId)
            if (!active || active.closed || active.cancelled || (active === managed && active.turnGeneration !== myGen)) return
            active.queuedTurns.unshift(nextQueued)
            this.syncManagedQueuedMeta(active)
            active.activeTurnFailed = true
            this.appendEvent(active, { type: 'error', message: formatEngineTurnError(err) })
            this.appendEvent(active, { type: 'session.state', state: 'idle' }, { allowIdleWithQueued: true })
          }).finally(() => this.dispatching.delete(sessionId))
        } else if (managed.meta.state === 'running' || managed.meta.state === 'waiting_permission') {
          this.appendEvent(managed, { type: 'session.state', state: 'idle' }, { allowIdleWithQueued: true })
        } else {
          managed.meta.turnStartedAt = undefined
          managed.meta = this.decorateManagedMeta(managed)
          this.callbacks.onSessionUpdated(managed.meta)
        }
        if (!turnHadError && !managed.cancelled) {
          this.scheduleAutoTitleRefresh(sessionId)
        }
      })
  }

  private canAutoDrainQueued(managed: ManagedSession, turnHadError = false): boolean {
    if (managed.queuedTurns.length === 0) return false
    const queuedEngine = managed.queuedTurns[0]?.engineId
    if (queuedEngine && queuedEngine !== managed.meta.engineId) return true
    if (!turnHadError && !managed.activeTurnPauseQueue) return true
    // Recovering from a rejected Claude thinking history opens a fresh native session,
    // so an already-queued user prompt can safely continue once on that fresh session.
    return !turnHadError && needsClaudeHistoryRecovery(managed.meta.engineId, managed.events)
  }

  private async dispatchQueued(managed: ManagedSession, item: QueuedTurnItem): Promise<void> {
    const id = managed.meta.id
    if ((item.engineId && item.engineId !== managed.meta.engineId) || needsClaudeHistoryRecovery(managed.meta.engineId, managed.events)) {
      const next = await this.handoff(managed.meta, { ...item, recoverRejectedHistory: true }, managed)
      this.startManagedTurn(next, item)
      return
    }
    const generation = managed.turnGeneration
    await this.applyTurnOverrides(managed, { ...item, forceApply: true })
    if (!managed.closed && !managed.cancelled && managed.turnGeneration === generation && this.sessions.has(id)) {
      this.startManagedTurn(managed, item)
    }
  }

  getSessionMeta(sessionId: string): SessionMeta | undefined {
    const managed = this.sessions.get(sessionId)
    if (managed) return this.decorateManagedMeta(managed)
    const saved = this.tasks.get(sessionId)
    if (saved) return this.decorateRestoredMeta(saved)
    if (sessionId.startsWith('host:')) {
      const hostMeta = this.hostInspector.getHostSession(sessionId)?.meta
      return hostMeta ? this.metaStore.applyToMeta(hostMeta) : undefined
    }
    return undefined
  }

  getSessionNativeId(sessionId: string): string | undefined {
    const managed = this.sessions.get(sessionId)
    if (managed?.nativeId?.trim()) return managed.nativeId.trim()
    const saved = this.tasks.get(sessionId)
    if (saved) return this.resolveTaskResumeNativeId(sessionId, saved.meta.engineId, saved)
    const hostMatch = sessionId.match(/^host:[^:]+:(.+)$/)
    if (hostMatch?.[1]?.trim()) return hostMatch[1].trim()
    const persisted = this.metaStore.get(sessionId)?.nativeId?.trim()
    if (persisted) return persisted
    return undefined
  }

  /**
   * Sweeps attachment files ONLY for archived sessions (`archived === true`) whose archive age
   * exceeds 7 days (default). Active conversations are NEVER cleaned!
   */
  sweepArchivedAttachments(now = Date.now(), retentionMs?: number): number {
    return sweepExpiredArchivedAttachments(this.metaStore, retentionMs, now)
  }

  async stopSubagent(sessionId: string, subagentId: string, token: string, viewer: ViewerIdentity): Promise<void> {
    this.assertViewerCanAccessSession(sessionId, viewer)
    // Native host CLI sessions are owner-controlled. Never open a saved task, resolve an alias,
    // or pass the supplied ID to cancel() (which also clears the parent's queue).
    if (viewer.role !== 'owner') throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权停止此子任务。')
    const parent = this.sessions.get(sessionId)
    if (!parent || parent.closed || parent.meta.archived || !parent.handle?.isAlive?.() || !parent.handle.liveSubagents ||
        sessionId === subagentId) throw new HubRpcError(ErrorCode.Conflict, '当前会话没有可控制的实时子任务。')
    try { await parent.handle.liveSubagents.stop(subagentId, token) }
    catch (err) { throw new HubRpcError(ErrorCode.Conflict, err instanceof Error ? err.message : '未确认子任务已停止。') }
  }

  async cancel(sessionId: string): Promise<void> {
    if (sessionId.startsWith('live:claude-subagent:') || sessionId.startsWith('host:claude-subagent:')) {
      throw new HubRpcError(ErrorCode.Conflict, '子任务不能作为主会话停止。请在子任务详情中操作。')
    }
    const opening = this.openingEngine.get(sessionId)
    opening?.abort()
    if (opening && !this.sessions.has(sessionId)) return
    const managed = this.sessions.get(sessionId)
    if (!managed && sessionId.startsWith('host:')) {
      const ok = await this.hostInspector.cancelLiveHostSession(sessionId)
      if (!ok) {
        throw new HubRpcError(
          ErrorCode.NotFound,
          '未找到正在运行的本机 iTerm2 或 tmux 终端会话，请直接在电脑终端停止',
        )
      }
      return
    }
    const req = this.requireSession(sessionId)
    const hadActiveTurn =
      Boolean(req.activeTurnId && !req.activeTurnDoneEmitted) ||
      req.meta.state === 'running' ||
      req.meta.state === 'waiting_permission'
    const turnIdToCancel = req.activeTurnId ?? `cancel_${Date.now()}`
    const seqBeforeCancel = req.meta.lastSeq
    req.cancelled = true
    const cancelGen = ++req.turnGeneration
    req.queuedTurns = []
    this.syncManagedQueuedMeta(req)
    req.meta.liveStatusText = undefined
    req.meta.turnStartedAt = undefined
    let task!: Promise<void>
    task = (async () => {
      try {
        await req.handle.cancel()
        if (req.closed || !this.sessions.has(sessionId) || req.turnGeneration !== cancelGen) {
          return
        }
        this.syncManagedQueuedMeta(req)
        this.failOpenToolsOnCancel(req)
        if (hadActiveTurn && !req.activeTurnDoneEmitted) {
          this.appendEvent(req, {
            type: 'turn.done',
            turnId: turnIdToCancel,
            stopReason: 'cancelled',
          })
        }
        // Closing a pending tool can append tool.update after the adapter's
        // idle event. Only synthesize idle if this cancellation still needs it.
        const alreadyIdle = req.meta.state === 'idle' && req.events.some(
          ev => ev.seq > seqBeforeCancel && ev.type === 'session.state' && ev.state === 'idle',
        )
        if (!alreadyIdle) {
          this.appendEvent(req, { type: 'session.state', state: 'idle' })
        } else {
          req.meta.state = 'idle'
          req.meta.liveStatusText = undefined
          req.meta.turnStartedAt = undefined
          req.meta.updatedAt = Date.now()
          req.meta = this.decorateManagedMeta(req)
          this.callbacks.onSessionUpdated(req.meta)
        }
      } finally {
        if (req.cancelInFlight === task) {
          req.cancelInFlight = undefined
        }
      }
    })()
    req.cancelInFlight = task
    await task
  }

  private syncManagedQueuedMeta(managed: ManagedSession): void {
    const next = managed.queuedTurns.length > 0 ? managed.queuedTurns.map(q => q.displayUserText) : undefined
    managed.meta.queuedPrompts = next
    managed.meta.queuedPromptsEditable = next ? true : undefined
  }

  private resolveQueuedTurnIndex(turns: QueuedTurnItem[], index: number, expectedText?: string): number {
    if (expectedText !== undefined) {
      if (index >= 0 && index < turns.length && turns[index]!.displayUserText === expectedText) {
        return index
      }
      return turns.findIndex(q => q.displayUserText === expectedText)
    }
    return index >= 0 && index < turns.length ? index : -1
  }

  cancelQueuedPrompt(
    sessionId: string,
    opts?: { index?: number; all?: boolean },
  ): SessionCancelQueuedResult {
    const managed = this.sessions.get(sessionId)
    if (managed) {
      let removedCount = 0
      if (opts?.all === true || opts?.index === undefined) {
        removedCount = managed.queuedTurns.length
        managed.queuedTurns = []
      } else if (opts.index >= 0 && opts.index < managed.queuedTurns.length) {
        managed.queuedTurns.splice(opts.index, 1)
        removedCount = 1
      }
      this.syncManagedQueuedMeta(managed)
      if (removedCount > 0) {
        managed.meta.updatedAt = Date.now()
        managed.meta = this.decorateManagedMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
      }
      return {
        ok: true,
        queuedPrompts: managed.meta.queuedPrompts ?? [],
        removedCount,
      }
    }

    if (sessionId.startsWith('host:')) {
      const hostRes = this.hostInspector.cancelQueuedHostPrompt(sessionId, opts)
      if (!hostRes) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      return hostRes
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  editQueuedPrompt(
    sessionId: string,
    opts: { index: number; text: string; expectedText?: string },
  ): SessionEditQueuedResult {
    const trimmed = opts.text.trim()
    if (!trimmed) {
      throw new HubRpcError(ErrorCode.InvalidParams, '排队消息内容不能为空。')
    }
    const managed = this.sessions.get(sessionId)
    if (managed) {
      const resolvedIdx = this.resolveQueuedTurnIndex(managed.queuedTurns, opts.index, opts.expectedText)
      if (resolvedIdx < 0) {
        return {
          ok: false,
          updated: false,
          queuedPrompts: managed.meta.queuedPrompts ?? [],
          notice: '该排队消息已开始执行或已被移除',
        }
      }
      const target = managed.queuedTurns[resolvedIdx]!
      target.rawText = trimmed
      target.displayUserText = trimmed
      this.syncManagedQueuedMeta(managed)
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return {
        ok: true,
        updated: true,
        queuedPrompts: managed.meta.queuedPrompts ?? [],
      }
    }

    if (sessionId.startsWith('host:')) {
      const entry = this.hostInspector.getHostSession(sessionId)
      if (!entry) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      return {
        ok: false,
        updated: false,
        queuedPrompts: entry.meta.queuedPrompts ?? [],
        notice: '电脑终端原生会话的排队由终端进程托管，暂不支持直接编辑；如需修改，可先取消并重新发送',
      }
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  async sendQueuedPromptNow(
    sessionId: string,
    opts: { index: number; expectedText?: string },
  ): Promise<SessionSendQueuedNowResult> {
    const managed = this.sessions.get(sessionId)
    if (managed) {
      while (managed.cancelInFlight) {
        await managed.cancelInFlight.catch(() => undefined)
        if (managed.closed || !this.sessions.has(sessionId)) {
          throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
        }
      }

      const resolvedIdx = this.resolveQueuedTurnIndex(managed.queuedTurns, opts.index, opts.expectedText)
      if (resolvedIdx < 0) {
        return {
          ok: false,
          dispatched: false,
          queuedPrompts: managed.meta.queuedPrompts ?? [],
          notice: '该排队消息已开始执行或已被移除',
        }
      }

      const [target] = managed.queuedTurns.splice(resolvedIdx, 1)
      if (!target) {
        return {
          ok: false,
          dispatched: false,
          queuedPrompts: managed.meta.queuedPrompts ?? [],
          notice: '该排队消息已开始执行或已被移除',
        }
      }

      this.syncManagedQueuedMeta(managed)
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)

      const remainingPrompts = [...(managed.meta.queuedPrompts ?? [])]
      const isBusy = managed.meta.state === 'running' || managed.meta.state === 'waiting_permission'
      if (!isBusy) {
        try {
          managed.cancelled = false
          if ((!target.engineId || target.engineId === managed.meta.engineId) && managed.handle.isAlive && !managed.handle.isAlive()) {
            await this.reopenManagedHandle(managed)
          }
          await this.dispatchQueued(managed, target)
        } catch (err) {
          if (!managed.closed && this.sessions.has(sessionId)) {
            const restoreAt = Math.min(resolvedIdx, managed.queuedTurns.length)
            managed.queuedTurns.splice(restoreAt, 0, target)
            this.syncManagedQueuedMeta(managed)
            managed.meta.updatedAt = Date.now()
            managed.meta = this.decorateManagedMeta(managed)
            this.callbacks.onSessionUpdated(managed.meta)
          }
          throw err
        }
        return {
          ok: true,
          dispatched: true,
          turnId: target.turnId,
          queuedPrompts: remainingPrompts,
        }
      }

      const prevGen = managed.turnGeneration
      const prevCancelled = managed.cancelled
      const prevTurnId = managed.activeTurnId ?? `cancel_${Date.now()}`
      const hadActiveTurn = Boolean(managed.activeTurnId && !managed.activeTurnDoneEmitted) || isBusy
      managed.cancelled = true
      const interruptGen = ++managed.turnGeneration
      let cancelSucceeded = false
      let dispatched = false
      let task!: Promise<void>
      task = (async () => {
        try {
          await managed.handle.cancel()
          cancelSucceeded = true
          if (managed.closed || !this.sessions.has(sessionId) || managed.turnGeneration !== interruptGen) {
            return
          }
          this.failOpenToolsOnCancel(managed)
          if (hadActiveTurn && !managed.activeTurnDoneEmitted) {
            this.appendEvent(managed, {
              type: 'turn.done',
              turnId: prevTurnId,
              stopReason: 'cancelled',
            })
          }
          managed.cancelled = false
          if ((!target.engineId || target.engineId === managed.meta.engineId) && managed.handle.isAlive && !managed.handle.isAlive()) {
            await this.reopenManagedHandle(managed)
          }
          if (managed.closed || !this.sessions.has(sessionId) || managed.turnGeneration !== interruptGen) {
            return
          }
          await this.dispatchQueued(managed, target)
          dispatched = true
        } catch (err) {
          if (!managed.closed && this.sessions.has(sessionId) && managed.turnGeneration === interruptGen) {
            if (!cancelSucceeded) {
              managed.turnGeneration = prevGen
              managed.cancelled = prevCancelled
            } else {
              managed.cancelled = false
              if (managed.meta.state === 'running' || managed.meta.state === 'waiting_permission') {
                managed.meta.state = 'idle'
                managed.meta.turnStartedAt = undefined
                managed.meta.liveStatusText = undefined
              }
            }
            const restoreAt = Math.min(resolvedIdx, managed.queuedTurns.length)
            managed.queuedTurns.splice(restoreAt, 0, target)
            this.syncManagedQueuedMeta(managed)
            managed.meta.updatedAt = Date.now()
            managed.meta = this.decorateManagedMeta(managed)
            this.callbacks.onSessionUpdated(managed.meta)
          }
          throw err
        } finally {
          if (managed.cancelInFlight === task) {
            managed.cancelInFlight = undefined
          }
        }
      })()
      managed.cancelInFlight = task
      await task

      if (!dispatched) {
        return {
          ok: false,
          dispatched: false,
          queuedPrompts: managed.meta.queuedPrompts ?? [],
          notice: '当前操作已被新的停止指令中断',
        }
      }
      return {
        ok: true,
        dispatched: true,
        turnId: target.turnId,
        queuedPrompts: remainingPrompts,
      }
    }

    if (sessionId.startsWith('host:')) {
      const entry = this.hostInspector.getHostSession(sessionId)
      if (!entry) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      return {
        ok: false,
        dispatched: false,
        queuedPrompts: entry.meta.queuedPrompts ?? [],
        notice: '电脑终端原生会话的排队由终端进程托管，暂不支持直接插队发送',
      }
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  async respondPermission(
    sessionId: string,
    requestId: string,
    optionId: string | null,
    customInput?: string,
    optionIds?: string[],
  ): Promise<void> {
    const managed = this.sessions.get(sessionId)
    if (sessionId.startsWith('live:claude-subagent:')) {
      const parent = this.liveSubagentParent(sessionId)
      if (!parent || parent.meta.archived) throw new HubRpcError(ErrorCode.Conflict, '该子任务不再接受确认。')
      try { await parent.handle.respondPermission(requestId, optionId, customInput, optionIds, sessionId) }
      catch (err) { throw new HubRpcError(ErrorCode.InvalidParams, err instanceof Error ? err.message : '该确认请求已失效。') }
      return
    }
    if (sessionId.startsWith('host:claude-subagent:')) throw new HubRpcError(ErrorCode.Conflict, '历史子任务仅供查看。')
    if (!this.tasks.has(sessionId) && (!managed || requestId.startsWith('tty_perm_')) && sessionId.startsWith('host:')) {
      try {
        await this.hostInspector.respondHostPermission(sessionId, requestId, optionId, customInput, optionIds)
        return
      } catch (err) {
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          err instanceof Error ? err.message : String(err),
        )
      }
    }
    if (!managed) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }
    try {
      await managed.handle.respondPermission(requestId, optionId, customInput, optionIds)
    } catch (err) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        err instanceof Error ? err.message : String(err),
      )
    }
  }

  async setModel(
    sessionId: string,
    modelId: string,
    opts?: {
      providerId?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
    },
  ): Promise<SessionMeta> {
    const cleanModel = modelId.trim()
    if (!cleanModel) {
      throw new HubRpcError(ErrorCode.InvalidParams, 'Model ID is required.')
    }
    const cleanProvider = opts?.providerId?.trim() || undefined

    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
      ? this.hostInspector.getHostSession(sessionId)
      : hostAliasId
        ? this.hostInspector.getHostSession(hostAliasId)
        : undefined

    const saved = this.tasks.get(sessionId)
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    const engineId = managed?.meta.engineId ?? saved?.meta.engineId ?? hostEntry!.meta.engineId
    checkModeForEngine(engineId, opts?.mode, this.getEngineFamily(engineId))
    let resolvedEnv: NodeJS.ProcessEnv | undefined
    if (this.registry && cleanProvider !== undefined) {
      try {
        resolvedEnv = this.registry.resolveSessionEnv(engineId, cleanProvider, cleanModel)
      } catch (err) {
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          err instanceof Error ? err.message : String(err),
        )
      }
    }

    const persistPrefs = () => {
      this.metaStore.setSessionPrefs(
        sessionId,
        {
          providerId: cleanProvider,
          model: cleanModel,
          reasoningEffort: opts?.reasoningEffort,
          mode: opts?.mode,
        },
        {
          hostAliasId,
          filePath: hostEntry?.filePath,
          nativeId: hostEntry?.nativeId ?? managed?.nativeId,
          baseMeta: hostEntry?.meta ?? managed?.meta,
        },
      )
    }

    if (managed) {
      const providerChanged = Boolean(cleanProvider && cleanProvider !== managed.providerId)
      const recoverOnSend = managed.meta.state === 'idle' && needsClaudeHistoryRecovery(engineId, managed.events)
      if (providerChanged || recoverOnSend) {
        managed.providerId = cleanProvider ?? managed.providerId
        managed.meta.providerId = managed.providerId
        managed.meta.model = cleanModel
        if (opts?.reasoningEffort) managed.meta.reasoningEffort = opts.reasoningEffort
        if (opts?.mode) managed.meta.mode = opts.mode
        if (resolvedEnv) managed.extraEnv = resolvedEnv

        const busy = managed.meta.state === 'running' || managed.meta.state === 'waiting_permission'
        if (busy || recoverOnSend) {
          managed.pendingProviderReopen = true
        } else {
          managed.pendingProviderReopen = false
          await this.reopenManagedHandle(managed)
        }
      } else {
        if (!managed.handle.setModel) {
          throw new HubRpcError(ErrorCode.EngineError, 'Engine does not support changing models.')
        }
        const modelChanged = cleanModel !== managed.meta.model
        const nextEffort = opts?.reasoningEffort
        const effortChanged = Boolean(nextEffort && nextEffort !== managed.meta.reasoningEffort)
        const modeChanged = Boolean(opts?.mode && opts.mode !== managed.meta.mode)
        if (effortChanged && !modelChanged && nextEffort) {
          await managed.handle.setEffort?.(nextEffort)
          managed.meta.reasoningEffort = nextEffort
        }
        if (modelChanged || (!nextEffort && !opts?.mode)) {
          await managed.handle.setModel(cleanModel)
          managed.meta.model = cleanModel
        }
        if (cleanProvider) {
          managed.providerId = cleanProvider
          managed.meta.providerId = cleanProvider
        }
        if (nextEffort && modelChanged) {
          await managed.handle.setEffort?.(nextEffort)
          managed.meta.reasoningEffort = nextEffort
        }
        if (opts?.mode && (modeChanged || this.getEngineFamily(engineId) === 'codex')) {
          await managed.handle.setMode?.(opts.mode)
          managed.meta.mode = opts.mode
        }
      }
      persistPrefs()
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }

    persistPrefs()
    if (saved) {
      saved.meta = this.metaStore.applyToMeta({
        ...saved.meta,
        providerId: cleanProvider ?? saved.meta.providerId,
        model: cleanModel,
        reasoningEffort: opts?.reasoningEffort ?? saved.meta.reasoningEffort,
        mode: opts?.mode ?? saved.meta.mode,
      })
      this.history.save(saved, [])
      this.callbacks.onSessionUpdated(saved.meta)
      return saved.meta
    }
    if (sessionId.startsWith('host:')) {
      await this.hostInspector
        .trySwitchLiveHostModel(
          sessionId,
          cleanModel,
          opts?.reasoningEffort ?? hostEntry!.meta.reasoningEffort,
        )
        .catch(() => false)
    }

    const updated = this.metaStore.applyToMeta({
      ...hostEntry!.meta,
      ...(cleanProvider ? { providerId: cleanProvider } : {}),
      model: cleanModel,
      ...(opts?.reasoningEffort ? { reasoningEffort: opts.reasoningEffort } : {}),
      ...(opts?.mode ? { mode: opts.mode } : {}),
      updatedAt: Date.now(),
    })
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  async setMode(sessionId: string, mode: SessionMode): Promise<SessionMeta> {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry =
      sessionId.startsWith('host:') && !this.tasks.has(sessionId)
        ? this.hostInspector.getHostSession(sessionId)
        : hostAliasId
          ? this.hostInspector.getHostSession(hostAliasId)
          : undefined
    const saved = this.tasks.get(sessionId)
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }
    const engineId = managed?.meta.engineId ?? saved?.meta.engineId ?? hostEntry!.meta.engineId
    checkModeForEngine(engineId, mode, this.getEngineFamily(engineId))

    const persistPrefs = () => {
      this.metaStore.setSessionPrefs(
        sessionId,
        { mode },
        {
          hostAliasId,
          filePath: hostEntry?.filePath,
          nativeId: hostEntry?.nativeId ?? managed?.nativeId,
          baseMeta: hostEntry?.meta ?? managed?.meta,
        },
      )
    }

    if (managed) {
      if (managed.handle.setMode) {
        await managed.handle.setMode(mode)
      }
      persistPrefs()
      managed.meta.mode = mode
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }
    persistPrefs()
    if (saved) {
      saved.meta = this.metaStore.applyToMeta({ ...saved.meta, mode })
      this.history.save(saved, [])
      this.callbacks.onSessionUpdated(saved.meta)
      return saved.meta
    }
    const updated = this.metaStore.applyToMeta({ ...hostEntry!.meta, mode })
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  async setEffort(sessionId: string, reasoningEffort: ReasoningEffort): Promise<SessionMeta> {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry =
      sessionId.startsWith('host:') && !this.tasks.has(sessionId)
        ? this.hostInspector.getHostSession(sessionId)
        : hostAliasId
          ? this.hostInspector.getHostSession(hostAliasId)
          : undefined
    const saved = this.tasks.get(sessionId)
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    this.metaStore.setSessionPrefs(
      sessionId,
      { reasoningEffort },
      {
        hostAliasId,
        filePath: hostEntry?.filePath,
        nativeId: hostEntry?.nativeId ?? managed?.nativeId,
        baseMeta: hostEntry?.meta ?? managed?.meta,
      },
    )

    if (managed) {
      if (managed.handle.setEffort) {
        await managed.handle.setEffort(reasoningEffort)
      }
      managed.meta.reasoningEffort = reasoningEffort
      managed.meta.updatedAt = Date.now()
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }
    if (saved) {
      saved.meta = this.metaStore.applyToMeta({ ...saved.meta, reasoningEffort })
      this.history.save(saved, [])
      this.callbacks.onSessionUpdated(saved.meta)
      return saved.meta
    }
    if (sessionId.startsWith('host:') && hostEntry!.meta.model) {
      await this.hostInspector
        .trySwitchLiveHostModel(sessionId, hostEntry!.meta.model, reasoningEffort)
        .catch(() => false)
    }
    const updated = this.metaStore.applyToMeta({ ...hostEntry!.meta, reasoningEffort })
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  private async ensureLiveSessionForControl(
    sessionId: string,
    opts?: { allowedWorkspaceRoots?: string[] },
  ): Promise<ManagedSession> {
    this.assertThreadWritable(sessionId)
    const existing = this.sessions.get(sessionId)
    if (existing) return existing
    const saved = this.tasks.get(sessionId)
    if (saved) {
      return await this.handoff(
        this.metaStore.applyToMeta(saved.meta),
        { ...(opts?.allowedWorkspaceRoots !== undefined ? { allowedWorkspaceRoots: opts.allowedWorkspaceRoots } : {}) },
        undefined,
      )
    }
    if (sessionId.startsWith('host:') && !this.tasks.has(sessionId)) {
      const hostLoaded = this.hostInspector.readHostSessionEvents(sessionId)
      const hostEntry = this.hostInspector.getHostSession(sessionId)
      if (!hostLoaded || !hostEntry) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      await this.createSession({
        engineId: hostEntry.meta.engineId,
        cwd: hostEntry.meta.cwd,
        workspaces: hostEntry.meta.workspaces,
        title: hostEntry.meta.title,
        modelId: hostEntry.meta.model,
        reasoningEffort: hostEntry.meta.reasoningEffort,
        mode: hostEntry.meta.mode,
        fixedSessionId: sessionId,
        resumeNativeId: hostEntry.nativeId,
        seedEvents: hostLoaded.events,
      })
      const created = this.sessions.get(sessionId)
      if (created) return created
    }
    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  async compactSession(
    sessionId: string,
    instructions?: string,
    opts?: { allowedWorkspaceRoots?: string[] },
  ): Promise<void> {
    const managed = await this.ensureLiveSessionForControl(sessionId, opts)
    if (managed.meta.state === 'running' || managed.meta.state === 'waiting_permission') {
      throw new HubRpcError(ErrorCode.Conflict, '当前会话正在执行任务，请等待完成后再压缩上下文。')
    }
    if (!managed.handle.compact) {
      throw new HubRpcError(ErrorCode.EngineUnavailable, '当前引擎暂不支持主动压缩上下文。')
    }
    try {
      await managed.handle.compact(instructions)
    } catch (err) {
      throw new HubRpcError(ErrorCode.EngineError, formatEngineTurnError(err))
    }
  }

  private loadSessionSourceForFork(sessionId: string): {
    meta: SessionMeta
    events: AgentEvent[]
    managed?: ManagedSession
    ownerRole?: ViewerRole
    ownerSubject?: string
    ownerTokenKid?: string
    providerId?: string
  } {
    const managed = this.sessions.get(sessionId)
    const saved = this.tasks.get(sessionId)
    const storedMeta = this.metaStore.get(sessionId)

    if (managed) {
      const meta = this.decorateManagedMeta(managed)
      const events = saved ? this.history.events(sessionId) : managed.baseSeq > 0
        ? [...this.history.events(sessionId).filter(e => e.seq < managed.baseSeq), ...managed.events]
        : managed.events
      return {
        meta,
        events,
        managed,
        ownerRole: managed.ownerRole ?? storedMeta?.ownerRole,
        ownerSubject: managed.ownerSubject ?? storedMeta?.ownerSubject,
        ownerTokenKid: managed.ownerTokenKid ?? storedMeta?.ownerTokenKid,
        providerId: managed.providerId ?? meta.providerId,
      }
    }

    if (saved) {
      const meta = this.metaStore.applyToMeta(saved.meta)
      return {
        meta,
        events: this.history.events(sessionId),
        ownerRole: saved.ownerRole ?? storedMeta?.ownerRole,
        ownerSubject: saved.ownerSubject ?? storedMeta?.ownerSubject,
        ownerTokenKid: saved.ownerTokenKid ?? storedMeta?.ownerTokenKid,
        providerId: meta.providerId,
      }
    }

    if (sessionId.startsWith('host:')) {
      const hostLoaded = this.hostInspector.readHostSessionEvents(sessionId)
      const hostEntry = this.hostInspector.getHostSession(sessionId)
      if (hostLoaded || hostEntry) {
        const meta = this.metaStore.applyToMeta(hostLoaded?.session ?? hostEntry!.meta)
        return {
          meta,
          events: hostLoaded?.events ?? [],
          ownerRole: storedMeta?.ownerRole ?? 'owner',
          ownerSubject: storedMeta?.ownerSubject ?? OWNER_SUBJECT,
          providerId: meta.providerId,
        }
      }
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  private async withMessageForkPoints<T>(
    source: ReturnType<SessionManager['loadSessionSourceForFork']>, allowedRoots: string[] | undefined,
    visit: (points: ReadonlyMap<string, string>, fork: (cursorId: string) => Promise<string>) => Promise<T>,
  ): Promise<T> {
    const { meta, managed, events } = source
    const adapter = this.adapters.get(meta.engineId)
    const nativeId = this.resolveTaskResumeNativeId(meta.id, meta.engineId, this.tasks.get(meta.id), managed)
    if (!adapter?.withForkCursors || !nativeId || meta.state === 'running' || meta.state === 'waiting_permission' ||
        events[0]?.seq !== 0 || !events.some(e => e.type === 'message.user')) {
      return visit(new Map(), async () => { throw new HubRpcError(ErrorCode.Conflict, '当前会话没有可用的分支位置。') })
    }
    const cwd = resolveAllowedWorkspacePath(managed?.handle?.cwd ?? meta.cwd, allowedRoots ?? [...this.getWorkspaceRoots(), getManagedWorktreesRoot()])
    return adapter.withForkCursors(nativeId, cwd, async (native, fork) => {
      // Disk-backed user events use the native UUID; Hub turns instead carry an opaque live cursor
      // observed at insertion. Join it against this exact native replay, never against message text.
      const replayIds = new Set(native.values())
      const live = new Map<string, string>()
      for (const e of events) if (e.type === 'turn.done') {
        const id = e.forkCursorIds?.findLast(id => replayIds.has(id))
        if (id) live.set(`u_${e.turnId}`, id)
      }
      const points = new Map<string, string>()
      const seen = new Set<string>()
      for (const e of events) if (e.type === 'message.user') {
        const id = native.get(e.messageId) ?? live.get(e.messageId)
        if (id && !seen.has(e.messageId)) points.set(e.messageId, id)
        else points.delete(e.messageId)
        seen.add(e.messageId)
      }
      return visit(points, fork)
    })
  }

  private readonly forkPointReads = new Map<string, Promise<string[]>>()

  async listForkPoints(sessionId: string, allowedRoots?: string[]): Promise<string[]> {
    // Several devices may open the same timeline. Bound concurrent native readers, and never
    // share a result across workspace scopes. Executing a fork always performs its own fresh read.
    const key = JSON.stringify([sessionId, allowedRoots ?? [...this.getWorkspaceRoots(), getManagedWorktreesRoot()]])
    const pending = this.forkPointReads.get(key)
    if (pending) return pending
    if (this.forkPointReads.size >= 4) throw new HubRpcError(ErrorCode.Conflict, '正在读取其他会话，请稍后重试。')
    const request = this.withMessageForkPoints(this.loadSessionSourceForFork(sessionId), allowedRoots, async points => [...points.keys()])
    this.forkPointReads.set(key, request)
    try { return await request } finally { this.forkPointReads.delete(key) }
  }

  private isNativeForkAvailableForSource(source: {
    meta: SessionMeta
    managed?: ManagedSession
  }): boolean {
    if (source.meta.state === 'running' || source.meta.state === 'waiting_permission') {
      return false
    }
    const adapter = this.adapters.get(source.meta.engineId)
    if (!adapter || adapter.capabilities().fork !== true) {
      return false
    }
    if (source.managed) {
      if (typeof source.managed.handle.fork !== 'function') return false
      if (typeof source.managed.handle.supportsNativeFork === 'function') {
        return source.managed.handle.supportsNativeFork()
      }
    }
    return true
  }

  async previewForkSession(
    sessionId: string,
    opts?: { focus?: string },
  ): Promise<SessionForkPreviewResult> {
    const source = this.loadSessionSourceForFork(sessionId)
    let artifacts: ArtifactInfo[] = []
    try {
      artifacts = this.listArtifacts(sessionId)
    } catch {
      artifacts = []
    }
    const snapshot = extractForkMemorySnapshot(source.meta, source.events, { artifacts })
    const cleanFocus = opts?.focus?.trim() || undefined
    const needsLlm =
      snapshot.priorInheritedMemory !== undefined ||
      (snapshot.sourceCharCount >= FORK_PREVIEW_MIN_CHARS_FOR_LLM &&
        snapshot.sourceMessageCount >= FORK_PREVIEW_MIN_MESSAGES_FOR_LLM)
    const candidate = needsLlm
      ? await this.resolveTitleModelCandidate({ probeIfNeeded: false, allowClaudeCli: false })
      : undefined
    if (needsLlm && !candidate && this.registry) {
      // Warm HTTP provider probing asynchronously for future forks without stalling this preview.
      void this.registry.ensureProvidersProbedForAutoTitle().catch(() => undefined)
    }
    const compressed = await compressSessionMemory(snapshot, {
      focus: cleanFocus,
      candidate,
      minCharsForLlm: FORK_PREVIEW_MIN_CHARS_FOR_LLM,
      minMessagesForLlm: FORK_PREVIEW_MIN_MESSAGES_FOR_LLM,
      allowCliFallback: false,
      timeoutMs: FORK_PREVIEW_LLM_TIMEOUT_MS,
    })
    return {
      sessionId,
      sourceTitle: source.meta.title,
      sourceEngineId: source.meta.engineId,
      suggestedTitle: suggestForkSessionTitle(source.meta.title, 'memory', cleanFocus),
      memory: compressed.memory,
      source: compressed.source,
      ...(compressed.modelLabel ? { modelLabel: compressed.modelLabel } : {}),
      sourceMessageCount: snapshot.sourceMessageCount,
      sourceCharCount: snapshot.sourceCharCount,
      compressedCharCount: compressed.memory.length,
      touchedFiles: snapshot.touchedFiles,
      nativeForkSupported: this.isNativeForkAvailableForSource(source),
    }
  }

  async forkSession(
    sessionId: string,
    title?: string,
    opts?: { allowedWorkspaceRoots?: string[] },
  ): Promise<SessionMeta> {
    const res = await this.forkSessionDetailed(
      { sessionId, ...(title !== undefined ? { title } : {}) },
      opts,
    )
    return res.session
  }

  async forkSessionDetailed(
    params: SessionForkParams,
    opts?: {
      allowedWorkspaceRoots?: string[]
      turnContext?: TurnExecutionContext
    },
  ): Promise<SessionForkResult> {
    const source = this.loadSessionSourceForFork(params.sessionId)
    const cleanFocus = params.focus?.trim() || undefined
    const cleanTargetEngine = params.engineId?.trim() || undefined
    const wantsCrossEngine = Boolean(cleanTargetEngine && cleanTargetEngine !== source.meta.engineId)
    const hasMemoryOptions = Boolean(
      params.memory !== undefined ||
        cleanFocus ||
        wantsCrossEngine ||
        params.providerId ||
        params.modelId ||
        params.reasoningEffort ||
        params.mode ||
        params.initialPrompt?.trim(),
    )

    const effectiveStrategy: SessionForkStrategy =
      params.strategy ?? (params.beforeMessageId !== undefined ? 'native' : undefined) ??
      (hasMemoryOptions
        ? 'memory'
        : this.isNativeForkAvailableForSource(source)
          ? 'native'
          : 'memory')

    if (params.beforeMessageId !== undefined && (effectiveStrategy !== 'native' || params.memory !== undefined)) {
      throw new HubRpcError(ErrorCode.InvalidParams, '从历史消息之前创建分支不支持压缩记忆。')
    }
    if (effectiveStrategy === 'native') {
      if (wantsCrossEngine) {
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          '保留完整原历史仅支持在原引擎内创建分支；跨引擎分叉请使用压缩记忆模式。',
        )
      }
      if (source.meta.state === 'running' || source.meta.state === 'waiting_permission') {
        throw new HubRpcError(ErrorCode.Conflict, '当前会话正在执行任务，请等待完成后再创建分支。')
      }

      // Check runtime native-fork capability; if the engine or live ACP session doesn't expose
      // native fork (e.g. older Claude/AGY ACP without `session/fork`), fall back cleanly to fast
      // memory fork instead of failing the user's send.
      let childSource: Pick<ManagedSession, 'meta' | 'events' | 'ownerRole' | 'ownerSubject' | 'ownerTokenKid' | 'providerId'> = source
      let forkedNativeId: string | undefined
      if (params.beforeMessageId !== undefined) {
        const beforeId = params.beforeMessageId
        const cut = source.events.findIndex(e => e.type === 'message.user' && e.messageId === beforeId)
        if (cut < 0) throw new HubRpcError(ErrorCode.InvalidParams, '这条消息不在原会话中。')
        childSource = { ...source, events: source.events.slice(0, cut) }
        const sourceSeq = source.meta.lastSeq
        try {
          forkedNativeId = await this.withMessageForkPoints(source, opts?.allowedWorkspaceRoots, async (points, fork) => {
            const cursorId = points.get(beforeId)
            if (!cursorId) throw new HubRpcError(ErrorCode.Conflict, '这条消息已没有可用的分支位置，请返回原会话刷新。')
            const latest = this.loadSessionSourceForFork(params.sessionId)
            if (latest.managed !== source.managed || latest.meta.engineId !== source.meta.engineId || latest.meta.lastSeq !== sourceSeq ||
                latest.meta.state === 'running' || latest.meta.state === 'waiting_permission') {
              throw new HubRpcError(ErrorCode.Conflict, '原会话已变化，请稍后重试。')
            }
            return fork(cursorId)
          })
        } catch (err) {
          if (err instanceof HubRpcError) throw err
          throw new HubRpcError(ErrorCode.EngineError, formatEngineTurnError(err))
        }
        if (!forkedNativeId) throw new HubRpcError(ErrorCode.EngineError, '引擎未创建独立会话。')
      } else if (this.isNativeForkAvailableForSource(source)) {
        const managed = await this.ensureLiveSessionForControl(params.sessionId, {
          ...(opts?.allowedWorkspaceRoots !== undefined
            ? { allowedWorkspaceRoots: opts.allowedWorkspaceRoots }
            : {}),
        })
        if (managed.meta.state === 'running' || managed.meta.state === 'waiting_permission') {
          throw new HubRpcError(ErrorCode.Conflict, '当前会话正在执行任务，请等待完成后再创建分支。')
        }
        const liveSupportsFork =
          typeof managed.handle.fork === 'function' &&
          (typeof managed.handle.supportsNativeFork !== 'function' || managed.handle.supportsNativeFork())

        if (liveSupportsFork) {
          try {
            forkedNativeId = (await managed.handle.fork!()).nativeSessionId
            childSource = managed
          } catch (err) {
            if (!isNativeForkUnsupportedError(err)) throw new HubRpcError(ErrorCode.EngineError, formatEngineTurnError(err))
          }
        }
      }
      if (forkedNativeId) {
        const { meta, events, providerId, ownerRole, ownerSubject, ownerTokenKid } = childSource
        const forkedSessionId = `sess_${crypto.randomBytes(8).toString('hex')}`
        const forkedMeta = await this.createSession({
          engineId: meta.engineId,
          cwd: meta.cwd,
          workspaces: meta.workspaces,
          title: params.title?.trim() || suggestForkSessionTitle(meta.title, 'native', cleanFocus),
          providerId: params.providerId ?? providerId ?? meta.providerId,
          modelId: params.modelId ?? meta.model,
          reasoningEffort: params.reasoningEffort ?? meta.reasoningEffort,
          mode: params.mode ?? meta.mode,
          forkedFrom: {
            parentSessionId: params.sessionId, parentTitle: meta.title, parentEngineId: meta.engineId,
            strategy: 'native', ...(cleanFocus ? { focus: cleanFocus } : {}), compressedAt: Date.now(),
          },
          ...(meta.topicId ? { topicId: meta.topicId, topicRole: meta.topicRole } : {}),
          fixedSessionId: forkedSessionId,
          resumeNativeId: forkedNativeId,
          seedEvents: events.map((ev, seq) => ({ ...ev, seq, sessionId: forkedSessionId })),
          viewerRole: ownerRole, viewerSubject: ownerSubject, tokenKid: ownerTokenKid,
          allowedWorkspaceRoots: opts?.allowedWorkspaceRoots,
        })
        const cleanInitialPrompt = params.initialPrompt?.trim()
        if (cleanInitialPrompt) await this.prompt(forkedSessionId, cleanInitialPrompt, opts)
        return { session: this.sessions.get(forkedSessionId)?.meta ?? forkedMeta, strategy: 'native' }
      }
    }

    // Memory-compressed fork: works universally across all engines, supports cross-engine handoff,
    // and parallelizes context compression with target engine startup to eliminate serial latency.
    const targetEngineId = cleanTargetEngine || source.meta.engineId
    const sameEngine = targetEngineId === source.meta.engineId
    const targetProviderId = params.providerId ?? (sameEngine ? source.providerId : undefined)
    const targetModelId = params.modelId ?? (sameEngine ? source.meta.model : undefined)
    const targetEffort = params.reasoningEffort ?? (sameEngine ? source.meta.reasoningEffort : undefined)
    const targetMode = params.mode ?? (sameEngine ? source.meta.mode : undefined)

    let artifacts: ArtifactInfo[] = []
    try {
      artifacts = this.listArtifacts(params.sessionId)
    } catch {
      artifacts = []
    }
    const snapshot = extractForkMemorySnapshot(source.meta, source.events, { artifacts })

    const now = Date.now()
    const forkedSessionId = `sess_${crypto.randomBytes(8).toString('hex')}`
    const resolvedTitle =
      params.title?.trim() || suggestForkSessionTitle(source.meta.title, 'memory', cleanFocus)
    const forkedFrom: SessionForkOrigin = {
      parentSessionId: params.sessionId,
      parentTitle: source.meta.title,
      parentEngineId: source.meta.engineId,
      strategy: 'memory',
      ...(cleanFocus ? { focus: cleanFocus } : {}),
      compressedAt: now,
    }

    // Avoid binding a fresh forked session directly to a parent's temporary managed worktree path.
    const baseCwd = source.meta.worktree?.baseRepoPath || source.meta.cwd
    const extraWorkspaces = (source.meta.workspaces ?? []).filter(
      w => Boolean(w && w.trim()) && w !== source.meta.cwd && w !== baseCwd,
    )
    const resolvedWorkspaces = baseCwd ? [baseCwd, ...extraWorkspaces] : extraWorkspaces

    const compressPromise: Promise<{
      memory: string
      source?: 'llm' | 'structured'
      modelLabel?: string
    }> =
      params.memory !== undefined
        ? Promise.resolve({ memory: params.memory.trim() })
        : (async () => {
            try {
              const needsLlm =
                snapshot.priorInheritedMemory !== undefined ||
                (snapshot.sourceCharCount >= FORK_HOT_MIN_CHARS_FOR_LLM &&
                  snapshot.sourceMessageCount >= FORK_HOT_MIN_MESSAGES_FOR_LLM)
              const candidate = needsLlm
                ? await this.resolveTitleModelCandidate({ probeIfNeeded: false, allowClaudeCli: false })
                : undefined
              if (needsLlm && !candidate && this.registry) {
                void this.registry.ensureProvidersProbedForAutoTitle().catch(() => undefined)
              }
              const compressed = await compressSessionMemory(snapshot, {
                focus: cleanFocus,
                candidate,
                minCharsForLlm: FORK_HOT_MIN_CHARS_FOR_LLM,
                minMessagesForLlm: FORK_HOT_MIN_MESSAGES_FOR_LLM,
                allowCliFallback: false,
                timeoutMs: FORK_HOT_LLM_TIMEOUT_MS,
              })
              return {
                memory: compressed.memory.trim(),
                source: compressed.source,
                modelLabel: compressed.modelLabel,
              }
            } catch {
              return {
                memory: buildStructuredFallbackMemory(snapshot, { focus: cleanFocus }).trim(),
                source: 'structured' as const,
              }
            }
          })()

    const createSessionPromise = this.createSession({
      engineId: targetEngineId,
      cwd: baseCwd,
      ...(resolvedWorkspaces.length > 0 ? { workspaces: resolvedWorkspaces } : {}),
      title: resolvedTitle,
      providerId: targetProviderId,
      modelId: targetModelId,
      reasoningEffort: targetEffort,
      mode: targetMode,
      forkedFrom,
      ...(source.meta.topicId ? { topicId: source.meta.topicId } : {}),
      ...(source.meta.topicId && source.meta.topicRole ? { topicRole: source.meta.topicRole } : {}),
      fixedSessionId: forkedSessionId,
      viewerRole: source.ownerRole,
      viewerSubject: source.ownerSubject,
      tokenKid: source.ownerTokenKid,
      deferPersistAndBroadcast: true,
      ...(opts?.allowedWorkspaceRoots !== undefined
        ? { allowedWorkspaceRoots: opts.allowedWorkspaceRoots }
        : {}),
    })

    const [compressedResult, forkedMeta] = await Promise.all([compressPromise, createSessionPromise])
    const resolvedMemory = compressedResult.memory
    const memorySource = compressedResult.source
    const modelLabel = compressedResult.modelLabel

    const createdManaged = this.sessions.get(forkedSessionId)
    if (createdManaged) {
      let memoryPrefix: string | undefined
      if (resolvedMemory) {
        const memoryEvent = buildForkMemoryTimelineEvent({
          sessionId: forkedSessionId,
          memory: resolvedMemory,
          origin: forkedFrom,
          targetEngineId,
          source: memorySource,
          modelLabel,
          sourceMessageCount: snapshot.sourceMessageCount,
          sourceCharCount: snapshot.sourceCharCount,
          touchedFiles: snapshot.touchedFiles,
          ts: now,
        })
        const existingEvents = createdManaged.events
        createdManaged.events = [
          memoryEvent,
          ...existingEvents.map((ev, idx) => ({ ...ev, seq: idx + 1 })),
        ]
        createdManaged.baseSeq = 0
        createdManaged.meta.lastSeq = createdManaged.events[createdManaged.events.length - 1]!.seq

        memoryPrefix = buildForkMemoryInjectionPrefix(resolvedMemory, {
          parentTitle: source.meta.title,
          parentEngineId: source.meta.engineId,
          focus: cleanFocus,
        })
        createdManaged.handoffPrefix = memoryPrefix
      }

      createdManaged.meta = this.decorateManagedMeta(createdManaged)
      if (memoryPrefix || this.shouldPersistManagedSession(targetEngineId, createdManaged.ownerRole ?? 'owner')) {
        const existingTask = this.tasks.get(forkedSessionId)
        const aliases = new Set(existingTask?.aliases ?? [])
        if (createdManaged.nativeId) aliases.add(`host:${targetEngineId}:${createdManaged.nativeId}`)
        const record: TaskRecord = {
          meta: createdManaged.meta,
          aliases: [...aliases],
          ...(memoryPrefix ? { pendingMemoryPrefix: memoryPrefix } : {}),
          ...this.buildTaskOwnershipFields(
            createdManaged.ownerRole,
            createdManaged.ownerSubject,
            createdManaged.ownerTokenKid,
          ),
        }
        this.tasks.set(forkedSessionId, record)
        createdManaged.meta = this.decorateManagedMeta(createdManaged)
        record.meta = createdManaged.meta
        this.history.save(record, createdManaged.events)
      }
      this.callbacks.onSessionUpdated(createdManaged.meta)
    }

    const cleanInitialPrompt = params.initialPrompt?.trim()
    if (cleanInitialPrompt) {
      await this.prompt(forkedSessionId, cleanInitialPrompt, {
        turnContext: opts?.turnContext,
        ...(opts?.allowedWorkspaceRoots !== undefined
          ? { allowedWorkspaceRoots: opts.allowedWorkspaceRoots }
          : {}),
      })
    }

    const finalMeta = this.sessions.get(forkedSessionId)?.meta ?? forkedMeta
    return {
      session: finalMeta,
      ...(resolvedMemory ? { memory: resolvedMemory } : {}),
      strategy: 'memory',
    }
  }

  renameSession(sessionId: string, title: string): SessionMeta {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
      ? this.hostInspector.getHostSession(sessionId)
      : hostAliasId
        ? this.hostInspector.getHostSession(hostAliasId)
        : undefined

    const savedRecord = this.tasks.get(sessionId)
    const saved = savedRecord?.meta
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    const baseMeta = hostEntry?.meta ?? (managed ? { ...managed.meta, title: managed.autoTitle } : saved)
    this.metaStore.rename(sessionId, title, {
      hostAliasId,
      filePath: hostEntry?.filePath,
      nativeId: hostEntry?.nativeId ?? managed?.nativeId,
      baseMeta,
    })

    if (managed) {
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      if (!title.trim()) {
        this.scheduleAutoTitleRefresh(sessionId)
      }
      return managed.meta
    }
    const updated = this.metaStore.applyToMeta(saved ?? hostEntry!.meta)
    if (savedRecord) {
      savedRecord.meta = updated
      this.history.save(savedRecord, [])
    }
    this.callbacks.onSessionUpdated(updated)
    if (!title.trim()) {
      this.scheduleAutoTitleRefresh(sessionId)
    }
    return updated
  }

  bindSessionToTopic(
    sessionId: string,
    topicId: string | undefined,
    role?: TopicRole,
    opts?: { clearRole?: boolean },
  ): SessionMeta {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry =
      sessionId.startsWith('host:') && !this.tasks.has(sessionId)
        ? this.hostInspector.getHostSession(sessionId)
        : hostAliasId
          ? this.hostInspector.getHostSession(hostAliasId)
          : undefined

    const savedRecord = this.tasks.get(sessionId)
    const saved = savedRecord?.meta
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    const cleanTopicId = topicId?.trim() || undefined
    const baseMeta = hostEntry?.meta ?? (managed ? { ...managed.meta, title: managed.autoTitle } : saved)
    let resolvedRole: TopicRole | undefined
    if (!cleanTopicId) {
      resolvedRole = undefined
      this.explicitlyClearedTopicRoleIds.delete(sessionId)
    } else if (opts?.clearRole) {
      resolvedRole = undefined
      this.explicitlyClearedTopicRoleIds.add(sessionId)
    } else if (role) {
      resolvedRole = role
      this.explicitlyClearedTopicRoleIds.delete(sessionId)
    } else {
      const firstUserEvent = managed?.events.find(e => e.type === 'message.user')
      const firstUserText = firstUserEvent?.type === 'message.user' ? firstUserEvent.text : undefined
      resolvedRole = inferTopicRoleFromText(baseMeta?.customTitle || baseMeta?.title, firstUserText)
    }

    this.metaStore.setTopic(sessionId, cleanTopicId, resolvedRole, {
      hostAliasId,
      filePath: hostEntry?.filePath,
      nativeId: hostEntry?.nativeId ?? managed?.nativeId,
      baseMeta,
    })

    if (savedRecord?.pendingTopic && savedRecord.pendingTopic.snapshot.topicId !== cleanTopicId) {
      delete savedRecord.pendingTopic
      this.history.save(savedRecord, [])
    }
    if (managed) {
      if (cleanTopicId) {
        managed.meta.topicId = cleanTopicId
        if (resolvedRole) {
          managed.meta.topicRole = resolvedRole
        } else {
          delete managed.meta.topicRole
        }
      } else {
        delete managed.meta.topicId
        delete managed.meta.topicRole
      }
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }

    const updated = this.metaStore.applyToMeta(saved ?? hostEntry!.meta)
    if (savedRecord) {
      savedRecord.meta = updated
      this.history.save(savedRecord, [])
    }
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  topicSnapshot(sessionId: string, topicId: string): TopicContextSnapshot | undefined {
    const snapshot = this.metaStore.get(sessionId)?.topicSnapshot
    return snapshot?.topicId === topicId ? snapshot : undefined
  }

  unbindSessionsFromTopic(topicId: string): void {
    const clean = topicId.trim()
    if (!clean) return
    const affectedIds = new Set(this.metaStore.clearTopicReferences(clean))
    for (const [id, managed] of this.sessions.entries()) {
      if (managed.meta.topicId === clean || affectedIds.has(id)) {
        const task = this.tasks.get(id)
        if (task?.pendingTopic?.snapshot.topicId === clean) delete task.pendingTopic
        delete managed.meta.topicId
        delete managed.meta.topicRole
        managed.meta = this.decorateManagedMeta(managed)
        this.syncPersistedTaskMeta(managed)
        this.callbacks.onSessionUpdated(managed.meta)
        affectedIds.delete(id)
      }
    }
    for (const [id, saved] of this.tasks.entries()) {
      if (saved.meta.topicId === clean || affectedIds.has(id)) {
        const nextMeta: SessionMeta = { ...saved.meta }
        delete saved.pendingTopic
        delete nextMeta.topicId
        delete nextMeta.topicRole
        saved.meta = this.metaStore.applyToMeta(nextMeta)
        this.history.save(saved, [])
        this.callbacks.onSessionUpdated(saved.meta)
        affectedIds.delete(id)
      }
    }
    for (const id of affectedIds) {
      if (!id.startsWith('host:')) continue
      const hostEntry = this.hostInspector.getHostSession(id)
      if (!hostEntry) continue
      const updated = this.metaStore.applyToMeta(hostEntry.meta)
      this.callbacks.onSessionUpdated(updated)
    }
  }

  getSessionContextForTopic(sessionId: string): {
    meta: SessionMeta
    events: AgentEvent[]
    artifacts: ArtifactInfo[]
  } {
    const source = this.loadSessionSourceForFork(sessionId)
    let artifacts: ArtifactInfo[] = []
    try {
      artifacts = this.listArtifacts(sessionId)
    } catch {
      artifacts = []
    }
    return {
      meta: source.meta,
      events: source.events,
      artifacts,
    }
  }

  setSessionWorkspace(sessionId: string, cwd: string): SessionMeta {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry =
      sessionId.startsWith('host:') && !this.tasks.has(sessionId)
        ? this.hostInspector.getHostSession(sessionId)
        : hostAliasId
          ? this.hostInspector.getHostSession(hostAliasId)
          : undefined

    const savedRecord = this.tasks.get(sessionId)
    const saved = savedRecord?.meta
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    const activeWorktree = managed?.meta.worktree ?? saved?.worktree ?? hostEntry?.meta.worktree
    if (activeWorktree) {
      throw new HubRpcError(ErrorCode.Conflict, '独立分支工作区会话已绑定 Worktree，暂不支持更改项目目录。')
    }

    if (managed && managed.originalCwd === undefined) {
      managed.originalCwd = managed.meta.cwd
      managed.originalWorkspaces = managed.meta.workspaces ? [...managed.meta.workspaces] : undefined
    }

    const baseMeta =
      hostEntry?.meta ??
      (managed
        ? {
            ...managed.meta,
            title: managed.autoTitle,
            cwd: managed.originalCwd ?? managed.meta.cwd,
            ...(managed.originalWorkspaces !== undefined ? { workspaces: managed.originalWorkspaces } : {}),
          }
        : saved)

    const cleanCwd = cwd.trim()
    this.metaStore.setCustomCwd(sessionId, cleanCwd || undefined, {
      hostAliasId,
      filePath: hostEntry?.filePath,
      nativeId: hostEntry?.nativeId ?? managed?.nativeId,
      baseMeta,
    })

    if (managed) {
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }
    const updated = this.metaStore.applyToMeta(saved ?? hostEntry!.meta)
    if (savedRecord) {
      savedRecord.meta = updated
      this.history.save(savedRecord, [])
    }
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  private resolveTitleTarget(sessionId: string): {
    managed?: ManagedSession
    savedRecord?: TaskRecord
    hostAliasId?: string
    hostEntry?: ReturnType<HostTaskInspector['getHostSession']>
    meta: SessionMeta
    events: AgentEvent[]
  } | null {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
      ? this.hostInspector.getHostSession(sessionId)
      : hostAliasId
        ? this.hostInspector.getHostSession(hostAliasId)
        : undefined

    if (managed) {
      return {
        managed,
        hostAliasId,
        hostEntry,
        meta: this.decorateManagedMeta(managed),
        events: this.tasks.has(sessionId) ? this.history.events(sessionId) : managed.events,
      }
    }
    const savedRecord = this.tasks.get(sessionId)
    if (savedRecord) {
      return {
        savedRecord,
        meta: this.metaStore.applyToMeta(savedRecord.meta),
        events: this.history.events(sessionId),
      }
    }
    if (hostEntry) {
      const loaded = this.hostInspector.readHostSessionEvents(sessionId)
      return {
        hostAliasId,
        hostEntry,
        meta: this.metaStore.applyToMeta(loaded?.session ?? hostEntry.meta),
        events: loaded?.events ?? [],
      }
    }
    return null
  }

  private persistAndBroadcastAutoTitle(
    sessionId: string,
    nextTitle: string,
    source: 'llm' | 'heuristic',
    signalCount: number,
    clearCustomTitle = false,
  ): SessionMeta | undefined {
    const managed = this.sessions.get(sessionId)
    const savedRecord = this.tasks.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
      ? this.hostInspector.getHostSession(sessionId)
      : hostAliasId
        ? this.hostInspector.getHostSession(hostAliasId)
        : undefined
    if (!managed && !savedRecord && !hostEntry) return undefined

    const existing = this.metaStore.get(sessionId)
    if (!clearCustomTitle && existing?.customTitle) {
      return managed
        ? this.decorateManagedMeta(managed)
        : this.metaStore.applyToMeta(savedRecord?.meta ?? hostEntry!.meta)
    }
    const prevEffectiveTitle = managed
      ? this.decorateManagedMeta(managed).title
      : this.metaStore.applyToMeta(savedRecord?.meta ?? hostEntry!.meta).title

    const baseMeta =
      hostEntry?.meta ??
      (managed ? { ...managed.meta, title: managed.autoTitle } : savedRecord?.meta)
    this.metaStore.setAutoTitle(
      sessionId,
      nextTitle,
      { source, signalCount, clearCustomTitle },
      {
        hostAliasId,
        filePath: hostEntry?.filePath,
        nativeId: hostEntry?.nativeId ?? managed?.nativeId,
        baseMeta,
      },
    )

    // Conservatively backfill topicRole once a Topic-bound session gets its real title,
    // unless the user explicitly cleared or chose a role already.
    const currentTopicId = managed?.meta.topicId ?? existing?.topicId ?? savedRecord?.meta.topicId
    const currentTopicRole = managed?.meta.topicRole ?? existing?.topicRole ?? savedRecord?.meta.topicRole
    if (currentTopicId && !currentTopicRole && !this.explicitlyClearedTopicRoleIds.has(sessionId)) {
      const inferredRole = inferTopicRoleFromText(nextTitle)
      if (inferredRole) {
        this.metaStore.setTopic(sessionId, currentTopicId, inferredRole, {
          hostAliasId,
          filePath: hostEntry?.filePath,
          nativeId: hostEntry?.nativeId ?? managed?.nativeId,
          baseMeta,
        })
        if (managed) {
          managed.meta.topicRole = inferredRole
        }
      }
    }

    if (managed) {
      managed.autoTitle = nextTitle
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      if (managed.meta.title !== prevEffectiveTitle || clearCustomTitle) {
        this.callbacks.onSessionUpdated(managed.meta)
      }
      return managed.meta
    }
    const updated = this.metaStore.applyToMeta(savedRecord?.meta ?? hostEntry!.meta)
    if (savedRecord) {
      savedRecord.meta = updated
      this.history.save(savedRecord, [])
    }
    if (updated.title !== prevEffectiveTitle || clearCustomTitle) {
      this.callbacks.onSessionUpdated(updated)
    }
    return updated
  }

  private resolveCachedTitleModelCandidate(opts?: {
    allowClaudeCli?: boolean
  }): ResolvedTitleModelCandidate | undefined {
    const fromRegistry = this.registry?.resolveAutoTitleCandidate()
    if (fromRegistry) return fromRegistry
    const allowClaudeCli = opts?.allowClaudeCli !== false
    return resolveHostAutoTitleFallbackCandidate({
      homeDir: this.hostInspector.getHomeDir(),
      allowProcessEnv: !process.env.VITEST,
      allowClaudeCli:
        allowClaudeCli &&
        !process.env.VITEST &&
        this.adapters.has('claude') &&
        Date.now() >= this.claudeCliTitleBackoffUntil,
      claudeCliEnv: this.registry?.resolveSessionEnv('claude'),
    })
  }

  private async resolveTitleModelCandidate(opts?: {
    probeIfNeeded?: boolean
    allowClaudeCli?: boolean
  }): Promise<ResolvedTitleModelCandidate | undefined> {
    const existing = this.registry?.resolveAutoTitleCandidate()
    if (existing) return existing
    if (opts?.probeIfNeeded && this.registry) {
      await this.registry.ensureProvidersProbedForAutoTitle()
    }
    return this.resolveCachedTitleModelCandidate({ allowClaudeCli: opts?.allowClaudeCli })
  }

  async regenerateSessionTitle(sessionId: string): Promise<SessionMeta> {
    const target = this.resolveTitleTarget(sessionId)
    if (!target) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }
    const homeDir = this.hostInspector.getHomeDir()
    const signals = extractSessionTitleSignals(target.meta, target.events, homeDir)
    const heuristic = generateHeuristicSessionTitle(target.meta, target.events, homeDir)
    const llmCandidate = await this.resolveTitleModelCandidate({ probeIfNeeded: true })

    let finalTitle = heuristic?.title
    let finalSource: 'llm' | 'heuristic' = 'heuristic'

    if (llmCandidate && signals.signalCount > 0) {
      const ctl = new AbortController()
      this.titleAbortControllers.add(ctl)
      try {
        const llmTitle = await generateLlmSessionTitle(llmCandidate, signals, {
          currentAutoTitle: target.meta.autoTitle,
          signal: ctl.signal,
        })
        if (llmTitle) {
          finalTitle = llmTitle
          finalSource = 'llm'
        } else if (llmCandidate.kind === 'claude-cli') {
          this.claudeCliTitleBackoffUntil = Date.now() + 5 * 60_000
        }
      } finally {
        this.titleAbortControllers.delete(ctl)
      }
    }

    if (!finalTitle) {
      // Clear customTitle if present so user sees the natural title even for empty sessions
      if (target.meta.customTitle) {
        return this.renameSession(sessionId, '')
      }
      return target.meta
    }

    return (
      this.persistAndBroadcastAutoTitle(
        sessionId,
        finalTitle,
        finalSource,
        signals.signalCount,
        true,
      ) ?? target.meta
    )
  }

  scheduleAutoTitleRefresh(sessionId: string): void {
    if (this.closedAll || !sessionId) return
    if (this.titleRefreshInFlight.has(sessionId)) return

    const rec = this.metaStore.get(sessionId)
    if (rec?.customTitle) return

    const target = this.resolveTitleTarget(sessionId)
    if (!target || target.meta.customTitle) return

    const isHostSession = sessionId.startsWith('host:')
    const hasNativeTitle =
      target.hostEntry?.nativeTitleKind === 'custom' || target.hostEntry?.nativeTitleKind === 'ai'
    const activeAuto = hasCurrentAutoTitle(rec) ? rec : undefined

    const homeDir = this.hostInspector.getHomeDir()
    const signals = extractSessionTitleSignals(target.meta, target.events, homeDir)
    const llmCandidate = this.resolveCachedTitleModelCandidate()
    if (!llmCandidate && this.registry && signals.signalCount > 0 && !hasNativeTitle) {
      void this.registry
        .ensureProvidersProbedForAutoTitle()
        .then(() => {
          if (!this.closedAll && this.resolveCachedTitleModelCandidate()) {
            this.scheduleAutoTitleRefresh(sessionId)
          }
        })
        .catch(() => undefined)
    }

    const decision = shouldAttemptAutoTitleRefresh({
      hasCustomTitle: Boolean(rec?.customTitle),
      hasNativeTitle,
      isHostSession,
      existingAutoTitle: activeAuto?.autoTitle,
      existingSource: activeAuto?.autoTitleSource,
      existingSignalCount: activeAuto?.autoTitleSignalCount,
      lastUpdatedAt: activeAuto?.autoTitleUpdatedAt,
      currentSignalCount: signals.signalCount,
      hasLlmCandidate: Boolean(llmCandidate),
    })

    if (!decision.shouldRunHeuristic && !decision.shouldRunLlm) return

    if (decision.shouldRunHeuristic) {
      const heuristic = generateHeuristicSessionTitle(target.meta, target.events, homeDir)
      if (heuristic && heuristic.title !== activeAuto?.autoTitle) {
        this.persistAndBroadcastAutoTitle(
          sessionId,
          heuristic.title,
          'heuristic',
          heuristic.signals.signalCount,
          false,
        )
      }
    }

    if (!decision.shouldRunLlm || !llmCandidate) return

    if (this.titleActiveLlmCount >= 2) {
      if (!this.titlePendingQueue.includes(sessionId) && this.titlePendingQueue.length < 24) {
        this.titlePendingQueue.push(sessionId)
      }
      return
    }

    this.titleRefreshInFlight.add(sessionId)
    this.titleActiveLlmCount++
    const ctl = new AbortController()
    this.titleAbortControllers.add(ctl)

    const currentValidAuto = hasCurrentAutoTitle(this.metaStore.get(sessionId))
      ? this.metaStore.get(sessionId)?.autoTitle
      : undefined
    void generateLlmSessionTitle(llmCandidate, signals, {
      currentAutoTitle: currentValidAuto,
      signal: ctl.signal,
    })
      .then(llmTitle => {
        if (this.closedAll) return
        if (!llmTitle) {
          if (llmCandidate.kind === 'claude-cli') {
            this.claudeCliTitleBackoffUntil = Date.now() + 5 * 60_000
          }
          return
        }
        if (this.metaStore.get(sessionId)?.customTitle) return
        this.persistAndBroadcastAutoTitle(sessionId, llmTitle, 'llm', signals.signalCount, false)
      })
      .catch(() => undefined)
      .finally(() => {
        this.titleAbortControllers.delete(ctl)
        this.titleRefreshInFlight.delete(sessionId)
        this.titleActiveLlmCount = Math.max(0, this.titleActiveLlmCount - 1)
        if (!this.closedAll && this.titlePendingQueue.length > 0) {
          const nextId = this.titlePendingQueue.shift()
          if (nextId) this.scheduleAutoTitleRefresh(nextId)
        }
      })
  }

  private scheduleHostAutoTitleBackfill(): void {
    if (this.closedAll || this.titleBackfillTimer) return
    this.titleBackfillTimer = setTimeout(() => {
      this.titleBackfillTimer = null
      if (this.closedAll) return
      void (async () => {
        const candidate = await this.resolveTitleModelCandidate({ probeIfNeeded: true })
        if (this.closedAll || !candidate) return
        const recentHost = this.hostInspector
          .discoverHostSessions()
          .filter(s => !s.archived && !this.isSupersededByHubSession(s.id))
          .slice(0, 12)
        for (const s of recentHost) {
          if (this.closedAll) break
          const rec = this.metaStore.get(s.id)
          if (rec?.customTitle) continue
          if (hasCurrentAutoTitle(rec) && rec?.autoTitleSource === 'llm') continue
          const hostEntry = this.hostInspector.getHostSession(s.id)
          if (hostEntry?.nativeTitleKind === 'custom' || hostEntry?.nativeTitleKind === 'ai') {
            continue
          }
          this.scheduleAutoTitleRefresh(s.id)
        }
      })().catch(() => undefined)
    }, 3_500)
    this.titleBackfillTimer.unref?.()
  }

  archiveSession(sessionId: string, archived: boolean): SessionMeta {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const hostEntry = sessionId.startsWith('host:') && !this.tasks.has(sessionId)
      ? this.hostInspector.getHostSession(sessionId)
      : hostAliasId
        ? this.hostInspector.getHostSession(hostAliasId)
        : undefined

    const savedRecord = this.tasks.get(sessionId)
    const saved = savedRecord?.meta
    if (!managed && !hostEntry && !saved) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }

    const baseMeta = hostEntry?.meta ?? (managed ? { ...managed.meta, title: managed.autoTitle } : saved)
    this.metaStore.setArchived(sessionId, archived, {
      hostAliasId,
      filePath: hostEntry?.filePath,
      nativeId: hostEntry?.nativeId ?? managed?.nativeId,
      baseMeta,
    })

    const existingWorktree =
      managed?.meta.worktree ??
      this.metaStore.get(sessionId)?.worktree ??
      (hostAliasId ? this.metaStore.get(hostAliasId)?.worktree : undefined)
    if (archived && existingWorktree && !existingWorktree.cleanedUp) {
      const cleanup = cleanupSessionWorktree(existingWorktree)
      if (cleanup.cleanedUp) {
        const updatedWt: SessionWorktreeInfo = { ...existingWorktree, cleanedUp: true }
        if (managed) {
          managed.meta.worktree = updatedWt
        }
        this.metaStore.setWorktree(sessionId, updatedWt, {
          hostAliasId,
          filePath: hostEntry?.filePath,
          nativeId: hostEntry?.nativeId ?? managed?.nativeId,
          baseMeta,
        })
      }
    }

    this.sweepArchivedAttachments()

    if (managed) {
      managed.meta = this.decorateManagedMeta(managed)
      this.syncPersistedTaskMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
      return managed.meta
    }
    const updated = this.metaStore.applyToMeta(saved ?? hostEntry!.meta)
    if (savedRecord) {
      savedRecord.meta = updated
      this.history.save(savedRecord, [])
    }
    this.callbacks.onSessionUpdated(updated)
    return updated
  }

  async closeSession(sessionId: string): Promise<void> {
    this.openingEngine.get(sessionId)?.abort()
    if (!this.sessions.has(sessionId) && this.tasks.has(sessionId)) {
      const saved = this.tasks.get(sessionId)!
      this.history.forget(sessionId)
      this.tasks.delete(sessionId)
      const savedAliases = saved.aliases.filter(a => a !== sessionId)
      this.metaStore.forget(sessionId, ...savedAliases)
      this.callbacks.onSessionUpdated({ ...saved.meta, state: 'closed', updatedAt: Date.now() })
      removeSessionAttachments(sessionId, savedAliases[0])
      for (const extraAlias of savedAliases.slice(1)) {
        removeSessionAttachments(extraAlias)
      }
      return
    }
    const managed = this.requireSession(sessionId)
    const saved = this.tasks.get(sessionId)
    this.history.forget(sessionId)
    this.tasks.delete(sessionId)
    managed.closed = true
    managed.queuedTurns = []
    this.syncManagedQueuedMeta(managed)
    await managed.handle.close()
    managed.meta.state = 'closed'
    managed.meta.updatedAt = Date.now()
    this.callbacks.onSessionUpdated(managed.meta)
    this.sessions.delete(sessionId)
    const aliasId =
      managed.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const extraAliases = (saved?.aliases ?? []).filter(a => a !== sessionId && a !== aliasId)
    if (!sessionId.startsWith('host:')) {
      this.metaStore.forget(sessionId, aliasId, ...extraAliases)
    }
    removeSessionAttachments(sessionId, aliasId)
    for (const extraAlias of extraAliases) {
      removeSessionAttachments(extraAlias)
    }
  }

  private resolveHostMaterializeCwd(hostMeta: SessionMeta, customAllowedRoots?: string[]): string {
    const allowedRoots =
      customAllowedRoots !== undefined
        ? [...new Set(customAllowedRoots)]
        : [...new Set([...this.getWorkspaceRoots(), getManagedWorktreesRoot()])]
    const fallbackRoots = customAllowedRoots !== undefined ? allowedRoots : this.getWorkspaceRoots()
    const candidates = [hostMeta.cwd, ...(hostMeta.workspaces ?? [])].filter(
      (p): p is string => typeof p === 'string' && p.trim().length > 0,
    )

    let primaryError: unknown
    for (let i = 0; i < candidates.length; i++) {
      try {
        return resolveAllowedWorkspacePath(candidates[i]!, allowedRoots)
      } catch (err) {
        if (i === 0) primaryError = err
      }
    }

    const rawCwd = hostMeta.cwd?.trim() ?? ''
    const homeDir = this.hostInspector.getHomeDir()
    const homeAliases = new Set<string>([homeDir])
    try {
      homeAliases.add(fs.realpathSync(homeDir))
    } catch {
      // ignore
    }

    let existsAsDir = false
    let realCwd = rawCwd
    if (rawCwd) {
      try {
        existsAsDir = fs.statSync(rawCwd).isDirectory()
        if (existsAsDir) realCwd = fs.realpathSync(rawCwd)
      } catch {
        existsAsDir = false
      }
    }

    if (existsAsDir && isSensitivePath(realCwd)) {
      throw primaryError instanceof Error
        ? primaryError
        : new HubRpcError(ErrorCode.PathNotAllowed, 'Access to credential / secret files is blocked.')
    }

    const isHomeAlias = (p: string): boolean => {
      if (homeAliases.has(p)) return true
      try {
        return homeAliases.has(fs.realpathSync(p))
      } catch {
        return false
      }
    }

    const hasOnlyHomeWorkspaces = (hostMeta.workspaces ?? []).every(w => !w.trim() || isHomeAlias(w))
    const isGenericFallbackCwd =
      !rawCwd ||
      !existsAsDir ||
      isFilesystemRoot(realCwd) ||
      (homeAliases.has(realCwd) && hasOnlyHomeWorkspaces)

    if (isGenericFallbackCwd) {
      for (const root of fallbackRoots) {
        try {
          return resolveAllowedWorkspacePath(root, allowedRoots)
        } catch {
          // try next configured workspace root
        }
      }
    }

    const displayPath = realCwd || rawCwd || '/'
    throw new HubRpcError(
      ErrorCode.PathNotAllowed,
      `会话目录 "${displayPath}" 不在主机允许的工作区目录内，无法直接发送消息；请在主机终端执行：lework config workspace add "${displayPath}" 并重启 Hub 后重试。`,
    )
  }

  private resolveSessionWorkspaceCwd(sessionId: string): string {
    const allowedRoots = [...new Set([...this.getWorkspaceRoots(), getManagedWorktreesRoot()])]
    const task = this.sessions.get(sessionId)?.meta ?? this.tasks.get(sessionId)?.meta
    if (task) return resolveAllowedWorkspacePath(task.cwd, allowedRoots)
    if (sessionId.startsWith('host:')) {
      const hostEntry = this.hostInspector.getHostSession(sessionId)
      if (hostEntry?.meta.cwd) {
        return resolveAllowedWorkspacePath(hostEntry.meta.cwd, allowedRoots)
      }
    }
    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  async prepareSessionTerminalContext(
    sessionId: string,
    opts: { releaseIdleHandle: boolean },
  ): Promise<PreparedSessionTerminalContext> {
    if (opts.releaseIdleHandle) this.assertThreadWritable(sessionId)
    const allowedRoots = [...new Set([...this.getWorkspaceRoots(), getManagedWorktreesRoot()])]
    const managed = this.sessions.get(sessionId)

    // Resurrect missing worktree checkout if needed before opening terminal in its cwd
    const persistedWt = managed?.meta.worktree ?? this.metaStore.get(sessionId)?.worktree
    if (
      persistedWt &&
      (persistedWt.cleanedUp || !fs.existsSync(path.join(persistedWt.worktreePath, '.git')))
    ) {
      const restored = restoreSessionWorktreeIfNeeded(persistedWt, managed?.meta.cwd)
      const aliasId =
        managed?.nativeId && !sessionId.startsWith('host:')
          ? `host:${managed.meta.engineId}:${managed.nativeId}`
          : undefined
      this.metaStore.setWorktree(sessionId, restored.worktree, {
        hostAliasId: aliasId,
        nativeId: managed?.nativeId,
        baseMeta: managed ? { ...managed.meta, title: managed.autoTitle } : undefined,
      })
      if (managed) {
        managed.meta.cwd = restored.sessionCwd
        managed.meta.worktree = restored.worktree
      }
    }

    if (managed) {
      const decorated = this.decorateManagedMeta(managed)
      const cwd = resolveAllowedWorkspacePath(
        decorated.worktree?.worktreePath ?? decorated.cwd,
        allowedRoots,
      )
      const isBusy =
        managed.meta.state === 'running' ||
        managed.meta.state === 'waiting_permission' ||
        managed.queuedTurns.length > 0 || hasWorkingSubagents(managed)
      const hostAliasId = managed.nativeId
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : sessionId.startsWith('host:') ? sessionId : undefined
      const liveTmux = hostAliasId
        ? await this.hostInspector.resolveLiveSessionTmuxTarget(hostAliasId).catch(() => null)
        : null

      if (opts.releaseIdleHandle && !isBusy) {
        if (sessionId.startsWith('host:')) {
          managed.closed = true
          this.sessions.delete(sessionId)
          await managed.handle?.close().catch(() => undefined)
          this.hostInspector.retainWatch(hostAliasId ?? sessionId)
        } else {
          await managed.handle?.close().catch(() => undefined)
          if (hostAliasId) {
            this.hostInspector.retainWatch(hostAliasId)
          }
        }
      }

      return {
        sessionId,
        hostAliasId,
        engineId: decorated.engineId,
        nativeId: managed.nativeId,
        title: decorated.title,
        cwd,
        isBusy,
        providerId: decorated.providerId ?? managed.providerId,
        extraEnv: managed.extraEnv,
        liveTmux,
      }
    }

    // A logical task can retain its original host:* ID across native session changes.
    const saved = this.tasks.get(sessionId)
    const nativeId = saved && this.getSessionNativeId(sessionId)
    const hostAliasId = saved
      ? (nativeId ? `host:${saved.meta.engineId}:${nativeId}` : undefined)
      : (sessionId.startsWith('host:') ? sessionId : undefined)
    if (hostAliasId) {
      const hostLoaded = this.hostInspector.readHostSessionEvents(hostAliasId)
      const hostEntry = this.hostInspector.getHostSession(hostAliasId)
      if (!saved && !hostEntry && !hostLoaded) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      const baseMeta = this.metaStore.applyToMeta(saved?.meta ?? hostLoaded?.session ?? hostEntry!.meta)
      const cwd = this.resolveHostMaterializeCwd(baseMeta)
      const liveTmux = await this.hostInspector.resolveLiveSessionTmuxTarget(hostAliasId).catch(() => null)
      const state = hostLoaded?.session.state ?? hostEntry?.meta.state ?? baseMeta.state
      const isBusy = !liveTmux && (state === 'running' || state === 'waiting_permission')

      let extraEnv: NodeJS.ProcessEnv | undefined
      if (this.registry && (baseMeta.providerId || baseMeta.model)) {
        try {
          extraEnv = this.registry.resolveSessionEnv(
            baseMeta.engineId,
            baseMeta.providerId,
            baseMeta.model,
          )
        } catch {
          extraEnv = undefined
        }
      }

      if (opts.releaseIdleHandle) {
        const pendingClose = this.pendingCloses.get(sessionId)
        if (pendingClose) {
          await pendingClose.catch(() => undefined)
        }
        this.hostInspector.retainWatch(hostAliasId)
      }

      return {
        sessionId,
        hostAliasId,
        engineId: baseMeta.engineId,
        nativeId: nativeId ?? hostEntry?.nativeId,
        title: baseMeta.title,
        cwd,
        isBusy,
        providerId: baseMeta.providerId,
        extraEnv,
        liveTmux,
      }
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  listCheckpoints(sessionId: string): CheckpointInfo[] {
    let cwd: string
    try {
      cwd = this.resolveSessionWorkspaceCwd(sessionId)
    } catch (err) {
      if (
        sessionId.startsWith('host:') &&
        !this.sessions.has(sessionId) &&
        err instanceof HubRpcError &&
        err.code === ErrorCode.PathNotAllowed
      ) {
        return []
      }
      throw err
    }
    return this.checkpoints.list(sessionId, cwd)
  }

  createCheckpoint(sessionId: string, label?: string): CheckpointInfo {
    const cwd = this.resolveSessionWorkspaceCwd(sessionId)
    return this.checkpoints.create(sessionId, cwd, label)
  }

  restoreCheckpoint(sessionId: string, checkpointId: string): void {
    const cwd = this.resolveSessionWorkspaceCwd(sessionId)
    this.checkpoints.restore(sessionId, cwd, checkpointId)
  }

  applySessionWorktree(
    sessionId: string,
    mode: GitApplyWorktreeMode = 'merge',
  ): GitApplyWorktreeResult {
    const managed = this.sessions.get(sessionId)
    const hostAliasId =
      managed?.nativeId && !sessionId.startsWith('host:')
        ? `host:${managed.meta.engineId}:${managed.nativeId}`
        : undefined
    const worktree =
      managed?.meta.worktree ??
      this.metaStore.get(sessionId)?.worktree ??
      (hostAliasId ? this.metaStore.get(hostAliasId)?.worktree : undefined)
    if (!worktree) {
      throw new HubRpcError(ErrorCode.InvalidParams, '当前会话未使用独立分支工作区，无法执行合并')
    }
    return applySessionWorktreeToBase(worktree, this.getWorkspaceRoots(), mode)
  }

  private resolvePluginArtifactDir(
    engineId: string,
    sessionId: string,
    nativeId?: string,
  ): string | undefined {
    const adapter = this.adapters.get(engineId)
    if (!adapter?.resolveArtifactDir) return undefined
    try {
      const raw = adapter.resolveArtifactDir({ sessionId, nativeId })
      const trimmed = typeof raw === 'string' ? raw.trim() : ''
      if (!trimmed || !path.isAbsolute(trimmed) || trimmed.includes('\0')) return undefined
      const real = fs.realpathSync(trimmed)
      if (!fs.statSync(real).isDirectory()) return undefined
      assertNotSensitive(real)
      return real
    } catch {
      return undefined
    }
  }

  private buildArtifactContext(sessionId: string): ArtifactSessionContext {
    const dataDirOpt = this.browserDataDir ? { dataDir: this.browserDataDir } : {}
    const allowHostFiles = this.resolveSessionOwnerRole(sessionId) === 'owner'
    const managed = this.sessions.get(sessionId)
    const saved = this.tasks.get(sessionId)
    if (saved) {
      const nativeId = managed?.nativeId ?? this.getSessionNativeId(sessionId)
      const pluginArtifactDir = this.resolvePluginArtifactDir(saved.meta.engineId, sessionId, nativeId)
      return {
        sessionId,
        engineId: saved.meta.engineId,
        nativeId,
        homeDir: this.hostInspector.getHomeDir(),
        ...dataDirOpt,
        allowHostFiles,
        ...(pluginArtifactDir ? { pluginArtifactDir } : {}),
        events: this.history.events(sessionId),
      }
    }
    if (managed) {
      const nativeId =
        managed.nativeId ??
        (sessionId.startsWith('host:') ? sessionId.split(':').slice(2).join(':') : undefined)
      const pluginArtifactDir = this.resolvePluginArtifactDir(managed.meta.engineId, sessionId, nativeId)
      return {
        sessionId,
        engineId: managed.meta.engineId,
        nativeId,
        homeDir: this.hostInspector.getHomeDir(),
        ...dataDirOpt,
        allowHostFiles,
        ...(pluginArtifactDir ? { pluginArtifactDir } : {}),
        events: managed.events,
      }
    }
    if (sessionId.startsWith('host:')) {
      const hostEntry = this.hostInspector.getHostSession(sessionId)
      if (!hostEntry) {
        throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
      }
      const loaded = this.hostInspector.readHostSessionEvents(sessionId)
      return {
        sessionId,
        engineId: hostEntry.meta.engineId,
        nativeId: hostEntry.nativeId,
        homeDir: this.hostInspector.getHomeDir(),
        ...dataDirOpt,
        events: loaded?.events ?? [],
      }
    }
    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  listArtifacts(sessionId: string): ArtifactInfo[] {
    const ctx = this.buildArtifactContext(sessionId)
    return listSessionArtifacts(ctx)
  }

  readArtifact(sessionId: string, artifactId: string): ArtifactContentResult {
    const ctx = this.buildArtifactContext(sessionId)
    return readSessionArtifact(ctx, artifactId)
  }

  private collectSearchableSources(): SearchableSessionSource[] {
    const out: SearchableSessionSource[] = []
    for (const managed of this.sessions.values()) {
      const meta = this.decorateManagedMeta(managed)
      out.push({
        meta,
        fileMtimeMs: meta.updatedAt,
        fileSize: managed.events.length,
        loadEvents: () => this.tasks.has(meta.id) ? this.history.events(meta.id) : managed.events,
      })
    }
    for (const { meta } of this.tasks.values()) {
      if (!this.sessions.has(meta.id)) out.push({ meta: this.metaStore.applyToMeta(meta), fileMtimeMs: meta.updatedAt,
        fileSize: meta.lastSeq + 1, loadEvents: () => this.history.events(meta.id) })
    }
    const hostSessions = this.hostInspector
      .discoverHostSessions()
      .filter(s => !this.isSupersededByHubSession(s.id))
    for (const hostMeta of hostSessions) {
      const entry = this.hostInspector.getHostSession(hostMeta.id)
      let fileMtimeMs = hostMeta.updatedAt
      let fileSize = 0
      if (entry?.filePath) {
        try {
          const st = fs.statSync(entry.filePath)
          fileMtimeMs = st.mtimeMs
          fileSize = st.size
        } catch {
          // ignore disappeared file
        }
      }
      const decorated = this.metaStore.applyToMeta(hostMeta)
      out.push({
        meta: decorated,
        filePath: entry?.filePath,
        fileMtimeMs,
        fileSize,
        loadEvents: () => this.hostInspector.readHostSessionEvents(hostMeta.id)?.events ?? [],
      })
    }
    return out
  }

  searchSessions(params: SessionSearchParams, viewerInput: ViewerIdentity | ViewerRole = 'owner'): SessionSearchResult {
    const viewer = normalizeViewerIdentity(viewerInput)
    const allSources = this.collectSearchableSources()
    const sources = allSources.filter(s => this.canViewerAccessSession(s.meta.id, viewer))
    return this.searchIndex.search(params, sources)
  }

  subscribeSnapshot(
    sessionId: string,
    afterSeq: number,
    opts?: { beforeSeq?: number; aroundSeq?: number; limit?: number },
  ): {
    session: SessionMeta
    events: AgentEvent[]
    truncated: boolean
    earliestSeq: number
    hasMoreBefore: boolean
    hasMoreAfter: boolean
    latestPlan?: PlanEntry[]
  } {
    if (sessionId.startsWith('live:claude-subagent:')) {
      const child = this.liveSubagentParent(sessionId)?.handle.liveSubagents?.snapshot(sessionId)
      if (!child) throw new HubRpcError(ErrorCode.NotFound, '实时子任务连接已结束，请从主会话查看历史记录。')
      return sliceSessionWindow(child.session, child.events, afterSeq, child.events[0]?.seq ?? 0, opts)
    }
    let managed = this.sessions.get(sessionId)
    const task = this.tasks.get(sessionId)
    if (task) {
      const events = this.history.events(sessionId)
      const meta = managed
        ? this.decorateManagedMeta(managed)
        : { ...this.decorateRestoredMeta(task), lastSeq: events.at(-1)?.seq ?? -1 }
      return sliceSessionWindow(meta, events, afterSeq, events[0]?.seq ?? 0, opts)
    }
    if (managed && sessionId.startsWith('host:')) {
      const hostProbe = this.hostInspector.readHostSessionEvents(sessionId)
      if (hostProbe) {
        this.releaseIdleHostWrapperIfDiskAdvanced(
          sessionId,
          hostProbe.session.lastSeq,
          hostProbe.session.state,
        )
        managed = this.sessions.get(sessionId)
      }
    }
    if (managed) {
      managed.meta = this.decorateManagedMeta(managed)
      return sliceSessionWindow(managed.meta, managed.events, afterSeq, managed.baseSeq, opts)
    }

    if (sessionId.startsWith('host:')) {
      const hostData = this.hostInspector.readHostSessionEvents(sessionId)
      if (hostData) {
        const baseSeq = hostData.events[0]?.seq ?? 0
        const decoratedSession = this.metaStore.applyToMeta(hostData.session)
        const sliced = sliceSessionWindow(decoratedSession, hostData.events, afterSeq, baseSeq, opts)
        const activePerm =
          opts?.beforeSeq === undefined && !sliced.hasMoreAfter
            ? this.hostInspector.getActiveHostPermission(sessionId)
            : null
        if (activePerm) {
          sliced.events = [...sliced.events, activePerm]
        }
        const hostEntry = this.hostInspector.getHostSession(sessionId)
        if (
          opts?.beforeSeq === undefined &&
          opts?.aroundSeq === undefined &&
          !decoratedSession.customTitle &&
          !decoratedSession.autoTitle &&
          !this.hostInspector.isSubagentSession(sessionId) &&
          hostEntry?.nativeTitleKind !== 'custom' &&
          hostEntry?.nativeTitleKind !== 'ai'
        ) {
          this.scheduleAutoTitleRefresh(sessionId)
        }
        return sliced
      }
    }

    throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
  }

  retainHostWatch(sessionId: string): void {
    if (sessionId.startsWith('host:') && !this.sessions.has(sessionId) && !this.tasks.has(sessionId)) {
      this.hostInspector.retainWatch(sessionId)
    }
  }

  async syncHostTerminalNow(sessionId: string): Promise<void> {
    if (sessionId.startsWith('host:') && !this.sessions.has(sessionId) && !this.tasks.has(sessionId)) {
      await this.hostInspector.syncTerminalNow(sessionId)
    }
  }

  releaseHostWatch(sessionId: string): void {
    if (sessionId.startsWith('host:')) {
      this.hostInspector.releaseWatch(sessionId)
    }
  }

  /** Lists non-superseded host-native sessions for background notification watchdog scanning. */
  discoverActiveHostSessions(): SessionMeta[] {
    return this.hostInspector
      .discoverHostSessions()
      .filter(s => (s.state === 'running' || s.state === 'waiting_permission') && !this.isSupersededByHubSession(s.id))
      .map(s => this.metaStore.applyToMeta(s))
  }

  startGlobalHostMonitor(): void {
    this.hostInspector.startGlobalMonitor()
    this.sweepArchivedAttachments()
    this.searchIndex.scheduleBackgroundSync(this.collectSearchableSources(), 2_500)
    this.scheduleHostAutoTitleBackfill()
    if (!this.archivedAttachmentSweepTimer) {
      this.archivedAttachmentSweepTimer = setInterval(
        () => {
          this.sweepArchivedAttachments()
        },
        6 * 60 * 60 * 1_000,
      )
      this.archivedAttachmentSweepTimer.unref?.()
    }
  }

  stopGlobalHostMonitor(opts?: { preserveWatches?: boolean }): void {
    if (opts?.preserveWatches) {
      this.hostInspector.stopGlobalMonitorOnly()
    } else {
      this.hostInspector.stopAllWatches()
    }
    if (this.archivedAttachmentSweepTimer) {
      clearInterval(this.archivedAttachmentSweepTimer)
      this.archivedAttachmentSweepTimer = null
    }
    if (this.titleBackfillTimer) {
      clearTimeout(this.titleBackfillTimer)
      this.titleBackfillTimer = null
    }
  }

  async closeAll(): Promise<void> {
    this.closedAll = true
    this.titlePendingQueue.length = 0
    for (const ctl of this.titleAbortControllers) {
      ctl.abort()
    }
    this.titleAbortControllers.clear()
    this.stopGlobalHostMonitor()
    this.history.close()
    this.searchIndex.close()
    this.sleepInhibitor.dispose()
    const all = [...this.sessions.values()]
    this.sessions.clear()
    await Promise.allSettled(all.map(s => s.handle?.close()))
  }

  private requireSession(sessionId: string): ManagedSession {
    const managed = this.sessions.get(sessionId)
    if (!managed) {
      throw new HubRpcError(ErrorCode.NotFound, `Session "${sessionId}" not found`)
    }
    return managed
  }

  private failOpenToolsOnCancel(managed: ManagedSession): void {
    const toolStatus = new Map<string, string>()
    for (const ev of managed.events) {
      if (ev.type === 'tool.call') {
        toolStatus.set(ev.toolCallId, ev.status)
      } else if (ev.type === 'tool.update' && ev.status) {
        toolStatus.set(ev.toolCallId, ev.status)
      }
    }
    for (const [toolCallId, status] of toolStatus.entries()) {
      if (status === 'pending' || status === 'in_progress') {
        this.appendEvent(managed, {
          type: 'tool.update',
          toolCallId,
          status: 'failed',
          output: '已停止',
        })
      }
    }
  }

  private appendEvent(
    managed: ManagedSession,
    body: AgentEventBody,
    opts?: { allowIdleWithQueued?: boolean },
  ): void {
    if (managed.closed || this.closedAll) return
    if (
      managed.cancelled &&
      body.type === 'session.state' &&
      (body.state === 'running' || body.state === 'waiting_permission')
    ) {
      return
    }
    if (managed.cancelled && body.type === 'error') {
      return
    }
    if (body.type === 'error') {
      managed.activeTurnFailed = true
      managed.activeTurnPauseQueue = true
    }
    const hasAutoQueuedFollowUp =
      !opts?.allowIdleWithQueued &&
      !managed.cancelled &&
      this.canAutoDrainQueued(managed)
    if (
      body.type === 'session.state' &&
      body.state === 'idle' &&
      !body.detail &&
      hasAutoQueuedFollowUp
    ) {
      // A queued follow-up turn is about to start immediately in `.finally()`; suppress the
      // adapter's transient `idle` event so background subscribers don't tear down mid-handoff.
      return
    }
    this.updateGate.noteActivity()
    let normalizedBody: AgentEventBody =
      body.type === 'error' ? { ...body, message: formatEngineTurnError(body.message) } : body
    if (normalizedBody.type === 'turn.done') {
      if (managed.cancelled) {
        if (managed.activeTurnDoneEmitted) {
          return
        }
        normalizedBody = {
          type: 'turn.done',
          turnId: normalizedBody.turnId,
          stopReason: 'cancelled',
          ...(normalizedBody.forkCursorIds ? { forkCursorIds: normalizedBody.forkCursorIds } : {}),
        }
      } else if (normalizedBody.stopReason !== 'end_turn') {
        // An incomplete turn must not mark its topic as finished; non-cancel incomplete/error stops
        // also keep same-engine queued follow-ups parked rather than silently draining them.
        managed.activeTurnFailed = true
        if (normalizedBody.stopReason !== 'cancelled') {
          managed.activeTurnPauseQueue = true
        }
      }
      managed.activeTurnDoneEmitted = true
    }
    const seq = managed.meta.lastSeq + 1
    managed.meta.lastSeq = seq
    managed.meta.updatedAt = Date.now()

    if (normalizedBody.type === 'session.state') {
      managed.meta.state = normalizedBody.state
      managed.meta.turnStartedAt =
        normalizedBody.state === 'running' ? (managed.meta.turnStartedAt ?? Date.now()) : undefined
      if (normalizedBody.state !== 'running' && normalizedBody.state !== 'waiting_permission') {
        managed.meta.liveStatusText = undefined
      }
      managed.meta = this.decorateManagedMeta(managed)
      this.callbacks.onSessionUpdated(managed.meta)
    }

    const event = {
      ...normalizedBody,
      seq,
      sessionId: managed.meta.id,
      ts: managed.meta.updatedAt,
    } as AgentEvent

    const task = this.tasks.get(managed.meta.id)
    if (task) {
      this.history.append(event)
      task.meta = managed.meta
      if (
        event.type === 'message.user' ||
        event.type === 'turn.done' ||
        event.type === 'session.state' ||
        event.type === 'error'
      ) {
        this.history.save(task, [])
      }
    }
    managed.events.push(event)
    if (managed.events.length > MAX_EVENTS_PER_SESSION) {
      const evicted = managed.events.shift()!
      if (!task) this.history.append(evicted)
      managed.baseSeq = managed.events[0]?.seq ?? seq
    }

    this.callbacks.onEvent(event)
  }

  private updateModels(
    managed: ManagedSession,
    currentModel: string | undefined,
    models: ModelOption[],
  ): void {
    if (currentModel && !managed.meta.model) managed.meta.model = currentModel
    managed.meta.models = models
    managed.meta.updatedAt = Date.now()
    managed.meta = this.decorateManagedMeta(managed)
    this.syncPersistedTaskMeta(managed)
    this.callbacks.onSessionUpdated(managed.meta)
  }
}

export function sliceSessionWindow(
  session: SessionMeta,
  allEvents: AgentEvent[],
  afterSeq: number,
  baseSeq: number,
  opts?: { beforeSeq?: number; aroundSeq?: number; limit?: number },
): {
  session: SessionMeta
  events: AgentEvent[]
  truncated: boolean
  earliestSeq: number
  hasMoreBefore: boolean
  hasMoreAfter: boolean
  latestPlan?: PlanEntry[]
} {
  if (allEvents.length === 0) {
    return {
      session,
      events: [],
      truncated: false,
      earliestSeq: 0,
      hasMoreBefore: false,
      hasMoreAfter: false,
    }
  }

  // 0. Jump-to-message slice (`aroundSeq` provided) — used by global / in-session search jump
  if (typeof opts?.aroundSeq === 'number') {
    const targetSeq = opts.aroundSeq
    let targetIdx = allEvents.findIndex(ev => ev.seq >= targetSeq)
    if (targetIdx < 0) targetIdx = allEvents.length - 1
    const windowLimit = Math.max(80, opts.limit ?? 260)
    const beforeBudget = Math.min(80, Math.floor(windowLimit * 0.35))
    let startIdx = Math.max(0, targetIdx - beforeBudget)
    // Prefer including through the latest event when within a reasonable tail cap so live streaming keeps working seamlessly
    const maxTailInclude = Math.max(windowLimit, 500)
    let endIdx =
      allEvents.length - startIdx <= maxTailInclude
        ? allEvents.length
        : Math.min(allEvents.length, startIdx + Math.max(windowLimit, 360))
    startIdx = snapStartToIntactItems(allEvents, startIdx, endIdx)
    startIdx = snapToTurnBoundary(allEvents, startIdx)
    endIdx = snapEndToIntactItems(allEvents, startIdx, endIdx)
    const page = allEvents.slice(startIdx, endIdx)
    const earliestSeq = page[0]?.seq ?? allEvents[0]!.seq
    const hasMoreBefore = startIdx > 0 || earliestSeq > allEvents[0]!.seq
    const hasMoreAfter = endIdx < allEvents.length
    const latestPlan = !hasMoreAfter ? extractLatestPlanFromEvents(allEvents) : undefined
    return {
      session,
      events: page,
      truncated: hasMoreBefore || hasMoreAfter,
      earliestSeq,
      hasMoreBefore,
      hasMoreAfter,
      ...(latestPlan ? { latestPlan } : {}),
    }
  }

  // 1. Reverse pagination (`beforeSeq` provided) — loading older turns on scroll-up
  if (typeof opts?.beforeSeq === 'number') {
    const beforeSeq = opts.beforeSeq
    const older = allEvents.filter(ev => ev.seq < beforeSeq)
    if (older.length === 0) {
      return {
        session,
        events: [],
        truncated: false,
        earliestSeq: allEvents[0]!.seq,
        hasMoreBefore: false,
        hasMoreAfter: false,
      }
    }
    const maxCount = opts.limit ?? 220
    let startIdx = Math.max(0, older.length - maxCount)
    startIdx = snapStartToIntactItems(older, startIdx, older.length)
    startIdx = snapToTurnBoundary(older, startIdx)
    const page = older.slice(startIdx)
    const earliestSeq = page[0]?.seq ?? allEvents[0]!.seq
    const hasMoreBefore = startIdx > 0 || earliestSeq > allEvents[0]!.seq
    return {
      session,
      events: page,
      truncated: hasMoreBefore,
      earliestSeq,
      hasMoreBefore,
      hasMoreAfter: false,
    }
  }

  // 2. Initial paged open (`afterSeq === -1` and `limit` specified)
  if (afterSeq === -1 && typeof opts?.limit === 'number' && allEvents.length > opts.limit) {
    let startIdx = Math.max(0, allEvents.length - opts.limit)
    startIdx = snapStartToIntactItems(allEvents, startIdx, allEvents.length)
    startIdx = snapToTurnBoundary(allEvents, startIdx)
    const page = allEvents.slice(startIdx)
    const earliestSeq = page[0]?.seq ?? 0
    const hasMoreBefore = startIdx > 0
    const latestPlan = extractLatestPlanFromEvents(allEvents)
    return {
      session,
      events: page,
      truncated: hasMoreBefore,
      earliestSeq,
      hasMoreBefore,
      hasMoreAfter: false,
      ...(latestPlan ? { latestPlan } : {}),
    }
  }

  // 3. Catch-up (`afterSeq >= 0`) or unbounded snapshot
  const truncated = afterSeq >= 0 && afterSeq + 1 < baseSeq
  const events = allEvents.filter(ev => ev.seq > afterSeq)
  const earliestSeq = events[0]?.seq ?? allEvents[0]!.seq
  const hasMoreBefore = afterSeq === -1 ? earliestSeq > allEvents[0]!.seq : false
  const latestPlan = afterSeq === -1 ? extractLatestPlanFromEvents(allEvents) : undefined
  return {
    session,
    events,
    truncated,
    earliestSeq,
    hasMoreBefore,
    hasMoreAfter: false,
    ...(latestPlan ? { latestPlan } : {}),
  }
}

/**
 * Walks `startIdx` backward so a paged slice never begins in the middle of a streaming
 * `message.assistant.delta` / `reasoning.delta` run (shared `messageId`) or an orphaned
 * `tool.update` whose `tool.call` lives just before the boundary.
 */
function snapStartToIntactItems(
  events: AgentEvent[],
  initialIdx: number,
  endExclusive = events.length,
): number {
  if (initialIdx <= 0 || endExclusive <= 0) return 0
  let startIdx = Math.min(initialIdx, endExclusive - 1)
  const MAX_BACKTRACK = 4_000
  const minAllowed = Math.max(0, initialIdx - MAX_BACKTRACK)

  const seenMessageIds = new Set<string>()
  const seenToolCalls = new Set<string>()
  const neededToolCalls = new Set<string>()

  const collectRange = (from: number, to: number) => {
    for (let i = from; i < to; i++) {
      const ev = events[i]
      if (!ev) continue
      if (ev.type === 'message.assistant.delta' || ev.type === 'reasoning.delta') {
        seenMessageIds.add(ev.messageId)
      } else if (ev.type === 'tool.call') {
        seenToolCalls.add(ev.toolCallId)
        neededToolCalls.delete(ev.toolCallId)
      } else if (ev.type === 'tool.update') {
        if (!seenToolCalls.has(ev.toolCallId)) {
          neededToolCalls.add(ev.toolCallId)
        }
      }
    }
  }

  collectRange(startIdx, endExclusive)

  while (startIdx > minAllowed && (seenMessageIds.size > 0 || neededToolCalls.size > 0)) {
    let nextStart = startIdx
    for (let i = startIdx - 1; i >= minAllowed; i--) {
      const ev = events[i]
      if (!ev) continue
      if (
        (ev.type === 'message.assistant.delta' || ev.type === 'reasoning.delta') &&
        seenMessageIds.has(ev.messageId)
      ) {
        nextStart = i
      } else if (ev.type === 'tool.call' && neededToolCalls.has(ev.toolCallId)) {
        nextStart = i
      }
    }
    if (nextStart === startIdx) break
    const prevStart = startIdx
    startIdx = nextStart
    collectRange(startIdx, prevStart)
  }

  return startIdx
}

/**
 * Walks `endExclusive` forward for `aroundSeq` middle windows so a streaming reply or tool
 * opened inside `[startIdx, endExclusive)` is not cut mid-message at the trailing edge.
 */
function snapEndToIntactItems(
  events: AgentEvent[],
  startIdx: number,
  initialEndExclusive: number,
): number {
  if (initialEndExclusive >= events.length) return events.length
  let endIdx = Math.max(startIdx, initialEndExclusive)
  const MAX_FORWARD = 2_000
  const maxAllowed = Math.min(events.length, initialEndExclusive + MAX_FORWARD)

  const activeMessageIds = new Set<string>()
  const openToolCalls = new Set<string>()
  for (let i = startIdx; i < endIdx; i++) {
    const ev = events[i]
    if (!ev) continue
    if (ev.type === 'message.assistant.delta' || ev.type === 'reasoning.delta') {
      activeMessageIds.add(ev.messageId)
    } else if (ev.type === 'tool.call') {
      openToolCalls.add(ev.toolCallId)
    } else if (ev.type === 'tool.update') {
      openToolCalls.delete(ev.toolCallId)
    }
  }

  while (endIdx < maxAllowed) {
    const ev = events[endIdx]
    if (!ev) break
    if (
      (ev.type === 'message.assistant.delta' || ev.type === 'reasoning.delta') &&
      activeMessageIds.has(ev.messageId)
    ) {
      endIdx++
      continue
    }
    if (ev.type === 'tool.update' && openToolCalls.has(ev.toolCallId)) {
      openToolCalls.delete(ev.toolCallId)
      endIdx++
      continue
    }
    break
  }

  return endIdx
}

function snapToTurnBoundary(events: AgentEvent[], initialIdx: number): number {
  if (initialIdx <= 0) return 0
  // Walk backward up to 160 events so normal turns keep user question + assistant answer together
  // without ballooning a giant multi-hundred-tool turn into an oversized first-frame payload.
  const floor = Math.max(0, initialIdx - 160)
  for (let i = initialIdx; i >= floor; i--) {
    if (events[i]?.type === 'message.user') {
      return i
    }
  }
  return initialIdx
}
