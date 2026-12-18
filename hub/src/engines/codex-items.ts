import type { AgentEventBody, ModelOption, SlashCommandInfo } from '@lework/protocol'

export interface CodexTokenUsageTotals {
  inputTokens: number
  outputTokens: number
}

export interface CodexItemMappingResult {
  events: AgentEventBody[]
  triggerSubagentsHint?: boolean
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null
}

function asNonEmptyString(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value.trim() : undefined
}

function asNonNegativeInt(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) && value >= 0
    ? Math.floor(value)
    : undefined
}

function normalizeCodexStatus(
  raw: unknown,
  fallback: 'pending' | 'in_progress' | 'completed' | 'failed',
): 'pending' | 'in_progress' | 'completed' | 'failed' {
  const s = typeof raw === 'string' ? raw.trim().toLowerCase() : ''
  if (s === 'inprogress' || s === 'in_progress' || s === 'running') return 'in_progress'
  if (s === 'completed' || s === 'succeeded' || s === 'done') return 'completed'
  if (s === 'failed' || s === 'declined' || s === 'error' || s === 'cancelled') return 'failed'
  if (s === 'pending') return 'pending'
  return fallback
}

function truncateText(text: string, maxLen = 4_000): string {
  return text.length > maxLen ? `${text.slice(0, maxLen)}\n…(truncated)` : text
}

function formatJsonCompact(value: unknown, maxLen = 2_000): string | undefined {
  if (value === undefined || value === null) return undefined
  if (typeof value === 'string') return truncateText(value, maxLen)
  try {
    return truncateText(JSON.stringify(value), maxLen)
  } catch {
    return undefined
  }
}

function extractMcpResultText(result: unknown, error: unknown): string | undefined {
  const errObj = asRecord(error)
  if (errObj) {
    const errMsg = asNonEmptyString(errObj.message) ?? formatJsonCompact(errObj)
    if (errMsg) return errMsg
  }
  const resObj = asRecord(result)
  if (!resObj) return formatJsonCompact(result)
  if (Array.isArray(resObj.content)) {
    const parts: string[] = []
    for (const block of resObj.content) {
      const b = asRecord(block)
      if (!b) continue
      if (typeof b.text === 'string' && b.text) parts.push(b.text)
      else if (b.type === 'resource' && asRecord(b.resource)?.text) {
        parts.push(String(asRecord(b.resource)?.text))
      }
    }
    if (parts.length > 0) return truncateText(parts.join('\n'))
  }
  if (resObj.structuredContent !== undefined) {
    return formatJsonCompact(resObj.structuredContent)
  }
  return formatJsonCompact(resObj)
}

function extractDynamicToolOutput(contentItems: unknown): string | undefined {
  if (!Array.isArray(contentItems)) return undefined
  const parts: string[] = []
  for (const item of contentItems) {
    const obj = asRecord(item)
    if (!obj) continue
    if (typeof obj.text === 'string' && obj.text) parts.push(obj.text)
  }
  return parts.length > 0 ? truncateText(parts.join('\n')) : undefined
}

function formatFileChangesSummary(changes: unknown): {
  locations: string[]
  input?: string
  output?: string
} {
  if (!Array.isArray(changes)) return { locations: [] }
  const locations: string[] = []
  const diffBlocks: string[] = []
  const summaryLines: string[] = []
  for (const entry of changes) {
    const c = asRecord(entry)
    if (!c) continue
    const filePath = asNonEmptyString(c.path)
    if (filePath && !locations.includes(filePath)) locations.push(filePath)
    const kindObj = asRecord(c.kind)
    const kindLabel =
      typeof c.kind === 'string'
        ? c.kind
        : asNonEmptyString(kindObj?.type) ?? 'update'
    if (filePath) summaryLines.push(`${kindLabel}: ${filePath}`)
    const diff = typeof c.diff === 'string' ? c.diff.trim() : ''
    if (diff) {
      diffBlocks.push(filePath ? `--- ${filePath}\n${diff}` : diff)
    }
  }
  const input =
    diffBlocks.length > 0
      ? truncateText(diffBlocks.join('\n\n'), 3_200)
      : summaryLines.length > 0
        ? truncateText(summaryLines.join('\n'), 2_000)
        : undefined
  const output = summaryLines.length > 0 ? truncateText(summaryLines.join('\n'), 2_000) : undefined
  return { locations, input, output }
}

