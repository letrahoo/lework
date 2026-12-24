import fs from 'node:fs'
import path from 'node:path'
import type { AgentEvent } from '@lework/protocol'
import { codexMessagePhase, codexQuestions, questionText } from '../../engines/codex-messages.ts'
import {
  downscaleInlineImageBase64,
  MAX_STAGED_PREVIEW_B64_CHARS,
  parseStagedImagePromptHeader,
} from '../attachment-store.ts'
import {
  classifyRawToolCall,
  collectRecentFiles,
  isEphemeralOnlyWorkspaceList,
  mergeUniqueWorkspaces,
  readFirstAndLastLines,
  readFullSessionLines,
  resolveStableFileCreatedAt,
  type HostTranscriptEntry,
  type ParsedHostTranscript,
} from './common.ts'
import { parseHostEffort, readCodexLocalSettings } from './engine-settings.ts'
import {
  PlanTurnHygieneTracker,
  isPlanStepToolName,
  parsePlanEntriesFromRaw,
} from './plan-steps.ts'

type CodexTurnSettings = Pick<ParsedHostTranscript, 'model' | 'reasoningEffort'>

function readTurnSettings(payload: { model?: unknown; effort?: unknown }): CodexTurnSettings {
  return {
    model: typeof payload.model === 'string' ? payload.model.trim() || undefined : undefined,
    reasoningEffort: parseHostEffort(payload.effort),
  }
}

// Guardian uses normal user/assistant messages in a private approval thread.
// Only its session metadata distinguishes it from a conversation about Guardian.
export function shouldSkipCodexRollout(filePath: string, firstLine?: string): boolean {
  try {
    const line = firstLine ?? readFirstAndLastLines(filePath, 1, 0).first[0]
    if (!line) return true
    if (!line.includes('"session_meta"')) return false
    let header
    try {
      header = JSON.parse(line)
    } catch {
      // Long base instructions can push session_meta past the 48 KiB sample.
      const extended = readFirstAndLastLines(filePath, 1, 0, 1024 * 1024).first[0]
      if (!extended || extended === line) return true
      header = JSON.parse(extended)
    }
    return header?.type === 'session_meta' && (
      header.payload?.thread_source === 'guardian_review' ||
      header.payload?.source?.subagent?.other === 'guardian'
    )
  } catch {
    // A rollout can disappear or still be writing its header. Retry on the next scan.
    return true
  }
}

