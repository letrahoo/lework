import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { AgentEvent, EngineCapabilities, SessionMeta } from '@lework/protocol'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'
import {
  buildStructuredFallbackMemory,
  compressSessionMemory,
  extractForkMemorySnapshot,
  FORK_MEMORY_TOOL_CALL_PREFIX,
  suggestForkSessionTitle,
} from '../src/storage/session-memory-fork.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

afterEach(() => {
  while (tmpDirs.length > 0) {
    const dir = tmpDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

function createMockAdapter(opts: {
  id: string
  displayName?: string
  supportsFork?: boolean
  promptsReceived?: Array<{ sessionId: string; text: string }>
  openedInits?: EngineSessionInit[]
}): EngineAdapter {
  let seq = 0
  return {
    id: opts.id,
    displayName: opts.displayName ?? opts.id.toUpperCase(),
    kind: 'cli',
    async probe() {
      return { installed: true, ready: true, authStatus: 'authenticated' }
    },
    capabilities(): EngineCapabilities {
      return {
        permissions: true,
        images: true,
        modelSwitch: true,
        modes: true,
        history: true,
        cancel: true,
        compact: true,
        fork: opts.supportsFork === true,
      }
    },
    async openSession(init): Promise<EngineSession> {
      opts.openedInits?.push(init)
      const nativeId = init.resumeNativeId ?? `${opts.id}_native_${++seq}`
      init.onNativeSessionLinked?.(nativeId)
      return {
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId, text) {
          opts.promptsReceived?.push({ sessionId: init.sessionId, text })
          init.emit({
            type: 'message.assistant.delta',
            messageId: `msg_${turnId}`,
            text: `ACK(${opts.id}): ${text.slice(0, 60)}`,
          })
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        ...(opts.supportsFork
          ? {
              async fork() {
                return { nativeSessionId: `${opts.id}_forked_${++seq}` }
              },
            }
          : {}),
        async cancel() {},
        async respondPermission() {},
        async close() {},
      }
    },
  }
}

describe('session memory compression & fork engine', () => {
  it('extracts deterministic facts, relative touched files, plan progress, errors, and chained prior memory', () => {
    const meta: SessionMeta = {
      id: 'sess_src',
      engineId: 'claude',
      cwd: '/workspace/lework',
      title: '优化上下文分叉',
      state: 'idle',
      createdAt: 1000,
      updatedAt: 2000,
      lastSeq: 6,
    }
    const events: AgentEvent[] = [
      {
        seq: 0,
        sessionId: 'sess_src',
        ts: 1000,
        type: 'tool.call',
        toolCallId: `${FORK_MEMORY_TOOL_CALL_PREFIX}prev123`,
        title: '已继承压缩记忆',
        kind: 'think',
        status: 'completed',
        output: '## 核心目标\n- 前序会话已经敲定了协议字段',
      },
      {
        seq: 1,
        sessionId: 'sess_src',
        ts: 1100,
        type: 'message.user',
        messageId: 'u1',
        text: '<USER_REQUEST>帮我把会话 Fork 的记忆压缩功能做到 Hub 里</USER_REQUEST>',
      },
      {
        seq: 2,
        sessionId: 'sess_src',
        ts: 1200,
        type: 'tool.call',
        toolCallId: 't_edit_1',
        title: 'Edit session-manager.ts',
        kind: 'edit',
        status: 'completed',
        locations: ['/workspace/lework/hub/src/session-manager.ts', '/Users/secret/private/notes.txt'],
      },
      {
        seq: 3,
        sessionId: 'sess_src',
        ts: 1300,
        type: 'plan.updated',
        entries: [
          { content: '扩展 protocol schema', status: 'completed' },
          { content: '补齐单测与 UI', status: 'in_progress' },
        ],
      },
      {
        seq: 4,
        sessionId: 'sess_src',
        ts: 1400,
        type: 'message.assistant.delta',
        messageId: 'a1',
        text: '已经完成协议扩展，接下来将实现 Hub 压缩与前端弹窗。',
      },
      {
        seq: 5,
        sessionId: 'sess_src',
        ts: 1500,
        type: 'error',
        message: 'Vitest timeout on socket test',
      },
    ]

    const snap = extractForkMemorySnapshot(meta, events)
    expect(snap.sourceMessageCount).toBe(2)
    expect(snap.priorInheritedMemory).toContain('前序会话已经敲定了协议字段')
    expect(snap.editedFiles).toContain('hub/src/session-manager.ts')
    // Never leak absolute paths outside the workspace cwd
    expect(snap.touchedFiles.every(f => !f.startsWith('/Users/secret'))).toBe(true)
    expect(snap.planEntries).toHaveLength(2)
    expect(snap.errors).toEqual(['Vitest timeout on socket test'])

    const fallback = buildStructuredFallbackMemory(snap, { focus: '优先补齐单测' })
    expect(fallback).toContain('## 核心目标与背景')
    expect(fallback).toContain('hub/src/session-manager.ts')
    expect(fallback).toContain('- [x] 扩展 protocol schema')
    expect(fallback).toContain('- [~] 补齐单测与 UI')
    expect(fallback).toContain('Vitest timeout on socket test')
    expect(fallback).toContain('优先补齐单测')
  })

  it('compresses memory via HTTP LLM candidate and strips markdown fences, falling back cleanly on error', async () => {
    const meta: SessionMeta = {
      id: 'sess_llm',
      engineId: 'codex',
      cwd: '/tmp/repo',
      title: 'Fix sync bug',
      state: 'idle',
      createdAt: 1,
      updatedAt: 2,
      lastSeq: 1,
    }
    const events: AgentEvent[] = [
      { seq: 0, sessionId: 'sess_llm', ts: 1, type: 'message.user', messageId: 'u1', text: 'Investigate sync timeout' },
      {
        seq: 1,
        sessionId: 'sess_llm',
        ts: 2,
        type: 'message.assistant.delta',
        messageId: 'a1',
        text: 'Root cause is stale heartbeat interval in transport.ts.',
      },
    ]
    const snap = extractForkMemorySnapshot(meta, events)

    const okFetch = (async () =>
      ({
        ok: true,
        json: async () => ({
          content: [{ type: 'text', text: '```markdown\n## Core Goal\n- Fix sync timeout in transport.ts\n```' }],
        }),
      }) as Response) as typeof fetch

    const llmRes = await compressSessionMemory(snap, {
      focus: 'Focus on heartbeat fix',
      candidate: {
        kind: 'http',
        providerId: 'test_anth',
        providerName: 'Test Anthropic',
        baseUrl: 'https://api.example.com',
        apiKey: 'sk-test',
        wireApis: ['anthropic-messages'],
        modelId: 'claude-haiku-4-5',
      },
      fetchImpl: okFetch,
    })
    expect(llmRes.source).toBe('llm')
    expect(llmRes.modelLabel).toBe('claude-haiku-4-5')
    expect(llmRes.memory).toBe('## Core Goal\n- Fix sync timeout in transport.ts')

    const failFetch = (async () => ({ ok: false, status: 503 }) as Response) as typeof fetch
    const fallbackRes = await compressSessionMemory(snap, {
      candidate: {
        kind: 'http',
        providerId: 'test_anth',
        providerName: 'Test Anthropic',
        baseUrl: 'https://api.example.com',
        apiKey: 'sk-test',
        wireApis: ['anthropic-messages'],
        modelId: 'claude-haiku-4-5',
      },
      fetchImpl: failFetch,
    })
    expect(fallbackRes.source).toBe('structured')
    expect(fallbackRes.memory).toContain('Investigate sync timeout')

    // Tiny session skips LLM roundtrip completely when minCharsForLlm is set (0 extra tokens spent)
    let tinyFetchCalled = 0
    const spyFetch = (async () => {
      tinyFetchCalled++
      return { ok: true, json: async () => ({ content: [{ type: 'text', text: 'should not be called' }] }) } as Response
    }) as typeof fetch
    const tinyRes = await compressSessionMemory(snap, {
      focus: 'Fix timeout',
      minCharsForLlm: 800,
      candidate: {
        kind: 'http',
        providerId: 'test_anth',
        providerName: 'Test Anthropic',
        baseUrl: 'https://api.example.com',
        apiKey: 'sk-test',
        wireApis: ['anthropic-messages'],
        modelId: 'claude-haiku-4-5',
      },
      fetchImpl: spyFetch,
    })
    expect(tinyFetchCalled).toBe(0)
    expect(tinyRes.source).toBe('structured')
    expect(tinyRes.memory).toContain('Investigate sync timeout')
  })

  it('normalizes repeated fork title suffixes cleanly', () => {
    expect(suggestForkSessionTitle('排查断连（分支）', 'memory')).toBe('排查断连（续）')
    expect(suggestForkSessionTitle('排查断连（续）', 'native')).toBe('排查断连（分支）')
    expect(suggestForkSessionTitle('排查断连', 'memory', '聚焦 iOS WebSocket 重连')).toBe('聚焦 iOS WebSocket 重连')
  })

  it('orchestrates memory fork across engines, injects memory once, persists across Hub restart, and supports chained forks', async () => {
    const repoDir = makeTmpDir('lework-mf-repo-')
    const dataDir = makeTmpDir('lework-mf-home-')
    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = dataDir

    const promptsReceived: Array<{ sessionId: string; text: string }> = []
    const openedInits: EngineSessionInit[] = []
    const dshAdapter = createMockAdapter({
      id: 'dsh',
      displayName: 'DeepSeek Shell',
      supportsFork: false,
      promptsReceived,
      openedInits,
    })
    const codexAdapter = createMockAdapter({
      id: 'codex',
      displayName: 'Codex',
      supportsFork: true,
      promptsReceived,
      openedInits,
    })

    const sm1 = new SessionManager([repoDir], [dshAdapter, codexAdapter], {
      onEvent: () => {},
      onSessionUpdated: () => {},
    })

    try {
      // 1. Run a conversation on an engine that does NOT support native fork (dsh)
      const parent = await sm1.createSession({
        engineId: 'dsh',
        cwd: repoDir,
        title: '重构鉴权中间件',
      })
      await sm1.prompt(parent.id, '请分析现有鉴权逻辑并列出重构要点')
      await new Promise(r => setTimeout(r, 30))

      // 2. Preview compressed memory
      const preview = await sm1.previewForkSession(parent.id, { focus: '优先完成 Token 刷新机制' })
      expect(preview.sessionId).toBe(parent.id)
      expect(preview.nativeForkSupported).toBe(false)
      expect(preview.sourceMessageCount).toBeGreaterThanOrEqual(2)
      expect(preview.memory).toContain('重构要点')
      expect(preview.memory).toContain('优先完成 Token 刷新机制')

      // 3. Cross-engine memory fork (dsh -> codex) with user-edited memory
      const editedMemory = '## 核心目标\n- 使用 Codex 完成 Token 刷新机制改造\n\n## 关键决策\n- 保持向后兼容'
      const forked = await sm1.forkSessionDetailed({
        sessionId: parent.id,
        strategy: 'memory',
        engineId: 'codex',
        title: 'Token 刷新改造（续）',
        memory: editedMemory,
        focus: 'Token 刷新机制',
      })

      expect(forked.strategy).toBe('memory')
      expect(forked.session.id).not.toBe(parent.id)
      expect(forked.session.engineId).toBe('codex')
      expect(forked.session.title).toBe('Token 刷新改造（续）')
      expect(forked.session.forkedFrom?.parentSessionId).toBe(parent.id)
      expect(forked.session.forkedFrom?.parentEngineId).toBe('dsh')
      expect(forked.session.forkedFrom?.strategy).toBe('memory')
      // Brand new clean engine context (no resumeNativeId!)
      const codexInit = openedInits.find(i => i.sessionId === forked.session.id)
      expect(codexInit?.resumeNativeId).toBeUndefined()

      // Seeded fork_memory timeline card exists immediately
      const snapBeforeTurn = sm1.subscribeSnapshot(forked.session.id, -1)
      expect(snapBeforeTurn.events).toHaveLength(1)
      expect(snapBeforeTurn.events[0]?.type).toBe('tool.call')
      if (snapBeforeTurn.events[0]?.type === 'tool.call') {
        expect(snapBeforeTurn.events[0].toolCallId.startsWith(FORK_MEMORY_TOOL_CALL_PREFIX)).toBe(true)
        expect(snapBeforeTurn.events[0].output).toBe(editedMemory)
      }

      // 4. Simulate Hub restart BEFORE Turn 1 is sent — verify persistence & memory injection survive!
      await sm1.closeAll()

      const sm2 = new SessionManager([repoDir], [dshAdapter, codexAdapter], {
        onEvent: () => {},
        onSessionUpdated: () => {},
      })
      try {
        const listedAfterRestart = sm2.listSessions()
        const restored = listedAfterRestart.find(s => s.id === forked.session.id)
        expect(restored).toBeDefined()
        expect(restored?.forkedFrom?.parentSessionId).toBe(parent.id)

        // First turn after restart MUST inject the compressed memory!
        await sm2.prompt(forked.session.id, '请直接开始写 RefreshTokenStore')
        await new Promise(r => setTimeout(r, 30))

        const turn1 = promptsReceived.filter(p => p.sessionId === forked.session.id)
        expect(turn1).toHaveLength(1)
        expect(turn1[0]!.text).toContain('<inherited_session_memory')
        expect(turn1[0]!.text).toContain('使用 Codex 完成 Token 刷新机制改造')
        expect(turn1[0]!.text).toContain('请直接开始写 RefreshTokenStore')

        // Second turn MUST NOT re-inject the compressed memory!
        await sm2.prompt(forked.session.id, '再补一下单元测试')
        await new Promise(r => setTimeout(r, 30))

        const allForkTurns = promptsReceived.filter(p => p.sessionId === forked.session.id)
        expect(allForkTurns).toHaveLength(2)
        expect(allForkTurns[1]!.text).toBe('再补一下单元测试')
        expect(allForkTurns[1]!.text).not.toContain('<inherited_session_memory')

        // 5. Chained fork (Fork B -> Fork C) transitively preserves prior memory!
        const chainedPreview = await sm2.previewForkSession(forked.session.id)
        expect(chainedPreview.memory).toContain('Token 刷新机制改造')
      } finally {
        await sm2.closeAll()
      }
    } finally {
      await sm1.closeAll().catch(() => undefined)
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })

  it('supports immediate initialPrompt execution on memory fork', async () => {
    const repoDir = makeTmpDir('lework-mf-initprompt-repo-')
    const dataDir = makeTmpDir('lework-mf-initprompt-home-')
    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = dataDir

    const promptsReceived: Array<{ sessionId: string; text: string }> = []
    const claudeAdapter = createMockAdapter({
      id: 'claude',
      displayName: 'Claude',
      supportsFork: false,
      promptsReceived,
    })

    const sm = new SessionManager([repoDir], [claudeAdapter], {
      onEvent: () => {},
      onSessionUpdated: () => {},
    })

    try {
      const parent = await sm.createSession({ engineId: 'claude', cwd: repoDir, title: '需求讨论' })
      await sm.prompt(parent.id, '我们要做定时归档')
      await new Promise(r => setTimeout(r, 30))

      const forked = await sm.forkSessionDetailed({
        sessionId: parent.id,
        strategy: 'memory',
        memory: '## 核心目标\n- 实现定时归档脚本',
        initialPrompt: '请按上述方案生成归档脚本',
      })
      await new Promise(r => setTimeout(r, 30))

      const childPrompts = promptsReceived.filter(p => p.sessionId === forked.session.id)
      expect(childPrompts).toHaveLength(1)
      expect(childPrompts[0]!.text).toContain('实现定时归档脚本')
      expect(childPrompts[0]!.text).toContain('请按上述方案生成归档脚本')
    } finally {
      await sm.closeAll()
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })
})
