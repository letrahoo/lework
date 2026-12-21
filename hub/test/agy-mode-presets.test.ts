import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { AgentEventBody, SessionMode } from '@lework/protocol'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { normalizeHostMode, readAgyLocalSettings } from '../src/storage/host-history/engine-settings.ts'

const tmpDirs: string[] = []
let prevHome: string | undefined
let prevLeworkHome: string | undefined

function mkTmpDir(prefix = 'lework-agy-presets-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  const isolatedHome = mkTmpDir('lework-agy-presets-home-')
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

describe('AGY official 3-preset alignment (Auto / Request review / Turbo)', () => {
  it('advertises only auto, default, and bypassPermissions in HostTaskInspector AGY defaults', () => {
    const home = mkTmpDir()
    const inspector = new HostTaskInspector({ homeDir: home })
    const defaults = inspector.getEngineHostDefaults('agy')

    expect(defaults.defaultMode).toBe('auto')
    expect(defaults.supportedModes).toEqual(['auto', 'default', 'bypassPermissions'])
  })

  it('parses AGY CLI 1.6 agentMode, toolPermission, permissionPreset, and hyphenated modes safely', () => {
    expect(normalizeHostMode('accept-edits')).toBe('acceptEdits')
    expect(normalizeHostMode('request-review')).toBe('default')
    expect(normalizeHostMode('turbo')).toBe('bypassPermissions')

    const writeSettings = (obj: Record<string, unknown>) => {
      const home = mkTmpDir()
      const dir = path.join(home, '.gemini', 'antigravity-cli')
      fs.mkdirSync(dir, { recursive: true })
      fs.writeFileSync(path.join(dir, 'settings.json'), JSON.stringify(obj), 'utf8')
      return readAgyLocalSettings(home)
    }

    // Explicit empty agentMode means user picked Default (Request review) in AGY 1.6 `/config`.
    expect(writeSettings({ agentMode: '' }).defaultMode).toBe('default')
    expect(writeSettings({ agentMode: 'auto' }).defaultMode).toBe('auto')
    // Restrictive legacy CLI modes never escalate to auto.
    expect(writeSettings({ agentMode: 'accept-edits' }).defaultMode).toBe('default')
    expect(writeSettings({ agentMode: 'plan' }).defaultMode).toBe('default')
    // `toolPermission: "strict"` overrides `agentMode: "auto"`.
    expect(writeSettings({ agentMode: 'auto', toolPermission: 'strict' }).defaultMode).toBe('default')
    // Official App/remote preset strings map cleanly.
    expect(writeSettings({ permissionPreset: 'turbo' }).defaultMode).toBe('bypassPermissions')
    expect(writeSettings({ permissionPreset: 'request-review' }).defaultMode).toBe('default')
    expect(writeSettings({ permissions: { defaultMode: 'always-proceed' } }).defaultMode).toBe('bypassPermissions')
  })

  it('keeps bypassPermissions (Turbo) intact when ACP emits current_mode_update "auto" during setMode', async () => {
    const dir = mkTmpDir()
    const bin = path.join(dir, 'mock-agy-acp-turbo-race.mjs')
    fs.writeFileSync(
      bin,
      `#!/usr/bin/env node
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let pendingReq = new Map()
let nextId = 1
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise(resolve => {
  const id = 'srv_' + (nextId++)
  pendingReq.set(id, resolve)
  send({ jsonrpc: '2.0', id, method, params })
})

rl.on('line', async line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (!msg.method && msg.id !== undefined && pendingReq.has(msg.id)) {
    const resolve = pendingReq.get(msg.id)
    pendingReq.delete(msg.id)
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
        sessionId: 'agy-turbo-race-1',
        modes: { currentModeId: 'default', availableModes: [{ id: 'default' }, { id: 'auto' }] },
      },
    })
    return
  }
  if (msg.method === 'session/set_mode') {
    // Emit current_mode_update BEFORE returning the RPC response (mirrors real agy acp).
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-turbo-race-1',
        update: { sessionUpdate: 'current_mode_update', currentModeId: msg.params.modeId },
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
      sessionId: 'agy-turbo-race-1',
      toolCall: { toolCallId: 'tc_1', title: 'Run shell command', kind: 'execute', rawInput: { CommandLine: 'npm test' } },
      options: [
        { optionId: 'allow', name: 'Allow once', kind: 'allow_once' },
        { optionId: 'deny', name: 'Deny', kind: 'reject_once' },
      ],
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-turbo-race-1',
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: 'OUT=' + JSON.stringify(permRes) } },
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
      sessionId: 'sess_agy_turbo_race',
      cwd: dir,
      mode: 'default',
      emit: ev => emitted.push(ev),
      onModeChanged: m => modeChanges.push(m),
    })

    await sess.setMode!('bypassPermissions')
    // The in-flight `current_mode_update: "auto"` MUST NOT emit `onModeChanged('auto')` or clear Turbo!
    expect(modeChanges).toEqual([])

    await sess.prompt('turn_1', 'run command')
    expect(emitted.some(e => e.type === 'permission.requested')).toBe(false)
    const reply = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    expect(reply).toContain('"optionId":"allow"')

    await sess.close()
  })
})
