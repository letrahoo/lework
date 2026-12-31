import { StdioJsonRpcProcess } from './acp-jsonrpc.ts'

function object(value: unknown): Record<string, unknown> | undefined {
  return value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : undefined
}

function entity(type: unknown, value: Record<string, unknown>): string | undefined {
  const id = type === 'tool_call' ? value.toolCallId : type === 'compaction' ? value.compactionId
    : type === 'agent_message' || type === 'agent_thought' || type === 'user_message' ? value.messageId : undefined
  return typeof id === 'string' && id ? JSON.stringify([type, id]) : undefined
}

function forkCursor(update: Record<string, unknown>): { id: string; anchor: Record<string, unknown> } | undefined {
  const anchor = object(update.anchor)
  return update.sessionUpdate === 'cursor_update' && object(object(update.capabilities)?.fork) && anchor &&
    typeof update.cursorId === 'string' && update.cursorId.length > 0 && update.cursorId.length <= 256
    ? { id: update.cursorId, anchor } : undefined
}

/** Live v1 does not echo our user message. Its boundary is after the last root entity that we actually saw. */
export class LiveClaudeForkCursors {
  private lastEntity?: string
  private beforeOutput?: string
  private candidates: string[] = []

  reset(): void { this.lastEntity = this.beforeOutput = undefined; this.candidates = [] }
  startPrompt(): void { this.beforeOutput = this.lastEntity; this.candidates = [] }
  finishPrompt(): { forkCursorIds?: string[] } {
    const ids = this.candidates
    this.beforeOutput = undefined
    this.candidates = []
    return ids.length ? { forkCursorIds: ids } : {}
  }

  observe(update: Record<string, unknown>): void {
    if (object(object(update._meta)?.claudeCode)?.parentToolUseId) return
    const cursor = forkCursor(update)
    if (cursor) {
      if (this.beforeOutput && cursor.anchor.position === 'after' &&
          entity(cursor.anchor.type, cursor.anchor) === this.beforeOutput && !this.candidates.includes(cursor.id)) {
        // A no-output turn can report both a prompt and an end cursor at the same entity. Only a later
        // explicit `before user_message` from native replay can turn these opaque IDs into a fork point.
        if (this.candidates.length < 8) this.candidates.push(cursor.id)
        else { this.candidates = []; this.beforeOutput = undefined }
      }
      return
    }
    const kind = String(update.sessionUpdate ?? '').replace(/_chunk$/, '')
    const id = entity(kind === 'compaction_update' ? 'compaction' : kind, update)
    if (id) { this.lastEntity = id; this.beforeOutput = undefined }
  }
}

/** Detached v1 reads never resume, acquire a writer, send a prompt or mutate the source/workspace. */
export async function withClaudeForkCursors<T>(
  command: string, args: string[], env: NodeJS.ProcessEnv, nativeId: string, cwd: string,
  visit: (beforeUser: ReadonlyMap<string, string>, fork: (cursorId: string) => Promise<string>) => Promise<T>,
): Promise<T> {
  const points = new Map<string, string>()
  const rpc = new StdioJsonRpcProcess({ command, args, cwd, env, onInbound: msg => {
    if (msg.kind === 'request') { rpc.respondError(msg.id, -32601, 'Unsupported reader callback'); return }
    if (msg.method !== 'session/update' || msg.params.sessionId !== nativeId) return
    const update = object(msg.params.update)
    const cursor = update && !object(object(update._meta)?.claudeCode)?.parentToolUseId && forkCursor(update)
    if (cursor && cursor.anchor.position === 'before' && cursor.anchor.type === 'user_message' &&
        typeof cursor.anchor.messageId === 'string' && cursor.anchor.messageId) points.set(cursor.anchor.messageId, cursor.id)
  } })
  rpc.start()
  try {
    const init = object(await rpc.request('initialize', { protocolVersion: 1, clientCapabilities: { session: { cursors: {} }, subagents: {} } }, 10_000))
    const caps = object(object(init?.agentCapabilities)?.sessionCapabilities)
    const read = object(object(init?._meta)?.sessionRead)
    if (init?.protocolVersion === 1 && object(caps?.fork) && read?.supported === true) {
      await rpc.request('_session/read', {
        sessionId: nativeId, cwd,
        ...(object(object(read.filters)?.subagents) ? { filters: { subagents: 'status' } } : {}),
      }, 30_000)
    }
    return await visit(points, async cursorId => {
      if (![...points.values()].includes(cursorId)) throw new Error('这条消息已没有可用的分支位置。')
      const forked = object(await rpc.request('session/fork', { sessionId: nativeId, cursorId, cwd, mcpServers: [] }, 30_000))
      if (typeof forked?.sessionId !== 'string' || !forked.sessionId.trim() || forked.sessionId === nativeId) {
        throw new Error('引擎未创建独立会话。')
      }
      return forked.sessionId
    })
  } finally { await rpc.close() }
}
