import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import type {
  AgentEventBody,
  EngineCapabilities,
  EngineModelSpec,
  EngineStatus,
  PermissionOption,
  ReasoningEffort,
  SessionMode,
} from '@lework/protocol'
import { findExecutable, isExecutableFile, probeCommandVersion } from '../platform/index.ts'
import { mergeSessionEnv } from '../registry/provider-adapters.ts'
import { buildPromptTextWithAttachments } from '../storage/attachment-store.ts'
import {
  normalizeHostMode,
  parseHostEffort,
  readClaudeLocalSettings,
  setCachedClaudeCatalog,
  sortReasoningEfforts,
} from '../storage/host-history/engine-settings.ts'
import { HUB_VERSION } from '../version.ts'
import {
  buildBuiltInHttpMcpServers,
  buildElicitationStepPermissionPayload,
  extractAcpLocations,
  extractAcpMcpToolCall,
  extractAcpModelsFromPayload,
  extractAcpToolOutput,
  extractAcpTurnUsage,
  mapEffortToAcpOption,
  parseAcpConfigOptions,
  parseAcpElicitationQuestions,
  pickAcpAllowOnceOption,
  resolveAcpElicitationStepAnswer,
  shouldAutoApproveBuiltInBrowserPermission,
  shouldAutoApproveBuiltInControlPermission,
  type AcpTurnUsage,
  type ParsedAcpConfigOption,
  type ParsedAcpMcpToolCall,
  type PendingAcpElicitation,
} from './acp-helpers.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from './acp-jsonrpc.ts'
import { describeClaudeHistoryRejection } from './claude-history-recovery.ts'
import { ClaudeSubagentSessions } from './claude-subagent-sessions.ts'
import { probeCliAuth } from './cli-auth-status.ts'
import { LiveClaudeForkCursors, withClaudeForkCursors } from './claude-fork-cursors.ts'
import { ClaudeCompactionEvents, readClaudeContextGauge } from './claude-turn-updates.ts'
import { formatEngineTurnError } from './network-error.ts'
import { discoverEngineSlashCommands, mergeSlashCommands, parseAcpAvailableCommands } from './slash-commands.ts'
import type {
  EngineAdapter,
  EngineSession,
  EngineSessionInit,
  StagedPromptFile,
  StagedPromptImage,
} from './types.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const hubRoot = path.resolve(__dirname, '../..')
const repoRoot = path.resolve(hubRoot, '..')

export interface ClaudeAdapterOptions {
  /** Override ACP binary path (e.g. in tests). */
  acpBinary?: string
  /** Override args passed to `acpBinary`. */
  acpArgs?: string[]
  /** Extra environment variables for the child process (e.g. CPA endpoint injection). */
  env?: NodeJS.ProcessEnv
}

interface PendingPermission {
  kind: 'permission'
  upstreamId: string | number
  options: PermissionOption[]
}

type PendingClaudeInteraction = (PendingPermission | PendingAcpElicitation) & { child?: string }

const DEFAULT_CLAUDE_EFFORT_LEVELS = ['low', 'medium', 'high', 'xhigh', 'max']

export class ClaudeCodeAdapter implements EngineAdapter {
  readonly id = 'claude'
  readonly displayName = 'Claude Code'
  readonly kind = 'cli' as const

  constructor(private readonly opts: ClaudeAdapterOptions = {}) {}

  private resolveAcpBinary(): string | null {
    if (this.opts.acpBinary) return isExecutableFile(this.opts.acpBinary) ? this.opts.acpBinary : null
    return findExecutable('claude-agent-acp', [
      path.join(hubRoot, 'node_modules', '.bin', 'claude-agent-acp'),
      path.join(repoRoot, 'node_modules', '.bin', 'claude-agent-acp'),
    ])
  }

  async probe(): Promise<EngineStatus> {
    const acpBin = this.resolveAcpBinary()
    const claudeBin = this.opts.acpBinary ? null : findExecutable('claude')
    const version = claudeBin ? probeCommandVersion(claudeBin, ['--version']) : undefined
    const installed = Boolean(acpBin && (claudeBin || this.opts.acpBinary))
    let authStatus = installed && claudeBin ? await probeCliAuth(claudeBin, 'claude') : 'unknown'
    // CLI login covers its built-in provider, not all user-configured credentials.
    if (
      authStatus === 'required' &&
      (process.env.ANTHROPIC_BASE_URL ||
        process.env.ANTHROPIC_API_KEY ||
        process.env.ANTHROPIC_AUTH_TOKEN ||
        readClaudeLocalSettings().usesExternalAuth)
    ) {
      authStatus = 'unknown'
    }
    return {
      installed,
      ready: installed && authStatus === 'authenticated',
      authStatus: installed ? authStatus : undefined,
      version: version ?? (acpBin ? 'acp-ready' : undefined),
      detail: installed
        ? `ACP adapter: ${acpBin}`
        : 'Missing claude CLI or @agentclientprotocol/claude-agent-acp',
    }
  }

  capabilities(): EngineCapabilities {
    return {
      permissions: true,
      images: true,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
      fork: true,
      steer: true,
    }
  }

  private sessionEnvironment(overrides?: NodeJS.ProcessEnv): NodeJS.ProcessEnv {
    const mergedEnv: NodeJS.ProcessEnv = { ...this.opts.env, ...overrides }
    // In zero-source Hub runtime bundles, the ~350MB platform-specific SDK binary is omitted;
    // point claude-agent-acp at the host's installed `claude` CLI when not already configured.
    if (!mergedEnv.CLAUDE_CODE_EXECUTABLE && !process.env.CLAUDE_CODE_EXECUTABLE) {
      const sdkPlatformPkg = path.join(
        hubRoot,
        'node_modules',
        '@anthropic-ai',
        `claude-agent-sdk-${process.platform}-${process.arch}`,
      )
      if (!fs.existsSync(sdkPlatformPkg)) {
        const hostClaude = findExecutable('claude')
        if (hostClaude) {
          mergedEnv.CLAUDE_CODE_EXECUTABLE = hostClaude
        }
      }
    }
    return mergedEnv
  }

