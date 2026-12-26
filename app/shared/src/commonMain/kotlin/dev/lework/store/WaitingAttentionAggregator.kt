package dev.lework.store

import dev.lework.protocol.AutomationRun
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState

internal enum class WaitingAttentionKind {
    SESSION_APPROVAL,
    AUTOMATION_REVIEW,
    AUTOMATION_INBOX_SUMMARY,
}

/**
 * A single actionable item currently waiting on user input or review across connected Lework Hub hosts.
 */
internal data class WaitingAttentionItem(
    val compositeId: String,
    val kind: WaitingAttentionKind,
    val hostId: String,
    val hostDisplayName: String,
    val hostIsOnline: Boolean,
    val title: String,
    val subtitle: String? = null,
    val engineId: String? = null,
    val sessionId: String? = null,
    val runId: String? = null,
    val automationId: String? = null,
    val sortTimestampMs: Long = 0L,
)

/**
 * Remembers where the user was working before jumping into the waiting-attention triage loop,
 * so chaining through multiple approvals/reviews always offers a one-click return back to original work.
 */
internal data class WaitingTriageOrigin(
    val hostId: String?,
    val sessionId: String?,
    val title: String,
    val hostDisplayName: String? = null,
)

/**
 * Shown when the user is currently viewing the session belonging to an unreviewed automation run,
 * letting them mark that run reviewed directly from the workspace without reopening the Automations sheet.
 */
internal data class ActiveAutomationReviewBanner(
    val hostId: String,
    val hostDisplayName: String,
    val hostIsOnline: Boolean,
    val runId: String,
    val automationName: String,
    val summary: String?,
    val sessionId: String,
    val isBusy: Boolean = false,
)

internal data class WaitingAttentionSnapshot(
    val items: List<WaitingAttentionItem> = emptyList(),
    val activeSessionReviewRun: ActiveAutomationReviewBanner? = null,
    val isCurrentSessionWaiting: Boolean = false,
    val showHostBadges: Boolean = false,
    val returnOrigin: WaitingTriageOrigin? = null,
) {
    val topItem: WaitingAttentionItem?
        get() = items.firstOrNull()

    val approvalCount: Int
        get() = items.count { it.kind == WaitingAttentionKind.SESSION_APPROVAL }

    val automationReviewCount: Int
        get() = items.count { it.kind != WaitingAttentionKind.SESSION_APPROVAL }

    val hasAnyActionableWork: Boolean
        get() = items.isNotEmpty() || activeSessionReviewRun != null

    val canShowReturnToOrigin: Boolean
        get() = returnOrigin != null

    val isVisible: Boolean
        get() = hasAnyActionableWork || canShowReturnToOrigin
}

private data class AttentionHostBucket(
    val hubId: String,
    val displayName: String,
    val isOnline: Boolean,
    val sessions: List<SessionMeta>,
    val automationRuns: List<AutomationRun>,
    val automationInboxCount: Int,
)

private fun collectAttentionHosts(state: ConsoleUiState): List<AttentionHostBucket> {
    val ordered = state.orderedConnectedHosts
    if (ordered.isNotEmpty()) {
        return ordered.map { host ->
            val resolvedName = state.hostDisplayNameFor(host.hubId)
                ?.takeIf { it.isNotBlank() }
                ?: host.displayName.takeIf { it.isNotBlank() }
                ?: host.hub.name.takeIf { it.isNotBlank() }
                ?: host.hubId
            AttentionHostBucket(
                hubId = host.hubId,
                displayName = resolvedName,
                isOnline = host.isOnline,
                sessions = host.sessions,
                automationRuns = host.automationRuns,
                automationInboxCount = host.automationInboxCount,
            )
        }
    }

    val hasSingleHostContext = state.hub != null ||
        state.sessions.isNotEmpty() ||
        state.automationRuns.isNotEmpty() ||
        state.automationInboxCount > 0 ||
        state.connectionStatus == ConnectionStatus.CONNECTED ||
        state.connectionStatus == ConnectionStatus.RECONNECTING
    if (!hasSingleHostContext) return emptyList()

    val fallbackHostId = state.effectiveActiveHostId ?: state.hub?.id.orEmpty()
    return listOf(
        AttentionHostBucket(
            hubId = fallbackHostId,
            displayName = state.activeHostDisplayName,
            isOnline = state.connectionStatus == ConnectionStatus.CONNECTED,
            sessions = state.sessions,
            automationRuns = state.automationRuns,
            automationInboxCount = state.automationInboxCount,
        ),
    )
}

