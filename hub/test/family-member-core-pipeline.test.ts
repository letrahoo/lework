import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  BROWSER_CAPABILITY,
  ErrorCode,
  HUB_PLUGINS_CAPABILITY,
  HUB_SELF_UPDATE_CAPABILITY,
  PROTOCOL_VERSION,
  SESSION_MEMORY_FORK_CAPABILITY,
  TERMINAL_CAPABILITY,
} from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { HandoffHistory } from '../src/storage/task-handoff.ts'

interface TestRpcClient {
  hello: any
  notifications: Array<{ method: string; params: any }>
  call: (method: string, params?: unknown) => Promise<any>
  close: () => Promise<void>
}

async function openRpc(
  port: number,
  token: string,
  platform = 'ios',
  version = '0.14.2',
): Promise<TestRpcClient> {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const notifications: Array<{ method: string; params: any }> = []
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as {
      id?: string
      method?: string
      params?: unknown
      result?: unknown
      error?: { code: number; message: string }
    }
    if (!msg.id && msg.method) {
      notifications.push({ method: msg.method, params: msg.params })
      return
    }
    if (!msg.id) return
    const p = pending.get(msg.id)
    if (!p) return
    pending.delete(msg.id)
    if (msg.error) p.reject(msg.error)
    else p.resolve(msg.result)
  })
  const call = (method: string, params?: unknown) =>
    new Promise<any>((resolve, reject) => {
      const id = String(nextId++)
      pending.set(id, { resolve, reject })
      ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, ...(params !== undefined ? { params } : {}) }))
    })
  const hello = await call('hub.hello', {
    protocolVersion: PROTOCOL_VERSION,
    token,
    client: {
      name: 'lework-mobile',
      version,
      platform,
      supportsEmbeddedPortals: true,
      supportsCodexFullAccess: true,
    },
  })
  return {
    hello,
    notifications,
    call,
    close: () =>
      new Promise<void>(resolve => {
        if (ws.readyState === WebSocket.CLOSED) return resolve()
        ws.once('close', () => resolve())
        ws.close()
      }),
  }
}

async function waitForIdle(
  call: (m: string, p?: unknown) => Promise<any>,
  sessionId: string,
  expectedTurnDoneCount = 1,
) {
  const deadline = Date.now() + 5_000
  while (Date.now() < deadline) {
    const snap = await call('stream.subscribe', { sessionId, afterSeq: -1 })
    const doneCount = snap.events.filter((e: any) => e.type === 'turn.done').length
    if (snap.session.state === 'idle' && doneCount >= expectedTurnDoneCount) {
      return snap
    }
    await new Promise(r => setTimeout(r, 20))
  }
  throw new Error(`Timed out waiting for session ${sessionId} to reach ${expectedTurnDoneCount} completed turns`)
}

async function waitForState(
  call: (m: string, p?: unknown) => Promise<any>,
  sessionId: string,
  targetState: string,
) {
  const deadline = Date.now() + 5_000
  while (Date.now() < deadline) {
    const snap = await call('stream.subscribe', { sessionId, afterSeq: -1 })
    if (snap.session.state === targetState) {
      return snap
    }
    await new Promise(r => setTimeout(r, 20))
  }
  throw new Error(`Timed out waiting for session ${sessionId} to enter state "${targetState}"`)
}

