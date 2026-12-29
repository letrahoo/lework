package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.isDevPreviewBuild
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConsoleUiState
import dev.lework.store.projectDirectoryShortLabel
import dev.lework.ui.EngineGlyphIcon
import dev.lework.ui.Everforest
import dev.lework.ui.ExternalAppOpenerButton
import dev.lework.ui.GitHubPrStatusPill
import dev.lework.ui.LeworkTopicIcon
import dev.lework.ui.SidebarUnreadDot
import dev.lework.ui.TopicHeaderStatusPill
import dev.lework.ui.isLocalHubHost

internal enum class DesktopInspectorTab {
    TOPIC,
    DIFF,
    PULL_REQUESTS,
    FILES,
    ARTIFACTS,
}

/**
 * Horizontal room reserved at the window's top-left for native window controls (macOS traffic lights)
 * when the desktop shell draws its own unified title strip. `0.dp` on platforms with a native title bar.
 */
val LocalWindowChromeLeadingInset = compositionLocalOf { 0.dp }
val LocalMacDesktop = compositionLocalOf { false }

@Composable
internal fun desktopSettingsShortcut() = if (LocalMacDesktop.current) "⌘," else "Ctrl+,"

/**
 * Platform-injected window drag wrapper for custom unified title strips (e.g. Compose Desktop's
 * `WindowDraggableArea` on macOS full-window-content). Defaults to a plain `Box` on non-desktop
 * platforms and headless UI tests so `commonMain` stays strictly KMP-pure.
 */
val LocalWindowDragArea = compositionLocalOf<@Composable (Modifier, @Composable () -> Unit) -> Unit> {
    { modifier, content -> Box(modifier = modifier) { content() } }
}

private const val SWITCHER_RECENT_LIMIT = 8

/**
 * Unified top chrome strip for the expanded desktop left sidebar (height = [DesktopHeaderHeight]):
 * - Leading (immediately after macOS traffic lights): `[|]` sidebar collapse button, sharing the
 *   exact pixel coordinates of `desktop_btn_expand_sidebar` when the sidebar is collapsed.
 * - Trailing: subtle `<` / `>` session history navigation controls (`⌘[` / `⌘]`).
 */
