package dev.lework.store

import dev.lework.platform.LocalNotificationPermission
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PairedHost
import dev.lework.platform.SavedModelChoice
import dev.lework.platform.PinnedPortal
import dev.lework.platform.canDeliverLocalNotifications
import dev.lework.platform.isMobileTsnetAvailable
import dev.lework.platform.isRemoteTunnelEndpoint
import dev.lework.platform.listSshConfigHosts
import dev.lework.platform.loadActiveHostId
import dev.lework.platform.loadPairedHosts
import dev.lework.platform.loadSavedAuthUserName
import dev.lework.platform.localNotificationChannelLabel
import dev.lework.protocol.*
import dev.lework.ui.ConsoleThemeMode

internal fun isExternalProviderId(providerId: String?): Boolean {
    val clean = providerId?.trim()
    return !clean.isNullOrEmpty() && !clean.startsWith("sub_")
}

internal fun EngineModelSpec.isExternalProvider(): Boolean = isExternalProviderId(providerId)

internal fun normalizeModelKey(modelId: String): String =
    modelId.trim().lowercase().replace('.', '-')

internal fun favoriteModelKey(engineId: String, providerId: String?, modelId: String): String =
    "${engineId.trim()}:${providerId?.trim().orEmpty()}:${modelId.trim()}"

internal fun isFavoriteModel(
    favSet: Set<String>,
    engineId: String,
    providerId: String?,
    modelId: String,
): Boolean {
    val exact = favoriteModelKey(engineId, providerId, modelId)
    if (exact in favSet) return true
    val legacy = "${engineId.trim()}:${modelId.trim()}"
    // Legacy 2-part favorite keys only match native entries so native & external same-name models don't collide.
    return !isExternalProviderId(providerId) && legacy in favSet
}

internal fun EngineModelSpec.externalProviderLabel(providers: List<ProviderInfo> = emptyList()): String? {
    if (!isExternalProvider()) return null
    val explicit = providerName?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) return explicit
    val fromList = providers.firstOrNull { it.id == providerId }?.name?.trim()?.takeIf { it.isNotEmpty() }
    if (fromList != null) return fromList
    return if (providerId == "cpa_local") "CPA" else "代理"
}

/**
 * Source badge policy:
 * - External providers ALWAYS display their service short label (e.g. `CPA`, `OpenRouter`).
 * - Native subscription models display `官方` ONLY when another provider in the same engine exposes a same-name model.
 */
internal fun EngineModelSpec.sourceBadgeLabel(
    allEngineModels: List<EngineModelSpec>,
    providers: List<ProviderInfo> = emptyList(),
): String? {
    if (isExternalProvider()) {
        return externalProviderLabel(providers)
    }
    val myNorm = normalizeModelKey(id)
    val hasSameNameCollision = allEngineModels.any { other ->
        other.providerId != providerId && normalizeModelKey(other.id) == myNorm
    }
    return if (hasSameNameCollision) "官方" else null
}

internal val EngineInfo.canStartTask: Boolean
    get() = id != "mock" && status.installed && (status.ready || status.authStatus == "unknown")

internal val EngineInfo?.effectiveFamily: String
    get() = this?.engineFamily?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        ?: this?.id?.trim()?.lowercase().orEmpty()

internal val EngineInfo?.canReviewWithCodex: Boolean
    get() = effectiveFamily == "codex" && this != null && SessionMode.AUTO_REVIEW in supportedModes

internal val SessionMode.codexOnly: Boolean
    get() = this == SessionMode.AUTO_REVIEW || this == SessionMode.FULL_ACCESS

internal val AGY_PRESET_MODES: List<SessionMode> = listOf(
    SessionMode.AUTO,
    SessionMode.DEFAULT,
    SessionMode.BYPASS_PERMISSIONS,
)

internal val CLAUDE_PRESET_MODES: List<SessionMode> = listOf(
    SessionMode.AUTO,
    SessionMode.DEFAULT,
    SessionMode.PLAN,
    SessionMode.BYPASS_PERMISSIONS,
)

// A full-access choice belongs to one session and must never seed another.
internal val SessionMode.asDefaultMode: SessionMode
    get() = if (this == SessionMode.FULL_ACCESS) SessionMode.AUTO else this

// A draft or restored session can outlive a host upgrade or switch engines.
internal fun SessionMode.forEngine(engine: EngineInfo?): SessionMode {
    val family = engine.effectiveFamily
    if (codexOnly && (family != "codex" || engine == null || this !in engine.supportedModes)) {
        return engine?.defaultMode?.takeUnless { it.codexOnly } ?: SessionMode.DEFAULT
    }
    if (family == "agy" && this == SessionMode.ACCEPT_EDITS) {
        return engine?.defaultMode?.takeIf { it in AGY_PRESET_MODES } ?: SessionMode.AUTO
    }
    return this
}

internal val EngineInfo.readinessLabel: String
    get() = when {
        status.authStatus == "required" && status.ready -> "可用（外部模型服务）"
        status.authStatus == "unknown" && status.ready -> "可用（外部模型服务）"
        status.ready -> "可用"
        status.authStatus == "unknown" -> "未确认登录"
        status.authStatus == "required" -> "需在主机登录"
        else -> "当前不可用"
    }

/** Do not silently replace native CLI config with an external proxy model just because a proxy is online. */
internal fun EngineInfo.draftDefaultModel(): EngineModelSpec? =
    models.firstOrNull { it.id == defaultModel && !isExternalProviderId(it.providerId) }
        ?: models.firstOrNull { !isExternalProviderId(it.providerId) }
        ?: models.firstOrNull()?.takeIf { id == "pi" || status.authStatus == "required" }

private fun ConsoleUiState.rememberedModel(engine: EngineInfo?): EngineModelSpec? {
    val choice = lastModelByEngine[engine?.id ?: return null] ?: return null
    return engine.models.firstOrNull { it.id == choice.modelId && it.providerId == choice.providerId }
}

internal fun ConsoleUiState.modelForNewTask(engine: EngineInfo?): EngineModelSpec? =
    rememberedModel(engine) ?: engine?.run {
        models.firstOrNull { it.id == defaultModel && !it.isExternalProvider() }
            ?: models.firstOrNull { it.id == defaultModel }
            ?: draftDefaultModel()
    }

internal fun EngineModelSpec?.compatibleEffort(preferred: ReasoningEffort): ReasoningEffort =
    if (this == null || efforts.isEmpty() || preferred in efforts) preferred
    else defaultEffort?.takeIf { it in efforts } ?: efforts.first()

internal fun List<EngineInfo>.draftEngine(preferred: String): EngineInfo? =
    firstOrNull { it.id == preferred && it.canStartTask } ?: firstOrNull { it.canStartTask && it.status.ready }
        ?: firstOrNull { it.canStartTask }

enum class ConnectionStatus {
    DISCOVERING,
    NEEDS_AUTH,
    CONNECTING,
    RECONNECTING,
    CONNECTED,
    ERROR,
}

data class PendingDeepLinkPairing(
    val rawUri: String,
    val hostName: String,
    val primaryUrl: String,
    val shortFingerprint: String?,
)

data class NotificationCenterUiState(
    val localSupported: Boolean = canDeliverLocalNotifications(),
    val localChannelLabel: String = localNotificationChannelLabel(),
    val needsIosPushSetup: Boolean = false,
    val localPermission: LocalNotificationPermission = LocalNotificationPermission.NOT_DETERMINED,
    val localEnabled: Boolean = true,
    val notifyWhenFocusedOtherSession: Boolean = true,
    val hubSupported: Boolean = true,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val testingTargetId: String? = null,
    val snapshot: NotificationConfigSnapshot? = null,
    val noticeText: String? = null,
    val errorText: String? = null,
    internal val pendingOperation: Any? = null,
)

data class OAuthLoginHost(
    val hub: HubInfo,
    val baseUrl: String,
    val provider: String?,
    val displayName: String,
    val requiresPairing: Boolean,
)

data class DiscoveredTsnetHub(
    val hub: HubInfo,
    val baseUrl: String,
    val wsUrl: String,
    val hostName: String,
    val tailscaleIp: String,
    val os: String? = null,
    val tailscaleSameUser: Boolean,
    val tailscaleAccess: String? = null,
    val tailscaleRole: ViewerRole? = null,
    val tailscaleUser: String? = null,
    val ownerLoginName: String? = null,
    val ownerDisplayName: String? = null,
    val sameUserPeer: Boolean = true,
    val oauthEnabled: Boolean = false,
    val oauthProvider: String? = null,
    val oauthDisplayName: String? = null,
    val alreadyPaired: Boolean = false,
    val isCurrentActive: Boolean = false,
) {
    val selectionKey: String
        get() = hub.id.ifBlank { baseUrl }

    val isAllowlistedSharedHost: Boolean
        get() = !tailscaleSameUser && tailscaleAccess == "allowlisted"

    val supportsTailscaleHandshake: Boolean
        get() = tailscaleSameUser || isAllowlistedSharedHost

    val sharedByDisplay: String?
        get() = ownerDisplayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: ownerLoginName?.trim()?.takeIf { it.isNotEmpty() }
}

enum class TimelineNoticeKind {
    INFO,
    ERROR,
    CANCELLED,
}

internal const val TURN_CANCELLED_NOTICE_TEXT = "已手动取消本次任务"

sealed interface ChatTimelineItem {
    val id: String
    val ts: Long
    val seq: Int

    data class User(
        override val id: String,
        val text: String,
        val imageCount: Int = 0,
        val imagePreviews: List<String> = emptyList(),
        val files: List<MessageFileSummary> = emptyList(),
        override val ts: Long = 0L,
        override val seq: Int = -1,
    ) : ChatTimelineItem

    data class Reasoning(
        override val id: String,
        val text: String,
        override val ts: Long = 0L,
        override val seq: Int = -1,
    ) : ChatTimelineItem

    data class Assistant(
        override val id: String,
        val text: String,
        override val ts: Long = 0L,
        override val seq: Int = -1,
        val phase: AssistantMessagePhase? = null,
        val questions: List<AsyncUserInputQuestion> = emptyList(),
    ) : ChatTimelineItem {
        val isProgress: Boolean get() = phase == AssistantMessagePhase.COMMENTARY
    }

    data class Tool(
        override val id: String,
        val title: String,
        val kind: ToolKind,
        val status: ToolStatus,
        val input: String? = null,
        val output: String? = null,
        override val ts: Long = 0L,
        override val seq: Int = -1,
    ) : ChatTimelineItem

    data class Notice(
        override val id: String,
        val text: String,
        val isError: Boolean = false,
        val kind: TimelineNoticeKind = if (isError) TimelineNoticeKind.ERROR else TimelineNoticeKind.INFO,
        val repeatCount: Int = 1,
        override val ts: Long = 0L,
        override val seq: Int = -1,
    ) : ChatTimelineItem
}

data class TurnRecoveryBannerState(
    val sessionId: String?,
    val isNetworkError: Boolean,
    val errorCount: Int = 1,
    val headline: String,
    val detail: String,
    val failedPromptText: String? = null,
    val failedImages: List<PromptImageAttachment> = emptyList(),
    val failedFiles: List<PromptFileAttachment> = emptyList(),
    val canResumePreviousTurn: Boolean = true,
    val lastErrorAtMs: Long = 0L,
)

private val NETWORK_ERROR_PATTERNS = listOf(
    Regex("\\bECONNRESET\\b", RegexOption.IGNORE_CASE),
    Regex("\\bECONNREFUSED\\b", RegexOption.IGNORE_CASE),
    Regex("\\bECONNABORTED\\b", RegexOption.IGNORE_CASE),
    Regex("\\bENOTFOUND\\b", RegexOption.IGNORE_CASE),
    Regex("\\bETIMEDOUT\\b", RegexOption.IGNORE_CASE),
    Regex("\\bEAI_AGAIN\\b", RegexOption.IGNORE_CASE),
    Regex("\\bEHOSTUNREACH\\b", RegexOption.IGNORE_CASE),
    Regex("\\bENETUNREACH\\b", RegexOption.IGNORE_CASE),
    Regex("\\bENETDOWN\\b", RegexOption.IGNORE_CASE),
    Regex("\\bENOTCONN\\b", RegexOption.IGNORE_CASE),
    Regex("\\bEPIPE\\b", RegexOption.IGNORE_CASE),
    Regex("\\bUND_ERR_[A-Z0-9_]+\\b", RegexOption.IGNORE_CASE),
    Regex("\\bERR_SOCKET_[A-Z0-9_]+\\b", RegexOption.IGNORE_CASE),
    Regex("\\bERR_NETWORK\\b", RegexOption.IGNORE_CASE),
    Regex("\\bERR_TLS_[A-Z0-9_]+\\b", RegexOption.IGNORE_CASE),
    Regex("fetch failed", RegexOption.IGNORE_CASE),
    Regex("socket hang up", RegexOption.IGNORE_CASE),
    Regex("connection\\s*(refused|reset|closed|aborted|lost|dropped|timed out|failed|error)", RegexOption.IGNORE_CASE),
    Regex("network\\s*(error|is unreachable|unreachable|changed|offline|down|timeout|failed)", RegexOption.IGNORE_CASE),
    Regex("api\\s*connection\\s*error|apiconnectionerror", RegexOption.IGNORE_CASE),
    Regex("tls\\s*handshake", RegexOption.IGNORE_CASE),
    Regex("timed\\s*out|\\btimeout\\b", RegexOption.IGNORE_CASE),
    Regex("\\boffline\\b", RegexOption.IGNORE_CASE),
    Regex("\\bdns\\b", RegexOption.IGNORE_CASE),
    Regex("\\b(502|503|504)\\b"),
    Regex("bad gateway|service unavailable|gateway timeout", RegexOption.IGNORE_CASE),
    Regex("unable to resolve host|getaddrinfo", RegexOption.IGNORE_CASE),
    Regex("no route to host", RegexOption.IGNORE_CASE),
    Regex("\\beof\\b", RegexOption.IGNORE_CASE),
    Regex("broken pipe", RegexOption.IGNORE_CASE),
    Regex("premature close", RegexOption.IGNORE_CASE),
    Regex("unresolvedaddress|connecttimeout|sockettimeout|closedchannel|websocket.*(closed|disconnected|not connected|failed)|connection abort|nsurlerrordomain", RegexOption.IGNORE_CASE),
    Regex("断网|网络|连接断开|连接超时|连接中断|超时|不可达|无法连接"),
)

