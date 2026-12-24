import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import type { AgentEvent, SessionMeta, SubagentSummary } from '@lework/protocol'

export type NativeHostTitleKind = 'custom' | 'ai' | 'prompt'

export interface HostTranscriptEntry {
  meta: SessionMeta
  filePath: string
  nativeId: string
  nativeTitleKind?: NativeHostTitleKind
}

export interface PendingAskQuestionItem {
  question: string
  options: string[]
  isMultiSelect: boolean
}

export interface PendingAskQuestionPrompt {
  toolCallId: string
  questions: PendingAskQuestionItem[]
}

export function parseAskQuestionArgs(rawArgs: unknown): PendingAskQuestionItem[] {
  let obj: Record<string, unknown> | null = null
  if (typeof rawArgs === 'string') {
    const trimmed = rawArgs.trim()
    if (!trimmed.startsWith('{')) return []
    try {
      const parsed = JSON.parse(trimmed) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        obj = parsed as Record<string, unknown>
      }
    } catch {
      return []
    }
  } else if (rawArgs && typeof rawArgs === 'object' && !Array.isArray(rawArgs)) {
    obj = rawArgs as Record<string, unknown>
  }
  if (!obj || !Array.isArray(obj.questions)) return []

  const out: PendingAskQuestionItem[] = []
  for (const item of obj.questions) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) continue
    const qObj = item as Record<string, unknown>
    const question = typeof qObj.question === 'string' ? qObj.question.trim() : ''
    if (!question) continue
    const rawOpts = Array.isArray(qObj.options) ? qObj.options : []
    const options = rawOpts
      .map(o => (typeof o === 'string' ? o.trim() : ''))
      .filter(Boolean)
    const isMultiSelect =
      qObj.is_multi_select === true || qObj.isMultiSelect === true
    out.push({ question, options, isMultiSelect })
  }
  return out
}

export interface CachedTranscript {
  mtimeMs: number
  size: number
  auxMtimeMs?: number
  auxSize?: number
  events: AgentEvent[]
  extraWorkspaces: string[]
  isRunning: boolean
  turnStartedAt?: number
  queuedPrompts?: string[]
  lastUserInputTs?: number
  recentUserTexts?: string[]
  model?: string
  reasoningEffort?: SessionMeta['reasoningEffort']
  pendingAskQuestion?: PendingAskQuestionPrompt
}

export interface ParsedHostTranscript {
  events: AgentEvent[]
  workspaces: string[]
  isRunning: boolean
  turnStartedAt?: number
  queuedPrompts?: string[]
  lastUserInputTs?: number
  recentUserTexts?: string[]
  model?: string
  reasoningEffort?: SessionMeta['reasoningEffort']
  pendingAskQuestion?: PendingAskQuestionPrompt
}

export function collectRecentFiles(
  rootDir: string,
  predicate: (p: string) => boolean,
  limit?: number,
): Array<{ path: string; mtimeMs: number; birthtimeMs: number }> {
  const found: Array<{ path: string; mtimeMs: number; birthtimeMs: number }> = []
  const stack = [rootDir]
  while (stack.length > 0) {
    const dir = stack.pop()!
    let entries: fs.Dirent[]
    try {
      entries = fs.readdirSync(dir, { withFileTypes: true })
    } catch {
      continue
    }
    for (const e of entries) {
      const full = path.join(dir, e.name)
      if (e.isDirectory()) {
        stack.push(full)
      } else if (e.isFile() && predicate(full)) {
        try {
          const st = fs.statSync(full)
          found.push({ path: full, mtimeMs: st.mtimeMs, birthtimeMs: st.birthtimeMs })
        } catch {
          // ignore
        }
      }
    }
  }
  found.sort((a, b) => b.mtimeMs - a.mtimeMs)
  return limit === undefined ? found : found.slice(0, limit)
}

