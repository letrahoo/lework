import type { ModelOption, PermissionOption, ReasoningEffort } from '@lework/protocol'
import { diffLines } from 'diff'
import { isTrustedBrowserMcpTool } from '../browser/providers.ts'
import type { BrowserMcpConnectionInfo } from '../browser/types.ts'
import { isTrustedReadOnlyControlMcpTool } from '../control-mcp/tools.ts'
import type { ControlMcpConnectionInfo } from '../control-mcp/types.ts'

export interface ParsedAcpMcpToolCall {
  serverName: string
  toolName: string
}

export interface ParsedAcpConfigOptionValue {
  value: string
  name: string
  description?: string
  group?: string
  groupName?: string
}

export interface ParsedAcpConfigOption {
  id: string
  name: string
  category?: string
  type: string
  currentValue?: string
  values: ParsedAcpConfigOptionValue[]
}

export interface ParsedAcpElicitationChoice {
  id: string
  label: string
  wireValue: string
}

export interface ParsedAcpElicitationQuestion {
  fieldKey: string
  otherFieldKey?: string
  title: string
  description?: string
  isArray: boolean
  minItems?: number
  fieldType: 'string' | 'boolean' | 'integer' | 'number'
  options: ParsedAcpElicitationChoice[]
  /** True when the elicitation schema has no properties and acts as a yes/no confirmation. */
  isEmptyConfirmation?: boolean
}

export interface PendingAcpElicitation {
  kind: 'elicitation'
  upstreamId: string | number
  toolCallId?: string
  questions: ParsedAcpElicitationQuestion[]
  currentIndex: number
  answers: Record<string, unknown>
}

export interface AcpTurnUsage {
  inputTokens?: number
  outputTokens?: number
  cacheReadTokens?: number
  cacheWriteTokens?: number
}

function asRecord(value: unknown): Record<string, unknown> | null {
  return value && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null
}

function asNonEmptyString(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value.trim() : undefined
}

function asPositiveInt(value: unknown): number | undefined {
  return typeof value === 'number' && Number.isFinite(value) && value > 0
    ? Math.floor(value)
    : undefined
}

/**
 * Parses both flat and grouped ACP `configOptions` arrays (used by Claude ACP 0.108+, AGY 1.6+, DSH ACP).
 */
export function parseAcpConfigOptions(raw: unknown): ParsedAcpConfigOption[] {
  if (!Array.isArray(raw)) return []
  const result: ParsedAcpConfigOption[] = []

  for (const item of raw) {
    const opt = asRecord(item)
    if (!opt) continue
    const id = asNonEmptyString(opt.id)
    if (!id) continue
    const name = asNonEmptyString(opt.name) ?? id
    const category = asNonEmptyString(opt.category)
    const type = asNonEmptyString(opt.type) ?? 'select'
    const currentValue =
      typeof opt.currentValue === 'string'
        ? opt.currentValue
        : typeof opt.currentValue === 'boolean'
          ? String(opt.currentValue)
          : undefined

    const values: ParsedAcpConfigOptionValue[] = []
    if (Array.isArray(opt.options)) {
      for (const entry of opt.options) {
        const obj = asRecord(entry)
        if (!obj) continue
        // Grouped options: { group, name, options: [{ value, name, description }] }
        if (Array.isArray(obj.options)) {
          const group = asNonEmptyString(obj.group)
          const groupName = asNonEmptyString(obj.name) ?? group
          for (const sub of obj.options) {
            const s = asRecord(sub)
            if (!s) continue
            const val = asNonEmptyString(s.value)
            if (!val) continue
            values.push({
              value: val,
              name: asNonEmptyString(s.name) ?? val,
              description: asNonEmptyString(s.description),
              ...(group ? { group } : {}),
              ...(groupName ? { groupName } : {}),
            })
          }
        } else {
          const val = asNonEmptyString(obj.value)
          if (!val) continue
          values.push({
            value: val,
            name: asNonEmptyString(obj.name) ?? val,
            description: asNonEmptyString(obj.description),
          })
        }
      }
    }

    result.push({ id, name, category, type, currentValue, values })
  }
  return result
}

