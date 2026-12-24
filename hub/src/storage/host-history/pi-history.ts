import fs from 'node:fs'
import path from 'node:path'
import type { AgentEvent, AgentEventBody, ReasoningEffort, SessionMeta } from '@lework/protocol'
import {
  classifyRawToolCall,
  collectRecentFiles,
  isEphemeralTempWorkspacePath,
  type HostTranscriptEntry,
  type ParsedHostTranscript,
} from './common.ts'
import { parseHostEffort } from './engine-settings.ts'

interface PiScanCacheEntry {
  mtimeMs: number
  size: number
  entry: HostTranscriptEntry | null
}

const piScanCache = new Map<string, PiScanCacheEntry>()
const MAX_PI_SCAN_CACHE = 256

interface RawPiLine {
  type?: string
  id?: string
  parentId?: string | null
  timestamp?: string | number
  cwd?: string
  name?: string
  provider?: string
  modelId?: string
  thinkingLevel?: string
  summary?: string
  message?: {
    role?: string
    content?: unknown
    toolCallId?: string
    toolName?: string
    isError?: boolean
    usage?: {
      input?: number
      output?: number
      cacheRead?: number
      cacheWrite?: number
      cost?: { total?: number }
    }
    stopReason?: string
  }
}

function parseTimestamp(raw: unknown, fallback: number): number {
  if (typeof raw === 'number' && Number.isFinite(raw) && raw > 0) return Math.floor(raw)
  if (typeof raw === 'string' && raw.trim()) {
    const parsed = Date.parse(raw)
    if (Number.isFinite(parsed) && parsed > 0) return Math.floor(parsed)
  }
  return fallback
}

function extractTextFromContent(content: unknown): string {
  if (typeof content === 'string') return content.trim()
  if (!Array.isArray(content)) return ''
  const parts: string[] = []
  for (const block of content) {
    if (block && typeof block === 'object' && !Array.isArray(block)) {
      const b = block as Record<string, unknown>
      if (b.type === 'text' && typeof b.text === 'string' && b.text.trim()) {
        parts.push(b.text.trim())
      }
    }
  }
  return parts.join('\n').trim()
}

function parsePiLines(filePath: string): RawPiLine[] {
  let raw: string
  try {
    raw = fs.readFileSync(filePath, 'utf8')
  } catch {
    return []
  }
  const lines: RawPiLine[] = []
  for (const line of raw.split('\n')) {
    const trimmed = line.trim()
    if (!trimmed) continue
    try {
      const parsed = JSON.parse(trimmed) as unknown
      if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
        lines.push(parsed as RawPiLine)
      }
    } catch {
      // ignore truncated line
    }
  }
  return lines
}

/**
 * Reconstructs the active branch of a Pi tree-structured JSONL transcript by walking
 * `parentId` pointers back from the latest entry (falling back to linear order when
 * no `id`/`parentId` graph is present).
 */
function resolveActiveBranch(entries: RawPiLine[]): RawPiLine[] {
  const byId = new Map<string, RawPiLine>()
  let lastIdEntry: RawPiLine | null = null
  for (const item of entries) {
    if (item.type === 'session') continue
    if (typeof item.id === 'string' && item.id) {
      byId.set(item.id, item)
      lastIdEntry = item
    }
  }
  if (!lastIdEntry || byId.size === 0) {
    return entries.filter(e => e.type !== 'session')
  }
  const branch: RawPiLine[] = []
  const visited = new Set<string>()
  let cur: RawPiLine | undefined = lastIdEntry
  while (cur) {
    if (cur.id) {
      if (visited.has(cur.id)) break
      visited.add(cur.id)
    }
    branch.push(cur)
    cur = cur.parentId ? byId.get(cur.parentId) : undefined
  }
  branch.reverse()
  return branch
}

