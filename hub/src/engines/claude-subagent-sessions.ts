import { randomUUID } from 'node:crypto'
import { PlanEntry, ToolKind, ToolStatus, type AgentEvent, type AgentEventBody, type SessionMeta, type SubagentSummary } from '@lework/protocol'
import { extractAcpLocations, extractAcpToolOutput } from './acp-helpers.ts'
import { readClaudeContextGauge } from './claude-turn-updates.ts'
import type { EngineSessionInit, LiveSubagents } from './types.ts'

const record = (v: unknown): v is Record<string, unknown> => !!v && typeof v === 'object' && !Array.isArray(v)
const working = (s: SubagentSummary['state']) => s === 'running' || s === 'waiting_permission'
const liveId = () => `live:claude-subagent:${randomUUID()}`

interface Child {
  nativeId: string
  parent: string
  historyId?: string
  summary: SubagentSummary
  cancel: boolean
  messageId: string
  nextSeq: number
  events: AgentEvent[]
  settle?: (error?: string) => void
}

/** ACP v1 non-AIR RFD: only the announcing parent grants control of a child's current work. */
export class ClaudeSubagentSessions implements LiveSubagents {
  private readonly byNative = new Map<string, Child>()
  private readonly byId = new Map<string, Child>()
  private readonly otherRoots = new Set<string>()
  private root?: string
  private live = false

  constructor(
    private readonly init: EngineSessionInit,
    private readonly cancelNative: (nativeId: string) => void,
    private readonly onEnded: (id: string) => void,
  ) {}

  begin(replayRoot?: string): void {
    this.live = false
    for (const child of this.byId.values()) child.settle?.('与子任务的连接已结束，未确认停止。')
    this.byNative.clear()
    this.byId.clear()
    this.otherRoots.clear()
    this.root = replayRoot
    this.init.onLiveSubagentsChanged?.()
  }

  opened(root: string): void {
    if (this.root && this.root !== root) this.begin()
    this.root = root
    // A replayed running state is NOT current, even if a later metadata patch grants a capability.
    for (const child of this.byId.values()) {
      if (working(child.summary.state)) child.summary = { ...child.summary, state: 'idle', statusText: '状态未知', stopToken: undefined }
    }
    this.live = true
  }

  excludeRoot(id: string): void { this.otherRoots.add(id) }

  get hasChildren(): boolean { return this.byNative.size > 0 }
  acceptsInput(id: string): boolean {
    const child = this.byId.get(id)
    return this.live && !!child && working(child.summary.state)
  }
  idFor(native: unknown): string | undefined {
    return typeof native === 'string' ? this.byNative.get(native)?.summary.id : undefined
  }
  traffic(id: string, u: Record<string, unknown>): void {
    const child = this.byId.get(id)
    if (!child) return
    const k = u.sessionUpdate
    if (k === 'agent_message_chunk' || k === 'agent_message' || k === 'agent_thought_chunk') {
      const text = record(u.content) ? u.content.text : u.text
      if (typeof text !== 'string' || !text) return
      const messageId = typeof u.messageId === 'string' ? u.messageId : child.messageId
      this.emit(id, k === 'agent_thought_chunk' ? { type: 'reasoning.delta', messageId: `${messageId}_think`, text } :
        { type: 'message.assistant.delta', messageId, text })
    } else if ((k === 'tool_call' || k === 'tool_call_update') && typeof u.toolCallId === 'string') {
      const status = ToolStatus.safeParse(u.status).data
      const title = typeof u.title === 'string' ? u.title : undefined
      if (k === 'tool_call') this.emit(id, { type: 'tool.call', toolCallId: u.toolCallId, title: title ?? 'Tool',
        kind: ToolKind.safeParse(u.kind).data ?? 'other', status: status ?? 'in_progress',
        input: typeof u.rawInput === 'string' ? u.rawInput : JSON.stringify(u.rawInput), locations: extractAcpLocations(u.locations) })
      else this.emit(id, { type: 'tool.update', toolCallId: u.toolCallId, title, status, output: extractAcpToolOutput(u) })
    } else if (k === 'plan' && Array.isArray(u.entries)) {
      const entries = u.entries.flatMap(entry => { const parsed = PlanEntry.safeParse(entry); return parsed.success ? [parsed.data] : [] })
      this.emit(id, { type: 'plan.updated', entries })
      child.summary = { ...child.summary, stepsDone: entries.filter(e => e.status === 'completed').length, stepsTotal: entries.length }
      if (this.live) this.init.onLiveSubagentsChanged?.()
    } else if (k === 'usage_update') {
      const gauge = readClaudeContextGauge(u)
      if (gauge) this.emit(id, { type: 'usage', ...gauge })
    }
    // Child model/mode/configuration and costs must not change the root.
  }

