import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it } from 'vitest'
import { WebSocket } from 'ws'
import { PROTOCOL_VERSION } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession, EngineSessionInit } from '../src/engines/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { TopicAutoSyncCoordinator } from '../src/storage/topic-auto-sync.ts'
import {
  parseBriefProgressEntries,
  stripMarkdownFormatting,
  stripTrailingStatusAnnotations,
} from '../src/storage/topic-brief-sync.ts'
import { TopicStore } from '../src/storage/topic-store.ts'

class CaptureMockAdapter implements EngineAdapter {
  readonly id = 'mock-control'
  readonly displayName = 'Mock Control Engine'
  readonly kind = 'cli' as const
  readonly openedInits = new Map<string, EngineSessionInit>()

  async probe() {
    return { installed: true, ready: true, authStatus: 'authenticated' as const }
  }

  capabilities() {
    return {
      permissions: true,
      images: false,
      modelSwitch: true,
      modes: true,
      history: true,
      cancel: true,
      compact: true,
      fork: false,
    }
  }

  async openSession(init: EngineSessionInit): Promise<EngineSession> {
    this.openedInits.set(init.sessionId, init)
    return {
      sessionId: init.sessionId,
      cwd: init.cwd,
      async prompt(turnId) {
        init.emit({ type: 'turn.done', turnId, stopReason: 'end_turn' })
        init.emit({ type: 'session.state', state: 'idle' })
      },
      async cancel() {},
      async respondPermission() {},
      async close() {},
    }
  }
}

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

async function callMcpHttp(url: string, token: string, body: unknown) {
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      authorization: `Bearer ${token}`,
    },
    body: JSON.stringify(body),
  })
  return { status: res.status, json: (await res.json()) as any }
}

function parseToolJson(mcpResponseJson: any): any {
  const text = mcpResponseJson?.result?.content?.[0]?.text
  return typeof text === 'string' ? JSON.parse(text) : undefined
}

