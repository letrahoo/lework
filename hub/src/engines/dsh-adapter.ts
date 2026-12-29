import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import type {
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
  setCachedDshCatalog,
  sortReasoningEfforts,
} from '../storage/host-history/engine-settings.ts'
import { parsePlanEntriesFromRaw } from '../storage/host-history/plan-steps.ts'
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
  type ParsedAcpConfigOptionValue,
  type ParsedAcpMcpToolCall,
  type PendingAcpElicitation,
} from './acp-helpers.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from './acp-jsonrpc.ts'
import { formatEngineTurnError } from './network-error.ts'
import { discoverEngineSlashCommands, mergeSlashCommands, parseAcpAvailableCommands } from './slash-commands.ts'
import type {
  EngineAdapter,
  EngineSession,
  EngineSessionInit,
  StagedPromptFile,
  StagedPromptImage,
} from './types.ts'

export interface DshAdapterOptions {
  /** Override `dsh` binary path (e.g. in tests). */
  binary?: string
  /** Override args passed to `dsh` (defaults to `['--profile', 'acp']`). */
  args?: string[]
  /** Override home directory for `.dsh` credentials probing in tests. */
  homeDir?: string
  /** Extra environment variables for the child process. */
  env?: NodeJS.ProcessEnv
}

interface PendingPermission {
  kind: 'permission'
  upstreamId: string | number
  options: PermissionOption[]
}

type PendingDshInteraction = PendingPermission | PendingAcpElicitation

const DEFAULT_DSH_EFFORT_LEVELS = ['off', 'low', 'high', 'max']

function resolveDshHomeDir(optsHome?: string, env?: NodeJS.ProcessEnv): string {
  const fromEnv = env?.DSH_HOME?.trim() || process.env.DSH_HOME?.trim()
  if (fromEnv) return fromEnv
  const home = optsHome ?? env?.HOME?.trim() ?? process.env.HOME?.trim() ?? os.homedir()
  return path.join(home, '.dsh')
}

function probeDshAuthStatus(dshHome: string, env?: NodeJS.ProcessEnv): 'authenticated' | 'required' | 'unknown' {
  if (env?.DEEPSEEK_API_KEY?.trim() || process.env.DEEPSEEK_API_KEY?.trim()) {
    return 'authenticated'
  }
  const credPath = path.join(dshHome, '.credentials.yaml')
  try {
    if (!fs.existsSync(credPath)) return 'required'
    const raw = fs.readFileSync(credPath, 'utf8').trim()
    if (!raw || raw === '{}' || raw === 'null') return 'required'
    return 'authenticated'
  } catch {
    return 'unknown'
  }
}

/**
 * Resolves a human-friendly or bare model identifier (e.g. `deepseek-v4-pro`) to the exact
 * wire value expected by DSH ACP `configOptions[id="model"]` (e.g. `["deepseek-account","deepseek-v4-pro"]`).
 */
export function resolveDshWireModelValue(
  requested: string,
  values: readonly ParsedAcpConfigOptionValue[],
): string {
  if (!requested) return requested
  const exact = values.find(v => v.value === requested)
  if (exact) return exact.value

  const lower = requested.trim().toLowerCase()
  for (const v of values) {
    if (v.name.toLowerCase() === lower) return v.value
    try {
      const parsed = JSON.parse(v.value) as unknown
      if (Array.isArray(parsed) && typeof parsed[1] === 'string' && parsed[1].toLowerCase() === lower) {
        return v.value
      }
    } catch {
      // non-tuple value
    }
  }
  return requested
}

/**
 * DeepSeek Harness (DSH) adapter driving native `dsh --profile acp` over JSON-RPC 2.0 stdio.
 */
export class DshEngineAdapter implements EngineAdapter {
  readonly id = 'dsh'
  readonly displayName = 'DeepSeek Harness (DSH)'
  readonly kind = 'cli' as const

  constructor(private readonly opts: DshAdapterOptions = {}) {}

