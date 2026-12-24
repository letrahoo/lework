import type { MethodParams, NotificationAlert } from '@lework/protocol'
import { OWNER_SUBJECT } from '../config.ts'
import type { ApnsProvider } from './apns.ts'

type Target = MethodParams<'client.registerAttention'>
interface Registration {
  kid: string
  viewerSubject: string
  target: Target
  connection?: {
    id: number
    reachable: () => boolean
    send: (alert: NotificationAlert) => Promise<boolean>
  }
  expiresAt: number
}

// A suspended iPhone isn't required to keep its WebSocket alive. Keep a bounded, in-memory
// lease after network loss, never a permanent APNs subscription for an old pairing.
export const BACKGROUND_LEASE_MS = 12 * 60 * 60_000
export class AttentionRouter {
  private readonly registrations = new Set<Registration>()
  constructor(
    private readonly apns: ApnsProvider | undefined,
    private readonly credentialActive: (kid: string) => boolean,
    private readonly now: () => number = Date.now,
  ) {}

  register(
    conn: NonNullable<Registration['connection']>,
    kid: string,
    target: Target,
    viewerSubject: string = OWNER_SUBJECT,
  ): boolean {
    this.prune()
    this.unregister(conn.id, kid)
    if (!this.credentialActive(kid)) return false
    const cleanSubject = viewerSubject.trim() || OWNER_SUBJECT
    if (target.kind === 'ios') {
      if (target.environment !== this.apns?.environment) return false
      target = { ...target, token: target.token.toLowerCase() }
      this.unregister(conn.id, kid, target.token)
    }
    this.registrations.add({ kid, viewerSubject: cleanSubject, target, connection: conn, expiresAt: Infinity })
    return true
  }

  unregister(id: number, kid: string, token?: string): void {
    for (const r of this.registrations) {
      if (r.kid !== kid) continue
      const sameDevice = token && r.target.kind === 'ios' && r.target.token === token.toLowerCase()
      if (r.connection?.id === id || sameDevice) this.registrations.delete(r)
    }
  }

  disconnected(id: number): void {
    for (const r of this.registrations) {
      if (r.connection?.id !== id) continue
      if (r.target.kind === 'ios') {
        delete r.connection
        r.expiresAt = this.now() + BACKGROUND_LEASE_MS
      } else this.registrations.delete(r)
    }
    this.prune()
    const suspended = [...this.registrations].filter(r => !r.connection).sort((a, b) => b.expiresAt - a.expiresAt)
    for (const old of suspended.slice(32)) this.registrations.delete(old)
  }

  private prune(): void {
    for (const r of this.registrations) {
      if (r.expiresAt <= this.now() || !this.credentialActive(r.kid)) this.registrations.delete(r)
    }
  }

  hasBackgroundTarget(targetSubject: string = OWNER_SUBJECT): boolean {
    this.prune()
    const clean = targetSubject.trim() || OWNER_SUBJECT
    return [...this.registrations].some(r => r.viewerSubject === clean && r.target.kind === 'ios')
  }

  async route(payload: NotificationAlert, targetSubject: string = OWNER_SUBJECT): Promise<boolean> {
    this.prune()
    const clean = targetSubject.trim() || OWNER_SUBJECT
    const candidates = [...this.registrations].filter(r => r.viewerSubject === clean).reverse()
    // Only one recipient per alert. Never send the mobile push in parallel with desktop delivery.
    for (const kind of ['desktop', 'android', 'iosLocal'] as const) {
      for (const r of candidates) {
        const localKind = r.target.kind === 'ios' && r.target.foreground ? 'iosLocal' : r.target.kind
        if (localKind !== kind || !this.registrations.has(r) || !r.connection?.reachable()) continue
        if (await r.connection.send(payload)) return true
      }
    }
    for (const r of candidates.sort((a, b) => Number(!!b.connection) - Number(!!a.connection))) {
      if (r.target.kind !== 'ios' || !this.apns || !this.registrations.has(r)) continue
      const result = await this.apns.send(r.target.token, payload)
      if (result.ok) return true
      if (result.invalidToken) this.registrations.delete(r)
      else break // ambiguous transport failure: don't fan out to other phones
    }
    return false
  }
}
