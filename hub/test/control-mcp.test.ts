import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { EngineCapabilities, EngineStatus } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import {
  LEWORK_CONTROL_MCP_SERVER_NAME,
  TRUSTED_READONLY_CONTROL_TOOLS,
  summarizeSessionTranscript,
} from '../src/control-mcp/index.ts'
import {
  buildBuiltInHttpMcpServers,
  shouldAutoApproveBuiltInControlPermission,
} from '../src/engines/acp-helpers.ts'
import {
  CODEX_CONTROL_MCP_TOKEN_ENV,
  buildCodexLaunchArgs,
} from '../src/engines/codex-adapter.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

async function callMcpHttp(
  url: string,
  token: string,
  body: Record<string, unknown>,
  extraHeaders: Record<string, string> = {},
): Promise<{ status: number; json: any }> {
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      authorization: `Bearer ${token}`,
      ...extraHeaders,
    },
    body: JSON.stringify(body),
  })
  const json = await res.json().catch(() => null)
  return { status: res.status, json }
}

function parseToolJson(mcpResponse: any): any {
  const text = mcpResponse?.result?.content?.[0]?.text
  return typeof text === 'string' ? JSON.parse(text) : null
}

class ControlledMockAdapter implements EngineAdapter {
  readonly id: string
  readonly displayName: string
  readonly kind = 'cli' as const
  readonly openedInits = new Map<string, EngineSessionInit>()
  readonly receivedPrompts = new Map<string, string[]>()
  readonly cancelledSessions: string[] = []
  private readonly pendingResolvers = new Map<string, (reply: string) => void>()
  autoFinishDelayMs = 10
  holdManual = false

  constructor(id = 'claude', displayName = 'Claude Mock') {
    this.id = id
    this.displayName = displayName
  }

  async probe(): Promise<EngineStatus> {
    return { installed: true, ready: true, authStatus: 'authenticated' }
  }

  capabilities(): EngineCapabilities {
    return {
      permissions: true,
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
    }
  }

  completePending(sessionId: string, reply: string): void {
    const fn = this.pendingResolvers.get(sessionId)
    if (fn) {
      this.pendingResolvers.delete(sessionId)
      fn(reply)
    }
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    this.openedInits.set(init.sessionId, init)
    const adapter = this
    return {
      sessionId: init.sessionId,
      cwd: init.cwd,
      async prompt(turnId: string, text: string) {
        const list = adapter.receivedPrompts.get(init.sessionId) ?? []
        list.push(text)
        adapter.receivedPrompts.set(init.sessionId, list)
        init.emit({ type: 'session.state', state: 'running' })

        const finish = (replyText: string) => {
          const msgId = `msg_${crypto.randomBytes(4).toString('hex')}`
          init.emit({ type: 'message.assistant.delta', messageId: msgId, text: replyText.slice(0, 12) })
          init.emit({ type: 'message.assistant.delta', messageId: msgId, text: replyText.slice(12) })
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        }

        if (adapter.holdManual) {
          await new Promise<void>(resolve => {
            adapter.pendingResolvers.set(init.sessionId, reply => {
              finish(reply)
              resolve()
            })
          })
          return
        }

        await new Promise(r => setTimeout(r, adapter.autoFinishDelayMs))
        finish(`Completed: ${text.slice(0, 80)}`)
      },
      async cancel() {
        adapter.cancelledSessions.push(init.sessionId)
        const resolver = adapter.pendingResolvers.get(init.sessionId)
        if (resolver) {
          adapter.pendingResolvers.delete(init.sessionId)
          init.emit({ type: 'session.state', state: 'idle' })
        }
      },
      async respondPermission() {},
      async close() {},
    }
  }
}

async function waitUntil(pred: () => boolean, timeoutMs = 3000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (pred()) return
    await new Promise(r => setTimeout(r, 15))
  }
  throw new Error('Timed out waiting for condition')
}

