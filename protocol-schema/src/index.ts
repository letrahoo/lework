/**
 * lework · App ⇄ Hub protocol (v1, M0 subset).
 *
 * Source of truth for the wire contract. Kotlin models in `app/shared` mirror
 * these definitions and are verified against `fixtures/*.json` on both sides.
 *
 * Transport: JSON-RPC 2.0 over a single WebSocket (`/v1/ws`).
 * Server→client push uses JSON-RPC notifications (no `id`).
 */
import { z } from 'zod'

export const PROTOCOL_VERSION = 1

// ---------------------------------------------------------------------------
// JSON-RPC envelope
// ---------------------------------------------------------------------------

export const RpcId = z.union([z.string().max(128), z.number().int()])
export type RpcId = z.infer<typeof RpcId>

export const RpcRequest = z.object({
  jsonrpc: z.literal('2.0'),
  id: RpcId,
  method: z.string().min(1).max(64),
  params: z.unknown().optional(),
})
export type RpcRequest = z.infer<typeof RpcRequest>

export const RpcErrorObject = z.object({
  code: z.number().int(),
  message: z.string(),
  data: z.unknown().optional(),
})
export type RpcErrorObject = z.infer<typeof RpcErrorObject>

export const RpcResponse = z.object({
  jsonrpc: z.literal('2.0'),
  id: RpcId.nullable(),
  result: z.unknown().optional(),
  error: RpcErrorObject.optional(),
})
export type RpcResponse = z.infer<typeof RpcResponse>

export const RpcNotification = z.object({
  jsonrpc: z.literal('2.0'),
  method: z.string(),
  params: z.unknown().optional(),
})
export type RpcNotification = z.infer<typeof RpcNotification>

/** Standard JSON-RPC codes plus application range (-32000..-32099). */
export const ErrorCode = {
  ParseError: -32700,
  InvalidRequest: -32600,
  MethodNotFound: -32601,
  InvalidParams: -32602,
  Internal: -32603,
  Unauthorized: -32001,
  NotFound: -32002,
  Conflict: -32003,
  EngineUnavailable: -32010,
  EngineError: -32011,
  PathNotAllowed: -32020,
  VersionMismatch: -32030,
} as const

// ---------------------------------------------------------------------------
// Domain models
// ---------------------------------------------------------------------------

export const HubRole = z.enum(['master', 'slave', 'standalone'])
export type HubRole = z.infer<typeof HubRole>

export const HubInfo = z.object({
  id: z.string(),
  name: z.string(),
  role: HubRole,
  platform: z.enum(['darwin', 'linux', 'win32', 'other']),
  version: z.string(),
})
export type HubInfo = z.infer<typeof HubInfo>

export const SlaveInfo = z.object({
  id: z.string(),
  name: z.string(),
  platform: z.enum(['darwin', 'linux', 'win32', 'other']),
  online: z.boolean(),
  engines: z.array(z.string()),
  lastSeenAt: z.number().int(),
})
export type SlaveInfo = z.infer<typeof SlaveInfo>

export const ConnectedClientInfo = z.object({
  id: z.string(),
  name: z.string(),
  platform: z.string(),
  version: z.string(),
  protocolVersion: z.number().int(),
  channel: z.string(),
  remoteAddress: z.string().optional(),
  connectedAt: z.number().int(),
  lastActiveAt: z.number().int(),
  subscribedSessionCount: z.number().int().nonnegative().optional(),
})
export type ConnectedClientInfo = z.infer<typeof ConnectedClientInfo>

export const ProviderType = z.enum(['subscription', 'endpoint'])
export const ProviderAdapterKind = z.enum(['cpa', 'generic'])
export type ProviderAdapterKind = z.infer<typeof ProviderAdapterKind>
export const WireApi = z.enum(['openai-chat', 'openai-responses', 'anthropic-messages', 'gemini'])
export type WireApi = z.infer<typeof WireApi>
export const ProviderAuthStatus = z.enum(['authenticated', 'required', 'unknown'])

export const ProviderInfo = z.object({
  id: z.string(),
  name: z.string(),
  type: ProviderType,
  adapter: ProviderAdapterKind.optional(),
  baseUrl: z.string().optional(),
  wireApi: WireApi.optional(),
  wireApis: z.array(WireApi).optional(),
  enabledEngines: z.array(z.string()).optional(),
  enabled: z.boolean().optional(),
  builtIn: z.boolean().optional(),
  hasApiKey: z.boolean().optional(),
  apiKeyEnv: z.string().optional(),
  manualModels: z.array(z.string()).optional(),
  selectedModels: z.array(z.string()).optional(),
  healthy: z.boolean(),
  authStatus: ProviderAuthStatus.optional(),
  latencyMs: z.number().int().nonnegative().optional(),
  error: z.string().optional(),
  models: z.array(z.string()),
})
export type ProviderInfo = z.infer<typeof ProviderInfo>

export const ProviderConfigInput = z.object({
  id: z.string().min(1).max(64).optional(),
  name: z.string().min(1).max(48),
  adapter: ProviderAdapterKind.optional(),
  baseUrl: z.string().min(1).max(512),
  apiKey: z.string().max(512).optional(),
  clearApiKey: z.boolean().optional(),
  apiKeyEnv: z.string().max(128).optional(),
  wireApis: z.array(WireApi).min(1).max(4).optional(),
  enabledEngines: z.array(z.string().min(1).max(32)).max(16).optional(),
  enabled: z.boolean().optional(),
  manualModels: z.array(z.string().min(1).max(160)).max(80).optional(),
  selectedModels: z.array(z.string().min(1).max(160)).max(120).optional(),
})
export type ProviderConfigInput = z.infer<typeof ProviderConfigInput>

export const SessionMode = z.enum([
  'default',
  'acceptEdits',
  'plan',
  'auto',
  'autoReview',
  'fullAccess',
  'bypassPermissions',
])
export type SessionMode = z.infer<typeof SessionMode>

// Declaration order is also the picker order in the Hub and generated clients.
export const ReasoningEffort = z.enum(['off', 'minimal', 'low', 'medium', 'high', 'xhigh', 'max', 'ultra', 'persistent'])
export type ReasoningEffort = z.infer<typeof ReasoningEffort>

export const EngineModelSpec = z.object({
  id: z.string(),
  name: z.string(),
  providerId: z.string().optional(),
  providerName: z.string().optional(),
  efforts: z.array(ReasoningEffort).optional(),
  defaultEffort: ReasoningEffort.optional(),
})
export type EngineModelSpec = z.infer<typeof EngineModelSpec>

export const ProfileInfo = z.object({
  id: z.string(),
  name: z.string(),
  slaveId: z.string().optional(),
  engineId: z.string(),
  providerId: z.string().optional(),
  modelId: z.string().optional(),
  mode: SessionMode,
  defaultCwd: z.string().optional(),
})
export type ProfileInfo = z.infer<typeof ProfileInfo>

export const EngineKind = z.enum(['cli', 'service', 'server', 'embedded'])

export const EngineStatus = z.object({
  installed: z.boolean(),
  ready: z.boolean(),
  authStatus: z.enum(['authenticated', 'required', 'unknown']).optional(),
  version: z.string().optional(),
  detail: z.string().optional(),
})
export type EngineStatus = z.infer<typeof EngineStatus>

export const EngineCapabilities = z.object({
  permissions: z.boolean(),
  images: z.boolean(),
  modelSwitch: z.boolean(),
  modes: z.boolean(),
  history: z.boolean(),
  cancel: z.boolean(),
  requiresWorkspace: z.boolean().optional(),
  compact: z.boolean().optional(),
  fork: z.boolean().optional(),
  steer: z.boolean().optional(),
})
export type EngineCapabilities = z.infer<typeof EngineCapabilities>

// ---------------------------------------------------------------------------
// Hub Plugin & Role-Based Capability models (`hub.plugins.v1`)
// ---------------------------------------------------------------------------

export const HUB_PLUGINS_CAPABILITY = 'hub.plugins.v1'

export const ViewerRole = z.enum(['owner', 'family_member', 'member', 'viewer'])
export type ViewerRole = z.infer<typeof ViewerRole>

export const HubBrand = z.object({
  title: z.string().min(1).max(48),
  badge: z.string().max(24).optional(),
})
export type HubBrand = z.infer<typeof HubBrand>

export const GrantOption = z.object({
  id: z.string().min(1).max(128),
  label: z.string().min(1).max(120),
  description: z.string().max(240).optional(),
})
export type GrantOption = z.infer<typeof GrantOption>

export const GrantSpec = z.object({
  id: z.string().min(1).max(64),
  label: z.string().min(1).max(48),
  description: z.string().max(240).optional(),
  defaultEnabled: z.boolean().optional(),
  ownerOnly: z.boolean().optional(),
  options: z.array(GrantOption).max(50).optional(),
  maxSelections: z.number().int().min(1).max(20).optional(),
})
export type GrantSpec = z.infer<typeof GrantSpec>

export const PortalChannel = z.enum(['direct', 'tailnet', 'customtab'])
export type PortalChannel = z.infer<typeof PortalChannel>

export const PortalHealthState = z.enum(['online', 'offline', 'unknown'])
export type PortalHealthState = z.infer<typeof PortalHealthState>

const RelativeApiPath = z
  .string()
  .min(1)
  .max(256)
  .regex(/^(?:\/[A-Za-z0-9_-]+)+$/)

export const PortalHealthArchiveGroup = z.object({
  id: z.string().min(1).max(64),
  label: z.string().min(1).max(64),
  metrics: z.array(z.string().min(1).max(96)).min(1).max(128),
  defaultEnabled: z.boolean().optional(),
})
export type PortalHealthArchiveGroup = z.infer<typeof PortalHealthArchiveGroup>

export const PortalHealthArchiveSpec = z.object({
  /** Same-origin relative paths pinned to the portal's HTTPS origin (no redirects). */
  sessionPath: RelativeApiPath,
  missingPath: RelativeApiPath,
  ingestPath: RelativeApiPath,
  /** Metric groups offered on the native consent sheet (platform metric keys, e.g. "StepCount"). */
  groups: z.array(PortalHealthArchiveGroup).min(1).max(24),
  /** Fixed UTC offset in minutes used for manual date-range partitioning (defaults to 0 / UTC). */
  utcOffsetMinutes: z.number().int().min(-720).max(840).optional(),
  /** Optional display label for the partitioning timezone (e.g. "UTC+08:00"). */
  timeZoneLabel: z.string().min(1).max(48).optional(),
  /**
   * Optional per-metric day-start offset from local midnight in minutes (-720..720).
   * Example: -720 starts the day at 12:00 on the previous calendar day.
   */
  dayStartOffsetMinutesByKind: z
    .record(z.string().min(1).max(96), z.number().int().min(-720).max(720))
    .optional(),
  /** Optional note describing custom day-boundary rules in manual date mode. */
  dayBoundaryNote: z.string().min(1).max(240).optional(),
  /** Optional button label shown in the native portal toolbar. */
  actionTitle: z.string().min(1).max(48).optional(),
  /** Optional purpose description shown alongside the host-verified target origin. */
  purpose: z.string().min(1).max(400).optional(),
})
export type PortalHealthArchiveSpec = z.infer<typeof PortalHealthArchiveSpec>

export const PortalItem = z.object({
  id: z.string().min(1).max(64),
  title: z.string().min(1).max(80),
  subtitle: z.string().max(160).optional(),
  url: z.string().min(1).max(1024),
  category: z.string().max(48).optional(),
  /** Optional standard icon token (e.g. "wallet", "heart", "idea", "photo", "document", "chart", "tune", "router", "map", "globe"). */
  icon: z.string().min(1).max(32).optional(),
  channel: PortalChannel.optional(),
  requireBiometric: z.boolean().optional(),
  health: PortalHealthState.optional(),
  statusDetail: z.string().max(160).optional(),
  roles: z.array(ViewerRole).max(8).optional(),
  companionHosts: z.array(z.string().min(1).max(253)).max(8).optional(),
  tailnetDialHost: z.string().min(1).max(253).optional(),
  embeddedOnly: z.boolean().optional(),
  healthArchive: PortalHealthArchiveSpec.optional(),
})
export type PortalItem = z.infer<typeof PortalItem>

export const QuickActionFieldKind = z.enum(['text', 'textarea', 'select'])
export type QuickActionFieldKind = z.infer<typeof QuickActionFieldKind>

export const QuickActionFieldOption = z.object({
  value: z.string().min(1).max(64),
  label: z.string().min(1).max(64),
})
export type QuickActionFieldOption = z.infer<typeof QuickActionFieldOption>

export const QuickActionField = z.object({
  id: z.string().min(1).max(64),
  label: z.string().min(1).max(64),
  kind: QuickActionFieldKind,
  placeholder: z.string().max(160).optional(),
  required: z.boolean().optional(),
  defaultValue: z.string().max(4000).optional(),
  options: z.array(QuickActionFieldOption).max(20).optional(),
})
export type QuickActionField = z.infer<typeof QuickActionField>

export const QuickActionSpec = z.object({
  id: z.string().min(1).max(64),
  title: z.string().min(1).max(64),
  description: z.string().max(240).optional(),
  submitLabel: z.string().max(32).optional(),
  /** Optional standard icon token (e.g. "edit", "sync", "note", "bolt", "heart", "add", "search", "send", "check"). */
  icon: z.string().min(1).max(32).optional(),
  /** Optional client RPC timeout in milliseconds (clamped to 1_000..300_000). */
  timeoutMs: z.number().int().min(1_000).max(300_000).optional(),
  fields: z.array(QuickActionField).min(1).max(12),
  roles: z.array(ViewerRole).max(8).optional(),
})
export type QuickActionSpec = z.infer<typeof QuickActionSpec>