internal fun isLikelyNetworkError(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    return NETWORK_ERROR_PATTERNS.any { it.containsMatchIn(text) }
}

data class SessionTranscript(
    val earliestSeq: Int? = null,
    val lastSeq: Int = -1,
    val hasMoreBefore: Boolean = false,
    val hasMoreAfter: Boolean = false,
    val loadingOlder: Boolean = false,
    val items: List<ChatTimelineItem> = emptyList(),
    val pendingPermissions: List<AgentEvent.PermissionRequested> = emptyList(),
    val planEntries: List<PlanEntry> = emptyList(),
    val planUpdatedAt: Long = 0L,
    val planTurnEnded: Boolean = false,
    val planSeenPostUpdateUserTurn: Boolean = false,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
) {
    // A progress update does not retire a prompt. A reply, cancellation or newer
    // question does. Search windows with a missing tail are always read-only.
    val pendingQuestion: ChatTimelineItem.Assistant?
        get() = if (hasMoreAfter) null else items.lastOrNull {
            it is ChatTimelineItem.User ||
                (it is ChatTimelineItem.Notice && it.kind == TimelineNoticeKind.CANCELLED) ||
                (it is ChatTimelineItem.Assistant && it.questions.isNotEmpty())
        } as? ChatTimelineItem.Assistant

    val endsWithCancelledTurn: Boolean
        get() = items.lastOrNull()?.let {
            it is ChatTimelineItem.Notice && it.kind == TimelineNoticeKind.CANCELLED
        } == true
}

internal fun SessionTranscript.withOptimisticTurnCancelledNotice(nowMs: Long): SessionTranscript {
    if (items.isEmpty() || endsWithCancelledTurn) return this
    return copy(
        items = items + ChatTimelineItem.Notice(
            id = "cancel_local_${lastSeq}_$nowMs",
            text = TURN_CANCELLED_NOTICE_TEXT,
            isError = false,
            kind = TimelineNoticeKind.CANCELLED,
            repeatCount = 1,
            ts = nowMs,
            seq = lastSeq,
        ),
    )
}

internal fun PlanEntry.isTerminalStatus(): Boolean =
    status == "completed" || status == "skipped" || status == "failed"

internal fun SessionState.isInactiveTurnState(): Boolean =
    this == SessionState.IDLE || this == SessionState.ERROR || this == SessionState.CLOSED

internal fun SessionTranscript.syncPlanLifecycleWithSessionState(
    sessionState: SessionState,
): SessionTranscript {
    if (!sessionState.isInactiveTurnState() || planEntries.isEmpty()) return this
    if (planSeenPostUpdateUserTurn) {
        return copy(
            planEntries = emptyList(),
            planUpdatedAt = 0L,
            planTurnEnded = false,
            planSeenPostUpdateUserTurn = false,
        )
    }
    return if (planTurnEnded) this else copy(planTurnEnded = true)
}

internal fun SessionTranscript.clearStalePlanBeforeNewPrompt(): SessionTranscript {
    if (planEntries.isEmpty()) return this
    val shouldClear = planEntries.all { it.isTerminalStatus() } || planTurnEnded || planSeenPostUpdateUserTurn
    if (!shouldClear) return this
    return copy(
        planEntries = emptyList(),
        planUpdatedAt = 0L,
        planTurnEnded = false,
        planSeenPostUpdateUserTurn = false,
    )
}

internal fun SessionTranscript.withFallbackLatestPlan(
    latestPlan: List<PlanEntry>?,
    fallbackTs: Long = 0L,
    sessionState: SessionState? = null,
): SessionTranscript {
    val base = if (planEntries.isEmpty() && !latestPlan.isNullOrEmpty()) {
        copy(
            planEntries = latestPlan,
            planUpdatedAt = fallbackTs,
            planTurnEnded = sessionState?.isInactiveTurnState() == true,
            planSeenPostUpdateUserTurn = false,
        )
    } else {
        this
    }
    return if (sessionState != null) base.syncPlanLifecycleWithSessionState(sessionState) else base
}

internal fun parseEffort(raw: String): ReasoningEffort =
    ReasoningEffort.entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) }
        ?: ReasoningEffort.MEDIUM

internal fun effortToWire(e: ReasoningEffort): String = e.name.lowercase()

internal fun sortedReasoningEfforts(efforts: List<ReasoningEffort>): List<ReasoningEffort> =
    efforts.distinct().sorted()

internal fun parseMode(raw: String): SessionMode = when (raw.lowercase()) {
    "auto" -> SessionMode.AUTO
    "autoreview" -> SessionMode.AUTO_REVIEW
    "fullaccess" -> SessionMode.FULL_ACCESS
    "acceptedits", "auto-edit", "auto_edit" -> SessionMode.ACCEPT_EDITS
    "plan" -> SessionMode.PLAN
    "bypasspermissions", "yolo" -> SessionMode.BYPASS_PERMISSIONS
    "default", "manual" -> SessionMode.DEFAULT
    // Legacy `"ask"` was written by older builds as hardcoded default; upgrade to computer default (`AUTO`)
    else -> SessionMode.AUTO
}

internal fun modeToWire(m: SessionMode): String = when (m) {
    SessionMode.DEFAULT -> "default"
    SessionMode.ACCEPT_EDITS -> "acceptEdits"
    SessionMode.PLAN -> "plan"
    SessionMode.AUTO -> "auto"
    SessionMode.AUTO_REVIEW -> "autoReview"
    SessionMode.FULL_ACCESS -> "fullAccess"
    SessionMode.BYPASS_PERMISSIONS -> "bypassPermissions"
}

internal const val NEW_SESSION_DRAFT_KEY = "__new_session__"

internal fun sessionDraftKey(sessionId: String?): String = sessionId ?: NEW_SESSION_DRAFT_KEY

data class LinkedFilePreviewEntry(
    val rawTarget: String,
    val resolvedPath: String,
    val displayName: String,
    val startLine: Int? = null,
    val endLine: Int? = null,
    val content: String? = null,
    val truncated: Boolean = false,
    val isBinary: Boolean = false,
    val imageBase64: String? = null,
    val companionMarkdownPath: String? = null,
    val companionMarkdownContent: String? = null,
    val companionMarkdownTruncated: Boolean = false,
    val loading: Boolean = false,
    val error: String? = null,
    val hostId: String? = null,
)

enum class DiffReviewSide {
    NEW,
    OLD,
}

data class DiffReviewComment(
    val id: String,
    val filePath: String,
    val lineNumber: Int,
    val side: DiffReviewSide,
    val codeSnippet: String,
    val comment: String,
)

fun formatDiffReviewCommentsPrompt(comments: List<DiffReviewComment>): String {
    if (comments.isEmpty()) return ""
    return buildString {
        appendLine("请根据以下代码评审意见修改对应代码：")
        appendLine()
        comments.forEachIndexed { index, item ->
            val sideLabel = if (item.side == DiffReviewSide.OLD) "原代码行" else "变更后行"
            appendLine("${index + 1}. `${item.filePath}:${item.lineNumber}`（$sideLabel）")
            val trimmedSnippet = item.codeSnippet.trim()
            if (trimmedSnippet.isNotEmpty()) {
                val safeSnippet = trimmedSnippet.replace("`", "'").take(180)
                appendLine("   > `$safeSnippet`")
            }
            appendLine("   意见：${item.comment.trim()}")
            if (index != comments.lastIndex) {
                appendLine()
            }
        }
    }.trimEnd()
}

data class HostHubUpdateUiState(
    val status: HubUpdateStatus? = null,
    val busy: Boolean = false,
    val actionError: String? = null,
    val actionNotice: String? = null,
    val restartingFromVersion: String? = null,
    val restartingToVersion: String? = null,
) {
    val isRestartingForUpgrade: Boolean
        get() = status?.phase == HubUpdatePhase.RESTARTING || !restartingToVersion.isNullOrBlank()
}

data class DraftForkOrigin(
    val parentSessionId: String,
    val parentTitle: String,
    val parentEngineId: String,
    val parentHostId: String?,
    val parentCwd: String,
    val parentWorkspaces: List<String> = emptyList(),
    val strategy: SessionForkStrategy = SessionForkStrategy.MEMORY,
    val nativeForkSupported: Boolean = false,
    val customMemory: String? = null,
    val beforeMessageId: String? = null,
) {
    // Separate from the normal new-session composer and from every other host/parent/message draft.
    internal val cursorDraftKey: String? get() = beforeMessageId?.let { "fork:${parentSessionId.length}:$parentSessionId:$it" }
}

