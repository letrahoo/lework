import { execFile } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { promisify } from 'node:util'
import { ReasoningEffort, type EngineModelSpec, type SessionMode } from '@lework/protocol'
import { augmentedPathEnv, findExecutable } from '../../platform/index.ts'

const execFileAsync = promisify(execFile)

export function normalizeHostMode(raw: unknown, fallback: SessionMode = 'default'): SessionMode {
  if (typeof raw !== 'string') return fallback
  switch (raw.trim().toLowerCase()) {
    case 'auto':
      return 'auto'
    case 'acceptedits':
    case 'accept-edits':
    case 'auto-edit':
    case 'auto_edit':
      return 'acceptEdits'
    case 'plan':
      return 'plan'
    case 'bypasspermissions':
    case 'never':
    case 'yolo':
    case 'turbo':
    case 'always-proceed':
    case 'always_proceed':
      return 'bypassPermissions'
    case 'default':
    case 'manual':
    case 'ask':
    case 'dontask':
    case 'on-request':
    case 'request-review':
    case 'request_review':
    case 'proceed-in-sandbox':
    case 'proceed_in_sandbox':
    case 'strict':
      return 'default'
    default:
      return fallback
  }
}

export const REASONING_EFFORT_ORDER: readonly ReasoningEffort[] = ReasoningEffort.options

export function sortReasoningEfforts(efforts: Iterable<ReasoningEffort>): ReasoningEffort[] {
  const unique = new Set<ReasoningEffort>(efforts)
  return REASONING_EFFORT_ORDER.filter(level => unique.has(level))
}

export function parseHostEffort(raw: unknown): ReasoningEffort | undefined {
  if (typeof raw !== 'string') return undefined
  const value = raw.trim().toLowerCase()
  return REASONING_EFFORT_ORDER.find(level => level === value)
}

export function normalizeHostEffort(raw: unknown, fallback: ReasoningEffort = 'medium'): ReasoningEffort {
  return parseHostEffort(raw) ?? fallback
}

export function resolveClaudeEffectiveModel(
  rawModel: string | undefined,
  env?: Record<string, string>,
): string | undefined {
  const m = rawModel?.trim()
  const lower = m?.toLowerCase().replace(/\[1m\]$/i, '') ?? ''
  if (env) {
    if (env.ANTHROPIC_MODEL?.trim() && (!m || lower === 'default')) {
      return env.ANTHROPIC_MODEL.trim()
    }
    if (lower === 'opus' || lower === 'opusplan') {
      return env.ANTHROPIC_DEFAULT_OPUS_MODEL?.trim() || env.ANTHROPIC_MODEL?.trim() || m
    }
    if (lower === 'sonnet' || !m || lower === 'default') {
      return (
        env.ANTHROPIC_DEFAULT_SONNET_MODEL?.trim() ||
        env.ANTHROPIC_MODEL?.trim() ||
        env.ANTHROPIC_DEFAULT_OPUS_MODEL?.trim() ||
        m
      )
    }
    if (lower === 'haiku') {
      return (
        env.ANTHROPIC_DEFAULT_HAIKU_MODEL?.trim() ||
        env.ANTHROPIC_SMALL_FAST_MODEL?.trim() ||
        env.ANTHROPIC_MODEL?.trim() ||
        m
      )
    }
  }
  return m || undefined
}

function isRootWithoutSandbox(): boolean {
  const uid = process.geteuid?.() ?? process.getuid?.()
  return uid === 0 && !process.env.IS_SANDBOX
}