describe('Control Plane MCP structured Topic items, decisions, and links', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('reads and mutates structured items/decisions/links, auto-unlocks dependents, attaches caller evidence, and reconciles briefContent immediately', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-mcp-topics-')))
    const leworkHome = path.join(tmpDir, 'home')
    const ws = path.join(tmpDir, 'workspace')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(ws, { recursive: true })

    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const adapter = new CaptureMockAdapter()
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
    const rpc = await openRpc(addr.port, config.token)
    cleanups.push(() => rpc.close())

    const sessRes = await rpc.call('session.create', {
      engineId: adapter.id,
      cwd: ws,
      title: '验收回归会话',
    })
    const callerSessionId: string = sessRes.session.id
    const mcpCfg = adapter.openedInits.get(callerSessionId)?.controlMcp
    expect(mcpCfg).toBeTruthy()
    const mcpUrl = mcpCfg!.url
    const mcpToken = mcpCfg!.token

    const briefFile = path.join(ws, 'BRIEF.md')
    const createRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 1,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          title: '发布收口专题',
          goal: '完成全泳道验收并按序上线',
          primaryWorkspace: ws,
          briefPath: briefFile,
          briefContent: '# 发布收口专题\n\n- [ ] P1-1 消除慢查\n',
          upsertItems: [
            {
              title: '升级网关至全 4 泳道并验收',
              kind: 'verification',
              priority: 'p1',
              status: 'pending_verify',
              evidenceNote: '已部署 1/4 泳道待对齐',
            },
          ],
          upsertDecisions: [
            {
              title: '权限拆分终态口径',
              summary: '确认高危权限是否挂入默认角色',
              status: 'needs_confirmation',
            },
          ],
          addLinks: [{ label: '主方案文档', url: 'https://example.com/spec', kind: 'doc' }],
          bindSessionIds: [callerSessionId],
        },
      },
    })
    expect(createRes.json.result.isError).toBeUndefined()
    const created = parseToolJson(createRes.json)
    const topicId: string = created.topic.id
    const verifyItemId: string = created.upsertedItems[0].id
    const decisionId: string = created.upsertedDecisions[0].id
    expect(created.topic.openItemCount).toBe(2) // P1-1 from brief + verifyItem
    expect(created.topic.pendingVerifyCount).toBe(1)

    // Add a waiting item blocked by verifyItemId
    const addWaitingRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 2,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          topicId,
          upsertItems: [
            {
              title: '生产按序上线',
              kind: 'verification',
              priority: 'p1',
              status: 'waiting',
              blockedByIds: [verifyItemId],
            },
          ],
          addLinks: [{ label: 'Draft MR', url: 'https://example.com/mr/1', kind: 'mr' }],
        },
      },
    })
    expect(addWaitingRes.json.result.isError).toBeUndefined()
    const waitingItemId: string = parseToolJson(addWaitingRes.json).upsertedItems[0].id

    // lework_topics_list exposes summary counts
    const listRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 3,
      method: 'tools/call',
      params: { name: 'lework_topics_list', arguments: {} },
    })
    const listedTopic = parseToolJson(listRes.json).topics.find((t: any) => t.id === topicId)
    expect(listedTopic.openItemCount).toBe(3)
    expect(listedTopic.pendingVerifyCount).toBe(1)
    expect(listedTopic.waitingCount).toBe(1)
    expect(listedTopic.decisionCount).toBe(1)

    // Flip verifyItemId from pending_verify -> done by ID ONLY (no title repeated) AND update briefContent simultaneously
    const beforePushCount = rpc.notifications.filter(n => n.method === 'topics.updated').length
    const completeRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 4,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          topicId,
          briefContent: '# 发布收口专题\n\n- [x] P1-1 消除慢查（已闭环）\n',
          upsertItems: [
            {
              id: verifyItemId,
              status: 'done',
              evidenceNote: '全 4 泳道升级对齐并通过 48/48 断言回归',
            },
          ],
          upsertDecisions: [
            {
              id: decisionId,
              status: 'active',
              rationale: '评审已拍板采用最小权限角色',
            },
          ],
        },
      },
    })
    expect(completeRes.json.result.isError).toBeUndefined()
    const completed = parseToolJson(completeRes.json)
    expect(completed.unlockedItemIds).toEqual([waitingItemId])
    expect(completed.briefReconcileSummary).toContain('1 项已完成')
    expect(completed.topic.doneItemCount).toBe(2) // P1-1 reconciled from brief + verifyItemId explicitly done
    expect(completed.topic.openItemCount).toBe(1) // waitingItemId unlocked -> in_progress
    expect(completed.topic.pendingVerifyCount).toBe(0)
    expect(completed.topic.waitingCount).toBe(0)
    // Broadcast pushed immediately to WebSocket clients
    expect(rpc.notifications.filter(n => n.method === 'topics.updated').length).toBeGreaterThan(
      beforePushCount,
    )

    // lework_topic_read returns structured items, decisions, merged links, and caller evidence
    const readFullRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 5,
      method: 'tools/call',
      params: { name: 'lework_topic_read', arguments: { topicId } },
    })
    const fullDetail = parseToolJson(readFullRes.json)
    expect(fullDetail.links.map((l: any) => l.url)).toEqual([
      'https://example.com/spec',
      'https://example.com/mr/1',
    ])
    const verifiedItem = fullDetail.items.find((i: any) => i.id === verifyItemId)
    expect(verifiedItem.status).toBe('done')
    expect(verifiedItem.title).toBe('升级网关至全 4 泳道并验收')
    expect(verifiedItem.evidence).toHaveLength(2)
    expect(verifiedItem.evidence[1].sessionId).toBe(callerSessionId)
    expect(verifiedItem.evidence[1].note).toContain('48/48')
    expect(fullDetail.items.find((i: any) => i.id === waitingItemId).status).toBe('in_progress')
    expect(fullDetail.decisions.find((d: any) => d.id === decisionId).status).toBe('active')

    // includeDoneItems: false filters out completed items
    const readOpenRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 6,
      method: 'tools/call',
      params: { name: 'lework_topic_read', arguments: { topicId, includeDoneItems: false } },
    })
    const openDetail = parseToolJson(readOpenRes.json)
    expect(openDetail.items.map((i: any) => i.id)).toEqual([waitingItemId])

    // Deleting an item records a tombstone and invalid IDs fail cleanly
    const p11ItemId: string = fullDetail.items.find((i: any) => i.title.includes('P1-1')).id
    const deleteRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 7,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          topicId,
          deleteItemIds: [p11ItemId],
          deleteDecisionIds: [decisionId],
        },
      },
    })
    expect(deleteRes.json.result.isError).toBeUndefined()
    expect(parseToolJson(deleteRes.json).deletedItemIds).toEqual([p11ItemId])
    expect(parseToolJson(deleteRes.json).deletedDecisionIds).toEqual([decisionId])

    const unknownItemRes = await callMcpHttp(mcpUrl, mcpToken, {
      jsonrpc: '2.0',
      id: 8,
      method: 'tools/call',
      params: {
        name: 'lework_topic_write',
        arguments: {
          topicId,
          upsertItems: [{ id: 'item_nonexistent', status: 'done' }],
        },
      },
    })
    expect(unknownItemRes.json.result.isError).toBe(true)
  })
})

