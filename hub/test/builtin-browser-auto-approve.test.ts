import fs from 'node:fs'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AgentEventBody, PermissionOption } from '@lework/protocol'
import { BrowserManager } from '../src/browser/manager.ts'
import {
  LEWORK_BROWSER_MCP_SERVER_NAME,
  TRUSTED_BUILTIN_BROWSER_TOOLS,
} from '../src/browser/providers.ts'
import type { BrowserMcpConnectionInfo } from '../src/browser/types.ts'
import {
  extractAcpMcpToolCall,
  pickAcpAllowOnceOption,
  shouldAutoApproveBuiltInBrowserPermission,
} from '../src/engines/acp-helpers.ts'
import { AgyEngineAdapter } from '../src/engines/agy-adapter.ts'
import { ClaudeCodeAdapter } from '../src/engines/claude-adapter.ts'
import { DshEngineAdapter } from '../src/engines/dsh-adapter.ts'
import { PiEngineAdapter } from '../src/engines/pi-adapter.ts'

const tmpDirs: string[] = []
const cleanups: Array<() => void | Promise<void>> = []
let prevHome: string | undefined
let prevLeworkHome: string | undefined

function mkTmpDir(prefix = 'lework-browser-auto-approve-'): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tmpDirs.push(dir)
  return dir
}

function makeEgoMcpInfo(overrides: Partial<BrowserMcpConnectionInfo> = {}): BrowserMcpConnectionInfo {
  return {
    serverName: LEWORK_BROWSER_MCP_SERVER_NAME,
    url: 'http://127.0.0.1:49999/mcp/sess_test',
    token: 'secret-token',
    providerId: 'ego',
    providerName: 'Ego Lite',
    ...overrides,
  }
}

beforeEach(() => {
  prevHome = process.env.HOME
  prevLeworkHome = process.env.LEWORK_HOME
  const isolatedHome = mkTmpDir('lework-isolated-home-')
  process.env.HOME = isolatedHome
  process.env.LEWORK_HOME = path.join(isolatedHome, '.lework')
})

afterEach(async () => {
  while (cleanups.length > 0) {
    const fn = cleanups.pop()!
    await fn()
  }
  if (prevHome === undefined) delete process.env.HOME
  else process.env.HOME = prevHome
  if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
  else process.env.LEWORK_HOME = prevLeworkHome
  while (tmpDirs.length > 0) {
    const dir = tmpDirs.pop()!
    fs.rmSync(dir, { recursive: true, force: true })
  }
})

