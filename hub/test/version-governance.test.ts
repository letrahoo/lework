import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION, type MethodResult } from '@lework/protocol'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer, inferClientChannel } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { resolveHubRuntimeVersion } from '../src/version.ts'

process.env.LEWORK_HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-ver-gov-test-'))

class TestRpcClient {
  private ws!: WebSocket
  private nextId = 1
  private readonly pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()

  async connect(url: string): Promise<void> {
    this.ws = new WebSocket(url, { rejectUnauthorized: false })
    await new Promise<void>((resolve, reject) => {
      this.ws.once('open', () => resolve())
      this.ws.once('error', reject)
    })
    this.ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const waiter = this.pending.get(msg.id)
        if (!waiter) return
        this.pending.delete(msg.id)
        if (msg.error) waiter.reject(msg.error)
        else waiter.resolve(msg.result)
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

  async close(): Promise<void> {
    if (!this.ws || this.ws.readyState === WebSocket.CLOSED) return
    await new Promise<void>(resolve => {
      this.ws.once('close', () => resolve())
      this.ws.close()
    })
  }
}

describe('Version resolution and Hub connected-client observability (#66)', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('resolves local dev version as latestTag-dev+sha while keeping exact tags clean', () => {
    const localDev = resolveHubRuntimeVersion({
      packageVersion: '0.9.0',
      env: {},
      gitRunner: args => {
        if (args.includes('--merged')) return 'v0.9.22\nv0.9.21\n'
        if (args.includes('--points-at')) return ''
        if (args.includes('--short=7')) return 'db77f9e'
        return ''
      },
    })
    expect(localDev.version).toBe('0.9.22-dev+db77f9e')
    expect(localDev.baseVersion).toBe('0.9.22')
    expect(localDev.channel).toBe('local')

    const taggedRelease = resolveHubRuntimeVersion({
      packageVersion: '0.9.0',
      env: {},
      gitRunner: args => {
        if (args.includes('--merged')) return 'v0.9.22\n'
        if (args.includes('--points-at')) return 'v0.9.22\n'
        if (args.includes('--short=7')) return 'db77f9e'
        return ''
      },
    })
    expect(taggedRelease.version).toBe('0.9.22')
    expect(taggedRelease.channel).toBe('release')

    const explicitEnv = resolveHubRuntimeVersion({
      packageVersion: '0.9.0',
      env: { LEWORK_VERSION: 'v1.2.0' },
      gitRunner: () => '',
    })
    expect(explicitEnv.version).toBe('1.2.0')
    expect(explicitEnv.channel).toBe('release')

    const noGitFallback = resolveHubRuntimeVersion({
      packageVersion: '0.9.0',
      env: {},
      gitRunner: () => '',
    })
    expect(noGitFallback.version).toBe('0.9.0')
  })

  it('classifies client connection channels accurately', () => {
    expect(inferClientChannel('127.0.0.1')).toBe('loopback')
    expect(inferClientChannel('::ffff:127.0.0.1')).toBe('loopback')
    expect(inferClientChannel('100.88.12.34')).toBe('tailscale')
    expect(inferClientChannel('192.168.1.42')).toBe('lan')
    expect(inferClientChannel('10.37.34.14')).toBe('lan')
    expect(inferClientChannel('203.0.113.5')).toBe('remote')
  })

  it('tracks active connected clients in hub.status and /v1/status and removes disconnected ones', async () => {
    const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-clients-track-'))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))

    const server = new HubServer({
      config: {
        hubId: 'hub_obs_test',
        name: 'Obs Hub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token: 'obs-test-secret-token-1234',
        cpaEndpoint: 'http://127.0.0.1:8317',
        workspaceRoots: [tmpDir],
      },
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      automationDataDir: tmpDir,
      configFilePath: null,
    })
    const { port } = await server.start()
    cleanups.push(() => server.stop())

    const clientA = new TestRpcClient()
    const clientB = new TestRpcClient()
    await clientA.connect(`wss://127.0.0.1:${port}/v1/ws`)
    await clientB.connect(`wss://127.0.0.1:${port}/v1/ws`)
    cleanups.push(() => clientA.close())
    cleanups.push(() => clientB.close())

    const helloA = await clientA.call<MethodResult<'hub.hello'>>('hub.hello', {
      protocolVersion: PROTOCOL_VERSION,
      token: 'obs-test-secret-token-1234',
      client: { name: 'Lework Desktop', platform: 'macOS Desktop', version: '0.9.22-dev+abc1234' },
    })
    expect(helloA.capabilities).toContain('hub.observability.v1')

    await clientB.call<MethodResult<'hub.hello'>>('hub.hello', {
      protocolVersion: PROTOCOL_VERSION,
      token: 'obs-test-secret-token-1234',
      client: { name: 'Lework iOS', platform: 'iOS 18.2', version: '0.9.22' },
    })

    const status = await clientA.call<MethodResult<'hub.status'>>('hub.status')
    expect(status.connectedClients).toHaveLength(2)
    expect(status.connectedClients?.map(c => c.name).sort()).toEqual(['Lework Desktop', 'Lework iOS'])
    expect(status.connectedClients?.every(c => c.channel === 'loopback')).toBe(true)

    // Verify HTTP /v1/status exposes the same live connectedClients snapshot for `lework status` / `lework clients`
    const httpStatus = await new Promise<MethodResult<'hub.status'>>((resolve, reject) => {
      const req = https.request(
        {
          host: '127.0.0.1',
          port,
          path: '/v1/status',
          method: 'GET',
          rejectUnauthorized: false,
          headers: { authorization: 'Bearer obs-test-secret-token-1234' },
        },
        res => {
          let buf = ''
          res.setEncoding('utf8')
          res.on('data', chunk => (buf += chunk))
          res.on('end', () => resolve(JSON.parse(buf)))
        },
      )
      req.on('error', reject)
      req.end()
    })
    expect(httpStatus.connectedClients).toHaveLength(2)

    await clientB.close()
    await new Promise(r => setTimeout(r, 80))

    const statusAfterClose = await clientA.call<MethodResult<'hub.status'>>('hub.status')
    expect(statusAfterClose.connectedClients).toHaveLength(1)
    expect(statusAfterClose.connectedClients?.[0]?.name).toBe('Lework Desktop')
  })
})
