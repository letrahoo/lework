import type { AgentEvent, PlanEntry } from '@lework/protocol'
import type { ControlDirectToolBridge, ControlMcpConnectionInfo, ControlToolDef } from './types.ts'

export const TRUSTED_READONLY_CONTROL_TOOLS: ReadonlySet<string> = new Set([
  'lework_status',
  'lework_sessions_list',
  'lework_session_read',
  'lework_session_search',
  'lework_session_artifact_read',
  'lework_session_wait',
  'lework_topics_list',
  'lework_topic_read',
  'lework_watch_list',
])

export function isTrustedReadOnlyControlMcpTool(
  controlMcp: Pick<ControlMcpConnectionInfo, 'isTrustedReadOnlyTool'> | undefined,
  toolName: string,
): boolean {
  if (!controlMcp || !TRUSTED_READONLY_CONTROL_TOOLS.has(toolName)) return false
  return controlMcp.isTrustedReadOnlyTool(toolName)
}

export function isTrustedReadOnlyControlDirectTool(
  bridge: Pick<ControlDirectToolBridge, 'isTrustedReadOnlyTool'> | undefined,
  toolName: string,
): boolean {
  if (!bridge || !TRUSTED_READONLY_CONTROL_TOOLS.has(toolName)) return false
  return bridge.isTrustedReadOnlyTool(toolName)
}

