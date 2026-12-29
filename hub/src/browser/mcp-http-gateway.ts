import crypto from 'node:crypto'
import http from 'node:http'
import { HUB_VERSION } from '../version.ts'
import type {
  BrowserCallContext,
  BrowserToolCallResult,
  BrowserToolDef,
} from './types.ts'

const MAX_BODY_BYTES = 4 * 1024 * 1024
const SUPPORTED_PROTOCOL_VERSIONS = new Set(['2024-11-05', '2025-03-26', '2025-06-18'])
const DEFAULT_PROTOCOL_VERSION = '2025-03-26'

interface JsonRpcRequest {
  jsonrpc?: unknown
  id?: string | number | null
  method?: unknown
  params?: unknown
}

export interface BrowserMcpGatewayDelegate {
  listActiveTools(): Promise<BrowserToolDef[]>
  callActiveTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: BrowserCallContext,
  ): Promise<BrowserToolCallResult>
}

function constantTimeTokenMatch(expected: string, candidate: string): boolean {
  const a = crypto.createHash('sha256').update(expected, 'utf8').digest()
  const b = crypto.createHash('sha256').update(candidate, 'utf8').digest()
  return crypto.timingSafeEqual(a, b)
}

function extractBearerToken(headerValue: string | string[] | undefined): string | null {
  const raw = Array.isArray(headerValue) ? headerValue[0] : headerValue
  if (!raw) return null
  const m = raw.match(/^\s*Bearer\s+(\S+)\s*$/i)
  return m?.[1] ?? null
}

function parseSessionIdFromPath(pathname: string): string | undefined {
  if (pathname === '/mcp' || pathname === '/mcp/') return undefined
  if (!pathname.startsWith('/mcp/')) return undefined
  const rest = pathname.slice('/mcp/'.length).replace(/\/+$/, '')
  if (!rest || rest.includes('/')) return undefined
  try {
    const decoded = decodeURIComponent(rest).trim()
    return decoded && decoded.length <= 256 ? decoded : undefined
  } catch {
    return undefined
  }
}

/**
 * Hub-embedded loopback Streamable HTTP MCP gateway (`127.0.0.1:<ephemeral>`).
 *
 * All engine adapters (Claude ACP, AGY ACP, Codex app-server) point to this single
 * authenticated localhost endpoint so switching or disabling browser backends in Lework
 * takes effect immediately without restarting active sessions.
 */
export class BrowserMcpHttpGateway {
  private readonly server: http.Server
  private readonly token: string
  private readonly serverName: string
  private readonly mcpSessions = new Set<string>()
  private port = 0
  private started = false

  constructor(
    private readonly delegate: BrowserMcpGatewayDelegate,
    opts?: { serverName?: string },
  ) {
    this.serverName = opts?.serverName?.trim() || 'lework-browser'
    this.token = crypto.randomBytes(32).toString('hex')
    this.server = http.createServer((req, res) => {
      void this.handleRequest(req, res)
    })
  }

  get isReady(): boolean {
    return this.started && this.port > 0
  }

  get authToken(): string {
    return this.token
  }

  get boundPort(): number {
    return this.port
  }

  getEndpointUrl(sessionId?: string): string {
    if (!this.isReady) {
      throw new Error('Browser MCP HTTP gateway is not started')
    }
    if (sessionId && sessionId.trim()) {
      return `http://127.0.0.1:${this.port}/mcp/${encodeURIComponent(sessionId.trim())}`
    }
    return `http://127.0.0.1:${this.port}/mcp`
  }

  async start(): Promise<{ port: number }> {
    if (this.started && this.port > 0) return { port: this.port }
    await new Promise<void>((resolve, reject) => {
      this.server.once('error', reject)
      this.server.listen(0, '127.0.0.1', () => {
        this.server.removeListener('error', reject)
        resolve()
      })
    })
    const addr = this.server.address()
    this.port = typeof addr === 'object' && addr ? addr.port : 0
    this.started = true
    return { port: this.port }
  }

