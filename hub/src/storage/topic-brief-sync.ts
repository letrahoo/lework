import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import type {
  TopicItem,
  TopicItemKind,
  TopicItemPriority,
  TopicItemStatus,
} from '@lework/protocol'

export type BriefEntrySourceKind = 'checkbox' | 'table' | 'bullet'

export interface ParsedBriefEntry {
  key: string
  codes: string[]
  title: string
  matchText: string
  status: TopicItemStatus
  explicitStatusTag: boolean
  sourceKind: BriefEntrySourceKind
  priority: TopicItemPriority
  kind: TopicItemKind
  waitingFor?: string
  fromArchiveSection?: boolean
}

export interface PersistedBriefSyncState {
  lastHash: string
  lastMtimeMs?: number
  lastSize?: number
  lastSyncedAt: number
  entryStatuses: Record<string, TopicItemStatus>
}

export interface TopicBriefReconcileResult {
  changed: boolean
  briefContentChanged: boolean
  completedCount: number
  reopenedCount: number
  statusChangedCount: number
  importedCount: number
  unlockedItemIds: string[]
  summary?: string
}

const IGNORED_GENERIC_CODES = new Set([
  'UTF-8',
  'UTF-16',
  'SHA-256',
  'SHA-1',
  'MD-5',
  'TLS-1',
  'HTTP-1',
  'HTTP-2',
  'HTTP-3',
  'ISO-8601',
  'RFC-8628',
  'APACHE-2',
  'ES-2022',
  'NODE-22',
])

const PRIORITY_CODE_RE = /(?<![A-Za-z0-9_-])(P[012]-\d{1,4})(?![A-Za-z0-9_-])/gi
const GENERIC_CODE_RE = /(?<![A-Za-z0-9_-])([A-Z]{1,6}-\d{1,5})(?![A-Za-z0-9_-])/g
const HASH_ID_RE = /(?<![A-Za-z0-9])(#\d{2,12})(?!\d)/g

export const NEGATED_OR_OPEN_STATUS_RE =
  /(?:未完成|未闭环|未修复|未解决|未合并|未合入|未迁移|未通过|未验证|尚未|还没|还未|暂未|待修复|待闭环|待处理|待完成|剩余|后续如果|下一步|仍需|需要修复|需要处理|依然显示|not\s+(?:yet\s+)?(?:done|fixed|closed|resolved|merged|completed)|still\s+(?:open|pending|failing|in\s+progress)|remaining|\btodo\b)/i

export const DONE_STATUS_RE =
  /(?:✅|☑|✔|\[[xX]\]|已闭环|已完成|已修复|已解决|已合入|已合并|已迁移|已通过|已验证|已上线|已发布|已下线|已清理|已删除|已落实|已落地|全部完成|收口完成|(?<![a-z])done(?![a-z])|(?<![a-z])fixed(?![a-z])|(?<![a-z])resolved(?![a-z])|(?<![a-z])completed(?![a-z])|(?<![a-z])closed(?![a-z])|(?<![a-z])merged(?![a-z])|(?<![a-z])verified(?![a-z]))/i

export const PENDING_VERIFY_STATUS_RE =
  /(?:待验收|待复测|待验证|待回归|等验收|已提交待测|pending[\s_-]*verify|ready\s+to\s+verify|needs?\s+verif)/i

export const WAITING_STATUS_RE =
  /(?:等待中|等待前置|阻塞中|迁移后(?:再|清理|删除)|等业务|等上游|waiting\s+for|blocked\s+by)/i

export const NEEDS_CONFIRM_STATUS_RE = /(?:待确认|待拍板|待定|待评估|needs?\s+confirm)/i

export const IN_PROGRESS_STATUS_RE =
  /(?:进行中|处理中|修复中|开发中|改造中|推进中|🔄|🚧|in[\s_-]*progress|\bwip\b)/i

export function extractStructuredCodes(text: string): string[] {
  const seen = new Set<string>()
  const out: string[] = []
  const push = (raw: string) => {
    const upper = raw.trim().toUpperCase()
    if (!upper || IGNORED_GENERIC_CODES.has(upper) || seen.has(upper)) return
    seen.add(upper)
    out.push(upper)
  }
  for (const m of text.matchAll(PRIORITY_CODE_RE)) {
    if (m[1]) push(m[1])
  }
  for (const m of text.matchAll(GENERIC_CODE_RE)) {
    if (m[1]) push(m[1])
  }
  for (const m of text.matchAll(HASH_ID_RE)) {
    if (m[1]) push(m[1])
  }
  return out
}

const ARCHIVE_SECTION_HEADING_RE =
  /(?:已闭环.*快照|已完成.*快照|历史.*快照|历史记录|已完成.*归档|变更日志|changelog|completed\s+snapshot|\barchive\b)/i

const LEADING_STATUS_EMOJI_RE = /^(?:[✅☑✔⏳🔄🚧❌⚠️]\uFE0F?\s*)+/
const LEADING_BRACKET_TAG_RE = /^(\[([^\]]{1,48})\]|【([^】]{1,48})】)\s*/
const STATUS_TAG_CONTENT_RE =
  /(?:已完成|已闭环|已收尾|已修复|已解决|已合入|已合并|已上线|已发布|已拍板|已确认|进行中|待确认|待拍板|待验收|待复测|待验证|等待中|阻塞中|done|wip|open|closed|pending|verified)/i

