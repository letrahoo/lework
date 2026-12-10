import { Buffer } from 'node:buffer'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import {
  ErrorCode,
  PROTOCOL_VERSION,
  TERMINAL_CAPABILITY,
  type TerminalExitedNotification,
  type TerminalOpenResult,
  type TerminalOutputNotification,
} from '@lework/protocol'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { loadOrCreateHubTls } from '../src/security/tls.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'

process.env.LEWORK_HOME = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-test-'))

class TerminalTestClient {
  private ws!: WebSocket
  private nextId = 1
  private readonly pending = new Map<number, { resolve: (v: any) => void; reject: (e: any) => void }>()
  private readonly outputByTerm = new Map<string, Buffer[]>()
  private readonly exitsByTerm = new Map<string, TerminalExitedNotification>()

  async connect(port: number, token: string): Promise<{ capabilities: string[] }> {
    this.ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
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
      if (msg.method === 'terminal.output' && msg.params) {
        const n = msg.params as TerminalOutputNotification
        const arr = this.outputByTerm.get(n.terminalId) ?? []
        arr.push(Buffer.from(n.dataBase64, 'base64'))
        this.outputByTerm.set(n.terminalId, arr)
      } else if (msg.method === 'terminal.exited' && msg.params) {
        const n = msg.params as TerminalExitedNotification
        this.exitsByTerm.set(n.terminalId, n)
      }
    })
    return await this.call('hub.hello', {
      protocolVersion: PROTOCOL_VERSION,
      token,
      client: { name: 'lework-desktop', version: '0.10.0', platform: 'darwin' },
    })
  }

  call<T = any>(method: string, params?: unknown): Promise<T> {
    const id = this.nextId++
    return new Promise<T>((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify({ jsonrpc: '2.0', id, method, params }))
    })
  }

  readText(terminalId: string, replayBase64?: string): string {
    const chunks: Buffer[] = []
    if (replayBase64) chunks.push(Buffer.from(replayBase64, 'base64'))
    chunks.push(...(this.outputByTerm.get(terminalId) ?? []))
    return Buffer.concat(chunks).toString('utf8')
  }

  async waitForOutput(
    terminalId: string,
    needle: string,
    replayBase64?: string,
    timeoutMs = 5_000,
  ): Promise<string> {
    const deadline = Date.now() + timeoutMs
    while (Date.now() < deadline) {
      const cur = this.readText(terminalId, replayBase64)
      if (cur.includes(needle)) return cur
      await new Promise(r => setTimeout(r, 35))
    }
    throw new Error(
      `Timed out waiting for "${needle}" in terminal ${terminalId}; got: ${JSON.stringify(this.readText(terminalId, replayBase64))}`,
    )
  }

  async waitForExit(terminalId: string, timeoutMs = 5_000): Promise<TerminalExitedNotification> {
    const deadline = Date.now() + timeoutMs
    while (Date.now() < deadline) {
      const hit = this.exitsByTerm.get(terminalId)
      if (hit) return hit
      await new Promise(r => setTimeout(r, 35))
    }
    throw new Error(`Timed out waiting for terminal ${terminalId} exit`)
  }

  close(): void {
    try {
      this.ws?.close()
    } catch {
      // ignore
    }
  }
}

