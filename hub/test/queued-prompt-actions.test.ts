import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { Methods, type AgentEvent, type SessionMeta } from '@lework/protocol'
import type { EngineAdapter, EngineSession, StagedPromptFile } from '../src/engines/types.ts'
import { SessionManager } from '../src/session-manager.ts'

const tmpDirs: string[] = []
const originalLeworkHome = process.env.LEWORK_HOME

function mkTmpDir(): string {
  const dir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-queued-actions-')))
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

interface RecordedPromptCall {
  turnId: string
  text: string
  model?: string
  fileNames: string[]
}

function createControllableAdapter(opts?: { failNextCancel?: () => boolean }) {
  const received: RecordedPromptCall[] = []
  let cancelCount = 0
  let currentModel = 'mock-default'
  let blockNext = false
  let releaseCurrent: (() => void) | null = null
  let activePromptSignal: { resolve: () => void } | null = null

  const adapter: EngineAdapter = {
    id: 'mock',
    displayName: 'Mock Controllable',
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
      if (init.modelId) currentModel = init.modelId
      return {
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId, text, _images, files?: StagedPromptFile[]) {
          received.push({
            turnId,
            text,
            model: currentModel,
            fileNames: (files ?? []).map(f => f.fileName),
          })
          init.emit({ type: 'session.state', state: 'running' })
          if (blockNext) {
            blockNext = false
            let released = false
            await new Promise<void>(resolve => {
              const done = () => {
                if (!released) {
                  released = true
                  resolve()
                }
              }
              releaseCurrent = done
              activePromptSignal = { resolve: done }
            })
            releaseCurrent = null
            activePromptSignal = null
            return
          }
          init.emit({ type: 'message.assistant.delta', messageId: `m_${turnId}`, text: `ack:${text}` })
          init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async cancel() {
          cancelCount++
          if (opts?.failNextCancel?.()) {
            throw new Error('simulated cancel transport failure')
          }
          activePromptSignal?.resolve()
          init.emit({ type: 'turn.done', turnId: 'cancelled', stopReason: 'cancelled' })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async respondPermission() {},
        async setModel(modelId) {
          currentModel = modelId
        },
        async close() {
          activePromptSignal?.resolve()
        },
      }
    },
  }

  return {
    adapter,
    received,
    getCancelCount: () => cancelCount,
    blockNextTurn: () => {
      blockNext = true
    },
    releaseBlockingTurn: () => {
      releaseCurrent?.()
    },
  }
}

async function waitUntil(predicate: () => boolean, timeoutMs = 3_000): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (predicate()) return
    await new Promise(r => setTimeout(r, 15))
  }
  throw new Error('Timed out waiting for condition')
}