data class ConsoleUiState(
    val hasEnteredWorkspace: Boolean = false,
    val canReturnToWorkspace: Boolean = false,
    val returnWorkspaceHostName: String? = null,
    val clipboardPairingPreview: PendingDeepLinkPairing? = null,
    val autoDetectClipboardShare: Boolean = true,
    val discoveredBaseUrl: String = "",
    val discoveredWsUrl: String = "",
    val oauthEnabled: Boolean = false,
    val oauthProvider: String? = null,
    val oauthDisplayName: String? = null,
    val authUserName: String? = loadSavedAuthUserName(),
    val oauthChallenge: OAuthStartResult? = null,
    val oauthStarting: Boolean = false,
    val oauthLoginHosts: List<OAuthLoginHost> = emptyList(),
    val authStatusText: String = "正在自动发现可用主机…",
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCOVERING,
    /** Short SHA-256 of the pinned Hub certificate, for out-of-band comparison with `lework pair`. */
    val hubFingerprint: String? = null,
    val connectionError: String? = null,
    val hub: HubInfo? = null,
    val hubProtocolVersion: Int = PROTOCOL_VERSION,
    val hubCapabilities: Set<String> = emptySet(),
    val connectedClients: List<ConnectedClientInfo> = emptyList(),
    val hubUpdateStates: Map<String, HostHubUpdateUiState> = emptyMap(),
    val slaves: List<SlaveInfo> = emptyList(),
    val engines: List<EngineInfo> = emptyList(),
    val providers: List<ProviderInfo> = emptyList(),
    val serviceFeedback: Map<String, HostServiceFeedback> = emptyMap(),
    val browserState: BrowserStateResult? = null,
    val workspaces: List<Workspace> = emptyList(),
    val hostDirBrowserOpen: Boolean = false,
    val hostDirBrowserSelectAfterAdd: Boolean = false,
    val hostDirBrowserLoading: Boolean = false,
    val hostDirBrowserPath: String = "",
    /** Only the Hub that advertised creation for this particular listing may receive the write. */
    val hostDirBrowserWritableHostId: String? = null,
    val hostDirBrowserParentPath: String? = null,
    val hostDirBrowserHomePath: String = "",
    val hostDirBrowserIsGitRepo: Boolean = false,
    val hostDirBrowserQuickPaths: List<HostDirEntry> = emptyList(),
    val hostDirBrowserEntries: List<HostDirEntry> = emptyList(),
    val hostDirBrowserError: String? = null,
    val workspaceActionBusy: Boolean = false,
    val workspaceActionError: String? = null,
    val workspaceActionNotice: String? = null,
    val selectedEngineId: String = "claude",
    val selectedProviderId: String? = null,
    val selectedModelId: String? = null,
    val selectedEffort: ReasoningEffort = ReasoningEffort.MEDIUM,
    val selectedMode: SessionMode = SessionMode.AUTO,
    val lastModelByEngine: Map<String, SavedModelChoice> = emptyMap(),
    val favoriteModelKeys: List<String> = emptyList(),
    val pinnedSessionIds: List<String> = emptyList(),
    val pinnedPortals: List<PinnedPortal> = emptyList(),
    val unreadSessionKeys: Set<String> = emptySet(),
    val sidebarGroupingMode: SidebarGroupingMode = SidebarGroupingMode.PROJECT,
    val themeMode: ConsoleThemeMode = ConsoleThemeMode.EVERFOREST,
    val collapsedProjectGroupKeys: Set<String> = emptySet(),
    val pinnedSectionCollapsed: Boolean = false,
    val drawerOnlyRunning: Boolean = false,
    val drawerOnlyUnread: Boolean = false,
    val regeneratingTitleSessionId: String? = null,
    val selectedWorkspacePath: String = "",
    val selectedExtraWorkspaces: List<String> = emptyList(),
    val draftUseWorktree: Boolean = false,
    val draftWorktreeBranch: String = "",
    val draftForkOrigin: DraftForkOrigin? = null,
    val draftForkingInProgress: Boolean = false,
    val drawerEngineFilter: String? = null,
    val drawerShowArchived: Boolean = false,
    val drawerSearchQuery: String = "",
    val drawerContentSearchQuery: String = "",
    val drawerContentSearchLoading: Boolean = false,
    val drawerContentSearchIndexing: Boolean = false,
    val drawerContentSearchError: String? = null,
    val drawerContentSearchHits: List<SessionSearchHit> = emptyList(),
    val drawerContentSearchHitHostIds: Map<String, String> = emptyMap(),
    val sessions: List<SessionMeta> = emptyList(),
    val sessionsRefreshing: Boolean = false,
    val activeSessionId: String? = null,
    val canNavigateSessionHistoryBack: Boolean = false,
    val canNavigateSessionHistoryForward: Boolean = false,
    val loadingSessionId: String? = null,
    val cancellingSessionId: String? = null,
    val sendingQueuedPromptSessionId: String? = null,
    val sendingQueuedPromptIndex: Int? = null,
    val transcripts: Map<String, SessionTranscript> = emptyMap(),
    val checkpoints: List<CheckpointInfo> = emptyList(),
    val currentBrowsePath: String = "",
    val dirEntries: List<FsEntry> = emptyList(),
    val fsLoading: Boolean = false,
    val fsError: String? = null,
    val openedFilePath: String? = null,
    val openedFileContent: String? = null,
    // Usage & Subscription Quota Telemetry
    val usageSelectedDays: Int = 14,
    val usageLoading: Boolean = false,
    val usageHostScopeId: String? = null,
    val usageByHost: Map<String, HostUsageSnapshot> = emptyMap(),
    val usageSummary: UsageSummaryResult? = null,
    val usageQuota: UsageQuotaResult? = null,
    val activeSessionUsage: SessionUsageResult? = null,
    val proxyUsage: ProxyUsageResult? = null,
    // Git Diff & Snapshot Checkpoints
    val currentDiffWorkspacePath: String = "",
    val gitLoading: Boolean = false,
    val gitActionBusy: Boolean = false,
    val gitStatus: GitStatusResult? = null,
    val openedDiffFilePath: String? = null,
    val openedDiffTitle: String? = null,
    val openedDiffContent: String? = null,
    val openedDiffTruncated: Boolean = false,
    val checkpointNotice: String? = null,
    val gitActionError: String? = null,
    val lastCreatedPrUrl: String? = null,
    val diffReviewComments: List<DiffReviewComment> = emptyList(),
    val submittingApprovalRequestId: String? = null,
    val approvalErrorText: String? = null,
    val promptErrorText: String? = null,
    val promptNoticeText: String? = null,
    val promptNoticeActionLabel: String? = null,
    val promptNoticeUndoArchiveSessionId: String? = null,
    val promptNoticeRestoreDraftText: String? = null,
    val promptNoticeRestoreDraftSessionId: String? = null,
    val turnRecoveryBanner: TurnRecoveryBannerState? = null,
    val retryingTurn: Boolean = false,
    val unsentDraftToRestore: String? = null,
    // Embedded Tailscale `tsnet` mesh & multi-host asset book
    val tsnetStatus: MobileTsnetStatus = MobileTsnetStatus(available = isMobileTsnetAvailable()),
    val tsnetLoggingIn: Boolean = false,
    val discoveredTsnetHubs: List<DiscoveredTsnetHub> = emptyList(),
    val connectingTsnetHubId: String? = null,
    val pairedHosts: List<PairedHost> = loadPairedHosts(),
    val activeHostId: String? = loadActiveHostId(),
    /** Concurrent multi-host connection states keyed by Hub ID (Unified Multi-Host Workspace). */
    val connectedHosts: Map<String, HostConnectionState> = emptyMap(),
    /** Optional sidebar host filter (`null` = unified view aggregating all connected hosts). */
    val sidebarHostFilterId: String? = null,
    /** Owning Hub ID of the currently active session or draft composer context. */
    val activeSessionHostId: String? = null,
    /**
     * Exact Hub ID that populated top-level [sessions], [workspaces], [engines], and [providers].
     * Prevents transitional auth/pairing `hub` mutations from attributing Host A's workspaces/sessions to Host B.
     */
    val topLevelWorkspaceHostId: String? = null,
    /** Host ID lookup for cross-host global full-text search hits (`sessionId -> hubId`). */
    val searchHitHostIds: Map<String, String> = emptyMap(),
    // Composer `@file` autocomplete, per-session drafts/attachments & signing expiry reminder
    val sessionDrafts: Map<String, String> = emptyMap(),
    val sessionAttachedImages: Map<String, List<PromptImageAttachment>> = emptyMap(),
    val sessionAttachedFiles: Map<String, List<PromptFileAttachment>> = emptyMap(),
    val mentionQuery: String? = null,
    val workspaceFileSuggestions: List<String> = emptyList(),
    val signingExpiryDismissed: Boolean = false,
    val pendingDeepLinkPairing: PendingDeepLinkPairing? = null,
    val sshPairingInProgress: Boolean = false,
    val sshConfigHosts: List<String> = listSshConfigHosts(),
    // Live SubAgents Drill-Down Inspector
    val inspectedSubagent: SubagentSummary? = null,
    val inspectedSubagentTranscript: SessionTranscript = SessionTranscript(),
    val inspectedSubagentLoading: Boolean = false,
    val inspectedSubagentError: String? = null,
    // Unified Per-Engine Artifacts & Proposed Plan Closure
    val activeSessionArtifacts: List<ArtifactInfo> = emptyList(),
    val artifactsLoading: Boolean = false,
    val openedArtifact: ArtifactContentResult? = null,
    val artifactError: String? = null,
    // Desktop Global Full-Text Search (⇧⌘F) & In-Session Find (⌘F)
    val searchQuery: String = "",
    val searchEngineFilter: String? = null,
    val searchRoleFilter: SearchRoleFilter = SearchRoleFilter.ALL,
    val searchScopeCurrentWorkspace: Boolean = false,
    val searchIncludeArchived: Boolean = false,
    val searchLoading: Boolean = false,
    val searchError: String? = null,
    val searchHits: List<SessionSearchHit> = emptyList(),
    val searchIndexedSessions: Int = 0,
    val searchTotalSessions: Int = 0,
    val searchIndexing: Boolean = false,
    val pendingJumpSeq: Int? = null,
    val pendingJumpNonce: Long = 0L,
    val highlightedSeq: Int? = null,
    val highlightedQuery: String? = null,
    val inSessionFindOpen: Boolean = false,
    val inSessionFindQuery: String = "",
    val inSessionFindMatches: List<SessionSearchMatch> = emptyList(),
    val inSessionFindActiveIndex: Int = 0,
    val inSessionFindLoading: Boolean = false,
    // In-app Local File Link Preview Stack (Markdown, Code with line anchors, HTML dashboards)
    val filePreviewStack: List<LinkedFilePreviewEntry> = emptyList(),
    // Scheduled Automations & Smart Triage Inbox
    val automationHostScopeId: String? = null,
    val automations: List<AutomationDefinition> = emptyList(),
    val automationRuns: List<AutomationRun> = emptyList(),
    val automationInboxCount: Int = 0,
    val automationRunningCount: Int = 0,
    val automationHostTimezone: String = "UTC",
    val automationsLoading: Boolean = false,
    val automationActionBusyId: String? = null,
    val automationError: String? = null,
    val automationSupported: Boolean = true,
    // GitHub Release update checker & Desktop one-click DMG installer state
    val appUpdate: AppUpdateState = AppUpdateState(),
    // GitHub Pull Requests, Reviews, Diff & CI Checks state
    val githubPr: GitHubPrUiState = GitHubPrUiState(),
    // Hub Plugin Architecture (`hub.plugins.v1`): Brand, ViewerRole, Portals, QuickActions & TurnGrants
    val hubBrand: HubBrand? = null,
    val viewerRole: ViewerRole = ViewerRole.OWNER,
    val portals: List<PortalItem> = emptyList(),
    val portalsRefreshing: Boolean = false,
    val quickActions: List<QuickActionSpec> = emptyList(),
    val activeQuickAction: QuickActionSpec? = null,
    val quickActionBusy: Boolean = false,
    val quickActionError: String? = null,
    val pluginPanel: PluginPanel = PluginPanel(),
    val enabledTurnGrantsByDraft: Map<String, Set<String>> = emptyMap(),
    val turnGrantSelectionsByDraft: Map<String, Map<String, List<String>>> = emptyMap(),
    // Notification Center v2 (client native OS push + Hub multi-channel push rules)
    val notificationCenter: NotificationCenterUiState = NotificationCenterUiState(),
    // Work Topics (optional cross-session, cross-workspace logical work streams)
    val topics: List<TopicSummary> = emptyList(),
    val topicsUi: TopicsUiState = TopicsUiState(),
) {
    /**
     * Strips high-frequency [transcripts] updates so root UI chrome (`DesktopSidebar`, header,
     * composer) never recomposes on streaming token deltas.
     */
    fun withoutTranscriptsForChrome(): ConsoleUiState =
        if (transcripts.isEmpty()) this else copy(transcripts = emptyMap())

    val canCreateHostDirectory: Boolean
        get() = hostDirBrowserWritableHostId != null && hostDirBrowserWritableHostId == effectiveActiveHostId && !isFamilyMemberRole

    val effectiveActiveHostId: String?
        get() = activeSessionHostId?.takeIf { it.isNotBlank() }
            ?: hub?.id?.takeIf { it.isNotBlank() }
            ?: activeHostId?.takeIf { it.isNotBlank() }

    private fun HostConnectionState.overlayActiveTopLevelIfCurrent(): HostConnectionState {
        if (!this@ConsoleUiState.hasEnteredWorkspace) return this
        val activeId = effectiveActiveHostId ?: return this
        if (hubId != activeId) return this
        val ownerId = this@ConsoleUiState.topLevelWorkspaceHostId
        if (!ownerId.isNullOrBlank() && ownerId != hubId) return this
        val syncedSessions = if (this@ConsoleUiState.sessions.isNotEmpty() || sessions.isEmpty()) {
            this@ConsoleUiState.sessions
        } else {
            sessions
        }
        val syncedWorkspaces = if (this@ConsoleUiState.workspaces.isNotEmpty() || workspaces.isEmpty()) {
            this@ConsoleUiState.workspaces
        } else {
            workspaces
        }
        val syncedTopics = if (this@ConsoleUiState.topics.isNotEmpty() || topics.isEmpty()) {
            this@ConsoleUiState.topics
        } else {
            topics
        }
        val syncedEngines = if (this@ConsoleUiState.engines.isNotEmpty() || engines.isEmpty()) {
            this@ConsoleUiState.engines
        } else {
            engines
        }
        val syncedProviders = if (this@ConsoleUiState.providers.isNotEmpty() || providers.isEmpty()) {
            this@ConsoleUiState.providers
        } else {
            providers
        }
        val syncedAutomations = if (this@ConsoleUiState.automations.isNotEmpty() || automations.isEmpty()) {
            this@ConsoleUiState.automations
        } else {
            automations
        }
        val syncedAutomationRuns = if (this@ConsoleUiState.automationRuns.isNotEmpty() || automationRuns.isEmpty()) {
            this@ConsoleUiState.automationRuns
        } else {
            automationRuns
        }
        val syncedAutomationInboxCount = if (this@ConsoleUiState.automationInboxCount > 0 || automationInboxCount == 0) {
            this@ConsoleUiState.automationInboxCount
        } else {
            automationInboxCount
        }
        val syncedAutomationRunningCount = if (this@ConsoleUiState.automationRunningCount > 0 || automationRunningCount == 0) {
            this@ConsoleUiState.automationRunningCount
        } else {
            automationRunningCount
        }
        val syncedAutomationHostTimezone = if (this@ConsoleUiState.automationHostTimezone != "UTC" || automationHostTimezone == "UTC") {
            this@ConsoleUiState.automationHostTimezone
        } else {
            automationHostTimezone
        }
        val syncedAutomationSupported = automationSupported && this@ConsoleUiState.automationSupported
        return copy(
            displayName = activeHostDisplayName,
            sessions = syncedSessions,
            workspaces = syncedWorkspaces,
            topics = syncedTopics,
            engines = syncedEngines,
            providers = syncedProviders,
            automations = syncedAutomations,
            automationRuns = syncedAutomationRuns,
            automationInboxCount = syncedAutomationInboxCount,
            automationRunningCount = syncedAutomationRunningCount,
            automationHostTimezone = syncedAutomationHostTimezone,
            automationSupported = syncedAutomationSupported,
            protocolVersion = this@ConsoleUiState.hubProtocolVersion,
            capabilities = if (this@ConsoleUiState.hubCapabilities.isNotEmpty()) this@ConsoleUiState.hubCapabilities else capabilities,
            connectedClients = if (this@ConsoleUiState.connectedClients.isNotEmpty() || connectedClients.isEmpty()) {
                this@ConsoleUiState.connectedClients
            } else {
                connectedClients
            },
            hubUpdateStatus = this@ConsoleUiState.hubUpdateStates[hubId]?.status ?: hubUpdateStatus,
            brand = this@ConsoleUiState.hubBrand ?: brand,
            viewerRole = this@ConsoleUiState.viewerRole,
            portals = if (this@ConsoleUiState.portals.isNotEmpty() || portals.isEmpty()) this@ConsoleUiState.portals else portals,
            quickActions = if (this@ConsoleUiState.quickActions.isNotEmpty() || quickActions.isEmpty()) this@ConsoleUiState.quickActions else quickActions,
            baseUrl = this@ConsoleUiState.discoveredBaseUrl.ifBlank { baseUrl },
            wsUrl = this@ConsoleUiState.discoveredWsUrl.ifBlank { wsUrl },
            phase = when (this@ConsoleUiState.connectionStatus) {
                ConnectionStatus.CONNECTED -> HostConnectionPhase.CONNECTED
                ConnectionStatus.RECONNECTING -> HostConnectionPhase.RECONNECTING
                ConnectionStatus.CONNECTING, ConnectionStatus.DISCOVERING -> HostConnectionPhase.CONNECTING
                ConnectionStatus.ERROR, ConnectionStatus.NEEDS_AUTH -> HostConnectionPhase.OFFLINE
            },
        )
    }

    val orderedConnectedHosts: List<HostConnectionState>
        get() {
            if (connectedHosts.isEmpty()) return emptyList()
            val activeId = effectiveActiveHostId
            return connectedHosts.values
                .map { it.overlayActiveTopLevelIfCurrent() }
                .sortedWith(
                    compareBy<HostConnectionState> { if (it.hubId == activeId) 0 else 1 }
                        .thenBy { if (it.isOnline) 0 else 1 }
                        .thenBy { it.displayName.lowercase() },
                )
        }

    val isMultiHostActive: Boolean
        get() = connectedHosts.size > 1

    val onlineHostCount: Int
        get() = if (connectedHosts.isNotEmpty()) {
            orderedConnectedHosts.count { it.isOnline }
        } else if (connectionStatus == ConnectionStatus.CONNECTED && hub != null) {
            1
        } else {
            0
        }

    val isUnifiedAllHostsView: Boolean
        get() = isMultiHostActive && sidebarHostFilterId == null

    val effectiveSidebarHosts: List<HostConnectionState>
        get() {
            if (connectedHosts.isEmpty()) return emptyList()
            val filter = sidebarHostFilterId?.takeIf { it.isNotBlank() }
            return if (filter != null) {
                listOfNotNull(connectedHosts[filter]?.overlayActiveTopLevelIfCurrent())
            } else {
                orderedConnectedHosts
            }
        }

    fun hostStateFor(hostId: String?): HostConnectionState? =
        hostId?.let { connectedHosts[it] }

    fun hostDisplayNameFor(hostId: String?): String? {
        if (hostId.isNullOrBlank()) return null
        val paired = pairedHosts.firstOrNull { it.hubId == hostId }
        val custom = paired?.customName?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) return custom
        val brandTitle = connectedHosts[hostId]?.brand?.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: hubBrand?.title?.trim()?.takeIf { it.isNotEmpty() && hub?.id == hostId }
        if (brandTitle != null) return brandTitle
        return paired?.displayName
            ?: connectedHosts[hostId]?.displayName
            ?: hub?.takeIf { it.id == hostId }?.name
    }

    fun isActiveSession(sessionId: String, hostId: String? = effectiveActiveHostId): Boolean {
        if (activeSessionId != sessionId) return false
        val currentHost = effectiveActiveHostId
        if (currentHost.isNullOrBlank() || hostId.isNullOrBlank()) return true
        return currentHost == hostId
    }

    fun isPinnedSession(sessionId: String, hostId: String? = effectiveActiveHostId): Boolean {
        if (pinnedSessionIds.isEmpty()) return false
        val scoped = hostScopedKey(hostId, sessionId)
        if (scoped in pinnedSessionIds) return true
        return sessionId in pinnedSessionIds && (hostId == null || !isMultiHostActive)
    }

    fun isSessionUnread(sessionId: String, hostId: String? = effectiveActiveHostId): Boolean {
        if (unreadSessionKeys.isEmpty() || sessionId.isBlank()) return false
        val cleanHost = hostId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanHost != null && hostScopedKey(cleanHost, sessionId) in unreadSessionKeys) {
            return true
        }
        return sessionId in unreadSessionKeys && (cleanHost == null || !isMultiHostActive)
    }

    fun unreadCountForHost(hubId: String): Int {
        if (unreadSessionKeys.isEmpty() || hubId.isBlank()) return 0
        val hostSessions = connectedHosts[hubId]?.overlayActiveTopLevelIfCurrent()?.sessions
            ?: if (hubId == effectiveActiveHostId) sessions else emptyList()
        return hostSessions.count { sess ->
            !sess.archived &&
                sess.state != SessionState.RUNNING &&
                sess.state != SessionState.WAITING_PERMISSION &&
                isSessionUnread(sess.id, hubId)
        }
    }

    private fun cursorDraftKeyFor(sessionId: String?, hostId: String?): String? =
        draftForkOrigin?.takeIf { sessionId == null && it.parentHostId == hostId }
            ?.cursorDraftKey?.let { hostScopedKey(hostId, it) }

    private fun resolveDraftLookupKey(sessionId: String?, hostId: String? = effectiveActiveHostId): String {
        cursorDraftKeyFor(sessionId, hostId)?.let { return it }
        val raw = sessionDraftKey(sessionId)
        if (hostId.isNullOrBlank()) return raw
        val scoped = hostScopedKey(hostId, raw)
        if (scoped in sessionDrafts || scoped in sessionAttachedImages || scoped in sessionAttachedFiles) {
            return scoped
        }
        return if (isMultiHostActive) scoped else raw
    }

    internal fun draftKeyFor(sessionId: String?, hostId: String? = effectiveActiveHostId): String =
        resolveDraftLookupKey(sessionId, hostId)

    internal fun draftKeysFor(sessionId: String?, hostId: String? = effectiveActiveHostId): List<String> {
        cursorDraftKeyFor(sessionId, hostId)?.let { return listOf(it) }
        val raw = sessionDraftKey(sessionId)
        val scoped = hostId?.takeIf { it.isNotBlank() }?.let { hostScopedKey(it, raw) }
        return if (scoped != null && scoped != raw) listOf(scoped, raw) else listOf(raw)
    }

    private val feedback get() = serviceFeedback[effectiveActiveHostId]
    val providersBusy get() = feedback?.providersBusy == true
    val providerProbingId get() = feedback?.providerProbingId
    val providerDraftProbeResult get() = feedback?.providerDraftProbeResult
    val providerActionError get() = feedback?.providerActionError
    val providerActionNotice get() = feedback?.providerActionNotice
    val browserBusy get() = feedback?.browserBusy == true
    val browserActionError get() = feedback?.browserActionError
    val browserActionNotice get() = feedback?.browserActionNotice

    val activeHubSupportsSelfUpdate: Boolean
        get() = viewerRole == ViewerRole.OWNER && HUB_SELF_UPDATE_CAPABILITY in hubCapabilities

    val activeHubSupportsBrowser: Boolean
        get() = viewerRole == ViewerRole.OWNER && (BROWSER_CAPABILITY in hubCapabilities || activeBrowserState != null)

    val activeHubSupportsTopics: Boolean
        get() = supportsTopicsForHost(viewerRole, hubCapabilities)

    fun hostSupportsTopics(hostId: String? = null): Boolean {
        val clean = hostId?.takeIf { it.isNotBlank() } ?: effectiveActiveHostId
        val host = clean?.let { connectedHosts[it]?.overlayActiveTopLevelIfCurrent() }
        return if (host != null) {
            supportsTopicsForHost(host.viewerRole, host.capabilities)
        } else {
            activeHubSupportsTopics
        }
    }

    internal fun hostSupportsTopicChanges(hostId: String? = null): Boolean {
        val target = hostId ?: effectiveActiveHostId
        val caps = if (target == effectiveActiveHostId) hubCapabilities else connectedHosts[target]?.capabilities.orEmpty()
        return hostSupportsTopics(target) && TOPIC_CHANGES_CAPABILITY in caps
    }

    val activeSuggestedTopicSync: PendingTopicSyncState?
        get() = topicsUi.suggestedSync?.takeIf {
            it.sessionId == activeSessionId && it.hostId == effectiveActiveHostId &&
                activeSessionTopic?.id == it.topicId && activePendingTopicSync == null
        }

    fun topicsForHost(hostId: String? = null): List<TopicSummary> {
        val clean = hostId?.takeIf { it.isNotBlank() } ?: effectiveActiveHostId
        if (clean != null && clean != effectiveActiveHostId) {
            return connectedHosts[clean]?.topics.orEmpty()
        }
        return topics.ifEmpty { clean?.let { connectedHosts[it]?.topics }.orEmpty() }
    }

    val activeSessionTopic: TopicSummary?
        get() {
            val sess = activeSession ?: return null
            return resolveEffectiveTopicForSession(sess, topicsForHost(effectiveActiveHostId))
        }

    val activeDraftTopicBinding: DraftTopicBinding?
        get() = if (activeSessionId == null) topicsUi.draftBinding else null

    val activePendingTopicSync: PendingTopicSyncState?
        get() {
            val sid = activeSessionId ?: return null
            val scoped = hostScopedKey(effectiveActiveHostId, sid)
            return topicsUi.pendingSyncBySessionKey[scoped] ?: topicsUi.pendingSyncBySessionKey[sid]
        }

    fun isTopicCollapsed(hostId: String?, topicId: String): Boolean =
        topicCollapseKey(hostId ?: effectiveActiveHostId, topicId) in topicsUi.collapsedTopicKeys

    fun isNoiseProjectExpanded(projectKey: String): Boolean =
        projectKey in topicsUi.expandedNoiseProjectKeys

    val activeBrowserState: BrowserStateResult?
        get() {
            val hostId = effectiveActiveHostId
            return hostId?.let { connectedHosts[it]?.browserState } ?: browserState
        }

    val hasReadyBrowserProvider: Boolean
        get() = activeBrowserState?.providers?.any { it.ready } == true

    val activeHubUpdateState: HostHubUpdateUiState
        get() {
            val hostId = effectiveActiveHostId ?: return HostHubUpdateUiState()
            return hubUpdateStates[hostId] ?: HostHubUpdateUiState()
        }

    fun hubUpdateStateFor(hubId: String?): HostHubUpdateUiState {
        val clean = hubId?.trim()?.takeIf { it.isNotEmpty() } ?: return HostHubUpdateUiState()
        return hubUpdateStates[clean] ?: HostHubUpdateUiState()
    }

    val activeDraftKey: String
        get() = resolveDraftLookupKey(activeSessionId, effectiveActiveHostId)

    val activeDraftText: String
        get() = sessionDrafts[activeDraftKey].orEmpty()

    val composerAttachedImages: List<PromptImageAttachment>
        get() = sessionAttachedImages[activeDraftKey].orEmpty()

    val composerAttachedFiles: List<PromptFileAttachment>
        get() = sessionAttachedFiles[activeDraftKey].orEmpty()

    val composerHasAttachments: Boolean
        get() = composerAttachedImages.isNotEmpty() || composerAttachedFiles.isNotEmpty()

    val activeFilePreview: LinkedFilePreviewEntry?
        get() = filePreviewStack.lastOrNull()

    val canNavigateBackFilePreview: Boolean
        get() = filePreviewStack.size > 1

    fun draftTextFor(sessionId: String?, hostId: String? = effectiveActiveHostId): String =
        sessionDrafts[resolveDraftLookupKey(sessionId, hostId)].orEmpty()

    fun attachedImagesFor(sessionId: String?, hostId: String? = effectiveActiveHostId): List<PromptImageAttachment> =
        sessionAttachedImages[resolveDraftLookupKey(sessionId, hostId)].orEmpty()

    fun attachedFilesFor(sessionId: String?, hostId: String? = effectiveActiveHostId): List<PromptFileAttachment> =
        sessionAttachedFiles[resolveDraftLookupKey(sessionId, hostId)].orEmpty()

    fun hasDraft(sessionId: String?, hostId: String? = effectiveActiveHostId): Boolean =
        draftTextFor(sessionId, hostId).isNotBlank() ||
            attachedImagesFor(sessionId, hostId).isNotEmpty() ||
            attachedFilesFor(sessionId, hostId).isNotEmpty()

    fun draftPreviewFor(sessionId: String?, hostId: String? = effectiveActiveHostId): String? {
        val text = draftTextFor(sessionId, hostId).replace(Regex("\\s+"), " ").trim()
        val imgCount = attachedImagesFor(sessionId, hostId).size
        val fileCount = attachedFilesFor(sessionId, hostId).size
        val attachBadge = when {
            imgCount > 0 && fileCount > 0 -> "[图片 ×$imgCount · 文件 ×$fileCount]"
            imgCount > 0 -> "[图片 ×$imgCount]"
            fileCount > 0 -> "[文件 ×$fileCount]"
            else -> null
        }
        return when {
            text.isNotEmpty() && attachBadge != null -> "$attachBadge $text"
            text.isNotEmpty() -> text
            attachBadge != null -> attachBadge
            else -> null
        }
    }
    val activeHostDisplayName: String
        get() {
            val paired = pairedHosts.firstOrNull { it.hubId == effectiveActiveHostId }
            val custom = paired?.customName?.trim()?.takeIf { it.isNotEmpty() }
            if (custom != null) return custom
            val brandTitle = hubBrand?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: connectedHosts[effectiveActiveHostId]?.brand?.title?.trim()?.takeIf { it.isNotEmpty() }
            if (brandTitle != null) return brandTitle
            return paired?.displayName
                ?: connectedHosts[effectiveActiveHostId]?.displayName
                ?: hub?.name
                ?: "本机工作站"
        }

    val isFamilyMemberRole: Boolean
        get() = viewerRole != ViewerRole.OWNER

    val canBrowseActiveWorkspaceFiles: Boolean
        get() = (!isFamilyMemberRole && selectedEngineRequiresWorkspace) ||
            (isFamilyMemberRole && workspaces.isNotEmpty() && "workspace.fs-readonly.v1" in hubCapabilities)

    val canCreateWorkspaceSubdirectory: Boolean
        get() = "workspace.fs-mkdir.v1" in hubCapabilities &&
            (!isFamilyMemberRole || workspaces.isNotEmpty())

    val canInspectScopedGitDiff: Boolean
        get() = (!isFamilyMemberRole && selectedEngineRequiresWorkspace) ||
            (isFamilyMemberRole && selectedEngineRequiresWorkspace && workspaces.isNotEmpty() && "workspace.git-readonly.v1" in hubCapabilities)

    val canNavigateUpInFileBrowser: Boolean
        get() {
            val cur = currentBrowsePath.trimEnd('/')
            if (cur.isEmpty()) return false
            if (!isFamilyMemberRole) {
                return activeWorkspaces.none { it.trimEnd('/') == cur }
            }
            val jailRoots = workspaces.map { it.path.trimEnd('/') }.filter { it.isNotEmpty() }
            if (jailRoots.isEmpty()) return false
            val shallowestContainingRoot = jailRoots
                .filter { root -> cur == root || cur.startsWith("$root/") }
                .minByOrNull { it.length }
                ?: return false
            return cur.length > shallowestContainingRoot.length
        }

    val canMoveActiveSessionWorkspace: Boolean
        get() = !isFamilyMemberRole ||
            (workspaces.size > 1 && "session.moveWorkspace.v1" in hubCapabilities)

    val selectedEngineRequiresWorkspace: Boolean
        get() {
            val targetEngineId = activeSession?.engineId ?: selectedEngineId
            return engines.firstOrNull { it.id == targetEngineId }?.capabilities?.requiresWorkspace != false
        }

    val activeGrantSpecs: List<GrantSpec>
        get() {
            if (!hasEnteredWorkspace || !hasMatchingTopLevelHost()) return emptyList()
            val targetEngineId = activeSession?.engineId ?: selectedEngineId
            val specs = engines.firstOrNull { it.id == targetEngineId }?.grantSpecs.orEmpty()
            return if (isFamilyMemberRole) specs.filterNot { it.ownerOnly } else specs
        }

    val effectiveEnabledTurnGrants: Set<String>
        get() {
            val specs = activeGrantSpecs
            if (specs.isEmpty()) return emptySet()
            val validIds = specs.map { it.id }.toSet()
            val saved = enabledTurnGrantsByDraft[grantKeyFor(activeSessionId)]
            return if (saved != null) {
                saved.intersect(validIds)
            } else {
                specs.filter { it.defaultEnabled }.map { it.id }.toSet()
            }
        }

    val activeTurnGrantSelections: Map<String, List<String>>
        get() = turnGrantSelectionsByDraft[grantKeyFor(activeSessionId)].orEmpty()

    val activeSession: SessionMeta?
        get() = sessions.firstOrNull { it.id == activeSessionId }

    val selectedEngineFamily: String
        get() = selectedEngine?.effectiveFamily?.takeIf { it.isNotEmpty() }
            ?: selectedEngineId.trim().lowercase()

    internal fun engineFamilyFor(engineId: String?): String =
        engineId?.let { id -> engines.firstOrNull { it.id == id } }?.effectiveFamily?.takeIf { it.isNotEmpty() }
            ?: engineId?.trim()?.lowercase().orEmpty()

    // Codex fixes the sandbox and approval policy at turn/start.
    val codexModeForNextMessage: Boolean
        get() = selectedEngineFamily == "codex" && activeSession?.let {
            it.engineId == selectedEngineId && (it.state == SessionState.RUNNING || it.state == SessionState.WAITING_PERMISSION)
        } == true

    val canRestartCodexTurn: Boolean
        get() = codexModeForNextMessage && connectionStatus == ConnectionStatus.CONNECTED &&
            cancellingSessionId == null && activeSession?.let {
                it.queuedPrompts.isNullOrEmpty() && (it.source != SessionSource.HOST ||
                    it.turnStartedAt != null || activeTranscript.pendingPermissions.isNotEmpty())
            } == true

    val activeSubagents: List<SubagentSummary>
        get() = activeSession?.subagents.orEmpty()

    internal fun controllableSubagent(id: String): SubagentSummary? {
        val parent = activeSession ?: return null
        if (viewerRole != ViewerRole.OWNER || connectionStatus != ConnectionStatus.CONNECTED || parent.archived ||
            parent.state == SessionState.CLOSED || inspectedSubagent?.id != id || !id.startsWith("live:claude-subagent:")) return null
        return parent.subagents?.firstOrNull { it.id == id && (it.state == SessionState.RUNNING || it.state == SessionState.WAITING_PERMISSION) }
    }

    val inspectedSubagentEvents: List<ChatTimelineItem>
        get() = inspectedSubagentTranscript.items

    val activeTranscript: SessionTranscript
        get() {
            val sid = activeSessionId ?: return SessionTranscript()
            val scoped = effectiveActiveHostId?.let { transcripts[hostScopedKey(it, sid)] }
            return scoped ?: transcripts[sid] ?: SessionTranscript()
        }

    val taskEngines: List<EngineInfo>
        get() = if (connectionStatus == ConnectionStatus.CONNECTED) engines.filter { it.id != "mock" && it.status.installed } else emptyList()

    val externalProviders: List<ProviderInfo>
        get() = providers.filter { it.type == ProviderType.ENDPOINT }

    val selectedEngine: EngineInfo?
        get() = engines.firstOrNull { it.id == selectedEngineId }

    val availableModelsForEngine: List<EngineModelSpec>
        get() = selectedEngine?.models.orEmpty()

    val selectedModelSpec: EngineModelSpec?
        get() {
            val target = selectedModelId?.trim().orEmpty()
            val targetProvider = selectedProviderId?.trim()?.takeIf { it.isNotEmpty() }
            if (target.isNotEmpty()) {
                val normTarget = normalizeModelKey(target)
                fun matchesId(spec: EngineModelSpec): Boolean =
                    spec.id.equals(target, ignoreCase = true) ||
                        spec.name.removeSuffix(" (Proxy)").equals(target, ignoreCase = true) ||
                        normalizeModelKey(spec.id) == normTarget

                if (targetProvider != null) {
                    availableModelsForEngine.firstOrNull {
                        it.providerId == targetProvider && matchesId(it)
                    }?.let { return it }
                }
                // Prefer native model over external proxy if providerId wasn't specified explicitly
                availableModelsForEngine.firstOrNull {
                    !isExternalProviderId(it.providerId) && matchesId(it)
                }?.let { return it }
                availableModelsForEngine.firstOrNull { matchesId(it) }?.let { return it }
                val fallbackProviderName = targetProvider?.let { pid ->
                    providers.firstOrNull { it.id == pid }?.name
                }
                return EngineModelSpec(
                    id = target,
                    name = target,
                    providerId = targetProvider,
                    providerName = fallbackProviderName,
                )
            }
            return selectedEngine?.draftDefaultModel()
        }

    val availableEfforts: List<ReasoningEffort>
        get() {
            val spec = selectedModelSpec
            val explicit = spec?.efforts?.let(::sortedReasoningEfforts).orEmpty()
            if (explicit.isNotEmpty()) return explicit
            val engine = selectedEngine
            if (engine != null && engine.models.isNotEmpty()) {
                val anyModelHasEfforts = engine.models.any { it.efforts.isNotEmpty() }
                if (!anyModelHasEfforts && engine.defaultEffort == null) {
                    return emptyList()
                }
                if (spec != null && anyModelHasEfforts && engine.models.any { it.id == spec.id }) {
                    return emptyList()
                }
            }
            return listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH)
        }

    val availableModes: List<SessionMode>
        get() {
            val engine = selectedEngine
            if (engine != null && !engine.capabilities.modes) return emptyList()
            val modes = engine?.supportedModes.orEmpty()
            val family = selectedEngineFamily
            if (family == "codex" && SessionMode.FULL_ACCESS in modes) {
                return listOf(SessionMode.AUTO, SessionMode.AUTO_REVIEW, SessionMode.FULL_ACCESS).filter { it in modes }
            }
            if (family == "agy") {
                if (modes.isEmpty()) return AGY_PRESET_MODES
                val narrowed = AGY_PRESET_MODES.filter { it in modes }
                if (narrowed.isNotEmpty()) return narrowed
            }
            if (family == "claude") {
                if (modes.isEmpty()) return CLAUDE_PRESET_MODES
                val narrowed = CLAUDE_PRESET_MODES.filter { it in modes }
                if (narrowed.isNotEmpty()) return narrowed
            }
            val available = if (family == "codex") modes else modes.filterNot { it.codexOnly }
            return available.ifEmpty { listOf(SessionMode.AUTO, SessionMode.ACCEPT_EDITS, SessionMode.PLAN, SessionMode.DEFAULT) }
        }

    val selectedEngineSupportsImages: Boolean
        get() = selectedEngine?.capabilities?.images != false

    val selectedEngineSupportsCompact: Boolean
        get() = selectedEngine?.capabilities?.compact == true

    val selectedEngineSupportsFork: Boolean
        get() = selectedEngine?.capabilities?.fork == true

    val hubSupportsMemoryFork: Boolean
        get() = SESSION_MEMORY_FORK_CAPABILITY in hubCapabilities

    val activeDraftForkOrigin: DraftForkOrigin?
        get() = if (activeSessionId == null) draftForkOrigin else null

    fun hostSupportsMemoryFork(hostId: String? = null): Boolean {
        val key = hostId?.takeIf { it.isNotBlank() } ?: effectiveActiveHostId
        val caps = key?.let { connectedHosts[it]?.capabilities } ?: hubCapabilities
        return SESSION_MEMORY_FORK_CAPABILITY in caps
    }

    internal val canForkActiveMessage: Boolean
        get() {
            val session = activeSession?.takeIf { it.id == activeSessionId } ?: return false
            val engine = enginesForHost(effectiveActiveHostId).firstOrNull { it.id == session.engineId } ?: return false
            return connectionStatus == ConnectionStatus.CONNECTED && viewerRole != ViewerRole.VIEWER && !session.archived &&
                SESSION_CURSOR_FORK_CAPABILITY in hubCapabilities &&
                engine.effectiveFamily == "claude" && engine.canStartTask && engine.capabilities.fork == true &&
                session.state != SessionState.RUNNING && session.state != SessionState.WAITING_PERMISSION
        }

    fun enginesForHost(hostId: String? = null): List<EngineInfo> {
        val key = hostId?.takeIf { it.isNotBlank() } ?: effectiveActiveHostId
        return key?.let { connectedHosts[it]?.engines }?.takeIf { it.isNotEmpty() } ?: engines
    }

    fun canForkSession(session: SessionMeta, hostId: String? = null): Boolean {
        if (hostSupportsMemoryFork(hostId)) return true
        val engine = enginesForHost(hostId).firstOrNull { it.id == session.engineId }
        return engine?.capabilities?.fork == true
    }

    val selectedEngineSupportsModes: Boolean
        get() = selectedEngine?.capabilities?.modes != false && availableModes.isNotEmpty()

    val activeWorkspaces: List<String>
        get() {
            val sess = activeSession
            return if (sess != null) {
                val fromMeta = sess.workspaces?.filter { it.isNotBlank() }.orEmpty()
                if (fromMeta.isNotEmpty()) fromMeta.distinct()
                else listOfNotNull(sess.cwd.takeIf { it.isNotBlank() })
            } else {
                (listOf(selectedWorkspacePath) + selectedExtraWorkspaces)
                    .filter { it.isNotBlank() }
                    .distinct()
            }
        }

    val workspaceDisplayName: String
        get() {
            val activeWt = activeSession?.worktree
            if (activeWt != null) {
                val repoName = activeWt.baseRepoPath.trimEnd('/').substringAfterLast('/').ifBlank { "repo" }
                val shortBranch = activeWt.branch.removePrefix("lework/")
                return "$repoName · $shortBranch"
            }
            val list = activeWorkspaces
            val primary = list.firstOrNull().orEmpty()
            if (primary.isBlank()) return "选择工作区"
            val shortName = projectDirectoryShortLabel(primary, emptyFallback = primary)
            val multiLabel = if (list.size > 1) "$shortName +${list.size - 1}" else shortName
            return if (activeSession == null && draftUseWorktree) {
                val customBranch = draftWorktreeBranch.trim().removePrefix("lework/")
                if (customBranch.isNotEmpty()) "$multiLabel · $customBranch" else "$multiLabel · 独立分支"
            } else {
                multiLabel
            }
        }

    private fun SessionMeta.matchesDrawerQuery(rawQuery: String, hostName: String? = null): Boolean {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return true
        if (title.lowercase().contains(q)) return true
        if (autoTitle?.lowercase()?.contains(q) == true) return true
        if (customTitle?.lowercase()?.contains(q) == true) return true
        if (cwd.lowercase().contains(q)) return true
        if (engineId.lowercase().contains(q)) return true
        if (worktree?.branch?.lowercase()?.contains(q) == true) return true
        if (worktree?.baseRepoPath?.lowercase()?.contains(q) == true) return true
        if (workspaces?.any { it.lowercase().contains(q) } == true) return true
        if (!hostName.isNullOrBlank() && hostName.lowercase().contains(q)) return true
        return false
    }

    /** Deduplicated engine catalog across hosts visible in the sidebar (for engine filter menu). */
    val sidebarEngines: List<EngineInfo>
        get() {
            val hosts = effectiveSidebarHosts
            if (hosts.size <= 1) {
                return hosts.firstOrNull()?.engines ?: engines
            }
            val byId = LinkedHashMap<String, EngineInfo>()
            for (h in hosts) {
                for (eng in h.engines) {
                    val prev = byId[eng.id]
                    if (prev == null || (!prev.status.ready && eng.status.ready)) {
                        byId[eng.id] = eng
                    }
                }
            }
            return byId.values.toList()
        }

    private fun sidebarSourceItems(): List<SidebarSessionItem> {
        val hosts = effectiveSidebarHosts
        if (hosts.isNotEmpty()) {
            return hosts.flatMap { host ->
                host.sessions.map { sess ->
                    SidebarSessionItem(
                        hostId = host.hubId,
                        hostDisplayName = host.displayName,
                        session = sess,
                    )
                }
            }
        }
        val fallbackHostId = effectiveActiveHostId.orEmpty()
        val fallbackHostName = activeHostDisplayName
        return sessions.map { sess ->
            SidebarSessionItem(
                hostId = fallbackHostId,
                hostDisplayName = fallbackHostName,
                session = sess,
            )
        }
    }

    private fun SidebarSessionItem.isPinnedInState(): Boolean =
        isPinnedSession(session.id, hostId.takeIf { it.isNotBlank() })

    private fun SidebarSessionItem.isUnreadInState(): Boolean =
        !session.archived &&
            session.state != SessionState.RUNNING &&
            session.state != SessionState.WAITING_PERMISSION &&
            isSessionUnread(session.id, hostId.takeIf { it.isNotBlank() })

    private fun allConnectedSourceItems(): List<SidebarSessionItem> {
        val hosts = orderedConnectedHosts
        if (hosts.isNotEmpty()) {
            return hosts.flatMap { host ->
                host.sessions.map { sess ->
                    SidebarSessionItem(
                        hostId = host.hubId,
                        hostDisplayName = host.displayName,
                        session = sess,
                    )
                }
            }
        }
        val fallbackHostId = effectiveActiveHostId.orEmpty()
        val fallbackHostName = activeHostDisplayName
        return sessions.map { sess ->
            SidebarSessionItem(
                hostId = fallbackHostId,
                hostDisplayName = fallbackHostName,
                session = sess,
            )
        }
    }

    val unifiedUnreadSessions: List<SidebarSessionItem>
        get() = sidebarSourceItems()
            .filter { it.isUnreadInState() }
            .sortedWith(sidebarItemComparator)

    /** Total non-archived unread completed sessions in the current sidebar scope (respecting engine & host filter). */
    val totalUnreadCount: Int
        get() = unifiedUnreadSessions.count { drawerEngineFilter == null || it.session.engineId == drawerEngineFilter }

    /** Total unread completed sessions across all connected hosts (for collapsed sidebar, mobile menu & Dock badge). */
    val allHostsUnreadCount: Int
        get() = allConnectedSourceItems().count { it.isUnreadInState() }

    /** Total sessions awaiting user approval across all connected hosts. */
    val totalWaitingPermissionCount: Int
        get() = allConnectedSourceItems().count {
            !it.session.archived && it.session.state == SessionState.WAITING_PERMISSION
        }

    val unifiedRunningSessions: List<SidebarSessionItem>
        get() = sidebarSourceItems()
            .filter {
                !it.session.archived &&
                    (it.session.state == SessionState.RUNNING || it.session.state == SessionState.WAITING_PERMISSION)
            }
            .sortedWith(sidebarItemComparator)

    val runningSessions: List<SessionMeta>
        get() = unifiedRunningSessions.map { it.session }

    private fun unifiedFilteredRunningSessions(): List<SidebarSessionItem> =
        unifiedRunningSessions.filter {
            (drawerEngineFilter == null || it.session.engineId == drawerEngineFilter) &&
                it.session.matchesDrawerQuery(drawerSearchQuery, it.hostDisplayName)
        }

    val filteredRunningSessions: List<SessionMeta>
        get() = unifiedFilteredRunningSessions().map { it.session }

    private fun unifiedFilteredHistorySessions(): List<SidebarSessionItem> =
        sidebarSourceItems().filter {
            (drawerEngineFilter == null || it.session.engineId == drawerEngineFilter) &&
                !it.session.archived &&
                it.session.state != SessionState.RUNNING &&
                it.session.state != SessionState.WAITING_PERMISSION &&
                it.session.matchesDrawerQuery(drawerSearchQuery, it.hostDisplayName)
        }

    val filteredHistorySessions: List<SessionMeta>
        get() = unifiedFilteredHistorySessions().map { it.session }

    val archivedSessionsCount: Int
        get() = sidebarSourceItems().count {
            it.session.archived && (drawerEngineFilter == null || it.session.engineId == drawerEngineFilter)
        }

    fun unifiedArchivedSessions(): List<SidebarSessionItem> =
        sidebarSourceItems()
            .filter {
                it.session.archived &&
                    (drawerEngineFilter == null || it.session.engineId == drawerEngineFilter) &&
                    it.session.matchesDrawerQuery(drawerSearchQuery, it.hostDisplayName)
            }
            .sortedWith(
                compareByDescending<SidebarSessionItem> { it.session.archivedAt ?: it.session.updatedAt }
                    .thenByDescending { it.session.createdAt }
                    .thenBy { it.compositeId },
            )

    val filteredArchivedSessions: List<SessionMeta>
        get() = unifiedArchivedSessions().map { it.session }

    /** Total non-archived running or waiting-permission sessions matching the active engine filter. */
    val totalActiveRunningCount: Int
        get() = unifiedRunningSessions.count { drawerEngineFilter == null || it.session.engineId == drawerEngineFilter }

    /** When filtering via the sidebar search box, running-only, or unread-only filter, temporarily auto-expand all project groups. */
    val effectiveCollapsedProjectGroupKeys: Set<String>
        get() = if (drawerSearchQuery.isNotBlank() || drawerOnlyRunning || drawerOnlyUnread) emptySet() else collapsedProjectGroupKeys

    /** Auto-expand the pinned section during search, running-only, or unread-only filter so matching pinned tasks stay visible. */
    val effectivePinnedSectionCollapsed: Boolean
        get() = pinnedSectionCollapsed && drawerSearchQuery.isBlank() && !drawerOnlyRunning && !drawerOnlyUnread

    private fun unifiedFilteredActiveSessionsForSidebar(): List<SidebarSessionItem> {
        val allActive = unifiedFilteredRunningSessions() + unifiedFilteredHistorySessions()
        return when {
            drawerOnlyRunning -> allActive.filter {
                it.session.state == SessionState.RUNNING || it.session.state == SessionState.WAITING_PERMISSION
            }
            drawerOnlyUnread -> allActive.filter { it.isUnreadInState() }
            else -> allActive
        }
    }

    fun filteredActiveSessionsForSidebar(): List<SessionMeta> =
        unifiedFilteredActiveSessionsForSidebar().map { it.session }

    fun unifiedPinnedSidebarSessions(): List<SidebarSessionItem> {
        if (pinnedSessionIds.isEmpty()) return emptyList()
        val allActive = unifiedFilteredActiveSessionsForSidebar()
        val byComposite = allActive.associateBy { it.compositeId }
        val byBare = LinkedHashMap<String, SidebarSessionItem>()
        val activeHost = effectiveActiveHostId
        for (item in allActive) {
            if (item.session.id !in byBare || item.hostId == activeHost) {
                byBare[item.session.id] = item
            }
        }
        val out = mutableListOf<SidebarSessionItem>()
        val seen = HashSet<String>()
        for (pinKey in pinnedSessionIds) {
            val matched = byComposite[pinKey] ?: byBare[pinKey]
            if (matched != null && seen.add(matched.compositeId)) {
                out.add(matched)
            }
        }
        return out
    }

    fun pinnedSidebarSessions(): List<SessionMeta> =
        unifiedPinnedSidebarSessions().map { it.session }

    fun unifiedFloatingWaitingSessions(excludePinned: Boolean = true): List<SidebarSessionItem> {
        if (drawerOnlyRunning || drawerOnlyUnread) return emptyList()
        return unifiedFilteredRunningSessions().filter {
            it.session.state == SessionState.WAITING_PERMISSION && (!excludePinned || !it.isPinnedInState())
        }
    }

    /**
     * Non-pinned sessions blocked on user approval (`WAITING_PERMISSION`), floated above project groups
     * unless the user is already in the running-only filter where all active groups are expanded.
     */
    fun floatingWaitingSessions(excludePinned: Boolean = true): List<SessionMeta> =
        unifiedFloatingWaitingSessions(excludePinned = excludePinned).map { it.session }

    val isLocalHubHost: Boolean
        get() = isLocalHubHostEndpoint(
            baseUrl = discoveredBaseUrl,
            tsnetStatus = tsnetStatus,
            hubId = effectiveActiveHostId,
        )

    /**
     * Host-segmented project sections for unified All-Hosts mode (`isUnifiedAllHostsView`).
     * Isolates each host into its own stable block (local host first, then alphabetical by display name)
     * so same-named projects across hosts never interleave and host positions never jump on click.
     */
    fun sidebarHostSections(
        excludePinned: Boolean = true,
        excludeFloatingWaiting: Boolean = true,
    ): List<SessionHostSection> {
        val hosts = effectiveSidebarHosts
        if (hosts.size <= 1) return emptyList()
        val waitingComposite = if (excludeFloatingWaiting) {
            unifiedFloatingWaitingSessions(excludePinned = excludePinned).mapTo(HashSet()) { it.compositeId }
        } else {
            emptySet()
        }
        val items = unifiedFilteredActiveSessionsForSidebar().filter { item ->
            (!excludePinned || !item.isPinnedInState()) && item.compositeId !in waitingComposite
        }
        val sessionsByHost = LinkedHashMap<String, MutableList<SessionMeta>>()
        for (item in items) {
            sessionsByHost.getOrPut(item.hostId) { mutableListOf() }.add(item.session)
        }
        val filterActiveForTopics = drawerOnlyRunning || drawerOnlyUnread || drawerEngineFilter != null
        return buildMultiHostSessionHostSections(
            hosts = hosts,
            sessionsByHost = sessionsByHost,
            displayNameForHost = { host -> hostDisplayNameFor(host.hubId) ?: host.displayName },
            isLocalHost = { host -> host.baseUrl.isNotBlank() && host.isLocalHost(tsnetStatus) },
            activeHostId = effectiveActiveHostId,
            hasDraftForSession = { hostId, sid -> !isActiveSession(sid, hostId) && hasDraft(sid, hostId) },
            isUnreadForSession = { hostId, sid -> isSessionUnread(sid, hostId) },
            prioritizeActiveProjects = true,
            includePinnedWorkspaces = !drawerOnlyRunning && !drawerOnlyUnread && drawerEngineFilter == null,
            pinnedWorkspaceSearchQuery = drawerSearchQuery.trim(),
            includeArchivedTopics = false,
            requireTopicMatchesFilter = filterActiveForTopics,
        )
    }

    /**
     * Project-first groups containing both running and idle sessions for each project,
     * plus explicitly added project directories even before their first session.
     * In unified multi-host mode, groups are ordered by [sidebarHostSections] so host blocks stay contiguous.
     */
    fun sidebarProjectGroups(
        excludePinned: Boolean = true,
        excludeFloatingWaiting: Boolean = true,
    ): List<SessionProjectGroup> {
        val hosts = effectiveSidebarHosts
        if (hosts.size > 1) {
            return sidebarHostSections(
                excludePinned = excludePinned,
                excludeFloatingWaiting = excludeFloatingWaiting,
            ).flatMap { it.projectGroups }
        }
        val waitingComposite = if (excludeFloatingWaiting) {
            unifiedFloatingWaitingSessions(excludePinned = excludePinned).mapTo(HashSet()) { it.compositeId }
        } else {
            emptySet()
        }
        val items = unifiedFilteredActiveSessionsForSidebar().filter { item ->
            (!excludePinned || !item.isPinnedInState()) && item.compositeId !in waitingComposite
        }
        val singleHost = hosts.firstOrNull()
        val singleHostId = singleHost?.hubId ?: effectiveActiveHostId.orEmpty()
        val hostTopics = singleHost?.topics ?: topics
        val filterActiveForTopics = drawerOnlyRunning || drawerOnlyUnread || drawerEngineFilter != null
        return buildSessionProjectGroups(
            sessions = items.map { it.session },
            workspaces = singleHost?.workspaces ?: workspaces,
            topics = hostTopics,
            hasDraftForSession = { sid ->
                !isActiveSession(sid, singleHostId.takeIf { it.isNotBlank() }) &&
                    hasDraft(sid, singleHostId.takeIf { it.isNotBlank() })
            },
            isUnreadForSession = { sid ->
                isSessionUnread(sid, singleHostId.takeIf { it.isNotBlank() })
            },
            prioritizeActiveProjects = true,
            includePinnedWorkspaces = !drawerOnlyRunning && !drawerOnlyUnread && drawerEngineFilter == null,
            pinnedWorkspaceSearchQuery = drawerSearchQuery.trim(),
            includeArchivedTopics = false,
            requireTopicMatchesFilter = filterActiveForTopics,
        ).map { g ->
            if (singleHostId.isNotEmpty()) g.copy(hostId = singleHostId) else g
        }
    }

    fun historyProjectGroups(excludePinned: Boolean = true): List<SessionProjectGroup> =
        sidebarProjectGroups(excludePinned = excludePinned, excludeFloatingWaiting = true)

    fun unifiedFlatTimeSidebarSessions(
        excludePinned: Boolean = true,
        excludeFloatingWaiting: Boolean = true,
    ): List<SidebarSessionItem> {
        val waitingComposite = if (excludeFloatingWaiting) {
            unifiedFloatingWaitingSessions(excludePinned = excludePinned).mapTo(HashSet()) { it.compositeId }
        } else {
            emptySet()
        }
        return unifiedFilteredActiveSessionsForSidebar()
            .filter { item ->
                (!excludePinned || !item.isPinnedInState()) && item.compositeId !in waitingComposite
            }
            .sortedWith(sidebarItemComparator)
    }

    fun flatTimeSidebarSessions(
        excludePinned: Boolean = true,
        excludeFloatingWaiting: Boolean = true,
    ): List<SessionMeta> =
        unifiedFlatTimeSidebarSessions(
            excludePinned = excludePinned,
            excludeFloatingWaiting = excludeFloatingWaiting,
        ).map { it.session }

    val archivedHostSections: List<SessionHostSection>
        get() {
            val hosts = effectiveSidebarHosts
            if (hosts.size <= 1) return emptyList()
            val items = unifiedArchivedSessions()
            val sessionsByHost = LinkedHashMap<String, MutableList<SessionMeta>>()
            for (item in items) {
                sessionsByHost.getOrPut(item.hostId) { mutableListOf() }.add(item.session)
            }
            return buildMultiHostSessionHostSections(
                hosts = hosts,
                sessionsByHost = sessionsByHost,
                displayNameForHost = { host -> hostDisplayNameFor(host.hubId) ?: host.displayName },
                isLocalHost = { host -> host.baseUrl.isNotBlank() && host.isLocalHost(tsnetStatus) },
                activeHostId = effectiveActiveHostId,
                hasDraftForSession = { hostId, sid -> !isActiveSession(sid, hostId) && hasDraft(sid, hostId) },
                prioritizeActiveProjects = false,
            )
        }

    val archivedProjectGroups: List<SessionProjectGroup>
        get() {
            val hosts = effectiveSidebarHosts
            if (hosts.size > 1) {
                return archivedHostSections.flatMap { it.projectGroups }
            }
            val items = unifiedArchivedSessions()
            val singleHost = hosts.firstOrNull()
            val singleHostId = singleHost?.hubId ?: effectiveActiveHostId.orEmpty()
            return buildSessionProjectGroups(
                sessions = items.map { it.session },
                workspaces = singleHost?.workspaces ?: workspaces,
                hasDraftForSession = { sid ->
                    !isActiveSession(sid, singleHostId.takeIf { it.isNotBlank() }) &&
                        hasDraft(sid, singleHostId.takeIf { it.isNotBlank() })
                },
                prioritizeActiveProjects = false,
            ).map { g ->
                if (singleHostId.isNotEmpty()) g.copy(hostId = singleHostId) else g
            }
        }

    val unifiedVisibleSidebarSessions: List<SidebarSessionItem>
        get() {
            val collapsed = effectiveCollapsedProjectGroupKeys
            val fallbackHostId = effectiveActiveHostId.orEmpty()
            val fallbackHostName = activeHostDisplayName
            if (drawerShowArchived) {
                return if (sidebarGroupingMode == SidebarGroupingMode.PROJECT) {
                    val visibleGroups = if (isUnifiedAllHostsView) {
                        archivedHostSections
                            .filterNot { it.collapseKey in collapsed }
                            .flatMap { it.projectGroups }
                    } else {
                        archivedProjectGroups
                    }
                    visibleGroups
                        .filterNot { it.key in collapsed }
                        .flatMap { group ->
                            val gid = group.hostId.ifBlank { fallbackHostId }
                            val gname = group.hostDisplayName ?: hostDisplayNameFor(gid) ?: fallbackHostName
                            group.sessions.map { SidebarSessionItem(gid, gname, it) }
                        }
                } else {
                    unifiedArchivedSessions()
                }
            }
            val pinnedList = if (effectivePinnedSectionCollapsed) emptyList() else unifiedPinnedSidebarSessions()
            val waitingList = unifiedFloatingWaitingSessions(excludePinned = true)
            val mainList = if (sidebarGroupingMode == SidebarGroupingMode.PROJECT) {
                val visibleGroups = if (isUnifiedAllHostsView) {
                    sidebarHostSections(excludePinned = true, excludeFloatingWaiting = true)
                        .filterNot { it.collapseKey in collapsed }
                        .flatMap { it.projectGroups }
                } else {
                    sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
                }
                visibleGroups
                    .filterNot { it.key in collapsed }
                    .flatMap { group ->
                        val gid = group.hostId.ifBlank { fallbackHostId }
                        val gname = group.hostDisplayName ?: hostDisplayNameFor(gid) ?: fallbackHostName
                        val breakdown = group.topicBreakdown
                        if (breakdown != null && breakdown.hasTopics) {
                            buildList {
                                for (entry in breakdown.entries) {
                                    when (entry) {
                                        is ProjectSidebarEntry.TopicEntry -> {
                                            if (!isTopicCollapsed(gid, entry.group.topic.id)) {
                                                entry.group.sessions.forEach { add(SidebarSessionItem(gid, gname, it)) }
                                            }
                                        }
                                        is ProjectSidebarEntry.SessionEntry -> {
                                            add(SidebarSessionItem(gid, gname, entry.session))
                                        }
                                    }
                                }
                                if (breakdown.collapsibleNoiseSessions.isNotEmpty() && isNoiseProjectExpanded(group.key)) {
                                    breakdown.collapsibleNoiseSessions.forEach { add(SidebarSessionItem(gid, gname, it)) }
                                }
                            }
                        } else {
                            group.sessions.map { SidebarSessionItem(gid, gname, it) }
                        }
                    }
            } else {
                unifiedFlatTimeSidebarSessions(excludePinned = true, excludeFloatingWaiting = true)
            }
            return pinnedList + waitingList + mainList
        }

    /**
     * Canonical session display order matching `DesktopSidebar`
     * (pinned -> floating waiting approval -> project groups or flat time list, or archived).
     * Shared by sidebar rendering and keyboard shortcuts (`⌥↑`/`⌥↓`, `⌘1`..`⌘9`) so visual order and shortcut
     * order never drift apart.
     */
    val visibleSidebarSessions: List<SessionMeta>
        get() = unifiedVisibleSidebarSessions.map { it.session }
}

