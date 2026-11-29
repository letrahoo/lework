import { spawn } from 'node:child_process'
import os from 'node:os'
import path from 'node:path'
import type { AgentEvent, SessionMeta, WireApi } from '@lework/protocol'
import { augmentedPathEnv, findExecutable } from '../platform/index.ts'
import {
  mergeSessionEnv,
  normalizeBaseUrlForAnthropic,
  normalizeBaseUrlForOpenAi,
} from '../registry/provider-adapters.ts'
import { parseStagedImagePromptHeader } from './attachment-store.ts'
import { readClaudeLocalSettings } from './host-history/engine-settings.ts'
import type { AutoTitleSource } from './session-metadata.ts'

export interface HttpTitleModelCandidate {
  kind?: 'http'
  providerId: string
  providerName: string
  baseUrl: string
  apiKey?: string
  wireApis: WireApi[]
  modelId: string
}

export interface ClaudeCliTitleModelCandidate {
  kind: 'claude-cli'
  providerId: string
  providerName: string
  binaryPath: string
  modelId: string
  env?: NodeJS.ProcessEnv
}

export type ResolvedTitleModelCandidate = HttpTitleModelCandidate | ClaudeCliTitleModelCandidate

export interface SessionTitleSignals {
  scope?: string
  primaryPath: string
  candidateModules: string[]
  touchedFiles: string[]
  userPrompts: string[]
  planHints: string[]
  assistantSummary?: string
  signalCount: number
}

export interface GeneratedSessionTitle {
  title: string
  source: AutoTitleSource
  signalCount: number
}

/**
 * Default visual display-width cap for Claude-style concise titles:
 * CJK/fullwidth chars count as 2 units, ASCII counts as 1 unit.
 * 28 units ≈ 14 Chinese characters or ~28 English characters (3–6 words).
 */
export const DEFAULT_TITLE_MAX_DISPLAY_WIDTH = 28

const GENERIC_DIR_NAMES = new Set([
  'users',
  'home',
  'root',
  'tmp',
  'var',
  'opt',
  'etc',
  'work',
  'personal',
  'projects',
  'project',
  'repos',
  'repo',
  'code',
  'codes',
  'my-projects',
  'developer',
  'workspace',
  'workspaces',
  'desktop',
  'documents',
  'downloads',
])

const BOILERPLATE_PATH_SEGMENTS = new Set([
  'src',
  'source',
  'sources',
  'app',
  'apps',
  'shared',
  'common',
  'commonmain',
  'jvmmain',
  'androidmain',
  'iosmain',
  'commontest',
  'jvmtest',
  'androidtest',
  'iostest',
  'kotlin',
  'java',
  'scala',
  'swift',
  'objc',
  'ts',
  'js',
  'tsx',
  'jsx',
  'com',
  'dev',
  'org',
  'io',
  'net',
  'cn',
  'lib',
  'libs',
  'pkg',
  'packages',
  'package',
  'internal',
  'cmd',
  'bin',
  'main',
  'index',
  'mod',
  'module',
  'modules',
  'test',
  'tests',
  'spec',
  'specs',
  '__tests__',
  'fixtures',
  'dist',
  'build',
  'out',
  'target',
  'scripts',
  'script',
  'assets',
  'resources',
  'res',
  'public',
  'static',
  'components',
  'component',
  'utils',
  'util',
  'helpers',
  'helper',
  'types',
  'type',
  'models',
  'model',
  'views',
  'view',
  'pages',
  'page',
  'node_modules',
  '.git',
  '.github',
])

const STRUCTURAL_PREFIX_TOKENS = new Set([
  '通用',
  '默认',
  '其他',
  '其它',
  '全局',
  '综合',
  '杂项',
  '未分类',
  '模块',
  '项目',
  '功能',
  '无',
  'general',
  'misc',
  'other',
  'default',
  'common',
  'global',
  'none',
  'null',
  'n/a',
  'root',
  'src',
  'main',
  'index',
  'sidebar',
  'hub',
  'ui',
  'app',
  'core',
  'server',
  'client',
  'session',
  'storage',
  'shared',
  'desktop',
  'mobile',
  'web',
  'api',
  'feat',
  'fix',
  'chore',
  'refactor',
  'docs',
  'style',
  'perf',
  'test',
  'build',
  'ci',
])

const ACK_TOKEN_SOURCE =
  '(?:好的?|行|嗯|可以|没问题|确认|同意|继续|开始|推进|执行|继续推进|开始吧|继续吧|收到|明白|了解|谢谢|感谢|棒|赞|ok|okay|yes|yep|yeah|sure|go|go ahead|continue|proceed|lgtm|approved?|thanks?|thx|done|y|n|\\d+)'

