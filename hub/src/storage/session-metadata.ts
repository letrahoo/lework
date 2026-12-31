import fs from 'node:fs'
import path from 'node:path'
import type {
  AutomationSessionRef,
  ReasoningEffort,
  SessionForkOrigin,
  SessionMeta,
  SessionMode,
  SessionWorktreeInfo,
  TopicRole,
  ViewerRole,
} from '@lework/protocol'
import type { TopicContextSnapshot } from './topic-context.ts'
import { defaultDataDir } from '../platform/index.ts'

export type AutoTitleSource = 'llm' | 'heuristic'

export interface PersistedCancelledTurnMark {
  /** Number of raw host transcript events present when the user explicitly cancelled the turn. */
  afterRawCount: number
  /** Epoch ms when the cancellation was triggered. */
  ts: number
  /** Deterministic turnId emitted in the synthetic `turn.done(stopReason: 'cancelled')` event. */
  turnId: string
}

/**
 * Schema version for persisted `autoTitle`.
 * - v1 (implicit/missing): legacy `<Scope>-<Module>-<Feature>` prefixed titles
 * - v2: concise, prefix-free Claude-style AI session titles
 */
export const AUTO_TITLE_VERSION = 2

export function hasCurrentAutoTitle(rec?: SessionMetadataRecord): boolean {
  return Boolean(rec?.autoTitle?.trim() && (rec.autoTitleVersion ?? 1) >= AUTO_TITLE_VERSION)
}

export interface SessionMetadataRecord {
  customTitle?: string
  customCwd?: string
  autoTitle?: string
  autoTitleVersion?: number
  autoTitleSource?: AutoTitleSource
  autoTitleSignalCount?: number
  autoTitleUpdatedAt?: number
  archived?: boolean
  archivedAt?: number
  worktree?: SessionWorktreeInfo
  automation?: AutomationSessionRef
  forkedFrom?: SessionForkOrigin
  topicId?: string
  topicRole?: TopicRole
  topicExcluded?: boolean
  topicSnapshot?: TopicContextSnapshot
  preferredProviderId?: string
  preferredModel?: string
  preferredEffort?: ReasoningEffort
  preferredMode?: SessionMode
  diskModelAtOverride?: string
  ownerRole?: ViewerRole
  ownerTokenKid?: string
  ownerSubject?: string
  cancelledMarks?: PersistedCancelledTurnMark[]
  updatedAt: number
  filePath?: string
  nativeId?: string
  snapshotMeta?: SessionMeta
}

interface PersistedSessionMetadataFile {
  version: 1
  records: Record<string, SessionMetadataRecord>
}

export class SessionMetadataStore {
  private loadedFromPath: string | null = null
  private records = new Map<string, SessionMetadataRecord>()

  constructor(private readonly explicitFilePath?: string) {}

  private resolveFilePath(): string {
    return this.explicitFilePath ?? path.join(defaultDataDir(), 'session-meta.json')
  }

  private ensureLoaded(): void {
    const target = this.resolveFilePath()
    if (this.loadedFromPath === target) return
    this.loadedFromPath = target
    this.records.clear()
    try {
      if (!fs.existsSync(target)) return
      const raw = JSON.parse(fs.readFileSync(target, 'utf8')) as Partial<PersistedSessionMetadataFile>
      if (raw && typeof raw.records === 'object' && raw.records !== null) {
        for (const [id, rec] of Object.entries(raw.records)) {
          if (rec && typeof rec === 'object') {
            this.records.set(id, rec)
          }
        }
      }
    } catch {
      // Corrupted or empty file: start clean in memory without crashing
    }
  }

