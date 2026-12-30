import crypto from 'node:crypto'
import fs from 'node:fs'
import http from 'node:http'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { WebSocketServer, WebSocket } from 'ws'
import { z } from 'zod'
import {
  BROWSER_CAPABILITY,
  ErrorCode,
  HUB_PLUGINS_CAPABILITY,
  HUB_SELF_UPDATE_CAPABILITY,
  Methods,
  PROTOCOL_VERSION,
  ReasoningEffort,
  RpcRequest,
  SESSION_MEMORY_FORK_CAPABILITY,
  TERMINAL_CAPABILITY,
  TOPIC_CHANGES_CAPABILITY,
  WORK_TOPICS_CAPABILITY,
  ViewerRole,
  type AgentEvent,
  type AutomationDefinition,
  type AutomationInput,
  type AutomationRun,
  type BrowserCustomProviderInput,
  type BrowserSelectParams,
  type BrowserStateResult,
  type ConnectedClientInfo,
  type GitApplyWorktreeMode,
  type GitHubInlineReviewCommentInput,
  type GitHubMergeMethod,
  type GitHubPrListStateFilter,
  type GitHubReviewEvent,
  type HubInfo,
  type HubUpdateApplyMode,
  type HubUpdateStatus,
  type MethodName,
  type MethodParams,
  type NotificationAlert,
  type NotificationChannelInput,
  type NotificationSettingsPatch,
  type ProfileInfo,
  type PromptFileAttachment,
  type PromptImageAttachment,
  type ProviderConfigInput,
  type SessionForkParams,
  type SessionMeta,
  type SessionMode,
  type SlaveInfo,
  type TerminalCloseParams,
  type TerminalListParams,
  type TerminalOpenParams,
  type TerminalResizeParams,
  type TerminalWriteParams,
  type TopicDecisionInput,
  type TopicExternalLink,
  type TopicIntent,
  type TopicItemInput,
  type TopicRole,
  type TopicStatus,
  type TopicSummary,
  type Workspace,
} from '@lework/protocol'
import {
  OWNER_SUBJECT,
  loadOrCreateConfig,
  normalizeTailscaleAllowlist,
  normalizeTailscaleLoginName,
  persistConfigPatch,
  type HubConfig,
  type TailscaleAllowlistEntry,
} from './config.ts'
import { BonjourAdvertiser, collectLanIpv4Addresses, collectTailscaleIpv4Addresses } from './bonjour.ts'
import { DeviceFlowAuth } from './auth/device-flow-auth.ts'
import { PairingTicketManager } from './auth/pair-manager.ts'
import { TsnetManager } from './auth/tsnet-manager.ts'
import { BrowserManager } from './browser/index.ts'
import { ControlMcpManager } from './control-mcp/index.ts'
import { AttentionRouter } from './notifications/attention.ts'
import { createApnsProvider } from './notifications/apns.ts'
import { HostNotificationWatchdog, NotificationService, NotificationStore } from './notifications/index.ts'
import { AgyEngineAdapter } from './engines/agy-adapter.ts'
import { ClaudeCodeAdapter } from './engines/claude-adapter.ts'
import { CodexEngineAdapter } from './engines/codex-adapter.ts'
import { DshEngineAdapter } from './engines/dsh-adapter.ts'
import { DiagnosticEchoAdapter } from './engines/echo-adapter.ts'
import { PiEngineAdapter } from './engines/pi-adapter.ts'
import type { EngineAdapter } from './engines/types.ts'
import { detectPlatform, defaultDataDir } from './platform/index.ts'
import {
  PluginRegistry,
  translateVirtualWorkspacePath,
  type ResolvedWorkspaceScope,
} from './plugins/plugin-loader.ts'
import type { LeworkHubPlugin } from './plugins/types.ts'
import { ModelRegistry } from './registry/model-registry.ts'
import { HubRpcError, resolveAllowedWorkspacePath } from './security/path-guard.ts'
import {
  attestProof,
  loadOrCreateHubTls,
  shortFingerprint,
  tokenAttestKey,
  tokenKid,
  type HubTlsMaterial,
} from './security/tls.ts'
import { iosStreamEvent, iosStreamPage } from './ios-stream.ts'
import { SessionManager, type ViewerIdentity } from './session-manager.ts'
import { AutomationManager } from './automation/scheduler.ts'
import { ConversationShares } from './storage/conversation-shares.ts'
import {
  composeTopicContext,
  extractTopicUpdatesFromSession,
  inferTopicRoleFromIntent,
  inferTopicRoleFromText,
} from './storage/topic-context.ts'
import { TopicAutoSyncCoordinator } from './storage/topic-auto-sync.ts'
import { TopicBriefWatcher } from './storage/topic-brief-sync.ts'
import { TopicStore } from './storage/topic-store.ts'
import type { HostTaskInspector } from './storage/host-history.ts'
import {
  browseHostDirectories,
  commitWorkspaceChanges,
  createWorkspacePullRequest,
  createWorkspaceSubdirectory,
  discardWorkspaceFile,
  getManagedWorktreesRoot,
  getReadableFileRoots,
  inspectWorkspaceGitStatus,
  isGitDirectory,
  listWorkspaceDirectory,
  pushWorkspaceBranch,
  readWorkspaceFile,
  readWorkspaceGitDiff,
  resolveAddableProjectDirectory,
  searchWorkspaceFiles,
  stageWorkspaceFiles,
  unstageWorkspaceFiles,
} from './storage/workspace-fs.ts'
import { UsageService } from './usage/index.ts'
import { GitHubService } from './github/github-service.ts'
import { TerminalManager, type TerminalManagerOptions } from './terminal/terminal-manager.ts'
import { HUB_VERSION } from './version.ts'
import { HubUpdateManager } from './updates/manager.ts'
import { EXIT_CODE_APPLY_UPDATE } from './updates/runtime-paths.ts'

/**
 * Methods that stay available even when the pre-restart update fence is engaged so clients can
 * inspect update progress, cancel active work, or respond to approvals cleanly.
 */
const UPDATE_FENCE_BYPASS_METHODS = new Set<MethodName>([
  'hub.hello',
  'hub.status',
  'portal.list',
  'hub.update.status',
  'hub.update.check',
  'hub.update.apply',
  'hub.update.cancel',
  'hub.update.configure',
  'slave.list',
  'profile.list',
  'provider.list',
  'engine.list',
  'workspace.list',
  'workspace.files',
  'host.browseDirs',
  'fs.list',
  'fs.read',
  'session.list',
  'session.search',
  'session.forkPreview',
  'session.cancel',
  'artifact.list',
  'artifact.read',
  'stream.subscribe',
  'stream.unsubscribe',
  'approval.respond',
  'checkpoint.list',
  'usage.summary',
  'usage.quota',
  'usage.session',
  'usage.proxy',
  'git.status',
  'git.diff',
  'automation.list',
  'automation.runs',
  'terminal.list',
  'terminal.close',
  'browser.list',
  'topic.list',
  'topic.get',
  'topic.composeContext',
  'topic.discoverBriefs',
])

interface ClientConn {
  id: number
  ws: WebSocket
  remoteAddr: string
  channel: string
  connectedAtMs: number
  lastActiveAtMs: number
  clientLabel: string | null
  clientName: string | null
  clientPlatform: string | null
  clientVersion: string | null
  enumFilter?: ReturnType<typeof clientEnumFilter>
  supportsCodexFullAccess?: boolean
  supportsEmbeddedPortals?: boolean
  protocolVersion: number | null
  authenticated: boolean
  viewerRole: ViewerRole
  viewerSubject: string
  viewerLabel: string | null
  tokenKid: string | null
  isAlive: boolean
  subscribedSessions: Set<string>
  // Legacy clients queue via topic.syncToSession. Never share a selection between devices.
  topicSelections?: Map<string, ReturnType<HubServer['previewTopicChanges']>>
  subscribedTerminals: Set<string>
  helloTimer: NodeJS.Timeout | null
}

// Older Kotlin clients reject the whole response on one unknown enum. Negotiate
// approval modes and reasoning levels independently, without changing stored data.
function clientEnumFilter(client?: MethodParams<'hub.hello'>['client']) {
  const supportsReview = client?.supportsCodexAutoReview === true
  const supportsFullAccess = client?.supportsCodexFullAccess === true
  const supportsMode = (mode: unknown) =>
    (mode !== 'autoReview' || supportsReview) && (mode !== 'fullAccess' || supportsFullAccess)
  const allowed = new Set(client?.supportedReasoningEfforts ?? ['low', 'medium', 'high', 'xhigh', 'max'])
  const allEfforts = ReasoningEffort.options.every(level => allowed.has(level))
  if (supportsReview && supportsFullAccess && allEfforts) return undefined
  return function (this: Record<string, unknown>, key: string, value: unknown) {
    if (!supportsReview || !supportsFullAccess) {
      if (key === 'supportedModes' && Array.isArray(value)) {
        return value.filter(supportsMode)
      }
      if ((key === 'defaultMode' || key === 'mode') && !supportsMode(value)) return 'auto'
    }
    if (!allEfforts && this.id) {
      if (key === 'efforts' && this.name && Array.isArray(value)) return value.filter(level => allowed.has(level))
      if ((key === 'reasoningEffort' || key === 'defaultEffort') && typeof value === 'string' && !allowed.has(value)) {
        return undefined
      }
    }
    return value
  }
}

export function inferClientChannel(remoteAddr: string): string {
  const clean = remoteAddr.trim().replace(/^::ffff:/i, '').toLowerCase()
  if (!clean || clean === '127.0.0.1' || clean === '::1' || clean === 'localhost') {
    return 'loopback'
  }
  const m = clean.match(/^(\d+)\.(\d+)\.(\d+)\.(\d+)$/)
  if (m) {
    const a = Number(m[1])
    const b = Number(m[2])
    if (a === 100 && b >= 64 && b <= 127) return 'tailscale'
    if (a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)) return 'lan'
  }
  if (clean.startsWith('fd7a:115c:a1e0:')) return 'tailscale'
  if (clean.startsWith('fe80:') || clean.startsWith('fc') || clean.startsWith('fd')) return 'lan'
  return 'remote'
}

export interface HubServerOptions {
  config: HubConfig
  adapters?: EngineAdapter[]
  hostInspector?: HostTaskInspector
  usageService?: UsageService
  githubService?: GitHubService
  tsnetManager?: TsnetManager
  notificationService?: NotificationService
  /** Optional isolated directory for automation persistence (used in tests). */
  automationDataDir?: string
  /** TLS identity; defaults to the persistent self-signed identity under `~/.lework/tls`. */
  tls?: HubTlsMaterial
  /** Optional override for config.json persistence (`null` disables disk writes in tests). */
  configFilePath?: string | null
  /** Optional home directory override for `host.browseDirs` / `~` expansion in tests. */
  browseHomeDir?: string
  /** Optional custom HubUpdateManager (used in tests). */
  updateManager?: HubUpdateManager
  /** Optional hook invoked when a staged Hub upgrade is ready to exit and hand off to supervisor. */
  onTriggerUpdateRestart?: () => Promise<void> | void
  /** Optional terminal PTY overrides (used in tests). */
  terminalOptions?: TerminalManagerOptions
  /** Optional in-memory trusted Hub plugins (used in tests alongside `config.plugins` file paths). */
  plugins?: LeworkHubPlugin[]
  /** Optional custom BrowserManager (used in tests). */
  browserManager?: BrowserManager
  /** Optional isolated directory for browser capture artifacts (used in tests). */
  browserDataDir?: string
  /** Optional isolated directory for work topics persistence (used in tests). */
  topicDataDir?: string
  /** Optional fetch override for TopicAutoSyncCoordinator LLM reconciliation (used in tests). */
  topicAutoSyncFetchFn?: typeof fetch
}

const HELLO_DEADLINE_MS = 10_000
const MOBILE_HEARTBEAT_GRACE_MS = 5 * 60_000
const MOBILE_HEARTBEAT_MAX_BACKLOG = 1024 * 1024
const MAX_PREAUTH_CONNECTIONS = 32
const MAX_REMOTE_SLAVES = 32
const WS_MAX_PAYLOAD = 32 * 1024 * 1024
const AUTH_FAILURE_DELAY_MS = 400

const SlaveRegistration = z.object({
  token: z.string().min(8).max(256),
  slave: z.object({
    id: z.string().regex(/^[A-Za-z0-9_.:-]{1,64}$/),
    name: z.string().max(80),
    platform: z.enum(['darwin', 'linux', 'win32', 'other']),
    engines: z.array(z.string().max(32)).max(32),
  }),
})

export class HubServer {
  private readonly httpServer: http.Server
  private readonly wss: WebSocketServer
  private readonly clients = new Set<ClientConn>()
  private nextClientConnId = 1
  private readonly remoteSlaves = new Map<string, SlaveInfo>()
  private readonly sessionManager: SessionManager
  private readonly shares: ConversationShares
  private readonly topicStore: TopicStore
  private readonly topicBriefWatcher: TopicBriefWatcher
  private readonly topicAutoSync: TopicAutoSyncCoordinator
  private readonly lastTopicSessionState = new Map<string, SessionMeta['state']>()
  private readonly pendingEditToolPaths = new Map<string, { paths: string[]; cwd?: string }>()
  private readonly registry: ModelRegistry
  private readonly usageService: UsageService
  private readonly githubService: GitHubService
  private readonly deviceAuth: DeviceFlowAuth
  private readonly pairManager = new PairingTicketManager()
  private readonly tsnetManager: TsnetManager
  private readonly apns = createApnsProvider()
  private readonly attention = new AttentionRouter(this.apns, kid => this.attestKeyForKid(kid) !== null)
  private readonly notificationService: NotificationService
  private readonly hostWatchdog: HostNotificationWatchdog
  private readonly automationManager: AutomationManager
  private readonly updateManager: HubUpdateManager
  private readonly terminalManager: TerminalManager
  private readonly pluginRegistry = new PluginRegistry()
  private readonly inlinePlugins: LeworkHubPlugin[]
  private pluginsLoadedPromise: Promise<void> | null = null
  private readonly browserManager: BrowserManager
  readonly controlMcpManager: ControlMcpManager
  private readonly config: HubConfig
  private bonjour: BonjourAdvertiser | null = null
  private wsHeartbeatTimer: NodeJS.Timeout | null = null
  private boundPort = 0
  private ready = false
  private stopping = false
  private readonly tls: HubTlsMaterial
  private readonly configFilePath: string | null | undefined
  private readonly browseHomeDir: string | undefined