export function readFirstAndLastLines(
  filePath: string,
  firstCount: number,
  lastCount: number,
  maxBytes = 48 * 1024,
): { first: string[]; last: string[] } {
  const st = fs.statSync(filePath)
  const chunkSize = Math.min(st.size, maxBytes)
  const fd = fs.openSync(filePath, 'r')
  try {
    const headBuf = Buffer.alloc(chunkSize)
    fs.readSync(fd, headBuf, 0, chunkSize, 0)
    const first = headBuf.toString('utf8').split('\n').filter(Boolean).slice(0, firstCount)
    if (lastCount === 0) return { first, last: [] }

    if (st.size <= chunkSize) {
      const all = headBuf.toString('utf8').split('\n').filter(Boolean)
      return { first, last: all.slice(-lastCount) }
    }
    const tailBuf = Buffer.alloc(chunkSize)
    fs.readSync(fd, tailBuf, 0, chunkSize, st.size - chunkSize)
    const last = tailBuf.toString('utf8').split('\n').slice(1).filter(Boolean).slice(-lastCount)
    return { first, last }
  } finally {
    fs.closeSync(fd)
  }
}

export function readFullSessionLines(filePath: string): string[] {
  const st = fs.statSync(filePath)
  const maxBytes = 24 * 1024 * 1024
  const fd = fs.openSync(filePath, 'r')
  try {
    const offset = Math.max(0, st.size - maxBytes)
    const len = st.size - offset
    const buf = Buffer.alloc(len)
    fs.readSync(fd, buf, 0, len, offset)
    const lines = buf.toString('utf8').split('\n')
    const clean = offset > 0 ? lines.slice(1) : lines
    return clean.filter(Boolean)
  } finally {
    fs.closeSync(fd)
  }
}

function resolveHomeAliases(homeDir: string): string[] {
  const aliases = [homeDir]
  try {
    const real = fs.realpathSync(homeDir)
    if (real && !aliases.includes(real)) aliases.push(real)
  } catch {
    // ignore missing homeDir
  }
  return aliases
}

export function isFilesystemRoot(dirPath: string): boolean {
  const trimmed = dirPath.trim()
  if (!trimmed) return false
  const resolved = path.resolve(trimmed)
  return path.parse(resolved).root === resolved
}

const DARWIN_PER_USER_TEMP_RE = /^\/(?:private\/)?var\/folders\/[^/]+\/[^/]+\/T(?:\/|$)/

function stripTrailingSeparators(p: string): string {
  const resolved = path.resolve(p)
  const root = path.parse(resolved).root
  if (resolved === root) return resolved
  return resolved.replace(/[\\/]+$/, '')
}

function normalizePathWithExistingAncestor(rawPath: string): string[] {
  const trimmed = rawPath.trim()
  if (!trimmed) return []
  const resolved = stripTrailingSeparators(trimmed)
  const out = [resolved]

  // Walk up to the deepest existing ancestor so deleted subdirs under symlinked roots
  // (e.g. `/tmp/...` -> `/private/tmp/...`, `/var/folders/.../T/...` -> `/private/var/folders/.../T/...`)
  // still normalize to their canonical root prefix.
  const trailingSegments: string[] = []
  let probe = resolved
  while (probe) {
    try {
      const realProbe = stripTrailingSeparators(fs.realpathSync(probe))
      const canonical =
        trailingSegments.length > 0
          ? stripTrailingSeparators(path.join(realProbe, ...trailingSegments.toReversed()))
          : realProbe
      if (!out.includes(canonical)) out.push(canonical)
      break
    } catch {
      const parent = path.dirname(probe)
      if (parent === probe) break
      trailingSegments.push(path.basename(probe))
      probe = parent
    }
  }
  return out
}

function isSameOrSubpath(candidate: string, root: string): boolean {
  if (process.platform === 'win32') {
    const c = candidate.toLowerCase()
    const r = root.toLowerCase()
    return c === r || c.startsWith(r + path.sep)
  }
  return candidate === root || candidate.startsWith(root + path.sep)
}

let cachedDefaultTempRootsKey = ''
let cachedDefaultTempRoots: string[] = []

