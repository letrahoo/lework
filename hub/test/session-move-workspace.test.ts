import { execFileSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  ErrorCode,
  PROTOCOL_VERSION,
  type SessionMeta,
  type Workspace,
} from '@lework/protocol'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

const tempDirs: string[] = []

function makeTempDir(prefix: string): string {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), prefix))
  tempDirs.push(dir)
  return fs.realpathSync(dir)
}

function initGitRepo(dir: string): void {
  fs.mkdirSync(dir, { recursive: true })
  execFileSync('git', ['init', '-q'], { cwd: dir })
  execFileSync('git', ['config', 'user.email', 'test@lework.dev'], { cwd: dir })
  execFileSync('git', ['config', 'user.name', 'Lework Test'], { cwd: dir })
  fs.writeFileSync(path.join(dir, 'README.md'), '# test\n', 'utf8')
  execFileSync('git', ['add', 'README.md'], { cwd: dir })
  execFileSync('git', ['commit', '-q', '-m', 'init'], { cwd: dir })
}

function createFakeAgyHomeSession(fakeHome: string, convId: string, cwd: string, promptText: string): string {
  const logsDir = path.join(fakeHome, '.gemini', 'antigravity-cli', 'brain', convId, '.system_generated', 'logs')
  fs.mkdirSync(logsDir, { recursive: true })
  const nowIso = new Date().toISOString()
  const lines = [
    JSON.stringify({
      type: 'session_meta',
      conversationId: convId,
      cwd,
      timestamp: nowIso,
    }),
    JSON.stringify({
      type: 'user',
      message: { role: 'user', content: [{ type: 'text', text: promptText }] },
      timestamp: nowIso,
    }),
    JSON.stringify({
      type: 'assistant',
      message: { role: 'assistant', content: [{ type: 'text', text: '收到，已帮你整理。' }] },
      timestamp: nowIso,
    }),
  ]
  fs.writeFileSync(path.join(logsDir, 'transcript.jsonl'), `${lines.join('\n')}\n`, 'utf8')
  return `host:agy:${convId}`
}

class RpcClient {
  private ws!: WebSocket
  private nextId = 1
  private readonly pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
  readonly sessionNotifications: SessionMeta[] = []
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
      if (msg.method === 'session.updated' && msg.params?.session) {
        this.sessionNotifications.push(msg.params.session as SessionMeta)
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

describe('session.setWorkspace (move / categorize sessions across project directories)', () => {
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
  })

  it('moves a host session from $HOME to an existing or external project, persists across Hub restarts, and restores original cwd', async () => {
    const root = makeTempDir('lework-move-ws-')
    const fakeHome = path.join(root, 'home-user')
    const leworkHome = path.join(root, 'lework-data')
    const workRoot = path.join(fakeHome, 'my-projects')
    const existingProject = path.join(workRoot, 'lework')
    const externalProject = path.join(fakeHome, 'personal-notes')

    fs.mkdirSync(path.join(existingProject, '.git'), { recursive: true })
    fs.mkdirSync(externalProject, { recursive: true })
    fs.mkdirSync(leworkHome, { recursive: true })

    const hostSessionId = createFakeAgyHomeSession(
      fakeHome,
      'agy-home-move-001',
      fakeHome,
      '整理本周健身与饮食计划',
    )

    const cfgPath = path.join(leworkHome, 'config.json')
    const baseConfig = {
      hubId: 'hub_move_ws_test',
      name: 'MacMiniTest',
      role: 'master' as const,
      host: '127.0.0.1',
      port: 0,
      token: 'move_ws_secret_token_123456',
      workspaceRoots: [workRoot],
      cpaEndpoint: 'http://127.0.0.1:8317',
    }
    fs.writeFileSync(cfgPath, JSON.stringify(baseConfig), 'utf8')

    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    try {
      const server1 = new HubServer({
        config: { ...baseConfig },
        adapters: [new DiagnosticEchoAdapter()],
        hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
        configFilePath: cfgPath,
        browseHomeDir: fakeHome,
      })
      servers.push(server1)
      const { port } = await server1.start()

      const c1 = new RpcClient()
      const c2 = new RpcClient()
      clients.push(c1, c2)
      await c1.connect(`wss://127.0.0.1:${port}/v1/ws`)
      await c2.connect(`wss://127.0.0.1:${port}/v1/ws`)

      const hello = await c1.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: baseConfig.token,
        client: { name: 'desktop', version: '0.10.15', platform: 'darwin' },
      })
      expect(hello.capabilities).toContain('session.moveWorkspace.v1')
      await c2.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: baseConfig.token,
        client: { name: 'mobile', version: '0.10.15', platform: 'ios' },
      })