export const PortalListParams = z.object({
  refreshHealth: z.boolean().optional(),
})
export type PortalListParams = z.infer<typeof PortalListParams>

export const PortalListResult = z.object({
  portals: z.array(PortalItem),
})
export type PortalListResult = z.infer<typeof PortalListResult>

export const QuickActionInvokeParams = z.object({
  actionId: z.string().min(1).max(64),
  values: z.record(z.string().min(1).max(64), z.string().max(20_000)),
})
export type QuickActionInvokeParams = z.infer<typeof QuickActionInvokeParams>

export const QuickActionInvokeResult = z.object({
  ok: z.boolean(),
  message: z.string(),
  url: z.string().max(1024).optional(),
  portalId: z.string().min(1).max(128).optional(),
  // Only simple path segments within a portal already visible to this viewer.
  portalPath: z.string().max(512).regex(/^(?:\/[A-Za-z0-9_-]+)+$/).optional(),
  /** Optional primary button label shown in the receipt dialog when a portal is resolved. */
  actionLabel: z.string().min(1).max(32).optional(),
})
export type QuickActionInvokeResult = z.infer<typeof QuickActionInvokeResult>

export const SlashCommandSource = z.enum(['builtin', 'skill', 'workflow', 'local'])
export type SlashCommandSource = z.infer<typeof SlashCommandSource>

export const SlashCommandInfo = z.object({
  name: z.string().min(1).max(128),
  description: z.string().max(400),
  inputHint: z.string().max(160).optional(),
  source: SlashCommandSource.optional(),
})
export type SlashCommandInfo = z.infer<typeof SlashCommandInfo>

export const EngineInfo = z.object({
  id: z.string(),
  displayName: z.string(),
  kind: EngineKind,
  status: EngineStatus,
  capabilities: EngineCapabilities,
  models: z.array(EngineModelSpec).optional(),
  defaultModel: z.string().optional(),
  defaultMode: SessionMode.optional(),
  defaultEffort: ReasoningEffort.optional(),
  supportedModes: z.array(SessionMode).optional(),
  slashCommands: z.array(SlashCommandInfo).optional(),
  grantSpecs: z.array(GrantSpec).max(24).optional(),
  /** True when this engine adapter was registered by a Hub plugin rather than built into the host. */
  isPlugin: z.boolean().optional(),
  /**
   * Optional underlying engine family (e.g. `'codex'`, `'agy'`, `'claude'`, `'pi'`, `'dsh'`)
   * so plugin or isolated engine wrappers inherit native mode presets, labels, icons,
   * next-turn mode semantics, and fallback slash commands without hardcoding plugin IDs.
   */
  engineFamily: z.string().min(1).max(32).optional(),
})
export type EngineInfo = z.infer<typeof EngineInfo>

export const Workspace = z.object({
  id: z.string(),
  name: z.string(),
  path: z.string(),
  pinned: z.boolean().optional(),
  isGitRepo: z.boolean().optional(),
})
export type Workspace = z.infer<typeof Workspace>

export const HostDirEntry = z.object({
  name: z.string(),
  path: z.string(),
  isGitRepo: z.boolean().optional(),
})
export type HostDirEntry = z.infer<typeof HostDirEntry>

export const HostDirBrowseResult = z.object({
  path: z.string(),
  parentPath: z.string().optional(),
  homePath: z.string(),
  isGitRepo: z.boolean().optional(),
  quickPaths: z.array(HostDirEntry).optional(),
  entries: z.array(HostDirEntry),
  canCreateDirectory: z.boolean().optional(),
})
export type HostDirBrowseResult = z.infer<typeof HostDirBrowseResult>

const FsMkdirParams = z.object({
  parentPath: z.string().min(1).max(4096),
  name: z.string().min(1).max(120),
})

export const FsEntry = z.object({
  name: z.string(),
  path: z.string(),
  isDirectory: z.boolean(),
  size: z.number().int(),
})
export type FsEntry = z.infer<typeof FsEntry>

export const CheckpointInfo = z.object({
  id: z.string(),
  sessionId: z.string(),
  label: z.string(),
  commitSha: z.string(),
  createdAt: z.number().int(),
})
export type CheckpointInfo = z.infer<typeof CheckpointInfo>

export const SessionState = z.enum(['idle', 'running', 'waiting_permission', 'error', 'closed'])
export type SessionState = z.infer<typeof SessionState>

export const ModelOption = z.object({ id: z.string(), name: z.string() })
export type ModelOption = z.infer<typeof ModelOption>

export const SessionWorktreeInfo = z.object({
  baseRepoPath: z.string(),
  worktreePath: z.string(),
  branch: z.string(),
  baseBranch: z.string().optional(),
  baseCommitSha: z.string().optional(),
  cleanedUp: z.boolean().optional(),
})
export type SessionWorktreeInfo = z.infer<typeof SessionWorktreeInfo>

export const SubagentSummary = z.object({
  id: z.string(),
  title: z.string(),
  role: z.string().optional(),
  state: SessionState,
  statusText: z.string().optional(),
  createdAt: z.number().int().optional(),
  updatedAt: z.number().int(),
  workspace: z.string().optional(),
  parentId: z.string().optional(),
  depth: z.number().int().nonnegative().optional(),
  stepsDone: z.number().int().nonnegative().optional(),
  stepsTotal: z.number().int().nonnegative().optional(),
  // Only the live handle grants this for the current delegation; never infer it from state.
  stopToken: z.string().min(1).max(128).optional(),
})
export type SubagentSummary = z.infer<typeof SubagentSummary>

export const AutomationSessionRef = z.object({
  automationId: z.string(),
  automationName: z.string(),
  runId: z.string(),
})
export type AutomationSessionRef = z.infer<typeof AutomationSessionRef>

export const SESSION_MEMORY_FORK_CAPABILITY = 'feature.session-memory-fork.v1'
export const SESSION_CURSOR_FORK_CAPABILITY = 'feature.session-cursor-fork.v1'

export const SessionForkStrategy = z.enum(['memory', 'native'])
export type SessionForkStrategy = z.infer<typeof SessionForkStrategy>

export const SessionForkMemorySource = z.enum(['llm', 'structured'])
export type SessionForkMemorySource = z.infer<typeof SessionForkMemorySource>

export const SessionForkOrigin = z.object({
  parentSessionId: z.string(),
  parentTitle: z.string().optional(),
  parentEngineId: z.string().optional(),
  strategy: SessionForkStrategy,
  focus: z.string().optional(),
  compressedAt: z.number().int().optional(),
})
export type SessionForkOrigin = z.infer<typeof SessionForkOrigin>

export const SessionForkPreviewParams = z.object({
  sessionId: z.string().min(1).max(256),
  focus: z.string().max(2000).optional(),
})
export type SessionForkPreviewParams = z.infer<typeof SessionForkPreviewParams>

export const SessionForkPreviewResult = z.object({
  sessionId: z.string(),
  sourceTitle: z.string(),
  sourceEngineId: z.string(),
  suggestedTitle: z.string(),
  memory: z.string(),
  source: SessionForkMemorySource,
  modelLabel: z.string().optional(),
  sourceMessageCount: z.number().int().nonnegative(),
  sourceCharCount: z.number().int().nonnegative(),
  compressedCharCount: z.number().int().nonnegative(),
  touchedFiles: z.array(z.string()),
  nativeForkSupported: z.boolean(),
})
export type SessionForkPreviewResult = z.infer<typeof SessionForkPreviewResult>

export const SessionForkParams = z.object({
  sessionId: z.string().min(1).max(256),
  title: z.string().max(200).optional(),
  strategy: SessionForkStrategy.optional(),
  memory: z.string().max(32_000).optional(),
  focus: z.string().max(2000).optional(),
  engineId: z.string().min(1).max(64).optional(),
  providerId: z.string().max(64).optional(),
  modelId: z.string().max(160).optional(),
  reasoningEffort: ReasoningEffort.optional(),
  mode: SessionMode.optional(),
  initialPrompt: z.string().max(200_000).optional(),
  /** Exact Hub timeline identity. Never fall back to the end of the session or a memory fork. */
  beforeMessageId: z.string().min(1).max(256).optional(),
})
export type SessionForkParams = z.infer<typeof SessionForkParams>

export const TOPIC_CHANGES_CAPABILITY = 'feature.topic-changes.v1'
export const WORK_TOPICS_CAPABILITY = 'feature.work-topics.v1'

export const TopicStatus = z.enum(['active', 'archived'])
export type TopicStatus = z.infer<typeof TopicStatus>

export const TopicRole = z.enum(['main', 'design', 'research', 'review', 'debug', 'ops'])
export type TopicRole = z.infer<typeof TopicRole>

export const TopicIntent = z.enum(['design', 'coding', 'review', 'debug', 'verify', 'general'])
export type TopicIntent = z.infer<typeof TopicIntent>

export const TopicDecisionStatus = z.enum(['active', 'needs_confirmation', 'superseded'])
export type TopicDecisionStatus = z.infer<typeof TopicDecisionStatus>

export const TopicItemStatus = z.enum(['needs_confirmation', 'in_progress', 'waiting', 'pending_verify', 'done'])
export type TopicItemStatus = z.infer<typeof TopicItemStatus>

export const TopicItemPriority = z.enum(['p0', 'p1', 'p2'])
export type TopicItemPriority = z.infer<typeof TopicItemPriority>

export const TopicItemKind = z.enum(['risk', 'requirement', 'decision', 'followup', 'cleanup', 'verification'])
export type TopicItemKind = z.infer<typeof TopicItemKind>

export const TopicEvidenceRef = z.object({
  sessionId: z.string().min(1).max(256),
  sessionTitle: z.string().max(200).optional(),
  messageSeq: z.number().int().nonnegative().optional(),
  ts: z.number().int().optional(),
  note: z.string().max(400).optional(),
})
export type TopicEvidenceRef = z.infer<typeof TopicEvidenceRef>

export const TopicExternalLink = z.object({
  label: z.string().min(1).max(160),
  url: z.string().min(1).max(2048),
  kind: z.string().max(40).optional(),
})
export type TopicExternalLink = z.infer<typeof TopicExternalLink>

export const TopicDecision = z.object({
  id: z.string().min(1).max(64),
  title: z.string().min(1).max(200),
  summary: z.string().max(4000),
  status: TopicDecisionStatus,
  rationale: z.string().max(2000).optional(),
  supersededById: z.string().max(64).optional(),
  evidence: z.array(TopicEvidenceRef).max(32),
  createdAt: z.number().int(),
  updatedAt: z.number().int(),
})
export type TopicDecision = z.infer<typeof TopicDecision>

export const TopicDecisionInput = z.object({
  id: z.string().min(1).max(64).optional(),
  title: z.string().min(1).max(200),
  summary: z.string().max(4000),
  status: TopicDecisionStatus.optional(),
  rationale: z.string().max(2000).optional(),
  supersededById: z.string().max(64).optional(),
  evidence: z.array(TopicEvidenceRef).max(32).optional(),
})
export type TopicDecisionInput = z.infer<typeof TopicDecisionInput>

export const TopicItem = z.object({
  id: z.string().min(1).max(64),
  title: z.string().min(1).max(200),
  summary: z.string().max(4000).optional(),
  kind: TopicItemKind,
  priority: TopicItemPriority,
  status: TopicItemStatus,
  waitingFor: z.string().max(400).optional(),
  blockedByIds: z.array(z.string().min(1).max(64)).max(32),
  acceptanceCriteria: z.string().max(2000).optional(),
  evidence: z.array(TopicEvidenceRef).max(32),
  createdAt: z.number().int(),
  updatedAt: z.number().int(),
  completedAt: z.number().int().optional(),
})
export type TopicItem = z.infer<typeof TopicItem>

export const TopicItemInput = z.object({
  id: z.string().min(1).max(64).optional(),
  title: z.string().min(1).max(200),
  summary: z.string().max(4000).optional(),
  kind: TopicItemKind.optional(),
  priority: TopicItemPriority.optional(),
  status: TopicItemStatus.optional(),
  waitingFor: z.string().max(400).optional(),
  blockedByIds: z.array(z.string().min(1).max(64)).max(32).optional(),
  acceptanceCriteria: z.string().max(2000).optional(),
  evidence: z.array(TopicEvidenceRef).max(32).optional(),
})
export type TopicItemInput = z.infer<typeof TopicItemInput>

export const TopicSummary = z.object({
  id: z.string().min(1).max(64),
  title: z.string().min(1).max(160),
  goal: z.string().max(1000).optional(),
  primaryWorkspace: z.string().min(1).max(4096),
  linkedWorkspaces: z.array(z.string().min(1).max(4096)).max(32),
  briefPath: z.string().max(4096).optional(),
  status: TopicStatus,
  pinned: z.boolean(),
  activeWriterSessionId: z.string().max(256).optional(),
  sessionCount: z.number().int().nonnegative(),
  openItemCount: z.number().int().nonnegative(),
  doneItemCount: z.number().int().nonnegative().default(0),
  pendingVerifyCount: z.number().int().nonnegative().default(0),
  needsConfirmationCount: z.number().int().nonnegative(),
  p0Count: z.number().int().nonnegative(),
  waitingCount: z.number().int().nonnegative(),
  decisionCount: z.number().int().nonnegative(),
  lastAutoSyncAt: z.number().int().optional(),
  lastAutoSyncSummary: z.string().max(240).optional(),
  createdAt: z.number().int(),
  updatedAt: z.number().int(),
})
export type TopicSummary = z.infer<typeof TopicSummary>