function resolveDefaultEphemeralTempRoots(): string[] {
  const key = `${process.platform}\0${os.tmpdir()}\0${process.env.TMPDIR ?? ''}\0${process.env.TEMP ?? ''}\0${process.env.TMP ?? ''}`
  if (key === cachedDefaultTempRootsKey && cachedDefaultTempRoots.length > 0) {
    return cachedDefaultTempRoots
  }
  const rawRoots: string[] = [os.tmpdir()]
  if (process.env.TMPDIR) rawRoots.push(process.env.TMPDIR)
  if (process.platform === 'win32') {
    if (process.env.TEMP) rawRoots.push(process.env.TEMP)
    if (process.env.TMP) rawRoots.push(process.env.TMP)
  } else {
    rawRoots.push('/tmp', '/private/tmp')
  }
  const seen = new Set<string>()
  const out: string[] = []
  for (const raw of rawRoots) {
    for (const variant of normalizePathWithExistingAncestor(raw)) {
      if (!variant || isFilesystemRoot(variant) || seen.has(variant)) continue
      seen.add(variant)
      out.push(variant)
    }
  }
  cachedDefaultTempRootsKey = key
  cachedDefaultTempRoots = out
  return out
}

/**
 * Returns `true` when `rawPath` points to an OS temporary directory (`$TMPDIR`, `/tmp`,
 * `/private/tmp`, macOS `/var/folders/.../T`, or any existing/deleted subdirectory beneath them).
 *
 * When `homeDir` itself lives under an implicitly detected temp root (such as isolated unit tests
 * using `fakeHome = mkdtempSync(os.tmpdir())`), paths inside `homeDir` and sibling test dirs under
 * that same root are preserved so sandboxed tests are unaffected. Explicit `tempRoots` overrides
 * always apply to any path outside `homeDir`.
 */
export function isEphemeralTempWorkspacePath(
  rawPath: string,
  homeDir = os.homedir(),
  tempRoots?: string[],
): boolean {
  const trimmed = rawPath.trim()
  if (!trimmed) return false
  const candidateVariants = normalizePathWithExistingAncestor(trimmed)
  if (candidateVariants.length === 0) return false

  const homeVariants = new Set<string>()
  for (const alias of resolveHomeAliases(homeDir)) {
    for (const v of normalizePathWithExistingAncestor(alias)) {
      homeVariants.add(v)
    }
  }
  for (const c of candidateVariants) {
    for (const h of homeVariants) {
      if (isSameOrSubpath(c, h)) return false
    }
  }

  const explicitRoots = tempRoots !== undefined
  const roots = explicitRoots
    ? [
        ...new Set(
          tempRoots
            .flatMap(r => normalizePathWithExistingAncestor(r))
            .filter(r => r && !isFilesystemRoot(r)),
        ),
      ]
    : resolveDefaultEphemeralTempRoots()

  const homeInsideAnyTempRoot =
    !explicitRoots &&
    [...homeVariants].some(
      h =>
        roots.some(root => isSameOrSubpath(h, root)) ||
        (process.platform !== 'win32' && DARWIN_PER_USER_TEMP_RE.test(h)),
    )

  for (const root of roots) {
    for (const c of candidateVariants) {
      if (homeInsideAnyTempRoot) {
        // Under isolated unit tests where fakeHome itself lives inside an OS temp root, only treat
        // bare OS temp roots (e.g. exact `/var/folders/.../T` or `/tmp`) as ephemeral by default
        // so fixture paths like `/tmp/demo` or sibling mkdtempSync project dirs stay intact.
        if (c === root) return true
      } else if (isSameOrSubpath(c, root)) {
        return true
      }
    }
  }

  // Fallback for macOS per-user temp dirs when Hub (`launchd`) and a shell have different `$TMPDIR`.
  if (!explicitRoots && !homeInsideAnyTempRoot && process.platform !== 'win32') {
    for (const c of candidateVariants) {
      if (DARWIN_PER_USER_TEMP_RE.test(c)) return true
    }
  }

  return false
}

/**
 * Returns `true` when `rawCandidates` has at least one explicit workspace path and every explicit
 * path resolves to an ephemeral OS temp directory.
 */
export function isEphemeralOnlyWorkspaceList(
  rawCandidates: string[],
  homeDir = os.homedir(),
  tempRoots?: string[],
): boolean {
  const explicit = rawCandidates.map(c => c.trim()).filter(Boolean)
  if (explicit.length === 0) return false
  return explicit.every(c => isEphemeralTempWorkspacePath(c, homeDir, tempRoots))
}

