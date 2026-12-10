import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process'
import { augmentedPathEnv } from '../platform/index.ts'
import { HUB_VERSION } from '../version.ts'
import type {
  BrowserCallContext,
  BrowserToolCallResult,
  BrowserToolContentBlock,
  BrowserToolDef,
} from './types.ts'

const DEFAULT_RPC_TIMEOUT_MS = 60_000
const DEFAULT_INIT_TIMEOUT_MS = 20_000
const DEFAULT_IDLE_TTL_MS = 10 * 60_000
const MAX_LINE_BYTES = 16 * 1024 * 1024
const MCP_PROTOCOL_VERSION = '2025-03-26'

interface JsonRpcResponseEnvelope {
  jsonrpc?: string
  id?: string | number | null
  result?: unknown
  error?: { code?: number; message?: string; data?: unknown }
}

function normalizeToolDefs(raw: unknown): BrowserToolDef[] {
  if (!raw || typeof raw !== 'object') return []
  const list = (raw as { tools?: unknown }).tools
  if (!Array.isArray(list)) return []
  const out: BrowserToolDef[] = []
  for (const item of list) {
    if (!item || typeof item !== 'object') continue
    const rec = item as Record<string, unknown>
    const name = typeof rec.name === 'string' ? rec.name.trim() : ''
    if (!name) continue
    const description = typeof rec.description === 'string' ? rec.description : ''
    const inputSchema =
      rec.inputSchema && typeof rec.inputSchema === 'object' && !Array.isArray(rec.inputSchema)
        ? (rec.inputSchema as Record<string, unknown>)
        : { type: 'object', properties: {} }
    const annotations =
      rec.annotations && typeof rec.annotations === 'object'
        ? (rec.annotations as Record<string, unknown>)
        : undefined
    out.push({
      name,
      description,
      inputSchema,
      ...(annotations?.readOnlyHint === true ? { readOnly: true } : {}),
    })
  }
  return out
}

export function normalizeToolCallResult(raw: unknown): BrowserToolCallResult {
  if (!raw || typeof raw !== 'object') {
    return { content: [{ type: 'text', text: String(raw ?? '') }] }
  }
  const rec = raw as Record<string, unknown>
  const isError = rec.isError === true
  const blocks: BrowserToolContentBlock[] = []
  if (Array.isArray(rec.content)) {
    for (const entry of rec.content) {
      if (!entry || typeof entry !== 'object') continue
      const item = entry as Record<string, unknown>
      if (item.type === 'text' && typeof item.text === 'string') {
        blocks.push({ type: 'text', text: item.text })
      } else if (item.type === 'image' && typeof item.data === 'string') {
        blocks.push({
          type: 'image',
          data: item.data,
          mimeType: typeof item.mimeType === 'string' && item.mimeType ? item.mimeType : 'image/png',
        })
      } else if (item.type === 'resource' && item.resource && typeof item.resource === 'object') {
        const res = item.resource as Record<string, unknown>
        if (typeof res.text === 'string') {
          blocks.push({ type: 'text', text: res.text })
        } else if (typeof res.blob === 'string' && typeof res.mimeType === 'string' && res.mimeType.startsWith('image/')) {
          blocks.push({ type: 'image', data: res.blob, mimeType: res.mimeType })
        }
      }
    }
  }
  if (blocks.length === 0) {
    const fallback = typeof rec.structuredContent !== 'undefined'
      ? JSON.stringify(rec.structuredContent)
      : JSON.stringify(raw)
    blocks.push({ type: 'text', text: fallback })
  }
  return { content: blocks, ...(isError ? { isError: true } : {}) }
}

/**
 * Lazy-started stdio MCP client with automatic idle reclamation.
 * Speaks newline-delimited JSON-RPC 2.0 over child stdin/stdout (`shell: false`).
 */
export class StdioMcpUpstreamClient {
  private child: ChildProcessWithoutNullStreams | null = null
  private initialized = false
  private initPromise: Promise<void> | null = null
  private nextId = 1
  private stdoutBuf = ''
  private stderrTail = ''
  private readonly pending = new Map<
    number,
    { resolve: (value: unknown) => void; reject: (err: Error) => void; timer: NodeJS.Timeout }
  >()
  private idleTimer: NodeJS.Timeout | null = null

  constructor(
    private readonly opts: {
      command: string
      args: string[]
      env?: NodeJS.ProcessEnv
      cwd?: string
      idleTimeoutMs?: number
    },
  ) {}