const ACK_ONLY_PROMPT_RE = new RegExp(
  `^${ACK_TOKEN_SOURCE}(?:[，,、。！!.\\s]+${ACK_TOKEN_SOURCE}){0,3}[。！!.,，\\s]*$`,
  'i',
)

const WIDE_CHAR_RE =
  /[\u1100-\u115F\u2E80-\u303E\u3040-\uA4CF\uAC00-\uD7A3\uF900-\uFAFF\uFE10-\uFE19\uFE30-\uFE6F\uFF00-\uFF60\uFFE0-\uFFE6]/

export function measureTitleDisplayWidth(text: string): number {
  let width = 0
  for (const ch of text) {
    width += WIDE_CHAR_RE.test(ch) ? 2 : 1
  }
  return width
}

export function truncateByDisplayWidth(text: string, maxWidth: number): string {
  const clean = text.trim()
  if (!clean || maxWidth <= 0) return ''
  if (measureTitleDisplayWidth(clean) <= maxWidth) return clean

  let width = 0
  let out = ''
  for (const ch of clean) {
    const chWidth = WIDE_CHAR_RE.test(ch) ? 2 : 1
    if (width + chWidth > maxWidth) break
    out += ch
    width += chWidth
  }

  // For space-separated ASCII/English titles, prefer trimming back to a clean word boundary
  // rather than cutting the last word in half (when a space exists past 55% of the budget).
  const nextChar = clean.slice(out.length).charAt(0)
  if (nextChar && /[A-Za-z0-9]/.test(nextChar) && /[A-Za-z0-9]$/.test(out)) {
    const lastSpace = out.lastIndexOf(' ')
    if (lastSpace > 0 && measureTitleDisplayWidth(out.slice(0, lastSpace)) >= Math.floor(maxWidth * 0.55)) {
      out = out.slice(0, lastSpace)
    }
  }

  return out.replace(/[-—–·:：,，、。！？!?；;…\s]+$/g, '').trim()
}

function normalizeSlashes(raw: string): string {
  return raw.replace(/\\/g, '/').replace(/\/+/g, '/').replace(/\/+$/, '') || '/'
}

function isHomeOrGenericPath(normalizedPath: string, homeDir?: string): boolean {
  if (!normalizedPath || normalizedPath === '/') return true
  if (homeDir) {
    const normHome = normalizeSlashes(homeDir)
    if (normalizedPath === normHome) return true
  }
  if (/^\/(?:Users|home)\/[^/]+$/i.test(normalizedPath)) return true
  const base = path.posix.basename(normalizedPath).toLowerCase()
  return GENERIC_DIR_NAMES.has(base)
}

export function inferProjectScope(meta: SessionMeta, homeDir?: string): { scope?: string; primaryPath: string } {
  const candidates = [
    meta.worktree?.baseRepoPath,
    ...(meta.workspaces ?? []),
    meta.cwd,
  ]
    .map(p => (typeof p === 'string' ? p.trim() : ''))
    .filter(Boolean)

  for (const raw of candidates) {
    const norm = normalizeSlashes(raw)
    if (isHomeOrGenericPath(norm, homeDir)) continue
    let base = path.posix.basename(norm)
    base = base.replace(/[-_](?:wt|worktree)[-_][a-z0-9-]+$/i, '')
    base = base.replace(/\s+/g, '-').replace(/^-+|-+$/g, '')
    if (!base || GENERIC_DIR_NAMES.has(base.toLowerCase())) continue
    return {
      scope: base.slice(0, 24),
      primaryPath: norm,
    }
  }

  return {
    scope: undefined,
    primaryPath: candidates[0] ? normalizeSlashes(candidates[0]) : '',
  }
}

function cleanUserPromptText(raw: string): string {
  const strippedImages = parseStagedImagePromptHeader(raw, false).cleanText
  return strippedImages
    .replace(/<USER_REQUEST>([\s\S]*?)<\/USER_REQUEST>/gi, '$1')
    .replace(
      /<(?:SYSTEM_MESSAGE|ADDITIONAL_METADATA|USER_SETTINGS_CHANGE|command-message|local-command-[a-z-]+)>[\s\S]*?<\/[A-Za-z0-9_-]+>/gi,
      ' ',
    )
    .replace(/<[^>]{1,80}>/g, ' ')
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/https?:\/\/\S+/g, ' ')
    .replace(/\r\n/g, '\n')
    .trim()
}

function isSubstantiveUserPrompt(text: string): boolean {
  const compact = text.replace(/\s+/g, ' ').trim()
  if (compact.length < 3) return false
  if (ACK_ONLY_PROMPT_RE.test(compact)) return false
  if (compact.startsWith('（已发送') && compact.endsWith('张图片）')) return false
  if (/^网络已恢复，请基于刚才的进度继续/.test(compact)) return false
  return true
}

