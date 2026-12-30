import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import type {
  AgentEvent,
  SessionMeta,
  SessionMode,
  TopicDecisionInput,
  TopicDecisionStatus,
  TopicEvidenceRef,
  TopicExternalLink,
  TopicItem,
  TopicItemInput,
  TopicItemKind,
  TopicItemPriority,
  TopicItemStatus,
  TopicStatus,
} from '@lework/protocol'
import { LoopbackMcpHttpGateway } from '../browser/mcp-http-gateway.ts'
import { assertNotSensitive, resolveAllowedWorkspacePath } from '../security/path-guard.ts'
import { readContainedBriefContent, type PersistedTopicRecord } from '../storage/topic-store.ts'
import {
  CONTROL_MCP_TOOLS,
  TRUSTED_READONLY_CONTROL_TOOLS,
  extractLatestAssistantSnippet,
  summarizeSessionTranscript,
} from './tools.ts'
import {
  LEWORK_CONTROL_MCP_SERVER_NAME,
  type ControlCallContext,
  type ControlDirectToolBridge,
  type ControlMcpConnectionInfo,
  type ControlMcpDependencies,
  type ControlToolCallResult,
  type ControlToolDef,
  type SessionWatchSummary,
  type WatchEventKind,
  type WatchTriggerMode,
} from './types.ts'

const MAX_ORCHESTRATION_DEPTH = 2
const MAX_WATCHES_PER_SESSION = 16
const MAX_GLOBAL_WATCHES = 64
const MAX_CONSECUTIVE_AUTO_WAKEUPS = 12
const MAX_WAIT_SECONDS = 120
const DEFAULT_WAIT_SECONDS = 30
const MIN_TIMER_SECONDS = 5
const MAX_TIMER_SECONDS = 86_400
const MAX_NOTIFICATIONS_PER_MINUTE = 6
const MAX_BRIEF_BYTES = 128 * 1024
const ALLOWED_BRIEF_EXTS = new Set(['.md', '.markdown', '.txt'])
const VALID_WATCH_EVENTS = new Set<WatchEventKind>(['idle', 'error', 'waiting_permission'])
const ELEVATED_MODES = new Set<SessionMode>(['bypassPermissions', 'fullAccess'])
const VALID_TOPIC_STATUSES = new Set<TopicStatus>(['active', 'archived'])
const VALID_ITEM_STATUSES = new Set<TopicItemStatus>([
  'needs_confirmation',
  'in_progress',
  'waiting',
  'pending_verify',
  'done',
])
const VALID_ITEM_KINDS = new Set<TopicItemKind>([
  'risk',
  'requirement',
  'decision',
  'followup',
  'cleanup',
  'verification',
])
const VALID_ITEM_PRIORITIES = new Set<TopicItemPriority>(['p0', 'p1', 'p2'])
const VALID_DECISION_STATUSES = new Set<TopicDecisionStatus>([
  'active',
  'needs_confirmation',
  'superseded',
])
const ITEM_STATUS_SORT_ORDER: Record<TopicItemStatus, number> = {
  needs_confirmation: 0,
  in_progress: 1,
  pending_verify: 2,
  waiting: 3,
  done: 4,
}
const ITEM_PRIORITY_SORT_ORDER: Record<TopicItemPriority, number> = {
  p0: 0,
  p1: 1,
  p2: 2,
}

function compareControlTopicItems(a: TopicItem, b: TopicItem): number {
  const sa = ITEM_STATUS_SORT_ORDER[a.status] ?? 9
  const sb = ITEM_STATUS_SORT_ORDER[b.status] ?? 9
  if (sa !== sb) return sa - sb
  const pa = ITEM_PRIORITY_SORT_ORDER[a.priority] ?? 9
  const pb = ITEM_PRIORITY_SORT_ORDER[b.priority] ?? 9
  if (pa !== pb) return pa - pb
  return b.updatedAt - a.updatedAt
}

function computeTopicCounts(rec: PersistedTopicRecord) {
  const openItems = rec.items.filter(it => it.status !== 'done')
  return {
    openItemCount: openItems.length,
    doneItemCount: rec.items.length - openItems.length,
    pendingVerifyCount: openItems.filter(it => it.status === 'pending_verify').length,
    needsConfirmationCount:
      openItems.filter(it => it.status === 'needs_confirmation').length +
      rec.decisions.filter(d => d.status === 'needs_confirmation').length,
    p0Count: openItems.filter(it => it.priority === 'p0').length,
    waitingCount: openItems.filter(it => it.status === 'waiting').length,
    decisionCount: rec.decisions.filter(d => d.status !== 'superseded').length,
  }
}

interface ActiveWaiter {
  id: string
  targetSessionIds: string[]
  targetStates: Set<WatchEventKind>
  mode: 'any' | 'all'
  baselineSeqByTarget: Map<string, number>
  matchedSessionIds: Set<string>
  resolve: (matchedIds: string[], timedOut: boolean) => void
  timer: NodeJS.Timeout
  abortCleanup?: () => void
}

interface ActiveWatch {
  id: string
  callerSessionId: string
  kind: 'event' | 'timer' | 'event_with_timeout'
  targetSessionIds: string[]
  events: Set<WatchEventKind>
  mode: WatchTriggerMode
  baselineSeqByTarget: Map<string, number>
  matchedSessionIds: Set<string>
  notifiedSessionIds: Set<string>
  note: string
  createdAt: number
  firesAt?: number
  timer?: NodeJS.Timeout
}

function asNonEmptyString(value: unknown): string | undefined {
  if (typeof value !== 'string') return undefined
  const trimmed = value.trim()
  return trimmed.length > 0 ? trimmed : undefined
}

function asStringArray(value: unknown, maxLen = 32): string[] {
  if (!Array.isArray(value)) return []
  const out: string[] = []
  const seen = new Set<string>()
  for (const item of value) {
    const s = asNonEmptyString(item)
    if (!s || seen.has(s)) continue
    seen.add(s)
    out.push(s)
    if (out.length >= maxLen) break
  }
  return out
}

function asClampedInt(value: unknown, fallback: number, min: number, max: number): number {
  if (typeof value !== 'number' || !Number.isFinite(value)) return fallback
  return Math.max(min, Math.min(max, Math.floor(value)))
}

function jsonTextResult(payload: unknown, isError = false): ControlToolCallResult {
  return {
    ...(isError ? { isError: true } : {}),
    content: [{ type: 'text', text: JSON.stringify(payload, null, 2) }],
  }
}

function errorTextResult(message: string): ControlToolCallResult {
  return {
    isError: true,
    content: [{ type: 'text', text: message }],
  }
}

function normalizeWatchEvents(raw: unknown): WatchEventKind[] {
  const list = asStringArray(raw, 4).filter((v): v is WatchEventKind =>
    VALID_WATCH_EVENTS.has(v as WatchEventKind),
  )
  return list.length > 0 ? list : ['idle', 'error', 'waiting_permission']
}

