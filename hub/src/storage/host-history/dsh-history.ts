import fs from 'node:fs'
import path from 'node:path'
import zlib from 'node:zlib'
import type { AgentEvent, ReasoningEffort, SessionMode } from '@lework/protocol'
import {
  classifyRawToolCall,
  collectRecentFiles,
  extractProjectRootFromToolInput,
  isEphemeralOnlyWorkspaceList,
  mergeUniqueWorkspaces,
  type HostTranscriptEntry,
  type ParsedHostTranscript,
} from './common.ts'
import { normalizeHostMode, parseHostEffort } from './engine-settings.ts'
import { parsePlanEntriesFromRaw } from './plan-steps.ts'

interface CachedDshScanRecord {
  mtimeMs: number
  size: number
  entry: HostTranscriptEntry | null
}

const dshScanCache = new Map<string, CachedDshScanRecord>()

export function clearDshScanCacheForTests(): void {
  dshScanCache.clear()
}

export function readDshZstdLines(filePath: string): string[] {
  const compressed = fs.readFileSync(filePath)
  const raw = zlib.zstdDecompressSync(compressed).toString('utf8')
  return raw.split('\n').filter(Boolean)
}

function resolveDshModeFromSettings(preset?: string, approvalPolicy?: string): SessionMode {
  if (approvalPolicy === 'never') {
    return preset === 'read-only' ? 'plan' : 'bypassPermissions'
  }
  if (preset === 'read-only') return 'default'
  if (preset === 'workspace-write') return 'acceptEdits'
  return normalizeHostMode(preset, 'default')
}

export function scanDshSessions(
  homeDir: string,
  out: Map<string, HostTranscriptEntry>,
  ephemeralTempRoots?: string[],
): void {
  const sessionsDir = path.join(homeDir, '.dsh', 'sessions')
  if (!fs.existsSync(sessionsDir)) return

  const files = collectRecentFiles(
    sessionsDir,
    f => path.basename(f) === 'session.v4.jsonl.zstd',
    80,
  )
  const activePaths = new Set<string>()
  let visible = 0
  for (const f of files) {
    activePaths.add(f.path)
    try {
      const fileSize = fs.statSync(f.path).size
      const cached = dshScanCache.get(f.path)
      if (cached && cached.mtimeMs === f.mtimeMs && cached.size === fileSize) {
        if (cached.entry) {
          const clonedMeta = {
            ...cached.entry.meta,
            state:
              cached.entry.meta.state === 'running' && Date.now() - f.mtimeMs < 90_000
                ? ('running' as const)
                : ('idle' as const),
          }
          out.set(cached.entry.meta.id, { ...cached.entry, meta: clonedMeta })
          if (++visible >= 24) break
        }
        continue
      }

      const lines = readDshZstdLines(f.path)
      if (lines.length === 0) {
        dshScanCache.set(f.path, { mtimeMs: f.mtimeMs, size: fileSize, entry: null })
        continue
      }

      let nativeId = path.basename(path.dirname(f.path))
      let cwd = path.join(homeDir, 'work')
      let explicitCwd: string | undefined
      let createdAt = Math.floor(f.birthtimeMs || f.mtimeMs)
      let delegationDepth = 0
      let isSeeded = false
      let title = ''
      let firstUserPrompt = ''
      let model: string | undefined
      let reasoningEffort: ReasoningEffort | undefined
      let permissionPreset: string | undefined
      let approvalPolicy: string | undefined
      let turnOpen = false

      for (const l of lines) {
        try {
          const o = JSON.parse(l) as {
            type?: string
            id?: string
            cwd?: string
            createdAt?: number
            delegationDepth?: number
            isSeeded?: boolean
            data?: {
              title?: string
              model?: string
              reasoningEffort?: string
              preset?: string
              mode?: string
              policy?: string
              route?: { model?: string }
              source?: { kind?: string }
              content?: Array<{ type?: string; text?: string }>
            }
          }
          if (o.type === 'session') {
            if (typeof o.id === 'string') nativeId = o.id
            if (typeof o.cwd === 'string' && o.cwd.trim()) {
              cwd = o.cwd.trim()
              explicitCwd = cwd
            }
            if (typeof o.createdAt === 'number') createdAt = Math.floor(o.createdAt)
            if (typeof o.delegationDepth === 'number') delegationDepth = o.delegationDepth
            if (o.isSeeded === true) isSeeded = true
          } else if (o.type === 'session/title' && typeof o.data?.title === 'string' && o.data.title.trim()) {
            title = o.data.title.trim()
          } else if (!firstUserPrompt && o.type === 'user/message' && o.data?.source?.kind === 'user') {
            const txt = (o.data.content ?? [])
              .map(c => c.text ?? '')
              .join('\n')
              .replace(/\s+/g, ' ')
              .trim()
            if (txt && !txt.startsWith('<')) firstUserPrompt = txt.slice(0, 48)
          } else if (o.type === 'model/selection') {
            if (typeof o.data?.model === 'string' && o.data.model.trim()) {
              model = o.data.model.trim()
            }
            const parsedEff = parseHostEffort(o.data?.reasoningEffort)
            if (parsedEff) reasoningEffort = parsedEff
          } else if (o.type === 'permission/preset' && typeof o.data?.preset === 'string') {
            permissionPreset = o.data.preset
          } else if (o.type === 'sandbox/mode' && typeof o.data?.mode === 'string' && !permissionPreset) {
            permissionPreset = o.data.mode
          } else if (o.type === 'approval/policy' && typeof o.data?.policy === 'string') {
            approvalPolicy = o.data.policy
          } else if (o.type === 'request/header' && typeof o.data?.route?.model === 'string') {
            model = o.data.route.model
          } else if (o.type === 'turn/start') {
            turnOpen = true
          } else if (o.type === 'turn/end') {
            turnOpen = false
          }
        } catch {
          // ignore line
        }
      }

      if (delegationDepth > 0 || isSeeded) {
        dshScanCache.set(f.path, { mtimeMs: f.mtimeMs, size: fileSize, entry: null })
        continue
      }
      const resolvedTitle = title || firstUserPrompt
      if (!resolvedTitle) {
        dshScanCache.set(f.path, { mtimeMs: f.mtimeMs, size: fileSize, entry: null })
        continue
      }
      if (explicitCwd && isEphemeralOnlyWorkspaceList([explicitCwd], homeDir, ephemeralTempRoots)) {
        dshScanCache.set(f.path, { mtimeMs: f.mtimeMs, size: fileSize, entry: null })
        continue
      }

      const workspaces = mergeUniqueWorkspaces([cwd], homeDir, ephemeralTempRoots)
      const primaryCwd = workspaces[0] ?? cwd
      const isRunning = Date.now() - f.mtimeMs < 90_000 && turnOpen
      const sessionId = `host:dsh:${nativeId}`
      const mode = resolveDshModeFromSettings(permissionPreset, approvalPolicy)

      const entry: HostTranscriptEntry = {
        nativeId,
        filePath: f.path,
        nativeTitleKind: title ? 'ai' : 'prompt',
        meta: {
          id: sessionId,
          engineId: 'dsh',
          cwd: primaryCwd,
          workspaces: workspaces.length > 0 ? workspaces : [primaryCwd],
          title: resolvedTitle,
          state: isRunning ? 'running' : 'idle',
          createdAt,
          updatedAt: Math.floor(f.mtimeMs),
          lastSeq: 0,
          model,
          reasoningEffort: reasoningEffort ?? 'high',
          mode,
          source: 'host',
        },
      }
      dshScanCache.set(f.path, { mtimeMs: f.mtimeMs, size: fileSize, entry })
      out.set(sessionId, entry)
      if (++visible >= 24) break
    } catch {
      // ignore
    }
  }

  // Prune stale cache entries when DSH sessions are deleted
  if (dshScanCache.size > 64) {
    for (const key of dshScanCache.keys()) {
      if (!activePaths.has(key)) dshScanCache.delete(key)
    }
  }
}