  private touchIdleTimer(): void {
    if (this.idleTimer) clearTimeout(this.idleTimer)
    const ttl = this.opts.idleTimeoutMs ?? DEFAULT_IDLE_TTL_MS
    if (ttl <= 0) return
    this.idleTimer = setTimeout(() => {
      if (this.pending.size === 0) {
        void this.dispose()
      } else {
        this.touchIdleTimer()
      }
    }, ttl)
    this.idleTimer.unref?.()
  }

  private async ensureReady(): Promise<void> {
    if (this.initialized && this.child && this.child.exitCode === null && !this.child.killed) {
      this.touchIdleTimer()
      return
    }
    if (this.initPromise) {
      await this.initPromise
      return
    }
    this.initPromise = this.startAndHandshake()
    try {
      await this.initPromise
    } finally {
      this.initPromise = null
    }
  }

  private async startAndHandshake(): Promise<void> {
    await this.dispose()

    const child = spawn(this.opts.command, this.opts.args, {
      cwd: this.opts.cwd,
      env: augmentedPathEnv({ ...process.env, ...this.opts.env }),
      stdio: ['pipe', 'pipe', 'pipe'],
      shell: false,
    })
    this.child = child
    this.stdoutBuf = ''
    this.stderrTail = ''

    child.stdout.setEncoding('utf8')
    child.stderr.setEncoding('utf8')

    child.stdout.on('data', (chunk: string) => {
      if (this.stdoutBuf.length + chunk.length > MAX_LINE_BYTES) {
        this.stdoutBuf = ''
        return
      }
      this.stdoutBuf += chunk
      let nl = this.stdoutBuf.indexOf('\n')
      while (nl !== -1) {
        const line = this.stdoutBuf.slice(0, nl).trim()
        this.stdoutBuf = this.stdoutBuf.slice(nl + 1)
        if (line) this.handleLine(line)
        nl = this.stdoutBuf.indexOf('\n')
      }
    })

    child.stderr.on('data', (chunk: string) => {
      this.stderrTail = (this.stderrTail + chunk).slice(-4000)
    })

    const failAll = (reason: string) => {
      if (this.child === child) {
        this.child = null
        this.initialized = false
      }
      for (const [id, entry] of this.pending.entries()) {
        clearTimeout(entry.timer)
        this.pending.delete(id)
        entry.reject(new Error(reason))
      }
    }

    child.on('error', err => {
      failAll(`Failed to spawn MCP server "${this.opts.command}": ${err.message}`)
    })
    child.on('exit', (code, signal) => {
      const tail = this.stderrTail.trim()
      failAll(
        `MCP server "${this.opts.command}" exited (code=${code ?? 'null'}, signal=${signal ?? 'null'})${tail ? `: ${tail.slice(-300)}` : ''}`,
      )
    })

    await this.sendRequest(
      'initialize',
      {
        protocolVersion: MCP_PROTOCOL_VERSION,
        capabilities: {},
        clientInfo: { name: 'lework-hub', version: HUB_VERSION },
      },
      DEFAULT_INIT_TIMEOUT_MS,
    )
    this.sendNotification('notifications/initialized', {})
    this.initialized = true
    this.touchIdleTimer()
  }

  private handleLine(line: string): void {
    let parsed: JsonRpcResponseEnvelope
    try {
      parsed = JSON.parse(line) as JsonRpcResponseEnvelope
    } catch {
      return
    }
    if (typeof parsed.id !== 'number') return
    const waiter = this.pending.get(parsed.id)
    if (!waiter) return
    clearTimeout(waiter.timer)
    this.pending.delete(parsed.id)
    if (parsed.error) {
      waiter.reject(new Error(parsed.error.message || `MCP error (${parsed.error.code ?? -32000})`))
    } else {
      waiter.resolve(parsed.result)
    }
  }

  private sendNotification(method: string, params?: Record<string, unknown>): void {
    if (!this.child || this.child.exitCode !== null || this.child.killed) return
    const payload = JSON.stringify({ jsonrpc: '2.0', method, ...(params ? { params } : {}) })
    try {
      this.child.stdin.write(`${payload}\n`)
    } catch {
      // ignore broken pipe
    }
  }

