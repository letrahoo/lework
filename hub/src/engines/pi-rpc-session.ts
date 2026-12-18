import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import type {
  AgentEventBody,
  EngineModelSpec,
  ModelOption,
  PermissionOption,
  ReasoningEffort,
  SessionMode,
  SlashCommandInfo,
} from '@lework/protocol'
import { augmentedPathEnv } from '../platform/index.ts'
import { buildPiFileContextBlock } from '../storage/attachment-store.ts'
import {
  parseHostEffort,
  setCachedPiCatalog,
  sortReasoningEfforts,
} from '../storage/host-history/engine-settings.ts'
import { mapEffortToAcpOption } from './acp-helpers.ts'
import { formatEngineTurnError } from './network-error.ts'
import type {
  EngineSession,
  EngineSessionInit,
  StagedPromptFile,
  StagedPromptImage,
} from './types.ts'

const PI_THINKING_LEVELS = ['off', 'minimal', 'low', 'medium', 'high', 'xhigh'] as const

interface PendingRpcRequest {
  resolve: (data: Record<string, unknown> | null) => void
  reject: (err: Error) => void
  timer?: NodeJS.Timeout
}

interface PendingPiUiInteraction {
  requestId: string
  upstreamId: string
  method: 'select' | 'confirm' | 'input' | 'editor'
  options: PermissionOption[]
  choiceValues?: Map<string, string>
}

interface DiscoveredPiModel {
  id: string
  name: string
  provider: string
  reasoning?: boolean
}

function asRecord(v: unknown): Record<string, unknown> | null {
  return v && typeof v === 'object' && !Array.isArray(v) ? (v as Record<string, unknown>) : null
}

function asNonEmptyString(v: unknown): string | undefined {
  return typeof v === 'string' && v.trim() ? v.trim() : undefined
}

function asNumber(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined
}

type PiToolKind = Extract<AgentEventBody, { type: 'tool.call' }>['kind']

function mapPiToolKind(toolName: string): PiToolKind {
  const lower = toolName.trim().toLowerCase()
  if (lower === 'read' || lower === 'read_file' || lower === 'ls') return 'read'
  if (lower === 'edit' || lower === 'write' || lower === 'edit_file' || lower === 'write_file') return 'edit'
  if (lower === 'bash' || lower === 'shell' || lower === 'execute') return 'execute'
  if (lower === 'grep' || lower === 'find' || lower === 'glob' || lower === 'search') return 'search'
  if (lower === 'fetch' || lower === 'web_fetch' || lower === 'web_search') return 'fetch'
  return 'other'
}

function formatPiToolResult(raw: unknown): string | undefined {
  if (raw === undefined || raw === null) return undefined
  if (typeof raw === 'string') return raw.slice(0, 8_000)
  const obj = asRecord(raw)
  if (obj && Array.isArray(obj.content)) {
    const parts: string[] = []
    for (const block of obj.content) {
      const b = asRecord(block)
      if (!b) continue
      if (typeof b.text === 'string' && b.text) parts.push(b.text)
      else if (b.type === 'image') parts.push(`[Image ${typeof b.mimeType === 'string' ? b.mimeType : ''}]`)
    }
    if (parts.length > 0) return parts.join('\n').slice(0, 8_000)
  }
  try {
    return JSON.stringify(raw).slice(0, 8_000)
  } catch {
    return String(raw).slice(0, 8_000)
  }
}

function extractPiLocations(args: unknown): string[] | undefined {
  const obj = asRecord(args)
  if (!obj) return undefined
  const p = asNonEmptyString(obj.path ?? obj.file_path ?? obj.filePath)
  return p ? [p] : undefined
}

