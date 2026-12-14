import { expect, it } from 'vitest'
import { AgentEvent } from '../src/index.ts'

const event = {
  type: 'message.assistant.delta', messageId: 'answer', text: 'result', sessionId: 'test', seq: 1, ts: 2,
}

it('preserves old deltas and accepts explicit message phases without guessing them', () => {
  expect(AgentEvent.parse(event)).toEqual(event)
  for (const phase of ['commentary', 'partial_answer', 'final_answer']) {
    expect(AgentEvent.parse({ ...event, phase })).toEqual({ ...event, phase })
  }
  expect(AgentEvent.safeParse({ ...event, phase: 'other' }).success).toBe(false)
})
