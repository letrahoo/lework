import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { Methods, type AgentEvent, type SessionMeta } from '@lework/protocol'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'
import { UsageService, type ManagedSessionSnapshot } from '../src/usage/index.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return dir
}

function writeFile(filePath: string, content: string): void {
  fs.mkdirSync(path.dirname(filePath), { recursive: true })
  fs.writeFileSync(filePath, content, 'utf8')
}

function makeSessionMeta(overrides: Partial<SessionMeta> & { id: string; engineId: string }): SessionMeta {
  const now = Date.now()
  return {
    id: overrides.id,
    engineId: overrides.engineId,
    title: overrides.title ?? 'Test Session',
    cwd: overrides.cwd ?? '/tmp/project',
    state: overrides.state ?? 'idle',
    createdAt: overrides.createdAt ?? now,
    updatedAt: overrides.updatedAt ?? now,
    lastSeq: overrides.lastSeq ?? 1,
    ...(overrides.model ? { model: overrides.model } : {}),
  }
}

afterEach(() => {
  while (tempDirs.length > 0) {
    const dir = tempDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('UsageService managed session resolution', () => {
  it('resolves exact token, cache-hit, and context metrics for a managed AGY session via linked nativeId', () => {
    const homeDir = makeTempDir('lework-managed-agy-usage-')
    const nativeId = 'f3dc7ba2-a256-422f-9d25-c4d50977ae76'
    const transcriptPath = path.join(
      homeDir,
      '.gemini',
      'antigravity-cli',
      'brain',
      nativeId,
      '.system_generated',
      'logs',
      'transcript.jsonl',
    )

    writeFile(
      transcriptPath,
      [
        JSON.stringify({
          step_index: 1,
          source: 'MODEL',
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: '2026-12-11T09:18:48Z',
          model: 'gemini-4-neon-xhigh',
          input_tokens: 18_000,
          cache_read_tokens: 0,
          output_tokens: 600,
        }),
        JSON.stringify({
          step_index: 2,
          source: 'MODEL',
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: '2026-12-11T09:19:05Z',
          model: 'gemini-4-neon-xhigh',
          input_tokens: 4_000,
          cache_read_tokens: 16_000,
          output_tokens: 400,
        }),
      ].join('\n') + '\n',
    )

    const managedSnap: ManagedSessionSnapshot = {
      session: makeSessionMeta({
        id: 'sess_e75c078',
        engineId: 'agy',
        model: 'gemini-4-neon-xhigh',
      }),
      nativeId,
      // Mirrors ACP mode where AGY emits turn.done without additive usage events
      events: [
        { seq: 1, sessionId: 'sess_e75c078', ts: 1, type: 'turn.done', turnId: 't1', stopReason: 'end_turn' },
        { seq: 2, sessionId: 'sess_e75c078', ts: 2, type: 'turn.done', turnId: 't2', stopReason: 'end_turn' },
      ],
    }

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      dataDir: homeDir,
      memoTtlMs: 0,
      getSessionSnapshot: id => (id === 'sess_e75c078' ? managedSnap : null),
    })

    const usage = service.getSessionUsage('sess_e75c078')
    expect(Methods['usage.session'].result.parse(usage)).toBeTruthy()
    expect(usage.sessionId).toBe('sess_e75c078')
    expect(usage.engineId).toBe('agy')
    expect(usage.model).toBe('gemini-4-neon-xhigh')
    expect(usage.supported).toBe(true)
    expect(usage.contextWindow).toBe(1_000_000)
    expect(usage.contextTokens).toBe(20_000) // last input (4k) + cacheRead (16k)
    expect(usage.contextPercent).toBe(2)
    // Prompt sum = 22_000 (in) + 16_000 (cacheRead) = 38_000 -> 16_000 / 38_000 = 42.1%
    expect(usage.cacheHitPercent).toBe(42.1)
    expect(usage.totals.requests).toBe(2)
    expect(usage.totals.inputTokens).toBe(22_000)
    expect(usage.totals.cacheReadTokens).toBe(16_000)
    expect(usage.totals.outputTokens).toBe(1_000)
    expect(usage.totals.totalTokens).toBe(39_000)
  })

  it('resolves managed Claude session cache metrics from native JSONL when nativeId is linked', () => {
    const homeDir = makeTempDir('lework-managed-claude-usage-')
    const nativeId = '11111111-2222-3333-4444-555555555555'
    const claudeFile = path.join(homeDir, '.claude', 'projects', 'repo-slug', `${nativeId}.jsonl`)

    writeFile(
      claudeFile,
      JSON.stringify({
        type: 'assistant',
        timestamp: '2026-12-11T09:20:00Z',
        message: {
          id: 'msg_1',
          model: 'claude-sonnet-4-5',
          usage: {
            input_tokens: 2_000,
            cache_read_input_tokens: 18_000,
            cache_creation_input_tokens: 0,
            output_tokens: 500,
          },
        },
      }) + '\n',
    )

    const managedSnap: ManagedSessionSnapshot = {
      session: makeSessionMeta({ id: 'sess_claude_1', engineId: 'claude', model: 'claude-sonnet-4-5' }),
      nativeId,
      events: [{ seq: 1, sessionId: 'sess_claude_1', ts: 1, type: 'usage', inputTokens: 2_000, outputTokens: 500 }],
    }

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      dataDir: homeDir,
      memoTtlMs: 0,
      getSessionSnapshot: id => (id === 'sess_claude_1' ? managedSnap : null),
    })

    const usage = service.getSessionUsage('sess_claude_1')
    expect(usage.supported).toBe(true)
    expect(usage.totals.cacheReadTokens).toBe(18_000)
    expect(usage.cacheHitPercent).toBe(90)
    expect(usage.contextTokens).toBe(20_000)
  })

  it('falls back to turn.done count for requests when neither transcript nor usage events exist', () => {
    const homeDir = makeTempDir('lework-managed-fallback-usage-')
    const events: AgentEvent[] = [
      { seq: 1, sessionId: 'sess_no_usage', ts: 1, type: 'turn.done', turnId: 't1', stopReason: 'end_turn' },
      { seq: 2, sessionId: 'sess_no_usage', ts: 2, type: 'turn.done', turnId: 't2', stopReason: 'end_turn' },
      { seq: 3, sessionId: 'sess_no_usage', ts: 3, type: 'turn.done', turnId: 't3', stopReason: 'end_turn' },
    ]

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      dataDir: homeDir,
      memoTtlMs: 0,
      getSessionSnapshot: id =>
        id === 'sess_no_usage'
          ? {
              session: makeSessionMeta({ id: 'sess_no_usage', engineId: 'agy' }),
              nativeId: 'missing-transcript-id',
              events,
            }
          : null,
    })

    const usage = service.getSessionUsage('sess_no_usage')
    expect(Methods['usage.session'].result.parse(usage)).toBeTruthy()
    expect(usage.supported).toBe(false)
    expect(usage.totals.requests).toBe(3)
    expect(usage.totals.totalTokens).toBe(0)
    expect(usage.totals.estimatedCostUsd).toBeUndefined()
    expect(usage.note).toContain('未上报')
  })

  it('prefers live managed usage events when an older AGY transcript lacks token fields', () => {
    const homeDir = makeTempDir('lework-managed-agy-legacy-')
    const nativeId = 'conv-legacy-no-tokens'
    const transcriptPath = path.join(
      homeDir,
      '.gemini',
      'antigravity-cli',
      'brain',
      nativeId,
      '.system_generated',
      'logs',
      'transcript.jsonl',
    )

    writeFile(
      transcriptPath,
      JSON.stringify({
        step_index: 1,
        source: 'MODEL',
        type: 'PLANNER_RESPONSE',
        status: 'DONE',
        created_at: '2026-12-11T09:18:48Z',
        model: 'gemini-3-pro',
      }) + '\n',
    )

    const managedSnap: ManagedSessionSnapshot = {
      session: makeSessionMeta({ id: 'sess_agy_live', engineId: 'agy', model: 'gemini-3-pro' }),
      nativeId,
      events: [
        { seq: 1, sessionId: 'sess_agy_live', ts: 1, type: 'usage', inputTokens: 12_000, outputTokens: 800 },
        { seq: 2, sessionId: 'sess_agy_live', ts: 2, type: 'turn.done', turnId: 't1', stopReason: 'end_turn' },
      ],
    }

    const service = new UsageService({
      cpaEndpoint: 'http://127.0.0.1:8317',
      homeDir,
      dataDir: homeDir,
      memoTtlMs: 0,
      getSessionSnapshot: id => (id === 'sess_agy_live' ? managedSnap : null),
    })

    const usage = service.getSessionUsage('sess_agy_live')
    expect(usage.supported).toBe(true)
    expect(usage.totals.inputTokens).toBe(12_000)
    expect(usage.totals.outputTokens).toBe(800)
    expect(usage.totals.totalTokens).toBe(12_800)
  })

  it('links managed session nativeId through SessionManager.getSessionNativeId into UsageService', async () => {
    const prevLeworkHome = process.env.LEWORK_HOME
    const homeDir = makeTempDir('lework-sm-usage-')
    const workspace = makeTempDir('lework-sm-ws-')
    process.env.LEWORK_HOME = path.join(homeDir, '.lework')
    const nativeId = 'linked-agy-conv-99'

    try {
      const transcriptPath = path.join(
        homeDir,
        '.gemini',
        'antigravity-cli',
        'brain',
        nativeId,
        '.system_generated',
        'logs',
        'transcript.jsonl',
      )
      writeFile(
        transcriptPath,
        JSON.stringify({
          step_index: 1,
          source: 'MODEL',
          type: 'PLANNER_RESPONSE',
          status: 'DONE',
          created_at: '2026-12-11T10:00:00Z',
          model: 'gemini-4-neon-xhigh',
          input_tokens: 9_000,
          cache_read_tokens: 21_000,
          output_tokens: 750,
        }) + '\n',
      )

      const stubAgy: EngineAdapter = {
        id: 'agy',
        displayName: 'Antigravity',
        kind: 'cli',
        async probe() {
          return {
            installed: true,
            ready: true,
          }
        },
        capabilities() {
          return {
            permissions: true,
            images: false,
            modelSwitch: true,
            modes: true,
            history: true,
            cancel: true,
          }
        },
        async openSession(init: EngineSessionInit): Promise<EngineSession> {
          init.onNativeSessionLinked?.(nativeId)
          return {
            sessionId: init.sessionId,
            cwd: init.cwd,
            async prompt(turnId: string) {
              init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
            },
            async cancel() {},
            async respondPermission() {},
            async close() {},
          }
        },
      }

      const sm = new SessionManager([workspace], [stubAgy], {
        onEvent: () => {},
        onSessionUpdated: () => {},
      })

      const created = await sm.createSession({ engineId: 'agy', cwd: workspace, title: 'Live AGY' })
      expect(sm.getSessionNativeId(created.id)).toBe(nativeId)

      const usageService = new UsageService({
        cpaEndpoint: 'http://127.0.0.1:8317',
        homeDir,
        dataDir: path.join(homeDir, '.lework'),
        memoTtlMs: 0,
        getSessionSnapshot: sid => {
          try {
            const snap = sm.subscribeSnapshot(sid, -1)
            const linked = sm.getSessionNativeId(sid)
            return { session: snap.session, events: snap.events, ...(linked ? { nativeId: linked } : {}) }
          } catch {
            return null
          }
        },
      })

      const usage = usageService.getSessionUsage(created.id)
      expect(usage.supported).toBe(true)
      expect(usage.engineId).toBe('agy')
      expect(usage.contextTokens).toBe(30_000)
      expect(usage.contextWindow).toBe(1_000_000)
      expect(usage.contextPercent).toBe(3)
      expect(usage.cacheHitPercent).toBe(70)
      expect(usage.totals.totalTokens).toBe(30_750)
      await sm.closeAll()
    } finally {
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })
})
