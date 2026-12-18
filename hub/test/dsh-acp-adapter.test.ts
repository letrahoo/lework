import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import zlib from 'node:zlib'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AgentEventBody, ModelOption } from '@lework/protocol'
import { DshEngineAdapter, resolveDshWireModelValue } from '../src/engines/dsh-adapter.ts'
import { discoverEngineSlashCommands } from '../src/engines/slash-commands.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { clearDshScanCacheForTests, parseDshTranscript, scanDshSessions } from '../src/storage/host-history/dsh-history.ts'
import { setCachedDshCatalog } from '../src/storage/host-history/engine-settings.ts'
import type { HostTranscriptEntry } from '../src/storage/host-history/common.ts'
import { UsageService } from '../src/usage/service.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

let prevHome: string | undefined
let prevLeworkHome: string | undefined
let prevDshHome: string | undefined
let prevDeepseekKey: string | undefined

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  prevDshHome = process.env.DSH_HOME
  prevDeepseekKey = process.env.DEEPSEEK_API_KEY
  const fakeHome = makeTmpDir('lework-dsh-home-')
  process.env.HOME = fakeHome
  process.env.LEWORK_HOME = path.join(fakeHome, '.lework')
  delete process.env.DSH_HOME
  delete process.env.DEEPSEEK_API_KEY
  setCachedDshCatalog(null)
  clearDshScanCacheForTests()
})