  private persist(): void {
    const target = this.resolveFilePath()
    const dir = path.dirname(target)
    try {
      fs.mkdirSync(dir, { recursive: true, mode: 0o700 })
      const payload: PersistedSessionMetadataFile = {
        version: 1,
        records: Object.fromEntries(this.records.entries()),
      }
      const tmp = `${target}.tmp.${process.pid}`
      fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + '\n', { mode: 0o600 })
      fs.renameSync(tmp, target)
    } catch {
      // Best-effort persistence (e.g. read-only sandbox)
    }
  }

  get(sessionId: string): SessionMetadataRecord | undefined {
    this.ensureLoaded()
    return this.records.get(sessionId)
  }

  applyToMeta(meta: SessionMeta): SessionMeta {
    this.ensureLoaded()
    const rec = this.records.get(meta.id)
    const cleanCustom = rec?.customTitle?.trim()
    const cleanCustomCwd = rec?.customCwd?.trim()
    const cleanAuto = (hasCurrentAutoTitle(rec) ? rec?.autoTitle?.trim() : undefined) || meta.autoTitle?.trim()
    const isArchived = rec?.archived === true
    const persistedWorktree = rec?.worktree ?? meta.worktree
    const persistedAutomation = rec?.automation ?? meta.automation
    const persistedForkedFrom = rec?.forkedFrom ?? meta.forkedFrom
    const excluded = rec?.topicExcluded ?? (!rec?.topicId && meta.topicExcluded)
    const persistedTopicId = excluded ? undefined : rec?.topicId?.trim() || meta.topicId
    const persistedTopicRole = rec?.topicId ? rec.topicRole : meta.topicRole
    const diskModelChangedSinceOverride =
      Boolean(rec?.preferredModel) &&
      Boolean(meta.model) &&
      Boolean(rec?.diskModelAtOverride) &&
      meta.model !== rec?.diskModelAtOverride &&
      meta.model !== rec?.preferredModel

    const effectiveProviderId =
      !diskModelChangedSinceOverride && rec?.preferredProviderId
        ? rec.preferredProviderId
        : meta.providerId
    const effectiveModel =
      !diskModelChangedSinceOverride && rec?.preferredModel ? rec.preferredModel : meta.model
    const effectiveEffort =
      !diskModelChangedSinceOverride && rec?.preferredEffort
        ? rec.preferredEffort
        : meta.reasoningEffort
    const effectiveMode = rec?.preferredMode ?? meta.mode

    if (
      !cleanCustom &&
      !cleanCustomCwd &&
      !cleanAuto &&
      !isArchived &&
      !persistedWorktree &&
      !persistedAutomation &&
      !persistedForkedFrom &&
      !excluded &&
      !persistedTopicId &&
      !persistedTopicRole &&
      effectiveProviderId === meta.providerId &&
      effectiveModel === meta.model &&
      effectiveEffort === meta.reasoningEffort &&
      effectiveMode === meta.mode
    ) {
      if (
        !meta.customTitle &&
        !meta.customCwd &&
        !meta.autoTitle &&
        !meta.archived &&
        meta.archivedAt === undefined &&
        !meta.worktree &&
        !meta.automation &&
        !meta.forkedFrom &&
        !meta.topicId &&
        !meta.topicRole
      ) {
        return meta
      }
      const copy = { ...meta }
      delete copy.customTitle
      delete copy.customCwd
      delete copy.autoTitle
      delete copy.archived
      delete copy.archivedAt
      delete copy.worktree
      delete copy.automation
      delete copy.forkedFrom
      delete copy.topicId
      delete copy.topicRole
      return copy
    }
    const copy: SessionMeta = {
      ...meta,
      title: cleanCustom || cleanAuto || meta.title,
      ...(effectiveProviderId ? { providerId: effectiveProviderId } : {}),
      ...(effectiveModel ? { model: effectiveModel } : {}),
      ...(effectiveEffort ? { reasoningEffort: effectiveEffort } : {}),
      ...(effectiveMode ? { mode: effectiveMode } : {}),
    }
    if (cleanCustom) {
      copy.customTitle = cleanCustom
    } else {
      delete copy.customTitle
    }
    if (cleanCustomCwd) {
      copy.cwd = cleanCustomCwd
      copy.customCwd = cleanCustomCwd
      const extras = (meta.workspaces ?? []).filter(
        w => Boolean(w && w.trim()) && w !== cleanCustomCwd && w !== meta.cwd,
      )
      copy.workspaces = [cleanCustomCwd, ...new Set(extras)]
    } else {
      delete copy.customCwd
    }
    if (cleanAuto) {
      copy.autoTitle = cleanAuto
    } else {
      delete copy.autoTitle
    }
    if (isArchived) {
      copy.archived = true
      copy.archivedAt = rec!.archivedAt ?? rec!.updatedAt
    } else {
      delete copy.archived
      delete copy.archivedAt
    }
    if (persistedWorktree) {
      copy.worktree = persistedWorktree
    } else {
      delete copy.worktree
    }
    if (persistedAutomation) {
      copy.automation = persistedAutomation
    } else {
      delete copy.automation
    }
    if (persistedForkedFrom) {
      copy.forkedFrom = persistedForkedFrom
    } else {
      delete copy.forkedFrom
    }
    if (excluded) copy.topicExcluded = true
    else delete copy.topicExcluded
    if (persistedTopicId) {
      copy.topicId = persistedTopicId
      if (persistedTopicRole) copy.topicRole = persistedTopicRole
      else delete copy.topicRole
    } else {
      delete copy.topicId
      delete copy.topicRole
    }
    return copy
  }

  private hasPersistedFields(rec: SessionMetadataRecord): boolean {
    return Boolean(
      rec.customTitle ||
        rec.customCwd ||
        hasCurrentAutoTitle(rec) ||
        rec.archived ||
        rec.worktree ||
        rec.automation ||
        rec.forkedFrom ||
        rec.topicId ||
        rec.topicExcluded ||
        rec.topicSnapshot ||
        rec.preferredProviderId ||
        rec.preferredModel ||
        rec.preferredEffort ||
        rec.preferredMode ||
        (rec.ownerRole && rec.ownerRole !== 'owner') ||
        (rec.ownerSubject && rec.ownerSubject !== 'owner') ||
        rec.ownerTokenKid ||
        rec.nativeId ||
        (rec.cancelledMarks && rec.cancelledMarks.length > 0),
    )
  }

  forget(...sessionIds: Array<string | undefined>): void {
    this.ensureLoaded()
    let changed = false
    for (const rawId of sessionIds) {
      const id = rawId?.trim()
      if (id && this.records.delete(id)) {
        changed = true
      }
    }
    if (changed) {
      this.persist()
    }
  }

  setCustomCwd(
    sessionId: string,
    cwd: string | undefined,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const clean = cwd?.trim() || undefined
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (clean) {
        next.customCwd = clean
      } else {
        delete next.customCwd
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  getCancelledMarks(sessionId: string): PersistedCancelledTurnMark[] {
    this.ensureLoaded()
    const raw = this.records.get(sessionId)?.cancelledMarks
    if (!Array.isArray(raw) || raw.length === 0) return []
    return raw.filter(
      m =>
        m &&
        typeof m.afterRawCount === 'number' &&
        Number.isFinite(m.afterRawCount) &&
        m.afterRawCount > 0 &&
        typeof m.ts === 'number' &&
        typeof m.turnId === 'string' &&
        m.turnId.length > 0,
    )
  }

  recordCancelledMark(
    sessionId: string,
    mark: PersistedCancelledTurnMark,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    if (!Number.isFinite(mark.afterRawCount) || mark.afterRawCount <= 0 || !mark.turnId) return
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const mergedMarks = mergeCancelledMarks(prev?.cancelledMarks, [mark])
      const next: SessionMetadataRecord = {
        ...prev,
        cancelledMarks: mergedMarks,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      this.records.set(id, next)
    }
    this.persist()
  }

  setAutomation(
    sessionId: string,
    automation: AutomationSessionRef | undefined,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (automation) {
        next.automation = automation
      } else {
        delete next.automation
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  setForkedFrom(
    sessionId: string,
    forkedFrom: SessionForkOrigin | undefined,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (forkedFrom) {
        next.forkedFrom = forkedFrom
      } else {
        delete next.forkedFrom
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  recordTopicDelivery(sessionId: string, snapshot: TopicContextSnapshot, aliases: string[]): void {
    this.ensureLoaded()
    for (const id of new Set([sessionId, ...aliases])) {
      const prev = this.records.get(id)
      if (prev?.topicExcluded || (prev?.topicId && prev.topicId !== snapshot.topicId)) continue
      this.records.set(id, { ...prev, topicSnapshot: snapshot, updatedAt: Date.now() })
    }
    this.persist()
  }

  setTopic(
    sessionId: string,
    topicId: string | undefined,
    role: TopicRole | undefined,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const cleanTopicId = topicId?.trim() || undefined
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (next.topicSnapshot?.topicId !== cleanTopicId) delete next.topicSnapshot
      if (cleanTopicId) {
        delete next.topicExcluded
        next.topicId = cleanTopicId
        if (role) next.topicRole = role
        else delete next.topicRole
      } else {
        next.topicExcluded = true
        delete next.topicId
        delete next.topicRole
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  clearTopicReferences(topicId: string): string[] {
    this.ensureLoaded()
    const clean = topicId.trim()
    if (!clean) return []
    const affected: string[] = []
    for (const [id, rec] of this.records.entries()) {
      if (rec.topicId !== clean && rec.topicSnapshot?.topicId !== clean) continue
      affected.push(id)
      const next: SessionMetadataRecord = { ...rec, updatedAt: Date.now() }
      delete next.topicSnapshot
      if (rec.topicId === clean) {
        delete next.topicId
        delete next.topicRole
        next.topicExcluded = true
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    if (affected.length > 0) {
      this.persist()
    }
    return affected
  }

  setWorktree(
    sessionId: string,
    worktree: SessionWorktreeInfo | undefined,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (worktree) {
        next.worktree = worktree
      } else {
        delete next.worktree
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  setSessionPrefs(
    sessionId: string,
    prefs: {
      providerId?: string
      model?: string
      reasoningEffort?: ReasoningEffort
      mode?: SessionMode
    },
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (prefs.providerId?.trim()) {
        next.preferredProviderId = prefs.providerId.trim()
      }
      if (prefs.model?.trim()) {
        next.preferredModel = prefs.model.trim()
        next.diskModelAtOverride = ctx?.baseMeta?.model ?? prev?.diskModelAtOverride
      }
      if (prefs.reasoningEffort) {
        next.preferredEffort = prefs.reasoningEffort
      }
      if (prefs.mode) {
        next.preferredMode = prefs.mode
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  rename(
    sessionId: string,
    rawTitle: string,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const cleanTitle = rawTitle.replace(/\s+/g, ' ').trim().slice(0, 120)
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (cleanTitle) {
        next.customTitle = cleanTitle
      } else {
        delete next.customTitle
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  setAutoTitle(
    sessionId: string,
    rawTitle: string,
    opts: {
      source: AutoTitleSource
      signalCount: number
      clearCustomTitle?: boolean
    },
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const cleanTitle = rawTitle.replace(/\s+/g, ' ').trim().slice(0, 120)
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (opts.clearCustomTitle) {
        delete next.customTitle
      }
      if (cleanTitle) {
        next.autoTitle = cleanTitle
        next.autoTitleVersion = AUTO_TITLE_VERSION
        next.autoTitleSource = opts.source
        next.autoTitleSignalCount = opts.signalCount
        next.autoTitleUpdatedAt = now
      } else {
        delete next.autoTitle
        delete next.autoTitleVersion
        delete next.autoTitleSource
        delete next.autoTitleSignalCount
        delete next.autoTitleUpdatedAt
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  setArchived(
    sessionId: string,
    archived: boolean,
    ctx?: {
      hostAliasId?: string
      filePath?: string
      nativeId?: string
      baseMeta?: SessionMeta
    },
  ): void {
    this.ensureLoaded()
    const now = Date.now()
    const ids = [sessionId, ctx?.hostAliasId].filter((v): v is string => Boolean(v && v.trim()))
    for (const id of new Set(ids)) {
      const prev = this.records.get(id)
      const next: SessionMetadataRecord = {
        ...prev,
        updatedAt: now,
        ...(ctx?.filePath ? { filePath: ctx.filePath } : {}),
        ...(ctx?.nativeId ? { nativeId: ctx.nativeId } : {}),
        ...(ctx?.baseMeta ? { snapshotMeta: stripOverrides(ctx.baseMeta, id) } : {}),
      }
      if (archived) {
        next.archived = true
        next.archivedAt = prev?.archivedAt ?? now
      } else {
        delete next.archived
        delete next.archivedAt
      }
      if (!this.hasPersistedFields(next)) {
        this.records.delete(id)
      } else {
        this.records.set(id, next)
      }
    }
    this.persist()
  }

  linkAlias(hubSessionId: string, hostSessionId: string): void {
    this.ensureLoaded()
    const hubRec = this.records.get(hubSessionId)
    const hostRec = this.records.get(hostSessionId)
    if (!hubRec && !hostRec) return
    const hubValidAuto = hasCurrentAutoTitle(hubRec)
    const hostValidAuto = hasCurrentAutoTitle(hostRec)
    const preferHubAuto =
      hubValidAuto &&
      (!hostValidAuto ||
        (hubRec!.autoTitleSource === 'llm' && hostRec!.autoTitleSource !== 'llm') ||
        (hubRec!.autoTitleUpdatedAt ?? 0) >= (hostRec!.autoTitleUpdatedAt ?? 0))
    const chosenAutoRec = preferHubAuto ? hubRec : (hostValidAuto ? hostRec : hubValidAuto ? hubRec : undefined)
    const topic = hubRec?.topicId || hubRec?.topicExcluded ? hubRec : hostRec
    const merged: SessionMetadataRecord = {
      ...hostRec,
      ...hubRec,
      customTitle: hubRec?.customTitle ?? hostRec?.customTitle,
      autoTitle: chosenAutoRec?.autoTitle,
      autoTitleVersion: chosenAutoRec?.autoTitle ? AUTO_TITLE_VERSION : undefined,
      autoTitleSource: chosenAutoRec?.autoTitleSource,
      autoTitleSignalCount: chosenAutoRec?.autoTitleSignalCount,
      autoTitleUpdatedAt: chosenAutoRec?.autoTitleUpdatedAt,
      customCwd: hubRec?.customCwd ?? hostRec?.customCwd,
      archived: hubRec?.archived ?? hostRec?.archived,
      archivedAt: hubRec?.archivedAt ?? hostRec?.archivedAt,
      worktree: hubRec?.worktree ?? hostRec?.worktree,
      automation: hubRec?.automation ?? hostRec?.automation,
      forkedFrom: hubRec?.forkedFrom ?? hostRec?.forkedFrom,
      topicId: topic?.topicId,
      topicRole: topic?.topicRole,
      topicExcluded: topic?.topicExcluded,
      topicSnapshot: topic?.topicExcluded ? undefined : [hubRec?.topicSnapshot, hostRec?.topicSnapshot]
        .find(snapshot => snapshot && (!topic?.topicId || topic.topicId === snapshot.topicId)),
      preferredProviderId: hubRec?.preferredProviderId ?? hostRec?.preferredProviderId,
      preferredModel: hubRec?.preferredModel ?? hostRec?.preferredModel,
      preferredEffort: hubRec?.preferredEffort ?? hostRec?.preferredEffort,
      preferredMode: hubRec?.preferredMode ?? hostRec?.preferredMode,
      diskModelAtOverride: hubRec?.diskModelAtOverride ?? hostRec?.diskModelAtOverride,
      cancelledMarks: mergeCancelledMarks(hostRec?.cancelledMarks, hubRec?.cancelledMarks),
      updatedAt: Math.max(hubRec?.updatedAt ?? 0, hostRec?.updatedAt ?? 0, Date.now()),
    }
    this.records.set(hubSessionId, merged)
    this.records.set(hostSessionId, merged)
    this.persist()
  }

  pinnedHostEntries(): Array<{ sessionId: string; record: SessionMetadataRecord }> {
    this.ensureLoaded()
    const out: Array<{ sessionId: string; record: SessionMetadataRecord }> = []
    for (const [sessionId, record] of this.records.entries()) {
      if (sessionId.startsWith('host:') && (record.archived || record.customTitle || record.customCwd || record.topicId)) {
        out.push({ sessionId, record })
      }
    }
    return out
  }

  /**
   * Returns all session IDs that are currently archived (`archived === true`) AND whose
   * `archivedAt` timestamp is at or before `cutoffMs`. Active (`!archived`) sessions are NEVER returned.
   */
  setOwner(sessionId: string, ownerRole: ViewerRole, ownerTokenKid?: string, ownerSubject?: string): void {
    this.ensureLoaded()
    const prev = this.records.get(sessionId)
    this.records.set(sessionId, {
      ...prev,
      ownerRole,
      ...(ownerTokenKid ? { ownerTokenKid } : {}),
      ...(ownerSubject ? { ownerSubject } : {}),
      updatedAt: Date.now(),
    })
    this.persist()
  }

  expiredArchivedSessionIds(cutoffMs: number): string[] {
    this.ensureLoaded()
    const out: string[] = []
    for (const [sessionId, record] of this.records.entries()) {
      if (record.archived !== true) continue
      const archivedTs = record.archivedAt ?? record.updatedAt
      if (typeof archivedTs === 'number' && archivedTs > 0 && archivedTs <= cutoffMs) {
        out.push(sessionId)
      }
    }
    return out
  }
}

function mergeCancelledMarks(
  a?: PersistedCancelledTurnMark[],
  b?: PersistedCancelledTurnMark[],
): PersistedCancelledTurnMark[] | undefined {
  const byAnchor = new Map<number, PersistedCancelledTurnMark>()
  for (const list of [a, b]) {
    if (!Array.isArray(list)) continue
    for (const m of list) {
      if (
        !m ||
        typeof m.afterRawCount !== 'number' ||
        !Number.isFinite(m.afterRawCount) ||
        m.afterRawCount <= 0 ||
        typeof m.ts !== 'number' ||
        typeof m.turnId !== 'string' ||
        !m.turnId
      ) {
        continue
      }
      const existing = byAnchor.get(m.afterRawCount)
      if (!existing || m.ts < existing.ts) {
        byAnchor.set(m.afterRawCount, { afterRawCount: m.afterRawCount, ts: m.ts, turnId: m.turnId })
      }
    }
  }
  if (byAnchor.size === 0) return undefined
  const sorted = [...byAnchor.values()].sort((x, y) => x.afterRawCount - y.afterRawCount || x.ts - y.ts)
  return sorted.length > 64 ? sorted.slice(sorted.length - 64) : sorted
}

// Live child handles (including their per-delegation stop grants) never belong in durable history.
export function withoutLiveSubagents(meta: SessionMeta): SessionMeta {
  if (!meta.subagents?.some(s => s.id.startsWith('live:claude-subagent:'))) return meta
  const subagents = meta.subagents.filter(s => !s.id.startsWith('live:claude-subagent:'))
  return { ...meta, subagents: subagents.length ? subagents : undefined }
}

function stripOverrides(meta: SessionMeta, overrideId: string): SessionMeta {
  const copy: SessionMeta = { ...withoutLiveSubagents(meta), id: overrideId }
  delete copy.customTitle
  delete copy.customCwd
  delete copy.autoTitle
  delete copy.archived
  delete copy.archivedAt
  delete copy.topicId
  delete copy.topicRole
  delete copy.topicExcluded
  return copy
}
