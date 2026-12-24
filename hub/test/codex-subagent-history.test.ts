import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { ErrorCode } from '@lework/protocol'
import { StdioJsonRpcProcess } from '../src/engines/acp-jsonrpc.ts'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { SessionMetadataStore } from '../src/storage/session-metadata.ts'
import { HandoffHistory } from '../src/storage/task-handoff.ts'

let home: string
beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-codex-children-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
  fs.mkdirSync(path.join(home, '.codex', 'sessions'), { recursive: true })
})
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

const child = {
  thread_source: 'subagent', parent_thread_id: 'branch', forked_from_id: 'branch',
  multi_agent_version: 'v2', agent_path: '/root/flow_review',
  source: { subagent: { thread_spawn: { parent_thread_id: 'branch', depth: 1 } } },
}
const childId = 'host:codex:child'
const branchId = 'host:codex:branch'
const event = (type: string) => ({ type: 'event_msg', payload: { type } })
const message = (text: string) => ({
  type: 'response_item', payload: { type: 'message', role: 'assistant', content: [{ text }] },
})
function rollout(id: string, meta: object, records: object[] = []) {
  const file = path.join(home, '.codex', 'sessions', id + '.jsonl')
  const header = { type: 'session_meta', payload: { id, cwd: home, ...meta } }
  fs.writeFileSync(file, [header, ...records].map(r => JSON.stringify(r)).join('\n') + '\n')
  return file
}

it('keeps a genuine fork writable and puts its spawned thread in the read-only inspector', () => {
  rollout('branch', { source: 'vscode', forked_from_id: 'original', thread_source: 'user' })
  const file = rollout('child', { ...child, subagent_history_start_ordinal: 3 }, [
    message('inherited'), event('turn_aborted'), event('task_started'), message('review'),
  ])
  const inspector = new HostTaskInspector({ homeDir: home })
  const sessions = inspector.discoverHostSessions()
  expect(sessions.map(s => s.id)).toEqual([branchId])
  expect(inspector.isSubagentSession(branchId)).toBe(false)
  expect(sessions[0]?.subagents).toMatchObject([{
    id: childId, parentId: branchId, title: 'flow_review', state: 'running', depth: 1,
  }])
  expect(inspector.readHostSessionEvents(childId)?.events).toMatchObject([
    { type: 'message.assistant.delta', text: 'review' },
  ])
  fs.appendFileSync(file, JSON.stringify(event('task_complete')) + '\n')
  expect(inspector.readHostSessionEvents(childId)?.session.state).toBe('closed')
  expect(inspector.discoverHostSessions(true)[0]?.subagents?.[0]?.statusText).toBe('已完成')
})

it('excludes spawned threads from the recent 20 and pinned fallback even without a visible parent', () => {
  for (let i = 0; i < 20; i++) fs.utimesSync(rollout('root-' + i, {}), 100 + i, 100 + i)
  for (let i = 0; i < 21; i++) rollout('spawn-' + i, { source: child.source })
  const filePath = rollout('child', {
    base_instructions: { text: 'x'.repeat(64 * 1024) }, thread_source: 'subagent', parent_thread_id: 'missing',
  })
  const store = new SessionMetadataStore()
  store.setArchived(childId, true, {
    filePath,
    baseMeta: {
      id: childId, engineId: 'codex', cwd: home, title: 'Old', source: 'host',
      state: 'idle', createdAt: 1, updatedAt: 2, lastSeq: 0,
    },
  })
  const inspector = new HostTaskInspector({ homeDir: home })
  inspector.setMetaStore(store)
  const sessions = inspector.discoverHostSessions()
  expect(sessions).toHaveLength(20)
  expect(sessions.every(s => s.id.startsWith('host:codex:root-'))).toBe(true)
  expect(inspector.isSubagentSession(childId)).toBe(true)
  expect(store.get(childId)?.archived).toBe(true)
})

it('groups nested agents under the root and prioritizes active work without following cycles', () => {
  rollout('branch', {})
  rollout('child', child, [event('task_complete')])
  rollout('nested', { source: { subagent: { thread_spawn: {
    parent_thread_id: 'child', depth: 2, agent_nickname: 'Reviewer',
  } } } }, [event('task_started')])
  rollout('cycle', { thread_source: 'subagent', parent_thread_id: 'cycle' })
  const inspector = new HostTaskInspector({ homeDir: home })
  expect(inspector.discoverHostSessions()).toMatchObject([{ id: branchId, subagents: [
    { parentId: childId, title: 'Reviewer', depth: 2, state: 'running' },
    { id: childId, state: 'closed' },
  ] }])
})

it('blocks stale sidebar sends and compaction before opening Codex even on a cold start', async () => {
  rollout('child', child)
  const adapter = new CodexEngineAdapter()
  const probe = vi.spyOn(adapter, 'probe').mockResolvedValue({ installed: false, ready: false })
  const manager = new SessionManager([home], [adapter], { onEvent() {}, onSessionUpdated() {} })
  try {
    const expected = { code: ErrorCode.Conflict, message: expect.stringMatching(/子任务.*主会话/) }
    await expect(manager.prompt(childId, 'retry')).rejects.toMatchObject(expected)
    await expect(manager.compactSession(childId)).rejects.toMatchObject(expected)
    await expect(manager.prepareSessionTerminalContext(childId, { releaseIdleHandle: true })).rejects.toMatchObject(expected)
    await expect(manager.forkSessionDetailed({ sessionId: childId, strategy: 'native' })).rejects.toMatchObject(expected)
    expect(probe).not.toHaveBeenCalled()
    expect(manager.subscribeSnapshot(childId, -1).session.id).toBe(childId)
  } finally {
    await manager.closeAll()
  }
})

it('attaches child history to a restored Hub fork that supersedes its native thread', async () => {
  rollout('branch', {})
  rollout('child', child, [event('task_complete')])
  const history = new HandoffHistory()
  history.save({
    aliases: [branchId],
    meta: { id: 'sess_fork', engineId: 'codex', cwd: home, title: 'Fork', source: 'hub',
      state: 'idle', createdAt: 1, updatedAt: 2, lastSeq: 0 },
  }, [])
  history.close()
  const manager = new SessionManager([home], [], { onEvent() {}, onSessionUpdated() {} })
  try {
    expect(manager.listSessions()).toMatchObject([{ id: 'sess_fork', subagents: [{ id: childId }] }])
    expect(manager.subscribeSnapshot('sess_fork', -1).session.subagents?.[0]?.state).toBe('closed')
  } finally {
    await manager.closeAll()
  }
})

it.each(['default', 'autoReview'] as const)('never starts a blank thread after a subagent resume rejection in %s', async mode => {
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  const request = vi.spyOn(proto, 'request').mockImplementation(async method => {
    if (method === 'thread/resume') throw new Error('cannot resume an unloaded multi-agent v2 sub-agent through its parent; resume the parent first, or use thread/read to inspect it')
    return { thread: { id: 'new' } }
  })
  const adapter = new CodexEngineAdapter({ binary: process.execPath })
  await expect(adapter.openSession({
    sessionId: 'test', resumeNativeId: 'child', cwd: home, mode, emit() {},
  })).rejects.toThrow(/子任务.*主会话/)
  expect(request.mock.calls.map(([method]) => method)).toEqual(['initialize', 'thread/resume'])
})