export const CONTROL_MCP_TOOLS: ControlToolDef[] = [
  {
    name: 'lework_status',
    readOnly: true,
    description:
      'Inspect the current Lework host status, your own caller session identity (sessionId, cwd, engineId, topicId, orchestrationDepth), allowed workspaces, ready engines, active session counts, and your active watches.',
    inputSchema: {
      type: 'object',
      properties: {},
      additionalProperties: false,
    },
  },
  {
    name: 'lework_sessions_list',
    readOnly: true,
    description:
      'List sessions on this Lework Hub (both managed and host-discovered CLI sessions) sorted by recent activity. Use filters to inspect running workers, waiting approvals, or sessions in a workspace/topic.',
    inputSchema: {
      type: 'object',
      properties: {
        workspace: {
          type: 'string',
          description: 'Optional workspace path prefix filter.',
        },
        engineId: {
          type: 'string',
          description: 'Optional engine ID filter (e.g. "claude", "codex", "agy", "pi").',
        },
        state: {
          type: 'string',
          enum: ['idle', 'running', 'waiting_permission', 'error'],
          description: 'Optional session execution state filter.',
        },
        topicId: {
          type: 'string',
          description: 'Optional topic ID filter.',
        },
        query: {
          type: 'string',
          description: 'Optional case-insensitive substring match against title or cwd.',
        },
        includeArchived: {
          type: 'boolean',
          description: 'Include archived sessions (default false).',
        },
        limit: {
          type: 'integer',
          minimum: 1,
          maximum: 100,
          description: 'Max sessions to return (default 30).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_read',
    readOnly: true,
    description:
      'Read structured messages, current plan entries, pending permission prompts, and artifact summaries from any session on this Hub. Streaming chunks are merged into compact turns so you can inspect progress without flooding your context.',
    inputSchema: {
      type: 'object',
      required: ['sessionId'],
      properties: {
        sessionId: {
          type: 'string',
          description: 'Target session ID to read.',
        },
        mode: {
          type: 'string',
          enum: ['tail', 'summary', 'range'],
          description:
            'tail: most recent turns (default); summary: first user request + recent turns; range: turns with seq > afterSeq.',
        },
        limit: {
          type: 'integer',
          minimum: 1,
          maximum: 100,
          description: 'Max turns to return (default 20).',
        },
        afterSeq: {
          type: 'integer',
          minimum: -1,
          description: 'Only include events with seq > afterSeq (used with mode="range" or incremental polling).',
        },
        includeToolOutputs: {
          type: 'boolean',
          description: 'Include truncated tool call outputs alongside turns (default false).',
        },
        includePlan: {
          type: 'boolean',
          description: 'Include latest plan checklist entries (default true).',
        },
        includeArtifacts: {
          type: 'boolean',
          description: 'Include artifact metadata list (default true).',
        },
        maxChars: {
          type: 'integer',
          minimum: 500,
          maximum: 48000,
          description: 'Character budget for message text in the response (default 16000).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_search',
    readOnly: true,
    description:
      'Search across sessions on this Hub by keyword to locate relevant prior discussions, decisions, or outputs.',
    inputSchema: {
      type: 'object',
      required: ['query'],
      properties: {
        query: {
          type: 'string',
          description: 'Search query string.',
        },
        workspace: {
          type: 'string',
          description: 'Optional workspace path filter.',
        },
        engineId: {
          type: 'string',
          description: 'Optional engine ID filter.',
        },
        limit: {
          type: 'integer',
          minimum: 1,
          maximum: 50,
          description: 'Max matching sessions to return (default 15).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_artifact_read',
    readOnly: true,
    description:
      'Read the text content of a specific artifact (report, plan, diff, markdown document) produced by a session.',
    inputSchema: {
      type: 'object',
      required: ['sessionId', 'artifactId'],
      properties: {
        sessionId: {
          type: 'string',
          description: 'Session ID that owns the artifact.',
        },
        artifactId: {
          type: 'string',
          description: 'Artifact ID from lework_session_read.',
        },
        maxChars: {
          type: 'integer',
          minimum: 500,
          maximum: 48000,
          description: 'Max characters to return (default 16000).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_wait',
    readOnly: true,
    description:
      'Synchronously wait (zero-token, event-driven) for one or more target sessions to reach idle, error, or waiting_permission. Use this for short fan-out waits (<= 120s); for longer background work, prefer lework_watch_set so your turn finishes immediately and wakes up asynchronously.',
    inputSchema: {
      type: 'object',
      required: ['sessionIds'],
      properties: {
        sessionIds: {
          type: 'array',
          items: { type: 'string' },
          minItems: 1,
          maxItems: 16,
          description: 'Target session IDs to wait for.',
        },
        targetStates: {
          type: 'array',
          items: { type: 'string', enum: ['idle', 'error', 'waiting_permission'] },
          description: 'States that satisfy the wait (default ["idle", "error", "waiting_permission"]).',
        },
        mode: {
          type: 'string',
          enum: ['any', 'all'],
          description: 'Wait for any single session or all sessions to match (default "any").',
        },
        timeoutSeconds: {
          type: 'integer',
          minimum: 1,
          maximum: 120,
          description: 'Max wait duration in seconds (default 30, max 120).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_spawn',
    readOnly: false,
    description:
      'Create a new worker session in an allowed workspace (optionally with a dedicated git worktree and an immediate initial prompt). Returns immediately so you can dispatch multiple workers in parallel across engines.',
    inputSchema: {
      type: 'object',
      required: ['cwd'],
      properties: {
        cwd: {
          type: 'string',
          description: 'Absolute workspace path inside allowed Hub roots.',
        },
        prompt: {
          type: 'string',
          description: 'Optional initial task prompt to start immediately in the background.',
        },
        engineId: {
          type: 'string',
          description: 'Optional engine ID (defaults to caller engine or first ready engine).',
        },
        modelId: {
          type: 'string',
          description: 'Optional model ID override.',
        },
        mode: {
          type: 'string',
          enum: ['default', 'plan', 'acceptEdits', 'auto', 'autoReview', 'bypassPermissions', 'fullAccess'],
          description: 'Optional execution mode (cannot escalate beyond caller privileges).',
        },
        title: {
          type: 'string',
          description: 'Optional human-readable title for the worker session.',
        },
        topicId: {
          type: 'string',
          description: 'Optional topic ID to group the new session under.',
        },
        useWorktree: {
          type: 'boolean',
          description: 'Create an isolated git worktree for parallel edits (default false).',
        },
        worktreeBranch: {
          type: 'string',
          description: 'Optional branch name when useWorktree is true.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_send',
    readOnly: false,
    description:
      'Send a follow-up instruction or message to another session (queues automatically if that session is busy). Cannot target your own current session directly; use lework_watch_set for async self-wakeup.',
    inputSchema: {
      type: 'object',
      required: ['sessionId', 'text'],
      properties: {
        sessionId: {
          type: 'string',
          description: 'Target session ID.',
        },
        text: {
          type: 'string',
          description: 'Prompt text to deliver to the target session.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_session_cancel',
    readOnly: false,
    description: 'Cancel the currently running turn of another session.',
    inputSchema: {
      type: 'object',
      required: ['sessionId'],
      properties: {
        sessionId: {
          type: 'string',
          description: 'Target session ID to cancel.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_watch_set',
    readOnly: false,
    description:
      'Register a non-blocking event-driven or timed self-wakeup for your current session. Finish your turn immediately after registering; Hub will automatically wake this session with a <lework_watch_event> prompt when target sessions finish/error/need permission or when delaySeconds elapses.',
    inputSchema: {
      type: 'object',
      required: ['note'],
      properties: {
        targetSessionIds: {
          type: 'array',
          items: { type: 'string' },
          maxItems: 16,
          description: 'Optional session IDs to watch for state transitions.',
        },
        events: {
          type: 'array',
          items: { type: 'string', enum: ['idle', 'error', 'waiting_permission'] },
          description: 'Events to trigger wakeup (default ["idle", "error", "waiting_permission"]).',
        },
        mode: {
          type: 'string',
          enum: ['any', 'all', 'each'],
          description:
            'any: fire once when first target matches (default); all: fire once when all targets have matched; each: fire once per target as each finishes.',
        },
        delaySeconds: {
          type: 'integer',
          minimum: 5,
          maximum: 86400,
          description:
            'Optional timer delay in seconds (5..86400). Without targetSessionIds creates a pure delayed self-wakeup; with targetSessionIds acts as a timeout fallback.',
        },
        note: {
          type: 'string',
          description: 'Concise reminder/instruction delivered back to you when this watch fires.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_watch_list',
    readOnly: true,
    description: 'List active async watches/self-wakeups owned by your current session.',
    inputSchema: {
      type: 'object',
      properties: {},
      additionalProperties: false,
    },
  },
  {
    name: 'lework_watch_cancel',
    readOnly: false,
    description: 'Cancel one active watch by watchId, or cancel all active watches owned by your current session.',
    inputSchema: {
      type: 'object',
      properties: {
        watchId: {
          type: 'string',
          description: 'Specific watch ID to cancel.',
        },
        cancelAll: {
          type: 'boolean',
          description: 'Set true to cancel all active watches owned by this session.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_topics_list',
    readOnly: true,
    description:
      'List Work Topics (with open/done/pending-verify counts, session groups, and bound Markdown brief paths) on this Hub.',
    inputSchema: {
      type: 'object',
      properties: {
        workspace: {
          type: 'string',
          description: 'Optional workspace path filter.',
        },
        includeArchived: {
          type: 'boolean',
          description: 'Include archived topics (default false).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_topic_read',
    readOnly: true,
    description:
      'Read a Work Topic including its structured follow-up items (with IDs, statuses, priorities, dependencies, and evidence), decisions, external links, associated sessions, and bound Markdown brief file.',
    inputSchema: {
      type: 'object',
      required: ['topicId'],
      properties: {
        topicId: {
          type: 'string',
          description: 'Topic ID to read.',
        },
        includeDoneItems: {
          type: 'boolean',
          description: 'Include completed follow-up items (default true).',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_topic_write',
    readOnly: false,
    description:
      'Create or update a Work Topic: modify metadata, upsert or delete structured follow-up items (e.g., transition pending_verify -> done with caller evidence) and decisions, add external links, attach/detach sessions, or write its bound Markdown brief file inside an allowed workspace root.',
    inputSchema: {
      type: 'object',
      properties: {
        topicId: {
          type: 'string',
          description: 'Existing topic ID to update. Omit to create a new topic (requires title and primaryWorkspace).',
        },
        title: {
          type: 'string',
          description: 'Topic title (required when creating).',
        },
        goal: {
          type: 'string',
          description: 'Optional short topic goal.',
        },
        primaryWorkspace: {
          type: 'string',
          description: 'Primary workspace path (required when creating).',
        },
        linkedWorkspaces: {
          type: 'array',
          items: { type: 'string' },
          description: 'Optional extra workspaces associated with this topic.',
        },
        briefPath: {
          type: 'string',
          description: 'Absolute path to a .md/.markdown/.txt brief file inside an allowed workspace root.',
        },
        briefContent: {
          type: 'string',
          description:
            'Optional full Markdown content to write to the topic brief file (uses briefPath or existing topic briefPath; max 128KB).',
        },
        status: {
          type: 'string',
          enum: ['active', 'archived'],
          description: 'Optional topic lifecycle status.',
        },
        pinned: {
          type: 'boolean',
          description: 'Optional pin flag.',
        },
        upsertItems: {
          type: 'array',
          maxItems: 32,
          description:
            'Create or update structured follow-up items on this topic. Provide id to update an existing item (title is optional when updating by id); omit id to create a new item.',
          items: {
            type: 'object',
            properties: {
              id: {
                type: 'string',
                description: 'Existing item ID from lework_topic_read to update. Omit to create a new item.',
              },
              title: {
                type: 'string',
                description: 'Concise item title (required when creating; optional when updating an existing item by id).',
              },
              summary: {
                type: 'string',
                description: 'Optional concise item details or resolution summary.',
              },
              kind: {
                type: 'string',
                enum: ['risk', 'requirement', 'decision', 'followup', 'cleanup', 'verification'],
                description: 'Item kind.',
              },
              priority: {
                type: 'string',
                enum: ['p0', 'p1', 'p2'],
                description: 'Item priority.',
              },
              status: {
                type: 'string',
                enum: ['needs_confirmation', 'in_progress', 'waiting', 'pending_verify', 'done'],
                description: 'Target item status (marking done automatically unlocks dependent waiting items).',
              },
              waitingFor: {
                type: 'string',
                description: 'Optional external blocker description when status is waiting.',
              },
              blockedByIds: {
                type: 'array',
                items: { type: 'string' },
                description: 'Optional prerequisite item IDs that unlock this item once all reach done.',
              },
              acceptanceCriteria: {
                type: 'string',
                description: 'Optional concrete acceptance criteria.',
              },
              evidenceNote: {
                type: 'string',
                description: 'Optional concise objective evidence note attached from the caller session (preserves existing evidence).',
              },
              attachCallerEvidence: {
                type: 'boolean',
                description: 'Attach caller session provenance as evidence when creating or changing status (default true).',
              },
            },
            additionalProperties: false,
          },
        },
        deleteItemIds: {
          type: 'array',
          maxItems: 32,
          items: { type: 'string' },
          description: 'Optional follow-up item IDs to delete (records tombstones so brief sync will not resurrect them).',
        },
        upsertDecisions: {
          type: 'array',
          maxItems: 16,
          description:
            'Create or update structured decisions on this topic. Provide id to update an existing decision (title and summary are optional when updating by id).',
          items: {
            type: 'object',
            properties: {
              id: {
                type: 'string',
                description: 'Existing decision ID from lework_topic_read to update. Omit to create a new decision.',
              },
              title: {
                type: 'string',
                description: 'Decision title (required when creating; optional when updating by id).',
              },
              summary: {
                type: 'string',
                description: 'Decision conclusion summary (required when creating; optional when updating by id).',
              },
              status: {
                type: 'string',
                enum: ['active', 'needs_confirmation', 'superseded'],
                description: 'Decision status.',
              },
              rationale: {
                type: 'string',
                description: 'Optional rationale or trade-off basis.',
              },
              supersededById: {
                type: 'string',
                description: 'Optional replacement decision ID when status is superseded.',
              },
              evidenceNote: {
                type: 'string',
                description: 'Optional objective evidence note attached from the caller session.',
              },
              attachCallerEvidence: {
                type: 'boolean',
                description: 'Attach caller session provenance as evidence when creating or changing status (default true).',
              },
            },
            additionalProperties: false,
          },
        },
        deleteDecisionIds: {
          type: 'array',
          maxItems: 16,
          items: { type: 'string' },
          description: 'Optional decision IDs to delete.',
        },
        addLinks: {
          type: 'array',
          maxItems: 16,
          description: 'Optional external reference links to append/deduplicate on this topic.',
          items: {
            type: 'object',
            required: ['label', 'url'],
            properties: {
              label: { type: 'string', description: 'Human-readable link label.' },
              url: { type: 'string', description: 'Target URL.' },
              kind: { type: 'string', description: 'Optional link category (e.g., "doc", "mr", "pr", "issue").' },
            },
            additionalProperties: false,
          },
        },
        bindSessionIds: {
          type: 'array',
          items: { type: 'string' },
          description: 'Optional session IDs to attach to this topic.',
        },
        unbindSessionIds: {
          type: 'array',
          items: { type: 'string' },
          description: 'Optional session IDs to detach from this topic.',
        },
      },
      additionalProperties: false,
    },
  },
  {
    name: 'lework_notify',
    readOnly: false,
    description:
      'Send a concise human-attention notification through Lework configured notification channels (e.g., push / webhook / chat bot) when a background orchestrated workflow needs a decision or completed a major milestone.',
    inputSchema: {
      type: 'object',
      required: ['title', 'body'],
      properties: {
        title: {
          type: 'string',
          description: 'Short notification title (max 120 chars).',
        },
        body: {
          type: 'string',
          description: 'Concise notification body (max 800 chars).',
        },
        urgency: {
          type: 'string',
          enum: ['normal', 'high'],
          description: 'Notification urgency (default "normal").',
        },
        sessionId: {
          type: 'string',
          description: 'Optional deep-link target session ID (defaults to caller session).',
        },
      },
      additionalProperties: false,
    },
  },
]

export interface SummarizedToolActivity {
  toolCallId: string
  title: string
  status: string
  output?: string
}

export interface SummarizedTranscriptTurn {
  role: 'user' | 'assistant' | 'error'
  seq: number
  ts: number
  text: string
  tools?: SummarizedToolActivity[]
}

export interface PendingPermissionSummary {
  requestId: string
  title: string
  options: Array<{ id: string; name: string; kind: string }>
}

export interface SessionTranscriptSummary {
  turns: SummarizedTranscriptTurn[]
  totalTurns: number
  lastSeq: number
  pendingPermissions: PendingPermissionSummary[]
  latestPlan: PlanEntry[]
}

/**
 * Compresses raw `AgentEvent[]` (including streaming token deltas) into clean per-turn entries,
 * keeping orchestrator reads concise and token-efficient.
 */
export function summarizeSessionTranscript(
  events: AgentEvent[],
  opts: {
    mode?: 'tail' | 'summary' | 'range'
    limit?: number
    afterSeq?: number
    includeToolOutputs?: boolean
    maxChars?: number
    fallbackPlan?: PlanEntry[]
  } = {},
): SessionTranscriptSummary {
  const mode = opts.mode ?? 'tail'
  const limit = Math.max(1, Math.min(100, opts.limit ?? 20))
  const afterSeq = typeof opts.afterSeq === 'number' ? opts.afterSeq : -1
  const includeToolOutputs = opts.includeToolOutputs === true
  const maxChars = Math.max(500, Math.min(48_000, opts.maxChars ?? 16_000))

  const allTurns: SummarizedTranscriptTurn[] = []
  const assistantByMsgId = new Map<string, SummarizedTranscriptTurn>()
  const toolsById = new Map<string, { turn: SummarizedTranscriptTurn; entry: SummarizedToolActivity }>()
  const pendingPerms = new Map<string, PendingPermissionSummary>()
  let latestPlan: PlanEntry[] = opts.fallbackPlan ? [...opts.fallbackPlan] : []
  let lastSeq = -1

  const ensureCurrentAssistantTurn = (ev: AgentEvent, msgId?: string): SummarizedTranscriptTurn => {
    if (msgId) {
      const existing = assistantByMsgId.get(msgId)
      if (existing) {
        existing.seq = Math.max(existing.seq, ev.seq)
        existing.ts = Math.max(existing.ts, ev.ts)
        return existing
      }
      const created: SummarizedTranscriptTurn = { role: 'assistant', seq: ev.seq, ts: ev.ts, text: '' }
      assistantByMsgId.set(msgId, created)
      allTurns.push(created)
      return created
    }
    const last = allTurns[allTurns.length - 1]
    if (last && last.role === 'assistant') {
      last.seq = Math.max(last.seq, ev.seq)
      last.ts = Math.max(last.ts, ev.ts)
      return last
    }
    const created: SummarizedTranscriptTurn = { role: 'assistant', seq: ev.seq, ts: ev.ts, text: '' }
    allTurns.push(created)
    return created
  }

  for (const ev of events) {
    if (ev.seq > lastSeq) lastSeq = ev.seq

    switch (ev.type) {
      case 'message.user': {
        allTurns.push({
          role: 'user',
          seq: ev.seq,
          ts: ev.ts,
          text: ev.text,
        })
        break
      }
      case 'message.assistant.delta': {
        const turn = ensureCurrentAssistantTurn(ev, ev.messageId)
        turn.text += ev.text
        break
      }
      case 'tool.call': {
        if (!includeToolOutputs) break
        const turn = ensureCurrentAssistantTurn(ev)
        const entry: SummarizedToolActivity = {
          toolCallId: ev.toolCallId,
          title: ev.title,
          status: ev.status,
          ...(ev.output ? { output: ev.output.slice(0, 400) } : {}),
        }
        turn.tools = turn.tools ?? []
        turn.tools.push(entry)
        toolsById.set(ev.toolCallId, { turn, entry })
        break
      }
      case 'tool.update': {
        if (!includeToolOutputs) break
        const tracked = toolsById.get(ev.toolCallId)
        if (tracked) {
          if (ev.status) tracked.entry.status = ev.status
          if (ev.output) tracked.entry.output = ev.output.slice(0, 400)
          tracked.turn.seq = Math.max(tracked.turn.seq, ev.seq)
        }
        break
      }
      case 'permission.requested': {
        pendingPerms.set(ev.requestId, {
          requestId: ev.requestId,
          title: ev.title,
          options: ev.options.map(o => ({ id: o.id, name: o.name, kind: o.kind })),
        })
        break
      }
      case 'permission.resolved': {
        pendingPerms.delete(ev.requestId)
        break
      }
      case 'plan.updated': {
        latestPlan = [...ev.entries]
        break
      }
      case 'error': {
        allTurns.push({
          role: 'error',
          seq: ev.seq,
          ts: ev.ts,
          text: ev.message,
        })
        break
      }
      default:
        break
    }
  }

  const nonEmptyTurns = allTurns.filter(t => t.text.trim().length > 0 || (t.tools && t.tools.length > 0))
  const filtered = afterSeq >= 0 ? nonEmptyTurns.filter(t => t.seq > afterSeq) : nonEmptyTurns

  let selected: SummarizedTranscriptTurn[]
  if (mode === 'range') {
    selected = filtered.slice(0, limit)
  } else if (mode === 'summary' && filtered.length > limit) {
    const firstUser = filtered.find(t => t.role === 'user')
    const tailCount = firstUser ? Math.max(1, limit - 1) : limit
    const tail = filtered.slice(-tailCount)
    selected = firstUser && !tail.includes(firstUser) ? [firstUser, ...tail] : tail
  } else {
    selected = filtered.slice(-limit)
  }

  // Enforce total character budget, prioritizing the most recent turns.
  const perTurnHardCap = Math.max(300, Math.floor(maxChars / Math.min(selected.length || 1, 6)))
  const trimmed = selected.map(t => ({
    ...t,
    text:
      t.text.length > perTurnHardCap
        ? `${t.text.slice(0, perTurnHardCap)}…(truncated, ${t.text.length} chars total)`
        : t.text,
  }))

  let totalChars = 0
  const budgetedReversed: SummarizedTranscriptTurn[] = []
  for (let i = trimmed.length - 1; i >= 0; i--) {
    const turn = trimmed[i]!
    const cost = turn.text.length + 40
    if (budgetedReversed.length > 0 && totalChars + cost > maxChars) break
    totalChars += cost
    budgetedReversed.push(turn)
  }
  budgetedReversed.reverse()

  return {
    turns: budgetedReversed,
    totalTurns: nonEmptyTurns.length,
    lastSeq,
    pendingPermissions: [...pendingPerms.values()],
    latestPlan,
  }
}

export function extractLatestAssistantSnippet(events: AgentEvent[], maxChars = 320): string | undefined {
  const summary = summarizeSessionTranscript(events, { mode: 'tail', limit: 6, maxChars: 2400 })
  for (let i = summary.turns.length - 1; i >= 0; i--) {
    const t = summary.turns[i]!
    if (t.role === 'assistant' || t.role === 'error') {
      const clean = t.text.replace(/\s+/g, ' ').trim()
      if (clean) {
        return clean.length > maxChars ? `${clean.slice(0, maxChars - 1)}…` : clean
      }
    }
  }
  return undefined
}
