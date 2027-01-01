@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package dev.lework.store

import dev.lework.platform.*
import dev.lework.protocol.*
import dev.lework.security.HubAttestation
import dev.lework.security.HubTrust
import dev.lework.security.hubBaseUrlOfWs
import dev.lework.security.hubWsUrlOf
import dev.lework.security.isSafeExternalLink
import dev.lework.security.isTrustedOAuthUrl
import dev.lework.security.normalizeHubBaseUrl
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.DEFAULT_QUICK_ACTION_TIMEOUT_MS
import dev.lework.transport.HubRpcClient
import dev.lework.transport.HubTransport
import dev.lework.transport.HubTrustException
import dev.lework.transport.MAX_QUICK_ACTION_TIMEOUT_MS
import dev.lework.transport.MIN_QUICK_ACTION_TIMEOUT_MS
import dev.lework.transport.RpcCallException
import dev.lework.transport.SharedHubHttpClients
import dev.lework.ui.ConsoleThemeMode
import io.ktor.http.encodeURLParameter
import kotlin.io.encoding.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class ConsoleStore(
    private val scope: CoroutineScope,
    rpc: HubTransport = HubRpcClient(scope),
    private val transportFactory: ((CoroutineScope) -> HubTransport)? = null,
) {
    private val primaryRpc: HubTransport = rpc
    companion object {
        internal const val SEAMLESS_CONTINUE_PROMPT =
            "网络已恢复，请基于刚才的进度继续完成上一轮未完成的任务。"
        private const val ERROR_AGGREGATION_WINDOW_MS = 120_000L
        private const val DUPLICATE_ERROR_DEDUP_MS = 2_000L
        internal const val BONJOUR_AUTO_RETRY_COOLDOWN_MS = 5_000L
        internal const val MAX_CONSECUTIVE_BONJOUR_AUTO_RETRIES = 3
        internal const val DESKTOP_MIN_UNFOCUSED_MS_FOR_RESUME = 1_500L
        internal const val FOREGROUND_RESUME_COOLDOWN_MS = 2_000L
        private const val MOBILE_RESUME_PROBE_MS = 2_000L
        private const val RESUME_HANDSHAKE_MS = 8_000L
        private const val RESUME_SNAPSHOT_MS = 8_000L
        private const val RESUME_ATTEMPT_MS = 24_000L
        internal const val OAUTH_EXPIRED_RETRY_DELAY_MS = 1_500L
        internal const val MAX_CONSECUTIVE_OAUTH_EXPIRED_RESTARTS = 4
        const val APP_UPDATE_CHECK_INTERVAL_MS = 2L * 60L * 60L * 1_000L
        private const val PRIMARY_PLACEHOLDER_HUB_ID = "__primary__"
        private const val STAGGERED_BG_RESUME_DELAY_MS = 350L
        private const val MAX_PERSISTED_UNREAD_KEYS = 200
        private const val MANUAL_CANCEL_SUPPRESS_MS = 30_000L
    }

    private val canSpawnAdditionalTransports: Boolean =
        transportFactory != null || primaryRpc is HubRpcClient

    private fun bindReminders(client: HubRpcClient) {
        client.remindersEnabled = _state.map {
            it.notificationCenter.run { localEnabled && localPermission == LocalNotificationPermission.GRANTED }
        }.distinctUntilChanged()
    }

    private val hostPool = MultiHostConnectionPool(
        scope = scope,
        createTransport = transportFactory ?: { s ->
            HubRpcClient(
                scope = s,
                probeClient = SharedHubHttpClients.probeClient,
                secureClient = SharedHubHttpClients.secureClient,
            ).also(::bindReminders)
        },
    )

    /** Dynamically routes all active workspace RPCs to the currently focused Hub host. */
    private val rpc: HubTransport
        get() {
            val activeHub = _state.value.effectiveActiveHostId
            return if (activeHub != null) hostPool.transportFor(activeHub) ?: primaryRpc else primaryRpc
        }

    internal fun transportForHost(hubId: String?): HubTransport =
        hubId?.takeIf { it.isNotBlank() }?.let { hostPool.transportFor(it) } ?: rpc

    private val initialPrefs = loadSessionPrefs()
    private val _state = MutableStateFlow(
        ConsoleUiState(
            selectedEngineId = initialPrefs.engineId,
            selectedProviderId = initialPrefs.providerId,
            selectedModelId = initialPrefs.modelId,
            selectedEffort = parseEffort(initialPrefs.reasoningEffort),
            selectedMode = parseMode(initialPrefs.mode),
            lastModelByEngine = initialPrefs.lastModelByEngine,
            favoriteModelKeys = initialPrefs.favoriteModelKeys,
            pinnedSessionIds = initialPrefs.pinnedSessionIds,
            pinnedPortals = sanitizePinnedPortals(initialPrefs.pinnedPortals),
            unreadSessionKeys = initialPrefs.unreadSessionKeys.toSet(),
            sidebarGroupingMode = if (initialPrefs.sidebarGroupByProject) {
                SidebarGroupingMode.PROJECT
            } else {
                SidebarGroupingMode.TIME
            },
            themeMode = ConsoleThemeMode.fromWire(initialPrefs.themeMode),
            autoDetectClipboardShare = initialPrefs.autoDetectClipboardShare,
            collapsedProjectGroupKeys = initialPrefs.collapsedProjectGroupKeys.toSet(),
            selectedWorkspacePath = initialPrefs.workspacePath,
            currentBrowsePath = initialPrefs.workspacePath,
            appUpdate = AppUpdateState(
                currentVersion = currentAppVersionString(),
                dismissedTag = initialPrefs.dismissedUpdateTag,
            ),
            notificationCenter = NotificationCenterUiState(
                localEnabled = initialPrefs.localNotificationsEnabled,
                notifyWhenFocusedOtherSession = initialPrefs.notifyWhenFocusedOtherSession,
            ),
        ),
    )
    val state: StateFlow<ConsoleUiState> = _state.asStateFlow()
    internal val mobileAccounts = MobileAccounts(_state, ::transportForHost)
    internal val hostServices = HostServices(scope, _state, hostPool)
    internal val sharing = ConversationSharing(scope, state, hostPool::transportFor)
    internal val topicController = TopicController(
        scope = scope,
        state = _state,
        transportForHost = ::transportForHost,
        startCleanDraftInWorkspace = { path, hostId -> startNewDraftInWorkspace(path, hostId) },
    )
    internal val sessionFork = SessionForkController(
        scope = scope,
        workspace = state,
        transportForHost = ::transportForHost,
        ensureConnected = { targetHostId ->
            val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
            if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                ensureConnectedForSend(forceReconnect = false)
            }
        },
        onForkCreated = { result, targetHostId ->
            applyForkedSessionResult(result, targetHostId)
        },
        onLegacyFork = { session, targetHostId, title ->
            forkSessionDirect(session, targetHostId, title)
        },
    )

    /**
     * Root UI chrome state with high-frequency transcript mutations stripped out so streaming token
     * deltas never trigger recomposition across `DesktopSidebar`, header, or composer chrome.
     */
    private val _chromeState = MutableStateFlow(_state.value.withoutTranscriptsForChrome())
    val chromeState: StateFlow<ConsoleUiState> = _chromeState.asStateFlow()

    /** Dedicated stream for ONLY the currently visible session transcript. */
    private val _activeTranscript = MutableStateFlow(SessionTranscript())
    val activeTranscript: StateFlow<SessionTranscript> = _activeTranscript.asStateFlow()

    /** Cross-host isolated transcript cache with bounded LRU eviction (Desktop: 24, Mobile: 8). */
    private val transcriptsByHostSession = LinkedHashMap<HostSessionKey, SessionTranscript>()
    private val transcriptLru = TranscriptLruTracker {
        if (isDesktopPlatform()) MAX_CACHED_TRANSCRIPTS_DESKTOP else MAX_CACHED_TRANSCRIPTS_MOBILE
    }
    private val deltaThrottler = DeltaThrottleController(STREAM_DELTA_BATCH_WINDOW_MS)
    private var deltaFlushJob: Job? = null
    private var backgroundMultiHostJob: Job? = null

    private var discoverJob: Job? = null
    private var oauthPollJob: Job? = null
    private var tsnetPollJob: Job? = null
    private var resumeJob: Job? = null
    private var networkHandoffJob: Job? = null
    private var activeTurnSyncJob: Job? = null
    private var reconnectRetryJob: Job? = null
    private var lastActiveTurnActivityMs: Long = 0L
    private var subscribedSessionId: String? = null
    private var subscribedHostId: String? = null
    private val warmSubscribedSessionIds = mutableSetOf<String>()
    private var subscribeSeqToken: Long = 0L

    private data class PendingCatchUpEntry(
        val token: Long,
        val buffered: List<AgentEvent> = emptyList(),
    )

    private val catchUpTokenCounter = MutableStateFlow(0L)
    private val pendingCatchUps = MutableStateFlow<Map<HostSessionKey, PendingCatchUpEntry>>(emptyMap())
    private val pendingUnsubscribeJobs = MutableStateFlow<Map<HostSessionKey, Job>>(emptyMap())
    private val gapRepairInFlight = MutableStateFlow<Set<HostSessionKey>>(emptySet())
    private val attemptedGapBaseSeqByKey = MutableStateFlow<Map<HostSessionKey, Int>>(emptyMap())
    private var userManuallyPickedModel: Boolean = false
    private var userManuallyPickedEffort: Boolean = false
    private var userManuallyPickedMode: Boolean = false
    private enum class SessionSwitchKind {
        MODEL,
        EFFORT,
        MODE,
    }

    private data class PendingModelSwitch(
        val providerId: String?,
        val modelId: String?,
        val effort: ReasoningEffort,
        val mode: SessionMode,
    )

    private data class PreviousWorkspaceSnapshot(
        val connectionStatus: ConnectionStatus,
        val discoveredBaseUrl: String,
        val discoveredWsUrl: String,
        val oauthEnabled: Boolean,
        val oauthProvider: String?,
        val oauthDisplayName: String?,
        val hub: HubInfo?,
        val hostDisplayName: String,
        val authStatusText: String,
        val activeHostId: String?,
        val savedAccessToken: String?,
        val savedUserName: String?,
        val lastGoodBaseUrl: String?,
    )

    private var modelSwitchVersion: Long = 0L
    private var pendingEngineTarget: Pair<String, String>? = null
    private val pendingModelSwitchBySession = mutableMapOf<String, Pair<Long, PendingModelSwitch>>()
    private var manualPairingMode: Boolean = false
    private var previousWorkspaceSnapshot: PreviousWorkspaceSnapshot? = null
    private var pairingInFlight: Boolean = false
    private var pairingSessionEpoch: Long = 0L
    private var sshPairingJob: Job? = null
    private var pendingDeepLinkSessionId: String? = null
    private var mentionJob: Job? = null
    private var hostDirBrowseJob: Job? = null
    private var hostDirBrowseRequestToken: Long = 0L
    private var workspaceNoticeAutoClearJob: Job? = null
    private var promptNoticeAutoClearJob: Job? = null
    private var filePreviewJob: Job? = null
    private var filePreviewRequestToken: Long = 0L
    private val inlineImageThumbnailCache = LinkedHashMap<String, MarkdownImageThumbnailState>(64)
    private val inlineImageThumbnailInFlight = mutableMapOf<String, Deferred<MarkdownImageThumbnailState>>()
    private val inlineThumbnailUnsupportedHosts = mutableSetOf<String>()
    private var fsRequestToken: Long = 0L
    private var lastFailedFsEntry: FsEntry? = null
    private var lastFailedFsDirPath: String? = null
    private var appUpdateCheckJob: Job? = null
    private var appUpdateInstallJob: Job? = null
    private val sessionNavHistory = mutableListOf<HostSessionKey>()
    private var sessionNavIndex: Int = -1
    private val lastSubmittedPromptBySession = mutableMapOf<String, String>()
    private val lastErrorSignatureBySession = mutableMapOf<String, Pair<String, Long>>()
    private var consecutiveReconnectFailures: Int = 0
    private var lastForegroundDisconnect: Pair<String, Long>? = null
    private var activeUserSendOrRetryDepth: Int = 0
    private var subagentInspectJob: Job? = null
    private var subagentInspectToken: Long = 0L
    private var subscribedSubagentId: String? = null
    private var cancellingSessionId: String? = null
    private var sendingQueuedSessionId: String? = null
    private var lastBonjourAutoRetryMs: Long = 0L
    private var consecutiveBonjourAutoRetries: Int = 0
    private var lastBackgroundAtMs: Long = 0L
    private var lastForegroundResumeAtMs: Long = 0L
    // Session updates, turn events and the stop button can arrive on different dispatchers.
    // Persist immutable snapshots so a concurrent cancellation cannot corrupt the saved set.
    private val trackedActiveSessionKeys = MutableStateFlow(initialPrefs.trackedActiveSessionKeys.toSet())
    private val manuallyCancelledSessionKeys = MutableStateFlow<Map<String, Long>>(emptyMap())

    private fun updateTracking(keys: Set<String>, activeKey: String? = null): Boolean {
        while (true) {
            val previous = trackedActiveSessionKeys.value
            val hasAlias = keys.any { it != activeKey && it in previous }
            if (!hasAlias && (activeKey == null || activeKey in previous)) return false
            val pruned = previous - keys
            val next = if (activeKey == null) pruned else pruned + activeKey
            if (trackedActiveSessionKeys.compareAndSet(previous, next)) return true
        }
    }

    private val handledAlertIds = MutableStateFlow<List<Pair<String, String>>>(emptyList())

    private fun currentEffectiveHubId(state: ConsoleUiState = _state.value): String =
        state.effectiveActiveHostId ?: PRIMARY_PLACEHOLDER_HUB_ID

    private fun protectedTranscriptKeys(state: ConsoleUiState = _state.value): Set<String> {
        val protected = HashSet<String>()
        val activeHost = currentEffectiveHubId(state)
        state.activeSessionId?.let { sid ->
            protected.add(hostScopedKey(activeHost, sid))
        }
        for (sess in state.sessions) {
            if (!sess.archived && sess.state == SessionState.WAITING_PERMISSION) {
                protected.add(hostScopedKey(activeHost, sess.id))
            }
        }
        for ((hid, host) in state.connectedHosts) {
            for (sess in host.sessions) {
                if (!sess.archived && sess.state == SessionState.WAITING_PERMISSION) {
                    protected.add(hostScopedKey(hid, sess.id))
                }
            }
        }
        return protected
    }

    /**
     * Persists a transcript into the cross-host bounded LRU cache and returns the projected
     * `sessionId -> SessionTranscript` map for the active host.
     */
    private fun storeTranscriptWithLru(
        hubId: String,
        sessionId: String,
        transcript: SessionTranscript,
        state: ConsoleUiState,
    ): Map<String, SessionTranscript> {
        val normalizedHub = hubId.ifBlank { currentEffectiveHubId(state) }
        val key = HostSessionKey(normalizedHub, sessionId)
        val storageKey = key.toStorageKey()
        transcriptsByHostSession[key] = transcript
        transcriptLru.touch(storageKey)
        val evicted = transcriptLru.computeEvictions(protectedTranscriptKeys(state) + storageKey)
        var evictedFromActive = false
        val activeHub = currentEffectiveHubId(state)
        for (evKey in evicted) {
            val (evHub, evSid) = parseHostScopedKey(evKey)
            if (evHub != null) {
                transcriptsByHostSession.remove(HostSessionKey(evHub, evSid))
                if (evHub == activeHub) {
                    evictedFromActive = true
                }
            }
        }
        if (normalizedHub != activeHub) {
            return state.transcripts
        }
        if (!evictedFromActive) {
            return state.transcripts + (sessionId to transcript)
        }
        return projectTranscriptsForHost(activeHub)
    }

    private fun projectTranscriptsForHost(hubId: String): Map<String, SessionTranscript> {
        if (transcriptsByHostSession.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, SessionTranscript>()
        for ((k, v) in transcriptsByHostSession) {
            if (k.hubId == hubId) {
                out[k.sessionId] = v
            }
        }
        return out
    }

    private fun cachedTranscriptFor(hubId: String, sessionId: String, state: ConsoleUiState = _state.value): SessionTranscript? {
        val normalizedHub = hubId.ifBlank { currentEffectiveHubId(state) }
        return transcriptsByHostSession[HostSessionKey(normalizedHub, sessionId)]
            ?: if (normalizedHub == currentEffectiveHubId(state)) state.transcripts[sessionId] else null
    }

    private fun SessionMeta.shouldStayWarmOnDesktop(): Boolean =
        !archived && (
            state == SessionState.RUNNING ||
                state == SessionState.WAITING_PERMISSION ||
                !queuedPrompts.isNullOrEmpty()
            )

    private fun nextCatchUpToken(): Long {
        while (true) {
            val cur = catchUpTokenCounter.value
            val next = cur + 1L
            if (catchUpTokenCounter.compareAndSet(cur, next)) return next
        }
    }

    private fun beginCatchUp(key: HostSessionKey): Long {
        val token = nextCatchUpToken()
        while (true) {
            val cur = pendingCatchUps.value
            val existing = cur[key]
            val nextEntry = PendingCatchUpEntry(
                token = token,
                buffered = existing?.buffered.orEmpty(),
            )
            if (pendingCatchUps.compareAndSet(cur, cur + (key to nextEntry))) {
                return token
            }
        }
    }

    private fun isCatchUpTokenCurrent(key: HostSessionKey, token: Long): Boolean =
        pendingCatchUps.value[key]?.token == token

    private fun tryBufferDuringCatchUp(key: HostSessionKey, events: List<AgentEvent>): Boolean {
        if (events.isEmpty()) return false
        while (true) {
            val cur = pendingCatchUps.value
            val entry = cur[key] ?: return false
            val combined = (entry.buffered + events).let { list ->
                if (list.size > 2048) list.takeLast(2048) else list
            }
            if (pendingCatchUps.compareAndSet(cur, cur + (key to entry.copy(buffered = combined)))) {
                return true
            }
        }
    }

    private fun finishCatchUp(key: HostSessionKey, token: Long): List<AgentEvent> {
        while (true) {
            val cur = pendingCatchUps.value
            val entry = cur[key] ?: return emptyList()
            if (entry.token != token) return emptyList()
            if (pendingCatchUps.compareAndSet(cur, cur - key)) {
                return entry.buffered
            }
        }
    }

    private fun cancelCatchUpBuffer(key: HostSessionKey) {
        pendingCatchUps.update { it - key }
        gapRepairInFlight.update { it - key }
        attemptedGapBaseSeqByKey.update { it - key }
    }

    private fun clearCatchUpTracking() {
        pendingCatchUps.value = emptyMap()
        gapRepairInFlight.value = emptySet()
        attemptedGapBaseSeqByKey.value = emptyMap()
    }

    private fun tryStartGapRepair(key: HostSessionKey, gapBaseSeq: Int): Boolean {
        while (true) {
            val inFlight = gapRepairInFlight.value
            if (key in inFlight) return false
            if (attemptedGapBaseSeqByKey.value[key] == gapBaseSeq) return false
            if (gapRepairInFlight.compareAndSet(inFlight, inFlight + key)) {
                attemptedGapBaseSeqByKey.update { it + (key to gapBaseSeq) }
                return true
            }
        }
    }

    private fun finishGapRepair(key: HostSessionKey) {
        gapRepairInFlight.update { it - key }
    }

    private fun scheduleUnsubscribeSession(
        hubId: String?,
        sessionId: String,
        transport: HubTransport,
        stillSubscribedCheck: () -> Boolean,
    ) {
        val resolvedHub = hubId?.takeIf { it.isNotBlank() } ?: currentEffectiveHubId()
        val key = HostSessionKey(resolvedHub, sessionId)
        val job = scope.launch {
            if (stillSubscribedCheck()) return@launch
            runCatching { transport.unsubscribeSession(sessionId) }
        }
        pendingUnsubscribeJobs.update { it + (key to job) }
        job.invokeOnCompletion {
            pendingUnsubscribeJobs.update { cur ->
                if (cur[key] === job) cur - key else cur
            }
        }
    }

    private suspend fun awaitPendingUnsubscribe(key: HostSessionKey) {
        val pending = pendingUnsubscribeJobs.value[key] ?: return
        if (pending.isActive) {
            withTimeoutOrNull(1_500L) { pending.join() }
        }
    }

    private fun replayBufferedAfterCatchUp(
        hubId: String,
        sessionId: String,
        key: HostSessionKey,
        catchUpToken: Long,
        appliedLastSeq: Int,
        shouldReplay: Boolean,
    ) {
        val pendingDeltas = deltaThrottler.drainFor(hostScopedKey(hubId, sessionId), epochMillis())
        val buffered = finishCatchUp(key, catchUpToken)
        if (!shouldReplay) return
        val combined = if (pendingDeltas.isEmpty()) buffered else buffered + pendingDeltas
        if (combined.isEmpty()) return
        replayBufferedEvents(hubId, sessionId, combined, afterSeqFloor = appliedLastSeq)
    }

    private fun replayBufferedEvents(
        hubId: String,
        sessionId: String,
        buffered: List<AgentEvent>,
        afterSeqFloor: Int?,
    ) {
        val filtered = if (afterSeqFloor != null && afterSeqFloor >= 0) {
            buffered.filter { ev ->
                ev.seq > afterSeqFloor ||
                    (ev is AgentEvent.PermissionRequested && ev.requestId.startsWith("tty_perm_")) ||
                    (ev is AgentEvent.PermissionResolved && ev.requestId.startsWith("tty_perm_"))
            }
        } else {
            buffered
        }
        if (filtered.isEmpty()) return
        applyIncomingEventBatch(hubId, sessionId, filtered.sortedBy { it.seq })
    }

    private fun clearAllTranscriptCaches() {
        transcriptsByHostSession.clear()
        transcriptLru.clear()
        deltaThrottler.clearAll()
        deltaFlushJob?.cancel()
        deltaFlushJob = null
        clearCatchUpTracking()
    }

    private fun releaseWarmSubscriptionsOnHost(hostId: String?, excludeSessionId: String? = null) {
        val targetTransport = transportForHost(hostId)
        val resolvedHost = hostId?.takeIf { it.isNotBlank() } ?: currentEffectiveHubId()
        val toRelease = warmSubscribedSessionIds.filter { it != excludeSessionId }
        for (sid in toRelease) {
            warmSubscribedSessionIds.remove(sid)
            cancelCatchUpBuffer(HostSessionKey(resolvedHost, sid))
            if (hostId != null) {
                hostPool.markUnsubscribed(hostId, sid)
            }
            scheduleUnsubscribeSession(resolvedHost, sid, targetTransport) {
                currentEffectiveHubId() == resolvedHost &&
                    (sid == subscribedSessionId || sid in warmSubscribedSessionIds || sid == subscribedSubagentId)
            }
        }
    }

    private fun switchSubscriptionTo(nextSessionId: String?, nextHostId: String? = _state.value.effectiveActiveHostId) {
        val prev = subscribedSessionId
        val prevHost = subscribedHostId ?: _state.value.effectiveActiveHostId
        val resolvedNextHost = nextHostId ?: _state.value.effectiveActiveHostId
        val hostChanged = prevHost != null && resolvedNextHost != null && prevHost != resolvedNextHost

        if (prev != null && prevHost != null) {
            flushPendingDeltasFor(prevHost, prev)
        }
        if (nextSessionId != null && resolvedNextHost != null) {
            flushPendingDeltasFor(resolvedNextHost, nextSessionId)
            deltaThrottler.resetWindowFor(hostScopedKey(resolvedNextHost, nextSessionId))
        }

        subscribedSessionId = nextSessionId
        subscribedHostId = resolvedNextHost
        if (nextSessionId != null && !hostChanged) {
            warmSubscribedSessionIds.remove(nextSessionId)
        }
        subscribeSeqToken++
        if (prev != nextSessionId || hostChanged) {
            clearInspectedSubagent(updateState = true)
        }
        if (hostChanged) {
            // Switching active host: release all data-plane subscriptions on the previous host so it
            // stays Control-only (zero 350ms disk/terminal polling on remote Hubs).
            if (prev != null) {
                val prevTransport = transportForHost(prevHost)
                cancelCatchUpBuffer(HostSessionKey(prevHost, prev))
                hostPool.markUnsubscribed(prevHost, prev)
                scheduleUnsubscribeSession(prevHost, prev, prevTransport) {
                    currentEffectiveHubId() == prevHost &&
                        (prev == subscribedSessionId || prev in warmSubscribedSessionIds || prev == subscribedSubagentId)
                }
            }
            releaseWarmSubscriptionsOnHost(prevHost, excludeSessionId = null)
        } else if (prev != null && prev != nextSessionId) {
            val prevMeta = _state.value.sessions.firstOrNull { it.id == prev }
            val keepWarmOnDesktop =
                isDesktopPlatform() &&
                    prevMeta != null &&
                    warmSubscribedSessionIds.size < DESKTOP_MAX_WARM_RUNNING_SESSIONS &&
                    prevMeta.shouldStayWarmOnDesktop()
            if (keepWarmOnDesktop) {
                warmSubscribedSessionIds.add(prev)
            } else {
                warmSubscribedSessionIds.remove(prev)
                val resolvedPrevHost = prevHost ?: currentEffectiveHubId()
                cancelCatchUpBuffer(HostSessionKey(resolvedPrevHost, prev))
                val prevTransport = transportForHost(prevHost)
                if (prevHost != null) {
                    hostPool.markUnsubscribed(prevHost, prev)
                }
                scheduleUnsubscribeSession(resolvedPrevHost, prev, prevTransport) {
                    currentEffectiveHubId() == resolvedPrevHost &&
                        (prev == subscribedSessionId || prev in warmSubscribedSessionIds || prev == subscribedSubagentId)
                }
            }
        }
    }

    /**
     * Hard-capped Desktop warm subscriptions: strictly scoped to the active host and capped at
     * [DESKTOP_MAX_WARM_RUNNING_SESSIONS] (3). Non-active hosts stay Control-only (`session.updated`)
     * with zero `stream.subscribe` fan-out.
     */
    private fun reconcileDesktopRunningWarmSubscriptions(sessions: List<SessionMeta> = _state.value.sessions) {
        if (!isDesktopPlatform()) return
        val activeHubId = currentEffectiveHubId()
        val activeTransport = transportForHost(activeHubId)
        val desiredRunningIds = sessions
            .filter {
                it.id != subscribedSessionId && it.shouldStayWarmOnDesktop()
            }
            .sortedBy { if (it.state == SessionState.WAITING_PERMISSION) 0 else 1 }
            .take(DESKTOP_MAX_WARM_RUNNING_SESSIONS)
            .map { it.id }
            .toSet()

        val staleWarm = warmSubscribedSessionIds.filterNot { it in desiredRunningIds || it == subscribedSessionId }
        for (sid in staleWarm) {
            warmSubscribedSessionIds.remove(sid)
            cancelCatchUpBuffer(HostSessionKey(activeHubId, sid))
            hostPool.markUnsubscribed(activeHubId, sid)
            scheduleUnsubscribeSession(activeHubId, sid, activeTransport) {
                currentEffectiveHubId() == activeHubId &&
                    (sid == subscribedSessionId || sid in warmSubscribedSessionIds || sid == subscribedSubagentId)
            }
        }

        for (sid in desiredRunningIds) {
            if (sid == subscribedSessionId || sid in warmSubscribedSessionIds) continue
            warmSubscribedSessionIds.add(sid)
            hostPool.markSubscribed(activeHubId, sid)
            val key = HostSessionKey(activeHubId, sid)
            flushPendingDeltasFor(activeHubId, sid)
            val catchUpToken = beginCatchUp(key)
            scope.launch {
                var finishedCatchUp = false
                try {
                    awaitPendingUnsubscribe(key)
                    val existing = cachedTranscriptFor(activeHubId, sid)
                    val existingLastSeq = existing?.lastSeq
                    val initialAfterSeq = if (existingLastSeq == null || existingLastSeq < 0 || existing.hasMoreAfter) {
                        -1
                    } else {
                        existingLastSeq
                    }
                    var isInitial = initialAfterSeq < 0
                    var snap = activeTransport.subscribeSession(
                        sessionId = sid,
                        afterSeq = initialAfterSeq,
                        limit = if (isInitial) 120 else null,
                    )
                    if (!isInitial && existingLastSeq != null && snap.session.lastSeq >= 0 && snap.session.lastSeq < existingLastSeq) {
                        isInitial = true
                        snap = activeTransport.subscribeSession(
                            sessionId = sid,
                            afterSeq = -1,
                            limit = 120,
                        )
                    }
                    if (snap.truncated) isInitial = true
                    if (snap.session.id != sid) return@launch
                    val scopedEvents = snap.events.filter { it.sessionId == sid }
                    var appliedLastSeq = -1
                    var stillSubscribed = false
                    _state.update { s ->
                        if (currentEffectiveHubId(s) != activeHubId) {
                            return@update s
                        }
                        if (!isCatchUpTokenCurrent(key, catchUpToken)) {
                            return@update s
                        }
                        if (sid !in warmSubscribedSessionIds && s.activeSessionId != sid) {
                            return@update s
                        }
                        stillSubscribed = true
                        val existingLatest = cachedTranscriptFor(activeHubId, sid, s)
                        val nextTranscript = if (isInitial) {
                            val built = reduceTranscriptBatch(SessionTranscript(), scopedEvents)
                                .withFallbackLatestPlan(snap.latestPlan, snap.session.updatedAt, snap.session.state)
                            val concurrentPerms = existingLatest?.pendingPermissions
                                .orEmpty()
                                .filter { it.sessionId == sid }
                            val mergedPerms = if (built.pendingPermissions.any { it.requestId.startsWith("tty_perm_") }) {
                                built.pendingPermissions
                            } else if (snap.session.state == SessionState.WAITING_PERMISSION) {
                                (built.pendingPermissions + concurrentPerms).distinctBy { it.requestId }
                            } else {
                                built.pendingPermissions
                            }
                            built.copy(
                                earliestSeq = snap.earliestSeq ?: scopedEvents.firstOrNull()?.seq,
                                hasMoreBefore = snap.hasMoreBefore == true,
                                hasMoreAfter = snap.hasMoreAfter == true,
                                pendingPermissions = mergedPerms,
                            )
                        } else {
                            var cur = reduceTranscriptBatch(existingLatest ?: SessionTranscript(), scopedEvents)
                                .syncPlanLifecycleWithSessionState(snap.session.state)
                            if (snap.session.state != SessionState.WAITING_PERMISSION &&
                                scopedEvents.none { it is AgentEvent.PermissionRequested }
                            ) {
                                cur = cur.copy(
                                    pendingPermissions = cur.pendingPermissions.filterNot { it.requestId.startsWith("tty_perm_") },
                                )
                            }
                            cur
                        }
                        val cleaned = nextTranscript.clearFinishedPermissions(snap.session)
                        appliedLastSeq = cleaned.lastSeq
                        s.copy(transcripts = storeTranscriptWithLru(activeHubId, sid, cleaned, s))
                    }
                    for (ev in scopedEvents) {
                        if (ev is AgentEvent.UserMessage && ev.text.isNotBlank()) {
                            lastSubmittedPromptBySession[sid] = ev.text
                        }
                    }
                    finishedCatchUp = true
                    replayBufferedAfterCatchUp(activeHubId, sid, key, catchUpToken, appliedLastSeq, stillSubscribed)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    warmSubscribedSessionIds.remove(sid)
                    hostPool.markUnsubscribed(activeHubId, sid)
                } finally {
                    if (!finishedCatchUp) {
                        val buffered = finishCatchUp(key, catchUpToken)
                        if (buffered.isNotEmpty() && currentEffectiveHubId() == activeHubId &&
                            (sid in warmSubscribedSessionIds || sid == _state.value.activeSessionId)
                        ) {
                            replayBufferedEvents(activeHubId, sid, buffered, afterSeqFloor = null)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleTranscriptGapRepair(
        hubId: String,
        sessionId: String,
        preGapTranscript: SessionTranscript,
        gapCeilingSeq: Int,
    ) {
        val key = HostSessionKey(hubId, sessionId)
        val gapBaseSeq = preGapTranscript.lastSeq
        if (gapBaseSeq < 0) return
        if (pendingCatchUps.value.containsKey(key)) return
        if (!tryStartGapRepair(key, gapBaseSeq)) return

        val catchUpToken = beginCatchUp(key)
        val targetTransport = transportForHost(hubId)
        scope.launch {
            var finishedCatchUp = false
            try {
                awaitPendingUnsubscribe(key)
                val snap = targetTransport.subscribeSession(
                    sessionId = sessionId,
                    afterSeq = gapBaseSeq,
                    limit = null,
                )
                if (snap.session.id != sessionId) return@launch
                val scopedEvents = snap.events.filter { it.sessionId == sessionId }
                val hasMissingInGap = scopedEvents.any { it.seq > gapBaseSeq && it.seq < gapCeilingSeq }
                val seqRegressed = snap.session.lastSeq >= 0 && snap.session.lastSeq < gapBaseSeq
                var appliedLastSeq = -1
                var shouldReplay = false

                if (seqRegressed || snap.truncated) {
                    val freshSnap = if (seqRegressed) {
                        targetTransport.subscribeSession(sessionId = sessionId, afterSeq = -1, limit = 220)
                    } else {
                        snap
                    }
                    if (freshSnap.session.id != sessionId) return@launch
                    val freshEvents = freshSnap.events.filter { it.sessionId == sessionId }
                    _state.update { s ->
                        if (currentEffectiveHubId(s) != hubId) return@update s
                        if (!isCatchUpTokenCurrent(key, catchUpToken)) return@update s
                        if (sessionId != s.activeSessionId && !(isDesktopPlatform() && sessionId in warmSubscribedSessionIds)) {
                            return@update s
                        }
                        shouldReplay = true
                        val built = reduceTranscriptBatch(SessionTranscript(), freshEvents)
                            .withFallbackLatestPlan(freshSnap.latestPlan, freshSnap.session.updatedAt, freshSnap.session.state)
                            .copy(
                                earliestSeq = freshSnap.earliestSeq ?: freshEvents.firstOrNull()?.seq,
                                hasMoreBefore = freshSnap.hasMoreBefore == true,
                                hasMoreAfter = freshSnap.hasMoreAfter == true,
                                loadingOlder = false,
                            )
                            .clearFinishedPermissions(freshSnap.session)
                        appliedLastSeq = built.lastSeq
                        s.copy(transcripts = storeTranscriptWithLru(hubId, sessionId, built, s))
                    }
                } else if (hasMissingInGap) {
                    _state.update { s ->
                        if (currentEffectiveHubId(s) != hubId) return@update s
                        if (!isCatchUpTokenCurrent(key, catchUpToken)) return@update s
                        if (sessionId != s.activeSessionId && !(isDesktopPlatform() && sessionId in warmSubscribedSessionIds)) {
                            return@update s
                        }
                        val currentCached = cachedTranscriptFor(hubId, sessionId, s)
                        if (currentCached?.hasMoreAfter == true) return@update s
                        shouldReplay = true
                        val baseForRepair = if (
                            currentCached != null &&
                            currentCached.earliestSeq != null &&
                            preGapTranscript.earliestSeq != null &&
                            currentCached.earliestSeq < preGapTranscript.earliestSeq
                        ) {
                            val olderPrefix = currentCached.items.filter { it.seq < preGapTranscript.earliestSeq }
                            preGapTranscript.copy(
                                items = mergePrependedOlderItems(olderPrefix, preGapTranscript.items),
                                earliestSeq = currentCached.earliestSeq,
                                hasMoreBefore = currentCached.hasMoreBefore,
                            )
                        } else {
                            preGapTranscript
                        }
                        var repaired = reduceTranscriptBatch(baseForRepair, scopedEvents)
                            .syncPlanLifecycleWithSessionState(snap.session.state)
                        if (snap.session.state != SessionState.WAITING_PERMISSION &&
                            scopedEvents.none { it is AgentEvent.PermissionRequested }
                        ) {
                            repaired = repaired.copy(
                                pendingPermissions = repaired.pendingPermissions.filterNot { it.requestId.startsWith("tty_perm_") },
                            )
                        }
                        repaired = repaired.clearFinishedPermissions(snap.session)
                        appliedLastSeq = repaired.lastSeq
                        s.copy(transcripts = storeTranscriptWithLru(hubId, sessionId, repaired, s))
                    }
                    for (ev in scopedEvents) {
                        if (ev is AgentEvent.UserMessage && ev.text.isNotBlank()) {
                            lastSubmittedPromptBySession[sessionId] = ev.text
                        }
                    }
                } else {
                    shouldReplay = currentEffectiveHubId() == hubId &&
                        (sessionId == _state.value.activeSessionId || (isDesktopPlatform() && sessionId in warmSubscribedSessionIds))
                    appliedLastSeq = cachedTranscriptFor(hubId, sessionId)?.lastSeq ?: -1
                }

                finishedCatchUp = true
                replayBufferedAfterCatchUp(hubId, sessionId, key, catchUpToken, appliedLastSeq, shouldReplay)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Non-fatal: best-effort repair
            } finally {
                finishGapRepair(key)
                if (!finishedCatchUp) {
                    val buffered = finishCatchUp(key, catchUpToken)
                    if (buffered.isNotEmpty() && currentEffectiveHubId() == hubId &&
                        (sessionId == _state.value.activeSessionId || (isDesktopPlatform() && sessionId in warmSubscribedSessionIds))
                    ) {
                        replayBufferedEvents(hubId, sessionId, buffered, afterSeqFloor = null)
                    }
                }
            }
        }
    }

    init {
        if (primaryRpc is HubRpcClient) bindReminders(primaryRpc)
        scope.launch {
            observeIncomingPairingUri().collect { uri ->
                if (!uri.isNullOrBlank()) {
                    logRuntimeEvent("DEEPLINK", "collect uri=${redactUrlForLog(uri)}")
                    consumeIncomingPairingUri()
                    if (isShareLink(uri)) {
                        sharing.openLink(uri)
                        return@collect
                    }
                    val sessionLink = parseSessionDeepLink(uri)
                    if (sessionLink != null) {
                        handleSessionDeepLink(sessionLink.first, sessionLink.second)
                    } else {
                        promptDeepLinkPairingConfirmation(uri)
                    }
                }
            }
        }
        scope.launch {
            observeBonjourHubUrls().collect { urls ->
                if (!manualPairingMode && urls.isNotEmpty() && !_state.value.hasEnteredWorkspace &&
                    _state.value.discoveredTsnetHubs.isEmpty() && _state.value.connectionStatus == ConnectionStatus.ERROR
                ) {
                    val nowMs = epochMillis()
                    if (consecutiveBonjourAutoRetries >= MAX_CONSECUTIVE_BONJOUR_AUTO_RETRIES) {
                        logRuntimeEvent(
                            "BONJOUR",
                            "skip auto-retry cap=$MAX_CONSECUTIVE_BONJOUR_AUTO_RETRIES urls=${urls.size}",
                        )
                        return@collect
                    }
                    if (lastBonjourAutoRetryMs > 0L && nowMs - lastBonjourAutoRetryMs < BONJOUR_AUTO_RETRY_COOLDOWN_MS) {
                        logRuntimeEvent(
                            "BONJOUR",
                            "skip auto-retry cooldown elapsedMs=${nowMs - lastBonjourAutoRetryMs} urls=${urls.size}",
                        )
                        return@collect
                    }
                    lastBonjourAutoRetryMs = nowMs
                    consecutiveBonjourAutoRetries++
                    logRuntimeEvent(
                        "BONJOUR",
                        "auto-retry #$consecutiveBonjourAutoRetries/$MAX_CONSECUTIVE_BONJOUR_AUTO_RETRIES urls=${urls.size}",
                    )
                    bootstrapOrConnectInternal(loadActiveHostId(), trigger = "bonjour_auto")
                }
            }
        }
        scope.launch {
            var wasBackground = false
            observeAppForeground().collect { isForeground ->
                if (!isForeground) {
                    wasBackground = true
                    // Keep live sockets, but do not let pre-suspension work own the next wake.
                    if (!isDesktopPlatform()) {
                        resumeJob?.cancel()
                        networkHandoffJob?.cancel()
                        hostPool.allSlots().forEach { hostPool.resetReconnectBackoff(it.hubId) }
                    }
                    lastBackgroundAtMs = epochMillis()
                    logRuntimeEvent(
                        "LIFECYCLE",
                        "foreground=false entered=${_state.value.hasEnteredWorkspace} status=${_state.value.connectionStatus}",
                    )
                } else if (wasBackground) {
                    refreshLocalNotificationPermission()
                    wasBackground = false
                    markActiveSessionReadIfVisible()
                    val nowMs = epochMillis()
                    val bgMs = if (lastBackgroundAtMs > 0L) (nowMs - lastBackgroundAtMs).coerceAtLeast(0L) else Long.MAX_VALUE
                    val sinceLastResumeMs = if (lastForegroundResumeAtMs > 0L) {
                        (nowMs - lastForegroundResumeAtMs).coerceAtLeast(0L)
                    } else {
                        Long.MAX_VALUE
                    }
                    val cur = _state.value
                    if (cur.hasEnteredWorkspace) {
                        if (isDesktopPlatform() && cur.connectionStatus == ConnectionStatus.CONNECTED) {
                            if (bgMs < DESKTOP_MIN_UNFOCUSED_MS_FOR_RESUME) {
                                logRuntimeEvent(
                                    "LIFECYCLE",
                                    "foreground=true skip verify (desktop brief focus bounce ${bgMs}ms)",
                                )
                                return@collect
                            }
                            if (sinceLastResumeMs < FOREGROUND_RESUME_COOLDOWN_MS) {
                                logRuntimeEvent(
                                    "LIFECYCLE",
                                    "foreground=true skip verify (desktop focus cooldown ${sinceLastResumeMs}ms)",
                                )
                                return@collect
                            }
                        }
                        lastForegroundResumeAtMs = nowMs
                        logRuntimeEvent(
                            "LIFECYCLE",
                            "foreground=true -> verifyAndResumeForegroundSession bgMs=$bgMs status=${cur.connectionStatus}",
                        )
                        resumeBackgroundHostsStaggered()
                        verifyAndResumeForegroundSession()
                        checkForAppUpdates(manual = false)
                    } else if (cur.tsnetLoggingIn) {
                        logRuntimeEvent("LIFECYCLE", "foreground=true -> checkTsnetAfterForegroundReturn")
                        checkTsnetAfterForegroundReturn()
                    } else {
                        logRuntimeEvent(
                            "LIFECYCLE",
                            "foreground=true idle entered=false status=${cur.connectionStatus}",
                        )
                    }
                }
            }
        }
        scope.launch {
            var lastClipboardFocusEpoch = observeClipboardFocusEpoch().value
            observeClipboardFocusEpoch().collect { epoch ->
                if (epoch <= lastClipboardFocusEpoch) return@collect
                lastClipboardFocusEpoch = epoch
                sharing.checkClipboardForShareLink()
            }
        }
        scope.launch {
            var lastSeenEpoch = observeNetworkEpoch().value
            observeNetworkEpoch().collect { epoch ->
                if (epoch <= lastSeenEpoch) return@collect
                lastSeenEpoch = epoch
                consecutiveBonjourAutoRetries = 0
                lastBonjourAutoRetryMs = 0L
                logRuntimeEvent("NET", "networkEpoch=$epoch scheduling handoff")
                networkHandoffJob?.cancel()
                networkHandoffJob = scope.launch {
                    delay(650L)
                    val cur = _state.value
                    if (manualPairingMode || pairingInFlight) {
                        logRuntimeEvent("NET", "handoff skipped manualPairing=$manualPairingMode pairingInFlight=$pairingInFlight")
                        return@launch
                    }
                    if (cur.hasEnteredWorkspace && observeAppForeground().value) {
                        logRuntimeEvent("NET", "handoff -> verifyAndResumeForegroundSession(fromNetworkHandoff=true)")
                        // A sequence of path updates must not keep cancelling the same handshake.
                        // Discovery already listens for newly announced Bonjour and tsnet endpoints.
                        resumeBackgroundHostsStaggered()
                        if (cur.connectionStatus != ConnectionStatus.RECONNECTING) resumeJob?.cancel()
                        verifyAndResumeForegroundSession(fromNetworkHandoff = true)
                    } else if (!cur.hasEnteredWorkspace && cur.discoveredTsnetHubs.isEmpty() && cur.connectionStatus == ConnectionStatus.ERROR) {
                        logRuntimeEvent("NET", "handoff -> bootstrapOrConnect (recovering from ERROR)")
                        bootstrapOrConnectInternal(loadActiveHostId(), trigger = "network_handoff")
                    }
                }
            }
        }
        refreshLocalNotificationPermission()
        hostPool.setListener(
            object : MultiHostConnectionPool.Listener {
                override fun onHostEvent(hubId: String, event: AgentEvent) {
                    handleHostIncomingEvent(hubId, event)

                }

                override suspend fun onHostAlert(hubId: String, alert: NotificationAlert) {
                    if (resolveRealHubId(hubId, _state.value) != alert.hubId) return
                    handleIncomingNotificationAlert(alert)
                }

                override fun onHostSessionUpdated(hubId: String, session: SessionMeta) {
                    handleHostSessionUpdated(hubId, session)
                }

                override fun onHostAutomationUpdated(hubId: String, notification: AutomationUpdatedNotification) {
                    handleHostAutomationUpdated(hubId, notification)
                }

                override fun onHostAutomationRunUpdated(hubId: String, notification: AutomationRunUpdatedNotification) {
                    handleHostAutomationRunUpdated(hubId, notification)
                }

                override fun onHostWorkspacesUpdated(hubId: String, workspaces: List<Workspace>) {
                    handleHostWorkspacesUpdated(hubId, workspaces)
                }

                override fun onHostTopicsUpdated(hubId: String, topics: List<TopicSummary>) {
                    topicController.onHostTopicsUpdated(hubId, topics)
                }

                override fun onHostHubUpdateChanged(hubId: String, status: HubUpdateStatus) {
                    handleHostHubUpdateChanged(hubId, status)
                }

                override fun onHostBrowserUpdated(hubId: String, state: BrowserStateResult) {
                    hostServices.browserUpdated(hubId, state)
                }

                override fun onHostDisconnected(hubId: String, reason: String) {
                    handleHostDisconnected(hubId, reason)
                }
            },
        )
        hostPool.registerExisting(
            hubId = PRIMARY_PLACEHOLDER_HUB_ID,
            transport = primaryRpc,
            isPrimaryInjected = true,
            nowMs = epochMillis(),
        )
        // State-reactive watchdog, decoupled UI chrome / activeTranscript derivation & diagnostic observer.
        scope.launch {
            var prevEntered: Boolean? = null
            var prevStatus: ConnectionStatus? = null
            var prevHubId: String? = null
            var prevBaseUrl: String? = null
            var prevSessionId: String? = null
            var prevConnErr: String? = null
            _state.collect { st ->
                _chromeState.value = st.withoutTranscriptsForChrome()
                _activeTranscript.value = st.activeTranscript
                val hubId = st.hub?.id
                val enteredChanged = prevEntered != st.hasEnteredWorkspace
                if (enteredChanged ||
                    prevStatus != st.connectionStatus ||
                    prevHubId != hubId ||
                    prevBaseUrl != st.discoveredBaseUrl ||
                    prevSessionId != st.activeSessionId ||
                    prevConnErr != st.connectionError
                ) {
                    if (prevStatus != null) {
                        logRuntimeEvent(
                            "STATE",
                            "entered=${prevEntered}->${st.hasEnteredWorkspace} status=${prevStatus}->${st.connectionStatus} hub=${hubId ?: "none"} base=${redactUrlForLog(st.discoveredBaseUrl)} sid=${st.activeSessionId ?: "none"} err=${st.connectionError ?: "none"}",
                        )
                    }
                    prevEntered = st.hasEnteredWorkspace
                    prevStatus = st.connectionStatus
                    prevHubId = hubId
                    prevBaseUrl = st.discoveredBaseUrl
                    prevSessionId = st.activeSessionId
                    prevConnErr = st.connectionError
                    if (enteredChanged) {
                        if (st.hasEnteredWorkspace) {
                            sharing.checkClipboardForShareLink()
                        } else {
                            sharing.clearDetectedClipboardShare()
                        }
                    }
                }

                val activeSess = st.activeSession?.takeIf { it.id == st.activeSessionId }
                val needTurnWatchdog =
                    st.hasEnteredWorkspace &&
                        st.connectionStatus == ConnectionStatus.CONNECTED &&
                        activeSess != null &&
                        (activeSess.state == SessionState.RUNNING || activeSess.state == SessionState.WAITING_PERMISSION)

                if (needTurnWatchdog) {
                    if (activeTurnSyncJob?.isActive != true) {
                        activeTurnSyncJob = scope.launch {
                            while (isActive) {
                                delay(4_500L)
                                val cur = _state.value
                                val sid = cur.activeSessionId ?: break
                                val curSess = cur.activeSession?.takeIf { it.id == sid } ?: break
                                if (cur.connectionStatus != ConnectionStatus.CONNECTED ||
                                    (curSess.state != SessionState.RUNNING && curSess.state != SessionState.WAITING_PERMISSION)
                                ) {
                                    break
                                }
                                if (!observeAppForeground().value) continue
                                if (epochMillis() - lastActiveTurnActivityMs < 4_000L) continue
                                val target = subscribeSeqToken
                                try {
                                    withTimeoutOrNull(4_000L) {
                                        subscribeAndCatchUp(sid)
                                    } ?: error("Active session sync timed out")
                                    lastActiveTurnActivityMs = epochMillis()
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    if (target != subscribeSeqToken || _state.value.activeSessionId != sid) continue
                                    // Dead / half-open zombie WebSocket detected during long turn: reconnect immediately!
                                    logRuntimeEvent("WATCHDOG", "turn catch-up failed sid=$sid err=${t::class.simpleName}:${t.message}; reconnecting")
                                    runCatching { rpc.disconnect() }
                                    _state.update {
                                        it.copy(connectionStatus = ConnectionStatus.RECONNECTING, connectionError = null)
                                    }
                                    verifyAndResumeForegroundSession(fromNetworkHandoff = true)
                                    break
                                }
                            }
                        }
                    }
                } else {
                    activeTurnSyncJob?.cancel()
                    activeTurnSyncJob = null
                }

                val needReconnectRetry =
                    !manualPairingMode &&
                        st.hasEnteredWorkspace &&
                        st.connectionStatus == ConnectionStatus.RECONNECTING
                if (needReconnectRetry) {
                    if (reconnectRetryJob?.isActive != true) {
                        reconnectRetryJob = scope.launch {
                            while (isActive) {
                                delay(3_500L)
                                val cur = _state.value
                                if (manualPairingMode || !cur.hasEnteredWorkspace || cur.connectionStatus != ConnectionStatus.RECONNECTING) {
                                    break
                                }
                                if (!observeAppForeground().value) continue
                                val pending = resumeJob
                                if (pending?.isActive == true) {
                                    // A native request can outlive cancellation of its inner timeout.
                                    // Bound the wait from a sibling job so it cannot block every retry.
                                    if (withTimeoutOrNull(RESUME_ATTEMPT_MS) { pending.join() } != null) continue
                                    if (resumeJob !== pending || !observeAppForeground().value) continue
                                    logRuntimeEvent("RECONNECT", "stalled attempt, retrying")
                                    pending.cancel()
                                }
                                logRuntimeEvent("RECONNECT", "retry tick failures=$consecutiveReconnectFailures")
                                verifyAndResumeForegroundSession(fromNetworkHandoff = true)
                            }
                        }
                    }
                } else {
                    reconnectRetryJob?.cancel()
                    reconnectRetryJob = null
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Multi-Host Event Routing, Delta Coalescing & Connection Pool Orchestration
    // -----------------------------------------------------------------------

    private fun isActiveHostEvent(hubId: String, state: ConsoleUiState): Boolean {
        val active = state.effectiveActiveHostId
        return hubId == active ||
            (hubId == PRIMARY_PLACEHOLDER_HUB_ID && (active == null || hostPool.transportFor(active) === primaryRpc))
    }

    private fun resolveRealHubId(hubId: String, state: ConsoleUiState): String =
        if (hubId == PRIMARY_PLACEHOLDER_HUB_ID) {
            state.effectiveActiveHostId ?: PRIMARY_PLACEHOLDER_HUB_ID
        } else {
            hubId
        }

    private fun handleHostIncomingEvent(hubId: String, event: AgentEvent) {
        if (event.sessionId.isBlank()) return
        val nowMs = epochMillis()
        val curState = _state.value
        val realHubId = resolveRealHubId(hubId, curState)
        if (isActiveHostEvent(hubId, curState) && event.sessionId == curState.activeSessionId) {
            lastActiveTurnActivityMs = nowMs
        }
        val inspectedSubId = curState.inspectedSubagent?.id
        if (event.sessionId != inspectedSubId &&
            tryBufferDuringCatchUp(HostSessionKey(realHubId, event.sessionId), listOf(event))
        ) {
            return
        }
        val batchKey = hostScopedKey(realHubId, event.sessionId)
        val immediate = deltaThrottler.accept(batchKey, event, nowMs)
        if (immediate.isNotEmpty()) {
            applyIncomingEventBatch(realHubId, event.sessionId, immediate)
        } else {
            scheduleDeltaFlush()
        }
    }

    private fun scheduleDeltaFlush() {
        if (deltaFlushJob?.isActive == true) return
        deltaFlushJob = scope.launch {
            delay(STREAM_DELTA_BATCH_WINDOW_MS)
            val drained = deltaThrottler.drainAll(epochMillis())
            for ((batchKey, events) in drained) {
                if (events.isEmpty()) continue
                val (parsedHub, sid) = parseHostScopedKey(batchKey)
                val targetHub = parsedHub ?: currentEffectiveHubId()
                applyIncomingEventBatch(targetHub, sid, events)
            }
        }
    }

    private fun flushPendingDeltasFor(hubId: String, sessionId: String) {
        val batchKey = hostScopedKey(hubId, sessionId)
        val pending = deltaThrottler.drainFor(batchKey, epochMillis())
        if (pending.isNotEmpty()) {
            applyIncomingEventBatch(hubId, sessionId, pending)
        }
    }

    private fun sessionTrackingKey(hostId: String?, sessionId: String): String {
        val cleanHost = hostId?.trim()?.takeIf { it.isNotEmpty() && it != PRIMARY_PLACEHOLDER_HUB_ID }
        return if (cleanHost != null) hostScopedKey(cleanHost, sessionId) else sessionId
    }

    private fun matchingTrackingKeys(
        hostId: String?,
        sessionId: String,
        state: ConsoleUiState = _state.value,
    ): Set<String> {
        val cleanHost = hostId?.trim()?.takeIf { it.isNotEmpty() && it != PRIMARY_PLACEHOLDER_HUB_ID }
        val out = LinkedHashSet<String>(2)
        if (cleanHost != null) {
            out.add(hostScopedKey(cleanHost, sessionId))
        }
        val includeBare = cleanHost == null ||
            !state.isMultiHostActive ||
            cleanHost == state.effectiveActiveHostId
        if (includeBare) {
            out.add(sessionId)
        }
        return out
    }

    private fun isUserActivelyViewingSession(
        state: ConsoleUiState,
        hostId: String?,
        sessionId: String,
    ): Boolean {
        if (!state.hasEnteredWorkspace) return false
        if (!observeAppForeground().value) return false
        val normalizedHost = hostId?.trim()?.takeIf { it.isNotEmpty() && it != PRIMARY_PLACEHOLDER_HUB_ID }
        return state.isActiveSession(sessionId, normalizedHost)
    }

    private fun pruneExpiredManualCancelMarks(nowMs: Long) {
        if (manuallyCancelledSessionKeys.value.isEmpty()) return
        manuallyCancelledSessionKeys.update { marks ->
            marks.filterValues { nowMs - it <= MANUAL_CANCEL_SUPPRESS_MS }
        }
    }

    private fun isSessionRecentlyManuallyCancelled(
        hostId: String?,
        sessionId: String,
        state: ConsoleUiState,
        nowMs: Long,
    ): Boolean {
        pruneExpiredManualCancelMarks(nowMs)
        val marks = manuallyCancelledSessionKeys.value
        return matchingTrackingKeys(hostId, sessionId, state).any { it in marks }
    }

    private fun recordSessionManuallyCancelled(
        hostId: String?,
        sessionId: String,
        nowMs: Long = epochMillis(),
    ) {
        if (sessionId.isBlank()) return
        val cur = _state.value
        val keys = matchingTrackingKeys(hostId, sessionId, cur)
        val canonical = sessionTrackingKey(hostId, sessionId)
        manuallyCancelledSessionKeys.update { it + (canonical to nowMs) }
        var prefsChanged = updateTracking(keys)
        _state.update { s ->
            val nextUnread = s.unreadSessionKeys - keys
            if (nextUnread.size != s.unreadSessionKeys.size) {
                prefsChanged = true
                val nextOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty()
                s.copy(unreadSessionKeys = nextUnread, drawerOnlyUnread = nextOnlyUnread)
            } else {
                s
            }
        }
        if (prefsChanged) {
            persistCurrentPrefs()
        }
    }

    private fun recordSessionDispatchedPrompt(hostId: String?, sessionId: String) {
        if (sessionId.isBlank()) return
        val cur = _state.value
        // If both start notifications were missed, the running-only watchdog
        // cannot start. Reconcile once after acknowledgement; never resend.
        if (cur.isActiveSession(sessionId, hostId) && cur.activeSession?.state == SessionState.IDLE) {
            val subscription = subscribeSeqToken
            scope.launch {
                delay(500L)
                val latest = _state.value
                if (subscription == subscribeSeqToken && latest.isActiveSession(sessionId, hostId) &&
                    latest.connectionStatus == ConnectionStatus.CONNECTED && latest.activeSession?.state == SessionState.IDLE
                ) {
                    runCatching { subscribeAndCatchUp(sessionId, hostId) }
                }
            }
        }
        val keys = matchingTrackingKeys(hostId, sessionId, cur)
        val canonical = sessionTrackingKey(hostId, sessionId)
        manuallyCancelledSessionKeys.update { it - keys }
        var prefsChanged = updateTracking(keys, canonical)
        _state.update { s ->
            val nextUnread = s.unreadSessionKeys - keys
            if (nextUnread.size != s.unreadSessionKeys.size) {
                prefsChanged = true
                val nextOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty()
                s.copy(unreadSessionKeys = nextUnread, drawerOnlyUnread = nextOnlyUnread)
            } else {
                s
            }
        }
        if (prefsChanged) {
            persistCurrentPrefs()
        }
    }

    private fun markActiveSessionReadIfVisible() {
        val cur = _state.value
        val sid = cur.activeSessionId ?: return
        if (!cur.hasEnteredWorkspace || !observeAppForeground().value) return
        val hostId = cur.effectiveActiveHostId
        if (!cur.isSessionUnread(sid, hostId)) return
        markSessionRead(sid, hostId)
    }

    /**
     * Reconciles unread & tracked-active sets against a single incoming [SessionMeta] update.
     * Returns `(nextUnreadKeys, prefsChanged)`.
     */
    private fun reconcileSingleSessionUnread(
        state: ConsoleUiState,
        hostId: String?,
        prevMeta: SessionMeta?,
        updated: SessionMeta,
        nowMs: Long,
    ): Pair<Set<String>, Boolean> {
        val cleanHost = hostId?.trim()?.takeIf { it.isNotEmpty() && it != PRIMARY_PLACEHOLDER_HUB_ID }
        val keys = matchingTrackingKeys(cleanHost, updated.id, state)
        val canonical = sessionTrackingKey(cleanHost, updated.id)
        val tracked = trackedActiveSessionKeys.value
        val wasTrackedActive = keys.any { it in tracked }
        val wasPrevActive = prevMeta?.state == SessionState.RUNNING ||
            prevMeta?.state == SessionState.WAITING_PERMISSION
        val isNowActive = !updated.archived &&
            (updated.state == SessionState.RUNNING || updated.state == SessionState.WAITING_PERMISSION)
        val isNowCompleted = !updated.archived &&
            (updated.state == SessionState.IDLE || updated.state == SessionState.ERROR)

        var nextUnread = state.unreadSessionKeys
        var prefsChanged = false

        when {
            updated.archived -> {
                if (updateTracking(keys)) prefsChanged = true
                val pruned = nextUnread - keys
                if (pruned.size != nextUnread.size) {
                    nextUnread = pruned
                    prefsChanged = true
                }
            }
            isNowActive -> {
                manuallyCancelledSessionKeys.update { it - keys }
                if (updateTracking(keys, canonical)) prefsChanged = true
                val cleared = nextUnread - keys
                if (cleared.size != nextUnread.size) {
                    nextUnread = cleared
                    prefsChanged = true
                }
            }
            isNowCompleted -> {
                if (updateTracking(keys)) prefsChanged = true
                val transitionedFromActive = wasTrackedActive || wasPrevActive
                val fastReplyCompleted = prevMeta != null &&
                    !wasPrevActive &&
                    prevMeta.lastSeq > 0 &&
                    updated.lastSeq > prevMeta.lastSeq
                if (transitionedFromActive || fastReplyCompleted) {
                    val transcriptCancelled =
                        cachedTranscriptFor(cleanHost.orEmpty(), updated.id, state)?.endsWithCancelledTurn == true
                    val cancelled = transcriptCancelled ||
                        isSessionRecentlyManuallyCancelled(cleanHost, updated.id, state, nowMs)
                    if (cancelled) {
                        val cleared = nextUnread - keys
                        if (cleared.size != nextUnread.size) {
                            nextUnread = cleared
                            prefsChanged = true
                        }
                    } else if (!isUserActivelyViewingSession(state, cleanHost, updated.id)) {
                        val updatedUnread = (nextUnread - keys) + canonical
                        if (updatedUnread != nextUnread) {
                            nextUnread = updatedUnread
                            prefsChanged = true
                        }
                    }
                }
            }
        }
        return nextUnread to prefsChanged
    }

    /**
     * Reconciles unread & tracked-active sets against a full `session.list` snapshot for [hostId].
     * Never marks pre-existing idle history sessions as unread; accurately catches sessions that
     * finished while offline, locked, backgrounded, or across app restarts.
     */
    private fun reconcileSessionListUnread(
        state: ConsoleUiState,
        hostId: String?,
        previousSessions: List<SessionMeta>,
        incomingSessions: List<SessionMeta>,
        nowMs: Long,
    ): Pair<Set<String>, Boolean> {
        val cleanHost = hostId?.trim()?.takeIf { it.isNotEmpty() && it != PRIMARY_PLACEHOLDER_HUB_ID }
        val prevById = previousSessions.associateBy { it.id }
        var curUnread = state.unreadSessionKeys
        var anyChanged = false

        for (sess in incomingSessions) {
            val (nextUnread, changed) = reconcileSingleSessionUnread(
                state = state.copy(unreadSessionKeys = curUnread),
                hostId = cleanHost,
                prevMeta = prevById[sess.id],
                updated = sess,
                nowMs = nowMs,
            )
            curUnread = nextUnread
            if (changed) anyChanged = true
        }

        val liveNonArchivedIds = incomingSessions.asSequence()
            .filterNot { it.archived }
            .map { it.id }
            .toHashSet()

        fun belongsToThisHost(key: String): Pair<Boolean, String> {
            val (kHost, kSid) = parseHostScopedKey(key)
            return when {
                kHost != null -> (cleanHost != null && kHost == cleanHost) to kSid
                else -> (!state.isMultiHostActive || cleanHost == null || cleanHost == state.effectiveActiveHostId) to kSid
            }
        }

        val prunedUnread = curUnread.filterNotTo(LinkedHashSet()) { key ->
            val (belongs, sid) = belongsToThisHost(key)
            belongs && sid !in liveNonArchivedIds
        }
        if (prunedUnread.size != curUnread.size) {
            curUnread = prunedUnread
            anyChanged = true
        }
        val staleKeys = trackedActiveSessionKeys.value.filterTo(mutableSetOf()) { key ->
            val (belongs, sid) = belongsToThisHost(key)
            belongs && sid !in liveNonArchivedIds
        }
        if (updateTracking(staleKeys)) anyChanged = true
        return curUnread to anyChanged
    }

    private fun handleHostSessionUpdated(hubId: String, updated: SessionMeta) {
        val nowMs = epochMillis()
        val curState = _state.value
        val realHubId = resolveRealHubId(hubId, curState)
        val isActiveHost = isActiveHostEvent(hubId, curState)
        val previous = if (isActiveHost) curState.sessions else curState.connectedHosts[realHubId]?.sessions
        val known = previous?.firstOrNull { it.id == updated.id }
        if (known != null && updated.lastSeq < known.lastSeq && updated.updatedAt <= known.updatedAt) return
        if (isActiveHost && updated.id == curState.activeSessionId) {
            lastActiveTurnActivityMs = nowMs
        }

        if (!isActiveHost) {
            // Non-active background host: update ONLY its lightweight HostConnectionState entry.
            // Zero data-plane `stream.subscribe`, zero active composer / banner disruption.
            var unreadPrefsChanged = false
            _state.update { s ->
                val hostEntry = s.connectedHosts[realHubId] ?: return@update s
                val existingIdx = hostEntry.sessions.indexOfFirst { it.id == updated.id }
                val prevMeta = if (existingIdx >= 0) hostEntry.sessions[existingIdx] else null
                val nextSessions = if (existingIdx >= 0) {
                    hostEntry.sessions.toMutableList().also { it[existingIdx] = updated }
                } else {
                    listOf(updated) + hostEntry.sessions
                }
                val (nextUnread, changed) = reconcileSingleSessionUnread(
                    state = s,
                    hostId = realHubId,
                    prevMeta = prevMeta,
                    updated = updated,
                    nowMs = nowMs,
                )
                if (changed) unreadPrefsChanged = true
                val prevTranscript = transcriptsByHostSession[HostSessionKey(realHubId, updated.id)]
                if (prevTranscript != null) {
                    val cleaned = prevTranscript.syncPlanLifecycleWithSessionState(updated.state)
                        .clearFinishedPermissions(updated)
                    if (cleaned !== prevTranscript) {
                        transcriptsByHostSession[HostSessionKey(realHubId, updated.id)] = cleaned
                    }
                }
                val updatedHost = hostEntry.copy(
                    sessions = nextSessions,
                    lastActivityAtMs = nowMs,
                )
                s.copy(
                    connectedHosts = s.connectedHosts + (realHubId to updatedHost),
                    unreadSessionKeys = nextUnread,
                    drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
                )
            }
            if (unreadPrefsChanged) {
                persistCurrentPrefs()
            }
            topicController.onHostSessionUpdated(realHubId, updated)
            return
        }

        val prevActive = curState.activeSession?.takeIf { it.id == updated.id }
        val transitionedToIdle =
            prevActive != null &&
                (prevActive.state == SessionState.RUNNING || prevActive.state == SessionState.WAITING_PERMISSION) &&
                updated.state == SessionState.IDLE
        var unreadPrefsChanged = false
        _state.update { s ->
            val pendingOverride = pendingModelSwitchBySession[updated.id]?.second
            val mergedUpdated = if (pendingOverride != null) {
                updated.copy(
                    providerId = pendingOverride.providerId ?: updated.providerId,
                    model = pendingOverride.modelId ?: updated.model,
                    reasoningEffort = pendingOverride.effort,
                    mode = pendingOverride.mode,
                )
            } else {
                updated
            }
            val existing = s.sessions.indexOfFirst { it.id == mergedUpdated.id }
            val prevMeta = if (existing >= 0) s.sessions[existing] else null
            val nextList = if (existing >= 0) {
                s.sessions.toMutableList().also { it[existing] = mergedUpdated }
            } else {
                listOf(mergedUpdated) + s.sessions
            }
            val (nextUnread, changed) = reconcileSingleSessionUnread(
                state = s,
                hostId = realHubId,
                prevMeta = prevMeta,
                updated = mergedUpdated,
                nowMs = nowMs,
            )
            if (changed) unreadPrefsChanged = true
            val pendingTarget = pendingEngineTarget?.takeIf { it.first == hostScopedKey(realHubId, mergedUpdated.id) }
            val syncSelection = s.activeSessionId == mergedUpdated.id &&
                (pendingTarget == null || pendingTarget.second == mergedUpdated.engineId)
            if (pendingTarget?.second == mergedUpdated.engineId) pendingEngineTarget = null
            val syncMode = if (syncSelection && mergedUpdated.mode != null) {
                mergedUpdated.mode
            } else {
                s.selectedMode
            }
            val syncProvider = if (syncSelection && !mergedUpdated.providerId.isNullOrBlank()) {
                mergedUpdated.providerId
            } else {
                s.selectedProviderId
            }
            val syncModel = if (syncSelection && !mergedUpdated.model.isNullOrBlank()) {
                mergedUpdated.model
            } else {
                s.selectedModelId
            }
            val syncEffort = if (syncSelection && mergedUpdated.reasoningEffort != null) {
                mergedUpdated.reasoningEffort
            } else {
                s.selectedEffort
            }
            val enteredErrorState =
                s.activeSessionId == mergedUpdated.id &&
                    mergedUpdated.state == SessionState.ERROR &&
                    prevActive?.state != SessionState.ERROR
            val nextBanner = if (enteredErrorState) {
                val errDetail = mergedUpdated.liveStatusText?.takeIf { it.isNotBlank() } ?: "上一轮任务执行中断"
                if (isDuplicateRecentError(mergedUpdated.id, errDetail, nowMs)) {
                    s.turnRecoveryBanner
                } else {
                    markRecentError(mergedUpdated.id, errDetail, nowMs)
                    buildTurnRecoveryBanner(
                        previous = s.turnRecoveryBanner,
                        sessionId = mergedUpdated.id,
                        rawMessage = errDetail,
                        nowMs = nowMs,
                    )
                }
            } else {
                s.turnRecoveryBanner
            }
            val syncedSubagent = if (s.activeSessionId == mergedUpdated.id && s.inspectedSubagent != null) {
                mergedUpdated.subagents?.firstOrNull { it.id == s.inspectedSubagent.id } ?: s.inspectedSubagent
            } else {
                s.inspectedSubagent
            }
            val prevTranscript = cachedTranscriptFor(realHubId, mergedUpdated.id, s)
            val syncedTranscript = prevTranscript?.syncPlanLifecycleWithSessionState(mergedUpdated.state)
                ?.clearFinishedPermissions(mergedUpdated)
            val nextTranscripts = if (syncedTranscript != null && syncedTranscript !== prevTranscript) {
                storeTranscriptWithLru(realHubId, mergedUpdated.id, syncedTranscript, s)
            } else {
                s.transcripts
            }
            val nextConnectedHosts = s.connectedHosts[realHubId]?.let { host ->
                s.connectedHosts + (realHubId to host.copy(sessions = nextList, lastActivityAtMs = nowMs))
            } ?: s.connectedHosts
            s.copy(
                sessions = nextList,
                connectedHosts = nextConnectedHosts,
                unreadSessionKeys = nextUnread,
                drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
                selectedEngineId = if (syncSelection) mergedUpdated.engineId else s.selectedEngineId,
                selectedMode = if (syncSelection && syncMode.codexOnly) {
                    syncMode.forEngine(s.engines.firstOrNull { it.id == mergedUpdated.engineId })
                } else syncMode,
                selectedProviderId = syncProvider,
                selectedModelId = syncModel,
                selectedEffort = syncEffort,
                turnRecoveryBanner = nextBanner,
                inspectedSubagent = syncedSubagent,
                transcripts = nextTranscripts,
            )
        }
        if (unreadPrefsChanged) {
            persistCurrentPrefs()
        }
        topicController.onHostSessionUpdated(realHubId, updated)
        reconcileDesktopRunningWarmSubscriptions(_state.value.sessions)
        if (transitionedToIdle && _state.value.activeSessionId == updated.id) {
            scope.launch {
                runCatching { subscribeAndCatchUp(updated.id) }
                refreshActiveSessionUsage(updated.id)
                refreshSessionArtifacts(updated.id, silent = true)
            }
        }
    }

    private fun isHostOwner(hubId: String?): Boolean {
        val cur = _state.value
        val clean = hubId?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            val realId = resolveRealHubId(clean, cur)
            cur.connectedHosts[realId]?.let { return it.viewerRole == ViewerRole.OWNER }
            if (cur.effectiveActiveHostId == realId || cur.hub?.id == realId) {
                return cur.viewerRole == ViewerRole.OWNER
            }
        }
        return cur.viewerRole == ViewerRole.OWNER
    }

    private fun supportsAutomationsForHost(
        role: ViewerRole,
        workspaces: List<Workspace>,
        capabilities: Collection<String>,
    ): Boolean = when (role) {
        ViewerRole.OWNER -> capabilities.isEmpty() || "feature.automations.v1" in capabilities
        else -> workspaces.isNotEmpty() && "feature.automations.v1" in capabilities
    }

    private fun hostSupportsAutomations(hubId: String?): Boolean {
        val cur = _state.value
        val clean = hubId?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            val realId = resolveRealHubId(clean, cur)
            cur.connectedHosts[realId]?.let { host ->
                return host.viewerRole == ViewerRole.OWNER || host.automationSupported
            }
            if (cur.effectiveActiveHostId == realId || cur.hub?.id == realId) {
                return cur.viewerRole == ViewerRole.OWNER || cur.automationSupported
            }
        }
        return cur.viewerRole == ViewerRole.OWNER || cur.automationSupported
    }

    private fun handleHostAutomationUpdated(hubId: String, updated: AutomationUpdatedNotification) {
        if (!hostSupportsAutomations(hubId)) return
        val nowMs = epochMillis()
        val cur = _state.value
        val realHubId = resolveRealHubId(hubId, cur)
        val isActiveHost = isActiveHostEvent(hubId, cur)
        _state.update { s ->
            val nextConnected = s.connectedHosts[realHubId]?.let { host ->
                s.connectedHosts + (
                    realHubId to host.copy(
                        automations = updated.automations,
                        automationInboxCount = updated.inboxCount,
                        automationRunningCount = updated.runningCount,
                        automationSupported = true,
                        lastActivityAtMs = nowMs,
                    )
                )
            } ?: s.connectedHosts
            if (isActiveHost) {
                s.copy(
                    connectedHosts = nextConnected,
                    automations = updated.automations,
                    automationInboxCount = updated.inboxCount,
                    automationRunningCount = updated.runningCount,
                    automationSupported = true,
                )
            } else {
                s.copy(connectedHosts = nextConnected)
            }
        }
    }

    private fun handleHostAutomationRunUpdated(hubId: String, updated: AutomationRunUpdatedNotification) {
        if (!hostSupportsAutomations(hubId)) return
        val nowMs = epochMillis()
        val cur = _state.value
        val realHubId = resolveRealHubId(hubId, cur)
        val isActiveHost = isActiveHostEvent(hubId, cur)
        _state.update { s ->
            val baseRuns = if (isActiveHost) s.automationRuns else s.connectedHosts[realHubId]?.automationRuns.orEmpty()
            val existingIdx = baseRuns.indexOfFirst { it.id == updated.run.id }
            val nextRuns = if (existingIdx >= 0) {
                baseRuns.toMutableList().also { it[existingIdx] = updated.run }
            } else {
                (listOf(updated.run) + baseRuns).take(120)
            }.sortedByDescending { it.startedAt }
            val nextConnected = s.connectedHosts[realHubId]?.let { host ->
                s.connectedHosts + (
                    realHubId to host.copy(
                        automationRuns = nextRuns,
                        automationInboxCount = updated.inboxCount,
                        automationRunningCount = updated.runningCount,
                        automationSupported = true,
                        lastActivityAtMs = nowMs,
                    )
                )
            } ?: s.connectedHosts
            if (isActiveHost) {
                s.copy(
                    connectedHosts = nextConnected,
                    automationRuns = nextRuns,
                    automationInboxCount = updated.inboxCount,
                    automationRunningCount = updated.runningCount,
                    automationSupported = true,
                )
            } else {
                s.copy(connectedHosts = nextConnected)
            }
        }
    }

    private fun handleHostWorkspacesUpdated(hubId: String, updatedWorkspaces: List<Workspace>) {
        val nowMs = epochMillis()
        val cur = _state.value
        val realHubId = resolveRealHubId(hubId, cur)
        val isActiveHost = isActiveHostEvent(hubId, cur)
        _state.update { s ->
            val nextConnected = s.connectedHosts[realHubId]?.let { host ->
                s.connectedHosts + (
                    realHubId to host.copy(
                        workspaces = updatedWorkspaces,
                        lastActivityAtMs = nowMs,
                    )
                )
            } ?: s.connectedHosts
            if (!isActiveHost) {
                return@update s.copy(connectedHosts = nextConnected)
            }
            val nextSelected = s.selectedWorkspacePath.takeIf { curPath ->
                curPath.isNotBlank() && (updatedWorkspaces.any { it.path == curPath } || s.activeSession?.cwd == curPath)
            } ?: updatedWorkspaces.firstOrNull()?.path.orEmpty()
            s.copy(
                connectedHosts = nextConnected,
                workspaces = updatedWorkspaces,
                selectedWorkspacePath = nextSelected,
                selectedExtraWorkspaces = s.selectedExtraWorkspaces.filter { ext ->
                    updatedWorkspaces.any { it.path == ext }
                },
            )
        }
    }

    private fun handleHostDisconnected(hubId: String, reason: String) {
        val cur = _state.value
        val realHubId = resolveRealHubId(hubId, cur)
        val isActiveHost = isActiveHostEvent(hubId, cur)
        logRuntimeEvent(
            "WS",
            "disconnected hub=$realHubId active=$isActiveHost reason=$reason entered=${cur.hasEnteredWorkspace} status=${cur.connectionStatus} manualPairing=$manualPairingMode fg=${observeAppForeground().value}",
        )
        if (!isActiveHost) {
            // Non-active background host disconnected: isolate completely! Never disrupt the active workspace.
            _state.update { s ->
                val entry = s.connectedHosts[realHubId] ?: return@update s
                s.copy(
                    connectedHosts = s.connectedHosts + (
                        realHubId to entry.copy(
                            phase = HostConnectionPhase.RECONNECTING,
                            lastError = reason,
                        )
                    ),
                )
            }
            if (observeAppForeground().value) {
                scheduleBackgroundHostReconnect(realHubId)
            }
            return
        }

        if (!manualPairingMode && cur.hasEnteredWorkspace) {
            _state.update { s ->
                val nextConnected = s.connectedHosts[realHubId]?.let { entry ->
                    s.connectedHosts + (
                        realHubId to entry.copy(
                            phase = HostConnectionPhase.RECONNECTING,
                            lastError = reason,
                        )
                    )
                } ?: s.connectedHosts
                s.copy(
                    connectedHosts = nextConnected,
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    connectionError = null,
                )
            }
            if (observeAppForeground().value) {
                // A successful hello can be followed immediately by another failed subscription.
                // Leave repeated drops to the existing 3.5s retry loop, even if hello succeeded.
                val now = epochMillis()
                val previous = lastForegroundDisconnect
                lastForegroundDisconnect = realHubId to now
                if (previous?.first != realHubId || now - previous.second !in 0L..10_000L) {
                    verifyAndResumeForegroundSession(fromNetworkHandoff = true)
                }
            }
        } else {
            previousWorkspaceSnapshot = previousWorkspaceSnapshot?.copy(
                connectionStatus = ConnectionStatus.RECONNECTING,
            )
            _state.update { s ->
                val nextConnected = s.connectedHosts[realHubId]?.let { entry ->
                    s.connectedHosts + (
                        realHubId to entry.copy(
                            phase = HostConnectionPhase.OFFLINE,
                            lastError = reason,
                        )
                    )
                } ?: s.connectedHosts
                if (s.connectionStatus == ConnectionStatus.CONNECTED) {
                    s.copy(
                        connectedHosts = nextConnected,
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = reason,
                    )
                } else {
                    s.copy(connectedHosts = nextConnected)
                }
            }
        }
    }

    /** Freezes the currently active host's top-level fields back into `connectedHosts` before switching. */
    private fun snapshotActiveHostIntoMap(state: ConsoleUiState): Map<String, HostConnectionState> {
        if (!state.hasEnteredWorkspace) return state.connectedHosts
        val activeHub = state.hub ?: return state.connectedHosts
        val ownerId = state.topLevelWorkspaceHostId?.takeIf { it.isNotBlank() } ?: activeHub.id
        if (ownerId != activeHub.id) return state.connectedHosts
        val existing = state.connectedHosts[activeHub.id]
        val paired = state.pairedHosts.firstOrNull { it.hubId == activeHub.id }
        val displayName = paired?.customName?.trim()?.takeIf { it.isNotEmpty() }
            ?: state.hubBrand?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing?.brand?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: paired?.displayName
            ?: existing?.displayName
            ?: activeHub.name
        val phase = when (state.connectionStatus) {
            ConnectionStatus.CONNECTED -> HostConnectionPhase.CONNECTED
            ConnectionStatus.RECONNECTING -> HostConnectionPhase.RECONNECTING
            ConnectionStatus.CONNECTING, ConnectionStatus.DISCOVERING -> HostConnectionPhase.CONNECTING
            ConnectionStatus.ERROR, ConnectionStatus.NEEDS_AUTH -> HostConnectionPhase.OFFLINE
        }
        val entry = HostConnectionState(
            hubId = activeHub.id,
            hub = activeHub,
            displayName = displayName,
            baseUrl = state.discoveredBaseUrl.ifBlank { existing?.baseUrl.orEmpty() },
            wsUrl = state.discoveredWsUrl.ifBlank { existing?.wsUrl.orEmpty() },
            fingerprint = state.hubFingerprint ?: existing?.fingerprint,
            userName = state.authUserName ?: existing?.userName ?: "Owner",
            phase = phase,
            lastError = state.connectionError ?: existing?.lastError,
            slaves = state.slaves,
            engines = state.engines,
            providers = state.providers,
            workspaces = state.workspaces,
            sessions = state.sessions,
            topics = state.topics,
            automations = state.automations,
            automationRuns = state.automationRuns,
            automationInboxCount = state.automationInboxCount,
            automationRunningCount = state.automationRunningCount,
            automationHostTimezone = state.automationHostTimezone,
            automationSupported = state.automationSupported,
            protocolVersion = state.hubProtocolVersion,
            capabilities = state.hubCapabilities.ifEmpty { existing?.capabilities.orEmpty() },
            connectedClients = state.connectedClients.ifEmpty { existing?.connectedClients.orEmpty() },
            brand = state.hubBrand ?: existing?.brand,
            viewerRole = state.viewerRole,
            portals = state.portals,
            quickActions = state.quickActions,
            browserState = state.browserState ?: existing?.browserState,
            lastConnectedAtMs = existing?.lastConnectedAtMs ?: epochMillis(),
            lastActivityAtMs = epochMillis(),
        )
        return state.connectedHosts + (activeHub.id to entry)
    }

    /**
     * 0ms hot-switches the active workspace context to an already-connected host in [hostPool]
     * without closing other host sockets, losing cross-host drafts, or flashing the discovery screen.
     */
    private fun activateHostContext(
        targetHubId: String,
        targetSessionId: String? = null,
        targetWorkspacePath: String? = null,
    ): Boolean {
        val current = _state.value
        val targetHost = current.connectedHosts[targetHubId] ?: return false
        val prevHubId = current.topLevelWorkspaceHostId?.takeIf { it.isNotBlank() } ?: current.effectiveActiveHostId
        val switchingHost = prevHubId != null && prevHubId != targetHubId
        val nowMs = epochMillis()
        hostPool.touch(targetHubId, nowMs)
        saveActiveHostId(targetHubId)
        val savedToken = loadHostAccessToken(targetHubId)
        if (!savedToken.isNullOrBlank()) {
            saveAuthSession(savedToken, targetHost.userName)
        }

        val recoveringTarget = hostPool.slotFor(targetHubId)?.reconnectJob?.isActive == true
        if (switchingHost) {
            if (current.hostDirBrowserOpen) closeHostDirectoryBrowser()
            resumeJob?.cancel()
            hostPool.resetReconnectBackoff(targetHubId)
            switchSubscriptionTo(targetSessionId, nextHostId = targetHubId)
        }
        val targetMeta = targetSessionId?.let { sid -> targetHost.sessions.firstOrNull { it.id == sid } }
        val uiEngines = targetHost.engines.filterNot { it.id == "mock" }
        val chosenEngine = targetMeta?.engineId?.let { eid -> uiEngines.firstOrNull { it.id == eid } }
            ?: uiEngines.draftEngine(current.selectedEngineId)
        val chosenEngineId = targetMeta?.engineId ?: chosenEngine?.id.orEmpty()
        val draftModel = if (targetSessionId == null) current.modelForNewTask(chosenEngine) else null
        val chosenModelId = targetMeta?.model ?: draftModel?.id ?: chosenEngine?.defaultModel ?: chosenEngine?.draftDefaultModel()?.id
        val chosenProviderId = if (draftModel != null) draftModel.providerId else targetMeta?.providerId
            ?: chosenEngine?.models?.firstOrNull { !isExternalProviderId(it.providerId) && it.id == chosenModelId }?.providerId
            ?: chosenEngine?.models?.firstOrNull { it.id == chosenModelId }?.providerId
        val chosenEffort = targetMeta?.reasoningEffort ?: draftModel.compatibleEffort(chosenEngine?.defaultEffort ?: ReasoningEffort.MEDIUM)
        val chosenMode = targetMeta?.mode ?: chosenEngine?.defaultMode ?: SessionMode.AUTO
        val resolvedWorkspace = targetWorkspacePath?.takeIf { it.isNotBlank() }
            ?: targetMeta?.cwd?.takeIf { it.isNotBlank() }
            ?: targetHost.workspaces.firstOrNull()?.path.orEmpty()

        val projectedTranscripts = projectTranscriptsForHost(targetHubId)
        val targetConnStatus = when (targetHost.phase) {
            HostConnectionPhase.CONNECTED -> ConnectionStatus.CONNECTED
            HostConnectionPhase.RECONNECTING -> ConnectionStatus.RECONNECTING
            HostConnectionPhase.CONNECTING -> if (recoveringTarget) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING
            HostConnectionPhase.OFFLINE -> ConnectionStatus.RECONNECTING
        }

        _state.update { s ->
            val snapshottedHosts = snapshotActiveHostIntoMap(s)
            val freshTarget = snapshottedHosts[targetHubId] ?: targetHost
            val alreadyCached = targetSessionId != null &&
                projectedTranscripts[targetSessionId]?.let { t -> t.lastSeq >= 0 || t.items.isNotEmpty() } == true
            s.copy(
                hasEnteredWorkspace = true,
                canReturnToWorkspace = false,
                returnWorkspaceHostName = null,
                connectionStatus = targetConnStatus,
                connectionError = if (targetConnStatus == ConnectionStatus.CONNECTED) null else freshTarget.lastError,
                discoveredBaseUrl = freshTarget.baseUrl,
                discoveredWsUrl = freshTarget.wsUrl,
                hubFingerprint = freshTarget.fingerprint,
                hub = freshTarget.hub,
                hubProtocolVersion = freshTarget.protocolVersion,
                hubCapabilities = freshTarget.capabilities,
                notificationCenter = s.notificationCenter.forHost(freshTarget.viewerRole, freshTarget.capabilities),
                connectedClients = freshTarget.connectedClients,
                hubBrand = freshTarget.brand,
                viewerRole = freshTarget.viewerRole,
                portals = freshTarget.portals,
                quickActions = freshTarget.quickActions,
                portalsRefreshing = false,
                pluginPanel = PluginPanel(pinned = s.pinnedPortals.pinnedIdsFor(targetHubId, freshTarget.viewerRole)),
                activeQuickAction = null,
                quickActionBusy = false,
                quickActionError = null,
                activeHostId = targetHubId,
                activeSessionHostId = targetHubId,
                topLevelWorkspaceHostId = targetHubId,
                authUserName = freshTarget.userName,
                connectedHosts = snapshottedHosts,
                slaves = freshTarget.slaves,
                engines = uiEngines,
                providers = freshTarget.providers,
                browserState = freshTarget.browserState,
                workspaces = freshTarget.workspaces,
                sessions = freshTarget.sessions,
                topics = freshTarget.topics,
                activeSessionId = targetSessionId,
                loadingSessionId = if (targetSessionId != null && !alreadyCached) targetSessionId else null,
                transcripts = projectedTranscripts,
                selectedEngineId = chosenEngineId,
                selectedProviderId = chosenProviderId,
                selectedModelId = chosenModelId,
                selectedEffort = chosenEffort,
                selectedMode = chosenMode.forEngine(chosenEngine),
                selectedWorkspacePath = resolvedWorkspace,
                selectedExtraWorkspaces = emptyList(),
                currentBrowsePath = resolvedWorkspace,
                currentDiffWorkspacePath = resolvedWorkspace,
                checkpoints = emptyList(),
                usageSummary = if (snapshottedHosts.size > 1) s.usageSummary else null,
                usageQuota = if (snapshottedHosts.size > 1) s.usageQuota else null,
                proxyUsage = if (snapshottedHosts.size > 1) s.proxyUsage else null,
                activeSessionUsage = null,
                activeSessionArtifacts = emptyList(),
                openedArtifact = null,
                artifactError = null,
                openedDiffContent = null,
                openedDiffTitle = null,
                dirEntries = emptyList(),
                openedFilePath = null,
                openedFileContent = null,
                filePreviewStack = emptyList(),
                turnRecoveryBanner = null,
                retryingTurn = false,
                promptErrorText = null,
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                automations = freshTarget.automations,
                automationRuns = freshTarget.automationRuns,
                automationInboxCount = freshTarget.automationInboxCount,
                automationRunningCount = freshTarget.automationRunningCount,
                automationHostTimezone = freshTarget.automationHostTimezone,
                automationSupported = freshTarget.automationSupported,
                canNavigateSessionHistoryBack = findNavigableSessionHistoryIndex(-1, snapshottedHosts, targetHubId, targetSessionId) != null,
                canNavigateSessionHistoryForward = findNavigableSessionHistoryIndex(+1, snapshottedHosts, targetHubId, targetSessionId) != null,
            )
        }
        reconcileDesktopRunningWarmSubscriptions(_state.value.sessions)
        if (switchingHost && observeAppForeground().value) {
            if (_state.value.connectedHosts[prevHubId]?.phase == HostConnectionPhase.RECONNECTING) {
                scheduleBackgroundHostReconnect(prevHubId)
            }
            if (targetConnStatus == ConnectionStatus.RECONNECTING) verifyAndResumeForegroundSession()
        }
        return true
    }

    fun setSidebarHostFilter(hostId: String?) {
        val clean = hostId?.trim()?.takeIf { it.isNotEmpty() }
        if (clean != null && clean !in _state.value.connectedHosts) {
            switchPairedHost(clean)
            return
        }
        _state.update { s ->
            s.copy(sidebarHostFilterId = clean)
        }
        if (clean != null && clean != _state.value.effectiveActiveHostId && _state.value.activeSessionId == null) {
            activateHostContext(clean, targetSessionId = null)
        }
        if (drawerContentSearchEnabled && _state.value.drawerSearchQuery.trim().isNotEmpty()) {
            launchDrawerContentSearch(_state.value.drawerSearchQuery, immediate = true)
        }
    }

    fun switchDraftTargetHost(hubId: String) {
        if (hubId.isBlank() || hubId == _state.value.effectiveActiveHostId) return
        _state.update { it.copy(draftForkOrigin = null, draftForkingInProgress = false) }
        if (hubId in _state.value.connectedHosts) {
            activateHostContext(targetHubId = hubId, targetSessionId = null)
        } else {
            switchPairedHost(hubId)
        }
    }

    fun reconnectHost(hubId: String) {
        val paired = loadPairedHosts().firstOrNull { it.hubId == hubId }
        val existing = _state.value.connectedHosts[hubId]
        val baseUrl = existing?.baseUrl?.takeIf { it.isNotBlank() }
            ?: paired?.endpoints?.firstOrNull()?.takeIf { it.isNotBlank() }
        val token = loadHostAccessToken(hubId)
        if (hubId == _state.value.effectiveActiveHostId) {
            verifyAndResumeForegroundSession(fromNetworkHandoff = true)
            return
        }
        if (baseUrl.isNullOrBlank() || token.isNullOrBlank()) {
            switchPairedHost(hubId)
            return
        }
        hostPool.resetReconnectBackoff(hubId)
        scope.launch {
            connectAdditionalHost(
                hubId = hubId,
                baseUrl = baseUrl,
                token = token,
                expectedFingerprint = paired?.fingerprint?.takeIf { it.length == 64 },
                activateAfterConnect = false,
            )
        }
    }

    private fun scheduleBackgroundHostReconnect(hubId: String, wakeDelayMs: Long? = null) {
        val slot = hostPool.slotFor(hubId) ?: return
        if (slot.reconnectJob?.isActive == true) return
        val job = scope.launch {
            var delayMs = wakeDelayMs ?: hostPool.nextReconnectDelayMs(hubId)
            while (delayMs != null) {
                delay(delayMs)
                val state = _state.value
                if (!observeAppForeground().value || !state.hasEnteredWorkspace || state.effectiveActiveHostId == hubId) return@launch
                val host = state.connectedHosts[hubId] ?: return@launch
                if (host.phase == HostConnectionPhase.CONNECTED &&
                    (wakeDelayMs == null || refreshBackgroundHost(host, slot.transport))
                ) return@launch
                val token = loadHostAccessToken(hubId) ?: break
                var foundTarget = false
                val connected = try {
                    withTimeoutOrNull(RESUME_ATTEMPT_MS) {
                        // A LAN address or local Tailscale forwarder may have changed during sleep.
                        val found = slot.transport.discoverIntranetHub(
                            candidates = (listOf(host.baseUrl) + candidateHubHttpUrls()).distinct(),
                            dynamicCandidates = observeBonjourHubUrls(),
                            waitWindowMs = 6_500L,
                            preferredHubId = hubId,
                        )
                        currentCoroutineContext().ensureActive()
                        if (found?.discover?.hub?.id != hubId || _state.value.effectiveActiveHostId == hubId) {
                            return@withTimeoutOrNull false
                        }
                        foundTarget = true
                        connectAdditionalHost(hubId, found.baseUrl, token)
                    } == true
                } catch (ce: CancellationException) {
                    // Darwin can cancel a socket channel without cancelling the reconnect job.
                    if (!isActive) throw ce
                    false
                } catch (t: Throwable) {
                    currentCoroutineContext().ensureActive()
                    logRuntimeEvent("MULTIHOST", "resume failed hub=$hubId err=${t::class.simpleName}")
                    false
                }
                if (connected) return@launch
                // Keep looking for a temporarily unreachable mobile peer at the maximum
                // backoff. Do not retry an authentication failure indefinitely.
                delayMs = hostPool.nextReconnectDelayMs(hubId, keepLooking = !isDesktopPlatform() && !foundTarget)
                if (delayMs != null) setBackgroundHostPhase(hubId, HostConnectionPhase.RECONNECTING)
            }
            setBackgroundHostPhase(hubId, HostConnectionPhase.OFFLINE)
        }
        hostPool.setReconnectJob(hubId, job)
    }

    private fun setBackgroundHostPhase(hubId: String, phase: HostConnectionPhase) {
        _state.update { s ->
            if (s.effectiveActiveHostId == hubId) return@update s
            val host = s.connectedHosts[hubId] ?: return@update s
            s.copy(connectedHosts = s.connectedHosts + (hubId to host.copy(phase = phase)))
        }
    }

    /**
     * Establishes a Control-only concurrent WebSocket connection to an additional Hub host and
     * registers it into [ConsoleUiState.connectedHosts] without disturbing the active workspace.
     */
    suspend fun connectAdditionalHost(
        hubId: String,
        baseUrl: String,
        token: String,
        expectedFingerprint: String? = null,
        activateAfterConnect: Boolean = false,
    ): Boolean {
        val normalizedBase = normalizeHubBaseUrl(baseUrl)
        if (hubId.isBlank() || normalizedBase.isEmpty() || token.isBlank()) return false
        val maxConcurrent = if (isDesktopPlatform()) DESKTOP_MAX_CONCURRENT_HOSTS else MOBILE_MAX_CONCURRENT_HOSTS
        val nowMs = epochMillis()
        val slot = hostPool.getOrCreateTransport(hubId, nowMs)
        val transport = slot.transport
        val wsUrl = hubWsUrlOf(normalizedBase)

        _state.update { s ->
            val existing = s.connectedHosts[hubId]
            val paired = s.pairedHosts.firstOrNull { it.hubId == hubId }
            if (existing != null) {
                s.copy(
                    connectedHosts = s.connectedHosts + (
                        hubId to existing.copy(phase = HostConnectionPhase.CONNECTING, lastError = null)
                    ),
                )
            } else if (paired != null) {
                val placeholder = HostConnectionState(
                    hubId = hubId,
                    hub = HubInfo(
                        id = hubId,
                        name = paired.name,
                        role = HubRole.MASTER,
                        platform = PlatformType.LINUX,
                        version = "",
                    ),
                    displayName = paired.displayName,
                    baseUrl = normalizedBase,
                    wsUrl = wsUrl,
                    fingerprint = paired.fingerprint.takeIf { it.length >= 16 }?.let { HubAttestation.shortFingerprint(it) },
                    userName = paired.userName,
                    phase = HostConnectionPhase.CONNECTING,
                )
                s.copy(connectedHosts = s.connectedHosts + (hubId to placeholder))
            } else {
                s
            }
        }

        return try {
            val pinnedFp = expectedFingerprint?.takeIf { it.length == 64 }
                ?: loadPairedHosts().firstOrNull { it.hubId == hubId }?.fingerprint?.takeIf { it.length == 64 }
            transport.ensureHubTrusted(normalizedBase, token, pinnedFp)
            currentCoroutineContext().ensureActive()
            val hello = transport.connectAndHello(
                wsUrl = wsUrl,
                token = token,
                platformName = platformName(),
            )
            val status = transport.fetchStatus()
            val workspaces = transport.listWorkspaces()
            val sessions = transport.listSessions()
            val resolvedBrand = status.brand ?: hello.brand
            val resolvedViewerRole = status.viewerRole ?: hello.viewerRole ?: ViewerRole.OWNER
            val fetchedTopics = if (supportsTopicsForHost(resolvedViewerRole, hello.capabilities)) {
                try {
                    transport.listTopics(includeArchived = true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            var autoSupported = supportsAutomationsForHost(
                resolvedViewerRole,
                workspaces,
                hello.capabilities,
            )
            var fetchedAutomations: List<AutomationDefinition> = emptyList()
            var fetchedAutomationRuns: List<AutomationRun> = emptyList()
            var fetchedInboxCount = 0
            var fetchedRunningCount = 0
            var fetchedHostTimezone = "UTC"
            if (autoSupported) {
                try {
                    val listRes = transport.listAutomations()
                    fetchedAutomations = listRes.automations
                    fetchedInboxCount = listRes.inboxCount
                    fetchedRunningCount = listRes.runningCount
                    fetchedHostTimezone = listRes.hostTimezone.ifBlank { "UTC" }
                    val runsRes = try {
                        transport.listAutomationRuns(limit = 80)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (runsRes != null) {
                        fetchedAutomationRuns = runsRes.runs
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: RpcCallException) {
                    if (e.code == ErrorCode.METHOD_NOT_FOUND) {
                        autoSupported = false
                    }
                } catch (_: Throwable) {
                    // Best-effort initial automation hydration for background hosts.
                }
            }
            currentCoroutineContext().ensureActive()
            val realHubId = status.hub.id
            if (realHubId != hubId) {
                hostPool.registerExisting(realHubId, transport, isPrimaryInjected = false, nowMs = epochMillis())
            }
            // This can be called by the slot's reconnect job itself.
            slot.reconnectAttempts = 0

            val observedFp = HubTrust.observedFor(normalizedBase)
            val pairedMeta = loadPairedHosts().firstOrNull { it.hubId == realHubId }
            val userName = pairedMeta?.userName ?: _state.value.authUserName ?: "Owner"
            upsertPairedHost(
                hub = status.hub,
                fingerprint = observedFp,
                endpoints = buildPersistedHostEndpoints(normalizedBase, hello.endpoints, hello.relayUrls),
                userName = userName,
                makeActive = activateAfterConnect,
            )
            saveHostAccessToken(realHubId, token)

            val uiEngines = status.engines.filterNot { it.id == "mock" }
            val latestPaired = loadPairedHosts().firstOrNull { it.hubId == realHubId }
            val displayName = latestPaired?.customName?.trim()?.takeIf { it.isNotEmpty() }
                ?: resolvedBrand?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: latestPaired?.displayName
                ?: status.hub.name
            val connectedNow = epochMillis()
            val entry = HostConnectionState(
                hubId = realHubId,
                hub = status.hub,
                displayName = displayName,
                baseUrl = normalizedBase,
                wsUrl = wsUrl,
                fingerprint = observedFp?.let { HubAttestation.shortFingerprint(it) }
                    ?: pinnedFp?.let { HubAttestation.shortFingerprint(it) },
                userName = userName,
                phase = HostConnectionPhase.CONNECTED,
                lastError = null,
                slaves = status.slaves,
                engines = uiEngines,
                providers = status.providers,
                workspaces = workspaces,
                sessions = sessions,
                topics = fetchedTopics,
                automations = fetchedAutomations,
                automationRuns = fetchedAutomationRuns,
                automationInboxCount = fetchedInboxCount,
                automationRunningCount = fetchedRunningCount,
                automationHostTimezone = fetchedHostTimezone,
                automationSupported = autoSupported,
                protocolVersion = hello.protocolVersion,
                capabilities = hello.capabilities.toSet(),
                connectedClients = status.connectedClients,
                brand = resolvedBrand,
                viewerRole = resolvedViewerRole,
                portals = status.portals,
                quickActions = status.quickActions,
                browserState = status.browser,
                lastConnectedAtMs = connectedNow,
                lastActivityAtMs = connectedNow,
            )

            _state.update { s ->
                val cleanedHosts = if (realHubId != hubId) s.connectedHosts - hubId else s.connectedHosts
                val updatedMap = cleanedHosts + (realHubId to entry)
                val prevHostId = s.effectiveActiveHostId?.takeIf { it.isNotBlank() }
                val migrateFromHostId = prevHostId?.takeIf { s.connectedHosts.size <= 1 && updatedMap.size > 1 }
                val migratedDrafts = if (migrateFromHostId != null) {
                    s.sessionDrafts.entries.associate { (k, v) ->
                        val nextKey = if (HOST_KEY_SEPARATOR in k) k else hostScopedKey(migrateFromHostId, k)
                        nextKey to v
                    }
                } else {
                    s.sessionDrafts
                }
                val migratedImages = if (migrateFromHostId != null) {
                    s.sessionAttachedImages.entries.associate { (k, v) ->
                        val nextKey = if (HOST_KEY_SEPARATOR in k) k else hostScopedKey(migrateFromHostId, k)
                        nextKey to v
                    }
                } else {
                    s.sessionAttachedImages
                }
                val migratedFiles = if (migrateFromHostId != null) {
                    s.sessionAttachedFiles.entries.associate { (k, v) ->
                        val nextKey = if (HOST_KEY_SEPARATOR in k) k else hostScopedKey(migrateFromHostId, k)
                        nextKey to v
                    }
                } else {
                    s.sessionAttachedFiles
                }
                val migratedPins = if (migrateFromHostId != null) {
                    val prevSessionIds = s.sessions.map { it.id }.toSet()
                    s.pinnedSessionIds.map { pin ->
                        if (HOST_KEY_SEPARATOR !in pin && pin in prevSessionIds) {
                            hostScopedKey(migrateFromHostId, pin)
                        } else {
                            pin
                        }
                    }.distinct()
                } else {
                    s.pinnedSessionIds
                }
                val migratedUnread = if (migrateFromHostId != null) {
                    val prevSessionIds = s.sessions.map { it.id }.toSet()
                    s.unreadSessionKeys.mapTo(LinkedHashSet()) { key ->
                        if (HOST_KEY_SEPARATOR !in key && key in prevSessionIds) {
                            hostScopedKey(migrateFromHostId, key)
                        } else {
                            key
                        }
                    }
                } else {
                    s.unreadSessionKeys
                }
                if (migrateFromHostId != null) {
                    val prevSessionIds = s.sessions.map { it.id }.toSet()
                    trackedActiveSessionKeys.update { tracked ->
                        tracked.mapTo(LinkedHashSet()) { key ->
                            if (HOST_KEY_SEPARATOR !in key && key in prevSessionIds) {
                                hostScopedKey(migrateFromHostId, key)
                            } else {
                                key
                            }
                        }
                    }
                }
                val prevHostSessions = s.connectedHosts[realHubId]?.sessions.orEmpty()
                val (reconciledUnread, _) = reconcileSessionListUnread(
                    state = s.copy(connectedHosts = updatedMap, unreadSessionKeys = migratedUnread),
                    hostId = realHubId,
                    previousSessions = prevHostSessions,
                    incomingSessions = sessions,
                    nowMs = connectedNow,
                )
                s.copy(
                    connectedHosts = updatedMap,
                    serviceFeedback = s.serviceFeedback - realHubId,
                    pairedHosts = loadPairedHosts(),
                    sessionDrafts = migratedDrafts,
                    sessionAttachedImages = migratedImages,
                    sessionAttachedFiles = migratedFiles,
                    pinnedSessionIds = migratedPins,
                    unreadSessionKeys = reconciledUnread,
                    drawerOnlyUnread = s.drawerOnlyUnread && reconciledUnread.isNotEmpty(),
                )
            }
            persistCurrentPrefs()
            val protectedIds = setOfNotNull(_state.value.effectiveActiveHostId, realHubId)
            val evictedHosts = hostPool.releaseExcessHosts(maxConcurrent, protectedIds)
            if (evictedHosts.isNotEmpty()) {
                _state.update { s ->
                    var next = s.connectedHosts
                    for (evId in evictedHosts) {
                        next = next - evId
                    }
                    s.copy(connectedHosts = next)
                }
            }
            if (activateAfterConnect) {
                activateHostContext(realHubId)
            }
            if (resolvedViewerRole == ViewerRole.OWNER && HUB_SELF_UPDATE_CAPABILITY in hello.capabilities) {
                reconcilePostUpgradeReconnect(realHubId, status.hub.version)
                refreshHubUpdateStatus(hubId = realHubId, silent = true)
            }
            logRuntimeEvent(
                "MULTIHOST",
                "connected additional hub=$realHubId name=$displayName sessions=${sessions.size} totalHosts=${_state.value.connectedHosts.size}",
            )
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            logRuntimeEvent("MULTIHOST", "additional host connect failed hub=$hubId err=${t::class.simpleName}:${t.message}")
            _state.update { s ->
                val existing = s.connectedHosts[hubId] ?: return@update s
                s.copy(
                    connectedHosts = s.connectedHosts + (
                        hubId to existing.copy(
                            phase = HostConnectionPhase.OFFLINE,
                            lastError = t.message,
                        )
                    ),
                )
            }
            false
        }
    }

    /**
     * Silently connects up to [DESKTOP_MAX_CONCURRENT_HOSTS] (6 on Desktop, 2 on Mobile) paired
     * hosts in background Control-only mode so users never have to manually switch hosts.
     */
    private fun connectAdditionalPairedHostsInBackground() {
        if (!canSpawnAdditionalTransports) return
        val maxConcurrent = if (isDesktopPlatform()) DESKTOP_MAX_CONCURRENT_HOSTS else MOBILE_MAX_CONCURRENT_HOSTS
        val activeHubId = _state.value.effectiveActiveHostId
        val alreadyConnected = _state.value.connectedHosts
            .filterValues { it.phase == HostConnectionPhase.CONNECTED || it.phase == HostConnectionPhase.CONNECTING }
            .keys
        val remainingSlots = (maxConcurrent - alreadyConnected.size).coerceAtLeast(0)
        if (remainingSlots <= 0) return

        val candidates = loadPairedHosts()
            .filter { it.hubId != activeHubId && it.hubId !in alreadyConnected }
            .sortedByDescending { it.lastConnectedAt }
            .take(remainingSlots)
        if (candidates.isEmpty()) return

        backgroundMultiHostJob?.cancel()
        backgroundMultiHostJob = scope.launch {
            val tsnetPeers = ensureTsnetPeersLoadedForMultiHost()
            for ((index, host) in candidates.withIndex()) {
                if (!isActive) break
                val token = loadHostAccessToken(host.hubId)?.takeIf { it.isNotBlank() } ?: continue
                val endpointCandidates = buildEndpointCandidatesWithOnDemandTsnet(host, tsnetPeers)
                if (endpointCandidates.isEmpty()) continue
                if (index > 0) {
                    delay(120L)
                }
                launch {
                    val tempTransport = hostPool.getOrCreateTransport(host.hubId, epochMillis()).transport
                    val discovered = try {
                        tempTransport.discoverIntranetHub(
                            candidates = endpointCandidates,
                            waitWindowMs = 4_500L,
                            preferredHubId = host.hubId,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (discovered != null) {
                        connectAdditionalHost(
                            hubId = host.hubId,
                            baseUrl = discovered.baseUrl,
                            token = token,
                            expectedFingerprint = host.fingerprint.takeIf { it.length == 64 },
                            activateAfterConnect = false,
                        )
                    } else {
                        hostPool.removeAndDisconnect(host.hubId)
                    }
                }
            }
        }
    }

    private fun isEmbeddedTsnetProxyUrl(url: String): Boolean {
        val norm = normalizeHubBaseUrl(url)
        if (norm.isEmpty()) return false
        return _state.value.tsnetStatus.peers.any { peer ->
            val proxy = peer.localProxyUrl?.let(::normalizeHubBaseUrl).orEmpty()
            proxy.isNotEmpty() && proxy == norm
        }
    }

    private fun buildPersistedHostEndpoints(
        connectedBaseUrl: String,
        helloEndpoints: List<String>,
        relayUrls: List<String>,
    ): List<String> {
        val normalizedConnected = normalizeHubBaseUrl(connectedBaseUrl)
        val advertised = helloEndpoints + relayUrls
        // Never persist ephemeral loopback tsnet forwarder ports (`127.0.0.1:<randomPort>`) ahead of
        // real LAN / Tailscale endpoints — they change on every daemon restart.
        if (isEmbeddedTsnetProxyUrl(normalizedConnected) && advertised.isNotEmpty()) {
            return advertised
        }
        return (
            if (isDesktopPlatform()) {
                listOf(normalizedConnected) + helloEndpoints
            } else {
                helloEndpoints + listOf(normalizedConnected)
            }
            ) + relayUrls
    }

    private suspend fun ensureTsnetPeersLoadedForMultiHost(): List<MobileTsnetPeer> {
        val existing = _state.value.tsnetStatus.peers
        if (existing.any { !it.localProxyUrl.isNullOrBlank() }) {
            return existing
        }
        if (!isMobileTsnetAvailable() || !loadSavedTsnetEnabled()) {
            return existing
        }
        var cur = withTimeoutOrNull(10_000L) {
            try {
                startMobileTsnet(loadSavedTsnetControlUrl())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        }
        if (cur != null) {
            _state.update { it.copy(tsnetStatus = cur) }
        }
        val terminalStates = setOf("NeedsLogin", "NeedsMachineAuth", "Unavailable", "Error")
        if (cur?.backendState in terminalStates) {
            return cur?.peers ?: _state.value.tsnetStatus.peers
        }
        var attempt = 0
        while (
            attempt < 8 &&
            cur?.backendState !in terminalStates &&
            (cur?.backendState != "Running" || cur?.peers?.none { !it.localProxyUrl.isNullOrBlank() } == true)
        ) {
            delay(800L)
            val next = withTimeoutOrNull(5_000L) {
                try {
                    queryMobileTsnetStatus()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            }
            if (next != null) {
                cur = next
                _state.update { it.copy(tsnetStatus = next) }
            }
            attempt++
        }
        return cur?.peers ?: _state.value.tsnetStatus.peers
    }

    private fun buildEndpointCandidatesForPairedHost(
        host: PairedHost,
        tsnetPeers: List<MobileTsnetPeer>,
    ): List<String> {
        val out = LinkedHashSet<String>()
        val allowLoopback = isDesktopPlatform()
        for (ep in host.endpoints) {
            val norm = normalizeHubBaseUrl(ep)
            if (norm.isNotEmpty() && (allowLoopback || !norm.contains("127.0.0.1"))) {
                out.add(norm)
            }
        }
        val knownHostTokens = host.endpoints.mapNotNull { raw ->
            val afterScheme = raw.substringAfter("://", raw).substringBefore('/')
            afterScheme.substringBefore(':').trim().lowercase()
                .takeIf { it.isNotEmpty() && it != "127.0.0.1" && it != "localhost" }
        }.toSet() + setOfNotNull(host.name.trim().lowercase().takeIf { it.isNotEmpty() })
        for (peer in tsnetPeers) {
            val proxy = peer.localProxyUrl?.let { normalizeHubBaseUrl(it) }.orEmpty()
            if (proxy.isEmpty()) continue
            val cleanHost = peer.hostName.trim().lowercase()
            val strippedHubHost = cleanHost.removePrefix("lework-hub-")
            val cleanDns = peer.dnsName.trim().trimEnd('.').lowercase()
            val shortDns = cleanDns.substringBefore('.')
            val matches = peer.tailscaleIp.trim().lowercase() in knownHostTokens ||
                (cleanHost.isNotEmpty() && cleanHost in knownHostTokens) ||
                (strippedHubHost.isNotEmpty() && strippedHubHost in knownHostTokens) ||
                (cleanDns.isNotEmpty() && cleanDns in knownHostTokens) ||
                (shortDns.isNotEmpty() && shortDns in knownHostTokens)
            if (matches) {
                out.add(proxy)
            }
        }
        return out.toList()
    }

    private fun extractTailscaleIpFromUrl(rawUrl: String): String? {
        val afterScheme = rawUrl.substringAfter("://", rawUrl).substringBefore('/')
        val host = if (afterScheme.startsWith("[")) {
            afterScheme.substringAfter('[').substringBefore(']')
        } else {
            afterScheme.substringBefore(':')
        }.trim()
        if (host.lowercase().startsWith("fd7a:115c:a1e0:")) return host
        val parts = host.split('.')
        if (parts.size != 4) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        if (nums.any { it < 0 || it > 255 }) return null
        return if (nums[0] == 100 && nums[1] in 64..127) host else null
    }

    private suspend fun buildEndpointCandidatesWithOnDemandTsnet(
        host: PairedHost,
        tsnetPeers: List<MobileTsnetPeer>,
    ): List<String> {
        val base = buildEndpointCandidatesForPairedHost(host, tsnetPeers)
        if (!isMobileTsnetAvailable() || !loadSavedTsnetEnabled()) return base
        if (base.any { isEmbeddedTsnetProxyUrl(it) }) return base
        if (_state.value.tsnetStatus.backendState != "Running") return base
        val out = LinkedHashSet(base)
        for (ep in host.endpoints) {
            val tsIp = extractTailscaleIpFromUrl(ep) ?: continue
            val proxy = runCatching { ensureMobileTsnetForwarder(tsIp) }.getOrNull()
                ?.let(::normalizeHubBaseUrl)
                .orEmpty()
            if (proxy.isNotEmpty()) {
                out.add(proxy)
            }
        }
        return out.toList()
    }

    private fun pinnedFingerprintForHub(hubId: String): String? =
        loadPairedHosts()
            .firstOrNull { it.hubId == hubId }
            ?.fingerprint
            ?.trim()
            ?.lowercase()
            ?.takeIf { it.length == 64 }

    private fun canSilentTailscaleRenew(hubId: String, discover: HubDiscoverResult): Boolean {
        if (discover.tailscaleSameUser) return true
        return discover.isTailscaleAllowlisted && pinnedFingerprintForHub(hubId) != null
    }

    private fun matchesPinnedRenewal(
        hs: DirectTokenAuthResult,
        expectedHubId: String,
        expectedPinnedFp: String?,
    ): Boolean {
        if (hs.hub.id != expectedHubId) return false
        if (expectedPinnedFp.isNullOrBlank()) return true
        return hs.fingerprint.trim().equals(expectedPinnedFp, ignoreCase = true)
    }

    private fun buildDiscoveredTsnetHub(
        peer: MobileTsnetPeer?,
        ep: DiscoveredEndpoint,
        pairedHostIds: Set<String>,
        activeHostId: String?,
    ): DiscoveredTsnetHub {
        val hub = ep.discover.hub
        return DiscoveredTsnetHub(
            hub = hub,
            baseUrl = ep.baseUrl,
            wsUrl = ep.wsUrl,
            hostName = peer?.hostName?.takeIf { it.isNotBlank() } ?: hub.name,
            tailscaleIp = peer?.tailscaleIp.orEmpty(),
            os = peer?.os?.takeIf { it.isNotBlank() },
            tailscaleSameUser = ep.discover.tailscaleSameUser,
            tailscaleAccess = ep.discover.tailscaleAccess,
            tailscaleRole = ep.discover.tailscaleRole,
            tailscaleUser = ep.discover.tailscaleUser,
            ownerLoginName = peer?.ownerLoginName,
            ownerDisplayName = peer?.ownerDisplayName,
            sameUserPeer = peer?.sameUser ?: ep.discover.tailscaleSameUser,
            oauthEnabled = ep.discover.oauthEnabled,
            oauthProvider = ep.discover.oauthProvider,
            oauthDisplayName = ep.discover.oauthDisplayName,
            alreadyPaired = hub.id in pairedHostIds,
            isCurrentActive = activeHostId != null && hub.id == activeHostId,
        )
    }

    /**
     * Staggered background host refresh after foreground resume or network handoff so multiple
     * hosts recover smoothly without triggering a reconnect storm.
     */
    private fun resumeBackgroundHostsStaggered() {
        val state = _state.value
        state.connectedHosts.keys.filter { it != state.effectiveActiveHostId }.forEachIndexed { index, id ->
            scheduleBackgroundHostReconnect(id, (index + 1) * STAGGERED_BG_RESUME_DELAY_MS)
        }
    }

    private suspend fun refreshBackgroundHost(host: HostConnectionState, transport: HubTransport): Boolean {
        val refreshed = withTimeoutOrNull(2_500L) {
            runCatching { transport.listSessions() }.getOrNull()
        } ?: return false
        currentCoroutineContext().ensureActive()
        var unreadChanged = false
        val nowMs = epochMillis()
        _state.update { s ->
            val curEntry = s.connectedHosts[host.hubId] ?: return@update s
            val (nextUnread, changed) = reconcileSessionListUnread(
                state = s,
                hostId = host.hubId,
                previousSessions = curEntry.sessions,
                incomingSessions = refreshed,
                nowMs = nowMs,
            )
            if (changed) unreadChanged = true
            s.copy(
                connectedHosts = s.connectedHosts + (
                    host.hubId to curEntry.copy(
                        sessions = refreshed,
                        phase = HostConnectionPhase.CONNECTED,
                        lastActivityAtMs = nowMs,
                    )
                ),
                unreadSessionKeys = nextUnread,
                drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
            )
        }
        if (unreadChanged) {
            persistCurrentPrefs()
        }
        return true
    }

    private fun persistCurrentPrefs(st: ConsoleUiState = _state.value) {
        saveSessionPrefs(
            SavedSessionPrefs(
                engineId = st.selectedEngineId,
                providerId = st.selectedProviderId,
                modelId = st.selectedModelId,
                reasoningEffort = effortToWire(st.selectedEffort),
                mode = modeToWire(st.selectedMode.asDefaultMode),
                workspacePath = st.selectedWorkspacePath,
                lastModelByEngine = st.lastModelByEngine,
                favoriteModelKeys = st.favoriteModelKeys,
                pinnedSessionIds = st.pinnedSessionIds,
                pinnedPortals = sanitizePinnedPortals(st.pinnedPortals),
                dismissedUpdateTag = st.appUpdate.dismissedTag,
                sidebarGroupByProject = st.sidebarGroupingMode == SidebarGroupingMode.PROJECT,
                collapsedProjectGroupKeys = st.collapsedProjectGroupKeys.sorted(),
                unreadSessionKeys = st.unreadSessionKeys.take(MAX_PERSISTED_UNREAD_KEYS),
                trackedActiveSessionKeys = trackedActiveSessionKeys.value.take(MAX_PERSISTED_UNREAD_KEYS),
                themeMode = st.themeMode.wireId,
                localNotificationsEnabled = st.notificationCenter.localEnabled,
                notifyWhenFocusedOtherSession = st.notificationCenter.notifyWhenFocusedOtherSession,
                autoDetectClipboardShare = st.autoDetectClipboardShare,
            ),
        )
    }

    fun setAutoDetectClipboardShare(enabled: Boolean) {
        if (_state.value.autoDetectClipboardShare == enabled) return
        _state.update { it.copy(autoDetectClipboardShare = enabled) }
        if (!enabled) {
            sharing.clearDetectedClipboardShare()
        }
        persistCurrentPrefs()
    }

    private fun upsertPairedHost(
        hub: HubInfo,
        fingerprint: String?,
        endpoints: List<String>,
        userName: String,
        makeActive: Boolean = true,
    ) {
        val allowLoopback = isDesktopPlatform()
        val cleanEndpoints = endpoints
            .map { normalizeHubBaseUrl(it) }
            .filter { it.isNotBlank() && (allowLoopback || !it.contains("127.0.0.1")) }
            .distinct()
            .take(8)
        val existing = loadPairedHosts()
        val prev = existing.firstOrNull { it.hubId == hub.id }
        val mergedEndpoints = (cleanEndpoints + prev?.endpoints.orEmpty()).distinct().take(8)
        val updated = PairedHost(
            hubId = hub.id,
            name = hub.name,
            fingerprint = fingerprint?.lowercase() ?: prev?.fingerprint.orEmpty(),
            endpoints = mergedEndpoints,
            userName = userName,
            lastConnectedAt = epochMillis(),
            customName = prev?.customName,
            lastKnownVersion = hub.version.takeIf { it.isNotBlank() } ?: prev?.lastKnownVersion,
        )
        val nextList = (listOf(updated) + existing.filterNot { it.hubId == hub.id }).take(12)
        clearRemovedOAuthSessions(existing, nextList)
        savePairedHosts(nextList)
        if (makeActive) {
            saveActiveHostId(hub.id)
        }
        val persistedHosts = loadPairedHosts()
        _state.update { s ->
            val updatedConnected = s.connectedHosts[hub.id]?.let { entry ->
                s.connectedHosts + (hub.id to entry.copy(displayName = updated.displayName))
            } ?: s.connectedHosts
            s.copy(
                pairedHosts = persistedHosts,
                activeHostId = if (makeActive) hub.id else s.activeHostId,
                connectedHosts = updatedConnected,
            )
        }
    }

    fun bootstrapOrConnect() {
        consecutiveBonjourAutoRetries = 0
        lastBonjourAutoRetryMs = 0L
        bootstrapOrConnectInternal(loadActiveHostId(), trigger = "manual")
    }

    private fun bootstrapOrConnectInternal(preferredHubId: String?, trigger: String) {
        val incoming = observeIncomingPairingUri().value
        if (pairingInFlight || _state.value.pendingDeepLinkPairing != null || (!incoming.isNullOrBlank() && !isShareLink(incoming))) {
            logRuntimeEvent("CONNECT", "bootstrap skipped trigger=$trigger pairingInFlight=$pairingInFlight")
            return
        }
        bootstrapOrConnectToHost(preferredHubId, trigger = trigger)
    }

    private fun launchTsnetDiscoveryFeeder(): Job? {
        if (!isMobileTsnetAvailable() || !loadSavedTsnetEnabled()) return null
        return scope.launch {
            var cur = withTimeoutOrNull(10_000L) {
                runCatching { startMobileTsnet(loadSavedTsnetControlUrl()) }.getOrNull()
            }
            if (cur != null) {
                _state.update { it.copy(tsnetStatus = cur) }
            }
            var attempt = 0
            while (isActive && attempt < 7) {
                val hasReadyPeer = cur?.peers?.any { it.online && !it.localProxyUrl.isNullOrBlank() } == true
                if (hasReadyPeer) break
                delay(1_200L)
                val next = withTimeoutOrNull(5_000L) {
                    runCatching { queryMobileTsnetStatus() }.getOrNull()
                }
                if (next != null) {
                    cur = next
                    _state.update { it.copy(tsnetStatus = next) }
                }
                attempt++
            }
        }
    }

    private fun bootstrapOrConnectToHost(preferredHubId: String?, trigger: String = "manual") {
        manualPairingMode = false
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        resumeJob?.cancel()
        startBonjourDiscovery()
        val tsnetActive = isMobileTsnetAvailable() && loadSavedTsnetEnabled()
        logRuntimeEvent(
            "CONNECT",
            "bootstrapOrConnectToHost trigger=$trigger preferredHubId=${preferredHubId ?: "any"} tsnetActive=$tsnetActive",
        )
        val pairedHosts = loadPairedHosts()
        val preferredHostName = preferredHubId
            ?.let { id -> pairedHosts.firstOrNull { it.hubId == id }?.displayName?.trim() }
            ?.takeIf { it.isNotEmpty() }
        val initialStatusText = if (preferredHostName != null) {
            "正在连接「$preferredHostName」…"
        } else {
            "正在自动发现可用主机…"
        }
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.DISCOVERING,
                connectionError = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                pairedHosts = pairedHosts,
                activeHostId = preferredHubId,
                tsnetStatus = it.tsnetStatus.copy(available = isMobileTsnetAvailable()),
                authStatusText = initialStatusText,
            )
        }
        discoverJob = scope.launch {
            val feederJob = launchTsnetDiscoveryFeeder()
            val found = try {
                rpc.discoverIntranetHub(
                    candidates = candidateHubHttpUrls(),
                    dynamicCandidates = observeBonjourHubUrls(),
                    waitWindowMs = if (tsnetActive) 12_000L else 7_000L,
                    preferredHubId = preferredHubId,
                )
            } finally {
                feederJob?.cancel()
            }
            if (found == null) {
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = if (isDesktopPlatform()) {
                            "未发现可用主机：请确认目标主机上的 Lework Hub 正在运行，或使用下方「通过 SSH 连接」/「Tailscale 同账号组网」接入"
                        } else {
                            "未发现可用主机：请确认与主机处于同一 Wi‑Fi，或使用下方「扫码配对」/「Tailscale 同账号组网」接入"
                        },
                    )
                }
                return@launch
            }

            // Nothing learned from (unauthenticated) discovery is persisted; addresses are saved
            // only after the Hub has proven its identity and accepted our token (connectWithToken).
            _state.update {
                it.copy(
                    discoveredBaseUrl = found.baseUrl,
                    discoveredWsUrl = found.wsUrl,
                    oauthEnabled = found.discover.oauthEnabled,
                    oauthProvider = found.discover.oauthProvider,
                    oauthDisplayName = found.discover.oauthDisplayName,
                    hub = found.discover.hub,
                )
            }

            val allowSilentRenew = canSilentTailscaleRenew(found.discover.hub.id, found.discover)
            val hostToken = loadHostAccessToken(found.discover.hub.id)
            val cachedToken = hostToken ?: loadSavedAccessToken()
            if (!cachedToken.isNullOrBlank()) {
                val ok = connectWithToken(found.wsUrl, cachedToken, expectedHubId = found.discover.hub.id)
                if (ok) return@launch
                val stillHasToken =
                    !(loadHostAccessToken(found.discover.hub.id) ?: loadSavedAccessToken()).isNullOrBlank()
                if (stillHasToken && !allowSilentRenew) {
                    // Network/transport failure rather than invalid token: stay on retry screen without wiping token
                    return@launch
                }
            }

            // Zero-touch Tailscale handshake:
            // - Same-account owner nodes: always auto-handshake.
            // - Cross-account allowlisted nodes: ONLY auto-renew if previously paired & pinned by fingerprint;
            //   first-time connection ALWAYS requires explicit user confirmation in the discovered host card!
            if (allowSilentRenew) {
                val pinnedFp = if (found.discover.isTailscaleAllowlisted) {
                    pinnedFingerprintForHub(found.discover.hub.id)
                } else {
                    null
                }
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.CONNECTING,
                        authStatusText = if (found.discover.tailscaleSameUser) {
                            "已识别同账号 Tailscale 主机 ${found.discover.hub.name}，正在自动握手建联…"
                        } else {
                            "已识别已信任共享主机 ${found.discover.hub.name}，正在自动续期建联…"
                        },
                    )
                }
                val hs = runCatching {
                    rpc.authenticateViaTailscale(found.baseUrl, platformName())
                }.getOrNull()
                if (hs != null && matchesPinnedRenewal(hs, found.discover.hub.id, pinnedFp)) {
                    val userName = hs.user?.name ?: found.discover.tailscaleUser ?: "Owner"
                    saveAuthSession(hs.accessToken, userName)
                    saveHostAccessToken(hs.hub.id, hs.accessToken)
                    upsertPairedHost(hs.hub, hs.fingerprint, hs.endpoints, userName)
                    _state.update { it.copy(authUserName = userName) }
                    val ok = connectWithToken(
                        found.wsUrl,
                        hs.accessToken,
                        expectedHubId = hs.hub.id,
                        expectedFingerprint = pinnedFp ?: hs.fingerprint,
                    )
                    if (ok) return@launch
                } else if (hs != null && !pinnedFp.isNullOrBlank()) {
                    _state.update {
                        it.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            connectionError = "共享主机 ${found.discover.hub.name} 证书指纹与已配对记录不一致，已阻止自动续期",
                        )
                    }
                    return@launch
                }
            }

            if (found.discover.isTailscaleAllowlisted) {
                val matchedPeer = _state.value.tsnetStatus.peers.firstOrNull { peer ->
                    val proxy = peer.localProxyUrl?.let(::normalizeHubBaseUrl).orEmpty()
                    proxy.isNotEmpty() && proxy == normalizeHubBaseUrl(found.baseUrl)
                }
                val pairedIds = loadPairedHosts().map { it.hubId }.toSet()
                val discoveredCard = buildDiscoveredTsnetHub(
                    peer = matchedPeer,
                    ep = found,
                    pairedHostIds = pairedIds,
                    activeHostId = loadActiveHostId(),
                )
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.NEEDS_AUTH,
                        discoveredTsnetHubs = listOf(discoveredCard),
                        connectingTsnetHubId = null,
                        oauthEnabled = false,
                        oauthChallenge = null,
                        authStatusText = "发现共享主机 ${found.discover.hub.name}，请确认归属后点击连接",
                    )
                }
                return@launch
            }

            if (found.discover.oauthEnabled) {
                startOAuthLoginFlow(found.baseUrl, found.wsUrl)
            } else {
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.NEEDS_AUTH,
                        oauthChallenge = null,
                        authStatusText = if (isDesktopPlatform()) {
                            "已发现主机 ${found.discover.hub.name}，可通过 SSH、Tailscale、配对链接或令牌连接"
                        } else {
                            "已发现主机 ${found.discover.hub.name}，请扫码配对、Tailscale 同账号组网或输入令牌连接"
                        },
                    )
                }
            }
        }
    }

    fun startMobileTsnetLogin(customControlUrl: String? = null) {
        if (!isMobileTsnetAvailable()) {
            _state.update {
                it.copy(
                    connectionError = if (isDesktopPlatform()) {
                        "当前桌面端未启用内置 Tailscale 模块，请通过 SSH、配对链接或手动地址连接"
                    } else {
                        "当前设备客户端未内置 Tailscale 模块，请使用扫码配对或手动地址连接"
                    },
                )
            }
            return
        }
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        val cleanCtrl = customControlUrl?.trim()?.takeIf { it.isNotEmpty() }
        saveTsnetEnabled(true, cleanCtrl ?: "")
        _state.update {
            it.copy(
                tsnetLoggingIn = true,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.NEEDS_AUTH,
                connectionError = null,
                oauthEnabled = false,
                oauthChallenge = null,
                authStatusText = "正在启动内置 Tailscale 组网节点…",
            )
        }
        tsnetPollJob = scope.launch {
            val st = loginMobileTsnet(cleanCtrl)
            _state.update { it.copy(tsnetStatus = st) }
            if (st.backendState == "Running") {
                _state.update { it.copy(tsnetLoggingIn = false) }
                searchAndConnectViaTsnet()
                return@launch
            }
            val authUrl = st.authUrl
            if (!authUrl.isNullOrBlank() && isSafeExternalLink(authUrl)) {
                _state.update {
                    it.copy(
                        authStatusText = "请在浏览器登录与电脑主机相同的 Tailscale 账号，完成后自动发现并建联",
                    )
                }
                openExternalUrl(authUrl)
            } else if (!st.error.isNullOrBlank()) {
                _state.update {
                    it.copy(
                        tsnetLoggingIn = false,
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = "Tailscale 启动失败: ${st.error}",
                    )
                }
                return@launch
            }

            while (isActive) {
                delay(2_000L)
                val cur = queryMobileTsnetStatus()
                _state.update { it.copy(tsnetStatus = cur) }
                if (cur.backendState == "Running") {
                    _state.update { it.copy(tsnetLoggingIn = false) }
                    searchAndConnectViaTsnet()
                    break
                }
            }
        }
    }

    private fun checkTsnetAfterForegroundReturn() {
        scope.launch {
            val cur = queryMobileTsnetStatus()
            _state.update { it.copy(tsnetStatus = cur) }
            if (cur.backendState == "Running") {
                tsnetPollJob?.cancel()
                _state.update { it.copy(tsnetLoggingIn = false) }
                searchAndConnectViaTsnet()
            }
        }
    }

    /**
     * Exclusively searches untagged Tailscale peers under the exact same account via `tsnet`,
     * probes their `:64450` Hub endpoints directly (never hijacked by LAN / OAuth / old relays),
     * auto-connects when a single unique Hub responds, or presents an explicit picker when multiple Hubs exist.
     */
    fun searchAndConnectViaTsnet() {
        if (!isMobileTsnetAvailable()) return
        if (discoverJob?.isActive == true &&
            _state.value.connectionStatus == ConnectionStatus.CONNECTING &&
            _state.value.connectingTsnetHubId == null &&
            _state.value.authStatusText.contains("Tailscale")
        ) {
            return
        }
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()

        discoverJob = scope.launch {
            _state.update {
                it.copy(
                    tsnetLoggingIn = false,
                    discoveredTsnetHubs = emptyList(),
                    connectingTsnetHubId = null,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    connectionError = null,
                    oauthEnabled = false,
                    oauthChallenge = null,
                    authStatusText = "正在同步 Tailscale 同账号节点列表…",
                )
            }

            var status = startMobileTsnet(loadSavedTsnetControlUrl())
            _state.update { it.copy(tsnetStatus = status) }
            if (status.backendState != "Running") {
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.NEEDS_AUTH,
                        authStatusText = "Tailscale 尚未完成登录，请点击下方按钮登录",
                    )
                }
                return@launch
            }

            for (attempt in 0 until 4) {
                if (status.peers.any { !it.localProxyUrl.isNullOrBlank() }) break
                delay(1_200L)
                status = queryMobileTsnetStatus()
                _state.update { it.copy(tsnetStatus = status) }
            }

            val candidates = prioritizeTsnetPeers(
                status.peers.filter { !it.localProxyUrl.isNullOrBlank() },
                loadPairedHosts(),
                loadActiveHostId(),
            )
            if (candidates.isEmpty()) {
                val acct = status.loginName ?: "当前账号"
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = "Tailscale ($acct) 下暂未发现其他同账号设备。请在电脑终端执行：lework tsnet login 并登录同一账号",
                    )
                }
                return@launch
            }

            var currentCandidates = candidates
            var probed = emptyList<Pair<MobileTsnetPeer, dev.lework.transport.DiscoveredEndpoint>>()
            // Newly authorized or freshly woken tsnet nodes can flip to "Running" 1–3s before
            // remote peers receive the new WireGuard public key via Tailscale NetMap or DERP warms up.
            // Probe non-mobile desktop/server hosts first with a 12s window so cold 5G DERP handshakes
            // aren't starved or cut off prematurely by offline/mobile peers.
            for (probeRound in 0 until 3) {
                val primaryBatch = currentCandidates.filterNot { it.isMobileClientNode() }.ifEmpty { currentCandidates }
                val peerSummary = primaryBatch.take(4).joinToString(", ") { it.hostName }
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.CONNECTING,
                        authStatusText = "正在通过 Tailscale 探测同账号节点 ($peerSummary) 并握手…",
                    )
                }

                probed = coroutineScope {
                    primaryBatch.map { peer ->
                        async {
                            val proxyUrl = peer.localProxyUrl ?: return@async null
                            val ep = rpc.probeDirectEndpoint(proxyUrl, timeoutMs = 12_000L)
                            if (ep != null) peer to ep else null
                        }
                    }.mapNotNull { it.await() }
                }
                if (primaryBatch.size < currentCandidates.size && probed.none { it.second.discover.supportsTailscaleHandshake }) {
                    val fallbackBatch = currentCandidates.filter { it.isMobileClientNode() }
                    // Keep primary responders first for the saved-token path if neither batch supports the handshake.
                    probed += coroutineScope {
                        fallbackBatch.map { peer ->
                            async {
                                val proxyUrl = peer.localProxyUrl ?: return@async null
                                val ep = rpc.probeDirectEndpoint(proxyUrl, timeoutMs = 6_000L)
                                if (ep != null) peer to ep else null
                            }
                        }.mapNotNull { it.await() }
                    }
                }

                if (probed.any { it.second.discover.supportsTailscaleHandshake } || (probed.isNotEmpty() && probeRound == 2)) {
                    break
                }
                if (probeRound < 2) {
                    delay(1_400L)
                    val refreshed = queryMobileTsnetStatus()
                    _state.update { it.copy(tsnetStatus = refreshed) }
                    val nextCandidates = prioritizeTsnetPeers(
                        refreshed.peers.filter { !it.localProxyUrl.isNullOrBlank() },
                        loadPairedHosts(),
                        loadActiveHostId(),
                    )
                    if (nextCandidates.isNotEmpty()) {
                        currentCandidates = nextCandidates
                    }
                }
            }

            if (probed.isEmpty()) {
                val peerSummary = currentCandidates.take(4).joinToString(", ") { it.hostName }
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = "已发现同账号节点 [$peerSummary]，但未检测到开启 Tailscale 组网的 Lework 主机服务。请在目标电脑执行：lework tsnet login",
                    )
                }
                return@launch
            }

            val pairedHostIds = loadPairedHosts().map { it.hubId }.toSet()
            val activeHostId = loadActiveHostId()
            val dedupedByHubId = linkedMapOf<String, Pair<MobileTsnetPeer, dev.lework.transport.DiscoveredEndpoint>>()
            for (entry in probed) {
                val key = entry.second.discover.hub.id.ifBlank { entry.second.baseUrl }
                val existing = dedupedByHubId[key]
                val betterPriority = existing == null ||
                    (!existing.second.discover.tailscaleSameUser && entry.second.discover.tailscaleSameUser) ||
                    (!existing.second.discover.supportsTailscaleHandshake && entry.second.discover.supportsTailscaleHandshake)
                if (betterPriority) {
                    dedupedByHubId[key] = entry
                }
            }

            val uniqueHubs = dedupedByHubId.values.map { (peer, ep) ->
                buildDiscoveredTsnetHub(peer, ep, pairedHostIds, activeHostId)
            }

            if (uniqueHubs.size == 1) {
                val single = uniqueHubs.single()
                val requiresFirstTimeSharedConfirmation =
                    (single.isAllowlistedSharedHost || !single.sameUserPeer) &&
                        pinnedFingerprintForHub(single.hub.id) == null
                if (!requiresFirstTimeSharedConfirmation) {
                    connectToDiscoveredTsnetHub(single, status.displayName)
                    return@launch
                }
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.NEEDS_AUTH,
                        discoveredTsnetHubs = uniqueHubs,
                        connectingTsnetHubId = null,
                        connectionError = null,
                        oauthEnabled = false,
                        oauthChallenge = null,
                        authStatusText = if (single.isAllowlistedSharedHost) {
                            "发现共享主机 ${single.hub.name}，请确认归属后点击连接"
                        } else {
                            "发现跨账号主机 ${single.hub.name}，请确认归属后再连接"
                        },
                    )
                }
                return@launch
            }

            logRuntimeEvent(
                "TSNET",
                "discovered multiple hubs count=${uniqueHubs.size} keys=${uniqueHubs.joinToString(",") { it.selectionKey }}",
            )
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.NEEDS_AUTH,
                    discoveredTsnetHubs = uniqueHubs,
                    connectingTsnetHubId = null,
                    connectionError = null,
                    oauthEnabled = false,
                    oauthChallenge = null,
                    authStatusText = "发现 ${uniqueHubs.size} 台可用主机，请选择要连接的设备",
                )
            }
        }
    }

    fun selectDiscoveredTsnetHub(hubId: String) {
        val current = _state.value
        if (current.connectingTsnetHubId != null) return
        val target = current.discoveredTsnetHubs.firstOrNull { it.selectionKey == hubId } ?: return
        val key = target.selectionKey
        logRuntimeEvent("TSNET", "selectDiscoveredTsnetHub key=$key host=${target.hostName}")
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        _state.update {
            it.copy(
                connectingTsnetHubId = key,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectionError = null,
                oauthChallenge = null,
                authStatusText = "正在通过 Tailscale 连接主机 ${target.hub.name}…",
            )
        }
        discoverJob = scope.launch {
            try {
                connectToDiscoveredTsnetHub(target, _state.value.tsnetStatus.displayName)
            } finally {
                _state.update { s ->
                    if (s.connectingTsnetHubId == key) s.copy(connectingTsnetHubId = null) else s
                }
            }
        }
    }

    private suspend fun connectToDiscoveredTsnetHub(
        target: DiscoveredTsnetHub,
        statusDisplayName: String?,
    ) {
        _state.update {
            it.copy(
                discoveredBaseUrl = target.baseUrl,
                discoveredWsUrl = target.wsUrl,
                oauthEnabled = target.oauthEnabled,
                oauthProvider = target.oauthProvider,
                oauthDisplayName = target.oauthDisplayName,
                hub = target.hub,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectionError = null,
                oauthChallenge = null,
            )
        }

        var lastErr: String? = null
        var handshakeConnectAttempted = false
        if (target.supportsTailscaleHandshake) {
            val expectedPinnedFp = if (target.isAllowlistedSharedHost) {
                pinnedFingerprintForHub(target.hub.id)
            } else {
                null
            }
            _state.update {
                it.copy(
                    authStatusText = if (target.tailscaleSameUser) {
                        "已验证同账号主机 ${target.hub.name}，正在签发设备凭证…"
                    } else {
                        "已验证共享主机 ${target.hub.name}，正在签发受限访问凭证…"
                    },
                )
            }
            val hsResult = try {
                Result.success(rpc.authenticateViaTailscale(target.baseUrl, platformName()))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            hsResult.onSuccess { hs ->
                if (!matchesPinnedRenewal(hs, target.hub.id, expectedPinnedFp)) {
                    lastErr = "共享主机 ${target.hub.name} 证书指纹与已配对记录不一致，已阻止连接"
                } else {
                    val userName = hs.user?.name ?: target.tailscaleUser ?: statusDisplayName ?: "Owner"
                    saveAuthSession(hs.accessToken, userName)
                    saveHostAccessToken(hs.hub.id, hs.accessToken)
                    upsertPairedHost(hs.hub, hs.fingerprint, hs.endpoints, userName)
                    _state.update { it.copy(authUserName = userName) }
                    handshakeConnectAttempted = true
                    if (connectWithToken(
                            target.wsUrl,
                            hs.accessToken,
                            expectedHubId = hs.hub.id,
                            expectedFingerprint = expectedPinnedFp ?: hs.fingerprint,
                        )
                    ) {
                        return
                    }
                    lastErr = _state.value.connectionError
                        ?: if (target.tailscaleSameUser) {
                            "已通过同账号校验，但连接主机 ${target.hub.name} 鉴权未通过，请重试或选择其他主机"
                        } else {
                            "已通过共享白名单校验，但连接主机 ${target.hub.name} 鉴权未通过，请重试或选择其他主机"
                        }
                }
            }.onFailure { err ->
                lastErr = err.message ?: "Tailscale 握手失败"
            }
        }

        if (!handshakeConnectAttempted) {
            val activeHostId = loadActiveHostId()
            val legacyGlobalToken = loadSavedAccessToken().takeIf {
                !target.supportsTailscaleHandshake &&
                    (activeHostId == target.hub.id || (activeHostId == null && loadPairedHosts().isEmpty()))
            }
            val existingToken = loadHostAccessToken(target.hub.id) ?: legacyGlobalToken
            if (!existingToken.isNullOrBlank()) {
                if (connectWithToken(target.wsUrl, existingToken, expectedHubId = target.hub.id)) {
                    return
                }
                lastErr = lastErr ?: _state.value.connectionError
            }
        }

        if (!target.supportsTailscaleHandshake && target.oauthEnabled) {
            _state.update {
                it.copy(
                    connectingTsnetHubId = null,
                    connectionError = null,
                )
            }
            startOAuthLoginFlow(target.baseUrl, target.wsUrl)
            return
        }

        val fallbackErr = when {
            target.tailscaleSameUser -> "连接同账号主机 ${target.hub.name} 失败，请重试或选择其他主机"
            target.isAllowlistedSharedHost -> "连接共享主机 ${target.hub.name} 失败，请重试或联系主机管理员确认白名单状态"
            else -> "已连通主机 ${target.hub.name}，但当前账号未获得该主机访问授权，请联系主机管理员加入白名单或扫码配对"
        }
        _state.update {
            it.copy(
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.ERROR,
                connectionError = lastErr ?: fallbackErr,
            )
        }
    }

    fun logoutMobileTsnetAccount() {
        val current = _state.value
        val normalizedCurrentBase = normalizeHubBaseUrl(current.discoveredBaseUrl)
        val discoveredPointsToTsnet = normalizedCurrentBase.isNotEmpty() && (
            current.discoveredTsnetHubs.any { normalizeHubBaseUrl(it.baseUrl) == normalizedCurrentBase } ||
                current.tsnetStatus.peers.any { peer ->
                    val proxy = peer.localProxyUrl?.let { normalizeHubBaseUrl(it) }.orEmpty()
                    proxy.isNotEmpty() && proxy == normalizedCurrentBase
                }
            )
        val activeTsnetWork =
            current.discoveredTsnetHubs.isNotEmpty() ||
                current.connectingTsnetHubId != null ||
                discoveredPointsToTsnet ||
                (discoverJob?.isActive == true && current.authStatusText.contains("Tailscale"))
        if (activeTsnetWork) {
            discoverJob?.cancel()
        }
        if (activeTsnetWork || !current.hasEnteredWorkspace) {
            oauthPollJob?.cancel()
        }
        tsnetPollJob?.cancel()
        saveTsnetEnabled(false)
        _state.update { s ->
            val resetAuthUi = !s.hasEnteredWorkspace
            s.copy(
                tsnetLoggingIn = false,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                oauthEnabled = if (resetAuthUi) false else s.oauthEnabled,
                oauthChallenge = if (resetAuthUi) null else s.oauthChallenge,
                connectionError = if (resetAuthUi) null else s.connectionError,
                discoveredBaseUrl = if (resetAuthUi && discoveredPointsToTsnet) "" else s.discoveredBaseUrl,
                discoveredWsUrl = if (resetAuthUi && discoveredPointsToTsnet) "" else s.discoveredWsUrl,
                connectionStatus = if (resetAuthUi) ConnectionStatus.NEEDS_AUTH else s.connectionStatus,
                authStatusText = if (resetAuthUi) {
                    "已退出 Tailscale 账号，请重新登录或选择其他方式连接"
                } else {
                    s.authStatusText
                },
            )
        }
        scope.launch {
            val st = logoutMobileTsnet()
            _state.update {
                it.copy(
                    tsnetStatus = st,
                    tsnetLoggingIn = false,
                    discoveredTsnetHubs = emptyList(),
                    connectingTsnetHubId = null,
                )
            }
        }
    }

    fun scanQrAndPair() {
        if (!canScanQrCode()) return
        requestQrCodeScan { scanned ->
            if (!scanned.isNullOrBlank()) {
                redeemPairingInput(scanned)
            }
        }
    }

    private fun detectClipboardPairingPreview(): PendingDeepLinkPairing? {
        if (!isDesktopPlatform()) return null
        val raw = runCatching { readTextFromClipboard()?.trim() }.getOrNull().orEmpty()
        if (raw.isEmpty()) return null
        if (!raw.startsWith("lework://", ignoreCase = true) && !raw.startsWith("{")) return null
        val payload = parsePairingPayload(raw) ?: return null
        val primaryUrl = (payload.urls + listOf(payload.url))
            .map { normalizeHubBaseUrl(it) }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        if (primaryUrl.isEmpty()) return null
        val shortFp = payload.fp?.trim()?.takeIf { it.length >= 16 }?.let { HubAttestation.shortFingerprint(it) }
        return PendingDeepLinkPairing(
            rawUri = raw,
            hostName = payload.name.ifBlank { "Lework Hub" },
            primaryUrl = primaryUrl,
            shortFingerprint = shortFp,
        )
    }

    fun confirmClipboardPairing() {
        val preview = _state.value.clipboardPairingPreview ?: return
        _state.update { it.copy(clipboardPairingPreview = null) }
        redeemPairingInput(preview.rawUri)
    }

    fun dismissClipboardPairing() {
        _state.update { it.copy(clipboardPairingPreview = null) }
    }

    fun pastePairingFromClipboard() {
        val clip = readTextFromClipboard()?.trim().orEmpty()
        if (clip.startsWith("lework://", ignoreCase = true) || clip.startsWith("{")) {
            redeemPairingInput(clip)
        } else {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = "剪贴板中未检测到配对链接：请在目标主机运行 lework pair 并复制 lework://pair?... 链接",
                )
            }
        }
    }

    fun pairViaSshHost(sshTarget: String) {
        val clean = sshTarget.trim()
        if (clean.isEmpty() || _state.value.sshPairingInProgress) return
        val epoch = ++pairingSessionEpoch
        pairingInFlight = false
        sshPairingJob?.cancel()
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        resumeJob?.cancel()
        _state.update {
            it.copy(
                sshPairingInProgress = true,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectionError = null,
                authStatusText = "正在通过 SSH 连接 $clean 自动获取一次性配对凭证…",
            )
        }
        sshPairingJob = scope.launch {
            try {
                val res = requestSshHostPairingLink(clean)
                if (epoch != pairingSessionEpoch) return@launch
                _state.update { it.copy(sshPairingInProgress = false) }
                res.fold(
                    onSuccess = { deepLink ->
                        if (epoch == pairingSessionEpoch) {
                            redeemPairingInput(deepLink)
                        }
                    },
                    onFailure = { err ->
                        if (epoch == pairingSessionEpoch) {
                            _state.update {
                                it.copy(
                                    connectionStatus = ConnectionStatus.ERROR,
                                    connectionError = err.message ?: "通过 SSH 连接 $clean 失败",
                                )
                            }
                        }
                    },
                )
            } finally {
                if (epoch == pairingSessionEpoch) {
                    _state.update { it.copy(sshPairingInProgress = false) }
                }
            }
        }
    }

    private fun promptDeepLinkPairingConfirmation(rawInput: String) {
        val payload = parsePairingPayload(rawInput)
        if (payload == null) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = if (isDesktopPlatform()) {
                        "无法识别配对链接，请在目标主机运行 lework pair 重新生成"
                    } else {
                        "无法识别配对链接，请在目标主机运行 lework pair 后重新扫码"
                    },
                )
            }
            return
        }
        val primaryUrl = (payload.urls + listOf(payload.url))
            .map { normalizeHubBaseUrl(it) }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
        if (primaryUrl.isEmpty()) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = "配对链接缺少有效主机地址",
                )
            }
            return
        }
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        resumeJob?.cancel()
        val shortFp = payload.fp?.trim()?.takeIf { it.length >= 16 }?.let { HubAttestation.shortFingerprint(it) }
        _state.update {
            it.copy(
                pendingDeepLinkPairing = PendingDeepLinkPairing(
                    rawUri = rawInput,
                    hostName = payload.name.ifBlank { "Lework Hub" },
                    primaryUrl = primaryUrl,
                    shortFingerprint = shortFp,
                ),
            )
        }
    }

    fun confirmPendingDeepLinkPairing() {
        val pending = _state.value.pendingDeepLinkPairing ?: return
        _state.update { it.copy(pendingDeepLinkPairing = null) }
        redeemPairingInput(pending.rawUri)
    }

    fun dismissPendingDeepLinkPairing() {
        val wasPending = _state.value.pendingDeepLinkPairing != null
        _state.update { it.copy(pendingDeepLinkPairing = null) }
        if (wasPending && !_state.value.hasEnteredWorkspace) {
            bootstrapOrConnect()
        }
    }

    fun redeemPairingInput(rawInput: String) {
        val payload = parsePairingPayload(rawInput)
        if (payload == null) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = if (isDesktopPlatform()) {
                        "无法识别配对信息，请在目标主机运行 lework pair 后重新复制链接"
                    } else {
                        "无法识别配对信息，请在目标主机运行 lework pair 后重新扫码"
                    },
                )
            }
            return
        }
        val candidates = (payload.urls + listOf(payload.url))
            .map { normalizeHubBaseUrl(it) }
            .filter { it.isNotEmpty() }
            .distinct()
        if (candidates.isEmpty()) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = "配对链接缺少有效主机地址",
                )
            }
            return
        }

        manualPairingMode = false
        pairingInFlight = true
        val epoch = ++pairingSessionEpoch
        sshPairingJob?.cancel()
        sshPairingJob = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        resumeJob?.cancel()
        _state.update {
            it.copy(
                hasEnteredWorkspace = false,
                sshPairingInProgress = false,
                clipboardPairingPreview = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.CONNECTING,
                connectionError = null,
                authStatusText = "正在与主机 ${payload.name.ifBlank { "Lework Hub" }} 验证指纹并建立安全连接…",
            )
        }
        discoverJob = scope.launch {
            try {
                var lastError: Throwable? = null
                for (baseUrl in candidates) {
                    if (epoch != pairingSessionEpoch) return@launch
                    try {
                        val auth = rpc.redeemPairingCode(
                            baseUrl = baseUrl,
                            pairCode = payload.pairCode,
                            staticToken = payload.token,
                            expectedFingerprint = payload.fp,
                            deviceName = platformName(),
                        )
                        if (epoch != pairingSessionEpoch) return@launch
                        val userName = auth.user?.name ?: "Owner"
                        saveAuthSession(auth.accessToken, userName)
                        saveHostAccessToken(auth.hub.id, auth.accessToken)
                        upsertPairedHost(
                            hub = auth.hub,
                            fingerprint = auth.fingerprint,
                            endpoints = auth.endpoints + candidates,
                            userName = userName,
                        )
                        val wsUrl = hubWsUrlOf(baseUrl)
                        _state.update {
                            it.copy(
                                discoveredBaseUrl = baseUrl,
                                discoveredWsUrl = wsUrl,
                                authUserName = userName,
                                hub = auth.hub,
                            )
                        }
                        if (connectWithToken(
                                wsUrl,
                                auth.accessToken,
                                expectedHubId = auth.hub.id,
                                expectedFingerprint = auth.fingerprint,
                            )
                        ) {
                            return@launch
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        lastError = t
                    }
                }
                if (epoch != pairingSessionEpoch) return@launch
                _state.update {
                    it.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        connectionError = lastError?.message ?: "配对连接失败，请确认当前设备可访问目标主机网络",
                    )
                }
            } finally {
                if (epoch == pairingSessionEpoch) {
                    pairingInFlight = false
                }
            }
        }
    }

    fun switchPairedHost(hubId: String) {
        if (hubId == _state.value.hub?.id && _state.value.hasEnteredWorkspace) return
        if (!_state.value.hasEnteredWorkspace && previousWorkspaceSnapshot?.hub?.id == hubId) {
            cancelPairAnotherHost()
            return
        }
        // Fast-path: target host is already alive in the multi-host pool -> 0ms hot switch!
        val existingEntry = _state.value.connectedHosts[hubId]
        if (existingEntry != null && existingEntry.phase == HostConnectionPhase.CONNECTED && hostPool.transportFor(hubId) != null) {
            logRuntimeEvent("HOST", "switchPairedHost hot-switch target=$hubId prev=${_state.value.hub?.id ?: "none"}")
            if (_state.value.canReturnToWorkspace) {
                discoverJob?.cancel()
                oauthPollJob?.cancel()
                tsnetPollJob?.cancel()
            }
            manualPairingMode = false
            previousWorkspaceSnapshot = null
            activateHostContext(targetHubId = hubId, targetSessionId = null)
            return
        }
        // Non-destructive background connect when another host is already active in workspace
        if (canSpawnAdditionalTransports && _state.value.hasEnteredWorkspace && _state.value.connectedHosts.isNotEmpty()) {
            val hostMeta = loadPairedHosts().firstOrNull { it.hubId == hubId }
            val hostToken = loadHostAccessToken(hubId)
            val initialEndpoints = hostMeta?.let { buildEndpointCandidatesForPairedHost(it, _state.value.tsnetStatus.peers) }.orEmpty()
            val canWarmTsnet = isMobileTsnetAvailable() && loadSavedTsnetEnabled()
            if (hostMeta != null && !hostToken.isNullOrBlank() && (initialEndpoints.isNotEmpty() || canWarmTsnet)) {
                logRuntimeEvent("HOST", "switchPairedHost non-destructive pool connect target=$hubId")
                scope.launch {
                    val tsnetPeers = ensureTsnetPeersLoadedForMultiHost()
                    val endpoints = buildEndpointCandidatesWithOnDemandTsnet(hostMeta, tsnetPeers)
                    if (endpoints.isNotEmpty()) {
                        val tempTransport = hostPool.getOrCreateTransport(hubId, epochMillis()).transport
                        val found = try {
                            tempTransport.discoverIntranetHub(
                                candidates = endpoints,
                                waitWindowMs = 6_500L,
                                preferredHubId = hubId,
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (found != null) {
                            val ok = connectAdditionalHost(
                                hubId = hubId,
                                baseUrl = found.baseUrl,
                                token = hostToken,
                                expectedFingerprint = hostMeta.fingerprint.takeIf { it.length == 64 },
                                activateAfterConnect = true,
                            )
                            if (ok) return@launch
                        } else {
                            hostPool.removeAndDisconnect(hubId)
                        }
                    }
                    showPromptNotice("暂未连上主机「${hostMeta.displayName}」，当前连接不受影响")
                }
                return
            }
        }
        logRuntimeEvent("HOST", "switchPairedHost cold-switch target=$hubId prev=${_state.value.hub?.id ?: "none"}")
        consecutiveBonjourAutoRetries = 0
        lastBonjourAutoRetryMs = 0L
        manualPairingMode = false
        previousWorkspaceSnapshot = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        resumeJob?.cancel()
        warmSubscribedSessionIds.clear()
        clearCatchUpTracking()
        switchSubscriptionTo(null)
        sessionNavHistory.clear()
        sessionNavIndex = -1
        consecutiveReconnectFailures = 0
        saveActiveHostId(hubId)
        val hostToken = loadHostAccessToken(hubId)
        val hostMeta = loadPairedHosts().firstOrNull { it.hubId == hubId }
        if (!hostToken.isNullOrBlank()) {
            saveAuthSession(hostToken, hostMeta?.userName ?: "Owner")
        }
        _state.update {
            it.withoutPluginState().copy(
                hasEnteredWorkspace = false,
                canReturnToWorkspace = false,
                returnWorkspaceHostName = null,
                clipboardPairingPreview = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.DISCOVERING,
                connectionError = null,
                canNavigateSessionHistoryBack = false,
                canNavigateSessionHistoryForward = false,
                turnRecoveryBanner = null,
                retryingTurn = false,
                activeHostId = hubId,
                activeSessionHostId = hubId,
                topLevelWorkspaceHostId = null,
                sidebarHostFilterId = null,
                workspaces = emptyList(),
                sessions = emptyList(),
                activeSessionId = null,
                authUserName = hostMeta?.userName ?: it.authUserName,
                sessionDrafts = emptyMap(),
                sessionAttachedImages = emptyMap(),
                sessionAttachedFiles = emptyMap(),
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                filePreviewStack = emptyList(),
            )
        }
        clearInlineImageThumbnailCache()
        scope.launch {
            rpc.disconnect()
            bootstrapOrConnectToHost(hubId)
        }
    }

    fun preparePairAnotherHost() {
        logRuntimeEvent("HOST", "preparePairAnotherHost")
        val prev = _state.value
        if (!prev.hasEnteredWorkspace && previousWorkspaceSnapshot != null) {
            val clipPreview = detectClipboardPairingPreview()
            _state.update { it.copy(clipboardPairingPreview = clipPreview) }
            return
        }
        val wasInWorkspace = prev.hasEnteredWorkspace
        manualPairingMode = true
        pairingInFlight = false
        pairingSessionEpoch++
        sshPairingJob?.cancel()
        sshPairingJob = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        resumeJob?.cancel()
        consecutiveReconnectFailures = 0
        if (wasInWorkspace) {
            previousWorkspaceSnapshot = PreviousWorkspaceSnapshot(
                connectionStatus = prev.connectionStatus,
                discoveredBaseUrl = prev.discoveredBaseUrl,
                discoveredWsUrl = prev.discoveredWsUrl,
                oauthEnabled = prev.oauthEnabled,
                oauthProvider = prev.oauthProvider,
                oauthDisplayName = prev.oauthDisplayName,
                hub = prev.hub,
                hostDisplayName = prev.activeHostDisplayName,
                authStatusText = prev.authStatusText,
                activeHostId = loadActiveHostId() ?: prev.hub?.id,
                savedAccessToken = loadSavedAccessToken(),
                savedUserName = loadSavedAuthUserName() ?: prev.authUserName,
                lastGoodBaseUrl = loadLastGoodHubUrl(),
            )
        } else {
            previousWorkspaceSnapshot = null
            warmSubscribedSessionIds.clear()
            clearCatchUpTracking()
            switchSubscriptionTo(null)
        }
        val clipPreview = detectClipboardPairingPreview()
        _state.update {
            val frozenHosts = if (wasInWorkspace) snapshotActiveHostIntoMap(it) else it.connectedHosts
            it.copy(
                hasEnteredWorkspace = false,
                canReturnToWorkspace = wasInWorkspace,
                returnWorkspaceHostName = if (wasInWorkspace) prev.activeHostDisplayName else null,
                connectedHosts = frozenHosts,
                clipboardPairingPreview = clipPreview,
                connectionStatus = ConnectionStatus.NEEDS_AUTH,
                oauthEnabled = false,
                oauthProvider = null,
                oauthDisplayName = null,
                oauthChallenge = null,
                oauthStarting = false,
                oauthLoginHosts = emptyList(),
                connectionError = null,
                turnRecoveryBanner = null,
                retryingTurn = false,
                discoveredBaseUrl = "",
                discoveredWsUrl = "",
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                pairedHosts = loadPairedHosts(),
                sshConfigHosts = listSshConfigHosts(),
                sshPairingInProgress = false,
                tsnetLoggingIn = false,
                tsnetStatus = it.tsnetStatus.copy(available = isMobileTsnetAvailable()),
                authStatusText = if (isDesktopPlatform()) {
                    "可通过 SSH 一键连接、粘贴配对链接、使用 Tailscale 发现，或点击下方已配对主机切换"
                } else {
                    "可扫码配对新主机、使用 Tailscale 同账号发现，或点击下方已配对主机切换"
                },
            )
        }
        discoverJob = scope.launch {
            if (!wasInWorkspace) {
                rpc.disconnect()
            } else if (!isDesktopPlatform()) {
                launch { discoverOAuthLoginHosts(prev.discoveredBaseUrl) }
            }
            if (isMobileTsnetAvailable() && loadSavedTsnetEnabled()) {
                runCatching {
                    val st = startMobileTsnet(loadSavedTsnetControlUrl())
                    if (manualPairingMode && !_state.value.hasEnteredWorkspace) {
                        _state.update { it.copy(tsnetStatus = st) }
                    }
                    if (wasInWorkspace && st.backendState == "Running") {
                        probeTsnetHubsSilentlyForPicker(st)
                    }
                }
            }
        }
    }

    // Only inspect public login options here. Normal bootstrap would reuse credentials
    // and navigate away from the picker before the user has chosen a host.
    private suspend fun discoverOAuthLoginHosts(currentBaseUrl: String) {
        startBonjourDiscovery()
        val candidates = listOf(currentBaseUrl) + candidateHubHttpUrls()
        val seen = mutableSetOf<String>()
        withTimeoutOrNull(7_000L) {
            observeBonjourHubUrls().collect { urls ->
                for (raw in candidates + urls) {
                    val base = normalizeHubBaseUrl(raw)
                    if (base.isBlank() || !seen.add(base)) continue
                    launch { probeOAuthLoginHost(base) }
                }
            }
        }
    }

    private suspend fun probeOAuthLoginHost(base: String) {
        val info = rpc.probeDirectEndpoint(base, timeoutMs = 4_500L)?.discover ?: return
        if (!info.ok || !info.oauthEnabled || info.hub.id.isBlank() || info.isTailscaleAllowlisted) return
        // Mirror the transport's pinned-only OAuth policy without trusting discovery to add pins.
        val fp = HubTrust.observedFor(base)
        val pairedFp = pinnedFingerprintForHub(info.hub.id)
        val host = OAuthLoginHost(
            hub = info.hub,
            baseUrl = base,
            provider = info.oauthProvider,
            displayName = info.oauthDisplayName?.takeIf { it.isNotBlank() } ?: "SSO",
            requiresPairing = (pairedFp != null && fp != pairedFp) ||
                (HubTrust.pinned().isNotEmpty() && (fp == null || !HubTrust.isPinned(fp))),
        )
        currentCoroutineContext().ensureActive()
        _state.update { state ->
            val hosts = state.oauthLoginHosts
            val existing = hosts.firstOrNull { it.hub.id == host.hub.id }
            when {
                !state.canReturnToWorkspace || state.oauthEnabled -> state
                existing == null -> state.copy(oauthLoginHosts = hosts + host)
                existing.requiresPairing && !host.requiresPairing -> state.copy(oauthLoginHosts = hosts - existing + host)
                else -> state
            }
        }
    }

    fun selectOAuthLoginHost(hubId: String) {
        val state = _state.value
        if (!state.canReturnToWorkspace || state.oauthEnabled || state.connectionStatus != ConnectionStatus.NEEDS_AUTH) return
        val host = state.oauthLoginHosts.firstOrNull { it.hub.id == hubId && !it.requiresPairing } ?: return
        discoverJob?.cancel()
        tsnetPollJob?.cancel()
        _state.update {
            it.copy(
                discoveredBaseUrl = host.baseUrl,
                discoveredWsUrl = hubWsUrlOf(host.baseUrl),
                hub = host.hub,
                oauthEnabled = true,
                oauthProvider = host.provider,
                oauthDisplayName = host.displayName,
                oauthLoginHosts = emptyList(),
                tsnetLoggingIn = false,
            )
        }
        startOAuthLoginFlow(openOnReady = true)
    }

    private suspend fun probeTsnetHubsSilentlyForPicker(status: MobileTsnetStatus) {
        val candidates = prioritizeTsnetPeers(
            status.peers.filter { !it.localProxyUrl.isNullOrBlank() && !it.isMobileClientNode() },
            loadPairedHosts(),
            loadActiveHostId(),
        )
        if (candidates.isEmpty()) return
        val probed = coroutineScope {
            candidates.map { peer ->
                async {
                    val proxyUrl = peer.localProxyUrl ?: return@async null
                    val ep = rpc.probeDirectEndpoint(proxyUrl, timeoutMs = 4_500L)
                    if (ep != null) peer to ep else null
                }
            }.mapNotNull { it.await() }
        }
        if (probed.isEmpty()) return
        if (!manualPairingMode || _state.value.hasEnteredWorkspace || _state.value.connectionStatus != ConnectionStatus.NEEDS_AUTH) {
            return
        }
        val pairedHostIds = loadPairedHosts().map { it.hubId }.toSet()
        val activeHostId = previousWorkspaceSnapshot?.hub?.id ?: loadActiveHostId()
        val dedupedByHubId = linkedMapOf<String, Pair<MobileTsnetPeer, dev.lework.transport.DiscoveredEndpoint>>()
        for (entry in probed) {
            val key = entry.second.discover.hub.id.ifBlank { entry.second.baseUrl }
            val existing = dedupedByHubId[key]
            val betterPriority = existing == null ||
                (!existing.second.discover.tailscaleSameUser && entry.second.discover.tailscaleSameUser) ||
                (!existing.second.discover.supportsTailscaleHandshake && entry.second.discover.supportsTailscaleHandshake)
            if (betterPriority) {
                dedupedByHubId[key] = entry
            }
        }
        val uniqueHubs = dedupedByHubId.values.map { (peer, ep) ->
            buildDiscoveredTsnetHub(peer, ep, pairedHostIds, activeHostId)
        }
        if (uniqueHubs.isNotEmpty() && manualPairingMode && !_state.value.hasEnteredWorkspace) {
            _state.update { s ->
                if (s.discoveredTsnetHubs.isEmpty() && s.connectionStatus == ConnectionStatus.NEEDS_AUTH) {
                    s.copy(discoveredTsnetHubs = uniqueHubs)
                } else {
                    s
                }
            }
        }
    }

    fun cancelPairAnotherHost() {
        val snap = previousWorkspaceSnapshot ?: return
        logRuntimeEvent("HOST", "cancelPairAnotherHost restoring hub=${snap.hub?.id ?: "none"}")
        manualPairingMode = false
        pairingInFlight = false
        pairingSessionEpoch++
        previousWorkspaceSnapshot = null
        sshPairingJob?.cancel()
        sshPairingJob = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        saveActiveHostId(snap.activeHostId)
        if (!snap.savedAccessToken.isNullOrBlank()) {
            saveAuthSession(snap.savedAccessToken, snap.savedUserName)
        }
        snap.lastGoodBaseUrl?.takeIf { it.isNotBlank() }?.let { saveLastGoodHubUrl(it) }
        _state.update {
            it.copy(
                hasEnteredWorkspace = true,
                canReturnToWorkspace = false,
                returnWorkspaceHostName = null,
                clipboardPairingPreview = null,
                connectionStatus = snap.connectionStatus,
                discoveredBaseUrl = snap.discoveredBaseUrl,
                discoveredWsUrl = snap.discoveredWsUrl,
                oauthEnabled = snap.oauthEnabled,
                oauthProvider = snap.oauthProvider,
                oauthDisplayName = snap.oauthDisplayName,
                oauthChallenge = null,
                oauthStarting = false,
                oauthLoginHosts = emptyList(),
                hub = snap.hub,
                authUserName = snap.savedUserName ?: it.authUserName,
                activeHostId = loadActiveHostId(),
                pairedHosts = loadPairedHosts(),
                authStatusText = snap.authStatusText,
                connectionError = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                sshPairingInProgress = false,
                tsnetLoggingIn = false,
            )
        }
        if (snap.connectionStatus != ConnectionStatus.CONNECTED) {
            verifyAndResumeForegroundSession(fromNetworkHandoff = true)
        }
    }

    fun renamePairedHost(hubId: String, newName: String) {
        val cleanId = hubId.trim()
        if (cleanId.isEmpty()) return
        val normalizedCustomName = newName.trim().take(64).ifEmpty { null }
        val existing = loadPairedHosts()
        val next = if (existing.any { it.hubId == cleanId }) {
            existing.map { host ->
                if (host.hubId == cleanId) host.copy(customName = normalizedCustomName) else host
            }
        } else {
            val current = _state.value
            val currentHub = current.hub?.takeIf { it.id == cleanId } ?: return
            val allowLoopback = isDesktopPlatform()
            val activeEndpoint = current.discoveredBaseUrl
                .let { normalizeHubBaseUrl(it) }
                .takeIf { it.isNotBlank() && (allowLoopback || !it.contains("127.0.0.1")) }
            val created = PairedHost(
                hubId = currentHub.id,
                name = currentHub.name,
                fingerprint = current.discoveredBaseUrl
                    .takeIf { it.isNotBlank() }
                    ?.let { HubTrust.observedFor(it) }
                    .orEmpty(),
                endpoints = listOfNotNull(activeEndpoint),
                userName = current.authUserName ?: loadSavedAuthUserName() ?: "Owner",
                lastConnectedAt = epochMillis(),
                customName = normalizedCustomName,
            )
            (listOf(created) + existing).take(12)
        }
        clearRemovedOAuthSessions(existing, next)
        savePairedHosts(next)
        val persistedHosts = loadPairedHosts()
        val updatedDisplayName = persistedHosts.firstOrNull { it.hubId == cleanId }?.displayName
        _state.update { s ->
            val updatedConnected = if (updatedDisplayName != null && cleanId in s.connectedHosts) {
                val entry = s.connectedHosts[cleanId]
                if (entry != null) {
                    s.connectedHosts + (cleanId to entry.copy(displayName = updatedDisplayName))
                } else {
                    s.connectedHosts
                }
            } else {
                s.connectedHosts
            }
            s.copy(
                pairedHosts = persistedHosts,
                connectedHosts = updatedConnected,
            )
        }
    }

    fun removePairedHost(hubId: String) {
        saveHostAccessToken(hubId, null)
        saveMobileOAuthSession(hubId, null)
        val next = loadPairedHosts().filterNot { it.hubId == hubId }
        savePairedHosts(next)
        HubTrust.replacePins(next.mapNotNull { it.fingerprint.takeIf { fp -> fp.length == 64 } }.toSet())
        val wasActive = _state.value.effectiveActiveHostId == hubId
        if (!wasActive) {
            hostPool.removeAndDisconnect(hubId, forgetAttention = true)
        } else {
            val removedTransport = rpc
            scope.launch { removedTransport.unregisterAttention() }
        }
        if (loadActiveHostId() == hubId) {
            saveActiveHostId(next.firstOrNull()?.hubId)
        }
        var pinnedPortalsChanged = false
        val cleanHubId = hubId.trim()
        _state.update { s ->
            pinnedPortalsChanged = false
            val nextConnected = if (wasActive) s.connectedHosts else s.connectedHosts - hubId
            val nextFilter = if (s.sidebarHostFilterId == hubId) null else s.sidebarHostFilterId
            val nextUsageByHost = if (wasActive) s.usageByHost else s.usageByHost - hubId
            val nextUsageScope = if (!wasActive && s.usageHostScopeId == hubId) null else s.usageHostScopeId
            val nextPinnedPortals = s.pinnedPortals.filterNot { it.hostId == cleanHubId }
            pinnedPortalsChanged = nextPinnedPortals.size != s.pinnedPortals.size
            val nextPluginPanel = if (pinnedPortalsChanged && (wasActive || s.effectiveActiveHostId == hubId)) {
                s.pluginPanel.copy(pinned = emptySet())
            } else {
                s.pluginPanel
            }
            val (projectedSummary, projectedQuota, projectedProxy) = if (nextUsageByHost != s.usageByHost) {
                projectTopLevelUsageForScope(
                    state = s.copy(connectedHosts = nextConnected),
                    usageByHost = nextUsageByHost,
                    usageHostScopeId = nextUsageScope,
                    selectedDays = s.usageSelectedDays,
                )
            } else {
                Triple(s.usageSummary, s.usageQuota, s.proxyUsage)
            }
            s.copy(
                pairedHosts = next,
                activeHostId = loadActiveHostId(),
                connectedHosts = nextConnected,
                pinnedPortals = nextPinnedPortals,
                pluginPanel = nextPluginPanel,
                serviceFeedback = s.serviceFeedback - hubId,
                hubUpdateStates = s.hubUpdateStates - hubId,
                sidebarHostFilterId = nextFilter,
                usageByHost = nextUsageByHost,
                usageHostScopeId = nextUsageScope,
                usageSummary = projectedSummary,
                usageQuota = projectedQuota,
                proxyUsage = projectedProxy,
            )
        }
        if (pinnedPortalsChanged) {
            persistCurrentPrefs()
        }
    }

    fun connectManualEndpoint(rawHostOrUrl: String, rawToken: String) {
        manualPairingMode = false
        val candidatePair = when {
            rawHostOrUrl.trim().startsWith("lework://", ignoreCase = true) ||
                rawHostOrUrl.trim().startsWith("{") -> rawHostOrUrl.trim()
            rawToken.trim().startsWith("lework://", ignoreCase = true) ||
                rawToken.trim().startsWith("{") -> rawToken.trim()
            else -> null
        }
        if (candidatePair != null) {
            redeemPairingInput(candidatePair)
            return
        }
        val trimmedHost = rawHostOrUrl.trim().trimEnd('/')
        val baseUrl = if (trimmedHost.isEmpty()) {
            _state.value.discoveredBaseUrl
        } else {
            normalizeHubBaseUrl(trimmedHost)
        }
        if (baseUrl.isNotBlank() && !baseUrl.contains("127.0.0.1")) {
            saveLastGoodHubUrl(baseUrl)
            saveRelayUrls((listOf(baseUrl) + loadSavedRelayUrls()).distinct().take(8))
        }
        val token = rawToken.trim()
        if (token.isNotEmpty()) {
            saveAuthSession(token, "Owner")
            if (baseUrl.isNotBlank()) {
                val wsUrl = hubWsUrlOf(baseUrl)
                _state.update {
                    it.copy(
                        discoveredBaseUrl = baseUrl,
                        discoveredWsUrl = wsUrl,
                        discoveredTsnetHubs = emptyList(),
                        connectingTsnetHubId = null,
                    )
                }
                discoverJob?.cancel()
                oauthPollJob?.cancel()
                discoverJob = scope.launch {
                    connectWithToken(wsUrl, token)
                }
                return
            }
        } else if (baseUrl.isNotBlank()) {
            val wsUrl = hubWsUrlOf(baseUrl)
            _state.update {
                it.copy(
                    discoveredBaseUrl = baseUrl,
                    discoveredWsUrl = wsUrl,
                    discoveredTsnetHubs = emptyList(),
                    connectingTsnetHubId = null,
                )
            }
        }
        bootstrapOrConnect()
    }

    /** Reuse a live socket and replay missed events. Transient failures stay in the workspace. */
    fun verifyAndResumeForegroundSession(fromNetworkHandoff: Boolean = false) {
        if (manualPairingMode || !_state.value.hasEnteredWorkspace) return
        if (resumeJob?.isActive == true) {
            logRuntimeEvent("RESUME", "skip duplicate verifyAndResumeForegroundSession (already active)")
            return
        }
        logRuntimeEvent(
            "RESUME",
            "start fromNetworkHandoff=$fromNetworkHandoff status=${_state.value.connectionStatus} base=${redactUrlForLog(_state.value.discoveredBaseUrl)}",
        )
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            val preferredId = _state.value.effectiveActiveHostId ?: loadActiveHostId()
            val cachedToken = preferredId?.let { loadHostAccessToken(it) } ?: loadSavedAccessToken()
            if (cachedToken.isNullOrBlank()) {
                logRuntimeEvent("RESUME", "no cached token -> NEEDS_AUTH")
                _state.update {
                    it.copy(
                        hasEnteredWorkspace = false,
                        authUserName = null,
                        connectionStatus = ConnectionStatus.NEEDS_AUTH,
                    )
                }
                startOAuthLoginFlow()
                return@launch
            }

            // If we were riding on embedded tsnet (`127.0.0.1:<ephemeralPort>`) and a network handoff just fired
            // (e.g., arriving home onto Wi-Fi), check whether a direct LAN endpoint is now reachable
            // so we can upgrade to direct LAN speed seamlessly.
            // Never misclassify Desktop Local Direct (`127.0.0.1:64450`) or local SSH tunnels as tsnet!
            val currentBase = _state.value.discoveredBaseUrl
            val normalizedCurrentBase = normalizeHubBaseUrl(currentBase)
            val isKnownTsnetProxy = _state.value.tsnetStatus.peers.any { peer ->
                val proxy = peer.localProxyUrl?.let { normalizeHubBaseUrl(it) }.orEmpty()
                proxy.isNotEmpty() && proxy == normalizedCurrentBase
            }
            val isEmbeddedTsnetProxy =
                normalizedCurrentBase.startsWith("https://127.0.0.1:") &&
                    normalizedCurrentBase != "https://127.0.0.1:64450" &&
                    (!isDesktopPlatform() || isKnownTsnetProxy)
            var lanEndpoint: DiscoveredEndpoint? = null
            if (fromNetworkHandoff && isEmbeddedTsnetProxy && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                val lanCandidates = candidateHubHttpUrls().filterNot {
                    it.startsWith("https://127.0.0.1:") || it.startsWith("https://10.0.2.2:") || it.startsWith("https://100.")
                }
                if (lanCandidates.isNotEmpty()) {
                    val lanHit = rpc.discoverIntranetHub(
                        candidates = lanCandidates,
                        waitWindowMs = 800L,
                        preferredHubId = preferredId,
                    )
                    if (lanHit != null && (preferredId == null || lanHit.discover.hub.id == preferredId)) {
                        logRuntimeEvent("RESUME", "upgrading embedded tsnet proxy to LAN ${redactUrlForLog(lanHit.baseUrl)}")
                        lanEndpoint = lanHit
                    }
                }
            }

            // Fast-path: if WebSocket remained alive across a brief lock or same-interface refresh, verify & catch up in place
            if (lanEndpoint == null && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                val fastProbeTimeoutMs = when {
                    fromNetworkHandoff -> 1_200L
                    isDesktopPlatform() -> 3_500L
                    else -> MOBILE_RESUME_PROBE_MS
                }
                try {
                    // A local probe timeout must fall through to rediscovery. Cancellation
                    // by logout or a host switch must still stop this job completely.
                    val liveSessions = withTimeoutOrNull(fastProbeTimeoutMs) { rpc.listSessions() }
                        ?: error("Hub probe timed out after ${fastProbeTimeoutMs}ms")
                    currentCoroutineContext().ensureActive()
                    consecutiveReconnectFailures = 0
                    logRuntimeEvent("RESUME", "fast-path ok sessions=${liveSessions.size}")
                    var unreadChanged = false
                    val nowMs = epochMillis()
                    _state.update { s ->
                        val activeId = s.effectiveActiveHostId
                        val (nextUnread, changed) = reconcileSessionListUnread(
                            state = s,
                            hostId = activeId,
                            previousSessions = s.sessions,
                            incomingSessions = liveSessions,
                            nowMs = nowMs,
                        )
                        if (changed) unreadChanged = true
                        val nextConnected = activeId?.let { id ->
                            s.connectedHosts[id]?.let { entry ->
                                s.connectedHosts + (
                                    id to entry.copy(
                                        sessions = liveSessions,
                                        phase = HostConnectionPhase.CONNECTED,
                                        lastActivityAtMs = nowMs,
                                    )
                                )
                            }
                        } ?: s.connectedHosts
                        s.copy(
                            sessions = liveSessions,
                            connectedHosts = nextConnected,
                            unreadSessionKeys = nextUnread,
                            drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
                            connectionError = null,
                        )
                    }
                    if (unreadChanged) {
                        persistCurrentPrefs()
                    }
                    val activeId = _state.value.activeSessionId
                    if (activeId != null) {
                        runCatching { subscribeAndCatchUp(activeId) }
                    }
                    return@launch
                } catch (e: RpcCallException) {
                    currentCoroutineContext().ensureActive()
                    logRuntimeEvent("RESUME", "fast-path rpc error code=${e.code} msg=${e.message}")
                    if (e.code == ErrorCode.UNAUTHORIZED) {
                        saveAuthSession(null, null)
                        _state.update {
                            it.copy(
                                hasEnteredWorkspace = false,
                                authUserName = null,
                                connectionStatus = ConnectionStatus.NEEDS_AUTH,
                            )
                        }
                        startOAuthLoginFlow()
                        return@launch
                    }
                    // Other RPC / zombie-socket failure falls through to full discovery & reconnect
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                    logRuntimeEvent("RESUME", "fast-path channel cancelled; full reconnect")
                } catch (t: Throwable) {
                    logRuntimeEvent("RESUME", "fast-path failed err=${t::class.simpleName}:${t.message}; full reconnect")
                    // Dead socket after network handoff or sleep — fall through to reconnect
                }
            }

            currentCoroutineContext().ensureActive()
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    connectionError = null,
                )
            }
            runCatching { rpc.disconnect() }
            currentCoroutineContext().ensureActive()
            val found = lanEndpoint ?: run {
                startBonjourDiscovery()
                val tsnetActive = isMobileTsnetAvailable() && loadSavedTsnetEnabled()
                val feederJob = launchTsnetDiscoveryFeeder()
                try {
                    rpc.discoverIntranetHub(
                        candidates = (candidateHubHttpUrls() + currentBase).filter { it.isNotBlank() }.distinct(),
                        dynamicCandidates = observeBonjourHubUrls(),
                        waitWindowMs = if (tsnetActive) 12_000L else 6_000L,
                        preferredHubId = preferredId,
                    )?.takeIf { preferredId == null || it.discover.hub.id == preferredId }
                } finally {
                    feederJob?.cancel()
                }
            }
            currentCoroutineContext().ensureActive()
            if (found == null) {
                logRuntimeEvent("RESUME", "discover returned null failures=${consecutiveReconnectFailures + 1}")
                if (fromNetworkHandoff || _state.value.hasEnteredWorkspace) {
                    // Transient signal drop, Wi-Fi wake delay, or brief Hub daemon restart:
                    // keep `hasEnteredWorkspace = true` with RECONNECTING status so `reconnectRetryJob`
                    // (every 3.5s) and NetworkCallback / Bonjour recover automatically without bouncing to login!
                    consecutiveReconnectFailures++
                    // Mobile has its own reconnect indicator. A dropped socket alone says
                    // nothing about whether the remote turn stopped or a prompt needs resending.
                    val shouldSurfaceBanner =
                        isDesktopPlatform() && activeUserSendOrRetryDepth == 0 &&
                            _state.value.hasEnteredWorkspace &&
                            (consecutiveReconnectFailures >= 2 || _state.value.turnRecoveryBanner != null)
                    _state.update { s ->
                        val nextBanner = if (shouldSurfaceBanner) {
                            buildTurnRecoveryBanner(
                                previous = s.turnRecoveryBanner,
                                sessionId = s.activeSessionId,
                                rawMessage = "无法连接到主机服务（已连续重连失败 $consecutiveReconnectFailures 次）",
                                nowMs = epochMillis(),
                                forceNetworkError = true,
                                canResumePreviousTurn = s.activeSessionId != null ||
                                    !s.turnRecoveryBanner?.failedPromptText.isNullOrBlank(),
                            )
                        } else {
                            s.turnRecoveryBanner
                        }
                        s.copy(
                            connectionStatus = ConnectionStatus.RECONNECTING,
                            connectionError = if (fromNetworkHandoff) null else "正在重连主机，恢复网络或服务后将自动同步…",
                            turnRecoveryBanner = nextBanner,
                        )
                    }
                } else {
                    _state.update {
                        it.copy(
                            hasEnteredWorkspace = false,
                            connectionStatus = ConnectionStatus.ERROR,
                            connectionError = "暂未连上主机，请确认网络正常且目标主机上的 Lework Hub 正在运行，然后重试",
                        )
                    }
                }
                return@launch
            }

            _state.update {
                it.copy(
                    discoveredBaseUrl = found.baseUrl,
                    discoveredWsUrl = found.wsUrl,
                    oauthEnabled = found.discover.oauthEnabled,
                    oauthProvider = found.discover.oauthProvider,
                    oauthDisplayName = found.discover.oauthDisplayName,
                    hub = found.discover.hub,
                )
            }

            val allowSilentRenew = canSilentTailscaleRenew(found.discover.hub.id, found.discover)
            val resumeToken = loadHostAccessToken(found.discover.hub.id) ?: cachedToken
            val ok = connectWithToken(
                wsUrl = found.wsUrl,
                token = resumeToken,
                isForegroundResume = true,
                expectedHubId = found.discover.hub.id,
                deferAuthTransitionOnUnauthorized = allowSilentRenew,
            )
            if (!ok && allowSilentRenew) {
                val expectedPinnedFp = if (found.discover.isTailscaleAllowlisted) {
                    pinnedFingerprintForHub(found.discover.hub.id)
                } else {
                    null
                }
                logRuntimeEvent(
                    "RESUME",
                    "trying Tailscale ${if (found.discover.tailscaleSameUser) "same-user" else "allowlisted-pinned"} fallback handshake",
                )
                val hs = runCatching {
                    rpc.authenticateViaTailscale(found.baseUrl, platformName())
                }.getOrNull()
                currentCoroutineContext().ensureActive()
                if (hs != null && matchesPinnedRenewal(hs, found.discover.hub.id, expectedPinnedFp)) {
                    val userName = hs.user?.name ?: found.discover.tailscaleUser ?: "Owner"
                    saveAuthSession(hs.accessToken, userName)
                    saveHostAccessToken(hs.hub.id, hs.accessToken)
                    upsertPairedHost(hs.hub, hs.fingerprint, hs.endpoints, userName)
                    connectWithToken(
                        wsUrl = found.wsUrl,
                        token = hs.accessToken,
                        isForegroundResume = true,
                        expectedHubId = hs.hub.id,
                        expectedFingerprint = expectedPinnedFp ?: hs.fingerprint,
                    )
                } else if (_state.value.connectionStatus != ConnectionStatus.NEEDS_AUTH &&
                    (loadHostAccessToken(found.discover.hub.id) ?: loadSavedAccessToken()).isNullOrBlank()
                ) {
                    logRuntimeEvent("RESUME", "Tailscale fallback handshake failed with no token -> NEEDS_AUTH")
                    _state.update {
                        it.copy(
                            hasEnteredWorkspace = false,
                            authUserName = null,
                            connectionStatus = ConnectionStatus.NEEDS_AUTH,
                        )
                    }
                    if (found.discover.oauthEnabled) {
                        startOAuthLoginFlow(found.baseUrl, found.wsUrl)
                    }
                }
            }
        }
        resumeJob = attempt
        attempt.start()
    }

    fun startOAuthLoginFlow(
        baseUrl: String = _state.value.discoveredBaseUrl,
        wsUrl: String = _state.value.discoveredWsUrl,
        autoRefreshAttempt: Int = 0,
        openOnReady: Boolean = false,
    ) {
        if (baseUrl.isEmpty()) {
            logRuntimeEvent("AUTH", "startOAuthLoginFlow baseUrl empty -> bootstrapOrConnect")
            bootstrapOrConnect()
            return
        }
        logRuntimeEvent(
            "AUTH",
            "startOAuthLoginFlow base=${redactUrlForLog(baseUrl)} attempt=$autoRefreshAttempt",
        )
        oauthPollJob?.cancel()
        val label = _state.value.oauthDisplayName ?: "SSO"
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.NEEDS_AUTH,
                connectionError = null,
                oauthStarting = true,
                oauthChallenge = null,
                authStatusText = "正在获取 $label 授权码…",
            )
        }
        oauthPollJob = scope.launch {
            try {
                val challenge = rpc.startOAuthDeviceFlow(baseUrl)
                currentCoroutineContext().ensureActive()
                _state.update {
                    it.copy(
                        oauthStarting = false,
                        oauthChallenge = challenge,
                        authStatusText = "在 $label 中确认后将自动进入工作台",
                    )
                }
                if (openOnReady && observeAppForeground().value) launchOAuthApp()
                while (isActive) {
                    delay(2_000L)
                    val poll = runCatching { rpc.pollOAuthDeviceFlow(baseUrl, challenge.sid) }.getOrNull()
                        ?: continue
                    currentCoroutineContext().ensureActive()
                    when (poll.status) {
                        "ok" -> {
                            val token = poll.accessToken ?: continue
                            val userName = poll.user?.name ?: "Owner"
                            logRuntimeEvent("AUTH", "oauth poll ok user=$userName")
                            saveAuthSession(token, userName)
                            _state.update {
                                it.copy(
                                    authUserName = userName,
                                    oauthChallenge = null,
                                    authStatusText = "已验证，正在进入工作台…",
                                )
                            }
                            connectWithToken(wsUrl, token)
                            break
                        }
                        "forbidden" -> {
                            logRuntimeEvent("AUTH", "oauth poll forbidden")
                            _state.update {
                                it.copy(
                                    oauthChallenge = null,
                                    authStatusText = "当前账号 (${poll.name ?: ""}) 无权访问此主机",
                                )
                            }
                            break
                        }
                        "expired" -> {
                            logRuntimeEvent("AUTH", "oauth poll expired attempt=$autoRefreshAttempt")
                            if (autoRefreshAttempt >= MAX_CONSECUTIVE_OAUTH_EXPIRED_RESTARTS) {
                                _state.update {
                                    it.copy(
                                        oauthChallenge = null,
                                        authStatusText = "授权码多次过期，请重新登录",
                                    )
                                }
                            } else {
                                delay(OAUTH_EXPIRED_RETRY_DELAY_MS)
                                startOAuthLoginFlow(baseUrl, wsUrl, autoRefreshAttempt + 1)
                            }
                            break
                        }
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                _state.update {
                    it.copy(oauthStarting = false, oauthChallenge = null, authStatusText = "$label 授权超时，请重试")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                logRuntimeEvent("AUTH", "startOAuthLoginFlow failed err=${t::class.simpleName}:${t.message}")
                _state.update {
                    it.copy(oauthStarting = false, oauthChallenge = null, authStatusText = "暂时无法获取 $label 授权码，请重试")
                }
            }
        }
    }

    fun launchOAuthApp() {
        val state = _state.value
        val challenge = state.oauthChallenge
        if (challenge == null) {
            if (state.oauthEnabled && !state.oauthStarting && state.connectionStatus == ConnectionStatus.NEEDS_AUTH &&
                state.discoveredBaseUrl.isNotBlank()
            ) {
                startOAuthLoginFlow(openOnReady = true)
            }
            return
        }
        val target = challenge.appLaunchUrl.ifBlank { challenge.verifyUrl }
        logRuntimeEvent("AUTH", "launchOAuthApp target=${redactUrlForLog(target)}")
        if (isTrustedOAuthUrl(target, _state.value.oauthProvider)) openExternalUrl(target)
    }

    fun openOAuthBrowserFallback() {
        val challenge = _state.value.oauthChallenge ?: return
        logRuntimeEvent("AUTH", "openOAuthBrowserFallback target=${redactUrlForLog(challenge.verifyUrl)}")
        if (isTrustedOAuthUrl(challenge.verifyUrl, _state.value.oauthProvider)) openExternalUrl(challenge.verifyUrl)
    }

    fun logout() {
        logRuntimeEvent("AUTH", "logout invoked")
        manualPairingMode = false
        previousWorkspaceSnapshot = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        tsnetPollJob?.cancel()
        resumeJob?.cancel()
        backgroundMultiHostJob?.cancel()
        drawerContentSearchJob?.cancel()
        globalSearchJob?.cancel()
        drawerContentSearchEnabled = false
        warmSubscribedSessionIds.clear()
        switchSubscriptionTo(null)
        clearAllTranscriptCaches()
        sessionNavHistory.clear()
        sessionNavIndex = -1
        consecutiveReconnectFailures = 0
        saveAuthSession(null, null)
        _state.update {
            it.withoutPluginState().copy(
                hasEnteredWorkspace = false,
                canReturnToWorkspace = false,
                returnWorkspaceHostName = null,
                clipboardPairingPreview = null,
                authUserName = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                connectionStatus = ConnectionStatus.NEEDS_AUTH,
                connectionError = null,
                connectedHosts = emptyMap(),
                serviceFeedback = emptyMap(),
                hubUpdateStates = emptyMap(),
                sidebarHostFilterId = null,
                drawerSearchQuery = "",
                drawerContentSearchQuery = "",
                drawerContentSearchLoading = false,
                drawerContentSearchIndexing = false,
                drawerContentSearchError = null,
                drawerContentSearchHits = emptyList(),
                drawerContentSearchHitHostIds = emptyMap(),
                usageHostScopeId = null,
                usageByHost = emptyMap(),
                usageSummary = null,
                usageQuota = null,
                proxyUsage = null,
                activeSessionUsage = null,
                activeSessionHostId = null,
                topLevelWorkspaceHostId = null,
                workspaces = emptyList(),
                sessions = emptyList(),
                transcripts = emptyMap(),
                canNavigateSessionHistoryBack = false,
                canNavigateSessionHistoryForward = false,
                turnRecoveryBanner = null,
                retryingTurn = false,
                sessionDrafts = emptyMap(),
                sessionAttachedImages = emptyMap(),
                sessionAttachedFiles = emptyMap(),
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                filePreviewStack = emptyList(),
            )
        }
        clearInlineImageThumbnailCache()
        scope.launch {
            hostPool.disconnectAll()
            runCatching { primaryRpc.disconnect() }
            hostPool.registerExisting(
                hubId = PRIMARY_PLACEHOLDER_HUB_ID,
                transport = primaryRpc,
                isPrimaryInjected = true,
                nowMs = epochMillis(),
            )
            if (_state.value.oauthEnabled) {
                startOAuthLoginFlow()
            }
        }
    }

    fun resetCredentialsAndReconnect() {
        manualPairingMode = false
        previousWorkspaceSnapshot = null
        discoverJob?.cancel()
        oauthPollJob?.cancel()
        resumeJob?.cancel()
        backgroundMultiHostJob?.cancel()
        drawerContentSearchJob?.cancel()
        globalSearchJob?.cancel()
        drawerContentSearchEnabled = false
        clearAllTranscriptCaches()
        for (h in loadPairedHosts()) {
            saveHostAccessToken(h.hubId, null)
            saveMobileOAuthSession(h.hubId, null)
        }
        savePairedHosts(emptyList())
        saveActiveHostId(null)
        saveAuthSession(null, null)
        HubTrust.clearPins()
        trackedActiveSessionKeys.value = emptySet()
        manuallyCancelledSessionKeys.value = emptyMap()
        _state.update {
            it.withoutPluginState().copy(
                canReturnToWorkspace = false,
                returnWorkspaceHostName = null,
                clipboardPairingPreview = null,
                discoveredTsnetHubs = emptyList(),
                connectingTsnetHubId = null,
                pairedHosts = emptyList(),
                activeHostId = null,
                notificationCenter = it.notificationCenter.forHost(null, emptyList()),
                activeSessionHostId = null,
                pinnedPortals = emptyList(),
                topLevelWorkspaceHostId = null,
                workspaces = emptyList(),
                sessions = emptyList(),
                connectedHosts = emptyMap(),
                sidebarHostFilterId = null,
                transcripts = emptyMap(),
                unreadSessionKeys = emptySet(),
                drawerOnlyUnread = false,
            )
        }
        persistCurrentPrefs()
        scope.launch {
            hostPool.disconnectAll()
            hostPool.registerExisting(PRIMARY_PLACEHOLDER_HUB_ID, primaryRpc, true, epochMillis())
            bootstrapOrConnect()
        }
    }

    private suspend fun connectWithToken(
        wsUrl: String,
        token: String,
        isForegroundResume: Boolean = false,
        expectedHubId: String? = null,
        expectedFingerprint: String? = null,
        deferAuthTransitionOnUnauthorized: Boolean = false,
    ): Boolean {
        logRuntimeEvent(
            "CONNECT",
            "connectWithToken ws=${redactUrlForLog(wsUrl)} resume=$isForegroundResume expectedHubId=${expectedHubId ?: "any"}",
        )
        _state.update {
            it.copy(
                connectionStatus = if (isForegroundResume) ConnectionStatus.RECONNECTING else ConnectionStatus.CONNECTING,
                connectionError = null,
            )
        }
        val targetHubId = expectedHubId ?: _state.value.hub?.id ?: loadActiveHostId()
        val prevSnap = previousWorkspaceSnapshot
        if (canSpawnAdditionalTransports &&
            prevSnap?.hub != null &&
            targetHubId != null &&
            prevSnap.hub.id != targetHubId
        ) {
            // Pairing / connecting a second Hub while another Hub is already active:
            // preserve the previous host in the multi-host pool instead of disconnecting it!
            val baseUrl = hubBaseUrlOfWs(wsUrl)
            val ok = connectAdditionalHost(
                hubId = targetHubId,
                baseUrl = baseUrl,
                token = token,
                expectedFingerprint = expectedFingerprint,
                activateAfterConnect = true,
            )
            if (ok) {
                manualPairingMode = false
                previousWorkspaceSnapshot = null
                consecutiveReconnectFailures = 0
                connectAdditionalPairedHostsInBackground()
                return true
            }
        }
        val activeTransport = targetHubId?.let { hostPool.transportFor(it) } ?: primaryRpc
        return try {
            // Verify & pin the Hub certificate (bound to targetHubId when known) BEFORE the token leaves the device.
            val baseUrl = hubBaseUrlOfWs(wsUrl)
            val pinnedFp = expectedFingerprint?.takeIf { it.length == 64 }
                ?: targetHubId?.let { id ->
                    loadPairedHosts().firstOrNull { it.hubId == id }?.fingerprint?.takeIf { fp -> fp.length == 64 }
                }
            activeTransport.ensureHubTrusted(baseUrl, token, pinnedFp)
            currentCoroutineContext().ensureActive()
            if (previousWorkspaceSnapshot != null) {
                previousWorkspaceSnapshot = previousWorkspaceSnapshot?.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                )
            }
            // A stalled WebSocket upgrade otherwise holds resumeJob forever and blocks every retry tick.
            val hello = if (isForegroundResume) {
                withTimeoutOrNull(RESUME_HANDSHAKE_MS) {
                    activeTransport.connectAndHello(wsUrl, token, platformName())
                } ?: error("连接主机超时，正在重试")
            } else {
                activeTransport.connectAndHello(wsUrl, token, platformName())
            }
            currentCoroutineContext().ensureActive()
            // Authenticated: now it is safe to remember this address and the Hub's relays.
            if (!baseUrl.contains("127.0.0.1")) saveLastGoodHubUrl(baseUrl)
            val learned = (hello.relayUrls + if (baseUrl.contains("127.0.0.1")) emptyList() else listOf(baseUrl))
                .map { normalizeHubBaseUrl(it) }
            if (learned.isNotEmpty()) {
                saveRelayUrls((loadSavedRelayUrls().map { normalizeHubBaseUrl(it) } + learned).distinct().take(8))
            }
            suspend fun loadSnapshot() = coroutineScope {
                val status = async { activeTransport.fetchStatus() }
                val workspaces = async { activeTransport.listWorkspaces() }
                val sessions = activeTransport.listSessions()
                Triple(status.await(), workspaces.await(), sessions)
            }
            val (status, workspaces, sessions) = if (isForegroundResume) {
                withTimeoutOrNull(RESUME_SNAPSHOT_MS) { loadSnapshot() } ?: error("同步主机状态超时，正在重试")
            } else {
                loadSnapshot()
            }
            currentCoroutineContext().ensureActive()
            val connectedNow = epochMillis()
            hostPool.registerExisting(
                hubId = status.hub.id,
                transport = activeTransport,
                isPrimaryInjected = activeTransport === primaryRpc,
                nowMs = connectedNow,
            )
            hostPool.resetReconnectBackoff(status.hub.id)

            val current = _state.value
            val observedFp = HubTrust.observedFor(baseUrl)
            val resolvedUserName = current.authUserName ?: loadSavedAuthUserName() ?: "Owner"
            saveHostAccessToken(status.hub.id, token)
            upsertPairedHost(
                hub = status.hub,
                fingerprint = observedFp,
                endpoints = buildPersistedHostEndpoints(baseUrl, hello.endpoints, hello.relayUrls),
                userName = resolvedUserName,
            )
            val uiEngines = status.engines.filterNot { it.id == "mock" }
            val chosenEngine = uiEngines.draftEngine(current.selectedEngineId)
            val chosenEngineId = chosenEngine?.id.orEmpty()

            val validWs = workspaces.firstOrNull { it.path == current.selectedWorkspacePath }?.path
                ?: workspaces.firstOrNull()?.path.orEmpty()

            val switchedDifferentHost = previousWorkspaceSnapshot != null &&
                previousWorkspaceSnapshot?.hub?.id != status.hub.id
            if (switchedDifferentHost) {
                warmSubscribedSessionIds.clear()
                clearCatchUpTracking()
                sessionNavHistory.clear()
                sessionNavIndex = -1
            }
            val prevActiveId = if (switchedDifferentHost) null else current.activeSessionId
            val prevActiveMeta = prevActiveId?.let { id -> current.sessions.firstOrNull { it.id == id } }
            val resolvedActiveId = when {
                prevActiveId == null -> null
                sessions.any { it.id == prevActiveId } -> prevActiveId
                prevActiveId.startsWith("sess_") && prevActiveMeta != null -> {
                    // Hub restarted: remap `sess_*` strictly to its persisted `host:*` counterpart
                    // without ever hijacking an unrelated active session in the same repo cwd.
                    findRemappedHostSession(
                        prevMeta = prevActiveMeta,
                        fallbackEngineId = prevActiveMeta.engineId,
                        candidates = sessions,
                    )?.id
                }
                else -> prevActiveId
            }
            val resolvedActiveSession = resolvedActiveId?.let { id -> sessions.firstOrNull { it.id == id } }
            val preserveCurrentSelection =
                !switchedDifferentHost &&
                    (userManuallyPickedModel || isForegroundResume || current.hasEnteredWorkspace) &&
                    current.selectedEngineId == chosenEngineId

            val previousModel = chosenEngine?.models?.firstOrNull {
                current.hub?.id == status.hub.id && current.selectedEngineId == chosenEngine.id &&
                    it.id == current.selectedModelId && it.providerId == current.selectedProviderId
            }
            val draftModel = if (resolvedActiveId == null) current.modelForNewTask(chosenEngine) else null
            val chosenModel = if (preserveCurrentSelection) {
                previousModel ?: chosenEngine?.models?.firstOrNull { it.id == resolvedActiveSession?.model }
                    ?: draftModel ?: chosenEngine?.draftDefaultModel()
            } else {
                draftModel ?: chosenEngine?.models?.firstOrNull { it.id == chosenEngine.defaultModel } ?: previousModel
                    ?: chosenEngine?.draftDefaultModel()
            }
            val chosenEffort = if (userManuallyPickedEffort || preserveCurrentSelection) {
                val supported = chosenModel?.efforts.orEmpty()
                if (supported.isNotEmpty()) {
                    current.selectedEffort.takeIf { it in supported }
                        ?: resolvedActiveSession?.reasoningEffort?.takeIf { it in supported }
                        ?: chosenModel?.defaultEffort?.takeIf { it in supported }
                        ?: chosenEngine?.defaultEffort?.takeIf { it in supported }
                        ?: supported.first()
                } else {
                    current.selectedEffort
                }
            } else {
                chosenModel.compatibleEffort(chosenEngine?.defaultEffort ?: chosenModel?.defaultEffort ?: current.selectedEffort)
            }
            val chosenMode = if (current.selectedMode.codexOnly && switchedDifferentHost) {
                chosenEngine?.defaultMode ?: SessionMode.DEFAULT
            } else if (userManuallyPickedMode || preserveCurrentSelection) {
                current.selectedMode.forEngine(chosenEngine)
            } else {
                chosenEngine?.defaultMode ?: SessionMode.AUTO
            }

            manualPairingMode = false
            previousWorkspaceSnapshot = null
            consecutiveReconnectFailures = 0
            consecutiveBonjourAutoRetries = 0
            lastBonjourAutoRetryMs = 0L
            lastActiveTurnActivityMs = connectedNow
            val shortFp = observedFp?.let { HubAttestation.shortFingerprint(it) }
                ?: pinnedFp?.let { HubAttestation.shortFingerprint(it) }
            val resolvedBrand = status.brand ?: hello.brand
            val resolvedViewerRole = status.viewerRole ?: hello.viewerRole ?: ViewerRole.OWNER
            val fetchedTopics = if (supportsTopicsForHost(resolvedViewerRole, hello.capabilities)) {
                try {
                    activeTransport.listTopics(includeArchived = true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    _state.value.connectedHosts[status.hub.id]?.topics.orEmpty()
                }
            } else {
                emptyList()
            }
            val latestPaired = loadPairedHosts().firstOrNull { it.hubId == status.hub.id }
            val hostDisplayName = latestPaired?.customName?.trim()?.takeIf { it.isNotEmpty() }
                ?: resolvedBrand?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: latestPaired?.displayName
                ?: status.hub.name
            val existingHostSnapshot = _state.value.connectedHosts[status.hub.id]
            val hostEntry = HostConnectionState(
                hubId = status.hub.id,
                hub = status.hub,
                displayName = hostDisplayName,
                baseUrl = baseUrl,
                wsUrl = wsUrl,
                fingerprint = shortFp,
                userName = resolvedUserName,
                phase = HostConnectionPhase.CONNECTED,
                lastError = null,
                slaves = status.slaves,
                engines = uiEngines,
                providers = status.providers,
                workspaces = workspaces,
                sessions = sessions,
                topics = fetchedTopics,
                automations = existingHostSnapshot?.automations.orEmpty(),
                automationRuns = existingHostSnapshot?.automationRuns.orEmpty(),
                automationInboxCount = existingHostSnapshot?.automationInboxCount ?: 0,
                automationRunningCount = existingHostSnapshot?.automationRunningCount ?: 0,
                automationHostTimezone = existingHostSnapshot?.automationHostTimezone ?: "UTC",
                automationSupported = supportsAutomationsForHost(
                    resolvedViewerRole,
                    workspaces,
                    hello.capabilities,
                ),
                protocolVersion = hello.protocolVersion,
                capabilities = hello.capabilities.toSet(),
                connectedClients = status.connectedClients,
                brand = resolvedBrand,
                viewerRole = resolvedViewerRole,
                portals = status.portals,
                quickActions = status.quickActions,
                browserState = status.browser,
                lastConnectedAtMs = connectedNow,
                lastActivityAtMs = connectedNow,
            )
            logRuntimeEvent(
                "CONNECT",
                "connected ok hubId=${status.hub.id} hubName=${status.hub.name} sessions=${sessions.size} engines=${status.engines.size} activeSid=${resolvedActiveId ?: "none"}",
            )
            _state.update {
                val resetPlugins = switchedDifferentHost || it.effectiveActiveHostId != status.hub.id ||
                    it.topLevelWorkspaceHostId != status.hub.id || it.viewerRole != resolvedViewerRole
                val restoredPinnedPortals = it.pinnedPortals.pinnedIdsFor(status.hub.id, resolvedViewerRole)
                val nextConnected = it.connectedHosts + (status.hub.id to hostEntry)
                val prevHostSessions = if (switchedDifferentHost) {
                    it.connectedHosts[status.hub.id]?.sessions.orEmpty()
                } else {
                    it.sessions
                }
                val (reconciledUnread, _) = reconcileSessionListUnread(
                    state = it.copy(
                        hasEnteredWorkspace = true,
                        hub = status.hub,
                        activeHostId = status.hub.id,
                        activeSessionHostId = status.hub.id,
                        activeSessionId = resolvedActiveId,
                        connectedHosts = nextConnected,
                    ),
                    hostId = status.hub.id,
                    previousSessions = prevHostSessions,
                    incomingSessions = sessions,
                    nowMs = connectedNow,
                )
                it.copy(
                    hasEnteredWorkspace = true,
                    canReturnToWorkspace = false,
                    returnWorkspaceHostName = null,
                    clipboardPairingPreview = null,
                    connectionStatus = ConnectionStatus.CONNECTED,
                    connectionError = null,
                    discoveredTsnetHubs = emptyList(),
                    connectingTsnetHubId = null,
                    hubFingerprint = shortFp,
                    hub = status.hub,
                    hubProtocolVersion = hello.protocolVersion,
                    hubCapabilities = hello.capabilities.toSet(),
                    connectedClients = status.connectedClients,
                    hubBrand = resolvedBrand,
                    viewerRole = resolvedViewerRole,
                    portals = status.portals,
                    portalsRefreshing = false,
                    quickActions = status.quickActions,
                    pluginPanel = if (resetPlugins) {
                        PluginPanel(pinned = restoredPinnedPortals)
                    } else {
                        it.pluginPanel.copy(pinned = restoredPinnedPortals)
                    },
                    enabledTurnGrantsByDraft = if (resetPlugins) emptyMap() else it.enabledTurnGrantsByDraft,
                    turnGrantSelectionsByDraft = if (resetPlugins) emptyMap() else it.turnGrantSelectionsByDraft,
                    activeQuickAction = if (resetPlugins) null else it.activeQuickAction,
                    quickActionBusy = !resetPlugins && it.quickActionBusy,
                    quickActionError = if (resetPlugins) null else it.quickActionError,
                    activeHostId = status.hub.id,
                    activeSessionHostId = status.hub.id,
                    topLevelWorkspaceHostId = status.hub.id,
                    connectedHosts = nextConnected,
                    unreadSessionKeys = reconciledUnread,
                    drawerOnlyUnread = it.drawerOnlyUnread && reconciledUnread.isNotEmpty(),
                    slaves = status.slaves,
                    engines = uiEngines,
                    providers = status.providers,
                    serviceFeedback = it.serviceFeedback - status.hub.id,
                    browserState = status.browser,
                    workspaces = workspaces,
                    selectedEngineId = chosenEngineId,
                    selectedProviderId = chosenModel?.providerId,
                    selectedModelId = chosenModel?.id,
                    selectedEffort = chosenEffort,
                    selectedMode = chosenMode,
                    selectedWorkspacePath = validWs,
                    currentBrowsePath = validWs,
                    sessions = sessions,
                    topics = fetchedTopics,
                    activeSessionId = resolvedActiveId,
                    canNavigateSessionHistoryBack = findNavigableSessionHistoryIndex(-1, nextConnected, status.hub.id, resolvedActiveId) != null,
                    canNavigateSessionHistoryForward = findNavigableSessionHistoryIndex(+1, nextConnected, status.hub.id, resolvedActiveId) != null,
                    transcripts = if (switchedDifferentHost) projectTranscriptsForHost(status.hub.id) else it.transcripts,
                    checkpoints = if (switchedDifferentHost) emptyList() else it.checkpoints,
                    activeSessionArtifacts = if (switchedDifferentHost) emptyList() else it.activeSessionArtifacts,
                    openedArtifact = if (switchedDifferentHost) null else it.openedArtifact,
                    sessionDrafts = if (switchedDifferentHost) emptyMap() else it.sessionDrafts,
                    sessionAttachedImages = if (switchedDifferentHost) emptyMap() else it.sessionAttachedImages,
                    sessionAttachedFiles = if (switchedDifferentHost) emptyMap() else it.sessionAttachedFiles,
                    filePreviewStack = if (switchedDifferentHost) emptyList() else it.filePreviewStack,
                    promptNoticeText = if (switchedDifferentHost) null else it.promptNoticeText,
                    promptNoticeActionLabel = if (switchedDifferentHost) null else it.promptNoticeActionLabel,
                    promptNoticeUndoArchiveSessionId = if (switchedDifferentHost) null else it.promptNoticeUndoArchiveSessionId,
                    promptNoticeRestoreDraftText = if (switchedDifferentHost) null else it.promptNoticeRestoreDraftText,
                    promptNoticeRestoreDraftSessionId = if (switchedDifferentHost) null else it.promptNoticeRestoreDraftSessionId,
                    automations = if (switchedDifferentHost) existingHostSnapshot?.automations.orEmpty() else it.automations,
                    automationRuns = if (switchedDifferentHost) existingHostSnapshot?.automationRuns.orEmpty() else it.automationRuns,
                    automationInboxCount = if (switchedDifferentHost) existingHostSnapshot?.automationInboxCount ?: 0 else it.automationInboxCount,
                    automationRunningCount = if (switchedDifferentHost) existingHostSnapshot?.automationRunningCount ?: 0 else it.automationRunningCount,
                    automationHostTimezone = if (switchedDifferentHost) existingHostSnapshot?.automationHostTimezone ?: "UTC" else it.automationHostTimezone,
                    automationError = null,
                    automationSupported = supportsAutomationsForHost(
                        resolvedViewerRole,
                        workspaces,
                        hello.capabilities,
                    ),
                    hostDirBrowserOpen = if (switchedDifferentHost) false else it.hostDirBrowserOpen,
                    hostDirBrowserLoading = if (switchedDifferentHost) false else it.hostDirBrowserLoading,
                    hostDirBrowserPath = if (switchedDifferentHost) "" else it.hostDirBrowserPath,
                    hostDirBrowserWritableHostId = if (switchedDifferentHost) null else it.hostDirBrowserWritableHostId,
                    hostDirBrowserParentPath = if (switchedDifferentHost) null else it.hostDirBrowserParentPath,
                    hostDirBrowserHomePath = if (switchedDifferentHost) "" else it.hostDirBrowserHomePath,
                    hostDirBrowserIsGitRepo = if (switchedDifferentHost) false else it.hostDirBrowserIsGitRepo,
                    hostDirBrowserQuickPaths = if (switchedDifferentHost) emptyList() else it.hostDirBrowserQuickPaths,
                    hostDirBrowserEntries = if (switchedDifferentHost) emptyList() else it.hostDirBrowserEntries,
                    hostDirBrowserError = if (switchedDifferentHost) null else it.hostDirBrowserError,
                    workspaceActionBusy = if (switchedDifferentHost) false else it.workspaceActionBusy,
                    workspaceActionError = if (switchedDifferentHost) null else it.workspaceActionError,
                    workspaceActionNotice = if (switchedDifferentHost) null else it.workspaceActionNotice,
                    notificationCenter = it.notificationCenter.forHost(resolvedViewerRole, hello.capabilities),
                )
            }
            persistCurrentPrefs()
            warmSubscribedSessionIds.clear()
            clearCatchUpTracking()
            subscribedSessionId = resolvedActiveId
            subscribedHostId = status.hub.id
            reconcileDesktopRunningWarmSubscriptions(sessions)
            checkForAppUpdates(manual = false)
            if (resolvedViewerRole == ViewerRole.OWNER && HUB_SELF_UPDATE_CAPABILITY in hello.capabilities) {
                reconcilePostUpgradeReconnect(status.hub.id, status.hub.version)
                refreshHubUpdateStatus(hubId = status.hub.id, silent = true)
            }
            if (supportsAutomationsForHost(resolvedViewerRole, workspaces, hello.capabilities)) {
                refreshAutomations(silent = true, hostId = status.hub.id)
            }

            if (resolvedActiveId != null) {
                runCatching { subscribeAndCatchUp(resolvedActiveId) }
            }
            val deepLinkSid = pendingDeepLinkSessionId
            if (!deepLinkSid.isNullOrBlank()) {
                pendingDeepLinkSessionId = null
                selectSession(deepLinkSid)
            }
            if (!isForegroundResume) connectAdditionalPairedHostsInBackground()
            true
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: RpcCallException) {
            currentCoroutineContext().ensureActive()
            logRuntimeEvent(
                "CONNECT",
                "connectWithToken failed ws=${redactUrlForLog(wsUrl)} resume=$isForegroundResume err=${e::class.simpleName}:${e.message}",
            )
            if (e.code == ErrorCode.UNAUTHORIZED) {
                targetHubId?.let { saveHostAccessToken(it, null) }
                if (targetHubId == null || targetHubId == loadActiveHostId()) {
                    saveAuthSession(null, null)
                }
                if (deferAuthTransitionOnUnauthorized) {
                    logRuntimeEvent("AUTH", "token unauthorized; deferring NEEDS_AUTH for Tailscale same-user fallback")
                } else {
                    _state.update {
                        it.copy(
                            hasEnteredWorkspace = false,
                            authUserName = null,
                            connectionStatus = ConnectionStatus.NEEDS_AUTH,
                            connectionError = null,
                        )
                    }
                    if (isForegroundResume && _state.value.oauthEnabled) {
                        startOAuthLoginFlow(_state.value.discoveredBaseUrl, wsUrl)
                    }
                }
            } else {
                handleConnectFailure(isForegroundResume = isForegroundResume, err = e, allowTransientReconnect = true)
            }
            false
        } catch (e: HubTrustException) {
            currentCoroutineContext().ensureActive()
            logRuntimeEvent(
                "CONNECT",
                "connectWithToken failed ws=${redactUrlForLog(wsUrl)} resume=$isForegroundResume err=${e::class.simpleName}:${e.message}",
            )
            handleConnectFailure(isForegroundResume = isForegroundResume, err = e, allowTransientReconnect = false)
            false
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            logRuntimeEvent(
                "CONNECT",
                "connectWithToken failed ws=${redactUrlForLog(wsUrl)} resume=$isForegroundResume err=${t::class.simpleName}:${t.message}",
            )
            handleConnectFailure(isForegroundResume = isForegroundResume, err = t, allowTransientReconnect = true)
            false
        }
    }

    private fun handleConnectFailure(
        isForegroundResume: Boolean,
        err: Throwable,
        allowTransientReconnect: Boolean,
    ) {
        if (allowTransientReconnect && isForegroundResume && _state.value.hasEnteredWorkspace) {
            // Transient socket / Hub-restart failure while already authenticated in workspace:
            // keep `hasEnteredWorkspace = true` + `RECONNECTING` so `reconnectRetryJob` auto-recovers!
            consecutiveReconnectFailures++
            val shouldSurfaceBanner =
                isDesktopPlatform() && activeUserSendOrRetryDepth == 0 &&
                    (consecutiveReconnectFailures >= 2 || _state.value.turnRecoveryBanner != null)
            val rawErr = err.message?.takeIf { it.isNotBlank() } ?: "网络连接中断，重连主机未成功"
            _state.update { s ->
                val nextBanner = if (shouldSurfaceBanner) {
                    buildTurnRecoveryBanner(
                        previous = s.turnRecoveryBanner,
                        sessionId = s.activeSessionId,
                        rawMessage = rawErr,
                        nowMs = epochMillis(),
                        forceNetworkError = true,
                        canResumePreviousTurn = s.activeSessionId != null ||
                            !s.turnRecoveryBanner?.failedPromptText.isNullOrBlank(),
                    )
                } else {
                    s.turnRecoveryBanner
                }
                s.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    connectionError = "连接中断，正在自动重连…",
                    turnRecoveryBanner = nextBanner,
                )
            }
        } else {
            _state.update {
                it.copy(
                    hasEnteredWorkspace = false,
                    connectionStatus = ConnectionStatus.ERROR,
                    connectionError = if (isForegroundResume) {
                        "暂未连上主机：${err.message ?: "请检查网络后重试"}"
                    } else {
                        err.message ?: "连接失败"
                    },
                )
            }
        }
    }

    fun refreshHostSessions() {
        if (_state.value.sessionsRefreshing) return
        _state.update { it.copy(sessionsRefreshing = true) }
        scope.launch {
            try {
                val cur = _state.value
                val activeHubId = cur.effectiveActiveHostId
                val onlineHostIds = cur.connectedHosts.values
                    .filter { it.phase == HostConnectionPhase.CONNECTED && hostPool.transportFor(it.hubId) != null }
                    .map { it.hubId }
                if (onlineHostIds.size > 1) {
                    val fetchedByHost = coroutineScope {
                        onlineHostIds.map { hid ->
                            async {
                                val t = hostPool.transportFor(hid)
                                val list = if (t != null) {
                                    runCatching { t.listSessions() }.getOrNull()
                                } else {
                                    null
                                }
                                hid to list
                            }
                        }.awaitAll()
                    }
                    val nowMs = epochMillis()
                    var unreadChanged = false
                    _state.update { s ->
                        var nextConnected = s.connectedHosts
                        var nextActiveSessions = s.sessions
                        var nextUnread = s.unreadSessionKeys
                        for ((hid, fetched) in fetchedByHost) {
                            if (fetched == null) continue
                            val prevList = if (hid == s.effectiveActiveHostId) {
                                s.sessions
                            } else {
                                nextConnected[hid]?.sessions.orEmpty()
                            }
                            val original = if (hid == activeHubId) cur.sessions else cur.connectedHosts[hid]?.sessions.orEmpty()
                            val list = fetched.reconcileSnapshots(original, prevList)
                            val (reconciled, changed) = reconcileSessionListUnread(
                                state = s.copy(unreadSessionKeys = nextUnread),
                                hostId = hid,
                                previousSessions = prevList,
                                incomingSessions = list,
                                nowMs = nowMs,
                            )
                            nextUnread = reconciled
                            if (changed) unreadChanged = true
                            nextConnected[hid]?.let { entry ->
                                nextConnected = nextConnected + (
                                    hid to entry.copy(sessions = list, lastActivityAtMs = nowMs)
                                )
                            }
                            if (hid == s.effectiveActiveHostId) {
                                nextActiveSessions = list
                            }
                        }
                        val syncedSub = s.inspectedSubagent?.let { curSub ->
                            val activeParent = s.activeSessionId?.let { id -> nextActiveSessions.firstOrNull { it.id == id } }
                            activeParent?.subagents?.firstOrNull { it.id == curSub.id } ?: curSub
                        }
                        s.copy(
                            sessions = nextActiveSessions,
                            connectedHosts = nextConnected,
                            unreadSessionKeys = nextUnread,
                            drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
                            inspectedSubagent = syncedSub,
                        )
                    }
                    if (unreadChanged) {
                        persistCurrentPrefs()
                    }
                } else {
                    val fetched = rpc.listSessions()
                    val nowMs = epochMillis()
                    var unreadChanged = false
                    _state.update { s ->
                        if (s.effectiveActiveHostId != activeHubId) return@update s
                        val sessions = fetched.reconcileSnapshots(cur.sessions, s.sessions)
                        val (nextUnread, changed) = reconcileSessionListUnread(
                            state = s,
                            hostId = activeHubId,
                            previousSessions = s.sessions,
                            incomingSessions = sessions,
                            nowMs = nowMs,
                        )
                        if (changed) unreadChanged = true
                        val nextConnected = activeHubId?.let { hid ->
                            s.connectedHosts[hid]?.let { entry ->
                                s.connectedHosts + (hid to entry.copy(sessions = sessions, lastActivityAtMs = nowMs))
                            }
                        } ?: s.connectedHosts
                        val syncedSub = s.inspectedSubagent?.let { curSub ->
                            val activeParent = s.activeSessionId?.let { id -> sessions.firstOrNull { it.id == id } }
                            activeParent?.subagents?.firstOrNull { it.id == curSub.id } ?: curSub
                        }
                        s.copy(
                            sessions = sessions,
                            connectedHosts = nextConnected,
                            unreadSessionKeys = nextUnread,
                            drawerOnlyUnread = s.drawerOnlyUnread && nextUnread.isNotEmpty(),
                            inspectedSubagent = syncedSub,
                        )
                    }
                    if (unreadChanged) {
                        persistCurrentPrefs()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep existing session list intact on transient refresh errors
            } finally {
                _state.update { it.copy(sessionsRefreshing = false) }
            }
        }
    }

    fun setDrawerEngineFilter(engineId: String?) {
        _state.update { it.copy(drawerEngineFilter = engineId) }
        refreshHostSessions()
        if (drawerContentSearchEnabled && _state.value.drawerSearchQuery.trim().isNotEmpty()) {
            launchDrawerContentSearch(_state.value.drawerSearchQuery, immediate = true)
        }
    }

    fun setDrawerShowArchived(showArchived: Boolean) {
        _state.update { it.copy(drawerShowArchived = showArchived) }
        if (drawerContentSearchEnabled && _state.value.drawerSearchQuery.trim().isNotEmpty()) {
            launchDrawerContentSearch(_state.value.drawerSearchQuery, immediate = true)
        }
    }

    fun setDrawerSearchQuery(query: String, searchContent: Boolean = false) {
        // Pasted share links must never be fanned out as search queries to unrelated hosts.
        if (isShareLink(query)) return sharing.openLink(query)
        if (searchContent) drawerContentSearchEnabled = true
        _state.update { it.copy(drawerSearchQuery = query) }
        if (searchContent || drawerContentSearchEnabled) {
            launchDrawerContentSearch(query = query, immediate = false)
        }
    }

    fun retryDrawerContentSearch() {
        drawerContentSearchEnabled = true
        launchDrawerContentSearch(query = _state.value.drawerSearchQuery, immediate = true)
    }

    /**
     * Ensures the currently active session's project group and host section are expanded in the
     * mobile drawer when the drawer opens, so the active row can be scrolled directly into view.
     */
    fun ensureActiveSessionVisibleInDrawer() {
        val cur = _state.value
        val sid = cur.activeSessionId ?: return
        if (cur.collapsedProjectGroupKeys.isEmpty()) return
        val effectiveHub = cur.effectiveActiveHostId
        val hostSessions = effectiveHub?.let { cur.connectedHosts[it]?.sessions } ?: cur.sessions
        val hostWorkspaces = effectiveHub?.let { cur.connectedHosts[it]?.workspaces } ?: cur.workspaces
        val meta = hostSessions.firstOrNull { it.id == sid }
            ?: cur.sessions.firstOrNull { it.id == sid }
        val keysToRemove = buildSet {
            if (meta != null) {
                val roots = collectKnownProjectRoots(hostSessions, hostWorkspaces)
                val rawGroupKey = resolveSessionProjectGroupKey(meta, roots)
                if (rawGroupKey in cur.collapsedProjectGroupKeys) add(rawGroupKey)
                if (!effectiveHub.isNullOrBlank()) {
                    val multiHostKey = multiHostProjectGroupKey(effectiveHub, rawGroupKey)
                    if (multiHostKey in cur.collapsedProjectGroupKeys) add(multiHostKey)
                }
            }
            if (!effectiveHub.isNullOrBlank()) {
                val hostKey = hostSectionCollapseKey(effectiveHub)
                if (hostKey in cur.collapsedProjectGroupKeys) add(hostKey)
            }
        }
        if (keysToRemove.isEmpty()) return
        _state.update { s ->
            s.copy(collapsedProjectGroupKeys = s.collapsedProjectGroupKeys - keysToRemove)
        }
        persistCurrentPrefs()
    }

    fun setDrawerOnlyRunning(onlyRunning: Boolean) {
        if (_state.value.drawerOnlyRunning == onlyRunning) return
        _state.update {
            it.copy(
                drawerOnlyRunning = onlyRunning,
                drawerOnlyUnread = if (onlyRunning) false else it.drawerOnlyUnread,
            )
        }
    }

    fun toggleDrawerOnlyRunning() {
        _state.update {
            val next = !it.drawerOnlyRunning
            it.copy(
                drawerOnlyRunning = next,
                drawerOnlyUnread = if (next) false else it.drawerOnlyUnread,
            )
        }
    }

    fun setDrawerOnlyUnread(onlyUnread: Boolean) {
        if (_state.value.drawerOnlyUnread == onlyUnread) return
        _state.update {
            it.copy(
                drawerOnlyUnread = onlyUnread,
                drawerOnlyRunning = if (onlyUnread) false else it.drawerOnlyRunning,
            )
        }
    }

    fun toggleDrawerOnlyUnread() {
        _state.update {
            val next = !it.drawerOnlyUnread
            it.copy(
                drawerOnlyUnread = next,
                drawerOnlyRunning = if (next) false else it.drawerOnlyRunning,
            )
        }
    }

    fun markSessionRead(sessionId: String, hostId: String? = null) {
        if (sessionId.isBlank()) return
        val resolvedHost = resolveHostIdForSession(sessionId, hostId)
        var changed = false
        _state.update { s ->
            val keys = matchingTrackingKeys(resolvedHost, sessionId, s)
            val nextUnread = s.unreadSessionKeys - keys
            if (nextUnread.size == s.unreadSessionKeys.size) {
                s
            } else {
                changed = true
                val nextState = s.copy(unreadSessionKeys = nextUnread)
                if (nextState.drawerOnlyUnread && nextState.totalUnreadCount == 0) {
                    nextState.copy(drawerOnlyUnread = false)
                } else {
                    nextState
                }
            }
        }
        if (changed) {
            persistCurrentPrefs()
        }
    }

    fun markSessionUnread(sessionId: String, hostId: String? = null) {
        if (sessionId.isBlank()) return
        val resolvedHost = resolveHostIdForSession(sessionId, hostId)
        val cur = _state.value
        val targetMeta = if (resolvedHost == null || resolvedHost == cur.effectiveActiveHostId) {
            cur.sessions.firstOrNull { it.id == sessionId }
        } else {
            cur.connectedHosts[resolvedHost]?.sessions?.firstOrNull { it.id == sessionId }
        }
        if (targetMeta != null && (targetMeta.archived || targetMeta.state == SessionState.RUNNING || targetMeta.state == SessionState.WAITING_PERMISSION)) {
            return
        }
        val canonical = sessionTrackingKey(resolvedHost, sessionId)
        var changed = false
        _state.update { s ->
            val keys = matchingTrackingKeys(resolvedHost, sessionId, s)
            val nextUnread = (s.unreadSessionKeys - keys) + canonical
            if (nextUnread == s.unreadSessionKeys) {
                s
            } else {
                changed = true
                s.copy(unreadSessionKeys = nextUnread)
            }
        }
        if (changed) {
            persistCurrentPrefs()
        }
    }

    fun markAllSessionsRead() {
        var changed = false
        _state.update { s ->
            val toRemove = buildSet {
                for (item in s.unifiedUnreadSessions) {
                    if (s.drawerEngineFilter != null && item.session.engineId != s.drawerEngineFilter) continue
                    val itemHost = item.hostId.takeIf { it.isNotBlank() }
                    addAll(matchingTrackingKeys(itemHost, item.session.id, s))
                }
            }
            val nextUnread = if (toRemove.isNotEmpty()) s.unreadSessionKeys - toRemove else s.unreadSessionKeys
            if (nextUnread.size != s.unreadSessionKeys.size || s.drawerOnlyUnread) {
                changed = nextUnread.size != s.unreadSessionKeys.size
                s.copy(
                    unreadSessionKeys = nextUnread,
                    drawerOnlyUnread = false,
                )
            } else {
                s
            }
        }
        if (changed) {
            persistCurrentPrefs()
        }
    }

    fun togglePinnedSectionCollapsed() {
        _state.update { it.copy(pinnedSectionCollapsed = !it.pinnedSectionCollapsed) }
    }

    fun setThemeMode(mode: ConsoleThemeMode) {
        if (_state.value.themeMode == mode) return
        var nextState: ConsoleUiState? = null
        _state.update {
            val updated = it.copy(themeMode = mode)
            nextState = updated
            updated
        }
        nextState?.let {
            _chromeState.value = it.withoutTranscriptsForChrome()
            persistCurrentPrefs(it)
        }
    }

    fun setSidebarGroupingMode(mode: SidebarGroupingMode) {
        if (_state.value.sidebarGroupingMode == mode) return
        _state.update { it.copy(sidebarGroupingMode = mode) }
        persistCurrentPrefs()
    }

    fun toggleSidebarGroupingMode() {
        val next = if (_state.value.sidebarGroupingMode == SidebarGroupingMode.PROJECT) {
            SidebarGroupingMode.TIME
        } else {
            SidebarGroupingMode.PROJECT
        }
        setSidebarGroupingMode(next)
    }

    fun toggleProjectGroupCollapsed(groupKey: String) {
        val clean = groupKey.trim()
        if (clean.isEmpty()) return
        _state.update { s ->
            val next = if (clean in s.collapsedProjectGroupKeys) {
                s.collapsedProjectGroupKeys - clean
            } else {
                s.collapsedProjectGroupKeys + clean
            }
            s.copy(collapsedProjectGroupKeys = next)
        }
        persistCurrentPrefs()
    }

    fun setAllProjectGroupsCollapsed(collapsed: Boolean) {
        _state.update { s ->
            val next = if (!collapsed) {
                emptySet()
            } else {
                val activeGroups = if (s.drawerShowArchived) {
                    s.archivedProjectGroups
                } else {
                    s.sidebarProjectGroups(
                        excludePinned = isDesktopPlatform(),
                        excludeFloatingWaiting = true,
                    )
                }
                val preservedHostSections = s.collapsedProjectGroupKeys.filter {
                    it.startsWith(HOST_SECTION_KEY_PREFIX)
                }
                activeGroups.map { it.key }.toSet() + preservedHostSections
            }
            s.copy(collapsedProjectGroupKeys = next)
        }
        persistCurrentPrefs()
    }

    fun regenerateSessionTitle(sessionId: String, hostId: String? = null) {
        if (sessionId.isBlank()) return
        if (_state.value.regeneratingTitleSessionId == sessionId) return
        val targetHostId = resolveHostIdForSession(sessionId, hostId)
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        _state.update { it.copy(regeneratingTitleSessionId = sessionId) }
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                val updated = targetTransport.regenerateSessionTitle(sessionId)
                _state.update { s ->
                    updateSessionMetaOnHost(s, targetHostId, updated.id) { updated }.copy(
                        regeneratingTitleSessionId = if (s.regeneratingTitleSessionId == sessionId) null else s.regeneratingTitleSessionId,
                    )
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        regeneratingTitleSessionId = if (s.regeneratingTitleSessionId == sessionId) null else s.regeneratingTitleSessionId,
                        promptErrorText = "自动生成标题未成功: ${t.message ?: "请检查连接后重试"}",
                    )
                }
            }
        }
    }

    private fun resolveHostIdForSession(sessionId: String, explicitHostId: String? = null): String? {
        if (!explicitHostId.isNullOrBlank()) return explicitHostId
        val cur = _state.value
        if (cur.sessions.any { it.id == sessionId }) return cur.effectiveActiveHostId
        return cur.connectedHosts.values.firstOrNull { host ->
            host.sessions.any { it.id == sessionId }
        }?.hubId ?: cur.effectiveActiveHostId
    }

    private fun updateSessionMetaOnHost(
        state: ConsoleUiState,
        hostId: String?,
        sessionId: String,
        transform: (SessionMeta) -> SessionMeta,
    ): ConsoleUiState {
        val activeHub = state.effectiveActiveHostId
        val isTargetActive = hostId.isNullOrBlank() || hostId == activeHub
        val nextSessions = if (isTargetActive) {
            state.sessions.map { item -> if (item.id == sessionId) transform(item) else item }
        } else {
            state.sessions
        }
        val resolvedHost = hostId ?: activeHub
        val nextConnected = resolvedHost?.let { hid ->
            state.connectedHosts[hid]?.let { entry ->
                state.connectedHosts + (
                    hid to entry.copy(
                        sessions = entry.sessions.map { item -> if (item.id == sessionId) transform(item) else item },
                    )
                )
            }
        } ?: state.connectedHosts
        return state.copy(sessions = nextSessions, connectedHosts = nextConnected)
    }

    fun renameSession(sessionId: String, newTitle: String, hostId: String? = null) {
        if (sessionId.isBlank()) return
        val clean = newTitle.replace(Regex("\\s+"), " ").trim().take(120)
        val targetHostId = resolveHostIdForSession(sessionId, hostId)
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        val prevSession = if (isTargetActive) {
            _state.value.sessions.firstOrNull { it.id == sessionId }
        } else {
            _state.value.connectedHosts[targetHostId]?.sessions?.firstOrNull { it.id == sessionId }
        }
        if (clean.isNotEmpty()) {
            _state.update { s ->
                updateSessionMetaOnHost(s, targetHostId, sessionId) { item ->
                    item.copy(title = clean, customTitle = clean)
                }
            }
        }
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                val updated = targetTransport.renameSession(sessionId, clean)
                _state.update { s ->
                    updateSessionMetaOnHost(s, targetHostId, updated.id) { updated }
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
            } catch (t: Throwable) {
                if (prevSession != null) {
                    _state.update { s ->
                        updateSessionMetaOnHost(s, targetHostId, sessionId) { prevSession }.copy(
                            promptErrorText = "重命名未成功: ${t.message ?: "请检查连接后重试"}",
                        )
                    }
                }
            }
        }
    }

    fun compactActiveSession(instructions: String? = null) {
        val cur = _state.value
        val active = cur.activeSession?.takeIf { it.id == cur.activeSessionId } ?: return
        if (active.state == SessionState.RUNNING || active.state == SessionState.WAITING_PERMISSION) {
            showPromptNotice("当前任务仍在执行，请等待完成后再压缩上下文")
            return
        }
        val targetHostId = resolveHostIdForSession(active.id, cur.effectiveActiveHostId)
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == cur.effectiveActiveHostId
        showPromptNotice("正在压缩当前会话上下文…")
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                targetTransport.compactSession(active.id, instructions?.takeIf { it.isNotBlank() })
                showPromptNotice("已触发上下文压缩")
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
            } catch (t: Throwable) {
                showPromptNotice("压缩上下文失败：${t.message ?: "当前引擎或主机版本暂不支持"}")
            }
        }
    }

    /**
     * Client-side lazy Fork binding (0 RPC, 0 LLM tokens until the user actually sends their first message):
     * opens a clean draft linked to the parent session so memory compression runs on-demand tailored to the
     * user's upcoming prompt. Falls back to legacy direct fork on older Hubs without memory-fork capability.
     */
    fun startForkDraft(
        sessionId: String? = null,
        hostId: String? = null,
        initialPromptText: String? = null,
        beforeMessageId: String? = null,
    ) {
        val cur = _state.value
        val resolvedHostId = hostId?.takeIf { it.isNotBlank() }
            ?: sessionId?.let { resolveHostIdForSession(it, cur.effectiveActiveHostId) }
            ?: cur.effectiveActiveHostId
        val targetSession = if (sessionId != null) {
            val fromHost = resolvedHostId?.let { cur.connectedHosts[it]?.sessions?.firstOrNull { s -> s.id == sessionId } }
            fromHost ?: cur.sessions.firstOrNull { it.id == sessionId }
        } else {
            cur.activeSession?.takeIf { it.id == cur.activeSessionId }
        } ?: return

        if (beforeMessageId != null) {
            if (!cur.canForkActiveMessage || targetSession.id != cur.activeSessionId || resolvedHostId != cur.effectiveActiveHostId) return
            if (cur.draftForkingInProgress) return
            // A normal blank composer has a separate draft key. Never replace another uncommitted binding.
            if ((cur.draftForkOrigin != null && cur.draftForkOrigin.beforeMessageId == null) || cur.topicsUi.draftBinding != null) {
                showPromptNotice("新会话里已有草稿，请先处理草稿，再从这条消息开分支。")
                return
            }
        }
        if (!cur.canForkSession(targetSession, resolvedHostId)) {
            showPromptNotice("当前主机或引擎暂不支持会话分叉")
            return
        }
        if (beforeMessageId == null && !cur.hostSupportsMemoryFork(resolvedHostId)) {
            forkSessionDirect(targetSession, resolvedHostId, initialPromptText)
            return
        }

        if (!resolvedHostId.isNullOrBlank() && resolvedHostId != cur.effectiveActiveHostId && resolvedHostId in cur.connectedHosts) {
            activateHostContext(targetHubId = resolvedHostId, targetSessionId = null)
        }

        userManuallyPickedModel = false
        userManuallyPickedEffort = false
        userManuallyPickedMode = false
        mentionJob?.cancel()
        promptNoticeAutoClearJob?.cancel()
        switchSubscriptionTo(null)

        val cleanInitialPrompt = initialPromptText?.trim().orEmpty()
        _state.update { s ->
            val hostEngines = s.enginesForHost(resolvedHostId)
            val parentEng = hostEngines.firstOrNull { it.id == targetSession.engineId }
                ?: s.taskEngines.draftEngine(targetSession.engineId)
            val resolvedEngineId = parentEng?.id ?: targetSession.engineId
            val chosenModel = targetSession.model?.let { mid ->
                parentEng?.models?.firstOrNull {
                    it.id == mid && (targetSession.providerId == null || it.providerId == targetSession.providerId)
                } ?: parentEng?.models?.firstOrNull { it.id == mid }
            } ?: parentEng?.models?.firstOrNull { it.id == parentEng.defaultModel }
                ?: parentEng?.draftDefaultModel()
            val resolvedModelId = chosenModel?.id ?: targetSession.model
            val resolvedProviderId = chosenModel?.providerId ?: targetSession.providerId
            val resolvedEffort = targetSession.reasoningEffort
                ?: chosenModel?.defaultEffort
                ?: parentEng?.defaultEffort
                ?: s.selectedEffort
            val resolvedMode = (targetSession.mode ?: parentEng?.defaultMode ?: s.selectedMode).forEngine(parentEng)

            val baseCwd = if (beforeMessageId != null) targetSession.cwd else
                targetSession.worktree?.baseRepoPath?.takeIf { it.isNotBlank() } ?: targetSession.cwd
            val extraWs = targetSession.workspaces.orEmpty()
                .filter { it.isNotBlank() && it != targetSession.cwd && it != baseCwd }
                .distinct()
            val nativeSupported = targetSession.state != SessionState.RUNNING &&
                targetSession.state != SessionState.WAITING_PERMISSION &&
                parentEng?.capabilities?.fork == true
            val defaultStrategy = resolveDefaultForkStrategy(
                targetSession = targetSession,
                nativeForkSupported = nativeSupported,
                sessionUsage = s.activeSessionUsage,
            )

            val forkOrigin = DraftForkOrigin(
                parentSessionId = targetSession.id,
                parentTitle = targetSession.title,
                parentEngineId = targetSession.engineId,
                parentHostId = resolvedHostId ?: s.effectiveActiveHostId,
                parentCwd = baseCwd,
                parentWorkspaces = extraWs,
                strategy = if (beforeMessageId != null) SessionForkStrategy.NATIVE else defaultStrategy,
                nativeForkSupported = nativeSupported,
                beforeMessageId = beforeMessageId,
            )
            val draftKey = forkOrigin.cursorDraftKey?.let { hostScopedKey(forkOrigin.parentHostId, it) }
                ?: s.copy(draftForkOrigin = null).draftKeyFor(null, forkOrigin.parentHostId)
            val nextDrafts = if (cleanInitialPrompt.isNotEmpty() && (beforeMessageId == null || draftKey !in s.sessionDrafts)) {
                s.sessionDrafts + (draftKey to cleanInitialPrompt)
            } else {
                s.sessionDrafts
            }

            s.copy(
                activeSessionId = null,
                draftForkOrigin = forkOrigin,
                draftForkingInProgress = false,
                draftUseWorktree = false,
                draftWorktreeBranch = "",
                selectedWorkspacePath = baseCwd.ifBlank { s.selectedWorkspacePath },
                selectedExtraWorkspaces = extraWs,
                sessionDrafts = nextDrafts,
                canNavigateSessionHistoryBack = findNavigableSessionHistoryIndex(-1, s.connectedHosts, s.effectiveActiveHostId, null) != null,
                canNavigateSessionHistoryForward = findNavigableSessionHistoryIndex(+1, s.connectedHosts, s.effectiveActiveHostId, null) != null,
                loadingSessionId = null,
                checkpoints = emptyList(),
                activeSessionUsage = null,
                activeSessionArtifacts = emptyList(),
                openedArtifact = null,
                artifactError = null,
                openedDiffContent = null,
                openedDiffTitle = null,
                checkpointNotice = null,
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                turnRecoveryBanner = null,
                retryingTurn = false,
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                highlightedSeq = null,
                highlightedQuery = null,
                selectedEngineId = resolvedEngineId,
                selectedProviderId = resolvedProviderId,
                selectedModelId = resolvedModelId,
                selectedEffort = resolvedEffort,
                selectedMode = resolvedMode,
            )
        }
    }

    internal suspend fun messageForkPoints(hostId: String?, sessionId: String): Set<String> {
        fun stillHere() = _state.value.let { it.canForkActiveMessage && it.effectiveActiveHostId == hostId && it.activeSessionId == sessionId }
        if (!stillHere()) return emptySet()
        val source = transportForHost(hostId)
        return try {
            val ids = source.listForkPoints(sessionId)
            if (stillHere() && transportForHost(hostId) === source) ids.toSet() else emptySet()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { emptySet() } // An unsupported or stale menu target is never a whole-session fork.
    }

    fun clearDraftForkOrigin() {
        _state.update { s ->
            if (s.draftForkOrigin == null) s else s.copy(draftForkOrigin = null, draftForkingInProgress = false)
        }
    }

    fun setDraftForkStrategy(strategy: SessionForkStrategy) {
        _state.update { s ->
            val origin = s.draftForkOrigin ?: return@update s
            if (origin.beforeMessageId != null) return@update s
            val resolved = if (
                strategy == SessionForkStrategy.NATIVE &&
                (!origin.nativeForkSupported || s.selectedEngineId != origin.parentEngineId)
            ) {
                SessionForkStrategy.MEMORY
            } else {
                strategy
            }
            if (origin.strategy == resolved) s else s.copy(draftForkOrigin = origin.copy(strategy = resolved))
        }
    }

    fun openDraftForkMemoryPreview() {
        val cur = _state.value
        val origin = cur.activeDraftForkOrigin ?: return
        if (origin.beforeMessageId != null) return
        val draftFocus = cur.activeDraftText.trim().takeIf { it.isNotEmpty() }
        openForkSessionDialog(
            sessionId = origin.parentSessionId,
            hostId = origin.parentHostId,
            initialFocus = draftFocus,
        )
    }

    fun openForkSessionDialog(
        sessionId: String? = null,
        hostId: String? = null,
        initialFocus: String? = null,
    ) {
        val cur = _state.value
        val resolvedHostId = hostId?.takeIf { it.isNotBlank() }
            ?: sessionId?.let { resolveHostIdForSession(it, cur.effectiveActiveHostId) }
            ?: cur.effectiveActiveHostId
        val targetSession = if (sessionId != null) {
            val fromHost = resolvedHostId?.let { cur.connectedHosts[it]?.sessions?.firstOrNull { s -> s.id == sessionId } }
            fromHost ?: cur.sessions.firstOrNull { it.id == sessionId }
        } else {
            cur.activeSession?.takeIf { it.id == cur.activeSessionId }
        } ?: return

        if (!cur.canForkSession(targetSession, resolvedHostId)) {
            showPromptNotice("当前主机或引擎暂不支持会话分叉")
            return
        }
        sessionFork.open(
            session = targetSession,
            hostId = resolvedHostId,
            initialFocus = initialFocus,
        )
    }

    private fun applyForkedSessionResult(result: SessionForkResult, targetHostId: String?) {
        val forked = result.session
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        _state.update { s ->
            if (isTargetActive) {
                val merged = listOf(forked) + s.sessions.filterNot { it.id == forked.id }
                s.copy(
                    sessions = merged,
                    draftForkOrigin = null,
                    draftForkingInProgress = false,
                )
            } else {
                val hostKey = targetHostId ?: return@update s
                val slot = s.connectedHosts[hostKey] ?: return@update s
                val merged = listOf(forked) + slot.sessions.filterNot { it.id == forked.id }
                s.copy(
                    connectedHosts = s.connectedHosts + (hostKey to slot.copy(sessions = merged)),
                    draftForkOrigin = if (s.draftForkOrigin?.parentHostId == hostKey) null else s.draftForkOrigin,
                    draftForkingInProgress = false,
                )
            }
        }
        selectSession(forked.id, targetHostId)
        val notice = when (result.strategy ?: forked.forkedFrom?.strategy) {
            SessionForkStrategy.MEMORY -> "已压缩记忆并开启新会话「${forked.title}」"
            else -> "已创建并切换到分支会话「${forked.title}」"
        }
        showPromptNotice(notice)
    }

    private fun forkSessionDirect(
        target: SessionMeta,
        targetHostId: String?,
        title: String? = null,
    ) {
        if (target.state == SessionState.RUNNING || target.state == SessionState.WAITING_PERMISSION) {
            showPromptNotice("当前任务仍在执行，请等待完成后再创建分支")
            return
        }
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        showPromptNotice("正在创建会话分支…")
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                val result = targetTransport.forkSession(
                    SessionForkParams(
                        sessionId = target.id,
                        title = title?.takeIf { it.isNotBlank() },
                    ),
                )
                applyForkedSessionResult(result, targetHostId)
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
            } catch (t: Throwable) {
                showPromptNotice("创建会话分支失败：${t.message ?: "当前引擎或主机版本暂不支持"}")
            }
        }
    }

    fun forkActiveSession(title: String? = null) {
        val cur = _state.value
        val active = cur.activeSession?.takeIf { it.id == cur.activeSessionId } ?: return
        val targetHostId = resolveHostIdForSession(active.id, cur.effectiveActiveHostId)
        forkSessionDirect(active, targetHostId, title)
    }

    fun moveSessionToWorkspace(sessionId: String, targetCwd: String, hostId: String? = null) {
        if (sessionId.isBlank()) return
        val cleanCwd = targetCwd.trim()
        val targetHostId = resolveHostIdForSession(sessionId, hostId)
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        val prevSession = if (isTargetActive) {
            _state.value.sessions.firstOrNull { it.id == sessionId }
        } else {
            _state.value.connectedHosts[targetHostId]?.sessions?.firstOrNull { it.id == sessionId }
        }
        val optimisticDestKey = cleanCwd.takeIf { it.isNotEmpty() }?.let { normalizeProjectPath(it) }
        _state.update { s ->
            val base = if (cleanCwd.isNotEmpty()) {
                updateSessionMetaOnHost(s, targetHostId, sessionId) { item ->
                    val rest = item.workspaces.orEmpty().filterNot { it == item.cwd || it == cleanCwd }
                    item.copy(
                        cwd = cleanCwd,
                        customCwd = cleanCwd,
                        workspaces = listOf(cleanCwd) + rest,
                    )
                }
            } else {
                s
            }
            val keysToExpand = buildSet {
                if (!optimisticDestKey.isNullOrEmpty()) {
                    add(optimisticDestKey)
                    if (!targetHostId.isNullOrBlank()) {
                        add(multiHostProjectGroupKey(targetHostId, optimisticDestKey))
                    }
                }
                if (!targetHostId.isNullOrBlank()) {
                    add(hostSectionCollapseKey(targetHostId))
                }
            }
            base.copy(
                collapsedProjectGroupKeys = base.collapsedProjectGroupKeys - keysToExpand,
                workspaceActionBusy = true,
                workspaceActionError = null,
                workspaceActionNotice = null,
            )
        }
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                val result = targetTransport.setSessionWorkspace(sessionId, cleanCwd)
                val updated = result.session
                val updatedWorkspaces = result.workspaces
                val destKey = resolveSessionProjectGroupKey(updated)
                val destLabel = projectDirectoryShortLabel(updated.cwd, emptyFallback = updated.cwd)
                val noticeText = if (cleanCwd.isEmpty()) {
                    "已恢复会话原始目录"
                } else {
                    "已将会话归类到「$destLabel」"
                }
                _state.update { s ->
                    val withSession = updateSessionMetaOnHost(s, targetHostId, updated.id) { updated }
                    val nextConnected = if (updatedWorkspaces != null && !targetHostId.isNullOrBlank()) {
                        withSession.connectedHosts[targetHostId]?.let { host ->
                            withSession.connectedHosts + (
                                targetHostId to host.copy(
                                    workspaces = updatedWorkspaces,
                                    lastActivityAtMs = epochMillis(),
                                )
                            )
                        } ?: withSession.connectedHosts
                    } else {
                        withSession.connectedHosts
                    }
                    val keysToExpand = buildSet {
                        add(destKey)
                        if (!targetHostId.isNullOrBlank()) {
                            add(multiHostProjectGroupKey(targetHostId, destKey))
                            add(hostSectionCollapseKey(targetHostId))
                        }
                    }
                    val nextTopWorkspaces = if (updatedWorkspaces != null && isTargetActive) {
                        updatedWorkspaces
                    } else {
                        withSession.workspaces
                    }
                    withSession.copy(
                        connectedHosts = nextConnected,
                        workspaces = nextTopWorkspaces,
                        collapsedProjectGroupKeys = withSession.collapsedProjectGroupKeys - keysToExpand,
                        workspaceActionBusy = false,
                        workspaceActionError = null,
                        workspaceActionNotice = noticeText,
                    )
                }
                scheduleClearWorkspaceNotice()
            } catch (ce: CancellationException) {
                _state.update { it.copy(workspaceActionBusy = false) }
                if (!isActive) throw ce
            } catch (t: Throwable) {
                val msg = sessionMoveWorkspaceErrorText(t)
                _state.update { s ->
                    val rolledBack = if (prevSession != null) {
                        updateSessionMetaOnHost(s, targetHostId, sessionId) { prevSession }
                    } else {
                        s
                    }
                    rolledBack.copy(
                        workspaceActionBusy = false,
                        workspaceActionError = msg,
                    )
                }
            }
        }
    }

    private var promptNoticeUndoArchiveHostId: String? = null

    fun archiveSession(sessionId: String, archived: Boolean, hostId: String? = null) {
        if (sessionId.isBlank()) return
        val targetHostId = resolveHostIdForSession(sessionId, hostId)
        val targetTransport = transportForHost(targetHostId)
        val isTargetActive = targetHostId == null || targetHostId == _state.value.effectiveActiveHostId
        val prevSession = if (isTargetActive) {
            _state.value.sessions.firstOrNull { it.id == sessionId }
        } else {
            _state.value.connectedHosts[targetHostId]?.sessions?.firstOrNull { it.id == sessionId }
        }
        val shortTitle = (prevSession?.title ?: "会话").take(24)
        val optimisticNotice = if (archived) "已归档「$shortTitle」" else "已将「$shortTitle」移出归档"
        val nowMs = epochMillis()
        val notice = if (archived) {
            "已归档会话，可在「已归档」视图随时恢复。"
        } else {
            "已将会话移出归档。"
        }
        promptNoticeUndoArchiveHostId = if (archived) targetHostId else null
        var unreadChanged = false
        if (archived) {
            val keys = matchingTrackingKeys(targetHostId, sessionId, _state.value)
            if (updateTracking(keys)) {
                unreadChanged = true
            }
        }
        _state.update { s ->
            val base = updateSessionMetaOnHost(s, targetHostId, sessionId) { item ->
                item.copy(archived = archived, archivedAt = if (archived) nowMs else null)
            }
            val nextUnread = if (archived) {
                val pruned = base.unreadSessionKeys - matchingTrackingKeys(targetHostId, sessionId, base)
                if (pruned.size != base.unreadSessionKeys.size) unreadChanged = true
                pruned
            } else {
                base.unreadSessionKeys
            }
            val nextState = base.copy(
                unreadSessionKeys = nextUnread,
                promptNoticeText = optimisticNotice,
                promptNoticeActionLabel = if (archived) "撤销" else null,
                promptNoticeUndoArchiveSessionId = if (archived) sessionId else null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
            )
            if (nextState.drawerOnlyUnread && nextState.totalUnreadCount == 0) {
                nextState.copy(drawerOnlyUnread = false)
            } else {
                nextState
            }
        }
        if (unreadChanged) {
            persistCurrentPrefs()
        }
        showPromptNotice(notice)
        scope.launch {
            try {
                if (isTargetActive && _state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    ensureConnectedForSend(forceReconnect = false)
                }
                val updated = targetTransport.archiveSession(sessionId, archived)
                _state.update { s ->
                    updateSessionMetaOnHost(s, targetHostId, updated.id) { updated }
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
            } catch (t: Throwable) {
                if (prevSession != null) {
                    _state.update { s ->
                        val sameOptimisticNotice = s.promptNoticeText == optimisticNotice &&
                            (if (archived) s.promptNoticeUndoArchiveSessionId == sessionId else s.promptNoticeUndoArchiveSessionId == null)
                        updateSessionMetaOnHost(s, targetHostId, sessionId) { prevSession }.copy(
                            promptNoticeText = if (sameOptimisticNotice) null else s.promptNoticeText,
                            promptNoticeActionLabel = if (sameOptimisticNotice) null else s.promptNoticeActionLabel,
                            promptNoticeUndoArchiveSessionId = if (sameOptimisticNotice) null else s.promptNoticeUndoArchiveSessionId,
                            promptNoticeRestoreDraftText = if (sameOptimisticNotice) null else s.promptNoticeRestoreDraftText,
                            promptNoticeRestoreDraftSessionId = if (sameOptimisticNotice) null else s.promptNoticeRestoreDraftSessionId,
                            promptErrorText = "${if (archived) "归档" else "取消归档"}未成功: ${t.message ?: "请检查连接后重试"}",
                        )
                    }
                }
            }
        }
    }

    fun triggerPromptNoticeAction() {
        val current = _state.value
        val undoSid = current.promptNoticeUndoArchiveSessionId
        if (undoSid != null) {
            val undoHostId = promptNoticeUndoArchiveHostId
            promptNoticeUndoArchiveHostId = null
            dismissPromptNotice()
            archiveSession(undoSid, archived = false, hostId = undoHostId)
            return
        }
        val restoreText = current.promptNoticeRestoreDraftText?.takeIf { it.isNotBlank() } ?: return
        val targetSessionId = current.promptNoticeRestoreDraftSessionId
        _state.update { s ->
            val key = s.draftKeyFor(targetSessionId ?: s.activeSessionId)
            val existing = s.sessionDrafts[key].orEmpty()
            val merged = if (existing.isBlank()) restoreText else "$existing\n$restoreText"
            s.copy(
                sessionDrafts = s.sessionDrafts + (key to merged),
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
            )
        }
    }

    /** Starts a clean blank draft session using the computer's aligned engine setup. */
    fun startNewDraftSession(hostId: String? = null) {
        if (!hostId.isNullOrBlank() && hostId != _state.value.effectiveActiveHostId && hostId in _state.value.connectedHosts) {
            activateHostContext(targetHubId = hostId, targetSessionId = null)
        }
        userManuallyPickedModel = false
        userManuallyPickedEffort = false
        userManuallyPickedMode = false
        mentionJob?.cancel()
        promptNoticeAutoClearJob?.cancel()
        switchSubscriptionTo(null)
        _state.update { s ->
            val eng = s.taskEngines.draftEngine(s.selectedEngineId)
            val defaultModel = s.modelForNewTask(eng)
            s.copy(
                activeSessionId = null,
                draftForkOrigin = null,
                draftForkingInProgress = false,
                topicsUi = s.topicsUi.copy(draftBinding = null),
                canNavigateSessionHistoryBack = findNavigableSessionHistoryIndex(-1, s.connectedHosts, s.effectiveActiveHostId, null) != null,
                canNavigateSessionHistoryForward = findNavigableSessionHistoryIndex(+1, s.connectedHosts, s.effectiveActiveHostId, null) != null,
                loadingSessionId = null,
                checkpoints = emptyList(),
                activeSessionUsage = null,
                activeSessionArtifacts = emptyList(),
                openedArtifact = null,
                artifactError = null,
                openedDiffContent = null,
                openedDiffTitle = null,
                checkpointNotice = null,
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                turnRecoveryBanner = null,
                retryingTurn = false,
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                highlightedSeq = null,
                highlightedQuery = null,
                selectedEngineId = eng?.id.orEmpty(),
                selectedProviderId = defaultModel?.providerId,
                selectedModelId = defaultModel?.id,
                selectedEffort = defaultModel.compatibleEffort(eng?.defaultEffort ?: defaultModel?.defaultEffort ?: s.selectedEffort),
                selectedMode = (eng?.defaultMode ?: s.selectedMode).asDefaultMode.forEngine(eng),
            )
        }
    }

    private fun formatSessionSwitchFailure(kind: SessionSwitchKind, rawMessage: String): String {
        val clean = rawMessage.trim()
        val lower = clean.lowercase()
        if (kind == SessionSwitchKind.MODE &&
            (lower.contains("auto mode is not available") || lower.contains("terminal sandbox"))
        ) {
            return "无法切换执行模式：当前环境的 AGY 暂不支持自动模式（需要系统终端沙盒）"
        }
        val prefix = when (kind) {
            SessionSwitchKind.MODEL -> "切换模型失败"
            SessionSwitchKind.EFFORT -> "切换思考深度失败"
            SessionSwitchKind.MODE -> "切换执行模式失败"
        }
        return if (clean.isEmpty()) "$prefix，请稍后重试" else "$prefix：${clean.take(120)}"
    }

    private fun handleSessionSwitchRpcFailure(
        sessionId: String,
        ver: Long,
        kind: SessionSwitchKind,
        rollback: PendingModelSwitch?,
        err: RpcCallException,
    ) {
        if (err.code == ErrorCode.METHOD_NOT_FOUND || err.code == ErrorCode.NOT_FOUND) {
            // Backward compatibility for older Hubs or unmaterialized sessions; next prompt sends overrides.
            return
        }
        if (pendingModelSwitchBySession[sessionId]?.first != ver) return
        if (rollback != null) {
            _state.update { st ->
                val activeMatches = st.activeSessionId == sessionId
                st.copy(
                    sessions = st.sessions.map { item ->
                        if (item.id == sessionId) {
                            item.copy(
                                providerId = rollback.providerId,
                                model = rollback.modelId ?: item.model,
                                reasoningEffort = rollback.effort,
                                mode = rollback.mode,
                            )
                        } else {
                            item
                        }
                    },
                    selectedProviderId = if (activeMatches) rollback.providerId else st.selectedProviderId,
                    selectedModelId = if (activeMatches) rollback.modelId else st.selectedModelId,
                    selectedEffort = if (activeMatches) rollback.effort else st.selectedEffort,
                    selectedMode = if (activeMatches) rollback.mode else st.selectedMode,
                )
            }
            persistCurrentPrefs()
        }
        showPromptNotice(formatSessionSwitchFailure(kind, err.message))
    }

    private fun syncSessionModelToHub(
        sessionId: String,
        providerId: String?,
        modelId: String,
        effort: ReasoningEffort,
        mode: SessionMode,
        kind: SessionSwitchKind = SessionSwitchKind.MODEL,
        rollback: PendingModelSwitch? = null,
    ) {
        val ver = ++modelSwitchVersion
        pendingModelSwitchBySession[sessionId] = ver to PendingModelSwitch(providerId, modelId, effort, mode)
        scope.launch {
            try {
                val updated = rpc.setSessionModel(
                    sessionId = sessionId,
                    modelId = modelId,
                    providerId = providerId,
                    reasoningEffort = effort,
                    mode = mode,
                )
                if (pendingModelSwitchBySession[sessionId]?.first == ver) {
                    _state.update { st ->
                        st.copy(
                            sessions = st.sessions.map { item -> if (item.id == updated.id) updated else item },
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rpcErr: RpcCallException) {
                handleSessionSwitchRpcFailure(sessionId, ver, kind, rollback, rpcErr)
            } catch (_: Throwable) {
                // Keep optimistic UI selection for transient transport errors; next `session.prompt` sends overrides.
            } finally {
                if (pendingModelSwitchBySession[sessionId]?.first == ver) {
                    pendingModelSwitchBySession.remove(sessionId)
                }
            }
        }
    }

    private fun syncSessionModeToHub(
        sessionId: String,
        mode: SessionMode,
        rollback: PendingModelSwitch,
    ) {
        val ver = ++modelSwitchVersion
        pendingModelSwitchBySession[sessionId] = ver to rollback.copy(mode = mode)
        scope.launch {
            try {
                val updated = rpc.setSessionMode(sessionId = sessionId, mode = mode)
                if (pendingModelSwitchBySession[sessionId]?.first == ver) {
                    _state.update { st ->
                        st.copy(
                            sessions = st.sessions.map { item -> if (item.id == updated.id) updated else item },
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rpcErr: RpcCallException) {
                handleSessionSwitchRpcFailure(sessionId, ver, SessionSwitchKind.MODE, rollback, rpcErr)
            } catch (_: Throwable) {
                // Keep optimistic UI selection for transient transport errors; next `session.prompt` sends overrides.
            } finally {
                if (pendingModelSwitchBySession[sessionId]?.first == ver) {
                    pendingModelSwitchBySession.remove(sessionId)
                }
            }
        }
    }

    fun selectEngineAndModel(
        engineId: String,
        modelSpec: EngineModelSpec? = null,
        effort: ReasoningEffort? = null,
    ) {
        val snapshot = _state.value
        val origin = snapshot.activeDraftForkOrigin
        if (origin?.beforeMessageId != null && engineId != origin.parentEngineId) {
            showPromptNotice("从历史消息之前开分支需要继续使用原引擎。")
            return
        }
        if (snapshot.activeSession?.engineId != engineId) {
            val target = snapshot.taskEngines.firstOrNull { it.id == engineId && it.canStartTask } ?: return
            if (modelSpec != null && modelSpec !in target.models) return
        }
        userManuallyPickedModel = true
        if (effort != null) userManuallyPickedEffort = true
        val prevActive = _state.value.activeSession
        val switchedDifferentEngine = prevActive != null && prevActive.engineId != engineId
        pendingEngineTarget = prevActive?.takeIf { switchedDifferentEngine }?.let {
            hostScopedKey(currentEffectiveHubId(), it.id) to engineId
        }

        _state.update { s ->
            val eng = s.engines.firstOrNull { it.id == engineId }
            val chosenModel = modelSpec ?: s.modelForNewTask(eng)
            val supportedEfforts = chosenModel?.efforts.orEmpty()
            val nextEffort = when {
                effort != null && (supportedEfforts.isEmpty() || effort in supportedEfforts) -> effort
                supportedEfforts.isNotEmpty() -> {
                    s.selectedEffort.takeIf { s.selectedEngineId == engineId && it in supportedEfforts }
                        ?: chosenModel?.defaultEffort?.takeIf { it in supportedEfforts }
                        ?: eng?.defaultEffort?.takeIf { it in supportedEfforts }
                        ?: supportedEfforts.first()
                }
                else -> chosenModel?.defaultEffort ?: eng?.defaultEffort ?: s.selectedEffort
            }
            val engFamily = eng.effectiveFamily
            val nextMode = if (prevActive == null && s.selectedEngineId != engineId && (engFamily == "codex" || engFamily == "agy")) {
                (eng?.defaultMode ?: SessionMode.AUTO).asDefaultMode.forEngine(eng)
            } else if (switchedDifferentEngine) {
                eng?.defaultMode ?: s.selectedMode.forEngine(eng)
            } else {
                s.selectedMode.forEngine(eng)
            }
            val updatedSessions = if (!switchedDifferentEngine && prevActive != null && chosenModel != null) {
                s.sessions.map { item ->
                    if (item.id == prevActive.id) {
                        item.copy(
                            providerId = chosenModel.providerId,
                            model = chosenModel.id,
                            reasoningEffort = nextEffort,
                            mode = nextMode,
                        )
                    } else {
                        item
                    }
                }
            } else {
                s.sessions
            }
            val nextForkOrigin = s.draftForkOrigin?.let { origin ->
                if (prevActive == null && origin.strategy == SessionForkStrategy.NATIVE && engineId != origin.parentEngineId) {
                    origin.copy(strategy = SessionForkStrategy.MEMORY)
                } else {
                    origin
                }
            }
            s.copy(
                lastModelByEngine = if (modelSpec == null) s.lastModelByEngine else
                    s.lastModelByEngine + (engineId to SavedModelChoice(modelSpec.id, modelSpec.providerId)),
                sessions = updatedSessions,
                draftForkOrigin = nextForkOrigin,
                selectedEngineId = engineId,
                selectedProviderId = chosenModel?.providerId,
                selectedModelId = chosenModel?.id,
                selectedEffort = nextEffort,
                selectedMode = nextMode,
            )
        }
        persistCurrentPrefs()

        val cur = _state.value
        val active = cur.activeSession
        val modelId = cur.selectedModelId
        if (!switchedDifferentEngine && active != null && active.engineId == engineId && modelId != null) {
            val rollback = PendingModelSwitch(
                providerId = snapshot.selectedProviderId,
                modelId = snapshot.selectedModelId ?: prevActive?.model,
                effort = snapshot.selectedEffort,
                mode = snapshot.selectedMode,
            )
            syncSessionModelToHub(
                active.id,
                cur.selectedProviderId,
                modelId,
                cur.selectedEffort,
                cur.selectedMode,
                kind = SessionSwitchKind.MODEL,
                rollback = rollback,
            )
        }
    }

    fun selectEffort(effort: ReasoningEffort) {
        val prevState = _state.value
        if (effort !in prevState.availableEfforts) return
        userManuallyPickedEffort = true
        _state.update { s ->
            val activeId = s.activeSessionId.takeIf { s.activeSession?.engineId == s.selectedEngineId }
            s.copy(
                selectedEffort = effort,
                sessions = if (activeId != null) {
                    s.sessions.map { item ->
                        if (item.id == activeId) item.copy(reasoningEffort = effort) else item
                    }
                } else {
                    s.sessions
                },
            )
        }
        persistCurrentPrefs()

        val cur = _state.value
        val active = cur.activeSession
        val modelId = cur.selectedModelId ?: active?.model
        if (active != null && active.engineId == cur.selectedEngineId && modelId != null) {
            val rollback = PendingModelSwitch(
                providerId = prevState.selectedProviderId,
                modelId = prevState.selectedModelId ?: prevState.activeSession?.model,
                effort = prevState.selectedEffort,
                mode = prevState.selectedMode,
            )
            syncSessionModelToHub(
                active.id,
                cur.selectedProviderId,
                modelId,
                effort,
                cur.selectedMode,
                kind = SessionSwitchKind.EFFORT,
                rollback = rollback,
            )
        }
    }

    fun toggleFavoriteModel(engineId: String, modelId: String, providerId: String? = null) {
        val cleanEngine = engineId.trim()
        val cleanModel = modelId.trim()
        if (cleanEngine.isEmpty() || cleanModel.isEmpty()) return
        val key = favoriteModelKey(cleanEngine, providerId, cleanModel)
        val legacyKey = "$cleanEngine:$cleanModel"
        _state.update { s ->
            val currentlyFav = key in s.favoriteModelKeys ||
                (!isExternalProviderId(providerId) && legacyKey in s.favoriteModelKeys)
            val cleaned = if (!isExternalProviderId(providerId)) {
                s.favoriteModelKeys - key - legacyKey
            } else {
                s.favoriteModelKeys - key
            }
            val next = if (currentlyFav) cleaned else (cleaned + key).distinct()
            s.copy(favoriteModelKeys = next)
        }
        persistCurrentPrefs()
    }

    fun togglePinSession(sessionId: String, hostId: String? = null) {
        val id = sessionId.trim()
        if (id.isEmpty()) return
        val resolvedHost = resolveHostIdForSession(id, hostId)
        _state.update { s ->
            val scopedKey = if (s.isMultiHostActive && !resolvedHost.isNullOrBlank()) {
                hostScopedKey(resolvedHost, id)
            } else {
                id
            }
            val alreadyPinned = s.isPinnedSession(id, resolvedHost)
            val next = if (alreadyPinned) {
                s.pinnedSessionIds.filterNot { it == scopedKey || it == id }
            } else {
                (listOf(scopedKey) + s.pinnedSessionIds).distinct()
            }
            s.copy(pinnedSessionIds = next)
        }
        persistCurrentPrefs()
    }

    private fun updateModeSelection(mode: SessionMode) {
        userManuallyPickedMode = true
        _state.update { s ->
            val activeId = s.activeSessionId.takeIf { s.activeSession?.engineId == s.selectedEngineId }
            s.copy(
                selectedMode = mode,
                sessions = if (activeId != null) {
                    s.sessions.map { item ->
                        if (item.id == activeId) item.copy(mode = mode) else item
                    }
                } else {
                    s.sessions
                },
            )
        }
        persistCurrentPrefs()
    }

    fun selectMode(mode: SessionMode) {
        val prevState = _state.value
        if (mode.codexOnly && mode !in prevState.availableModes) return
        updateModeSelection(mode)
        val cur = _state.value
        val active = cur.activeSession
        if (active != null && active.engineId == cur.selectedEngineId) {
            val rollback = PendingModelSwitch(
                providerId = prevState.selectedProviderId,
                modelId = prevState.selectedModelId ?: prevState.activeSession?.model,
                effort = prevState.selectedEffort,
                mode = prevState.selectedMode,
            )
            val modelId = cur.selectedModelId ?: active.model
            if (modelId != null) {
                syncSessionModelToHub(
                    active.id,
                    cur.selectedProviderId,
                    modelId,
                    cur.selectedEffort,
                    mode,
                    kind = SessionSwitchKind.MODE,
                    rollback = rollback,
                )
            } else {
                syncSessionModeToHub(active.id, mode, rollback = rollback)
            }
        }
    }

    fun clearProviderFeedback() {
        _state.value.effectiveActiveHostId?.let(hostServices::clearProviderFeedback)
    }

    fun refreshProviders(providerId: String? = null) {
        _state.value.effectiveActiveHostId?.let { hostServices.refreshProviders(it, providerId) }
    }

    fun probeProviderDraft(input: ProviderConfigInput) {
        _state.value.effectiveActiveHostId?.let { hostServices.probeProviderDraft(it, input) }
    }

    fun upsertProvider(input: ProviderConfigInput, onSuccess: () -> Unit = {}) {
        _state.value.effectiveActiveHostId?.let { hostServices.upsertProvider(it, input, onSuccess) }
    }

    fun removeProvider(providerId: String) {
        _state.value.effectiveActiveHostId?.let { hostServices.removeProvider(it, providerId) }
    }

    fun clearBrowserFeedback() {
        _state.value.effectiveActiveHostId?.let(hostServices::clearBrowserFeedback)
    }

    fun refreshBrowserProviders(forceRefresh: Boolean = true) {
        _state.value.effectiveActiveHostId?.let { hostServices.refreshBrowser(it, forceRefresh) }
    }

    fun selectBrowserProvider(enabled: Boolean, providerId: String? = null) {
        _state.value.effectiveActiveHostId?.let { hostServices.selectBrowser(it, enabled, providerId) }
    }

    fun upsertCustomBrowserProvider(input: BrowserCustomProviderInput, onSuccess: () -> Unit = {}) {
        _state.value.effectiveActiveHostId?.let { hostServices.upsertCustomBrowser(it, input, onSuccess) }
    }

    fun removeCustomBrowserProvider(providerId: String) {
        _state.value.effectiveActiveHostId?.let { hostServices.removeCustomBrowser(it, providerId) }
    }

    fun selectWorkspace(path: String) {
        val prevActive = _state.value.activeSession
        val resetDraft = if (prevActive != null && prevActive.cwd != path) null else _state.value.activeSessionId
        if (resetDraft == null) {
            mentionJob?.cancel()
            switchSubscriptionTo(null)
        }
        _state.update {
            it.copy(
                selectedWorkspacePath = path,
                selectedExtraWorkspaces = it.selectedExtraWorkspaces.filterNot { w -> w == path },
                currentBrowsePath = path,
                activeSessionId = resetDraft,
                dirEntries = emptyList(),
                openedFilePath = null,
                openedFileContent = null,
                mentionQuery = if (resetDraft == null) null else it.mentionQuery,
                workspaceFileSuggestions = if (resetDraft == null) emptyList() else it.workspaceFileSuggestions,
            )
        }
        persistCurrentPrefs()
        browseDirectory(path)
    }

    fun toggleExtraWorkspace(path: String) {
        _state.update { s ->
            if (path.isBlank() || path == s.selectedWorkspacePath) return@update s
            val next = if (s.selectedExtraWorkspaces.contains(path)) {
                s.selectedExtraWorkspaces - path
            } else {
                s.selectedExtraWorkspaces + path
            }
            s.copy(selectedExtraWorkspaces = next)
        }
    }

    fun setDraftUseWorktree(enabled: Boolean) {
        _state.update {
            it.copy(
                draftUseWorktree = enabled,
                draftWorktreeBranch = if (enabled) it.draftWorktreeBranch else "",
            )
        }
    }

    fun setDraftWorktreeBranch(branch: String) {
        _state.update { it.copy(draftWorktreeBranch = branch.take(72)) }
    }

    fun switchBrowseWorkspace(path: String) {
        if (path.isBlank()) return
        browseDirectory(path)
    }

    /**
     * Automatically selects the right directory-picking UX for the active Hub host:
     * - Desktop connected to the local machine Hub -> native OS folder chooser (Finder / file dialog)
     * - Remote / cloud Hub (Desktop over LAN / Tailscale / SSH tunnel / Relay, or iOS / Android) ->
     *   in-app host directory browser backed by Hub RPC (`host.browseDirs`).
     */
    fun openAddDirectoryFlow(selectAfterAdd: Boolean = false) {
        val cur = _state.value
        if (canPickLocalDirectory() && cur.isLocalHubHost) {
            val initialDir = cur.selectedWorkspacePath.takeIf { it.isNotBlank() }
                ?: cur.workspaces.firstOrNull()?.path
            _state.update { it.copy(workspaceActionError = null) }
            requestLocalDirectoryPick(initialPath = initialDir) { picked ->
                val clean = picked?.trim().orEmpty()
                if (clean.isNotEmpty()) {
                    addWorkspaceDirectory(clean, selectAfterAdd = selectAfterAdd)
                }
            }
        } else {
            openRemoteHostDirectoryBrowser(initialPath = null, selectAfterAdd = selectAfterAdd)
        }
    }

    fun openRemoteHostDirectoryBrowser(
        initialPath: String? = null,
        selectAfterAdd: Boolean = false,
    ) {
        _state.update {
            it.copy(
                hostDirBrowserOpen = true,
                hostDirBrowserSelectAfterAdd = selectAfterAdd,
                hostDirBrowserError = null,
                workspaceActionError = null,
            )
        }
        browseHostDirectories(initialPath)
    }

    fun closeHostDirectoryBrowser() {
        ++hostDirBrowseRequestToken
        hostDirBrowseJob?.cancel()
        hostDirBrowseJob = null
        _state.update {
            it.copy(
                hostDirBrowserOpen = false,
                hostDirBrowserLoading = false,
                hostDirBrowserWritableHostId = null,
                hostDirBrowserError = null,
            )
        }
    }

    fun browseHostDirectories(path: String? = null, hostId: String? = null) {
        val target = path?.trim()?.takeIf { it.isNotEmpty() }
        val targetTransport = transportForHost(hostId)
        val listingHostId = (hostId ?: _state.value.effectiveActiveHostId)?.takeIf { hostPool.transportFor(it) === targetTransport }
        requestHostDirectory(listingHostId) { targetTransport.browseHostDirectories(target) }
    }

    fun createHostDirectory(parentPath: String, name: String, onError: (String) -> Unit) {
        val current = _state.value
        if (!current.hostDirBrowserOpen || !current.canCreateHostDirectory || current.hostDirBrowserLoading ||
            current.workspaceActionBusy || current.hostDirBrowserPath != parentPath || name.isBlank()
        ) return
        val hostId = current.hostDirBrowserWritableHostId ?: return
        // Never fall back to a different active connection for a filesystem write.
        val targetTransport = hostPool.transportFor(hostId) ?: return onError("与这台主机的连接已断开，请重新连接后再试")
        requestHostDirectory(hostId, onError) { targetTransport.createHostDirectory(parentPath, name.trim()) }
    }

    private fun requestHostDirectory(
        hostId: String?,
        onCreateError: ((String) -> Unit)? = null,
        request: suspend () -> HostDirBrowseResult,
    ) {
        val token = ++hostDirBrowseRequestToken
        hostDirBrowseJob?.cancel()
        _state.update {
            it.copy(
                hostDirBrowserLoading = true,
                hostDirBrowserWritableHostId = if (onCreateError != null) it.hostDirBrowserWritableHostId else null,
                hostDirBrowserError = null,
            )
        }
        hostDirBrowseJob = scope.launch {
            try {
                val res = request()
                if (token != hostDirBrowseRequestToken) return@launch
                _state.update {
                    it.copy(
                        hostDirBrowserLoading = false,
                        hostDirBrowserPath = res.path,
                        hostDirBrowserWritableHostId = hostId.takeIf { res.canCreateDirectory },
                        hostDirBrowserParentPath = res.parentPath,
                        hostDirBrowserHomePath = res.homePath,
                        hostDirBrowserIsGitRepo = res.isGitRepo == true,
                        hostDirBrowserQuickPaths = res.quickPaths,
                        hostDirBrowserEntries = res.entries,
                        hostDirBrowserError = null,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (token != hostDirBrowseRequestToken) return@launch
                val message = workspaceManageErrorText(t)
                _state.update {
                    it.copy(
                        hostDirBrowserLoading = false,
                        hostDirBrowserError = if (onCreateError == null) message else null,
                    )
                }
                onCreateError?.invoke(message)
            }
        }
    }

    fun addWorkspaceDirectory(path: String, selectAfterAdd: Boolean = false) {
        val clean = path.trim()
        if (clean.isEmpty() || _state.value.workspaceActionBusy) return
        _state.update {
            it.copy(
                workspaceActionBusy = true,
                workspaceActionError = null,
                workspaceActionNotice = null,
                hostDirBrowserError = null,
            )
        }
        scope.launch {
            try {
                val res = rpc.addWorkspace(clean)
                val added = res.workspace
                val shouldSelect = selectAfterAdd && _state.value.activeSessionId == null
                val uncollapsedKey = normalizeProjectPath(added.path)
                _state.update { s ->
                    val nextSelected = if (shouldSelect || s.selectedWorkspacePath.isBlank()) {
                        added.path
                    } else {
                        s.selectedWorkspacePath
                    }
                    val activeId = s.topLevelWorkspaceHostId ?: s.effectiveActiveHostId
                    val nextConnected = activeId?.let { id ->
                        s.connectedHosts[id]?.let { host ->
                            s.connectedHosts + (id to host.copy(workspaces = res.workspaces, lastActivityAtMs = epochMillis()))
                        }
                    } ?: s.connectedHosts
                    val uncollapsedKeys = buildSet {
                        add(uncollapsedKey)
                        if (!activeId.isNullOrBlank()) {
                            add(multiHostProjectGroupKey(activeId, uncollapsedKey))
                            add(hostSectionCollapseKey(activeId))
                        }
                    }
                    s.copy(
                        connectedHosts = nextConnected,
                        workspaces = res.workspaces,
                        selectedWorkspacePath = nextSelected,
                        currentBrowsePath = if (shouldSelect) added.path else s.currentBrowsePath,
                        collapsedProjectGroupKeys = s.collapsedProjectGroupKeys - uncollapsedKeys,
                        hostDirBrowserOpen = false,
                        hostDirBrowserLoading = false,
                        hostDirBrowserError = null,
                        workspaceActionBusy = false,
                        workspaceActionError = null,
                        workspaceActionNotice = "已添加项目目录「${added.name}」",
                    )
                }
                if (shouldSelect) {
                    persistCurrentPrefs()
                    browseDirectory(added.path)
                }
                scheduleClearWorkspaceNotice()
            } catch (ce: CancellationException) {
                _state.update { it.copy(workspaceActionBusy = false) }
                throw ce
            } catch (t: Throwable) {
                val msg = workspaceManageErrorText(t)
                _state.update {
                    it.copy(
                        workspaceActionBusy = false,
                        workspaceActionError = msg,
                        hostDirBrowserError = if (it.hostDirBrowserOpen) msg else it.hostDirBrowserError,
                    )
                }
            }
        }
    }

    fun removeWorkspaceDirectory(path: String) {
        val clean = path.trim()
        if (clean.isEmpty() || _state.value.workspaceActionBusy) return
        val removedName = _state.value.workspaces.firstOrNull { it.path == clean }?.name
            ?: clean.trimEnd('/').substringAfterLast('/').ifBlank { clean }
        _state.update {
            it.copy(
                workspaceActionBusy = true,
                workspaceActionError = null,
                workspaceActionNotice = null,
            )
        }
        scope.launch {
            try {
                val updatedWorkspaces = rpc.removeWorkspace(clean)
                _state.update { s ->
                    val nextSelected = if (s.selectedWorkspacePath == clean && s.activeSessionId == null) {
                        updatedWorkspaces.firstOrNull()?.path.orEmpty()
                    } else {
                        s.selectedWorkspacePath
                    }
                    val activeId = s.topLevelWorkspaceHostId ?: s.effectiveActiveHostId
                    val nextConnected = activeId?.let { id ->
                        s.connectedHosts[id]?.let { host ->
                            s.connectedHosts + (id to host.copy(workspaces = updatedWorkspaces, lastActivityAtMs = epochMillis()))
                        }
                    } ?: s.connectedHosts
                    s.copy(
                        connectedHosts = nextConnected,
                        workspaces = updatedWorkspaces,
                        selectedWorkspacePath = nextSelected,
                        selectedExtraWorkspaces = s.selectedExtraWorkspaces.filterNot { it == clean },
                        workspaceActionBusy = false,
                        workspaceActionError = null,
                        workspaceActionNotice = "已移除项目目录「$removedName」",
                    )
                }
                persistCurrentPrefs()
                scheduleClearWorkspaceNotice()
            } catch (ce: CancellationException) {
                _state.update { it.copy(workspaceActionBusy = false) }
                throw ce
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        workspaceActionBusy = false,
                        workspaceActionError = workspaceManageErrorText(t),
                    )
                }
            }
        }
    }

    fun clearWorkspaceActionFeedback() {
        workspaceNoticeAutoClearJob?.cancel()
        workspaceNoticeAutoClearJob = null
        _state.update {
            it.copy(
                workspaceActionError = null,
                workspaceActionNotice = null,
            )
        }
    }

    private fun scheduleClearWorkspaceNotice() {
        workspaceNoticeAutoClearJob?.cancel()
        workspaceNoticeAutoClearJob = scope.launch {
            delay(3_200L)
            _state.update { it.copy(workspaceActionNotice = null) }
        }
    }

    fun startNewDraftInWorkspace(path: String, hostId: String? = null) {
        startNewDraftSession(hostId = hostId)
        _state.update {
            it.copy(
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                selectedWorkspacePath = path,
                selectedExtraWorkspaces = emptyList(),
                currentBrowsePath = path,
                dirEntries = emptyList(),
                openedFilePath = null,
                openedFileContent = null,
            )
        }
        persistCurrentPrefs()
        browseDirectory(path)
    }

    fun selectSession(sessionId: String, hostId: String? = null) {
        selectSessionInternal(sessionId = sessionId, hostId = hostId, recordHistory = true)
    }

    fun selectAdjacentSession(delta: Int): Boolean {
        val visible = _state.value.unifiedVisibleSidebarSessions
        if (visible.isEmpty() || delta == 0) return false
        val currentId = _state.value.activeSessionId
        val currentHost = _state.value.effectiveActiveHostId
        val curIdx = if (currentId != null) {
            visible.indexOfFirst {
                it.session.id == currentId && (currentHost.isNullOrBlank() || it.hostId.isBlank() || it.hostId == currentHost)
            }
        } else {
            -1
        }
        val targetIdx = if (curIdx < 0) {
            if (delta > 0) 0 else visible.lastIndex
        } else {
            (curIdx + delta).coerceIn(0, visible.lastIndex)
        }
        val target = visible[targetIdx]
        if (target.session.id == currentId && (currentHost.isNullOrBlank() || target.hostId == currentHost)) {
            return false
        }
        selectSessionInternal(
            sessionId = target.session.id,
            hostId = target.hostId.takeIf { it.isNotBlank() },
            recordHistory = true,
        )
        return true
    }

    fun selectSessionByIndex(zeroBasedIndex: Int): Boolean {
        val target = _state.value.unifiedVisibleSidebarSessions.getOrNull(zeroBasedIndex) ?: return false
        val currentHost = _state.value.effectiveActiveHostId
        if (target.session.id == _state.value.activeSessionId &&
            (currentHost.isNullOrBlank() || target.hostId.isBlank() || target.hostId == currentHost)
        ) {
            return false
        }
        selectSessionInternal(
            sessionId = target.session.id,
            hostId = target.hostId.takeIf { it.isNotBlank() },
            recordHistory = true,
        )
        return true
    }

    private fun findNavigableSessionHistoryIndex(
        delta: Int,
        hosts: Map<String, HostConnectionState>,
        currentHostId: String?,
        currentSessionId: String?,
    ): Int? {
        if (delta == 0 || sessionNavHistory.isEmpty()) return null
        fun existsInWorkspace(key: HostSessionKey): Boolean {
            if (hosts.isNotEmpty()) {
                val hostSessions = hosts[key.hubId]?.sessions
                if (hostSessions != null && hostSessions.any { it.id == key.sessionId }) return true
                if (key.hubId == currentHostId && _state.value.sessions.any { it.id == key.sessionId }) return true
                return false
            }
            return _state.value.sessions.any { it.id == key.sessionId }
        }
        var idx = if (currentSessionId == null && delta < 0 && sessionNavIndex in sessionNavHistory.indices) {
            sessionNavIndex
        } else {
            sessionNavIndex + delta
        }
        while (idx in sessionNavHistory.indices) {
            val candidate = sessionNavHistory[idx]
            val sameAsCurrent = candidate.sessionId == currentSessionId &&
                (currentHostId.isNullOrBlank() || candidate.hubId.isBlank() || candidate.hubId == currentHostId)
            if (existsInWorkspace(candidate) && !sameAsCurrent) {
                return idx
            }
            idx += if (delta > 0) 1 else -1
        }
        return null
    }

    fun navigateSessionHistory(delta: Int): Boolean {
        val current = _state.value
        val targetIdx = findNavigableSessionHistoryIndex(
            delta = delta,
            hosts = current.connectedHosts,
            currentHostId = current.effectiveActiveHostId,
            currentSessionId = current.activeSessionId,
        ) ?: return false
        sessionNavIndex = targetIdx
        val target = sessionNavHistory[targetIdx]
        selectSessionInternal(
            sessionId = target.sessionId,
            hostId = target.hubId.takeIf { it.isNotBlank() },
            recordHistory = false,
        )
        return true
    }

    private fun recordSessionVisit(hostId: String, sessionId: String) {
        val key = HostSessionKey(hostId, sessionId)
        if (sessionNavIndex in sessionNavHistory.indices && sessionNavHistory[sessionNavIndex] == key) {
            return
        }
        while (sessionNavHistory.size > sessionNavIndex + 1) {
            sessionNavHistory.removeAt(sessionNavHistory.lastIndex)
        }
        sessionNavHistory.add(key)
        if (sessionNavHistory.size > 40) {
            sessionNavHistory.removeAt(0)
        }
        sessionNavIndex = sessionNavHistory.lastIndex
    }

    private fun selectSessionInternal(
        sessionId: String,
        hostId: String? = null,
        recordHistory: Boolean,
    ) {
        val resolvedHostId = resolveHostIdForSession(sessionId, hostId)
        val prevHostId = _state.value.effectiveActiveHostId
        val switchingHost = !resolvedHostId.isNullOrBlank() &&
            !prevHostId.isNullOrBlank() &&
            resolvedHostId != prevHostId &&
            resolvedHostId in _state.value.connectedHosts

        logRuntimeEvent(
            "SESSION",
            "selectSession sid=$sessionId host=${resolvedHostId ?: "active"} prev=${_state.value.activeSessionId ?: "none"} prevHost=${prevHostId ?: "none"}",
        )
        if (recordHistory) {
            recordSessionVisit(resolvedHostId.orEmpty(), sessionId)
        }
        userManuallyPickedModel = false
        userManuallyPickedEffort = false
        userManuallyPickedMode = false
        mentionJob?.cancel()

        if (switchingHost) {
            activateHostContext(targetHubId = resolvedHostId, targetSessionId = sessionId)
        } else {
            switchSubscriptionTo(sessionId, nextHostId = resolvedHostId)
        }

        val effectiveHub = resolvedHostId ?: currentEffectiveHubId()
        val catchUpKey = HostSessionKey(effectiveHub, sessionId)
        flushPendingDeltasFor(effectiveHub, sessionId)
        val preAcquiredCatchUpToken = beginCatchUp(catchUpKey)
        val meta = _state.value.sessions.firstOrNull { it.id == sessionId }
        var uncollapsedGroup = false
        var clearedUnread = false
        _state.update { s ->
            val targetEngineId = meta?.engineId ?: s.selectedEngineId
            val eng = s.engines.firstOrNull { it.id == targetEngineId }
            val resolvedMode = (meta?.mode ?: eng?.defaultMode ?: s.selectedMode.asDefaultMode).forEngine(eng)
            val resolvedEffort = meta?.reasoningEffort ?: eng?.defaultEffort ?: s.selectedEffort
            val resolvedModel = meta?.model ?: eng?.defaultModel ?: s.selectedModelId
            val resolvedProvider = meta?.providerId
                ?: eng?.models?.firstOrNull {
                    !isExternalProviderId(it.providerId) && it.id == resolvedModel
                }?.providerId
                ?: eng?.models?.firstOrNull { it.id == resolvedModel }?.providerId
                ?: s.selectedProviderId
            val cached = cachedTranscriptFor(effectiveHub, sessionId, s)
            val alreadyCached = cached?.let { t -> t.lastSeq >= 0 || t.items.isNotEmpty() } == true
            val nextCollapsed = if (s.collapsedProjectGroupKeys.isNotEmpty()) {
                val keysToRemove = buildSet {
                    if (meta != null) {
                        val roots = collectKnownProjectRoots(s.sessions, s.workspaces)
                        val rawGroupKey = resolveSessionProjectGroupKey(meta, roots)
                        val multiHostKey = multiHostProjectGroupKey(effectiveHub, rawGroupKey)
                        if (rawGroupKey in s.collapsedProjectGroupKeys) add(rawGroupKey)
                        if (multiHostKey in s.collapsedProjectGroupKeys) add(multiHostKey)
                    }
                    if (!effectiveHub.isNullOrBlank()) {
                        val hostKey = hostSectionCollapseKey(effectiveHub)
                        if (hostKey in s.collapsedProjectGroupKeys) add(hostKey)
                    }
                }
                if (keysToRemove.isNotEmpty()) {
                    uncollapsedGroup = true
                    s.collapsedProjectGroupKeys - keysToRemove
                } else {
                    s.collapsedProjectGroupKeys
                }
            } else {
                s.collapsedProjectGroupKeys
            }
            val nextPinnedCollapsed = if (s.pinnedSectionCollapsed && s.isPinnedSession(sessionId, resolvedHostId)) {
                false
            } else {
                s.pinnedSectionCollapsed
            }
            val nextOnlyRunning = if (
                s.drawerOnlyRunning &&
                meta != null &&
                meta.state != SessionState.RUNNING &&
                meta.state != SessionState.WAITING_PERMISSION
            ) {
                false
            } else {
                s.drawerOnlyRunning
            }
            val unreadKeysToClear = matchingTrackingKeys(resolvedHostId ?: s.effectiveActiveHostId, sessionId, s)
            val nextUnread = s.unreadSessionKeys - unreadKeysToClear
            if (nextUnread.size != s.unreadSessionKeys.size) {
                clearedUnread = true
            }
            val updated = s.copy(
                activeSessionId = sessionId,
                activeSessionHostId = resolvedHostId ?: s.effectiveActiveHostId,
                canNavigateSessionHistoryBack = findNavigableSessionHistoryIndex(-1, s.connectedHosts, resolvedHostId ?: s.effectiveActiveHostId, sessionId) != null,
                canNavigateSessionHistoryForward = findNavigableSessionHistoryIndex(+1, s.connectedHosts, resolvedHostId ?: s.effectiveActiveHostId, sessionId) != null,
                collapsedProjectGroupKeys = nextCollapsed,
                pinnedSectionCollapsed = nextPinnedCollapsed,
                drawerOnlyRunning = nextOnlyRunning,
                unreadSessionKeys = nextUnread,
                loadingSessionId = if (alreadyCached) null else sessionId,
                checkpoints = emptyList(),
                activeSessionUsage = null,
                activeSessionArtifacts = emptyList(),
                openedArtifact = null,
                artifactError = null,
                openedDiffContent = null,
                openedDiffTitle = null,
                checkpointNotice = null,
                submittingApprovalRequestId = null,
                approvalErrorText = null,
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                turnRecoveryBanner = s.turnRecoveryBanner?.takeIf { it.sessionId == sessionId },
                retryingTurn = false,
                highlightedSeq = if (s.activeSessionId == sessionId && !switchingHost) s.highlightedSeq else null,
                highlightedQuery = if (s.activeSessionId == sessionId && !switchingHost) s.highlightedQuery else null,
                selectedEngineId = targetEngineId,
                selectedProviderId = resolvedProvider,
                selectedModelId = resolvedModel,
                selectedEffort = resolvedEffort,
                selectedMode = resolvedMode,
                selectedWorkspacePath = meta?.cwd ?: s.selectedWorkspacePath,
                currentBrowsePath = meta?.cwd ?: s.currentBrowsePath,
                currentDiffWorkspacePath = meta?.cwd ?: s.selectedWorkspacePath,
            )
            if (updated.drawerOnlyUnread && updated.totalUnreadCount == 0) {
                updated.copy(drawerOnlyUnread = false)
            } else {
                updated
            }
        }
        if (uncollapsedGroup || clearedUnread) {
            persistCurrentPrefs()
        }
        val targetTransport = transportForHost(resolvedHostId)
        scope.launch {
            try {
                subscribeAndCatchUp(
                    sessionId = sessionId,
                    targetHostId = resolvedHostId,
                    preAcquiredCatchUpToken = preAcquiredCatchUpToken,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Keep UI responsive even if initial subscribe fails transiently
            } finally {
                _state.update { s ->
                    if (s.loadingSessionId == sessionId) s.copy(loadingSessionId = null) else s
                }
            }
            if (isHostOwner(resolvedHostId)) {
                runCatching {
                    val ckpts = targetTransport.listCheckpoints(sessionId)
                    _state.update { s ->
                        if (s.activeSessionId == sessionId && s.effectiveActiveHostId == resolvedHostId) {
                            s.copy(checkpoints = ckpts)
                        } else {
                            s
                        }
                    }
                }
            }
            runCatching {
                val usage = targetTransport.fetchSessionUsage(sessionId)
                _state.update { s ->
                    if (s.activeSessionId == sessionId && s.effectiveActiveHostId == resolvedHostId) {
                        s.copy(activeSessionUsage = usage)
                    } else {
                        s
                    }
                }
            }
            refreshSessionArtifacts(sessionId, silent = true)
        }
    }

    fun loadOlderHistory(sessionId: String = _state.value.activeSessionId ?: "") {
        if (sessionId.isEmpty()) return
        val activeHubId = currentEffectiveHubId()
        val targetTransport = transportForHost(activeHubId)
        val cur = cachedTranscriptFor(activeHubId, sessionId) ?: return
        val beforeSeq = cur.earliestSeq ?: return
        if (!cur.hasMoreBefore || cur.loadingOlder || beforeSeq <= 0) return

        _state.update { s ->
            val t = cachedTranscriptFor(activeHubId, sessionId, s) ?: return@update s
            s.copy(transcripts = storeTranscriptWithLru(activeHubId, sessionId, t.copy(loadingOlder = true), s))
        }

        scope.launch {
            try {
                val snap = targetTransport.subscribeSession(
                    sessionId = sessionId,
                    afterSeq = -1,
                    beforeSeq = beforeSeq,
                    limit = 220,
                )
                val olderReduced = reduceTranscriptBatch(SessionTranscript(), snap.events)
                _state.update { s ->
                    val latest = cachedTranscriptFor(activeHubId, sessionId, s) ?: SessionTranscript()
                    val mergedItems = mergePrependedOlderItems(olderReduced.items, latest.items)
                    val newEarliest = snap.earliestSeq
                        ?: snap.events.firstOrNull()?.seq
                        ?: latest.earliestSeq
                    val merged = latest.copy(
                        earliestSeq = newEarliest,
                        hasMoreBefore = snap.hasMoreBefore == true && snap.events.isNotEmpty(),
                        loadingOlder = false,
                        items = mergedItems,
                    )
                    s.copy(transcripts = storeTranscriptWithLru(activeHubId, sessionId, merged, s))
                }
            } catch (ce: CancellationException) {
                _state.update { s ->
                    val latest = cachedTranscriptFor(activeHubId, sessionId, s) ?: return@update s
                    s.copy(transcripts = storeTranscriptWithLru(activeHubId, sessionId, latest.copy(loadingOlder = false), s))
                }
                throw ce
            } catch (_: Throwable) {
                _state.update { s ->
                    val latest = cachedTranscriptFor(activeHubId, sessionId, s) ?: return@update s
                    s.copy(transcripts = storeTranscriptWithLru(activeHubId, sessionId, latest.copy(loadingOlder = false), s))
                }
            }
        }
    }

    fun handleSessionDeepLink(sessionId: String?, hubId: String? = null) {
        val cleanSid = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanHubId = hubId?.trim()?.takeIf { it.isNotEmpty() }
        val cur = _state.value

        if (cur.hasEnteredWorkspace && (cleanHubId == null || cleanHubId == cur.hub?.id)) {
            if (cleanSid != null) {
                scope.launch {
                    if (cur.sessions.none { it.id == cleanSid }) {
                        runCatching {
                            val fresh = rpc.listSessions()
                            _state.update { it.copy(sessions = fresh) }
                        }
                    }
                    selectSession(cleanSid)
                }
            }
            return
        }

        if (cur.hasEnteredWorkspace && cleanHubId != null) {
            val bgHost = cur.connectedHosts[cleanHubId]
            val bgTransport = hostPool.transportFor(cleanHubId)
            if (bgHost != null && bgHost.phase == HostConnectionPhase.CONNECTED && bgTransport != null) {
                if (cleanSid != null) {
                    scope.launch {
                        if (bgHost.sessions.none { it.id == cleanSid }) {
                            val fresh = try {
                                bgTransport.listSessions()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (fresh != null) {
                                _state.update { s ->
                                    val existing = s.connectedHosts[cleanHubId] ?: return@update s
                                    s.copy(connectedHosts = s.connectedHosts + (cleanHubId to existing.copy(sessions = fresh)))
                                }
                            }
                        }
                        selectSession(cleanSid, hostId = cleanHubId)
                    }
                } else {
                    activateHostContext(cleanHubId)
                }
                return
            }
        }

        pendingDeepLinkSessionId = cleanSid
        if (cleanHubId != null && loadPairedHosts().any { it.hubId == cleanHubId }) {
            switchPairedHost(cleanHubId)
        } else if (!cur.hasEnteredWorkspace) {
            bootstrapOrConnect()
        }
    }

    // -----------------------------------------------------------------------
    // Notification Center v2 (client native OS notifications + Hub multi-channel push)
    // -----------------------------------------------------------------------

    private fun notificationLink(hubId: String, sessionId: String?): String = buildString {
        append("lework://session?hubId=")
        append(hubId.encodeURLParameter())
        if (!sessionId.isNullOrBlank()) {
            append("&id=")
            append(sessionId.encodeURLParameter())
        }
    }

    private suspend fun handleIncomingNotificationAlert(alert: NotificationAlert) {
        if (!rememberHandledAlertId(alert.hubId, alert.id)) return

        val cur = _state.value
        val nc = cur.notificationCenter
        val isTest = alert.kind == NotificationAlertKind.TEST
        if (!isTest) {
            if (!nc.localEnabled || !nc.localSupported) {
                logRuntimeEvent("NOTIFY", "skip local delivery kind=${alert.kind} enabled=${nc.localEnabled}")
                return
            }
            val isForeground = observeAppForeground().value
            val sameHost = alert.hubId.isBlank() || alert.hubId == cur.hub?.id
            val viewingSameSession =
                isForeground && sameHost && !alert.sessionId.isNullOrBlank() && cur.activeSessionId == alert.sessionId
            if (viewingSameSession) {
                logRuntimeEvent("NOTIFY", "suppress alert=${alert.id} (actively viewing session=${alert.sessionId})")
                return
            }
            if (isForeground && !nc.notifyWhenFocusedOtherSession) {
                logRuntimeEvent("NOTIFY", "suppress alert=${alert.id} (app foreground & notifyOtherSession=false)")
                return
            }
        } else if (!nc.localSupported) {
            return
        }

        val subtitle = alert.sessionTitle
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !alert.title.contains(it) }
            ?: alert.hubName.trim().takeIf { it.isNotEmpty() && !alert.title.contains(it) }

        val res = deliverLocalNotification(
            LocalNotificationRequest(
                id = "${alert.hubId}:${alert.id}",
                title = alert.title,
                body = alert.body,
                subtitle = subtitle,
                deepLink = notificationLink(alert.hubId, alert.sessionId),
                urgent = alert.urgency == NotificationUrgency.HIGH,
            ),
        )
        logRuntimeEvent(
            "NOTIFY",
            "local delivery id=${alert.id} kind=${alert.kind} ok=${res.delivered} detail=${res.detail ?: res.error.orEmpty()}",
        )
    }

    private fun rememberHandledAlertId(hubId: String, alertId: String): Boolean {
        if (alertId.isBlank()) return false
        val key = hubId to alertId
        while (true) {
            val previous = handledAlertIds.value
            if (key in previous) return false
            if (handledAlertIds.compareAndSet(previous, previous.takeLast(255) + key)) return true
        }
    }

    fun refreshLocalNotificationPermission() {
        scope.launch {
            val perm = try {
                queryLocalNotificationPermission()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                LocalNotificationPermission.UNSUPPORTED
            }
            _state.update { s ->
                s.copy(
                    notificationCenter = s.notificationCenter.copy(
                        localSupported = canDeliverLocalNotifications(),
                        localChannelLabel = localNotificationChannelLabel(),
                        localPermission = perm,
                    ),
                )
            }
        }
    }

    fun requestLocalNotificationAccess() {
        scope.launch {
            val perm = try {
                requestLocalNotificationPermission()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                LocalNotificationPermission.DENIED
            }
            _state.update { s ->
                val msg = when (perm) {
                    LocalNotificationPermission.GRANTED -> "${s.notificationCenter.localChannelLabel}权限已开启"
                    LocalNotificationPermission.DENIED -> "系统通知权限未开启，请在系统设置中允许 Lework 发送通知"
                    else -> null
                }
                s.copy(
                    notificationCenter = s.notificationCenter.copy(
                        localPermission = perm,
                        noticeText = if (perm == LocalNotificationPermission.GRANTED) msg else null,
                        errorText = if (perm == LocalNotificationPermission.DENIED) msg else null,
                    ),
                )
            }
        }
    }

    fun setLocalNotificationsEnabled(enabled: Boolean) {
        _state.update { s ->
            s.copy(
                notificationCenter = s.notificationCenter.copy(
                    localEnabled = enabled,
                    noticeText = null,
                    errorText = null,
                ),
            )
        }
        persistCurrentPrefs()
        if (enabled && _state.value.notificationCenter.localPermission == LocalNotificationPermission.NOT_DETERMINED) {
            requestLocalNotificationAccess()
        }
    }

    fun setNotifyWhenFocusedOtherSession(enabled: Boolean) {
        _state.update { s ->
            s.copy(
                notificationCenter = s.notificationCenter.copy(
                    notifyWhenFocusedOtherSession = enabled,
                ),
            )
        }
        persistCurrentPrefs()
    }

    fun sendLocalNotificationTest() {
        if (_state.value.notificationCenter.testingTargetId != null) return
        scope.launch {
            _state.update { s ->
                s.copy(
                    notificationCenter = s.notificationCenter.copy(
                        testingTargetId = "local_device",
                        noticeText = null,
                        errorText = null,
                    ),
                )
            }
            try {
                var perm = queryLocalNotificationPermission()
                if (perm == LocalNotificationPermission.NOT_DETERMINED) {
                    perm = requestLocalNotificationPermission()
                }
                val hub = _state.value.hub
                val hostLabel = _state.value.activeHostDisplayName
                val activeSid = _state.value.activeSessionId
                val deepLink = hub?.let { notificationLink(it.id, activeSid) } ?: "lework://session"
                if (perm != LocalNotificationPermission.GRANTED) {
                    _state.update { s ->
                        s.copy(notificationCenter = s.notificationCenter.copy(
                            localPermission = perm,
                            testingTargetId = null,
                            errorText = "请先在系统设置中允许 Lework 发送通知",
                        ))
                    }
                    return@launch
                }
                val res = deliverLocalNotification(
                    LocalNotificationRequest(
                        id = "local_test_${epochMillis()}",
                        title = "Lework 通知测试 · $hostLabel",
                        subtitle = localNotificationChannelLabel(),
                        body = "本机系统通知已就绪。后台任务完成或需要审批时将自动提醒，点击可直接返回会话。",
                        deepLink = deepLink,
                        urgent = false,
                    ),
                )
                _state.update { s ->
                    s.copy(
                        notificationCenter = s.notificationCenter.copy(
                            localPermission = perm,
                            testingTargetId = null,
                            noticeText = if (res.delivered) (res.detail ?: "已发送本机测试通知") else null,
                            errorText = if (!res.delivered) (res.error ?: "本机测试通知发送失败") else null,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Throwable) {
                _state.update { s ->
                    s.copy(
                        notificationCenter = s.notificationCenter.copy(
                            testingTargetId = null,
                            errorText = e.message ?: "本机测试通知发送失败",
                        ),
                    )
                }
            }
        }
    }

    private fun NotificationCenterUiState.forHost(role: ViewerRole?, capabilities: Collection<String>) =
        NotificationCenterUiState(
            localSupported = localSupported,
            localChannelLabel = localChannelLabel,
            localPermission = localPermission,
            localEnabled = localEnabled,
            notifyWhenFocusedOtherSession = notifyWhenFocusedOtherSession,
            hubSupported = role == ViewerRole.OWNER && "notifications.v2" in capabilities,
            needsIosPushSetup = !isDesktopPlatform() &&
                !platformName().startsWith("Android") &&
                (role == ViewerRole.OWNER || "client.attention.v1" in capabilities) &&
                capabilities.none { it.startsWith("client.apns.") },
        )

    private data class NotificationResult(
        val snapshot: NotificationConfigSnapshot,
        val notice: String? = null,
        val error: String? = null,
    )

    // Capture the connection before launching. A host switch must never redirect a write or
    // let a late response from the previous host replace the new host's channel list.
    private fun requestNotificationConfig(
        failure: String,
        refresh: Boolean = false,
        testTarget: String? = null,
        onSuccess: () -> Unit = {},
        request: suspend HubTransport.() -> NotificationResult,
    ) {
        val initial = _state.value
        val hubId = initial.hub?.id ?: return
        if (initial.connectionStatus != ConnectionStatus.CONNECTED || initial.viewerRole != ViewerRole.OWNER) return
        val transport = hostPool.transportFor(hubId) ?: return
        val current = initial.notificationCenter
        if (!current.hubSupported || current.loading || current.saving || current.testingTargetId != null) return
        val operation = Any()
        val pending = current.copy(
            loading = refresh,
            saving = !refresh && testTarget == null,
            testingTargetId = testTarget,
            noticeText = null,
            errorText = null,
            pendingOperation = operation,
        )
        _state.update { s ->
            if (s.hub?.id != hubId || s.viewerRole != initial.viewerRole || s.notificationCenter != current) s
            else s.copy(notificationCenter = pending)
        }
        if (_state.value.notificationCenter.pendingOperation !== operation) return
        scope.launch {
            var result: NotificationResult? = null
            var unsupported = false
            var error: String? = null
            try {
                if (_state.value.notificationCenter.pendingOperation !== operation) return@launch
                result = transport.request()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RpcCallException) {
                unsupported = e.code == ErrorCode.METHOD_NOT_FOUND
                error = if (unsupported) {
                    "当前 Lework Hub 主机暂不支持通知设置，升级主机后即可配置推送通道。"
                } else {
                    e.message.ifBlank { failure }
                }
            } catch (e: Throwable) {
                error = e.message ?: failure
            }
            var applied = false
            _state.update { s ->
                val nc = s.notificationCenter
                applied = nc.pendingOperation === operation && s.hub?.id == hubId && s.viewerRole == ViewerRole.OWNER
                if (!applied) return@update s
                s.copy(
                    notificationCenter = nc.copy(
                        pendingOperation = null,
                        loading = false,
                        saving = false,
                        testingTargetId = null,
                        hubSupported = !unsupported,
                        snapshot = if (unsupported) null else result?.snapshot ?: nc.snapshot,
                        noticeText = result?.notice,
                        errorText = error ?: result?.error,
                    ),
                )
            }
            if (applied && result != null && result.error == null) onSuccess()
        }
    }

    fun refreshNotificationConfig() {
        refreshLocalNotificationPermission()
        requestNotificationConfig("读取主机推送配置失败", refresh = true) {
            NotificationResult(fetchNotificationConfig())
        }
    }

    fun updateHubNotificationSettings(patch: NotificationSettingsPatch) {
        requestNotificationConfig("保存主机推送设置失败") {
            NotificationResult(updateNotificationSettings(patch), "推送规则已保存并即时生效")
        }
    }

    fun upsertHubNotificationChannel(input: NotificationChannelInput, onSuccess: () -> Unit = {}) {
        requestNotificationConfig("保存推送通道失败", onSuccess = onSuccess) {
            val res = upsertNotificationChannel(input)
            NotificationResult(res.snapshot, "已保存推送通道「${res.channel.name}」并即时生效")
        }
    }

    fun removeHubNotificationChannel(channelId: String) {
        requestNotificationConfig("移除推送通道失败") {
            NotificationResult(removeNotificationChannel(channelId), "已移除推送通道")
        }
    }

    fun testHubNotification(channelId: String? = null, includeClientPush: Boolean? = null) {
        requestNotificationConfig("发送测试推送失败", testTarget = channelId ?: "hub_all") {
            val res = sendNotificationTest(channelId, includeClientPush)
            if (res.ok) {
                val detail = res.results.firstOrNull { it.ok }?.detail
                NotificationResult(res.snapshot, detail ?: "测试推送已送达（${res.deliveredCount}/${res.results.size}）")
            } else {
                val message = res.results.firstOrNull { !it.ok }?.error
                NotificationResult(res.snapshot, error = message ?: "未找到可用的推送目标或推送发送失败")
            }
        }
    }

    fun clearNotificationFeedback() {
        _state.update { s ->
            s.copy(
                notificationCenter = s.notificationCenter.copy(
                    noticeText = null,
                    errorText = null,
                ),
            )
        }
    }

    fun dismissSigningExpiryReminder() {
        _state.update { it.copy(signingExpiryDismissed = true) }
    }

    fun updateSessionDraft(
        text: String,
        cursorIndex: Int = text.length,
        updateMentions: Boolean = true,
        expectedDraftKey: String? = null,
    ) {
        var applied = false
        _state.update { s ->
            val key = s.activeDraftKey
            if (expectedDraftKey != null && expectedDraftKey != key) {
                return@update s
            }
            applied = true
            val nextDrafts = if (text.isEmpty()) {
                s.sessionDrafts - s.draftKeysFor(s.activeSessionId, s.effectiveActiveHostId)
            } else {
                s.sessionDrafts + (key to text)
            }
            if (nextDrafts == s.sessionDrafts) s else s.copy(sessionDrafts = nextDrafts)
        }
        if (applied && updateMentions) {
            updateComposerTextForMentions(text, cursorIndex)
        }
    }

    fun clearSessionDraft(
        sessionId: String? = _state.value.activeSessionId,
        hostId: String? = _state.value.effectiveActiveHostId,
    ) {
        _state.update { s ->
            val keysToRemove = s.draftKeysFor(sessionId, hostId)
            s.copy(
                sessionDrafts = s.sessionDrafts - keysToRemove,
                sessionAttachedImages = s.sessionAttachedImages - keysToRemove,
                sessionAttachedFiles = s.sessionAttachedFiles - keysToRemove,
            )
        }
    }

    fun updateComposerTextForMentions(nextText: String, cursorIndex: Int = nextText.length) {
        val query = extractMentionQueryAtCursor(nextText, cursorIndex)
        if (query == null) {
            mentionJob?.cancel()
            if (_state.value.mentionQuery != null || _state.value.workspaceFileSuggestions.isNotEmpty()) {
                _state.update { it.copy(mentionQuery = null, workspaceFileSuggestions = emptyList()) }
            }
            return
        }
        val wsPath = _state.value.activeWorkspaces.firstOrNull()
            ?: _state.value.selectedWorkspacePath.takeIf { it.isNotBlank() }
            ?: _state.value.workspaces.firstOrNull()?.path
        if (wsPath.isNullOrBlank()) {
            _state.update { it.copy(mentionQuery = null, workspaceFileSuggestions = emptyList()) }
            return
        }
        _state.update { it.copy(mentionQuery = query) }
        mentionJob?.cancel()
        mentionJob = scope.launch {
            delay(100L)
            val files = runCatching {
                rpc.searchWorkspaceFiles(path = wsPath, query = query, limit = 10).files
            }.getOrDefault(emptyList())
            if (_state.value.mentionQuery == query) {
                _state.update { it.copy(workspaceFileSuggestions = files) }
            }
        }
    }

    fun dismissMentionSuggestions() {
        mentionJob?.cancel()
        _state.update { it.copy(mentionQuery = null, workspaceFileSuggestions = emptyList()) }
    }

    fun pickAndAttachImage(source: ImagePickSource = ImagePickSource.LIBRARY) {
        if (!canPickImages()) return
        val remaining = 4 - _state.value.composerAttachedImages.size
        if (remaining <= 0) return
        val limit = if (source == ImagePickSource.CAMERA) 1 else remaining.coerceIn(1, 4)
        requestMultiImagePick(source = source, maxCount = limit) { pickedList ->
            val valid = pickedList
                .filter { it.dataBase64.isNotBlank() }
                .map { picked ->
                    PromptImageAttachment(
                        mimeType = picked.mimeType,
                        dataBase64 = picked.dataBase64,
                        thumbnailBase64 = picked.thumbnailBase64?.takeIf { it.isNotBlank() },
                        fileName = picked.fileName.take(120),
                    )
                }
            if (valid.isNotEmpty()) {
                attachImages(valid)
            }
        }
    }

    fun captureAndAttachImage() {
        pickAndAttachImage(source = ImagePickSource.CAMERA)
    }

    fun attachImage(attachment: PromptImageAttachment) {
        attachImages(listOf(attachment))
    }

    fun attachImages(attachments: List<PromptImageAttachment>) {
        if (attachments.isEmpty()) return
        _state.update { s ->
            val key = s.activeDraftKey
            val current = s.sessionAttachedImages[key].orEmpty()
            val slots = (4 - current.size).coerceAtLeast(0)
            if (slots == 0) {
                s
            } else {
                s.copy(
                    sessionAttachedImages = s.sessionAttachedImages + (key to (current + attachments.take(slots))),
                )
            }
        }
    }

    fun attachClipboardImages(images: List<PickedImagePayload>): Boolean {
        val valid = images
            .filter { it.dataBase64.isNotBlank() }
            .map { picked ->
                PromptImageAttachment(
                    mimeType = picked.mimeType,
                    dataBase64 = picked.dataBase64,
                    thumbnailBase64 = picked.thumbnailBase64?.takeIf { it.isNotBlank() },
                    fileName = picked.fileName.take(120),
                )
            }
        if (valid.isEmpty()) return false

        val cur = _state.value
        if (cur.selectedEngine?.capabilities?.images == false) {
            _state.update { it.copy(promptErrorText = "当前引擎暂不支持附带图片") }
            return true
        }

        val remaining = (4 - cur.composerAttachedImages.size).coerceAtLeast(0)
        if (remaining == 0) {
            _state.update { it.copy(promptErrorText = "单条消息最多附带 4 张图片") }
            return true
        }

        val toAdd = valid.take(remaining)
        val overflow = valid.size > remaining
        _state.update { s ->
            val key = s.activeDraftKey
            val current = s.sessionAttachedImages[key].orEmpty()
            val slots = (4 - current.size).coerceAtLeast(0)
            if (slots == 0) {
                s.copy(promptErrorText = "单条消息最多附带 4 张图片")
            } else {
                val added = valid.take(slots)
                s.copy(
                    sessionAttachedImages = s.sessionAttachedImages + (key to (current + added)),
                    promptErrorText = if (overflow) "单条消息最多附带 4 张图片，已附加前 ${toAdd.size} 张" else null,
                )
            }
        }
        return true
    }

    fun pasteImagesFromClipboard(notifyWhenEmpty: Boolean = false): Boolean {
        val cur = _state.value
        val engineSupportsImages = cur.selectedEngine?.capabilities?.images != false
        val remaining = (4 - cur.composerAttachedImages.size).coerceAtLeast(0)
        val readLimit = if (engineSupportsImages && remaining > 0) 4 else 1
        val clipboardImages = readImagesFromClipboard(maxCount = readLimit)
        if (clipboardImages.isEmpty()) {
            if (notifyWhenEmpty) {
                _state.update { it.copy(promptErrorText = "剪贴板中暂无图片，请先复制图片或截图") }
            }
            return false
        }
        return attachClipboardImages(clipboardImages)
    }

    fun removeAttachedImage(index: Int) {
        _state.update { s ->
            val key = s.activeDraftKey
            val current = s.sessionAttachedImages[key].orEmpty()
            if (index !in current.indices) {
                s
            } else {
                val remainingImages = current.filterIndexed { i, _ -> i != index }
                val nextMap = if (remainingImages.isEmpty()) {
                    s.sessionAttachedImages - s.draftKeysFor(s.activeSessionId, s.effectiveActiveHostId)
                } else {
                    s.sessionAttachedImages + (key to remainingImages)
                }
                s.copy(sessionAttachedImages = nextMap)
            }
        }
    }

    fun pickAndAttachFiles() {
        if (!canPickFiles()) return
        val snap = _state.value
        val remainingFiles = (MAX_ATTACHED_FILES - snap.composerAttachedFiles.size).coerceAtLeast(0)
        val remainingImages = if (snap.selectedEngine?.capabilities?.images != false) {
            (4 - snap.composerAttachedImages.size).coerceAtLeast(0)
        } else {
            0
        }
        val maxPick = maxOf(remainingFiles, remainingImages).coerceIn(0, MAX_ATTACHED_FILES)
        if (maxPick <= 0) {
            _state.update { it.copy(promptErrorText = "单条消息最多附带 $MAX_ATTACHED_FILES 个文件") }
            return
        }
        requestFilePick(maxCount = maxPick) { outcome ->
            applyPickedFileOutcome(outcome)
        }
    }

    internal fun applyPickedFileOutcome(outcome: FilePickOutcome) {
        val cur = _state.value
        val engineSupportsImages = cur.selectedEngine?.capabilities?.images != false
        val routedImages = mutableListOf<PromptImageAttachment>()
        val routedFiles = mutableListOf<PromptFileAttachment>()
        var remainingImgSlots = if (engineSupportsImages) {
            (4 - cur.composerAttachedImages.size).coerceAtLeast(0)
        } else {
            0
        }

        for (picked in outcome.files) {
            if (picked.isImage && picked.dataBase64.isNotBlank() && remainingImgSlots > 0) {
                routedImages.add(
                    PromptImageAttachment(
                        mimeType = picked.mimeType,
                        dataBase64 = picked.dataBase64,
                        thumbnailBase64 = picked.thumbnailBase64?.takeIf { it.isNotBlank() },
                        fileName = picked.fileName.take(120),
                    ),
                )
                remainingImgSlots--
            } else if (picked.fileName.isNotBlank()) {
                val resolvedMime = picked.mimeType
                    .trim()
                    .takeIf { it.isNotBlank() && !it.equals("application/octet-stream", ignoreCase = true) }
                    ?: inferMimeTypeFromFileName(picked.fileName)
                routedFiles.add(
                    PromptFileAttachment(
                        fileName = picked.fileName.take(180),
                        mimeType = resolvedMime.take(120),
                        dataBase64 = picked.dataBase64,
                        sizeBytes = picked.sizeBytes.coerceIn(0L, MAX_ATTACHED_FILE_BYTES).toInt(),
                    ),
                )
            }
        }

        val notices = mutableListOf<String>()
        if (outcome.skippedOversizedCount > 0) {
            notices.add("单个文件上限 5 MB，已跳过 ${outcome.skippedOversizedCount} 个过大文件")
        }
        if (outcome.skippedUnreadableCount > 0) {
            notices.add("有 ${outcome.skippedUnreadableCount} 个文件无法读取，已跳过")
        }

        var fileOverflow = false
        _state.update { s ->
            val key = s.activeDraftKey
            val curImgs = s.sessionAttachedImages[key].orEmpty()
            val curFiles = s.sessionAttachedFiles[key].orEmpty()
            val imgSlots = (4 - curImgs.size).coerceAtLeast(0)
            val fileSlots = (MAX_ATTACHED_FILES - curFiles.size).coerceAtLeast(0)

            val addedImgs = routedImages.take(imgSlots)
            val addedFiles = routedFiles.take(fileSlots)
            if (routedFiles.size > fileSlots) {
                fileOverflow = true
            }

            val nextImgs = if (addedImgs.isNotEmpty()) {
                s.sessionAttachedImages + (key to (curImgs + addedImgs))
            } else {
                s.sessionAttachedImages
            }
            val nextFiles = if (addedFiles.isNotEmpty()) {
                s.sessionAttachedFiles + (key to (curFiles + addedFiles))
            } else {
                s.sessionAttachedFiles
            }

            val allNotices = buildList {
                addAll(notices)
                if (fileOverflow) {
                    add("单条消息最多附带 $MAX_ATTACHED_FILES 个文件")
                }
            }
            s.copy(
                sessionAttachedImages = nextImgs,
                sessionAttachedFiles = nextFiles,
                promptErrorText = when {
                    allNotices.isNotEmpty() -> allNotices.joinToString("；")
                    addedImgs.isNotEmpty() || addedFiles.isNotEmpty() -> null
                    else -> s.promptErrorText
                },
            )
        }
    }

    fun attachFiles(attachments: List<PromptFileAttachment>) {
        if (attachments.isEmpty()) return
        _state.update { s ->
            val key = s.activeDraftKey
            val current = s.sessionAttachedFiles[key].orEmpty()
            val slots = (MAX_ATTACHED_FILES - current.size).coerceAtLeast(0)
            if (slots == 0) {
                s.copy(promptErrorText = "单条消息最多附带 $MAX_ATTACHED_FILES 个文件")
            } else {
                s.copy(
                    sessionAttachedFiles = s.sessionAttachedFiles + (key to (current + attachments.take(slots))),
                    promptErrorText = if (attachments.size > slots) {
                        "单条消息最多附带 $MAX_ATTACHED_FILES 个文件，已附加前 $slots 个"
                    } else {
                        null
                    },
                )
            }
        }
    }

    fun removeAttachedFile(index: Int) {
        _state.update { s ->
            val key = s.activeDraftKey
            val current = s.sessionAttachedFiles[key].orEmpty()
            if (index !in current.indices) {
                s
            } else {
                val remainingFiles = current.filterIndexed { i, _ -> i != index }
                val nextMap = if (remainingFiles.isEmpty()) {
                    s.sessionAttachedFiles - s.draftKeysFor(s.activeSessionId, s.effectiveActiveHostId)
                } else {
                    s.sessionAttachedFiles + (key to remainingFiles)
                }
                s.copy(sessionAttachedFiles = nextMap)
            }
        }
    }

    fun dismissPromptError() {
        _state.update { it.copy(promptErrorText = null) }
    }

    fun dismissTurnRecoveryBanner() {
        _state.update { s ->
            val banner = s.turnRecoveryBanner
            val targetKey = s.draftKeyFor(banner?.sessionId ?: s.activeSessionId)
            val restoreText = banner?.failedPromptText?.takeIf { it.isNotBlank() }
            val restoreImages = banner?.failedImages.orEmpty()
            val restoreFiles = banner?.failedFiles.orEmpty()
            val nextDrafts = if (restoreText != null && s.sessionDrafts[targetKey].isNullOrBlank()) {
                s.sessionDrafts + (targetKey to restoreText)
            } else {
                s.sessionDrafts
            }
            val nextImages = if (restoreImages.isNotEmpty() && s.sessionAttachedImages[targetKey].isNullOrEmpty()) {
                s.sessionAttachedImages + (targetKey to restoreImages)
            } else {
                s.sessionAttachedImages
            }
            val nextFiles = if (restoreFiles.isNotEmpty() && s.sessionAttachedFiles[targetKey].isNullOrEmpty()) {
                s.sessionAttachedFiles + (targetKey to restoreFiles)
            } else {
                s.sessionAttachedFiles
            }
            s.copy(
                turnRecoveryBanner = null,
                promptErrorText = null,
                unsentDraftToRestore = null,
                sessionDrafts = nextDrafts,
                sessionAttachedImages = nextImages,
                sessionAttachedFiles = nextFiles,
            )
        }
    }

    fun dismissPromptNotice() {
        _state.update {
            it.copy(
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
            )
        }
    }

    fun consumeRestoredDraft() {
        _state.update { it.copy(unsentDraftToRestore = null) }
    }

    private fun markRecentError(sessionId: String?, message: String, nowMs: Long) {
        if (sessionId.isNullOrBlank()) return
        lastErrorSignatureBySession[sessionId] = message.trim() to nowMs
    }

    private fun isDuplicateRecentError(sessionId: String?, message: String, nowMs: Long): Boolean {
        if (sessionId.isNullOrBlank()) return false
        val prev = lastErrorSignatureBySession[sessionId] ?: return false
        if (nowMs - prev.second > DUPLICATE_ERROR_DEDUP_MS) return false
        val clean = message.trim()
        return clean.isEmpty() || prev.first == clean || prev.first.contains(clean) || clean.contains(prev.first)
    }

    private fun buildTurnRecoveryBanner(
        previous: TurnRecoveryBannerState?,
        sessionId: String?,
        rawMessage: String,
        nowMs: Long = epochMillis(),
        failedPromptText: String? = null,
        failedImages: List<PromptImageAttachment> = emptyList(),
        failedFiles: List<PromptFileAttachment> = emptyList(),
        preserveUnsentOnSameContext: Boolean = true,
        forceNetworkError: Boolean = false,
        canResumePreviousTurn: Boolean = true,
    ): TurnRecoveryBannerState {
        val cleanReason = rawMessage.replace(Regex("\\s+"), " ").trim().take(220)
        val isNetwork = forceNetworkError || isLikelyNetworkError(cleanReason)
        val sameContext =
            previous != null &&
                (previous.sessionId == sessionId || previous.sessionId == null || sessionId == null)
        val withinWindow =
            previous != null &&
                (previous.lastErrorAtMs == 0L || (nowMs - previous.lastErrorAtMs) in 0L..ERROR_AGGREGATION_WINDOW_MS)
        val nextCount = if (previous != null && sameContext && withinWindow) previous.errorCount + 1 else 1

        val effectiveFailedPrompt = failedPromptText?.takeIf { it.isNotBlank() }
            ?: if (preserveUnsentOnSameContext && sameContext) previous?.failedPromptText else null
        val effectiveFailedImages = when {
            failedImages.isNotEmpty() -> failedImages
            preserveUnsentOnSameContext && sameContext -> previous?.failedImages.orEmpty()
            else -> emptyList()
        }
        val effectiveFailedFiles = when {
            failedFiles.isNotEmpty() -> failedFiles
            preserveUnsentOnSameContext && sameContext -> previous?.failedFiles.orEmpty()
            else -> emptyList()
        }

        val headline = when {
            isNetwork && nextCount >= 2 -> "检测到网络频繁异常（已报错 ${nextCount} 次）"
            isNetwork -> "网络连接异常，任务已中断"
            nextCount >= 2 -> "上一轮任务连续中断（已报错 ${nextCount} 次）"
            else -> "上一轮任务执行中断"
        }
        val detail = when {
            isNetwork && nextCount >= 2 -> {
                val base = cleanReason.ifEmpty { "网络连接不稳定" }
                if (base.contains("请检查电脑网络")) base else "$base · 请检查电脑网络或代理后点击重试"
            }
            isNetwork -> cleanReason.ifEmpty { "请检查电脑网络或代理后点击重试" }
            else -> cleanReason.ifEmpty { "可点击重试继续上一轮任务" }
        }

        return TurnRecoveryBannerState(
            sessionId = sessionId ?: previous?.sessionId,
            isNetworkError = isNetwork,
            errorCount = nextCount,
            headline = headline,
            detail = detail,
            failedPromptText = effectiveFailedPrompt,
            failedImages = effectiveFailedImages,
            failedFiles = effectiveFailedFiles,
            canResumePreviousTurn = canResumePreviousTurn ||
                !effectiveFailedPrompt.isNullOrBlank() ||
                effectiveFailedImages.isNotEmpty() ||
                effectiveFailedFiles.isNotEmpty() ||
                sessionId != null,
            lastErrorAtMs = nowMs,
        )
    }

    private fun recordTurnError(
        sessionId: String?,
        rawMessage: String,
        failedPromptText: String? = null,
        failedImages: List<PromptImageAttachment> = emptyList(),
        failedFiles: List<PromptFileAttachment> = emptyList(),
        preserveUnsentOnSameContext: Boolean = true,
        forceNetworkError: Boolean = false,
        canResumePreviousTurn: Boolean = true,
    ) {
        val nowMs = epochMillis()
        markRecentError(sessionId, rawMessage, nowMs)
        _state.update { s ->
            val nextBanner = buildTurnRecoveryBanner(
                previous = s.turnRecoveryBanner,
                sessionId = sessionId ?: s.activeSessionId,
                rawMessage = rawMessage,
                nowMs = nowMs,
                failedPromptText = failedPromptText,
                failedImages = failedImages,
                failedFiles = failedFiles,
                preserveUnsentOnSameContext = preserveUnsentOnSameContext,
                forceNetworkError = forceNetworkError,
                canResumePreviousTurn = canResumePreviousTurn,
            )
            s.copy(
                promptErrorText = null,
                turnRecoveryBanner = nextBanner,
            )
        }
    }

    private suspend fun ensureConnectedForSend(forceReconnect: Boolean = false): Boolean {
        if (!forceReconnect && _state.value.connectionStatus == ConnectionStatus.CONNECTED) {
            return true
        }
        activeUserSendOrRetryDepth++
        try {
            val cur = _state.value
            // Sending during wake-up must not open a competing socket and abort the in-flight hello.
            if (cur.connectionStatus == ConnectionStatus.RECONNECTING && resumeJob?.isActive == true) {
                val restored = withTimeoutOrNull(RESUME_HANDSHAKE_MS) {
                    state.first {
                        it.connectionStatus != ConnectionStatus.RECONNECTING || it.effectiveActiveHostId != cur.effectiveActiveHostId
                    }
                }
                return restored?.connectionStatus == ConnectionStatus.CONNECTED &&
                    restored.effectiveActiveHostId == cur.effectiveActiveHostId
            }
            val wsUrl = cur.discoveredWsUrl
            val hubId = cur.hub?.id ?: loadActiveHostId()
            val token = (hubId?.let { loadHostAccessToken(it) } ?: loadSavedAccessToken()).orEmpty()
            if (wsUrl.isNotBlank() && token.isNotBlank()) {
                val fastOk = withTimeoutOrNull(5_000L) {
                    connectWithToken(
                        wsUrl = wsUrl,
                        token = token,
                        isForegroundResume = true,
                        expectedHubId = hubId,
                    )
                } == true
                if (fastOk) return true
            }
            verifyAndResumeForegroundSession(fromNetworkHandoff = true)
            withTimeoutOrNull(8_000L) {
                resumeJob?.join()
            }
            return _state.value.connectionStatus == ConnectionStatus.CONNECTED
        } finally {
            activeUserSendOrRetryDepth = (activeUserSendOrRetryDepth - 1).coerceAtLeast(0)
        }
    }

    private data class PromptDispatchSnapshot(
        val targetHostId: String?,
        val targetSessionId: String?,
        val engineId: String,
        val requiresWorkspace: Boolean,
        val workspacePath: String,
        val extraWorkspaces: List<String>,
        val useWorktree: Boolean,
        val worktreeBranch: String,
        val providerId: String?,
        val modelId: String?,
        val effort: ReasoningEffort,
        val mode: SessionMode,
        val grants: List<String>?,
        val grantSelections: Map<String, List<String>>?,
        val targetSessionMeta: SessionMeta?,
        val draftForkOrigin: DraftForkOrigin? = null,
        val draftTopicBinding: DraftTopicBinding? = null,
        val topicSync: PendingTopicSyncState? = null,
    )

    private fun capturePromptDispatchSnapshot(
        state: ConsoleUiState,
        targetSessionId: String?,
    ): PromptDispatchSnapshot {
        val meta = targetSessionId?.let { sid -> state.sessions.firstOrNull { it.id == sid } }
        val isCrossSessionTarget = targetSessionId != null && targetSessionId != state.activeSessionId
        val resolvedEngineId = if (isCrossSessionTarget) meta?.engineId ?: state.selectedEngineId else state.selectedEngineId
        val engineInfo = state.engines.firstOrNull { it.id == resolvedEngineId }
        val requiresWs = engineInfo?.capabilities?.requiresWorkspace != false
        val engineGrantSpecs = engineInfo?.grantSpecs.orEmpty()
            .let { specs -> if (state.isFamilyMemberRole) specs.filterNot { it.ownerOnly } else specs }
        val draftLookupKey = state.grantKeyFor(targetSessionId)
        val resolvedGrants: List<String>? = if (engineGrantSpecs.isEmpty()) {
            null
        } else {
            val validIds = engineGrantSpecs.map { it.id }.toSet()
            val saved = state.enabledTurnGrantsByDraft[draftLookupKey]
            val enabledSet = if (saved != null) {
                saved.intersect(validIds)
            } else {
                engineGrantSpecs.filter { it.defaultEnabled }.map { it.id }.toSet()
            }
            engineGrantSpecs.map { it.id }.filter { it in enabledSet }
        }
        val resolvedGrantSelections: Map<String, List<String>>? = if (resolvedGrants == null) {
            null
        } else {
            val rawSelections = state.turnGrantSelectionsByDraft[draftLookupKey].orEmpty()
            rawSelections
                .filterKeys { it in resolvedGrants }
                .mapValues { (_, list) -> list.filter { it.isNotBlank() }.distinct() }
                .filterValues { it.isNotEmpty() }
                .takeIf { it.isNotEmpty() }
        }
        return PromptDispatchSnapshot(
            targetHostId = state.effectiveActiveHostId,
            targetSessionId = targetSessionId,
            engineId = resolvedEngineId,
            requiresWorkspace = requiresWs,
            workspacePath = if (!requiresWs) "" else (meta?.cwd?.takeIf { it.isNotBlank() } ?: state.selectedWorkspacePath),
            extraWorkspaces = if (!requiresWs || isCrossSessionTarget) emptyList() else state.selectedExtraWorkspaces,
            useWorktree = if (!requiresWs || isCrossSessionTarget) false else state.draftUseWorktree,
            worktreeBranch = if (!requiresWs || isCrossSessionTarget) "" else state.draftWorktreeBranch,
            providerId = if (isCrossSessionTarget) meta?.providerId else state.selectedProviderId,
            modelId = if (isCrossSessionTarget) meta?.model else state.selectedModelId,
            effort = if (isCrossSessionTarget) {
                meta?.reasoningEffort ?: ReasoningEffort.MEDIUM
            } else {
                state.selectedEffort
            },
            mode = if (isCrossSessionTarget) {
                meta?.mode ?: SessionMode.DEFAULT
            } else {
                state.selectedMode
            },
            grants = resolvedGrants,
            grantSelections = resolvedGrantSelections,
            targetSessionMeta = meta,
            draftForkOrigin = if (targetSessionId == null) state.draftForkOrigin else null,
            draftTopicBinding = if (targetSessionId == null) state.activeDraftTopicBinding else null,
            topicSync = targetSessionId?.let { sid ->
                state.topicsUi.pendingSyncBySessionKey[hostScopedKey(state.effectiveActiveHostId, sid)]
            },
        )
    }

    private suspend fun dispatchPromptRpc(
        trimmed: String,
        attachedImages: List<PromptImageAttachment>,
        attachedFiles: List<PromptFileAttachment>,
        snapshot: PromptDispatchSnapshot,
        onCreated: (String) -> Unit = {},
    ): String {
        val cur = _state.value
        val targetHostId = snapshot.targetHostId ?: cur.effectiveActiveHostId
        val targetTransport = transportForHost(targetHostId)
        val sessionId = snapshot.targetSessionId ?: run {
            val hostEngines = targetHostId?.let { cur.connectedHosts[it]?.engines }
                ?.filter { it.id != "mock" && it.status.installed }
                ?: cur.taskEngines
            check(hostEngines.any { it.id == snapshot.engineId && it.canStartTask }) {
                "当前主机没有可用于此任务的引擎，请检查安装和授权后重新连接。"
            }
            val forkOrigin = snapshot.draftForkOrigin
            val created: SessionMeta = if (forkOrigin != null) {
                val isCrossEngine = snapshot.engineId.isNotBlank() && snapshot.engineId != forkOrigin.parentEngineId
                val effectiveStrategy = if (forkOrigin.beforeMessageId != null) {
                    check(!isCrossEngine && forkOrigin.parentHostId == targetHostId && SESSION_CURSOR_FORK_CAPABILITY in cur.hubCapabilities) {
                        "从这条消息之前开分支需要连接原主机并使用原引擎。"
                    }
                    SessionForkStrategy.NATIVE
                } else if (isCrossEngine || !forkOrigin.nativeForkSupported) {
                    SessionForkStrategy.MEMORY
                } else {
                    forkOrigin.strategy
                }
                val forkedResult = targetTransport.forkSession(
                    SessionForkParams(
                        sessionId = forkOrigin.parentSessionId,
                        strategy = effectiveStrategy,
                        beforeMessageId = forkOrigin.beforeMessageId,
                        memory = if (effectiveStrategy == SessionForkStrategy.MEMORY) forkOrigin.customMemory else null,
                        focus = trimmed.take(2000).takeIf { it.isNotEmpty() && forkOrigin.beforeMessageId == null },
                        engineId = snapshot.engineId.takeIf { it.isNotBlank() },
                        providerId = snapshot.providerId,
                        modelId = snapshot.modelId,
                        reasoningEffort = snapshot.effort,
                        mode = snapshot.mode,
                    ),
                )
                if (forkOrigin.beforeMessageId != null) {
                    check(forkedResult.strategy == SessionForkStrategy.NATIVE && forkedResult.session.id != forkOrigin.parentSessionId) {
                        "主机没有确认独立的历史分支，消息未发送。"
                    }
                }
                forkedResult.session
            } else {
                val hostWorkspaces = targetHostId?.let { cur.connectedHosts[it]?.workspaces } ?: cur.workspaces
                val cwd = if (!snapshot.requiresWorkspace) {
                    ""
                } else {
                    snapshot.workspacePath.ifEmpty {
                        hostWorkspaces.firstOrNull()?.path ?: error("未找到可用工作区目录")
                    }
                }
                val allWs = if (!snapshot.requiresWorkspace) {
                    emptyList()
                } else {
                    (listOf(cwd) + snapshot.extraWorkspaces).filter { it.isNotBlank() }.distinct()
                }
                val topicBinding = snapshot.draftTopicBinding?.takeIf {
                    it.hostId == null || targetHostId == null || it.hostId == targetHostId
                }
                if (topicBinding != null) {
                    targetTransport.createSessionInTopic(
                        engineId = snapshot.engineId,
                        cwd = cwd,
                        topicId = topicBinding.topicId,
                        topicRole = topicBinding.role,
                        topicIntent = if (topicBinding.includeContext) topicBinding.intent else null,
                        skipTopicContext = (!topicBinding.includeContext).takeIf { it },
                        workspaces = allWs,
                        useWorktree = snapshot.useWorktree.takeIf { it },
                        worktreeBranch = snapshot.worktreeBranch.trim().takeIf { snapshot.useWorktree && it.isNotEmpty() },
                        providerId = snapshot.providerId,
                        modelId = snapshot.modelId,
                        reasoningEffort = snapshot.effort,
                        mode = snapshot.mode,
                    )
                } else {
                    targetTransport.createSession(
                        engineId = snapshot.engineId,
                        cwd = cwd,
                        workspaces = allWs,
                        useWorktree = snapshot.useWorktree.takeIf { it },
                        worktreeBranch = snapshot.worktreeBranch.trim().takeIf { snapshot.useWorktree && it.isNotEmpty() },
                        providerId = snapshot.providerId,
                        modelId = snapshot.modelId,
                        reasoningEffort = snapshot.effort,
                        mode = snapshot.mode,
                    )
                }
            }
            onCreated(created.id)
            fun ownsDraft(st: ConsoleUiState) = forkOrigin?.beforeMessageId == null || st.draftForkOrigin == forkOrigin
            val stillOnSameHostDraft = _state.value.activeSessionId == null && ownsDraft(_state.value) &&
                (targetHostId == null || _state.value.effectiveActiveHostId == targetHostId)
            if (stillOnSameHostDraft) {
                switchSubscriptionTo(created.id, nextHostId = targetHostId)
            } else if (isDesktopPlatform() && targetHostId == _state.value.effectiveActiveHostId) {
                warmSubscribedSessionIds.add(created.id)
            }
            _state.update { st ->
                val sameHost = targetHostId == null || st.effectiveActiveHostId == targetHostId
                val stayOnCreated = sameHost && st.activeSessionId == null && ownsDraft(st)
                val nextConnected = targetHostId?.let { hid ->
                    st.connectedHosts[hid]?.let { entry ->
                        st.connectedHosts + (
                            hid to entry.copy(
                                sessions = listOf(created) + entry.sessions.filterNot { item -> item.id == created.id },
                            )
                        )
                    }
                } ?: st.connectedHosts
                st.copy(
                    connectedHosts = nextConnected,
                    sessions = if (sameHost) {
                        listOf(created) + st.sessions.filterNot { item -> item.id == created.id }
                    } else {
                        st.sessions
                    },
                    activeSessionId = if (stayOnCreated) created.id else st.activeSessionId,
                    selectedWorkspacePath = if (stayOnCreated) created.cwd else st.selectedWorkspacePath,
                    currentBrowsePath = if (stayOnCreated) created.cwd else st.currentBrowsePath,
                    currentDiffWorkspacePath = if (stayOnCreated) created.cwd else st.currentDiffWorkspacePath,
                    draftWorktreeBranch = if (sameHost) "" else st.draftWorktreeBranch,
                    draftForkOrigin = if (forkOrigin != null && sameHost && ownsDraft(st)) null else st.draftForkOrigin,
                    draftForkingInProgress = if (forkOrigin != null) false else st.draftForkingInProgress,
                    topicsUi = if (snapshot.draftTopicBinding != null && sameHost) {
                        st.topicsUi.copy(draftBinding = null)
                    } else {
                        st.topicsUi
                    },
                )
            }
            if (forkOrigin != null && stillOnSameHostDraft) {
                // Immediately hydrate seeded ForkMemoryCard or cloned native history before sending turn 1.
                runCatching { subscribeAndCatchUp(created.id, targetHostId = targetHostId) }
            }
            created.id
        }

        suspend fun dispatchPromptToSession(sid: String) {
            val handoffEngineId = snapshot.engineId.takeIf {
                snapshot.targetSessionMeta != null && it != snapshot.targetSessionMeta.engineId
            }
            // Reconnection retries belong to the original send, even if the next draft changed.
            val sync = snapshot.topicSync
            val revision = sync?.preview?.revision
            if (sync != null && revision != null) {
                check(cur.hostSupportsTopicChanges(targetHostId)) { "请重新连接支持专题同步的主机，或取消本次同步。" }
                targetTransport.sendPromptWithTopic(
                    SessionPromptParams(
                        sessionId = sid,
                        engineId = handoffEngineId,
                        text = trimmed,
                        images = attachedImages.takeIf { it.isNotEmpty() },
                        files = attachedFiles.takeIf { it.isNotEmpty() },
                        providerId = snapshot.providerId,
                        modelId = snapshot.modelId,
                        reasoningEffort = snapshot.effort,
                        mode = snapshot.mode,
                        grants = snapshot.grants,
                        grantSelections = snapshot.grantSelections,
                        topicSync = TopicSyncSelection(sync.topicId, sync.preview.intent, revision),
                    ),
                )
            } else if (snapshot.grants != null || snapshot.grantSelections != null) {
                targetTransport.sendPromptWithGrants(
                    sessionId = sid,
                    engineId = handoffEngineId,
                    text = trimmed,
                    images = attachedImages.takeIf { it.isNotEmpty() },
                    files = attachedFiles.takeIf { it.isNotEmpty() },
                    providerId = snapshot.providerId,
                    modelId = snapshot.modelId,
                    reasoningEffort = snapshot.effort,
                    mode = snapshot.mode,
                    grants = snapshot.grants,
                    grantSelections = snapshot.grantSelections,
                )
            } else {
                targetTransport.sendPrompt(
                    sessionId = sid,
                    engineId = handoffEngineId,
                    text = trimmed,
                    images = attachedImages.takeIf { it.isNotEmpty() },
                    files = attachedFiles.takeIf { it.isNotEmpty() },
                    providerId = snapshot.providerId,
                    modelId = snapshot.modelId,
                    reasoningEffort = snapshot.effort,
                    mode = snapshot.mode,
                )
            }
        }

        try {
            dispatchPromptToSession(sessionId)
            snapshot.topicSync?.let { topicController.consumeLocalPendingTopicSync(it) }
            recordSessionDispatchedPrompt(targetHostId ?: _state.value.effectiveActiveHostId, sessionId)
            return sessionId
        } catch (e: RpcCallException) {
            val rejected = snapshot.topicSync
            if (rejected?.preview?.revision != null && e.code == ErrorCode.CONFLICT) {
                when {
                    e.message.startsWith("专题内容已变化") ->
                        topicController.consumeLocalPendingTopicSync(rejected, requestPreview = true)
                    e.message.startsWith("会话不在此专题中") ->
                        topicController.consumeLocalPendingTopicSync(rejected)
                }
            }
            // If `sessionId` was a pre-restart `sess_*` ID that is now persisted on disk as `host:*`,
            // remap strictly to its matching `host:*` counterpart (never hijacking another same-cwd session).
            if (snapshot.draftForkOrigin?.beforeMessageId == null && e.code == ErrorCode.NOT_FOUND && sessionId.startsWith("sess_")) {
                val prevMeta = snapshot.targetSessionMeta ?: cur.sessions.firstOrNull { it.id == sessionId }
                val freshList = targetTransport.listSessions()
                val remapped = findRemappedHostSession(
                    prevMeta = prevMeta,
                    fallbackEngineId = snapshot.engineId,
                    candidates = freshList,
                ) ?: throw e
                val stillViewingOld = _state.value.activeSessionId == sessionId &&
                    (targetHostId == null || _state.value.effectiveActiveHostId == targetHostId)
                if (stillViewingOld) {
                    switchSubscriptionTo(remapped.id, nextHostId = targetHostId)
                }
                _state.update { st ->
                    val sameHost = targetHostId == null || st.effectiveActiveHostId == targetHostId
                    val nextConnected = targetHostId?.let { hid ->
                        st.connectedHosts[hid]?.let { entry ->
                            st.connectedHosts + (hid to entry.copy(sessions = freshList))
                        }
                    } ?: st.connectedHosts
                    st.copy(
                        connectedHosts = nextConnected,
                        sessions = if (sameHost) freshList else st.sessions,
                        activeSessionId = if (sameHost && st.activeSessionId == sessionId) remapped.id else st.activeSessionId,
                    )
                }
                if (stillViewingOld) {
                    runCatching { subscribeAndCatchUp(remapped.id, targetHostId = targetHostId) }
                }
                dispatchPromptToSession(remapped.id)
                snapshot.topicSync?.let { topicController.consumeLocalPendingTopicSync(it) }
                recordSessionDispatchedPrompt(targetHostId ?: _state.value.effectiveActiveHostId, remapped.id)
                return remapped.id
            } else {
                throw e
            }
        }
    }

    // An inline answer belongs to the original session, independent of the
    // next-message picker, its draft, staged files and one-turn grants.
    internal suspend fun answerQuestion(hostId: String?, sessionId: String, messageId: String, text: String) {
        val current = _state.value
        check(current.connectionStatus == ConnectionStatus.CONNECTED) { "请等主机重新连接后再发送。" }
        check(current.effectiveActiveHostId == hostId && current.activeSessionId == sessionId &&
            current.activeTranscript.pendingQuestion?.id == messageId) { "问题已变化，请查看最新消息。" }
        transportForHost(hostId).answerQuestion(sessionId, messageId, text)
    }

    // Unlike session.prompt, an unacknowledged fork cannot be replayed safely. Keep this draft until
    // both steps succeed; if only the fork succeeded, retry in that child, never by creating another.
    private fun sendCursorForkDraft(
        state: ConsoleUiState, snapshot: PromptDispatchSnapshot, text: String,
        images: List<PromptImageAttachment>, files: List<PromptFileAttachment>,
    ) {
        if (state.draftForkingInProgress) return
        val key = state.activeDraftKey
        val original = state.sessionDrafts[key] ?: text
        val grantKey = state.grantKeyFor(null)
        _state.update { it.copy(draftForkingInProgress = true, promptErrorText = null, turnRecoveryBanner = null,
            sessionDrafts = it.sessionDrafts + (key to original)) }
        scope.launch {
            var child: String? = null
            fun keepUnsentDraft(error: Exception) {
                _state.update { st ->
                    val childKey = child?.let { hostScopedKey(snapshot.targetHostId, it) }
                    val detail = error.message?.takeIf { it.isNotBlank() } ?: "请检查主机连接。"
                    val notice = if (childKey == null) "未确认创建分支，草稿已保留：$detail" else "已创建分支，但未确认消息送达，请检查分支后再发送：$detail"
                    st.copy(
                        sessionDrafts = if (childKey != null && childKey !in st.sessionDrafts) st.sessionDrafts + (childKey to text) else st.sessionDrafts,
                        sessionAttachedImages = if (childKey != null && images.isNotEmpty() && childKey !in st.sessionAttachedImages) st.sessionAttachedImages + (childKey to images) else st.sessionAttachedImages,
                        sessionAttachedFiles = if (childKey != null && files.isNotEmpty() && childKey !in st.sessionAttachedFiles) st.sessionAttachedFiles + (childKey to files) else st.sessionAttachedFiles,
                        promptErrorText = if (st.effectiveActiveHostId == snapshot.targetHostId &&
                            (st.activeDraftForkOrigin == snapshot.draftForkOrigin || st.activeSessionId == child && child != null)) notice else st.promptErrorText,
                    )
                }
            }
            try {
                check(ensureConnectedForSend(forceReconnect = false)) { "请检查主机连接后重试。" }
                val sent = dispatchPromptRpc(text, images, files, snapshot) { child = it }
                if (text.isNotEmpty()) lastSubmittedPromptBySession[sent] = text
                _state.update { st -> st.copy(
                    sessionDrafts = if (st.sessionDrafts[key] == original) st.sessionDrafts - key else st.sessionDrafts,
                    sessionAttachedImages = if (st.sessionAttachedImages[key] == images) st.sessionAttachedImages - key else st.sessionAttachedImages,
                    sessionAttachedFiles = if (st.sessionAttachedFiles[key] == files) st.sessionAttachedFiles - key else st.sessionAttachedFiles,
                    enabledTurnGrantsByDraft = st.enabledTurnGrantsByDraft - grantKey,
                    turnGrantSelectionsByDraft = st.turnGrantSelectionsByDraft - grantKey,
                ) }
            } catch (e: CancellationException) {
                if (!isActive) throw e
                keepUnsentDraft(e)
            } catch (e: Exception) {
                keepUnsentDraft(e)
            } finally { _state.update { it.copy(draftForkingInProgress = false) } }
        }
    }

    fun sendPrompt(text: String) {
        val trimmed = text.trim()
        val s = _state.value
        val originatingSessionId = s.activeSessionId
        val originatingHostId = s.effectiveActiveHostId
        val originatingDraftKeys = s.draftKeysFor(originatingSessionId, originatingHostId)
        val attachedImages = s.attachedImagesFor(originatingSessionId, originatingHostId)
        val attachedFiles = s.attachedFilesFor(originatingSessionId, originatingHostId)
        if (trimmed.isEmpty() && attachedImages.isEmpty() && attachedFiles.isEmpty()) return
        val dispatchSnapshot = capturePromptDispatchSnapshot(s, originatingSessionId)
        if (dispatchSnapshot.draftForkOrigin?.beforeMessageId != null) {
            sendCursorForkDraft(s, dispatchSnapshot, trimmed, attachedImages, attachedFiles)
            return
        }
        logRuntimeEvent(
            "PROMPT",
            "send sid=${originatingSessionId ?: "new"} engine=${dispatchSnapshot.engineId} len=${trimmed.length} images=${attachedImages.size} files=${attachedFiles.size}",
        )
        mentionJob?.cancel()
        _state.update {
            it.copy(
                // Only this dispatch (including its reconnect retry) owns the captured grants.
                enabledTurnGrantsByDraft = it.enabledTurnGrantsByDraft - s.grantKeyFor(originatingSessionId),
                turnGrantSelectionsByDraft = it.turnGrantSelectionsByDraft - s.grantKeyFor(originatingSessionId),
                sessionDrafts = it.sessionDrafts - originatingDraftKeys,
                sessionAttachedImages = it.sessionAttachedImages - originatingDraftKeys,
                sessionAttachedFiles = it.sessionAttachedFiles - originatingDraftKeys,
                mentionQuery = null,
                workspaceFileSuggestions = emptyList(),
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                turnRecoveryBanner = null,
                unsentDraftToRestore = null,
                draftForkingInProgress = dispatchSnapshot.draftForkOrigin != null,
            )
        }
        scope.launch {
            try {
                if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    val connected = ensureConnectedForSend(forceReconnect = false)
                    if (!connected) {
                        error(_state.value.connectionError ?: "网络连接已断开，无法连接到主机")
                    }
                }
                val preSendSessionId = originatingSessionId
                val preSendTranscript = preSendSessionId?.let { _state.value.transcripts[it] }
                val preSendPlanUpdatedAt = preSendTranscript?.planUpdatedAt ?: 0L
                val preSendPlanEntries = preSendTranscript?.planEntries.orEmpty()
                val sentSessionId = try {
                    dispatchPromptRpc(trimmed, attachedImages, attachedFiles, dispatchSnapshot)
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                    if (ensureConnectedForSend(forceReconnect = true)) {
                        dispatchPromptRpc(trimmed, attachedImages, attachedFiles, dispatchSnapshot)
                    } else {
                        throw ce
                    }
                } catch (e: RpcCallException) {
                    throw e
                } catch (firstErr: Throwable) {
                    // Socket dropped right as the user tapped Send: reconnect once and retry transparently!
                    if (ensureConnectedForSend(forceReconnect = true)) {
                        dispatchPromptRpc(trimmed, attachedImages, attachedFiles, dispatchSnapshot)
                    } else {
                        throw firstErr
                    }
                }
                consecutiveReconnectFailures = 0
                if (trimmed.isNotEmpty()) {
                    lastSubmittedPromptBySession[sentSessionId] = trimmed
                }
                _state.update { st ->
                    val prevTranscript = st.transcripts[sentSessionId] ?: return@update st
                    val planUnchangedSinceDispatch =
                        sentSessionId == preSendSessionId &&
                            prevTranscript.planUpdatedAt == preSendPlanUpdatedAt &&
                            prevTranscript.planEntries == preSendPlanEntries
                    if (!planUnchangedSinceDispatch) return@update st
                    val cleared = prevTranscript.clearStalePlanBeforeNewPrompt()
                    if (cleared === prevTranscript) {
                        st
                    } else {
                        st.copy(transcripts = storeTranscriptWithLru(currentEffectiveHubId(st), sentSessionId, cleared, st))
                    }
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
                recordTurnError(
                    sessionId = originatingSessionId,
                    rawMessage = "网络连接刚恢复，消息尚未发出",
                    failedPromptText = trimmed.takeIf { it.isNotEmpty() },
                    failedImages = attachedImages,
                    failedFiles = attachedFiles,
                    forceNetworkError = true,
                )
            } catch (e: RpcCallException) {
                val errMsg = e.message.takeIf { it.isNotBlank() } ?: "消息发送未成功，请检查连接后重试"
                recordTurnError(
                    sessionId = originatingSessionId,
                    rawMessage = errMsg,
                    failedPromptText = trimmed.takeIf { it.isNotEmpty() },
                    failedImages = attachedImages,
                    failedFiles = attachedFiles,
                    forceNetworkError = false,
                )
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "消息发送未成功，请检查连接后重试"
                recordTurnError(
                    sessionId = originatingSessionId,
                    rawMessage = errMsg,
                    failedPromptText = trimmed.takeIf { it.isNotEmpty() },
                    failedImages = attachedImages,
                    failedFiles = attachedFiles,
                    forceNetworkError = true,
                )
            } finally {
                if (dispatchSnapshot.draftForkOrigin != null) {
                    _state.update { if (it.draftForkingInProgress) it.copy(draftForkingInProgress = false) else it }
                }
            }
        }
    }

    /**
     * One-tap recovery action for network disconnects & interrupted turns:
     * 1. Reconnects to the Hub & catches up missed session events if currently disconnected.
     * 2. If the previous prompt failed before reaching the Hub (`failedPromptText`/`failedImages`/`failedFiles`),
     *    resends that exact prompt & attachments with zero loss.
     * 3. Otherwise (upstream mid-turn abort after prompt reached the Hub), sends a seamless
     *    continuation instruction into the same active session so the agent resumes right where it stopped.
     */
    fun retryLastTurn() {
        val snap = _state.value
        if (snap.retryingTurn) return
        val banner = snap.turnRecoveryBanner
        val targetSid = banner?.sessionId ?: snap.activeSessionId
        val failedText = banner?.failedPromptText?.trim().orEmpty()
        val failedImages = banner?.failedImages.orEmpty()
        val failedFiles = banner?.failedFiles.orEmpty()
        val hasUnsentPrompt = failedText.isNotEmpty() || failedImages.isNotEmpty() || failedFiles.isNotEmpty()
        // A manual recovery must not borrow permissions prepared for the next draft.
        val captured = capturePromptDispatchSnapshot(snap, targetSid)
        val dispatchSnapshot = captured.copy(
            grants = captured.grants?.let { emptyList() },
            grantSelections = null,
            // A recovery-only continuation must not consume the user's next topic selection.
            topicSync = captured.topicSync.takeIf { hasUnsentPrompt },
        )

        _state.update {
            it.copy(
                retryingTurn = true,
                promptErrorText = null,
                draftForkingInProgress = dispatchSnapshot.draftForkOrigin != null,
            )
        }
        scope.launch {
            try {
                if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) {
                    val reconnected = ensureConnectedForSend(forceReconnect = true)
                    if (!reconnected) {
                        recordTurnError(
                            sessionId = targetSid,
                            rawMessage = _state.value.connectionError ?: "网络仍未恢复，重连主机失败",
                            failedPromptText = if (hasUnsentPrompt) failedText.ifEmpty { null } else null,
                            failedImages = if (hasUnsentPrompt) failedImages else emptyList(),
                            failedFiles = if (hasUnsentPrompt) failedFiles else emptyList(),
                            preserveUnsentOnSameContext = hasUnsentPrompt,
                            forceNetworkError = true,
                        )
                        return@launch
                    }
                    if (targetSid != null && _state.value.activeSessionId == targetSid) {
                        runCatching { subscribeAndCatchUp(targetSid) }
                    }
                }

                if (!hasUnsentPrompt && targetSid == null) {
                    consecutiveReconnectFailures = 0
                    _state.update { it.copy(turnRecoveryBanner = null, promptErrorText = null) }
                    return@launch
                }

                val promptToSend = if (hasUnsentPrompt) failedText else SEAMLESS_CONTINUE_PROMPT
                val imagesToSend = if (hasUnsentPrompt) failedImages else emptyList()
                val filesToSend = if (hasUnsentPrompt) failedFiles else emptyList()

                val preSendSessionId = targetSid
                val preSendTranscript = preSendSessionId?.let { _state.value.transcripts[it] }
                val preSendPlanUpdatedAt = preSendTranscript?.planUpdatedAt ?: 0L
                val preSendPlanEntries = preSendTranscript?.planEntries.orEmpty()
                val sentSessionId = try {
                    dispatchPromptRpc(promptToSend, imagesToSend, filesToSend, dispatchSnapshot)
                } catch (ce: CancellationException) {
                    if (!isActive) throw ce
                    if (ensureConnectedForSend(forceReconnect = true)) {
                        dispatchPromptRpc(promptToSend, imagesToSend, filesToSend, dispatchSnapshot)
                    } else {
                        throw ce
                    }
                } catch (e: RpcCallException) {
                    throw e
                } catch (firstErr: Throwable) {
                    if (ensureConnectedForSend(forceReconnect = true)) {
                        dispatchPromptRpc(promptToSend, imagesToSend, filesToSend, dispatchSnapshot)
                    } else {
                        throw firstErr
                    }
                }

                consecutiveReconnectFailures = 0
                if (hasUnsentPrompt && failedText.isNotEmpty()) {
                    lastSubmittedPromptBySession[sentSessionId] = failedText
                }
                _state.update { st ->
                    val prevTranscript = st.transcripts[sentSessionId]
                    val planUnchangedSinceDispatch =
                        prevTranscript != null &&
                            sentSessionId == preSendSessionId &&
                            prevTranscript.planUpdatedAt == preSendPlanUpdatedAt &&
                            prevTranscript.planEntries == preSendPlanEntries
                    val cleared = if (planUnchangedSinceDispatch) {
                        prevTranscript.clearStalePlanBeforeNewPrompt()
                    } else {
                        prevTranscript
                    }
                    val nextTranscripts = if (cleared != null && cleared !== prevTranscript) {
                        storeTranscriptWithLru(currentEffectiveHubId(st), sentSessionId, cleared, st)
                    } else {
                        st.transcripts
                    }
                    val retryDraftKeys = st.draftKeysFor(preSendSessionId, dispatchSnapshot.targetHostId)
                    val matchingImageKeys = if (hasUnsentPrompt) {
                        retryDraftKeys.filter { st.sessionAttachedImages[it] == failedImages }
                    } else {
                        emptyList()
                    }
                    val nextAttachedImages = if (matchingImageKeys.isNotEmpty()) {
                        st.sessionAttachedImages - matchingImageKeys
                    } else {
                        st.sessionAttachedImages
                    }
                    val matchingFileKeys = if (hasUnsentPrompt) {
                        retryDraftKeys.filter { st.sessionAttachedFiles[it] == failedFiles }
                    } else {
                        emptyList()
                    }
                    val nextAttachedFiles = if (matchingFileKeys.isNotEmpty()) {
                        st.sessionAttachedFiles - matchingFileKeys
                    } else {
                        st.sessionAttachedFiles
                    }
                    st.copy(
                        turnRecoveryBanner = null,
                        promptErrorText = null,
                        unsentDraftToRestore = null,
                        sessionAttachedImages = nextAttachedImages,
                        sessionAttachedFiles = nextAttachedFiles,
                        transcripts = nextTranscripts,
                    )
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
                recordTurnError(
                    sessionId = targetSid,
                    rawMessage = "重试已中断，请检查网络后再次点击重试",
                    failedPromptText = if (hasUnsentPrompt) failedText.ifEmpty { null } else null,
                    failedImages = if (hasUnsentPrompt) failedImages else emptyList(),
                    failedFiles = if (hasUnsentPrompt) failedFiles else emptyList(),
                    preserveUnsentOnSameContext = hasUnsentPrompt,
                    forceNetworkError = true,
                )
            } catch (e: RpcCallException) {
                val errMsg = e.message.takeIf { it.isNotBlank() } ?: "重试发送失败，请检查网络连接"
                recordTurnError(
                    sessionId = targetSid,
                    rawMessage = errMsg,
                    failedPromptText = if (hasUnsentPrompt) failedText.ifEmpty { null } else null,
                    failedImages = if (hasUnsentPrompt) failedImages else emptyList(),
                    failedFiles = if (hasUnsentPrompt) failedFiles else emptyList(),
                    preserveUnsentOnSameContext = hasUnsentPrompt,
                    forceNetworkError = false,
                )
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "重试发送失败，请检查网络连接"
                recordTurnError(
                    sessionId = targetSid,
                    rawMessage = errMsg,
                    failedPromptText = if (hasUnsentPrompt) failedText.ifEmpty { null } else null,
                    failedImages = if (hasUnsentPrompt) failedImages else emptyList(),
                    failedFiles = if (hasUnsentPrompt) failedFiles else emptyList(),
                    preserveUnsentOnSameContext = hasUnsentPrompt,
                    forceNetworkError = true,
                )
            } finally {
                _state.update { it.copy(retryingTurn = false, draftForkingInProgress = false) }
            }
        }
    }

    fun cancelActiveTurn() = stopActiveTurn(null)

    fun restartCodexTurn(mode: SessionMode) {
        if (mode.codexOnly && mode !in _state.value.availableModes) return
        // session.cancel also clears the queue. Only offer this for an unqueued, active Codex turn.
        if (!_state.value.canRestartCodexTurn) return
        stopActiveTurn(mode)
    }

    private fun reportContinuationFailure(sessionId: String, hostId: String?) {
        _state.update { s ->
            if (!s.isActiveSession(sessionId, hostId)) s
            else s.copy(promptErrorText = "本轮已停止，未能继续。请检查会话进度后再发送。")
        }
    }

    private fun stopActiveTurn(continueMode: SessionMode?) {
        val initial = _state.value
        val activeId = initial.activeSessionId ?: return
        val hostId = initial.effectiveActiveHostId
        val transport = transportForHost(hostId)
        if (cancellingSessionId == activeId) return
        cancellingSessionId = activeId
        recordSessionManuallyCancelled(_state.value.effectiveActiveHostId, activeId)
        val prevLiveStatus = _state.value.sessions.firstOrNull { it.id == activeId }?.liveStatusText
        _state.update { s ->
            s.copy(
                cancellingSessionId = activeId,
                promptErrorText = null,
                sessions = s.sessions.map { meta ->
                    if (meta.id == activeId) {
                        meta.copy(liveStatusText = "正在停止…")
                    } else {
                        meta
                    }
                },
            )
        }
        scope.launch {
            try {
                transport.cancelSession(activeId)
                val cancelTs = epochMillis()
                _state.update { s ->
                    if (s.effectiveActiveHostId != hostId) return@update s
                    val prevTranscript = s.transcripts[activeId]
                    val nextTranscript = prevTranscript?.let { t ->
                        val withoutPerms = if (t.pendingPermissions.isNotEmpty()) {
                            t.copy(pendingPermissions = emptyList())
                        } else {
                            t
                        }
                        withoutPerms
                            .syncPlanLifecycleWithSessionState(SessionState.IDLE)
                            .withOptimisticTurnCancelledNotice(cancelTs)
                    }
                    val updatedTranscripts = if (nextTranscript != null && nextTranscript !== prevTranscript) {
                        storeTranscriptWithLru(currentEffectiveHubId(s), activeId, nextTranscript, s)
                    } else {
                        s.transcripts
                    }
                    s.copy(
                        promptErrorText = null,
                        approvalErrorText = if (s.activeSessionId == activeId) null else s.approvalErrorText,
                        sessions = s.sessions.map { meta ->
                            if (meta.id == activeId) {
                                meta.copy(
                                    state = SessionState.IDLE,
                                    liveStatusText = null,
                                    turnStartedAt = null,
                                    queuedPrompts = null,
                                )
                            } else {
                                meta
                            }
                        },
                        transcripts = updatedTranscripts,
                    )
                }
                reconcileDesktopRunningWarmSubscriptions(_state.value.sessions)
                if (continueMode != null) {
                    // Keep the original host/session. Never send the user's unsent draft or attachments.
                    val current = _state.value
                    if (current.isActiveSession(activeId, hostId) && current.selectedEngineFamily == "codex" &&
                        current.activeSession?.engineId == current.selectedEngineId
                    ) {
                        updateModeSelection(continueMode)
                    }
                    try {
                        transport.sendPrompt(
                            sessionId = activeId,
                            text = if (continueMode == SessionMode.PLAN) {
                                "请基于现有进度，只规划剩余工作。"
                            } else {
                                "请先检查现有进度，再继续未完成的任务，避免重复执行。"
                            },
                            mode = continueMode,
                            modelId = initial.selectedModelId,
                            providerId = initial.selectedProviderId,
                            reasoningEffort = initial.selectedEffort,
                        )
                        recordSessionDispatchedPrompt(hostId, activeId)
                    } catch (ce: CancellationException) {
                        if (!isActive) throw ce
                        reportContinuationFailure(activeId, hostId)
                    } catch (_: Throwable) {
                        reportContinuationFailure(activeId, hostId)
                    }
                }
            } catch (ce: CancellationException) {
                if (!isActive) throw ce
                _state.update { s ->
                    s.copy(
                        sessions = s.sessions.map { meta ->
                            if (meta.id == activeId && meta.liveStatusText == "正在停止…") {
                                meta.copy(liveStatusText = prevLiveStatus)
                            } else {
                                meta
                            }
                        },
                        promptErrorText = "停止请求已中断，请重试",
                    )
                }
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "停止任务失败，请检查主机连接或直接在电脑终端停止"
                _state.update { s ->
                    s.copy(
                        sessions = s.sessions.map { meta ->
                            if (meta.id == activeId && meta.liveStatusText == "正在停止…") {
                                meta.copy(liveStatusText = prevLiveStatus)
                            } else {
                                meta
                            }
                        },
                        promptErrorText = errMsg,
                    )
                }
            } finally {
                if (cancellingSessionId == activeId) {
                    cancellingSessionId = null
                }
                _state.update { s ->
                    if (s.cancellingSessionId == activeId) s.copy(cancellingSessionId = null) else s
                }
            }
        }
    }

    fun cancelQueuedPrompt(index: Int) {
        cancelQueuedInternal(index = index, all = false)
    }

    fun clearQueuedPrompts() {
        cancelQueuedInternal(index = null, all = true)
    }

    fun editQueuedPrompt(index: Int, newText: String) {
        val sessionId = _state.value.activeSessionId ?: return
        val targetSession = _state.value.sessions.firstOrNull { it.id == sessionId } ?: return
        val previousQueue = targetSession.queuedPrompts.orEmpty()
        if (index !in previousQueue.indices) return
        val previousText = previousQueue[index]
        val trimmed = newText.trim()
        if (trimmed.isEmpty() || trimmed == previousText.trim()) return

        val optimisticQueue = previousQueue.mapIndexed { i, item -> if (i == index) trimmed else item }
        _state.update { s ->
            s.copy(
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                sessions = s.sessions.map { meta ->
                    if (meta.id == sessionId) {
                        meta.copy(queuedPrompts = optimisticQueue)
                    } else {
                        meta
                    }
                },
            )
        }

        scope.launch {
            try {
                val result = rpc.editQueuedPrompt(
                    sessionId = sessionId,
                    index = index,
                    text = trimmed,
                    expectedText = previousText,
                )
                val reconciled = result.queuedPrompts.takeIf { it.isNotEmpty() }
                val serverNotice = result.notice?.trim()?.takeIf { it.isNotEmpty() }
                val effectiveNotice = serverNotice ?: if (result.updated) "已更新排队消息" else null
                _state.update { s ->
                    s.copy(
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(queuedPrompts = reconciled)
                            } else {
                                meta
                            }
                        },
                    )
                }
                if (_state.value.activeSessionId == sessionId && effectiveNotice != null) {
                    showPromptNotice(effectiveNotice)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errMsg = queuedActionErrorText(t)
                _state.update { s ->
                    s.copy(
                        promptErrorText = if (s.activeSessionId == sessionId) {
                            "编辑排队消息未成功: $errMsg"
                        } else {
                            s.promptErrorText
                        },
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(queuedPrompts = previousQueue.takeIf { it.isNotEmpty() })
                            } else {
                                meta
                            }
                        },
                    )
                }
            }
        }
    }

    fun sendQueuedPromptNow(index: Int) {
        val sessionId = _state.value.activeSessionId ?: return
        if (sendingQueuedSessionId == sessionId) return
        val targetSession = _state.value.sessions.firstOrNull { it.id == sessionId } ?: return
        val previousQueue = targetSession.queuedPrompts.orEmpty()
        if (index !in previousQueue.indices) return
        val expectedText = previousQueue[index]
        val prevLiveStatus = targetSession.liveStatusText

        sendingQueuedSessionId = sessionId
        _state.update { s ->
            s.copy(
                sendingQueuedPromptSessionId = sessionId,
                sendingQueuedPromptIndex = index,
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                sessions = s.sessions.map { meta ->
                    if (meta.id == sessionId) {
                        meta.copy(
                            liveStatusText = "正在切换到该消息…",
                        )
                    } else {
                        meta
                    }
                },
            )
        }

        scope.launch {
            try {
                val result = rpc.sendQueuedPromptNow(
                    sessionId = sessionId,
                    index = index,
                    expectedText = expectedText,
                )
                val reconciled = result.queuedPrompts.takeIf { it.isNotEmpty() }
                val serverNotice = result.notice?.trim()?.takeIf { it.isNotEmpty() }
                val effectiveNotice = serverNotice ?: if (result.dispatched) "已中止当前轮次并立即发送" else null
                _state.update { s ->
                    s.copy(
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(
                                    queuedPrompts = reconciled,
                                    liveStatusText = if (result.dispatched) {
                                        if (meta.liveStatusText == "正在切换到该消息…") null else meta.liveStatusText
                                    } else {
                                        prevLiveStatus
                                    },
                                )
                            } else {
                                meta
                            }
                        },
                    )
                }
                if (_state.value.activeSessionId == sessionId && effectiveNotice != null) {
                    showPromptNotice(effectiveNotice)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errMsg = queuedActionErrorText(t)
                _state.update { s ->
                    s.copy(
                        promptErrorText = if (s.activeSessionId == sessionId) {
                            "立即发送排队消息未成功: $errMsg"
                        } else {
                            s.promptErrorText
                        },
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(
                                    queuedPrompts = previousQueue.takeIf { it.isNotEmpty() },
                                    liveStatusText = prevLiveStatus,
                                )
                            } else {
                                meta
                            }
                        },
                    )
                }
            } finally {
                if (sendingQueuedSessionId == sessionId) {
                    sendingQueuedSessionId = null
                }
                _state.update { s ->
                    if (s.sendingQueuedPromptSessionId == sessionId) {
                        s.copy(
                            sendingQueuedPromptSessionId = null,
                            sendingQueuedPromptIndex = null,
                        )
                    } else {
                        s
                    }
                }
            }
        }
    }

    private fun cancelQueuedInternal(index: Int?, all: Boolean) {
        val sessionId = _state.value.activeSessionId ?: return
        val targetSession = _state.value.sessions.firstOrNull { it.id == sessionId } ?: return
        val previousQueue = targetSession.queuedPrompts.orEmpty()
        if (previousQueue.isEmpty()) return
        if (!all && (index == null || index !in previousQueue.indices)) return

        val cancelledText = if (!all && index != null) {
            previousQueue.getOrNull(index)?.trim().orEmpty()
        } else {
            ""
        }
        val optimisticQueue = if (all) {
            emptyList()
        } else {
            previousQueue.filterIndexed { i, _ -> i != index }
        }

        _state.update { s ->
            s.copy(
                promptErrorText = null,
                promptNoticeText = null,
                promptNoticeActionLabel = null,
                promptNoticeUndoArchiveSessionId = null,
                promptNoticeRestoreDraftText = null,
                promptNoticeRestoreDraftSessionId = null,
                sessions = s.sessions.map { meta ->
                    if (meta.id == sessionId) {
                        meta.copy(queuedPrompts = optimisticQueue.takeIf { it.isNotEmpty() })
                    } else {
                        meta
                    }
                },
            )
        }

        scope.launch {
            try {
                val result = rpc.cancelQueuedPrompt(
                    sessionId = sessionId,
                    index = if (all) null else index,
                    all = all,
                )
                val reconciled = result.queuedPrompts.takeIf { it.isNotEmpty() }
                val serverNotice = result.notice?.trim()?.takeIf { it.isNotEmpty() }
                val isImagePlaceholder = cancelledText.matches(Regex("^（已发送 \\d+ 张图片）$"))
                val canOfferRestore = !all && result.removedCount > 0 && cancelledText.isNotEmpty() && !isImagePlaceholder
                val effectiveNotice = serverNotice ?: if (!all && result.removedCount > 0) "已取消排队消息" else null
                _state.update { s ->
                    s.copy(
                        promptNoticeText = if (s.activeSessionId == sessionId) effectiveNotice else s.promptNoticeText,
                        promptNoticeActionLabel = if (s.activeSessionId == sessionId) {
                            if (canOfferRestore) "放回输入框" else null
                        } else {
                            s.promptNoticeActionLabel
                        },
                        promptNoticeUndoArchiveSessionId = if (s.activeSessionId == sessionId) {
                            null
                        } else {
                            s.promptNoticeUndoArchiveSessionId
                        },
                        promptNoticeRestoreDraftText = if (s.activeSessionId == sessionId) {
                            if (canOfferRestore) cancelledText else null
                        } else {
                            s.promptNoticeRestoreDraftText
                        },
                        promptNoticeRestoreDraftSessionId = if (s.activeSessionId == sessionId) {
                            if (canOfferRestore) sessionId else null
                        } else {
                            s.promptNoticeRestoreDraftSessionId
                        },
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(queuedPrompts = reconciled)
                            } else {
                                meta
                            }
                        },
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errMsg = t.message?.takeIf { it.isNotBlank() } ?: "请检查连接后重试"
                _state.update { s ->
                    s.copy(
                        promptErrorText = if (s.activeSessionId == sessionId) {
                            "取消队列消息未成功: $errMsg"
                        } else {
                            s.promptErrorText
                        },
                        sessions = s.sessions.map { meta ->
                            if (meta.id == sessionId) {
                                meta.copy(queuedPrompts = previousQueue.takeIf { it.isNotEmpty() })
                            } else {
                                meta
                            }
                        },
                    )
                }
            }
        }
    }

    fun showPromptNotice(message: String, autoClearMs: Long = if (message.length > 48) 8_000L else 4_500L) {
        val clean = message.trim()
        if (clean.isEmpty()) return
        promptNoticeAutoClearJob?.cancel()
        _state.update { it.copy(promptNoticeText = clean, promptErrorText = null) }
        if (autoClearMs > 0L) {
            promptNoticeAutoClearJob = scope.launch {
                delay(autoClearMs)
                _state.update { s ->
                    if (s.promptNoticeText == clean) s.copy(promptNoticeText = null) else s
                }
            }
        }
    }

    fun respondApproval(
        requestId: String,
        optionId: String?,
        sessionId: String? = null,
        customInput: String? = null,
        optionIds: List<String>? = null,
    ) {
        val targetSessionId = sessionId ?: _state.value.activeSessionId ?: return
        if (_state.value.submittingApprovalRequestId == requestId) return
        markSessionRead(targetSessionId, _state.value.effectiveActiveHostId)
        val existingPerm = _state.value.transcripts[targetSessionId]?.pendingPermissions
            ?.lastOrNull { it.requestId == requestId }
        val isQuestion = existingPerm?.interactionKind == InteractionKind.QUESTION ||
            requestId.startsWith("elicit_") ||
            requestId.startsWith("tty_perm_askq_")
        _state.update {
            it.copy(
                submittingApprovalRequestId = requestId,
                approvalErrorText = null,
            )
        }
        scope.launch {
            try {
                rpc.respondApproval(
                    sessionId = targetSessionId,
                    requestId = requestId,
                    optionId = optionId,
                    customInput = customInput,
                    optionIds = optionIds,
                )
                _state.update { s ->
                    val prev = s.transcripts[targetSessionId]
                    val updatedTranscript = prev?.copy(
                        pendingPermissions = prev.pendingPermissions.filterNot {
                            it.requestId == requestId ||
                                (requestId.startsWith("tty_perm_") && it.requestId.startsWith("tty_perm_"))
                        },
                    )
                    val updatedTranscripts = if (updatedTranscript != null) {
                        storeTranscriptWithLru(currentEffectiveHubId(s), targetSessionId, updatedTranscript, s)
                    } else {
                        s.transcripts
                    }
                    // Only optimistically transition WAITING_PERMISSION -> RUNNING when NO follow-up
                    // prompt (e.g. Q2 of a multi-question ask_question elicitation) is already queued!
                    val stillHasPending = updatedTranscript?.pendingPermissions?.isNotEmpty() == true
                    val updatedSessions = if (stillHasPending) {
                        s.sessions
                    } else {
                        s.sessions.map { meta ->
                            if (meta.id == targetSessionId && meta.state == SessionState.WAITING_PERMISSION) {
                                meta.copy(
                                    state = SessionState.RUNNING,
                                    liveStatusText = if (isQuestion) "已提交回答，继续执行中…" else "已提交确认，继续执行中…",
                                )
                            } else {
                                meta
                            }
                        }
                    }
                    s.copy(
                        submittingApprovalRequestId = if (s.submittingApprovalRequestId == requestId) null else s.submittingApprovalRequestId,
                        approvalErrorText = if (s.activeSessionId == targetSessionId) null else s.approvalErrorText,
                        sessions = updatedSessions,
                        transcripts = updatedTranscripts,
                    )
                }
            } catch (ce: CancellationException) {
                _state.update { s ->
                    if (s.submittingApprovalRequestId == requestId) s.copy(submittingApprovalRequestId = null) else s
                }
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() }
                    ?: if (isQuestion) "回答提交未成功，请重试…" else "确认提交未成功，正在同步最新状态…"
                _state.update { s ->
                    s.copy(
                        submittingApprovalRequestId = if (s.submittingApprovalRequestId == requestId) null else s.submittingApprovalRequestId,
                        approvalErrorText = if (s.activeSessionId == targetSessionId) msg else s.approvalErrorText,
                    )
                }
                // Immediately re-sync terminal & session events if user is still viewing this session
                if (_state.value.activeSessionId == targetSessionId) {
                    runCatching { subscribeAndCatchUp(targetSessionId) }
                }
            }
        }
    }

    fun browseDirectory(path: String = _state.value.currentBrowsePath.ifEmpty { _state.value.selectedWorkspacePath }) {
        if (path.isBlank()) return
        val reqToken = ++fsRequestToken
        lastFailedFsEntry = null
        lastFailedFsDirPath = null
        _state.update {
            val changingPath = it.currentBrowsePath != path
            it.copy(
                currentBrowsePath = path,
                dirEntries = if (changingPath) emptyList() else it.dirEntries,
                openedFilePath = if (changingPath) null else it.openedFilePath,
                openedFileContent = if (changingPath) null else it.openedFileContent,
                fsLoading = true,
                fsError = null,
            )
        }
        scope.launch {
            try {
                val res = rpc.listDirectory(path)
                if (reqToken != fsRequestToken) return@launch
                _state.update {
                    it.copy(
                        currentBrowsePath = res.path,
                        dirEntries = res.entries,
                        openedFilePath = null,
                        openedFileContent = null,
                        fsLoading = false,
                        fsError = null,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (reqToken != fsRequestToken) return@launch
                lastFailedFsDirPath = path
                lastFailedFsEntry = null
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "请检查主机连接后重试"
                _state.update {
                    it.copy(
                        fsLoading = false,
                        fsError = "无法读取目录：$msg",
                    )
                }
            }
        }
    }

    fun navigateUpDirectory() {
        val state = _state.value
        if (!state.canNavigateUpInFileBrowser) return
        val cur = state.currentBrowsePath.trimEnd('/')
        val parent = cur.substringBeforeLast('/', "")
        if (parent.isNotEmpty()) {
            browseDirectory(parent)
        }
    }

    fun createWorkspaceSubdirectory(
        parentPath: String,
        name: String,
        onSuccess: (() -> Unit)? = null,
    ) {
        val targetParent = parentPath.trim().ifBlank { _state.value.currentBrowsePath.trim() }
        val cleanName = name.trim()
        if (targetParent.isBlank() || cleanName.isBlank()) {
            _state.update { it.copy(fsError = "请输入文件夹名称") }
            return
        }
        _state.update { it.copy(fsLoading = true, fsError = null) }
        scope.launch {
            try {
                val res = rpc.createDirectory(targetParent, cleanName)
                val updatedWorkspaces = res.workspaces
                if (updatedWorkspaces != null) {
                    val hostId = _state.value.effectiveActiveHostId
                    _state.update { s ->
                        val nextConnected = if (hostId != null && s.connectedHosts.containsKey(hostId)) {
                            s.connectedHosts + (hostId to s.connectedHosts.getValue(hostId).copy(workspaces = updatedWorkspaces))
                        } else {
                            s.connectedHosts
                        }
                        s.copy(
                            workspaces = updatedWorkspaces,
                            connectedHosts = nextConnected,
                            fsError = null,
                        )
                    }
                }
                browseDirectory(targetParent)
                onSuccess?.invoke()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: "新建文件夹失败"
                _state.update {
                    it.copy(
                        fsLoading = false,
                        fsError = "无法新建文件夹：$msg",
                    )
                }
            }
        }
    }

    fun openEntry(entry: FsEntry) {
        if (entry.isDirectory) {
            browseDirectory(entry.path)
        } else if (isPreviewImagePath(entry.path)) {
            // A directory entry is already a path. '#' and '%' here are literal filename characters.
            openFilePreview(entry.path, ParsedLocalFileLink(entry.path), null, false)
        } else {
            val reqToken = ++fsRequestToken
            lastFailedFsEntry = null
            lastFailedFsDirPath = null
            _state.update { it.copy(fsLoading = true, fsError = null) }
            scope.launch {
                try {
                    val res = rpc.readFile(entry.path)
                    if (reqToken != fsRequestToken) return@launch
                    _state.update {
                        it.copy(
                            openedFilePath = res.path,
                            openedFileContent = res.content,
                            fsLoading = false,
                            fsError = null,
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (reqToken != fsRequestToken) return@launch
                    lastFailedFsEntry = entry
                    lastFailedFsDirPath = null
                    val msg = t.message?.takeIf { it.isNotBlank() } ?: "请检查主机连接后重试"
                    _state.update {
                        it.copy(
                            fsLoading = false,
                            fsError = "无法读取文件：$msg",
                        )
                    }
                }
            }
        }
    }

    fun retryLastFsOperation() {
        val failedEntry = lastFailedFsEntry
        if (failedEntry != null) {
            openEntry(failedEntry)
            return
        }
        val targetDir = lastFailedFsDirPath?.takeIf { it.isNotBlank() }
            ?: _state.value.currentBrowsePath.ifBlank { _state.value.selectedWorkspacePath }
        if (targetDir.isNotBlank()) {
            browseDirectory(targetDir)
        }
    }

    fun closeOpenedFile() {
        lastFailedFsEntry = null
        _state.update { it.copy(openedFilePath = null, openedFileContent = null, fsError = null) }
    }

    // -------------------------------------------------------------------------
    // GitHub Release Update Checker & Desktop One-Click DMG Updater
    // -------------------------------------------------------------------------

    fun checkForAppUpdates(
        manual: Boolean = false,
        openDialog: Boolean = false,
    ) {
        val snap = _state.value.appUpdate
        val nowMs = epochMillis()
        if (snap.installing) {
            if (openDialog) {
                _state.update {
                    it.copy(
                        appUpdate = it.appUpdate.copy(
                            showUpdateDialog = true,
                            installMinimized = false,
                        ),
                    )
                }
            }
            return
        }
        if (snap.checking) {
            if (openDialog) {
                _state.update { it.copy(appUpdate = it.appUpdate.copy(showUpdateDialog = true)) }
            }
            return
        }
        if (!manual && snap.lastCheckedAtMs > 0L && (nowMs - snap.lastCheckedAtMs) in 0L until APP_UPDATE_CHECK_INTERVAL_MS) {
            return
        }
        appUpdateCheckJob?.cancel()
        val curVerStr = currentAppVersionString()
        val curSemVer = currentAppSemVer()
        _state.update {
            it.copy(
                appUpdate = it.appUpdate.copy(
                    currentVersion = curVerStr,
                    checking = true,
                    checkError = if (manual) null else it.appUpdate.checkError,
                    showUpdateDialog = if (openDialog) true else it.appUpdate.showUpdateDialog,
                ),
            )
        }
        appUpdateCheckJob = scope.launch {
            val appleStorePayload = fetchAppleAppStoreLookupPayload().getOrNull()
            val appleStoreListing = appleStorePayload
                ?.takeIf { it.supported }
                ?.jsonBody
                ?.let { parseAppStoreLookupJson(it, expectedBundleId = appleStorePayload.bundleId) }
            val skipGitHubFetch = appleStorePayload?.supported == true && (
                appleStorePayload.installChannel == IosInstallChannel.APP_STORE ||
                    (appleStoreListing != null && curSemVer != null && appleStoreListing.version > curSemVer)
                )
            val githubResult = if (skipGitHubFetch) {
                null
            } else {
                fetchLatestGitHubReleasePayload(
                    apiUrl = LEWORK_RELEASES_API_URL,
                    fallbackWebUrl = LEWORK_RELEASES_LATEST_WEB_URL,
                )
            }
            val checkedAt = epochMillis()
            val outcome = resolveAppUpdateCheck(
                currentVersion = curSemVer,
                githubResult = githubResult,
                appleStorePayload = appleStorePayload,
            )
            if (outcome.errorMessage == null) {
                val release = outcome.release
                logRuntimeEvent(
                    "UPDATE",
                    "checked manual=$manual current=$curVerStr latest=${release?.tagName ?: "none"} " +
                        "hasUpdate=${outcome.hasUpdate} source=${outcome.sourceSummary} " +
                        "dest=${release?.destinationKind ?: AppUpdateDestinationKind.GITHUB_RELEASE}",
                )
                _state.update { s ->
                    val prev = s.appUpdate
                    val nextDismissed = if (release != null && prev.dismissedTag == release.tagName) {
                        prev.dismissedTag
                    } else {
                        null
                    }
                    s.copy(
                        appUpdate = prev.copy(
                            currentVersion = curVerStr,
                            checking = false,
                            latestRelease = release,
                            hasUpdate = outcome.hasUpdate,
                            dismissedTag = nextDismissed,
                            lastCheckedAtMs = checkedAt,
                            manualCheckSeq = if (manual) prev.manualCheckSeq + 1 else prev.manualCheckSeq,
                            checkError = null,
                            showUpdateDialog = if (openDialog) true else prev.showUpdateDialog,
                        ),
                    )
                }
            } else {
                if (manual) {
                    logRuntimeEvent("UPDATE", "manual check failed err=${outcome.errorMessage}")
                }
                _state.update { s ->
                    val prev = s.appUpdate
                    s.copy(
                        appUpdate = prev.copy(
                            currentVersion = curVerStr,
                            checking = false,
                            lastCheckedAtMs = if (manual) checkedAt else prev.lastCheckedAtMs,
                            manualCheckSeq = if (manual) prev.manualCheckSeq + 1 else prev.manualCheckSeq,
                            checkError = if (manual) outcome.errorMessage else prev.checkError,
                        ),
                    )
                }
            }
        }
    }

    fun openAppUpdateDialog() {
        _state.update { cur ->
            val prev = cur.appUpdate
            cur.copy(
                appUpdate = prev.copy(
                    currentVersion = currentAppVersionString(),
                    showUpdateDialog = true,
                    installMinimized = false,
                    installError = if (prev.installMinimized) prev.installError else null,
                ),
            )
        }
        if (_state.value.appUpdate.latestRelease == null) {
            checkForAppUpdates(manual = true, openDialog = true)
        }
    }

    fun minimizeAppUpdateDialog() {
        _state.update { cur ->
            val prev = cur.appUpdate
            cur.copy(
                appUpdate = prev.copy(
                    showUpdateDialog = false,
                    installMinimized = prev.installing || prev.installMinimized,
                ),
            )
        }
    }

    fun closeAppUpdateDialog() {
        _state.update { cur ->
            val prev = cur.appUpdate
            if (prev.installing) {
                cur.copy(
                    appUpdate = prev.copy(
                        showUpdateDialog = false,
                        installMinimized = true,
                    ),
                )
            } else {
                cur.copy(
                    appUpdate = prev.copy(
                        showUpdateDialog = false,
                        installMinimized = false,
                        installError = null,
                    ),
                )
            }
        }
    }

    fun dismissMinimizedAppUpdateBar() {
        _state.update { cur ->
            val prev = cur.appUpdate
            if (prev.installing) {
                cur
            } else {
                cur.copy(
                    appUpdate = prev.copy(
                        installMinimized = false,
                        installError = null,
                    ),
                )
            }
        }
    }

    fun dismissAppUpdateReminder() {
        val tag = _state.value.appUpdate.latestRelease?.tagName ?: return
        _state.update {
            it.copy(
                appUpdate = it.appUpdate.copy(
                    dismissedTag = tag,
                    showUpdateDialog = false,
                    installMinimized = false,
                ),
            )
        }
        persistCurrentPrefs()
    }

    fun openLatestReleasePage() {
        val url = _state.value.appUpdate.latestRelease?.htmlUrl ?: LEWORK_RELEASES_LATEST_WEB_URL
        if (isSafeExternalLink(url)) {
            openExternalUrl(url)
        }
    }

    fun startAppUpdateAction() {
        val st = _state.value.appUpdate
        val release = st.latestRelease ?: return
        if (st.installing) return

        val macDmg = release.macDmgAsset
        if (isDesktopPlatform() && canInstallDesktopDmgUpdate() && macDmg != null) {
            startInAppUpdateInstall(
                fileName = macDmg.name,
                logPlatform = "desktop",
                fallbackError = "自动安装更新失败，可点击「GitHub 发布页」手动下载",
            ) { onProgress ->
                installDesktopDmgUpdate(
                    downloadUrl = macDmg.downloadUrl,
                    expectedFileName = macDmg.name,
                    expectedSha256 = macDmg.sha256,
                    checksumsUrl = release.checksumsUrl,
                    onProgress = onProgress,
                )
            }
            return
        }

        val androidApk = release.androidApkAsset
        if (!isDesktopPlatform() && canInstallAndroidApkUpdate() && androidApk != null) {
            startInAppUpdateInstall(
                fileName = androidApk.name,
                logPlatform = "android",
                fallbackError = "自动下载安装失败，可点击「GitHub 发布页」手动下载",
            ) { onProgress ->
                installAndroidApkUpdate(
                    downloadUrl = androidApk.downloadUrl,
                    expectedFileName = androidApk.name,
                    expectedSha256 = androidApk.sha256,
                    checksumsUrl = release.checksumsUrl,
                    onProgress = onProgress,
                )
            }
            return
        }

        if (release.destinationKind == AppUpdateDestinationKind.APPLE_APP_STORE ||
            release.destinationKind == AppUpdateDestinationKind.APPLE_TESTFLIGHT
        ) {
            val launched = openIosAppUpdateDestination(
                IosAppUpdateLaunchRequest(
                    destination = release.destinationKind,
                    appStoreUrl = release.appStoreUrl,
                    testFlightUrl = release.testFlightUrl,
                    appleAppId = release.appleAppId,
                    fallbackWebUrl = release.htmlUrl,
                ),
            )
            if (launched) return
        }

        val isAndroid = platformName().contains("android", ignoreCase = true)
        val targetUrl = when {
            isAndroid && release.androidApkAsset != null -> release.androidApkAsset.downloadUrl
            release.destinationKind == AppUpdateDestinationKind.APPLE_APP_STORE && release.appStoreUrl != null -> release.appStoreUrl
            else -> release.htmlUrl
        }
        if (isSafeExternalLink(targetUrl)) {
            openExternalUrl(targetUrl)
        }
    }

    fun cancelAppUpdateInstall() {
        val job = appUpdateInstallJob
        appUpdateInstallJob = null
        job?.cancel()
        _state.update { cur ->
            if (!cur.appUpdate.installing) {
                cur
            } else {
                cur.copy(
                    appUpdate = cur.appUpdate.copy(
                        installing = false,
                        installProgressFraction = null,
                        installStatusText = "已取消下载更新",
                        installError = null,
                        installMinimized = false,
                    ),
                )
            }
        }
    }

    private fun startInAppUpdateInstall(
        fileName: String,
        logPlatform: String,
        fallbackError: String,
        installer: suspend (onProgress: (fraction: Float?, statusText: String) -> Unit) -> Result<String>,
    ) {
        appUpdateInstallJob?.cancel()
        _state.update {
            it.copy(
                appUpdate = it.appUpdate.copy(
                    installing = true,
                    installProgressFraction = 0f,
                    installStatusText = "正在准备下载 $fileName…",
                    installError = null,
                    installMinimized = false,
                ),
            )
        }
        appUpdateInstallJob = scope.launch {
            val res = installer { fraction, statusText ->
                _state.update { cur ->
                    cur.copy(
                        appUpdate = cur.appUpdate.copy(
                            installProgressFraction = fraction,
                            installStatusText = statusText,
                        ),
                    )
                }
            }
            res.onSuccess { doneMsg ->
                _state.update { cur ->
                    cur.copy(
                        appUpdate = cur.appUpdate.copy(
                            installing = false,
                            installProgressFraction = 1f,
                            installStatusText = doneMsg,
                            installError = null,
                        ),
                    )
                }
            }.onFailure { err ->
                val errMsg = err.message?.takeIf { it.isNotBlank() } ?: fallbackError
                logRuntimeEvent("UPDATE", "$logPlatform install failed err=$errMsg")
                _state.update { cur ->
                    cur.copy(
                        appUpdate = cur.appUpdate.copy(
                            installing = false,
                            installProgressFraction = null,
                            installStatusText = null,
                            installError = errMsg,
                        ),
                    )
                }
            }
        }
    }

    private fun resolveTargetHostAndTransport(hubId: String?): Pair<String, HubTransport>? {
        val targetId = hubId?.trim() ?: _state.value.effectiveActiveHostId ?: return null
        val host = _state.value.connectedHosts[targetId] ?: return null
        if (!host.isOnline || host.viewerRole != ViewerRole.OWNER) return null
        val transport = hostPool.transportFor(targetId) ?: return null
        return targetId to transport
    }

    private fun handleHostHubUpdateChanged(hubId: String, status: HubUpdateStatus) {
        if (!isHostOwner(hubId)) return
        _state.update { s ->
            val prev = s.hubUpdateStates[hubId] ?: HostHubUpdateUiState()
            val nextRestartingTo = when (status.phase) {
                HubUpdatePhase.RESTARTING -> status.latestVersion ?: prev.restartingToVersion
                HubUpdatePhase.UP_TO_DATE, HubUpdatePhase.ROLLED_BACK, HubUpdatePhase.FAILED, HubUpdatePhase.IDLE -> null
                else -> prev.restartingToVersion
            }
            val nextRestartingFrom = when (status.phase) {
                HubUpdatePhase.RESTARTING -> status.currentVersion
                HubUpdatePhase.UP_TO_DATE, HubUpdatePhase.ROLLED_BACK, HubUpdatePhase.FAILED, HubUpdatePhase.IDLE -> null
                else -> prev.restartingFromVersion
            }
            val nextNotice = when (status.phase) {
                HubUpdatePhase.UP_TO_DATE -> status.message ?: prev.actionNotice
                HubUpdatePhase.RESTARTING -> status.message ?: "主机正在重启升级，连接将自动恢复…"
                else -> prev.actionNotice
            }
            val nextError = when (status.phase) {
                HubUpdatePhase.FAILED, HubUpdatePhase.ROLLED_BACK -> status.error ?: status.message
                HubUpdatePhase.DOWNLOADING, HubUpdatePhase.VERIFYING, HubUpdatePhase.STAGING,
                HubUpdatePhase.WAITING_IDLE, HubUpdatePhase.RESTARTING, HubUpdatePhase.UP_TO_DATE -> null
                else -> prev.actionError
            }
            val updatedEntry = prev.copy(
                status = status,
                busy = false,
                actionError = nextError,
                actionNotice = nextNotice,
                restartingFromVersion = nextRestartingFrom,
                restartingToVersion = nextRestartingTo,
            )
            val updatedHost = s.connectedHosts[hubId]?.copy(hubUpdateStatus = status)
            s.copy(
                hubUpdateStates = s.hubUpdateStates + (hubId to updatedEntry),
                connectedHosts = if (updatedHost != null) s.connectedHosts + (hubId to updatedHost) else s.connectedHosts,
            )
        }
    }

    private fun reconcilePostUpgradeReconnect(hubId: String, connectedVersion: String) {
        val prev = _state.value.hubUpdateStates[hubId] ?: return
        val expectedTo = prev.restartingToVersion?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() } ?: return
        val actual = connectedVersion.trim().removePrefix("v")
        val upgraded = actual == expectedTo || actual.startsWith("$expectedTo-") || actual.startsWith("$expectedTo+")
        _state.update { s ->
            val cur = s.hubUpdateStates[hubId] ?: prev
            val next = if (upgraded) {
                cur.copy(
                    busy = false,
                    actionError = null,
                    actionNotice = "主机已成功升级至 v$actual",
                    restartingFromVersion = null,
                    restartingToVersion = null,
                )
            } else {
                cur.copy(
                    busy = false,
                    restartingFromVersion = null,
                    restartingToVersion = null,
                )
            }
            s.copy(hubUpdateStates = s.hubUpdateStates + (hubId to next))
        }
    }

    fun refreshHubUpdateStatus(hubId: String? = null, silent: Boolean = true) {
        val (targetId, transport) = resolveTargetHostAndTransport(hubId) ?: return
        scope.launch {
            if (!silent) {
                _state.update { s ->
                    val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                    s.copy(hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = true, actionError = null)))
                }
            }
            runCatching { transport.fetchHubUpdateStatus() }
                .onSuccess { status ->
                    handleHostHubUpdateChanged(targetId, status)
                }
                .onFailure { err ->
                    if (!silent) {
                        val msg = err.message?.takeIf { it.isNotBlank() } ?: "未能读取主机更新状态"
                        _state.update { s ->
                            val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                            s.copy(
                                hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = false, actionError = msg)),
                            )
                        }
                    }
                }
        }
    }

    fun checkForHubUpdate(hubId: String? = null, force: Boolean = true) {
        val (targetId, transport) = resolveTargetHostAndTransport(hubId) ?: return
        scope.launch {
            _state.update { s ->
                val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                s.copy(
                    hubUpdateStates = s.hubUpdateStates + (
                        targetId to cur.copy(
                            busy = true,
                            actionError = null,
                            actionNotice = null,
                        )
                        ),
                )
            }
            runCatching { transport.checkHubUpdate(force = force) }
                .onSuccess { status ->
                    handleHostHubUpdateChanged(targetId, status)
                }
                .onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "检查主机更新失败，请稍后重试"
                    _state.update { s ->
                        val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                        s.copy(
                            hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = false, actionError = msg)),
                        )
                    }
                }
        }
    }

    fun applyHubUpdate(
        hubId: String? = null,
        mode: HubUpdateApplyMode = HubUpdateApplyMode.NOW,
        forceWhenBusy: Boolean = false,
    ) {
        val (targetId, transport) = resolveTargetHostAndTransport(hubId) ?: return
        scope.launch {
            _state.update { s ->
                val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                s.copy(
                    hubUpdateStates = s.hubUpdateStates + (
                        targetId to cur.copy(
                            busy = true,
                            actionError = null,
                            actionNotice = null,
                        )
                        ),
                )
            }
            runCatching { transport.applyHubUpdate(mode = mode, forceWhenBusy = forceWhenBusy) }
                .onSuccess { status ->
                    handleHostHubUpdateChanged(targetId, status)
                }
                .onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "触发主机升级失败"
                    _state.update { s ->
                        val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                        s.copy(
                            hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = false, actionError = msg)),
                        )
                    }
                }
        }
    }

    fun cancelHubUpdate(hubId: String? = null) {
        val (targetId, transport) = resolveTargetHostAndTransport(hubId) ?: return
        scope.launch {
            _state.update { s ->
                val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                s.copy(hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = true, actionError = null)))
            }
            runCatching { transport.cancelHubUpdate() }
                .onSuccess { status ->
                    handleHostHubUpdateChanged(targetId, status)
                }
                .onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "取消主机升级失败"
                    _state.update { s ->
                        val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                        s.copy(
                            hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = false, actionError = msg)),
                        )
                    }
                }
        }
    }

    fun configureHubAutoUpdate(hubId: String? = null, enabled: Boolean) {
        val (targetId, transport) = resolveTargetHostAndTransport(hubId) ?: return
        scope.launch {
            _state.update { s ->
                val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                s.copy(hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = true, actionError = null)))
            }
            runCatching { transport.configureHubUpdate(autoUpdateOnIdle = enabled) }
                .onSuccess { status ->
                    handleHostHubUpdateChanged(targetId, status)
                }
                .onFailure { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() } ?: "保存主机自动更新设置失败"
                    _state.update { s ->
                        val cur = s.hubUpdateStates[targetId] ?: HostHubUpdateUiState()
                        s.copy(
                            hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(busy = false, actionError = msg)),
                        )
                    }
                }
        }
    }

    fun clearHubUpdateFeedback(hubId: String? = null) {
        val targetId = hubId?.trim()?.takeIf { it.isNotEmpty() } ?: _state.value.effectiveActiveHostId ?: return
        _state.update { s ->
            val cur = s.hubUpdateStates[targetId] ?: return@update s
            s.copy(
                hubUpdateStates = s.hubUpdateStates + (targetId to cur.copy(actionError = null, actionNotice = null)),
            )
        }
    }

    fun openLinkedFilePreview(
        rawTarget: String,
        baseDirectory: String? = null,
        pushToStack: Boolean = false,
        hostId: String? = null,
    ) {
        val parsed = parseLocalFileLink(rawTarget) ?: return
        openFilePreview(rawTarget, parsed, baseDirectory, pushToStack, hostId)
    }

    private fun openFilePreview(
        rawTarget: String,
        parsed: ParsedLocalFileLink,
        baseDirectory: String?,
        pushToStack: Boolean,
        hostId: String? = null,
    ) {
        val snap = _state.value
        val effectiveBase = baseDirectory?.takeIf { it.isNotBlank() }
            ?: snap.activeSession?.cwd?.takeIf { it.isNotBlank() }
            ?: snap.activeWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: snap.selectedWorkspacePath.takeIf { it.isNotBlank() }
        val resolvedPath = resolveLocalFilePath(parsed.path, effectiveBase)
        val displayName = resolvedPath.trimEnd('/').substringAfterLast('/').ifBlank { resolvedPath }

        val sourceHost = hostId ?: (if (pushToStack) snap.filePreviewStack.lastOrNull()?.hostId else null)
            ?: snap.effectiveActiveHostId
        val initialEntry = LinkedFilePreviewEntry(
            hostId = sourceHost,
            rawTarget = rawTarget,
            resolvedPath = resolvedPath,
            displayName = displayName,
            startLine = parsed.startLine,
            endLine = parsed.endLine,
            loading = true,
        )

        filePreviewJob?.cancel()
        val reqToken = ++filePreviewRequestToken
        _state.update { s ->
            val nextStack = if (pushToStack && s.filePreviewStack.isNotEmpty()) {
                (s.filePreviewStack + initialEntry).takeLast(16)
            } else {
                listOf(initialEntry)
            }
            s.copy(filePreviewStack = nextStack)
        }

        val previewRpc = if (sourceHost == null || sourceHost == snap.effectiveActiveHostId) rpc else hostPool.transportFor(sourceHost)
        filePreviewJob = scope.launch {
            try {
                checkNotNull(previewRpc) { "专题所在主机已断开连接，请重新连接后再试。" }
                val res = previewRpc.readFile(resolvedPath)
                val image = res.imageBase64
                val expectedImage = isPreviewImagePath(resolvedPath)
                val isBinary = expectedImage || image != null || res.content.indexOf('\u0000') >= 0
                var companionPath: String? = null
                var companionContent: String? = null
                var companionTruncated = false

                if (!isBinary && isHtmlExtension(fileExtensionOf(res.path))) {
                    for (candidate in companionMarkdownCandidates(res.path)) {
                        val companionRes = try {
                            previewRpc.readFile(candidate)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                        if (companionRes != null && companionRes.content.isNotBlank()) {
                            companionPath = companionRes.path
                            companionContent = companionRes.content
                            companionTruncated = companionRes.truncated
                            break
                        }
                    }
                }

                if (filePreviewRequestToken != reqToken) return@launch
                _state.update { s ->
                    val top = s.filePreviewStack.lastOrNull() ?: return@update s
                    if (top.resolvedPath != resolvedPath) return@update s
                    val loaded = top.copy(
                        resolvedPath = res.path,
                        displayName = res.path.trimEnd('/').substringAfterLast('/').ifBlank { top.displayName },
                        content = if (isBinary) null else res.content,
                        truncated = res.truncated,
                        isBinary = isBinary,
                        imageBase64 = image,
                        companionMarkdownPath = companionPath,
                        companionMarkdownContent = companionContent,
                        companionMarkdownTruncated = companionTruncated,
                        loading = false,
                        error = when {
                            expectedImage && image == null -> "请更新 Lework Hub 主机后再预览图片。"
                            image != null && (res.truncated || image.isBlank()) -> "图片读取不完整，请重试。"
                            else -> null
                        },
                    )
                    s.copy(filePreviewStack = s.filePreviewStack.dropLast(1) + loaded)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (filePreviewRequestToken != reqToken) return@launch
                val errText = t.message?.takeIf { it.isNotBlank() } ?: "无法读取文件，请确认文件存在且位于可访问目录内"
                _state.update { s ->
                    val top = s.filePreviewStack.lastOrNull() ?: return@update s
                    if (top.resolvedPath != resolvedPath) return@update s
                    val failed = top.copy(
                        loading = false,
                        error = errText,
                    )
                    s.copy(filePreviewStack = s.filePreviewStack.dropLast(1) + failed)
                }
            }
        }
    }

    fun navigateBackFilePreview() {
        filePreviewJob?.cancel()
        filePreviewRequestToken++
        _state.update { s ->
            if (s.filePreviewStack.size <= 1) {
                s
            } else {
                s.copy(filePreviewStack = s.filePreviewStack.dropLast(1))
            }
        }
    }

    fun closeFilePreview() {
        filePreviewJob?.cancel()
        filePreviewRequestToken++
        _state.update { it.copy(filePreviewStack = emptyList()) }
    }

    internal fun clearInlineImageThumbnailCache() {
        inlineImageThumbnailCache.clear()
        inlineThumbnailUnsupportedHosts.clear()
        val running = inlineImageThumbnailInFlight.values.toList()
        inlineImageThumbnailInFlight.clear()
        running.forEach { it.cancel() }
    }

    private fun resolveInlineImageThumbnailTarget(
        rawTarget: String,
        baseDirectory: String?,
    ): Pair<String, String>? {
        val parsed = parseLocalFileLink(rawTarget) ?: return null
        val snap = _state.value
        val effectiveBase = baseDirectory?.takeIf { it.isNotBlank() }
            ?: snap.activeSession?.cwd?.takeIf { it.isNotBlank() }
            ?: snap.activeWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: snap.selectedWorkspacePath.takeIf { it.isNotBlank() }
        val resolvedPath = resolveLocalFilePath(parsed.path, effectiveBase)
        if (!isPreviewImagePath(resolvedPath)) return null
        val isAbsoluteLike = resolvedPath.startsWith("/") ||
            resolvedPath.startsWith("~/") ||
            (resolvedPath.length >= 3 && resolvedPath[0].isLetter() && resolvedPath[1] == ':' &&
                (resolvedPath[2] == '/' || resolvedPath[2] == '\\'))
        if (!isAbsoluteLike) return null
        val hostScope = snap.effectiveActiveHostId?.takeIf { it.isNotBlank() }
            ?: snap.hub?.id?.takeIf { it.isNotBlank() }
            ?: "default"
        return hostScope to resolvedPath
    }

    private fun putInlineThumbnailCache(key: String, value: MarkdownImageThumbnailState) {
        inlineImageThumbnailCache.remove(key)
        while (inlineImageThumbnailCache.size >= 64) {
            val eldest = inlineImageThumbnailCache.keys.firstOrNull() ?: break
            inlineImageThumbnailCache.remove(eldest)
        }
        inlineImageThumbnailCache[key] = value
    }

    internal fun getCachedInlineImageThumbnail(
        rawTarget: String,
        baseDirectory: String? = null,
    ): MarkdownImageThumbnailState? {
        val (hostScope, resolvedPath) = resolveInlineImageThumbnailTarget(rawTarget, baseDirectory)
            ?: return MarkdownImageThumbnailState.FallbackLink
        if (hostScope in inlineThumbnailUnsupportedHosts) {
            return MarkdownImageThumbnailState.FallbackLink
        }
        return inlineImageThumbnailCache["$hostScope\u0000$resolvedPath"]
    }

    internal suspend fun loadInlineImageThumbnail(
        rawTarget: String,
        baseDirectory: String? = null,
    ): MarkdownImageThumbnailState {
        val (hostScope, resolvedPath) = resolveInlineImageThumbnailTarget(rawTarget, baseDirectory)
            ?: return MarkdownImageThumbnailState.FallbackLink
        if (hostScope in inlineThumbnailUnsupportedHosts) {
            return MarkdownImageThumbnailState.FallbackLink
        }
        val cacheKey = "$hostScope\u0000$resolvedPath"
        inlineImageThumbnailCache[cacheKey]?.let { return it }

        val existing = inlineImageThumbnailInFlight[cacheKey]
        if (existing != null && !existing.isCancelled) {
            return existing.await()
        }

        val previewRpc = rpc
        val deferred = scope.async {
            try {
                val res = previewRpc.readImageThumbnail(resolvedPath)
                val image = res.imageBase64?.takeIf { it.isNotBlank() }
                val next = when {
                    image != null && !res.truncated -> MarkdownImageThumbnailState.Loaded(image)
                    image == null && res.content.isNotEmpty() -> {
                        // Older Hub ignored `imageThumbnail` and returned text bytes; skip future auto-fetches on this host.
                        inlineThumbnailUnsupportedHosts.add(hostScope)
                        MarkdownImageThumbnailState.FallbackLink
                    }
                    else -> MarkdownImageThumbnailState.FallbackLink
                }
                putInlineThumbnailCache(cacheKey, next)
                next
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (_state.value.connectionStatus == ConnectionStatus.CONNECTED) {
                    putInlineThumbnailCache(cacheKey, MarkdownImageThumbnailState.FallbackLink)
                }
                MarkdownImageThumbnailState.FallbackLink
            } finally {
                if (inlineImageThumbnailInFlight[cacheKey] === coroutineContext[Job]) {
                    inlineImageThumbnailInFlight.remove(cacheKey)
                }
            }
        }
        inlineImageThumbnailInFlight[cacheKey] = deferred
        return deferred.await()
    }

    private suspend fun subscribeAndCatchUp(
        sessionId: String,
        targetHostId: String? = _state.value.effectiveActiveHostId,
        preAcquiredCatchUpToken: Long? = null,
    ) {
        val reqToken = subscribeSeqToken
        val effectiveHubId = targetHostId?.takeIf { it.isNotBlank() } ?: currentEffectiveHubId()
        val targetTransport = transportForHost(targetHostId)
        val key = HostSessionKey(effectiveHubId, sessionId)
        val catchUpToken = preAcquiredCatchUpToken ?: run {
            flushPendingDeltasFor(effectiveHubId, sessionId)
            beginCatchUp(key)
        }
        var finishedCatchUp = false
        try {
            awaitPendingUnsubscribe(key)
            val existing = cachedTranscriptFor(effectiveHubId, sessionId)
            val beforeSubscribe = _state.value.activeSession
            val existingLastSeq = existing?.lastSeq
            val initialAfterSeq = if (existingLastSeq == null || existingLastSeq < 0 || existing.hasMoreAfter) {
                -1
            } else {
                existingLastSeq
            }
            var isInitialLoad = initialAfterSeq < 0
            hostPool.markSubscribed(effectiveHubId, sessionId)
            var snap = targetTransport.subscribeSession(
                sessionId = sessionId,
                afterSeq = initialAfterSeq,
                limit = if (isInitialLoad) 220 else null,
            )

            // If Hub restarted or handed a `host:*` session back to disk transcript inspection with a lower
            // `lastSeq` than the client's cached `lastSeq`, reload the authoritative tail window immediately
            // so new events are never masked by a stale high-water mark.
            if (!isInitialLoad && existingLastSeq != null && snap.session.lastSeq >= 0 && snap.session.lastSeq < existingLastSeq) {
                isInitialLoad = true
                snap = targetTransport.subscribeSession(
                    sessionId = sessionId,
                    afterSeq = -1,
                    limit = 220,
                )
            }

            // A bounded catch-up can omit a prefix. Rebuild from the returned tail so
            // scrolling back can fetch the gap via earliestSeq instead of hiding it.
            if (snap.truncated) isInitialLoad = true

            // Strict session check: if the user already switched away while `subscribeSession` was in flight,
            // unsubscribe ONLY if not retained as a Desktop warm background subscription or inspected subagent.
            val stillSameTarget = _state.value.activeSessionId == sessionId &&
                currentEffectiveHubId() == effectiveHubId &&
                reqToken == subscribeSeqToken
            if (!stillSameTarget) {
                val keepWarm = currentEffectiveHubId() == effectiveHubId &&
                    (sessionId == subscribedSessionId || sessionId in warmSubscribedSessionIds || sessionId == subscribedSubagentId)
                finishedCatchUp = true
                val buffered = finishCatchUp(key, catchUpToken)
                if (!keepWarm) {
                    hostPool.markUnsubscribed(effectiveHubId, sessionId)
                    runCatching { targetTransport.unsubscribeSession(sessionId) }
                } else if (buffered.isNotEmpty()) {
                    replayBufferedEvents(effectiveHubId, sessionId, buffered, afterSeqFloor = null)
                }
                return
            }
            if (snap.session.id != sessionId) {
                return
            }
            val scopedEvents = snap.events.filter { it.sessionId == sessionId }
            var appliedLastSeq = -1
            var appliedSnapshot = false

            _state.update { s ->
                if (s.activeSessionId != sessionId || currentEffectiveHubId(s) != effectiveHubId) return@update s
                if (!isCatchUpTokenCurrent(key, catchUpToken)) return@update s
                val pendingOverride = pendingModelSwitchBySession[snap.session.id]?.second
                val incoming = snap.session.reconcileSnapshot(beforeSubscribe, s.activeSession)
                val effectiveSession = if (pendingOverride != null) {
                    incoming.copy(
                        providerId = pendingOverride.providerId ?: incoming.providerId,
                        model = pendingOverride.modelId ?: incoming.model,
                        reasoningEffort = pendingOverride.effort,
                        mode = pendingOverride.mode,
                    )
                } else {
                    incoming
                }
                val updatedSessions = if (s.sessions.any { it.id == effectiveSession.id }) {
                    s.sessions.map { item ->
                        if (item.id == effectiveSession.id) effectiveSession else item
                    }
                } else {
                    listOf(effectiveSession) + s.sessions
                }
                val currentCached = cachedTranscriptFor(effectiveHubId, sessionId, s)
                val nextTranscript = if (isInitialLoad) {
                    val built = reduceTranscriptBatch(SessionTranscript(), scopedEvents)
                        .withFallbackLatestPlan(snap.latestPlan, effectiveSession.updatedAt, effectiveSession.state)
                    val concurrentPerms = currentCached?.pendingPermissions
                        .orEmpty()
                        .filter { it.sessionId == sessionId }
                    val mergedPerms = if (built.pendingPermissions.any { it.requestId.startsWith("tty_perm_") }) {
                        built.pendingPermissions
                    } else if (effectiveSession.state == SessionState.WAITING_PERMISSION) {
                        (built.pendingPermissions + concurrentPerms).distinctBy { it.requestId }
                    } else {
                        built.pendingPermissions
                    }
                    built.copy(
                        earliestSeq = snap.earliestSeq ?: scopedEvents.firstOrNull()?.seq,
                        hasMoreBefore = snap.hasMoreBefore == true,
                        hasMoreAfter = snap.hasMoreAfter == true,
                        loadingOlder = false,
                        pendingPermissions = mergedPerms,
                    )
                } else {
                    var cur = reduceTranscriptBatch(currentCached ?: SessionTranscript(), scopedEvents)
                        .syncPlanLifecycleWithSessionState(effectiveSession.state)
                    if (effectiveSession.state != SessionState.WAITING_PERMISSION &&
                        scopedEvents.none { it is AgentEvent.PermissionRequested }
                    ) {
                        cur = cur.copy(
                            pendingPermissions = cur.pendingPermissions.filterNot { it.requestId.startsWith("tty_perm_") },
                        )
                    }
                    cur
                }
                val eng = s.engines.firstOrNull { it.id == effectiveSession.engineId }
                var nextBanner = s.turnRecoveryBanner
                if (!isInitialLoad && scopedEvents.isNotEmpty()) {
                    val nowMs = epochMillis()
                    for (ev in scopedEvents) {
                        when (ev) {
                            is AgentEvent.UserMessage -> {
                                if (ev.text.isNotBlank()) lastSubmittedPromptBySession[sessionId] = ev.text
                            }
                            is AgentEvent.ErrorEvent -> {
                                if (!isDuplicateRecentError(sessionId, ev.message, nowMs)) {
                                    markRecentError(sessionId, ev.message, nowMs)
                                    nextBanner = buildTurnRecoveryBanner(
                                        previous = nextBanner,
                                        sessionId = sessionId,
                                        rawMessage = ev.message,
                                        nowMs = nowMs,
                                        preserveUnsentOnSameContext = false,
                                    )
                                }
                            }
                            is AgentEvent.TurnDone -> {
                                if (ev.stopReason == "error") {
                                    val detail = ev.error?.takeIf { it.isNotBlank() } ?: "上一轮任务执行中断"
                                    if (!isDuplicateRecentError(sessionId, detail, nowMs)) {
                                        markRecentError(sessionId, detail, nowMs)
                                        nextBanner = buildTurnRecoveryBanner(
                                            previous = nextBanner,
                                            sessionId = sessionId,
                                            rawMessage = detail,
                                            nowMs = nowMs,
                                            preserveUnsentOnSameContext = false,
                                        )
                                    }
                                } else if (ev.stopReason != "cancelled") {
                                    if (nextBanner?.sessionId == sessionId || nextBanner?.sessionId == null) {
                                        nextBanner = null
                                    }
                                }
                            }
                            is AgentEvent.AssistantDelta,
                            is AgentEvent.ReasoningDelta,
                            is AgentEvent.ToolCall,
                            is AgentEvent.ToolUpdate -> {
                                if (nextBanner?.sessionId == sessionId || nextBanner?.sessionId == null) {
                                    nextBanner = null
                                }
                            }
                            else -> Unit
                        }
                    }
                } else if (effectiveSession.state == SessionState.ERROR && nextBanner == null) {
                    val detail = effectiveSession.liveStatusText?.takeIf { it.isNotBlank() } ?: "上一轮任务执行中断"
                    nextBanner = buildTurnRecoveryBanner(
                        previous = null,
                        sessionId = sessionId,
                        rawMessage = detail,
                        nowMs = epochMillis(),
                        preserveUnsentOnSameContext = false,
                    )
                }
                val syncedSubagent = if (s.inspectedSubagent != null) {
                    effectiveSession.subagents?.firstOrNull { it.id == s.inspectedSubagent.id } ?: s.inspectedSubagent
                } else {
                    null
                }
                val nextConnected = s.connectedHosts[effectiveHubId]?.let { entry ->
                    s.connectedHosts + (effectiveHubId to entry.copy(sessions = updatedSessions))
                } ?: s.connectedHosts
                val pendingHandoff = pendingEngineTarget == (hostScopedKey(effectiveHubId, sessionId) to s.selectedEngineId) &&
                    s.selectedEngineId != effectiveSession.engineId
                val cleanedTranscript = nextTranscript.clearFinishedPermissions(effectiveSession)
                appliedLastSeq = cleanedTranscript.lastSeq
                appliedSnapshot = true
                s.copy(
                    sessions = updatedSessions,
                    connectedHosts = nextConnected,
                    loadingSessionId = if (s.loadingSessionId == sessionId) null else s.loadingSessionId,
                    selectedEngineId = if (pendingHandoff) s.selectedEngineId else effectiveSession.engineId,
                    selectedProviderId = if (pendingHandoff) s.selectedProviderId else effectiveSession.providerId ?: s.selectedProviderId,
                    selectedModelId = if (pendingHandoff) s.selectedModelId else effectiveSession.model ?: eng?.defaultModel ?: s.selectedModelId,
                    selectedMode = if (pendingHandoff) s.selectedMode else (effectiveSession.mode ?: eng?.defaultMode ?: s.selectedMode).forEngine(eng),
                    selectedEffort = if (pendingHandoff) s.selectedEffort else effectiveSession.reasoningEffort ?: eng?.defaultEffort ?: s.selectedEffort,
                    selectedWorkspacePath = effectiveSession.cwd,
                    currentBrowsePath = effectiveSession.cwd,
                    transcripts = storeTranscriptWithLru(
                        effectiveHubId, sessionId, cleanedTranscript, s,
                    ),
                    turnRecoveryBanner = nextBanner,
                    inspectedSubagent = syncedSubagent,
                )
            }
            finishedCatchUp = true
            replayBufferedAfterCatchUp(effectiveHubId, sessionId, key, catchUpToken, appliedLastSeq, appliedSnapshot)
        } finally {
            if (!finishedCatchUp) {
                val buffered = finishCatchUp(key, catchUpToken)
                if (buffered.isNotEmpty() && currentEffectiveHubId() == effectiveHubId &&
                    (sessionId == _state.value.activeSessionId || (isDesktopPlatform() && sessionId in warmSubscribedSessionIds))
                ) {
                    replayBufferedEvents(effectiveHubId, sessionId, buffered, afterSeqFloor = null)
                }
            }
        }
    }

    private fun applyIncomingEventBatch(
        hubId: String,
        sessionId: String,
        events: List<AgentEvent>,
    ) {
        if (sessionId.isBlank() || events.isEmpty()) return
        val curState = _state.value
        val activeHubId = currentEffectiveHubId(curState)
        val isFromActiveHost = hubId == activeHubId || hubId == PRIMARY_PLACEHOLDER_HUB_ID

        val inspectedSub = curState.inspectedSubagent
        if (isFromActiveHost && inspectedSub != null && sessionId == inspectedSub.id) {
            _state.update { s ->
                if (s.inspectedSubagent?.id != sessionId) return@update s
                val nextSubTranscript = reduceTranscriptBatch(s.inspectedSubagentTranscript, events)
                s.copy(inspectedSubagentTranscript = nextSubTranscript)
            }
            if (sessionId != _state.value.activeSessionId) return
        }
        val catchUpHubId = if (hubId == PRIMARY_PLACEHOLDER_HUB_ID) activeHubId else hubId
        if (sessionId != inspectedSub?.id &&
            tryBufferDuringCatchUp(HostSessionKey(catchUpHubId, sessionId), events)
        ) {
            return
        }
        for (ev in events) {
            if (ev is AgentEvent.UserMessage && ev.text.isNotBlank()) {
                lastSubmittedPromptBySession[sessionId] = ev.text
            }
            if (ev is AgentEvent.TurnDone) {
                val nowMs = epochMillis()
                val eventHostId = if (hubId == PRIMARY_PLACEHOLDER_HUB_ID) curState.effectiveActiveHostId else hubId
                if (ev.stopReason == "cancelled") {
                    recordSessionManuallyCancelled(eventHostId, sessionId, nowMs)
                } else {
                    val keys = matchingTrackingKeys(eventHostId, sessionId, curState)
                    val canonical = sessionTrackingKey(eventHostId, sessionId)
                    var prefsChanged = updateTracking(keys)
                    val targetMeta = if (eventHostId == null || eventHostId == curState.effectiveActiveHostId) {
                        curState.sessions.firstOrNull { it.id == sessionId }
                    } else {
                        curState.connectedHosts[eventHostId]?.sessions?.firstOrNull { it.id == sessionId }
                    }
                    val cancelled = isSessionRecentlyManuallyCancelled(eventHostId, sessionId, curState, nowMs)
                    if (
                        !cancelled &&
                        targetMeta?.archived != true &&
                        !isUserActivelyViewingSession(curState, eventHostId, sessionId)
                    ) {
                        _state.update { s ->
                            val nextUnread = (s.unreadSessionKeys - keys) + canonical
                            if (nextUnread != s.unreadSessionKeys) {
                                prefsChanged = true
                                s.copy(unreadSessionKeys = nextUnread)
                            } else {
                                s
                            }
                        }
                    }
                    if (prefsChanged) {
                        persistCurrentPrefs()
                    }
                }
            }
        }
        if (!isFromActiveHost) {
            // Non-active host event (e.g. tail before unsubscribe): cache quietly in LRU without touching active UI.
            val prev = cachedTranscriptFor(hubId, sessionId, curState) ?: SessionTranscript()
            if (!prev.hasMoreAfter) {
                val next = reduceTranscriptBatch(prev, events)
                storeTranscriptWithLru(hubId, sessionId, next, curState)
            }
            return
        }
        // Active session + Desktop warm running sessions on the active host receive live stream deltas
        val activeId = curState.activeSessionId
        val keepWarm = isDesktopPlatform() && sessionId in warmSubscribedSessionIds
        if (sessionId != activeId && !keepWarm) return

        val effectiveHub = activeHubId
        var detectedGapPreTranscript: SessionTranscript? = null
        var detectedGapCeilingSeq: Int? = null
        _state.update { s ->
            if (currentEffectiveHubId(s) != effectiveHub) return@update s
            if (sessionId != s.activeSessionId && !(isDesktopPlatform() && sessionId in warmSubscribedSessionIds)) {
                return@update s
            }
            val prev = cachedTranscriptFor(effectiveHub, sessionId, s) ?: SessionTranscript()
            if (prev.hasMoreAfter) return@update s
            val firstNonTtyNewSeq = events.asSequence()
                .filterNot { ev ->
                    (ev is AgentEvent.PermissionRequested && ev.requestId.startsWith("tty_perm_")) ||
                        (ev is AgentEvent.PermissionResolved && ev.requestId.startsWith("tty_perm_"))
                }
                .map { it.seq }
                .filter { it > prev.lastSeq }
                .minOrNull()
            if (prev.lastSeq >= 0 && firstNonTtyNewSeq != null && firstNonTtyNewSeq > prev.lastSeq + 1) {
                detectedGapPreTranscript = prev
                detectedGapCeilingSeq = firstNonTtyNewSeq
            }
            val next = reduceTranscriptBatch(prev, events)
            val isActiveTarget = sessionId == s.activeSessionId
            var clearErr = s.approvalErrorText
            var nextBanner = s.turnRecoveryBanner
            var nextPromptError = s.promptErrorText
            val nowMs = epochMillis()
            if (isActiveTarget) {
                for (event in events) {
                    if (event is AgentEvent.PermissionRequested || event is AgentEvent.PermissionResolved) {
                        clearErr = null
                    }
                    when (event) {
                        is AgentEvent.ErrorEvent -> {
                            markRecentError(event.sessionId, event.message, nowMs)
                            nextBanner = buildTurnRecoveryBanner(
                                previous = nextBanner,
                                sessionId = event.sessionId,
                                rawMessage = event.message,
                                nowMs = nowMs,
                                preserveUnsentOnSameContext = false,
                            )
                            nextPromptError = null
                        }
                        is AgentEvent.TurnDone -> {
                            if (event.stopReason == "error") {
                                val detail = event.error?.takeIf { it.isNotBlank() } ?: "上一轮任务执行中断"
                                if (!isDuplicateRecentError(event.sessionId, detail, nowMs)) {
                                    markRecentError(event.sessionId, detail, nowMs)
                                    nextBanner = buildTurnRecoveryBanner(
                                        previous = nextBanner,
                                        sessionId = event.sessionId,
                                        rawMessage = detail,
                                        nowMs = nowMs,
                                        preserveUnsentOnSameContext = false,
                                    )
                                    nextPromptError = null
                                }
                            } else if (event.stopReason != "cancelled") {
                                if (nextBanner?.sessionId == event.sessionId || nextBanner?.sessionId == null) {
                                    nextBanner = null
                                }
                                nextPromptError = null
                            }
                        }
                        is AgentEvent.SessionStateChanged -> {
                            if (event.state == SessionState.ERROR) {
                                val detail = event.detail?.takeIf { it.isNotBlank() } ?: "会话连接异常中断"
                                if (!isDuplicateRecentError(event.sessionId, detail, nowMs)) {
                                    markRecentError(event.sessionId, detail, nowMs)
                                    nextBanner = buildTurnRecoveryBanner(
                                        previous = nextBanner,
                                        sessionId = event.sessionId,
                                        rawMessage = detail,
                                        nowMs = nowMs,
                                        preserveUnsentOnSameContext = false,
                                    )
                                    nextPromptError = null
                                }
                            }
                        }
                        is AgentEvent.AssistantDelta,
                        is AgentEvent.ReasoningDelta,
                        is AgentEvent.ToolCall,
                        is AgentEvent.ToolUpdate -> {
                            if (nextBanner?.sessionId == event.sessionId || nextBanner?.sessionId == null) {
                                nextBanner = null
                            }
                            nextPromptError = null
                        }
                        else -> Unit
                    }
                }
            }
            val lifecycle = events.lastOrNull {
                it.seq > prev.lastSeq && (it is AgentEvent.SessionStateChanged || it is AgentEvent.TurnDone)
            }
            val synced = if (lifecycle == null) s else {
                updateSessionMetaOnHost(s, s.effectiveActiveHostId, sessionId) { it.applyTurnEvent(lifecycle) }
            }
            synced.copy(
                approvalErrorText = clearErr,
                promptErrorText = nextPromptError,
                turnRecoveryBanner = nextBanner,
                transcripts = storeTranscriptWithLru(effectiveHub, sessionId, next, s),
            )
        }
        val gapPre = detectedGapPreTranscript
        val gapCeiling = detectedGapCeilingSeq
        if (gapPre != null && gapCeiling != null) {
            scheduleTranscriptGapRepair(effectiveHub, sessionId, gapPre, gapCeiling)
        }
        if (sessionId == _state.value.activeSessionId && currentEffectiveHubId() == effectiveHub) {
            if (events.any { it is AgentEvent.Usage || it is AgentEvent.TurnDone }) {
                refreshActiveSessionUsage(sessionId)
            }
            if (events.any { it is AgentEvent.TurnDone || it is AgentEvent.PlanUpdated }) {
                refreshSessionArtifacts(sessionId, silent = true)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Unified Per-Engine Artifacts & Proposed Plan Actions
    // -----------------------------------------------------------------------

    fun refreshSessionArtifacts(
        sessionId: String = _state.value.activeSessionId.orEmpty(),
        silent: Boolean = false,
    ) {
        if (sessionId.isBlank()) return
        _state.update { s ->
            if (s.activeSessionId == sessionId) {
                s.copy(artifactsLoading = !silent, artifactError = if (silent) s.artifactError else null)
            } else {
                s
            }
        }
        scope.launch {
            runCatching {
                rpc.listArtifacts(sessionId)
            }.onSuccess { list ->
                _state.update { s ->
                    if (s.activeSessionId != sessionId) return@update s
                    val nextOpened = s.openedArtifact?.takeIf { opened ->
                        list.any { it.id == opened.artifact.id }
                    }
                    s.copy(
                        artifactsLoading = false,
                        activeSessionArtifacts = list,
                        openedArtifact = nextOpened,
                        artifactError = null,
                    )
                }
            }.onFailure { err ->
                val suppressUnauthorized =
                    err is RpcCallException &&
                        err.code == ErrorCode.UNAUTHORIZED &&
                        (silent || _state.value.isFamilyMemberRole)
                _state.update { s ->
                    if (s.activeSessionId != sessionId) return@update s
                    if (suppressUnauthorized) {
                        s.copy(
                            artifactsLoading = false,
                            activeSessionArtifacts = emptyList(),
                            artifactError = null,
                        )
                    } else {
                        s.copy(
                            artifactsLoading = false,
                            artifactError = if (silent) s.artifactError else (err.message ?: "无法获取会话产物"),
                        )
                    }
                }
            }
        }
    }

    fun openArtifact(artifactId: String) {
        val sid = _state.value.activeSessionId ?: return
        if (artifactId.isBlank()) return
        _state.update { it.copy(artifactsLoading = true, artifactError = null) }
        scope.launch {
            runCatching {
                rpc.readArtifact(sid, artifactId)
            }.onSuccess { content ->
                _state.update { s ->
                    if (s.activeSessionId != sid) return@update s
                    s.copy(
                        artifactsLoading = false,
                        openedArtifact = content,
                        artifactError = null,
                    )
                }
            }.onFailure { err ->
                _state.update { s ->
                    if (s.activeSessionId != sid) return@update s
                    s.copy(
                        artifactsLoading = false,
                        artifactError = "无法读取产物内容：${err.message ?: "请稍后重试"}",
                    )
                }
            }
        }
    }

    fun closeOpenedArtifact() {
        _state.update { it.copy(openedArtifact = null, artifactError = null) }
    }

    fun approveAndExecutePlan(artifactTitle: String? = null) {
        val cur = _state.value
        if (cur.selectedMode == SessionMode.PLAN) {
            val nextMode = cur.availableModes.firstOrNull { it == SessionMode.AUTO }
                ?: cur.availableModes.firstOrNull { it == SessionMode.ACCEPT_EDITS }
                ?: cur.availableModes.firstOrNull { it != SessionMode.PLAN }
                ?: SessionMode.AUTO
            selectMode(nextMode)
        }
        val cleanTitle = artifactTitle?.trim()?.takeIf { it.isNotEmpty() }
        val prompt = if (cleanTitle != null) {
            "已确认执行方案《$cleanTitle》，请开始按方案实施。"
        } else {
            "已确认当前执行方案，请开始按方案实施。"
        }
        sendPrompt(prompt)
    }

    // -----------------------------------------------------------------------
    // Live SubAgents Drill-Down Inspector Actions
    // -----------------------------------------------------------------------

    fun openSubagentInspector(subagent: SubagentSummary) {
        val prevSubId = subscribedSubagentId
        if (prevSubId != null && prevSubId != subagent.id && prevSubId != subscribedSessionId && prevSubId !in warmSubscribedSessionIds) {
            scope.launch {
                runCatching { rpc.unsubscribeSession(prevSubId) }
            }
        }
        val keepExistingTranscript = _state.value.inspectedSubagent?.id == subagent.id
        subscribedSubagentId = subagent.id
        val reqToken = ++subagentInspectToken
        subagentInspectJob?.cancel()
        _state.update { s ->
            val latest = s.activeSession?.subagents?.firstOrNull { it.id == subagent.id } ?: subagent
            s.copy(
                inspectedSubagent = latest,
                inspectedSubagentTranscript = if (keepExistingTranscript) s.inspectedSubagentTranscript else SessionTranscript(),
                inspectedSubagentLoading = true,
                inspectedSubagentError = null,
            )
        }
        loadSubagentTranscript(subagent.id, reqToken)
    }

    internal suspend fun stopInspectedSubagent(hostId: String?, parentId: String, childId: String, token: String) {
        val current = _state.value
        check(current.effectiveActiveHostId == hostId && current.activeSessionId == parentId &&
            current.controllableSubagent(childId)?.stopToken == token) { "子任务状态已变化，请重新查看。" }
        val target = rpc // Capture the focused host before suspending.
        target.stopSubagent(parentId, childId, token)
    }

    internal suspend fun answerInspectedSubagent(hostId: String?, parentId: String, childId: String,
        requestId: String, optionId: String?, customInput: String?, optionIds: List<String>?) {
        val current = _state.value
        check(current.effectiveActiveHostId == hostId && current.activeSessionId == parentId &&
            current.controllableSubagent(childId) != null &&
            current.inspectedSubagentTranscript.pendingPermissions.any { it.requestId == requestId }) { "该确认请求已失效。" }
        rpc.respondApproval(childId, requestId, optionId, customInput, optionIds)
    }

    fun refreshInspectedSubagent() {
        val current = _state.value.inspectedSubagent ?: return
        val latest = _state.value.activeSession?.subagents?.firstOrNull { it.id == current.id } ?: current
        subscribedSubagentId = latest.id
        val reqToken = ++subagentInspectToken
        subagentInspectJob?.cancel()
        _state.update { s ->
            s.copy(
                inspectedSubagent = latest,
                inspectedSubagentLoading = true,
                inspectedSubagentError = null,
            )
        }
        loadSubagentTranscript(latest.id, reqToken, refreshParentList = true)
    }

    fun closeSubagentInspector() {
        clearInspectedSubagent(updateState = true)
    }

    private fun clearInspectedSubagent(updateState: Boolean) {
        subagentInspectToken++
        subagentInspectJob?.cancel()
        subagentInspectJob = null
        val prevSubId = subscribedSubagentId
        subscribedSubagentId = null
        if (prevSubId != null && prevSubId != subscribedSessionId && prevSubId !in warmSubscribedSessionIds) {
            scope.launch {
                runCatching { rpc.unsubscribeSession(prevSubId) }
            }
        }
        if (updateState && (
            _state.value.inspectedSubagent != null ||
                _state.value.inspectedSubagentLoading ||
                _state.value.inspectedSubagentError != null ||
                _state.value.inspectedSubagentTranscript.items.isNotEmpty()
        )) {
            _state.update {
                it.copy(
                    inspectedSubagent = null,
                    inspectedSubagentTranscript = SessionTranscript(),
                    inspectedSubagentLoading = false,
                    inspectedSubagentError = null,
                )
            }
        }
    }

    private fun loadSubagentTranscript(
        subagentId: String,
        reqToken: Long,
        refreshParentList: Boolean = false,
    ) {
        subagentInspectJob = scope.launch {
            try {
                if (refreshParentList) {
                    runCatching {
                        val freshSessions = rpc.listSessions()
                        if (freshSessions.isNotEmpty() && reqToken == subagentInspectToken) {
                            _state.update { st ->
                                val parent = st.activeSessionId?.let { id -> freshSessions.firstOrNull { it.id == id } }
                                val freshSub = parent?.subagents?.firstOrNull { it.id == subagentId }
                                st.copy(
                                    sessions = freshSessions,
                                    inspectedSubagent = if (st.inspectedSubagent?.id == subagentId && freshSub != null) {
                                        freshSub
                                    } else {
                                        st.inspectedSubagent
                                    },
                                )
                            }
                        }
                    }
                }
                val snap = rpc.subscribeSession(
                    sessionId = subagentId,
                    afterSeq = -1,
                    limit = 160,
                )
                if (reqToken != subagentInspectToken || _state.value.inspectedSubagent?.id != subagentId) {
                    if (subagentId != subscribedSessionId && subagentId !in warmSubscribedSessionIds) {
                        runCatching { rpc.unsubscribeSession(subagentId) }
                    }
                    return@launch
                }
                val reduced = reduceTranscriptBatch(SessionTranscript(), snap.events)
                    .withFallbackLatestPlan(snap.latestPlan, snap.session.updatedAt, snap.session.state)
                    .copy(
                        earliestSeq = snap.earliestSeq ?: snap.events.firstOrNull()?.seq,
                        hasMoreBefore = snap.hasMoreBefore == true,
                        loadingOlder = false,
                    )
                _state.update { s ->
                    val currentSub = s.inspectedSubagent?.takeIf { it.id == subagentId } ?: return@update s
                    val fromParent = s.activeSession?.subagents?.firstOrNull { it.id == subagentId }
                    val base = fromParent ?: currentSub
                    val snapIsAuthoritative = snap.session.updatedAt >= base.updatedAt
                    val resolvedState = if (snapIsAuthoritative) snap.session.state else base.state
                    val synced = base.copy(
                        state = resolvedState,
                        statusText = when {
                            resolvedState == SessionState.RUNNING ->
                                snap.session.liveStatusText ?: base.statusText ?: "执行中…"
                            resolvedState == SessionState.ERROR ->
                                base.statusText ?: "执行出错"
                            fromParent != null && fromParent.state == resolvedState ->
                                fromParent.statusText ?: "已完成"
                            else ->
                                "已完成"
                        },
                        updatedAt = maxOf(base.updatedAt, snap.session.updatedAt),
                    )
                    s.copy(
                        inspectedSubagent = synced,
                        inspectedSubagentTranscript = reduced,
                        inspectedSubagentLoading = false,
                        inspectedSubagentError = null,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (reqToken != subagentInspectToken || _state.value.inspectedSubagent?.id != subagentId) {
                    return@launch
                }
                _state.update { s ->
                    if (s.inspectedSubagent?.id != subagentId) return@update s
                    s.copy(
                        inspectedSubagentLoading = false,
                        inspectedSubagentError = t.message?.takeIf { it.isNotBlank() } ?: "无法读取子任务执行记录",
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Usage & Subscription Quota Telemetry Actions
    // -----------------------------------------------------------------------

    private var usageRefreshNonce: Long = 0L

    fun selectUsageHostScope(hostId: String?) {
        val clean = hostId?.trim()?.takeIf { it.isNotEmpty() }
        var needsFetch = false
        _state.update { s ->
            val validScope = clean?.takeIf { id ->
                id in s.connectedHosts || id in s.usageByHost
            }
            if (validScope != null) {
                val existing = s.usageByHost[validScope]
                val hostOnline = s.connectedHosts[validScope]?.isOnline ?: true
                if (hostOnline && (existing?.summary == null || existing.fetchedDays != s.usageSelectedDays)) {
                    needsFetch = true
                }
            }
            val (projectedSummary, projectedQuota, projectedProxy) = projectTopLevelUsageForScope(
                state = s,
                usageByHost = s.usageByHost,
                usageHostScopeId = validScope,
                selectedDays = s.usageSelectedDays,
            )
            s.copy(
                usageHostScopeId = validScope,
                usageSummary = projectedSummary,
                usageQuota = projectedQuota,
                proxyUsage = projectedProxy,
            )
        }
        if (needsFetch) {
            refreshUsageDashboard(days = _state.value.usageSelectedDays, forceRefresh = false)
        }
    }

    fun refreshActiveSessionUsage(sessionId: String = _state.value.activeSessionId.orEmpty()) {
        if (sessionId.isBlank()) return
        val targetHostId = _state.value.effectiveActiveHostId
        val targetTransport = transportForHost(targetHostId)
        scope.launch {
            val usage = try {
                targetTransport.fetchSessionUsage(sessionId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (usage != null) {
                _state.update { s ->
                    if (s.activeSessionId == sessionId && s.effectiveActiveHostId == targetHostId) {
                        s.copy(activeSessionUsage = usage)
                    } else {
                        s
                    }
                }
            }
        }
    }

    fun refreshUsageDashboard(
        days: Int = _state.value.usageSelectedDays,
        forceRefresh: Boolean = false,
    ) {
        val clampedDays = days.coerceIn(1, 90)
        val reqNonce = ++usageRefreshNonce
        _state.update { it.copy(usageSelectedDays = clampedDays, usageLoading = true) }
        val snapshot = _state.value
        val activeSid = snapshot.activeSessionId
        val activeSessionHostId = snapshot.effectiveActiveHostId
        val targets = buildList<Triple<String, String, HubTransport>> {
            for (host in snapshot.orderedConnectedHosts) {
                if (!host.isOnline) continue
                val transport = hostPool.transportFor(host.hubId)
                    ?: if (host.hubId == snapshot.effectiveActiveHostId) rpc else null
                if (transport != null) {
                    val displayName = snapshot.hostDisplayNameFor(host.hubId)
                        ?.takeIf { it.isNotBlank() }
                        ?: host.displayName.takeIf { it.isNotBlank() }
                        ?: host.hubId
                    add(Triple(host.hubId, displayName, transport))
                }
            }
            if (isEmpty()) {
                val fallbackId = snapshot.effectiveActiveHostId
                    ?: snapshot.hub?.id
                    ?: "primary"
                val fallbackName = snapshot.activeHostDisplayName
                    ?.takeIf { it.isNotBlank() }
                    ?: snapshot.hub?.name?.takeIf { it.isNotBlank() }
                    ?: "当前主机"
                add(Triple(fallbackId, fallbackName, rpc))
            }
        }

        scope.launch {
            val (fetchedSnapshots, sessUsage) = coroutineScope {
                val hostDeferreds = targets.map { (hubId, displayName, transport) ->
                    async {
                        val prev = snapshot.usageByHost[hubId]
                        val sumDef = async {
                            try {
                                Result.success(
                                    transport.fetchUsageSummary(days = clampedDays, forceRefresh = forceRefresh),
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                        }
                        val quotaDef = async {
                            try {
                                transport.fetchUsageQuota(forceRefresh = forceRefresh)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        val proxyDef = async {
                            try {
                                transport.fetchProxyUsage()
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                        }
                        val summaryRes = sumDef.await()
                        val quota = quotaDef.await()
                        val proxy = proxyDef.await()
                        val fetchedSummary = summaryRes.getOrNull()
                        val keepPrevSummary = fetchedSummary == null && prev?.fetchedDays == clampedDays
                        val resolvedSummary = fetchedSummary ?: if (keepPrevSummary) prev?.summary else null
                        val errMsg = if (fetchedSummary == null && !keepPrevSummary) {
                            summaryRes.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "获取失败"
                        } else {
                            null
                        }
                        HostUsageSnapshot(
                            hubId = hubId,
                            hostDisplayName = displayName,
                            isOnline = true,
                            summary = resolvedSummary,
                            quota = quota ?: prev?.quota,
                            proxy = proxy ?: prev?.proxy,
                            fetchedDays = if (resolvedSummary != null) clampedDays else (prev?.fetchedDays ?: 0),
                            error = errMsg,
                        )
                    }
                }
                val sessDeferred = activeSid?.let { sid ->
                    async {
                        try {
                            transportForHost(activeSessionHostId).fetchSessionUsage(sid)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        }
                    }
                }
                hostDeferreds.awaitAll() to sessDeferred?.await()
            }

            if (reqNonce != usageRefreshNonce) return@launch

            _state.update { s ->
                val activeHubIds = if (s.connectedHosts.isNotEmpty()) {
                    s.connectedHosts.keys
                } else {
                    fetchedSnapshots.map { it.hubId }.toSet()
                }
                val nextByHost = LinkedHashMap<String, HostUsageSnapshot>()
                for ((hubId, prev) in s.usageByHost) {
                    if (hubId !in activeHubIds) continue
                    val conn = s.connectedHosts[hubId]
                    nextByHost[hubId] = prev.copy(
                        hostDisplayName = s.hostDisplayNameFor(hubId)
                            ?.takeIf { it.isNotBlank() }
                            ?: conn?.displayName?.takeIf { it.isNotBlank() }
                            ?: prev.hostDisplayName,
                        isOnline = conn?.isOnline ?: prev.isOnline,
                    )
                }
                for (snap in fetchedSnapshots) {
                    if (s.connectedHosts.isNotEmpty() && snap.hubId !in s.connectedHosts) continue
                    nextByHost[snap.hubId] = snap
                }
                val validScope = s.usageHostScopeId?.takeIf { id ->
                    id in s.connectedHosts || id in nextByHost
                }
                val (projectedSummary, projectedQuota, projectedProxy) = projectTopLevelUsageForScope(
                    state = s,
                    usageByHost = nextByHost,
                    usageHostScopeId = validScope,
                    selectedDays = clampedDays,
                )
                s.copy(
                    usageLoading = false,
                    usageHostScopeId = validScope,
                    usageByHost = nextByHost,
                    usageSummary = projectedSummary ?: s.usageSummary,
                    usageQuota = projectedQuota ?: s.usageQuota,
                    proxyUsage = projectedProxy ?: s.proxyUsage,
                    activeSessionUsage = if (activeSid != null && s.activeSessionId == activeSid) {
                        sessUsage ?: s.activeSessionUsage
                    } else {
                        s.activeSessionUsage
                    },
                )
            }
        }
    }

    // -----------------------------------------------------------------------
    // Workspace Git Diff & Snapshot Checkpoints Actions
    // -----------------------------------------------------------------------

    private var nextReviewCommentSeq: Int = 1

    private fun resolveDiffWorkspacePath(explicitPath: String? = null): String =
        (explicitPath ?: _state.value.currentDiffWorkspacePath)
            .ifBlank { _state.value.activeWorkspaces.firstOrNull().orEmpty() }
            .ifBlank { _state.value.selectedWorkspacePath }

    fun refreshDiffAndCheckpoints(workspacePath: String? = null) {
        val cur = _state.value
        if (!cur.canInspectScopedGitDiff) return
        val resolvedPath = resolveDiffWorkspacePath(workspacePath)
        if (resolvedPath.isBlank()) return
        val activeSid = cur.activeSessionId
        val allowCheckpoints = !cur.isFamilyMemberRole
        _state.update {
            it.copy(
                currentDiffWorkspacePath = resolvedPath,
                gitLoading = true,
                checkpointNotice = null,
                gitActionError = null,
            )
        }
        scope.launch {
            val status = runCatching { rpc.fetchGitStatus(resolvedPath) }.getOrNull()
            val ckpts = if (allowCheckpoints) {
                activeSid?.let { sid -> runCatching { rpc.listCheckpoints(sid) }.getOrNull() }
            } else {
                emptyList()
            }
            _state.update { s ->
                s.copy(
                    gitLoading = false,
                    gitStatus = status ?: s.gitStatus,
                    checkpoints = ckpts ?: s.checkpoints,
                )
            }
        }
    }

    fun switchDiffWorkspace(path: String) {
        if (path.isBlank()) return
        _state.update {
            it.copy(
                currentDiffWorkspacePath = path,
                openedDiffFilePath = null,
                openedDiffContent = null,
                openedDiffTitle = null,
                openedDiffTruncated = false,
                gitActionError = null,
                lastCreatedPrUrl = null,
            )
        }
        refreshDiffAndCheckpoints(path)
    }

    fun openGitDiff(filePath: String?, baseCommitSha: String?, title: String) {
        val wsPath = resolveDiffWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { it.copy(gitLoading = true, gitActionError = null) }
        scope.launch {
            runCatching {
                val res = rpc.fetchGitDiff(
                    path = wsPath,
                    filePath = filePath,
                    baseCommitSha = baseCommitSha,
                )
                _state.update {
                    it.copy(
                        gitLoading = false,
                        openedDiffFilePath = filePath ?: res.filePath,
                        openedDiffTitle = title,
                        openedDiffContent = res.diff,
                        openedDiffTruncated = res.truncated,
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitLoading = false,
                        openedDiffFilePath = filePath,
                        openedDiffTitle = title,
                        openedDiffContent = "无法读取对比差异: ${err.message}",
                        openedDiffTruncated = false,
                    )
                }
            }
        }
    }

    fun closeGitDiff() {
        _state.update {
            it.copy(
                openedDiffFilePath = null,
                openedDiffTitle = null,
                openedDiffContent = null,
                openedDiffTruncated = false,
            )
        }
    }

    fun clearGitFeedback() {
        _state.update { it.copy(checkpointNotice = null, gitActionError = null) }
    }

    fun stageGitFiles(filePath: String? = null, all: Boolean = false) {
        val wsPath = resolveDiffWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.stageGitFiles(
                    path = wsPath,
                    filePath = if (all) null else filePath,
                    all = if (all) true else null,
                )
            }.onSuccess { res ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitStatus = res.status,
                        checkpointNotice = if (all) "已暂存全部变更" else "已暂存 ${filePath.orEmpty()}",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "暂存失败",
                    )
                }
            }
        }
    }

    fun unstageGitFiles(filePath: String? = null, all: Boolean = false) {
        val wsPath = resolveDiffWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.unstageGitFiles(
                    path = wsPath,
                    filePath = if (all) null else filePath,
                    all = if (all) true else null,
                )
            }.onSuccess { res ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitStatus = res.status,
                        checkpointNotice = if (all) "已取消全部暂存" else "已取消暂存 ${filePath.orEmpty()}",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "取消暂存失败",
                    )
                }
            }
        }
    }

    fun discardGitFile(filePath: String) {
        val wsPath = resolveDiffWorkspacePath()
        if (wsPath.isBlank() || filePath.isBlank()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.discardGitFile(path = wsPath, filePath = filePath)
            }.onSuccess { res ->
                _state.update { s ->
                    val shouldCloseDiff = s.openedDiffFilePath == filePath
                    s.copy(
                        gitActionBusy = false,
                        gitStatus = res.status,
                        openedDiffFilePath = if (shouldCloseDiff) null else s.openedDiffFilePath,
                        openedDiffTitle = if (shouldCloseDiff) null else s.openedDiffTitle,
                        openedDiffContent = if (shouldCloseDiff) null else s.openedDiffContent,
                        openedDiffTruncated = if (shouldCloseDiff) false else s.openedDiffTruncated,
                        diffReviewComments = s.diffReviewComments.filterNot { it.filePath == filePath },
                        checkpointNotice = "已放弃 $filePath 的未提交改动",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "放弃改动失败",
                    )
                }
            }
        }
    }

    fun commitGitChanges(
        message: String,
        stageAll: Boolean = false,
        onSuccess: (() -> Unit)? = null,
    ) {
        val wsPath = resolveDiffWorkspacePath()
        val trimmed = message.trim()
        if (wsPath.isBlank() || trimmed.isEmpty()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.commitGitChanges(
                    path = wsPath,
                    message = trimmed,
                    stageAll = if (stageAll) true else null,
                )
            }.onSuccess { res ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitStatus = res.status,
                        openedDiffFilePath = null,
                        openedDiffTitle = null,
                        openedDiffContent = null,
                        openedDiffTruncated = false,
                        checkpointNotice = "已提交 ${res.commitSha} · ${res.summary}",
                    )
                }
                onSuccess?.invoke()
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "提交失败",
                    )
                }
            }
        }
    }

    fun pushGitBranch(setUpstream: Boolean = false) {
        val wsPath = resolveDiffWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                val pushRes = rpc.pushGitBranch(
                    path = wsPath,
                    setUpstream = if (setUpstream) true else null,
                )
                val nextStatus = runCatching { rpc.fetchGitStatus(wsPath) }.getOrNull()
                pushRes to nextStatus
            }.onSuccess { (pushRes, nextStatus) ->
                _state.update { s ->
                    s.copy(
                        gitActionBusy = false,
                        gitStatus = nextStatus ?: s.gitStatus,
                        checkpointNotice = "已推送分支 ${pushRes.branch}",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "推送分支失败",
                    )
                }
            }
        }
    }

    fun createPullRequest(
        title: String,
        body: String = "",
        base: String? = null,
        draft: Boolean = false,
        onSuccess: (() -> Unit)? = null,
    ) {
        val wsPath = resolveDiffWorkspacePath()
        val trimmedTitle = title.trim()
        if (wsPath.isBlank() || trimmedTitle.isEmpty()) return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.createPullRequest(
                    path = wsPath,
                    title = trimmedTitle,
                    body = body.trim().ifEmpty { null },
                    base = base?.trim()?.ifEmpty { null },
                    draft = if (draft) true else null,
                )
            }.onSuccess { res ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        lastCreatedPrUrl = res.url,
                        checkpointNotice = "已创建 PR：${res.title}",
                    )
                }
                refreshGitHubPrList(workspacePath = wsPath, autoSelectCurrent = false)
                onSuccess?.invoke()
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "创建 PR 失败",
                    )
                }
            }
        }
    }

    fun applyActiveWorktreeToBase(mode: GitApplyWorktreeMode = GitApplyWorktreeMode.MERGE) {
        val sid = _state.value.activeSessionId ?: return
        _state.update { it.copy(gitActionBusy = true, gitActionError = null, checkpointNotice = null) }
        scope.launch {
            runCatching {
                val result = rpc.applySessionWorktree(sessionId = sid, mode = mode)
                val wsPath = resolveDiffWorkspacePath()
                val nextStatus = wsPath.takeIf { it.isNotBlank() }?.let {
                    runCatching { rpc.fetchGitStatus(it) }.getOrNull()
                }
                result to nextStatus
            }.onSuccess { (result, nextStatus) ->
                _state.update { s ->
                    if (result.ok) {
                        s.copy(
                            gitActionBusy = false,
                            gitStatus = nextStatus ?: s.gitStatus,
                            checkpointNotice = result.message,
                        )
                    } else {
                        val conflictSuffix = result.conflictFiles
                            ?.takeIf { it.isNotEmpty() }
                            ?.joinToString("、")
                            ?.let { "（冲突文件：$it）" }
                            .orEmpty()
                        s.copy(
                            gitActionBusy = false,
                            gitStatus = nextStatus ?: s.gitStatus,
                            gitActionError = "${result.message}$conflictSuffix",
                        )
                    }
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitActionBusy = false,
                        gitActionError = err.message ?: "合并独立分支失败",
                    )
                }
            }
        }
    }

    fun addDiffReviewComment(
        filePath: String,
        lineNumber: Int,
        side: DiffReviewSide,
        codeSnippet: String,
        comment: String,
    ) {
        val cleanComment = comment.trim()
        if (filePath.isBlank() || cleanComment.isEmpty()) return
        val id = "rev_${nextReviewCommentSeq++}"
        val entry = DiffReviewComment(
            id = id,
            filePath = filePath,
            lineNumber = lineNumber,
            side = side,
            codeSnippet = codeSnippet,
            comment = cleanComment,
        )
        _state.update { it.copy(diffReviewComments = it.diffReviewComments + entry) }
    }

    fun updateDiffReviewComment(commentId: String, comment: String) {
        val cleanComment = comment.trim()
        if (cleanComment.isEmpty()) return
        _state.update { s ->
            s.copy(
                diffReviewComments = s.diffReviewComments.map {
                    if (it.id == commentId) it.copy(comment = cleanComment) else it
                },
            )
        }
    }

    fun removeDiffReviewComment(commentId: String) {
        _state.update { s ->
            s.copy(diffReviewComments = s.diffReviewComments.filterNot { it.id == commentId })
        }
    }

    fun clearDiffReviewComments() {
        _state.update { it.copy(diffReviewComments = emptyList()) }
    }

    fun submitDiffReviewComments(sendImmediately: Boolean): Boolean {
        val comments = _state.value.diffReviewComments
        if (comments.isEmpty()) return false
        val formatted = formatDiffReviewCommentsPrompt(comments)
        if (formatted.isBlank()) return false
        val count = comments.size
        val hasActiveSession = _state.value.activeSessionId != null
        return if (sendImmediately && hasActiveSession) {
            _state.update {
                it.copy(
                    diffReviewComments = emptyList(),
                    checkpointNotice = "已发送 $count 条代码评审意见",
                    gitActionError = null,
                )
            }
            sendPrompt(formatted)
            true
        } else {
            val existingDraft = _state.value.activeDraftText.trim()
            val mergedDraft = if (existingDraft.isEmpty()) formatted else "$existingDraft\n\n$formatted"
            updateSessionDraft(mergedDraft, mergedDraft.length, updateMentions = false)
            _state.update {
                it.copy(
                    diffReviewComments = emptyList(),
                    checkpointNotice = "已将 $count 条代码评审意见填入输入框",
                    gitActionError = null,
                )
            }
            true
        }
    }

    fun createManualCheckpoint(label: String? = null) {
        val sid = _state.value.activeSessionId ?: return
        _state.update { it.copy(gitLoading = true, checkpointNotice = null) }
        scope.launch {
            runCatching {
                val created = rpc.createCheckpoint(sid, label)
                val list = rpc.listCheckpoints(sid)
                _state.update {
                    it.copy(
                        gitLoading = false,
                        checkpoints = list,
                        checkpointNotice = "已保存快照：${created.label}",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitLoading = false,
                        checkpointNotice = "保存快照失败：${err.message}",
                    )
                }
            }
        }
    }

    fun restoreCheckpoint(checkpoint: CheckpointInfo) {
        val sid = _state.value.activeSessionId ?: return
        _state.update { it.copy(gitLoading = true, checkpointNotice = null) }
        scope.launch {
            runCatching {
                rpc.restoreCheckpoint(sid, checkpoint.id)
                val wsPath = _state.value.currentDiffWorkspacePath
                    .ifBlank { _state.value.activeWorkspaces.firstOrNull().orEmpty() }
                val nextStatus = wsPath.takeIf { it.isNotBlank() }?.let {
                    runCatching { rpc.fetchGitStatus(it) }.getOrNull()
                }
                val list = rpc.listCheckpoints(sid)
                _state.update { s ->
                    s.copy(
                        gitLoading = false,
                        gitStatus = nextStatus ?: s.gitStatus,
                        checkpoints = list,
                        openedDiffContent = null,
                        openedDiffTitle = null,
                        checkpointNotice = "已回退至「${checkpoint.label}」（回退前改动已自动备份）",
                    )
                }
            }.onFailure { err ->
                _state.update {
                    it.copy(
                        gitLoading = false,
                        checkpointNotice = "回退失败：${err.message}",
                    )
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Cross-Engine Full-Text Conversation Search (⇧⌘F) & In-Session Find (⌘F)
    // -----------------------------------------------------------------------

    private var globalSearchJob: Job? = null
    private var drawerContentSearchJob: Job? = null
    private var drawerContentSearchEnabled: Boolean = false
    private var inSessionFindJob: Job? = null
    private var jumpLoadJob: Job? = null

    private fun launchDrawerContentSearch(query: String, immediate: Boolean) {
        val trimmed = query.trim()
        drawerContentSearchJob?.cancel()
        if (trimmed.isEmpty()) {
            _state.update {
                it.copy(
                    drawerContentSearchQuery = "",
                    drawerContentSearchLoading = false,
                    drawerContentSearchIndexing = false,
                    drawerContentSearchError = null,
                    drawerContentSearchHits = emptyList(),
                    drawerContentSearchHitHostIds = emptyMap(),
                )
            }
            return
        }
        _state.update { s ->
            val keepPrevious = s.drawerContentSearchQuery.isNotEmpty() &&
                trimmed.startsWith(s.drawerContentSearchQuery, ignoreCase = true)
            s.copy(
                drawerContentSearchQuery = trimmed,
                drawerContentSearchLoading = true,
                drawerContentSearchError = null,
                drawerContentSearchHits = if (keepPrevious) s.drawerContentSearchHits else emptyList(),
                drawerContentSearchHitHostIds = if (keepPrevious) s.drawerContentSearchHitHostIds else emptyMap(),
            )
        }
        drawerContentSearchJob = scope.launch {
            if (!immediate) delay(220L)
            executeDrawerContentSearch(trimmed = trimmed, allowIndexingFollowUp = true)
        }
    }

    private suspend fun executeDrawerContentSearch(
        trimmed: String,
        allowIndexingFollowUp: Boolean,
    ) {
        val cur = _state.value
        if (cur.drawerSearchQuery.trim() != trimmed) return
        val onlyArchived = cur.drawerShowArchived
        val engineFilter = cur.drawerEngineFilter
        val hostFilterId = cur.sidebarHostFilterId
        val params = SessionSearchParams(
            query = trimmed,
            engineId = engineFilter,
            role = SearchRoleFilter.ALL,
            cwd = null,
            includeArchived = true,
            limit = 20,
            matchesPerSession = 2,
        )

        fun finalizeHits(raw: List<SessionSearchHit>): List<SessionSearchHit> {
            val scoped = if (onlyArchived) raw.filter { it.archived == true } else raw
            return scoped
                .sortedWith(
                    compareBy<SessionSearchHit> { if (it.archived == true) 1 else 0 }
                        .thenByDescending { it.matchCount }
                        .thenByDescending { it.updatedAt },
                )
                .take(24)
        }

        val onlineHostIds = if (hostFilterId == null && cur.isUnifiedAllHostsView) {
            cur.orderedConnectedHosts
                .filter { it.phase == HostConnectionPhase.CONNECTED && hostPool.transportFor(it.hubId) != null }
                .map { it.hubId }
        } else {
            emptyList()
        }

        if (onlineHostIds.size > 1) {
            try {
                val results = coroutineScope {
                    onlineHostIds.map { hid ->
                        async {
                            val t = hostPool.transportFor(hid) ?: return@async null
                            val res = runCatching { t.searchSessions(params) }.getOrNull() ?: return@async null
                            hid to res
                        }
                    }.awaitAll().filterNotNull()
                }
                if (_state.value.drawerSearchQuery.trim() != trimmed) return
                val hostIdBySession = LinkedHashMap<String, String>()
                val mergedHits = mutableListOf<SessionSearchHit>()
                var anyIndexing = false
                for ((hid, res) in results) {
                    if (res.indexing) anyIndexing = true
                    for (hit in res.hits) {
                        mergedHits.add(hit)
                        hostIdBySession[hit.sessionId] = hid
                    }
                }
                val finalHits = finalizeHits(mergedHits)
                val finalHostMap = finalHits.mapNotNull { h ->
                    hostIdBySession[h.sessionId]?.let { h.sessionId to it }
                }.toMap()
                _state.update {
                    it.copy(
                        drawerContentSearchLoading = false,
                        drawerContentSearchIndexing = anyIndexing,
                        drawerContentSearchError = null,
                        drawerContentSearchHits = finalHits,
                        drawerContentSearchHitHostIds = finalHostMap,
                    )
                }
                if (anyIndexing && allowIndexingFollowUp) {
                    delay(850L)
                    if (_state.value.drawerSearchQuery.trim() == trimmed) {
                        executeDrawerContentSearch(trimmed = trimmed, allowIndexingFollowUp = false)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (_state.value.drawerSearchQuery.trim() != trimmed) return
                _state.update {
                    it.copy(
                        drawerContentSearchLoading = false,
                        drawerContentSearchIndexing = false,
                        drawerContentSearchError = "消息内容搜索暂不可用，请稍后重试",
                    )
                }
            }
            return
        }

        val targetHostId = hostFilterId ?: cur.effectiveActiveHostId
        val targetTransport = if (!hostFilterId.isNullOrBlank()) {
            hostPool.transportFor(hostFilterId) ?: rpc
        } else {
            rpc
        }
        runCatching {
            targetTransport.searchSessions(params)
        }.onSuccess { res ->
            if (_state.value.drawerSearchQuery.trim() != trimmed) return@onSuccess
            val finalHits = finalizeHits(res.hits)
            val hitMap = if (!targetHostId.isNullOrBlank()) {
                finalHits.associate { it.sessionId to targetHostId }
            } else {
                emptyMap()
            }
            _state.update {
                it.copy(
                    drawerContentSearchLoading = false,
                    drawerContentSearchIndexing = res.indexing,
                    drawerContentSearchError = null,
                    drawerContentSearchHits = finalHits,
                    drawerContentSearchHitHostIds = hitMap,
                )
            }
            if (res.indexing && allowIndexingFollowUp) {
                delay(850L)
                if (_state.value.drawerSearchQuery.trim() == trimmed) {
                    executeDrawerContentSearch(trimmed = trimmed, allowIndexingFollowUp = false)
                }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            if (_state.value.drawerSearchQuery.trim() != trimmed) return@onFailure
            if (err is RpcCallException && err.code == ErrorCode.METHOD_NOT_FOUND) {
                _state.update {
                    it.copy(
                        drawerContentSearchLoading = false,
                        drawerContentSearchIndexing = false,
                        drawerContentSearchError = null,
                        drawerContentSearchHits = emptyList(),
                        drawerContentSearchHitHostIds = emptyMap(),
                    )
                }
                return@onFailure
            }
            _state.update {
                it.copy(
                    drawerContentSearchLoading = false,
                    drawerContentSearchIndexing = false,
                    drawerContentSearchError = err.message ?: "消息内容搜索暂不可用，请稍后重试",
                )
            }
        }
    }

    fun searchConversations(
        query: String = _state.value.searchQuery,
        engineFilter: String? = _state.value.searchEngineFilter,
        roleFilter: SearchRoleFilter = _state.value.searchRoleFilter,
        scopeCurrentWorkspace: Boolean = _state.value.searchScopeCurrentWorkspace,
        includeArchived: Boolean = _state.value.searchIncludeArchived,
        immediate: Boolean = false,
    ) {
        if (isShareLink(query)) return sharing.openLink(query)
        val trimmed = query.trim()
        globalSearchJob?.cancel()
        _state.update {
            it.copy(
                searchQuery = query,
                searchEngineFilter = engineFilter,
                searchRoleFilter = roleFilter,
                searchScopeCurrentWorkspace = scopeCurrentWorkspace,
                searchIncludeArchived = includeArchived,
                searchLoading = trimmed.isNotEmpty(),
                searchError = null,
                searchHits = if (trimmed.isEmpty()) emptyList() else it.searchHits,
            )
        }
        if (trimmed.isEmpty()) return

        globalSearchJob = scope.launch {
            if (!immediate) delay(180L)
            executeGlobalSearch(
                trimmed = trimmed,
                engineFilter = engineFilter,
                roleFilter = roleFilter,
                scopeCurrentWorkspace = scopeCurrentWorkspace,
                includeArchived = includeArchived,
                allowIndexingFollowUp = true,
            )
        }
    }

    private suspend fun executeGlobalSearch(
        trimmed: String,
        engineFilter: String?,
        roleFilter: SearchRoleFilter,
        scopeCurrentWorkspace: Boolean,
        includeArchived: Boolean,
        allowIndexingFollowUp: Boolean,
    ) {
        val cur = _state.value
        val cwdScope = if (scopeCurrentWorkspace) {
            cur.activeSession?.cwd?.takeIf { it.isNotBlank() }
                ?: cur.selectedWorkspacePath.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val params = SessionSearchParams(
            query = trimmed,
            engineId = engineFilter,
            role = roleFilter,
            cwd = cwdScope,
            includeArchived = includeArchived,
            limit = 30,
            matchesPerSession = 3,
        )
        val onlineHostIds = if (!scopeCurrentWorkspace && cur.isUnifiedAllHostsView) {
            cur.orderedConnectedHosts
                .filter { it.phase == HostConnectionPhase.CONNECTED && hostPool.transportFor(it.hubId) != null }
                .map { it.hubId }
        } else {
            emptyList()
        }
        if (onlineHostIds.size > 1) {
            try {
                val results = coroutineScope {
                    onlineHostIds.map { hid ->
                        async {
                            val t = hostPool.transportFor(hid) ?: return@async null
                            val res = runCatching { t.searchSessions(params) }.getOrNull() ?: return@async null
                            hid to res
                        }
                    }.awaitAll().filterNotNull()
                }
                if (_state.value.searchQuery.trim() != trimmed) return
                val hostIdBySession = LinkedHashMap<String, String>()
                val mergedHits = mutableListOf<SessionSearchHit>()
                var totalIndexed = 0
                var totalSessions = 0
                var anyIndexing = false
                for ((hid, res) in results) {
                    totalIndexed += res.indexedSessions
                    totalSessions += res.totalSessions
                    if (res.indexing) anyIndexing = true
                    for (hit in res.hits) {
                        mergedHits.add(hit)
                        hostIdBySession[hit.sessionId] = hid
                    }
                }
                val sortedHits = mergedHits
                    .sortedWith(compareByDescending<SessionSearchHit> { it.matchCount }.thenByDescending { it.updatedAt })
                    .take(40)
                _state.update {
                    it.copy(
                        searchLoading = false,
                        searchError = null,
                        searchHits = sortedHits,
                        searchHitHostIds = hostIdBySession,
                        searchIndexedSessions = totalIndexed,
                        searchTotalSessions = totalSessions,
                        searchIndexing = anyIndexing,
                    )
                }
                if (anyIndexing && allowIndexingFollowUp) {
                    delay(850L)
                    if (_state.value.searchQuery.trim() == trimmed) {
                        executeGlobalSearch(
                            trimmed = trimmed,
                            engineFilter = engineFilter,
                            roleFilter = roleFilter,
                            scopeCurrentWorkspace = scopeCurrentWorkspace,
                            includeArchived = includeArchived,
                            allowIndexingFollowUp = false,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                if (_state.value.searchQuery.trim() != trimmed) return
                _state.update {
                    it.copy(
                        searchLoading = false,
                        searchError = err.message ?: "检索历史对话失败，请稍后重试",
                    )
                }
            }
            return
        }

        val activeHub = cur.effectiveActiveHostId
        runCatching {
            rpc.searchSessions(params)
        }.onSuccess { res ->
            if (_state.value.searchQuery.trim() != trimmed) return@onSuccess
            val hitMap = if (!activeHub.isNullOrBlank()) {
                res.hits.associate { it.sessionId to activeHub }
            } else {
                emptyMap()
            }
            _state.update {
                it.copy(
                    searchLoading = false,
                    searchError = null,
                    searchHits = res.hits,
                    searchHitHostIds = hitMap,
                    searchIndexedSessions = res.indexedSessions,
                    searchTotalSessions = res.totalSessions,
                    searchIndexing = res.indexing,
                )
            }
            if (res.indexing && allowIndexingFollowUp) {
                delay(850L)
                if (_state.value.searchQuery.trim() == trimmed) {
                    executeGlobalSearch(
                        trimmed = trimmed,
                        engineFilter = engineFilter,
                        roleFilter = roleFilter,
                        scopeCurrentWorkspace = scopeCurrentWorkspace,
                        includeArchived = includeArchived,
                        allowIndexingFollowUp = false,
                    )
                }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            if (_state.value.searchQuery.trim() != trimmed) return@onFailure
            _state.update {
                it.copy(
                    searchLoading = false,
                    searchError = err.message ?: "检索历史对话失败，请稍后重试",
                )
            }
        }
    }

    fun jumpToSearchHit(
        sessionId: String,
        targetSeq: Int,
        keepFindOpen: Boolean = false,
        highlightQuery: String? = null,
        hostId: String? = null,
    ) {
        if (sessionId.isBlank()) return
        val resolvedHostId = hostId
            ?: _state.value.drawerContentSearchHitHostIds[sessionId]
            ?: _state.value.searchHitHostIds[sessionId]
            ?: resolveHostIdForSession(sessionId, null)
        val prevHostId = _state.value.effectiveActiveHostId
        val switchingHost = !resolvedHostId.isNullOrBlank() &&
            !prevHostId.isNullOrBlank() &&
            resolvedHostId != prevHostId &&
            resolvedHostId in _state.value.connectedHosts
        val switchingSession = switchingHost || _state.value.activeSessionId != sessionId
        jumpLoadJob?.cancel()

        if (switchingHost) {
            activateHostContext(targetHubId = resolvedHostId, targetSessionId = sessionId)
        } else if (switchingSession) {
            userManuallyPickedModel = false
            userManuallyPickedEffort = false
            userManuallyPickedMode = false
            switchSubscriptionTo(sessionId, nextHostId = resolvedHostId)
        }

        val effectiveHubId = resolvedHostId ?: currentEffectiveHubId()
        val existing = cachedTranscriptFor(effectiveHubId, sessionId)
        val hasLoadedRange = existing != null &&
            existing.items.isNotEmpty() &&
            existing.earliestSeq != null &&
            targetSeq >= existing.earliestSeq &&
            targetSeq <= existing.lastSeq

        val meta = _state.value.sessions.firstOrNull { it.id == sessionId }
            ?: effectiveHubId?.let { hid -> _state.value.connectedHosts[hid]?.sessions?.firstOrNull { it.id == sessionId } }
        val resolvedHighlightQuery = (
            highlightQuery
                ?: if (keepFindOpen && !switchingSession) _state.value.inSessionFindQuery else _state.value.searchQuery
            ).trim().takeIf { it.isNotEmpty() }
        var uncollapsedGroup = false
        var clearedUnread = false
        _state.update { s ->
            val targetEngineId = meta?.engineId ?: s.selectedEngineId
            val eng = s.engines.firstOrNull { it.id == targetEngineId }
            val nextNonce = s.pendingJumpNonce + 1L
            val nextCollapsed = if (s.collapsedProjectGroupKeys.isNotEmpty()) {
                val hostSessions = effectiveHubId?.let { s.connectedHosts[it]?.sessions } ?: s.sessions
                val hostWorkspaces = effectiveHubId?.let { s.connectedHosts[it]?.workspaces } ?: s.workspaces
                val keysToRemove = buildSet {
                    if (meta != null) {
                        val roots = collectKnownProjectRoots(hostSessions, hostWorkspaces)
                        val rawGroupKey = resolveSessionProjectGroupKey(meta, roots)
                        if (rawGroupKey in s.collapsedProjectGroupKeys) add(rawGroupKey)
                        if (!effectiveHubId.isNullOrBlank()) {
                            val multiHostKey = multiHostProjectGroupKey(effectiveHubId, rawGroupKey)
                            if (multiHostKey in s.collapsedProjectGroupKeys) add(multiHostKey)
                        }
                    }
                    if (!effectiveHubId.isNullOrBlank()) {
                        val hostKey = hostSectionCollapseKey(effectiveHubId)
                        if (hostKey in s.collapsedProjectGroupKeys) add(hostKey)
                    }
                }
                if (keysToRemove.isNotEmpty()) {
                    uncollapsedGroup = true
                    s.collapsedProjectGroupKeys - keysToRemove
                } else {
                    s.collapsedProjectGroupKeys
                }
            } else {
                s.collapsedProjectGroupKeys
            }
            val unreadKeysToClear = matchingTrackingKeys(resolvedHostId ?: s.effectiveActiveHostId, sessionId, s)
            val nextUnread = s.unreadSessionKeys - unreadKeysToClear
            if (nextUnread.size != s.unreadSessionKeys.size) {
                clearedUnread = true
            }
            s.copy(
                activeSessionId = sessionId,
                activeSessionHostId = resolvedHostId ?: s.effectiveActiveHostId,
                collapsedProjectGroupKeys = nextCollapsed,
                unreadSessionKeys = nextUnread,
                loadingSessionId = if (hasLoadedRange) null else sessionId,
                checkpoints = if (switchingSession) emptyList() else s.checkpoints,
                activeSessionUsage = if (switchingSession) null else s.activeSessionUsage,
                activeSessionArtifacts = if (switchingSession) emptyList() else s.activeSessionArtifacts,
                openedArtifact = if (switchingSession) null else s.openedArtifact,
                artifactError = if (switchingSession) null else s.artifactError,
                selectedEngineId = targetEngineId,
                selectedModelId = if (switchingSession) (meta?.model ?: eng?.defaultModel ?: s.selectedModelId) else s.selectedModelId,
                selectedEffort = if (switchingSession) (meta?.reasoningEffort ?: eng?.defaultEffort ?: s.selectedEffort) else s.selectedEffort,
                selectedMode = if (switchingSession) (meta?.mode ?: eng?.defaultMode ?: s.selectedMode.asDefaultMode).forEngine(eng) else s.selectedMode,
                selectedWorkspacePath = if (switchingSession) (meta?.cwd ?: s.selectedWorkspacePath) else s.selectedWorkspacePath,
                currentBrowsePath = if (switchingSession) (meta?.cwd ?: s.currentBrowsePath) else s.currentBrowsePath,
                currentDiffWorkspacePath = if (switchingSession) (meta?.cwd ?: s.selectedWorkspacePath) else s.currentDiffWorkspacePath,
                pendingJumpSeq = if (hasLoadedRange) targetSeq else null,
                pendingJumpNonce = if (hasLoadedRange) nextNonce else s.pendingJumpNonce,
                highlightedSeq = targetSeq,
                highlightedQuery = resolvedHighlightQuery,
                inSessionFindOpen = if (keepFindOpen && !switchingSession) s.inSessionFindOpen else false,
                inSessionFindQuery = if (keepFindOpen && !switchingSession) s.inSessionFindQuery else "",
                inSessionFindMatches = if (keepFindOpen && !switchingSession) s.inSessionFindMatches else emptyList(),
                inSessionFindActiveIndex = if (keepFindOpen && !switchingSession) s.inSessionFindActiveIndex else 0,
            )
        }
        if (uncollapsedGroup || clearedUnread) {
            persistCurrentPrefs()
        }

        if (hasLoadedRange) {
            if (switchingSession) {
                scope.launch {
                    runCatching { subscribeAndCatchUp(sessionId, targetHostId = resolvedHostId) }
                    refreshSessionArtifacts(sessionId, silent = true)
                }
            }
            return
        }

        val reqToken = subscribeSeqToken
        val targetTransport = transportForHost(resolvedHostId)
        jumpLoadJob = scope.launch {
            try {
                val snap = targetTransport.subscribeSession(
                    sessionId = sessionId,
                    afterSeq = -1,
                    aroundSeq = targetSeq,
                    limit = 260,
                )
                if (_state.value.activeSessionId != sessionId || reqToken != subscribeSeqToken) {
                    return@launch
                }
                val built = reduceTranscriptBatch(SessionTranscript(), snap.events)
                    .withFallbackLatestPlan(snap.latestPlan, snap.session.updatedAt, snap.session.state)
                    .copy(
                        earliestSeq = snap.earliestSeq ?: snap.events.firstOrNull()?.seq,
                        hasMoreBefore = snap.hasMoreBefore == true,
                        hasMoreAfter = snap.hasMoreAfter == true,
                        loadingOlder = false,
                    )
                _state.update { s ->
                    if (s.activeSessionId != sessionId) return@update s
                    val updatedSessions = if (s.sessions.any { it.id == snap.session.id }) {
                        s.sessions.map { if (it.id == snap.session.id) snap.session else it }
                    } else {
                        listOf(snap.session) + s.sessions
                    }
                    s.copy(
                        sessions = updatedSessions,
                        loadingSessionId = if (s.loadingSessionId == sessionId) null else s.loadingSessionId,
                        transcripts = storeTranscriptWithLru(effectiveHubId, sessionId, built, s),
                        pendingJumpSeq = targetSeq,
                        pendingJumpNonce = s.pendingJumpNonce + 1L,
                        highlightedSeq = targetSeq,
                        highlightedQuery = resolvedHighlightQuery,
                    )
                }
                if (switchingSession) {
                    refreshSessionArtifacts(sessionId, silent = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _state.update { s ->
                    if (s.loadingSessionId == sessionId) s.copy(loadingSessionId = null) else s
                }
            }
        }
    }

    fun jumpBackToLatest(sessionId: String = _state.value.activeSessionId ?: "") {
        if (sessionId.isBlank()) return
        jumpLoadJob?.cancel()
        val reqToken = subscribeSeqToken
        jumpLoadJob = scope.launch {
            runCatching {
                val snap = rpc.subscribeSession(
                    sessionId = sessionId,
                    afterSeq = -1,
                    limit = 220,
                )
                if (_state.value.activeSessionId != sessionId || reqToken != subscribeSeqToken) {
                    return@runCatching
                }
                val built = reduceTranscriptBatch(SessionTranscript(), snap.events)
                    .withFallbackLatestPlan(snap.latestPlan, snap.session.updatedAt, snap.session.state)
                    .copy(
                        earliestSeq = snap.earliestSeq ?: snap.events.firstOrNull()?.seq,
                        hasMoreBefore = snap.hasMoreBefore == true,
                        hasMoreAfter = false,
                        loadingOlder = false,
                    )
                _state.update { s ->
                    if (s.activeSessionId != sessionId) return@update s
                    s.copy(
                        transcripts = storeTranscriptWithLru(currentEffectiveHubId(s), sessionId, built, s),
                        pendingJumpSeq = null,
                        highlightedSeq = null,
                        highlightedQuery = null,
                    )
                }
            }
        }
    }

    fun consumePendingJump() {
        if (_state.value.pendingJumpSeq != null) {
            _state.update { it.copy(pendingJumpSeq = null) }
        }
    }

    fun clearHighlightedSeq() {
        if ((_state.value.highlightedSeq != null || _state.value.highlightedQuery != null) && !_state.value.inSessionFindOpen) {
            _state.update { it.copy(highlightedSeq = null, highlightedQuery = null) }
        }
    }

    fun openInSessionFind() {
        val sid = _state.value.activeSessionId ?: return
        _state.update { it.copy(inSessionFindOpen = true) }
        val existingQuery = _state.value.inSessionFindQuery
        if (existingQuery.isNotBlank()) {
            updateInSessionFindQuery(existingQuery, targetSessionId = sid)
        }
    }

    fun closeInSessionFind() {
        inSessionFindJob?.cancel()
        _state.update {
            it.copy(
                inSessionFindOpen = false,
                inSessionFindQuery = "",
                inSessionFindMatches = emptyList(),
                inSessionFindActiveIndex = 0,
                inSessionFindLoading = false,
                highlightedSeq = null,
                highlightedQuery = null,
            )
        }
    }

    fun updateInSessionFindQuery(
        query: String,
        targetSessionId: String? = _state.value.activeSessionId,
    ) {
        val sid = targetSessionId ?: return
        inSessionFindJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            _state.update {
                it.copy(
                    inSessionFindOpen = true,
                    inSessionFindQuery = query,
                    inSessionFindMatches = emptyList(),
                    inSessionFindActiveIndex = 0,
                    inSessionFindLoading = false,
                    highlightedSeq = null,
                    highlightedQuery = null,
                )
            }
            return
        }

        // 1. Instant local match scan over already-loaded transcript items (0ms feedback)
        val localMatches = findLocalTranscriptMatches(_state.value.transcripts[sid], trimmed)
        val initialIdx = if (localMatches.isNotEmpty()) localMatches.lastIndex else 0
        val initialTarget = localMatches.getOrNull(initialIdx)
        _state.update { s ->
            s.copy(
                inSessionFindOpen = true,
                inSessionFindQuery = query,
                inSessionFindMatches = localMatches,
                inSessionFindActiveIndex = initialIdx,
                inSessionFindLoading = true,
                pendingJumpSeq = initialTarget?.seq ?: s.pendingJumpSeq,
                pendingJumpNonce = if (initialTarget != null) s.pendingJumpNonce + 1L else s.pendingJumpNonce,
                highlightedSeq = initialTarget?.seq,
                highlightedQuery = trimmed,
            )
        }

        // 2. Full-history RPC match scan via Hub FTS5 index (discovers older un-paginated turns too!)
        inSessionFindJob = scope.launch {
            delay(140L)
            runCatching {
                rpc.searchSessions(
                    SessionSearchParams(
                        query = trimmed,
                        sessionId = sid,
                        role = SearchRoleFilter.ALL,
                        includeArchived = true,
                        limit = 1,
                        matchesPerSession = 50,
                    ),
                )
            }.onSuccess { res ->
                val cur = _state.value
                if (!cur.inSessionFindOpen || cur.activeSessionId != sid || cur.inSessionFindQuery.trim() != trimmed) {
                    return@onSuccess
                }
                val remoteMatches = res.hits.firstOrNull()?.matches.orEmpty()
                val merged = if (remoteMatches.isNotEmpty()) remoteMatches else localMatches
                val currentSeq = cur.highlightedSeq
                val nextIdx = when {
                    merged.isEmpty() -> 0
                    currentSeq != null -> merged.indexOfFirst { it.seq == currentSeq }.takeIf { it >= 0 } ?: merged.lastIndex
                    else -> merged.lastIndex
                }
                val activeMatch = merged.getOrNull(nextIdx)
                _state.update { s ->
                    s.copy(
                        inSessionFindMatches = merged,
                        inSessionFindActiveIndex = nextIdx,
                        inSessionFindLoading = false,
                        highlightedSeq = activeMatch?.seq,
                        highlightedQuery = trimmed,
                    )
                }
                if (activeMatch != null && activeMatch.seq != currentSeq) {
                    jumpToSearchHit(sid, activeMatch.seq, keepFindOpen = true, highlightQuery = trimmed)
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
                _state.update { s ->
                    if (s.inSessionFindQuery.trim() == trimmed) s.copy(inSessionFindLoading = false) else s
                }
            }
        }
    }

    fun navigateInSessionFind(delta: Int) {
        val cur = _state.value
        val sid = cur.activeSessionId ?: return
        val matches = cur.inSessionFindMatches
        if (matches.isEmpty()) return
        val size = matches.size
        val nextIdx = ((cur.inSessionFindActiveIndex + delta) % size + size) % size
        val target = matches[nextIdx]
        _state.update {
            it.copy(
                inSessionFindActiveIndex = nextIdx,
                highlightedSeq = target.seq,
                highlightedQuery = cur.inSessionFindQuery.trim().takeIf { q -> q.isNotEmpty() },
            )
        }
        jumpToSearchHit(sid, target.seq, keepFindOpen = true, highlightQuery = cur.inSessionFindQuery)
    }

    private fun findLocalTranscriptMatches(
        transcript: SessionTranscript?,
        trimmedQuery: String,
    ): List<SessionSearchMatch> {
        if (transcript == null || transcript.items.isEmpty()) return emptyList()
        val terms = trimmedQuery.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (terms.isEmpty()) return emptyList()
        val lowerTerms = terms.map { it.lowercase() }
        val out = mutableListOf<SessionSearchMatch>()
        for (item in transcript.items) {
            val (role, rawText) = when (item) {
                is ChatTimelineItem.User -> SearchMatchRole.USER to item.text
                is ChatTimelineItem.Assistant -> SearchMatchRole.ASSISTANT to item.text
                else -> continue
            }
            if (item.seq < 0) continue
            val lower = rawText.lowercase()
            if (!lowerTerms.all { it in lower }) continue
            val collapsed = rawText.replace(Regex("\\s+"), " ").trim()
            val idx = collapsed.lowercase().indexOf(lowerTerms.first()).coerceAtLeast(0)
            val start = (idx - 24).coerceAtLeast(0)
            val end = (start + 120).coerceAtMost(collapsed.length)
            val snippet = collapsed.substring(start, end)
            val mStart = (idx - start).coerceIn(0, snippet.length)
            val mEnd = (mStart + lowerTerms.first().length).coerceIn(mStart, snippet.length)
            out.add(
                SessionSearchMatch(
                    seq = item.seq,
                    role = role,
                    ts = item.ts,
                    snippet = snippet,
                    matchStart = mStart,
                    matchEnd = mEnd,
                ),
            )
        }
        return out.sortedBy { it.seq }
    }

    // -----------------------------------------------------------------------
    // Scheduled Automations & Smart Triage Inbox (Multi-Host Aware)
    // -----------------------------------------------------------------------

    fun clearAutomationError() {
        _state.update { it.copy(automationError = null) }
    }

    fun selectAutomationHostScope(hostId: String?) {
        val clean = hostId?.trim()?.takeIf { it.isNotEmpty() }
        _state.update { it.copy(automationHostScopeId = clean, automationError = null) }
    }

    private fun resolveAutomationTargetHostId(explicitHostId: String?): String? =
        explicitHostId?.trim()?.takeIf { it.isNotEmpty() } ?: _state.value.effectiveActiveHostId

    private fun isAutomationHostReachable(state: ConsoleUiState, targetHubId: String?): Boolean {
        if (targetHubId.isNullOrBlank()) {
            return state.connectionStatus == ConnectionStatus.CONNECTED
        }
        val hostEntry = state.connectedHosts[targetHubId]
        if (hostEntry != null) {
            return hostEntry.isOnline && (hostPool.transportFor(targetHubId) != null || targetHubId == state.effectiveActiveHostId)
        }
        return state.connectionStatus == ConnectionStatus.CONNECTED
    }

    private fun updateHostAutomationSlice(
        targetHubId: String?,
        hostTransform: (HostConnectionState) -> HostConnectionState,
        topLevelTransform: (ConsoleUiState) -> ConsoleUiState,
    ) {
        _state.update { s ->
            val effectiveTarget = targetHubId?.takeIf { it.isNotBlank() } ?: s.effectiveActiveHostId
            val isActive = effectiveTarget == null || effectiveTarget == s.effectiveActiveHostId
            val nextConnected = if (effectiveTarget != null && s.connectedHosts.containsKey(effectiveTarget)) {
                val existing = s.connectedHosts.getValue(effectiveTarget)
                s.connectedHosts + (effectiveTarget to hostTransform(existing))
            } else {
                s.connectedHosts
            }
            val updatedHosts = s.copy(connectedHosts = nextConnected)
            if (isActive) topLevelTransform(updatedHosts) else updatedHosts
        }
    }

    fun refreshAutomations(silent: Boolean = false, hostId: String? = null) {
        val cur = _state.value
        val explicitHost = hostId?.trim()?.takeIf { it.isNotEmpty() }
        val onlineHostIds = cur.connectedHosts.values
            .filter {
                it.isOnline &&
                    (it.viewerRole == ViewerRole.OWNER || it.automationSupported) &&
                    (hostPool.transportFor(it.hubId) != null || it.hubId == cur.effectiveActiveHostId)
            }
            .map { it.hubId }
        val targetHostIds = when {
            explicitHost != null -> listOf(explicitHost)
            onlineHostIds.isNotEmpty() -> onlineHostIds
            cur.connectionStatus == ConnectionStatus.CONNECTED -> listOfNotNull(cur.effectiveActiveHostId ?: "__active__")
            else -> emptyList()
        }
        if (targetHostIds.isEmpty()) return

        scope.launch {
            if (!silent) {
                _state.update { it.copy(automationsLoading = true, automationError = null) }
            }
            try {
                data class HostAutomationRefreshResult(
                    val hubId: String,
                    val listRes: AutomationListResult? = null,
                    val runsRes: AutomationRunsResult? = null,
                    val unsupported: Boolean = false,
                    val error: String? = null,
                )

                val results = coroutineScope {
                    targetHostIds.map { hid ->
                        async {
                            val transport = if (hid == "__active__") rpc else transportForHost(hid)
                            try {
                                val listRes = transport.listAutomations()
                                val runsRes = try {
                                    transport.listAutomationRuns(limit = 80)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                }
                                HostAutomationRefreshResult(
                                    hubId = hid,
                                    listRes = listRes,
                                    runsRes = runsRes,
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: RpcCallException) {
                                val unsupported = e.code == ErrorCode.METHOD_NOT_FOUND
                                HostAutomationRefreshResult(
                                    hubId = hid,
                                    unsupported = unsupported,
                                    error = if (unsupported) null else e.message.takeIf { it.isNotBlank() } ?: "加载定时任务失败，请重试",
                                )
                            } catch (t: Throwable) {
                                HostAutomationRefreshResult(
                                    hubId = hid,
                                    error = t.message?.takeIf { it.isNotBlank() } ?: "加载定时任务失败，请重试",
                                )
                            }
                        }
                    }.awaitAll()
                }

                val nowMs = epochMillis()
                _state.update { s ->
                    var nextHosts = s.connectedHosts
                    var nextState = s.copy(automationsLoading = false)
                    var firstError: String? = null
                    var anySuccess = false

                    for (res in results) {
                        val realId = if (res.hubId == "__active__") s.effectiveActiveHostId else res.hubId
                        val isActive = realId == null || realId == s.effectiveActiveHostId
                        val listRes = res.listRes
                        if (listRes != null) {
                            anySuccess = true
                            val tz = listRes.hostTimezone.ifBlank {
                                realId?.let { nextHosts[it]?.automationHostTimezone } ?: nextState.automationHostTimezone
                            }
                            if (realId != null && nextHosts.containsKey(realId)) {
                                val existing = nextHosts.getValue(realId)
                                nextHosts = nextHosts + (
                                    realId to existing.copy(
                                        automations = listRes.automations,
                                        automationRuns = res.runsRes?.runs ?: existing.automationRuns,
                                        automationInboxCount = listRes.inboxCount,
                                        automationRunningCount = listRes.runningCount,
                                        automationHostTimezone = tz,
                                        automationSupported = true,
                                        lastActivityAtMs = nowMs,
                                    )
                                )
                            }
                            if (isActive) {
                                nextState = nextState.copy(
                                    automations = listRes.automations,
                                    automationRuns = res.runsRes?.runs ?: nextState.automationRuns,
                                    automationInboxCount = listRes.inboxCount,
                                    automationRunningCount = listRes.runningCount,
                                    automationHostTimezone = tz,
                                    automationSupported = true,
                                )
                            }
                        } else if (res.unsupported) {
                            if (realId != null && nextHosts.containsKey(realId)) {
                                val existing = nextHosts.getValue(realId)
                                nextHosts = nextHosts + (realId to existing.copy(automationSupported = false))
                            }
                            if (isActive) {
                                nextState = nextState.copy(automationSupported = false)
                            }
                        } else if (res.error != null && firstError == null) {
                            firstError = res.error
                        }
                    }

                    val resolvedError = when {
                        silent -> nextState.automationError
                        anySuccess -> null
                        firstError != null -> firstError
                        else -> nextState.automationError
                    }
                    nextState.copy(
                        connectedHosts = nextHosts,
                        automationError = resolvedError,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationsLoading = false,
                        automationError = if (silent) {
                            s.automationError
                        } else {
                            t.message?.takeIf { it.isNotBlank() } ?: "加载定时任务失败，请重试"
                        },
                    )
                }
            }
        }
    }

    fun refreshAutomationRuns(
        automationId: String? = null,
        onlyInbox: Boolean = false,
        hostId: String? = null,
    ) {
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(_state.value, targetHubId)) return
        scope.launch {
            try {
                val res = transportForHost(targetHubId).listAutomationRuns(
                    automationId = automationId,
                    onlyInbox = onlyInbox.takeIf { it },
                    limit = 100,
                )
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(
                            automationRuns = res.runs,
                            automationInboxCount = res.inboxCount,
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automationRuns = res.runs,
                            automationInboxCount = res.inboxCount,
                            automationError = null,
                        )
                    },
                )
                _state.update { it.copy(automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RpcCallException) {
                if (e.code == ErrorCode.METHOD_NOT_FOUND) {
                    updateHostAutomationSlice(
                        targetHubId = targetHubId,
                        hostTransform = { it.copy(automationSupported = false) },
                        topLevelTransform = { it.copy(automationSupported = false) },
                    )
                } else {
                    _state.update { it.copy(automationError = e.message.ifBlank { "刷新运行记录失败" }) }
                }
            } catch (t: Throwable) {
                _state.update { it.copy(automationError = t.message ?: "刷新运行记录失败") }
            }
        }
    }

    fun upsertAutomation(
        input: AutomationInput,
        hostId: String? = null,
        onSuccess: () -> Unit = {},
    ) {
        val stateSnapshot = _state.value
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(stateSnapshot, targetHubId)) {
            val hostName = stateSnapshot.hostDisplayNameFor(targetHubId) ?: stateSnapshot.activeHostDisplayName
            _state.update { it.copy(automationError = "Lework Hub 主机「$hostName」当前离线，无法保存定时任务") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(targetHubId, input.id ?: "__create__")
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val res = transportForHost(targetHubId).upsertAutomation(input)
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(
                            automations = res.automations,
                            automationSupported = true,
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automations = res.automations,
                            automationSupported = true,
                        )
                    },
                )
                _state.update { it.copy(automationActionBusyId = null, automationError = null) }
                onSuccess()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RpcCallException) {
                val unsupported = e.code == ErrorCode.METHOD_NOT_FOUND
                val hostName = _state.value.hostDisplayNameFor(targetHubId) ?: _state.value.activeHostDisplayName
                if (unsupported) {
                    updateHostAutomationSlice(
                        targetHubId = targetHubId,
                        hostTransform = { it.copy(automationSupported = false) },
                        topLevelTransform = { it.copy(automationSupported = false) },
                    )
                }
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = if (unsupported) {
                            "Lework Hub 主机「$hostName」版本过旧，暂不支持定时任务，请升级并重启 Hub"
                        } else {
                            e.message.takeIf { it.isNotBlank() } ?: "保存定时任务失败"
                        },
                    )
                }
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "保存定时任务失败",
                    )
                }
            }
        }
    }

    /**
     * Migrates or duplicates an existing automation from [sourceHostId] to [targetHostId].
     * Uses a safe two-phase commit: creates on [targetHostId] first, and only deletes on
     * [sourceHostId] after the destination write succeeds.
     */
    fun migrateAutomationToHost(
        sourceHostId: String,
        sourceAutomationId: String,
        targetHostId: String,
        input: AutomationInput,
        deleteSourceAfterSuccess: Boolean = true,
        onSuccess: () -> Unit = {},
    ) {
        if (sourceHostId == targetHostId) {
            upsertAutomation(input = input.copy(id = sourceAutomationId), hostId = targetHostId, onSuccess = onSuccess)
            return
        }
        val stateSnapshot = _state.value
        if (!isAutomationHostReachable(stateSnapshot, targetHostId)) {
            val targetName = stateSnapshot.hostDisplayNameFor(targetHostId) ?: targetHostId
            _state.update { it.copy(automationError = "目标主机「$targetName」当前离线，无法迁移定时任务") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(sourceHostId, sourceAutomationId)
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val created = transportForHost(targetHostId).upsertAutomation(input.copy(id = null))
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHostId,
                    hostTransform = { host ->
                        host.copy(
                            automations = created.automations,
                            automationSupported = true,
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automations = created.automations,
                            automationSupported = true,
                        )
                    },
                )

                var sourceCleanupWarning: String? = null
                if (deleteSourceAfterSuccess) {
                    if (isAutomationHostReachable(_state.value, sourceHostId)) {
                        try {
                            val deleted = transportForHost(sourceHostId).deleteAutomation(sourceAutomationId)
                            updateHostAutomationSlice(
                                targetHubId = sourceHostId,
                                hostTransform = { host ->
                                    host.copy(
                                        automations = deleted.automations,
                                        lastActivityAtMs = epochMillis(),
                                    )
                                },
                                topLevelTransform = { s -> s.copy(automations = deleted.automations) },
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            val srcName = _state.value.hostDisplayNameFor(sourceHostId) ?: sourceHostId
                            sourceCleanupWarning = "已在新主机创建任务，但未能移除原主机「$srcName」上的旧任务，请稍后手动清理"
                        }
                    } else {
                        val srcName = _state.value.hostDisplayNameFor(sourceHostId) ?: sourceHostId
                        sourceCleanupWarning = "已在新主机创建任务；原主机「$srcName」当前离线，上线后请手动暂停或删除旧任务"
                    }
                }

                _state.update { it.copy(automationActionBusyId = null, automationError = sourceCleanupWarning) }
                onSuccess()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RpcCallException) {
                val unsupported = e.code == ErrorCode.METHOD_NOT_FOUND
                val targetName = _state.value.hostDisplayNameFor(targetHostId) ?: targetHostId
                if (unsupported) {
                    updateHostAutomationSlice(
                        targetHubId = targetHostId,
                        hostTransform = { it.copy(automationSupported = false) },
                        topLevelTransform = { it.copy(automationSupported = false) },
                    )
                }
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = if (unsupported) {
                            "目标主机「$targetName」版本过旧，暂不支持定时任务，请升级并重启 Hub"
                        } else {
                            e.message.takeIf { it.isNotBlank() } ?: "迁移定时任务失败"
                        },
                    )
                }
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "迁移定时任务失败",
                    )
                }
            }
        }
    }

    fun deleteAutomation(automationId: String, hostId: String? = null) {
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(_state.value, targetHubId)) {
            val hostName = _state.value.hostDisplayNameFor(targetHubId) ?: _state.value.activeHostDisplayName
            _state.update { it.copy(automationError = "Lework Hub 主机「$hostName」当前离线，无法删除定时任务") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(targetHubId, automationId)
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val res = transportForHost(targetHubId).deleteAutomation(automationId)
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(automations = res.automations, lastActivityAtMs = nowMs)
                    },
                    topLevelTransform = { s -> s.copy(automations = res.automations) },
                )
                _state.update { it.copy(automationActionBusyId = null, automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "删除定时任务失败",
                    )
                }
            }
        }
    }

    fun toggleAutomation(automationId: String, enabled: Boolean, hostId: String? = null) {
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(_state.value, targetHubId)) {
            val hostName = _state.value.hostDisplayNameFor(targetHubId) ?: _state.value.activeHostDisplayName
            _state.update { it.copy(automationError = "Lework Hub 主机「$hostName」当前离线，无法切换定时任务状态") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(targetHubId, automationId)
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val res = transportForHost(targetHubId).toggleAutomation(automationId, enabled)
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(
                            automations = host.automations.map { if (it.id == res.automation.id) res.automation else it },
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automations = s.automations.map { if (it.id == res.automation.id) res.automation else it },
                        )
                    },
                )
                _state.update { it.copy(automationActionBusyId = null, automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "切换定时任务状态失败",
                    )
                }
            }
        }
    }

    fun runAutomationNow(automationId: String, hostId: String? = null) {
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(_state.value, targetHubId)) {
            val hostName = _state.value.hostDisplayNameFor(targetHubId) ?: _state.value.activeHostDisplayName
            _state.update { it.copy(automationError = "Lework Hub 主机「$hostName」当前离线，无法立即运行") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(targetHubId, automationId)
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val res = transportForHost(targetHubId).runAutomationNow(automationId)
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        val merged = (listOf(res.run) + host.automationRuns.filterNot { it.id == res.run.id })
                            .sortedByDescending { it.startedAt }
                            .take(120)
                        host.copy(automationRuns = merged, lastActivityAtMs = nowMs)
                    },
                    topLevelTransform = { s ->
                        val merged = (listOf(res.run) + s.automationRuns.filterNot { it.id == res.run.id })
                            .sortedByDescending { it.startedAt }
                            .take(120)
                        s.copy(automationRuns = merged)
                    },
                )
                _state.update { it.copy(automationActionBusyId = null, automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "立即运行失败",
                    )
                }
            }
        }
    }

    fun cancelAutomationRun(runId: String, hostId: String? = null) {
        val targetHubId = resolveAutomationTargetHostId(hostId)
        if (!isAutomationHostReachable(_state.value, targetHubId)) {
            val hostName = _state.value.hostDisplayNameFor(targetHubId) ?: _state.value.activeHostDisplayName
            _state.update { it.copy(automationError = "Lework Hub 主机「$hostName」当前离线，无法停止运行") }
            return
        }
        scope.launch {
            val busyKey = hostScopedKey(targetHubId, runId)
            _state.update { it.copy(automationActionBusyId = busyKey, automationError = null) }
            try {
                val res = transportForHost(targetHubId).cancelAutomationRun(runId)
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(
                            automationRuns = host.automationRuns.map { if (it.id == res.run.id) res.run else it },
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automationRuns = s.automationRuns.map { if (it.id == res.run.id) res.run else it },
                        )
                    },
                )
                _state.update { it.copy(automationActionBusyId = null, automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        automationActionBusyId = null,
                        automationError = t.message?.takeIf { it.isNotBlank() } ?: "停止运行失败",
                    )
                }
            }
        }
    }

    fun markAutomationRunReviewed(
        runId: String? = null,
        all: Boolean = false,
        hostId: String? = null,
    ) {
        val cur = _state.value
        val explicitHost = hostId?.trim()?.takeIf { it.isNotEmpty() }
        // In All-Hosts mode, "全部标记已处理" marks every online host that has unread inbox items.
        if (all && explicitHost == null && cur.connectedHosts.size > 1) {
            val targetIds = cur.orderedConnectedHosts
                .filter { h ->
                    h.isOnline &&
                        (h.automationInboxCount > 0 || h.automationRuns.any { it.needsReview && it.reviewedAt == null })
                }
                .map { it.hubId }
            if (targetIds.isEmpty()) return
            scope.launch {
                try {
                    val nowMs = epochMillis()
                    val outcomes = coroutineScope {
                        targetIds.map { hid ->
                            async {
                                val res = try {
                                    transportForHost(hid).markAutomationRunReviewed(runId = null, all = true)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    null
                                }
                                hid to res
                            }
                        }.awaitAll()
                    }
                    for ((hid, res) in outcomes) {
                        if (res == null) continue
                        val updatedIds = res.updatedRunIds.toSet()
                        updateHostAutomationSlice(
                            targetHubId = hid,
                            hostTransform = { host ->
                                host.copy(
                                    automationRuns = host.automationRuns.map { r ->
                                        if (r.id in updatedIds || r.needsReview) {
                                            r.copy(needsReview = false, reviewedAt = r.reviewedAt ?: nowMs)
                                        } else {
                                            r
                                        }
                                    },
                                    automationInboxCount = res.inboxCount,
                                    lastActivityAtMs = nowMs,
                                )
                            },
                            topLevelTransform = { s ->
                                s.copy(
                                    automationRuns = s.automationRuns.map { r ->
                                        if (r.id in updatedIds || r.needsReview) {
                                            r.copy(needsReview = false, reviewedAt = r.reviewedAt ?: nowMs)
                                        } else {
                                            r
                                        }
                                    },
                                    automationInboxCount = res.inboxCount,
                                )
                            },
                        )
                    }
                    _state.update { it.copy(automationError = null) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    _state.update { it.copy(automationError = t.message?.takeIf { it.isNotBlank() } ?: "标记已处理失败") }
                }
            }
            return
        }

        val targetHubId = resolveAutomationTargetHostId(explicitHost)
        if (!isAutomationHostReachable(cur, targetHubId)) return
        scope.launch {
            try {
                val res = transportForHost(targetHubId).markAutomationRunReviewed(runId = runId, all = all.takeIf { it })
                val updatedIds = res.updatedRunIds.toSet()
                val nowMs = epochMillis()
                updateHostAutomationSlice(
                    targetHubId = targetHubId,
                    hostTransform = { host ->
                        host.copy(
                            automationRuns = host.automationRuns.map { r ->
                                if (r.id in updatedIds || (all && r.needsReview)) {
                                    r.copy(needsReview = false, reviewedAt = r.reviewedAt ?: nowMs)
                                } else {
                                    r
                                }
                            },
                            automationInboxCount = res.inboxCount,
                            lastActivityAtMs = nowMs,
                        )
                    },
                    topLevelTransform = { s ->
                        s.copy(
                            automationRuns = s.automationRuns.map { r ->
                                if (r.id in updatedIds || (all && r.needsReview)) {
                                    r.copy(needsReview = false, reviewedAt = r.reviewedAt ?: nowMs)
                                } else {
                                    r
                                }
                            },
                            automationInboxCount = res.inboxCount,
                            automationError = null,
                        )
                    },
                )
                _state.update { it.copy(automationError = null) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { it.copy(automationError = t.message?.takeIf { it.isNotBlank() } ?: "标记已处理失败") }
            }
        }
    }

    // -----------------------------------------------------------------------
    // GitHub Pull Requests, Reviews, Diff & CI Checks Actions
    // -----------------------------------------------------------------------

    private var lastProbedGitHubScopeKey: String? = null
    private var nextPrDraftCommentSeq: Int = 1

    private fun resolveGitHubWorkspacePath(explicitPath: String? = null): String =
        explicitPath?.trim()?.takeIf { it.isNotEmpty() }
            ?: _state.value.activeSession?.cwd?.trim()?.takeIf { it.isNotEmpty() }
            ?: _state.value.activeWorkspaces.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            ?: _state.value.selectedWorkspacePath.trim().takeIf { it.isNotEmpty() }
            ?: _state.value.githubPr.workspacePath.trim()

    fun probeGitHubPrForWorkspace(workspacePath: String? = null, force: Boolean = false) {
        val currentState = _state.value
        if (currentState.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath(workspacePath)
        if (wsPath.isBlank()) {
            if (currentState.githubPr.probed || currentState.githubPr.available) {
                lastProbedGitHubScopeKey = null
                _state.update { it.copy(githubPr = GitHubPrUiState()) }
            }
            return
        }
        val scopeKey = "${currentState.effectiveActiveHostId.orEmpty()}::$wsPath"
        if (!force && lastProbedGitHubScopeKey == scopeKey && currentState.githubPr.probed) {
            return
        }
        lastProbedGitHubScopeKey = scopeKey
        val pathChanged = currentState.githubPr.workspacePath != wsPath
        val filter = if (pathChanged) GitHubPrListStateFilter.OPEN else currentState.githubPr.stateFilter
        if (pathChanged) {
            _state.update {
                it.copy(
                    githubPr = GitHubPrUiState(
                        workspacePath = wsPath,
                        stateFilter = filter,
                        listLoading = true,
                    ),
                )
            }
        }
        refreshGitHubPrList(workspacePath = wsPath, stateFilter = filter, autoSelectCurrent = false, silent = true)
    }

    fun refreshGitHubPrList(
        workspacePath: String? = null,
        stateFilter: GitHubPrListStateFilter? = null,
        autoSelectCurrent: Boolean = false,
        silent: Boolean = false,
    ) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath(workspacePath)
        if (wsPath.isBlank()) return
        val prev = _state.value.githubPr
        val pathChanged = prev.workspacePath != wsPath
        val effectiveFilter = stateFilter ?: if (pathChanged) GitHubPrListStateFilter.OPEN else prev.stateFilter
        lastProbedGitHubScopeKey = "${_state.value.effectiveActiveHostId.orEmpty()}::$wsPath"

        if (!silent) {
            _state.update { s ->
                val base = if (pathChanged) GitHubPrUiState(workspacePath = wsPath) else s.githubPr
                s.copy(
                    githubPr = base.copy(
                        workspacePath = wsPath,
                        stateFilter = effectiveFilter,
                        listLoading = true,
                        actionError = null,
                    ),
                )
            }
        }

        scope.launch {
            try {
                val res = rpc.fetchGitHubPrList(path = wsPath, state = effectiveFilter, limit = 30)
                if (resolveGitHubWorkspacePath(wsPath) != wsPath && _state.value.githubPr.workspacePath.isNotBlank() && _state.value.githubPr.workspacePath != wsPath) {
                    return@launch
                }
                val previouslySelected = if (pathChanged) null else _state.value.githubPr.selectedPrNumber
                _state.update { s ->
                    val cur = if (s.githubPr.workspacePath != wsPath) GitHubPrUiState(workspacePath = wsPath) else s.githubPr
                    s.copy(
                        githubPr = cur.copy(
                            workspacePath = wsPath,
                            probed = true,
                            available = res.available,
                            isGitHubRepo = res.isGitHubRepo,
                            repoSlug = res.repoSlug,
                            currentBranch = res.currentBranch,
                            currentPrNumber = res.currentPrNumber,
                            unavailableReason = res.unavailableReason,
                            stateFilter = effectiveFilter,
                            prs = res.prs,
                            listLoading = false,
                            actionError = if (silent) cur.actionError else null,
                        ),
                    )
                }

                if (res.available && res.isGitHubRepo) {
                    val targetDetail = previouslySelected
                        ?: if (autoSelectCurrent) res.currentPrNumber else null
                    if (targetDetail != null) {
                        selectGitHubPr(targetDetail, silent = silent)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (rpcErr: RpcCallException) {
                val isUnsupported = rpcErr.code == ErrorCode.METHOD_NOT_FOUND
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            workspacePath = wsPath,
                            probed = true,
                            available = if (isUnsupported) false else s.githubPr.available,
                            listLoading = false,
                            unavailableReason = if (isUnsupported) {
                                "当前 Lework Hub 主机版本较旧，升级 Hub 后即可使用 GitHub 拉取请求功能"
                            } else {
                                s.githubPr.unavailableReason
                            },
                            actionError = if (silent || isUnsupported) null else (rpcErr.message?.takeIf { it.isNotBlank() } ?: "获取 GitHub PR 列表失败"),
                        ),
                    )
                }
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            workspacePath = wsPath,
                            probed = true,
                            listLoading = false,
                            actionError = if (silent) null else (t.message?.takeIf { it.isNotBlank() } ?: "获取 GitHub PR 列表失败"),
                        ),
                    )
                }
            }
        }
    }

    fun setGitHubPrStateFilter(filter: GitHubPrListStateFilter) {
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    stateFilter = filter,
                    selectedPrNumber = null,
                    selectedPrDetail = null,
                    activeCheckLogRunId = null,
                    activeCheckLogJobId = null,
                    activeCheckLogCheckName = null,
                    activeCheckLogContent = null,
                ),
            )
        }
        refreshGitHubPrList(stateFilter = filter, autoSelectCurrent = false)
    }

    fun selectGitHubPr(number: Int, silent: Boolean = false) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        val switchingPr = _state.value.githubPr.selectedPrNumber != number
        _state.update { s ->
            val cur = s.githubPr
            s.copy(
                githubPr = cur.copy(
                    selectedPrNumber = number,
                    selectedPrDetail = if (switchingPr) null else cur.selectedPrDetail,
                    detailLoading = !silent || cur.selectedPrDetail == null,
                    diffFilePath = if (switchingPr) null else cur.diffFilePath,
                    diffContent = if (switchingPr) null else cur.diffContent,
                    diffTruncated = if (switchingPr) false else cur.diffTruncated,
                    diffForPrNumber = if (switchingPr) null else cur.diffForPrNumber,
                    prDraftReviewComments = if (switchingPr) emptyList() else cur.prDraftReviewComments,
                    activeCheckLogRunId = if (switchingPr) null else cur.activeCheckLogRunId,
                    activeCheckLogJobId = if (switchingPr) null else cur.activeCheckLogJobId,
                    activeCheckLogCheckName = if (switchingPr) null else cur.activeCheckLogCheckName,
                    activeCheckLogContent = if (switchingPr) null else cur.activeCheckLogContent,
                    actionError = if (silent) cur.actionError else null,
                ),
            )
        }

        scope.launch {
            try {
                val res = rpc.fetchGitHubPrDetail(path = wsPath, number = number)
                val detail = res.pr
                _state.update { s ->
                    val cur = s.githubPr
                    if (cur.selectedPrNumber != number) return@update s
                    val syncedList = if (detail != null) {
                        val exists = cur.prs.any { it.number == detail.summary.number }
                        if (exists) {
                            cur.prs.map { if (it.number == detail.summary.number) detail.summary else it }
                        } else {
                            cur.prs
                        }
                    } else {
                        cur.prs
                    }
                    s.copy(
                        githubPr = cur.copy(
                            repoSlug = res.repoSlug ?: cur.repoSlug,
                            currentBranch = res.currentBranch ?: cur.currentBranch,
                            selectedPrDetail = detail,
                            prs = syncedList,
                            detailLoading = false,
                        ),
                    )
                }
                if (detail != null && _state.value.githubPr.activeSubTab == GitHubPrSubTab.DIFF) {
                    val curDiff = _state.value.githubPr
                    if (curDiff.diffForPrNumber != number || curDiff.diffContent == null) {
                        openGitHubPrDiff(number, curDiff.diffFilePath)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            detailLoading = false,
                            actionError = if (silent) s.githubPr.actionError else (t.message?.takeIf { it.isNotBlank() } ?: "获取 PR #$number 详情失败"),
                        ),
                    )
                }
            }
        }
    }

    fun backToGitHubPrList() {
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    selectedPrNumber = null,
                    selectedPrDetail = null,
                    detailLoading = false,
                    diffLoading = false,
                    diffFilePath = null,
                    diffContent = null,
                    diffTruncated = false,
                    diffForPrNumber = null,
                    activeCheckLogRunId = null,
                    activeCheckLogJobId = null,
                    activeCheckLogCheckName = null,
                    activeCheckLogContent = null,
                    actionError = null,
                ),
            )
        }
    }

    fun setGitHubPrSubTab(tab: GitHubPrSubTab) {
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(activeSubTab = tab))
        }
        if (tab == GitHubPrSubTab.DIFF) {
            val gh = _state.value.githubPr
            val prNum = gh.selectedPrNumber ?: return
            if (gh.diffForPrNumber != prNum || gh.diffContent == null) {
                openGitHubPrDiff(prNum, gh.diffFilePath)
            }
        }
    }

    fun openGitHubPrDiff(number: Int, filePath: String? = null) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    activeSubTab = GitHubPrSubTab.DIFF,
                    diffLoading = true,
                    diffFilePath = filePath,
                    actionError = null,
                ),
            )
        }
        scope.launch {
            try {
                val res = rpc.fetchGitHubPrDiff(path = wsPath, number = number, filePath = filePath)
                _state.update { s ->
                    if (s.githubPr.selectedPrNumber != number) return@update s
                    s.copy(
                        githubPr = s.githubPr.copy(
                            diffLoading = false,
                            diffFilePath = filePath,
                            diffContent = res.diff,
                            diffTruncated = res.truncated,
                            diffForPrNumber = number,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            diffLoading = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "获取 PR #$number 差异失败",
                        ),
                    )
                }
            }
        }
    }

    fun loadGitHubCheckLog(runId: String, jobId: String?, checkName: String) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    activeCheckLogRunId = runId,
                    activeCheckLogJobId = jobId,
                    activeCheckLogCheckName = checkName,
                    activeCheckLogContent = null,
                    activeCheckLogTruncated = false,
                    checkLogLoading = true,
                    actionError = null,
                ),
            )
        }
        scope.launch {
            try {
                val res = rpc.fetchGitHubCheckLog(path = wsPath, runId = runId, jobId = jobId)
                _state.update { s ->
                    if (s.githubPr.activeCheckLogRunId != runId || s.githubPr.activeCheckLogJobId != jobId) return@update s
                    s.copy(
                        githubPr = s.githubPr.copy(
                            activeCheckLogContent = res.log,
                            activeCheckLogTruncated = res.truncated,
                            checkLogLoading = false,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            checkLogLoading = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "读取 CI 日志失败",
                        ),
                    )
                }
            }
        }
    }

    fun closeGitHubCheckLog() {
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    activeCheckLogRunId = null,
                    activeCheckLogJobId = null,
                    activeCheckLogCheckName = null,
                    activeCheckLogContent = null,
                    activeCheckLogTruncated = false,
                    checkLogLoading = false,
                ),
            )
        }
    }

    fun rerunGitHubFailedJobs(runId: String) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionBusy = true, actionError = null, actionNotice = null))
        }
        scope.launch {
            try {
                val res = rpc.rerunGitHubFailedJobs(path = wsPath, runId = runId)
                _state.update { s ->
                    s.copy(githubPr = s.githubPr.copy(actionBusy = false, actionNotice = res.message))
                }
                val selectedNum = _state.value.githubPr.selectedPrNumber
                if (selectedNum != null) {
                    delay(1_200L)
                    selectGitHubPr(selectedNum, silent = true)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "重新运行失败任务失败",
                        ),
                    )
                }
            }
        }
    }

    fun submitGitHubPrReview(
        number: Int,
        event: GitHubReviewEvent,
        body: String,
        includeDraftComments: Boolean = false,
        onSuccess: (() -> Unit)? = null,
    ) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        val draftInputs = if (includeDraftComments) {
            _state.value.githubPr.prDraftReviewComments.map { it.toGitHubInlineComment() }
        } else {
            emptyList()
        }
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionBusy = true, actionError = null, actionNotice = null))
        }
        scope.launch {
            try {
                val res = rpc.submitGitHubPrReview(
                    path = wsPath,
                    number = number,
                    event = event,
                    body = body.trim().ifEmpty { null },
                    comments = draftInputs.takeIf { it.isNotEmpty() },
                )
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionNotice = res.message,
                            prDraftReviewComments = if (includeDraftComments) emptyList() else s.githubPr.prDraftReviewComments,
                        ),
                    )
                }
                onSuccess?.invoke()
                selectGitHubPr(number, silent = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "提交 PR 评审失败",
                        ),
                    )
                }
            }
        }
    }

    fun replyGitHubReviewThread(
        threadId: String,
        body: String,
        onSuccess: (() -> Unit)? = null,
    ) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        val trimmed = body.trim()
        if (wsPath.isBlank() || trimmed.isEmpty()) return
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionBusy = true, actionError = null, actionNotice = null))
        }
        scope.launch {
            try {
                val res = rpc.replyGitHubReviewThread(path = wsPath, threadId = threadId, body = trimmed)
                _state.update { s ->
                    s.copy(githubPr = s.githubPr.copy(actionBusy = false, actionNotice = res.message))
                }
                onSuccess?.invoke()
                _state.value.githubPr.selectedPrNumber?.let { selectGitHubPr(it, silent = true) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "回复评审讨论失败",
                        ),
                    )
                }
            }
        }
    }

    fun toggleGitHubReviewThreadResolved(threadId: String, resolved: Boolean) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionBusy = true, actionError = null, actionNotice = null))
        }
        scope.launch {
            try {
                val res = rpc.setGitHubReviewThreadResolved(path = wsPath, threadId = threadId, resolved = resolved)
                _state.update { s ->
                    val detail = s.githubPr.selectedPrDetail
                    val patchedDetail = detail?.copy(
                        reviewThreads = detail.reviewThreads.map { t ->
                            if (t.id == threadId) t.copy(isResolved = resolved) else t
                        },
                    )
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionNotice = res.message,
                            selectedPrDetail = patchedDetail,
                        ),
                    )
                }
                _state.value.githubPr.selectedPrNumber?.let { selectGitHubPr(it, silent = true) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "更新讨论状态失败",
                        ),
                    )
                }
            }
        }
    }

    fun mergeGitHubPr(
        number: Int,
        method: GitHubMergeMethod = GitHubMergeMethod.SQUASH,
        deleteBranch: Boolean = false,
        auto: Boolean = false,
        onSuccess: (() -> Unit)? = null,
    ) {
        if (_state.value.connectionStatus != ConnectionStatus.CONNECTED) return
        val wsPath = resolveGitHubWorkspacePath()
        if (wsPath.isBlank()) return
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionBusy = true, actionError = null, actionNotice = null))
        }
        scope.launch {
            try {
                val res = rpc.mergeGitHubPr(
                    path = wsPath,
                    number = number,
                    method = method,
                    deleteBranch = deleteBranch,
                    auto = auto,
                )
                _state.update { s ->
                    s.copy(githubPr = s.githubPr.copy(actionBusy = false, actionNotice = res.message))
                }
                onSuccess?.invoke()
                refreshGitHubPrList(workspacePath = wsPath, autoSelectCurrent = false, silent = true)
                selectGitHubPr(number, silent = true)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                _state.update { s ->
                    s.copy(
                        githubPr = s.githubPr.copy(
                            actionBusy = false,
                            actionError = t.message?.takeIf { it.isNotBlank() } ?: "合并 PR #$number 失败",
                        ),
                    )
                }
            }
        }
    }

    fun addPrDraftReviewComment(
        filePath: String,
        lineNumber: Int,
        side: DiffReviewSide,
        codeSnippet: String,
        comment: String,
    ) {
        val clean = comment.trim()
        if (filePath.isBlank() || clean.isEmpty()) return
        val entry = DiffReviewComment(
            id = "pr_rev_${nextPrDraftCommentSeq++}",
            filePath = filePath,
            lineNumber = lineNumber,
            side = side,
            codeSnippet = codeSnippet,
            comment = clean,
        )
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(prDraftReviewComments = s.githubPr.prDraftReviewComments + entry))
        }
    }

    fun updatePrDraftReviewComment(commentId: String, comment: String) {
        val clean = comment.trim()
        if (clean.isEmpty()) return
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    prDraftReviewComments = s.githubPr.prDraftReviewComments.map {
                        if (it.id == commentId) it.copy(comment = clean) else it
                    },
                ),
            )
        }
    }

    fun removePrDraftReviewComment(commentId: String) {
        _state.update { s ->
            s.copy(
                githubPr = s.githubPr.copy(
                    prDraftReviewComments = s.githubPr.prDraftReviewComments.filterNot { it.id == commentId },
                ),
            )
        }
    }

    fun clearPrDraftReviewComments() {
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(prDraftReviewComments = emptyList()))
        }
    }

    fun sendPrDraftReviewCommentsToAgent(sendImmediately: Boolean): Boolean {
        val comments = _state.value.githubPr.prDraftReviewComments
        if (comments.isEmpty()) return false
        val formatted = formatDiffReviewCommentsPrompt(comments)
        if (formatted.isBlank()) return false
        val count = comments.size
        val hasActiveSession = _state.value.activeSessionId != null
        return if (sendImmediately && hasActiveSession) {
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        prDraftReviewComments = emptyList(),
                        actionNotice = "已将 $count 条 PR 批注发送给助手",
                        actionError = null,
                    ),
                )
            }
            sendPrompt(formatted)
            true
        } else {
            val existingDraft = _state.value.activeDraftText.trim()
            val merged = if (existingDraft.isEmpty()) formatted else "$existingDraft\n\n$formatted"
            updateSessionDraft(merged, merged.length, updateMentions = false)
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        prDraftReviewComments = emptyList(),
                        actionNotice = "已将 $count 条 PR 批注填入输入框",
                        actionError = null,
                    ),
                )
            }
            true
        }
    }

    fun sendCiFailureToAgent(
        checkRun: GitHubPrCheckRun,
        log: String,
        sendImmediately: Boolean = true,
    ): Boolean {
        val pr = _state.value.githubPr.selectedPrSummary ?: return false
        val prompt = formatFixCiPrompt(
            pr = pr,
            checkName = checkRun.name,
            workflow = checkRun.workflow,
            log = log,
        )
        val hasActiveSession = _state.value.activeSessionId != null
        return if (sendImmediately && hasActiveSession) {
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        actionNotice = "已将「${checkRun.name}」失败日志发给助手排查修复",
                        actionError = null,
                    ),
                )
            }
            sendPrompt(prompt)
            true
        } else {
            val existingDraft = _state.value.activeDraftText.trim()
            val merged = if (existingDraft.isEmpty()) prompt else "$existingDraft\n\n$prompt"
            updateSessionDraft(merged, merged.length, updateMentions = false)
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        actionNotice = "已将「${checkRun.name}」失败日志填入输入框",
                        actionError = null,
                    ),
                )
            }
            true
        }
    }

    fun sendGitHubReviewThreadsToAgent(
        threads: List<GitHubReviewThread>,
        sendImmediately: Boolean = true,
    ): Boolean {
        val pr = _state.value.githubPr.selectedPrSummary ?: return false
        if (threads.isEmpty()) return false
        val prompt = formatAddressReviewThreadsPrompt(pr = pr, threads = threads)
        if (prompt.isBlank()) return false
        val hasActiveSession = _state.value.activeSessionId != null
        return if (sendImmediately && hasActiveSession) {
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        actionNotice = "已将 ${threads.size} 条评审讨论交给助手处理",
                        actionError = null,
                    ),
                )
            }
            sendPrompt(prompt)
            true
        } else {
            val existingDraft = _state.value.activeDraftText.trim()
            val merged = if (existingDraft.isEmpty()) prompt else "$existingDraft\n\n$prompt"
            updateSessionDraft(merged, merged.length, updateMentions = false)
            _state.update { s ->
                s.copy(
                    githubPr = s.githubPr.copy(
                        actionNotice = "已将 ${threads.size} 条评审讨论填入输入框",
                        actionError = null,
                    ),
                )
            }
            true
        }
    }

    fun clearGitHubPrFeedback() {
        _state.update { s ->
            s.copy(githubPr = s.githubPr.copy(actionNotice = null, actionError = null))
        }
    }

    // -------------------------------------------------------------------------
    // Hub Plugin Architecture (`hub.plugins.v1`): TurnGrants, Portals & QuickActions
    // -------------------------------------------------------------------------

    fun toggleTurnGrant(grantId: String) {
        val cleanId = grantId.trim()
        if (cleanId.isEmpty()) return
        _state.update { s ->
            val specs = s.activeGrantSpecs
            if (specs.none { it.id == cleanId }) return@update s
            val draftKey = s.grantKeyFor(s.activeSessionId)
            val currentEnabled = s.effectiveEnabledTurnGrants
            val nextEnabled = if (cleanId in currentEnabled) {
                currentEnabled - cleanId
            } else {
                currentEnabled + cleanId
            }
            s.copy(
                enabledTurnGrantsByDraft = s.enabledTurnGrantsByDraft + (draftKey to nextEnabled),
            )
        }
    }

    fun setTurnGrantSelections(grantId: String, selectedOptionIds: List<String>) {
        val cleanId = grantId.trim()
        if (cleanId.isEmpty()) return
        _state.update { s ->
            val spec = s.activeGrantSpecs.firstOrNull { it.id == cleanId } ?: return@update s
            val maxSel = spec.maxSelections ?: Int.MAX_VALUE
            val validOptionIds = spec.options.map { it.id }.toSet()
            val cleaned = selectedOptionIds
                .map { it.trim() }
                .filter { it.isNotEmpty() && (validOptionIds.isEmpty() || it in validOptionIds) }
                .distinct()
                .take(maxSel.coerceAtLeast(1))
            val draftKey = s.grantKeyFor(s.activeSessionId)
            val prevForDraft = s.turnGrantSelectionsByDraft[draftKey].orEmpty()
            val nextForDraft = if (cleaned.isEmpty()) {
                prevForDraft - cleanId
            } else {
                prevForDraft + (cleanId to cleaned)
            }
            val currentEnabled = s.effectiveEnabledTurnGrants
            val nextEnabled = if (cleaned.isNotEmpty()) currentEnabled + cleanId else currentEnabled - cleanId
            s.copy(
                turnGrantSelectionsByDraft = s.turnGrantSelectionsByDraft + (draftKey to nextForDraft),
                enabledTurnGrantsByDraft = s.enabledTurnGrantsByDraft + (draftKey to nextEnabled),
            )
        }
    }

    fun refreshPortals(refreshHealth: Boolean = true) {
        val initial = _state.value
        if (initial.connectionStatus != ConnectionStatus.CONNECTED || initial.portalsRefreshing) return
        val hostId = initial.effectiveActiveHostId
        val targetTransport = transportForHost(hostId)
        _state.update { it.copy(portalsRefreshing = true, pluginPanel = it.pluginPanel.copy(refreshFailed = false)) }
        scope.launch {
            val fetched = runCatching { targetTransport.listPortals(refreshHealth = refreshHealth) }.getOrNull()
            _state.update { s ->
                if (s.effectiveActiveHostId != hostId || s.viewerRole != initial.viewerRole) return@update s
                val updatedPortals = fetched ?: s.portals
                val updatedHosts = if (fetched != null && hostId != null && hostId in s.connectedHosts) {
                    val cur = s.connectedHosts[hostId]
                    if (cur != null) s.connectedHosts + (hostId to cur.copy(portals = fetched)) else s.connectedHosts
                } else {
                    s.connectedHosts
                }
                s.copy(
                    portals = updatedPortals,
                    pluginPanel = s.pluginPanel.copy(refreshFailed = fetched == null),
                    portalsRefreshing = false,
                    connectedHosts = updatedHosts,
                )
            }
        }
    }

    fun openPortalItem(item: PortalItem) {
        val url = item.url.trim()
        if (!isSafeExternalLink(url)) {
            showPromptNotice("该应用入口地址不受信任，已阻止打开")
            return
        }
        val initial = _state.value
        val catalogItem = initial.visiblePortal(item.id)
        if ((item.embeddedOnly || catalogItem?.embeddedOnly == true) && item != catalogItem) {
            showPromptNotice("应用入口已变更，请刷新后重新打开")
            return
        }
        val launch = {
            val current = _state.value
            if (initial.effectiveActiveHostId == current.effectiveActiveHostId &&
                initial.viewerRole == current.viewerRole && initial.visiblePortal(item.id) == current.visiblePortal(item.id)
            ) {
                launchVerifiedPortalItem(item, url)
            }
        }
        if (item.requireBiometric) {
            requestBiometricAuth("打开「${item.title}」前请验证身份") { passed ->
                if (passed) {
                    launch()
                } else {
                    showPromptNotice("未通过身份验证，已取消打开「${item.title}」")
                }
            }
        } else {
            launch()
        }
    }

    private fun onPortalOpened(id: String) {
        _state.update { it.copy(pluginPanel = it.pluginPanel.recordVisit(id).copy(homeOpen = false)) }
    }

    private fun portalFallback(item: PortalItem, url: String) {
        if (item.embeddedOnly) {
            showPromptNotice("「${item.title}」仅支持在应用内打开，请检查客户端与内网连接")
        } else {
            openExternalUrl(url)
            onPortalOpened(item.id)
        }
    }

    private fun launchVerifiedPortalItem(item: PortalItem, url: String) {
        val useInApp = supportsInAppPortalBrowser() && item.channel != PortalChannel.CUSTOMTAB
        if (!useInApp) {
            portalFallback(item, url)
            return
        }
        val stateSnap = _state.value
        val isTailnet = item.channel == PortalChannel.TAILNET
        if (isTailnet && stateSnap.tsnetStatus.backendState != "Running") {
            val tsEnabled = loadSavedTsnetEnabled()
            if (stateSnap.tsnetStatus.available && tsEnabled) {
                scope.launch {
                    val refreshed = runCatching {
                        startMobileTsnet(loadSavedTsnetControlUrl())
                    }.getOrElse { _state.value.tsnetStatus }
                    _state.update { it.copy(tsnetStatus = refreshed) }
                    if (refreshed.backendState == "Running") {
                        val current = _state.value
                        if (current.effectiveActiveHostId == stateSnap.effectiveActiveHostId &&
                            current.viewerRole == stateSnap.viewerRole && current.visiblePortal(item.id) == stateSnap.visiblePortal(item.id)
                        ) dispatchInAppPortal(item, url)
                    } else {
                        val hint = if (refreshed.backendState == "Starting") {
                            "内嵌 Tailscale 正在连接，请稍候再打开「${item.title}」"
                        } else {
                            "请先连接内嵌 Tailscale 网络，再免 VPN 打开「${item.title}」"
                        }
                        showPromptNotice(hint)
                    }
                }
                return
            }
            if (item.embeddedOnly) {
                // The OS may already have a private route. Still use the isolated in-app view.
                dispatchInAppPortal(item.copy(channel = PortalChannel.DIRECT), url)
            } else {
                portalFallback(item, url)
            }
            return
        }
        dispatchInAppPortal(item, url)
    }

    private fun dispatchInAppPortal(item: PortalItem, url: String) {
        val request = buildInAppPortalRequest(
            item = item,
            siblingPortals = _state.value.portals,
            viewerRole = _state.value.viewerRole,
        )
        if (request == null) {
            portalFallback(item, url)
            return
        }
        val launched = openPortalInApp(request) { errMsg ->
            val clean = errMsg.trim().takeIf { it.isNotEmpty() }
                ?: "无法在应用内打开「${item.title}」"
            showPromptNotice(clean)
        }
        if (launched) {
            onPortalOpened(item.id)
        } else {
            portalFallback(item, url)
        }
    }

    fun showPluginHome(show: Boolean, hostId: String? = null) {
        val cleanHostId = hostId?.trim()?.takeIf { it.isNotEmpty() }
        if (show && !focusPluginHost(cleanHostId) { hasPluginHomeCapabilities(it.portals, it.quickActions, it.viewerRole) }) {
            return
        }
        _state.update { s ->
            val hostMatches = cleanHostId == null || s.effectiveActiveHostId == cleanHostId
            val allowed = show && s.hasEnteredWorkspace && s.hasMatchingTopLevelHost() && hostMatches && s.hasPluginHome
            s.copy(pluginPanel = s.pluginPanel.copy(homeOpen = allowed))
        }
    }

    fun togglePinnedPortal(id: String) {
        var changed = false
        _state.update { s ->
            changed = false
            val portal = s.visiblePortal(id) ?: return@update s
            val hostId = s.effectiveActiveHostId?.trim().orEmpty()
            if (hostId.isEmpty()) {
                return@update s.copy(pluginPanel = s.pluginPanel.togglePin(portal.id))
            }
            val nextPinnedPortals = s.pinnedPortals.togglePinnedPortal(hostId, s.viewerRole, portal.id)
            changed = true
            s.copy(
                pinnedPortals = nextPinnedPortals,
                pluginPanel = s.pluginPanel.copy(
                    pinned = nextPinnedPortals.pinnedIdsFor(hostId, s.viewerRole),
                ),
            )
        }
        if (changed) {
            persistCurrentPrefs()
        }
    }

    fun dismissActionReceipt() {
        _state.update { it.copy(pluginPanel = it.pluginPanel.copy(receipt = null)) }
    }

    fun openReceiptTarget() {
        val s = _state.value
        val result = s.pluginPanel.receipt?.result ?: return
        val target = s.receiptTarget(result)
        if (target != null) {
            openPortalItem(target)
        } else if (result.portalId == null && result.portalPath == null) {
            result.url?.trim()?.takeIf(::isSafeExternalLink)?.let { openExternalUrl(it) }
        }
    }

    fun addReceiptToDraft() {
        val s = _state.value
        val receipt = s.pluginPanel.receipt ?: return
        val note = "【${receipt.title}】${receipt.result.message.trim()}"
        val draft = if (s.activeDraftText.isBlank()) note else s.activeDraftText + "\n" + note
        updateSessionDraft(draft, updateMentions = false, expectedDraftKey = s.activeDraftKey)
        dismissActionReceipt()
    }

    internal fun focusPluginHost(
        hostId: String?,
        accept: (HostConnectionState) -> Boolean = { true },
    ): Boolean {
        val clean = hostId?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val cur = _state.value
        if (clean == cur.effectiveActiveHostId) return true
        val target = cur.connectedHosts[clean] ?: return false
        if (!accept(target)) return false
        return activateHostContext(targetHubId = clean, targetSessionId = null)
    }

    fun openQuickAction(spec: QuickActionSpec) {
        _state.update {
            if (!it.hasEnteredWorkspace || !it.hasMatchingTopLevelHost() ||
                it.quickActionBusy || spec !in it.quickActions ||
                (spec.roles.isNotEmpty() && it.viewerRole !in spec.roles)
            ) return@update it
            it.copy(activeQuickAction = spec, quickActionError = null)
        }
    }

    fun dismissQuickAction() {
        _state.update {
            if (it.quickActionBusy) it else it.copy(activeQuickAction = null, quickActionError = null)
        }
    }

    fun submitQuickAction(actionId: String, values: Map<String, String>) {
        val initial = _state.value
        val spec = initial.activeQuickAction?.takeIf { it.id == actionId } ?: return
        if (initial.quickActionBusy || spec !in initial.quickActions) return
        for (field in spec.fields) {
            if (field.required && values[field.id]?.trim().isNullOrEmpty()) {
                _state.update { it.copy(quickActionError = "请填写「${field.label}」") }
                return
            }
        }
        val hostId = initial.effectiveActiveHostId
        val targetTransport = transportForHost(hostId)
        val ticket = Any()
        _state.update {
            if (it.quickActionBusy || it.activeQuickAction !== spec || it.effectiveActiveHostId != hostId ||
                it.viewerRole != initial.viewerRole
            ) it else it.copy(
                quickActionBusy = true,
                quickActionError = null,
                pluginPanel = it.pluginPanel.copy(submitting = ticket),
            )
        }
        if (_state.value.pluginPanel.submitting !== ticket) return
        val timeoutMs = spec.timeoutMs?.toLong()?.coerceIn(MIN_QUICK_ACTION_TIMEOUT_MS, MAX_QUICK_ACTION_TIMEOUT_MS)
            ?: DEFAULT_QUICK_ACTION_TIMEOUT_MS
        scope.launch {
            val result = runCatching {
                targetTransport.invokeQuickAction(actionId = actionId, values = values, timeoutMs = timeoutMs)
            }.getOrElse { err ->
                QuickActionInvokeResult(ok = false, message = err.message?.trim().orEmpty().ifBlank { "请求失败，请检查与主机的连接" })
            }
            val message = result.message.trim().ifBlank { if (result.ok) "已完成「${spec.title}」" else "执行失败，请稍后重试" }
            val hasReceipt = result.ok && (result.portalId != null || result.url?.let(::isSafeExternalLink) == true)
            var notify = false
            _state.update { s ->
                notify = false
                if (s.pluginPanel.submitting !== ticket || s.effectiveActiveHostId != hostId ||
                    s.viewerRole != initial.viewerRole
                ) return@update s
                notify = result.ok && !hasReceipt
                s.copy(
                    activeQuickAction = if (result.ok) null else spec,
                    quickActionBusy = false,
                    quickActionError = if (result.ok) null else message,
                    pluginPanel = s.pluginPanel.copy(
                        submitting = null,
                        receipt = if (hasReceipt) ActionReceipt(spec.title, result.copy(message = message)) else null,
                    ),
                )
            }
            if (notify) showPromptNotice(message)
        }
    }
}

internal fun parsePairingPayload(raw: String): QrPairingPayloadDto? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    return runCatching {
        if (trimmed.startsWith("lework://", ignoreCase = true)) {
            val query = trimmed.substringAfter('?', "")
            val rawD = query
                .split('&')
                .firstOrNull { it.startsWith("d=") }
                ?.removePrefix("d=")
                ?.trim()
                ?: return null
            val cleanB64 = rawD
                .replace("%2B", "+")
                .replace("%2F", "/")
                .replace("%3D", "=")
                .replace('+', '-')
                .replace('/', '_')
                .trimEnd('=')
            val padded = cleanB64 + "=".repeat((4 - cleanB64.length % 4) % 4)
            val json = Base64.UrlSafe.decode(padded).decodeToString()
            ProtocolJson.decodeFromString(QrPairingPayloadDto.serializer(), json)
        } else if (trimmed.startsWith("{")) {
            ProtocolJson.decodeFromString(QrPairingPayloadDto.serializer(), trimmed)
        } else {
            null
        }
    }.getOrNull()
}

internal fun extractMentionQueryAtCursor(text: String, cursorIndex: Int = text.length): String? {
    if (text.isEmpty()) return null
    val safeCursor = cursorIndex.coerceIn(0, text.length)
    val beforeCursor = text.substring(0, safeCursor)
    val atIdx = beforeCursor.lastIndexOf('@')
    if (atIdx < 0) return null
    if (atIdx > 0 && !beforeCursor[atIdx - 1].isWhitespace()) return null
    val tail = beforeCursor.substring(atIdx + 1)
    if (tail.any { it.isWhitespace() }) return null
    return tail
}

internal fun extractTrailingMentionQuery(text: String): String? =
    extractMentionQueryAtCursor(text, text.length)

internal fun replaceMentionAtCursor(
    text: String,
    relativeFilePath: String,
    cursorIndex: Int = text.length,
): Pair<String, Int> {
    val safeCursor = cursorIndex.coerceIn(0, text.length)
    val beforeCursor = text.substring(0, safeCursor)
    val suffix = text.substring(safeCursor)
    val atIdx = beforeCursor.lastIndexOf('@')
    if (atIdx < 0) {
        val needsLeadingSpace = beforeCursor.isNotEmpty() && !beforeCursor.last().isWhitespace()
        val lead = if (needsLeadingSpace) " " else ""
        val hasTrailingSpace = suffix.startsWith(' ')
        val trail = if (hasTrailingSpace) "" else " "
        val inserted = "$lead@$relativeFilePath$trail"
        val nextText = beforeCursor + inserted + suffix
        val nextCursor = beforeCursor.length + lead.length + 1 + relativeFilePath.length + 1
        return nextText to nextCursor.coerceAtMost(nextText.length)
    }
    val prefix = beforeCursor.substring(0, atIdx)
    val hasTrailingSpace = suffix.startsWith(' ')
    val insertion = if (hasTrailingSpace) "@$relativeFilePath" else "@$relativeFilePath "
    val nextText = prefix + insertion + suffix
    val nextCursor = (prefix.length + 1 + relativeFilePath.length + 1).coerceAtMost(nextText.length)
    return nextText to nextCursor
}

internal fun insertAtTriggerAtCursor(
    text: String,
    cursorIndex: Int = text.length,
): Pair<String, Int> {
    val safeCursor = cursorIndex.coerceIn(0, text.length)
    val before = text.substring(0, safeCursor)
    val after = text.substring(safeCursor)
    val insert = if (before.isEmpty() || before.last().isWhitespace()) "@" else " @"
    val nextText = before + insert + after
    val nextCursor = before.length + insert.length
    return nextText to nextCursor
}

internal fun replaceTrailingMention(text: String, relativeFilePath: String): String =
    replaceMentionAtCursor(text, relativeFilePath, text.length).first

private fun decodeUrlComponent(encoded: String): String {
    val bytes = mutableListOf<Byte>()
    var i = 0
    while (i < encoded.length) {
        val ch = encoded[i]
        if (ch == '%' && i + 2 < encoded.length) {
            val hex = encoded.substring(i + 1, i + 3).toIntOrNull(16)
            if (hex != null) {
                bytes.add(hex.toByte())
                i += 3
                continue
            }
        } else if (ch == '+') {
            bytes.add(' '.code.toByte())
            i++
            continue
        }
        bytes.addAll(ch.toString().encodeToByteArray().toList())
        i++
    }
    return bytes.toByteArray().decodeToString()
}

internal fun parseSessionDeepLink(raw: String): Pair<String?, String?>? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("lework://session", ignoreCase = true)) return null
    val afterPrefix = trimmed.substring("lework://session".length)
    if (afterPrefix.isNotEmpty() && afterPrefix[0] != '/' && afterPrefix[0] != '?') return null

    val pathPart = afterPrefix.substringBefore('?').trim('/')
    val queryPart = afterPrefix.substringAfter('?', "")
    val params = queryPart
        .split('&')
        .filter { it.contains('=') }
        .associate {
            val k = it.substringBefore('=').trim()
            val v = decodeUrlComponent(it.substringAfter('=').trim())
            k to v
        }

    val sessionId = params["id"]?.takeIf { it.isNotEmpty() }
        ?: pathPart.takeIf { it.isNotEmpty() }?.let { decodeUrlComponent(it) }
    val hubId = params["hubId"]?.takeIf { it.isNotEmpty() }
    return sessionId to hubId
}

/**
 * Strictly remaps a pre-restart Hub-managed `sess_*` session to its persisted `host:*` counterpart
 * without ever hijacking an unrelated active session sharing the same repository `cwd`.
 */
internal fun findRemappedHostSession(
    prevMeta: SessionMeta?,
    fallbackEngineId: String,
    candidates: List<SessionMeta>,
): SessionMeta? {
    val targetEngineId = prevMeta?.engineId ?: fallbackEngineId
    val hostCandidates = candidates.filter {
        it.id.startsWith("host:") && it.engineId == targetEngineId
    }
    if (hostCandidates.isEmpty()) return null

    val prevTitle = prevMeta?.title?.trim().orEmpty()
    val prevCwd = prevMeta?.cwd?.trim().orEmpty()
    val hasSpecificTitle = prevTitle.isNotEmpty() && !prevTitle.contains(" · ")

    if (hasSpecificTitle) {
        if (prevCwd.isNotEmpty()) {
            val byTitleAndCwd = hostCandidates.filter {
                it.title.trim() == prevTitle && it.cwd.trim() == prevCwd
            }
            if (byTitleAndCwd.size == 1) return byTitleAndCwd.first()
        }
        val byTitle = hostCandidates.filter { it.title.trim() == prevTitle }
        if (byTitle.size == 1) return byTitle.first()
    }

    if (!hasSpecificTitle && prevCwd.isNotEmpty() && prevMeta != null) {
        val byCwd = hostCandidates.filter { it.cwd.trim() == prevCwd }
        if (byCwd.size == 1) {
            val sole = byCwd.first()
            if (prevMeta.createdAt > 0L && sole.createdAt >= prevMeta.createdAt - 10_000L) {
                return sole
            }
        }
    }

    return null
}

/** 排队消息操作失败文案；Hub 版本过旧（不认识该方法）时给出可执行的指引。 */
private fun queuedActionErrorText(t: Throwable): String {
    if (t is RpcCallException && t.code == ErrorCode.METHOD_NOT_FOUND) {
        return "当前 Lework Hub 主机版本过旧，暂不支持该操作，请升级并重启 Hub 后重试"
    }
    return t.message?.takeIf { it.isNotBlank() } ?: "请检查连接后重试"
}

/** 在线浏览/添加/移除项目目录失败文案；兼容旧版 Hub 主机并给出明确指引。 */
private fun workspaceManageErrorText(t: Throwable): String {
    if (t is RpcCallException && t.code == ErrorCode.METHOD_NOT_FOUND) {
        return "当前 Lework Hub 主机版本过旧，暂不支持在线添加或浏览目录，请升级并重启 Hub（或暂在主机运行 lework config add-workspace <目录>）"
    }
    return t.message?.takeIf { it.isNotBlank() } ?: "操作失败，请检查与主机的连接后重试"
}

/** 更改会话项目目录失败文案；兼容旧版 Hub 主机并给出明确指引。 */
private fun sessionMoveWorkspaceErrorText(t: Throwable): String {
    if (t is RpcCallException && t.code == ErrorCode.METHOD_NOT_FOUND) {
        return "当前 Lework Hub 主机版本过旧，暂不支持更改会话目录，请升级并重启 Hub 后重试"
    }
    return t.message?.takeIf { it.isNotBlank() } ?: "更改会话目录失败，请检查与主机的连接后重试"
}