export function stripMarkdownFormatting(raw: string): string {
  return raw
    .replace(/^[-*•+]\s+(?:\[[ xX~/-]\]\s+)?/, '')
    .replace(/^\d+[.)、]\s+(?:\[[ xX~/-]\]\s+)?/, '')
    .replace(/^#{1,6}\s+/, '')
    .replace(/~~([^~]+)~~/g, '$1')
    .replace(/\*\*(.+?)\*\*/g, '$1')
    .replace(/__(.+?)__/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/\s+/g, ' ')
    .trim()
}

export function stripTrailingStatusAnnotations(raw: string): string {
  let s = stripMarkdownFormatting(raw)
  // Strip leading status emojis and bracketed status/lifecycle badges like "[已完成]" or "【已闭环 · 12/30 ...】"
  for (let guard = 0; guard < 4; guard++) {
    s = s.replace(LEADING_STATUS_EMOJI_RE, '')
    const m = s.match(LEADING_BRACKET_TAG_RE)
    if (!m) break
    const inner = (m[2] ?? m[3] ?? '').trim()
    if (!STATUS_TAG_CONTENT_RE.test(inner)) break
    const rest = s.slice(m[0].length).trim()
    if (rest.length < 3) break
    s = rest
  }
  // Strip trailing status remarks like "— ✅ 已闭环" or "（19:46 已闭环）"
  s = s.replace(
    /\s*(?:—|--|\||·)\s*(?:✅|☑|✔|⏳|🔄|🚧)?\s*(?:已闭环|已完成|已修复|已解决|已合入|已合并|待验收|待复测|待确认|进行中|等待中|done|closed|fixed|resolved|wip).*$/i,
    '',
  )
  s = s.replace(
    /\s*[（(][^()（）]{0,40}(?:已闭环|已完成|已修复|已解决|已合入|已合并|已迁移|已上线|待验收|待确认|进行中|done|fixed|closed)[^()（）]{0,20}[）)]\s*$/i,
    '',
  )
  s = s.replace(/[✅☑✔⏳🔄🚧]+/g, '').replace(/\s+/g, ' ').trim()
  return s
}

