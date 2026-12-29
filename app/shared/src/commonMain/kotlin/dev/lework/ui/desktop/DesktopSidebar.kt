package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.PairedHost
import dev.lework.platform.epochMillis
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicSummary
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.store.ProjectSidebarEntry
import dev.lework.store.sidebarPluginScope
import dev.lework.store.HostConnectionPhase
import dev.lework.store.SessionHostSection
import dev.lework.store.SessionProjectGroup
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.SidebarSessionItem
import dev.lework.store.formatHubVersionBadge
import dev.lework.store.hostScopedKey
import dev.lework.store.resolveAggregatedAutomationBadges
import dev.lework.store.resolveAggregatedTodayTokensHint
import kotlinx.coroutines.flow.first
import dev.lework.ui.DesktopTopicSidebarRow
import dev.lework.ui.EngineGlyphIcon
import dev.lework.ui.Everforest
import dev.lework.ui.LeworkTopicIcon
import dev.lework.ui.LocalSidebarAnimationPhase
import dev.lework.ui.ModalEscapeEffect
import dev.lework.ui.ProvideSidebarAnimationPhase
import dev.lework.ui.RemoveProjectDirectoryDialog
import dev.lework.ui.formatTokenCompact
import dev.lework.ui.RenameHostDialog
import dev.lework.ui.SidebarAppUpdateBanner
import dev.lework.ui.SidebarHeaderActivityBadges
import dev.lework.ui.SidebarNoiseBucketRow
import dev.lework.ui.TopicRoleBadgePill
import dev.lework.ui.rememberImeSafeTextFieldSync
import dev.lework.ui.SidebarRunningFilterPill
import dev.lework.ui.SidebarSessionLeadingIndicator
import dev.lework.ui.SidebarUnreadDot
import dev.lework.ui.SidebarUnreadSummaryBar
import dev.lework.ui.WorkspaceActionFeedbackBanner
import dev.lework.ui.buildSidebarSessionSubtitle
import dev.lework.ui.connectionChannelLabel
import dev.lework.ui.shortEngineLabel
import dev.lework.ui.sidebarHostSectionRail

internal data class DesktopSidebarScrollTarget(
    val key: String,
    val lazyIndex: Int,
)

internal data class DesktopSidebarScrollSyncKey(
    val activeSessionId: String?,
    val activeHostId: String?,
    val drawerShowArchived: Boolean,
    val drawerOnlyRunning: Boolean,
    val drawerOnlyUnread: Boolean,
    val sidebarGroupingMode: SidebarGroupingMode,
    val sidebarHostFilterId: String? = null,
)

internal class DesktopSidebarScrollSyncState(
    var lastSyncedKey: DesktopSidebarScrollSyncKey? = null,
)

