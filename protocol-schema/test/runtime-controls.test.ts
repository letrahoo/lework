import { describe, expect, it } from 'vitest'
import {
  AgentEvent,
  EngineCapabilities,
  Methods,
  ReasoningEffort,
} from '../src/index.ts'

describe('Cross-engine runtime controls & extended capabilities schema', () => {
  it('supports off and minimal reasoning efforts in picker order', () => {
    expect(ReasoningEffort.options).toEqual([
      'off',
      'minimal',
      'low',
      'medium',
      'high',
      'xhigh',
      'max',
      'ultra',
      'persistent',
    ])
    expect(ReasoningEffort.parse('off')).toBe('off')
    expect(ReasoningEffort.parse('minimal')).toBe('minimal')
  })

  it('validates optional compact/fork/steer flags on EngineCapabilities', () => {
    const legacy = EngineCapabilities.parse({
      permissions: true,
      images: true,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
    })
    expect(legacy.compact).toBeUndefined()
    expect(legacy.fork).toBeUndefined()
    expect(legacy.steer).toBeUndefined()

    const extended = EngineCapabilities.parse({
      permissions: true,
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
      fork: true,
      steer: true,
    })
    expect(extended.compact).toBe(true)
    expect(extended.fork).toBe(true)
    expect(extended.steer).toBe(true)
  })

  it('validates extended usage event fields and session runtime control RPCs', () => {
    const usage = AgentEvent.parse({
      seq: 1,
      sessionId: 'sess_1',
      ts: 1_700_000_000_000,
      type: 'usage',
      inputTokens: 1200,
      outputTokens: 340,
      cacheReadTokens: 800,
      cacheWriteTokens: 100,
      contextWindow: 200_000,
      costUsd: 0.0125,
    })
    expect(usage.type).toBe('usage')

    expect(
      Methods['session.compact'].params.parse({ sessionId: 'sess_1', instructions: '保留错误日志' }),
    ).toEqual({ sessionId: 'sess_1', instructions: '保留错误日志' })
    expect(Methods['session.compact'].result.parse({ ok: true })).toEqual({ ok: true })

    expect(
      Methods['session.fork'].params.parse({ sessionId: 'sess_1', title: '实验分支' }),
    ).toEqual({ sessionId: 'sess_1', title: '实验分支' })

    expect(
      Methods['session.setMode'].params.parse({ sessionId: 'sess_1', mode: 'plan' }),
    ).toEqual({ sessionId: 'sess_1', mode: 'plan' })

    expect(
      Methods['session.setEffort'].params.parse({ sessionId: 'sess_1', reasoningEffort: 'off' }),
    ).toEqual({ sessionId: 'sess_1', reasoningEffort: 'off' })
  })
})