export function scanPiSessions(
  homeDir: string,
  out: Map<string, HostTranscriptEntry>,
  ephemeralTempRoots?: string[],
): void {
  const agentDir = process.env.PI_CODING_AGENT_DIR?.trim() || path.join(homeDir, '.pi', 'agent')
  const root = path.join(agentDir, 'sessions')
  const files = collectRecentFiles(root, p => p.endsWith('.jsonl'), 80)
  const seenPaths = new Set<string>()
  let visible = 0

  for (const f of files) {
    seenPaths.add(f.path)
    let size = 0
    try {
      size = fs.statSync(f.path).size
    } catch {
      continue
    }
    const cached = piScanCache.get(f.path)
    if (cached && cached.mtimeMs === f.mtimeMs && cached.size === size) {
      if (cached.entry) {
        out.set(cached.entry.meta.id, cached.entry)
        if (++visible >= 20) break
      }
      continue
    }

    const lines = parsePiLines(f.path)
    if (lines.length === 0) {
      piScanCache.set(f.path, { mtimeMs: f.mtimeMs, size, entry: null })
      continue
    }

    const header = lines.find(l => l.type === 'session')
    const nativeId =
      (typeof header?.id === 'string' && header.id.trim()) ||
      path.basename(f.path, '.jsonl')
    const cwd = (typeof header?.cwd === 'string' && header.cwd.trim()) || ''
    if (!cwd || isEphemeralTempWorkspacePath(cwd, homeDir, ephemeralTempRoots)) {
      piScanCache.set(f.path, { mtimeMs: f.mtimeMs, size, entry: null })
      continue
    }

    const branch = resolveActiveBranch(lines)
    let title = ''
    let customTitle: string | undefined
    let model: string | undefined
    let reasoningEffort: ReasoningEffort | undefined
    let createdAt = parseTimestamp(header?.timestamp, Math.floor(f.birthtimeMs || f.mtimeMs))
    let updatedAt = Math.floor(f.mtimeMs)
    let messageCount = 0

    for (const item of branch) {
      const ts = parseTimestamp(item.timestamp, updatedAt)
      if (ts < createdAt) createdAt = ts
      if (ts > updatedAt) updatedAt = ts

      if (item.type === 'session_info' && typeof item.name === 'string' && item.name.trim()) {
        customTitle = item.name.trim().slice(0, 120)
      } else if (item.type === 'model_change' && typeof item.modelId === 'string' && item.modelId.trim()) {
        model = item.modelId.trim()
      } else if (item.type === 'thinking_level_change') {
        const eff = parseHostEffort(item.thinkingLevel)
        if (eff) reasoningEffort = eff
      } else if (item.type === 'message' && item.message) {
        const role = item.message.role
        if (role === 'user') {
          messageCount++
          if (!title) {
            const text = extractTextFromContent(item.message.content)
            if (text) title = text.replace(/\s+/g, ' ').slice(0, 80)
          }
        } else if (role === 'assistant') {
          messageCount++
        }
      }
    }

    if (messageCount === 0 && !customTitle) {
      piScanCache.set(f.path, { mtimeMs: f.mtimeMs, size, entry: null })
      continue
    }

    const sessionId = `host:pi:${nativeId}`
    const meta: SessionMeta = {
      id: sessionId,
      engineId: 'pi',
      cwd,
      title: customTitle || title || `Pi · ${path.basename(cwd)}`,
      ...(customTitle ? { customTitle } : {}),
      state: 'idle',
      createdAt,
      updatedAt,
      lastSeq: Math.max(0, messageCount - 1),
      source: 'host',
      ...(model ? { model } : {}),
      ...(reasoningEffort ? { reasoningEffort } : {}),
      mode: 'auto',
    }
    const entry: HostTranscriptEntry = {
      meta,
      filePath: f.path,
      nativeId,
    }
    piScanCache.set(f.path, { mtimeMs: f.mtimeMs, size, entry })
    out.set(sessionId, entry)
    if (++visible >= 20) break
  }

  if (piScanCache.size > MAX_PI_SCAN_CACHE) {
    for (const key of piScanCache.keys()) {
      if (!seenPaths.has(key)) piScanCache.delete(key)
    }
  }
}