describe('Lework Control Plane MCP (self-looping orchestration)', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  function setupIsolatedHub(adapters: EngineAdapter[]) {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-control-mcp-')))
    const leworkHome = path.join(tmpDir, 'home')
    const workspace = path.join(tmpDir, 'workspace')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })

    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const config = loadOrCreateConfig()
    config.port = 0
    config.workspaceRoots = [workspace]
    config.projects = [workspace]
    const server = new HubServer({
      config,
      adapters,
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'auto'),
      topicDataDir: path.join(tmpDir, 'topics'),
      browserDataDir: path.join(tmpDir, 'browser'),
    })
    cleanups.push(() => server.stop())
    return { server, workspace, tmpDir }
  }

  it('exposes authenticated loopback Streamable HTTP MCP, enforces owner-only isolation, and runs spawn -> wait -> read -> topic brief E2E', async () => {
    const adapter = new ControlledMockAdapter('claude', 'Claude Mock')
    const { server, workspace, tmpDir } = setupIsolatedHub([adapter])
    await server.start()

    // 1. Owner session receives controlMcp + controlBridge; restricted guest session receives neither.
    const coordinator = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: '总控调度员',
      mode: 'default',
      viewerRole: 'owner',
    })
    const guestSession = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: '访客会话',
      viewerRole: 'guest',
      viewerSubject: 'guest:u1',
      allowedWorkspaceRoots: [workspace],
    })

    const coordInit = adapter.openedInits.get(coordinator.id)
    const guestInit = adapter.openedInits.get(guestSession.id)
    expect(coordInit?.controlMcp?.serverName).toBe(LEWORK_CONTROL_MCP_SERVER_NAME)
    expect(coordInit?.controlMcp?.url).toContain(`/mcp/${encodeURIComponent(coordinator.id)}`)
    expect(coordInit?.controlBridge).toBeDefined()
    expect(guestInit?.controlMcp).toBeUndefined()
    expect(guestInit?.controlBridge).toBeUndefined()

    const mcpUrl = coordInit!.controlMcp!.url
    const mcpToken = coordInit!.controlMcp!.token

    // 2. HTTP security: bad token -> 401; browser Origin header -> 403; spoofed guest sessionId -> isError
    const unauth = await callMcpHttp(mcpUrl, 'wrong-token', { jsonrpc: '2.0', id: 1, method: 'ping' })
    expect(unauth.status).toBe(401)
    const originBlocked = await callMcpHttp(
      mcpUrl,
      mcpToken,
      { jsonrpc: '2.0', id: 1, method: 'ping' },
      { origin: 'https://evil.example' },
    )
    expect(originBlocked.status).toBe(403)
    const guestUrl = mcpUrl.replace(encodeURIComponent(coordinator.id), encodeURIComponent(guestSession.id))
    const guestCall = await callMcpHttp(guestUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 2,
      method: 'tools/call',
      params: { name: 'lework_status', arguments: {} },
    })
    expect(guestCall.status).toBe(200)
    expect(guestCall.json.result.isError).toBe(true)

    // 3. Initialize & tools/list
    const initRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 3,
      method: 'initialize',
      params: { protocolVersion: '2025-03-26' },
    })
    expect(initRes.status).toBe(200)
    expect(initRes.json.result.serverInfo.name).toBe('lework')

    const toolsRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 4,
      method: 'tools/list',
    })
    const toolNames: string[] = toolsRes.json.result.tools.map((t: any) => t.name)
    expect(toolNames).toContain('lework_status')
    expect(toolNames).toContain('lework_session_spawn')
    expect(toolNames).toContain('lework_session_wait')
    expect(toolNames).toContain('lework_watch_set')
    expect(toolNames).toContain('lework_topic_write')

    // 4. Spawn a worker with an initial prompt, wait for completion, and read merged transcript!
    const spawnRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 5,
      method: 'tools/call',
      params: {
        name: 'lework_session_spawn',
        arguments: {
          cwd: workspace,
          title: 'Worker Alpha',
          prompt: 'Inspect build pipeline and report back',
        },
      },
    })
    expect(spawnRes.json.result.isError).toBeUndefined()
    const spawned = parseToolJson(spawnRes.json)
    expect(spawned.turnStarted).toBe(true)
    expect(spawned.orchestrationDepth).toBe(1)
    const workerId: string = spawned.session.id

    const waitRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 6,
      method: 'tools/call',
      params: {
        name: 'lework_session_wait',
        arguments: {
          sessionIds: [workerId],
          mode: 'all',
          timeoutSeconds: 5,
        },
      },
    })
    const waited = parseToolJson(waitRes.json)
    expect(waited.timedOut).toBe(false)
    expect(waited.matchedSessionIds).toEqual([workerId])
    expect(waited.sessions[0].state).toBe('idle')
    expect(waited.sessions[0].lastAssistantSnippet).toContain('Completed: Inspect build pipeline')

    // 5. Read worker transcript via lework_session_read
    const readRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 7,
      method: 'tools/call',
      params: {
        name: 'lework_session_read',
        arguments: { sessionId: workerId, mode: 'tail', limit: 10 },
      },
    })
    const readPayload = parseToolJson(readRes.json)
    expect(readPayload.turns.some((t: any) => t.role === 'user' && t.text.includes('Inspect build pipeline'))).toBe(true)
    expect(readPayload.turns.some((t: any) => t.role === 'assistant' && t.text.includes('Completed:'))).toBe(true)

    // 6. Guardrails: block self-send, privilege escalation, and outside-root cwd
    const selfSend = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 8,
      method: 'tools/call',
      params: {
        name: 'lework_session_send',
        arguments: { sessionId: coordinator.id, text: 'hello self' },
      },
    })
    expect(selfSend.json.result.isError).toBe(true)

    const escalate = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 9,
      method: 'tools/call',
      params: {
        name: 'lework_session_spawn',
        arguments: { cwd: workspace, mode: 'bypassPermissions' },
      },
    })
    expect(escalate.json.result.isError).toBe(true)

    const outsideSpawn = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 10,
      method: 'tools/call',
      params: {
        name: 'lework_session_spawn',
        arguments: { cwd: path.dirname(tmpDir) },
      },
    })
    expect(outsideSpawn.json.result.isError).toBe(true)

    // 7. Depth limit (0 -> 1 -> 2 allowed, 2 -> 3 rejected)
    const worker1Bridge = adapter.openedInits.get(workerId)!.controlBridge!
    const depth2Res = await worker1Bridge.callTool('lework_session_spawn', { cwd: workspace, title: 'Depth 2' })
    expect(depth2Res.isError).toBeUndefined()
    const depth2Id = JSON.parse(depth2Res.content[0]!.type === 'text' ? depth2Res.content[0]!.text : '{}').session.id
    const worker2Bridge = adapter.openedInits.get(depth2Id)!.controlBridge!
    const depth3Res = await worker2Bridge.callTool('lework_session_spawn', { cwd: workspace, title: 'Depth 3' })
    expect(depth3Res.isError).toBe(true)

    // 8. Thin topic & Markdown brief write/read (blocks traversal & sensitive paths)
    const briefFile = path.join(workspace, '.lework', 'topics', 'release-plan.md')
    const writeTopicRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 11,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          title: 'Release Pipeline',
          primaryWorkspace: workspace,
          briefPath: briefFile,
          briefContent: '# Release Plan\n\n- [x] Pipeline checked\n',
          bindSessionIds: [coordinator.id, workerId],
        },
      },
    })
    expect(writeTopicRes.json.result.isError).toBeUndefined()
    const writtenTopic = parseToolJson(writeTopicRes.json)
    expect(fs.readFileSync(briefFile, 'utf8')).toContain('Pipeline checked')

    const readTopicRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 12,
      method: 'tools/call',
      params: {
        name: 'lework_topic_read',
        arguments: { topicId: writtenTopic.topic.id },
      },
    })
    const topicDetail = parseToolJson(readTopicRes.json)
    expect(topicDetail.briefContent).toContain('Pipeline checked')
    expect(topicDetail.sessions.map((s: any) => s.id).sort()).toEqual([coordinator.id, workerId].sort())

    const badBrief = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 13,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          topicId: writtenTopic.topic.id,
          briefPath: path.join(workspace, '.env'),
          briefContent: 'SECRET=1',
        },
      },
    })
    expect(badBrief.json.result.isError).toBe(true)
  })

  it('delivers async event-driven self-wakeups via lework_watch_set (mode=all) and supports cancellation', async () => {
    const adapter = new ControlledMockAdapter('claude', 'Claude Mock')
    adapter.holdManual = true
    const { server, workspace } = setupIsolatedHub([adapter])
    await server.start()

    const coord = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: 'Coordinator',
    })
    const bridge = adapter.openedInits.get(coord.id)!.controlBridge!

    // Spawn 2 workers that stay running until manually completed
    const r1 = await bridge.callTool('lework_session_spawn', {
      cwd: workspace,
      title: 'Worker 1',
      prompt: 'Task 1',
    })
    const r2 = await bridge.callTool('lework_session_spawn', {
      cwd: workspace,
      title: 'Worker 2',
      prompt: 'Task 2',
    })
    const w1 = JSON.parse((r1.content[0] as any).text).session.id as string
    const w2 = JSON.parse((r2.content[0] as any).text).session.id as string

    await waitUntil(() => adapter.receivedPrompts.has(w1) && adapter.receivedPrompts.has(w2))

    // Register a mode='all' watch + a second watch that we cancel
    const watchAllRes = await bridge.callTool('lework_watch_set', {
      targetSessionIds: [w1, w2],
      mode: 'all',
      note: 'Summarize both workers and update brief',
    })
    expect(watchAllRes.isError).toBeUndefined()

    const cancelableRes = await bridge.callTool('lework_watch_set', {
      targetSessionIds: [w1],
      mode: 'any',
      note: 'Should be cancelled',
    })
    const cancelWatchId = JSON.parse((cancelableRes.content[0] as any).text).watch.id
    await bridge.callTool('lework_watch_cancel', { watchId: cancelWatchId })

    // Complete worker 1 -> watch(mode=all) should NOT wake coordinator yet
    adapter.completePending(w1, 'Worker 1 finished cleanly')
    await new Promise(r => setTimeout(r, 40))
    expect(adapter.receivedPrompts.get(coord.id) ?? []).toHaveLength(0)

    // Complete worker 2 -> watch(mode=all) fires and wakes coordinator automatically!
    adapter.completePending(w2, 'Worker 2 finished cleanly')
    await waitUntil(() => (adapter.receivedPrompts.get(coord.id)?.length ?? 0) === 1)

    const wakeupMsg = adapter.receivedPrompts.get(coord.id)![0]!
    expect(wakeupMsg).toContain('<lework_watch_event')
    expect(wakeupMsg).toContain('Summarize both workers and update brief')
    expect(wakeupMsg).toContain('Worker 1 finished cleanly')
    expect(wakeupMsg).toContain('Worker 2 finished cleanly')
    // Complete coordinator's wakeup turn cleanly
    adapter.completePending(coord.id, 'All summarized')
  })

  it('auto-approves only read-only lework MCP tools in ACP adapters and injects lework server in Codex args', () => {
    const controlMcp = {
      serverName: 'lework',
      url: 'http://127.0.0.1:43210/mcp/sess_1',
      token: 'secret-control-token',
      isTrustedReadOnlyTool: (name: string) => TRUSTED_READONLY_CONTROL_TOOLS.has(name),
    }

    const acpServers = buildBuiltInHttpMcpServers('sess_1', { controlMcp })
    expect(acpServers).toHaveLength(1)
    expect(acpServers[0]!.name).toBe('lework')
    expect(acpServers[0]!.headers).toContainEqual({
      name: 'Authorization',
      value: 'Bearer secret-control-token',
    })

    // Read-only tool auto-approved
    expect(
      shouldAutoApproveBuiltInControlPermission({
        controlMcp,
        controlMcpRegistered: true,
        toolCall: { name: 'mcp__lework__lework_session_read' },
      }),
    ).toBe(true)

    // Mutating tools fail closed (require normal approval)
    expect(
      shouldAutoApproveBuiltInControlPermission({
        controlMcp,
        controlMcpRegistered: true,
        toolCall: { name: 'mcp__lework__lework_session_spawn' },
      }),
    ).toBe(false)
    expect(
      shouldAutoApproveBuiltInControlPermission({
        controlMcp,
        controlMcpRegistered: true,
        toolCall: { name: 'mcp__other__lework_session_read' },
      }),
    ).toBe(false)

    // Codex launch args include mcp_servers.lework
    const codexArgs = buildCodexLaunchArgs(['app-server'], { controlMcp })
    expect(codexArgs).toContain('mcp_servers.lework.url="http://127.0.0.1:43210/mcp/sess_1"')
    expect(codexArgs).toContain(
      `mcp_servers.lework.bearer_token_env_var="${CODEX_CONTROL_MCP_TOKEN_ENV}"`,
    )
  })

  it('summarizes streaming transcripts compactly without losing pending permissions or plan steps', () => {
    const summary = summarizeSessionTranscript(
      [
        { sessionId: 's1', seq: 0, ts: 100, type: 'message.user', messageId: 'u1', text: 'Run checks' },
        { sessionId: 's1', seq: 1, ts: 101, type: 'message.assistant.delta', messageId: 'a1', text: 'Running ' },
        { sessionId: 's1', seq: 2, ts: 102, type: 'message.assistant.delta', messageId: 'a1', text: 'tests now.' },
        {
          sessionId: 's1',
          seq: 3,
          ts: 103,
          type: 'permission.requested',
          requestId: 'p1',
          title: 'Allow git push',
          options: [{ id: 'allow', name: 'Allow', kind: 'allow_once' }],
        },
        {
          sessionId: 's1',
          seq: 4,
          ts: 104,
          type: 'plan.updated',
          entries: [{ content: 'Run unit tests', status: 'in_progress' }],
        },
      ],
      { mode: 'tail', limit: 10 },
    )
    expect(summary.turns).toHaveLength(2)
    expect(summary.turns[1]!.text).toBe('Running tests now.')
    expect(summary.pendingPermissions).toHaveLength(1)
    expect(summary.pendingPermissions[0]!.requestId).toBe('p1')
    expect(summary.latestPlan).toHaveLength(1)
  })

  it('enforces consecutive auto-wakeup circuit breaker, resets on human prompt, cancels workers, and rate-limits notifications', async () => {
    const adapter = new ControlledMockAdapter('claude', 'Claude Mock')
    adapter.holdManual = true
    const { server, workspace } = setupIsolatedHub([adapter])
    await server.start()

    const coord = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: 'Coordinator Breaker Test',
    })
    const worker = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: 'Worker Slow',
    })
    const bridge = adapter.openedInits.get(coord.id)!.controlBridge!

    // Cancel running worker via lework_session_cancel (and block self-cancel)
    const selfCancel = await bridge.callTool('lework_session_cancel', { sessionId: coord.id })
    expect(selfCancel.isError).toBe(true)

    await bridge.callTool('lework_session_send', { sessionId: worker.id, text: 'Long running task' })
    await waitUntil(() => (adapter.receivedPrompts.get(worker.id)?.length ?? 0) === 1)
    const cancelRes = await bridge.callTool('lework_session_cancel', { sessionId: worker.id })
    expect(cancelRes.isError).toBeUndefined()
    expect(adapter.cancelledSessions).toContain(worker.id)

    // Verify circuit breaker trips after 12 consecutive auto-wakeups and resets on human prompt
    const mgr = server.controlMcpManager
    const watchStatusBefore = JSON.parse(
      ((await bridge.callTool('lework_watch_list', {})).content[0] as any).text,
    )
    expect(watchStatusBefore.remainingAutoWakeups).toBe(12)

    // Simulate 12 unattended wakeups directly via watch firing
    ;(mgr as any).consecutiveAutoWakeupsBySession.set(coord.id, 12)
    const blockedStatus = JSON.parse(
      ((await bridge.callTool('lework_watch_list', {})).content[0] as any).text,
    )
    expect(blockedStatus.remainingAutoWakeups).toBe(0)

    await bridge.callTool('lework_watch_set', {
      targetSessionIds: [worker.id],
      mode: 'any',
      note: 'Should be suppressed by circuit breaker',
    })
    await bridge.callTool('lework_session_send', { sessionId: worker.id, text: 'Trigger turn' })
    await waitUntil(() => (adapter.receivedPrompts.get(worker.id)?.length ?? 0) === 2)
    adapter.completePending(worker.id, 'Done')
    await new Promise(r => setTimeout(r, 40))
    expect(adapter.receivedPrompts.get(coord.id) ?? []).toHaveLength(0)

    // Human prompt resets circuit breaker back to full budget (12)
    mgr.onHumanPrompt(coord.id)
    const resetStatus = JSON.parse(
      ((await bridge.callTool('lework_watch_list', {})).content[0] as any).text,
    )
    expect(resetStatus.remainingAutoWakeups).toBe(12)

    // Notification rate limit: 7th call within 1 minute is rejected
    for (let i = 0; i < 6; i++) {
      await bridge.callTool('lework_notify', { title: `Alert ${i}`, body: 'Ping' })
    }
    const seventh = await bridge.callTool('lework_notify', { title: 'Alert 7', body: 'Too fast' })
    expect(seventh.isError).toBe(true)
    expect((seventh.content[0] as any).text).toContain('rate limit')
  })

  it('preserves legacy follow-up items & decisions with zero data loss and supports Hub-hosted Markdown briefs without briefPath', async () => {
    const adapter = new ControlledMockAdapter('claude', 'Claude Mock')
    const { server, workspace } = setupIsolatedHub([adapter])
    await server.start()

    const coord = await (server as any).sessionManager.createSession({
      engineId: 'claude',
      cwd: workspace,
      title: 'Coordinator Brief Preservation',
    })
    const bridge = adapter.openedInits.get(coord.id)!.controlBridge!

    // 1. Simulate a pre-existing legacy topic with structured decisions & items (including
    // evidence, simultaneous blockedByIds + waitingFor, and acceptanceCriteria) and NO repo briefPath
    const topicStore = (server as any).topicStore
    const legacyTopic = topicStore.create(
      { title: '老专题零丢失验证', goal: '保留全部历史待跟进', primaryWorkspace: workspace },
      [workspace],
    )
    const evidence = [
      {
        sessionId: 'sess_evidence_src',
        sessionTitle: '验收会话',
        messageSeq: 37,
        note: '复测须保留手工草稿',
      },
    ]
    topicStore.upsertDecision(legacyTopic.id, {
      title: '默认走控制面 MCP',
      summary: '移除后台正则自动同步',
      status: 'active',
      rationale: '避免后台持续烧 Token',
      evidence,
    })
    const itemA = topicStore.upsertItem(legacyTopic.id, {
      title: '确认权限边界单测',
      priority: 'p0',
      status: 'in_progress',
      acceptanceCriteria: 'CI 全绿',
      evidence,
    }).item
    topicStore.upsertItem(legacyTopic.id, {
      title: '清理旧过渡代码',
      priority: 'p1',
      status: 'waiting',
      blockedByIds: [itemA.id],
      waitingFor: '等待灰度观察完成',
      acceptanceCriteria: '历史草稿可恢复',
      evidence,
    })

    // 2. lework_topic_read automatically synthesizes ALL legacy decisions/items into briefContent
    // (preserving dependencies, external waiting reason, acceptance criteria, and evidence) AND
    // exposes legacyItems/legacyDecisions read-only so nothing is ever lost!
    const read1 = JSON.parse(((await bridge.callTool('lework_topic_read', { topicId: legacyTopic.id })).content[0] as any).text)
    expect(read1.briefContent).toContain('默认走控制面 MCP')
    expect(read1.briefContent).toContain('确认权限边界单测')
    expect(read1.briefContent).toContain('清理旧过渡代码')
    expect(read1.briefContent).toContain('依赖：确认权限边界单测')
    expect(read1.briefContent).toContain('等待：等待灰度观察完成')
    expect(read1.briefContent).toContain('验收：历史草稿可恢复')
    expect(read1.briefContent).toContain('验收会话 (sess_evidence_src)#37：复测须保留手工草稿')
    expect(read1.legacyItems).toHaveLength(2)
    expect(read1.legacyDecisions).toHaveLength(1)

    // 3. Ordinary lework_topic_write saves directly to Hub-hosted Markdown brief WITHOUT needing
    // a repo briefPath, and NEVER clears or consumes legacy structured items/decisions.
    const writeRes = JSON.parse(
      ((await bridge.callTool('lework_topic_write', {
        topicId: legacyTopic.id,
        briefContent: `${read1.briefContent}\n- [x] 新增进展：已完成整合\n`,
      })).content[0] as any).text,
    )
    expect(writeRes.briefSaved).toBe(true)
    expect(writeRes.briefHosted).toBe(true)

    const read2 = JSON.parse(((await bridge.callTool('lework_topic_read', { topicId: legacyTopic.id })).content[0] as any).text)
    expect(read2.briefContent).toContain('新增进展：已完成整合')
    expect(read2.briefContent).toContain('确认权限边界单测')
    expect(read2.legacyItems).toHaveLength(2)
    expect(read2.legacyDecisions).toHaveLength(1)
  })
})
