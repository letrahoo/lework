import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, expect, it, vi } from 'vitest'
import type { AgentEventBody, SessionMode } from '@lework/protocol'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

let home: string | undefined
afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  if (home) fs.rmSync(home, { recursive: true, force: true })
})

async function open(mode: SessionMode, resume = false) {
  home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-codex-mode-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('CODEX_HOME', path.join(home, '.codex'))
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  const events: AgentEventBody[] = []
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  vi.spyOn(proto, 'isAlive').mockReturnValue(true)
  const respond = vi.spyOn(proto, 'respond').mockImplementation(() => {})
  let turn = 0
  const request = vi.spyOn(proto, 'request').mockImplementation(async method => {
    if (method === 'turn/start') return { turn: { id: String(++turn) } }
    return { thread: { id: 'thread' }, model: 'thread-model', reasoningEffort: 'high' }
  })
  const session = await new CodexEngineAdapter({ binary: process.execPath }).openSession({
    sessionId: 'test', cwd: home, mode, resumeNativeId: resume ? 'thread' : undefined,
    emit: ev => events.push(ev),
  })
  const receive = (session as unknown as { handleInbound(msg: JsonRpcInbound): void }).handleInbound.bind(session)
  const complete = (id = String(turn)) => receive({
    kind: 'notification', method: 'turn/completed', params: { turn: { id } },
  })
  const start = async () => {
    const previous = turn
    const done = session.prompt('local-' + previous, 'test')
    await vi.waitFor(() => expect(turn).toBe(previous + 1), { interval: 1 })
    return { done }
  }
  const prompts = () => events.filter(e => e.type === 'permission.requested')
  return { session, events, receive, request, respond, start, complete, prompts }
}

const policies = [
  ['default', 'read-only', 'readOnly', 'on-request'],
  ['auto', 'workspace-write', 'workspaceWrite', 'on-request'],
  ['acceptEdits', 'workspace-write', 'workspaceWrite', 'untrusted'],
  ['plan', 'read-only', 'readOnly', 'never'],
  ['bypassPermissions', 'workspace-write', 'workspaceWrite', 'never'],
] as const

it.each(policies)('advertises and applies %s on resume and turn start', async (mode, sandbox, type, approvalPolicy) => {
  const { start, complete, request, session } = await open(mode, true)
  const { supportedModes } = new HostTaskInspector({ homeDir: home }).getEngineHostDefaults('codex')
  expect(supportedModes).toContain(mode)
  expect(request).toHaveBeenLastCalledWith('thread/resume', expect.objectContaining({ sandbox, approvalPolicy }), 20_000)
  const { done } = await start()
  expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
    approvalPolicy, sandboxPolicy: { type },
    collaborationMode: {
      mode: mode === 'plan' ? 'plan' : 'default',
      settings: { model: 'thread-model', reasoning_effort: 'high', developer_instructions: null },
    },
  }), 60_000)
  complete()
  await done
  await session.close()
})

it('keeps the running policy until interrupted, then clears stale approvals without granting them', async () => {
  const { session, start, complete, prompts, request, respond, receive, events } = await open('default')
  const first = await start()
  const command = 'item/commandExecution/requestApproval'
  receive({ kind: 'request', id: 1, method: command, params: { command: 'first' } })
  await session.setMode!('bypassPermissions')
  receive({ kind: 'request', id: 2, method: 'item/fileChange/requestApproval', params: {} })
  expect(prompts()).toHaveLength(2)
  expect(respond).not.toHaveBeenCalled()
  await session.cancel()
  await first.done
  expect(request).toHaveBeenLastCalledWith('turn/interrupt', { threadId: 'thread', turnId: '1' }, 5_000)
  expect(events.filter(e => e.type === 'permission.resolved')).toHaveLength(2)
  await expect(session.respondPermission(prompts()[0]!.requestId, 'allow')).rejects.toThrow()
  const second = await start()
  expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
    approvalPolicy: 'never', sandboxPolicy: { type: 'workspaceWrite' },
  }), 60_000)
  complete('1')
  receive({ kind: 'request', id: 3, method: command, params: {} })
  expect(respond).toHaveBeenLastCalledWith(3, { decision: 'decline' })
  receive({ kind: 'request', id: 4, method: 'item/permissions/requestApproval', params: {} })
  expect(respond).toHaveBeenLastCalledWith(4, { permissions: {}, scope: 'turn' })
  expect(prompts()).toHaveLength(2)
  complete()
  await second.done
  await session.close()
})

it('forwards Plan questions separately and resets native Plan with the current model and effort', async () => {
  const { session, start, complete, prompts, request, respond, receive } = await open('plan')
  const plan = await start()
  receive({ kind: 'request', id: 5, method: 'item/tool/requestUserInput', params: { questions: [
    { id: 'a', question: 'Which?', options: [{ label: 'A', description: 'first' }] },
    { id: 'b', question: 'Why?' },
  ] } })
  const [first, second] = prompts()
  expect(first?.interactionKind).toBe('question')
  await session.respondPermission(first!.requestId, '0')
  expect(respond).not.toHaveBeenCalled()
  await session.respondPermission(second!.requestId, '__custom__', 'custom')
  expect(respond).toHaveBeenCalledWith(5, { answers: { a: { answers: ['A'] }, b: { answers: ['custom'] } } })
  complete()
  await plan.done
  await session.setMode!('auto')
  await session.setModel!('selected-model')
  await session.setEffort!('medium')
  const next = await start()
  expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
    collaborationMode: { mode: 'default', settings: {
      model: 'selected-model', reasoning_effort: 'medium', developer_instructions: null,
    } },
  }), 60_000)
  complete()
  await next.done
  await session.close()
})
