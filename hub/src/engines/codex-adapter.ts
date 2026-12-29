import { readCodexLocalSettings } from '../storage/host-history/engine-settings.ts'
import { probeCliAuth } from './cli-auth-status.ts'
import crypto from 'node:crypto'
import { execFile } from 'node:child_process'
import { promisify } from 'node:util'
import type { EngineCapabilities, EngineStatus, PermissionOption, SessionMode } from '@lework/protocol'
import { augmentedPathEnv, findExecutable, isExecutableFile, probeCommandVersion } from '../platform/index.ts'
import { isExternalProviderId, mergeSessionEnv } from '../registry/provider-adapters.ts'
import { buildPromptTextWithAttachments } from '../storage/attachment-store.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from './acp-jsonrpc.ts'
import {
  computeCodexUsageIncrement,
  formatCodexHookEvent,
  formatGuardianReviewEvent,
  mapCodexThreadItemEvent,
  parseCodexModelListResponse,
  parseCodexSkillsListResponse,
  type CodexTokenUsageTotals,
} from './codex-items.ts'
import { CodexMessageStream } from './codex-messages.ts'
import { formatEngineTurnError } from './network-error.ts'
import { discoverEngineSlashCommands, mergeSlashCommands } from './slash-commands.ts'
import type {
  EngineAdapter,
  EngineSession,
  EngineSessionInit,
  StagedPromptFile,
  StagedPromptImage,
} from './types.ts'

export const CODEX_BROWSER_MCP_TOKEN_ENV = 'LEWORK_BROWSER_MCP_TOKEN'
export const CODEX_CONTROL_MCP_TOKEN_ENV = 'LEWORK_CONTROL_MCP_TOKEN'
export const CODEX_SUBAGENT_READ_ONLY = '这个 Codex 子任务只能查看，请回到主会话继续。'

export function buildCodexLaunchArgs(
  baseArgs: string[],
  init: Pick<EngineSessionInit, 'providerId' | 'env' | 'browserMcp' | 'controlMcp'>,
): string[] {
  const args = [...baseArgs]
  const baseUrl = init.env?.OPENAI_BASE_URL?.trim()
  if (isExternalProviderId(init.providerId) && baseUrl) {
    const providerName = init.env?.LEWORK_PROVIDER_NAME?.trim() || 'External Proxy'
    const wireApi = init.env?.LEWORK_CODEX_WIRE_API === 'chat' ? 'chat' : 'responses'
    args.push(
      '-c',
      'model_provider=lework_proxy',
      '-c',
      `model_providers.lework_proxy.name=${JSON.stringify(providerName)}`,
      '-c',
      `model_providers.lework_proxy.base_url=${JSON.stringify(baseUrl)}`,
      '-c',
      'model_providers.lework_proxy.env_key="OPENAI_API_KEY"',
      '-c',
      `model_providers.lework_proxy.wire_api=${JSON.stringify(wireApi)}`,
    )
  }
  if (init.browserMcp?.url) {
    args.push(
      '-c',
      `mcp_servers.lework_browser.url=${JSON.stringify(init.browserMcp.url)}`,
      '-c',
      `mcp_servers.lework_browser.bearer_token_env_var=${JSON.stringify(CODEX_BROWSER_MCP_TOKEN_ENV)}`,
    )
  }
  if (init.controlMcp?.url) {
    args.push(
      '-c',
      `mcp_servers.lework.url=${JSON.stringify(init.controlMcp.url)}`,
      '-c',
      `mcp_servers.lework.bearer_token_env_var=${JSON.stringify(CODEX_CONTROL_MCP_TOKEN_ENV)}`,
    )
  }
  return args
}

export interface CodexAdapterOptions {
  binary?: string
  args?: string[]
}

interface PendingCodexApproval {
  upstreamId: string | number
  options: PermissionOption[]
  elicitation?: { timer: NodeJS.Timeout }
  permissions?: Record<string, unknown>
  execpolicyAmendment?: string[]
  question?: {
    id: string
    labels: string[]
    answers: Map<string, { answers: string[] }>
  }
}

// Only expire the unanswered connector prompt, never the model turn itself.
const connectorApprovalMinutes = 10

function elicitationResult(action: 'accept' | 'decline' | 'cancel') {
  return { action, content: action === 'accept' ? {} : null, _meta: null }
}

function isConfirmationSchema(schema: unknown): boolean {
  if (!schema || typeof schema !== 'object' || Array.isArray(schema)) return false
  const { type, properties, required } = schema as Record<string, unknown>
  return type === 'object' && !!properties && typeof properties === 'object' &&
    !Array.isArray(properties) && Object.keys(properties).length === 0 &&
    (required === undefined || (Array.isArray(required) && required.length === 0))
}

// Codex accepts different sandbox representations on thread and turn requests.
const modePolicies = {
  default: { sandbox: 'read-only', type: 'readOnly', approvalPolicy: 'on-request' },
  plan: { sandbox: 'read-only', type: 'readOnly', approvalPolicy: 'never' },
  acceptEdits: { sandbox: 'workspace-write', type: 'workspaceWrite', approvalPolicy: 'untrusted' },
  auto: { sandbox: 'workspace-write', type: 'workspaceWrite', approvalPolicy: 'on-request' },
  autoReview: { sandbox: 'workspace-write', type: 'workspaceWrite', approvalPolicy: 'on-request' },
  fullAccess: { sandbox: 'danger-full-access', type: 'dangerFullAccess', approvalPolicy: 'never' },
  // Existing sessions and automations opted out of prompts, not the sandbox.
  bypassPermissions: { sandbox: 'workspace-write', type: 'workspaceWrite', approvalPolicy: 'never' },
} as const satisfies Record<SessionMode, object>

