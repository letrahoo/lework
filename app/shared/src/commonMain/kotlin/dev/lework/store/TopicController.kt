package dev.lework.store

import dev.lework.protocol.DiscoveredTopicBrief
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.TopicCreateParams
import dev.lework.protocol.TopicContextPreview
import dev.lework.protocol.TopicDecisionStatus
import dev.lework.protocol.TopicDecisionInput
import dev.lework.protocol.TopicDetail
import dev.lework.protocol.TopicEvidenceRef
import dev.lework.protocol.TopicExternalLink
import dev.lework.protocol.TopicExtractedDecisionDraft
import dev.lework.protocol.TopicExtractedItemDraft
import dev.lework.protocol.TopicExtractedUpdates
import dev.lework.protocol.TopicIntent
import dev.lework.protocol.TopicItemInput
import dev.lework.protocol.TopicItemStatus
import dev.lework.protocol.TopicRole
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.TopicUpdateParams
import dev.lework.protocol.ViewerRole
import dev.lework.protocol.WORK_TOPICS_CAPABILITY
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class DraftTopicBinding(
    val topicId: String,
    val topicTitle: String,
    val hostId: String?,
    val primaryWorkspace: String,
    val intent: TopicIntent = TopicIntent.GENERAL,
    val role: TopicRole? = null,
    val includeContext: Boolean = true,
    val preview: TopicContextPreview? = null,
    val previewLoading: Boolean = false,
    val previewError: String? = null,
)

data class PendingTopicSyncState(
    val topicId: String,
    val topicTitle: String,
    val sessionId: String,
    val hostId: String?,
    val preview: TopicContextPreview,
)

data class TopicsUiState(
    val loading: Boolean = false,
    val inspectedTopicHostId: String? = null,
    val inspectedTopicId: String? = null,
    val inspectedTopic: TopicDetail? = null,
    val inspectedTopicLoading: Boolean = false,
    val inspectedTopicError: String? = null,
    val collapsedTopicKeys: Set<String> = emptySet(),
    val expandedNoiseProjectKeys: Set<String> = emptySet(),
    val draftBinding: DraftTopicBinding? = null,
    val suggestedSync: PendingTopicSyncState? = null,
    val rejectedSync: PendingTopicSyncState? = null,
    val pendingSyncBySessionKey: Map<String, PendingTopicSyncState> = emptyMap(),
    val syncingSessionId: String? = null,
    val busy: Boolean = false,
    val noticeText: String? = null,
    val errorText: String? = null,
    val discoveredBriefs: List<DiscoveredTopicBrief> = emptyList(),
    val discoveringBriefs: Boolean = false,
    val distillSessionId: String? = null,
    val distillHostId: String? = null,
    val distillTargetTopicId: String? = null,
    val distillLoading: Boolean = false,
    val distillApplying: Boolean = false,
    val distillResult: TopicExtractedUpdates? = null,
    val distillError: String? = null,
) {
    val isDistillOpen: Boolean
        get() = !distillSessionId.isNullOrBlank()
}

internal fun supportsTopicsForHost(
    viewerRole: ViewerRole,
    capabilities: Collection<String>,
): Boolean = viewerRole == ViewerRole.OWNER && WORK_TOPICS_CAPABILITY in capabilities

/**
 * Coordinates Work Topics RPC lifecycle, Inspector detail hydration, intent-scoped draft context
 * preview, and structured session-to-topic distillation without bloating [ConsoleStore].
 */
