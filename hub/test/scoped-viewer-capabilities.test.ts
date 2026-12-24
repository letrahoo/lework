import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

async function openRpc(port: number, token: string, platform = 'macos') {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  const notifications: Array<{ method: string; params: any }> = []
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as {
      id?: string
      method?: string
      params?: any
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
    client: { name: 'test-client', version: '1.0.0', platform, supportsEmbeddedPortals: true },
  })
  return {
    hello,
    call,
    notifications,
    close: () =>
      new Promise<void>(resolve => {
        if (ws.readyState === WebSocket.CLOSED) return resolve()
        ws.once('close', () => resolve())
        ws.close()
      }),
  }
}

function initGitRepo(dir: string, filename: string, initialContent: string, modifiedContent?: string) {
  fs.mkdirSync(dir, { recursive: true })
  execFileSync('git', ['init', '-b', 'main'], { cwd: dir, stdio: 'ignore' })
  execFileSync('git', ['config', 'user.email', 'test@example.com'], { cwd: dir, stdio: 'ignore' })
  execFileSync('git', ['config', 'user.name', 'Test User'], { cwd: dir, stdio: 'ignore' })
  fs.writeFileSync(path.join(dir, filename), initialContent, 'utf8')
  execFileSync('git', ['add', filename], { cwd: dir, stdio: 'ignore' })
  execFileSync('git', ['commit', '-m', 'init'], { cwd: dir, stdio: 'ignore' })
  if (modifiedContent !== undefined) {
    fs.writeFileSync(path.join(dir, filename), modifiedContent, 'utf8')
  }
}

