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
  design: '本次会话侧重方案设计与拍板：请优先基于下方已确认决策推演，对「待确认」分歧显式向用户确认，切勿写成既定结论。',
  coding: '本次会话侧重代码实现与修复：请严格遵守已确认约束，聚焦高优未闭环事项，避免重复处理已闭环内容或与活跃写者冲突。',
  review: '本次会话侧重方案/代码评审：请对照既有决策与历史风险增量查漏，标注与已有事项的关系，避免重复编号。',
  debug: '本次会话侧重联调与排障：请先对照既有环境/版本约束与待验收项，输出根因与可复核证据。',
  verify: '本次会话侧重回归与验收：请逐项核对验收条件与待验证事项，明确每项的验证环境、版本与实测证据。',
  general: '请基于下方专题上下文继续推进当前请求，保持与既有决策和未闭环事项口径一致。',
}

function selectDecisionsForIntent(decisions: TopicDecision[], intent: TopicIntent): TopicDecision[] {
  const nonSuperseded = decisions.filter(d => d.status !== 'superseded')
  if (intent === 'coding') {
    // Prioritize active hard constraints + needs_confirmation alerts
    return nonSuperseded.slice(0, 12)
  }
  if (intent === 'design' || intent === 'review') {
    // Include needs_confirmation first, then active, plus recent superseded for context
    const superseded = decisions.filter(d => d.status === 'superseded').slice(0, 3)
    return [
      ...nonSuperseded.filter(d => d.status === 'needs_confirmation'),
      ...nonSuperseded.filter(d => d.status === 'active'),
      ...superseded,
    ].slice(0, 14)
  }
  return nonSuperseded.slice(0, 10)
}