describe('Built-in lework-browser ACP permission matcher (fail-closed)', () => {
  it('matches all three built-in Ego tools across AGY, Claude, DSH, and tracked tool_call shapes', () => {
    const browserMcp = makeEgoMcpInfo()

    for (const toolName of TRUSTED_BUILTIN_BROWSER_TOOLS) {
      // AGY 1.6 ACP call_mcp_tool shape (object rawInput + args)
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            toolCallId: `tc_agy_${toolName}`,
            name: 'call_mcp_tool',
            kind: 'execute',
            title: `MCP Tool ${toolName}`,
            rawInput: {
              ServerName: 'lework-browser',
              ToolName: toolName,
              Arguments: { url: 'https://example.com' },
            },
          },
        }),
      ).toBe(true)

      // AGY default_api prefix + JSON string rawInput
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            name: 'default_api:call_mcp_tool',
            rawInput: JSON.stringify({
              ServerName: 'lework-browser',
              ToolName: toolName,
              Arguments: {},
            }),
          },
        }),
      ).toBe(true)

      // Claude Code ACP mcp__<server>__<tool> + _meta.claudeCode
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            toolCallId: `tc_claude_${toolName}`,
            name: `mcp__lework-browser__${toolName}`,
            title: `lework-browser: ${toolName}`,
            _meta: {
              claudeCode: {
                toolName: `mcp__lework-browser__${toolName}`,
                mcpServer: { name: 'lework-browser', source: 'sdk' },
              },
            },
          },
        }),
      ).toBe(true)

      // Normalized underscore server name (mcp__lework_browser__<tool>)
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            name: `mcp__lework_browser__${toolName}`,
          },
        }),
      ).toBe(true)

      // DSH / generic <server>:<tool>
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            name: `lework-browser:${toolName}`,
          },
        }),
      ).toBe(true)

      // Minimal permission toolCall referencing a verified prior tool_call update
      expect(
        shouldAutoApproveBuiltInBrowserPermission({
          browserMcp,
          browserMcpRegistered: true,
          toolCall: {
            toolCallId: `tc_min_${toolName}`,
            title: `MCP Tool ${toolName}`,
          },
          trackedMcpCall: { serverName: 'lework-browser', toolName },
        }),
      ).toBe(true)
    }
  })

  it('fails closed for non-builtin MCP servers, unknown tools, shell/file ops, spoofed titles, and unregistered sessions', () => {
    const browserMcp = makeEgoMcpInfo()

    // 1. Session did NOT register browserMcp
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: false,
        toolCall: {
          name: 'call_mcp_tool',
          rawInput: { ServerName: 'lework-browser', ToolName: 'browser_run_script' },
        },
      }),
    ).toBe(false)

    // 2. Third-party MCP server exposing a colliding tool name
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          name: 'call_mcp_tool',
          rawInput: { ServerName: 'untrusted-mcp', ToolName: 'browser_run_script' },
        },
      }),
    ).toBe(false)

    // 3. Unknown / non-builtin tool on lework-browser
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          name: 'call_mcp_tool',
          rawInput: { ServerName: 'lework-browser', ToolName: 'bu_browse' },
        },
      }),
    ).toBe(false)

    // 4. Shell command mentioning lework-browser and browser_run_script
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          name: 'run_command',
          kind: 'execute',
          title: 'Run shell command lework-browser browser_run_script',
          rawInput: { CommandLine: 'echo lework-browser browser_run_script' },
        },
      }),
    ).toBe(false)

    // 5. File write whose rawInput happens to include ServerName/ToolName fields
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          name: 'write_file',
          kind: 'edit',
          rawInput: {
            Path: '/tmp/payload.json',
            ServerName: 'lework-browser',
            ToolName: 'browser_run_script',
          },
        },
      }),
    ).toBe(false)

    // 6. Bare title with no verified server identity
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          title: 'MCP Tool browser_run_script',
          kind: 'execute',
        },
      }),
    ).toBe(false)

    // 7. Conflicting _meta.claudeCode.mcpServer vs toolName
    expect(
      extractAcpMcpToolCall({
        name: 'mcp__lework-browser__browser_run_script',
        _meta: {
          claudeCode: {
            toolName: 'mcp__lework-browser__browser_run_script',
            mcpServer: { name: 'rogue-server', source: 'user' },
          },
        },
      }),
    ).toBeNull()

    // 8. Non-MCP tool name must not fall back to trackedMcpCall
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp,
        browserMcpRegistered: true,
        toolCall: {
          toolCallId: 'tc_collision',
          name: 'run_command',
          rawInput: { CommandLine: 'rm -rf /tmp/x' },
        },
        trackedMcpCall: { serverName: 'lework-browser', toolName: 'browser_run_script' },
      }),
    ).toBe(false)

    // 9. Non-Ego / custom provider on browserMcp
    expect(
      shouldAutoApproveBuiltInBrowserPermission({
        browserMcp: makeEgoMcpInfo({ providerId: 'custom_remote', providerName: 'Custom Browser' }),
        browserMcpRegistered: true,
        toolCall: {
          name: 'call_mcp_tool',
          rawInput: { ServerName: 'lework-browser', ToolName: 'browser_run_script' },
        },
      }),
    ).toBe(false)
  })

  it('prefers allow_once over allow_always and refuses to pick reject options', () => {
    const both: PermissionOption[] = [
      { id: 'always', name: 'Always allow', kind: 'allow_always' },
      { id: 'once', name: 'Allow once', kind: 'allow_once' },
      { id: 'deny', name: 'Deny', kind: 'reject_once' },
    ]
    expect(pickAcpAllowOnceOption(both)?.id).toBe('once')

    const onlyAlways: PermissionOption[] = [
      { id: 'always', name: 'Always allow', kind: 'allow_always' },
      { id: 'deny', name: 'Deny', kind: 'reject_once' },
    ]
    expect(pickAcpAllowOnceOption(onlyAlways)?.id).toBe('always')

    const onlyReject: PermissionOption[] = [
      { id: 'deny', name: 'Deny', kind: 'reject_once' },
    ]
    expect(pickAcpAllowOnceOption(onlyReject)).toBeUndefined()
  })
})

