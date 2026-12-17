import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, HUB_PLUGINS_CAPABILITY, PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'

function httpsJson<T>(
  port: number,
  method: 'GET' | 'POST',
  pathname: string,
  body?: unknown,
  token?: string,
): Promise<{ status: number; data: T }> {
  return new Promise((resolve, reject) => {
    const req = https.request(
      {
        host: '127.0.0.1',
        port,
        method,
        path: pathname,
        rejectUnauthorized: false,
        headers: {
          ...(token ? { authorization: `Bearer ${token}` } : {}),
          ...(body !== undefined ? { 'content-type': 'application/json' } : {}),
        },
      },
      res => {
        let buf = ''
        res.setEncoding('utf8')
        res.on('data', chunk => (buf += chunk))
        res.on('end', () => {
          try {
            resolve({ status: res.statusCode ?? 500, data: JSON.parse(buf) as T })
          } catch (err) {
            reject(err)
          }
        })
      },
    )
    req.on('error', reject)
    if (body !== undefined) req.write(JSON.stringify(body))
    req.end()
  })
}

async function openRpcClient(port: number, token: string, supportsEmbeddedPortals?: boolean) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<
    number,
    { resolve: (v: any) => void; reject: (e: any) => void }
  >()
  const notifications: Array<{ method: string; params: any }> = []
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw))
    if (typeof msg.id === 'number') {
      const p = pending.get(msg.id)
      if (!p) return
      pending.delete(msg.id)
      if (msg.error) {
        const err = new Error(msg.error.message) as Error & { code?: number }
        err.code = msg.error.code
        p.reject(err)
      } else {
        p.resolve(msg.result)
      }
    } else if (typeof msg.method === 'string') {
      notifications.push({ method: msg.method, params: msg.params })
    }
  })

  const call = <T = any>(method: string, params?: unknown): Promise<T> => {
    const id = nextId++
    return new Promise<T>((resolve, reject) => {
      pending.set(id, { resolve, reject })
      ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
    })
  }

  const hello = await call('hub.hello', {
    protocolVersion: PROTOCOL_VERSION,
    token,
    client: { name: 'PluginTestClient', version: '0.10.14', platform: 'ios', supportsEmbeddedPortals },
  })

  return {
    ws,
    hello,
    notifications,
    call,
    close: () =>
      new Promise<void>(resolve => {
        if (ws.readyState === WebSocket.CLOSED) {
          resolve()
          return
        }
        ws.once('close', () => resolve())
        ws.close()
      }),
  }
}

