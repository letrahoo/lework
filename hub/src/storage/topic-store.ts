import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { z } from 'zod'
import {
  ErrorCode,
  type ArtifactInfo,
  type DiscoveredTopicBrief,
  type DiscoveredTopicBriefKind,
  type SessionMeta,
  TopicDecision,
  type TopicDecisionInput,
  type TopicDetail,
  type TopicEvidenceRef,
  TopicExternalLink,
  TopicItem,
  type TopicItemInput,
  TopicItemStatus,
  type TopicStatus,
  TopicSummary,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import { assertNotSensitive, HubRpcError, resolveAllowedWorkspacePath } from '../security/path-guard.ts'

const MAX_BRIEF_BYTES = 128 * 1024
const ALLOWED_BRIEF_EXTS = new Set(['.md', '.markdown', '.txt'])
const DISCOVER_SKIP_DIRS = new Set([
  '.git',
  '.hg',
  '.svn',
  'node_modules',
  'build',
  'dist',
  'out',
  'target',
  '.gradle',
  '.idea',
  '.kotlin',
  'Pods',
  '.venv',
  'venv',
  '__pycache__',
  '.next',
  '.nuxt',
  '.pnpm-store',
])

// Preserved as optional in disk schema so legacy `topics.json` files created before
// auto-sync removal continue to load cleanly with zero data loss.
const legacyBriefSyncStateSchema = z.object({
  lastHash: z.string(),
  lastMtimeMs: z.number().optional(),
  lastSize: z.number().optional(),
  lastSyncedAt: z.number(),
  entryStatuses: z.record(z.string(), TopicItemStatus),
})

const topicRecord = TopicSummary.omit({
  sessionCount: true,
  openItemCount: true,
  doneItemCount: true,
  pendingVerifyCount: true,
  needsConfirmationCount: true,
  p0Count: true,
  waitingCount: true,
  decisionCount: true,
}).extend({
  decisions: z.array(TopicDecision),
  items: z.array(TopicItem),
  links: z.array(TopicExternalLink),
  briefSyncState: legacyBriefSyncStateSchema.optional(),
  dismissedItemKeys: z.array(z.string()).max(128).optional(),
})
export type PersistedTopicRecord = z.infer<typeof topicRecord>

const topicsFile = z.object({ version: z.literal(1), topics: z.array(topicRecord) })

export function normalizeTopicWorkspacePath(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''
  const unified = trimmed.replace(/\\/g, '/').replace(/\/+/g, '/')
  if (unified === '/') return '/'
  return unified.replace(/\/+$/, '')
}

// Mirror SessionGrouping.isHomeOrRootProjectPath. A home directory is never an implicit topic.
function isHomeOrRoot(norm: string): boolean {
  if (!norm || norm === '/' || norm === '~') return true
  const parts = norm.toLowerCase().split('/').filter(Boolean)
  if (parts.length === 1 && parts[0] === 'root') return true
  const marker = parts.slice(0, 3).findIndex(part => part === 'users' || part === 'home')
  return marker >= 0 && parts.length <= marker + 2
}

function dedupeWorkspaces(primary: string, linked?: string[]): string[] {
  const normPrimary = normalizeTopicWorkspacePath(primary)
  const seen = new Set<string>(normPrimary ? [normPrimary] : [])
  const out: string[] = []
  for (const item of linked ?? []) {
    const norm = normalizeTopicWorkspacePath(item)
    if (!norm || seen.has(norm)) continue
    seen.add(norm)
    out.push(norm)
  }
  return out
}

function dedupeEvidence(refs?: TopicEvidenceRef[]): TopicEvidenceRef[] {
  if (!refs || refs.length === 0) return []
  const seen = new Set<string>()
  const out: TopicEvidenceRef[] = []
  for (const ref of refs) {
    const sid = ref.sessionId.trim()
    if (!sid) continue
    const key = `${sid}:${ref.messageSeq ?? -1}:${(ref.note ?? '').trim()}`
    if (seen.has(key)) continue
    seen.add(key)
    out.push({
      sessionId: sid,
      ...(ref.sessionTitle?.trim() ? { sessionTitle: ref.sessionTitle.trim().slice(0, 200) } : {}),
      ...(ref.messageSeq !== undefined ? { messageSeq: ref.messageSeq } : {}),
      ...(ref.ts !== undefined ? { ts: ref.ts } : {}),
      ...(ref.note?.trim() ? { note: ref.note.trim().slice(0, 400) } : {}),
    })
  }
  return out.slice(0, 32)
}

function dedupeLinks(links?: TopicExternalLink[]): TopicExternalLink[] {
  if (!links || links.length === 0) return []
  const seen = new Set<string>()
  const out: TopicExternalLink[] = []
  for (const link of links) {
    const url = link.url.trim()
    const label = link.label.trim()
    if (!url || !label || seen.has(url)) continue
    seen.add(url)
    out.push({
      label: label.slice(0, 160),
      url: url.slice(0, 2048),
      ...(link.kind?.trim() ? { kind: link.kind.trim().slice(0, 40) } : {}),
    })
  }
  return out.slice(0, 64)
}

function resolveContainedBriefPath(rawPath: string, allowedRoots: string[]): string {
  const trimmed = rawPath.trim()
  if (!trimmed || !path.isAbsolute(trimmed)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报路径必须是绝对路径。')
  }
  const segments = trimmed.split(/[/\\]+/)
  if (segments.includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报路径不允许包含 ".." 跳转。')
  }
  const realParent = resolveAllowedWorkspacePath(path.dirname(trimmed), allowedRoots)
  let st: fs.Stats
  try {
    st = fs.statSync(trimmed)
  } catch {
    throw new HubRpcError(ErrorCode.NotFound, `专题简报文件不存在：${trimmed}`)
  }
  if (!st.isFile()) {
    throw new HubRpcError(ErrorCode.InvalidParams, '专题简报路径必须是普通文件。')
  }
  const realFile = fs.realpathSync(trimmed)
  let insideRoot = realFile.startsWith(realParent + path.sep)
  if (!insideRoot) {
    for (const root of allowedRoots) {
      try {
        const realRoot = fs.realpathSync(root)
        if (realFile.startsWith(realRoot + path.sep)) {
          insideRoot = true
          break
        }
      } catch {
        continue
      }
    }
  }
  if (!insideRoot) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报符号链接超出了允许的工作区目录。')
  }
  assertNotSensitive(realFile)
  const ext = path.extname(realFile).toLowerCase()
  if (!ALLOWED_BRIEF_EXTS.has(ext)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报仅支持绑定 Markdown 或纯文本文件（.md / .txt）。')
  }
  return realFile
}

