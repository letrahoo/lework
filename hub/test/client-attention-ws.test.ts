import { once } from 'node:events'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { it, expect, vi } from 'vitest'
import { HubServer } from '../src/server.ts'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { IssuedTokenStore } from '../src/auth/token-store.ts'

const sendApns = vi.hoisted(() => vi.fn(async () => ({ ok: true })))
vi.mock('../src/notifications/apns.ts', () => ({
  createApnsProvider: () => ({ environment: 'sandbox', send: sendApns, dispose: () => {} }),
}))

it('syncs a real turn to both subscribers but selects only desktop, then APNs when desktop exits', async () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-push-ws-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  const workspace = path.join(home, 'workspace')
  fs.mkdirSync(workspace)
  const token = 'owner-token-for-test'
  const server = new HubServer({ config: { token, name: 'Test', hubId: 'attention-test', host: '127.0.0.1', port: 0,
    role: 'standalone', workspaceRoots: [workspace], cpaEndpoint: 'http://127.0.0.1:59999' }, adapters: [new DiagnosticEchoAdapter()] })
  const sockets: WebSocket[] = []
  try {
    const { port } = await server.start()
    async function connect(platform: string, credential = token) {
      const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
      sockets.push(ws)
      const alerts: unknown[] = [], turns: string[] = []
      const pending = new Map<number, (frame: any) => void>()
      let next = 0
      ws.on('message', bytes => {
        const frame = JSON.parse(bytes.toString())
        if (frame.method === 'notification.push') alerts.push(frame.params)
        if (frame.method === 'stream.event' && frame.params.event.type === 'turn.done') turns.push(frame.params.event.turnId)
        pending.get(frame.id)?.(frame)
        pending.delete(frame.id)
      })
      const call = (method: string, params: object) => new Promise<any>((resolve, reject) => {
        const id = ++next
        pending.set(id, frame => frame.error ? reject(new Error(frame.error.message)) : resolve(frame.result))
        ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
      })
      await once(ws, 'open')
      await call('hub.hello', { protocolVersion: PROTOCOL_VERSION, token: credential, client: { name: 'test', platform, version: '1' } })
      return { ws, call, alerts, turns }
    }
    const phone = await connect('iOS 18'), desk = await connect('macOS')
    const viewerToken = 'lework_dt.restricted-test-token'
    new IssuedTokenStore().record(viewerToken, 'viewer', 'viewer', Date.now() + 60000, 'viewer')
    const viewer = await connect('macOS', viewerToken)
    await expect(viewer.call('client.registerAttention', { kind: 'desktop' })).rejects.toThrow()
    expect(await phone.call('client.registerAttention', { kind: 'ios', token: 'aabb', environment: 'sandbox' })).toEqual({ ok: true })
    expect(await desk.call('client.registerAttention', { kind: 'desktop' })).toEqual({ ok: true })
    const { session } = await phone.call('session.create', { engineId: 'mock', cwd: workspace })
    for (const client of [desk, phone]) await client.call('stream.subscribe', { sessionId: session.id, afterSeq: -1 })
    const prompt = () => phone.call('session.prompt', { sessionId: session.id, text: 'hello' })
    const first = await prompt()
    await vi.waitFor(() => {
      expect(phone.turns).toContain(first.turnId)
      expect(desk.turns).toContain(first.turnId)
      expect(desk.alerts).toHaveLength(1)
    })
    expect(phone.alerts).toHaveLength(0)
    expect(sendApns).not.toHaveBeenCalled()
    const closed = once(desk.ws, 'close')
    desk.ws.close()
    await closed
    await prompt()
    await vi.waitFor(() => expect(sendApns).toHaveBeenCalledOnce())
    expect(viewer.alerts).toHaveLength(0)
  } finally {
    sockets.forEach(ws => ws.terminate())
    await server.stop()
    vi.unstubAllEnvs()
    fs.rmSync(home, { recursive: true, force: true })
  }
}, 20000)