@Composable
internal fun DesktopSidebarTopChrome(
    canNavigateBack: Boolean,
    canNavigateForward: Boolean,
    onCollapseSidebar: () -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateForward: () -> Unit,
) {
    val leadingInset = LocalWindowChromeLeadingInset.current
    val dragArea = LocalWindowDragArea.current

    dragArea(
        Modifier
            .fillMaxWidth()
            .height(DesktopHeaderHeight)
            .testTag("desktop_sidebar_top_chrome"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(modifier = Modifier.padding(start = leadingInset)) {
                LeworkIconActionButton(
                    icon = LeworkPanelLeftIcon,
                    tooltip = "收起侧边栏",
                    shortcut = "⌘B",
                    size = DesktopControlSize,
                    iconSize = 16.dp,
                    testTag = "drawer_btn_collapse_sidebar",
                    onClick = onCollapseSidebar,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                LeworkIconActionButton(
                    icon = Icons.Rounded.ChevronLeft,
                    tooltip = "返回上一个访问会话",
                    shortcut = "⌘[",
                    enabled = canNavigateBack,
                    size = DesktopControlSize,
                    iconSize = 18.dp,
                    testTag = "drawer_btn_history_back",
                    onClick = onNavigateBack,
                )
                LeworkIconActionButton(
                    icon = Icons.Rounded.ChevronRight,
                    tooltip = "前进到下一个访问会话",
                    shortcut = "⌘]",
                    enabled = canNavigateForward,
                    size = DesktopControlSize,
                    iconSize = 18.dp,
                    testTag = "drawer_btn_history_forward",
                    onClick = onNavigateForward,
                )
            }
        }
    }
}

/**
 * ChatGPT-style unified top strip (zero bottom divider line):
 * - Left: sidebar expand entry (only when sidebar is collapsed, at the exact same pixel offset as
 *   [DesktopSidebarTopChrome]'s collapse button).
 * - Center: current-session switcher pill & quick actions dropdown.
 * - Right: local external app opener (when connected to a local Hub host with a valid path) and
 *   right inspector drawer toggle (omitted when the right drawer is docked open, since the drawer
 *   hosts the exact same toggle at the far top-right window corner).
 */
@Composable
internal fun DesktopWorkspaceHeader(
    state: ConsoleUiState,
    activeSession: SessionMeta?,
    showExpandSidebarButton: Boolean,
    activeInspectorTab: DesktopInspectorTab?,
    showInspectorToggle: Boolean = true,
    terminalOpen: Boolean = false,
    hasActiveTerminals: Boolean = false,
    onExpandSidebar: () -> Unit,
    onOpenSettings: () -> Unit = {},
    onToggleTerminal: () -> Unit = {},
    onToggleInspector: () -> Unit,
    onOpenPullRequests: () -> Unit = {},
    onOpenActiveTopic: () -> Unit = {},
    onSelectSession: (String) -> Unit,
    onSelectSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onSelectSession(sid) },
    onNewSession: () -> Unit,
    onOpenWorkspaceDialog: () -> Unit = {},
    onRenameSession: () -> Unit,
    onForkSession: (() -> Unit)? = null,
    onShareSession: (() -> Unit)? = null,
    onMoveSessionWorkspace: (() -> Unit)? = null,
    onAssignSessionTopic: (() -> Unit)? = null,
    onDistillSessionToTopic: (() -> Unit)? = null,
    onSyncActiveTopicToSession: (() -> Unit)? = null,
    onToggleArchiveSession: () -> Unit,
) {
    val primaryPath = activeSession?.worktree?.baseRepoPath
        ?: activeSession?.workspaces?.firstOrNull()
        ?: activeSession?.cwd
        ?: state.selectedWorkspacePath
    val externalOpenPath = activeSession?.worktree?.worktreePath?.takeIf { it.isNotBlank() }
        ?: activeSession?.cwd?.takeIf { it.isNotBlank() }
        ?: primaryPath
    val wsShort = projectDirectoryShortLabel(primaryPath, emptyFallback = "默认工作区")
    val leadingInset = LocalWindowChromeLeadingInset.current
    val dragArea = LocalWindowDragArea.current
    val hasArtifacts = activeSession != null &&
        (state.activeSessionArtifacts.isNotEmpty() || ((activeSession.artifactCount ?: 0) > 0))
    val isLocalHost = isLocalHubHost(state)
    val isDevPreview = isDevPreviewBuild()

    dragArea(
        Modifier
            .fillMaxWidth()
            .height(DesktopHeaderHeight)
            .testTag("desktop_workspace_header"),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
        ) {
            if (showExpandSidebarButton || isDevPreview) {
                Row(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = if (showExpandSidebarButton) leadingInset else 0.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (showExpandSidebarButton) {
                        val waitingCount = state.totalWaitingPermissionCount
                        val unreadCount = state.allHostsUnreadCount
                        val runningCount = state.runningSessions.size
                        val expandTooltip = when {
                            waitingCount > 0 -> "展开侧边栏（$waitingCount 个待审批）"
                            unreadCount > 0 -> "展开侧边栏（$unreadCount 条未读回复）"
                            runningCount > 0 -> "展开侧边栏（$runningCount 个进行中）"
                            else -> "展开侧边栏"
                        }
                        val expandBadgeColor = when {
                            waitingCount > 0 -> Everforest.BoldGold
                            unreadCount > 0 -> Everforest.Blue
                            else -> Everforest.Orange
                        }
                        LeworkIconActionButton(
                            icon = LeworkPanelLeftIcon,
                            tooltip = expandTooltip,
                            shortcut = "⌘B",
                            showBadgeDot = waitingCount > 0 || unreadCount > 0 || runningCount > 0,
                            badgeColor = expandBadgeColor,
                            size = DesktopControlSize,
                            iconSize = 16.dp,
                            testTag = "desktop_btn_expand_sidebar",
                            onClick = onExpandSidebar,
                        )
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Settings,
                            tooltip = "设置",
                            shortcut = desktopSettingsShortcut(),
                            showBadgeDot = state.appUpdate.hasVisibleBanner,
                            badgeColor = Everforest.Green,
                            testTag = "desktop_header_settings",
                            onClick = onOpenSettings,
                        )
                    }
                    if (isDevPreview) {
                        Box(modifier = Modifier.testTag("desktop_dev_mode_badge")) {
                            LeworkTooltip(
                                label = "本地 Dev 隔离预览环境",
                                subtitle = "仅连接隔离 Dev Hub，不干扰生产环境与全局热键",
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = Everforest.BgYellow,
                                    border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
                                ) {
                                    Text(
                                        text = "DEV",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = Everforest.BoldGold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            val showOwnerWorkspaceTools = state.selectedEngineRequiresWorkspace && !state.isFamilyMemberRole
            val showScopedInspector = state.canBrowseActiveWorkspaceFiles ||
                state.canInspectScopedGitDiff ||
                (state.isFamilyMemberRole && state.activeSession != null && state.workspaces.isNotEmpty())
            val showRightTools = showOwnerWorkspaceTools || (showScopedInspector && showInspectorToggle)
            val activeTopic = if (state.activeHubSupportsTopics) state.activeSessionTopic else null
            val showTopicPill = showOwnerWorkspaceTools && activeTopic != null
            val showPrPill = showOwnerWorkspaceTools &&
                state.githubPr.isGitHubReady &&
                (state.githubPr.currentBranchPr != null || state.githubPr.prs.any { it.state == dev.lework.protocol.GitHubPrState.OPEN })
            val leftReserve: Dp = (if (showExpandSidebarButton) leadingInset + DesktopControlSize * 2 + 16.dp else 4.dp) +
                (if (isDevPreview) 48.dp else 0.dp)
            val rightReserve: Dp = if (!showRightTools) {
                4.dp
            } else if (!showOwnerWorkspaceTools) {
                DesktopControlSize + 12.dp
            } else {
                (if (showInspectorToggle) DesktopControlSize + 8.dp else 0.dp) +
                    (DesktopControlSize + 6.dp) +
                    (if (externalOpenPath.isNotBlank() && isLocalHost) DesktopControlSize + 6.dp else 0.dp) +
                    (if (showPrPill) 128.dp else 0.dp) +
                    (if (showTopicPill) 144.dp else 0.dp) +
                    4.dp
            }
            val useSymmetricCenter = maxWidth >= 560.dp
            val startPad = if (useSymmetricCenter) maxOf(leftReserve, rightReserve) else leftReserve
            val endPad = if (useSymmetricCenter) maxOf(leftReserve, rightReserve) else rightReserve

            // Center: current-session switcher
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(start = startPad, end = endPad),
            ) {
                SessionSwitcherTrigger(
                    state = state,
                    activeSession = activeSession,
                    primaryPath = primaryPath,
                    wsShort = wsShort,
                    onSelectSession = onSelectSession,
                    onSelectSessionOnHost = onSelectSessionOnHost,
                    onNewSession = onNewSession,
                    onOpenWorkspaceDialog = onOpenWorkspaceDialog,
                    onRenameSession = onRenameSession,
                    onForkSession = onForkSession,
                    onShareSession = onShareSession,
                    onMoveSessionWorkspace = onMoveSessionWorkspace,
                    onAssignSessionTopic = onAssignSessionTopic,
                    onDistillSessionToTopic = onDistillSessionToTopic,
                    onSyncActiveTopicToSession = onSyncActiveTopicToSession,
                    onToggleArchiveSession = onToggleArchiveSession,
                )
            }

            // Right: Topic status pill + GitHub PR status pill + external app opener (local hosts only) + right inspector drawer toggle
            if (showRightTools) {
                Row(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (showOwnerWorkspaceTools && activeTopic != null) {
                        LeworkTooltip(
                            label = "专题「${activeTopic.title}」",
                            subtitle = "点击查看专题简报、决策与待跟进事项",
                        ) {
                            TopicHeaderStatusPill(
                                topic = activeTopic,
                                active = activeInspectorTab == DesktopInspectorTab.TOPIC &&
                                    state.topicsUi.inspectedTopicId == activeTopic.id,
                                onClick = onOpenActiveTopic,
                            )
                        }
                    }
                    if (showPrPill) {
                        val curPr = state.githubPr.currentBranchPr
                        LeworkTooltip(
                            label = if (curPr != null) "PR #${curPr.number} · ${curPr.title}" else "查看 GitHub 拉取请求",
                            shortcut = "⇧⌘G",
                        ) {
                            GitHubPrStatusPill(
                                ghState = state.githubPr,
                                active = activeInspectorTab == DesktopInspectorTab.PULL_REQUESTS,
                                onClick = onOpenPullRequests,
                            )
                        }
                    }
                    if (showOwnerWorkspaceTools && externalOpenPath.isNotBlank()) {
                        ExternalAppOpenerButton(
                            targetPath = externalOpenPath,
                            isLocalHost = isLocalHost,
                            compact = false,
                            testTag = "topbar_btn_open_external_app",
                        )
                    }
                    if (showOwnerWorkspaceTools) {
                        LeworkIconActionButton(
                            icon = Icons.Rounded.Terminal,
                            tooltip = if (terminalOpen) "收起内置终端" else "打开内置终端",
                            shortcut = "⌃`",
                            active = terminalOpen,
                            activeTint = Everforest.CodeGreen,
                            showBadgeDot = hasActiveTerminals && !terminalOpen,
                            badgeColor = Everforest.CodeGreen,
                            size = DesktopControlSize,
                            iconSize = 16.dp,
                            testTag = "topbar_btn_terminal",
                            onClick = onToggleTerminal,
                        )
                    }
                    if (showInspectorToggle && (showOwnerWorkspaceTools || showScopedInspector)) {
                        LeworkIconActionButton(
                            icon = LeworkPanelRightIcon,
                            tooltip = if (activeInspectorTab != null) "收起右侧面板" else "打开右侧面板",
                            shortcut = "⇧⌘D",
                            active = activeInspectorTab != null,
                            activeTint = Everforest.Fg,
                            showBadgeDot = hasArtifacts && activeInspectorTab == null,
                            badgeColor = Everforest.BoldGold,
                            size = DesktopControlSize,
                            iconSize = 16.dp,
                            testTag = "topbar_btn_inspector",
                            onClick = onToggleInspector,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionSwitcherTrigger(
    state: ConsoleUiState,
    activeSession: SessionMeta?,
    primaryPath: String,
    wsShort: String,
    onSelectSession: (String) -> Unit,
    onSelectSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onSelectSession(sid) },
    onNewSession: () -> Unit,
    onOpenWorkspaceDialog: () -> Unit,
    onRenameSession: () -> Unit,
    onForkSession: (() -> Unit)? = null,
    onShareSession: (() -> Unit)? = null,
    onMoveSessionWorkspace: (() -> Unit)? = null,
    onAssignSessionTopic: (() -> Unit)? = null,
    onDistillSessionToTopic: (() -> Unit)? = null,
    onSyncActiveTopicToSession: (() -> Unit)? = null,
    onToggleArchiveSession: () -> Unit,
) {
    var switcherOpen by remember { mutableStateOf(false) }
    val pillHover = remember { MutableInteractionSource() }
    val pillHovered by pillHover.collectIsHoveredAsState()

    Box {
        LeworkTooltip(
            label = "切换会话或操作当前会话",
            subtitle = if (state.isMultiHostActive) {
                "${state.activeHostDisplayName} · ${primaryPath.ifBlank { "默认工作区" }}"
            } else {
                primaryPath.ifBlank { "默认工作区" }
            },
            enabled = !switcherOpen,
        ) {
            Row(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .height(DesktopControlSize)
                    .clip(RoundedCornerShape(DesktopControlRadius))
                    .background(
                        if (switcherOpen || pillHovered) {
                            Everforest.Bg2.copy(alpha = 0.72f)
                        } else {
                            Color.Transparent
                        },
                    )
                    .hoverable(pillHover)
                    .clickable(interactionSource = pillHover, indication = null) {
                        switcherOpen = !switcherOpen
                    }
                    .padding(horizontal = 10.dp)
                    .testTag("topbar_session_switcher"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.isMultiHostActive) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(0.8.dp, Everforest.Aqua.copy(alpha = 0.35f)),
                    ) {
                        Text(
                            text = state.activeHostDisplayName,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Aqua,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .testTag("topbar_active_host_badge")
                                .widthIn(max = 110.dp)
                                .padding(horizontal = 5.5.dp, vertical = 1.5.dp),
                        )
                    }
                }
                if (activeSession != null) {
                    EngineGlyphIcon(engineId = activeSession.engineId, size = 14.dp)
                    if (
                        activeSession.state == SessionState.RUNNING ||
                        activeSession.state == SessionState.WAITING_PERMISSION
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (activeSession.state == SessionState.WAITING_PERMISSION) {
                                        Everforest.BoldGold
                                    } else {
                                        Everforest.Orange
                                    },
                                ),
                        )
                    }
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Folder,
                        contentDescription = null,
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(13.5.dp),
                    )
                }

                Text(
                    text = wsShort,
                    fontSize = 12.5.sp,
                    color = Everforest.Grey1,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 120.dp),
                )
                Text(text = "/", fontSize = 12.5.sp, color = Everforest.Grey0)

                if (activeSession?.archived == true) {
                    Surface(shape = RoundedCornerShape(4.dp), color = Everforest.BgYellow) {
                        Text(
                            text = "已归档",
                            fontSize = 10.sp,
                            color = Everforest.BoldGold,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                        )
                    }
                }
                activeSession?.worktree?.let { wt ->
                    Icon(
                        imageVector = Icons.Rounded.AccountTree,
                        contentDescription = "独立分支工作区 ${wt.branch}",
                        tint = Everforest.Aqua,
                        modifier = Modifier.size(12.dp),
                    )
                }
                Text(
                    text = activeSession?.title ?: "新会话",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (activeSession != null) Everforest.Fg else Everforest.Grey2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (activeSession == null && state.draftUseWorktree) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = Everforest.BgGreen,
                        border = BorderStroke(0.8.dp, Everforest.Aqua.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "独立分支",
                            fontSize = 10.sp,
                            color = Everforest.Aqua,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                        )
                    }
                } else if (activeSession == null && state.activeDraftForkOrigin != null) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = Everforest.BgBlue.copy(alpha = 0.55f),
                        border = BorderStroke(0.8.dp, Everforest.Aqua.copy(alpha = 0.45f)),
                    ) {
                        Text(
                            text = "分叉新会话",
                            fontSize = 10.sp,
                            color = Everforest.Aqua,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                        )
                    }
                }
                Icon(
                    imageVector = if (switcherOpen) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = "切换会话",
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(15.dp),
                )
            }
        }

        SessionSwitcherDropdown(
            expanded = switcherOpen,
            state = state,
            activeSession = activeSession,
            wsShort = wsShort,
            onDismiss = { switcherOpen = false },
            onSelectSession = onSelectSession,
            onSelectSessionOnHost = onSelectSessionOnHost,
            onNewSession = onNewSession,
            onOpenWorkspaceDialog = onOpenWorkspaceDialog,
            onRenameSession = onRenameSession,
            onForkSession = onForkSession,
            onShareSession = onShareSession,
            onMoveSessionWorkspace = onMoveSessionWorkspace,
            onAssignSessionTopic = onAssignSessionTopic,
            onDistillSessionToTopic = onDistillSessionToTopic,
            onSyncActiveTopicToSession = onSyncActiveTopicToSession,
            onToggleArchiveSession = onToggleArchiveSession,
        )
    }
}