internal fun isLocalHubHostEndpoint(
    baseUrl: String,
    tsnetStatus: MobileTsnetStatus? = null,
    hubId: String? = null,
): Boolean {
    if (isRemoteTunnelEndpoint(baseUrl, hubId)) return false
    val trimmed = baseUrl.trim()
    if (trimmed.isEmpty()) return true
    if (tsnetStatus?.peers?.any { !it.localProxyUrl.isNullOrBlank() && trimmed.startsWith(it.localProxyUrl) } == true) {
        return false
    }
    val authority = trimmed
        .substringAfter("://", trimmed)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    val host = if (authority.startsWith("[")) {
        val closeIdx = authority.indexOf(']')
        if (closeIdx > 0) authority.substring(0, closeIdx + 1) else authority
    } else {
        authority.substringBefore(':')
    }.lowercase()
    return host == "127.0.0.1" || host == "localhost" || host == "[::1]"
}

private class PlanHygieneMutableState(
    var entries: List<PlanEntry>,
    var updatedAt: Long,
    var turnEnded: Boolean,
    var seenPostUpdateUserTurn: Boolean,
) {
    constructor(transcript: SessionTranscript) : this(
        entries = transcript.planEntries,
        updatedAt = transcript.planUpdatedAt,
        turnEnded = transcript.planTurnEnded,
        seenPostUpdateUserTurn = transcript.planSeenPostUpdateUserTurn,
    )

    fun onUserMessage() {
        if (entries.isEmpty()) return
        val shouldClear = entries.all { it.isTerminalStatus() } || turnEnded || seenPostUpdateUserTurn
        if (shouldClear) {
            clear()
        } else {
            seenPostUpdateUserTurn = true
        }
    }

    fun onPlanUpdated(nextEntries: List<PlanEntry>, ts: Long) {
        entries = nextEntries
        updatedAt = if (nextEntries.isNotEmpty()) ts else 0L
        turnEnded = false
        seenPostUpdateUserTurn = false
    }

    fun onTurnEnded() {
        if (entries.isEmpty()) {
            turnEnded = false
            seenPostUpdateUserTurn = false
            return
        }
        if (seenPostUpdateUserTurn) {
            clear()
        } else {
            turnEnded = true
        }
    }

    private fun clear() {
        entries = emptyList()
        updatedAt = 0L
        turnEnded = false
        seenPostUpdateUserTurn = false
    }
}

