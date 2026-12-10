import { execFile as execFileCb } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import {
  ErrorCode,
  type GitHubActionResult,
  type GitHubCheckBucket,
  type GitHubCheckLogResult,
  type GitHubCheckSummary,
  type GitHubInlineReviewCommentInput,
  type GitHubMergeMethod,
  type GitHubMergeableState,
  type GitHubPrChangedFile,
  type GitHubPrCheckRun,
  type GitHubPrCommit,
  type GitHubPrDetail,
  type GitHubPrDetailResult,
  type GitHubPrDiffResult,
  type GitHubPrListResult,
  type GitHubPrListStateFilter,
  type GitHubPrReview,
  type GitHubPrState,
  type GitHubPrSummary,
  type GitHubReviewDecision,
  type GitHubReviewEvent,
  type GitHubReviewThread,
} from '@lework/protocol'
import {
  HubRpcError,
  assertNotSensitive,
  resolveAllowedWorkspacePath,
} from '../security/path-guard.ts'

const MAX_PR_DIFF_BYTES = 192 * 1024
const MAX_CHECK_LOG_BYTES = 48 * 1024
const MAX_EXEC_BUFFER = 8 * 1024 * 1024
const GH_AUTH_CACHE_TTL_MS = 60_000

export interface CommandExecResult {
  status: number
  stdout: string
  stderr: string
}

export type CommandRunner = (
  bin: string,
  args: string[],
  opts: {
    cwd: string
    timeoutMs: number
    stdin?: string
    env?: NodeJS.ProcessEnv
  },
) => Promise<CommandExecResult>

const defaultRunner: CommandRunner = (bin, args, opts) =>
  new Promise(resolve => {
    const child = execFileCb(
      bin,
      args,
      {
        cwd: opts.cwd,
        encoding: 'utf8',
        timeout: opts.timeoutMs,
        maxBuffer: MAX_EXEC_BUFFER,
        env: opts.env ?? process.env,
      },
      (err, stdout, stderr) => {
        if (!err) {
          resolve({ status: 0, stdout: stdout ?? '', stderr: stderr ?? '' })
          return
        }
        const rawCode = (err as NodeJS.ErrnoException & { code?: number | string }).code
        const status = typeof rawCode === 'number' ? rawCode : 1
        const fallbackErr = stderr?.trim() ? stderr : err.message
        resolve({ status, stdout: stdout ?? '', stderr: fallbackErr ?? '' })
      },
    )
    if (opts.stdin !== undefined && child.stdin) {
      child.stdin.write(opts.stdin)
      child.stdin.end()
    }
  })

let ghAuthCache: { bin: string; available: boolean; expiresAt: number } | null = null

export function resetGitHubServiceCacheForTest(): void {
  ghAuthCache = null
}

function findGhExecutable(pathEnv = process.env.PATH ?? ''): string | null {
  const isWin = process.platform === 'win32'
  const exts = isWin ? ['.exe', '.cmd', '.bat', ''] : ['']
  const dirs = pathEnv
    .split(path.delimiter)
    .map(d => d.trim())
    .filter(Boolean)
  if (!isWin) {
    for (const fallback of ['/opt/homebrew/bin', '/usr/local/bin', '/usr/bin']) {
      if (!dirs.includes(fallback)) dirs.push(fallback)
    }
  }
  for (const dir of dirs) {
    for (const ext of exts) {
      const candidate = path.join(dir, `gh${ext}`)
      try {
        fs.accessSync(candidate, isWin ? fs.constants.F_OK : fs.constants.X_OK)
        if (fs.statSync(candidate).isFile()) return candidate
      } catch {
        // continue
      }
    }
  }
  return null
}

function ghEnv(): NodeJS.ProcessEnv {
  return {
    ...process.env,
    GH_PROMPT_DISABLED: '1',
    NO_COLOR: '1',
    CLICOLOR: '0',
  }
}

export function parseGitHubRemoteSlug(remoteUrl: string): string | null {
  const trimmed = remoteUrl.trim()
  if (!trimmed) return null

  // git@github.com:owner/repo.git or git@github-alias:owner/repo.git
  const scpMatch = trimmed.match(/^(?:[^@]+@)?([^:/]+):([^/]+\/[^/\s]+?)(?:\.git)?\/?$/)
  if (scpMatch) {
    const host = (scpMatch[1] ?? '').toLowerCase()
    const slug = scpMatch[2] ?? ''
    if (host === 'github.com' || host.endsWith('.github.com') || host.startsWith('github-')) {
      return slug
    }
    return null
  }

  // https://github.com/owner/repo(.git) or ssh://git@github.com/owner/repo(.git)
  try {
    const parsed = new URL(trimmed)
    const host = parsed.hostname.toLowerCase()
    if (host === 'github.com' || host.endsWith('.github.com')) {
      const parts = parsed.pathname
        .replace(/^\/+/, '')
        .replace(/\.git$/, '')
        .replace(/\/+$/, '')
        .split('/')
        .filter(Boolean)
      if (parts.length >= 2) {
        return `${parts[0]}/${parts[1]}`
      }
    }
  } catch {
    // not a valid URL
  }
  return null
}

