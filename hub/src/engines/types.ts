import type {
  AgentEvent,
  AgentEventBody,
  SessionMeta,
  SubagentSummary,
  EngineCapabilities,
  EngineInfo,
  EngineModelSpec,
  EngineStatus,
  ModelOption,
  PromptFileAttachment,
  PromptImageAttachment,
  ReasoningEffort,
  SessionMode,
  SlashCommandInfo,
  ViewerRole,
} from '@lework/protocol'
import type {
  BrowserDirectToolBridge,
  BrowserMcpConnectionInfo,
} from '../browser/types.ts'
import type {
  ControlDirectToolBridge,
  ControlMcpConnectionInfo,
} from '../control-mcp/types.ts'

export type EmitAgentEvent = (body: AgentEventBody) => void

export interface TurnExecutionContext {
  viewerRole: ViewerRole
  viewerSubject?: string
  viewerLabel?: string
  tokenKid?: string
  grants?: string[]
  grantSelections?: Record<string, string[]>
}

export interface StagedPromptImage extends PromptImageAttachment {
  stagedPath: string
  previewBase64?: string
}

export interface StagedPromptFile extends PromptFileAttachment {
  stagedPath: string
  sizeBytes: number
}

export interface EngineSessionInit {
  sessionId: string
  cwd: string
  /** Optional extra workspace roots beyond `cwd` for multi-repo sessions. */
  additionalWorkspaces?: string[]
  providerId?: string
  modelId?: string
  reasoningEffort?: ReasoningEffort
  mode?: SessionMode
  resumeNativeId?: string
  env?: NodeJS.ProcessEnv
  /** Optional Hub-hosted loopback Streamable HTTP MCP gateway for pluggable browser tools. */
  browserMcp?: BrowserMcpConnectionInfo
  /** Optional in-process browser tool bridge for embedded engines (e.g. Pi Engine). */
  browserBridge?: BrowserDirectToolBridge
  /** Optional Hub-hosted loopback Streamable HTTP MCP gateway for owner-only Lework Control Plane tools. */
  controlMcp?: ControlMcpConnectionInfo
  /** Optional in-process Control Plane tool bridge for embedded engines (e.g. Pi Engine). */
  controlBridge?: ControlDirectToolBridge
  emit: EmitAgentEvent
  onModelsChanged?: (currentModel: string | undefined, models: ModelOption[]) => void
  onNativeSessionLinked?: (nativeId: string) => void
  onSlashCommandsChanged?: (commands: SlashCommandInfo[]) => void
  onModeChanged?: (mode: SessionMode) => void
  onSubagentsHint?: () => void
  onLiveSubagentsChanged?: () => void
  onLiveSubagentEvent?: (event: AgentEvent) => void
}

/** Owned by one live engine handle; never reconstruct controls from a host transcript. */
export interface LiveSubagents {
  list(): Array<{ summary: SubagentSummary; historyId?: string }>
  snapshot(id: string): { session: SessionMeta; events: AgentEvent[] } | undefined
  stop(id: string, stopToken: string): Promise<void>
}

export interface EngineSession {
  readonly liveSubagents?: LiveSubagents
  readonly sessionId: string
  readonly cwd: string
  /**
   * Set to `true` when `openSession()` restored prior conversation context from the engine's own
   * persistent store (for example keyed by `sessionId`), so the Hub should not prepend a duplicate
   * `handoffContext` summary on same-engine restore.
   */
  readonly hasRestoredHistory?: boolean
  prompt(
    turnId: string,
    text: string,
    images?: StagedPromptImage[],
    files?: StagedPromptFile[],
    turnContext?: TurnExecutionContext,
  ): Promise<void>
  /** Deliver a reply to the current turn without cancelling it or draining its queue. */
  steer?(text: string): Promise<void>
  /** Request explicit context compaction when supported by the engine. */
  compact?(instructions?: string): Promise<void>
  /** Fork the current native session into a new branch, returning the forked native session ID. */
  fork?(): Promise<{ nativeSessionId: string }>
  /** Reports whether this live session handle actually supports native engine fork. */
  supportsNativeFork?(): boolean
  cancel(): Promise<void>
  respondPermission(
    requestId: string,
    optionId: string | null,
    customInput?: string,
    optionIds?: string[],
    subagentId?: string,
  ): Promise<void>
  setModel?(modelId: string): Promise<void>
  setEffort?(effort: ReasoningEffort): Promise<void>
  setMode?(mode: SessionMode): Promise<void>
  isAlive?(): boolean
  close(): Promise<void>
}

export interface EngineAdapterDefaults {
  defaultModel?: string
  defaultMode?: SessionMode
  defaultEffort?: ReasoningEffort
  supportedModes?: SessionMode[]
  slashCommands?: SlashCommandInfo[]
}

export interface EngineAdapter {
  readonly id: string
  readonly displayName: string
  readonly kind: EngineInfo['kind']
  /** Optional underlying engine family (e.g. `'codex'`, `'agy'`, `'claude'`) for plugin wrappers. */
  readonly engineFamily?: string
  probe(): Promise<EngineStatus>
  supportsAutoReview?(): Promise<boolean>
  capabilities(): EngineCapabilities
  listModels?(): Promise<Array<ModelOption | EngineModelSpec>> | Array<ModelOption | EngineModelSpec>
  defaultModel?(): string | undefined
  engineDefaults?(ctx: {
    supportsAutoReview: boolean
    models: EngineModelSpec[]
  }): Promise<EngineAdapterDefaults | undefined> | EngineAdapterDefaults | undefined
  /** Optional isolated directory containing file-based artifacts for a session owned by this engine. */
  resolveArtifactDir?(ctx: { sessionId: string; nativeId?: string }): string | null | undefined
  /** Read-only until `fork` is invoked. Both operations use the same native session and adapter connection. */
  withForkCursors?<T>(
    nativeId: string, cwd: string,
    visit: (beforeUser: ReadonlyMap<string, string>, fork: (cursorId: string) => Promise<string>) => Promise<T>,
  ): Promise<T>
  openSession(init: EngineSessionInit): Promise<EngineSession>
}
