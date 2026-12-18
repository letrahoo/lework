import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { AgentEventBody, ModelOption, SlashCommandInfo } from '@lework/protocol'
import { StdioJsonRpcProcess, type JsonRpcInbound } from '../src/engines/acp-jsonrpc.ts'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import { discoverEngineSlashCommands } from '../src/engines/slash-commands.ts'

let tmpHome: string | undefined

function setupTmpHome(): { home: string; cwd: string } {
  tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-codex-parity-'))
  const cwd = path.join(tmpHome, 'repo')
  fs.mkdirSync(cwd, { recursive: true })
  vi.stubEnv('HOME', tmpHome)
  vi.stubEnv('CODEX_HOME', path.join(tmpHome, '.codex'))
  vi.stubEnv('LEWORK_HOME', path.join(tmpHome, '.lework'))
  return { home: tmpHome, cwd }
}

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  if (tmpHome) {
    fs.rmSync(tmpHome, { recursive: true, force: true })
    tmpHome = undefined
  }
})

async function createMockedCodexSession(opts?: {
  cwd?: string
  modelListResult?: unknown
  skillsListResult?: unknown
  onModelsChanged?: (current: string | undefined, models: ModelOption[]) => void
  onSlashCommandsChanged?: (commands: SlashCommandInfo[]) => void
  onSubagentsHint?: () => void
}) {
  const { cwd } = opts?.cwd ? { cwd: opts.cwd } : setupTmpHome()
  const events: AgentEventBody[] = []
  const proto = StdioJsonRpcProcess.prototype
  vi.spyOn(proto, 'start').mockImplementation(() => {})
  vi.spyOn(proto, 'notify').mockImplementation(() => {})
  vi.spyOn(proto, 'isAlive').mockReturnValue(true)
  const respond = vi.spyOn(proto, 'respond').mockImplementation(() => {})
  const request = vi.spyOn(proto, 'request').mockImplementation(async method => {
    if (method === 'turn/start') return { turn: { id: 'turn_1' } }
    if (method === 'model/list') {
      if (opts?.modelListResult instanceof Error) throw opts.modelListResult
      return opts?.modelListResult ?? { data: [] }
    }
    if (method === 'skills/list') {
      if (opts?.skillsListResult instanceof Error) throw opts.skillsListResult
      return opts?.skillsListResult ?? { data: [] }
    }
    return { thread: { id: 'thread_1' }, model: 'gpt-6.3-astra', reasoningEffort: 'high', approvalsReviewer: 'user' }
  })

  const session = await new CodexEngineAdapter({ binary: process.execPath }).openSession({
    sessionId: 'sess_codex_parity',
    cwd,
    mode: 'auto',
    emit: ev => events.push(ev),
    onModelsChanged: opts?.onModelsChanged,
    onSlashCommandsChanged: opts?.onSlashCommandsChanged,
    onSubagentsHint: opts?.onSubagentsHint,
  })

  const receive = (msg: JsonRpcInbound) =>
    (session as unknown as { handleInbound(m: JsonRpcInbound): void }).handleInbound(msg)
  const notify = (method: string, params: Record<string, unknown>) =>
    receive({ kind: 'notification', method, params: { threadId: 'thread_1', turnId: 'turn_1', ...params } })

  return { session, cwd, events, request, respond, receive, notify }
}