export function extractProjectRootFromToolInput(
  args: Record<string, unknown> | undefined,
  sink: string[],
  homeDir = os.homedir(),
): void {
  if (!args) return
  const rawPath = (args.Path ?? args.path ?? args.file_path ?? args.Cwd ?? args.cwd) as unknown
  if (typeof rawPath !== 'string' || !rawPath.startsWith('/')) return
  const homeAliases = resolveHomeAliases(homeDir)
  const pathCandidates = [rawPath]
  try {
    const realRaw = fs.realpathSync(rawPath)
    if (realRaw && !pathCandidates.includes(realRaw)) pathCandidates.push(realRaw)
  } catch {
    try {
      const realParent = fs.realpathSync(path.dirname(rawPath))
      const combined = path.join(realParent, path.basename(rawPath))
      if (!pathCandidates.includes(combined)) pathCandidates.push(combined)
    } catch {
      // ignore non-existent paths
    }
  }
  for (const candidatePath of pathCandidates) {
    for (const alias of homeAliases) {
      for (const bucket of ['my-projects', 'projects', 'repos', 'code', 'work', 'personal']) {
        const prefix = path.join(alias, bucket) + path.sep
        if (candidatePath.startsWith(prefix)) {
          const rest = candidatePath.slice(prefix.length)
          const repoName = rest.split(path.sep)[0]
          if (repoName && !repoName.startsWith('.')) {
            sink.push(path.join(alias, bucket, repoName))
          }
          return
        }
      }
    }
  }
}

export function mergeUniqueWorkspaces(
  candidates: string[],
  homeDir = os.homedir(),
  tempRoots?: string[],
): string[] {
  const out: string[] = []
  const seenReal = new Set<string>()
  const homeDirs = new Set<string>()
  for (const alias of resolveHomeAliases(homeDir)) {
    homeDirs.add(alias)
    try {
      homeDirs.add(fs.realpathSync(alias))
    } catch {
      // ignore missing home dir
    }
  }

  const specific: string[] = []
  const homeFallbacks: string[] = []
  const ephemeralFallbacks: string[] = []

  for (const raw of candidates) {
    if (!raw) continue
    try {
      const real = fs.realpathSync(raw)
      if (!fs.statSync(real).isDirectory()) continue
      if (isFilesystemRoot(real)) continue
      if (seenReal.has(real)) continue
      seenReal.add(real)
      if (homeDirs.has(real)) {
        homeFallbacks.push(real)
      } else if (isEphemeralTempWorkspacePath(real, homeDir, tempRoots)) {
        ephemeralFallbacks.push(real)
      } else {
        specific.push(real)
      }
    } catch {
      // ignore missing path
    }
  }
  out.push(...specific)
  if (out.length === 0 && homeFallbacks.length > 0) {
    out.push(homeFallbacks[0]!)
  }
  if (out.length === 0 && ephemeralFallbacks.length > 0) {
    out.push(ephemeralFallbacks[0]!)
  }
  return out
}

/**
 * Merges supplementary workspace paths onto an already-resolved primary `cwd` without allowing
 * incidental tool-call paths discovered during transcript parsing to displace the primary `cwd`
 * (which would cause sidebar project grouping to jump on session open or Hub restart).
 *
 * When `primaryCwd` is missing, unreadable, or filesystem root (`/`), falls back to
 * `mergeUniqueWorkspaces`.
 */
export function mergeWorkspacesPreservingPrimary(
  primaryCwd: string | undefined,
  extraCandidates: string[],
  homeDir = os.homedir(),
  tempRoots?: string[],
): string[] {
  const extras = mergeUniqueWorkspaces(extraCandidates, homeDir, tempRoots)
  const rawPrimary = primaryCwd?.trim()
  if (!rawPrimary || isFilesystemRoot(rawPrimary)) {
    return extras
  }
  let realPrimary: string | undefined
  try {
    const resolved = fs.realpathSync(rawPrimary)
    if (fs.statSync(resolved).isDirectory() && !isFilesystemRoot(resolved)) {
      realPrimary = resolved
    }
  } catch {
    // ignore missing or non-directory primaryCwd; fall back to extras
  }
  if (!realPrimary) {
    return extras
  }
  if (
    isEphemeralTempWorkspacePath(realPrimary, homeDir, tempRoots) &&
    extras.some(candidate => !isEphemeralTempWorkspacePath(candidate, homeDir, tempRoots))
  ) {
    return extras
  }
  const out = [realPrimary]
  const seen = new Set<string>([realPrimary])
  for (const candidate of extras) {
    if (seen.has(candidate)) continue
    seen.add(candidate)
    out.push(candidate)
  }
  return out
}

