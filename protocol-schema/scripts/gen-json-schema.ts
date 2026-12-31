import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { z } from 'zod'
import {
  PROTOCOL_VERSION,
  HUB_SELF_UPDATE_CAPABILITY,
  HubRuntimeMode,
  HubUpdatePhase,
  HubUpdateApplyMode,
  HubUpdateStatus,
  HubUpdateCheckParams,
  HubUpdateApplyParams,
  HubUpdateConfigureParams,
  AgentEvent,
  HubInfo,
  SlaveInfo,
  ConnectedClientInfo,
  SlashCommandSource,
  SlashCommandInfo,
  EngineInfo,
  ReasoningEffort,
  ProviderInfo,
  ProviderConfigInput,
  ProfileInfo,
  Workspace,
  HostDirEntry,
  HostDirBrowseResult,
  SessionWorktreeInfo,
  AutomationSessionRef,
  SESSION_MEMORY_FORK_CAPABILITY,
  SESSION_CURSOR_FORK_CAPABILITY,
  WORK_TOPICS_CAPABILITY,
  TOPIC_CHANGES_CAPABILITY,
  TopicStatus,
  TopicRole,
  TopicIntent,
  TopicDecisionStatus,
  TopicItemStatus,
  TopicItemPriority,
  TopicItemKind,
  TopicEvidenceRef,
  TopicExternalLink,
  TopicDecision,
  TopicDecisionInput,
  TopicItem,
  TopicItemInput,
  TopicSummary,
  TopicDetail,
  TopicContextPreview,
  TopicExtractedDecisionDraft,
  TopicExtractedItemDraft,
  TopicExtractedUpdates,
  DiscoveredTopicBriefKind,
  DiscoveredTopicBrief,
  SessionForkStrategy,
  SessionForkMemorySource,
  SessionForkOrigin,
  SessionForkPreviewParams,
  SessionForkPreviewResult,
  SessionForkParams,
  SessionForkResult,
  SubagentSummary,
  SessionMeta,
  AutomationScheduleKind,
  AutomationWorkspaceStrategy,
  AutomationSessionStrategy,
  AutomationPermissionPolicy,
  AutomationOverlapPolicy,
  AutomationMissedRunPolicy,
  AutomationNotifyPolicy,
  AutomationTriggerSource,
  AutomationRunStatus,
  AutomationSchedule,
  AutomationInput,
  AutomationDefinition,
  AutomationRun,
  ArtifactKind,
  ArtifactSource,
  ArtifactInfo,
  ArtifactContentResult,
  AssistantMessagePhase,
  InteractionKind,
  SearchRoleFilter,
  SessionSearchMatch,
  SessionSearchHit,
  SessionSearchResult,
  UsageTotals,
  HourlyUsageEntry,
  TodayUsageSummary,
  UsageSummaryResult,
  UsageQuotaResult,
  SessionUsageResult,
  ProxyUsageResult,
  GitChangedFileEntry,
  GitStatusResult,
  GitDiffResult,
  GitMutationStatusResult,
  GitCommitResult,
  GitPushResult,
  GitCreatePrResult,
  GitApplyWorktreeMode,
  GitApplyWorktreeResult,
  GitHubPrState,
  GitHubPrListStateFilter,
  GitHubReviewDecision,
  GitHubMergeableState,
  GitHubCheckBucket,
  GitHubMergeMethod,
  GitHubReviewEvent,
  GitHubDiffSide,
  GitHubCheckSummary,
  GitHubPrCheckRun,
  GitHubPrReview,
  GitHubReviewComment,
  GitHubReviewThread,
  GitHubPrCommit,
  GitHubPrChangedFile,
  GitHubPrSummary,
  GitHubPrDetail,
  GitHubPrListResult,
  GitHubPrDetailResult,
  GitHubPrDiffResult,
  GitHubCheckLogResult,
  GitHubInlineReviewCommentInput,
  GitHubActionResult,
  TERMINAL_CAPABILITY,
  TerminalLaunchMode,
  TerminalTargetKind,
  TerminalSessionInfo,
  TerminalOpenParams,
  TerminalOpenResult,
  TerminalListParams,
  TerminalListResult,
  TerminalWriteParams,
  TerminalResizeParams,
  TerminalCloseParams,
  TerminalOutputNotification,
  TerminalExitedNotification,
  HUB_PLUGINS_CAPABILITY,
  ViewerRole,
  HubBrand,
  GrantOption,
  GrantSpec,
  PortalChannel,
  PortalHealthArchiveGroup,
  PortalHealthArchiveSpec,
  PortalHealthState,
  PortalItem,
  QuickActionFieldKind,
  QuickActionFieldOption,
  QuickActionField,
  QuickActionSpec,
  PortalListParams,
  PortalListResult,
  QuickActionInvokeParams,
  QuickActionInvokeResult,
  BROWSER_CAPABILITY,
  BrowserProviderKind,
  BrowserCustomProviderKind,
  BrowserProviderInfo,
  BrowserCustomProviderInput,
  BrowserStateResult,
  BrowserListParams,
  BrowserSelectParams,
  BrowserUpsertCustomParams,
  BrowserUpsertCustomResult,
  BrowserRemoveCustomParams,
  NotificationEventKind,
  NotificationAlertKind,
  NotificationUrgency,
  NotificationChannelType,
  NotificationAlert,
  NotificationSettings,
  NotificationSettingsPatch,
  NotificationChannelInput,
  NotificationDeliveryRecord,
  NotificationChannelSummary,
  NotificationChannelTypeMeta,
  NotificationConfigSnapshot,
  NotificationTestResult,
  RpcRequest,
  RpcResponse,
  RpcNotification,
  Methods,
  Notifications,
} from '../src/index.ts'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const pkgRoot = path.resolve(__dirname, '..')
const repoRoot = path.resolve(pkgRoot, '..')

const args = process.argv.slice(2)
if (args.length && !(args.length === 1 && args[0] === '--check')) {
  throw new Error('Usage: gen [--check]')
}
const checkOnly = args[0] === '--check'

