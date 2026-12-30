import type {
  AgentEvent,
  PlanEntry,
  SessionMeta,
  TopicEvidenceRef,
  TopicItem,
  TopicItemInput,
  TopicItemStatus,
  WireApi,
} from '@lework/protocol'
import {
  normalizeBaseUrlForAnthropic,
  normalizeBaseUrlForOpenAi,
} from '../registry/provider-adapters.ts'
import type { HttpTitleModelCandidate } from './session-title.ts'
import {
  DONE_STATUS_RE,
  extractStructuredCodes,
  IN_PROGRESS_STATUS_RE,
  matchCandidateToTopicItem,
  NEGATED_OR_OPEN_STATUS_RE,
  PENDING_VERIFY_STATUS_RE,
  stripMarkdownFormatting,
} from './topic-brief-sync.ts'
import type { PersistedTopicRecord, TopicStore } from './topic-store.ts'

export interface DeterministicTurnSyncAnalysis {
  itemUpdates: Array<{
    id: string
    status: TopicItemStatus
    expectedUpdatedAt: number
    evidence: TopicEvidenceRef
  }>
  newItems: Array<TopicItemInput & { dedupeCodes?: string[] }>
}

interface TurnSlice {
  lastSeq: number
  userText: string
  assistantText: string
  assistantSeq?: number
  assistantTs: number
  planEntries: PlanEntry[]
  editedFiles: string[]
}

function splitTopLevelByDelimiters(text: string, delimiters: Set<string>): string[] {
  const parts: string[] = []
  let depth = 0
  let cur = ''
  for (const ch of text) {
    if (ch === '(' || ch === '（' || ch === '[' || ch === '【') {
      depth++
      cur += ch
    } else if (ch === ')' || ch === '）' || ch === ']' || ch === '】') {
      if (depth > 0) depth--
      cur += ch
    } else if (depth === 0 && delimiters.has(ch)) {
      if (cur.trim()) parts.push(cur.trim())
      cur = ''
    } else {
      cur += ch
    }
  }
  if (cur.trim()) parts.push(cur.trim())
  return parts
}

function hasStatusPredicate(text: string): boolean {
  return (
    DONE_STATUS_RE.test(text) ||
    NEGATED_OR_OPEN_STATUS_RE.test(text) ||
    PENDING_VERIFY_STATUS_RE.test(text) ||
    IN_PROGRESS_STATUS_RE.test(text)
  )
}

/**
 * Splits a line into semantically independent clauses outside parentheses:
 * always splits on sentence/semicolon boundaries, and splits on top-level commas only
 * when they separate independent predicates (so "P0-2, P1-2 已修复" stays together while
 * "已修复 P1-2 并通过单测，P1-1 尚未开始" cleanly isolates P1-2 from P1-1's negation).
 */
function splitSemanticClauses(line: string): string[] {
  const sentenceParts = splitTopLevelByDelimiters(line, new Set(['；', ';', '。']))
  const out: string[] = []
  for (const part of sentenceParts) {
    const commaParts = splitTopLevelByDelimiters(part, new Set(['，', ',']))
    if (commaParts.length <= 1) {
      if (part.trim().length >= 4) out.push(part.trim())
      continue
    }
    let acc = commaParts[0]!
    for (let i = 1; i < commaParts.length; i++) {
      const next = commaParts[i]!
      const startsContrast = /^(?:但|但是|不过|然而|只是|而|另外|其余|剩余|however\b|but\b|yet\b|whereas\b)/i.test(
        next,
      )
      const independentPredicates =
        startsContrast || (hasStatusPredicate(acc) && (hasStatusPredicate(next) || extractStructuredCodes(next).length > 0))
      if (independentPredicates) {
        if (acc.trim().length >= 4) out.push(acc.trim())
        acc = next
      } else {
        acc = `${acc}，${next}`
      }
    }
    if (acc.trim().length >= 4) out.push(acc.trim())
  }
  return out
}