internal fun captureWaitingTriageOrigin(
    state: ConsoleUiState,
    existingOrigin: WaitingTriageOrigin? = null,
): WaitingTriageOrigin? {
    val reconciledExisting = reconcileWaitingTriageOrigin(state, existingOrigin)
    if (reconciledExisting != null) return reconciledExisting

    val activeHostId = state.effectiveActiveHostId?.trim()?.takeIf { it.isNotEmpty() }
    val showHostName = state.orderedConnectedHosts.size > 1
    val hostLabel = if (showHostName) state.activeHostDisplayName.takeIf { it.isNotBlank() } else null

    val activeId = state.activeSessionId?.trim()?.takeIf { it.isNotEmpty() }
    if (activeId != null) {
        val activeSess = state.activeSession?.takeIf { it.id == activeId }
        val title = activeSess?.title?.trim()?.takeIf { it.isNotEmpty() } ?: "上一会话"
        return WaitingTriageOrigin(
            hostId = activeHostId,
            sessionId = activeId,
            title = title,
            hostDisplayName = hostLabel,
        )
    }

    if (state.draftPreviewFor(null, activeHostId) != null) {
        return WaitingTriageOrigin(
            hostId = activeHostId,
            sessionId = null,
            title = "新会话草稿",
            hostDisplayName = hostLabel,
        )
    }

    return null
}

internal fun reconcileWaitingTriageOrigin(
    state: ConsoleUiState,
    origin: WaitingTriageOrigin?,
): WaitingTriageOrigin? {
    if (origin == null) return null
    if (
        state.connectionStatus == ConnectionStatus.NEEDS_AUTH ||
        state.connectionStatus == ConnectionStatus.DISCOVERING ||
        state.connectionStatus == ConnectionStatus.ERROR
    ) {
        return null
    }

    val originHostId = origin.hostId?.trim()?.takeIf { it.isNotEmpty() }
    val activeHostId = state.effectiveActiveHostId?.trim()?.takeIf { it.isNotEmpty() }

    if (origin.sessionId == null) {
        val alreadyOnOriginDraft = state.activeSessionId == null &&
            (originHostId == null || activeHostId == null || originHostId == activeHostId)
        if (alreadyOnOriginDraft) return null
        if (state.draftPreviewFor(null, originHostId) == null) return null
        val refreshedHostName = if (state.orderedConnectedHosts.size > 1 && originHostId != null) {
            state.hostDisplayNameFor(originHostId) ?: origin.hostDisplayName
        } else {
            null
        }
        return origin.copy(hostDisplayName = refreshedHostName)
    }

    if (state.isActiveSession(origin.sessionId, originHostId)) {
        return null
    }

    val hostSessions = if (originHostId != null && state.connectedHosts.isNotEmpty()) {
        val host = state.connectedHosts[originHostId] ?: return null
        host.sessions
    } else {
        state.sessions
    }
    val matchedSession = hostSessions.firstOrNull { it.id == origin.sessionId } ?: return null
    val refreshedTitle = matchedSession.title.trim().takeIf { it.isNotEmpty() } ?: origin.title
    val refreshedHostName = if (state.orderedConnectedHosts.size > 1 && originHostId != null) {
        state.hostDisplayNameFor(originHostId) ?: origin.hostDisplayName
    } else {
        null
    }
    return origin.copy(
        title = refreshedTitle,
        hostDisplayName = refreshedHostName,
    )
}

