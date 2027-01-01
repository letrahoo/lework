package dev.lework.transport

import dev.lework.platform.appVersionLabel
import dev.lework.platform.isDesktopPlatform
import dev.lework.platform.logRuntimeEvent
import dev.lework.platform.observeAttentionEndpoint
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import dev.lework.platform.redactUrlForLog
import dev.lework.protocol.*
import dev.lework.security.HubAttestation
import dev.lework.security.HubTrust
import dev.lework.security.constantTimeEquals
import dev.lework.security.hubWsUrlOf
import dev.lework.security.normalizeHubBaseUrl
import dev.lework.security.sha256
import dev.lework.security.toHex
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement

class RpcCallException(
    val code: Int,
    override val message: String,
) : Exception(message)

/** The endpoint could not prove it is the Hub that knows our token — the token was NOT sent. */
class HubTrustException(message: String) : Exception(message)

@kotlinx.serialization.Serializable
private data class AttestRequest(val nonce: String, val kid: String)

@kotlinx.serialization.Serializable
private data class AttestResponse(val fingerprint: String, val proof: String)

@kotlinx.serialization.Serializable
private data class OAuthStartRequest(val codeChallenge: String)

@kotlinx.serialization.Serializable
private data class OAuthPollWithVerifier(val sid: String, val codeVerifier: String)

@kotlinx.serialization.Serializable
private data class TailscaleHandshakeRequest(val nonce: String, val deviceName: String)

@kotlinx.serialization.Serializable
private data class PairRedeemRequest(
    val nonce: String,
    val pairCode: String? = null,
    val token: String? = null,
    val deviceName: String,
)

data class DiscoveredEndpoint(
    val baseUrl: String,
    val wsUrl: String,
    val discover: HubDiscoverResult,
)

internal const val DEFAULT_QUICK_ACTION_TIMEOUT_MS = 20_000L
internal const val MIN_QUICK_ACTION_TIMEOUT_MS = 1_000L
internal const val MAX_QUICK_ACTION_TIMEOUT_MS = 300_000L

interface HubTransport {
    val events: SharedFlow<AgentEvent>
    val sessionUpdates: SharedFlow<SessionMeta>
    val automationUpdates: SharedFlow<AutomationUpdatedNotification>
        get() = EmptyAutomationUpdatesFlow
    val automationRunUpdates: SharedFlow<AutomationRunUpdatedNotification>
        get() = EmptyAutomationRunUpdatesFlow
    val workspaceUpdates: SharedFlow<List<Workspace>>
        get() = EMPTY_WORKSPACE_UPDATES
    val hubUpdateChanges: SharedFlow<HubUpdateStatus>
        get() = EMPTY_HUB_UPDATE_CHANGES
    val terminalOutputs: SharedFlow<TerminalOutputNotification>
        get() = EMPTY_TERMINAL_OUTPUTS
    val terminalExits: SharedFlow<TerminalExitedNotification>
        get() = EMPTY_TERMINAL_EXITS
    val browserUpdates: SharedFlow<BrowserStateResult>
        get() = EMPTY_BROWSER_UPDATES
    val alerts: SharedFlow<NotificationAlert>
        get() = EMPTY_ALERTS
    val topicUpdates: SharedFlow<List<TopicSummary>>
        get() = EMPTY_TOPIC_UPDATES
    val disconnected: SharedFlow<String>

    suspend fun discoverIntranetHub(
        candidates: List<String>,
        dynamicCandidates: StateFlow<List<String>>? = null,
        waitWindowMs: Long = 6_500L,
        preferredHubId: String? = null,
    ): DiscoveredEndpoint?

    suspend fun probeDirectEndpoint(
        baseUrl: String,
        timeoutMs: Long = 10_000L,
    ): DiscoveredEndpoint? = discoverIntranetHub(listOf(baseUrl), waitWindowMs = timeoutMs)

    /**
     * Verifies (and pins) the Hub's TLS certificate *before* any token is sent to it, using
     * host-scoped fingerprint matching or token-bound attestation. Throws [HubTrustException] if
     * the endpoint cannot prove itself.
     */
    suspend fun ensureHubTrusted(baseUrl: String, token: String, expectedFingerprint: String? = null) {}

    suspend fun authenticateViaTailscale(baseUrl: String, deviceName: String): DirectTokenAuthResult {
        throw UnsupportedOperationException("Tailscale handshake not implemented in this transport")
    }

    suspend fun redeemPairingCode(
        baseUrl: String,
        pairCode: String?,
        staticToken: String?,
        expectedFingerprint: String?,
        deviceName: String,
    ): DirectTokenAuthResult {
        throw UnsupportedOperationException("Pairing redeem not implemented in this transport")
    }

    suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult
    suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse
    suspend fun checkOAuthSession(baseUrl: String, hubId: String, fingerprint: String, token: String): Boolean {
        throw UnsupportedOperationException("OAuth session verification unavailable")
    }

    suspend fun connectAndHello(
        wsUrl: String,
        token: String,
        platformName: String,
    ): HubHelloResult

    suspend fun fetchStatus(): HubStatusResult
    suspend fun fetchHubUpdateStatus(): HubUpdateStatus {
        throw UnsupportedOperationException("hub.update.status not implemented in this transport")
    }
    suspend fun checkHubUpdate(force: Boolean = false): HubUpdateStatus {
        throw UnsupportedOperationException("hub.update.check not implemented in this transport")
    }
    suspend fun applyHubUpdate(
        mode: HubUpdateApplyMode = HubUpdateApplyMode.NOW,
        forceWhenBusy: Boolean = false,
    ): HubUpdateStatus {
        throw UnsupportedOperationException("hub.update.apply not implemented in this transport")
    }
    suspend fun cancelHubUpdate(): HubUpdateStatus {
        throw UnsupportedOperationException("hub.update.cancel not implemented in this transport")
    }
    suspend fun configureHubUpdate(autoUpdateOnIdle: Boolean): HubUpdateStatus {
        throw UnsupportedOperationException("hub.update.configure not implemented in this transport")
    }
    suspend fun listWorkspaces(): List<Workspace>
    suspend fun addWorkspace(path: String): WorkspaceAddResult {
        throw UnsupportedOperationException("workspace.add not implemented in this transport")
    }
    suspend fun removeWorkspace(path: String): List<Workspace> {
        throw UnsupportedOperationException("workspace.remove not implemented in this transport")
    }
    suspend fun browseHostDirectories(path: String? = null): HostDirBrowseResult {
        throw UnsupportedOperationException("host.browseDirs not implemented in this transport")
    }
    suspend fun createHostDirectory(parentPath: String, name: String): HostDirBrowseResult {
        throw UnsupportedOperationException("host.createDir not implemented in this transport")
    }
    suspend fun searchWorkspaceFiles(
        path: String,
        query: String? = null,
        limit: Int = 50,
    ): WorkspaceFilesResult = WorkspaceFilesResult(path = path, files = emptyList())
    suspend fun listDirectory(path: String): FsListResult
    suspend fun readFile(path: String): FsReadResult
    suspend fun readImageThumbnail(path: String): FsReadResult =
        FsReadResult(path = path, content = "", truncated = false)
    suspend fun createDirectory(path: String, name: String): FsMkdirResult {
        throw UnsupportedOperationException("fs.mkdir not implemented in this transport")
    }
    suspend fun upsertProfile(profile: ProfileInfo): List<ProfileInfo>
    suspend fun listSessions(engineId: String? = null): List<SessionMeta>

    suspend fun createSession(
        engineId: String,
        cwd: String,
        workspaces: List<String>? = null,
        useWorktree: Boolean? = null,
        worktreeBranch: String? = null,
        title: String? = null,
        providerId: String? = null,
        modelId: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: SessionMode? = null,
    ): SessionMeta

    suspend fun createSessionInTopic(
        engineId: String,
        cwd: String,
        topicId: String,
        topicRole: TopicRole? = null,
        topicIntent: TopicIntent? = null,
        skipTopicContext: Boolean? = null,
        workspaces: List<String>? = null,
        useWorktree: Boolean? = null,
        worktreeBranch: String? = null,
        title: String? = null,
        providerId: String? = null,
        modelId: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: SessionMode? = null,
    ): SessionMeta = createSession(
        engineId = engineId,
        cwd = cwd,
        workspaces = workspaces,
        useWorktree = useWorktree,
        worktreeBranch = worktreeBranch,
        title = title,
        providerId = providerId,
        modelId = modelId,
        reasoningEffort = reasoningEffort,
        mode = mode,
    )

    suspend fun sendPrompt(
        sessionId: String,
        text: String,
        images: List<PromptImageAttachment>? = null,
        files: List<PromptFileAttachment>? = null,
        providerId: String? = null,
        modelId: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: SessionMode? = null,
        engineId: String? = null,
    ): String

