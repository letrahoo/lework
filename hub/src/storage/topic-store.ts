import crypto from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import {
  ErrorCode,
  type ArtifactInfo,
  type DiscoveredTopicBrief,
  type DiscoveredTopicBriefKind,
  type SessionMeta,
  type TopicDecision,
  type TopicDecisionInput,
  type TopicDetail,
  type TopicEvidenceRef,
  type TopicExternalLink,
  type TopicItem,
  type TopicItemInput,
  type TopicStatus,
  type TopicSummary,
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

export interface PersistedTopicRecord {
  id: string
  title: string
  goal?: string
  primaryWorkspace: string
  linkedWorkspaces: string[]
  briefPath?: string
  status: TopicStatus
  pinned: boolean
  activeWriterSessionId?: string
  decisions: TopicDecision[]
  items: TopicItem[]
  links: TopicExternalLink[]
  createdAt: number
  updatedAt: number
}

interface PersistedTopicsFile {
  version: 1
  topics: PersistedTopicRecord[]
}

export function normalizeTopicWorkspacePath(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''
  const unified = trimmed.replace(/\\/g, '/').replace(/\/+/g, '/')
  if (unified === '/') return '/'
  return unified.replace(/\/+$/, '')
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
  // Re-verify real target (following symlinks) stays inside at least one allowed root.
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

export class TopicStore {
  private loadedFromPath: string | null = null
  private topics = new Map<string, PersistedTopicRecord>()

  constructor(private readonly explicitFilePath?: string) {}

  private resolveFilePath(): string {
    return this.explicitFilePath ?? path.join(defaultDataDir(), 'topics.json')
  }

  private ensureLoaded(): void {
    const target = this.resolveFilePath()
    if (this.loadedFromPath === target) return
    this.loadedFromPath = target
    this.topics.clear()
    try {
      if (!fs.existsSync(target)) return
      const raw = JSON.parse(fs.readFileSync(target, 'utf8')) as Partial<PersistedTopicsFile>
      if (Array.isArray(raw?.topics)) {
        for (const rec of raw.topics) {
          if (rec && typeof rec === 'object' && typeof rec.id === 'string' && rec.id.trim()) {
            this.topics.set(rec.id, {
              ...rec,
              primaryWorkspace: normalizeTopicWorkspacePath(rec.primaryWorkspace ?? ''),
              linkedWorkspaces: dedupeWorkspaces(rec.primaryWorkspace ?? '', rec.linkedWorkspaces),
              status: rec.status === 'archived' ? 'archived' : 'active',
              pinned: Boolean(rec.pinned),
              decisions: Array.isArray(rec.decisions) ? rec.decisions : [],
              items: Array.isArray(rec.items) ? rec.items : [],
              links: Array.isArray(rec.links) ? rec.links : [],
            })
          }
        }
      }
    } catch {
      // Corrupted or empty file: start clean without crashing
    }
  }

  private persist(): void {
    const target = this.resolveFilePath()
    const dir = path.dirname(target)
    try {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
      const payload: PersistedTopicsFile = {
        version: 1,
        topics: [...this.topics.values()],
      }
      const tmp = `${target}.tmp.${process.pid}.${crypto.randomBytes(3).toString('hex')}`
      fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + '\n', { mode: 0o600 })
      fs.renameSync(tmp, target)
    } catch {
      // Best-effort persistence (e.g. read-only sandbox)
    }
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

  matchesSessionWorkspace(rec: PersistedTopicRecord, session: SessionMeta): boolean {
    if (session.topicId === rec.id) return true
    const candidates = [
      session.worktree?.baseRepoPath,
      ...(session.workspaces ?? []),
      session.cwd,
    ]
      .map(p => (p ? normalizeTopicWorkspacePath(p) : ''))
      .filter(Boolean)
    const linked = new Set(rec.linkedWorkspaces)
    return candidates.some(c => linked.has(c))
  }

  toSummary(rec: PersistedTopicRecord, allSessions: SessionMeta[]): TopicSummary {
    const bound = allSessions.filter(s => s.topicId === rec.id && !s.archived)
    const openItems = rec.items.filter(it => it.status !== 'done')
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
      sessionCount: bound.length,
      openItemCount: openItems.length,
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
    const summary = this.toSummary(rec, allSessions)
    const boundSessions = allSessions
      .filter(s => s.topicId === rec.id)
      .sort((a, b) => Number(Boolean(a.archived)) - Number(Boolean(b.archived)) || b.updatedAt - a.updatedAt)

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
    const brief = readContainedBriefContent(rec.briefPath, opts.allowedRoots)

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

    return filtered
      .map(rec => this.toSummary(rec, allSessions))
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
    const briefPath = input.briefPath?.trim()
      ? resolveContainedBriefPath(input.briefPath, allowedRoots)
      : undefined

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
    this.topics.set(rec.id, rec)
    this.persist()
    return rec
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
      nextBriefPath = patch.briefPath.trim()
        ? resolveContainedBriefPath(patch.briefPath, allowedRoots)
        : undefined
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

    this.topics.set(updated.id, updated)
    this.persist()
    return updated
  }

  delete(topicId: string): boolean {
    this.ensureLoaded()
    const deleted = this.topics.delete(topicId.trim())
    if (deleted) this.persist()
    return deleted
  }

  upsertDecision(topicId: string, input: TopicDecisionInput): { decision: TopicDecision; topic: PersistedTopicRecord } {
    const rec = this.requireRecord(topicId)
    const now = Date.now()
    const title = input.title.replace(/\s+/g, ' ').trim().slice(0, 200)
    if (!title) {
      throw new HubRpcError(ErrorCode.InvalidParams, '决策标题不能为空。')
    }
    const summary = input.summary.trim().slice(0, 4000)
    const existingIdx = input.id ? rec.decisions.findIndex(d => d.id === input.id) : -1
    const prev = existingIdx >= 0 ? rec.decisions[existingIdx] : undefined

    const decision: TopicDecision = {
      id: prev?.id ?? input.id?.trim() ?? `dec_${crypto.randomBytes(5).toString('hex')}`,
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
    this.topics.set(updated.id, updated)
    this.persist()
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
    this.topics.set(updated.id, updated)
    this.persist()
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

    const existingIdx = input.id ? rec.items.findIndex(it => it.id === input.id) : -1
    const prev = existingIdx >= 0 ? rec.items[existingIdx] : undefined
    const nextId = prev?.id ?? input.id?.trim() ?? `item_${crypto.randomBytes(5).toString('hex')}`
    const nextStatus = input.status ?? prev?.status ?? 'in_progress'
    const blockedByIds =
      input.blockedByIds !== undefined
        ? [...new Set(input.blockedByIds.map(id => id.trim()).filter(id => id && id !== nextId))].slice(0, 32)
        : prev?.blockedByIds ?? []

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

    // Dependency-chain auto-unlock: when an item reaches `done`, any `waiting` item whose
    // `blockedByIds` are all `done` automatically re-enters `in_progress` so deferred cleanup
    // or follow-up steps never fall through the cracks.
    const unlockedItemIds: string[] = []
    if (nextStatus === 'done') {
      const statusById = new Map(nextItems.map(it => [it.id, it.status]))
      for (let i = 0; i < nextItems.length; i++) {
        const candidate = nextItems[i]!
        if (candidate.status !== 'waiting') continue
        if (candidate.blockedByIds.length === 0) continue
        if (!candidate.blockedByIds.includes(item.id)) continue
        const allBlockersDone = candidate.blockedByIds.every(bid => statusById.get(bid) === 'done')
        if (allBlockersDone) {
          nextItems[i] = {
            ...candidate,
            status: 'in_progress',
            updatedAt: now,
          }
          unlockedItemIds.push(candidate.id)
        }
      }
    }

    const updated: PersistedTopicRecord = {
      ...rec,
      items: nextItems,
      updatedAt: now,
    }
    this.topics.set(updated.id, updated)
    this.persist()
    return { item, unlockedItemIds, topic: updated }
  }

  deleteItem(topicId: string, itemId: string): PersistedTopicRecord {
    const rec = this.requireRecord(topicId)
    const cleanId = itemId.trim()
    const nextItems = rec.items
      .filter(it => it.id !== cleanId)
      .map(it =>
        it.blockedByIds.includes(cleanId)
          ? { ...it, blockedByIds: it.blockedByIds.filter(b => b !== cleanId) }
          : it,
      )
    if (nextItems.length === rec.items.length) {
      throw new HubRpcError(ErrorCode.NotFound, `未找到待跟进事项：${itemId}`)
    }
    const updated: PersistedTopicRecord = {
      ...rec,
      items: nextItems,
      updatedAt: Date.now(),
    }
    this.topics.set(updated.id, updated)
    this.persist()
    return updated
  }

  touch(topicId: string): void {
    const rec = this.getRecord(topicId)
    if (!rec) return
    rec.updatedAt = Date.now()
    this.persist()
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