fun reduceTranscript(current: SessionTranscript, event: AgentEvent): SessionTranscript {
    if (event is AgentEvent.PermissionRequested) {
        // A live terminal pane can only display one active `tty_perm_*` prompt at a time: replace any
        // older `tty_perm_*` entry in-place so `.firstOrNull` / `.lastOrNull` never holds a stale hash!
        val filtered = if (event.requestId.startsWith("tty_perm_")) {
            current.pendingPermissions.filterNot {
                it.requestId == event.requestId || it.requestId.startsWith("tty_perm_")
            }
        } else {
            current.pendingPermissions.filterNot { it.requestId == event.requestId }
        }
        val perms = filtered + event
        val nextSeq = if (event.requestId.startsWith("tty_perm_")) {
            current.lastSeq
        } else {
            maxOf(current.lastSeq, event.seq)
        }
        return current.copy(lastSeq = nextSeq, pendingPermissions = perms)
    }
    if (event is AgentEvent.PermissionResolved) {
        val perms = current.pendingPermissions.filterNot { it.requestId == event.requestId }
        val nextSeq = if (event.requestId.startsWith("tty_perm_")) {
            current.lastSeq
        } else {
            maxOf(current.lastSeq, event.seq)
        }
        return current.copy(lastSeq = nextSeq, pendingPermissions = perms)
    }

    if (event.seq <= current.lastSeq) return current

    val items = current.items.toMutableList()
    val perms = current.pendingPermissions.toMutableList()
    val planHygiene = PlanHygieneMutableState(current)
    var inTok = current.inputTokens
    var outTok = current.outputTokens

    when (event) {
        is AgentEvent.UserMessage -> {
            planHygiene.onUserMessage()
            items.add(
                ChatTimelineItem.User(
                    id = event.messageId,
                    text = event.text,
                    imageCount = event.imageCount ?: event.imagePreviews?.size ?: 0,
                    imagePreviews = event.imagePreviews.orEmpty(),
                    files = event.files.orEmpty(),
                    ts = event.ts,
                    seq = event.seq,
                ),
            )
        }
        is AgentEvent.ReasoningDelta -> {
            val idx = items.indexOfLast { it is ChatTimelineItem.Reasoning && it.id == event.messageId }
            if (idx >= 0) {
                val prev = items[idx] as ChatTimelineItem.Reasoning
                items[idx] = prev.copy(
                    text = prev.text + event.text,
                    ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                )
            } else {
                items.add(
                    ChatTimelineItem.Reasoning(
                        id = event.messageId,
                        text = event.text,
                        ts = event.ts,
                        seq = event.seq,
                    ),
                )
            }
        }
        is AgentEvent.AssistantDelta -> {
            val idx = items.indexOfLast { it is ChatTimelineItem.Assistant && it.id == event.messageId }
            if (idx >= 0) {
                val prev = items[idx] as ChatTimelineItem.Assistant
                items[idx] = prev.copy(
                    phase = event.phase ?: prev.phase,
                    questions = event.questions ?: prev.questions,
                    text = prev.text + event.text,
                    ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                )
            } else {
                items.add(
                    ChatTimelineItem.Assistant(
                        id = event.messageId,
                        phase = event.phase,
                        questions = event.questions.orEmpty(),
                        text = event.text,
                        ts = event.ts,
                        seq = event.seq,
                    ),
                )
            }
        }
        is AgentEvent.ToolCall -> {
            val idx = items.indexOfLast { it is ChatTimelineItem.Tool && it.id == event.toolCallId }
            val toolItem = ChatTimelineItem.Tool(
                id = event.toolCallId,
                title = event.title,
                kind = event.kind,
                status = event.status,
                input = event.input,
                output = event.output,
                ts = event.ts,
                seq = event.seq,
            )
            if (idx >= 0) items[idx] = toolItem else items.add(toolItem)
        }
        is AgentEvent.ToolUpdate -> {
            val idx = items.indexOfLast { it is ChatTimelineItem.Tool && it.id == event.toolCallId }
            if (idx >= 0) {
                val prev = items[idx] as ChatTimelineItem.Tool
                items[idx] = prev.copy(
                    title = event.title ?: prev.title,
                    status = event.status ?: prev.status,
                    output = event.output ?: prev.output,
                    ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                )
            }
        }
        is AgentEvent.PermissionRequested -> {
            if (perms.none { it.requestId == event.requestId }) {
                perms.add(event)
            }
        }
        is AgentEvent.PermissionResolved -> {
            perms.removeAll { it.requestId == event.requestId }
        }
        is AgentEvent.PlanUpdated -> {
            planHygiene.onPlanUpdated(event.entries, event.ts)
        }
        is AgentEvent.Usage -> {
            inTok += event.inputTokens ?: 0
            outTok += event.outputTokens ?: 0
        }
        is AgentEvent.ErrorEvent -> {
            appendOrCollapseErrorNotice(items, event)
        }
        is AgentEvent.SessionStateChanged -> {
            if (event.state.isInactiveTurnState()) {
                perms.clear()
                planHygiene.onTurnEnded()
            }
        }
        is AgentEvent.TurnDone -> {
            perms.clear()
            planHygiene.onTurnEnded()
            appendTurnEndNotice(items, event)
        }
    }

    return current.copy(
        lastSeq = event.seq,
        items = items,
        pendingPermissions = perms,
        planEntries = planHygiene.entries,
        planUpdatedAt = planHygiene.updatedAt,
        planTurnEnded = planHygiene.turnEnded,
        planSeenPostUpdateUserTurn = planHygiene.seenPostUpdateUserTurn,
        inputTokens = inTok,
        outputTokens = outTok,
    )
}

