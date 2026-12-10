import type { SessionMeta } from '@lework/protocol'

export interface HostNotificationWatchdogOptions {
  /** Whether background host-session notification guarding should be active right now. */
  shouldRun: () => boolean
  /** Discovers active host-native (`host:*`) sessions that are NOT superseded by a Hub-managed session. */
  discoverActiveHostSessions: () => SessionMeta[]
  /** Retains a host-session watch reference (separate from client WebSocket subscriptions). */
  retainHostWatch: (sessionId: string) => void
  /** Releases a host-session watch reference previously acquired by this watchdog. */
  releaseHostWatch: (sessionId: string) => void
  /** Scan interval while active (default 3000ms). */
  scanIntervalMs?: number
  /** Grace window after a session becomes idle before releasing its watch so final `turn.done` events flush. */
  idleCooldownMs?: number
  /** Clock provider for deterministic tests. */
  now?: () => number
}

/**
 * Keeps lightweight background watches on running host-native (`host:*`) sessions even when
 * zero clients are connected (phone locked / desktop closed), automatically releasing each
 * watch shortly after the session transitions back to idle.
 */
export class HostNotificationWatchdog {
  private readonly watchedIds = new Set<string>()
  private readonly idleSince = new Map<string, number>()
  private timer: ReturnType<typeof setInterval> | null = null
  private readonly scanIntervalMs: number
  private readonly idleCooldownMs: number
  private readonly now: () => number

  constructor(private readonly opts: HostNotificationWatchdogOptions) {
    this.scanIntervalMs = opts.scanIntervalMs ?? 3_000
    this.idleCooldownMs = opts.idleCooldownMs ?? 8_000
    this.now = opts.now ?? (() => Date.now())
  }

  get activeCount(): number {
    return this.watchedIds.size
  }

  getWatchedSessionIds(): string[] {
    return [...this.watchedIds]
  }

  /** Re-evaluates whether the watchdog should run and performs an immediate sync tick when active. */
  sync(): void {
    if (!this.opts.shouldRun()) {
      this.stop()
      return
    }
    this.tick()
    if (!this.timer) {
      this.timer = setInterval(() => {
        if (!this.opts.shouldRun()) {
          this.stop()
          return
        }
        this.tick()
      }, this.scanIntervalMs)
      this.timer.unref?.()
    }
  }

  /** Performs one reconciliation pass between discovered host sessions and watchdog-held refs. */
  tick(): void {
    if (!this.opts.shouldRun()) {
      this.stop()
      return
    }

    const nowMs = this.now()
    const sessions = this.opts.discoverActiveHostSessions()
    const activeSet = new Set<string>()

    for (const s of sessions) {
      if (!s.id.startsWith('host:')) continue
      if (s.state === 'running' || s.state === 'waiting_permission') {
        activeSet.add(s.id)
        this.idleSince.delete(s.id)
        if (!this.watchedIds.has(s.id)) {
          this.watchedIds.add(s.id)
          this.opts.retainHostWatch(s.id)
        }
      }
    }

    for (const sid of [...this.watchedIds]) {
      if (activeSet.has(sid)) continue
      const firstIdleAt = this.idleSince.get(sid)
      if (firstIdleAt === undefined) {
        this.idleSince.set(sid, nowMs)
      } else if (nowMs - firstIdleAt >= this.idleCooldownMs) {
        this.idleSince.delete(sid)
        this.watchedIds.delete(sid)
        this.opts.releaseHostWatch(sid)
      }
    }
  }

  stop(): void {
    if (this.timer) {
      clearInterval(this.timer)
      this.timer = null
    }
    for (const sid of [...this.watchedIds]) {
      this.opts.releaseHostWatch(sid)
    }
    this.watchedIds.clear()
    this.idleSince.clear()
  }
}