export function classifyRawToolCall(
  rawName: string,
  rawInput?: string,
): {
  title: string
  kind: 'read' | 'edit' | 'delete' | 'move' | 'search' | 'execute' | 'think' | 'fetch' | 'other'
  input?: string
} {
  const short = rawName.replace(/^default_api:/, '')
  const lower = short.toLowerCase()

  // Detect Skill invocations either directly (`Skill`) or when reading `.../skills/<name>/SKILL.md`
  if (lower === 'skill' || lower === 'use_skill') {
    return { title: 'Skill', kind: 'other', input: rawInput }
  }
  if (rawInput) {
    const skillMatch = rawInput.match(/\/skills\/([A-Za-z0-9_.-]+)\/SKILL\.md/i)
    if (skillMatch?.[1]) {
      return {
        title: 'Skill',
        kind: 'other',
        input: JSON.stringify({ skill: skillMatch[1], raw: rawInput.slice(0, 600) }),
      }
    }
  }

  if (
    lower === 'bash' ||
    lower === 'run_command' ||
    lower === 'exec_command' ||
    lower === 'shell' ||
    lower === 'shell_command' ||
    lower === 'terminal'
  ) {
    return { title: 'Bash', kind: 'execute', input: rawInput }
  }

  if (lower === 'read' || lower === 'read_file' || lower === 'view_file') {
    return { title: 'Read', kind: 'read', input: rawInput }
  }

  if (
    lower === 'edit' ||
    lower === 'multiedit' ||
    lower === 'edit_file' ||
    lower === 'apply_patch' ||
    lower === 'replace_file_content'
  ) {
    return { title: 'Update', kind: 'edit', input: rawInput }
  }

  if (lower === 'write' || lower === 'write_file' || lower === 'create_file') {
    return { title: 'Write', kind: 'edit', input: rawInput }
  }

  if (lower === 'grep' || lower === 'glob' || lower === 'search' || lower === 'find_by_name' || lower === 'grep_search') {
    return { title: short, kind: 'search', input: rawInput }
  }

  if (lower === 'webfetch' || lower === 'websearch' || lower === 'search_web') {
    return { title: short, kind: 'fetch', input: rawInput }
  }

  if (lower === 'ask_question' || lower === 'ask question' || lower === 'askquestion') {
    return { title: 'Question', kind: 'other', input: rawInput }
  }

  if (lower === 'schedule') {
    return { title: 'Schedule', kind: 'other', input: rawInput }
  }

  if (lower === 'send_message') {
    return { title: 'Message', kind: 'other', input: rawInput }
  }

  if (lower === 'call_mcp_tool' || lower === 'read_resource' || lower === 'list_resources') {
    return { title: 'MCP', kind: 'other', input: rawInput }
  }

  if (lower === 'swarm') {
    return { title: 'Swarm', kind: 'other', input: rawInput }
  }

  if (lower === 'run_workflow') {
    return { title: 'Workflow', kind: 'other', input: rawInput }
  }

  if (
    lower === 'task' ||
    lower === 'agent' ||
    lower === 'invoke_subagent' ||
    lower === 'define_subagent' ||
    lower === 'manage_subagents'
  ) {
    return { title: 'Task', kind: 'other', input: rawInput }
  }

  return { title: short, kind: 'other', input: rawInput }
}

export type TailSignal = 'active' | 'done' | 'cancelled' | 'error' | 'unknown'

// Idle means no recent activity, not proof that the subagent finished.
export function subagentActivity(signal: TailSignal, mtimeMs: number, tool?: string): { state: SessionMeta['state']; statusText: string } {
  if (signal === 'done') return { state: 'closed', statusText: '已完成' }
  if (signal === 'cancelled') return { state: 'closed', statusText: '已取消' }
  if (signal === 'error') return { state: 'error', statusText: '执行出错' }
  if (signal === 'active' && Date.now() - mtimeMs < 90_000) return { state: 'running', statusText: tool ?? '思考中…' }
  return { state: 'idle', statusText: '已暂停 · 待确认' }
}