export function writeContainedBriefFile(
  rawPath: string,
  content: string,
  allowedRoots: string[],
): string {
  const trimmed = rawPath.trim()
  if (!trimmed || !path.isAbsolute(trimmed)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报路径必须是绝对路径。')
  }
  const segments = trimmed.split(/[/\\]+/)
  if (segments.includes('..')) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报路径不允许包含 ".." 跳转。')
  }
  const ext = path.extname(trimmed).toLowerCase()
  if (!ALLOWED_BRIEF_EXTS.has(ext)) {
    throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报仅支持 Markdown 或纯文本文件（.md / .txt）。')
  }
  const bytes = Buffer.byteLength(content, 'utf8')
  if (bytes > MAX_BRIEF_BYTES) {
    throw new HubRpcError(ErrorCode.InvalidParams, `专题简报内容超过上限（${MAX_BRIEF_BYTES} 字节）。`)
  }

  let probeDir = path.dirname(trimmed)
  const missingSegments: string[] = []
  while (!fs.existsSync(probeDir)) {
    const parent = path.dirname(probeDir)
    if (parent === probeDir) {
      throw new HubRpcError(ErrorCode.PathNotAllowed, `专题简报父目录超出允许工作区：${trimmed}`)
    }
    missingSegments.unshift(path.basename(probeDir))
    probeDir = parent
  }

  const realExistingParent = resolveAllowedWorkspacePath(probeDir, allowedRoots)
  const targetDir =
    missingSegments.length > 0 ? path.join(realExistingParent, ...missingSegments) : realExistingParent
  const candidateFile = path.join(targetDir, path.basename(trimmed))
  assertNotSensitive(candidateFile)

  if (fs.existsSync(candidateFile)) {
    const st = fs.lstatSync(candidateFile)
    if (st.isSymbolicLink()) {
      const realTarget = fs.realpathSync(candidateFile)
      const inside = allowedRoots.some(root => {
        try {
          const realRoot = fs.realpathSync(root)
          return realTarget === realRoot || realTarget.startsWith(realRoot + path.sep)
        } catch {
          return false
        }
      })
      if (!inside) {
        throw new HubRpcError(ErrorCode.PathNotAllowed, '专题简报符号链接超出了允许的工作区目录。')
      }
      assertNotSensitive(realTarget)
    } else if (!st.isFile()) {
      throw new HubRpcError(ErrorCode.InvalidParams, '专题简报路径必须是普通文件。')
    }
  }

  fs.mkdirSync(targetDir, { recursive: true })
  const tmpPath = `${candidateFile}.tmp.${crypto.randomBytes(4).toString('hex')}`
  fs.writeFileSync(tmpPath, content, 'utf8')
  fs.renameSync(tmpPath, candidateFile)
  return fs.realpathSync(candidateFile)
}

export function readContainedBriefContent(
  briefPath: string | undefined,
  allowedRoots: string[],
): { content?: string; truncated?: boolean } {
  if (!briefPath?.trim()) return {}
  try {
    const resolved = resolveContainedBriefPath(briefPath, allowedRoots)
    const st = fs.statSync(resolved)
    const truncated = st.size > MAX_BRIEF_BYTES
    const readLen = Math.min(st.size, MAX_BRIEF_BYTES)
    const fd = fs.openSync(resolved, 'r')
    try {
      const buf = Buffer.alloc(readLen)
      fs.readSync(fd, buf, 0, readLen, 0)
      return { content: buf.toString('utf8'), truncated }
    } finally {
      fs.closeSync(fd)
    }
  } catch {
    return {}
  }
}

function decisionStatusTagZh(status: TopicDecision['status']): string {
  switch (status) {
    case 'active':
      return '已拍板'
    case 'needs_confirmation':
      return '待确认'
    case 'superseded':
      return '已被取代'
  }
}