  private resolveBinary(): string | null {
    if (this.opts.binary) return isExecutableFile(this.opts.binary) ? this.opts.binary : null
    return findExecutable('dsh', ['/usr/local/bin/dsh', '/opt/homebrew/bin/dsh'])
  }

  async probe(): Promise<EngineStatus> {
    const bin = this.resolveBinary()
    if (!bin) {
      return {
        installed: false,
        ready: false,
        detail: '未检测到 dsh CLI（请确认已安装 DeepSeek Harness）',
      }
    }
    const version = probeCommandVersion(bin, ['--version'])
    const dshHome = resolveDshHomeDir(this.opts.homeDir, this.opts.env)
    const authStatus = probeDshAuthStatus(dshHome, this.opts.env)
    return {
      installed: true,
      ready: authStatus === 'authenticated',
      authStatus,
      version: version ?? 'acp-ready',
      detail: `${bin} --profile acp (ACP stdio)`,
    }
  }

  capabilities(): EngineCapabilities {
    return {
      permissions: true,
      // DSH ACP currently reports promptCapabilities.image = false; reflect honestly in UI.
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
    }
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    const bin = this.resolveBinary()
    if (!bin) {
      throw new Error('dsh CLI binary is not available on this host')
    }
    const args = this.opts.args ?? ['--profile', 'acp']
    const mergedEnv = mergeSessionEnv(process.env, { ...this.opts.env, ...init.env })
    const session = new DshAcpSession(init, bin, args, mergedEnv)
    await session.start()
    return session
  }
}