/**
 * Extracts `ModelOption[]` and current model ID from either ACP `configOptions` (category/id === 'model')
 * or legacy `payload.models`.
 */
export function extractAcpModelsFromPayload(payload: Record<string, unknown>): {
  currentModelId?: string
  models: ModelOption[]
  configOptions: ParsedAcpConfigOption[]
} {
  const configOptions = parseAcpConfigOptions(payload.configOptions)
  const modelOpt = configOptions.find(o => o.id === 'model' || o.category === 'model')
  if (modelOpt && modelOpt.values.length > 0) {
    const models: ModelOption[] = modelOpt.values.map(v => ({
      id: v.value,
      name: v.groupName && !v.name.includes(v.groupName) ? `${v.name} (${v.groupName})` : v.name,
    }))
    return {
      currentModelId: modelOpt.currentValue,
      models,
      configOptions,
    }
  }

  const modelsObj = asRecord(payload.models)
  if (!modelsObj) {
    return { models: [], configOptions }
  }
  const currentModelId = asNonEmptyString(modelsObj.currentModelId)
  const avail = Array.isArray(modelsObj.availableModels) ? modelsObj.availableModels : []
  const models: ModelOption[] = []
  for (const m of avail) {
    const o = asRecord(m)
    if (!o) continue
    const id = asNonEmptyString(o.modelId) ?? asNonEmptyString(o.id)
    if (!id) continue
    models.push({ id, name: asNonEmptyString(o.name) ?? id })
  }
  return { currentModelId, models, configOptions }
}

