import crypto from 'node:crypto'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION, type AgentEvent } from '@lework/protocol'
import { loadOrCreateHubTls } from '../src/security/tls.ts'
import { HubServer } from '../src/server.ts'

class MiniWsClient {
  private ws!: WebSocket
  private nextId = 1
  private pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
  readonly events: AgentEvent[] = []

  async connect(url: string): Promise<void> {
    this.ws = new WebSocket(url, { rejectUnauthorized: false })
    this.ws.on('message', raw => {
      const msg = JSON.parse(String(raw))
      if (typeof msg.id === 'number') {
        const waiter = this.pending.get(msg.id)
        if (waiter) {
          this.pending.delete(msg.id)
          if (msg.error) waiter.reject(msg.error)
          else waiter.resolve(msg.result)
        }
      } else if (msg.method === 'stream.event' && msg.params?.event) {
        this.events.push(msg.params.event as AgentEvent)
      }
    })
    await new Promise<void>((resolve, reject) => {
      this.ws.once('open', () => resolve())
      this.ws.once('error', reject)
    })
  }

  call<T = any>(method: string, params: Record<string, unknown> = {}): Promise<T> {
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

describe('v0.6.0 Experience Optimizations: @file Search & Image Prompts', () => {
  afterEach(() => {
    vi.useRealTimers()
  })

  it('serves workspace.files fuzzy search (filtering secrets) and stages multimodal images on session.prompt', async () => {
    const prevHome = process.env.LEWORK_HOME
    const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-exp-home-'))
    process.env.LEWORK_HOME = tmpHome
    const tmpWs = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-exp-ws-'))
    const tlsDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-exp-tls-'))
    fs.mkdirSync(path.join(tmpWs, 'src', 'ui'), { recursive: true })
    fs.writeFileSync(path.join(tmpWs, 'README.md'), '# Demo\n')
    fs.writeFileSync(path.join(tmpWs, 'src', 'server.ts'), 'export const ok = true\n')
    fs.writeFileSync(path.join(tmpWs, 'src', 'ui', 'SessionComposer.kt'), 'class Composer\n')
    // Secret files that MUST never leak into @file autocomplete
    fs.writeFileSync(path.join(tmpWs, '.env'), 'SECRET_KEY=123\n')
    fs.writeFileSync(path.join(tmpWs, 'id_rsa'), 'PRIVATE KEY\n')

    const token = crypto.randomBytes(18).toString('base64url')
    const hub = new HubServer({
      config: {
        hubId: 'hub_exp_test',
        name: 'ExpTestHost',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token,
        workspaceRoots: [tmpWs],
        cpaEndpoint: 'http://127.0.0.1:59999',
      },
      tls: loadOrCreateHubTls({ dir: tlsDir, commonName: 'lework-exp-test' }),
    })
    const { port } = await hub.start()
    const client = new MiniWsClient()

    try {
      await client.connect(`wss://127.0.0.1:${port}/v1/ws`)
      await client.call('hub.hello', {
        protocolVersion: PROTOCOL_VERSION,
        token,
        client: { name: 'test-client', version: '0.6.0', platform: 'test' },
      })

      const allFiles = await client.call<{ path: string; files: string[] }>('workspace.files', { path: tmpWs })
      expect(allFiles.files).toContain('README.md')
      expect(allFiles.files).toContain('src/server.ts')
      expect(allFiles.files).toContain('src/ui/SessionComposer.kt')
      expect(allFiles.files).not.toContain('.env')
      expect(allFiles.files).not.toContain('id_rsa')

      const filtered = await client.call<{ path: string; files: string[] }>('workspace.files', {
        path: tmpWs,
        query: 'composer',
      })
      expect(filtered.files).toEqual(['src/ui/SessionComposer.kt'])

      // Stage the image with the deterministic engine; no model service is needed
      const { session } = await client.call('session.create', {
        engineId: 'mock',
        cwd: tmpWs,
      })
      const onePxPngBase64 =
        'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII='
      const { turnId } = await client.call('session.prompt', {
        sessionId: session.id,
        text: '',
        images: [
          {
            mimeType: 'image/png',
            dataBase64: onePxPngBase64,
            fileName: 'screenshot.png',
          },
        ],
      })
      expect(turnId).toMatch(/^turn_/)

      await vi.waitFor(() => {
        const done = client.events.find((e: AgentEvent) => e.sessionId === session.id && e.type === 'turn.done')
        expect(done).toBeTruthy()
      })
      const userEv = client.events.find(
        (e: AgentEvent): e is Extract<AgentEvent, { type: 'message.user' }> =>
          e.sessionId === session.id && e.type === 'message.user',
      )
      expect(userEv?.imageCount).toBe(1)
    } finally {
      client.close()
      await hub.stop()
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpHome, { recursive: true, force: true })
      fs.rmSync(tmpWs, { recursive: true, force: true })
      fs.rmSync(tlsDir, { recursive: true, force: true })
    }
  })
})
