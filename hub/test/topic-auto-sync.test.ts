import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import {
  analyzeCompletedTurnForTopic,
  parseLlmReconcileResponse,
  TopicAutoSyncCoordinator,
} from '../src/storage/topic-auto-sync.ts'
import { parseBriefProgressEntries } from '../src/storage/topic-brief-sync.ts'
import { TopicStore } from '../src/storage/topic-store.ts'

async function openRpc(port: number, token: string) {
  const ws = new WebSocket(`wss://127.0.0.1:${port}/v1/ws`, { rejectUnauthorized: false })
  await new Promise<void>((resolve, reject) => {
    ws.once('open', () => resolve())
    ws.once('error', reject)
  })
  let nextId = 1
  const pending = new Map<string, { resolve: (v: any) => void; reject: (e: any) => void }>()
  const notifications: Array<{ method: string; params: any }> = []
  ws.on('message', raw => {
    const msg = JSON.parse(String(raw)) as {
      id?: string
      method?: string
      params?: any
      result?: unknown
      error?: { code: number; message: string }
    }
    if (!msg.id && msg.method) {
      notifications.push({ method: msg.method, params: msg.params })
      return
    }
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
  await call('hub.hello', {
    protocolVersion: PROTOCOL_VERSION,
    token,
    client: { name: 'test-client', version: '1.0.0', platform: 'macos' },
  })
  return {
    notifications,
    call,
    close: () =>
      new Promise<void>(resolve => {
        if (ws.readyState === WebSocket.CLOSED) return resolve()
        ws.once('close', () => resolve())
        ws.close()
      }),
  }
}

async function waitFor(predicate: () => boolean, timeoutMs = 2500): Promise<void> {
  const deadline = Date.now() + timeoutMs
  while (Date.now() < deadline) {
    if (predicate()) return
    await new Promise(r => setTimeout(r, 25))
  }
  throw new Error(`Timed out after ${timeoutMs}ms waiting for condition`)
}

describe('BRIEF.md parser & conflict-safe reconciliation', () => {
  const cleanups: Array<() => void> = []

  afterEach(() => {
    while (cleanups.length > 0) cleanups.pop()?.()
  })

  it('parses GFM checkboxes, status tables, and ignores fenced code blocks', () => {
    const md = [
      '# 发布收口简报',
      '',
      '## 上线前风险',
      '- [x] **P0-2** 换公桶与同 Channel 新版私有发布并发竞态（19:46 已闭环）',
      '- [x] P1-2 应急下线豁免封网 + 软删渠道 404',
      '- [ ] P1-1 去主库 OR 慢查',
      '- [~] P1-3 拦截已 ALL_OFFLINED 重发（待验收）',
      '',
      '```markdown',
      '- [x] P1-1 不应误解析代码块内的复选框',
      '```',
      '',
      '## 业务迁移进度',
      '| 编号 | 事项 | 状态 |',
      '| --- | --- | --- |',
      '| #7426340567 | AI 创作迁移至 /v1/cdn-release/private | ✅ 已闭环 |',
      '| #7426477008 | AI 分身迁移至 /v1/cdn-release/private | 进行中 |',
    ].join('\n')

    const entries = parseBriefProgressEntries(md)
    const p02 = entries.find(e => e.codes.includes('P0-2'))
    const p12 = entries.find(e => e.codes.includes('P1-2'))
    const p11 = entries.find(e => e.codes.includes('P1-1'))
    const p13 = entries.find(e => e.codes.includes('P1-3'))
    const migA = entries.find(e => e.codes.includes('#7426340567'))
    const migB = entries.find(e => e.codes.includes('#7426477008'))

    expect(p02?.status).toBe('done')
    expect(p12?.status).toBe('done')
    expect(p11?.status).toBe('in_progress')
    expect(p13?.status).toBe('pending_verify')
    expect(migA?.status).toBe('done')
    expect(migB?.status).toBe('in_progress')
  })

  it.each(['`', '~'])('ignores nested examples within a longer %s fence', marker => {
    const fence = marker.repeat(4)
    const brief = [
      fence + 'markdown',
      marker.repeat(3),
      '- [x] Example inside a shorter fence',
      fence + 'text',
      '- [x] Example after a fence with trailing text',
      fence + marker + '  ',
      '- [ ] Track the real release',
    ].join('\n')

    expect(parseBriefProgressEntries(brief).map(entry => entry.title)).toEqual(['Track the real release'])
  })

  it('reconciles BRIEF.md updates, auto-unlocks dependents, respects UI done edits, and honors deletion tombstones', () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-brief-sync-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const ws = path.join(tmpDir, 'repo')
    fs.mkdirSync(ws, { recursive: true })
    const briefPath = path.join(ws, 'BRIEF.md')

    fs.writeFileSync(
      briefPath,
      [
        '# 私有预览专题',
        '- [ ] P0-2 换公桶并发竞态',
        '- [ ] P1-2 应急下线豁免封网',
        '- [ ] P1-1 去主库 OR 慢查',
      ].join('\n'),
      'utf8',
    )

    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: '私有预览', primaryWorkspace: ws, briefPath }, [ws])

    // Initial bind automatically imports the 3 GFM checkbox tasks
    expect(topic.items).toHaveLength(3)
    const p02 = topic.items.find(i => i.title.includes('P0-2'))!
    const p12 = topic.items.find(i => i.title.includes('P1-2'))!
    const p11 = topic.items.find(i => i.title.includes('P1-1'))!

    // Add a waiting cleanup item blocked by P0-2 and P1-2, plus manually mark P1-1 done in UI
    const cleanup = store.upsertItem(topic.id, {
      title: '清理旧过渡字段',
      kind: 'cleanup',
      status: 'waiting',
      blockedByIds: [p02.id, p12.id],
    })
    store.upsertItem(topic.id, { id: p11.id, title: p11.title, status: 'done' })

    // Add a new brief checkbox item, then delete it in UI -> tombstone must prevent resurrection
    fs.writeFileSync(
      briefPath,
      [
        '# 私有预览专题',
        '- [x] P0-2 换公桶并发竞态（19:46 已闭环）',
        '- [x] P1-2 应急下线豁免封网（19:46 已闭环）',
        '- [ ] P1-1 去主库 OR 慢查',
        '- [ ] P2-9 临时检查项',
      ].join('\n'),
      'utf8',
    )

    const res1 = store.reconcileBrief(topic.id, [ws])
    expect(res1.changed).toBe(true)
    expect(res1.completedCount).toBe(2)
    expect(res1.importedCount).toBe(1)
    expect(res1.unlockedItemIds).toEqual([cleanup.item.id])

    const after1 = store.requireRecord(topic.id)
    expect(after1.items.find(i => i.id === p02.id)?.status).toBe('done')
    expect(after1.items.find(i => i.id === p12.id)?.status).toBe('done')
    // UI-marked done P1-1 MUST NOT be reverted because BRIEF.md kept P1-1 as [ ] (not [x] -> [ ])
    expect(after1.items.find(i => i.id === p11.id)?.status).toBe('done')
    // Dependent cleanup item auto-unlocked!
    expect(after1.items.find(i => i.id === cleanup.item.id)?.status).toBe('in_progress')

    const tempItem = after1.items.find(i => i.title.includes('P2-9'))!
    store.deleteItem(topic.id, tempItem.id)

    // Now edit BRIEF.md: explicitly reopen P0-2 ([x] -> [ ]), while P2-9 is still present in BRIEF.md
    fs.writeFileSync(
      briefPath,
      [
        '# 私有预览专题',
        '- [ ] P0-2 换公桶并发竞态（复测发现回归）',
        '- [x] P1-2 应急下线豁免封网',
        '- [ ] P1-1 去主库 OR 慢查',
        '- [ ] P2-9 临时检查项',
      ].join('\n'),
      'utf8',
    )
    const res2 = store.reconcileBrief(topic.id, [ws])
    expect(res2.reopenedCount).toBe(1)
    const after2 = store.requireRecord(topic.id)
    expect(after2.items.find(i => i.id === p02.id)?.status).toBe('in_progress')
    // Deleted P2-9 MUST stay deleted (tombstone honored)
    expect(after2.items.some(i => i.title.includes('P2-9'))).toBe(false)
    // Summary reflects live counts accurately
    const summary = store.toSummary(after2, [])
    expect(summary.doneItemCount).toBe(2) // P1-2 + P1-1
    expect(summary.openItemCount).toBe(2) // P0-2 + cleanup
  })
})