  constructor(opts: HubServerOptions) {
    this.config = opts.config
    this.inlinePlugins = opts.plugins ?? []
    this.configFilePath = opts.configFilePath
    this.browseHomeDir = opts.browseHomeDir
    this.tls = opts.tls ?? loadOrCreateHubTls({ commonName: `lework-${opts.config.hubId}` })
    this.deviceAuth = new DeviceFlowAuth({ hubId: this.config.hubId })
    this.tsnetManager =
      opts.tsnetManager ??
      new TsnetManager({
        hubName: this.config.name,
        hubPort: this.config.port,
        controlUrl: this.config.tsnetControlUrl,
        allowlist: this.config.tailscaleAllowlist,
        autoStart: this.config.tsnetEnabled,
      })
    const defaultCwd = this.discoverWorkspaces()[0]?.path
    this.registry = new ModelRegistry(this.config.hubId, this.config.cpaEndpoint, defaultCwd)

    const adapters = opts.adapters ?? [
      new ClaudeCodeAdapter(),
      new PiEngineAdapter(this.config.cpaEndpoint, this.registry),
      new CodexEngineAdapter(),
      new AgyEngineAdapter(),
      new DshEngineAdapter(),
      new DiagnosticEchoAdapter(),
    ]

    this.sessionManager = new SessionManager(
      () => this.effectiveWorkspaceRoots(),
      adapters,
      {
        onEvent: ev => this.broadcastSessionEvent(ev),
        onSessionUpdated: meta => this.broadcastSessionUpdated(meta),
        sessionTopic: meta => {
          // An unreadable store must not break dispatch or deliver an unverified binding.
          try { return this.topicStore.resolveSessionTopicId(meta) } catch { return undefined }
        },
      },
      this.registry,
      opts.hostInspector,
    )

    this.shares = new ConversationShares(this.config.hubId, this.sessionManager)
    const topicFilePath = opts.topicDataDir
      ? path.join(opts.topicDataDir, 'topics.json')
      : opts.configFilePath === null || (Boolean(process.env.VITEST) && !process.env.LEWORK_HOME)
        ? null
        : undefined
    this.topicStore = new TopicStore(topicFilePath)
    this.topicAutoSync = new TopicAutoSyncCoordinator({
      topicStore: this.topicStore,
      getAllowedRoots: () => this.effectiveWorkspaceRoots(),
      getSessionContext: sid => {
        try {
          const snap = this.sessionManager.getSessionContextForTopic(sid)
          return { meta: snap.meta, events: snap.events }
        } catch {
          return null
        }
      },
      resolveHttpModelCandidate: () => {
        const cand = this.registry.resolveAutoTitleCandidate()
        return cand && cand.kind !== 'claude-cli' ? cand : undefined
      },
      onTopicChanged: () => {
        this.broadcastTopicsUpdated()
      },
      ...(opts.topicAutoSyncFetchFn ? { fetchFn: opts.topicAutoSyncFetchFn } : {}),
    })
    this.topicBriefWatcher = new TopicBriefWatcher(topicId => {
      this.topicAutoSync.reconcileBriefNow(topicId)
    })
    const sessionSnapshotProvider = (sessionId: string) => {
      try {
        const snap = this.sessionManager.subscribeSnapshot(sessionId, -1)
        const nativeId = this.sessionManager.getSessionNativeId(sessionId)
        return {
          session: snap.session,
          events: snap.events,
          ...(nativeId ? { nativeId } : {}),
        }
      } catch {
        return null
      }
    }

    if (opts.usageService) {
      opts.usageService.setSessionSnapshotProvider(sessionSnapshotProvider)
      this.usageService = opts.usageService
    } else {
      this.usageService = new UsageService({
        cpaEndpoint: this.config.cpaEndpoint,
        cpaManagementKey: this.config.cpaManagementKey,
        getCpaEndpoint: () => this.registry.getCpaEndpoint(),
        getCpaApiKey: () => this.registry.getCpaApiKey(),
        getSessionSnapshot: sessionSnapshotProvider,
      })
    }

    this.githubService = opts.githubService ?? new GitHubService()
    this.hostWatchdog = new HostNotificationWatchdog({
      shouldRun: () => !this.stopping && this.notificationService.shouldWatchHostSessions(
        this.countNotificationClients() || Number(this.attention.hasBackgroundTarget()),
      ),
      discoverActiveHostSessions: () => this.sessionManager.discoverActiveHostSessions(),
      retainHostWatch: sid => this.sessionManager.retainHostWatch(sid),
      releaseHostWatch: sid => this.sessionManager.releaseHostWatch(sid),
    })

    this.notificationService =
      opts.notificationService ??
      new NotificationService({
        store: new NotificationStore({ legacy: this.config.notifications }),
        getHubInfo: () => this.getHubInfo(),
        getSessionMeta: sid => this.sessionManager.getSessionMeta(sid),
        getActiveSubscriberCount: sid => this.countSubscribers(sid),
        isAutomationSession: sid => this.automationManager?.isAutomationSession(sid) ?? false,
        shouldSuppressPermissionNotification: sid =>
          this.automationManager?.shouldSuppressPermissionNotification(sid) ?? false,
        getConnectedClientCount: () => this.countNotificationClients(),
        getActiveWatchedHostSessionCount: () => this.hostWatchdog.activeCount,
        routeClientAlert: async (alert, targetSubject) =>
          Number(await this.attention.route(alert, targetSubject)),
        onConfigChanged: () => this.hostWatchdog.sync(),
      })

    this.automationManager = new AutomationManager({
      workspaceRoots: () => this.effectiveWorkspaceRoots(),
      resolveScopedWorkspaceRoots: async viewer => this.resolveViewerScopedRoots(viewer),
      canAccessEngine: async (viewer, engineId) => {
        if (viewer.role === 'owner') return true
        await this.ensurePluginsLoaded()
        const isPluginEngine = this.pluginRegistry.getRegisteredEngines().some(e => e.id === engineId)
        if (!isPluginEngine) return false
        return this.pluginRegistry.canAccessEngine({
          viewerRole: viewer.role,
          viewerSubject: viewer.subject,
          engineId,
        })
      },
      listAllowedEnginesForViewer: async viewer => this.listAllowedEnginesForViewer(viewer),
      sessionBridge: this.sessionManager,
      getHubInfo: () => this.getHubInfo(),
      notifier: this.notificationService,
      onAutomationsUpdated: payload => this.broadcastAutomationUpdated(payload),
      onRunUpdated: payload => this.broadcastAutomationRunUpdated(payload),
      ...(opts.automationDataDir ? { dataDir: opts.automationDataDir } : {}),
    })

    const restartTrigger =
      opts.onTriggerUpdateRestart ??
      (async () => {
        // Give WebSocket notifications a brief window to flush to connected clients before exit.
        await delay(250)
        await this.stop()
        process.exit(EXIT_CODE_APPLY_UPDATE)
      })

    this.updateManager =
      opts.updateManager ??
      new HubUpdateManager({
        idleGate: this.sessionManager.updateGate,
        getPort: () => this.boundPort || this.config.port,
        getBusyTaskCount: () =>
          this.sessionManager.countUpdateBlockingWork() + this.automationManager.countRunning(),
        onStatusChanged: status => this.broadcastHubUpdateChanged(status),
        onTriggerRestart: restartTrigger,
      })

    this.terminalManager = new TerminalManager(
      this.sessionManager,
      {
        onOutput: (terminalId, seq, dataBase64) =>
          this.broadcastTerminalOutput(terminalId, seq, dataBase64),
        onExited: (terminalId, exitCode, signal) =>
          this.broadcastTerminalExited(terminalId, exitCode, signal),
      },
      opts.terminalOptions,
    )
    this.sessionManager.setTerminalOccupancyChecker(sid =>
      this.terminalManager.hasRunningEngineTerminalForSession(sid),
    )

    this.browserManager =
      opts.browserManager ??
      new BrowserManager({
        initialConfig: this.config.browser,
        dataDir: opts.browserDataDir,
        onPersistConfig: nextBrowser => {
          this.config.browser = nextBrowser
          if (this.configFilePath === null) return
          try {
            persistConfigPatch({ browser: nextBrowser }, this.configFilePath)
          } catch {
            // ignore if read-only in test env
          }
        },
        onStateChanged: state => this.broadcastBrowserUpdated(state),
        onArtifactCaptured: sid => this.sessionManager.notifyBrowserArtifactCaptured(sid),
      })
    this.sessionManager.setBrowserManager(this.browserManager, opts.browserDataDir)

    this.controlMcpManager = new ControlMcpManager({
      getHubInfo: () => this.getHubInfo(),
      getWorkspaceRoots: () => this.effectiveWorkspaceRoots(),
      isOwnerSession: sid => this.sessionManager.getSessionOwner(sid).role === 'owner',
      listEngines: () => this.sessionManager.listEngines(),
      listSessions: () => this.sessionManager.listSessions(undefined, 'owner'),
      getSessionMeta: sid => this.sessionManager.getSessionMeta(sid),
      getSessionSnapshot: (sid, afterSeq = -1) => {
        try {
          const snap = this.sessionManager.subscribeSnapshot(sid, afterSeq)
          return {
            session: snap.session,
            events: snap.events,
            ...(snap.latestPlan ? { latestPlan: snap.latestPlan } : {}),
          }
        } catch {
          return null
        }
      },
      searchSessions: params => this.sessionManager.searchSessions(params, 'owner'),
      listArtifacts: sid => this.sessionManager.listArtifacts(sid),
      readArtifact: (sid, artifactId) => this.sessionManager.readArtifact(sid, artifactId),
      createSession: params =>
        this.sessionManager.createSession({
          ...params,
          viewerRole: 'owner',
          viewerSubject: OWNER_SUBJECT,
        }),
      promptSession: (sid, text) => this.sessionManager.prompt(sid, text),
      cancelSession: sid => this.sessionManager.cancel(sid),
      listTopics: () => this.topicStore.listRecords(),
      getTopic: topicId => this.topicStore.getRecord(topicId),
      createTopic: input => this.topicStore.create(input, this.effectiveWorkspaceRoots()),
      updateTopic: (topicId, patch) =>
        this.topicStore.update(topicId, patch, this.effectiveWorkspaceRoots()),
      reconcileTopicBrief: topicId =>
        this.topicStore.reconcileBrief(topicId, this.effectiveWorkspaceRoots()),
      upsertTopicItem: (topicId, input) => this.topicStore.upsertItem(topicId, input),
      deleteTopicItem: (topicId, itemId) => this.topicStore.deleteItem(topicId, itemId),
      upsertTopicDecision: (topicId, input) => this.topicStore.upsertDecision(topicId, input),
      deleteTopicDecision: (topicId, decisionId) =>
        this.topicStore.deleteDecision(topicId, decisionId),
      bindSessionToTopic: (sid, topicId) => this.sessionManager.bindSessionToTopic(sid, topicId),
      onTopicsChanged: () => {
        this.syncTopicBriefWatches()
        this.broadcastTopicsUpdated()
      },
      notifyUser: payload =>
        this.notificationService.notifyCustom({
          kind: payload.urgency === 'high' ? 'turn_failed' : 'turn_completed',
          title: payload.title,
          body: payload.body,
          urgency: payload.urgency,
          sessionId: payload.sessionId,
          sessionTitle: payload.sessionTitle,
          engineId: payload.engineId,
        }),
      listAutomations: () => this.automationManager.listState().automations,
    })
    this.sessionManager.setControlMcpManager(this.controlMcpManager)

    // TLS terminates here (end-to-end): relays / SSH tunnels only forward ciphertext.
    this.httpServer = https.createServer(
      { key: this.tls.key, cert: this.tls.cert, minVersion: 'TLSv1.2' },
      (req, res) => {
        void this.handleHttp(req, res)
      },
    )

    this.wss = new WebSocketServer({ noServer: true, maxPayload: WS_MAX_PAYLOAD })
    this.httpServer.on('upgrade', (req, socket, head) => {
      if (this.stopping) {
        socket.destroy()
        return
      }
      const url = new URL(req.url ?? '/', 'https://localhost')
      // Browsers always send Origin on WebSocket upgrades; native clients don't. Rejecting it
      // blocks cross-site WebSocket hijacking / DNS-rebinding from malicious web pages.
      if (req.headers.origin) {
        socket.end('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n')
        return
      }
      if (url.pathname === '/v1/ws') {
        const preauth = [...this.clients].filter(c => !c.authenticated).length
        if (preauth >= MAX_PREAUTH_CONNECTIONS) {
          socket.end('HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\n\r\n')
          return
        }
        this.wss.handleUpgrade(req, socket, head, ws => {
          this.handleConnection(ws, req.socket.remoteAddress ?? 'unknown')
        })
        return
      }
      if (url.pathname === '/v1/slave-ws') {
        this.wss.handleUpgrade(req, socket, head, ws => {
          this.handleSlaveConnection(ws)
        })
        return
      }
      socket.destroy()
    })
  }

  /** SHA-256 (hex) of this Hub's TLS leaf certificate — what clients pin. */
  get tlsFingerprint(): string {
    return this.tls.fingerprint
  }

  private effectiveWorkspaceRoots(): string[] {
    return [
      ...new Set([
        ...this.config.workspaceRoots,
        ...(this.config.projects ?? []),
        getManagedWorktreesRoot(),
      ]),
    ]
  }

  private effectiveThumbnailWorkspaceRoots(viewer: ViewerIdentity): string[] {
    const sessionCwds = this.sessionManager
      .listSessions(undefined, viewer)
      .map(s => s.cwd)
      .filter((cwd): cwd is string => typeof cwd === 'string' && cwd.trim().length > 0)
    return [...new Set([...this.effectiveWorkspaceRoots(), ...sessionCwds])]
  }

  private persistProjectsConfig(): void {
    if (this.configFilePath === null) return
    try {
      const next = this.config.projects && this.config.projects.length > 0 ? this.config.projects : undefined
      persistConfigPatch({ projects: next }, this.configFilePath)
    } catch {
      // ignore if read-only in test env
    }
  }

  getHubInfo(): HubInfo {
    return {
      id: this.config.hubId,
      name: this.config.name,
      role: this.config.role,
      platform: detectPlatform(),
      version: HUB_VERSION,
    }
  }

  async ensurePluginsLoaded(): Promise<void> {
    if (!this.pluginsLoadedPromise) {
      this.pluginsLoadedPromise = (async () => {
        if (this.inlinePlugins.length === 0 && (!this.config.plugins || this.config.plugins.length === 0)) {
          return
        }
        const ctx = this.pluginRegistry.createContext({
          hubId: this.config.hubId,
          dataDir: defaultDataDir(),
          cpaEndpoint: this.config.cpaEndpoint,
          modelBridge: {
            getCpaEndpoint: () => this.registry.getCpaEndpoint(),
            getCpaApiKey: () => this.registry.getCpaApiKey(),
            listModels: () =>
              this.registry.getCachedCpaModels().map(id => ({
                id,
                name: id,
                providerId: 'cpa_local',
              })),
          },
        })
        if (this.inlinePlugins.length > 0) {
          await this.pluginRegistry.registerPlugins(this.inlinePlugins, ctx)
        }
        if (this.config.plugins && this.config.plugins.length > 0) {
          await this.pluginRegistry.loadFromPaths(this.config.plugins, ctx)
        }
        for (const adapter of this.pluginRegistry.getRegisteredEngines()) {
          this.sessionManager.registerAdapter(adapter, { isPlugin: true })
        }
      })()
    }
    await this.pluginsLoadedPromise
  }

  async start(): Promise<{ port: number; host: string }> {
    await this.ensurePluginsLoaded()
    await new Promise<void>((resolve, reject) => {
      this.httpServer.once('error', reject)
      this.httpServer.listen(this.config.port, this.config.host, () => {
        this.httpServer.removeListener('error', reject)
        resolve()
      })
    })
    const addr = this.httpServer.address()
    const port = typeof addr === 'object' && addr ? addr.port : this.config.port
    this.boundPort = port
    this.bonjour = new BonjourAdvertiser({
      name: this.config.name,
      hubId: this.config.hubId,
      host: this.config.host,
      port,
      shortFingerprint: shortFingerprint(this.tls.fingerprint),
    })
    this.bonjour.start()
    await this.tsnetManager.startIfConfigured(port)
    this.automationManager.start()
    this.shares.startCleanup()
    this.updateManager.start()
    await this.browserManager.start()
    await this.controlMcpManager.start()
    this.hostWatchdog.sync()
    try {
      this.topicStore.reconcileAllActiveBriefs(this.effectiveWorkspaceRoots())
      this.syncTopicBriefWatches()
    } catch {
      // An unreadable topics store must not prevent Hub startup.
    }
    if (!this.wsHeartbeatTimer) {
      this.wsHeartbeatTimer = setInterval(() => {
        for (const c of this.clients) {
          if (c.ws.readyState !== WebSocket.OPEN) continue
          // Suspended mobile apps may not service pings. Only inbound traffic renews
          // the grace period. Fall back to stream replay if the socket stops draining.
          const allowSuspension = c.authenticated && c.clientName === 'lework-mobile' &&
            Date.now() - c.lastActiveAtMs < MOBILE_HEARTBEAT_GRACE_MS &&
            c.ws.bufferedAmount < MOBILE_HEARTBEAT_MAX_BACKLOG
          if (!c.isAlive && !allowSuspension) {
            this.logWs(
              `#${c.id} heartbeat timeout client=${c.clientLabel ?? 'unauth'} remote=${c.remoteAddr}; terminating`,
              true,
            )
            c.ws.terminate()
            continue
          }
          c.isAlive = false
          try {
            c.ws.ping()
          } catch {
            // ignore broken socket
          }
        }
      }, 20_000)
      this.wsHeartbeatTimer.unref()
    }
    this.ready = true
    return { port, host: this.config.host }
  }

  async stop(): Promise<void> {
    this.stopping = true
    this.ready = false
    this.updateManager.stop()
    if (this.wsHeartbeatTimer) {
      clearInterval(this.wsHeartbeatTimer)
      this.wsHeartbeatTimer = null
    }
    await this.automationManager.stop()
    this.hostWatchdog.stop()
    this.topicBriefWatcher.stop()
    this.topicAutoSync.stop()
    this.notificationService.dispose()
    this.apns?.dispose()
    this.bonjour?.stop()
    this.bonjour = null
    await this.tsnetManager.stop()
    for (const c of this.clients) {
      try {
        c.ws.close()
      } catch {
        // ignore
      }
    }
    this.clients.clear()
    this.terminalManager.closeAll()
    await this.sessionManager.closeAll()
    await this.pluginRegistry.stopAll()
    await this.controlMcpManager.stop()
    await this.browserManager.stop()
    this.shares.close()
    await new Promise<void>(resolve => {
      this.wss.close(() => {
        this.httpServer.close(() => resolve())
      })
    })
  }

  private viewerOf(conn: ClientConn): ViewerIdentity {
    return {
      role: conn.viewerRole,
      subject: conn.viewerSubject,
      ...(conn.viewerLabel ? { label: conn.viewerLabel } : {}),
    }
  }