function writeContainedBriefFile(
  rawPath: string,
  content: string,
  allowedRoots: string[],
): string {
  const trimmed = rawPath.trim()
  if (!trimmed || !path.isAbsolute(trimmed)) {
    throw new Error('briefPath must be an absolute path inside an allowed workspace root.')
  }
  const segments = trimmed.split(/[/\\]+/)
  if (segments.includes('..')) {
    throw new Error('briefPath cannot contain ".." traversal segments.')
  }
  const ext = path.extname(trimmed).toLowerCase()
  if (!ALLOWED_BRIEF_EXTS.has(ext)) {
    throw new Error('briefPath only supports .md, .markdown, or .txt files.')
  }
  const bytes = Buffer.byteLength(content, 'utf8')
  if (bytes > MAX_BRIEF_BYTES) {
    throw new Error(`briefContent exceeds max size (${MAX_BRIEF_BYTES} bytes).`)
  }

  // Locate the nearest existing ancestor directory and verify it is inside allowedRoots.
  let probeDir = path.dirname(trimmed)
  const missingSegments: string[] = []
  while (!fs.existsSync(probeDir)) {
    const parent = path.dirname(probeDir)
    if (parent === probeDir) {
      throw new Error(`Parent directory does not exist inside allowed roots: ${trimmed}`)
    }
    missingSegments.unshift(path.basename(probeDir))
    probeDir = parent
  }

  const realExistingParent = resolveAllowedWorkspacePath(probeDir, allowedRoots)
  const targetDir =
    missingSegments.length > 0 ? path.join(realExistingParent, ...missingSegments) : realExistingParent
  const candidateFile = path.join(targetDir, path.basename(trimmed))
  assertNotSensitive(candidateFile)

  if (fs.existsSync(candidateFile)) {
    const st = fs.lstatSync(candidateFile)
    if (st.isSymbolicLink()) {
      const realTarget = fs.realpathSync(candidateFile)
      const inside = allowedRoots.some(root => {
        try {
          const realRoot = fs.realpathSync(root)
          return realTarget === realRoot || realTarget.startsWith(realRoot + path.sep)
        } catch {
          return false
        }
      })
      if (!inside) {
        throw new Error('briefPath symlink escapes allowed workspace roots.')
      }
      assertNotSensitive(realTarget)
    } else if (!st.isFile()) {
      throw new Error('briefPath points to a non-file target.')
    }
  }

  fs.mkdirSync(targetDir, { recursive: true })
  const tmpPath = `${candidateFile}.tmp.${crypto.randomBytes(4).toString('hex')}`
  fs.writeFileSync(tmpPath, content, 'utf8')
  fs.renameSync(tmpPath, candidateFile)
  return fs.realpathSync(candidateFile)
}

/**
 * Hub-embedded self-looping Control Plane MCP manager (`lework`).
 *
 * Exposes a tight, orthogonal set of cross-session inspection, dispatch, synchronization,
 * async self-wakeup, lightweight topic brief, and notification primitives to owner-role
 * agent sessions over a loopback Streamable HTTP MCP gateway (and direct bridge for Pi).
 */
export class ControlMcpManager {
  private readonly gateway: LoopbackMcpHttpGateway
  private readonly waiters = new Map<string, ActiveWaiter>()
  private readonly watches = new Map<string, ActiveWatch>()
  private readonly orchestrationDepthBySession = new Map<string, number>()
  private readonly consecutiveAutoWakeupsBySession = new Map<string, number>()
  private readonly notificationTimestampsBySession = new Map<string, number[]>()
  private stopped = false

  constructor(private readonly deps: ControlMcpDependencies) {
    this.gateway = new LoopbackMcpHttpGateway(
      {
        listActiveTools: async () => CONTROL_MCP_TOOLS,
        callActiveTool: (name, args, ctx) => this.callTool(name, args, ctx),
      },
      { serverName: LEWORK_CONTROL_MCP_SERVER_NAME },
    )
  }

  async start(): Promise<{ port: number }> {
    this.stopped = false
    return this.gateway.start()
  }

  async stop(): Promise<void> {
    this.stopped = true
    for (const waiter of this.waiters.values()) {
      clearTimeout(waiter.timer)
      waiter.abortCleanup?.()
      waiter.resolve([...waiter.matchedSessionIds], true)
    }
    this.waiters.clear()
    for (const watch of this.watches.values()) {
      if (watch.timer) clearTimeout(watch.timer)
    }
    this.watches.clear()
    await this.gateway.stop()
  }

  get isReady(): boolean {
    return this.gateway.isReady
  }

  getSessionMcpConfig(sessionId: string): ControlMcpConnectionInfo | null {
    if (!this.gateway.isReady) return null
    if (!this.deps.isOwnerSession(sessionId)) return null
    return {
      serverName: LEWORK_CONTROL_MCP_SERVER_NAME,
      url: this.gateway.getEndpointUrl(sessionId),
      token: this.gateway.authToken,
      isTrustedReadOnlyTool: toolName => TRUSTED_READONLY_CONTROL_TOOLS.has(toolName),
    }
  }

  getDirectToolBridge(sessionId: string): ControlDirectToolBridge | null {
    if (!this.deps.isOwnerSession(sessionId)) return null
    return {
      serverName: LEWORK_CONTROL_MCP_SERVER_NAME,
      providerName: 'Lework Control Plane',
      isTrustedReadOnlyTool: toolName => TRUSTED_READONLY_CONTROL_TOOLS.has(toolName),
      listTools: async () => CONTROL_MCP_TOOLS,
      callTool: (name, args, ctx) =>
        this.callTool(name, args, { ...ctx, sessionId: ctx?.sessionId ?? sessionId }),
    }
  }

  /** Called whenever a human sends a prompt to a session — resets its auto-wakeup circuit breaker. */
  onHumanPrompt(sessionId: string): void {
    this.consecutiveAutoWakeupsBySession.delete(sessionId)
  }

  /** Called when a session is closed, archived, or deleted — cleans up any watches it owns. */
  onSessionClosed(sessionId: string): void {
    for (const [id, watch] of this.watches.entries()) {
      if (watch.callerSessionId === sessionId) {
        if (watch.timer) clearTimeout(watch.timer)
        this.watches.delete(id)
      }
    }
    this.consecutiveAutoWakeupsBySession.delete(sessionId)
    this.orchestrationDepthBySession.delete(sessionId)
  }

  /** Real-time event hook called by HubServer for every AgentEvent. */
  onSessionEvent(event: AgentEvent): void {
    if (this.stopped) return
    if (event.type === 'turn.done') {
      const trigger: WatchEventKind = event.stopReason === 'error' ? 'error' : 'idle'
      this.notifyTargetTransition(event.sessionId, trigger, event.seq)
      return
    }
    if (event.type === 'session.state') {
      if (
        event.state === 'idle' ||
        event.state === 'error' ||
        event.state === 'waiting_permission'
      ) {
        this.notifyTargetTransition(event.sessionId, event.state, event.seq)
      }
      return
    }
    if (event.type === 'permission.requested') {
      this.notifyTargetTransition(event.sessionId, 'waiting_permission', event.seq)
      return
    }
    if (event.type === 'error') {
      this.notifyTargetTransition(event.sessionId, 'error', event.seq)
    }
  }

  /** Real-time session metadata hook called by HubServer for every SessionMeta update. */
  onSessionUpdated(meta: SessionMeta): void {
    if (this.stopped) return
    if (meta.archived) {
      this.onSessionClosed(meta.id)
      return
    }
    if (meta.state === 'idle' || meta.state === 'error' || meta.state === 'waiting_permission') {
      this.notifyTargetTransition(meta.id, meta.state, meta.lastSeq)
    }
  }

  listWatchesForSession(callerSessionId: string): SessionWatchSummary[] {
    const out: SessionWatchSummary[] = []
    for (const w of this.watches.values()) {
      if (w.callerSessionId !== callerSessionId) continue
      out.push(this.toWatchSummary(w))
    }
    return out.sort((a, b) => a.createdAt - b.createdAt)
  }

  async callTool(
    name: string,
    rawArgs: Record<string, unknown>,
    ctx?: ControlCallContext,
  ): Promise<ControlToolCallResult> {
    const callerSessionId = ctx?.sessionId?.trim()
    if (!callerSessionId || !this.deps.isOwnerSession(callerSessionId)) {
      return errorTextResult('Unauthorized: Lework Control Plane MCP is available only to owner sessions.')
    }
    const args = rawArgs && typeof rawArgs === 'object' ? rawArgs : {}

    try {
      switch (name) {
        case 'lework_status':
          return await this.handleStatus(callerSessionId)
        case 'lework_sessions_list':
          return this.handleSessionsList(callerSessionId, args)
        case 'lework_session_read':
          return this.handleSessionRead(args)
        case 'lework_session_search':
          return this.handleSessionSearch(args)
        case 'lework_session_artifact_read':
          return this.handleSessionArtifactRead(args)
        case 'lework_session_wait':
          return await this.handleSessionWait(callerSessionId, args, ctx?.signal)
        case 'lework_session_spawn':
          return await this.handleSessionSpawn(callerSessionId, args)
        case 'lework_session_send':
          return await this.handleSessionSend(callerSessionId, args)
        case 'lework_session_cancel':
          return await this.handleSessionCancel(callerSessionId, args)
        case 'lework_watch_set':
          return this.handleWatchSet(callerSessionId, args)
        case 'lework_watch_list':
          return this.handleWatchList(callerSessionId)
        case 'lework_watch_cancel':
          return this.handleWatchCancel(callerSessionId, args)
        case 'lework_topics_list':
          return this.handleTopicsList(args)
        case 'lework_topic_read':
          return this.handleTopicRead(args)
        case 'lework_topic_write':
          return this.handleTopicWrite(callerSessionId, args)
        case 'lework_notify':
          return await this.handleNotify(callerSessionId, args)
        default:
          return errorTextResult(`Unknown Lework Control Plane tool: ${name}`)
      }
    } catch (err) {
      return errorTextResult(err instanceof Error ? err.message : String(err))
    }
  }

