import crypto from 'node:crypto'
import { spawn } from 'node:child_process'
import os from 'node:os'
import path from 'node:path'
import type {
  AgentEvent,
  ArtifactInfo,
  PlanEntry,
  SessionForkMemorySource,
  SessionForkOrigin,
  SessionForkStrategy,
  SessionMeta,
  WireApi,
} from '@lework/protocol'
import { augmentedPathEnv } from '../platform/index.ts'
import {
  mergeSessionEnv,
  normalizeBaseUrlForAnthropic,
  normalizeBaseUrlForOpenAi,
} from '../registry/provider-adapters.ts'
import { parseStagedImagePromptHeader } from './attachment-store.ts'
import { extractIndexableMessages } from './search-index.ts'
import {
  sanitizeSessionTitle,
  type ClaudeCliTitleExecutor,
  type HttpTitleModelCandidate,
  type ResolvedTitleModelCandidate,
} from './session-title.ts'

export const FORK_MEMORY_TOOL_CALL_PREFIX = 'fork_memory_'

const MAX_SOURCE_DIALOGUE_CHARS = 36_000
const MAX_COMPRESSED_MEMORY_CHARS = 12_000
const MAX_TOUCHED_FILES = 20
const MAX_TOOL_OUTCOMES = 6
const MAX_ERRORS = 4
const MAX_ARTIFACTS = 5

const INHERITED_MEMORY_TAG_RE =
  /<inherited_session_memory\b[^>]*>[\s\S]*?<\/inherited_session_memory>\s*(?:以上是从原会话压缩继承的上下文记忆[\s\S]*?当前用户请求：\s*)?/g

export interface ForkMemoryDialogueMessage {
  seq: number
  role: 'user' | 'assistant'
  ts: number
  text: string
}

export interface ForkMemoryToolOutcome {
  title: string
  status: string
  locations: string[]
  outputSnippet?: string
}

export interface ForkMemorySnapshot {
  sessionId: string
  title: string
  engineId: string
  cwd: string
  worktreeBranch?: string
  messages: ForkMemoryDialogueMessage[]
  sourceMessageCount: number
  sourceCharCount: number
  priorInheritedMemory?: string
  touchedFiles: string[]
  editedFiles: string[]
  planEntries: PlanEntry[]
  recentToolOutcomes: ForkMemoryToolOutcome[]
  errors: string[]
  artifacts: Array<{ title: string; kind: string; summary?: string }>
}

export interface CompressedForkMemoryResult {
  memory: string
  source: SessionForkMemorySource
  modelLabel?: string
}

export interface ForkMemoryCardMeta {
  parentSessionId: string
  parentTitle?: string
  parentEngineId?: string
  targetEngineId?: string
  strategy: SessionForkStrategy
  focus?: string
  source?: SessionForkMemorySource
  modelLabel?: string
  sourceMessageCount?: number
  sourceCharCount?: number
  compressedCharCount?: number
  compressedAt?: number
  touchedFiles?: string[]
}