function collectPathsFromToolCall(ev: Extract<AgentEvent, { type: 'tool.call' }>, out: string[]): void {
  if (Array.isArray(ev.locations)) {
    for (const loc of ev.locations) {
      if (typeof loc === 'string' && loc.trim()) out.push(loc.trim())
    }
  }
  const rawInput = ev.input?.trim()
  if (rawInput && rawInput.startsWith('{')) {
    try {
      const obj = JSON.parse(rawInput) as Record<string, unknown>
      for (const key of ['Path', 'path', 'file_path', 'TargetFile', 'filePath', 'AbsolutePath']) {
        const val = obj[key]
        if (typeof val === 'string' && val.trim()) {
          out.push(val.trim())
        }
      }
    } catch {
      // ignore non-JSON tool input
    }
  }
  if (ev.title) {
    const fileMatches = ev.title.match(/(?:[A-Za-z0-9_.-]+\/)+[A-Za-z0-9_.-]+\.[A-Za-z0-9]{1,8}/g)
    if (fileMatches) out.push(...fileMatches)
  }
}

function normalizeRelativeFilePath(rawPath: string, primaryPath: string): string | null {
  const norm = normalizeSlashes(rawPath)
  if (!norm || norm === '/') return null
  if (primaryPath && norm.startsWith(primaryPath + '/')) {
    return norm.slice(primaryPath.length + 1)
  }
  if (!norm.startsWith('/')) {
    return norm.replace(/^\.\//, '')
  }
  return null
}

function collectCandidateModulesForPrefixStrip(
  touchedFiles: string[],
  scope: string | undefined,
): string[] {
  const seen = new Set<string>()
  const scopeLower = scope?.toLowerCase()
  const add = (raw: string) => {
    const clean = raw.trim().toLowerCase().replace(/[^a-z0-9_-]+/g, '')
    if (!clean || clean.length < 2 || clean.length > 18) return
    if (clean === scopeLower || BOILERPLATE_PATH_SEGMENTS.has(clean)) return
    seen.add(clean)
  }

  for (const rel of touchedFiles) {
    const parts = rel.split('/').filter(Boolean)
    for (const dir of parts.slice(0, -1)) {
      if (dir.startsWith('.')) continue
      add(dir)
      add(dir.replace(/-schema$/, '').replace(/-bridge$/, ''))
    }
  }
  return [...seen].slice(0, 8)
}

function extractAssistantSummary(events: AgentEvent[]): string | undefined {
  const byMsg = new Map<string, string>()
  const order: string[] = []
  for (const ev of events) {
    if (ev.type !== 'message.assistant.delta') continue
    if (!byMsg.has(ev.messageId)) {
      order.push(ev.messageId)
      byMsg.set(ev.messageId, ev.text)
    } else {
      byMsg.set(ev.messageId, (byMsg.get(ev.messageId) ?? '') + ev.text)
    }
  }
  for (let i = order.length - 1; i >= 0; i--) {
    const raw = byMsg.get(order[i]!)?.trim()
    if (!raw || raw.length < 10) continue
    const cleaned = raw
      .replace(/```[\s\S]*?```/g, ' ')
      .replace(/[#>*`]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim()
    if (cleaned.length >= 10) {
      return cleaned.slice(0, 220)
    }
  }
  return undefined
}

export function extractSessionTitleSignals(
  meta: SessionMeta,
  events: AgentEvent[],
  homeDir?: string,
): SessionTitleSignals {
  const { scope, primaryPath } = inferProjectScope(meta, homeDir)
  const rawPaths: string[] = []
  const substantiveUsers: string[] = []
  const planHints: string[] = []

  for (const ev of events) {
    if (ev.type === 'message.user') {
      const cleaned = cleanUserPromptText(ev.text)
      if (isSubstantiveUserPrompt(cleaned)) {
        substantiveUsers.push(cleaned)
      }
      const pathMatches = cleaned.match(/(?:[A-Za-z0-9_.-]+\/)+[A-Za-z0-9_.-]+\.[A-Za-z0-9]{1,8}/g)
      if (pathMatches) rawPaths.push(...pathMatches)
    } else if (ev.type === 'tool.call') {
      collectPathsFromToolCall(ev, rawPaths)
    } else if (ev.type === 'plan.updated' && ev.entries.length > 0) {
      planHints.length = 0
      for (const entry of ev.entries.slice(0, 5)) {
        const clean = entry.content.replace(/\s+/g, ' ').trim()
        if (clean) planHints.push(clean.slice(0, 60))
      }
    }
  }

  const seenFiles = new Set<string>()
  const touchedFiles: string[] = []
  for (const p of rawPaths) {
    const rel = normalizeRelativeFilePath(p, primaryPath)
    if (!rel || seenFiles.has(rel)) continue
    seenFiles.add(rel)
    touchedFiles.push(rel)
    if (touchedFiles.length >= 16) break
  }

  // Keep first substantive user prompt + up to 2 latest distinct prompts
  const selectedPrompts: string[] = []
  if (substantiveUsers.length > 0) {
    selectedPrompts.push(substantiveUsers[0]!)
    const tail = substantiveUsers.slice(1).slice(-2)
    for (const t of tail) {
      if (!selectedPrompts.includes(t)) selectedPrompts.push(t)
    }
  }

  const assistantSummary = extractAssistantSummary(events)
  const candidateModules = collectCandidateModulesForPrefixStrip(touchedFiles, scope)
  const signalCount =
    substantiveUsers.length + Math.min(touchedFiles.length, 4) + (assistantSummary ? 1 : 0)

  return {
    scope,
    primaryPath,
    candidateModules,
    touchedFiles: touchedFiles.slice(0, 8),
    userPrompts: selectedPrompts,
    planHints,
    assistantSummary,
    signalCount,
  }
}

function stripLeadingPoliteNoise(text: string): string {
  let s = text
    .replace(/[`*_~]/g, '')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/(?:\/[A-Za-z0-9_.-]+){2,}/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()

  const prefixPatterns = [
    /^(?:你好|嗨|hi|hello|hey)[,，!！\s]*/i,
    /^(?:请|麻烦|帮忙|帮我|请你|能否|能不能|可以|想要?|我想|我们需要|我要|需要|现在|目前|顺便|接下来|先|再|然后|这里|这个|针对|关于|基于|根据)[，,\s]*/g,
    /^(?:please|can you|could you|help me|i want to|i need to|let's|we need to)\s+/i,
    /^(?:帮我|请你|麻烦|需要)?(?:看一下|看看|检查一下|分析一下|排查一下|梳理一下|实现一下|支持一下|修改一下|优化一下|调整一下|处理一下|做一下|搞一下)\s*/,
    /^(?:支持|实现|添加|新增|增加)(?:以下|下面|如下)?(?:两个|三个|几个|多个|\d+个)?(?:功能|需求|特性|能力)[：:\s]*/,
  ]

  for (let pass = 0; pass < 3; pass++) {
    const before = s
    for (const re of prefixPatterns) {
      s = s.replace(re, '').trim()
    }
    if (s === before) break
  }

  return s
}

function trimConciseClause(rawClause: string, maxWidth: number): string {
  let s = stripLeadingPoliteNoise(rawClause)
  s = s.split(/[。！？!?\n]/)[0]?.trim() ?? s
  s = s
    .replace(
      /[，,；;：:、](?:不然|否则|因为|比如|例如|我的初步想法|类似|这样可以|以便|用于|避免|防止|确保).*$/u,
      '',
    )
    .trim()
  s = s.replace(/（[^）]{6,}）|\([^)]{10,}\)/g, '').trim()
  s = s.replace(/^[0-9]+[.)、．]\s*/, '').trim()
  s = s.replace(/[-—–·:：,，。！？!?；;…\s]+$/g, '').trim()
  if (!s) return ''
  if (measureTitleDisplayWidth(s) <= maxWidth) return s

  const commaParts = s
    .split(/[，,、]/)
    .map(p => p.trim())
    .filter(Boolean)
  if (
    commaParts.length > 1 &&
    measureTitleDisplayWidth(commaParts[0]!) >= 6 &&
    measureTitleDisplayWidth(commaParts[0]!) <= maxWidth
  ) {
    return commaParts[0]!
  }
  return truncateByDisplayWidth(s, maxWidth)
}

function extractConciseFeatureFromPrompt(
  prompt: string,
  maxWidth = DEFAULT_TITLE_MAX_DISPLAY_WIDTH,
): string {
  const lines = prompt
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(Boolean)

  const numberedItems: string[] = []
  for (const line of lines) {
    const m = line.match(/^(?:[-*•]|[0-9]+[.)、．])\s*(.+)$/)
    if (m?.[1]) {
      const clause = trimConciseClause(m[1], 14)
      if (clause.length >= 2) numberedItems.push(clause)
    }
  }
  if (numberedItems.length >= 2) {
    const first = numberedItems[0]!
    const second = numberedItems[1]!
    const combined = `${first}与${second}`
    if (measureTitleDisplayWidth(combined) <= maxWidth) return combined
    const halfBudget = Math.max(8, Math.floor((maxWidth - 2) / 2))
    return `${truncateByDisplayWidth(first, halfBudget)}与${truncateByDisplayWidth(second, halfBudget)}`
  }

  const primaryLine =
    lines.find(l => trimConciseClause(l, maxWidth).length >= 3) ?? lines[0] ?? prompt
  return trimConciseClause(primaryLine, maxWidth)
}

function escapeRegExp(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}

function stripLeadingPrefixToken(
  text: string,
  token: string,
): { stripped: boolean; next: string } {
  const cleanToken = token.trim()
  if (!cleanToken) return { stripped: false, next: text }

  const escaped = escapeRegExp(cleanToken)
  // Match `[scope] ...` / `【scope】...`
  const bracketRe = new RegExp(`^[\\[【(（]${escaped}[\\]】)）]\\s*[-—–·/:：]?\\s*(.+)$`, 'i')
  const bracketMatch = text.match(bracketRe)
  if (bracketMatch?.[1] && bracketMatch[1].trim().length >= 2) {
    return { stripped: true, next: bracketMatch[1].trim() }
  }

  // Match `scope-...` / `scope: ...` / `scope/...` / `scope·...` (requires explicit delimiter, never strips normal words separated by space)
  const delimRe = new RegExp(`^${escaped}\\s*[-—–·/:：]\\s*(.+)$`, 'i')
  const delimMatch = text.match(delimRe)
  if (delimMatch?.[1] && delimMatch[1].trim().length >= 2) {
    return { stripped: true, next: delimMatch[1].trim() }
  }

  return { stripped: false, next: text }
}

function unwrapMatchingEnclosures(text: string): string {
  const pairs: Array<[string, string]> = [
    ['"', '"'],
    ["'", "'"],
    ['`', '`'],
    ['「', '」'],
    ['『', '』'],
    ['【', '】'],
    ['[', ']'],
    ['《', '》'],
  ]
  let current = text.trim()
  for (let pass = 0; pass < 3; pass++) {
    let changed = false
    for (const [open, close] of pairs) {
      if (current.length >= 2 && current.startsWith(open) && current.endsWith(close)) {
        // Avoid unwrapping `[tag] body [end]` where the opening bracket closes before the end
        const inner = current.slice(open.length, current.length - close.length)
        if (open !== close && inner.includes(close)) continue
        current = inner.trim()
        changed = true
      }
    }
    if (!changed) break
  }
  return current
}

/**
 * Sanitizes a raw model or heuristic session title into a crisp, Claude-style single-line title:
 * - Strips markdown, quotes, labels ("标题："), and trailing punctuation
 * - Defensively removes stubborn `<scope>-<module>-` / `[scope]` prefixes so titles stay clean
 * - Enforces concise visual display width (`DEFAULT_TITLE_MAX_DISPLAY_WIDTH = 28`, ~14 CJK chars / ~28 ASCII chars)
 */
export function sanitizeSessionTitle(
  raw: string,
  opts?: {
    scope?: string
    candidateModules?: string[]
    maxDisplayWidth?: number
    maxLength?: number
  },
): string {
  const maxDisplayWidth = opts?.maxDisplayWidth ?? DEFAULT_TITLE_MAX_DISPLAY_WIDTH
  let line =
    raw
      .split(/\r?\n/)
      .map(l => l.trim())
      .find(Boolean) ?? ''

  line = line
    .replace(/^#+\s*/, '')
    .replace(/^(?:标题|会话标题|推荐标题|精简标题|title|session\s*title)\s*[:：]\s*/i, '')
    .replace(/^[-*•\d.)]+\s+/, '')
    .replace(/[*_`]+/g, '')
    .replace(/\s+/g, ' ')
    .trim()
  line = unwrapMatchingEnclosures(line)

  if (!line) return ''

  // Defensively strip `<scope>-` (up to twice for repeated scopes like `lework-lework-...`)
  let strippedScope = false
  if (opts?.scope) {
    for (let i = 0; i < 2; i++) {
      const res = stripLeadingPrefixToken(line, opts.scope)
      if (!res.stripped) break
      strippedScope = true
      line = res.next
    }
  }

  // Strip a following structural/module prefix like `sidebar-`, `hub-`, `downloader-`, `通用-`
  const moduleCandidates = new Set<string>(STRUCTURAL_PREFIX_TOKENS)
  for (const mod of opts?.candidateModules ?? []) {
    if (mod.trim()) moduleCandidates.add(mod.trim().toLowerCase())
  }
  const leadingPrefixMatch = line.match(/^([A-Za-z0-9_\u4e00-\u9fa5]{2,18})\s*[-—–·/:：]\s*(.+)$/)
  if (leadingPrefixMatch?.[1] && leadingPrefixMatch[2]) {
    const head = leadingPrefixMatch[1].trim()
    const headLower = head.toLowerCase()
    const tail = leadingPrefixMatch[2].trim()
    const isKnownStructural = STRUCTURAL_PREFIX_TOKENS.has(headLower)
    const isScopeFollowedModule =
      strippedScope &&
      (moduleCandidates.has(headLower) || /^[a-z][a-z0-9_]{1,15}$/.test(head))
    if (tail.length >= 2 && (isKnownStructural || isScopeFollowedModule)) {
      line = tail
    }
  }

  line = unwrapMatchingEnclosures(line)
    .replace(/[。！？!?；;….,，:：\-—–·\s]+$/g, '')
    .replace(/^[-—–·:：\s]+/g, '')
    .trim()

  if (!line) return ''

  line = truncateByDisplayWidth(line, maxDisplayWidth)
  if (typeof opts?.maxLength === 'number' && opts.maxLength > 0 && line.length > opts.maxLength) {
    line = line.slice(0, opts.maxLength).replace(/[-—–·:：,，、\s]+$/g, '').trim()
  }

  return line
}

export function generateHeuristicSessionTitle(
  meta: SessionMeta,
  events: AgentEvent[],
  homeDir?: string,
): { title: string; signals: SessionTitleSignals } | null {
  const signals = extractSessionTitleSignals(meta, events, homeDir)
  const primaryPrompt = signals.userPrompts[0]
  const latestPrompt = signals.userPrompts[signals.userPrompts.length - 1]
  const rawFeatureSource =
    primaryPrompt ?? latestPrompt ?? signals.planHints[0] ?? signals.assistantSummary

  if (!rawFeatureSource) return null

  let feature = extractConciseFeatureFromPrompt(rawFeatureSource, DEFAULT_TITLE_MAX_DISPLAY_WIDTH)
  if ((!feature || feature.length < 2) && latestPrompt && latestPrompt !== rawFeatureSource) {
    feature = extractConciseFeatureFromPrompt(latestPrompt, DEFAULT_TITLE_MAX_DISPLAY_WIDTH)
  }
  if (!feature || feature.length < 2) return null

  const title = sanitizeSessionTitle(feature, {
    scope: signals.scope,
    candidateModules: signals.candidateModules,
    maxDisplayWidth: DEFAULT_TITLE_MAX_DISPLAY_WIDTH,
  })
  if (!title) return null
  return { title, signals }
}

const TITLE_SYSTEM_PROMPT = [
  '你是会话标题命名助手，请对标 Claude 的会话标题风格，根据对话内容生成一个简短、自然、直达主题的会话标题。',
  '严格遵守以下规则：',
  '1. 严禁添加任何前缀：不要加项目名、仓库名、目录名、模块名或连字符层级前缀（绝不要输出“lework-sidebar-xxx”“hub-xxx”“[项目] xxx”“标题：xxx”）。',
  '2. 极简精准：中文 4-12 个字（最多 14 个字），英文 3-6 个词（最多 28 个字符）；与用户主要语言保持一致。',
  '3. 直接概括核心任务或主题（如“优化侧边栏项目分组”“修复 AGY 会话隔离”“新增文件附件上传”“Fix Tailscale handshake”），避免“帮我看看”“代码优化”“问题排查”等空泛表述。',
  '4. 只输出标题这一行本身，不要引号、不要 Markdown、不要表情符号、不要解释、不要末尾标点。',
].join('\n')

function buildLlmTitleUserMessage(signals: SessionTitleSignals, currentAutoTitle?: string): string {
  const lines: string[] = []
  if (signals.userPrompts.length > 0) {
    lines.push(
      `用户消息:\n${signals.userPrompts
        .slice(0, 3)
        .map((p, idx) => `${idx + 1}. ${p.replace(/\s+/g, ' ').trim().slice(0, 240)}`)
        .join('\n')}`,
    )
  }
  if (signals.planHints.length > 0) {
    lines.push(`执行计划: ${signals.planHints.slice(0, 4).join(' / ')}`)
  }
  if (signals.touchedFiles.length > 0) {
    const fileNames = [
      ...new Set(signals.touchedFiles.map(f => path.posix.basename(f)).filter(Boolean)),
    ].slice(0, 5)
    if (fileNames.length > 0) {
      lines.push(`相关文件: ${fileNames.join(', ')}`)
    }
  }
  if (signals.assistantSummary) {
    lines.push(`助手进展: ${signals.assistantSummary.slice(0, 200)}`)
  }
  if (currentAutoTitle) {
    lines.push(`当前标题: ${currentAutoTitle}`)
  }
  lines.push('请直接输出一个简短自然的会话标题（不带项目或模块前缀，仅一行）：')
  return lines.join('\n')
}

export function resolveHostAutoTitleFallbackCandidate(opts: {
  homeDir: string
  env?: NodeJS.ProcessEnv
  allowProcessEnv?: boolean
  allowClaudeCli?: boolean
  claudeCliEnv?: NodeJS.ProcessEnv
}): ResolvedTitleModelCandidate | undefined {
  const processEnv = opts.allowProcessEnv ? (opts.env ?? process.env) : undefined

  // 1. Check host `~/.claude/settings.json` env credentials (e.g. Anthropic API / third-party Anthropic-compatible endpoint)
  const claudeLocal = readClaudeLocalSettings(opts.homeDir)
  const localEnv = claudeLocal.env
  const localAnthropicKey =
    localEnv?.ANTHROPIC_API_KEY?.trim() || localEnv?.ANTHROPIC_AUTH_TOKEN?.trim()
  if (localAnthropicKey) {
    const baseUrl = localEnv?.ANTHROPIC_BASE_URL?.trim() || 'https://api.anthropic.com'
    const isCustomBase = Boolean(
      localEnv?.ANTHROPIC_BASE_URL?.trim() && !/api\.anthropic\.com/i.test(baseUrl),
    )
    const modelId =
      localEnv?.ANTHROPIC_DEFAULT_HAIKU_MODEL?.trim() ||
      localEnv?.ANTHROPIC_SMALL_FAST_MODEL?.trim() ||
      (isCustomBase ? localEnv?.ANTHROPIC_MODEL?.trim() : undefined) ||
      'claude-haiku-4-5'
    return {
      kind: 'http',
      providerId: 'claude_local_env',
      providerName: 'Claude Local Settings',
      baseUrl,
      apiKey: localAnthropicKey,
      wireApis: ['anthropic-messages'],
      modelId,
    }
  }

  // 2. Check shell environment variables (ANTHROPIC_API_KEY / ANTHROPIC_AUTH_TOKEN / OPENAI_API_KEY)
  if (processEnv) {
    const envAnthropicKey =
      processEnv.ANTHROPIC_API_KEY?.trim() || processEnv.ANTHROPIC_AUTH_TOKEN?.trim()
    if (envAnthropicKey) {
      const baseUrl = processEnv.ANTHROPIC_BASE_URL?.trim() || 'https://api.anthropic.com'
      const isCustomBase = Boolean(
        processEnv.ANTHROPIC_BASE_URL?.trim() && !/api\.anthropic\.com/i.test(baseUrl),
      )
      const modelId =
        processEnv.ANTHROPIC_DEFAULT_HAIKU_MODEL?.trim() ||
        processEnv.ANTHROPIC_SMALL_FAST_MODEL?.trim() ||
        (isCustomBase ? processEnv.ANTHROPIC_MODEL?.trim() : undefined) ||
        'claude-haiku-4-5'
      return {
        kind: 'http',
        providerId: 'env_anthropic',
        providerName: 'Anthropic Env',
        baseUrl,
        apiKey: envAnthropicKey,
        wireApis: ['anthropic-messages'],
        modelId,
      }
    }
    const envOpenAiKey = processEnv.OPENAI_API_KEY?.trim()
    if (envOpenAiKey) {
      return {
        kind: 'http',
        providerId: 'env_openai',
        providerName: 'OpenAI Env',
        baseUrl: processEnv.OPENAI_BASE_URL?.trim() || 'https://api.openai.com/v1',
        apiKey: envOpenAiKey,
        wireApis: ['openai-chat'],
        modelId: 'gpt-4o-mini',
      }
    }
  }

  // 3. Fallback to local Claude Code CLI (`claude -p --model haiku --no-session-persistence ...`)
  if (opts.allowClaudeCli) {
    const claudeBin = findExecutable('claude')
    if (claudeBin) {
      return {
        kind: 'claude-cli',
        providerId: 'sub_claude',
        providerName: 'Claude Code CLI',
        binaryPath: claudeBin,
        modelId: 'haiku',
        env: opts.claudeCliEnv,
      }
    }
  }

  return undefined
}

async function callHttpWireApi(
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
        max_tokens: 48,
        temperature: 0.2,
        system: TITLE_SYSTEM_PROMPT,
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
        instructions: TITLE_SYSTEM_PROMPT,
        input: userMessage,
        max_output_tokens: 48,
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
        temperature: 0.2,
        max_tokens: 48,
        messages: [
          { role: 'system', content: TITLE_SYSTEM_PROMPT },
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

function orderedWireApisForCandidate(candidate: HttpTitleModelCandidate): WireApi[] {
  const supported = candidate.wireApis.filter(
    (w): w is WireApi =>
      w === 'openai-chat' || w === 'openai-responses' || w === 'anthropic-messages',
  )
  if (supported.length <= 1) return supported

  const preferAnthropic =
    /^claude-/i.test(candidate.modelId) && supported.includes('anthropic-messages')
  if (preferAnthropic) {
    return ['anthropic-messages', ...supported.filter(w => w !== 'anthropic-messages')]
  }
  if (supported.includes('openai-chat')) {
    return ['openai-chat', ...supported.filter(w => w !== 'openai-chat')]
  }
  return supported
}

export type ClaudeCliTitleExecutor = (params: {
  binaryPath: string
  args: string[]
  stdinText: string
  env: NodeJS.ProcessEnv
  signal: AbortSignal
}) => Promise<string | null>

function defaultExecClaudeCli(params: {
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
      if (stdout.length < 4_096) stdout += chunk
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

export async function generateLlmSessionTitle(
  candidate: ResolvedTitleModelCandidate,
  signals: SessionTitleSignals,
  opts?: {
    currentAutoTitle?: string
    timeoutMs?: number
    signal?: AbortSignal
    fetchImpl?: typeof fetch
    execClaudeCliImpl?: ClaudeCliTitleExecutor
  },
): Promise<string | null> {
  const userMessage = buildLlmTitleUserMessage(signals, opts?.currentAutoTitle)
  const ctl = new AbortController()
  const defaultTimeout = candidate.kind === 'claude-cli' ? 12_000 : 7_000
  const timeoutMs = opts?.timeoutMs ?? defaultTimeout
  const timer = setTimeout(() => ctl.abort(), timeoutMs)
  timer.unref?.()
  const onExternalAbort = () => ctl.abort()
  opts?.signal?.addEventListener('abort', onExternalAbort, { once: true })

  try {
    let rawText: string | undefined

    if (candidate.kind === 'claude-cli') {
      const execFn = opts?.execClaudeCliImpl ?? defaultExecClaudeCli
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
        TITLE_SYSTEM_PROMPT,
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
      const wireApis = orderedWireApisForCandidate(candidate)
      for (const wireApi of wireApis) {
        if (ctl.signal.aborted) break
        try {
          const text = await callHttpWireApi(wireApi, candidate, userMessage, ctl.signal, fetchFn)
          if (text && text.trim()) {
            rawText = text
            break
          }
        } catch {
          // Try next wireApi if available
        }
      }
    }

    if (!rawText || !rawText.trim()) return null
    const sanitized = sanitizeSessionTitle(rawText, {
      scope: signals.scope,
      candidateModules: signals.candidateModules,
      maxDisplayWidth: DEFAULT_TITLE_MAX_DISPLAY_WIDTH,
    })
    return sanitized || null
  } catch {
    return null
  } finally {
    clearTimeout(timer)
    opts?.signal?.removeEventListener('abort', onExternalAbort)
  }
}

export function shouldAttemptAutoTitleRefresh(opts: {
  hasCustomTitle: boolean
  hasNativeTitle?: boolean
  isHostSession?: boolean
  existingAutoTitle?: string
  existingSource?: AutoTitleSource
  existingSignalCount?: number
  lastUpdatedAt?: number
  currentSignalCount: number
  hasLlmCandidate: boolean
  force?: boolean
  now?: number
}): { shouldRunHeuristic: boolean; shouldRunLlm: boolean } {
  if (opts.hasCustomTitle && !opts.force) {
    return { shouldRunHeuristic: false, shouldRunLlm: false }
  }
  if (opts.hasNativeTitle && !opts.force) {
    return { shouldRunHeuristic: false, shouldRunLlm: false }
  }
  if (opts.currentSignalCount <= 0) {
    return { shouldRunHeuristic: false, shouldRunLlm: false }
  }
  if (opts.force) {
    return { shouldRunHeuristic: !opts.hasLlmCandidate, shouldRunLlm: opts.hasLlmCandidate }
  }

  const now = opts.now ?? Date.now()
  const prevCount = opts.existingSignalCount ?? 0
  const hasExisting = Boolean(opts.existingAutoTitle?.trim())
  const cooldownElapsed = !opts.lastUpdatedAt || now - opts.lastUpdatedAt >= 60_000

  // Never downgrade host sessions with crude heuristic strings; host sessions only auto-title via AI model.
  const shouldRunHeuristic = !opts.isHostSession && !hasExisting

  // Once an AI title is generated from rich context, keep it stable (just like Claude) instead of
  // jittering on every turn; only refine once if the initial AI title was generated from a single sparse signal.
  const needsInitialOrUpgradeLlm = !hasExisting || opts.existingSource !== 'llm'
  const shouldRefineSparseLlm =
    !opts.isHostSession &&
    opts.existingSource === 'llm' &&
    prevCount <= 1 &&
    opts.currentSignalCount >= 4 &&
    cooldownElapsed

  const shouldRunLlm =
    opts.hasLlmCandidate && (needsInitialOrUpgradeLlm || shouldRefineSparseLlm)

  return { shouldRunHeuristic, shouldRunLlm }
}
