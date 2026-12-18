import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { AgentEvent, Methods } from '@lework/protocol'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { CodexMessageStream } from '../src/engines/codex-messages.ts'
import { SessionManager } from '../src/session-manager.ts'
import { parseCodexTranscript } from '../src/storage/host-history/codex-history.ts'

let home: string
beforeEach(() => {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-questions-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
})
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  fs.rmSync(home, { recursive: true, force: true })
})

const questions = [{ title: '选择构建', options: ['重新构建', '保留任务'] }]
const text = '选择构建\n- 重新构建\n- 保留任务'
const item = { type: 'agentMessage', id: 'call_1', phase: 'final_answer', delivery: 'async', text, questions }

it('transmits choices even if only metadata arrives on completion, never inferring them from a list', () => {
  const stream = new CodexMessageStream('t')
  const first = stream.accept('item/agentMessage/delta', { itemId: item.id, delta: text })
  const last = stream.accept('item/completed', { item })
  expect(last).toMatchObject({ messageId: first?.messageId, text: '', delivery: 'async', questions })
  expect(AgentEvent.parse({ ...last, seq: 0, ts: 1, sessionId: 's' })).toMatchObject({ questions, delivery: 'async' })
  expect(stream.accept('item/completed', { item })).toBeUndefined()
  for (const overrides of [{ delivery: undefined }, { questions: null }, { questions: [{ title: '' }] }]) {
    const event = new CodexMessageStream('t').accept('item/completed', { item: { ...item, ...overrides } })
    expect(event?.text).toEqual(text)
    expect(event?.questions).toBeUndefined()
  }
  const multi = new CodexMessageStream('t').accept('item/completed', {
    item: { ...item, text: '', questions: [...questions, { title: '备注', options: null }] },
  })
  expect(multi?.questions).toEqual([...questions, { title: '备注' }])
  expect(multi?.text).toEqual(text + '\n\n备注')
})

it('replays a rollout as one question with no duplicate tool row or dangling approval', () => {
  const file = path.join(home, 'rollout.jsonl')
  const call = { type: 'response_item', payload: {
    type: 'function_call', name: 'request_user_input_async', call_id: item.id, arguments: JSON.stringify({ questions }),
  } }
  const completed = { type: 'event_msg', payload: {
    type: 'item_completed', item: { ...item, type: 'AgentMessage', content: [{ type: 'Text', text }] },
  } }
  const result = { type: 'response_item', payload: {
    type: 'function_call_output', call_id: item.id, output: '{"accepted":true}',
  } }
  for (const lines of [[call, completed, result], [completed], [call, result]]) {
    fs.writeFileSync(file, lines.map(line => JSON.stringify(line)).join('\n'))
    const replay = parseCodexTranscript('s', file)
    expect(replay.isRunning).toBe(false)
    expect(replay.events).toEqual([expect.objectContaining({
      type: 'message.assistant.delta', messageId: item.id, text, questions, delivery: 'async',
    })])
  }
})

it('steers only the expected active turn, preserves the queue and rejects duplicate or obsolete replies', async () => {
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  vi.spyOn(proto, 'isAlive').mockReturnValue(true)
  const request = vi.spyOn(proto, 'request').mockImplementation(async method =>
    method === 'turn/start' ? { turn: { id: 'turn' } } : { thread: { id: 'thread' } })
  const events: AgentEvent[] = []
  const adapter = new CodexEngineAdapter({ binary: process.execPath })
  const open = vi.spyOn(adapter, 'openSession')
  const manager = new SessionManager([home], [adapter], { onEvent: e => events.push(e), onSessionUpdated() {} })
  try {
    const { id } = await manager.createSession({ engineId: 'codex', cwd: home, title: '选择' })
    const session = await open.mock.results[0]!.value
    const receive = (method: string, fields: Record<string, unknown>) =>
      (session as { handleInbound(msg: JsonRpcInbound): void }).handleInbound({
        kind: 'notification', method, params: { turnId: 'turn', ...fields },
      })
    const active = await manager.prompt(id, '开始')
    await vi.waitFor(() => expect(session.activeTurnId).toBe('turn'))
    receive('item/completed', { item })
    const question = events.find(e => e.type === 'message.assistant.delta')
    const answerTo = question!.messageId
    const params = Methods['session.prompt'].params.parse({ sessionId: id, text: '保留任务', answerTo })
    expect(params.answerTo).toBe(answerTo)
    await manager.prompt(id, '下一条')
    await expect(manager.prompt(id, params.text, { answerTo: 'stale' })).rejects.toThrow('过期')
    request.mockRejectedValueOnce(new Error('failed'))
    await expect(manager.prompt(id, params.text, { answerTo })).rejects.toThrow('failed')
    expect(events.filter(e => e.type === 'message.user')).toHaveLength(1)
    expect(await manager.prompt(id, params.text, { answerTo })).toEqual(active)
    expect(request).toHaveBeenCalledWith('turn/steer', {
      threadId: 'thread', expectedTurnId: 'turn', input: [{ type: 'text', text: params.text }],
    }, expect.any(Number))
    expect(manager.getSessionMeta(id)?.queuedPrompts).toEqual(['下一条'])
    expect(manager.getSessionMeta(id)?.state).toBe('running')
    expect(events.at(-1)).toMatchObject({ type: 'message.user', text: params.text })
    await expect(manager.prompt(id, params.text, { answerTo })).rejects.toThrow('过期')
    expect(request.mock.calls.map(c => c[0])).not.toContain('turn/interrupt')
    expect(events.some(e => e.type === 'permission.requested')).toBe(false)
    manager.cancelQueuedPrompt(id, { all: true })
    receive('item/completed', { item: { ...item, id: 'call_2' } })
    const next = events.findLast(e => e.type === 'message.assistant.delta')!
    receive('turn/completed', { turn: { id: 'turn' } })
    await vi.waitFor(() => expect(manager.getSessionMeta(id)?.state).toBe('idle'))
    await manager.prompt(id, '改天再做', { answerTo: next.messageId })
    await vi.waitFor(() => expect(request.mock.calls.filter(c => c[0] === 'turn/start')).toHaveLength(2))
    receive('turn/completed', { turn: { id: 'turn' } })
  } finally {
    await manager.closeAll()
  }
})