export function stripAnsiCodes(input: string): string {
  // Strips CSI and OSC terminal escape sequences cleanly
  return input
    .replace(/\u001B\[[0-9;?]*[ -/]*[@-~]/g, '')
    .replace(/\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)/g, '')
    .replace(/\r\n/g, '\n')
    .replace(/\r/g, '\n')
}

export function extractActionsRunAndJob(detailsUrl: string | undefined): {
  runId?: string
  jobId?: string
} {
  if (!detailsUrl) return {}
  const match = detailsUrl.match(/\/actions\/runs\/(\d+)(?:\/job\/(\d+))?/)
  if (!match) return {}
  return {
    runId: match[1],
    ...(match[2] ? { jobId: match[2] } : {}),
  }
}

export function filterUnifiedDiffByFile(rawDiff: string, targetFilePath: string): string {
  const normalizedTarget = targetFilePath.replace(/^\/+/, '').trim()
  if (!normalizedTarget || !rawDiff) return rawDiff
  const lines = rawDiff.replace(/\r\n/g, '\n').split('\n')
  const sections: string[] = []
  let current: string[] = []
  let currentMatches = false

  const matchHeader = (headerLine: string): boolean => {
    const m = headerLine.match(/^diff --git (?:"a\/(.+?)"|a\/(\S+)) (?:"b\/(.+?)"|b\/(.+))$/)
    if (!m) return false
    const pathA = (m[1] ?? m[2] ?? '').trim()
    const pathB = (m[3] ?? m[4] ?? '').trim()
    return pathB === normalizedTarget || pathA === normalizedTarget
  }

  for (const line of lines) {
    if (line.startsWith('diff --git ')) {
      if (current.length > 0 && currentMatches) {
        sections.push(current.join('\n'))
      }
      current = [line]
      currentMatches = matchHeader(line)
    } else if (current.length > 0) {
      current.push(line)
    }
  }
  if (current.length > 0 && currentMatches) {
    sections.push(current.join('\n'))
  }
  return sections.join('\n')
}

function normalizeIsoTimestamp(raw: unknown): string | undefined {
  if (typeof raw !== 'string') return undefined
  const trimmed = raw.trim()
  if (!trimmed || trimmed.startsWith('0001-01-01')) return undefined
  return trimmed
}

function normalizePrState(raw: unknown): GitHubPrState {
  const v = typeof raw === 'string' ? raw.toUpperCase() : ''
  if (v === 'MERGED') return 'merged'
  if (v === 'CLOSED') return 'closed'
  return 'open'
}

function normalizeReviewDecision(raw: unknown): GitHubReviewDecision {
  const v = typeof raw === 'string' ? raw.toUpperCase() : ''
  if (v === 'APPROVED') return 'approved'
  if (v === 'CHANGES_REQUESTED') return 'changes_requested'
  if (v === 'REVIEW_REQUIRED') return 'review_required'
  return 'none'
}

function normalizeMergeable(raw: unknown): GitHubMergeableState {
  const v = typeof raw === 'string' ? raw.toUpperCase() : ''
  if (v === 'MERGEABLE') return 'mergeable'
  if (v === 'CONFLICTING') return 'conflicting'
  return 'unknown'
}

function classifyCheckBucket(statusRaw: string, conclusionRaw: string): GitHubCheckBucket {
  const status = statusRaw.toUpperCase()
  const conclusion = conclusionRaw.toUpperCase()

  if (
    status === 'QUEUED' ||
    status === 'IN_PROGRESS' ||
    status === 'PENDING' ||
    status === 'WAITING' ||
    status === 'REQUESTED' ||
    status === 'EXPECTED'
  ) {
    return 'pending'
  }
  if (
    conclusion === 'FAILURE' ||
    conclusion === 'TIMED_OUT' ||
    conclusion === 'ACTION_REQUIRED' ||
    conclusion === 'STARTUP_FAILURE' ||
    conclusion === 'ERROR' ||
    status === 'FAILURE' ||
    status === 'ERROR'
  ) {
    return 'fail'
  }
  if (conclusion === 'CANCELLED' || status === 'CANCELLED') {
    return 'cancel'
  }
  if (conclusion === 'SKIPPED' || conclusion === 'NEUTRAL' || conclusion === 'STALE') {
    return 'skipping'
  }
  if (conclusion === 'SUCCESS' || status === 'SUCCESS') {
    return 'pass'
  }
  if (status === 'COMPLETED' && !conclusion) {
    return 'pass'
  }
  return 'pending'
}

interface RawCheckItem {
  __typename?: string
  name?: string
  context?: string
  workflowName?: string
  status?: string
  state?: string
  conclusion?: string
  detailsUrl?: string
  targetUrl?: string
  startedAt?: string
  completedAt?: string
}

