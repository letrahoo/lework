import { ErrorCode } from '@lework/protocol'
import { HubRpcError } from '../security/path-guard.ts'

export const DEFAULT_IDLE_QUIET_MS = 20_000

/**
 * Coordinates safe draining and admission fencing before Hub switches to a newly staged release.
 *
 * - Normal operation: tracks in-flight mutating RPCs and recent engine/session activity.
 * - Pre-restart fence: once `enterFence()` is called right before handoff to the supervisor,
 *   new mutating RPCs fail fast with `Conflict` while read-only status queries stay available.
 */
export class IdleUpdateGate {
  private pendingMutations = 0
  private fenced = false
  private lastActivityMs: number

  constructor(
    private readonly now: () => number = () => performance.now(),
    private readonly quietWindowMs: number = DEFAULT_IDLE_QUIET_MS,
  ) {
    this.lastActivityMs = now()
  }

  get fenceActive(): boolean {
    return this.fenced
  }

  get pendingCount(): number {
    return this.pendingMutations
  }

  noteActivity(): void {
    this.lastActivityMs = this.now()
  }

  isQuiet(windowMs = this.quietWindowMs): boolean {
    if (this.pendingMutations > 0) return false
    return this.now() - this.lastActivityMs >= windowMs
  }

  enterFence(): boolean {
    if (this.fenced) return false
    this.fenced = true
    return true
  }

  releaseFence(): void {
    this.fenced = false
    this.noteActivity()
  }

  async run<T>(work: () => Promise<T>): Promise<T> {
    if (this.fenced) {
      throw new HubRpcError(ErrorCode.Conflict, '主机正在升级重启，请稍候片刻…')
    }
    this.pendingMutations++
    this.noteActivity()
    try {
      return await work()
    } finally {
      this.pendingMutations--
      this.noteActivity()
    }
  }
}
