import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { AgentEventBody, EngineCapabilities, EngineInfo } from '@lework/protocol'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { CodexEngineAdapter } from '../src/engines/codex-adapter.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'

const tmpDirs: string[] = []
function makeTmpDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

afterEach(() => {
  while (tmpDirs.length > 0) {
    fs.rmSync(tmpDirs.pop()!, { recursive: true, force: true })
  }
})

describe('Cross-engine runtime controls: compact, fork, steer, and multi-workspace', () => {
  it('wires Codex thread/compact/start, thread/fork, and multi-workspace writableRoots', async () => {
    const dir = makeTmpDir('lework-codex-controls-')
    const extraDir = makeTmpDir('lework-codex-extra-')
    const logFile = path.join(dir, 'rpc-log.jsonl')
    const mockBin = path.join(dir, 'mock-codex.mjs')
    fs.writeFileSync(
      mockBin,
      `#!/usr/bin/env node
import fs from 'node:fs'
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
rl.on('line', line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.method) fs.appendFileSync(${JSON.stringify(logFile)}, JSON.stringify({ method: msg.method, params: msg.params }) + '\\n')
  if (msg.method === 'initialize') {
    send({ jsonrpc: '2.0', id: msg.id, result: { userAgent: 'mock-codex' } })
  } else if (msg.method === 'thread/start') {
    send({ jsonrpc: '2.0', id: msg.id, result: { thread: { id: 'thr_root' } } })
  } else if (msg.method === 'turn/start') {
    send({ jsonrpc: '2.0', id: msg.id, result: { turn: { id: 'turn_1' } } })
    send({ jsonrpc: '2.0', method: 'turn/completed', params: { threadId: 'thr_root', turn: { id: 'turn_1', status: 'completed' } } })
  } else if (msg.method === 'thread/compact/start') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
  } else if (msg.method === 'thread/fork') {
    send({ jsonrpc: '2.0', id: msg.id, result: { thread: { id: 'thr_forked_1' } } })
  }
})
`,
      { mode: 0o755 },
    )

    const adapter = new CodexEngineAdapter({ binary: process.execPath, args: [mockBin] })
    expect(adapter.capabilities()).toMatchObject({ compact: true, fork: true, steer: true })

    const events: AgentEventBody[] = []
    const session = await adapter.openSession({
      sessionId: 'sess_codex_ctrl',
      cwd: dir,
      additionalWorkspaces: [extraDir],
      mode: 'auto',
      emit: ev => events.push(ev),
    })

    await session.prompt('t1', 'check extra repo')
    await session.compact?.()
    const forked = await session.fork?.()
    await session.close()

    expect(forked).toEqual({ nativeSessionId: 'thr_forked_1' })
    const calls = fs.readFileSync(logFile, 'utf8').trim().split('\n').map(l => JSON.parse(l))
    const turnStart = calls.find((c: { method: string }) => c.method === 'turn/start')
    expect(turnStart.params.sandboxPolicy).toEqual({
      type: 'workspaceWrite',
      writableRoots: [dir, extraDir],
    })
    expect(calls.some((c: { method: string; params: { threadId: string } }) =>
      c.method === 'thread/compact/start' && c.params.threadId === 'thr_root')).toBe(true)
    expect(calls.some((c: { method: string; params: { threadId: string } }) =>
      c.method === 'thread/fork' && c.params.threadId === 'thr_root')).toBe(true)
  })

  it('wires Claude ACP additionalDirectories, _session/steering, session/fork, and compact', async () => {
    const dir = makeTmpDir('lework-claude-controls-')
    const extraDir = makeTmpDir('lework-claude-extra-')
    const logFile = path.join(dir, 'claude-rpc.jsonl')
    const mockBin = path.join(dir, 'mock-claude-acp.mjs')
    fs.writeFileSync(
      mockBin,
      `#!/usr/bin/env node
import fs from 'node:fs'
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
let pendingPromptId = null
rl.on('line', line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.method) fs.appendFileSync(${JSON.stringify(logFile)}, JSON.stringify({ method: msg.method, params: msg.params }) + '\\n')
  if (msg.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: {
          loadSession: true,
          sessionCapabilities: { fork: {}, additionalDirectories: {}, close: {} },
        },
        _meta: { steering: { supported: true } },
      },
    })
  } else if (msg.method === 'session/new') {
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'claude_root_1' } })
  } else if (msg.method === 'session/fork') {
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'claude_fork_1' } })
  } else if (msg.method === 'session/close') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
  } else if (msg.method === 'session/prompt') {
    const text = msg.params?.prompt?.[0]?.text ?? ''
    if (text === 'hold-open') {
      pendingPromptId = msg.id
    } else {
      send({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn' } })
    }
  } else if (msg.method === '_session/steering') {
    send({ jsonrpc: '2.0', id: msg.id, result: { outcome: 'injected' } })
    if (pendingPromptId !== null) {
      const id = pendingPromptId
      pendingPromptId = null
      send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
    }
  }
})
`,
      { mode: 0o755 },
    )

    const adapter = new ClaudeCodeAdapter({ acpBinary: mockBin })
    expect(adapter.capabilities()).toMatchObject({ compact: true, fork: true, steer: true })

    const session = await adapter.openSession({
      sessionId: 'sess_claude_ctrl',
      cwd: dir,
      additionalWorkspaces: [extraDir],
      emit: () => {},
    })

    const turnPromise = session.prompt('t1', 'hold-open')
    // Wait briefly for prompt RPC to be in-flight
    await new Promise(r => setTimeout(r, 80))
    await session.steer?.('switch to plan B')
    await turnPromise

    await session.compact?.('keep tests')
    const forked = await session.fork?.()
    await session.close()

    expect(forked).toEqual({ nativeSessionId: 'claude_fork_1' })
    const calls = fs.readFileSync(logFile, 'utf8').trim().split('\n').map(l => JSON.parse(l))
    const newCall = calls.find((c: { method: string }) => c.method === 'session/new')
    expect(newCall.params.additionalDirectories).toEqual([extraDir])
    expect(calls.some((c: { method: string; params: { prompt: Array<{ text: string }> } }) =>
      c.method === '_session/steering' && c.params.prompt[0]?.text === 'switch to plan B')).toBe(true)
    expect(calls.some((c: { method: string; params: { prompt: Array<{ text: string }> } }) =>
      c.method === 'session/prompt' && c.params.prompt[0]?.text === '/compact keep tests')).toBe(true)
  })

  it('wires AGY ACP --add-dir, additionalDirectories, and session/fork', async () => {
    const dir = makeTmpDir('lework-agy-controls-')
    const extraDir = makeTmpDir('lework-agy-extra-')
    const logFile = path.join(dir, 'agy-rpc.jsonl')
    const mockBin = path.join(dir, 'mock-agy-acp.mjs')
    fs.writeFileSync(
      mockBin,
      `#!/usr/bin/env node
import fs from 'node:fs'
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
rl.on('line', line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.method) fs.appendFileSync(${JSON.stringify(logFile)}, JSON.stringify({ method: msg.method, params: msg.params }) + '\\n')
  if (msg.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: {
          loadSession: true,
          sessionCapabilities: { fork: {}, additionalDirectories: {} },
        },
      },
    })
  } else if (msg.method === 'session/new') {
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'agy_root_1' } })
  } else if (msg.method === 'session/fork') {
    send({ jsonrpc: '2.0', id: msg.id, result: { sessionId: 'agy_fork_1' } })
  } else if (msg.method === 'session/close' || msg.method?.startsWith('session/set_')) {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
  }
})
`,
      { mode: 0o755 },
    )

    const adapter = new AgyEngineAdapter({ binary: process.execPath, args: [mockBin], transport: 'acp' })
    expect(adapter.capabilities()).toMatchObject({ compact: true, fork: true })

    const session = await adapter.openSession({
      sessionId: 'sess_agy_ctrl',
      cwd: dir,
      additionalWorkspaces: [extraDir],
      emit: () => {},
    })
    const forked = await session.fork?.()
    await session.close()

    expect(forked).toEqual({ nativeSessionId: 'agy_fork_1' })
    const calls = fs.readFileSync(logFile, 'utf8').trim().split('\n').map(l => JSON.parse(l))
    const newCall = calls.find((c: { method: string }) => c.method === 'session/new')
    expect(newCall.params.additionalDirectories).toEqual([extraDir])
  })

  it('orchestrates compactSession, forkSession, setMode, setEffort, and additionalWorkspaces in SessionManager', async () => {
    const dir = makeTmpDir('lework-sm-controls-')
    const extraDir = makeTmpDir('lework-sm-extra-')
    const openedInits: EngineSessionInit[] = []
    const compactArgs: Array<string | undefined> = []
    const modeChanges: string[] = []
    const effortChanges: string[] = []

    const fakeAdapter: EngineAdapter = {
      id: 'codex',
      displayName: 'Fake Codex',
      kind: 'server',
      async probe() {
        return { installed: true, ready: true, authStatus: 'authenticated' }
      },
      capabilities(): EngineCapabilities {
        return {
          permissions: true,
          images: true,
          modelSwitch: true,
          modes: true,
          history: true,
          cancel: true,
          compact: true,
          fork: true,
          steer: true,
        }
      },
      async openSession(init): Promise<EngineSession> {
        openedInits.push(init)
        init.onNativeSessionLinked?.(init.resumeNativeId ?? `native_${openedInits.length}`)
        return {
          sessionId: init.sessionId,
          cwd: init.cwd,
          async prompt(turnId, text) {
            init.emit({ type: 'message.assistant.delta', messageId: `m_${turnId}`, text: `echo:${text}` })
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
            init.emit({ type: 'session.state', state: 'idle' })
          },
          async compact(instructions) {
            compactArgs.push(instructions)
          },
          async fork() {
            return { nativeSessionId: 'native_forked_99' }
          },
          async setMode(mode) {
            modeChanges.push(mode)
          },
          async setEffort(effort) {
            effortChanges.push(effort)
          },
          async cancel() {},
          async respondPermission() {},
          async close() {},
        }
      },
    }

    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = makeTmpDir('lework-sm-data-')
    const sm = new SessionManager(
      [dir, extraDir],
      [fakeAdapter],
      {
        onEvent: () => {},
        onSessionUpdated: () => {},
      },
    )

    try {
      const parent = await sm.createSession({
        engineId: 'codex',
        cwd: dir,
        workspaces: [dir, extraDir],
        title: '主任务',
        modelId: 'gpt-5.4',
        reasoningEffort: 'medium',
        mode: 'auto',
      })
      expect(openedInits[0]?.additionalWorkspaces).toEqual([fs.realpathSync(extraDir)])

      const modeUpdated = await sm.setMode(parent.id, 'plan')
      expect(modeUpdated.mode).toBe('plan')
      expect(modeChanges).toEqual(['plan'])

      const effortUpdated = await sm.setEffort(parent.id, 'off')
      expect(effortUpdated.reasoningEffort).toBe('off')
      expect(effortChanges).toEqual(['off'])

      await sm.compactSession(parent.id, '保留接口变更')
      expect(compactArgs).toEqual(['保留接口变更'])

      const forked = await sm.forkSession(parent.id)
      expect(forked.id).not.toBe(parent.id)
      expect(forked.title).toBe('主任务（分支）')
      expect(forked.mode).toBe('plan')
      expect(forked.reasoningEffort).toBe('off')
      expect(openedInits[1]?.resumeNativeId).toBe('native_forked_99')
      expect(openedInits[1]?.additionalWorkspaces).toEqual([fs.realpathSync(extraDir)])
    } finally {
      await sm.closeAll()
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })
})
