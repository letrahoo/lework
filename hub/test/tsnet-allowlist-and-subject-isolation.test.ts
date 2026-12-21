import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import net from 'node:net'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig, normalizeTailscaleAllowlist, OWNER_SUBJECT } from '../src/config.ts'
import { TsnetManager, type VerifiedTailscalePeer } from '../src/auth/tsnet-manager.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import type { LeworkHubPlugin } from '../src/plugins/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

function httpsJson<T = any>(
  port: number,
  method: 'GET' | 'POST',
  pathname: string,
  body?: unknown,
  token?: string,
): Promise<{ status: number; data: T }> {
  return new Promise((resolve, reject) => {
    const payload = body !== undefined ? JSON.stringify(body) : undefined
    const req = https.request(
      {
        hostname: '127.0.0.1',
        port,
        path: pathname,
        method,
        rejectUnauthorized: false,
        headers: {
          ...(payload ? { 'content-type': 'application/json', 'content-length': Buffer.byteLength(payload) } : {}),
          ...(token ? { authorization: `Bearer ${token}` } : {}),
        },
      },
      res => {
        const chunks: Buffer[] = []
        res.on('data', c => chunks.push(c as Buffer))
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8')
          resolve({ status: res.statusCode ?? 0, data: text ? (JSON.parse(text) as T) : ({} as T) })
        })
      },
    )
    req.on('error', reject)
    if (payload) req.write(payload)
    req.end()
  })
}

async function openRpc(port: number, token: string, beforeHello?: (call: (method: string, params: unknown) => Promise<unknown>) => Promise<void>) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as { id?: string; result?: unknown; error?: { code: number; message: string } }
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
  await beforeHello?.(call)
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