function extractConciseBriefTitle(rawBody: string): string {
  const fullClean = stripTrailingStatusAnnotations(rawBody)
  if (fullClean.length <= 64) return fullClean.slice(0, 180)
  const boldLead = rawBody.trim().match(/^(?:~~)?\*\*(.+?)\*\*(?:~~)?\s*(?:[:：]|（|\()/)
  if (boldLead?.[1]) {
    const leadClean = stripTrailingStatusAnnotations(boldLead[1])
    const withoutCodes = leadClean.replace(/(?:P[012]-\d+|#\d+|[A-Z]{1,6}-\d+)/gi, '').trim()
    if (leadClean.length >= 6 && withoutCodes.length >= 4 && leadClean.length <= 160) {
      return leadClean
    }
  }
  return fullClean.slice(0, 180)
}

export function normalizeTopicTitleKey(raw: string): string {
  return stripTrailingStatusAnnotations(raw)
    .toLowerCase()
    .replace(/[`*_~[\]()（）【】「」:：,，.。!！?？/\\|·—\s-]+/g, '')
    .trim()
}

export function tokenizeForSimilarity(raw: string): Set<string> {
  const cleaned = stripTrailingStatusAnnotations(raw).toLowerCase()
  const tokens = new Set<string>()
  // ASCII words & identifiers (len >= 2)
  for (const m of cleaned.matchAll(/[a-z0-9_#]{2,}/g)) {
    tokens.add(m[0])
  }
  // CJK character bigrams for robust Chinese phrase overlap
  const cjkRuns = cleaned.match(/[\u4e00-\u9fff]+/g) ?? []
  for (const run of cjkRuns) {
    if (run.length === 1) {
      tokens.add(run)
      continue
    }
    for (let i = 0; i < run.length - 1; i++) {
      tokens.add(run.slice(i, i + 2))
    }
  }
  return tokens
}

export function computeTitleSimilarity(a: string, b: string): number {
  const setA = tokenizeForSimilarity(a)
  const setB = tokenizeForSimilarity(b)
  if (setA.size === 0 || setB.size === 0) return 0
  let overlap = 0
  for (const t of setA) {
    if (setB.has(t)) overlap++
  }
  return (2 * overlap) / (setA.size + setB.size)
}

export function matchCandidateToTopicItem(
  candidateText: string,
  items: TopicItem[],
  opts?: { codes?: string[]; excludeIds?: Set<string> },
): TopicItem | undefined {
  const candidates = opts?.excludeIds
    ? items.filter(it => !opts.excludeIds!.has(it.id))
    : items
  if (candidates.length === 0) return undefined

  const codes = opts?.codes ?? extractStructuredCodes(candidateText)
  // Pass 1: Exact structured code match (e.g. P0-2, P1-2, #7426340567)
  if (codes.length > 0) {
    const codeSet = new Set(codes.map(c => c.toUpperCase()))
    const codeMatches = candidates.filter(it => {
      const itemCodes = extractStructuredCodes(`${it.title} ${it.summary ?? ''}`)
      return itemCodes.some(ic => codeSet.has(ic.toUpperCase()))
    })
    if (codeMatches.length === 1) {
      return codeMatches[0]
    }
    if (codeMatches.length > 1) {
      let best: TopicItem | undefined
      let bestScore = -1
      for (const item of codeMatches) {
        const score = computeTitleSimilarity(candidateText, `${item.title} ${item.summary ?? ''}`)
        if (score > bestScore) {
          bestScore = score
          best = item
        }
      }
      if (best && bestScore >= 0.2) return best
    }
  }

  // Pass 2: Exact normalized title key match
  const candKey = normalizeTopicTitleKey(candidateText)
  if (candKey.length >= 4) {
    for (const item of candidates) {
      const itemKey = normalizeTopicTitleKey(item.title)
      if (itemKey && itemKey === candKey) return item
    }
  }

  // Pass 3: Strong containment or high Dice bigram/token similarity
  let best: TopicItem | undefined
  let bestScore = 0
  const candTokens = tokenizeForSimilarity(candidateText)
  for (const item of candidates) {
    const itemKey = normalizeTopicTitleKey(item.title)
    if (candKey.length >= 6 && itemKey.length >= 6) {
      const shorter = candKey.length <= itemKey.length ? candKey : itemKey
      const longer = candKey.length <= itemKey.length ? itemKey : candKey
      if (longer.includes(shorter) && shorter.length / longer.length >= 0.45) {
        const score = 0.8 + 0.2 * (shorter.length / longer.length)
        if (score > bestScore) {
          bestScore = score
          best = item
        }
        continue
      }
    }
    const itemTokens = tokenizeForSimilarity(item.title)
    if (candTokens.size === 0 || itemTokens.size === 0) continue
    let overlap = 0
    for (const t of candTokens) {
      if (itemTokens.has(t)) overlap++
    }
    const dice = (2 * overlap) / (candTokens.size + itemTokens.size)
    const minOverlap = Math.min(candTokens.size, itemTokens.size) <= 4 ? 2 : 4
    const threshold = minOverlap <= 2 ? 0.75 : 0.62
    if (overlap >= minOverlap && dice >= threshold && dice > bestScore) {
      bestScore = dice
      best = item
    }
  }
  return best
}

export function inferPriorityFromText(text: string): TopicItemPriority {
  if (/\bP0(?:-\d+)?\b|阻断|blocker|高危|严重漏洞|越权|No-Go/i.test(text)) return 'p0'
  if (/\bP2(?:-\d+)?\b|可选|低优|优化建议/i.test(text)) return 'p2'
  return 'p1'
}

export function inferKindFromText(text: string, headingHint?: string): TopicItemKind {
  const combined = `${headingHint ?? ''} ${text}`
  if (/\bP[01](?:-\d+)?\b|风险|漏洞|竞态|越权|隐患|blocker|No-Go/i.test(text)) return 'risk'
  if (/清理|下掉|删除旧|移除.*过渡|迁移后/i.test(text)) return 'cleanup'
  if (/复测|回归|验收|验证|实测/i.test(text)) return 'verification'
  if (/待确认|待拍板|是否需要|分歧/i.test(text)) return 'decision'
  if (/风险|risk/i.test(headingHint ?? '')) return 'risk'
  if (/验收|验证|verify/i.test(combined)) return 'verification'
  return 'followup'
}

export function detectExplicitStatus(
  text: string,
): { status: TopicItemStatus; explicit: boolean } | undefined {
  const trimmed = text.trim()
  if (!trimmed) return undefined
  if (PENDING_VERIFY_STATUS_RE.test(trimmed)) {
    return { status: 'pending_verify', explicit: true }
  }
  if (WAITING_STATUS_RE.test(trimmed)) {
    return { status: 'waiting', explicit: true }
  }
  if (NEEDS_CONFIRM_STATUS_RE.test(trimmed)) {
    return { status: 'needs_confirmation', explicit: true }
  }
  if (IN_PROGRESS_STATUS_RE.test(trimmed)) {
    return { status: 'in_progress', explicit: true }
  }
  if (!NEGATED_OR_OPEN_STATUS_RE.test(trimmed) && DONE_STATUS_RE.test(trimmed)) {
    return { status: 'done', explicit: true }
  }
  return undefined
}

function splitMarkdownTableRow(line: string): string[] | null {
  const trimmed = line.trim()
  if (!trimmed.includes('|')) return null
  let inner = trimmed
  if (inner.startsWith('|')) inner = inner.slice(1)
  if (inner.endsWith('|')) inner = inner.slice(0, -1)
  const cells = inner.split('|').map(c => c.trim())
  return cells.length >= 2 ? cells : null
}

function isMarkdownTableSeparator(line: string): boolean {
  const cells = splitMarkdownTableRow(line)
  if (!cells) return false
  return cells.every(c => /^:?-{2,}:?$/.test(c))
}

function buildEntryKey(title: string, codes: string[]): string {
  if (codes.length > 0) return `code:${codes[0]!.toLowerCase()}`
  return `title:${normalizeTopicTitleKey(title)}`
}

/** Keep a paragraph break where a fenced example was removed. */
export function topicProseLines(markdown: string): string[] {
  const prose: string[] = []
  let openFence = ''
  for (const line of markdown.split(/\r?\n/)) {
    const match = /^(`{3,}|~{3,})(.*)$/.exec(line.trimStart())
    const marker = match?.[1]
    const rest = match?.[2] ?? ''
    if (openFence) {
      if (marker?.startsWith(openFence) && /^[ \t]*$/.test(rest)) openFence = ''
    } else if (marker && !(marker.startsWith('`') && rest.includes('`'))) {
      openFence = marker
      prose.push('')
    } else {
      prose.push(line)
    }
  }
  return prose
}

/**
 * Deterministically parses progress & task entries from a bound Markdown brief (`BRIEF.md` / `TASK.md`):
 * 1. GFM task checkboxes (`- [x] ...`, `- [ ] ...`, `- [~] ...`)
 * 2. Markdown tables with status columns (`| P0-2 | ... | ✅ 已闭环 |`)
 * 3. Strikethrough or explicit-status bullet lines (used to reconcile existing TopicItems)
 */
export function parseBriefProgressEntries(markdown: string): ParsedBriefEntry[] {
  const lines = topicProseLines(markdown)
  const entries: ParsedBriefEntry[] = []
  const seenKeys = new Set<string>()
  let currentHeading = ''

  const pushEntry = (entry: ParsedBriefEntry) => {
    if (!entry.key || entry.key === 'title:' || entry.title.length < 3) return
    if (seenKeys.has(entry.key)) return
    seenKeys.add(entry.key)
    entries.push(entry)
  }

  for (let i = 0; i < lines.length; i++) {
    const rawLine = lines[i] ?? ''
    const trimmed = rawLine.trim()

    if (!trimmed) continue

    const headingMatch = trimmed.match(/^#{1,6}\s+(.+)$/)
    if (headingMatch?.[1]) {
      currentHeading = stripMarkdownFormatting(headingMatch[1])
      continue
    }

    // 1. GFM Task Checkboxes: `- [x] ...`, `* [ ] ...`, `1. [x] ...`
    const checkboxMatch = rawLine.match(/^\s*(?:[-*•+]|\d+[.)])\s+\[([ xX~/-])\]\s+(.+)$/)
    if (checkboxMatch) {
      const mark = checkboxMatch[1]!
      const body = checkboxMatch[2]!.trim()
      const hasStrike = /^~~.+~~/.test(body)
      const cleanTitle = extractConciseBriefTitle(body)
      const codes = extractStructuredCodes(body)
      const inlineStatus = detectExplicitStatus(body)
      const fromArchiveSection = ARCHIVE_SECTION_HEADING_RE.test(currentHeading)

      let status: TopicItemStatus
      let explicitStatusTag = false
      if (mark === 'x' || mark === 'X' || hasStrike) {
        status = 'done'
        explicitStatusTag = true
      } else if (mark === '~' || mark === '/') {
        status = inlineStatus?.status === 'pending_verify' ? 'pending_verify' : 'in_progress'
        explicitStatusTag = true
      } else if (inlineStatus) {
        status = inlineStatus.status
        explicitStatusTag = true
      } else if (/待确认|待拍板|待定/.test(currentHeading)) {
        status = 'needs_confirmation'
      } else if (/等待|后续清理|deferred/i.test(currentHeading)) {
        status = 'waiting'
      } else {
        status = 'in_progress'
      }

      pushEntry({
        key: buildEntryKey(cleanTitle, codes),
        codes,
        title: cleanTitle,
        matchText: body,
        status,
        explicitStatusTag,
        sourceKind: 'checkbox',
        priority: inferPriorityFromText(`${currentHeading} ${body}`),
        kind: inferKindFromText(body, currentHeading),
        ...(status === 'waiting' ? { waitingFor: stripMarkdownFormatting(body).slice(0, 240) } : {}),
        ...(fromArchiveSection ? { fromArchiveSection: true } : {}),
      })
      continue
    }

    // 2. Markdown tables with a status column or status cells
    if (
      trimmed.includes('|') &&
      i + 1 < lines.length &&
      isMarkdownTableSeparator(lines[i + 1] ?? '')
    ) {
      const headers = splitMarkdownTableRow(rawLine)
      if (headers) {
        const statusCol = headers.findIndex(h =>
          /^(?:状态|进度|结果|当前状态|status|state|progress)$/i.test(stripMarkdownFormatting(h)),
        )
        const codeCol = headers.findIndex(h =>
          /^(?:编号|序号|id|code|#)$/i.test(stripMarkdownFormatting(h)),
        )
        const priorityCol = headers.findIndex(h =>
          /^(?:优先级|级别|等级|priority|level|severity)$/i.test(stripMarkdownFormatting(h)),
        )
        const titleCol = headers.findIndex(h =>
          /^(?:事项|任务|风险|问题|标题|内容|描述|需求|项|item|task|risk|title|summary|description)$/i.test(
            stripMarkdownFormatting(h),
          ),
        )

        i += 2 // skip header + separator
        while (i < lines.length) {
          const rowLine = lines[i] ?? ''
          const cells = splitMarkdownTableRow(rowLine)
          if (!cells || isMarkdownTableSeparator(rowLine)) {
            i--
            break
          }
          let detected: { status: TopicItemStatus; explicit: boolean } | undefined
          let detectedCol = statusCol
          if (statusCol >= 0 && cells[statusCol]) {
            detected = detectExplicitStatus(cells[statusCol]!)
          } else {
            for (let c = 0; c < cells.length; c++) {
              const cell = cells[c]!
              if (cell.length <= 32) {
                const d = detectExplicitStatus(cell)
                if (d) {
                  detected = d
                  detectedCol = c
                  break
                }
              }
            }
          }
          if (detected) {
            const codePart = codeCol >= 0 ? stripMarkdownFormatting(cells[codeCol] ?? '') : ''
            const titlePart =
              titleCol >= 0
                ? stripMarkdownFormatting(cells[titleCol] ?? '')
                : cells
                    .filter((_, idx) => idx !== detectedCol && idx !== priorityCol && idx !== codeCol)
                    .map(stripMarkdownFormatting)
                    .filter(Boolean)
                    .join(' ')
            const combined = [codePart, titlePart].filter(Boolean).join(' ').trim()
            const cleanTitle = stripTrailingStatusAnnotations(combined).slice(0, 180)
            const codes = extractStructuredCodes(combined)
            const prioSource =
              priorityCol >= 0 ? `${cells[priorityCol] ?? ''} ${combined}` : combined
            if (cleanTitle.length >= 3) {
              pushEntry({
                key: buildEntryKey(cleanTitle, codes),
                codes,
                title: cleanTitle,
                matchText: combined,
                status: detected.status,
                explicitStatusTag: true,
                sourceKind: 'table',
                priority: inferPriorityFromText(prioSource),
                kind: inferKindFromText(combined, currentHeading),
              })
            }
          }
          i++
        }
        continue
      }
    }

    // 3. Top-level strikethrough or explicit-status bullet lines (reconcile existing items only;
    //    indented sub-bullets under a checkbox/item are detail notes, not standalone progress entries)
    const bulletMatch = rawLine.match(/^\s{0,1}(?:[-*•+]|\d+[.)])\s+(.+)$/)
    if (bulletMatch?.[1]) {
      const body = bulletMatch[1].trim()
      const hasStrike = /~~[^~]{3,}~~/.test(body)
      const explicit = hasStrike
        ? { status: 'done' as TopicItemStatus, explicit: true }
        : detectExplicitStatus(body)
      if (explicit) {
        const cleanTitle = extractConciseBriefTitle(body)
        const codes = extractStructuredCodes(body)
        if (cleanTitle.length >= 4 || codes.length > 0) {
          pushEntry({
            key: buildEntryKey(cleanTitle, codes),
            codes,
            title: cleanTitle || codes[0]!,
            matchText: body,
            status: explicit.status,
            explicitStatusTag: true,
            sourceKind: 'bullet',
            priority: inferPriorityFromText(body),
            kind: inferKindFromText(body, currentHeading),
          })
        }
      }
    }
  }

  return entries
}

export function hashBriefContent(content: string): string {
  return crypto.createHash('sha256').update(content, 'utf8').digest('hex')
}

export function buildAutoSyncSummary(opts: {
  sourceLabel: string
  completedCount: number
  reopenedCount: number
  statusChangedCount: number
  importedCount: number
  unlockedCount: number
  addedRisksCount?: number
}): string | undefined {
  const parts: string[] = []
  if (opts.completedCount > 0) parts.push(`${opts.completedCount} 项已完成`)
  if (opts.reopenedCount > 0) parts.push(`${opts.reopenedCount} 项重新打开`)
  if (opts.statusChangedCount > 0) parts.push(`${opts.statusChangedCount} 项状态更新`)
  if (opts.importedCount > 0) parts.push(`新增 ${opts.importedCount} 项清单`)
  if ((opts.addedRisksCount ?? 0) > 0) parts.push(`识别 ${opts.addedRisksCount} 项新待跟进`)
  if (opts.unlockedCount > 0) parts.push(`解锁 ${opts.unlockedCount} 项后续`)
  if (parts.length === 0) return undefined
  return `已从${opts.sourceLabel}自动同步：${parts.join('，')}`.slice(0, 240)
}

interface WatchedTopicBrief {
  topicId: string
  briefPath: string
  normalizedPath: string
  basenameLower: string
}

/**
 * Watches parent directories of active Topics' bound brief files (`BRIEF.md` / `TASK.md`)
 * so both atomic-rename editors and direct agent writes trigger instant automatic progress sync.
 */
export class TopicBriefWatcher {
  private readonly dirWatchers = new Map<string, fs.FSWatcher>()
  private readonly watchedByTopic = new Map<string, WatchedTopicBrief>()
  private readonly debounceTimers = new Map<string, ReturnType<typeof setTimeout>>()
  private stopped = false

  constructor(
    private readonly onBriefChanged: (topicId: string) => void,
    private readonly debounceMs = 180,
  ) {}

  syncWatches(targets: Array<{ topicId: string; briefPath: string }>): void {
    if (this.stopped) return
    this.watchedByTopic.clear()
    const desiredDirs = new Set<string>()
    for (const t of targets) {
      const clean = t.briefPath.trim()
      if (!clean) continue
      const dir = path.dirname(clean)
      const normalizedPath = clean.replace(/\\/g, '/').replace(/\/+/g, '/')
      this.watchedByTopic.set(t.topicId, {
        topicId: t.topicId,
        briefPath: clean,
        normalizedPath,
        basenameLower: path.basename(clean).toLowerCase(),
      })
      desiredDirs.add(dir)
    }

    // Close watchers for directories no longer referenced
    for (const [dir, watcher] of this.dirWatchers) {
      if (!desiredDirs.has(dir)) {
        try {
          watcher.close()
        } catch {
          // ignore
        }
        this.dirWatchers.delete(dir)
      }
    }

    // Open watchers for newly referenced directories
    for (const dir of desiredDirs) {
      if (this.dirWatchers.has(dir)) continue
      try {
        const watcher = fs.watch(dir, { persistent: false }, (_eventType, filename) => {
          if (this.stopped) return
          const changedName = filename ? String(filename).toLowerCase() : undefined
          for (const entry of this.watchedByTopic.values()) {
            if (path.dirname(entry.briefPath) !== dir) continue
            if (!changedName || changedName === entry.basenameLower) {
              this.scheduleTrigger(entry.topicId, this.debounceMs)
            }
          }
        })
        watcher.on('error', () => {
          try {
            watcher.close()
          } catch {
            // ignore
          }
          this.dirWatchers.delete(dir)
        })
        this.dirWatchers.set(dir, watcher)
      } catch {
        // Directory unreadable or missing; stat-on-read fallback still handles reconciliation
      }
    }
  }

  /**
   * Immediately schedules a fast sync when a tool edit touches a watched brief file,
   * eliminating OS file-watcher latency during live agent turns.
   */
  notifyFileTouched(filePath: string, sessionCwd?: string): void {
    if (this.stopped || !filePath.trim()) return
    const raw = filePath.trim()
    const resolved = path.isAbsolute(raw)
      ? raw
      : sessionCwd?.trim()
        ? path.resolve(sessionCwd.trim(), raw)
        : raw
    const norm = resolved.replace(/\\/g, '/').replace(/\/+/g, '/')
    const normLower = norm.toLowerCase()
    const isAbs = path.isAbsolute(resolved)
    const baseLower = path.basename(norm).toLowerCase()
    for (const entry of this.watchedByTopic.values()) {
      const entryLower = entry.normalizedPath.toLowerCase()
      const matched = isAbs
        ? entryLower === normLower
        : entryLower.endsWith(`/${normLower}`) || entry.basenameLower === baseLower
      if (matched) {
        this.scheduleTrigger(entry.topicId, 40)
      }
    }
  }

  private scheduleTrigger(topicId: string, delayMs: number): void {
    const prev = this.debounceTimers.get(topicId)
    if (prev) clearTimeout(prev)
    const timer = setTimeout(() => {
      this.debounceTimers.delete(topicId)
      if (!this.stopped) {
        this.onBriefChanged(topicId)
      }
    }, delayMs)
    timer.unref()
    this.debounceTimers.set(topicId, timer)
  }

  stop(): void {
    this.stopped = true
    for (const timer of this.debounceTimers.values()) {
      clearTimeout(timer)
    }
    this.debounceTimers.clear()
    for (const watcher of this.dirWatchers.values()) {
      try {
        watcher.close()
      } catch {
        // ignore
      }
    }
    this.dirWatchers.clear()
    this.watchedByTopic.clear()
  }
}
