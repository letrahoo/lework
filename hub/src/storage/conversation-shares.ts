import { createHash, randomBytes } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { DatabaseSync } from 'node:sqlite'
import {
  ErrorCode, SharedConversation, type MethodParams, type MethodResult, type SharedMessage, type SharePreview,
} from '@lework/protocol'
import { defaultDataDir } from '../platform/index.ts'
import { HubRpcError } from '../security/path-guard.ts'
import type { SessionManager, ViewerIdentity } from '../session-manager.ts'
import { extractIndexableMessages } from './search-index.ts'

const LIFETIME_MS = 7 * 24 * 60 * 60 * 1000
const MESSAGE_LIMIT = 65_536
const MAX_PREVIEW_CHARS = 256_000

/** Only share.read crosses viewer subjects. Never persist the session ID, title, events or a client-supplied body. */
export class ConversationShares {
  private db?: DatabaseSync
  private cleanup?: NodeJS.Timeout
  constructor(
    private readonly hubId: string,
    private readonly sessions: Pick<SessionManager, 'assertViewerCanAccessSession' | 'subscribeSnapshot'>,
    private readonly dir = defaultDataDir(),
    private readonly now = Date.now,
  ) {}

  private checkHub(hubId: string) {
    if (hubId !== this.hubId) throw new HubRpcError(ErrorCode.NotFound, '分享不属于这台主机')
  }

  preview(p: MethodParams<'share.preview'>, viewer: ViewerIdentity, cutoff?: number): SharePreview {
    this.checkHub(p.hubId)
    this.sessions.assertViewerCanAccessSession(p.sessionId, viewer)
    // This takes a history window without subscribing the socket to any further events.
    const window = this.sessions.subscribeSnapshot(p.sessionId, -1, {
      limit: 4000, ...(cutoff == null ? {} : { beforeSeq: cutoff + 1 }),
    })
    const throughSeq = window.events.at(-1)?.seq ?? -1
    const visible = extractIndexableMessages(window.events.filter(e =>
      e.sessionId === p.sessionId && (e.type === 'message.user' ||
        (e.type === 'message.assistant.delta' && e.phase !== 'commentary')),
    ), MESSAGE_LIMIT + 1)
    const messages: SharedMessage[] = []
    let remaining = MAX_PREVIEW_CHARS
    let truncated = window.hasMoreBefore
    for (let i = visible.length - 1; i >= 0 && messages.length < 256; i--) {
      const { role, text } = visible[i]!
      const body = text.length > MESSAGE_LIMIT ? text.slice(0, MESSAGE_LIMIT - 20) + '\n…（内容过长，已截断）' : text
      if (body.length > remaining) break
      if (body !== text) truncated = true
      messages.push({ role, text: body })
      remaining -= body.length
    }
    messages.reverse()
    const revision = createHash('sha256')
      .update(JSON.stringify([this.hubId, viewer.subject, p.sessionId, throughSeq, messages])).digest('hex')
    return { messages, throughSeq, revision, truncated: truncated || messages.length < visible.length }
  }

  create(p: MethodParams<'share.create'>, viewer: ViewerIdentity): MethodResult<'share.create'> {
    // Fail closed if a history file was rewritten or its sequence numbers changed during selection.
    const preview = this.preview(p, viewer, p.throughSeq)
    if (preview.revision !== p.revision) throw new HubRpcError(ErrorCode.Conflict, '会话内容有变化，请重新预览')
    const selected = new Set(p.indexes)
    const messages = preview.messages.filter((_, index) => selected.has(index))
    if (!messages.length || messages.length !== p.indexes.length) {
      throw new HubRpcError(ErrorCode.InvalidParams, '请选择预览中的消息')
    }
    const db = this.open()
    this.removeExpired(db)
    const count = db.prepare('SELECT count(*) AS total, sum(author = ?) AS mine FROM shares WHERE hub = ?')
      .get(viewer.subject, this.hubId)!
    if (Number(count.mine) >= 100 || Number(count.total) >= 512) {
      throw new HubRpcError(ErrorCode.Conflict, '分享数量已达上限，请先撤销旧链接或等它过期')
    }
    const shareId = randomBytes(16).toString('hex')
    const expiresAt = this.now() + LIFETIME_MS
    db.prepare('INSERT INTO shares (id, hub, author, expires, messages) VALUES (?, ?, ?, ?, ?)')
      .run(shareId, this.hubId, viewer.subject, expiresAt, JSON.stringify(messages))
    return { shareId, expiresAt }
  }

  read(p: MethodParams<'share.read'>, viewer: ViewerIdentity): MethodResult<'share.read'> {
    this.checkHub(p.hubId)
    const row = this.open().prepare('SELECT author, expires, messages FROM shares WHERE hub = ? AND id = ? AND expires > ?')
      .get(this.hubId, p.shareId, this.now())
    if (!row) throw new HubRpcError(ErrorCode.NotFound, '分享不存在、已过期或已撤销')
    return SharedConversation.parse({
      messages: JSON.parse(String(row.messages)), expiresAt: row.expires, canRevoke: row.author === viewer.subject,
    })
  }

  revoke(p: MethodParams<'share.revoke'>, viewer: ViewerIdentity): MethodResult<'share.revoke'> {
    this.checkHub(p.hubId)
    const result = this.open().prepare('DELETE FROM shares WHERE hub = ? AND id = ? AND author = ? AND expires > ?')
      .run(this.hubId, p.shareId, viewer.subject, this.now())
    if (!result.changes) throw new HubRpcError(ErrorCode.NotFound, '没有可撤销的分享')
    return { ok: true }
  }

  private get file() { return path.join(this.dir, 'conversation-shares.sqlite') }

  private open(): DatabaseSync {
    if (this.db) return this.db
    fs.mkdirSync(this.dir, { recursive: true, mode: 0o700 })
    fs.closeSync(fs.openSync(this.file, 'a', 0o600))
    const db = new DatabaseSync(this.file)
    try {
      db.exec(`PRAGMA secure_delete=ON;
        CREATE TABLE IF NOT EXISTS shares (id TEXT PRIMARY KEY, hub TEXT NOT NULL, author TEXT NOT NULL,
          expires INTEGER NOT NULL, messages TEXT NOT NULL);`)
    } catch (err) {
      db.close()
      throw err
    }
    this.db = db
    return db
  }

  private removeExpired(db: DatabaseSync) {
    db.prepare('DELETE FROM shares WHERE expires <= ?').run(this.now())
  }

  // Authorization checks expiry on every read. Also erase stale data on idle hosts and after restart.
  startCleanup() {
    if (this.cleanup) return
    const purge = () => {
      try {
        if (this.db || fs.existsSync(this.file)) this.removeExpired(this.open())
      } catch {
        console.warn('[shares] unable to purge expired snapshots; will retry')
      }
    }
    purge()
    this.cleanup = setInterval(purge, 60 * 60 * 1000).unref()
  }

  close() {
    clearInterval(this.cleanup)
    this.cleanup = undefined
    this.db?.close()
    this.db = undefined
  }
}
