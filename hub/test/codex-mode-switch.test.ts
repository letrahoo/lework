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

async function open(
  mode: SessionMode,
  resume = false,
  reviewer: string | null = mode === 'autoReview' ? 'auto_review' : 'user',
  fullAccessGranted = mode === 'fullAccess',
) {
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
    return {
      thread: { id: 'thread' }, model: 'thread-model', reasoningEffort: 'high', approvalsReviewer: reviewer,
      ...(fullAccessGranted && { sandbox: { type: 'dangerFullAccess' }, approvalPolicy: 'never' }),
    }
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

it('keeps the next turn running through late completions, stale failures and retryable errors', async () => {
  const { session, start, complete, receive, request, events } = await open('auto')
  const first = await start()
  await session.cancel()
  await first.done
  const second = await start()
  await session.cancel()
  await second.done

  let reply!: (value: unknown) => void
  request.mockImplementationOnce(() => new Promise(resolve => { reply = resolve }))
  const third = session.prompt('third', 'continue')
  await vi.waitFor(() => expect(reply).toBeTypeOf('function'), { interval: 1 })
  // Both interrupts have returned. The oldest completion races the new turn/start response.
  complete('1')
  reply({ turn: { id: '3' } })
  await new Promise(resolve => setImmediate(resolve))
  expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'running' })
  const failures = [
    { method: 'turn/failed', params: { turn: { id: '2' }, error: 'interrupted' } },
    { method: 'error', params: { turnId: '1', error: 'stale failure' } },
    { method: 'error', params: { turnId: '3', willRetry: true, error: 'retrying' } },
  ]
  for (const failure of failures) receive({ kind: 'notification', ...failure })
  await new Promise(resolve => setImmediate(resolve))
  expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'running' })
  complete('3')
  await third
  expect(events.filter(e => e.type === 'turn.done').map(e => e.stopReason))
    .toEqual(['cancelled', 'cancelled', 'end_turn'])
  await session.close()
})

it('accepts a fast completion before turn/start returns and still reports a real failure', async () => {
  const { session, start, complete, receive, request, events } = await open('auto')
  request.mockImplementationOnce(async () => {
    await Promise.resolve()
    complete('fast')
    return { turn: { id: 'fast' } }
  })
  await session.prompt('fast', 'test')
  const next = await start()
  receive({ kind: 'notification', method: 'error', params: { turnId: '1', willRetry: false, error: 'failed' } })
  await next.done
  expect(events.filter(e => e.type === 'turn.done').map(e => e.stopReason)).toEqual(['end_turn', 'error'])
  expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'idle' })
  await session.close()
})

const policies = [
  ['default', 'read-only', 'readOnly', 'on-request'],
  ['auto', 'workspace-write', 'workspaceWrite', 'on-request'],
  ['autoReview', 'workspace-write', 'workspaceWrite', 'on-request'],
  ['fullAccess', 'danger-full-access', 'dangerFullAccess', 'never'],
  ['acceptEdits', 'workspace-write', 'workspaceWrite', 'untrusted'],
  ['plan', 'read-only', 'readOnly', 'never'],
  ['bypassPermissions', 'workspace-write', 'workspaceWrite', 'never'],
] as const

it.each(policies)('advertises and applies %s on resume and turn start', async (mode, sandbox, type, approvalPolicy) => {
  const { start, complete, request, session } = await open(mode, true)
  const { supportedModes } = new HostTaskInspector({ homeDir: home }).getEngineHostDefaults('codex', true)
  const approvalsReviewer = mode === 'autoReview' ? 'auto_review' : 'user'
  expect(supportedModes).toContain(mode)
  expect(request).toHaveBeenLastCalledWith('thread/resume', expect.objectContaining({ sandbox, approvalPolicy, approvalsReviewer }), 20_000)
  const { done } = await start()
  expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
    approvalPolicy, approvalsReviewer, sandboxPolicy: { type },
    collaborationMode: {
      mode: mode === 'plan' ? 'plan' : 'default',
      settings: { model: 'thread-model', reasoning_effort: 'high', developer_instructions: null },
    },
  }), 60_000)
  complete()
  await done
  await session.close()
})

