import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import type { AgentEvent, SessionMeta } from '@lework/protocol'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'

const tmpDirs: string[] = []
const originalLeworkHome = process.env.LEWORK_HOME

function mkTmpDir(): string {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-queued-state-')))
  tmpDirs.push(dir)
  return dir
}

afterEach(() => {
  if (originalLeworkHome === undefined) {
    delete process.env.LEWORK_HOME
  } else {
    process.env.LEWORK_HOME = originalLeworkHome
  }
  for (const d of tmpDirs.splice(0)) {
    fs.rmSync(d, { recursive: true, force: true })
  }
})

async function waitUntil(predicate: () => boolean, timeoutMs = 3_000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (predicate()) return
    await new Promise(r => setTimeout(r, 15))
  }
  throw new Error('Timed out waiting for condition')
}

function createTurnAdapter(opts?: { failFirstTurn?: 'throw' | 'event' | 'max_turn_requests' }) {
  let turnIndex = 0
  let releaseFirstTurn: (() => void) | null = null

  const adapter: EngineAdapter = {
    id: 'mock',
    displayName: 'Mock Turn Adapter',
    kind: 'embedded',
    async probe() {
      return { installed: true, ready: true, version: '1.0.0' }
    },
    capabilities() {
      return {
        permissions: true,
        images: true,
        modelSwitch: true,
        modes: true,
        history: true,
        cancel: true,
      }
    },
    async openSession(init): Promise<EngineSession> {
      return {
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId, text) {
          const idx = ++turnIndex
          init.emit({ type: 'session.state', state: 'running' })
          if (idx === 1) {
            await new Promise<void>(resolve => {
              releaseFirstTurn = resolve
            })
            if (opts?.failFirstTurn === 'throw') {
              throw new Error('simulated turn 1 failure')
            }
            if (opts?.failFirstTurn === 'event') {
              init.emit({ type: 'error', message: 'simulated adapter error' })
              init.emit({ type: 'turn.done', turnId, stopReason: 'error', error: 'simulated adapter error' })
              init.emit({ type: 'session.state', state: 'idle' })
              return
            }
            if (opts?.failFirstTurn === 'max_turn_requests') {
              init.emit({ type: 'turn.done', turnId, stopReason: 'max_turn_requests' })
              init.emit({ type: 'session.state', state: 'idle' })
              return
            }
          }
          init.emit({ type: 'message.assistant.delta', messageId: `a_${turnId}`, text: `reply:${text}` })
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async cancel() {
          releaseFirstTurn?.()
          init.emit({ type: 'turn.done', turnId: 'cancelled', stopReason: 'cancelled' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async respondPermission() {},
        async close() {
          releaseFirstTurn?.()
        },
      }
    },
  }

  return {
    adapter,
    releaseFirstTurn: () => releaseFirstTurn?.(),
  }
}

describe('Queued turn state transition hygiene', () => {
  it('suppresses transient idle between consecutive queued turns and broadcasts running before message.user', async () => {
    const tmp = mkTmpDir()
    const leworkHome = path.join(tmp, 'home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const timeline: Array<{ kind: 'event'; event: AgentEvent } | { kind: 'meta'; state: SessionMeta['state']; queued?: string[] }> = []
    const ctl = createTurnAdapter()
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: event => timeline.push({ kind: 'event', event }),
      onSessionUpdated: meta => timeline.push({ kind: 'meta', state: meta.state, queued: meta.queuedPrompts ? [...meta.queuedPrompts] : undefined }),
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    const t1 = await sm.prompt(sid, '第一轮问题')
    const t2 = await sm.prompt(sid, '还有个重要的任务，新人串讲，这个别忘了啊')

    // Finish turn 1 while turn 2 is queued -> turn 2 runs immediately.
    ctl.releaseFirstTurn()
    await waitUntil(() =>
      timeline.some(
        item => item.kind === 'event' && item.event.type === 'session.state' && item.event.state === 'idle',
      ),
    )

    const t1DoneIdx = timeline.findIndex(
      item => item.kind === 'event' && item.event.type === 'turn.done' && item.event.turnId === t1.turnId,
    )
    const t2UserIdx = timeline.findIndex(
      item => item.kind === 'event' && item.event.type === 'message.user' && item.event.text === '还有个重要的任务，新人串讲，这个别忘了啊',
    )
    const t2DoneIdx = timeline.findIndex(
      item => item.kind === 'event' && item.event.type === 'turn.done' && item.event.turnId === t2.turnId,
    )
    expect(t1DoneIdx).toBeGreaterThan(-1)
    expect(t2UserIdx).toBeGreaterThan(t1DoneIdx)
    expect(t2DoneIdx).toBeGreaterThan(t2UserIdx)

    // Between Turn 1's turn.done and Turn 2's message.user, Hub MUST NOT flash idle!
    const between = timeline.slice(t1DoneIdx, t2UserIdx)
    expect(
      between.some(
        item =>
          (item.kind === 'event' && item.event.type === 'session.state' && item.event.state === 'idle') ||
          (item.kind === 'meta' && item.state === 'idle'),
      ),
    ).toBe(false)

    // Before Turn 2's message.user, session.updated(running) is already published.
    const metaRunningBeforeT2User = timeline
      .slice(t1DoneIdx, t2UserIdx)
      .some(item => item.kind === 'meta' && item.state === 'running')
    expect(metaRunningBeforeT2User).toBe(true)

    // After Turn 2 finishes with empty queue, session cleanly transitions to idle.
    const afterT2Done = timeline.slice(t2DoneIdx)
    expect(
      afterT2Done.some(item => item.kind === 'event' && item.event.type === 'session.state' && item.event.state === 'idle'),
    ).toBe(true)
    expect(sm.getSessionMeta(sid)?.state).toBe('idle')
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toBeUndefined()
  })

  it('still transitions to idle when Turn 1 fails with a same-engine queued turn remaining', async () => {
    const tmp = mkTmpDir()
    const leworkHome = path.join(tmp, 'home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const events: AgentEvent[] = []
    const ctl = createTurnAdapter({ failFirstTurn: 'throw' })
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: ev => events.push(ev),
      onSessionUpdated: () => {},
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    await sm.prompt(sid, '会失败的第一轮')
    await sm.prompt(sid, '保留在队列里的消息')

    ctl.releaseFirstTurn()
    await waitUntil(() => events.some(e => e.type === 'session.state' && e.state === 'idle'))

    expect(sm.getSessionMeta(sid)?.state).toBe('idle')
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toEqual(['保留在队列里的消息'])
  })

  it.each(['event', 'max_turn_requests'] as const)(
    'keeps same-engine queued turn parked when Turn 1 ends incomplete (%s)',
    async mode => {
      const tmp = mkTmpDir()
      const leworkHome = path.join(tmp, 'home')
      const workspace = path.join(tmp, 'ws')
      fs.mkdirSync(leworkHome, { recursive: true })
      fs.mkdirSync(workspace, { recursive: true })
      process.env.LEWORK_HOME = leworkHome

      const events: AgentEvent[] = []
      const ctl = createTurnAdapter({ failFirstTurn: mode })
      const sm = new SessionManager([workspace], [ctl.adapter], {
        onEvent: ev => events.push(ev),
        onSessionUpdated: () => {},
      })

      const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
      const sid = session.id

      await sm.prompt(sid, '未正常结束的第一轮')
      await sm.prompt(sid, '应当继续排队的后续消息')

      ctl.releaseFirstTurn()
      await waitUntil(() => events.some(e => e.type === 'session.state' && e.state === 'idle'))
      await new Promise(r => setTimeout(r, 40))

      expect(sm.getSessionMeta(sid)?.state).toBe('idle')
      expect(sm.getSessionMeta(sid)?.queuedPrompts).toEqual(['应当继续排队的后续消息'])
      expect(events.some(e => e.type === 'message.assistant.delta' && e.text.includes('应当继续排队的后续消息'))).toBe(false)
    },
  )

  it('transitions cleanly to idle when cancelled with queued turns pending', async () => {
    const tmp = mkTmpDir()
    const leworkHome = path.join(tmp, 'home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const events: AgentEvent[] = []
    const ctl = createTurnAdapter()
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: ev => events.push(ev),
      onSessionUpdated: () => {},
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    await sm.prompt(sid, '运行中的任务')
    await sm.prompt(sid, '待执行任务')

    await sm.cancel(sid)

    expect(sm.getSessionMeta(sid)?.state).toBe('idle')
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toBeUndefined()
    expect(events.some(e => e.type === 'session.state' && e.state === 'idle')).toBe(true)
  })
})