internal class TopicController(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<ConsoleUiState>,
    private val transportForHost: (String?) -> HubTransport,
    private val startCleanDraftInWorkspace: (path: String, hostId: String?) -> Unit,
) {
    private var inspectJob: Job? = null
    private var composeJob: Job? = null
    private var discoverJob: Job? = null
    private var distillJob: Job? = null
    private val dismissed = mutableMapOf<String, String>()

    fun dismissSuggestedChanges() {
        val sync = state.value.activeSuggestedTopicSync ?: return
        val key = hostScopedKey(sync.hostId, sync.sessionId)
        dismissed[key] = sync.preview.revision ?: return
        state.update { it.copy(topicsUi = it.topicsUi.copy(suggestedSync = null, rejectedSync = null)) }
    }

    fun applySuggestedChanges() {
        state.update { s ->
            val sync = s.activeSuggestedTopicSync ?: return@update s
            val key = hostScopedKey(sync.hostId, sync.sessionId)
            s.copy(topicsUi = s.topicsUi.copy(
                pendingSyncBySessionKey = s.topicsUi.pendingSyncBySessionKey + (key to sync),
                suggestedSync = null,
                rejectedSync = null,
            ))
        }
    }

    fun onHostTopicsUpdated(hubId: String, topics: List<TopicSummary>) {
        val prevList = state.value.topicsForHost(hubId)
        applyTopicsList(hubId, topics)
        val cur = state.value
        val inspectedId = cur.topicsUi.inspectedTopicId
        val inspectedHost = cur.topicsUi.inspectedTopicHostId ?: cur.effectiveActiveHostId
        if (inspectedId != null && (inspectedHost == null || inspectedHost == hubId)) {
            if (topics.none { it.id == inspectedId }) {
                closeTopicInspector()
            } else {
                refreshInspectedTopic(silent = true)
            }
        }
        val draft = cur.topicsUi.draftBinding
        if (
            draft != null &&
            draft.includeContext &&
            (draft.hostId == null || draft.hostId == hubId)
        ) {
            val updatedSummary = topics.firstOrNull { it.id == draft.topicId }
            val prevSummary = prevList.firstOrNull { it.id == draft.topicId }
            if (updatedSummary != null && updatedSummary != prevSummary) {
                loadDraftContextPreview(draft)
            }
        }
    }

    fun onHostSessionUpdated(hubId: String, session: SessionMeta) {
        val topicId = session.topicId?.takeIf { it.isNotBlank() } ?: return
        val cur = state.value
        val inspectedId = cur.topicsUi.inspectedTopicId ?: return
        val inspectedHost = cur.topicsUi.inspectedTopicHostId ?: cur.effectiveActiveHostId
        if (inspectedId != topicId || (inspectedHost != null && inspectedHost != hubId)) return
        val inspected = cur.topicsUi.inspectedTopic ?: return
        val existing = inspected.sessions.firstOrNull { it.id == session.id }
        val needsRefresh = existing == null ||
            existing.state != session.state ||
            existing.title != session.title ||
            existing.archived != session.archived ||
            existing.topicRole != session.topicRole
        if (needsRefresh) {
            val nextSessions = if (existing != null) {
                inspected.sessions.map { if (it.id == session.id) session else it }
            } else {
                listOf(session) + inspected.sessions
            }
            state.update { s ->
                val detail = s.topicsUi.inspectedTopic
                if (detail == null || detail.id != topicId) return@update s
                s.copy(
                    topicsUi = s.topicsUi.copy(
                        inspectedTopic = detail.copy(
                            sessions = nextSessions,
                            sessionCount = nextSessions.count { it.archived != true },
                        ),
                    ),
                )
            }
            refreshInspectedTopic(silent = true)
        }
    }

    fun refreshTopics(hostId: String? = null, includeArchived: Boolean = true) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        if (!state.value.hostSupportsTopics(targetHostId)) return
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(loading = true, errorText = null)) }
            try {
                val list = transportForHost(targetHostId).listTopics(includeArchived = includeArchived)
                applyTopicsList(targetHostId, list)
                state.update { it.copy(topicsUi = it.topicsUi.copy(loading = false)) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: RpcCallException) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            loading = false,
                            errorText = if (e.code == ErrorCode.METHOD_NOT_FOUND) null else e.message,
                        ),
                    )
                }
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            loading = false,
                            errorText = t.message ?: "刷新专题列表失败",
                        ),
                    )
                }
            }
        }
    }

    fun openTopicInspector(topicId: String, hostId: String? = null) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        inspectJob?.cancel()
        state.update { s ->
            val keepCached = s.topicsUi.inspectedTopic?.takeIf {
                it.id == topicId && (s.topicsUi.inspectedTopicHostId == targetHostId)
            }
            s.copy(
                topicsUi = s.topicsUi.copy(
                    inspectedTopicId = topicId,
                    inspectedTopicHostId = targetHostId,
                    inspectedTopic = keepCached,
                    inspectedTopicLoading = true,
                    inspectedTopicError = null,
                    errorText = null,
                ),
            )
        }
        inspectJob = scope.launch {
            try {
                val detail = transportForHost(targetHostId).getTopic(topicId)
                state.update { s ->
                    if (s.topicsUi.inspectedTopicId != topicId) return@update s
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            inspectedTopic = detail,
                            inspectedTopicLoading = false,
                            inspectedTopicError = null,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update { s ->
                    if (s.topicsUi.inspectedTopicId != topicId) return@update s
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            inspectedTopicLoading = false,
                            inspectedTopicError = t.message ?: "加载专题详情失败",
                        ),
                    )
                }
            }
        }
    }

    fun refreshInspectedTopic(silent: Boolean = false) {
        val ui = state.value.topicsUi
        val topicId = ui.inspectedTopicId ?: return
        val hostId = ui.inspectedTopicHostId ?: state.value.effectiveActiveHostId
        inspectJob?.cancel()
        if (!silent) {
            state.update { it.copy(topicsUi = it.topicsUi.copy(inspectedTopicLoading = true, inspectedTopicError = null)) }
        }
        inspectJob = scope.launch {
            try {
                val detail = transportForHost(hostId).getTopic(topicId)
                state.update { s ->
                    if (s.topicsUi.inspectedTopicId != topicId) return@update s
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            inspectedTopic = detail,
                            inspectedTopicLoading = false,
                            inspectedTopicError = null,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!silent) {
                    state.update { s ->
                        if (s.topicsUi.inspectedTopicId != topicId) return@update s
                        s.copy(
                            topicsUi = s.topicsUi.copy(
                                inspectedTopicLoading = false,
                                inspectedTopicError = t.message ?: "刷新专题失败",
                            ),
                        )
                    }
                }
            }
        }
    }

    fun closeTopicInspector() {
        inspectJob?.cancel()
        inspectJob = null
        state.update {
            it.copy(
                topicsUi = it.topicsUi.copy(
                    inspectedTopicId = null,
                    inspectedTopicHostId = null,
                    inspectedTopic = null,
                    inspectedTopicLoading = false,
                    inspectedTopicError = null,
                ),
            )
        }
    }

    fun toggleTopicCollapsed(topicId: String, hostId: String? = null) {
        val key = topicCollapseKey(hostId ?: state.value.effectiveActiveHostId, topicId)
        state.update { s ->
            val next = if (key in s.topicsUi.collapsedTopicKeys) {
                s.topicsUi.collapsedTopicKeys - key
            } else {
                s.topicsUi.collapsedTopicKeys + key
            }
            s.copy(topicsUi = s.topicsUi.copy(collapsedTopicKeys = next))
        }
    }

    fun expandTopic(topicId: String, hostId: String? = null) {
        val key = topicCollapseKey(hostId ?: state.value.effectiveActiveHostId, topicId)
        state.update { s ->
            if (key !in s.topicsUi.collapsedTopicKeys) return@update s
            s.copy(topicsUi = s.topicsUi.copy(collapsedTopicKeys = s.topicsUi.collapsedTopicKeys - key))
        }
    }

    fun toggleNoiseProjectExpanded(projectKey: String) {
        state.update { s ->
            val next = if (projectKey in s.topicsUi.expandedNoiseProjectKeys) {
                s.topicsUi.expandedNoiseProjectKeys - projectKey
            } else {
                s.topicsUi.expandedNoiseProjectKeys + projectKey
            }
            s.copy(topicsUi = s.topicsUi.copy(expandedNoiseProjectKeys = next))
        }
    }

    fun createTopic(
        title: String,
        primaryWorkspace: String,
        goal: String? = null,
        briefPath: String? = null,
        linkedWorkspaces: List<String>? = null,
        pinned: Boolean = false,
        bindSessionId: String? = null,
        bindRole: TopicRole? = null,
        hostId: String? = null,
        onCreated: ((TopicDetail) -> Unit)? = null,
    ) {
        val cleanTitle = title.trim()
        val cleanWs = primaryWorkspace.trim()
        if (cleanTitle.isEmpty() || cleanWs.isEmpty()) return
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null, noticeText = null)) }
            try {
                val transport = transportForHost(targetHostId)
                val result = transport.createTopic(
                    TopicCreateParams(
                        title = cleanTitle,
                        goal = goal?.trim()?.takeIf { it.isNotEmpty() },
                        primaryWorkspace = cleanWs,
                        linkedWorkspaces = linkedWorkspaces?.map { it.trim() }?.filter { it.isNotEmpty() }?.takeIf { it.isNotEmpty() },
                        briefPath = briefPath?.trim()?.takeIf { it.isNotEmpty() },
                        pinned = pinned.takeIf { it },
                        sessionIds = bindSessionId?.let { listOf(it) },
                    ),
                )
                applyTopicsList(targetHostId, result.topics)
                if (!bindSessionId.isNullOrBlank()) {
                    val effectiveRole = bindRole ?: TopicRole.MAIN
                    val bound = try {
                        transport.bindSessionToTopic(bindSessionId, result.topic.id, effectiveRole)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    if (bound != null) {
                        applySessionUpdate(targetHostId, bound.session)
                        applyTopicsList(targetHostId, bound.topics)
                    }
                }
                val finalDetail = if (!bindSessionId.isNullOrBlank()) {
                    try {
                        transport.getTopic(result.topic.id)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        result.topic
                    }
                } else {
                    result.topic
                }
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            inspectedTopicId = finalDetail.id,
                            inspectedTopicHostId = targetHostId,
                            inspectedTopic = finalDetail,
                            inspectedTopicLoading = false,
                            noticeText = "已创建专题「${finalDetail.title}」",
                        ),
                    )
                }
                onCreated?.invoke(finalDetail)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            errorText = t.message ?: "创建专题失败",
                        ),
                    )
                }
            }
        }
    }

    fun updateTopic(
        topicId: String,
        title: String? = null,
        goal: String? = null,
        primaryWorkspace: String? = null,
        linkedWorkspaces: List<String>? = null,
        briefPath: String? = null,
        clearBriefPath: Boolean? = null,
        briefContent: String? = null,
        status: TopicStatus? = null,
        pinned: Boolean? = null,
        links: List<TopicExternalLink>? = null,
        hostId: String? = null,
        noticeOverride: String? = null,
        onUpdated: ((TopicDetail) -> Unit)? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).updateTopic(
                    TopicUpdateParams(
                        topicId = topicId,
                        title = title?.trim()?.takeIf { it.isNotEmpty() },
                        goal = goal,
                        primaryWorkspace = primaryWorkspace?.trim()?.takeIf { it.isNotEmpty() },
                        linkedWorkspaces = linkedWorkspaces,
                        briefPath = briefPath?.trim()?.takeIf { it.isNotEmpty() },
                        clearBriefPath = clearBriefPath,
                        briefContent = briefContent,
                        status = status,
                        pinned = pinned,
                        links = links,
                    ),
                )
                applyTopicsList(targetHostId, res.topics)
                state.update { s ->
                    val nextInspected = if (s.topicsUi.inspectedTopicId == topicId) res.topic else s.topicsUi.inspectedTopic
                    val nextDraft = s.topicsUi.draftBinding?.let { b ->
                        if (b.topicId == topicId) {
                            b.copy(
                                topicTitle = res.topic.title,
                                primaryWorkspace = res.topic.primaryWorkspace,
                            )
                        } else {
                            b
                        }
                    }
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopic = nextInspected,
                            draftBinding = nextDraft,
                            noticeText = noticeOverride ?: when {
                                status == TopicStatus.ARCHIVED -> "已归档专题「${res.topic.title}」"
                                status == TopicStatus.ACTIVE -> "已恢复专题「${res.topic.title}」"
                                pinned == true -> "已置顶专题「${res.topic.title}」"
                                pinned == false -> "已取消置顶"
                                else -> "已保存专题更新"
                            },
                        ),
                    )
                }
                onUpdated?.invoke(res.topic)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            errorText = t.message ?: "更新专题失败",
                        ),
                    )
                }
            }
        }
    }

    fun saveTopicBrief(
        topicId: String,
        briefContent: String,
        hostId: String? = null,
        noticeOverride: String? = null,
        onSaved: ((TopicDetail) -> Unit)? = null,
    ) {
        updateTopic(
            topicId = topicId,
            briefContent = briefContent,
            hostId = hostId,
            noticeOverride = noticeOverride ?: "已保存专题简报",
            onUpdated = onSaved,
        )
    }

    /**
     * Non-destructive copy: appends legacy structured decisions / items / links onto the topic's
     * Markdown brief while keeping original structured records intact and readable.
     */
    fun consolidateLegacyTrackedToBrief(
        detail: TopicDetail,
        hostId: String? = null,
        onConsolidated: ((TopicDetail) -> Unit)? = null,
    ) {
        val merged = buildConsolidatedTopicBriefMarkdown(detail)
        saveTopicBrief(
            topicId = detail.id,
            briefContent = merged,
            hostId = hostId,
            noticeOverride = "已将历史待跟进复制到专题简报（原记录保留可读）",
            onSaved = onConsolidated,
        )
    }

    fun deleteTopic(topicId: String, hostId: String? = null, onDeleted: (() -> Unit)? = null) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).deleteTopic(topicId)
                applyTopicsList(targetHostId, res.topics)
                clearSessionsTopicBinding(targetHostId, topicId)
                state.update { s ->
                    val closingInspected = s.topicsUi.inspectedTopicId == topicId
                    val clearingDraft = s.topicsUi.draftBinding?.topicId == topicId
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopicId = if (closingInspected) null else s.topicsUi.inspectedTopicId,
                            inspectedTopicHostId = if (closingInspected) null else s.topicsUi.inspectedTopicHostId,
                            inspectedTopic = if (closingInspected) null else s.topicsUi.inspectedTopic,
                            draftBinding = if (clearingDraft) null else s.topicsUi.draftBinding,
                            noticeText = "已删除专题，原会话已保留为独立会话",
                        ),
                    )
                }
                onDeleted?.invoke()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            errorText = t.message ?: "删除专题失败",
                        ),
                    )
                }
            }
        }
    }

    fun bindSessionToTopic(
        sessionId: String,
        topicId: String?,
        role: TopicRole? = null,
        clearRole: Boolean = false,
        hostId: String? = null,
        onDone: (() -> Unit)? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).bindSessionToTopic(
                    sessionId = sessionId,
                    topicId = topicId,
                    role = role,
                    clearRole = clearRole.takeIf { it },
                )
                applySessionUpdate(targetHostId, res.session)
                applyTopicsList(targetHostId, res.topics)
                val targetName = topicId?.let { id -> res.topics.firstOrNull { it.id == id }?.title }
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            noticeText = if (targetName != null) {
                                "已归入专题「$targetName」"
                            } else {
                                "已移出专题，恢复为独立会话"
                            },
                        ),
                    )
                }
                if (state.value.topicsUi.inspectedTopicId != null) {
                    refreshInspectedTopic(silent = true)
                }
                onDone?.invoke()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            busy = false,
                            errorText = t.message ?: "更新会话所属专题失败",
                        ),
                    )
                }
            }
        }
    }

    fun upsertDecision(
        topicId: String,
        input: TopicDecisionInput,
        hostId: String? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).upsertTopicDecision(topicId, input)
                applyTopicsList(targetHostId, res.topics)
                state.update { s ->
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopic = if (s.topicsUi.inspectedTopicId == topicId) res.topic else s.topicsUi.inspectedTopic,
                            noticeText = if (input.id == null) "已记录决策" else "已更新决策",
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(topicsUi = it.topicsUi.copy(busy = false, errorText = t.message ?: "保存决策失败"))
                }
            }
        }
    }

    fun deleteDecision(topicId: String, decisionId: String, hostId: String? = null) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).deleteTopicDecision(topicId, decisionId)
                applyTopicsList(targetHostId, res.topics)
                state.update { s ->
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopic = if (s.topicsUi.inspectedTopicId == topicId) res.topic else s.topicsUi.inspectedTopic,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(topicsUi = it.topicsUi.copy(busy = false, errorText = t.message ?: "删除决策失败"))
                }
            }
        }
    }

    fun upsertItem(
        topicId: String,
        input: TopicItemInput,
        hostId: String? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).upsertTopicItem(topicId, input)
                applyTopicsList(targetHostId, res.topics)
                val unlockedCount = res.unlockedItemIds.size
                state.update { s ->
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopic = if (s.topicsUi.inspectedTopicId == topicId) res.topic else s.topicsUi.inspectedTopic,
                            noticeText = when {
                                unlockedCount > 0 -> "已更新，并自动解锁 $unlockedCount 项后续待跟进"
                                input.id == null -> "已添加待跟进"
                                else -> "已更新待跟进状态"
                            },
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(topicsUi = it.topicsUi.copy(busy = false, errorText = t.message ?: "保存待跟进失败"))
                }
            }
        }
    }

    fun deleteItem(topicId: String, itemId: String, hostId: String? = null) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(busy = true, errorText = null)) }
            try {
                val res = transportForHost(targetHostId).deleteTopicItem(topicId, itemId)
                applyTopicsList(targetHostId, res.topics)
                state.update { s ->
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            busy = false,
                            inspectedTopic = if (s.topicsUi.inspectedTopicId == topicId) res.topic else s.topicsUi.inspectedTopic,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(topicsUi = it.topicsUi.copy(busy = false, errorText = t.message ?: "删除待跟进失败"))
                }
            }
        }
    }

    fun discoverBriefs(workspacePath: String?, hostId: String? = null) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        if (!state.value.hostSupportsTopics(targetHostId)) return
        discoverJob?.cancel()
        state.update {
            it.copy(
                topicsUi = it.topicsUi.copy(
                    discoveringBriefs = true,
                    discoveredBriefs = emptyList(),
                ),
            )
        }
        discoverJob = scope.launch {
            try {
                val briefs = transportForHost(targetHostId).discoverTopicBriefs(workspacePath)
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            discoveringBriefs = false,
                            discoveredBriefs = briefs,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                state.update {
                    it.copy(topicsUi = it.topicsUi.copy(discoveringBriefs = false))
                }
            }
        }
    }

    fun startNewDraftInTopic(
        topic: TopicSummary,
        hostId: String? = null,
        intent: TopicIntent = TopicIntent.GENERAL,
        role: TopicRole? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        startCleanDraftInWorkspace(topic.primaryWorkspace, targetHostId)
        val binding = DraftTopicBinding(
            topicId = topic.id,
            topicTitle = topic.title,
            hostId = targetHostId,
            primaryWorkspace = topic.primaryWorkspace,
            intent = intent,
            role = role,
            includeContext = true,
            previewLoading = true,
        )
        state.update { s ->
            s.copy(topicsUi = s.topicsUi.copy(draftBinding = binding))
        }
        loadDraftContextPreview(binding)
    }

    fun setDraftTopicRole(role: TopicRole?) {
        val cur = state.value.topicsUi.draftBinding ?: return
        state.update { it.copy(topicsUi = it.topicsUi.copy(draftBinding = cur.copy(role = role))) }
    }

    fun setDraftTopicIncludeContext(include: Boolean) {
        val cur = state.value.topicsUi.draftBinding ?: return
        val next = cur.copy(includeContext = include)
        state.update { it.copy(topicsUi = it.topicsUi.copy(draftBinding = next)) }
        if (include && next.preview == null && !next.previewLoading) {
            loadDraftContextPreview(next.copy(previewLoading = true))
        }
    }

    fun clearDraftTopicBinding() {
        composeJob?.cancel()
        composeJob = null
        state.update { s ->
            if (s.topicsUi.draftBinding == null) return@update s
            s.copy(topicsUi = s.topicsUi.copy(draftBinding = null))
        }
    }

    private fun loadDraftContextPreview(binding: DraftTopicBinding) {
        composeJob?.cancel()
        composeJob = scope.launch {
            try {
                val preview = transportForHost(binding.hostId).composeTopicContext(
                    topicId = binding.topicId,
                    intent = binding.intent,
                    includeBrief = true,
                )
                state.update { s ->
                    val cur = s.topicsUi.draftBinding
                    if (cur == null || cur.topicId != binding.topicId || cur.intent != binding.intent) {
                        return@update s
                    }
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            draftBinding = cur.copy(
                                preview = preview,
                                previewLoading = false,
                                previewError = null,
                            ),
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update { s ->
                    val cur = s.topicsUi.draftBinding
                    if (cur == null || cur.topicId != binding.topicId) return@update s
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            draftBinding = cur.copy(
                                previewLoading = false,
                                previewError = t.message ?: "装配上下文预览失败",
                            ),
                        ),
                    )
                }
            }
        }
    }

    fun openDistillDialog(
        sessionId: String,
        hostId: String? = null,
        targetTopicId: String? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        val hostTopics = state.value.topicsForHost(targetHostId).filter { it.status == TopicStatus.ACTIVE }
        val resolvedTopicId = targetTopicId?.takeIf { id -> hostTopics.any { it.id == id } }
            ?: hostTopics.firstOrNull()?.id
        distillJob?.cancel()
        state.update {
            it.copy(
                topicsUi = it.topicsUi.copy(
                    distillSessionId = sessionId,
                    distillHostId = targetHostId,
                    distillTargetTopicId = resolvedTopicId,
                    distillLoading = resolvedTopicId != null,
                    distillApplying = false,
                    distillResult = null,
                    distillError = null,
                ),
            )
        }
        if (resolvedTopicId != null) {
            fetchDistillPreview(sessionId, targetHostId, resolvedTopicId)
        }
    }

    fun selectDistillTargetTopic(topicId: String) {
        val ui = state.value.topicsUi
        val sid = ui.distillSessionId ?: return
        val hostId = ui.distillHostId ?: state.value.effectiveActiveHostId
        distillJob?.cancel()
        state.update {
            it.copy(
                topicsUi = it.topicsUi.copy(
                    distillTargetTopicId = topicId,
                    distillLoading = true,
                    distillResult = null,
                    distillError = null,
                ),
            )
        }
        fetchDistillPreview(sid, hostId, topicId)
    }

    private fun fetchDistillPreview(sessionId: String, hostId: String?, topicId: String) {
        distillJob = scope.launch {
            try {
                val res = transportForHost(hostId).extractTopicUpdates(topicId = topicId, sessionId = sessionId)
                state.update { s ->
                    if (s.topicsUi.distillSessionId != sessionId || s.topicsUi.distillTargetTopicId != topicId) {
                        return@update s
                    }
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            distillLoading = false,
                            distillResult = res,
                            distillError = null,
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update { s ->
                    if (s.topicsUi.distillSessionId != sessionId) return@update s
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            distillLoading = false,
                            distillError = t.message ?: "提炼会话要点失败",
                        ),
                    )
                }
            }
        }
    }

    fun applyDistilledUpdates(
        topicId: String,
        decisions: List<TopicExtractedDecisionDraft>,
        items: List<TopicExtractedItemDraft>,
        alsoBindSession: Boolean = false,
        onApplied: (() -> Unit)? = null,
    ) {
        val ui = state.value.topicsUi
        val hostId = ui.distillHostId ?: state.value.effectiveActiveHostId
        val sessionId = ui.distillSessionId
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(distillApplying = true, distillError = null)) }
            try {
                val transport = transportForHost(hostId)
                var latestTopics: List<TopicSummary>? = null
                var latestDetail: TopicDetail? = null
                for (d in decisions) {
                    val r = transport.upsertTopicDecision(
                        topicId = topicId,
                        decision = TopicDecisionInput(
                            title = d.title,
                            summary = d.summary,
                            status = TopicDecisionStatus.NEEDS_CONFIRMATION,
                            rationale = d.rationale,
                            evidence = d.evidence,
                        ),
                    )
                    latestTopics = r.topics
                    latestDetail = r.topic
                }
                for (item in items) {
                    val r = transport.upsertTopicItem(
                        topicId = topicId,
                        item = TopicItemInput(
                            title = item.title,
                            summary = item.summary,
                            kind = item.kind,
                            priority = item.priority,
                            status = item.status,
                            waitingFor = item.waitingFor,
                            acceptanceCriteria = item.acceptanceCriteria,
                            evidence = item.evidence,
                        ),
                    )
                    latestTopics = r.topics
                    latestDetail = r.topic
                }
                if (alsoBindSession && !sessionId.isNullOrBlank()) {
                    val bound = transport.bindSessionToTopic(sessionId, topicId, role = null)
                    applySessionUpdate(hostId, bound.session)
                    latestTopics = bound.topics
                }
                if (latestTopics != null) {
                    applyTopicsList(hostId, latestTopics)
                }
                val writtenCount = decisions.size + items.size
                state.update { s ->
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            distillSessionId = null,
                            distillHostId = null,
                            distillTargetTopicId = null,
                            distillLoading = false,
                            distillApplying = false,
                            distillResult = null,
                            distillError = null,
                            inspectedTopic = if (s.topicsUi.inspectedTopicId == topicId && latestDetail != null) {
                                latestDetail
                            } else {
                                s.topicsUi.inspectedTopic
                            },
                            noticeText = if (writtenCount > 0) "已沉淀 $writtenCount 条要点到专题" else "已完成专题更新",
                        ),
                    )
                }
                onApplied?.invoke()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            distillApplying = false,
                            distillError = t.message ?: "写入专题失败",
                        ),
                    )
                }
            }
        }
    }

    fun closeDistillDialog() {
        distillJob?.cancel()
        distillJob = null
        state.update {
            it.copy(
                topicsUi = it.topicsUi.copy(
                    distillSessionId = null,
                    distillHostId = null,
                    distillTargetTopicId = null,
                    distillLoading = false,
                    distillApplying = false,
                    distillResult = null,
                    distillError = null,
                ),
            )
        }
    }

    fun syncTopicToSession(
        topicId: String,
        sessionId: String,
        hostId: String? = null,
        intent: TopicIntent = TopicIntent.GENERAL,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        val storageKey = hostScopedKey(targetHostId, sessionId)
        scope.launch {
            state.update { it.copy(topicsUi = it.topicsUi.copy(syncingSessionId = sessionId, errorText = null)) }
            try {
                val transport = transportForHost(targetHostId)
                val preview = if (state.value.hostSupportsTopicChanges(targetHostId)) {
                    transport.previewTopicChanges(topicId, sessionId, intent)
                } else {
                    transport.syncTopicContextToSession(topicId, sessionId, intent).preview
                }?.takeIf { it.hasChanges != false }
                state.update { s ->
                    val nextMap = if (preview != null) {
                        s.topicsUi.pendingSyncBySessionKey + (
                            storageKey to PendingTopicSyncState(
                                topicId = topicId,
                                topicTitle = preview.topicTitle,
                                sessionId = sessionId,
                                hostId = targetHostId,
                                preview = preview,
                            )
                        )
                    } else {
                        s.topicsUi.pendingSyncBySessionKey - storageKey
                    }
                    s.copy(
                        topicsUi = s.topicsUi.copy(
                            syncingSessionId = null,
                            pendingSyncBySessionKey = nextMap,
                            rejectedSync = s.topicsUi.rejectedSync?.takeUnless {
                                it.hostId == targetHostId && it.sessionId == sessionId
                            },
                            noticeText = if (preview == null) "会话已同步，无新变化" else "下条消息将携带所选专题内容",
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                state.update {
                    it.copy(
                        topicsUi = it.topicsUi.copy(
                            syncingSessionId = null,
                            errorText = t.message ?: "同步专题上下文失败",
                        ),
                    )
                }
            }
        }
    }

    fun clearPendingTopicSync(
        topicId: String,
        sessionId: String,
        hostId: String? = null,
    ) {
        val targetHostId = hostId?.takeIf { it.isNotBlank() } ?: state.value.effectiveActiveHostId
        val storageKey = hostScopedKey(targetHostId, sessionId)
        val pending = state.value.topicsUi.pendingSyncBySessionKey[storageKey] ?: return
        pending.preview.revision?.let {
            dismissed[storageKey] = it
            consumeLocalPendingTopicSync(pending)
            return
        }
        scope.launch {
            try {
                transportForHost(targetHostId).syncTopicContextToSession(topicId, sessionId, clear = true)
                consumeLocalPendingTopicSync(pending)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                state.update { it.copy(topicsUi = it.topicsUi.copy(errorText = "取消同步失败，请重试")) }
            }
        }
    }

    fun consumeLocalPendingTopicSync(expected: PendingTopicSyncState, requestPreview: Boolean = false) {
        val key = hostScopedKey(expected.hostId, expected.sessionId)
        state.update { s ->
            // A slow acknowledgement must not clear a later choice, even of the same revision.
            if (s.topicsUi.pendingSyncBySessionKey[key] !== expected) return@update s
            s.copy(
                topicsUi = s.topicsUi.copy(
                    pendingSyncBySessionKey = s.topicsUi.pendingSyncBySessionKey - key,
                    rejectedSync = if (requestPreview) expected else s.topicsUi.rejectedSync,
                ),
            )
        }
    }

    fun clearFeedback() {
        state.update {
            it.copy(topicsUi = it.topicsUi.copy(noticeText = null, errorText = null))
        }
    }

    private fun applyTopicsList(hostId: String?, topics: List<TopicSummary>) {
        state.update { s ->
            val activeHostId = s.effectiveActiveHostId
            val isSameHost = hostId.isNullOrBlank() || hostId == activeHostId
            val nextConnected = if (!hostId.isNullOrBlank() && hostId in s.connectedHosts) {
                val entry = s.connectedHosts.getValue(hostId)
                s.connectedHosts + (hostId to entry.copy(topics = topics))
            } else {
                s.connectedHosts
            }
            s.copy(
                topics = if (isSameHost) topics else s.topics,
                connectedHosts = nextConnected,
            )
        }
    }

    private fun applySessionUpdate(hostId: String?, updated: SessionMeta) {
        state.update { s ->
            val activeHostId = s.effectiveActiveHostId
            val isSameHost = hostId.isNullOrBlank() || hostId == activeHostId
            fun mergeList(list: List<SessionMeta>): List<SessionMeta> {
                val idx = list.indexOfFirst { it.id == updated.id }
                return if (idx >= 0) list.toMutableList().also { it[idx] = updated } else listOf(updated) + list
            }
            val nextConnected = if (!hostId.isNullOrBlank() && hostId in s.connectedHosts) {
                val entry = s.connectedHosts.getValue(hostId)
                s.connectedHosts + (hostId to entry.copy(sessions = mergeList(entry.sessions)))
            } else {
                s.connectedHosts
            }
            s.copy(
                sessions = if (isSameHost) mergeList(s.sessions) else s.sessions,
                connectedHosts = nextConnected,
            )
        }
    }

    private fun clearSessionsTopicBinding(hostId: String?, deletedTopicId: String) {
        state.update { s ->
            val activeHostId = s.effectiveActiveHostId
            val isSameHost = hostId.isNullOrBlank() || hostId == activeHostId
            fun strip(list: List<SessionMeta>): List<SessionMeta> = list.map { sess ->
                if (sess.topicId == deletedTopicId) sess.copy(topicId = null, topicRole = null, topicExcluded = true) else sess
            }
            val nextConnected = if (!hostId.isNullOrBlank() && hostId in s.connectedHosts) {
                val entry = s.connectedHosts.getValue(hostId)
                s.connectedHosts + (hostId to entry.copy(sessions = strip(entry.sessions)))
            } else {
                s.connectedHosts
            }
            s.copy(
                sessions = if (isSameHost) strip(s.sessions) else s.sessions,
                connectedHosts = nextConnected,
            )
        }
    }
}

private val WHITESPACE_RUN = Regex("\\s+")

internal fun formatTopicEvidenceRef(ref: TopicEvidenceRef): String {
    val title = ref.sessionTitle?.replace(WHITESPACE_RUN, " ")?.trim().orEmpty()
    val sid = ref.sessionId.trim()
    val sessionPart = when {
        title.isNotEmpty() && sid.isNotEmpty() && sid != title -> "$title ($sid)"
        title.isNotEmpty() -> title
        else -> sid
    }
    val seqPart = ref.messageSeq?.let { "#$it" }.orEmpty()
    val notePart = ref.note?.replace(WHITESPACE_RUN, " ")?.trim().orEmpty()
    val head = "$sessionPart$seqPart".trim()
    return when {
        head.isNotEmpty() && notePart.isNotEmpty() -> "$head：$notePart"
        head.isNotEmpty() -> head
        else -> notePart
    }
}

private fun formatTopicEvidenceSuffix(evidence: List<TopicEvidenceRef>): String {
    val parts = evidence.map(::formatTopicEvidenceRef).filter { it.isNotEmpty() }
    return if (parts.isNotEmpty()) " · 出处：${parts.joinToString("；")}" else ""
}

internal fun buildLegacyTopicMarkdownSections(detail: TopicDetail): String {
    val sections = mutableListOf<String>()
    if (detail.decisions.isNotEmpty()) {
        val decisionTitleById = detail.decisions.associate { it.id to it.title }
        val lines = detail.decisions.map { d ->
            val tag = topicDecisionStatusLabel(d.status)
            val rationale = d.rationale?.trim()?.takeIf { it.isNotEmpty() }?.let { "（依据：$it）" }.orEmpty()
            val replacedBy = d.supersededById?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { decisionTitleById[it] ?: it }
                ?.let { " · 已被「$it」取代" }
                .orEmpty()
            val evidenceNote = formatTopicEvidenceSuffix(d.evidence)
            "- [$tag] **${d.title}**：${d.summary}$rationale$replacedBy$evidenceNote"
        }
        sections += "## 关键决策\n${lines.joinToString("\n")}"
    }
    if (detail.items.isNotEmpty()) {
        val titleById = detail.items.associate { it.id to it.title }
        val lines = detail.items.map { it ->
            val box = if (it.status == TopicItemStatus.DONE) "[x]" else "[ ]"
            val prio = it.priority.name
            val st = topicItemStatusLabel(it.status)
            val summary = it.summary?.trim()?.takeIf { s -> s.isNotEmpty() }?.let { s -> " — $s" }.orEmpty()
            val blockers = it.blockedByIds
                .map { id -> titleById[id] ?: id }
                .filter { s -> s.isNotBlank() }
                .joinToString("、")
            val blockerNote = if (blockers.isNotEmpty()) " · 依赖：$blockers" else ""
            val waitNote = it.waitingFor?.trim()?.takeIf { w -> w.isNotEmpty() }?.let { w -> " · 等待：$w" }.orEmpty()
            val acceptNote = it.acceptanceCriteria?.trim()?.takeIf { a -> a.isNotEmpty() }?.let { a -> " · 验收：$a" }.orEmpty()
            val evidenceNote = formatTopicEvidenceSuffix(it.evidence)
            "- $box [$prio/$st] **${it.title}**$summary$blockerNote$waitNote$acceptNote$evidenceNote"
        }
        sections += "## 待跟进事项\n${lines.joinToString("\n")}"
    }
    if (detail.links.isNotEmpty()) {
        val lines = detail.links.map { l -> "- [${l.label}](${l.url})" }
        sections += "## 关联资料\n${lines.joinToString("\n")}"
    }
    return sections.joinToString("\n\n")
}

/**
 * Formats all legacy structured decisions / items / links (including blockers, external waiting
 * reasons, acceptance criteria, and evidence provenance) into Markdown and idempotently appends
 * them onto the existing brief without clearing the underlying legacy records.
 */
internal fun buildConsolidatedTopicBriefMarkdown(detail: TopicDetail): String {
    val existing = detail.briefContent?.trimEnd().orEmpty()
    val legacySections = buildLegacyTopicMarkdownSections(detail)
    if (existing.isBlank()) {
        val parts = mutableListOf("# ${detail.title}")
        detail.goal?.trim()?.takeIf { it.isNotEmpty() }?.let { parts += "> $it" }
        if (legacySections.isNotEmpty()) parts += legacySections
        return "${parts.joinToString("\n\n")}\n"
    }
    if (legacySections.isBlank() || existing.contains(legacySections)) {
        return "$existing\n"
    }
    return "$existing\n\n$legacySections\n"
}