  list(): Array<{ summary: SubagentSummary; historyId?: string }> {
    return [...this.byId.values()].map(({ summary, historyId }) => ({ summary, historyId }))
  }

  snapshot(id: string): { session: SessionMeta; events: AgentEvent[] } | undefined {
    const child = this.byId.get(id)
    if (!child) return undefined
    const { state, title, workspace, createdAt, updatedAt, statusText } = child.summary
    return { session: { id, engineId: 'claude', title, cwd: workspace ?? this.init.cwd, state,
      createdAt: createdAt ?? updatedAt, updatedAt, liveStatusText: statusText, lastSeq: child.nextSeq - 1 }, events: child.events }
  }

  emit(id: string, body: AgentEventBody): void {
    const child = this.byId.get(id)
    if (!child) return
    const event = { ...body, sessionId: id, seq: child.nextSeq++, ts: Date.now() }
    child.events.push(event)
    if (child.events.length > 512) child.events.shift()
    if (body.type === 'tool.call' || body.type === 'message.user') child.messageId = `msg_${randomUUID()}`
    if (this.live) this.init.onLiveSubagentEvent?.(event)
  }

  update(parent: unknown, u: Record<string, unknown>): void {
    const native = u.sessionId
    if (!this.root || typeof parent !== 'string' || typeof native !== 'string' || !native || native.length > 256 ||
        native === this.root || native === this.init.sessionId || native === parent || this.otherRoots.has(native)) return
    const ancestor = this.byNative.get(parent)
    if (parent !== this.root && !ancestor) return // The RFD announces every ancestor first.
    let child = this.byNative.get(native)
    if (child && child.parent !== parent) return
    const now = Date.now()
    if (!child) {
      // Bound per-handle memory; disk history remains available for untracked children.
      if (this.byId.size >= 256) return
      child = { nativeId: native, parent, summary: { id: liveId(), title: '子任务', state: 'idle',
        parentId: ancestor?.summary.id ?? this.init.sessionId, depth: (ancestor?.summary.depth ?? 0) + 1,
        createdAt: now, updatedAt: now, workspace: ancestor?.summary.workspace ?? this.init.cwd },
        historyId: `host:claude-subagent:${this.root}:agent-${native}`, cancel: false,
        messageId: `msg_${randomUUID()}`, nextSeq: 0, events: [] }
      this.byNative.set(native, child)
      this.byId.set(child.summary.id, child)
    }
    const s = { ...child.summary, updatedAt: now }
    const prevState = s.state
    if (typeof u.title === 'string' && u.title.trim()) s.title = u.title.trim()
    if (typeof u.description === 'string' && u.description.trim()) {
      if (s.title !== u.description && s.title !== '子任务') s.role = s.title
      s.title = u.description.trim()
    }
    if (typeof u.cwd === 'string') s.workspace = u.cwd
    else if (u.cwd === null) s.workspace = ancestor?.summary.workspace ?? this.init.cwd
    // Omitted capabilities are a patch, not a revocation; null/{} revoke. Historical grants never count.
    if ('capabilities' in u) child.cancel = this.live && record(u.capabilities) && record(u.capabilities.cancel)
    const work = record(u.state) ? u.state : undefined
    if ('state' in u) {
      switch (work?.state) {
        case 'running': s.state = 'running'; s.statusText = '运行中'; break
        case 'requires_action': s.state = 'waiting_permission'; s.statusText = '等待确认'; break
        case 'idle':
          s.state = work.stopReason === 'error' ? 'error' : 'closed'
          s.statusText = work.stopReason === 'cancelled' ? '已停止' : s.state === 'error' ? '执行出错' : '已结束'
          break
        default: s.state = 'idle'; s.statusText = '状态未知'; child.cancel = false
      }
    }
    if (!working(s.state) || !child.cancel || !this.live) s.stopToken = undefined
    else if (!s.stopToken && !child.settle) s.stopToken = randomUUID()
    child.summary = s
    if (working(s.state) && !working(prevState)) child.messageId = `msg_${randomUUID()}`
    if (work && !working(s.state)) {
      this.onEnded(s.id)
      if (record(work.error) && typeof work.error.message === 'string') this.emit(s.id, { type: 'error', message: work.error.message })
      child.settle?.(work.state === 'idle' && work.stopReason === 'cancelled' ? undefined :
        work.state === 'idle' ? '子任务已结束，但未确认是此次停止操作。' : '子任务状态未知，未确认停止。')
    } else if (!child.cancel) child.settle?.('此子任务已不支持停止。')
    if (this.live) this.init.onLiveSubagentsChanged?.()
  }