export function normalizeCheckRuns(rawRollup: unknown): {
  checkRuns: GitHubPrCheckRun[]
  summary: GitHubCheckSummary
} {
  const items = Array.isArray(rawRollup) ? (rawRollup as RawCheckItem[]) : []
  const checkRuns: GitHubPrCheckRun[] = []
  let passed = 0
  let failed = 0
  let pending = 0
  let skipped = 0

  for (const item of items) {
    if (!item || typeof item !== 'object') continue
    const isStatusContext = item.__typename === 'StatusContext' || (!item.name && Boolean(item.context))
    const name = (isStatusContext ? item.context : item.name)?.trim() || 'CI Check'
    const status = (isStatusContext ? item.state : item.status)?.trim() || 'PENDING'
    const conclusion = isStatusContext ? item.state?.trim() : item.conclusion?.trim()
    const bucket = classifyCheckBucket(status, conclusion ?? '')
    const link = (isStatusContext ? item.targetUrl : item.detailsUrl)?.trim() || undefined
    const { runId, jobId } = extractActionsRunAndJob(link)
    const startedAt = normalizeIsoTimestamp(item.startedAt)
    const completedAt = normalizeIsoTimestamp(item.completedAt)

    if (bucket === 'pass') passed++
    else if (bucket === 'fail' || bucket === 'cancel') failed++
    else if (bucket === 'pending') pending++
    else skipped++

    checkRuns.push({
      name,
      ...(item.workflowName?.trim() ? { workflow: item.workflowName.trim() } : {}),
      status: status.toLowerCase(),
      ...(conclusion ? { conclusion: conclusion.toLowerCase() } : {}),
      bucket,
      ...(link ? { link } : {}),
      ...(startedAt ? { startedAt } : {}),
      ...(completedAt ? { completedAt } : {}),
      ...(runId ? { runId } : {}),
      ...(jobId ? { jobId } : {}),
    })
  }

  // Sort: fail -> cancel -> pending -> pass -> skipping
  const order: Record<GitHubCheckBucket, number> = {
    fail: 0,
    cancel: 1,
    pending: 2,
    pass: 3,
    skipping: 4,
  }
  checkRuns.sort((a, b) => order[a.bucket] - order[b.bucket] || a.name.localeCompare(b.name))

  return {
    checkRuns,
    summary: {
      total: checkRuns.length,
      passed,
      failed,
      pending,
      skipped,
    },
  }
}

interface RawPrRecord {
  number?: number
  title?: string
  body?: string
  state?: string
  isDraft?: boolean
  url?: string
  headRefName?: string
  baseRefName?: string
  author?: { login?: string } | null
  updatedAt?: string
  additions?: number
  deletions?: number
  changedFiles?: number
  reviewDecision?: string
  mergeable?: string
  mergeStateStatus?: string
  statusCheckRollup?: unknown[]
  files?: Array<{ path?: string; additions?: number; deletions?: number; changeType?: string; status?: string }>
  commits?: Array<{
    oid?: string
    messageHeadline?: string
    authors?: Array<{ login?: string; name?: string }>
    committedDate?: string
  }>
  reviews?: Array<{
    id?: string
    author?: { login?: string } | null
    state?: string
    body?: string
    submittedAt?: string
  }>
}

function parsePrSummary(raw: RawPrRecord, unresolvedThreadCount?: number): GitHubPrSummary {
  const { summary: checks } = normalizeCheckRuns(raw.statusCheckRollup)
  return {
    number: Number(raw.number ?? 0),
    title: raw.title ?? '',
    state: normalizePrState(raw.state),
    isDraft: Boolean(raw.isDraft),
    url: raw.url ?? '',
    headRefName: raw.headRefName ?? '',
    baseRefName: raw.baseRefName ?? '',
    author: raw.author?.login?.trim() || 'unknown',
    updatedAt: raw.updatedAt ?? '',
    additions: Math.max(0, Number(raw.additions ?? 0) || 0),
    deletions: Math.max(0, Number(raw.deletions ?? 0) || 0),
    changedFiles: Math.max(0, Number(raw.changedFiles ?? 0) || 0),
    reviewDecision: normalizeReviewDecision(raw.reviewDecision),
    mergeable: normalizeMergeable(raw.mergeable),
    checks,
    ...(unresolvedThreadCount !== undefined ? { unresolvedThreadCount } : {}),
  }
}

function firstErrorLine(res: CommandExecResult, fallback: string): string {
  const text = `${res.stderr}\n${res.stdout}`.trim()
  const line = text
    .split('\n')
    .map(l => l.trim())
    .find(Boolean)
  return line ? line.slice(0, 260) : fallback
}

function assertSafeNumericId(raw: string, label: string): string {
  const trimmed = raw.trim()
  if (!/^\d{1,20}$/.test(trimmed)) {
    throw new HubRpcError(ErrorCode.InvalidParams, `${label} 格式无效: ${raw}`)
  }
  return trimmed
}

function assertSafeGraphQlId(raw: string, label: string): string {
  const trimmed = raw.trim()
  if (!/^[A-Za-z0-9_=+-]{4,256}$/.test(trimmed)) {
    throw new HubRpcError(ErrorCode.InvalidParams, `${label} 格式无效`)
  }
  return trimmed
}

function splitRepoSlug(slug: string): { owner: string; repo: string } {
  const idx = slug.indexOf('/')
  if (idx <= 0 || idx === slug.length - 1) {
    throw new HubRpcError(ErrorCode.InvalidParams, `无法解析 GitHub 仓库标识: ${slug}`)
  }
  return { owner: slug.slice(0, idx), repo: slug.slice(idx + 1) }
}

const PR_THREADS_GRAPHQL = `
query($owner: String!, $repo: String!, $number: Int!) {
  viewer { login }
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $number) {
      reviewThreads(first: 100) {
        nodes {
          id
          path
          line
          originalLine
          diffSide
          isResolved
          isOutdated
          comments(first: 30) {
            nodes {
              id
              author { login }
              body
              createdAt
              url
            }
          }
        }
      }
    }
  }
}
`

