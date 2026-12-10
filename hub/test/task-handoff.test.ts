import os from 'node:os'
import path from 'node:path'
import fs from 'node:fs'
import { afterEach, expect, it, vi } from 'vitest'
import type { EngineAdapter } from '../src/engines/types.ts'
import type { AgentEvent } from '@lework/protocol'
import { handoffContext } from '../src/storage/task-handoff.ts'
import { SessionManager } from '../src/session-manager.ts'

afterEach(() => vi.unstubAllEnvs())

it.each([false, true])('continues after quota exhaustion and restores the timeline (send while running: %s)', async queued => {
  const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-handoff-')))
  vi.stubEnv('LEWORK_HOME', path.join(root, 'data'))
  vi.stubEnv('HOME', path.join(root, 'home'))
  const calls: [string, string][] = []
  let opening: (() => Promise<void>) | undefined
  let closedUncommitted = false
  let exhaustQuota: () => void = () => {}
  const quotaGate = new Promise<void>(resolve => { exhaustQuota = resolve })
  function adapter(id: string): EngineAdapter {
    return {
      id, displayName: id, kind: 'embedded',
      probe: async () => ({ installed: true, ready: true }),
      capabilities: () => ({ permissions: false, images: false, modes: false, cancel: false, history: false, modelSwitch: false }),
      async openSession(init) {
        init.onModelsChanged?.('default-' + id, [{ id: 'default-' + id, name: id }])
        if (id === 'slow') await opening?.()
        if (id === 'broken') throw Error('engine unavailable')
        return {
          sessionId: init.sessionId, cwd: init.cwd,
          async prompt(turnId, text) {
            calls.push([id, text])
            if (calls.length === 1) {
              await quotaGate
              throw Error('quota exhausted')
            }
            init.emit({ type: 'message.assistant.delta', messageId: turnId, text: 'verified' })
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          },
          async respondPermission() {}, async close() { if (id === 'slow') closedUncommitted = true }, async cancel() {},
        }
      },
    }
  }
  function manager() {
    return new SessionManager([root], ['a', 'b', 'broken', 'slow'].map(adapter), { onEvent() {}, onSessionUpdated() {} })
  }
  let hub = manager()
  try {
    const { id } = await hub.createSession({ engineId: 'a', cwd: root })
    await hub.prompt(id, 'repair the parser')
    if (queued) {
      await hub.prompt(id, 'continue', { engineId: 'b', mode: 'plan', reasoningEffort: 'high' })
      expect(calls.length).toBe(1)
      exhaustQuota()
    } else {
      exhaustQuota()
      await vi.waitFor(() => expect(hub.getSessionMeta(id)?.state).toBe('idle'))
      let release!: () => void
      let started!: () => void
      const starting = new Promise<void>(resolve => { started = resolve })
      opening = () => { started(); return new Promise<void>(resolve => { release = resolve }) }
      const switchAttempt = hub.prompt(id, 'cancel me', { engineId: 'slow' })
      await starting
      await hub.cancel(id)
      release()
      await expect(switchAttempt).rejects.toThrow()
      expect(closedUncommitted).toBe(true)
      expect(hub.getSessionMeta(id)?.engineId).toBe('a')
      await expect(hub.prompt(id, 'continue', { engineId: 'broken' })).rejects.toThrow()
      expect(hub.getSessionMeta(id)?.engineId).toBe('a')
      await hub.prompt(id, 'continue', { engineId: 'b', mode: 'plan', reasoningEffort: 'high' })
    }
    await vi.waitFor(() => {
      expect(hub.getSessionMeta(id)?.engineId).toBe('b')
      expect(hub.getSessionMeta(id)?.state).toBe('idle')
    })
    expect(calls.map(([engine]) => engine)).toEqual(['a', 'b'])
    expect(calls[1]?.[1]).toContain('repair the parser')
    expect(hub.getSessionMeta(id)?.models?.[0]?.id).toBe('default-b')
    const before = hub.subscribeSnapshot(id, -1).events
    expect(before.filter(ev => ev.type === 'message.user').map(ev => ev.text)).toEqual(['repair the parser', 'continue'])
    await hub.closeAll()
    hub = manager()
    expect(hub.subscribeSnapshot(id, -1).events).toEqual(before)
    await hub.prompt(id, 'resume')
    await vi.waitFor(() => expect(hub.getSessionMeta(id)?.state).toBe('idle'))
    expect(hub.getSessionMeta(id)).toMatchObject({ mode: 'plan', reasoningEffort: 'high' })
    await hub.prompt(id, 'finalize', { engineId: 'a' })
    expect(calls.at(-1)?.[1]).toContain('verified')
    expect(hub.getSessionMeta(id)?.engineId).toBe('a')
  } finally {
    await hub.closeAll()
    fs.rmSync(root, { recursive: true, force: true })
  }
})

it('bounds long histories and retains the initial request, recent dialogue, tool paths and plan', () => {
  const base = { sessionId: 'task', ts: 10, seq: 0 }
  const events: AgentEvent[] = [
    { ...base, type: 'message.user', messageId: 'first', text: 'fix parser' },
    ...Array.from({ length: 20 }, (_, i) => ({
      ...base, type: 'message.assistant.delta' as const, messageId: String(i), text: 'x'.repeat(3000),
    })),
    { ...base, type: 'tool.call', toolCallId: 't', title: 'Edit', kind: 'edit', status: 'completed', locations: ['parse.ts'] },
    { ...base, type: 'plan.updated', entries: [{ status: 'pending', content: 'verify on iOS' }] },
    { ...base, type: 'message.user', messageId: 'last', text: 'run the regression test' },
  ]
  const result = handoffContext(events)
  for (const expected of ['fix parser', 'run the regression test', 'verify on iOS', 'parse.ts']) {
    expect(result).toContain(expected)
  }
  expect(result.length).toBeLessThan(35_000)
})