  async buildStatus(
    viewerInput: ViewerIdentity | ViewerRole = 'owner',
    supportsEmbeddedPortals = false,
  ) {
    const viewer: ViewerIdentity =
      typeof viewerInput === 'string'
        ? { role: viewerInput, subject: viewerInput === 'owner' ? OWNER_SUBJECT : `legacy:${viewerInput}` }
        : viewerInput
    const viewerRole = viewer.role
    await this.ensurePluginsLoaded()
    await this.registry.refreshProviders()
    const allEngines = await this.sessionManager.listEngines({
      grantSpecsResolver: engineId => this.pluginRegistry.getGrantSpecsForEngine(engineId, viewerRole),
    })
    const pluginEngineIds = new Set(this.pluginRegistry.getRegisteredEngines().map(e => e.id))
    let engines = allEngines
    if (viewerRole !== 'owner') {
      const allowed: typeof allEngines = []
      for (const eng of allEngines) {
        if (!pluginEngineIds.has(eng.id)) continue
        const ok = await this.pluginRegistry.canAccessEngine({
          viewerRole,
          viewerSubject: viewer.subject,
          viewerLabel: viewer.label,
          engineId: eng.id,
        })
        if (ok) allowed.push(eng)
      }
      engines = allowed
    }
    const installedSet = new Set(engines.filter(e => e.status.installed).map(e => e.id))
    const providers = viewerRole === 'owner' ? this.registry.listProviders(allEngines) : []
    const hub = this.getHubInfo()
    const selfSlave: SlaveInfo = {
      id: hub.id,
      name: `${hub.name} (${hub.role})`,
      platform: hub.platform,
      online: true,
      engines: [...installedSet],
      lastSeenAt: Date.now(),
    }
    const slaves = viewerRole === 'owner' ? [selfSlave, ...this.remoteSlaves.values()] : [selfSlave]
    const brand = this.pluginRegistry.getBrand()
    const portals = await this.pluginRegistry.listPortals({
      viewerRole,
      viewerSubject: viewer.subject,
      viewerLabel: viewer.label,
      refreshHealth: false,
      supportsEmbeddedPortals,
    })
    const quickActions = this.pluginRegistry.listQuickActions(viewerRole)
    const browser = viewerRole === 'owner' ? await this.browserManager.getState() : undefined
    return {
      hub,
      slaves,
      engines,
      providers,
      profiles: viewerRole === 'owner' ? this.registry.listProfiles() : [],
      ...(viewerRole === 'owner' ? { connectedClients: this.getConnectedClients() } : {}),
      ...(brand ? { brand } : {}),
      viewerRole,
      viewerSubject: viewer.subject,
      ...(portals.length > 0 ? { portals } : {}),
      ...(quickActions.length > 0 ? { quickActions } : {}),
      ...(browser ? { browser } : {}),
    }
  }

  getConnectedClients(): ConnectedClientInfo[] {
    const out: ConnectedClientInfo[] = []
    for (const c of this.clients) {
      if (!c.authenticated || c.ws.readyState !== WebSocket.OPEN) continue
      const cleanRemote = c.remoteAddr.replace(/^::ffff:/i, '')
      out.push({
        id: `c_${c.id}`,
        name: c.clientName ?? 'client',
        platform: c.clientPlatform ?? 'unknown',
        version: c.clientVersion ?? 'unknown',
        protocolVersion: c.protocolVersion ?? PROTOCOL_VERSION,
        channel: c.channel,
        ...(cleanRemote && cleanRemote !== 'unknown' ? { remoteAddress: cleanRemote } : {}),
        connectedAt: c.connectedAtMs,
        lastActiveAt: c.lastActiveAtMs,
        subscribedSessionCount: c.subscribedSessions.size,
      })
    }
    return out.sort((a, b) => b.lastActiveAt - a.lastActiveAt)
  }

  private async resolveViewerScopedScope(viewer: ViewerIdentity): Promise<ResolvedWorkspaceScope> {
    if (viewer.role === 'owner') return { roots: [], virtualMounts: [] }
    await this.ensurePluginsLoaded()
    return this.pluginRegistry.resolveWorkspaceScopeDetails({
      viewerRole: viewer.role,
      viewerSubject: viewer.subject,
      viewerLabel: viewer.label,
    })
  }

  private async resolveViewerScopedRoots(viewer: ViewerIdentity): Promise<string[]> {
    return (await this.resolveViewerScopedScope(viewer)).roots
  }

  private async listAllowedEnginesForViewer(viewer: ViewerIdentity) {
    await this.ensurePluginsLoaded()
    const allEngines = await this.sessionManager.listEngines({
      grantSpecsResolver: engineId => this.pluginRegistry.getGrantSpecsForEngine(engineId, viewer.role),
    })
    if (viewer.role === 'owner') return allEngines
    const pluginEngineIds = new Set(this.pluginRegistry.getRegisteredEngines().map(e => e.id))
    const allowed: typeof allEngines = []
    for (const eng of allEngines) {
      if (!pluginEngineIds.has(eng.id)) continue
      const ok = await this.pluginRegistry.canAccessEngine({
        viewerRole: viewer.role,
        viewerSubject: viewer.subject,
        viewerLabel: viewer.label,
        engineId: eng.id,
      })
      if (ok) allowed.push(eng)
    }
    return allowed
  }