function buildCommandInput(item: Record<string, unknown>): string | undefined {
  const cmd = Array.isArray(item.command)
    ? item.command.map(String).join(' ').trim()
    : asNonEmptyString(item.command)
  const cwd = asNonEmptyString(item.cwd)
  if (!cmd && !cwd) return undefined
  return formatJsonCompact({
    ...(cmd ? { command: cmd } : {}),
    ...(cwd ? { cwd } : {}),
  })
}

function buildCommandOutput(
  item: Record<string, unknown>,
  alreadyStreamed: boolean,
): string | undefined {
  const aggregated = typeof item.aggregatedOutput === 'string' ? item.aggregatedOutput : ''
  const exitCode = typeof item.exitCode === 'number' && Number.isFinite(item.exitCode)
    ? item.exitCode
    : null
  const status = typeof item.status === 'string' ? item.status.toLowerCase() : ''

  if (!alreadyStreamed && aggregated.trim()) {
    const suffix = exitCode !== null && exitCode !== 0 ? `\n[exit code ${exitCode}]` : ''
    return truncateText(aggregated + suffix)
  }
  if (status === 'declined') return '命令执行被拒绝'
  if (exitCode !== null && exitCode !== 0) return `[exit code ${exitCode}]`
  return undefined
}

/**
 * Translates Codex app-server `item/started` & `item/completed` payloads for all
 * non-agentMessage `ThreadItem` variants into normalized Lework `tool.call` / `tool.update` events.
 */
