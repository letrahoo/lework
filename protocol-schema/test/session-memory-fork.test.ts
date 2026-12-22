import { describe, expect, it } from 'vitest'
import {
  Methods,
  SESSION_MEMORY_FORK_CAPABILITY,
  SessionForkOrigin,
  SessionMeta,
} from '../src/index.ts'

describe('session memory fork protocol contract', () => {
  it('exports the session memory fork Hub capability flag', () => {
    expect(SESSION_MEMORY_FORK_CAPABILITY).toBe('feature.session-memory-fork.v1')
  })

  it('validates session.forkPreview params and result', () => {
    const params = Methods['session.forkPreview'].params.parse({
      sessionId: 'sess_abc',
      focus: '聚焦 iOS WebSocket 重连修复',
    })
    expect(params).toEqual({
      sessionId: 'sess_abc',
      focus: '聚焦 iOS WebSocket 重连修复',
    })

    const result = Methods['session.forkPreview'].result.parse({
      sessionId: 'sess_abc',
      sourceTitle: '排查 iOS 断连',
      sourceEngineId: 'claude',
      suggestedTitle: 'iOS WebSocket 重连修复',
      memory: '## 核心目标与约束\n- 修复长会话切后台重连',
      source: 'llm',
      modelLabel: 'claude-haiku-4-5',
      sourceMessageCount: 24,
      sourceCharCount: 18_400,
      compressedCharCount: 420,
      touchedFiles: ['hub/src/server.ts', 'app/shared/src/commonMain/kotlin/dev/lework/store/ConsoleStore.kt'],
      nativeForkSupported: true,
    })
    expect(result.source).toBe('llm')
    expect(result.nativeForkSupported).toBe(true)
    expect(result.touchedFiles).toHaveLength(2)
  })

  it('validates both legacy and memory-compressed session.fork payloads and SessionMeta.forkedFrom', () => {
    // Legacy callers only pass sessionId and optional title
    const legacyParams = Methods['session.fork'].params.parse({
      sessionId: 'sess_legacy',
      title: '旧版分支',
    })
    expect(legacyParams.strategy).toBeUndefined()

    // New memory fork callers pass strategy, edited memory, cross-engine target, and optional initialPrompt
    const memoryParams = Methods['session.fork'].params.parse({
      sessionId: 'sess_source',
      title: '继续重构（续）',
      strategy: 'memory',
      memory: '## 核心目标\n- 完成接口迁移',
      focus: '只保留接口迁移相关上下文',
      engineId: 'codex',
      modelId: 'gpt-5.4',
      reasoningEffort: 'high',
      mode: 'auto',
      initialPrompt: '请按上述记忆继续完成接口迁移并补单测',
    })
    expect(memoryParams.strategy).toBe('memory')
    expect(memoryParams.engineId).toBe('codex')

    const origin = SessionForkOrigin.parse({
      parentSessionId: 'sess_source',
      parentTitle: '原会话',
      parentEngineId: 'claude',
      strategy: 'memory',
      focus: '接口迁移',
      compressedAt: 1700000000000,
    })
    const meta = SessionMeta.parse({
      id: 'sess_fork_1',
      engineId: 'codex',
      cwd: '/tmp/repo',
      title: '继续重构（续）',
      state: 'idle',
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
      lastSeq: 0,
      forkedFrom: origin,
    })
    const res = Methods['session.fork'].result.parse({
      session: meta,
      memory: '## 核心目标\n- 完成接口迁移',
      strategy: 'memory',
    })
    expect(res.session.forkedFrom?.parentSessionId).toBe('sess_source')
    expect(res.session.forkedFrom?.strategy).toBe('memory')
    expect(res.strategy).toBe('memory')
  })
})
