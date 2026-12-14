import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import type { AgentEventBody } from '@lework/protocol'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { CodexMessageStream } from '../src/engines/codex-messages.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'
import { parseCodexTranscript } from '../src/storage/host-history/codex-history.ts'

let home: string | undefined
function isolatedHome() {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-codex-messages-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
  return home
}

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  if (home) fs.rmSync(home, { recursive: true, force: true })
  home = undefined
})

const messages = [
  ...Array.from({ length: 10 }, (_, i) => ({ id: 'progress-' + i, phase: 'commentary', text: '正在检查第 ' + i + ' 项' })),
  { id: 'final', phase: 'final_answer', text: '## 已完成\n\n**检查通过**\n\n- 结论保留' },
]

function collect(events: AgentEventBody[]) {
  const items = new Map<string, { text: string, phase?: string }>()
  for (const e of events) {
    if (e.type !== 'message.assistant.delta') continue
    const prev = items.get(e.messageId)
    items.set(e.messageId, { text: (prev?.text ?? '') + e.text, phase: e.phase ?? prev?.phase })
  }
  return [...items.values()]
}

it('keeps ten streamed progress items separate from the final Markdown on live delivery and replay', async () => {
  const cwd = isolatedHome()
  const events: AgentEventBody[] = []
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  vi.spyOn(proto, 'isAlive').mockReturnValue(true)
  vi.spyOn(proto, 'request').mockImplementation(async method => method === 'turn/start'
    ? { turn: { id: 'turn' } } : { thread: { id: 'thread' } })
  const session = await new CodexEngineAdapter({ binary: process.execPath }).openSession({
    sessionId: 'test', cwd, emit: event => events.push(event),
  })
  const receive = (method: string, params: Record<string, unknown>) =>
    (session as unknown as { handleInbound(msg: JsonRpcInbound): void }).handleInbound({
      kind: 'notification', method, params: { turnId: 'turn', ...params },
    })
  const done = session.prompt('local', 'test')
  await vi.waitFor(() => expect((session as unknown as { activeTurnId: string }).activeTurnId).toBe('turn'))
  receive('item/agentMessage/delta', { turnId: 'old', itemId: 'old', delta: 'stale' })
  for (const msg of messages) {
    const item = { type: 'agentMessage', ...msg }
    receive('item/started', { item: { ...item, text: '' } })
    receive('item/agentMessage/delta', { itemId: msg.id, delta: msg.text.slice(0, 3) })
    receive('item/agentMessage/delta', { itemId: msg.id, delta: msg.text.slice(3) })
    receive('item/completed', { item })
    receive('item/completed', { item })
  }
  receive('turn/completed', { turn: { id: 'turn' } })
  await done
  receive('item/agentMessage/delta', { itemId: 'final', delta: 'late' })
  await session.close()
  expect(collect(events)).toEqual(messages.map(({ text, phase }) => ({ text, phase })))
  expect(events.filter(e => e.type === 'message.assistant.delta')).toHaveLength(22)

  const file = path.join(cwd, 'session.jsonl')
  fs.writeFileSync(file, messages.map(({ text, phase }) => JSON.stringify({
    type: 'response_item', payload: { type: 'message', role: 'assistant', phase, content: [{ type: 'output_text', text }] },
  })).join('\n'))
  expect(collect(parseCodexTranscript('test', file).events)).toEqual(collect(events))
})

it('preserves Markdown and separates reused provider IDs in older transcripts without phases', () => {
  const file = path.join(isolatedHome(), 'history.jsonl')
  const texts = ['    code block\n', 'second reply']
  fs.writeFileSync(file, texts.map(text => JSON.stringify({
    type: 'response_item', payload: { type: 'message', role: 'assistant', id: 'msg_0', content: [{ text }] },
  })).join('\n'))
  expect(collect(parseCodexTranscript('test', file).events)).toEqual(texts.map(text => ({ text, phase: undefined })))
})

it('recovers snapshot-only replies, missing tails and late phases without duplicating text', () => {
  const s = new CodexMessageStream('turn')
  const complete = (id: string, text: string, phase: string) =>
    s.accept('item/completed', { item: { id, type: 'agentMessage', text, phase } })
  expect(complete('one', 'only', 'partial_answer')).toMatchObject({ text: 'only', phase: 'partial_answer' })
  expect(complete('one', 'only', 'partial_answer')).toBeUndefined()
  const first = s.accept('item/agentMessage/delta', { itemId: 'two', delta: 'beg' })
  expect(complete('two', 'begin', 'final_answer')).toMatchObject({ messageId: first?.messageId, text: 'in' })
  s.accept('item/agentMessage/delta', { itemId: 'three', delta: 'done' })
  expect(complete('three', 'done', 'commentary')).toMatchObject({ text: '', phase: 'commentary' })
  expect(complete('four', 'unclassified', 'unknown')).not.toHaveProperty('phase')
})

it('isolates interleaved items and reused IDs across turns, keeping legacy fragments together', () => {
  const s = new CodexMessageStream('a')
  const delta = (itemId?: string) => s.accept('item/agentMessage/delta', { itemId, delta: 'x' })
  const one = delta('one')
  expect(delta('two')?.messageId).not.toBe(one?.messageId)
  expect(delta('one')).toEqual(one)
  expect(new CodexMessageStream('b').accept('item/agentMessage/delta', { itemId: 'one', delta: 'x' })).not.toEqual(one)
  const legacy = new CodexMessageStream('legacy')
  const a = legacy.accept('item/agentMessage/delta', { delta: 'a' })
  expect(legacy.accept('item/agentMessage/delta', { delta: 'b' })).toMatchObject({ messageId: a?.messageId })
  const item = { type: 'agentMessage', id: 'late-id', text: 'ab', phase: 'commentary' }
  expect(legacy.accept('item/completed', { item })).toMatchObject({
    messageId: a?.messageId, text: '', phase: 'commentary',
  })
  expect(legacy.accept('item/completed', { item })).toBeUndefined()
  expect(legacy.accept('item/completed', { item: { type: 'commandExecution' } })).toBeUndefined()
})