  async stop(): Promise<void> {
    this.started = false
    this.port = 0
    this.mcpSessions.clear()
    await new Promise<void>(resolve => {
      this.server.close(() => resolve())
    })
  }

  private writeJson(
    res: http.ServerResponse,
    status: number,
    payload: unknown,
    extraHeaders: Record<string, string> = {},
  ): void {
    const body = JSON.stringify(payload)
    res.writeHead(status, {
      'content-type': 'application/json; charset=utf-8',
      'cache-control': 'no-store',
      'content-length': Buffer.byteLength(body, 'utf8'),
      ...extraHeaders,
    })
    res.end(body)
  }

  private async readBody(req: http.IncomingMessage): Promise<string> {
    return new Promise((resolve, reject) => {
      const chunks: Buffer[] = []
      let total = 0
      req.on('data', (chunk: Buffer) => {
        total += chunk.length
        if (total > MAX_BODY_BYTES) {
          reject(Object.assign(new Error('Payload too large'), { statusCode: 413 }))
          req.destroy()
          return
        }
        chunks.push(chunk)
      })
      req.on('end', () => resolve(Buffer.concat(chunks).toString('utf8')))
      req.on('error', reject)
    })
  }

  private async handleRequest(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    // Reject browser cross-site / DNS-rebinding requests.
    if (req.headers.origin) {
      this.writeJson(res, 403, { error: 'Origin header not allowed' })
      return
    }

    const url = new URL(req.url ?? '/', 'http://127.0.0.1')
    const validPath = url.pathname === '/mcp' || url.pathname === '/mcp/' || url.pathname.startsWith('/mcp/')
    if (!validPath) {
      this.writeJson(res, 404, { error: 'Not found' })
      return
    }

    const providedToken = extractBearerToken(req.headers.authorization)
    if (!providedToken || !constantTimeTokenMatch(this.token, providedToken)) {
      this.writeJson(res, 401, { error: 'Unauthorized' })
      return
    }

    const method = (req.method ?? 'GET').toUpperCase()
    if (method === 'GET') {
      res.writeHead(405, {
        allow: 'POST, DELETE',
        'content-type': 'application/json; charset=utf-8',
      })
      res.end(JSON.stringify({ error: 'Standalone SSE stream is not offered; use POST /mcp.' }))
      return
    }

    if (method === 'DELETE') {
      const sid = typeof req.headers['mcp-session-id'] === 'string' ? req.headers['mcp-session-id'] : undefined
      if (sid) this.mcpSessions.delete(sid)
      this.writeJson(res, 200, { ok: true })
      return
    }

    if (method !== 'POST') {
      res.writeHead(405, { allow: 'POST, DELETE' })
      res.end()
      return
    }

    let rawBody: string
    try {
      rawBody = await this.readBody(req)
    } catch (err) {
      const status = (err as { statusCode?: number }).statusCode === 413 ? 413 : 400
      this.writeJson(res, status, { error: err instanceof Error ? err.message : 'Bad request' })
      return
    }

    let parsed: unknown
    try {
      parsed = JSON.parse(rawBody)
    } catch {
      this.writeJson(res, 400, {
        jsonrpc: '2.0',
        id: null,
        error: { code: -32700, message: 'Parse error' },
      })
      return
    }

    const headerSessionId =
      typeof req.headers['x-lework-session-id'] === 'string'
        ? req.headers['x-lework-session-id'].trim() || undefined
        : undefined
    const leworkSessionId = parseSessionIdFromPath(url.pathname) ?? headerSessionId

    const existingMcpSessionId =
      typeof req.headers['mcp-session-id'] === 'string' ? req.headers['mcp-session-id'].trim() : undefined

    const messages = Array.isArray(parsed) ? parsed : [parsed]
    const responses: Array<Record<string, unknown>> = []
    let issuedMcpSessionId: string | undefined
    const reqAbort = new AbortController()
    const onReqClose = () => {
      if (!res.writableEnded) reqAbort.abort()
    }
    req.once('close', onReqClose)

    try {
      for (const msg of messages) {
        if (!msg || typeof msg !== 'object') {
          responses.push({
            jsonrpc: '2.0',
            id: null,
            error: { code: -32600, message: 'Invalid Request' },
          })
          continue
        }
        const rpc = msg as JsonRpcRequest
        const isNotification = rpc.id === undefined
        const rpcMethod = typeof rpc.method === 'string' ? rpc.method : ''
        if (!rpcMethod) {
          if (!isNotification) {
            responses.push({
              jsonrpc: '2.0',
              id: rpc.id ?? null,
              error: { code: -32600, message: 'Invalid Request: missing method' },
            })
          }
          continue
        }

        if (rpcMethod === 'notifications/initialized' || rpcMethod === 'notifications/cancelled') {
          continue
        }

        try {
          const result = await this.dispatchRpc(
            rpcMethod,
            rpc.params,
            leworkSessionId,
            id => {
              issuedMcpSessionId = id
            },
            reqAbort.signal,
          )
          if (!isNotification) {
            responses.push({ jsonrpc: '2.0', id: rpc.id ?? null, result })
          }
        } catch (err) {
          if (!isNotification) {
            const code = (err as { rpcCode?: number }).rpcCode ?? -32603
            responses.push({
              jsonrpc: '2.0',
              id: rpc.id ?? null,
              error: {
                code,
                message: err instanceof Error ? err.message : 'Internal error',
              },
            })
          }
        }
      }
    } finally {
      req.removeListener('close', onReqClose)
    }

    if (res.writableEnded || res.destroyed) return

    const extraHeaders: Record<string, string> = {}
    const sidHeader = issuedMcpSessionId ?? existingMcpSessionId
    if (sidHeader) {
      extraHeaders['mcp-session-id'] = sidHeader
    }

    if (responses.length === 0) {
      res.writeHead(202, { 'cache-control': 'no-store', ...extraHeaders })
      res.end()
      return
    }

    this.writeJson(res, 200, Array.isArray(parsed) ? responses : responses[0], extraHeaders)
  }

