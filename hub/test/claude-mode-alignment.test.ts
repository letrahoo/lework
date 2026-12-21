import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import type { SessionMode } from '@lework/protocol'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { normalizeHostMode, readClaudeLocalSettings } from '../src/storage/host-history/engine-settings.ts'

const tmpDirs: string[] = []
let prevHome: string | undefined
let prevLeworkHome: string | undefined
let prevClaudeConfigDir: string | undefined

function mkTmpDir(prefix = 'lework-claude-mode-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  prevClaudeConfigDir = process.env.CLAUDE_CONFIG_DIR
  const isolatedHome = mkTmpDir('lework-claude-mode-home-')
  process.env.HOME = isolatedHome
  process.env.LEWORK_HOME = path.join(isolatedHome, '.lework')
  delete process.env.CLAUDE_CONFIG_DIR
})

afterEach(() => {
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  if (prevClaudeConfigDir === undefined) delete process.env.CLAUDE_CONFIG_DIR
  else process.env.CLAUDE_CONFIG_DIR = prevClaudeConfigDir
  while (tmpDirs.length > 0) {
    const dir = tmpDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

function writeClaudeSettings(settings: Record<string, unknown>): string {
  const home = mkTmpDir()
  const claudeDir = path.join(home, '.claude')
  fs.mkdirSync(claudeDir, { recursive: true })
  fs.writeFileSync(path.join(claudeDir, 'settings.json'), JSON.stringify(settings), 'utf8')
  return home
}

function writeMockClaudeModeAcp(
  dir: string,
  behavior: 'downgrade-auto' | 'reject-bypass',
): string {
  const scriptPath = path.join(dir, `mock-claude-${behavior}.mjs`)
  fs.writeFileSync(
    scriptPath,
    `#!/usr/bin/env node
import readline from 'node:readline'
const behavior = ${JSON.stringify(behavior)}
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')

rl.on('line', line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (msg.method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { sessionCapabilities: { close: {} } },
      },
    })
    return
  }
  if (msg.method === 'session/new') {
    send({
      jsonrpc: '2.0',
      id: msg.id,
      result: {
        sessionId: 'claude-mode-test-1',
        modes: { currentModeId: 'default', availableModes: [{ id: 'default' }, { id: 'plan' }, { id: 'auto' }] },
        configOptions: [
          {
            id: 'mode',
            name: 'Mode',
            category: 'mode',
            type: 'select',
            currentValue: 'default',
            options: [
              { value: 'default', name: 'Manual' },
              { value: 'acceptEdits', name: 'Accept edits' },
              { value: 'plan', name: 'Plan' },
            ],
          },
        ],
      },
    })
    return
  }
  if (msg.method === 'session/set_mode') {
    if (behavior === 'downgrade-auto' && msg.params?.modeId === 'auto') {
      // Mirrors claude-agent-acp downgrading auto -> acceptEdits on unsupported models.
      send({
        jsonrpc: '2.0',
        method: 'session/update',
        params: {
          sessionId: msg.params.sessionId,
          update: { sessionUpdate: 'current_mode_update', currentModeId: 'acceptEdits' },
        },
      })
      send({ jsonrpc: '2.0', id: msg.id, result: {} })
      return
    }
    if (behavior === 'reject-bypass' && msg.params?.modeId === 'bypassPermissions') {
      send({
        jsonrpc: '2.0',
        id: msg.id,
        error: { code: -32602, message: 'Mode bypassPermissions is not available in this session' },
      })
      return
    }
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
    return
  }
  if (msg.method === 'session/close' || msg.method === 'session/set_config_option' || msg.method === 'session/set_model') {
    send({ jsonrpc: '2.0', id: msg.id, result: {} })
  }
})
`,
    { mode: 0o755 },
  )
  return scriptPath
}

describe('Claude Code permission mode alignment', () => {
  it('maps dontAsk safely to default instead of bypassPermissions and handles manual alias', () => {
    expect(normalizeHostMode('dontAsk')).toBe('default')
    expect(normalizeHostMode('dontask')).toBe('default')
    expect(normalizeHostMode('manual')).toBe('default')
    expect(normalizeHostMode('bypassPermissions')).toBe('bypassPermissions')

    const dontAskHome = writeClaudeSettings({ permissions: { defaultMode: 'dontAsk' } })
    expect(readClaudeLocalSettings(dontAskHome).defaultMode).toBe('default')

    const manualHome = writeClaudeSettings({ permissions: { defaultMode: 'manual' } })
    expect(readClaudeLocalSettings(manualHome).defaultMode).toBe('default')
  })

  it('defaults to auto when unset, exposes the 4 curated Claude modes, and respects disable flags', () => {
    const emptyHome = mkTmpDir()
    const defaultCfg = new HostTaskInspector({ homeDir: emptyHome }).getEngineHostDefaults('claude')
    expect(defaultCfg.defaultMode).toBe('auto')
    expect(defaultCfg.supportedModes).toEqual(['auto', 'default', 'plan', 'bypassPermissions'])

    // Top-level disableAutoMode clamps unset/auto defaultMode and removes auto from supportedModes.
    const noAutoTop = writeClaudeSettings({ disableAutoMode: 'disable' })
    const noAutoTopDefaults = new HostTaskInspector({ homeDir: noAutoTop }).getEngineHostDefaults('claude')
    expect(noAutoTopDefaults.defaultMode).toBe('default')
    expect(noAutoTopDefaults.supportedModes).toEqual(['default', 'plan', 'bypassPermissions'])

    // permissions.disableAutoMode also clamps explicit auto defaultMode.
    const noAutoNested = writeClaudeSettings({
      permissions: { defaultMode: 'auto', disableAutoMode: 'disable' },
    })
    const noAutoNestedDefaults = new HostTaskInspector({ homeDir: noAutoNested }).getEngineHostDefaults('claude')
    expect(noAutoNestedDefaults.defaultMode).toBe('default')
    expect(noAutoNestedDefaults.supportedModes).toEqual(['default', 'plan', 'bypassPermissions'])

    // permissions.disableBypassPermissionsMode removes bypassPermissions and clamps bypass defaultMode.
    const noBypass = writeClaudeSettings({
      permissions: { defaultMode: 'bypassPermissions', disableBypassPermissionsMode: 'disable' },
    })
    const noBypassDefaults = new HostTaskInspector({ homeDir: noBypass }).getEngineHostDefaults('claude')
    expect(noBypassDefaults.defaultMode).toBe('default')
    expect(noBypassDefaults.supportedModes).toEqual(['auto', 'default', 'plan'])
  })

  it('propagates initial ACP auto -> acceptEdits fallback and rejected initial mode clamps via onModeChanged', async () => {
    const dir = mkTmpDir()

    // Case 1: ACP downgrades initial `auto` to `acceptEdits` via current_mode_update during session/set_mode.
    const downgradeBin = writeMockClaudeModeAcp(dir, 'downgrade-auto')
    const downgradedChanges: SessionMode[] = []
    const downgradeAdapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [downgradeBin] })
    const s1 = await downgradeAdapter.openSession({
      sessionId: 'sess_claude_downgrade',
      cwd: dir,
      mode: 'auto',
      emit: () => {},
      onModeChanged: mode => downgradedChanges.push(mode),
    })
    expect(downgradedChanges).toEqual(['acceptEdits'])
    await s1.close()

    // Case 2: ACP rejects initial `bypassPermissions`; adapter clamps back to reported `default` and notifies Hub.
    const rejectBin = writeMockClaudeModeAcp(dir, 'reject-bypass')
    const clampedChanges: SessionMode[] = []
    const rejectAdapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [rejectBin] })
    const s2 = await rejectAdapter.openSession({
      sessionId: 'sess_claude_reject_bypass',
      cwd: dir,
      mode: 'bypassPermissions',
      emit: () => {},
      onModeChanged: mode => clampedChanges.push(mode),
    })
    expect(clampedChanges).toEqual(['default'])

    // Live setMode rejection throws without silently accepting the unavailable mode.
    await expect(s2.setMode!('bypassPermissions')).rejects.toThrow(/not available/)
    await s2.close()
  })
})
