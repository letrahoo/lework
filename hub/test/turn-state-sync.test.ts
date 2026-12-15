import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { expect, it, vi } from 'vitest'
import { DiagnosticEchoAdapter } from '../src/engines/echo-adapter.ts'
import { SessionManager } from '../src/session-manager.ts'

it('replays a single idle transition when cancelling an approval with an open tool and immediately continuing', async () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-turn-sync-'))
  vi.stubEnv('HOME', home)
  vi.stubEnv('LEWORK_HOME', path.join(home, '.lework'))
  const manager = new SessionManager([home], [new DiagnosticEchoAdapter()], {
    onEvent() {}, onSessionUpdated() {},
  })
  try {
    const { id } = await manager.createSession({ engineId: 'mock', cwd: home })
    await manager.prompt(id, '[approve]')
    const waiting = manager.subscribeSnapshot(id, -1).session
    expect(waiting.state).toBe('waiting_permission')
    const cursor = waiting.lastSeq
    await manager.cancel(id)
    await manager.prompt(id, 'continue')
    await vi.waitFor(() => expect(manager.getSessionMeta(id)?.state).toBe('idle'))
    const { events } = manager.subscribeSnapshot(id, cursor)
    expect(events.filter(e => e.type === 'session.state').map(e => e.state)).toEqual(['idle', 'running', 'idle'])
    expect(events.filter(e => e.type === 'turn.done').map(e => e.stopReason)).toEqual(['cancelled', 'end_turn'])
    expect(events).toContainEqual(expect.objectContaining({ type: 'tool.update', status: 'failed' }))
  } finally {
    await manager.closeAll()
    vi.unstubAllEnvs()
    fs.rmSync(home, { recursive: true, force: true })
  }
})