describe('Family member core main pipeline end-to-end guarantee', () => {
  const prevLeworkHome = process.env.LEWORK_HOME
  const prevHome = process.env.HOME
  const tempDirs: string[] = []
  const servers: HubServer[] = []

  afterEach(async () => {
    for (const srv of servers.splice(0)) {
      await srv.stop().catch(() => {})
    }
    if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = prevLeworkHome
    if (prevHome === undefined) delete process.env.HOME
    else process.env.HOME = prevHome
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  function setupFamilyTestEnv() {
    const tmpBase = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-family-e2e-')))
    tempDirs.push(tmpBase)
    const leworkHome = path.join(tmpBase, 'lework-home')
    const fakeHome = path.join(tmpBase, 'fake-home')
    const ownerProject = path.join(tmpBase, 'owner-secret-repo')
    const aliceRoot = path.join(tmpBase, 'family-alice-workspace')
    const aliceNotesDir = path.join(aliceRoot, 'daily-learning')
    const aliceCareerDir = path.join(aliceRoot, 'career-prep')

    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(fakeHome, { recursive: true })
    fs.mkdirSync(ownerProject, { recursive: true })
    fs.mkdirSync(aliceNotesDir, { recursive: true })
    fs.mkdirSync(aliceCareerDir, { recursive: true })

    fs.writeFileSync(path.join(ownerProject, 'owner-secret.md'), 'TOP_SECRET_OWNER_ONLY\n')
    fs.writeFileSync(path.join(aliceNotesDir, 'caption-notes.md'), '# Caption Model Evolution\nHappy House 1.0 -> 2.0\n')

    // Seed a host AGY brain file under fakeHome to prove non-owner artifact RPCs never touch host files
    const hostBrainDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', 'native-sandbox-1')
    fs.mkdirSync(hostBrainDir, { recursive: true })
    fs.writeFileSync(path.join(hostBrainDir, 'host_secret_plan.md'), '# Host Private Plan\n')

    process.env.LEWORK_HOME = leworkHome
    process.env.HOME = fakeHome
    return {
      tmpBase,
      leworkHome,
      fakeHome,
      ownerProject,
      aliceRoot,
      aliceNotesDir,
      aliceCareerDir,
    }
  }

  function createFamilyPluginSuite(opts: {
    aliceSubject: string
    aliceRoot: string
    assistantHistory: Map<string, string[]>
    receivedAttachments: Array<{ images: number; files: string[] }>
    gateApprovalOnText?: string
    holdRunningOnText?: string
    releaseHeldTurn?: () => Promise<void>
  }): LeworkHubPlugin {
    const allowedFamilyMethods = new Set([
      'hub.hello',
      'hub.status',
      'engine.list',
      'portal.list',
      'workspace.list',
      'plugin.invokeAction',
      'session.list',
      'session.search',
      'session.create',
      'session.prompt',
      'session.handoffPrompt',
      'session.cancel',
      'session.cancelQueued',
      'session.editQueued',
      'session.sendQueuedNow',
      'session.setModel',
      'session.setMode',
      'session.setEffort',
      'session.compact',
      'session.forkPreview',
      'session.fork',
      'session.regenerateTitle',
      'session.rename',
      'session.archive',
      'session.close',
      'artifact.list',
      'artifact.read',
      'usage.session',
      'share.preview',
      'share.create',
      'share.read',
      'share.revoke',
      'approval.respond',
      'stream.subscribe',
      'stream.unsubscribe',
      'fs.list',
      'fs.read',
      'workspace.files',
      'host.browseDirs',
      'session.setWorkspace',
    ])

    return {
      id: 'test.family-suite',
      version: '1.0.0',
      register(ctx) {
        // 1. Virtual no-workspace assistant engine (accessible to all family members)
        const assistantAdapter: EngineAdapter = {
          id: 'family-assistant',
          displayName: 'Family Assistant',
          kind: 'embedded',
          probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
          capabilities: () => ({
            permissions: false,
            images: true,
            modelSwitch: true,
            modes: false,
            history: true,
            cancel: true,
            requiresWorkspace: false,
          }),
          listModels: () => [
            { id: 'assistant-fast', name: 'Assistant Fast' },
            { id: 'assistant-deep', name: 'Assistant Deep' },
          ],
          openSession: async init => {
            const prior = opts.assistantHistory.get(init.sessionId) ?? []
            init.onModelsChanged?.(init.modelId ?? 'assistant-fast', [
              { id: 'assistant-fast', name: 'Assistant Fast' },
              { id: 'assistant-deep', name: 'Assistant Deep' },
            ])
            const session: EngineSession = {
              sessionId: init.sessionId,
              cwd: init.cwd,
              hasRestoredHistory: prior.length > 0,
              prompt: async (turnId, text, images, files) => {
                opts.receivedAttachments.push({
                  images: images?.length ?? 0,
                  files: (files ?? []).map(f => f.fileName),
                })
                const next = opts.assistantHistory.get(init.sessionId) ?? []
                next.push(text)
                opts.assistantHistory.set(init.sessionId, next)
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'usage',
                  inputTokens: 1200,
                  outputTokens: 340,
                })
                init.emit({
                  type: 'message.assistant.delta',
                  messageId: `msg_${turnId}`,
                  text: `assistant-reply(${next.length}):${text}`,
                })
                init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
                init.emit({ type: 'session.state', state: 'idle' })
              },
              setModel: async () => {},
              cancel: async () => {},
              respondPermission: async () => {},
              close: async () => {},
            }
            return session
          },
        }

        // 2. Jailed sandbox coding engine (ONLY allowed for Alice, NOT Bob)
        const sandboxAdapter: EngineAdapter = {
          id: 'family-sandbox-cli',
          displayName: 'Family Sandbox CLI',
          kind: 'cli',
          engineFamily: 'codex',
          probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
          capabilities: () => ({
            permissions: true,
            images: true,
            modelSwitch: true,
            modes: true,
            history: true,
            cancel: true,
            compact: true,
            fork: true,
            requiresWorkspace: true,
          }),
          listModels: () => [{ id: 'sandbox-coder-1', name: 'Sandbox Coder 1' }],
          openSession: async init => {
            let nativeId = init.resumeNativeId
            const pendingPermissions = new Map<string, (optionId: string | null) => void>()
            const session: EngineSession = {
              sessionId: init.sessionId,
              cwd: init.cwd,
              prompt: async (turnId, text) => {
                if (!nativeId) {
                  nativeId = 'native-sandbox-1'
                  init.onNativeSessionLinked?.(nativeId)
                }
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'plan.updated',
                  entries: [
                    { content: '整理每日学习大纲', status: 'completed' },
                    { content: '输出知识点卡片', status: 'in_progress' },
                  ],
                })
                if (opts.holdRunningOnText && text.includes(opts.holdRunningOnText) && opts.releaseHeldTurn) {
                  await opts.releaseHeldTurn()
                }
                if (opts.gateApprovalOnText && text.includes(opts.gateApprovalOnText)) {
                  const reqId = `perm_${turnId}`
                  init.emit({ type: 'session.state', state: 'waiting_permission' })
                  init.emit({
                    type: 'permission.requested',
                    requestId: reqId,
                    title: '确认写入笔记文件',
                    options: [
                      { id: 'allow', name: '允许', kind: 'allow_once' },
                      { id: 'deny', name: '拒绝', kind: 'reject_once' },
                    ],
                  })
                  const decision = await new Promise<string | null>(resolve => {
                    pendingPermissions.set(reqId, resolve)
                  })
                  init.emit({
                    type: 'permission.resolved',
                    requestId: reqId,
                    optionId: decision,
                    outcome: decision ? 'selected' : 'cancelled',
                  })
                  init.emit({ type: 'session.state', state: 'running' })
                }
                init.emit({
                  type: 'usage',
                  inputTokens: 2400,
                  outputTokens: 600,
                })
                init.emit({
                  type: 'message.assistant.delta',
                  messageId: `msg_${turnId}`,
                  text: `sandbox-ok:${text}`,
                })
                init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
                init.emit({ type: 'session.state', state: 'idle' })
              },
              compact: async () => {},
              fork: async () => ({ nativeSessionId: `native-fork-${Date.now()}` }),
              supportsNativeFork: () => true,
              setModel: async () => {},
              setMode: async () => {},
              cancel: async () => {
                for (const [, resolve] of pendingPermissions.entries()) resolve(null)
                pendingPermissions.clear()
              },
              respondPermission: async (requestId, optionId) => {
                const fn = pendingPermissions.get(requestId)
                if (fn) {
                  pendingPermissions.delete(requestId)
                  fn(optionId)
                }
              },
              close: async () => {},
            }
            return session
          },
        }

        ctx.registerEngine(assistantAdapter)
        ctx.registerEngine(sandboxAdapter)

        ctx.registerPortalProvider({
          id: 'family-portals',
          listPortals: ({ viewerRole }) => [
            {
              id: 'shared-ledger',
              title: '家庭账本',
              url: 'https://monee.example.internal',
              roles: ['owner', 'family_member'],
            },
            ...(viewerRole === 'owner'
              ? [
                  {
                    id: 'owner-admin',
                    title: '主人控制台',
                    url: 'https://admin.example.internal',
                    roles: ['owner' as const],
                  },
                ]
              : []),
          ],
        })

        ctx.registerWorkspaceScopeProvider?.({
          id: 'family-workspace-scope',
          resolveScope: ({ viewerRole, viewerSubject }) =>
            viewerRole === 'family_member' && viewerSubject === opts.aliceSubject
              ? { roots: [opts.aliceRoot] }
              : null,
        })

        // Intentionally mirrors real production plugin policy: validates engineId on session.create,
        // while relying on Hub kernel canAccessEngine() to prevent cross-engine switch/fork escalation.
        ctx.registerAccessPolicy(({ viewerRole, viewerSubject, method, params }) => {
          if (viewerRole === 'owner') return
          if (method === 'session.create') {
            const p = (params ?? {}) as { engineId?: string; useWorktree?: boolean }
            if (p.useWorktree) {
              const err = new Error('家庭成员不允许开启宿主 Git Worktree') as Error & { code: number }
              err.code = ErrorCode.Unauthorized
              throw err
            }
            if (p.engineId === 'family-assistant') return
            if (p.engineId === 'family-sandbox-cli' && viewerSubject === opts.aliceSubject) return
            const err = new Error('当前身份无权使用该引擎') as Error & { code: number }
            err.code = ErrorCode.Unauthorized
            throw err
          }
          if (!allowedFamilyMethods.has(method)) {
            const err = new Error(`Unauthorized: 当前身份无权访问接口 ${method}`) as Error & { code: number }
            err.code = ErrorCode.Unauthorized
            throw err
          }
        })
      },
    }
  }

  async function bootServer(params: {
    ownerProject: string
    plugins: LeworkHubPlugin[]
  }) {
    const cfg = loadOrCreateConfig({
      port: 0,
      host: '127.0.0.1',
      workspaceRoots: [params.ownerProject],
    })
    cfg.projects = [params.ownerProject]
    const srv = new HubServer({
      config: cfg,
      hostInspector: new HostTaskInspector(),
      plugins: params.plugins,
      configFilePath: null,
    })
    servers.push(srv)
    const { port } = await srv.start()
    return { srv, cfg, port }
  }

  function issueMemberToken(srv: HubServer, token: string, subject: string, label: string) {
    ;(srv as any).deviceAuth.issued.record(
      token,
      subject,
      label,
      Date.now() + 3600_000,
      'family_member',
    )
  }

  it('1. gates hub.hello capabilities by viewer role/scope and isolates owner-only WS broadcasts & engines', async () => {
    const env = setupFamilyTestEnv()
    const aliceSubject = 'tailscale:alice@family.test'
    const bobSubject = 'tailscale:bob@family.test'
    const assistantHistory = new Map<string, string[]>()
    const receivedAttachments: Array<{ images: number; files: string[] }> = []

    const booted = await bootServer({
      ownerProject: env.ownerProject,
      plugins: [
        createFamilyPluginSuite({
          aliceSubject,
          aliceRoot: env.aliceRoot,
          assistantHistory,
          receivedAttachments,
        }),
      ],
    })
    const aliceToken = `lework_dt.alice_${Date.now()}`
    const bobToken = `lework_dt.bob_${Date.now()}`
    issueMemberToken(booted.srv, aliceToken, aliceSubject, 'Alice')
    issueMemberToken(booted.srv, bobToken, bobSubject, 'Bob')

    const owner = await openRpc(booted.port, booted.cfg.token, 'macos', '0.14.6')
    const alice = await openRpc(booted.port, aliceToken, 'ios', '0.14.2')
    const bob = await openRpc(booted.port, bobToken, 'ios', '0.14.2')

    // Owner capabilities include full host administration & self-update
    expect(owner.hello.capabilities).toEqual(
      expect.arrayContaining([
        HUB_SELF_UPDATE_CAPABILITY,
        TERMINAL_CAPABILITY,
        BROWSER_CAPABILITY,
        'workspace.checkpoint.v1',
        'workspace.worktree.v1',
        'workspace.manage.v1',
        'usage.stats.v1',
        'notifications.v2',
      ]),
    )

    // Alice (scoped workspace) never receives owner-only maintenance capabilities,
    // DOES receive scoped file-browse, mkdir, read-only git, moveWorkspace, and scoped client attention
    for (const forbiddenCap of [
      HUB_SELF_UPDATE_CAPABILITY,
      TERMINAL_CAPABILITY,
      BROWSER_CAPABILITY,
      'workspace.checkpoint.v1',
      'workspace.worktree.v1',
      'workspace.manage.v1',
      'usage.stats.v1',
      'notifications.v2',
    ]) {
      expect(alice.hello.capabilities).not.toContain(forbiddenCap)
      expect(bob.hello.capabilities).not.toContain(forbiddenCap)
    }
    expect(alice.hello.capabilities).toEqual(
      expect.arrayContaining([
        'workspace.fs-readonly.v1',
        'workspace.fs-mkdir.v1',
        'workspace.git-readonly.v1',
        'session.moveWorkspace.v1',
        'client.attention.v1',
        'feature.artifacts.v1',
        'feature.search.v1',
        'feature.conversation-share.v1',
        SESSION_MEMORY_FORK_CAPABILITY,
        HUB_PLUGINS_CAPABILITY,
      ]),
    )

    // Bob (no scoped workspace) does NOT receive scoped workspace or client attention capabilities
    expect(bob.hello.capabilities).not.toContain('workspace.fs-readonly.v1')
    expect(bob.hello.capabilities).not.toContain('workspace.fs-mkdir.v1')
    expect(bob.hello.capabilities).not.toContain('workspace.git-readonly.v1')
    expect(bob.hello.capabilities).not.toContain('session.moveWorkspace.v1')
    expect(bob.hello.capabilities).not.toContain('client.attention.v1')

    // Status, engines, portals, and workspaces are strictly scoped per subject
    const aliceStatus = await alice.call('hub.status')
    const bobStatus = await bob.call('hub.status')
    expect(aliceStatus.engines.map((e: any) => e.id).sort()).toEqual([
      'family-assistant',
      'family-sandbox-cli',
    ])
    expect(bobStatus.engines.map((e: any) => e.id)).toEqual(['family-assistant'])
    expect(aliceStatus.portals.map((p: any) => p.id)).toEqual(['shared-ledger'])
    expect(aliceStatus.connectedClients).toBeUndefined()
    expect(aliceStatus.providers).toEqual([])
    expect((await alice.call('workspace.list')).workspaces.map((w: any) => w.path).sort()).toEqual(
      [env.aliceRoot, env.aliceCareerDir, env.aliceNotesDir].sort(),
    )
    expect((await bob.call('workspace.list')).workspaces).toEqual([])

    // Owner creates an automation & triggers Hub update status broadcast:
    // Alice & Bob must NEVER receive owner-only automation.updated or hub.update.changed notifications
    await owner.call('automation.upsert', {
      automation: {
        name: 'Private Owner Daily Digest',
        engineId: 'mock',
        cwd: env.ownerProject,
        prompt: 'TOP_SECRET_AUTOMATION_PROMPT',
        enabled: false,
        schedule: { kind: 'recurring', cron: '30 9 * * *' },
      },
    })
    ;(booted.srv as any).broadcastHubUpdateChanged({
      supported: true,
      runtimeMode: 'managed',
      currentVersion: '0.14.6',
      platform: 'darwin',
      arch: 'arm64',
      autoUpdateOnIdle: true,
      phase: 'available',
      hasUpdate: true,
      latestVersion: '0.14.7',
      busyTaskCount: 0,
    })
    await new Promise(r => setTimeout(r, 40))

    expect(owner.notifications.map(n => n.method)).toEqual(
      expect.arrayContaining(['automation.updated', 'hub.update.changed']),
    )
    expect(alice.notifications.map(n => n.method)).not.toContain('automation.updated')
    expect(alice.notifications.map(n => n.method)).not.toContain('hub.update.changed')
    expect(bob.notifications.map(n => n.method)).not.toContain('automation.updated')
    expect(bob.notifications.map(n => n.method)).not.toContain('hub.update.changed')

    await bob.close()
    await alice.close()
    await owner.close()
  })

  it('2. covers full turn pipeline: attachments, interactive approval, queued prompt edit/cancel, virtual artifacts, and per-session usage with zero -32001 errors', async () => {
    const env = setupFamilyTestEnv()
    const aliceSubject = 'tailscale:alice@family.test'
    const bobSubject = 'tailscale:bob@family.test'
    const assistantHistory = new Map<string, string[]>()
    const receivedAttachments: Array<{ images: number; files: string[] }> = []

    let releaseRunningTurn!: () => void
    const runningTurnGate = new Promise<void>(resolve => {
      releaseRunningTurn = resolve
    })

    const booted = await bootServer({
      ownerProject: env.ownerProject,
      plugins: [
        createFamilyPluginSuite({
          aliceSubject,
          aliceRoot: env.aliceRoot,
          assistantHistory,
          receivedAttachments,
          gateApprovalOnText: 'NEEDS_APPROVAL',
          holdRunningOnText: 'HOLD_RUNNING',
          releaseHeldTurn: () => runningTurnGate,
        }),
      ],
    })
    const aliceToken = `lework_dt.alice_${Date.now()}`
    const bobToken = `lework_dt.bob_${Date.now()}`
    issueMemberToken(booted.srv, aliceToken, aliceSubject, 'Alice')
    issueMemberToken(booted.srv, bobToken, bobSubject, 'Bob')

    const owner = await openRpc(booted.port, booted.cfg.token)
    const alice = await openRpc(booted.port, aliceToken)
    const bob = await openRpc(booted.port, bobToken)

    // 2a. Assistant session with image + file attachment
    const assistantCreated = await alice.call('session.create', {
      engineId: 'family-assistant',
      cwd: '',
    })
    const assistantSid = assistantCreated.session.id as string
    const tinyPngBase64 =
      'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII='
    await alice.call('session.prompt', {
      sessionId: assistantSid,
      text: '请帮我总结附件要点',
      images: [{ mimeType: 'image/png', dataBase64: tinyPngBase64, fileName: 'diagram.png' }],
      files: [
        {
          mimeType: 'text/markdown',
          dataBase64: Buffer.from('# 面试笔记\n重点梳理 AIGC 架构', 'utf8').toString('base64'),
          fileName: 'interview-notes.md',
          sizeBytes: 34,
        },
      ],
    })
    await waitForIdle(alice.call, assistantSid, 1)
    expect(receivedAttachments).toEqual([{ images: 1, files: ['interview-notes.md'] }])

    // 2b. Sandbox session: queue two follow-up prompts while Turn 1 is running, edit one, cancel one,
    // then trigger an interactive approval on Turn 3, and verify artifacts + per-session usage!
    const sandboxCreated = await alice.call('session.create', {
      engineId: 'family-sandbox-cli',
      cwd: env.aliceNotesDir,
    })
    const sandboxSid = sandboxCreated.session.id as string
    await alice.call('session.prompt', {
      sessionId: sandboxSid,
      text: 'Turn 1 HOLD_RUNNING 整理大纲',
    })
    await waitForState(alice.call, sandboxSid, 'running')

    // Queue two follow-up prompts while Turn 1 is running, edit the first, cancel the second
    await alice.call('session.prompt', { sessionId: sandboxSid, text: 'queued draft v1' })
    await alice.call('session.prompt', { sessionId: sandboxSid, text: 'queued draft to cancel' })
    const editedQueue = await alice.call('session.editQueued', {
      sessionId: sandboxSid,
      index: 0,
      text: 'queued draft v2 edited',
    })
    expect(editedQueue.updated).toBe(true)
    const cancelledQueue = await alice.call('session.cancelQueued', {
      sessionId: sandboxSid,
      index: 1,
    })
    expect(cancelledQueue.removedCount).toBe(1)

    releaseRunningTurn()
    await waitForIdle(alice.call, sandboxSid, 2)

    // Turn 3 triggers interactive permission -> approve -> completes Turn 3
    await alice.call('session.prompt', {
      sessionId: sandboxSid,
      text: 'Turn 3 NEEDS_APPROVAL 写入今日学习笔记',
    })
    const waitingSnap = await waitForState(alice.call, sandboxSid, 'waiting_permission')
    const permEvent = waitingSnap.events.find((e: any) => e.type === 'permission.requested')
    expect(permEvent).toBeDefined()

    await alice.call('approval.respond', {
      sessionId: sandboxSid,
      requestId: permEvent.requestId,
      optionId: 'allow',
    })
    const completedSnap = await waitForIdle(alice.call, sandboxSid, 3)
    const assistantReplies = completedSnap.events
      .filter((e: any) => e.type === 'message.assistant.delta')
      .map((e: any) => e.text)
    expect(assistantReplies).toEqual([
      'sandbox-ok:Turn 1 HOLD_RUNNING 整理大纲',
      'sandbox-ok:queued draft v2 edited',
      'sandbox-ok:Turn 3 NEEDS_APPROVAL 写入今日学习笔记',
    ])

    // Companion mobile RPCs: artifact.list, artifact.read, usage.session all succeed without -32001,
    // and never expose host fakeHome AGY brain files!
    const artifactsRes = await alice.call('artifact.list', { sessionId: sandboxSid })
    expect(artifactsRes.artifacts.map((a: any) => a.id)).toEqual(['virtual:session_plan'])
    const planContent = await alice.call('artifact.read', {
      sessionId: sandboxSid,
      artifactId: 'virtual:session_plan',
    })
    expect(planContent.content).toContain('整理每日学习大纲')
    await expect(
      alice.call('artifact.read', { sessionId: sandboxSid, artifactId: 'agy_file:host_secret_plan.md' }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    const usageRes = await alice.call('usage.session', { sessionId: sandboxSid })
    expect(usageRes.sessionId).toBe(sandboxSid)
    expect(usageRes.totals.totalTokens).toBe(9000)
    expect(usageRes.totals.requests).toBe(3)

    // Global owner usage & checkpoints remain strictly blocked, and cross-viewer access is blocked
    await expect(alice.call('usage.summary', { days: 7 })).rejects.toMatchObject({
      code: ErrorCode.Unauthorized,
    })
    await expect(alice.call('checkpoint.list', { sessionId: sandboxSid })).rejects.toMatchObject({
      code: ErrorCode.Unauthorized,
    })
    await expect(bob.call('usage.session', { sessionId: sandboxSid })).rejects.toMatchObject({
      code: ErrorCode.Unauthorized,
    })
    await expect(owner.call('artifact.list', { sessionId: sandboxSid })).rejects.toMatchObject({
      code: ErrorCode.Unauthorized,
    })

    await bob.close()
    await alice.close()
    await owner.close()
  })

  it('3. preserves family ownership & messages across unarchive/clear-rename, session-meta.json loss, dirty legacy cwd, and Hub restart', async () => {
    const env = setupFamilyTestEnv()
    const aliceSubject = 'tailscale:alice@family.test'
    const bobSubject = 'tailscale:bob@family.test'
    const assistantHistory = new Map<string, string[]>()
    const receivedAttachments: Array<{ images: number; files: string[] }> = []

    const makePlugins = () => [
      createFamilyPluginSuite({
        aliceSubject,
        aliceRoot: env.aliceRoot,
        assistantHistory,
        receivedAttachments,
      }),
    ]

    let booted = await bootServer({ ownerProject: env.ownerProject, plugins: makePlugins() })
    const aliceToken = `lework_dt.alice_${Date.now()}`
    const bobToken = `lework_dt.bob_${Date.now()}`
    issueMemberToken(booted.srv, aliceToken, aliceSubject, 'Alice')
    issueMemberToken(booted.srv, bobToken, bobSubject, 'Bob')

    let owner = await openRpc(booted.port, booted.cfg.token)
    let alice = await openRpc(booted.port, aliceToken)
    let bob = await openRpc(booted.port, bobToken)

    // Alice creates her daily learning journal session
    const created = await alice.call('session.create', {
      engineId: 'family-assistant',
      cwd: '',
    })
    const journalSid = created.session.id as string
    await alice.call('session.prompt', {
      sessionId: journalSid,
      text: '今天学习了 Caption 模型从 1.0 到 2.0 的演进',
    })
    await waitForIdle(alice.call, journalSid, 1)

    // Exercise the exact metadata toggle sequence that previously wiped session-meta.json ownership:
    // rename -> clear custom title, archive -> unarchive!
    await alice.call('session.rename', { sessionId: journalSid, title: '临时标题' })
    await alice.call('session.rename', { sessionId: journalSid, title: '' })
    await alice.call('session.archive', { sessionId: journalSid, archived: true })
    await alice.call('session.archive', { sessionId: journalSid, archived: false })

    await bob.close()
    await alice.close()
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    // Verify session-meta.json STILL retained Alice's ownership after clearing customTitle + archived
    const metaPath = path.join(env.leworkHome, 'session-meta.json')
    const metaJson = JSON.parse(fs.readFileSync(metaPath, 'utf8'))
    expect(metaJson.records[journalSid]?.ownerRole).toBe('family_member')
    expect(metaJson.records[journalSid]?.ownerSubject).toBe(aliceSubject)

    // Now simulate catastrophic auxiliary failure: DELETE session-meta.json completely AND corrupt
    // task-handoff.sqlite cwd with owner's host directory (matching legacy sess_6e6dcfb0ca0e12c0)!
    fs.rmSync(metaPath, { force: true })
    const directHistory = new HandoffHistory()
    const saved = directHistory.records().find(r => r.meta.id === journalSid)!
    expect(saved.ownerRole).toBe('family_member')
    expect(saved.ownerSubject).toBe(aliceSubject)
    saved.meta.cwd = env.ownerProject
    saved.meta.workspaces = [env.ownerProject]
    directHistory.save(saved, [])
    directHistory.close()

    // Reboot Hub (simulating auto-upgrade restart)
    booted = await bootServer({ ownerProject: env.ownerProject, plugins: makePlugins() })
    owner = await openRpc(booted.port, booted.cfg.token)
    alice = await openRpc(booted.port, aliceToken)
    bob = await openRpc(booted.port, bobToken)

    // Alice's session is 100% intact, dirty host cwd is IMMEDIATELY healed to '' on startup,
    // and zero leakage occurs to Owner or Bob!
    const aliceSessions = (await alice.call('session.list')).sessions
    const ownerSessions = (await owner.call('session.list')).sessions
    const bobSessions = (await bob.call('session.list')).sessions

    const restoredMeta = aliceSessions.find((s: any) => s.id === journalSid)
    expect(restoredMeta).toBeDefined()
    expect(restoredMeta.cwd).toBe('')
    expect(restoredMeta.workspaces).toBeUndefined()
    expect(ownerSessions.map((s: any) => s.id)).not.toContain(journalSid)
    expect(bobSessions.map((s: any) => s.id)).not.toContain(journalSid)

    // Search & history timeline remain strictly accessible to Alice and invisible to Owner/Bob
    expect(
      (await alice.call('session.search', { query: 'Caption' })).hits.map((h: any) => h.sessionId),
    ).toContain(journalSid)
    expect((await owner.call('session.search', { query: 'Caption' })).hits).toEqual([])
    expect((await bob.call('session.search', { query: 'Caption' })).hits).toEqual([])

    const snap = await alice.call('stream.subscribe', { sessionId: journalSid, afterSeq: -1 })
    expect(snap.events.some((e: any) => e.type === 'message.user' && e.text.includes('Caption'))).toBe(true)

    // Follow-up Turn 2 after restart restores session-meta ownership and continues seamlessly
    await alice.call('session.prompt', {
      sessionId: journalSid,
      text: '第二天补充：多模态对齐训练细节',
    })
    const snap2 = await waitForIdle(alice.call, journalSid, 2)
    expect(snap2.events.filter((e: any) => e.type === 'message.user')).toHaveLength(2)

    await bob.close()
    await alice.close()
    await owner.close()
  })

  it('4. blocks cross-engine privilege escalation and covers forkPreview/fork, conversation share, jailed workspace move/fs, and clean close', async () => {
    const env = setupFamilyTestEnv()
    const aliceSubject = 'tailscale:alice@family.test'
    const bobSubject = 'tailscale:bob@family.test'
    const assistantHistory = new Map<string, string[]>()
    const receivedAttachments: Array<{ images: number; files: string[] }> = []

    const makePlugins = () => [
      createFamilyPluginSuite({
        aliceSubject,
        aliceRoot: env.aliceRoot,
        assistantHistory,
        receivedAttachments,
      }),
    ]

    let booted = await bootServer({ ownerProject: env.ownerProject, plugins: makePlugins() })
    const aliceToken = `lework_dt.alice_${Date.now()}`
    const bobToken = `lework_dt.bob_${Date.now()}`
    issueMemberToken(booted.srv, aliceToken, aliceSubject, 'Alice')
    issueMemberToken(booted.srv, bobToken, bobSubject, 'Bob')

    let owner = await openRpc(booted.port, booted.cfg.token)
    let alice = await openRpc(booted.port, aliceToken)
    let bob = await openRpc(booted.port, bobToken)

    // 4a. Bob (assistant-only) cannot escalate to Alice's sandbox plugin engine via create, prompt, handoffPrompt, or fork!
    await expect(
      bob.call('session.create', { engineId: 'family-sandbox-cli', cwd: '' }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    const bobSession = (await bob.call('session.create', { engineId: 'family-assistant', cwd: '' }))
      .session.id as string
    await bob.call('session.prompt', { sessionId: bobSession, text: 'hello from bob' })
    await waitForIdle(bob.call, bobSession, 1)

    // Extra engineId on session.prompt is stripped at Zod protocol schema boundary (stays on family-assistant),
    // while session.handoffPrompt and session.fork with engineId reject with Unauthorized!
    await bob.call('session.prompt', {
      sessionId: bobSession,
      text: 'extra engineId stripped by schema',
      engineId: 'family-sandbox-cli',
    })
    const bobAfterExtraField = await waitForIdle(bob.call, bobSession, 2)
    expect(bobAfterExtraField.session.engineId).toBe('family-assistant')

    await expect(
      bob.call('session.handoffPrompt', {
        sessionId: bobSession,
        text: 'try escalate via handoffPrompt',
        engineId: 'family-sandbox-cli',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
    await expect(
      bob.call('session.fork', {
        sessionId: bobSession,
        strategy: 'memory',
        engineId: 'family-sandbox-cli',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    // 4b. Alice exercises jailed file browsing, workspace move, forkPreview + cross-plugin memory fork, and conversation sharing
    const listing = await alice.call('fs.list', { path: env.aliceNotesDir })
    expect(listing.entries.map((e: any) => e.name)).toContain('caption-notes.md')
    const fileRead = await alice.call('fs.read', {
      path: path.join(env.aliceNotesDir, 'caption-notes.md'),
    })
    expect(fileRead.content).toContain('Happy House 1.0')
    await expect(
      alice.call('fs.read', { path: path.join(env.ownerProject, 'owner-secret.md') }),
    ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })

    const aliceCli = (
      await alice.call('session.create', {
        engineId: 'family-sandbox-cli',
        cwd: env.aliceNotesDir,
      })
    ).session.id as string
    await alice.call('session.prompt', {
      sessionId: aliceCli,
      text: '帮我跟进 Apple 四面后的英文礼貌询问邮件',
    })
    await waitForIdle(alice.call, aliceCli, 1)

    // Move session between Alice's jailed subdirectories succeeds; escaping jail fails closed
    const moved = await alice.call('session.setWorkspace', {
      sessionId: aliceCli,
      cwd: env.aliceCareerDir,
    })
    expect(moved.session.cwd).toBe(env.aliceCareerDir)
    await expect(
      alice.call('session.setWorkspace', { sessionId: aliceCli, cwd: env.ownerProject }),
    ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })

    // Two-step Fork (session.forkPreview -> session.fork)
    const preview = await alice.call('session.forkPreview', {
      sessionId: aliceCli,
      focus: '保留面试邮件上下文',
    })
    expect(preview.sourceMessageCount).toBeGreaterThanOrEqual(2)
    expect(preview.nativeForkSupported).toBe(true)

    const forkedMemory = await alice.call('session.fork', {
      sessionId: aliceCli,
      strategy: 'memory',
      engineId: 'family-assistant',
      memory: preview.memory,
      focus: '保留面试邮件上下文',
      title: 'Apple 邮件跟进分支',
    })
    const forkedSid = forkedMemory.session.id as string
    expect(forkedMemory.session.engineId).toBe('family-assistant')

    // Conversation Share: Alice shares her conversation with Owner, Owner can read, cannot revoke; Alice revokes
    const hubId = booted.cfg.hubId
    const sharePreview = await alice.call('share.preview', {
      hubId,
      sessionId: aliceCli,
    })
    expect(sharePreview.messages.length).toBeGreaterThanOrEqual(2)
    const shareCreated = await alice.call('share.create', {
      hubId,
      sessionId: aliceCli,
      throughSeq: sharePreview.throughSeq,
      revision: sharePreview.revision,
      indexes: [0, 1],
    })
    const ownerReadShare = await owner.call('share.read', {
      hubId,
      shareId: shareCreated.shareId,
    })
    expect(ownerReadShare.canRevoke).toBe(false)
    expect(ownerReadShare.messages[0].text).toContain('Apple')
    await expect(
      owner.call('share.revoke', { hubId, shareId: shareCreated.shareId }),
    ).rejects.toMatchObject({ code: ErrorCode.NotFound })
    await alice.call('share.revoke', { hubId, shareId: shareCreated.shareId })
    await expect(
      owner.call('share.read', { hubId, shareId: shareCreated.shareId }),
    ).rejects.toMatchObject({ code: ErrorCode.NotFound })

    // Reboot Hub -> verify forked session persists under Alice, then close aliceCli and verify permanent removal
    await bob.close()
    await alice.close()
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    booted = await bootServer({ ownerProject: env.ownerProject, plugins: makePlugins() })
    owner = await openRpc(booted.port, booted.cfg.token)
    alice = await openRpc(booted.port, aliceToken)

    expect((await alice.call('session.list')).sessions.map((s: any) => s.id)).toEqual(
      expect.arrayContaining([aliceCli, forkedSid]),
    )
    expect((await owner.call('session.list')).sessions.map((s: any) => s.id)).not.toContain(forkedSid)

    await alice.call('session.close', { sessionId: aliceCli })
    const metaAfterClose = JSON.parse(
      fs.readFileSync(path.join(env.leworkHome, 'session-meta.json'), 'utf8'),
    )
    expect(metaAfterClose.records[aliceCli]).toBeUndefined()
    expect(metaAfterClose.records['host:family-sandbox-cli:native-sandbox-1']).toBeUndefined()

    await alice.close()
    await owner.close()
  })
})
