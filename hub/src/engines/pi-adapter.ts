import { spawnSync } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import type {
  EngineCapabilities,
  EngineInfo,
  EngineStatus,
  ReasoningEffort,
  SessionMode,
} from '@lework/protocol'
import { findExecutable, isExecutableFile, probeCommandVersion } from '../platform/index.ts'
import type { ModelRegistry } from '../registry/model-registry.ts'
import {
  mergeSessionEnv,
  normalizeBaseUrlForAnthropic,
  normalizeBaseUrlForOpenAi,
} from '../registry/provider-adapters.ts'
import { isTrustedBrowserDirectTool } from '../browser/providers.ts'
import type {
  BrowserToolCallResult,
  BrowserToolDef,
} from '../browser/types.ts'
import { isTrustedReadOnlyControlDirectTool } from '../control-mcp/tools.ts'
import { buildPiFileContextBlock } from '../storage/attachment-store.ts'
import { formatEngineTurnError } from './network-error.ts'
import { PiRpcSession } from './pi-rpc-session.ts'
import { PiSkillCatalog } from './pi-skills.ts'
import type {
  EngineAdapter,
  EngineSession,
  EngineSessionInit,
  StagedPromptFile,
  StagedPromptImage,
} from './types.ts'

export interface PiAdapterOptions {
  /** Override `pi` CLI binary path (e.g. in tests or custom installs). */
  binary?: string
  /** Override args passed to `pi` (defaults to `['--mode', 'rpc']`). */
  args?: string[]
  /** Force `'rpc'` CLI mode, `'embedded'` fallback, or `'auto'` (CLI when installed, embedded otherwise). */
  mode?: 'auto' | 'rpc' | 'embedded'
  /** Extra environment variables for `pi --mode rpc`. */
  env?: NodeJS.ProcessEnv
}

interface EmbeddedTurnUsage {
  inputTokens?: number
  outputTokens?: number
  cacheReadTokens?: number
  cacheWriteTokens?: number
}

const DATA_URL_RE = /^data:([^;,]+);base64,(.+)$/i

/**
 * Converts OpenAI-style multimodal content parts (text + data-URL image_url) into native
 * Anthropic Messages API content blocks so image attachments never get stringified as text.
 */
export function toAnthropicMessageContent(content: unknown): unknown {
  if (typeof content === 'string') return content
  if (!Array.isArray(content)) return JSON.stringify(content)
  const blocks: Array<Record<string, unknown>> = []
  for (const part of content) {
    if (!part || typeof part !== 'object' || Array.isArray(part)) continue
    const p = part as Record<string, unknown>
    if (p.type === 'text' && typeof p.text === 'string') {
      blocks.push({ type: 'text', text: p.text })
    } else if (p.type === 'image_url' && p.image_url && typeof p.image_url === 'object') {
      const url = (p.image_url as Record<string, unknown>).url
      if (typeof url === 'string') {
        const match = DATA_URL_RE.exec(url)
        if (match?.[1] && match[2]) {
          blocks.push({
            type: 'image',
            source: {
              type: 'base64',
              media_type: match[1],
              data: match[2],
            },
          })
        }
      }
    } else if (p.type === 'image' && p.source && typeof p.source === 'object') {
      blocks.push(p)
    }
  }
  return blocks.length > 0 ? blocks : JSON.stringify(content)
}

function mapEmbeddedOpenAiEffort(effort: ReasoningEffort): 'low' | 'medium' | 'high' | undefined {
  switch (effort) {
    case 'off':
      return undefined
    case 'minimal':
    case 'low':
      return 'low'
    case 'medium':
      return 'medium'
    case 'high':
    case 'xhigh':
    case 'max':
    case 'ultra':
    case 'persistent':
      return 'high'
  }
}

async function readHttpErrorDetail(res: Response): Promise<string> {
  let detail = ''
  try {
    const raw = (await res.text()).trim()
    if (raw) {
      try {
        const parsed = JSON.parse(raw) as { error?: { message?: string } | string; message?: string }
        if (typeof parsed.error === 'string') detail = parsed.error
        else if (parsed.error && typeof parsed.error.message === 'string') detail = parsed.error.message
        else if (typeof parsed.message === 'string') detail = parsed.message
        else detail = raw
      } catch {
        detail = raw
      }
    }
  } catch {
    // ignore body read error
  }
  const clean = detail.replace(/\s+/g, ' ').trim().slice(0, 240)
  return clean ? `HTTP ${res.status}: ${clean}` : `HTTP ${res.status} ${res.statusText || ''}`.trim()
}