internal fun resolveDesktopSidebarActiveItemTarget(
    state: ConsoleUiState,
    isGroupedByProject: Boolean,
    collapsedGroupKeys: Set<String>,
    pinnedCollapsed: Boolean,
    pinnedList: List<SidebarSessionItem>,
    waitingList: List<SidebarSessionItem>,
    projectGroups: List<SessionProjectGroup>,
    flatTimeList: List<SidebarSessionItem>,
    archivedList: List<SidebarSessionItem>,
    archivedGroups: List<SessionProjectGroup>,
    useHostSections: Boolean = false,
    hostSections: List<SessionHostSection> = emptyList(),
    archivedHostSections: List<SessionHostSection> = emptyList(),
): DesktopSidebarScrollTarget? {
    if (state.activeSessionId == null) return null
    var index = 0
    if (state.drawerShowArchived) {
        // item(key = "hdr_archived_hint")
        index++
        if (archivedList.isEmpty()) {
            // item(key = "empty_archived")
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
                                return DesktopSidebarScrollTarget(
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
                            return DesktopSidebarScrollTarget(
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
                    return DesktopSidebarScrollTarget(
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
        // item(key = "new_session_draft_row")
        index++
    }

    if (pinnedList.isNotEmpty()) {
        // item(key = "hdr_pinned")
        index++
        if (!pinnedCollapsed) {
            for (item in pinnedList) {
                val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                if (state.isActiveSession(item.session.id, itemHostId)) {
                    return DesktopSidebarScrollTarget(
                        key = "pin_${item.compositeId}",
                        lazyIndex = index,
                    )
                }
                index++
            }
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
                return DesktopSidebarScrollTarget(
                    key = "wait_${item.compositeId}",
                    lazyIndex = index,
                )
            }
            index++
        }
        // item(key = "sp_waiting")
        index++
    }

    val noMainItems = if (isGroupedByProject) {
        if (useHostSections) hostSections.isEmpty() else projectGroups.isEmpty()
    } else {
        flatTimeList.isEmpty()
    }
    if (!isGroupedByProject && flatTimeList.isNotEmpty()) {
        // item(key = "hdr_history")
        index++
    }
    if (noMainItems && pinnedList.isEmpty() && waitingList.isEmpty()) {
        // item(key = "empty_history")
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
                                                return DesktopSidebarScrollTarget(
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
                                        return DesktopSidebarScrollTarget(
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
                                        return DesktopSidebarScrollTarget(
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
                                return DesktopSidebarScrollTarget(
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
                                            return DesktopSidebarScrollTarget(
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
                                    return DesktopSidebarScrollTarget(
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
                                    return DesktopSidebarScrollTarget(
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
                            return DesktopSidebarScrollTarget(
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
                return DesktopSidebarScrollTarget(
                    key = item.compositeId,
                    lazyIndex = index,
                )
            }
            index++
        }
    }
    return null
}

@Composable
internal fun DesktopSidebar(
    state: ConsoleUiState,
    listState: LazyListState = rememberLazyListState(),
    scrollSyncState: DesktopSidebarScrollSyncState = remember { DesktopSidebarScrollSyncState() },
    onNewSession: () -> Unit,
    onNewSessionInWorkspace: (String) -> Unit = { onNewSession() },
    onNewSessionInHostWorkspace: (path: String, hostId: String?) -> Unit = { path, _ -> onNewSessionInWorkspace(path) },
    onOpenPluginHome: () -> Unit = {},
    onOpenUsage: () -> Unit,
    onOpenAutomations: () -> Unit = {},
    onOpenSettings: () -> Unit,
    onCollapseSidebar: () -> Unit,
    showCollapseButton: Boolean = true,
    topPadding: Dp = 10.dp,
    onSelectFilter: (String?) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onSelectSession(sid) },
    onRefresh: () -> Unit,
    onSwitchHost: (String) -> Unit,
    onSelectHostFilter: (String?) -> Unit = {},
    onReconnectHost: (String) -> Unit = onSwitchHost,
    onRenameHost: (hubId: String, newName: String) -> Unit = { _, _ -> },
    onPairAnotherHost: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSearchFocusChanged: (Boolean) -> Unit = {},
    onOpenGlobalSearch: (initialQuery: String) -> Unit = {},
    onToggleArchivedView: (Boolean) -> Unit,
    onToggleOnlyRunning: () -> Unit = {},
    onToggleOnlyUnread: () -> Unit = {},
    onMarkSessionRead: (sessionId: String, hostId: String?) -> Unit = { _, _ -> },
    onMarkSessionUnread: (sessionId: String, hostId: String?) -> Unit = { _, _ -> },
    onMarkAllSessionsRead: () -> Unit = {},
    onTogglePinnedCollapsed: () -> Unit = {},
    onToggleGroupingMode: () -> Unit = {},
    onToggleProjectGroupCollapsed: (String) -> Unit = {},
    onSetAllProjectGroupsCollapsed: (Boolean) -> Unit = {},
    onAddDirectory: () -> Unit = {},
    onRemoveProjectDirectory: (String) -> Unit = {},
    onDismissWorkspaceFeedback: () -> Unit = {},
    onTogglePinSession: (String) -> Unit,
    onTogglePinSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onTogglePinSession(sid) },
    onRequestRenameSession: (SessionMeta) -> Unit,
    onRequestRenameSessionOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ -> onRequestRenameSession(sess) },
    onRequestMoveSessionWorkspace: (SessionMeta) -> Unit = {},
    onRequestMoveSessionWorkspaceOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ ->
        onRequestMoveSessionWorkspace(sess)
    },
    onRequestForkSession: (SessionMeta) -> Unit = {},
    onRequestForkSessionOnHost: (session: SessionMeta, hostId: String?) -> Unit = { sess, _ ->
        onRequestForkSession(sess)
    },
    onToggleArchiveSession: (sessionId: String, archived: Boolean) -> Unit,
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
    onDismissAppUpdate: () -> Unit = {},
) {
    var showHostSwitcher by remember { mutableStateOf(false) }
    var renamingHost by remember { mutableStateOf<PairedHost?>(null) }
    var removingProjectGroup by remember { mutableStateOf<SessionProjectGroup?>(null) }
    var showFilterMenu by remember { mutableStateOf(false) }
    val hostName = state.activeHostDisplayName
    val isMultiHost = state.isMultiHostActive
    val isUnifiedAllHosts = state.isUnifiedAllHostsView
    val filteredHostDisplayName = state.sidebarHostFilterId?.let { state.hostDisplayNameFor(it) }
    val headerHostLabel = when {
        isUnifiedAllHosts -> "全部主机"
        filteredHostDisplayName != null -> filteredHostDisplayName
        else -> hostName
    }
    val channelText = connectionChannelLabel(state.discoveredBaseUrl, state.tsnetStatus)
    val archivedCount = state.archivedSessionsCount
    val availableSidebarEngines = state.sidebarEngines

    val hostHoverSource = remember { MutableInteractionSource() }
    val hostHovered by hostHoverSource.collectIsHoveredAsState()
    val searchInteraction = remember { MutableInteractionSource() }
    val searchFocused by searchInteraction.collectIsFocusedAsState()
    val searchHovered by searchInteraction.collectIsHoveredAsState()
    val latestOnSearchFocusChanged by rememberUpdatedState(onSearchFocusChanged)

    DisposableEffect(Unit) {
        onDispose { latestOnSearchFocusChanged(false) }
    }

    ModalEscapeEffect(
        enabled = showHostSwitcher,
        onDismiss = { showHostSwitcher = false },
    )
    LaunchedEffect(searchFocused) {
        if (searchFocused && showHostSwitcher) {
            showHostSwitcher = false
        }
    }

    val hasRunning = state.runningSessions.any { it.state == SessionState.RUNNING }
    val hasWaiting = state.runningSessions.any { it.state == SessionState.WAITING_PERMISSION }

    ProvideSidebarAnimationPhase(
        hasRunning = hasRunning,
        hasWaiting = hasWaiting,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = topPadding, bottom = 10.dp),
        ) {
        // ── Row 1 (Height = 30.dp): Unified Multi-Host Status / Switcher + Collapse Sidebar (⌘B) ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesktopControlSize),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            LeworkTooltip(
                label = if (isMultiHost) "管理与筛选 Lework Hub 主机" else "切换 Lework Hub 主机",
                subtitle = if (isMultiHost) {
                    "${state.onlineHostCount}/${state.connectedHosts.size} 台在线 · 点击筛选主机或接入新主机"
                } else {
                    "$hostName · $channelText"
                },
                enabled = !showHostSwitcher,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .height(DesktopControlSize)
                        .clip(RoundedCornerShape(DesktopControlRadius))
                        .background(
                            if (showHostSwitcher || hostHovered) Everforest.Bg2.copy(alpha = 0.75f) else Color.Transparent,
                        )
                        .hoverable(hostHoverSource)
                        .clickable(interactionSource = hostHoverSource, indication = null) {
                            showHostSwitcher = !showHostSwitcher
                        }
                        .padding(horizontal = 7.dp)
                        .testTag("drawer_host_switcher_btn"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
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
                        fontSize = 13.5.sp,
                        lineHeight = 17.sp,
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
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            if (showCollapseButton) {
                LeworkIconActionButton(
                    icon = LeworkPanelLeftIcon,
                    tooltip = "收起侧边栏",
                    shortcut = "⌘B",
                    size = DesktopControlSize,
                    iconSize = 16.dp,
                    testTag = "drawer_btn_collapse_sidebar",
                    onClick = {
                        showHostSwitcher = false
                        onCollapseSidebar()
                    },
                )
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
                    .testTag("desktop_host_switcher_panel"),
            ) {
                Column(
                    modifier = Modifier.padding(7.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val pairHover = remember { MutableInteractionSource() }
                    val pairHovered by pairHover.collectIsHoveredAsState()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 5.dp, end = 2.dp, top = 2.dp, bottom = 3.dp),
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
                        LeworkTooltip(
                            label = "连接其他 Lework Hub 主机",
                            shortcut = "⇧⌘P",
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (pairHovered) Everforest.BgYellow else Everforest.Bg2.copy(alpha = 0.65f),
                                border = BorderStroke(
                                    0.8.dp,
                                    if (pairHovered) Everforest.BoldGold.copy(alpha = 0.55f) else Everforest.Bg3,
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .hoverable(pairHover)
                                    .clickable(interactionSource = pairHover, indication = null) {
                                        showHostSwitcher = false
                                        onPairAnotherHost()
                                    }
                                    .testTag("host_switcher_btn_connect_other"),
                            ) {
                                Text(
                                    text = "＋ 连接其他",
                                    fontSize = 11.sp,
                                    lineHeight = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.BoldGold,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }

                    HorizontalDivider(color = Everforest.Bg2)

                    if (isMultiHost) {
                        val allHover = remember { MutableInteractionSource() }
                        val allHovered by allHover.collectIsHoveredAsState()
                        val allSelected = state.sidebarHostFilterId == null
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = when {
                                allSelected -> Everforest.BgGreen
                                allHovered -> Everforest.Bg2.copy(alpha = 0.7f)
                                else -> Color.Transparent
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(7.dp))
                                .hoverable(allHover)
                                .clickable(interactionSource = allHover, indication = null) {
                                    showHostSwitcher = false
                                    onSelectHostFilter(null)
                                }
                                .testTag("host_switcher_filter_all"),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 9.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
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
                        val itemHover = remember { MutableInteractionSource() }
                        val hovered by itemHover.collectIsHoveredAsState()
                        val dotColor = when {
                            isConnected -> Everforest.Green
                            isReconnecting -> Everforest.BoldGold
                            else -> Everforest.Grey0.copy(alpha = 0.6f)
                        }
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = when {
                                isCurrent -> Everforest.BgGreen
                                hovered -> Everforest.Bg2.copy(alpha = 0.7f)
                                else -> Color.Transparent
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(7.dp))
                                .hoverable(itemHover)
                                .clickable(interactionSource = itemHover, indication = null) {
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
                                modifier = Modifier.padding(start = 9.dp, end = 5.dp, top = 6.dp, bottom = 6.dp),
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
                                    val metaSub = listOfNotNull(
                                        if (hasCustomAlias) host.name else null,
                                        hostVer,
                                    ).joinToString(" · ")
                                    if (metaSub.isNotEmpty()) {
                                        Text(
                                            text = metaSub,
                                            fontSize = 10.sp,
                                            lineHeight = 13.sp,
                                            color = Everforest.Grey0,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                val hostRunning = connState?.runningSessionCount ?: 0
                                val hostWaiting = connState?.waitingPermissionCount ?: 0
                                val hostUnread = state.unreadCountForHost(host.hubId)
                                if (hostRunning > 0 || hostWaiting > 0 || hostUnread > 0) {
                                    SidebarHeaderActivityBadges(
                                        runningCount = (hostRunning - hostWaiting).coerceAtLeast(0),
                                        waitingCount = hostWaiting,
                                        unreadCount = hostUnread,
                                        unreadBadgeTestTag = "host_switcher_unread_${host.hubId}",
                                    )
                                }
                                val statusBadge = when {
                                    isFiltered -> "仅看此机"
                                    !isMultiHost && isCurrent -> "当前"
                                    isConnected -> "已连"
                                    isReconnecting -> "重连中"
                                    else -> "连接"
                                }
                                Text(
                                    text = statusBadge,
                                    fontSize = 10.5.sp,
                                    lineHeight = 14.sp,
                                    color = when {
                                        isCurrent || isConnected -> Everforest.Green
                                        isReconnecting -> Everforest.BoldGold
                                        else -> Everforest.CommentGrey
                                    },
                                )
                                LeworkIconActionButton(
                                    icon = Icons.Rounded.Edit,
                                    tooltip = "重命名主机",
                                    size = 22.dp,
                                    iconSize = 13.dp,
                                    testTag = "desktop_sidebar_rename_host_${host.hubId}",
                                    onClick = {
                                        showHostSwitcher = false
                                        renamingHost = host
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // ── Row 2 (Uniform 30.dp Height): Strictly Aligned Search Input + 3 Icon Actions ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(DesktopControlSize),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(DesktopControlRadius),
                color = Everforest.Bg1,
                border = BorderStroke(
                    1.dp,
                    when {
                        searchFocused -> Everforest.Green.copy(alpha = 0.7f)
                        searchHovered -> Everforest.Bg3
                        else -> Everforest.Bg2
                    },
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(DesktopControlSize)
                    .hoverable(searchInteraction)
                    .testTag("desktop_sidebar_search_box"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = "搜索会话",
                        tint = if (searchFocused) Everforest.Green else Everforest.CommentGrey,
                        modifier = Modifier.size(14.dp),
                    )
                    val searchSync = rememberImeSafeTextFieldSync(externalText = state.drawerSearchQuery)
                    val searchFieldValue = searchSync.fieldValue
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (searchFieldValue.text.isEmpty()) {
                            Text(
                                text = "搜索会话、工作区或粘贴分享链接…",
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = Everforest.Grey0,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = searchFieldValue,
                            onValueChange = { next ->
                                if (searchSync.onLocalValueChange(next)) {
                                    if (dev.lework.store.isShareLink(next.text)) {
                                        searchSync.applyProgrammaticEdit(TextFieldValue(state.drawerSearchQuery))
                                    }
                                    onSearchQueryChange(next.text)
                                }
                            },
                            interactionSource = searchInteraction,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = {
                                    val trimmed = searchSync.fieldValue.text.trim()
                                    if (trimmed.isNotEmpty()) {
                                        onOpenGlobalSearch(trimmed)
                                    }
                                },
                            ),
                            textStyle = TextStyle(
                                fontSize = 12.sp,
                                lineHeight = 16.sp,
                                color = Everforest.Fg,
                            ),
                            cursorBrush = SolidColor(Everforest.Green),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onFocusChanged { fs -> latestOnSearchFocusChanged(fs.isFocused) }
                                .testTag("drawer_search_input"),
                        )
                    }
                    if (searchFieldValue.text.isNotEmpty()) {
                        LeworkTooltip(label = "清空搜索") {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空搜索",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier
                                    .size(13.5.dp)
                                    .clickable {
                                        searchSync.applyProgrammaticEdit(TextFieldValue(""))
                                        onSearchQueryChange("")
                                    },
                            )
                        }
                    }
                }
            }

            if (availableSidebarEngines.size > 1 || state.drawerEngineFilter != null) {
                Box {
                    val activeFilterLabel = state.drawerEngineFilter?.let { shortEngineLabel(it) }
                    LeworkIconActionButton(
                        icon = LeworkFilterSlidersIcon,
                        tooltip = if (activeFilterLabel != null) "按引擎筛选：$activeFilterLabel" else "按编码引擎筛选",
                        active = activeFilterLabel != null,
                        activeTint = Everforest.CodeGreen,
                        showBadgeDot = activeFilterLabel != null,
                        badgeColor = Everforest.CodeGreen,
                        size = DesktopControlSize,
                        iconSize = 15.5.dp,
                        testTag = "drawer_btn_filter",
                        onClick = {
                            showHostSwitcher = false
                            showFilterMenu = true
                        },
                    )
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

            LeworkIconActionButton(
                icon = Icons.Rounded.Inventory2,
                tooltip = if (state.drawerShowArchived) {
                    "返回活跃会话列表"
                } else if (archivedCount > 0) {
                    "查看已归档会话 ($archivedCount)"
                } else {
                    "查看已归档会话"
                },
                active = state.drawerShowArchived,
                activeTint = Everforest.BoldGold,
                activeContainerColor = Everforest.BgYellow,
                showBadgeDot = !state.drawerShowArchived && archivedCount > 0,
                badgeColor = Everforest.BoldGold,
                size = DesktopControlSize,
                iconSize = 15.5.dp,
                testTag = "drawer_tab_archived",
                onClick = {
                    showHostSwitcher = false
                    onToggleArchivedView(!state.drawerShowArchived)
                },
            )

            val newSessionDraftPreview = state.draftPreviewFor(null)
            LeworkIconActionButton(
                icon = LeworkSquarePenIcon,
                tooltip = if (newSessionDraftPreview != null && state.activeSessionId != null) {
                    "新建会话（有未发送草稿）"
                } else {
                    "新建会话"
                },
                shortcut = "⌘N",
                idleTint = Everforest.Green,
                hoverTint = Everforest.Green,
                active = state.activeSessionId == null && !state.drawerShowArchived,
                activeTint = Everforest.Green,
                activeContainerColor = Everforest.BgGreen,
                showBadgeDot = newSessionDraftPreview != null && state.activeSessionId != null,
                badgeColor = Everforest.SoftRed,
                size = DesktopControlSize,
                iconSize = 16.dp,
                testTag = "drawer_btn_new_session",
                onClick = {
                    showHostSwitcher = false
                    onNewSession()
                },
            )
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
                            .clickable { onSelectFilter(null) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            EngineGlyphIcon(engineId = state.drawerEngineFilter, size = 11.5.dp)
                            Text(
                                text = "筛选：${shortEngineLabel(state.drawerEngineFilter)}",
                                fontSize = 10.5.sp,
                                color = Everforest.CodeGreen,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "已归档视图 · 点击返回",
                                fontSize = 10.5.sp,
                                color = Everforest.BoldGold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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

        Spacer(Modifier.height(8.dp))

        // ── Session List (Project-First + Floating Waiting Approval · Unified Multi-Host) ──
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
        val isGroupedByProject = state.sidebarGroupingMode == SidebarGroupingMode.PROJECT
        val collapsedGroupKeys = state.effectiveCollapsedProjectGroupKeys
        val pinnedCollapsed = state.effectivePinnedSectionCollapsed
        val hostSections = remember(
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

        // Compact persistent view control bar right above the list (always visible even with many pinned items)
        val useHostSections = isUnifiedAllHosts && isGroupedByProject
        val activeHostSections = if (state.drawerShowArchived) archivedHostSections else hostSections
        val activeGroupsForBar = if (state.drawerShowArchived) archivedGroups else projectGroups
        val anyGroupExpanded = if (useHostSections) {
            activeHostSections.any { section ->
                section.collapseKey !in collapsedGroupKeys &&
                    section.projectGroups.any { it.key !in collapsedGroupKeys }
            }
        } else {
            activeGroupsForBar.any { it.key !in collapsedGroupKeys }
        }
        DesktopSidebarViewBar(
            isGroupedByProject = isGroupedByProject,
            showCollapseAll = isGroupedByProject &&
                activeGroupsForBar.size > 1 &&
                state.drawerSearchQuery.isBlank() &&
                !state.drawerOnlyRunning &&
                !state.drawerOnlyUnread,
            anyGroupExpanded = anyGroupExpanded,
            runningCount = state.totalActiveRunningCount,
            onlyRunning = state.drawerOnlyRunning,
            showRunningFilter = !state.drawerShowArchived &&
                (state.totalActiveRunningCount > 0 || state.drawerOnlyRunning),
            showAddDirectory = !state.drawerShowArchived && !state.isFamilyMemberRole && state.selectedEngineRequiresWorkspace,
            addDirectorySubtitle = if (state.isLocalHubHost) {
                "从本机选择文件夹加入左侧项目"
            } else {
                "浏览 $hostName 上的目录加入左侧项目"
            },
            onToggleOnlyRunning = onToggleOnlyRunning,
            onToggleGroupingMode = onToggleGroupingMode,
            onToggleCollapseAll = { onSetAllProjectGroupsCollapsed(anyGroupExpanded) },
            onAddDirectory = {
                showHostSwitcher = false
                onAddDirectory()
            },
        )

        if (!state.drawerShowArchived && (state.totalUnreadCount > 0 || state.drawerOnlyUnread)) {
            SidebarUnreadSummaryBar(
                unreadCount = state.totalUnreadCount,
                onlyUnread = state.drawerOnlyUnread,
                onToggleOnlyUnread = onToggleOnlyUnread,
                onMarkAllRead = onMarkAllSessionsRead,
                modifier = Modifier.padding(top = 5.dp),
            )
        }

        if (!state.workspaceActionError.isNullOrBlank() || !state.workspaceActionNotice.isNullOrBlank()) {
            WorkspaceActionFeedbackBanner(
                errorText = state.workspaceActionError,
                noticeText = state.workspaceActionNotice,
                onDismiss = onDismissWorkspaceFeedback,
                modifier = Modifier.padding(top = 5.dp),
            )
        }

        Spacer(Modifier.height(6.dp))

        val scrollSyncKey = DesktopSidebarScrollSyncKey(
            activeSessionId = state.activeSessionId,
            activeHostId = state.effectiveActiveHostId,
            drawerShowArchived = state.drawerShowArchived,
            drawerOnlyRunning = state.drawerOnlyRunning,
            drawerOnlyUnread = state.drawerOnlyUnread,
            sidebarGroupingMode = state.sidebarGroupingMode,
            sidebarHostFilterId = state.sidebarHostFilterId,
        )

        // Keep keyboard-selected session (`⌥↑`/`⌥↓`, `⌘1`..`⌘9`, `⌘[`/`⌘]`) scrolled into view in the sidebar
        // without causing a post-mount scroll jump when reopening the sidebar or expanding/collapsing groups.
        LaunchedEffect(scrollSyncKey) {
            if (scrollSyncState.lastSyncedKey == scrollSyncKey) {
                return@LaunchedEffect
            }
            val target = resolveDesktopSidebarActiveItemTarget(
                state = state,
                isGroupedByProject = isGroupedByProject,
                collapsedGroupKeys = collapsedGroupKeys,
                pinnedCollapsed = pinnedCollapsed,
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
                scrollSyncState.lastSyncedKey = scrollSyncKey
                return@LaunchedEffect
            }
            // Wait for the current composition's LazyColumn layout pass so visibleItemsInfo reflects
            // the actual rendered viewport (never empty on initial mount, never stale after mode switch).
            withFrameNanos {}
            val visibleInfo = listState.layoutInfo.visibleItemsInfo.ifEmpty {
                snapshotFlow { listState.layoutInfo.visibleItemsInfo }
                    .first { it.isNotEmpty() }
            }
            scrollSyncState.lastSyncedKey = scrollSyncKey
            if (visibleInfo.any { it.key == target.key }) {
                return@LaunchedEffect
            }
            listState.scrollToItem(target.lazyIndex.coerceAtLeast(0))
        }

        val pluginScope = state.sidebarPluginScope()
        if (pluginScope.hasPluginHome && state.drawerSearchQuery.isBlank() && !state.drawerShowArchived) {
            dev.lework.ui.PluginHomeButton(state) {
                showHostSwitcher = false
                onOpenPluginHome()
            }
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .testTag("desktop_sidebar_session_list"),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (state.drawerShowArchived) {
                item(key = "hdr_archived_hint") {
                    Text(
                        text = if (isGroupedByProject && archivedGroups.isNotEmpty()) {
                            "已归档 · ${archivedGroups.size} 个项目（永久保留，点击查看或继续对话）"
                        } else {
                            "已归档会话（永久保留，点击查看或继续对话）"
                        },
                        fontSize = 10.5.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(vertical = 3.dp, horizontal = 4.dp),
                    )
                }
                if (archivedList.isEmpty()) {
                    item(key = "empty_archived") {
                        Text(
                            text = if (state.drawerSearchQuery.isNotBlank()) {
                                "未找到匹配的已归档会话"
                            } else {
                                "暂无归档会话\n悬停会话行点归档图标即可收纳"
                            },
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = Everforest.Grey0,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 14.dp),
                        )
                    }
                } else if (isGroupedByProject && useHostSections) {
                    for ((sectionIndex, section) in archivedHostSections.withIndex()) {
                        val hostCollapsed = section.collapseKey in collapsedGroupKeys
                        item(key = "arch_host_${section.hostId}") {
                            DesktopHostSectionHeader(
                                section = section,
                                collapsed = hostCollapsed,
                                isFirstSection = sectionIndex == 0,
                                onToggleCollapse = { onToggleProjectGroupCollapsed(section.collapseKey) },
                                onFilterToHost = {
                                    showHostSwitcher = false
                                    onSelectHostFilter(section.hostId)
                                },
                            )
                        }
                        if (!hostCollapsed) {
                            for (group in section.projectGroups) {
                                val collapsed = group.key in collapsedGroupKeys
                                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                                item(key = "arch_grp_${group.key}") {
                                    DesktopProjectGroupHeader(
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
                                        DesktopSessionRow(
                                            session = sess,
                                            selected = state.isActiveSession(sess.id, groupHostId),
                                            isPinned = false,
                                            allowPin = false,
                                            groupedProjectDisplayName = group.displayName,
                                            nestedInHostSection = true,
                                            draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                                            onClick = { onSelectSessionOnHost(sess.id, groupHostId) },
                                            onTogglePin = {},
                                            onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                            onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                                            onFork = if (state.canForkSession(sess, groupHostId)) {
                                                { onRequestForkSessionOnHost(sess, groupHostId) }
                                            } else {
                                                null
                                            },
                                            onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, false, groupHostId) },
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
                            DesktopProjectGroupHeader(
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
                                DesktopSessionRow(
                                    session = sess,
                                    selected = state.isActiveSession(sess.id, groupHostId),
                                    isPinned = false,
                                    allowPin = false,
                                    groupedProjectDisplayName = group.displayName,
                                    draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                                    onClick = { onSelectSessionOnHost(sess.id, groupHostId) },
                                    onTogglePin = {},
                                    onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                                    allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                    onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                                    onFork = if (state.canForkSession(sess, groupHostId)) {
                                        { onRequestForkSessionOnHost(sess, groupHostId) }
                                    } else {
                                        null
                                    },
                                    onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, false, groupHostId) },
                                )
                            }
                        }
                    }
                } else {
                    items(archivedList, key = { "arch_${it.compositeId}" }) { item ->
                        val sess = item.session
                        val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                        DesktopSessionRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = false,
                            allowPin = false,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = { onSelectSessionOnHost(sess.id, itemHostId) },
                            onTogglePin = {},
                            onRename = { onRequestRenameSessionOnHost(sess, itemHostId) },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, itemHostId) },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                { onRequestForkSessionOnHost(sess, itemHostId) }
                            } else {
                                null
                            },
                            onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, false, itemHostId) },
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
                    item(key = "new_session_draft_row") {
                        DesktopNewSessionDraftRow(
                            draftPreview = newDraftPreview,
                            selected = state.activeSessionId == null,
                            onClick = onNewSession,
                        )
                    }
                }
                if (pinnedList.isNotEmpty()) {
                    val pinnedRunningCount = pinnedList.count { it.session.state == SessionState.RUNNING }
                    val pinnedWaitingCount = pinnedList.count { it.session.state == SessionState.WAITING_PERMISSION }
                    val pinnedUnreadCount = pinnedList.count { item ->
                        !item.session.archived &&
                            item.session.state != SessionState.RUNNING &&
                            item.session.state != SessionState.WAITING_PERMISSION &&
                            state.isSessionUnread(item.session.id, item.hostId.takeIf { it.isNotBlank() })
                    }
                    item(key = "hdr_pinned") {
                        DesktopPinnedSectionHeader(
                            count = pinnedList.size,
                            collapsed = pinnedCollapsed,
                            runningCount = pinnedRunningCount,
                            waitingCount = pinnedWaitingCount,
                            unreadCount = pinnedUnreadCount,
                            onToggleCollapse = onTogglePinnedCollapsed,
                        )
                    }
                    if (!pinnedCollapsed) {
                        items(pinnedList, key = { "pin_${it.compositeId}" }) { item ->
                            val sess = item.session
                            val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                            val isUnread = !sess.archived &&
                                sess.state != SessionState.RUNNING &&
                                sess.state != SessionState.WAITING_PERMISSION &&
                                state.isSessionUnread(sess.id, itemHostId)
                            DesktopSessionRow(
                                session = sess,
                                selected = state.isActiveSession(sess.id, itemHostId),
                                isPinned = true,
                                allowPin = true,
                                isUnread = isUnread,
                                hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                                draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                                onClick = {
                                    showHostSwitcher = false
                                    onSelectSessionOnHost(sess.id, itemHostId)
                                },
                                onTogglePin = { onTogglePinSessionOnHost(sess.id, itemHostId) },
                                onRename = { onRequestRenameSessionOnHost(sess, itemHostId) },
                                allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, itemHostId) },
                                onFork = if (state.canForkSession(sess, itemHostId)) {
                                    { onRequestForkSessionOnHost(sess, itemHostId) }
                                } else {
                                    null
                                },
                                onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId) },
                                onMarkRead = { onMarkSessionRead(sess.id, itemHostId) },
                                onMarkUnread = { onMarkSessionUnread(sess.id, itemHostId) },
                            )
                        }
                    }
                    item(key = "sp_pinned") { Spacer(Modifier.height(6.dp)) }
                }

                if (waitingList.isNotEmpty()) {
                    item(key = "hdr_waiting") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp, horizontal = 4.dp)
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
                        DesktopSessionRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = false,
                            allowPin = true,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onTogglePin = { onTogglePinSessionOnHost(sess.id, itemHostId) },
                            onRename = { onRequestRenameSessionOnHost(sess, itemHostId) },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, itemHostId) },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                { onRequestForkSessionOnHost(sess, itemHostId) }
                            } else {
                                null
                            },
                            onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId) },
                        )
                    }
                    item(key = "sp_waiting") { Spacer(Modifier.height(6.dp)) }
                }

                val noMainItems = if (isGroupedByProject) projectGroups.isEmpty() else flatTimeList.isEmpty()
                if (!isGroupedByProject && flatTimeList.isNotEmpty()) {
                    item(key = "hdr_history") {
                        Row(
                            modifier = Modifier.padding(vertical = 3.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = "全部会话",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.Grey1,
                            )
                            Text(
                                text = "${flatTimeList.size}",
                                fontSize = 10.sp,
                                color = Everforest.CommentGrey,
                            )
                        }
                    }
                }
                if (noMainItems && pinnedList.isEmpty() && waitingList.isEmpty()) {
                    item(key = "empty_history") {
                        val emptyHistoryText = when {
                            state.drawerOnlyUnread -> "所有回复都已读完"
                            state.drawerOnlyRunning -> "当前没有进行中或待审批的会话"
                            state.drawerSearchQuery.isNotBlank() -> "未找到匹配的会话记录"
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
                } else if (isGroupedByProject && useHostSections) {
                    for ((sectionIndex, section) in hostSections.withIndex()) {
                        val hostCollapsed = section.collapseKey in collapsedGroupKeys
                        item(key = "host_${section.hostId}") {
                            DesktopHostSectionHeader(
                                section = section,
                                collapsed = hostCollapsed,
                                isFirstSection = sectionIndex == 0,
                                onToggleCollapse = { onToggleProjectGroupCollapsed(section.collapseKey) },
                                onFilterToHost = {
                                    showHostSwitcher = false
                                    onSelectHostFilter(section.hostId)
                                },
                            )
                        }
                        if (!hostCollapsed) {
                            for (group in section.projectGroups) {
                                val collapsed = group.key in collapsedGroupKeys
                                val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                                item(key = "grp_${group.key}") {
                                    DesktopProjectGroupHeader(
                                        group = group,
                                        collapsed = collapsed,
                                        showNewSessionButton = !group.isFallback && group.fullPath.isNotEmpty(),
                                        showNewTopicAction = !group.isFallback && group.fullPath.isNotEmpty() && state.hostSupportsTopics(groupHostId),
                                        showRemoveButton = group.isPinnedProject &&
                                            group.fullPath.isNotEmpty() &&
                                            (groupHostId == null || groupHostId == state.effectiveActiveHostId),
                                        showHostBadge = false,
                                        nestedInHostSection = true,
                                        onToggleCollapse = {
                                            if (group.sessions.isEmpty() && group.topicBreakdown?.hasTopics != true && group.fullPath.isNotEmpty()) {
                                                onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                            } else {
                                                onToggleProjectGroupCollapsed(group.key)
                                            }
                                        },
                                        onNewSessionInProject = { onNewSessionInHostWorkspace(group.fullPath, groupHostId) },
                                        onNewTopicInProject = { onRequestCreateTopicInWorkspace(group.fullPath, groupHostId) },
                                        onRemoveProject = { removingProjectGroup = group },
                                    )
                                }
                                if (!collapsed) {
                                    desktopProjectGroupEntries(
                                        state = state,
                                        group = group,
                                        groupHostId = groupHostId,
                                        nestedInHostSection = true,
                                        onDismissHostSwitcher = { showHostSwitcher = false },
                                        onSelectSessionOnHost = onSelectSessionOnHost,
                                        onTogglePinSessionOnHost = onTogglePinSessionOnHost,
                                        onRequestRenameSessionOnHost = onRequestRenameSessionOnHost,
                                        onRequestMoveSessionWorkspaceOnHost = onRequestMoveSessionWorkspaceOnHost,
                                        onRequestForkSessionOnHost = onRequestForkSessionOnHost,
                                        onToggleArchiveSessionOnHost = onToggleArchiveSessionOnHost,
                                        onMarkSessionRead = onMarkSessionRead,
                                        onMarkSessionUnread = onMarkSessionUnread,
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
                    for (group in projectGroups) {
                        val collapsed = group.key in collapsedGroupKeys
                        val groupHostId = group.hostId.takeIf { it.isNotBlank() }
                        item(key = "grp_${group.key}") {
                            DesktopProjectGroupHeader(
                                group = group,
                                collapsed = collapsed,
                                showNewSessionButton = !group.isFallback && group.fullPath.isNotEmpty(),
                                showNewTopicAction = !group.isFallback && group.fullPath.isNotEmpty() && state.hostSupportsTopics(groupHostId),
                                showRemoveButton = group.isPinnedProject &&
                                    group.fullPath.isNotEmpty() &&
                                    (groupHostId == null || groupHostId == state.effectiveActiveHostId),
                                showHostBadge = false,
                                onToggleCollapse = {
                                    if (group.sessions.isEmpty() && group.topicBreakdown?.hasTopics != true && group.fullPath.isNotEmpty()) {
                                        onNewSessionInHostWorkspace(group.fullPath, groupHostId)
                                    } else {
                                        onToggleProjectGroupCollapsed(group.key)
                                    }
                                },
                                onNewSessionInProject = { onNewSessionInHostWorkspace(group.fullPath, groupHostId) },
                                onNewTopicInProject = { onRequestCreateTopicInWorkspace(group.fullPath, groupHostId) },
                                onRemoveProject = { removingProjectGroup = group },
                            )
                        }
                        if (!collapsed) {
                            desktopProjectGroupEntries(
                                state = state,
                                group = group,
                                groupHostId = groupHostId,
                                nestedInHostSection = false,
                                onDismissHostSwitcher = { showHostSwitcher = false },
                                onSelectSessionOnHost = onSelectSessionOnHost,
                                onTogglePinSessionOnHost = onTogglePinSessionOnHost,
                                onRequestRenameSessionOnHost = onRequestRenameSessionOnHost,
                                onRequestMoveSessionWorkspaceOnHost = onRequestMoveSessionWorkspaceOnHost,
                                onRequestForkSessionOnHost = onRequestForkSessionOnHost,
                                onToggleArchiveSessionOnHost = onToggleArchiveSessionOnHost,
                                onMarkSessionRead = onMarkSessionRead,
                                onMarkSessionUnread = onMarkSessionUnread,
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
                        DesktopSessionRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, itemHostId),
                            isPinned = false,
                            allowPin = true,
                            isUnread = isUnread,
                            hostDisplayName = if (isUnifiedAllHosts) item.hostDisplayName else null,
                            draftPreview = state.draftPreviewFor(sess.id, itemHostId),
                            onClick = {
                                showHostSwitcher = false
                                onSelectSessionOnHost(sess.id, itemHostId)
                            },
                            onTogglePin = { onTogglePinSessionOnHost(sess.id, itemHostId) },
                            onRename = { onRequestRenameSessionOnHost(sess, itemHostId) },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, itemHostId) },
                            onFork = if (state.canForkSession(sess, itemHostId)) {
                                { onRequestForkSessionOnHost(sess, itemHostId) }
                            } else {
                                null
                            },
                            onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, itemHostId) },
                            onMarkRead = { onMarkSessionRead(sess.id, itemHostId) },
                            onMarkUnread = { onMarkSessionUnread(sess.id, itemHostId) },
                        )
                    }
                }
            }
            val sidebarQuery = state.drawerSearchQuery.trim()
            if (sidebarQuery.length >= 2) {
                item(key = "sidebar_fulltext_search_bridge") {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 6.dp, bottom = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                showHostSwitcher = false
                                onOpenGlobalSearch(sidebarQuery)
                            }
                            .testTag("sidebar_btn_fulltext_search"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Search,
                                contentDescription = null,
                                tint = Everforest.Green,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = "全文搜索「$sidebarQuery」",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.Fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "⇧⌘F",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.BoldGold,
                            )
                        }
                    }
                }
            }
        }

        if (state.appUpdate.hasVisibleBanner && !state.appUpdate.showMinimizedProgress) {
            SidebarAppUpdateBanner(
                updateState = state.appUpdate,
                onOpenUpdate = onOpenAppUpdate,
                onDismiss = onDismissAppUpdate,
                modifier = Modifier.padding(top = 6.dp, bottom = 6.dp),
            )
        }

        // ── Bottom Footer: Left = [1. 设置, 2. 用量] · Far-Right = [刷新] (Uniform 30.dp Grid) ──
        HorizontalDivider(color = Everforest.Bg2.copy(alpha = 0.75f))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                LeworkIconActionButton(
                    icon = Icons.Rounded.Settings,
                    tooltip = when {
                        state.appUpdate.installing && state.appUpdate.latestRelease != null ->
                            "设置（正在下载 ${state.appUpdate.latestRelease.tagName}）"
                        state.appUpdate.hasUpdate && state.appUpdate.latestRelease != null ->
                            "设置（有新版本 ${state.appUpdate.latestRelease.tagName}）"
                        else -> "设置"
                    },
                    shortcut = desktopSettingsShortcut(),
                    label = "设置",
                    idleTint = Everforest.Fg,
                    subtitle = "${state.engines.count { it.status.ready }} 个引擎在线 · $hostName",
                    showBadgeDot = state.appUpdate.hasUpdate,
                    badgeColor = Everforest.Green,
                    size = DesktopControlSize,
                    iconSize = 17.dp,
                    testTag = "drawer_btn_settings",
                    onClick = {
                        showHostSwitcher = false
                        onOpenSettings()
                    },
                )
                if (!state.isFamilyMemberRole) {
                    val todayTokensHint = resolveAggregatedTodayTokensHint(state)
                    LeworkIconActionButton(
                        icon = LeworkChartColumnsIcon,
                        tooltip = "用量与额度",
                        subtitle = if (todayTokensHint != null && todayTokensHint.first > 0L) {
                            val scopePrefix = if (todayTokensHint.second > 1) {
                                "${todayTokensHint.second} 台主机今日已用"
                            } else {
                                "今日已用"
                            }
                            "$scopePrefix ${formatTokenCompact(todayTokensHint.first)} Token · 查看统计与配额"
                        } else {
                            "查看今日与历史 Token 消耗及配额"
                        },
                        size = DesktopControlSize,
                        iconSize = 16.5.dp,
                        testTag = "drawer_btn_usage",
                        onClick = {
                            showHostSwitcher = false
                            onOpenUsage()
                        },
                    )
                }
                if (!state.isFamilyMemberRole || state.automationSupported) {
                    val automationBadges = remember(
                        state.connectedHosts,
                        state.automations,
                        state.automationInboxCount,
                        state.automationRunningCount,
                    ) {
                        resolveAggregatedAutomationBadges(state)
                    }
                    LeworkIconActionButton(
                        icon = Icons.Rounded.Schedule,
                        tooltip = when {
                            automationBadges.totalInboxCount > 0 -> "定时任务（${automationBadges.totalInboxCount} 条待查看）"
                            automationBadges.totalRunningCount > 0 -> "定时任务（${automationBadges.totalRunningCount} 个运行中）"
                            else -> "定时任务"
                        },
                        shortcut = "⇧⌘T",
                        subtitle = if (automationBadges.hostCount > 1) {
                            "${automationBadges.totalEnabledCount} 个已启用（${automationBadges.hostCount} 台主机）· 后台定时调度与降噪收件箱"
                        } else {
                            "${automationBadges.totalEnabledCount} 个已启用 · 后台定时调度与降噪收件箱"
                        },
                        showBadgeDot = automationBadges.totalInboxCount > 0 || automationBadges.totalRunningCount > 0,
                        badgeColor = if (automationBadges.totalInboxCount > 0) Everforest.BoldGold else Everforest.Green,
                        size = DesktopControlSize,
                        iconSize = 17.dp,
                        testTag = "drawer_btn_automations",
                        onClick = {
                            showHostSwitcher = false
                            onOpenAutomations()
                        },
                    )
                }
            }

            if (state.sessionsRefreshing) {
                LeworkTooltip(label = "正在刷新会话列表…") {
                    Box(
                        modifier = Modifier
                            .size(DesktopControlSize)
                            .testTag("drawer_btn_refresh"),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = Everforest.Green,
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            } else {
                LeworkIconActionButton(
                    icon = Icons.Rounded.Refresh,
                    tooltip = "刷新会话列表",
                    shortcut = "⌘R",
                    size = DesktopControlSize,
                    iconSize = 17.dp,
                    testTag = "drawer_btn_refresh",
                    onClick = onRefresh,
                )
            }
        }
        }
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
private fun DesktopNewSessionDraftRow(
    draftPreview: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val rowHoverSource = remember { MutableInteractionSource() }
    val isRowHovered by rowHoverSource.collectIsHoveredAsState()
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
        shape = RoundedCornerShape(9.dp),
        color = when {
            selected -> Everforest.Bg2
            isRowHovered -> Everforest.Bg1
            else -> Everforest.Bg1.copy(alpha = 0.55f)
        },
        border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = if (selected) 0.48f else 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp)
            .testTag("session_row_new_draft")
            .clip(RoundedCornerShape(9.dp))
            .hoverable(rowHoverSource)
            .clickable(interactionSource = rowHoverSource, indication = null, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 9.dp, end = 6.dp, top = 6.5.dp, bottom = 6.5.dp),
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
private fun DesktopPinnedSectionHeader(
    count: Int,
    collapsed: Boolean,
    runningCount: Int,
    waitingCount: Int,
    unreadCount: Int = 0,
    onToggleCollapse: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(7.dp))
            .background(if (hovered) Everforest.Bg1.copy(alpha = 0.85f) else Color.Transparent)
            .hoverable(hoverSource)
            .clickable(interactionSource = hoverSource, indication = null, onClick = onToggleCollapse)
            .padding(horizontal = 4.dp, vertical = 3.5.dp)
            .testTag("drawer_hdr_pinned"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            imageVector = if (collapsed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
            contentDescription = if (collapsed) "展开已置顶" else "折叠已置顶",
            tint = Everforest.CommentGrey,
            modifier = Modifier.size(13.5.dp),
        )
        Icon(
            imageVector = LeworkPinIcon,
            contentDescription = null,
            tint = Everforest.BoldGold,
            modifier = Modifier.size(11.5.dp),
        )
        Text(
            text = "已置顶",
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.BoldGold,
        )
        Text(
            text = "$count",
            fontSize = 10.sp,
            color = Everforest.CommentGrey,
        )
        Spacer(Modifier.weight(1f))
        SidebarHeaderActivityBadges(
            runningCount = runningCount,
            waitingCount = waitingCount,
            unreadCount = unreadCount,
            unreadBadgeTestTag = "pinned_unread_badge",
        )
    }
}

