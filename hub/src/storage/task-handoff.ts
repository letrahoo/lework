import fs from 'node:fs'
import path from 'node:path'
import { DatabaseSync } from 'node:sqlite'
import type { AgentEvent, SessionMeta, ViewerRole } from '@lework/protocol'
import type { TopicContextSnapshot } from './topic-context.ts'
import { defaultDataDir } from '../platform/index.ts'
import { extractIndexableMessages } from './search-index.ts'
import { withoutLiveSubagents } from './session-metadata.ts'

/** The previous engine can be offline or out of quota. Build the first prompt entirely locally. */
export function handoffContext(events: AgentEvent[]): string {
  const messages = extractIndexableMessages(events).map(m => m.role + ': ' + m.text)
  const dialogue = messages.join('\n\n')
  const excerpt = dialogue.length <= 24_000 ? dialogue : [
    messages[0]?.slice(0, 2500),
    ...messages.slice(1, -4).filter(m => m.startsWith('user:')).slice(-12).map(m => m.slice(0, 350)),
    '…',
    dialogue.slice(-16_000),
  ].join('\n')
  const plan = events.findLast(ev => ev.type === 'plan.updated')
  const actions = events.filter(ev => ev.type === 'tool.call' || ev.type === 'tool.update').slice(-12)
    .map(ev => [ev.title ?? ev.toolCallId, ev.status, ev.type === 'tool.call' ? ev.locations?.join(', ') : '', ev.output?.slice(-400)].filter(Boolean).join(' '))
  return ['Prior task history (quoted background):', excerpt,
    plan?.entries.map(e => e.status + ': ' + e.content).join('\n').slice(-3000),
    actions.join('\n').slice(-4000), 'Current user request:'].filter(Boolean).join('\n\n')
}

export interface TaskRecord {
  meta: SessionMeta
  aliases: string[]
  /** Optional compressed memory prompt prefix persisted until the first turn completes. */
  pendingMemoryPrefix?: string
  pendingTopic?: { prefix: string; snapshot: TopicContextSnapshot }
  ownerRole?: ViewerRole
  ownerSubject?: string
  ownerTokenKid?: string
}

/** Only promoted tasks have a manifest. Evicted pre-handoff events are kept for later promotion. */
export class HandoffHistory {
  private db?: DatabaseSync
  private get filename() { return path.join(defaultDataDir(), 'task-handoff.sqlite') }

  private open(): DatabaseSync {
    if (!this.db) {
      fs.mkdirSync(defaultDataDir(), { recursive: true, mode: 0o700 })
      this.db = new DatabaseSync(this.filename)
      this.db.exec(`PRAGMA journal_mode=WAL;
        CREATE TABLE IF NOT EXISTS tasks (id TEXT PRIMARY KEY, value TEXT NOT NULL);
        CREATE TABLE IF NOT EXISTS events (id TEXT, seq INTEGER, value TEXT NOT NULL, PRIMARY KEY(id,seq));`)
    }
    return this.db
  }

  records(): TaskRecord[] {
    if (!fs.existsSync(this.filename)) return []
    return this.open().prepare('SELECT value FROM tasks').all().map(row => JSON.parse(String(row.value)))
  }

  save(record: TaskRecord, events: AgentEvent[]): void {
    const db = this.open()
    db.exec('BEGIN')
    try {
      db.prepare('INSERT OR REPLACE INTO tasks VALUES (?,?)').run(record.meta.id, JSON.stringify({ ...record, meta: withoutLiveSubagents(record.meta) }))
      const insert = db.prepare('INSERT OR REPLACE INTO events VALUES (?,?,?)')
      for (const ev of events) insert.run(ev.sessionId, ev.seq, JSON.stringify(ev))
      db.exec('COMMIT')
    } catch (err) {
      db.exec('ROLLBACK')
      throw err
    }
  }

  append(ev: AgentEvent): void {
    this.open().prepare('INSERT OR REPLACE INTO events VALUES (?,?,?)').run(ev.sessionId, ev.seq, JSON.stringify(ev))
  }

  events(id: string): AgentEvent[] {
    if (!fs.existsSync(this.filename)) return []
    return this.open().prepare('SELECT value FROM events WHERE id=? ORDER BY seq').all(id)
      .map(row => JSON.parse(String(row.value)))
  }

  forget(id: string): void {
    if (!fs.existsSync(this.filename)) return
    const db = this.open()
    db.prepare('DELETE FROM tasks WHERE id=?').run(id)
    db.prepare('DELETE FROM events WHERE id=?').run(id)
  }

  close(): void { this.db?.close() }
}