export const TopicContextPreview = z.object({
  hasChanges: z.boolean().optional(),
  incremental: z.boolean().optional(),
  revision: z.string().optional(),
  topicId: z.string(),
  topicTitle: z.string(),
  intent: TopicIntent,
  promptPrefix: z.string(),
  decisionCount: z.number().int().nonnegative(),
  itemCount: z.number().int().nonnegative(),
  sources: z.array(z.string()),
  briefPath: z.string().optional(),
})
export type TopicContextPreview = z.infer<typeof TopicContextPreview>

export const TopicExtractedDecisionDraft = z.object({
  title: z.string().min(1).max(200),
  summary: z.string().max(4000),
  status: TopicDecisionStatus,
  rationale: z.string().max(2000).optional(),
  evidence: z.array(TopicEvidenceRef).max(16),
})
export type TopicExtractedDecisionDraft = z.infer<typeof TopicExtractedDecisionDraft>

export const TopicExtractedItemDraft = z.object({
  title: z.string().min(1).max(200),
  summary: z.string().max(4000).optional(),
  kind: TopicItemKind,
  priority: TopicItemPriority,
  status: TopicItemStatus,
  waitingFor: z.string().max(400).optional(),
  acceptanceCriteria: z.string().max(2000).optional(),
  evidence: z.array(TopicEvidenceRef).max(16),
})
export type TopicExtractedItemDraft = z.infer<typeof TopicExtractedItemDraft>

export const TopicExtractedUpdates = z.object({
  topicId: z.string(),
  sessionId: z.string(),
  sessionTitle: z.string(),
  decisions: z.array(TopicExtractedDecisionDraft),
  items: z.array(TopicExtractedItemDraft),
  links: z.array(TopicExternalLink),
  source: SessionForkMemorySource,
})
export type TopicExtractedUpdates = z.infer<typeof TopicExtractedUpdates>

export const DiscoveredTopicBriefKind = z.enum(['brief', 'task', 'topic'])
export type DiscoveredTopicBriefKind = z.infer<typeof DiscoveredTopicBriefKind>

export const DiscoveredTopicBrief = z.object({
  path: z.string(),
  workspace: z.string(),
  title: z.string(),
  kind: DiscoveredTopicBriefKind,
  existingTopicId: z.string().optional(),
})
export type DiscoveredTopicBrief = z.infer<typeof DiscoveredTopicBrief>

export const SessionMeta = z.object({
  id: z.string(),
  engineId: z.string(),
  cwd: z.string(),
  customCwd: z.string().optional(),
  workspaces: z.array(z.string()).optional(),
  worktree: SessionWorktreeInfo.optional(),
  automation: AutomationSessionRef.optional(),
  forkedFrom: SessionForkOrigin.optional(),
  topicId: z.string().optional(),
  topicRole: TopicRole.optional(),
  topicExcluded: z.boolean().optional(),
  title: z.string(),
  autoTitle: z.string().optional(),
  customTitle: z.string().optional(),
  archived: z.boolean().optional(),
  archivedAt: z.number().int().optional(),
  state: SessionState,
  createdAt: z.number().int(),
  updatedAt: z.number().int(),
  lastSeq: z.number().int(),
  providerId: z.string().optional(),
  model: z.string().optional(),
  reasoningEffort: ReasoningEffort.optional(),
  mode: SessionMode.optional(),
  source: z.enum(['hub', 'host']).optional(),
  liveStatusText: z.string().optional(),
  turnStartedAt: z.number().int().optional(),
  queuedPrompts: z.array(z.string()).optional(),
  queuedPromptsEditable: z.boolean().optional(),
  models: z.array(ModelOption).optional(),
  subagents: z.array(SubagentSummary).optional(),
  artifactCount: z.number().int().nonnegative().optional(),
  slashCommands: z.array(SlashCommandInfo).optional(),
})
export type SessionMeta = z.infer<typeof SessionMeta>

export const SessionForkResult = z.object({
  session: SessionMeta,
  memory: z.string().optional(),
  strategy: SessionForkStrategy.optional(),
})
export type SessionForkResult = z.infer<typeof SessionForkResult>

export const ArtifactKind = z.enum([
  'plan',
  'task_list',
  'walkthrough',
  'html',
  'code',
  'image',
  'other',
])
export type ArtifactKind = z.infer<typeof ArtifactKind>

export const ArtifactSource = z.enum([
  'agy_brain',
  'claude_plan',
  'claude_artifact',
  'codex_plan',
  'session_plan',
  'browser_capture',
  'other',
])
export type ArtifactSource = z.infer<typeof ArtifactSource>

export const ArtifactInfo = z.object({
  id: z.string(),
  sessionId: z.string(),
  kind: ArtifactKind,
  title: z.string(),
  summary: z.string().optional(),
  fileName: z.string().optional(),
  mimeType: z.string(),
  sizeBytes: z.number().int().nonnegative().optional(),
  updatedAt: z.number().int(),
  source: ArtifactSource,
  actionable: z.boolean().optional(),
})
export type ArtifactInfo = z.infer<typeof ArtifactInfo>

export const ArtifactContentResult = z.object({
  artifact: ArtifactInfo,
  content: z.string(),
  isBase64: z.boolean().optional(),
  truncated: z.boolean(),
})
export type ArtifactContentResult = z.infer<typeof ArtifactContentResult>

export const TopicDetail = TopicSummary.extend({
  decisions: z.array(TopicDecision),
  items: z.array(TopicItem),
  links: z.array(TopicExternalLink),
  briefContent: z.string().optional(),
  briefTruncated: z.boolean().optional(),
  sessions: z.array(SessionMeta),
  artifacts: z.array(ArtifactInfo),
  concurrentWriterWarning: z.string().optional(),
})
export type TopicDetail = z.infer<typeof TopicDetail>

// A non-blocking question is part of an assistant message. Keep text as the
// fallback for clients that cannot render the structured choices.
export const AsyncUserInputQuestion = z.object({
  title: z.string().trim().min(1),
  options: z.array(z.string().trim().min(1)).optional(),
})
export type AsyncUserInputQuestion = z.infer<typeof AsyncUserInputQuestion>

export const AssistantMessagePhase = z.enum(['commentary', 'partial_answer', 'final_answer'])
export type AssistantMessagePhase = z.infer<typeof AssistantMessagePhase>

export const InteractionKind = z.enum(['permission', 'question'])
export type InteractionKind = z.infer<typeof InteractionKind>

export const PermissionOptionKind = z.enum(['allow_once', 'allow_always', 'reject_once', 'reject_always'])
export const PermissionOption = z.object({
  id: z.string(),
  name: z.string(),
  kind: PermissionOptionKind,
})
export type PermissionOption = z.infer<typeof PermissionOption>

export const ToolKind = z.enum(['read', 'edit', 'delete', 'move', 'search', 'execute', 'think', 'fetch', 'other'])
export const ToolStatus = z.enum(['pending', 'in_progress', 'completed', 'failed'])

export const PlanEntryStatus = z.enum(['pending', 'in_progress', 'completed', 'skipped', 'failed'])
export type PlanEntryStatus = z.infer<typeof PlanEntryStatus>

export const PlanEntry = z.object({
  content: z.string(),
  status: PlanEntryStatus,
})
export type PlanEntry = z.infer<typeof PlanEntry>

// ---------------------------------------------------------------------------
// Usage, context window & subscription quota models
// ---------------------------------------------------------------------------

export const UsageTotals = z.object({
  inputTokens: z.number().int().nonnegative(),
  outputTokens: z.number().int().nonnegative(),
  cacheReadTokens: z.number().int().nonnegative(),
  cacheWriteTokens: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
  requests: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
})
export type UsageTotals = z.infer<typeof UsageTotals>

export const DailyUsageEntry = z.object({
  date: z.string(),
  inputTokens: z.number().int().nonnegative(),
  outputTokens: z.number().int().nonnegative(),
  cacheReadTokens: z.number().int().nonnegative(),
  cacheWriteTokens: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
  requests: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
})
export type DailyUsageEntry = z.infer<typeof DailyUsageEntry>

export const EngineUsageEntry = z.object({
  engineId: z.string(),
  supported: z.boolean(),
  inputTokens: z.number().int().nonnegative(),
  outputTokens: z.number().int().nonnegative(),
  cacheReadTokens: z.number().int().nonnegative(),
  cacheWriteTokens: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
  requests: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
  note: z.string().optional(),
})
export type EngineUsageEntry = z.infer<typeof EngineUsageEntry>

export const ModelUsageEntry = z.object({
  model: z.string(),
  engineId: z.string(),
  inputTokens: z.number().int().nonnegative(),
  outputTokens: z.number().int().nonnegative(),
  cacheReadTokens: z.number().int().nonnegative(),
  cacheWriteTokens: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
  requests: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
})
export type ModelUsageEntry = z.infer<typeof ModelUsageEntry>

export const HourlyUsageEntry = z.object({
  hour: z.number().int().min(0).max(23),
  inputTokens: z.number().int().nonnegative(),
  outputTokens: z.number().int().nonnegative(),
  cacheReadTokens: z.number().int().nonnegative(),
  cacheWriteTokens: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
  requests: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
})
export type HourlyUsageEntry = z.infer<typeof HourlyUsageEntry>

export const TodayUsageSummary = z.object({
  date: z.string(),
  totals: UsageTotals,
  yesterdayTotals: UsageTotals.optional(),
  activeSessions: z.number().int().nonnegative().optional(),
  byEngine: z.array(EngineUsageEntry),
  byModel: z.array(ModelUsageEntry),
  hourly: z.array(HourlyUsageEntry),
})
export type TodayUsageSummary = z.infer<typeof TodayUsageSummary>

export const UsageSummaryResult = z.object({
  days: z.number().int().min(1).max(90),
  generatedAt: z.number().int(),
  todayDate: z.string().optional(),
  totals: UsageTotals,
  today: TodayUsageSummary.optional(),
  daily: z.array(DailyUsageEntry),
  byEngine: z.array(EngineUsageEntry),
  byModel: z.array(ModelUsageEntry),
})
export type UsageSummaryResult = z.infer<typeof UsageSummaryResult>

export const QuotaWindowKind = z.enum(['five_hour', 'weekly'])
export type QuotaWindowKind = z.infer<typeof QuotaWindowKind>

export const QuotaSource = z.enum(['reported', 'estimated'])
export type QuotaSource = z.infer<typeof QuotaSource>

export const QuotaWindowInfo = z.object({
  id: z.string(),
  engineId: z.string(),
  windowKind: QuotaWindowKind,
  label: z.string(),
  source: QuotaSource,
  active: z.boolean(),
  usedPercent: z.number().min(0).max(100).optional(),
  usedTokens: z.number().int().nonnegative(),
  estimatedCostUsd: z.number().nonnegative().optional(),
  burnRateTokensPerMin: z.number().nonnegative().optional(),
  projectedTokens: z.number().int().nonnegative().optional(),
  windowMinutes: z.number().int().positive(),
  startedAt: z.number().int().optional(),
  resetsAt: z.number().int().optional(),
})
export type QuotaWindowInfo = z.infer<typeof QuotaWindowInfo>

export const UsageQuotaResult = z.object({
  generatedAt: z.number().int(),
  windows: z.array(QuotaWindowInfo),
})
export type UsageQuotaResult = z.infer<typeof UsageQuotaResult>

export const SessionUsageResult = z.object({
  sessionId: z.string(),
  engineId: z.string(),
  model: z.string().optional(),
  supported: z.boolean(),
  contextTokens: z.number().int().nonnegative(),
  contextWindow: z.number().int().nonnegative(),
  contextPercent: z.number().min(0).max(100),
  cacheHitPercent: z.number().min(0).max(100).optional(),
  lastInputTokens: z.number().int().nonnegative(),
  lastOutputTokens: z.number().int().nonnegative(),
  totals: UsageTotals,
  note: z.string().optional(),
})
export type SessionUsageResult = z.infer<typeof SessionUsageResult>

export const ProxyModelUsageEntry = z.object({
  model: z.string(),
  requests: z.number().int().nonnegative(),
  totalTokens: z.number().int().nonnegative(),
})
export type ProxyModelUsageEntry = z.infer<typeof ProxyModelUsageEntry>

export const ProxyUsageResult = z.object({
  endpoint: z.string(),
  reachable: z.boolean(),
  exposedModels: z.number().int().nonnegative(),
  managementEnabled: z.boolean(),
  totalRequests: z.number().int().nonnegative().optional(),
  successCount: z.number().int().nonnegative().optional(),
  failureCount: z.number().int().nonnegative().optional(),
  totalTokens: z.number().int().nonnegative().optional(),
  todayRequests: z.number().int().nonnegative().optional(),
  todayTokens: z.number().int().nonnegative().optional(),
  byModel: z.array(ProxyModelUsageEntry),
  note: z.string().optional(),
})
export type ProxyUsageResult = z.infer<typeof ProxyUsageResult>

export const MessageFileSummary = z.object({
  fileName: z.string().min(1).max(180),
  mimeType: z.string().max(120).optional(),
  sizeBytes: z.number().int().nonnegative().optional(),
  stagedPath: z.string().max(4096).optional(),
})
export type MessageFileSummary = z.infer<typeof MessageFileSummary>

// ---------------------------------------------------------------------------
// Agent events (normalized across engines)
// ---------------------------------------------------------------------------