describe('Tailscale allowlist auth and strict mutual subject session isolation', () => {
  const prevHome = process.env.LEWORK_HOME
  const tempDirs: string[] = []

  afterEach(() => {
    if (prevHome === undefined) delete process.env.LEWORK_HOME
    else process.env.LEWORK_HOME = prevHome
    for (const dir of tempDirs.splice(0)) {
      fs.rmSync(dir, { recursive: true, force: true })
    }
  })

  it('normalizes tailscaleAllowlist and strictly rejects owner escalation', () => {
    const normalized = normalizeTailscaleAllowlist([
      { loginName: '  Alice@Example.com ', role: 'family_member', label: 'Alice' },
      { loginName: 'attacker@example.com', role: 'owner' },
      { loginName: 'bob@example.com', role: 'viewer', subject: 'owner' },
      { loginName: 'alice@example.com', role: 'member', label: 'Alice Updated' },
    ])
    expect(normalized).toEqual([
      { loginName: 'alice@example.com', role: 'member', label: 'Alice Updated' },
      { loginName: 'bob@example.com', role: 'viewer' },
    ])
  })

  it('verifies allowlisted non-owner peers via system tailscaled whois and rejects unknown or tagged peers', async () => {
    const execCli = async (_file: string, args: string[]) => {
      if (args[0] === 'status') {
        return {
          stdout: JSON.stringify({
            BackendState: 'Running',
            Self: { UserID: 100, HostName: 'home-mac', TailscaleIPs: ['100.84.60.99'] },
            User: { '100': { LoginName: 'owner@example.com', DisplayName: 'Owner' } },
          }),
        }
      }
      const target = args[args.length - 1]
      if (target === '100.64.0.10') {
        return {
          stdout: JSON.stringify({
            Node: { ComputedName: 'member-iphone', Addresses: ['100.64.0.10/32'], Tags: [] },
            UserProfile: { ID: 200, LoginName: 'Member@Example.com', DisplayName: 'Member' },
          }),
        }
      }
      if (target === '100.64.0.11') {
        return {
          stdout: JSON.stringify({
            Node: { ComputedName: 'tagged-box', Addresses: ['100.64.0.11/32'], Tags: ['tag:server'] },
            UserProfile: { ID: 200, LoginName: 'member@example.com', DisplayName: 'Member' },
          }),
        }
      }
      return {
        stdout: JSON.stringify({
          Node: { ComputedName: 'stranger-phone', Addresses: ['100.64.0.12/32'], Tags: [] },
          UserProfile: { ID: 300, LoginName: 'stranger@example.com', DisplayName: 'Stranger' },
        }),
      }
    }

    const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-ts-allow-'))
    tempDirs.push(tmp)
    const mgr = new TsnetManager({
      dataDir: tmp,
      binaryPath: null,
      systemTailscaleCli: '/usr/bin/tailscale',
      execCli,
      allowlist: [{ loginName: 'member@example.com', role: 'family_member', label: 'Family' }],
    })

    const sock = (ip: string) => ({ remoteAddress: ip, remotePort: 54321 } as unknown as net.Socket)

    const allowed = await mgr.verifyInboundSocket(sock('100.64.0.10'))
    expect(allowed).toMatchObject({
      access: 'allowlisted',
      sameUser: false,
      role: 'family_member',
      subject: 'tailscale:member@example.com',
      displayName: 'Family',
    })

    expect(await mgr.verifyInboundSocket(sock('100.64.0.11'))).toBeNull()
    expect(await mgr.verifyInboundSocket(sock('100.64.0.12'))).toBeNull()
  })

  it('enforces Tailscale allowlist handshake, mutual subject session isolation, multi-device continuity, and plugin viewerSubject', async () => {
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-multiuser-home-'))
    const workspaceDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-multiuser-ws-'))
    tempDirs.push(tmpHome, workspaceDir)
    process.env.LEWORK_HOME = tmpHome

    let simulatedPeer: VerifiedTailscalePeer | null = null
    const fakeTsnet = new TsnetManager({ dataDir: tmpHome, binaryPath: null, systemTailscaleCli: null })
    fakeTsnet.verifyInboundSocket = async () => simulatedPeer

    const observedPluginCalls: string[] = []
    const assistantPlugin: LeworkHubPlugin = {
      id: 'test.assistant',
      version: '1.0.0',
      register(ctx) {
        ctx.registerEngine({
          id: 'assistant',
          displayName: 'Assistant',
          kind: 'embedded',
          async probe() {
            return { installed: true, ready: true, authStatus: 'authenticated' }
          },
          capabilities() {
            return {
              permissions: false,
              images: false,
              modelSwitch: false,
              modes: false,
              history: true,
              cancel: true,
              requiresWorkspace: false,
            }
          },
          async openSession(init) {
            return {
              sessionId: init.sessionId,
              cwd: init.cwd,
              async prompt(turnId, text, _i, _f, turnContext) {
                observedPluginCalls.push(
                  `prompt:${turnContext?.viewerRole}:${turnContext?.viewerSubject ?? ''}:${text}`,
                )
                init.emit({ type: 'session.state', state: 'running' })
                init.emit({
                  type: 'message.assistant.delta',
                  messageId: `msg_${turnId}`,
                  text: `echo:${turnContext?.viewerSubject}:${text}`,
                })
                init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
                init.emit({ type: 'session.state', state: 'idle' })
              },
              async cancel() {},
              async respondPermission() {},
              async close() {},
            }
          },
        })
        ctx.registerPortalProvider({
          id: 'test.portals',
          listPortals({ viewerRole, viewerSubject }) {
            observedPluginCalls.push(`portals:${viewerRole}:${viewerSubject ?? ''}`)
            return [
              {
                id: 'personal-health',
                title: 'Health',
                url: 'https://home.tail1234.ts.net:9443/',
                channel: 'tailnet',
                roles: ['owner', 'family_member'],
                healthArchive: {
                  sessionPath: '/api/v1/healthkit/session',
                  missingPath: '/api/v1/healthkit/missing',
                  ingestPath: '/api/v1/ingest/apple-health',
                  groups: [{ id: 'g', label: 'Steps', metrics: ['StepCount'], defaultEnabled: true }],
                },
              },
            ]
          },
        })
        ctx.registerAccessPolicy(({ viewerRole, method, params }) => {
          if (viewerRole === 'owner') return
          if (method === 'session.create') {
            const p = params as { engineId?: string }
            if (p?.engineId !== 'assistant') throw new Error('only assistant allowed')
          }
        })
      },
    }

    const observedNotificationSessions: string[] = []
    const fakeNotificationService = {
      onEvent(ev: { sessionId: string }) {
        observedNotificationSessions.push(ev.sessionId)
      },
      shouldWatchHostSessions: () => false,
      dispose() {},
    } as any

    const cfg = loadOrCreateConfig({
      host: '127.0.0.1',
      port: 0,
      token: 'root_admin_secret_token_987654',
      workspaceRoots: [workspaceDir],
    })
    const server = new HubServer({
      config: cfg,
      adapters: [new DiagnosticEchoAdapter()],
      plugins: [assistantPlugin],
      tsnetManager: fakeTsnet,
      notificationService: fakeNotificationService,
      hostInspector: new HostTaskInspector({ homeDir: tmpHome }),
      configFilePath: null,
    })
    const { port } = await server.start()

    try {
      // Admin endpoint rejects owner escalation in allowlist
      const badAllow = await httpsJson(
        port,
        'POST',
        '/v1/tsnet/allowlist',
        { entries: [{ loginName: 'alice@example.com', role: 'owner' }] },
        cfg.token,
      )
      expect(badAllow.status).toBe(400)

      // Admin adds two distinct family members
      const okAllow = await httpsJson<{ ok: boolean; entries: Array<{ loginName: string; role: string }> }>(
        port,
        'POST',
        '/v1/tsnet/allowlist',
        {
          entries: [
            { loginName: 'alice@example.com', role: 'family_member', label: 'Alice' },
            { loginName: 'bob@example.com', role: 'family_member', label: 'Bob' },
          ],
        },
        cfg.token,
      )
      expect(okAllow.status).toBe(200)
      expect(okAllow.data.entries).toHaveLength(2)

      // 1. Alice discovers Hub -> tailscaleSameUser is FALSE (safe compat), tailscaleAccess is 'allowlisted'
      simulatedPeer = {
        access: 'allowlisted',
        sameUser: false,
        role: 'family_member',
        subject: 'tailscale:alice@example.com',
        loginName: 'alice@example.com',
        displayName: 'Alice',
        nodeName: 'alice-iphone',
        tailscaleIp: '100.64.0.21',
      }
      const aliceDiscover = await httpsJson<any>(port, 'GET', '/v1/auth/discover')
      expect(aliceDiscover.status).toBe(200)
      expect(aliceDiscover.data.tailscaleSameUser).toBe(false)
      expect(aliceDiscover.data.tailscaleAccess).toBe('allowlisted')
      expect(aliceDiscover.data.tailscaleRole).toBe('family_member')

      // Alice mints device 1 token AND device 2 token (simulating iPhone + iPad or 30-day renewal)
      const aliceAuth1 = await httpsJson<any>(port, 'POST', '/v1/auth/tailscale', {
        nonce: crypto.randomBytes(24).toString('hex'),
        deviceName: 'Alice iPhone',
      })
      const aliceAuth2 = await httpsJson<any>(port, 'POST', '/v1/auth/tailscale', {
        nonce: crypto.randomBytes(24).toString('hex'),
        deviceName: 'Alice iPad',
      })
      expect(aliceAuth1.status).toBe(200)
      expect(aliceAuth1.data.role).toBe('family_member')
      expect(aliceAuth1.data.user.subject).toBe('tailscale:alice@example.com')

      // 2. Bob mints his own token
      simulatedPeer = {
        access: 'allowlisted',
        sameUser: false,
        role: 'family_member',
        subject: 'tailscale:bob@example.com',
        loginName: 'bob@example.com',
        displayName: 'Bob',
        nodeName: 'bob-phone',
        tailscaleIp: '100.64.0.22',
      }
      const bobAuth = await httpsJson<any>(port, 'POST', '/v1/auth/tailscale', {
        nonce: crypto.randomBytes(24).toString('hex'),
        deviceName: 'Bob Phone',
      })
      expect(bobAuth.status).toBe(200)
      expect(bobAuth.data.user.subject).toBe('tailscale:bob@example.com')

      // Connect Owner, Alice (device 1), and Bob
      const owner = await openRpc(port, cfg.token)
      const alice1 = await openRpc(port, aliceAuth1.data.accessToken)
      const bob = await openRpc(port, bobAuth.data.accessToken)

      expect(owner.hello.viewerRole).toBe('owner')
      expect(owner.hello.viewerSubject).toBe(OWNER_SUBJECT)
      expect(alice1.hello.viewerRole).toBe('family_member')
      expect(alice1.hello.viewerSubject).toBe('tailscale:alice@example.com')

      // Alice receives plugin-declared healthArchive portal (no hardcoded owner stripping)
      const aliceStatus = await alice1.call('hub.status')
      expect(aliceStatus.viewerSubject).toBe('tailscale:alice@example.com')
      expect(aliceStatus.portals[0]?.healthArchive?.sessionPath).toBe('/api/v1/healthkit/session')

      // Owner creates a session; Alice creates a session; Bob creates a session
      const ownerSess = await owner.call('session.create', { engineId: 'assistant', cwd: '', title: 'Owner Secret' })
      const aliceSess = await alice1.call('session.create', { engineId: 'assistant', cwd: '', title: 'Alice Private' })
      const bobSess = await bob.call('session.create', { engineId: 'assistant', cwd: '', title: 'Bob Private' })

      await owner.call('session.prompt', { sessionId: ownerSess.session.id, text: 'hello from owner' })
      await alice1.call('session.prompt', { sessionId: aliceSess.session.id, text: 'hello from alice' })
      await new Promise(r => setTimeout(r, 30))

      // Owner-scoped NotificationService must receive owner events and NEVER receive non-owner events!
      expect(observedNotificationSessions).toContain(ownerSess.session.id)
      expect(observedNotificationSessions).not.toContain(aliceSess.session.id)
      expect(observedNotificationSessions).not.toContain(bobSess.session.id)

      // MUTUAL STRICT ISOLATION:
      // - Owner only sees ownerSess (does NOT see Alice's or Bob's sessions in list or search!)
      expect((await owner.call('session.list')).sessions.map((s: any) => s.id)).toEqual([ownerSess.session.id])
      const ownerSearch = await owner.call('session.search', { query: 'hello from alice' })
      expect(ownerSearch.hits).toEqual([])
      const aliceSearch = await alice1.call('session.search', { query: 'hello from alice' })
      expect(aliceSearch.hits.map((h: any) => h.sessionId)).toEqual([aliceSess.session.id])
      await expect(owner.call('stream.subscribe', { sessionId: aliceSess.session.id, afterSeq: -1 })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })

      // - Alice only sees aliceSess; cannot see owner or Bob
      expect((await alice1.call('session.list')).sessions.map((s: any) => s.id)).toEqual([aliceSess.session.id])
      await expect(alice1.call('stream.subscribe', { sessionId: bobSess.session.id, afterSeq: -1 })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })
      await expect(alice1.call('stream.subscribe', { sessionId: ownerSess.session.id, afterSeq: -1 })).rejects.toMatchObject({
        code: ErrorCode.Unauthorized,
      })

      // - Bob only sees bobSess
      expect((await bob.call('session.list')).sessions.map((s: any) => s.id)).toEqual([bobSess.session.id])

      // A link crosses subjects only for the explicit selection, never for the source session.
      expect(alice1.hello.capabilities).toContain('feature.conversation-share.v1')
      const source = { hubId: cfg.hubId, sessionId: ownerSess.session.id }
      await expect(alice1.call('share.preview', source)).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      const preview = await owner.call('share.preview', source)
      const selection = { ...source, indexes: [0], throughSeq: preview.throughSeq, revision: preview.revision }
      await expect(alice1.call('share.create', selection)).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      await expect(owner.call('share.create', { ...selection, messages: [] })).rejects.toMatchObject({ code: ErrorCode.InvalidParams })
      const created = await owner.call('share.create', selection)
      const ref = { hubId: cfg.hubId, shareId: created.shareId }
      const alice2 = await openRpc(port, aliceAuth2.data.accessToken, async call => {
        await expect(call('share.read', ref)).rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      })
      // Multi-device / token-renewal continuity: the link never adds the source session to a reader's list.
      expect((await alice2.call('session.list')).sessions.map((s: any) => s.id)).toEqual([aliceSess.session.id])
      const aliceSnap = await alice2.call('stream.subscribe', { sessionId: aliceSess.session.id, afterSeq: -1 })
      expect(aliceSnap.events.some((e: any) => e.type === 'message.assistant.delta' && e.text.includes('tailscale:alice@example.com'))).toBe(true)
      await expect(bob.call('share.read', { ...ref, hubId: 'other' })).rejects.toMatchObject({ code: ErrorCode.NotFound })
      expect(await alice1.call('share.read', ref)).toEqual({
        messages: [{ role: 'user', text: 'hello from owner' }], expiresAt: created.expiresAt, canRevoke: false,
      })
      await expect(alice1.call('stream.subscribe', { sessionId: source.sessionId, afterSeq: -1 }))
        .rejects.toMatchObject({ code: ErrorCode.Unauthorized })
      await expect(bob.call('share.revoke', ref)).rejects.toMatchObject({ code: ErrorCode.NotFound })
      expect((await owner.call('share.read', ref)).canRevoke).toBe(true)
      await owner.call('share.revoke', ref)
      await expect(alice1.call('share.read', ref)).rejects.toMatchObject({ code: ErrorCode.NotFound })

      // Plugin received viewerSubject on both portal listing and prompt turns
      expect(observedPluginCalls).toContain('portals:family_member:tailscale:alice@example.com')
      expect(observedPluginCalls).toContain('prompt:family_member:tailscale:alice@example.com:hello from alice')

      await alice2.close()
      await bob.close()
      await alice1.close()
      await owner.close()
    } finally {
      await server.stop()
    }
  })
})