export function parseDshTranscript(
  sessionId: string,
  filePath: string,
): ParsedHostTranscript {
  const events: AgentEvent[] = []
  const workspaces: string[] = []
  const openTools = new Set<string>()
  let turnOpen = false
  let hasTurnActivitySinceCancel = false
  let turnStartedAt: number | undefined
  let latestModel: string | undefined
  let latestEffort: ReasoningEffort | undefined
  const lines = readDshZstdLines(filePath)
  let seq = 0

  for (const line of lines) {
    try {
      const o = JSON.parse(line) as {
        type?: string
        seq?: number
        time?: number
        cwd?: string
        data?: {
          turn?: number
          callId?: string
          name?: string
          arguments?: string
          id?: string
          model?: string
          reasoningEffort?: string
          todos?: unknown
          route?: { model?: string }
          source?: { kind?: string }
          content?: Array<{ type?: string; text?: string }>
          usage?: {
            inputTokens?: number
            outputTokens?: number
          }
          message?: {
            role?: string
            toolCallId?: string
            isError?: boolean
            content?: Array<{ type?: string; text?: string }>
          }
          reason?: {
            kind?: string
            error?: { message?: string }
          }
        }
      }
      const ts = typeof o.time === 'number' ? o.time : Date.now()
      if (o.type === 'session' && typeof o.cwd === 'string' && o.cwd.trim()) {
        workspaces.push(o.cwd.trim())
      } else if (o.type === 'model/selection') {
        if (typeof o.data?.model === 'string' && o.data.model.trim()) {
          latestModel = o.data.model.trim()
        }
        const parsedEff = parseHostEffort(o.data?.reasoningEffort)
        if (parsedEff) latestEffort = parsedEff
      } else if (o.type === 'request/header' && typeof o.data?.route?.model === 'string') {
        latestModel = o.data.route.model
      } else if (o.type === 'todo/write' && o.data?.todos !== undefined) {
        const entries = parsePlanEntriesFromRaw(o.data.todos)
        if (entries.length > 0) {
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'plan.updated',
            entries,
          })
        }
      } else if (o.type === 'turn/start') {
        turnOpen = true
        hasTurnActivitySinceCancel = true
        turnStartedAt = ts
      } else if (o.type === 'turn/end') {
        turnOpen = false
        turnStartedAt = undefined
        const reasonKind = typeof o.data?.reason?.kind === 'string' ? o.data.reason.kind.toLowerCase() : ''
        if (reasonKind === 'error' && o.data?.reason?.error?.message) {
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'error',
            message: o.data.reason.error.message.slice(0, 500),
          })
        } else if (
          reasonKind === 'cancelled' ||
          reasonKind === 'canceled' ||
          reasonKind === 'aborted' ||
          reasonKind === 'interrupted'
        ) {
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
          openTools.clear()
          if (hasTurnActivitySinceCancel) {
            events.push({
              seq: seq++,
              sessionId,
              ts,
              type: 'turn.done',
              turnId: `cancel_${o.seq ?? seq}`,
              stopReason: 'cancelled',
            })
            hasTurnActivitySinceCancel = false
          }
        }
      } else if (o.type === 'user/message' && o.data?.source?.kind === 'user') {
        const txt = (o.data.content ?? [])
          .map(c => c.text ?? '')
          .join('\n')
          .trim()
        if (txt && !txt.startsWith('<')) {
          hasTurnActivitySinceCancel = true
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'message.user',
            messageId: o.data.id ?? `u_${o.seq ?? seq}`,
            text: txt,
          })
        }
      } else if (o.type === 'assistant/message' && Array.isArray(o.data?.message?.content)) {
        const msgId = `a_${o.seq ?? seq}`
        for (const part of o.data!.message!.content!) {
          if (part.type === 'reasoning' && typeof part.text === 'string' && part.text.trim()) {
            events.push({
              seq: seq++,
              sessionId,
              ts,
              type: 'reasoning.delta',
              messageId: `${msgId}_think`,
              text: part.text.trim().slice(0, 1800),
            })
          } else if (part.type === 'text' && typeof part.text === 'string' && part.text.trim()) {
            events.push({
              seq: seq++,
              sessionId,
              ts,
              type: 'message.assistant.delta',
              messageId: msgId,
              text: part.text.trim(),
            })
          }
        }
        const usage = o.data?.usage
        const inputTokens =
          typeof usage?.inputTokens === 'number' && Number.isFinite(usage.inputTokens) && usage.inputTokens > 0
            ? Math.floor(usage.inputTokens)
            : undefined
        const outputTokens =
          typeof usage?.outputTokens === 'number' && Number.isFinite(usage.outputTokens) && usage.outputTokens > 0
            ? Math.floor(usage.outputTokens)
            : undefined
        if (inputTokens !== undefined || outputTokens !== undefined) {
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'usage',
            ...(inputTokens !== undefined ? { inputTokens } : {}),
            ...(outputTokens !== undefined ? { outputTokens } : {}),
          })
        }
      } else if (o.type === 'tool/call' && typeof o.data?.name === 'string') {
        const callId = o.data.callId ?? `dsh_tc_${o.seq ?? seq}`
        const rawArgs = o.data.arguments
        if (rawArgs) {
          try {
            const parsedArgs = JSON.parse(rawArgs) as Record<string, unknown>
            extractProjectRootFromToolInput(parsedArgs, workspaces)
          } catch {
            // ignore
          }
        }
        const normalized = classifyRawToolCall(o.data.name, rawArgs)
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
      } else if (o.type === 'tool/result' && o.data?.message?.toolCallId) {
        const callId = o.data.message.toolCallId
        if (openTools.has(callId)) {
          openTools.delete(callId)
          const outText = (o.data.message.content ?? [])
            .map(c => c.text ?? '')
            .join('\n')
            .trim()
          const isError = o.data.message.isError === true
          events.push({
            seq: seq++,
            sessionId,
            ts,
            type: 'tool.update',
            toolCallId: callId,
            status: isError ? 'failed' : 'completed',
            output: outText ? outText.slice(0, 1600) : undefined,
          })
        }
      }
    } catch {
      // ignore
    }
  }
  return {
    events,
    workspaces,
    isRunning: turnOpen || openTools.size > 0,
    turnStartedAt,
    ...(latestModel ? { model: latestModel } : {}),
    ...(latestEffort ? { reasoningEffort: latestEffort } : {}),
  }
}
