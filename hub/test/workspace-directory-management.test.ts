import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION, type Workspace } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { browseHostDirectories } from '../src/storage/workspace-fs.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return fs.realpathSync(dir)
}

class RpcClient {
  private ws!: WebSocket
  private nextId = 1
  private readonly pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
  readonly workspaceNotifications: Workspace[][] = []

  async connect(url: string): Promise<void> {
    this.ws = new WebSocket(url, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      this.ws.once('open', () => resolve())
      this.ws.once('error', reject)
    })
    this.ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const p = this.pending.get(msg.id)
        if (!p) return
        this.pending.delete(msg.id)
        if (msg.error) p.reject(msg.error)
        else p.resolve(msg.result)
        return
      }
      if (msg.method === 'workspaces.updated' && Array.isArray(msg.params?.workspaces)) {
        this.workspaceNotifications.push(msg.params.workspaces as Workspace[])
      }
    })
  }

  call<T = any>(method: string, params?: unknown): Promise<T> {
    const id = this.nextId++
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
    })
  }

  close(): void {
    this.ws?.close()
  }
}

describe('Workspace directory browsing, hot-add/remove & config compatibility', () => {
  const servers: HubServer[] = []
  const clients: RpcClient[] = []

  afterEach(async () => {
    while (clients.length > 0) {
      clients.pop()?.close()
    }
    while (servers.length > 0) {
      await servers.pop()?.stop()
    }
    while (tempDirs.length > 0) {
      const dir = tempDirs.pop()!
      fs.rmSync(dir, { recursive: true, force: true })
    }
    vi.unstubAllEnvs()
  })

  it('preserves backward compatibility with legacy config.json without projects and avoids expanding Git repo roots', () => {
    const root = makeTempDir('lework-legacy-cfg-')
    const leworkHome = path.join(root, '.lework')
    const workDir = path.join(root, 'work')
    const geckoRepo = path.join(workDir, 'gecko')
    const legacyGitRoot = path.join(root, 'standalone-repo')
    const legacyGitRootSrc = path.join(legacyGitRoot, 'src')
    fs.mkdirSync(path.join(geckoRepo, '.git'), { recursive: true })
    fs.mkdirSync(path.join(legacyGitRoot, '.git'), { recursive: true })
    fs.mkdirSync(legacyGitRootSrc, { recursive: true })
    fs.mkdirSync(leworkHome, { recursive: true })

    // Legacy config.json written by an older Hub version (no `projects` key, plus extra custom field)
    const cfgPath = path.join(leworkHome, 'config.json')
    fs.writeFileSync(
      cfgPath,
      JSON.stringify({
        hubId: 'hub_legacy_compat',
        name: 'LegacyDevbox',
        role: 'master',
        host: '127.0.0.1',
        port: 0,
        token: 'legacy_secret_token_123456',
        workspaceRoots: [workDir, legacyGitRoot],
        cpaEndpoint: 'http://127.0.0.1:8317',
      }),
      'utf8',
    )

    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    try {
      const cfg = loadOrCreateConfig()
      expect(cfg.hubId).toBe('hub_legacy_compat')
      expect(cfg.workspaceRoots).toEqual([workDir, legacyGitRoot])
      expect(cfg.projects).toBeUndefined()

      const server = new HubServer({
        config: cfg,
        adapters: [new DiagnosticEchoAdapter()],
        hostInspector: new HostTaskInspector({ homeDir: root }),
        configFilePath: cfgPath,
        browseHomeDir: root,
      })
      servers.push(server)

      const discovered = server.discoverWorkspaces()
      const paths = discovered.map(w => w.path)
      expect(paths).toContain(geckoRepo)
      expect(paths).toContain(legacyGitRoot)
      // Must NOT expand internal `src/` of a legacy Git repo workspaceRoot
      expect(paths).not.toContain(legacyGitRootSrc)
      expect(discovered.find(w => w.path === geckoRepo)?.isGitRepo).toBe(true)
      expect(discovered.find(w => w.path === geckoRepo)?.pinned).toBeUndefined()
    } finally {
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })

  it('browses host subdirectories safely, hot-adds/removes projects without restarting Hub, persists config, and broadcasts updates', async () => {
    const root = makeTempDir('lework-ws-manage-')
    const fakeHome = path.join(root, 'home-user')
    vi.stubEnv('HOME', fakeHome)
    const leworkHome = path.join(root, 'lework-data')
    const workDir = path.join(fakeHome, 'work')
    const existingRepo = path.join(workDir, 'existing-repo')
    const customParent = path.join(fakeHome, 'custom-space')
    const customRepo = path.join(customParent, 'my-service')
    const customSubdir = path.join(customRepo, 'packages', 'api')
    const hiddenDir = path.join(fakeHome, '.hidden-dir')

    fs.mkdirSync(path.join(existingRepo, '.git'), { recursive: true })
    fs.mkdirSync(path.join(customRepo, '.git'), { recursive: true })
    fs.mkdirSync(customSubdir, { recursive: true })
    fs.mkdirSync(hiddenDir, { recursive: true })
    fs.writeFileSync(path.join(fakeHome, 'README.txt'), 'secret-file-must-not-be-listed', 'utf8')
    fs.mkdirSync(leworkHome, { recursive: true })

    // Pre-populate config.json with an extra key from another service/newer version to verify non-destructive patch
    const cfgPath = path.join(leworkHome, 'config.json')
    fs.writeFileSync(
      cfgPath,
      JSON.stringify({
        hubId: 'hub_manage_test',
        name: 'CloudDevbox',
        role: 'master',
        host: '127.0.0.1',
        port: 0,
        token: 'manage_secret_token_123456',
        workspaceRoots: [workDir],
        cpaEndpoint: 'http://127.0.0.1:8317',
        futureServiceFlag: 'keep-me-intact',
      }),
      'utf8',
    )

    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    try {
      const server = new HubServer({
        config: {
          hubId: 'hub_manage_test',
          name: 'CloudDevbox',
          role: 'master',
          host: '127.0.0.1',
          port: 0,
          token: 'manage_secret_token_123456',
          workspaceRoots: [workDir],
          cpaEndpoint: 'http://127.0.0.1:8317',
        },
        adapters: [new DiagnosticEchoAdapter()],
        hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
        configFilePath: cfgPath,
        browseHomeDir: fakeHome,
      })
      servers.push(server)
      const { port } = await server.start()

      const c1 = new RpcClient()
      const c2 = new RpcClient()
      clients.push(c1, c2)
      await c1.connect(`wss://127.0.0.1:${port}/v1/ws`)
      await c2.connect(`wss://127.0.0.1:${port}/v1/ws`)

      const hello = await c1.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: 'manage_secret_token_123456',
        client: { name: 'test-desktop', version: '0.9.12', platform: 'darwin' },
      })
      expect(hello.capabilities).toContain('workspace.manage.v1')
      await c2.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: 'manage_secret_token_123456',
        client: { name: 'test-mobile', version: '0.9.12', platform: 'ios' },
      })

      // 1. Default host.browseDirs starts at homeDir, omits files & dotfiles, includes quickPaths
      const homeBrowse = await c1.call('host.browseDirs', {})
      expect(homeBrowse.path).toBe(fakeHome)
      expect(homeBrowse.homePath).toBe(fakeHome)
      expect(homeBrowse.entries.map((e: any) => e.name)).toEqual(['custom-space', 'work'])
      expect(homeBrowse.quickPaths.map((q: any) => q.name)).toContain('~')
      expect(homeBrowse.quickPaths.map((q: any) => q.name)).toContain('work')

      // Creating in home is distinct from adding a project or granting general file access.
      expect(homeBrowse.canCreateDirectory).toBe(true)
      const previousUpdates = c1.workspaceNotifications.length
      const newDir = await c1.call('host.createDir', { parentPath: homeBrowse.path, name: 'new-project' })
      expect(newDir).toMatchObject({ path: path.join(fakeHome, 'new-project'), parentPath: fakeHome, entries: [] })
      expect((await c1.call('workspace.list')).workspaces.map((w: Workspace) => w.path)).not.toContain(newDir.path)
      expect(c1.workspaceNotifications).toHaveLength(previousUpdates)
      expect(JSON.parse(fs.readFileSync(cfgPath, 'utf8')).projects).toBeUndefined()
      await expect(c1.call('fs.mkdir', { parentPath: newDir.path, name: 'unregistered' })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      const gate = server['sessionManager'].updateGate
      gate.enterFence()
      try {
        expect((await c1.call('host.browseDirs', { path: newDir.path })).path).toBe(newDir.path)
        await expect(c1.call('host.createDir', { parentPath: newDir.path, name: 'later' })).rejects.toMatchObject({
          code: ErrorCode.Conflict,
        })
        expect(fs.readdirSync(newDir.path)).toEqual([])
      } finally {
        gate.releaseFence()
      }

      // 2. Supports ~/... expansion & flags Git repositories
      const subBrowse = await c1.call('host.browseDirs', { path: '~/custom-space' })
      expect(subBrowse.path).toBe(customParent)
      expect(subBrowse.parentPath).toBe(fakeHome)
      expect(subBrowse.entries).toEqual([
        { name: 'my-service', path: customRepo, isGitRepo: true },
      ])

      // 3. Rejects traversal, "/" and "$HOME"
      await expect(c1.call('host.browseDirs', { path: `${fakeHome}/../etc` })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
      await expect(c1.call('workspace.add', { path: '/' })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
      await expect(c1.call('workspace.add', { path: fakeHome })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })

      // 4. Before adding customSubdir, session.create and fs.list reject it with PathNotAllowed
      await expect(
        c1.call('session.create', { engineId: 'mock', cwd: customSubdir }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })

      // 5. Add customSubdir (a child directory!) via workspace.add -> hot-reloads immediately without Hub restart
      const added = await c1.call('workspace.add', { path: customSubdir })
      expect(added.workspace.path).toBe(customSubdir)
      expect(added.workspace.pinned).toBe(true)
      expect(added.workspaces[0]?.path).toBe(customSubdir)
      expect(added.workspaces[0]?.pinned).toBe(true)

      // 6. Verify persisted config.json kept existing keys & unknown futureServiceFlag intact
      const persisted = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(persisted.projects).toEqual([customSubdir])
      expect(persisted.workspaceRoots).toEqual([workDir])
      expect(persisted.futureServiceFlag).toBe('keep-me-intact')

      // 7. Peer client c2 received real-time workspaces.updated broadcast
      await new Promise(r => setTimeout(r, 30))
      expect(c2.workspaceNotifications.length).toBeGreaterThanOrEqual(1)
      expect(c2.workspaceNotifications.at(-1)?.some(w => w.path === customSubdir && w.pinned)).toBe(true)

      // 8. Immediately create a session and list files in the newly added directory (0 restart!)
      const created = await c1.call('session.create', { engineId: 'mock', cwd: customSubdir })
      expect(created.session.cwd).toBe(customSubdir)
      const listed = await c1.call('fs.list', { path: customSubdir })
      expect(listed.path).toBe(customSubdir)

      // 9. Remove directory -> updates config & revokes access cleanly
      const removed = await c1.call('workspace.remove', { path: customSubdir })
      expect(removed.workspaces.some((w: Workspace) => w.path === customSubdir)).toBe(false)
      const afterRemoveCfg = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(afterRemoveCfg.projects).toBeUndefined()
      expect(afterRemoveCfg.futureServiceFlag).toBe('keep-me-intact')
      await expect(c1.call('fs.list', { path: customSubdir })).rejects.toMatchObject({
        code: ErrorCode.PathNotAllowed,
      })
    } finally {
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })

  it('preserves exact subdirectory cwd for host-discovered AGY sessions launched in a child directory', () => {
    const root = makeTempDir('lework-agy-subdir-')
    const fakeHome = path.join(root, 'home')
    const parentRepo = path.join(fakeHome, 'work', 'lework')
    const subDir = path.join(parentRepo, 'hub')
    fs.mkdirSync(path.join(parentRepo, '.git'), { recursive: true })
    fs.mkdirSync(subDir, { recursive: true })

    const convId = 'agy-subdir-test-001'
    const agyRoot = path.join(fakeHome, '.gemini', 'antigravity-cli')
    const logsDir = path.join(agyRoot, 'brain', convId, '.system_generated', 'logs')
    fs.mkdirSync(logsDir, { recursive: true })
    fs.writeFileSync(
      path.join(logsDir, 'transcript.jsonl'),
      `${JSON.stringify({
        step_index: 0,
        type: 'USER_INPUT',
        status: 'DONE',
        created_at: new Date().toISOString(),
        content: '<USER_REQUEST>\n检查 hub 子目录\n</USER_REQUEST>',
      })}\n`,
      'utf8',
    )
    fs.writeFileSync(
      path.join(agyRoot, 'history.jsonl'),
      `${JSON.stringify({
        display: '检查 hub 子目录',
        timestamp: Date.now(),
        workspace: subDir,
        conversationId: convId,
      })}\n`,
      'utf8',
    )

    const inspector = new HostTaskInspector({ homeDir: fakeHome })
    const sessions = inspector.discoverHostSessions()
    const found = sessions.find(s => s.id === `host:agy:${convId}`)
    expect(found).toBeDefined()
    expect(found!.cwd).toBe(subDir)
    expect(found!.workspaces?.[0]).toBe(subDir)
  })

  it('blocks sensitive credential directories in browseHostDirectories', () => {
    const sshDir = path.join(os.homedir(), '.ssh')
    if (fs.existsSync(sshDir)) {
      expect(() => browseHostDirectories(sshDir)).toThrow(/credential|secret/i)
    }
  })
})
