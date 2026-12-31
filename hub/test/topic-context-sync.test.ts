import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { describe, expect, it } from 'vitest'
import type { AgentEvent, SessionMeta, TopicDecision, TopicItem } from '@lework/protocol'
import type { PersistedTopicRecord } from '../src/storage/topic-store.ts'
import {
  composeTopicContext,
  extractTopicUpdatesFromSession,
  topicContextSnapshot,
} from '../src/storage/topic-context.ts'

function decision(id: string): TopicDecision {
  return {
    id, title: '约束-' + id, summary: '支持离线访问', status: 'active',
    evidence: [], createdAt: 1, updatedAt: 1,
  }
}

function item(id: string): TopicItem {
  return {
    id, title: '验证-' + id, kind: 'verification', priority: 'p1', status: 'in_progress',
    blockedByIds: [], evidence: [], createdAt: 1, updatedAt: 1,
  }
}

function makeTopic(): PersistedTopicRecord {
  return {
    id: 'topic', title: '发布方案', primaryWorkspace: os.tmpdir(), linkedWorkspaces: [],
    status: 'active', pinned: false, goal: '跨端一致', createdAt: 1, updatedAt: 1,
    decisions: [decision('a'), decision('b')], items: [item('x'), item('y')],
    links: [{ label: '参考文档', url: 'https://example.org/reference' }],
  }
}

describe('topic context delivery', () => {
  const sync = { mode: 'sync' as const, allowedRoots: [] }

  it('sends an initial snapshot, ignores metadata-only edits and never exposes a receipt in the RPC', () => {
    const topic = makeTopic()
    const initial = composeTopicContext(topic, sync)
    expect(initial.hasChanges).toBe(true)
    expect(initial.promptPrefix).toContain('跨端一致')
    expect(initial.snapshot).toEqual(topicContextSnapshot(topic, []))
    expect(JSON.stringify(initial)).not.toContain('snapshot')
    const saved = JSON.stringify(initial.snapshot)
    expect(saved).not.toContain('https://')
    expect(saved).not.toContain('支持离线访问')
    topic.updatedAt++
    topic.items[0]!.updatedAt++
    topic.pinned = true
    const since = JSON.parse(saved)
    const empty = composeTopicContext(topic, { ...sync, since })
    expect(empty).toMatchObject({ hasChanges: false, promptPrefix: '', itemCount: 0, decisionCount: 0, sources: [] })
    const other = composeTopicContext({ ...topic, id: 'other' }, { ...sync, since })
    expect(other.promptPrefix).toContain('跨端一致')
  })

  it('sends only changes and retractions, including completion and replacement, once delivered', () => {
    const topic = makeTopic()
    const since = topicContextSnapshot(topic, [])
    topic.goal = undefined
    topic.decisions = [
      { ...decision('a'), status: 'superseded', supersededById: 'c' },
      decision('c'),
    ]
    topic.items[0]!.status = 'done'
    topic.links = []
    const changed = composeTopicContext(topic, { ...sync, since })
    expect(changed.promptPrefix).toContain('[已被取代] **约束-a**')
    expect(changed.promptPrefix).toContain('改用「约束-c」')
    expect(changed.promptPrefix).toContain('[已拍板] **约束-c**')
    expect(changed.promptPrefix).toContain('[已删除] 约束-b')
    expect(changed.promptPrefix).toContain('[已删除] 目标与范围')
    expect(changed.promptPrefix).toContain('[已删除] 参考文档')
    expect(changed.promptPrefix).toContain('[P1/已完成] **验证-x**')
    expect(changed.promptPrefix).not.toContain('验证-y')
    expect(composeTopicContext(topic, { ...sync, since }).promptPrefix).toBe(changed.promptPrefix)
    expect(composeTopicContext(topic, { ...sync, since: changed.snapshot }).hasChanges).toBe(false)
    topic.items = []
    const deleted = composeTopicContext(topic, { ...sync, since: changed.snapshot })
    expect(deleted.promptPrefix).toContain('[已删除] 验证-y')
    expect(deleted.promptPrefix).not.toContain('约束-a')
    expect(deleted.promptPrefix).not.toContain('跨端一致')
  })

  it('sends new link and blocker labels, and ignores repeated saves of the same content', () => {
    const topic = makeTopic()
    const since = topicContextSnapshot(topic, [])
    topic.links.push({ label: '新文档', url: 'https://example.org/new' })
    topic.items[1] = { ...item('y'), status: 'waiting', blockedByIds: ['x'], waitingFor: '外部验收' }
    const changed = composeTopicContext(topic, { ...sync, since })
    expect(changed.promptPrefix).toContain('依赖：验证-x')
    expect(changed.promptPrefix).toContain('等待：外部验收')
    expect(changed.itemCount).toBe(1)
    expect(changed.promptPrefix).toContain('https://example.org/new')
    expect(changed.promptPrefix).not.toContain('参考文档')
    topic.links.reverse()
    topic.items.reverse()
    expect(composeTopicContext(topic, { ...sync, since: changed.snapshot }).hasChanges).toBe(false)
  })

  it('detects external brief edits without touching topic timestamps; skipping a brief preserves the baseline', () => {
    const root = fs.realpathSync(fs.mkdtempSync(path.join(os.tmpdir(), 'lework-brief-sync-')))
    try {
      const topic = makeTopic()
      topic.briefPath = path.join(root, 'BRIEF.md')
      fs.writeFileSync(topic.briefPath, '旧简报正文')
      const since = topicContextSnapshot(topic, [root])
      expect(JSON.stringify(since)).not.toContain('旧简报正文')
      fs.writeFileSync(topic.briefPath, '新简报正文')
      const options = { ...sync, since, allowedRoots: [root] }
      const skipped = composeTopicContext(topic, { ...options, includeBrief: false })
      expect(skipped.hasChanges).toBe(false)
      expect(skipped.snapshot).toEqual(since)
      const next = composeTopicContext(topic, options)
      expect(next.promptPrefix).toContain('新简报正文')
      expect(next.sources).toEqual(['专题简报'])
      expect(next.promptPrefix).not.toContain('验证-x')
      topic.briefPath = undefined
      expect(composeTopicContext(topic, { ...options, since: next.snapshot }).promptPrefix).toContain('[已删除] 专题简报')
    } finally {
      fs.rmSync(root, { recursive: true, force: true })
    }
  })

  it('reserves space for old P0s, counts complete rows and delivers omitted records on subsequent syncs', () => {
    const topic = makeTopic()
    topic.goal = '目'.repeat(1000)
    topic.decisions = Array.from({ length: 16 }, (_, i) => ({
      ...decision(String(i)), title: '题'.repeat(195) + i, summary: '摘'.repeat(260), rationale: '因'.repeat(120),
    }))
    topic.items = Array.from({ length: 12 }, (_, i) => ({
      ...item(String(i)), priority: 'p2' as const, summary: '低'.repeat(220),
    }))
    topic.items.push({ ...item('关键'), priority: 'p0' })
    const first = composeTopicContext(topic, { intent: 'coding', allowedRoots: [] })
    expect(first.promptPrefix).toContain('[P0/进行中] **验证-关键**')
    expect(first.promptPrefix.length).toBeLessThanOrEqual(8000)
    expect(first.decisionCount).toBeLessThan(topic.decisions.length)
    expect(first.decisionCount).toBe(first.promptPrefix.match(/因）/g)?.length ?? 0)
    expect(first.itemCount).toBe(first.promptPrefix.match(/\[P\d\/进行中\]/g)?.length)
    const next = composeTopicContext(topic, { ...sync, since: first.snapshot })
    expect(next.promptPrefix).not.toContain('验证-关键')
    expect(next.decisionCount + first.decisionCount).toBe(topic.decisions.length)
    expect(next.itemCount + first.itemCount).toBe(topic.items.length)
    expect(composeTopicContext(topic, { ...sync, since: next.snapshot }).hasChanges).toBe(false)
  })
})

