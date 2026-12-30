package dev.lework

import dev.lework.protocol.*
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow

class FakeHubTransport : HubTransport {
    private val _events = MutableSharedFlow<AgentEvent>(
        replay = 0,
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val _sessionUpdates = MutableSharedFlow<SessionMeta>(
        replay = 0,
        extraBufferCapacity = 512,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val sessionUpdates: SharedFlow<SessionMeta> = _sessionUpdates.asSharedFlow()

    private val _workspaceUpdates = MutableSharedFlow<List<Workspace>>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val workspaceUpdates: SharedFlow<List<Workspace>> = _workspaceUpdates.asSharedFlow()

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

    private val _topicUpdates = MutableSharedFlow<List<TopicSummary>>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val topicUpdates: SharedFlow<List<TopicSummary>> = _topicUpdates.asSharedFlow()

    val fakeTopics: MutableList<TopicDetail> = mutableListOf()
    val createSessionInTopicCalls = mutableListOf<Triple<String, TopicRole?, TopicIntent?>>()
    val createSessionSkipContextCalls = mutableListOf<Boolean?>()
    val syncTopicToSessionCalls = mutableListOf<Triple<String, String, Boolean?>>()
    val composeTopicContextCalls = mutableListOf<Pair<String, TopicIntent?>>()
    var fakeDiscoveredBriefs: List<DiscoveredTopicBrief> = emptyList()
    var fakeDistillUpdates: TopicExtractedUpdates? = null
    var fakeUnlockedItemIdsOnUpsert: List<String> = emptyList()

    fun emitTopicsUpdate(summaries: List<TopicSummary> = fakeTopics.map { it.toSummary() }) {
        _topicUpdates.tryEmit(summaries)
    }

    private fun TopicDetail.toSummary(): TopicSummary = TopicSummary(
        id = id,
        title = title,
        goal = goal,
        primaryWorkspace = primaryWorkspace,
        linkedWorkspaces = linkedWorkspaces,
        briefPath = briefPath,
        status = status,
        pinned = pinned,
        activeWriterSessionId = activeWriterSessionId,
        sessionCount = sessions.size,
        openItemCount = items.count { it.status != TopicItemStatus.DONE },
        doneItemCount = items.count { it.status == TopicItemStatus.DONE },
        pendingVerifyCount = items.count { it.status == TopicItemStatus.PENDING_VERIFY },
        needsConfirmationCount = items.count { it.status == TopicItemStatus.NEEDS_CONFIRMATION } +
            decisions.count { it.status == TopicDecisionStatus.NEEDS_CONFIRMATION },
        p0Count = items.count { it.status != TopicItemStatus.DONE && it.priority == TopicItemPriority.P0 },
        waitingCount = items.count { it.status == TopicItemStatus.WAITING },
        decisionCount = decisions.size,
        lastAutoSyncAt = lastAutoSyncAt,
        lastAutoSyncSummary = lastAutoSyncSummary,
        createdAt = createdAt,
        updatedAt = updatedAt,
    )

    var notificationSupported: Boolean = true
    var notificationSettings: NotificationSettings = NotificationSettings()
    val notificationChannels: MutableList<NotificationChannelSummary> = mutableListOf()
    val notificationDeliveries: MutableList<NotificationDeliveryRecord> = mutableListOf()
    var activeWatchedHostSessionsCount: Int = 0
    var notificationTestShouldFail: Boolean = false
    var notificationTestErrorMessage: String? = null

    fun emitAlert(alert: NotificationAlert) {
        _alerts.tryEmit(alert)
    }

    private val _disconnected = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val disconnected: SharedFlow<String> = _disconnected.asSharedFlow()

    val hubInfo = HubInfo(
        id = "hub_fake_1",
        name = "TestMacBook",
        role = HubRole.SLAVE,
        platform = PlatformType.DARWIN,
        version = "0.3.9",
    )
    var customHubId: String? = null
    var customHubName: String? = null
    var customHubPlatform: PlatformType? = null
    var customBaseUrl: String? = null
    var disconnectCallCount: Int = 0
    var customEngines: List<EngineInfo>? = null
    var customCapabilities: List<String>? = null
    var browserState: BrowserStateResult? = null
    val selectBrowserCalls = mutableListOf<Pair<Boolean, String?>>()
    val upsertCustomBrowserCalls = mutableListOf<BrowserCustomProviderInput>()
    val removeCustomBrowserCalls = mutableListOf<String>()

    fun emitBrowserUpdate(next: BrowserStateResult) {
        browserState = next
        _browserUpdates.tryEmit(next)
    }

    private fun effectiveHubInfo(): HubInfo = hubInfo.copy(
        id = customHubId ?: hubInfo.id,
        name = customHubName ?: hubInfo.name,
        platform = customHubPlatform ?: hubInfo.platform,
    )

    var sessions: MutableList<SessionMeta> = mutableListOf()
    val artifactsBySession: MutableMap<String, MutableList<ArtifactInfo>> = mutableMapOf()
    val artifactContents: MutableMap<Pair<String, String>, ArtifactContentResult> = mutableMapOf()
    val sessionEventsMap: MutableMap<String, MutableList<AgentEvent>> = mutableMapOf()
    val subscribeDelayMsBySession: MutableMap<String, Long> = mutableMapOf()

    var listSessionsException: Throwable? = null
    var connectHelloException: Throwable? = null
    var sendPromptException: Throwable? = null
    var sendPromptFailuresRemaining: Int = 0
    var sendPromptDelayMs: Long = 0L
    var createSessionDelayMs: Long = 0L
    var cancelSessionException: Throwable? = null
    var cancelSessionDelayMs: Long = 0L
    val cancelledSessionIds = mutableListOf<String>()
    var discoverNullRemaining: Int = 0
    var subscribeSessionCount: Int = 0
    var simulateTailscaleSameUser: Boolean = false
    var tailscaleHandshakeCount: Int = 0
    var pairRedeemCount: Int = 0
    var emitDisconnectOnClientClose: Boolean = false
    private var wsConnected: Boolean = false

    val unsubscribedIds = mutableListOf<String>()
    val respondedApprovals = mutableListOf<Triple<String, String, String?>>()
    val sentPrompts = mutableListOf<Pair<String, String>>()
    val sentPromptParams = mutableListOf<SessionPromptParams>()
    val sentPromptImages = mutableListOf<Pair<String, List<PromptImageAttachment>>>()
    val sentPromptFiles = mutableListOf<Pair<String, List<PromptFileAttachment>>>()
    var lastCreateUseWorktree: Boolean? = null
    var lastCreateWorktreeBranch: String? = null
    val setModelCalls = mutableListOf<SessionSetModelParams>()
    val cancelQueuedCalls = mutableListOf<Triple<String, Int?, Boolean>>()
    var cancelQueuedException: Throwable? = null
    var cancelQueuedNotice: String? = null
    var cancelQueuedDelayMs: Long = 0L
    val editQueuedCalls = mutableListOf<SessionEditQueuedParams>()
    var editQueuedException: Throwable? = null
    var editQueuedNotice: String? = null
    var editQueuedDelayMs: Long = 0L
    val sendQueuedNowCalls = mutableListOf<SessionSendQueuedNowParams>()
    var sendQueuedNowException: Throwable? = null
    var sendQueuedNowNotice: String? = null
    var sendQueuedNowDelayMs: Long = 0L
    var enginesOverride: List<EngineInfo>? = null
    var providersList: MutableList<ProviderInfo> = mutableListOf(
        ProviderInfo(
            id = "cpa_local",
            name = "CPA",
            type = ProviderType.ENDPOINT,
            adapter = ProviderAdapterKind.CPA,
            baseUrl = "http://127.0.0.1:8317",
            wireApi = WireApi.ANTHROPIC_MESSAGES,
            wireApis = listOf(WireApi.ANTHROPIC_MESSAGES, WireApi.OPENAI_RESPONSES, WireApi.OPENAI_CHAT),
            enabledEngines = listOf("claude", "codex", "pi"),
            enabled = true,
            builtIn = true,
            hasApiKey = true,
            healthy = true,
            authStatus = "authenticated",
            latencyMs = 12,
            models = listOf("claude-opus-4-6", "gpt-5.4"),
        ),
    )
    var probeProviderHandler: ((String?, ProviderConfigInput?) -> ProviderInfo)? = null
    val upsertedProviders = mutableListOf<ProviderConfigInput>()
    val removedProviderIds = mutableListOf<String>()
    var workspaceFilesList: List<String> = listOf(
        "README.md",
        "hub/src/server.ts",
        "hub/src/session-manager.ts",
        "app/shared/src/commonMain/kotlin/dev/lework/store/ConsoleStore.kt",
    )

    fun emitEvent(event: AgentEvent) {
        _events.tryEmit(event)
    }

    fun emitSessionUpdate(session: SessionMeta) {
        val idx = sessions.indexOfFirst { it.id == session.id }
        if (idx >= 0) sessions[idx] = session else sessions.add(0, session)
        _sessionUpdates.tryEmit(session)
    }

    fun emitDisconnected(reason: String = "Simulated disconnect") {
        _disconnected.tryEmit(reason)
    }

    override suspend fun discoverIntranetHub(
        candidates: List<String>,
        dynamicCandidates: StateFlow<List<String>>?,
        waitWindowMs: Long,
        preferredHubId: String?,
    ): DiscoveredEndpoint? {
        if (discoverNullRemaining > 0) {
            discoverNullRemaining--
            return null
        }
        val chosen = customBaseUrl ?: candidates.firstOrNull() ?: "https://127.0.0.1:64450"
        return DiscoveredEndpoint(
            baseUrl = chosen,
            wsUrl = dev.lework.security.hubWsUrlOf(chosen),
            discover = HubDiscoverResult(
                ok = true,
                hub = effectiveHubInfo(),
                oauthEnabled = !simulateTailscaleSameUser,
                oauthProvider = if (simulateTailscaleSameUser) null else "feishu",
                oauthDisplayName = if (simulateTailscaleSameUser) null else "飞书",
                tailscaleSameUser = simulateTailscaleSameUser,
                tailscaleUser = if (simulateTailscaleSameUser) "Owner" else null,
            ),
        )
    }

    override suspend fun authenticateViaTailscale(
        baseUrl: String,
        deviceName: String,
    ): DirectTokenAuthResult {
        tailscaleHandshakeCount++
        return DirectTokenAuthResult(
            ok = true,
            accessToken = "lework_dt.tailscale_mesh_token",
            user = OAuthUser(subject = "tailscale:owner@example.com", name = "Owner", email = "owner@example.com"),
            fingerprint = "a".repeat(64),
            proof = "b".repeat(64),
            hub = hubInfo,
            endpoints = listOf("https://100.88.12.34:64450"),
        )
    }

    override suspend fun redeemPairingCode(
        baseUrl: String,
        pairCode: String?,
        staticToken: String?,
        expectedFingerprint: String?,
        deviceName: String,
    ): DirectTokenAuthResult {
        pairRedeemCount++
        return DirectTokenAuthResult(
            ok = true,
            accessToken = "lework_dt.paired_qr_token",
            user = OAuthUser(subject = "pair:qr", name = deviceName),
            fingerprint = expectedFingerprint ?: "a".repeat(64),
            proof = "b".repeat(64),
            hub = hubInfo,
            endpoints = listOf(baseUrl),
        )
    }

    override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult =
        OAuthStartResult(
            sid = "oauth_sid_1",
            userCode = "ABCD-1234",
            verifyUrl = "https://open.feishu.cn/verify",
            appLaunchUrl = "https://applink.feishu.cn/client/web_url/open?mode=window",
            expiresIn = 300,
            interval = 60,
        )

    override suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse =
        OAuthPollResponse(status = "pending")

    override suspend fun connectAndHello(
        wsUrl: String,
        token: String,
        platformName: String,
    ): HubHelloResult {
        connectHelloException?.let { throw it }
        wsConnected = true
        return HubHelloResult(
            protocolVersion = PROTOCOL_VERSION,
            hub = effectiveHubInfo(),
            capabilities = customCapabilities ?: if (notificationSupported) {
                listOf("stream", "approvals", "notifications.v2")
            } else {
                listOf("stream", "approvals")
            },
        )
    }

    override suspend fun fetchStatus(): HubStatusResult =
        HubStatusResult(
            hub = effectiveHubInfo(),
            slaves = emptyList(),
            engines = customEngines ?: enginesOverride ?: listOf(
                EngineInfo(
                    id = "claude",
                    displayName = "Claude Code",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true, version = "2.1.328"),
                    capabilities = EngineCapabilities(
                        permissions = true,
                        images = true,
                        modelSwitch = true,
                        modes = true,
                        history = true,
                        cancel = true,
                        compact = true,
                        fork = true,
                        steer = true,
                    ),
                    models = listOf(
                        EngineModelSpec(
                            id = "gemini-4-carbon-high",
                            name = "Gemini 4 Carbon High",
                            efforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                            defaultEffort = ReasoningEffort.HIGH,
                        ),
                    ),
                    defaultModel = "gemini-4-carbon-high",
                    defaultMode = SessionMode.AUTO,
                    defaultEffort = ReasoningEffort.HIGH,
                    supportedModes = listOf(
                        SessionMode.AUTO,
                        SessionMode.ACCEPT_EDITS,
                        SessionMode.PLAN,
                        SessionMode.DEFAULT,
                    ),
                ),
            ),
            providers = providersList.toList(),
            profiles = emptyList(),
            browser = browserState,
        )

    var workspacesList: MutableList<Workspace> = mutableListOf(
        Workspace(
            id = "ws_1",
            name = "lework",
            path = "/workspace/lework",
        ),
    )
    val addedWorkspacePaths = mutableListOf<String>()
    val removedWorkspacePaths = mutableListOf<String>()
    val browsedHostDirPaths = mutableListOf<String?>()
    var addWorkspaceException: Throwable? = null
    var removeWorkspaceException: Throwable? = null
    var browseHostDirectoriesException: Throwable? = null
    var browseHostDirectoriesHandler: ((String?) -> HostDirBrowseResult)? = null

    fun emitWorkspaceUpdate(updated: List<Workspace>) {
        workspacesList = updated.toMutableList()
        _workspaceUpdates.tryEmit(updated)
    }

    override suspend fun listWorkspaces(): List<Workspace> = workspacesList.toList()

    override suspend fun listBrowser(forceRefresh: Boolean): BrowserStateResult =
        browserState ?: BrowserStateResult()

    override suspend fun selectBrowser(enabled: Boolean, providerId: String?): BrowserStateResult {
        selectBrowserCalls.add(enabled to providerId)
        val cur = browserState ?: BrowserStateResult()
        val next = cur.copy(
            enabled = enabled,
            activeProviderId = providerId ?: cur.activeProviderId,
        )
        browserState = next
        return next
    }

    override suspend fun upsertCustomBrowser(input: BrowserCustomProviderInput): BrowserUpsertCustomResult {
        upsertCustomBrowserCalls.add(input)
        val cur = browserState ?: BrowserStateResult()
        val id = input.id ?: "custom_${cur.providers.size + 1}"
        val info = BrowserProviderInfo(
            id = id,
            name = input.name,
            kind = if (input.kind == BrowserCustomProviderKind.MCP_HTTP) {
                BrowserProviderKind.MCP_HTTP
            } else {
                BrowserProviderKind.MCP_STDIO
            },
            builtIn = false,
            installed = true,
            ready = true,
            command = input.command,
            args = input.args,
            url = input.url,
            hasAuthToken = !input.authToken.isNullOrBlank(),
            description = input.description ?: "自定义 MCP 浏览器工具",
        )
        val nextProviders = cur.providers.filterNot { it.id == id } + info
        val nextState = cur.copy(
            enabled = true,
            activeProviderId = cur.activeProviderId ?: id,
            mcpEndpointReady = true,
            providers = nextProviders,
        )
        browserState = nextState
        return BrowserUpsertCustomResult(provider = info, state = nextState)
    }

    override suspend fun removeCustomBrowser(providerId: String): BrowserStateResult {
        removeCustomBrowserCalls.add(providerId)
        val cur = browserState ?: BrowserStateResult()
        val nextProviders = cur.providers.filterNot { it.id == providerId }
        val nextActive = if (cur.activeProviderId == providerId) {
            nextProviders.firstOrNull { it.ready }?.id
        } else {
            cur.activeProviderId
        }
        val nextState = cur.copy(
            enabled = cur.enabled && nextActive != null,
            activeProviderId = nextActive,
            providers = nextProviders,
        )
        browserState = nextState
        return nextState
    }

    override suspend fun addWorkspace(path: String): WorkspaceAddResult {
        addWorkspaceException?.let { throw it }
        addedWorkspacePaths.add(path)
        val clean = path.trimEnd('/').ifEmpty { path }
        val existing = workspacesList.indexOfFirst { it.path == clean }
        val item = Workspace(
            id = "ws_pinned_${workspacesList.size + 1}",
            name = clean.substringAfterLast('/').ifBlank { clean },
            path = clean,
            pinned = true,
            isGitRepo = true,
        )
        if (existing >= 0) {
            workspacesList[existing] = workspacesList[existing].copy(pinned = true)
        } else {
            workspacesList.add(0, item)
        }
        val effective = workspacesList.first { it.path == clean }
        return WorkspaceAddResult(workspace = effective, workspaces = workspacesList.toList())
    }

    override suspend fun removeWorkspace(path: String): List<Workspace> {
        removeWorkspaceException?.let { throw it }
        removedWorkspacePaths.add(path)
        val clean = path.trimEnd('/').ifEmpty { path }
        workspacesList.removeAll { it.path == clean }
        return workspacesList.toList()
    }

    override suspend fun browseHostDirectories(path: String?): HostDirBrowseResult {
        browseHostDirectoriesException?.let { throw it }
        browsedHostDirPaths.add(path)
        browseHostDirectoriesHandler?.let { return it(path) }
        val current = path?.takeIf { it.isNotBlank() } ?: "/home/dev"
        return HostDirBrowseResult(
            path = current,
            parentPath = current.substringBeforeLast('/', "").ifBlank { null },
            homePath = "/home/dev",
            isGitRepo = current.endsWith("/gecko") || current.endsWith("/hub"),
            quickPaths = listOf(
                HostDirEntry(name = "~", path = "/home/dev"),
                HostDirEntry(name = "work", path = "/home/dev/work"),
            ),
            entries = when (current) {
                "/home/dev" -> listOf(
                    HostDirEntry(name = "work", path = "/home/dev/work"),
                    HostDirEntry(name = "personal", path = "/home/dev/personal"),
                )
                "/home/dev/work" -> listOf(
                    HostDirEntry(name = "gecko", path = "/home/dev/work/gecko", isGitRepo = true),
                )
                else -> emptyList()
            },
        )
    }

    override suspend fun searchWorkspaceFiles(
        path: String,
        query: String?,
        limit: Int,
    ): WorkspaceFilesResult {
        val q = query?.trim()?.lowercase().orEmpty()
        val matched = if (q.isEmpty()) {
            workspaceFilesList
        } else {
            workspaceFilesList.filter { it.lowercase().contains(q) }
        }
        return WorkspaceFilesResult(path = path, files = matched.take(limit))
    }

    var listDirectoryHandler: ((String) -> FsListResult)? = null

    override suspend fun listDirectory(path: String): FsListResult =
        listDirectoryHandler?.invoke(path) ?: FsListResult(path = path, entries = emptyList())

    var readFileHandler: ((String) -> FsReadResult)? = null

    override suspend fun readFile(path: String): FsReadResult =
        readFileHandler?.invoke(path) ?: FsReadResult(path = path, content = "", truncated = false)

    var readImageThumbnailHandler: (suspend (String) -> FsReadResult)? = null

    override suspend fun readImageThumbnail(path: String): FsReadResult =
        readImageThumbnailHandler?.invoke(path) ?: FsReadResult(path = path, content = "", truncated = false)

    override suspend fun upsertProfile(profile: ProfileInfo): List<ProfileInfo> = listOf(profile)

    override suspend fun listSessions(engineId: String?): List<SessionMeta> {
        listSessionsException?.let { throw it }
        return if (engineId == null) sessions.toList() else sessions.filter { it.engineId == engineId }
    }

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
    ): SessionMeta {
        lastCreateUseWorktree = useWorktree
        lastCreateWorktreeBranch = worktreeBranch
        val wtInfo = if (useWorktree == true) {
            val branch = worktreeBranch?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (it.contains('/')) it else "lework/$it"
            } ?: "lework/1123-s${sessions.size + 1}"
            SessionWorktreeInfo(
                baseRepoPath = cwd,
                worktreePath = "/Users/test/.lework-worktrees/repo/${branch.replace('/', '-')}",
                branch = branch,
                baseBranch = "main",
                cleanedUp = false,
            )
        } else {
            null
        }
        val effectiveCwd = wtInfo?.worktreePath ?: cwd
        if (createSessionDelayMs > 0L) delay(createSessionDelayMs)
        val created = SessionMeta(
            id = "sess_${sessions.size + 1}",
            engineId = engineId,
            cwd = effectiveCwd,
            workspaces = if (wtInfo != null) listOf(effectiveCwd) else workspaces,
            worktree = wtInfo,
            title = title ?: "New Session",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 1_000L,
            lastSeq = -1,
            model = modelId,
            reasoningEffort = reasoningEffort,
            mode = mode,
        )
        sessions.add(0, created)
        return created
    }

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
    ): String {
        if (sendPromptDelayMs > 0L) delay(sendPromptDelayMs)
        if (sendPromptFailuresRemaining > 0) {
            sendPromptFailuresRemaining--
            throw sendPromptException ?: RuntimeException("ECONNRESET: socket hang up")
        }
        sendPromptException?.let { throw it }
        sentPrompts.add(sessionId to text)
        sentPromptParams.add(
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
            ),
        )
        if (!images.isNullOrEmpty()) {
            sentPromptImages.add(sessionId to images)
        }
        if (!files.isNullOrEmpty()) {
            sentPromptFiles.add(sessionId to files)
        }
        return "turn_${sentPrompts.size}"
    }

    override suspend fun answerQuestion(sessionId: String, messageId: String, text: String) {
        sendPromptException?.let { throw it }
        sentPromptParams.add(SessionPromptParams(sessionId, text, answerTo = messageId))
    }

    override suspend fun cancelSession(sessionId: String) {
        if (cancelSessionDelayMs > 0L) delay(cancelSessionDelayMs)
        cancelledSessionIds.add(sessionId)
        cancelSessionException?.let { throw it }
    }

    override suspend fun cancelQueuedPrompt(
        sessionId: String,
        index: Int?,
        all: Boolean,
    ): SessionCancelQueuedResult {
        cancelQueuedCalls.add(Triple(sessionId, index, all))
        if (cancelQueuedDelayMs > 0L) delay(cancelQueuedDelayMs)
        cancelQueuedException?.let { throw it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) {
            throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        }
        val prev = sessions[idx]
        val current = prev.queuedPrompts.orEmpty()
        val (remaining, removedCount) = when {
            all || index == null -> emptyList<String>() to current.size
            index in current.indices -> current.filterIndexed { i, _ -> i != index } to 1
            else -> current to 0
        }
        val updated = prev.copy(queuedPrompts = remaining.takeIf { it.isNotEmpty() })
        sessions[idx] = updated
        if (removedCount > 0) {
            _sessionUpdates.tryEmit(updated)
        }
        return SessionCancelQueuedResult(
            ok = true,
            queuedPrompts = remaining,
            removedCount = removedCount,
            notice = cancelQueuedNotice?.takeIf { removedCount > 0 },
        )
    }

    override suspend fun editQueuedPrompt(
        sessionId: String,
        index: Int,
        text: String,
        expectedText: String?,
    ): SessionEditQueuedResult {
        editQueuedCalls.add(
            SessionEditQueuedParams(
                sessionId = sessionId,
                index = index,
                text = text,
                expectedText = expectedText,
            ),
        )
        if (editQueuedDelayMs > 0L) delay(editQueuedDelayMs)
        editQueuedException?.let { throw it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) {
            throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        }
        val prev = sessions[idx]
        val current = prev.queuedPrompts.orEmpty()
        val resolvedIdx = when {
            expectedText != null && index in current.indices && current[index] == expectedText -> index
            expectedText != null -> current.indexOfFirst { it == expectedText }
            index in current.indices -> index
            else -> -1
        }
        if (resolvedIdx < 0) {
            return SessionEditQueuedResult(
                ok = false,
                updated = false,
                queuedPrompts = current,
                notice = editQueuedNotice ?: "该排队消息已开始执行或已被移除",
            )
        }
        val clean = text.trim()
        val nextQueue = current.toMutableList().apply { this[resolvedIdx] = clean }
        val updated = prev.copy(queuedPrompts = nextQueue)
        sessions[idx] = updated
        _sessionUpdates.tryEmit(updated)
        return SessionEditQueuedResult(
            ok = true,
            updated = true,
            queuedPrompts = nextQueue,
            notice = editQueuedNotice,
        )
    }

    override suspend fun sendQueuedPromptNow(
        sessionId: String,
        index: Int,
        expectedText: String?,
    ): SessionSendQueuedNowResult {
        sendQueuedNowCalls.add(
            SessionSendQueuedNowParams(
                sessionId = sessionId,
                index = index,
                expectedText = expectedText,
            ),
        )
        if (sendQueuedNowDelayMs > 0L) delay(sendQueuedNowDelayMs)
        sendQueuedNowException?.let { throw it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) {
            throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        }
        val prev = sessions[idx]
        val current = prev.queuedPrompts.orEmpty()
        val resolvedIdx = when {
            expectedText != null && index in current.indices && current[index] == expectedText -> index
            expectedText != null -> current.indexOfFirst { it == expectedText }
            index in current.indices -> index
            else -> -1
        }
        if (resolvedIdx < 0) {
            return SessionSendQueuedNowResult(
                ok = false,
                dispatched = false,
                queuedPrompts = current,
                notice = sendQueuedNowNotice ?: "该排队消息已开始执行或已被移除",
            )
        }
        val remaining = current.filterIndexed { i, _ -> i != resolvedIdx }
        val updated = prev.copy(
            state = SessionState.RUNNING,
            queuedPrompts = remaining.takeIf { it.isNotEmpty() },
        )
        sessions[idx] = updated
        _sessionUpdates.tryEmit(updated)
        return SessionSendQueuedNowResult(
            ok = true,
            dispatched = true,
            turnId = "turn_now_${sendQueuedNowCalls.size}",
            queuedPrompts = remaining,
            notice = sendQueuedNowNotice,
        )
    }

    var setSessionModelHandler: (suspend (SessionSetModelParams) -> SessionMeta?)? = null
    val setModeCalls = mutableListOf<Pair<String, SessionMode>>()
    var setSessionModeHandler: (suspend (String, SessionMode) -> SessionMeta?)? = null

    override suspend fun setSessionModel(
        sessionId: String,
        modelId: String,
        providerId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta {
        val params = SessionSetModelParams(
            sessionId = sessionId,
            providerId = providerId,
            modelId = modelId,
            reasoningEffort = reasoningEffort,
            mode = mode,
        )
        setModelCalls.add(params)
        setSessionModelHandler?.invoke(params)?.let { return it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val prev = sessions[idx]
        val updated = prev.copy(
            providerId = providerId ?: prev.providerId,
            model = modelId,
            reasoningEffort = reasoningEffort ?: prev.reasoningEffort,
            mode = mode ?: prev.mode,
        )
        sessions[idx] = updated
        return updated
    }

    val compactCalls = mutableListOf<SessionCompactParams>()
    val forkPreviewCalls = mutableListOf<SessionForkPreviewParams>()
    val forkCalls = mutableListOf<SessionForkParams>()
    var forkPreviewException: Throwable? = null
    var forkSessionException: Throwable? = null
    var customForkPreviewHandler: ((SessionForkPreviewParams) -> SessionForkPreviewResult)? = null

    override suspend fun setSessionMode(sessionId: String, mode: SessionMode): SessionMeta {
        setModeCalls.add(sessionId to mode)
        setSessionModeHandler?.invoke(sessionId, mode)?.let { return it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val updated = sessions[idx].copy(mode = mode)
        sessions[idx] = updated
        return updated
    }

    override suspend fun setSessionEffort(sessionId: String, reasoningEffort: ReasoningEffort): SessionMeta {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val updated = sessions[idx].copy(reasoningEffort = reasoningEffort)
        sessions[idx] = updated
        return updated
    }

    override suspend fun compactSession(sessionId: String, instructions: String?): Boolean {
        compactCalls.add(SessionCompactParams(sessionId = sessionId, instructions = instructions))
        return true
    }

    override suspend fun previewForkSession(
        sessionId: String,
        focus: String?,
    ): SessionForkPreviewResult {
        val params = SessionForkPreviewParams(sessionId = sessionId, focus = focus)
        forkPreviewCalls.add(params)
        forkPreviewException?.let { throw it }
        customForkPreviewHandler?.let { return it(params) }
        val parent = sessions.firstOrNull { it.id == sessionId }
            ?: throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val events = sessionEventsMap[sessionId].orEmpty()
        val msgCount = events.count { it is AgentEvent.UserMessage || it is AgentEvent.AssistantDelta }
        val focusNote = focus?.trim()?.takeIf { it.isNotEmpty() }?.let { "\n\n## 下一步重点\n- $it" }.orEmpty()
        val memory = "## 核心目标与背景\n- 承接原会话「${parent.title}」的上下文记忆$focusNote"
        val eng = currentEnginesSnapshot().firstOrNull { it.id == parent.engineId }
        return SessionForkPreviewResult(
            sessionId = sessionId,
            sourceTitle = parent.title,
            sourceEngineId = parent.engineId,
            suggestedTitle = "${parent.title}（续）",
            memory = memory,
            source = SessionForkMemorySource.LLM,
            modelLabel = "claude-haiku-4-5",
            sourceMessageCount = msgCount.coerceAtLeast(2),
            sourceCharCount = 2400,
            compressedCharCount = memory.length,
            touchedFiles = listOf("hub/src/session-manager.ts"),
            nativeForkSupported = eng?.capabilities?.fork == true,
        )
    }

    override suspend fun forkSession(sessionId: String, title: String?): SessionMeta =
        forkSession(SessionForkParams(sessionId = sessionId, title = title)).session

    override suspend fun forkSession(params: SessionForkParams): SessionForkResult {
        forkCalls.add(params)
        forkSessionException?.let { throw it }
        val parent = sessions.firstOrNull { it.id == params.sessionId }
            ?: throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val effectiveStrategy = params.strategy ?: if (
            params.memory != null || !params.focus.isNullOrBlank() || !params.engineId.isNullOrBlank()
        ) {
            SessionForkStrategy.MEMORY
        } else {
            SessionForkStrategy.NATIVE
        }
        val forkedId = "sess_fork_${forkCalls.size}"
        val targetEngineId = params.engineId?.takeIf { it.isNotBlank() } ?: parent.engineId
        val defaultSuffix = if (effectiveStrategy == SessionForkStrategy.MEMORY) "（续）" else "（分支）"
        val forked = parent.copy(
            id = forkedId,
            engineId = targetEngineId,
            title = params.title?.trim()?.takeIf { it.isNotEmpty() } ?: "${parent.title}$defaultSuffix",
            state = SessionState.IDLE,
            forkedFrom = SessionForkOrigin(
                parentSessionId = parent.id,
                parentTitle = parent.title,
                parentEngineId = parent.engineId,
                strategy = effectiveStrategy,
                focus = params.focus?.trim()?.takeIf { it.isNotEmpty() },
                compressedAt = 100L,
            ),
        )
        val cleanMemory = params.memory?.trim()?.takeIf { it.isNotEmpty() }
            ?: if (effectiveStrategy == SessionForkStrategy.MEMORY) {
                val focusPart = params.focus?.trim()?.takeIf { it.isNotEmpty() }?.let { "\n- 聚焦：$it" }.orEmpty()
                "## 核心目标与背景\n- 续接「${parent.title}」$focusPart"
            } else {
                null
            }
        if (effectiveStrategy == SessionForkStrategy.MEMORY && cleanMemory != null) {
            sessionEventsMap[forkedId] = mutableListOf(
                AgentEvent.ToolCall(
                    seq = 0,
                    sessionId = forkedId,
                    ts = 100L,
                    toolCallId = "fork_memory_$forkedId",
                    title = "已继承压缩记忆 · 来自「${parent.title}」",
                    kind = ToolKind.THINK,
                    status = ToolStatus.COMPLETED,
                    input = """{"parentSessionId":"${parent.id}","parentTitle":"${parent.title}","parentEngineId":"${parent.engineId}","targetEngineId":"$targetEngineId","strategy":"memory","compressedCharCount":${cleanMemory.length}}""",
                    output = cleanMemory,
                ),
            )
        } else if (effectiveStrategy == SessionForkStrategy.NATIVE) {
            val parentEvents = sessionEventsMap[parent.id].orEmpty()
            if (parentEvents.isNotEmpty()) {
                sessionEventsMap[forkedId] = parentEvents.mapIndexed { idx, ev ->
                    when (ev) {
                        is AgentEvent.UserMessage -> ev.copy(seq = idx, sessionId = forkedId)
                        is AgentEvent.AssistantDelta -> ev.copy(seq = idx, sessionId = forkedId)
                        is AgentEvent.ReasoningDelta -> ev.copy(seq = idx, sessionId = forkedId)
                        is AgentEvent.ToolCall -> ev.copy(seq = idx, sessionId = forkedId)
                        is AgentEvent.ToolUpdate -> ev.copy(seq = idx, sessionId = forkedId)
                        else -> ev
                    }
                }.toMutableList()
            }
        }
        sessions.add(0, forked)
        return SessionForkResult(
            session = forked,
            memory = cleanMemory,
            strategy = effectiveStrategy,
        )
    }

    override suspend fun listProviders(): ProviderListResult =
        ProviderListResult(
            providers = providersList.toList(),
            engines = currentEnginesSnapshot(),
        )

    override suspend fun upsertProvider(input: ProviderConfigInput): ProviderUpsertResult {
        upsertedProviders.add(input)
        val id = input.id?.takeIf { it.isNotBlank() }
            ?: "prov_${input.name.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').ifBlank { "custom" }}"
        val existing = providersList.firstOrNull { it.id == id }
        val wireApis = input.wireApis?.takeIf { it.isNotEmpty() }
            ?: existing?.wireApis?.takeIf { it.isNotEmpty() }
            ?: listOf(WireApi.OPENAI_CHAT, WireApi.OPENAI_RESPONSES)
        val engines = input.enabledEngines ?: existing?.enabledEngines ?: listOf("claude", "codex", "pi")
        val enabled = input.enabled ?: existing?.enabled ?: true
        val models = input.manualModels?.takeIf { it.isNotEmpty() }
            ?: existing?.models?.takeIf { it.isNotEmpty() }
            ?: listOf("gpt-5.4", "claude-opus-4-6")
        val saved = ProviderInfo(
            id = id,
            name = input.name.trim(),
            type = ProviderType.ENDPOINT,
            adapter = input.adapter ?: existing?.adapter ?: ProviderAdapterKind.GENERIC,
            baseUrl = input.baseUrl.trim().trimEnd('/'),
            wireApi = wireApis.firstOrNull(),
            wireApis = wireApis,
            enabledEngines = engines,
            enabled = enabled,
            builtIn = existing?.builtIn == true,
            hasApiKey = when {
                input.clearApiKey == true -> false
                !input.apiKey.isNullOrBlank() -> true
                !input.apiKeyEnv.isNullOrBlank() -> true
                else -> existing?.hasApiKey == true
            },
            apiKeyEnv = input.apiKeyEnv ?: existing?.apiKeyEnv,
            manualModels = input.manualModels ?: existing?.manualModels.orEmpty(),
            selectedModels = input.selectedModels ?: existing?.selectedModels.orEmpty(),
            healthy = enabled && models.isNotEmpty(),
            authStatus = if (enabled) "authenticated" else null,
            latencyMs = if (enabled) 18 else null,
            models = if (enabled) models else emptyList(),
        )
        val idx = providersList.indexOfFirst { it.id == id }
        if (idx >= 0) providersList[idx] = saved else providersList.add(saved)
        return ProviderUpsertResult(
            provider = saved,
            providers = providersList.toList(),
            engines = currentEnginesSnapshot(),
        )
    }

    override suspend fun removeProvider(providerId: String): ProviderListResult {
        removedProviderIds.add(providerId)
        providersList.removeAll { it.id == providerId }
        return ProviderListResult(
            providers = providersList.toList(),
            engines = currentEnginesSnapshot(),
        )
    }

    override suspend fun probeProvider(
        providerId: String?,
        provider: ProviderConfigInput?,
    ): ProviderProbeResult {
        val custom = probeProviderHandler?.invoke(providerId, provider)
        val probed = custom ?: when {
            provider != null -> ProviderInfo(
                id = provider.id ?: "probe_draft",
                name = provider.name,
                type = ProviderType.ENDPOINT,
                adapter = provider.adapter ?: ProviderAdapterKind.GENERIC,
                baseUrl = provider.baseUrl.trim().trimEnd('/'),
                wireApis = provider.wireApis ?: listOf(WireApi.OPENAI_CHAT),
                enabledEngines = provider.enabledEngines ?: listOf("claude", "codex", "pi"),
                enabled = true,
                hasApiKey = !provider.apiKey.isNullOrBlank() || !provider.apiKeyEnv.isNullOrBlank(),
                healthy = true,
                authStatus = "authenticated",
                latencyMs = 15,
                models = provider.manualModels?.takeIf { it.isNotEmpty() } ?: listOf("gpt-5.4", "claude-opus-4-6"),
            )
            providerId != null -> providersList.firstOrNull { it.id == providerId }
            else -> null
        }
        return ProviderProbeResult(
            provider = probed,
            providers = providersList.toList(),
            engines = currentEnginesSnapshot(),
        )
    }

    private fun currentEnginesSnapshot(): List<EngineInfo> =
        customEngines ?: enginesOverride ?: emptyList()

    val regeneratedTitleSessionIds = mutableListOf<String>()
    var regenerateTitleHandler: ((SessionMeta) -> String)? = null
    val setSessionWorkspaceCalls = mutableListOf<Pair<String, String>>()
    var setSessionWorkspaceException: Throwable? = null
    private val originalSessionWorkspaceById = mutableMapOf<String, Pair<String, List<String>?>>()

    override suspend fun renameSession(sessionId: String, title: String): SessionMeta {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val prev = sessions[idx]
        val clean = title.trim()
        val updated = if (clean.isEmpty()) {
            prev.copy(title = prev.autoTitle ?: prev.title, customTitle = null)
        } else {
            prev.copy(title = clean, customTitle = clean)
        }
        sessions[idx] = updated
        return updated
    }

    override suspend fun setSessionWorkspace(sessionId: String, cwd: String): SessionSetWorkspaceResult {
        setSessionWorkspaceCalls.add(sessionId to cwd)
        setSessionWorkspaceException?.let { throw it }
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val prev = sessions[idx]
        if (prev.worktree != null) {
            throw dev.lework.transport.RpcCallException(
                ErrorCode.CONFLICT,
                "独立分支工作区会话已绑定 Worktree，暂不支持更改项目目录。",
            )
        }
        val orig = originalSessionWorkspaceById.getOrPut(sessionId) { prev.cwd to prev.workspaces }
        val clean = cwd.trim().trimEnd('/').ifEmpty { cwd.trim() }
        val updated: SessionMeta
        var updatedWorkspaces: List<Workspace>? = null
        if (clean.isEmpty()) {
            updated = prev.copy(
                cwd = orig.first,
                customCwd = null,
                workspaces = orig.second,
            )
        } else {
            val rest = prev.workspaces.orEmpty().filterNot { it == prev.cwd || it == clean }
            updated = prev.copy(
                cwd = clean,
                customCwd = clean,
                workspaces = listOf(clean) + rest,
            )
            val covered = workspacesList.any { ws ->
                val normWs = ws.path.trimEnd('/')
                clean == normWs || clean.startsWith("$normWs/")
            }
            if (!covered) {
                val added = Workspace(
                    id = "ws_pinned_${workspacesList.size + 1}",
                    name = clean.substringAfterLast('/').ifBlank { clean },
                    path = clean,
                    pinned = true,
                )
                workspacesList.add(0, added)
                updatedWorkspaces = workspacesList.toList()
                _workspaceUpdates.tryEmit(updatedWorkspaces)
            }
        }
        sessions[idx] = updated
        _sessionUpdates.tryEmit(updated)
        return SessionSetWorkspaceResult(
            session = updated,
            workspaces = updatedWorkspaces,
        )
    }

    override suspend fun regenerateSessionTitle(sessionId: String): SessionMeta {
        regeneratedTitleSessionIds.add(sessionId)
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val prev = sessions[idx]
        val nextAuto = regenerateTitleHandler?.invoke(prev) ?: "智能摘要标题"
        val updated = prev.copy(title = nextAuto, autoTitle = nextAuto, customTitle = null)
        sessions[idx] = updated
        _sessionUpdates.tryEmit(updated)
        return updated
    }

    override suspend fun archiveSession(sessionId: String, archived: Boolean): SessionMeta {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Session not found")
        val prev = sessions[idx]
        val updatedWt = if (archived && prev.worktree != null) {
            prev.worktree.copy(cleanedUp = true)
        } else {
            prev.worktree
        }
        val updated = prev.copy(
            archived = archived,
            archivedAt = if (archived) 9_999L else null,
            worktree = updatedWt,
        )
        sessions[idx] = updated
        return updated
    }

    override suspend fun listArtifacts(sessionId: String): List<ArtifactInfo> =
        artifactsBySession[sessionId]?.toList().orEmpty()

    override suspend fun readArtifact(sessionId: String, artifactId: String): ArtifactContentResult =
        artifactContents[sessionId to artifactId]
            ?: throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Artifact not found: $artifactId")

    override suspend fun searchSessions(params: SessionSearchParams): SessionSearchResult {
        val raw = params.query.trim()
        if (raw.isEmpty()) {
            return SessionSearchResult(
                query = "",
                hits = emptyList(),
                indexedSessions = sessions.size,
                totalSessions = sessions.size,
                indexing = false,
            )
        }
        val terms = raw.split(Regex("\\s+")).filter { it.isNotBlank() }
        val lowerTerms = terms.map { it.lowercase() }
        val roleFilter = params.role ?: SearchRoleFilter.ALL
        val includeArchived = params.includeArchived == true || !params.sessionId.isNullOrBlank()
        val matchesLimit = params.matchesPerSession ?: if (!params.sessionId.isNullOrBlank()) 50 else 3

        val hits = mutableListOf<SessionSearchHit>()
        for (meta in sessions) {
            if (params.sessionId != null && meta.id != params.sessionId) continue
            if (params.engineId != null && meta.engineId != params.engineId) continue
            if (!includeArchived && meta.archived) continue
            if (params.cwd != null && meta.cwd != params.cwd) continue

            val events = sessionEventsMap[meta.id].orEmpty()
            val msgs = mutableListOf<Triple<Int, SearchMatchRole, Pair<Long, String>>>()
            val assistantAccum = linkedMapOf<String, Triple<Int, Long, StringBuilder>>()
            for (ev in events) {
                when (ev) {
                    is AgentEvent.UserMessage -> {
                        msgs.add(Triple(ev.seq, SearchMatchRole.USER, ev.ts to ev.text))
                    }
                    is AgentEvent.AssistantDelta -> {
                        val existing = assistantAccum[ev.messageId]
                        if (existing != null) {
                            existing.third.append(ev.text)
                        } else {
                            assistantAccum[ev.messageId] = Triple(ev.seq, ev.ts, StringBuilder(ev.text))
                        }
                    }
                    else -> Unit
                }
            }
            for ((seq, ts, sb) in assistantAccum.values) {
                msgs.add(Triple(seq, SearchMatchRole.ASSISTANT, ts to sb.toString()))
            }

            val matched = msgs.filter { (_, role, pair) ->
                val roleOk = when (roleFilter) {
                    SearchRoleFilter.ALL -> true
                    SearchRoleFilter.USER -> role == SearchMatchRole.USER
                    SearchRoleFilter.ASSISTANT -> role == SearchMatchRole.ASSISTANT
                }
                if (!roleOk) return@filter false
                val lower = pair.second.lowercase()
                lowerTerms.all { it in lower }
            }.sortedWith(
                if (params.sessionId != null) {
                    compareBy { it.first }
                } else {
                    compareByDescending<Triple<Int, SearchMatchRole, Pair<Long, String>>> {
                        if (it.second == SearchMatchRole.USER) 1 else 0
                    }.thenByDescending { it.first }
                },
            )

            val titleMatch = params.sessionId == null && roleFilter == SearchRoleFilter.ALL &&
                lowerTerms.all { it in "${meta.title} ${meta.cwd}".lowercase() }
            if (matched.isEmpty() && !titleMatch) continue

            val matchItems = matched.take(matchesLimit).map { (seq, role, pair) ->
                val text = pair.second.replace(Regex("\\s+"), " ").trim()
                val idx = text.lowercase().indexOf(lowerTerms.first()).coerceAtLeast(0)
                val end = (idx + lowerTerms.first().length).coerceAtMost(text.length)
                SessionSearchMatch(
                    seq = seq,
                    role = role,
                    ts = pair.first,
                    snippet = text.take(140),
                    matchStart = idx.coerceAtMost(text.take(140).length),
                    matchEnd = end.coerceAtMost(text.take(140).length),
                )
            }.ifEmpty {
                listOf(
                    SessionSearchMatch(
                        seq = 0,
                        role = SearchMatchRole.USER,
                        ts = meta.updatedAt,
                        snippet = "${meta.title} · ${meta.cwd}",
                        matchStart = 0,
                        matchEnd = 0,
                    ),
                )
            }
            hits.add(
                SessionSearchHit(
                    sessionId = meta.id,
                    engineId = meta.engineId,
                    title = meta.title,
                    cwd = meta.cwd,
                    updatedAt = meta.updatedAt,
                    archived = meta.archived,
                    matchCount = maxOf(matched.size, 1),
                    matches = matchItems,
                ),
            )
        }
        return SessionSearchResult(
            query = raw,
            hits = hits.sortedByDescending { it.updatedAt }.take(params.limit ?: 30),
            indexedSessions = sessions.size,
            totalSessions = sessions.size,
            indexing = false,
        )
    }

    override suspend fun subscribeSession(
        sessionId: String,
        afterSeq: Int,
        beforeSeq: Int?,
        aroundSeq: Int?,
        limit: Int?,
    ): StreamSubscribeResult {
        subscribeSessionCount++
        val delayMs = subscribeDelayMsBySession[sessionId] ?: 0L
        if (delayMs > 0L) delay(delayMs)

        val meta = sessions.firstOrNull { it.id == sessionId }
            ?: sessions.firstNotNullOfOrNull { parent ->
                parent.subagents?.firstOrNull { it.id == sessionId }?.let { sub ->
                    SessionMeta(
                        id = sub.id,
                        engineId = parent.engineId,
                        cwd = sub.workspace ?: parent.cwd,
                        title = sub.title,
                        state = sub.state,
                        createdAt = sub.createdAt ?: sub.updatedAt,
                        updatedAt = sub.updatedAt,
                        lastSeq = -1,
                        source = SessionSource.HOST,
                        liveStatusText = if (sub.state == SessionState.RUNNING) sub.statusText else null,
                    )
                }
            }
            ?: SessionMeta(
                id = sessionId,
                engineId = "claude",
                cwd = "/workspace/lework",
                title = sessionId,
                state = SessionState.IDLE,
                createdAt = 1_000L,
                updatedAt = 1_000L,
                lastSeq = -1,
            )
        val all = sessionEventsMap[sessionId].orEmpty()
        if (all.isEmpty()) {
            return StreamSubscribeResult(
                session = meta,
                events = emptyList(),
                truncated = false,
                earliestSeq = 0,
                hasMoreBefore = false,
                hasMoreAfter = false,
            )
        }

        if (aroundSeq != null) {
            val targetIdx = all.indexOfFirst { it.seq >= aroundSeq }.let { if (it < 0) all.lastIndex else it }
            val pageSize = (limit ?: 260).coerceAtLeast(20)
            val start = (targetIdx - (pageSize / 3)).coerceAtLeast(0)
            val end = if (all.size - start <= maxOf(pageSize, 500)) {
                all.size
            } else {
                (start + pageSize).coerceAtMost(all.size)
            }
            val slice = all.subList(start, end)
            return StreamSubscribeResult(
                session = meta.copy(lastSeq = all.last().seq),
                events = slice,
                truncated = start > 0 || end < all.size,
                earliestSeq = slice.firstOrNull()?.seq ?: all.first().seq,
                hasMoreBefore = start > 0,
                hasMoreAfter = end < all.size,
            )
        }

        if (beforeSeq != null) {
            val older = all.filter { it.seq < beforeSeq }
            val pageSize = limit ?: 220
            val start = (older.size - pageSize).coerceAtLeast(0)
            val slice = older.subList(start, older.size)
            val earliest = slice.firstOrNull()?.seq ?: all.first().seq
            val hasMore = start > 0
            return StreamSubscribeResult(
                session = meta.copy(lastSeq = all.last().seq),
                events = slice,
                truncated = hasMore,
                earliestSeq = earliest,
                hasMoreBefore = hasMore,
            )
        }

        if (afterSeq == -1 && limit != null && all.size > limit) {
            val start = (all.size - limit).coerceAtLeast(0)
            val slice = all.subList(start, all.size)
            return StreamSubscribeResult(
                session = meta.copy(lastSeq = all.last().seq),
                events = slice,
                truncated = start > 0,
                earliestSeq = slice.first().seq,
                hasMoreBefore = start > 0,
            )
        }

        val delta = all.filter { it.seq > afterSeq }
        return StreamSubscribeResult(
            session = meta.copy(lastSeq = all.last().seq),
            events = delta,
            truncated = false,
            earliestSeq = delta.firstOrNull()?.seq ?: all.first().seq,
            hasMoreBefore = false,
        )
    }

    override suspend fun unsubscribeSession(sessionId: String) {
        unsubscribedIds.add(sessionId)
    }

    val respondedCustomInputs = mutableMapOf<String, String>()
    val respondedOptionIds = mutableMapOf<String, List<String>>()

    override suspend fun respondApproval(
        sessionId: String,
        requestId: String,
        optionId: String?,
        customInput: String?,
        optionIds: List<String>?,
    ) {
        respondedApprovals.add(Triple(sessionId, requestId, optionId))
        if (!customInput.isNullOrBlank()) {
            respondedCustomInputs[requestId] = customInput
        }
        if (!optionIds.isNullOrEmpty()) {
            respondedOptionIds[requestId] = optionIds
        }
    }

    private val checkpointsBySession = mutableMapOf<String, MutableList<CheckpointInfo>>()
    val restoredCheckpoints = mutableListOf<Pair<String, String>>()

    override suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo> =
        checkpointsBySession[sessionId]?.toList().orEmpty()

    override suspend fun createCheckpoint(sessionId: String, label: String?): CheckpointInfo {
        val list = checkpointsBySession.getOrPut(sessionId) { mutableListOf() }
        val info = CheckpointInfo(
            id = "cp_${list.size + 1}",
            sessionId = sessionId,
            label = label ?: "手动快照 #${list.size + 1}",
            commitSha = "a1b2c3d4e5f6",
            createdAt = 1_700_000_000_000L,
        )
        list.add(0, info)
        return info
    }

    override suspend fun restoreCheckpoint(sessionId: String, checkpointId: String) {
        restoredCheckpoints.add(sessionId to checkpointId)
    }

    var lastUsageSummaryDays: Int? = null
    var lastUsageSummaryForceRefresh: Boolean = false
    var lastUsageQuotaForceRefresh: Boolean = false
    var customUsageSummaryProvider: ((Int) -> UsageSummaryResult)? = null
    var customUsageQuota: UsageQuotaResult? = null
    var customProxyUsage: ProxyUsageResult? = null
    var failUsageSummary: Boolean = false

    override suspend fun fetchUsageSummary(
        days: Int,
        engineId: String?,
        forceRefresh: Boolean,
    ): UsageSummaryResult {
        lastUsageSummaryDays = days
        lastUsageSummaryForceRefresh = forceRefresh
        if (failUsageSummary) {
            throw RuntimeException("simulated usage summary failure")
        }
        customUsageSummaryProvider?.let { return it(days) }
        val todayTotals = UsageTotals(
            inputTokens = 40_000L,
            outputTokens = 10_000L,
            cacheReadTokens = 250_000L,
            cacheWriteTokens = 15_000L,
            totalTokens = 315_000L,
            requests = 12,
            estimatedCostUsd = 0.62,
        )
        val yesterdayTotals = UsageTotals(
            inputTokens = 30_000L,
            outputTokens = 8_000L,
            cacheReadTokens = 200_000L,
            cacheWriteTokens = 12_000L,
            totalTokens = 250_000L,
            requests = 10,
            estimatedCostUsd = 0.48,
        )
        val todayEngines = listOf(
            EngineUsageEntry(
                engineId = "claude",
                supported = true,
                inputTokens = 40_000L,
                outputTokens = 10_000L,
                cacheReadTokens = 250_000L,
                cacheWriteTokens = 15_000L,
                totalTokens = 315_000L,
                requests = 12,
                estimatedCostUsd = 0.62,
            ),
        )
        val todayModels = listOf(
            ModelUsageEntry(
                model = "claude-opus-4-6",
                engineId = "claude",
                inputTokens = 40_000L,
                outputTokens = 10_000L,
                cacheReadTokens = 250_000L,
                cacheWriteTokens = 15_000L,
                totalTokens = 315_000L,
                requests = 12,
                estimatedCostUsd = 0.62,
            ),
        )
        val todaySummary = TodayUsageSummary(
            date = "2026-11-19",
            totals = todayTotals,
            yesterdayTotals = yesterdayTotals,
            activeSessions = 3,
            byEngine = todayEngines,
            byModel = todayModels,
            hourly = listOf(
                HourlyUsageEntry(
                    hour = 10,
                    inputTokens = 15_000L,
                    outputTokens = 4_000L,
                    cacheReadTokens = 90_000L,
                    cacheWriteTokens = 6_000L,
                    totalTokens = 115_000L,
                    requests = 5,
                    estimatedCostUsd = 0.22,
                ),
                HourlyUsageEntry(
                    hour = 14,
                    inputTokens = 25_000L,
                    outputTokens = 6_000L,
                    cacheReadTokens = 160_000L,
                    cacheWriteTokens = 9_000L,
                    totalTokens = 200_000L,
                    requests = 7,
                    estimatedCostUsd = 0.40,
                ),
            ),
        )
        return if (days <= 1) {
            UsageSummaryResult(
                days = 1,
                generatedAt = 1_700_000_000_000L,
                todayDate = "2026-11-19",
                totals = todayTotals,
                today = todaySummary,
                daily = listOf(
                    DailyUsageEntry(
                        date = "2026-11-19",
                        inputTokens = 40_000L,
                        outputTokens = 10_000L,
                        cacheReadTokens = 250_000L,
                        cacheWriteTokens = 15_000L,
                        totalTokens = 315_000L,
                        requests = 12,
                        estimatedCostUsd = 0.62,
                    ),
                ),
                byEngine = todayEngines,
                byModel = todayModels,
            )
        } else {
            UsageSummaryResult(
                days = days,
                generatedAt = 1_700_000_000_000L,
                todayDate = "2026-11-19",
                totals = UsageTotals(
                    inputTokens = 120_000L,
                    outputTokens = 30_000L,
                    cacheReadTokens = 850_000L,
                    cacheWriteTokens = 40_000L,
                    totalTokens = 1_040_000L,
                    requests = 42,
                    estimatedCostUsd = 1.86,
                ),
                today = todaySummary,
                daily = listOf(
                    DailyUsageEntry(
                        date = "2026-11-18",
                        inputTokens = 80_000L,
                        outputTokens = 20_000L,
                        cacheReadTokens = 600_000L,
                        cacheWriteTokens = 25_000L,
                        totalTokens = 725_000L,
                        requests = 30,
                        estimatedCostUsd = 1.24,
                    ),
                    DailyUsageEntry(
                        date = "2026-11-19",
                        inputTokens = 40_000L,
                        outputTokens = 10_000L,
                        cacheReadTokens = 250_000L,
                        cacheWriteTokens = 15_000L,
                        totalTokens = 315_000L,
                        requests = 12,
                        estimatedCostUsd = 0.62,
                    ),
                ),
                byEngine = listOf(
                    EngineUsageEntry(
                        engineId = "claude",
                        supported = true,
                        inputTokens = 120_000L,
                        outputTokens = 30_000L,
                        cacheReadTokens = 850_000L,
                        cacheWriteTokens = 40_000L,
                        totalTokens = 1_040_000L,
                        requests = 42,
                        estimatedCostUsd = 1.86,
                    ),
                ),
                byModel = listOf(
                    ModelUsageEntry(
                        model = "claude-opus-4-6",
                        engineId = "claude",
                        inputTokens = 120_000L,
                        outputTokens = 30_000L,
                        cacheReadTokens = 850_000L,
                        cacheWriteTokens = 40_000L,
                        totalTokens = 1_040_000L,
                        requests = 42,
                        estimatedCostUsd = 1.86,
                    ),
                ),
            )
        }
    }

    override suspend fun fetchUsageQuota(forceRefresh: Boolean): UsageQuotaResult {
        lastUsageQuotaForceRefresh = forceRefresh
        customUsageQuota?.let { return it }
        return UsageQuotaResult(
            generatedAt = 1_700_000_000_000L,
            windows = listOf(
                QuotaWindowInfo(
                    id = "claude:5h",
                    engineId = "claude",
                    windowKind = "five_hour",
                    label = "Claude · 5 小时窗口",
                    source = "estimated",
                    active = true,
                    usedTokens = 420_000L,
                    estimatedCostUsd = 0.75,
                    burnRateTokensPerMin = 3_500.0,
                    windowMinutes = 300,
                    resetsAt = 1_700_007_200_000L,
                ),
                QuotaWindowInfo(
                    id = "codex:7d",
                    engineId = "codex",
                    windowKind = "weekly",
                    label = "Codex · 周额度",
                    source = "reported",
                    active = true,
                    usedPercent = 38.0,
                    usedTokens = 685_000L,
                    windowMinutes = 10_080,
                    resetsAt = 1_700_300_000_000L,
                ),
            ),
        )
    }

    override suspend fun fetchSessionUsage(sessionId: String): SessionUsageResult =
        SessionUsageResult(
            sessionId = sessionId,
            engineId = "claude",
            model = "claude-opus-4-6",
            supported = true,
            contextTokens = 68_400L,
            contextWindow = 200_000L,
            contextPercent = 34.2,
            cacheHitPercent = 88.0,
            lastInputTokens = 1_200L,
            lastOutputTokens = 650L,
            totals = UsageTotals(
                inputTokens = 24_000L,
                outputTokens = 8_500L,
                cacheReadTokens = 180_000L,
                cacheWriteTokens = 12_000L,
                totalTokens = 224_500L,
                requests = 9,
                estimatedCostUsd = 0.42,
            ),
        )

    override suspend fun fetchProxyUsage(): ProxyUsageResult =
        customProxyUsage ?: ProxyUsageResult(
            endpoint = "http://127.0.0.1:8317",
            reachable = true,
            exposedModels = 6,
            managementEnabled = false,
            note = "本机代理在线（如需请求统计可在 ~/.lework/config.json 配置 cpaManagementKey）",
        )

    var gitStatusOverride: GitStatusResult? = null
    var gitDiffOverride: GitDiffResult? = null
    val gitStageCalls = mutableListOf<Triple<String, String?, Boolean?>>()
    val gitUnstageCalls = mutableListOf<Triple<String, String?, Boolean?>>()
    val gitDiscardCalls = mutableListOf<Pair<String, String>>()
    val gitCommitCalls = mutableListOf<Triple<String, String, Boolean?>>()
    val gitPushCalls = mutableListOf<Pair<String, Boolean?>>()
    val gitCreatePrCalls = mutableListOf<GitCreatePrParams>()
    val gitApplyWorktreeCalls = mutableListOf<Pair<String, GitApplyWorktreeMode?>>()
    var gitMutationException: Throwable? = null
    var gitApplyWorktreeResultOverride: GitApplyWorktreeResult? = null
    var gitCreatePrUrl: String = "https://github.com/lework/demo/pull/42"

    override suspend fun fetchGitStatus(path: String): GitStatusResult =
        gitStatusOverride ?: GitStatusResult(
            path = path,
            isGitRepo = true,
            branch = "main",
            headSha = "83ae0f6",
            totalAdditions = 12,
            totalDeletions = 3,
            ahead = 0,
            behind = 0,
            hasUpstream = true,
            ghAvailable = false,
            files = listOf(
                GitChangedFileEntry(
                    path = "hub/src/server.ts",
                    status = "modified",
                    additions = 12,
                    deletions = 3,
                    staged = false,
                    unstaged = true,
                ),
            ),
        )

    override suspend fun fetchGitDiff(
        path: String,
        filePath: String?,
        baseCommitSha: String?,
    ): GitDiffResult =
        gitDiffOverride ?: GitDiffResult(
            path = path,
            filePath = filePath,
            diff = "--- a/hub/src/server.ts\n+++ b/hub/src/server.ts\n@@ -1,2 +1,2 @@\n-old line\n+new line",
            truncated = false,
        )

    override suspend fun stageGitFiles(
        path: String,
        filePath: String?,
        all: Boolean?,
    ): GitMutationStatusResult {
        gitStageCalls.add(Triple(path, filePath, all))
        gitMutationException?.let { throw it }
        val current = fetchGitStatus(path)
        val nextFiles = current.files.map { f ->
            if (all == true || f.path == filePath) f.copy(staged = true, unstaged = false) else f
        }
        val next = current.copy(files = nextFiles)
        gitStatusOverride = next
        return GitMutationStatusResult(status = next)
    }

    override suspend fun unstageGitFiles(
        path: String,
        filePath: String?,
        all: Boolean?,
    ): GitMutationStatusResult {
        gitUnstageCalls.add(Triple(path, filePath, all))
        gitMutationException?.let { throw it }
        val current = fetchGitStatus(path)
        val nextFiles = current.files.map { f ->
            if (all == true || f.path == filePath) f.copy(staged = false, unstaged = true) else f
        }
        val next = current.copy(files = nextFiles)
        gitStatusOverride = next
        return GitMutationStatusResult(status = next)
    }

    override suspend fun discardGitFile(
        path: String,
        filePath: String,
    ): GitMutationStatusResult {
        gitDiscardCalls.add(path to filePath)
        gitMutationException?.let { throw it }
        val current = fetchGitStatus(path)
        val nextFiles = current.files.filterNot { it.path == filePath }
        val next = current.copy(
            files = nextFiles,
            totalAdditions = nextFiles.sumOf { it.additions },
            totalDeletions = nextFiles.sumOf { it.deletions },
        )
        gitStatusOverride = next
        return GitMutationStatusResult(status = next)
    }

    override suspend fun commitGitChanges(
        path: String,
        message: String,
        stageAll: Boolean?,
    ): GitCommitResult {
        gitCommitCalls.add(Triple(path, message, stageAll))
        gitMutationException?.let { throw it }
        val current = fetchGitStatus(path)
        val remainingFiles = if (stageAll == true) emptyList() else current.files.filter { it.staged != true }
        val next = current.copy(
            files = remainingFiles,
            totalAdditions = remainingFiles.sumOf { it.additions },
            totalDeletions = remainingFiles.sumOf { it.deletions },
            ahead = (current.ahead ?: 0) + 1,
        )
        gitStatusOverride = next
        return GitCommitResult(
            commitSha = "9f8e7d6",
            summary = message.lineSequence().firstOrNull()?.trim().orEmpty(),
            status = next,
        )
    }

    override suspend fun pushGitBranch(
        path: String,
        setUpstream: Boolean?,
    ): GitPushResult {
        gitPushCalls.add(path to setUpstream)
        gitMutationException?.let { throw it }
        val current = fetchGitStatus(path)
        val branch = current.branch ?: "main"
        gitStatusOverride = current.copy(hasUpstream = true, ahead = 0)
        return GitPushResult(branch = branch, output = "Pushed $branch")
    }

    override suspend fun createPullRequest(
        path: String,
        title: String,
        body: String?,
        base: String?,
        draft: Boolean?,
    ): GitCreatePrResult {
        gitCreatePrCalls.add(GitCreatePrParams(path = path, title = title, body = body, base = base, draft = draft))
        gitMutationException?.let { throw it }
        return GitCreatePrResult(url = gitCreatePrUrl, title = title)
    }

    override suspend fun applySessionWorktree(
        sessionId: String,
        mode: GitApplyWorktreeMode?,
    ): GitApplyWorktreeResult {
        gitApplyWorktreeCalls.add(sessionId to mode)
        gitMutationException?.let { throw it }
        gitApplyWorktreeResultOverride?.let { return it }
        val wt = sessions.firstOrNull { it.id == sessionId }?.worktree
        return GitApplyWorktreeResult(
            ok = true,
            branch = wt?.branch ?: "lework/task",
            baseBranch = wt?.baseBranch ?: "main",
            mergedCommitSha = "c0ffee1",
            message = "已将独立分支「${wt?.branch ?: "lework/task"}」合并至「${wt?.baseBranch ?: "main"}」(c0ffee1)",
        )
    }

    private fun buildNotificationSnapshot(): NotificationConfigSnapshot = NotificationConfigSnapshot(
        settings = notificationSettings,
        channels = notificationChannels.toList(),
        supportedChannelTypes = listOf(
            NotificationChannelTypeMeta(
                type = NotificationChannelType.FEISHU,
                label = "飞书机器人",
                description = "飞书群自定义机器人 Webhook",
                requiresUrl = true,
                supportsSecret = true,
                requiresBotToken = false,
            ),
            NotificationChannelTypeMeta(
                type = NotificationChannelType.WECOM,
                label = "企业微信机器人",
                description = "企业微信群机器人 Webhook",
                requiresUrl = true,
                supportsSecret = false,
                requiresBotToken = false,
            ),
            NotificationChannelTypeMeta(
                type = NotificationChannelType.TELEGRAM,
                label = "Telegram Bot",
                description = "Telegram Bot API",
                requiresUrl = false,
                supportsSecret = false,
                requiresBotToken = true,
            ),
            NotificationChannelTypeMeta(
                type = NotificationChannelType.BARK,
                label = "Bark",
                description = "iOS / macOS Bark 推送",
                requiresUrl = true,
                supportsSecret = false,
                requiresBotToken = false,
            ),
            NotificationChannelTypeMeta(
                type = NotificationChannelType.WEBHOOK,
                label = "通用 Webhook",
                description = "HTTP POST JSON 回调",
                requiresUrl = true,
                supportsSecret = true,
                requiresBotToken = false,
            ),
        ),
        activeWatchedHostSessions = activeWatchedHostSessionsCount,
        connectedClientCount = 1,
        recentDeliveries = notificationDeliveries.toList(),
    )

    override suspend fun fetchNotificationConfig(): NotificationConfigSnapshot {
        if (!notificationSupported) {
            throw dev.lework.transport.RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.getConfig not supported")
        }
        return buildNotificationSnapshot()
    }

    override suspend fun updateNotificationSettings(
        patch: NotificationSettingsPatch,
    ): NotificationConfigSnapshot {
        if (!notificationSupported) {
            throw dev.lework.transport.RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.updateSettings not supported")
        }
        notificationSettings = notificationSettings.copy(
            enabled = patch.enabled ?: notificationSettings.enabled,
            clientPushEnabled = patch.clientPushEnabled ?: notificationSettings.clientPushEnabled,
            events = patch.events ?: notificationSettings.events,
            approvalDelayMs = patch.approvalDelayMs ?: notificationSettings.approvalDelayMs,
            minTurnDurationMs = patch.minTurnDurationMs ?: notificationSettings.minTurnDurationMs,
            watchHostSessions = patch.watchHostSessions ?: notificationSettings.watchHostSessions,
        )
        return buildNotificationSnapshot()
    }

    override suspend fun upsertNotificationChannel(
        input: NotificationChannelInput,
    ): NotificationUpsertChannelResult {
        if (!notificationSupported) {
            throw dev.lework.transport.RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.upsertChannel not supported")
        }
        val id = input.id?.takeIf { it.isNotBlank() } ?: "ch_fake_${notificationChannels.size + 1}"
        val existing = notificationChannels.firstOrNull { it.id == id }
        val summary = NotificationChannelSummary(
            id = id,
            name = input.name.trim(),
            type = input.type,
            enabled = input.enabled,
            events = input.events ?: existing?.events.orEmpty(),
            endpointPreview = input.url?.trim()?.takeIf { it.isNotEmpty() }
                ?: input.chatId?.trim()?.takeIf { it.isNotEmpty() }?.let { "Chat $it" }
                ?: "",
            url = input.url?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.url,
            chatId = input.chatId?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.chatId,
            apiBaseUrl = input.apiBaseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.apiBaseUrl,
            hasSecret = if (input.clearSecret == true) {
                false
            } else {
                !input.secret.isNullOrBlank() || (existing?.hasSecret == true)
            },
            hasBotToken = !input.botToken.isNullOrBlank() || (existing?.hasBotToken == true),
            lastDelivery = existing?.lastDelivery,
        )
        val idx = notificationChannels.indexOfFirst { it.id == id }
        if (idx >= 0) notificationChannels[idx] = summary else notificationChannels.add(summary)
        return NotificationUpsertChannelResult(channel = summary, snapshot = buildNotificationSnapshot())
    }

    override suspend fun removeNotificationChannel(channelId: String): NotificationConfigSnapshot {
        if (!notificationSupported) {
            throw dev.lework.transport.RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.removeChannel not supported")
        }
        notificationChannels.removeAll { it.id == channelId }
        return buildNotificationSnapshot()
    }

    override suspend fun sendNotificationTest(
        channelId: String?,
        includeClientPush: Boolean?,
    ): NotificationTestResult {
        if (!notificationSupported) {
            throw dev.lework.transport.RpcCallException(ErrorCode.METHOD_NOT_FOUND, "notification.test not supported")
        }
        val target = channelId?.let { id -> notificationChannels.firstOrNull { it.id == id } }
        val ok = !notificationTestShouldFail
        val rec = NotificationDeliveryRecord(
            id = "dlv_fake_${notificationDeliveries.size + 1}",
            ts = 1_700_000_000_000L,
            alertKind = NotificationAlertKind.TEST,
            targetId = target?.id ?: "client_push",
            targetName = target?.name ?: "客户端系统通知",
            targetType = target?.type?.name?.lowercase() ?: "client",
            ok = ok,
            title = "Lework 通知测试 · ${hubInfo.name}",
            detail = if (ok) "测试推送已送达" else null,
            error = if (ok) null else (notificationTestErrorMessage ?: "推送测试失败"),
        )
        notificationDeliveries.add(0, rec)
        if (target != null) {
            val idx = notificationChannels.indexOfFirst { it.id == target.id }
            if (idx >= 0) {
                notificationChannels[idx] = target.copy(lastDelivery = rec)
            }
        }
        if (includeClientPush == true || (channelId == null && notificationSettings.clientPushEnabled)) {
            emitAlert(
                NotificationAlert(
                    id = "ntf_fake_test_${notificationDeliveries.size}",
                    kind = NotificationAlertKind.TEST,
                    urgency = NotificationUrgency.NORMAL,
                    title = "Lework 通知测试 · ${hubInfo.name}",
                    body = "桌面端与第三方通道通知已连通，点击可直接回到 Lework。",
                    hubId = hubInfo.id,
                    hubName = hubInfo.name,
                    deepLink = "lework://session?hubId=${hubInfo.id}",
                    ts = 1_700_000_000_000L,
                ),
            )
        }
        return NotificationTestResult(
            ok = ok,
            deliveredCount = if (ok) 1 else 0,
            results = listOf(rec),
            snapshot = buildNotificationSnapshot(),
        )
    }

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
    ): SessionMeta {
        createSessionInTopicCalls.add(Triple(topicId, topicRole, topicIntent))
        createSessionSkipContextCalls.add(skipTopicContext)
        val base = createSession(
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
        val bound = base.copy(topicId = topicId, topicRole = topicRole)
        val idx = sessions.indexOfFirst { it.id == bound.id }
        if (idx >= 0) sessions[idx] = bound
        return bound
    }

    override suspend fun listTopics(
        workspace: String?,
        includeArchived: Boolean,
    ): List<TopicSummary> = fakeTopics
        .filter { includeArchived || it.status == TopicStatus.ACTIVE }
        .filter { workspace.isNullOrBlank() || it.primaryWorkspace == workspace }
        .map { it.toSummary() }

    override suspend fun getTopic(topicId: String): TopicDetail {
        val t = fakeTopics.firstOrNull { it.id == topicId }
            ?: throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found: $topicId")
        val boundSessions = sessions.filter { it.topicId == topicId }
        return t.copy(sessions = boundSessions, sessionCount = boundSessions.size)
    }

    override suspend fun createTopic(params: TopicCreateParams): TopicMutationResult {
        val detail = TopicDetail(
            id = "topic_fake_${fakeTopics.size + 1}",
            title = params.title,
            goal = params.goal,
            primaryWorkspace = params.primaryWorkspace,
            linkedWorkspaces = params.linkedWorkspaces.orEmpty(),
            briefPath = params.briefPath,
            status = TopicStatus.ACTIVE,
            pinned = params.pinned == true,
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_000_000L,
        )
        fakeTopics.add(detail)
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicMutationResult(topic = detail, topics = summaries)
    }

    override suspend fun updateTopic(params: TopicUpdateParams): TopicMutationResult {
        val idx = fakeTopics.indexOfFirst { it.id == params.topicId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found")
        val prev = fakeTopics[idx]
        val updated = prev.copy(
            title = params.title ?: prev.title,
            goal = params.goal ?: prev.goal,
            primaryWorkspace = params.primaryWorkspace ?: prev.primaryWorkspace,
            linkedWorkspaces = params.linkedWorkspaces ?: prev.linkedWorkspaces,
            briefPath = if (params.clearBriefPath == true) null else (params.briefPath ?: prev.briefPath),
            briefContent = params.briefContent ?: prev.briefContent,
            decisions = if (params.clearLegacyTracked == true) emptyList() else prev.decisions,
            items = if (params.clearLegacyTracked == true) emptyList() else prev.items,
            status = params.status ?: prev.status,
            pinned = params.pinned ?: prev.pinned,
            updatedAt = prev.updatedAt + 100L,
        )
        fakeTopics[idx] = updated
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicMutationResult(topic = updated, topics = summaries)
    }

    override suspend fun deleteTopic(topicId: String): TopicDeleteResult {
        fakeTopics.removeAll { it.id == topicId }
        for (i in sessions.indices) {
            if (sessions[i].topicId == topicId) {
                sessions[i] = sessions[i].copy(topicId = null, topicRole = null)
            }
        }
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicDeleteResult(ok = true, topics = summaries)
    }

    override suspend fun bindSessionToTopic(
        sessionId: String,
        topicId: String?,
        role: TopicRole?,
        clearRole: Boolean?,
    ): TopicBindSessionResult {
        val idx = sessions.indexOfFirst { it.id == sessionId }
        val prev = if (idx >= 0) sessions[idx] else SessionMeta(
            id = sessionId,
            engineId = "claude",
            cwd = "/workspace/lework",
            title = "Session",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
        )
        val effectiveRole = when {
            topicId == null -> null
            clearRole == true -> null
            else -> role
        }
        val next = prev.copy(topicId = topicId, topicRole = effectiveRole)
        if (idx >= 0) sessions[idx] = next else sessions.add(next)
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicBindSessionResult(session = next, topics = summaries)
    }

    override suspend fun upsertTopicDecision(
        topicId: String,
        decision: TopicDecisionInput,
    ): TopicUpsertDecisionResult {
        val idx = fakeTopics.indexOfFirst { it.id == topicId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found")
        val prev = fakeTopics[idx]
        val d = TopicDecision(
            id = decision.id ?: "dec_fake_${prev.decisions.size + 1}",
            title = decision.title,
            summary = decision.summary,
            status = decision.status ?: TopicDecisionStatus.ACTIVE,
            rationale = decision.rationale,
            evidence = decision.evidence.orEmpty(),
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_001_000L,
        )
        val nextDecs = prev.decisions.filterNot { it.id == d.id } + d
        val updated = prev.copy(decisions = nextDecs, decisionCount = nextDecs.size, updatedAt = prev.updatedAt + 100L)
        fakeTopics[idx] = updated
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicUpsertDecisionResult(decision = d, topic = updated, topics = summaries)
    }

    override suspend fun deleteTopicDecision(topicId: String, decisionId: String): TopicDeleteChildResult {
        val idx = fakeTopics.indexOfFirst { it.id == topicId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found")
        val prev = fakeTopics[idx]
        val nextDecs = prev.decisions.filterNot { it.id == decisionId }
        val updated = prev.copy(decisions = nextDecs, decisionCount = nextDecs.size)
        fakeTopics[idx] = updated
        val summaries = fakeTopics.map { it.toSummary() }
        return TopicDeleteChildResult(ok = true, topic = updated, topics = summaries)
    }

    override suspend fun upsertTopicItem(
        topicId: String,
        item: TopicItemInput,
    ): TopicUpsertItemResult {
        val idx = fakeTopics.indexOfFirst { it.id == topicId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found")
        val prev = fakeTopics[idx]
        val created = TopicItem(
            id = item.id ?: "item_fake_${prev.items.size + 1}",
            title = item.title,
            summary = item.summary,
            kind = item.kind ?: TopicItemKind.FOLLOWUP,
            priority = item.priority ?: TopicItemPriority.P1,
            status = item.status ?: TopicItemStatus.IN_PROGRESS,
            waitingFor = item.waitingFor,
            blockedByIds = item.blockedByIds.orEmpty(),
            acceptanceCriteria = item.acceptanceCriteria,
            evidence = item.evidence.orEmpty(),
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_001_000L,
        )
        val nextItems = prev.items.filterNot { it.id == created.id } + created
        val updated = prev.copy(
            items = nextItems,
            openItemCount = nextItems.count { it.status != TopicItemStatus.DONE },
            doneItemCount = nextItems.count { it.status == TopicItemStatus.DONE },
            pendingVerifyCount = nextItems.count { it.status == TopicItemStatus.PENDING_VERIFY },
            updatedAt = prev.updatedAt + 100L,
        )
        fakeTopics[idx] = updated
        val summaries = fakeTopics.map { it.toSummary() }
        _topicUpdates.tryEmit(summaries)
        return TopicUpsertItemResult(
            item = created,
            unlockedItemIds = fakeUnlockedItemIdsOnUpsert,
            topic = updated,
            topics = summaries,
        )
    }

    override suspend fun deleteTopicItem(topicId: String, itemId: String): TopicDeleteChildResult {
        val idx = fakeTopics.indexOfFirst { it.id == topicId }
        if (idx < 0) throw dev.lework.transport.RpcCallException(ErrorCode.NOT_FOUND, "Topic not found")
        val prev = fakeTopics[idx]
        val nextItems = prev.items.filterNot { it.id == itemId }
        val updated = prev.copy(items = nextItems, openItemCount = nextItems.count { it.status != TopicItemStatus.DONE })
        fakeTopics[idx] = updated
        val summaries = fakeTopics.map { it.toSummary() }
        return TopicDeleteChildResult(ok = true, topic = updated, topics = summaries)
    }

    override suspend fun composeTopicContext(
        topicId: String,
        intent: TopicIntent?,
        includeBrief: Boolean?,
        focus: String?,
    ): TopicContextPreview {
        composeTopicContextCalls.add(topicId to intent)
        val t = fakeTopics.firstOrNull { it.id == topicId }
        val effIntent = intent ?: TopicIntent.GENERAL
        return TopicContextPreview(
            topicId = topicId,
            topicTitle = t?.title ?: "Topic",
            intent = effIntent,
            promptPrefix = "<topic_context intent=\"${effIntent.name.lowercase()}\">\n# ${t?.title ?: "Topic"}\n</topic_context>",
            decisionCount = t?.decisions?.size ?: 0,
            itemCount = t?.items?.count { it.status != TopicItemStatus.DONE } ?: 0,
            briefPath = t?.briefPath,
        )
    }

    override suspend fun extractTopicUpdates(topicId: String, sessionId: String): TopicExtractedUpdates =
        fakeDistillUpdates ?: TopicExtractedUpdates(
            topicId = topicId,
            sessionId = sessionId,
            sessionTitle = sessions.firstOrNull { it.id == sessionId }?.title ?: "Session",
            decisions = listOf(
                TopicExtractedDecisionDraft(
                    title = "统一采用渐进式专题模型",
                    summary = "目录内专题与独立会话按最近活跃时间平权并列",
                    status = TopicDecisionStatus.ACTIVE,
                ),
            ),
            items = listOf(
                TopicExtractedItemDraft(
                    title = "补充移动端专题抽屉回归测试",
                    priority = TopicItemPriority.P1,
                    status = TopicItemStatus.IN_PROGRESS,
                ),
            ),
        )

    override suspend fun discoverTopicBriefs(workspace: String?): List<DiscoveredTopicBrief> = fakeDiscoveredBriefs

    override suspend fun syncTopicContextToSession(
        topicId: String,
        sessionId: String,
        intent: TopicIntent?,
        focus: String?,
        clear: Boolean?,
    ): TopicSyncToSessionResult {
        syncTopicToSessionCalls.add(Triple(topicId, sessionId, clear))
        if (clear == true) {
            return TopicSyncToSessionResult(ok = true, cleared = true, preview = null)
        }
        val preview = composeTopicContext(topicId = topicId, intent = intent, includeBrief = true, focus = focus)
        return TopicSyncToSessionResult(ok = true, cleared = false, preview = preview)
    }

    override suspend fun disconnect() {
        disconnectCallCount++
        val wasConnected = wsConnected
        wsConnected = false
        if (wasConnected && emitDisconnectOnClientClose) {
            _disconnected.tryEmit("Connection closed")
        }
    }
}
