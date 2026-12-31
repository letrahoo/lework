import { createHash } from 'node:crypto'
import type {
  AgentEvent,
  ArtifactInfo,
  SessionMeta,
  TopicContextPreview,
  TopicDecision,
  TopicEvidenceRef,
  TopicExternalLink,
  TopicExtractedDecisionDraft,
  TopicExtractedItemDraft,
  TopicExtractedUpdates,
  TopicIntent,
  TopicItem,
  TopicItemKind,
  TopicItemPriority,
  TopicRole,
} from '@lework/protocol'
import { extractForkMemorySnapshot } from './session-memory-fork.ts'
import { readContainedBriefContent, type PersistedTopicRecord } from './topic-store.ts'

const MAX_TOPIC_CONTEXT_CHARS = 8_000
const MAX_BRIEF_EXCERPT_CHARS = 2_800

const INTENT_GUIDANCE: Record<TopicIntent, string> = {
  design: '本次会话侧重方案设计与拍板：请优先基于上方已确认决策推演，对「待确认」分歧显式向用户确认，切勿写成既定结论。',
  coding: '本次会话侧重代码实现与修复：请严格遵守已确认约束，聚焦高优未闭环事项，避免重复处理已闭环内容或与活跃写者冲突。',
  review: '本次会话侧重方案/代码评审：请对照既有决策与历史风险增量查漏，标注与已有事项的关系，避免重复编号。',
  debug: '本次会话侧重联调与排障：请先对照既有环境/版本约束与待验收项，输出根因与可复核证据。',
  verify: '本次会话侧重回归与验收：请逐项核对验收条件与待验证事项，明确每项的验证环境、版本与实测证据。',
  general: '请基于上方专题上下文继续推进当前请求，保持与既有决策和未闭环事项口径一致。',
}

function decisionStatusTag(status: TopicDecision['status']): string {
  switch (status) {
    case 'active':
      return '已拍板'
    case 'needs_confirmation':
      return '待确认'
    case 'superseded':
      return '已被取代'
  }
}

function itemStatusTag(status: TopicItem['status']): string {
  switch (status) {
    case 'needs_confirmation':
      return '待确认'
    case 'in_progress':
      return '进行中'
    case 'waiting':
      return '等待中'
    case 'pending_verify':
      return '待验收'
    case 'done':
      return '已完成'
  }
}

export function inferTopicRoleFromIntent(
  intent: TopicIntent | undefined,
  hasExistingMainSession: boolean,
): TopicRole | undefined {
  switch (intent) {
    case 'design':
      return 'design'
    case 'review':
      return 'review'
    case 'debug':
      return 'debug'
    case 'coding':
      return hasExistingMainSession ? undefined : 'main'
    default:
      return undefined
  }
}

function matchRolePatterns(text: string, allowMain: boolean): TopicRole | undefined {
  const s = text.trim()
  if (!s) return undefined
  if (allowMain && /主线|总控|全链路/i.test(s)) return 'main'
  if (/评审|审阅|代码审核|架构审核|安全评估|隔离性评估|code\s*review|\breview\b|\baudit\b/i.test(s)) {
    return 'review'
  }
  if (/排障|排查|定位|报错|异常|崩溃|故障|超时|失败|\b403\b|\b404\b|\b500\b|\b502\b|\b503\b|\bdebug\b|bugfix|\bcrash\b|troubleshoot/i.test(s)) {
    return 'debug'
  }
  if (/技术方案|架构方案|方案设计|设计方案|方案概览|方案校准|选型|\brfc\b|\bspec\b|\bdesign\b|画板|改造链路|原型/i.test(s)) {
    return 'design'
  }
  if (/调研|研究|对比|原理|机制|探索|\bresearch\b|\binvestigate\b|\bbenchmark\b|\bopenapi\b/i.test(s)) {
    return 'research'
  }
  if (/发布|上线|部署|运维|回滚|灰度|\bdeploy\b|\brelease\b|\brollout\b|\bops\b/i.test(s)) {
    return 'ops'
  }
  return undefined
}

