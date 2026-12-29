import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { SessionMeta } from '@lework/protocol'
import { SessionMetadataStore } from '../src/storage/session-metadata.ts'
import { TopicStore } from '../src/storage/topic-store.ts'

let root: string
let file: string
let store: TopicStore
let primary: string
let linked: string

beforeEach(() => {
  root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-topic-continuity-')))
  vi.stubEnv('HOME', root)
  vi.stubEnv('LEWORK_HOME', path.join(root, 'data'))
  primary = path.join(root, 'repo')
  linked = path.join(primary, 'feature')
  fs.mkdirSync(linked, { recursive: true })
  file = path.join(root, 'data', 'topics.json')
  store = new TopicStore(file)
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllEnvs()
  fs.rmSync(root, { recursive: true, force: true })
})

function create(title = '发布', linkedWorkspaces = [linked]) {
  return store.create({ title, primaryWorkspace: primary, linkedWorkspaces }, [root])
}

describe('TopicStore persistence', () => {
  it('does not publish a failed write or leave changes that could leak into a later save', () => {
    const topic = create()
    const original = fs.readFileSync(file, 'utf8')
    vi.spyOn(fs, 'writeFileSync').mockImplementationOnce(() => {
      throw Object.assign(new Error('disk full'), { code: 'ENOSPC' })
    })
    expect(() => store.upsertDecision(topic.id, { title: '方案', summary: '分阶段' })).toThrow('专题未保存')
    expect(store.requireRecord(topic.id).decisions).toEqual([])

    const rename = vi.spyOn(fs, 'renameSync').mockImplementation(() => {
      throw new Error('rename failed')
    })
    expect(() => create('另一个专题')).toThrow('专题未保存')
    expect(() => store.delete(topic.id)).toThrow('专题未保存')
    expect(() => store.touch(topic.id)).toThrow('专题未保存')
    expect(store.listSummaries([]).map(t => t.id)).toEqual([topic.id])
    expect(store.requireRecord(topic.id)).toBe(topic)
    expect(fs.readFileSync(file, 'utf8')).toBe(original)
    expect(fs.readdirSync(path.dirname(file))).toEqual(['topics.json'])

    rename.mockRestore()
    store.update(topic.id, { pinned: true }, [root])
    expect(new TopicStore(file).requireRecord(topic.id)).toMatchObject({ pinned: true, decisions: [] })
  })

  it('refuses to overwrite malformed, unsupported, or partially invalid files and retries after repair', () => {
    const topic = create()
    const original = fs.readFileSync(file, 'utf8')
    const reloaded = new TopicStore(file)
    for (const contents of [
      '{',
      '{"version":2,"topics":[]}',
      JSON.stringify({ version: 1, topics: [topic, { ...topic, id: 'bad', items: [{}] }] }),
      JSON.stringify({ version: 1, topics: [topic, topic] }),
    ]) {
      fs.writeFileSync(file, contents)
      expect(() => reloaded.listSummaries([])).toThrow('无法读取专题记录')
      expect(() => reloaded.create({ title: '另一个专题', primaryWorkspace: primary }, [root])).toThrow('无法读取专题记录')
      expect(fs.readFileSync(file, 'utf8')).toBe(contents)
    }
    fs.writeFileSync(file, original)
    expect(reloaded.requireRecord(topic.id)).toEqual(topic)
  })
})