const base = { seq: z.number().int().nonnegative(), sessionId: z.string(), ts: z.number().int() }

export const AgentEvent = z.discriminatedUnion('type', [
  z.object({ ...base, type: z.literal('session.state'), state: SessionState, detail: z.string().optional() }),
  z.object({
    ...base,
    type: z.literal('message.user'),
    messageId: z.string(),
    text: z.string(),
    imageCount: z.number().int().nonnegative().optional(),
    imagePreviews: z.array(z.string().min(4).max(1_000_000)).max(4).optional(),
    files: z.array(MessageFileSummary).max(4).optional(),
  }),
  z.object({
    ...base,
    type: z.literal('message.assistant.delta'),
    messageId: z.string(),
    text: z.string(),
    phase: AssistantMessagePhase.optional(),
    delivery: z.literal('async').optional(),
    questions: z.array(AsyncUserInputQuestion).min(1).optional(),
  }),
  z.object({ ...base, type: z.literal('reasoning.delta'), messageId: z.string(), text: z.string() }),
  z.object({
    ...base, type: z.literal('tool.call'),
    toolCallId: z.string(), title: z.string(), kind: ToolKind, status: ToolStatus,
    input: z.string().optional(), output: z.string().optional(), locations: z.array(z.string()).optional(),
  }),
  z.object({
    ...base, type: z.literal('tool.update'),
    toolCallId: z.string(), status: ToolStatus.optional(), title: z.string().optional(), output: z.string().optional(),
  }),
  z.object({
    ...base, type: z.literal('permission.requested'),
    requestId: z.string(), toolCallId: z.string().optional(), title: z.string(), options: z.array(PermissionOption),
    interactionKind: InteractionKind.optional(),
    allowCustomInput: z.boolean().optional(),
    multiSelect: z.boolean().optional(),
  }),
  z.object({
    ...base, type: z.literal('permission.resolved'),
    requestId: z.string(), optionId: z.string().nullable(), outcome: z.enum(['selected', 'cancelled']),
  }),
  z.object({ ...base, type: z.literal('plan.updated'), entries: z.array(PlanEntry) }),
  z.object({
    ...base, type: z.literal('usage'),
    inputTokens: z.number().int().optional(),
    outputTokens: z.number().int().optional(),
    cacheReadTokens: z.number().int().optional(),
    cacheWriteTokens: z.number().int().optional(),
    contextWindow: z.number().int().optional(),
    // Current occupancy paired with contextWindow, not billable input for this turn.
    contextTokens: z.number().int().nonnegative().optional(),
    costUsd: z.number().optional(),
  }),
  z.object({
    ...base, type: z.literal('turn.done'), turnId: z.string(),
    // v1 announces a local prompt's cursor after the preceding entity. A replay must confirm it before use.
    forkCursorIds: z.array(z.string().min(1).max(256)).max(8).optional(),
    stopReason: z.enum(['end_turn', 'cancelled', 'max_tokens', 'max_turn_requests', 'refusal', 'error']), error: z.string().optional(),
  }),
  z.object({ ...base, type: z.literal('error'), message: z.string() }),
])
export type AgentEvent = z.infer<typeof AgentEvent>
export type AgentEventType = AgentEvent['type']

/** Event body without envelope fields; the Hub assigns seq/sessionId/ts. */
export type AgentEventBody = AgentEvent extends infer E
  ? E extends AgentEvent ? Omit<E, 'seq' | 'sessionId' | 'ts'> : never
  : never

// ---------------------------------------------------------------------------
// Methods (params / result)
// ---------------------------------------------------------------------------

export const ClientInfo = z.object({
  name: z.string().max(64),
  version: z.string().max(32),
  platform: z.string().max(32),
  supportsCodexAutoReview: z.boolean().optional(),
  supportsCodexFullAccess: z.boolean().optional(),
  supportsEmbeddedPortals: z.boolean().optional(),
  supportedReasoningEfforts: z.array(z.string().max(32)).max(32).optional(),
})

export const PromptImageAttachment = z.object({
  mimeType: z.enum(['image/png', 'image/jpeg', 'image/webp', 'image/gif']),
  dataBase64: z.string().min(4).max(1_000_000),
  thumbnailBase64: z.string().min(4).max(260_000).optional(),
  fileName: z.string().max(120).optional(),
})
export type PromptImageAttachment = z.infer<typeof PromptImageAttachment>

export const PromptFileAttachment = z.object({
  fileName: z.string().min(1).max(180),
  mimeType: z.string().min(1).max(120),
  // 5 MiB (5,242,880 B) encodes to 6,990,508 Base64 chars; cap at 7,000,000 to match MAX_ATTACHMENT_FILE_BYTES.
  dataBase64: z.string().max(7_000_000),
  sizeBytes: z.number().int().nonnegative().max(5 * 1024 * 1024).optional(),
})
export type PromptFileAttachment = z.infer<typeof PromptFileAttachment>

export const WorkspaceFilesResult = z.object({
  path: z.string(),
  files: z.array(z.string()),
})
export type WorkspaceFilesResult = z.infer<typeof WorkspaceFilesResult>

export const GitChangedFileEntry = z.object({
  path: z.string(),
  status: z.enum(['modified', 'added', 'deleted', 'renamed', 'untracked']),
  additions: z.number().int().nonnegative(),
  deletions: z.number().int().nonnegative(),
  staged: z.boolean().optional(),
  unstaged: z.boolean().optional(),
})
export type GitChangedFileEntry = z.infer<typeof GitChangedFileEntry>

export const GitStatusResult = z.object({
  path: z.string(),
  isGitRepo: z.boolean(),
  branch: z.string().optional(),
  headSha: z.string().optional(),
  totalAdditions: z.number().int().nonnegative(),
  totalDeletions: z.number().int().nonnegative(),
  files: z.array(GitChangedFileEntry),
  ahead: z.number().int().nonnegative().optional(),
  behind: z.number().int().nonnegative().optional(),
  hasUpstream: z.boolean().optional(),
  ghAvailable: z.boolean().optional(),
})
export type GitStatusResult = z.infer<typeof GitStatusResult>

export const GitDiffResult = z.object({
  path: z.string(),
  filePath: z.string().optional(),
  diff: z.string(),
  truncated: z.boolean(),
})
export type GitDiffResult = z.infer<typeof GitDiffResult>

export const GitMutationStatusResult = z.object({
  status: GitStatusResult,
})
export type GitMutationStatusResult = z.infer<typeof GitMutationStatusResult>

export const GitCommitResult = z.object({
  commitSha: z.string(),
  summary: z.string(),
  status: GitStatusResult,
})
export type GitCommitResult = z.infer<typeof GitCommitResult>

export const GitPushResult = z.object({
  branch: z.string(),
  output: z.string(),
})
export type GitPushResult = z.infer<typeof GitPushResult>

export const GitCreatePrResult = z.object({
  url: z.string(),
  title: z.string(),
})
export type GitCreatePrResult = z.infer<typeof GitCreatePrResult>

export const GitApplyWorktreeMode = z.enum(['merge', 'squash'])
export type GitApplyWorktreeMode = z.infer<typeof GitApplyWorktreeMode>

export const GitApplyWorktreeResult = z.object({
  ok: z.boolean(),
  branch: z.string(),
  baseBranch: z.string(),
  mergedCommitSha: z.string().optional(),
  conflictFiles: z.array(z.string()).optional(),
  message: z.string(),
})
export type GitApplyWorktreeResult = z.infer<typeof GitApplyWorktreeResult>

export const GitHubPrState = z.enum(['open', 'closed', 'merged'])
export type GitHubPrState = z.infer<typeof GitHubPrState>

export const GitHubPrListStateFilter = z.enum(['open', 'closed', 'merged', 'all'])
export type GitHubPrListStateFilter = z.infer<typeof GitHubPrListStateFilter>

export const GitHubReviewDecision = z.enum(['approved', 'changes_requested', 'review_required', 'none'])
export type GitHubReviewDecision = z.infer<typeof GitHubReviewDecision>

export const GitHubMergeableState = z.enum(['mergeable', 'conflicting', 'unknown'])
export type GitHubMergeableState = z.infer<typeof GitHubMergeableState>

export const GitHubCheckBucket = z.enum(['pass', 'fail', 'pending', 'skipping', 'cancel'])
export type GitHubCheckBucket = z.infer<typeof GitHubCheckBucket>

export const GitHubMergeMethod = z.enum(['merge', 'squash', 'rebase'])
export type GitHubMergeMethod = z.infer<typeof GitHubMergeMethod>

export const GitHubReviewEvent = z.enum(['approve', 'comment', 'request_changes'])
export type GitHubReviewEvent = z.infer<typeof GitHubReviewEvent>

export const GitHubDiffSide = z.enum(['LEFT', 'RIGHT'])
export type GitHubDiffSide = z.infer<typeof GitHubDiffSide>

export const GitHubCheckSummary = z.object({
  total: z.number().int().nonnegative(),
  passed: z.number().int().nonnegative(),
  failed: z.number().int().nonnegative(),
  pending: z.number().int().nonnegative(),
  skipped: z.number().int().nonnegative(),
})
export type GitHubCheckSummary = z.infer<typeof GitHubCheckSummary>

export const GitHubPrCheckRun = z.object({
  name: z.string(),
  workflow: z.string().optional(),
  status: z.string(),
  conclusion: z.string().optional(),
  bucket: GitHubCheckBucket,
  link: z.string().optional(),
  startedAt: z.string().optional(),
  completedAt: z.string().optional(),
  runId: z.string().optional(),
  jobId: z.string().optional(),
})
export type GitHubPrCheckRun = z.infer<typeof GitHubPrCheckRun>

export const GitHubPrReview = z.object({
  id: z.string(),
  author: z.string(),
  state: z.string(),
  body: z.string(),
  submittedAt: z.string().optional(),
})
export type GitHubPrReview = z.infer<typeof GitHubPrReview>

export const GitHubReviewComment = z.object({
  id: z.string(),
  author: z.string(),
  body: z.string(),
  createdAt: z.string(),
  url: z.string().optional(),
})
export type GitHubReviewComment = z.infer<typeof GitHubReviewComment>

export const GitHubReviewThread = z.object({
  id: z.string(),
  path: z.string(),
  line: z.number().int().positive().optional(),
  originalLine: z.number().int().positive().optional(),
  diffSide: GitHubDiffSide.optional(),
  isResolved: z.boolean(),
  isOutdated: z.boolean(),
  comments: z.array(GitHubReviewComment),
})
export type GitHubReviewThread = z.infer<typeof GitHubReviewThread>

export const GitHubPrCommit = z.object({
  oid: z.string(),
  messageHeadline: z.string(),
  author: z.string(),
  committedDate: z.string(),
})
export type GitHubPrCommit = z.infer<typeof GitHubPrCommit>

export const GitHubPrChangedFile = z.object({
  path: z.string(),
  additions: z.number().int().nonnegative(),
  deletions: z.number().int().nonnegative(),
  status: z.string().optional(),
})
export type GitHubPrChangedFile = z.infer<typeof GitHubPrChangedFile>

export const GitHubPrSummary = z.object({
  number: z.number().int().positive(),
  title: z.string(),
  state: GitHubPrState,
  isDraft: z.boolean(),
  url: z.string(),
  headRefName: z.string(),
  baseRefName: z.string(),
  author: z.string(),
  updatedAt: z.string(),
  additions: z.number().int().nonnegative(),
  deletions: z.number().int().nonnegative(),
  changedFiles: z.number().int().nonnegative(),
  reviewDecision: GitHubReviewDecision,
  mergeable: GitHubMergeableState,
  checks: GitHubCheckSummary,
  unresolvedThreadCount: z.number().int().nonnegative().optional(),
})
export type GitHubPrSummary = z.infer<typeof GitHubPrSummary>

export const GitHubPrDetail = z.object({
  summary: GitHubPrSummary,
  body: z.string(),
  files: z.array(GitHubPrChangedFile),
  checkRuns: z.array(GitHubPrCheckRun),
  reviews: z.array(GitHubPrReview),
  reviewThreads: z.array(GitHubReviewThread),
  commits: z.array(GitHubPrCommit),
  canMerge: z.boolean(),
  viewerLogin: z.string().optional(),
})
export type GitHubPrDetail = z.infer<typeof GitHubPrDetail>

export const GitHubPrListResult = z.object({
  available: z.boolean(),
  isGitHubRepo: z.boolean(),
  repoSlug: z.string().optional(),
  currentBranch: z.string().optional(),
  currentPrNumber: z.number().int().positive().optional(),
  prs: z.array(GitHubPrSummary),
  unavailableReason: z.string().optional(),
})
export type GitHubPrListResult = z.infer<typeof GitHubPrListResult>

export const GitHubPrDetailResult = z.object({
  pr: GitHubPrDetail.nullable(),
  repoSlug: z.string().optional(),
  currentBranch: z.string().optional(),
})
export type GitHubPrDetailResult = z.infer<typeof GitHubPrDetailResult>

export const GitHubPrDiffResult = z.object({
  number: z.number().int().positive(),
  filePath: z.string().optional(),
  diff: z.string(),
  truncated: z.boolean(),
})
export type GitHubPrDiffResult = z.infer<typeof GitHubPrDiffResult>

export const GitHubCheckLogResult = z.object({
  runId: z.string(),
  jobId: z.string().optional(),
  log: z.string(),
  truncated: z.boolean(),
})
export type GitHubCheckLogResult = z.infer<typeof GitHubCheckLogResult>