describe('Hub PluginLoader, Capability Primitives & Role-Bound RBAC', () => {
  const tempDirs: string[] = []
  const prevLeworkHome = process.env.LEWORK_HOME

  afterEach(() => {
    if (prevLeworkHome === undefined) {
      delete process.env.LEWORK_HOME
    } else {
      process.env.LEWORK_HOME = prevLeworkHome
    }
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('loads pure ESM local plugin, enforces owner vs family_member RBAC & session isolation, and cleans up on stop', async () => {
    const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-plugin-test-'))
    tempDirs.push(tmpRoot)
    const leworkHome = path.join(tmpRoot, 'lework-home')
    const workspaceDir = path.join(tmpRoot, 'workspace')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspaceDir, { recursive: true })
    fs.writeFileSync(path.join(workspaceDir, 'secret.txt'), 'owner-only-code', 'utf8')
    process.env.LEWORK_HOME = leworkHome

    const stopMarkerPath = path.join(tmpRoot, 'plugin-stopped.json')
    const pluginFilePath = path.join(tmpRoot, 'mock-levi-plugin.mjs')
    fs.writeFileSync(
      pluginFilePath,
      `
import fs from 'node:fs'

export const plugins = [
  {
    id: 'levi.test.suite',
    version: '1.0.0',
    register(ctx) {
      ctx.setHubBrand({ title: 'Levi' })
      ctx.registerEngine({
        id: 'levi',
        displayName: 'Levi',
        kind: 'embedded',
        async probe() {
          return { installed: true, ready: true, version: '1.0.0', authStatus: 'authenticated' }
        },
        capabilities() {
          return {
            permissions: false,
            images: true,
            modelSwitch: true,
            modes: false,
            history: true,
            cancel: true,
            requiresWorkspace: false,
          }
        },
        listModels() {
          return [{ id: 'gpt-5.4-mini', name: 'GPT 5.4 Mini' }]
        },
        defaultModel() {
          return 'gpt-5.4-mini'
        },
        async openSession(init) {
          return {
            sessionId: init.sessionId,
            cwd: init.cwd,
            async prompt(turnId, text, _images, _files, turnContext) {
              const summary = JSON.stringify({
                text,
                role: turnContext?.viewerRole,
                grants: turnContext?.grants ?? [],
                notes: turnContext?.grantSelections?.notes ?? [],
              })
              init.emit({ type: 'message.assistant.delta', messageId: 'm_' + turnId, text: summary })
              init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
            },
            async cancel() {},
            async respondPermission() {},
            async close() {},
          }
        },
      })
      ctx.registerGrantSpecs('levi', [
        { id: 'sandbox', label: 'Docker 沙盒', defaultEnabled: true },
        { id: 'gmail_readonly', label: 'Gmail 只读', defaultEnabled: false, ownerOnly: true },
        {
          id: 'notes',
          label: '引用笔记',
          defaultEnabled: false,
          ownerOnly: true,
          options: [{ id: 'n1', label: '年度目标' }],
          maxSelections: 5,
        },
      ])
      ctx.registerPortalProvider({
        id: 'levi.portal',
        listPortals({ viewerRole, refreshHealth, supportsEmbeddedPortals }) {
          return [
            {
              id: 'monee',
              title: 'Monee',
              url: 'https://monee.test.letra.xin',
              channel: 'tailnet',
              embeddedOnly: true,
              subtitle: supportsEmbeddedPortals ? 'internal' : 'legacy',
              health: refreshHealth ? 'online' : 'unknown',
              roles: ['owner', 'family_member'],
            },
            {
              id: 'cpa-admin',
              title: 'CLI Proxy 管理台',
              url: 'https://mac-mini.tail5462c0.ts.net:8446/management.html',
              channel: 'tailnet',
              requireBiometric: true,
              roles: ['owner'],
            },
          ]
        },
      })
      ctx.registerQuickAction({
        spec: {
          id: 'levi.thoughts.capture',
          title: '随手记',
          submitLabel: '记下',
          roles: ['owner', 'family_member'],
          fields: [
            { id: 'content', label: '想法内容', kind: 'textarea', required: true },
          ],
        },
        invoke({ viewerRole, values }) {
          return { ok: true, message: \`saved:\${viewerRole}:\${values.content}\` }
        },
      })
      ctx.registerAccessPolicy(({ viewerRole, method, params }) => {
        if (viewerRole !== 'owner' && method === 'session.prompt') {
          const grants = params?.grants ?? []
          if (grants.includes('gmail_readonly')) {
            const err = new Error('家庭成员无权启用 Gmail 只读授权')
            err.code = -32001
            throw err
          }
        }
      })
      ctx.onStop(() => {
        fs.writeFileSync(${JSON.stringify(stopMarkerPath)}, JSON.stringify({ stopped: true }))
      })
    },
  },
]
export default plugins
`,
      'utf8',
    )

    const cfg = loadOrCreateConfig({
      host: '127.0.0.1',
      port: 0,
      token: 'root_admin_secret_token_123456',
      workspaceRoots: [workspaceDir],
      plugins: [pluginFilePath],
    })
    const server = new HubServer({
      config: cfg,
      adapters: [new DiagnosticEchoAdapter()],
      configFilePath: null,
    })
    const { port } = await server.start()

    try {
      // 1. Connect as Owner
      const owner = await openRpcClient(port, cfg.token)
      expect(owner.hello.capabilities).toContain(HUB_PLUGINS_CAPABILITY)
      expect(owner.hello.brand).toEqual({ title: 'Levi' })
      expect(owner.hello.viewerRole).toBe('owner')

      const ownerStatus = await owner.call('hub.status')
      expect(ownerStatus.brand).toEqual({ title: 'Levi' })
      expect(ownerStatus.viewerRole).toBe('owner')
      expect(ownerStatus.engines.map((e: any) => e.id)).toEqual(expect.arrayContaining(['mock', 'levi']))
      const ownerLevi = ownerStatus.engines.find((e: any) => e.id === 'levi')
      const ownerMock = ownerStatus.engines.find((e: any) => e.id === 'mock')
      expect(ownerLevi.isPlugin).toBe(true)
      expect(ownerMock.isPlugin).toBeUndefined()
      expect(ownerLevi.capabilities.requiresWorkspace).toBe(false)
      expect(ownerLevi.grantSpecs.map((g: any) => g.id)).toEqual(['sandbox', 'gmail_readonly', 'notes'])
      expect(ownerStatus.portals.map((p: any) => p.id)).toEqual(['cpa-admin'])
      expect((await owner.call('portal.list', {})).portals.map((p: any) => p.id)).toEqual(['cpa-admin'])
      expect(ownerStatus.quickActions.map((q: any) => q.id)).toEqual(['levi.thoughts.capture'])

      // Owner creates a workspace coding session AND a workspace-free Levi session with grants
      const ownerCodeSess = await owner.call('session.create', {
        engineId: 'mock',
        cwd: workspaceDir,
        title: 'Owner Private Repo Task',
      })
      const ownerLeviSess = await owner.call('session.create', {
        engineId: 'levi',
        cwd: '',
      })
      expect(ownerLeviSess.session.cwd).toBe('')
      expect(ownerLeviSess.session.title).toBe('Levi')

      await owner.call('session.prompt', {
        sessionId: ownerLeviSess.session.id,
        text: '总结我的笔记',
        grants: ['sandbox', 'notes'],
        grantSelections: { notes: ['n1'] },
      })
      await new Promise(r => setTimeout(r, 40))
      const snapOwner = await owner.call('stream.subscribe', {
        sessionId: ownerLeviSess.session.id,
        afterSeq: -1,
      })
      const assistantDelta = snapOwner.events.find((e: any) => e.type === 'message.assistant.delta')
      expect(JSON.parse(assistantDelta.text)).toEqual({
        text: '总结我的笔记',
        role: 'owner',
        grants: ['sandbox', 'notes'],
        notes: ['n1'],
      })

      // 2. Mint a `family_member` one-time pairing ticket for 黎宝 and redeem it!
      const ticketRes = await httpsJson<{ pairCode: string; role: string; label?: string }>(
        port,
        'POST',
        '/v1/auth/pair/create',
        { role: 'family_member', label: '黎宝' },
        cfg.token,
      )
      expect(ticketRes.status).toBe(200)
      expect(ticketRes.data.role).toBe('family_member')
      expect(ticketRes.data.label).toBe('黎宝')

      const redeemRes = await httpsJson<{ accessToken: string; user: { name: string } }>(
        port,
        'POST',
        '/v1/auth/pair',
        {
          pairCode: ticketRes.data.pairCode,
          nonce: crypto.randomBytes(24).toString('hex'),
          deviceName: 'iPhone',
        },
      )
      expect(redeemRes.status).toBe(200)
      expect(redeemRes.data.user.name).toContain('黎宝')

      // 3. Connect as `family_member` (黎宝)
      const family = await openRpcClient(port, redeemRes.data.accessToken, true)
      expect(family.hello.brand).toEqual({ title: 'Levi' })
      expect(family.hello.viewerRole).toBe('family_member')

      const familyStatus = await family.call('hub.status')
      expect(familyStatus.viewerRole).toBe('family_member')
      // Host CLI/echo engines, owner-only grants, and owner-only portals are completely hidden!
      expect(familyStatus.engines.map((e: any) => e.id)).toEqual(['levi'])
      expect(familyStatus.engines[0].grantSpecs.map((g: any) => g.id)).toEqual(['sandbox'])
      expect(familyStatus.portals.map((p: any) => p.id)).toEqual(['monee'])
      expect(familyStatus.portals[0]).toMatchObject({ embeddedOnly: true, subtitle: 'internal' })
      expect(familyStatus.providers).toEqual([])

      // Portal health refresh works for family_member
      const refreshedPortals = await family.call('portal.list', { refreshHealth: true })
      expect(refreshedPortals.portals[0].health).toBe('online')

      // QuickAction works for family_member
      const qaRes = await family.call('plugin.invokeAction', {
        actionId: 'levi.thoughts.capture',
        values: { content: '周末带布布和年年去公园' },
      })
      expect(qaRes).toEqual({ ok: true, message: 'saved:family_member:周末带布布和年年去公园' })

      // `workspace.list` safely returns an empty list for non-owner bootstrap without leaking host paths
      const familyWorkspaces = await family.call('workspace.list')
      expect(familyWorkspaces.workspaces).toEqual([])

      // `session.list` for family_member NEVER exposes owner's coding or personal sessions!
      const familyListBefore = await family.call('session.list')
      expect(familyListBefore.sessions).toEqual([])

      // Direct attempts by family_member to read host files, spawn non-plugin engines, subscribe to owner session,
      // or forge `gmail_readonly` grant are all HARD-BLOCKED with `ErrorCode.Unauthorized`!
      await expect(
        family.call('fs.read', { path: path.join(workspaceDir, 'secret.txt') }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      await expect(
        family.call('session.create', { engineId: 'mock', cwd: workspaceDir }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      await expect(
        family.call('stream.subscribe', { sessionId: ownerCodeSess.session.id, afterSeq: -1 }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      // Family member CAN create and use their own isolated `levi` session
      const familySess = await family.call('session.create', {
        engineId: 'levi',
        cwd: '',
      })
      expect(familySess.session.engineId).toBe('levi')

      // The owner may visit the conversation, but cannot put private data in its shared history.
      for (const selection of [{ grants: ['gmail_readonly'] }, { grantSelections: { notes: ['private'] } }]) {
        await expect(owner.call('session.prompt', {
          sessionId: familySess.session.id,
          text: 'private data',
          ...selection,
        })).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      }

      await expect(
        family.call('session.prompt', {
          sessionId: familySess.session.id,
          text: 'try gmail',
          grants: ['gmail_readonly'],
        }),
      ).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

      await family.call('session.prompt', {
        sessionId: familySess.session.id,
        text: '下周新疆自驾打包清单',
        grants: ['sandbox'],
      })
      await new Promise(r => setTimeout(r, 40))
      const snapFamily = await family.call('stream.subscribe', {
        sessionId: familySess.session.id,
        afterSeq: -1,
      })
      const familyReply = snapFamily.events.find((e: any) => e.type === 'message.assistant.delta')
      expect(JSON.parse(familyReply.text)).toEqual({
        text: '下周新疆自驾打包清单',
        role: 'family_member',
        grants: ['sandbox'],
        notes: [],
      })

      const familyListAfter = await family.call('session.list')
      expect(familyListAfter.sessions.map((s: any) => s.id)).toEqual([familySess.session.id])

      await family.close()
      await owner.close()
    } finally {
      await server.stop()
    }

    // 4. Verify `ctx.onStop` hook executed on server shutdown
    expect(fs.existsSync(stopMarkerPath)).toBe(true)
    expect(JSON.parse(fs.readFileSync(stopMarkerPath, 'utf8'))).toEqual({ stopped: true })
  })
})