afterEach(() => {
  setCachedDshCatalog(null)
  clearDshScanCacheForTests()
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  if (prevDshHome === undefined) delete process.env.DSH_HOME
  else process.env.DSH_HOME = prevDshHome
  if (prevDeepseekKey === undefined) delete process.env.DEEPSEEK_API_KEY
  else process.env.DEEPSEEK_API_KEY = prevDeepseekKey
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

function writeMockDshAcpScript(dir: string, logPath: string): string {
  const scriptPath = path.join(dir, 'mock-dsh-acp.mjs')
  fs.writeFileSync(
    scriptPath,
    `#!/usr/bin/env node
import fs from 'node:fs'
import readline from 'node:readline'

if (process.argv.includes('--version')) {
  process.stdout.write('0.2.2-rc.5\\n')
  process.exit(0)
}

const logPath = ${JSON.stringify(logPath)}
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextOutId = 300
const waiters = new Map()
const log = entry => fs.appendFileSync(logPath, JSON.stringify(entry) + '\\n')
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise((resolve, reject) => {
  const id = nextOutId++
  waiters.set(id, { resolve, reject })
  send({ jsonrpc: '2.0', id, method, params })
})

const configOptions = [
  {
    id: 'model',
    name: 'Model',
    category: 'model',
    type: 'select',
    currentValue: '["deepseek-official","deepseek-v4-flash"]',
    options: [
      {
        group: 'deepseek-official',
        name: 'DeepSeek',
        options: [{ value: '["deepseek-official","deepseek-v4-flash"]', name: 'deepseek-v4-flash' }],
      },
      {
        group: 'deepseek-account',
        name: 'DeepSeek Account',
        options: [
          { value: '["deepseek-account","deepseek-flash"]', name: 'DeepSeek-V4.1-Flash' },
          { value: '["deepseek-account","deepseek-v4-pro"]', name: 'DeepSeek-V4-Pro' },
        ],
      },
    ],
  },
  {
    id: 'reasoning_effort',
    name: 'Reasoning effort',
    category: 'thought_level',
    type: 'select',
    currentValue: 'high',
    options: [
      { value: 'off', name: 'Off' },
      { value: 'low', name: 'Low' },
      { value: 'high', name: 'High' },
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
        agentInfo: { name: 'deepseek-harness-acp', version: '0.0.1' },
        agentCapabilities: {
          mcpCapabilities: { http: true },
          promptCapabilities: { image: false, audio: false, embeddedContext: false },
          sessionCapabilities: { close: {}, list: {}, resume: {} },
        },
        authMethods: [],
      },
    })
    return
  }

  if (msg.method === 'session/new' || msg.method === 'session/resume') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        sessionId: msg.params.sessionId || 'dsh-acp-session-1',
        configOptions,
      },
    })
    return
  }

  if (msg.method === 'session/set_config_option' || msg.method === 'session/close') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
    return
  }

  if (msg.method === 'session/prompt') {
    const sid = msg.params.sessionId
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: { sessionUpdate: 'agent_thought_chunk', content: { type: 'text', text: '正在推理…' } },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: { sessionUpdate: 'tool_call', toolCallId: 'tc_dsh_1', title: 'Bash', kind: 'execute', status: 'in_progress' },
      },
    })
    const decision = await callClient('session/request_permission', {
      sessionId: sid,
      toolCall: { toolCallId: 'tc_dsh_1', title: '执行 pnpm test' },
      options: [
        { optionId: 'allow_once', name: '允许一次', kind: 'allow_once' },
        { optionId: 'reject_once', name: '拒绝', kind: 'reject_once' },
      ],
    })
    log({ method: 'permission_decision', result: decision })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: {
          sessionUpdate: 'tool_call_update',
          toolCallId: 'tc_dsh_1',
          status: 'completed',
          content: [{ type: 'text', text: 'ok' }],
        },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: sid,
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'DSH 真实执行完成。' } },
      },
    })
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        stopReason: 'end_turn',
        usage: { inputTokens: 820, outputTokens: 210 },
      },
    })
  }
})
`,
    { mode: 0o755 },
  )
  return scriptPath
}

describe('DSH real ACP adapter, history, slash commands & usage', () => {
  it('probes installed dsh CLI & credentials accurately and honestly reports images: false', async () => {
    const dir = makeTmpDir('lework-dsh-probe-')
    const fakeBin = writeMockDshAcpScript(dir, path.join(dir, 'noop.jsonl'))
    const adapter = new DshEngineAdapter({ binary: fakeBin, homeDir: process.env.HOME })

    expect(adapter.capabilities().images).toBe(false)
    expect(await adapter.probe()).toMatchObject({
      installed: true,
      ready: false,
      authStatus: 'required',
      version: '0.2.2',
    })

    const dshDir = path.join(process.env.HOME!, '.dsh')
    fs.mkdirSync(dshDir, { recursive: true })
    fs.writeFileSync(path.join(dshDir, '.credentials.yaml'), 'deepseek-account:\n  token: ok\n', 'utf8')

    expect(await adapter.probe()).toMatchObject({
      installed: true,
      ready: true,
      authStatus: 'authenticated',
      version: '0.2.2',
    })
  })

  it('drives dsh --profile acp with grouped models, reasoning_effort, permissions, usage, and session/close', async () => {
    const dir = makeTmpDir('lework-dsh-run-')
    const logPath = path.join(dir, 'rpc.jsonl')
    const fakeBin = writeMockDshAcpScript(dir, logPath)

    const events: AgentEventBody[] = []
    const modelUpdates: Array<{ current?: string; models: ModelOption[] }> = []

    const adapter = new DshEngineAdapter({
      binary: process.execPath,
      args: [fakeBin],
      homeDir: process.env.HOME,
    })

    const session = await adapter.openSession({
      sessionId: 'sess_dsh_1',
      cwd: dir,
      modelId: 'deepseek-v4-pro',
      reasoningEffort: 'max',
      browserMcp: {
        providerId: 'ego',
        providerName: 'Ego Browser',
        serverName: 'lework-browser',
        url: 'http://127.0.0.1:9999/mcp',
        token: 'tok',
      },
      emit: ev => events.push(ev),
      onModelsChanged: (current, models) => modelUpdates.push({ current, models }),
    })

    // Live grouped catalog should populate HostTaskInspector.getModelsForEngine('dsh')
    const inspector = new HostTaskInspector({ homeDir: process.env.HOME })
    const dshModels = await inspector.getModelsForEngine('dsh', [], 'authenticated')
    expect(dshModels.some(m => m.id === '["deepseek-account","deepseek-v4-pro"]')).toBe(true)
    expect(resolveDshWireModelValue('DeepSeek-V4-Pro', [
      { value: '["deepseek-account","deepseek-v4-pro"]', name: 'DeepSeek-V4-Pro' },
    ])).toBe('["deepseek-account","deepseek-v4-pro"]')

    // Switch reasoning effort live ('medium' maps to nearest lower 'low' on [off, low, high, max])
    await session.setEffort!('medium')

    const turnPromise = session.prompt('t1', '运行测试')
    await vi.waitFor(() => {
      expect(events.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const perm = events.find((e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested')!
    await session.respondPermission(perm.requestId, 'allow_once')
    await turnPromise
    await session.close()

    const rpcLog = fs
      .readFileSync(logPath, 'utf8')
      .trim()
      .split('\n')
      .map(line => JSON.parse(line) as { method: string; params?: Record<string, unknown>; result?: Record<string, unknown> })

    // Verify bare modelId 'deepseek-v4-pro' resolved to exact grouped tuple value
    expect(
      rpcLog.some(
        r =>
          r.method === 'session/set_config_option' &&
          r.params?.configId === 'model' &&
          r.params?.value === '["deepseek-account","deepseek-v4-pro"]',
      ),
    ).toBe(true)

    // Verify reasoning_effort synced initially ('max') and live ('medium' -> 'low')
    const effortValues = rpcLog
      .filter(r => r.method === 'session/set_config_option' && r.params?.configId === 'reasoning_effort')
      .map(r => r.params?.value)
    expect(effortValues).toEqual(['max', 'low'])

    // Verify HTTP MCP forwarded on session/new and session/close sent on close
    const newCall = rpcLog.find(r => r.method === 'session/new')
    expect(Array.isArray(newCall?.params?.mcpServers)).toBe(true)
    expect((newCall?.params?.mcpServers as Array<{ name: string }>)[0]?.name).toBe('lework-browser')
    expect(rpcLog.some(r => r.method === 'session/close')).toBe(true)

    expect(events.some(e => e.type === 'message.assistant.delta' && e.text.includes('DSH 真实执行完成'))).toBe(true)
    expect(events.filter(e => e.type === 'usage')).toEqual([
      { type: 'usage', inputTokens: 820, outputTokens: 210 },
    ])
  })

  it('parses DSH zstd history with mtime cache, model/effort, tool errors, todo/write plans, slash commands, and usage scanning', () => {
    const fakeHome = process.env.HOME!
    const sessDir = path.join(fakeHome, '.dsh', 'sessions', 'session-abc123')
    fs.mkdirSync(sessDir, { recursive: true })
    const now = Date.now()
    const records = [
      { type: 'session', version: 4, id: 'session-abc123', cwd: fakeHome, createdAt: now - 5_000, delegationDepth: 0, isSeeded: false },
      { type: 'permission/preset', time: now - 4_900, data: { preset: 'workspace-write' } },
      { type: 'approval/policy', time: now - 4_800, data: { policy: 'ask' } },
      { type: 'model/selection', time: now - 4_700, data: { provider: 'deepseek-account', model: 'DeepSeek-V4-Pro', reasoningEffort: 'max' } },
      { type: 'session/title', time: now - 4_600, data: { title: 'DSH 测试任务' } },
      { type: 'turn/start', time: now - 4_500, data: { turn: 1 } },
      { type: 'user/message', time: now - 4_400, data: { id: 'u1', source: { kind: 'user' }, content: [{ type: 'text', text: '检查构建' }] } },
      { type: 'todo/write', time: now - 4_300, data: { todos: [{ content: '跑单测', status: 'in_progress' }, { content: '修失败项', status: 'pending' }] } },
      { type: 'tool/call', time: now - 4_200, data: { callId: 'c1', name: 'bash', arguments: '{"command":"pnpm test"}' } },
      { type: 'tool/result', time: now - 4_100, data: { message: { toolCallId: 'c1', isError: true, content: [{ type: 'text', text: 'Test failed' }] } } },
      {
        type: 'assistant/message',
        time: now - 4_000,
        data: {
          message: { content: [{ type: 'text', text: '单测有 1 处失败。' }] },
          usage: { inputTokens: 1500, outputTokens: 300, cacheReadTokens: 500, totalTokens: 1800 },
        },
      },
      { type: 'turn/end', time: now - 3_900, data: { reason: { kind: 'completed' } } },
    ]
    const zstdPath = path.join(sessDir, 'session.v4.jsonl.zstd')
    fs.writeFileSync(zstdPath, zlib.zstdCompressSync(Buffer.from(records.map(r => JSON.stringify(r)).join('\n') + '\n')))

    // 1. Scan + mtime cache check
    const out1 = new Map<string, HostTranscriptEntry>()
    scanDshSessions(fakeHome, out1)
    const entry = out1.get('host:dsh:session-abc123')
    expect(entry?.meta).toMatchObject({
      engineId: 'dsh',
      title: 'DSH 测试任务',
      model: 'DeepSeek-V4-Pro',
      reasoningEffort: 'max',
      mode: 'acceptEdits',
    })

    // Second scan with unchanged mtime/size should hit cache without decompressing
    const spyDecompress = vi.spyOn(zlib, 'zstdDecompressSync')
    const out2 = new Map<string, HostTranscriptEntry>()
    scanDshSessions(fakeHome, out2)
    expect(out2.has('host:dsh:session-abc123')).toBe(true)
    expect(spyDecompress).not.toHaveBeenCalled()
    spyDecompress.mockRestore()

    // 2. Transcript replay checks (model, effort, plan.updated, failed tool, usage)
    const parsed = parseDshTranscript('host:dsh:session-abc123', zstdPath)
    expect(parsed.model).toBe('DeepSeek-V4-Pro')
    expect(parsed.reasoningEffort).toBe('max')
    expect(parsed.events.some(e => e.type === 'plan.updated' && e.entries.length === 2)).toBe(true)
    expect(parsed.events.some(e => e.type === 'tool.update' && e.toolCallId === 'c1' && e.status === 'failed')).toBe(true)
    expect(parsed.events.some(e => e.type === 'usage' && e.inputTokens === 1500 && e.outputTokens === 300)).toBe(true)

    // 3. Slash commands include DSH built-ins
    const cmds = discoverEngineSlashCommands('dsh', { homeDir: fakeHome, cwd: fakeHome })
    expect(cmds.map(c => c.name)).toEqual(expect.arrayContaining(['compact', 'goal', 'plan']))

    // 4. UsageService scans DSH zstd logs & supports host:dsh:* session usage
    const usageService = new UsageService({ cpaEndpoint: 'http://127.0.0.1:1', homeDir: fakeHome, memoTtlMs: 0 })
    const summary = usageService.getSummary({ days: 7 })
    const dshBreakdown = summary.byEngine.find(e => e.engineId === 'dsh')
    expect(dshBreakdown?.totalTokens).toBe(1800)
    expect(dshBreakdown?.requests).toBe(1)

    const sessionUsage = usageService.getSessionUsage('host:dsh:session-abc123')
    expect(sessionUsage.supported).toBe(true)
    expect(sessionUsage.totals.totalTokens).toBe(1800)
  })
})
