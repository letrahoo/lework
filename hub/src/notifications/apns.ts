import { createPrivateKey, sign, type KeyObject } from 'node:crypto'
import { readFileSync } from 'node:fs'
import http2, { type ClientHttp2Session, type ClientHttp2Stream } from 'node:http2'
import { isAbsolute } from 'node:path'
import type { NotificationAlert } from '@lework/protocol'

const origins = {
  sandbox: 'https://api.sandbox.push.apple.com',
  production: 'https://api.push.apple.com',
} as const

type Environment = keyof typeof origins
const messages: Record<NotificationAlert['kind'], string> = {
  approval_needed: '有一项操作等待你确认。',
  turn_completed: '任务已完成，打开 Lework 查看。',
  turn_failed: '任务未能完成，打开 Lework 查看。',
  test: '此设备可以接收 Lework 通知。',
}

export interface ApnsProvider {
  readonly environment: Environment
  send(deviceToken: string, payload: Pick<NotificationAlert, 'kind'>): Promise<{
    ok: boolean
    error?: string
    invalidToken?: boolean
  }>
  dispose(): void
}

/** Unconfigured/invalid credentials disable just APNs. No secrets or OS error strings are logged. */
export function createApnsProvider(env: NodeJS.ProcessEnv = process.env): ApnsProvider | undefined {
  const environment = env.LEWORK_APNS_ENVIRONMENT
  const teamId = env.LEWORK_APNS_TEAM_ID ?? ''
  const keyId = env.LEWORK_APNS_KEY_ID ?? ''
  const topic = env.LEWORK_APNS_TOPIC ?? ''
  const keyPath = env.LEWORK_APNS_KEY_PATH ?? ''
  if ((environment !== 'production' && environment !== 'sandbox') ||
      !/^[A-Z0-9]{10}$/.test(teamId) || !/^[A-Z0-9]{10}$/.test(keyId) ||
      !/^[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+$/.test(topic) || topic.length > 255 || !isAbsolute(keyPath)) return

  let key: KeyObject
  try {
    key = createPrivateKey(readFileSync(keyPath))
    if (key.asymmetricKeyType !== 'ec' || key.asymmetricKeyDetails?.namedCurve !== 'prime256v1') return
  } catch { return }

  let cached: { issued: number; jwt: string } | undefined
  function jwt(now: number): string {
    // APNs limits key-token updates; reuse between sends, but renew before its one-hour expiry.
    if (cached && now >= cached.issued && now - cached.issued < 50 * 60) return cached.jwt
    const encode = (value: object) => Buffer.from(JSON.stringify(value)).toString('base64url')
    const input = `${encode({ alg: 'ES256', kid: keyId })}.${encode({ iss: teamId, iat: now })}`
    const signature = sign('sha256', Buffer.from(input), { key, dsaEncoding: 'ieee-p1363' })
    cached = { issued: now, jwt: `${input}.${signature.toString('base64url')}` }
    return cached.jwt
  }

  const origin = origins[environment]
  let session: ClientHttp2Session | undefined
  function connection(): ClientHttp2Session {
    if (session && !session.closed && !session.destroyed) return session
    // No configurable origin, proxy, redirects or non-TLS transport. Keep normal TLS verification on.
    const next = http2.connect(origin, { rejectUnauthorized: true })
    next.setTimeout(60_000, () => next.close())
    next.on('error', () => next.destroy())
    next.on('goaway', () => next.close())
    session = next
    return next
  }

  return {
    environment,
    dispose() { session?.destroy(); session = undefined },
    async send(deviceToken, { kind }) {
      if (!/^(?:[a-fA-F0-9]{2}){1,256}$/.test(deviceToken)) return { ok: false, error: 'Invalid APNs device token' }
      if (!Object.hasOwn(messages, kind)) return { ok: false, error: 'Unknown notification kind' }
      try {
        const now = Math.floor(Date.now() / 1000)
        const req = connection().request({
          ':method': 'POST', ':path': `/3/device/${deviceToken}`,
          authorization: `bearer ${jwt(now)}`, 'apns-topic': topic, 'apns-push-type': 'alert',
          'apns-priority': '10', 'apns-expiration': String(now + 5 * 60), 'content-type': 'application/json',
        })
        // Build from an allowlist; never serialize caller-supplied title, message, URL, IDs or metadata.
        const body = JSON.stringify({ aps: { alert: { title: 'Lework', body: messages[kind] }, sound: 'default' } })
        const { status, reason } = await post(req, body)
        if (status === 200) return { ok: true }
        if (status === 410 && reason === 'Unregistered') return { ok: false, error: 'APNs HTTP 410', invalidToken: true }
        return { ok: false, error: `APNs HTTP ${status}` }
      } catch {
        // TLS, OS and HTTP/2 errors may include the device token or request details. Never surface them.
        return { ok: false, error: 'APNs unavailable' }
      }
    },
  }
}

function post(req: ClientHttp2Stream, body: string): Promise<{ status: number; reason?: string }> {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => req.destroy(new Error('APNs timeout')), 8_000)
    let status = 0
    let response = ''
    req.on('response', headers => { status = Number(headers[':status']) })
    req.setEncoding('utf8')
    req.on('data', (chunk: string) => {
      if (response.length + chunk.length > 4096) req.destroy(new Error('Invalid APNs response'))
      else response += chunk
    })
    req.once('error', reject)
    req.once('close', () => { clearTimeout(timer); reject(new Error('APNs stream closed')) })
    req.once('end', () => {
      clearTimeout(timer)
      if (!status || req.rstCode) { reject(new Error('Incomplete APNs response')); return }
      let reason: string | undefined
      if (status === 410) {
        try { reason = JSON.parse(response).reason } catch { /* An ambiguous response must not revoke a token. */ }
      }
      resolve({ status, reason })
    })
    req.end(body)
  })
}
