import { ErrorCode, type AgentEvent } from '@lework/protocol'
import { HubRpcError } from './security/path-guard.ts'
import type { SessionManager } from './session-manager.ts'

type Snapshot = ReturnType<SessionManager['subscribeSnapshot']>

// Legacy Darwin clients close the connection at 1 MiB. Leave room for JSON-RPC framing.
const budget = 960 * 1024
const bytes = (value: unknown) => Buffer.byteLength(JSON.stringify(value))

// Only shrink a single item when it cannot fit even on a page of its own.
// Never mutate the transcript or change permission prompts and action identifiers.
export function iosStreamEvent(event: AgentEvent, limit = budget): AgentEvent {
  if (bytes(event) <= limit) return event
  const preview = (value?: string) => value && value.length > 16000
    ? value.slice(0, 16000) + '…（内容过长，仅显示部分）'
    : value
  switch (event.type) {
    case 'message.user': {
      const { imagePreviews, ...message } = event
      const result = { ...message, imageCount: message.imageCount ?? imagePreviews?.length }
      return bytes(result) <= limit ? result : { ...result, text: preview(message.text)! }
    }
    case 'tool.call':
      return { ...event, input: preview(event.input), output: preview(event.output) }
    case 'tool.update':
      return { ...event, output: preview(event.output) }
    case 'message.assistant.delta':
    case 'reasoning.delta':
      return { ...event, text: preview(event.text)! }
    default:
      return event
  }
}

export function iosStreamPage(snap: Snapshot, aroundSeq?: number): Snapshot {
  const { events } = snap
  const available = budget - bytes({ ...snap, events: [] }) - 64
  const tooLarge = () => new HubRpcError(ErrorCode.Internal, '这条消息太大，请在桌面端查看。')
  if (available < 1) throw tooLarge()
  if (!events.length) return snap

  // Grow a contiguous window from the newest event or the requested search hit.
  const found = aroundSeq === undefined ? -1 : events.findIndex(e => e.seq >= aroundSeq)
  const anchor = found < 0 ? events.length - 1 : found
  const item = iosStreamEvent(events[anchor]!, available)
  let remaining = available - bytes(item)
  if (remaining < 0) throw tooLarge()
  let start = anchor
  let end = anchor + 1
  while (end < events.length) {
    const cost = bytes(events[end]) + 1
    if (cost > remaining) break
    remaining -= cost
    end++
  }
  while (start > 0) {
    const cost = bytes(events[start - 1]) + 1
    if (cost > remaining) break
    remaining -= cost
    start--
  }
  if (start === 0 && end === events.length && item === events[anchor]) return snap
  // Prefer whole turns when possible. For a single huge turn the client can merge
  // adjacent pages by message ID. Never move past the search hit.
  if (start > 0) {
    for (let i = start; i <= anchor; i++) {
      if (events[i]!.type === 'message.user') {
        start = i
        break
      }
    }
  }
  const page = events.slice(start, end)
  page[anchor - start] = item
  return {
    ...snap,
    events: page,
    earliestSeq: page[0]!.seq,
    truncated: snap.truncated || start > 0 || end < events.length,
    hasMoreBefore: snap.hasMoreBefore || start > 0,
    hasMoreAfter: snap.hasMoreAfter || end < events.length,
    latestPlan: end < events.length ? undefined : snap.latestPlan,
  }
}