  discoverScopedWorkspaces(scopedRoots: string[]): Workspace[] {
    if (scopedRoots.length === 0) return []
    const pinnedOut: Workspace[] = []
    const childOut: Workspace[] = []
    const seen = new Set<string>()

    const buildItem = (real: string, pinned: boolean): Workspace => {
      const id = `ws_${crypto.createHash('sha1').update(real).digest('hex').slice(0, 10)}`
      const isGitRepo = isGitDirectory(real)
      return {
        id,
        name: path.basename(real) || real,
        path: real,
        ...(pinned ? { pinned: true } : {}),
        ...(isGitRepo ? { isGitRepo: true } : {}),
      }
    }

    for (const root of scopedRoots) {
      let realRoot: string
      try {
        realRoot = resolveAllowedWorkspacePath(root, scopedRoots)
      } catch {
        continue
      }
      if (!seen.has(realRoot)) {
        seen.add(realRoot)
        pinnedOut.push(buildItem(realRoot, true))
      }
      try {
        const entries = fs.readdirSync(realRoot, { withFileTypes: true })
        for (const e of entries.slice(0, 40)) {
          if (e.name.startsWith('.')) continue
          if (!e.isDirectory() && !e.isSymbolicLink()) continue
          try {
            const realChild = resolveAllowedWorkspacePath(path.join(realRoot, e.name), scopedRoots)
            if (seen.has(realChild)) continue
            seen.add(realChild)
            childOut.push(buildItem(realChild, false))
          } catch {
            // Skip broken symlinks or symlinks escaping the viewer's root jail.
          }
        }
      } catch {
        // ignore unreadable directory
      }
    }

    childOut.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }))
    return [...pinnedOut, ...childOut.slice(0, 35)]
  }

  discoverWorkspaces(): Workspace[] {
    const pinnedOut: Workspace[] = []
    const discoveredOut: Workspace[] = []
    const seen = new Set<string>()
    const allowedRoots = [...new Set([...this.config.workspaceRoots, ...(this.config.projects ?? [])])]

    const buildWorkspaceItem = (real: string, pinned: boolean): Workspace => {
      const id = `ws_${crypto.createHash('sha1').update(real).digest('hex').slice(0, 10)}`
      const isGitRepo = isGitDirectory(real)
      return {
        id,
        name: path.basename(real) || real,
        path: real,
        ...(pinned ? { pinned: true } : {}),
        ...(isGitRepo ? { isGitRepo: true } : {}),
      }
    }

    const addDir = (p: string, pinned: boolean) => {
      try {
        const real = resolveAllowedWorkspacePath(p, allowedRoots)
        if (seen.has(real)) return
        const st = fs.statSync(real)
        if (!st.isDirectory()) return
        seen.add(real)
        const item = buildWorkspaceItem(real, pinned)
        if (pinned) pinnedOut.push(item)
        else discoveredOut.push(item)
      } catch {
        // ignore out-of-root or inaccessible directories
      }
    }

    // 1. Explicitly registered project directories always come first and are never truncated or expanded.
    for (const proj of this.config.projects ?? []) {
      addDir(proj, true)
    }

    const home = this.browseHomeDir ?? os.homedir()
    let realHome = home
    try {
      realHome = fs.realpathSync(home)
    } catch {
      // ignore
    }
    const isHomeRoot = (r: string): boolean => {
      if (r === home || r === realHome) return true
      try {
        return fs.realpathSync(r) === realHome
      } catch {
        return false
      }
    }

    // 2. Discover workspaces from configured workspaceRoots (backward-compatible).
    if (!isHomeRoot(process.cwd())) {
      addDir(process.cwd(), false)
    }

    const projectParentDirs = this.config.workspaceRoots.filter(r => !isHomeRoot(r))
    const expandedParentRoots = new Set<string>()

    for (const parent of projectParentDirs) {
      // If a legacy workspaceRoot is already a Git repository itself, emit it directly without
      // polluting the workspace list with its internal `src/` / `docs/` subdirectories.
      if (isGitDirectory(parent)) {
        addDir(parent, false)
        continue
      }
      let addedChildCount = 0
      try {
        const entries = fs.readdirSync(parent, { withFileTypes: true })
        for (const e of entries.slice(0, 40)) {
          if (e.name.startsWith('.')) continue
          if (e.isDirectory() || e.isSymbolicLink()) {
            const before = seen.size
            addDir(path.join(parent, e.name), false)
            if (seen.size > before) addedChildCount++
          }
        }
      } catch {
        // ignore
      }
      if (addedChildCount > 0) {
        expandedParentRoots.add(parent)
      }
    }

    for (const root of this.config.workspaceRoots) {
      if (isHomeRoot(root)) continue
      if (expandedParentRoots.has(root)) continue
      addDir(root, false)
    }
    return [...pinnedOut, ...discoveredOut.slice(0, 35)]
  }

  private resolveTokenIdentity(
    token: string,
  ): { valid: true; role: ViewerRole; subject: string; label?: string; kid: string } | { valid: false } {
    if (!token) return { valid: false }
    if (this.deviceAuth.verifySessionToken(token)) {
      return { valid: true, role: 'owner', subject: OWNER_SUBJECT, kid: tokenKid(token) }
    }
    if (token.startsWith('lework_dt.')) {
      const rec = this.deviceAuth.issued.resolveActive(token)
      if (rec) {
        const role: ViewerRole = rec.role ?? 'owner'
        const rawSub = rec.sub?.trim() ?? ''
        const subject =
          role === 'owner'
            ? OWNER_SUBJECT
            : rawSub && rawSub !== 'pair:qr' && rawSub !== OWNER_SUBJECT
              ? rawSub
              : `pair:${rec.kid}`
        return {
          valid: true,
          role,
          subject,
          ...(rec.name ? { label: rec.name } : {}),
          kid: rec.kid,
        }
      }
    }
    if (timingSafeEqualStr(token, this.config.token)) {
      return { valid: true, role: 'owner', subject: OWNER_SUBJECT, kid: tokenKid(this.config.token) }
    }
    return { valid: false }
  }

  private isValidToken(token: string): boolean {
    return this.resolveTokenIdentity(token).valid
  }

  private isAdminToken(token: string): boolean {
    return Boolean(token) && timingSafeEqualStr(token, this.config.token)
  }

  private issueDeviceToken(sub: string, name: string, role: ViewerRole = 'owner'): string {
    const token = `lework_dt.${crypto.randomBytes(32).toString('base64url')}`
    const expiresAt = Date.now() + 30 * 24 * 3600 * 1000
    this.deviceAuth.issued.record(token, sub, name, expiresAt, role)
    return token
  }

  async collectConnectableUrls(): Promise<string[]> {
    const port = this.boundPort || this.config.port
    const urls: string[] = []
    const pushUrl = (u: string) => {
      const normalized = u.replace(/^http:\/\//i, 'https://').replace(/\/+$/, '')
      if (normalized && !urls.includes(normalized)) urls.push(normalized)
    }
    if (this.config.host === '0.0.0.0' || this.config.host === '::') {
      for (const ip of collectLanIpv4Addresses()) {
        pushUrl(`https://${ip}:${port}`)
      }
      const cleanHost = (this.config.name || os.hostname())
        .replace(/\.local\.?$/i, '')
        .replace(/[^A-Za-z0-9_-]/g, '-')
        .replace(/-+/g, '-')
        .replace(/^-|-$/g, '')
      if (cleanHost) {
        pushUrl(`https://${cleanHost}.local:${port}`)
      }
    } else if (this.config.host) {
      pushUrl(`https://${this.config.host}:${port}`)
    }
    for (const tsIp of collectTailscaleIpv4Addresses()) {
      pushUrl(`https://${tsIp}:${port}`)
    }
    try {
      const ts = await this.tsnetManager.getStatus()
      for (const tsIp of ts.tailscaleIps) {
        if (!tsIp.includes(':')) {
          pushUrl(`https://${tsIp}:${port}`)
        }
      }
    } catch {
      // ignore
    }
    for (const r of this.config.relayUrls ?? []) {
      pushUrl(r)
    }
    return urls
  }

  /** Attestation key (SHA-256 of the bearer token) for a public key-id, if the token is valid. */
  private attestKeyForKid(kid: string): Buffer | null {
    if (kid === tokenKid(this.config.token)) return tokenAttestKey(this.config.token)
    return this.deviceAuth.issued.attestKeyForKid(kid)
  }

  private async handleHttp(req: http.IncomingMessage, res: http.ServerResponse): Promise<void> {
    const url = new URL(req.url ?? '/', 'https://localhost')
    const json = (status: number, body: unknown) => {
      res.writeHead(status, {
        'content-type': 'application/json; charset=utf-8',
        'cache-control': 'no-store',
        'x-content-type-options': 'nosniff',
      })
      res.end(JSON.stringify(body))
    }
    // No CORS: requests from web pages (which always carry Origin on POST) are refused.
    if (req.method !== 'GET' && req.headers.origin) {
      json(403, { error: 'Forbidden' })
      return
    }
    if (req.method === 'GET' && (url.pathname === '/healthz' || url.pathname === '/v1/auth/discover')) {
      if (url.pathname === '/healthz' && (!this.ready || this.stopping)) {
        json(503, { ok: false })
        return
      }
      // Unauthenticated: reveal only what the login screen needs. Relay URLs are returned
      // after authentication (hub.hello) so an impostor cannot be "learned" from here.
      const oauth = this.deviceAuth.describe()
      const tsPeer =
        url.pathname === '/v1/auth/discover' ? await this.tsnetManager.verifyInboundSocket(req.socket) : null
      const tsIsSameUser = Boolean(tsPeer && (tsPeer.access ? tsPeer.access === 'same_user' : tsPeer.sameUser))
      const tsAccess: 'owner' | 'allowlisted' | 'none' = tsIsSameUser
        ? 'owner'
        : tsPeer
          ? 'allowlisted'
          : 'none'
      const tsRole: ViewerRole | undefined = tsPeer
        ? tsIsSameUser
          ? 'owner'
          : (tsPeer.role ?? 'family_member')
        : undefined
      const hubInfo = this.getHubInfo()
      json(200, {
        ok: true,
        ...(url.pathname === '/healthz' ? { version: hubInfo.version } : {}),
        hub: hubInfo,
        oauthEnabled: oauth.enabled,
        oauthProvider: oauth.provider,
        oauthDisplayName: oauth.displayName,
        tailscaleSameUser: tsIsSameUser,
        tailscaleAccess: tsAccess,
        ...(tsRole ? { tailscaleRole: tsRole } : {}),
        tailscaleUser: tsPeer?.displayName,
        tsnetAvailable: this.tsnetManager.hasEmbeddedBinary(),
        wsPath: '/v1/ws',
        tls: true,
      })
      return
    }
    if (req.method === 'POST' && url.pathname === '/v1/auth/tailscale') {
      // Tailscale cryptographic WhoIs handshake: verifies via `tsnet` / `tailscaled` LocalClient
      // WhoIs that the TCP peer is an untagged node belonging either to the exact same Tailscale user
      // (`owner`) or an explicitly allowlisted non-owner Tailscale account (`family_member` / `member` / `viewer`).
      try {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as {
          nonce?: unknown
          deviceName?: unknown
        }
        const nonce = typeof parsed.nonce === 'string' ? parsed.nonce : ''
        if (!/^[0-9a-f]{32,128}$/.test(nonce)) {
          json(400, { error: 'Bad request' })
          return
        }
        const tsPeer = await this.tsnetManager.verifyInboundSocket(req.socket)
        const isSameUser = Boolean(tsPeer && (tsPeer.access ? tsPeer.access === 'same_user' : tsPeer.sameUser))
        const isAllowlisted = Boolean(tsPeer && !isSameUser && tsPeer.access === 'allowlisted' && tsPeer.role && tsPeer.role !== 'owner')
        if (!tsPeer || (!isSameUser && !isAllowlisted)) {
          await delay(AUTH_FAILURE_DELAY_MS)
          json(403, { error: 'Tailscale peer verification failed' })
          return
        }
        const issuedRole: ViewerRole = isSameUser ? 'owner' : tsPeer.role!
        const issuedSubject = isSameUser
          ? OWNER_SUBJECT
          : (tsPeer.subject ?? `tailscale:${normalizeTailscaleLoginName(tsPeer.loginName)}`)
        const peerLabel =
          typeof parsed.deviceName === 'string' && parsed.deviceName.trim()
            ? parsed.deviceName.trim().slice(0, 64)
            : tsPeer.nodeName
        const accessToken = this.issueDeviceToken(
          issuedSubject,
          `${tsPeer.displayName} (${peerLabel})`,
          issuedRole,
        )
        const endpoints = await this.collectConnectableUrls()
        console.log(
          `[lework-auth] ACCEPTED Tailscale ${isSameUser ? 'same-account' : 'allowlisted'} peer: user=${tsPeer.loginName} role=${issuedRole} subject=${issuedSubject} node=${peerLabel}`,
        )
        json(200, {
          ok: true,
          accessToken,
          role: issuedRole,
          user: {
            subject: issuedSubject,
            name: tsPeer.displayName,
            email: tsPeer.loginName,
          },
          fingerprint: this.tls.fingerprint,
          proof: attestProof(tokenAttestKey(accessToken), this.tls.fingerprint, nonce),
          hub: this.getHubInfo(),
          endpoints,
        })
      } catch {
        json(400, { error: 'Bad request' })
      }
      return
    }
    if (req.method === 'POST' && url.pathname === '/v1/auth/pair/create') {
      const auth = (req.headers.authorization ?? '').replace(/^Bearer\s+/i, '')
      if (!this.isAdminToken(auth)) {
        await delay(AUTH_FAILURE_DELAY_MS)
        json(401, { error: 'Unauthorized' })
        return
      }
      let requestedRole: ViewerRole = 'owner'
      let requestedLabel: string | undefined
      let requestedSubject: string | undefined
      try {
        const rawBody = (await readRequestBody(req)).trim()
        if (rawBody) {
          const parsedBody = JSON.parse(rawBody) as { role?: unknown; label?: unknown; subject?: unknown }
          if (parsedBody.role !== undefined) {
            const roleParsed = ViewerRole.safeParse(parsedBody.role)
            if (!roleParsed.success) {
              json(400, { error: 'Invalid role' })
              return
            }
            requestedRole = roleParsed.data
          }
          if (typeof parsedBody.label === 'string' && parsedBody.label.trim()) {
            requestedLabel = parsedBody.label.trim().slice(0, 64)
          }
          if (typeof parsedBody.subject === 'string' && parsedBody.subject.trim()) {
            requestedSubject = parsedBody.subject.trim().slice(0, 160)
          }
        }
      } catch {
        json(400, { error: 'Bad request' })
        return
      }
      const { pairCode, expiresInSec, role, label, subject } = this.pairManager.issueTicket({
        role: requestedRole,
        label: requestedLabel,
        subject: requestedSubject,
      })
      const endpoints = await this.collectConnectableUrls()
      json(200, {
        pairCode,
        expiresInSec,
        role,
        subject,
        ...(label ? { label } : {}),
        endpoints,
        fingerprint: this.tls.fingerprint,
        hub: this.getHubInfo(),
      })
      return
    }
    if (req.method === 'POST' && url.pathname === '/v1/auth/pair') {
      try {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as {
          pairCode?: unknown
          token?: unknown
          nonce?: unknown
          deviceName?: unknown
        }
        const nonce = typeof parsed.nonce === 'string' ? parsed.nonce : ''
        if (!/^[0-9a-f]{32,128}$/.test(nonce)) {
          json(400, { error: 'Bad request' })
          return
        }
        const consumedTicket =
          typeof parsed.pairCode === 'string' ? this.pairManager.consumeTicket(parsed.pairCode) : null
        const acceptedStatic =
          !consumedTicket && typeof parsed.token === 'string' && this.isAdminToken(parsed.token)
        if (!consumedTicket && !acceptedStatic) {
          await delay(AUTH_FAILURE_DELAY_MS)
          json(401, { error: 'Invalid or expired pairing code' })
          return
        }
        const devLabel =
          typeof parsed.deviceName === 'string' && parsed.deviceName.trim()
            ? parsed.deviceName.trim().slice(0, 64)
            : 'Mobile App'
        const issuedRole: ViewerRole = consumedTicket?.role ?? 'owner'
        const issuedSubject = consumedTicket?.subject ?? OWNER_SUBJECT
        const displayLabel = consumedTicket?.label
          ? `${consumedTicket.label} (${devLabel})`.slice(0, 64)
          : devLabel
        const accessToken = this.issueDeviceToken(issuedSubject, displayLabel, issuedRole)
        const endpoints = await this.collectConnectableUrls()
        console.log(
          `[lework-auth] ACCEPTED QR pairing: device=${displayLabel} role=${issuedRole} subject=${issuedSubject}`,
        )
        json(200, {
          ok: true,
          accessToken,
          role: issuedRole,
          user: { subject: issuedSubject, name: displayLabel, email: '' },
          fingerprint: this.tls.fingerprint,
          proof: attestProof(tokenAttestKey(accessToken), this.tls.fingerprint, nonce),
          hub: this.getHubInfo(),
          endpoints,
        })
      } catch {
        json(400, { error: 'Bad request' })
      }
      return
    }
    if (url.pathname.startsWith('/v1/tsnet/') || url.pathname.startsWith('/v1/notify/')) {
      const auth = (req.headers.authorization ?? '').replace(/^Bearer\s+/i, '')
      if (!this.isAdminToken(auth)) {
        await delay(AUTH_FAILURE_DELAY_MS)
        json(401, { error: 'Unauthorized' })
        return
      }
      if (req.method === 'GET' && url.pathname === '/v1/tsnet/status') {
        json(200, await this.tsnetManager.getStatus())
        return
      }
      if (req.method === 'GET' && url.pathname === '/v1/tsnet/allowlist') {
        json(200, { entries: this.tsnetManager.getAllowlist() })
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/tsnet/allowlist') {
        try {
          const parsed = JSON.parse((await readRequestBody(req)) || '{}') as { entries?: unknown }
          if (!Array.isArray(parsed.entries)) {
            json(400, { error: 'entries must be an array' })
            return
          }
          for (const rawItem of parsed.entries) {
            if (
              !rawItem ||
              typeof rawItem !== 'object' ||
              Array.isArray(rawItem) ||
              typeof (rawItem as { loginName?: unknown }).loginName !== 'string' ||
              !(rawItem as { loginName: string }).loginName.trim()
            ) {
              json(400, { error: 'Invalid allowlist entry' })
              return
            }
            const rawRole = (rawItem as { role?: unknown }).role
            if (rawRole !== 'family_member' && rawRole !== 'member' && rawRole !== 'viewer') {
              json(400, { error: 'Allowlist role must be family_member, member, or viewer (owner is forbidden)' })
              return
            }
          }
          const normalized: TailscaleAllowlistEntry[] = normalizeTailscaleAllowlist(parsed.entries) ?? []
          const applied = await this.tsnetManager.setAllowlist(normalized)
          this.config.tailscaleAllowlist = applied
          if (this.configFilePath !== null) {
            persistConfigPatch(
              { tailscaleAllowlist: applied.length > 0 ? applied : undefined },
              this.configFilePath,
            )
          }
          json(200, { ok: true, entries: applied })
        } catch {
          json(400, { error: 'Bad request' })
        }
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/tsnet/login') {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as {
          controlUrl?: unknown
          authKey?: unknown
        }
        const status = await this.tsnetManager.startLogin({
          controlUrl: typeof parsed.controlUrl === 'string' ? parsed.controlUrl : undefined,
          authKey: typeof parsed.authKey === 'string' ? parsed.authKey : undefined,
        })
        json(200, status)
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/tsnet/logout') {
        json(200, await this.tsnetManager.logout())
        return
      }
      if (req.method === 'GET' && url.pathname === '/v1/notify/config') {
        json(200, this.notificationService.getSnapshot())
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/notify/settings') {
        try {
          const parsed = Methods['notification.updateSettings'].params.parse(JSON.parse((await readRequestBody(req)) || '{}'))
          json(200, this.notificationService.updateSettings(parsed))
        } catch (err) {
          json(400, { error: err instanceof Error ? err.message : 'Bad request' })
        }
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/notify/channels') {
        try {
          const { channel: parsed } = Methods['notification.upsertChannel'].params.parse({
            channel: JSON.parse((await readRequestBody(req)) || '{}'),
          })
          json(200, this.notificationService.upsertChannel(parsed))
        } catch (err) {
          json(400, { error: err instanceof Error ? err.message : 'Bad request' })
        }
        return
      }
      if (req.method === 'DELETE' && url.pathname.startsWith('/v1/notify/channels/')) {
        try {
          const { channelId } = Methods['notification.removeChannel'].params.parse({
            channelId: decodeURIComponent(url.pathname.slice('/v1/notify/channels/'.length)).trim(),
          })
          json(200, this.notificationService.removeChannel(channelId))
        } catch (err) {
          json(400, { error: err instanceof Error ? err.message : 'Bad request' })
        }
        return
      }
      if (req.method === 'POST' && url.pathname === '/v1/notify/test') {
        try {
          const parsed = Methods['notification.test'].params.parse(JSON.parse((await readRequestBody(req)) || '{}'))
          json(200, await this.notificationService.sendTest(parsed))
        } catch (err) {
          json(400, { error: err instanceof Error ? err.message : 'Bad request' })
        }
        return
      }
    }
    if (req.method === 'POST' && url.pathname === '/v1/auth/attest') {
      // Token-bound TLS attestation: proves to a client holding the token that this TLS endpoint
      // (certificate fingerprint) belongs to the Hub that issued / knows the token.
      try {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as { nonce?: unknown; kid?: unknown }
        const nonce = typeof parsed.nonce === 'string' ? parsed.nonce : ''
        const kid = typeof parsed.kid === 'string' ? parsed.kid : ''
        if (!/^[0-9a-f]{32,128}$/.test(nonce) || !/^[0-9a-f]{16}$/.test(kid)) {
          json(400, { error: 'Bad request' })
          return
        }
        const key = this.attestKeyForKid(kid)
        if (!key) {
          await delay(AUTH_FAILURE_DELAY_MS)
          json(404, { error: 'Unknown key' })
          return
        }
        json(200, {
          fingerprint: this.tls.fingerprint,
          proof: attestProof(key, this.tls.fingerprint, nonce),
        })
      } catch {
        json(400, { error: 'Bad request' })
      }
      return
    }
    if (req.method === 'POST' && (url.pathname === '/v1/auth/oauth/start' || url.pathname === '/v1/auth/feishu/start')) {
      try {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as { codeChallenge?: unknown }
        const challenge = await this.deviceAuth.startDeviceFlow(
          typeof parsed.codeChallenge === 'string' ? parsed.codeChallenge : '',
        )
        json(200, challenge)
      } catch (err) {
        const msg = err instanceof Error ? err.message : ''
        const safe = /Too many|Invalid code challenge|not configured/.test(msg) ? msg : 'Login unavailable'
        json(/Too many/.test(msg) ? 429 : 400, { error: safe })
      }
      return
    }
    if (req.method === 'POST' && (url.pathname === '/v1/auth/oauth/poll' || url.pathname === '/v1/auth/feishu/poll')) {
      try {
        const parsed = JSON.parse((await readRequestBody(req)) || '{}') as { sid?: unknown; codeVerifier?: unknown }
        if (typeof parsed.sid !== 'string' || typeof parsed.codeVerifier !== 'string') {
          json(400, { status: 'expired', detail: 'Missing sid' })
          return
        }
        const pollRes = await this.deviceAuth.pollDeviceFlow(parsed.sid, parsed.codeVerifier)
        json(200, pollRes)
      } catch {
        json(500, { status: 'expired', detail: 'Login failed' })
      }
      return
    }
    if (req.method === 'GET' && url.pathname === '/v1/status') {
      const auth = (req.headers.authorization ?? '').replace(/^Bearer\s+/i, '')
      const identity = this.resolveTokenIdentity(auth)
      if (!identity.valid) {
        res.writeHead(401, { 'content-type': 'application/json; charset=utf-8' })
        res.end(JSON.stringify({ error: 'Unauthorized' }))
        return
      }
      const status = await this.buildStatus({
        role: identity.role,
        subject: identity.subject,
        label: identity.label,
      })
      res.writeHead(200, { 'content-type': 'application/json; charset=utf-8' })
      res.end(JSON.stringify(status, clientEnumFilter()))
      return
    }
    res.writeHead(404, { 'content-type': 'application/json; charset=utf-8' })
    res.end(JSON.stringify({ error: 'Not Found' }))
  }

  private handleSlaveConnection(ws: WebSocket): void {
    let registeredId: string | null = null
    const deadline = setTimeout(() => {
      if (!registeredId) ws.close(1008, 'Registration timeout')
    }, HELLO_DEADLINE_MS)
    ws.on('message', raw => {
      if (registeredId) {
        // One registration per socket; subsequent frames are only heartbeats.
        const prev = this.remoteSlaves.get(registeredId)
        if (prev) this.remoteSlaves.set(registeredId, { ...prev, online: true, lastSeenAt: Date.now() })
        return
      }
      let parsed: z.infer<typeof SlaveRegistration>
      try {
        const res = SlaveRegistration.safeParse(JSON.parse(String(raw)))
        if (!res.success) {
          ws.close(1008, 'Invalid registration')
          return
        }
        parsed = res.data
      } catch {
        ws.close(1008, 'Invalid registration')
        return
      }
      // Slaves use a dedicated join credential — never the admin/app token.
      const joinToken = this.config.slaveJoinToken
      if (!joinToken || !timingSafeEqualStr(parsed.token, joinToken)) {
        setTimeout(() => ws.close(1008, 'Unauthorized slave token'), AUTH_FAILURE_DELAY_MS)
        return
      }
      const id = parsed.slave.id
      if (id === this.config.hubId) {
        ws.close(1008, 'Slave id collides with master')
        return
      }
      if (!this.remoteSlaves.has(id) && this.remoteSlaves.size >= MAX_REMOTE_SLAVES) {
        ws.close(1008, 'Too many slaves')
        return
      }
      clearTimeout(deadline)
      registeredId = id
      this.remoteSlaves.set(id, {
        ...parsed.slave,
        online: true,
        lastSeenAt: Date.now(),
      })
      ws.send(JSON.stringify({ ok: true, masterId: this.config.hubId }))
    })
    ws.on('close', () => {
      clearTimeout(deadline)
      if (registeredId) {
        const prev = this.remoteSlaves.get(registeredId)
        if (prev) {
          this.remoteSlaves.set(registeredId, { ...prev, online: false, lastSeenAt: Date.now() })
        }
      }
    })
  }

  private logWs(message: string, warn = false): void {
    const line = `${new Date().toISOString()} [lework-ws] ${message}`
    if (warn) {
      console.warn(line)
    } else {
      console.log(line)
    }
  }

  private handleConnection(ws: WebSocket, remoteAddr = 'unknown'): void {
    const now = Date.now()
    const conn: ClientConn = {
      id: this.nextClientConnId++,
      ws,
      remoteAddr,
      channel: inferClientChannel(remoteAddr),
      connectedAtMs: now,
      lastActiveAtMs: now,
      clientLabel: null,
      clientName: null,
      clientPlatform: null,
      clientVersion: null,
      protocolVersion: null,
      authenticated: false,
      viewerRole: 'owner',
      viewerSubject: OWNER_SUBJECT,
      viewerLabel: null,
      tokenKid: null,
      isAlive: true,
      subscribedSessions: new Set(),
      subscribedTerminals: new Set(),
      helloTimer: null,
    }
    conn.helloTimer = setTimeout(() => {
      if (!conn.authenticated) {
        this.logWs(`#${conn.id} hello timeout remote=${conn.remoteAddr}; closing 1008`, true)
        ws.close(1008, 'Authentication timeout')
      }
    }, HELLO_DEADLINE_MS)
    this.clients.add(conn)
    this.logWs(`#${conn.id} open remote=${conn.remoteAddr} active=${this.clients.size}`)

    ws.on('pong', () => {
      conn.isAlive = true
      conn.lastActiveAtMs = Date.now()
    })
    ws.on('message', raw => {
      conn.isAlive = true
      conn.lastActiveAtMs = Date.now()
      void this.handleWsMessage(conn, String(raw))
    })

    ws.on('close', (code, reasonBuf) => {
      if (conn.helloTimer) clearTimeout(conn.helloTimer)
      for (const sid of conn.subscribedSessions) {
        this.sessionManager.releaseHostWatch(sid)
      }
      conn.subscribedSessions.clear()
      conn.subscribedTerminals.clear()
      this.clients.delete(conn)
      this.attention.disconnected(conn.id)
      const reason = Buffer.isBuffer(reasonBuf) ? reasonBuf.toString('utf8') : String(reasonBuf ?? '')
      const durMs = Math.max(0, Date.now() - conn.connectedAtMs)
      this.logWs(
        `#${conn.id} close code=${code} reason=${reason || 'none'} auth=${conn.authenticated} client=${conn.clientLabel ?? 'unauth'} durMs=${durMs} active=${this.clients.size}`,
      )
      if (!this.stopping && conn.authenticated && conn.viewerRole === 'owner') this.hostWatchdog.sync()
      if (this.countNotificationClients() === 0) {
        const keepWatches =
          this.hostWatchdog.activeCount > 0 ||
          this.notificationService.shouldWatchHostSessions(this.attention.hasBackgroundTarget() ? 1 : 0)
        this.sessionManager.stopGlobalHostMonitor({ preserveWatches: keepWatches })
      }
    })
  }

  private async handleWsMessage(conn: ClientConn, raw: string): Promise<void> {
    let json: unknown
    try {
      json = JSON.parse(raw)
    } catch {
      this.sendRpcError(conn.ws, null, ErrorCode.ParseError, 'Invalid JSON')
      return
    }

    const parsedReq = RpcRequest.safeParse(json)
    if (!parsedReq.success) {
      const id =
        json && typeof json === 'object' && ('id' in json)
          ? ((json as { id?: string | number }).id ?? null)
          : null
      this.sendRpcError(conn.ws, id, ErrorCode.InvalidRequest, 'Invalid JSON-RPC 2.0 request')
      return
    }

    const { id, method, params } = parsedReq.data
    if (!Object.hasOwn(Methods, method)) {
      this.sendRpcError(conn.ws, id, ErrorCode.MethodNotFound, `Method not allowed: ${method}`)
      return
    }

    const methodName = method as MethodName
    if (!conn.authenticated && methodName !== 'hub.hello') {
      this.sendRpcError(conn.ws, id, ErrorCode.Unauthorized, 'Authenticate with hub.hello first.')
      return
    }

    const methodSpec = Methods[methodName]
    const parsedParams = methodSpec.params.safeParse(params ?? {})
    if (!parsedParams.success) {
      this.sendRpcError(conn.ws, id, ErrorCode.InvalidParams, parsedParams.error.message)
      return
    }

    try {
      const dispatch = () => this.dispatchMethod(conn, methodName, parsedParams.data)
      const needsAdmission = !UPDATE_FENCE_BYPASS_METHODS.has(methodName)
      if (needsAdmission && this.stopping) {
        throw new HubRpcError(ErrorCode.Conflict, '主机正在升级重启，请稍候片刻…')
      }
      const result = await (needsAdmission ? this.sessionManager.updateGate.run(dispatch) : dispatch())
      this.sendJson(conn.ws, { jsonrpc: '2.0', id, result }, conn.enumFilter)
    } catch (err) {
      if (err instanceof HubRpcError) {
        this.logWs(
          `#${conn.id} rpc error method=${methodName} code=${err.code} msg=${err.message.slice(0, 160)}`,
          true,
        )
        this.sendRpcError(conn.ws, id, err.code, err.message)
        if (methodName === 'hub.hello' && !conn.authenticated) {
          // Failed authentication: slow down guessing and drop the socket.
          setTimeout(() => conn.ws.close(1008, 'Unauthorized'), AUTH_FAILURE_DELAY_MS)
        }
      } else {
        const msg = err instanceof Error ? err.message : 'Internal error'
        this.logWs(`#${conn.id} rpc internal error method=${methodName} msg=${msg.slice(0, 160)}`, true)
        this.sendRpcError(conn.ws, id, ErrorCode.Internal, msg)
      }
    }
  }

  private async dispatchMethod(conn: ClientConn, method: MethodName, params: unknown): Promise<unknown> {
    await this.ensurePluginsLoaded()
    if (method.startsWith('notification.') && conn.viewerRole !== 'owner') {
      throw new HubRpcError(ErrorCode.Unauthorized, '仅主机所有者可管理通知')
    }
    if (method.startsWith('topic.') && conn.viewerRole !== 'owner') {
      throw new HubRpcError(ErrorCode.Unauthorized, '仅主机所有者可管理专题')
    }
    if (method !== 'hub.hello') {
      await this.pluginRegistry.enforceAccessPolicy({
        viewerRole: conn.viewerRole,
        viewerSubject: conn.viewerSubject,
        viewerLabel: conn.viewerLabel ?? undefined,
        tokenKid: conn.tokenKid ?? undefined,
        method,
        // Access policies can gate the operation without receiving the APNs device token.
        params: method === 'client.registerAttention' || method === 'client.unregisterAttention' ? {} : params,
      })
    }
    switch (method) {
      case 'hub.hello': {
        const p = params as MethodParams<'hub.hello'>
        if (p.protocolVersion !== PROTOCOL_VERSION) {
          throw new HubRpcError(
            ErrorCode.VersionMismatch,
            `Unsupported protocolVersion ${p.protocolVersion}; expected ${PROTOCOL_VERSION}`,
          )
        }
        const identity = this.resolveTokenIdentity(p.token)
        if (!identity.valid) {
          throw new HubRpcError(ErrorCode.Unauthorized, 'Invalid or expired access token')
        }
        if (conn.tokenKid) this.attention.unregister(conn.id, conn.tokenKid)
        conn.authenticated = true
        conn.viewerRole = identity.role
        conn.viewerSubject = identity.subject
        conn.viewerLabel = identity.label ?? null
        conn.tokenKid = identity.kid
        const cName = p.client?.name?.trim() || 'client'
        const cPlatform = p.client?.platform?.trim() || 'unknown'
        const cVer = p.client?.version?.trim() || '?'
        conn.clientName = cName
        conn.clientPlatform = cPlatform
        conn.clientVersion = cVer
        conn.enumFilter = clientEnumFilter(p.client)
        conn.supportsEmbeddedPortals = p.client?.supportsEmbeddedPortals === true
        conn.supportsCodexFullAccess = p.client?.supportsCodexFullAccess === true
        conn.protocolVersion = p.protocolVersion
        conn.lastActiveAtMs = Date.now()
        conn.clientLabel = `${cName}/${cPlatform}@${cVer}`.slice(0, 80)
        if (conn.helloTimer) {
          clearTimeout(conn.helloTimer)
          conn.helloTimer = null
        }
        this.logWs(
          `#${conn.id} hello ok client=${conn.clientLabel} role=${conn.viewerRole} protocol=${p.protocolVersion}`,
        )
        if (conn.viewerRole === 'owner') {
          this.sessionManager.startGlobalHostMonitor()
          this.hostWatchdog.sync()
        }
        const brand = this.pluginRegistry.getBrand()
        const isOwnerConn = conn.viewerRole === 'owner'
        const nonOwnerScopedRoots = isOwnerConn
          ? []
          : await this.resolveViewerScopedRoots(this.viewerOf(conn))
        const hasNonOwnerScopedRoots = nonOwnerScopedRoots.length > 0
        return {
          protocolVersion: PROTOCOL_VERSION,
          hub: this.getHubInfo(),
          relayUrls: (this.config.relayUrls ?? []).map(u => u.replace(/^http:\/\//, 'https://')),
          endpoints: await this.collectConnectableUrls(),
          ...(brand ? { brand } : {}),
          viewerRole: conn.viewerRole,
          viewerSubject: conn.viewerSubject,
          capabilities: [
            ...(isOwnerConn
              ? [
                  'engine.claude.v1',
                  'engine.pi.v1',
                  'engine.codex.v1',
                  'engine.agy.v1',
                  'engine.dsh.v1',
                  'engine.mock.v1',
                ]
              : []),
            'stream.seq-resume.v1',
            'approval.interactive.v1',
            ...(isOwnerConn || hasNonOwnerScopedRoots
              ? [
                  'workspace.fs-readonly.v1',
                  'workspace.fs-mkdir.v1',
                  'workspace.git-readonly.v1',
                  'session.moveWorkspace.v1',
                  'client.attention.v1',
                  ...(this.apns ? [`client.apns.${this.apns.environment}`] : []),
                ]
              : []),
            ...(isOwnerConn
              ? [
                  'workspace.checkpoint.v1',
                  'workspace.worktree.v1',
                  'workspace.manage.v1',
                  'usage.stats.v1',
                  HUB_SELF_UPDATE_CAPABILITY,
                  TERMINAL_CAPABILITY,
                ]
              : []),
            // Keep baseline observed capability markers so older mobile clients do not render a spurious
            // "upgrade hubd" compatibility warning banner when connected with a scoped non-owner token.
            'workspace.git-workflow.v1',
            'session.organize.v1',
            'session.auto-title.v1',
            'feature.artifacts.v1',
            'feature.search.v1',
            'feature.conversation-share.v1',
            SESSION_MEMORY_FORK_CAPABILITY,
            'feature.automations.v1',
            'hub.observability.v1',
            HUB_PLUGINS_CAPABILITY,
            ...(isOwnerConn
              ? [
                  BROWSER_CAPABILITY,
                  'notifications.v2',
                  WORK_TOPICS_CAPABILITY,
                  TOPIC_CHANGES_CAPABILITY,
                ]
              : []),
          ],
        }
      }
      case 'client.registerAttention':
      case 'client.unregisterAttention': {
        if (!conn.tokenKid) throw new HubRpcError(ErrorCode.Unauthorized, '只有已授权的成员可以接收消息提醒')
        if (conn.viewerRole !== 'owner') {
          const scopedRoots = await this.resolveViewerScopedRoots(this.viewerOf(conn))
          if (scopedRoots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '只有主机所有者或受控工作区成员可以接收消息提醒')
          }
        }
        if (method === 'client.unregisterAttention') {
          this.attention.unregister(conn.id, conn.tokenKid, (params as MethodParams<typeof method>).token)
          return { ok: true }
        }
        // An asynchronous access check may have outlived this socket's close handler.
        if (conn.ws.readyState !== WebSocket.OPEN || !this.clients.has(conn)) return { ok: false }
        const ok = this.attention.register(
          {
            id: conn.id,
            reachable: () => conn.ws.readyState === WebSocket.OPEN &&
              Date.now() - conn.lastActiveAtMs < 40_000 &&
              conn.ws.bufferedAmount < MOBILE_HEARTBEAT_MAX_BACKLOG,
            send: alert => new Promise(resolve => {
              conn.ws.send(JSON.stringify({ jsonrpc: '2.0', method: 'notification.push', params: { alert } }), err => resolve(!err))
            }),
          },
          conn.tokenKid,
          params as MethodParams<typeof method>,
          conn.viewerSubject,
        )
        return { ok }
      }
      case 'hub.status':
        return await this.buildStatus(this.viewerOf(conn), conn.supportsEmbeddedPortals)
      case 'portal.list': {
        const p = (params ?? {}) as { refreshHealth?: boolean }
        const portals = await this.pluginRegistry.listPortals({
          viewerRole: conn.viewerRole,
          viewerSubject: conn.viewerSubject,
          viewerLabel: conn.viewerLabel ?? undefined,
          refreshHealth: p.refreshHealth === true,
          supportsEmbeddedPortals: conn.supportsEmbeddedPortals,
        })
        return { portals }
      }
      case 'plugin.invokeAction': {
        const p = params as { actionId: string; values: Record<string, string> }
        return await this.pluginRegistry.invokeQuickAction(p.actionId, {
          viewerRole: conn.viewerRole,
          viewerSubject: conn.viewerSubject,
          viewerLabel: conn.viewerLabel ?? undefined,
          values: p.values ?? {},
        })
      }
      case 'hub.update.status':
        return this.updateManager.getStatus()
      case 'hub.update.check': {
        const p = (params ?? {}) as { force?: boolean }
        return await this.updateManager.checkForUpdates({ force: p.force })
      }
      case 'hub.update.apply': {
        const p = (params ?? {}) as { mode?: HubUpdateApplyMode; forceWhenBusy?: boolean }
        return await this.updateManager.applyUpdate({
          mode: p.mode,
          forceWhenBusy: p.forceWhenBusy,
        })
      }
      case 'hub.update.cancel':
        return this.updateManager.cancelUpdate()
      case 'hub.update.configure': {
        const p = params as { autoUpdateOnIdle: boolean }
        return this.updateManager.configure({ autoUpdateOnIdle: p.autoUpdateOnIdle })
      }
      case 'slave.list': {
        const status = await this.buildStatus()
        return { slaves: status.slaves }
      }
      case 'profile.list': {
        return { profiles: this.registry.listProfiles() }
      }
      case 'profile.upsert': {
        const p = params as { profile: ProfileInfo }
        const profiles = this.registry.upsertProfile(p.profile, {
          supportsAutoReviewEngine: engineId => this.sessionManager.getEngineFamily(engineId) === 'codex',
        })
        return { profiles }
      }
      case 'provider.list': {
        await this.registry.refreshProviders()
        const engines = await this.sessionManager.listEngines()
        const providers = this.registry.listProviders(engines)
        return { providers, engines }
      }
      case 'provider.upsert': {
        const p = params as { provider: ProviderConfigInput }
        try {
          const provider = await this.registry.upsertProvider(p.provider)
          const engines = await this.sessionManager.listEngines()
          const providers = this.registry.listProviders(engines)
          return { provider, providers, engines }
        } catch (err) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            err instanceof Error ? err.message : String(err),
          )
        }
      }
      case 'provider.remove': {
        const p = params as { providerId: string }
        try {
          this.registry.removeProvider(p.providerId)
          const engines = await this.sessionManager.listEngines()
          const providers = this.registry.listProviders(engines)
          return { providers, engines }
        } catch (err) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            err instanceof Error ? err.message : String(err),
          )
        }
      }
      case 'provider.probe': {
        const p = (params ?? {}) as { providerId?: string; provider?: ProviderConfigInput }
        try {
          if (p.provider) {
            const probed = await this.registry.probeProviderDraft(p.provider)
            const engines = await this.sessionManager.listEngines()
            const providers = this.registry.listProviders(engines)
            return { provider: probed, providers, engines }
          }
          await this.registry.refreshProviders(p.providerId)
          const engines = await this.sessionManager.listEngines()
          const providers = this.registry.listProviders(engines)
          const probed = p.providerId
            ? providers.find(item => item.id === p.providerId)
            : undefined
          return { ...(probed ? { provider: probed } : {}), providers, engines }
        } catch (err) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            err instanceof Error ? err.message : String(err),
          )
        }
      }
      case 'engine.list': {
        await this.registry.refreshProviders()
        const status = await this.buildStatus(this.viewerOf(conn), conn.supportsEmbeddedPortals)
        return { engines: status.engines }
      }
      case 'workspace.list': {
        if (conn.viewerRole === 'owner') {
          return { workspaces: this.discoverWorkspaces() }
        }
        const scopedRoots = await this.resolveViewerScopedRoots(this.viewerOf(conn))
        return { workspaces: this.discoverScopedWorkspaces(scopedRoots) }
      }
      case 'workspace.add': {
        const p = params as { path: string }
        const { realPath, isGitRepo } = resolveAddableProjectDirectory(p.path, this.browseHomeDir)
        const existing = this.config.projects ?? []
        if (!existing.includes(realPath)) {
          this.config.projects = [...existing, realPath]
          this.persistProjectsConfig()
        }
        const workspaces = this.discoverWorkspaces()
        const workspace = workspaces.find(w => w.path === realPath) ?? {
          id: `ws_${crypto.createHash('sha1').update(realPath).digest('hex').slice(0, 10)}`,
          name: path.basename(realPath) || realPath,
          path: realPath,
          pinned: true,
          ...(isGitRepo ? { isGitRepo: true } : {}),
        }
        this.broadcastWorkspacesUpdated(workspaces)
        return { workspace, workspaces }
      }
      case 'workspace.remove': {
        const p = params as { path: string }
        const raw = typeof p.path === 'string' ? p.path.trim() : ''
        if (!raw) {
          throw new HubRpcError(ErrorCode.InvalidParams, '请提供要移除的目录路径。')
        }
        let realTarget = raw
        try {
          realTarget = fs.realpathSync(raw)
        } catch {
          // directory may already be deleted on disk; still allow removing exact stored path
        }
        const prev = this.config.projects ?? []
        const next = prev.filter(item => {
          if (item === raw || item === realTarget) return false
          try {
            return fs.realpathSync(item) !== realTarget
          } catch {
            return true
          }
        })
        if (next.length !== prev.length) {
          this.config.projects = next
          this.persistProjectsConfig()
        }
        const workspaces = this.discoverWorkspaces()
        this.broadcastWorkspacesUpdated(workspaces)
        return { workspaces }
      }
      case 'host.browseDirs': {
        const p = (params ?? {}) as { path?: string }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权浏览目录')
          }
          const translated = translateVirtualWorkspacePath(p.path, scoped.virtualMounts)
          return browseHostDirectories(translated, { jailRoots: scoped.roots })
        }
        return browseHostDirectories(p.path, {
          workspaceRoots: this.config.workspaceRoots,
          homeDir: this.browseHomeDir,
        })
      }
      case 'workspace.files': {
        const p = params as { path: string; query?: string; limit?: number }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权检索文件')
          }
          const targetPath = translateVirtualWorkspacePath(p.path, scoped.virtualMounts) ?? p.path
          return searchWorkspaceFiles(targetPath, scoped.roots, {
            query: p.query,
            limit: p.limit,
            jailRoots: scoped.roots,
          })
        }
        return searchWorkspaceFiles(p.path, this.effectiveWorkspaceRoots(), {
          query: p.query,
          limit: p.limit,
        })
      }
      case 'fs.list': {
        const p = params as { path: string }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权浏览目录')
          }
          const targetPath = translateVirtualWorkspacePath(p.path, scoped.virtualMounts) ?? p.path
          return listWorkspaceDirectory(targetPath, scoped.roots)
        }
        return listWorkspaceDirectory(p.path, this.effectiveWorkspaceRoots())
      }
      case 'fs.read': {
        const p = params as { path: string; imagePreview?: boolean; imageThumbnail?: boolean }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权读取文件')
          }
          const targetPath = translateVirtualWorkspacePath(p.path, scoped.virtualMounts) ?? p.path
          return readWorkspaceFile(targetPath, scoped.roots, {
            imagePreview: p.imagePreview,
            imageThumbnail: p.imageThumbnail,
            allowedThumbnailRoots: scoped.roots,
            enforceRootJail: true,
          })
        }
        const workspaceRoots = p.imageThumbnail
          ? this.effectiveThumbnailWorkspaceRoots(this.viewerOf(conn))
          : this.effectiveWorkspaceRoots()
        return readWorkspaceFile(p.path, getReadableFileRoots(workspaceRoots), {
          imagePreview: p.imagePreview,
          imageThumbnail: p.imageThumbnail,
        })
      }
      case 'fs.mkdir': {
        const p = params as { parentPath: string; name: string }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权新建目录')
          }
          const parentPath = translateVirtualWorkspacePath(p.parentPath, scoped.virtualMounts) ?? p.parentPath
          const created = createWorkspaceSubdirectory(parentPath, p.name, scoped.roots)
          const workspaces = this.discoverScopedWorkspaces(scoped.roots)
          this.broadcastScopedWorkspacesUpdated(conn.viewerSubject, workspaces)
          return { ...created, workspaces }
        }
        const created = createWorkspaceSubdirectory(p.parentPath, p.name, this.effectiveWorkspaceRoots())
        const workspaces = this.discoverWorkspaces()
        this.broadcastWorkspacesUpdated(workspaces)
        return { ...created, workspaces }
      }
      case 'session.list': {
        const p = (params ?? {}) as { engineId?: string }
        return { sessions: this.sessionManager.listSessions(p.engineId, this.viewerOf(conn)) }
      }
      case 'share.preview':
        return this.shares.preview(params as MethodParams<typeof method>, this.viewerOf(conn))
      case 'share.create':
        return this.shares.create(params as MethodParams<typeof method>, this.viewerOf(conn))
      case 'share.read':
        return this.shares.read(params as MethodParams<typeof method>, this.viewerOf(conn))
      case 'share.revoke':
        return this.shares.revoke(params as MethodParams<typeof method>, this.viewerOf(conn))
      case 'session.search': {
        const p = params as {
          query: string
          sessionId?: string
          engineId?: string
          role?: 'all' | 'user' | 'assistant'
          cwd?: string
          includeArchived?: boolean
          limit?: number
          matchesPerSession?: number
        }
        return this.sessionManager.searchSessions(p, this.viewerOf(conn))
      }
      case 'session.create': {
        const p = params as {
          engineId: string
          cwd: string
          workspaces?: string[]
          useWorktree?: boolean
          worktreeBranch?: string
          title?: string
          providerId?: string
          modelId?: string
          reasoningEffort?: ReasoningEffort
          mode?: SessionMode
          topicId?: string
          topicRole?: TopicRole
          topicIntent?: TopicIntent
          skipTopicContext?: boolean
        }
        let scopedRootsForCreate: string[] | undefined
        let createCwd = p.cwd
        let createWorkspaces = p.workspaces
        let initialTopic: { prefix: string; snapshot: ReturnType<typeof composeTopicContext>['snapshot'] } | undefined
        let resolvedTopicRole: TopicRole | undefined = p.topicRole
        if (p.topicId) {
          if (conn.viewerRole !== 'owner') {
            throw new HubRpcError(ErrorCode.Unauthorized, '仅主机所有者可在专题中创建会话')
          }
          const briefSync = this.topicStore.reconcileBrief(p.topicId, this.effectiveWorkspaceRoots())
          if (briefSync.changed) {
            this.broadcastTopicsUpdated()
          }
          const topic = this.topicStore.requireRecord(p.topicId)
          if (!p.skipTopicContext) {
            const preview = composeTopicContext(topic, {
              intent: p.topicIntent ?? 'general',
              includeBrief: true,
              allowedRoots: this.effectiveWorkspaceRoots(),
            })
            initialTopic = { prefix: preview.promptPrefix, snapshot: preview.snapshot }
          }
          if (!resolvedTopicRole) {
            const existingSessions = this.sessionManager.listSessions(undefined, this.viewerOf(conn))
            const hasMain = existingSessions.some(s => s.topicId === topic.id && s.topicRole === 'main')
            resolvedTopicRole =
              inferTopicRoleFromIntent(p.topicIntent, hasMain) ?? inferTopicRoleFromText(p.title)
          }
        }
        if (conn.viewerRole !== 'owner') {
          const isPluginEngine = this.pluginRegistry
            .getRegisteredEngines()
            .some(e => e.id === p.engineId)
          const canUseEngine =
            isPluginEngine &&
            (await this.pluginRegistry.canAccessEngine({
              viewerRole: conn.viewerRole,
              viewerSubject: conn.viewerSubject,
              viewerLabel: conn.viewerLabel ?? undefined,
              tokenKid: conn.tokenKid ?? undefined,
              engineId: p.engineId,
            }))
          if (!canUseEngine) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前角色仅可使用受控隔离助理引擎')
          }
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          scopedRootsForCreate = scoped.roots
          createCwd = translateVirtualWorkspacePath(p.cwd, scoped.virtualMounts) ?? p.cwd
          createWorkspaces = p.workspaces?.map(
            w => translateVirtualWorkspacePath(w, scoped.virtualMounts) ?? w,
          )
        }
        const session = await this.sessionManager.createSession({
          ...p,
          ...(resolvedTopicRole ? { topicRole: resolvedTopicRole } : {}),
          cwd: createCwd,
          ...(createWorkspaces ? { workspaces: createWorkspaces } : {}),
          initialTopic,
          viewerRole: conn.viewerRole,
          viewerSubject: conn.viewerSubject,
          tokenKid: conn.tokenKid ?? undefined,
          ...(scopedRootsForCreate !== undefined ? { allowedWorkspaceRoots: scopedRootsForCreate } : {}),
        })
        if (p.topicId) {
          this.touchTopicAfterBinding(p.topicId)
          this.broadcastTopicsUpdated()
        }
        conn.subscribedSessions.add(session.id)
        return { session }
      }
      case 'session.handoffPrompt':
      case 'session.prompt': {
        const p = params as {
          answerTo?: string
          topicSync?: MethodParams<'session.prompt'>['topicSync']
          engineId?: string
          sessionId: string
          text: string
          images?: PromptImageAttachment[]
          files?: PromptFileAttachment[]
          providerId?: string
          modelId?: string
          reasoningEffort?: ReasoningEffort
          mode?: SessionMode
          grants?: string[]
          grantSelections?: Record<string, string[]>
        }
        const viewer = this.viewerOf(conn)
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, viewer)
        if (conn.viewerRole !== 'owner' && p.engineId) {
          const isPluginEngine = this.pluginRegistry
            .getRegisteredEngines()
            .some(e => e.id === p.engineId)
          const canUseEngine =
            isPluginEngine &&
            (await this.pluginRegistry.canAccessEngine({
              viewerRole: conn.viewerRole,
              viewerSubject: conn.viewerSubject,
              viewerLabel: conn.viewerLabel ?? undefined,
              tokenKid: conn.tokenKid ?? undefined,
              engineId: p.engineId,
            }))
          if (!canUseEngine) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前角色无权切换到该引擎')
          }
        }
        if (!conn.subscribedSessions.has(p.sessionId)) {
          conn.subscribedSessions.add(p.sessionId)
          this.sessionManager.retainHostWatch(p.sessionId)
        }
        const scopedRootsForPrompt =
          conn.viewerRole !== 'owner'
            ? await this.resolveViewerScopedRoots(viewer)
            : undefined
        // A client that saw the legacy projection must never implicitly inherit full access.
        const legacyFullAccess = !conn.supportsCodexFullAccess && !p.mode &&
          this.sessionManager.getSessionMeta(p.sessionId)?.mode === 'fullAccess'
        const selection = p.topicSync
        if (selection && (conn.viewerRole !== 'owner' || p.answerTo)) {
          throw new HubRpcError(ErrorCode.InvalidParams, '仅主机所有者发送普通消息时可同步专题。')
        }
        const queued = !p.answerTo && conn.viewerRole === 'owner' ? conn.topicSelections?.get(p.sessionId) : undefined
        const requested = selection ?? queued?.preview
        const selected = requested
          ? this.previewTopicChanges(p.sessionId, requested.topicId, requested.intent, selection ? undefined : queued?.focus)
          : undefined
        if (requested && (!selected?.preview.hasChanges || selected.preview.revision !== requested.revision)) {
          if (queued) conn.topicSelections?.delete(p.sessionId)
          throw new HubRpcError(ErrorCode.Conflict, '专题内容已变化，请重新预览后同步。')
        }
        this.controlMcpManager.onHumanPrompt(p.sessionId)
        const sent = await this.sessionManager.prompt(p.sessionId, p.text, {
          topicSync: selected ? { prefix: selected.preview.promptPrefix, snapshot: selected.snapshot } : undefined,
          answerTo: p.answerTo,
          engineId: p.engineId,
          images: p.images,
          files: p.files,
          providerId: p.providerId,
          modelId: p.modelId,
          reasoningEffort: p.reasoningEffort,
          mode: legacyFullAccess ? 'auto' : p.mode,
          ...(scopedRootsForPrompt !== undefined ? { allowedWorkspaceRoots: scopedRootsForPrompt } : {}),
          turnContext: {
            viewerRole: conn.viewerRole,
            viewerSubject: conn.viewerSubject,
            viewerLabel: conn.viewerLabel ?? undefined,
            tokenKid: conn.tokenKid ?? undefined,
            grants: p.grants,
            grantSelections: p.grantSelections,
          },
        })
        if (queued && conn.topicSelections?.get(p.sessionId) === queued) conn.topicSelections.delete(p.sessionId)
        return sent
      }
      case 'session.cancel': {
        const p = params as { sessionId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        await this.sessionManager.cancel(p.sessionId)
        return { ok: true as const }
      }
      case 'session.cancelQueued': {
        const p = params as { sessionId: string; index?: number; all?: boolean }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return this.sessionManager.cancelQueuedPrompt(p.sessionId, {
          index: p.index,
          all: p.all,
        })
      }
      case 'session.editQueued': {
        const p = params as { sessionId: string; index: number; text: string; expectedText?: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return this.sessionManager.editQueuedPrompt(p.sessionId, {
          index: p.index,
          text: p.text,
          expectedText: p.expectedText,
        })
      }
      case 'session.sendQueuedNow': {
        const p = params as { sessionId: string; index: number; expectedText?: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return await this.sessionManager.sendQueuedPromptNow(p.sessionId, {
          index: p.index,
          expectedText: p.expectedText,
        })
      }
      case 'session.setModel': {
        const p = params as {
          sessionId: string
          providerId?: string
          modelId: string
          reasoningEffort?: ReasoningEffort
          mode?: SessionMode
        }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = await this.sessionManager.setModel(p.sessionId, p.modelId, {
          providerId: p.providerId,
          reasoningEffort: p.reasoningEffort,
          mode: p.mode,
        })
        return { session }
      }
      case 'session.setMode': {
        const p = params as { sessionId: string; mode: SessionMode }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = await this.sessionManager.setMode(p.sessionId, p.mode)
        return { session }
      }
      case 'session.setEffort': {
        const p = params as { sessionId: string; reasoningEffort: ReasoningEffort }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = await this.sessionManager.setEffort(p.sessionId, p.reasoningEffort)
        return { session }
      }
      case 'session.compact': {
        const p = params as { sessionId: string; instructions?: string }
        const viewer = this.viewerOf(conn)
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, viewer)
        const scopedRootsForCompact =
          conn.viewerRole !== 'owner'
            ? await this.resolveViewerScopedRoots(viewer)
            : undefined
        await this.sessionManager.compactSession(p.sessionId, p.instructions, {
          ...(scopedRootsForCompact !== undefined ? { allowedWorkspaceRoots: scopedRootsForCompact } : {}),
        })
        return { ok: true }
      }
      case 'session.forkPreview': {
        const p = params as { sessionId: string; focus?: string }
        const viewer = this.viewerOf(conn)
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, viewer)
        return await this.sessionManager.previewForkSession(p.sessionId, {
          focus: p.focus,
        })
      }
      case 'session.fork': {
        const p = params as SessionForkParams
        const viewer = this.viewerOf(conn)
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, viewer)
        if (conn.viewerRole !== 'owner' && p.engineId) {
          const isPluginEngine = this.pluginRegistry
            .getRegisteredEngines()
            .some(e => e.id === p.engineId)
          const canUseEngine =
            isPluginEngine &&
            (await this.pluginRegistry.canAccessEngine({
              viewerRole: conn.viewerRole,
              viewerSubject: conn.viewerSubject,
              viewerLabel: conn.viewerLabel ?? undefined,
              tokenKid: conn.tokenKid ?? undefined,
              engineId: p.engineId,
            }))
          if (!canUseEngine) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前角色无权分叉到该引擎')
          }
        }
        const scopedRootsForFork =
          conn.viewerRole !== 'owner'
            ? await this.resolveViewerScopedRoots(viewer)
            : undefined
        const result = await this.sessionManager.forkSessionDetailed(p, {
          ...(scopedRootsForFork !== undefined ? { allowedWorkspaceRoots: scopedRootsForFork } : {}),
          turnContext: {
            viewerRole: conn.viewerRole,
            viewerSubject: conn.viewerSubject,
            viewerLabel: conn.viewerLabel ?? undefined,
            tokenKid: conn.tokenKid ?? undefined,
          },
        })
        conn.subscribedSessions.add(result.session.id)
        return result
      }
      case 'session.rename': {
        const p = params as { sessionId: string; title: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = this.sessionManager.renameSession(p.sessionId, p.title)
        return { session }
      }
      case 'session.setWorkspace': {
        const p = params as { sessionId: string; cwd: string }
        const viewer = this.viewerOf(conn)
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, viewer)
        const rawCwd = typeof p.cwd === 'string' ? p.cwd.trim() : ''
        if (!rawCwd) {
          const session = this.sessionManager.setSessionWorkspace(p.sessionId, '')
          return { session }
        }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(viewer)
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权更改工作区目录')
          }
          const translated = translateVirtualWorkspacePath(rawCwd, scoped.virtualMounts) ?? rawCwd
          const realPath = resolveAllowedWorkspacePath(translated, scoped.roots)
          const session = this.sessionManager.setSessionWorkspace(p.sessionId, realPath)
          return { session }
        }
        const { realPath } = resolveAddableProjectDirectory(rawCwd, this.browseHomeDir)
        const session = this.sessionManager.setSessionWorkspace(p.sessionId, realPath)
        let updatedWorkspaces: Workspace[] | undefined
        let coveredByRoots = false
        try {
          resolveAllowedWorkspacePath(realPath, this.effectiveWorkspaceRoots())
          coveredByRoots = true
        } catch {
          coveredByRoots = false
        }
        if (!coveredByRoots) {
          const existing = this.config.projects ?? []
          if (!existing.includes(realPath)) {
            this.config.projects = [...existing, realPath]
            this.persistProjectsConfig()
          }
          updatedWorkspaces = this.discoverWorkspaces()
          this.broadcastWorkspacesUpdated(updatedWorkspaces)
        }
        return { session, ...(updatedWorkspaces ? { workspaces: updatedWorkspaces } : {}) }
      }
      case 'session.regenerateTitle': {
        const p = params as { sessionId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = await this.sessionManager.regenerateSessionTitle(p.sessionId)
        return { session }
      }
      case 'session.archive': {
        const p = params as { sessionId: string; archived: boolean }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const session = this.sessionManager.archiveSession(p.sessionId, p.archived)
        if (p.archived) this.controlMcpManager.onSessionClosed(p.sessionId)
        return { session }
      }
      case 'session.close': {
        const p = params as { sessionId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        conn.subscribedSessions.delete(p.sessionId)
        this.controlMcpManager.onSessionClosed(p.sessionId)
        await this.sessionManager.closeSession(p.sessionId)
        return { ok: true as const }
      }
      case 'artifact.list': {
        const p = params as { sessionId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return {
          sessionId: p.sessionId,
          artifacts: this.sessionManager.listArtifacts(p.sessionId),
        }
      }
      case 'artifact.read': {
        const p = params as { sessionId: string; artifactId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return this.sessionManager.readArtifact(p.sessionId, p.artifactId)
      }
      case 'stream.subscribe': {
        const p = params as {
          sessionId: string
          afterSeq: number
          beforeSeq?: number
          aroundSeq?: number
          limit?: number
        }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        if (!conn.subscribedSessions.has(p.sessionId)) {
          conn.subscribedSessions.add(p.sessionId)
          this.sessionManager.retainHostWatch(p.sessionId)
        }
        const snap = this.sessionManager.subscribeSnapshot(p.sessionId, p.afterSeq, {
          beforeSeq: p.beforeSeq,
          aroundSeq: p.aroundSeq,
          limit: p.limit,
        })
        if (p.beforeSeq === undefined && p.aroundSeq === undefined && conn.viewerRole === 'owner') {
          // Non-blocking terminal inspection: return transcript immediately (~1-15ms) and push any
          // live terminal status / permission dialog asynchronously via WebSocket notifications.
          void this.sessionManager.syncHostTerminalNow(p.sessionId).catch(() => {})
        }
        return /^(ios|ipados)\b/i.test(conn.clientPlatform ?? '') ? iosStreamPage(snap, p.aroundSeq) : snap
      }
      case 'stream.unsubscribe': {
        const p = params as { sessionId: string }
        if (conn.subscribedSessions.delete(p.sessionId)) {
          this.sessionManager.releaseHostWatch(p.sessionId)
        }
        return { ok: true as const }
      }
      case 'approval.respond': {
        const p = params as {
          sessionId: string
          requestId: string
          optionId?: string | null
          optionIds?: string[]
          customInput?: string
        }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        const normalizedOptionId = p.optionId ?? null
        const normalizedOptionIds = Array.isArray(p.optionIds)
          ? p.optionIds.filter((id): id is string => typeof id === 'string' && id.trim().length > 0)
          : undefined
        try {
          await this.sessionManager.respondPermission(
            p.sessionId,
            p.requestId,
            normalizedOptionId,
            p.customInput,
            normalizedOptionIds,
          )
          console.log(
            `[lework-approval] OK session=${p.sessionId} requestId=${p.requestId} option=${normalizedOptionIds?.length ? normalizedOptionIds.join(',') : (normalizedOptionId ?? 'cancel')}`,
          )
          return { ok: true as const }
        } catch (err) {
          console.warn(
            `[lework-approval] FAIL session=${p.sessionId} requestId=${p.requestId} option=${normalizedOptionIds?.length ? normalizedOptionIds.join(',') : (normalizedOptionId ?? 'cancel')}: ${err instanceof Error ? err.message : String(err)}`,
          )
          throw err
        }
      }
      case 'checkpoint.list': {
        const p = params as { sessionId: string }
        return { checkpoints: this.sessionManager.listCheckpoints(p.sessionId) }
      }
      case 'checkpoint.create': {
        const p = params as { sessionId: string; label?: string }
        return { checkpoint: this.sessionManager.createCheckpoint(p.sessionId, p.label) }
      }
      case 'checkpoint.restore': {
        const p = params as { sessionId: string; checkpointId: string }
        this.sessionManager.restoreCheckpoint(p.sessionId, p.checkpointId)
        return { ok: true as const }
      }
      case 'usage.summary': {
        const p = (params ?? {}) as { days?: number; engineId?: string; forceRefresh?: boolean }
        return this.usageService.getSummary({
          days: p.days,
          engineId: p.engineId,
          bypassMemo: p.forceRefresh,
        })
      }
      case 'usage.quota': {
        const p = (params ?? {}) as { forceRefresh?: boolean }
        return await this.usageService.getQuotaAsync({ bypassMemo: p.forceRefresh })
      }
      case 'usage.session': {
        const p = params as { sessionId: string }
        this.sessionManager.assertViewerCanAccessSession(p.sessionId, this.viewerOf(conn))
        return this.usageService.getSessionUsage(p.sessionId, {
          allowHostTranscriptScan: conn.viewerRole === 'owner',
        })
      }
      case 'usage.proxy': {
        return await this.usageService.getProxyUsage()
      }
      case 'git.status': {
        const p = params as { path: string }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权查看仓库状态')
          }
          const targetPath = translateVirtualWorkspacePath(p.path, scoped.virtualMounts) ?? p.path
          return inspectWorkspaceGitStatus(targetPath, scoped.roots, { jailRoots: scoped.roots })
        }
        return inspectWorkspaceGitStatus(p.path, this.effectiveWorkspaceRoots())
      }
      case 'git.diff': {
        const p = params as { path: string; filePath?: string; baseCommitSha?: string }
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(this.viewerOf(conn))
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权查看代码差异')
          }
          const targetPath = translateVirtualWorkspacePath(p.path, scoped.virtualMounts) ?? p.path
          return readWorkspaceGitDiff(targetPath, scoped.roots, {
            filePath: p.filePath,
            baseCommitSha: p.baseCommitSha,
            jailRoots: scoped.roots,
          })
        }
        return readWorkspaceGitDiff(p.path, this.effectiveWorkspaceRoots(), {
          filePath: p.filePath,
          baseCommitSha: p.baseCommitSha,
        })
      }
      case 'git.stage': {
        const p = params as { path: string; filePath?: string; all?: boolean }
        return stageWorkspaceFiles(p.path, this.effectiveWorkspaceRoots(), {
          filePath: p.filePath,
          all: p.all,
        })
      }
      case 'git.unstage': {
        const p = params as { path: string; filePath?: string; all?: boolean }
        return unstageWorkspaceFiles(p.path, this.effectiveWorkspaceRoots(), {
          filePath: p.filePath,
          all: p.all,
        })
      }
      case 'git.discard': {
        const p = params as { path: string; filePath: string }
        return discardWorkspaceFile(p.path, this.effectiveWorkspaceRoots(), p.filePath)
      }
      case 'git.commit': {
        const p = params as { path: string; message: string; stageAll?: boolean }
        return commitWorkspaceChanges(p.path, this.effectiveWorkspaceRoots(), {
          message: p.message,
          stageAll: p.stageAll,
        })
      }
      case 'git.push': {
        const p = params as { path: string; setUpstream?: boolean }
        return pushWorkspaceBranch(p.path, this.effectiveWorkspaceRoots(), {
          setUpstream: p.setUpstream,
        })
      }
      case 'git.createPr': {
        const p = params as { path: string; title: string; body?: string; base?: string; draft?: boolean }
        return createWorkspacePullRequest(p.path, this.effectiveWorkspaceRoots(), {
          title: p.title,
          body: p.body,
          base: p.base,
          draft: p.draft,
        })
      }
      case 'git.applyWorktree': {
        const p = params as { sessionId: string; mode?: GitApplyWorktreeMode }
        return this.sessionManager.applySessionWorktree(p.sessionId, p.mode)
      }
      case 'github.prList': {
        const p = params as { path: string; state?: GitHubPrListStateFilter; limit?: number }
        return await this.githubService.listPullRequests(p.path, this.effectiveWorkspaceRoots(), {
          state: p.state,
          limit: p.limit,
        })
      }
      case 'github.prDetail': {
        const p = params as { path: string; number?: number }
        return await this.githubService.getPullRequestDetail(p.path, this.effectiveWorkspaceRoots(), {
          number: p.number,
        })
      }
      case 'github.prDiff': {
        const p = params as { path: string; number: number; filePath?: string }
        return await this.githubService.getPullRequestDiff(p.path, this.effectiveWorkspaceRoots(), {
          number: p.number,
          filePath: p.filePath,
        })
      }
      case 'github.checkLog': {
        const p = params as { path: string; runId: string; jobId?: string }
        return await this.githubService.getCheckRunLog(p.path, this.effectiveWorkspaceRoots(), {
          runId: p.runId,
          jobId: p.jobId,
        })
      }
      case 'github.rerunFailed': {
        const p = params as { path: string; runId: string }
        return await this.githubService.rerunFailedJobs(p.path, this.effectiveWorkspaceRoots(), {
          runId: p.runId,
        })
      }
      case 'github.prReviewSubmit': {
        const p = params as {
          path: string
          number: number
          event: GitHubReviewEvent
          body?: string
          comments?: GitHubInlineReviewCommentInput[]
        }
        return await this.githubService.submitPullRequestReview(p.path, this.effectiveWorkspaceRoots(), {
          number: p.number,
          event: p.event,
          body: p.body,
          comments: p.comments,
        })
      }
      case 'github.prThreadReply': {
        const p = params as { path: string; threadId: string; body: string }
        return await this.githubService.replyToReviewThread(p.path, this.effectiveWorkspaceRoots(), {
          threadId: p.threadId,
          body: p.body,
        })
      }
      case 'github.prThreadResolve': {
        const p = params as { path: string; threadId: string; resolved: boolean }
        return await this.githubService.setReviewThreadResolved(p.path, this.effectiveWorkspaceRoots(), {
          threadId: p.threadId,
          resolved: p.resolved,
        })
      }
      case 'github.prMerge': {
        const p = params as {
          path: string
          number: number
          method?: GitHubMergeMethod
          deleteBranch?: boolean
          auto?: boolean
        }
        return await this.githubService.mergePullRequest(p.path, this.effectiveWorkspaceRoots(), {
          number: p.number,
          method: p.method,
          deleteBranch: p.deleteBranch,
          auto: p.auto,
        })
      }
      case 'automation.list': {
        return this.automationManager.listState(this.viewerOf(conn))
      }
      case 'automation.upsert': {
        const p = params as { automation: AutomationInput }
        const viewer = this.viewerOf(conn)
        if (conn.viewerRole !== 'owner') {
          const scoped = await this.resolveViewerScopedScope(viewer)
          if (scoped.roots.length === 0) {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权创建定时任务')
          }
          if (p.automation.workspaceStrategy === 'worktree') {
            throw new HubRpcError(ErrorCode.Unauthorized, '当前身份不支持开启独立分支工作区')
          }
          const requestedEngine = p.automation.engineId?.trim()
          if (requestedEngine) {
            const isPluginEngine = this.pluginRegistry
              .getRegisteredEngines()
              .some(e => e.id === requestedEngine)
            const canUseEngine =
              isPluginEngine &&
              (await this.pluginRegistry.canAccessEngine({
                viewerRole: conn.viewerRole,
                viewerSubject: conn.viewerSubject,
                viewerLabel: conn.viewerLabel ?? undefined,
                tokenKid: conn.tokenKid ?? undefined,
                engineId: requestedEngine,
              }))
            if (!canUseEngine) {
              throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权在定时任务中使用该引擎')
            }
          }
          const translated: AutomationInput = {
            ...p.automation,
            cwd: translateVirtualWorkspacePath(p.automation.cwd, scoped.virtualMounts) ?? p.automation.cwd,
            ...(p.automation.workspaces
              ? {
                  workspaces: p.automation.workspaces.map(
                    w => translateVirtualWorkspacePath(w, scoped.virtualMounts) ?? w,
                  ),
                }
              : {}),
            workspaceStrategy: 'direct',
          }
          return this.automationManager.upsert(translated, viewer, {
            allowedWorkspaceRoots: scoped.roots,
          })
        }
        return this.automationManager.upsert(p.automation, viewer)
      }
      case 'automation.delete': {
        const p = params as { automationId: string }
        return this.automationManager.delete(p.automationId, this.viewerOf(conn))
      }
      case 'automation.toggle': {
        const p = params as { automationId: string; enabled: boolean }
        return this.automationManager.toggle(p.automationId, p.enabled, this.viewerOf(conn))
      }
      case 'automation.runNow': {
        const p = params as { automationId: string }
        return await this.automationManager.runNow(p.automationId, this.viewerOf(conn))
      }
      case 'automation.cancelRun': {
        const p = params as { runId: string }
        return await this.automationManager.cancelRun(p.runId, this.viewerOf(conn))
      }
      case 'automation.runs': {
        const p = (params ?? {}) as { automationId?: string; onlyInbox?: boolean; limit?: number }
        return this.automationManager.listRuns(p, this.viewerOf(conn))
      }
      case 'automation.markReviewed': {
        const p = (params ?? {}) as { runId?: string; all?: boolean }
        return this.automationManager.markReviewed(p, this.viewerOf(conn))
      }
      case 'terminal.open': {
        const p = (params ?? {}) as TerminalOpenParams
        const opened = await this.terminalManager.open(p)
        conn.subscribedTerminals.add(opened.terminal.terminalId)
        return opened
      }
      case 'terminal.list': {
        const p = (params ?? {}) as TerminalListParams
        return { terminals: this.terminalManager.list(p.sessionId) }
      }
      case 'terminal.write': {
        const p = params as TerminalWriteParams
        conn.subscribedTerminals.add(p.terminalId)
        this.terminalManager.write(p)
        return { ok: true as const }
      }
      case 'terminal.resize': {
        const p = params as TerminalResizeParams
        this.terminalManager.resize(p)
        return { ok: true as const }
      }
      case 'terminal.close': {
        const p = params as TerminalCloseParams
        this.terminalManager.close(p.terminalId)
        for (const c of this.clients) {
          c.subscribedTerminals.delete(p.terminalId)
        }
        return { ok: true as const }
      }
      case 'browser.list': {
        if (conn.viewerRole !== 'owner') {
          throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权访问浏览器配置')
        }
        const p = (params ?? {}) as { forceRefresh?: boolean }
        return await this.browserManager.getState({ forceRefresh: p.forceRefresh })
      }
      case 'browser.select': {
        if (conn.viewerRole !== 'owner') {
          throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权修改浏览器配置')
        }
        const p = params as BrowserSelectParams
        return await this.browserManager.select(p)
      }
      case 'browser.upsertCustom': {
        if (conn.viewerRole !== 'owner') {
          throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权修改浏览器配置')
        }
        const p = params as { provider: BrowserCustomProviderInput }
        return await this.browserManager.upsertCustomProvider(p.provider)
      }
      case 'browser.removeCustom': {
        if (conn.viewerRole !== 'owner') {
          throw new HubRpcError(ErrorCode.Unauthorized, '当前身份无权修改浏览器配置')
        }
        const p = params as { providerId: string }
        return await this.browserManager.removeCustomProvider(p.providerId)
      }
      case 'notification.getConfig': {
        return this.notificationService.getSnapshot()
      }
      case 'notification.updateSettings': {
        const p = (params ?? {}) as NotificationSettingsPatch
        return this.notificationService.updateSettings(p)
      }
      case 'notification.upsertChannel': {
        const p = params as { channel: NotificationChannelInput }
        try {
          return this.notificationService.upsertChannel(p.channel)
        } catch (err) {
          throw new HubRpcError(
            ErrorCode.InvalidParams,
            err instanceof Error ? err.message : String(err),
          )
        }
      }
      case 'notification.removeChannel': {
        const p = params as { channelId: string }
        return this.notificationService.removeChannel(p.channelId)
      }
      case 'notification.test': {
        const p = (params ?? {}) as { channelId?: string; includeClientPush?: boolean }
        return await this.notificationService.sendTest(p)
      }
      case 'topic.list': {
        const p = (params ?? {}) as { workspace?: string; includeArchived?: boolean }
        this.topicStore.reconcileAllActiveBriefs(this.effectiveWorkspaceRoots())
        const allSessions = this.sessionManager.listSessions(undefined, this.viewerOf(conn))
        return {
          topics: this.topicStore.listSummaries(allSessions, {
            workspace: p.workspace,
            includeArchived: p.includeArchived,
          }),
        }
      }
      case 'topic.get': {
        const p = params as { topicId: string }
        const syncRes = this.topicStore.reconcileBrief(p.topicId, this.effectiveWorkspaceRoots())
        const rec = this.topicStore.requireRecord(p.topicId)
        if (syncRes.changed) {
          this.broadcastTopicsUpdated()
        }
        return { topic: this.buildTopicDetail(rec, this.viewerOf(conn)) }
      }
      case 'topic.create': {
        const p = params as {
          title: string
          goal?: string
          primaryWorkspace: string
          linkedWorkspaces?: string[]
          briefPath?: string
          pinned?: boolean
          links?: TopicExternalLink[]
          sessionIds?: string[]
        }
        const rec = this.topicStore.create(p, this.effectiveWorkspaceRoots())
        const initialSessionIds = p.sessionIds ?? []
        initialSessionIds.forEach((sid, idx) => {
          try {
            // Promoting a standalone session into a brand-new Topic defaults it to `main`.
            this.sessionManager.bindSessionToTopic(sid, rec.id, idx === 0 ? 'main' : undefined)
          } catch {
            // ignore missing/unresolvable sessionId during batch creation
          }
        })
        this.syncTopicBriefWatches()
        const topics = this.broadcastTopicsUpdated()
        return { topic: this.buildTopicDetail(rec, this.viewerOf(conn)), topics }
      }
      case 'topic.update': {
        const p = params as {
          topicId: string
          title?: string
          goal?: string
          primaryWorkspace?: string
          linkedWorkspaces?: string[]
          briefPath?: string
          clearBriefPath?: boolean
          status?: TopicStatus
          pinned?: boolean
          activeWriterSessionId?: string
          clearActiveWriter?: boolean
          links?: TopicExternalLink[]
        }
        const rec = this.topicStore.update(p.topicId, p, this.effectiveWorkspaceRoots())
        this.syncTopicBriefWatches()
        const topics = this.broadcastTopicsUpdated()
        return { topic: this.buildTopicDetail(rec, this.viewerOf(conn)), topics }
      }
      case 'topic.delete': {
        const p = params as { topicId: string }
        this.topicStore.requireRecord(p.topicId)
        this.topicStore.delete(p.topicId)
        this.sessionManager.unbindSessionsFromTopic(p.topicId)
        this.syncTopicBriefWatches()
        const topics = this.broadcastTopicsUpdated()
        return { ok: true as const, topics }
      }
      case 'topic.bindSession': {
        const p = params as { sessionId: string; topicId?: string; role?: TopicRole; clearRole?: boolean }
        const cleanTopicId = p.topicId?.trim() || undefined
        if (cleanTopicId) {
          this.topicStore.requireRecord(cleanTopicId)
        }
        const session = this.sessionManager.bindSessionToTopic(p.sessionId, cleanTopicId, p.role, {
          clearRole: p.clearRole,
        })
        if (cleanTopicId) {
          this.touchTopicAfterBinding(cleanTopicId)
        }
        const topics = this.broadcastTopicsUpdated()
        return { session, topics }
      }
      case 'topic.upsertDecision': {
        const p = params as { topicId: string; decision: TopicDecisionInput }
        const { decision, topic } = this.topicStore.upsertDecision(p.topicId, p.decision)
        const topics = this.broadcastTopicsUpdated()
        return { decision, topic: this.buildTopicDetail(topic, this.viewerOf(conn)), topics }
      }
      case 'topic.deleteDecision': {
        const p = params as { topicId: string; decisionId: string }
        const topic = this.topicStore.deleteDecision(p.topicId, p.decisionId)
        const topics = this.broadcastTopicsUpdated()
        return { ok: true as const, topic: this.buildTopicDetail(topic, this.viewerOf(conn)), topics }
      }
      case 'topic.upsertItem': {
        const p = params as { topicId: string; item: TopicItemInput }
        const { item, unlockedItemIds, topic } = this.topicStore.upsertItem(p.topicId, p.item)
        const topics = this.broadcastTopicsUpdated()
        return { item, unlockedItemIds, topic: this.buildTopicDetail(topic, this.viewerOf(conn)), topics }
      }
      case 'topic.deleteItem': {
        const p = params as { topicId: string; itemId: string }
        const topic = this.topicStore.deleteItem(p.topicId, p.itemId)
        const topics = this.broadcastTopicsUpdated()
        return { ok: true as const, topic: this.buildTopicDetail(topic, this.viewerOf(conn)), topics }
      }
      case 'topic.composeContext': {
        const p = params as {
          sessionId?: string
          topicId: string
          intent?: TopicIntent
          includeBrief?: boolean
          focus?: string
        }
        const syncRes = this.topicStore.reconcileBrief(p.topicId, this.effectiveWorkspaceRoots())
        if (syncRes.changed) {
          this.broadcastTopicsUpdated()
        }
        if (p.sessionId) {
          return this.previewTopicChanges(p.sessionId, p.topicId, p.intent, p.focus, p.includeBrief).preview
        }
        const topic = this.topicStore.requireRecord(p.topicId)
        return composeTopicContext(topic, {
          intent: p.intent,
          includeBrief: p.includeBrief,
          focus: p.focus,
          allowedRoots: this.effectiveWorkspaceRoots(),
        })
      }
      case 'topic.extractUpdates': {
        const p = params as { topicId: string; sessionId: string }
        const topic = this.topicStore.requireRecord(p.topicId)
        const snap = this.sessionManager.getSessionContextForTopic(p.sessionId)
        return extractTopicUpdatesFromSession(topic, snap.meta, snap.events, snap.artifacts)
      }
      case 'topic.discoverBriefs': {
        const p = (params ?? {}) as { workspace?: string }
        const allowedRoots = this.effectiveWorkspaceRoots()
        const searchRoots = p.workspace?.trim()
          ? [resolveAllowedWorkspacePath(p.workspace.trim(), allowedRoots)]
          : this.discoverWorkspaces().map(w => w.path)
        return {
          briefs: this.topicStore.discoverBriefs(searchRoots, allowedRoots),
        }
      }
      case 'topic.syncToSession': {
        const p = params as {
          topicId: string
          sessionId: string
          intent?: TopicIntent
          focus?: string
          clear?: boolean
        }
        if (p.clear) {
          conn.topicSelections?.delete(p.sessionId)
          return { ok: true as const, cleared: true }
        }
        const syncRes = this.topicStore.reconcileBrief(p.topicId, this.effectiveWorkspaceRoots())
        if (syncRes.changed) {
          this.broadcastTopicsUpdated()
        }
        const selected = this.previewTopicChanges(p.sessionId, p.topicId, p.intent, p.focus)
        const pending = conn.topicSelections ??= new Map()
        if (selected.preview.hasChanges) pending.set(p.sessionId, selected)
        else pending.delete(p.sessionId)
        return { ok: true as const, cleared: false, preview: selected.preview }
      }
    }
  }

  // The session has already been saved. A timestamp failure must not cause
  // a retry that would create another session.
  private touchTopicAfterBinding(topicId: string): void {
    try {
      this.topicStore.touch(topicId)
    } catch (error) {
      console.warn('Failed to update topic activity time', error)
    }
  }

  private previewTopicChanges(
    sessionId: string,
    topicId: string,
    intent?: TopicIntent,
    focus?: string,
    includeBrief = true,
  ) {
    const session = this.sessionManager.getSessionMeta(sessionId)
    if (!session || this.topicStore.resolveSessionTopicId(session) !== topicId) {
      throw new HubRpcError(ErrorCode.Conflict, '会话不在此专题中，请先确认会话归属。')
    }
    const since = this.sessionManager.topicSnapshot(sessionId, topicId)
    const { snapshot, ...content } = composeTopicContext(this.topicStore.requireRecord(topicId), {
      intent, focus, includeBrief, mode: 'sync', since, allowedRoots: this.effectiveWorkspaceRoots(),
    })
    const revision = crypto.createHash('sha256').update(JSON.stringify([sessionId, content.promptPrefix, snapshot])).digest('hex')
    return { snapshot, focus, preview: { ...content, incremental: !!since, revision } }
  }

  private buildTopicDetail(
    rec: ReturnType<TopicStore['requireRecord']>,
    viewer: ViewerIdentity,
  ) {
    const allSessions = this.sessionManager.listSessions(undefined, viewer)
    return this.topicStore.toDetail(rec, allSessions, {
      allowedRoots: this.effectiveWorkspaceRoots(),
      artifactsForSession: sess => {
        try {
          return this.sessionManager.listArtifacts(sess.id)
        } catch {
          return []
        }
      },
    })
  }

  private broadcastTopicsUpdated(): TopicSummary[] {
    const allSessions = this.sessionManager.listSessions(undefined, { role: 'owner', subject: OWNER_SUBJECT })
    const topics = this.topicStore.listSummaries(allSessions, { includeArchived: true })
    const msg = {
      jsonrpc: '2.0',
      method: 'topics.updated',
      params: { topics },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerRole === 'owner') {
        this.sendJson(c.ws, msg, c.enumFilter)
      }
    }
    return topics
  }

  private countNotificationClients(): number {
    let count = 0
    for (const c of this.clients) {
      if (c.authenticated && c.viewerRole === 'owner' && c.ws.readyState === WebSocket.OPEN) {
        count++
      }
    }
    return count
  }

  private countSubscribers(sessionId: string): number {
    let count = 0
    for (const c of this.clients) {
      if (c.authenticated && c.subscribedSessions.has(sessionId) && c.ws.readyState === WebSocket.OPEN) {
        count++
      }
    }
    return count
  }

  private syncTopicBriefWatches(): void {
    this.topicBriefWatcher.syncWatches(this.topicStore.listActiveBriefWatchTargets())
  }

  private handleTopicAutoSyncForEvent(event: AgentEvent): void {
    if (this.stopping) return
    if (event.type === 'tool.call') {
      if (event.kind === 'edit' || event.kind === 'move' || event.kind === 'other') {
        const paths = extractPathsFromToolEvent(event.locations, event.input)
        if (paths.length > 0) {
          const cwd = this.sessionManager.getSessionMeta(event.sessionId)?.cwd
          if (event.status === 'completed') {
            for (const p of paths) this.topicBriefWatcher.notifyFileTouched(p, cwd)
          } else {
            if (this.pendingEditToolPaths.size > 128) this.pendingEditToolPaths.clear()
            this.pendingEditToolPaths.set(event.toolCallId, { paths, cwd })
          }
        }
      }
      return
    }
    if (event.type === 'tool.update') {
      if (event.status === 'completed') {
        const tracked = this.pendingEditToolPaths.get(event.toolCallId)
        if (tracked) {
          this.pendingEditToolPaths.delete(event.toolCallId)
          for (const p of tracked.paths) this.topicBriefWatcher.notifyFileTouched(p, tracked.cwd)
        }
      } else if (event.status === 'failed') {
        this.pendingEditToolPaths.delete(event.toolCallId)
      }
      return
    }
    if (
      event.type === 'turn.done' &&
      event.stopReason !== 'cancelled' &&
      event.stopReason !== 'error'
    ) {
      const meta = this.sessionManager.getSessionMeta(event.sessionId)
      const resolvedTopicId = meta
        ? (() => {
            try {
              return this.topicStore.resolveSessionTopicId(meta)
            } catch {
              return undefined
            }
          })()
        : undefined
      if (resolvedTopicId) {
        this.topicAutoSync.onSessionTurnDone(resolvedTopicId, event.sessionId)
      }
    }
  }

  private broadcastSessionEvent(event: AgentEvent): void {
    this.automationManager?.onAgentEvent(event)
    this.controlMcpManager.onSessionEvent(event)
    const owner = this.sessionManager.getSessionOwner(event.sessionId)
    if (owner.role === 'owner') {
      this.notificationService.onEvent(event)
      this.handleTopicAutoSyncForEvent(event)
    } else {
      this.notificationService.onScopedEvent?.(event, owner.subject)
    }
    const msg = {
      jsonrpc: '2.0',
      method: 'stream.event',
      params: { event },
    }
    for (const c of this.clients) {
      if (
        c.authenticated &&
        c.subscribedSessions.has(event.sessionId) &&
        this.sessionManager.canViewerAccessSession(event.sessionId, this.viewerOf(c))
      ) {
        const outgoing = /^(ios|ipados)\b/i.test(c.clientPlatform ?? '') ? iosStreamEvent(event) : event
        this.sendJson(c.ws, outgoing === event ? msg : { ...msg, params: { event: outgoing } })
      }
    }
  }

  private broadcastSessionUpdated(session: SessionMeta): void {
    this.controlMcpManager.onSessionUpdated(session)
    const msg = {
      jsonrpc: '2.0',
      method: 'session.updated',
      params: { session },
    }
    for (const c of this.clients) {
      if (c.authenticated && this.sessionManager.canViewerAccessSession(session.id, this.viewerOf(c))) {
        this.sendJson(c.ws, msg, c.enumFilter)
      }
    }
    if (!this.stopping) {
      const resolvedTopicId = (() => {
        try {
          return this.topicStore.resolveSessionTopicId(session)
        } catch {
          return undefined
        }
      })()
      if (resolvedTopicId) {
        const prevState = this.lastTopicSessionState.get(session.id)
        this.lastTopicSessionState.set(session.id, session.state)
        if (prevState !== session.state) {
          const wasActive = prevState === 'running' || prevState === 'waiting_permission'
          if (wasActive && session.state === 'idle') {
            this.topicAutoSync.onSessionTurnDone(resolvedTopicId, session.id)
          }
          this.broadcastTopicsUpdated()
        }
      }
    }
  }

  private broadcastTerminalOutput(terminalId: string, seq: number, dataBase64: string): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'terminal.output',
      params: { terminalId, seq, dataBase64 },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.subscribedTerminals.has(terminalId)) {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastTerminalExited(terminalId: string, exitCode?: number, signal?: string): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'terminal.exited',
      params: {
        terminalId,
        ...(typeof exitCode === 'number' ? { exitCode } : {}),
        ...(signal ? { signal } : {}),
      },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.subscribedTerminals.has(terminalId)) {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastAutomationUpdated(payload: {
    ownerSubject: string
    automations: AutomationDefinition[]
    inboxCount: number
    runningCount: number
  }): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'automation.updated',
      params: {
        automations: payload.automations,
        inboxCount: payload.inboxCount,
        runningCount: payload.runningCount,
      },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerSubject === payload.ownerSubject) {
        this.sendJson(c.ws, msg, c.enumFilter)
      }
    }
  }

  private broadcastAutomationRunUpdated(payload: {
    ownerSubject: string
    run: AutomationRun
    inboxCount: number
    runningCount: number
  }): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'automation.runUpdated',
      params: {
        run: payload.run,
        inboxCount: payload.inboxCount,
        runningCount: payload.runningCount,
      },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerSubject === payload.ownerSubject) {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastBrowserUpdated(state: BrowserStateResult): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'browser.updated',
      params: state,
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerRole === 'owner') {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastWorkspacesUpdated(workspaces: Workspace[]): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'workspaces.updated',
      params: { workspaces },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerRole === 'owner') {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastScopedWorkspacesUpdated(viewerSubject: string, workspaces: Workspace[]): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'workspaces.updated',
      params: { workspaces },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerSubject === viewerSubject) {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private broadcastHubUpdateChanged(status: HubUpdateStatus): void {
    const msg = {
      jsonrpc: '2.0',
      method: 'hub.update.changed',
      params: { status },
    }
    for (const c of this.clients) {
      if (c.authenticated && c.viewerRole === 'owner') {
        this.sendJson(c.ws, msg)
      }
    }
  }

  private sendRpcError(ws: WebSocket, id: string | number | null, code: number, message: string): void {
    this.sendJson(ws, {
      jsonrpc: '2.0',
      id,
      error: { code, message },
    })
  }

  private sendJson(ws: WebSocket, payload: unknown, enumFilter?: ClientConn['enumFilter']): void {
    if (ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload, enumFilter))
    }
  }
}