export const GitHubInlineReviewCommentInput = z.object({
  path: z.string().min(1).max(4096),
  line: z.number().int().positive(),
  side: GitHubDiffSide.optional(),
  body: z.string().min(1).max(16_000),
})
export type GitHubInlineReviewCommentInput = z.infer<typeof GitHubInlineReviewCommentInput>

export const GitHubActionResult = z.object({
  ok: z.boolean(),
  message: z.string(),
  url: z.string().optional(),
})
export type GitHubActionResult = z.infer<typeof GitHubActionResult>

export const SessionCancelQueuedParamsSchema = z.object({
  sessionId: z.string().min(1),
  index: z.number().int().min(0).optional(),
  all: z.boolean().optional(),
})
export type SessionCancelQueuedParams = z.infer<typeof SessionCancelQueuedParamsSchema>

export const SessionCancelQueuedResultSchema = z.object({
  ok: z.boolean(),
  queuedPrompts: z.array(z.string()),
  removedCount: z.number().int().min(0),
  notice: z.string().optional(),
})
export type SessionCancelQueuedResult = z.infer<typeof SessionCancelQueuedResultSchema>

export const SessionEditQueuedParamsSchema = z.object({
  sessionId: z.string().min(1),
  index: z.number().int().min(0),
  text: z.string().min(1).max(200_000),
  expectedText: z.string().max(200_000).optional(),
})
export type SessionEditQueuedParams = z.infer<typeof SessionEditQueuedParamsSchema>

export const SessionEditQueuedResultSchema = z.object({
  ok: z.boolean(),
  updated: z.boolean(),
  queuedPrompts: z.array(z.string()),
  notice: z.string().optional(),
})
export type SessionEditQueuedResult = z.infer<typeof SessionEditQueuedResultSchema>

export const SessionSendQueuedNowParamsSchema = z.object({
  sessionId: z.string().min(1),
  index: z.number().int().min(0),
  expectedText: z.string().max(200_000).optional(),
})
export type SessionSendQueuedNowParams = z.infer<typeof SessionSendQueuedNowParamsSchema>

export const SessionSendQueuedNowResultSchema = z.object({
  ok: z.boolean(),
  dispatched: z.boolean(),
  turnId: z.string().optional(),
  queuedPrompts: z.array(z.string()),
  notice: z.string().optional(),
})
export type SessionSendQueuedNowResult = z.infer<typeof SessionSendQueuedNowResultSchema>

// ---------------------------------------------------------------------------
// Cross-engine full-text conversation search models
// ---------------------------------------------------------------------------

export const SearchRoleFilter = z.enum(['all', 'user', 'assistant'])
export type SearchRoleFilter = z.infer<typeof SearchRoleFilter>

export const SessionSearchMatch = z.object({
  seq: z.number().int().nonnegative(),
  role: z.enum(['user', 'assistant']),
  ts: z.number().int(),
  snippet: z.string(),
  matchStart: z.number().int().nonnegative(),
  matchEnd: z.number().int().nonnegative(),
})
export type SessionSearchMatch = z.infer<typeof SessionSearchMatch>

export const SessionSearchHit = z.object({
  sessionId: z.string(),
  engineId: z.string(),
  title: z.string(),
  cwd: z.string(),
  updatedAt: z.number().int(),
  archived: z.boolean().optional(),
  matchCount: z.number().int().nonnegative(),
  matches: z.array(SessionSearchMatch),
})
export type SessionSearchHit = z.infer<typeof SessionSearchHit>

export const SessionSearchParamsSchema = z.object({
  query: z.string().max(300),
  sessionId: z.string().min(1).max(256).optional(),
  engineId: z.string().min(1).max(32).optional(),
  role: SearchRoleFilter.optional(),
  cwd: z.string().min(1).max(4096).optional(),
  includeArchived: z.boolean().optional(),
  limit: z.number().int().min(1).max(100).optional(),
  matchesPerSession: z.number().int().min(1).max(50).optional(),
})
export type SessionSearchParams = z.infer<typeof SessionSearchParamsSchema>

export const SessionSearchResult = z.object({
  query: z.string(),
  hits: z.array(SessionSearchHit),
  indexedSessions: z.number().int().nonnegative(),
  totalSessions: z.number().int().nonnegative(),
  indexing: z.boolean(),
})
export type SessionSearchResult = z.infer<typeof SessionSearchResult>

// A share is a frozen text projection, never a session subscription or a credential.
export const SharedMessage = z.object({ role: SessionSearchMatch.shape.role, text: z.string().min(1).max(65_536) }).strict()
export type SharedMessage = z.infer<typeof SharedMessage>
const shareHubId = z.string().min(1).max(256)
const shareId = z.string().regex(/^[a-f0-9]{32}$/)
const revision = z.string().regex(/^[a-f0-9]{64}$/)
const throughSeq = z.number().int().min(-1).max(2_147_483_647)
export const SharePreviewParams = z.object({ hubId: shareHubId, sessionId: z.string().min(1).max(256) }).strict()
export const SharePreview = z.object({
  throughSeq, revision, messages: z.array(SharedMessage).max(256), truncated: z.boolean(),
})
export type SharePreview = z.infer<typeof SharePreview>
export const ShareCreateParams = SharePreviewParams.extend({
  throughSeq, revision, indexes: z.array(z.number().int().min(0).max(255)).min(1).max(256),
})
export const ShareCreated = z.object({ shareId, expiresAt: z.number().int() })
export const ShareRef = z.object({ hubId: shareHubId, shareId }).strict()
export const SharedConversation = z.object({
  messages: z.array(SharedMessage).min(1).max(256), expiresAt: z.number().int(), canRevoke: z.boolean(),
}).strict()

// ---------------------------------------------------------------------------
// Scheduled Automations & Smart Triage Inbox models
// ---------------------------------------------------------------------------

export const AutomationScheduleKind = z.enum(['recurring', 'once'])
export type AutomationScheduleKind = z.infer<typeof AutomationScheduleKind>

export const AutomationWorkspaceStrategy = z.enum(['worktree', 'direct'])
export type AutomationWorkspaceStrategy = z.infer<typeof AutomationWorkspaceStrategy>

export const AutomationSessionStrategy = z.enum(['fresh', 'reuse'])
export type AutomationSessionStrategy = z.infer<typeof AutomationSessionStrategy>

export const AutomationPermissionPolicy = z.enum(['remote_approval', 'reject'])
export type AutomationPermissionPolicy = z.infer<typeof AutomationPermissionPolicy>

export const AutomationOverlapPolicy = z.enum(['skip', 'queue', 'cancel_previous'])
export type AutomationOverlapPolicy = z.infer<typeof AutomationOverlapPolicy>

export const AutomationMissedRunPolicy = z.enum(['skip', 'run_once'])
export type AutomationMissedRunPolicy = z.infer<typeof AutomationMissedRunPolicy>

export const AutomationNotifyPolicy = z.enum(['needs_attention', 'always', 'never'])
export type AutomationNotifyPolicy = z.infer<typeof AutomationNotifyPolicy>

export const AutomationTriggerSource = z.enum(['schedule', 'manual', 'catch_up'])
export type AutomationTriggerSource = z.infer<typeof AutomationTriggerSource>

export const AutomationRunStatus = z.enum([
  'queued',
  'running',
  'waiting_permission',
  'needs_attention',
  'no_action',
  'succeeded',
  'failed',
  'timed_out',
  'skipped',
  'cancelled',
])
export type AutomationRunStatus = z.infer<typeof AutomationRunStatus>

export const AutomationSchedule = z.object({
  kind: AutomationScheduleKind,
  /** 5-field standard cron expression (`min hour dom mon dow`), required when `kind === 'recurring'`. */
  cron: z.string().min(1).max(120).optional(),
  /** Target epoch ms for single-shot execution, required when `kind === 'once'`. */
  runAt: z.number().int().positive().optional(),
  /** Optional IANA timezone identifier (e.g. `Asia/Shanghai`); defaults to Hub local timezone. */
  timezone: z.string().min(1).max(80).optional(),
  /** Optional random jitter (seconds, 0..600) for recurring runs to avoid top-of-hour API spikes. */
  jitterSeconds: z.number().int().min(0).max(600).optional(),
})
export type AutomationSchedule = z.infer<typeof AutomationSchedule>

export const AutomationInput = z.object({
  id: z.string().min(1).max(64).optional(),
  name: z.string().min(1).max(120),
  prompt: z.string().min(1).max(200_000),
  enabled: z.boolean().optional(),
  schedule: AutomationSchedule,
  cwd: z.string().min(1).max(4096),
  workspaces: z.array(z.string().min(1).max(4096)).max(12).optional(),
  engineId: z.string().min(1).max(32).optional(),
  providerId: z.string().min(1).max(64).optional(),
  modelId: z.string().min(1).max(160).optional(),
  reasoningEffort: ReasoningEffort.optional(),
  mode: SessionMode.optional(),
  workspaceStrategy: AutomationWorkspaceStrategy.optional(),
  autoCleanupCleanWorktree: z.boolean().optional(),
  sessionStrategy: AutomationSessionStrategy.optional(),
  permissionPolicy: AutomationPermissionPolicy.optional(),
  approvalTimeoutSec: z.number().int().min(30).max(7200).optional(),
  timeoutSec: z.number().int().min(30).max(14_400).optional(),
  overlapPolicy: AutomationOverlapPolicy.optional(),
  missedRunPolicy: AutomationMissedRunPolicy.optional(),
  smartTriage: z.boolean().optional(),
  notifyPolicy: AutomationNotifyPolicy.optional(),
  maxConsecutiveFailures: z.number().int().min(0).max(20).optional(),
})
export type AutomationInput = z.infer<typeof AutomationInput>

export const AutomationDefinition = z.object({
  id: z.string(),
  name: z.string(),
  prompt: z.string(),
  enabled: z.boolean(),
  schedule: AutomationSchedule,
  cwd: z.string(),
  workspaces: z.array(z.string()).optional(),
  engineId: z.string().optional(),
  providerId: z.string().optional(),
  modelId: z.string().optional(),
  reasoningEffort: ReasoningEffort.optional(),
  mode: SessionMode,
  workspaceStrategy: AutomationWorkspaceStrategy,
  autoCleanupCleanWorktree: z.boolean(),
  sessionStrategy: AutomationSessionStrategy,
  persistentSessionId: z.string().optional(),
  permissionPolicy: AutomationPermissionPolicy,
  approvalTimeoutSec: z.number().int(),
  timeoutSec: z.number().int(),
  overlapPolicy: AutomationOverlapPolicy,
  missedRunPolicy: AutomationMissedRunPolicy,
  smartTriage: z.boolean(),
  notifyPolicy: AutomationNotifyPolicy,
  maxConsecutiveFailures: z.number().int(),
  consecutiveFailures: z.number().int().nonnegative(),
  pausedReason: z.string().optional(),
  nextRunAt: z.number().int().optional(),
  lastRunAt: z.number().int().optional(),
  lastRunId: z.string().optional(),
  lastRunStatus: AutomationRunStatus.optional(),
  lastRunSummary: z.string().optional(),
  createdAt: z.number().int(),
  updatedAt: z.number().int(),
})
export type AutomationDefinition = z.infer<typeof AutomationDefinition>

const sessionPromptParams = z.object({
  topicSync: z.object({
    topicId: z.string().min(1).max(64),
    intent: TopicIntent,
    revision: z.string().min(1).max(128),
  }).optional(),
  sessionId: z.string(),
  text: z.string().max(200_000),
  images: z.array(PromptImageAttachment).max(4).optional(),
  files: z.array(PromptFileAttachment).max(4).optional(),
  providerId: z.string().optional(),
  modelId: z.string().optional(),
  reasoningEffort: ReasoningEffort.optional(),
  mode: SessionMode.optional(),
  grants: z.array(z.string().min(1).max(64)).max(24).optional(),
  grantSelections: z.record(z.string().min(1).max(64), z.array(z.string().min(1).max(128)).max(20)).optional(),
})

export const AutomationRun = z.object({
  id: z.string(),
  automationId: z.string(),
  automationName: z.string(),
  trigger: AutomationTriggerSource,
  status: AutomationRunStatus,
  sessionId: z.string().optional(),
  engineId: z.string().optional(),
  modelId: z.string().optional(),
  cwd: z.string(),
  worktreeBranch: z.string().optional(),
  worktreeCleanedUp: z.boolean().optional(),
  changedFilesCount: z.number().int().nonnegative().optional(),
  summary: z.string().optional(),
  error: z.string().optional(),
  inputTokens: z.number().int().nonnegative().optional(),
  outputTokens: z.number().int().nonnegative().optional(),
  needsReview: z.boolean(),
  reviewedAt: z.number().int().optional(),
  scheduledFor: z.number().int().optional(),
  startedAt: z.number().int(),
  finishedAt: z.number().int().optional(),
  durationMs: z.number().int().nonnegative().optional(),
})
export type AutomationRun = z.infer<typeof AutomationRun>

// ---------------------------------------------------------------------------
// Remote Hub Self-Update & Managed Runtime models
// ---------------------------------------------------------------------------

export const HUB_SELF_UPDATE_CAPABILITY = 'hub.self-update.v1'

export const HubRuntimeMode = z.enum(['managed', 'source', 'dev_preview'])
export type HubRuntimeMode = z.infer<typeof HubRuntimeMode>

export const HubUpdatePhase = z.enum([
  'idle',
  'checking',
  'available',
  'waiting_idle',
  'downloading',
  'verifying',
  'staging',
  'restarting',
  'up_to_date',
  'failed',
  'rolled_back',
])
export type HubUpdatePhase = z.infer<typeof HubUpdatePhase>