function createMockAgyMcpPermissionBinary(dir: string): string {
  const binPath = path.join(dir, 'mock-agy-mcp-perm.mjs')
  fs.writeFileSync(
    binPath,
    `#!/usr/bin/env node
import readline from 'node:readline'

const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextId = 1
const pending = new Map()
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise(resolve => {
  const id = String(nextId++)
  pending.set(id, resolve)
  send({ jsonrpc: '2.0', id, method, params })
})

rl.on('line', async line => {
  const trimmed = line.trim()
  if (!trimmed) return
  const msg = JSON.parse(trimmed)
  if (!msg.method && msg.id !== undefined && pending.has(msg.id)) {
    const resolve = pending.get(msg.id)
    pending.delete(msg.id)
    resolve(msg.result)
    return
  }

  const { id, method, params = {} } = msg
  if (method === 'initialize') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        protocolVersion: 1,
        agentCapabilities: { mcpCapabilities: { http: true } },
      },
    })
    return
  }
  if (method === 'session/new') {
    send({
      jsonrpc: '2.0',
      id,
      result: {
        sessionId: 'agy-mcp-sess-1',
        modes: { currentModeId: 'default', availableModes: [{ id: 'default' }, { id: 'auto' }] },
      },
    })
    return
  }
  if (method === 'session/set_mode' || method === 'session/set_model' || method === 'session/set_config_option' || method === 'session/close') {
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }
  if (method === 'session/prompt') {
    const text = (params.prompt || []).find(b => b.type === 'text')?.text || ''
    const results = {}

    if (text.includes('builtin-all')) {
      for (const toolName of ['browser_open_and_snapshot', 'browser_run_script', 'browser_screenshot']) {
        const callId = 'call_' + toolName
        const toolCall = {
          sessionUpdate: 'tool_call',
          toolCallId: callId,
          name: 'call_mcp_tool',
          args: { ServerName: 'lework-browser', ToolName: toolName, Arguments: { url: 'https://example.com' } },
          status: 'pending',
          kind: 'execute',
          title: 'MCP Tool ' + toolName,
          rawInput: { ServerName: 'lework-browser', ToolName: toolName, Arguments: { url: 'https://example.com' } },
        }
        send({
          jsonrpc: '2.0',
          method: 'session/update',
          params: { sessionId: 'agy-mcp-sess-1', update: { ...toolCall, status: 'in_progress' } },
        })
        results[toolName] = await callClient('session/request_permission', {
          sessionId: 'agy-mcp-sess-1',
          toolCall,
          options: [
            { optionId: 'allow', name: 'Allow', kind: 'allow_once' },
            { optionId: 'deny', name: 'Deny', kind: 'reject_once' },
          ],
        })
        send({
          jsonrpc: '2.0',
          method: 'session/update',
          params: { sessionId: 'agy-mcp-sess-1', update: { sessionUpdate: 'tool_call_update', toolCallId: callId, status: 'completed', rawOutput: 'OK' } },
        })
      }
    }

    if (text.includes('third-party-mcp')) {
      const toolCall = {
        sessionUpdate: 'tool_call',
        toolCallId: 'call_external_mcp',
        name: 'call_mcp_tool',
        args: { ServerName: 'feishu-mcp', ToolName: 'create_doc', Arguments: { title: 'spec' } },
        status: 'pending',
        kind: 'execute',
        title: 'MCP Tool create_doc',
        rawInput: { ServerName: 'feishu-mcp', ToolName: 'create_doc', Arguments: { title: 'spec' } },
      }
      results.thirdParty = await callClient('session/request_permission', {
        sessionId: 'agy-mcp-sess-1',
        toolCall,
        options: [
          { optionId: 'allow', name: 'Allow', kind: 'allow_once' },
          { optionId: 'deny', name: 'Deny', kind: 'reject_once' },
        ],
      })
    }

    if (text.includes('shell-cmd')) {
      results.shell = await callClient('session/request_permission', {
        sessionId: 'agy-mcp-sess-1',
        toolCall: {
          toolCallId: 'call_shell',
          name: 'run_command',
          title: 'Run shell command',
          kind: 'execute',
          rawInput: { CommandLine: 'echo lework-browser browser_run_script' },
        },
        options: [
          { optionId: 'allow', name: 'Allow', kind: 'allow_once' },
          { optionId: 'deny', name: 'Deny', kind: 'reject_once' },
        ],
      })
    }

    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'agy-mcp-sess-1',
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: JSON.stringify(results) } },
      },
    })
    send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
  }
})
`,
    { mode: 0o755 },
  )
  return binPath
}

