import { describe, expect, it } from 'vitest'
import {
  Methods,
  Notifications,
  SessionMeta,
  TopicContextPreview,
  TopicDetail,
  TopicSummary,
  WORK_TOPICS_CAPABILITY,
  TOPIC_CHANGES_CAPABILITY,
} from '../src/index.ts'

describe('work topics protocol contract', () => {
  it('exports the work topics Hub capability flag', () => {
    expect(WORK_TOPICS_CAPABILITY).toBe('feature.work-topics.v1')
  })

  it('scopes an optional topic change preview and selection to one session prompt', () => {
    expect(TOPIC_CHANGES_CAPABILITY).toBe('feature.topic-changes.v1')
    const input = { topicId: 'topic_a', sessionId: 'session_a', intent: 'review' }
    expect(Methods['topic.composeContext'].params.parse(input)).toMatchObject(input)
    const topicSync = { topicId: input.topicId, intent: input.intent, revision: 'v2' }
    const params = { sessionId: input.sessionId, text: '继续评审', engineId: 'codex' }
    for (const name of ['session.prompt', 'session.handoffPrompt'] as const) {
      const schema = Methods[name].params
      expect(schema.parse(params).topicSync).toBeUndefined()
      expect(schema.parse({ ...params, topicSync }).topicSync).toEqual(topicSync)
      expect(schema.safeParse({ ...params, topicSync: { ...topicSync, revision: '' } }).success).toBe(false)
    }
  })

  it('keeps SessionMeta backward-compatible and accepts topicId/topicRole', () => {
    const legacy = SessionMeta.parse({
      id: 'sess_1',
      engineId: 'claude',
      cwd: '/tmp/repo',
      title: 'Old session',
      state: 'idle',
      createdAt: 1700000000000,
      updatedAt: 1700000000000,
      lastSeq: 0,
    })
    expect(legacy.topicId).toBeUndefined()
    expect(legacy.topicRole).toBeUndefined()

    const bound = SessionMeta.parse({
      id: 'sess_2',
      engineId: 'codex',
      cwd: '/tmp/repo/workspaces/feat-a',
      title: '上线前评审',
      state: 'idle',
      createdAt: 1700000000000,
      updatedAt: 1700000000100,
      lastSeq: 5,
      topicId: 'topic_abc123',
      topicRole: 'review',
    })
    expect(bound.topicId).toBe('topic_abc123')
    expect(bound.topicRole).toBe('review')
  })

  it('validates topic CRUD, decision/item upsert, context compose, and notification contracts', () => {
    const createParams = Methods['topic.create'].params.parse({
      title: '私有预览与发布',
      goal: '双桶隔离与审核换桶',
      primaryWorkspace: '/tmp/work',
      linkedWorkspaces: ['/tmp/work/workspaces/preview'],
      briefPath: '/tmp/work/workspaces/preview/BRIEF.md',
      pinned: true,
      links: [{ label: '技术方案', url: 'https://example.com/spec', kind: 'doc' }],
      sessionIds: ['sess_1'],
    })
    expect(createParams.linkedWorkspaces).toHaveLength(1)

    const itemParams = Methods['topic.upsertItem'].params.parse({
      topicId: 'topic_1',
      item: {
        title: '双业务迁移后删除旧兼容字段',
        kind: 'cleanup',
        priority: 'p1',
        status: 'waiting',
        waitingFor: '等待业务 A/B 切换新接口',
        blockedByIds: ['item_mig_a', 'item_mig_b'],
        evidence: [{ sessionId: 'sess_1', messageSeq: 12, note: '渐进迁移决策' }],
      },
    })
    expect(itemParams.item.blockedByIds).toEqual(['item_mig_a', 'item_mig_b'])

    const summary = TopicSummary.parse({
      id: 'topic_1',
      title: '私有预览与发布',
      primaryWorkspace: '/tmp/work',
      linkedWorkspaces: ['/tmp/work/workspaces/preview'],
      status: 'active',
      pinned: true,
      sessionCount: 3,
      openItemCount: 2,
      needsConfirmationCount: 1,
      p0Count: 1,
      waitingCount: 1,
      decisionCount: 2,
      createdAt: 1700000000000,
      updatedAt: 1700000001000,
    })
    expect(summary.doneItemCount).toBe(0)
    expect(summary.pendingVerifyCount).toBe(0)

    const summaryWithProgress = TopicSummary.parse({
      ...summary,
      doneItemCount: 4,
      pendingVerifyCount: 1,
      lastAutoSyncAt: 1700000001500,
      lastAutoSyncSummary: '已从 BRIEF.md 自动同步 2 项已完成',
    })
    expect(summaryWithProgress.doneItemCount).toBe(4)
    expect(summaryWithProgress.pendingVerifyCount).toBe(1)
    expect(summaryWithProgress.lastAutoSyncSummary).toContain('BRIEF.md')

    const detail = TopicDetail.parse({
      ...summary,
      decisions: [
        {
          id: 'dec_1',
          title: '入口分开资源共用',
          summary: '新增私有发布入口，后续续签/转公/下线共用 releaseId',
          status: 'active',
          evidence: [{ sessionId: 'sess_1', sessionTitle: '主线' }],
          createdAt: 1700000000000,
          updatedAt: 1700000000500,
        },
      ],
      items: [
        {
          id: 'item_1',
          title: '建单校验资源包归属',
          kind: 'risk',
          priority: 'p0',
          status: 'in_progress',
          blockedByIds: [],
          evidence: [{ sessionId: 'sess_2', messageSeq: 4 }],
          createdAt: 1700000000000,
          updatedAt: 1700000000600,
        },
      ],
      links: [{ label: '方案文档', url: 'https://example.com/design' }],
      briefContent: '# Brief\n...',
      briefTruncated: false,
      sessions: [],
      artifacts: [],
    })
    expect(detail.decisions).toHaveLength(1)
    expect(detail.items).toHaveLength(1)

    const preview = TopicContextPreview.parse({
      topicId: 'topic_1',
      topicTitle: '私有预览与发布',
      intent: 'coding',
      promptPrefix: '<topic_context>...</topic_context>',
      decisionCount: 1,
      itemCount: 1,
      sources: ['1 项决策', '1 项待跟进'],
    })
    expect(preview.intent).toBe('coding')

    const notif = Notifications['topics.updated'].parse({ topics: [summary] })
    expect(notif.topics).toHaveLength(1)

    const createSess = Methods['session.create'].params.parse({
      engineId: 'codex',
      cwd: '/tmp/work',
      topicId: 'topic_1',
      topicRole: 'review',
      topicIntent: 'review',
      skipTopicContext: true,
    })
    expect(createSess.topicId).toBe('topic_1')
    expect(createSess.topicIntent).toBe('review')
    expect(createSess.skipTopicContext).toBe(true)

    const bindClear = Methods['topic.bindSession'].params.parse({
      sessionId: 'sess_1',
      topicId: 'topic_1',
      clearRole: true,
    })
    expect(bindClear.clearRole).toBe(true)

    const syncParams = Methods['topic.syncToSession'].params.parse({
      topicId: 'topic_1',
      sessionId: 'sess_1',
      intent: 'coding',
    })
    expect(syncParams.intent).toBe('coding')
    const syncRes = Methods['topic.syncToSession'].result.parse({
      ok: true,
      cleared: false,
      preview,
    })
    expect(syncRes.preview?.topicId).toBe('topic_1')
  })
})
