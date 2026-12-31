import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AgentEventBody, ModelOption, SessionMode } from '@lework/protocol'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { setCachedClaudeCatalog } from '../src/storage/host-history/engine-settings.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

let prevHome: string | undefined
let prevLeworkHome: string | undefined

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  const fakeHome = makeTmpDir('lework-claude-parity-home-')
  process.env.HOME = fakeHome
  process.env.LEWORK_HOME = path.join(fakeHome, '.lework')
  setCachedClaudeCatalog(null)
})

afterEach(() => {
  setCachedClaudeCatalog(null)
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

function writeMockClaudeAcp0108(dir: string, logPath: string, opts?: { failResume?: boolean; failLoad?: boolean }): string {
  const scriptPath = path.join(dir, 'mock-claude-acp-0108.mjs')
  fs.writeFileSync(
    scriptPath,
    `#!/usr/bin/env node
import fs from 'node:fs'
import readline from 'node:readline'

const logPath = ${JSON.stringify(logPath)}
const failResume = ${JSON.stringify(Boolean(opts?.failResume))}
const failLoad = ${JSON.stringify(Boolean(opts?.failLoad))}
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextOutId = 500
const waiters = new Map()

function log(entry) {
  fs.appendFileSync(logPath, JSON.stringify(entry) + '\\n')
}
function send(obj) {
  process.stdout.write(JSON.stringify(obj) + '\\n')
}
function callClient(method, params) {
  return new Promise((resolve, reject) => {
    const id = nextOutId++
    waiters.set(id, { resolve, reject })
    send({ jsonrpc: '2.0', id, method, params })
  })
}

const configOptions = [
  {
    id: 'mode', name: 'Mode', category: 'mode', type: 'select', currentValue: 'plan',
    options: [
      { value: 'default', name: 'Manual' },
      { value: 'acceptEdits', name: 'Accept edits' },
      { value: 'plan', name: 'Plan' },
      { value: 'auto', name: 'Auto' },
      { value: 'bypassPermissions', name: 'Bypass' },
    ],
  },
  {
    id: 'model', name: 'Model', category: 'model', type: 'select', currentValue: 'opus',
    options: [
      { value: 'default', name: 'Default' },
      { value: 'opus', name: 'Claude Opus' },
      { value: 'fable', name: 'Fable 5.2' },
    ],
  },
  {
    id: 'effort', name: 'Effort', category: 'thought_level', type: 'select', currentValue: 'default',
    options: [
      { value: 'default', name: 'Default' },
      { value: 'low', name: 'Low' },
      { value: 'medium', name: 'Medium' },
      { value: 'high', name: 'High' },
      { value: 'xhigh', name: 'Xhigh' },
      { value: 'max', name: 'Max' },
    ],
  },
]

rl.on('line', async line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.id !== undefined && ('result' in msg || 'error' in msg)) {
    const w = waiters.get(msg.id)
    if (w) {
      waiters.delete(msg.id)
      if (msg.error) w.reject(new Error(msg.error.message || 'err'))
      else w.resolve(msg.result)
    }
    return
  }

  log({ method: msg.method, params: msg.params })

  if (msg.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentInfo: { name: '@agentclientprotocol/claude-agent-acp', version: '0.108.0' },
        agentCapabilities: {
          loadSession: true,
          sessionCapabilities: { close: {}, resume: {}, fork: {} },
        },
      },
    })
    return
  }

  if (msg.method === 'session/new') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: { sessionId: 'claude-acp-0108-sess', configOptions },
    })
    return
  }

  if (msg.method === 'session/resume') {
    if (failResume) {
      send({ jsonrpc: '2.0', id: msg.id, error: { code: -32000, message: 'resume unavailable' } })
      return
    }
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: msg.params.sessionId, configOptions } })
    return
  }

  if (msg.method === 'session/load') {
    if (failLoad) {
      send({ jsonrpc: '2.0', id: msg.id, error: { code: -32000, message: 'load unavailable' } })
      return
    }
    // Emit a historical replay chunk before returning — adapter MUST suppress it!
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: msg.params.sessionId,
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'STALE_REPLAY_TEXT' } },
      },
    })
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: msg.params.sessionId, configOptions } })
    return
  }

  if (msg.method === 'session/set_model' || msg.method === 'session/set_mode' || msg.method === 'session/set_config_option' || msg.method === 'session/close') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
    return
  }

  if (msg.method === 'session/prompt') {
    const sid = msg.params.sessionId

    // 1. Cumulative usage_update (used/size only) — MUST NOT be emitted as additive inputTokens
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: sid, update: { sessionUpdate: 'usage_update', used: 50000, size: 1000000 } },
    })

    // 2. AskUserQuestion via elicitation/create (2 questions: single-select + custom note, and multi-select)
    const elicitResult = await callClient('elicitation/create', {
      sessionId: sid,
      toolCallId: 'tc_ask_claude',
      mode: 'form',
      message: '请确认实施方案',
      requestedSchema: {
        type: 'object',
        properties: {
          question_0: {
            type: 'string',
            title: '选择部署策略',
            oneOf: [
              { const: 'canary', title: '灰度发布', description: '先放量 10%' },
              { const: 'bluegreen', title: '蓝绿切换' },
            ],
          },
          question_0_custom: { type: 'string', title: '补充说明' },
          question_1: {
            type: 'array',
            title: '启用哪些检查？',
            items: {
              anyOf: [
                { const: 'lint', title: 'Lint' },
                { const: 'e2e', title: 'E2E' },
              ],
            },
          },
        },
      },
    })
    log({ method: 'elicitation_answer', result: elicitResult })

    // 3. Mode update (e.g. ExitPlanMode transitions plan -> auto)
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: sid, update: { sessionUpdate: 'current_mode_update', currentModeId: 'auto' } },
    })

    // 4. Subagent dispatch + diff tool block + compaction lifecycle
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: { sessionUpdate: 'tool_call', toolCallId: 'tc_agent_1', title: 'Agent', kind: 'other', status: 'in_progress' },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: {
          sessionUpdate: 'tool_call_update',
          toolCallId: 'tc_agent_1',
          status: 'completed',
          content: [{ type: 'diff', path: 'src/app.ts', oldText: 'a\\nb', newText: 'a\\nb\\nc' }],
        },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: sid, update: { sessionUpdate: 'compaction_update', id: 'c1', status: 'in_progress' } },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: sid, update: { sessionUpdate: 'compaction_update', id: 'c1', status: 'completed', summary: '已保留核心结论' } },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: { sessionId: sid, update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'Done!' } } },
    })

    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        stopReason: 'end_turn',
        _meta: {
          quota: {
            token_count: { inputTokens: 1234, outputTokens: 567, totalTokens: 1801 },
          },
        },
      },
    })
  }
})
`,
    { mode: 0o755 },
  )
  return scriptPath
}

describe('Claude Code ACP 0.108 parity', () => {
  it('wires configOptions effort/model, AskUserQuestion elicitation, mode sync, diff output, compaction, subagents, usage, and session/close', async () => {
    const dir = makeTmpDir('lework-claude-acp-')
    const logPath = path.join(dir, 'rpc.jsonl')
    const mockBin = writeMockClaudeAcp0108(dir, logPath)

    const events: AgentEventBody[] = []
    const modeChanges: SessionMode[] = []
    const modelUpdates: Array<{ current?: string; models: ModelOption[] }> = []
    const onSubagentsHint = vi.fn()

    const adapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [mockBin] })
    const session = await adapter.openSession({
      sessionId: 'sess_claude_0108',
      cwd: dir,
      mode: 'plan',
      modelId: 'fable',
      reasoningEffort: 'xhigh',
      emit: ev => events.push(ev),
      onModeChanged: mode => modeChanges.push(mode),
      onModelsChanged: (current, models) => modelUpdates.push({ current, models }),
      onSubagentsHint,
    })

    // Live catalog should include dynamically discovered Fable model & 5 effort levels
    const inspector = new HostTaskInspector({ homeDir: process.env.HOME })
    const models = await inspector.getModelsForEngine('claude', [], 'authenticated')
    expect(models.some(m => m.id === 'fable')).toBe(true)
    expect(models.find(m => m.id === 'fable')?.efforts).toEqual(['low', 'medium', 'high', 'xhigh', 'max'])

    // Explicit live setEffort clamps unsupported ultra -> max
    await session.setEffort!('ultra')

    // Drive turn with interactive 2-step AskUserQuestion elicitation
    const turnPromise = session.prompt('t1', '帮我制定方案')

    await vi.waitFor(() => {
      const qs = events.filter(e => e.type === 'permission.requested' && e.interactionKind === 'question')
      expect(qs).toHaveLength(1)
    })
    const q1 = events.find((e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested')!
    expect(q1.toolCallId).toBe('tc_ask_claude')
    expect(q1.allowCustomInput).toBe(true)
    expect(q1.multiSelect).toBeUndefined()
    // Answer Q1 with option 0 + attached custom note
    await session.respondPermission(q1.requestId, q1.options[0]!.id, '先灰北京机房')

    await vi.waitFor(() => {
      const qs = events.filter(e => e.type === 'permission.requested' && e.interactionKind === 'question')
      expect(qs).toHaveLength(2)
    })
    const q2 = events.filter((e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested')[1]!
    expect(q2.multiSelect).toBe(true)
    await session.respondPermission(q2.requestId, q2.options[0]!.id, undefined, [
      q2.options[0]!.id,
      q2.options[1]!.id,
    ])

    await turnPromise
    await session.close()

    const rpcLog = fs
      .readFileSync(logPath, 'utf8')
      .trim()
      .split('\n')
      .map(line => JSON.parse(line) as { method: string; params?: Record<string, unknown>; result?: Record<string, unknown> })

    // Verify initialize advertised elicitation + compaction
    const initCall = rpcLog.find(r => r.method === 'initialize')
    expect(initCall?.params?.clientCapabilities).toMatchObject({
      elicitation: { form: {} },
      session: { compaction: {} },
    })

    // Verify initial effort ('xhigh') + live setEffort('ultra' -> 'max')
    const effortCalls = rpcLog.filter(r => r.method === 'session/set_config_option' && r.params?.configId === 'effort')
    expect(effortCalls.map(c => c.params?.value)).toEqual(['xhigh', 'max'])

    // Verify elicitation answer shape matches claude-agent-acp expectations
    const elicitAns = rpcLog.find(r => r.method === 'elicitation_answer')
    expect(elicitAns?.result).toEqual({
      action: 'accept',
      content: {
        question_0: 'canary',
        question_0_custom: '先灰北京机房',
        question_1: ['lint', 'e2e'],
      },
    })

    // Verify mode sync, subagents hint, diff output, compaction, exact turn usage, and session/close
    expect(modeChanges).toEqual(['auto'])
    expect(onSubagentsHint).toHaveBeenCalled()
    expect(
      events.some(
        e => e.type === 'tool.update' && e.toolCallId === 'tc_agent_1' && e.output?.includes('已更新 src/app.ts (+1 / -0 行)'),
      ),
    ).toBe(true)
    expect(
      events.some(
        e => e.type === 'tool.update' && e.title === 'Compact' && e.status === 'completed' && e.output === '已保留核心结论',
      ),
    ).toBe(true)
    expect(events.filter(e => e.type === 'usage')).toEqual([
      { type: 'usage', contextTokens: 50000, contextWindow: 1000000 },
      { type: 'usage', inputTokens: 1234, outputTokens: 567 },
    ])
    expect(rpcLog.some(r => r.method === 'session/close')).toBe(true)
  })

  it('falls back from session/resume to session/load while suppressing pre-turn replay, and refuses silent new session when both fail', async () => {
    const dir = makeTmpDir('lework-claude-load-')
    const logPath = path.join(dir, 'rpc-load.jsonl')
    const mockBin = writeMockClaudeAcp0108(dir, logPath, { failResume: true, failLoad: false })
    const events: AgentEventBody[] = []

    const adapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [mockBin] })
    const session = await adapter.openSession({
      sessionId: 'sess_claude_load',
      cwd: dir,
      resumeNativeId: 'native-prev-1',
      emit: ev => events.push(ev),
    })
    await session.close()

    // Replayed assistant chunk during session/load MUST NOT leak into events!
    expect(events.some(e => e.type === 'message.assistant.delta' && e.text.includes('STALE_REPLAY_TEXT'))).toBe(false)
    const rpcLog = fs.readFileSync(logPath, 'utf8')
    expect(rpcLog).toContain('"method":"session/resume"')
    expect(rpcLog).toContain('"method":"session/load"')
    expect(rpcLog).not.toContain('"method":"session/new"')

    // When both session/resume and session/load fail for an explicit resumeNativeId, throw instead of silently losing context
    const logPath2 = path.join(dir, 'rpc-fail.jsonl')
    const failBin = writeMockClaudeAcp0108(dir, logPath2, { failResume: true, failLoad: true })
    const failAdapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [failBin] })
    await expect(
      failAdapter.openSession({
        sessionId: 'sess_claude_fail',
        cwd: dir,
        resumeNativeId: 'native-missing',
        emit: () => {},
      }),
    ).rejects.toThrow('恢复 Claude 历史会话失败')
  })
})