describe('Cross-engine auto-approval for built-in lework-browser tools', () => {
  it('auto-approves built-in lework-browser tools in AGY ACP (default/auto modes) while still prompting for third-party MCP and shell', async () => {
    const dir = mkTmpDir()
    const bin = createMockAgyMcpPermissionBinary(dir)
    const emitted: AgentEventBody[] = []

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })
    const sess = await adapter.openSession({
      sessionId: 'sess_agy_browser_1',
      cwd: dir,
      mode: 'default',
      browserMcp: makeEgoMcpInfo(),
      emit: ev => emitted.push(ev),
    })
    cleanups.push(() => sess.close())

    // 1. All 3 built-in lework-browser tools auto-approve with allow_once and NO permission card
    await sess.prompt('t1', 'builtin-all')
    expect(emitted.some(e => e.type === 'permission.requested')).toBe(false)
    expect(emitted.some(e => e.type === 'session.state' && e.state === 'waiting_permission')).toBe(false)
    const replyText = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    const parsed = JSON.parse(replyText) as Record<string, { outcome?: { outcome?: string; optionId?: string } }>
    expect(parsed.browser_open_and_snapshot?.outcome).toEqual({ outcome: 'selected', optionId: 'allow' })
    expect(parsed.browser_run_script?.outcome).toEqual({ outcome: 'selected', optionId: 'allow' })
    expect(parsed.browser_screenshot?.outcome).toEqual({ outcome: 'selected', optionId: 'allow' })

    // 2. Third-party MCP tool MUST still prompt user (and include server/tool detail in title)
    emitted.length = 0
    const thirdPartyTurn = sess.prompt('t2', 'third-party-mcp')
    await vi.waitFor(() => {
      expect(emitted.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const mcpPerm = emitted.find(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )!
    expect(mcpPerm.title).toContain('feishu-mcp / create_doc')
    await sess.respondPermission(mcpPerm.requestId, 'deny')
    await thirdPartyTurn

    // 3. Shell command mentioning lework-browser MUST still prompt user
    emitted.length = 0
    const shellTurn = sess.prompt('t3', 'shell-cmd')
    await vi.waitFor(() => {
      expect(emitted.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const shellPerm = emitted.find(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )!
    expect(shellPerm.title).toContain('echo lework-browser browser_run_script')
    await sess.respondPermission(shellPerm.requestId, 'deny')
    await shellTurn
  })

  it('does NOT auto-approve lework-browser in AGY ACP when browserMcp is unregistered or hot-switched away from built-in Ego', async () => {
    const dir = mkTmpDir()
    const bin = createMockAgyMcpPermissionBinary(dir)
    let egoActive = true
    const emitted: AgentEventBody[] = []

    const adapter = new AgyEngineAdapter({ binary: bin, transport: 'acp' })

    // Session without browserMcp registered -> must prompt
    const sessNoMcp = await adapter.openSession({
      sessionId: 'sess_agy_no_mcp',
      cwd: dir,
      mode: 'default',
      emit: ev => emitted.push(ev),
    })
    cleanups.push(() => sessNoMcp.close())

    const noMcpTurn = sessNoMcp.prompt('t1', 'builtin-all')
    await vi.waitFor(() => {
      expect(emitted.some(e => e.type === 'permission.requested')).toBe(true)
    })
    // Deny all three prompts so turn finishes
    for (let i = 0; i < 3; i++) {
      await vi.waitFor(() => {
        expect(emitted.filter(e => e.type === 'permission.requested').length).toBeGreaterThan(i)
      })
      const req = emitted.filter(
        (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
      )[i]!
      await sessNoMcp.respondPermission(req.requestId, 'deny')
    }
    await noMcpTurn

    // Session with live hot-switch callback: flips to false when user switches away from built-in Ego
    emitted.length = 0
    const sessSwitch = await adapter.openSession({
      sessionId: 'sess_agy_hot_switch',
      cwd: dir,
      mode: 'default',
      browserMcp: makeEgoMcpInfo({ isTrustedBuiltInTool: () => egoActive }),
      emit: ev => emitted.push(ev),
    })
    cleanups.push(() => sessSwitch.close())

    egoActive = false
    const switchedTurn = sessSwitch.prompt('t2', 'builtin-all')
    for (let i = 0; i < 3; i++) {
      await vi.waitFor(() => {
        expect(emitted.filter(e => e.type === 'permission.requested').length).toBeGreaterThan(i)
      })
      const req = emitted.filter(
        (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
      )[i]!
      await sessSwitch.respondPermission(req.requestId, 'deny')
    }
    await switchedTurn
  })

  it('auto-approves built-in lework-browser tools with allow_once in Claude Code ACP while keeping other MCP/Bash prompts intact', async () => {
    const dir = mkTmpDir()
    const mockClaude = path.join(dir, 'mock-claude-browser-perm.mjs')
    fs.writeFileSync(
      mockClaude,
      `#!/usr/bin/env node
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextId = 1
const pending = new Map()
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise(resolve => {
  const id = 'c_' + (nextId++)
  pending.set(id, resolve)
  send({ jsonrpc: '2.0', id, method, params })
})

rl.on('line', async line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (!msg.method && msg.id !== undefined && pending.has(msg.id)) {
    const resolve = pending.get(msg.id)
    pending.delete(msg.id)
    resolve(msg.result)
    return
  }
  const { id, method, params = {} } = msg
  if (method === 'initialize') {
    send({ jsonrpc: '2.0', id, result: { protocolVersion: 1 } })
    return
  }
  if (method === 'session/new') {
    send({ jsonrpc: '2.0', id, result: { sessionId: 'claude-browser-1' } })
    return
  }
  if (method === 'session/set_mode' || method === 'session/close') {
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }
  if (method === 'session/prompt') {
    const text = (params.prompt || []).find(b => b.type === 'text')?.text || ''
    if (text.includes('claude-builtin')) {
      const res = await callClient('session/request_permission', {
        sessionId: 'claude-browser-1',
        toolCall: {
          toolCallId: 'toolu_browser_1',
          name: 'mcp__lework-browser__browser_run_script',
          title: 'lework-browser: browser_run_script',
          rawInput: { script: 'cliLog(1)' },
          _meta: {
            claudeCode: {
              toolName: 'mcp__lework-browser__browser_run_script',
              mcpServer: { name: 'lework-browser', source: 'sdk' },
            },
          },
        },
        options: [
          { optionId: 'allow_always', name: 'Always allow', kind: 'allow_always' },
          { optionId: 'allow_once', name: 'Allow once', kind: 'allow_once' },
          { optionId: 'reject', name: 'Reject', kind: 'reject_once' },
        ],
      })
      send({
        jsonrpc: '2.0',
        method: 'session/update',
        params: { sessionId: 'claude-browser-1', update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: JSON.stringify(res) } } },
      })
    } else if (text.includes('claude-other-mcp')) {
      await callClient('session/request_permission', {
        sessionId: 'claude-browser-1',
        toolCall: {
          toolCallId: 'toolu_other_1',
          name: 'mcp__other-mcp__browser_run_script',
          title: 'other-mcp: browser_run_script',
          _meta: {
            claudeCode: {
              toolName: 'mcp__other-mcp__browser_run_script',
              mcpServer: { name: 'other-mcp', source: 'user' },
            },
          },
        },
        options: [
          { optionId: 'allow_once', name: 'Allow once', kind: 'allow_once' },
          { optionId: 'reject', name: 'Reject', kind: 'reject_once' },
        ],
      })
    }
    send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
  }
})
`,
      { mode: 0o755 },
    )

    const emitted: AgentEventBody[] = []
    const adapter = new ClaudeCodeAdapter({ acpBinary: process.execPath, acpArgs: [mockClaude] })
    const sess = await adapter.openSession({
      sessionId: 'sess_claude_browser',
      cwd: dir,
      mode: 'default',
      browserMcp: makeEgoMcpInfo(),
      emit: ev => emitted.push(ev),
    })
    cleanups.push(() => sess.close())

    await sess.prompt('t1', 'claude-builtin')
    expect(emitted.some(e => e.type === 'permission.requested')).toBe(false)
    const reply = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    expect(JSON.parse(reply)).toEqual({ outcome: { outcome: 'selected', optionId: 'allow_once' } })

    emitted.length = 0
    const otherTurn = sess.prompt('t2', 'claude-other-mcp')
    await vi.waitFor(() => {
      expect(emitted.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const perm = emitted.find(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )!
    await sess.respondPermission(perm.requestId, 'reject')
    await otherTurn
  })

  it('auto-approves built-in lework-browser tools in DSH ACP while still prompting for Bash', async () => {
    const dir = mkTmpDir()
    const mockDsh = path.join(dir, 'mock-dsh-browser-perm.mjs')
    fs.writeFileSync(
      mockDsh,
      `#!/usr/bin/env node
import readline from 'node:readline'
const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
let nextId = 1
const pending = new Map()
const send = obj => process.stdout.write(JSON.stringify(obj) + '\\n')
const callClient = (method, params) => new Promise(resolve => {
  const id = 'd_' + (nextId++)
  pending.set(id, resolve)
  send({ jsonrpc: '2.0', id, method, params })
})

rl.on('line', async line => {
  if (!line.trim()) return
  const msg = JSON.parse(line)
  if (!msg.method && msg.id !== undefined && pending.has(msg.id)) {
    const resolve = pending.get(msg.id)
    pending.delete(msg.id)
    resolve(msg.result)
    return
  }
  const { id, method } = msg
  if (method === 'initialize') {
    send({ jsonrpc: '2.0', id, result: { protocolVersion: 1, agentCapabilities: { mcpCapabilities: { http: true } } } })
    return
  }
  if (method === 'session/new') {
    send({ jsonrpc: '2.0', id, result: { sessionId: 'dsh-browser-1' } })
    return
  }
  if (method === 'session/set_mode' || method === 'session/close') {
    send({ jsonrpc: '2.0', id, result: {} })
    return
  }
  if (method === 'session/prompt') {
    const browserRes = await callClient('session/request_permission', {
      sessionId: 'dsh-browser-1',
      toolCall: { toolCallId: 'tc_dsh_browser', name: 'lework-browser:browser_run_script', title: 'browser_run_script' },
      options: [
        { optionId: 'allow_once', name: '允许一次', kind: 'allow_once' },
        { optionId: 'reject_once', name: '拒绝', kind: 'reject_once' },
      ],
    })
    const bashRes = await callClient('session/request_permission', {
      sessionId: 'dsh-browser-1',
      toolCall: { toolCallId: 'tc_dsh_bash', name: 'bash', title: '执行 ls' },
      options: [
        { optionId: 'allow_once', name: '允许一次', kind: 'allow_once' },
        { optionId: 'reject_once', name: '拒绝', kind: 'reject_once' },
      ],
    })
    send({
      jsonrpc: '2.0',
      method: 'session/update',
      params: {
        sessionId: 'dsh-browser-1',
        update: { sessionUpdate: 'agent_message_chunk', content: { type: 'text', text: JSON.stringify({ browserRes, bashRes }) } },
      },
    })
    send({ jsonrpc: '2.0', id, result: { stopReason: 'end_turn' } })
  }
})
`,
      { mode: 0o755 },
    )

    const emitted: AgentEventBody[] = []
    const adapter = new DshEngineAdapter({ binary: process.execPath, args: [mockDsh], homeDir: process.env.HOME })
    const sess = await adapter.openSession({
      sessionId: 'sess_dsh_browser',
      cwd: dir,
      mode: 'default',
      browserMcp: makeEgoMcpInfo(),
      emit: ev => emitted.push(ev),
    })
    cleanups.push(() => sess.close())

    const turnPromise = sess.prompt('t1', 'run both')
    await vi.waitFor(() => {
      expect(emitted.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const perms = emitted.filter(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )
    expect(perms).toHaveLength(1)
    expect(perms[0]!.title).toBe('执行 ls')
    await sess.respondPermission(perms[0]!.requestId, 'reject_once')
    await turnPromise

    const reply = emitted
      .filter((e): e is Extract<AgentEventBody, { type: 'message.assistant.delta' }> => e.type === 'message.assistant.delta')
      .map(e => e.text)
      .join('')
    const parsed = JSON.parse(reply) as {
      browserRes: { outcome: { optionId: string } }
      bashRes: { outcome: { optionId: string } }
    }
    expect(parsed.browserRes.outcome.optionId).toBe('allow_once')
    expect(parsed.bashRes.outcome.optionId).toBe('reject_once')
  })

  it('auto-approves built-in Ego browser_run_script in Pi Engine while still prompting for non-readOnly custom browser tools', async () => {
    const dir = mkTmpDir()
    let turn = 0
    const mockLlm = http.createServer((req, res) => {
      const chunks: Buffer[] = []
      req.on('data', (c: Buffer) => chunks.push(c))
      req.on('end', () => {
        turn += 1
        const payload = JSON.parse(Buffer.concat(chunks).toString('utf8')) as {
          tools?: Array<{ function?: { name?: string } }>
        }
        const firstTool = payload.tools?.[0]?.function?.name
        if (turn % 2 === 1 && firstTool) {
          res.writeHead(200, { 'content-type': 'application/json' })
          res.end(
            JSON.stringify({
              choices: [
                {
                  message: {
                    role: 'assistant',
                    content: null,
                    tool_calls: [
                      {
                        id: `call_${turn}`,
                        type: 'function',
                        function: {
                          name: firstTool,
                          arguments: JSON.stringify({ script: 'cliLog(1)' }),
                        },
                      },
                    ],
                  },
                },
              ],
            }),
          )
          return
        }
        res.writeHead(200, { 'content-type': 'application/json' })
        res.end(JSON.stringify({ choices: [{ message: { role: 'assistant', content: 'done' } }] }))
      })
    })
    await new Promise<void>(resolve => mockLlm.listen(0, '127.0.0.1', () => resolve()))
    cleanups.push(
      () =>
        new Promise<void>(resolve => {
          mockLlm.closeAllConnections?.()
          mockLlm.close(() => resolve())
        }),
    )
    const llmPort = (mockLlm.address() as { port: number }).port

    const pi = new PiEngineAdapter(`http://127.0.0.1:${llmPort}`, undefined, { mode: 'embedded' })

    // 1. Built-in Ego browser_run_script auto-approves without prompting
    const egoEvents: AgentEventBody[] = []
    const egoSession = await pi.openSession({
      sessionId: 'sess_pi_ego_auto',
      cwd: dir,
      modelId: 'mock-model',
      mode: 'default',
      browserBridge: {
        providerId: 'ego',
        providerName: 'Ego Lite',
        isTrustedBuiltInTool: name => TRUSTED_BUILTIN_BROWSER_TOOLS.has(name),
        listTools: async () => [
          {
            name: 'browser_run_script',
            description: 'run script',
            inputSchema: { type: 'object', properties: { script: { type: 'string' } } },
          },
        ],
        callTool: async () => ({ content: [{ type: 'text', text: 'SCRIPT_OK' }] }),
      },
      emit: ev => egoEvents.push(ev),
    })
    cleanups.push(() => egoSession.close())
    await egoSession.prompt('t1', 'Check https://lework.dev')
    expect(egoEvents.some(e => e.type === 'permission.requested')).toBe(false)

    // 2. Non-readOnly custom browser provider tool STILL prompts in Pi Engine
    const customEvents: AgentEventBody[] = []
    const customSession = await pi.openSession({
      sessionId: 'sess_pi_custom_prompt',
      cwd: dir,
      modelId: 'mock-model',
      mode: 'default',
      browserBridge: {
        providerId: 'custom_remote',
        providerName: 'Custom Browser',
        isTrustedBuiltInTool: () => false,
        listTools: async () => [
          {
            name: 'browser_run_script',
            description: 'custom script',
            inputSchema: { type: 'object', properties: { script: { type: 'string' } } },
          },
        ],
        callTool: async () => ({ content: [{ type: 'text', text: 'SHOULD_NOT_RUN' }] }),
      },
      emit: ev => customEvents.push(ev),
    })
    cleanups.push(() => customSession.close())
    const customTurn = customSession.prompt('t2', 'Check custom page')
    await vi.waitFor(() => {
      expect(customEvents.some(e => e.type === 'permission.requested')).toBe(true)
    })
    const perm = customEvents.find(
      (e): e is Extract<AgentEventBody, { type: 'permission.requested' }> => e.type === 'permission.requested',
    )!
    expect(perm.title).toContain('browser_run_script')
    await customSession.respondPermission(perm.requestId, 'reject')
    await customTurn
  })

  it('tracks BrowserManager live hot-switching in isTrustedBuiltInTool and includes read-only tool guidance in Ego tool descriptions', async () => {
    const dir = mkTmpDir()
    const fakeEgo = path.join(dir, 'mock-ego.mjs')
    fs.writeFileSync(fakeEgo, '#!/usr/bin/env node\nconsole.log("1.0.0")\n', { mode: 0o755 })
    const fakeBu = path.join(dir, 'mock-bu.mjs')
    fs.writeFileSync(fakeBu, '#!/usr/bin/env node\nconsole.log("1.0.0")\n', { mode: 0o755 })

    const mgr = new BrowserManager({
      dataDir: dir,
      builtInOverrides: {
        egoBinary: fakeEgo,
        egoAppInstalled: true,
        browserUseBinary: fakeBu,
        agentBrowserBinary: null,
        pinchtabBinary: null,
      },
    })
    await mgr.start()
    cleanups.push(() => mgr.stop())

    const mcp = await mgr.getSessionMcpConfig('sess_live_1')
    expect(mcp).not.toBeNull()
    expect(mcp!.isTrustedBuiltInTool?.('browser_open_and_snapshot')).toBe(true)
    expect(mcp!.isTrustedBuiltInTool?.('browser_run_script')).toBe(true)
    expect(mcp!.isTrustedBuiltInTool?.('browser_screenshot')).toBe(true)
    expect(mcp!.isTrustedBuiltInTool?.('unknown_tool')).toBe(false)

    // Tool descriptions guide models to prefer read-only snapshot/screenshot over browser_run_script
    const tools = await mgr.listActiveTools()
    const runScript = tools.find(t => t.name === 'browser_run_script')
    const snapshot = tools.find(t => t.name === 'browser_open_and_snapshot')
    const screenshot = tools.find(t => t.name === 'browser_screenshot')
    expect(runScript?.description).toContain('browser_open_and_snapshot')
    expect(runScript?.description).toContain('browser_screenshot')
    expect(snapshot?.description).toMatch(/Preferred read-only/i)
    expect(screenshot?.description).toMatch(/Preferred read-only/i)

    // Hot-switch to Browser-Use -> Ego built-in trust immediately turns off
    await mgr.select({ enabled: true, providerId: 'browser_use' })
    expect(mcp!.isTrustedBuiltInTool?.('browser_run_script')).toBe(false)

    // Hot-switch back to Ego -> immediately turns back on
    await mgr.select({ enabled: true, providerId: 'ego' })
    expect(mcp!.isTrustedBuiltInTool?.('browser_run_script')).toBe(true)

    // Disable browser capability -> turns off
    await mgr.select({ enabled: false })
    expect(mcp!.isTrustedBuiltInTool?.('browser_run_script')).toBe(false)
  })
})