function normalizeDisplayPath(raw: string, cwd: string): string | null {
  const cleaned = raw.trim().replace(/^['"`]|['"`]$/g, '')
  if (!cleaned || cleaned.length > 512) return null
  if (cleaned.includes('\0') || cleaned.includes('\n')) return null
  if (/^https?:\/\//i.test(cleaned)) return null

  const normalizedCwd = cwd.trim().replace(/\\/g, '/').replace(/\/+$/, '')
  const normalizedPath = cleaned.replace(/\\/g, '/')

  if (normalizedCwd && (normalizedPath === normalizedCwd || normalizedPath.startsWith(`${normalizedCwd}/`))) {
    const rel = normalizedPath.slice(normalizedCwd.length).replace(/^\/+/, '')
    return rel || null
  }
  if (!path.posix.isAbsolute(normalizedPath)) {
    const rel = normalizedPath.replace(/^\.\//, '')
    if (!rel || rel.startsWith('..')) return null
    return rel
  }
  // Never leak host absolute paths outside the session workspace; keep only the trailing 2 segments.
  const parts = normalizedPath.split('/').filter(Boolean)
  if (parts.length === 0) return null
  return parts.slice(-2).join('/')
}

function extractPathsFromToolInput(rawInput: string | undefined): string[] {
  if (!rawInput) return []
  const trimmed = rawInput.trim()
  if (!trimmed.startsWith('{') || trimmed.length > 16_000) return []
  try {
    const parsed = JSON.parse(trimmed) as Record<string, unknown>
    const out: string[] = []
    for (const key of ['path', 'file_path', 'filePath', 'TargetFile', 'AbsolutePath', 'SearchPath', 'DirectoryPath']) {
      const val = parsed[key]
      if (typeof val === 'string' && val.trim()) out.push(val.trim())
    }
    for (const key of ['paths', 'files', 'TargetFiles']) {
      const val = parsed[key]
      if (Array.isArray(val)) {
        for (const item of val) {
          if (typeof item === 'string' && item.trim()) out.push(item.trim())
        }
      }
    }
    return out
  } catch {
    return []
  }
}

function cleanUserPromptForMemory(raw: string): string {
  let text = parseStagedImagePromptHeader(raw, false).cleanText
  text = text.replace(INHERITED_MEMORY_TAG_RE, '')
  const reqMatch = text.match(/<USER_REQUEST>\s*([\s\S]*?)\s*<\/USER_REQUEST>/)
  if (reqMatch?.[1]) {
    text = reqMatch[1]
  }
  text = text.replace(/<ADDITIONAL_METADATA>[\s\S]*?<\/ADDITIONAL_METADATA>/g, '')
  return text.trim()
}

function extractDialogueMessages(events: AgentEvent[]): ForkMemoryDialogueMessage[] {
  // Prefer final/partial assistant messages over transient commentary when both exist in the same turn.
  const hasFinalByMessageId = new Set<string>()
  for (const ev of events) {
    if (ev.type === 'message.assistant.delta' && ev.phase !== 'commentary' && ev.text.trim()) {
      hasFinalByMessageId.add(ev.messageId)
    }
  }

  const filtered = events.filter(ev => {
    if (ev.type === 'message.user') return true
    if (ev.type === 'message.assistant.delta') {
      if (ev.phase === 'commentary' && hasFinalByMessageId.has(ev.messageId)) return false
      return true
    }
    return false
  })

  const rawMessages = extractIndexableMessages(filtered, 24_000)
  const out: ForkMemoryDialogueMessage[] = []
  for (const msg of rawMessages) {
    const cleaned = msg.role === 'user' ? cleanUserPromptForMemory(msg.text) : msg.text.trim()
    if (!cleaned) continue
    out.push({
      seq: msg.seq,
      role: msg.role,
      ts: msg.ts,
      text: cleaned,
    })
  }
  return out
}

export function extractForkMemorySnapshot(
  meta: SessionMeta,
  events: AgentEvent[],
  opts?: { artifacts?: ArtifactInfo[] },
): ForkMemorySnapshot {
  const messages = extractDialogueMessages(events)
  const cwd = meta.worktree?.baseRepoPath || meta.cwd || ''

  // Preserve inherited memory from an earlier fork so chained forks remain transitive.
  let priorInheritedMemory: string | undefined
  for (let i = events.length - 1; i >= 0; i--) {
    const ev = events[i]!
    if (
      ev.type === 'tool.call' &&
      ev.toolCallId.startsWith(FORK_MEMORY_TOOL_CALL_PREFIX) &&
      typeof ev.output === 'string' &&
      ev.output.trim()
    ) {
      priorInheritedMemory = ev.output.trim()
      break
    }
  }

  const touchedOrdered: string[] = []
  const touchedSet = new Set<string>()
  const editedOrdered: string[] = []
  const editedSet = new Set<string>()

  const toolCalls = new Map<
    string,
    { title: string; kind: string; status: string; locations: string[]; output?: string }
  >()
  const errors: string[] = []
  let planEntries: PlanEntry[] = []

  for (const ev of events) {
    if (ev.type === 'plan.updated') {
      planEntries = ev.entries
      continue
    }
    if (ev.type === 'error') {
      const msg = ev.message.replace(/\s+/g, ' ').trim()
      if (msg) errors.push(msg.slice(0, 260))
      continue
    }
    if (ev.type === 'tool.call') {
      if (ev.toolCallId.startsWith(FORK_MEMORY_TOOL_CALL_PREFIX)) continue
      const candidatePaths = [...(ev.locations ?? []), ...extractPathsFromToolInput(ev.input)]
      const normalizedPaths: string[] = []
      for (const p of candidatePaths) {
        const rel = normalizeDisplayPath(p, cwd)
        if (!rel) continue
        normalizedPaths.push(rel)
      }
      toolCalls.set(ev.toolCallId, {
        title: ev.title,
        kind: ev.kind,
        status: ev.status,
        locations: [...new Set(normalizedPaths)],
        output: ev.output,
      })
      continue
    }
    if (ev.type === 'tool.update') {
      const existing = toolCalls.get(ev.toolCallId)
      if (!existing) continue
      if (ev.status) existing.status = ev.status
      if (ev.title) existing.title = ev.title
      if (ev.output) existing.output = ev.output
    }
  }

  // Walk tool calls from newest to oldest so the most recently touched files take priority.
  const allTools = [...toolCalls.values()]
  for (let i = allTools.length - 1; i >= 0; i--) {
    const tool = allTools[i]!
    const isMutation = tool.kind === 'edit' || tool.kind === 'delete' || tool.kind === 'move'
    for (const rel of tool.locations) {
      if (!touchedSet.has(rel)) {
        touchedSet.add(rel)
        touchedOrdered.push(rel)
      }
      if (isMutation && !editedSet.has(rel)) {
        editedSet.add(rel)
        editedOrdered.push(rel)
      }
    }
  }

  const recentToolOutcomes: ForkMemoryToolOutcome[] = []
  for (let i = allTools.length - 1; i >= 0 && recentToolOutcomes.length < MAX_TOOL_OUTCOMES; i--) {
    const tool = allTools[i]!
    const isNotable =
      tool.status === 'failed' ||
      tool.kind === 'execute' ||
      tool.kind === 'edit' ||
      tool.kind === 'delete' ||
      tool.kind === 'move'
    if (!isNotable) continue
    const rawOut = tool.output?.replace(/\s+/g, ' ').trim()
    recentToolOutcomes.push({
      title: tool.title.slice(0, 100),
      status: tool.status,
      locations: tool.locations.slice(0, 3),
      ...(rawOut ? { outputSnippet: rawOut.slice(-260) } : {}),
    })
  }
  recentToolOutcomes.reverse()

  const artifacts = (opts?.artifacts ?? []).slice(0, MAX_ARTIFACTS).map(a => ({
    title: a.title,
    kind: a.kind,
    ...(a.summary ? { summary: a.summary.slice(0, 180) } : {}),
  }))

  const dialogueChars = messages.reduce((sum, m) => sum + m.text.length, 0)
  const sourceCharCount = dialogueChars + (priorInheritedMemory?.length ?? 0)

  return {
    sessionId: meta.id,
    title: meta.title,
    engineId: meta.engineId,
    cwd,
    ...(meta.worktree?.branch ? { worktreeBranch: meta.worktree.branch } : {}),
    messages,
    sourceMessageCount: messages.length,
    sourceCharCount,
    ...(priorInheritedMemory ? { priorInheritedMemory } : {}),
    touchedFiles: touchedOrdered.slice(0, MAX_TOUCHED_FILES),
    editedFiles: editedOrdered.slice(0, MAX_TOUCHED_FILES),
    planEntries,
    recentToolOutcomes,
    errors: errors.slice(-MAX_ERRORS),
    artifacts,
  }
}

function stripForkTitleSuffix(title: string): string {
  return title
    .replace(/\s*(?:（(?:分支|续|记忆分叉)）|\((?:Fork|Branch)\))\s*$/i, '')
    .trim()
}

export function suggestForkSessionTitle(
  sourceTitle: string,
  strategy: SessionForkStrategy,
  focus?: string,
): string {
  const base = stripForkTitleSuffix(sourceTitle) || '新会话'
  const cleanFocus = focus?.trim()
  if (cleanFocus) {
    const conciseFocus = sanitizeSessionTitle(cleanFocus, { maxDisplayWidth: 24 })
    if (conciseFocus && conciseFocus.length >= 2) {
      return conciseFocus
    }
  }
  return strategy === 'memory' ? `${base}（续）` : `${base}（分支）`
}

function prefersChinese(snapshot: ForkMemorySnapshot, focus?: string): boolean {
  const sample = [
    focus ?? '',
    snapshot.title,
    ...snapshot.messages.slice(-6).map(m => m.text.slice(0, 300)),
  ].join(' ')
  const cjkCount = (sample.match(/[\u4e00-\u9fff]/g) ?? []).length
  const latinCount = (sample.match(/[A-Za-z]/g) ?? []).length
  if (cjkCount === 0 && latinCount > 12) return false
  return cjkCount * 3 >= latinCount || cjkCount >= 4
}

function condenseParagraph(text: string, maxLen: number): string {
  const normalized = text
    .replace(/```[\s\S]*?```/g, match => {
      const firstLine = match.split('\n')[0] ?? '```'
      return `${firstLine} … \`\`\``
    })
    .replace(/\n{3,}/g, '\n\n')
    .trim()
  if (normalized.length <= maxLen) return normalized
  return `${normalized.slice(0, maxLen - 1).trimEnd()}…`
}

const STOP_WORDS_EN = new Set([
  'the',
  'and',
  'for',
  'with',
  'that',
  'this',
  'from',
  'into',
  'have',
  'will',
  'just',
  'make',
  'please',
  'then',
  'when',
  'what',
  'where',
  'how',
  'why',
  'can',
  'could',
  'would',
  'should',
  'about',
  'after',
  'before',
  'only',
  'also',
  'need',
  'want',
  'help',
])

const STOP_WORDS_ZH = new Set([
  '一下',
  '帮我',
  '帮忙',
  '请帮',
  '我们',
  '这个',
  '那个',
  '现在',
  '继续',
  '然后',
  '就是',
  '可以',
  '需要',
  '应该',
  '直接',
  '看看',
  '一下吧',
  '问题',
  '功能',
  '一下呢',
])

export function extractFocusKeywords(focus: string | undefined): string[] {
  const clean = focus?.trim()
  if (!clean) return []
  const out: string[] = []
  const seen = new Set<string>()
  const push = (token: string) => {
    const norm = token.trim().toLowerCase()
    if (norm.length < 2 || seen.has(norm)) return
    if (STOP_WORDS_EN.has(norm) || STOP_WORDS_ZH.has(norm)) return
    seen.add(norm)
    out.push(norm)
  }

  // Identifiers, filenames, paths, error codes (e.g. `session-manager.ts`, `WS_TIMEOUT`, `auth/jwt`)
  const latinMatches = clean.match(/[A-Za-z0-9_./:-]{2,}/g) ?? []
  for (const m of latinMatches) {
    push(m)
    // Also index basename/segments for paths like `hub/src/server.ts`
    for (const seg of m.split(/[/\\:.-]+/)) {
      if (seg.length >= 2) push(seg)
    }
  }

  // CJK segments + overlapping 2-char bigrams for high-recall Chinese matching
  const cjkRuns = clean.match(/[\u4e00-\u9fff]{2,}/g) ?? []
  for (const run of cjkRuns) {
    if (run.length <= 6) push(run)
    for (let i = 0; i <= run.length - 2 && out.length < 40; i++) {
      push(run.slice(i, i + 2))
    }
  }

  return out.slice(0, 32)
}

function scoreTextByFocusKeywords(text: string, keywords: string[]): number {
  if (!text || keywords.length === 0) return 0
  const lower = text.toLowerCase()
  let score = 0
  for (const kw of keywords) {
    if (!lower.includes(kw)) continue
    // Identifiers / paths / longer phrases carry stronger signal than 2-char CJK bigrams
    score += /[a-z0-9_./-]/i.test(kw) || kw.length >= 3 ? 3 : 1
  }
  return score
}

function rankFilesByFocus(files: string[], keywords: string[]): string[] {
  if (keywords.length === 0 || files.length <= 1) return files
  return files
    .map((file, index) => ({
      file,
      index,
      score: scoreTextByFocusKeywords(file, keywords),
    }))
    .sort((a, b) => (b.score !== a.score ? b.score - a.score : a.index - b.index))
    .map(item => item.file)
}

export function buildStructuredFallbackMemory(
  snapshot: ForkMemorySnapshot,
  opts?: { focus?: string },
): string {
  if (snapshot.sourceMessageCount === 0 && !snapshot.priorInheritedMemory) {
    return ''
  }

  const zh = prefersChinese(snapshot, opts?.focus)
  const focusKeywords = extractFocusKeywords(opts?.focus)
  const sections: string[] = []
  const userMessages = snapshot.messages.filter(m => m.role === 'user')
  const assistantMessages = snapshot.messages.filter(m => m.role === 'assistant')

  const includedSeqs = new Set<number>()

  // 1. Core goal & background
  const goalLines: string[] = []
  if (snapshot.worktreeBranch) {
    goalLines.push(zh ? `- 分支：\`${snapshot.worktreeBranch}\`` : `- Branch: \`${snapshot.worktreeBranch}\``)
  }
  if (snapshot.priorInheritedMemory) {
    goalLines.push(
      zh
        ? `- 前序继承背景：${condenseParagraph(snapshot.priorInheritedMemory, 600).replace(/\n+/g, ' ')}`
        : `- Prior inherited context: ${condenseParagraph(snapshot.priorInheritedMemory, 600).replace(/\n+/g, ' ')}`,
    )
  }
  if (userMessages.length > 0) {
    const first = userMessages[0]!
    includedSeqs.add(first.seq)
    goalLines.push(
      zh
        ? `- 初始诉求：${condenseParagraph(first.text, 420)}`
        : `- Initial goal: ${condenseParagraph(first.text, 420)}`,
    )
    const recentUserBudget = focusKeywords.length > 0 && snapshot.messages.length > 6 ? 2 : 4
    const followUps = userMessages.slice(1).slice(-recentUserBudget)
    for (const msg of followUps) {
      includedSeqs.add(msg.seq)
      goalLines.push(
        zh
          ? `- 后续要求：${condenseParagraph(msg.text, 240)}`
          : `- Follow-up: ${condenseParagraph(msg.text, 240)}`,
      )
    }
  }
  if (goalLines.length > 0) {
    sections.push(`${zh ? '## 核心目标与背景' : '## Core Goal & Context'}\n${goalLines.join('\n')}`)
  }

  // 2. Key conclusions & current progress
  const recentAssistantBudget = focusKeywords.length > 0 && snapshot.messages.length > 6 ? 2 : 3
  if (assistantMessages.length > 0) {
    const recentReplies = assistantMessages.slice(-recentAssistantBudget)
    const progressLines = recentReplies.map((m, idx) => {
      includedSeqs.add(m.seq)
      const budget = idx === recentReplies.length - 1 ? 900 : 380
      return `- ${condenseParagraph(m.text, budget)}`
    })
    sections.push(`${zh ? '## 关键结论与当前进展' : '## Key Decisions & Progress'}\n${progressLines.join('\n')}`)
  }

  // 2b. Query-aware middle context retrieval (0ms deterministic relevance ranking for focused forks)
  if (focusKeywords.length > 0 && snapshot.messages.length > 4) {
    const middleScored = snapshot.messages
      .filter(m => !includedSeqs.has(m.seq))
      .map(m => ({ msg: m, score: scoreTextByFocusKeywords(m.text, focusKeywords) }))
      .filter(entry => entry.score > 0)
      .sort((a, b) => (b.score !== a.score ? b.score - a.score : b.msg.seq - a.msg.seq))
      .slice(0, 4)
      .sort((a, b) => a.msg.seq - b.msg.seq)

    if (middleScored.length > 0) {
      const focusedLines = middleScored.map(({ msg }) => {
        const speaker = msg.role === 'user' ? (zh ? '用户' : 'User') : (zh ? '助手' : 'Assistant')
        return `- [${speaker}] ${condenseParagraph(msg.text, 340)}`
      })
      sections.push(
        `${zh ? '## 与当前任务相关的历史要点' : '## Relevant Prior Context'}\n${focusedLines.join('\n')}`,
      )
    }
  }

  // 3. Plan checklist
  if (snapshot.planEntries.length > 0) {
    const planLines = snapshot.planEntries.slice(0, 12).map(e => {
      const box =
        e.status === 'completed'
          ? '[x]'
          : e.status === 'in_progress'
            ? '[~]'
            : e.status === 'failed'
              ? '[!]'
              : '[ ]'
      return `- ${box} ${e.content}`
    })
    sections.push(`${zh ? '## 当前任务清单' : '## Task Checklist'}\n${planLines.join('\n')}`)
  }

  // 4. Touched files & artifacts (prioritize files matching the fork focus)
  const rankedEdited = rankFilesByFocus(snapshot.editedFiles, focusKeywords)
  const rankedReadOnly = rankFilesByFocus(
    snapshot.touchedFiles.filter(f => !snapshot.editedFiles.includes(f)),
    focusKeywords,
  )
  const fileLines: string[] = []
  if (rankedEdited.length > 0) {
    fileLines.push(
      zh
        ? `- 已修改文件：${rankedEdited.slice(0, 12).map(f => `\`${f}\``).join('、')}`
        : `- Modified files: ${rankedEdited.slice(0, 12).map(f => `\`${f}\``).join(', ')}`,
    )
  }
  const readOnlyFiles = rankedReadOnly.slice(0, 10)
  if (readOnlyFiles.length > 0) {
    fileLines.push(
      zh
        ? `- 参考文件：${readOnlyFiles.map(f => `\`${f}\``).join('、')}`
        : `- Referenced files: ${readOnlyFiles.map(f => `\`${f}\``).join(', ')}`,
    )
  }
  for (const art of snapshot.artifacts) {
    fileLines.push(
      `- ${zh ? '会话产物' : 'Artifact'}「${art.title}」${art.summary ? `：${art.summary}` : ''}`,
    )
  }
  if (fileLines.length > 0) {
    sections.push(`${zh ? '## 涉及文件与产物' : '## Relevant Files & Artifacts'}\n${fileLines.join('\n')}`)
  }

  // 5. Errors & notable failures
  const issueLines: string[] = []
  for (const err of snapshot.errors) {
    issueLines.push(`- ${err}`)
  }
  for (const tool of snapshot.recentToolOutcomes) {
    if (tool.status === 'failed') {
      issueLines.push(
        `- ${tool.title}${tool.outputSnippet ? `：${tool.outputSnippet}` : ''}`,
      )
    }
  }
  if (issueLines.length > 0) {
    sections.push(`${zh ? '## 未决问题与错误' : '## Open Issues & Errors'}\n${issueLines.join('\n')}`)
  }

  // 6. Focus / next step
  const cleanFocus = opts?.focus?.trim()
  if (cleanFocus) {
    sections.push(`${zh ? '## 下一步重点' : '## Next Focus'}\n- ${cleanFocus}`)
  }

  return sections.join('\n\n').slice(0, MAX_COMPRESSED_MEMORY_CHARS).trim()
}

const MEMORY_COMPRESSOR_SYSTEM_PROMPT = [
  '你是上下文记忆压缩专家，负责把一段较长的 AI 编程/任务对话按需提炼成一份高密度、结构化、可直接交给全新会话接续执行的「交接记忆（Handoff Memory）」。',
  '严格遵守以下原则：',
  '1. 语言与源对话保持一致（中文对话输出中文，英文对话输出英文）。',
  '2. 只保留高价值事实，彻底剔除寒暄、重复试错日志与冗长工具输出，但必须明确保留：已否决的错误方向（避免新会话重踩坑）、精确的相对文件路径/符号名/分支名/命令、未解决的报错或失败测试。',
  '3. 严禁编造任何源对话中未出现的文件、结论或进度。',
  '4. 【按需裁剪（省 Token 核心）】如果提供了「用户即将发送的新消息 / 侧重方向」，请以该请求为核心锚点：只保留完成该请求真正需要的背景、约束、决策、文件路径与报错，激进丢弃与之无关的早期讨论与支线任务。',
  '5. 使用简洁的 Markdown 分节（仅保留有内容的节，聚焦模式下尽量控制在 250–1000 字，通用模式 400–1400 字，不要外层代码围栏）：',
  '   - ## 核心目标与约束',
  '   - ## 已达成结论与关键决策',
  '   - ## 当前进度与变更文件',
  '   - ## 未决问题与风险',
  '   - ## 下一步行动',
].join('\n')

function buildBudgetedDialogueExcerpt(messages: ForkMemoryDialogueMessage[], focus?: string): string {
  const formatted = messages.map((m, idx) => `[#${idx + 1} ${m.role}]\n${m.text}`)
  const joined = formatted.join('\n\n')
  if (joined.length <= MAX_SOURCE_DIALOGUE_CHARS) {
    return joined
  }

  // Preserve opening context, query-relevant middle turns, and detailed recent tail.
  const openingBudget = 5_000
  const middleBudget = 8_000
  const tailBudget = MAX_SOURCE_DIALOGUE_CHARS - openingBudget - middleBudget

  const headParts: string[] = []
  let headChars = 0
  let headEnd = 0
  for (let i = 0; i < Math.min(3, formatted.length); i++) {
    const piece = formatted[i]!.slice(0, Math.max(800, openingBudget - headChars))
    headParts.push(piece)
    headChars += piece.length
    headEnd = i + 1
    if (headChars >= openingBudget) break
  }

  const tailParts: string[] = []
  let tailChars = 0
  let tailStart = formatted.length
  for (let i = formatted.length - 1; i >= headEnd; i--) {
    const piece = formatted[i]!
    const clipped = piece.length > 5_500 ? `${piece.slice(0, 3_500)}\n…[已省略中间片段]…\n${piece.slice(-1_600)}` : piece
    if (tailChars + clipped.length > tailBudget && tailParts.length >= 2) break
    tailParts.unshift(clipped)
    tailChars += clipped.length
    tailStart = i
  }

  const focusKeywords = extractFocusKeywords(focus)
  const middleIndices: number[] = []
  for (let i = headEnd; i < tailStart; i++) {
    middleIndices.push(i)
  }
  const orderedMiddleIndices =
    focusKeywords.length > 0
      ? [...middleIndices].sort((a, b) => {
          const sa = scoreTextByFocusKeywords(messages[a]!.text, focusKeywords)
          const sb = scoreTextByFocusKeywords(messages[b]!.text, focusKeywords)
          return sb !== sa ? sb - sa : b - a
        })
      : middleIndices

  const pickedMiddle: Array<{ idx: number; snippet: string }> = []
  let middleChars = 0
  for (const idx of orderedMiddleIndices) {
    const msg = messages[idx]!
    const limit = msg.role === 'user' ? 420 : 260
    const snippet = `[#${idx + 1} ${msg.role}] ${msg.text.replace(/\s+/g, ' ').slice(0, limit)}`
    if (middleChars + snippet.length > middleBudget) break
    pickedMiddle.push({ idx, snippet })
    middleChars += snippet.length
  }
  pickedMiddle.sort((a, b) => a.idx - b.idx)
  const middleParts = pickedMiddle.map(item => item.snippet)

  return [
    headParts.join('\n\n'),
    middleParts.length > 0
      ? `--- 中间轮次要点（共省略 ${Math.max(0, tailStart - headEnd)} 条详细内容）---\n${middleParts.join('\n')}`
      : `--- 省略中间 ${Math.max(0, tailStart - headEnd)} 条消息 ---`,
    tailParts.join('\n\n'),
  ].join('\n\n')
}

function buildCompressorUserMessage(snapshot: ForkMemorySnapshot, focus?: string): string {
  const parts: string[] = []
  parts.push(`源会话标题：${snapshot.title}`)
  parts.push(`源引擎：${snapshot.engineId}`)
  if (snapshot.worktreeBranch) {
    parts.push(`Git 分支：${snapshot.worktreeBranch}`)
  }
  const cleanFocus = focus?.trim()
  if (cleanFocus) {
    parts.push(
      `用户即将发送的新消息 / 侧重方向（请仅保留与完成该请求强相关的上下文以节省 Token）：\n${cleanFocus}`,
    )
  }
  if (snapshot.priorInheritedMemory) {
    parts.push(`此前已继承的前序压缩记忆：\n${snapshot.priorInheritedMemory.slice(0, 4_000)}`)
  }
  if (snapshot.planEntries.length > 0) {
    parts.push(
      `最新任务清单：\n${snapshot.planEntries
        .slice(0, 16)
        .map(e => `- [${e.status}] ${e.content}`)
        .join('\n')}`,
    )
  }
  if (snapshot.editedFiles.length > 0) {
    parts.push(`已修改文件：${snapshot.editedFiles.join(', ')}`)
  }
  if (snapshot.touchedFiles.length > 0) {
    parts.push(`涉及文件：${snapshot.touchedFiles.join(', ')}`)
  }
  if (snapshot.artifacts.length > 0) {
    parts.push(
      `会话产物：\n${snapshot.artifacts
        .map(a => `- ${a.title} (${a.kind})${a.summary ? `: ${a.summary}` : ''}`)
        .join('\n')}`,
    )
  }
  if (snapshot.recentToolOutcomes.length > 0) {
    parts.push(
      `关键工具执行记录：\n${snapshot.recentToolOutcomes
        .map(t => `- ${t.title} [${t.status}] ${t.locations.join(', ')} ${t.outputSnippet ?? ''}`.trim())
        .join('\n')}`,
    )
  }
  if (snapshot.errors.length > 0) {
    parts.push(`最近报错：\n${snapshot.errors.map(e => `- ${e}`).join('\n')}`)
  }
  if (snapshot.messages.length > 0) {
    parts.push(
      `对话记录（共 ${snapshot.messages.length} 条）：\n${buildBudgetedDialogueExcerpt(snapshot.messages, cleanFocus)}`,
    )
  }
  parts.push('请输出压缩后的结构化交接记忆（Markdown）：')
  return parts.join('\n\n')
}

function orderedWireApisForMemoryCandidate(candidate: HttpTitleModelCandidate): WireApi[] {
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

async function callMemoryHttpWireApi(
  wireApi: WireApi,
  candidate: HttpTitleModelCandidate,
  userMessage: string,
  maxTokens: number,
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
        max_tokens: maxTokens,
        temperature: 0.15,
        system: MEMORY_COMPRESSOR_SYSTEM_PROMPT,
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
        instructions: MEMORY_COMPRESSOR_SYSTEM_PROMPT,
        input: userMessage,
        max_output_tokens: maxTokens,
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
        temperature: 0.15,
        max_tokens: maxTokens,
        messages: [
          { role: 'system', content: MEMORY_COMPRESSOR_SYSTEM_PROMPT },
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

function defaultExecMemoryClaudeCli(params: {
  binaryPath: string
  args: string[]
  stdinText: string
  env: NodeJS.ProcessEnv
  signal: AbortSignal
}): Promise<string | null> {
  return new Promise(resolve => {
    let settled = false
    const finish = (val: string | null) => {
      if (settled) return
      settled = true
      params.signal.removeEventListener('abort', onAbort)
      resolve(val)
    }

    let child: ReturnType<typeof spawn>
    try {
      child = spawn(params.binaryPath, params.args, {
        cwd: os.tmpdir(),
        env: params.env,
        stdio: ['pipe', 'pipe', 'ignore'],
      })
    } catch {
      finish(null)
      return
    }

    const onAbort = () => {
      try {
        child.kill('SIGTERM')
      } catch {
        // ignore
      }
      finish(null)
    }
    if (params.signal.aborted) {
      onAbort()
      return
    }
    params.signal.addEventListener('abort', onAbort, { once: true })

    let stdout = ''
    child.stdout?.setEncoding('utf8')
    child.stdout?.on('data', chunk => {
      if (stdout.length < 32_768) stdout += chunk
    })
    child.on('error', () => finish(null))
    child.on('close', code => {
      if (code === 0 && stdout.trim()) {
        finish(stdout)
      } else {
        finish(null)
      }
    })

    try {
      child.stdin?.end(params.stdinText)
    } catch {
      // ignore broken stdin
    }
  })
}

function sanitizeCompressedMemory(raw: string): string {
  let text = raw.trim()
  const fenced = text.match(/^```(?:markdown|md)?\s*\n([\s\S]*?)\n```$/i)
  if (fenced?.[1]) {
    text = fenced[1].trim()
  }
  return text.slice(0, MAX_COMPRESSED_MEMORY_CHARS).trim()
}

export async function compressSessionMemory(
  snapshot: ForkMemorySnapshot,
  opts?: {
    focus?: string
    candidate?: ResolvedTitleModelCandidate
    /** When > 0, skip the LLM roundtrip for sessions shorter than this char threshold. */
    minCharsForLlm?: number
    /** When > 0, skip the LLM roundtrip for sessions with fewer dialogue messages than this threshold. */
    minMessagesForLlm?: number
    /** When false, never cold-spawn `claude -p` CLI subprocesses (prevents 10–25s hot-path stalls). */
    allowCliFallback?: boolean
    timeoutMs?: number
    signal?: AbortSignal
    fetchImpl?: typeof fetch
    execClaudeCliImpl?: ClaudeCliTitleExecutor
  },
): Promise<CompressedForkMemoryResult> {
  if (snapshot.sourceMessageCount === 0 && !snapshot.priorInheritedMemory) {
    return { memory: '', source: 'structured' }
  }

  const minCharsForLlm = opts?.minCharsForLlm ?? 0
  const minMessagesForLlm = opts?.minMessagesForLlm ?? 0
  const skipLlmForCompactSession =
    !snapshot.priorInheritedMemory &&
    ((minCharsForLlm > 0 && snapshot.sourceCharCount < minCharsForLlm) ||
      (minMessagesForLlm > 0 && snapshot.sourceMessageCount < minMessagesForLlm))

  const rawCandidate = skipLlmForCompactSession ? undefined : opts?.candidate
  const candidate =
    rawCandidate && rawCandidate.kind === 'claude-cli' && opts?.allowCliFallback === false
      ? undefined
      : rawCandidate

  if (candidate) {
    const userMessage = buildCompressorUserMessage(snapshot, opts?.focus)
    const maxTokens = opts?.focus?.trim() ? 1024 : 1400
    const ctl = new AbortController()
    const defaultTimeout = candidate.kind === 'claude-cli' ? 35_000 : 12_000
    const timeoutMs = opts?.timeoutMs ?? defaultTimeout
    const timer = setTimeout(() => ctl.abort(), timeoutMs)
    timer.unref?.()
    const onExternalAbort = () => ctl.abort()
    opts?.signal?.addEventListener('abort', onExternalAbort, { once: true })

    try {
      let rawText: string | undefined
      if (candidate.kind === 'claude-cli') {
        const execFn = opts?.execClaudeCliImpl ?? defaultExecMemoryClaudeCli
        const args = [
          '-p',
          '--model',
          candidate.modelId,
          '--no-session-persistence',
          '--tools',
          '',
          '--max-turns',
          '1',
          '--output-format',
          'text',
          '--setting-sources',
          '',
          '--strict-mcp-config',
          '--system-prompt',
          MEMORY_COMPRESSOR_SYSTEM_PROMPT,
        ]
        const env = mergeSessionEnv(augmentedPathEnv(), candidate.env)
        rawText =
          (await execFn({
            binaryPath: candidate.binaryPath,
            args,
            stdinText: userMessage,
            env,
            signal: ctl.signal,
          })) ?? undefined
      } else {
        const fetchFn = opts?.fetchImpl ?? fetch
        const wireApis = orderedWireApisForMemoryCandidate(candidate)
        for (const wireApi of wireApis) {
          if (ctl.signal.aborted) break
          try {
            const text = await callMemoryHttpWireApi(
              wireApi,
              candidate,
              userMessage,
              maxTokens,
              ctl.signal,
              fetchFn,
            )
            if (text && text.trim()) {
              rawText = text
              break
            }
          } catch {
            // Try next wireApi if available
          }
        }
      }

      if (rawText) {
        const cleaned = sanitizeCompressedMemory(rawText)
        if (cleaned.length >= 24) {
          return {
            memory: cleaned,
            source: 'llm',
            modelLabel: candidate.modelId,
          }
        }
      }
    } catch {
      // Fall back to deterministic structured memory extraction
    } finally {
      clearTimeout(timer)
      opts?.signal?.removeEventListener('abort', onExternalAbort)
    }
  }

  return {
    memory: buildStructuredFallbackMemory(snapshot, { focus: opts?.focus }),
    source: 'structured',
  }
}

export function buildForkMemoryInjectionPrefix(
  memory: string,
  origin: {
    parentTitle?: string
    parentEngineId?: string
    focus?: string
  },
): string {
  const cleanMemory = memory.trim().slice(0, MAX_COMPRESSED_MEMORY_CHARS)
  const attrs: string[] = []
  if (origin.parentTitle?.trim()) {
    attrs.push(`source_session="${origin.parentTitle.trim().replace(/"/g, "'")}"`)
  }
  if (origin.parentEngineId?.trim()) {
    attrs.push(`source_engine="${origin.parentEngineId.trim().replace(/"/g, "'")}"`)
  }
  const openTag = attrs.length > 0 ? `<inherited_session_memory ${attrs.join(' ')}>` : '<inherited_session_memory>'
  const parts = [
    `${openTag}\n${cleanMemory}\n</inherited_session_memory>`,
    '以上是从原会话按需压缩继承的上下文记忆，请直接在此基础上响应下方当前请求，无需重复复述上述记忆全文。',
    '当前用户请求：',
  ]
  return parts.join('\n\n')
}

export function buildForkMemoryTimelineEvent(params: {
  sessionId: string
  memory: string
  origin: SessionForkOrigin
  targetEngineId: string
  source?: SessionForkMemorySource
  modelLabel?: string
  sourceMessageCount?: number
  sourceCharCount?: number
  touchedFiles?: string[]
  ts?: number
}): AgentEvent {
  const ts = params.ts ?? Date.now()
  const cleanMemory = params.memory.trim()
  const cardMeta: ForkMemoryCardMeta = {
    parentSessionId: params.origin.parentSessionId,
    ...(params.origin.parentTitle ? { parentTitle: params.origin.parentTitle } : {}),
    ...(params.origin.parentEngineId ? { parentEngineId: params.origin.parentEngineId } : {}),
    targetEngineId: params.targetEngineId,
    strategy: params.origin.strategy,
    ...(params.origin.focus ? { focus: params.origin.focus } : {}),
    ...(params.source ? { source: params.source } : {}),
    ...(params.modelLabel ? { modelLabel: params.modelLabel } : {}),
    ...(typeof params.sourceMessageCount === 'number' ? { sourceMessageCount: params.sourceMessageCount } : {}),
    ...(typeof params.sourceCharCount === 'number' ? { sourceCharCount: params.sourceCharCount } : {}),
    compressedCharCount: cleanMemory.length,
    ...(typeof params.origin.compressedAt === 'number' ? { compressedAt: params.origin.compressedAt } : {}),
    ...(params.touchedFiles && params.touchedFiles.length > 0
      ? { touchedFiles: params.touchedFiles.slice(0, 12) }
      : {}),
  }
  const title = params.origin.parentTitle
    ? `已继承压缩记忆 · 来自「${params.origin.parentTitle}」`
    : '已继承压缩记忆'

  return {
    seq: 0,
    sessionId: params.sessionId,
    ts,
    type: 'tool.call',
    toolCallId: `${FORK_MEMORY_TOOL_CALL_PREFIX}${crypto.randomBytes(6).toString('hex')}`,
    title,
    kind: 'think',
    status: 'completed',
    input: JSON.stringify(cardMeta),
    output: cleanMemory,
    ...(params.touchedFiles && params.touchedFiles.length > 0
      ? { locations: params.touchedFiles.slice(0, 12) }
      : {}),
  }
}