function extractPathsFromToolEvent(locations?: string[], rawInput?: string): string[] {
  const out = new Set<string>()
  for (const loc of locations ?? []) {
    if (loc.trim()) out.add(loc.trim())
  }
  if (rawInput) {
    const trimmed = rawInput.trim()
    if (trimmed.startsWith('{') && trimmed.length <= 16_000) {
      try {
        const parsed = JSON.parse(trimmed) as Record<string, unknown>
        for (const key of ['path', 'file_path', 'filePath', 'TargetFile', 'AbsolutePath', 'Path']) {
          const val = parsed[key]
          if (typeof val === 'string' && val.trim()) out.add(val.trim())
        }
      } catch {
        // ignore non-json tool input
      }
    }
  }
  return [...out]
}

function timingSafeEqualStr(a: string, b: string): boolean {
  const bufA = Buffer.from(a, 'utf8')
  const bufB = Buffer.from(b, 'utf8')
  if (bufA.length !== bufB.length) return false
  return crypto.timingSafeEqual(bufA, bufB)
}

function delay(ms: number): Promise<void> {
  return new Promise(r => setTimeout(r, ms))
}

function readRequestBody(req: http.IncomingMessage): Promise<string> {
  return new Promise((resolve, reject) => {
    let data = ''
    req.setEncoding('utf8')
    req.on('data', chunk => {
      data += chunk
      if (data.length > 64 * 1024) {
        req.destroy()
        reject(new Error('Request body too large'))
      }
    })
    req.on('end', () => resolve(data))
    req.on('error', reject)
  })
}