/**
 * Conservatively infers a lightweight [TopicRole] from a session's title and optional first prompt.
 * Returns `undefined` whenever the signal is ambiguous so sessions are never mislabeled.
 */
export function inferTopicRoleFromText(title?: string, firstPrompt?: string): TopicRole | undefined {
  const fromTitle = title ? matchRolePatterns(title, true) : undefined
  if (fromTitle) return fromTitle
  const snippet = firstPrompt?.trim().slice(0, 240)
  return snippet ? matchRolePatterns(snippet, false) : undefined
}

/**
 * Hub-only delivery receipt. Short labels let a later sync name deleted records
 * without persisting the brief, URLs or conversation text in session metadata.
 */
type DeliveredEntry = { hash: string; label: string }
export interface TopicContextSnapshot {
  topicId: string
  entries: Record<string, DeliveredEntry>
}

function fingerprint(value: unknown): string {
  return createHash('sha256').update(JSON.stringify(value)).digest('hex').slice(0, 24)
}

const HEADINGS = {
  meta: '',
  decision: '关键决策',
  item: '待跟进事项',
  link: '关联资料',
  brief: '专题简报',
}
type Section = keyof typeof HEADINGS

function itemRank(item: TopicItem, intent: TopicIntent): number {
  if (item.status === 'done') return 1
  if (item.priority === 'p0') return 0
  if (intent === 'verify' || intent === 'debug') {
    if (item.status === 'pending_verify' || item.kind === 'verification' || item.kind === 'risk') return 2
  } else if (intent === 'design') {
    if (item.status === 'needs_confirmation' || item.kind === 'requirement' || item.kind === 'decision') return 2
  } else if (intent === 'review' && item.kind === 'risk') {
    return 2
  }
  return item.priority === 'p1' ? 3 : 4
}

/** The baseline of a default preview. For a specific delivery use that preview's snapshot. */
export function topicContextSnapshot(topic: PersistedTopicRecord, allowedRoots: string[]): TopicContextSnapshot {
  return composeTopicContext(topic, { allowedRoots }).snapshot
}

