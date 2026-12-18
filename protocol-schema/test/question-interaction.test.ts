import { describe, expect, it } from 'vitest'
import { AgentEvent, Methods } from '../src/index.ts'

describe('ask_question multi-select protocol schema', () => {
  it('accepts permission.requested with interactionKind=question, allowCustomInput, and multiSelect', () => {
    const parsed = AgentEvent.parse({
      seq: 7,
      sessionId: 'host:agy:conv-q1',
      ts: 1_760_000_000_000,
      type: 'permission.requested',
      requestId: 'tty_perm_askq_abc1234567',
      toolCallId: 'tc_q1',
      title: '需要优化哪些入口？',
      options: [
        { id: 'tty_askq_opt:0', name: '1. (Recommended) 顶栏右上角快捷图标', kind: 'allow_once' },
        { id: 'tty_askq_opt:1', name: '2. 抽屉顶部快捷栏', kind: 'allow_once' },
      ],
      interactionKind: 'question',
      allowCustomInput: true,
      multiSelect: true,
    })

    expect(parsed.type).toBe('permission.requested')
    if (parsed.type === 'permission.requested') {
      expect(parsed.interactionKind).toBe('question')
      expect(parsed.allowCustomInput).toBe(true)
      expect(parsed.multiSelect).toBe(true)
    }
  })

  it('remains backward-compatible when multiSelect is omitted', () => {
    const parsed = AgentEvent.parse({
      seq: 8,
      sessionId: 'sess_1',
      ts: 1_760_000_000_100,
      type: 'permission.requested',
      requestId: 'perm_legacy',
      title: 'Run command?',
      options: [{ id: 'allow', name: 'Allow', kind: 'allow_once' }],
    })
    expect(parsed.type).toBe('permission.requested')
    if (parsed.type === 'permission.requested') {
      expect(parsed.multiSelect).toBeUndefined()
    }
  })

  it('accepts approval.respond params with optionIds and optional customInput', () => {
    const parsed = Methods['approval.respond'].params.parse({
      sessionId: 'sess_agy_1',
      requestId: 'elicit_multi_1',
      optionId: 'opt_0_ios',
      optionIds: ['opt_0_ios', 'opt_1_android'],
      customInput: '同时补齐桌面端快捷键',
    })

    expect(parsed.optionIds).toEqual(['opt_0_ios', 'opt_1_android'])
    expect(parsed.customInput).toBe('同时补齐桌面端快捷键')
  })
})
