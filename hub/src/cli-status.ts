import crypto from 'node:crypto'
import https from 'node:https'
import type { TLSSocket } from 'node:tls'
import type { MethodResult } from '@lework/protocol'

export type LocalHubCallFailureReason =
  | 'connection_refused'
  | 'timeout'
  | 'tls_mismatch'
  | 'http_error'
  | 'invalid_json'
  | 'network_error'

export type LocalHubCallResult<T> =
  | { ok: true; data: T }
  | {
      ok: false
      reason: LocalHubCallFailureReason
      statusCode?: number
      error?: string
    }

export interface LocalHubAdminRequestOptions {
  host?: string
  port: number
  expectedFp: string
  token?: string
  method: 'GET' | 'POST' | 'DELETE'
  pathname: string
  body?: unknown
  timeoutMs?: number
}

export function callLocalHubAdminDetailed<T>(opts: LocalHubAdminRequestOptions): Promise<LocalHubCallResult<T>> {
  return new Promise(resolve => {
    let settled = false
    const finish = (result: LocalHubCallResult<T>) => {
      if (settled) return
      settled = true
      resolve(result)
    }

    const headers: Record<string, string> = {}
    if (opts.token) headers.authorization = `Bearer ${opts.token}`
    if (opts.body !== undefined) headers['content-type'] = 'application/json'

    const req = https.request(
      {
        host: opts.host ?? '127.0.0.1',
        port: opts.port,
        method: opts.method,
        path: opts.pathname,
        rejectUnauthorized: false,
        agent: false,
        timeout: opts.timeoutMs ?? 4_000,
        headers,
      },
      res => {
        const sock = res.socket as TLSSocket
        const raw = sock.getPeerCertificate?.()?.raw
        const fp = raw ? crypto.createHash('sha256').update(raw).digest('hex') : ''
        if (fp !== opts.expectedFp) {
          res.resume()
          finish({
            ok: false,
            reason: 'tls_mismatch',
            statusCode: res.statusCode,
            error: 'TLS certificate fingerprint mismatch',
          })
          return
        }
        const statusCode = res.statusCode ?? 500
        if (statusCode >= 400) {
          res.resume()
          finish({
            ok: false,
            reason: 'http_error',
            statusCode,
            error: `HTTP ${statusCode}`,
          })
          return
        }
        let buf = ''
        res.setEncoding('utf8')
        res.on('data', c => (buf += c))
        res.on('end', () => {
          try {
            finish({ ok: true, data: JSON.parse(buf) as T })
          } catch {
            finish({ ok: false, reason: 'invalid_json', statusCode, error: 'Invalid JSON response' })
          }
        })
      },
    )
    req.on('error', err => {
      const code = (err as NodeJS.ErrnoException | undefined)?.code
      if (code === 'ECONNREFUSED' || code === 'EHOSTUNREACH' || code === 'ENETUNREACH') {
        finish({ ok: false, reason: 'connection_refused', error: err.message })
      } else {
        finish({ ok: false, reason: 'network_error', error: err.message })
      }
    })
    req.on('timeout', () => {
      req.destroy()
      finish({ ok: false, reason: 'timeout', error: `Request timed out after ${opts.timeoutMs ?? 4_000}ms` })
    })
    if (opts.body !== undefined) req.write(JSON.stringify(opts.body))
    req.end()
  })
}

export async function callLocalHubAdmin<T>(opts: LocalHubAdminRequestOptions): Promise<T | null> {
  const res = await callLocalHubAdminDetailed<T>(opts)
  return res.ok ? res.data : null
}

export interface LocalHubHealthSummary {
  ok?: boolean
  version?: string
  hub?: {
    id?: string
    name?: string
    role?: 'master' | 'slave' | 'standalone'
    platform?: string
    version?: string
  }
}

export type LocalHubStatusProbeResult =
  | { state: 'online'; status: MethodResult<'hub.status'> }
  | {
      state: 'online_degraded'
      health?: LocalHubHealthSummary
      statusFailureReason: LocalHubCallFailureReason
      statusError?: string
    }
  | { state: 'tls_mismatch'; error: string }
  | { state: 'offline'; reason: LocalHubCallFailureReason; error?: string }

export const DEFAULT_LOCAL_STATUS_TIMEOUT_MS = 12_000
export const DEFAULT_LOCAL_HEALTH_TIMEOUT_MS = 2_000

/**
 * Probes the local Hub daemon with a generous `/v1/status` timeout (accommodating cold-start
 * engine readiness probes) and falls back to lightweight `/healthz` + `/v1/auth/discover` checks
 * so a slow status probe is never misreported as `OFFLINE (not listening)`.
 */
export async function probeLocalHubStatus(opts: {
  host?: string
  port: number
  expectedFp: string
  token: string
  statusTimeoutMs?: number
  healthTimeoutMs?: number
}): Promise<LocalHubStatusProbeResult> {
  const host = opts.host ?? '127.0.0.1'
  const statusRes = await callLocalHubAdminDetailed<MethodResult<'hub.status'>>({
    host,
    port: opts.port,
    expectedFp: opts.expectedFp,
    token: opts.token,
    method: 'GET',
    pathname: '/v1/status',
    timeoutMs: opts.statusTimeoutMs ?? DEFAULT_LOCAL_STATUS_TIMEOUT_MS,
  })
  if (statusRes.ok) {
    return { state: 'online', status: statusRes.data }
  }
  if (statusRes.reason === 'connection_refused') {
    return { state: 'offline', reason: statusRes.reason, error: statusRes.error }
  }
  if (statusRes.reason === 'tls_mismatch') {
    return {
      state: 'tls_mismatch',
      error: `Port ${opts.port} is responding, but its TLS certificate fingerprint does not match ~/.lework/tls/.`,
    }
  }

  // `/v1/status` timed out or returned an HTTP error — probe lightweight endpoints that skip engine probing.
  const healthTimeoutMs = opts.healthTimeoutMs ?? DEFAULT_LOCAL_HEALTH_TIMEOUT_MS
  for (const pathname of ['/healthz', '/v1/auth/discover']) {
    const healthRes = await callLocalHubAdminDetailed<LocalHubHealthSummary>({
      host,
      port: opts.port,
      expectedFp: opts.expectedFp,
      method: 'GET',
      pathname,
      timeoutMs: healthTimeoutMs,
    })
    if (healthRes.ok) {
      return {
        state: 'online_degraded',
        health: healthRes.data,
        statusFailureReason: statusRes.reason,
        statusError: statusRes.error,
      }
    }
    if (healthRes.reason === 'tls_mismatch') {
      return {
        state: 'tls_mismatch',
        error: `Port ${opts.port} is responding, but its TLS certificate fingerprint does not match ~/.lework/tls/.`,
      }
    }
    if (healthRes.reason === 'http_error' && healthRes.statusCode === 503) {
      return {
        state: 'online_degraded',
        statusFailureReason: statusRes.reason,
        statusError: 'Hub daemon is starting or shutting down (HTTP 503)',
      }
    }
    if (healthRes.reason === 'connection_refused') {
      return { state: 'offline', reason: 'connection_refused', error: healthRes.error }
    }
  }

  return { state: 'offline', reason: statusRes.reason, error: statusRes.error }
}