describe('HubServer integrated PTY TerminalManager', () => {
  const servers: HubServer[] = []
  const clients: TerminalTestClient[] = []
  const origPath = process.env.PATH

  afterEach(async () => {
    process.env.PATH = origPath
    for (const c of clients.splice(0)) c.close()
    for (const s of servers.splice(0)) await s.stop()
  })

  it('spawns interactive workspace PTY shell, streams UTF-8 output, resizes, and enforces PathGuard', async () => {
    const tmpRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-ws-')))
    const fakeHome = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-home-')))
    const token = 'term-test-secret-token-123456'

    const server = new HubServer({
      config: {
        hubId: 'hub_term_1',
        name: 'TermTestHub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token,
        workspaceRoots: [tmpRoot],
        cpaEndpoint: 'http://127.0.0.1:8317',
      },
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
      tls: loadOrCreateHubTls({ dir: fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-tls-')) }),
      configFilePath: null,
      terminalOptions: { shellBinary: '/bin/sh' },
    })
    servers.push(server)
    const { port } = await server.start()

    const client = new TerminalTestClient()
    clients.push(client)
    const hello = await client.connect(port, token)
    expect(hello.capabilities).toContain(TERMINAL_CAPABILITY)

    // PathGuard must reject opening a terminal outside allowed workspaceRoots
    await expect(
      client.call('terminal.open', {
        cwd: fakeHome,
        mode: 'shell',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.PathNotAllowed })

    const opened = await client.call<TerminalOpenResult>('terminal.open', {
      cwd: tmpRoot,
      mode: 'shell',
      cols: 110,
      rows: 30,
    })
    expect(opened.terminal.targetKind).toBe('shell')
    expect(opened.terminal.cwd).toBe(tmpRoot)

    await client.call('terminal.write', {
      terminalId: opened.terminal.terminalId,
      data: 'pwd; echo "中文OK"; stty size\n',
    })
    await client.waitForOutput(opened.terminal.terminalId, tmpRoot, opened.replayDataBase64)
    await client.waitForOutput(opened.terminal.terminalId, '中文OK', opened.replayDataBase64)
    await client.waitForOutput(opened.terminal.terminalId, '30 110', opened.replayDataBase64)

    await client.call('terminal.resize', {
      terminalId: opened.terminal.terminalId,
      cols: 132,
      rows: 44,
    })
    await client.call('terminal.write', {
      terminalId: opened.terminal.terminalId,
      data: 'stty size\n',
    })
    await client.waitForOutput(opened.terminal.terminalId, '44 132', opened.replayDataBase64)

    await client.call('terminal.write', {
      terminalId: opened.terminal.terminalId,
      data: 'exit 0\n',
    })
    const exited = await client.waitForExit(opened.terminal.terminalId)
    expect(exited.exitCode).toBe(0)
  })

  it('auto-resumes idle engine CLI session on terminal.open and guards concurrent session.prompt', async () => {
    const tmpRoot = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-eng-')))
    const fakeHome = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-enghome-')))
    const fakeBinDir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-fake-bin-'))

    // Create a mock interactive `claude` CLI binary that prints its resume arguments and reads stdin
    const fakeClaudeBin = path.join(fakeBinDir, 'claude')
    fs.writeFileSync(
      fakeClaudeBin,
      '#!/bin/sh\necho "FAKE_CLAUDE_ARGS:$*"\nread line\necho "CLAUDE_ECHO:$line"\n',
      { mode: 0o755 },
    )
    process.env.PATH = `${fakeBinDir}${path.delimiter}${origPath ?? ''}`

    // Seed a discovered host:claude session in fakeHome
    const encodedProj = tmpRoot.replace(/[^A-Za-z0-9]/g, '-')
    const projDir = path.join(fakeHome, '.claude', 'projects', encodedProj)
    fs.mkdirSync(projDir, { recursive: true })
    const convId = '11111111-2222-3333-4444-555555555555'
    fs.writeFileSync(
      path.join(projDir, `${convId}.jsonl`),
      [
        JSON.stringify({
          type: 'user',
          sessionId: convId,
          cwd: tmpRoot,
          timestamp: '2026-12-10T04:00:00.000Z',
          message: { role: 'user', content: 'Inspect architecture' },
        }),
        JSON.stringify({
          type: 'assistant',
          sessionId: convId,
          cwd: tmpRoot,
          timestamp: '2026-12-10T04:00:03.000Z',
          message: { role: 'assistant', content: [{ type: 'text', text: 'Architecture looks clean.' }] },
        }),
      ].join('\n') + '\n',
    )

    const token = 'term-engine-token-12345678'
    const server = new HubServer({
      config: {
        hubId: 'hub_term_eng',
        name: 'TermEngineHub',
        role: 'standalone',
        host: '127.0.0.1',
        port: 0,
        token,
        workspaceRoots: [tmpRoot],
        cpaEndpoint: 'http://127.0.0.1:8317',
      },
      adapters: [new DiagnosticEchoAdapter()],
      hostInspector: new HostTaskInspector({ homeDir: fakeHome }),
      tls: loadOrCreateHubTls({ dir: fs.mkdtempSync(path.join(os.tmpdir(), 'lework-term-engtls-')) }),
      configFilePath: null,
      terminalOptions: {
        shellBinary: '/bin/sh',
        engineBinaries: { claude: fakeClaudeBin },
      },
    })
    servers.push(server)
    const { port } = await server.start()

    const client = new TerminalTestClient()
    clients.push(client)
    await client.connect(port, token)

    const hostSessionId = `host:claude:${convId}`
    const opened = await client.call<TerminalOpenResult>('terminal.open', {
      sessionId: hostSessionId,
      mode: 'auto',
      cols: 100,
      rows: 28,
    })

    expect(opened.terminal.targetKind).toBe('engine_cli')
    expect(opened.terminal.engineId).toBe('claude')
    expect(opened.terminal.commandPreview).toBe(`claude --resume ${convId}`)

    await client.waitForOutput(
      opened.terminal.terminalId,
      `FAKE_CLAUDE_ARGS:--resume ${convId}`,
      opened.replayDataBase64,
      2_000,
    )

    // Reopening with reuseExisting (default for 'auto') returns the exact same live terminal + replay buffer
    const reopened = await client.call<TerminalOpenResult>('terminal.open', {
      sessionId: hostSessionId,
      mode: 'auto',
    })
    expect(reopened.terminal.terminalId).toBe(opened.terminal.terminalId)
    expect(Buffer.from(reopened.replayDataBase64 ?? '', 'base64').toString('utf8')).toContain(
      `FAKE_CLAUDE_ARGS:--resume ${convId}`,
    )

    // Opening an explicit 'shell' tab alongside the engine terminal creates a separate shell PTY in the same cwd
    const sidecarShell = await client.call<TerminalOpenResult>('terminal.open', {
      sessionId: hostSessionId,
      mode: 'shell',
    })
    expect(sidecarShell.terminal.terminalId).not.toBe(opened.terminal.terminalId)
    expect(sidecarShell.terminal.targetKind).toBe('shell')
    expect(sidecarShell.terminal.cwd).toBe(tmpRoot)

    // While interactive engine CLI terminal is running, chat prompt rejects cleanly instead of spawning conflicting ACP
    await expect(
      client.call('session.prompt', {
        sessionId: hostSessionId,
        text: 'conflicting headless prompt',
      }),
    ).rejects.toMatchObject({ code: ErrorCode.Conflict })

    // Send input to finish the mock CLI
    await client.call('terminal.write', {
      terminalId: opened.terminal.terminalId,
      data: '/status\n',
    })
    await client.waitForOutput(opened.terminal.terminalId, 'CLAUDE_ECHO:/status', undefined, 2_000)
    await client.waitForExit(opened.terminal.terminalId, 2_000)

    await client.call('terminal.close', { terminalId: sidecarShell.terminal.terminalId })
  })
})