export function sortAndCapSubagents(list: SubagentSummary[], limit = 12): SubagentSummary[] {
  const rank = (s: SubagentSummary) => s.state === 'running' || s.state === 'waiting_permission' ? 0 : s.state === 'idle' ? 1 : 2
  return [...list]
    .sort((a, b) => rank(a) - rank(b) || b.updatedAt - a.updatedAt)
    .slice(0, limit)
}

export function describeToolActivity(rawName: string, rawInput?: string): string {
  const short = rawName.replace(/^default_api:/, '').trim()
  const lower = short.toLowerCase()
  if (lower === 'send_message') return '回报结果'
  if (lower === 'ask_question' || lower === 'ask question' || lower === 'askquestion') return '等待回答问题'
  if (lower === 'schedule') return '设置定时任务'
  if (lower === 'call_mcp_tool' || lower === 'read_resource' || lower === 'list_resources') {
    return '调用扩展工具'
  }
  if (
    lower === 'update_steps' ||
    lower === 'todowrite' ||
    lower === 'todo_write' ||
    lower === 'taskcreate' ||
    lower === 'task_create' ||
    lower === 'taskupdate' ||
    lower === 'task_update' ||
    lower === 'update_plan'
  ) {
    return '更新执行步骤'
  }
  if (lower === 'swarm') return '调度协作集群'
  if (lower === 'run_workflow') return '执行工作流'
  if (lower === 'manage_subagents') return '管理子任务'

  let argsObj: Record<string, unknown> | undefined
  if (rawInput && rawInput.trim().startsWith('{')) {
    try {
      const parsed = JSON.parse(rawInput) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        argsObj = parsed as Record<string, unknown>
      }
    } catch {
      // ignore non-json input
    }
  }

  const pickFileBase = (): string | undefined => {
    const p = argsObj?.Path ?? argsObj?.path ?? argsObj?.file_path ?? argsObj?.TargetFile
    if (typeof p !== 'string' || !p.trim()) return undefined
    const base = path.basename(p.trim())
    return base ? base.slice(0, 24) : undefined
  }

  const classified = classifyRawToolCall(short, rawInput)
  if (classified.title === 'Skill') return '加载技能'
  if (classified.title === 'Task') return '调度子任务'

  switch (classified.kind) {
    case 'execute': {
      const summary = argsObj?.toolSummary ?? argsObj?.description
      if (typeof summary === 'string' && summary.trim()) {
        const clean = summary.replace(/\s+/g, ' ').trim()
        return clean.length <= 20 ? `执行 · ${clean}` : '执行命令'
      }
      return '执行命令'
    }
    case 'edit': {
      const base = pickFileBase()
      return base ? `修改 ${base}` : '修改文件'
    }
    case 'read': {
      const base = pickFileBase()
      return base ? `查阅 ${base}` : '查阅文件'
    }
    case 'search':
      return '检索代码'
    case 'fetch':
      return '检索网络'
    default:
      return '处理中…'
  }
}

/**
 * Resolves an immutable session creation timestamp for host transcript files.
 *
 * Uses filesystem `birthtimeMs` when present and consistent with the transcript's first recorded
 * timestamp; falls back to the transcript's header timestamp when `birthtimeMs` is missing (e.g.
 * tmpfs/overlayfs on Linux) or was reset by an atomic rewrite/copy, and finally `mtimeMs`.
 */
export function resolveStableFileCreatedAt(
  birthtimeMs: number,
  mtimeMs: number,
  firstEventTs?: number,
): number {
  const validBirth = Number.isFinite(birthtimeMs) && birthtimeMs > 0 ? Math.floor(birthtimeMs) : 0
  const validFirst =
    typeof firstEventTs === 'number' && Number.isFinite(firstEventTs) && firstEventTs > 0
      ? Math.floor(firstEventTs)
      : 0
  if (validBirth > 0 && validFirst > 0) {
    return validBirth - validFirst > 5_000 ? validFirst : validBirth
  }
  if (validBirth > 0) return validBirth
  if (validFirst > 0) return validFirst
  return Math.floor(mtimeMs)
}
