package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.PairedHost
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.epochMillis
import dev.lework.platform.signingExpiryRemainingHours
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.desktop.LeworkPinIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal data class MobileDrawerScrollTarget(
    val key: String,
    val lazyIndex: Int,
)

internal data class MobileDrawerScrollSyncKey(
    val activeSessionId: String?,
    val activeHostId: String?,
    val drawerShowArchived: Boolean,
    val drawerOnlyRunning: Boolean,
    val drawerOnlyUnread: Boolean,
    val sidebarGroupingMode: SidebarGroupingMode,
    val sidebarHostFilterId: String?,
)

internal class MobileDrawerScrollSyncState(
    var lastSyncedKey: MobileDrawerScrollSyncKey? = null,
    var wasDrawerVisible: Boolean = false,
)

internal fun resolveMobileDrawerActiveItemTarget(
    state: ConsoleUiState,
    isGroupedByProject: Boolean,
    collapsedGroupKeys: Set<String>,
    pinnedList: List<SidebarSessionItem>,
    waitingList: List<SidebarSessionItem>,
    projectGroups: List<SessionProjectGroup>,
    flatTimeList: List<SidebarSessionItem>,
    archivedList: List<SidebarSessionItem>,
    archivedGroups: List<SessionProjectGroup>,
    useHostSections: Boolean = false,
    hostSections: List<SessionHostSection> = emptyList(),
    archivedHostSections: List<SessionHostSection> = emptyList(),
): MobileDrawerScrollTarget? {
    if (state.activeSessionId == null) return null
    var index = 0
    if (state.drawerShowArchived) {
        // item(key = "hdr_archived_hint")
        index++
        if (archivedList.isEmpty()) {
            return null
        } else if (isGroupedByProject && useHostSections) {
            for (section in archivedHostSections) {
                val hostCollapsed = section.collapseKey in collapsedGroupKeys
                // item(key = "arch_host_${section.hostId}")
                index++
                if (hostCollapsed) continue
                for (group in section.projectGroups) {
                    val collapsed = group.key in collapsedGroupKeys
                    val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                    // item(key = "arch_grp_${group.key}")
                    index++
                    if (!collapsed) {
                        for (sess in group.sessions) {
                            if (state.isActiveSession(sess.id, groupHostId)) {
                                return MobileDrawerScrollTarget(
                                    key = "arch_${hostScopedKey(group.hostId, sess.id)}",
                                    lazyIndex = index,
                                )
                            }
                            index++
                        }
                    }
                }
            }
        } else if (isGroupedByProject) {
            for (group in archivedGroups) {
                val collapsed = group.key in collapsedGroupKeys
                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                // item(key = "arch_grp_${group.key}")
                index++
                if (!collapsed) {
                    for (sess in group.sessions) {
                        if (state.isActiveSession(sess.id, groupHostId)) {
                            return MobileDrawerScrollTarget(
                                key = "arch_${hostScopedKey(group.hostId, sess.id)}",
                                lazyIndex = index,
                            )
                        }
                        index++
                    }
                }
            }
        } else {
            for (item in archivedList) {
                val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                if (state.isActiveSession(item.session.id, itemHostId)) {
                    return MobileDrawerScrollTarget(
                        key = "arch_${item.compositeId}",
                        lazyIndex = index,
                    )
                }
                index++
            }
        }
        return null
    }

    val newDraftPreview = state.draftPreviewFor(null)
    val query = state.drawerSearchQuery.trim()
    if (
        newDraftPreview != null &&
        (query.isEmpty() || newDraftPreview.contains(query, ignoreCase = true) || "新会话草稿".contains(query))
    ) {
        // item(key = "drawer_new_session_draft_row")
        index++
    }

    if (pinnedList.isNotEmpty()) {
        // item(key = "hdr_pinned")
        index++
        for (item in pinnedList) {
            val itemHostId = item.hostId.takeIf { it.isNotBlank() }
            if (state.isActiveSession(item.session.id, itemHostId)) {
                return MobileDrawerScrollTarget(
                    key = "pin_${item.compositeId}",
                    lazyIndex = index,
                )
            }
            index++
        }
        // item(key = "sp_pinned")
        index++
    }

    if (waitingList.isNotEmpty()) {
        // item(key = "hdr_waiting")
        index++
        for (item in waitingList) {
            val itemHostId = item.hostId.takeIf { it.isNotBlank() }
            if (state.isActiveSession(item.session.id, itemHostId)) {
                return MobileDrawerScrollTarget(
                    key = "wait_${item.compositeId}",
                    lazyIndex = index,
                )
            }
            index++
        }
        // item(key = "sp_waiting")
        index++
    }

    val noMainItems = if (isGroupedByProject) projectGroups.isEmpty() else flatTimeList.isEmpty()
    if (!noMainItems || pinnedList.isEmpty() || state.drawerOnlyRunning) {
        // item(key = "hdr_history")
        index++
    }
    if (!state.workspaceActionError.isNullOrBlank() || !state.workspaceActionNotice.isNullOrBlank()) {
        // item(key = "workspace_action_feedback")
        index++
    }

    if (noMainItems && pinnedList.isEmpty() && waitingList.isEmpty()) {
        return null
    } else if (isGroupedByProject && useHostSections) {
        for (section in hostSections) {
            val hostCollapsed = section.collapseKey in collapsedGroupKeys
            // item(key = "host_${section.hostId}")
            index++
            if (hostCollapsed) continue
            for (group in section.projectGroups) {
                val collapsed = group.key in collapsedGroupKeys
                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                // item(key = "grp_${group.key}")
                index++
                if (!collapsed) {
                    val breakdown = group.topicBreakdown
                    if (breakdown != null && breakdown.hasTopics) {
                        for (entry in breakdown.entries) {
                            when (entry) {
                                is ProjectSidebarEntry.TopicEntry -> {
                                    index++
                                    if (!state.isTopicCollapsed(groupHostId, entry.group.topic.id)) {
                                        for (sess in entry.group.sessions) {
                                            if (state.isActiveSession(sess.id, groupHostId)) {
                                                return MobileDrawerScrollTarget(
                                                    key = hostScopedKey(group.hostId, sess.id),
                                                    lazyIndex = index,
                                                )
                                            }
                                            index++
                                        }
                                    }
                                }
                                is ProjectSidebarEntry.SessionEntry -> {
                                    val sess = entry.session
                                    if (state.isActiveSession(sess.id, groupHostId)) {
                                        return MobileDrawerScrollTarget(
                                            key = hostScopedKey(group.hostId, sess.id),
                                            lazyIndex = index,
                                        )
                                    }
                                    index++
                                }
                            }
                        }
                        if (breakdown.collapsibleNoiseSessions.isNotEmpty()) {
                            index++
                            if (state.isNoiseProjectExpanded(group.key)) {
                                for (sess in breakdown.collapsibleNoiseSessions) {
                                    if (state.isActiveSession(sess.id, groupHostId)) {
                                        return MobileDrawerScrollTarget(
                                            key = hostScopedKey(group.hostId, sess.id),
                                            lazyIndex = index,
                                        )
                                    }
                                    index++
                                }
                            }
                        }
                    } else {
                        for (sess in group.sessions) {
                            if (state.isActiveSession(sess.id, groupHostId)) {
                                return MobileDrawerScrollTarget(
                                    key = hostScopedKey(group.hostId, sess.id),
                                    lazyIndex = index,
                                )
                            }
                            index++
                        }
                    }
                }
            }
        }
    } else if (isGroupedByProject) {
        for (group in projectGroups) {
            val collapsed = group.key in collapsedGroupKeys
            val groupHostId = group.hostId.takeIf { it.isNotBlank() }
            // item(key = "grp_${group.key}")
            index++
            if (!collapsed) {
                val breakdown = group.topicBreakdown
                if (breakdown != null && breakdown.hasTopics) {
                    for (entry in breakdown.entries) {
                        when (entry) {
                            is ProjectSidebarEntry.TopicEntry -> {
                                index++
                                if (!state.isTopicCollapsed(groupHostId, entry.group.topic.id)) {
                                    for (sess in entry.group.sessions) {
                                        if (state.isActiveSession(sess.id, groupHostId)) {
                                            return MobileDrawerScrollTarget(
                                                key = hostScopedKey(group.hostId, sess.id),
                                                lazyIndex = index,
                                            )
                                        }
                                        index++
                                    }
                                }
                            }
                            is ProjectSidebarEntry.SessionEntry -> {
                                val sess = entry.session
                                if (state.isActiveSession(sess.id, groupHostId)) {
                                    return MobileDrawerScrollTarget(
                                        key = hostScopedKey(group.hostId, sess.id),
                                        lazyIndex = index,
                                    )
                                }
                                index++
                            }
                        }
                    }
                    if (breakdown.collapsibleNoiseSessions.isNotEmpty()) {
                        index++
                        if (state.isNoiseProjectExpanded(group.key)) {
                            for (sess in breakdown.collapsibleNoiseSessions) {
                                if (state.isActiveSession(sess.id, groupHostId)) {
                                    return MobileDrawerScrollTarget(
                                        key = hostScopedKey(group.hostId, sess.id),
                                        lazyIndex = index,
                                    )
                                }
                                index++
                            }
                        }
                    }
                } else {
                    for (sess in group.sessions) {
                        if (state.isActiveSession(sess.id, groupHostId)) {
                            return MobileDrawerScrollTarget(
                                key = hostScopedKey(group.hostId, sess.id),
                                lazyIndex = index,
                            )
                        }
                        index++
                    }
                }
            }
        }
    } else {
        for (item in flatTimeList) {
            val itemHostId = item.hostId.takeIf { it.isNotBlank() }
            if (state.isActiveSession(item.session.id, itemHostId)) {
                return MobileDrawerScrollTarget(
                    key = item.compositeId,
                    lazyIndex = index,
                )
            }
            index++
        }
    }
    return null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TasksSidebarContent(
    state: ConsoleUiState,
    onNewSession: () -> Unit,
    onNewSessionInWorkspace: (String) -> Unit = { onNewSession() },
    onNewSessionInHostWorkspace: (path: String, hostId: String?) -> Unit = { path, _ -> onNewSessionInWorkspace(path) },
    onOpenPluginHome: () -> Unit = {},
    onOpenUsage: () -> Unit,
    onOpenAutomations: () -> Unit = {},
    onOpenNotifications: () -> Unit = {},
    onSelectFilter: (String?) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onSelectSession(sid) },
    onRefresh: () -> Unit,
    onLogout: () -> Unit,
    onSwitchHost: (String) -> Unit = {},
    onSelectHostFilter: (String?) -> Unit = {},
    onReconnectHost: (String) -> Unit = {},
    onRenameHost: (hubId: String, newName: String) -> Unit = { _, _ -> },
    onPairAnotherHost: () -> Unit = {},
    onDismissSigningReminder: () -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onToggleArchivedView: (Boolean) -> Unit = {},
    onToggleOnlyRunning: () -> Unit = {},
    onToggleOnlyUnread: () -> Unit = {},
    onMarkSessionRead: (String) -> Unit = {},
    onMarkSessionReadOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onMarkSessionRead(sid) },
    onMarkSessionUnread: (String) -> Unit = {},
    onMarkSessionUnreadOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onMarkSessionUnread(sid) },
    onMarkAllSessionsRead: () -> Unit = {},
    onToggleGroupingMode: () -> Unit = {},
    onToggleProjectGroupCollapsed: (String) -> Unit = {},
    onAddDirectory: () -> Unit = {},
    onRemoveProjectDirectory: (String) -> Unit = {},
    onDismissWorkspaceFeedback: () -> Unit = {},
    onTogglePinSession: (String) -> Unit = {},
    onTogglePinSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onTogglePinSession(sid) },
    onRequestRenameSession: (SessionMeta) -> Unit = {},
    onRequestRenameSessionOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ -> onRequestRenameSession(sess) },
    onRequestMoveSessionWorkspace: (SessionMeta) -> Unit = {},
    onRequestMoveSessionWorkspaceOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ ->
        onRequestMoveSessionWorkspace(sess)
    },
    onRequestForkSession: (SessionMeta) -> Unit = {},
    onRequestForkSessionOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ ->
        onRequestForkSession(sess)
    },
    onRegenerateSessionTitle: (String) -> Unit = {},
    onRegenerateSessionTitleOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onRegenerateSessionTitle(sid) },
    onToggleArchiveSession: (sessionId: String, archived: Boolean) -> Unit = { _, _ -> },
    onToggleArchiveSessionOnHost: (sessionId: String, archived: Boolean, hostId: String?) -> Unit = { sid, archived, _ ->
        onToggleArchiveSession(sid, archived)
    },
    onToggleTopicCollapsed: (topicId: String, hostId: String?) -> Unit = { _, _ -> },
    onInspectTopic: (topicId: String, hostId: String?) -> Unit = { _, _ -> },
    onNewSessionInTopic: (topic: TopicSummary, hostId: String?) -> Unit = { _, _ -> },
    onRequestCreateTopicInWorkspace: (workspacePath: String, hostId: String?) -> Unit = { _, _ -> },
    onRequestPromoteSessionToTopic: (session: SessionMeta, hostId: String?) -> Unit = { _, _ -> },
    onRequestAssignSessionTopic: (session: SessionMeta, hostId: String?) -> Unit = { _, _ -> },
    onRequestDistillSessionToTopic: (session: SessionMeta, hostId: String?) -> Unit = { _, _ -> },
    onTogglePinTopic: (topic: TopicSummary, hostId: String?) -> Unit = { _, _ -> },
    onRequestEditTopic: (topic: TopicSummary, hostId: String?) -> Unit = { _, _ -> },
    onToggleArchiveTopic: (topic: TopicSummary, hostId: String?) -> Unit = { _, _ -> },
    onRequestDeleteTopic: (topic: TopicSummary, hostId: String?) -> Unit = { _, _ -> },
    onToggleNoiseExpanded: (projectKey: String) -> Unit = {},
    onOpenAppUpdate: () -> Unit = {},
    onCheckAppUpdate: () -> Unit = {},
    onCheckHubUpdate: () -> Unit = {},
    onApplyHubUpdate: (mode: HubUpdateApplyMode, forceWhenBusy: Boolean) -> Unit = { _, _ -> },
    onCancelHubUpdate: () -> Unit = {},
    onToggleHubAutoUpdate: (enabled: Boolean) -> Unit = {},
    onSelectThemeMode: (ConsoleThemeMode) -> Unit = {},
    onToggleAutoDetectClipboardShare: (Boolean) -> Unit = {},
    onRefreshBrowser: () -> Unit = {},
    onSelectBrowser: (enabled: Boolean, providerId: String?) -> Unit = { _, _ -> },
    onUpsertCustomBrowser: (BrowserCustomProviderInput, onSuccess: () -> Unit) -> Unit = { _, _ -> },
    onRemoveCustomBrowser: (providerId: String) -> Unit = {},
    onClearBrowserFeedback: () -> Unit = {},
    mobileAccounts: MobileAccounts? = null,
    onLogoutTsnet: () -> Unit = {},
    isDrawerVisible: Boolean = true,
    drawerListState: LazyListState = rememberLazyListState(),
    scrollSyncState: MobileDrawerScrollSyncState = remember { MobileDrawerScrollSyncState() },
    onEnsureActiveSessionVisible: () -> Unit = {},
    onJumpToSearchHit: (sessionId: String, seq: Int, hostId: String?, query: String) -> Unit = { sid, _, hostId, _ ->
        onSelectSessionOnHost(sid, hostId)
    },
    onRetryContentSearch: () -> Unit = {},
) {
    var showHostSwitcher by remember { mutableStateOf(false) }
    var showFilterMenu by remember { mutableStateOf(false) }
    var renamingHost by remember { mutableStateOf<PairedHost?>(null) }
    var removingProjectGroup by remember { mutableStateOf<SessionProjectGroup?>(null) }
    var showSettings by remember { mutableStateOf(false) }
    var copiedResignCount by remember { mutableIntStateOf(0) }
    var copiedResign by remember { mutableStateOf(false) }
    val remainingSignHours = remember { signingExpiryRemainingHours() }
    val hubCapabilityHint = remember(state.hubCapabilities, state.viewerRole) {
        evaluateHubCapabilityHint(state.hubCapabilities, state.viewerRole)
    }
    val dismissKeyboard = rememberKeyboardDismisser()
    val isDraggingDrawerList by drawerListState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(isDraggingDrawerList) {
        if (isDraggingDrawerList) {
            dismissKeyboard()
        }
    }
    LaunchedEffect(copiedResignCount) {
        if (copiedResignCount > 0) {
            copiedResign = true
            delay(1_800L)
            copiedResign = false
        }
    }
    ModalEscapeEffect(
        enabled = showHostSwitcher,
        onDismiss = { showHostSwitcher = false },
    )

    val hasRunning = state.runningSessions.any { it.state == SessionState.RUNNING }
    val hasWaiting = state.runningSessions.any { it.state == SessionState.WAITING_PERMISSION }

    ProvideSidebarAnimationPhase(
        hasRunning = hasRunning,
        hasWaiting = hasWaiting,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                ) { dismissKeyboard() }
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
        if (remainingSignHours != null && remainingSignHours <= 36 && !state.signingExpiryDismissed) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.BgYellow,
                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.5f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .testTag("drawer_signing_expiry_banner"),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (remainingSignHours <= 0) "应用签名已临近失效" else "应用签名约剩 ${remainingSignHours} 小时到期",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldGold,
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭提醒",
                            tint = Everforest.Grey1,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { onDismissSigningReminder() },
                        )
                    }
                    Text(
                        text = "应用签名描述文件即将到期，连电脑执行重装即可无损续期。",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Everforest.Grey2,
                    )
                    Text(
                        text = if (copiedResign) "已复制续签命令" else "复制续签命令",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Green,
                        modifier = Modifier.clickable {
                            if (copyTextToClipboard("./scripts/ios-install.sh --install")) {
                                copiedResignCount++
                            }
                        },
                    )
                }
            }
        }

        val isMultiHost = state.isMultiHostActive
        val isUnifiedAllHosts = state.isUnifiedAllHostsView
        val filteredHostDisplayName = state.sidebarHostFilterId?.let { state.hostDisplayNameFor(it) }
        val headerHostLabel = when {
            isUnifiedAllHosts -> "全部主机"
            filteredHostDisplayName != null -> filteredHostDisplayName
            else -> state.activeHostDisplayName
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable { showHostSwitcher = !showHostSwitcher }
                    .padding(vertical = 2.dp)
                    .testTag("drawer_host_switcher_btn"),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    isMultiHost && state.onlineHostCount > 0 -> Everforest.Green
                                    isMultiHost -> Everforest.BoldGold
                                    state.connectionStatus == ConnectionStatus.RECONNECTING -> Everforest.BoldGold
                                    else -> Everforest.Green
                                },
                            ),
                    )
                    Text(
                        text = headerHostLabel,
                        fontSize = 15.sp,
                        lineHeight = 19.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isMultiHost) {
                        val hasOnlineHost = state.onlineHostCount > 0
                        val badgeFg = if (hasOnlineHost) Everforest.Green else Everforest.BoldGold
                        val badgeBg = if (hasOnlineHost) Everforest.BgGreen else Everforest.BgYellow
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = badgeBg,
                            border = BorderStroke(0.8.dp, badgeFg.copy(alpha = 0.35f)),
                        ) {
                            Text(
                                text = "${state.onlineHostCount}/${state.connectedHosts.size}",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                color = badgeFg,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .testTag("drawer_multihost_online_badge")
                                    .padding(horizontal = 5.5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Icon(
                        imageVector = if (showHostSwitcher) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (isMultiHost) "管理 Lework Hub 主机" else "切换 Lework Hub 主机",
                        tint = Everforest.Grey1,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (!isMultiHost) {
                    Text(
                        text = "${connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus)} · ${state.authUserName ?: "本人"}",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Everforest.Grey1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val hasNewSessionDraft = state.draftPreviewFor(null) != null && state.activeSessionId != null
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = Everforest.BgGreen,
                border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .clickable {
                        showHostSwitcher = false
                        dismissKeyboard()
                        onNewSession()
                    }
                    .testTag("drawer_btn_new_session"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Add,
                        contentDescription = null,
                        tint = Everforest.Green,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = "新建",
                        fontSize = 12.5.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                        maxLines = 1,
                        softWrap = false,
                    )
                    if (hasNewSessionDraft) {
                        Box(
                            modifier = Modifier
                                .size(5.5.dp)
                                .clip(CircleShape)
                                .background(Everforest.SoftRed),
                        )
                    }
                }
            }
        }

        if (showHostSwitcher) {
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("mobile_host_switcher_panel"),
            ) {
                Column(
                    modifier = Modifier.padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 4.dp, end = 2.dp, top = 1.dp, bottom = 3.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Lework Hub 主机",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                        )
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg2.copy(alpha = 0.7f),
                            border = BorderStroke(0.8.dp, Everforest.Bg3),
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    showHostSwitcher = false
                                    onPairAnotherHost()
                                }
                                .testTag("host_switcher_btn_connect_other"),
                        ) {
                            Text(
                                text = "＋ 连接其他",
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.BoldGold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.5.dp),
                            )
                        }
                    }

                    HorizontalDivider(color = Everforest.Bg2)

                    if (isMultiHost) {
                        val allSelected = state.sidebarHostFilterId == null
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (allSelected) Everforest.BgGreen else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    showHostSwitcher = false
                                    onSelectHostFilter(null)
                                }
                                .testTag("host_switcher_filter_all"),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .clip(CircleShape)
                                        .background(Everforest.Green),
                                )
                                Text(
                                    text = "全部已连主机",
                                    fontSize = 12.5.sp,
                                    lineHeight = 16.sp,
                                    fontWeight = if (allSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (allSelected) Everforest.Green else Everforest.Fg,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${state.onlineHostCount} 台在线",
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.sp,
                                    color = if (allSelected) Everforest.Green else Everforest.CommentGrey,
                                )
                            }
                        }
                    }

                    val hostList = buildList {
                        val seen = HashSet<String>()
                        for (conn in state.orderedConnectedHosts) {
                            if (seen.add(conn.hubId)) {
                                val paired = state.pairedHosts.firstOrNull { it.hubId == conn.hubId }
                                add(
                                    paired ?: PairedHost(
                                        hubId = conn.hubId,
                                        name = conn.hub.name,
                                    ),
                                )
                            }
                        }
                        if (state.hub != null && seen.add(state.hub.id)) {
                            add(
                                state.pairedHosts.firstOrNull { it.hubId == state.hub.id }
                                    ?: PairedHost(hubId = state.hub.id, name = state.hub.name),
                            )
                        }
                        for (p in state.pairedHosts) {
                            if (seen.add(p.hubId)) add(p)
                        }
                    }
                    for (host in hostList) {
                        val connState = state.connectedHosts[host.hubId]
                        val isConnected = connState?.phase == HostConnectionPhase.CONNECTED ||
                            (connState == null && host.hubId == state.hub?.id && state.connectionStatus == ConnectionStatus.CONNECTED)
                        val isReconnecting = connState?.phase == HostConnectionPhase.RECONNECTING ||
                            connState?.phase == HostConnectionPhase.CONNECTING
                        val isFiltered = isMultiHost && state.sidebarHostFilterId == host.hubId
                        val isCurrent = if (isMultiHost) isFiltered else host.hubId == state.hub?.id
                        val hasCustomAlias = !host.customName.isNullOrBlank() && host.customName.trim() != host.name
                        val dotColor = when {
                            isConnected -> Everforest.Green
                            isReconnecting -> Everforest.BoldGold
                            else -> Everforest.Grey0.copy(alpha = 0.6f)
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (isCurrent) Everforest.BgGreen else Color.Transparent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    showHostSwitcher = false
                                    when {
                                        isMultiHost && isConnected -> {
                                            onSelectHostFilter(if (isFiltered) null else host.hubId)
                                        }
                                        connState != null && !isConnected -> {
                                            onReconnectHost(host.hubId)
                                        }
                                        host.hubId != state.hub?.id -> {
                                            onSwitchHost(host.hubId)
                                        }
                                    }
                                }
                                .testTag("host_switcher_item_${host.hubId}"),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 6.5.dp, bottom = 6.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.5.dp)
                                        .clip(CircleShape)
                                        .background(dotColor),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(1.dp),
                                ) {
                                    Text(
                                        text = host.displayName,
                                        fontSize = 12.5.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (isCurrent) Everforest.Green else Everforest.Fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val hostVer = formatHubVersionBadge(
                                        connState?.hub?.version
                                            ?: if (host.hubId == state.hub?.id) state.hub?.version else null
                                            ?: host.lastKnownVersion,
                                    )
                                    val subLine = listOfNotNull(
                                        if (hasCustomAlias) host.name else null,
                                        hostVer,
                                    ).joinToString(" · ")
                                    if (subLine.isNotEmpty()) {
                                        Text(
                                            text = subLine,
                                            fontSize = 10.sp,
                                            lineHeight = 13.sp,
                                            color = Everforest.Grey0,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                val hostUnread = state.unreadCountForHost(host.hubId)
                                HubUpdateInlineBadge(
                                    uiState = state.hubUpdateStateFor(host.hubId),
                                )
                                if (hostUnread > 0) {
                                    SidebarHeaderActivityBadges(
                                        runningCount = 0,
                                        waitingCount = 0,
                                        unreadCount = hostUnread,
                                        unreadBadgeTestTag = "host_switcher_unread_${host.hubId}",
                                    )
                                }
                                val statusLabel = when {
                                    isMultiHost && isFiltered -> "已筛选"
                                    !isMultiHost && isCurrent -> "当前"
                                    isMultiHost && host.hubId == state.effectiveActiveHostId && isConnected -> "当前"
                                    isConnected -> "已连"
                                    isReconnecting -> "重连中"
                                    connState != null -> "离线"
                                    else -> null
                                }
                                if (statusLabel != null) {
                                    Text(
                                        text = statusLabel,
                                        fontSize = 10.5.sp,
                                        lineHeight = 14.sp,
                                        color = when {
                                            isReconnecting && !isCurrent -> Everforest.BoldGold
                                            connState != null && !isConnected -> Everforest.Grey0
                                            else -> Everforest.Green
                                        },
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        showHostSwitcher = false
                                        renamingHost = host
                                    },
                                    modifier = Modifier
                                        .size(26.dp)
                                        .testTag("drawer_rename_host_${host.hubId}"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Edit,
                                        contentDescription = "重命名主机",
                                        tint = Everforest.Grey1,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                        }
                    }
                    if (hubCapabilityHint != null) {
                        Text(
                            text = hubCapabilityHint.summaryZh,
                            fontSize = 10.5.sp,
                            lineHeight = 14.5.sp,
                            color = Everforest.BoldGold,
                            modifier = Modifier
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                .testTag("drawer_hub_upgrade_hint"),
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // Unified compact toolbar (aligned with DesktopSidebar): Search + Engine Filter + Archived Toggle
        val archivedCount = state.archivedSessionsCount
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(36.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(9.dp),
                color = Everforest.Bg1,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .weight(1f)
                    .height(36.dp)
                    .testTag("drawer_search_box"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "搜索会话",
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(15.dp),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (state.drawerSearchQuery.isEmpty()) {
                            Text(
                                text = "搜索会话、内容、工作区或粘贴分享链接…",
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = Everforest.Grey0,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = state.drawerSearchQuery,
                            onValueChange = { next ->
                                if (showHostSwitcher) showHostSwitcher = false
                                onSearchQueryChange(next)
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    dismissKeyboard()
                                    if (state.drawerSearchQuery.isNotBlank()) {
                                        onRetryContentSearch()
                                    }
                                },
                            ),
                            textStyle = TextStyle(
                                fontSize = 12.5.sp,
                                lineHeight = 16.sp,
                                color = Everforest.Fg,
                            ),
                            cursorBrush = SolidColor(Everforest.Green),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("drawer_search_input"),
                        )
                    }
                    if (state.drawerSearchQuery.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清空搜索",
                            tint = Everforest.CommentGrey,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { onSearchQueryChange("") },
                        )
                    }
                }
            }

            val availableSidebarEngines = state.sidebarEngines
            if (availableSidebarEngines.size > 1 || state.drawerEngineFilter != null) {
                val filterActive = state.drawerEngineFilter != null
                Box {
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = if (filterActive) Everforest.Bg2 else Everforest.Bg1,
                        border = BorderStroke(
                            1.dp,
                            if (filterActive) Everforest.CodeGreen.copy(alpha = 0.55f) else Everforest.Bg3,
                        ),
                        modifier = Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .clickable {
                                showHostSwitcher = false
                                dismissKeyboard()
                                showFilterMenu = true
                            }
                            .testTag("drawer_btn_filter"),
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Tune,
                                contentDescription = "按编码引擎筛选",
                                tint = if (filterActive) Everforest.CodeGreen else Everforest.Grey1,
                                modifier = Modifier.size(16.dp),
                            )
                            if (filterActive) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(6.dp)
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(Everforest.CodeGreen),
                                )
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = showFilterMenu,
                        onDismissRequest = { showFilterMenu = false },
                        containerColor = Everforest.Bg1,
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "全部引擎",
                                    fontSize = 12.5.sp,
                                    color = if (state.drawerEngineFilter == null) Everforest.CodeGreen else Everforest.Fg,
                                    fontWeight = if (state.drawerEngineFilter == null) FontWeight.SemiBold else FontWeight.Normal,
                                )
                            },
                            trailingIcon = if (state.drawerEngineFilter == null) {
                                {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = null,
                                        tint = Everforest.CodeGreen,
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                showFilterMenu = false
                                onSelectFilter(null)
                            },
                        )
                        for (eng in availableSidebarEngines) {
                            val selected = state.drawerEngineFilter == eng.id
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = shortEngineLabel(eng.id),
                                        fontSize = 12.5.sp,
                                        color = if (selected) Everforest.CodeGreen else Everforest.Fg,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = {
                                    EngineGlyphIcon(engineId = eng.id, size = 15.dp)
                                },
                                trailingIcon = if (selected) {
                                    {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = Everforest.CodeGreen,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    showFilterMenu = false
                                    onSelectFilter(eng.id)
                                },
                            )
                        }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(9.dp),
                color = if (state.drawerShowArchived) Everforest.BgYellow else Everforest.Bg1,
                border = BorderStroke(
                    1.dp,
                    if (state.drawerShowArchived) Everforest.BoldGold.copy(alpha = 0.5f) else Everforest.Bg3,
                ),
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .clickable {
                        showHostSwitcher = false
                        dismissKeyboard()
                        onToggleArchivedView(!state.drawerShowArchived)
                    }
                    .testTag("drawer_tab_archived"),
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Inventory2,
                        contentDescription = if (state.drawerShowArchived) {
                            "返回活跃会话列表"
                        } else if (archivedCount > 0) {
                            "查看已归档会话 ($archivedCount)"
                        } else {
                            "查看已归档会话"
                        },
                        tint = if (state.drawerShowArchived) Everforest.BoldGold else Everforest.Grey1,
                        modifier = Modifier.size(16.dp),
                    )
                    if (!state.drawerShowArchived && archivedCount > 0) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(6.dp)
                                .size(5.dp)
                                .clip(CircleShape)
                                .background(Everforest.BoldGold),
                        )
                    }
                }
            }
        }

        if (state.drawerEngineFilter != null || state.drawerShowArchived) {
            Spacer(Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (state.drawerEngineFilter != null) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg2,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onSelectFilter(null) }
                            .testTag("drawer_active_engine_filter_chip"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            EngineGlyphIcon(engineId = state.drawerEngineFilter, size = 11.5.dp)
                            Text(
                                text = "筛选：${shortEngineLabel(state.drawerEngineFilter)}",
                                fontSize = 10.5.sp,
                                lineHeight = 13.sp,
                                color = Everforest.CodeGreen,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "取消筛选",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier.size(11.dp),
                            )
                        }
                    }
                }
                if (state.drawerShowArchived) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.BgYellow,
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onToggleArchivedView(false) }
                            .testTag("drawer_tab_active"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (archivedCount > 0) "已归档 ($archivedCount) · 返回" else "已归档 · 返回",
                                fontSize = 10.5.sp,
                                lineHeight = 13.sp,
                                color = Everforest.BoldGold,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "返回活跃列表",
                                tint = Everforest.BoldGold,
                                modifier = Modifier.size(11.dp),
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        val drawerScope = rememberCoroutineScope()
        val isGroupedByProject = state.sidebarGroupingMode == SidebarGroupingMode.PROJECT
        val collapsedGroupKeys = state.effectiveCollapsedProjectGroupKeys
        val pinnedList = remember(
            state.sessions,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.pinnedSessionIds,
            state.unreadSessionKeys,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.drawerOnlyRunning,
            state.drawerOnlyUnread,
            state.effectiveActiveHostId,
        ) {
            state.unifiedPinnedSidebarSessions()
        }
        val waitingList = remember(
            state.sessions,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.pinnedSessionIds,
            state.unreadSessionKeys,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.drawerOnlyRunning,
            state.drawerOnlyUnread,
            state.effectiveActiveHostId,
        ) {
            state.unifiedFloatingWaitingSessions(excludePinned = true)
        }
        val hostSections = remember(
            isUnifiedAllHosts,
            state.sessions,
            state.connectedHosts,
            state.pairedHosts,
            state.tsnetStatus,
            state.sidebarHostFilterId,
            state.pinnedSessionIds,
            state.unreadSessionKeys,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.drawerOnlyRunning,
            state.drawerOnlyUnread,
            state.workspaces,
            state.sessionDrafts,
            state.sessionAttachedImages,
            state.sessionAttachedFiles,
            state.activeSessionId,
            state.effectiveActiveHostId,
        ) {
            if (isUnifiedAllHosts) {
                state.sidebarHostSections(excludePinned = true, excludeFloatingWaiting = true)
            } else {
                emptyList()
            }
        }
        val projectGroups = remember(
            isUnifiedAllHosts,
            hostSections,
            state.sessions,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.pinnedSessionIds,
            state.unreadSessionKeys,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.drawerOnlyRunning,
            state.drawerOnlyUnread,
            state.workspaces,
            state.sessionDrafts,
            state.sessionAttachedImages,
            state.sessionAttachedFiles,
            state.activeSessionId,
            state.effectiveActiveHostId,
        ) {
            if (isUnifiedAllHosts) {
                hostSections.flatMap { it.projectGroups }
            } else {
                state.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
            }
        }
        val flatTimeList = remember(
            state.sessions,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.pinnedSessionIds,
            state.unreadSessionKeys,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.drawerOnlyRunning,
            state.drawerOnlyUnread,
            state.effectiveActiveHostId,
        ) {
            state.unifiedFlatTimeSidebarSessions(excludePinned = true, excludeFloatingWaiting = true)
        }
        val handleTogglePin: (String, String?, Boolean) -> Unit = { sid, hostId, currentlyPinned ->
            dismissKeyboard()
            onTogglePinSessionOnHost(sid, hostId)
            if (!currentlyPinned && drawerListState.firstVisibleItemIndex > 0) {
                drawerScope.launch {
                    drawerListState.animateScrollToItem(0)
                }
            }
        }
        val archivedList = remember(
            state.sessions,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.drawerSearchQuery,
            state.drawerEngineFilter,
            state.effectiveActiveHostId,
        ) {
            state.unifiedArchivedSessions()
        }
        val archivedHostSections = remember(
            isUnifiedAllHosts,
            archivedList,
            state.connectedHosts,
            state.pairedHosts,
            state.tsnetStatus,
            state.sidebarHostFilterId,
            state.workspaces,
            state.sessionDrafts,
            state.sessionAttachedImages,
            state.sessionAttachedFiles,
            state.activeSessionId,
            state.effectiveActiveHostId,
        ) {
            if (isUnifiedAllHosts) state.archivedHostSections else emptyList()
        }
        val archivedGroups = remember(
            isUnifiedAllHosts,
            archivedHostSections,
            archivedList,
            state.connectedHosts,
            state.sidebarHostFilterId,
            state.workspaces,
            state.sessionDrafts,
            state.sessionAttachedImages,
            state.sessionAttachedFiles,
            state.activeSessionId,
            state.effectiveActiveHostId,
        ) {
            if (isUnifiedAllHosts) archivedHostSections.flatMap { it.projectGroups } else state.archivedProjectGroups
        }
        val useHostSections = isUnifiedAllHosts && isGroupedByProject

        val mobileScrollSyncKey = MobileDrawerScrollSyncKey(
            activeSessionId = state.activeSessionId,
            activeHostId = state.effectiveActiveHostId,
            drawerShowArchived = state.drawerShowArchived,
            drawerOnlyRunning = state.drawerOnlyRunning,
            drawerOnlyUnread = state.drawerOnlyUnread,
            sidebarGroupingMode = state.sidebarGroupingMode,
            sidebarHostFilterId = state.sidebarHostFilterId,
        )

        LaunchedEffect(isDrawerVisible) {
            if (isDrawerVisible && !scrollSyncState.wasDrawerVisible) {
                scrollSyncState.wasDrawerVisible = true
                scrollSyncState.lastSyncedKey = null
                if (state.drawerSearchQuery.isBlank() && state.activeSessionId != null) {
                    onEnsureActiveSessionVisible()
                }
            } else if (!isDrawerVisible) {
                scrollSyncState.wasDrawerVisible = false
            }
        }

        LaunchedEffect(
            isDrawerVisible,
            mobileScrollSyncKey,
            state.drawerSearchQuery.isBlank(),
            collapsedGroupKeys,
            pinnedList.size,
            waitingList.size,
            projectGroups.size,
            flatTimeList.size,
            archivedList.size,
        ) {
            if (!isDrawerVisible || state.drawerSearchQuery.isNotBlank()) {
                return@LaunchedEffect
            }
            if (scrollSyncState.lastSyncedKey == mobileScrollSyncKey) {
                return@LaunchedEffect
            }
            val target = resolveMobileDrawerActiveItemTarget(
                state = state,
                isGroupedByProject = isGroupedByProject,
                collapsedGroupKeys = collapsedGroupKeys,
                pinnedList = pinnedList,
                waitingList = waitingList,
                projectGroups = projectGroups,
                flatTimeList = flatTimeList,
                archivedList = archivedList,
                archivedGroups = archivedGroups,
                useHostSections = useHostSections,
                hostSections = hostSections,
                archivedHostSections = archivedHostSections,
            )
            if (target == null) {
                if (state.activeSessionId == null || collapsedGroupKeys.isEmpty()) {
                    scrollSyncState.lastSyncedKey = mobileScrollSyncKey
                }
                return@LaunchedEffect
            }
            withFrameNanos {}
            val visibleInfo = drawerListState.layoutInfo.visibleItemsInfo.ifEmpty {
                snapshotFlow { drawerListState.layoutInfo.visibleItemsInfo }
                    .first { it.isNotEmpty() }
            }
            scrollSyncState.lastSyncedKey = mobileScrollSyncKey
            if (visibleInfo.any { it.key == target.key }) {
                return@LaunchedEffect
            }
            drawerListState.scrollToItem(target.lazyIndex.coerceAtLeast(0))
        }

        val hasActiveContentSearch = state.drawerSearchQuery.isNotBlank()
        val hasContentSearchFeedback = state.drawerContentSearchLoading ||
            state.drawerContentSearchHits.isNotEmpty() ||
            !state.drawerContentSearchError.isNullOrBlank()

        if (!state.drawerShowArchived && (state.totalUnreadCount > 0 || state.drawerOnlyUnread)) {
            SidebarUnreadSummaryBar(
                unreadCount = state.totalUnreadCount,
                onlyUnread = state.drawerOnlyUnread,
                onToggleOnlyUnread = {
                    dismissKeyboard()
                    onToggleOnlyUnread()
                },
                onMarkAllRead = {
                    dismissKeyboard()
                    onMarkAllSessionsRead()
                },
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        val pluginScope = state.sidebarPluginScope()
        if (pluginScope.hasPluginHome && state.drawerSearchQuery.isBlank() && !state.drawerShowArchived) {
            dev.lework.ui.PluginHomeButton(state) {
                showHostSwitcher = false
                dismissKeyboard()
                onOpenPluginHome()
            }
        }

        LazyColumn(
            state = drawerListState,
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (state.drawerShowArchived) {
                item(key = "hdr_archived_hint") {
                    MobileSidebarSectionHeader(
                        title = if (isGroupedByProject && archivedGroups.isNotEmpty()) {
                            "已归档 · ${archivedGroups.size} 个项目"
                        } else {
                            "已归档会话"
                        },
                        isGroupedByProject = isGroupedByProject,
                        onToggleGroupingMode = onToggleGroupingMode,
                    )
                }
                if (archivedList.isEmpty()) {
                    if (!(hasActiveContentSearch && hasContentSearchFeedback)) {
                        item(key = "empty_archived") {
                            Text(
                                text = if (state.drawerSearchQuery.isNotBlank()) {
                                    "未找到匹配的已归档会话或消息内容"
                                } else {
                                    "暂无归档会话\n在任意会话右侧点「⋯」即可归档收纳，记录不会删除"
                                },
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = Everforest.Grey0,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 14.dp),
                            )
                        }
                    }
                } else if (isGroupedByProject && useHostSections) {
                    for ((sectionIndex, section) in archivedHostSections.withIndex()) {
                        val hostCollapsed = section.collapseKey in collapsedGroupKeys
                        item(key = "arch_host_${section.hostId}") {
                            MobileHostSectionHeader(
                                section = section,
                                collapsed = hostCollapsed,
                                isFirstSection = sectionIndex == 0,
                                onToggleCollapse = { onToggleProjectGroupCollapsed(section.collapseKey) },
                            )
                        }
                        if (!hostCollapsed) {
                            for (group in section.projectGroups) {
                                val collapsed = group.key in collapsedGroupKeys
                                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                                item(key = "arch_grp_${group.key}") {
                                    MobileProjectGroupHeader(
                                        group = group,
                                        collapsed = collapsed,
                                        showNewSessionButton = false,
                                        showHostBadge = false,
                                        nestedInHostSection = true,
                                        onToggleCollapse = { onToggleProjectGroupCollapsed(group.key) },
                                        onNewSessionInProject = {},
                                    )
                                }
                                if (!collapsed) {
                                    items(group.sessions, key = { "arch_${hostScopedKey(group.hostId, it.id)}" }) { sess ->
                                        SessionDrawerRow(
                                            session = sess,
                                            selected = state.isActiveSession(sess.id, groupHostId),
                                            showQuickUnarchive = true,
                                            groupedProjectDisplayName = group.displayName,
                                            nestedInHostSection = true,
                                            draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                                            onClick = {
                                                showHostSwitcher = false
                                                dismissKeyboard()
                                                onSelectSessionOnHost(sess.id, groupHostId)
                                            },
                                            onRename = {
                                                dismissKeyboard()
                                                onRequestRenameSessionOnHost(sess, groupHostId)
                                            },
                                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                            onMoveWorkspace = {
                                                dismissKeyboard()
                                                onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                                            },
                                            onFork = if (state.canForkSession(sess, groupHostId)) {
                                                {
                                                    dismissKeyboard()
                                                    onRequestForkSessionOnHost(sess, groupHostId)
                                                }
                                            } else {
                                                null
                                            },
                                            onRegenerateTitle = {
                                                dismissKeyboard()
                                                onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                                            },
                                            onToggleArchive = {
                                                dismissKeyboard()
                                                onToggleArchiveSessionOnHost(sess.id, false, groupHostId)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else if (isGroupedByProject) {
                    for (group in archivedGroups) {
                        val collapsed = group.key in collapsedGroupKeys
                        val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                        item(key = "arch_grp_${group.key}") {
                            MobileProjectGroupHeader(
                                group = group,
                                collapsed = collapsed,
                                showNewSessionButton = false,
                                showHostBadge = false,
                                onToggleCollapse = { onToggleProjectGroupCollapsed(group.key) },
                                onNewSessionInProject = {},
                            )
                        }
                        if (!collapsed) {
                            items(group.sessions, key = { "arch_${hostScopedKey(group.hostId, it.id)}" }) { sess ->
                                SessionDrawerRow(
                                    session = sess,
                                    selected = state.isActiveSession(sess.id, groupHostId),
                                    showQuickUnarchive = true,
                                    groupedProjectDisplayName = group.displayName,
                                    draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                                    onClick = {
                                        showHostSwitcher = false
                                        dismissKeyboard()
                                        onSelectSessionOnHost(sess.id, groupHostId)
                                    },
                                    onRename = {
                                        dismissKeyboard()
                                        onRequestRenameSessionOnHost(sess, groupHostId)
                                    },
                                    allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                    onMoveWorkspace = {
                                        dismissKeyboard()
                                        onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                                    },
                                    onFork = if (state.canForkSession(sess, groupHostId)) {
                                        {
                                            dismissKeyboard()
                                            onRequestForkSessionOnHost(sess, groupHostId)
                                        }
                                    } else {
                                        null
                                    },
                                    onRegenerateTitle = {
                                        dismissKeyboard()
                                        onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                                    },
                                    onToggleArchive = {
                                        dismissKeyboard()
                                        onToggleArchiveSessionOnHost(sess.id, false, groupHostId)
                                    },
                                )
                            }
                        }
                    }
                } else {
                    items(archivedList, key = { "arch_${it.compositeId}" }) { item ->
                        val sess = item.session
                        val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                        SessionDrawerRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            showQuickUnarchive = true,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                dismissKeyboard()
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onRename = {
                                dismissKeyboard()
                                onRequestRenameSessionOnHost(sess, itemHostId)
                            },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = {
                                dismissKeyboard()
                                onRequestMoveSessionWorkspaceOnHost(sess, itemHostId)
                            },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                {
                                    dismissKeyboard()
                                    onRequestForkSessionOnHost(sess, itemHostId)
                                }
                            } else {
                                null
                            },
                            onRegenerateTitle = {
                                dismissKeyboard()
                                onRegenerateSessionTitleOnHost(sess.id, itemHostId)
                            },
                            onToggleArchive = {
                                dismissKeyboard()
                                onToggleArchiveSessionOnHost(sess.id, false, itemHostId)
                            },
                        )
                    }
                }
            } else {
                val newDraftPreview = if (state.activeSessionId != null) state.draftPreviewFor(null) else null
                val query = state.drawerSearchQuery.trim()
                if (
                    newDraftPreview != null &&
                    (query.isEmpty() || newDraftPreview.contains(query, ignoreCase = true) || "新会话草稿".contains(query))
                ) {
                    item(key = "drawer_new_session_draft_row") {
                        MobileNewSessionDraftRow(
                            draftPreview = newDraftPreview,
                            selected = state.activeSessionId == null,
                            onClick = {
                                showHostSwitcher = false
                                dismissKeyboard()
                                onNewSession()
                            },
                        )
                    }
                }
                if (pinnedList.isNotEmpty()) {
                    val pinnedUnreadCount = pinnedList.count { item ->
                        !item.session.archived &&
                            item.session.state != SessionState.RUNNING &&
                            item.session.state != SessionState.WAITING_PERMISSION &&
                            state.isSessionUnread(item.session.id, item.hostId.takeIf { it.isNotBlank() })
                    }
                    item(key = "hdr_pinned") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp, horizontal = 4.dp)
                                .testTag("drawer_hdr_pinned"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = LeworkPinIcon,
                                contentDescription = null,
                                tint = Everforest.BoldGold,
                                modifier = Modifier.size(11.dp),
                            )
                            Text(
                                text = "已置顶",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.BoldGold,
                            )
                            Text(
                                text = "${pinnedList.size}",
                                fontSize = 10.sp,
                                color = Everforest.BoldGold.copy(alpha = 0.78f),
                            )
                            Spacer(Modifier.weight(1f))
                            SidebarHeaderActivityBadges(
                                runningCount = 0,
                                waitingCount = 0,
                                unreadCount = pinnedUnreadCount,
                                unreadBadgeTestTag = "pinned_unread_badge",
                            )
                        }
                    }
                    items(pinnedList, key = { "pin_${it.compositeId}" }) { item ->
                        val sess = item.session
                        val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                        val isUnread = !sess.archived &&
                            sess.state != SessionState.RUNNING &&
                            sess.state != SessionState.WAITING_PERMISSION &&
                            state.isSessionUnread(sess.id, itemHostId)
                        SessionDrawerRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = true,
                            allowPin = true,
                            isUnread = isUnread,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                dismissKeyboard()
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onTogglePin = { handleTogglePin(sess.id, itemHostId, true) },
                            onRename = {
                                dismissKeyboard()
                                onRequestRenameSessionOnHost(sess, itemHostId)
                            },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = {
                                dismissKeyboard()
                                onRequestMoveSessionWorkspaceOnHost(sess, itemHostId)
                            },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                {
                                    dismissKeyboard()
                                    onRequestForkSessionOnHost(sess, itemHostId)
                                }
                            } else {
                                null
                            },
                            onRegenerateTitle = {
                                dismissKeyboard()
                                onRegenerateSessionTitleOnHost(sess.id, itemHostId)
                            },
                            onToggleArchive = {
                                dismissKeyboard()
                                onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId)
                            },
                            onMarkRead = {
                                dismissKeyboard()
                                onMarkSessionReadOnHost(sess.id, itemHostId)
                            },
                            onMarkUnread = {
                                dismissKeyboard()
                                onMarkSessionUnreadOnHost(sess.id, itemHostId)
                            },
                        )
                    }
                    item(key = "sp_pinned") { Spacer(Modifier.height(4.dp)) }
                }
                if (waitingList.isNotEmpty()) {
                    item(key = "hdr_waiting") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp, horizontal = 4.dp)
                                .testTag("drawer_hdr_waiting"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = "等待确认",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.BoldGold,
                            )
                            Text(
                                text = "${waitingList.size}",
                                fontSize = 10.sp,
                                color = Everforest.BoldGold.copy(alpha = 0.78f),
                            )
                        }
                    }
                    items(waitingList, key = { "wait_${it.compositeId}" }) { item ->
                        val sess = item.session
                        val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                        SessionDrawerRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = false,
                            allowPin = true,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                dismissKeyboard()
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onTogglePin = { handleTogglePin(sess.id, itemHostId, false) },
                            onRename = {
                                dismissKeyboard()
                                onRequestRenameSessionOnHost(sess, itemHostId)
                            },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = {
                                dismissKeyboard()
                                onRequestMoveSessionWorkspaceOnHost(sess, itemHostId)
                            },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                {
                                    dismissKeyboard()
                                    onRequestForkSessionOnHost(sess, itemHostId)
                                }
                            } else {
                                null
                            },
                            onRegenerateTitle = {
                                dismissKeyboard()
                                onRegenerateSessionTitleOnHost(sess.id, itemHostId)
                            },
                            onToggleArchive = {
                                dismissKeyboard()
                                onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId)
                            },
                        )
                    }
                    item(key = "sp_waiting") { Spacer(Modifier.height(6.dp)) }
                }

                val noMainItems = if (isGroupedByProject) projectGroups.isEmpty() else flatTimeList.isEmpty()
                if (!noMainItems || pinnedList.isEmpty() || state.drawerOnlyRunning) {
                    item(key = "hdr_history") {
                        MobileSidebarSectionHeader(
                            title = if (isGroupedByProject && projectGroups.isNotEmpty()) {
                                "项目 · ${projectGroups.size}"
                            } else {
                                "会话"
                            },
                            isGroupedByProject = isGroupedByProject,
                            runningCount = state.totalActiveRunningCount,
                            onlyRunning = state.drawerOnlyRunning,
                            showRunningFilter = state.totalActiveRunningCount > 0 || state.drawerOnlyRunning,
                            showAddDirectory = !state.isFamilyMemberRole && state.selectedEngineRequiresWorkspace,
                            onToggleOnlyRunning = onToggleOnlyRunning,
                            onToggleGroupingMode = onToggleGroupingMode,
                            onAddDirectory = {
                                dismissKeyboard()
                                onAddDirectory()
                            },
                        )
                    }
                }
                if (!state.workspaceActionError.isNullOrBlank() || !state.workspaceActionNotice.isNullOrBlank()) {
                    item(key = "workspace_action_feedback") {
                        WorkspaceActionFeedbackBanner(
                            errorText = state.workspaceActionError,
                            noticeText = state.workspaceActionNotice,
                            onDismiss = onDismissWorkspaceFeedback,
                            modifier = Modifier.padding(vertical = 2.dp),
                        )
                    }
                }

                if (noMainItems && pinnedList.isEmpty() && waitingList.isEmpty()) {
                    if (!(hasActiveContentSearch && hasContentSearchFeedback)) {
                        item(key = "empty_history") {
                            val emptyHistoryText = when {
                                state.drawerOnlyUnread -> "所有回复都已读完"
                                state.drawerOnlyRunning -> "当前没有进行中或待审批的会话"
                                state.drawerSearchQuery.isNotBlank() -> "未找到匹配的会话或消息内容"
                                state.drawerEngineFilter != null -> "暂无 ${shortEngineLabel(state.drawerEngineFilter)} 的历史会话"
                                else -> "还没有历史会话，发一条消息即可开始"
                            }
                            Text(
                                text = emptyHistoryText,
                                fontSize = 12.sp,
                                color = Everforest.Grey0,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp),
                            )
                        }
                    }
                } else if (isGroupedByProject && useHostSections) {
                    val anyGroupShowsNewButton = projectGroups.any { !it.isFallback && it.fullPath.isNotEmpty() }
                    for ((sectionIndex, section) in hostSections.withIndex()) {
                        val hostCollapsed = section.collapseKey in collapsedGroupKeys
                        item(key = "host_${section.hostId}") {
                            MobileHostSectionHeader(
                                section = section,
                                collapsed = hostCollapsed,
                                isFirstSection = sectionIndex == 0,
                                onToggleCollapse = { onToggleProjectGroupCollapsed(section.collapseKey) },
                            )
                        }
                        if (!hostCollapsed) {
                            for (group in section.projectGroups) {
                                val collapsed = group.key in collapsedGroupKeys
                                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                                item(key = "grp_${group.key}") {
                                    MobileProjectGroupHeader(
                                        group = group,
                                        collapsed = collapsed,
                                        showNewSessionButton = !group.isFallback && group.fullPath.isNotEmpty(),
                                        showNewTopicAction = !group.isFallback && group.fullPath.isNotEmpty() && state.hostSupportsTopics(groupHostId),
                                        showRemoveButton = group.isPinnedProject &&
                                            group.fullPath.isNotEmpty() &&
                                            (groupHostId == null || groupHostId == state.effectiveActiveHostId),
                                        showHostBadge = false,
                                        nestedInHostSection = true,
                                        reserveNewSessionSlot = anyGroupShowsNewButton,
                                        onToggleCollapse = {
                                            if (group.sessions.isEmpty() && group.topicBreakdown?.hasTopics != true && group.fullPath.isNotEmpty()) {
                                                showHostSwitcher = false
                                                dismissKeyboard()
                                                onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                            } else {
                                                onToggleProjectGroupCollapsed(group.key)
                                            }
                                        },
                                        onNewSessionInProject = {
                                            showHostSwitcher = false
                                            dismissKeyboard()
                                            onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                        },
                                        onNewTopicInProject = {
                                            showHostSwitcher = false
                                            dismissKeyboard()
                                            onRequestCreateTopicInWorkspace(group.fullPath, groupHostId)
                                        },
                                        onRemoveProject = { removingProjectGroup = group },
                                    )
                                }
                                if (!collapsed) {
                                    mobileProjectGroupEntries(
                                        state = state,
                                        group = group,
                                        groupHostId = groupHostId,
                                        nestedInHostSection = true,
                                        onDismissChrome = {
                                            showHostSwitcher = false
                                            dismissKeyboard()
                                        },
                                        onDismissKeyboard = dismissKeyboard,
                                        onSelectSessionOnHost = onSelectSessionOnHost,
                                        onTogglePin = { sid, hid -> handleTogglePin(sid, hid, false) },
                                        onRequestRenameSessionOnHost = onRequestRenameSessionOnHost,
                                        onRequestMoveSessionWorkspaceOnHost = onRequestMoveSessionWorkspaceOnHost,
                                        onRequestForkSessionOnHost = onRequestForkSessionOnHost,
                                        onRegenerateSessionTitleOnHost = onRegenerateSessionTitleOnHost,
                                        onToggleArchiveSessionOnHost = onToggleArchiveSessionOnHost,
                                        onMarkSessionReadOnHost = onMarkSessionReadOnHost,
                                        onMarkSessionUnreadOnHost = onMarkSessionUnreadOnHost,
                                        onToggleTopicCollapsed = onToggleTopicCollapsed,
                                        onInspectTopic = onInspectTopic,
                                        onNewSessionInTopic = onNewSessionInTopic,
                                        onRequestPromoteSessionToTopic = onRequestPromoteSessionToTopic,
                                        onRequestAssignSessionTopic = onRequestAssignSessionTopic,
                                        onRequestDistillSessionToTopic = onRequestDistillSessionToTopic,
                                        onTogglePinTopic = onTogglePinTopic,
                                        onRequestEditTopic = onRequestEditTopic,
                                        onToggleArchiveTopic = onToggleArchiveTopic,
                                        onRequestDeleteTopic = onRequestDeleteTopic,
                                        onToggleNoiseExpanded = onToggleNoiseExpanded,
                                    )
                                }
                            }
                        }
                    }
                } else if (isGroupedByProject) {
                    val anyGroupShowsNewButton = projectGroups.any { !it.isFallback && it.fullPath.isNotEmpty() }
                    for (group in projectGroups) {
                        val collapsed = group.key in collapsedGroupKeys
                        val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                        item(key = "grp_${group.key}") {
                            MobileProjectGroupHeader(
                                group = group,
                                collapsed = collapsed,
                                showNewSessionButton = !group.isFallback && group.fullPath.isNotEmpty(),
                                showNewTopicAction = !group.isFallback && group.fullPath.isNotEmpty() && state.hostSupportsTopics(groupHostId),
                                showRemoveButton = group.isPinnedProject &&
                                    group.fullPath.isNotEmpty() &&
                                    (groupHostId == null || groupHostId == state.effectiveActiveHostId),
                                showHostBadge = false,
                                reserveNewSessionSlot = anyGroupShowsNewButton,
                                onToggleCollapse = {
                                    if (group.sessions.isEmpty() && group.topicBreakdown?.hasTopics != true && group.fullPath.isNotEmpty()) {
                                        showHostSwitcher = false
                                        dismissKeyboard()
                                        onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                    } else {
                                        onToggleProjectGroupCollapsed(group.key)
                                    }
                                },
                                onNewSessionInProject = {
                                    showHostSwitcher = false
                                    dismissKeyboard()
                                    onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                },
                                onNewTopicInProject = {
                                    showHostSwitcher = false
                                    dismissKeyboard()
                                    onRequestCreateTopicInWorkspace(group.fullPath, groupHostId)
                                },
                                onRemoveProject = { removingProjectGroup = group },
                            )
                        }
                        if (!collapsed) {
                            mobileProjectGroupEntries(
                                state = state,
                                group = group,
                                groupHostId = groupHostId,
                                nestedInHostSection = false,
                                onDismissChrome = {
                                    showHostSwitcher = false
                                    dismissKeyboard()
                                },
                                onDismissKeyboard = dismissKeyboard,
                                onSelectSessionOnHost = onSelectSessionOnHost,
                                onTogglePin = { sid, hid -> handleTogglePin(sid, hid, false) },
                                onRequestRenameSessionOnHost = onRequestRenameSessionOnHost,
                                onRequestMoveSessionWorkspaceOnHost = onRequestMoveSessionWorkspaceOnHost,
                                onRequestForkSessionOnHost = onRequestForkSessionOnHost,
                                onRegenerateSessionTitleOnHost = onRegenerateSessionTitleOnHost,
                                onToggleArchiveSessionOnHost = onToggleArchiveSessionOnHost,
                                onMarkSessionReadOnHost = onMarkSessionReadOnHost,
                                onMarkSessionUnreadOnHost = onMarkSessionUnreadOnHost,
                                onToggleTopicCollapsed = onToggleTopicCollapsed,
                                onInspectTopic = onInspectTopic,
                                onNewSessionInTopic = onNewSessionInTopic,
                                onRequestPromoteSessionToTopic = onRequestPromoteSessionToTopic,
                                onRequestAssignSessionTopic = onRequestAssignSessionTopic,
                                onRequestDistillSessionToTopic = onRequestDistillSessionToTopic,
                                onTogglePinTopic = onTogglePinTopic,
                                onRequestEditTopic = onRequestEditTopic,
                                onToggleArchiveTopic = onToggleArchiveTopic,
                                onRequestDeleteTopic = onRequestDeleteTopic,
                                onToggleNoiseExpanded = onToggleNoiseExpanded,
                            )
                        }
                    }
                } else {
                    items(flatTimeList, key = { it.compositeId }) { item ->
                        val sess = item.session
                        val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                        val isUnread = !sess.archived &&
                            sess.state != SessionState.RUNNING &&
                            sess.state != SessionState.WAITING_PERMISSION &&
                            state.isSessionUnread(sess.id, itemHostId)
                        SessionDrawerRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = false,
                            allowPin = true,
                            isUnread = isUnread,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                dismissKeyboard()
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onTogglePin = { handleTogglePin(sess.id, itemHostId, false) },
                            onRename = {
                                dismissKeyboard()
                                onRequestRenameSessionOnHost(sess, itemHostId)
                            },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = {
                                dismissKeyboard()
                                onRequestMoveSessionWorkspaceOnHost(sess, itemHostId)
                            },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                {
                                    dismissKeyboard()
                                    onRequestForkSessionOnHost(sess, itemHostId)
                                }
                            } else {
                                null
                            },
                            onRegenerateTitle = {
                                dismissKeyboard()
                                onRegenerateSessionTitleOnHost(sess.id, itemHostId)
                            },
                            onToggleArchive = {
                                dismissKeyboard()
                                onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId)
                            },
                            onMarkRead = {
                                dismissKeyboard()
                                onMarkSessionReadOnHost(sess.id, itemHostId)
                            },
                            onMarkUnread = {
                                dismissKeyboard()
                                onMarkSessionUnreadOnHost(sess.id, itemHostId)
                            },
                        )
                    }
                }
            }
            if (hasActiveContentSearch && hasContentSearchFeedback) {
                item(key = "hdr_content_search") {
                    MobileContentSearchHeader(
                        hitCount = state.drawerContentSearchHits.size,
                        loading = state.drawerContentSearchLoading,
                        indexing = state.drawerContentSearchIndexing,
                    )
                }
                val contentErr = state.drawerContentSearchError
                if (!contentErr.isNullOrBlank() && state.drawerContentSearchHits.isEmpty()) {
                    item(key = "err_content_search") {
                        MobileContentSearchErrorCard(
                            message = contentErr,
                            onRetry = {
                                dismissKeyboard()
                                onRetryContentSearch()
                            },
                        )
                    }
                }
                items(
                    items = state.drawerContentSearchHits,
                    key = { hit ->
                        val hid = state.drawerContentSearchHitHostIds[hit.sessionId].orEmpty()
                        "content_hit_${hid}_${hit.sessionId}"
                    },
                ) { hit ->
                    val hitHostId = state.drawerContentSearchHitHostIds[hit.sessionId]
                    val hostName = if (isUnifiedAllHosts && !hitHostId.isNullOrBlank()) {
                        state.hostDisplayNameFor(hitHostId)
                    } else {
                        null
                    }
                    MobileContentSearchHitCard(
                        hit = hit,
                        query = state.drawerSearchQuery,
                        hostDisplayName = hostName,
                        onSelectMatch = { seq ->
                            showHostSwitcher = false
                            dismissKeyboard()
                            onJumpToSearchHit(hit.sessionId, seq, hitHostId, state.drawerSearchQuery)
                        },
                    )
                }
            }
        }

        HorizontalDivider(color = Everforest.Bg2)
        MobileDrawerActions(
            state = state,
            onSettings = {
                showHostSwitcher = false
                dismissKeyboard()
                showSettings = true
            },
            onUsage = {
                showHostSwitcher = false
                dismissKeyboard()
                onOpenUsage()
            },
            onNotifications = {
                showHostSwitcher = false
                dismissKeyboard()
                onOpenNotifications()
            },
            onAutomations = {
                showHostSwitcher = false
                dismissKeyboard()
                onOpenAutomations()
            },
            onRefresh = onRefresh,
        )
        }
    }

    if (showSettings) {
        MobileSettingsDialog(
            state = state,
            mobileAccounts = mobileAccounts,
            onLogoutTsnet = onLogoutTsnet,
            isDrawerVisible = isDrawerVisible,
            onDismiss = { showSettings = false },
            onPairAnotherHost = {
                showSettings = false
                onPairAnotherHost()
            },
            onLogout = onLogout,
            onOpenAppUpdate = onOpenAppUpdate,
            onCheckAppUpdate = onCheckAppUpdate,
            onCheckHubUpdate = onCheckHubUpdate,
            onApplyHubUpdate = onApplyHubUpdate,
            onCancelHubUpdate = onCancelHubUpdate,
            onToggleHubAutoUpdate = onToggleHubAutoUpdate,
            onSelectThemeMode = onSelectThemeMode,
            onToggleAutoDetectClipboardShare = onToggleAutoDetectClipboardShare,
            onRefreshBrowser = onRefreshBrowser,
            onSelectBrowser = onSelectBrowser,
            onUpsertCustomBrowser = onUpsertCustomBrowser,
            onRemoveCustomBrowser = onRemoveCustomBrowser,
            onClearBrowserFeedback = onClearBrowserFeedback,
        )
    }

    val targetHost = renamingHost
    if (targetHost != null) {
        RenameHostDialog(
            host = targetHost,
            onDismiss = { renamingHost = null },
            onConfirm = { nextName ->
                renamingHost = null
                onRenameHost(targetHost.hubId, nextName)
            },
        )
    }

    val pendingRemoveGroup = removingProjectGroup
    if (pendingRemoveGroup != null) {
        RemoveProjectDirectoryDialog(
            displayName = pendingRemoveGroup.displayName,
            fullPath = pendingRemoveGroup.fullPath,
            onDismiss = { removingProjectGroup = null },
            onConfirm = {
                removingProjectGroup = null
                onRemoveProjectDirectory(pendingRemoveGroup.fullPath)
            },
        )
    }
}