  private sendRequest(
    method: string,
    params: Record<string, unknown>,
    timeoutMs: number,
    signal?: AbortSignal,
  ): Promise<unknown> {
    if (!this.child || this.child.exitCode !== null || this.child.killed) {
      return Promise.reject(new Error(`MCP server "${this.opts.command}" is not running`))
    }
    if (signal?.aborted) {
      return Promise.reject(new Error('Browser tool call aborted'))
    }
    const id = this.nextId++
    return new Promise((resolve, reject) => {
      const cleanupAbort = () => {
        signal?.removeEventListener('abort', onAbort)
      }
      const onAbort = () => {
        const entry = this.pending.get(id)
        if (!entry) return
        clearTimeout(entry.timer)
        this.pending.delete(id)
        this.sendNotification('notifications/cancelled', { requestId: id, reason: 'aborted' })
        reject(new Error('Browser tool call aborted'))
      }
      const timer = setTimeout(() => {
        const entry = this.pending.get(id)
        if (!entry) return
        this.pending.delete(id)
        cleanupAbort()
        this.sendNotification('notifications/cancelled', { requestId: id, reason: 'timeout' })
        reject(new Error(`MCP request "${method}" timed out after ${timeoutMs}ms`))
      }, timeoutMs)
      timer.unref?.()

      signal?.addEventListener('abort', onAbort, { once: true })
      this.pending.set(id, {
        resolve: val => {
          cleanupAbort()
          resolve(val)
        },
        reject: err => {
          cleanupAbort()
          reject(err)
        },
        timer,
      })

      const payload = JSON.stringify({ jsonrpc: '2.0', id, method, params })
      try {
        this.child!.stdin.write(`${payload}\n`)
      } catch (err) {
        clearTimeout(timer)
        cleanupAbort()
        this.pending.delete(id)
        reject(err instanceof Error ? err : new Error(String(err)))
      }
    })
  }

  async listTools(): Promise<BrowserToolDef[]> {
    await this.ensureReady()
    const res = await this.sendRequest('tools/list', {}, DEFAULT_INIT_TIMEOUT_MS)
    this.touchIdleTimer()
    return normalizeToolDefs(res)
  }

  async callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    await this.ensureReady()
    const res = await this.sendRequest(
      'tools/call',
      { name, arguments: args },
      ctx?.timeoutMs ?? DEFAULT_RPC_TIMEOUT_MS,
      ctx?.signal,
    )
    this.touchIdleTimer()
    return normalizeToolCallResult(res)
  }

  async dispose(): Promise<void> {
    if (this.idleTimer) {
      clearTimeout(this.idleTimer)
      this.idleTimer = null
    }
    this.initialized = false
    const proc = this.child
    this.child = null
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer)
      this.pending.delete(id)
      entry.reject(new Error('MCP upstream client disposed'))
    }
    if (!proc) return
    try {
      proc.stdin.end()
    } catch {
      // ignore
    }
    if (proc.exitCode === null && !proc.killed) {
      try {
        proc.kill('SIGTERM')
      } catch {
        // ignore
      }
      await new Promise<void>(resolve => {
        const killer = setTimeout(() => {
          try {
            if (proc.exitCode === null) proc.kill('SIGKILL')
          } catch {
            // ignore
          }
          resolve()
        }, 1_500)
        killer.unref?.()
        proc.once('exit', () => {
          clearTimeout(killer)
          resolve()
        })
      })
    }
  }
}

function parseSseJsonRpcMessages(body: string): JsonRpcResponseEnvelope[] {
  const out: JsonRpcResponseEnvelope[] = []
  const events = body.split(/\r?\n\r?\n/)
  for (const chunk of events) {
    const dataLines = chunk
      .split(/\r?\n/)
      .filter(l => l.startsWith('data:'))
      .map(l => l.slice(5).trim())
      .filter(Boolean)
    if (dataLines.length === 0) continue
    try {
      const parsed = JSON.parse(dataLines.join('\n')) as JsonRpcResponseEnvelope
      out.push(parsed)
    } catch {
      // ignore non-json SSE data frames
    }
  }
  return out
}

/**
 * Streamable HTTP MCP client for custom `mcp_http` browser servers.
 */
export class HttpMcpUpstreamClient {
  private sessionId: string | null = null
  private initialized = false
  private nextId = 1

  constructor(
    private readonly opts: {
      url: string
      authToken?: string
    },
  ) {}

