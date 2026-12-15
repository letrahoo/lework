import { afterEach, expect, it, vi } from 'vitest'
import type { AgentEventBody, SessionMode } from '@lework/protocol'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

async function open(mode: SessionMode = 'autoReview', earlyRequest = false) {
  const events: AgentEventBody[] = []
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  vi.spyOn(proto, 'isAlive').mockReturnValue(true)
  const respond = vi.spyOn(proto, 'respond').mockImplementation(() => {})
  const error = vi.spyOn(proto, 'respondError').mockImplementation(() => {})
  vi.spyOn(proto, 'request').mockImplementation(async method => {
    if (method !== 'turn/start') return { thread: { id: 'thread' }, approvalsReviewer: 'auto_review' }
    if (earlyRequest) {
      // As with stdout, dispatch after request() returns but before its promise settles.
      await Promise.resolve()
      confirm('withdrawn')
      receive({ kind: 'notification', method: 'serverRequest/resolved', params: { requestId: 'withdrawn' } })
      confirm('old', { turnId: 'previous' })
      confirm('current')
    }
    return { turn: { id: 'turn' } }
  })
  const session = await new CodexEngineAdapter({ binary: process.execPath }).openSession({
    sessionId: 'test', cwd: process.cwd(), mode, emit: e => events.push(e),
  })
  const receive = (session as unknown as { handleInbound(msg: JsonRpcInbound): void }).handleInbound.bind(session)
  const confirm = (id: string | number, overrides: Record<string, unknown> = {}) => receive({
    kind: 'request', id, method: 'mcpServer/elicitation/request',
    params: {
      threadId: 'thread', turnId: 'turn', serverName: 'demo', mode: 'form',
      message: '创建测试草稿？', requestedSchema: { type: 'object', properties: {} },
      _meta: { private: 'hidden' }, ...overrides,
    },
  })
  const done = session.prompt('local', 'test')
  await new Promise<void>(resolve => setImmediate(resolve))
  const finish = async () => {
    receive({ kind: 'notification', method: 'turn/completed', params: { turn: { id: 'turn' } } })
    await done
    await session.close()
  }
  const prompts = () => events.filter(e => e.type === 'permission.requested')
  return { session, events, receive, confirm, respond, error, prompts, done, finish }
}

it('correlates a prompt delivered alongside turn/start without reviving a withdrawn or stale one', async () => {
  const { session, prompts, respond, finish } = await open('auto', true)
  expect(prompts()).toHaveLength(1)
  expect(respond).toHaveBeenCalledExactlyOnceWith('old', { action: 'cancel', content: null, _meta: null })
  await session.respondPermission(prompts()[0]!.requestId, 'allow')
  expect(respond).toHaveBeenLastCalledWith('current', { action: 'accept', content: {}, _meta: null })
  await finish()
})

it('waits for a one-time decision even in auto review and replies with the MCP result shape', async () => {
  const { session, confirm, respond, events, prompts, finish } = await open()
  for (const [index, option] of ['allow', 'reject', null].entries()) {
    confirm(index, { turnId: null })
    expect(events.at(-2)).toMatchObject({ type: 'session.state', state: 'waiting_permission' })
    const prompt = prompts()[index]!
    expect(prompt.title).toContain('demo')
    expect(prompt.title).toContain('创建测试草稿？')
    expect(prompt.title).not.toContain('hidden')
    expect(prompt.options.map(o => o.kind)).toEqual(['allow_once', 'reject_once'])
    await expect(session.respondPermission(prompt.requestId, 'always')).rejects.toThrow()
    expect(respond).toHaveBeenCalledTimes(index)
    await session.respondPermission(prompt.requestId, option)
    expect(respond).toHaveBeenLastCalledWith(index, {
      action: ['accept', 'decline', 'cancel'][index], content: index === 0 ? {} : null, _meta: null,
    })
    expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'running' })
    await expect(session.respondPermission(prompt.requestId, 'allow')).rejects.toThrow()
  }
  await finish()
  expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'idle' })
})

it('declines unsupported forms and URLs, cancels stale work and rejects unknown RPCs without hanging', async () => {
  const { receive, confirm, respond, error, prompts, finish } = await open('default')
  for (const params of [
    { mode: 'url', url: 'https://example.org' },
    { mode: 'openai/form' },
    { requestedSchema: { type: 'object', properties: { name: { type: 'string' } } } },
    { requestedSchema: { type: 'object', properties: {}, required: ['missing'] } },
    { requestedSchema: null },
    { message: '' },
  ]) {
    confirm('unsupported', params)
    expect(respond).toHaveBeenLastCalledWith('unsupported', { action: 'decline', content: null, _meta: null })
  }
  for (const params of [{ threadId: 'other' }, { turnId: 'stale' }]) {
    confirm(99, params)
    expect(respond).toHaveBeenLastCalledWith(99, { action: 'cancel', content: null, _meta: null })
  }
  receive({ kind: 'notification', method: 'future/event', params: {} })
  expect(error).not.toHaveBeenCalled()
  receive({ kind: 'request', id: 4, method: 'future/request', params: {} })
  expect(error).toHaveBeenCalledWith(4, -32601, expect.any(String))
  expect(prompts()).toHaveLength(0)
  await finish()
})

it('keeps other approvals pending on upstream resolution and expires only the unanswered operation', async () => {
  const { session, receive, confirm, respond, events, prompts, finish } = await open()
  vi.useFakeTimers()
  confirm('first')
  confirm('second')
  receive({ kind: 'notification', method: 'serverRequest/resolved', params: { requestId: 'first' } })
  expect(events.at(-1)).toMatchObject({ type: 'permission.resolved', requestId: prompts()[0]!.requestId })
  await vi.advanceTimersByTimeAsync(599_999)
  expect(respond).not.toHaveBeenCalled()
  await vi.advanceTimersByTimeAsync(1)
  expect(respond).toHaveBeenCalledExactlyOnceWith('second', { action: 'cancel', content: null, _meta: null })
  expect(events.at(-1)).toMatchObject({ type: 'session.state', state: 'running' })
  await expect(session.respondPermission(prompts()[1]!.requestId, 'allow')).rejects.toThrow()
  await finish()
})

it.each(['plan', 'bypassPermissions'] as const)('never grants a connector request in %s', async mode => {
  const { confirm, respond, prompts, finish } = await open(mode)
  confirm(1)
  expect(respond).toHaveBeenCalledWith(1, { action: 'decline', content: null, _meta: null })
  expect(prompts()).toHaveLength(0)
  await finish()
})

it.each(['cancel', 'close', 'complete'] as const)('clears the pending timer and rejects late clicks after %s', async action => {
  const { session, confirm, respond, prompts, done, finish } = await open()
  vi.useFakeTimers()
  confirm(1)
  if (action === 'complete') await finish()
  else await session[action]()
  await done
  expect(vi.getTimerCount()).toBe(0)
  await expect(session.respondPermission(prompts()[0]!.requestId, 'allow')).rejects.toThrow()
  expect(respond).not.toHaveBeenCalled()
  await session.close()
})