/**
 * Single-pass O(N) batch reducer for initial session snapshots and reverse-pagination pages.
 * Avoids O(N^2) list copies (`items.toMutableList()`) and linear `indexOfLast` scans on mobile UI threads.
 */
fun reduceTranscriptBatch(initial: SessionTranscript, events: List<AgentEvent>): SessionTranscript {
    if (events.isEmpty()) return initial

    val items = ArrayList<ChatTimelineItem>(initial.items.size + minOf(events.size, 256))
    items.addAll(initial.items)

    val reasoningIdxById = HashMap<String, Int>(64)
    val assistantIdxById = HashMap<String, Int>(64)
    val toolIdxById = HashMap<String, Int>(128)
    for (i in items.indices) {
        when (val it = items[i]) {
            is ChatTimelineItem.Reasoning -> reasoningIdxById[it.id] = i
            is ChatTimelineItem.Assistant -> assistantIdxById[it.id] = i
            is ChatTimelineItem.Tool -> toolIdxById[it.id] = i
            else -> Unit
        }
    }

    val perms = initial.pendingPermissions.toMutableList()
    var lastSeq = initial.lastSeq
    val planHygiene = PlanHygieneMutableState(initial)
    var inTok = initial.inputTokens
    var outTok = initial.outputTokens

    for (event in events) {
        if (event is AgentEvent.PermissionRequested) {
            if (event.requestId.startsWith("tty_perm_")) {
                perms.removeAll { it.requestId == event.requestId || it.requestId.startsWith("tty_perm_") }
            } else {
                perms.removeAll { it.requestId == event.requestId }
            }
            perms.add(event)
            if (!event.requestId.startsWith("tty_perm_")) {
                lastSeq = maxOf(lastSeq, event.seq)
            }
            continue
        }
        if (event is AgentEvent.PermissionResolved) {
            perms.removeAll { it.requestId == event.requestId }
            if (!event.requestId.startsWith("tty_perm_")) {
                lastSeq = maxOf(lastSeq, event.seq)
            }
            continue
        }

        if (event.seq <= lastSeq) continue
        lastSeq = event.seq

        when (event) {
            is AgentEvent.UserMessage -> {
                planHygiene.onUserMessage()
                items.add(
                    ChatTimelineItem.User(
                        id = event.messageId,
                        text = event.text,
                        imageCount = event.imageCount ?: event.imagePreviews?.size ?: 0,
                        imagePreviews = event.imagePreviews.orEmpty(),
                        files = event.files.orEmpty(),
                        ts = event.ts,
                        seq = event.seq,
                    ),
                )
            }
            is AgentEvent.ReasoningDelta -> {
                val idx = reasoningIdxById[event.messageId]
                if (idx != null) {
                    val prev = items[idx] as ChatTimelineItem.Reasoning
                    items[idx] = prev.copy(
                        text = prev.text + event.text,
                        ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                    )
                } else {
                    reasoningIdxById[event.messageId] = items.size
                    items.add(
                        ChatTimelineItem.Reasoning(
                            id = event.messageId,
                            text = event.text,
                            ts = event.ts,
                            seq = event.seq,
                        ),
                    )
                }
            }
            is AgentEvent.AssistantDelta -> {
                val idx = assistantIdxById[event.messageId]
                if (idx != null) {
                    val prev = items[idx] as ChatTimelineItem.Assistant
                    items[idx] = prev.copy(
                        phase = event.phase ?: prev.phase,
                        questions = event.questions ?: prev.questions,
                        text = prev.text + event.text,
                        ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                    )
                } else {
                    assistantIdxById[event.messageId] = items.size
                    items.add(
                        ChatTimelineItem.Assistant(
                            id = event.messageId,
                            phase = event.phase,
                            questions = event.questions.orEmpty(),
                            text = event.text,
                            ts = event.ts,
                            seq = event.seq,
                        ),
                    )
                }
            }
            is AgentEvent.ToolCall -> {
                val toolItem = ChatTimelineItem.Tool(
                    id = event.toolCallId,
                    title = event.title,
                    kind = event.kind,
                    status = event.status,
                    input = event.input,
                    output = event.output,
                    ts = event.ts,
                    seq = event.seq,
                )
                val idx = toolIdxById[event.toolCallId]
                if (idx != null) {
                    items[idx] = toolItem
                } else {
                    toolIdxById[event.toolCallId] = items.size
                    items.add(toolItem)
                }
            }
            is AgentEvent.ToolUpdate -> {
                val idx = toolIdxById[event.toolCallId]
                if (idx != null) {
                    val prev = items[idx] as ChatTimelineItem.Tool
                    items[idx] = prev.copy(
                        title = event.title ?: prev.title,
                        status = event.status ?: prev.status,
                        output = event.output ?: prev.output,
                        ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
                    )
                }
            }
            is AgentEvent.PlanUpdated -> {
                planHygiene.onPlanUpdated(event.entries, event.ts)
            }
            is AgentEvent.Usage -> {
                inTok += event.inputTokens ?: 0
                outTok += event.outputTokens ?: 0
            }
            is AgentEvent.ErrorEvent -> {
                appendOrCollapseErrorNotice(items, event)
            }
            is AgentEvent.SessionStateChanged -> {
                if (event.state.isInactiveTurnState()) {
                    perms.clear()
                    planHygiene.onTurnEnded()
                }
            }
            is AgentEvent.TurnDone -> {
                perms.clear()
                planHygiene.onTurnEnded()
                appendTurnEndNotice(items, event)
            }
            is AgentEvent.PermissionRequested,
            is AgentEvent.PermissionResolved -> Unit
        }
    }

    return initial.copy(
        lastSeq = lastSeq,
        items = items,
        pendingPermissions = perms,
        planEntries = planHygiene.entries,
        planUpdatedAt = planHygiene.updatedAt,
        planTurnEnded = planHygiene.turnEnded,
        planSeenPostUpdateUserTurn = planHygiene.seenPostUpdateUserTurn,
        inputTokens = inTok,
        outputTokens = outTok,
    )
}

