import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { expect, it } from 'vitest'
import { ErrorCode, Methods, type AgentEvent, type SessionMeta } from '@lework/protocol'
import { sliceSessionWindow } from '../src/session-manager.ts'
import { ConversationShares } from '../src/storage/conversation-shares.ts'

it('freezes the exact preview, omits private events and metadata, persists across restarts and expires', () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'lework-share-'))
  const source = { hubId: 'hub-a', sessionId: 'private' }
  const author = { subject: 'person-a', role: 'member' } as const
  const reader = { subject: 'person-b', role: 'viewer' } as const
  const meta: SessionMeta = {
    id: source.sessionId, title: 'secret', cwd: '/secret', engineId: 'assistant', state: 'idle',
    createdAt: 1, updatedAt: 2, lastSeq: 7,
  }
  const base = { sessionId: source.sessionId, ts: 1, messageId: 'a' }
  const events: AgentEvent[] = [
    { ...base, seq: 0, type: 'message.user', text: 'question', imagePreviews: ['secret'], files: [{ fileName: 'secret' }] },
    { ...base, seq: 1, type: 'reasoning.delta', text: 'secret' },
    { ...base, seq: 2, type: 'tool.call', title: 'secret', toolCallId: 'tool', kind: 'other', status: 'completed' },
    { ...base, seq: 3, type: 'message.assistant.delta', text: 'secret', phase: 'commentary' },
    { ...base, seq: 4, type: 'message.assistant.delta', text: 'hello' },
    { ...base, seq: 5, type: 'message.assistant.delta', text: ' world' },
    { ...base, seq: 6, type: 'message.user', sessionId: 'elsewhere', text: 'secret' },
  ]
  let now = Date.now()
  const open = () => new ConversationShares(source.hubId, {
    assertViewerCanAccessSession() {},
    subscribeSnapshot: (_, after, opts) => sliceSessionWindow(meta, events, after, 0, opts),
  }, dir, () => now)
  let shares = open()
  try {
    const preview = shares.preview(source, author)
    expect(preview.messages).toEqual([{ role: 'user', text: 'question' }, { role: 'assistant', text: 'hello world' }])
    const p = { ...source, throughSeq: preview.throughSeq, revision: preview.revision, indexes: [1] }
    expect(Methods['share.create'].params.safeParse({ ...p, messages: preview.messages }).success).toBe(false)
    expect(() => shares.create({ ...p, indexes: [99] }, author)).toThrow()
    expect(() => shares.create({ ...p, indexes: [0, 0] }, author)).toThrow()
    events.push({ ...base, seq: 7, type: 'message.assistant.delta', text: 'later' })
    const { shareId, expiresAt } = shares.create(p, author)
    const ref = { hubId: source.hubId, shareId }
    expect(Methods['share.read'].params.safeParse({ ...ref, shareId: '../secret' }).success).toBe(false)
    events[0] = { ...base, seq: 0, type: 'message.user', text: 'rewritten' }
    expect(() => shares.create(p, author)).toThrow(expect.objectContaining({ code: ErrorCode.Conflict }))
    shares.close()
    shares = open()
    expect(shares.read(ref, reader)).toEqual({ messages: [preview.messages[1]], expiresAt, canRevoke: false })
    now = expiresAt
    expect(() => shares.read(ref, author)).toThrow(expect.objectContaining({ code: ErrorCode.NotFound }))
    shares.close()
    shares = open()
    shares.startCleanup()
    now-- // Even moving the clock backwards cannot restore data erased on restart.
    expect(() => shares.read(ref, author)).toThrow(expect.objectContaining({ code: ErrorCode.NotFound }))
  } finally {
    shares.close()
    fs.rmSync(dir, { recursive: true, force: true })
  }
})