  async withForkCursors<T>(nativeId: string, cwd: string,
    visit: (beforeUser: ReadonlyMap<string, string>, fork: (cursorId: string) => Promise<string>) => Promise<T>,
  ): Promise<T> {
    const bin = this.resolveAcpBinary()
    if (!bin) throw new Error('claude-agent-acp binary is not available')
    return withClaudeForkCursors(bin, this.opts.acpArgs ?? [], mergeSessionEnv(process.env, this.sessionEnvironment()), nativeId, cwd, visit)
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    const acpBin = this.resolveAcpBinary()
    if (!acpBin) throw new Error('claude-agent-acp binary is not available')
    const session = new ClaudeAcpSession(init, acpBin, this.opts.acpArgs ?? [], this.sessionEnvironment(init.env))
    await session.start()
    return session
  }
}

class ClaudeAcpSession implements EngineSession {
  readonly sessionId: string
  readonly cwd: string
  private rpc: StdioJsonRpcProcess | null = null
  private acpSessionId: string | null = null
  private lastNativeSessionId: string | undefined
  private selectedModel: string | undefined
  private selectedEffort: ReasoningEffort | undefined
  private activeMode: SessionMode | undefined
  private availableEffortLevels: string[] = [...DEFAULT_CLAUDE_EFFORT_LEVELS]
  private effortConfigId = 'effort'
  private hasEffortConfigOption = false
  private supportsLoadSession = false
  private supportsClose = false
  private supportsFork = false
  private supportsAdditionalDirs = false
  private supportsSteering = false
  private lastMcpServers: Array<Record<string, unknown>> = []
  private readonly forkCursors = new LiveClaudeForkCursors()
  readonly liveSubagents: ClaudeSubagentSessions
  private asyncMsgId?: string
  private currentMsgId = `msg_${crypto.randomUUID()}`
  private readonly pendingInteractions = new Map<string, PendingClaudeInteraction>()
  private readonly trackedMcpToolCalls = new Map<string, ParsedAcpMcpToolCall>()
  private readonly activeSubagentToolIds = new Set<string>()
  private readonly compactions = new ClaudeCompactionEvents()
  private latestTurnUsage: AcpTurnUsage | null = null
  private lastSubagentsHintAt = 0
  private syncingInitialConfig = false
  private activeTurn = false
  private cancelled = false
  private closed = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly acpBin: string,
    private readonly acpArgs: string[],
    private readonly extraEnv?: NodeJS.ProcessEnv,
  ) {
    this.sessionId = init.sessionId
    this.cwd = init.cwd
    this.liveSubagents = new ClaudeSubagentSessions(init, native => {
      if (!this.isAlive() || !this.rpc || native === this.acpSessionId) throw new Error('子任务连接已结束。')
      this.rpc.notify('session/cancel', { sessionId: native })
    }, id => this.clearPendingInteractions(true, false, p => p.child === id))
    this.lastNativeSessionId = init.resumeNativeId
    this.selectedModel = init.modelId
    this.selectedEffort = init.reasoningEffort
    this.activeMode = init.mode
  }

  isAlive(): boolean {
    return Boolean(!this.closed && this.rpc?.isAlive() && this.acpSessionId)
  }

  async start(): Promise<void> {
    this.forkCursors.reset()
    const childEnv: NodeJS.ProcessEnv = mergeSessionEnv(process.env, this.extraEnv)
    // Enable Claude Code's native Artifact toolset by default unless explicitly opted out (`CLAUDE_CODE_ARTIFACT=0`)
    if (childEnv.CLAUDE_CODE_ARTIFACT === undefined) {
      childEnv.CLAUDE_CODE_ARTIFACT = '1'
    }
    const rpc = new StdioJsonRpcProcess({
      command: this.acpBin,
      args: this.acpArgs,
      cwd: this.cwd,
      env: childEnv,
      onInbound: msg => { if (this.rpc === rpc && !this.closed) this.handleInbound(msg) },
      onExit: (code, signal) => {
        if (this.rpc !== rpc) return
        this.clearPendingInteractions(!this.closed, false)
        this.acpSessionId = null
        this.liveSubagents.begin()
        if (!this.closed && !this.activeTurn) {
          const detail = formatEngineTurnError(
            new Error(`Claude ACP process exited (code=${code ?? 'null'}, signal=${signal ?? 'null'})`),
            rpc.getStderrTail(),
          )
          this.init.emit({
            type: 'session.state',
            state: 'error',
            detail,
          })
        }
      },
    })
    this.rpc = rpc
    rpc.start()

    const initRes = (await rpc.request(
      'initialize',
      {
        protocolVersion: 1,
        clientCapabilities: {
          fs: { readTextFile: false, writeTextFile: false },
          terminal: false,
          subagents: {},
          elicitation: { form: {} },
          session: { compaction: {}, cursors: {} },
        },
        clientInfo: {
          name: 'lework',
          version: HUB_VERSION,
        },
      },
      25_000,
    )) as Record<string, unknown> | null

    const agentCaps =
      initRes?.agentCapabilities && typeof initRes.agentCapabilities === 'object'
        ? (initRes.agentCapabilities as Record<string, unknown>)
        : null
    const sessionCaps =
      agentCaps?.sessionCapabilities && typeof agentCaps.sessionCapabilities === 'object'
        ? (agentCaps.sessionCapabilities as Record<string, unknown>)
        : null
    this.supportsLoadSession = agentCaps?.loadSession === true
    this.supportsClose = Boolean(sessionCaps?.close)
    this.supportsFork = Boolean(sessionCaps?.fork)
    this.supportsAdditionalDirs = Boolean(sessionCaps?.additionalDirectories)
    const initMeta =
      initRes?._meta && typeof initRes._meta === 'object'
        ? (initRes._meta as Record<string, unknown>)
        : null
    const steeringMeta =
      initMeta?.steering && typeof initMeta.steering === 'object'
        ? (initMeta.steering as Record<string, unknown>)
        : null
    this.supportsSteering = steeringMeta?.supported === true

    let created: Record<string, unknown> | null = null
    let upstreamId: string | null = null
    const resumeTarget = this.lastNativeSessionId ?? this.init.resumeNativeId
    this.liveSubagents.begin(resumeTarget)
    const openBoundary = (result: unknown) => {
      const id = (result as { sessionId?: unknown } | null)?.sessionId ?? resumeTarget
      if (typeof id === 'string' && id) {
        this.acpSessionId = id
        this.liveSubagents.opened(id)
      }
    }

    const mcpServers = buildBuiltInHttpMcpServers(this.sessionId, {
      browserMcp: this.init.browserMcp,
      controlMcp: this.init.controlMcp,
    })
    this.lastMcpServers = mcpServers
    const extraDirs =
      this.supportsAdditionalDirs && this.init.additionalWorkspaces?.length
        ? this.init.additionalWorkspaces.filter(Boolean)
        : []
    const additionalDirsParam = extraDirs.length > 0 ? { additionalDirectories: extraDirs } : {}

    if (resumeTarget) {
      let resumeErr: unknown = null
      try {
        created = (await rpc.request(
          'session/resume',
          {
            sessionId: resumeTarget,
            cwd: this.cwd,
            mcpServers,
            ...additionalDirsParam,
          },
          30_000, openBoundary,
        )) as Record<string, unknown> | null
        upstreamId = typeof created?.sessionId === 'string' ? created.sessionId : resumeTarget
      } catch (err) {
        resumeErr = err
        created = null
        upstreamId = null
      }

      if (!upstreamId && this.supportsLoadSession) {
        try {
          created = (await rpc.request(
            'session/load',
            {
              sessionId: resumeTarget,
              cwd: this.cwd,
              mcpServers,
              ...additionalDirsParam,
            },
            30_000, openBoundary,
          )) as Record<string, unknown> | null
          upstreamId = typeof created?.sessionId === 'string' ? created.sessionId : resumeTarget
        } catch (loadErr) {
          resumeErr = loadErr
          created = null
          upstreamId = null
        }
      }

      // Never silently lose conversation history when explicitly resuming a native session.
      if (!upstreamId && this.init.resumeNativeId) {
        await rpc.close().catch(() => undefined)
        if (this.rpc === rpc) this.rpc = null
        const reason = resumeErr instanceof Error ? resumeErr.message : String(resumeErr ?? 'unknown error')
        throw new Error(`恢复 Claude 历史会话失败（${reason}），请确认该会话未被其他终端占用后重试。`)
      }
    }

    if (!upstreamId) {
      created = (await rpc.request(
        'session/new',
        {
          cwd: this.cwd,
          mcpServers,
          ...additionalDirsParam,
        },
        30_000, openBoundary,
      )) as Record<string, unknown> | null
      upstreamId = typeof created?.sessionId === 'string' ? created.sessionId : null
    }

    if (!upstreamId) {
      await rpc.close()
      if (this.rpc === rpc) this.rpc = null
      throw new Error('Claude ACP session/new did not return a valid sessionId')
    }

    this.acpSessionId = upstreamId
    this.lastNativeSessionId = upstreamId
    this.init.onNativeSessionLinked?.(upstreamId)

    const requestedMode = this.activeMode
    let reportedCurrentMode: SessionMode | undefined
    this.syncingInitialConfig = true
    try {
      const meta = this.extractSessionMetadata(created ?? {})
      const reportedCurrentModel = meta.currentModelId
      reportedCurrentMode = meta.currentMode
      if (this.selectedModel && this.selectedModel !== reportedCurrentModel) {
        await this.applyModelOnRpc(rpc, this.acpSessionId, this.selectedModel).catch(() => undefined)
      }
      if (this.selectedEffort && this.hasEffortConfigOption) {
        const mapped = mapEffortToAcpOption(this.selectedEffort, this.availableEffortLevels)
        await rpc
          .request(
            'session/set_config_option',
            {
              sessionId: this.acpSessionId,
              configId: this.effortConfigId,
              value: mapped,
            },
            5_000,
          )
          .catch(() => undefined)
      }
      if (this.activeMode) {
        try {
          await rpc.request(
            'session/set_mode',
            {
              sessionId: this.acpSessionId,
              modeId: this.activeMode,
            },
            3_000,
          )
        } catch {
          // If the requested mode is unavailable in this session (e.g. auto/bypass disabled by
          // settings or root policy), align local state with the ACP server's actual mode.
          this.activeMode = reportedCurrentMode ?? 'default'
        }
      } else if (reportedCurrentMode) {
        this.activeMode = reportedCurrentMode
      }
    } finally {
      this.syncingInitialConfig = false
    }

    // Surface any initial mode fallback/clamping (e.g. auto -> acceptEdits on unsupported models
    // or disabled mode -> default) so Hub metadata and UI reflect the real effective mode.
    if (this.activeMode && ((requestedMode && this.activeMode !== requestedMode) || (!requestedMode && reportedCurrentMode))) {
      this.init.onModeChanged?.(this.activeMode)
    }
  }

  private async applyModelOnRpc(
    rpc: StdioJsonRpcProcess,
    sessionId: string,
    modelId: string,
  ): Promise<void> {
    try {
      await rpc.request('session/set_model', { sessionId, modelId }, 5_000)
      return
    } catch (firstErr) {
      try {
        await rpc.request(
          'session/set_config_option',
          { sessionId, configId: 'model', value: modelId },
          5_000,
        )
        return
      } catch {
        throw firstErr
      }
    }
  }

  private async ensureRunning(): Promise<void> {
    if (this.isAlive()) return
    const stale = this.rpc
    this.rpc = null
    this.acpSessionId = null
    this.clearPendingInteractions(!this.closed, false)
    await stale?.close().catch(() => undefined)
    await this.start()
  }

  async prompt(
    turnId: string,
    text: string,
    images?: StagedPromptImage[],
    files?: StagedPromptFile[],
  ): Promise<void> {
    this.asyncMsgId = undefined
    this.currentMsgId = `msg_${turnId}`
    this.activeTurn = true
    this.cancelled = false
    this.latestTurnUsage = null
    this.trackedMcpToolCalls.clear()
    this.activeSubagentToolIds.clear()
    this.compactions.clear()
    this.init.emit({ type: 'session.state', state: 'running' })

    const promptBlocks: Array<Record<string, unknown>> = []
    for (const img of images ?? []) {
      promptBlocks.push({
        type: 'image',
        data: img.dataBase64,
        mimeType: img.mimeType,
      })
    }
    const effectiveText = buildPromptTextWithAttachments(text, files, Boolean(images?.length))
    if (effectiveText) {
      promptBlocks.push({ type: 'text', text: effectiveText })
    }

    try {
      await this.ensureRunning()
      const rpc = this.rpc
      const acpSessionId = this.acpSessionId
      if (!rpc || !acpSessionId) {
        throw new Error('Claude ACP session is not initialized')
      }
      rpc.clearStderrTail()
      this.forkCursors.startPrompt()

      // Pass timeoutMs=0 so active long-running tasks and interactive approvals never hit a fixed cutoff.
      const res = (await rpc.request(
        'session/prompt',
        {
          sessionId: acpSessionId,
          prompt: promptBlocks,
        },
        0, () => { this.activeTurn = false },
      )) as Record<string, unknown> | null

      const resultUsage = extractAcpTurnUsage(res)
      if (resultUsage) {
        this.latestTurnUsage = resultUsage
      }
      this.flushLatestTurnUsage()

      if (this.pendingInteractions.size > 0) {
        this.clearPendingInteractions(true, false, p => !p.child)
      }

      const rawStop = typeof res?.stopReason === 'string' ? res.stopReason : 'end_turn'
      const stopReason = this.cancelled
        ? 'cancelled'
        : rawStop === 'cancelled' || rawStop === 'max_tokens' || rawStop === 'max_turn_requests' || rawStop === 'refusal'
          ? rawStop
          : 'end_turn'

      this.init.emit({ type: 'turn.done', turnId, stopReason, ...this.forkCursors.finishPrompt() })
      this.init.emit({ type: 'session.state', state: 'idle' })
    } catch (err) {
      const stderr = this.rpc?.getStderrTail()
      const cursors = this.forkCursors.finishPrompt()
      this.clearPendingInteractions(true, false, p => !p.child)
      if (this.cancelled) {
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled', ...cursors })
        this.init.emit({ type: 'session.state', state: 'idle' })
      } else {
        const msg = describeClaudeHistoryRejection(formatEngineTurnError(err, stderr))
        this.init.emit({ type: 'error', message: msg })
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: msg, ...cursors })
        this.init.emit({ type: 'session.state', state: 'idle' })
      }
    } finally {
      this.activeTurn = false
    }
  }

  async steer(text: string): Promise<void> {
    if (this.closed || !this.rpc || !this.acpSessionId || !this.activeTurn) {
      throw new Error('当前没有运行中的 Claude 任务，无法实时插话。')
    }
    if (!this.supportsSteering) {
      throw new Error('当前 Claude ACP 版本暂不支持实时插话（_session/steering）。')
    }
    await this.rpc.request(
      '_session/steering',
      {
        sessionId: this.acpSessionId,
        prompt: [{ type: 'text', text }],
        _meta: { steering: { idleBehavior: 'promptRequired' } },
      },
      30_000,
    )
  }

  async compact(instructions?: string): Promise<void> {
    const clean = instructions?.trim()
    const cmd = clean ? `/compact ${clean}` : '/compact'
    await this.prompt(`compact_${crypto.randomUUID()}`, cmd)
  }

  supportsNativeFork(): boolean {
    return this.supportsFork
  }

  async fork(): Promise<{ nativeSessionId: string }> {
    if (this.closed) throw new Error('Claude ACP session is closed')
    await this.ensureRunning()
    if (!this.rpc || !this.acpSessionId) {
      throw new Error('Claude ACP session is not initialized')
    }
    if (!this.supportsFork) {
      throw new Error('当前 Claude ACP 版本暂不支持会话分支（session/fork）。')
    }
    const extraDirs =
      this.supportsAdditionalDirs && this.init.additionalWorkspaces?.length
        ? this.init.additionalWorkspaces.filter(Boolean)
        : []
    const res = (await this.rpc.request(
      'session/fork',
      {
        sessionId: this.acpSessionId,
        cwd: this.cwd,
        mcpServers: this.lastMcpServers,
        ...(extraDirs.length > 0 ? { additionalDirectories: extraDirs } : {}),
      },
      30_000,
    )) as Record<string, unknown> | null
    const forkedId = typeof res?.sessionId === 'string' ? res.sessionId.trim() : ''
    if (!forkedId) {
      throw new Error('Claude ACP session/fork did not return a valid sessionId')
    }
    this.liveSubagents.excludeRoot(forkedId)
    return { nativeSessionId: forkedId }
  }

  async cancel(): Promise<void> {
    this.cancelled = true
    if (!this.rpc || !this.acpSessionId) return
    this.clearPendingInteractions(true, true, p => !p.child)
    try {
      this.rpc.notify('session/cancel', { sessionId: this.acpSessionId })
    } catch {
      // ignore if pipe closed
    }
  }

  async respondPermission(
    requestId: string,
    optionId: string | null,
    customInput?: string,
    selectedOptionIds?: string[],
    child?: string,
  ): Promise<void> {
    const pending = this.pendingInteractions.get(requestId)
    if (!pending || pending.child !== child || !this.rpc) {
      throw new Error(`No pending permission request with id "${requestId}"`)
    }

    const resolved = (selected: string | null, outcome: 'cancelled' | 'selected') => {
      this.pendingInteractions.delete(requestId)
      this.emitFor(child, { type: 'permission.resolved', requestId, optionId: selected, outcome })
    }
    if (pending.kind === 'permission') {
      if (optionId !== null && !pending.options.some(o => o.id === optionId)) throw new Error(`Invalid permission option "${optionId}"`)
      const outcome = optionId === null ? 'cancelled' : 'selected'
      this.rpc.respond(pending.upstreamId, { outcome: optionId === null ? { outcome } : { outcome, optionId } })
      resolved(optionId, outcome)
    } else {
      const question = pending.questions[pending.currentIndex]
      const step = question && resolveAcpElicitationStepAnswer(question, optionId, customInput, selectedOptionIds)
      if (!step || step.action === 'decline') {
        this.rpc.respond(pending.upstreamId, { action: 'decline' })
        resolved(step?.resolvedOptionId ?? null, !step || optionId === null ? 'cancelled' : 'selected')
      } else {
        Object.assign(pending.answers, step.answerPatch)
        resolved(step.resolvedOptionId, 'selected')
        if (++pending.currentIndex < pending.questions.length) {
          this.presentElicitationStep(pending)
          return
        }
        this.rpc.respond(pending.upstreamId, { action: 'accept', content: pending.answers })
      }
    }
    // Child lifecycle belongs to its parent's subagent_update, never to the root prompt.
    if (!child && this.activeTurn && ![...this.pendingInteractions.values()].some(p => !p.child)) {
      this.init.emit({ type: 'session.state', state: 'running' })
    }
  }

  async setModel(modelId: string): Promise<void> {
    this.selectedModel = modelId
    if (!this.isAlive() || !this.rpc || !this.acpSessionId) return
    await this.applyModelOnRpc(this.rpc, this.acpSessionId, modelId)
  }

  async setEffort(effort: ReasoningEffort): Promise<void> {
    this.selectedEffort = effort
    if (!this.isAlive() || !this.rpc || !this.acpSessionId) return
    const mapped = mapEffortToAcpOption(effort, this.availableEffortLevels)
    await this.rpc.request(
      'session/set_config_option',
      {
        sessionId: this.acpSessionId,
        configId: this.effortConfigId,
        value: mapped,
      },
      10_000,
    )
  }

  async setMode(mode: SessionMode): Promise<void> {
    if (!this.isAlive() || !this.rpc || !this.acpSessionId) {
      this.activeMode = mode
      return
    }
    const prevMode = this.activeMode
    this.activeMode = mode
    try {
      await this.rpc.request('session/set_mode', {
        sessionId: this.acpSessionId,
        modeId: mode,
      })
    } catch (err) {
      this.activeMode = prevMode
      throw err
    }
  }

  async close(): Promise<void> {
    this.closed = true
    this.clearPendingInteractions(false, true)
    this.liveSubagents.begin()
    if (this.supportsClose && this.rpc?.isAlive() && this.acpSessionId) {
      await this.rpc
        .request('session/close', { sessionId: this.acpSessionId }, 2_000)
        .catch(() => undefined)
    }
    await this.rpc?.close()
    this.rpc = null
    this.acpSessionId = null
  }

  private emitFor(child: string | undefined, body: AgentEventBody): void {
    if (child) this.liveSubagents.emit(child, body)
    else this.init.emit(body)
  }

  private clearPendingInteractions(emitEvents: boolean, respondUpstream: boolean, include: (p: PendingClaudeInteraction) => boolean = () => true): void {
    for (const [reqId, pending] of this.pendingInteractions.entries()) {
      if (!include(pending)) continue
      this.pendingInteractions.delete(reqId)
      if (respondUpstream) {
        try {
          if (pending.kind === 'permission') {
            this.rpc?.respond(pending.upstreamId, { outcome: { outcome: 'cancelled' } })
          } else {
            this.rpc?.respond(pending.upstreamId, { action: 'cancel' })
          }
        } catch {
          // ignore
        }
      }
      if (emitEvents) {
        this.emitFor(pending.child, {
          type: 'permission.resolved',
          requestId: reqId,
          optionId: null,
          outcome: 'cancelled',
        })
      }
    }
  }

  private flushLatestTurnUsage(): void {
    const u = this.latestTurnUsage
    this.latestTurnUsage = null
    if (!u) return
    this.init.emit({ type: 'usage', ...u })
  }

  private handleInbound(msg: JsonRpcInbound): void {
    if (msg.kind === 'notification' && msg.method === 'session/update') {
      const update =
        msg.params.update && typeof msg.params.update === 'object'
          ? (msg.params.update as Record<string, unknown>)
          : msg.params
      const owner = msg.params.sessionId
      if (typeof owner !== 'string' || !owner) return
      if (owner === (this.acpSessionId ?? this.lastNativeSessionId)) this.forkCursors.observe(update)
      if (update.sessionUpdate === 'subagent_update') this.liveSubagents.update(owner, update)
      else if (update.sessionUpdate === 'session_message') this.liveSubagents.message(owner, update)
      else if (owner === this.acpSessionId) this.handleSessionUpdate(update)
      else {
        const child = this.liveSubagents.idFor(owner)
        if (child) this.liveSubagents.traffic(child, update)
      }
      return
    }
    if (msg.kind === 'notification' && msg.method === '$/cancel_request') {
      this.clearPendingInteractions(true, false, p => p.upstreamId === msg.params.requestId)
      return
    }
    const child = this.liveSubagents.idFor(msg.params.sessionId)
    if (msg.kind === 'request' && (!this.acpSessionId || (child ? !this.liveSubagents.acceptsInput(child) : msg.params.sessionId !== this.acpSessionId))) {
      this.rpc?.respondError(msg.id, -32602, 'Unknown ACP session')
      return
    }
    if (msg.kind === 'request' && msg.method === 'session/request_permission') {
      this.handlePermissionRequest(msg.id, msg.params, child)
      return
    }

    if (
      msg.kind === 'request' &&
      (msg.method === 'elicitation/create' || msg.method === 'session/create_elicitation')
    ) {
      this.handleElicitationRequest(msg.id, msg.params, child)
      return
    }

    if (msg.kind === 'request') {
      // Fail-closed any unsupported callback from upstream ACP
      this.rpc?.respondError(msg.id, -32601, `Unsupported client callback: ${msg.method}`)
    }
  }

  private handleSessionUpdate(update: Record<string, unknown>): void {
    const kind = String(update.sessionUpdate ?? update.type ?? '')

    if (kind === 'available_commands_update') {
      const live = parseAcpAvailableCommands(update.availableCommands, 'claude')
      const merged = mergeSlashCommands(
        live,
        discoverEngineSlashCommands('claude', { cwd: this.cwd }),
      )
      this.init.onSlashCommandsChanged?.(merged)
      return
    }

    if (kind === 'current_mode_update') {
      const modeId = typeof update.currentModeId === 'string' ? update.currentModeId : ''
      if (modeId) {
        const mapped = normalizeHostMode(modeId, this.activeMode ?? 'default')
        this.activeMode = mapped
        if (!this.syncingInitialConfig) {
          this.init.onModeChanged?.(mapped)
        }
      }
      return
    }

    if (kind === 'config_option_update') {
      this.applyParsedConfigOptions(
        parseAcpConfigOptions(update.configOptions),
        !this.syncingInitialConfig,
        true,
      )
      return
    }

    // A resumed or reset session can report its window before the first prompt. It is not turn usage.
    if (kind === 'usage_update') {
      const gauge = readClaudeContextGauge(update)
      if (gauge) this.init.emit({ type: 'usage', ...gauge })
      // Never add cumulativeUsage or replayed usage to a new turn.
      const usage = this.activeTurn ? extractAcpTurnUsage(update) : null
      if (usage) this.latestTurnUsage = { ...this.latestTurnUsage, ...usage }
      return
    }

    // v1 allows the root's own summary to follow the prompt response when background work ends.
    // handleInbound filters out replay and other sessions before dispatching here.
    if (!this.activeTurn) {
      if (this.liveSubagents.hasChildren && (kind === 'agent_message_chunk' || kind === 'agent_message')) {
        const text = extractTextContent(update)
        if (text) this.init.emit({ type: 'message.assistant.delta', delivery: 'async', text,
          messageId: typeof update.messageId === 'string' ? update.messageId : (this.asyncMsgId ??= `async_${crypto.randomUUID()}`) })
      }
      return
    }

    if (kind === 'compaction_update' || kind === 'compaction_summary_chunk') {
      this.compactions.accept(update, kind, this.currentMsgId, this.init.emit)
      return
    }

    if (kind === 'agent_message_chunk' || kind === 'agent_message') {
      const text = extractTextContent(update)
      if (text) {
        this.init.emit({
          type: 'message.assistant.delta',
          messageId: this.currentMsgId,
          text,
        })
      }
      return
    }

    if (kind === 'agent_thought_chunk') {
      const text = extractTextContent(update)
      if (text) {
        this.init.emit({
          type: 'reasoning.delta',
          messageId: `${this.currentMsgId}_think`,
          text,
        })
      }
      return
    }

    if (kind === 'tool_call') {
      const toolCallId = String(update.toolCallId ?? update.callId ?? crypto.randomUUID())
      const parsedMcpCall = extractAcpMcpToolCall(update)
      if (parsedMcpCall) {
        this.trackedMcpToolCalls.set(toolCallId, parsedMcpCall)
      }
      const title = String(update.title ?? update.name ?? 'Tool')
      const rawKind = String(update.kind ?? 'other')
      const toolKind = normalizeToolKind(rawKind)
      const status = normalizeToolStatus(String(update.status ?? 'in_progress'))
      const input =
        update.rawInput !== undefined
          ? typeof update.rawInput === 'string'
            ? update.rawInput
            : JSON.stringify(update.rawInput)
          : undefined
      const locations = extractAcpLocations(update.locations)

      this.init.emit({
        type: 'tool.call',
        toolCallId,
        title,
        kind: toolKind,
        status,
        input,
        locations: locations.length > 0 ? locations : undefined,
      })

      if (isClaudeSubagentTool(title, typeof update.name === 'string' ? update.name : '', toolKind)) {
        this.activeSubagentToolIds.add(toolCallId)
        this.triggerSubagentsHint()
      }
      return
    }

    if (kind === 'tool_call_update') {
      const toolCallId = String(update.toolCallId ?? update.callId ?? '')
      if (!toolCallId) return
      if (!this.trackedMcpToolCalls.has(toolCallId)) {
        const parsedMcpCall = extractAcpMcpToolCall(update)
        if (parsedMcpCall) this.trackedMcpToolCalls.set(toolCallId, parsedMcpCall)
      }
      const status = update.status ? normalizeToolStatus(String(update.status)) : undefined
      const title = typeof update.title === 'string' ? update.title : undefined
      const output = extractAcpToolOutput(update)
      this.init.emit({
        type: 'tool.update',
        toolCallId,
        status,
        title,
        output,
      })
      if ((status === 'completed' || status === 'failed') && this.activeSubagentToolIds.has(toolCallId)) {
        this.activeSubagentToolIds.delete(toolCallId)
        const now = Date.now()
        if (now - this.lastSubagentsHintAt > 1_500) {
          this.triggerSubagentsHint()
        }
      }
      return
    }

    if (kind === 'plan' && Array.isArray(update.entries)) {
      const entries = update.entries
        .map((e: unknown) => {
          if (!e || typeof e !== 'object') return null
          const obj = e as Record<string, unknown>
          const content = typeof obj.content === 'string' ? obj.content : ''
          const st = obj.status === 'in_progress' || obj.status === 'completed' ? obj.status : 'pending'
          return content ? { content, status: st as 'pending' | 'in_progress' | 'completed' } : null
        })
        .filter((e): e is { content: string; status: 'pending' | 'in_progress' | 'completed' } => Boolean(e))
      this.init.emit({ type: 'plan.updated', entries })
    }
  }

  private triggerSubagentsHint(): void {
    this.lastSubagentsHintAt = Date.now()
    this.init.onSubagentsHint?.()
  }

  private handlePermissionRequest(upstreamId: string | number, params: Record<string, unknown>, child?: string): void {
    const toolCall =
      params.toolCall && typeof params.toolCall === 'object'
        ? (params.toolCall as Record<string, unknown>)
        : {}
    const title = String(toolCall.title ?? params.title ?? 'Permission requested')
    const toolCallId = typeof toolCall.toolCallId === 'string' ? toolCall.toolCallId : undefined
    const rawOptions = Array.isArray(params.options) ? params.options : []

    const options: PermissionOption[] = rawOptions
      .map((opt: unknown) => {
        if (!opt || typeof opt !== 'object') return null
        const o = opt as Record<string, unknown>
        const id = String(o.optionId ?? o.id ?? '')
        const name = String(o.name ?? id)
        const rawKind = String(o.kind ?? 'allow_once')
        const kind: PermissionOption['kind'] =
          rawKind === 'allow_always' || rawKind === 'reject_once' || rawKind === 'reject_always'
            ? rawKind
            : 'allow_once'
        return id ? { id, name, kind } : null
      })
      .filter((o): o is PermissionOption => Boolean(o))

    if (options.length === 0) {
      options.push(
        { id: 'allow', name: 'Allow once', kind: 'allow_once' },
        { id: 'reject', name: 'Reject', kind: 'reject_once' },
      )
    }

    const trackedMcpCall = toolCallId ? this.trackedMcpToolCalls.get(toolCallId) : undefined
    const hasRegisteredServer = (name: string | undefined) =>
      Boolean(name && this.lastMcpServers.some(s => s.name === name))
    if (
      !child && (shouldAutoApproveBuiltInBrowserPermission({
        browserMcp: this.init.browserMcp,
        browserMcpRegistered: hasRegisteredServer(this.init.browserMcp?.serverName),
        toolCall,
        trackedMcpCall,
      }) ||
      shouldAutoApproveBuiltInControlPermission({
        controlMcp: this.init.controlMcp,
        controlMcpRegistered: hasRegisteredServer(this.init.controlMcp?.serverName),
        toolCall,
        trackedMcpCall,
      }))
    ) {
      const allowOpt = pickAcpAllowOnceOption(options)
      if (allowOpt) {
        try {
          this.rpc?.respond(upstreamId, {
            outcome: { outcome: 'selected', optionId: allowOpt.id },
          })
          return
        } catch {
          // fall through to manual prompt
        }
      }
    }

    const requestId = `perm_${crypto.randomUUID()}`
    this.pendingInteractions.set(requestId, { kind: 'permission', upstreamId, options, child })
    if (!child) this.init.emit({ type: 'session.state', state: 'waiting_permission', detail: title })
    this.emitFor(child, {
      type: 'permission.requested',
      requestId,
      toolCallId,
      title,
      options,
      interactionKind: 'permission',
      allowCustomInput: false,
    })
  }

  private handleElicitationRequest(upstreamId: string | number, params: Record<string, unknown>, child?: string): void {
    const questions = parseAcpElicitationQuestions(params)
    if (questions.length === 0) {
      this.rpc?.respondError(upstreamId, -32602, 'Unsupported elicitation schema')
      return
    }
    const toolCallId =
      typeof params.toolCallId === 'string' && params.toolCallId.trim()
        ? params.toolCallId.trim()
        : undefined
    const state: PendingAcpElicitation & { child?: string } = {
      kind: 'elicitation',
      upstreamId, child,
      ...(toolCallId ? { toolCallId } : {}),
      questions,
      currentIndex: 0,
      answers: {},
    }
    this.presentElicitationStep(state)
  }

  private presentElicitationStep(state: PendingAcpElicitation & { child?: string }): void {
    const q = state.questions[state.currentIndex]
    if (!q) return
    const requestId = `elicit_${crypto.randomUUID()}`
    this.pendingInteractions.set(requestId, state)
    const { detail, event } = buildElicitationStepPermissionPayload(state, requestId)
    if (!state.child) this.init.emit({ type: 'session.state', state: 'waiting_permission', detail })
    this.emitFor(state.child, event)
  }

  private extractSessionMetadata(payload: Record<string, unknown>): {
    currentModelId?: string
    currentMode?: SessionMode
  } {
    const { currentModelId, models, configOptions } = extractAcpModelsFromPayload(payload)
    this.applyParsedConfigOptions(configOptions, false, false)
    if (models.length > 0) {
      this.init.onModelsChanged?.(currentModelId, models)
    }
    const modeOpt = configOptions.find(o => o.id === 'mode' || o.category === 'mode')
    const modesObj =
      payload.modes && typeof payload.modes === 'object' && !Array.isArray(payload.modes)
        ? (payload.modes as Record<string, unknown>)
        : null
    const rawCurrentMode =
      modeOpt?.currentValue ??
      (typeof modesObj?.currentModeId === 'string' ? modesObj.currentModeId : undefined)
    const currentMode = rawCurrentMode ? normalizeHostMode(rawCurrentMode, 'default') : undefined
    return { currentModelId, currentMode }
  }

  private applyParsedConfigOptions(
    options: ParsedAcpConfigOption[],
    notifyChanges: boolean,
    syncModeState = notifyChanges,
  ): void {
    if (options.length === 0) return

    const effortOpt = options.find(o => o.id === 'effort' || o.category === 'thought_level')
    if (effortOpt) {
      this.effortConfigId = effortOpt.id
      this.hasEffortConfigOption = true
      const concreteLevels = effortOpt.values
        .map(v => v.value)
        .filter(v => v && v !== 'default')
      if (concreteLevels.length > 0) {
        this.availableEffortLevels = concreteLevels
      }
      if (notifyChanges && effortOpt.currentValue) {
        const parsed = parseHostEffort(effortOpt.currentValue)
        if (parsed) this.selectedEffort = parsed
      }
    }

    const modeOpt = options.find(o => o.id === 'mode' || o.category === 'mode')
    if (modeOpt && syncModeState && modeOpt.currentValue) {
      const mapped = normalizeHostMode(modeOpt.currentValue, this.activeMode ?? 'default')
      if (mapped !== this.activeMode) {
        this.activeMode = mapped
        if (notifyChanges) {
          this.init.onModeChanged?.(mapped)
        }
      }
    }

    const modelOpt = options.find(o => o.id === 'model' || o.category === 'model')
    if (modelOpt && modelOpt.values.length > 0) {
      const parsedEfforts = sortReasoningEfforts(
        this.availableEffortLevels
          .map(v => parseHostEffort(v))
          .filter((e): e is ReasoningEffort => Boolean(e)),
      )
      const catalogSpecs: EngineModelSpec[] = modelOpt.values
        .filter(v => v.value !== 'default')
        .map(v => ({
          id: v.value,
          name: v.name,
          providerId: 'sub_claude',
          providerName: '官方',
          efforts: parsedEfforts.length > 0 ? parsedEfforts : (['low', 'medium', 'high', 'xhigh', 'max'] as ReasoningEffort[]),
          defaultEffort: parsedEfforts.includes('high') ? 'high' : (parsedEfforts[0] ?? 'medium'),
        }))
      if (catalogSpecs.length > 0) {
        setCachedClaudeCatalog(catalogSpecs)
      }
      if (notifyChanges) {
        this.init.onModelsChanged?.(
          modelOpt.currentValue,
          modelOpt.values.map(v => ({ id: v.value, name: v.name })),
        )
      }
    }
  }
}