/**
 * Merges a reverse-paginated older transcript slice (`olderItems`, all strictly older than `currentItems`)
 * in front of `currentItems`.
 *
 * Unlike naive ID-based deduplication (which discards the entire prefix of a streaming `Assistant` or
 * `Reasoning` message whenever a pagination boundary cuts mid-message), split items sharing the same ID
 * with `older.seq < existing.seq` are stitched back together (`older.text + existing.text`) in their
 * earliest chronological slot, matching full-stream `reduceTranscriptBatch` output.
 */
fun mergePrependedOlderItems(
    olderItems: List<ChatTimelineItem>,
    currentItems: List<ChatTimelineItem>,
): List<ChatTimelineItem> {
    if (olderItems.isEmpty()) return currentItems
    if (currentItems.isEmpty()) return olderItems

    val currentByKey = HashMap<String, Pair<Int, ChatTimelineItem>>(currentItems.size)
    currentItems.forEachIndexed { idx, item ->
        currentByKey["${item.id}_${item::class.simpleName}"] = idx to item
    }

    val consumedCurrentIndices = HashSet<Int>()
    val mergedOlder = ArrayList<ChatTimelineItem>(olderItems.size)

    for (older in olderItems) {
        val key = "${older.id}_${older::class.simpleName}"
        val match = currentByKey[key]
        if (match == null) {
            mergedOlder.add(older)
            continue
        }
        val (curIdx, existing) = match
        when {
            older is ChatTimelineItem.Assistant && existing is ChatTimelineItem.Assistant -> {
                consumedCurrentIndices.add(curIdx)
                if (older.seq < existing.seq) {
                    mergedOlder.add(
                        older.copy(
                            phase = existing.phase ?: older.phase,
                            questions = existing.questions.ifEmpty { older.questions },
                            text = older.text + existing.text,
                            ts = maxOf(older.ts, existing.ts),
                        ),
                    )
                } else {
                    mergedOlder.add(existing)
                }
            }
            older is ChatTimelineItem.Reasoning && existing is ChatTimelineItem.Reasoning -> {
                consumedCurrentIndices.add(curIdx)
                if (older.seq < existing.seq) {
                    mergedOlder.add(
                        older.copy(
                            text = older.text + existing.text,
                            ts = maxOf(older.ts, existing.ts),
                        ),
                    )
                } else {
                    mergedOlder.add(existing)
                }
            }
            older is ChatTimelineItem.Tool && existing is ChatTimelineItem.Tool -> {
                consumedCurrentIndices.add(curIdx)
                mergedOlder.add(
                    older.copy(
                        title = existing.title.ifBlank { older.title },
                        status = existing.status,
                        input = older.input ?: existing.input,
                        output = existing.output ?: older.output,
                        ts = maxOf(older.ts, existing.ts),
                        seq = minOf(older.seq, existing.seq),
                    ),
                )
            }
            else -> {
                // User / Notice with identical ID: keep the existing item in its current slot.
            }
        }
    }

    val remainingCurrent = currentItems.filterIndexed { idx, _ -> idx !in consumedCurrentIndices }
    return mergedOlder + remainingCurrent
}