internal fun resolveWaitingAttentionSnapshot(
    state: ConsoleUiState,
    rawOrigin: WaitingTriageOrigin? = null,
): WaitingAttentionSnapshot {
    if (
        state.connectionStatus == ConnectionStatus.NEEDS_AUTH ||
        state.connectionStatus == ConnectionStatus.DISCOVERING ||
        state.connectionStatus == ConnectionStatus.ERROR
    ) {
        return WaitingAttentionSnapshot()
    }

    val hosts = collectAttentionHosts(state)
    if (hosts.isEmpty()) {
        return WaitingAttentionSnapshot()
    }

    val showHostBadges = hosts.size > 1
    val activeSess = state.activeSession?.takeIf { it.id == state.activeSessionId }
    val isCurrentSessionWaiting = activeSess?.state == SessionState.WAITING_PERMISSION

    val items = mutableListOf<WaitingAttentionItem>()
    val seenApprovalSessionKeys = HashSet<String>()
    var activeSessionReviewRun: ActiveAutomationReviewBanner? = null

    for (host in hosts) {
        val hostIdOrNull = host.hubId.takeIf { it.isNotBlank() }

        for (sess in host.sessions) {
            if (sess.archived || sess.state != SessionState.WAITING_PERMISSION) continue
            val sessionKey = hostScopedKey(host.hubId, sess.id)
            seenApprovalSessionKeys.add(sessionKey)
            if (state.isActiveSession(sess.id, hostIdOrNull)) {
                continue
            }
            val detail = sess.liveStatusText?.trim()?.takeIf { it.isNotEmpty() }
                ?: projectDirectoryShortLabel(
                    sess.worktree?.baseRepoPath ?: sess.cwd,
                    emptyFallback = "",
                ).takeIf { it.isNotEmpty() }
            items.add(
                WaitingAttentionItem(
                    compositeId = "perm:$sessionKey",
                    kind = WaitingAttentionKind.SESSION_APPROVAL,
                    hostId = host.hubId,
                    hostDisplayName = host.displayName,
                    hostIsOnline = host.isOnline,
                    title = sess.title.trim().ifEmpty { "待审批会话" },
                    subtitle = detail,
                    engineId = sess.engineId,
                    sessionId = sess.id,
                    sortTimestampMs = sess.updatedAt,
                ),
            )
        }

        val unreviewedRuns = host.automationRuns
            .filter { it.needsReview && it.reviewedAt == null }
            .sortedByDescending { it.finishedAt ?: it.startedAt }

        var accountedRunsForHost = 0
        for (run in unreviewedRuns) {
            accountedRunsForHost++
            val runSessionId = run.sessionId?.trim()?.takeIf { it.isNotEmpty() }
            val runSessionKey = runSessionId?.let { hostScopedKey(host.hubId, it) }
            if (runSessionKey != null && runSessionKey in seenApprovalSessionKeys) {
                continue
            }

            if (runSessionId != null && state.isActiveSession(runSessionId, hostIdOrNull)) {
                if (activeSessionReviewRun == null) {
                    val runComposite = hostScopedKey(host.hubId, run.id)
                    activeSessionReviewRun = ActiveAutomationReviewBanner(
                        hostId = host.hubId,
                        hostDisplayName = host.displayName,
                        hostIsOnline = host.isOnline,
                        runId = run.id,
                        automationName = run.automationName.trim().ifEmpty { "定时任务" },
                        summary = run.summary?.trim()?.takeIf { it.isNotEmpty() }
                            ?: run.error?.trim()?.takeIf { it.isNotEmpty() },
                        sessionId = runSessionId,
                        isBusy = state.automationActionBusyId == runComposite ||
                            state.automationActionBusyId == run.id,
                    )
                }
                continue
            }

            val runKey = hostScopedKey(host.hubId, run.id)
            items.add(
                WaitingAttentionItem(
                    compositeId = "auto:$runKey",
                    kind = WaitingAttentionKind.AUTOMATION_REVIEW,
                    hostId = host.hubId,
                    hostDisplayName = host.displayName,
                    hostIsOnline = host.isOnline,
                    title = run.automationName.trim().ifEmpty { "定时任务结果" },
                    subtitle = run.summary?.trim()?.takeIf { it.isNotEmpty() }
                        ?: run.error?.trim()?.takeIf { it.isNotEmpty() },
                    engineId = run.engineId,
                    sessionId = runSessionId,
                    runId = run.id,
                    automationId = run.automationId,
                    sortTimestampMs = run.finishedAt ?: run.startedAt,
                ),
            )
        }

        val remainingUnlisted = (host.automationInboxCount - accountedRunsForHost).coerceAtLeast(0)
        if (remainingUnlisted > 0) {
            val summaryKey = host.hubId.ifBlank { "__active__" }
            items.add(
                WaitingAttentionItem(
                    compositeId = "auto_summary:$summaryKey",
                    kind = WaitingAttentionKind.AUTOMATION_INBOX_SUMMARY,
                    hostId = host.hubId,
                    hostDisplayName = host.displayName,
                    hostIsOnline = host.isOnline,
                    title = "定时任务待查看（$remainingUnlisted 条）",
                    subtitle = "点击打开定时任务收件箱查看详情",
                    sortTimestampMs = 0L,
                ),
            )
        }
    }

    val sortedItems = items.sortedWith(
        compareBy<WaitingAttentionItem> { if (it.hostIsOnline) 0 else 1 }
            .thenBy { itemPriorityRank(it.kind) }
            .thenByDescending { it.sortTimestampMs }
            .thenBy { it.compositeId },
    )

    val reconciledOrigin = reconcileWaitingTriageOrigin(state, rawOrigin)

    return WaitingAttentionSnapshot(
        items = sortedItems,
        activeSessionReviewRun = activeSessionReviewRun,
        isCurrentSessionWaiting = isCurrentSessionWaiting,
        showHostBadges = showHostBadges,
        returnOrigin = reconciledOrigin,
    )
}

private fun itemPriorityRank(kind: WaitingAttentionKind): Int = when (kind) {
    WaitingAttentionKind.SESSION_APPROVAL -> 0
    WaitingAttentionKind.AUTOMATION_REVIEW -> 1
    WaitingAttentionKind.AUTOMATION_INBOX_SUMMARY -> 2
}
