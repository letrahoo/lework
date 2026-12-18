import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { AgentEventBody, ModelOption, SlashCommandInfo } from '@lework/protocol'
import { PiEngineAdapter, toAnthropicMessageContent } from '../src/engines/pi-adapter.ts'
import { discoverEngineSlashCommands } from '../src/engines/slash-commands.ts'
import { ModelRegistry } from '../src/registry/model-registry.ts'
import type { HostTranscriptEntry } from '../src/storage/host-history/common.ts'
import { getCachedPiCatalog, setCachedPiCatalog } from '../src/storage/host-history/engine-settings.ts'
import { parsePiTranscript, scanPiSessions } from '../src/storage/host-history/pi-history.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

afterEach(() => {
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
  setCachedPiCatalog(null)
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

function writeMockPiRpcScript(dir: string, logFile: string): string {
  const bin = path.join(dir, 'mock-pi')
  fs.writeFileSync(
    bin,
    `#!/usr/bin/env node
const fs = require('node:fs')
if (process.argv.includes('--version')) {
  process.stdout.write('pi 0.65.0\\n')
  process.exit(0)
}
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
let buf = ''
let sessionId = 'pi_sess_001'
let pendingPromptDone = null
process.stdin.setEncoding('utf8')
process.stdin.on('data', chunk => {
  buf += chunk
  let nl
  while ((nl = buf.indexOf('\\n')) !== -1) {
    const line = buf.slice(0, nl).trim()
    buf = buf.slice(nl + 1)
    if (!line) continue
    const msg = JSON.parse(line)
    fs.appendFileSync(${JSON.stringify(logFile)}, JSON.stringify(msg) + '\\n')
    if (msg.type === 'get_state') {
      send({
        type: 'response',
        id: msg.id,
        command: 'get_state',
        success: true,
        data: {
          sessionId,
          sessionFile: '/tmp/' + sessionId + '.jsonl',
          model: { id: 'claude-sonnet-4-5', provider: 'anthropic', name: 'Claude Sonnet 4.5' },
          thinkingLevel: 'medium',
          isStreaming: false,
        },
      })
    } else if (msg.type === 'get_available_models') {
      send({
        type: 'response',
        id: msg.id,
        command: 'get_available_models',
        success: true,
        data: {
          models: [
            { id: 'claude-sonnet-4-5', name: 'Claude Sonnet 4.5', provider: 'anthropic', reasoning: true },
            { id: 'gpt-5-mini', name: 'GPT-5 Mini', provider: 'openai', reasoning: false },
          ],
        },
      })
    } else if (msg.type === 'get_commands') {
      send({
        type: 'response',
        id: msg.id,
        command: 'get_commands',
        success: true,
        data: {
          commands: [
            { name: 'review-pr', description: 'Review current pull request', source: 'prompt' },
          ],
        },
      })
    } else if (msg.type === 'set_model' || msg.type === 'set_thinking_level' || msg.type === 'compact' || msg.type === 'abort') {
      send({ type: 'response', id: msg.id, command: msg.type, success: true, data: {} })
    } else if (msg.type === 'get_fork_messages') {
      send({
        type: 'response',
        id: msg.id,
        command: 'get_fork_messages',
        success: true,
        data: { messages: [{ entryId: 'entry_u1', text: 'initial question' }] },
      })
    } else if (msg.type === 'fork') {
      sessionId = 'pi_sess_fork_002'
      send({
        type: 'response',
        id: msg.id,
        command: 'fork',
        success: true,
        data: { text: 'initial question', cancelled: false },
      })
    } else if (msg.type === 'prompt') {
      send({ type: 'response', id: msg.id, command: 'prompt', success: true })
      send({ type: 'agent_start' })
      if (msg.message === 'ask-ui') {
        send({ type: 'extension_ui_request', id: 'ui_notify', method: 'notify', message: 'FYI only' })
        send({
          type: 'extension_ui_request',
          id: 'ui_select_1',
          method: 'select',
          title: 'Choose deploy target',
          options: ['staging', 'prod'],
        })
        pendingPromptDone = () => {
          send({ type: 'message_update', assistantMessageEvent: { type: 'text_delta', delta: 'Selected!' } })
          send({ type: 'agent_end', messages: [] })
        }
      } else if (msg.message === 'wait-steer') {
        pendingPromptDone = () => {
          send({ type: 'message_update', assistantMessageEvent: { type: 'text_delta', delta: 'Steered OK' } })
          send({ type: 'agent_end', messages: [] })
        }
      } else {
        // Test U+2028 line separator inside text_delta to verify strict \\n framing!
        send({ type: 'message_update', assistantMessageEvent: { type: 'thinking_delta', delta: 'Let me check\\u2028files' } })
        send({ type: 'tool_execution_start', toolCallId: 'tc_edit_1', toolName: 'edit', args: { path: 'src/a.ts', oldText: 'a', newText: 'b' } })
        send({ type: 'tool_execution_end', toolCallId: 'tc_edit_1', toolName: 'edit', result: { content: [{ type: 'text', text: 'Updated src/a.ts' }] }, isError: false })
        send({ type: 'auto_compaction_start', reason: 'threshold' })
        send({ type: 'auto_compaction_end', result: { summary: 'Kept key state' }, aborted: false })
        send({ type: 'message_update', assistantMessageEvent: { type: 'text_delta', delta: 'Done!' } })
        send({
          type: 'turn_end',
          message: {
            role: 'assistant',
            usage: { input: 2400, output: 520, cacheRead: 1200, cacheWrite: 150, cost: { total: 0.018 } },
          },
        })
        send({ type: 'agent_end', messages: [] })
      }
    } else if (msg.type === 'steer') {
      send({ type: 'response', id: msg.id, command: 'steer', success: true })
      if (pendingPromptDone) {
        const fn = pendingPromptDone
        pendingPromptDone = null
        fn()
      }
    } else if (msg.type === 'extension_ui_response') {
      if (pendingPromptDone) {
        const fn = pendingPromptDone
        pendingPromptDone = null
        fn()
      }
    }
  }
})
`,
    { mode: 0o755 },
  )
  return bin
}

describe('Pi Dual-Mode: pi --mode rpc CLI adapter, embedded fixes, history & slash commands', () => {
  it('auto-detects pi CLI, streams thinking/tools/compaction/usage, handles extension_ui_request, steer, compact & fork', async () => {
    const dir = makeTmpDir('lework-pi-rpc-')
    const logFile = path.join(dir, 'pi-rpc-log.jsonl')
    const mockBin = writeMockPiRpcScript(dir, logFile)

    const adapter = new PiEngineAdapter('http://127.0.0.1:1', undefined, {
      binary: mockBin,
      mode: 'auto',
    })
    expect(adapter.kind).toBe('cli')
    expect(adapter.displayName).toBe('Pi')
    expect(adapter.capabilities()).toMatchObject({
      images: true,
      compact: true,
      fork: true,
      steer: true,
    })
    const status = await adapter.probe()
    expect(status).toMatchObject({ installed: true, ready: true, version: '0.65.0' })

    const events: AgentEventBody[] = []
    let linkedId = ''
    let seenModels: ModelOption[] = []
    let seenCommands: SlashCommandInfo[] = []

    const session = await adapter.openSession({
      sessionId: 'sess_pi_rpc_1',
      cwd: dir,
      modelId: 'claude-sonnet-4-5',
      reasoningEffort: 'minimal',
      emit: ev => events.push(ev),
      onNativeSessionLinked: id => {
        linkedId = id
      },
      onModelsChanged: (_cur, models) => {
        seenModels = models
      },
      onSlashCommandsChanged: cmds => {
        seenCommands = cmds
      },
    })

    expect(linkedId).toBe('pi_sess_001')
    expect(seenModels.map(m => m.id)).toEqual(['claude-sonnet-4-5', 'gpt-5-mini'])
    expect(seenCommands.map(c => c.name)).toContain('review-pr')
    expect(getCachedPiCatalog()?.find(m => m.id === 'gpt-5-mini')?.efforts).toEqual([])
    expect(getCachedPiCatalog()?.find(m => m.id === 'claude-sonnet-4-5')?.efforts).toContain('off')

    // 1. Standard turn with U+2028 thinking, edit tool, compaction, and rich usage
    await session.prompt('t1', 'update a.ts')
    expect(events.some(e => e.type === 'reasoning.delta' && e.text.includes('Let me check\u2028files'))).toBe(true)
    expect(events.some(e => e.type === 'tool.call' && e.title === 'edit' && e.kind === 'edit')).toBe(true)
    expect(events.some(e => e.type === 'tool.update' && e.toolCallId === 'tc_edit_1' && e.status === 'completed')).toBe(true)
    expect(events.some(e => e.type === 'tool.call' && e.title.includes('压缩上下文'))).toBe(true)
    expect(events.some(e => e.type === 'usage' && e.inputTokens === 2400 && e.cacheReadTokens === 1200 && e.costUsd === 0.018)).toBe(true)

    // 2. Interactive extension_ui_request (select)
    const uiTurn = session.prompt('t2', 'ask-ui')
    await new Promise(r => setTimeout(r, 80))
    const permEv = events.find(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> =>
        e.type === 'permission.requested' && e.title === 'Choose deploy target',
    )
    expect(permEv).toBeDefined()
    expect(permEv?.interactionKind).toBe('question')
    expect(permEv?.options.map(o => o.name)).toEqual(['staging', 'prod'])
    await session.respondPermission(permEv!.requestId, permEv!.options[1]!.id)
    await uiTurn

    // 3. Mid-turn steer
    const steerTurn = session.prompt('t3', 'wait-steer')
    await new Promise(r => setTimeout(r, 60))
    await session.steer?.('prioritize tests')
    await steerTurn

    // 4. Runtime model/effort/compact/fork controls
    await session.setModel?.('gpt-5-mini')
    await session.setEffort?.('off')
    await session.compact?.('keep schema')
    const forked = await session.fork?.()
    expect(forked).toEqual({ nativeSessionId: 'pi_sess_fork_002' })

    await session.close()

    const sent = fs.readFileSync(logFile, 'utf8').trim().split('\n').map(l => JSON.parse(l))
    expect(sent.some((m: { type: string; value?: string }) => m.type === 'extension_ui_response' && m.value === 'prod')).toBe(true)
    expect(sent.some((m: { type: string; message?: string }) => m.type === 'steer' && m.message === 'prioritize tests')).toBe(true)
    expect(sent.some((m: { type: string; provider?: string; modelId?: string }) => m.type === 'set_model' && m.provider === 'openai' && m.modelId === 'gpt-5-mini')).toBe(true)
    expect(sent.some((m: { type: string; level?: string }) => m.type === 'set_thinking_level' && m.level === 'off')).toBe(true)
    expect(sent.some((m: { type: string; customInstructions?: string }) => m.type === 'compact' && m.customInstructions === 'keep schema')).toBe(true)
  })

  it('fixes PiEmbeddedSession Anthropic image blocks, real HTTP errors, real usage, setMode/setEffort & compact', async () => {
    const dir = makeTmpDir('lework-pi-embedded-')
    const dataDir = makeTmpDir('lework-pi-reg-')
    vi.stubEnv('LEWORK_HOME', dataDir)

    // 1. Unit check Anthropic multimodal image block conversion
    const anthBlocks = toAnthropicMessageContent([
      { type: 'text', text: 'inspect image' },
      { type: 'image_url', image_url: { url: 'data:image/png;base64,iVBORw0KGgo=' } },
    ])
    expect(anthBlocks).toEqual([
      { type: 'text', text: 'inspect image' },
      { type: 'image', source: { type: 'base64', media_type: 'image/png', data: 'iVBORw0KGgo=' } },
    ])

    // 2. Embedded OpenAI path: setEffort + HTTP 400 fallback + real usage + real error surfacing + compact
    const calls: Array<{ body: Record<string, unknown> }> = []
    let callIdx = 0
    const mockFetch = vi.fn(async (_url: string, init?: RequestInit) => {
      const parsed = JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>
      calls.push({ body: parsed })
      callIdx++
      if (callIdx === 1) {
        // Simulate endpoint rejecting reasoning_effort with HTTP 400
        return new Response(JSON.stringify({ error: { message: 'unsupported param reasoning_effort' } }), {
          status: 400,
          headers: { 'content-type': 'application/json' },
        })
      }
      if (callIdx === 2) {
        return Response.json({
          choices: [{ message: { content: 'Embedded reply OK' } }],
          usage: { prompt_tokens: 321, completion_tokens: 88, prompt_tokens_details: { cached_tokens: 100 } },
        })
      }
      return new Response(JSON.stringify({ error: { message: 'Rate limit exceeded for key' } }), {
        status: 429,
        headers: { 'content-type': 'application/json' },
      })
    })
    vi.stubGlobal('fetch', mockFetch)

    const adapter = new PiEngineAdapter('http://127.0.0.1:8317', undefined, { mode: 'embedded' })
    expect(adapter.kind).toBe('embedded')
    const events: AgentEventBody[] = []
    let observedMode = ''
    const session = await adapter.openSession({
      sessionId: 'sess_pi_emb_1',
      cwd: dir,
      modelId: 'gpt-5-mini',
      emit: ev => events.push(ev),
      onModeChanged: m => {
        observedMode = m
      },
    })

    await session.setMode?.('plan')
    expect(observedMode).toBe('plan')
    await session.setEffort?.('high')
    await session.prompt('t1', 'hello')

    expect(calls[0]?.body.reasoning_effort).toBe('high')
    expect(calls[1]?.body.reasoning_effort).toBeUndefined()
    expect(events.some(e => e.type === 'usage' && e.inputTokens === 321 && e.outputTokens === 88 && e.cacheReadTokens === 100)).toBe(true)

    // Real HTTP 429 error surfaced cleanly instead of generic proxy message
    await session.prompt('t2', 'trigger rate limit')
    expect(events.some(e => e.type === 'error' && e.message.includes('HTTP 429') && e.message.includes('Rate limit exceeded'))).toBe(true)

    // Compact emits think tool call & completes
    await session.compact?.('keep errors')
    expect(events.some(e => e.type === 'tool.call' && e.title === '压缩上下文')).toBe(true)

    // 3. Embedded Anthropic-only provider sends native base64 image block
    const registry = new ModelRegistry('hub_test', 'http://127.0.0.1:1')
    const saved = await registry.upsertProvider({
      name: 'Anthropic Direct',
      baseUrl: 'http://127.0.0.1:9999',
      apiKey: 'sk-ant-test',
      wireApis: ['anthropic-messages'],
      enabledEngines: ['pi'],
      manualModels: ['claude-sonnet-4-5'],
    })
    const anthCalls: Array<Record<string, unknown>> = []
    vi.stubGlobal(
      'fetch',
      vi.fn(async (_url: string, init?: RequestInit) => {
        anthCalls.push(JSON.parse(String(init?.body ?? '{}')) as Record<string, unknown>)
        return Response.json({
          content: [{ type: 'text', text: 'Saw the PNG image' }],
          usage: { input_tokens: 500, output_tokens: 40, cache_read_input_tokens: 120 },
        })
      }),
    )
    const anthAdapter = new PiEngineAdapter('http://127.0.0.1:1', registry, { mode: 'embedded' })
    const anthEvents: AgentEventBody[] = []
    const anthSession = await anthAdapter.openSession({
      sessionId: 'sess_pi_anth',
      cwd: dir,
      providerId: saved.id,
      modelId: 'claude-sonnet-4-5',
      emit: ev => anthEvents.push(ev),
    })
    await anthSession.prompt('t_img', 'what is this?', [
      { mimeType: 'image/png', dataBase64: 'iVBORw0KGgo=', stagedPath: path.join(dir, 'img.png') },
    ])
    const sentMessages = anthCalls[0]?.messages as Array<{ role: string; content: unknown }>
    expect(Array.isArray(sentMessages[0]?.content)).toBe(true)
    expect(sentMessages[0]?.content).toEqual(
      expect.arrayContaining([
        expect.objectContaining({
          type: 'image',
          source: { type: 'base64', media_type: 'image/png', data: 'iVBORw0KGgo=' },
        }),
      ]),
    )
    expect(anthEvents.some(e => e.type === 'usage' && e.inputTokens === 500 && e.cacheReadTokens === 120)).toBe(true)
    await anthSession.close()
    await session.close()
  })

  it('scans and parses tree-structured ~/.pi/agent/sessions JSONL history and discovers Pi slash commands', () => {
    const fakeHome = makeTmpDir('lework-pi-hist-')
    const projectDir = makeTmpDir('lework-pi-proj-')
    const sessDir = path.join(fakeHome, '.pi', 'agent', 'sessions', '--proj--')
    fs.mkdirSync(sessDir, { recursive: true })
    const sessFile = path.join(sessDir, '2026-12-18_pi-tree-1.jsonl')
    const lines = [
      { type: 'session', version: 3, id: 'pi-tree-1', timestamp: '2026-12-18T08:00:00Z', cwd: projectDir },
      { type: 'model_change', id: 'e1', parentId: null, timestamp: '2026-12-18T08:00:01Z', provider: 'anthropic', modelId: 'claude-sonnet-4-5' },
      { type: 'thinking_level_change', id: 'e2', parentId: 'e1', timestamp: '2026-12-18T08:00:02Z', thinkingLevel: 'high' },
      { type: 'message', id: 'e3', parentId: 'e2', timestamp: '2026-12-18T08:00:03Z', message: { role: 'user', content: [{ type: 'text', text: '修复登录脚本' }] } },
      // Abandoned side branch (should NOT appear on active branch!)
      { type: 'message', id: 'e_dead', parentId: 'e3', timestamp: '2026-12-18T08:00:04Z', message: { role: 'assistant', content: [{ type: 'text', text: 'abandoned branch reply' }] } },
      // Active branch continues from e3
      {
        type: 'message',
        id: 'e4',
        parentId: 'e3',
        timestamp: '2026-12-18T08:00:05Z',
        message: {
          role: 'assistant',
          content: [
            { type: 'thinking', thinking: 'Checking auth module' },
            { type: 'toolCall', id: 'tc_1', name: 'edit', arguments: { path: 'auth.ts', oldText: 'old', newText: 'new' } },
          ],
          usage: { input: 900, output: 150, cacheRead: 200 },
        },
      },
      {
        type: 'message',
        id: 'e5',
        parentId: 'e4',
        timestamp: '2026-12-18T08:00:06Z',
        message: { role: 'toolResult', toolCallId: 'tc_1', toolName: 'edit', content: [{ type: 'text', text: 'Syntax error' }], isError: true },
      },
      { type: 'compaction', id: 'e6', parentId: 'e5', timestamp: '2026-12-18T08:00:07Z', summary: 'Compacted auth debugging' },
      { type: 'session_info', id: 'e7', parentId: 'e6', timestamp: '2026-12-18T08:00:08Z', name: '登录修复排查' },
    ]
    fs.writeFileSync(sessFile, lines.map(l => JSON.stringify(l)).join('\n') + '\n')

    const map = new Map<string, HostTranscriptEntry>()
    scanPiSessions(fakeHome, map)
    const entry = map.get('host:pi:pi-tree-1')
    expect(entry).toBeDefined()
    expect(entry?.meta).toMatchObject({
      engineId: 'pi',
      title: '登录修复排查',
      model: 'claude-sonnet-4-5',
      reasoningEffort: 'high',
    })

    const parsed = parsePiTranscript('host:pi:pi-tree-1', sessFile)
    expect(parsed.events.some(e => e.type === 'message.assistant.delta' && e.text.includes('abandoned'))).toBe(false)
    expect(parsed.events.some(e => e.type === 'reasoning.delta' && e.text === 'Checking auth module')).toBe(true)
    expect(parsed.events.some(e => e.type === 'tool.update' && e.toolCallId === 'tc_1' && e.status === 'failed')).toBe(true)
    expect(parsed.events.some(e => e.type === 'tool.call' && e.title === '压缩上下文')).toBe(true)
    expect(parsed.events.some(e => e.type === 'usage' && e.inputTokens === 900 && e.cacheReadTokens === 200)).toBe(true)

    // Slash commands discovery includes built-in /skills + /skill + project .agents/skills
    const projSkillDir = path.join(projectDir, '.agents', 'skills', 'deploy-check')
    fs.mkdirSync(projSkillDir, { recursive: true })
    fs.writeFileSync(path.join(projSkillDir, 'SKILL.md'), '---\ndescription: Check deployment readiness\n---\nbody')
    const cmds = discoverEngineSlashCommands('pi', { homeDir: fakeHome, cwd: projectDir })
    expect(cmds.map(c => c.name)).toEqual(expect.arrayContaining(['skills', 'skill', 'deploy-check']))
  })
})