const EFFORT_ORDER = ['off', 'none', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'] as const

/**
 * Maps a requested Lework `ReasoningEffort` onto the closest value supported by an ACP session's
 * `effort` / `thought_level` / `reasoning_effort` config option.
 */
export function mapEffortToAcpOption(
  effort: ReasoningEffort,
  availableValues: readonly string[],
): string {
  const concrete = availableValues.filter(v => v && v !== 'default')
  if (concrete.length === 0) return effort
  const lowerMap = new Map(concrete.map(v => [v.toLowerCase(), v]))
  const direct = lowerMap.get(effort.toLowerCase())
  if (direct) return direct

  const targetIdx = EFFORT_ORDER.indexOf(effort as (typeof EFFORT_ORDER)[number])
  if (targetIdx < 0) return concrete[concrete.length - 1]!

  // Prefer nearest lower-or-equal supported level, then nearest higher level
  for (let i = targetIdx - 1; i >= 0; i--) {
    const hit = lowerMap.get(EFFORT_ORDER[i]!)
    if (hit) return hit
  }
  for (let i = targetIdx + 1; i < EFFORT_ORDER.length; i++) {
    const hit = lowerMap.get(EFFORT_ORDER[i]!)
    if (hit) return hit
  }
  return concrete[0]!
}

/**
 * Parses ACP `elicitation/create` requests for Claude (`question_0` + `question_0_custom`),
 * AGY (`q0` + `q0_other`), MCP form schemas, and empty-schema confirmations.
 */
export function parseAcpElicitationQuestions(
  params: Record<string, unknown>,
): ParsedAcpElicitationQuestion[] {
  if (params.mode && params.mode !== 'form') return []
  const schema = asRecord(params.requestedSchema)
  const props = asRecord(schema?.properties)
  if (!props) return []

  const propKeys = Object.keys(props)
  if (propKeys.length === 0) {
    const message = asNonEmptyString(params.message)
    if (!message) return []
    return [
      {
        fieldKey: '__confirm__',
        title: message,
        isArray: false,
        fieldType: 'string',
        isEmptyConfirmation: true,
        options: [
          { id: 'accept', label: '确认允许', wireValue: 'accept' },
          { id: 'decline', label: '拒绝', wireValue: 'decline' },
        ],
      },
    ]
  }

  const propKeySet = new Set(propKeys)
  const companionKeys = new Set<string>()
  const companionForQuestion = new Map<string, string>()

  for (const key of propKeys) {
    if (key.endsWith('_other') && propKeySet.has(key.slice(0, -6))) {
      const base = key.slice(0, -6)
      companionKeys.add(key)
      companionForQuestion.set(base, key)
    } else if (key.endsWith('_custom') && propKeySet.has(key.slice(0, -7))) {
      const base = key.slice(0, -7)
      companionKeys.add(key)
      companionForQuestion.set(base, key)
    }
  }

  const questionKeys = propKeys
    .filter(k => !companionKeys.has(k))
    .map((key, idx) => {
      const m = /^(?:q|question_)(\d+)$/i.exec(key)
      return { key, idx, num: m ? Number(m[1]) : null }
    })
    .sort((a, b) => {
      if (a.num !== null && b.num !== null) return a.num - b.num
      return a.idx - b.idx
    })
    .map(entry => entry.key)

  const out: ParsedAcpElicitationQuestion[] = []
  for (const key of questionKeys) {
    const prop = asRecord(props[key])
    if (!prop) continue
    const isArray = prop.type === 'array'
    const itemsObj = isArray ? (asRecord(prop.items) ?? prop) : prop
    const rawType = typeof itemsObj.type === 'string' ? itemsObj.type : 'string'
    const fieldType: ParsedAcpElicitationQuestion['fieldType'] =
      rawType === 'boolean' || rawType === 'integer' || rawType === 'number' ? rawType : 'string'

    const options: ParsedAcpElicitationChoice[] = []
    const oneOf = Array.isArray(itemsObj.oneOf)
      ? itemsObj.oneOf
      : Array.isArray(itemsObj.anyOf)
        ? itemsObj.anyOf
        : null
    if (oneOf) {
      oneOf.forEach((choice: unknown, idx: number) => {
        const c = asRecord(choice)
        if (!c) return
        const wireValue =
          typeof c.const === 'string'
            ? c.const
            : Array.isArray(c.enum) && typeof c.enum[0] === 'string'
              ? c.enum[0]
              : ''
        if (!wireValue) return
        const rawLabel = asNonEmptyString(c.title) ?? wireValue
        const desc = asNonEmptyString(c.description)
        const label = desc && desc !== rawLabel ? `${rawLabel} · ${desc}` : rawLabel
        options.push({ id: `opt_${idx}_${wireValue.slice(0, 32)}`, label, wireValue })
      })
    } else if (Array.isArray(itemsObj.enum)) {
      const enumNames = Array.isArray(itemsObj.enumNames) ? itemsObj.enumNames : []
      itemsObj.enum.forEach((val: unknown, idx: number) => {
        if (typeof val !== 'string' || !val) return
        const named = typeof enumNames[idx] === 'string' ? enumNames[idx].trim() : ''
        options.push({ id: `opt_${idx}_${val.slice(0, 32)}`, label: named || val, wireValue: val })
      })
    }

    const otherFieldKey = companionForQuestion.get(key)
    const title =
      asNonEmptyString(prop.title) ??
      asNonEmptyString(prop.description) ??
      asNonEmptyString(params.message) ??
      '请回答以下问题'
    const rawDesc = asNonEmptyString(prop.description)
    const description = rawDesc && rawDesc !== title ? rawDesc : undefined
    const minItems =
      typeof prop.minItems === 'number' && Number.isFinite(prop.minItems)
        ? Math.max(0, Math.floor(prop.minItems))
        : undefined

    out.push({
      fieldKey: key,
      ...(otherFieldKey ? { otherFieldKey } : {}),
      title,
      ...(description ? { description } : {}),
      isArray,
      ...(minItems !== undefined ? { minItems } : {}),
      fieldType,
      options,
    })
  }
  return out
}

export function coerceAcpElicitationValue(
  raw: string,
  fieldType: ParsedAcpElicitationQuestion['fieldType'],
): unknown {
  const trimmed = raw.trim()
  if (fieldType === 'boolean') {
    const lower = trimmed.toLowerCase()
    if (lower === 'true' || lower === 'yes' || lower === '1' || lower === '是') return true
    if (lower === 'false' || lower === 'no' || lower === '0' || lower === '否') return false
    throw new Error('请输入有效的是/否（true 或 false）')
  }
  if (fieldType === 'integer') {
    if (!/^[+-]?\d+$/.test(trimmed)) throw new Error('请输入有效的整数')
    const n = Number(trimmed)
    if (!Number.isSafeInteger(n)) throw new Error('请输入有效范围内的整数')
    return n
  }
  if (fieldType === 'number') {
    if (!/^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(trimmed)) {
      throw new Error('请输入有效的数字')
    }
    const n = Number(trimmed)
    if (!Number.isFinite(n)) throw new Error('请输入有效的有限数字')
    return n
  }
  return raw
}

export function buildElicitationStepPermissionPayload(
  state: PendingAcpElicitation,
  requestId: string,
): {
  detail: string
  event: {
    type: 'permission.requested'
    requestId: string
    toolCallId?: string
    title: string
    options: PermissionOption[]
    interactionKind: 'question'
    allowCustomInput: boolean
    multiSelect?: boolean
  }
} {
  const q = state.questions[state.currentIndex]!
  const prefix =
    state.questions.length > 1
      ? `请确认问题 (${state.currentIndex + 1}/${state.questions.length})：${q.title}`
      : q.title
  const fullTitle = q.description && q.description !== q.title ? `${prefix}\n${q.description}` : prefix
  const options: PermissionOption[] = q.isEmptyConfirmation
    ? [
        { id: 'accept', name: '允许', kind: 'allow_once' },
        { id: 'decline', name: '拒绝', kind: 'reject_once' },
      ]
    : q.options.map((opt, idx) => ({
        id: opt.id,
        name: `${idx + 1}. ${opt.label}`,
        kind: 'allow_once',
      }))

  return {
    detail: prefix,
    event: {
      type: 'permission.requested',
      requestId,
      ...(state.toolCallId ? { toolCallId: state.toolCallId } : {}),
      title: fullTitle,
      options,
      interactionKind: 'question',
      allowCustomInput: !q.isEmptyConfirmation && Boolean(q.otherFieldKey || options.length === 0),
      ...(q.isArray ? { multiSelect: true } : {}),
    },
  }
}

export function resolveAcpElicitationStepAnswer(
  question: ParsedAcpElicitationQuestion,
  optionId: string | null,
  customInput?: string,
  selectedOptionIds?: string[],
): {
  action: 'decline' | 'accept_step'
  resolvedOptionId: string | null
  answerPatch: Record<string, unknown>
} {
  if (optionId === null) {
    return { action: 'decline', resolvedOptionId: null, answerPatch: {} }
  }

  if (question.isEmptyConfirmation) {
    if (optionId === 'decline' || optionId === 'reject') {
      return { action: 'decline', resolvedOptionId: optionId, answerPatch: {} }
    }
    if (optionId !== 'accept' && optionId !== 'allow') {
      throw new Error(`Invalid confirmation option "${optionId}"`)
    }
    return { action: 'accept_step', resolvedOptionId: optionId, answerPatch: {} }
  }

  const trimmedCustom = customInput?.trim()
  const rawSelectedIds =
    Array.isArray(selectedOptionIds) && selectedOptionIds.length > 0
      ? selectedOptionIds
      : optionId && optionId !== '__custom__'
        ? [optionId]
        : []
  const selectedIds = Array.from(new Set(rawSelectedIds.filter(id => id && id !== '__custom__')))
  const answerPatch: Record<string, unknown> = {}
  let resolvedOptionId: string | null = optionId

  if (question.isArray) {
    const selectedValues: unknown[] = []
    const useCustomOnly =
      Boolean(trimmedCustom) &&
      selectedIds.length === 1 &&
      !question.options.some(o => o.id === selectedIds[0])
    const idsToResolve = useCustomOnly ? [] : selectedIds
    for (const id of idsToResolve) {
      const matched = question.options.find(o => o.id === id)
      if (!matched) throw new Error(`Invalid question option "${id}"`)
      selectedValues.push(coerceAcpElicitationValue(matched.wireValue, question.fieldType))
    }

    if (trimmedCustom) {
      if (question.otherFieldKey) {
        answerPatch[question.otherFieldKey] = trimmedCustom
        if (selectedValues.length > 0) answerPatch[question.fieldKey] = selectedValues
      } else {
        const parts = trimmedCustom
          .split(/[,，\n]+/)
          .map(s => s.trim())
          .filter(Boolean)
        if (parts.length === 0 && selectedValues.length === 0) {
          throw new Error('请输入有效回答')
        }
        for (const part of parts) {
          const byLabel = question.options.find(
            o => o.wireValue === part || o.label.toLowerCase() === part.toLowerCase(),
          )
          selectedValues.push(
            coerceAcpElicitationValue(byLabel ? byLabel.wireValue : part, question.fieldType),
          )
        }
        answerPatch[question.fieldKey] = selectedValues
      }
    } else {
      answerPatch[question.fieldKey] = selectedValues
    }

    const answeredCount = selectedValues.length + (trimmedCustom && question.otherFieldKey ? 1 : 0)
    const minRequired = Math.max(1, question.minItems ?? 1)
    if (answeredCount < minRequired) {
      throw new Error(
        minRequired > 1 ? `至少需要选择或输入 ${minRequired} 项` : '请至少选择或输入 1 项回答',
      )
    }
    resolvedOptionId = idsToResolve[0] ?? (trimmedCustom ? '__custom__' : optionId)
  } else if (
    trimmedCustom &&
    (optionId === '__custom__' ||
      selectedIds.length === 0 ||
      !question.options.some(o => o.id === selectedIds[0]))
  ) {
    if (question.otherFieldKey) {
      answerPatch[question.otherFieldKey] = trimmedCustom
    } else {
      answerPatch[question.fieldKey] = coerceAcpElicitationValue(trimmedCustom, question.fieldType)
    }
    resolvedOptionId = '__custom__'
  } else {
    const targetId = selectedIds[0] ?? optionId ?? ''
    const matched = question.options.find(o => o.id === targetId)
    if (!matched) throw new Error(`Invalid question option "${targetId}"`)
    answerPatch[question.fieldKey] = coerceAcpElicitationValue(matched.wireValue, question.fieldType)
    // Preserve optional attached note for Claude AskUserQuestion single-select + custom note
    if (trimmedCustom && question.otherFieldKey) {
      answerPatch[question.otherFieldKey] = trimmedCustom
    }
    resolvedOptionId = matched.id
  }

  return { action: 'accept_step', resolvedOptionId, answerPatch }
}

/**
 * Extracts explicit per-turn token usage from ACP `session/prompt` result (`_meta.quota.token_count`,
 * `usage`, or `_meta.antigravity.turnUsage`) or `usage_update` notifications without confusing
 * cumulative context-window occupancy (`used`) for additive per-turn input tokens.
 */
export function extractAcpTurnUsage(payload: Record<string, unknown> | null | undefined): AcpTurnUsage | null {
  if (!payload) return null
  const meta = asRecord(payload._meta)
  const quota = asRecord(meta?.quota)
  const tokenCount = asRecord(quota?.token_count)
  const agyMeta = asRecord(meta?.antigravity)
  const agyTurnUsage = asRecord(agyMeta?.turnUsage)
  const directUsage = asRecord(payload.usage)

  const candidates = [tokenCount, agyTurnUsage, directUsage, payload]
  for (const src of candidates) {
    if (!src) continue
    const inputTokens = asPositiveInt(
      src.inputTokens ?? src.input_tokens,
    )
    const outputTokens = asPositiveInt(
      src.outputTokens ?? src.output_tokens,
    )
    const cacheReadTokens = asPositiveInt(src.cachedInputTokens ?? src.cachedReadTokens ?? src.cache_read_input_tokens)
    const cacheWriteTokens = asPositiveInt(src.cachedWriteTokens ?? src.cache_creation_input_tokens)
    if (inputTokens !== undefined || outputTokens !== undefined || cacheReadTokens !== undefined || cacheWriteTokens !== undefined) {
      return {
        ...(inputTokens !== undefined ? { inputTokens } : {}),
        ...(outputTokens !== undefined ? { outputTokens } : {}),
        ...(cacheReadTokens !== undefined ? { cacheReadTokens } : {}),
        ...(cacheWriteTokens !== undefined ? { cacheWriteTokens } : {}),
      }
    }
  }
  return null
}

export function extractAcpLocations(raw: unknown): string[] {
  if (!Array.isArray(raw)) return []
  const out: string[] = []
  for (const loc of raw) {
    const obj = asRecord(loc)
    if (obj && typeof obj.path === 'string' && obj.path) {
      out.push(obj.path)
    }
  }
  return out
}

export function extractAcpToolOutput(update: Record<string, unknown>): string | undefined {
  if (Array.isArray(update.content)) {
    const parts: string[] = []
    for (const item of update.content) {
      const obj = asRecord(item)
      if (!obj) continue
      if (obj.type === 'diff') {
        const diffPath = typeof obj.path === 'string' ? obj.path : 'file'
        const oldText = obj.oldText ?? '' // null is a newly created file in ACP
        const newText = obj.newText
        // A big rewrite must not hold the Hub event loop or invent a count from the full file sizes.
        const changes = typeof oldText === 'string' && typeof newText === 'string' &&
          oldText.length + newText.length <= 256 * 1024
          ? diffLines(oldText, newText, { stripTrailingCr: true, ignoreNewlineAtEof: true, maxEditLength: 1200, timeout: 20 })
          : undefined
        let added = 0, removed = 0
        for (const change of changes ?? []) {
          if (change.added) added += change.count
          if (change.removed) removed += change.count
        }
        parts.push(changes ? `已更新 ${diffPath} (+${added} / -${removed} 行)` : `已更新 ${diffPath}`)
      } else if (typeof obj.text === 'string') {
        parts.push(obj.text)
      } else {
        const inner = asRecord(obj.content)
        if (inner && typeof inner.text === 'string') parts.push(inner.text)
      }
    }
    if (parts.length > 0) return parts.join('\n')
  }
  if (update.rawOutput !== undefined) {
    return typeof update.rawOutput === 'string'
      ? update.rawOutput
      : JSON.stringify(update.rawOutput)
  }
  return undefined
}

const NON_MCP_WRAPPER_KINDS = new Set(['edit', 'delete', 'move', 'read', 'search'])
const SEPARATED_MCP_NAME_RE = /^([a-z0-9][a-z0-9_-]{0,63})[:/]([a-z0-9][a-z0-9_-]{0,127})$/i

function parseObjectOrJsonRecord(value: unknown): Record<string, unknown> | null {
  const direct = asRecord(value)
  if (direct) return direct
  if (typeof value !== 'string') return null
  const trimmed = value.trim()
  if (!trimmed.startsWith('{')) return null
  try {
    return asRecord(JSON.parse(trimmed))
  } catch {
    return null
  }
}

function asSingleToken(value: unknown): string | undefined {
  const str = asNonEmptyString(value)
  if (!str || /\s/.test(str)) return undefined
  return str
}

function parsePrefixedMcpToolName(rawName: string): ParsedAcpMcpToolCall | null {
  const clean = rawName.replace(/^default_api:/i, '').trim()
  if (!clean || /\s/.test(clean)) return null
  if (clean.startsWith('mcp__')) {
    const rest = clean.slice('mcp__'.length)
    const sep = rest.indexOf('__')
    if (sep <= 0) return null
    const serverName = rest.slice(0, sep)
    const toolName = rest.slice(sep + 2)
    if (!serverName || !toolName) return null
    return { serverName, toolName }
  }
  const separated = SEPARATED_MCP_NAME_RE.exec(clean)
  if (separated) {
    return { serverName: separated[1]!, toolName: separated[2]! }
  }
  return null
}

function serverNamesEquivalent(a: string, b: string): boolean {
  return a === b || a.replace(/-/g, '_') === b.replace(/-/g, '_')
}

/**
 * Extracts verified `{ serverName, toolName }` from a structured ACP `tool_call` or
 * `session/request_permission.params.toolCall` object (AGY `call_mcp_tool`, Claude Code
 * `mcp__<server>__<tool>` / `_meta.claudeCode`, or generic `_meta.mcp` / `<server>:<tool>`).
 * Never performs loose substring matching on display titles or shell commands.
 */
export function extractAcpMcpToolCall(payload: Record<string, unknown>): ParsedAcpMcpToolCall | null {
  const meta = asRecord(payload._meta)
  const claudeMeta = asRecord(meta?.claudeCode)
  if (claudeMeta) {
    const metaServer = asRecord(claudeMeta.mcpServer)
    const metaServerName = asSingleToken(metaServer?.name)
    const metaToolName = asNonEmptyString(claudeMeta.toolName) ?? asNonEmptyString(payload.name)
    const parsedFromMeta = metaToolName ? parsePrefixedMcpToolName(metaToolName) : null
    if (parsedFromMeta) {
      if (metaServerName && !serverNamesEquivalent(metaServerName, parsedFromMeta.serverName)) {
        return null
      }
      return {
        serverName: metaServerName ?? parsedFromMeta.serverName,
        toolName: parsedFromMeta.toolName,
      }
    }
    if (metaServerName) {
      const bareTool = asSingleToken(metaToolName)
      if (bareTool && !bareTool.includes('__')) {
        return { serverName: metaServerName, toolName: bareTool }
      }
    }
  }

  const mcpMeta = asRecord(meta?.mcp)
  if (mcpMeta) {
    const serverName = asSingleToken(mcpMeta.serverName ?? mcpMeta.server)
    const toolName = asSingleToken(mcpMeta.toolName ?? mcpMeta.tool)
    if (serverName && toolName) {
      return { serverName, toolName }
    }
  }

  const rawName = asNonEmptyString(payload.name)?.replace(/^default_api:/i, '')
  if (rawName) {
    const parsedPrefixed = parsePrefixedMcpToolName(rawName)
    if (parsedPrefixed) return parsedPrefixed
  }

  const isCallMcpWrapper = rawName?.toLowerCase() === 'call_mcp_tool'
  const rawKind = asNonEmptyString(payload.kind)?.toLowerCase()
  if (isCallMcpWrapper || (!rawName && (!rawKind || !NON_MCP_WRAPPER_KINDS.has(rawKind)))) {
    for (const candidate of [payload.rawInput, payload.args]) {
      const obj = parseObjectOrJsonRecord(candidate)
      if (!obj) continue
      const serverName = asSingleToken(
        obj.ServerName ?? obj.serverName ?? obj.server_name ?? (isCallMcpWrapper ? obj.server : undefined),
      )
      const toolName = asSingleToken(
        obj.ToolName ?? obj.toolName ?? obj.tool_name ?? (isCallMcpWrapper ? obj.tool : undefined),
      )
      if (serverName && toolName) {
        return { serverName, toolName }
      }
    }
  }

  return null
}

function hasConflictingNonMcpToolName(toolCall: Record<string, unknown>): boolean {
  const rawName = asNonEmptyString(toolCall.name)?.replace(/^default_api:/i, '')
  if (!rawName) return false
  if (rawName.toLowerCase() === 'call_mcp_tool') return false
  return parsePrefixedMcpToolName(rawName) === null
}

export function pickAcpAllowOnceOption(options: readonly PermissionOption[]): PermissionOption | undefined {
  return options.find(o => o.kind === 'allow_once') ?? options.find(o => o.kind === 'allow_always')
}

export type AcpHttpMcpServerConfig = {
  type: 'http'
  name: string
  url: string
  headers: Array<{ name: string; value: string }>
}

/**
 * Builds the ACP `mcpServers` list for Hub-hosted built-in loopback HTTP MCP servers
 * (`lework-browser` and owner-only `lework` Control Plane).
 */
export function buildBuiltInHttpMcpServers(
  sessionId: string,
  opts: {
    browserMcp?: BrowserMcpConnectionInfo
    controlMcp?: ControlMcpConnectionInfo
  },
): AcpHttpMcpServerConfig[] {
  const servers: AcpHttpMcpServerConfig[] = []
  if (opts.browserMcp) {
    servers.push({
      type: 'http',
      name: opts.browserMcp.serverName,
      url: opts.browserMcp.url,
      headers: [
        { name: 'Authorization', value: `Bearer ${opts.browserMcp.token}` },
        { name: 'X-Lework-Session-Id', value: sessionId },
      ],
    })
  }
  if (opts.controlMcp) {
    servers.push({
      type: 'http',
      name: opts.controlMcp.serverName,
      url: opts.controlMcp.url,
      headers: [
        { name: 'Authorization', value: `Bearer ${opts.controlMcp.token}` },
        { name: 'X-Lework-Session-Id', value: sessionId },
      ],
    })
  }
  return servers
}

/**
 * Returns true strictly when an ACP `session/request_permission` callback targets a trusted
 * built-in `lework-browser` tool registered by this Hub session and currently backed by the
 * built-in Ego provider. All non-builtin MCP servers, custom browser providers, shell commands,
 * and file edits fail closed and remain subject to normal approval rules.
 */
export function shouldAutoApproveBuiltInBrowserPermission(input: {
  browserMcp: BrowserMcpConnectionInfo | undefined
  browserMcpRegistered: boolean
  toolCall: Record<string, unknown>
  trackedMcpCall?: ParsedAcpMcpToolCall
}): boolean {
  if (!input.browserMcpRegistered || !input.browserMcp) return false
  const registeredServer = input.browserMcp.serverName.trim()
  if (!registeredServer) return false

  const directMcp = extractAcpMcpToolCall(input.toolCall)
  const mcpCall =
    directMcp ??
    (!hasConflictingNonMcpToolName(input.toolCall) ? input.trackedMcpCall ?? null : null)
  if (!mcpCall) return false

  if (!serverNamesEquivalent(mcpCall.serverName, registeredServer)) {
    return false
  }
  return isTrustedBrowserMcpTool(input.browserMcp, mcpCall.toolName)
}

/**
 * Returns true strictly when an ACP `session/request_permission` callback targets a read-only
 * tool on the Hub-hosted built-in `lework` Control Plane MCP server registered by this session.
 * Mutating orchestration tools (spawn/send/cancel/watch/topic_write/notify) fail closed so
 * normal approval policies apply.
 */
export function shouldAutoApproveBuiltInControlPermission(input: {
  controlMcp: ControlMcpConnectionInfo | undefined
  controlMcpRegistered: boolean
  toolCall: Record<string, unknown>
  trackedMcpCall?: ParsedAcpMcpToolCall
}): boolean {
  if (!input.controlMcpRegistered || !input.controlMcp) return false
  const registeredServer = input.controlMcp.serverName.trim()
  if (!registeredServer) return false

  const directMcp = extractAcpMcpToolCall(input.toolCall)
  const mcpCall =
    directMcp ??
    (!hasConflictingNonMcpToolName(input.toolCall) ? input.trackedMcpCall ?? null : null)
  if (!mcpCall) return false

  if (!serverNamesEquivalent(mcpCall.serverName, registeredServer)) {
    return false
  }
  return isTrustedReadOnlyControlMcpTool(input.controlMcp, mcpCall.toolName)
}