const THREAD_REPLY_MUTATION = `
mutation($threadId: ID!, $body: String!) {
  addPullRequestReviewThreadReply(input: { pullRequestReviewThreadId: $threadId, body: $body }) {
    comment { id url }
  }
}
`

const RESOLVE_THREAD_MUTATION = `
mutation($threadId: ID!) {
  resolveReviewThread(input: { threadId: $threadId }) {
    thread { id isResolved }
  }
}
`

const UNRESOLVE_THREAD_MUTATION = `
mutation($threadId: ID!) {
  unresolveReviewThread(input: { threadId: $threadId }) {
    thread { id isResolved }
  }
}
`

export interface GitHubServiceDeps {
  runner?: CommandRunner
  findGh?: () => string | null
}

interface ResolvedGitHubContext {
  gitCwd: string
  currentBranch?: string
  isGitHubRepo: boolean
  repoSlug?: string
}

export class GitHubService {
  private readonly runner: CommandRunner
  private readonly findGh: () => string | null

  constructor(deps: GitHubServiceDeps = {}) {
    this.runner = deps.runner ?? defaultRunner
    this.findGh = deps.findGh ?? (() => findGhExecutable())
  }

  private async resolveRepoContext(
    dirPath: string,
    workspaceRoots: string[],
  ): Promise<ResolvedGitHubContext | null> {
    const realDir = resolveAllowedWorkspacePath(dirPath, workspaceRoots)
    assertNotSensitive(realDir)

    const topRes = await this.runner('git', ['rev-parse', '--show-toplevel'], {
      cwd: realDir,
      timeoutMs: 3_000,
    })
    if (topRes.status !== 0 || !topRes.stdout.trim()) {
      return null
    }
    const gitCwd = topRes.stdout.trim()

    const [branchRes, remotesRes] = await Promise.all([
      this.runner('git', ['branch', '--show-current'], { cwd: gitCwd, timeoutMs: 3_000 }),
      this.runner('git', ['remote', '-v'], { cwd: gitCwd, timeoutMs: 3_000 }),
    ])

    const currentBranch = branchRes.status === 0 && branchRes.stdout.trim()
      ? branchRes.stdout.trim()
      : undefined

    let repoSlug: string | undefined
    if (remotesRes.status === 0 && remotesRes.stdout) {
      const remoteEntries: Array<{ name: string; url: string }> = []
      for (const line of remotesRes.stdout.split('\n')) {
        const m = line.trim().match(/^(\S+)\s+(\S+)\s+\(fetch\)$/)
        if (m) {
          remoteEntries.push({ name: m[1]!, url: m[2]! })
        }
      }
      // Prefer origin -> upstream -> first GitHub remote
      remoteEntries.sort((a, b) => {
        const rank = (n: string) => (n === 'origin' ? 0 : n === 'upstream' ? 1 : 2)
        return rank(a.name) - rank(b.name)
      })
      for (const entry of remoteEntries) {
        const parsed = parseGitHubRemoteSlug(entry.url)
        if (parsed) {
          repoSlug = parsed
          break
        }
      }
    }

    return {
      gitCwd,
      currentBranch,
      isGitHubRepo: Boolean(repoSlug),
      repoSlug,
    }
  }

  private async ensureGhReady(gitCwd: string): Promise<{ bin: string; available: boolean }> {
    const bin = this.findGh()
    if (!bin) {
      return { bin: 'gh', available: false }
    }
    const now = Date.now()
    if (ghAuthCache && ghAuthCache.bin === bin && now < ghAuthCache.expiresAt) {
      return { bin, available: ghAuthCache.available }
    }
    const authRes = await this.runner(bin, ['auth', 'status'], {
      cwd: gitCwd,
      timeoutMs: 3_000,
      env: ghEnv(),
    })
    const available = authRes.status === 0
    ghAuthCache = { bin, available, expiresAt: Date.now() + GH_AUTH_CACHE_TTL_MS }
    return { bin, available }
  }

  private async requireGitHubRepoAndGh(
    dirPath: string,
    workspaceRoots: string[],
  ): Promise<{ ctx: ResolvedGitHubContext & { repoSlug: string }; ghBin: string }> {
    const ctx = await this.resolveRepoContext(dirPath, workspaceRoots)
    if (!ctx) {
      throw new HubRpcError(ErrorCode.InvalidParams, '当前目录不是 Git 仓库')
    }
    if (!ctx.isGitHubRepo || !ctx.repoSlug) {
      throw new HubRpcError(ErrorCode.InvalidParams, '当前仓库未关联 GitHub 远端')
    }
    const gh = await this.ensureGhReady(ctx.gitCwd)
    if (!gh.available) {
      throw new HubRpcError(ErrorCode.InvalidParams, '宿主机未安装或未登录 GitHub CLI (gh)')
    }
    return { ctx: ctx as ResolvedGitHubContext & { repoSlug: string }, ghBin: gh.bin }
  }