function selectItemsForIntent(items: TopicItem[], intent: TopicIntent): TopicItem[] {
  const open = items.filter(it => it.status !== 'done')
  if (intent === 'verify' || intent === 'debug') {
    const preferred = open.filter(
      it => it.status === 'pending_verify' || it.kind === 'risk' || it.kind === 'verification' || it.priority === 'p0',
    )
    const rest = open.filter(it => !preferred.includes(it))
    return [...preferred, ...rest].slice(0, 12)
  }
  if (intent === 'coding') {
    const preferred = open.filter(
      it => it.status === 'in_progress' || it.priority === 'p0' || it.status === 'needs_confirmation',
    )
    const rest = open.filter(it => !preferred.includes(it))
    return [...preferred, ...rest].slice(0, 12)
  }
  if (intent === 'design') {
    const preferred = open.filter(
      it => it.status === 'needs_confirmation' || it.kind === 'requirement' || it.kind === 'decision' || it.status === 'waiting',
    )
    const rest = open.filter(it => !preferred.includes(it))
    return [...preferred, ...rest].slice(0, 12)
  }
  return open.slice(0, 12)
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
  if (/发布|上线|部署|运维|封网|回滚|灰度|泳道|\bmeego\b|看板|权限|\biam\b|\btcc\b|\bppe\b|\bboe\b|\bdeploy\b|\brelease\b|\brollout\b|\bops\b/i.test(s)) {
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
 * Builds an intent-scoped `<topic_context>` prefix injected into a new session created under a Topic
 * (or queued for mid-session sync onto an existing session's next prompt).
 * Keeps context crisp and bounded so agents never drown in raw multi-hundred-turn chat transcripts.
 */
export function composeTopicContext(
  topic: PersistedTopicRecord,
  opts: {
    intent?: TopicIntent
    includeBrief?: boolean
    focus?: string
    mode?: 'create' | 'sync'
    allowedRoots: string[]
  },
): TopicContextPreview {
  const intent: TopicIntent = opts.intent ?? 'general'
  const selectedDecisions = selectDecisionsForIntent(topic.decisions, intent)
  const selectedItems = selectItemsForIntent(topic.items, intent)
  const sources: string[] = []

  const sections: string[] = []
  sections.push(`# 专题：${topic.title}`)
  if (topic.goal) {
    sections.push(`- **目标与范围**：${topic.goal}`)
  }
  if (opts.focus?.trim()) {
    sections.push(`- **本次聚焦**：${opts.focus.trim()}`)
  }
  if (topic.briefPath) {
    sections.push(`- **本地真相文件**：\`${topic.briefPath}\`（如需全文细节可直接读取）`)
    sources.push('专题简报')
  }

  if (selectedDecisions.length > 0) {
    sources.push(`${selectedDecisions.length} 项决策`)
    const lines = selectedDecisions.map(d => {
      const extra = d.rationale ? `（依据：${d.rationale.slice(0, 120)}）` : ''
      return `- [${decisionStatusTag(d.status)}] **${d.title}**：${d.summary.slice(0, 260)}${extra}`
    })
    sections.push(`## 关键决策\n${lines.join('\n')}`)
  }

  if (selectedItems.length > 0) {
    sources.push(`${selectedItems.length} 项待跟进`)
    const lines = selectedItems.map(it => {
      const prio = it.priority.toUpperCase()
      const waitNote = it.waitingFor ? ` · 等待：${it.waitingFor.slice(0, 100)}` : ''
      const acceptNote =
        (intent === 'verify' || intent === 'coding') && it.acceptanceCriteria
          ? ` · 验收：${it.acceptanceCriteria.slice(0, 140)}`
          : ''
      const summary = it.summary ? ` — ${it.summary.slice(0, 220)}` : ''
      return `- [${prio}/${itemStatusTag(it.status)}] **${it.title}**${summary}${waitNote}${acceptNote}`
    })
    sections.push(`## 待跟进事项\n${lines.join('\n')}`)
  }

  if (topic.links.length > 0) {
    sources.push(`${Math.min(topic.links.length, 8)} 个关联链接`)
    const lines = topic.links.slice(0, 8).map(l => `- ${l.label}: ${l.url}`)
    sections.push(`## 关联资料\n${lines.join('\n')}`)
  }

  if (opts.includeBrief !== false && topic.briefPath) {
    const brief = readContainedBriefContent(topic.briefPath, opts.allowedRoots)
    if (brief.content?.trim()) {
      const excerpt = brief.content.trim().slice(0, MAX_BRIEF_EXCERPT_CHARS)
      const suffix = brief.content.trim().length > MAX_BRIEF_EXCERPT_CHARS ? '\n…（简报已截断，完整内容请直接读取本地真相文件）' : ''
      sections.push(`## 专题简报摘录\n${excerpt}${suffix}`)
    }
  }

  let body = sections.join('\n\n')
  if (body.length > MAX_TOPIC_CONTEXT_CHARS) {
    body = `${body.slice(0, MAX_TOPIC_CONTEXT_CHARS - 32)}\n…（已按长度上限截断）`
  }

  const isSync = opts.mode === 'sync'
  const openTag = isSync
    ? `<topic_context topic_id="${topic.id}" intent="${intent}" mode="sync">`
    : `<topic_context topic_id="${topic.id}" intent="${intent}">`
  const guidance = isSync
    ? `以下是所属专题的最新状态快照，请先与上方已确认决策和未闭环待跟进对齐，再处理下方的用户请求：`
    : `${INTENT_GUIDANCE[intent]}\n当前用户请求：`

  const promptPrefix = [openTag, body, `</topic_context>`, guidance].join('\n')

  return {
    topicId: topic.id,
    topicTitle: topic.title,
    intent,
    promptPrefix,
    decisionCount: selectedDecisions.length,
    itemCount: selectedItems.length,
    sources,
    ...(topic.briefPath ? { briefPath: topic.briefPath } : {}),
  }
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
  const existingItemKeys = new Set(topic.items.map(it => normalizeTitleKey(it.title)))
  const existingDecisionKeys = new Set(topic.decisions.map(d => normalizeTitleKey(d.title)))
  const existingLinkUrls = new Set(topic.links.map(l => l.url))

  const items: TopicExtractedItemDraft[] = []
  const decisions: TopicExtractedDecisionDraft[] = []
  const links: TopicExternalLink[] = []
  const seenItemKeys = new Set<string>(existingItemKeys)
  const seenDecisionKeys = new Set<string>(existingDecisionKeys)
  const seenUrls = new Set<string>(existingLinkUrls)

  const makeEvidence = (messageSeq?: number, ts?: number, note?: string): TopicEvidenceRef => ({
    sessionId: sessionMeta.id,
    sessionTitle: sessionMeta.title,
    ...(messageSeq !== undefined && messageSeq >= 0 ? { messageSeq } : {}),
    ...(ts !== undefined ? { ts } : {}),
    ...(note ? { note: note.slice(0, 300) } : {}),
  })

  // 1. Uncompleted plan steps are high-signal follow-up items
  for (const entry of snapshot.planEntries) {
    if (entry.status === 'completed' || entry.status === 'skipped') continue
    const clean = stripMarkdownNoise(entry.content)
    if (!clean || clean.length < 4) continue
    const key = normalizeTitleKey(clean)
    if (!key || seenItemKeys.has(key)) continue
    seenItemKeys.add(key)
    items.push({
      title: clean.slice(0, 180),
      kind: classifyExtractedKind(clean),
      priority: entry.status === 'failed' ? 'p0' : classifyExtractedPriority(clean),
      status: entry.status === 'in_progress' ? 'in_progress' : 'needs_confirmation',
      evidence: [makeEvidence(undefined, sessionMeta.updatedAt, `计划清单（${entry.status}）`)],
    })
    if (items.length >= 12) break
  }

  // 2. Scan recent assistant & user messages for P0/P1 risks, open questions, decisions, and links
  const recentMessages = snapshot.messages.slice(-10)
  for (const msg of recentMessages) {
    // Extract URLs
    for (const m of msg.text.matchAll(/https?:\/\/[^\s)>"'`]+/g)) {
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
      if (links.length >= 10) break
    }

    const lines = msg.text.split(/\r?\n/)
    for (const rawLine of lines) {
      const clean = stripMarkdownNoise(rawLine)
      if (clean.length < 8 || clean.length > 320) continue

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
        if (key && key.length >= 4 && !seenItemKeys.has(key)) {
          seenItemKeys.add(key)
          const isWaiting = /迁移后|等待|等业务|完成后再/.test(clean)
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

      const isDecision =
        /^(?:结论|已确认|拍板|决策|最终方案|确定|暂不|本期确定|核心结论)[:：\s]/.test(clean) ||
        (msg.role === 'user' && /(?:确定|拍板|按这个|暂时不用|先.*再.*)/.test(clean) && clean.length <= 160)

      if (isDecision && decisions.length < 8) {
        const key = normalizeTitleKey(clean)
        if (key && key.length >= 6 && !seenDecisionKeys.has(key)) {
          seenDecisionKeys.add(key)
          const colonIdx = clean.search(/[：:]/)
          const title = (colonIdx > 2 && colonIdx < 60 ? clean.slice(0, colonIdx) : clean.slice(0, 80)).trim()
          decisions.push({
            title,
            summary: clean.slice(0, 1000),
            status: msg.role === 'user' ? 'active' : 'needs_confirmation',
            evidence: [makeEvidence(msg.seq, msg.ts, msg.role === 'user' ? '用户拍板' : '候选决策')],
          })
        }
      }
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