describe('TopicStore dependencies', () => {
  it('wakes a newly created or edited item when all prerequisites are already done', () => {
    const { id } = create()
    const done = store.upsertItem(id, { title: '发布', status: 'done' }).item
    const pending = store.upsertItem(id, { title: '验收' }).item
    const created = store.upsertItem(id, { title: '复测', status: 'waiting', blockedByIds: [done.id] })
    expect(created.item.status).toBe('in_progress')
    expect(created.unlockedItemIds).toEqual([created.item.id])

    const waiting = store.upsertItem(id, { title: '清理', status: 'waiting', blockedByIds: [done.id, pending.id] }).item
    expect(waiting.status).toBe('waiting')
    const edited = store.upsertItem(id, { id: waiting.id, title: waiting.title, blockedByIds: [done.id] })
    expect(edited.item.status).toBe('in_progress')
    expect(edited.unlockedItemIds).toEqual([waiting.id])
    expect(store.upsertItem(id, { ...done }).unlockedItemIds).toEqual([])
  })

  it('asks for confirmation on a missing or deleted blocker while preserving an external wait', () => {
    const { id } = create()
    const a = store.upsertItem(id, { title: '上线' }).item
    const b = store.upsertItem(id, { title: '验收', status: 'waiting', blockedByIds: [a.id] }).item
    const c = store.upsertItem(id, { title: '迁移', status: 'waiting', waitingFor: '等待通知' }).item
    const stale = store.upsertItem(id, { title: '下线', blockedByIds: [a.id, 'gone'] })
    expect(stale.item).toMatchObject({ status: 'needs_confirmation', blockedByIds: [a.id] })
    expect(stale.unlockedItemIds).toEqual([])

    store.deleteItem(id, a.id)
    const reloaded = new TopicStore(file)
    const items = reloaded.requireRecord(id).items
    expect(items.find(it => it.id === b.id)).toMatchObject({ status: 'needs_confirmation', blockedByIds: [] })
    expect(items.find(it => it.id === c.id)).toEqual(c)
    expect(reloaded.listSummaries([])[0]).toMatchObject({ waitingCount: 1, needsConfirmationCount: 2 })
  })

  it('handles a removed dependency and repairs stale references from previous versions on load', () => {
    const { id } = create()
    const a = store.upsertItem(id, { title: '发布' }).item
    const b = store.upsertItem(id, { title: '清理', blockedByIds: [a.id] }).item
    expect(b.status).toBe('waiting')
    const cleared = store.upsertItem(id, { id: b.id, title: b.title, blockedByIds: [] })
    expect(cleared.item.status).toBe('needs_confirmation')
    const stale = { ...store.requireRecord(id), items: [b] }
    fs.writeFileSync(file, JSON.stringify({ version: 1, topics: [stale] }))
    const reloaded = new TopicStore(file).requireRecord(id)
    expect(reloaded.items[0]).toMatchObject({ status: 'needs_confirmation', blockedByIds: [] })
  })

  it('rejects self references and indirect cycles before saving', () => {
    const { id } = create()
    const a = store.upsertItem(id, { title: '构建' }).item
    const b = store.upsertItem(id, { title: '测试', status: 'waiting', blockedByIds: [a.id] }).item
    const c = store.upsertItem(id, { title: '发布', status: 'waiting', blockedByIds: [b.id] }).item
    for (const blocker of [a.id, c.id]) {
      expect(() => store.upsertItem(id, { id: a.id, title: a.title, blockedByIds: [blocker] })).toThrow('依赖自己')
    }
    expect(new TopicStore(file).requireRecord(id).items).toEqual([c, b, a])
  })
})

function session(id: string, cwd: string, props: Partial<SessionMeta> = {}): SessionMeta {
  return { id, cwd, title: id, engineId: 'test', state: 'idle', lastSeq: 1, createdAt: 1, updatedAt: 2, ...props }
}

describe('Topic membership in session metadata', () => {
  const hubId = 'managed-session'
  const hostAliasId = 'host:test:native-session'
  const snapshot = { topicId: 'A', entries: { title: { hash: 'v1', label: '专题名称' } } }

  it('keeps an explicitly removed session independent across restarts, then allows rebinding', () => {
    const topic = create()
    const meta = new SessionMetadataStore()
    const stale = session(hubId, linked, { topicId: topic.id, topicRole: 'main' })
    meta.setTopic(hubId, topic.id, 'main', { hostAliasId })
    meta.recordTopicDelivery(hubId, { ...snapshot, topicId: topic.id }, [hostAliasId])
    meta.setTopic(hubId, undefined, undefined, { hostAliasId, baseMeta: stale })
    const afterRestart = new SessionMetadataStore()
    for (const id of [hubId, hostAliasId]) {
      const independent = afterRestart.applyToMeta({ ...stale, id })
      expect(independent.topicId).toBeUndefined()
      expect(independent.topicRole).toBeUndefined()
      expect(independent.topicExcluded).toBe(true)
      expect(store.resolveSessionTopicId(independent)).toBeUndefined()
      expect(afterRestart.get(id)?.topicSnapshot).toBeUndefined()
    }

    const independent = afterRestart.applyToMeta(stale)
    afterRestart.setTopic(hubId, topic.id, 'review', { hostAliasId })
    const reloaded = new SessionMetadataStore()
    for (const id of [hubId, hostAliasId]) {
      const rebound = reloaded.applyToMeta({ ...independent, id })
      expect(rebound.topicExcluded).toBeUndefined()
      expect(rebound).toMatchObject({ topicId: topic.id, topicRole: 'review' })
      expect(store.resolveSessionTopicId(rebound)).toBe(topic.id)
    }
  })

  it('keeps a delivered baseline across role changes but drops stale deliveries after rebind or removal', () => {
    const meta = new SessionMetadataStore()
    meta.setTopic(hubId, 'A', 'main', { hostAliasId })
    meta.recordTopicDelivery(hubId, snapshot, [hostAliasId])
    meta.setTopic(hubId, 'A', 'review', { hostAliasId })
    const reloaded = new SessionMetadataStore()
    for (const id of [hubId, hostAliasId]) expect(reloaded.get(id)?.topicSnapshot).toEqual(snapshot)

    reloaded.setTopic(hubId, 'B', undefined, { hostAliasId })
    reloaded.recordTopicDelivery(hubId, snapshot, [hostAliasId])
    const changed = new SessionMetadataStore()
    for (const id of [hubId, hostAliasId]) {
      expect(changed.get(id)?.topicSnapshot).toBeUndefined()
      expect(changed.get(id)?.topicId).toBe('B')
    }
    changed.setTopic(hubId, undefined, undefined, { hostAliasId })
    changed.recordTopicDelivery(hubId, { ...snapshot, topicId: 'B' }, [hostAliasId])
    for (const id of [hubId, hostAliasId]) expect(changed.get(id)?.topicSnapshot).toBeUndefined()
  })

  it('does not resurrect a baseline from a different topic when a native alias is discovered late', () => {
    const meta = new SessionMetadataStore()
    meta.setTopic(hostAliasId, 'A', 'review')
    meta.recordTopicDelivery(hostAliasId, snapshot, [])
    meta.setTopic(hubId, 'B', 'main')
    meta.linkAlias(hubId, hostAliasId)
    const reloaded = new SessionMetadataStore()
    for (const id of [hubId, hostAliasId]) {
      expect(reloaded.get(id)?.topicId).toBe('B')
      expect(reloaded.get(id)?.topicSnapshot).toBeUndefined()
    }
    expect(reloaded.clearTopicReferences('A')).toEqual([])
  })
})