      // 1. Initially discovered under $HOME with no customCwd
      const initialList = await c1.call<{ sessions: SessionMeta[] }>('session.list', {})
      const initialHost = initialList.sessions.find(s => s.id === hostSessionId)
      expect(initialHost?.cwd).toBe(fakeHome)
      expect(initialHost?.customCwd).toBeUndefined()

      // 2. Move to an existing project inside workspaceRoots -> updates cwd & broadcasts session.updated, does NOT touch config.projects
      const movedExisting = await c1.call<{ session: SessionMeta; workspaces?: Workspace[] }>(
        'session.setWorkspace',
        { sessionId: hostSessionId, cwd: existingProject },
      )
      expect(movedExisting.session.cwd).toBe(existingProject)
      expect(movedExisting.session.customCwd).toBe(existingProject)
      expect(movedExisting.session.workspaces?.[0]).toBe(existingProject)
      expect(movedExisting.workspaces).toBeUndefined()

      const cfgAfterExisting = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(cfgAfterExisting.projects).toBeUndefined()

      await new Promise(r => setTimeout(r, 30))
      expect(c2.sessionNotifications.some(s => s.id === hostSessionId && s.cwd === existingProject)).toBe(true)

      // 3. Move to an external directory outside workspaceRoots -> auto-registers in config.projects & broadcasts workspaces.updated
      const movedExternal = await c1.call<{ session: SessionMeta; workspaces?: Workspace[] }>(
        'session.setWorkspace',
        { sessionId: hostSessionId, cwd: '~/personal-notes' },
      )
      expect(movedExternal.session.cwd).toBe(externalProject)
      expect(movedExternal.session.customCwd).toBe(externalProject)
      expect(movedExternal.workspaces?.some(w => w.path === externalProject && w.pinned)).toBe(true)

      const cfgAfterExternal = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(cfgAfterExternal.projects).toEqual([externalProject])

      await new Promise(r => setTimeout(r, 30))
      expect(
        c2.workspaceNotifications.at(-1)?.some(w => w.path === externalProject && w.pinned),
      ).toBe(true)

      // 4. Guardrails: reject $HOME, "/", sensitive vault (LEWORK_HOME), traversal, nonexistent dir, and unknown sessionId without mutating config.projects
      await expect(
        c1.call('session.setWorkspace', { sessionId: hostSessionId, cwd: fakeHome }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        c1.call('session.setWorkspace', { sessionId: hostSessionId, cwd: '/' }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        c1.call('session.setWorkspace', { sessionId: hostSessionId, cwd: leworkHome }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        c1.call('session.setWorkspace', { sessionId: hostSessionId, cwd: `${fakeHome}/../etc` }),
      ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })
      await expect(
        c1.call('session.setWorkspace', { sessionId: hostSessionId, cwd: path.join(fakeHome, 'does-not-exist') }),
      ).rejects.toMatchObject({ code: ErrorCode.NotFound })
      await expect(
        c1.call('session.setWorkspace', { sessionId: 'host:agy:missing-session', cwd: existingProject }),
      ).rejects.toMatchObject({ code: ErrorCode.NotFound })
      const cfgAfterRejected = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(cfgAfterRejected.projects).toEqual([externalProject])

      // 5. Restart Hub -> customCwd persists from session-meta.json
      c1.close()
      c2.close()
      await server1.stop()
      servers.pop()

      const server2 = new HubServer({
        config: { ...baseConfig, projects: [externalProject] },
        adapters: [new DiagnosticEchoAdapter()],
        hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
        configFilePath: cfgPath,
        browseHomeDir: fakeHome,
      })
      servers.push(server2)
      const { port: port2 } = await server2.start()

      const c3 = new RpcClient()
      clients.push(c3)
      await c3.connect(`wss://127.0.0.1:${port2}/v1/ws`)
      await c3.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: baseConfig.token,
        client: { name: 'desktop', version: '0.10.15', platform: 'darwin' },
      })