describe('Deterministic & LLM post-turn automatic progress sync', () => {
  const cleanups: Array<() => void> = []

  afterEach(() => {
    while (cleanups.length > 0) cleanups.pop()?.()
  })

  it('advances completed items accurately while resisting negated/remaining mentions', () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-turn-sync-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: '上线收口', primaryWorkspace: tmpDir }, [tmpDir])

    const iP02 = store.upsertItem(topic.id, { title: 'P0-2：换公桶并发竞态', priority: 'p0', status: 'in_progress' }).item
    const iP12 = store.upsertItem(topic.id, { title: 'P1-2：应急下线豁免封网', priority: 'p1', status: 'in_progress' }).item
    const iP11 = store.upsertItem(topic.id, { title: 'P1-1：去主库 OR 慢查', priority: 'p1', status: 'in_progress' }).item
    const iP13 = store.upsertItem(topic.id, { title: 'P1-3：拦截已 ALL_OFFLINED 重发', priority: 'p1', status: 'in_progress' }).item
    const iMigA = store.upsertItem(topic.id, { title: 'AI 创作 (#7426340567) 迁移至 /v1/cdn-release/private', status: 'in_progress' }).item
    const iMigB = store.upsertItem(topic.id, { title: 'AI 分身 (#7426477008) 迁移至 /v1/cdn-release/private', status: 'in_progress' }).item

    const analysis = analyzeCompletedTurnForTopic(
      store.requireRecord(topic.id),
      {
        id: 'sess_1',
        engineId: 'codex',
        cwd: tmpDir,
        title: '收口编码',
        state: 'idle',
        topicId: topic.id,
        createdAt: 1000,
        updatedAt: 2000,
        lastSeq: 5,
      },
      [
        { seq: 1, sessionId: 'sess_1', ts: 1100, type: 'message.user', messageId: 'u1', text: '把 P0-2、P1-2 和两个业务迁移收口下' },
        {
          seq: 2,
          sessionId: 'sess_1',
          ts: 1500,
          type: 'message.assistant.delta',
          messageId: 'a1',
          text: [
            'P0-2 和 P1-2 已闭环，但 P1-1 尚未修复。',
            '````markdown',
            '```',
            '- [x] P1-1 去主库 OR 慢查已完成',
            '````',
            '后续如果继续收口 BRIEF.md 里剩余的上线前高危 P1（如 P1-1 去主库 OR 慢查、P1-3 拦截已 ALL_OFFLINED 重发），随时叫我处理。',
            '',
            '本次已完成以下事项：',
            '1. AI 创作 (#7426340567) 迁移至 /v1/cdn-release/private',
            '2. AI 分身 (#7426477008) 迁移至 /v1/cdn-release/private',
          ].join('\n'),
        },
      ],
    )

    const updatedIds = new Map(analysis.itemUpdates.map(u => [u.id, u.status]))
    expect(updatedIds.get(iP02.id)).toBe('done')
    expect(updatedIds.get(iP12.id)).toBe('done')
    expect(updatedIds.get(iMigA.id)).toBe('done')
    expect(updatedIds.get(iMigB.id)).toBe('done')
    // Must NOT touch negated / remaining items!
    expect(updatedIds.has(iP11.id)).toBe(false)
    expect(updatedIds.has(iP13.id)).toBe(false)
  })

  it('supports Tier-2 HTTP LLM semantic reconciliation with optimistic concurrency protection', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-llm-sync-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: '迁移专题', primaryWorkspace: tmpDir }, [tmpDir])
    const itemA = store.upsertItem(topic.id, { title: '切换新私有发布接口', status: 'in_progress' }).item
    const itemB = store.upsertItem(topic.id, { title: '灰度验证告警指标', status: 'in_progress' }).item

    const changedTopics: string[] = []
    const requests: string[] = []
    const mockFetch: typeof fetch = async (_url, init) => {
      requests.push(String(init?.body))
      return Response.json({
        choices: [
          {
            message: {
              content: JSON.stringify({
                itemUpdates: [
                  { id: itemA.id, status: 'done', reason: '已完成新接口切换并部署' },
                  { id: itemB.id, status: 'pending_verify', reason: '已上线待灰度观察' },
                  { id: 'nonexistent_id', status: 'done', reason: 'should be ignored' },
                ],
              }),
            },
          },
        ],
      })
    }

    const coordinator = new TopicAutoSyncCoordinator({
      topicStore: store,
      getAllowedRoots: () => [tmpDir],
      getSessionContext: () => ({
        meta: {
          id: 'sess_llm',
          engineId: 'agy',
          cwd: tmpDir,
          title: '发布联调',
          state: 'idle',
          topicId: topic.id,
          createdAt: 1000,
          updatedAt: 2000,
          lastSeq: 3,
        },
        events: [
          { seq: 1, sessionId: 'sess_llm', ts: 1100, type: 'message.user', messageId: 'u1', text: '汇报一下当前进展' },
          {
            seq: 2,
            sessionId: 'sess_llm',
            ts: 1200,
            type: 'message.assistant.delta',
            messageId: 'a1',
            text: '刚刚把业务方流量全部切到了新版私有接口并发布成功，灰度告警面板已经挂好，接下来只需要在观察窗口里盯一下指标确认即可。\n```markdown\n- [x] EXAMPLE_ONLY\n```',
          },
        ],
      }),
      resolveHttpModelCandidate: () => ({
        providerId: 'mock',
        providerName: 'Mock',
        baseUrl: 'http://127.0.0.1:9999/v1',
        wireApis: ['openai-chat'],
        modelId: 'fast-model',
      }),
      onTopicChanged: tid => changedTopics.push(tid),
      fetchFn: mockFetch,
    })
    cleanups.push(() => coordinator.stop())

    // Validate strict JSON parser directly too
    const directParsed = parseLlmReconcileResponse(
      '```json\n{"itemUpdates":[{"id":"' + itemA.id + '","status":"done","reason":"ok"}]}\n```',
      [itemA, itemB],
    )
    expect(directParsed).toHaveLength(1)

    coordinator.onSessionTurnDone(topic.id, 'sess_llm')
    await waitFor(() => changedTopics.includes(topic.id))
    expect(requests).toHaveLength(1)
    expect(requests[0]).toContain('业务方流量')
    expect(requests[0]).not.toContain('EXAMPLE_ONLY')

    const refreshed = store.requireRecord(topic.id)
    expect(refreshed.items.find(i => i.id === itemA.id)?.status).toBe('done')
    expect(refreshed.items.find(i => i.id === itemB.id)?.status).toBe('pending_verify')
    expect(refreshed.lastAutoSyncSummary).toContain('自动同步')
  })
})