function itemStatusTagZh(status: TopicItem['status']): string {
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

function formatEvidenceRef(ref: TopicEvidenceRef): string {
  const title = ref.sessionTitle?.replace(/\s+/g, ' ').trim()
  const sid = ref.sessionId.trim()
  const sessionPart = title ? (sid && sid !== title ? `${title} (${sid})` : title) : sid
  const seqPart = ref.messageSeq !== undefined ? `#${ref.messageSeq}` : ''
  const notePart = ref.note?.replace(/\s+/g, ' ').trim()
  const head = `${sessionPart}${seqPart}`.trim()
  if (head && notePart) return `${head}：${notePart}`
  return head || notePart || ''
}

function formatEvidenceSuffix(evidence: TopicEvidenceRef[]): string {
  const parts = evidence.map(formatEvidenceRef).filter(Boolean)
  return parts.length > 0 ? ` · 出处：${parts.join('；')}` : ''
}

/**
 * Renders legacy structured decisions, follow-up items (with priority, blockers, external waiting
 * reasons, acceptance criteria, and evidence provenance), and external links into clean Markdown so
 * no tracked issue is ever lost when viewing a Markdown-first Topic Brief.
 */
export function renderLegacyTopicMarkdown(rec: PersistedTopicRecord): string {
  const sections: string[] = [`# ${rec.title}`]
  if (rec.goal?.trim()) {
    sections.push(`> ${rec.goal.trim()}`)
  }

  if (rec.decisions.length > 0) {
    const decisionTitleById = new Map(rec.decisions.map(d => [d.id, d.title]))
    const sortedDecisions = [...rec.decisions].sort((a, b) => b.updatedAt - a.updatedAt)
    const lines = sortedDecisions.map(d => {
      const rationale = d.rationale?.trim() ? `（依据：${d.rationale.trim()}）` : ''
      const replacedBy = d.supersededById
        ? decisionTitleById.get(d.supersededById) ?? d.supersededById
        : ''
      const supersededNote = replacedBy ? ` · 已被「${replacedBy}」取代` : ''
      const evidenceNote = formatEvidenceSuffix(d.evidence)
      return `- [${decisionStatusTagZh(d.status)}] **${d.title}**：${d.summary}${rationale}${supersededNote}${evidenceNote}`
    })
    sections.push(`## 关键决策\n${lines.join('\n')}`)
  }

  if (rec.items.length > 0) {
    const titleById = new Map(rec.items.map(it => [it.id, it.title]))
    const sortedItems = [...rec.items].sort(compareTopicItems)
    const lines = sortedItems.map(it => {
      const box = it.status === 'done' ? '[x]' : '[ ]'
      const tag = `[${it.priority.toUpperCase()}/${itemStatusTagZh(it.status)}]`
      const summary = it.summary?.trim() ? ` — ${it.summary.trim()}` : ''
      const blockers = it.blockedByIds.map(id => titleById.get(id) ?? id).filter(Boolean).join('、')
      const blockerNote = blockers ? ` · 依赖：${blockers}` : ''
      const waitNote = it.waitingFor?.trim() ? ` · 等待：${it.waitingFor.trim()}` : ''
      const acceptNote = it.acceptanceCriteria?.trim() ? ` · 验收：${it.acceptanceCriteria.trim()}` : ''
      const evidenceNote = formatEvidenceSuffix(it.evidence)
      return `- ${box} ${tag} **${it.title}**${summary}${blockerNote}${waitNote}${acceptNote}${evidenceNote}`
    })
    sections.push(`## 待跟进事项\n${lines.join('\n')}`)
  }

  if (rec.links.length > 0) {
    const lines = rec.links.map(l => `- [${l.label}](${l.url})`)
    sections.push(`## 关联资料\n${lines.join('\n')}`)
  }

  return `${sections.join('\n\n')}\n`
}

function extractBriefHeading(filePath: string, fallback: string): string {
  try {
    const fd = fs.openSync(filePath, 'r')
    try {
      const buf = Buffer.alloc(2048)
      const n = fs.readSync(fd, buf, 0, buf.length, 0)
      const head = buf.subarray(0, n).toString('utf8')
      for (const line of head.split(/\r?\n/)) {
        const m = line.match(/^#\s+(.+)$/)
        if (m?.[1]?.trim()) {
          return m[1].trim().replace(/`/g, '').slice(0, 120)
        }
      }
    } finally {
      fs.closeSync(fd)
    }
  } catch {
    // ignore
  }
  return fallback
}

function checkForDependencyCycle(id: string, blockers: string[], items: TopicItem[]): void {
  if (!blockers.length) return
  const dependencies = new Map(items.map(it => [it.id, it.blockedByIds]))
  const pending = [...blockers]
  const seen = new Set<string>()
  while (pending.length) {
    const current = pending.pop()!
    if (current === id) {
      throw new HubRpcError(ErrorCode.InvalidParams, '待跟进事项不能直接或间接依赖自己。')
    }
    if (seen.has(current)) continue
    seen.add(current)
    pending.push(...(dependencies.get(current) ?? []))
  }
}

/** Only completion satisfies a dependency. A deleted or stale reference needs a human decision. */
function reconcileDependencies(items: TopicItem[], now: number, unlocked?: string[]): TopicItem[] {
  const statuses = new Map(items.map(it => [it.id, it.status]))
  return items.map(it => {
    if (!it.blockedByIds.length) return it
    const blockedByIds = it.blockedByIds.filter(id => statuses.has(id))
    if (blockedByIds.length !== it.blockedByIds.length) {
      const status = it.status === 'waiting' ? 'needs_confirmation' : it.status
      return { ...it, blockedByIds, status, updatedAt: now }
    }
    if (it.status === 'waiting' && blockedByIds.every(id => statuses.get(id) === 'done')) {
      unlocked?.push(it.id)
      return { ...it, status: 'in_progress', updatedAt: now }
    }
    return it
  })
}

export class TopicStore {
  private loadedFromPath: string | null = null
  private topics = new Map<string, PersistedTopicRecord>()
  // A null entry marks a workspace claimed by more than one active topic.
  private readonly linkedTopics = new Map<string, string | null>()
  // In-memory fallback for Hub-hosted briefs when `explicitFilePath === null` (tests).
  private readonly memoryHostedBriefs = new Map<string, string>()

  constructor(private readonly explicitFilePath?: string | null) {}

  private resolveFilePath(): string | null {
    if (this.explicitFilePath === null) return null
    return this.explicitFilePath ?? path.join(defaultDataDir(), 'topics.json')
  }

  private resolveHostedBriefFilePath(topicId: string): string | null {
    const base = this.resolveFilePath()
    if (base === null) return null
    const safeId = topicId.replace(/[^A-Za-z0-9_-]/g, '')
    if (!safeId) return null
    return path.join(path.dirname(base), 'topic-briefs', `${safeId}.md`)
  }

  private readHostedBrief(topicId: string): { content?: string; truncated?: boolean } {
    const hostedPath = this.resolveHostedBriefFilePath(topicId)
    if (hostedPath === null) {
      const mem = this.memoryHostedBriefs.get(topicId)
      return mem !== undefined ? { content: mem, truncated: false } : {}
    }
    try {
      const st = fs.statSync(hostedPath)
      if (!st.isFile()) return {}
      const truncated = st.size > MAX_BRIEF_BYTES
      const readLen = Math.min(st.size, MAX_BRIEF_BYTES)
      const fd = fs.openSync(hostedPath, 'r')
      try {
        const buf = Buffer.alloc(readLen)
        fs.readSync(fd, buf, 0, readLen, 0)
        return { content: buf.toString('utf8'), truncated }
      } finally {
        fs.closeSync(fd)
      }
    } catch {
      return {}
    }
  }

  private writeHostedBrief(topicId: string, content: string): void {
    const bytes = Buffer.byteLength(content, 'utf8')
    if (bytes > MAX_BRIEF_BYTES) {
      throw new HubRpcError(ErrorCode.InvalidParams, `专题简报内容超过上限（${MAX_BRIEF_BYTES} 字节）。`)
    }
    const hostedPath = this.resolveHostedBriefFilePath(topicId)
    if (hostedPath === null) {
      this.memoryHostedBriefs.set(topicId, content)
      return
    }
    fs.mkdirSync(path.dirname(hostedPath), { recursive: true, mode: 0o700 })
    const tmp = `${hostedPath}.tmp.${process.pid}.${crypto.randomBytes(4).toString('hex')}`
    try {
      fs.writeFileSync(tmp, content, { mode: 0o600, flush: true })
      fs.renameSync(tmp, hostedPath)
    } catch {
      try {
        fs.unlinkSync(tmp)
      } catch {
        // ignore
      }
      throw new HubRpcError(ErrorCode.Internal, '专题简报保存失败，请检查磁盘空间和写入权限。')
    }
  }

  private removeHostedBrief(topicId: string): void {
    this.memoryHostedBriefs.delete(topicId)
    const hostedPath = this.resolveHostedBriefFilePath(topicId)
    if (hostedPath) {
      try {
        fs.unlinkSync(hostedPath)
      } catch {
        // ignore if absent
      }
    }
  }

  /**
   * Reads the effective Markdown brief for a topic:
   * 1. Bound workspace `briefPath` (never auto-modified).
   * 2. Hub-hosted `topic-briefs/<topicId>.md` if present.
   * 3. Zero-data-loss synthesis from any legacy `decisions` / `items` / `links` so existing
   *    tracked follow-up items remain 100% visible without requiring manual migration.
   */
  readBriefContent(
    rec: PersistedTopicRecord,
    allowedRoots: string[],
  ): { content?: string; truncated?: boolean; hosted?: boolean; synthesized?: boolean } {
    if (rec.briefPath?.trim()) {
      return readContainedBriefContent(rec.briefPath, allowedRoots)
    }
    const hosted = this.readHostedBrief(rec.id)
    if (hosted.content !== undefined) {
      return { ...hosted, hosted: true, synthesized: false }
    }
    if (rec.decisions.length > 0 || rec.items.length > 0 || rec.links.length > 0) {
      return { content: renderLegacyTopicMarkdown(rec), truncated: false, hosted: true, synthesized: true }
    }
    return {}
  }

  saveBriefContent(
    topicId: string,
    content: string,
    allowedRoots: string[],
    opts?: { briefPath?: string },
  ): { writtenPath?: string; hosted: boolean } {
    const rec = this.requireRecord(topicId)
    const targetPath = opts?.briefPath?.trim() || rec.briefPath?.trim()
    if (targetPath) {
      const writtenPath = writeContainedBriefFile(targetPath, content, allowedRoots)
      return { writtenPath, hosted: false }
    }
    this.writeHostedBrief(rec.id, content)
    return { hosted: true }
  }

  private publish(topics: Map<string, PersistedTopicRecord>): void {
    this.topics = topics
    this.linkedTopics.clear()
    for (const rec of topics.values()) {
      if (rec.status !== 'active') continue
      for (const ws of rec.linkedWorkspaces) {
        if (ws === rec.primaryWorkspace || isHomeOrRoot(ws)) continue
        this.linkedTopics.set(ws, this.linkedTopics.has(ws) ? null : rec.id)
      }
    }
  }

  private ensureLoaded(): void {
    const target = this.resolveFilePath()
    if (target === null) return
    if (this.loadedFromPath === target) return
    const records = new Map<string, PersistedTopicRecord>()
    try {
      const file = topicsFile.parse(JSON.parse(fs.readFileSync(target, 'utf8')))
      for (const rec of file.topics) {
        if (!rec.id.trim() || !rec.primaryWorkspace.trim() || records.has(rec.id)) {
          throw new Error('Invalid topic record')
        }
        records.set(rec.id, {
          ...rec,
          primaryWorkspace: normalizeTopicWorkspacePath(rec.primaryWorkspace),
          linkedWorkspaces: dedupeWorkspaces(rec.primaryWorkspace, rec.linkedWorkspaces),
          items: reconcileDependencies(rec.items, rec.updatedAt),
        })
      }
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== 'ENOENT') {
        throw new HubRpcError(ErrorCode.Internal, '无法读取专题记录，请检查主机上的文件内容和读取权限后重试。')
      }
    }
    this.publish(records)
    this.loadedFromPath = target
  }

  private save(record: PersistedTopicRecord): void {
    this.persist(new Map(this.topics).set(record.id, record))
  }

  private persist(next: Map<string, PersistedTopicRecord>): void {
    const target = this.resolveFilePath()
    if (target === null) {
      this.publish(next)
      return
    }
    const tmp = `${target}.tmp.${process.pid}.${crypto.randomBytes(6).toString('hex')}`
    try {
      fs.mkdirSync(path.dirname(target), { recursive: true, mode: 0o700 })
      const payload = { version: 1, topics: [...next.values()] } satisfies z.infer<typeof topicsFile>
      fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + '\n', { mode: 0o600, flush: true })
      fs.renameSync(tmp, target)
    } catch {
      try {
        fs.unlinkSync(tmp)
      } catch {
        // ignore
      }
      throw new HubRpcError(ErrorCode.Internal, '专题未保存，请检查主机的磁盘空间和写入权限后重试。')
    }
    this.publish(next)
  }

  getRecord(topicId: string): PersistedTopicRecord | undefined {
    this.ensureLoaded()
    return this.topics.get(topicId.trim())
  }

  requireRecord(topicId: string): PersistedTopicRecord {
    const rec = this.getRecord(topicId)
    if (!rec) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到专题：${topicId}`)
    }
    return rec
  }

  resolveSessionTopicId(session: SessionMeta): string | undefined {
    this.ensureLoaded()
    return this.matchTopic(session)
  }

  private matchTopic(session: SessionMeta): string | undefined {
    const explicit = session.topicId?.trim()
    if (explicit) return this.topics.has(explicit) ? explicit : undefined
    if (session.topicExcluded || this.linkedTopics.size === 0) return undefined

    let match: string | undefined
    for (const raw of [session.cwd, ...(session.workspaces ?? []), session.worktree?.baseRepoPath]) {
      if (!raw) continue
      const id = this.linkedTopics.get(normalizeTopicWorkspacePath(raw))
      if (id === undefined) continue
      if (id === null || (match && match !== id)) return undefined
      match = id
    }
    return match
  }

  matchesSessionWorkspace(rec: PersistedTopicRecord, session: SessionMeta): boolean {
    return this.resolveSessionTopicId(session) === rec.id
  }

  toSummary(rec: PersistedTopicRecord, allSessions: SessionMeta[]): TopicSummary {
    this.ensureLoaded()
    return this.summary(rec, allSessions.filter(s => !s.archived && this.matchTopic(s) === rec.id).length)
  }

  private summary(rec: PersistedTopicRecord, sessionCount: number): TopicSummary {
    const openItems = rec.items.filter(it => it.status !== 'done')
    const doneItemCount = rec.items.length - openItems.length
    const pendingVerifyCount = openItems.filter(it => it.status === 'pending_verify').length
    const needsConfirmationCount =
      openItems.filter(it => it.status === 'needs_confirmation').length +
      rec.decisions.filter(d => d.status === 'needs_confirmation').length
    const p0Count = openItems.filter(it => it.priority === 'p0').length
    const waitingCount = openItems.filter(it => it.status === 'waiting').length
    const decisionCount = rec.decisions.filter(d => d.status !== 'superseded').length

    return {
      id: rec.id,
      title: rec.title,
      ...(rec.goal ? { goal: rec.goal } : {}),
      primaryWorkspace: rec.primaryWorkspace,
      linkedWorkspaces: [...rec.linkedWorkspaces],
      ...(rec.briefPath ? { briefPath: rec.briefPath } : {}),
      status: rec.status,
      pinned: rec.pinned,
      ...(rec.activeWriterSessionId ? { activeWriterSessionId: rec.activeWriterSessionId } : {}),
      sessionCount,
      openItemCount: openItems.length,
      doneItemCount,
      pendingVerifyCount,
      needsConfirmationCount,
      p0Count,
      waitingCount,
      decisionCount,
      createdAt: rec.createdAt,
      updatedAt: rec.updatedAt,
    }
  }

  toDetail(
    rec: PersistedTopicRecord,
    allSessions: SessionMeta[],
    opts: {
      allowedRoots: string[]
      artifactsForSession?: (session: SessionMeta) => ArtifactInfo[]
    },
  ): TopicDetail {
    this.ensureLoaded()
    const boundSessions = allSessions
      .filter(s => this.matchTopic(s) === rec.id)
      .sort((a, b) => Number(Boolean(a.archived)) - Number(Boolean(b.archived)) || b.updatedAt - a.updatedAt)

    const summary = this.summary(rec, boundSessions.filter(s => !s.archived).length)
    const runningSessions = boundSessions.filter(
      s => !s.archived && (s.state === 'running' || s.state === 'waiting_permission'),
    )
    let concurrentWriterWarning: string | undefined
    if (runningSessions.length >= 2) {
      const names = runningSessions.slice(0, 3).map(s => `「${s.title}」`).join('、')
      concurrentWriterWarning = `当前专题有 ${runningSessions.length} 个会话正在同时运行（${names}），若操作同一工作区请注意避免并发写入覆盖。`
    }

    const artifactsByKey = new Map<string, ArtifactInfo>()
    if (opts.artifactsForSession) {
      for (const s of boundSessions) {
        if (s.archived) continue
        for (const art of opts.artifactsForSession(s)) {
          artifactsByKey.set(`${s.id}:${art.id}`, art)
        }
      }
    }
    const artifacts = [...artifactsByKey.values()].sort((a, b) => b.updatedAt - a.updatedAt).slice(0, 80)
    const brief = this.readBriefContent(rec, opts.allowedRoots)

    return {
      ...summary,
      decisions: [...rec.decisions].sort((a, b) => b.updatedAt - a.updatedAt),
      items: [...rec.items].sort(compareTopicItems),
      links: [...rec.links],
      ...(brief.content !== undefined ? { briefContent: brief.content } : {}),
      ...(brief.truncated !== undefined ? { briefTruncated: brief.truncated } : {}),
      sessions: boundSessions,
      artifacts,
      ...(concurrentWriterWarning ? { concurrentWriterWarning } : {}),
    }
  }

  listRecords(): PersistedTopicRecord[] {
    this.ensureLoaded()
    return [...this.topics.values()].sort((a, b) => b.updatedAt - a.updatedAt)
  }

  listSummaries(
    allSessions: SessionMeta[],
    opts?: { workspace?: string; includeArchived?: boolean },
  ): TopicSummary[] {
    this.ensureLoaded()
    const targetWs = opts?.workspace ? normalizeTopicWorkspacePath(opts.workspace) : ''
    const includeArchived = opts?.includeArchived === true

    const filtered = [...this.topics.values()].filter(rec => {
      if (!includeArchived && rec.status === 'archived') return false
      if (!targetWs) return true
      return rec.primaryWorkspace === targetWs || rec.linkedWorkspaces.includes(targetWs)
    })

    const counts = new Map<string, number>()
    for (const session of allSessions) {
      if (session.archived) continue
      const id = this.matchTopic(session)
      if (id) counts.set(id, (counts.get(id) ?? 0) + 1)
    }
    return filtered
      .map(rec => this.summary(rec, counts.get(rec.id) ?? 0))
      .sort((a, b) => {
        if (a.pinned !== b.pinned) return a.pinned ? -1 : 1
        if (a.status !== b.status) return a.status === 'active' ? -1 : 1
        return b.updatedAt - a.updatedAt || a.title.localeCompare(b.title)
      })
  }

  create(
    input: {
      title: string
      goal?: string
      primaryWorkspace: string
      linkedWorkspaces?: string[]
      briefPath?: string
      briefContent?: string
      pinned?: boolean
      links?: TopicExternalLink[]
    },
    allowedRoots: string[],
  ): PersistedTopicRecord {
    this.ensureLoaded()
    const title = input.title.replace(/\s+/g, ' ').trim().slice(0, 160)
    if (!title) {
      throw new HubRpcError(ErrorCode.InvalidParams, '专题名称不能为空。')
    }
    const primaryWorkspace = normalizeTopicWorkspacePath(
      resolveAllowedWorkspacePath(input.primaryWorkspace, allowedRoots),
    )
    const resolvedLinked = (input.linkedWorkspaces ?? []).map(w =>
      normalizeTopicWorkspacePath(resolveAllowedWorkspacePath(w, allowedRoots)),
    )

    let briefPath: string | undefined
    if (input.briefPath?.trim()) {
      briefPath =
        input.briefContent !== undefined
          ? writeContainedBriefFile(input.briefPath, input.briefContent, allowedRoots)
          : resolveContainedBriefPath(input.briefPath, allowedRoots)
    }

    const now = Date.now()
    const rec: PersistedTopicRecord = {
      id: `topic_${crypto.randomBytes(6).toString('hex')}`,
      title,
      ...(input.goal?.trim() ? { goal: input.goal.trim().slice(0, 1000) } : {}),
      primaryWorkspace,
      linkedWorkspaces: dedupeWorkspaces(primaryWorkspace, resolvedLinked),
      ...(briefPath ? { briefPath } : {}),
      status: 'active',
      pinned: Boolean(input.pinned),
      decisions: [],
      items: [],
      links: dedupeLinks(input.links),
      createdAt: now,
      updatedAt: now,
    }
    if (!briefPath && input.briefContent !== undefined) {
      this.writeHostedBrief(rec.id, input.briefContent)
    }
    this.save(rec)
    return this.requireRecord(rec.id)
  }

  update(
    topicId: string,
    patch: {
      title?: string
      goal?: string
      primaryWorkspace?: string
      linkedWorkspaces?: string[]
      briefPath?: string
      clearBriefPath?: boolean
      briefContent?: string
      status?: TopicStatus
      pinned?: boolean
      activeWriterSessionId?: string
      clearActiveWriter?: boolean
      links?: TopicExternalLink[]
    },
    allowedRoots: string[],
  ): PersistedTopicRecord {
    const prev = this.requireRecord(topicId)
    const nextPrimary = patch.primaryWorkspace?.trim()
      ? normalizeTopicWorkspacePath(resolveAllowedWorkspacePath(patch.primaryWorkspace, allowedRoots))
      : prev.primaryWorkspace
    const nextLinkedRaw =
      patch.linkedWorkspaces !== undefined
        ? patch.linkedWorkspaces.map(w =>
            normalizeTopicWorkspacePath(resolveAllowedWorkspacePath(w, allowedRoots)),
          )
        : prev.linkedWorkspaces

    let nextBriefPath = prev.briefPath
    if (patch.clearBriefPath) {
      nextBriefPath = undefined
    } else if (patch.briefPath !== undefined) {
      const trimmedPath = patch.briefPath.trim()
      if (!trimmedPath) {
        nextBriefPath = undefined
      } else if (patch.briefContent !== undefined) {
        nextBriefPath = writeContainedBriefFile(trimmedPath, patch.briefContent, allowedRoots)
      } else {
        nextBriefPath = resolveContainedBriefPath(trimmedPath, allowedRoots)
      }
    }

    if (patch.briefContent !== undefined) {
      if (nextBriefPath) {
        if (patch.briefPath === undefined) {
          nextBriefPath = writeContainedBriefFile(nextBriefPath, patch.briefContent, allowedRoots)
        }
      } else {
        this.writeHostedBrief(prev.id, patch.briefContent)
      }
    }

    const nextTitle =
      patch.title !== undefined ? patch.title.replace(/\s+/g, ' ').trim().slice(0, 160) : prev.title
    if (!nextTitle) {
      throw new HubRpcError(ErrorCode.InvalidParams, '专题名称不能为空。')
    }
    let nextGoal = prev.goal
    if (patch.goal !== undefined) {
      nextGoal = patch.goal.trim() ? patch.goal.trim().slice(0, 1000) : undefined
    }
    let nextWriter = prev.activeWriterSessionId
    if (patch.clearActiveWriter) {
      nextWriter = undefined
    } else if (patch.activeWriterSessionId !== undefined) {
      nextWriter = patch.activeWriterSessionId.trim() || undefined
    }

    const updated: PersistedTopicRecord = {
      ...prev,
      title: nextTitle,
      ...(nextGoal ? { goal: nextGoal } : {}),
      primaryWorkspace: nextPrimary,
      linkedWorkspaces: dedupeWorkspaces(nextPrimary, nextLinkedRaw),
      ...(nextBriefPath ? { briefPath: nextBriefPath } : {}),
      status: patch.status ?? prev.status,
      pinned: patch.pinned !== undefined ? patch.pinned : prev.pinned,
      ...(nextWriter ? { activeWriterSessionId: nextWriter } : {}),
      links: patch.links !== undefined ? dedupeLinks(patch.links) : prev.links,
      updatedAt: Date.now(),
    }
    if (!nextGoal) delete updated.goal
    if (!nextBriefPath) delete updated.briefPath
    if (!nextWriter) delete updated.activeWriterSessionId

    this.save(updated)
    return this.requireRecord(updated.id)
  }

  delete(topicId: string): boolean {
    this.ensureLoaded()
    const cleanId = topicId.trim()
    const next = new Map(this.topics)
    if (!next.delete(cleanId)) return false
    this.persist(next)
    this.removeHostedBrief(cleanId)
    return true
  }

  // Backward-compatible legacy structured mutations (retained so older Mobile/Desktop clients
  // continue working without wire errors).
  upsertDecision(topicId: string, input: TopicDecisionInput): { decision: TopicDecision; topic: PersistedTopicRecord } {
    const rec = this.requireRecord(topicId)
    const now = Date.now()
    const title = input.title.replace(/\s+/g, ' ').trim().slice(0, 200)
    if (!title) {
      throw new HubRpcError(ErrorCode.InvalidParams, '决策标题不能为空。')
    }
    const summary = input.summary.trim().slice(0, 4000)
    const id = input.id?.trim()
    if (id === '') throw new HubRpcError(ErrorCode.InvalidParams, '决策编号不能为空。')
    const existingIdx = id ? rec.decisions.findIndex(d => d.id === id) : -1
    const prev = existingIdx >= 0 ? rec.decisions[existingIdx] : undefined

    const decision: TopicDecision = {
      id: id ?? `dec_${crypto.randomBytes(5).toString('hex')}`,
      title,
      summary,
      status: input.status ?? prev?.status ?? 'active',
      ...(input.rationale !== undefined
        ? input.rationale.trim()
          ? { rationale: input.rationale.trim().slice(0, 2000) }
          : {}
        : prev?.rationale
          ? { rationale: prev.rationale }
          : {}),
      ...(input.supersededById !== undefined
        ? input.supersededById.trim()
          ? { supersededById: input.supersededById.trim().slice(0, 64) }
          : {}
        : prev?.supersededById
          ? { supersededById: prev.supersededById }
          : {}),
      evidence:
        input.evidence !== undefined
          ? dedupeEvidence(input.evidence)
          : prev?.evidence ?? [],
      createdAt: prev?.createdAt ?? now,
      updatedAt: now,
    }

    const nextDecisions = [...rec.decisions]
    if (existingIdx >= 0) nextDecisions[existingIdx] = decision
    else nextDecisions.unshift(decision)

    const updated: PersistedTopicRecord = {
      ...rec,
      decisions: nextDecisions,
      updatedAt: now,
    }
    this.save(updated)
    return { decision, topic: updated }
  }

  deleteDecision(topicId: string, decisionId: string): PersistedTopicRecord {
    const rec = this.requireRecord(topicId)
    const nextDecisions = rec.decisions.filter(d => d.id !== decisionId.trim())
    if (nextDecisions.length === rec.decisions.length) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到决策：${decisionId}`)
    }
    const updated: PersistedTopicRecord = {
      ...rec,
      decisions: nextDecisions,
      updatedAt: Date.now(),
    }
    this.save(updated)
    return updated
  }

  upsertItem(
    topicId: string,
    input: TopicItemInput,
  ): { item: TopicItem; unlockedItemIds: string[]; topic: PersistedTopicRecord } {
    const rec = this.requireRecord(topicId)
    const now = Date.now()
    const title = input.title.replace(/\s+/g, ' ').trim().slice(0, 200)
    if (!title) {
      throw new HubRpcError(ErrorCode.InvalidParams, '待跟进事项标题不能为空。')
    }

    const nextId = input.id?.trim() ?? `item_${crypto.randomBytes(5).toString('hex')}`
    if (!nextId) throw new HubRpcError(ErrorCode.InvalidParams, '待跟进事项编号不能为空。')
    const existingIdx = rec.items.findIndex(it => it.id === nextId)
    const prev = existingIdx >= 0 ? rec.items[existingIdx] : undefined
    const blockedByIds =
      input.blockedByIds !== undefined
        ? [...new Set(input.blockedByIds.map(id => id.trim()))].slice(0, 32)
        : prev?.blockedByIds ?? []
    checkForDependencyCycle(nextId, blockedByIds, rec.items)
    let nextStatus = input.status ?? prev?.status ?? (blockedByIds.length ? 'waiting' : 'in_progress')
    if (nextStatus === 'waiting' && prev?.blockedByIds.length && !blockedByIds.length) {
      nextStatus = 'needs_confirmation'
    }

    const item: TopicItem = {
      id: nextId,
      title,
      ...(input.summary !== undefined
        ? input.summary.trim()
          ? { summary: input.summary.trim().slice(0, 4000) }
          : {}
        : prev?.summary
          ? { summary: prev.summary }
          : {}),
      kind: input.kind ?? prev?.kind ?? 'followup',
      priority: input.priority ?? prev?.priority ?? 'p1',
      status: nextStatus,
      ...(input.waitingFor !== undefined
        ? input.waitingFor.trim()
          ? { waitingFor: input.waitingFor.trim().slice(0, 400) }
          : {}
        : prev?.waitingFor
          ? { waitingFor: prev.waitingFor }
          : {}),
      blockedByIds,
      ...(input.acceptanceCriteria !== undefined
        ? input.acceptanceCriteria.trim()
          ? { acceptanceCriteria: input.acceptanceCriteria.trim().slice(0, 2000) }
          : {}
        : prev?.acceptanceCriteria
          ? { acceptanceCriteria: prev.acceptanceCriteria }
          : {}),
      evidence:
        input.evidence !== undefined
          ? dedupeEvidence(input.evidence)
          : prev?.evidence ?? [],
      createdAt: prev?.createdAt ?? now,
      updatedAt: now,
      ...(nextStatus === 'done'
        ? { completedAt: prev?.completedAt ?? now }
        : {}),
    }

    const nextItems = [...rec.items]
    if (existingIdx >= 0) nextItems[existingIdx] = item
    else nextItems.unshift(item)

    const unlockedItemIds: string[] = []
    const updated: PersistedTopicRecord = {
      ...rec,
      items: reconcileDependencies(nextItems, now, unlockedItemIds),
      updatedAt: now,
    }
    this.save(updated)
    return { item: updated.items[existingIdx >= 0 ? existingIdx : 0]!, unlockedItemIds, topic: updated }
  }

  deleteItem(topicId: string, itemId: string): PersistedTopicRecord {
    const rec = this.requireRecord(topicId)
    const cleanId = itemId.trim()
    const nextItems = rec.items.filter(it => it.id !== cleanId)
    if (nextItems.length === rec.items.length) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到待跟进事项：${itemId}`)
    }
    const now = Date.now()
    const updated: PersistedTopicRecord = {
      ...rec,
      items: reconcileDependencies(nextItems, now),
      updatedAt: now,
    }
    this.save(updated)
    return updated
  }

  touch(topicId: string): void {
    const rec = this.getRecord(topicId)
    if (!rec) return
    this.save({ ...rec, updatedAt: Date.now() })
  }

  discoverBriefs(searchRoots: string[], allowedRoots: string[]): DiscoveredTopicBrief[] {
    this.ensureLoaded()
    const byBriefPath = new Map<string, string>()
    for (const rec of this.topics.values()) {
      if (rec.briefPath) {
        byBriefPath.set(normalizeTopicWorkspacePath(rec.briefPath), rec.id)
      }
    }

    const out: DiscoveredTopicBrief[] = []
    const seenPaths = new Set<string>()
    const MAX_RESULTS = 40

    const inspectFile = (filePath: string, workspaceRoot: string, kind: DiscoveredTopicBriefKind) => {
      if (out.length >= MAX_RESULTS) return
      let realPath: string
      try {
        realPath = resolveContainedBriefPath(filePath, allowedRoots)
      } catch {
        return
      }
      const norm = normalizeTopicWorkspacePath(realPath)
      if (seenPaths.has(norm)) return
      seenPaths.add(norm)
      const parentName = path.basename(path.dirname(realPath))
      const fallback = kind === 'topic' ? path.basename(realPath, path.extname(realPath)) : parentName
      out.push({
        path: realPath,
        workspace: workspaceRoot,
        title: extractBriefHeading(realPath, fallback),
        kind,
        ...(byBriefPath.get(norm) ? { existingTopicId: byBriefPath.get(norm) } : {}),
      })
    }

    const walk = (dir: string, workspaceRoot: string, depth: number) => {
      if (depth > 3 || out.length >= MAX_RESULTS) return
      let entries: fs.Dirent[]
      try {
        entries = fs.readdirSync(dir, { withFileTypes: true })
      } catch {
        return
      }
      const hasBrief = entries.some(e => e.isFile() && e.name === 'BRIEF.md')
      for (const entry of entries) {
        if (out.length >= MAX_RESULTS) break
        const full = path.join(dir, entry.name)
        if (entry.isFile()) {
          if (entry.name === 'BRIEF.md') {
            inspectFile(full, workspaceRoot, 'brief')
          } else if (entry.name === 'TASK.md' && !hasBrief) {
            inspectFile(full, workspaceRoot, 'task')
          }
        } else if (entry.isDirectory()) {
          if (entry.name === '.lework') {
            const topicsDir = path.join(full, 'topics')
            try {
              for (const t of fs.readdirSync(topicsDir, { withFileTypes: true })) {
                if (t.isFile() && /\.md$/i.test(t.name)) {
                  inspectFile(path.join(topicsDir, t.name), workspaceRoot, 'topic')
                }
              }
            } catch {
              // no .lework/topics directory
            }
            continue
          }
          if (entry.name.startsWith('.') || DISCOVER_SKIP_DIRS.has(entry.name)) continue
          walk(full, workspaceRoot, depth + 1)
        }
      }
    }

    const uniqueRoots = [...new Set(searchRoots.map(r => normalizeTopicWorkspacePath(r)).filter(Boolean))]
    for (const root of uniqueRoots) {
      if (out.length >= MAX_RESULTS) break
      walk(root, root, 0)
    }
    return out
  }
}

const ITEM_STATUS_ORDER: Record<TopicItem['status'], number> = {
  needs_confirmation: 0,
  in_progress: 1,
  pending_verify: 2,
  waiting: 3,
  done: 4,
}

const ITEM_PRIORITY_ORDER: Record<TopicItem['priority'], number> = {
  p0: 0,
  p1: 1,
  p2: 2,
}

function compareTopicItems(a: TopicItem, b: TopicItem): number {
  const sa = ITEM_STATUS_ORDER[a.status] ?? 9
  const sb = ITEM_STATUS_ORDER[b.status] ?? 9
  if (sa !== sb) return sa - sb
  const pa = ITEM_PRIORITY_ORDER[a.priority] ?? 9
  const pb = ITEM_PRIORITY_ORDER[b.priority] ?? 9
  if (pa !== pb) return pa - pb
  return b.updatedAt - a.updatedAt
}