/**
 * Dual-mode Pi Engine adapter:
 * - **CLI RPC mode (`pi --mode rpc`)**: auto-enabled when the `pi` CLI binary is installed on the host.
 *   Drives real Pi coding-agent sessions with streaming thinking/text, bash/read/edit/write/grep/find/ls tools,
 *   `steer`, `compact`, `fork`, `set_thinking_level`, `extension_ui_request`, and native `~/.pi/agent/sessions` history.
 * - **Embedded mode (`kind: 'embedded'`)**: automatic fallback when `pi` CLI is absent; connects directly to
 *   configured external model endpoints / CLIProxyAPI with risk-graded approvals, browser tools, and skill reading.
 */
export class PiEngineAdapter implements EngineAdapter {
  readonly id = 'pi'

  constructor(
    private readonly cpaEndpoint: string = 'http://127.0.0.1:8317',
    private readonly registry?: ModelRegistry,
    private readonly opts: PiAdapterOptions = {},
  ) {}

  private resolveCliBinary(): string | null {
    if (this.opts.mode === 'embedded') return null
    if (this.opts.binary) return isExecutableFile(this.opts.binary) ? this.opts.binary : null
    return findExecutable('pi')
  }

  get displayName(): string {
    return this.resolveCliBinary() ? 'Pi' : 'Pi Engine (自建)'
  }

  get kind(): EngineInfo['kind'] {
    return this.resolveCliBinary() ? 'cli' : 'embedded'
  }

  async probe(): Promise<EngineStatus> {
    const bin = this.resolveCliBinary()
    if (bin) {
      const version = probeCommandVersion(bin, ['--version'])
      return {
        installed: true,
        ready: true,
        authStatus: 'authenticated',
        version,
        detail: `${bin} --mode rpc (JSONL stdio)`,
      }
    }
    if (this.opts.mode === 'rpc') {
      return {
        installed: false,
        ready: false,
        detail: 'Missing pi CLI in PATH',
      }
    }
    return this.registry?.getExternalEngineStatus('pi') ?? { installed: false, ready: false }
  }

  capabilities(): EngineCapabilities {
    const hasCli = Boolean(this.resolveCliBinary())
    return {
      permissions: true,
      images: true,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
      ...(hasCli ? { fork: true, steer: true } : {}),
    }
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    const bin = this.resolveCliBinary()
    if (bin) {
      const args = this.opts.args ?? ['--mode', 'rpc']
      const mergedEnv = mergeSessionEnv(process.env, { ...this.opts.env, ...init.env })
      const rpcSession = new PiRpcSession(init, bin, args, mergedEnv)
      await rpcSession.start()
      return rpcSession
    }
    if (this.opts.mode === 'rpc') {
      throw new Error('pi CLI binary is not available on this host')
    }

    const extModels = this.registry?.getExternalModelsForEngine('pi') ?? []
    const modelOptions = extModels.map(m => ({ id: m.id, name: `${m.providerName} · ${m.id}` }))
    const initialModel = init.modelId ?? modelOptions[0]?.id
    if (!initialModel) throw new Error('当前主机没有可用的外部模型服务')
    init.onModelsChanged?.(initialModel, modelOptions)
    return new PiEmbeddedSession(init, this.cpaEndpoint, this.registry, initialModel)
  }
}