export const HubUpdateApplyMode = z.enum(['now', 'on_idle'])
export type HubUpdateApplyMode = z.infer<typeof HubUpdateApplyMode>

export const HubUpdateStatus = z.object({
  supported: z.boolean(),
  runtimeMode: HubRuntimeMode,
  currentVersion: z.string(),
  currentCommit: z.string().optional(),
  platform: z.string(),
  arch: z.string(),
  autoUpdateOnIdle: z.boolean(),
  phase: HubUpdatePhase,
  hasUpdate: z.boolean(),
  latestVersion: z.string().optional(),
  latestTag: z.string().optional(),
  releaseNotes: z.string().optional(),
  releaseUrl: z.string().optional(),
  publishedAt: z.string().optional(),
  assetName: z.string().optional(),
  assetSizeBytes: z.number().int().nonnegative().optional(),
  progressFraction: z.number().min(0).max(1).optional(),
  busyTaskCount: z.number().int().nonnegative(),
  pendingApplyMode: HubUpdateApplyMode.optional(),
  message: z.string().optional(),
  error: z.string().optional(),
  unsupportedReason: z.string().optional(),
  previousVersion: z.string().optional(),
  lastCheckedAt: z.number().int().optional(),
  lastUpdatedAt: z.number().int().optional(),
})
export type HubUpdateStatus = z.infer<typeof HubUpdateStatus>

export const HubUpdateCheckParams = z
  .object({
    force: z.boolean().optional(),
  })
  .strict()
export type HubUpdateCheckParams = z.infer<typeof HubUpdateCheckParams>

export const HubUpdateApplyParams = z
  .object({
    mode: HubUpdateApplyMode.optional(),
    forceWhenBusy: z.boolean().optional(),
  })
  .strict()
export type HubUpdateApplyParams = z.infer<typeof HubUpdateApplyParams>

export const HubUpdateConfigureParams = z
  .object({
    autoUpdateOnIdle: z.boolean(),
  })
  .strict()
export type HubUpdateConfigureParams = z.infer<typeof HubUpdateConfigureParams>

// ---------------------------------------------------------------------------
// Integrated PTY Terminal models
// ---------------------------------------------------------------------------

export const TERMINAL_CAPABILITY = 'terminal.v1'

export const TerminalLaunchMode = z.enum(['auto', 'engine', 'shell'])
export type TerminalLaunchMode = z.infer<typeof TerminalLaunchMode>

export const TerminalTargetKind = z.enum(['engine_cli', 'tmux_attach', 'shell'])
export type TerminalTargetKind = z.infer<typeof TerminalTargetKind>

export const TerminalSessionInfo = z.object({
  terminalId: z.string().min(1).max(128),
  sessionId: z.string().optional(),
  engineId: z.string().optional(),
  targetKind: TerminalTargetKind,
  title: z.string(),
  cwd: z.string(),
  commandPreview: z.string().optional(),
  cols: z.number().int().min(10).max(500),
  rows: z.number().int().min(4).max(300),
  running: z.boolean(),
  exitCode: z.number().int().optional(),
  engineBusyFallback: z.boolean().optional(),
  createdAt: z.number().int(),
})
export type TerminalSessionInfo = z.infer<typeof TerminalSessionInfo>

export const TerminalOpenParams = z.object({
  sessionId: z.string().max(256).optional(),
  cwd: z.string().max(4096).optional(),
  mode: TerminalLaunchMode.optional(),
  cols: z.number().int().min(10).max(500).optional(),
  rows: z.number().int().min(4).max(300).optional(),
  reuseExisting: z.boolean().optional(),
})
export type TerminalOpenParams = z.infer<typeof TerminalOpenParams>

export const TerminalOpenResult = z.object({
  terminal: TerminalSessionInfo,
  replayDataBase64: z.string().optional(),
  replaySeq: z.number().int().nonnegative(),
})
export type TerminalOpenResult = z.infer<typeof TerminalOpenResult>

export const TerminalListParams = z.object({
  sessionId: z.string().max(256).optional(),
})
export type TerminalListParams = z.infer<typeof TerminalListParams>

export const TerminalListResult = z.object({
  terminals: z.array(TerminalSessionInfo),
})
export type TerminalListResult = z.infer<typeof TerminalListResult>

export const TerminalWriteParams = z.object({
  terminalId: z.string().min(1).max(128),
  data: z.string().max(262_144),
  isBase64: z.boolean().optional(),
})
export type TerminalWriteParams = z.infer<typeof TerminalWriteParams>

export const TerminalResizeParams = z.object({
  terminalId: z.string().min(1).max(128),
  cols: z.number().int().min(10).max(500),
  rows: z.number().int().min(4).max(300),
})
export type TerminalResizeParams = z.infer<typeof TerminalResizeParams>

export const TerminalCloseParams = z.object({
  terminalId: z.string().min(1).max(128),
})
export type TerminalCloseParams = z.infer<typeof TerminalCloseParams>

export const TerminalOutputNotification = z.object({
  terminalId: z.string().min(1).max(128),
  seq: z.number().int().nonnegative(),
  dataBase64: z.string(),
})
export type TerminalOutputNotification = z.infer<typeof TerminalOutputNotification>

export const TerminalExitedNotification = z.object({
  terminalId: z.string().min(1).max(128),
  exitCode: z.number().int().optional(),
  signal: z.string().optional(),
})
export type TerminalExitedNotification = z.infer<typeof TerminalExitedNotification>

// ---------------------------------------------------------------------------
// Pluggable Browser Capability & Unified MCP Gateway models
// ---------------------------------------------------------------------------

export const BROWSER_CAPABILITY = 'browser.v1'

export const BrowserProviderKind = z.enum([
  'ego',
  'browser_use',
  'agent_browser',
  'pinchtab',
  'mcp_stdio',
  'mcp_http',
])
export type BrowserProviderKind = z.infer<typeof BrowserProviderKind>

export const BrowserCustomProviderKind = z.enum(['mcp_stdio', 'mcp_http'])
export type BrowserCustomProviderKind = z.infer<typeof BrowserCustomProviderKind>

export const BrowserProviderInfo = z.object({
  id: z.string().min(1).max(64),
  name: z.string().min(1).max(80),
  kind: BrowserProviderKind,
  builtIn: z.boolean(),
  installed: z.boolean(),
  ready: z.boolean(),
  version: z.string().max(128).optional(),
  binaryPath: z.string().max(1024).optional(),
  command: z.string().max(512).optional(),
  args: z.array(z.string().max(512)).max(32).optional(),
  url: z.string().max(1024).optional(),
  hasAuthToken: z.boolean().optional(),
  description: z.string().max(400),
  installHint: z.string().max(300).optional(),
  detail: z.string().max(500).optional(),
  error: z.string().max(500).optional(),
})
export type BrowserProviderInfo = z.infer<typeof BrowserProviderInfo>

export const BrowserCustomProviderInput = z.object({
  id: z.string().min(1).max(64).optional(),
  name: z.string().min(1).max(64),
  kind: BrowserCustomProviderKind,
  command: z.string().max(512).optional(),
  args: z.array(z.string().max(512)).max(32).optional(),
  url: z.string().max(1024).optional(),
  authToken: z.string().max(512).optional(),
  clearAuthToken: z.boolean().optional(),
  description: z.string().max(300).optional(),
})
export type BrowserCustomProviderInput = z.infer<typeof BrowserCustomProviderInput>

export const BrowserStateResult = z.object({
  enabled: z.boolean(),
  activeProviderId: z.string().max(64).optional(),
  mcpEndpointReady: z.boolean(),
  providers: z.array(BrowserProviderInfo),
})
export type BrowserStateResult = z.infer<typeof BrowserStateResult>

export const BrowserListParams = z.object({
  forceRefresh: z.boolean().optional(),
})
export type BrowserListParams = z.infer<typeof BrowserListParams>

export const BrowserSelectParams = z.object({
  enabled: z.boolean(),
  providerId: z.string().min(1).max(64).optional(),
})
export type BrowserSelectParams = z.infer<typeof BrowserSelectParams>

export const BrowserUpsertCustomParams = z.object({
  provider: BrowserCustomProviderInput,
})
export type BrowserUpsertCustomParams = z.infer<typeof BrowserUpsertCustomParams>

export const BrowserUpsertCustomResult = z.object({
  provider: BrowserProviderInfo,
  state: BrowserStateResult,
})
export type BrowserUpsertCustomResult = z.infer<typeof BrowserUpsertCustomResult>

export const BrowserRemoveCustomParams = z.object({
  providerId: z.string().min(1).max(64),
})
export type BrowserRemoveCustomParams = z.infer<typeof BrowserRemoveCustomParams>

// ---------------------------------------------------------------------------
// Notification Center v2 models (multi-platform client push + pluggable channels)
// ---------------------------------------------------------------------------

export const NotificationEventKind = z.enum(['approval_needed', 'turn_completed', 'turn_failed'])
export type NotificationEventKind = z.infer<typeof NotificationEventKind>

export const NotificationAlertKind = z.enum(['approval_needed', 'turn_completed', 'turn_failed', 'test'])
export type NotificationAlertKind = z.infer<typeof NotificationAlertKind>

export const NotificationUrgency = z.enum(['high', 'normal'])
export type NotificationUrgency = z.infer<typeof NotificationUrgency>

export const NotificationChannelType = z.enum(['feishu', 'wecom', 'telegram', 'bark', 'webhook'])
export type NotificationChannelType = z.infer<typeof NotificationChannelType>

export const NotificationAlert = z.object({
  id: z.string().min(1),
  kind: NotificationAlertKind,
  urgency: NotificationUrgency,
  title: z.string(),
  body: z.string(),
  hubId: z.string(),
  hubName: z.string(),
  sessionId: z.string().optional(),
  sessionTitle: z.string().optional(),
  engineId: z.string().optional(),
  requestId: z.string().optional(),
  deepLink: z.string(),
  ts: z.number().int(),
})
export type NotificationAlert = z.infer<typeof NotificationAlert>

export const NotificationSettings = z.object({
  enabled: z.boolean(),
  clientPushEnabled: z.boolean(),
  events: z.array(NotificationEventKind),
  approvalDelayMs: z.number().int().min(0).max(300_000),
  minTurnDurationMs: z.number().int().min(0).max(3_600_000),
  watchHostSessions: z.boolean(),
})
export type NotificationSettings = z.infer<typeof NotificationSettings>

export const NotificationSettingsPatch = z.object({
  enabled: z.boolean().optional(),
  clientPushEnabled: z.boolean().optional(),
  events: z.array(NotificationEventKind).max(8).optional(),
  approvalDelayMs: z.number().int().min(0).max(300_000).optional(),
  minTurnDurationMs: z.number().int().min(0).max(3_600_000).optional(),
  watchHostSessions: z.boolean().optional(),
})
export type NotificationSettingsPatch = z.infer<typeof NotificationSettingsPatch>

export const NotificationChannelInput = z.object({
  id: z.string().min(1).max(64).optional(),
  name: z.string().min(1).max(80),
  type: NotificationChannelType,
  enabled: z.boolean().default(true),
  events: z.array(NotificationEventKind).max(8).optional(),
  url: z.string().max(1024).optional(),
  secret: z.string().max(512).optional(),
  clearSecret: z.boolean().optional(),
  botToken: z.string().max(512).optional(),
  chatId: z.string().max(128).optional(),
  apiBaseUrl: z.string().max(512).optional(),
})
export type NotificationChannelInput = z.infer<typeof NotificationChannelInput>

export const NotificationDeliveryRecord = z.object({
  id: z.string(),
  ts: z.number().int(),
  alertKind: NotificationAlertKind,
  targetId: z.string(),
  targetName: z.string(),
  targetType: z.string(),
  ok: z.boolean(),
  title: z.string(),
  detail: z.string().optional(),
  error: z.string().optional(),
})
export type NotificationDeliveryRecord = z.infer<typeof NotificationDeliveryRecord>

export const NotificationChannelSummary = z.object({
  id: z.string(),
  name: z.string(),
  type: NotificationChannelType,
  enabled: z.boolean(),
  events: z.array(NotificationEventKind),
  endpointPreview: z.string(),
  url: z.string().optional(),
  chatId: z.string().optional(),
  apiBaseUrl: z.string().optional(),
  hasSecret: z.boolean(),
  hasBotToken: z.boolean(),
  lastDelivery: NotificationDeliveryRecord.optional(),
})
export type NotificationChannelSummary = z.infer<typeof NotificationChannelSummary>

export const NotificationChannelTypeMeta = z.object({
  type: NotificationChannelType,
  label: z.string(),
  description: z.string(),
  requiresUrl: z.boolean(),
  supportsSecret: z.boolean(),
  requiresBotToken: z.boolean(),
})
export type NotificationChannelTypeMeta = z.infer<typeof NotificationChannelTypeMeta>

export const NotificationConfigSnapshot = z.object({
  settings: NotificationSettings,
  channels: z.array(NotificationChannelSummary),
  supportedChannelTypes: z.array(NotificationChannelTypeMeta),
  activeWatchedHostSessions: z.number().int().nonnegative(),
  connectedClientCount: z.number().int().nonnegative(),
  recentDeliveries: z.array(NotificationDeliveryRecord),
})
export type NotificationConfigSnapshot = z.infer<typeof NotificationConfigSnapshot>

