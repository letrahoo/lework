import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, describe, expect, it, vi } from 'vitest'
import { WebSocket } from 'ws'
import { ErrorCode, PROTOCOL_VERSION, WORK_TOPICS_CAPABILITY } from '@lework/protocol'
import { loadOrCreateConfig } from '../src/config.ts'
import type { EngineAdapter, EngineSession } from '../src/engines/types.ts'
import { HubServer } from '../src/server.ts'
import { HostTaskInspector } from '../src/storage/host-history.ts'
import { composeTopicContext, extractTopicUpdatesFromSession } from '../src/storage/topic-context.ts'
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
  const hello = await call('hub.hello', {
    protocolVersion: PROTOCOL_VERSION,
    token,
    client: { name: 'test-client', version: '1.0.0', platform: 'macos' },
  })
  return {
    hello,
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

function makeRecordingAdapter(id: string, displayName: string, receivedPrompts: string[],
  onTurn?: (text: string) => Promise<'end_turn' | 'cancelled'>,
): EngineAdapter {
  let seq = 0
  return {
    id,
    displayName,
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
      init.onNativeSessionLinked?.(`${id}_nat_${++seq}`)
      return {
        sessionId: init.sessionId,
        cwd: init.cwd,
        async prompt(turnId, text) {
          receivedPrompts.push(text)
          const stopReason = onTurn ? await onTurn(text) : 'end_turn'
          init.emit({
            type: 'plan.updated',
            entries: [
              { content: '核对归属校验并补齐单测', status: 'in_progress' },
              { content: '确认线上发布顺序', status: 'pending' },
            ],
          })
          init.emit({
            type: 'message.assistant.delta',
            messageId: `a_${turnId}`,
            text: [
              '结论：采用入口分开、资源共用方案。',
              '- P0-1：建单未校验 packageId 归属 channelId，存在跨账号越权风险。',
              '- 待跟进：两个业务迁移完成后删除旧 isPrivate 过渡字段。',
              '参考文档：https://example.com/specs/private-preview',
            ].join('\n'),
          })
          init.emit({ type: 'turn.done', turnId, stopReason })
          init.emit({ type: 'session.state', state: 'idle' })
        },
        async cancel() {},
        async respondPermission() {},
        async close() {},
      }
    },
  }
}