// 1. JSON Schema bundle
const bundle = {
  $schema: 'https://json-schema.org/draft/2020-12/schema',
  protocolVersion: PROTOCOL_VERSION,
  definitions: {
    HubInfo: z.toJSONSchema(HubInfo),
    HubRuntimeMode: z.toJSONSchema(HubRuntimeMode),
    HubUpdatePhase: z.toJSONSchema(HubUpdatePhase),
    HubUpdateApplyMode: z.toJSONSchema(HubUpdateApplyMode),
    HubUpdateStatus: z.toJSONSchema(HubUpdateStatus),
    HubUpdateCheckParams: z.toJSONSchema(HubUpdateCheckParams),
    HubUpdateApplyParams: z.toJSONSchema(HubUpdateApplyParams),
    HubUpdateConfigureParams: z.toJSONSchema(HubUpdateConfigureParams),
    SlaveInfo: z.toJSONSchema(SlaveInfo),
    ConnectedClientInfo: z.toJSONSchema(ConnectedClientInfo),
    SlashCommandSource: z.toJSONSchema(SlashCommandSource),
    SlashCommandInfo: z.toJSONSchema(SlashCommandInfo),
    ViewerRole: z.toJSONSchema(ViewerRole),
    HubBrand: z.toJSONSchema(HubBrand),
    GrantOption: z.toJSONSchema(GrantOption),
    GrantSpec: z.toJSONSchema(GrantSpec),
    PortalChannel: z.toJSONSchema(PortalChannel),
    PortalHealthArchiveGroup: z.toJSONSchema(PortalHealthArchiveGroup),
    PortalHealthArchiveSpec: z.toJSONSchema(PortalHealthArchiveSpec),
    PortalHealthState: z.toJSONSchema(PortalHealthState),
    PortalItem: z.toJSONSchema(PortalItem),
    QuickActionFieldKind: z.toJSONSchema(QuickActionFieldKind),
    QuickActionFieldOption: z.toJSONSchema(QuickActionFieldOption),
    QuickActionField: z.toJSONSchema(QuickActionField),
    QuickActionSpec: z.toJSONSchema(QuickActionSpec),
    PortalListParams: z.toJSONSchema(PortalListParams),
    PortalListResult: z.toJSONSchema(PortalListResult),
    QuickActionInvokeParams: z.toJSONSchema(QuickActionInvokeParams),
    QuickActionInvokeResult: z.toJSONSchema(QuickActionInvokeResult),
    EngineInfo: z.toJSONSchema(EngineInfo),
    ProviderInfo: z.toJSONSchema(ProviderInfo),
    ProviderConfigInput: z.toJSONSchema(ProviderConfigInput),
    ProfileInfo: z.toJSONSchema(ProfileInfo),
    Workspace: z.toJSONSchema(Workspace),
    HostDirEntry: z.toJSONSchema(HostDirEntry),
    HostDirBrowseResult: z.toJSONSchema(HostDirBrowseResult),
    SessionWorktreeInfo: z.toJSONSchema(SessionWorktreeInfo),
    AutomationSessionRef: z.toJSONSchema(AutomationSessionRef),
    SessionForkStrategy: z.toJSONSchema(SessionForkStrategy),
    SessionForkMemorySource: z.toJSONSchema(SessionForkMemorySource),
    SessionForkOrigin: z.toJSONSchema(SessionForkOrigin),
    SessionForkPreviewParams: z.toJSONSchema(SessionForkPreviewParams),
    SessionForkPreviewResult: z.toJSONSchema(SessionForkPreviewResult),
    SessionForkParams: z.toJSONSchema(SessionForkParams),
    SessionForkResult: z.toJSONSchema(SessionForkResult),
    SubagentSummary: z.toJSONSchema(SubagentSummary),
    SessionMeta: z.toJSONSchema(SessionMeta),
    AutomationScheduleKind: z.toJSONSchema(AutomationScheduleKind),
    AutomationWorkspaceStrategy: z.toJSONSchema(AutomationWorkspaceStrategy),
    AutomationSessionStrategy: z.toJSONSchema(AutomationSessionStrategy),
    AutomationPermissionPolicy: z.toJSONSchema(AutomationPermissionPolicy),
    AutomationOverlapPolicy: z.toJSONSchema(AutomationOverlapPolicy),
    AutomationMissedRunPolicy: z.toJSONSchema(AutomationMissedRunPolicy),
    AutomationNotifyPolicy: z.toJSONSchema(AutomationNotifyPolicy),
    AutomationTriggerSource: z.toJSONSchema(AutomationTriggerSource),
    AutomationRunStatus: z.toJSONSchema(AutomationRunStatus),
    AutomationSchedule: z.toJSONSchema(AutomationSchedule),
    AutomationInput: z.toJSONSchema(AutomationInput),
    AutomationDefinition: z.toJSONSchema(AutomationDefinition),
    AutomationRun: z.toJSONSchema(AutomationRun),
    ArtifactKind: z.toJSONSchema(ArtifactKind),
    ArtifactSource: z.toJSONSchema(ArtifactSource),
    ArtifactInfo: z.toJSONSchema(ArtifactInfo),
    ArtifactContentResult: z.toJSONSchema(ArtifactContentResult),
    AssistantMessagePhase: z.toJSONSchema(AssistantMessagePhase),
    InteractionKind: z.toJSONSchema(InteractionKind),
    SearchRoleFilter: z.toJSONSchema(SearchRoleFilter),
    SessionSearchMatch: z.toJSONSchema(SessionSearchMatch),
    SessionSearchHit: z.toJSONSchema(SessionSearchHit),
    SessionSearchResult: z.toJSONSchema(SessionSearchResult),
    UsageTotals: z.toJSONSchema(UsageTotals),
    HourlyUsageEntry: z.toJSONSchema(HourlyUsageEntry),
    TodayUsageSummary: z.toJSONSchema(TodayUsageSummary),
    UsageSummaryResult: z.toJSONSchema(UsageSummaryResult),
    UsageQuotaResult: z.toJSONSchema(UsageQuotaResult),
    SessionUsageResult: z.toJSONSchema(SessionUsageResult),
    ProxyUsageResult: z.toJSONSchema(ProxyUsageResult),
    GitChangedFileEntry: z.toJSONSchema(GitChangedFileEntry),
    GitStatusResult: z.toJSONSchema(GitStatusResult),
    GitDiffResult: z.toJSONSchema(GitDiffResult),
    GitMutationStatusResult: z.toJSONSchema(GitMutationStatusResult),
    GitCommitResult: z.toJSONSchema(GitCommitResult),
    GitPushResult: z.toJSONSchema(GitPushResult),
    GitCreatePrResult: z.toJSONSchema(GitCreatePrResult),
    GitApplyWorktreeMode: z.toJSONSchema(GitApplyWorktreeMode),
    GitApplyWorktreeResult: z.toJSONSchema(GitApplyWorktreeResult),
    GitHubPrState: z.toJSONSchema(GitHubPrState),
    GitHubPrListStateFilter: z.toJSONSchema(GitHubPrListStateFilter),
    GitHubReviewDecision: z.toJSONSchema(GitHubReviewDecision),
    GitHubMergeableState: z.toJSONSchema(GitHubMergeableState),
    GitHubCheckBucket: z.toJSONSchema(GitHubCheckBucket),
    GitHubMergeMethod: z.toJSONSchema(GitHubMergeMethod),
    GitHubReviewEvent: z.toJSONSchema(GitHubReviewEvent),
    GitHubDiffSide: z.toJSONSchema(GitHubDiffSide),
    GitHubCheckSummary: z.toJSONSchema(GitHubCheckSummary),
    GitHubPrCheckRun: z.toJSONSchema(GitHubPrCheckRun),
    GitHubPrReview: z.toJSONSchema(GitHubPrReview),
    GitHubReviewComment: z.toJSONSchema(GitHubReviewComment),
    GitHubReviewThread: z.toJSONSchema(GitHubReviewThread),
    GitHubPrCommit: z.toJSONSchema(GitHubPrCommit),
    GitHubPrChangedFile: z.toJSONSchema(GitHubPrChangedFile),
    GitHubPrSummary: z.toJSONSchema(GitHubPrSummary),
    GitHubPrDetail: z.toJSONSchema(GitHubPrDetail),
    GitHubPrListResult: z.toJSONSchema(GitHubPrListResult),
    GitHubPrDetailResult: z.toJSONSchema(GitHubPrDetailResult),
    GitHubPrDiffResult: z.toJSONSchema(GitHubPrDiffResult),
    GitHubCheckLogResult: z.toJSONSchema(GitHubCheckLogResult),
    GitHubInlineReviewCommentInput: z.toJSONSchema(GitHubInlineReviewCommentInput),
    GitHubActionResult: z.toJSONSchema(GitHubActionResult),
    TerminalLaunchMode: z.toJSONSchema(TerminalLaunchMode),
    TerminalTargetKind: z.toJSONSchema(TerminalTargetKind),
    TerminalSessionInfo: z.toJSONSchema(TerminalSessionInfo),
    TerminalOpenParams: z.toJSONSchema(TerminalOpenParams),
    TerminalOpenResult: z.toJSONSchema(TerminalOpenResult),
    TerminalListParams: z.toJSONSchema(TerminalListParams),
    TerminalListResult: z.toJSONSchema(TerminalListResult),
    TerminalWriteParams: z.toJSONSchema(TerminalWriteParams),
    TerminalResizeParams: z.toJSONSchema(TerminalResizeParams),
    TerminalCloseParams: z.toJSONSchema(TerminalCloseParams),
    TerminalOutputNotification: z.toJSONSchema(TerminalOutputNotification),
    TerminalExitedNotification: z.toJSONSchema(TerminalExitedNotification),
    BrowserProviderKind: z.toJSONSchema(BrowserProviderKind),
    BrowserCustomProviderKind: z.toJSONSchema(BrowserCustomProviderKind),
    BrowserProviderInfo: z.toJSONSchema(BrowserProviderInfo),
    BrowserCustomProviderInput: z.toJSONSchema(BrowserCustomProviderInput),
    BrowserStateResult: z.toJSONSchema(BrowserStateResult),
    BrowserListParams: z.toJSONSchema(BrowserListParams),
    BrowserSelectParams: z.toJSONSchema(BrowserSelectParams),
    BrowserUpsertCustomParams: z.toJSONSchema(BrowserUpsertCustomParams),
    BrowserUpsertCustomResult: z.toJSONSchema(BrowserUpsertCustomResult),
    BrowserRemoveCustomParams: z.toJSONSchema(BrowserRemoveCustomParams),
    NotificationEventKind: z.toJSONSchema(NotificationEventKind),
    NotificationAlertKind: z.toJSONSchema(NotificationAlertKind),
    NotificationUrgency: z.toJSONSchema(NotificationUrgency),
    NotificationChannelType: z.toJSONSchema(NotificationChannelType),
    NotificationAlert: z.toJSONSchema(NotificationAlert),
    NotificationSettings: z.toJSONSchema(NotificationSettings),
    NotificationSettingsPatch: z.toJSONSchema(NotificationSettingsPatch),
    NotificationChannelInput: z.toJSONSchema(NotificationChannelInput),
    NotificationDeliveryRecord: z.toJSONSchema(NotificationDeliveryRecord),
    NotificationChannelSummary: z.toJSONSchema(NotificationChannelSummary),
    NotificationChannelTypeMeta: z.toJSONSchema(NotificationChannelTypeMeta),
    NotificationConfigSnapshot: z.toJSONSchema(NotificationConfigSnapshot),
    NotificationTestResult: z.toJSONSchema(NotificationTestResult),
    TopicStatus: z.toJSONSchema(TopicStatus),
    TopicRole: z.toJSONSchema(TopicRole),
    TopicIntent: z.toJSONSchema(TopicIntent),
    TopicDecisionStatus: z.toJSONSchema(TopicDecisionStatus),
    TopicItemStatus: z.toJSONSchema(TopicItemStatus),
    TopicItemPriority: z.toJSONSchema(TopicItemPriority),
    TopicItemKind: z.toJSONSchema(TopicItemKind),
    TopicEvidenceRef: z.toJSONSchema(TopicEvidenceRef),
    TopicExternalLink: z.toJSONSchema(TopicExternalLink),
    TopicDecision: z.toJSONSchema(TopicDecision),
    TopicDecisionInput: z.toJSONSchema(TopicDecisionInput),
    TopicItem: z.toJSONSchema(TopicItem),
    TopicItemInput: z.toJSONSchema(TopicItemInput),
    TopicSummary: z.toJSONSchema(TopicSummary),
    TopicDetail: z.toJSONSchema(TopicDetail),
    TopicContextPreview: z.toJSONSchema(TopicContextPreview),
    TopicExtractedDecisionDraft: z.toJSONSchema(TopicExtractedDecisionDraft),
    TopicExtractedItemDraft: z.toJSONSchema(TopicExtractedItemDraft),
    TopicExtractedUpdates: z.toJSONSchema(TopicExtractedUpdates),
    DiscoveredTopicBriefKind: z.toJSONSchema(DiscoveredTopicBriefKind),
    DiscoveredTopicBrief: z.toJSONSchema(DiscoveredTopicBrief),
    AgentEvent: z.toJSONSchema(AgentEvent),
    RpcRequest: z.toJSONSchema(RpcRequest),
    RpcResponse: z.toJSONSchema(RpcResponse),
    RpcNotification: z.toJSONSchema(RpcNotification),
    methods: Object.fromEntries(
      Object.entries(Methods).map(([k, v]) => [
        k,
        {
          params: z.toJSONSchema(v.params),
          result: z.toJSONSchema(v.result),
        },
      ]),
    ),
    notifications: Object.fromEntries(
      Object.entries(Notifications).map(([k, v]) => [k, z.toJSONSchema(v)]),
    ),
  },
}

// 2. Conformance fixtures (shared by TS & Kotlin tests)
const sampleEvents: z.infer<typeof AgentEvent>[] = [
  { seq: 0, sessionId: 's_1', ts: 1700000000000, type: 'session.state', state: 'running' },
  { seq: 1, sessionId: 's_1', ts: 1700000000100, type: 'message.user', messageId: 'm_u1', text: 'Run git status' },
  { seq: 2, sessionId: 's_1', ts: 1700000000200, type: 'reasoning.delta', messageId: 'm_r1', text: 'Checking repo state...' },
  { seq: 3, sessionId: 's_1', ts: 1700000000300, type: 'tool.call', toolCallId: 'tc_1', title: 'Bash: git status', kind: 'execute', status: 'pending', input: 'git status' },
  {
    seq: 4,
    sessionId: 's_1',
    ts: 1700000000400,
    type: 'permission.requested',
    requestId: 'perm_1',
    toolCallId: 'tc_1',
    title: 'Allow running `git status`?',
    options: [
      { id: 'allow', name: 'Allow once', kind: 'allow_once' },
      { id: 'reject', name: 'Reject', kind: 'reject_once' },
    ],
  },
  {
    seq: 5,
    sessionId: 's_1',
    ts: 1700000000500,
    type: 'permission.resolved',
    requestId: 'perm_1',
    optionId: 'allow',
    outcome: 'selected',
  },
  {
    seq: 6,
    sessionId: 's_1',
    ts: 1700000000600,
    type: 'tool.update',
    toolCallId: 'tc_1',
    status: 'completed',
    output: 'On branch main\nnothing to commit',
  },
  { seq: 7, sessionId: 's_1', ts: 1700000000700, type: 'message.assistant.delta', messageId: 'm_a1', text: 'Working tree is clean.', phase: 'final_answer' },
  { seq: 8, sessionId: 's_1', ts: 1700000000800, type: 'usage', inputTokens: 120, outputTokens: 24 },
  { seq: 9, sessionId: 's_1', ts: 1700000000900, type: 'turn.done', turnId: 't_1', stopReason: 'end_turn' },
]

for (const ev of sampleEvents) {
  AgentEvent.parse(ev)
}