export function readClaudeLocalSettings(homeDir = os.homedir()): {
  model?: string
  rawModel?: string
  env?: Record<string, string>
  defaultMode: SessionMode
  effort: ReasoningEffort
  usesExternalAuth?: boolean
  autoModeDisabled?: boolean
  bypassPermissionsDisabled?: boolean
} {
  const settingsPath = path.join(process.env.CLAUDE_CONFIG_DIR ?? path.join(homeDir, '.claude'), 'settings.json')
  const rootBypassDisabled = isRootWithoutSandbox()
  try {
    if (fs.existsSync(settingsPath)) {
      const parsed = JSON.parse(fs.readFileSync(settingsPath, 'utf8')) as {
        model?: string
        defaultMode?: string
        disableAutoMode?: string
        effortLevel?: string
        env?: Record<string, string>
        apiKeyHelper?: unknown
        permissions?: {
          defaultMode?: string
          disableAutoMode?: string
          disableBypassPermissionsMode?: string
        }
      }
      const autoModeDisabled =
        parsed.disableAutoMode === 'disable' || parsed.permissions?.disableAutoMode === 'disable'
      const bypassPermissionsDisabled =
        rootBypassDisabled || parsed.permissions?.disableBypassPermissionsMode === 'disable'
      const rawMode = parsed.permissions?.defaultMode ?? parsed.defaultMode
      const rawModel = typeof parsed.model === 'string' && parsed.model.trim() ? parsed.model.trim() : undefined
      // Mirror Claude Code 2.1+ / claude-agent-acp: unset defaultMode starts in Auto when allowed.
      let defaultMode: SessionMode =
        typeof rawMode === 'string' && rawMode.trim()
          ? normalizeHostMode(rawMode, 'default')
          : autoModeDisabled
            ? 'default'
            : 'auto'
      if (defaultMode === 'auto' && autoModeDisabled) defaultMode = 'default'
      if (defaultMode === 'bypassPermissions' && bypassPermissionsDisabled) defaultMode = 'default'
      return {
        model: resolveClaudeEffectiveModel(rawModel, parsed.env),
        rawModel,
        env: parsed.env,
        defaultMode,
        effort: normalizeHostEffort(parsed.effortLevel, 'medium'),
        usesExternalAuth: Boolean(parsed.apiKeyHelper || parsed.env?.ANTHROPIC_BASE_URL || parsed.env?.ANTHROPIC_AUTH_TOKEN || parsed.env?.ANTHROPIC_API_KEY),
        autoModeDisabled,
        bypassPermissionsDisabled,
      }
    }
  } catch {
    // ignore
  }
  return {
    defaultMode: 'auto',
    effort: 'medium',
    autoModeDisabled: false,
    bypassPermissionsDisabled: rootBypassDisabled,
  }
}