@Composable
internal fun SidebarFilterPill(
    label: String,
    selected: Boolean,
    engineId: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) Everforest.Bg2 else Color.Transparent,
        border = BorderStroke(1.dp, if (selected) Everforest.CodeGreen.copy(alpha = 0.6f) else Everforest.Bg2),
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable { onClick() },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (engineId != null) {
                EngineGlyphIcon(engineId = engineId, size = 12.dp)
            }
            Text(
                text = label,
                fontSize = 11.sp,
                color = if (selected) Everforest.CodeGreen else Everforest.Grey1,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            )
        }
    }
}

@Composable
private fun MobileNewSessionDraftRow(
    draftPreview: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val subtitleAnnotated = remember(draftPreview) {
        buildAnnotatedString {
            withStyle(SpanStyle(color = Everforest.SoftRed, fontWeight = FontWeight.SemiBold)) {
                append("[草稿] ")
            }
            withStyle(SpanStyle(color = Everforest.Grey2)) {
                append(draftPreview)
            }
        }
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = if (selected) Everforest.Bg2 else Everforest.Bg1.copy(alpha = 0.6f),
        border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = if (selected) 0.48f else 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp)
            .testTag("session_row_new_draft")
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(Everforest.SoftRed),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "新会话",
                    fontSize = 13.sp,
                    color = if (selected) Everforest.BoldGold else Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitleAnnotated,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = Everforest.BgRed,
                border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = 0.45f)),
                modifier = Modifier.testTag("session_draft_badge_new"),
            ) {
                Text(
                    text = "草稿",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.SoftRed,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun MobileSidebarSectionHeader(
    title: String,
    isGroupedByProject: Boolean,
    runningCount: Int = 0,
    onlyRunning: Boolean = false,
    showRunningFilter: Boolean = false,
    showAddDirectory: Boolean = false,
    onToggleOnlyRunning: () -> Unit = {},
    onToggleGroupingMode: () -> Unit,
    onAddDirectory: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 0.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.Grey1,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showRunningFilter) {
                SidebarRunningFilterPill(
                    runningCount = runningCount,
                    active = onlyRunning,
                    onClick = onToggleOnlyRunning,
                    modifier = Modifier.height(26.dp),
                )
            }
            if (showAddDirectory) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onAddDirectory)
                        .testTag("drawer_btn_add_directory"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.CreateNewFolder,
                            contentDescription = "添加项目目录",
                            tint = Everforest.CodeGreen,
                            modifier = Modifier.size(13.5.dp),
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (isGroupedByProject) Everforest.Bg1 else Color.Transparent,
                border = BorderStroke(
                    1.dp,
                    if (isGroupedByProject) Everforest.Green.copy(alpha = 0.4f) else Everforest.Bg2,
                ),
                modifier = Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(onClick = onToggleGroupingMode)
                    .testTag("drawer_btn_toggle_grouping"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = if (isGroupedByProject) Icons.Rounded.FolderCopy else Icons.Rounded.Schedule,
                        contentDescription = null,
                        tint = if (isGroupedByProject) Everforest.Green else Everforest.CommentGrey,
                        modifier = Modifier.size(12.dp),
                    )
                    Text(
                        text = if (isGroupedByProject) "按项目" else "按时间",
                        fontSize = 10.5.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isGroupedByProject) Everforest.Green else Everforest.Grey1,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileHostSectionHeader(
    section: SessionHostSection,
    collapsed: Boolean,
    isFirstSection: Boolean,
    onToggleCollapse: () -> Unit,
) {
    val dotColor = when (section.phase) {
        HostConnectionPhase.CONNECTED -> Everforest.Green
        HostConnectionPhase.CONNECTING, HostConnectionPhase.RECONNECTING -> Everforest.BoldGold
        HostConnectionPhase.OFFLINE -> Everforest.Grey0.copy(alpha = 0.6f)
    }
    val statusText = when (section.phase) {
        HostConnectionPhase.CONNECTED -> null
        HostConnectionPhase.CONNECTING -> "连接中"
        HostConnectionPhase.RECONNECTING -> "重连中"
        HostConnectionPhase.OFFLINE -> "离线"
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (isFirstSection) 2.dp else 8.dp, bottom = 1.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = Everforest.Bg1.copy(alpha = 0.88f),
            border = BorderStroke(0.8.dp, Everforest.Bg3.copy(alpha = 0.65f)),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(9.dp))
                .clickable(onClick = onToggleCollapse)
                .testTag("host_section_header_${section.hostId}"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 30.dp)
                    .padding(start = 7.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = if (collapsed) {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    } else {
                        Icons.Rounded.KeyboardArrowDown
                    },
                    contentDescription = if (collapsed) "展开主机 ${section.displayName}" else "折叠主机 ${section.displayName}",
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(15.dp),
                )
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = section.displayName,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (section.isOnline) Everforest.Fg else Everforest.Grey1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (statusText != null) {
                        Text(
                            text = statusText,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            color = if (section.phase == HostConnectionPhase.OFFLINE) {
                                Everforest.Grey0
                            } else {
                                Everforest.BoldGold
                            },
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
                if (collapsed) {
                    SidebarHeaderActivityBadges(
                        runningCount = section.runningCount,
                        waitingCount = section.waitingPermissionCount,
                        unreadCount = section.unreadCount,
                        unreadBadgeTestTag = "host_section_unread_${section.hostId}",
                    )
                    if (section.draftCount > 0) {
                        Box(
                            modifier = Modifier
                                .size(5.5.dp)
                                .clip(CircleShape)
                                .background(Everforest.SoftRed),
                        )
                    }
                }
                Text(
                    text = "${section.totalSessionCount}",
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.End,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .widthIn(min = 20.dp)
                        .testTag("host_section_count_${section.hostId}"),
                )
            }
        }
    }
}

private fun LazyListScope.mobileProjectGroupEntries(
    state: ConsoleUiState,
    group: SessionProjectGroup,
    groupHostId: String?,
    nestedInHostSection: Boolean,
    onDismissChrome: () -> Unit,
    onDismissKeyboard: () -> Unit,
    onSelectSessionOnHost: (String, String?) -> Unit,
    onTogglePin: (String, String?) -> Unit,
    onRequestRenameSessionOnHost: (SessionMeta, String?) -> Unit,
    onRequestMoveSessionWorkspaceOnHost: (SessionMeta, String?) -> Unit,
    onRequestForkSessionOnHost: (SessionMeta, String?) -> Unit,
    onRegenerateSessionTitleOnHost: (String, String?) -> Unit,
    onToggleArchiveSessionOnHost: (String, Boolean, String?) -> Unit,
    onMarkSessionReadOnHost: (String, String?) -> Unit,
    onMarkSessionUnreadOnHost: (String, String?) -> Unit,
    onToggleTopicCollapsed: (String, String?) -> Unit,
    onInspectTopic: (String, String?) -> Unit,
    onNewSessionInTopic: (TopicSummary, String?) -> Unit,
    onRequestPromoteSessionToTopic: (SessionMeta, String?) -> Unit,
    onRequestAssignSessionTopic: (SessionMeta, String?) -> Unit,
    onRequestDistillSessionToTopic: (SessionMeta, String?) -> Unit,
    onTogglePinTopic: (TopicSummary, String?) -> Unit,
    onRequestEditTopic: (TopicSummary, String?) -> Unit,
    onToggleArchiveTopic: (TopicSummary, String?) -> Unit,
    onRequestDeleteTopic: (TopicSummary, String?) -> Unit,
    onToggleNoiseExpanded: (String) -> Unit,
) {
    val supportsTopics = state.hostSupportsTopics(groupHostId)
    val breakdown = group.topicBreakdown
    if (breakdown != null && breakdown.hasTopics) {
        for (entry in breakdown.entries) {
            when (entry) {
                is ProjectSidebarEntry.TopicEntry -> {
                    val topicGroup = entry.group
                    val topic = topicGroup.topic
                    val topicCollapsed = state.isTopicCollapsed(groupHostId, topic.id)
                    item(key = "topic_${group.hostId}_${topic.id}") {
                        MobileTopicSidebarRow(
                            group = topicGroup,
                            collapsed = topicCollapsed,
                            inspected = state.topicsUi.inspectedTopicId == topic.id &&
                                (state.topicsUi.inspectedTopicHostId == null || state.topicsUi.inspectedTopicHostId == groupHostId),
                            nestedInHostSection = nestedInHostSection,
                            onToggleCollapse = { onToggleTopicCollapsed(topic.id, groupHostId) },
                            onInspectTopic = {
                                onDismissChrome()
                                onInspectTopic(topic.id, groupHostId)
                            },
                            onNewSessionInTopic = {
                                onDismissChrome()
                                onNewSessionInTopic(topic, groupHostId)
                            },
                            onTogglePin = { onTogglePinTopic(topic, groupHostId) },
                            onEditTopic = {
                                onDismissKeyboard()
                                onRequestEditTopic(topic, groupHostId)
                            },
                            onToggleArchive = { onToggleArchiveTopic(topic, groupHostId) },
                            onDeleteTopic = {
                                onDismissKeyboard()
                                onRequestDeleteTopic(topic, groupHostId)
                            },
                        )
                    }
                    if (!topicCollapsed) {
                        items(topicGroup.sessions, key = { hostScopedKey(group.hostId, it.id) }) { sess ->
                            val isUnread = !sess.archived &&
                                sess.state != SessionState.RUNNING &&
                                sess.state != SessionState.WAITING_PERMISSION &&
                                state.isSessionUnread(sess.id, groupHostId)
                            SessionDrawerRow(
                                session = sess,
                                selected = state.isActiveSession(sess.id, groupHostId),
                                isPinned = false,
                                allowPin = true,
                                isUnread = isUnread,
                                groupedProjectDisplayName = group.displayName,
                                nestedInHostSection = nestedInHostSection,
                                nestedInTopic = true,
                                draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                                onClick = {
                                    onDismissChrome()
                                    onSelectSessionOnHost(sess.id, groupHostId)
                                },
                                onTogglePin = { onTogglePin(sess.id, groupHostId) },
                                onRename = {
                                    onDismissKeyboard()
                                    onRequestRenameSessionOnHost(sess, groupHostId)
                                },
                                allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                onMoveWorkspace = {
                                    onDismissKeyboard()
                                    onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                                },
                                onFork = if (state.canForkSession(sess, groupHostId)) {
                                    {
                                        onDismissKeyboard()
                                        onRequestForkSessionOnHost(sess, groupHostId)
                                    }
                                } else {
                                    null
                                },
                                showTopicActions = supportsTopics,
                                onInspectSessionTopic = {
                                    onDismissChrome()
                                    onInspectTopic(topic.id, groupHostId)
                                },
                                onAssignToTopic = {
                                    onDismissKeyboard()
                                    onRequestAssignSessionTopic(sess, groupHostId)
                                },
                                onDistillToTopic = {
                                    onDismissKeyboard()
                                    onRequestDistillSessionToTopic(sess, groupHostId)
                                },
                                onRegenerateTitle = {
                                    onDismissKeyboard()
                                    onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                                },
                                onToggleArchive = {
                                    onDismissKeyboard()
                                    onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId)
                                },
                                onMarkRead = {
                                    onDismissKeyboard()
                                    onMarkSessionReadOnHost(sess.id, groupHostId)
                                },
                                onMarkUnread = {
                                    onDismissKeyboard()
                                    onMarkSessionUnreadOnHost(sess.id, groupHostId)
                                },
                            )
                        }
                    }
                }
                is ProjectSidebarEntry.SessionEntry -> {
                    val sess = entry.session
                    item(key = hostScopedKey(group.hostId, sess.id)) {
                        val isUnread = !sess.archived &&
                            sess.state != SessionState.RUNNING &&
                            sess.state != SessionState.WAITING_PERMISSION &&
                            state.isSessionUnread(sess.id, groupHostId)
                        SessionDrawerRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, groupHostId),
                            isPinned = false,
                            allowPin = true,
                            isUnread = isUnread,
                            groupedProjectDisplayName = group.displayName,
                            nestedInHostSection = nestedInHostSection,
                            draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                            onClick = {
                                onDismissChrome()
                                onSelectSessionOnHost(sess.id, groupHostId)
                            },
                            onTogglePin = { onTogglePin(sess.id, groupHostId) },
                            onRename = {
                                onDismissKeyboard()
                                onRequestRenameSessionOnHost(sess, groupHostId)
                            },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = {
                                onDismissKeyboard()
                                onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                            },
                            onFork = if (state.canForkSession(sess, groupHostId)) {
                                {
                                    onDismissKeyboard()
                                    onRequestForkSessionOnHost(sess, groupHostId)
                                }
                            } else {
                                null
                            },
                            showTopicActions = supportsTopics,
                            onPromoteToTopic = {
                                onDismissKeyboard()
                                onRequestPromoteSessionToTopic(sess, groupHostId)
                            },
                            onAssignToTopic = {
                                onDismissKeyboard()
                                onRequestAssignSessionTopic(sess, groupHostId)
                            },
                            onDistillToTopic = {
                                onDismissKeyboard()
                                onRequestDistillSessionToTopic(sess, groupHostId)
                            },
                            onRegenerateTitle = {
                                onDismissKeyboard()
                                onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                            },
                            onToggleArchive = {
                                onDismissKeyboard()
                                onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId)
                            },
                            onMarkRead = {
                                onDismissKeyboard()
                                onMarkSessionReadOnHost(sess.id, groupHostId)
                            },
                            onMarkUnread = {
                                onDismissKeyboard()
                                onMarkSessionUnreadOnHost(sess.id, groupHostId)
                            },
                        )
                    }
                }
            }
        }
        if (breakdown.collapsibleNoiseSessions.isNotEmpty()) {
            val noiseExpanded = state.isNoiseProjectExpanded(group.key)
            item(key = "noise_${group.key}") {
                SidebarNoiseBucketRow(
                    projectKey = group.key,
                    count = breakdown.collapsibleNoiseSessions.size,
                    expanded = noiseExpanded,
                    nestedInHostSection = nestedInHostSection,
                    onToggle = { onToggleNoiseExpanded(group.key) },
                )
            }
            if (noiseExpanded) {
                items(breakdown.collapsibleNoiseSessions, key = { hostScopedKey(group.hostId, it.id) }) { sess ->
                    SessionDrawerRow(
                        session = sess,
                        selected = state.isActiveSession(sess.id, groupHostId),
                        isPinned = false,
                        allowPin = true,
                        isUnread = false,
                        groupedProjectDisplayName = group.displayName,
                        nestedInHostSection = nestedInHostSection,
                        draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                        onClick = {
                            onDismissChrome()
                            onSelectSessionOnHost(sess.id, groupHostId)
                        },
                        onTogglePin = { onTogglePin(sess.id, groupHostId) },
                        onRename = {
                            onDismissKeyboard()
                            onRequestRenameSessionOnHost(sess, groupHostId)
                        },
                        allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                        onMoveWorkspace = {
                            onDismissKeyboard()
                            onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                        },
                        onFork = null,
                        showTopicActions = supportsTopics,
                        onAssignToTopic = {
                            onDismissKeyboard()
                            onRequestAssignSessionTopic(sess, groupHostId)
                        },
                        onRegenerateTitle = {
                            onDismissKeyboard()
                            onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                        },
                        onToggleArchive = {
                            onDismissKeyboard()
                            onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId)
                        },
                        onMarkRead = {
                            onDismissKeyboard()
                            onMarkSessionReadOnHost(sess.id, groupHostId)
                        },
                        onMarkUnread = {
                            onDismissKeyboard()
                            onMarkSessionUnreadOnHost(sess.id, groupHostId)
                        },
                    )
                }
            }
        }
    } else {
        items(group.sessions, key = { hostScopedKey(group.hostId, it.id) }) { sess ->
            val isUnread = !sess.archived &&
                sess.state != SessionState.RUNNING &&
                sess.state != SessionState.WAITING_PERMISSION &&
                state.isSessionUnread(sess.id, groupHostId)
            SessionDrawerRow(
                session = sess,
                selected = state.isActiveSession(sess.id, groupHostId),
                isPinned = false,
                allowPin = true,
                isUnread = isUnread,
                groupedProjectDisplayName = group.displayName,
                nestedInHostSection = nestedInHostSection,
                draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                onClick = {
                    onDismissChrome()
                    onSelectSessionOnHost(sess.id, groupHostId)
                },
                onTogglePin = { onTogglePin(sess.id, groupHostId) },
                onRename = {
                    onDismissKeyboard()
                    onRequestRenameSessionOnHost(sess, groupHostId)
                },
                allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                onMoveWorkspace = {
                    onDismissKeyboard()
                    onRequestMoveSessionWorkspaceOnHost(sess, groupHostId)
                },
                onFork = if (state.canForkSession(sess, groupHostId)) {
                    {
                        onDismissKeyboard()
                        onRequestForkSessionOnHost(sess, groupHostId)
                    }
                } else {
                    null
                },
                showTopicActions = supportsTopics,
                onPromoteToTopic = {
                    onDismissKeyboard()
                    onRequestPromoteSessionToTopic(sess, groupHostId)
                },
                onAssignToTopic = {
                    onDismissKeyboard()
                    onRequestAssignSessionTopic(sess, groupHostId)
                },
                onDistillToTopic = if (state.topicsForHost(groupHostId).isNotEmpty()) {
                    {
                        onDismissKeyboard()
                        onRequestDistillSessionToTopic(sess, groupHostId)
                    }
                } else {
                    null
                },
                onRegenerateTitle = {
                    onDismissKeyboard()
                    onRegenerateSessionTitleOnHost(sess.id, groupHostId)
                },
                onToggleArchive = {
                    onDismissKeyboard()
                    onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId)
                },
                onMarkRead = {
                    onDismissKeyboard()
                    onMarkSessionReadOnHost(sess.id, groupHostId)
                },
                onMarkUnread = {
                    onDismissKeyboard()
                    onMarkSessionUnreadOnHost(sess.id, groupHostId)
                },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MobileProjectGroupHeader(
    group: SessionProjectGroup,
    collapsed: Boolean,
    showNewSessionButton: Boolean,
    showNewTopicAction: Boolean = false,
    showRemoveButton: Boolean = false,
    showHostBadge: Boolean = false,
    nestedInHostSection: Boolean = false,
    reserveNewSessionSlot: Boolean = false,
    onToggleCollapse: () -> Unit,
    onNewSessionInProject: () -> Unit,
    onNewTopicInProject: () -> Unit = {},
    onRemoveProject: () -> Unit = {},
) {
    val hasSessions = group.sessions.isNotEmpty() || group.topicBreakdown?.hasTopics == true
    var projectMenuOpen by remember(group.key) { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxWidth()) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sidebarHostSectionRail(nestedInHostSection)
            .padding(top = 4.dp, bottom = 1.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Everforest.Bg1.copy(alpha = 0.45f))
            .combinedClickable(
                onClick = onToggleCollapse,
                onLongClick = if (showNewTopicAction) {
                    { projectMenuOpen = true }
                } else {
                    null
                },
            )
            .heightIn(min = 36.dp)
            .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp)
            .testTag("project_group_header_${group.key}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (hasSessions) {
            Icon(
                imageVector = if (collapsed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (collapsed) "展开项目" else "折叠项目",
                tint = Everforest.CommentGrey,
                modifier = Modifier.size(15.dp),
            )
        } else {
            Spacer(Modifier.size(15.dp))
        }
        Icon(
            imageVector = if (collapsed || !hasSessions) Icons.Rounded.Folder else Icons.Rounded.FolderOpen,
            contentDescription = null,
            tint = if (group.isFallback) Everforest.Grey1 else Everforest.Aqua.copy(alpha = 0.88f),
            modifier = Modifier.size(14.dp),
        )
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(
                text = group.displayName,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (group.isFallback) Everforest.Grey1 else Everforest.HeadingWarm,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (showHostBadge && !group.hostDisplayName.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.Bg2.copy(alpha = 0.85f),
                    modifier = Modifier.testTag("project_group_host_badge_${group.key}"),
                ) {
                    Text(
                        text = group.hostDisplayName,
                        fontSize = 9.5.sp,
                        lineHeight = 12.sp,
                        color = Everforest.Aqua.copy(alpha = 0.9f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 82.dp)
                            .padding(horizontal = 4.5.dp, vertical = 1.dp),
                    )
                }
            }
        }
        SidebarHeaderActivityBadges(
            runningCount = group.runningCount,
            waitingCount = group.waitingPermissionCount,
            unreadCount = group.unreadCount,
            unreadBadgeTestTag = "project_group_unread_${group.key}",
        )
        if (collapsed && group.draftCount > 0) {
            Box(
                modifier = Modifier
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(Everforest.SoftRed),
            )
        }
        Text(
            text = "${group.sessions.size}",
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontFamily = FontFamily.Monospace,
            textAlign = TextAlign.End,
            color = Everforest.CommentGrey,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier
                .widthIn(min = 20.dp)
                .let { if (!showNewSessionButton && !reserveNewSessionSlot) it.padding(end = 4.dp) else it }
                .testTag("project_group_count_${group.key}"),
        )
        if (showRemoveButton) {
            IconButton(
                onClick = onRemoveProject,
                modifier = Modifier
                    .size(26.dp)
                    .testTag("project_group_remove_${group.key}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "移除项目目录",
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        if (showNewSessionButton) {
            IconButton(
                onClick = onNewSessionInProject,
                modifier = Modifier
                    .size(28.dp)
                    .testTag("project_group_new_${group.key}"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "在 ${group.displayName} 中新建会话",
                    tint = Everforest.Green,
                    modifier = Modifier.size(16.dp),
                )
            }
        } else if (reserveNewSessionSlot) {
            Spacer(Modifier.size(28.dp))
        }
    }
    if (showNewTopicAction) {
        DropdownMenu(
            expanded = projectMenuOpen,
            onDismissRequest = { projectMenuOpen = false },
            containerColor = Everforest.Bg1,
        ) {
            DropdownMenuItem(
                text = { Text("在 ${group.displayName} 中新建会话", fontSize = 13.sp, color = Everforest.Fg) },
                leadingIcon = { Icon(Icons.Rounded.Add, null, tint = Everforest.Green, modifier = Modifier.size(16.dp)) },
                onClick = {
                    projectMenuOpen = false
                    onNewSessionInProject()
                },
            )
            DropdownMenuItem(
                text = { Text("新建专题…", fontSize = 13.sp, color = Everforest.Aqua) },
                leadingIcon = { Icon(LeworkTopicIcon, null, tint = Everforest.Aqua, modifier = Modifier.size(16.dp)) },
                onClick = {
                    projectMenuOpen = false
                    onNewTopicInProject()
                },
            )
        }
    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionDrawerRow(
    session: SessionMeta,
    selected: Boolean,
    isPinned: Boolean = false,
    allowPin: Boolean = false,
    isUnread: Boolean = false,
    showQuickUnarchive: Boolean = false,
    groupedProjectDisplayName: String? = null,
    nestedInHostSection: Boolean = false,
    nestedInTopic: Boolean = false,
    hostDisplayName: String? = null,
    draftPreview: String? = null,
    onClick: () -> Unit,
    onTogglePin: () -> Unit = {},
    onRename: () -> Unit = {},
    allowMoveWorkspace: Boolean = true,
    onMoveWorkspace: () -> Unit = {},
    onFork: (() -> Unit)? = null,
    showTopicActions: Boolean = false,
    onInspectSessionTopic: (() -> Unit)? = null,
    onPromoteToTopic: (() -> Unit)? = null,
    onAssignToTopic: (() -> Unit)? = null,
    onDistillToTopic: (() -> Unit)? = null,
    onRegenerateTitle: () -> Unit = {},
    onToggleArchive: () -> Unit = {},
    onMarkRead: () -> Unit = {},
    onMarkUnread: () -> Unit = {},
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val isWaiting = session.state == SessionState.WAITING_PERMISSION
    val isRunning = session.state == SessionState.RUNNING
    val effectiveUnread = isUnread && !session.archived && !isRunning && !isWaiting
    val titleColor = when {
        selected -> Everforest.BoldGold
        effectiveUnread -> Everforest.BoldFg
        else -> Everforest.Fg
    }
    val nowMs = if (isRunning) {
        LocalSidebarAnimationPhase.current.nowMs.value
    } else {
        remember(session.id, session.updatedAt) { epochMillis() }
    }
    val subtitleAnnotated = remember(session, selected, groupedProjectDisplayName, hostDisplayName, draftPreview, nowMs, effectiveUnread) {
        buildSidebarSessionSubtitle(
            session = session,
            selected = selected,
            groupedProjectDisplayName = groupedProjectDisplayName,
            hostDisplayName = hostDisplayName,
            draftPreview = draftPreview,
            nowMs = nowMs,
            isUnread = effectiveUnread,
        )
    }
    val showsDraftPreviewTag = !selected && draftPreview != null && !isWaiting && !isRunning

    Box(modifier = Modifier.fillMaxWidth().sidebarHostSectionRail(nestedInHostSection)) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = when {
                selected -> Everforest.Bg2
                isWaiting -> Everforest.BgYellow.copy(alpha = 0.24f)
                effectiveUnread -> Everforest.BgBlue.copy(alpha = 0.22f)
                else -> Color.Transparent
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("session_row_${session.id}")
                .clip(RoundedCornerShape(10.dp))
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { menuExpanded = true },
                ),
        ) {
            Row(
                modifier = Modifier.padding(
                    start = when {
                        nestedInTopic -> 28.dp
                        groupedProjectDisplayName != null -> 18.dp
                        else -> 9.dp
                    },
                    end = 6.dp,
                    top = 7.5.dp,
                    bottom = 7.5.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                SidebarSessionLeadingIndicator(session = session)
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (nestedInTopic && session.topicRole != null) {
                            TopicRoleBadgePill(role = session.topicRole)
                        }
                        Text(
                            text = session.title,
                            fontSize = 13.sp,
                            color = titleColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = if (selected || effectiveUnread) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                    Text(
                        text = subtitleAnnotated,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (showsDraftPreviewTag) {
                            Modifier.testTag("session_draft_preview_${session.id}")
                        } else {
                            Modifier
                        },
                    )
                }
                if (isWaiting) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.BgYellow,
                        border = BorderStroke(1.dp, Everforest.Yellow.copy(alpha = 0.55f)),
                    ) {
                        Text(
                            text = "待审批",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldGold,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                } else if (isRunning && !session.queuedPrompts.isNullOrEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg3),
                    ) {
                        Text(
                            text = "队列 ${session.queuedPrompts.size}",
                            fontSize = 10.sp,
                            color = Everforest.CommentGrey,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                } else if (!selected && draftPreview != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (effectiveUnread) {
                            SidebarUnreadDot(
                                size = 6.5.dp,
                                modifier = Modifier.testTag("session_unread_dot_${session.id}"),
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Everforest.BgRed,
                            border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = 0.45f)),
                            modifier = Modifier.testTag("session_draft_badge_${session.id}"),
                        ) {
                            Text(
                                text = "草稿",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.SoftRed,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                    }
                } else if (effectiveUnread) {
                    SidebarUnreadDot(
                        size = 7.dp,
                        modifier = Modifier.testTag("session_unread_dot_${session.id}"),
                    )
                }
                if (showQuickUnarchive) {
                    IconButton(
                        onClick = onToggleArchive,
                        modifier = Modifier
                            .size(28.dp)
                            .testTag("session_unarchive_${session.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Unarchive,
                            contentDescription = "移出归档",
                            tint = Everforest.Green,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier
                        .size(28.dp)
                        .testTag("session_more_${session.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreHoriz,
                        contentDescription = "会话操作",
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            containerColor = Everforest.Bg1,
        ) {
            if (!session.archived && !isRunning && !isWaiting) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (effectiveUnread) "标为已读" else "标为未读",
                            fontSize = 13.sp,
                            color = if (effectiveUnread) Everforest.Blue else Everforest.Fg,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (effectiveUnread) Icons.Rounded.DoneAll else Icons.Rounded.MarkChatUnread,
                            contentDescription = null,
                            tint = Everforest.Blue,
                            modifier = Modifier.size(15.dp),
                        )
                    },
                    modifier = Modifier.testTag("session_menu_toggle_unread_${session.id}"),
                    onClick = {
                        menuExpanded = false
                        if (effectiveUnread) onMarkRead() else onMarkUnread()
                    },
                )
            }
            if (allowPin && !session.archived) {
                DropdownMenuItem(
                    text = {
                        Text(
                            text = if (isPinned) "取消置顶" else "置顶会话",
                            fontSize = 13.sp,
                            color = Everforest.Fg,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = LeworkPinIcon,
                            contentDescription = null,
                            tint = if (isPinned) Everforest.CommentGrey else Everforest.BoldGold,
                            modifier = Modifier.size(15.dp),
                        )
                    },
                    modifier = Modifier.testTag("session_menu_pin_${session.id}"),
                    onClick = {
                        menuExpanded = false
                        onTogglePin()
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("重命名会话", fontSize = 13.sp, color = Everforest.Fg) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = null,
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    menuExpanded = false
                    onRename()
                },
            )
            if (onFork != null) {
                DropdownMenuItem(
                    text = { Text("分叉新会话", fontSize = 13.sp, color = Everforest.Fg) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    modifier = Modifier.testTag("session_menu_fork_${session.id}"),
                    onClick = {
                        menuExpanded = false
                        onFork()
                    },
                )
            }
            if (showTopicActions && !session.archived) {
                if (onInspectSessionTopic != null) {
                    DropdownMenuItem(
                        text = { Text("查看所属专题", fontSize = 13.sp, color = Everforest.Aqua) },
                        leadingIcon = { Icon(LeworkTopicIcon, null, tint = Everforest.Aqua, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onInspectSessionTopic()
                        },
                    )
                }
                if (onPromoteToTopic != null && session.topicId.isNullOrBlank()) {
                    DropdownMenuItem(
                        text = { Text("升级为专题…", fontSize = 13.sp, color = Everforest.Aqua) },
                        leadingIcon = { Icon(LeworkTopicIcon, null, tint = Everforest.Aqua, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onPromoteToTopic()
                        },
                    )
                }
                if (onAssignToTopic != null) {
                    DropdownMenuItem(
                        text = { Text(if (session.topicId.isNullOrBlank()) "归入专题…" else "更换或移出专题…", fontSize = 13.sp, color = Everforest.Fg) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null, tint = Everforest.Aqua, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onAssignToTopic()
                        },
                    )
                }
                if (onDistillToTopic != null) {
                    DropdownMenuItem(
                        text = { Text("沉淀要点到专题…", fontSize = 13.sp, color = Everforest.Fg) },
                        leadingIcon = { Icon(Icons.Rounded.AutoAwesome, null, tint = Everforest.BoldGold, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onDistillToTopic()
                        },
                    )
                }
            }
            DropdownMenuItem(
                text = { Text("智能生成标题", fontSize = 13.sp, color = Everforest.Fg) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.AutoAwesome,
                        contentDescription = null,
                        tint = Everforest.Green,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    menuExpanded = false
                    onRegenerateTitle()
                },
            )
            if (allowMoveWorkspace && session.worktree == null) {
                DropdownMenuItem(
                    text = { Text("归类到项目目录…", fontSize = 13.sp, color = Everforest.Fg) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.DriveFileMove,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                    modifier = Modifier.testTag("session_menu_move_workspace_${session.id}"),
                    onClick = {
                        menuExpanded = false
                        onMoveWorkspace()
                    },
                )
            }
            DropdownMenuItem(
                text = {
                    Text(
                        text = if (session.archived) "移出归档" else "归档会话",
                        fontSize = 13.sp,
                        color = Everforest.Fg,
                    )
                },
                leadingIcon = {
                    Icon(
                        imageVector = if (session.archived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        contentDescription = null,
                        tint = if (session.archived) Everforest.Green else Everforest.CommentGrey,
                        modifier = Modifier.size(16.dp),
                    )
                },
                onClick = {
                    menuExpanded = false
                    onToggleArchive()
                },
            )
        }
    }
}

@Composable
internal fun RenameSessionDialog(
    session: SessionMeta,
    isRegeneratingTitle: Boolean = false,
    onRegenerateTitle: (() -> Unit)? = null,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember(session.id, session.title) {
        mutableStateOf(TextFieldValue(text = session.title, selection = TextRange(0, session.title.length)))
    }
    val focusRequester = remember { FocusRequester() }
    val dismissKeyboard = rememberKeyboardDismisser()

    LaunchedEffect(session.id) {
        withFrameNanos {}
        runCatching { focusRequester.requestFocus() }
    }

    ModalEscapeEffect(
        onDismiss = {
            dismissKeyboard()
            onDismiss()
        },
    )

    AlertDialog(
        onDismissRequest = {
            dismissKeyboard()
            onDismiss()
        },
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        title = {
            Text(
                text = "重命名会话",
                fontSize = 16.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "设置清晰的任务名称便于随时查找（仅修改显示名称，不影响原始对话记录）：",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = Everforest.CommentGrey,
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (draft.text.isEmpty()) {
                                Text(
                                    text = "输入自定义会话名称…",
                                    fontSize = 14.sp,
                                    color = Everforest.Grey0,
                                )
                            }
                            BasicTextField(
                                value = draft,
                                onValueChange = { if (it.text.length <= 120) draft = it },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        if (draft.text.trim().isNotEmpty()) {
                                            dismissKeyboard()
                                            onConfirm(draft.text.trim())
                                        }
                                    },
                                ),
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = Everforest.Fg,
                                ),
                                cursorBrush = SolidColor(Everforest.Green),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        val isEnter = ev.key == Key.Enter || ev.key == Key.NumPadEnter
                                        if (isEnter && draft.composition == null && !ev.isShiftPressed && !ev.isAltPressed && !ev.isMetaPressed && !ev.isCtrlPressed) {
                                            if (draft.text.trim().isNotEmpty()) {
                                                dismissKeyboard()
                                                onConfirm(draft.text.trim())
                                            }
                                            return@onPreviewKeyEvent true
                                        }
                                        false
                                    }
                                    .testTag("rename_session_input"),
                            )
                        }
                        if (draft.text.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { draft = TextFieldValue("") },
                            )
                        }
                    }
                }
                if (onRegenerateTitle != null || !session.customTitle.isNullOrBlank()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (onRegenerateTitle != null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = !isRegeneratingTitle) {
                                        dismissKeyboard()
                                        onRegenerateTitle()
                                    }
                                    .padding(vertical = 2.dp, horizontal = 2.dp)
                                    .testTag("rename_session_regenerate"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.AutoAwesome,
                                    contentDescription = null,
                                    tint = Everforest.Green,
                                    modifier = Modifier.size(13.5.dp),
                                )
                                Text(
                                    text = if (isRegeneratingTitle) "正在生成标题…" else "智能生成标题",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Green,
                                )
                            }
                        }
                        if (!session.customTitle.isNullOrBlank()) {
                            Text(
                                text = "恢复自动标题",
                                fontSize = 12.sp,
                                color = Everforest.BoldGold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .clickable { onConfirm("") }
                                    .padding(vertical = 2.dp)
                                    .testTag("rename_session_restore_auto"),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = draft.text.trim().isNotEmpty(),
                onClick = {
                    dismissKeyboard()
                    onConfirm(draft.text.trim())
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
                modifier = Modifier.testTag("rename_session_confirm"),
            ) {
                Text("保存", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    dismissKeyboard()
                    onDismiss()
                },
            ) {
                Text("取消", color = Everforest.Grey1)
            }
        },
    )
}

@Composable
internal fun RenameHostDialog(
    host: PairedHost,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember(host.hubId, host.displayName) {
        mutableStateOf(TextFieldValue(text = host.displayName, selection = TextRange(0, host.displayName.length)))
    }
    val focusRequester = remember { FocusRequester() }
    val dismissKeyboard = rememberKeyboardDismisser()

    LaunchedEffect(host.hubId) {
        withFrameNanos {}
        runCatching { focusRequester.requestFocus() }
    }

    ModalEscapeEffect(
        onDismiss = {
            dismissKeyboard()
            onDismiss()
        },
    )

    AlertDialog(
        onDismissRequest = {
            dismissKeyboard()
            onDismiss()
        },
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        title = {
            Text(
                text = "重命名主机",
                fontSize = 16.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "设置易于识别的主机名称（默认名称：${host.name}，仅保存在本客户端）：",
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = Everforest.CommentGrey,
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            if (draft.text.isEmpty()) {
                                Text(
                                    text = "输入主机名称…",
                                    fontSize = 14.sp,
                                    color = Everforest.Grey0,
                                )
                            }
                            BasicTextField(
                                value = draft,
                                onValueChange = { if (it.text.length <= 64) draft = it },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                                keyboardActions = KeyboardActions(
                                    onDone = {
                                        if (draft.text.trim().isNotEmpty()) {
                                            dismissKeyboard()
                                            onConfirm(draft.text.trim())
                                        }
                                    },
                                ),
                                textStyle = TextStyle(
                                    fontSize = 14.sp,
                                    color = Everforest.Fg,
                                ),
                                cursorBrush = SolidColor(Everforest.Green),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(focusRequester)
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                        val isEnter = ev.key == Key.Enter || ev.key == Key.NumPadEnter
                                        if (isEnter && draft.composition == null && !ev.isShiftPressed && !ev.isAltPressed && !ev.isMetaPressed && !ev.isCtrlPressed) {
                                            if (draft.text.trim().isNotEmpty()) {
                                                dismissKeyboard()
                                                onConfirm(draft.text.trim())
                                            }
                                            return@onPreviewKeyEvent true
                                        }
                                        false
                                    }
                                    .testTag("rename_host_input"),
                            )
                        }
                        if (draft.text.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { draft = TextFieldValue("") },
                            )
                        }
                    }
                }
                if (!host.customName.isNullOrBlank()) {
                    Text(
                        text = "恢复默认名称",
                        fontSize = 12.sp,
                        color = Everforest.BoldGold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .clickable {
                                dismissKeyboard()
                                onConfirm("")
                            }
                            .padding(vertical = 2.dp)
                            .testTag("rename_host_reset"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = draft.text.trim().isNotEmpty(),
                onClick = {
                    dismissKeyboard()
                    onConfirm(draft.text.trim())
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
                modifier = Modifier.testTag("rename_host_confirm"),
            ) {
                Text("保存", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    dismissKeyboard()
                    onDismiss()
                },
            ) {
                Text("取消", color = Everforest.Grey1)
            }
        },
    )
}

@Composable
private fun MobileContentSearchHeader(
    hitCount: Int,
    loading: Boolean,
    indexing: Boolean,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp, bottom = 3.dp, start = 4.dp, end = 4.dp)
            .testTag("drawer_hdr_content_search"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Search,
            contentDescription = null,
            tint = Everforest.Green,
            modifier = Modifier.size(12.dp),
        )
        Text(
            text = "消息内容匹配",
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.Green,
        )
        if (hitCount > 0) {
            Text(
                text = "$hitCount",
                fontSize = 10.sp,
                color = Everforest.Green.copy(alpha = 0.78f),
            )
        }
        Spacer(Modifier.weight(1f))
        if (loading || indexing) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                CircularProgressIndicator(
                    color = Everforest.Green,
                    strokeWidth = 1.6.dp,
                    modifier = Modifier.size(10.dp),
                )
                Text(
                    text = if (loading) "搜索中…" else "索引更新中…",
                    fontSize = 10.sp,
                    color = Everforest.CommentGrey,
                )
            }
        }
    }
}

@Composable
private fun MobileContentSearchErrorCard(
    message: String,
    onRetry: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgRed.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.35f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("drawer_content_search_error"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = message,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = Everforest.SoftRed,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "重新检索",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Green,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = onRetry)
                    .padding(horizontal = 6.dp, vertical = 3.dp)
                    .testTag("drawer_content_search_retry"),
            )
        }
    }
}

