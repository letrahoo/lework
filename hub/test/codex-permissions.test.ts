import { expect, it, vi } from 'vitest'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'

it.each([false, true])('applies modes and replies to approvals (resume=%s)', async resume => {
  let receive!: (msg: JsonRpcInbound) => void
  let requestId = ''
  let lastPermissionTitle = ''
  const calls: Array<{ method: string, params: unknown }> = []
  const respond = vi.spyOn(StdioJsonRpcProcess.prototype, 'respond').mockImplementation(() => {})
  vi.spyOn(StdioJsonRpcProcess.prototype, 'start').mockImplementation(() => {})
  vi.spyOn(StdioJsonRpcProcess.prototype, 'notify').mockImplementation(() => {})
  vi.spyOn(StdioJsonRpcProcess.prototype, 'isAlive').mockReturnValue(true)
  vi.spyOn(StdioJsonRpcProcess.prototype, 'request').mockImplementation(async function (method, params) {
    calls.push({ method, params })
    if (method === 'turn/start') {
      receive({ kind: 'notification', method: 'turn/completed', params: {} })
    }
    return { thread: { id: 'thread' } }
  })
  try {
    const session = await new CodexEngineAdapter({ binary: process.execPath }).openSession({
      cwd: process.cwd(), sessionId: 'test', mode: 'plan', modelId: 'gpt-6.3-astra', reasoningEffort: 'ultra',
      resumeNativeId: resume ? 'thread' : undefined,
      emit(event) {
        if (event.type === 'permission.requested') {
          requestId = event.requestId
          lastPermissionTitle = event.title
        }
      },
    })
    // Drive the same inbound messages that the stdio transport delivers.
    receive = (session as unknown as { handleInbound(msg: JsonRpcInbound): void }).handleInbound.bind(session)
    expect(calls.at(-1)).toMatchObject({
      method: resume ? 'thread/resume' : 'thread/start',
      params: { sandbox: 'read-only', approvalPolicy: 'never' },
    })
    await session.setMode!('acceptEdits')
    await session.prompt('next', 'edit')
    expect(calls.at(-1)).toMatchObject({
      method: 'turn/start', params: {
        sandboxPolicy: { type: 'workspaceWrite' }, approvalPolicy: 'untrusted', model: 'gpt-6.3-astra', effort: 'ultra',
      },
    })
    await session.setEffort!('persistent')
    await session.prompt('long', 'continue')
    expect(calls.at(-1)).toMatchObject({ method: 'turn/start', params: { effort: 'persistent' } })
    for (const [method, params, expectedTitle] of [
      ['item/commandExecution/requestApproval', { command: ['git', 'status'] }, 'Codex 请求执行命令\ngit status'],
      ['item/fileChange/requestApproval', { reason: '写入配置文件' }, 'Codex 请求修改文件\n写入配置文件'],
    ] as const) {
      for (const [option, decision] of [['allow', 'accept'], ['reject', 'decline'], [null, 'cancel']] as const) {
        receive({ kind: 'request', id: 42, method, params })
        expect(lastPermissionTitle).toBe(expectedTitle)
        await session.respondPermission(requestId, option)
        expect(respond).toHaveBeenLastCalledWith(42, { decision })
      }
    }
    await session.close()
  } finally {
    vi.restoreAllMocks()
  }
})
