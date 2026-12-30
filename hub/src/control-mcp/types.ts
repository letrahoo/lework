import type {
  AgentEvent,
  ArtifactContentResult,
  ArtifactInfo,
  AutomationDefinition,
  EngineInfo,
  HubInfo,
  PlanEntry,
  SessionMeta,
  SessionMode,
  SessionSearchParams,
  SessionSearchResult,
  TopicStatus,
} from '@lework/protocol'
import type {
  BrowserCallContext,
  BrowserToolCallResult,
  BrowserToolDef,
} from '../browser/types.ts'
import type { PersistedTopicRecord } from '../storage/topic-store.ts'

export const LEWORK_CONTROL_MCP_SERVER_NAME = 'lework'

export type ControlToolDef = BrowserToolDef
export type ControlToolCallResult = BrowserToolCallResult
export type ControlCallContext = BrowserCallContext

export interface ControlMcpConnectionInfo {
  serverName: string
  url: string
  token: string
  /**
   * Returns true strictly when `toolName` is a built-in read-only Lework Control Plane MCP tool
   * that is safe to auto-approve in ACP adapters.
   */
  isTrustedReadOnlyTool: (toolName: string) => boolean
}

export interface ControlDirectToolBridge {
  readonly serverName: string
  readonly providerName: string
  isTrustedReadOnlyTool: (toolName: string) => boolean
  listTools(): Promise<ControlToolDef[]>
  callTool(
    name: string,
    args: Record<string, unknown>,
    ctx?: ControlCallContext,
  ): Promise<ControlToolCallResult>
}

export type WatchEventKind = 'idle' | 'error' | 'waiting_permission'
export type WatchTriggerMode = 'any' | 'all' | 'each'

export interface SessionWatchSummary {
  id: string
  callerSessionId: string
  kind: 'event' | 'timer' | 'event_with_timeout'
  targetSessionIds: string[]
  events: WatchEventKind[]
  mode: WatchTriggerMode
  matchedSessionIds: string[]
  note: string
  createdAt: number
  firesAt?: number
}

export interface ControlMcpDependencies {
  getHubInfo: () => HubInfo
  getWorkspaceRoots: () => string[]
  isOwnerSession: (sessionId: string) => boolean
  listEngines: () => Promise<EngineInfo[]>
  listSessions: () => SessionMeta[]
  getSessionMeta: (sessionId: string) => SessionMeta | undefined
  getSessionSnapshot: (
    sessionId: string,
    afterSeq?: number,
  ) => { session: SessionMeta; events: AgentEvent[]; latestPlan?: PlanEntry[] } | null
  searchSessions: (params: SessionSearchParams) => SessionSearchResult
  listArtifacts: (sessionId: string) => ArtifactInfo[]
  readArtifact: (sessionId: string, artifactId: string) => ArtifactContentResult
  createSession: (params: {
    engineId: string
    cwd: string
    title?: string
    modelId?: string
    mode?: SessionMode
    topicId?: string
    useWorktree?: boolean
    worktreeBranch?: string
  }) => Promise<SessionMeta>
  promptSession: (
    sessionId: string,
    text: string,
    opts?: { source?: 'control_mcp' | 'watch_wakeup' },
  ) => Promise<{ turnId: string }>
  cancelSession: (sessionId: string) => Promise<void>
  listTopics: () => PersistedTopicRecord[]
  getTopic: (topicId: string) => PersistedTopicRecord | undefined
  readTopicBrief?: (rec: PersistedTopicRecord) => { content?: string; truncated?: boolean; hosted?: boolean }
  createTopic: (input: {
    title: string
    goal?: string
    primaryWorkspace: string
    linkedWorkspaces?: string[]
    briefPath?: string
    briefContent?: string
    pinned?: boolean
  }) => PersistedTopicRecord
  updateTopic: (
    topicId: string,
    patch: {
      title?: string
      goal?: string
      briefPath?: string
      briefContent?: string
      clearLegacyTracked?: boolean
      status?: TopicStatus
      pinned?: boolean
    },
  ) => PersistedTopicRecord
  bindSessionToTopic: (sessionId: string, topicId: string | undefined) => SessionMeta
  onTopicsChanged?: () => void
  notifyUser?: (payload: {
    title: string
    body: string
    urgency?: 'normal' | 'high'
    sessionId?: string
    sessionTitle?: string
    engineId?: string
  }) => Promise<{ ok: boolean; error?: string }>
  listAutomations?: () => AutomationDefinition[]
}
