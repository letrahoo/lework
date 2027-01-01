import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AgentEvent as EventSchema, type AgentEvent, type AgentEventBody } from '@lework/protocol'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { ClaudeCompactionEvents, readClaudeContextGauge } from '../src/engines/claude-turn-updates.ts'
import { extractAcpToolOutput } from '../src/engines/acp-helpers.ts'
import { classifyAutomationRunOutcome } from '../src/automation/triage.ts'
import { UsageService, type ManagedSessionSnapshot } from '../src/usage/index.ts'

let home: string
beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-claude-boundaries-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', home)
  vi.stubEnv('CLAUDE_CONFIG_DIR', path.join(home, '.claude'))
})
afterEach(() => { vi.unstubAllEnvs(); fs.rmSync(home, { recursive: true, force: true }) })

describe('Claude v1 wire compatibility', () => {
  it('preserves two real compaction entities, the window gauge and the upstream stop reason', async () => {
    const frames: AgentEventBody[] = []
    const script = fileURLToPath(new URL('./fixtures/claude-turn-wire.mjs', import.meta.url))
    const adapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [script] })
    const session = await adapter.openSession({ sessionId: 's', cwd: home, emit: e => frames.push(e) })
    try { await session.prompt('turn-1', 'fixture') } finally { await session.close() }
    frames.forEach((e, seq) => EventSchema.parse({ ...e, seq, ts: seq, sessionId: 's' }))
    expect(frames.filter(e => e.type === 'tool.call').map(e => e.toolCallId)).toEqual(['compact_first', 'compact_second'])
    expect(frames.filter(e => e.type === 'tool.update').map(e => e.output)).toEqual(['保留第一条结论', '保留第二条结论'])
    expect(frames.filter(e => e.type === 'usage')).toEqual([
      { type: 'usage', contextTokens: 50000, contextWindow: 1000000 },
      { type: 'usage', inputTokens: 17, outputTokens: 3, cacheReadTokens: 5, cacheWriteTokens: 2 },
    ])
    expect(frames.find(e => e.type === 'turn.done')).toMatchObject({ stopReason: 'max_turn_requests' })
  })

  it('does not erase an error on a repeated terminal compaction', () => {
    const state = new ClaudeCompactionEvents()
    const events: AgentEventBody[] = []
    for (const extra of [{ error: '读取摘要失败' }, {}]) {
      state.accept({ compactionId: 'id', status: 'failed', ...extra }, 'compaction_update', 'fallback', e => events.push(e))
    }
    expect(events.filter(e => e.type === 'tool.update').map(e => e.output)).toEqual(['读取摘要失败'])
    expect(readClaudeContextGauge({ used: 0, size: 500 })).toEqual({ contextTokens: 0, contextWindow: 500 })
    for (const bad of [{ used: -1, size: 20 }, { used: 1, size: 0 }, { used: '3', size: 5 }, { used: 1, size: 2 ** 40 }]) {
      expect(readClaudeContextGauge(bad)).toBeUndefined()
    }
  })

  it('counts changed lines, not full file sizes, and omits counts for large changes', () => {
    const diff = (oldText: string | null, newText: string) => extractAcpToolOutput({ content: [{ type: 'diff', path: 'x', oldText, newText }] })
    expect(diff('a\nb', 'a\nb\nc')).toContain('+1 / -0')
    expect(diff('a\nb\nc\nd\ne', 'a\nB\nc\nD\ne')).toContain('+2 / -2')
    expect(diff(null, 'a\r\nb\r\n')).toContain('+2 / -0')
    expect(diff('a\r\nb\r\n', 'a\nb\n')).toContain('+0 / -0')
    expect(diff('a\nb\n', '')).toContain('+0 / -2')
    expect(diff('', 'x'.repeat(300000))).toBe('已更新 x')
  })

  it('keeps context occupancy separate from request counts and uses newer native history after a handoff', () => {
    const sessionId = 's'
    const nativeId = '12345678-1234-4234-8234-123456789abc'
    const now = Date.now()
    const snap: ManagedSessionSnapshot = { session: { id: sessionId, engineId: 'claude', cwd: home, title: 'fixture', state: 'idle', createdAt: now, updatedAt: now, lastSeq: 3, model: 'opus' }, events: [
      { seq: 1, ts: now, sessionId, type: 'usage', inputTokens: 17, outputTokens: 3 },
      { seq: 2, ts: now, sessionId, type: 'usage', contextTokens: 50000, contextWindow: 1000000 },
      { seq: 3, ts: now, sessionId, type: 'turn.done', turnId: 't', stopReason: 'end_turn' },
    ] }
    const svc = new UsageService({ cpaEndpoint: '', homeDir: home, dataDir: home, getSessionSnapshot: () => snap })
    const assertWindow = () => expect(svc.getSessionUsage(sessionId)).toMatchObject({ contextTokens: 50000, contextWindow: 1000000, contextPercent: 5, totals: { requests: 1, totalTokens: 20 } })
    assertWindow()
    // A client without transcript access still gets accurate cache counts from the Claude v1 prompt response.
    const billed = snap.events[0] as Extract<AgentEvent, {type: 'usage'}>
    billed.cacheReadTokens = 5
    billed.cacheWriteTokens = 2
    expect(svc.getSessionUsage(sessionId, { allowHostTranscriptScan: false }).totals).toMatchObject({
      totalTokens: 27, inputTokens: 17, outputTokens: 3, cacheReadTokens: 5, cacheWriteTokens: 2, requests: 1,
    })
    const dir = path.join(home, '.claude', 'projects', 'project')
    fs.mkdirSync(dir, { recursive: true })
    fs.writeFileSync(path.join(dir, `${nativeId}.jsonl`), JSON.stringify({ type: 'assistant', timestamp: new Date(now - 1000).toISOString(), message: { id: 'msg1', model: 'opus', usage: { input_tokens: 17, output_tokens: 3 } } })+'\n')
    snap.nativeId = nativeId
    assertWindow()
    const gauge = snap.events[1] as Extract<AgentEvent, {type: 'usage'}>
    gauge.contextTokens = 0
    expect(svc.getSessionUsage(sessionId)).toMatchObject({ contextTokens: 0, contextWindow: 1000000 })
    gauge.ts = now - 2000 // transcript continued outside the Hub
    expect(svc.getSessionUsage(sessionId)).toMatchObject({ contextTokens: 17 })
  })

  it('never files an unfinished automation as completed or no-action', () => {
    for (const smartTriage of [true, false]) {
      expect(classifyAutomationRunOutcome({ smartTriage, stopReason: 'max_turn_requests', changedFilesCount: 0, assistantText: 'LEWORK_NO_ACTION' })).toMatchObject({ status: 'needs_attention', needsReview: true })
    }
  })
})
