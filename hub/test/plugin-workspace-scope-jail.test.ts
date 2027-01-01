import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

async function openRpc(port: number, token: string) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  const notifications: Array<{ method: string; params: unknown }> = []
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
    client: { name: 'test-client', version: '1.0.0', platform: 'ios', supportsEmbeddedPortals: true },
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

function createFakeSandboxEngine(recordedCwds: string[]): EngineAdapter {
  return {
    id: 'sandbox-agent',
    displayName: 'Sandbox Agent',
    kind: 'embedded',
    probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
    capabilities: () => ({
      permissions: true,
      images: true,
      modelSwitch: false,
      modes: false,
      history: true,
      cancel: true,
      requiresWorkspace: false,
    }),
    openSession: async init => {
      recordedCwds.push(init.cwd)
      const session: EngineSession = {
        sessionId: init.sessionId,
        cwd: init.cwd,
        prompt: async turnId => {
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        cancel: async () => {},
        respondPermission: async () => {},
        close: async () => {},
      }
      return session
    },
  }
}

describe('Plugin WorkspaceScopeProvider strict root jail for non-owner viewers', () => {
  const prevHome = process.env.LEWORK_HOME
  const tempDirs: string[] = []
  const servers: HubServer[] = []

  afterEach(async () => {
    for (const srv of servers.splice(0)) {
      await srv.stop().catch(() => {})
    }
    if (prevHome === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = prevHome
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
    vi.unstubAllEnvs()
  })

  it('enforces realpath root jail on workspace.list, fs.list, fs.read, workspace.files, host.browseDirs, and session cwd while blocking symlink escapes and host methods', async () => {
    const tmpBase = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-jail-test-'))
    tempDirs.push(tmpBase)
    const leworkHome = path.join(tmpBase, 'lework-home')
    const ownerProject = path.join(tmpBase, 'owner-secret-repo')
    const ownerExtraProject = path.join(tmpBase, 'owner-second-repo')
    const familyRoot = path.join(tmpBase, 'sandbox-workspace')
    const familySub = path.join(familyRoot, 'travel-plan')
    const familyNested = path.join(familySub, 'day1')
    const familySub2 = path.join(familyRoot, 'study-notes')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(ownerProject, { recursive: true })
    fs.mkdirSync(ownerExtraProject, { recursive: true })
    fs.mkdirSync(familyNested, { recursive: true })
    fs.mkdirSync(familySub2, { recursive: true })

    const ownerSecretFile = path.join(ownerProject, 'secret.txt')
    fs.writeFileSync(ownerSecretFile, 'TOP_SECRET_OWNER_DATA', 'utf8')
    const allowedFile = path.join(familySub, 'plan.md')
    fs.writeFileSync(allowedFile, '# Tokyo Trip', 'utf8')
    fs.writeFileSync(path.join(familyNested, 'schedule.txt'), '09:00 Coffee', 'utf8')
    const jailedEnvFile = path.join(familySub, '.env.local')
    fs.writeFileSync(jailedEnvFile, 'SECRET=123', 'utf8')

    // Plant malicious container-side symlinks attempting to escape to owner files/dirs!
    const symlinkEscapeFile = path.join(familySub, 'escape-secret.txt')
    const symlinkEscapeDir = path.join(familyRoot, 'escape-owner-dir')
    fs.symlinkSync(ownerSecretFile, symlinkEscapeFile)
    fs.symlinkSync(ownerProject, symlinkEscapeDir)

    process.env.LEWORK_HOME = leworkHome
    vi.stubEnv('HOME', tmpBase)
    const cfg = loadOrCreateConfig({
      port: 0,
      host: '127.0.0.1',
      workspaceRoots: [ownerProject],
    })
    cfg.projects = [ownerProject]

    const recordedCwds: string[] = []
    const plugin: LeworkHubPlugin = {
      id: 'test.scoped-sandbox',
      version: '0.1.0',
      register(ctx) {
        ctx.registerEngine(createFakeSandboxEngine(recordedCwds))
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test-scope',
          resolveScope: ({ viewerRole, viewerSubject }) => {
            if (viewerRole === 'family_member' && viewerSubject === 'tailscale:member@example.com') {
              // Include forbidden roots (/, homedir) to confirm Hub kernel strips them safely!
              return { roots: [familyRoot, '/', os.homedir()] }
            }
            return null
          },
        })
      },
    }

    const hub = new HubServer({
      config: cfg,
      hostInspector: new HostTaskInspector(),
      plugins: [plugin],
      configFilePath: null,
    })
    servers.push(hub)
    const { port } = await hub.start()

    const memberToken = `lework_dt.member_${Date.now()}`
    const strangerToken = `lework_dt.stranger_${Date.now()}`
    ;(hub as any).deviceAuth.issued.record(
      memberToken,
      'tailscale:member@example.com',
      'Member',
      Date.now() + 3600_000,
      'family_member',
    )
    ;(hub as any).deviceAuth.issued.record(
      strangerToken,
      'tailscale:other@example.com',
      'Other',
      Date.now() + 3600_000,
      'family_member',
    )

    const ownerClient = await openRpc(port, cfg.token)
    const memberClient = await openRpc(port, memberToken)
    const strangerClient = await openRpc(port, strangerToken)

    try {
      const realFamilyRoot = fs.realpathSync(familyRoot)
      const realFamilySub = fs.realpathSync(familySub)
      const realFamilySub2 = fs.realpathSync(familySub2)
      const realOwnerProject = fs.realpathSync(ownerProject)

      // 1. workspace.list returns ONLY jailed root + valid child dirs (no owner repo, no symlink escape)
      const memberWs = await memberClient.call('workspace.list')
      const wsPaths = memberWs.workspaces.map((w: { path: string }) => w.path)
      expect(wsPaths).toContain(realFamilyRoot)
      expect(wsPaths).toContain(realFamilySub)
      expect(wsPaths).toContain(realFamilySub2)
      expect(wsPaths).not.toContain(realOwnerProject)
      expect(wsPaths.some((p: string) => p.includes('escape-owner-dir'))).toBe(false)
      expect(memberWs.workspaces.find((w: { path: string }) => w.path === realFamilyRoot)?.pinned).toBe(true)

      // Unauthorized member (no scoped roots) fails closed everywhere
      const strangerWs = await strangerClient.call('workspace.list')
      expect(strangerWs.workspaces).toEqual([])
      await expect(strangerClient.call('fs.list', { path: realFamilyRoot })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })
      await expect(strangerClient.call('fs.read', { path: allowedFile })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })
      await expect(strangerClient.call('host.browseDirs', {})).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })

      // 2. fs.list inside jail works, filters symlink escapes, and rejects external dirs
      const listed = await memberClient.call('fs.list', { path: realFamilySub })
      const listedNames = listed.entries.map((e: { name: string }) => e.name)
      expect(listedNames).toContain('plan.md')
      expect(listedNames).toContain('day1')
      expect(listedNames).not.toContain('escape-secret.txt')
      expect(listedNames).not.toContain('.env.local')

      await expect(memberClient.call('fs.list', { path: realOwnerProject })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
      await expect(memberClient.call('fs.list', { path: symlinkEscapeDir })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 3. fs.read inside jail works; external files, symlink escapes, ~ shortcuts, .., and .env are all blocked
      const readOk = await memberClient.call('fs.read', { path: allowedFile })
      expect(readOk.content).toBe('# Tokyo Trip')

      for (const badPath of [
        ownerSecretFile,
        symlinkEscapeFile,
        jailedEnvFile,
        `${realFamilySub}/../../owner-secret-repo/secret.txt`,
        '~/.zshrc',
      ]) {
        await expect(memberClient.call('fs.read', { path: badPath })).rejects.toMatchObject({
          code: ErrorCode.PathNotAllowed,
        })
      }

      // 4. host.browseDirs starts at jail root, hides host home/parent, filters symlink escapes, rejects outside
      const browseRoot = await memberClient.call('host.browseDirs', {})
      expect(browseRoot.path).toBe(realFamilyRoot)
      expect(browseRoot.homePath).toBe(realFamilyRoot)
      expect(browseRoot.parentPath).toBeUndefined()
      expect(browseRoot.canCreateDirectory).not.toBe(true)
      expect(browseRoot.quickPaths.map((q: { path: string }) => q.path)).toEqual([realFamilyRoot])
      expect(browseRoot.entries.map((e: { name: string }) => e.name)).toEqual(['study-notes', 'travel-plan'])

      const browseNested = await memberClient.call('host.browseDirs', { path: realFamilySub })
      expect(browseNested.path).toBe(realFamilySub)
      expect(browseNested.parentPath).toBe(realFamilyRoot)

      await expect(memberClient.call('host.browseDirs', { path: path.dirname(realFamilyRoot) })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
      await expect(memberClient.call('host.browseDirs', { path: realOwnerProject })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 5. workspace.files inside jail works and rejects outside
      const searchOk = await memberClient.call('workspace.files', { path: realFamilySub, query: 'plan' })
      expect(searchOk.files).toContain('plan.md')
      expect(searchOk.files).not.toContain('escape-secret.txt')
      await expect(memberClient.call('workspace.files', { path: realOwnerProject })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 6. session.create & session.setWorkspace accept jailed subdirs, reject outside/symlink/worktree
      const created = await memberClient.call('session.create', {
        engineId: 'sandbox-agent',
        cwd: realFamilySub,
      })
      expect(created.session.cwd).toBe(realFamilySub)
      expect(recordedCwds).toEqual([realFamilySub])

      const moved = await memberClient.call('session.setWorkspace', {
        sessionId: created.session.id,
        cwd: realFamilySub2,
      })
      expect(moved.session.cwd).toBe(realFamilySub2)

      await expect(
        memberClient.call('session.create', { engineId: 'sandbox-agent', cwd: realOwnerProject }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        memberClient.call('session.create', { engineId: 'sandbox-agent', cwd: symlinkEscapeDir }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        memberClient.call('session.create', { engineId: 'sandbox-agent', cwd: realFamilySub, useWorktree: true }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      await expect(
        memberClient.call('session.setWorkspace', { sessionId: created.session.id, cwd: realOwnerProject }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })

      // 7. Privileged host methods stay owner-only even with a workspace scope (read-only git.status stays jailed)
      const jailedGit = await memberClient.call('git.status', { path: realFamilySub })
      expect(jailedGit.isGitRepo).toBe(false)
      await expect(memberClient.call('git.status', { path: realOwnerProject })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
      for (const [method, params] of [
        ['workspace.add', { path: realFamilySub }],
        ['workspace.remove', { path: realOwnerProject }],
        ['host.createDir', { parentPath: realFamilyRoot, name: 'not-allowed' }],
        ['terminal.open', { cwd: realFamilySub }],
        ['git.commit', { path: realFamilySub, message: 'blocked' }],
        ['git.push', { path: realFamilySub }],
      ] as const) {
        await expect(memberClient.call(method, params)).rejects.toMatchObject({
          code: ErrorCode.Unauthorized,
        })
      }

      // 8. Owner adding a project must NOT broadcast owner workspaces to connected family_member
      memberClient.notifications.length = 0
      await ownerClient.call('workspace.add', { path: ownerExtraProject })
      await new Promise(resolve => setTimeout(resolve, 60))
      expect(memberClient.notifications.filter(n => n.method === 'workspaces.updated')).toEqual([])
      expect(cfg.projects).not.toContain(realFamilySub)
      expect(cfg.projects).not.toContain(realFamilySub2)
    } finally {
      await Promise.all([ownerClient.close(), memberClient.close(), strangerClient.close()])
    }
  })
})