@Composable
private fun SessionSwitcherDropdown(
    expanded: Boolean,
    state: ConsoleUiState,
    activeSession: SessionMeta?,
    wsShort: String,
    onDismiss: () -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectSessionOnHost: (sessionId: String, hostId: String?) -> Unit = { sid, _ -> onSelectSession(sid) },
    onNewSession: () -> Unit,
    onOpenWorkspaceDialog: () -> Unit,
    onRenameSession: () -> Unit,
    onForkSession: (() -> Unit)? = null,
    onShareSession: (() -> Unit)? = null,
    onMoveSessionWorkspace: (() -> Unit)? = null,
    onAssignSessionTopic: (() -> Unit)? = null,
    onDistillSessionToTopic: (() -> Unit)? = null,
    onSyncActiveTopicToSession: (() -> Unit)? = null,
    onToggleArchiveSession: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
    ) {
        DropdownMenuItem(
            text = { Text("新会话", fontSize = 12.5.sp, color = Everforest.Fg) },
            leadingIcon = {
                Icon(Icons.Rounded.Add, null, tint = Everforest.CommentGrey, modifier = Modifier.size(15.dp))
            },
            trailingIcon = {
                Text(
                    text = "⌘N",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey0,
                )
            },
            onClick = {
                onDismiss()
                onNewSession()
            },
            modifier = Modifier.testTag("switcher_new_session"),
        )

        if ((state.selectedEngineRequiresWorkspace && !state.isFamilyMemberRole) || state.canBrowseActiveWorkspaceFiles) {
            DropdownMenuItem(
                text = { Text("切换工作区目录", fontSize = 12.5.sp, color = Everforest.Fg) },
                leadingIcon = {
                    Icon(Icons.Rounded.FolderOpen, null, tint = Everforest.CommentGrey, modifier = Modifier.size(15.dp))
                },
                trailingIcon = {
                    Text(
                        text = wsShort,
                        fontSize = 11.sp,
                        color = Everforest.Grey1,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 96.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    onOpenWorkspaceDialog()
                },
                modifier = Modifier.testTag("switcher_open_workspace"),
            )
        }

        val recent = state.unifiedVisibleSidebarSessions
            .filter { !it.session.archived }
            .sortedByDescending { it.session.updatedAt }
            .take(SWITCHER_RECENT_LIMIT)
        if (recent.isNotEmpty()) {
            HorizontalDivider(color = Everforest.Bg2)
            for (item in recent) {
                val sess = item.session
                val itemHostId = item.hostId.takeIf { it.isNotBlank() }
                val current = state.isActiveSession(sess.id, itemHostId)
                val isUnread = !current &&
                    !sess.archived &&
                    sess.state != SessionState.RUNNING &&
                    sess.state != SessionState.WAITING_PERMISSION &&
                    state.isSessionUnread(sess.id, itemHostId)
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.widthIn(max = 300.dp),
                        ) {
                            Text(
                                text = if (state.isMultiHostActive && item.hostDisplayName.isNotBlank()) {
                                    "${sess.title} · ${item.hostDisplayName}"
                                } else {
                                    sess.title
                                },
                                fontSize = 12.5.sp,
                                color = when {
                                    current -> Everforest.CodeGreen
                                    isUnread -> Everforest.BoldFg
                                    else -> Everforest.Fg
                                },
                                fontWeight = if (current || isUnread) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            if (
                                sess.state == SessionState.RUNNING ||
                                sess.state == SessionState.WAITING_PERMISSION
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (sess.state == SessionState.WAITING_PERMISSION) {
                                                Everforest.BoldGold
                                            } else {
                                                Everforest.Orange
                                            },
                                        ),
                                )
                            } else if (isUnread) {
                                SidebarUnreadDot(
                                    size = 6.dp,
                                    modifier = Modifier.testTag("switcher_unread_dot_${sess.id}"),
                                )
                            }
                        }
                    },
                    leadingIcon = {
                        EngineGlyphIcon(engineId = sess.engineId, size = 14.dp)
                    },
                    trailingIcon = if (current) {
                        {
                            Icon(
                                Icons.Rounded.Check,
                                null,
                                tint = Everforest.CodeGreen,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        onDismiss()
                        onSelectSessionOnHost(sess.id, itemHostId)
                    },
                    modifier = Modifier.testTag("switcher_session_${sess.id}"),
                )
            }
        }

        if (activeSession != null) {
            HorizontalDivider(color = Everforest.Bg2)
            DropdownMenuItem(
                text = { Text("重命名当前会话", fontSize = 12.5.sp, color = Everforest.Fg) },
                leadingIcon = {
                    Icon(Icons.Rounded.Edit, null, tint = Everforest.CommentGrey, modifier = Modifier.size(15.dp))
                },
                onClick = {
                    onDismiss()
                    onRenameSession()
                },
                modifier = Modifier.testTag("active_session_rename_trigger"),
            )
            if (onForkSession != null) {
                DropdownMenuItem(
                    text = { Text("分叉新会话", fontSize = 12.5.sp, color = Everforest.Fg) },
                    leadingIcon = {
                        Icon(Icons.Rounded.AccountTree, null, tint = Everforest.Aqua, modifier = Modifier.size(15.dp))
                    },
                    onClick = {
                        onDismiss()
                        onForkSession()
                    },
                    modifier = Modifier.testTag("active_session_fork"),
                )
            }
            if (onShareSession != null) {
                DropdownMenuItem(
                    text = { Text("分享对话", fontSize = 12.5.sp, color = Everforest.Fg) },
                    leadingIcon = { Icon(Icons.Rounded.Share, null, tint = Everforest.Aqua, modifier = Modifier.size(15.dp)) },
                    onClick = { onDismiss(); onShareSession() },
                    modifier = Modifier.testTag("active_session_share"),
                )
            }
            if (onAssignSessionTopic != null) {
                DropdownMenuItem(
                    text = {
                        Text(
                            if (state.activeSessionTopic != null) "更换或移出专题…" else "归入专题…",
                            fontSize = 12.5.sp,
                            color = Everforest.Fg,
                        )
                    },
                    leadingIcon = { Icon(LeworkTopicIcon, null, tint = Everforest.Aqua, modifier = Modifier.size(15.dp)) },
                    onClick = {
                        onDismiss()
                        onAssignSessionTopic()
                    },
                    modifier = Modifier.testTag("active_session_assign_topic"),
                )
            }
            if (onSyncActiveTopicToSession != null) {
                DropdownMenuItem(
                    text = { Text("同步专题最新上下文到本会话", fontSize = 12.5.sp, color = Everforest.Aqua) },
                    leadingIcon = { Icon(Icons.Rounded.Refresh, null, tint = Everforest.Aqua, modifier = Modifier.size(15.dp)) },
                    onClick = {
                        onDismiss()
                        onSyncActiveTopicToSession()
                    },
                    modifier = Modifier.testTag("active_session_sync_topic"),
                )
            }
            if (onDistillSessionToTopic != null) {
                DropdownMenuItem(
                    text = { Text("沉淀要点到专题…", fontSize = 12.5.sp, color = Everforest.Fg) },
                    leadingIcon = { Icon(Icons.Rounded.AutoAwesome, null, tint = Everforest.BoldGold, modifier = Modifier.size(15.dp)) },
                    onClick = {
                        onDismiss()
                        onDistillSessionToTopic()
                    },
                    modifier = Modifier.testTag("active_session_distill_topic"),
                )
            }
            if (state.canMoveActiveSessionWorkspace && activeSession.worktree == null && onMoveSessionWorkspace != null) {
                DropdownMenuItem(
                    text = { Text("归类到项目目录…", fontSize = 12.5.sp, color = Everforest.Fg) },
                    leadingIcon = {
                        Icon(
                            Icons.AutoMirrored.Rounded.DriveFileMove,
                            null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(15.dp),
                        )
                    },
                    onClick = {
                        onDismiss()
                        onMoveSessionWorkspace()
                    },
                    modifier = Modifier.testTag("active_session_move_workspace_btn"),
                )
            }
            DropdownMenuItem(
                text = {
                    Text(
                        if (activeSession.archived) "移出归档" else "归档当前会话",
                        fontSize = 12.5.sp,
                        color = Everforest.Fg,
                    )
                },
                leadingIcon = {
                    Icon(
                        if (activeSession.archived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                        null,
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(15.dp),
                    )
                },
                onClick = {
                    onDismiss()
                    onToggleArchiveSession()
                },
                modifier = Modifier.testTag("active_session_archive_btn"),
            )
        }
    }
}