export function composeTopicContext(
  topic: PersistedTopicRecord,
  opts: {
    intent?: TopicIntent
    includeBrief?: boolean
    briefContentOverride?: string
    focus?: string
    mode?: 'create' | 'sync'
    since?: TopicContextSnapshot
    allowedRoots: string[]
  },
): TopicContextPreview & { hasChanges: boolean; snapshot: TopicContextSnapshot } {
  const intent = opts.intent ?? 'general'
  const sync = opts.mode === 'sync'
  const prior = sync && opts.since?.topicId === topic.id ? opts.since.entries : undefined
  const snapshot: TopicContextSnapshot = { topicId: topic.id, entries: { ...prior } }
  const present = new Set<string>()
  const rows: {
    key: string
    section: Section
    rank: number
    line: string
    receipt?: DeliveredEntry
  }[] = []

  function add(section: Section, key: string, rank: number, label: string, line: string, value: unknown = line) {
    present.add(key)
    const hash = fingerprint(value)
    if (prior?.[key]?.hash === hash) return
    rows.push({ key, rank, section, line, receipt: { hash, label: label.slice(0, 64) } })
  }

  add('meta', 'title', -1, '专题名称', `# 专题：${topic.title}`)
  if (topic.goal) add('meta', 'goal', 1, '目标与范围', `- **目标与范围**：${topic.goal}`)
  const decisionTitles = new Map(topic.decisions.map(d => [d.id, d.title]))
  const preferredStatus = intent === 'design' || intent === 'review' ? 'needs_confirmation' : 'active'
  for (const d of topic.decisions) {
    const key = `decision:${d.id}`
    if (d.status === 'superseded' && !prior?.[key]) continue
    const rank = d.status === 'superseded' ? 1 : d.status === preferredStatus ? 2 : 3
    const extra = d.rationale ? `（依据：${d.rationale.slice(0, 120)}）` : ''
    const replacement = d.status === 'superseded' && d.supersededById
      ? decisionTitles.get(d.supersededById)
      : undefined
    const replacedBy = replacement ? `（改用「${replacement}」）` : ''
    add('decision', key, rank, d.title,
      `- [${decisionStatusTag(d.status)}] **${d.title}**：${d.summary.slice(0, 260)}${extra}${replacedBy}`,
      [d.title, d.summary, d.status, d.rationale, d.supersededById, replacement])
  }
  const itemTitles = new Map(topic.items.map(it => [it.id, it.title]))
  for (const item of topic.items) {
    const key = `item:${item.id}`
    if (item.status === 'done' && !prior?.[key]) continue
    const summary = item.summary ? ` — ${item.summary.slice(0, 220)}` : ''
    const blockers = item.blockedByIds.map(id => itemTitles.get(id) ?? id).filter(Boolean).join('、')
    const blockerNote = blockers ? ` · 依赖：${blockers.slice(0, 100)}` : ''
    const waitNote = item.waitingFor?.trim() ? ` · 等待：${item.waitingFor.trim().slice(0, 100)}` : ''
    const accept = item.acceptanceCriteria ? ` · 验收：${item.acceptanceCriteria.slice(0, 140)}` : ''
    const tag = `${item.priority.toUpperCase()}/${itemStatusTag(item.status)}`
    add('item', key, itemRank(item, intent), item.title,
      `- [${tag}] **${item.title}**${summary}${blockerNote}${waitNote}${accept}`,
      [item.title, item.summary, tag, item.waitingFor, item.acceptanceCriteria, item.blockedByIds])
  }
  for (const link of topic.links) {
    add('link', `link:${fingerprint(link.url)}`, 5, link.label === link.url ? '关联链接' : link.label, `- ${link.label}: ${link.url}`)
  }
  if (opts.includeBrief === false) {
    present.add('brief')
  } else if (topic.briefPath) {
    const brief = readContainedBriefContent(topic.briefPath, opts.allowedRoots)
    const text = brief.content?.trim() ?? ''
    const excerpt = text.slice(0, MAX_BRIEF_EXCERPT_CHARS)
    const truncated = brief.truncated || excerpt.length < text.length
    const path = brief.content === undefined ? '当前无法读取专题简报。' : `本地文件：\`${topic.briefPath}\``
    const line = [path, excerpt, truncated ? '…（简报已截断，完整内容请直接读取本地文件）' : ''].filter(Boolean).join('\n')
    add('brief', 'brief', 6, '专题简报', line, [topic.briefPath, brief.content, brief.truncated])
  } else if (opts.briefContentOverride?.trim()) {
    const text = opts.briefContentOverride.trim()
    const excerpt = text.slice(0, MAX_BRIEF_EXCERPT_CHARS)
    const truncated = excerpt.length < text.length
    const line = [excerpt, truncated ? '…（简报已截断，完整内容可调用 lework_topic_read 查看）' : ''].filter(Boolean).join('\n')
    add('brief', 'brief', 6, '专题简报', line, ['hosted', text])
  }

  // An omitted row is not a deletion. Only retract entries previously delivered
  // to this session that have disappeared from the current topic.
  for (const [key, entry] of Object.entries(prior ?? {})) {
    if (present.has(key)) continue
    const section = key.startsWith('decision:') ? 'decision'
      : key.startsWith('item:') ? 'item'
      : key.startsWith('link:') ? 'link'
      : key === 'brief' ? 'brief' : 'meta'
    rows.push({ key, section, rank: 1, line: `- [已删除] ${entry.label}` })
  }

  const openTag = `<topic_context topic_id="${topic.id}" intent="${intent}"${sync ? ' mode="sync"' : ''}>`
  const guidance = sync
    ? prior
      ? '本次只同步专题变更，未列出的内容保持不变。请勿继续采用已删除、已完成或已被取代的内容。'
      : '请按所属专题的最新决策和未闭环事项继续处理用户请求。'
    : `${INTENT_GUIDANCE[intent]}\n当前用户请求：`
  const footer = `\n</topic_context>\n${guidance}`
  const focus = opts.focus?.trim()
  let body = focus ? `- **本次聚焦**：${focus.slice(0, 1000)}` : ''
  const groups = new Map<Section, string[]>()
  const omitted = '\n…（部分内容未带入，可再次同步）'
  let remaining = MAX_TOPIC_CONTEXT_CHARS - openTag.length - footer.length - body.length - omitted.length - 1
  let skipped = false

  // Reserve space by priority, then render in reading order. Only advance an
  // entry's fingerprint when the entire row (including its heading) fits.
  for (const row of rows.sort((a, b) => a.rank - b.rank)) {
    const lines = groups.get(row.section)
    const heading = HEADINGS[row.section]
    const cost = row.line.length + (lines ? 1 : 2 + (heading ? heading.length + 4 : 0))
    if (cost > remaining) {
      skipped = true
      continue
    }
    remaining -= cost
    if (lines) lines.push(row.line)
    else groups.set(row.section, [row.line])
    if (row.receipt) snapshot.entries[row.key] = row.receipt
    else delete snapshot.entries[row.key]
  }

  for (const section of Object.keys(HEADINGS) as Section[]) {
    const lines = groups.get(section)
    if (!lines) continue
    const heading = HEADINGS[section]
    if (body) body += '\n\n'
    if (heading) body += `## ${heading}\n`
    body += lines.join('\n')
  }
  if (skipped) body += omitted
  const decisionCount = groups.get('decision')?.length ?? 0
  const itemCount = groups.get('item')?.length ?? 0
  const linkCount = groups.get('link')?.length ?? 0
  const sources: string[] = []
  if (decisionCount) sources.push(`${decisionCount} 项决策`)
  if (itemCount) sources.push(`${itemCount} 项待跟进`)
  if (linkCount) sources.push(`${linkCount} 个关联链接`)
  if (groups.has('brief')) sources.push('专题简报')
  const hasChanges = groups.size > 0
  const preview = {
    topicId: topic.id,
    topicTitle: topic.title,
    intent,
    promptPrefix: hasChanges ? `${openTag}\n${body}${footer}` : '',
    decisionCount,
    itemCount,
    sources,
    hasChanges,
    ...(groups.has('brief') && topic.briefPath ? { briefPath: topic.briefPath } : {}),
    snapshot,
  }
  // The local receipt must not appear in any RPC that returns a preview directly.
  return Object.defineProperty(preview, 'snapshot', { enumerable: false })
}