  async listPullRequests(
    dirPath: string,
    workspaceRoots: string[],
    opts: { state?: GitHubPrListStateFilter; limit?: number } = {},
  ): Promise<GitHubPrListResult> {
    const ctx = await this.resolveRepoContext(dirPath, workspaceRoots)
    if (!ctx) {
      return {
        available: false,
        isGitHubRepo: false,
        prs: [],
        unavailableReason: '当前目录不是 Git 仓库',
      }
    }
    if (!ctx.isGitHubRepo || !ctx.repoSlug) {
      return {
        available: false,
        isGitHubRepo: false,
        currentBranch: ctx.currentBranch,
        prs: [],
        unavailableReason: '当前仓库未关联 GitHub 远端',
      }
    }

    const gh = await this.ensureGhReady(ctx.gitCwd)
    if (!gh.available) {
      return {
        available: false,
        isGitHubRepo: true,
        repoSlug: ctx.repoSlug,
        currentBranch: ctx.currentBranch,
        prs: [],
        unavailableReason: '宿主机未安装或未登录 GitHub CLI (gh)',
      }
    }

    const state = opts.state ?? 'open'
    const limit = Math.min(Math.max(opts.limit ?? 25, 1), 50)
    const fields = [
      'number',
      'title',
      'state',
      'isDraft',
      'url',
      'headRefName',
      'baseRefName',
      'author',
      'updatedAt',
      'additions',
      'deletions',
      'changedFiles',
      'reviewDecision',
      'mergeable',
      'statusCheckRollup',
    ].join(',')

    const res = await this.runner(
      gh.bin,
      ['pr', 'list', '--state', state, '--limit', String(limit), '--json', fields],
      { cwd: ctx.gitCwd, timeoutMs: 15_000, env: ghEnv() },
    )
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.Internal, `获取 GitHub PR 列表失败: ${firstErrorLine(res, 'gh pr list failed')}`)
    }

    let rawList: RawPrRecord[] = []
    try {
      const parsed = JSON.parse(res.stdout || '[]')
      if (Array.isArray(parsed)) rawList = parsed as RawPrRecord[]
    } catch {
      throw new HubRpcError(ErrorCode.Internal, '解析 GitHub PR 列表响应失败')
    }

    const prs = rawList.filter(r => typeof r.number === 'number' && r.number > 0).map(r => parsePrSummary(r))

    let currentPrNumber: number | undefined
    if (ctx.currentBranch) {
      const matched = prs.find(p => p.headRefName === ctx.currentBranch && p.state === 'open')
        ?? prs.find(p => p.headRefName === ctx.currentBranch)
      if (matched) {
        currentPrNumber = matched.number
      } else if (state !== 'open') {
        // Best-effort lookup for current branch if user is browsing closed/merged list
        const curRes = await this.runner(gh.bin, ['pr', 'view', '--json', 'number'], {
          cwd: ctx.gitCwd,
          timeoutMs: 6_000,
          env: ghEnv(),
        })
        if (curRes.status === 0 && curRes.stdout.trim()) {
          try {
            const curParsed = JSON.parse(curRes.stdout) as { number?: number }
            if (typeof curParsed.number === 'number' && curParsed.number > 0) {
              currentPrNumber = curParsed.number
            }
          } catch {
            // ignore
          }
        }
      }
    }

    return {
      available: true,
      isGitHubRepo: true,
      repoSlug: ctx.repoSlug,
      currentBranch: ctx.currentBranch,
      ...(currentPrNumber ? { currentPrNumber } : {}),
      prs,
    }
  }

  async getPullRequestDetail(
    dirPath: string,
    workspaceRoots: string[],
    opts: { number?: number } = {},
  ): Promise<GitHubPrDetailResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)

    const fields = [
      'number',
      'title',
      'body',
      'state',
      'isDraft',
      'url',
      'headRefName',
      'baseRefName',
      'author',
      'updatedAt',
      'additions',
      'deletions',
      'changedFiles',
      'reviewDecision',
      'mergeable',
      'mergeStateStatus',
      'statusCheckRollup',
      'files',
      'commits',
      'reviews',
    ].join(',')

    const args = ['pr', 'view']
    if (opts.number !== undefined) {
      args.push(String(opts.number))
    }
    args.push('--json', fields)

    const viewRes = await this.runner(ghBin, args, {
      cwd: ctx.gitCwd,
      timeoutMs: 15_000,
      env: ghEnv(),
    })

    if (viewRes.status !== 0) {
      const combined = `${viewRes.stderr}\n${viewRes.stdout}`.toLowerCase()
      if (
        opts.number === undefined &&
        (combined.includes('no pull requests found') || combined.includes('could not resolve to a pullrequest'))
      ) {
        return {
          pr: null,
          repoSlug: ctx.repoSlug,
          currentBranch: ctx.currentBranch,
        }
      }
      throw new HubRpcError(ErrorCode.Internal, `获取 PR 详情失败: ${firstErrorLine(viewRes, 'gh pr view failed')}`)
    }

    let raw: RawPrRecord
    try {
      raw = JSON.parse(viewRes.stdout) as RawPrRecord
    } catch {
      throw new HubRpcError(ErrorCode.Internal, '解析 PR 详情响应失败')
    }

    const prNumber = Number(raw.number ?? opts.number ?? 0)
    if (!Number.isFinite(prNumber) || prNumber <= 0) {
      return { pr: null, repoSlug: ctx.repoSlug, currentBranch: ctx.currentBranch }
    }

    // Fetch GraphQL reviewThreads + viewer login (best-effort; degrade gracefully if restricted)
    let reviewThreads: GitHubReviewThread[] = []
    let viewerLogin: string | undefined
    const { owner, repo } = splitRepoSlug(ctx.repoSlug)
    const gqlRes = await this.runner(
      ghBin,
      [
        'api',
        'graphql',
        '-f',
        `query=${PR_THREADS_GRAPHQL}`,
        '-f',
        `owner=${owner}`,
        '-f',
        `repo=${repo}`,
        '-F',
        `number=${prNumber}`,
      ],
      { cwd: ctx.gitCwd, timeoutMs: 15_000, env: ghEnv() },
    )

    if (gqlRes.status === 0 && gqlRes.stdout.trim()) {
      try {
        const parsed = JSON.parse(gqlRes.stdout) as {
          data?: {
            viewer?: { login?: string }
            repository?: {
              pullRequest?: {
                reviewThreads?: {
                  nodes?: Array<{
                    id?: string
                    path?: string
                    line?: number | null
                    originalLine?: number | null
                    diffSide?: string | null
                    isResolved?: boolean
                    isOutdated?: boolean
                    comments?: {
                      nodes?: Array<{
                        id?: string
                        author?: { login?: string } | null
                        body?: string
                        createdAt?: string
                        url?: string
                      }>
                    }
                  }>
                }
              }
            }
          }
        }
        viewerLogin = parsed.data?.viewer?.login?.trim() || undefined
        const nodes = parsed.data?.repository?.pullRequest?.reviewThreads?.nodes ?? []
        reviewThreads = nodes
          .filter(n => n && typeof n.id === 'string' && typeof n.path === 'string')
          .map(n => {
            const side = n.diffSide === 'LEFT' ? 'LEFT' : n.diffSide === 'RIGHT' ? 'RIGHT' : undefined
            const comments = (n.comments?.nodes ?? [])
              .filter(c => c && typeof c.id === 'string')
              .map(c => ({
                id: c.id!,
                author: c.author?.login?.trim() || 'ghost',
                body: c.body ?? '',
                createdAt: c.createdAt ?? '',
                ...(c.url ? { url: c.url } : {}),
              }))
            return {
              id: n.id!,
              path: n.path!,
              ...(typeof n.line === 'number' && n.line > 0 ? { line: n.line } : {}),
              ...(typeof n.originalLine === 'number' && n.originalLine > 0 ? { originalLine: n.originalLine } : {}),
              ...(side ? { diffSide: side } : {}),
              isResolved: Boolean(n.isResolved),
              isOutdated: Boolean(n.isOutdated),
              comments,
            }
          })
      } catch {
        // Keep reviewThreads empty if GraphQL payload is malformed
      }
    }

    const unresolvedThreadCount = reviewThreads.filter(t => !t.isResolved).length
    const { checkRuns } = normalizeCheckRuns(raw.statusCheckRollup)
    const summary = parsePrSummary(raw, unresolvedThreadCount)

    const files: GitHubPrChangedFile[] = (raw.files ?? [])
      .filter(f => f && typeof f.path === 'string' && f.path.trim().length > 0)
      .map(f => ({
        path: f.path!.trim(),
        additions: Math.max(0, Number(f.additions ?? 0) || 0),
        deletions: Math.max(0, Number(f.deletions ?? 0) || 0),
        ...((f.changeType ?? f.status) ? { status: (f.changeType ?? f.status)!.toLowerCase() } : {}),
      }))

    const commits: GitHubPrCommit[] = (raw.commits ?? [])
      .filter(c => c && typeof c.oid === 'string')
      .map(c => ({
        oid: c.oid!.slice(0, 7),
        messageHeadline: c.messageHeadline ?? '',
        author: c.authors?.[0]?.login?.trim() || c.authors?.[0]?.name?.trim() || 'unknown',
        committedDate: c.committedDate ?? '',
      }))

    const reviews: GitHubPrReview[] = (raw.reviews ?? [])
      .filter(r => r && typeof r.id === 'string')
      .map(r => ({
        id: r.id!,
        author: r.author?.login?.trim() || 'ghost',
        state: (r.state ?? 'COMMENTED').toUpperCase(),
        body: r.body ?? '',
        ...(normalizeIsoTimestamp(r.submittedAt) ? { submittedAt: normalizeIsoTimestamp(r.submittedAt) } : {}),
      }))

    const mergeState = (raw.mergeStateStatus ?? '').toUpperCase()
    const canMerge =
      summary.state === 'open' &&
      !summary.isDraft &&
      summary.mergeable !== 'conflicting' &&
      mergeState !== 'DIRTY'

    const detail: GitHubPrDetail = {
      summary,
      body: raw.body ?? '',
      files,
      checkRuns,
      reviews,
      reviewThreads,
      commits,
      canMerge,
      ...(viewerLogin ? { viewerLogin } : {}),
    }

    return {
      pr: detail,
      repoSlug: ctx.repoSlug,
      currentBranch: ctx.currentBranch,
    }
  }

  async getPullRequestDiff(
    dirPath: string,
    workspaceRoots: string[],
    opts: { number: number; filePath?: string },
  ): Promise<GitHubPrDiffResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const res = await this.runner(ghBin, ['pr', 'diff', String(opts.number)], {
      cwd: ctx.gitCwd,
      timeoutMs: 25_000,
      env: ghEnv(),
    })
    if (res.status !== 0) {
      throw new HubRpcError(ErrorCode.Internal, `获取 PR #${opts.number} Diff 失败: ${firstErrorLine(res, 'gh pr diff failed')}`)
    }

    const raw = opts.filePath ? filterUnifiedDiffByFile(res.stdout, opts.filePath) : res.stdout
    const buf = Buffer.from(raw, 'utf8')
    const truncated = buf.byteLength > MAX_PR_DIFF_BYTES
    const diff = truncated ? buf.subarray(0, MAX_PR_DIFF_BYTES).toString('utf8') : raw

    return {
      number: opts.number,
      ...(opts.filePath ? { filePath: opts.filePath } : {}),
      diff,
      truncated,
    }
  }

  async getCheckRunLog(
    dirPath: string,
    workspaceRoots: string[],
    opts: { runId: string; jobId?: string },
  ): Promise<GitHubCheckLogResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const runId = assertSafeNumericId(opts.runId, 'Run ID')
    const jobId = opts.jobId ? assertSafeNumericId(opts.jobId, 'Job ID') : undefined

    let res: CommandExecResult | null = null

    // Prefer direct Actions Job Logs API when jobId is available: works immediately even while
    // sibling jobs in the same workflow run are still IN_PROGRESS (unlike `gh run view --log-failed`).
    if (jobId) {
      const { owner, repo } = splitRepoSlug(ctx.repoSlug)
      const endpoint = `repos/${owner}/${repo}/actions/jobs/${jobId}/logs`
      let apiRes = await this.runner(ghBin, ['api', endpoint], {
        cwd: ctx.gitCwd,
        timeoutMs: 25_000,
        env: ghEnv(),
      })
      if (
        apiRes.status === 0 &&
        apiRes.stdout.includes('--allow-escape-sequences') &&
        apiRes.stdout.length < 240
      ) {
        apiRes = await this.runner(ghBin, ['api', endpoint, '--allow-escape-sequences'], {
          cwd: ctx.gitCwd,
          timeoutMs: 25_000,
          env: ghEnv(),
        })
      }
      if (apiRes.status === 0 && apiRes.stdout.trim()) {
        res = apiRes
      }
    }

    if (!res) {
      // Avoid passing both runId and --job simultaneously (`gh run view` rejects or warns on both)
      const baseArgs = jobId ? ['run', 'view', '--job', jobId] : ['run', 'view', runId]
      let viewRes = await this.runner(ghBin, [...baseArgs, '--log-failed'], {
        cwd: ctx.gitCwd,
        timeoutMs: 25_000,
        env: ghEnv(),
      })
      if (viewRes.status !== 0 || !viewRes.stdout.trim()) {
        const fallbackRes = await this.runner(ghBin, [...baseArgs, '--log'], {
          cwd: ctx.gitCwd,
          timeoutMs: 25_000,
          env: ghEnv(),
        })
        if (fallbackRes.status === 0 && fallbackRes.stdout.trim()) {
          viewRes = fallbackRes
        } else if (viewRes.status !== 0) {
          throw new HubRpcError(
            ErrorCode.Internal,
            `获取 CI 日志失败: ${firstErrorLine(viewRes, 'gh run view failed')}`,
          )
        }
      }
      res = viewRes
    }

    const cleaned = stripAnsiCodes(res.stdout).trim()
    const buf = Buffer.from(cleaned, 'utf8')
    const truncated = buf.byteLength > MAX_CHECK_LOG_BYTES
    // Keep the tail where failure stack traces and assertions appear
    const log = truncated
      ? buf.subarray(buf.byteLength - MAX_CHECK_LOG_BYTES).toString('utf8').replace(/^[^\n]*\n/, '')
      : cleaned

    return {
      runId,
      ...(jobId ? { jobId } : {}),
      log: log || '（该任务暂无可展示的错误日志输出）',
      truncated,
    }
  }

  async rerunFailedJobs(
    dirPath: string,
    workspaceRoots: string[],
    opts: { runId: string },
  ): Promise<GitHubActionResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const runId = assertSafeNumericId(opts.runId, 'Run ID')

    const res = await this.runner(ghBin, ['run', 'rerun', runId, '--failed'], {
      cwd: ctx.gitCwd,
      timeoutMs: 20_000,
      env: ghEnv(),
    })
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `重新运行失败任务失败: ${firstErrorLine(res, 'gh run rerun failed')}`,
      )
    }
    return {
      ok: true,
      message: `已触发重新运行失败任务 (Run #${runId})`,
    }
  }

  async submitPullRequestReview(
    dirPath: string,
    workspaceRoots: string[],
    opts: {
      number: number
      event: GitHubReviewEvent
      body?: string
      comments?: GitHubInlineReviewCommentInput[]
    },
  ): Promise<GitHubActionResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const body = (opts.body ?? '').trim()
    const comments = opts.comments ?? []

    if (opts.event !== 'approve' && !body && comments.length === 0) {
      throw new HubRpcError(ErrorCode.InvalidParams, '请填写评审意见或至少添加一条行内批注')
    }

    if (comments.length > 0) {
      const { owner, repo } = splitRepoSlug(ctx.repoSlug)
      const apiEvent =
        opts.event === 'approve'
          ? 'APPROVE'
          : opts.event === 'request_changes'
            ? 'REQUEST_CHANGES'
            : 'COMMENT'
      const payload = JSON.stringify({
        event: apiEvent,
        body,
        comments: comments.map(c => ({
          path: c.path,
          line: c.line,
          side: c.side ?? 'RIGHT',
          body: c.body,
        })),
      })

      const res = await this.runner(
        ghBin,
        ['api', '--method', 'POST', `repos/${owner}/${repo}/pulls/${opts.number}/reviews`, '--input', '-'],
        { cwd: ctx.gitCwd, timeoutMs: 20_000, stdin: payload, env: ghEnv() },
      )
      if (res.status !== 0) {
        throw new HubRpcError(
          ErrorCode.InvalidParams,
          `提交行内评审失败: ${firstErrorLine(res, 'github review api failed')}`,
        )
      }
      return {
        ok: true,
        message: `已提交 PR #${opts.number} 评审（含 ${comments.length} 条行内评论）`,
      }
    }

    const eventFlag =
      opts.event === 'approve'
        ? '--approve'
        : opts.event === 'request_changes'
          ? '--request-changes'
          : '--comment'
    const args = ['pr', 'review', String(opts.number), eventFlag]
    if (body) {
      args.push('--body', body)
    }

    const res = await this.runner(ghBin, args, {
      cwd: ctx.gitCwd,
      timeoutMs: 20_000,
      env: ghEnv(),
    })
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `提交 PR 评审失败: ${firstErrorLine(res, 'gh pr review failed')}`,
      )
    }

    const label =
      opts.event === 'approve'
        ? '已批准通过'
        : opts.event === 'request_changes'
          ? '已提交修改要求'
          : '已发表评审意见'
    return {
      ok: true,
      message: `${label} PR #${opts.number}`,
    }
  }

  async replyToReviewThread(
    dirPath: string,
    workspaceRoots: string[],
    opts: { threadId: string; body: string },
  ): Promise<GitHubActionResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const threadId = assertSafeGraphQlId(opts.threadId, 'Review Thread ID')
    const body = opts.body.trim()
    if (!body) {
      throw new HubRpcError(ErrorCode.InvalidParams, '回复内容不能为空')
    }

    const res = await this.runner(
      ghBin,
      [
        'api',
        'graphql',
        '-f',
        `query=${THREAD_REPLY_MUTATION}`,
        '-f',
        `threadId=${threadId}`,
        '-f',
        `body=${body}`,
      ],
      { cwd: ctx.gitCwd, timeoutMs: 15_000, env: ghEnv() },
    )
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `回复评审讨论失败: ${firstErrorLine(res, 'graphql reply failed')}`,
      )
    }
    let url: string | undefined
    try {
      const parsed = JSON.parse(res.stdout) as {
        data?: { addPullRequestReviewThreadReply?: { comment?: { url?: string } } }
      }
      url = parsed.data?.addPullRequestReviewThreadReply?.comment?.url
    } catch {
      // optional
    }
    return {
      ok: true,
      message: '已回复该评审讨论',
      ...(url ? { url } : {}),
    }
  }

  async setReviewThreadResolved(
    dirPath: string,
    workspaceRoots: string[],
    opts: { threadId: string; resolved: boolean },
  ): Promise<GitHubActionResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const threadId = assertSafeGraphQlId(opts.threadId, 'Review Thread ID')
    const mutation = opts.resolved ? RESOLVE_THREAD_MUTATION : UNRESOLVE_THREAD_MUTATION

    const res = await this.runner(
      ghBin,
      ['api', 'graphql', '-f', `query=${mutation}`, '-f', `threadId=${threadId}`],
      { cwd: ctx.gitCwd, timeoutMs: 15_000, env: ghEnv() },
    )
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `${opts.resolved ? '标记已解决' : '重新打开讨论'}失败: ${firstErrorLine(res, 'graphql resolve failed')}`,
      )
    }
    return {
      ok: true,
      message: opts.resolved ? '已标记该讨论为已解决' : '已重新打开该评审讨论',
    }
  }

  async mergePullRequest(
    dirPath: string,
    workspaceRoots: string[],
    opts: { number: number; method?: GitHubMergeMethod; deleteBranch?: boolean; auto?: boolean },
  ): Promise<GitHubActionResult> {
    const { ctx, ghBin } = await this.requireGitHubRepoAndGh(dirPath, workspaceRoots)
    const method = opts.method ?? 'squash'
    const methodFlag = method === 'merge' ? '--merge' : method === 'rebase' ? '--rebase' : '--squash'
    const args = ['pr', 'merge', String(opts.number), methodFlag]
    if (opts.deleteBranch) args.push('--delete-branch')
    if (opts.auto) args.push('--auto')

    const res = await this.runner(ghBin, args, {
      cwd: ctx.gitCwd,
      timeoutMs: 25_000,
      env: ghEnv(),
    })
    if (res.status !== 0) {
      throw new HubRpcError(
        ErrorCode.InvalidParams,
        `合并 PR #${opts.number} 失败: ${firstErrorLine(res, 'gh pr merge failed')}`,
      )
    }
    return {
      ok: true,
      message: opts.auto
        ? `已开启 PR #${opts.number} 自动合并（待检查通过后合入）`
        : `已成功合并 PR #${opts.number}`,
    }
  }
}