  private async handleStatus(callerSessionId: string): Promise<ControlToolCallResult> {
    const caller = this.deps.getSessionMeta(callerSessionId)
    const sessions = this.deps.listSessions().filter(s => !s.archived)
    const engines = await this.deps.listEngines()
    const counts = {
      total: sessions.length,
      running: sessions.filter(s => s.state === 'running').length,
      waiting_permission: sessions.filter(s => s.state === 'waiting_permission').length,
      error: sessions.filter(s => s.state === 'error').length,
      idle: sessions.filter(s => s.state === 'idle').length,
    }
    const automations = this.deps.listAutomations?.() ?? []
    return jsonTextResult({
      host: this.deps.getHubInfo(),
      caller: {
        sessionId: callerSessionId,
        title: caller?.title,
        engineId: caller?.engineId,
        cwd: caller?.cwd,
        mode: caller?.mode,
        topicId: caller?.topicId,
        orchestrationDepth: this.orchestrationDepthBySession.get(callerSessionId) ?? 0,
        maxOrchestrationDepth: MAX_ORCHESTRATION_DEPTH,
        remainingAutoWakeups: Math.max(
          0,
          MAX_CONSECUTIVE_AUTO_WAKEUPS - (this.consecutiveAutoWakeupsBySession.get(callerSessionId) ?? 0),
        ),
      },
      workspaces: this.deps.getWorkspaceRoots(),
      engines: engines.map(e => ({
        id: e.id,
        displayName: e.displayName,
        installed: e.status.installed,
        ready: e.status.ready,
        defaultModel: e.defaultModel,
      })),
      sessionCounts: counts,
      activeWatches: this.listWatchesForSession(callerSessionId),
      topicCount: this.deps.listTopics().filter(t => t.status !== 'archived').length,
      automationCount: automations.length,
    })
  }

  private handleSessionsList(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): ControlToolCallResult {
    const workspace = asNonEmptyString(args.workspace)?.replace(/\/+$/, '')
    const engineId = asNonEmptyString(args.engineId)
    const state = asNonEmptyString(args.state)
    const topicId = asNonEmptyString(args.topicId)
    const query = asNonEmptyString(args.query)?.toLowerCase()
    const includeArchived = args.includeArchived === true
    const limit = asClampedInt(args.limit, 30, 1, 100)

    let list = this.deps.listSessions()
    if (!includeArchived) list = list.filter(s => !s.archived)
    if (workspace) {
      list = list.filter(s => s.cwd === workspace || s.cwd.startsWith(workspace + '/'))
    }
    if (engineId) list = list.filter(s => s.engineId === engineId)
    if (state) list = list.filter(s => s.state === state)
    if (topicId) list = list.filter(s => s.topicId === topicId)
    if (query) {
      list = list.filter(
        s => s.title.toLowerCase().includes(query) || s.cwd.toLowerCase().includes(query),
      )
    }

    list.sort((a, b) => b.updatedAt - a.updatedAt)
    const sliced = list.slice(0, limit).map(s => {
      const snap = this.deps.getSessionSnapshot(s.id, -1)
      const snippet = snap ? extractLatestAssistantSnippet(snap.events, 180) : undefined
      return {
        id: s.id,
        title: s.title,
        engineId: s.engineId,
        cwd: s.cwd,
        state: s.state,
        mode: s.mode,
        model: s.model,
        updatedAt: s.updatedAt,
        lastSeq: s.lastSeq,
        ...(s.topicId ? { topicId: s.topicId } : {}),
        ...(s.topicRole ? { topicRole: s.topicRole } : {}),
        ...(s.artifactCount ? { artifactCount: s.artifactCount } : {}),
        ...(s.queuedPrompts?.length ? { queuedCount: s.queuedPrompts.length } : {}),
        ...(s.id === callerSessionId ? { isCaller: true } : {}),
        ...(snippet ? { lastAssistantSnippet: snippet } : {}),
      }
    })

    return jsonTextResult({
      totalMatched: list.length,
      returned: sliced.length,
      sessions: sliced,
    })
  }

  private handleSessionRead(args: Record<string, unknown>): ControlToolCallResult {
    const sessionId = asNonEmptyString(args.sessionId)
    if (!sessionId) return errorTextResult('sessionId is required.')

    const snap = this.deps.getSessionSnapshot(sessionId, -1)
    if (!snap) return errorTextResult(`Session not found: ${sessionId}`)

    const modeRaw = asNonEmptyString(args.mode)
    const mode = modeRaw === 'summary' || modeRaw === 'range' ? modeRaw : 'tail'
    const limit = asClampedInt(args.limit, 20, 1, 100)
    const afterSeq =
      typeof args.afterSeq === 'number' && Number.isFinite(args.afterSeq)
        ? Math.floor(args.afterSeq)
        : -1
    const includeToolOutputs = args.includeToolOutputs === true
    const includePlan = args.includePlan !== false
    const includeArtifacts = args.includeArtifacts !== false
    const maxChars = asClampedInt(args.maxChars, 16_000, 500, 48_000)

    const summary = summarizeSessionTranscript(snap.events, {
      mode,
      limit,
      afterSeq,
      includeToolOutputs,
      maxChars,
      fallbackPlan: snap.latestPlan,
    })

    const artifacts = includeArtifacts
      ? this.deps.listArtifacts(sessionId).map(a => ({
          id: a.id,
          title: a.title,
          kind: a.kind,
          ...(a.fileName ? { fileName: a.fileName } : {}),
          updatedAt: a.updatedAt,
        }))
      : undefined

    return jsonTextResult({
      session: {
        id: snap.session.id,
        title: snap.session.title,
        engineId: snap.session.engineId,
        cwd: snap.session.cwd,
        state: snap.session.state,
        mode: snap.session.mode,
        model: snap.session.model,
        topicId: snap.session.topicId,
        updatedAt: snap.session.updatedAt,
        lastSeq: summary.lastSeq,
      },
      totalTurns: summary.totalTurns,
      turns: summary.turns,
      pendingPermissions: summary.pendingPermissions,
      ...(includePlan ? { plan: summary.latestPlan } : {}),
      ...(artifacts ? { artifacts } : {}),
    })
  }

  private handleSessionSearch(args: Record<string, unknown>): ControlToolCallResult {
    const query = asNonEmptyString(args.query)
    if (!query) return errorTextResult('query is required.')
    const workspace = asNonEmptyString(args.workspace)
    const engineId = asNonEmptyString(args.engineId)
    const limit = asClampedInt(args.limit, 15, 1, 50)
    const res = this.deps.searchSessions({
      query,
      ...(workspace ? { workspace } : {}),
      ...(engineId ? { engineId } : {}),
      limit,
    })
    return jsonTextResult(res)
  }

  private handleSessionArtifactRead(args: Record<string, unknown>): ControlToolCallResult {
    const sessionId = asNonEmptyString(args.sessionId)
    const artifactId = asNonEmptyString(args.artifactId)
    if (!sessionId || !artifactId) {
      return errorTextResult('sessionId and artifactId are required.')
    }
    const maxChars = asClampedInt(args.maxChars, 16_000, 500, 48_000)
    const result = this.deps.readArtifact(sessionId, artifactId)
    const text = result.content ?? ''
    const truncated = text.length > maxChars
    return jsonTextResult({
      sessionId,
      artifact: result.artifact,
      truncated: result.truncated || truncated,
      content: truncated ? `${text.slice(0, maxChars)}\n…(truncated)` : text,
    })
  }