@Composable
private fun DesktopSidebarViewBar(
    isGroupedByProject: Boolean,
    showCollapseAll: Boolean,
    anyGroupExpanded: Boolean,
    runningCount: Int,
    onlyRunning: Boolean,
    showRunningFilter: Boolean,
    showAddDirectory: Boolean = true,
    addDirectorySubtitle: String = "选择目录加入左侧项目",
    onToggleOnlyRunning: () -> Unit,
    onToggleGroupingMode: () -> Unit,
    onToggleCollapseAll: () -> Unit,
    onAddDirectory: () -> Unit = {},
) {
    val toggleHoverSource = remember { MutableInteractionSource() }
    val toggleHovered by toggleHoverSource.collectIsHoveredAsState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(24.dp)
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        LeworkTooltip(
            label = if (isGroupedByProject) "切换为按时间平铺" else "切换为按项目目录分组",
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        when {
                            toggleHovered -> Everforest.Bg2.copy(alpha = 0.85f)
                            else -> Color.Transparent
                        },
                    )
                    .hoverable(toggleHoverSource)
                    .clickable(interactionSource = toggleHoverSource, indication = null) {
                        onToggleGroupingMode()
                    }
                    .padding(horizontal = 6.dp, vertical = 2.5.dp)
                    .testTag("drawer_btn_toggle_grouping"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (isGroupedByProject) Icons.Rounded.FolderCopy else Icons.Rounded.Schedule,
                    contentDescription = null,
                    tint = if (isGroupedByProject) Everforest.Aqua else Everforest.CommentGrey,
                    modifier = Modifier.size(12.dp),
                )
                Text(
                    text = if (isGroupedByProject) "按项目" else "按时间",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Grey2,
                )
                Icon(
                    imageVector = Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (showRunningFilter) {
                SidebarRunningFilterPill(
                    runningCount = runningCount,
                    active = onlyRunning,
                    onClick = onToggleOnlyRunning,
                    modifier = Modifier.height(22.dp),
                )
            }
            if (showCollapseAll) {
                LeworkIconActionButton(
                    icon = if (anyGroupExpanded) Icons.Rounded.UnfoldLess else Icons.Rounded.UnfoldMore,
                    tooltip = if (anyGroupExpanded) "折叠全部项目" else "展开全部项目",
                    idleTint = Everforest.CommentGrey,
                    hoverTint = Everforest.Fg,
                    size = 22.dp,
                    iconSize = 13.5.dp,
                    testTag = "drawer_btn_toggle_collapse_all",
                    onClick = onToggleCollapseAll,
                )
            }
            if (showAddDirectory) {
                LeworkIconActionButton(
                    icon = Icons.Rounded.CreateNewFolder,
                    tooltip = "添加项目目录",
                    subtitle = addDirectorySubtitle,
                    idleTint = Everforest.CommentGrey,
                    hoverTint = Everforest.CodeGreen,
                    size = 22.dp,
                    iconSize = 14.dp,
                    testTag = "drawer_btn_add_directory",
                    onClick = onAddDirectory,
                )
            }
        }
    }
}