    suspend fun sendPromptWithTopic(params: SessionPromptParams): String =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "该主机暂不支持专题变更同步")

    suspend fun sendPromptWithGrants(
        sessionId: String,
        text: String,
        images: List<PromptImageAttachment>? = null,
        files: List<PromptFileAttachment>? = null,
        providerId: String? = null,
        modelId: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: SessionMode? = null,
        engineId: String? = null,
        grants: List<String>? = null,
        grantSelections: Map<String, List<String>>? = null,
    ): String = sendPrompt(
        sessionId = sessionId,
        text = text,
        images = images,
        files = files,
        providerId = providerId,
        modelId = modelId,
        reasoningEffort = reasoningEffort,
        mode = mode,
        engineId = engineId,
    )

    suspend fun answerQuestion(sessionId: String, messageId: String, text: String)

    suspend fun cancelSession(sessionId: String)
    suspend fun stopSubagent(sessionId: String, subagentId: String, stopToken: String): Unit =
        throw UnsupportedOperationException("当前主机不支持停止子任务。")
    suspend fun cancelQueuedPrompt(
        sessionId: String,
        index: Int? = null,
        all: Boolean = false,
    ): SessionCancelQueuedResult
    suspend fun editQueuedPrompt(
        sessionId: String,
        index: Int,
        text: String,
        expectedText: String? = null,
    ): SessionEditQueuedResult = SessionEditQueuedResult(ok = false, updated = false)
    suspend fun sendQueuedPromptNow(
        sessionId: String,
        index: Int,
        expectedText: String? = null,
    ): SessionSendQueuedNowResult = SessionSendQueuedNowResult(ok = false, dispatched = false)
    suspend fun setSessionModel(
        sessionId: String,
        modelId: String,
        providerId: String? = null,
        reasoningEffort: ReasoningEffort? = null,
        mode: SessionMode? = null,
    ): SessionMeta
    suspend fun setSessionMode(sessionId: String, mode: SessionMode): SessionMeta {
        throw UnsupportedOperationException("session.setMode not implemented in this transport")
    }
    suspend fun setSessionEffort(sessionId: String, reasoningEffort: ReasoningEffort): SessionMeta {
        throw UnsupportedOperationException("session.setEffort not implemented in this transport")
    }
    suspend fun compactSession(sessionId: String, instructions: String? = null): Boolean {
        throw UnsupportedOperationException("session.compact not implemented in this transport")
    }
    suspend fun previewForkSession(
        sessionId: String,
        focus: String? = null,
    ): SessionForkPreviewResult {
        throw UnsupportedOperationException("session.forkPreview not implemented in this transport")
    }
    suspend fun forkSession(sessionId: String, title: String? = null): SessionMeta {
        throw UnsupportedOperationException("session.fork not implemented in this transport")
    }
    suspend fun listForkPoints(sessionId: String): List<String> = emptyList()
    suspend fun forkSession(params: SessionForkParams): SessionForkResult {
        check(params.beforeMessageId == null) { "当前主机不支持从这条消息之前开启分支。" }
        return SessionForkResult(session = forkSession(params.sessionId, params.title))
    }
    suspend fun listProviders(): ProviderListResult = ProviderListResult()
    suspend fun upsertProvider(input: ProviderConfigInput): ProviderUpsertResult {
        throw UnsupportedOperationException("provider.upsert not implemented in this transport")
    }
    suspend fun removeProvider(providerId: String): ProviderListResult = ProviderListResult()
    suspend fun probeProvider(
        providerId: String? = null,
        provider: ProviderConfigInput? = null,
    ): ProviderProbeResult = ProviderProbeResult()
    suspend fun renameSession(sessionId: String, title: String): SessionMeta
    suspend fun setSessionWorkspace(sessionId: String, cwd: String): SessionSetWorkspaceResult {
        throw UnsupportedOperationException("session.setWorkspace not implemented in this transport")
    }
    suspend fun regenerateSessionTitle(sessionId: String): SessionMeta {
        throw UnsupportedOperationException("session.regenerateTitle not implemented in this transport")
    }
    suspend fun archiveSession(sessionId: String, archived: Boolean): SessionMeta
    suspend fun listArtifacts(sessionId: String): List<ArtifactInfo> = emptyList()
    suspend fun readArtifact(sessionId: String, artifactId: String): ArtifactContentResult {
        throw UnsupportedOperationException("artifact.read not implemented in this transport")
    }

    suspend fun searchSessions(params: SessionSearchParams): SessionSearchResult =
        SessionSearchResult(query = params.query)

    suspend fun previewShare(params: SharePreviewParams): SharePreview = throw UnsupportedOperationException()
    suspend fun createShare(params: ShareCreateParams): ShareCreated = throw UnsupportedOperationException()
    suspend fun readShare(ref: ShareRef): SharedConversation = throw UnsupportedOperationException()
    suspend fun revokeShare(ref: ShareRef): Unit = throw UnsupportedOperationException()

    suspend fun subscribeSession(
        sessionId: String,
        afterSeq: Int,
        beforeSeq: Int? = null,
        aroundSeq: Int? = null,
        limit: Int? = null,
    ): StreamSubscribeResult

    suspend fun unsubscribeSession(sessionId: String)
    suspend fun respondApproval(
        sessionId: String,
        requestId: String,
        optionId: String?,
        customInput: String? = null,
        optionIds: List<String>? = null,
    )
    suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo>
    suspend fun createCheckpoint(sessionId: String, label: String? = null): CheckpointInfo
    suspend fun restoreCheckpoint(sessionId: String, checkpointId: String)
    suspend fun fetchUsageSummary(
        days: Int = 14,
        engineId: String? = null,
        forceRefresh: Boolean = false,
    ): UsageSummaryResult
    suspend fun fetchUsageQuota(forceRefresh: Boolean = false): UsageQuotaResult
    suspend fun fetchSessionUsage(sessionId: String): SessionUsageResult
    suspend fun fetchProxyUsage(): ProxyUsageResult
    suspend fun fetchGitStatus(path: String): GitStatusResult
    suspend fun fetchGitDiff(
        path: String,
        filePath: String? = null,
        baseCommitSha: String? = null,
    ): GitDiffResult
    suspend fun stageGitFiles(
        path: String,
        filePath: String? = null,
        all: Boolean? = null,
    ): GitMutationStatusResult = throw UnsupportedOperationException("git.stage not implemented in this transport")
    suspend fun unstageGitFiles(
        path: String,
        filePath: String? = null,
        all: Boolean? = null,
    ): GitMutationStatusResult = throw UnsupportedOperationException("git.unstage not implemented in this transport")
    suspend fun discardGitFile(
        path: String,
        filePath: String,
    ): GitMutationStatusResult = throw UnsupportedOperationException("git.discard not implemented in this transport")
    suspend fun commitGitChanges(
        path: String,
        message: String,
        stageAll: Boolean? = null,
    ): GitCommitResult = throw UnsupportedOperationException("git.commit not implemented in this transport")
    suspend fun pushGitBranch(
        path: String,
        setUpstream: Boolean? = null,
    ): GitPushResult = throw UnsupportedOperationException("git.push not implemented in this transport")
    suspend fun createPullRequest(
        path: String,
        title: String,
        body: String? = null,
        base: String? = null,
        draft: Boolean? = null,
    ): GitCreatePrResult = throw UnsupportedOperationException("git.createPr not implemented in this transport")
    suspend fun applySessionWorktree(
        sessionId: String,
        mode: GitApplyWorktreeMode? = null,
    ): GitApplyWorktreeResult = throw UnsupportedOperationException("git.applyWorktree not implemented in this transport")
    suspend fun fetchGitHubPrList(
        path: String,
        state: GitHubPrListStateFilter? = null,
        limit: Int? = null,
    ): GitHubPrListResult = GitHubPrListResult(available = false, isGitHubRepo = false)
    suspend fun fetchGitHubPrDetail(
        path: String,
        number: Int? = null,
    ): GitHubPrDetailResult = GitHubPrDetailResult(pr = null)
    suspend fun fetchGitHubPrDiff(
        path: String,
        number: Int,
        filePath: String? = null,
    ): GitHubPrDiffResult = throw UnsupportedOperationException("github.prDiff not implemented in this transport")
    suspend fun fetchGitHubCheckLog(
        path: String,
        runId: String,
        jobId: String? = null,
    ): GitHubCheckLogResult = throw UnsupportedOperationException("github.checkLog not implemented in this transport")
    suspend fun rerunGitHubFailedJobs(
        path: String,
        runId: String,
    ): GitHubActionResult = throw UnsupportedOperationException("github.rerunFailed not implemented in this transport")
    suspend fun submitGitHubPrReview(
        path: String,
        number: Int,
        event: GitHubReviewEvent,
        body: String? = null,
        comments: List<GitHubInlineReviewCommentInput>? = null,
    ): GitHubActionResult = throw UnsupportedOperationException("github.prReviewSubmit not implemented in this transport")
    suspend fun replyGitHubReviewThread(
        path: String,
        threadId: String,
        body: String,
    ): GitHubActionResult = throw UnsupportedOperationException("github.prThreadReply not implemented in this transport")
    suspend fun setGitHubReviewThreadResolved(
        path: String,
        threadId: String,
        resolved: Boolean,
    ): GitHubActionResult = throw UnsupportedOperationException("github.prThreadResolve not implemented in this transport")
    suspend fun mergeGitHubPr(
        path: String,
        number: Int,
        method: GitHubMergeMethod? = null,
        deleteBranch: Boolean? = null,
        auto: Boolean? = null,
    ): GitHubActionResult = throw UnsupportedOperationException("github.prMerge not implemented in this transport")
    suspend fun listAutomations(): AutomationListResult = AutomationListResult()
    suspend fun upsertAutomation(input: AutomationInput): AutomationUpsertResult =
        throw UnsupportedOperationException("automation.upsert not implemented in this transport")
    suspend fun deleteAutomation(automationId: String): AutomationDeleteResult =
        throw UnsupportedOperationException("automation.delete not implemented in this transport")
    suspend fun toggleAutomation(automationId: String, enabled: Boolean): AutomationToggleResult =
        throw UnsupportedOperationException("automation.toggle not implemented in this transport")
    suspend fun runAutomationNow(automationId: String): AutomationRunResult =
        throw UnsupportedOperationException("automation.runNow not implemented in this transport")
    suspend fun cancelAutomationRun(runId: String): AutomationRunResult =
        throw UnsupportedOperationException("automation.cancelRun not implemented in this transport")
    suspend fun listAutomationRuns(
        automationId: String? = null,
        onlyInbox: Boolean? = null,
        limit: Int? = null,
    ): AutomationRunsResult = AutomationRunsResult()
    suspend fun markAutomationRunReviewed(
        runId: String? = null,
        all: Boolean? = null,
    ): AutomationMarkReviewedResult = AutomationMarkReviewedResult()
    suspend fun openTerminal(params: TerminalOpenParams): TerminalOpenResult =
        throw UnsupportedOperationException("terminal.open not implemented in this transport")
    suspend fun listTerminals(sessionId: String? = null): List<TerminalSessionInfo> = emptyList()
    suspend fun writeTerminal(terminalId: String, data: String, isBase64: Boolean = false) {
        throw UnsupportedOperationException("terminal.write not implemented in this transport")
    }
    suspend fun resizeTerminal(terminalId: String, cols: Int, rows: Int) {
        throw UnsupportedOperationException("terminal.resize not implemented in this transport")
    }
    suspend fun closeTerminal(terminalId: String) {
        throw UnsupportedOperationException("terminal.close not implemented in this transport")
    }
    suspend fun listPortals(refreshHealth: Boolean = false): List<PortalItem> = emptyList()
    suspend fun invokeQuickAction(
        actionId: String,
        values: Map<String, String> = emptyMap(),
        timeoutMs: Long = DEFAULT_QUICK_ACTION_TIMEOUT_MS,
    ): QuickActionInvokeResult = QuickActionInvokeResult(ok = false, message = "当前主机不支持该快捷动作")
    suspend fun listBrowser(forceRefresh: Boolean = false): BrowserStateResult = BrowserStateResult()
    suspend fun selectBrowser(enabled: Boolean, providerId: String? = null): BrowserStateResult {
        throw UnsupportedOperationException("browser.select not implemented in this transport")
    }
    suspend fun upsertCustomBrowser(input: BrowserCustomProviderInput): BrowserUpsertCustomResult {
        throw UnsupportedOperationException("browser.upsertCustom not implemented in this transport")
    }
    suspend fun removeCustomBrowser(providerId: String): BrowserStateResult {
        throw UnsupportedOperationException("browser.removeCustom not implemented in this transport")
    }
    suspend fun fetchNotificationConfig(): NotificationConfigSnapshot =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.getConfig not supported")
    suspend fun updateNotificationSettings(patch: NotificationSettingsPatch): NotificationConfigSnapshot =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.updateSettings not supported")
    suspend fun upsertNotificationChannel(input: NotificationChannelInput): NotificationUpsertChannelResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.upsertChannel not supported")
    suspend fun removeNotificationChannel(channelId: String): NotificationConfigSnapshot =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.removeChannel not supported")
    suspend fun sendNotificationTest(
        channelId: String? = null,
        includeClientPush: Boolean? = null,
    ): NotificationTestResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.test not supported")
    suspend fun listTopics(
        workspace: String? = null,
        includeArchived: Boolean = false,
    ): List<TopicSummary> = emptyList()
    suspend fun getTopic(topicId: String): TopicDetail =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.get not supported")
    suspend fun createTopic(params: TopicCreateParams): TopicMutationResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.create not supported")
    suspend fun updateTopic(params: TopicUpdateParams): TopicMutationResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.update not supported")
    suspend fun deleteTopic(topicId: String): TopicDeleteResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.delete not supported")
    suspend fun bindSessionToTopic(
        sessionId: String,
        topicId: String?,
        role: TopicRole? = null,
        clearRole: Boolean? = null,
    ): TopicBindSessionResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.bindSession not supported")
    suspend fun upsertTopicDecision(
        topicId: String,
        decision: TopicDecisionInput,
    ): TopicUpsertDecisionResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.upsertDecision not supported")
    suspend fun deleteTopicDecision(
        topicId: String,
        decisionId: String,
    ): TopicDeleteChildResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.deleteDecision not supported")
    suspend fun upsertTopicItem(
        topicId: String,
        item: TopicItemInput,
    ): TopicUpsertItemResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.upsertItem not supported")
    suspend fun deleteTopicItem(
        topicId: String,
        itemId: String,
    ): TopicDeleteChildResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.deleteItem not supported")
    suspend fun previewTopicChanges(topicId: String, sessionId: String, intent: TopicIntent): TopicContextPreview =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "该主机暂不支持专题变更预览")

    suspend fun composeTopicContext(
        topicId: String,
        intent: TopicIntent? = null,
        includeBrief: Boolean? = null,
        focus: String? = null,
    ): TopicContextPreview =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.composeContext not supported")
    suspend fun extractTopicUpdates(
        topicId: String,
        sessionId: String,
    ): TopicExtractedUpdates =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.extractUpdates not supported")
    suspend fun discoverTopicBriefs(workspace: String? = null): List<DiscoveredTopicBrief> = emptyList()
    suspend fun syncTopicContextToSession(
        topicId: String,
        sessionId: String,
        intent: TopicIntent? = null,
        focus: String? = null,
        clear: Boolean? = null,
    ): TopicSyncToSessionResult =
        throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "topic.syncToSession not supported")
    suspend fun unregisterAttention() {}
    suspend fun disconnect()
}