  /** Each linked message has two views. Only the view addressed to this transcript is rendered. */
  message(native: unknown, u: Record<string, unknown>): void {
    if (typeof native !== 'string' || typeof u.messageId !== 'string' || !Array.isArray(u.content)) return
    const text = u.content.filter(record).map(c => c.type === 'text' && typeof c.text === 'string' ? c.text : '').filter(Boolean).join('\n')
    if (!text) return
    const destination = this.byNative.get(native)
    if (!destination && (!this.live || native !== this.root)) return
    const sender = u.senderSessionId, recipient = u.recipientSessionId
    if (native !== sender && native !== recipient) return
    const peer = this.byNative.get(String(native === sender ? recipient : sender))
    const emit = (body: AgentEventBody) => destination ? this.emit(destination.summary.id, body) : this.init.emit(body)
    if (peer && (peer.parent === native || !destination)) {
      emit({ type: 'tool.call', toolCallId: `delegate_${u.messageId}`, title: 'Agent', kind: 'other', status: 'completed',
        input: JSON.stringify({ subagentId: peer.summary.id, historySubagentId: peer.historyId, description: peer.summary.title, ...(native === sender ? { prompt: text } : {}) }),
        ...(native === recipient ? { output: text } : {}) })
    } else if (destination) {
      emit({ type: native === sender ? 'message.assistant.delta' : 'message.user', messageId: `delegate_${u.messageId}`, text })
    }
  }

  async stop(id: string, token: string): Promise<void> {
    const child = this.byId.get(id)
    if (!this.live || !child || child.nativeId === this.root || this.otherRoots.has(child.nativeId) || !child.cancel ||
        !working(child.summary.state) || !token || child.summary.stopToken !== token || child.settle) {
      throw new Error('此子任务已结束、状态已变化或不支持停止。')
    }
    // session/cancel is a notification. A successful write alone is NOT a stopped task.
    await new Promise<void>((resolve, reject) => {
      const timer = setTimeout(() => child.settle?.('尚未收到子任务的停止确认，请查看最新状态。'), 8_000)
      timer.unref?.()
      child.settle = error => {
        clearTimeout(timer)
        child.settle = undefined
        if (error) reject(new Error(error)); else resolve()
      }
      try { this.cancelNative(child.nativeId) } catch { child.settle?.('未能向子任务发送停止请求。') }
    })
  }
}