export function mapCodexThreadItemEvent(
  method: 'item/started' | 'item/completed',
  item: Record<string, unknown>,
  seenTools: Set<string>,
  streamedOutputTools: Set<string>,
): CodexItemMappingResult {
  const itemType = asNonEmptyString(item.type)
  if (!itemType || itemType === 'agentMessage' || itemType === 'userMessage' || itemType === 'reasoning' || itemType === 'plan' || itemType === 'hookPrompt') {
    return { events: [] }
  }

  const isCompleted = method === 'item/completed'
  const toolCallId = asNonEmptyString(item.id)
  if (!toolCallId) return { events: [] }

  const events: AgentEventBody[] = []
  let triggerSubagentsHint = false

  const emitTool = (spec: {
    title: string
    kind: 'read' | 'edit' | 'delete' | 'move' | 'search' | 'execute' | 'think' | 'fetch' | 'other'
    status: 'pending' | 'in_progress' | 'completed' | 'failed'
    input?: string
    output?: string
    locations?: string[]
  }): void => {
    const alreadySeen = seenTools.has(toolCallId)
    if (!alreadySeen) {
      seenTools.add(toolCallId)
      events.push({
        type: 'tool.call',
        toolCallId,
        title: spec.title,
        kind: spec.kind,
        status: isCompleted ? 'in_progress' : spec.status,
        ...(spec.input ? { input: spec.input } : {}),
        ...(spec.locations?.length ? { locations: spec.locations } : {}),
      })
      if (isCompleted) {
        events.push({
          type: 'tool.update',
          toolCallId,
          title: spec.title,
          status: spec.status,
          ...(spec.output ? { output: spec.output } : {}),
        })
      }
      return
    }

    events.push({
      type: 'tool.update',
      toolCallId,
      title: spec.title,
      status: spec.status,
      ...(spec.output ? { output: spec.output } : {}),
    })
  }

  if (itemType === 'commandExecution') {
    const exitCode = typeof item.exitCode === 'number' && Number.isFinite(item.exitCode)
      ? item.exitCode
      : null
    let status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    if (isCompleted && status === 'completed' && exitCode !== null && exitCode !== 0) {
      status = 'failed'
    }
    const alreadyStreamed = streamedOutputTools.has(toolCallId)
    emitTool({
      title: 'Bash',
      kind: 'execute',
      status,
      input: buildCommandInput(item),
      output: isCompleted ? buildCommandOutput(item, alreadyStreamed) : undefined,
    })
    return { events }
  }

  if (itemType === 'fileChange') {
    const status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    const { locations, input, output } = formatFileChangesSummary(item.changes)
    const alreadyStreamed = streamedOutputTools.has(toolCallId)
    emitTool({
      title: 'Edit',
      kind: 'edit',
      status,
      input,
      locations,
      output: isCompleted && !alreadyStreamed ? output : undefined,
    })
    return { events }
  }

  if (itemType === 'mcpToolCall') {
    const server = asNonEmptyString(item.server)
    const tool = asNonEmptyString(item.tool) ?? 'mcp_tool'
    const title = server ? `${server}:${tool}` : tool
    const status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    const alreadyStreamed = streamedOutputTools.has(toolCallId)
    const output = isCompleted
      ? extractMcpResultText(item.result, item.error)
      : undefined
    emitTool({
      title,
      kind: 'other',
      status,
      input: formatJsonCompact(item.arguments),
      output: !alreadyStreamed || item.error ? output : undefined,
    })
    return { events }
  }

  if (itemType === 'dynamicToolCall') {
    const ns = asNonEmptyString(item.namespace)
    const tool = asNonEmptyString(item.tool) ?? 'tool'
    const title = ns ? `${ns}:${tool}` : tool
    let status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    if (isCompleted && item.success === false) status = 'failed'
    emitTool({
      title,
      kind: 'other',
      status,
      input: formatJsonCompact(item.arguments),
      output: isCompleted ? extractDynamicToolOutput(item.contentItems) : undefined,
    })
    return { events }
  }

  if (itemType === 'webSearch') {
    const query = asNonEmptyString(item.query)
    const results = Array.isArray(item.results) ? item.results : []
    emitTool({
      title: 'WebSearch',
      kind: 'search',
      status: isCompleted ? 'completed' : 'in_progress',
      input: query ? formatJsonCompact({ query }) : undefined,
      output: isCompleted && results.length > 0 ? `返回 ${results.length} 条搜索结果` : undefined,
    })
    return { events }
  }

  if (itemType === 'imageView') {
    const filePath = asNonEmptyString(item.path)
    emitTool({
      title: 'Read',
      kind: 'read',
      status: isCompleted ? 'completed' : 'in_progress',
      input: filePath ? formatJsonCompact({ file_path: filePath }) : undefined,
      locations: filePath ? [filePath] : undefined,
    })
    return { events }
  }

  if (itemType === 'imageGeneration') {
    const status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    const prompt = asNonEmptyString(item.prompt)
    emitTool({
      title: 'ImageGeneration',
      kind: 'other',
      status,
      input: prompt ? formatJsonCompact({ prompt }) : undefined,
    })
    return { events }
  }

  if (itemType === 'collabAgentToolCall' || itemType === 'subAgentActivity') {
    triggerSubagentsHint = true
    const status = normalizeCodexStatus(item.status, isCompleted ? 'completed' : 'in_progress')
    const inputPayload: Record<string, unknown> = {}
    if (typeof item.tool === 'string') inputPayload.tool = item.tool
    if (typeof item.kind === 'string') inputPayload.kind = item.kind
    if (typeof item.prompt === 'string' && item.prompt.trim()) inputPayload.prompt = item.prompt.trim()
    if (typeof item.model === 'string') inputPayload.model = item.model
    if (typeof item.reasoningEffort === 'string') inputPayload.reasoningEffort = item.reasoningEffort
    if (typeof item.agentPath === 'string') inputPayload.agentPath = item.agentPath
    if (typeof item.agentThreadId === 'string') inputPayload.agentThreadId = item.agentThreadId
    if (Array.isArray(item.receiverThreadIds) && item.receiverThreadIds.length > 0) {
      inputPayload.receiverThreadIds = item.receiverThreadIds
    }
    emitTool({
      title: 'Agent',
      kind: 'other',
      status,
      input: Object.keys(inputPayload).length > 0 ? formatJsonCompact(inputPayload) : undefined,
    })
    return { events, triggerSubagentsHint }
  }

  if (itemType === 'contextCompaction') {
    emitTool({
      title: 'Compact',
      kind: 'think',
      status: isCompleted ? 'completed' : 'in_progress',
      output: isCompleted ? '已完成上下文压缩' : undefined,
    })
    return { events }
  }

  if (itemType === 'enteredReviewMode' || itemType === 'exitedReviewMode') {
    const reviewText = asNonEmptyString(item.review)
    emitTool({
      title: 'CodeReview',
      kind: 'think',
      status: itemType === 'exitedReviewMode' || isCompleted ? 'completed' : 'in_progress',
      input: itemType === 'enteredReviewMode' ? reviewText : undefined,
      output: itemType === 'exitedReviewMode' ? reviewText : undefined,
    })
    return { events }
  }

  return { events }
}