export function readCodexLocalSettings(
  homeDir = os.homedir(),
  models: EngineModelSpec[] = [],
  fallbackMode: 'auto' | 'autoReview' = 'auto',
): {
  usesExternalProvider?: boolean
  model?: string
  defaultMode: SessionMode
  effort: ReasoningEffort
} {
  const tomlPath = path.join(process.env.CODEX_HOME ?? path.join(homeDir, '.codex'), 'config.toml')
  try {
    if (fs.statSync(tomlPath, { throwIfNoEntry: false })) {
      const raw = fs.readFileSync(tomlPath, 'utf8')
      // Only root-level keys describe the default profile.
      const rootSettings = raw.split(/^\s*\[/m, 1)[0] ?? ''
      const model = rootSettings.match(/^\s*model\s*=\s*["']([^"']+)["']/m)?.[1]?.trim() || undefined
      const spec = model ? models.find(m => m.id === model) : models[0]
      const effortMatch = rootSettings.match(/^\s*model_reasoning_effort\s*=\s*["']([^"']+)["']/m)
      const configured = parseHostEffort(effortMatch?.[1])
      const sandbox = rootSettings.match(/^\s*["']?sandbox_mode["']?\s*=\s*["']([^"']+)["']/m)?.[1]
      const policy = rootSettings.match(/^\s*["']?approval_policy["']?\s*=\s*["']([^"']+)["']/m)?.[1]
      // A granular policy may be an inline table, a dotted key or a separate section.
      const hasPolicy = /^\s*["']?approval_policy["']?\s*[=.]/m.test(rootSettings)
        || /^\s*\[\s*["']?approval_policy["']?\s*[.\]]/m.test(raw)
      const reviewer = rootSettings.match(/^\s*["']?approvals_reviewer["']?\s*=\s*["']([^"']+)["']/m)?.[1]
      // Only an explicit Lework session selection can opt into full access.
      let defaultMode: SessionMode = 'auto'
      if (policy === 'never') {
        defaultMode = sandbox === 'workspace-write' || sandbox === 'danger-full-access' ? 'bypassPermissions' : 'plan'
      } else if (sandbox === 'read-only') {
        defaultMode = 'default'
      } else if (reviewer === 'auto_review') {
        defaultMode = 'autoReview'
      } else if (!reviewer && (!hasPolicy || policy === 'on-request')) {
        defaultMode = fallbackMode
      }
      return {
        usesExternalProvider: /^\s*(?:model_provider|profile)\s*=/m.test(rootSettings),
        model,
        defaultMode,
        effort: configured && (!spec?.efforts?.length || spec.efforts.includes(configured))
          ? configured
          : spec?.defaultEffort ?? 'medium',
      }
    }
  } catch {
    // An unreadable config may contain an explicit human reviewer.
    return { defaultMode: 'auto', effort: models[0]?.defaultEffort ?? 'medium' }
  }
  return { defaultMode: fallbackMode, effort: models[0]?.defaultEffort ?? 'medium' }
}

const ASTRA_63_EFFORTS: ReasoningEffort[] = ['low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent']

export function codexModelReasoning(
  id: string,
  fallback: ReasoningEffort[],
  levels?: unknown,
  defaultLevel?: unknown,
): Pick<EngineModelSpec, 'efforts' | 'defaultEffort'> {
  const known: ReasoningEffort[] = []
  if (Array.isArray(levels)) {
    for (const item of levels) {
      const level = parseHostEffort(typeof item === 'string' ? item : item?.effort)
      if (level) known.push(level)
    }
  }
  // A freshly configured native model may precede the CLI's first cache refresh.
  const astra = id === 'gpt-6.3-astra'
  const missingLevels = !Array.isArray(levels) || !levels.length
  const defaults = astra && missingLevels ? ASTRA_63_EFFORTS : fallback
  const efforts = sortReasoningEfforts(known.length ? known : defaults)
  const preferred = parseHostEffort(defaultLevel) ?? (astra ? 'medium' : 'high')
  const defaultEffort = efforts.includes(preferred) ? preferred
    : efforts.includes('medium') ? 'medium' : efforts[0]
  return { efforts, defaultEffort }
}

export function readCodexModelsCache(homeDir: string, efforts: ReasoningEffort[]): EngineModelSpec[] {
  const p = path.join(process.env.CODEX_HOME ?? path.join(homeDir, '.codex'), 'models_cache.json')
  if (!fs.existsSync(p)) return []
  try {
    const data = JSON.parse(fs.readFileSync(p, 'utf8')) as {
      models?: Array<{
        slug?: string; id?: string; display_name?: string
        supported_reasoning_levels?: unknown
        default_reasoning_level?: unknown
      }>
    }
    const out: EngineModelSpec[] = []
    for (const m of (data.models ?? []).slice(0, 15)) {
      const id = m?.slug ?? m?.id
      if (typeof id !== 'string' || !id) continue
      out.push({
        id,
        name: m.display_name ?? id,
        providerId: 'sub_codex',
        ...codexModelReasoning(id, efforts, m.supported_reasoning_levels, m.default_reasoning_level),
      })
    }
    return out
  } catch {
    return []
  }
}

let cachedAgyCatalog: EngineModelSpec[] | null = null

export function getCachedAgyCatalog(): EngineModelSpec[] | undefined {
  return cachedAgyCatalog ?? undefined
}

export function setCachedAgyCatalog(models: EngineModelSpec[] | null): void {
  cachedAgyCatalog = models
}

let cachedClaudeCatalog: EngineModelSpec[] | null = null

export function getCachedClaudeCatalog(): EngineModelSpec[] | undefined {
  return cachedClaudeCatalog ?? undefined
}

export function setCachedClaudeCatalog(models: EngineModelSpec[] | null): void {
  cachedClaudeCatalog = models
}

let cachedDshCatalog: EngineModelSpec[] | null = null

export function getCachedDshCatalog(): EngineModelSpec[] | undefined {
  return cachedDshCatalog ?? undefined
}

export function setCachedDshCatalog(models: EngineModelSpec[] | null): void {
  cachedDshCatalog = models
}

let cachedPiCatalog: EngineModelSpec[] | null = null

export function getCachedPiCatalog(): EngineModelSpec[] | undefined {
  return cachedPiCatalog ?? undefined
}

export function setCachedPiCatalog(models: EngineModelSpec[] | null): void {
  cachedPiCatalog = models
}

export function parseAgyModelsCliOutput(stdout: string): EngineModelSpec[] {
  const grouped = new Map<
    string,
    { name: string; efforts: Set<ReasoningEffort>; firstEffort?: ReasoningEffort }
  >()
  for (const line of stdout.split(/\r?\n/)) {
    const match = line.match(/^([A-Za-z0-9_.-]{1,128})\t([^\t]{1,256})$/)
    if (!match) continue
    const wireId = match[1]!
    const rawLabel = match[2]!
    const suffixMatch = wireId.match(/-(low|medium|high|xhigh|max|ultra|persistent)$/)
    const effort = suffixMatch?.[1] as ReasoningEffort | undefined
    const baseId = effort ? wireId.slice(0, -(effort.length + 1)) : wireId
    const cleanName = rawLabel.replace(/\s*\((Low|Medium|High|XHigh|Max|Ultra|Persistent)\)\s*$/i, '').trim()
    const item = grouped.get(baseId) ?? {
      name: cleanName,
      efforts: new Set<ReasoningEffort>(),
      firstEffort: undefined,
    }
    if (effort) {
      if (!item.firstEffort) item.firstEffort = effort
      item.efforts.add(effort)
    }
    grouped.set(baseId, item)
  }
  return [...grouped.entries()].map(([id, info]) => {
    const efforts = sortReasoningEfforts(info.efforts)
    return {
      id,
      name: info.name,
      providerId: 'sub_agy',
      efforts: efforts.length > 0 ? efforts : undefined,
      defaultEffort: efforts.includes('high') ? 'high' : (info.firstEffort ?? efforts[0]),
    }
  })
}

export async function loadAgyModelsFromCli(): Promise<EngineModelSpec[]> {
  const bin = findExecutable('agy')
  if (!bin) return []
  try {
    const { stdout } = await execFileAsync(bin, ['models'], {
      env: augmentedPathEnv(),
      timeout: 12_000,
      maxBuffer: 512 * 1024,
      encoding: 'utf8',
    })
    const specs = parseAgyModelsCliOutput(stdout)
    if (specs.length > 0) {
      cachedAgyCatalog = specs
      return specs
    }
    return []
  } catch {
    return []
  }
}

export function resolveAgyWireModel(
  rawModel: string | undefined,
  requestedEffort?: ReasoningEffort,
  catalog?: EngineModelSpec[],
): { wireModel?: string; wireEffort?: ReasoningEffort } {
  const trimmed = rawModel?.trim()
  if (!trimmed) {
    return { wireModel: undefined, wireEffort: requestedEffort }
  }

  const effectiveCatalog = catalog ?? cachedAgyCatalog ?? undefined
  const parsed = parseAgyModelString(trimmed, effectiveCatalog)
  const baseId = parsed.modelId ?? trimmed
  const effectiveRequestEffort = requestedEffort ?? parsed.effort

  if (effectiveCatalog && effectiveCatalog.length > 0) {
    const spec = effectiveCatalog.find(m => m.id.toLowerCase() === baseId.toLowerCase())
    if (spec) {
      if (!spec.efforts || spec.efforts.length === 0) {
        return { wireModel: spec.id, wireEffort: undefined }
      }
      const chosenEffort =
        effectiveRequestEffort && spec.efforts.includes(effectiveRequestEffort)
          ? effectiveRequestEffort
          : spec.defaultEffort && spec.efforts.includes(spec.defaultEffort)
            ? spec.defaultEffort
            : spec.efforts[0]!
      return {
        wireModel: `${spec.id}-${chosenEffort}`,
        wireEffort: chosenEffort,
      }
    }
  }

  const noEffortSuffix =
    baseId.includes('orchestrator') ||
    baseId.startsWith('gpt-oss') ||
    baseId.includes('@') ||
    /^claude-haiku/i.test(baseId)
  if (noEffortSuffix) {
    return { wireModel: baseId, wireEffort: undefined }
  }
  if (effectiveRequestEffort) {
    return {
      wireModel: `${baseId}-${effectiveRequestEffort}`,
      wireEffort: effectiveRequestEffort,
    }
  }
  return { wireModel: baseId, wireEffort: undefined }
}

export function parseAgyModelString(
  raw: string | undefined,
  catalog?: EngineModelSpec[],
): { modelId?: string; effort?: ReasoningEffort } {
  const trimmed = raw?.trim()
  if (!trimmed || trimmed.toLowerCase() === 'none') return {}

  let effort: ReasoningEffort | undefined
  let base = trimmed

  const parenMatch = base.match(/\s*\((low|medium|high|xhigh|max|ultra|persistent)\)\s*$/i)
  if (parenMatch?.[1]) {
    effort = parenMatch[1].toLowerCase() as ReasoningEffort
    base = base.slice(0, parenMatch.index).trim()
  } else {
    const suffixMatch = base.match(/-(low|medium|high|xhigh|max|ultra|persistent)$/i)
    if (suffixMatch?.[1]) {
      effort = suffixMatch[1].toLowerCase() as ReasoningEffort
      base = base.slice(0, -(suffixMatch[1].length + 1)).trim()
    }
  }

  if (catalog && catalog.length > 0) {
    const lowerBase = base.toLowerCase()
    const normKey = lowerBase.replace(/[\s.]+/g, '-')
    const exact = catalog.find(
      m =>
        m.id.toLowerCase() === lowerBase ||
        m.name.toLowerCase() === lowerBase ||
        m.id.toLowerCase().replace(/\./g, '-') === normKey,
    )
    if (exact) {
      return { modelId: exact.id, effort }
    }
  }

  const lower = base.toLowerCase()
  if (lower === 'orchestrator (carbon)' || lower === 'orchestrator') {
    return { modelId: 'gemini-pro-orchestrator', effort }
  }
  if (lower === 'orchestrator (neon)') {
    return { modelId: 'gemini-pro-orchestrator-neon', effort }
  }
  if (lower === 'orchestrator (argon)') {
    return { modelId: 'gemini-pro-orchestrator-argon', effort }
  }

  // Convert human-readable label (e.g. "Gemini 4 Carbon", "Claude Opus 5.5", "Gemini 3.8 Flash") to AGY wire ID
  let slug = lower.replace(/\s+/g, '-')
  slug = slug.replace(/^claude-(opus|sonnet|haiku)-(\d+)\.(\d+)$/, 'claude-$1-$2-$3')
  return { modelId: slug || undefined, effort }
}

function normalizeAgyPresetMode(raw: unknown, fallback: SessionMode = 'auto'): SessionMode {
  if (typeof raw !== 'string') return fallback
  const trimmed = raw.trim()
  // AGY CLI 1.6+ saves `"agentMode": ""` when the user explicitly selects Default (Request review).
  if (trimmed === '') return 'default'
  const normalized = normalizeHostMode(trimmed, fallback)
  switch (normalized) {
    case 'auto':
      return 'auto'
    case 'bypassPermissions':
      return 'bypassPermissions'
    case 'default':
    case 'acceptEdits':
    case 'plan':
      return 'default'
    default:
      return fallback
  }
}

export function readAgyLocalSettings(
  homeDir = os.homedir(),
  catalog?: EngineModelSpec[],
): {
  model?: string
  effort: ReasoningEffort
  defaultMode: SessionMode
} {
  const settingsPath = path.join(homeDir, '.gemini', 'antigravity-cli', 'settings.json')
  try {
    if (fs.existsSync(settingsPath)) {
      const parsed = JSON.parse(fs.readFileSync(settingsPath, 'utf8')) as {
        model?: string
        agentMode?: string
        toolPermission?: string
        permissionPreset?: string
        permissions?: { defaultMode?: string }
      }
      const resolved = parseAgyModelString(parsed.model, catalog)
      const toolPerm = typeof parsed.toolPermission === 'string' ? parsed.toolPermission.trim().toLowerCase() : ''
      let defaultMode: SessionMode = 'auto'
      if (toolPerm === 'strict') {
        defaultMode = 'default'
      } else if (typeof parsed.agentMode === 'string') {
        defaultMode = normalizeAgyPresetMode(parsed.agentMode, 'auto')
      } else if (typeof parsed.permissionPreset === 'string') {
        defaultMode = normalizeAgyPresetMode(parsed.permissionPreset, 'auto')
      } else if (typeof parsed.permissions?.defaultMode === 'string') {
        defaultMode = normalizeAgyPresetMode(parsed.permissions.defaultMode, 'auto')
      }
      return {
        model: resolved.modelId,
        effort: resolved.effort ?? 'high',
        defaultMode,
      }
    }
  } catch {
    // ignore
  }
  return { effort: 'high', defaultMode: 'auto' }
}
