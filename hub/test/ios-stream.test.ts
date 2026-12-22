import { describe, expect, it } from 'vitest'
import type { AgentEvent, SessionMeta } from '@lework/protocol'
import { iosStreamEvent, iosStreamPage } from '../src/ios-stream.ts'
import { sliceSessionWindow } from '../src/session-manager.ts'

const session = { id: 'mobile', lastSeq: 11 } as SessionMeta
const events: AgentEvent[] = Array.from({ length: 12 }, (_, seq) => ({
  type: 'message.user', sessionId: session.id, seq, ts: seq, messageId: String(seq),
  text: '照片', imageCount: 1, imagePreviews: ['a'.repeat(250_000)],
}))
const size = (result: unknown) => Buffer.byteLength(JSON.stringify({ jsonrpc: '2.0', id: 1, result }))

describe('iOS stream transport', () => {
  it('paginates back to the beginning without losing previews or duplicating events', () => {
    let beforeSeq: number | undefined
    const restored: AgentEvent[] = []
    for (let i = 0; i < events.length; i++) {
      const snap = sliceSessionWindow(session, events, -1, 0, { beforeSeq, limit: 220 })
      const page = iosStreamPage(snap)
      expect(size(page)).toBeLessThan(1024 ** 2)
      expect(page.earliestSeq).toBeLessThan(beforeSeq ?? events.length)
      restored.unshift(...page.events)
      if (!page.hasMoreBefore) break
      beforeSeq = page.earliestSeq
    }
    expect(restored).toEqual(events)
  })

  it('marks a bounded reconnect as a replacement tail and retains the search hit', () => {
    const tail = iosStreamPage(sliceSessionWindow(session, events, 1, 0))
    expect(tail).toMatchObject({ truncated: true, hasMoreBefore: true, hasMoreAfter: false })
    expect(tail.events.at(-1)?.seq).toBe(11)
    const hit = iosStreamPage(sliceSessionWindow(session, events, -1, 0, { aroundSeq: 4 }), 4)
    expect(hit.events.some(e => e.seq === 4)).toBe(true)
    expect(hit.hasMoreAfter).toBe(true)
    expect(size(hit)).toBeLessThan(1024 ** 2)
  })

  it('measures encoded bytes, leaves small events intact and bounds individual oversized events', () => {
    const output = '图'.repeat(400_000)
    const tool: AgentEvent = { type: 'tool.update', seq: 1, ts: 1, sessionId: 'mobile', toolCallId: 't', output }
    const image: AgentEvent = { ...events[0]!, type: 'message.user', messageId: 'm', text: '图片',
      imageCount: 4, imagePreviews: Array(4).fill('a'.repeat(300_000)) }
    expect(iosStreamEvent(events[0]!)).toBe(events[0])
    expect(iosStreamEvent(image)).toMatchObject({ imageCount: 4, text: '图片' })
    for (const event of [tool, image]) {
      expect(size(iosStreamEvent(event))).toBeLessThan(1024 ** 2)
      expect(size(iosStreamPage(sliceSessionWindow(session, [event], -1, 0)))).toBeLessThan(1024 ** 2)
      expect(size(event)).toBeGreaterThan(1024 ** 2)
    }
  })
})