  private async handleSessionWait(
    callerSessionId: string,
    args: Record<string, unknown>,
    signal?: AbortSignal,
  ): Promise<ControlToolCallResult> {
    const targetSessionIds = asStringArray(args.sessionIds, 16).filter(id => id !== callerSessionId)
    if (targetSessionIds.length === 0) {
      return errorTextResult('Provide at least one target sessionId different from your own session.')
    }
    const targetStates = new Set<WatchEventKind>(normalizeWatchEvents(args.targetStates))
    const mode = args.mode === 'all' ? 'all' : 'any'
    const timeoutSeconds = asClampedInt(args.timeoutSeconds, DEFAULT_WAIT_SECONDS, 1, MAX_WAIT_SECONDS)

    const baselineSeqByTarget = new Map<string, number>()
    const matchedImmediately = new Set<string>()
    for (const sid of targetSessionIds) {
      const meta = this.deps.getSessionMeta(sid)
      if (!meta) {
        return errorTextResult(`Target session not found: ${sid}`)
      }
      baselineSeqByTarget.set(sid, meta.lastSeq)
      if (
        (meta.state === 'idle' || meta.state === 'error' || meta.state === 'waiting_permission') &&
        targetStates.has(meta.state)
      ) {
        matchedImmediately.add(sid)
      }
    }

    const immediateDone =
      mode === 'all'
        ? matchedImmediately.size === targetSessionIds.length
        : matchedImmediately.size > 0
    if (immediateDone) {
      return jsonTextResult({
        timedOut: false,
        matchedSessionIds: [...matchedImmediately],
        sessions: targetSessionIds.map(sid => this.buildCompactSessionStatus(sid)),
      })
    }

    const waitResult = await new Promise<{ matchedIds: string[]; timedOut: boolean }>(resolve => {
      const waiterId = `wait_${crypto.randomBytes(6).toString('hex')}`
      const finish = (matchedIds: string[], timedOut: boolean) => {
        const active = this.waiters.get(waiterId)
        if (!active) return
        this.waiters.delete(waiterId)
        clearTimeout(active.timer)
        active.abortCleanup?.()
        resolve({ matchedIds, timedOut })
      }

      const timer = setTimeout(() => {
        const active = this.waiters.get(waiterId)
        finish([...(active?.matchedSessionIds ?? matchedImmediately)], true)
      }, timeoutSeconds * 1000)
      timer.unref?.()

      let abortCleanup: (() => void) | undefined
      if (signal) {
        const onAbort = () => {
          const active = this.waiters.get(waiterId)
          finish([...(active?.matchedSessionIds ?? matchedImmediately)], true)
        }
        if (signal.aborted) {
          clearTimeout(timer)
          resolve({ matchedIds: [...matchedImmediately], timedOut: true })
          return
        }
        signal.addEventListener('abort', onAbort, { once: true })
        abortCleanup = () => signal.removeEventListener('abort', onAbort)
      }

      this.waiters.set(waiterId, {
        id: waiterId,
        targetSessionIds,
        targetStates,
        mode,
        baselineSeqByTarget,
        matchedSessionIds: new Set(matchedImmediately),
        resolve: (matchedIds, timedOut) => finish(matchedIds, timedOut),
        timer,
        abortCleanup,
      })
    })

    return jsonTextResult({
      timedOut: waitResult.timedOut,
      matchedSessionIds: waitResult.matchedIds,
      sessions: targetSessionIds.map(sid => this.buildCompactSessionStatus(sid)),
    })
  }

  private async handleSessionSpawn(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): Promise<ControlToolCallResult> {
    const callerDepth = this.orchestrationDepthBySession.get(callerSessionId) ?? 0
    if (callerDepth >= MAX_ORCHESTRATION_DEPTH) {
      return errorTextResult(
        `Orchestration depth limit (${MAX_ORCHESTRATION_DEPTH}) reached. Report back to your coordinator instead of spawning nested workers.`,
      )
    }

    const cwd = asNonEmptyString(args.cwd)
    if (!cwd) return errorTextResult('cwd is required.')

    const caller = this.deps.getSessionMeta(callerSessionId)
    const engines = await this.deps.listEngines()
    const requestedEngineId = asNonEmptyString(args.engineId)
    const resolvedEngineId =
      requestedEngineId ??
      (caller?.engineId && engines.some(e => e.id === caller.engineId && e.status.installed)
        ? caller.engineId
        : engines.find(e => e.status.ready)?.id ?? engines.find(e => e.status.installed)?.id)

    if (!resolvedEngineId) {
      return errorTextResult('No installed engine is available on this Hub.')
    }

    const requestedMode = asNonEmptyString(args.mode) as SessionMode | undefined
    const callerMode = caller?.mode ?? 'default'
    if (requestedMode && ELEVATED_MODES.has(requestedMode) && !ELEVATED_MODES.has(callerMode)) {
      return errorTextResult(
        `Privilege escalation blocked: caller mode "${callerMode}" cannot spawn a worker in "${requestedMode}" mode.`,
      )
    }

    const topicId = asNonEmptyString(args.topicId) ?? caller?.topicId
    if (topicId && !this.deps.getTopic(topicId)) {
      return errorTextResult(`Topic not found: ${topicId}`)
    }
    const prompt = asNonEmptyString(args.prompt)
    const created = await this.deps.createSession({
      engineId: resolvedEngineId,
      cwd,
      ...(asNonEmptyString(args.title) ? { title: asNonEmptyString(args.title) } : {}),
      ...(asNonEmptyString(args.modelId) ? { modelId: asNonEmptyString(args.modelId) } : {}),
      ...(requestedMode ? { mode: requestedMode } : {}),
      ...(topicId ? { topicId } : {}),
      ...(args.useWorktree === true ? { useWorktree: true } : {}),
      ...(asNonEmptyString(args.worktreeBranch)
        ? { worktreeBranch: asNonEmptyString(args.worktreeBranch) }
        : {}),
    })

    const childDepth = callerDepth + 1
    this.orchestrationDepthBySession.set(created.id, childDepth)
    if (topicId) this.deps.onTopicsChanged?.()

    let turnId: string | undefined
    if (prompt) {
      const dispatched = await this.deps.promptSession(created.id, prompt, {
        source: 'control_mcp',
      })
      turnId = dispatched.turnId
    }

    return jsonTextResult({
      session: {
        id: created.id,
        title: created.title,
        engineId: created.engineId,
        cwd: created.cwd,
        mode: created.mode,
        state: turnId ? 'running' : created.state,
        topicId: created.topicId,
      },
      turnStarted: Boolean(turnId),
      ...(turnId ? { turnId } : {}),
      orchestrationDepth: childDepth,
    })
  }

  private async handleSessionSend(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): Promise<ControlToolCallResult> {
    const targetSessionId = asNonEmptyString(args.sessionId)
    const text = asNonEmptyString(args.text)
    if (!targetSessionId || !text) {
      return errorTextResult('sessionId and text are required.')
    }
    if (targetSessionId === callerSessionId) {
      return errorTextResult(
        'Cannot send a direct synchronous prompt to your own active session. Use lework_watch_set to schedule an async event or timer wakeup instead.',
      )
    }
    const before = this.deps.getSessionMeta(targetSessionId)
    if (!before) {
      return errorTextResult(`Target session not found: ${targetSessionId}`)
    }
    const wasBusy = before.state === 'running' || before.state === 'waiting_permission'
    const { turnId } = await this.deps.promptSession(targetSessionId, text, {
      source: 'control_mcp',
    })
    return jsonTextResult({
      sessionId: targetSessionId,
      turnId,
      queued: wasBusy,
      state: this.deps.getSessionMeta(targetSessionId)?.state ?? before.state,
    })
  }