describe('TopicStore & topic-context unit behavior', () => {
  const cleanups: Array<() => void> = []

  afterEach(() => {
    while (cleanups.length > 0) cleanups.pop()?.()
  })

  it('persists topics, auto-unlocks waiting dependency items, discovers briefs, and blocks sensitive briefPath', () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topics-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))

    const workspace = path.join(tmpDir, 'proj')
    const taskDir = path.join(workspace, 'workspaces', 'feat-a')
    const leworkTopicsDir = path.join(workspace, '.lework', 'topics')
    fs.mkdirSync(taskDir, { recursive: true })
    fs.mkdirSync(leworkTopicsDir, { recursive: true })
    const briefPath = path.join(taskDir, 'BRIEF.md')
    fs.writeFileSync(briefPath, '# 专题：私有预览\n\n- 目标：双桶隔离\n', 'utf8')
    fs.writeFileSync(path.join(taskDir, 'TASK.md'), '# Task fallback\n', 'utf8')
    fs.writeFileSync(path.join(leworkTopicsDir, 'cost.md'), '# 成本治理\n', 'utf8')
    fs.writeFileSync(path.join(workspace, '.env'), 'SECRET=1\n', 'utf8')

    const storeFile = path.join(tmpDir, 'topics.json')
    const store = new TopicStore(storeFile)

    // Security: sensitive file and non-markdown files cannot be bound as briefPath
    expect(() =>
      store.create(
        { title: 'bad', primaryWorkspace: workspace, briefPath: path.join(workspace, '.env') },
        [workspace],
      ),
    ).toThrow()

    const topic = store.create(
      {
        title: 'AI UGC 私有预览',
        goal: '双桶隔离与审核换桶',
        primaryWorkspace: workspace,
        linkedWorkspaces: [taskDir],
        briefPath,
        pinned: true,
      },
      [workspace],
    )

    // Dependency chain: cleanup waits on migA + migB
    const migA = store.upsertItem(topic.id, { title: '业务 A 迁移', status: 'in_progress', priority: 'p1' })
    const migB = store.upsertItem(topic.id, { title: '业务 B 迁移', status: 'in_progress', priority: 'p1' })
    const cleanup = store.upsertItem(topic.id, {
      title: '删除旧 isPrivate 字段',
      kind: 'cleanup',
      status: 'waiting',
      waitingFor: '等待业务 A/B 切换完成',
      blockedByIds: [migA.item.id, migB.item.id],
    })
    expect(cleanup.unlockedItemIds).toEqual([])

    // Completing only migA does NOT unlock cleanup yet
    const doneA = store.upsertItem(topic.id, { id: migA.item.id, title: migA.item.title, status: 'done' })
    expect(doneA.unlockedItemIds).toEqual([])
    expect(store.requireRecord(topic.id).items.find(i => i.id === cleanup.item.id)?.status).toBe('waiting')

    // Completing migB automatically unlocks cleanup into `in_progress`!
    const doneB = store.upsertItem(topic.id, { id: migB.item.id, title: migB.item.title, status: 'done' })
    expect(doneB.unlockedItemIds).toEqual([cleanup.item.id])
    expect(store.requireRecord(topic.id).items.find(i => i.id === cleanup.item.id)?.status).toBe('in_progress')

    // Reload from disk verifies durability
    const reloaded = new TopicStore(storeFile)
    const reloadedRec = reloaded.requireRecord(topic.id)
    expect(reloadedRec.title).toBe('AI UGC 私有预览')
    expect(reloadedRec.linkedWorkspaces).toEqual([taskDir])

    // Auto-discovery finds BRIEF.md (skipping sibling TASK.md when BRIEF.md exists) and .lework/topics/cost.md
    const discovered = reloaded.discoverBriefs([workspace], [workspace])
    expect(discovered.some(b => b.path === briefPath && b.existingTopicId === topic.id)).toBe(true)
    expect(discovered.some(b => b.kind === 'topic' && b.title === '成本治理')).toBe(true)
    expect(discovered.some(b => path.basename(b.path) === 'TASK.md')).toBe(false)

    // Intent-scoped context composition includes decisions, items, and brief excerpt
    reloaded.upsertDecision(topic.id, {
      title: '入口分开资源共用',
      summary: '新增独立私有发布接口',
      status: 'active',
    })
    const preview = composeTopicContext(reloaded.requireRecord(topic.id), {
      intent: 'coding',
      includeBrief: true,
      allowedRoots: [workspace],
    })
    expect(preview.promptPrefix).toContain('<topic_context')
    expect(preview.promptPrefix).toContain('入口分开资源共用')
    expect(preview.promptPrefix).toContain('删除旧 isPrivate 字段')
    expect(preview.promptPrefix).toContain('双桶隔离')
    expect(preview.decisionCount).toBe(1)
    expect(preview.itemCount).toBe(1)

    // Default composition uses neutral 'general' guidance referencing the context above
    const neutralPreview = composeTopicContext(reloaded.requireRecord(topic.id), {
      includeBrief: true,
      allowedRoots: [workspace],
    })
    expect(neutralPreview.intent).toBe('general')
    expect(neutralPreview.promptPrefix).toContain('intent="general"')
    expect(neutralPreview.promptPrefix).toContain('请基于上方专题上下文')
    expect(neutralPreview.decisionCount).toBe(1)
    expect(neutralPreview.itemCount).toBe(1)
  })

  it('extracts deduplicated P0 risks, decisions, plan steps, and links with message provenance', () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topic-ext-')))
    cleanups.push(() => fs.rmSync(tmpDir, { recursive: true, force: true }))
    const store = new TopicStore(path.join(tmpDir, 'topics.json'))
    const topic = store.create({ title: 'Test Topic', primaryWorkspace: tmpDir }, [tmpDir])
    store.upsertItem(topic.id, { title: '已有事项', status: 'in_progress' })

    const extracted = extractTopicUpdatesFromSession(
      store.requireRecord(topic.id),
      {
        id: 'sess_rev_1',
        engineId: 'agy',
        cwd: tmpDir,
        title: '上线前深度评审',
        state: 'idle',
        createdAt: 1000,
        updatedAt: 2000,
        lastSeq: 3,
      },
      [
        { seq: 0, sessionId: 'sess_rev_1', ts: 1100, type: 'message.user', messageId: 'u1', text: '帮我做上线前评审' },
        {
          seq: 1,
          sessionId: 'sess_rev_1',
          ts: 1200,
          type: 'plan.updated',
          entries: [
            { content: '已有事项', status: 'in_progress' },
            { content: '补齐压测指标验证', status: 'pending' },
          ],
        },
        {
          seq: 2,
          sessionId: 'sess_rev_1',
          ts: 1300,
          type: 'message.assistant.delta',
          messageId: 'a1',
          text: [
            '结论：本期下线后不再重发。',
            '- P0-1：建单未校验 packageId 归属 channelId，可导致跨账号越权。',
            '- 待跟进：等两个业务迁移完成后再删除旧字段。',
            '详情见 https://example.com/review/123',
          ].join('\n'),
        },
      ],
    )

    expect(extracted.items.some(i => i.title.includes('已有事项'))).toBe(false)
    expect(extracted.items.some(i => i.title.includes('补齐压测指标验证'))).toBe(true)
    expect(extracted.items.some(i => i.priority === 'p0' && i.kind === 'risk')).toBe(true)
    expect(extracted.items.some(i => i.status === 'waiting')).toBe(true)
    expect(extracted.decisions.some(d => d.summary.includes('下线后不再重发'))).toBe(true)
    expect(extracted.links.some(l => l.url === 'https://example.com/review/123')).toBe(true)
    expect(extracted.items[0]?.evidence[0]?.sessionId).toBe('sess_rev_1')
  })
})