describe('Scoped non-owner workspace, artifacts, attention routing, and automations', () => {
  const servers: HubServer[] = []
  const tempDirs: string[] = []
  const originalLeworkHome = process.env.LEWORK_HOME

  afterEach(async () => {
    while (servers.length > 0) {
      await servers.pop()!.stop()
    }
    if (originalLeworkHome === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = originalLeworkHome
    while (tempDirs.length > 0) {
      fs.rmSync(tempDirs.pop()!, { recursive: true, force: true })
    }
  })

  it('supports virtualMounts translation, jailed fs.mkdir, ceiling-jailed read-only git, plugin artifact dirs, per-subject attention, and per-subject automations', async () => {
    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-scoped-parity-'))
    tempDirs.push(tmp)
    const leworkHome = path.join(tmp, 'lework-home')
    const hostFakeHome = path.join(tmp, 'host-home')
    const ownerParentRepo = path.join(tmp, 'owner-parent-repo')
    const aliceRoot = path.join(ownerParentRepo, 'nested-alice-jail')
    const aliceNotes = path.join(aliceRoot, 'notes')
    const aliceGitProj = path.join(aliceRoot, 'projects', 'diary-repo')
    const aliceArtifactDir = path.join(tmp, 'alice-isolated-brain', 'native-alice-1')
    const hostAgyArtifactDir = path.join(hostFakeHome, '.gemini', 'antigravity-cli', 'brain', 'native-alice-1')
    const bobRoot = path.join(tmp, 'bob-jail')
    const automationDataDir = path.join(tmp, 'automations-data')

    // Parent directory IS a git repo belonging to owner; Alice's jail sits inside it to verify GIT_CEILING_DIRECTORIES!
    initGitRepo(ownerParentRepo, 'OWNER_SECRET.md', 'TOP_SECRET_OWNER_DATA\n', 'TOP_SECRET_MODIFIED\n')
    fs.mkdirSync(aliceNotes, { recursive: true })
    fs.writeFileSync(path.join(aliceNotes, 'plan.md'), '# Alice Plan\nEat well\n', 'utf8')
    initGitRepo(aliceGitProj, 'entry.md', 'day 1\n', 'day 1\nday 2\n')
    fs.mkdirSync(aliceArtifactDir, { recursive: true })
    fs.writeFileSync(path.join(aliceArtifactDir, 'weekly_report.md'), '# Weekly Health Report\nAll good.\n', 'utf8')
    fs.mkdirSync(hostAgyArtifactDir, { recursive: true })
    fs.writeFileSync(path.join(hostAgyArtifactDir, 'owner_brain.md'), '# OWNER HOST ARTIFACT\n', 'utf8')
    fs.mkdirSync(bobRoot, { recursive: true })

    process.env.LEWORK_HOME = leworkHome
    const realAliceRoot = fs.realpathSync(aliceRoot)
    const realAliceNotes = fs.realpathSync(aliceNotes)
    const realAliceGitProj = fs.realpathSync(aliceGitProj)
    const realOwnerRepo = fs.realpathSync(ownerParentRepo)
    const realBobRoot = fs.realpathSync(bobRoot)

    const aliceSubject = 'tailscale:alice@family.test'
    const bobSubject = 'tailscale:bob@family.test'
    const promptCalls: Array<{ sessionId: string; cwd: string; text: string; viewerSubject?: string }> = []

    const scopedAgentAdapter: EngineAdapter = {
      id: 'isolated-agent',
      displayName: 'Isolated Agent',
      kind: 'embedded',
      probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
      capabilities: () => ({
        permissions: true,
        images: true,
        modelSwitch: false,
        modes: false,
        history: true,
        cancel: true,
        requiresWorkspace: true,
      }),
      resolveArtifactDir: ({ nativeId }) => {
        if (nativeId === 'native-alice-1') return aliceArtifactDir
        return undefined
      },
      openSession: async init => {
        init.onNativeSessionLinked?.('native-alice-1')
        const session: EngineSession = {
          sessionId: init.sessionId,
          cwd: init.cwd,
          prompt: async (turnId, text, _imgs, _files, turnContext) => {
            promptCalls.push({
              sessionId: init.sessionId,
              cwd: init.cwd,
              text,
              viewerSubject: turnContext?.viewerSubject,
            })
            init.emit({ type: 'message.assistant.delta', messageId: `m_${turnId}`, text: `OK:${text.slice(0, 24)}` })
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          },
          cancel: async () => {},
          respondPermission: async () => {},
          close: async () => {},
        }
        return session
      },
    }

    const plugin: LeworkHubPlugin = {
      id: 'test.scoped-parity',
      version: '1.0.0',
      register(ctx) {
        ctx.registerEngine(scopedAgentAdapter)
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test.scope',
          resolveScope({ viewerRole, viewerSubject }) {
            if (viewerRole === 'owner') return { roots: [] }
            if (viewerSubject === aliceSubject) {
              return {
                roots: [realAliceRoot],
                virtualMounts: [{ containerPrefix: '/workspace', hostRoot: realAliceRoot }],
              }
            }
            if (viewerSubject === bobSubject) {
              return {
                roots: [realBobRoot],
                virtualMounts: [{ containerPrefix: '/workspace', hostRoot: realBobRoot }],
              }
            }
            return { roots: [] }
          },
        })
      },
    }

    const cfg = loadOrCreateConfig()
    cfg.port = 0
    cfg.host = '127.0.0.1'
    cfg.workspaceRoots = [realOwnerRepo]

    const srv = new HubServer({
      config: cfg,
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: hostFakeHome }),
      plugins: [plugin],
      automationDataDir,
      configFilePath: null,
    })
    servers.push(srv)
    const { port } = await srv.start()

    const aliceToken = 'lework_dt.alice_scoped_parity'
    const bobToken = 'lework_dt.bob_scoped_parity'
    const unscopedToken = 'lework_dt.unscoped_viewer'
    const issued = (srv as any).deviceAuth.issued
    issued.record(aliceToken, aliceSubject, 'Alice', Date.now() + 60_000, 'family_member')
    issued.record(bobToken, bobSubject, 'Bob', Date.now() + 60_000, 'family_member')
    issued.record(unscopedToken, 'tailscale:stranger@family.test', 'Stranger', Date.now() + 60_000, 'family_member')

    const owner = await openRpc(port, cfg.token)
    const alice = await openRpc(port, aliceToken)
    const bob = await openRpc(port, bobToken)
    const stranger = await openRpc(port, unscopedToken)

    try {
      // 1. Capabilities check
      expect(alice.hello.capabilities).toEqual(
        expect.arrayContaining([
          'workspace.fs-readonly.v1',
          'workspace.fs-mkdir.v1',
          'workspace.git-readonly.v1',
          'session.moveWorkspace.v1',
          'client.attention.v1',
          'feature.automations.v1',
        ]),
      )
      expect(stranger.hello.capabilities).not.toContain('workspace.fs-mkdir.v1')
      expect(stranger.hello.capabilities).not.toContain('workspace.git-readonly.v1')
      expect(stranger.hello.capabilities).not.toContain('client.attention.v1')

      // 2. Virtual mount `/workspace/...` translation & traversal rejection
      const vList = await alice.call('fs.list', { path: '/workspace/notes' })
      expect(vList.path).toBe(realAliceNotes)
      expect(vList.entries.map((e: any) => e.name)).toContain('plan.md')

      const vRead = await alice.call('fs.read', { path: '/workspace/notes/plan.md' })
      expect(vRead.content).toContain('Alice Plan')

      await expect(alice.call('fs.read', { path: '/workspace/../OWNER_SECRET.md' })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 3. Jailed fs.mkdir works inside `/workspace` and rejects traversal/sensitive/duplicate
      const createdDir = await alice.call('fs.mkdir', { parentPath: '/workspace', name: 'health-logs' })
      expect(createdDir.path).toBe(path.join(realAliceRoot, 'health-logs'))
      expect(createdDir.entry.isDirectory).toBe(true)
      expect(createdDir.workspaces.map((w: any) => w.path)).toContain(path.join(realAliceRoot, 'health-logs'))

      await expect(alice.call('fs.mkdir', { parentPath: '/workspace', name: 'health-logs' })).rejects.toMatchObject({
        code: ErrorCode.Conflict,
      })
      await expect(alice.call('fs.mkdir', { parentPath: '/workspace', name: '.ssh' })).rejects.toMatchObject({
        code: ErrorCode.InvalidParams,
      })
      await expect(alice.call('fs.mkdir', { parentPath: '/workspace', name: '../escape' })).rejects.toMatchObject({
        code: ErrorCode.InvalidParams,
      })
      await expect(alice.call('fs.mkdir', { parentPath: realOwnerRepo, name: 'pwn' })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 4. Ceiling-jailed read-only git:
      //    4a. Non-git folder inside owner's host git repo MUST return isGitRepo: false (no parent repo leak!)
      const ceilingStatus = await alice.call('git.status', { path: '/workspace/notes' })
      expect(ceilingStatus.isGitRepo).toBe(false)
      expect(ceilingStatus.files).toEqual([])
      expect(ceilingStatus.ghAvailable).not.toBe(true)

      //    4b. Git repo inside Alice's jail returns status & diff with ghAvailable: false
      const jailedGitStatus = await alice.call('git.status', { path: '/workspace/projects/diary-repo' })
      expect(jailedGitStatus.isGitRepo).toBe(true)
      expect(jailedGitStatus.ghAvailable).toBe(false)
      expect(jailedGitStatus.files.map((f: any) => f.path)).toContain('entry.md')

      const jailedGitDiff = await alice.call('git.diff', {
        path: '/workspace/projects/diary-repo',
        filePath: 'entry.md',
      })
      expect(jailedGitDiff.diff).toContain('+day 2')

      //    4c. Git write & GitHub PR methods remain strictly Unauthorized
      for (const [m, p] of [
        ['git.stage', { path: realAliceGitProj, all: true }],
        ['git.commit', { path: realAliceGitProj, message: 'nope' }],
        ['git.push', { path: realAliceGitProj }],
        ['github.prList', { path: realAliceGitProj }],
      ] as const) {
        await expect(alice.call(m, p)).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      }

      // 5. Generic plugin resolveArtifactDir isolates non-owner artifacts from host ~/.gemini
      const aliceSession = (
        await alice.call('session.create', {
          engineId: 'isolated-agent',
          cwd: '/workspace/notes',
        })
      ).session
      expect(aliceSession.cwd).toBe(realAliceNotes)

      const arts = await alice.call('artifact.list', { sessionId: aliceSession.id })
      const artIds = arts.artifacts.map((a: any) => a.id)
      expect(artIds).toContain('plugin_file:weekly_report.md')
      expect(artIds.some((id: string) => id.includes('owner_brain.md'))).toBe(false)

      const readArt = await alice.call('artifact.read', {
        sessionId: aliceSession.id,
        artifactId: 'plugin_file:weekly_report.md',
      })
      expect(readArt.content).toContain('Weekly Health Report')

      // 6. Per-subject isolated attention routing (zero cross-user alert leak!)
      await expect(stranger.call('client.registerAttention', { kind: 'desktop' })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })
      expect(await owner.call('client.registerAttention', { kind: 'desktop' })).toEqual({ ok: true })
      expect(await alice.call('client.registerAttention', { kind: 'desktop' })).toEqual({ ok: true })
      expect(await bob.call('client.registerAttention', { kind: 'desktop' })).toEqual({ ok: true })

      // Adjust minTurnDurationMs=0 for owner notifications so quick turns trigger immediately
      await owner.call('notification.updateSettings', { minTurnDurationMs: 0 })
      owner.notifications.length = 0
      alice.notifications.length = 0
      bob.notifications.length = 0

      // Alice runs a turn (unsubscribed or quick) -> ONLY Alice receives notification.push!
      await alice.call('stream.unsubscribe', { sessionId: aliceSession.id })
      await alice.call('session.prompt', { sessionId: aliceSession.id, text: 'check my health' })
      await vi.waitFor(() => {
        expect(alice.notifications.some(n => n.method === 'notification.push')).toBe(true)
      })
      await new Promise(r => setTimeout(r, 60))
      expect(owner.notifications.filter(n => n.method === 'notification.push')).toEqual([])
      expect(bob.notifications.filter(n => n.method === 'notification.push')).toEqual([])

      // 7. Per-subject isolated automations
      //    7a. Worktree strategy & host CLI engine are rejected for non-owner
      await expect(
        alice.call('automation.upsert', {
          automation: {
            name: 'Forbidden Worktree',
            prompt: 'test',
            cwd: '/workspace/projects/diary-repo',
            engineId: 'isolated-agent',
            workspaceStrategy: 'worktree',
            schedule: { kind: 'recurring', cron: '0 9 * * *' },
          },
        }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      await expect(
        alice.call('automation.upsert', {
          automation: {
            name: 'Forbidden Host Engine',
            prompt: 'test',
            cwd: '/workspace/notes',
            engineId: 'mock',
            schedule: { kind: 'recurring', cron: '0 9 * * *' },
          },
        }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      //    7b. Alice creates & runs her own direct automation; Owner & Bob cannot see or touch it
      owner.notifications.length = 0
      alice.notifications.length = 0
      bob.notifications.length = 0

      const upserted = await alice.call('automation.upsert', {
        automation: {
          name: '每日健康简报',
          prompt: '总结昨日睡眠与步数',
          cwd: '/workspace/notes',
          engineId: 'isolated-agent',
          notifyPolicy: 'always',
          smartTriage: false,
          schedule: { kind: 'recurring', cron: '30 8 * * *' },
        },
      })
      const autoId = upserted.automation.id as string
      expect(upserted.automation.workspaceStrategy).toBe('direct')
      expect(upserted.automation.cwd).toBe(realAliceNotes)
      expect((upserted.automation as any).ownerSubject).toBeUndefined()

      expect((await alice.call('automation.list')).automations.map((a: any) => a.id)).toEqual([autoId])
      expect((await owner.call('automation.list')).automations).toEqual([])
      expect((await bob.call('automation.list')).automations).toEqual([])

      await expect(bob.call('automation.delete', { automationId: autoId })).rejects.toMatchObject({
        code: ErrorCode.NotFound,
      })
      await expect(owner.call('automation.toggle', { automationId: autoId, enabled: false })).rejects.toMatchObject({
        code: ErrorCode.NotFound,
      })

      // Trigger manual run and verify isolated execution, broadcast, and notification
      const { run } = await alice.call('automation.runNow', { automationId: autoId })
      await vi.waitFor(async () => {
        const runsRes = await alice.call('automation.runs', { automationId: autoId })
        expect(runsRes.runs[0]?.status).toBe('succeeded')
      })
      await vi.waitFor(() => {
        expect(
          alice.notifications.some(
            n => n.method === 'notification.push' && String(n.params?.alert?.title ?? '').includes('每日健康简报'),
          ),
        ).toBe(true)
      })
      expect(promptCalls.some(p => p.viewerSubject === aliceSubject && p.cwd === realAliceNotes)).toBe(true)

      // Owner & Bob received ZERO automation.updated, automation.runUpdated, or notification.push from Alice!
      await new Promise(r => setTimeout(r, 60))
      expect(owner.notifications.filter(n => n.method.startsWith('automation.') || n.method === 'notification.push')).toEqual([])
      expect(bob.notifications.filter(n => n.method.startsWith('automation.') || n.method === 'notification.push')).toEqual([])
      expect((await owner.call('automation.runs')).runs).toEqual([])
      expect((await bob.call('automation.runs')).runs).toEqual([])
    } finally {
      await Promise.all([owner.close(), alice.close(), bob.close(), stranger.close()])
    }
  }, 20_000)
})