private val REPEAT_SUFFIX_REGEX = Regex("\\s*\\(×\\d+\\)$")
private val ERROR_VOLATILE_TOKEN_REGEX = Regex("\\b([0-9a-f]{8,}|\\d+)\\b", RegexOption.IGNORE_CASE)

private fun normalizeErrorNoticeSignature(raw: String): String =
    raw.replace(REPEAT_SUFFIX_REGEX, "")
        .lowercase()
        .replace(ERROR_VOLATILE_TOKEN_REGEX, "#")
        .replace(Regex("\\s+"), " ")
        .trim()

private fun appendOrCollapseErrorNotice(
    items: MutableList<ChatTimelineItem>,
    event: AgentEvent.ErrorEvent,
) {
    val cleanMsg = event.message.trim().ifEmpty { "执行异常中断" }
    val prev = items.lastOrNull() as? ChatTimelineItem.Notice
    if (prev != null && prev.isError) {
        val prevBase = prev.text.replace(REPEAT_SUFFIX_REGEX, "").trim()
        val sameSignature = normalizeErrorNoticeSignature(prevBase) == normalizeErrorNoticeSignature(cleanMsg)
        val bothNetwork = isLikelyNetworkError(prevBase) && isLikelyNetworkError(cleanMsg)
        if (sameSignature || bothNetwork) {
            val nextCount = prev.repeatCount + 1
            items[items.lastIndex] = prev.copy(
                text = "$cleanMsg (×$nextCount)",
                repeatCount = nextCount,
                ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
            )
            return
        }
    }
    items.add(
        ChatTimelineItem.Notice(
            id = "err_${event.seq}",
            text = cleanMsg,
            isError = true,
            kind = TimelineNoticeKind.ERROR,
            repeatCount = 1,
            ts = event.ts,
            seq = event.seq,
        ),
    )
}

private fun appendTurnEndNotice(items: MutableList<ChatTimelineItem>, event: AgentEvent.TurnDone) {
    val text = when (event.stopReason) {
        "cancelled" -> return appendOrDedupCancelledNotice(items, event)
        "max_turn_requests" -> "已达到本轮执行上限，任务尚未完成。"
        "max_tokens" -> "回复已达到长度上限，内容可能不完整。"
        "refusal" -> "引擎未执行本次请求。"
        else -> return
    }
    items.add(ChatTimelineItem.Notice(id = "stop_${event.seq}", text = text, ts = event.ts, seq = event.seq))
}

private fun appendOrDedupCancelledNotice(
    items: MutableList<ChatTimelineItem>,
    event: AgentEvent.TurnDone,
) {
    val prev = items.lastOrNull() as? ChatTimelineItem.Notice
    if (prev != null && prev.kind == TimelineNoticeKind.CANCELLED) {
        items[items.lastIndex] = prev.copy(
            id = "cancel_${event.seq}",
            text = TURN_CANCELLED_NOTICE_TEXT,
            isError = false,
            kind = TimelineNoticeKind.CANCELLED,
            ts = if (event.ts > 0L) maxOf(prev.ts, event.ts) else prev.ts,
            seq = maxOf(prev.seq, event.seq),
        )
        return
    }
    items.add(
        ChatTimelineItem.Notice(
            id = "cancel_${event.seq}",
            text = TURN_CANCELLED_NOTICE_TEXT,
            isError = false,
            kind = TimelineNoticeKind.CANCELLED,
            repeatCount = 1,
            ts = event.ts,
            seq = event.seq,
        ),
    )
}