/**
 * Computes non-negative incremental token usage from Codex `thread/tokenUsage/updated`.
 * Uses monotonic diff against `tokenUsage.total` when available (preventing multi-notification
 * double counting), falling back to `tokenUsage.last` on reset/legacy payloads.
 */
export function computeCodexUsageIncrement(
  params: Record<string, unknown>,
  prevTotals: CodexTokenUsageTotals | null,
): {
  nextTotals: CodexTokenUsageTotals | null
  delta: CodexTokenUsageTotals | null
} {
  const tokenUsage = asRecord(params.tokenUsage) ?? asRecord(params.token_usage)
  if (!tokenUsage) return { nextTotals: prevTotals, delta: null }

  const totalObj = asRecord(tokenUsage.total)
  const lastObj = asRecord(tokenUsage.last)

  const totalIn = asNonNegativeInt(totalObj?.inputTokens ?? totalObj?.input_tokens)
  const totalOut = asNonNegativeInt(totalObj?.outputTokens ?? totalObj?.output_tokens)

  if (totalIn !== undefined || totalOut !== undefined) {
    const curIn = totalIn ?? prevTotals?.inputTokens ?? 0
    const curOut = totalOut ?? prevTotals?.outputTokens ?? 0
    const nextTotals: CodexTokenUsageTotals = { inputTokens: curIn, outputTokens: curOut }

    if (!prevTotals) {
      const lastIn = asNonNegativeInt(lastObj?.inputTokens ?? lastObj?.input_tokens)
      const lastOut = asNonNegativeInt(lastObj?.outputTokens ?? lastObj?.output_tokens)
      const deltaIn = lastIn !== undefined && lastIn > 0 && lastIn <= curIn ? lastIn : curIn
      const deltaOut = lastOut !== undefined && lastOut > 0 && lastOut <= curOut ? lastOut : curOut
      return {
        nextTotals,
        delta: deltaIn > 0 || deltaOut > 0 ? { inputTokens: deltaIn, outputTokens: deltaOut } : null,
      }
    }

    // Handle compaction/session reset where cumulative total drops
    const reset = curIn < prevTotals.inputTokens || curOut < prevTotals.outputTokens
    const deltaIn = reset ? curIn : curIn - prevTotals.inputTokens
    const deltaOut = reset ? curOut : curOut - prevTotals.outputTokens
    return {
      nextTotals,
      delta: deltaIn > 0 || deltaOut > 0 ? { inputTokens: deltaIn, outputTokens: deltaOut } : null,
    }
  }

  const lastIn = asNonNegativeInt(lastObj?.inputTokens ?? lastObj?.input_tokens) ?? 0
  const lastOut = asNonNegativeInt(lastObj?.outputTokens ?? lastObj?.output_tokens) ?? 0
  return {
    nextTotals: prevTotals,
    delta: lastIn > 0 || lastOut > 0 ? { inputTokens: lastIn, outputTokens: lastOut } : null,
  }
}

export function parseCodexModelListResponse(raw: unknown): {
  models: ModelOption[]
  defaultModelId?: string
} {
  const obj = asRecord(raw)
  const data = Array.isArray(obj?.data) ? obj.data : []
  const models: ModelOption[] = []
  const seen = new Set<string>()
  let defaultModelId: string | undefined
  for (const entry of data) {
    const m = asRecord(entry)
    if (!m || m.hidden === true) continue
    const id = asNonEmptyString(m.model) ?? asNonEmptyString(m.id)
    if (!id || seen.has(id)) continue
    seen.add(id)
    const name = asNonEmptyString(m.displayName) ?? id
    models.push({ id, name })
    if (m.isDefault === true && !defaultModelId) {
      defaultModelId = id
    }
  }
  return { models, defaultModelId }
}

export function parseCodexSkillsListResponse(raw: unknown): SlashCommandInfo[] {
  const obj = asRecord(raw)
  const data = Array.isArray(obj?.data) ? obj.data : []
  const commands: SlashCommandInfo[] = []
  const seen = new Set<string>()
  for (const entry of data) {
    const e = asRecord(entry)
    if (!e || !Array.isArray(e.skills)) continue
    for (const rawSkill of e.skills) {
      const s = asRecord(rawSkill)
      if (!s || s.enabled === false) continue
      const name = asNonEmptyString(s.name)?.replace(/^\/+/, '')
      if (!name) continue
      const key = name.toLowerCase()
      if (seen.has(key)) continue
      seen.add(key)
      const iface = asRecord(s.interface)
      const desc =
        asNonEmptyString(iface?.shortDescription) ??
        asNonEmptyString(s.shortDescription) ??
        asNonEmptyString(s.description) ??
        `使用技能 /${name}`
      commands.push({
        name,
        description: desc.slice(0, 200),
        source: 'skill',
      })
    }
  }
  return commands
}