export function scanCodexSessions(
  homeDir: string,
  out: Map<string, HostTranscriptEntry>,
  ephemeralTempRoots?: string[],
): void {
  const codexDir = path.join(homeDir, '.codex')
  const indexFile = path.join(codexDir, 'session_index.jsonl')
  const sessionsDir = path.join(codexDir, 'sessions')
  if (!fs.existsSync(sessionsDir)) return

  const titlesById = new Map<string, string>()
  if (fs.existsSync(indexFile)) {
    try {
      const lines = fs.readFileSync(indexFile, 'utf8').trim().split('\n').slice(-80)
      for (const line of lines) {
        try {
          const obj = JSON.parse(line) as { id?: string; thread_name?: string }
          if (obj.id && obj.thread_name) titlesById.set(obj.id, obj.thread_name)
        } catch {
          // ignore
        }
      }
    } catch {
      // ignore
    }
  }

  const isNonEmptyJsonl = (filePath: string): boolean => {
    if (!filePath.endsWith('.jsonl')) return false
    try {
      return fs.statSync(filePath).size > 0
    } catch {
      return false
    }
  }

  const rolloutFiles = collectRecentFiles(sessionsDir, isNonEmptyJsonl)
  const codexDefaults = readCodexLocalSettings(homeDir)
  let visible = 0
  for (const f of rolloutFiles) {
    try {
      const idMatch = path.basename(f.path).match(/([0-9a-f]{8}-[0-9a-f-]{27})\.jsonl$/i)
      const nativeId = idMatch?.[1] ?? path.basename(f.path, '.jsonl')
      const sessionId = `host:codex:${nativeId}`
      const headAndTail = readFirstAndLastLines(f.path, 10, 10)
      if (shouldSkipCodexRollout(f.path, headAndTail.first[0])) continue
      const wsCandidates: string[] = []
      let firstCreatedAt: number | undefined
      let validJsonLines = 0
      let turn: CodexTurnSettings = {}
      const sampleLines = [...headAndTail.first, ...headAndTail.last]
      if (sampleLines.length === 0) continue
      for (let i = 0; i < sampleLines.length; i++) {
        const l = sampleLines[i]!
        try {
          const o = JSON.parse(l) as {
            type?: string
            timestamp?: string
            payload?: { cwd?: string; writable_roots?: string[]; model?: unknown; effort?: unknown }
          }
          validJsonLines++
          if (o.type === 'turn_context' && o.payload) turn = readTurnSettings(o.payload)
          if (i < headAndTail.first.length && firstCreatedAt === undefined && typeof o.timestamp === 'string') {
            const parsedTs = Date.parse(o.timestamp)
            if (Number.isFinite(parsedTs) && parsedTs > 0) {
              firstCreatedAt = Math.floor(parsedTs)
            }
          }
          if (typeof o.payload?.cwd === 'string') {
            wsCandidates.push(o.payload.cwd)
          }
          if (Array.isArray(o.payload?.writable_roots)) {
            wsCandidates.push(...o.payload.writable_roots.filter((r): r is string => typeof r === 'string'))
          }
        } catch {
          // ignore
        }
      }
      if (validJsonLines === 0) continue
      if (isEphemeralOnlyWorkspaceList(wsCandidates, homeDir, ephemeralTempRoots)) continue
      const workspaces = mergeUniqueWorkspaces(wsCandidates, homeDir, ephemeralTempRoots)
      const cwd = workspaces[0] ?? homeDir
      let startedCount = 0
      let completedCount = 0
      for (const l of headAndTail.last) {
        if (l.includes('"task_started"')) startedCount++
        if (l.includes('"task_complete"') || l.includes('"turn_aborted"')) completedCount++
      }
      const recentlyModified = Date.now() - f.mtimeMs < 90_000
      const isRunning = recentlyModified && startedCount > completedCount

      const title = titlesById.get(nativeId) ?? `Codex · ${path.basename(cwd)}`
      out.set(sessionId, {
        nativeId,
        filePath: f.path,
        meta: {
          id: sessionId,
          engineId: 'codex',
          cwd,
          workspaces: workspaces.length > 0 ? workspaces : [cwd],
          title,
          state: isRunning ? 'running' : 'idle',
          createdAt: resolveStableFileCreatedAt(f.birthtimeMs, f.mtimeMs, firstCreatedAt),
          updatedAt: Math.floor(f.mtimeMs),
          lastSeq: 0,
          model: turn.model ?? codexDefaults.model,
          reasoningEffort: turn.reasoningEffort ?? codexDefaults.effort,
          mode: codexDefaults.defaultMode,
          source: 'host',
        },
      })
      if (++visible === 20) break
    } catch {
      // ignore
    }
  }
}

interface CodexContentPart {
  type?: string
  text?: string
  image_url?: string | { url?: string }
  url?: string
  data?: string
  mime_type?: string
  mimeType?: string
  source?: { type?: string; data?: string; media_type?: string }
}

function extractCodexInlineImages(content: CodexContentPart[] | undefined): {
  count: number
  previews: string[]
} {
  if (!Array.isArray(content)) return { count: 0, previews: [] }
  let count = 0
  const previews: string[] = []
  const seen = new Set<string>()
  const pushPreview = (rawB64: string, mimeType?: string): void => {
    if (previews.length >= 4) return
    const trimmed = rawB64.trim()
    if (!trimmed) return
    const resolved =
      trimmed.length <= MAX_STAGED_PREVIEW_B64_CHARS
        ? trimmed
        : downscaleInlineImageBase64(trimmed, mimeType)
    if (resolved && !seen.has(resolved)) {
      seen.add(resolved)
      previews.push(resolved)
    }
  }

  for (const item of content) {
    if (!item || typeof item !== 'object') continue
    if (item.type !== 'input_image' && item.type !== 'image') continue
    count++
    if (previews.length >= 4) continue

    const rawUrl =
      typeof item.image_url === 'string'
        ? item.image_url
        : typeof item.image_url?.url === 'string'
          ? item.image_url.url
          : typeof item.url === 'string'
            ? item.url
            : undefined
    if (rawUrl) {
      const dataMatch = rawUrl.trim().match(/^data:(image\/[^;]+);base64,([\s\S]+)$/i)
      if (dataMatch) {
        pushPreview(dataMatch[2]!, dataMatch[1])
        continue
      }
    }

    const rawData =
      typeof item.data === 'string'
        ? item.data
        : typeof item.source?.data === 'string'
          ? item.source.data
          : undefined
    if (rawData) {
      const dataMatch = rawData.trim().match(/^data:(image\/[^;]+);base64,([\s\S]+)$/i)
      const mime = item.source?.media_type ?? item.mime_type ?? item.mimeType ?? dataMatch?.[1]
      pushPreview(dataMatch ? dataMatch[2]! : rawData, mime)
    }
  }
  return { count, previews }
}