// 3. Generate Kotlin @Serializable protocol models
const kotlinCode = `// AUTO-GENERATED by protocol-schema/scripts/gen-json-schema.ts — DO NOT EDIT MANUALLY.
package dev.lework.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

const val PROTOCOL_VERSION: Int = ${PROTOCOL_VERSION}
const val SESSION_MEMORY_FORK_CAPABILITY: String = "${SESSION_MEMORY_FORK_CAPABILITY}"
const val SESSION_CURSOR_FORK_CAPABILITY: String = "${SESSION_CURSOR_FORK_CAPABILITY}"
const val TOPIC_CHANGES_CAPABILITY: String = "${TOPIC_CHANGES_CAPABILITY}"
const val WORK_TOPICS_CAPABILITY: String = "${WORK_TOPICS_CAPABILITY}"

object ErrorCode {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL = -32603
    const val UNAUTHORIZED = -32001
    const val NOT_FOUND = -32002
    const val CONFLICT = -32003
    const val ENGINE_UNAVAILABLE = -32010
    const val ENGINE_ERROR = -32011
    const val PATH_NOT_ALLOWED = -32020
    const val VERSION_MISMATCH = -32030
}

@Serializable
data class RpcErrorObject(
    val code: Int,
    val message: String,
    val data: JsonElement? = null,
)

@Serializable
enum class HubRole {
    @SerialName("master") MASTER,
    @SerialName("slave") SLAVE,
    @SerialName("standalone") STANDALONE,
}

@Serializable
enum class PlatformType {
    @SerialName("darwin") DARWIN,
    @SerialName("linux") LINUX,
    @SerialName("win32") WIN32,
    @SerialName("other") OTHER,
}

@Serializable
data class HubInfo(
    val id: String,
    val name: String,
    val role: HubRole,
    val platform: PlatformType,
    val version: String,
)

@Serializable
data class SlaveInfo(
    val id: String,
    val name: String,
    val platform: PlatformType,
    val online: Boolean,
    val engines: List<String>,
    val lastSeenAt: Long,
)

@Serializable
data class ConnectedClientInfo(
    val id: String,
    val name: String,
    val platform: String,
    val version: String,
    val protocolVersion: Int,
    val channel: String,
    val remoteAddress: String? = null,
    val connectedAt: Long,
    val lastActiveAt: Long,
    val subscribedSessionCount: Int? = null,
)

@Serializable
enum class ProviderType {
    @SerialName("subscription") SUBSCRIPTION,
    @SerialName("endpoint") ENDPOINT,
}

@Serializable
enum class ProviderAdapterKind {
    @SerialName("cpa") CPA,
    @SerialName("generic") GENERIC,
}

@Serializable
enum class WireApi {
    @SerialName("openai-chat") OPENAI_CHAT,
    @SerialName("openai-responses") OPENAI_RESPONSES,
    @SerialName("anthropic-messages") ANTHROPIC_MESSAGES,
    @SerialName("gemini") GEMINI,
}

@Serializable
data class ProviderInfo(
    val id: String,
    val name: String,
    val type: ProviderType,
    val adapter: ProviderAdapterKind? = null,
    val baseUrl: String? = null,
    val wireApi: WireApi? = null,
    val wireApis: List<WireApi> = emptyList(),
    val enabledEngines: List<String> = emptyList(),
    val enabled: Boolean = true,
    val builtIn: Boolean = false,
    val hasApiKey: Boolean = false,
    val apiKeyEnv: String? = null,
    val manualModels: List<String> = emptyList(),
    val selectedModels: List<String> = emptyList(),
    val healthy: Boolean,
    val authStatus: String? = null,
    val latencyMs: Int? = null,
    val error: String? = null,
    val models: List<String> = emptyList(),
)

@Serializable
data class ProviderConfigInput(
    val id: String? = null,
    val name: String,
    val adapter: ProviderAdapterKind? = null,
    val baseUrl: String,
    val apiKey: String? = null,
    val clearApiKey: Boolean? = null,
    val apiKeyEnv: String? = null,
    val wireApis: List<WireApi>? = null,
    val enabledEngines: List<String>? = null,
    val enabled: Boolean? = null,
    val manualModels: List<String>? = null,
    val selectedModels: List<String>? = null,
)

@Serializable
data class ProviderListResult(
    val providers: List<ProviderInfo> = emptyList(),
    val engines: List<EngineInfo> = emptyList(),
)

@Serializable
data class ProviderUpsertParams(
    val provider: ProviderConfigInput,
)

@Serializable
data class ProviderUpsertResult(
    val provider: ProviderInfo,
    val providers: List<ProviderInfo> = emptyList(),
    val engines: List<EngineInfo> = emptyList(),
)

@Serializable
data class ProviderRemoveParams(
    val providerId: String,
)

@Serializable
data class ProviderProbeParams(
    val providerId: String? = null,
    val provider: ProviderConfigInput? = null,
)

@Serializable
data class ProviderProbeResult(
    val provider: ProviderInfo? = null,
    val providers: List<ProviderInfo> = emptyList(),
    val engines: List<EngineInfo> = emptyList(),
)

@Serializable
enum class SessionMode {
    @SerialName("default") DEFAULT,
    @SerialName("acceptEdits") ACCEPT_EDITS,
    @SerialName("plan") PLAN,
    @SerialName("auto") AUTO,
    @SerialName("autoReview") AUTO_REVIEW,
    @SerialName("fullAccess") FULL_ACCESS,
    @SerialName("bypassPermissions") BYPASS_PERMISSIONS,
}

@Serializable
enum class ReasoningEffort {
${ReasoningEffort.options.map(level => `    @SerialName("${level}") ${level.toUpperCase()},`).join('\n')}
}

@Serializable
data class EngineModelSpec(
    val id: String,
    val name: String,
    val providerId: String? = null,
    val providerName: String? = null,
    val efforts: List<ReasoningEffort> = emptyList(),
    val defaultEffort: ReasoningEffort? = null,
)

@Serializable
enum class SessionSource {
    @SerialName("hub") HUB,
    @SerialName("host") HOST,
}

@Serializable
data class ProfileInfo(
    val id: String,
    val name: String,
    val slaveId: String? = null,
    val engineId: String,
    val providerId: String? = null,
    val modelId: String? = null,
    val mode: SessionMode,
    val defaultCwd: String? = null,
)

@Serializable
enum class EngineKind {
    @SerialName("cli") CLI,
    @SerialName("service") SERVICE,
    @SerialName("server") SERVER,
    @SerialName("embedded") EMBEDDED,
}

@Serializable
data class EngineStatus(
    val installed: Boolean,
    val ready: Boolean,
    val version: String? = null,
    val detail: String? = null,
    val authStatus: String? = null,
)

@Serializable
data class EngineCapabilities(
    val permissions: Boolean,
    val images: Boolean,
    val modelSwitch: Boolean,
    val modes: Boolean,
    val history: Boolean,
    val cancel: Boolean,
    val requiresWorkspace: Boolean? = null,
    val compact: Boolean? = null,
    val fork: Boolean? = null,
    val steer: Boolean? = null,
)

@Serializable
enum class SlashCommandSource {
    @SerialName("builtin") BUILTIN,
    @SerialName("skill") SKILL,
    @SerialName("workflow") WORKFLOW,
    @SerialName("local") LOCAL,
}

@Serializable
data class SlashCommandInfo(
    val name: String,
    val description: String,
    val inputHint: String? = null,
    val source: SlashCommandSource? = null,
)

@Serializable
data class EngineInfo(
    val id: String,
    val displayName: String,
    val kind: EngineKind,
    val status: EngineStatus,
    val capabilities: EngineCapabilities,
    val models: List<EngineModelSpec> = emptyList(),
    val defaultModel: String? = null,
    val defaultMode: SessionMode? = null,
    val defaultEffort: ReasoningEffort? = null,
    val supportedModes: List<SessionMode> = emptyList(),
    val slashCommands: List<SlashCommandInfo> = emptyList(),
    val grantSpecs: List<GrantSpec> = emptyList(),
    val isPlugin: Boolean = false,
    val engineFamily: String? = null,
)

@Serializable
data class Workspace(
    val id: String,
    val name: String,
    val path: String,
    val pinned: Boolean = false,
    val isGitRepo: Boolean? = null,
)

@Serializable
data class HostDirEntry(
    val name: String,
    val path: String,
    val isGitRepo: Boolean? = null,
)

@Serializable
data class HostDirBrowseParams(
    val path: String? = null,
)

@Serializable
data class HostDirBrowseResult(
    val path: String,
    val parentPath: String? = null,
    val homePath: String,
    val isGitRepo: Boolean? = null,
    val quickPaths: List<HostDirEntry> = emptyList(),
    val entries: List<HostDirEntry> = emptyList(),
    val canCreateDirectory: Boolean = false,
)

@Serializable
data class FsEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
)

@Serializable
data class CheckpointInfo(
    val id: String,
    val sessionId: String,
    val label: String,
    val commitSha: String,
    val createdAt: Long,
)

@Serializable
enum class SessionState {
    @SerialName("idle") IDLE,
    @SerialName("running") RUNNING,
    @SerialName("waiting_permission") WAITING_PERMISSION,
    @SerialName("error") ERROR,
    @SerialName("closed") CLOSED,
}

@Serializable
data class ModelOption(
    val id: String,
    val name: String,
)

@Serializable
data class SessionWorktreeInfo(
    val baseRepoPath: String,
    val worktreePath: String,
    val branch: String,
    val baseBranch: String? = null,
    val baseCommitSha: String? = null,
    val cleanedUp: Boolean? = null,
)

@Serializable
data class SubagentSummary(
    val id: String,
    val title: String,
    val role: String? = null,
    val state: SessionState,
    val statusText: String? = null,
    val createdAt: Long? = null,
    val updatedAt: Long,
    val workspace: String? = null,
    val parentId: String? = null,
    val depth: Int? = null,
    val stepsDone: Int? = null,
    val stepsTotal: Int? = null,
    val stopToken: String? = null,
)

@Serializable
data class AutomationSessionRef(
    val automationId: String,
    val automationName: String,
    val runId: String,
)

@Serializable
enum class SessionForkStrategy {
    @SerialName("memory") MEMORY,
    @SerialName("native") NATIVE,
}

@Serializable
enum class SessionForkMemorySource {
    @SerialName("llm") LLM,
    @SerialName("structured") STRUCTURED,
}

@Serializable
data class SessionForkOrigin(
    val parentSessionId: String,
    val parentTitle: String? = null,
    val parentEngineId: String? = null,
    val strategy: SessionForkStrategy,
    val focus: String? = null,
    val compressedAt: Long? = null,
)

@Serializable
data class SessionMeta(
    val id: String,
    val engineId: String,
    val cwd: String,
    val customCwd: String? = null,
    val workspaces: List<String>? = null,
    val worktree: SessionWorktreeInfo? = null,
    val automation: AutomationSessionRef? = null,
    val forkedFrom: SessionForkOrigin? = null,
    val topicId: String? = null,
    val topicRole: TopicRole? = null,
    val topicExcluded: Boolean? = null,
    val title: String,
    val autoTitle: String? = null,
    val customTitle: String? = null,
    val archived: Boolean = false,
    val archivedAt: Long? = null,
    val state: SessionState,
    val createdAt: Long,
    val updatedAt: Long,
    val lastSeq: Int,
    val providerId: String? = null,
    val model: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
    val source: SessionSource? = null,
    val liveStatusText: String? = null,
    val turnStartedAt: Long? = null,
    val queuedPrompts: List<String>? = null,
    val queuedPromptsEditable: Boolean? = null,
    val models: List<ModelOption>? = null,
    val subagents: List<SubagentSummary>? = null,
    val artifactCount: Int? = null,
    val slashCommands: List<SlashCommandInfo>? = null,
)

@Serializable
enum class ArtifactKind {
    @SerialName("plan") PLAN,
    @SerialName("task_list") TASK_LIST,
    @SerialName("walkthrough") WALKTHROUGH,
    @SerialName("html") HTML,
    @SerialName("code") CODE,
    @SerialName("image") IMAGE,
    @SerialName("other") OTHER,
}

@Serializable
enum class ArtifactSource {
    @SerialName("agy_brain") AGY_BRAIN,
    @SerialName("claude_plan") CLAUDE_PLAN,
    @SerialName("claude_artifact") CLAUDE_ARTIFACT,
    @SerialName("codex_plan") CODEX_PLAN,
    @SerialName("session_plan") SESSION_PLAN,
    @SerialName("browser_capture") BROWSER_CAPTURE,
    @SerialName("other") OTHER,
}

@Serializable
data class ArtifactInfo(
    val id: String,
    val sessionId: String,
    val kind: ArtifactKind,
    val title: String,
    val summary: String? = null,
    val fileName: String? = null,
    val mimeType: String,
    val sizeBytes: Long? = null,
    val updatedAt: Long,
    val source: ArtifactSource,
    val actionable: Boolean = false,
)

@Serializable
data class ArtifactContentResult(
    val artifact: ArtifactInfo,
    val content: String,
    val isBase64: Boolean = false,
    val truncated: Boolean = false,
)

@Serializable
data class AsyncUserInputQuestion(
    val title: String,
    val options: List<String> = emptyList(),
)

@Serializable
enum class AssistantMessagePhase {
    @SerialName("commentary") COMMENTARY,
    @SerialName("partial_answer") PARTIAL_ANSWER,
    @SerialName("final_answer") FINAL_ANSWER,
}

@Serializable
enum class InteractionKind {
    @SerialName("permission") PERMISSION,
    @SerialName("question") QUESTION,
}

@Serializable
enum class PermissionOptionKind {
    @SerialName("allow_once") ALLOW_ONCE,
    @SerialName("allow_always") ALLOW_ALWAYS,
    @SerialName("reject_once") REJECT_ONCE,
    @SerialName("reject_always") REJECT_ALWAYS,
}

@Serializable
data class PermissionOption(
    val id: String,
    val name: String,
    val kind: PermissionOptionKind,
)

@Serializable
enum class ToolKind {
    @SerialName("read") READ,
    @SerialName("edit") EDIT,
    @SerialName("delete") DELETE,
    @SerialName("move") MOVE,
    @SerialName("search") SEARCH,
    @SerialName("execute") EXECUTE,
    @SerialName("think") THINK,
    @SerialName("fetch") FETCH,
    @SerialName("other") OTHER,
}

@Serializable
enum class ToolStatus {
    @SerialName("pending") PENDING,
    @SerialName("in_progress") IN_PROGRESS,
    @SerialName("completed") COMPLETED,
    @SerialName("failed") FAILED,
}

@Serializable
data class PlanEntry(
    val content: String,
    val status: String,
)

@Serializable
data class MessageFileSummary(
    val fileName: String,
    val mimeType: String? = null,
    val sizeBytes: Int? = null,
    val stagedPath: String? = null,
)

@Serializable
sealed interface AgentEvent {
    val seq: Int
    val sessionId: String
    val ts: Long

    @Serializable
    @SerialName("session.state")
    data class SessionStateChanged(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val state: SessionState,
        val detail: String? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("message.user")
    data class UserMessage(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val messageId: String,
        val text: String,
        val imageCount: Int? = null,
        val imagePreviews: List<String>? = null,
        val files: List<MessageFileSummary>? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("message.assistant.delta")
    data class AssistantDelta(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val messageId: String,
        val text: String,
        val phase: AssistantMessagePhase? = null,
        val delivery: String? = null,
        val questions: List<AsyncUserInputQuestion>? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("reasoning.delta")
    data class ReasoningDelta(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val messageId: String,
        val text: String,
    ) : AgentEvent

    @Serializable
    @SerialName("tool.call")
    data class ToolCall(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val toolCallId: String,
        val title: String,
        val kind: ToolKind,
        val status: ToolStatus,
        val input: String? = null,
        val output: String? = null,
        val locations: List<String>? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("tool.update")
    data class ToolUpdate(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val toolCallId: String,
        val status: ToolStatus? = null,
        val title: String? = null,
        val output: String? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("permission.requested")
    data class PermissionRequested(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val requestId: String,
        val toolCallId: String? = null,
        val title: String,
        val options: List<PermissionOption>,
        val interactionKind: InteractionKind? = null,
        val allowCustomInput: Boolean = false,
        val multiSelect: Boolean = false,
    ) : AgentEvent

    @Serializable
    @SerialName("permission.resolved")
    data class PermissionResolved(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val requestId: String,
        val optionId: String? = null,
        val outcome: String,
    ) : AgentEvent

    @Serializable
    @SerialName("plan.updated")
    data class PlanUpdated(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val entries: List<PlanEntry>,
    ) : AgentEvent

    @Serializable
    @SerialName("usage")
    data class Usage(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val inputTokens: Int? = null,
        val outputTokens: Int? = null,
        val cacheReadTokens: Int? = null,
        val cacheWriteTokens: Int? = null,
        val contextWindow: Int? = null,
        val costUsd: Double? = null,
        val contextTokens: Int? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("turn.done")
    data class TurnDone(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val turnId: String,
        val stopReason: String,
        val error: String? = null,
        val forkCursorIds: List<String>? = null,
    ) : AgentEvent

    @Serializable
    @SerialName("error")
    data class ErrorEvent(
        override val seq: Int,
        override val sessionId: String,
        override val ts: Long,
        val message: String,
    ) : AgentEvent
}

// RPC DTOs
@Serializable
data class ClientInfo(
    val name: String,
    val version: String,
    val platform: String,
    val supportsCodexAutoReview: Boolean = false,
    val supportsCodexFullAccess: Boolean = false,
    val supportsEmbeddedPortals: Boolean = false,
    val supportedReasoningEfforts: List<ReasoningEffort> = ReasoningEffort.entries,
)

@Serializable
data class HubHelloParams(
    val protocolVersion: Int = PROTOCOL_VERSION,
    val token: String,
    val client: ClientInfo,
)

@Serializable
data class HubHelloResult(
    val protocolVersion: Int,
    val hub: HubInfo,
    val capabilities: List<String>,
    val relayUrls: List<String> = emptyList(),
    val endpoints: List<String> = emptyList(),
    val brand: HubBrand? = null,
    val viewerRole: ViewerRole? = null,
    val viewerSubject: String? = null,
)

@Serializable
data class HubStatusResult(
    val hub: HubInfo,
    val slaves: List<SlaveInfo>,
    val engines: List<EngineInfo>,
    val providers: List<ProviderInfo>,
    val profiles: List<ProfileInfo>,
    val connectedClients: List<ConnectedClientInfo> = emptyList(),
    val brand: HubBrand? = null,
    val viewerRole: ViewerRole? = null,
    val viewerSubject: String? = null,
    val portals: List<PortalItem> = emptyList(),
    val quickActions: List<QuickActionSpec> = emptyList(),
    val browser: BrowserStateResult? = null,
)

@Serializable
data class EngineListResult(
    val engines: List<EngineInfo>,
)

@Serializable
data class WorkspaceListResult(
    val workspaces: List<Workspace>,
)

@Serializable
data class WorkspaceAddParams(
    val path: String,
)

@Serializable
data class WorkspaceAddResult(
    val workspace: Workspace,
    val workspaces: List<Workspace>,
)

@Serializable
data class WorkspaceRemoveParams(
    val path: String,
)

@Serializable
data class WorkspaceFilesParams(
    val path: String,
    val query: String? = null,
    val limit: Int? = null,
)

@Serializable
data class WorkspaceFilesResult(
    val path: String,
    val files: List<String> = emptyList(),
)

@Serializable
data class PromptImageAttachment(
    val mimeType: String,
    val dataBase64: String,
    val thumbnailBase64: String? = null,
    val fileName: String? = null,
)

@Serializable
data class PromptFileAttachment(
    val fileName: String,
    val mimeType: String,
    val dataBase64: String,
    val sizeBytes: Int? = null,
)

@Serializable
data class FsListParams(
    val path: String,
)

@Serializable
data class FsListResult(
    val path: String,
    val entries: List<FsEntry>,
)

@Serializable
data class FsReadParams(
    val path: String,
    val imagePreview: Boolean? = null,
    val imageThumbnail: Boolean? = null,
)

@Serializable
data class FsReadResult(
    val path: String,
    val content: String,
    val truncated: Boolean,
    val imageBase64: String? = null,
)

@Serializable
data class FsMkdirParams(
    val parentPath: String,
    val name: String,
)

@Serializable
data class FsMkdirResult(
    val path: String,
    val entry: FsEntry,
    val workspaces: List<Workspace>? = null,
)

@Serializable
data class ProfileUpsertParams(
    val profile: ProfileInfo,
)

@Serializable
data class ProfileListResult(
    val profiles: List<ProfileInfo>,
)

@Serializable
data class SessionListParams(
    val engineId: String? = null,
)

@Serializable
data class SessionListResult(
    val sessions: List<SessionMeta>,
)

@Serializable
data class SessionCreateParams(
    val engineId: String,
    val cwd: String,
    val workspaces: List<String>? = null,
    val useWorktree: Boolean? = null,
    val worktreeBranch: String? = null,
    val title: String? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
    val topicId: String? = null,
    val topicRole: TopicRole? = null,
    val topicIntent: TopicIntent? = null,
    val skipTopicContext: Boolean? = null,
)

@Serializable
data class SessionCreateResult(
    val session: SessionMeta,
)

@Serializable
data class TopicSyncSelection(
    val topicId: String,
    val intent: TopicIntent,
    val revision: String,
)

@Serializable
data class SessionPromptParams(
    val sessionId: String,
    val text: String,
    val engineId: String? = null,
    val images: List<PromptImageAttachment>? = null,
    val files: List<PromptFileAttachment>? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
    val grants: List<String>? = null,
    val grantSelections: Map<String, List<String>>? = null,
    val answerTo: String? = null,
    val topicSync: TopicSyncSelection? = null,
)

@Serializable
data class SessionPromptResult(
    val turnId: String,
)

@Serializable
data class SessionCancelParams(
    val sessionId: String,
)

@Serializable
data class SessionStopSubagentParams(
    val sessionId: String,
    val subagentId: String,
    val stopToken: String,
)

@Serializable
data class SessionCancelQueuedParams(
    val sessionId: String,
    val index: Int? = null,
    val all: Boolean? = null,
)

@Serializable
data class SessionCancelQueuedResult(
    val ok: Boolean,
    val queuedPrompts: List<String> = emptyList(),
    val removedCount: Int = 0,
    val notice: String? = null,
)

@Serializable
data class SessionEditQueuedParams(
    val sessionId: String,
    val index: Int,
    val text: String,
    val expectedText: String? = null,
)

@Serializable
data class SessionEditQueuedResult(
    val ok: Boolean,
    val updated: Boolean = false,
    val queuedPrompts: List<String> = emptyList(),
    val notice: String? = null,
)

@Serializable
data class SessionSendQueuedNowParams(
    val sessionId: String,
    val index: Int,
    val expectedText: String? = null,
)

@Serializable
data class SessionSendQueuedNowResult(
    val ok: Boolean,
    val dispatched: Boolean = false,
    val turnId: String? = null,
    val queuedPrompts: List<String> = emptyList(),
    val notice: String? = null,
)

@Serializable
data class SessionSetModelParams(
    val sessionId: String,
    val providerId: String? = null,
    val modelId: String,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
)

@Serializable
data class SessionSetModeParams(
    val sessionId: String,
    val mode: SessionMode,
)

@Serializable
data class SessionSetEffortParams(
    val sessionId: String,
    val reasoningEffort: ReasoningEffort,
)

@Serializable
data class SessionCompactParams(
    val sessionId: String,
    val instructions: String? = null,
)

@Serializable
data class SessionForkPreviewParams(
    val sessionId: String,
    val focus: String? = null,
)

@Serializable
data class SessionForkPreviewResult(
    val sessionId: String,
    val sourceTitle: String,
    val sourceEngineId: String,
    val suggestedTitle: String,
    val memory: String,
    val source: SessionForkMemorySource,
    val modelLabel: String? = null,
    val sourceMessageCount: Int = 0,
    val sourceCharCount: Int = 0,
    val compressedCharCount: Int = 0,
    val touchedFiles: List<String> = emptyList(),
    val nativeForkSupported: Boolean = false,
)

@Serializable
data class SessionForkParams(
    val sessionId: String,
    val title: String? = null,
    val strategy: SessionForkStrategy? = null,
    val memory: String? = null,
    val focus: String? = null,
    val engineId: String? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
    val initialPrompt: String? = null,
    val beforeMessageId: String? = null,
)

@Serializable
data class SessionForkPointsResult(val messageIds: List<String> = emptyList())

@Serializable
data class SessionForkResult(
    val session: SessionMeta,
    val memory: String? = null,
    val strategy: SessionForkStrategy? = null,
)

@Serializable
data class SessionRenameParams(
    val sessionId: String,
    val title: String,
)

@Serializable
data class SessionSetWorkspaceParams(
    val sessionId: String,
    val cwd: String,
)

@Serializable
data class SessionSetWorkspaceResult(
    val session: SessionMeta,
    val workspaces: List<Workspace>? = null,
)

@Serializable
data class SessionRegenerateTitleParams(
    val sessionId: String,
)

@Serializable
data class SessionArchiveParams(
    val sessionId: String,
    val archived: Boolean,
)

@Serializable
data class ArtifactListParams(
    val sessionId: String,
)

@Serializable
data class ArtifactListResult(
    val sessionId: String,
    val artifacts: List<ArtifactInfo> = emptyList(),
)

@Serializable
data class ArtifactReadParams(
    val sessionId: String,
    val artifactId: String,
)

@Serializable
enum class SearchRoleFilter {
    @SerialName("all") ALL,
    @SerialName("user") USER,
    @SerialName("assistant") ASSISTANT,
}

@Serializable
enum class SearchMatchRole {
    @SerialName("user") USER,
    @SerialName("assistant") ASSISTANT,
}

@Serializable
data class SharedMessage(val role: SearchMatchRole, val text: String)

@Serializable
data class SharePreviewParams(val hubId: String, val sessionId: String)

@Serializable
data class SharePreview(
    val throughSeq: Int,
    val revision: String,
    val messages: List<SharedMessage>,
    val truncated: Boolean,
)

@Serializable
data class ShareCreateParams(
    val hubId: String,
    val sessionId: String,
    val throughSeq: Int,
    val revision: String,
    val indexes: List<Int>,
)

@Serializable
data class ShareCreated(val shareId: String, val expiresAt: Long)

@Serializable
data class ShareRef(val hubId: String, val shareId: String)

@Serializable
data class SharedConversation(
    val messages: List<SharedMessage>,
    val expiresAt: Long,
    val canRevoke: Boolean,
)

@Serializable
data class SessionSearchMatch(
    val seq: Int,
    val role: SearchMatchRole,
    val ts: Long,
    val snippet: String,
    val matchStart: Int = 0,
    val matchEnd: Int = 0,
)

@Serializable
data class SessionSearchHit(
    val sessionId: String,
    val engineId: String,
    val title: String,
    val cwd: String,
    val updatedAt: Long,
    val archived: Boolean? = null,
    val matchCount: Int = 0,
    val matches: List<SessionSearchMatch> = emptyList(),
)

@Serializable
data class SessionSearchParams(
    val query: String,
    val sessionId: String? = null,
    val engineId: String? = null,
    val role: SearchRoleFilter? = null,
    val cwd: String? = null,
    val includeArchived: Boolean? = null,
    val limit: Int? = null,
    val matchesPerSession: Int? = null,
)

@Serializable
data class SessionSearchResult(
    val query: String,
    val hits: List<SessionSearchHit> = emptyList(),
    val indexedSessions: Int = 0,
    val totalSessions: Int = 0,
    val indexing: Boolean = false,
)

@Serializable
data class StreamSubscribeParams(
    val sessionId: String,
    val afterSeq: Int,
    val beforeSeq: Int? = null,
    val aroundSeq: Int? = null,
    val limit: Int? = null,
)

@Serializable
data class StreamSubscribeResult(
    val session: SessionMeta,
    val events: List<AgentEvent>,
    val truncated: Boolean,
    val earliestSeq: Int? = null,
    val hasMoreBefore: Boolean? = null,
    val hasMoreAfter: Boolean? = null,
    val latestPlan: List<PlanEntry>? = null,
)

@Serializable
data class ApprovalRespondParams(
    val sessionId: String,
    val requestId: String,
    val optionId: String? = null,
    val optionIds: List<String>? = null,
    val customInput: String? = null,
)

@Serializable
data class CheckpointListParams(
    val sessionId: String,
)

@Serializable
data class CheckpointListResult(
    val checkpoints: List<CheckpointInfo>,
)

@Serializable
data class CheckpointCreateParams(
    val sessionId: String,
    val label: String? = null,
)

@Serializable
data class CheckpointCreateResult(
    val checkpoint: CheckpointInfo,
)

@Serializable
data class CheckpointRestoreParams(
    val sessionId: String,
    val checkpointId: String,
)

@Serializable
data class OkResult(
    val ok: Boolean,
)

@Serializable
data class UsageTotals(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val cacheWriteTokens: Long = 0,
    val totalTokens: Long = 0,
    val requests: Int = 0,
    val estimatedCostUsd: Double? = null,
)

@Serializable
data class DailyUsageEntry(
    val date: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val totalTokens: Long,
    val requests: Int,
    val estimatedCostUsd: Double? = null,
)

@Serializable
data class EngineUsageEntry(
    val engineId: String,
    val supported: Boolean,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val totalTokens: Long,
    val requests: Int,
    val estimatedCostUsd: Double? = null,
    val note: String? = null,
)

@Serializable
data class ModelUsageEntry(
    val model: String,
    val engineId: String,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val totalTokens: Long,
    val requests: Int,
    val estimatedCostUsd: Double? = null,
)

@Serializable
data class HourlyUsageEntry(
    val hour: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val totalTokens: Long,
    val requests: Int,
    val estimatedCostUsd: Double? = null,
)

@Serializable
data class TodayUsageSummary(
    val date: String,
    val totals: UsageTotals,
    val yesterdayTotals: UsageTotals? = null,
    val activeSessions: Int? = null,
    val byEngine: List<EngineUsageEntry> = emptyList(),
    val byModel: List<ModelUsageEntry> = emptyList(),
    val hourly: List<HourlyUsageEntry> = emptyList(),
)

@Serializable
data class UsageSummaryParams(
    val days: Int? = null,
    val engineId: String? = null,
    val forceRefresh: Boolean? = null,
)

@Serializable
data class UsageQuotaParams(
    val forceRefresh: Boolean? = null,
)

@Serializable
data class UsageSummaryResult(
    val days: Int,
    val generatedAt: Long,
    val todayDate: String? = null,
    val totals: UsageTotals,
    val today: TodayUsageSummary? = null,
    val daily: List<DailyUsageEntry> = emptyList(),
    val byEngine: List<EngineUsageEntry> = emptyList(),
    val byModel: List<ModelUsageEntry> = emptyList(),
)

@Serializable
data class QuotaWindowInfo(
    val id: String,
    val engineId: String,
    val windowKind: String,
    val label: String,
    val source: String,
    val active: Boolean,
    val usedPercent: Double? = null,
    val usedTokens: Long,
    val estimatedCostUsd: Double? = null,
    val burnRateTokensPerMin: Double? = null,
    val projectedTokens: Long? = null,
    val windowMinutes: Int,
    val startedAt: Long? = null,
    val resetsAt: Long? = null,
)

@Serializable
data class UsageQuotaResult(
    val generatedAt: Long,
    val windows: List<QuotaWindowInfo> = emptyList(),
)

@Serializable
data class UsageSessionParams(
    val sessionId: String,
)

typealias SessionUsageParams = UsageSessionParams

@Serializable
data class SessionUsageResult(
    val sessionId: String,
    val engineId: String,
    val model: String? = null,
    val supported: Boolean,
    val contextTokens: Long,
    val contextWindow: Long,
    val contextPercent: Double,
    val cacheHitPercent: Double? = null,
    val lastInputTokens: Long,
    val lastOutputTokens: Long,
    val totals: UsageTotals,
    val note: String? = null,
)

@Serializable
data class ProxyModelUsageEntry(
    val model: String,
    val requests: Long,
    val totalTokens: Long,
)

@Serializable
data class ProxyUsageResult(
    val endpoint: String,
    val reachable: Boolean,
    val exposedModels: Int,
    val managementEnabled: Boolean,
    val totalRequests: Long? = null,
    val successCount: Long? = null,
    val failureCount: Long? = null,
    val totalTokens: Long? = null,
    val todayRequests: Long? = null,
    val todayTokens: Long? = null,
    val byModel: List<ProxyModelUsageEntry> = emptyList(),
    val note: String? = null,
)

@Serializable
data class GitStatusParams(
    val path: String,
)

@Serializable
data class GitChangedFileEntry(
    val path: String,
    val status: String,
    val additions: Int,
    val deletions: Int,
    val staged: Boolean? = null,
    val unstaged: Boolean? = null,
)

@Serializable
data class GitStatusResult(
    val path: String,
    val isGitRepo: Boolean,
    val branch: String? = null,
    val headSha: String? = null,
    val totalAdditions: Int = 0,
    val totalDeletions: Int = 0,
    val files: List<GitChangedFileEntry> = emptyList(),
    val ahead: Int? = null,
    val behind: Int? = null,
    val hasUpstream: Boolean? = null,
    val ghAvailable: Boolean? = null,
)

@Serializable
data class GitDiffParams(
    val path: String,
    val filePath: String? = null,
    val baseCommitSha: String? = null,
)

@Serializable
data class GitDiffResult(
    val path: String,
    val filePath: String? = null,
    val diff: String,
    val truncated: Boolean = false,
)

@Serializable
data class GitStageParams(
    val path: String,
    val filePath: String? = null,
    val all: Boolean? = null,
)

@Serializable
data class GitUnstageParams(
    val path: String,
    val filePath: String? = null,
    val all: Boolean? = null,
)

@Serializable
data class GitDiscardParams(
    val path: String,
    val filePath: String,
)

@Serializable
data class GitMutationStatusResult(
    val status: GitStatusResult,
)

@Serializable
data class GitCommitParams(
    val path: String,
    val message: String,
    val stageAll: Boolean? = null,
)

@Serializable
data class GitCommitResult(
    val commitSha: String,
    val summary: String,
    val status: GitStatusResult,
)

@Serializable
data class GitPushParams(
    val path: String,
    val setUpstream: Boolean? = null,
)

@Serializable
data class GitPushResult(
    val branch: String,
    val output: String,
)

@Serializable
data class GitCreatePrParams(
    val path: String,
    val title: String,
    val body: String? = null,
    val base: String? = null,
    val draft: Boolean? = null,
)

@Serializable
data class GitCreatePrResult(
    val url: String,
    val title: String,
)

@Serializable
enum class GitApplyWorktreeMode {
    @SerialName("merge") MERGE,
    @SerialName("squash") SQUASH,
}

@Serializable
data class GitApplyWorktreeParams(
    val sessionId: String,
    val mode: GitApplyWorktreeMode? = null,
)

@Serializable
data class GitApplyWorktreeResult(
    val ok: Boolean,
    val branch: String,
    val baseBranch: String,
    val mergedCommitSha: String? = null,
    val conflictFiles: List<String>? = null,
    val message: String,
)

@Serializable
enum class GitHubPrState {
    @SerialName("open") OPEN,
    @SerialName("closed") CLOSED,
    @SerialName("merged") MERGED,
}

@Serializable
enum class GitHubPrListStateFilter {
    @SerialName("open") OPEN,
    @SerialName("closed") CLOSED,
    @SerialName("merged") MERGED,
    @SerialName("all") ALL,
}

@Serializable
enum class GitHubReviewDecision {
    @SerialName("approved") APPROVED,
    @SerialName("changes_requested") CHANGES_REQUESTED,
    @SerialName("review_required") REVIEW_REQUIRED,
    @SerialName("none") NONE,
}

@Serializable
enum class GitHubMergeableState {
    @SerialName("mergeable") MERGEABLE,
    @SerialName("conflicting") CONFLICTING,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
enum class GitHubCheckBucket {
    @SerialName("pass") PASS,
    @SerialName("fail") FAIL,
    @SerialName("pending") PENDING,
    @SerialName("skipping") SKIPPING,
    @SerialName("cancel") CANCEL,
}

@Serializable
enum class GitHubMergeMethod {
    @SerialName("merge") MERGE,
    @SerialName("squash") SQUASH,
    @SerialName("rebase") REBASE,
}

@Serializable
enum class GitHubReviewEvent {
    @SerialName("approve") APPROVE,
    @SerialName("comment") COMMENT,
    @SerialName("request_changes") REQUEST_CHANGES,
}

@Serializable
enum class GitHubDiffSide {
    @SerialName("LEFT") LEFT,
    @SerialName("RIGHT") RIGHT,
}

@Serializable
data class GitHubCheckSummary(
    val total: Int = 0,
    val passed: Int = 0,
    val failed: Int = 0,
    val pending: Int = 0,
    val skipped: Int = 0,
)

@Serializable
data class GitHubPrCheckRun(
    val name: String,
    val workflow: String? = null,
    val status: String,
    val conclusion: String? = null,
    val bucket: GitHubCheckBucket,
    val link: String? = null,
    val startedAt: String? = null,
    val completedAt: String? = null,
    val runId: String? = null,
    val jobId: String? = null,
)

@Serializable
data class GitHubPrReview(
    val id: String,
    val author: String,
    val state: String,
    val body: String = "",
    val submittedAt: String? = null,
)

@Serializable
data class GitHubReviewComment(
    val id: String,
    val author: String,
    val body: String,
    val createdAt: String,
    val url: String? = null,
)

@Serializable
data class GitHubReviewThread(
    val id: String,
    val path: String,
    val line: Int? = null,
    val originalLine: Int? = null,
    val diffSide: GitHubDiffSide? = null,
    val isResolved: Boolean = false,
    val isOutdated: Boolean = false,
    val comments: List<GitHubReviewComment> = emptyList(),
)

@Serializable
data class GitHubPrCommit(
    val oid: String,
    val messageHeadline: String,
    val author: String,
    val committedDate: String,
)

@Serializable
data class GitHubPrChangedFile(
    val path: String,
    val additions: Int = 0,
    val deletions: Int = 0,
    val status: String? = null,
)

@Serializable
data class GitHubPrSummary(
    val number: Int,
    val title: String,
    val state: GitHubPrState,
    val isDraft: Boolean = false,
    val url: String,
    val headRefName: String,
    val baseRefName: String,
    val author: String,
    val updatedAt: String,
    val additions: Int = 0,
    val deletions: Int = 0,
    val changedFiles: Int = 0,
    val reviewDecision: GitHubReviewDecision = GitHubReviewDecision.NONE,
    val mergeable: GitHubMergeableState = GitHubMergeableState.UNKNOWN,
    val checks: GitHubCheckSummary = GitHubCheckSummary(),
    val unresolvedThreadCount: Int? = null,
)

@Serializable
data class GitHubPrDetail(
    val summary: GitHubPrSummary,
    val body: String = "",
    val files: List<GitHubPrChangedFile> = emptyList(),
    val checkRuns: List<GitHubPrCheckRun> = emptyList(),
    val reviews: List<GitHubPrReview> = emptyList(),
    val reviewThreads: List<GitHubReviewThread> = emptyList(),
    val commits: List<GitHubPrCommit> = emptyList(),
    val canMerge: Boolean = false,
    val viewerLogin: String? = null,
)

@Serializable
data class GitHubPrListParams(
    val path: String,
    val state: GitHubPrListStateFilter? = null,
    val limit: Int? = null,
)

@Serializable
data class GitHubPrListResult(
    val available: Boolean,
    val isGitHubRepo: Boolean,
    val repoSlug: String? = null,
    val currentBranch: String? = null,
    val currentPrNumber: Int? = null,
    val prs: List<GitHubPrSummary> = emptyList(),
    val unavailableReason: String? = null,
)

@Serializable
data class GitHubPrDetailParams(
    val path: String,
    val number: Int? = null,
)

@Serializable
data class GitHubPrDetailResult(
    val pr: GitHubPrDetail? = null,
    val repoSlug: String? = null,
    val currentBranch: String? = null,
)

@Serializable
data class GitHubPrDiffParams(
    val path: String,
    val number: Int,
    val filePath: String? = null,
)

@Serializable
data class GitHubPrDiffResult(
    val number: Int,
    val filePath: String? = null,
    val diff: String,
    val truncated: Boolean = false,
)

@Serializable
data class GitHubCheckLogParams(
    val path: String,
    val runId: String,
    val jobId: String? = null,
)

@Serializable
data class GitHubCheckLogResult(
    val runId: String,
    val jobId: String? = null,
    val log: String,
    val truncated: Boolean = false,
)

@Serializable
data class GitHubRerunFailedParams(
    val path: String,
    val runId: String,
)

@Serializable
data class GitHubInlineReviewCommentInput(
    val path: String,
    val line: Int,
    val side: GitHubDiffSide? = null,
    val body: String,
)

@Serializable
data class GitHubPrReviewSubmitParams(
    val path: String,
    val number: Int,
    val event: GitHubReviewEvent,
    val body: String? = null,
    val comments: List<GitHubInlineReviewCommentInput>? = null,
)

@Serializable
data class GitHubPrThreadReplyParams(
    val path: String,
    val threadId: String,
    val body: String,
)

@Serializable
data class GitHubPrThreadResolveParams(
    val path: String,
    val threadId: String,
    val resolved: Boolean,
)

@Serializable
data class GitHubPrMergeParams(
    val path: String,
    val number: Int,
    val method: GitHubMergeMethod? = null,
    val deleteBranch: Boolean? = null,
    val auto: Boolean? = null,
)

@Serializable
data class GitHubActionResult(
    val ok: Boolean,
    val message: String,
    val url: String? = null,
)

@Serializable
data class StreamEventNotification(
    val event: AgentEvent,
)

@Serializable
data class SessionUpdatedNotification(
    val session: SessionMeta,
)

@Serializable
enum class AutomationScheduleKind {
    @SerialName("recurring") RECURRING,
    @SerialName("once") ONCE,
}

@Serializable
enum class AutomationWorkspaceStrategy {
    @SerialName("worktree") WORKTREE,
    @SerialName("direct") DIRECT,
}

@Serializable
enum class AutomationSessionStrategy {
    @SerialName("fresh") FRESH,
    @SerialName("reuse") REUSE,
}

@Serializable
enum class AutomationPermissionPolicy {
    @SerialName("remote_approval") REMOTE_APPROVAL,
    @SerialName("reject") REJECT,
}

@Serializable
enum class AutomationOverlapPolicy {
    @SerialName("skip") SKIP,
    @SerialName("queue") QUEUE,
    @SerialName("cancel_previous") CANCEL_PREVIOUS,
}

@Serializable
enum class AutomationMissedRunPolicy {
    @SerialName("skip") SKIP,
    @SerialName("run_once") RUN_ONCE,
}

@Serializable
enum class AutomationNotifyPolicy {
    @SerialName("needs_attention") NEEDS_ATTENTION,
    @SerialName("always") ALWAYS,
    @SerialName("never") NEVER,
}

@Serializable
enum class AutomationTriggerSource {
    @SerialName("schedule") SCHEDULE,
    @SerialName("manual") MANUAL,
    @SerialName("catch_up") CATCH_UP,
}

@Serializable
enum class AutomationRunStatus {
    @SerialName("queued") QUEUED,
    @SerialName("running") RUNNING,
    @SerialName("waiting_permission") WAITING_PERMISSION,
    @SerialName("needs_attention") NEEDS_ATTENTION,
    @SerialName("no_action") NO_ACTION,
    @SerialName("succeeded") SUCCEEDED,
    @SerialName("failed") FAILED,
    @SerialName("timed_out") TIMED_OUT,
    @SerialName("skipped") SKIPPED,
    @SerialName("cancelled") CANCELLED,
}

@Serializable
data class AutomationSchedule(
    val kind: AutomationScheduleKind,
    val cron: String? = null,
    val runAt: Long? = null,
    val timezone: String? = null,
    val jitterSeconds: Int? = null,
)

@Serializable
data class AutomationInput(
    val id: String? = null,
    val name: String,
    val prompt: String,
    val enabled: Boolean? = null,
    val schedule: AutomationSchedule,
    val cwd: String,
    val workspaces: List<String>? = null,
    val engineId: String? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode? = null,
    val workspaceStrategy: AutomationWorkspaceStrategy? = null,
    val autoCleanupCleanWorktree: Boolean? = null,
    val sessionStrategy: AutomationSessionStrategy? = null,
    val permissionPolicy: AutomationPermissionPolicy? = null,
    val approvalTimeoutSec: Int? = null,
    val timeoutSec: Int? = null,
    val overlapPolicy: AutomationOverlapPolicy? = null,
    val missedRunPolicy: AutomationMissedRunPolicy? = null,
    val smartTriage: Boolean? = null,
    val notifyPolicy: AutomationNotifyPolicy? = null,
    val maxConsecutiveFailures: Int? = null,
)

@Serializable
data class AutomationDefinition(
    val id: String,
    val name: String,
    val prompt: String,
    val enabled: Boolean,
    val schedule: AutomationSchedule,
    val cwd: String,
    val workspaces: List<String>? = null,
    val engineId: String? = null,
    val providerId: String? = null,
    val modelId: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val mode: SessionMode = SessionMode.AUTO,
    val workspaceStrategy: AutomationWorkspaceStrategy = AutomationWorkspaceStrategy.WORKTREE,
    val autoCleanupCleanWorktree: Boolean = true,
    val sessionStrategy: AutomationSessionStrategy = AutomationSessionStrategy.FRESH,
    val persistentSessionId: String? = null,
    val permissionPolicy: AutomationPermissionPolicy = AutomationPermissionPolicy.REMOTE_APPROVAL,
    val approvalTimeoutSec: Int = 600,
    val timeoutSec: Int = 900,
    val overlapPolicy: AutomationOverlapPolicy = AutomationOverlapPolicy.SKIP,
    val missedRunPolicy: AutomationMissedRunPolicy = AutomationMissedRunPolicy.SKIP,
    val smartTriage: Boolean = true,
    val notifyPolicy: AutomationNotifyPolicy = AutomationNotifyPolicy.NEEDS_ATTENTION,
    val maxConsecutiveFailures: Int = 3,
    val consecutiveFailures: Int = 0,
    val pausedReason: String? = null,
    val nextRunAt: Long? = null,
    val lastRunAt: Long? = null,
    val lastRunId: String? = null,
    val lastRunStatus: AutomationRunStatus? = null,
    val lastRunSummary: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Serializable
data class AutomationRun(
    val id: String,
    val automationId: String,
    val automationName: String,
    val trigger: AutomationTriggerSource,
    val status: AutomationRunStatus,
    val sessionId: String? = null,
    val engineId: String? = null,
    val modelId: String? = null,
    val cwd: String,
    val worktreeBranch: String? = null,
    val worktreeCleanedUp: Boolean? = null,
    val changedFilesCount: Int? = null,
    val summary: String? = null,
    val error: String? = null,
    val inputTokens: Int? = null,
    val outputTokens: Int? = null,
    val needsReview: Boolean = false,
    val reviewedAt: Long? = null,
    val scheduledFor: Long? = null,
    val startedAt: Long = 0L,
    val finishedAt: Long? = null,
    val durationMs: Long? = null,
)

@Serializable
data class AutomationListResult(
    val automations: List<AutomationDefinition> = emptyList(),
    val inboxCount: Int = 0,
    val runningCount: Int = 0,
    val hostTimezone: String = "UTC",
)

@Serializable
data class AutomationUpsertParams(
    val automation: AutomationInput,
)

@Serializable
data class AutomationUpsertResult(
    val automation: AutomationDefinition,
    val automations: List<AutomationDefinition> = emptyList(),
)

@Serializable
data class AutomationDeleteParams(
    val automationId: String,
)

@Serializable
data class AutomationDeleteResult(
    val ok: Boolean = true,
    val automations: List<AutomationDefinition> = emptyList(),
)

@Serializable
data class AutomationToggleParams(
    val automationId: String,
    val enabled: Boolean,
)

@Serializable
data class AutomationToggleResult(
    val automation: AutomationDefinition,
)

@Serializable
data class AutomationRunNowParams(
    val automationId: String,
)

@Serializable
data class AutomationRunResult(
    val run: AutomationRun,
)

@Serializable
data class AutomationCancelRunParams(
    val runId: String,
)

@Serializable
data class AutomationRunsParams(
    val automationId: String? = null,
    val onlyInbox: Boolean? = null,
    val limit: Int? = null,
)

@Serializable
data class AutomationRunsResult(
    val runs: List<AutomationRun> = emptyList(),
    val inboxCount: Int = 0,
)

@Serializable
data class AutomationMarkReviewedParams(
    val runId: String? = null,
    val all: Boolean? = null,
)

@Serializable
data class AutomationMarkReviewedResult(
    val ok: Boolean = true,
    val inboxCount: Int = 0,
    val updatedRunIds: List<String> = emptyList(),
)

@Serializable
data class AutomationUpdatedNotification(
    val automations: List<AutomationDefinition> = emptyList(),
    val inboxCount: Int = 0,
    val runningCount: Int = 0,
)

@Serializable
data class AutomationRunUpdatedNotification(
    val run: AutomationRun,
    val inboxCount: Int = 0,
    val runningCount: Int = 0,
)

@Serializable
data class WorkspacesUpdatedNotification(
    val workspaces: List<Workspace>,
)

const val HUB_SELF_UPDATE_CAPABILITY: String = "${HUB_SELF_UPDATE_CAPABILITY}"

@Serializable
enum class HubRuntimeMode {
    @SerialName("managed") MANAGED,
    @SerialName("source") SOURCE,
    @SerialName("dev_preview") DEV_PREVIEW,
}

@Serializable
enum class HubUpdatePhase {
    @SerialName("idle") IDLE,
    @SerialName("checking") CHECKING,
    @SerialName("available") AVAILABLE,
    @SerialName("waiting_idle") WAITING_IDLE,
    @SerialName("downloading") DOWNLOADING,
    @SerialName("verifying") VERIFYING,
    @SerialName("staging") STAGING,
    @SerialName("restarting") RESTARTING,
    @SerialName("up_to_date") UP_TO_DATE,
    @SerialName("failed") FAILED,
    @SerialName("rolled_back") ROLLED_BACK,
}

@Serializable
enum class HubUpdateApplyMode {
    @SerialName("now") NOW,
    @SerialName("on_idle") ON_IDLE,
}

@Serializable
data class HubUpdateStatus(
    val supported: Boolean,
    val runtimeMode: HubRuntimeMode = HubRuntimeMode.SOURCE,
    val currentVersion: String,
    val currentCommit: String? = null,
    val platform: String = "",
    val arch: String = "",
    val autoUpdateOnIdle: Boolean = false,
    val phase: HubUpdatePhase = HubUpdatePhase.IDLE,
    val hasUpdate: Boolean = false,
    val latestVersion: String? = null,
    val latestTag: String? = null,
    val releaseNotes: String? = null,
    val releaseUrl: String? = null,
    val publishedAt: String? = null,
    val assetName: String? = null,
    val assetSizeBytes: Long? = null,
    val progressFraction: Double? = null,
    val busyTaskCount: Int = 0,
    val pendingApplyMode: HubUpdateApplyMode? = null,
    val message: String? = null,
    val error: String? = null,
    val unsupportedReason: String? = null,
    val previousVersion: String? = null,
    val lastCheckedAt: Long? = null,
    val lastUpdatedAt: Long? = null,
)

@Serializable
data class HubUpdateCheckParams(
    val force: Boolean? = null,
)

@Serializable
data class HubUpdateApplyParams(
    val mode: HubUpdateApplyMode? = null,
    val forceWhenBusy: Boolean? = null,
)

@Serializable
data class HubUpdateConfigureParams(
    val autoUpdateOnIdle: Boolean,
)

@Serializable
data class HubUpdateChangedNotification(
    val status: HubUpdateStatus,
)

const val TERMINAL_CAPABILITY: String = "${TERMINAL_CAPABILITY}"

@Serializable
enum class TerminalLaunchMode {
    @SerialName("auto") AUTO,
    @SerialName("engine") ENGINE,
    @SerialName("shell") SHELL,
}

@Serializable
enum class TerminalTargetKind {
    @SerialName("engine_cli") ENGINE_CLI,
    @SerialName("tmux_attach") TMUX_ATTACH,
    @SerialName("shell") SHELL,
}

@Serializable
data class TerminalSessionInfo(
    val terminalId: String,
    val sessionId: String? = null,
    val engineId: String? = null,
    val targetKind: TerminalTargetKind = TerminalTargetKind.SHELL,
    val title: String,
    val cwd: String,
    val commandPreview: String? = null,
    val cols: Int = 100,
    val rows: Int = 28,
    val running: Boolean = true,
    val exitCode: Int? = null,
    val engineBusyFallback: Boolean? = null,
    val createdAt: Long = 0L,
)

@Serializable
data class TerminalOpenParams(
    val sessionId: String? = null,
    val cwd: String? = null,
    val mode: TerminalLaunchMode? = null,
    val cols: Int? = null,
    val rows: Int? = null,
    val reuseExisting: Boolean? = null,
)

@Serializable
data class TerminalOpenResult(
    val terminal: TerminalSessionInfo,
    val replayDataBase64: String? = null,
    val replaySeq: Int = 0,
)

@Serializable
data class TerminalListParams(
    val sessionId: String? = null,
)

@Serializable
data class TerminalListResult(
    val terminals: List<TerminalSessionInfo> = emptyList(),
)

@Serializable
data class TerminalWriteParams(
    val terminalId: String,
    val data: String,
    val isBase64: Boolean? = null,
)

@Serializable
data class TerminalResizeParams(
    val terminalId: String,
    val cols: Int,
    val rows: Int,
)

@Serializable
data class TerminalCloseParams(
    val terminalId: String,
)

@Serializable
data class TerminalOutputNotification(
    val terminalId: String,
    val seq: Int,
    val dataBase64: String,
)

@Serializable
data class TerminalExitedNotification(
    val terminalId: String,
    val exitCode: Int? = null,
    val signal: String? = null,
)

const val HUB_PLUGINS_CAPABILITY: String = "${HUB_PLUGINS_CAPABILITY}"

@Serializable
enum class ViewerRole {
    @SerialName("owner") OWNER,
    @SerialName("family_member") FAMILY_MEMBER,
    @SerialName("member") MEMBER,
    @SerialName("viewer") VIEWER,
}

@Serializable
data class HubBrand(
    val title: String,
    val badge: String? = null,
)

@Serializable
data class GrantOption(
    val id: String,
    val label: String,
    val description: String? = null,
)

@Serializable
data class GrantSpec(
    val id: String,
    val label: String,
    val description: String? = null,
    val defaultEnabled: Boolean = false,
    val ownerOnly: Boolean = false,
    val options: List<GrantOption> = emptyList(),
    val maxSelections: Int? = null,
)

@Serializable
enum class PortalChannel {
    @SerialName("direct") DIRECT,
    @SerialName("tailnet") TAILNET,
    @SerialName("customtab") CUSTOMTAB,
}

@Serializable
enum class PortalHealthState {
    @SerialName("online") ONLINE,
    @SerialName("offline") OFFLINE,
    @SerialName("unknown") UNKNOWN,
}

@Serializable
data class PortalHealthArchiveGroup(
    val id: String,
    val label: String,
    val metrics: List<String> = emptyList(),
    val defaultEnabled: Boolean = false,
)

@Serializable
data class PortalHealthArchiveSpec(
    val sessionPath: String,
    val missingPath: String,
    val ingestPath: String,
    val groups: List<PortalHealthArchiveGroup> = emptyList(),
    val utcOffsetMinutes: Int = 0,
    val timeZoneLabel: String? = null,
    val dayStartOffsetMinutesByKind: Map<String, Int> = emptyMap(),
    val dayBoundaryNote: String? = null,
    val actionTitle: String? = null,
    val purpose: String? = null,
)

@Serializable
data class PortalItem(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val url: String,
    val category: String? = null,
    val icon: String? = null,
    val channel: PortalChannel? = null,
    val requireBiometric: Boolean = false,
    val health: PortalHealthState? = null,
    val statusDetail: String? = null,
    val roles: List<ViewerRole> = emptyList(),
    val companionHosts: List<String> = emptyList(),
    val tailnetDialHost: String? = null,
    val embeddedOnly: Boolean = false,
    val healthArchive: PortalHealthArchiveSpec? = null,
)

@Serializable
enum class QuickActionFieldKind {
    @SerialName("text") TEXT,
    @SerialName("textarea") TEXTAREA,
    @SerialName("select") SELECT,
}

@Serializable
data class QuickActionFieldOption(
    val value: String,
    val label: String,
)

@Serializable
data class QuickActionField(
    val id: String,
    val label: String,
    val kind: QuickActionFieldKind,
    val placeholder: String? = null,
    val required: Boolean = false,
    val defaultValue: String? = null,
    val options: List<QuickActionFieldOption> = emptyList(),
)

@Serializable
data class QuickActionSpec(
    val id: String,
    val title: String,
    val description: String? = null,
    val submitLabel: String? = null,
    val icon: String? = null,
    val timeoutMs: Int? = null,
    val fields: List<QuickActionField>,
    val roles: List<ViewerRole> = emptyList(),
)

@Serializable
data class PortalListParams(
    val refreshHealth: Boolean? = null,
)

@Serializable
data class PortalListResult(
    val portals: List<PortalItem> = emptyList(),
)

@Serializable
data class QuickActionInvokeParams(
    val actionId: String,
    val values: Map<String, String> = emptyMap(),
)

@Serializable
data class QuickActionInvokeResult(
    val ok: Boolean,
    val message: String,
    val url: String? = null,
    val portalId: String? = null,
    val portalPath: String? = null,
    val actionLabel: String? = null,
)

const val BROWSER_CAPABILITY: String = "${BROWSER_CAPABILITY}"

@Serializable
enum class BrowserProviderKind {
    @SerialName("ego") EGO,
    @SerialName("browser_use") BROWSER_USE,
    @SerialName("agent_browser") AGENT_BROWSER,
    @SerialName("pinchtab") PINCHTAB,
    @SerialName("mcp_stdio") MCP_STDIO,
    @SerialName("mcp_http") MCP_HTTP,
}

@Serializable
enum class BrowserCustomProviderKind {
    @SerialName("mcp_stdio") MCP_STDIO,
    @SerialName("mcp_http") MCP_HTTP,
}

@Serializable
data class BrowserProviderInfo(
    val id: String,
    val name: String,
    val kind: BrowserProviderKind,
    val builtIn: Boolean = false,
    val installed: Boolean = false,
    val ready: Boolean = false,
    val version: String? = null,
    val binaryPath: String? = null,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val url: String? = null,
    val hasAuthToken: Boolean = false,
    val description: String = "",
    val installHint: String? = null,
    val detail: String? = null,
    val error: String? = null,
)

@Serializable
data class BrowserCustomProviderInput(
    val id: String? = null,
    val name: String,
    val kind: BrowserCustomProviderKind,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val url: String? = null,
    val authToken: String? = null,
    val clearAuthToken: Boolean? = null,
    val description: String? = null,
)

@Serializable
data class BrowserStateResult(
    val enabled: Boolean = false,
    val activeProviderId: String? = null,
    val mcpEndpointReady: Boolean = false,
    val providers: List<BrowserProviderInfo> = emptyList(),
)

@Serializable
data class BrowserListParams(
    val forceRefresh: Boolean? = null,
)

@Serializable
data class BrowserSelectParams(
    val enabled: Boolean,
    val providerId: String? = null,
)

@Serializable
data class BrowserUpsertCustomParams(
    val provider: BrowserCustomProviderInput,
)

@Serializable
data class BrowserUpsertCustomResult(
    val provider: BrowserProviderInfo,
    val state: BrowserStateResult,
)

@Serializable
data class BrowserRemoveCustomParams(
    val providerId: String,
)

@Serializable
enum class NotificationEventKind {
    @SerialName("approval_needed") APPROVAL_NEEDED,
    @SerialName("turn_completed") TURN_COMPLETED,
    @SerialName("turn_failed") TURN_FAILED,
}

@Serializable
enum class NotificationAlertKind {
    @SerialName("approval_needed") APPROVAL_NEEDED,
    @SerialName("turn_completed") TURN_COMPLETED,
    @SerialName("turn_failed") TURN_FAILED,
    @SerialName("test") TEST,
}

@Serializable
enum class NotificationUrgency {
    @SerialName("high") HIGH,
    @SerialName("normal") NORMAL,
}

@Serializable
enum class NotificationChannelType {
    @SerialName("feishu") FEISHU,
    @SerialName("wecom") WECOM,
    @SerialName("telegram") TELEGRAM,
    @SerialName("bark") BARK,
    @SerialName("webhook") WEBHOOK,
}

@Serializable
data class NotificationAlert(
    val id: String,
    val kind: NotificationAlertKind,
    val urgency: NotificationUrgency,
    val title: String,
    val body: String,
    val hubId: String,
    val hubName: String,
    val sessionId: String? = null,
    val sessionTitle: String? = null,
    val engineId: String? = null,
    val requestId: String? = null,
    val deepLink: String,
    val ts: Long,
)

@Serializable
data class NotificationPushNotification(
    val alert: NotificationAlert,
)

@Serializable
data class NotificationSettings(
    val enabled: Boolean = true,
    val clientPushEnabled: Boolean = true,
    val events: List<NotificationEventKind> = listOf(
        NotificationEventKind.APPROVAL_NEEDED,
        NotificationEventKind.TURN_COMPLETED,
        NotificationEventKind.TURN_FAILED,
    ),
    val approvalDelayMs: Int = 12_000,
    val minTurnDurationMs: Int = 15_000,
    val watchHostSessions: Boolean = true,
)

@Serializable
data class NotificationSettingsPatch(
    val enabled: Boolean? = null,
    val clientPushEnabled: Boolean? = null,
    val events: List<NotificationEventKind>? = null,
    val approvalDelayMs: Int? = null,
    val minTurnDurationMs: Int? = null,
    val watchHostSessions: Boolean? = null,
)

@Serializable
data class NotificationChannelInput(
    val id: String? = null,
    val name: String,
    val type: NotificationChannelType,
    val enabled: Boolean = true,
    val events: List<NotificationEventKind>? = null,
    val url: String? = null,
    val secret: String? = null,
    val clearSecret: Boolean? = null,
    val botToken: String? = null,
    val chatId: String? = null,
    val apiBaseUrl: String? = null,
)

@Serializable
data class NotificationDeliveryRecord(
    val id: String,
    val ts: Long,
    val alertKind: NotificationAlertKind,
    val targetId: String,
    val targetName: String,
    val targetType: String,
    val ok: Boolean,
    val title: String,
    val detail: String? = null,
    val error: String? = null,
)

@Serializable
data class NotificationChannelSummary(
    val id: String,
    val name: String,
    val type: NotificationChannelType,
    val enabled: Boolean,
    val events: List<NotificationEventKind> = emptyList(),
    val endpointPreview: String,
    val url: String? = null,
    val chatId: String? = null,
    val apiBaseUrl: String? = null,
    val hasSecret: Boolean = false,
    val hasBotToken: Boolean = false,
    val lastDelivery: NotificationDeliveryRecord? = null,
)

@Serializable
data class NotificationChannelTypeMeta(
    val type: NotificationChannelType,
    val label: String,
    val description: String,
    val requiresUrl: Boolean,
    val supportsSecret: Boolean,
    val requiresBotToken: Boolean,
)

@Serializable
data class NotificationConfigSnapshot(
    val settings: NotificationSettings = NotificationSettings(),
    val channels: List<NotificationChannelSummary> = emptyList(),
    val supportedChannelTypes: List<NotificationChannelTypeMeta> = emptyList(),
    val activeWatchedHostSessions: Int = 0,
    val connectedClientCount: Int = 0,
    val recentDeliveries: List<NotificationDeliveryRecord> = emptyList(),
)

@Serializable
data class NotificationUpsertChannelParams(
    val channel: NotificationChannelInput,
)

@Serializable
data class NotificationUpsertChannelResult(
    val channel: NotificationChannelSummary,
    val snapshot: NotificationConfigSnapshot,
)

@Serializable
data class NotificationRemoveChannelParams(
    val channelId: String,
)

@Serializable
data class NotificationTestParams(
    val channelId: String? = null,
    val includeClientPush: Boolean? = null,
)

@Serializable
data class NotificationTestResult(
    val ok: Boolean,
    val deliveredCount: Int,
    val results: List<NotificationDeliveryRecord> = emptyList(),
    val snapshot: NotificationConfigSnapshot,
)

@Serializable
enum class TopicStatus {
    @SerialName("active") ACTIVE,
    @SerialName("archived") ARCHIVED,
}

@Serializable
enum class TopicRole {
    @SerialName("main") MAIN,
    @SerialName("design") DESIGN,
    @SerialName("research") RESEARCH,
    @SerialName("review") REVIEW,
    @SerialName("debug") DEBUG,
    @SerialName("ops") OPS,
}

@Serializable
enum class TopicIntent {
    @SerialName("design") DESIGN,
    @SerialName("coding") CODING,
    @SerialName("review") REVIEW,
    @SerialName("debug") DEBUG,
    @SerialName("verify") VERIFY,
    @SerialName("general") GENERAL,
}

@Serializable
enum class TopicDecisionStatus {
    @SerialName("active") ACTIVE,
    @SerialName("needs_confirmation") NEEDS_CONFIRMATION,
    @SerialName("superseded") SUPERSEDED,
}

@Serializable
enum class TopicItemStatus {
    @SerialName("needs_confirmation") NEEDS_CONFIRMATION,
    @SerialName("in_progress") IN_PROGRESS,
    @SerialName("waiting") WAITING,
    @SerialName("pending_verify") PENDING_VERIFY,
    @SerialName("done") DONE,
}

@Serializable
enum class TopicItemPriority {
    @SerialName("p0") P0,
    @SerialName("p1") P1,
    @SerialName("p2") P2,
}

@Serializable
enum class TopicItemKind {
    @SerialName("risk") RISK,
    @SerialName("requirement") REQUIREMENT,
    @SerialName("decision") DECISION,
    @SerialName("followup") FOLLOWUP,
    @SerialName("cleanup") CLEANUP,
    @SerialName("verification") VERIFICATION,
}

@Serializable
data class TopicEvidenceRef(
    val sessionId: String,
    val sessionTitle: String? = null,
    val messageSeq: Int? = null,
    val ts: Long? = null,
    val note: String? = null,
)

@Serializable
data class TopicExternalLink(
    val label: String,
    val url: String,
    val kind: String? = null,
)

@Serializable
data class TopicDecision(
    val id: String,
    val title: String,
    val summary: String,
    val status: TopicDecisionStatus,
    val rationale: String? = null,
    val supersededById: String? = null,
    val evidence: List<TopicEvidenceRef> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class TopicDecisionInput(
    val id: String? = null,
    val title: String,
    val summary: String,
    val status: TopicDecisionStatus? = null,
    val rationale: String? = null,
    val supersededById: String? = null,
    val evidence: List<TopicEvidenceRef>? = null,
)

@Serializable
data class TopicItem(
    val id: String,
    val title: String,
    val summary: String? = null,
    val kind: TopicItemKind,
    val priority: TopicItemPriority,
    val status: TopicItemStatus,
    val waitingFor: String? = null,
    val blockedByIds: List<String> = emptyList(),
    val acceptanceCriteria: String? = null,
    val evidence: List<TopicEvidenceRef> = emptyList(),
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null,
)

@Serializable
data class TopicItemInput(
    val id: String? = null,
    val title: String,
    val summary: String? = null,
    val kind: TopicItemKind? = null,
    val priority: TopicItemPriority? = null,
    val status: TopicItemStatus? = null,
    val waitingFor: String? = null,
    val blockedByIds: List<String>? = null,
    val acceptanceCriteria: String? = null,
    val evidence: List<TopicEvidenceRef>? = null,
)

@Serializable
data class TopicSummary(
    val id: String,
    val title: String,
    val goal: String? = null,
    val primaryWorkspace: String,
    val linkedWorkspaces: List<String> = emptyList(),
    val briefPath: String? = null,
    val status: TopicStatus = TopicStatus.ACTIVE,
    val pinned: Boolean = false,
    val activeWriterSessionId: String? = null,
    val sessionCount: Int = 0,
    val openItemCount: Int = 0,
    val doneItemCount: Int = 0,
    val pendingVerifyCount: Int = 0,
    val needsConfirmationCount: Int = 0,
    val p0Count: Int = 0,
    val waitingCount: Int = 0,
    val decisionCount: Int = 0,
    val lastAutoSyncAt: Long? = null,
    val lastAutoSyncSummary: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
)

@Serializable
data class TopicDetail(
    val id: String,
    val title: String,
    val goal: String? = null,
    val primaryWorkspace: String,
    val linkedWorkspaces: List<String> = emptyList(),
    val briefPath: String? = null,
    val status: TopicStatus = TopicStatus.ACTIVE,
    val pinned: Boolean = false,
    val activeWriterSessionId: String? = null,
    val sessionCount: Int = 0,
    val openItemCount: Int = 0,
    val doneItemCount: Int = 0,
    val pendingVerifyCount: Int = 0,
    val needsConfirmationCount: Int = 0,
    val p0Count: Int = 0,
    val waitingCount: Int = 0,
    val decisionCount: Int = 0,
    val lastAutoSyncAt: Long? = null,
    val lastAutoSyncSummary: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val decisions: List<TopicDecision> = emptyList(),
    val items: List<TopicItem> = emptyList(),
    val links: List<TopicExternalLink> = emptyList(),
    val briefContent: String? = null,
    val briefTruncated: Boolean? = null,
    val sessions: List<SessionMeta> = emptyList(),
    val artifacts: List<ArtifactInfo> = emptyList(),
    val concurrentWriterWarning: String? = null,
)

@Serializable
data class TopicContextPreview(
    val topicId: String,
    val topicTitle: String,
    val intent: TopicIntent,
    val promptPrefix: String,
    val decisionCount: Int = 0,
    val itemCount: Int = 0,
    val sources: List<String> = emptyList(),
    val briefPath: String? = null,
    val hasChanges: Boolean? = null,
    val incremental: Boolean? = null,
    val revision: String? = null,
)

@Serializable
data class TopicExtractedDecisionDraft(
    val title: String,
    val summary: String,
    val status: TopicDecisionStatus = TopicDecisionStatus.NEEDS_CONFIRMATION,
    val rationale: String? = null,
    val evidence: List<TopicEvidenceRef> = emptyList(),
)

@Serializable
data class TopicExtractedItemDraft(
    val title: String,
    val summary: String? = null,
    val kind: TopicItemKind = TopicItemKind.FOLLOWUP,
    val priority: TopicItemPriority = TopicItemPriority.P1,
    val status: TopicItemStatus = TopicItemStatus.NEEDS_CONFIRMATION,
    val waitingFor: String? = null,
    val acceptanceCriteria: String? = null,
    val evidence: List<TopicEvidenceRef> = emptyList(),
)

@Serializable
data class TopicExtractedUpdates(
    val topicId: String,
    val sessionId: String,
    val sessionTitle: String,
    val decisions: List<TopicExtractedDecisionDraft> = emptyList(),
    val items: List<TopicExtractedItemDraft> = emptyList(),
    val links: List<TopicExternalLink> = emptyList(),
    val source: SessionForkMemorySource = SessionForkMemorySource.STRUCTURED,
)

@Serializable
enum class DiscoveredTopicBriefKind {
    @SerialName("brief") BRIEF,
    @SerialName("task") TASK,
    @SerialName("topic") TOPIC,
}

@Serializable
data class DiscoveredTopicBrief(
    val path: String,
    val workspace: String,
    val title: String,
    val kind: DiscoveredTopicBriefKind,
    val existingTopicId: String? = null,
)

@Serializable
data class TopicListParams(
    val workspace: String? = null,
    val includeArchived: Boolean? = null,
)

@Serializable
data class TopicListResult(
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicsUpdatedNotification(
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicGetParams(
    val topicId: String,
)

@Serializable
data class TopicGetResult(
    val topic: TopicDetail,
)

@Serializable
data class TopicCreateParams(
    val title: String,
    val goal: String? = null,
    val primaryWorkspace: String,
    val linkedWorkspaces: List<String>? = null,
    val briefPath: String? = null,
    val pinned: Boolean? = null,
    val links: List<TopicExternalLink>? = null,
    val sessionIds: List<String>? = null,
)

@Serializable
data class TopicMutationResult(
    val topic: TopicDetail,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicUpdateParams(
    val topicId: String,
    val title: String? = null,
    val goal: String? = null,
    val primaryWorkspace: String? = null,
    val linkedWorkspaces: List<String>? = null,
    val briefPath: String? = null,
    val clearBriefPath: Boolean? = null,
    val briefContent: String? = null,
    val status: TopicStatus? = null,
    val pinned: Boolean? = null,
    val activeWriterSessionId: String? = null,
    val clearActiveWriter: Boolean? = null,
    val links: List<TopicExternalLink>? = null,
)

@Serializable
data class TopicDeleteParams(
    val topicId: String,
)

@Serializable
data class TopicDeleteResult(
    val ok: Boolean = true,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicBindSessionParams(
    val sessionId: String,
    val topicId: String? = null,
    val role: TopicRole? = null,
    val clearRole: Boolean? = null,
)

@Serializable
data class TopicBindSessionResult(
    val session: SessionMeta,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicUpsertDecisionParams(
    val topicId: String,
    val decision: TopicDecisionInput,
)

@Serializable
data class TopicUpsertDecisionResult(
    val decision: TopicDecision,
    val topic: TopicDetail,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicDeleteDecisionParams(
    val topicId: String,
    val decisionId: String,
)

@Serializable
data class TopicDeleteChildResult(
    val ok: Boolean = true,
    val topic: TopicDetail,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicUpsertItemParams(
    val topicId: String,
    val item: TopicItemInput,
)

@Serializable
data class TopicUpsertItemResult(
    val item: TopicItem,
    val unlockedItemIds: List<String> = emptyList(),
    val topic: TopicDetail,
    val topics: List<TopicSummary> = emptyList(),
)

@Serializable
data class TopicDeleteItemParams(
    val topicId: String,
    val itemId: String,
)

@Serializable
data class TopicComposeContextParams(
    val topicId: String,
    val sessionId: String? = null,
    val intent: TopicIntent? = null,
    val includeBrief: Boolean? = null,
    val focus: String? = null,
)

@Serializable
data class TopicExtractUpdatesParams(
    val topicId: String,
    val sessionId: String,
)

@Serializable
data class TopicDiscoverBriefsParams(
    val workspace: String? = null,
)

@Serializable
data class TopicDiscoverBriefsResult(
    val briefs: List<DiscoveredTopicBrief> = emptyList(),
)

@Serializable
data class TopicSyncToSessionParams(
    val topicId: String,
    val sessionId: String,
    val intent: TopicIntent? = null,
    val focus: String? = null,
    val clear: Boolean? = null,
)

@Serializable
data class TopicSyncToSessionResult(
    val ok: Boolean = true,
    val cleared: Boolean? = null,
    val preview: TopicContextPreview? = null,
)
`

const outputs = [
  ['protocol-schema/schema/protocol.schema.json', JSON.stringify(bundle, null, 2) + '\n'],
  ['protocol-schema/fixtures/events.json', JSON.stringify(sampleEvents, null, 2) + '\n'],
  ['app/shared/src/commonMain/kotlin/dev/lework/protocol/ProtocolModels.kt', kotlinCode],
] as const

const stale: string[] = []
for (const [relative, text] of outputs) {
  const file = path.join(repoRoot, relative)
  if (checkOnly) {
    if (!fs.existsSync(file) || fs.readFileSync(file, 'utf8') !== text) stale.push(relative)
  } else {
    fs.mkdirSync(path.dirname(file), { recursive: true })
    fs.writeFileSync(file, text, 'utf8')
  }
}

if (stale.length) {
  console.error(`Missing or outdated protocol outputs:\n  - ${stale.join('\n  - ')}\nRun: pnpm --filter @lework/protocol gen`)
  process.exitCode = 1
} else if (checkOnly) {
  console.log('Protocol outputs are up to date.')
} else {
  console.log(`Generated:\n  - ${outputs.map(([file]) => file).join('\n  - ')}`)
}
