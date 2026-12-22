import { ErrorCode, type AgentEvent } from '@lework/protocol'
import { HubRpcError } from './security/path-guard.ts'
import type { SessionManager } from './session-manager.ts'
import { downscaleInlineImageBase64 } from './storage/attachment-store.ts'

type Snapshot = ReturnType<SessionManager['subscribeSnapshot']>

// Legacy Darwin clients close the connection at 1 MiB. Leave room for JSON-RPC framing.
const budget = 960 * 1024
const bytes = (value: unknown) => Buffer.byteLength(JSON.stringify(value))

function downscalePreviewsForIos(previews: string[]): string[] | undefined {
  const shrunk: string[] = []
  let changed = false
  for (const raw of previews) {
    if (raw.length <= 260_000) {
      shrunk.push(raw)
      continue
    }
    const downscaled = downscaleInlineImageBase64(raw)
    if (!downscaled) return undefined
    shrunk.push(downscaled)
    if (downscaled !== raw) changed = true
  }
  return changed ? shrunk : undefined
}

// Only shrink a single item when it cannot fit even on a page of its own.
// Never mutate the transcript or change permission prompts and action identifiers.
export function iosStreamEvent(event: AgentEvent, limit = budget): AgentEvent {
  if (bytes(event) <= limit) return event
  const preview = (value?: string) => value && value.length > 16000
    ? value.slice(0, 16000) + '…（内容过长，仅显示部分）'
    : value
  switch (event.type) {
    case 'message.user': {
      if (event.imagePreviews?.length) {
        const downscaledPreviews = downscalePreviewsForIos(event.imagePreviews)
        if (downscaledPreviews) {
          const withThumbs: AgentEvent = { ...event, imagePreviews: downscaledPreviews }
          if (bytes(withThumbs) <= limit) return withThumbs
        }
      }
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
  const fitEvent = (ev: AgentEvent) => (bytes(ev) > available ? iosStreamEvent(ev, available) : ev)
  const item = fitEvent(events[anchor]!)
  let remaining = available - bytes(item)
  if (remaining < 0) throw tooLarge()
  let start = anchor
  let end = anchor + 1
  const overrides = new Map<number, AgentEvent>()
  if (item !== events[anchor]) overrides.set(anchor, item)
  while (end < events.length) {
    const candidate = fitEvent(events[end]!)
    const cost = bytes(candidate) + 1
    if (cost > remaining) break
    if (candidate !== events[end]) overrides.set(end, candidate)
    remaining -= cost
    end++
  }
  while (start > 0) {
    const candidate = fitEvent(events[start - 1]!)
    const cost = bytes(candidate) + 1
    if (cost > remaining) break
    if (candidate !== events[start - 1]) overrides.set(start - 1, candidate)
    remaining -= cost
    start--
  }
  if (start === 0 && end === events.length && overrides.size === 0) return snap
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
  for (const [idx, shrunk] of overrides) {
    if (idx >= start && idx < end) page[idx - start] = shrunk
  }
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