const PROGRESS_RECONCILE_SYSTEM_PROMPT = `你是 Lework 专题进度自动同步引擎。
给定一个专题当前的未闭环「待跟进事项」列表，以及刚刚完成的一轮对话（用户提问、助手回复、计划步骤、修改文件），请严格判断哪些已有事项在这轮对话中**明确**推进了状态。

严格规则：
1. 仅输出合法 JSON，格式：{"itemUpdates":[{"id":"已有事项ID","status":"done|pending_verify|in_progress","reason":"不超过30字的客观依据"}]}
2. 只能使用给定列表中存在的 id；禁止编造 id。
3. 只有在对话明确确认该事项已完成/已修复/已闭环/已合入/已迁移/已验证时，才能返回 "done"。
4. 如果只是讨论、规划、列为"剩余/后续/待修复/未完成"或提问确认，绝不能返回 "done"！
5. 如果代码已修改但明确写明"待验收/待复测/待上线验证"，返回 "pending_verify"。
6. 如果没有任何事项明确状态变化，必须输出 {"itemUpdates":[]}。`

function extractLatestTurnSlice(events: AgentEvent[]): TurnSlice | null {
  if (events.length === 0) return null
  let startIdx = 0
  for (let i = events.length - 1; i >= 0; i--) {
    if (events[i]?.type === 'message.user') {
      startIdx = i
      break
    }
  }

  let userText = ''
  const finalByMsgId = new Map<string, { text: string; seq: number; ts: number }>()
  const fallbackByMsgId = new Map<string, { text: string; seq: number; ts: number }>()
  let planEntries: PlanEntry[] = []
  const editedFiles = new Set<string>()
  let lastSeq = -1
  let lastTs = Date.now()

  for (let i = startIdx; i < events.length; i++) {
    const ev = events[i]!
    if (ev.seq > lastSeq) lastSeq = ev.seq
    lastTs = ev.ts
    if (ev.type === 'message.user') {
      userText = ev.text
    } else if (ev.type === 'message.assistant.delta') {
      const targetMap = ev.phase === 'commentary' ? fallbackByMsgId : finalByMsgId
      const prev = targetMap.get(ev.messageId)
      targetMap.set(ev.messageId, {
        text: (prev?.text ?? '') + ev.text,
        seq: ev.seq,
        ts: ev.ts,
      })
    } else if (ev.type === 'plan.updated') {
      planEntries = ev.entries
    } else if (ev.type === 'tool.call') {
      if (ev.kind === 'edit' || ev.kind === 'delete' || ev.kind === 'move') {
        for (const loc of ev.locations ?? []) {
          if (loc.trim()) editedFiles.add(loc.trim())
        }
      }
    }
  }

  const chosenMap = finalByMsgId.size > 0 ? finalByMsgId : fallbackByMsgId
  const assistantParts = [...chosenMap.values()]
  const assistantText = assistantParts.map(p => p.text).join('\n').trim()
  const lastAssistant = assistantParts.at(-1)

  if (!assistantText && planEntries.length === 0 && editedFiles.size === 0) {
    return null
  }

  return {
    lastSeq,
    userText: userText.trim(),
    assistantText,
    assistantSeq: lastAssistant?.seq,
    assistantTs: lastAssistant?.ts ?? lastTs,
    planEntries,
    editedFiles: [...editedFiles].slice(0, 16),
  }
}