describe('BRIEF.md markdown formatting, Chinese status prefix, archive section, and LLM tail sync', () => {
  const cleanups: Array<() => void> = []

  afterEach(() => {
    while (cleanups.length > 0) cleanups.pop()?.()
  })

  it('never mangles bold titles into *...** and strips Chinese 【...】 status prefixes cleanly', () => {
    expect(stripMarkdownFormatting('**【已收尾】IAM 3 角色发布**')).toBe('【已收尾】IAM 3 角色发布')
    expect(
      stripMarkdownFormatting('**`P1-7` 补齐 `Access-Control-Allow-Origin: *`**'),
    ).toBe('P1-7 补齐 Access-Control-Allow-Origin: *')

    const v1 = stripTrailingStatusAnnotations(
      '**【待验收 · 12/29 20:22】双业务迁移完成后删除 OpenAPI `isPrivate` 过渡分支**',
    )
    const v2 = stripTrailingStatusAnnotations(
      '**【已闭环 · 12/30 14:30 全 4 预发环境升级生效】双业务迁移完成后删除 OpenAPI `isPrivate` 过渡分支**',
    )
    expect(v1).toBe('双业务迁移完成后删除 OpenAPI isPrivate 过渡分支')
    expect(v2).toBe(v1)

    // Non-status domain brackets are preserved without mangling bold markers
    expect(
      stripTrailingStatusAnnotations('**【二期演进调研 · 不影响本期】私有 CDN 签名与域名解耦**'),
    ).toBe('【二期演进调研 · 不影响本期】私有 CDN 签名与域名解耦')
    expect(
      stripTrailingStatusAnnotations('**⚠️ 【待确认 · 12/30 排期核查】对齐切线上窗口**'),
    ).toBe('对齐切线上窗口')
  })

  it('transitions pending_verify -> done across prefix edits, skips archive snapshots on auto-import, and ignores indented detail sub-bullets', () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-brief-prefix-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const ws = path.join(tmpDir, 'repo')
    fs.mkdirSync(ws, { recursive: true })
    const briefPath = path.join(ws, 'BRIEF.md')

    fs.writeFileSync(
      briefPath,
      [
        '# 发布专题',
        '## 待办清单',
        '- [ ] **【待验收】双业务迁移完成后删除 OpenAPI `isPrivate` 过渡分支**',
        '  - **修复落地**：已完成代码移除，等待全泳道验证。',
        '- [ ] **⚠️ 【待确认 · 12/30 排期核查】对齐切线上窗口与准入补齐**',
        '',
        '## 4. 已闭环项快照（避免后续会话重复排查）',
        '- [x] **阶段一权限拆分与回归（12/29）**：这里有一段非常长的历史归档说明，用于验证快照区不会重复导入为新任务卡片，同时如果已有同名未闭环卡片仍能匹配收口。',
      ].join('\n'),
      'utf8',
    )

    const entries = parseBriefProgressEntries(fs.readFileSync(briefPath, 'utf8'))
    // Indented detail sub-bullet must NOT be parsed as a standalone progress entry
    expect(entries.some(e => e.title.includes('修复落地'))).toBe(false)
    // Snapshot entry is flagged fromArchiveSection and gets a concise bold-lead title
    const snapshotEntry = entries.find(e => e.title.includes('阶段一权限拆分'))
    expect(snapshotEntry?.fromArchiveSection).toBe(true)
    expect(snapshotEntry?.title).toBe('阶段一权限拆分与回归（12/29）')

    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: '发布专题', primaryWorkspace: ws, briefPath }, [ws])

    // Only the 2 real checklist tasks are imported; historical snapshot [x] is NOT spam-imported
    expect(topic.items).toHaveLength(2)
    const cleanupItem = topic.items.find(i => i.title.includes('删除 OpenAPI isPrivate 过渡分支'))!
    const confirmItem = topic.items.find(i => i.title.includes('对齐切线上窗口'))!
    expect(cleanupItem.title).not.toMatch(/^\*/)
    expect(cleanupItem.status).toBe('pending_verify')
    expect(confirmItem.title).toBe('对齐切线上窗口与准入补齐')
    expect(confirmItem.status).toBe('needs_confirmation')

    // Now BRIEF.md changes prefix 【待验收】 -> 【已闭环 · 12/30 14:30 全 4 预发环境升级生效】 and ticks [x]
    fs.writeFileSync(
      briefPath,
      [
        '# 发布专题',
        '## 待办清单',
        '- [x] **【已闭环 · 12/30 14:30 全 4 预发环境升级生效】双业务迁移完成后删除 OpenAPI `isPrivate` 过渡分支**',
        '  - **实测证据**：全 4 泳道零残留回归通过。',
        '- [ ] **⚠️ 【待确认 · 12/30 排期核查】对齐切线上窗口与准入补齐**',
        '',
        '## 4. 已闭环项快照（避免后续会话重复排查）',
        '- [x] **阶段一权限拆分与回归（12/29）**：历史归档说明。',
      ].join('\n'),
      'utf8',
    )

    const syncRes = store.reconcileBrief(topic.id, [ws])
    expect(syncRes.completedCount).toBe(1)
    expect(syncRes.importedCount).toBe(0)
    const after = store.requireRecord(topic.id)
    expect(after.items).toHaveLength(2)
    expect(after.items.find(i => i.id === cleanupItem.id)?.status).toBe('done')
  })

  it('sends the tail conclusion of long multi-step assistant replies to LLM reconciliation', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-llm-tail-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: '升级验收', primaryWorkspace: tmpDir }, [tmpDir])
    const card = store.upsertItem(topic.id, {
      title: '升级 api-gateway 至全 4 预发环境生效',
      status: 'pending_verify',
    }).item

    let capturedUserPrompt = ''
    const mockFetch = (async (_url: string, init?: RequestInit) => {
      const body = JSON.parse(String(init?.body ?? '{}'))
      capturedUserPrompt = body.messages?.[1]?.content ?? ''
      return {
        ok: true,
        json: async () => ({
          choices: [
            {
              message: {
                content: JSON.stringify({
                  itemUpdates: [{ id: card.id, status: 'done', reason: '全 4 泳道正式升级并回归通过' }],
                }),
              },
            },
          ],
        }),
      }
    }) as unknown as typeof fetch

    const filler = '正在执行中间升级步骤并轮询工单状态……\n'.repeat(180) // > 3200 chars before the verdict
    const verdict = '**验收结论：✅ 通过**，全 4 个预发环境 `api-gateway@1.0.1.839` 升级对齐并完成 48/48 断言回归。'

    let changed = false
    const coordinator = new TopicAutoSyncCoordinator({
      topicStore: store,
      getAllowedRoots: () => [tmpDir],
      getSessionContext: () => ({
        meta: {
          id: 'sess_verify',
          engineId: 'agy',
          cwd: tmpDir,
          title: '验收确认下吧',
          state: 'idle',
          topicId: topic.id,
          createdAt: 1000,
          updatedAt: 2000,
          lastSeq: 10,
        },
        events: [
          { seq: 1, sessionId: 'sess_verify', ts: 1100, type: 'message.user', messageId: 'u1', text: '升级并验收' },
          {
            seq: 2,
            sessionId: 'sess_verify',
            ts: 1200,
            type: 'message.assistant.delta',
            messageId: 'a1',
            text: `${filler}\n${verdict}`,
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
      onTopicChanged: () => {
        changed = true
      },
      fetchFn: mockFetch,
    })
    cleanups.push(() => coordinator.stop())

    coordinator.onSessionTurnDone(topic.id, 'sess_verify')
    const deadline = Date.now() + 2500
    while (!changed && Date.now() < deadline) {
      await new Promise(r => setTimeout(r, 20))
    }

    expect(changed).toBe(true)
    expect(capturedUserPrompt).toContain('验收结论：✅ 通过')
    expect(capturedUserPrompt).toContain('api-gateway@1.0.1.839')
    expect(store.requireRecord(topic.id).items.find(i => i.id === card.id)?.status).toBe('done')
  })
})