function normalizeTitleKey(raw: string): string {
  return raw
    .toLowerCase()
    .replace(/[`*_~[\]()（）【】「」:：,，.。!！?？\s-]+/g, '')
    .trim()
}

function classifyExtractedPriority(line: string): TopicItemPriority {
  if (/\bP0\b|阻断|blocker|高危|严重漏洞|越权|No-Go/i.test(line)) return 'p0'
  if (/\bP2\b|可选|低优|优化建议/i.test(line)) return 'p2'
  return 'p1'
}

function classifyExtractedKind(line: string): TopicItemKind {
  if (/\bP[01]\b|风险|漏洞|竞态|越权|隐患|blocker|No-Go/i.test(line)) return 'risk'
  if (/清理|下掉|删除旧|移除.*过渡|迁移后/i.test(line)) return 'cleanup'
  if (/复测|回归|验收|验证|实测/i.test(line)) return 'verification'
  if (/待确认|待拍板|是否需要|分歧/i.test(line)) return 'decision'
  return 'followup'
}

function stripMarkdownNoise(raw: string): string {
  return raw
    .replace(/^[-*•]\s*(\[[ xX-]\]\s*)?/, '')
    .replace(/^\d+[.)、]\s*/, '')
    .replace(/^#{1,6}\s+/, '')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/\s+/g, ' ')
    .trim()
}

const DECISION_LABEL = /^(?:结论|已确认|已拍板|拍板|决策|最终方案|确定|本期确定|核心结论)[:：\s]+/

function decisionKey(text: string): string {
  return normalizeTitleKey(text.replace(DECISION_LABEL, ''))
}

// Keep obvious questions, negative findings and completed work out of the
// manual review queue. "尚未修复" and "未解决" are still actionable.
function isDismissedLine(raw: string, clean: string): boolean {
  return /^\s*(?:[-*•]\s*)?\[[xX]\]/.test(raw)
    || /[?？]\s*$|(?:吗|么|呢)[。！!]*$/.test(clean)
    || /(?:不确定|没确定|未确定|未拍板|没拍板|暂未决定|尚未决定|要不要|能否)/.test(clean)
    || /(?:无|未发现|未见|没有|不存在|并非|不是|无需|不再有|排除)(?:任何|新的?|明显|发现|剩余|\s)*(?:P[012]|阻断|阻塞|风险|隐患|漏洞|待跟进|修复)/i.test(clean)
    || /(?:已(?:经|全部|确认)?(?:完成|解决|修复|处理|关闭|消除|排除|解除|验收通过)|不再存在|无需跟进|无需处理|不成立|误报|[✅✔]|(?:风险|阻断项|待跟进)[：:]\s*无[。.]?$)/.test(clean)
    || /\bno\s+(?:new\s+)?(?:p[012]|blockers?|risks?)\b/i.test(clean)
    || /(?<!\bnot\s)(?<!\bnot yet\s)\b(?:resolved|fixed|closed|done)\b/i.test(clean)
}

/**
 * Deterministically extracts candidate decisions, open/risk items, and external links from a session
 * so users can promote findings into a Topic with one click and full message-level provenance.
 */
export function extractTopicUpdatesFromSession(
  topic: PersistedTopicRecord,
  sessionMeta: SessionMeta,
  events: AgentEvent[],
  artifacts?: ArtifactInfo[],
): TopicExtractedUpdates {
  const snapshot = extractForkMemorySnapshot(sessionMeta, events, { artifacts })

  const items: TopicExtractedItemDraft[] = []
  const decisions: TopicExtractedDecisionDraft[] = []
  const links: TopicExternalLink[] = []
  const seenItemKeys = new Set(topic.items.map(it => normalizeTitleKey(it.title)))
  const seenDecisionKeys = new Set(topic.decisions.flatMap(d => [decisionKey(d.title), decisionKey(d.summary)]))
  const seenUrls = new Set(topic.links.map(l => l.url))

  const makeEvidence = (messageSeq?: number, ts?: number, note?: string): TopicEvidenceRef => ({
    sessionId: sessionMeta.id,
    sessionTitle: sessionMeta.title,
    ...(messageSeq !== undefined && messageSeq >= 0 ? { messageSeq } : {}),
    ...(ts !== undefined ? { ts } : {}),
    ...(note ? { note: note.slice(0, 300) } : {}),
  })

  // 1. Uncompleted plan steps are high-signal follow-up items
  const plan = events.findLast(event => event.type === 'plan.updated')
  for (const entry of snapshot.planEntries) {
    if (entry.status === 'completed' || entry.status === 'skipped') continue
    const clean = stripMarkdownNoise(entry.content)
    if (clean.length < 4 || isDismissedLine(entry.content, clean)) continue
    const title = clean.slice(0, 180)
    const key = normalizeTitleKey(title)
    if (!key || seenItemKeys.has(key)) continue
    seenItemKeys.add(key)
    items.push({
      title,
      kind: classifyExtractedKind(clean),
      priority: entry.status === 'failed' ? 'p0' : classifyExtractedPriority(clean),
      status: entry.status === 'in_progress' ? 'in_progress' : 'needs_confirmation',
      evidence: [makeEvidence(plan?.seq, plan?.ts ?? sessionMeta.updatedAt, `计划清单（${entry.status}）`)],
    })
    if (items.length >= 12) break
  }

  // 2. Scan recent assistant & user messages for P0/P1 risks, open questions, decisions, and links
  const recentMessages = snapshot.messages.slice(-10)
  for (const msg of recentMessages) {
    // Native engine histories may include the prefix that Hub itself supplied.
    // Never distill an old topic brief back into fresh suggestions.
    const text = msg.role === 'user'
      ? msg.text.replace(/^<topic_context\b[^>]*>[\s\S]*?<\/topic_context>\s*/, '')
      : msg.text
    for (const m of text.matchAll(/https?:\/\/[^\s)>"'`]+/g)) {
      if (links.length >= 10) break
      const url = m[0].replace(/[.,;。，；]+$/, '')
      if (url.length < 12 || seenUrls.has(url)) continue
      seenUrls.add(url)
      let label = url
      try {
        const u = new URL(url)
        label = `${u.hostname}${u.pathname.slice(0, 48)}`
      } catch {
        // keep url
      }
      links.push({ label: label.slice(0, 140), url: url.slice(0, 2048) })
    }

    const lines = text.split(/\r?\n/)
    for (const rawLine of lines) {
      const clean = stripMarkdownNoise(rawLine)
      if (clean.length < 6 || clean.length > 320 || isDismissedLine(rawLine, clean)) continue

      const isRiskOrTodo =
        /^(?:\[?\s*P[012](?:-\d+)?\s*\]?|待确认|待拍板|待跟进|待复测|待验收|风险|阻塞|遗漏|漏洞|未修复|TODO)/i.test(
          clean,
        ) ||
        (msg.role === 'assistant' && /\bP0(?:-\d+)?\b|阻断项|必须修复|尚未修复/.test(clean))

      if (isRiskOrTodo && items.length < 15) {
        const colonIdx = clean.search(/[：:]/)
        const rawHead = colonIdx > 0 ? clean.slice(0, colonIdx).trim() : ''
        const rawTail = colonIdx > 0 ? clean.slice(colonIdx + 1).trim() : ''
        // If the label before the colon is just a short tag like "P0-1" or "待跟进", keep the body as the title.
        const useBodyAsTitle = rawHead.length > 0 && rawHead.length <= 12 && rawTail.length >= 4
        const title = (useBodyAsTitle ? rawTail : rawHead.length >= 6 ? rawHead : clean).slice(0, 160)
        const summary = !useBodyAsTitle && rawTail
          ? rawTail.slice(0, 800)
          : clean.length > 160
            ? clean.slice(0, 800)
            : undefined
        const key = normalizeTitleKey(title)
        if (
          key &&
          key.length >= 4 &&
          !seenItemKeys.has(key)
        ) {
          seenItemKeys.add(key)
          const isWaiting = /迁移后|等待|完成后再/.test(clean)
          items.push({
            title,
            ...(summary ? { summary } : {}),
            kind: classifyExtractedKind(clean),
            priority: classifyExtractedPriority(clean),
            status: isWaiting ? 'waiting' : 'needs_confirmation',
            ...(isWaiting ? { waitingFor: clean.slice(0, 240) } : {}),
            evidence: [makeEvidence(msg.seq, msg.ts, msg.role === 'user' ? '用户诉求' : '会话结论')],
          })
        }
        continue
      }

      if (/是否|[?？]/.test(clean)) continue
      const isDecision = DECISION_LABEL.test(clean) ||
        (msg.role === 'user' && /^(?:确定采用|确定使用|就按这个|按这个|拍板用|暂不[:：]|暂时不用)/.test(clean))
      if (!isDecision || decisions.length >= 8) continue
      const key = decisionKey(clean)
      if (key.length < 4 || seenDecisionKeys.has(key)) continue
      seenDecisionKeys.add(key)
      decisions.push({
        title: clean.replace(DECISION_LABEL, '').slice(0, 80),
        summary: clean,
        status: 'needs_confirmation',
        evidence: [makeEvidence(msg.seq, msg.ts, msg.role === 'user' ? '用户原话' : '候选决策')],
      })
    }
  }

  return {
    topicId: topic.id,
    sessionId: sessionMeta.id,
    sessionTitle: sessionMeta.title,
    decisions,
    items,
    links,
    source: 'structured',
  }
}