function stripFencedCodeBlocks(text: string): string {
  const lines = text.split(/\r?\n/)
  const kept: string[] = []
  let inFence = false
  let fenceChar = ''
  for (const line of lines) {
    const trimmed = line.trim()
    const m = trimmed.match(/^(`{3,}|~{3,})/)
    if (m) {
      const ch = m[1]![0]!
      if (!inFence) {
        inFence = true
        fenceChar = ch
      } else if (ch === fenceChar) {
        inFence = false
        fenceChar = ''
      }
      continue
    }
    if (!inFence) kept.push(line)
  }
  return kept.join('\n')
}

function statusRank(status: TopicItemStatus): number {
  switch (status) {
    case 'needs_confirmation':
      return 0
    case 'waiting':
      return 0
    case 'in_progress':
      return 1
    case 'pending_verify':
      return 2
    case 'done':
      return 3
  }
}

/**
 * Deterministically inspects a newly completed turn (assistant reply + plan steps) to:
 * 1. Advance existing open `TopicItem`s when explicit, un-negated completion/verification evidence appears.
 * 2. Capture newly discovered structured P0/P1 risk bullets (deduped & same-origin merged on apply).
 */
export function analyzeCompletedTurnForTopic(
  topic: PersistedTopicRecord,
  sessionMeta: SessionMeta,
  events: AgentEvent[],
): DeterministicTurnSyncAnalysis {
  const slice = extractLatestTurnSlice(events)
  if (!slice) return { itemUpdates: [], newItems: [] }

  const openItems = topic.items.filter(it => it.status !== 'done')
  const updatesById = new Map<
    string,
    { id: string; status: TopicItemStatus; expectedUpdatedAt: number; evidence: TopicEvidenceRef }
  >()
  const newItems: Array<TopicItemInput & { dedupeCodes?: string[] }> = []

  const makeEvidence = (note: string): TopicEvidenceRef => ({
    sessionId: sessionMeta.id,
    sessionTitle: sessionMeta.title,
    ...(slice.assistantSeq !== undefined && slice.assistantSeq >= 0
      ? { messageSeq: slice.assistantSeq }
      : {}),
    ts: slice.assistantTs,
    note: note.slice(0, 280),
  })

  const proposeUpdate = (item: TopicItem, nextStatus: TopicItemStatus, note: string) => {
    if (item.status === 'done' || item.status === nextStatus) return
    if (statusRank(nextStatus) < statusRank(item.status)) return
    const existing = updatesById.get(item.id)
    if (existing && statusRank(existing.status) >= statusRank(nextStatus)) return
    updatesById.set(item.id, {
      id: item.id,
      status: nextStatus,
      expectedUpdatedAt: item.updatedAt,
      evidence: makeEvidence(note),
    })
  }

  // 1. Completed plan entries strongly matching an existing open TopicItem
  for (const entry of slice.planEntries) {
    if (entry.status !== 'completed') continue
    const clean = stripMarkdownFormatting(entry.content)
    if (clean.length < 4) continue
    if (NEGATED_OR_OPEN_STATUS_RE.test(clean)) continue
    const matched = matchCandidateToTopicItem(clean, openItems)
    if (!matched) continue
    const nextStatus: TopicItemStatus = PENDING_VERIFY_STATUS_RE.test(clean)
      ? 'pending_verify'
      : 'done'
    proposeUpdate(matched, nextStatus, `自动同步：计划步骤已完成（${clean.slice(0, 80)}）`)
  }

  // 2. Assistant reply lines & contrast-isolated clauses
  const prose = stripFencedCodeBlocks(slice.assistantText)
  const lines = prose.split(/\r?\n/)
  const DONE_LIST_HEADER_RE =
    /^(?:#{1,4}\s+)?(?:本次|本轮|刚刚|目前|当前)?(?:已|全部|均已)?(?:完成|闭环|修复|解决|合入|合并|迁移|收口)(?:了)?(?:以下|如下|的)?[^。？?]{0,36}[:：]\s*$/
  const SUGGESTION_OR_QUESTION_RE = /(?:可以|建议|如果|需要|能否|是否|应该|计划|准备)/
  let inDoneListBlock = false

  for (const rawLine of lines) {
    const trimmed = rawLine.trim()
    if (!trimmed) {
      inDoneListBlock = false
      continue
    }
    if (trimmed.length < 4) continue

    const isStructuredBullet = /^(?:[-*•+]|\d+[.)])\s+/.test(trimmed)
    if (!isStructuredBullet) {
      const cleanHeader = stripMarkdownFormatting(trimmed)
      inDoneListBlock =
        DONE_LIST_HEADER_RE.test(cleanHeader) &&
        !NEGATED_OR_OPEN_STATUS_RE.test(cleanHeader) &&
        !SUGGESTION_OR_QUESTION_RE.test(cleanHeader)
    }

    const clauses = splitSemanticClauses(trimmed)

    for (const clause of clauses) {
      if (openItems.length > 0) {
        const isNegated = NEGATED_OR_OPEN_STATUS_RE.test(clause)
        const isUncheckedBox = /^(?:[-*•+]|\d+[.)])\s+\[\s\]/.test(clause)
        const isPendingVerify = !isNegated && PENDING_VERIFY_STATUS_RE.test(clause)
        const isDone =
          !isNegated &&
          !isUncheckedBox &&
          !isPendingVerify &&
          (DONE_STATUS_RE.test(clause) || (inDoneListBlock && isStructuredBullet))
        const isInProgress =
          !isNegated &&
          !isDone &&
          !isPendingVerify &&
          IN_PROGRESS_STATUS_RE.test(clause) &&
          !/[?？]$/.test(clause)

        if (isDone || isPendingVerify || isInProgress) {
          const targetStatus: TopicItemStatus = isDone
            ? 'done'
            : isPendingVerify
              ? 'pending_verify'
              : 'in_progress'
          const notePrefix = isDone
            ? '自动同步：会话确认已闭环'
            : isPendingVerify
              ? '自动同步：会话标记待验收'
              : '自动同步：会话推进为进行中'

          // First match each explicit structured code mentioned in this clause independently
          const codes = extractStructuredCodes(clause)
          const matchedIdsInClause = new Set<string>()
          for (const code of codes) {
            const matched = matchCandidateToTopicItem(clause, openItems, {
              codes: [code],
              excludeIds: matchedIdsInClause,
            })
            if (matched) {
              matchedIdsInClause.add(matched.id)
              proposeUpdate(matched, targetStatus, `${notePrefix}（${stripMarkdownFormatting(clause).slice(0, 80)}）`)
            }
          }

          // Then try phrase/title matching for items without structured codes
          if (matchedIdsInClause.size === 0) {
            const matched = matchCandidateToTopicItem(clause, openItems, { codes: [] })
            if (matched) {
              proposeUpdate(matched, targetStatus, `${notePrefix}（${stripMarkdownFormatting(clause).slice(0, 80)}）`)
            }
          }
        }
      }
    }
  }

  return {
    itemUpdates: [...updatesById.values()],
    newItems,
  }
}

function orderedWireApis(candidate: HttpTitleModelCandidate): WireApi[] {
  const supported = candidate.wireApis.filter(
    (w): w is WireApi =>
      w === 'openai-chat' || w === 'openai-responses' || w === 'anthropic-messages',
  )
  if (supported.length <= 1) return supported
  if (/^claude-/i.test(candidate.modelId) && supported.includes('anthropic-messages')) {
    return ['anthropic-messages', ...supported.filter(w => w !== 'anthropic-messages')]
  }
  if (supported.includes('openai-chat')) {
    return ['openai-chat', ...supported.filter(w => w !== 'openai-chat')]
  }
  return supported
}

async function callReconcileHttpWireApi(
  wireApi: WireApi,
  candidate: HttpTitleModelCandidate,
  userMessage: string,
  signal: AbortSignal,
  fetchFn: typeof fetch,
): Promise<string | undefined> {
  if (wireApi === 'anthropic-messages') {
    const res = await fetchFn(`${normalizeBaseUrlForAnthropic(candidate.baseUrl)}/v1/messages`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        'anthropic-version': '2023-06-01',
        ...(candidate.apiKey
          ? { 'x-api-key': candidate.apiKey, authorization: `Bearer ${candidate.apiKey}` }
          : {}),
      },
      body: JSON.stringify({
        model: candidate.modelId,
        max_tokens: 512,
        temperature: 0,
        system: PROGRESS_RECONCILE_SYSTEM_PROMPT,
        messages: [{ role: 'user', content: userMessage }],
      }),
      signal,
    })
    if (!res.ok) return undefined
    const data = (await res.json()) as { content?: Array<{ type?: string; text?: string }> }
    return (data.content ?? [])
      .filter(b => b.type === 'text' && typeof b.text === 'string')
      .map(b => b.text)
      .join('\n')
  }

  if (wireApi === 'openai-responses') {
    const res = await fetchFn(`${normalizeBaseUrlForOpenAi(candidate.baseUrl)}/responses`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(candidate.apiKey ? { authorization: `Bearer ${candidate.apiKey}` } : {}),
      },
      body: JSON.stringify({
        model: candidate.modelId,
        instructions: PROGRESS_RECONCILE_SYSTEM_PROMPT,
        input: userMessage,
        max_output_tokens: 512,
      }),
      signal,
    })
    if (!res.ok) return undefined
    const data = (await res.json()) as {
      output_text?: string
      output?: Array<{ content?: Array<{ type?: string; text?: string }> }>
    }
    return (
      data.output_text ??
      (data.output ?? [])
        .flatMap(o => o.content ?? [])
        .filter(c => typeof c.text === 'string')
        .map(c => c.text)
        .join('\n')
    )
  }

  if (wireApi === 'openai-chat') {
    const res = await fetchFn(`${normalizeBaseUrlForOpenAi(candidate.baseUrl)}/chat/completions`, {
      method: 'POST',
      headers: {
        'content-type': 'application/json',
        ...(candidate.apiKey ? { authorization: `Bearer ${candidate.apiKey}` } : {}),
      },
      body: JSON.stringify({
        model: candidate.modelId,
        stream: false,
        temperature: 0,
        max_tokens: 512,
        messages: [
          { role: 'system', content: PROGRESS_RECONCILE_SYSTEM_PROMPT },
          { role: 'user', content: userMessage },
        ],
      }),
      signal,
    })
    if (!res.ok) return undefined
    const data = (await res.json()) as {
      choices?: Array<{ message?: { content?: string } }>
    }
    return data.choices?.[0]?.message?.content
  }

  return undefined
}

export function parseLlmReconcileResponse(
  rawText: string,
  openItems: TopicItem[],
): Array<{ id: string; status: TopicItemStatus; reason: string; expectedUpdatedAt: number }> {
  const trimmed = rawText.trim()
  if (!trimmed) return []
  const unwrapped = trimmed
    .replace(/^```(?:json)?\s*/i, '')
    .replace(/\s*```$/i, '')
    .trim()
  const jsonStart = unwrapped.indexOf('{')
  const jsonEnd = unwrapped.lastIndexOf('}')
  if (jsonStart < 0 || jsonEnd <= jsonStart) return []

  let parsed: unknown
  try {
    parsed = JSON.parse(unwrapped.slice(jsonStart, jsonEnd + 1))
  } catch {
    return []
  }
  if (!parsed || typeof parsed !== 'object') return []
  const rawUpdates = (parsed as { itemUpdates?: unknown }).itemUpdates
  if (!Array.isArray(rawUpdates)) return []

  const openById = new Map(openItems.map(it => [it.id, it]))
  const allowedStatuses = new Set<TopicItemStatus>(['in_progress', 'pending_verify', 'done'])
  const out: Array<{ id: string; status: TopicItemStatus; reason: string; expectedUpdatedAt: number }> = []
  const seen = new Set<string>()

  for (const entry of rawUpdates) {
    if (!entry || typeof entry !== 'object') continue
    const obj = entry as Record<string, unknown>
    const id = typeof obj.id === 'string' ? obj.id.trim() : ''
    const status = typeof obj.status === 'string' ? (obj.status.trim() as TopicItemStatus) : undefined
    const reason = typeof obj.reason === 'string' ? obj.reason.trim().slice(0, 120) : ''
    if (!id || !status || !allowedStatuses.has(status) || seen.has(id)) continue
    const target = openById.get(id)
    if (!target) continue
    if (statusRank(status) <= statusRank(target.status)) continue
    seen.add(id)
    out.push({
      id,
      status,
      reason: reason || '会话语义确认进度推进',
      expectedUpdatedAt: target.updatedAt,
    })
  }
  return out
}

function excerptAssistantForReconcile(text: string, maxChars = 2800): string {
  const trimmed = text.trim()
  if (trimmed.length <= maxChars) return trimmed
  // Multi-step tool turns put progress chatter at the start and final verdicts at the end.
  const headLen = 400
  const separator = '\n…（中间过程略）…\n'
  const tailLen = Math.max(400, maxChars - headLen - separator.length)
  return `${trimmed.slice(0, headLen)}${separator}${trimmed.slice(-tailLen)}`
}

export interface TopicAutoSyncCoordinatorDeps {
  topicStore: TopicStore
  getAllowedRoots: () => string[]
  getSessionContext: (sessionId: string) => { meta: SessionMeta; events: AgentEvent[] } | null
  resolveHttpModelCandidate?: () => HttpTitleModelCandidate | undefined
  onTopicChanged: (topicId: string) => void
  fetchFn?: typeof fetch
  llmTimeoutMs?: number
}

/**
 * Coordinates fully automatic Topic progress synchronization:
 * 1. Instant BRIEF.md reconciliation (on watcher events, tool edits, or turn completion).
 * 2. Instant deterministic post-turn progress reconciliation (plan completion + explicit reply signals).
 * 3. Optional background lightweight HTTP LLM semantic reconciliation when open items remain.
 */
export class TopicAutoSyncCoordinator {
  private readonly lastReconciledSeqBySession = new Map<string, number>()
  private readonly inFlightLlmByTopic = new Set<string>()
  private readonly pendingLlmSessionByTopic = new Map<string, string>()
  private readonly abortControllers = new Set<AbortController>()
  private stopped = false

  constructor(private readonly deps: TopicAutoSyncCoordinatorDeps) {}

  reconcileBriefNow(topicId: string): boolean {
    if (this.stopped) return false
    const res = this.deps.topicStore.reconcileBrief(topicId, this.deps.getAllowedRoots())
    if (res.changed || res.briefContentChanged) {
      this.deps.onTopicChanged(topicId)
      return true
    }
    return false
  }

  onSessionTurnDone(topicId: string, sessionId: string): void {
    if (this.stopped || !topicId.trim() || !sessionId.trim()) return

    // Step 1: Always sync BRIEF.md first in case the turn modified it
    const briefRes = this.deps.topicStore.reconcileBrief(topicId, this.deps.getAllowedRoots())
    let anyBroadcastNeeded = briefRes.changed || briefRes.briefContentChanged

    const ctx = this.deps.getSessionContext(sessionId)
    if (!ctx) {
      if (anyBroadcastNeeded) this.deps.onTopicChanged(topicId)
      return
    }

    const slice = extractLatestTurnSlice(ctx.events)
    if (!slice) {
      if (anyBroadcastNeeded) this.deps.onTopicChanged(topicId)
      return
    }

    const prevSeq = this.lastReconciledSeqBySession.get(sessionId) ?? -1
    if (slice.lastSeq <= prevSeq) {
      if (anyBroadcastNeeded) this.deps.onTopicChanged(topicId)
      return
    }
    this.lastReconciledSeqBySession.set(sessionId, slice.lastSeq)

    const topic = this.deps.topicStore.getRecord(topicId)
    if (!topic || topic.status !== 'active') {
      if (anyBroadcastNeeded) this.deps.onTopicChanged(topicId)
      return
    }

    // Step 2: Deterministic fast-path analysis (0ms, zero cost)
    const analysis = analyzeCompletedTurnForTopic(topic, ctx.meta, ctx.events)
    if (analysis.itemUpdates.length > 0 || analysis.newItems.length > 0) {
      const applied = this.deps.topicStore.applyAutoProgressUpdates(topicId, {
        sourceLabel: `会话「${ctx.meta.title.slice(0, 24)}」`,
        itemUpdates: analysis.itemUpdates,
        newItems: analysis.newItems,
      })
      if (applied.changed) {
        anyBroadcastNeeded = true
      }
    }

    if (anyBroadcastNeeded) {
      this.deps.onTopicChanged(topicId)
    }

    // Step 3: Optional lightweight async HTTP LLM verification for subtle natural-language progress
    const refreshed = this.deps.topicStore.getRecord(topicId)
    const remainingOpen = refreshed?.items.filter(it => it.status !== 'done') ?? []
    const isSubstantive = slice.assistantText.length >= 20 || slice.editedFiles.length > 0
    if (remainingOpen.length > 0 && isSubstantive) {
      this.scheduleLlmReconcile(topicId, sessionId)
    }
  }

  private scheduleLlmReconcile(topicId: string, sessionId: string): void {
    if (this.stopped) return
    const candidate = this.deps.resolveHttpModelCandidate?.()
    if (!candidate) return

    if (this.inFlightLlmByTopic.has(topicId)) {
      this.pendingLlmSessionByTopic.set(topicId, sessionId)
      return
    }

    this.inFlightLlmByTopic.add(topicId)
    void this.runLlmReconcile(topicId, sessionId, candidate).finally(() => {
      this.inFlightLlmByTopic.delete(topicId)
      const trailingSession = this.pendingLlmSessionByTopic.get(topicId)
      if (trailingSession && !this.stopped) {
        this.pendingLlmSessionByTopic.delete(topicId)
        this.scheduleLlmReconcile(topicId, trailingSession)
      }
    })
  }

  private async runLlmReconcile(
    topicId: string,
    sessionId: string,
    candidate: HttpTitleModelCandidate,
  ): Promise<void> {
    const topic = this.deps.topicStore.getRecord(topicId)
    const ctx = this.deps.getSessionContext(sessionId)
    if (!topic || topic.status !== 'active' || !ctx) return

    const openItems = topic.items.filter(it => it.status !== 'done').slice(0, 24)
    if (openItems.length === 0) return

    const slice = extractLatestTurnSlice(ctx.events)
    if (!slice) return

    const promptParts: string[] = [
      `专题：${topic.title}${topic.goal ? `（目标：${topic.goal}）` : ''}`,
      '当前未闭环待跟进事项：',
      openItems
        .map(
          it =>
            `- id=${it.id} | status=${it.status} | priority=${it.priority} | title=${it.title}${
              it.summary ? ` | summary=${it.summary.slice(0, 120)}` : ''
            }`,
        )
        .join('\n'),
    ]
    if (slice.userText) {
      promptParts.push(`本轮用户输入：\n${slice.userText.slice(0, 600)}`)
    }
    if (slice.planEntries.length > 0) {
      promptParts.push(
        `本轮计划步骤：\n${slice.planEntries
          .slice(0, 12)
          .map(e => `- [${e.status}] ${e.content}`)
          .join('\n')}`,
      )
    }
    if (slice.editedFiles.length > 0) {
      promptParts.push(`本轮修改文件：${slice.editedFiles.join(', ')}`)
    }
    if (slice.assistantText) {
      promptParts.push(`本轮助手回复：\n${excerptAssistantForReconcile(slice.assistantText, 2800)}`)
    }

    const userMessage = promptParts.join('\n\n')
    const ctl = new AbortController()
    this.abortControllers.add(ctl)
    const timeout = setTimeout(() => ctl.abort(), this.deps.llmTimeoutMs ?? 12_000)
    timeout.unref()

    try {
      const fetchFn = this.deps.fetchFn ?? fetch
      let rawResponse: string | undefined
      for (const wireApi of orderedWireApis(candidate)) {
        try {
          rawResponse = await callReconcileHttpWireApi(wireApi, candidate, userMessage, ctl.signal, fetchFn)
          if (rawResponse?.trim()) break
        } catch {
          if (ctl.signal.aborted) break
        }
      }
      if (!rawResponse || this.stopped) return

      const parsed = parseLlmReconcileResponse(rawResponse, openItems)
      if (parsed.length === 0) return

      const applied = this.deps.topicStore.applyAutoProgressUpdates(topicId, {
        sourceLabel: `会话「${ctx.meta.title.slice(0, 24)}」`,
        itemUpdates: parsed.map(u => ({
          id: u.id,
          status: u.status,
          expectedUpdatedAt: u.expectedUpdatedAt,
          evidence: {
            sessionId: ctx.meta.id,
            sessionTitle: ctx.meta.title,
            ...(slice.assistantSeq !== undefined && slice.assistantSeq >= 0
              ? { messageSeq: slice.assistantSeq }
              : {}),
            ts: slice.assistantTs,
            note: `自动语义同步：${u.reason}`,
          },
        })),
      })
      if (applied.changed) {
        this.deps.onTopicChanged(topicId)
      }
    } finally {
      clearTimeout(timeout)
      this.abortControllers.delete(ctl)
    }
  }

  stop(): void {
    this.stopped = true
    this.pendingLlmSessionByTopic.clear()
    for (const ctl of this.abortControllers) {
      try {
        ctl.abort()
      } catch {
        // ignore
      }
    }
    this.abortControllers.clear()
  }
}