function resolvePiSessionFileById(nativeId: string, homeDir?: string): string | undefined {
  if (!nativeId) return undefined
  if (nativeId.endsWith('.jsonl') && fs.existsSync(nativeId)) return nativeId
  const agentDir =
    process.env.PI_CODING_AGENT_DIR?.trim() ||
    path.join(homeDir ?? process.env.HOME ?? os.homedir(), '.pi', 'agent')
  const sessionsRoot = path.join(agentDir, 'sessions')
  if (!fs.existsSync(sessionsRoot)) return undefined

  const stack = [sessionsRoot]
  let scanned = 0
  while (stack.length > 0 && scanned < 400) {
    const dir = stack.pop()!
    let entries: fs.Dirent[]
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true })
    } catch {
      continue
    }
    for (const ent of entries) {
      const full = path.join(dir, ent.name)
      if (ent.isDirectory()) {
        stack.push(full)
      } else if (ent.isFile() && ent.name.endsWith('.jsonl')) {
        scanned++
        if (ent.name.includes(nativeId)) return full
        try {
          const fd = fs.openSync(full, 'r')
          try {
            const buf = Buffer.alloc(1024)
            const bytes = fs.readSync(fd, buf, 0, buf.length, 0)
            const firstLine = buf.toString('utf8', 0, bytes).split('\n')[0] ?? ''
            if (firstLine.includes(`"${nativeId}"`)) return full
          } finally {
            fs.closeSync(fd)
          }
        } catch {
          // ignore unreadable session file
        }
      }
    }
  }
  return undefined
}

/**
 * Real `pi --mode rpc` child-process JSONL session adapter.
 * Uses strict `\n`-only line framing (never Node `readline`, which splits on U+2028/U+2029).
 */
export class PiRpcSession implements EngineSession {
  readonly sessionId: string
  readonly cwd: string

  private proc: ChildProcessWithoutNullStreams | null = null
  private stdoutBuf = ''
  private stderrChunks: string[] = []
  private reqSeq = 0
  private readonly pending = new Map<string, PendingRpcRequest>()
  private readonly pendingUi = new Map<string, PendingPiUiInteraction>()

  private selectedModel: string | undefined
  private selectedEffort: ReasoningEffort | undefined
  private activeMode: SessionMode
  private discoveredModels: DiscoveredPiModel[] = []
  private nativeSessionId: string | undefined
  private nativeSessionFile: string | undefined

