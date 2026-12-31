import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { HandoffHistory } from '../src/storage/task-handoff.ts'

async function openRpc(port: number, token: string) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as {
      id?: string
      result?: unknown
      error?: { code: number; message: string }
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
    client: { name: 'test-client', version: '1.0.0', platform: 'ios', supportsEmbeddedPortals: true },
  })
  return {
    hello,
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
    await new Promise(r => setTimeout(r, 25))
  }
  throw new Error(`Timed out waiting for session ${sessionId} to reach ${expectedTurnDoneCount} completed turns`)
}

describe('Plugin and non-owner session persistence across Hub restarts', () => {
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

  function setupTestEnv() {
    const tmpBase = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-plugin-persist-')))
    tempDirs.push(tmpBase)
    const leworkHome = path.join(tmpBase, 'lework-home')
    const fakeHome = path.join(tmpBase, 'fake-home')
    const ownerProject = path.join(tmpBase, 'owner-project')
    const familyRoot = path.join(tmpBase, 'scoped-workspace')
    const familySub = path.join(familyRoot, 'study-notes')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(fakeHome, { recursive: true })
    fs.mkdirSync(ownerProject, { recursive: true })
    fs.mkdirSync(familySub, { recursive: true })

    process.env.LEWORK_HOME = leworkHome
    process.env.HOME = fakeHome
    return { tmpBase, leworkHome, fakeHome, ownerProject, familyRoot, familySub }
  }

  async function bootServer(params: {
    ownerProject: string
    fakeHome: string
    plugins: LeworkHubPlugin[]
  }) {
    const cfg = loadOrCreateConfig({
      port: 0,
      host: '127.0.0.1',
      workspaceRoots: [params.ownerProject],
      // Title regeneration must not probe a contributor's running model provider.
      cpaEndpoint: 'http://127.0.0.1:1',
    })
    cfg.projects = [params.ownerProject]
    const srv = new HubServer({
      config: cfg,
      adapters: [], // Only the engines registered by this test's plugins.
      hostInspector: new HostTaskInspector({ homeDir: params.fakeHome }),
      plugins: params.plugins,
      configFilePath: null,
    })
    servers.push(srv)
    const { port } = await srv.start()
    return { srv, cfg, port }
  }

  function recordMemberToken(srv: HubServer, token: string, subject: string, label: string) {
    ;(srv as any).deviceAuth.issued.record(
      token,
      subject,
      label,
      Date.now() + 3600_000,
      'family_member',
    )
  }

  it('persists no-workspace plugin sessions across Hub restart, avoids duplicate handoff context, preserves subject isolation, and heals corrupted cwd', async () => {
    const { leworkHome, fakeHome, ownerProject, familyRoot } = setupTestEnv()

    const internalHistory = new Map<string, string[]>()
    const openCalls: Array<{ sessionId: string; cwd: string; resumeNativeId?: string }> = []
    const promptTexts: Array<{ sessionId: string; text: string }> = []

    const createPlugin = (): LeworkHubPlugin => ({
      id: 'test.assistant-persist',
      version: '1.0.0',
      register(ctx) {
        const adapter: EngineAdapter = {
          id: 'virtual-assistant',
          displayName: 'Virtual Assistant',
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
            { id: 'model-a', name: 'Model A' },
            { id: 'model-b', name: 'Model B' },
          ],
          openSession: async init => {
            openCalls.push({
              sessionId: init.sessionId,
              cwd: init.cwd,
              resumeNativeId: init.resumeNativeId,
            })
            const prior = internalHistory.get(init.sessionId) ?? []
            const hasRestoredHistory = prior.length > 0
            init.onModelsChanged?.(init.modelId ?? 'model-a', [
              { id: 'model-a', name: 'Model A' },
              { id: 'model-b', name: 'Model B' },
            ])
            const session: EngineSession = {
              sessionId: init.sessionId,
              cwd: init.cwd,
              hasRestoredHistory,
              prompt: async (turnId, text) => {
                promptTexts.push({ sessionId: init.sessionId, text })
                const list = internalHistory.get(init.sessionId) ?? []
                list.push(text)
                internalHistory.set(init.sessionId, list)
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'message.assistant.delta',
                  messageId: `a_${turnId}`,
                  text: `reply:${text}`,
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
        ctx.registerEngine(adapter)
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test-scope',
          resolveScope: ({ viewerRole }) =>
            viewerRole === 'family_member' ? { roots: [familyRoot] } : null,
        })
      },
    })

    // Boot 1: family member creates a virtual-assistant session and sends Turn 1
    let booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    const memberToken = `lework_dt.alice_${Date.now()}`
    const otherToken = `lework_dt.bob_${Date.now()}`
    recordMemberToken(booted.srv, memberToken, 'tailscale:alice@example.com', 'Alice')
    recordMemberToken(booted.srv, otherToken, 'tailscale:bob@example.com', 'Bob')

    let alice = await openRpc(booted.port, memberToken)
    let bob = await openRpc(booted.port, otherToken)
    let owner = await openRpc(booted.port, booted.cfg.token)

    const created = await alice.call('session.create', {
      engineId: 'virtual-assistant',
      cwd: '',
      modelId: 'model-a',
    })
    const sessionId = created.session.id as string
    expect(created.session.cwd).toBe('')

    await alice.call('session.prompt', { sessionId, text: 'daily study note alpha' })
    await waitForIdle(alice.call, sessionId)
    await alice.call('session.setModel', { sessionId, modelId: 'model-b' })

    // Simulate legacy corrupted cwd persisted in task-handoff.sqlite from older Hub builds
    await alice.close()
    await bob.close()
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    const directHistory = new HandoffHistory()
    const savedBefore = directHistory.records().find(r => r.meta.id === sessionId)!
    expect(savedBefore).toBeDefined()
    expect(savedBefore.meta.model).toBe('model-b')
    savedBefore.meta.cwd = ownerProject
    directHistory.save(savedBefore, [])
    directHistory.close()

    // Boot 2: fresh HubServer loads persisted session from task-handoff.sqlite
    booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    alice = await openRpc(booted.port, memberToken)
    bob = await openRpc(booted.port, otherToken)
    owner = await openRpc(booted.port, booted.cfg.token)

    const aliceList = await alice.call('session.list')
    const bobList = await bob.call('session.list')
    const ownerList = await owner.call('session.list')
    expect(aliceList.sessions.map((s: any) => s.id)).toContain(sessionId)
    expect(bobList.sessions.map((s: any) => s.id)).not.toContain(sessionId)
    expect(ownerList.sessions.map((s: any) => s.id)).not.toContain(sessionId)

    // Full timeline and search remain available immediately after restart
    const snapBeforeTurn2 = await alice.call('stream.subscribe', { sessionId, afterSeq: -1 })
    expect(
      snapBeforeTurn2.events
        .filter((e: any) => e.type === 'message.user')
        .map((e: any) => e.text),
    ).toEqual(['daily study note alpha'])

    const searchRes = await alice.call('session.search', { query: 'study note alpha' })
    expect(searchRes.hits.map((h: any) => h.sessionId)).toContain(sessionId)

    // Regenerating title on a persisted (not yet reopened) session also succeeds
    const regen = await alice.call('session.regenerateTitle', { sessionId })
    expect(regen.session.id).toBe(sessionId)

    // Send Turn 2 after restart: heals corrupted cwd -> '', opens virtual assistant dir, no duplicate handoffContext
    await alice.call('session.prompt', { sessionId, text: 'follow-up turn 2' })
    const snapAfterTurn2 = await waitForIdle(alice.call, sessionId, 2)
    expect(snapAfterTurn2.session.cwd).toBe('')
    expect(snapAfterTurn2.session.model).toBe('model-b')
    expect(openCalls.at(-1)?.cwd).toBe(path.join(leworkHome, 'assistant-workspaces', 'virtual-assistant'))
    expect(promptTexts.at(-1)?.text).toBe('follow-up turn 2')

    // Isolation remains enforced after live restore
    const ownerListAfterRestore = await owner.call('session.list')
    expect(ownerListAfterRestore.sessions.map((s: any) => s.id)).not.toContain(sessionId)

    await alice.close()
    await bob.close()
    await owner.close()
  })

  it('resumes workspace-scoped plugin engines with resumeNativeId, enforces jail on prompt/compact/native-fork after restart, and cleans up on close', async () => {
    const { fakeHome, ownerProject, familyRoot, familySub } = setupTestEnv()

    const openCalls: Array<{ sessionId: string; cwd: string; resumeNativeId?: string }> = []
    const promptTexts: string[] = []
    let compactCalls = 0
    let forkCalls = 0

    const createPlugin = (): LeworkHubPlugin => ({
      id: 'test.scoped-cli-persist',
      version: '1.0.0',
      register(ctx) {
        const adapter: EngineAdapter = {
          id: 'scoped-cli',
          displayName: 'Scoped CLI',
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
          openSession: async init => {
            openCalls.push({
              sessionId: init.sessionId,
              cwd: init.cwd,
              resumeNativeId: init.resumeNativeId,
            })
            let nativeId = init.resumeNativeId
            const session: EngineSession = {
              sessionId: init.sessionId,
              cwd: init.cwd,
              prompt: async (turnId, text) => {
                promptTexts.push(text)
                if (!nativeId) {
                  nativeId = 'native-thread-42'
                  init.onNativeSessionLinked?.(nativeId)
                }
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'message.assistant.delta',
                  messageId: `a_${turnId}`,
                  text: `ok:${text}`,
                })
                init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
                init.emit({ type: 'session.state', state: 'idle' })
              },
              compact: async () => {
                compactCalls++
              },
              fork: async () => {
                forkCalls++
                return { nativeSessionId: 'native-thread-fork-99' }
              },
              supportsNativeFork: () => true,
              setModel: async () => {},
              cancel: async () => {},
              respondPermission: async () => {},
              close: async () => {},
            }
            return session
          },
        }
        ctx.registerEngine(adapter)
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test-scope',
          resolveScope: ({ viewerRole }) =>
            viewerRole === 'family_member' ? { roots: [familyRoot] } : null,
        })
      },
    })

    // Boot 1: non-owner creates session inside jailed subdir + owner creates own plugin session
    let booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    const memberToken = `lework_dt.alice_cli_${Date.now()}`
    recordMemberToken(booted.srv, memberToken, 'tailscale:alice@example.com', 'Alice')
    let alice = await openRpc(booted.port, memberToken)
    let owner = await openRpc(booted.port, booted.cfg.token)

    const memberCreated = await alice.call('session.create', {
      engineId: 'scoped-cli',
      cwd: familySub,
    })
    const memberSessionId = memberCreated.session.id as string
    await alice.call('session.prompt', { sessionId: memberSessionId, text: 'turn 1 in jail' })
    await waitForIdle(alice.call, memberSessionId)

    const ownerCreated = await owner.call('session.create', {
      engineId: 'scoped-cli',
      cwd: ownerProject,
    })
    const ownerSessionId = ownerCreated.session.id as string
    await owner.call('session.prompt', { sessionId: ownerSessionId, text: 'owner plugin turn 1' })
    await waitForIdle(owner.call, ownerSessionId)

    await alice.close()
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    // Boot 2: verify both sessions survive restart and restore cleanly
    booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    alice = await openRpc(booted.port, memberToken)
    owner = await openRpc(booted.port, booted.cfg.token)

    expect((await alice.call('session.list')).sessions.map((s: any) => s.id)).toContain(memberSessionId)
    expect((await owner.call('session.list')).sessions.map((s: any) => s.id)).toContain(ownerSessionId)

    // Compact before any post-restart prompt works via ensureLiveSessionForControl + jailed roots
    await alice.call('session.compact', { sessionId: memberSessionId })
    expect(compactCalls).toBe(1)
    expect(openCalls.at(-1)).toEqual({
      sessionId: memberSessionId,
      cwd: familySub,
      resumeNativeId: 'native-thread-42',
    })

    // Turn 2 resumes nativeId without duplicating handoffContext
    await alice.call('session.prompt', { sessionId: memberSessionId, text: 'turn 2 in jail' })
    await waitForIdle(alice.call, memberSessionId, 2)
    expect(promptTexts.at(-1)).toBe('turn 2 in jail')

    // Native fork after restart also persists and stays jailed
    const forked = await alice.call('session.fork', {
      sessionId: memberSessionId,
      strategy: 'native',
    })
    expect(forkCalls).toBe(1)
    expect(forked.session.cwd).toBe(familySub)

    // Closing owner's plugin session removes it permanently across restart
    await owner.call('session.close', { sessionId: ownerSessionId })
    await alice.close()
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    owner = await openRpc(booted.port, booted.cfg.token)
    alice = await openRpc(booted.port, memberToken)
    expect((await owner.call('session.list')).sessions.map((s: any) => s.id)).not.toContain(ownerSessionId)
    expect((await alice.call('session.list')).sessions.map((s: any) => s.id)).toEqual(
      expect.arrayContaining([memberSessionId, forked.session.id]),
    )
    await alice.close()
    await owner.close()
  })

  it('avoids empty handoff prefix on empty persisted sessions and still injects fallback context for stateless plugin engines', async () => {
    const { fakeHome, ownerProject } = setupTestEnv()
    const promptTexts: string[] = []

    const createPlugin = (): LeworkHubPlugin => ({
      id: 'test.stateless-plugin',
      version: '1.0.0',
      register(ctx) {
        ctx.registerEngine({
          id: 'stateless-bot',
          displayName: 'Stateless Bot',
          kind: 'embedded',
          probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
          capabilities: () => ({
            permissions: false,
            images: false,
            modelSwitch: false,
            modes: false,
            history: false,
            cancel: true,
            requiresWorkspace: false,
          }),
          openSession: async init => ({
            sessionId: init.sessionId,
            cwd: init.cwd,
            prompt: async (turnId, text) => {
              promptTexts.push(text)
              init.emit({ type: 'session.state', state: 'running' })
              init.emit({
                type: 'message.assistant.delta',
                messageId: `a_${turnId}`,
                text: 'noted',
              })
              init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
              init.emit({ type: 'session.state', state: 'idle' })
            },
            cancel: async () => {},
            respondPermission: async () => {},
            close: async () => {},
          }),
        })
      },
    })

    // Boot 1: create empty session, restart immediately before any prompt
    let booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    let owner = await openRpc(booted.port, booted.cfg.token)
    const created = await owner.call('session.create', { engineId: 'stateless-bot', cwd: '' })
    const sessionId = created.session.id as string
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    // Boot 2: first prompt on restored empty session must NOT have an empty Prior task history prefix
    booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    owner = await openRpc(booted.port, booted.cfg.token)
    await owner.call('session.prompt', { sessionId, text: 'first real question' })
    await waitForIdle(owner.call, sessionId)
    expect(promptTexts.at(-1)).toBe('first real question')
    await owner.close()
    await booted.srv.stop()
    servers.pop()

    // Boot 3: second prompt on stateless engine DOES receive fallback handoffContext
    booted = await bootServer({ ownerProject, fakeHome, plugins: [createPlugin()] })
    owner = await openRpc(booted.port, booted.cfg.token)
    await owner.call('session.prompt', { sessionId, text: 'second question' })
    await waitForIdle(owner.call, sessionId, 2)
    expect(promptTexts.at(-1)).toContain('first real question')
    expect(promptTexts.at(-1)).toContain('second question')
    await owner.close()
  })
})
