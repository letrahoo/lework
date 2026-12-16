import { once } from 'node:events'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { HubServer } from '../src/server.ts'

it('lets a suspended phone resume on the same socket, but expires silent mobile and desktop clients', async () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-mobile-heartbeat-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', home)
  // Advance heartbeat ticks while leaving real TLS, socket I/O and authentication deadlines alone.
  vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
  const token = 'test-mobile-heartbeat-token'
  const sockets: WebSocket[] = []
  const server = new HubServer({
    config: {
      hubId: 'hub_mobile', name: 'Mobile', role: 'slave', host: '127.0.0.1', port: 0,
      token, workspaceRoots: [home], cpaEndpoint: 'http://127.0.0.1:8317',
    },
    adapters: [new DiagnosticEchoAdapter()],
  })
  try {
    const { port } = await server.start()
    async function call(ws: WebSocket, method: string, params: object) {
      const reply = once(ws, 'message')
      ws.send(JSON.stringify({ jsonrpc: '2.0', id: 1, method, params }))
      const [raw] = await reply
      expect(JSON.parse(String(raw))).toHaveProperty('result')
    }
    async function connect(name: string, platform: string) {
      const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false, autoPong: false })
      sockets.push(ws)
      await once(ws, 'open')
      await call(ws, 'hub.hello', { protocolVersion: PROTOCOL_VERSION, token, client: { name, platform, version: '0.12.1' } })
      return ws
    }

    const desktop = await connect('lework-desktop', 'macOS')
    const phone = await connect('lework-mobile', 'iOS 18')
    const silent = await connect('lework-mobile', 'Android 15')
    const desktopClosed = once(desktop, 'close')
    vi.advanceTimersByTime(40_000)
    await desktopClosed
    vi.advanceTimersByTime(200_000)
    expect(server.getConnectedClients().map(c => c.name)).toEqual(['lework-mobile', 'lework-mobile'])
    await call(phone, 'workspace.list', {})

    const silentClosed = once(silent, 'close')
    vi.advanceTimersByTime(60_000)
    await silentClosed
    expect(server.getConnectedClients().map(c => c.platform)).toEqual(['iOS 18'])
    await call(phone, 'workspace.list', {})
  } finally {
    for (const ws of sockets) ws.terminate()
    await server.stop()
    vi.useRealTimers()
    vi.unstubAllEnvs()
    fs.rmSync(home, { recursive: true, force: true })
  }
})