      const afterRestart = await c3.call<{ sessions: SessionMeta[] }>('session.list', {})
      const persistedHost = afterRestart.sessions.find(s => s.id === hostSessionId)
      expect(persistedHost?.cwd).toBe(externalProject)
      expect(persistedHost?.customCwd).toBe(externalProject)

      // 6. Clear customCwd with empty string -> restores original $HOME directory
      const restored = await c3.call<{ session: SessionMeta }>('session.setWorkspace', {
        sessionId: hostSessionId,
        cwd: '',
      })
      expect(restored.session.cwd).toBe(fakeHome)
      expect(restored.session.customCwd).toBeUndefined()
    } finally {
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })

  it('supports moving and restoring a Hub-created session while rejecting Git worktree sessions', async () => {
    const root = makeTempDir('lework-move-hub-sess-')
    const fakeHome = path.join(root, 'home')
    const leworkHome = path.join(root, 'lework-data')
    const workRoot = path.join(fakeHome, 'my-projects')
    const repoA = path.join(workRoot, 'repo-a')
    const repoB = path.join(workRoot, 'repo-b')
    const externalDir = path.join(fakeHome, 'outside-dir')

    initGitRepo(repoA)
    fs.mkdirSync(repoB, { recursive: true })
    fs.mkdirSync(externalDir, { recursive: true })
    fs.mkdirSync(leworkHome, { recursive: true })

    const cfgPath = path.join(leworkHome, 'config.json')
    const cfg = {
      hubId: 'hub_move_wt_test',
      name: 'MacMiniTest',
      role: 'master' as const,
      host: '127.0.0.1',
      port: 0,
      token: 'move_wt_secret_token_123456',
      workspaceRoots: [workRoot],
      cpaEndpoint: 'http://127.0.0.1:8317',
    }
    fs.writeFileSync(cfgPath, JSON.stringify(cfg), 'utf8')

    const prevLeworkHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    try {
      const server = new HubServer({
        config: { ...cfg },
        adapters: [new DiagnosticEchoAdapter()],
        hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
        configFilePath: cfgPath,
        browseHomeDir: fakeHome,
      })
      servers.push(server)
      const { port } = await server.start()

      const client = new RpcClient()
      clients.push(client)
      await client.connect(`wss://127.0.0.1:${port}/v1/ws`)
      await client.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token: cfg.token,
        client: { name: 'desktop', version: '0.10.15', platform: 'darwin' },
      })

      // Regular Hub session can be moved and restored cleanly
      const normal = await client.call<{ session: SessionMeta }>('session.create', {
        engineId: 'mock',
        cwd: repoA,
      })
      const moved = await client.call<{ session: SessionMeta }>('session.setWorkspace', {
        sessionId: normal.session.id,
        cwd: repoB,
      })
      expect(moved.session.cwd).toBe(repoB)
      expect(moved.session.customCwd).toBe(repoB)

      const restored = await client.call<{ session: SessionMeta }>('session.setWorkspace', {
        sessionId: normal.session.id,
        cwd: '',
      })
      expect(restored.session.cwd).toBe(repoA)
      expect(restored.session.customCwd).toBeUndefined()

      // Worktree session is rejected with Conflict BEFORE mutating config.projects
      const wtSession = await client.call<{ session: SessionMeta }>('session.create', {
        engineId: 'mock',
        cwd: repoA,
        useWorktree: true,
        worktreeBranch: 'lework/test-wt-guard',
      })
      expect(wtSession.session.worktree).toBeDefined()

      await expect(
        client.call('session.setWorkspace', {
          sessionId: wtSession.session.id,
          cwd: externalDir,
        }),
      ).rejects.toMatchObject({ code: ErrorCode.Conflict })

      const afterWt = JSON.parse(fs.readFileSync(cfgPath, 'utf8'))
      expect(afterWt.projects).toBeUndefined()
    } finally {
      if (prevLeworkHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevLeworkHome
    }
  })
})