describe('Queued prompt re-editing and immediate send (session.editQueued & session.sendQueuedNow)', () => {
  it('validates new protocol schemas cleanly', () => {
    expect(
      Methods['session.editQueued'].params.parse({
        sessionId: 'sess_1',
        index: 0,
        text: 'updated prompt',
        expectedText: 'old prompt',
      }),
    ).toEqual({
      sessionId: 'sess_1',
      index: 0,
      text: 'updated prompt',
      expectedText: 'old prompt',
    })
    expect(
      Methods['session.sendQueuedNow'].params.parse({
        sessionId: 'sess_1',
        index: 1,
        expectedText: 'urgent prompt',
      }),
    ).toEqual({
      sessionId: 'sess_1',
      index: 1,
      expectedText: 'urgent prompt',
    })
  })

  it('edits queued prompts in place, preserves attachments and order, and handles shifted indices via expectedText', async () => {
    const tmp = fs.realpathSync(mkTmpDir())
    const leworkHome = path.join(tmp, 'lework-home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const updates: SessionMeta[] = []
    const events: AgentEvent[] = []
    const ctl = createControllableAdapter()
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: ev => events.push(ev),
      onSessionUpdated: meta => updates.push(meta),
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    // Block Turn 1 and queue 2 follow-up messages (second includes a staged file + model override)
    ctl.blockNextTurn()
    await sm.prompt(sid, '主任务 1')
    await sm.prompt(sid, '排队 A')
    const q2 = await sm.prompt(sid, '排队 B（原稿）', {
      modelId: 'mock-pro',
      files: [
        {
          fileName: 'notes.txt',
          mimeType: 'text/plain',
          dataBase64: Buffer.from('hello attachment', 'utf8').toString('base64'),
        },
      ],
    })

    expect(sm.getSessionMeta(sid)?.queuedPrompts).toEqual(['排队 A', '排队 B（原稿）'])
    expect(sm.getSessionMeta(sid)?.queuedPromptsEditable).toBe(true)

    // Edit queued item 1 in place
    const edited = sm.editQueuedPrompt(sid, {
      index: 1,
      text: '  排队 B（修改后）  ',
      expectedText: '排队 B（原稿）',
    })
    expect(edited).toEqual({
      ok: true,
      updated: true,
      queuedPrompts: ['排队 A', '排队 B（修改后）'],
    })

    // Reject blank text
    expect(() => sm.editQueuedPrompt(sid, { index: 0, text: '   ' })).toThrow(/不能为空/)

    // Simulate queue shift: cancel item 0 so '排队 B（修改后）' shifts from index 1 -> index 0
    sm.cancelQueuedPrompt(sid, { index: 0 })
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toEqual(['排队 B（修改后）'])

    // Client still holding stale index=1 with expectedText='排队 B（修改后）' resolves to shifted index 0!
    const shiftedEdit = sm.editQueuedPrompt(sid, {
      index: 1,
      text: '排队 B（二次精修）',
      expectedText: '排队 B（修改后）',
    })
    expect(shiftedEdit).toEqual({
      ok: true,
      updated: true,
      queuedPrompts: ['排队 B（二次精修）'],
    })

    // Missing expectedText never clobbers another item
    const missingEdit = sm.editQueuedPrompt(sid, {
      index: 0,
      text: '不应覆盖',
      expectedText: '已消失的旧消息',
    })
    expect(missingEdit.ok).toBe(false)
    expect(missingEdit.updated).toBe(false)
    expect(missingEdit.queuedPrompts).toEqual(['排队 B（二次精修）'])
    expect(missingEdit.notice).toContain('已开始执行或已被移除')

    // Release blocking turn -> edited prompt runs with preserved file attachment & model override
    ctl.releaseBlockingTurn()
    await waitUntil(() => events.some(e => e.type === 'turn.done' && e.turnId === q2.turnId))

    expect(ctl.received).toHaveLength(2)
    expect(ctl.received[1]).toMatchObject({
      turnId: q2.turnId,
      text: '排队 B（二次精修）',
      model: 'mock-pro',
      fileNames: ['notes.txt'],
    })
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toBeUndefined()
    expect(sm.getSessionMeta(sid)?.queuedPromptsEditable).toBeUndefined()
    expect(updates.length).toBeGreaterThan(0)
  })

  it('sendQueuedPromptNow interrupts current turn, runs target immediately with attachments, and preserves sibling queued turns', async () => {
    const tmp = fs.realpathSync(mkTmpDir())
    const leworkHome = path.join(tmp, 'lework-home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const events: AgentEvent[] = []
    const ctl = createControllableAdapter()
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: ev => events.push(ev),
      onSessionUpdated: () => {},
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    // Block Turn 1 and queue 3 prompts: A, B (urgent), C
    ctl.blockNextTurn()
    await sm.prompt(sid, '长时间任务')
    const qA = await sm.prompt(sid, '队列 A')
    const qB = await sm.prompt(sid, '插队 B', {
      modelId: 'mock-fast',
      files: [
        {
          fileName: 'urgent.md',
          mimeType: 'text/markdown',
          dataBase64: Buffer.from('# urgent', 'utf8').toString('base64'),
        },
      ],
    })
    const qC = await sm.prompt(sid, '队列 C')

    // Trigger immediate send on index=1 ('插队 B')
    const res = await sm.sendQueuedPromptNow(sid, {
      index: 1,
      expectedText: '插队 B',
    })
    expect(res).toEqual({
      ok: true,
      dispatched: true,
      turnId: qB.turnId,
      queuedPrompts: ['队列 A', '队列 C'],
    })
    expect(ctl.getCancelCount()).toBe(1)

    // Wait for B -> then preserved A -> then preserved C to finish in exact order!
    await waitUntil(() => events.some(e => e.type === 'turn.done' && e.turnId === qC.turnId))

    expect(ctl.received.map(r => r.text)).toEqual(['长时间任务', '插队 B', '队列 A', '队列 C'])
    expect(ctl.received[1]).toMatchObject({
      turnId: qB.turnId,
      model: 'mock-fast',
      fileNames: ['urgent.md'],
    })
    expect(ctl.received[2]?.turnId).toBe(qA.turnId)
    expect(ctl.received[3]?.turnId).toBe(qC.turnId)
    expect(sm.getSessionMeta(sid)?.state).toBe('idle')
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toBeUndefined()
  })

  it('restores target back into queue if interrupting the active turn fails', async () => {
    const tmp = fs.realpathSync(mkTmpDir())
    const leworkHome = path.join(tmp, 'lework-home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    let shouldFailCancel = true
    const ctl = createControllableAdapter({ failNextCancel: () => shouldFailCancel })
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: () => {},
      onSessionUpdated: () => {},
    })

    const session = await sm.createSession({ engineId: 'mock', cwd: workspace })
    const sid = session.id

    ctl.blockNextTurn()
    await sm.prompt(sid, '主任务')
    await sm.prompt(sid, '排队 1')
    await sm.prompt(sid, '排队 2')

    await expect(
      sm.sendQueuedPromptNow(sid, { index: 1, expectedText: '排队 2' }),
    ).rejects.toThrow(/simulated cancel transport failure/)

    // Queue order is fully restored with zero message loss!
    expect(sm.getSessionMeta(sid)?.queuedPrompts).toEqual(['排队 1', '排队 2'])

    shouldFailCancel = false
    ctl.releaseBlockingTurn()
    await waitUntil(() => sm.getSessionMeta(sid)?.state === 'idle')
    expect(ctl.received.map(r => r.text)).toEqual(['主任务', '排队 1', '排队 2'])
  })

  it('returns clear non-destructive notices for passive host terminal sessions', async () => {
    const tmp = fs.realpathSync(mkTmpDir())
    const leworkHome = path.join(tmp, 'lework-home')
    const workspace = path.join(tmp, 'ws')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(workspace, { recursive: true })
    process.env.LEWORK_HOME = leworkHome

    const ctl = createControllableAdapter()
    const sm = new SessionManager([workspace], [ctl.adapter], {
      onEvent: () => {},
      onSessionUpdated: () => {},
    })

    // Seed a passive host session into hostInspector's index
    const fakeHostId = 'host:claude:passive-term-1'
    const inspector = (sm as unknown as { hostInspector: { hostIndex: Map<string, unknown> } }).hostInspector
    inspector.hostIndex.set(fakeHostId, {
      nativeId: 'passive-term-1',
      filePath: path.join(tmp, 'passive.jsonl'),
      meta: {
        id: fakeHostId,
        engineId: 'claude',
        cwd: workspace,
        title: '终端原生会话',
        state: 'running',
        createdAt: Date.now(),
        updatedAt: Date.now(),
        lastSeq: 1,
        source: 'host',
        queuedPrompts: ['终端待执行消息'],
        queuedPromptsEditable: false,
      },
    })

    const editRes = sm.editQueuedPrompt(fakeHostId, { index: 0, text: '修改后' })
    expect(editRes.ok).toBe(false)
    expect(editRes.updated).toBe(false)
    expect(editRes.queuedPrompts).toEqual(['终端待执行消息'])
    expect(editRes.notice).toContain('暂不支持直接编辑')

    const sendRes = await sm.sendQueuedPromptNow(fakeHostId, { index: 0 })
    expect(sendRes.ok).toBe(false)
    expect(sendRes.dispatched).toBe(false)
    expect(sendRes.queuedPrompts).toEqual(['终端待执行消息'])
    expect(sendRes.notice).toContain('暂不支持直接插队发送')
  })
})