describe('manual topic extraction', () => {
  const meta: SessionMeta = {
    id: 'source', title: '讨论后续方案', state: 'idle', cwd: os.tmpdir(), engineId: 'test',
    lastSeq: 3, createdAt: 1, updatedAt: 2,
  }

  it('filters questions, negative findings and resolved work, and requires confirmation for every decision', () => {
    const topic = makeTopic()
    const events: AgentEvent[] = [
      {
        seq: 1, sessionId: meta.id, ts: 1, type: 'message.user', messageId: 'u1',
        text: [
          '<topic_context topic_id="topic" intent="design">',
          '决策：旧简报中的示例不应成为新建议。',
          'P0-1：已过期的示例不应成为新待办。',
          '</topic_context>',
          '不确定要不要做自动合并，你先看下？',
          '先给我方案再决定要不要做。',
          '结论：是否允许离线操作？',
          '最终方案：跨主机统一汇总待确认项。',
        ].join('\n'),
      },
      {
        seq: 2, sessionId: meta.id, ts: 2, type: 'message.assistant.delta', messageId: 'a1',
        text: [
          '结论：跨主机统一汇总待确认项。',
          '决策：增加可撤销的入口。',
          '本轮未发现新的 P0 问题。',
          'P0-1：校验问题已修复。',
          '- [x] 待跟进：清理旧文档。',
          'P0-2：导入数据时丢失备注，尚未修复。',
        ].join('\n'),
      },
    ]
    const result = extractTopicUpdatesFromSession(topic, meta, events)
    expect(result.decisions.map(d => d.title)).toEqual(['跨主机统一汇总待确认项。', '增加可撤销的入口。'])
    expect(result.decisions.every(d => d.status === 'needs_confirmation')).toBe(true)
    expect(result.items).toHaveLength(1)
    expect(result.items[0]?.title).toContain('尚未修复')
    topic.decisions = result.decisions.map((d, i) => ({ ...decision(String(i)), ...d }))
    topic.items = result.items.map((it, i) => ({ ...item(String(i)), ...it }))
    expect(extractTopicUpdatesFromSession(topic, meta, events)).toMatchObject({ decisions: [], items: [] })
  })
})