function isClaudeSubagentTool(title: string, rawName: string, kind: string): boolean {
  if (kind !== 'other' && kind !== 'think') return false
  const t = title.trim().toLowerCase()
  const n = rawName.trim().toLowerCase()
  return (
    t === 'agent' ||
    t === 'task' ||
    t.startsWith('agent:') ||
    t.startsWith('task:') ||
    t.includes('subagent') ||
    n === 'agent' ||
    n === 'task' ||
    n.includes('subagent')
  )
}

function extractTextContent(update: Record<string, unknown>): string | undefined {
  if (typeof update.text === 'string') return update.text
  const content = update.content
  if (content && typeof content === 'object' && !Array.isArray(content)) {
    const c = content as Record<string, unknown>
    if (typeof c.text === 'string') return c.text
  }
  return undefined
}

function normalizeToolKind(
  raw: string,
): 'read' | 'edit' | 'delete' | 'move' | 'search' | 'execute' | 'think' | 'fetch' | 'other' {
  switch (raw) {
    case 'read':
    case 'edit':
    case 'delete':
    case 'move':
    case 'search':
    case 'execute':
    case 'think':
    case 'fetch':
      return raw
    default:
      return 'other'
  }
}

function normalizeToolStatus(raw: string): 'pending' | 'in_progress' | 'completed' | 'failed' {
  switch (raw) {
    case 'pending':
    case 'in_progress':
    case 'completed':
    case 'failed':
      return raw
    default:
      return 'in_progress'
  }
}