it('uses native full access only until a sandboxed mode is selected again', async () => {
  const { session, request, receive, start, complete, respond, prompts } = await open('fullAccess')
  expect(request).toHaveBeenLastCalledWith('thread/start', expect.objectContaining({
    sandbox: 'danger-full-access', approvalPolicy: 'never', approvalsReviewer: 'user',
  }), 20_000)
  for (const [mode, type, approvalPolicy, approvalsReviewer] of [
    ['fullAccess', 'dangerFullAccess', 'never', 'user'],
    ['autoReview', 'workspaceWrite', 'on-request', 'auto_review'],
    ['fullAccess', 'dangerFullAccess', 'never', 'user'],
    ['auto', 'workspaceWrite', 'on-request', 'user'],
  ] as const) {
    await session.setMode!(mode)
    const turn = await start()
    expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
      sandboxPolicy: { type }, approvalPolicy, approvalsReviewer,
    }), 60_000)
    if (mode === 'fullAccess') {
      // A managed policy may still send a request. Do not fake a user approval.
      receive({ kind: 'request', id: 4, method: 'item/commandExecution/requestApproval', params: {} })
      expect(respond).toHaveBeenLastCalledWith(4, { decision: 'decline' })
      expect(prompts()).toHaveLength(0)
    }
    complete()
    await turn.done
  }
  await session.close()
})

it('rejects a downgraded full-access response on resume', async () => {
  await expect(open('fullAccess', true, 'user', false)).rejects.toThrow('未启用完全访问')
})

it('routes reviews natively and resets the reviewer on the next manual turn', async () => {
  const { session, request, respond, receive, start, prompts, complete } = await open('autoReview')
  const native = { approvalPolicy: 'on-request', approvalsReviewer: 'auto_review' }
  expect(request).toHaveBeenLastCalledWith('thread/start', expect.objectContaining({
    sandbox: 'workspace-write', ...native,
  }), 20_000)
  const first = await start()
  await session.setMode!('auto')
  receive({ kind: 'notification', method: 'item/autoApprovalReview/completed', params: { review: { status: 'denied' } } })
  expect(prompts()).toHaveLength(0)
  receive({ kind: 'request', id: 1, method: 'item/commandExecution/requestApproval', params: { command: 'pwd' } })
  expect(respond).not.toHaveBeenCalled()
  await session.respondPermission(prompts()[0]!.requestId, 'reject')
  expect(respond).toHaveBeenCalledWith(1, { decision: 'decline' })
  complete()
  await first.done
  for (const [mode, approvalPolicy, approvalsReviewer] of [
    ['auto', 'on-request', 'user'], ['autoReview', 'on-request', 'auto_review'],
    ['bypassPermissions', 'never', 'user'],
  ] as const) {
    await session.setMode!(mode)
    const turn = await start()
    expect(request).toHaveBeenLastCalledWith('turn/start', expect.objectContaining({
      sandboxPolicy: { type: 'workspaceWrite' }, approvalPolicy, approvalsReviewer,
    }), 60_000)
    complete()
    await turn.done
  }
  await session.close()
})

it('leaves explicit permission requests with the user and never grants them on cancellation', async () => {
  const { session, respond, receive, start, prompts, complete } = await open('autoReview')
  const turn = await start()
  const permissions = { network: { enabled: true }, fileSystem: null }
  for (const [i, option] of ['allow', 'reject', null].entries()) {
    receive({ kind: 'request', id: i, method: 'item/permissions/requestApproval', params: { permissions } })
    expect(respond).toHaveBeenCalledTimes(i)
    await session.respondPermission(prompts()[i]!.requestId, option)
    expect(respond).toHaveBeenLastCalledWith(i, {
      permissions: option === 'allow' ? { network: { enabled: true } } : {}, scope: 'turn',
    })
  }
  complete()
  await turn.done
  await session.close()
})

it('refuses an ignored auto-review override instead of silently running a different policy', async () => {
  await expect(open('autoReview', true, 'user')).rejects.toThrow('无法自动审批')
})

it('does not start an auto-review turn on a legacy app-server', async () => {
  const { session, request, events } = await open('auto', false, null)
  await session.setMode!('autoReview')
  await session.prompt('one', 'test')
  expect(request.mock.calls.some(([method]) => method === 'turn/start')).toBe(false)
  expect(events).toContainEqual({ type: 'error', message: expect.stringContaining('无法自动审批') })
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