  private async handleSessionCancel(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): Promise<ControlToolCallResult> {
    const targetSessionId = asNonEmptyString(args.sessionId)
    if (!targetSessionId) return errorTextResult('sessionId is required.')
    if (targetSessionId === callerSessionId) {
      return errorTextResult('Cannot cancel your own active session.')
    }
    await this.deps.cancelSession(targetSessionId)
    return jsonTextResult({ ok: true, sessionId: targetSessionId })
  }

  private handleWatchSet(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): ControlToolCallResult {
    const note = asNonEmptyString(args.note)
    if (!note) return errorTextResult('note is required.')

    const targetSessionIds = asStringArray(args.targetSessionIds, 16).filter(
      id => id !== callerSessionId,
    )
    const hasDelay = typeof args.delaySeconds === 'number' && Number.isFinite(args.delaySeconds)
    const delaySeconds = hasDelay
      ? asClampedInt(args.delaySeconds, 60, MIN_TIMER_SECONDS, MAX_TIMER_SECONDS)
      : undefined

    if (targetSessionIds.length === 0 && delaySeconds === undefined) {
      return errorTextResult(
        'Provide targetSessionIds (for event-driven wakeup) and/or delaySeconds (for timed self-wakeup).',
      )
    }

    const ownedCount = this.listWatchesForSession(callerSessionId).length
    if (ownedCount >= MAX_WATCHES_PER_SESSION) {
      return errorTextResult(`Max active watches per session (${MAX_WATCHES_PER_SESSION}) reached.`)
    }
    if (this.watches.size >= MAX_GLOBAL_WATCHES) {
      return errorTextResult(`Max global active watches (${MAX_GLOBAL_WATCHES}) reached.`)
    }

    const events = new Set<WatchEventKind>(normalizeWatchEvents(args.events))
    const modeRaw = asNonEmptyString(args.mode)
    const mode: WatchTriggerMode = modeRaw === 'all' || modeRaw === 'each' ? modeRaw : 'any'
    const baselineSeqByTarget = new Map<string, number>()

    for (const sid of targetSessionIds) {
      const meta = this.deps.getSessionMeta(sid)
      if (!meta) return errorTextResult(`Target session not found: ${sid}`)
      baselineSeqByTarget.set(sid, meta.lastSeq)
    }

    const now = Date.now()
    const kind: ActiveWatch['kind'] =
      targetSessionIds.length > 0 && delaySeconds !== undefined
        ? 'event_with_timeout'
        : targetSessionIds.length > 0
          ? 'event'
          : 'timer'

    const watchId = `watch_${crypto.randomBytes(6).toString('hex')}`
    const watch: ActiveWatch = {
      id: watchId,
      callerSessionId,
      kind,
      targetSessionIds,
      events,
      mode,
      baselineSeqByTarget,
      matchedSessionIds: new Set(),
      notifiedSessionIds: new Set(),
      note: note.slice(0, 600),
      createdAt: now,
      ...(delaySeconds !== undefined ? { firesAt: now + delaySeconds * 1000 } : {}),
    }

    if (delaySeconds !== undefined) {
      watch.timer = setTimeout(() => {
        this.fireWatch(watch.id, 'timer', [])
      }, delaySeconds * 1000)
      watch.timer.unref?.()
    }

    this.watches.set(watchId, watch)

    // Immediately fire if any target is ALREADY in error or waiting_permission (never false-fire on initial idle).
    for (const sid of targetSessionIds) {
      const meta = this.deps.getSessionMeta(sid)
      if (meta && (meta.state === 'error' || meta.state === 'waiting_permission') && events.has(meta.state)) {
        this.evaluateWatchForTarget(watch, sid, meta.state, meta.lastSeq, true)
      }
    }

    return jsonTextResult({
      watch: this.toWatchSummary(watch),
      remainingAutoWakeups: Math.max(
        0,
        MAX_CONSECUTIVE_AUTO_WAKEUPS - (this.consecutiveAutoWakeupsBySession.get(callerSessionId) ?? 0),
      ),
    })
  }

  private handleWatchList(callerSessionId: string): ControlToolCallResult {
    return jsonTextResult({
      watches: this.listWatchesForSession(callerSessionId),
      remainingAutoWakeups: Math.max(
        0,
        MAX_CONSECUTIVE_AUTO_WAKEUPS - (this.consecutiveAutoWakeupsBySession.get(callerSessionId) ?? 0),
      ),
    })
  }

  private handleWatchCancel(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): ControlToolCallResult {
    if (args.cancelAll === true) {
      let cancelled = 0
      for (const [id, w] of this.watches.entries()) {
        if (w.callerSessionId !== callerSessionId) continue
        if (w.timer) clearTimeout(w.timer)
        this.watches.delete(id)
        cancelled++
      }
      return jsonTextResult({ ok: true, cancelledCount: cancelled })
    }
    const watchId = asNonEmptyString(args.watchId)
    if (!watchId) return errorTextResult('Provide watchId or set cancelAll: true.')
    const watch = this.watches.get(watchId)
    if (!watch || watch.callerSessionId !== callerSessionId) {
      return errorTextResult(`Watch not found: ${watchId}`)
    }
    if (watch.timer) clearTimeout(watch.timer)
    this.watches.delete(watchId)
    return jsonTextResult({ ok: true, cancelledWatchId: watchId })
  }

  private handleTopicsList(args: Record<string, unknown>): ControlToolCallResult {
    const workspace = asNonEmptyString(args.workspace)?.replace(/\/+$/, '')
    const includeArchived = args.includeArchived === true
    const sessions = this.deps.listSessions()

    let anyReconciled = false
    if (this.deps.reconcileTopicBrief) {
      for (const rec of this.deps.listTopics()) {
        if (rec.status === 'active' && rec.briefPath) {
          const res = this.deps.reconcileTopicBrief(rec.id)
          if (res.changed) anyReconciled = true
        }
      }
      if (anyReconciled) {
        this.deps.onTopicsChanged?.()
      }
    }

    let topics = this.deps.listTopics()
    if (!includeArchived) topics = topics.filter(t => t.status !== 'archived')
    if (workspace) {
      topics = topics.filter(
        t =>
          t.primaryWorkspace === workspace ||
          t.primaryWorkspace.startsWith(workspace + '/') ||
          t.linkedWorkspaces.some(w => w === workspace || w.startsWith(workspace + '/')),
      )
    }

    return jsonTextResult({
      topics: topics.map(t => ({
        id: t.id,
        title: t.title,
        ...(t.goal ? { goal: t.goal } : {}),
        primaryWorkspace: t.primaryWorkspace,
        linkedWorkspaces: t.linkedWorkspaces,
        ...(t.briefPath ? { briefPath: t.briefPath } : {}),
        status: t.status,
        pinned: t.pinned,
        ...computeTopicCounts(t),
        ...(t.lastAutoSyncAt !== undefined ? { lastAutoSyncAt: t.lastAutoSyncAt } : {}),
        ...(t.lastAutoSyncSummary ? { lastAutoSyncSummary: t.lastAutoSyncSummary } : {}),
        sessionIds: sessions.filter(s => s.topicId === t.id && !s.archived).map(s => s.id),
        updatedAt: t.updatedAt,
      })),
    })
  }

