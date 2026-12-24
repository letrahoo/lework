import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import { ErrorCode, type AgentEventBody, type EngineCapabilities, type SessionMode } from '@lework/protocol'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { HubRpcError } from '../src/security/path-guard.ts'
import { SessionManager } from '../src/session-manager.ts'

const tmpDirs: string[] = []
let prevHome: string | undefined
let prevLeworkHome: string | undefined

function mkTmpDir(prefix = 'lework-agy-mode-resilience-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  const isolatedHome = mkTmpDir('lework-agy-mode-home-')
  process.env.HOME = isolatedHome
  process.env.LEWORK_HOME = path.join(isolatedHome, '.lework')
})

afterEach(() => {
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  while (tmpDirs.length > 0) {
    const dir = tmpDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('AGY mode switch resilience & Hub session pref integrity', () => {
  it('falls back bypassPermissions (Turbo) to accept-edits when AGY ACP lacks auto mode and surfaces InvalidParams for auto', async () => {
    const dir = mkTmpDir()
    const bin = path.join(dir, 'mock-agy-no-auto.mjs')
    fs.writeFileSync(
      bin,
      `#!/usr/bin/env node
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const pending = new Map()
let nextId = 1
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise(resolve => {
  const id = 'srv_' + (nextId++)
  pending.set(id, resolve)
  send({ jsonrpc: '2.0', id, method, params })
})
const setModes = []
let currentMode = 'default'
const modeOptions = [
  { value: 'default', name: 'Default' },
  { value: 'accept-edits', name: 'Accept edits' },
  { value: 'plan', name: 'Plan' },
]
rl.on('line', async line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (!msg.method && msg.id !== undefined && pending.has(msg.id)) {
    const resolve = pending.get(msg.id)
    pending.delete(msg.id)
    resolve(msg.result)
    return
  }
  if (msg.method === 'initialize') {
    send({ jsonrpc: '2.0', id: msg.id, result: { protocolVersion: 1 } })
    return
  }
  if (msg.method === 'session/new') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        sessionId: 'agy-no-auto-1',
        modes: {
          currentModeId: 'default',
          availableModes: [{ id: 'default' }, { id: 'accept-edits' }, { id: 'plan' }],
        },
        configOptions: [
          { id: 'mode', currentValue: 'default', options: modeOptions },
        ],
      },
    })
    return
  }
  if (msg.method === 'session/set_mode') {
    setModes.push(msg.params.modeId)
    if (msg.params.modeId === 'auto') {
      send({
        jsonrpc: '2.0',
        id: msg.id,
        error: {
          code: -32602,
          message: 'Auto mode is not available: it needs the OS terminal sandbox and may not be rolled out to you yet',
        },
      })
      return
    }
    currentMode = msg.params.modeId
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-no-auto-1',
        update: { sessionUpdate: 'current_mode_update', currentModeId: currentMode },
      },
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-no-auto-1',
        update: {
          sessionUpdate: 'config_option_update',
          configOptions: [{ id: 'mode', currentValue: currentMode, options: modeOptions }],
        },
      },
    })
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
    return
  }
  if (msg.method === 'session/set_model' || msg.method === 'session/set_config_option' || msg.method === 'session/close') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
    return
  }
  if (msg.method === 'session/prompt') {
    const permRes = await callClient('session/request_permission', {
      sessionId: 'agy-no-auto-1',
      toolCall: { toolCallId: 'tc_1', title: 'Run shell command', kind: 'execute', rawInput: { CommandLine: 'ls' } },
      options: [
        { optionId: 'allow', name: 'Allow once', kind: 'allow_once' },
        { optionId: 'deny', name: 'Deny', kind: 'reject_once' },
      ],
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-no-auto-1',
        update: {
          sessionUpdate: 'agent_message_chunk',
          content: { type: 'text', text: JSON.stringify({ permRes, setModes }) },
        },
      },
    })
    send({ jsonrpc: '2.0', id: msg.id, result: { stopReason: 'end_turn' } })
  }
})
`,
      { mode: 0o755 },
    )

    const emitted: AgentEventBody[] = []
    const modeChanges: SessionMode[] = []
    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_no_auto',
      cwd: dir,
      mode: 'default',
      emit: ev => emitted.push(ev),
      onModeChanged: m => modeChanges.push(m),
    })

    // Switching to `auto` on host AGY without OS terminal sandbox fails with clear InvalidParams (not raw -32603).
    await expect(sess.setMode!('auto')).rejects.toSatisfy(
      (err: unknown) =>
        err instanceof HubRpcError &&
        err.code === ErrorCode.InvalidParams &&
        err.message.includes('暂不支持自动模式'),
    )

    // Switching to `bypassPermissions` (Turbo) succeeds via `accept-edits`, does NOT clobber mode, and auto-approves.
    await sess.setMode!('bypassPermissions')
    expect(modeChanges).toEqual([])
    await sess.prompt('t1', 'run ls')
    expect(emitted.some(e => e.type === 'permission.requested')).toBe(false)
    const reply = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    const parsed = JSON.parse(reply) as { permRes: { outcome: { optionId: string } }; setModes: string[] }
    expect(parsed.permRes.outcome.optionId).toBe('allow')
    expect(parsed.setModes).toContain('accept-edits')

    await sess.close()
  })

  it('does not persist failed preferredMode or call redundant setEffort during mode-only session.setModel', async () => {
    const workDir = mkTmpDir('lework-sm-mode-fail-')
    const dataDir = process.env.LEWORK_HOME!
    const effortCalls: string[] = []
    const modeCalls: SessionMode[] = []
    let rejectAuto = true

    const fakeAdapter: EngineAdapter = {
      id: 'fake-agy',
      displayName: 'Fake AGY',
      kind: 'cli',
      engineFamily: 'agy',
      probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
      capabilities: (): EngineCapabilities => ({
        permissions: true,
        images: true,
        modelSwitch: true,
        modes: true,
        history: false,
        cancel: true,
        compact: false,
        fork: false,
        requiresWorkspace: true,
      }),
      listModels: () => [{ id: 'model-1', name: 'Model 1', efforts: ['low', 'high'], defaultEffort: 'high' }],
      openSession: async (init: EngineSessionInit): Promise<EngineSession> => ({
        sessionId: init.sessionId,
        cwd: init.cwd,
        isAlive: () => true,
        prompt: async () => {},
        cancel: async () => {},
        respondPermission: async () => {},
        setModel: async () => {},
        setEffort: async effort => {
          effortCalls.push(effort)
        },
        setMode: async mode => {
          modeCalls.push(mode)
          if (rejectAuto && mode === 'auto') {
            throw new HubRpcError(ErrorCode.InvalidParams, 'Auto mode unavailable')
          }
        },
        close: async () => {},
      }),
    }

    const sm = new SessionManager([workDir], [fakeAdapter], {
      onEvent: () => {},
      onSessionUpdated: () => {},
    })

    const created = await sm.createSession({
      engineId: 'fake-agy',
      cwd: workDir,
      modelId: 'model-1',
      reasoningEffort: 'high',
      mode: 'default',
    })

    // Mode-only change via setModel must NOT call setEffort when effort is unchanged,
    // and when setMode rejects it must NOT persist `preferredMode: 'auto'` to session-meta.json.
    await expect(
      sm.setModel(created.id, 'model-1', { reasoningEffort: 'high', mode: 'auto' }),
    ).rejects.toThrow('Auto mode unavailable')
    expect(effortCalls).toEqual([])
    expect(modeCalls).toEqual(['auto'])

    const metaPath = path.join(dataDir, 'session-meta.json')
    const persistedAfterFail = fs.existsSync(metaPath)
      ? (JSON.parse(fs.readFileSync(metaPath, 'utf8')) as { records?: Record<string, { preferredMode?: string }> })
      : {}
    expect(persistedAfterFail.records?.[created.id]?.preferredMode).not.toBe('auto')
    expect(sm.getSessionMeta(created.id)?.mode).toBe('default')

    // Direct setMode failure also leaves session-meta.json unpolluted.
    await expect(sm.setMode(created.id, 'auto')).rejects.toThrow('Auto mode unavailable')
    const persistedAfterDirectFail = fs.existsSync(metaPath)
      ? (JSON.parse(fs.readFileSync(metaPath, 'utf8')) as { records?: Record<string, { preferredMode?: string }> })
      : {}
    expect(persistedAfterDirectFail.records?.[created.id]?.preferredMode).not.toBe('auto')

    // Once setMode succeeds, preferredMode IS persisted cleanly.
    rejectAuto = false
    const updated = await sm.setModel(created.id, 'model-1', { reasoningEffort: 'high', mode: 'auto' })
    expect(updated.mode).toBe('auto')
    expect(effortCalls).toEqual([])
    const persistedAfterOk = JSON.parse(fs.readFileSync(metaPath, 'utf8')) as {
      records?: Record<string, { preferredMode?: string }>
    }
    expect(persistedAfterOk.records?.[created.id]?.preferredMode).toBe('auto')

    await sm.closeAll()
  })
})