export const NotificationTestResult = z.object({
  ok: z.boolean(),
  deliveredCount: z.number().int().nonnegative(),
  results: z.array(NotificationDeliveryRecord),
  snapshot: NotificationConfigSnapshot,
})
export type NotificationTestResult = z.infer<typeof NotificationTestResult>

// Device tokens are opaque bytes rendered as hexadecimal, not fixed-size identifiers.
const ApnsToken = z.string().min(2).max(512).regex(/^(?:[0-9a-fA-F]{2})+$/)
export const Methods = {
  'client.registerAttention': {
    params: z.discriminatedUnion('kind', [
      z.object({ kind: z.literal('desktop') }).strict(),
      z.object({ kind: z.enum(['android', 'iosLocal']) }).strict(),
      z.object({ kind: z.literal('ios'), token: ApnsToken, environment: z.enum(['sandbox', 'production']), foreground: z.boolean().optional() }).strict(),
    ]),
    result: z.object({ ok: z.boolean() }),
  },
  'client.unregisterAttention': {
    params: z.object({ token: ApnsToken.optional() }).strict(),
    result: z.object({ ok: z.boolean() }),
  },
  'hub.hello': {
    params: z.object({ protocolVersion: z.number().int(), token: z.string().min(8).max(1024), client: ClientInfo }),
    result: z.object({
      protocolVersion: z.number().int(),
      hub: HubInfo,
      capabilities: z.array(z.string()),
      /** Alternate addresses of this Hub (relays); only revealed after authentication. */
      relayUrls: z.array(z.string()).optional(),
      /** All connectable HTTPS endpoints (LAN, mDNS, Tailscale IP, Relays) for multi-path roaming. */
      endpoints: z.array(z.string()).optional(),
      /** Optional dynamic Hub brand configured via trusted local plugin (e.g. `{ title: "Levi" }`). */
      brand: HubBrand.optional(),
      /** Effective role bound to the authenticated bearer token (`owner` by default). */
      viewerRole: ViewerRole.optional(),
      /** Stable principal subject bound to the authenticated viewer (e.g. `owner` or `tailscale:<login>`). */
      viewerSubject: z.string().min(1).max(160).optional(),
    }),
  },
  'hub.status': {
    params: z.object({}).optional(),
    result: z.object({
      hub: HubInfo,
      slaves: z.array(SlaveInfo),
      engines: z.array(EngineInfo),
      providers: z.array(ProviderInfo),
      profiles: z.array(ProfileInfo),
      connectedClients: z.array(ConnectedClientInfo).optional(),
      brand: HubBrand.optional(),
      viewerRole: ViewerRole.optional(),
      viewerSubject: z.string().min(1).max(160).optional(),
      portals: z.array(PortalItem).optional(),
      quickActions: z.array(QuickActionSpec).optional(),
      browser: BrowserStateResult.optional(),
    }),
  },
  'portal.list': {
    params: PortalListParams.optional(),
    result: PortalListResult,
  },
  'plugin.invokeAction': {
    params: QuickActionInvokeParams,
    result: QuickActionInvokeResult,
  },
  'hub.update.status': {
    params: z.object({}).strict().optional(),
    result: HubUpdateStatus,
  },
  'hub.update.check': {
    params: HubUpdateCheckParams.optional(),
    result: HubUpdateStatus,
  },
  'hub.update.apply': {
    params: HubUpdateApplyParams.optional(),
    result: HubUpdateStatus,
  },
  'hub.update.cancel': {
    params: z.object({}).strict().optional(),
    result: HubUpdateStatus,
  },
  'hub.update.configure': {
    params: HubUpdateConfigureParams,
    result: HubUpdateStatus,
  },
  'slave.list': {
    params: z.object({}).optional(),
    result: z.object({ slaves: z.array(SlaveInfo) }),
  },
  'profile.list': {
    params: z.object({}).optional(),
    result: z.object({ profiles: z.array(ProfileInfo) }),
  },
  'profile.upsert': {
    params: z.object({ profile: ProfileInfo }),
    result: z.object({ profiles: z.array(ProfileInfo) }),
  },
  'provider.list': {
    params: z.object({}).optional(),
    result: z.object({ providers: z.array(ProviderInfo), engines: z.array(EngineInfo) }),
  },
  'provider.upsert': {
    params: z.object({ provider: ProviderConfigInput }),
    result: z.object({
      provider: ProviderInfo,
      providers: z.array(ProviderInfo),
      engines: z.array(EngineInfo),
    }),
  },
  'provider.remove': {
    params: z.object({ providerId: z.string().min(1).max(64) }),
    result: z.object({ providers: z.array(ProviderInfo), engines: z.array(EngineInfo) }),
  },
  'provider.probe': {
    params: z
      .object({
        providerId: z.string().min(1).max(64).optional(),
        provider: ProviderConfigInput.optional(),
      })
      .optional(),
    result: z.object({
      provider: ProviderInfo.optional(),
      providers: z.array(ProviderInfo),
      engines: z.array(EngineInfo),
    }),
  },
  'engine.list': {
    params: z.object({}).optional(),
    result: z.object({ engines: z.array(EngineInfo) }),
  },
  'workspace.list': {
    params: z.object({}).optional(),
    result: z.object({ workspaces: z.array(Workspace) }),
  },
  'workspace.add': {
    params: z.object({ path: z.string().min(1).max(4096) }),
    result: z.object({ workspace: Workspace, workspaces: z.array(Workspace) }),
  },
  'workspace.remove': {
    params: z.object({ path: z.string().min(1).max(4096) }),
    result: z.object({ workspaces: z.array(Workspace) }),
  },
  'host.browseDirs': {
    params: z
      .object({
        path: z.string().max(4096).optional(),
      })
      .optional(),
    result: HostDirBrowseResult,
  },
  'host.createDir': { params: FsMkdirParams, result: HostDirBrowseResult },
  'workspace.files': {
    params: z.object({
      path: z.string().min(1).max(4096),
      query: z.string().max(200).optional(),
      limit: z.number().int().min(1).max(200).optional(),
    }),
    result: WorkspaceFilesResult,
  },
  'fs.list': {
    params: z.object({ path: z.string().min(1).max(4096) }),
    result: z.object({ path: z.string(), entries: z.array(FsEntry) }),
  },
  'fs.read': {
    params: z.object({
      path: z.string().min(1).max(4096),
      imagePreview: z.boolean().optional(),
      imageThumbnail: z.boolean().optional(),
    }),
    result: z.object({
      path: z.string(),
      content: z.string(),
      truncated: z.boolean(),
      imageBase64: z.string().optional(),
    }),
  },
  'fs.mkdir': {
    params: FsMkdirParams,
    result: z.object({
      path: z.string(),
      entry: FsEntry,
      workspaces: z.array(Workspace).optional(),
    }),
  },
  'session.list': {
    params: z.object({ engineId: z.string().optional() }).optional(),
    result: z.object({ sessions: z.array(SessionMeta) }),
  },
  'session.search': {
    params: SessionSearchParamsSchema,
    result: SessionSearchResult,
  },
  'share.preview': { params: SharePreviewParams, result: SharePreview },
  'share.create': { params: ShareCreateParams, result: ShareCreated },
  'share.read': { params: ShareRef, result: SharedConversation },
  'share.revoke': { params: ShareRef, result: z.object({ ok: z.literal(true) }) },
  'session.create': {
    params: z.object({
      engineId: z.string(),
      cwd: z.string().max(4096),
      workspaces: z.array(z.string().min(1).max(4096)).max(12).optional(),
      useWorktree: z.boolean().optional(),
      worktreeBranch: z.string().max(80).optional(),
      title: z.string().max(200).optional(),
      providerId: z.string().optional(),
      modelId: z.string().optional(),
      reasoningEffort: ReasoningEffort.optional(),
      mode: SessionMode.optional(),
      topicId: z.string().min(1).max(64).optional(),
      topicRole: TopicRole.optional(),
      topicIntent: TopicIntent.optional(),
      skipTopicContext: z.boolean().optional(),
    }),
    result: z.object({ session: SessionMeta }),
  },
  'session.prompt': {
    params: sessionPromptParams.extend({ answerTo: z.string().min(1).optional() }),
    result: z.object({ turnId: z.string() }),
  },
  'session.handoffPrompt': {
    params: sessionPromptParams.extend({ engineId: z.string().min(1) }),
    result: z.object({ turnId: z.string() }),
  },
  'session.cancel': {
    params: z.object({ sessionId: z.string() }),
    result: z.object({ ok: z.literal(true) }),
  },
  'session.stopSubagent': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      subagentId: z.string().min(1).max(512),
      stopToken: z.string().min(1).max(128),
    }),
    result: z.object({ ok: z.literal(true) }),
  },
  'session.cancelQueued': {
    params: SessionCancelQueuedParamsSchema,
    result: SessionCancelQueuedResultSchema,
  },
  'session.editQueued': {
    params: SessionEditQueuedParamsSchema,
    result: SessionEditQueuedResultSchema,
  },
  'session.sendQueuedNow': {
    params: SessionSendQueuedNowParamsSchema,
    result: SessionSendQueuedNowResultSchema,
  },
  'session.setModel': {
    params: z.object({
      sessionId: z.string(),
      providerId: z.string().optional(),
      modelId: z.string(),
      reasoningEffort: ReasoningEffort.optional(),
      mode: SessionMode.optional(),
    }),
    result: z.object({ session: SessionMeta }),
  },
  'session.setMode': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      mode: SessionMode,
    }),
    result: z.object({ session: SessionMeta }),
  },
  'session.setEffort': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      reasoningEffort: ReasoningEffort,
    }),
    result: z.object({ session: SessionMeta }),
  },
  'session.compact': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      instructions: z.string().max(2000).optional(),
    }),
    result: z.object({ ok: z.literal(true) }),
  },
  'session.forkPreview': {
    params: SessionForkPreviewParams,
    result: SessionForkPreviewResult,
  },
  'session.fork': {
    params: SessionForkParams,
    result: SessionForkResult,
  },
  'session.forkPoints': {
    params: z.object({ sessionId: z.string().min(1).max(256) }),
    result: z.object({ messageIds: z.array(z.string()) }),
  },
  // A separate method fails closed on older Hubs that would strip an unknown parameter from session.fork.
  'session.forkAt': {
    params: SessionForkParams.required({ beforeMessageId: true }),
    result: SessionForkResult,
  },
  'session.rename': {
    params: z.object({ sessionId: z.string().min(1).max(256), title: z.string().max(160) }),
    result: z.object({ session: SessionMeta }),
  },
  'session.setWorkspace': {
    params: z.object({ sessionId: z.string().min(1).max(256), cwd: z.string().max(4096) }),
    result: z.object({ session: SessionMeta, workspaces: z.array(Workspace).optional() }),
  },
  'session.regenerateTitle': {
    params: z.object({ sessionId: z.string().min(1).max(256) }),
    result: z.object({ session: SessionMeta }),
  },
  'session.archive': {
    params: z.object({ sessionId: z.string().min(1).max(256), archived: z.boolean() }),
    result: z.object({ session: SessionMeta }),
  },
  'session.close': {
    params: z.object({ sessionId: z.string() }),
    result: z.object({ ok: z.literal(true) }),
  },
  'artifact.list': {
    params: z.object({ sessionId: z.string().min(1).max(256) }),
    result: z.object({ sessionId: z.string(), artifacts: z.array(ArtifactInfo) }),
  },
  'artifact.read': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      artifactId: z.string().min(1).max(512),
    }),
    result: ArtifactContentResult,
  },
  'stream.subscribe': {
    params: z.object({
      sessionId: z.string(),
      afterSeq: z.number().int().min(-1),
      beforeSeq: z.number().int().optional(),
      aroundSeq: z.number().int().min(0).optional(),
      limit: z.number().int().min(1).max(2000).optional(),
    }),
    result: z.object({
      session: SessionMeta,
      events: z.array(AgentEvent),
      truncated: z.boolean(),
      earliestSeq: z.number().int().optional(),
      hasMoreBefore: z.boolean().optional(),
      hasMoreAfter: z.boolean().optional(),
      latestPlan: z.array(PlanEntry).optional(),
    }),
  },
  'stream.unsubscribe': {
    params: z.object({ sessionId: z.string() }),
    result: z.object({ ok: z.literal(true) }),
  },
  'approval.respond': {
    params: z.object({
      sessionId: z.string(),
      requestId: z.string(),
      optionId: z.string().nullish(),
      optionIds: z.array(z.string()).max(64).optional(),
      customInput: z.string().max(4000).optional(),
    }),
    result: z.object({ ok: z.literal(true) }),
  },
  'checkpoint.list': {
    params: z.object({ sessionId: z.string() }),
    result: z.object({ checkpoints: z.array(CheckpointInfo) }),
  },
  'checkpoint.create': {
    params: z.object({ sessionId: z.string(), label: z.string().max(120).optional() }),
    result: z.object({ checkpoint: CheckpointInfo }),
  },
  'checkpoint.restore': {
    params: z.object({ sessionId: z.string(), checkpointId: z.string() }),
    result: z.object({ ok: z.literal(true) }),
  },
  'usage.summary': {
    params: z
      .object({
        days: z.number().int().min(1).max(90).optional(),
        engineId: z.string().optional(),
        forceRefresh: z.boolean().optional(),
      })
      .optional(),
    result: UsageSummaryResult,
  },
  'usage.quota': {
    params: z
      .object({
        forceRefresh: z.boolean().optional(),
      })
      .optional(),
    result: UsageQuotaResult,
  },
  'usage.session': {
    params: z.object({ sessionId: z.string().min(1) }),
    result: SessionUsageResult,
  },
  'usage.proxy': {
    params: z.object({}).optional(),
    result: ProxyUsageResult,
  },
  'git.status': {
    params: z.object({ path: z.string().min(1) }),
    result: GitStatusResult,
  },
  'git.diff': {
    params: z.object({
      path: z.string().min(1),
      filePath: z.string().optional(),
      baseCommitSha: z.string().max(40).optional(),
    }),
    result: GitDiffResult,
  },
  'git.stage': {
    params: z.object({
      path: z.string().min(1),
      filePath: z.string().min(1).max(4096).optional(),
      all: z.boolean().optional(),
    }),
    result: GitMutationStatusResult,
  },
  'git.unstage': {
    params: z.object({
      path: z.string().min(1),
      filePath: z.string().min(1).max(4096).optional(),
      all: z.boolean().optional(),
    }),
    result: GitMutationStatusResult,
  },
  'git.discard': {
    params: z.object({
      path: z.string().min(1),
      filePath: z.string().min(1).max(4096),
    }),
    result: GitMutationStatusResult,
  },
  'git.commit': {
    params: z.object({
      path: z.string().min(1),
      message: z.string().min(1).max(2000),
      stageAll: z.boolean().optional(),
    }),
    result: GitCommitResult,
  },
  'git.push': {
    params: z.object({
      path: z.string().min(1),
      setUpstream: z.boolean().optional(),
    }),
    result: GitPushResult,
  },
  'git.createPr': {
    params: z.object({
      path: z.string().min(1),
      title: z.string().min(1).max(200),
      body: z.string().max(16_000).optional(),
      base: z.string().min(1).max(200).optional(),
      draft: z.boolean().optional(),
    }),
    result: GitCreatePrResult,
  },
  'git.applyWorktree': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      mode: GitApplyWorktreeMode.optional(),
    }),
    result: GitApplyWorktreeResult,
  },
  'github.prList': {
    params: z.object({
      path: z.string().min(1),
      state: GitHubPrListStateFilter.optional(),
      limit: z.number().int().min(1).max(50).optional(),
    }),
    result: GitHubPrListResult,
  },
  'github.prDetail': {
    params: z.object({
      path: z.string().min(1),
      number: z.number().int().positive().optional(),
    }),
    result: GitHubPrDetailResult,
  },
  'github.prDiff': {
    params: z.object({
      path: z.string().min(1),
      number: z.number().int().positive(),
      filePath: z.string().min(1).max(4096).optional(),
    }),
    result: GitHubPrDiffResult,
  },
  'github.checkLog': {
    params: z.object({
      path: z.string().min(1),
      runId: z.string().min(1).max(64),
      jobId: z.string().min(1).max(64).optional(),
    }),
    result: GitHubCheckLogResult,
  },
  'github.rerunFailed': {
    params: z.object({
      path: z.string().min(1),
      runId: z.string().min(1).max(64),
    }),
    result: GitHubActionResult,
  },
  'github.prReviewSubmit': {
    params: z.object({
      path: z.string().min(1),
      number: z.number().int().positive(),
      event: GitHubReviewEvent,
      body: z.string().max(32_000).optional(),
      comments: z.array(GitHubInlineReviewCommentInput).max(50).optional(),
    }),
    result: GitHubActionResult,
  },
  'github.prThreadReply': {
    params: z.object({
      path: z.string().min(1),
      threadId: z.string().min(1).max(256),
      body: z.string().min(1).max(16_000),
    }),
    result: GitHubActionResult,
  },
  'github.prThreadResolve': {
    params: z.object({
      path: z.string().min(1),
      threadId: z.string().min(1).max(256),
      resolved: z.boolean(),
    }),
    result: GitHubActionResult,
  },
  'github.prMerge': {
    params: z.object({
      path: z.string().min(1),
      number: z.number().int().positive(),
      method: GitHubMergeMethod.optional(),
      deleteBranch: z.boolean().optional(),
      auto: z.boolean().optional(),
    }),
    result: GitHubActionResult,
  },
  'automation.list': {
    params: z.object({}).optional(),
    result: z.object({
      automations: z.array(AutomationDefinition),
      inboxCount: z.number().int().nonnegative(),
      runningCount: z.number().int().nonnegative(),
      hostTimezone: z.string(),
    }),
  },
  'automation.upsert': {
    params: z.object({
      automation: AutomationInput,
    }),
    result: z.object({
      automation: AutomationDefinition,
      automations: z.array(AutomationDefinition),
    }),
  },
  'automation.delete': {
    params: z.object({
      automationId: z.string().min(1).max(64),
    }),
    result: z.object({
      ok: z.literal(true),
      automations: z.array(AutomationDefinition),
    }),
  },
  'automation.toggle': {
    params: z.object({
      automationId: z.string().min(1).max(64),
      enabled: z.boolean(),
    }),
    result: z.object({
      automation: AutomationDefinition,
    }),
  },
  'automation.runNow': {
    params: z.object({
      automationId: z.string().min(1).max(64),
    }),
    result: z.object({
      run: AutomationRun,
    }),
  },
  'automation.cancelRun': {
    params: z.object({
      runId: z.string().min(1).max(64),
    }),
    result: z.object({
      run: AutomationRun,
    }),
  },
  'automation.runs': {
    params: z
      .object({
        automationId: z.string().min(1).max(64).optional(),
        onlyInbox: z.boolean().optional(),
        limit: z.number().int().min(1).max(200).optional(),
      })
      .optional(),
    result: z.object({
      runs: z.array(AutomationRun),
      inboxCount: z.number().int().nonnegative(),
    }),
  },
  'automation.markReviewed': {
    params: z.object({
      runId: z.string().min(1).max(64).optional(),
      all: z.boolean().optional(),
    }),
    result: z.object({
      ok: z.literal(true),
      inboxCount: z.number().int().nonnegative(),
      updatedRunIds: z.array(z.string()),
    }),
  },
  'terminal.open': {
    params: TerminalOpenParams,
    result: TerminalOpenResult,
  },
  'terminal.list': {
    params: TerminalListParams.optional(),
    result: TerminalListResult,
  },
  'terminal.write': {
    params: TerminalWriteParams,
    result: z.object({ ok: z.literal(true) }),
  },
  'terminal.resize': {
    params: TerminalResizeParams,
    result: z.object({ ok: z.literal(true) }),
  },
  'terminal.close': {
    params: TerminalCloseParams,
    result: z.object({ ok: z.literal(true) }),
  },
  'browser.list': {
    params: BrowserListParams.optional(),
    result: BrowserStateResult,
  },
  'browser.select': {
    params: BrowserSelectParams,
    result: BrowserStateResult,
  },
  'browser.upsertCustom': {
    params: BrowserUpsertCustomParams,
    result: BrowserUpsertCustomResult,
  },
  'browser.removeCustom': {
    params: BrowserRemoveCustomParams,
    result: BrowserStateResult,
  },
  'notification.getConfig': {
    params: z.object({}).optional(),
    result: NotificationConfigSnapshot,
  },
  'notification.updateSettings': {
    params: NotificationSettingsPatch,
    result: NotificationConfigSnapshot,
  },
  'notification.upsertChannel': {
    params: z.object({ channel: NotificationChannelInput }),
    result: z.object({
      channel: NotificationChannelSummary,
      snapshot: NotificationConfigSnapshot,
    }),
  },
  'notification.removeChannel': {
    params: z.object({ channelId: z.string().min(1).max(64) }),
    result: NotificationConfigSnapshot,
  },
  'notification.test': {
    params: z
      .object({
        channelId: z.string().min(1).max(64).optional(),
        includeClientPush: z.boolean().optional(),
      })
      .optional(),
    result: NotificationTestResult,
  },
  'topic.list': {
    params: z
      .object({
        workspace: z.string().max(4096).optional(),
        includeArchived: z.boolean().optional(),
      })
      .optional(),
    result: z.object({ topics: z.array(TopicSummary) }),
  },
  'topic.get': {
    params: z.object({ topicId: z.string().min(1).max(64) }),
    result: z.object({ topic: TopicDetail }),
  },
  'topic.create': {
    params: z.object({
      title: z.string().min(1).max(160),
      goal: z.string().max(1000).optional(),
      primaryWorkspace: z.string().min(1).max(4096),
      linkedWorkspaces: z.array(z.string().min(1).max(4096)).max(32).optional(),
      briefPath: z.string().max(4096).optional(),
      pinned: z.boolean().optional(),
      links: z.array(TopicExternalLink).max(64).optional(),
      sessionIds: z.array(z.string().min(1).max(256)).max(128).optional(),
    }),
    result: z.object({
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.update': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      title: z.string().min(1).max(160).optional(),
      goal: z.string().max(1000).optional(),
      primaryWorkspace: z.string().min(1).max(4096).optional(),
      linkedWorkspaces: z.array(z.string().min(1).max(4096)).max(32).optional(),
      briefPath: z.string().max(4096).optional(),
      clearBriefPath: z.boolean().optional(),
      briefContent: z.string().max(131072).optional(),
      status: TopicStatus.optional(),
      pinned: z.boolean().optional(),
      activeWriterSessionId: z.string().min(1).max(256).optional(),
      clearActiveWriter: z.boolean().optional(),
      links: z.array(TopicExternalLink).max(64).optional(),
    }),
    result: z.object({
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.delete': {
    params: z.object({ topicId: z.string().min(1).max(64) }),
    result: z.object({
      ok: z.literal(true),
      topics: z.array(TopicSummary),
    }),
  },
  'topic.bindSession': {
    params: z.object({
      sessionId: z.string().min(1).max(256),
      topicId: z.string().max(64).optional(),
      role: TopicRole.optional(),
      clearRole: z.boolean().optional(),
    }),
    result: z.object({
      session: SessionMeta,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.upsertDecision': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      decision: TopicDecisionInput,
    }),
    result: z.object({
      decision: TopicDecision,
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.deleteDecision': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      decisionId: z.string().min(1).max(64),
    }),
    result: z.object({
      ok: z.literal(true),
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.upsertItem': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      item: TopicItemInput,
    }),
    result: z.object({
      item: TopicItem,
      unlockedItemIds: z.array(z.string()),
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.deleteItem': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      itemId: z.string().min(1).max(64),
    }),
    result: z.object({
      ok: z.literal(true),
      topic: TopicDetail,
      topics: z.array(TopicSummary),
    }),
  },
  'topic.composeContext': {
    params: z.object({
      sessionId: z.string().min(1).max(256).optional(),
      topicId: z.string().min(1).max(64),
      intent: TopicIntent.optional(),
      includeBrief: z.boolean().optional(),
      focus: z.string().max(1000).optional(),
    }),
    result: TopicContextPreview,
  },
  'topic.extractUpdates': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      sessionId: z.string().min(1).max(256),
    }),
    result: TopicExtractedUpdates,
  },
  'topic.discoverBriefs': {
    params: z
      .object({
        workspace: z.string().max(4096).optional(),
      })
      .optional(),
    result: z.object({ briefs: z.array(DiscoveredTopicBrief) }),
  },
  'topic.syncToSession': {
    params: z.object({
      topicId: z.string().min(1).max(64),
      sessionId: z.string().min(1).max(256),
      intent: TopicIntent.optional(),
      focus: z.string().max(1000).optional(),
      clear: z.boolean().optional(),
    }),
    result: z.object({
      ok: z.literal(true),
      cleared: z.boolean().optional(),
      preview: TopicContextPreview.optional(),
    }),
  },
} as const