export function formatGuardianReviewEvent(
  method: 'item/autoApprovalReview/started' | 'item/autoApprovalReview/completed',
  params: Record<string, unknown>,
  seenTools: Set<string>,
): AgentEventBody[] {
  const reviewId = asNonEmptyString(params.reviewId) ?? asNonEmptyString(params.targetItemId)
  if (!reviewId) return []
  const toolCallId = `guardian_${reviewId}`
  const review = asRecord(params.review)
  const action = asRecord(params.action)
  const actionSummary =
    asNonEmptyString(action?.command) ??
    asNonEmptyString(action?.description) ??
    asNonEmptyString(action?.type)
  const isCompleted = method === 'item/autoApprovalReview/completed'
  const rawStatus = asNonEmptyString(review?.status)?.toLowerCase() ?? ''
  const status: 'in_progress' | 'completed' | 'failed' = !isCompleted
    ? 'in_progress'
    : rawStatus === 'denied' || rawStatus === 'aborted'
      ? 'failed'
      : 'completed'

  const rationale = asNonEmptyString(review?.rationale)
  const risk = asNonEmptyString(review?.riskLevel)
  const statusLabel =
    rawStatus === 'approved'
      ? '自动审批通过'
      : rawStatus === 'denied'
        ? '自动审批拦截'
        : rawStatus === 'aborted'
          ? '自动审批中止'
          : isCompleted
            ? '自动审批完成'
            : undefined
  const output = isCompleted
    ? [statusLabel, risk ? `风险等级：${risk}` : undefined, rationale].filter(Boolean).join('\n')
    : undefined

  const events: AgentEventBody[] = []
  if (!seenTools.has(toolCallId)) {
    seenTools.add(toolCallId)
    events.push({
      type: 'tool.call',
      toolCallId,
      title: '自动审批复核',
      kind: 'think',
      status: isCompleted ? 'in_progress' : 'in_progress',
      ...(actionSummary ? { input: actionSummary } : {}),
    })
    if (isCompleted) {
      events.push({
        type: 'tool.update',
        toolCallId,
        title: '自动审批复核',
        status,
        ...(output ? { output } : {}),
      })
    }
    return events
  }

  events.push({
    type: 'tool.update',
    toolCallId,
    title: '自动审批复核',
    status,
    ...(output ? { output } : {}),
  })
  return events
}

export function formatCodexHookEvent(
  method: 'hook/started' | 'hook/completed',
  params: Record<string, unknown>,
  seenTools: Set<string>,
): AgentEventBody[] {
  const run = asRecord(params.run)
  if (!run) return []
  const runId = asNonEmptyString(run.id)
  if (!runId) return []
  const toolCallId = `hook_${runId}`
  const eventName = asNonEmptyString(run.eventName) ?? 'Hook'
  const handler = asNonEmptyString(run.handlerType)
  const title = handler ? `Hook (${eventName}/${handler})` : `Hook (${eventName})`
  const isCompleted = method === 'hook/completed'
  const status = normalizeCodexStatus(run.status, isCompleted ? 'completed' : 'in_progress')
  const output = isCompleted
    ? asNonEmptyString(run.statusMessage) ??
      (Array.isArray(run.entries)
        ? run.entries
            .map(e => asNonEmptyString(asRecord(e)?.text))
            .filter(Boolean)
            .join('\n') || undefined
        : undefined)
    : undefined

  const events: AgentEventBody[] = []
  if (!seenTools.has(toolCallId)) {
    seenTools.add(toolCallId)
    events.push({
      type: 'tool.call',
      toolCallId,
      title,
      kind: 'other',
      status: isCompleted ? 'in_progress' : 'in_progress',
    })
    if (isCompleted) {
      events.push({
        type: 'tool.update',
        toolCallId,
        title,
        status,
        ...(output ? { output } : {}),
      })
    }
    return events
  }

  events.push({
    type: 'tool.update',
    toolCallId,
    title,
    status,
    ...(output ? { output } : {}),
  })
  return events
}