describe('HubServer real-time auto-sync E2E (BRIEF.md watcher + turn.done push)', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('pushes topics.updated automatically on BRIEF.md edits and turn.done without manual clicks', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-autosync-e2e-')))
    const leworkHome = path.join(tmpDir, 'home')
    const ws = path.join(tmpDir, 'proj')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(ws, { recursive: true })
    const briefPath = path.join(ws, 'BRIEF.md')
    fs.writeFileSync(
      briefPath,
      [
        '# 线上发布收口',
        '- [ ] P0-2 换公桶并发竞态',
        '- [ ] P1-2 应急下线豁免封网',
        '- [ ] P1-1 去主库 OR 慢查',
      ].join('\n'),
      'utf8',
    )

    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const adapter: EngineAdapter = {
      id: 'codex',
      displayName: 'Codex',
      kind: 'cli',
      probe: async () => ({ installed: true, ready: true, authStatus: 'authenticated' }),
      capabilities: () => ({
        permissions: true,
        images: false,
        modelSwitch: true,
        modes: true,
        history: true,
        cancel: true,
        compact: true,
        fork: false,
      }),
      async openSession(init): Promise<EngineSession> {
        return {
          sessionId: init.sessionId,
          cwd: init.cwd,
          async prompt(turnId) {
            init.emit({
              type: 'message.assistant.delta',
              messageId: `a_${turnId}`,
              text: '已修复 P1-2 并通过单测，P1-1 尚未开始。',
            })
            init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
            init.emit({ type: 'session.state', state: 'idle' })
          },
          async cancel() {},
          async respondPermission() {},
          async close() {},
        }
      },
    }

    const config = loadOrCreateConfig()
    config.port = 0
    config.projects = [ws]
    const server = new HubServer({
      config,
      adapters: [adapter],
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'auto'),
      topicDataDir: path.join(tmpDir, 'topics'),
    })
    await server.start()
    cleanups.push(() => server.stop())

    const addr = (server as any).httpServer.address() as { port: number }
    const client = await openRpc(addr.port, config.token)
    cleanups.push(() => client.close())

    const created = await client.call('topic.create', {
      title: '线上发布收口',
      primaryWorkspace: ws,
      briefPath,
    })
    const topicId: string = created.topic.id
    expect(created.topic.openItemCount).toBe(3)
    expect(created.topic.doneItemCount).toBe(0)

    // 1. External edit to BRIEF.md marks P0-2 as [x] -> watcher pushes topics.updated automatically!
    const beforeCount = client.notifications.filter(n => n.method === 'topics.updated').length
    fs.writeFileSync(
      briefPath,
      [
        '# 线上发布收口',
        '- [x] P0-2 换公桶并发竞态（19:46 已闭环）',
        '- [ ] P1-2 应急下线豁免封网',
        '- [ ] P1-1 去主库 OR 慢查',
      ].join('\n'),
      'utf8',
    )

    await waitFor(() => {
      const updates = client.notifications.filter(n => n.method === 'topics.updated')
      if (updates.length <= beforeCount) return false
      const latest = updates.at(-1)?.params?.topics?.find((t: any) => t.id === topicId)
      return latest?.doneItemCount === 1 && latest?.openItemCount === 2
    })

    // 2. Composing context for a new session immediately sees P0-2 as done (not in open items!)
    const preview = await client.call('topic.composeContext', { topicId, intent: 'coding' })
    expect(preview.promptPrefix).not.toContain('[P0/进行中] **P0-2')
    expect(preview.promptPrefix).toContain('P1-2')

    // 3. Running a turn in a bound session marks P1-2 done on turn.done automatically -> pushes topics.updated!
    const sess = await client.call('session.create', {
      engineId: 'codex',
      cwd: ws,
      topicId,
      topicIntent: 'coding',
    })
    await client.call('session.prompt', { sessionId: sess.session.id, text: '修一下 P1-2' })

    await waitFor(() => {
      const updates = client.notifications.filter(n => n.method === 'topics.updated')
      const latest = updates.at(-1)?.params?.topics?.find((t: any) => t.id === topicId)
      return latest?.doneItemCount === 2 && latest?.openItemCount === 1
    })

    const finalDetail = await client.call('topic.get', { topicId })
    expect(finalDetail.topic.doneItemCount).toBe(2)
    expect(finalDetail.topic.openItemCount).toBe(1)
    expect(finalDetail.topic.items.find((i: any) => i.title.includes('P1-1'))?.status).toBe('in_progress')
    expect(finalDetail.topic.items.find((i: any) => i.title.includes('P1-2'))?.status).toBe('done')
  })
})