@Composable
private fun DesktopHostSectionHeader(
    section: SessionHostSection,
    collapsed: Boolean,
    isFirstSection: Boolean,
    onToggleCollapse: () -> Unit,
    onFilterToHost: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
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
            .padding(top = if (isFirstSection) 2.dp else 10.dp, bottom = 2.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = if (hovered) Everforest.Bg2.copy(alpha = 0.86f) else Everforest.Bg1.copy(alpha = 0.88f),
            border = BorderStroke(
                0.8.dp,
                if (hovered) Everforest.Bg4.copy(alpha = 0.72f) else Everforest.Bg3.copy(alpha = 0.65f),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .hoverable(hoverSource)
                .clickable(interactionSource = hoverSource, indication = null, onClick = onToggleCollapse)
                .testTag("host_section_header_${section.hostId}"),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 28.dp)
                    .padding(start = 6.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(
                    imageVector = if (collapsed) {
                        Icons.AutoMirrored.Rounded.KeyboardArrowRight
                    } else {
                        Icons.Rounded.KeyboardArrowDown
                    },
                    contentDescription = if (collapsed) "展开主机 ${section.displayName}" else "折叠主机 ${section.displayName}",
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(14.dp),
                )
                Box(
                    modifier = Modifier
                        .size(6.5.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    LeworkTooltip(
                        label = section.displayName,
                        subtitle = buildString {
                            if (section.isLocalHost) append("本机 · ")
                            append("${section.projectGroups.size} 个项目 · ${section.totalSessionCount} 个会话")
                            if (statusText != null) append(" · $statusText")
                        },
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Text(
                                text = section.displayName,
                                fontSize = 11.5.sp,
                                lineHeight = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (section.isOnline) Everforest.Fg else Everforest.Grey1,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (statusText != null) {
                                Text(
                                    text = statusText,
                                    fontSize = 9.5.sp,
                                    lineHeight = 12.sp,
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
                Box(
                    modifier = Modifier
                        .height(20.dp)
                        .widthIn(min = 20.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    if (hovered) {
                        LeworkTooltip(
                            label = "仅看此机",
                            subtitle = "只显示 ${section.displayName} 的项目与会话",
                        ) {
                            Surface(
                                shape = RoundedCornerShape(5.dp),
                                color = Everforest.BgGreen,
                                border = BorderStroke(0.8.dp, Everforest.Green.copy(alpha = 0.42f)),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .clickable(onClick = onFilterToHost)
                                    .testTag("host_section_filter_${section.hostId}"),
                            ) {
                                Text(
                                    text = "仅看",
                                    fontSize = 10.sp,
                                    lineHeight = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.CodeGreen,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                    } else {
                        Text(
                            text = "${section.totalSessionCount}",
                            fontSize = 10.sp,
                            lineHeight = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .padding(horizontal = 3.dp)
                                .testTag("host_section_count_${section.hostId}"),
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.desktopProjectGroupEntries(
    state: ConsoleUiState,
    group: SessionProjectGroup,
    groupHostId: String?,
    nestedInHostSection: Boolean,
    onDismissHostSwitcher: () -> Unit,
    onSelectSessionOnHost: (String, String?) -> Unit,
    onTogglePinSessionOnHost: (String, String?) -> Unit,
    onRequestRenameSessionOnHost: (SessionMeta, String?) -> Unit,
    onRequestMoveSessionWorkspaceOnHost: (SessionMeta, String?) -> Unit,
    onRequestForkSessionOnHost: (SessionMeta, String?) -> Unit,
    onToggleArchiveSessionOnHost: (String, Boolean, String?) -> Unit,
    onMarkSessionRead: (String, String?) -> Unit,
    onMarkSessionUnread: (String, String?) -> Unit,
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
                        DesktopTopicSidebarRow(
                            group = topicGroup,
                            collapsed = topicCollapsed,
                            inspected = state.topicsUi.inspectedTopicId == topic.id &&
                                (state.topicsUi.inspectedTopicHostId == null || state.topicsUi.inspectedTopicHostId == groupHostId),
                            nestedInHostSection = nestedInHostSection,
                            onToggleCollapse = { onToggleTopicCollapsed(topic.id, groupHostId) },
                            onInspectTopic = {
                                onDismissHostSwitcher()
                                onInspectTopic(topic.id, groupHostId)
                            },
                            onNewSessionInTopic = {
                                onDismissHostSwitcher()
                                onNewSessionInTopic(topic, groupHostId)
                            },
                            onTogglePin = { onTogglePinTopic(topic, groupHostId) },
                            onEditTopic = { onRequestEditTopic(topic, groupHostId) },
                            onToggleArchive = { onToggleArchiveTopic(topic, groupHostId) },
                            onDeleteTopic = { onRequestDeleteTopic(topic, groupHostId) },
                        )
                    }
                    if (!topicCollapsed) {
                        items(topicGroup.sessions, key = { hostScopedKey(group.hostId, it.id) }) { sess ->
                            val isUnread = !sess.archived &&
                                sess.state != SessionState.RUNNING &&
                                sess.state != SessionState.WAITING_PERMISSION &&
                                state.isSessionUnread(sess.id, groupHostId)
                            DesktopSessionRow(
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
                                    onDismissHostSwitcher()
                                    onSelectSessionOnHost(sess.id, groupHostId)
                                },
                                onTogglePin = { onTogglePinSessionOnHost(sess.id, groupHostId) },
                                onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                                allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                                onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                                onFork = if (state.canForkSession(sess, groupHostId)) {
                                    { onRequestForkSessionOnHost(sess, groupHostId) }
                                } else {
                                    null
                                },
                                showTopicActions = supportsTopics,
                                onInspectSessionTopic = { onInspectTopic(topic.id, groupHostId) },
                                onAssignToTopic = { onRequestAssignSessionTopic(sess, groupHostId) },
                                onDistillToTopic = { onRequestDistillSessionToTopic(sess, groupHostId) },
                                onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId) },
                                onMarkRead = { onMarkSessionRead(sess.id, groupHostId) },
                                onMarkUnread = { onMarkSessionUnread(sess.id, groupHostId) },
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
                        DesktopSessionRow(
                            session = sess,
                            selected = state.isActiveSession(sess.id, groupHostId),
                            isPinned = false,
                            allowPin = true,
                            isUnread = isUnread,
                            groupedProjectDisplayName = group.displayName,
                            nestedInHostSection = nestedInHostSection,
                            draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                            onClick = {
                                onDismissHostSwitcher()
                                onSelectSessionOnHost(sess.id, groupHostId)
                            },
                            onTogglePin = { onTogglePinSessionOnHost(sess.id, groupHostId) },
                            onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                            allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                            onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                            onFork = if (state.canForkSession(sess, groupHostId)) {
                                { onRequestForkSessionOnHost(sess, groupHostId) }
                            } else {
                                null
                            },
                            showTopicActions = supportsTopics,
                            onPromoteToTopic = { onRequestPromoteSessionToTopic(sess, groupHostId) },
                            onAssignToTopic = { onRequestAssignSessionTopic(sess, groupHostId) },
                            onDistillToTopic = { onRequestDistillSessionToTopic(sess, groupHostId) },
                            onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId) },
                            onMarkRead = { onMarkSessionRead(sess.id, groupHostId) },
                            onMarkUnread = { onMarkSessionUnread(sess.id, groupHostId) },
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
                    DesktopSessionRow(
                        session = sess,
                        selected = state.isActiveSession(sess.id, groupHostId),
                        isPinned = false,
                        allowPin = true,
                        isUnread = false,
                        groupedProjectDisplayName = group.displayName,
                        nestedInHostSection = nestedInHostSection,
                        draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                        onClick = {
                            onDismissHostSwitcher()
                            onSelectSessionOnHost(sess.id, groupHostId)
                        },
                        onTogglePin = { onTogglePinSessionOnHost(sess.id, groupHostId) },
                        onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                        allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                        onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                        onFork = null,
                        showTopicActions = supportsTopics,
                        onAssignToTopic = { onRequestAssignSessionTopic(sess, groupHostId) },
                        onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId) },
                        onMarkRead = { onMarkSessionRead(sess.id, groupHostId) },
                        onMarkUnread = { onMarkSessionUnread(sess.id, groupHostId) },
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
            DesktopSessionRow(
                session = sess,
                selected = state.isActiveSession(sess.id, groupHostId),
                isPinned = false,
                allowPin = true,
                isUnread = isUnread,
                groupedProjectDisplayName = group.displayName,
                nestedInHostSection = nestedInHostSection,
                draftPreview = state.draftPreviewFor(sess.id, groupHostId),
                onClick = {
                    onDismissHostSwitcher()
                    onSelectSessionOnHost(sess.id, groupHostId)
                },
                onTogglePin = { onTogglePinSessionOnHost(sess.id, groupHostId) },
                onRename = { onRequestRenameSessionOnHost(sess, groupHostId) },
                allowMoveWorkspace = state.canMoveActiveSessionWorkspace,
                onMoveWorkspace = { onRequestMoveSessionWorkspaceOnHost(sess, groupHostId) },
                onFork = if (state.canForkSession(sess, groupHostId)) {
                    { onRequestForkSessionOnHost(sess, groupHostId) }
                } else {
                    null
                },
                showTopicActions = supportsTopics,
                onPromoteToTopic = { onRequestPromoteSessionToTopic(sess, groupHostId) },
                onAssignToTopic = { onRequestAssignSessionTopic(sess, groupHostId) },
                onDistillToTopic = if (state.topicsForHost(groupHostId).isNotEmpty()) {
                    { onRequestDistillSessionToTopic(sess, groupHostId) }
                } else {
                    null
                },
                onToggleArchive = { onToggleArchiveSessionOnHost(sess.id, !sess.archived, groupHostId) },
                onMarkRead = { onMarkSessionRead(sess.id, groupHostId) },
                onMarkUnread = { onMarkSessionUnread(sess.id, groupHostId) },
            )
        }
    }
}

@Composable
private fun DesktopProjectGroupHeader(
    group: SessionProjectGroup,
    collapsed: Boolean,
    showNewSessionButton: Boolean,
    showNewTopicAction: Boolean = false,
    showRemoveButton: Boolean = false,
    showHostBadge: Boolean = false,
    nestedInHostSection: Boolean = false,
    onToggleCollapse: () -> Unit,
    onNewSessionInProject: () -> Unit,
    onNewTopicInProject: () -> Unit = {},
    onRemoveProject: () -> Unit = {},
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val hasSessions = group.sessions.isNotEmpty() || group.topicBreakdown?.hasTopics == true

    val rowContent: @Composable () -> Unit = {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sidebarHostSectionRail(nestedInHostSection)
            .padding(top = 4.dp, bottom = 1.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (hovered) Everforest.Bg1.copy(alpha = 0.85f) else Color.Transparent)
            .hoverable(hoverSource)
            .clickable(interactionSource = hoverSource, indication = null, onClick = onToggleCollapse)
            .heightIn(min = 28.dp)
            .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            .testTag("project_group_header_${group.key}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (hasSessions) {
            Icon(
                imageVector = if (collapsed) Icons.AutoMirrored.Rounded.KeyboardArrowRight else Icons.Rounded.KeyboardArrowDown,
                contentDescription = if (collapsed) "展开项目" else "折叠项目",
                tint = Everforest.CommentGrey,
                modifier = Modifier.size(14.dp),
            )
        } else {
            Spacer(Modifier.size(14.dp))
        }
        Icon(
            imageVector = if (collapsed || !hasSessions) Icons.Rounded.Folder else Icons.Rounded.FolderOpen,
            contentDescription = null,
            tint = if (group.isFallback) Everforest.Grey1 else Everforest.Aqua.copy(alpha = 0.88f),
            modifier = Modifier.size(13.5.dp),
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            LeworkTooltip(
                label = if (group.isFallback) "用户主目录 (~)" else group.displayName,
                subtitle = buildString {
                    if ((showHostBadge || nestedInHostSection) && !group.hostDisplayName.isNullOrBlank()) {
                        append(group.hostDisplayName)
                        append(" · ")
                    }
                    append(
                        if (group.isFallback) {
                            "在主目录启动或未指定工作区的会话"
                        } else {
                            group.compactPath.ifEmpty { "~" }
                        },
                    )
                },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = group.displayName,
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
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
                                    .widthIn(max = 74.dp)
                                    .padding(horizontal = 4.5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }
        val totalP0 = group.topicBreakdown?.totalP0Count ?: 0
        if (collapsed && totalP0 > 0) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = Everforest.BgRed,
            ) {
                Text(
                    text = "P0·$totalP0",
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.SoftRed,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                )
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
        Box(
            modifier = Modifier
                .height(20.dp)
                .widthIn(min = 20.dp),
            contentAlignment = Alignment.CenterEnd,
        ) {
            if (hovered && (showNewSessionButton || showRemoveButton)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (showRemoveButton) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Close,
                            tooltip = "移除项目目录",
                            idleTint = Everforest.CommentGrey,
                            hoverTint = Everforest.SoftRed,
                            size = 20.dp,
                            iconSize = 12.5.dp,
                            testTag = "project_group_remove_${group.key}",
                            onClick = onRemoveProject,
                        )
                    }
                    if (showNewSessionButton) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Add,
                            tooltip = "在 ${group.displayName} 中新建会话",
                            idleTint = Everforest.Grey1,
                            hoverTint = Everforest.Green,
                            size = 20.dp,
                            iconSize = 13.5.dp,
                            testTag = "project_group_new_${group.key}",
                            onClick = onNewSessionInProject,
                        )
                    }
                }
            } else {
                Text(
                    text = "${group.sessions.size}",
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .padding(horizontal = 3.dp)
                        .testTag("project_group_count_${group.key}"),
                )
            }
        }
    }
    }
    if (showNewTopicAction || showNewSessionButton) {
        LeworkDesktopContextMenuHost(
            modifier = Modifier.fillMaxWidth(),
            entriesProvider = {
                buildList {
                    if (showNewSessionButton) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "proj_new_session_${group.key}",
                                label = "在 ${group.displayName} 中新建会话",
                                icon = Icons.Rounded.Add,
                                onClick = onNewSessionInProject,
                            ),
                        )
                    }
                    if (showNewTopicAction) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "proj_new_topic_${group.key}",
                                label = "新建专题…",
                                icon = LeworkTopicIcon,
                                accent = true,
                                onClick = onNewTopicInProject,
                            ),
                        )
                    }
                }
            },
        ) {
            rowContent()
        }
    } else {
        rowContent()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DesktopSessionRow(
    session: SessionMeta,
    selected: Boolean,
    isPinned: Boolean,
    allowPin: Boolean,
    isUnread: Boolean = false,
    groupedProjectDisplayName: String? = null,
    nestedInHostSection: Boolean = false,
    nestedInTopic: Boolean = false,
    hostDisplayName: String? = null,
    draftPreview: String? = null,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    allowMoveWorkspace: Boolean = true,
    onMoveWorkspace: () -> Unit = {},
    onFork: (() -> Unit)? = null,
    showTopicActions: Boolean = false,
    onInspectSessionTopic: (() -> Unit)? = null,
    onPromoteToTopic: (() -> Unit)? = null,
    onAssignToTopic: (() -> Unit)? = null,
    onDistillToTopic: (() -> Unit)? = null,
    onToggleArchive: () -> Unit,
    onMarkRead: () -> Unit = {},
    onMarkUnread: () -> Unit = {},
) {
    val rowHoverSource = remember { MutableInteractionSource() }
    val isRowHovered by rowHoverSource.collectIsHoveredAsState()
    val showInlineActions = isRowHovered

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
            draftPreview = draftPreview,
            nowMs = nowMs,
            hostDisplayName = hostDisplayName,
            isUnread = effectiveUnread,
        )
    }
    val showsDraftPreviewTag = !selected && draftPreview != null && !isWaiting && !isRunning

    val groupedIndentModifier = if (groupedProjectDisplayName != null) {
        Modifier
            .drawBehind {
                val guideX = 9.dp.toPx()
                drawLine(
                    color = Everforest.Bg3.copy(alpha = 0.55f),
                    start = Offset(guideX, 0f),
                    end = Offset(guideX, size.height),
                    strokeWidth = 1.dp.toPx(),
                )
                if (nestedInTopic) {
                    val topicGuideX = 21.dp.toPx()
                    drawLine(
                        color = Everforest.Aqua.copy(alpha = 0.28f),
                        start = Offset(topicGuideX, 0f),
                        end = Offset(topicGuideX, size.height),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }
            .padding(start = if (nestedInTopic) 27.dp else 15.dp)
    } else {
        Modifier
    }

    LeworkDesktopContextMenuHost(
        modifier = Modifier
            .fillMaxWidth()
            .sidebarHostSectionRail(nestedInHostSection)
            .then(groupedIndentModifier),
        entriesProvider = {
            buildList {
                if (!session.archived && !isRunning && !isWaiting) {
                    if (effectiveUnread) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "mark_read_${session.id}",
                                label = "标为已读",
                                icon = Icons.Rounded.DoneAll,
                                accent = true,
                                onClick = onMarkRead,
                            ),
                        )
                    } else {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "mark_unread_${session.id}",
                                label = "标为未读",
                                icon = Icons.Rounded.MarkChatUnread,
                                onClick = onMarkUnread,
                            ),
                        )
                    }
                    add(LeworkContextMenuEntry.Divider)
                }
                if (allowPin && !session.archived) {
                    add(
                        LeworkContextMenuEntry.Action(
                            id = "pin_${session.id}",
                            label = if (isPinned) "取消置顶" else "置顶会话",
                            icon = LeworkPinIcon,
                            onClick = onTogglePin,
                        ),
                    )
                }
                add(
                    LeworkContextMenuEntry.Action(
                        id = "rename_${session.id}",
                        label = "重命名会话",
                        icon = Icons.Rounded.Edit,
                        onClick = onRename,
                    ),
                )
                if (onFork != null) {
                    add(
                        LeworkContextMenuEntry.Action(
                            id = "fork_${session.id}",
                            label = "分叉新会话",
                            icon = Icons.Rounded.AccountTree,
                            onClick = onFork,
                        ),
                    )
                }
                if (showTopicActions && !session.archived) {
                    add(LeworkContextMenuEntry.Divider)
                    if (onInspectSessionTopic != null) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "inspect_session_topic_${session.id}",
                                label = "查看所属专题",
                                icon = LeworkTopicIcon,
                                accent = true,
                                onClick = onInspectSessionTopic,
                            ),
                        )
                    }
                    if (onPromoteToTopic != null && session.topicId.isNullOrBlank()) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "promote_topic_${session.id}",
                                label = "升级为专题…",
                                icon = LeworkTopicIcon,
                                accent = true,
                                onClick = onPromoteToTopic,
                            ),
                        )
                    }
                    if (onAssignToTopic != null) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "assign_topic_${session.id}",
                                label = if (session.topicId.isNullOrBlank()) "归入专题…" else "更换或移出专题…",
                                icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                                onClick = onAssignToTopic,
                            ),
                        )
                    }
                    if (onDistillToTopic != null) {
                        add(
                            LeworkContextMenuEntry.Action(
                                id = "distill_topic_${session.id}",
                                label = "沉淀要点到专题…",
                                icon = Icons.Rounded.AutoAwesome,
                                onClick = onDistillToTopic,
                            ),
                        )
                    }
                }
                if (allowMoveWorkspace && session.worktree == null) {
                    add(
                        LeworkContextMenuEntry.Action(
                            id = "move_workspace_${session.id}",
                            label = "归类到项目目录…",
                            icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                            onClick = onMoveWorkspace,
                        ),
                    )
                }
                add(
                    LeworkContextMenuEntry.Action(
                        id = "archive_${session.id}",
                        label = if (session.archived) "移出归档" else "归档会话",
                        icon = if (session.archived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        onClick = onToggleArchive,
                    ),
                )
            }
        },
    ) {
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = when {
                selected -> Everforest.Bg2
                isRowHovered -> Everforest.Bg1
                isWaiting -> Everforest.BgYellow.copy(alpha = 0.24f)
                effectiveUnread -> Everforest.BgBlue.copy(alpha = 0.22f)
                else -> Color.Transparent
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("session_row_${session.id}")
                .clip(RoundedCornerShape(9.dp))
                .hoverable(rowHoverSource)
                .combinedClickable(
                    interactionSource = rowHoverSource,
                    indication = null,
                    onClick = onClick,
                ),
        ) {
            Row(
                modifier = Modifier.padding(
                    start = 8.dp,
                    end = 6.dp,
                    top = 6.dp,
                    bottom = 6.dp,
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

            if (showInlineActions) {
                // Direct Desktop Hover Inline Action Buttons: [标为已读 (if unread)] [重命名] [归类目录] [归档] [置顶 Pin]
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (effectiveUnread) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.DoneAll,
                            tooltip = "标为已读",
                            idleTint = Everforest.Blue,
                            hoverTint = Everforest.Blue,
                            size = 24.dp,
                            iconSize = 13.5.dp,
                            testTag = "session_mark_read_${session.id}",
                            onClick = onMarkRead,
                        )
                    }
                    LeworkIconActionButton(
                        icon = Icons.Rounded.Edit,
                        tooltip = "重命名会话",
                        idleTint = Everforest.Grey1,
                        hoverTint = Everforest.Fg,
                        size = 24.dp,
                        iconSize = 13.5.dp,
                        testTag = "session_rename_${session.id}",
                        onClick = onRename,
                    )
                    if (allowMoveWorkspace && session.worktree == null) {
                        LeworkIconActionButton(
                            icon = Icons.AutoMirrored.Rounded.DriveFileMove,
                            tooltip = "归类到项目目录…",
                            idleTint = Everforest.Grey1,
                            hoverTint = Everforest.Aqua,
                            size = 24.dp,
                            iconSize = 13.5.dp,
                            testTag = "session_move_workspace_${session.id}",
                            onClick = onMoveWorkspace,
                        )
                    }
                    LeworkIconActionButton(
                        icon = if (session.archived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        tooltip = if (session.archived) "移出归档" else "归档会话",
                        idleTint = if (session.archived) Everforest.Green else Everforest.Grey1,
                        hoverTint = if (session.archived) Everforest.Green else Everforest.Fg,
                        size = 24.dp,
                        iconSize = 13.5.dp,
                        testTag = "session_archive_${session.id}",
                        onClick = onToggleArchive,
                    )
                    if (allowPin) {
                        LeworkIconActionButton(
                            icon = LeworkPinIcon,
                            tooltip = if (isPinned) "取消置顶" else "置顶会话",
                            active = isPinned,
                            activeTint = Everforest.BoldGold,
                            activeContainerColor = Everforest.BgYellow,
                            idleTint = Everforest.Grey1,
                            hoverTint = Everforest.BoldGold,
                            size = 24.dp,
                            iconSize = 13.5.dp,
                            testTag = "session_pin_${session.id}",
                            onClick = onTogglePin,
                        )
                    }
                }
            } else {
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
                            LeworkTooltip(label = "有新回复未读，点击查看") {
                                SidebarUnreadDot(
                                    size = 6.5.dp,
                                    modifier = Modifier.testTag("session_unread_dot_${session.id}"),
                                )
                            }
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
                    LeworkTooltip(label = "有新回复未读，点击查看") {
                        SidebarUnreadDot(
                            size = 7.dp,
                            modifier = Modifier
                                .padding(end = 3.dp)
                                .testTag("session_unread_dot_${session.id}"),
                        )
                    }
                }
            }
        }
        }
    }
}