  private handleTopicRead(args: Record<string, unknown>): ControlToolCallResult {
    const topicId = asNonEmptyString(args.topicId)
    if (!topicId) return errorTextResult('topicId is required.')
    const initial = this.deps.getTopic(topicId)
    if (!initial) return errorTextResult(`Topic not found: ${topicId}`)

    if (initial.briefPath && this.deps.reconcileTopicBrief) {
      const syncRes = this.deps.reconcileTopicBrief(topicId)
      if (syncRes.changed) {
        this.deps.onTopicsChanged?.()
      }
    }
    const rec = this.deps.getTopic(topicId) ?? initial

    const includeDoneItems = args.includeDoneItems !== false
    const allowedRoots = this.deps.getWorkspaceRoots()
    const brief = rec.briefPath ? readContainedBriefContent(rec.briefPath, allowedRoots) : {}
    const sessions = this.deps
      .listSessions()
      .filter(s => s.topicId === rec.id && !s.archived)
      .map(s => ({
        id: s.id,
        title: s.title,
        engineId: s.engineId,
        cwd: s.cwd,
        state: s.state,
        updatedAt: s.updatedAt,
      }))

    const sortedDecisions = [...rec.decisions].sort((a, b) => b.updatedAt - a.updatedAt)
    const sortedItems = [...rec.items]
      .filter(it => includeDoneItems || it.status !== 'done')
      .sort(compareControlTopicItems)

    return jsonTextResult({
      topic: {
        id: rec.id,
        title: rec.title,
        ...(rec.goal ? { goal: rec.goal } : {}),
        primaryWorkspace: rec.primaryWorkspace,
        linkedWorkspaces: rec.linkedWorkspaces,
        ...(rec.briefPath ? { briefPath: rec.briefPath } : {}),
        status: rec.status,
        pinned: rec.pinned,
        ...computeTopicCounts(rec),
        ...(rec.lastAutoSyncAt !== undefined ? { lastAutoSyncAt: rec.lastAutoSyncAt } : {}),
        ...(rec.lastAutoSyncSummary ? { lastAutoSyncSummary: rec.lastAutoSyncSummary } : {}),
        updatedAt: rec.updatedAt,
      },
      decisions: sortedDecisions,
      items: sortedItems,
      links: [...rec.links],
      sessions,
      ...(brief.content !== undefined ? { briefContent: brief.content } : {}),
      ...(brief.truncated ? { briefTruncated: true } : {}),
    })
  }

  private handleTopicWrite(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): ControlToolCallResult {
    const allowedRoots = this.deps.getWorkspaceRoots()
    const existingId = asNonEmptyString(args.topicId)
    const rawBriefPath = asNonEmptyString(args.briefPath)
    const briefContent = typeof args.briefContent === 'string' ? args.briefContent : undefined

    const statusRaw = asNonEmptyString(args.status)
    if (statusRaw && !VALID_TOPIC_STATUSES.has(statusRaw as TopicStatus)) {
      return errorTextResult(`Invalid topic status: ${statusRaw}`)
    }

    const rawUpsertItems = Array.isArray(args.upsertItems) ? args.upsertItems.slice(0, 32) : []
    const deleteItemIds = asStringArray(args.deleteItemIds, 32)
    const rawUpsertDecisions = Array.isArray(args.upsertDecisions)
      ? args.upsertDecisions.slice(0, 16)
      : []
    const deleteDecisionIds = asStringArray(args.deleteDecisionIds, 16)
    const rawAddLinks = Array.isArray(args.addLinks) ? args.addLinks.slice(0, 16) : []

    if (rawUpsertItems.length > 0 && !this.deps.upsertTopicItem) {
      return errorTextResult('Structured topic item updates are not configured on this Hub.')
    }
    if (deleteItemIds.length > 0 && !this.deps.deleteTopicItem) {
      return errorTextResult('Structured topic item deletion is not configured on this Hub.')
    }
    if (rawUpsertDecisions.length > 0 && !this.deps.upsertTopicDecision) {
      return errorTextResult('Structured topic decision updates are not configured on this Hub.')
    }
    if (deleteDecisionIds.length > 0 && !this.deps.deleteTopicDecision) {
      return errorTextResult('Structured topic decision deletion is not configured on this Hub.')
    }

    // Validate structured item & decision payloads before performing disk writes
    for (const raw of rawUpsertItems) {
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
        return errorTextResult('Each entry in upsertItems must be an object.')
      }
      const obj = raw as Record<string, unknown>
      const itemStatus = asNonEmptyString(obj.status)
      if (itemStatus && !VALID_ITEM_STATUSES.has(itemStatus as TopicItemStatus)) {
        return errorTextResult(`Invalid item status: ${itemStatus}`)
      }
      const itemKind = asNonEmptyString(obj.kind)
      if (itemKind && !VALID_ITEM_KINDS.has(itemKind as TopicItemKind)) {
        return errorTextResult(`Invalid item kind: ${itemKind}`)
      }
      const itemPriority = asNonEmptyString(obj.priority)
      if (itemPriority && !VALID_ITEM_PRIORITIES.has(itemPriority as TopicItemPriority)) {
        return errorTextResult(`Invalid item priority: ${itemPriority}`)
      }
      if (!asNonEmptyString(obj.id) && !asNonEmptyString(obj.title)) {
        return errorTextResult('Each new item in upsertItems requires a non-empty title.')
      }
    }