describe('Codex app-server live parity', () => {
  it('streams commandExecution, fileChange, mcpToolCall, webSearch, imageView, subagent, compaction, review, guardian and hooks', async () => {
    const onSubagentsHint = vi.fn()
    const { session, events, notify } = await createMockedCodexSession({ onSubagentsHint })

    const done = session.prompt('t1', 'inspect repo')
    await vi.waitFor(() => expect((session as unknown as { activeTurnId: string }).activeTurnId).toBe('turn_1'))

    // 1. Silent command (no outputDelta) succeeds & terminates cleanly
    notify('item/started', {
      item: {
        type: 'commandExecution',
        id: 'cmd_1',
        command: 'pnpm test',
        cwd: '/repo',
        status: 'inProgress',
      },
    })
    notify('item/completed', {
      item: {
        type: 'commandExecution',
        id: 'cmd_1',
        command: 'pnpm test',
        cwd: '/repo',
        status: 'completed',
        exitCode: 0,
        aggregatedOutput: 'All 12 tests passed',
      },
    })

    // 2. Failing command with streamed output does not duplicate aggregated output, marks failed on exitCode != 0
    notify('item/started', {
      item: { type: 'commandExecution', id: 'cmd_2', command: 'exit 2', status: 'inProgress' },
    })
    notify('item/commandExecution/outputDelta', { itemId: 'cmd_2', delta: 'boom\n' })
    notify('item/completed', {
      item: {
        type: 'commandExecution',
        id: 'cmd_2',
        command: 'exit 2',
        status: 'completed',
        exitCode: 2,
        aggregatedOutput: 'boom\n',
      },
    })

    // 3. File change with locations + diff
    notify('item/fileChange/patchUpdated', {
      itemId: 'fc_1',
      changes: [{ path: 'src/a.ts', kind: { type: 'update' }, diff: '@@ -1 +1 @@\n-a\n+b' }],
    })
    notify('item/completed', {
      item: {
        type: 'fileChange',
        id: 'fc_1',
        status: 'completed',
        changes: [{ path: 'src/a.ts', kind: { type: 'update' }, diff: '@@ -1 +1 @@\n-a\n+b' }],
      },
    })

    // 4. MCP tool call with progress and structured result
    notify('item/started', {
      item: {
        type: 'mcpToolCall',
        id: 'mcp_1',
        server: 'github',
        tool: 'get_pr',
        status: 'inProgress',
        arguments: { number: 180 },
      },
    })
    notify('item/mcpToolCall/progress', { itemId: 'mcp_1', message: 'Fetching PR #180...' })
    notify('item/completed', {
      item: {
        type: 'mcpToolCall',
        id: 'mcp_1',
        server: 'github',
        tool: 'get_pr',
        status: 'completed',
        result: { content: [{ type: 'text', text: 'PR #180 ready' }] },
      },
    })

    // 5. WebSearch, imageView, collabAgentToolCall, contextCompaction, review mode, guardian & hooks
    notify('item/started', { item: { type: 'webSearch', id: 'ws_1', query: 'codex app-server', results: null } })
    notify('item/completed', { item: { type: 'webSearch', id: 'ws_1', query: 'codex app-server', results: [{ title: 'Docs' }] } })
    notify('item/completed', { item: { type: 'imageView', id: 'img_1', path: '/tmp/shot.png' } })
    notify('item/started', {
      item: {
        type: 'collabAgentToolCall',
        id: 'sub_1',
        tool: 'spawnAgent',
        status: 'inProgress',
        prompt: 'Audit adapters',
        receiverThreadIds: ['child_thread_1'],
      },
    })
    notify('item/completed', {
      item: { type: 'collabAgentToolCall', id: 'sub_1', tool: 'spawnAgent', status: 'completed' },
    })
    notify('item/completed', { item: { type: 'contextCompaction', id: 'cmp_1' } })
    notify('item/completed', { item: { type: 'enteredReviewMode', id: 'rev_1', review: 'Reviewing HEAD~1' } })
    notify('item/autoApprovalReview/started', { reviewId: 'gr_1', action: { command: 'rm -rf dist' }, review: { status: 'inProgress' } })
    notify('item/autoApprovalReview/completed', {
      reviewId: 'gr_1',
      review: { status: 'approved', riskLevel: 'low', rationale: 'Safe build artifact cleanup' },
    })
    notify('hook/started', { run: { id: 'hk_1', eventName: 'PreToolUse', handlerType: 'command', status: 'running' } })
    notify('hook/completed', { run: { id: 'hk_1', eventName: 'PreToolUse', handlerType: 'command', status: 'completed', statusMessage: 'ok' } })

    notify('turn/completed', { turn: { id: 'turn_1' } })
    await done
    await session.close()

    const toolCalls = events.filter((e): e is Extract<AgentEventBody, { type: 'tool.call' }> => e.type === 'tool.call')
    const toolUpdates = events.filter((e): e is Extract<AgentEventBody, { type: 'tool.update' }> => e.type === 'tool.update')

    expect(toolCalls.find(t => t.toolCallId === 'cmd_1')).toMatchObject({
      title: 'Bash',
      kind: 'execute',
      input: JSON.stringify({ command: 'pnpm test', cwd: '/repo' }),
    })
    expect(toolUpdates.find(t => t.toolCallId === 'cmd_1' && t.status === 'completed')).toMatchObject({
      output: 'All 12 tests passed',
    })
    expect(toolUpdates.find(t => t.toolCallId === 'cmd_2' && t.status === 'failed')).toMatchObject({
      output: '[exit code 2]',
    })
    expect(toolCalls.find(t => t.toolCallId === 'fc_1')).toMatchObject({
      title: 'Edit',
      kind: 'edit',
      locations: ['src/a.ts'],
    })
    expect(toolUpdates.find(t => t.toolCallId === 'fc_1' && t.status === 'completed')).toBeDefined()
    expect(toolCalls.find(t => t.toolCallId === 'mcp_1')).toMatchObject({
      title: 'github:get_pr',
      kind: 'other',
    })
    expect(toolUpdates.some(t => t.toolCallId === 'mcp_1' && t.output === 'Fetching PR #180...')).toBe(true)
    expect(toolUpdates.find(t => t.toolCallId === 'mcp_1' && t.status === 'completed')).toBeDefined()
    expect(toolCalls.find(t => t.toolCallId === 'ws_1')).toMatchObject({ title: 'WebSearch', kind: 'search' })
    expect(toolCalls.find(t => t.toolCallId === 'img_1')).toMatchObject({ title: 'Read', kind: 'read', locations: ['/tmp/shot.png'] })
    expect(toolCalls.find(t => t.toolCallId === 'sub_1')).toMatchObject({ title: 'Agent' })
    expect(onSubagentsHint).toHaveBeenCalledTimes(1)
    expect(toolCalls.find(t => t.toolCallId === 'cmp_1')).toMatchObject({ title: 'Compact', kind: 'think' })
    expect(toolCalls.find(t => t.toolCallId === 'rev_1')).toMatchObject({ title: 'CodeReview', kind: 'think' })
    expect(toolUpdates.find(t => t.toolCallId === 'guardian_gr_1' && t.status === 'completed')?.output).toContain('自动审批通过')
    expect(events.filter(e => e.type === 'permission.requested')).toHaveLength(0)
    expect(toolUpdates.find(t => t.toolCallId === 'hook_hk_1' && t.status === 'completed')?.output).toBe('ok')
  })

  it('emits non-double-counted incremental usage deltas from thread/tokenUsage/updated', async () => {
    const { session, events, notify } = await createMockedCodexSession()
    const done = session.prompt('t1', 'hello')
    await vi.waitFor(() => expect((session as unknown as { activeTurnId: string }).activeTurnId).toBe('turn_1'))

    // First report (resumed thread where total > last): uses `last` for first increment
    notify('thread/tokenUsage/updated', {
      tokenUsage: {
        total: { inputTokens: 1000, outputTokens: 200 },
        last: { inputTokens: 300, outputTokens: 50 },
        modelContextWindow: 200_000,
      },
    })
    // Second report in same turn: monotonic diff against total
    notify('thread/tokenUsage/updated', {
      tokenUsage: {
        total: { inputTokens: 1450, outputTokens: 320 },
        last: { inputTokens: 450, outputTokens: 120 },
      },
    })
    // Duplicate report: emits nothing
    notify('thread/tokenUsage/updated', {
      tokenUsage: {
        total: { inputTokens: 1450, outputTokens: 320 },
        last: { inputTokens: 450, outputTokens: 120 },
      },
    })

    notify('turn/completed', { turn: { id: 'turn_1' } })
    await done
    await session.close()

    const usages = events.filter((e): e is Extract<AgentEventBody, { type: 'usage' }> => e.type === 'usage')
    expect(usages).toEqual([
      { type: 'usage', inputTokens: 300, outputTokens: 50 },
      { type: 'usage', inputTokens: 450, outputTokens: 120 },
    ])
  })

  it('supports allow_session (acceptForSession) and proposedExecpolicyAmendment on approvals', async () => {
    const { session, events, receive, respond, notify } = await createMockedCodexSession()
    const done = session.prompt('t1', 'run tests')
    await vi.waitFor(() => expect((session as unknown as { activeTurnId: string }).activeTurnId).toBe('turn_1'))

    receive({
      kind: 'request',
      id: 101,
      method: 'item/commandExecution/requestApproval',
      params: {
        itemId: 'cmd_99',
        command: 'pnpm test',
        proposedExecpolicyAmendment: ['pnpm', 'test'],
      },
    })

    const req1 = events.findLast((e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested')!
    expect(req1.toolCallId).toBe('cmd_99')
    expect(req1.options.map(o => o.id)).toEqual(['allow', 'allow_session', 'allow_rule', 'reject'])

    await session.respondPermission(req1.requestId, 'allow_rule')
    expect(respond).toHaveBeenLastCalledWith(101, {
      decision: {
        acceptWithExecpolicyAmendment: { execpolicy_amendment: ['pnpm', 'test'] },
      },
    })

    receive({
      kind: 'request',
      id: 102,
      method: 'item/fileChange/requestApproval',
      params: { itemId: 'fc_2', reason: '更新依赖配置' },
    })
    const req2 = events.findLast((e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested')!
    expect(req2.toolCallId).toBe('fc_2')
    expect(req2.options.map(o => o.id)).toEqual(['allow', 'allow_session', 'reject'])

    await session.respondPermission(req2.requestId, 'allow_session')
    expect(respond).toHaveBeenLastCalledWith(102, { decision: 'acceptForSession' })

    notify('turn/completed', { turn: { id: 'turn_1' } })
    await done
    await session.close()
  })

  it('queries dynamic model/list and skills/list (including project-local Codex skills and live skills/changed)', async () => {
    const { home, cwd } = setupTmpHome()
    const localSkillDir = path.join(cwd, '.codex', 'skills', 'repo-lint')
    fs.mkdirSync(localSkillDir, { recursive: true })
    fs.writeFileSync(
      path.join(localSkillDir, 'SKILL.md'),
      '---\nname: repo-lint\ndescription: Run repository lint checks\n---\n',
    )

    const discovered = discoverEngineSlashCommands('codex', { homeDir: home, cwd })
    expect(discovered.some(c => c.name === 'repo-lint')).toBe(true)

    const onModelsChanged = vi.fn()
    const onSlashCommandsChanged = vi.fn()
    const { session, notify } = await createMockedCodexSession({
      cwd,
      onModelsChanged,
      onSlashCommandsChanged,
      modelListResult: {
        data: [
          { id: 'hidden-1', model: 'hidden-1', displayName: 'Hidden', hidden: true, isDefault: false },
          { id: 'gpt-6.3-astra', model: 'gpt-6.3-astra', displayName: 'GPT-6.3 Astra', hidden: false, isDefault: true },
          { id: 'gpt-5.4-codex', model: 'gpt-5.4-codex', displayName: 'GPT-5.4 Codex', hidden: false, isDefault: false },
        ],
      },
      skillsListResult: {
        data: [
          {
            cwd,
            skills: [
              { name: 'live-deploy', description: 'Deploy service', enabled: true },
              { name: 'disabled-skill', description: 'Disabled', enabled: false },
            ],
            errors: [],
          },
        ],
      },
    })

    expect(onModelsChanged).toHaveBeenCalledWith('gpt-6.3-astra', [
      { id: 'gpt-6.3-astra', name: 'GPT-6.3 Astra' },
      { id: 'gpt-5.4-codex', name: 'GPT-5.4 Codex' },
    ])
    expect(onSlashCommandsChanged).toHaveBeenCalledTimes(1)
    const initialNames = (onSlashCommandsChanged.mock.calls[0]![0] as SlashCommandInfo[]).map(c => c.name)
    expect(initialNames).toContain('live-deploy')
    expect(initialNames).toContain('repo-lint')
    expect(initialNames).not.toContain('disabled-skill')

    notify('skills/changed', {})
    await vi.waitFor(() => expect(onSlashCommandsChanged).toHaveBeenCalledTimes(2))
    await session.close()
  })
})