  private async dispatchRpc(
    method: string,
    rawParams: unknown,
    leworkSessionId: string | undefined,
    onIssueMcpSessionId: (id: string) => void,
    signal?: AbortSignal,
  ): Promise<unknown> {
    const params =
      rawParams && typeof rawParams === 'object' && !Array.isArray(rawParams)
        ? (rawParams as Record<string, unknown>)
        : {}

    switch (method) {
      case 'initialize': {
        const requested = typeof params.protocolVersion === 'string' ? params.protocolVersion : ''
        const protocolVersion = SUPPORTED_PROTOCOL_VERSIONS.has(requested)
          ? requested
          : DEFAULT_PROTOCOL_VERSION
        const sid = `mcp_${crypto.randomUUID()}`
        this.mcpSessions.add(sid)
        onIssueMcpSessionId(sid)
        return {
          protocolVersion,
          capabilities: {
            tools: { listChanged: true },
          },
          serverInfo: {
            name: this.serverName,
            version: HUB_VERSION,
          },
        }
      }

      case 'ping':
        return {}

      case 'tools/list': {
        const tools = await this.delegate.listActiveTools()
        return {
          tools: tools.map(t => ({
            name: t.name,
            description: t.description,
            inputSchema: t.inputSchema,
            ...(t.readOnly ? { annotations: { readOnlyHint: true } } : {}),
          })),
        }
      }

      case 'tools/call': {
        const name = typeof params.name === 'string' ? params.name.trim() : ''
        if (!name) {
          throw Object.assign(new Error('Missing tool name'), { rpcCode: -32602 })
        }
        const args =
          params.arguments && typeof params.arguments === 'object' && !Array.isArray(params.arguments)
            ? (params.arguments as Record<string, unknown>)
            : {}
        const result = await this.delegate.callActiveTool(name, args, {
          sessionId: leworkSessionId,
          signal,
        })
        return {
          content: result.content,
          ...(result.isError ? { isError: true } : {}),
        }
      }

      default:
        throw Object.assign(new Error(`Method not found: ${method}`), { rpcCode: -32601 })
    }
  }
}

export { BrowserMcpHttpGateway as LoopbackMcpHttpGateway }