    for (const raw of rawUpsertDecisions) {
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
        return errorTextResult('Each entry in upsertDecisions must be an object.')
      }
      const obj = raw as Record<string, unknown>
      const decStatus = asNonEmptyString(obj.status)
      if (decStatus && !VALID_DECISION_STATUSES.has(decStatus as TopicDecisionStatus)) {
        return errorTextResult(`Invalid decision status: ${decStatus}`)
      }
      if (!asNonEmptyString(obj.id) && (!asNonEmptyString(obj.title) || !asNonEmptyString(obj.summary))) {
        return errorTextResult('Each new decision in upsertDecisions requires both title and summary.')
      }
    }

    const parsedAddLinks: TopicExternalLink[] = []
    for (const raw of rawAddLinks) {
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) {
        return errorTextResult('Each entry in addLinks must be an object with label and url.')
      }
      const obj = raw as Record<string, unknown>
      const label = asNonEmptyString(obj.label)
      const url = asNonEmptyString(obj.url)
      if (!label || !url) {
        return errorTextResult('Each entry in addLinks requires both label and url.')
      }
      const kind = asNonEmptyString(obj.kind)
      parsedAddLinks.push({ label, url, ...(kind ? { kind } : {}) })
    }

    const existingBefore = existingId ? this.deps.getTopic(existingId) : undefined
    if (existingId && !existingBefore) {
      return errorTextResult(`Topic not found: ${existingId}`)
    }

    let resolvedBriefPath = rawBriefPath
    let writtenBriefPath: string | undefined

    // If briefContent is provided along with a path (or on an existing topic with briefPath), write it first
    // so TopicStore validation sees the file on disk.
    if (briefContent !== undefined) {
      const targetPath = rawBriefPath ?? existingBefore?.briefPath
      if (!targetPath) {
        return errorTextResult(
          'briefPath is required when writing briefContent to a topic without an existing brief file.',
        )
      }
      writtenBriefPath = writeContainedBriefFile(targetPath, briefContent, allowedRoots)
      resolvedBriefPath = writtenBriefPath
    }

    let topic: PersistedTopicRecord
    if (existingId && existingBefore) {
      const patch: {
        title?: string
        goal?: string
        briefPath?: string
        status?: TopicStatus
        pinned?: boolean
        links?: TopicExternalLink[]
      } = {}
      const nextTitle = asNonEmptyString(args.title)
      if (nextTitle) patch.title = nextTitle
      if (typeof args.goal === 'string') patch.goal = args.goal
      if (resolvedBriefPath && resolvedBriefPath !== existingBefore.briefPath) {
        patch.briefPath = resolvedBriefPath
      }
      if (statusRaw) patch.status = statusRaw as TopicStatus
      if (typeof args.pinned === 'boolean') patch.pinned = args.pinned
      if (parsedAddLinks.length > 0) {
        const mergedByUrl = new Map<string, TopicExternalLink>()
        for (const existingLink of existingBefore.links) {
          mergedByUrl.set(existingLink.url, existingLink)
        }
        for (const added of parsedAddLinks) {
          mergedByUrl.set(added.url, added)
        }
        patch.links = [...mergedByUrl.values()]
      }
      topic = Object.keys(patch).length > 0 ? this.deps.updateTopic(existingId, patch) : existingBefore
    } else {
      const title = asNonEmptyString(args.title)
      const primaryWorkspace = asNonEmptyString(args.primaryWorkspace)
      if (!title || !primaryWorkspace) {
        return errorTextResult('Creating a topic requires both title and primaryWorkspace.')
      }
      topic = this.deps.createTopic({
        title,
        primaryWorkspace,
        ...(asNonEmptyString(args.goal) ? { goal: asNonEmptyString(args.goal) } : {}),
        ...(args.linkedWorkspaces ? { linkedWorkspaces: asStringArray(args.linkedWorkspaces, 16) } : {}),
        ...(resolvedBriefPath ? { briefPath: resolvedBriefPath } : {}),
        ...(typeof args.pinned === 'boolean' ? { pinned: args.pinned } : {}),
      })
      if (parsedAddLinks.length > 0) {
        topic = this.deps.updateTopic(topic.id, { links: parsedAddLinks })
      }
    }

    // Reconcile written briefContent immediately BEFORE explicit structured mutations so that:
    // 1. briefSyncState captures the new content hash (preventing trailing fs.watch clobbering), and
    // 2. explicit structured upsertItems/deleteItemIds always take precedence over heuristic brief parsing.
    let briefReconcileSummary: string | undefined
    if (writtenBriefPath && this.deps.reconcileTopicBrief) {
      const syncRes = this.deps.reconcileTopicBrief(topic.id)
      if (syncRes.summary) briefReconcileSummary = syncRes.summary
      topic = this.deps.getTopic(topic.id) ?? topic
    }

    const callerMeta = this.deps.getSessionMeta(callerSessionId)
    const buildCallerEvidence = (note?: string): TopicEvidenceRef => ({
      sessionId: callerSessionId,
      ...(callerMeta?.title ? { sessionTitle: callerMeta.title } : {}),
      ts: Date.now(),
      ...(note ? { note: note.slice(0, 400) } : {}),
    })

    const upsertedItems: Array<{ id: string; title: string; status: TopicItemStatus; priority: TopicItemPriority }> = []
    const unlockedItemIdSet = new Set<string>()
    for (const raw of rawUpsertItems) {
      const obj = raw as Record<string, unknown>
      const itemId = asNonEmptyString(obj.id)
      const currentRecord = this.deps.getTopic(topic.id) ?? topic
      const existingItem = itemId ? currentRecord.items.find(it => it.id === itemId) : undefined
      if (itemId && !existingItem) {
        return errorTextResult(`Item not found in topic ${topic.id}: ${itemId}`)
      }
      const title = asNonEmptyString(obj.title) ?? existingItem?.title
      if (!title) {
        return errorTextResult('Item title is required.')
      }
      const nextStatus = asNonEmptyString(obj.status) as TopicItemStatus | undefined
      const evidenceNote = asNonEmptyString(obj.evidenceNote)
      const shouldAttachEvidence =
        Boolean(evidenceNote) ||
        (obj.attachCallerEvidence !== false &&
          (!existingItem || (nextStatus !== undefined && nextStatus !== existingItem.status)))
      const mergedEvidence = shouldAttachEvidence
        ? [...(existingItem?.evidence ?? []), buildCallerEvidence(evidenceNote)]
        : undefined

      const itemInput: TopicItemInput = {
        ...(itemId ? { id: itemId } : {}),
        title,
        ...(typeof obj.summary === 'string' ? { summary: obj.summary } : {}),
        ...(asNonEmptyString(obj.kind) ? { kind: asNonEmptyString(obj.kind) as TopicItemKind } : {}),
        ...(asNonEmptyString(obj.priority)
          ? { priority: asNonEmptyString(obj.priority) as TopicItemPriority }
          : {}),
        ...(nextStatus ? { status: nextStatus } : {}),
        ...(typeof obj.waitingFor === 'string' ? { waitingFor: obj.waitingFor } : {}),
        ...(Array.isArray(obj.blockedByIds)
          ? { blockedByIds: asStringArray(obj.blockedByIds, 32) }
          : {}),
        ...(typeof obj.acceptanceCriteria === 'string'
          ? { acceptanceCriteria: obj.acceptanceCriteria }
          : {}),
        ...(mergedEvidence ? { evidence: mergedEvidence } : {}),
      }

      const res = this.deps.upsertTopicItem!(topic.id, itemInput)
      topic = res.topic
      upsertedItems.push({
        id: res.item.id,
        title: res.item.title,
        status: res.item.status,
        priority: res.item.priority,
      })
      for (const uid of res.unlockedItemIds) unlockedItemIdSet.add(uid)
    }

    const deletedItemIds: string[] = []
    for (const itemId of deleteItemIds) {
      topic = this.deps.deleteTopicItem!(topic.id, itemId)
      deletedItemIds.push(itemId)
    }

    const upsertedDecisions: Array<{ id: string; title: string; status: TopicDecisionStatus }> = []
    for (const raw of rawUpsertDecisions) {
      const obj = raw as Record<string, unknown>
      const decId = asNonEmptyString(obj.id)
      const currentRecord = this.deps.getTopic(topic.id) ?? topic
      const existingDecision = decId
        ? currentRecord.decisions.find(d => d.id === decId)
        : undefined
      if (decId && !existingDecision) {
        return errorTextResult(`Decision not found in topic ${topic.id}: ${decId}`)
      }
      const title = asNonEmptyString(obj.title) ?? existingDecision?.title
      const summary =
        typeof obj.summary === 'string' && obj.summary.trim().length > 0
          ? obj.summary
          : existingDecision?.summary
      if (!title || !summary) {
        return errorTextResult('Decision title and summary are required.')
      }
      const nextStatus = asNonEmptyString(obj.status) as TopicDecisionStatus | undefined
      const evidenceNote = asNonEmptyString(obj.evidenceNote)
      const shouldAttachEvidence =
        Boolean(evidenceNote) ||
        (obj.attachCallerEvidence !== false &&
          (!existingDecision || (nextStatus !== undefined && nextStatus !== existingDecision.status)))
      const mergedEvidence = shouldAttachEvidence
        ? [...(existingDecision?.evidence ?? []), buildCallerEvidence(evidenceNote)]
        : undefined

      const decisionInput: TopicDecisionInput = {
        ...(decId ? { id: decId } : {}),
        title,
        summary,
        ...(nextStatus ? { status: nextStatus } : {}),
        ...(typeof obj.rationale === 'string' ? { rationale: obj.rationale } : {}),
        ...(typeof obj.supersededById === 'string' ? { supersededById: obj.supersededById } : {}),
        ...(mergedEvidence ? { evidence: mergedEvidence } : {}),
      }

      const res = this.deps.upsertTopicDecision!(topic.id, decisionInput)
      topic = res.topic
      upsertedDecisions.push({
        id: res.decision.id,
        title: res.decision.title,
        status: res.decision.status,
      })
    }

    const deletedDecisionIds: string[] = []
    for (const decId of deleteDecisionIds) {
      topic = this.deps.deleteTopicDecision!(topic.id, decId)
      deletedDecisionIds.push(decId)
    }

    const bound: string[] = []
    for (const sid of asStringArray(args.bindSessionIds, 32)) {
      this.deps.bindSessionToTopic(sid, topic.id)
      bound.push(sid)
    }
    const unbound: string[] = []
    for (const sid of asStringArray(args.unbindSessionIds, 32)) {
      this.deps.bindSessionToTopic(sid, undefined)
      unbound.push(sid)
    }
    this.deps.onTopicsChanged?.()

    const finalTopic = this.deps.getTopic(topic.id) ?? topic
    const unlockedItemIds = [...unlockedItemIdSet]

    return jsonTextResult({
      topic: {
        id: finalTopic.id,
        title: finalTopic.title,
        ...(finalTopic.goal ? { goal: finalTopic.goal } : {}),
        primaryWorkspace: finalTopic.primaryWorkspace,
        ...(finalTopic.briefPath ? { briefPath: finalTopic.briefPath } : {}),
        status: finalTopic.status,
        pinned: finalTopic.pinned,
        ...computeTopicCounts(finalTopic),
      },
      ...(writtenBriefPath ? { briefWrittenPath: writtenBriefPath } : {}),
      ...(briefReconcileSummary ? { briefReconcileSummary } : {}),
      ...(upsertedItems.length > 0 ? { upsertedItems } : {}),
      ...(unlockedItemIds.length > 0 ? { unlockedItemIds } : {}),
      ...(deletedItemIds.length > 0 ? { deletedItemIds } : {}),
      ...(upsertedDecisions.length > 0 ? { upsertedDecisions } : {}),
      ...(deletedDecisionIds.length > 0 ? { deletedDecisionIds } : {}),
      ...(parsedAddLinks.length > 0 ? { addedLinksCount: parsedAddLinks.length } : {}),
      ...(bound.length > 0 ? { boundSessionIds: bound } : {}),
      ...(unbound.length > 0 ? { unboundSessionIds: unbound } : {}),
    })
  }

  private async handleNotify(
    callerSessionId: string,
    args: Record<string, unknown>,
  ): Promise<ControlToolCallResult> {
    if (!this.deps.notifyUser) {
      return errorTextResult('Notification service is not configured on this Hub.')
    }
    const title = asNonEmptyString(args.title)?.slice(0, 120)
    const body = asNonEmptyString(args.body)?.slice(0, 800)
    if (!title || !body) {
      return errorTextResult('title and body are required.')
    }

    const now = Date.now()
    const recent = (this.notificationTimestampsBySession.get(callerSessionId) ?? []).filter(
      ts => now - ts < 60_000,
    )
    if (recent.length >= MAX_NOTIFICATIONS_PER_MINUTE) {
      return errorTextResult(
        `Notification rate limit exceeded (max ${MAX_NOTIFICATIONS_PER_MINUTE} per minute per session).`,
      )
    }
    recent.push(now)
    this.notificationTimestampsBySession.set(callerSessionId, recent)

    const targetSessionId = asNonEmptyString(args.sessionId) ?? callerSessionId
    const targetMeta = this.deps.getSessionMeta(targetSessionId)
    const urgency = args.urgency === 'high' ? 'high' : 'normal'
    const res = await this.deps.notifyUser({
      title,
      body,
      urgency,
      sessionId: targetSessionId,
      sessionTitle: targetMeta?.title,
      engineId: targetMeta?.engineId,
    })
    return jsonTextResult(res, !res.ok)
  }

  private notifyTargetTransition(
    targetSessionId: string,
    state: WatchEventKind,
    seq: number,
  ): void {
    // 1. Resolve matching synchronous waiters.
    for (const waiter of [...this.waiters.values()]) {
      if (!waiter.targetSessionIds.includes(targetSessionId)) continue
      if (!waiter.targetStates.has(state)) continue
      const baseline = waiter.baselineSeqByTarget.get(targetSessionId) ?? -1
      if (state === 'idle' && seq <= baseline) continue
      waiter.matchedSessionIds.add(targetSessionId)
      const satisfied =
        waiter.mode === 'all'
          ? waiter.matchedSessionIds.size === waiter.targetSessionIds.length
          : waiter.matchedSessionIds.size > 0
      if (satisfied) {
        waiter.resolve([...waiter.matchedSessionIds], false)
      }
    }

    // 2. Evaluate matching async watches.
    for (const watch of [...this.watches.values()]) {
      if (!watch.targetSessionIds.includes(targetSessionId)) continue
      if (!watch.events.has(state)) continue
      this.evaluateWatchForTarget(watch, targetSessionId, state, seq, false)
    }
  }

  private evaluateWatchForTarget(
    watch: ActiveWatch,
    targetSessionId: string,
    state: WatchEventKind,
    seq: number,
    allowSameSeqForUrgent: boolean,
  ): void {
    if (!this.watches.has(watch.id)) return
    const baseline = watch.baselineSeqByTarget.get(targetSessionId) ?? -1
    if (state === 'idle' && seq <= baseline) return
    if (!allowSameSeqForUrgent && state !== 'idle' && seq < baseline) return

    watch.matchedSessionIds.add(targetSessionId)

    if (watch.mode === 'any') {
      this.fireWatch(watch.id, state, [targetSessionId])
      return
    }
    if (watch.mode === 'all') {
      if (watch.matchedSessionIds.size >= watch.targetSessionIds.length) {
        this.fireWatch(watch.id, state, [...watch.matchedSessionIds])
      }
      return
    }
    // mode === 'each': notify once per target session; remove watch once all targets have fired.
    if (watch.notifiedSessionIds.has(targetSessionId)) return
    watch.notifiedSessionIds.add(targetSessionId)
    const remaining = watch.targetSessionIds.filter(id => !watch.notifiedSessionIds.has(id))
    const keepActive = remaining.length > 0
    this.fireWatch(watch.id, state, [targetSessionId], { keepActive })
  }

  private fireWatch(
    watchId: string,
    trigger: WatchEventKind | 'timer',
    matchedSessionIds: string[],
    opts?: { keepActive?: boolean },
  ): void {
    const watch = this.watches.get(watchId)
    if (!watch || this.stopped) return

    if (!opts?.keepActive) {
      if (watch.timer) clearTimeout(watch.timer)
      this.watches.delete(watchId)
    }

    const callerMeta = this.deps.getSessionMeta(watch.callerSessionId)
    if (!callerMeta || callerMeta.archived) {
      this.onSessionClosed(watch.callerSessionId)
      return
    }

    const usedWakeups = this.consecutiveAutoWakeupsBySession.get(watch.callerSessionId) ?? 0
    if (usedWakeups >= MAX_CONSECUTIVE_AUTO_WAKEUPS) {
      // Circuit breaker tripped — refuse runaway unattended self-looping.
      return
    }
    this.consecutiveAutoWakeupsBySession.set(watch.callerSessionId, usedWakeups + 1)

    const targetLines = (matchedSessionIds.length > 0 ? matchedSessionIds : watch.targetSessionIds).map(
      sid => {
        const status = this.buildCompactSessionStatus(sid)
        const snippet = status.lastAssistantSnippet ? ` — ${status.lastAssistantSnippet}` : ''
        const perm = status.pendingPermissionTitle ? ` [待审批: ${status.pendingPermissionTitle}]` : ''
        return `- ${status.title} (${status.sessionId}): state=${status.state}${perm}${snippet}`
      },
    )

    const wakeupPrompt = [
      `<lework_watch_event watch_id="${watch.id}" trigger="${trigger}">`,
      `备注：${watch.note}`,
      ...(targetLines.length > 0 ? ['目标会话快照：', ...targetLines] : []),
      `</lework_watch_event>`,
      '请根据上述触发事件快速判断是否需要调用 lework_session_read 读取详情、继续派发/跟进，或向用户简洁汇报结果。',
    ].join('\n')

    void this.deps
      .promptSession(watch.callerSessionId, wakeupPrompt, { source: 'watch_wakeup' })
      .catch(() => {
        // Session may have been closed or occupied by terminal; ignore wakeup failure cleanly.
      })
  }

  private buildCompactSessionStatus(sessionId: string): {
    sessionId: string
    title: string
    state: string
    lastSeq: number
    lastAssistantSnippet?: string
    pendingPermissionTitle?: string
  } {
    const meta = this.deps.getSessionMeta(sessionId)
    const snap = this.deps.getSessionSnapshot(sessionId, -1)
    const transcript = snap
      ? summarizeSessionTranscript(snap.events, { mode: 'tail', limit: 6, maxChars: 2400 })
      : null
    const snippet = snap ? extractLatestAssistantSnippet(snap.events, 260) : undefined
    const pendingPerm = transcript?.pendingPermissions[0]
    return {
      sessionId,
      title: meta?.title ?? sessionId,
      state: meta?.state ?? 'unknown',
      lastSeq: meta?.lastSeq ?? -1,
      ...(snippet ? { lastAssistantSnippet: snippet } : {}),
      ...(pendingPerm ? { pendingPermissionTitle: pendingPerm.title } : {}),
    }
  }

  private toWatchSummary(w: ActiveWatch): SessionWatchSummary {
    return {
      id: w.id,
      callerSessionId: w.callerSessionId,
      kind: w.kind,
      targetSessionIds: [...w.targetSessionIds],
      events: [...w.events],
      mode: w.mode,
      matchedSessionIds: [...w.matchedSessionIds],
      note: w.note,
      createdAt: w.createdAt,
      ...(w.firesAt !== undefined ? { firesAt: w.firesAt } : {}),
    }
  }
}
