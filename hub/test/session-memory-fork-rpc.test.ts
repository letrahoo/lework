import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION, SESSION_MEMORY_FORK_CAPABILITY } from '@lework/protocol'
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
    client: { name: 'test-client', version: '1.0.0', platform: 'macos' },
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

function makeSimpleAdapter(id: string, displayName: string): EngineAdapter {
  let seq = 0
  return {
    id,
    displayName,
    kind: 'cli',
    probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
    capabilities: () => ({
      permissions: true,
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
      fork: false,
    }),
    async openSession(init): Promise<EngineSession> {
      init.onNativeSessionLinked?.(`${id}_nat_${++seq}`)
      return {
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId, text) {
          init.emit({ type: 'message.assistant.delta', messageId: `a_${turnId}`, text: `reply:${text.slice(0, 80)}` })
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async cancel() {},
        async respondPermission() {},
        async close() {},
      }
    },
  }
}

describe('HubServer session.forkPreview & session.fork RPC security and E2E flow', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('advertises capability, handles preview + memory fork, and blocks non-owner host-engine escape', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-mf-rpc-')))
    const leworkHome = path.join(tmpDir, 'home')
    const ownerRepo = path.join(tmpDir, 'owner-repo')
    const memberRoot = path.join(tmpDir, 'member-root')
    const memberProject = path.join(memberRoot, 'proj')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(ownerRepo, { recursive: true })
    fs.mkdirSync(memberProject, { recursive: true })

    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const hostEngine = makeSimpleAdapter('dsh', 'DeepSeek Shell')
    const hostEngine2 = makeSimpleAdapter('codex', 'Codex')
    const pluginEngine = makeSimpleAdapter('sandbox-helper', 'Sandbox Helper')

    const plugin: LeworkHubPlugin = {
      id: 'test-fork-scope',
      version: '0.1.0',
      register(ctx) {
        ctx.registerEngine(pluginEngine)
        ctx.registerWorkspaceScopeProvider?.({
          id: 'test-fork-member-scope',
          resolveScope: ({ viewerRole }) => (viewerRole === 'owner' ? null : { roots: [memberRoot] }),
        })
      },
    }

    const config = loadOrCreateConfig()
    config.port = 0
    config.projects = [ownerRepo]
    const server = new HubServer({
      config,
      adapters: [hostEngine, hostEngine2],
      plugins: [plugin],
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'auto'),
    })
    await server.start()
    cleanups.push(() => server.stop())

    const addr = (server as any).httpServer.address() as { port: number }
    const owner = await openRpc(addr.port, config.token)
    cleanups.push(() => owner.close())

    expect(owner.hello.capabilities).toContain(SESSION_MEMORY_FORK_CAPABILITY)

    // Owner creates a session, chats, previews compressed memory, and cross-engine forks to codex
    const created = await owner.call('session.create', {
      engineId: 'dsh',
      cwd: ownerRepo,
      title: '排查构建失败',
    })
    await owner.call('session.prompt', {
      sessionId: created.session.id,
      text: '检查 gradle 任务超时原因',
    })
    await new Promise(r => setTimeout(r, 30))

    const preview = await owner.call('session.forkPreview', {
      sessionId: created.session.id,
      focus: '保留超时原因并切到 Codex 修复',
    })
    expect(preview.sessionId).toBe(created.session.id)
    expect(preview.nativeForkSupported).toBe(false)
    expect(preview.memory).toContain('超时')

    const forked = await owner.call('session.fork', {
      sessionId: created.session.id,
      strategy: 'memory',
      engineId: 'codex',
      title: '修复构建超时（续）',
      memory: preview.memory,
    })
    expect(forked.strategy).toBe('memory')
    expect(forked.session.engineId).toBe('codex')
    expect(forked.session.forkedFrom?.parentSessionId).toBe(created.session.id)

    // Non-owner viewer: can memory-fork their own plugin session, CANNOT preview owner session, CANNOT escape to host engine
    const memberToken = `lework_dt.member_${Date.now()}`
    ;(server as any).deviceAuth.issued.record(
      memberToken,
      'tailscale:member@example.com',
      'Member',
      Date.now() + 3600_000,
      'family_member',
    )
    const member = await openRpc(addr.port, memberToken)
    cleanups.push(() => member.close())

    await expect(
      member.call('session.forkPreview', { sessionId: created.session.id }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    const memberSess = await member.call('session.create', {
      engineId: 'sandbox-helper',
      cwd: memberProject,
    })
    const memberPreview = await member.call('session.forkPreview', {
      sessionId: memberSess.session.id,
    })
    expect(memberPreview.sessionId).toBe(memberSess.session.id)

    await expect(
      member.call('session.fork', {
        sessionId: memberSess.session.id,
        strategy: 'memory',
        engineId: 'codex',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    const memberForked = await member.call('session.fork', {
      sessionId: memberSess.session.id,
      strategy: 'memory',
      title: '成员续聊',
      memory: '## 核心目标\n- 整理旅行清单',
    })
    expect(memberForked.session.engineId).toBe('sandbox-helper')
    expect(memberForked.session.cwd).toBe(fs.realpathSync(memberProject))
  })
})
