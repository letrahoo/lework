import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { parseCodexTranscript } from '../src/storage/host-history/codex-history.ts'
import { SessionMetadataStore } from '../src/storage/session-metadata.ts'

let home: string
beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-guardian-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
  fs.mkdirSync(path.join(home, '.codex', 'sessions'), { recursive: true })
})

afterEach(() => {
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

function rollout(id: string, meta: object, mtime = 1) {
  const file = path.join(home, '.codex', 'sessions', id + '.jsonl')
  const records = [
    { type: 'session_meta', payload: { id, cwd: home, ...meta } },
    { type: 'event_msg', payload: { type: 'task_started' } },
    { type: 'response_item', payload: { type: 'message', role: 'user', content: [{ text: 'Guardian review' }] } },
    { type: 'response_item', payload: { type: 'message', role: 'assistant', content: [{ text: 'reply' }] } },
  ]
  fs.writeFileSync(file, records.map(r => JSON.stringify(r)).join('\n') + '\n')
  fs.utimesSync(file, mtime, mtime)
  return file
}

it('counts only visible Codex sessions toward the recent 20, regardless of title or message text', () => {
  for (let i = 0; i < 21; i++) rollout('chat-' + i, { source: 'vscode', thread_source: 'user' }, 100 + i)
  for (let i = 0; i < 22; i++) rollout('review-' + i, { thread_source: 'guardian_review' }, 200 + i)
  fs.writeFileSync(path.join(home, '.codex', 'session_index.jsonl'),
    JSON.stringify({ id: 'chat-1', thread_name: 'Guardian review' }))
  const inspector = new HostTaskInspector({ homeDir: home })
  const sessions = inspector.discoverHostSessions()
  expect(sessions.map(s => s.id)).toEqual(Array.from({ length: 20 }, (_, i) => 'host:codex:chat-' + (20 - i)))
  expect(sessions.at(-1)?.title).toBe('Guardian review')
  expect(inspector.readHostSessionEvents('host:codex:chat-1')?.events).toMatchObject([
    { type: 'message.user', text: 'Guardian review' },
    { type: 'message.assistant.delta', text: 'reply' },
  ])
})

it.each([
  { thread_source: 'guardian_review' },
  { source: { subagent: { other: 'guardian' } } },
])('does not restore archived reviews or replay their messages for %j', meta => {
  const id = 'host:codex:old'
  const filePath = rollout('old', meta)
  const store = new SessionMetadataStore()
  store.setArchived(id, true, {
    filePath,
    baseMeta: {
      id, engineId: 'codex', cwd: home, title: 'Renamed', source: 'host',
      state: 'idle', createdAt: 1, updatedAt: 2, lastSeq: 0,
    },
  })
  const inspector = new HostTaskInspector({ homeDir: home })
  inspector.setMetaStore(store)
  expect(inspector.discoverHostSessions()).toEqual([])
  expect(inspector.readHostSessionEvents(id)).toBeNull()
  expect(parseCodexTranscript(id, filePath)).toMatchObject({ events: [], workspaces: [], isRunning: false })
  expect(store.get(id)?.archived).toBe(true)
})

it('keeps ordinary subagents and older rollouts without a thread source', () => {
  rollout('agent', { source: { subagent: { other: 'review' } } })
  rollout('legacy', {})
  const inspector = new HostTaskInspector({ homeDir: home })
  expect(inspector.discoverHostSessions().map(s => s.id).sort()).toEqual(['host:codex:agent', 'host:codex:legacy'])
})

it('checks long session headers even when the source falls outside the usual sample', () => {
  const base_instructions = { text: 'x'.repeat(64 * 1024) }
  rollout('hidden', { base_instructions, thread_source: 'guardian_review' })
  rollout('visible', { base_instructions, thread_source: 'user' })
  const inspector = new HostTaskInspector({ homeDir: home })
  expect(inspector.discoverHostSessions().map(s => s.id)).toEqual(['host:codex:visible'])
})