@Composable
private fun MobileContentSearchHitCard(
    hit: SessionSearchHit,
    query: String,
    hostDisplayName: String?,
    onSelectMatch: (seq: Int) -> Unit,
) {
    val displayedMatches = remember(hit.matches) { hit.matches.take(2) }
    val primarySeq = displayedMatches.firstOrNull()?.seq ?: 0
    val folderLabel = remember(hit.cwd) {
        val norm = normalizeProjectPath(hit.cwd)
        if (norm.isEmpty() || isHomeOrRootProjectPath(norm)) {
            null
        } else {
            norm.substringAfterLast('/').takeIf { it.isNotBlank() }
        }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3.copy(alpha = 0.8f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onSelectMatch(primarySeq) }
            .testTag("drawer_content_hit_${hit.sessionId}"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                EngineGlyphIcon(
                    engineId = hit.engineId,
                    size = 12.dp,
                )
                Text(
                    text = hit.title.ifBlank { "未命名会话" },
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hit.archived == true) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = "已归档",
                            fontSize = 9.5.sp,
                            lineHeight = 12.sp,
                            color = Everforest.Grey1,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                        )
                    }
                }
            }

            if (!hostDisplayName.isNullOrBlank() || !folderLabel.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!hostDisplayName.isNullOrBlank()) {
                        Text(
                            text = hostDisplayName,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (!folderLabel.isNullOrBlank()) {
                        Text(
                            text = folderLabel,
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            color = Everforest.Grey0,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            for (match in displayedMatches) {
                val isUser = match.role == SearchMatchRole.USER
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Bg0.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(7.dp))
                        .clickable { onSelectMatch(match.seq) }
                        .testTag("drawer_content_match_${hit.sessionId}_${match.seq}"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 7.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = if (isUser) {
                                Everforest.Aqua.copy(alpha = 0.16f)
                            } else {
                                Everforest.Green.copy(alpha = 0.14f)
                            },
                            modifier = Modifier
                                .padding(top = 1.dp)
                                .widthIn(min = 20.dp),
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                            ) {
                                Text(
                                    text = if (isUser) "我" else "AI",
                                    fontSize = 9.5.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isUser) Everforest.Aqua else Everforest.Green,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                        }
                        Text(
                            text = highlightPlainTextForSearch(
                                text = match.snippet,
                                query = query,
                            ),
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = Everforest.Grey2,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}