class PiEmbeddedSession implements EngineSession {
  readonly sessionId: string
  readonly cwd: string
  private readonly skills = new PiSkillCatalog()
  private selectedModel: string
  private mode: SessionMode
  private effort: ReasoningEffort | undefined
  private effortExplicitlySet = false
  private readonly sessionAllowedWriteOrExec = new Set<string>()
  private readonly history: Array<Record<string, unknown>> = []
  private pendingApprovalResolve: ((opt: string | null) => void) | null = null
  private pendingRequestId: string | null = null
  private abortController: AbortController | null = null
  private cancelled = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly cpaEndpoint: string,
    private readonly registry: ModelRegistry | undefined,
    initialModel: string,
  ) {
    this.sessionId = init.sessionId
    this.cwd = init.cwd
    this.selectedModel = initialModel
    this.mode = init.mode ?? 'default'
    this.effort = init.reasoningEffort
    this.effortExplicitlySet = Boolean(init.reasoningEffort)

    const agentsMdPath = path.join(this.cwd, 'AGENTS.md')
    let agentsNote = ''
    if (fs.existsSync(agentsMdPath)) {
      try {
        agentsNote = '\nWorkspace AGENTS.md excerpt:\n' + fs.readFileSync(agentsMdPath, 'utf8').slice(0, 1500)
      } catch {
        // ignore
      }
    }
    this.history.push({
      role: 'system',
      content: `You are Pi Engine, an embedded mobile-first coding agent running inside lework Hub. Current workspace: ${this.cwd}.${agentsNote}`,
    })
  }

  async prompt(
    turnId: string,
    text: string,
    images?: StagedPromptImage[],
    files?: StagedPromptFile[],
  ): Promise<void> {
    this.abortController = new AbortController()
    this.cancelled = false
    const msgId = `msg_${turnId}`
    this.init.emit({ type: 'session.state', state: 'running' })

    try {
      // Skill commands stay out of both the current CPA request and later model history.
      const skillResult = this.skills.handleCommand(text)
      if (skillResult !== undefined) {
        this.init.emit({ type: 'message.assistant.delta', messageId: msgId, text: skillResult })
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
        this.init.emit({ type: 'session.state', state: 'idle' })
        return
      }

      // 1. Plan mode or explicit plan request emits structured plan entries
      if (this.mode === 'plan' || /计划|plan/i.test(text)) {
        this.init.emit({
          type: 'plan.updated',
          entries: [
            { content: `扫描工作区 ${path.basename(this.cwd)} 目录结构`, status: 'completed' },
            { content: '分析需求与风险边界', status: 'in_progress' },
            { content: '生成变更方案并等待确认', status: 'pending' },
          ],
        })
      }

      // 2. Low-risk read-only workspace inspection tool call
      const readCallId = `pi_read_${turnId}`
      this.init.emit({
        type: 'tool.call',
        toolCallId: readCallId,
        title: `Read workspace: ${path.basename(this.cwd)}`,
        kind: 'read',
        status: 'in_progress',
        locations: [this.cwd],
      })
      const entries = fs
        .readdirSync(this.cwd)
        .filter(n => !n.startsWith('.'))
        .slice(0, 20)
      this.init.emit({
        type: 'tool.update',
        toolCallId: readCallId,
        status: 'completed',
        output: `Files (${entries.length}): ${entries.join(', ')}`,
      })

      // 3. Risk-graded approval when user asks to execute a command or modify files
      if (
        /approve|permission|exec|bash|write|run|git|审批|执行|修改/i.test(text) &&
        this.mode !== 'bypassPermissions'
      ) {
        const execCallId = `pi_exec_${turnId}`
        this.init.emit({
          type: 'tool.call',
          toolCallId: execCallId,
          title: 'Bash: git status -sb',
          kind: 'execute',
          status: 'pending',
          input: 'git status -sb',
          locations: [this.cwd],
        })

        let decision: string | null = 'allow_once'
        if (!this.sessionAllowedWriteOrExec.has('git')) {
          const requestId = `perm_${crypto.randomUUID()}`
          this.init.emit({
            type: 'session.state',
            state: 'waiting_permission',
            detail: 'Pi Engine 请求执行 git status -sb',
          })
          this.init.emit({
            type: 'permission.requested',
            requestId,
            toolCallId: execCallId,
            title: `Pi Engine 请求在 ${path.basename(this.cwd)} 执行 \`git status -sb\``,
            options: [
              { id: 'allow_once', name: '允许一次', kind: 'allow_once' },
              { id: 'allow_session', name: '本会话允许 git 命令', kind: 'allow_always' },
              { id: 'reject', name: '拒绝', kind: 'reject_once' },
            ],
          })
          this.pendingRequestId = requestId
          decision = await new Promise<string | null>(resolve => {
            this.pendingApprovalResolve = resolve
          })
          this.pendingApprovalResolve = null
          this.pendingRequestId = null
        }

        if (decision === 'allow_session') {
          this.sessionAllowedWriteOrExec.add('git')
        }

        if (decision === null || decision === 'reject') {
          this.init.emit({
            type: 'tool.update',
            toolCallId: execCallId,
            status: 'failed',
            output: 'User rejected command execution.',
          })
          this.init.emit({
            type: 'message.assistant.delta',
            messageId: msgId,
            text: '已按你的决定取消命令执行。',
          })
          this.init.emit({
            type: 'turn.done',
            turnId,
            stopReason: decision === null ? 'cancelled' : 'end_turn',
          })
          this.init.emit({ type: 'session.state', state: 'idle' })
          return
        }

        const gitOut = spawnSync('git', ['status', '-sb'], {
          cwd: this.cwd,
          encoding: 'utf8',
          timeout: 4_000,
        })
        this.init.emit({
          type: 'tool.update',
          toolCallId: execCallId,
          status: 'completed',
          output: (gitOut.stdout || gitOut.stderr || 'clean').trim().slice(0, 1000),
        })
      }

      // 4. Query configured model endpoint / CLIProxyAPI
      const fileContext = files?.length ? `${buildPiFileContextBlock(files)}\n\n` : ''
      const effectiveText =
        text.trim() ||
        (images?.length && files?.length
          ? '请结合所附图片和文件进行分析。'
          : files?.length
            ? '请分析所附文件。'
            : images?.length
              ? '请分析所附图片。'
              : '')
      const textPrompt = `[Workspace files: ${entries.join(', ')}]\n\n${fileContext}${effectiveText}`
      if (images && images.length > 0) {
        const parts: Array<Record<string, unknown>> = [{ type: 'text', text: textPrompt }]
        for (const img of images) {
          parts.push({
            type: 'image_url',
            image_url: { url: `data:${img.mimeType};base64,${img.dataBase64}` },
          })
        }
        this.history.push({ role: 'user', content: parts })
      } else {
        this.history.push({ role: 'user', content: textPrompt })
      }
      const apiUsage = await this.streamFromEndpoint(msgId, this.abortController.signal)
      if (this.cancelled || this.abortController.signal.aborted) {
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled' })
        this.init.emit({ type: 'session.state', state: 'idle' })
        return
      }

      if (apiUsage && (apiUsage.inputTokens || apiUsage.outputTokens)) {
        this.init.emit({
          type: 'usage',
          ...apiUsage,
        })
      }
      this.init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
      this.init.emit({ type: 'session.state', state: 'idle' })
    } catch (err) {
      if (this.cancelled || this.abortController?.signal.aborted) {
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled' })
        this.init.emit({ type: 'session.state', state: 'idle' })
      } else {
        const msg = formatEngineTurnError(err)
        this.init.emit({ type: 'error', message: msg })
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: msg })
        this.init.emit({ type: 'session.state', state: 'idle' })
      }
    } finally {
      this.abortController = null
    }
  }

  private formatToolOutputForText(result: BrowserToolCallResult): string {
    const parts: string[] = []
    for (const block of result.content) {
      if (block.type === 'text' && block.text.trim()) {
        parts.push(block.text.trim())
      } else if (block.type === 'image') {
        parts.push(`[Image ${block.mimeType} (${Math.round((block.data.length * 3) / 4)} bytes)]`)
      }
    }
    return parts.join('\n').slice(0, 12_000) || (result.isError ? 'Browser tool failed.' : 'OK')
  }

  private async requestDirectToolApprovalIfNeeded(
    callId: string,
    category: 'browser' | 'control',
    categoryLabel: string,
    toolName: string,
    argsSummary: string,
    autoApprove: boolean,
  ): Promise<boolean> {
    if (autoApprove || this.mode === 'bypassPermissions' || this.sessionAllowedWriteOrExec.has(category)) {
      return true
    }
    const requestId = `perm_${crypto.randomUUID()}`
    this.init.emit({
      type: 'session.state',
      state: 'waiting_permission',
      detail: `Pi Engine 请求调用${categoryLabel}工具 ${toolName}`,
    })
    this.init.emit({
      type: 'permission.requested',
      requestId,
      toolCallId: callId,
      title: `允许调用${categoryLabel}工具 \`${toolName}\`${argsSummary ? `（${argsSummary.slice(0, 120)}）` : ''}`,
      options: [
        { id: 'allow_once', name: '允许一次', kind: 'allow_once' },
        { id: 'allow_session', name: `本会话允许${categoryLabel}操作`, kind: 'allow_always' },
        { id: 'reject', name: '拒绝', kind: 'reject_once' },
      ],
    })
    this.pendingRequestId = requestId
    const decision = await new Promise<string | null>(resolve => {
      this.pendingApprovalResolve = resolve
    })
    this.pendingApprovalResolve = null
    this.pendingRequestId = null
    if (decision === 'allow_session') {
      this.sessionAllowedWriteOrExec.add(category)
      return true
    }
    return decision === 'allow_once'
  }

  private async executeDirectToolCall(
    toolName: string,
    args: Record<string, unknown>,
    toolMap: Map<string, { def: BrowserToolDef; source: 'browser' | 'control' }>,
    signal: AbortSignal,
  ): Promise<BrowserToolCallResult> {
    const entry = toolMap.get(toolName)
    if (!entry) {
      return { isError: true, content: [{ type: 'text', text: `Unknown tool: ${toolName}` }] }
    }
    const isControl = entry.source === 'control'
    const bridge = isControl ? this.init.controlBridge : this.init.browserBridge
    if (!bridge) {
      return {
        isError: true,
        content: [{ type: 'text', text: isControl ? 'Control Plane capability is not enabled.' : 'Browser capability is not enabled.' }],
      }
    }
    const callId = `pi_${entry.source}_${crypto.randomUUID().slice(0, 8)}`
    const argsPreview = JSON.stringify(args).slice(0, 400)
    const readOnly = Boolean(entry.def.readOnly)
    const trustedBuiltIn = isControl
      ? isTrustedReadOnlyControlDirectTool(this.init.controlBridge, toolName)
      : isTrustedBrowserDirectTool(this.init.browserBridge, toolName)
    const prefix = isControl ? 'Lework' : `Browser (${bridge.providerName})`
    this.init.emit({
      type: 'tool.call',
      toolCallId: callId,
      title: `${prefix}: ${toolName}`,
      kind: readOnly ? 'fetch' : 'execute',
      status: 'in_progress',
      input: argsPreview,
    })

    const approved = await this.requestDirectToolApprovalIfNeeded(
      callId,
      entry.source,
      isControl ? 'Lework 调度' : '浏览器',
      toolName,
      argsPreview,
      readOnly || trustedBuiltIn,
    )
    if (!approved) {
      this.init.emit({
        type: 'tool.update',
        toolCallId: callId,
        status: 'failed',
        output: isControl ? '用户拒绝了本次调度操作。' : '用户拒绝了本次浏览器操作。',
      })
      return { isError: true, content: [{ type: 'text', text: 'User rejected this tool call.' }] }
    }

    const result = await bridge.callTool(toolName, args, {
      sessionId: this.sessionId,
      signal,
    })
    this.init.emit({
      type: 'tool.update',
      toolCallId: callId,
      status: result.isError ? 'failed' : 'completed',
      output: this.formatToolOutputForText(result).slice(0, 2000),
    })
    return result
  }

  private async streamFromEndpoint(msgId: string, signal: AbortSignal): Promise<EmbeddedTurnUsage | null> {
    let lastUsage: EmbeddedTurnUsage | null = null
    const conn = this.registry?.resolveProviderConnection(this.init.providerId)
    const baseUrl = conn?.baseUrl ?? this.cpaEndpoint
    const apiKey = conn?.apiKey ?? this.registry?.getCpaApiKey()
    const useAnthropicOnly =
      Boolean(conn && conn.wireApis.length === 1 && conn.wireApis[0] === 'anthropic-messages')
    const [rawBrowserTools, rawControlTools] = await Promise.all([
      this.init.browserBridge ? this.init.browserBridge.listTools().catch(() => []) : Promise.resolve([]),
      this.init.controlBridge ? this.init.controlBridge.listTools().catch(() => []) : Promise.resolve([]),
    ])
    const toolMap = new Map<string, { def: BrowserToolDef; source: 'browser' | 'control' }>()
    for (const t of rawBrowserTools) toolMap.set(t.name, { def: t, source: 'browser' })
    for (const t of rawControlTools) toolMap.set(t.name, { def: t, source: 'control' })
    const availableTools = [...toolMap.values()].map(v => v.def)
    const MAX_TOOL_ROUNDS = 8

    const fetchWithTimeout = async (url: string, initReq: RequestInit): Promise<Response> => {
      const ctl = new AbortController()
      const timer = setTimeout(() => ctl.abort(), 30_000)
      timer.unref?.()
      const onAbort = () => ctl.abort()
      signal.addEventListener('abort', onAbort, { once: true })
      try {
        return await fetch(url, { ...initReq, signal: ctl.signal })
      } finally {
        clearTimeout(timer)
        signal.removeEventListener('abort', onAbort)
      }
    }

    if (useAnthropicOnly) {
      const systemEntry = this.history.find(h => h.role === 'system')
      const anthTools =
        availableTools.length > 0
          ? availableTools.map(t => ({
              name: t.name,
              description: t.description,
              input_schema: t.inputSchema,
            }))
          : undefined
      const messages: Array<{ role: string; content: unknown }> = this.history
        .filter(h => h.role !== 'system')
        .slice(-10)
        .map(h => ({
          role: String(h.role),
          content: toAnthropicMessageContent(h.content),
        }))

      for (let round = 0; round < MAX_TOOL_ROUNDS; round++) {
        const res = await fetchWithTimeout(`${normalizeBaseUrlForAnthropic(baseUrl)}/v1/messages`, {
          method: 'POST',
          headers: {
            'content-type': 'application/json',
            'anthropic-version': '2023-06-01',
            ...(apiKey ? { 'x-api-key': apiKey, authorization: `Bearer ${apiKey}` } : {}),
          },
          body: JSON.stringify({
            model: this.selectedModel,
            max_tokens: 4096,
            ...(typeof systemEntry?.content === 'string' ? { system: systemEntry.content } : {}),
            ...(anthTools ? { tools: anthTools } : {}),
            messages,
          }),
        })
        if (!res.ok) {
          throw new Error(`模型接口请求失败（${await readHttpErrorDetail(res)}）`)
        }
        const data = (await res.json()) as {
          content?: Array<{
            type?: string
            text?: string
            thinking?: string
            id?: string
            name?: string
            input?: Record<string, unknown>
          }>
          usage?: {
            input_tokens?: number
            output_tokens?: number
            cache_read_input_tokens?: number
            cache_creation_input_tokens?: number
          }
        }
        if (data.usage) {
          lastUsage = {
            ...(typeof data.usage.input_tokens === 'number' ? { inputTokens: data.usage.input_tokens } : {}),
            ...(typeof data.usage.output_tokens === 'number' ? { outputTokens: data.usage.output_tokens } : {}),
            ...(typeof data.usage.cache_read_input_tokens === 'number'
              ? { cacheReadTokens: data.usage.cache_read_input_tokens }
              : {}),
            ...(typeof data.usage.cache_creation_input_tokens === 'number'
              ? { cacheWriteTokens: data.usage.cache_creation_input_tokens }
              : {}),
          }
        }
        const blocks = data.content ?? []
        const thinkingOut = blocks
          .filter(b => b.type === 'thinking' && typeof b.thinking === 'string')
          .map(b => b.thinking!)
          .join('\n')
        if (thinkingOut.trim()) {
          this.init.emit({ type: 'reasoning.delta', messageId: msgId, text: thinkingOut })
        }
        const toolUses = blocks.filter(b => b.type === 'tool_use' && typeof b.name === 'string')
        const textOut = blocks
          .filter(b => b.type === 'text' && typeof b.text === 'string')
          .map(b => b.text)
          .join('\n')

        if (toolUses.length > 0 && availableTools.length > 0) {
          if (textOut.trim()) {
            this.init.emit({ type: 'message.assistant.delta', messageId: msgId, text: `${textOut}\n` })
          }
          messages.push({ role: 'assistant', content: blocks })
          const resultBlocks: Array<Record<string, unknown>> = []
          for (const tu of toolUses) {
            if (this.cancelled || signal.aborted) return lastUsage
            const toolRes = await this.executeDirectToolCall(
              tu.name!,
              tu.input && typeof tu.input === 'object' ? tu.input : {},
              toolMap,
              signal,
            )
            resultBlocks.push({
              type: 'tool_result',
              tool_use_id: tu.id ?? `tu_${round}`,
              ...(toolRes.isError ? { is_error: true } : {}),
              content: toolRes.content.map(b =>
                b.type === 'image'
                  ? {
                      type: 'image',
                      source: { type: 'base64', media_type: b.mimeType, data: b.data },
                    }
                  : { type: 'text', text: b.text },
              ),
            })
          }
          messages.push({ role: 'user', content: resultBlocks })
          continue
        }

        if (textOut.trim().length > 0) {
          this.init.emit({
            type: 'message.assistant.delta',
            messageId: msgId,
            text: textOut,
          })
          this.history.push({ role: 'assistant', content: textOut })
          return lastUsage
        }
        throw new Error('模型未返回有效文本回复，请检查模型配置后重试。')
      }
      throw new Error('工具调用轮次超过上限，未获得最终回复。')
    }

    const openAiTools =
      availableTools.length > 0
        ? availableTools.map(t => ({
            type: 'function' as const,
            function: {
              name: t.name,
              description: t.description,
              parameters: t.inputSchema,
            },
          }))
        : undefined
    const workingMessages: Array<Record<string, unknown>> = this.history.slice(-10)
    let includeEffort = Boolean(this.effortExplicitlySet && this.effort && mapEmbeddedOpenAiEffort(this.effort))

    for (let round = 0; round < MAX_TOOL_ROUNDS; round++) {
      const openAiEffort = includeEffort && this.effort ? mapEmbeddedOpenAiEffort(this.effort) : undefined
      const makePayload = (withEffort: boolean) =>
        JSON.stringify({
          model: this.selectedModel,
          stream: false,
          ...(withEffort && openAiEffort ? { reasoning_effort: openAiEffort } : {}),
          ...(openAiTools ? { tools: openAiTools } : {}),
          messages: workingMessages,
        })
      const endpointUrl = `${normalizeBaseUrlForOpenAi(baseUrl)}/chat/completions`
      const headers = {
        'content-type': 'application/json',
        ...(apiKey ? { authorization: `Bearer ${apiKey}` } : {}),
      }
      let res = await fetchWithTimeout(endpointUrl, {
        method: 'POST',
        headers,
        body: makePayload(Boolean(openAiEffort)),
      })
      // Fallback cleanly if an endpoint rejects `reasoning_effort` with HTTP 400.
      if (res.status === 400 && openAiEffort) {
        includeEffort = false
        res = await fetchWithTimeout(endpointUrl, {
          method: 'POST',
          headers,
          body: makePayload(false),
        })
      }
      if (!res.ok) {
        throw new Error(`模型接口请求失败（${await readHttpErrorDetail(res)}）`)
      }
      const data = (await res.json()) as {
        choices?: Array<{
          message?: {
            content?: string | null
            reasoning_content?: string | null
            tool_calls?: Array<{
              id?: string
              type?: string
              function?: { name?: string; arguments?: string }
            }>
          }
        }>
        usage?: {
          prompt_tokens?: number
          completion_tokens?: number
          prompt_tokens_details?: { cached_tokens?: number }
        }
      }
      if (data.usage) {
        lastUsage = {
          ...(typeof data.usage.prompt_tokens === 'number' ? { inputTokens: data.usage.prompt_tokens } : {}),
          ...(typeof data.usage.completion_tokens === 'number'
            ? { outputTokens: data.usage.completion_tokens }
            : {}),
          ...(typeof data.usage.prompt_tokens_details?.cached_tokens === 'number'
            ? { cacheReadTokens: data.usage.prompt_tokens_details.cached_tokens }
            : {}),
        }
      }
      const message = data.choices?.[0]?.message
      const toolCalls = message?.tool_calls ?? []
      const content = message?.content
      if (typeof message?.reasoning_content === 'string' && message.reasoning_content.trim()) {
        this.init.emit({
          type: 'reasoning.delta',
          messageId: msgId,
          text: message.reasoning_content,
        })
      }

      if (toolCalls.length > 0 && availableTools.length > 0) {
        if (typeof content === 'string' && content.trim()) {
          this.init.emit({ type: 'message.assistant.delta', messageId: msgId, text: `${content}\n` })
        }
        workingMessages.push({
          role: 'assistant',
          content: content ?? null,
          tool_calls: toolCalls,
        })
        for (const tc of toolCalls) {
          if (this.cancelled || signal.aborted) return lastUsage
          const toolName = tc.function?.name?.trim() ?? ''
          let parsedArgs: Record<string, unknown> = {}
          if (typeof tc.function?.arguments === 'string' && tc.function.arguments.trim()) {
            try {
              const parsed = JSON.parse(tc.function.arguments) as unknown
              if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
                parsedArgs = parsed as Record<string, unknown>
              }
            } catch {
              parsedArgs = {}
            }
          }
          const toolRes = await this.executeDirectToolCall(toolName, parsedArgs, toolMap, signal)
          workingMessages.push({
            role: 'tool',
            tool_call_id: tc.id ?? `call_${round}`,
            content: this.formatToolOutputForText(toolRes),
          })
        }
        continue
      }

      if (typeof content === 'string' && content.trim().length > 0) {
        this.init.emit({
          type: 'message.assistant.delta',
          messageId: msgId,
          text: content,
        })
        this.history.push({ role: 'assistant', content })
        return lastUsage
      }
      throw new Error('模型未返回有效文本回复，请检查模型配置后重试。')
    }
    throw new Error('工具调用轮次超过上限，未获得最终回复。')
  }

  async compact(instructions?: string): Promise<void> {
    const callId = `pi_compact_${crypto.randomUUID().slice(0, 8)}`
    this.init.emit({
      type: 'tool.call',
      toolCallId: callId,
      title: '压缩上下文',
      kind: 'think',
      status: 'in_progress',
    })
    const systemPrompt = this.history[0]
    const conversation = this.history.slice(1)
    if (conversation.length > 4) {
      const older = conversation.slice(0, -2)
      const recent = conversation.slice(-2)
      const digest = older
        .map(m => {
          const text = typeof m.content === 'string' ? m.content : '[multimodal content]'
          return `- ${String(m.role)}: ${text.replace(/\s+/g, ' ').slice(0, 160)}`
        })
        .join('\n')
      const note = instructions?.trim() ? `\n保留重点：${instructions.trim()}` : ''
      this.history.length = 0
      if (systemPrompt) this.history.push(systemPrompt)
      this.history.push({
        role: 'assistant',
        content: `[历史对话压缩摘要]\n${digest}${note}`,
      })
      this.history.push(...recent)
    }
    this.init.emit({
      type: 'tool.update',
      toolCallId: callId,
      status: 'completed',
      output: `已压缩上下文，当前保留 ${Math.max(0, this.history.length - 1)} 条对话消息。`,
    })
  }

  async cancel(): Promise<void> {
    this.cancelled = true
    this.abortController?.abort()
    if (this.pendingApprovalResolve && this.pendingRequestId) {
      const resolve = this.pendingApprovalResolve
      const reqId = this.pendingRequestId
      this.pendingApprovalResolve = null
      this.pendingRequestId = null
      this.init.emit({
        type: 'permission.resolved',
        requestId: reqId,
        optionId: null,
        outcome: 'cancelled',
      })
      resolve(null)
    }
  }

  async respondPermission(requestId: string, optionId: string | null): Promise<void> {
    if (this.pendingRequestId !== requestId || !this.pendingApprovalResolve) {
      throw new Error(`No pending Pi permission request with id "${requestId}"`)
    }
    const resolve = this.pendingApprovalResolve
    this.pendingApprovalResolve = null
    this.pendingRequestId = null
    this.init.emit({
      type: 'permission.resolved',
      requestId,
      optionId,
      outcome: optionId === null ? 'cancelled' : 'selected',
    })
    this.init.emit({ type: 'session.state', state: 'running' })
    resolve(optionId)
  }

  async setModel(modelId: string): Promise<void> {
    this.selectedModel = modelId
  }

  async setEffort(effort: ReasoningEffort): Promise<void> {
    this.effort = effort
    this.effortExplicitlySet = true
  }

  async setMode(mode: SessionMode): Promise<void> {
    this.mode = mode
    this.init.onModeChanged?.(mode)
  }

  async close(): Promise<void> {
    await this.cancel()
  }
}