describe('HubServer topic.* RPCs, context injection, fork inheritance, and security', () => {
  const cleanups: Array<() => Promise<void> | void> = []

  afterEach(async () => {
    while (cleanups.length > 0) {
      await cleanups.pop()?.()
    }
  })

  it('supports full E2E Topic workflow over WebSocket and blocks non-owner access', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topic-rpc-')))
    const leworkHome = path.join(tmpDir, 'home')
    const workspace = path.join(tmpDir, 'sample-monorepo')
    const subWorktree = path.join(workspace, 'workspaces', 'feature-1')
    fs.mkdirSync(leworkHome, { recursive: true })
    fs.mkdirSync(subWorktree, { recursive: true })
    const briefPath = path.join(subWorktree, 'BRIEF.md')
    fs.writeFileSync(briefPath, '# 特性真相包\n\n- 发布截止线：周五 18:00\n', 'utf8')

    const prevHome = process.env.LEWORK_HOME
    process.env.LEWORK_HOME = leworkHome
    cleanups.push(() => {
      if (prevHome === undefined) delete process.env.LEWORK_HOME
      else process.env.LEWORK_HOME = prevHome
      fs.rmSync(tmpDir, { recursive: true, force: true })
    })

    const receivedPrompts: string[] = []
    const adapterA = makeRecordingAdapter('agy', 'Antigravity', receivedPrompts)
    const adapterB = makeRecordingAdapter('codex', 'Codex', receivedPrompts)

    const config = loadOrCreateConfig()
    config.port = 0
    config.projects = [workspace]
    const server = new HubServer({
      config,
      adapters: [adapterA, adapterB],
      hostInspector: new HostTaskInspector({ homeDir: tmpDir }),
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'auto'),
      topicDataDir: path.join(tmpDir, 'topics'),
    })
    await server.start()
    cleanups.push(() => server.stop())

    const addr = (server as any).httpServer.address() as { port: number }
    const owner = await openRpc(addr.port, config.token)
    cleanups.push(() => owner.close())

    expect(owner.hello.capabilities).toContain(WORK_TOPICS_CAPABILITY)

    // 1. Discover briefs and create topic
    const discovered = await owner.call('topic.discoverBriefs', { workspace })
    expect(discovered.briefs.some((b: any) => b.path === briefPath)).toBe(true)

    const created = await owner.call('topic.create', {
      title: '特性专题',
      goal: '跨目录多引擎协同',
      primaryWorkspace: workspace,
      linkedWorkspaces: [subWorktree],
      briefPath,
      pinned: true,
    })
    const topicId: string = created.topic.id
    expect(created.topic.briefContent).toContain('发布截止线')
    expect(created.topics).toHaveLength(1)

    await owner.call('topic.upsertDecision', {
      topicId,
      decision: { title: '渐进迁移', summary: '保留旧接口兼容直到业务切换', status: 'active' },
    })

    // 2. Create session directly inside topic with intent='coding' -> auto-injects <topic_context>
    const s1 = await owner.call('session.create', {
      engineId: 'agy',
      cwd: workspace,
      title: '特性主线',
      topicId,
      topicRole: 'main',
      topicIntent: 'coding',
    })
    expect(s1.session.topicId).toBe(topicId)
    expect(s1.session.topicRole).toBe('main')

    await owner.call('session.prompt', {
      sessionId: s1.session.id,
      text: '开始补齐归属校验',
    })
    await new Promise(r => setTimeout(r, 40))
    expect(receivedPrompts[0]).toContain('<topic_context')
    expect(receivedPrompts[0]).toContain('渐进迁移')
    expect(receivedPrompts[0]).toContain('发布截止线')
    expect(receivedPrompts[0]).toContain('开始补齐归属校验')

    const current = await owner.call('topic.composeContext', { topicId, sessionId: s1.session.id })
    expect(current).toMatchObject({ incremental: true, hasChanges: false, promptPrefix: '' })
    expect(current.snapshot).toBeUndefined()

    // 3. Cross-engine fork inherits parent's topicId & topicRole automatically
    const forked = await owner.call('session.fork', {
      sessionId: s1.session.id,
      strategy: 'memory',
      engineId: 'codex',
      title: 'Codex 复核评审',
    })
    expect(forked.session.topicId).toBe(topicId)
    expect(forked.session.topicRole).toBe('main')

    // Rebind role to review
    const rebound = await owner.call('topic.bindSession', {
      sessionId: forked.session.id,
      topicId,
      role: 'review',
    })
    expect(rebound.session.topicRole).toBe('review')

    // 4. Extract updates from session s1
    const extracted = await owner.call('topic.extractUpdates', {
      topicId,
      sessionId: s1.session.id,
    })
    expect(extracted.items.some((i: any) => i.priority === 'p0')).toBe(true)
    expect(extracted.decisions.length).toBeGreaterThan(0)
    expect(extracted.links.some((l: any) => l.url === 'https://example.com/specs/private-preview')).toBe(true)

    // 5. topic.get returns both cross-engine sessions + brief content
    const detailRes = await owner.call('topic.get', { topicId })
    expect(detailRes.topic.sessions).toHaveLength(2)
    expect(detailRes.topic.sessionCount).toBe(2)

    // 6. Non-owner is blocked from topic.* and creating sessions in a topic
    const memberToken = `lework_dt.member_${Date.now()}`
    ;(server as any).deviceAuth.issued.record(
      memberToken,
      'tailscale:member@example.com',
      'Member',
      Date.now() + 3600_000,
      'family_member',
    )
    const member = await openRpc(addr.port, memberToken)
    cleanups.push(() => member.close())
    expect(member.hello.capabilities).not.toContain(WORK_TOPICS_CAPABILITY)
    await expect(member.call('topic.list')).rejects.toMatchObject({ code: ErrorCode.Unauthorized })

    // 7. Deleting topic cleanly unbinds sessions and emits topics.updated
    const del = await owner.call('topic.delete', { topicId })
    expect(del.ok).toBe(true)
    expect(del.topics).toEqual([])
    const sessionsAfter = await owner.call('session.list')
    expect(sessionsAfter.sessions.every((s: any) => !s.topicId)).toBe(true)
    expect(owner.notifications.some(n => n.method === 'topics.updated')).toBe(true)
  })

  it('auto-infers topic roles, honors skipTopicContext, and supports mid-session topic.syncToSession', async () => {
    const tmpDir = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topic-polish-')))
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

    const receivedPrompts: string[] = []
    let finish!: (reason: 'cancelled') => void
    const held = new Promise<'cancelled'>(resolve => { finish = resolve })
    const adapter = makeRecordingAdapter('claude', 'Claude', receivedPrompts,
      async text => text.endsWith('等待取消') ? held : 'end_turn')
    const inspector = new HostTaskInspector({ homeDir: tmpDir })

    const config = loadOrCreateConfig()
    config.port = 0
    config.projects = [ws]
    const server = new HubServer({
      config,
      adapters: [adapter],
      hostInspector: inspector,
      configFilePath: null,
      automationDataDir: path.join(tmpDir, 'auto'),
      topicDataDir: path.join(tmpDir, 'topics'),
    })
    await server.start()
    cleanups.push(() => server.stop())

    const addr = (server as any).httpServer.address() as { port: number }
    const owner = await openRpc(addr.port, config.token)
    cleanups.push(() => owner.close())

    // Promote an existing standalone session into a brand-new Topic -> auto-tags as 'main'
    const standalone = await owner.call('session.create', {
      engineId: 'claude',
      cwd: ws,
      title: '排查 403 权限异常',
    })
    const promoted = await owner.call('topic.create', {
      title: '权限收敛专题',
      goal: '统一校验链路',
      primaryWorkspace: ws,
      sessionIds: [standalone.session.id],
    })
    const topicId = promoted.topic.id
    expect(promoted.topic.sessions[0]?.topicRole).toBe('main')

    await owner.call('topic.upsertDecision', {
      topicId,
      decision: { title: '强制校验租户归属', summary: '所有读写接口必须校验 channelId 归属', status: 'active' },
    })

    // 1. skipTopicContext: true must NOT inject <topic_context>, and review intent auto-infers role 'review'
    const skipSess = await owner.call('session.create', {
      engineId: 'claude',
      cwd: ws,
      topicId,
      topicIntent: 'review',
      skipTopicContext: true,
    })
    expect(skipSess.session.topicRole).toBe('review')
    await owner.call('session.prompt', { sessionId: skipSess.session.id, text: '只问一个纯语法问题' })
    await new Promise(r => setTimeout(r, 30))
    const firstSkipPrompt = receivedPrompts.at(-1) ?? ''
    expect(firstSkipPrompt).not.toContain('<topic_context')
    expect(firstSkipPrompt).toBe('只问一个纯语法问题')

    // 2. Second coding session in a Topic that already has 'main' stays unbadged (undefined)
    const secondCoding = await owner.call('session.create', {
      engineId: 'claude',
      cwd: ws,
      topicId,
      topicIntent: 'coding',
      title: '普通临时改动',
    })
    expect(secondCoding.session.topicRole).toBeUndefined()

    // 3. Binding existing session without explicit role auto-infers from title; clearRole explicitly clears
    const debugSess = await owner.call('session.create', {
      engineId: 'claude',
      cwd: ws,
      title: '排查线上 500 报错',
    })
    const autoBound = await owner.call('topic.bindSession', {
      sessionId: debugSess.session.id,
      topicId,
    })
    expect(autoBound.session.topicRole).toBe('debug')

    const clearedRole = await owner.call('topic.bindSession', {
      sessionId: debugSess.session.id,
      topicId,
      clearRole: true,
    })
    expect(clearedRole.session.topicRole).toBeUndefined()

    // 4. Mid-session topic.syncToSession queues one-shot <topic_context mode="sync"> and supports cancel
    const queued = await owner.call('topic.syncToSession', {
      topicId,
      sessionId: debugSess.session.id,
      intent: 'debug',
    })
    expect(queued.ok).toBe(true)
    expect(queued.preview?.promptPrefix).toContain('mode="sync"')
    expect(queued.preview?.promptPrefix).toContain('强制校验租户归属')

    // Cancel before sending -> next prompt has NO <topic_context>
    const cancelled = await owner.call('topic.syncToSession', {
      topicId,
      sessionId: debugSess.session.id,
      clear: true,
    })
    expect(cancelled.cleared).toBe(true)
    await owner.call('session.prompt', { sessionId: debugSess.session.id, text: '取消后的普通提问' })
    await new Promise(r => setTimeout(r, 30))
    expect(receivedPrompts.at(-1)).toBe('取消后的普通提问')

    // Queue again and send -> delivered once on next prompt, NOT repeated on subsequent prompt
    await owner.call('topic.syncToSession', {
      topicId,
      sessionId: debugSess.session.id,
      intent: 'coding',
    })
    await owner.call('session.prompt', { sessionId: debugSess.session.id, text: '按最新决策继续改代码' })
    await new Promise(r => setTimeout(r, 30))
    const syncedTurn = receivedPrompts.at(-1) ?? ''
    expect(syncedTurn).toContain('<topic_context')
    expect(syncedTurn).toContain('mode="sync"')
    expect(syncedTurn).toContain('强制校验租户归属')
    expect(syncedTurn).toContain('按最新决策继续改代码')

    await owner.call('session.prompt', { sessionId: debugSess.session.id, text: '下一条普通追问' })
    await new Promise(r => setTimeout(r, 30))
    expect(receivedPrompts.at(-1)).toBe('下一条普通追问')

    const peer = await openRpc(addr.port, config.token)
    cleanups.push(() => peer.close())
    const sessionId = debugSess.session.id
    const changes = () => owner.call('topic.composeContext', { topicId, sessionId })
    expect((await changes()).hasChanges).toBe(false)
    const created = await owner.call('topic.upsertItem', {
      topicId, item: { title: '新版本验收', priority: 'p0', status: 'pending_verify' },
    })
    const preview = await changes()
    expect(preview.promptPrefix).toContain('新版本验收')
    expect(preview.promptPrefix).not.toContain('强制校验租户归属')
    expect(preview).toMatchObject({ hasChanges: true, incremental: true, itemCount: 1, decisionCount: 0 })
    const selection = { topicId, intent: 'general', revision: preview.revision }
    await owner.call('topic.syncToSession', { topicId, sessionId })
    await peer.call('session.prompt', { sessionId, text: '另一台设备的消息' })
    await new Promise(r => setTimeout(r, 30))
    expect(receivedPrompts.at(-1)).toBe('另一台设备的消息')
    await owner.call('topic.syncToSession', { topicId, sessionId, clear: true })
    expect((await changes()).revision).toBe(selection.revision)
    await owner.call('topic.upsertItem', {
      topicId, item: { id: created.item.id, title: '客户端回归验证', status: 'in_progress' },
    })
    await expect(owner.call('session.prompt', { sessionId, text: '过期预览', topicSync: selection }))
      .rejects.toMatchObject({ code: ErrorCode.Conflict })
    const updated = await changes()
    const second = { ...selection, revision: updated.revision }
    await owner.call('session.prompt', { sessionId, text: '等待取消', topicSync: second })
    await expect(peer.call('session.prompt', { sessionId, text: '重复同步', topicSync: second }))
      .rejects.toMatchObject({ code: ErrorCode.Conflict })
    await peer.call('session.prompt', { sessionId, text: '普通消息仍能排队' })
    finish('cancelled')
    await vi.waitFor(() => expect(receivedPrompts.at(-1)).toBe('普通消息仍能排队'))
    expect((await changes()).revision).toBe(second.revision)
    await owner.call('session.prompt', { sessionId, text: '继续推进', topicSync: second })
    await new Promise(r => setTimeout(r, 30))
    expect(receivedPrompts.at(-1)).toBe(updated.promptPrefix + '\n继续推进')
    expect((await changes()).hasChanges).toBe(false)
    await owner.call('topic.bindSession', { sessionId })
    await expect(changes()).rejects.toMatchObject({ code: ErrorCode.Conflict })

    // A live host terminal bypasses managed turns. Deliver only its selected prefix,
    // leave the visible bubble alone and advance only on positive acknowledgement.
    const terminal = 'host:claude:live'
    const meta = { ...debugSess.session, id: terminal, topicId }
    vi.spyOn(inspector, 'getHostSession').mockReturnValue({ meta, filePath: path.join(ws, 'live'), nativeId: 'live' })
    vi.spyOn(inspector, 'readHostSessionEvents').mockReturnValue({ session: meta, events: [] })
    vi.spyOn(inspector, 'retainWatch').mockImplementation(() => {})
    const deliver = vi.spyOn(inspector, 'tryPromptLiveHostSession').mockRejectedValueOnce(new Error('unavailable'))
      .mockResolvedValue(true)
    const read = () => owner.call('topic.composeContext', { topicId, sessionId: terminal })
    const fresh = await read()
    const prompt = { sessionId: terminal, text: '终端继续', topicSync: { ...second, revision: fresh.revision } }
    await expect(owner.call('session.prompt', prompt)).rejects.toBeDefined()
    expect((await read()).hasChanges).toBe(true)
    await owner.call('session.prompt', prompt)
    expect(deliver).toHaveBeenLastCalledWith(terminal, fresh.promptPrefix + '\n终端继续', '终端继续', expect.anything())
    expect((await read()).hasChanges).toBe(false)
  })

  it('preserves legacy evidence, simultaneous blockers + waitingFor, and never wipes legacy records on update', () => {
    const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topic-legacy-compat-')))
    const evidence = [
      {
        sessionId: 'fixture-source',
        sessionTitle: '验收会话',
        messageSeq: 37,
        note: '复测须保留手工草稿',
      },
    ]
    const manualBrief = '# 已绑定的人工简报\n\n手工补充说明。\n'

    try {
      for (const bound of [false, true]) {
        const dir = path.join(root, bound ? 'bound' : 'hosted')
        fs.mkdirSync(dir)
        const disk = path.join(dir, 'topics.json')
        const briefPath = path.join(dir, 'BRIEF.md')
        if (bound) fs.writeFileSync(briefPath, manualBrief, 'utf8')

        const store = new TopicStore(disk)
        const topic = store.create(
          { title: '旧版兼容验证', primaryWorkspace: dir, ...(bound ? { briefPath } : {}) },
          [dir],
        )
        const first = store.upsertItem(topic.id, {
          title: '检查草稿恢复',
          status: 'in_progress',
          priority: 'p0',
          evidence,
        }).item
        const second = store.upsertItem(topic.id, {
          title: '移除兼容代码',
          status: 'waiting',
          blockedByIds: [first.id],
          waitingFor: '夜班反馈',
          acceptanceCriteria: '历史草稿可恢复',
          evidence,
        }).item
        const decision = store.upsertDecision(topic.id, {
          title: '保留手工草稿',
          summary: '跨版本恢复',
          evidence,
        }).decision

        const reloaded = new TopicStore(disk)
        const before = reloaded.toDetail(reloaded.requireRecord(topic.id), [], { allowedRoots: [dir] })
        expect(before.items).toHaveLength(2)
        expect(before.decisions).toHaveLength(1)
        expect(before.items.find(i => i.id === second.id)).toEqual(second)
        expect(before.decisions[0]).toEqual(decision)

        if (bound) {
          expect(before.briefContent).toBe(manualBrief)
        } else {
          const lines = (before.briefContent ?? '').split('\n')
          const secondLine = lines.find(line => line.includes(second.title))
          expect(secondLine).toBeDefined()
          expect(secondLine).toContain(`依赖：${first.title}`)
          expect(secondLine).toContain('等待：夜班反馈')
          expect(secondLine).toContain('验收：历史草稿可恢复')
          expect(secondLine).toContain('验收会话 (fixture-source)#37：复测须保留手工草稿')
          const decLine = lines.find(line => line.includes(decision.title))
          expect(decLine).toContain('复测须保留手工草稿')
        }

        // A stale caller passing clearLegacyTracked without briefContent must never wipe legacy records.
        reloaded.update(topic.id, { clearLegacyTracked: true } as Record<string, unknown>, [dir])
        // Ordinary brief edits must also leave legacy items/decisions intact across restart.
        const editedBrief = `${manualBrief}\n下一轮继续核对。\n`
        reloaded.update(topic.id, { briefContent: editedBrief }, [dir])

        const afterRestart = new TopicStore(disk)
        const after = afterRestart.toDetail(afterRestart.requireRecord(topic.id), [], { allowedRoots: [dir] })
        expect(after.briefContent).toBe(editedBrief)
        expect(after.items).toHaveLength(2)
        expect(after.decisions).toHaveLength(1)
        expect(after.items.find(i => i.id === second.id)).toEqual(second)
        expect(after.decisions[0]).toEqual(decision)
      }
    } finally {
      fs.rmSync(root, { recursive: true, force: true })
    }
  })
})