  private activeTurnId: string | null = null
  private currentMsgId = ''
  private turnWaiter: { resolve: () => void; reject: (err: Error) => void } | null = null
  private cancelled = false
  private closed = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly bin: string,
    private readonly baseArgs: string[],
    private readonly env: NodeJS.ProcessEnv,
  ) {
    this.sessionId = init.sessionId
    this.cwd = init.cwd
    this.selectedModel = init.modelId
    this.selectedEffort = init.reasoningEffort
    this.activeMode = init.mode ?? 'auto'
  }

  isAlive(): boolean {
    return Boolean(!this.closed && this.proc && this.proc.exitCode === null && !this.proc.killed)
  }

  private getStderrTail(): string {
    return this.stderrChunks.join('').trim().slice(-2000)
  }

  async start(): Promise<void> {
    if (this.closed) throw new Error('Pi RPC session is closed')
    const spawnArgs = [...this.baseArgs]
    if (this.init.resumeNativeId) {
      const resolvedFile = resolvePiSessionFileById(
        this.init.resumeNativeId,
        this.env.HOME ?? process.env.HOME,
      )
      spawnArgs.push('--session', resolvedFile ?? this.init.resumeNativeId)
    }

    const child = spawn(this.bin, spawnArgs, {
      cwd: this.cwd,
      env: { ...augmentedPathEnv(process.env), ...this.env, TERM: 'dumb' },
      stdio: ['pipe', 'pipe', 'pipe'],
    })
    this.proc = child

    child.stdout.setEncoding('utf8')
    child.stdout.on('data', (chunk: string) => this.onStdoutChunk(chunk))

    child.stderr.setEncoding('utf8')
    child.stderr.on('data', (chunk: string) => {
      this.stderrChunks.push(chunk)
      if (this.stderrChunks.length > 40) this.stderrChunks.shift()
    })

    child.on('error', err => {
      this.failAllPending(err)
      if (this.turnWaiter) {
        const w = this.turnWaiter
        this.turnWaiter = null
        w.reject(err)
      }
    })

    child.on('exit', (code, signal) => {
      const err = new Error(`Pi RPC exited (code=${code ?? 'null'}, signal=${signal ?? 'null'})`)
      this.failAllPending(err)
      this.clearPendingUi(!this.closed)
      if (this.turnWaiter) {
        const w = this.turnWaiter
        this.turnWaiter = null
        if (this.cancelled) w.resolve()
        else w.reject(err)
      }
      if (!this.closed && !this.activeTurnId) {
        const detail = formatEngineTurnError(err, this.getStderrTail())
        this.init.emit({ type: 'session.state', state: 'error', detail })
      }
    })

    // Query initial state, available models, and slash commands
    const stateRes = await this.sendCommand('get_state', {}, 15_000)
    if (stateRes) {
      this.applyStateSnapshot(stateRes)
    }

    const modelsRes = await this.sendCommand('get_available_models', {}, 10_000).catch(() => null)
    if (modelsRes) {
      this.applyAvailableModels(modelsRes)
    }

    const commandsRes = await this.sendCommand('get_commands', {}, 10_000).catch(() => null)
    if (commandsRes) {
      this.applyCommandsSnapshot(commandsRes)
    }

    // Apply requested initial model & thinking level if specified
    if (this.selectedModel) {
      await this.applyModelCommand(this.selectedModel).catch(() => undefined)
    }
    if (this.selectedEffort) {
      await this.applyEffortCommand(this.selectedEffort).catch(() => undefined)
    }
  }

  private onStdoutChunk(chunk: string): void {
    this.stdoutBuf += chunk
    let nlIdx: number
    while ((nlIdx = this.stdoutBuf.indexOf('\n')) !== -1) {
      let line = this.stdoutBuf.slice(0, nlIdx)
      this.stdoutBuf = this.stdoutBuf.slice(nlIdx + 1)
      if (line.endsWith('\r')) line = line.slice(0, -1)
      const trimmed = line.trim()
      if (!trimmed) continue
      try {
        const parsed = JSON.parse(trimmed) as unknown
        const msg = asRecord(parsed)
        if (msg) this.handleMessage(msg)
      } catch {
        // Ignore non-JSON preamble/noise lines
      }
    }
  }

  private sendRaw(payload: Record<string, unknown>): void {
    if (!this.proc || !this.proc.stdin.writable) {
      throw new Error('Pi RPC process is not running')
    }
    this.proc.stdin.write(`${JSON.stringify(payload)}\n`)
  }

  private sendCommand(
    type: string,
    extra: Record<string, unknown> = {},
    timeoutMs = 30_000,
  ): Promise<Record<string, unknown> | null> {
    return new Promise((resolve, reject) => {
      const id = `req_${++this.reqSeq}`
      let timer: NodeJS.Timeout | undefined
      if (timeoutMs > 0) {
        timer = setTimeout(() => {
          this.pending.delete(id)
          reject(new Error(`Pi RPC "${type}" timed out after ${timeoutMs}ms`))
        }, timeoutMs)
        timer.unref?.()
      }
      this.pending.set(id, { resolve, reject, timer })
      try {
        this.sendRaw({ id, type, ...extra })
      } catch (err) {
        if (timer) clearTimeout(timer)
        this.pending.delete(id)
        reject(err instanceof Error ? err : new Error(String(err)))
      }
    })
  }

  private failAllPending(err: Error): void {
    for (const [, p] of this.pending) {
      if (p.timer) clearTimeout(p.timer)
      p.reject(err)
    }
    this.pending.clear()
  }

  private clearPendingUi(emitCancelled: boolean): void {
    for (const [reqId] of this.pendingUi) {
      if (emitCancelled) {
        this.init.emit({
          type: 'permission.resolved',
          requestId: reqId,
          optionId: null,
          outcome: 'cancelled',
        })
      }
    }
    this.pendingUi.clear()
  }

  private applyStateSnapshot(data: Record<string, unknown>): void {
    const sid = asNonEmptyString(data.sessionId)
    const sfile = asNonEmptyString(data.sessionFile)
    if (sfile) this.nativeSessionFile = sfile
    if (sid) {
      this.nativeSessionId = sid
      this.init.onNativeSessionLinked?.(sid)
    }
    const modelObj = asRecord(data.model)
    const modelId = asNonEmptyString(modelObj?.id)
    if (modelId && !this.selectedModel) {
      this.selectedModel = modelId
    }
    const effort = parseHostEffort(data.thinkingLevel)
    if (effort && !this.selectedEffort) {
      this.selectedEffort = effort
    }
  }

  private applyAvailableModels(data: Record<string, unknown>): void {
    const rawModels = Array.isArray(data.models) ? data.models : []
    const discovered: DiscoveredPiModel[] = []
    for (const item of rawModels) {
      const m = asRecord(item)
      if (!m) continue
      const id = asNonEmptyString(m.id)
      if (!id) continue
      const provider = asNonEmptyString(m.provider) ?? 'pi'
      const name = asNonEmptyString(m.name) ?? id
      discovered.push({
        id,
        name,
        provider,
        reasoning: typeof m.reasoning === 'boolean' ? m.reasoning : undefined,
      })
    }
    if (discovered.length === 0) return
    this.discoveredModels = discovered

    const specs: EngineModelSpec[] = discovered.map(m => ({
      id: m.id,
      name: m.name,
      providerId: `sub_pi_${m.provider}`,
      providerName: m.provider,
      efforts:
        m.reasoning === false
          ? []
          : sortReasoningEfforts([...PI_THINKING_LEVELS]),
      defaultEffort: m.reasoning === false ? undefined : 'medium',
    }))
    setCachedPiCatalog(specs)

    const options: ModelOption[] = discovered.map(m => ({
      id: m.id,
      name: `${m.provider} · ${m.name}`,
    }))
    this.init.onModelsChanged?.(this.selectedModel ?? options[0]?.id, options)
  }

  private applyCommandsSnapshot(data: Record<string, unknown>): void {
    const rawCmds = Array.isArray(data.commands) ? data.commands : []
    const commands: SlashCommandInfo[] = []
    for (const item of rawCmds) {
      const c = asRecord(item)
      if (!c) continue
      const name = asNonEmptyString(c.name)?.replace(/^\/+/, '')
      if (!name) continue
      const description = asNonEmptyString(c.description) ?? `执行 /${name}`
      const rawSource = asNonEmptyString(c.source)?.toLowerCase()
      const source: SlashCommandInfo['source'] =
        rawSource === 'extension' || rawSource === 'prompt'
          ? 'builtin'
          : 'skill'
      commands.push({ name, description, source })
    }
    if (commands.length > 0) {
      this.init.onSlashCommandsChanged?.(commands)
    }
  }

  private handleMessage(msg: Record<string, unknown>): void {
    const type = asNonEmptyString(msg.type)
    if (!type) return

    if (type === 'response') {
      const id = asNonEmptyString(msg.id)
      if (!id) return
      const req = this.pending.get(id)
      if (!req) return
      this.pending.delete(id)
      if (req.timer) clearTimeout(req.timer)
      if (msg.success === false) {
        req.reject(new Error(asNonEmptyString(msg.error) ?? `Pi RPC command "${String(msg.command ?? '')}" failed`))
      } else {
        req.resolve(asRecord(msg.data))
      }
      return
    }

    if (type === 'agent_start') {
      this.init.emit({ type: 'session.state', state: 'running' })
      return
    }

    if (type === 'message_update') {
      const ev = asRecord(msg.assistantMessageEvent)
      if (!ev) return
      const evType = asNonEmptyString(ev.type)
      const delta = typeof ev.delta === 'string' ? ev.delta : ''
      if (evType === 'text_delta' && delta) {
        this.init.emit({
          type: 'message.assistant.delta',
          messageId: this.currentMsgId || `pi_msg_${crypto.randomUUID().slice(0, 8)}`,
          text: delta,
        })
      } else if (evType === 'thinking_delta' && delta) {
        this.init.emit({
          type: 'reasoning.delta',
          messageId: this.currentMsgId || `pi_msg_${crypto.randomUUID().slice(0, 8)}`,
          text: delta,
        })
      }
      return
    }

    if (type === 'tool_execution_start') {
      const toolCallId = asNonEmptyString(msg.toolCallId) ?? `pi_tool_${crypto.randomUUID().slice(0, 8)}`
      const toolName = asNonEmptyString(msg.toolName) ?? 'tool'
      const args = msg.args
      const input =
        args !== undefined
          ? typeof args === 'string'
            ? args.slice(0, 4_000)
            : JSON.stringify(args).slice(0, 4_000)
          : undefined
      const locations = extractPiLocations(args)
      this.init.emit({
        type: 'tool.call',
        toolCallId,
        title: toolName,
        kind: mapPiToolKind(toolName),
        status: 'in_progress',
        ...(input ? { input } : {}),
        ...(locations ? { locations } : {}),
      })
      return
    }

    if (type === 'tool_execution_update') {
      const toolCallId = asNonEmptyString(msg.toolCallId)
      if (!toolCallId) return
      const output = formatPiToolResult(msg.partialResult)
      this.init.emit({
        type: 'tool.update',
        toolCallId,
        status: 'in_progress',
        ...(output ? { output } : {}),
      })
      return
    }

    if (type === 'tool_execution_end') {
      const toolCallId = asNonEmptyString(msg.toolCallId)
      if (!toolCallId) return
      const isError = msg.isError === true
      const output = formatPiToolResult(msg.result)
      this.init.emit({
        type: 'tool.update',
        toolCallId,
        status: isError ? 'failed' : 'completed',
        ...(output ? { output } : {}),
      })
      return
    }

    if (type === 'auto_compaction_start') {
      const reason = asNonEmptyString(msg.reason)
      this.init.emit({
        type: 'tool.call',
        toolCallId: `pi_compact_${this.activeTurnId ?? 'auto'}`,
        title: reason ? `压缩上下文（${reason}）` : '压缩上下文',
        kind: 'think',
        status: 'in_progress',
      })
      return
    }

    if (type === 'auto_compaction_end') {
      const resultObj = asRecord(msg.result)
      const summary = asNonEmptyString(resultObj?.summary) ?? asNonEmptyString(msg.errorMessage)
      const failed = msg.aborted === true || Boolean(asNonEmptyString(msg.errorMessage))
      this.init.emit({
        type: 'tool.update',
        toolCallId: `pi_compact_${this.activeTurnId ?? 'auto'}`,
        status: failed ? 'failed' : 'completed',
        ...(summary ? { output: summary.slice(0, 1200) } : {}),
      })
      return
    }

    if (type === 'auto_retry_start') {
      const attempt = asNumber(msg.attempt)
      const maxAttempts = asNumber(msg.maxAttempts)
      const errMsg = asNonEmptyString(msg.errorMessage)
      this.init.emit({
        type: 'reasoning.delta',
        messageId: this.currentMsgId || `pi_retry_${crypto.randomUUID().slice(0, 8)}`,
        text: `\n[自动重试 ${attempt ?? 1}/${maxAttempts ?? 3}${errMsg ? `：${errMsg}` : ''}]\n`,
      })
      return
    }

    if (type === 'turn_end') {
      const message = asRecord(msg.message)
      const usage = asRecord(message?.usage)
      if (usage) {
        const inputTokens = asNumber(usage.input ?? usage.inputTokens)
        const outputTokens = asNumber(usage.output ?? usage.outputTokens)
        const cacheReadTokens = asNumber(usage.cacheRead)
        const cacheWriteTokens = asNumber(usage.cacheWrite)
        const costObj = asRecord(usage.cost)
        const costUsd = asNumber(costObj?.total)
        if (inputTokens !== undefined || outputTokens !== undefined) {
          this.init.emit({
            type: 'usage',
            ...(inputTokens !== undefined ? { inputTokens: Math.floor(inputTokens) } : {}),
            ...(outputTokens !== undefined ? { outputTokens: Math.floor(outputTokens) } : {}),
            ...(cacheReadTokens !== undefined ? { cacheReadTokens: Math.floor(cacheReadTokens) } : {}),
            ...(cacheWriteTokens !== undefined ? { cacheWriteTokens: Math.floor(cacheWriteTokens) } : {}),
            ...(costUsd !== undefined ? { costUsd } : {}),
          })
        }
      }
      return
    }

    if (type === 'agent_end') {
      if (this.turnWaiter) {
        const w = this.turnWaiter
        this.turnWaiter = null
        w.resolve()
      }
      return
    }

    if (type === 'extension_ui_request') {
      this.handleExtensionUiRequest(msg)
    }
  }

  private handleExtensionUiRequest(msg: Record<string, unknown>): void {
    const upstreamId = asNonEmptyString(msg.id)
    const method = asNonEmptyString(msg.method)
    if (!upstreamId || !method) return

    // Fire-and-forget UI notifications — never block the turn
    if (
      method === 'notify' ||
      method === 'setStatus' ||
      method === 'setWidget' ||
      method === 'setTitle' ||
      method === 'set_editor_text'
    ) {
      return
    }

    if (method !== 'select' && method !== 'confirm' && method !== 'input' && method !== 'editor') {
      try {
        this.sendRaw({ type: 'extension_ui_response', id: upstreamId, cancelled: true })
      } catch {
        // ignore
      }
      return
    }

    const title =
      asNonEmptyString(msg.title) ??
      asNonEmptyString(msg.message) ??
      'Pi 请求你的确认或输入'
    const requestId = `pi_ui_${crypto.randomUUID().slice(0, 12)}`
    const choiceValues = new Map<string, string>()
    let options: PermissionOption[] = []
    let allowCustomInput = false

    if (method === 'confirm') {
      options = [
        { id: 'confirm_yes', name: '确认', kind: 'allow_once' },
        { id: 'confirm_no', name: '取消', kind: 'reject_once' },
      ]
    } else if (method === 'select') {
      const rawOptions = Array.isArray(msg.options) ? msg.options : []
      options = rawOptions
        .filter((o): o is string => typeof o === 'string' && o.trim().length > 0)
        .map((label, idx) => {
          const optId = `opt_${idx}`
          choiceValues.set(optId, label)
          return { id: optId, name: label, kind: 'allow_once' as const }
        })
      if (options.length === 0) {
        options = [{ id: 'cancel', name: '取消', kind: 'reject_once' }]
      }
    } else {
      // input / editor
      allowCustomInput = true
      options = [{ id: 'submit', name: '提交', kind: 'allow_once' }]
    }

    this.pendingUi.set(requestId, {
      requestId,
      upstreamId,
      method,
      options,
      choiceValues,
    })

    this.init.emit({
      type: 'session.state',
      state: 'waiting_permission',
      detail: title,
    })
    this.init.emit({
      type: 'permission.requested',
      requestId,
      title,
      options,
      interactionKind: 'question',
      allowCustomInput,
    })
  }

  async prompt(
    turnId: string,
    text: string,
    images?: StagedPromptImage[],
    files?: StagedPromptFile[],
  ): Promise<void> {
    if (this.closed) throw new Error('Pi RPC session is closed')
    if (!this.isAlive()) {
      await this.start()
    }

    this.cancelled = false
    this.activeTurnId = turnId
    this.currentMsgId = `pi_${turnId}`
    this.init.emit({ type: 'session.state', state: 'running' })

    const fileBlock = files?.length ? `${buildPiFileContextBlock(files)}\n\n` : ''
    const messageText = `${fileBlock}${text}`.trim() || (images?.length ? '请分析所附图片。' : '')
    const rpcImages =
      images?.map(img => ({
        type: 'image' as const,
        data: img.dataBase64,
        mimeType: img.mimeType,
      })) ?? []

    const turnDone = new Promise<void>((resolve, reject) => {
      this.turnWaiter = { resolve, reject }
    })

    try {
      await this.sendCommand(
        'prompt',
        {
          message: messageText,
          ...(rpcImages.length > 0 ? { images: rpcImages } : {}),
        },
        30_000,
      )
      await turnDone
      this.clearPendingUi(true)
      this.init.emit({
        type: 'turn.done',
        turnId,
        stopReason: this.cancelled ? 'cancelled' : 'end_turn',
      })
      this.init.emit({ type: 'session.state', state: 'idle' })
    } catch (err) {
      this.turnWaiter = null
      this.clearPendingUi(true)
      if (this.cancelled) {
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'cancelled' })
        this.init.emit({ type: 'session.state', state: 'idle' })
      } else {
        const msg = formatEngineTurnError(err, this.getStderrTail())
        this.init.emit({ type: 'error', message: msg })
        this.init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: msg })
        this.init.emit({ type: 'session.state', state: 'idle' })
      }
    } finally {
      this.activeTurnId = null
      this.turnWaiter = null
    }
  }

  async steer(text: string): Promise<void> {
    if (!this.isAlive() || !this.activeTurnId) {
      throw new Error('当前没有运行中的 Pi 任务，无法实时插话。')
    }
    await this.sendCommand('steer', { message: text }, 15_000)
  }

  async compact(instructions?: string): Promise<void> {
    if (!this.isAlive()) await this.start()
    const clean = instructions?.trim()
    await this.sendCommand(
      'compact',
      clean ? { customInstructions: clean } : {},
      60_000,
    )
  }

  async fork(): Promise<{ nativeSessionId: string }> {
    if (!this.isAlive()) await this.start()
    const forkMsgs = await this.sendCommand('get_fork_messages', {}, 15_000)
    const messages = Array.isArray(forkMsgs?.messages) ? forkMsgs.messages : []
    const lastEntry = asRecord(messages[messages.length - 1])
    const entryId = asNonEmptyString(lastEntry?.entryId)
    if (!entryId) {
      throw new Error('当前 Pi 会话尚无可供分支的消息节点。')
    }
    const forkRes = await this.sendCommand('fork', { entryId }, 30_000)
    if (forkRes?.cancelled === true) {
      throw new Error('Pi 扩展取消了本次会话分支。')
    }
    const stateAfter = await this.sendCommand('get_state', {}, 15_000)
    const nextId =
      asNonEmptyString(stateAfter?.sessionId) ??
      asNonEmptyString(stateAfter?.sessionFile) ??
      this.nativeSessionId
    if (!nextId) {
      throw new Error('Pi fork 未返回新的会话标识。')
    }
    return { nativeSessionId: nextId }
  }

  async cancel(): Promise<void> {
    this.cancelled = true
    this.clearPendingUi(true)
    if (this.isAlive()) {
      await this.sendCommand('abort', {}, 5_000).catch(() => undefined)
    }
    if (this.turnWaiter) {
      const w = this.turnWaiter
      this.turnWaiter = null
      w.resolve()
    }
  }

  async respondPermission(
    requestId: string,
    optionId: string | null,
    customInput?: string,
  ): Promise<void> {
    const pending = this.pendingUi.get(requestId)
    if (!pending) {
      throw new Error(`No pending Pi UI request with id "${requestId}"`)
    }
    this.pendingUi.delete(requestId)

    if (optionId === null) {
      this.sendRaw({ type: 'extension_ui_response', id: pending.upstreamId, cancelled: true })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId: null,
        outcome: 'cancelled',
      })
    } else if (pending.method === 'confirm') {
      const confirmed = optionId === 'confirm_yes'
      this.sendRaw({ type: 'extension_ui_response', id: pending.upstreamId, confirmed })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId,
        outcome: 'selected',
      })
    } else if (pending.method === 'select') {
      const chosen = customInput?.trim() || pending.choiceValues?.get(optionId) || optionId
      this.sendRaw({ type: 'extension_ui_response', id: pending.upstreamId, value: chosen })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId,
        outcome: 'selected',
      })
    } else {
      const value = customInput ?? ''
      this.sendRaw({ type: 'extension_ui_response', id: pending.upstreamId, value })
      this.init.emit({
        type: 'permission.resolved',
        requestId,
        optionId,
        outcome: 'selected',
      })
    }

    if (this.pendingUi.size === 0) {
      this.init.emit({ type: 'session.state', state: 'running' })
    }
  }

  private async applyModelCommand(modelId: string): Promise<void> {
    const clean = modelId.trim()
    if (!clean || !this.isAlive()) return
    let provider: string | undefined
    let bareModel = clean
    const slashIdx = clean.indexOf('/')
    if (slashIdx > 0) {
      provider = clean.slice(0, slashIdx)
      bareModel = clean.slice(slashIdx + 1)
    } else {
      const matched = this.discoveredModels.find(
        m => m.id.toLowerCase() === clean.toLowerCase(),
      )
      provider = matched?.provider
    }
    await this.sendCommand(
      'set_model',
      {
        ...(provider ? { provider } : {}),
        modelId: bareModel,
      },
      15_000,
    )
  }

  private async applyEffortCommand(effort: ReasoningEffort): Promise<void> {
    if (!this.isAlive()) return
    const mapped = mapEffortToAcpOption(effort, PI_THINKING_LEVELS)
    await this.sendCommand('set_thinking_level', { level: mapped }, 10_000)
  }

  async setModel(modelId: string): Promise<void> {
    this.selectedModel = modelId
    await this.applyModelCommand(modelId)
  }

  async setEffort(effort: ReasoningEffort): Promise<void> {
    this.selectedEffort = effort
    await this.applyEffortCommand(effort)
  }

  async setMode(mode: SessionMode): Promise<void> {
    this.activeMode = mode
    this.init.onModeChanged?.(mode)
  }

  async close(): Promise<void> {
    if (this.closed) return
    this.closed = true
    this.cancelled = true
    this.clearPendingUi(false)
    this.failAllPending(new Error('Pi RPC session closed'))
    const child = this.proc
    this.proc = null
    if (child && child.exitCode === null && !child.killed) {
      try {
        child.stdin.end()
      } catch {
        // ignore
      }
      child.kill('SIGTERM')
      setTimeout(() => {
        if (child.exitCode === null && !child.killed) {
          try {
            child.kill('SIGKILL')
          } catch {
            // ignore
          }
        }
      }, 1500).unref?.()
    }
  }
}