private val EMPTY_ALERTS: SharedFlow<NotificationAlert> = MutableSharedFlow<NotificationAlert>().asSharedFlow()
private val EmptyAutomationUpdatesFlow: SharedFlow<AutomationUpdatedNotification> =
    MutableSharedFlow<AutomationUpdatedNotification>().asSharedFlow()

private val EmptyAutomationRunUpdatesFlow: SharedFlow<AutomationRunUpdatedNotification> =
    MutableSharedFlow<AutomationRunUpdatedNotification>().asSharedFlow()

/**
 * Process-wide shared Ktor [HttpClient] instances so multi-host concurrent WebSocket connections
 * reuse a single OkHttp / Darwin dispatcher, connection pool, and TLS pinning context instead of
 * allocating N redundant thread pools and SSLContexts.
 */
object SharedHubHttpClients {
    val probeClient: HttpClient by lazy { createHubHttpClient(pinnedOnly = false) }
    val secureClient: HttpClient by lazy { createHubHttpClient(pinnedOnly = true) }
}

class HubRpcClient(
    private val scope: CoroutineScope,
    /** Accepts any certificate (records fingerprints). Never carries the access token. */
    private val probeClient: HttpClient = SharedHubHttpClients.probeClient,
    /** Handshake only succeeds with a pinned Hub certificate. Carries the token & all RPC. */
    private val secureClient: HttpClient = SharedHubHttpClients.secureClient,
) : HubTransport {
    internal var remindersEnabled: Flow<Boolean> = flowOf(false)
    private val oauthVerifiers = mutableMapOf<String, String>()

    // A cancelled reader can finish after its replacement has already sent hub.hello.
    // Keep its waiters local so late EOF/cancellation cannot fail calls on the new socket.
    private class Connection(val session: DefaultClientWebSocketSession) {
        val pending = mutableMapOf<Int, CompletableDeferred<JsonElement?>>()
        var attention: AttentionRegistration? = null
    }

    private var connection: Connection? = null
    private var readerJob: Job? = null
    private var nextId: Int = 1
    private val pendingMutex = Mutex()

    private val _events = MutableSharedFlow<AgentEvent>(
        replay = 0,
        extraBufferCapacity = 2048,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val _sessionUpdates = MutableSharedFlow<SessionMeta>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val sessionUpdates: SharedFlow<SessionMeta> = _sessionUpdates.asSharedFlow()

    private val _automationUpdates = MutableSharedFlow<AutomationUpdatedNotification>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val automationUpdates: SharedFlow<AutomationUpdatedNotification> = _automationUpdates.asSharedFlow()

    private val _automationRunUpdates = MutableSharedFlow<AutomationRunUpdatedNotification>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val automationRunUpdates: SharedFlow<AutomationRunUpdatedNotification> = _automationRunUpdates.asSharedFlow()

    private val _workspaceUpdates = MutableSharedFlow<List<Workspace>>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    private val _topicUpdates = MutableSharedFlow<List<TopicSummary>>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val topicUpdates: SharedFlow<List<TopicSummary>> = _topicUpdates.asSharedFlow()
    override val workspaceUpdates: SharedFlow<List<Workspace>> = _workspaceUpdates.asSharedFlow()

    private val _hubUpdateChanges = MutableSharedFlow<HubUpdateStatus>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val hubUpdateChanges: SharedFlow<HubUpdateStatus> = _hubUpdateChanges.asSharedFlow()

    private val _terminalOutputs = MutableSharedFlow<TerminalOutputNotification>(
        replay = 0,
        extraBufferCapacity = 2048,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val terminalOutputs: SharedFlow<TerminalOutputNotification> = _terminalOutputs.asSharedFlow()

    private val _terminalExits = MutableSharedFlow<TerminalExitedNotification>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val terminalExits: SharedFlow<TerminalExitedNotification> = _terminalExits.asSharedFlow()

    private val _browserUpdates = MutableSharedFlow<BrowserStateResult>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val browserUpdates: SharedFlow<BrowserStateResult> = _browserUpdates.asSharedFlow()

    private val _alerts = MutableSharedFlow<NotificationAlert>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val alerts: SharedFlow<NotificationAlert> = _alerts.asSharedFlow()

    private val _disconnected = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val disconnected: SharedFlow<String> = _disconnected.asSharedFlow()

    override suspend fun discoverIntranetHub(
        candidates: List<String>,
        dynamicCandidates: StateFlow<List<String>>?,
        waitWindowMs: Long,
        preferredHubId: String?,
    ): DiscoveredEndpoint? = coroutineScope {
        // Network handoffs can cancel an in-flight resume. Its Bonjour collector and
        // probes must end with that attempt, even if no endpoint answered yet.
        val winner = CompletableDeferred<DiscoveredEndpoint?>()
        // Prefer endpoints presenting an already-pinned certificate (or a verified same-account
        // Tailscale node); an unpinned responder is only used as fallback and must pass attestation.
        var firstUnpinned: DiscoveredEndpoint? = null
        val requirePinned = HubTrust.pinned().isNotEmpty()
        logRuntimeEvent(
            "DISCOVER",
            "start preferredHubId=${preferredHubId ?: "any"} waitMs=$waitWindowMs candidates=${candidates.size} [${candidates.take(5).joinToString(",") { redactUrlForLog(it) }}]",
        )
        val probedMutex = Mutex()
        val inFlight = mutableSetOf<String>()
        val succeeded = mutableSetOf<String>()
        val jobs = mutableListOf<Job>()

        suspend fun launchProbeIfNew(base: String) {
            val normalized = normalizeHubBaseUrl(base)
            if (normalized.isEmpty()) return
            val shouldStart = probedMutex.withLock {
                if (normalized in inFlight || normalized in succeeded) {
                    false
                } else {
                    inFlight.add(normalized)
                }
            }
            if (!shouldStart) return
            val perProbeTimeoutMs =
                if (normalized.startsWith("https://127.0.0.1:") || normalized.startsWith("https://100.")) 6_500L else 3_800L
            // On iOS lock-screen wake or network handoff, Wi-Fi / utun routes can take ~0.4s-1.2s to come up,
            // causing the initial t=0ms probe to fail immediately. Retry live discovery candidates instead of
            // blacklisting them for the entire waitWindowMs!
            val maxAttempts = if (dynamicCandidates != null && normalized != "https://127.0.0.1:64450") 3 else 1

            val job = launch {
                try {
                    for (attempt in 0 until maxAttempts) {
                        if (winner.isCompleted) break
                        try {
                            val res = withTimeout(perProbeTimeoutMs) {
                                probeClient.get("$normalized/v1/auth/discover")
                            }
                            if (res.status.isSuccess()) {
                                val text = res.bodyAsText()
                                val info = ProtocolJson.decodeFromString(HubDiscoverResult.serializer(), text)
                                val endpoint = DiscoveredEndpoint(
                                    baseUrl = normalized,
                                    // Never trust a server-supplied path (could smuggle userinfo/host)
                                    wsUrl = hubWsUrlOf(normalized),
                                    discover = info.copy(relayUrls = emptyList()),
                                )
                                probedMutex.withLock { succeeded.add(normalized) }
                                val fp = HubTrust.observedFor(normalized)
                                val matchesPreferred = preferredHubId == null || info.hub.id == preferredHubId
                                val trustedOrSameAccount =
                                    !requirePinned || (fp != null && HubTrust.isPinned(fp)) || info.tailscaleSameUser
                                if (matchesPreferred && trustedOrSameAccount) {
                                    winner.complete(endpoint)
                                } else {
                                    probedMutex.withLock {
                                        if (firstUnpinned == null || (preferredHubId != null && info.hub.id == preferredHubId)) {
                                            firstUnpinned = endpoint
                                        }
                                    }
                                }
                                break
                            }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            if (!currentCoroutineContext().isActive) throw ce
                        } catch (_: Throwable) {
                            // transient candidate failure — retry below if attempts remain
                        }
                        if (attempt + 1 < maxAttempts && !winner.isCompleted) {
                            delay(850L)
                        }
                    }
                } finally {
                    probedMutex.withLock { inFlight.remove(normalized) }
                }
            }
            probedMutex.withLock { jobs.add(job) }
        }

        val normalizedFirst = candidates.firstOrNull()?.let { normalizeHubBaseUrl(it) }.orEmpty()
        val preferLoopbackFirst = isDesktopPlatform() &&
            (normalizedFirst.startsWith("https://127.0.0.1:") ||
                normalizedFirst.startsWith("https://localhost:") ||
                normalizedFirst.startsWith("https://[::1]:"))
        if (preferLoopbackFirst) {
            launchProbeIfNew(normalizedFirst)
            withTimeoutOrNull(250L) { winner.await() }
        }
        if (!winner.isCompleted) {
            candidates.forEach { launchProbeIfNew(it) }
        }

        if (dynamicCandidates != null && !winner.isCompleted) {
            launch {
                dynamicCandidates.collect { urls ->
                    for (u in urls) launchProbeIfNew(u)
                }
            }
        }

        if (dynamicCandidates == null) {
            launch {
                val snapshot = probedMutex.withLock { jobs.toList() }
                snapshot.forEach { it.join() }
                if (!winner.isCompleted) winner.complete(probedMutex.withLock { firstUnpinned })
            }
        }

        val result = withTimeoutOrNull(waitWindowMs) {
            winner.await()
        } ?: probedMutex.withLock { firstUnpinned }
        coroutineContext.cancelChildren()
        logRuntimeEvent(
            "DISCOVER",
            if (result != null) {
                "done winner=${redactUrlForLog(result.baseUrl)} hubId=${result.discover.hub.id} hubName=${result.discover.hub.name} oauth=${result.discover.oauthEnabled} tsSameUser=${result.discover.tailscaleSameUser}"
            } else {
                "done winner=null preferredHubId=${preferredHubId ?: "any"}"
            },
        )
        result
    }

    override suspend fun probeDirectEndpoint(
        baseUrl: String,
        timeoutMs: Long,
    ): DiscoveredEndpoint? {
        val normalized = normalizeHubBaseUrl(baseUrl)
        if (normalized.isEmpty()) return null
        return try {
            val res = withTimeout(timeoutMs) {
                probeClient.get("$normalized/v1/auth/discover")
            }
            if (!res.status.isSuccess()) return null
            val info = ProtocolJson.decodeFromString(HubDiscoverResult.serializer(), res.bodyAsText())
            DiscoveredEndpoint(
                baseUrl = normalized,
                wsUrl = hubWsUrlOf(normalized),
                discover = info.copy(relayUrls = emptyList()),
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            if (!currentCoroutineContext().isActive) throw ce
            null
        } catch (_: Throwable) {
            null
        }
    }

    /** Once a Hub is pinned, OAuth also runs only against pinned Hubs (no impostor login pages). */
    private fun oauthClient(): HttpClient = if (HubTrust.pinned().isNotEmpty()) secureClient else probeClient

    // Check the independent login against the Hub without changing the workspace WebSocket.
    // Only a definitive rejection invalidates the saved session. Offline is not signed out.
    override suspend fun checkOAuthSession(baseUrl: String, hubId: String, fingerprint: String, token: String): Boolean {
        val base = normalizeHubBaseUrl(baseUrl)
        check(HubTrust.isPinned(fingerprint) && HubTrust.observedFor(base) == fingerprint)
        return withTimeout(8_000L) {
            val response = secureClient.get("$base/v1/status") { bearerAuth(token) }
            if (response.status.value == 401 || response.status.value == 403) return@withTimeout false
            check(response.status.isSuccess())
            val status = ProtocolJson.decodeFromString(HubStatusResult.serializer(), response.bodyAsText())
            check(status.hub.id == hubId)
            true
        }
    }

    override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult {
        val base = normalizeHubBaseUrl(baseUrl)
        // PKCE-style binding: only this client (holding the verifier) can redeem the login.
        val verifier = HubAttestation.newNonce() + HubAttestation.newNonce()
        val challenge = sha256(verifier.encodeToByteArray()).toHex()
        val res = withTimeout(8_000L) {
            oauthClient().post("$base/v1/auth/oauth/start") {
                setBody(ProtocolJson.encodeToString(OAuthStartRequest.serializer(), OAuthStartRequest(challenge)))
            }
        }
        val body = res.bodyAsText()
        if (!res.status.isSuccess()) {
            error("身份授权初始化失败: $body")
        }
        val result = ProtocolJson.decodeFromString(OAuthStartResult.serializer(), body)
        pendingMutex.withLock {
            if (oauthVerifiers.size > 8) oauthVerifiers.clear()
            oauthVerifiers[result.sid] = verifier
        }
        return result
    }

    override suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse {
        val base = normalizeHubBaseUrl(baseUrl)
        val verifier = pendingMutex.withLock { oauthVerifiers[sid] }
            ?: return OAuthPollResponse(status = "expired")
        val reqJson = ProtocolJson.encodeToString(
            OAuthPollWithVerifier.serializer(),
            OAuthPollWithVerifier(sid, verifier),
        )
        val res = withTimeout(8_000L) {
            oauthClient().post("$base/v1/auth/oauth/poll") {
                setBody(reqJson)
            }
        }
        val parsed = ProtocolJson.decodeFromString(OAuthPollResponse.serializer(), res.bodyAsText())
        if (parsed.status != "pending") pendingMutex.withLock { oauthVerifiers.remove(sid) }
        return parsed
    }

    override suspend fun ensureHubTrusted(baseUrl: String, token: String, expectedFingerprint: String?) {
        val base = normalizeHubBaseUrl(baseUrl)
        val cleanExpected = expectedFingerprint?.trim()?.lowercase()?.takeIf { it.length == 64 }
        val observed = HubTrust.observedFor(base)
        if (cleanExpected != null && observed != null) {
            if (!constantTimeEquals(observed, cleanExpected)) {
                throw HubTrustException("主机证书指纹与已配对记录不匹配，已阻止发送令牌")
            }
            if (HubTrust.isPinned(observed)) return
        }

        val nonce = HubAttestation.newNonce()
        val res = try {
            withTimeout(8_000L) {
                probeClient.post("$base/v1/auth/attest") {
                    setBody(
                        ProtocolJson.encodeToString(
                            AttestRequest.serializer(),
                            AttestRequest(nonce = nonce, kid = HubAttestation.kid(token)),
                        ),
                    )
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            if (!currentCoroutineContext().isActive) throw ce
            throw IllegalStateException("连接主机超时，正在重试身份校验", ce)
        } catch (t: Throwable) {
            throw IllegalStateException("无法连接主机进行身份校验: ${t.message ?: "网络错误"}", t)
        }
        if (res.status.value >= 500) {
            error("主机服务正在重启或暂时不可用 (HTTP ${res.status.value})")
        }
        if (!res.status.isSuccess()) {
            throw HubTrustException("主机身份校验未通过（令牌不被该主机认可），已阻止发送令牌")
        }
        val att = runCatching {
            ProtocolJson.decodeFromString(AttestResponse.serializer(), res.bodyAsText())
        }.getOrNull() ?: throw HubTrustException("主机身份校验响应无效，已阻止发送令牌")
        val seen = HubTrust.observedFor(base)
            ?: cleanExpected?.takeIf { HubTrust.isPinned(it) }
            ?: throw HubTrustException("未获取到主机证书，已阻止发送令牌")
        if (cleanExpected != null && !constantTimeEquals(seen, cleanExpected)) {
            throw HubTrustException("主机证书指纹与已配对记录不匹配，已阻止发送令牌")
        }
        val expectedProof = HubAttestation.proof(token, seen, nonce)
        if (!constantTimeEquals(seen, att.fingerprint.lowercase()) ||
            !constantTimeEquals(expectedProof, att.proof.lowercase())
        ) {
            throw HubTrustException("主机证书与令牌不匹配（可能存在中间人或冒充主机），已阻止发送令牌")
        }
        HubTrust.pin(seen)
    }

    override suspend fun authenticateViaTailscale(
        baseUrl: String,
        deviceName: String,
    ): DirectTokenAuthResult {
        val base = normalizeHubBaseUrl(baseUrl)
        val nonce = HubAttestation.newNonce()
        val res = withTimeout(12_000L) {
            probeClient.post("$base/v1/auth/tailscale") {
                setBody(
                    ProtocolJson.encodeToString(
                        TailscaleHandshakeRequest.serializer(),
                        TailscaleHandshakeRequest(nonce = nonce, deviceName = deviceName),
                    ),
                )
            }
        }
        val body = res.bodyAsText()
        if (!res.status.isSuccess()) {
            throw HubTrustException("Tailscale 同账号握手未通过: $body")
        }
        val auth = ProtocolJson.decodeFromString(DirectTokenAuthResult.serializer(), body)
        val seen = HubTrust.observedFor(base)
            ?: throw HubTrustException("未获取到主机 TLS 证书，已阻止建联")
        val expectedProof = HubAttestation.proof(auth.accessToken, seen, nonce)
        if (!constantTimeEquals(seen, auth.fingerprint.lowercase()) ||
            !constantTimeEquals(expectedProof, auth.proof.lowercase())
        ) {
            throw HubTrustException("主机 TLS 证书校验未通过，已阻止建联")
        }
        HubTrust.pin(seen)
        return auth
    }

    override suspend fun redeemPairingCode(
        baseUrl: String,
        pairCode: String?,
        staticToken: String?,
        expectedFingerprint: String?,
        deviceName: String,
    ): DirectTokenAuthResult {
        val base = normalizeHubBaseUrl(baseUrl)
        val expectedFp = expectedFingerprint?.trim()?.lowercase()?.takeIf { it.length == 64 }
        if (expectedFp != null) {
            if (HubTrust.observedFor(base) == null) {
                withTimeout(5_000L) {
                    probeClient.get("$base/v1/auth/discover")
                }
            }
            val preSeen = HubTrust.observedFor(base)
                ?: throw HubTrustException("未获取到主机 TLS 证书，已阻止配对")
            if (!constantTimeEquals(preSeen, expectedFp)) {
                throw HubTrustException("主机证书指纹与配对二维码不一致，已阻止发送凭证")
            }
        }

        val nonce = HubAttestation.newNonce()
        val res = withTimeout(8_000L) {
            probeClient.post("$base/v1/auth/pair") {
                setBody(
                    ProtocolJson.encodeToString(
                        PairRedeemRequest.serializer(),
                        PairRedeemRequest(
                            nonce = nonce,
                            pairCode = pairCode,
                            token = staticToken,
                            deviceName = deviceName,
                        ),
                    ),
                )
            }
        }
        val body = res.bodyAsText()
        if (!res.status.isSuccess()) {
            throw HubTrustException("配对码已过期或无效，请在主机重新执行 hub pair")
        }
        val auth = ProtocolJson.decodeFromString(DirectTokenAuthResult.serializer(), body)
        val seen = HubTrust.observedFor(base)
            ?: throw HubTrustException("未获取到主机 TLS 证书，已阻止保存凭证")
        if (expectedFp != null && !constantTimeEquals(seen, expectedFp)) {
            throw HubTrustException("主机证书指纹与配对二维码不匹配")
        }
        val expectedProof = HubAttestation.proof(auth.accessToken, seen, nonce)
        if (!constantTimeEquals(seen, auth.fingerprint.lowercase()) ||
            !constantTimeEquals(expectedProof, auth.proof.lowercase())
        ) {
            throw HubTrustException("主机证书证明校验未通过")
        }
        HubTrust.pin(seen)
        return auth
    }

    override suspend fun connectAndHello(
        wsUrl: String,
        token: String,
        platformName: String,
    ): HubHelloResult {
        disconnect()
        val targetWs = hubWsUrlOf(wsUrl)
        logRuntimeEvent("WS", "connecting url=${redactUrlForLog(targetWs)} platform=$platformName")
        val opened = Connection(secureClient.webSocketSession(urlString = targetWs))
        // A late native upgrade from a cancelled attempt must not replace the new reader.
        if (!currentCoroutineContext().isActive) {
            opened.session.cancel()
            currentCoroutineContext().ensureActive()
        }
        connection = opened
        readerJob = scope.launch {
            readLoop(opened)
        }
        val hello = call<HubHelloResult>(
            current = opened,
            method = "hub.hello",
            params = encodeParams(
                HubHelloParams(
                    protocolVersion = PROTOCOL_VERSION,
                    token = token,
                    client = ClientInfo(
                        name = if (isDesktopPlatform()) "lework-desktop" else "lework-mobile",
                        version = Regex("""\d+\.\d+\.\d+""").find(appVersionLabel())?.value ?: "0.7.0",
                        platform = platformName,
                        supportsCodexAutoReview = true,
                        supportsCodexFullAccess = true,
                        supportsEmbeddedPortals = !isDesktopPlatform() && dev.lework.platform.supportsInAppPortalBrowser(),
                    ),
                ),
            ),
        )
        logRuntimeEvent(
            "WS",
            "hello ok url=${redactUrlForLog(targetWs)} hubId=${hello.hub.id} hubName=${hello.hub.name} ver=${hello.hub.version}",
        )
        if (connection === opened && hello.supportsClientAttention()) {
            opened.attention = AttentionRegistration { method, params ->
                // This optional feature must never trigger a reconnect, even if an older Hub
                // returns no result. Bind it to this socket, not a later replacement.
                val ok = call<OkResult>(method, params, timeoutMs = 2_000L, current = opened, optional = true).ok
                check(ok) { "Attention registration unavailable" }
            }.also { it.start(scope) { observeAttentionEndpoint(remindersEnabled, hello.capabilities) } }
        }
        return hello
    }

    override suspend fun fetchStatus(): HubStatusResult = call("hub.status")

    override suspend fun listWorkspaces(): List<Workspace> =
        call<WorkspaceListResult>("workspace.list").workspaces

    override suspend fun addWorkspace(path: String): WorkspaceAddResult =
        call("workspace.add", encodeParams(WorkspaceAddParams(path = path)))

    override suspend fun removeWorkspace(path: String): List<Workspace> =
        call<WorkspaceListResult>("workspace.remove", encodeParams(WorkspaceRemoveParams(path = path))).workspaces

    override suspend fun browseHostDirectories(path: String?): HostDirBrowseResult =
        call("host.browseDirs", encodeParams(HostDirBrowseParams(path = path)))

    override suspend fun createHostDirectory(parentPath: String, name: String): HostDirBrowseResult =
        call("host.createDir", encodeParams(FsMkdirParams(parentPath = parentPath, name = name)))

    override suspend fun searchWorkspaceFiles(
        path: String,
        query: String?,
        limit: Int,
    ): WorkspaceFilesResult =
        call(
            "workspace.files",
            encodeParams(WorkspaceFilesParams(path = path, query = query, limit = limit)),
        )

    override suspend fun listDirectory(path: String): FsListResult =
        call("fs.list", encodeParams(FsListParams(path = path)))

    override suspend fun readFile(path: String): FsReadResult =
        call("fs.read", encodeParams(FsReadParams(path = path, imagePreview = true)))

    override suspend fun readImageThumbnail(path: String): FsReadResult =
        call("fs.read", encodeParams(FsReadParams(path = path, imageThumbnail = true)))

    override suspend fun createDirectory(path: String, name: String): FsMkdirResult =
        call("fs.mkdir", encodeParams(FsMkdirParams(parentPath = path, name = name)))

    override suspend fun upsertProfile(profile: ProfileInfo): List<ProfileInfo> =
        call<ProfileListResult>("profile.upsert", encodeParams(ProfileUpsertParams(profile))).profiles

    override suspend fun listSessions(engineId: String?): List<SessionMeta> =
        call<SessionListResult>("session.list", encodeParams(SessionListParams(engineId))).sessions

    override suspend fun createSession(
        engineId: String,
        cwd: String,
        workspaces: List<String>?,
        useWorktree: Boolean?,
        worktreeBranch: String?,
        title: String?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta =
        call<SessionCreateResult>(
            "session.create",
            encodeParams(
                SessionCreateParams(
                    engineId = engineId,
                    cwd = cwd,
                    workspaces = workspaces,
                    useWorktree = useWorktree,
                    worktreeBranch = worktreeBranch,
                    title = title,
                    providerId = providerId,
                    modelId = modelId,
                    reasoningEffort = reasoningEffort,
                    mode = mode,
                ),
            ),
        ).session

    override suspend fun createSessionInTopic(
        engineId: String,
        cwd: String,
        topicId: String,
        topicRole: TopicRole?,
        topicIntent: TopicIntent?,
        skipTopicContext: Boolean?,
        workspaces: List<String>?,
        useWorktree: Boolean?,
        worktreeBranch: String?,
        title: String?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta =
        call<SessionCreateResult>(
            "session.create",
            encodeParams(
                SessionCreateParams(
                    engineId = engineId,
                    cwd = cwd,
                    workspaces = workspaces,
                    useWorktree = useWorktree,
                    worktreeBranch = worktreeBranch,
                    title = title,
                    providerId = providerId,
                    modelId = modelId,
                    reasoningEffort = reasoningEffort,
                    mode = mode,
                    topicId = topicId,
                    topicRole = topicRole,
                    topicIntent = topicIntent,
                    skipTopicContext = skipTopicContext,
                ),
            ),
        ).session

    override suspend fun sendPrompt(
        sessionId: String,
        text: String,
        images: List<PromptImageAttachment>?,
        files: List<PromptFileAttachment>?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
        engineId: String?,
    ): String = sendPromptWithGrants(
        sessionId = sessionId,
        text = text,
        images = images,
        files = files,
        providerId = providerId,
        modelId = modelId,
        reasoningEffort = reasoningEffort,
        mode = mode,
        engineId = engineId,
    )

    override suspend fun sendPromptWithGrants(
        sessionId: String,
        text: String,
        images: List<PromptImageAttachment>?,
        files: List<PromptFileAttachment>?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
        engineId: String?,
        grants: List<String>?,
        grantSelections: Map<String, List<String>>?,
    ): String =
        call<SessionPromptResult>(
            if (engineId == null) "session.prompt" else "session.handoffPrompt",
            encodeParams(
                SessionPromptParams(
                    sessionId = sessionId,
                    engineId = engineId,
                    text = text,
                    images = images,
                    files = files,
                    providerId = providerId,
                    modelId = modelId,
                    reasoningEffort = reasoningEffort,
                    mode = mode,
                    grants = grants,
                    grantSelections = grantSelections,
                ),
            ),
        ).turnId

    override suspend fun sendPromptWithTopic(params: SessionPromptParams): String =
        call<SessionPromptResult>(
            if (params.engineId == null) "session.prompt" else "session.handoffPrompt",
            encodeParams(params),
        ).turnId

    override suspend fun answerQuestion(sessionId: String, messageId: String, text: String) {
        call<SessionPromptResult>(
            "session.prompt",
            encodeParams(SessionPromptParams(sessionId = sessionId, text = text, answerTo = messageId)),
            timeoutMs = 35_000L,
        )
    }

    override suspend fun cancelSession(sessionId: String) {
        call<OkResult>("session.cancel", encodeParams(SessionCancelParams(sessionId = sessionId)))
    }

    override suspend fun stopSubagent(sessionId: String, subagentId: String, stopToken: String) {
        val result = call<OkResult>("session.stopSubagent", encodeParams(SessionStopSubagentParams(sessionId, subagentId, stopToken)))
        check(result.ok) { "未确认子任务已停止。" }
    }

    override suspend fun cancelQueuedPrompt(
        sessionId: String,
        index: Int?,
        all: Boolean,
    ): SessionCancelQueuedResult =
        call(
            "session.cancelQueued",
            encodeParams(
                SessionCancelQueuedParams(
                    sessionId = sessionId,
                    index = if (all) null else index,
                    all = if (all) true else null,
                ),
            ),
        )

    override suspend fun editQueuedPrompt(
        sessionId: String,
        index: Int,
        text: String,
        expectedText: String?,
    ): SessionEditQueuedResult =
        call(
            "session.editQueued",
            encodeParams(
                SessionEditQueuedParams(
                    sessionId = sessionId,
                    index = index,
                    text = text,
                    expectedText = expectedText,
                ),
            ),
        )

    override suspend fun sendQueuedPromptNow(
        sessionId: String,
        index: Int,
        expectedText: String?,
    ): SessionSendQueuedNowResult =
        call(
            "session.sendQueuedNow",
            encodeParams(
                SessionSendQueuedNowParams(
                    sessionId = sessionId,
                    index = index,
                    expectedText = expectedText,
                ),
            ),
        )

    override suspend fun setSessionModel(
        sessionId: String,
        modelId: String,
        providerId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta =
        call<SessionCreateResult>(
            "session.setModel",
            encodeParams(
                SessionSetModelParams(
                    sessionId = sessionId,
                    providerId = providerId,
                    modelId = modelId,
                    reasoningEffort = reasoningEffort,
                    mode = mode,
                ),
            ),
        ).session

    override suspend fun setSessionMode(sessionId: String, mode: SessionMode): SessionMeta =
        call<SessionCreateResult>(
            "session.setMode",
            encodeParams(SessionSetModeParams(sessionId = sessionId, mode = mode)),
        ).session

    override suspend fun setSessionEffort(sessionId: String, reasoningEffort: ReasoningEffort): SessionMeta =
        call<SessionCreateResult>(
            "session.setEffort",
            encodeParams(SessionSetEffortParams(sessionId = sessionId, reasoningEffort = reasoningEffort)),
        ).session

    override suspend fun compactSession(sessionId: String, instructions: String?): Boolean =
        call<OkResult>(
            "session.compact",
            encodeParams(SessionCompactParams(sessionId = sessionId, instructions = instructions)),
        ).ok

    override suspend fun previewForkSession(
        sessionId: String,
        focus: String?,
    ): SessionForkPreviewResult =
        call<SessionForkPreviewResult>(
            "session.forkPreview",
            encodeParams(SessionForkPreviewParams(sessionId = sessionId, focus = focus)),
        )

    override suspend fun forkSession(sessionId: String, title: String?): SessionMeta =
        forkSession(SessionForkParams(sessionId = sessionId, title = title)).session

    override suspend fun listForkPoints(sessionId: String): List<String> =
        call<SessionForkPointsResult>("session.forkPoints", encodeParams(SessionForkParams(sessionId)), timeoutMs = 45_000L).messageIds

    override suspend fun forkSession(params: SessionForkParams): SessionForkResult =
        if (params.beforeMessageId == null) call("session.fork", encodeParams(params))
        else call("session.forkAt", encodeParams(params), timeoutMs = 150_000L)

    override suspend fun listProviders(): ProviderListResult =
        call("provider.list")

    override suspend fun upsertProvider(input: ProviderConfigInput): ProviderUpsertResult =
        call(
            "provider.upsert",
            encodeParams(ProviderUpsertParams(provider = input)),
        )

    override suspend fun removeProvider(providerId: String): ProviderListResult =
        call(
            "provider.remove",
            encodeParams(ProviderRemoveParams(providerId = providerId)),
        )

    override suspend fun probeProvider(
        providerId: String?,
        provider: ProviderConfigInput?,
    ): ProviderProbeResult =
        call(
            "provider.probe",
            encodeParams(ProviderProbeParams(providerId = providerId, provider = provider)),
        )

    override suspend fun renameSession(sessionId: String, title: String): SessionMeta =
        call<SessionCreateResult>(
            "session.rename",
            encodeParams(SessionRenameParams(sessionId = sessionId, title = title)),
        ).session

    override suspend fun setSessionWorkspace(sessionId: String, cwd: String): SessionSetWorkspaceResult =
        call(
            "session.setWorkspace",
            encodeParams(SessionSetWorkspaceParams(sessionId = sessionId, cwd = cwd)),
        )

    override suspend fun regenerateSessionTitle(sessionId: String): SessionMeta =
        call<SessionCreateResult>(
            "session.regenerateTitle",
            encodeParams(SessionRegenerateTitleParams(sessionId = sessionId)),
        ).session

    override suspend fun archiveSession(sessionId: String, archived: Boolean): SessionMeta =
        call<SessionCreateResult>(
            "session.archive",
            encodeParams(SessionArchiveParams(sessionId = sessionId, archived = archived)),
        ).session

    override suspend fun listArtifacts(sessionId: String): List<ArtifactInfo> =
        call<ArtifactListResult>(
            "artifact.list",
            encodeParams(ArtifactListParams(sessionId = sessionId)),
        ).artifacts

    override suspend fun readArtifact(sessionId: String, artifactId: String): ArtifactContentResult =
        call(
            "artifact.read",
            encodeParams(ArtifactReadParams(sessionId = sessionId, artifactId = artifactId)),
        )

    override suspend fun previewShare(params: SharePreviewParams): SharePreview =
        call("share.preview", encodeParams(params), optional = true)

    override suspend fun createShare(params: ShareCreateParams): ShareCreated =
        call("share.create", encodeParams(params), optional = true)

    override suspend fun readShare(ref: ShareRef): SharedConversation =
        call("share.read", encodeParams(ref), optional = true)

    override suspend fun revokeShare(ref: ShareRef) {
        call<OkResult>("share.revoke", encodeParams(ref), optional = true)
    }

    override suspend fun searchSessions(params: SessionSearchParams): SessionSearchResult =
        call(
            "session.search",
            encodeParams(params),
        )

    override suspend fun subscribeSession(
        sessionId: String,
        afterSeq: Int,
        beforeSeq: Int?,
        aroundSeq: Int?,
        limit: Int?,
    ): StreamSubscribeResult =
        call(
            "stream.subscribe",
            encodeParams(
                StreamSubscribeParams(
                    sessionId = sessionId,
                    afterSeq = afterSeq,
                    beforeSeq = beforeSeq,
                    aroundSeq = aroundSeq,
                    limit = limit,
                ),
            ),
        )

    override suspend fun unsubscribeSession(sessionId: String) {
        call<OkResult>(
            "stream.unsubscribe",
            encodeParams(SessionCancelParams(sessionId = sessionId)),
        )
    }

    override suspend fun respondApproval(
        sessionId: String,
        requestId: String,
        optionId: String?,
        customInput: String?,
        optionIds: List<String>?,
    ) {
        call<OkResult>(
            "approval.respond",
            encodeParams(
                ApprovalRespondParams(
                    sessionId = sessionId,
                    requestId = requestId,
                    optionId = optionId,
                    optionIds = optionIds?.takeIf { it.isNotEmpty() },
                    customInput = customInput?.takeIf { it.isNotBlank() },
                ),
            ),
        )
    }

    override suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo> =
        call<CheckpointListResult>(
            "checkpoint.list",
            encodeParams(CheckpointListParams(sessionId = sessionId)),
        ).checkpoints

    override suspend fun createCheckpoint(sessionId: String, label: String?): CheckpointInfo =
        call<CheckpointCreateResult>(
            "checkpoint.create",
            encodeParams(CheckpointCreateParams(sessionId = sessionId, label = label)),
        ).checkpoint

    override suspend fun restoreCheckpoint(sessionId: String, checkpointId: String) {
        call<OkResult>(
            "checkpoint.restore",
            encodeParams(CheckpointRestoreParams(sessionId = sessionId, checkpointId = checkpointId)),
        )
    }

    override suspend fun fetchUsageSummary(
        days: Int,
        engineId: String?,
        forceRefresh: Boolean,
    ): UsageSummaryResult =
        call(
            "usage.summary",
            encodeParams(
                UsageSummaryParams(
                    days = days,
                    engineId = engineId,
                    forceRefresh = if (forceRefresh) true else null,
                ),
            ),
        )

    override suspend fun fetchUsageQuota(forceRefresh: Boolean): UsageQuotaResult =
        if (forceRefresh) {
            call("usage.quota", encodeParams(UsageQuotaParams(forceRefresh = true)))
        } else {
            call("usage.quota")
        }

    override suspend fun fetchSessionUsage(sessionId: String): SessionUsageResult =
        call(
            "usage.session",
            encodeParams(UsageSessionParams(sessionId = sessionId)),
        )

    override suspend fun fetchProxyUsage(): ProxyUsageResult =
        call("usage.proxy")

    override suspend fun fetchGitStatus(path: String): GitStatusResult =
        call(
            "git.status",
            encodeParams(GitStatusParams(path = path)),
        )

    override suspend fun fetchGitDiff(
        path: String,
        filePath: String?,
        baseCommitSha: String?,
    ): GitDiffResult =
        call(
            "git.diff",
            encodeParams(GitDiffParams(path = path, filePath = filePath, baseCommitSha = baseCommitSha)),
        )

    override suspend fun stageGitFiles(
        path: String,
        filePath: String?,
        all: Boolean?,
    ): GitMutationStatusResult =
        call(
            "git.stage",
            encodeParams(GitStageParams(path = path, filePath = filePath, all = all)),
        )

    override suspend fun unstageGitFiles(
        path: String,
        filePath: String?,
        all: Boolean?,
    ): GitMutationStatusResult =
        call(
            "git.unstage",
            encodeParams(GitUnstageParams(path = path, filePath = filePath, all = all)),
        )

    override suspend fun discardGitFile(
        path: String,
        filePath: String,
    ): GitMutationStatusResult =
        call(
            "git.discard",
            encodeParams(GitDiscardParams(path = path, filePath = filePath)),
        )

    override suspend fun commitGitChanges(
        path: String,
        message: String,
        stageAll: Boolean?,
    ): GitCommitResult =
        call(
            "git.commit",
            encodeParams(GitCommitParams(path = path, message = message, stageAll = stageAll)),
            timeoutMs = 30_000L,
        )

    override suspend fun pushGitBranch(
        path: String,
        setUpstream: Boolean?,
    ): GitPushResult =
        call(
            "git.push",
            encodeParams(GitPushParams(path = path, setUpstream = setUpstream)),
            timeoutMs = 45_000L,
        )

    override suspend fun createPullRequest(
        path: String,
        title: String,
        body: String?,
        base: String?,
        draft: Boolean?,
    ): GitCreatePrResult =
        call(
            "git.createPr",
            encodeParams(
                GitCreatePrParams(
                    path = path,
                    title = title,
                    body = body,
                    base = base,
                    draft = draft,
                ),
            ),
            timeoutMs = 45_000L,
        )

    override suspend fun applySessionWorktree(
        sessionId: String,
        mode: GitApplyWorktreeMode?,
    ): GitApplyWorktreeResult =
        call(
            "git.applyWorktree",
            encodeParams(GitApplyWorktreeParams(sessionId = sessionId, mode = mode)),
            timeoutMs = 35_000L,
        )

    override suspend fun fetchGitHubPrList(
        path: String,
        state: GitHubPrListStateFilter?,
        limit: Int?,
    ): GitHubPrListResult =
        call(
            "github.prList",
            encodeParams(GitHubPrListParams(path = path, state = state, limit = limit)),
            timeoutMs = 25_000L,
        )

    override suspend fun fetchGitHubPrDetail(
        path: String,
        number: Int?,
    ): GitHubPrDetailResult =
        call(
            "github.prDetail",
            encodeParams(GitHubPrDetailParams(path = path, number = number)),
            timeoutMs = 25_000L,
        )

    override suspend fun fetchGitHubPrDiff(
        path: String,
        number: Int,
        filePath: String?,
    ): GitHubPrDiffResult =
        call(
            "github.prDiff",
            encodeParams(GitHubPrDiffParams(path = path, number = number, filePath = filePath)),
            timeoutMs = 30_000L,
        )

    override suspend fun fetchGitHubCheckLog(
        path: String,
        runId: String,
        jobId: String?,
    ): GitHubCheckLogResult =
        call(
            "github.checkLog",
            encodeParams(GitHubCheckLogParams(path = path, runId = runId, jobId = jobId)),
            timeoutMs = 30_000L,
        )

    override suspend fun rerunGitHubFailedJobs(
        path: String,
        runId: String,
    ): GitHubActionResult =
        call(
            "github.rerunFailed",
            encodeParams(GitHubRerunFailedParams(path = path, runId = runId)),
            timeoutMs = 25_000L,
        )

    override suspend fun submitGitHubPrReview(
        path: String,
        number: Int,
        event: GitHubReviewEvent,
        body: String?,
        comments: List<GitHubInlineReviewCommentInput>?,
    ): GitHubActionResult =
        call(
            "github.prReviewSubmit",
            encodeParams(
                GitHubPrReviewSubmitParams(
                    path = path,
                    number = number,
                    event = event,
                    body = body,
                    comments = comments,
                ),
            ),
            timeoutMs = 25_000L,
        )

    override suspend fun replyGitHubReviewThread(
        path: String,
        threadId: String,
        body: String,
    ): GitHubActionResult =
        call(
            "github.prThreadReply",
            encodeParams(GitHubPrThreadReplyParams(path = path, threadId = threadId, body = body)),
            timeoutMs = 20_000L,
        )

    override suspend fun setGitHubReviewThreadResolved(
        path: String,
        threadId: String,
        resolved: Boolean,
    ): GitHubActionResult =
        call(
            "github.prThreadResolve",
            encodeParams(GitHubPrThreadResolveParams(path = path, threadId = threadId, resolved = resolved)),
            timeoutMs = 20_000L,
        )

    override suspend fun mergeGitHubPr(
        path: String,
        number: Int,
        method: GitHubMergeMethod?,
        deleteBranch: Boolean?,
        auto: Boolean?,
    ): GitHubActionResult =
        call(
            "github.prMerge",
            encodeParams(
                GitHubPrMergeParams(
                    path = path,
                    number = number,
                    method = method,
                    deleteBranch = deleteBranch,
                    auto = auto,
                ),
            ),
            timeoutMs = 30_000L,
        )

    override suspend fun listAutomations(): AutomationListResult =
        call("automation.list")

    override suspend fun upsertAutomation(input: AutomationInput): AutomationUpsertResult =
        call(
            "automation.upsert",
            encodeParams(AutomationUpsertParams(automation = input)),
        )

    override suspend fun deleteAutomation(automationId: String): AutomationDeleteResult =
        call(
            "automation.delete",
            encodeParams(AutomationDeleteParams(automationId = automationId)),
        )

    override suspend fun toggleAutomation(
        automationId: String,
        enabled: Boolean,
    ): AutomationToggleResult =
        call(
            "automation.toggle",
            encodeParams(AutomationToggleParams(automationId = automationId, enabled = enabled)),
        )

    override suspend fun runAutomationNow(automationId: String): AutomationRunResult =
        call(
            "automation.runNow",
            encodeParams(AutomationRunNowParams(automationId = automationId)),
            timeoutMs = 35_000L,
        )

    override suspend fun cancelAutomationRun(runId: String): AutomationRunResult =
        call(
            "automation.cancelRun",
            encodeParams(AutomationCancelRunParams(runId = runId)),
        )

    override suspend fun listAutomationRuns(
        automationId: String?,
        onlyInbox: Boolean?,
        limit: Int?,
    ): AutomationRunsResult =
        call(
            "automation.runs",
            encodeParams(
                AutomationRunsParams(
                    automationId = automationId,
                    onlyInbox = onlyInbox,
                    limit = limit,
                ),
            ),
        )

    override suspend fun fetchNotificationConfig(): NotificationConfigSnapshot =
        call("notification.getConfig")

    override suspend fun updateNotificationSettings(
        patch: NotificationSettingsPatch,
    ): NotificationConfigSnapshot =
        call("notification.updateSettings", encodeParams(patch))

    override suspend fun upsertNotificationChannel(
        input: NotificationChannelInput,
    ): NotificationUpsertChannelResult =
        call("notification.upsertChannel", encodeParams(NotificationUpsertChannelParams(channel = input)))

    override suspend fun removeNotificationChannel(channelId: String): NotificationConfigSnapshot =
        call("notification.removeChannel", encodeParams(NotificationRemoveChannelParams(channelId = channelId)))

    override suspend fun sendNotificationTest(
        channelId: String?,
        includeClientPush: Boolean?,
    ): NotificationTestResult =
        call(
            "notification.test",
            encodeParams(
                NotificationTestParams(
                    channelId = channelId,
                    includeClientPush = includeClientPush,
                ),
            ),
        )

    override suspend fun markAutomationRunReviewed(
        runId: String?,
        all: Boolean?,
    ): AutomationMarkReviewedResult =
        call(
            "automation.markReviewed",
            encodeParams(AutomationMarkReviewedParams(runId = runId, all = all)),
        )

    override suspend fun fetchHubUpdateStatus(): HubUpdateStatus =
        call("hub.update.status")

    override suspend fun checkHubUpdate(force: Boolean): HubUpdateStatus =
        call(
            "hub.update.check",
            encodeParams(HubUpdateCheckParams(force = force)),
            timeoutMs = 30_000L,
        )

    override suspend fun applyHubUpdate(
        mode: HubUpdateApplyMode,
        forceWhenBusy: Boolean,
    ): HubUpdateStatus =
        call(
            "hub.update.apply",
            encodeParams(HubUpdateApplyParams(mode = mode, forceWhenBusy = forceWhenBusy)),
            timeoutMs = 30_000L,
        )

    override suspend fun cancelHubUpdate(): HubUpdateStatus =
        call("hub.update.cancel")

    override suspend fun configureHubUpdate(autoUpdateOnIdle: Boolean): HubUpdateStatus =
        call(
            "hub.update.configure",
            encodeParams(HubUpdateConfigureParams(autoUpdateOnIdle = autoUpdateOnIdle)),
        )

    override suspend fun openTerminal(params: TerminalOpenParams): TerminalOpenResult =
        call(
            "terminal.open",
            encodeParams(params),
        )

    override suspend fun listTerminals(sessionId: String?): List<TerminalSessionInfo> =
        call<TerminalListResult>(
            "terminal.list",
            encodeParams(TerminalListParams(sessionId = sessionId)),
        ).terminals

    override suspend fun writeTerminal(terminalId: String, data: String, isBase64: Boolean) {
        call<OkResult>(
            "terminal.write",
            encodeParams(
                TerminalWriteParams(
                    terminalId = terminalId,
                    data = data,
                    isBase64 = if (isBase64) true else null,
                ),
            ),
        )
    }

    override suspend fun resizeTerminal(terminalId: String, cols: Int, rows: Int) {
        call<OkResult>(
            "terminal.resize",
            encodeParams(TerminalResizeParams(terminalId = terminalId, cols = cols, rows = rows)),
        )
    }

    override suspend fun listPortals(refreshHealth: Boolean): List<PortalItem> =
        call<PortalListResult>(
            "portal.list",
            encodeParams(PortalListParams(refreshHealth = if (refreshHealth) true else null)),
        ).portals

    override suspend fun invokeQuickAction(
        actionId: String,
        values: Map<String, String>,
        timeoutMs: Long,
    ): QuickActionInvokeResult =
        call(
            "plugin.invokeAction",
            encodeParams(QuickActionInvokeParams(actionId = actionId, values = values)),
            timeoutMs = timeoutMs.coerceIn(MIN_QUICK_ACTION_TIMEOUT_MS, MAX_QUICK_ACTION_TIMEOUT_MS),
        )

    override suspend fun closeTerminal(terminalId: String) {
        call<OkResult>(
            "terminal.close",
            encodeParams(TerminalCloseParams(terminalId = terminalId)),
        )
    }

    override suspend fun listBrowser(forceRefresh: Boolean): BrowserStateResult =
        call(
            "browser.list",
            encodeParams(BrowserListParams(forceRefresh = if (forceRefresh) true else null)),
        )

    override suspend fun selectBrowser(enabled: Boolean, providerId: String?): BrowserStateResult =
        call(
            "browser.select",
            encodeParams(BrowserSelectParams(enabled = enabled, providerId = providerId)),
        )

    override suspend fun upsertCustomBrowser(input: BrowserCustomProviderInput): BrowserUpsertCustomResult =
        call(
            "browser.upsertCustom",
            encodeParams(BrowserUpsertCustomParams(provider = input)),
        )

    override suspend fun removeCustomBrowser(providerId: String): BrowserStateResult =
        call(
            "browser.removeCustom",
            encodeParams(BrowserRemoveCustomParams(providerId = providerId)),
        )

    override suspend fun listTopics(
        workspace: String?,
        includeArchived: Boolean,
    ): List<TopicSummary> =
        call<TopicListResult>(
            "topic.list",
            encodeParams(
                TopicListParams(
                    workspace = workspace,
                    includeArchived = if (includeArchived) true else null,
                ),
            ),
        ).topics

    override suspend fun getTopic(topicId: String): TopicDetail =
        call<TopicGetResult>(
            "topic.get",
            encodeParams(TopicGetParams(topicId = topicId)),
        ).topic

    override suspend fun createTopic(params: TopicCreateParams): TopicMutationResult =
        call("topic.create", encodeParams(params))

    override suspend fun updateTopic(params: TopicUpdateParams): TopicMutationResult =
        call("topic.update", encodeParams(params))

    override suspend fun deleteTopic(topicId: String): TopicDeleteResult =
        call("topic.delete", encodeParams(TopicDeleteParams(topicId = topicId)))

    override suspend fun bindSessionToTopic(
        sessionId: String,
        topicId: String?,
        role: TopicRole?,
        clearRole: Boolean?,
    ): TopicBindSessionResult =
        call(
            "topic.bindSession",
            encodeParams(
                TopicBindSessionParams(
                    sessionId = sessionId,
                    topicId = topicId,
                    role = role,
                    clearRole = clearRole,
                ),
            ),
        )

    override suspend fun upsertTopicDecision(
        topicId: String,
        decision: TopicDecisionInput,
    ): TopicUpsertDecisionResult =
        call(
            "topic.upsertDecision",
            encodeParams(TopicUpsertDecisionParams(topicId = topicId, decision = decision)),
        )

    override suspend fun deleteTopicDecision(
        topicId: String,
        decisionId: String,
    ): TopicDeleteChildResult =
        call(
            "topic.deleteDecision",
            encodeParams(TopicDeleteDecisionParams(topicId = topicId, decisionId = decisionId)),
        )

    override suspend fun upsertTopicItem(
        topicId: String,
        item: TopicItemInput,
    ): TopicUpsertItemResult =
        call(
            "topic.upsertItem",
            encodeParams(TopicUpsertItemParams(topicId = topicId, item = item)),
        )

    override suspend fun deleteTopicItem(
        topicId: String,
        itemId: String,
    ): TopicDeleteChildResult =
        call(
            "topic.deleteItem",
            encodeParams(TopicDeleteItemParams(topicId = topicId, itemId = itemId)),
        )

    override suspend fun previewTopicChanges(topicId: String, sessionId: String, intent: TopicIntent): TopicContextPreview =
        call(
            "topic.composeContext",
            encodeParams(TopicComposeContextParams(topicId = topicId, sessionId = sessionId, intent = intent)),
        )

    override suspend fun composeTopicContext(
        topicId: String,
        intent: TopicIntent?,
        includeBrief: Boolean?,
        focus: String?,
    ): TopicContextPreview =
        call(
            "topic.composeContext",
            encodeParams(
                TopicComposeContextParams(
                    topicId = topicId,
                    intent = intent,
                    includeBrief = includeBrief,
                    focus = focus,
                ),
            ),
        )

    override suspend fun extractTopicUpdates(
        topicId: String,
        sessionId: String,
    ): TopicExtractedUpdates =
        call(
            "topic.extractUpdates",
            encodeParams(TopicExtractUpdatesParams(topicId = topicId, sessionId = sessionId)),
        )

    override suspend fun discoverTopicBriefs(workspace: String?): List<DiscoveredTopicBrief> =
        call<TopicDiscoverBriefsResult>(
            "topic.discoverBriefs",
            encodeParams(TopicDiscoverBriefsParams(workspace = workspace)),
        ).briefs

    override suspend fun syncTopicContextToSession(
        topicId: String,
        sessionId: String,
        intent: TopicIntent?,
        focus: String?,
        clear: Boolean?,
    ): TopicSyncToSessionResult =
        call(
            "topic.syncToSession",
            encodeParams(
                TopicSyncToSessionParams(
                    topicId = topicId,
                    sessionId = sessionId,
                    intent = intent,
                    focus = focus,
                    clear = clear,
                ),
            ),
        )

    override suspend fun unregisterAttention() {
        val current = connection ?: return
        val registration = current.attention ?: return
        current.attention = null
        runCatching { registration.userDisconnected() }
    }

    override suspend fun disconnect() {
        val old = connection
        connection = null
        readerJob?.cancel()
        readerJob = null
        if (old != null) {
            logRuntimeEvent("WS", "disconnect requested (closing active socket)")
            old.failPending("Disconnected")
            old.closeSocket()
        }
    }

    private suspend fun Connection.closeSocket() {
        // An unreachable peer may have a full outgoing channel, including for the close frame.
        runCatching { withTimeout(500L) { session.close() } }.onFailure { session.cancel() }
    }

    private suspend inline fun <reified R> call(
        method: String,
        params: JsonElement? = null,
        timeoutMs: Long = 20_000L,
        current: Connection = connection ?: error("Not connected to Hub"),
        optional: Boolean = false,
    ): R {
        val deferred = CompletableDeferred<JsonElement?>()
        val id = pendingMutex.withLock {
            val allocated = nextId++
            current.pending[allocated] = deferred
            allocated
        }
        val payload = encodeRpcRequest(id = id, method = method, params = params)
        val resultElem = try {
            withTimeout(timeoutMs) {
                current.session.send(Frame.Text(payload))
                deferred.await()
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            // Ktor's WebSocket channels throw `CancellationException("Channel was cancelled")` when the
            // underlying socket closes even while the caller coroutine is still active.
            if (!currentCoroutineContext().isActive) {
                pendingMutex.withLock { current.pending.remove(id) }
                throw ce
            }
            handleCallTransportFailure(current, id, method, ce, optional)
        } catch (e: RpcCallException) {
            pendingMutex.withLock { current.pending.remove(id) }
            if (!optional) logRuntimeEvent("RPC", "error method=$method code=${e.code} msg=${e.message}")
            throw e
        } catch (t: Throwable) {
            handleCallTransportFailure(current, id, method, t, optional)
        }
        // Decode outside the transport-failure block so a response schema mismatch or parse error
        // NEVER kills a healthy WebSocket or triggers a reconnect storm.
        return try {
            decodeResult(resultElem)
        } catch (t: Throwable) {
            logRuntimeEvent(
                "RPC",
                "decode error method=$method err=${t::class.simpleName}:${t.message} (socket preserved)",
            )
            throw t
        }
    }

    private suspend fun handleCallTransportFailure(
        current: Connection,
        id: Int,
        method: String,
        t: Throwable,
        optional: Boolean,
    ): Nothing {
        pendingMutex.withLock { current.pending.remove(id) }
        // Let the reader report actual socket loss; an optional feature timeout alone isn't evidence.
        if (optional) throw IllegalStateException("Optional RPC unavailable: $method", t)
        if (connection === current) {
            logRuntimeEvent(
                "WS",
                "transport error method=$method err=${t::class.simpleName}:${t.message}; closing socket",
            )
            connection = null
            _disconnected.tryEmit(t.message ?: "Connection interrupted")
            current.failPending("Connection interrupted")
            current.closeSocket()
            throw IllegalStateException("连接已中断，正在自动重连", t)
        }
        throw t
    }

    private suspend fun readLoop(current: Connection) {
        try {
            for (frame in current.session.incoming) {
                if (connection !== current) return
                if (frame is Frame.Text) {
                    val decoded = decodeIncomingRpcFrame(frame.readText())
                    when (decoded) {
                        is IncomingRpcFrame.Response -> {
                            val waiter = pendingMutex.withLock { current.pending.remove(decoded.id) }
                            if (waiter != null) {
                                if (decoded.error != null) {
                                    waiter.completeExceptionally(
                                        RpcCallException(decoded.error.code, decoded.error.message),
                                    )
                                } else {
                                    waiter.complete(decoded.result)
                                }
                            }
                        }
                        is IncomingRpcFrame.EventNotification -> {
                            _events.tryEmit(decoded.event)
                        }
                        is IncomingRpcFrame.SessionNotification -> {
                            _sessionUpdates.tryEmit(decoded.session)
                        }
                        is IncomingRpcFrame.AutomationUpdated -> {
                            _automationUpdates.tryEmit(decoded.notification)
                        }
                        is IncomingRpcFrame.AutomationRunUpdated -> {
                            _automationRunUpdates.tryEmit(decoded.notification)
                        }
                        is IncomingRpcFrame.WorkspacesNotification -> {
                            _workspaceUpdates.tryEmit(decoded.workspaces)
                        }
                        is IncomingRpcFrame.HubUpdateChanged -> {
                            _hubUpdateChanges.tryEmit(decoded.status)
                        }
                        is IncomingRpcFrame.TerminalOutput -> {
                            _terminalOutputs.tryEmit(decoded.notification)
                        }
                        is IncomingRpcFrame.TerminalExited -> {
                            _terminalExits.tryEmit(decoded.notification)
                        }
                        is IncomingRpcFrame.BrowserUpdated -> {
                            _browserUpdates.tryEmit(decoded.state)
                        }
                        is IncomingRpcFrame.AlertNotification -> {
                            _alerts.tryEmit(decoded.alert)
                        }
                        is IncomingRpcFrame.TopicsUpdated -> {
                            _topicUpdates.tryEmit(decoded.topics)
                        }
                        IncomingRpcFrame.Unknown -> Unit
                    }
                }
            }
            current.failPending("Connection closed by Hub")
            if (connection === current) {
                logRuntimeEvent("WS", "readLoop ended (EOF from Hub); emitting disconnected")
                connection = null
                _disconnected.tryEmit("Connection closed")
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            current.failPending("Connection interrupted")
            if (connection === current) {
                logRuntimeEvent("WS", "readLoop cancelled err=${ce.message}; emitting disconnected")
                connection = null
                _disconnected.tryEmit(ce.message ?: "Connection interrupted")
            }
            throw ce
        } catch (t: Throwable) {
            current.failPending(t.message ?: "WebSocket error")
            if (connection === current) {
                logRuntimeEvent("WS", "readLoop failed err=${t::class.simpleName}:${t.message}; emitting disconnected")
                connection = null
                _disconnected.tryEmit(t.message ?: "Disconnected")
            }
        }
    }

    private suspend fun Connection.failPending(reason: String) {
        attention?.socketClosed()
        val items = pendingMutex.withLock {
            val copy = pending.values.toList()
            pending.clear()
            copy
        }
        for (d in items) {
            d.completeExceptionally(IllegalStateException(reason))
        }
    }
}

private val EMPTY_WORKSPACE_UPDATES: SharedFlow<List<Workspace>> = MutableSharedFlow<List<Workspace>>().asSharedFlow()
private val EMPTY_HUB_UPDATE_CHANGES: SharedFlow<HubUpdateStatus> = MutableSharedFlow<HubUpdateStatus>().asSharedFlow()
private val EMPTY_TERMINAL_OUTPUTS: SharedFlow<TerminalOutputNotification> =
    MutableSharedFlow<TerminalOutputNotification>().asSharedFlow()
private val EMPTY_TERMINAL_EXITS: SharedFlow<TerminalExitedNotification> =
    MutableSharedFlow<TerminalExitedNotification>().asSharedFlow()
private val EMPTY_BROWSER_UPDATES: SharedFlow<BrowserStateResult> =
    MutableSharedFlow<BrowserStateResult>().asSharedFlow()
private val EMPTY_TOPIC_UPDATES: SharedFlow<List<TopicSummary>> =
    MutableSharedFlow<List<TopicSummary>>().asSharedFlow()