export type MethodName = keyof typeof Methods
export type MethodParams<M extends MethodName> = z.infer<(typeof Methods)[M]['params']>
export type MethodResult<M extends MethodName> = z.infer<(typeof Methods)[M]['result']>

// ---------------------------------------------------------------------------
// Notifications (Hub → App)
// ---------------------------------------------------------------------------

export const Notifications = {
  /** A new event for a subscribed session. */
  'stream.event': z.object({ event: AgentEvent }),
  /** Session metadata changed (title/state/model). Sent to all authenticated clients. */
  'session.updated': z.object({ session: SessionMeta }),
  /** Scheduled automations list / inbox counters updated. */
  'automation.updated': z.object({
    automations: z.array(AutomationDefinition),
    inboxCount: z.number().int().nonnegative(),
    runningCount: z.number().int().nonnegative(),
  }),
  /** A single automation run progressed or completed. */
  'automation.runUpdated': z.object({
    run: AutomationRun,
    inboxCount: z.number().int().nonnegative(),
    runningCount: z.number().int().nonnegative(),
  }),
  /** Registered or discovered workspace directories changed. Sent to all authenticated clients. */
  'workspaces.updated': z.object({ workspaces: z.array(Workspace) }),
  /** Host Hub self-update state progressed or completed. Sent to all authenticated clients. */
  'hub.update.changed': z.object({ status: HubUpdateStatus }),
  /** Raw PTY output chunk for an active terminal session. */
  'terminal.output': TerminalOutputNotification,
  /** PTY process terminated for a terminal session. */
  'terminal.exited': TerminalExitedNotification,
  /** Host browser providers or active selection changed. Sent to all authenticated clients. */
  'browser.updated': BrowserStateResult,
  /** Cross-session alert pushed to authenticated owner clients for native OS notifications. */
  'notification.push': z.object({ alert: NotificationAlert }),
  /** Work topics list or counters changed. Sent to authenticated owner clients. */
  'topics.updated': z.object({ topics: z.array(TopicSummary) }),
} as const

export type NotificationName = keyof typeof Notifications
export type NotificationParams<N extends NotificationName> = z.infer<(typeof Notifications)[N]>