describe('TopicStore effective membership', () => {
  it('uses the same linked sessions for counts, details, concurrent writers, and artifacts', () => {
    const topic = create('发布', [primary, linked])
    const sessions = [
      session('main', primary, { topicId: topic.id, state: 'running' }),
      session('cwd', linked + '//', {
        state: 'waiting_permission',
        worktree: { baseRepoPath: primary, worktreePath: linked, branch: 'feature' },
      }),
      session('secondary', primary, { workspaces: [primary, linked, linked] }),
      session('base', primary, { worktree: { baseRepoPath: linked, worktreePath: primary, branch: 'review' } }),
      session('out', linked, { topicExcluded: true }),
      session('missing', linked, { topicId: 'missing' }),
      session('root', primary),
      session('child', path.join(linked, 'nested')),
      session('archived', linked, { archived: true }),
    ]
    const reloaded = new TopicStore(file)
    expect(reloaded.listSummaries(sessions)[0]?.sessionCount).toBe(4)
    expect(reloaded.toSummary(topic, sessions).sessionCount).toBe(4)
    const artifactsForSession = vi.fn((_session: SessionMeta) => [])
    const detail = reloaded.toDetail(topic, sessions, { allowedRoots: [root], artifactsForSession })
    expect(detail.sessionCount).toBe(4)
    expect(detail.sessions.map(s => s.id)).toEqual(['main', 'cwd', 'secondary', 'base', 'archived'])
    expect(detail.concurrentWriterWarning).toContain('2 个会话')
    expect(artifactsForSession.mock.calls.map(([s]) => s.id)).toEqual(['main', 'cwd', 'secondary', 'base'])
    expect(sessions[1]?.topicId).toBeUndefined()
  })

  it('requires a single active topic across all matching paths and honors explicit choices', () => {
    const other = path.join(root, 'other')
    fs.mkdirSync(other)
    const a = create()
    const b = create('迭代', [other])
    const multi = session('multi', linked, { workspaces: [other] })
    expect(store.resolveSessionTopicId(multi)).toBeUndefined()
    expect(store.resolveSessionTopicId({ ...multi, topicId: b.id })).toBe(b.id)
    store.update(b.id, { linkedWorkspaces: [linked, other] }, [root])
    expect(store.resolveSessionTopicId(session('single', linked))).toBeUndefined()
    expect(store.resolveSessionTopicId(multi)).toBeUndefined()
    expect(store.listSummaries([multi], { workspace: other })[0]?.sessionCount).toBe(0)
    store.update(b.id, { status: 'archived' }, [root])
    expect(store.resolveSessionTopicId(multi)).toBe(a.id)
    expect(store.resolveSessionTopicId({ ...multi, topicId: b.id })).toBe(b.id)
    expect(store.resolveSessionTopicId({ ...multi, topicExcluded: true })).toBeUndefined()
    store.delete(a.id)
    expect(store.resolveSessionTopicId(multi)).toBeUndefined()
  })
})