class DshAcpSession implements EngineSession {
  readonly sessionId: string
  readonly cwd: string
  private rpc: StdioJsonRpcProcess | null = null
  private acpSessionId: string | null = null
  private lastNativeSessionId: string | undefined
  private selectedModel: string | undefined
  private selectedEffort: ReasoningEffort | undefined
  private activeMode: SessionMode | undefined
  private modelOptionValues: ParsedAcpConfigOptionValue[] = []
  private availableEffortLevels: string[] = [...DEFAULT_DSH_EFFORT_LEVELS]
  private effortConfigId = 'reasoning_effort'
  private hasEffortConfigOption = false
  private hasModeSupport = false
  private supportsLoadSession = false
  private supportsClose = false
  private supportsImages = false
  private browserMcpRegistered = false
  private controlMcpRegistered = false
  private currentMsgId = `msg_${crypto.randomUUID()}`
  private readonly pendingInteractions = new Map<string, PendingDshInteraction>()
  private readonly trackedMcpToolCalls = new Map<string, ParsedAcpMcpToolCall>()
  private readonly activeSubagentToolIds = new Set<string>()
  private latestTurnUsage: AcpTurnUsage | null = null
  private lastSubagentsHintAt = 0
  private syncingInitialConfig = false
  private activeTurn = false
  private cancelled = false
  private closed = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly bin: string,
    private readonly args: string[],
    private readonly childEnv: NodeJS.ProcessEnv,
  ) {
    this.sessionId = init.sessionId
    this.cwd = init.cwd
    this.lastNativeSessionId = init.resumeNativeId
    this.selectedModel = init.modelId
    this.selectedEffort = init.reasoningEffort
    this.activeMode = init.mode
  }

  isAlive(): boolean {
    return Boolean(!this.closed && this.rpc?.isAlive() && this.acpSessionId)
  }

  async start(): Promise<void> {
    const rpc = new StdioJsonRpcProcess({
      command: this.bin,
      args: this.args,
      cwd: this.cwd,
      env: this.childEnv,
      onInbound: msg => this.handleInbound(msg),
      onExit: (code, signal) => {
        this.clearPendingInteractions(!this.closed, false)
        if (this.rpc === rpc) {
          this.acpSessionId = null
        }
        if (!this.closed && !this.activeTurn) {
          const detail = formatEngineTurnError(
            new Error(`DSH ACP process exited (code=${code ?? 'null'}, signal=${signal ?? 'null'})`),
            rpc.getStderrTail(),
          )
          this.init.emit({ type: 'session.state', state: 'error', detail })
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
          elicitation: { form: {} },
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
    const promptCaps =
      agentCaps?.promptCapabilities && typeof agentCaps.promptCapabilities === 'object'
        ? (agentCaps.promptCapabilities as Record<string, unknown>)
        : null
    const mcpCaps =
      agentCaps?.mcpCapabilities && typeof agentCaps.mcpCapabilities === 'object'
        ? (agentCaps.mcpCapabilities as Record<string, unknown>)
        : null

    this.supportsLoadSession = agentCaps?.loadSession === true || Boolean(sessionCaps?.load)
    this.supportsClose = Boolean(sessionCaps?.close)
    this.supportsImages = promptCaps?.image === true
    const supportsHttpMcp = mcpCaps?.http !== false

    const mcpServers = supportsHttpMcp
      ? buildBuiltInHttpMcpServers(this.sessionId, {
          browserMcp: this.init.browserMcp,
          controlMcp: this.init.controlMcp,
        })
      : []
    this.browserMcpRegistered = Boolean(
      this.init.browserMcp && mcpServers.some(s => s.name === this.init.browserMcp?.serverName),
    )
    this.controlMcpRegistered = Boolean(
      this.init.controlMcp && mcpServers.some(s => s.name === this.init.controlMcp?.serverName),
    )

    let created: Record<string, unknown> | null = null
    let upstreamId: string | null = null
    const resumeTarget = this.lastNativeSessionId ?? this.init.resumeNativeId

    if (resumeTarget) {
      let resumeErr: unknown = null
      try {
        created = (await rpc.request(
          'session/resume',
          { sessionId: resumeTarget, cwd: this.cwd, mcpServers },
          30_000,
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
            { sessionId: resumeTarget, cwd: this.cwd, mcpServers },
            30_000,
          )) as Record<string, unknown> | null
          upstreamId = typeof created?.sessionId === 'string' ? created.sessionId : resumeTarget
        } catch (loadErr) {
          resumeErr = loadErr
          created = null
          upstreamId = null
        }
      }

      if (!upstreamId && this.init.resumeNativeId) {
        await rpc.close().catch(() => undefined)
        if (this.rpc === rpc) this.rpc = null
        const reason = resumeErr instanceof Error ? resumeErr.message : String(resumeErr ?? 'unknown error')
        throw new Error(`恢复 DSH 历史会话失败（${reason}），请稍后重试。`)
      }
    }

    if (!upstreamId) {
      created = (await rpc.request(
        'session/new',
        { cwd: this.cwd, mcpServers },
        30_000,
      )) as Record<string, unknown> | null
      upstreamId = typeof created?.sessionId === 'string' ? created.sessionId : null
    }

    if (!upstreamId) {
      await rpc.close()
      if (this.rpc === rpc) this.rpc = null
      throw new Error('DSH ACP session/new did not return a valid sessionId')
    }

    this.acpSessionId = upstreamId
    this.lastNativeSessionId = upstreamId
    this.init.onNativeSessionLinked?.(upstreamId)

    this.syncingInitialConfig = true
    try {
      const reportedCurrentModel = this.extractSessionMetadata(created ?? {})
      if (this.selectedModel) {
        const wireModel = resolveDshWireModelValue(this.selectedModel, this.modelOptionValues)
        if (wireModel !== reportedCurrentModel) {
          await this.applyModelOnRpc(rpc, this.acpSessionId, wireModel).catch(() => undefined)
        }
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
      if (this.activeMode && this.hasModeSupport) {
        await rpc
          .request(
            'session/set_mode',
            { sessionId: this.acpSessionId, modeId: this.activeMode },
            5_000,
          )
          .catch(() => undefined)
      }
    } finally {
      this.syncingInitialConfig = false
    }
  }

  private async applyModelOnRpc(
    rpc: StdioJsonRpcProcess,
    sessionId: string,
    wireModel: string,
  ): Promise<void> {
    try {
      await rpc.request(
        'session/set_config_option',
        { sessionId, configId: 'model', value: wireModel },
        5_000,
      )
      return
    } catch (firstErr) {
      try {
        await rpc.request('session/set_model', { sessionId, modelId: wireModel }, 5_000)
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
    this.currentMsgId = `msg_${turnId}`
    this.activeTurn = true
    this.cancelled = false
    this.latestTurnUsage = null
    this.trackedMcpToolCalls.clear()
    this.activeSubagentToolIds.clear()
    this.init.emit({ type: 'session.state', state: 'running' })

    const promptBlocks: Array<Record<string, unknown>> = []
    if (this.supportsImages) {
      for (const img of images ?? []) {
        promptBlocks.push({
          type: 'image',
          data: img.dataBase64,
          mimeType: img.mimeType,
        })
      }
    }
    const effectiveText = buildPromptTextWithAttachments(text, files, Boolean(this.supportsImages && images?.length))
    if (effectiveText) {
      promptBlocks.push({ type: 'text', text: effectiveText })
    }

    try {
      await this.ensureRunning()
      const rpc = this.rpc
      const acpSessionId = this.acpSessionId
      if (!rpc || !acpSessionId) {
        throw new Error('DSH ACP session is not initialized')
      }
      rpc.clearStderrTail()

      const res = (await rpc.request(
        'session/prompt',
        { sessionId: acpSessionId, prompt: promptBlocks },
        0,
      )) as Record<string, unknown> | null

      const resultUsage = extractAcpTurnUsage(res)
      if (resultUsage) {
        this.latestTurnUsage = resultUsage
      }
      this.flushLatestTurnUsage()

      if (this.pendingInteractions.size > 0) {
        this.clearPendingInteractions(true, false)
      }

      const rawStop = typeof res?.stopReason === 'string' ? res.stopReason : 'end_turn'
      const stopReason = this.cancelled
        ? 'cancelled'
        : rawStop === 'cancelled' || rawStop === 'max_tokens' || rawStop === 'refusal'
          ? rawStop
          : 'end_turn'

      this.init.emit({ type: 'turn.done', turnId, stopReason })
      this.init.emit({ type: 'session.state', state: 'idle' })
    } catch (err) {
      const stderr = this.rpc?.getStderrTail()
      this.clearPendingInteractions(true, false)
      if (this.cancelled) {
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled' })
        this.init.emit({ type: 'session.state', state: 'idle' })
      } else {
        const msg = formatEngineTurnError(err, stderr)
        this.init.emit({ type: 'error', message: msg })
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: msg })
        this.init.emit({ type: 'session.state', state: 'idle' })
      }
    } finally {
      this.activeTurn = false
    }
  }

  async compact(instructions?: string): Promise<void> {
    const clean = instructions?.trim()
    const cmd = clean ? `/compact ${clean}` : '/compact'
    await this.prompt(`compact_${crypto.randomUUID()}`, cmd)
  }

  async cancel(): Promise<void> {
    this.cancelled = true
    if (!this.rpc || !this.acpSessionId) return
    this.clearPendingInteractions(true, true)
    try {
      this.rpc.notify('session/cancel', { sessionId: this.acpSessionId })
    } catch {
      // ignore
    }
  }

  async respondPermission(
    requestId: string,
    optionId: string | null,
    customInput?: string,
    selectedOptionIds?: string[],
  ): Promise<void> {
    const pending = this.pendingInteractions.get(requestId)
    if (!pending || !this.rpc) {
      throw new Error(`No pending DSH permission request with id "${requestId}"`)
    }

    if (pending.kind === 'permission') {
      if (optionId === null) {
        this.pendingInteractions.delete(requestId)
        this.rpc.respond(pending.upstreamId, { outcome: { outcome: 'cancelled' } })
        this.init.emit({
          type: 'permission.resolved',
          requestId,
          optionId: null,
          outcome: 'cancelled',
        })
      } else {
        const matched = pending.options.find(o => o.id === optionId)
        if (!matched) throw new Error(`Invalid DSH permission option "${optionId}"`)
        this.pendingInteractions.delete(requestId)
        this.rpc.respond(pending.upstreamId, {
          outcome: { outcome: 'selected', optionId: matched.id },
        })
        this.init.emit({
          type: 'permission.resolved',
          requestId,
          optionId: matched.id,
          outcome: 'selected',
        })
      }
      if (this.pendingInteractions.size === 0) {
        this.init.emit({ type: 'session.state', state: 'running' })
      }
      return
    }

    const question = pending.questions[pending.currentIndex]
    if (!question) {
      this.pendingInteractions.delete(requestId)
      this.rpc.respond(pending.upstreamId, { action: 'decline' })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId: null,
        outcome: 'cancelled',
      })
      if (this.pendingInteractions.size === 0) {
        this.init.emit({ type: 'session.state', state: 'running' })
      }
      return
    }

    const stepResult = resolveAcpElicitationStepAnswer(
      question,
      optionId,
      customInput,
      selectedOptionIds,
    )
    this.pendingInteractions.delete(requestId)

    if (stepResult.action === 'decline') {
      this.rpc.respond(pending.upstreamId, { action: 'decline' })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId: stepResult.resolvedOptionId,
        outcome: optionId === null ? 'cancelled' : 'selected',
      })
      if (this.pendingInteractions.size === 0) {
        this.init.emit({ type: 'session.state', state: 'running' })
      }
      return
    }

    Object.assign(pending.answers, stepResult.answerPatch)
    this.init.emit({
      type: 'permission.resolved',
      requestId,
      optionId: stepResult.resolvedOptionId,
      outcome: 'selected',
    })

    if (pending.currentIndex + 1 < pending.questions.length) {
      pending.currentIndex += 1
      this.presentElicitationStep(pending)
      return
    }

    this.rpc.respond(pending.upstreamId, {
      action: 'accept',
      content: pending.answers,
    })
    if (this.pendingInteractions.size === 0) {
      this.init.emit({ type: 'session.state', state: 'running' })
    }
  }

  async setModel(modelId: string): Promise<void> {
    const wireModel = resolveDshWireModelValue(modelId, this.modelOptionValues)
    this.selectedModel = wireModel
    if (!this.isAlive() || !this.rpc || !this.acpSessionId) return
    await this.applyModelOnRpc(this.rpc, this.acpSessionId, wireModel)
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
    this.activeMode = mode
    if (!this.isAlive() || !this.rpc || !this.acpSessionId || !this.hasModeSupport) return
    await this.rpc
      .request('session/set_mode', { sessionId: this.acpSessionId, modeId: mode }, 5_000)
      .catch(() => undefined)
  }

  async close(): Promise<void> {
    this.closed = true
    this.clearPendingInteractions(false, true)
    if (this.supportsClose && this.rpc?.isAlive() && this.acpSessionId) {
      await this.rpc
        .request('session/close', { sessionId: this.acpSessionId }, 2_000)
        .catch(() => undefined)
    }
    await this.rpc?.close()
    this.rpc = null
    this.acpSessionId = null
  }

  private clearPendingInteractions(emitEvents: boolean, respondUpstream: boolean): void {
    for (const [reqId, pending] of this.pendingInteractions.entries()) {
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
        this.init.emit({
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
    const hasInput = typeof u.inputTokens === 'number' && u.inputTokens > 0
    const hasOutput = typeof u.outputTokens === 'number' && u.outputTokens > 0
    if (!hasInput && !hasOutput) return
    this.init.emit({
      type: 'usage',
      ...(hasInput ? { inputTokens: u.inputTokens } : {}),
      ...(hasOutput ? { outputTokens: u.outputTokens } : {}),
    })
  }

  private handleInbound(msg: JsonRpcInbound): void {
    if (msg.kind === 'notification' && msg.method === 'session/update') {
      const update =
        msg.params.update && typeof msg.params.update === 'object'
          ? (msg.params.update as Record<string, unknown>)
          : msg.params
      this.handleSessionUpdate(update)
      return
    }

    if (msg.kind === 'request' && msg.method === 'session/request_permission') {
      this.handlePermissionRequest(msg.id, msg.params)
      return
    }

    if (
      msg.kind === 'request' &&
      (msg.method === 'elicitation/create' || msg.method === 'session/create_elicitation')
    ) {
      this.handleElicitationRequest(msg.id, msg.params)
      return
    }

    if (msg.kind === 'request') {
      this.rpc?.respondError(msg.id, -32601, `Unsupported DSH client callback: ${msg.method}`)
    }
  }

  private handleSessionUpdate(update: Record<string, unknown>): void {
    const kind = String(update.sessionUpdate ?? update.type ?? '')

    if (kind === 'available_commands_update') {
      const live = parseAcpAvailableCommands(update.availableCommands, 'dsh')
      const merged = mergeSlashCommands(
        live,
        discoverEngineSlashCommands('dsh', { cwd: this.cwd }),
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
      )
      return
    }

    if (!this.activeTurn) return

    if (kind === 'usage_update') {
      const usage = extractAcpTurnUsage(update)
      if (usage) {
        this.latestTurnUsage = {
          ...(usage.inputTokens !== undefined
            ? { inputTokens: usage.inputTokens }
            : this.latestTurnUsage?.inputTokens !== undefined
              ? { inputTokens: this.latestTurnUsage.inputTokens }
              : {}),
          ...(usage.outputTokens !== undefined
            ? { outputTokens: usage.outputTokens }
            : this.latestTurnUsage?.outputTokens !== undefined
              ? { outputTokens: this.latestTurnUsage.outputTokens }
              : {}),
        }
      }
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

      if (isDshSubagentTool(title, typeof update.name === 'string' ? update.name : '', toolKind)) {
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
      const entries = parsePlanEntriesFromRaw(update.entries)
      this.init.emit({ type: 'plan.updated', entries })
    }
  }

  private triggerSubagentsHint(): void {
    this.lastSubagentsHintAt = Date.now()
    this.init.onSubagentsHint?.()
  }

  private handlePermissionRequest(upstreamId: string | number, params: Record<string, unknown>): void {
    const toolCall =
      params.toolCall && typeof params.toolCall === 'object'
        ? (params.toolCall as Record<string, unknown>)
        : {}
    const title = String(toolCall.title ?? params.title ?? 'DSH 请求确认操作')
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
        { id: 'allow', name: '允许一次', kind: 'allow_once' },
        { id: 'reject', name: '拒绝', kind: 'reject_once' },
      )
    }

    const trackedMcpCall = toolCallId ? this.trackedMcpToolCalls.get(toolCallId) : undefined
    const autoApproveBuiltInMcp =
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp: this.init.browserMcp,
        browserMcpRegistered: this.browserMcpRegistered,
        toolCall,
        trackedMcpCall,
      }) ||
      shouldAutoApproveBuiltInControlPermission({
        controlMcp: this.init.controlMcp,
        controlMcpRegistered: this.controlMcpRegistered,
        toolCall,
        trackedMcpCall,
      })
    if (this.activeMode === 'bypassPermissions' || autoApproveBuiltInMcp) {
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
    this.pendingInteractions.set(requestId, { kind: 'permission', upstreamId, options })
    this.init.emit({ type: 'session.state', state: 'waiting_permission', detail: title })
    this.init.emit({
      type: 'permission.requested',
      requestId,
      toolCallId,
      title,
      options,
      interactionKind: 'permission',
      allowCustomInput: false,
    })
  }

  private handleElicitationRequest(upstreamId: string | number, params: Record<string, unknown>): void {
    const questions = parseAcpElicitationQuestions(params)
    if (questions.length === 0) {
      this.rpc?.respondError(upstreamId, -32602, 'Unsupported DSH elicitation schema')
      return
    }
    const toolCallId =
      typeof params.toolCallId === 'string' && params.toolCallId.trim()
        ? params.toolCallId.trim()
        : undefined
    const state: PendingAcpElicitation = {
      kind: 'elicitation',
      upstreamId,
      ...(toolCallId ? { toolCallId } : {}),
      questions,
      currentIndex: 0,
      answers: {},
    }
    this.presentElicitationStep(state)
  }

  private presentElicitationStep(state: PendingAcpElicitation): void {
    const q = state.questions[state.currentIndex]
    if (!q) return
    const requestId = `elicit_${crypto.randomUUID()}`
    this.pendingInteractions.set(requestId, state)
    const { detail, event } = buildElicitationStepPermissionPayload(state, requestId)
    this.init.emit({ type: 'session.state', state: 'waiting_permission', detail })
    this.init.emit(event)
  }

  private extractSessionMetadata(payload: Record<string, unknown>): string | undefined {
    if (payload.modes && typeof payload.modes === 'object') {
      this.hasModeSupport = true
    }
    const { currentModelId, models, configOptions } = extractAcpModelsFromPayload(payload)
    this.applyParsedConfigOptions(configOptions, false)
    if (models.length > 0) {
      this.init.onModelsChanged?.(currentModelId, models)
    }
    return currentModelId
  }

  private applyParsedConfigOptions(
    options: ParsedAcpConfigOption[],
    notifyChanges: boolean,
  ): void {
    if (options.length === 0) return

    const effortOpt = options.find(
      o => o.id === 'reasoning_effort' || o.id === 'thought_level' || o.category === 'thought_level',
    )
    if (effortOpt) {
      this.effortConfigId = effortOpt.id
      this.hasEffortConfigOption = true
      const levels = effortOpt.values.map(v => v.value).filter(Boolean)
      if (levels.length > 0) {
        this.availableEffortLevels = levels
      }
      if (notifyChanges && effortOpt.currentValue) {
        const parsed = parseHostEffort(effortOpt.currentValue)
        if (parsed) this.selectedEffort = parsed
      }
    }

    const modeOpt = options.find(o => o.id === 'mode' || o.category === 'mode')
    if (modeOpt) {
      this.hasModeSupport = true
      if (notifyChanges && modeOpt.currentValue) {
        const mapped = normalizeHostMode(modeOpt.currentValue, this.activeMode ?? 'default')
        if (mapped !== this.activeMode) {
          this.activeMode = mapped
          this.init.onModeChanged?.(mapped)
        }
      }
    }

    const modelOpt = options.find(o => o.id === 'model' || o.category === 'model')
    if (modelOpt && modelOpt.values.length > 0) {
      this.modelOptionValues = modelOpt.values
      const parsedEfforts = sortReasoningEfforts(
        this.availableEffortLevels
          .map(v => parseHostEffort(v))
          .filter((e): e is ReasoningEffort => Boolean(e)),
      )
      const efforts: ReasoningEffort[] =
        parsedEfforts.length > 0 ? parsedEfforts : ['low', 'high', 'max']
      const catalogSpecs: EngineModelSpec[] = modelOpt.values.map(v => ({
        id: v.value,
        name: v.groupName && !v.name.includes(v.groupName) ? `${v.name} (${v.groupName})` : v.name,
        providerId: 'sub_dsh',
        providerName: v.groupName ?? 'DSH',
        efforts,
        defaultEffort: efforts.includes('high') ? 'high' : (efforts[0] ?? 'medium'),
      }))
      setCachedDshCatalog(catalogSpecs)
      if (notifyChanges) {
        this.init.onModelsChanged?.(
          modelOpt.currentValue,
          catalogSpecs.map(m => ({ id: m.id, name: m.name })),
        )
      }
    }
  }
}

function isDshSubagentTool(title: string, rawName: string, kind: string): boolean {
  if (kind !== 'other' && kind !== 'think') return false
  const t = title.trim().toLowerCase()
  const n = rawName.trim().toLowerCase()
  return (
    t.includes('subagent') ||
    t.includes('agent_team') ||
    t.includes('workflow') ||
    n.includes('subagent') ||
    n.includes('agent_team') ||
    n === 'agent' ||
    n === 'task'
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