export function parsePiTranscript(sessionId: string, filePath: string): ParsedHostTranscript {
  const lines = parsePiLines(filePath)
  const header = lines.find(l => l.type === 'session')
  const cwd = typeof header?.cwd === 'string' && header.cwd.trim() ? header.cwd.trim() : ''
  const workspaces = cwd ? [cwd] : []
  const branch = resolveActiveBranch(lines)

  const events: AgentEvent[] = []
  let seq = 0
  let model: string | undefined
  let reasoningEffort: ReasoningEffort | undefined

  const push = (ev: AgentEventBody, ts: number) => {
    events.push({ ...ev, seq: seq++, sessionId, ts } as AgentEvent)
  }

  for (const item of branch) {
    const ts = parseTimestamp(item.timestamp, Date.now())
    if (item.type === 'model_change' && typeof item.modelId === 'string' && item.modelId.trim()) {
      model = item.modelId.trim()
      continue
    }
    if (item.type === 'thinking_level_change') {
      const eff = parseHostEffort(item.thinkingLevel)
      if (eff) reasoningEffort = eff
      continue
    }
    if (item.type === 'compaction') {
      const callId = item.id ? `pi_compact_${item.id}` : `pi_compact_${seq}`
      push(
        {
          type: 'tool.call',
          toolCallId: callId,
          title: '压缩上下文',
          kind: 'think',
          status: 'completed',
          ...(typeof item.summary === 'string' && item.summary.trim()
            ? { output: item.summary.trim().slice(0, 1200) }
            : {}),
        },
        ts,
      )
      continue
    }

    if (item.type !== 'message' || !item.message) continue
    const msg = item.message
    const role = msg.role

    if (role === 'user') {
      const text = extractTextFromContent(msg.content)
      if (text) {
        push(
          {
            type: 'message.user',
            messageId: item.id ?? `u_${seq}`,
            text,
          },
          ts,
        )
      }
      continue
    }

    if (role === 'assistant') {
      const msgId = item.id ?? `a_${seq}`
      const blocks = Array.isArray(msg.content) ? msg.content : []
      if (typeof msg.content === 'string' && msg.content.trim()) {
        push(
          {
            type: 'message.assistant.delta',
            messageId: msgId,
            text: msg.content,
          },
          ts,
        )
      } else {
        for (const rawBlock of blocks) {
          if (!rawBlock || typeof rawBlock !== 'object' || Array.isArray(rawBlock)) continue
          const b = rawBlock as Record<string, unknown>
          if (b.type === 'thinking' && typeof b.thinking === 'string' && b.thinking.trim()) {
            push(
              {
                type: 'reasoning.delta',
                messageId: msgId,
                text: b.thinking,
              },
              ts,
            )
          } else if (b.type === 'text' && typeof b.text === 'string' && b.text) {
            push(
              {
                type: 'message.assistant.delta',
                messageId: msgId,
                text: b.text,
              },
              ts,
            )
          } else if (b.type === 'toolCall' && typeof b.name === 'string') {
            const toolCallId = typeof b.id === 'string' && b.id ? b.id : `tc_${seq}`
            const args = b.arguments
            const input =
              args !== undefined
                ? typeof args === 'string'
                  ? args.slice(0, 4000)
                  : JSON.stringify(args).slice(0, 4000)
                : undefined
            const classified = classifyRawToolCall(b.name, input)
            const argObj =
              args && typeof args === 'object' && !Array.isArray(args)
                ? (args as Record<string, unknown>)
                : null
            const locPath =
              typeof argObj?.path === 'string' && argObj.path.trim()
                ? argObj.path.trim()
                : undefined
            push(
              {
                type: 'tool.call',
                toolCallId,
                title: classified.title,
                kind: classified.kind,
                status: 'in_progress',
                ...(input ? { input } : {}),
                ...(locPath ? { locations: [locPath] } : {}),
              },
              ts,
            )
          }
        }
      }

      if (msg.usage && (typeof msg.usage.input === 'number' || typeof msg.usage.output === 'number')) {
        push(
          {
            type: 'usage',
            ...(typeof msg.usage.input === 'number' ? { inputTokens: Math.floor(msg.usage.input) } : {}),
            ...(typeof msg.usage.output === 'number' ? { outputTokens: Math.floor(msg.usage.output) } : {}),
            ...(typeof msg.usage.cacheRead === 'number' ? { cacheReadTokens: Math.floor(msg.usage.cacheRead) } : {}),
            ...(typeof msg.usage.cacheWrite === 'number' ? { cacheWriteTokens: Math.floor(msg.usage.cacheWrite) } : {}),
            ...(typeof msg.usage.cost?.total === 'number' ? { costUsd: msg.usage.cost.total } : {}),
          },
          ts,
        )
      }
      continue
    }

    if (role === 'toolResult') {
      const toolCallId = typeof msg.toolCallId === 'string' && msg.toolCallId ? msg.toolCallId : undefined
      if (toolCallId) {
        const output = extractTextFromContent(msg.content)
        push(
          {
            type: 'tool.update',
            toolCallId,
            status: msg.isError ? 'failed' : 'completed',
            ...(output ? { output: output.slice(0, 8000) } : {}),
          },
          ts,
        )
      }
    }
  }

  return {
    events,
    workspaces,
    isRunning: false,
    ...(model ? { model } : {}),
    ...(reasoningEffort ? { reasoningEffort } : {}),
  }
}