// Codex persists both settings across turns. Leaving Approve for me must
// explicitly restore the human reviewer even when the policy stays on-request.
function approvalSettings(mode: SessionMode) {
  return {
    approvalPolicy: modePolicies[mode].approvalPolicy,
    approvalsReviewer: mode === 'autoReview' ? 'auto_review' : 'user',
  }
}

const reviewUnavailable = '当前 Codex 无法自动审批，请检查主机上的 Codex 版本和权限设置，或选择「由我审批」。'

export class CodexEngineAdapter implements EngineAdapter {
  readonly id = 'codex'
  readonly displayName = 'OpenAI Codex'
  readonly kind = 'server' as const

  constructor(private readonly opts: CodexAdapterOptions = {}) {}

  private resolveBinary(): string | null {
    if (this.opts.binary) return isExecutableFile(this.opts.binary) ? this.opts.binary : null
    return findExecutable('codex')
  }

  async supportsAutoReview(): Promise<boolean> {
    const bin = this.resolveBinary()
    if (!bin) return false
    try {
      const { stdout } = await promisify(execFile)(bin, ['features', 'list'], {
        env: augmentedPathEnv(), timeout: 3000, maxBuffer: 256 * 1024,
      })
      return /^guardian_approval[ \t]+.+[ \t]+true[ \t]*\r?$/m.test(stdout)
    } catch {
      return false
    }
  }

  async probe(): Promise<EngineStatus> {
    const bin = this.resolveBinary()
    const version = bin ? probeCommandVersion(bin, ['--version']) : undefined
    const installed = Boolean(bin)
    // login status covers Codex's own login, not a user-configured provider.
    const nativeProvider = installed && !process.env.OPENAI_BASE_URL && !readCodexLocalSettings().usesExternalProvider
    const authStatus = nativeProvider && bin ? await probeCliAuth(bin, 'codex') : 'unknown'
    return {
      installed,
      ready: installed && authStatus === 'authenticated',
      authStatus: installed ? authStatus : undefined,
      version,
      detail: installed ? `${bin} app-server (JSON-RPC stdio)` : 'Missing codex CLI in PATH',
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

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    const bin = this.resolveBinary()
    if (!bin) throw new Error('codex binary is not available on this host')
    const baseArgs = this.opts.args ?? ['app-server']
    const session = new CodexAppServerSession(
      init,
      bin,
      buildCodexLaunchArgs(baseArgs, init),
    )
    try {
      await session.start()
      return session
    } catch (error) {
      await session.close()
      throw error
    }
  }
}

class CodexAppServerSession implements EngineSession {
  readonly sessionId: string
  readonly cwd: string
  private rpc: StdioJsonRpcProcess | null = null
  private threadId: string | null = null
  private hasReviewerControl = false
  private lastThreadId: string | undefined
  private activeTurnId: string | null = null
  private startingTurn: Promise<unknown> | null = null
  private readonly earlyTurnResults: JsonRpcInbound[] = []
  private interruptedTurnId: string | null = null
  private turnMode: SessionMode | undefined
  private threadModel: string | undefined
  private threadEffort: string | undefined
  private selectedModel: string | undefined
  private selectedMode: SessionMode | undefined
  private selectedEffort: string | undefined
  private currentMsgId = `msg_${crypto.randomUUID()}`
  private assistantMessages?: CodexMessageStream
  private readonly seenTools = new Set<string>()
  private readonly streamedOutputTools = new Set<string>()
  private lastTokenTotals: CodexTokenUsageTotals | null = null
  private lastSubagentsHintAt = 0
  private readonly pendingApprovals = new Map<string, PendingCodexApproval>()
  private readonly earlyConfirmations = new Map<string | number, Record<string, unknown>>()
  private turnWaiter: {
    resolve: () => void
    reject: (err: Error) => void
  } | null = null
  private activeTurn = false
  private cancelled = false
  private closed = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly bin: string,
    private readonly args: string[],
  ) {
    this.sessionId = init.sessionId
    this.cwd = init.cwd
    this.lastThreadId = init.resumeNativeId
    this.selectedModel = init.modelId
    this.selectedMode = init.mode
    this.selectedEffort = init.reasoningEffort
  }

  isAlive(): boolean {
    return Boolean(!this.closed && this.rpc?.isAlive() && this.threadId)
  }