  private buildHeaders(): Record<string, string> {
    return {
      'content-type': 'application/json',
      accept: 'application/json, text/event-stream',
      ...(this.opts.authToken ? { authorization: `Bearer ${this.opts.authToken}` } : {}),
      ...(this.sessionId ? { 'mcp-session-id': this.sessionId } : {}),
    }
  }

  private async rpcCall(
    method: string,
    params: Record<string, unknown>,
    timeoutMs: number,
    signal?: AbortSignal,
    isNotification = false,
  ): Promise<unknown> {
    const ctl = new AbortController()
    const timer = setTimeout(() => ctl.abort(), timeoutMs)
    timer.unref?.()
    const onAbort = () => ctl.abort()
    signal?.addEventListener('abort', onAbort, { once: true })

    const id = isNotification ? undefined : this.nextId++
    const body = JSON.stringify({
      jsonrpc: '2.0',
      ...(id !== undefined ? { id } : {}),
      method,
      params,
    })

    try {
      const res = await fetch(this.opts.url, {
        method: 'POST',
        headers: this.buildHeaders(),
        body,
        signal: ctl.signal,
      })
      const sid = res.headers.get('mcp-session-id')
      if (sid && sid.trim()) {
        this.sessionId = sid.trim()
      }
      if (isNotification && (res.status === 202 || res.status === 200 || res.status === 204)) {
        return undefined
      }
      if (!res.ok) {
        const text = await res.text().catch(() => '')
        throw new Error(`HTTP ${res.status} from MCP server${text ? `: ${text.slice(0, 240)}` : ''}`)
      }
      const ctype = (res.headers.get('content-type') ?? '').toLowerCase()
      const rawText = await res.text()
      if (!rawText.trim()) return undefined

      let envelope: JsonRpcResponseEnvelope | undefined
      if (ctype.includes('text/event-stream')) {
        const msgs = parseSseJsonRpcMessages(rawText)
        envelope = msgs.find(m => m.id === id) ?? msgs.at(-1)
      } else {
        const parsed = JSON.parse(rawText) as JsonRpcResponseEnvelope | JsonRpcResponseEnvelope[]
        envelope = Array.isArray(parsed)
          ? parsed.find(m => m.id === id) ?? parsed[0]
          : parsed
      }
      if (!envelope) {
        throw new Error('Empty JSON-RPC response from upstream HTTP MCP server')
      }
      if (envelope.error) {
        throw new Error(envelope.error.message || `Upstream MCP error (${envelope.error.code ?? -32000})`)
      }
      return envelope.result
    } finally {
      clearTimeout(timer)
      signal?.removeEventListener('abort', onAbort)
    }
  }

  async initialize(timeoutMs = 8_000): Promise<void> {
    if (this.initialized) return
    await this.rpcCall(
      'initialize',
      {
        protocolVersion: MCP_PROTOCOL_VERSION,
        capabilities: {},
        clientInfo: { name: 'lework-hub', version: HUB_VERSION },
      },
      timeoutMs,
    )
    await this.rpcCall('notifications/initialized', {}, 4_000, undefined, true).catch(() => undefined)
    this.initialized = true
  }

  async probe(timeoutMs = 5_000): Promise<{ ok: boolean; error?: string }> {
    try {
      this.initialized = false
      await this.initialize(timeoutMs)
      return { ok: true }
    } catch (err) {
      return { ok: false, error: err instanceof Error ? err.message : String(err) }
    }
  }

  async listTools(): Promise<BrowserToolDef[]> {
    await this.initialize()
    const res = await this.rpcCall('tools/list', {}, DEFAULT_INIT_TIMEOUT_MS)
    return normalizeToolDefs(res)
  }

  async callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult> {
    await this.initialize()
    const res = await this.rpcCall(
      'tools/call',
      { name, arguments: args },
      ctx?.timeoutMs ?? DEFAULT_RPC_TIMEOUT_MS,
      ctx?.signal,
    )
    return normalizeToolCallResult(res)
  }

  async dispose(): Promise<void> {
    const sid = this.sessionId
    this.sessionId = null
    this.initialized = false
    if (!sid) return
    try {
      await fetch(this.opts.url, {
        method: 'DELETE',
        headers: {
          ...(this.opts.authToken ? { authorization: `Bearer ${this.opts.authToken}` } : {}),
          'mcp-session-id': sid,
        },
        signal: AbortSignal.timeout(2_000),
      })
    } catch {
      // ignore cleanup error
    }
  }
}