export function parseCodexTranscript(
  sessionId: string,
  filePath: string,
): ParsedHostTranscript {
  if (shouldSkipCodexRollout(filePath)) return { events: [], workspaces: [], isRunning: false }
  const events: AgentEvent[] = []
  const workspaces: string[] = []
  const openTools = new Set<string>()
  const assistantIds = new Set<string>()
  const questionIds = new Set<string>()
  const ignoredStepTools = new Set<string>()
  const planHygiene = new PlanTurnHygieneTracker()
  let activeTurn = false
  let hasTurnActivitySinceCancel = false
  let turnStartedAt: number | undefined
  let turn: CodexTurnSettings = {}
  const lines = readFullSessionLines(filePath)
  let seq = 0
  const emitPlanCleared = (ts: number) => {
    events.push({
      seq: seq++,
      sessionId,
      ts,
      type: 'plan.updated',
      entries: [],
    })
  }
  for (const line of lines) {
    try {
      const o = JSON.parse(line) as {
        timestamp?: string
        type?: string
        payload?: {
          type?: string
          model?: unknown
          effort?: unknown
          id?: string
          call_id?: string
          cwd?: string
          writable_roots?: string[]
          role?: string
          phase?: string
          name?: string
          arguments?: string
          input?: string
          output?: string
          reason?: string
          content?: CodexContentPart[]
          item?: {
            type?: string
            id?: string
            delivery?: string
            phase?: string
            questions?: unknown
            content?: CodexContentPart[]
          }
        }
      }
      const ts = o.timestamp ? Date.parse(o.timestamp) || Date.now() : Date.now()
      if (o.type === 'turn_context' && o.payload) turn = readTurnSettings(o.payload)
      if (typeof o.payload?.cwd === 'string') {
        workspaces.push(o.payload.cwd)
      }
      if (Array.isArray(o.payload?.writable_roots)) {
        workspaces.push(...o.payload.writable_roots.filter((r): r is string => typeof r === 'string'))
      }
      if (o.type === 'event_msg' && o.payload?.type === 'task_started') {
        activeTurn = true
        hasTurnActivitySinceCancel = true
        turnStartedAt = ts
      } else if (
        o.type === 'event_msg' &&
        (o.payload?.type === 'task_complete' || o.payload?.type === 'turn_aborted')
      ) {
        if (o.payload.type === 'turn_aborted') {
          for (const callId of openTools) {
            events.push({
              seq: seq++,
              sessionId,
              ts,
              type: 'tool.update',
              toolCallId: callId,
              status: 'failed',
              output: '已停止',
            })
          }
          const abortReason = typeof o.payload.reason === 'string' ? o.payload.reason.toLowerCase() : ''
          if (abortReason !== 'error' && hasTurnActivitySinceCancel) {
            events.push({
              seq: seq++,
              sessionId,
              ts,
              type: 'turn.done',
              turnId: o.payload.id ?? `cancel_${seq}`,
              stopReason: 'cancelled',
            })
            hasTurnActivitySinceCancel = false
          }
        }
        openTools.clear()
        activeTurn = false
        turnStartedAt = undefined
        if (planHygiene.onTurnEnded()) emitPlanCleared(ts)
      }

      // Rollouts mirror the same async prompt as a tool call, a completed
      // AgentMessage and a tool receipt. Keep one message even across partial reads.
      const item = o.payload?.item
      const completed = o.type === 'event_msg' && o.payload?.type === 'item_completed' &&
        item?.type === 'AgentMessage' && item.delivery === 'async'
      const call = o.type === 'response_item' && o.payload?.type === 'function_call' &&
        o.payload.name === 'request_user_input_async'
      if (completed || call) {
        const id = completed ? item.id : o.payload?.call_id
        let rawQuestions = item?.questions
        if (call) {
          try { rawQuestions = JSON.parse(o.payload?.arguments ?? '')?.questions } catch { /* malformed tool */ }
        }
        const questions = codexQuestions(rawQuestions)
        if (id && questions) {
          if (questionIds.has(id)) continue
          questionIds.add(id)
          assistantIds.add(id)
          hasTurnActivitySinceCancel = true
          events.push({
            seq: seq++, sessionId, ts, type: 'message.assistant.delta', messageId: id,
            text: item?.content?.map(c => c.text).join('\n') || questionText(questions),
            phase: codexMessagePhase(item?.phase) ?? 'final_answer', delivery: 'async', questions,
          })
          continue
        }
      }
      if (o.type === 'response_item' && o.payload?.type === 'message') {
        const role = o.payload.role
        const messageText = (o.payload.content ?? [])
          .map(c => (typeof c.text === 'string' ? c.text : ''))
          .join('\n')
        const text = messageText.trim()
        if (role === 'user') {
          const inlineImages = extractCodexInlineImages(o.payload.content)
          if (!text && inlineImages.count === 0) continue
          if (
            text.startsWith('# AGENTS.md') ||
            text.startsWith('<environment_context>') ||
            text.startsWith('<INSTRUCTIONS>') ||
            text.startsWith('<skill>')
          ) {
            continue
          }
          const stagedParsed = parseStagedImagePromptHeader(text, true)
          const mergedPreviews: string[] = []
          const seenPreviews = new Set<string>()
          for (const p of [...inlineImages.previews, ...(stagedParsed.imagePreviews ?? [])]) {
            if (!p || seenPreviews.has(p)) continue
            seenPreviews.add(p)
            mergedPreviews.push(p)
            if (mergedPreviews.length >= 4) break
          }
          const totalImgs = Math.min(
            4,
            inlineImages.count > 0 && stagedParsed.imageCount > 0
              ? Math.max(inlineImages.count, stagedParsed.imageCount, mergedPreviews.length)
              : Math.max(inlineImages.count, stagedParsed.imageCount),
          )
          const finalText =
            stagedParsed.cleanText || (totalImgs > 0 ? `（已发送 ${totalImgs} 张图片）` : '')
          if (!finalText && totalImgs === 0 && !stagedParsed.files?.length) continue
          if (planHygiene.onUserMessage()) emitPlanCleared(ts)
          activeTurn = true
          hasTurnActivitySinceCancel = true
          turnStartedAt = ts
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'message.user',
            messageId: o.payload.id ?? `u_${seq}`,
            text: finalText,
            ...(totalImgs > 0 ? { imageCount: totalImgs } : {}),
            ...(mergedPreviews.length > 0 ? { imagePreviews: mergedPreviews } : {}),
            ...(stagedParsed.files?.length ? { files: stagedParsed.files } : {}),
          })
        } else if (role === 'assistant') {
          if (!text) continue
          const phase = codexMessagePhase(o.payload.phase)
          // Each response_item is a full message. Some providers restart ID numbering on every response.
          const nativeId = o.payload.id
          let messageId = nativeId || `a_${seq}`
          while (assistantIds.has(messageId)) messageId = `a_${seq}_${messageId}`
          assistantIds.add(messageId)
          hasTurnActivitySinceCancel = true
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'message.assistant.delta',
            messageId,
            text: messageText,
            ...(phase && { phase }),
          })
        }
      } else if (
        o.type === 'response_item' &&
        (o.payload?.type === 'function_call' || o.payload?.type === 'custom_tool_call')
      ) {
        const callId = o.payload.call_id ?? `cx_tc_${seq}`
        const rawName = o.payload.name ?? 'tool'
        const rawArgs = o.payload.arguments ?? o.payload.input ?? ''
        if (isPlanStepToolName(rawName) === 'update_plan') {
          const entries = parsePlanEntriesFromRaw(rawArgs)
          ignoredStepTools.add(callId)
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'plan.updated',
            entries,
          })
          planHygiene.onPlanUpdated(entries)
          continue
        }
        const normalized = classifyRawToolCall(rawName, rawArgs)
        openTools.add(callId)
        events.push({
          seq: seq++,
          sessionId,
          ts,
          type: 'tool.call',
          toolCallId: callId,
          title: normalized.title,
          kind: normalized.kind,
          status: 'in_progress',
          input: normalized.input?.slice(0, 1600),
        })
      } else if (
        o.type === 'response_item' &&
        (o.payload?.type === 'function_call_output' || o.payload?.type === 'custom_tool_call_output')
      ) {
        const callId = o.payload.call_id
        if (callId && ignoredStepTools.has(callId)) {
          ignoredStepTools.delete(callId)
          continue
        }
        if (callId && openTools.has(callId)) {
          openTools.delete(callId)
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'tool.update',
            toolCallId: callId,
            status: 'completed',
            output: typeof o.payload.output === 'string' ? o.payload.output.slice(0, 1600) : undefined,
          })
        }
      }
    } catch {
      // ignore
    }
  }
  return { events, workspaces, isRunning: activeTurn || openTools.size > 0, turnStartedAt, ...turn }
}