  async start(): Promise<void> {
    const rpc = new StdioJsonRpcProcess({
      command: this.bin,
      args: this.args,
      cwd: this.cwd,
      env: mergeSessionEnv(process.env, {
        ...this.init.env,
        ...(this.init.browserMcp?.token
          ? { [CODEX_BROWSER_MCP_TOKEN_ENV]: this.init.browserMcp.token }
          : {}),
        ...(this.init.controlMcp?.token
          ? { [CODEX_CONTROL_MCP_TOKEN_ENV]: this.init.controlMcp.token }
          : {}),
      }),
      onInbound: msg => {
        if (this.rpc === rpc && !this.closed) this.handleInbound(msg)
      },
      onExit: (code, signal) => {
        if (this.rpc !== rpc || this.closed) return
        this.clearPendingApprovals()
        this.activeTurnId = null
        this.threadId = null
        const detail = formatEngineTurnError(
          new Error(`Codex app-server exited (code=${code ?? 'null'}, signal=${signal ?? 'null'})`),
          rpc.getStderrTail(),
        )
        if (this.turnWaiter) {
          const w = this.turnWaiter
          this.turnWaiter = null
          w.reject(new Error(detail))
        } else if (!this.closed && !this.activeTurn) {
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

    await rpc.request(
      'initialize',
      {
        clientInfo: {
          name: 'lework',
          title: 'Lework',
          version: '0.1.0',
        },
        capabilities: {
          experimentalApi: true,
          mcpServerOpenaiFormElicitation: false,
        },
      },
      15_000,
    )
    rpc.notify('initialized', {})

    const mode = this.selectedMode
    const threadPolicy = mode ? { sandbox: modePolicies[mode].sandbox, ...approvalSettings(mode) } : {}
    let threadRes: Record<string, unknown> | null = null
    const resumeTarget = this.lastThreadId ?? this.init.resumeNativeId
    if (resumeTarget) {
      try {
        threadRes = (await rpc.request(
          'thread/resume',
          {
            ...threadPolicy,
            threadId: resumeTarget,
            cwd: this.cwd,
            ...(this.selectedModel ? { model: this.selectedModel } : {}),
          },
          20_000,
        )) as Record<string, unknown> | null
      } catch (error) {
        // A stale host alias may predate subagent discovery. Starting a blank
        // thread here would silently discard the user's conversation context.
        if (error instanceof Error && /cannot resume an unloaded multi-agent v2 sub-agent/i.test(error.message)) {
          throw new Error(CODEX_SUBAGENT_READ_ONLY, { cause: error })
        }
        // A rejected reviewer override must not silently fork a fresh conversation.
        if (mode === 'autoReview' || mode === 'fullAccess') throw error
        threadRes = null
      }
    }

    if (!threadRes) {
      threadRes = (await rpc.request(
        'thread/start',
        {
          ...threadPolicy,
          cwd: this.cwd,
          ...(this.selectedModel ? { model: this.selectedModel } : {}),
        },
        20_000,
      )) as Record<string, unknown> | null
    }

    this.hasReviewerControl = typeof threadRes?.approvalsReviewer === 'string'
    if (mode === 'autoReview' && threadRes?.approvalsReviewer !== 'auto_review') {
      await rpc.close()
      throw new Error(reviewUnavailable)
    }
    if (mode === 'fullAccess') {
      const sandbox = threadRes?.sandbox as { type?: string } | undefined
      if (sandbox?.type !== 'dangerFullAccess' || threadRes?.approvalPolicy !== 'never') {
        throw new Error('Codex 未启用完全访问，请检查主机的权限设置或选择「由我审批」。')
      }
    }
    const threadObj =
      threadRes?.thread && typeof threadRes.thread === 'object'
        ? (threadRes.thread as Record<string, unknown>)
        : threadRes
    const tid =
      typeof threadObj?.id === 'string'
        ? threadObj.id
        : typeof threadRes?.threadId === 'string'
          ? threadRes.threadId
          : resumeTarget ?? null
    if (!tid) {
      await rpc.close()
      if (this.rpc === rpc) this.rpc = null
      throw new Error('Codex thread/start did not return a thread id')
    }
    this.threadId = tid
    this.lastThreadId = tid
    this.threadModel = typeof threadRes?.model === 'string' ? threadRes.model : undefined
    this.threadEffort = typeof threadRes?.reasoningEffort === 'string' ? threadRes.reasoningEffort : undefined
    this.init.onNativeSessionLinked?.(tid)

    if (this.init.onModelsChanged) {
      await this.refreshDynamicModels(rpc)
    }
    if (this.init.onSlashCommandsChanged) {
      await this.refreshDynamicSkills(rpc)
    }
  }

  private async refreshDynamicModels(rpc: StdioJsonRpcProcess): Promise<void> {
    try {
      const res = await rpc.request('model/list', { includeHidden: false }, 5_000)
      const { models, defaultModelId } = parseCodexModelListResponse(res)
      if (models.length > 0) {
        this.init.onModelsChanged?.(
          this.selectedModel ?? this.threadModel ?? defaultModelId ?? models[0]?.id,
          models,
        )
        return
      }
    } catch {
      // Fall back to static defaults when older app-server builds reject model/list.
    }
    this.init.onModelsChanged?.(this.selectedModel ?? this.threadModel ?? 'gpt-5-codex', [
      { id: 'gpt-5-codex', name: 'GPT-5 Codex' },
      { id: 'o3', name: 'OpenAI o3' },
      { id: 'gpt-5', name: 'GPT-5' },
    ])
  }

  private async refreshDynamicSkills(rpc: StdioJsonRpcProcess): Promise<void> {
    try {
      const res = await rpc.request('skills/list', { cwds: [this.cwd] }, 5_000)
      const liveSkills = parseCodexSkillsListResponse(res)
      const localSkills = discoverEngineSlashCommands('codex', { cwd: this.cwd })
      const merged = mergeSlashCommands(liveSkills, localSkills)
      if (merged.length > 0) {
        this.init.onSlashCommandsChanged?.(merged)
      }
    } catch {
      // Ignore when older app-server builds do not support skills/list.
    }
  }

  private async ensureRunning(): Promise<void> {
    if (this.isAlive()) return
    const stale = this.rpc
    this.rpc = null
    this.threadId = null
    this.activeTurnId = null
    this.clearPendingApprovals()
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
    this.assistantMessages = new CodexMessageStream(this.currentMsgId)
    this.seenTools.clear()
    this.streamedOutputTools.clear()
    this.activeTurn = true
    this.turnMode = this.selectedMode
    this.cancelled = false
    this.init.emit({ type: 'session.state', state: 'running' })

    const inputItems: Array<Record<string, unknown>> = []
    for (const img of images ?? []) {
      inputItems.push({ type: 'localImage', path: img.stagedPath })
    }
    const effectiveText = buildPromptTextWithAttachments(text, files, Boolean(images?.length))
    if (effectiveText) {
      inputItems.push({ type: 'text', text: effectiveText })
    }

    try {
      await this.ensureRunning()
      if (this.cancelled) throw new Error('Codex turn cancelled')
      const rpc = this.rpc
      const threadId = this.threadId
      if (!rpc || !threadId) {
        throw new Error('Codex session is not initialized')
      }
      rpc.clearStderrTail()
      if (this.turnMode === 'autoReview' && !this.hasReviewerControl) throw new Error(reviewUnavailable)

      const completionPromise = new Promise<void>((resolve, reject) => {
        this.turnWaiter = { resolve, reject }
      })
      // A process exit can reject both the start RPC and the completion waiter.
      void completionPromise.catch(() => {})

      // Approval policy cannot be changed by turn/settings/update. Keep this turn's
      // policy independent from changes to the next-message picker.
      const mode = this.turnMode
      const model = this.selectedModel ?? this.threadModel
      // Native Plan is sticky. Explicitly leave it on the next non-plan turn.
      const collaborationMode = this.turnMode && model ? {
        mode: this.turnMode === 'plan' ? 'plan' : 'default',
        settings: {
          model,
          reasoning_effort: this.selectedEffort ?? this.threadEffort ?? null,
          developer_instructions: null,
        },
      } : undefined
      const extraDirs = this.init.additionalWorkspaces?.filter(Boolean) ?? []
      const sandboxPolicy = mode
        ? modePolicies[mode].type === 'workspaceWrite' && extraDirs.length > 0
          ? { type: 'workspaceWrite', writableRoots: [this.cwd, ...extraDirs] }
          : { type: modePolicies[mode].type }
        : undefined
      this.startingTurn = rpc.request(
        'turn/start',
        {
          threadId,
          input: inputItems,
          ...(mode && { sandboxPolicy, ...approvalSettings(mode) }),
          ...(this.selectedModel ? { model: this.selectedModel } : {}),
          ...(this.selectedEffort ? { effort: this.selectedEffort } : {}),
          ...(collaborationMode && { collaborationMode }),
        },
        60_000,
      )
      const startRes = (await this.startingTurn) as Record<string, unknown> | null
      this.startingTurn = null

      const turnObj =
        startRes?.turn && typeof startRes.turn === 'object'
          ? (startRes.turn as Record<string, unknown>)
          : startRes
      if (typeof turnObj?.id === 'string') {
        this.activeTurnId = turnObj.id
      }
      for (const result of this.earlyTurnResults.splice(0)) {
        if (!this.turnWaiter) break
        this.handleInbound(result)
      }

      for (const [id, params] of this.earlyConfirmations) {
        this.earlyConfirmations.delete(id)
        this.requestConnectorConfirmation(id, params)
      }

      await completionPromise
      this.clearPendingApprovals()
      this.activeTurnId = null
      this.init.emit({ type: 'turn.done', turnId, stopReason: this.cancelled ? 'cancelled' : 'end_turn' })
      this.init.emit({ type: 'session.state', state: 'idle' })
    } catch (err) {
      const stderr = this.rpc?.getStderrTail()
      this.turnWaiter = null
      this.activeTurnId = null
      this.clearPendingApprovals()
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
      this.earlyTurnResults.length = 0
      this.activeTurn = false
      this.assistantMessages = undefined
      this.turnMode = undefined
      this.startingTurn = null
    }
  }

  async steer(text: string): Promise<void> {
    const expectedTurnId = this.activeTurnId
    if (!expectedTurnId || !this.rpc || !this.threadId || !this.turnWaiter || this.closed || this.cancelled) {
      throw new Error('当前任务已变化，请刷新会话后再回答。')
    }
    await this.rpc.request('turn/steer', {
      threadId: this.threadId,
      expectedTurnId,
      input: [{ type: 'text', text }],
    }, 30_000)
  }

  async compact(): Promise<void> {
    if (this.closed) throw new Error('Codex session is closed')
    await this.ensureRunning()
    if (!this.rpc || !this.threadId) throw new Error('Codex thread is not active')
    await this.rpc.request('thread/compact/start', { threadId: this.threadId }, 60_000)
  }

  async fork(): Promise<{ nativeSessionId: string }> {
    if (this.closed) throw new Error('Codex session is closed')
    await this.ensureRunning()
    if (!this.rpc || !this.threadId) throw new Error('Codex thread is not active')
    const res = (await this.rpc.request(
      'thread/fork',
      {
        threadId: this.threadId,
        cwd: this.cwd,
      },
      30_000,
    )) as Record<string, unknown> | null
    const threadObj =
      res?.thread && typeof res.thread === 'object' ? (res.thread as Record<string, unknown>) : null
    const forkedId =
      (typeof threadObj?.id === 'string' && threadObj.id.trim()) ||
      (typeof res?.threadId === 'string' && res.threadId.trim()) ||
      ''
    if (!forkedId) {
      throw new Error('Codex thread/fork did not return a forked thread id')
    }
    return { nativeSessionId: forkedId }
  }

  async cancel(): Promise<void> {
    this.cancelled = true
    await this.startingTurn?.catch(() => undefined)
    if (this.rpc && this.threadId && this.activeTurnId) {
      this.interruptedTurnId = this.activeTurnId
      try {
        await this.rpc.request(
          'turn/interrupt',
          { threadId: this.threadId, turnId: this.activeTurnId },
          5_000,
        )
      } catch {
        // Never steer an unconfirmed, still-running turn with a new mode.
        await this.rpc.close()
      }
    }
    this.clearPendingApprovals()
    if (this.turnWaiter) {
      const w = this.turnWaiter
      this.turnWaiter = null
      w.resolve()
    }
  }

  private clearPendingApprovals(upstreamId?: string | number): void {
    if (upstreamId === undefined) this.earlyConfirmations.clear()
    else this.earlyConfirmations.delete(upstreamId)
    for (const [requestId, pending] of this.pendingApprovals) {
      if (upstreamId !== undefined && pending.upstreamId !== upstreamId) continue
      if (pending.elicitation) clearTimeout(pending.elicitation.timer)
      this.pendingApprovals.delete(requestId)
      this.init.emit({ type: 'permission.resolved', requestId, optionId: null, outcome: 'cancelled' })
    }
  }

  async respondPermission(requestId: string, optionId: string | null, customInput?: string): Promise<void> {
    const pending = this.pendingApprovals.get(requestId)
    if (!pending || !this.rpc) {
      throw new Error(`No pending Codex approval with id "${requestId}"`)
    }
    const optionIndex = pending.options.findIndex(option => option.id === optionId)
    if (pending.elicitation) {
      if (optionId !== null && optionIndex < 0) throw new Error('无效的连接器确认选项')
      if (this.cancelled || this.closed || !this.turnWaiter) throw new Error('本次确认已失效')
      const action = optionId === null ? 'cancel' : optionId === 'allow' ? 'accept' : 'decline'
      this.rpc.respond(pending.upstreamId, elicitationResult(action))
      clearTimeout(pending.elicitation.timer)
    } else if (pending.question) {
      const { id, labels, answers } = pending.question
      if (optionId === null) {
        this.rpc.respond(pending.upstreamId, { answers: {} })
        this.clearPendingApprovals(pending.upstreamId)
        if (!this.pendingApprovals.size) this.init.emit({ type: 'session.state', state: 'running' })
        return
      }
      const answer = optionId === '__custom__' ? customInput?.trim() : labels[optionIndex]
      if (!answer) throw new Error('请先选择或填写回答')
      answers.set(id, { answers: [answer] })
      const remaining = [...this.pendingApprovals.values()].some(
        p => p !== pending && p.upstreamId === pending.upstreamId,
      )
      if (!remaining) this.rpc.respond(pending.upstreamId, { answers: Object.fromEntries(answers) })
    } else {
      if (optionId !== null && optionIndex < 0) throw new Error(`Unknown Codex approval option: ${optionId}`)
      let decision: unknown
      if (optionId === null) {
        decision = 'cancel'
      } else if (optionId === 'allow') {
        decision = 'accept'
      } else if (optionId === 'allow_session') {
        decision = 'acceptForSession'
      } else if (optionId === 'allow_rule' && pending.execpolicyAmendment?.length) {
        decision = {
          acceptWithExecpolicyAmendment: {
            execpolicy_amendment: pending.execpolicyAmendment,
          },
        }
      } else {
        decision = 'decline'
      }
      this.rpc.respond(pending.upstreamId, pending.permissions ? {
        permissions: optionId === 'allow' || optionId === 'allow_session' ? pending.permissions : {}, scope: 'turn',
      } : {
        decision,
      })
    }
    this.pendingApprovals.delete(requestId)
    this.init.emit({
      type: 'permission.resolved',
      requestId,
      optionId,
      outcome: optionId === null ? 'cancelled' : 'selected',
    })
    if (this.pendingApprovals.size === 0) {
      this.init.emit({ type: 'session.state', state: 'running' })
    }
  }

  async setMode(mode: SessionMode): Promise<void> {
    this.selectedMode = mode
  }

  async setModel(modelId: string): Promise<void> {
    this.selectedModel = modelId
  }

  async setEffort(effort: import('@lework/protocol').ReasoningEffort): Promise<void> {
    this.selectedEffort = effort
  }

  async close(): Promise<void> {
    this.closed = true
    this.clearPendingApprovals()
    this.turnWaiter?.resolve()
    this.turnWaiter = null
    await this.rpc?.close()
    this.rpc = null
  }

  private requestConnectorConfirmation(upstreamId: string | number, params: Record<string, unknown>): void {
    const rpc = this.rpc
    if (!rpc) return
    if (!this.turnWaiter || this.cancelled || this.closed || params.threadId !== this.threadId ||
        (params.turnId != null && params.turnId !== this.activeTurnId)) {
      rpc.respond(upstreamId, elicitationResult('cancel'))
      return
    }

    // The existing permission card can answer a yes/no prompt, not collect fields,
    // handle credentials or navigate an authorization URL. Never invent answers.
    const message = typeof params.message === 'string' ? params.message.trim() : ''
    const server = typeof params.serverName === 'string' ? params.serverName.trim() : ''
    if ((this.turnMode && modePolicies[this.turnMode].approvalPolicy === 'never') ||
        params.mode !== 'form' || !message || !server || !isConfirmationSchema(params.requestedSchema)) {
      rpc.respond(upstreamId, elicitationResult('decline'))
      return
    }

    const requestId = `perm_${crypto.randomUUID()}`
    const options: PermissionOption[] = [
      { id: 'allow', name: '仅允许这一次', kind: 'allow_once' },
      { id: 'reject', name: '拒绝', kind: 'reject_once' },
    ]
    const timer = setTimeout(() => {
      if (!this.pendingApprovals.has(requestId) || this.rpc !== rpc) return
      void this.respondPermission(requestId, null).catch(error => this.turnWaiter?.reject(error))
    }, connectorApprovalMinutes * 60_000)
    timer.unref()
    this.pendingApprovals.set(requestId, { upstreamId, options, elicitation: { timer } })
    const detail = `等待确认连接器操作（${server}）`
    this.init.emit({ type: 'session.state', state: 'waiting_permission', detail })
    this.init.emit({
      type: 'permission.requested', requestId, options,
      title: `${detail}\n${message}\n${connectorApprovalMinutes} 分钟内未确认将自动取消本次操作。`,
    })
  }

  // Plan can ask the user for decisions. These are answers, never command approvals.
  private requestUserInput(upstreamId: string | number, params: Record<string, unknown>): void {
    const questions = Array.isArray(params.questions) ? params.questions : []
    if (!questions.length || questions.some(q => !q?.id || !q.question || q.isSecret)) {
      this.rpc?.respond(upstreamId, { answers: {} })
      return
    }
    const answers = new Map<string, { answers: string[] }>()
    this.init.emit({ type: 'session.state', state: 'waiting_permission' })
    for (const q of questions) {
      const requestId = `question_${crypto.randomUUID()}`
      const choices: Array<{ label: string, description?: string }> = Array.isArray(q.options) ? q.options : []
      const options: PermissionOption[] = choices.map(({ label, description }, i) => ({
        id: String(i), name: description ? `${label} · ${description}` : label, kind: 'allow_once',
      }))
      this.pendingApprovals.set(requestId, {
        upstreamId, options, question: { id: q.id, labels: choices.map(c => c.label), answers },
      })
      this.init.emit({
        type: 'permission.requested', requestId, title: q.question, options,
        interactionKind: 'question', allowCustomInput: true,
      })
    }
  }

  private handleInbound(msg: JsonRpcInbound): void {
    const { method, params } = msg
    if (method === 'serverRequest/resolved') {
      const id = params.requestId
      if (typeof id === 'string' || typeof id === 'number') {
        const before = this.pendingApprovals.size
        this.clearPendingApprovals(id)
        if (before && !this.pendingApprovals.size && !this.cancelled) {
          this.init.emit({ type: 'session.state', state: 'running' })
        }
      }
      return
    }
    const turnObj = params.turn && typeof params.turn === 'object'
      ? params.turn as Record<string, unknown>
      : undefined
    const nativeId = turnObj?.id ?? params.turnId
    const staleTurn = typeof nativeId === 'string' &&
      (nativeId === this.interruptedTurnId || (this.activeTurnId !== null && nativeId !== this.activeTurnId))
    if (method === 'error' && params.willRetry === true) return
    if (method === 'turn/completed' || method === 'turn/failed' || method === 'error') {
      if (staleTurn || (nativeId && !this.turnWaiter)) return
      // A late result from a cancelled turn may race turn/start. Wait for the
      // native ID before deciding; a genuine fast completion must not be lost.
      if (this.turnWaiter && !this.activeTurnId && this.startingTurn) {
        this.earlyTurnResults.push(msg)
        return
      }
    }
    const cancelled = this.cancelled || staleTurn
    const noApproval = cancelled || (this.turnMode && modePolicies[this.turnMode].approvalPolicy === 'never')
    if (msg.kind === 'request' && method === 'item/permissions/requestApproval') {
      // A request sent to the client still needs a human, even in auto-review.
      const requested = params.permissions
      if (noApproval || !requested || typeof requested !== 'object' || Array.isArray(requested)) {
        this.rpc?.respond(msg.id, { permissions: {}, scope: 'turn' })
        return
      }
      const permissions = Object.fromEntries(Object.entries(requested).filter(([, value]) => value != null))
      const requestId = `perm_${crypto.randomUUID()}`
      const options: PermissionOption[] = [
        { id: 'allow', name: '允许本轮使用', kind: 'allow_once' },
        { id: 'reject', name: '拒绝', kind: 'reject_once' },
      ]
      const reason = typeof params.reason === 'string' ? params.reason.trim() : ''
      const title = ['Codex 请求本轮额外权限', reason, JSON.stringify(permissions, null, 2)].filter(Boolean).join('\n')
      this.pendingApprovals.set(requestId, { upstreamId: msg.id, options, permissions })
      this.init.emit({ type: 'session.state', state: 'waiting_permission', detail: reason })
      this.init.emit({ type: 'permission.requested', requestId, title, options })
      return
    }
    if (msg.kind === 'request' && method === 'mcpServer/elicitation/request') {
      // The turn/start result and a request can share a single stdout chunk.
      // Wait for the native id before checking the request's turn.
      if (this.startingTurn && this.turnWaiter && !this.cancelled) {
        this.earlyConfirmations.set(msg.id, params)
        return
      }
      this.requestConnectorConfirmation(msg.id, params)
      return
    }
    if (msg.kind === 'request' && method === 'item/tool/requestUserInput') {
      if (cancelled) this.rpc?.respond(msg.id, { answers: {} })
      else this.requestUserInput(msg.id, params)
      return
    }
    if (method === 'skills/changed') {
      if (this.init.onSlashCommandsChanged && this.rpc?.isAlive()) {
        void this.refreshDynamicSkills(this.rpc)
      }
      return
    }
    if (method === 'thread/tokenUsage/updated') {
      if (cancelled) return
      const { nextTotals, delta } = computeCodexUsageIncrement(params, this.lastTokenTotals)
      this.lastTokenTotals = nextTotals
      if (delta && (delta.inputTokens > 0 || delta.outputTokens > 0)) {
        this.init.emit({
          type: 'usage',
          ...(delta.inputTokens > 0 ? { inputTokens: delta.inputTokens } : {}),
          ...(delta.outputTokens > 0 ? { outputTokens: delta.outputTokens } : {}),
        })
      }
      return
    }
    if (method === 'item/autoApprovalReview/started' || method === 'item/autoApprovalReview/completed') {
      if (cancelled || !this.turnWaiter) return
      for (const ev of formatGuardianReviewEvent(method, params, this.seenTools)) {
        this.init.emit(ev)
      }
      return
    }
    if (method === 'hook/started' || method === 'hook/completed') {
      if (cancelled || !this.turnWaiter) return
      for (const ev of formatCodexHookEvent(method, params, this.seenTools)) {
        this.init.emit(ev)
      }
      return
    }
    if (method === 'thread/compacted') {
      if (cancelled) return
      const compactId = `compact_${typeof params.turnId === 'string' && params.turnId ? params.turnId : crypto.randomUUID()}`
      if (!this.seenTools.has(compactId)) {
        this.seenTools.add(compactId)
        this.init.emit({
          type: 'tool.call',
          toolCallId: compactId,
          title: 'Compact',
          kind: 'think',
          status: 'completed',
        })
        this.init.emit({
          type: 'tool.update',
          toolCallId: compactId,
          title: 'Compact',
          status: 'completed',
          output: '已完成上下文压缩',
        })
      }
      return
    }
    if (method === 'item/fileChange/patchUpdated') {
      if (cancelled || !this.turnWaiter) return
      const itemId = typeof params.itemId === 'string' ? params.itemId : ''
      if (itemId && Array.isArray(params.changes)) {
        const mapped = mapCodexThreadItemEvent(
          'item/started',
          { id: itemId, type: 'fileChange', status: 'inProgress', changes: params.changes },
          this.seenTools,
          this.streamedOutputTools,
        )
        for (const ev of mapped.events) {
          this.init.emit(ev)
        }
      }
      return
    }
    if (method === 'item/mcpToolCall/progress') {
      if (cancelled || !this.turnWaiter) return
      const itemId = typeof params.itemId === 'string' ? params.itemId : ''
      const message = typeof params.message === 'string' ? params.message.trim() : ''
      if (itemId && message) {
        if (!this.seenTools.has(itemId)) {
          this.seenTools.add(itemId)
          this.init.emit({
            type: 'tool.call',
            toolCallId: itemId,
            title: 'MCP Tool',
            kind: 'other',
            status: 'in_progress',
          })
        }
        this.streamedOutputTools.add(itemId)
        this.init.emit({
          type: 'tool.update',
          toolCallId: itemId,
          status: 'in_progress',
          output: message,
        })
      }
      return
    }
    if (method === 'item/started' || method === 'item/agentMessage/delta' || method === 'item/completed') {
      if (cancelled || !this.turnWaiter || (this.activeTurnId && params.turnId && params.turnId !== this.activeTurnId)) return
      const item =
        params.item && typeof params.item === 'object' && !Array.isArray(params.item)
          ? (params.item as Record<string, unknown>)
          : undefined
      if (method === 'item/agentMessage/delta' || item?.type === 'agentMessage') {
        const event = this.assistantMessages?.accept(method, params)
        if (event) this.init.emit(event)
        return
      }
      if (item) {
        const mapped = mapCodexThreadItemEvent(method, item, this.seenTools, this.streamedOutputTools)
        for (const ev of mapped.events) {
          this.init.emit(ev)
        }
        if (mapped.triggerSubagentsHint) {
          const now = Date.now()
          if (now - this.lastSubagentsHintAt > 1_500) {
            this.lastSubagentsHintAt = now
            this.init.onSubagentsHint?.()
          }
        }
      }
      return
    }

    if (
      (method === 'item/reasoning/summaryTextDelta' || method === 'item/reasoning/textDelta') &&
      typeof params.delta === 'string'
    ) {
      this.init.emit({
        type: 'reasoning.delta',
        messageId: `${this.currentMsgId}_think`,
        text: params.delta,
      })
      return
    }

    if (
      method === 'item/commandExecution/outputDelta' ||
      method === 'item/fileChange/outputDelta'
    ) {
      if (cancelled || !this.turnWaiter) return
      const itemId = String(params.itemId ?? 'codex_tool')
      const delta = typeof params.delta === 'string' ? params.delta : ''
      if (!this.seenTools.has(itemId)) {
        this.seenTools.add(itemId)
        this.init.emit({
          type: 'tool.call',
          toolCallId: itemId,
          title: method.includes('fileChange') ? 'Edit' : 'Bash',
          kind: method.includes('fileChange') ? 'edit' : 'execute',
          status: 'in_progress',
        })
      }
      if (delta) {
        this.streamedOutputTools.add(itemId)
        this.init.emit({
          type: 'tool.update',
          toolCallId: itemId,
          status: 'in_progress',
          output: delta,
        })
      }
      return
    }

    if (msg.kind === 'request' && (method === 'item/commandExecution/requestApproval' || method === 'item/fileChange/requestApproval')) {
      // "never" rejects escalations. Do not silently grant new privileges if
      // an older app-server still emits an approval request.
      if (noApproval) {
        this.rpc?.respond(msg.id, { decision: cancelled ? 'cancel' : 'decline' })
        return
      }
      const requestId = `perm_${crypto.randomUUID()}`
      const isFileChange = method === 'item/fileChange/requestApproval'
      const header = isFileChange ? 'Codex 请求修改文件' : 'Codex 请求执行命令'
      const cmd = Array.isArray(params.command)
        ? params.command.join(' ').trim()
        : typeof params.command === 'string'
          ? params.command.trim()
          : ''
      const reason = typeof params.reason === 'string' ? params.reason.trim() : ''
      const detail = [reason, cmd].filter(Boolean).join('\n')
      const title = detail ? `${header}\n${detail}` : header
      const toolCallId = typeof params.itemId === 'string' && params.itemId.trim() ? params.itemId.trim() : undefined
      const rawAmendment = Array.isArray(params.proposedExecpolicyAmendment)
        ? params.proposedExecpolicyAmendment.filter((s): s is string => typeof s === 'string' && s.trim().length > 0)
        : []
      const execpolicyAmendment = !isFileChange && rawAmendment.length > 0 ? rawAmendment : undefined
      const options: PermissionOption[] = [
        { id: 'allow', name: '允许一次', kind: 'allow_once' },
        { id: 'allow_session', name: '本会话始终允许', kind: 'allow_always' },
        ...(execpolicyAmendment
          ? [{ id: 'allow_rule', name: '记住同类规则并允许', kind: 'allow_always' as const }]
          : []),
        { id: 'reject', name: '拒绝', kind: 'reject_once' },
      ]
      this.pendingApprovals.set(requestId, {
        upstreamId: msg.id,
        options,
        ...(execpolicyAmendment ? { execpolicyAmendment } : {}),
      })
      this.init.emit({ type: 'session.state', state: 'waiting_permission', detail: cmd || reason || header })
      this.init.emit({
        type: 'permission.requested',
        requestId,
        ...(toolCallId ? { toolCallId } : {}),
        title,
        options,
      })
      return
    }

    if (msg.kind === 'request') {
      // Codex waits for a reply even when the client does not implement the method.
      this.rpc?.respondError(msg.id, -32601, 'Unsupported Codex server request')
      return
    }

    if (method === 'turn/plan/updated' && Array.isArray(params.plan)) {
      const entries = (params.plan as Array<Record<string, unknown>>)
        .map(item => {
          const content =
            typeof item.step === 'string'
              ? item.step.trim()
              : typeof item.content === 'string'
                ? item.content.trim()
                : ''
          const rawStatus = typeof item.status === 'string' ? item.status.toLowerCase() : 'pending'
          const status =
            rawStatus === 'completed' || rawStatus === 'done'
              ? ('completed' as const)
              : rawStatus === 'inprogress' || rawStatus === 'in_progress'
                ? ('in_progress' as const)
                : ('pending' as const)
          return content ? { content, status } : null
        })
        .filter((e): e is { content: string; status: 'pending' | 'in_progress' | 'completed' } => e !== null)
      if (entries.length > 0) {
        this.init.emit({ type: 'plan.updated', entries })
      }
      return
    }

    if (method === 'item/plan/delta' && typeof params.delta === 'string') {
      this.init.emit({
        type: 'message.assistant.delta',
        messageId: `${this.currentMsgId}_plan`,
        text: params.delta,
      })
      return
    }

    if (method === 'turn/completed') {
      const w = this.turnWaiter
      this.turnWaiter = null
      const errRaw = extractCodexErrorText(params.error ?? turnObj?.error)
      if (turnObj?.status === 'failed' || errRaw) {
        w?.reject(new Error(errRaw || 'Codex turn failed'))
      } else {
        w?.resolve()
      }
      return
    }

    if (method === 'error' || method === 'turn/failed') {
      const errMsg = extractCodexErrorText(params.error ?? params.message ?? params) || 'Codex error'
      if (this.turnWaiter) {
        const w = this.turnWaiter
        this.turnWaiter = null
        w.reject(new Error(errMsg))
      } else {
        this.init.emit({ type: 'error', message: formatEngineTurnError(errMsg) })
      }
    }
  }
}

function extractCodexErrorText(raw: unknown): string | null {
  if (!raw) return null
  if (typeof raw === 'string') return raw.trim() || null
  if (typeof raw === 'object') {
    const obj = raw as Record<string, unknown>
    if (typeof obj.message === 'string' && obj.message.trim()) return obj.message.trim()
    if (typeof obj.error === 'string' && obj.error.trim()) return obj.error.trim()
    if (obj.error && typeof obj.error === 'object') {
      const nested = (obj.error as Record<string, unknown>).message
      if (typeof nested === 'string' && nested.trim()) return nested.trim()
    }
  }
  return null
}
