package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.isDesktopPlatform
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.desktop.DesktopConsoleApp
import dev.lework.ui.desktop.ProvideEverforestContextMenu
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Top-level UI router separating Mobile (iOS / Android touch shell) and Desktop (macOS keyboard/mouse shell)
 * into two completely independent presentation systems sharing only [ConsoleStore] & domain renderers.
 */
@Composable
fun ConsoleApp(
    externalStore: ConsoleStore? = null,
    autoBootstrap: Boolean = true,
    openSettingsSignal: Int = 0,
    toggleSidebarSignal: Int = 0,
    toggleTerminalSignal: Int = 0,
    openGlobalSearchSignal: Int = 0,
    openInSessionFindSignal: Int = 0,
    registerGlobalCliSignal: Int = 0,
) {
    val scope = rememberCoroutineScope()
    val store = remember(externalStore) { externalStore ?: ConsoleStore(scope) }
    // Subscribe to transcript-free chrome state so high-frequency streaming deltas never recompose
    // root shells, sidebars, drawers, or headers across hosts.
    val state by store.chromeState.collectAsState()
    val isDesktop = remember { isDesktopPlatform() }

    LaunchedEffect(store, autoBootstrap) {
        if (autoBootstrap) {
            store.bootstrapOrConnect()
        }
    }

    ProvideConsoleTheme(mode = state.themeMode) {
        ProvideEverforestContextMenu {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = Everforest.Bg0,
            ) {
                if (isDesktop) {
                    DesktopConsoleApp(
                        store = store,
                        state = state,
                        openSettingsSignal = openSettingsSignal,
                        toggleSidebarSignal = toggleSidebarSignal,
                        toggleTerminalSignal = toggleTerminalSignal,
                        openGlobalSearchSignal = openGlobalSearchSignal,
                        openInSessionFindSignal = openInSessionFindSignal,
                        registerGlobalCliSignal = registerGlobalCliSignal,
                    )
                } else {
                    MobileConsoleApp(
                        store = store,
                        state = state,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileConsoleApp(
    store: ConsoleStore,
    state: ConsoleUiState,
) {
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val dismissKeyboard = rememberKeyboardDismisser()
    var showModelSheet by remember { mutableStateOf(false) }
    var showWorkspaceSheet by remember { mutableStateOf(false) }
    var showFilesSheet by remember { mutableStateOf(false) }
    var showUsageSheet by remember { mutableStateOf(false) }
    var showAutomationsSheet by remember { mutableStateOf(false) }
    var showNotificationsSheet by remember(state.hub?.id, state.viewerRole) { mutableStateOf(false) }
    var showDiffSheet by remember { mutableStateOf(false) }
    var showGitHubPrSheet by remember { mutableStateOf(false) }
    var showArtifactsSheet by remember { mutableStateOf(false) }
    var renamingSessionId by remember { mutableStateOf<String?>(null) }
    var renamingSessionHostId by remember { mutableStateOf<String?>(null) }
    var movingSessionId by remember { mutableStateOf<String?>(null) }
    var movingSessionHostId by remember { mutableStateOf<String?>(null) }
    var topicEditorRequest by remember { mutableStateOf<TopicEditorRequest?>(null) }
    var assigningTopicTarget by remember { mutableStateOf<Pair<SessionMeta, String?>?>(null) }
    var deletingTopicTarget by remember { mutableStateOf<Pair<TopicSummary, String?>?>(null) }
    var waitingTriageOrigin by remember { mutableStateOf<WaitingTriageOrigin?>(null) }
    val waitingAttentionSnapshot = remember(state, waitingTriageOrigin) {
        resolveWaitingAttentionSnapshot(state, waitingTriageOrigin)
    }
    LaunchedEffect(waitingAttentionSnapshot.returnOrigin) {
        if (waitingTriageOrigin != null && waitingAttentionSnapshot.returnOrigin == null) {
            waitingTriageOrigin = null
        }
    }
    fun openWaitingAttentionItem(item: WaitingAttentionItem) {
        dismissKeyboard()
        val targetHostId = item.hostId.takeIf { it.isNotBlank() }
        if (!item.sessionId.isNullOrBlank()) {
            waitingTriageOrigin = captureWaitingTriageOrigin(state, waitingTriageOrigin)
            store.selectSession(item.sessionId, targetHostId)
        } else {
            if (state.orderedConnectedHosts.size > 1) {
                store.selectAutomationHostScope(targetHostId)
            }
            store.refreshAutomations(hostId = targetHostId)
            showAutomationsSheet = true
        }
    }
    fun returnToWaitingTriageOrigin() {
        val origin = waitingAttentionSnapshot.returnOrigin ?: return
        dismissKeyboard()
        waitingTriageOrigin = null
        if (!origin.sessionId.isNullOrBlank()) {
            store.selectSession(origin.sessionId, origin.hostId)
        } else {
            store.startNewDraftSession(hostId = origin.hostId)
        }
    }
    val activeDraftKey = state.activeDraftKey
    val activeDraftText = state.activeDraftText
    var promptField by remember(activeDraftKey) {
        mutableStateOf(TextFieldValue(text = activeDraftText, selection = TextRange(activeDraftText.length)))
    }
    var cursorSyncRequest by remember(activeDraftKey) { mutableStateOf<Triple<Long, String, Int>?>(null) }

    LaunchedEffect(activeDraftKey, activeDraftText) {
        if (promptField.text != activeDraftText) {
            cursorSyncRequest = null
            promptField = TextFieldValue(
                text = activeDraftText,
                selection = TextRange(activeDraftText.length),
                composition = null,
            )
        }
    }

    LaunchedEffect(cursorSyncRequest) {
        val req = cursorSyncRequest ?: return@LaunchedEffect
        withFrameNanos {}
        if (promptField.text == req.second &&
            (promptField.selection != TextRange(req.third) || promptField.composition != null)
        ) {
            promptField = TextFieldValue(
                text = req.second,
                selection = TextRange(req.third),
                composition = null,
            )
        }
        withFrameNanos {}
        if (cursorSyncRequest?.first == req.first) {
            cursorSyncRequest = null
        }
    }

    // Automatically resign software keyboard & focus whenever the navigation drawer opens or closes
    // (covers both tapping the top-left Menu button AND edge-swipe drawer gestures).
    LaunchedEffect(drawerState.targetValue, drawerState.isOpen) {
        if (drawerState.targetValue == DrawerValue.Open || drawerState.isOpen) {
            dismissKeyboard()
        } else if (drawerState.targetValue == DrawerValue.Closed && !drawerState.isOpen) {
            dismissKeyboard()
        }
    }

    // Automatically resign software keyboard before any modal bottom sheet or pairing dialog appears
    val anyOverlaySheetOpen =
        showModelSheet || showWorkspaceSheet || showFilesSheet || showUsageSheet || showAutomationsSheet ||
            showNotificationsSheet || showDiffSheet || showGitHubPrSheet || showArtifactsSheet || state.pendingDeepLinkPairing != null ||
            state.inspectedSubagent != null || state.activeFilePreview != null ||
            state.appUpdate.showUpdateDialog || state.activeQuickAction != null ||
                state.pluginPanel.homeOpen || state.pluginPanel.receipt != null || movingSessionId != null ||
                state.topicsUi.inspectedTopicId != null || topicEditorRequest != null ||
                assigningTopicTarget != null || deletingTopicTarget != null || state.topicsUi.isDistillOpen
    LaunchedEffect(anyOverlaySheetOpen) {
        if (anyOverlaySheetOpen) {
            dismissKeyboard()
        }
    }

    val mobileGitHubProbePath = state.activeSession?.cwd?.takeIf { it.isNotBlank() }
        ?: state.activeWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
        ?: state.selectedWorkspacePath
    LaunchedEffect(state.connectionStatus, state.effectiveActiveHostId, mobileGitHubProbePath, state.isFamilyMemberRole, state.selectedEngineRequiresWorkspace) {
        if (state.connectionStatus == ConnectionStatus.CONNECTED &&
            mobileGitHubProbePath.isNotBlank() &&
            !state.isFamilyMemberRole &&
            state.selectedEngineRequiresWorkspace
        ) {
            store.probeGitHubPrForWorkspace(mobileGitHubProbePath)
        }
    }

    LaunchedEffect(state.unsentDraftToRestore) {
        val restore = state.unsentDraftToRestore
        if (!restore.isNullOrEmpty()) {
            if (state.activeDraftText.isBlank()) {
                store.updateSessionDraft(restore, updateMentions = false)
            }
            store.consumeRestoredDraft()
        }
    }

    if (!state.hasEnteredWorkspace) {
        AuthEntryView(
            state = state,
            onLaunchOAuth = store::launchOAuthApp,
            onSelectOAuthHost = store::selectOAuthLoginHost,
            onOpenBrowser = store::openOAuthBrowserFallback,
            onManualConnect = store::connectManualEndpoint,
            onRetry = store::bootstrapOrConnect,
            onResetCredentials = store::resetCredentialsAndReconnect,
            onScanQr = store::scanQrAndPair,
            onStartTsnetLogin = store::startMobileTsnetLogin,
            onSearchTsnetPeers = store::searchAndConnectViaTsnet,
            onSelectTsnetHub = store::selectDiscoveredTsnetHub,
            onLogoutTsnet = store::logoutMobileTsnetAccount,
            onSelectPairedHost = store::switchPairedHost,
            onCancelPairAnotherHost = store::cancelPairAnotherHost,
        )
    } else {
        val thumbnailHostKey = remember(
            state.effectiveActiveHostId,
            state.connectionStatus,
            state.activeSession?.cwd,
            state.selectedWorkspacePath,
        ) {
            "${state.effectiveActiveHostId.orEmpty()}|${state.connectionStatus}|${state.activeSession?.cwd.orEmpty()}|${state.selectedWorkspacePath}"
        }
        val markdownImageThumbnailHost = remember(store, thumbnailHostKey) {
            MarkdownImageThumbnailHost(
                hostKey = thumbnailHostKey,
                baseDirectory = null,
                getCached = store::getCachedInlineImageThumbnail,
                loadThumbnail = store::loadInlineImageThumbnail,
            )
        }
        CompositionLocalProvider(
            LocalFileLinkClickHandler provides { rawTarget ->
                dismissKeyboard()
                store.openLinkedFilePreview(rawTarget)
            },
            LocalMarkdownImageThumbnailHost provides markdownImageThumbnailHost,
        ) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(
                    drawerContainerColor = Everforest.BgDim,
                    drawerContentColor = Everforest.Fg,
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    modifier = Modifier.width(316.dp),
                ) {
                    // Avoid recomposing 60+ off-screen drawer rows on every streaming event while closed
                    if (drawerState.isOpen || drawerState.currentValue == DrawerValue.Open || drawerState.targetValue == DrawerValue.Open) {
                        TasksSidebarContent(
                            state = state,
                            mobileAccounts = store.mobileAccounts,
                            onLogoutTsnet = store::logoutMobileTsnetAccount,
                            onNewSession = {
                                store.startNewDraftSession(hostId = store.state.value.sidebarHostFilterId)
                                scope.launch { drawerState.close() }
                            },
                            onNewSessionInWorkspace = { path ->
                                store.startNewDraftInWorkspace(path)
                                scope.launch { drawerState.close() }
                            },
                            onNewSessionInHostWorkspace = { path, hostId ->
                                store.startNewDraftInWorkspace(path, hostId)
                                scope.launch { drawerState.close() }
                            },
                            onOpenPluginHome = {
                                scope.launch { drawerState.close() }
                                store.showPluginHome(true, hostId = store.state.value.sidebarPluginScope().hostId)
                            },
                            onOpenUsage = {
                                store.refreshUsageDashboard()
                                showUsageSheet = true
                                scope.launch { drawerState.close() }
                            },
                            onOpenAutomations = {
                                store.refreshAutomations()
                                showAutomationsSheet = true
                                scope.launch { drawerState.close() }
                            },
                            onOpenNotifications = {
                                store.refreshNotificationConfig()
                                showNotificationsSheet = true
                                scope.launch { drawerState.close() }
                            },
                            onSelectFilter = store::setDrawerEngineFilter,
                            onSelectSession = { sid ->
                                store.selectSession(sid)
                                scope.launch { drawerState.close() }
                            },
                            onSelectSessionOnHost = { sid, hostId ->
                                store.selectSession(sid, hostId)
                                scope.launch { drawerState.close() }
                            },
                            onRefresh = store::refreshHostSessions,
                            onLogout = store::logout,
                            onSwitchHost = { hubId ->
                                scope.launch { drawerState.close() }
                                store.switchPairedHost(hubId)
                            },
                            onSelectHostFilter = store::setSidebarHostFilter,
                            onReconnectHost = store::reconnectHost,
                            onRenameHost = store::renamePairedHost,
                            onPairAnotherHost = {
                                scope.launch { drawerState.close() }
                                store.preparePairAnotherHost()
                            },
                            onDismissSigningReminder = store::dismissSigningExpiryReminder,
                            onSearchQueryChange = { q ->
                                if (isShareLink(q)) dismissKeyboard()
                                store.setDrawerSearchQuery(q, searchContent = true)
                            },
                            onEnsureActiveSessionVisible = store::ensureActiveSessionVisibleInDrawer,
                            onJumpToSearchHit = { sid, seq, hostId, query ->
                                store.jumpToSearchHit(
                                    sessionId = sid,
                                    targetSeq = seq,
                                    highlightQuery = query,
                                    hostId = hostId,
                                )
                                scope.launch { drawerState.close() }
                            },
                            onRetryContentSearch = store::retryDrawerContentSearch,
                            onToggleArchivedView = store::setDrawerShowArchived,
                            onToggleOnlyRunning = store::toggleDrawerOnlyRunning,
                            onToggleOnlyUnread = store::toggleDrawerOnlyUnread,
                            onMarkSessionRead = { sid -> store.markSessionRead(sid) },
                            onMarkSessionReadOnHost = store::markSessionRead,
                            onMarkSessionUnread = { sid -> store.markSessionUnread(sid) },
                            onMarkSessionUnreadOnHost = store::markSessionUnread,
                            onMarkAllSessionsRead = store::markAllSessionsRead,
                            onToggleGroupingMode = store::toggleSidebarGroupingMode,
                            onToggleProjectGroupCollapsed = store::toggleProjectGroupCollapsed,
                            onAddDirectory = {
                                scope.launch { drawerState.close() }
                                store.openAddDirectoryFlow(selectAfterAdd = false)
                            },
                            onRemoveProjectDirectory = store::removeWorkspaceDirectory,
                            onDismissWorkspaceFeedback = store::clearWorkspaceActionFeedback,
                            onTogglePinSession = store::togglePinSession,
                            onTogglePinSessionOnHost = store::togglePinSession,
                            onRequestRenameSession = { sess ->
                                renamingSessionId = sess.id
                                renamingSessionHostId = state.effectiveActiveHostId
                            },
                            onRequestRenameSessionOnHost = { sess, hostId ->
                                renamingSessionId = sess.id
                                renamingSessionHostId = hostId
                            },
                            onRequestMoveSessionWorkspace = { sess ->
                                movingSessionId = sess.id
                                movingSessionHostId = state.effectiveActiveHostId
                            },
                            onRequestMoveSessionWorkspaceOnHost = { sess, hostId ->
                                movingSessionId = sess.id
                                movingSessionHostId = hostId
                            },
                            onRequestForkSessionOnHost = { sess, hostId ->
                                scope.launch { drawerState.close() }
                                store.startForkDraft(sessionId = sess.id, hostId = hostId)
                            },
                            onRegenerateSessionTitle = store::regenerateSessionTitle,
                            onRegenerateSessionTitleOnHost = store::regenerateSessionTitle,
                            onToggleArchiveSession = store::archiveSession,
                            onToggleArchiveSessionOnHost = store::archiveSession,
                            onToggleTopicCollapsed = { tid, hid ->
                                store.topicController.toggleTopicCollapsed(tid, hid)
                            },
                            onInspectTopic = { tid, hid ->
                                scope.launch { drawerState.close() }
                                store.topicController.expandTopic(tid, hid)
                                store.topicController.openTopicInspector(tid, hid)
                            },
                            onNewSessionInTopic = { topic, hid ->
                                scope.launch { drawerState.close() }
                                store.topicController.startNewDraftInTopic(topic, hostId = hid)
                            },
                            onRequestCreateTopicInWorkspace = { wsPath, hid ->
                                scope.launch { drawerState.close() }
                                topicEditorRequest = TopicEditorRequest(
                                    hostId = hid,
                                    initialPrimaryWorkspace = wsPath,
                                )
                            },
                            onRequestPromoteSessionToTopic = { sess, hid ->
                                scope.launch { drawerState.close() }
                                topicEditorRequest = TopicEditorRequest(
                                    hostId = hid,
                                    initialPrimaryWorkspace = sess.worktree?.baseRepoPath
                                        ?: sess.workspaces?.firstOrNull()
                                        ?: sess.cwd,
                                    initialTitle = sess.title,
                                    promoteSessionId = sess.id,
                                )
                            },
                            onRequestAssignSessionTopic = { sess, hid ->
                                scope.launch { drawerState.close() }
                                assigningTopicTarget = sess to hid
                            },
                            onRequestDistillSessionToTopic = { sess, hid ->
                                scope.launch { drawerState.close() }
                                val effectiveTopic = resolveEffectiveTopicForSession(sess, state.topicsForHost(hid))
                                store.topicController.openDistillDialog(
                                    sessionId = sess.id,
                                    hostId = hid,
                                    targetTopicId = effectiveTopic?.id,
                                )
                            },
                            onTogglePinTopic = { topic, hid ->
                                store.topicController.updateTopic(
                                    topicId = topic.id,
                                    pinned = !topic.pinned,
                                    hostId = hid,
                                )
                            },
                            onRequestEditTopic = { topic, hid ->
                                scope.launch { drawerState.close() }
                                val cached = state.topicsUi.inspectedTopic?.takeIf { it.id == topic.id }
                                topicEditorRequest = TopicEditorRequest(
                                    hostId = hid,
                                    editingTopic = cached ?: TopicDetail(
                                        id = topic.id,
                                        title = topic.title,
                                        goal = topic.goal,
                                        primaryWorkspace = topic.primaryWorkspace,
                                        linkedWorkspaces = topic.linkedWorkspaces,
                                        briefPath = topic.briefPath,
                                        status = topic.status,
                                        pinned = topic.pinned,
                                        createdAt = topic.createdAt,
                                        updatedAt = topic.updatedAt,
                                    ),
                                )
                            },
                            onToggleArchiveTopic = { topic, hid ->
                                val nextStatus = if (topic.status == TopicStatus.ARCHIVED) {
                                    TopicStatus.ACTIVE
                                } else {
                                    TopicStatus.ARCHIVED
                                }
                                store.topicController.updateTopic(
                                    topicId = topic.id,
                                    status = nextStatus,
                                    hostId = hid,
                                )
                            },
                            onRequestDeleteTopic = { topic, hid ->
                                scope.launch { drawerState.close() }
                                deletingTopicTarget = topic to hid
                            },
                            onToggleNoiseExpanded = store.topicController::toggleNoiseProjectExpanded,
                            onOpenAppUpdate = {
                                store.openAppUpdateDialog()
                            },
                            onCheckAppUpdate = {
                                store.checkForAppUpdates(manual = true, openDialog = false)
                            },
                            onCheckHubUpdate = {
                                store.checkForHubUpdate(force = true)
                            },
                            onApplyHubUpdate = { mode, forceWhenBusy ->
                                store.applyHubUpdate(mode = mode, forceWhenBusy = forceWhenBusy)
                            },
                            onCancelHubUpdate = {
                                store.cancelHubUpdate()
                            },
                            onToggleHubAutoUpdate = { enabled ->
                                store.configureHubAutoUpdate(enabled = enabled)
                            },
                            onSelectThemeMode = store::setThemeMode,
                            onToggleAutoDetectClipboardShare = store::setAutoDetectClipboardShare,
                            onRefreshBrowser = { store.refreshBrowserProviders(forceRefresh = true) },
                            onSelectBrowser = store::selectBrowserProvider,
                            onUpsertCustomBrowser = store::upsertCustomBrowserProvider,
                            onRemoveCustomBrowser = store::removeCustomBrowserProvider,
                            onClearBrowserFeedback = store::clearBrowserFeedback,
                            isDrawerVisible = drawerState.targetValue == DrawerValue.Open,
                        )
                    } else {
                        Box(modifier = Modifier.fillMaxSize().background(Everforest.BgDim))
                    }
                }
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Everforest.Bg0)
                    .windowInsetsPadding(WindowInsets.safeDrawing),
            ) {
                MinimalTopBar(
                    state = state,
                    onOpenDrawer = {
                        dismissKeyboard()
                        store.refreshHostSessions()
                        scope.launch { drawerState.open() }
                    },
                    onOpenModelSheet = {
                        dismissKeyboard()
                        showModelSheet = true
                    },
                    onOpenDiffSheet = {
                        dismissKeyboard()
                        store.refreshDiffAndCheckpoints()
                        showDiffSheet = true
                    },
                    onOpenGitHubPrSheet = {
                        dismissKeyboard()
                        store.refreshGitHubPrList(autoSelectCurrent = true)
                        showGitHubPrSheet = true
                    },
                    onOpenFilesSheet = {
                        dismissKeyboard()
                        store.browseDirectory()
                        showFilesSheet = true
                    },
                )

                WaitingAttentionStrip(
                    snapshot = waitingAttentionSnapshot,
                    onOpenItem = { openWaitingAttentionItem(it) },
                    onMarkAutomationReviewed = { hostId, runId ->
                        store.markAutomationRunReviewed(runId = runId, hostId = hostId)
                    },
                    onReturnToOrigin = { returnToWaitingTriageOrigin() },
                    onDismissReturnOrigin = { waitingTriageOrigin = null },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                    desktopShortcutHint = null,
                )

                val topActiveSess = state.activeSession?.takeIf { it.id == state.activeSessionId }
                if (topActiveSess != null) {
                    ActiveSessionTitleStrip(
                        session = topActiveSess,
                        activeHostDisplayName = if (state.isMultiHostActive) state.activeHostDisplayName else null,
                        artifactCount = state.activeSessionArtifacts.size,
                        onFork = if (
                            state.connectionStatus == ConnectionStatus.CONNECTED &&
                            state.canForkSession(topActiveSess, state.effectiveActiveHostId)
                        ) {
                            {
                                dismissKeyboard()
                                store.startForkDraft(
                                    sessionId = topActiveSess.id,
                                    hostId = state.effectiveActiveHostId,
                                )
                            }
                        } else {
                            null
                        },
                        onShare = rememberShareAction(store, state)?.let { share -> { dismissKeyboard(); share() } },
                        onOpenArtifacts = {
                            dismissKeyboard()
                            store.refreshSessionArtifacts()
                            showArtifactsSheet = true
                        },
                        onRename = {
                            dismissKeyboard()
                            renamingSessionId = topActiveSess.id
                            renamingSessionHostId = state.effectiveActiveHostId
                        },
                        onToggleArchive = {
                            dismissKeyboard()
                            store.archiveSession(topActiveSess.id, !topActiveSess.archived)
                        },
                    )
                    val activeTopic = if (state.activeHubSupportsTopics) state.activeSessionTopic else null
                    if (activeTopic != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TopicHeaderStatusPill(
                                topic = activeTopic,
                                active = state.topicsUi.inspectedTopicId == activeTopic.id,
                                onClick = {
                                    dismissKeyboard()
                                    store.topicController.openTopicInspector(activeTopic.id, state.effectiveActiveHostId)
                                },
                            )
                        }
                    }
                    ArtifactsQuickBar(
                        state = state,
                        onOpenArtifacts = { artId ->
                            dismissKeyboard()
                            store.refreshSessionArtifacts()
                            if (artId != null) store.openArtifact(artId)
                            showArtifactsSheet = true
                        },
                    )
                }

                if (state.connectionStatus == ConnectionStatus.RECONNECTING) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.35f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 2.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                color = Everforest.BoldGold,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = "正在重新连接主机并同步最新消息…",
                                fontSize = 12.sp,
                                color = Everforest.BoldGold,
                            )
                        }
                    }
                }

                if (state.appUpdate.showMinimizedProgress) {
                    MinimizedAppUpdateBar(
                        updateState = state.appUpdate,
                        onExpand = {
                            dismissKeyboard()
                            store.openAppUpdateDialog()
                        },
                        onDismiss = store::dismissMinimizedAppUpdateBar,
                        floating = false,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                    )
                }

                val activeSubagents = topActiveSess?.subagents.orEmpty()
                if (topActiveSess != null && activeSubagents.isNotEmpty()) {
                    SubagentStatusStrip(
                        sessionId = topActiveSess.id,
                        subagents = activeSubagents,
                        onSelectSubagent = { sub ->
                            dismissKeyboard()
                            store.openSubagentInspector(sub)
                        },
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                    )
                }

                MobileActiveConversationSection(
                    store = store,
                    state = state,
                    activeSubagents = activeSubagents,
                    dismissKeyboard = dismissKeyboard,
                    onOpenModelSheet = { showModelSheet = true },
                    onOpenDiffSheet = {
                        store.refreshDiffAndCheckpoints()
                        showDiffSheet = true
                    },
                    onOpenFilesSheet = {
                        store.browseDirectory()
                        showFilesSheet = true
                    },
                    onOpenArtifactsSheet = {
                        store.refreshSessionArtifacts()
                        showArtifactsSheet = true
                    },
                    onOpenUsageSheet = {
                        store.refreshUsageDashboard()
                        showUsageSheet = true
                    },
                    onOpenAutomationsSheet = {
                        store.refreshAutomations()
                        showAutomationsSheet = true
                    },
                    onOpenSearchInDrawer = { q ->
                        store.setDrawerSearchQuery(q, searchContent = true)
                        scope.launch { drawerState.open() }
                    },
                    onPrefillStarter = { starter ->
                        promptField = TextFieldValue(starter, TextRange(starter.length))
                        store.updateSessionDraft(starter, starter.length, updateMentions = false)
                    },
                    modifier = Modifier.weight(1f),
                )

                        if (!state.promptNoticeText.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = Everforest.BoldGold.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 2.dp)
                                    .testTag("prompt_notice_banner"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = Everforest.BoldGold,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    SelectionContainer(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = state.promptNoticeText.orEmpty(),
                                            fontSize = 12.5.sp,
                                            lineHeight = 17.sp,
                                            color = Everforest.Fg,
                                        )
                                    }
                                    val actionLabel = state.promptNoticeActionLabel
                                    if (!actionLabel.isNullOrBlank()) {
                                        Text(
                                            text = actionLabel,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Everforest.Green,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .clickable { store.triggerPromptNoticeAction() }
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                                .testTag("prompt_notice_action_btn"),
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "关闭提示",
                                        tint = Everforest.CommentGrey,
                                        modifier = Modifier
                                            .size(16.dp)
                                            .clickable { store.dismissPromptNotice() }
                                            .testTag("prompt_notice_dismiss_btn"),
                                    )
                                }
                            }
                        }

                val recoveryBanner = state.turnRecoveryBanner
                if (recoveryBanner != null) {
                    NetworkErrorRecoveryBanner(
                        banner = recoveryBanner,
                        connectionStatus = state.connectionStatus,
                        isRetrying = state.retryingTurn,
                        onRetry = {
                            dismissKeyboard()
                            store.retryLastTurn()
                        },
                        onDismiss = store::dismissTurnRecoveryBanner,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    )
                } else if (!state.promptErrorText.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Everforest.Red.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = Everforest.Red,
                                modifier = Modifier.size(16.dp),
                            )
                            SelectionContainer(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = state.promptErrorText.orEmpty(),
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                    color = Everforest.Fg,
                                )
                            }
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "关闭提示",
                                tint = Everforest.CommentGrey,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { store.dismissPromptError() },
                            )
                        }
                    }
                }

                val runMobileLocalSlash: (LocalSlashAction) -> Unit = { localAct ->
                    executeLocalSlashAction(
                        action = localAct,
                        state = state,
                        onNewSession = store::startNewDraftSession,
                        onOpenModelPicker = { showModelSheet = true },
                        onOpenDiff = {
                            store.refreshDiffAndCheckpoints()
                            showDiffSheet = true
                        },
                        onOpenFiles = {
                            store.browseDirectory()
                            showFilesSheet = true
                        },
                        onOpenArtifacts = {
                            store.refreshSessionArtifacts()
                            showArtifactsSheet = true
                        },
                        onOpenUsage = {
                            store.refreshUsageDashboard()
                            showUsageSheet = true
                        },
                        onOpenAutomations = {
                            store.refreshAutomations()
                            showAutomationsSheet = true
                        },
                        onOpenSearch = { q ->
                            store.setDrawerSearchQuery(q)
                            scope.launch { drawerState.open() }
                        },
                        onRenameSession = { title ->
                            val sid = state.activeSessionId
                            if (sid != null) {
                                if (!title.isNullOrBlank()) {
                                    store.renameSession(sid, title)
                                    store.showPromptNotice("已将当前会话重命名为「$title」")
                                } else {
                                    renamingSessionId = sid
                                    renamingSessionHostId = state.effectiveActiveHostId
                                }
                            }
                        },
                        onCompactSession = store::compactActiveSession,
                        onForkSession = { arg -> store.startForkDraft(initialPromptText = arg) },
                        onSelectMode = store::selectMode,
                        onSelectEffort = store::selectEffort,
                        onShowNotice = store::showPromptNotice,
                    )
                }

                val mobileLastTurnCancelled by remember(store) {
                    store.activeTranscript.map { it.endsWithCancelledTurn }.distinctUntilChanged()
                }.collectAsState(initial = false)
                ClaudeStyleComposer(
                    state = state,
                    lastTurnCancelled = mobileLastTurnCancelled,
                    value = promptField,
                    onValueChange = { nextField ->
                        val syncReq = cursorSyncRequest
                        if (syncReq != null &&
                            nextField.text == syncReq.second &&
                            nextField.composition == null &&
                            nextField.selection != TextRange(syncReq.third)
                        ) {
                            // Guard against iOS UIKit IME unmarkText() snapping caret back to pre-mention index
                            promptField = TextFieldValue(
                                text = syncReq.second,
                                selection = TextRange(syncReq.third),
                                composition = null,
                            )
                            cursorSyncRequest = null
                        } else {
                            if (syncReq != null && nextField.text != syncReq.second) {
                                cursorSyncRequest = null
                            }
                            promptField = nextField
                            store.updateSessionDraft(
                                nextField.text,
                                nextField.selection.end,
                                expectedDraftKey = activeDraftKey,
                            )
                        }
                    },
                    onOpenWorkspaceSheet = {
                        dismissKeyboard()
                        showWorkspaceSheet = true
                    },
                    onSwitchDraftTargetHost = store::switchDraftTargetHost,
                    onSelectMode = store::selectMode,
                    onRestartWithMode = store::restartCodexTurn,
                    onCycleEffort = {
                        val efforts = state.availableEfforts
                        val idx = efforts.indexOf(state.selectedEffort)
                        val next = efforts.getOrElse((idx + 1) % efforts.size) { ReasoningEffort.MEDIUM }
                        store.selectEffort(next)
                    },
                    onSend = {
                        dismissKeyboard()
                        val msg = promptField.text
                        cursorSyncRequest = null
                        val localAct = if (!state.composerHasAttachments) {
                            parseLocalSlashAction(msg, state)
                        } else {
                            null
                        }
                        if (localAct != null) {
                            promptField = TextFieldValue("")
                            store.updateSessionDraft("", 0, updateMentions = false)
                            store.dismissMentionSuggestions()
                            runMobileLocalSlash(localAct)
                        } else {
                            promptField = TextFieldValue("")
                            store.dismissMentionSuggestions()
                            store.sendPrompt(msg)
                        }
                    },
                    onCancel = store::cancelActiveTurn,
                    onClearQueuedPrompts = store::clearQueuedPrompts,
                    onSendFirstQueuedNow = { store.sendQueuedPromptNow(0) },
                    onPickImage = {
                        dismissKeyboard()
                        store.pickAndAttachImage()
                    },
                    onPickFiles = {
                        dismissKeyboard()
                        store.pickAndAttachFiles()
                    },
                    onCaptureCamera = {
                        dismissKeyboard()
                        store.captureAndAttachImage()
                    },
                    onPasteClipboardImages = { notifyWhenEmpty ->
                        if (notifyWhenEmpty) dismissKeyboard()
                        store.pasteImagesFromClipboard(notifyWhenEmpty = notifyWhenEmpty)
                    },
                    onRemoveImage = store::removeAttachedImage,
                    onRemoveFile = store::removeAttachedFile,
                    onToggleTurnGrant = store::toggleTurnGrant,
                    onUpdateTurnGrantSelections = store::setTurnGrantSelections,
                    onOpenForkParent = {
                        dismissKeyboard()
                        state.activeDraftForkOrigin?.let { origin ->
                            store.selectSession(origin.parentSessionId, origin.parentHostId)
                        }
                    },
                    onClearForkOrigin = store::clearDraftForkOrigin,
                    onToggleForkStrategy = store::setDraftForkStrategy,
                    onPreviewForkMemory = {
                        dismissKeyboard()
                        store.openDraftForkMemoryPreview()
                    },
                    onSelectDraftTopicIntent = store.topicController::setDraftTopicIntent,
                    onToggleDraftTopicIncludeContext = store.topicController::setDraftTopicIncludeContext,
                    onOpenDraftTopicInspector = {
                        dismissKeyboard()
                        state.activeDraftTopicBinding?.let { b ->
                            store.topicController.openTopicInspector(b.topicId, b.hostId)
                        }
                    },
                    onClearDraftTopicBinding = store.topicController::clearDraftTopicBinding,
                    onOpenPendingTopicSyncInspector = {
                        dismissKeyboard()
                        state.activePendingTopicSync?.let { sync ->
                            store.topicController.openTopicInspector(sync.topicId, sync.hostId)
                        }
                    },
                    onClearPendingTopicSync = {
                        state.activePendingTopicSync?.let { sync ->
                            store.topicController.clearPendingTopicSync(
                                topicId = sync.topicId,
                                sessionId = sync.sessionId,
                                hostId = sync.hostId,
                            )
                        }
                    },
                    onSelectMentionFile = { relPath ->
                        val (nextText, nextCursor) = replaceMentionAtCursor(
                            text = promptField.text,
                            relativeFilePath = relPath,
                            cursorIndex = promptField.selection.end,
                        )
                        promptField = TextFieldValue(
                            text = nextText,
                            selection = TextRange(nextCursor),
                            composition = null,
                        )
                        cursorSyncRequest = Triple((cursorSyncRequest?.first ?: 0L) + 1L, nextText, nextCursor)
                        store.updateSessionDraft(nextText, nextCursor, updateMentions = false)
                        store.dismissMentionSuggestions()
                    },
                    onInsertAtMention = {
                        if (state.mentionQuery != null) {
                            val cleaned = if (promptField.text.endsWith("@")) {
                                promptField.text.dropLast(1).trimEnd(' ')
                            } else {
                                promptField.text
                            }
                            promptField = TextFieldValue(
                                text = cleaned,
                                selection = TextRange(cleaned.length),
                                composition = null,
                            )
                            cursorSyncRequest = Triple((cursorSyncRequest?.first ?: 0L) + 1L, cleaned, cleaned.length)
                            store.updateSessionDraft(cleaned, cleaned.length, updateMentions = false)
                            store.dismissMentionSuggestions()
                        } else {
                            val (nextText, nextCursor) = insertAtTriggerAtCursor(
                                text = promptField.text,
                                cursorIndex = promptField.selection.end,
                            )
                            promptField = TextFieldValue(
                                text = nextText,
                                selection = TextRange(nextCursor),
                                composition = null,
                            )
                            cursorSyncRequest = Triple((cursorSyncRequest?.first ?: 0L) + 1L, nextText, nextCursor)
                            store.updateSessionDraft(nextText, nextCursor)
                        }
                    },
                    onDismissMention = store::dismissMentionSuggestions,
                    onSelectSlashCommand = { cmd ->
                        val cur = promptField.text
                        val isTypingCommand = extractSlashCommandQuery(cur) != null
                        if (cmd.executeImmediatelyOnSelect) {
                            val localAct = parseLocalSlashAction("/${cmd.name}", state)
                            if (localAct != null) {
                                dismissKeyboard()
                                if (isTypingCommand) {
                                    promptField = TextFieldValue("")
                                    store.updateSessionDraft("", 0, updateMentions = false)
                                }
                                store.dismissMentionSuggestions()
                                runMobileLocalSlash(localAct)
                            }
                        } else if (!cmd.isLocal || isTypingCommand || cur.isBlank()) {
                            val nextText = if (isTypingCommand || cur.isBlank()) {
                                "/${cmd.name} "
                            } else {
                                "/${cmd.name} ${cur.trimStart()}"
                            }
                            promptField = TextFieldValue(
                                text = nextText,
                                selection = TextRange(nextText.length),
                                composition = null,
                            )
                            cursorSyncRequest = Triple((cursorSyncRequest?.first ?: 0L) + 1L, nextText, nextText.length)
                            store.updateSessionDraft(nextText, nextText.length, updateMentions = false)
                            store.dismissMentionSuggestions()
                        }
                    },
                )
            }
        }

        if (showModelSheet) {
            ModalBottomSheet(
                onDismissRequest = { showModelSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                EngineModelPickerSheet(
                    state = state,
                    onSelectEngineAndModel = { engId, modelSpec, effort ->
                        store.selectEngineAndModel(engId, modelSpec, effort)
                    },
                    onDone = { showModelSheet = false },
                )
            }
        }

        if (showWorkspaceSheet) {
            ModalBottomSheet(
                onDismissRequest = { showWorkspaceSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                WorkspacePickerSheet(
                    state = state,
                    onSelectPrimary = { path ->
                        store.selectWorkspace(path)
                        if (state.selectedExtraWorkspaces.isEmpty() && !state.draftUseWorktree) {
                            showWorkspaceSheet = false
                        }
                    },
                    onToggleExtra = store::toggleExtraWorkspace,
                    onToggleUseWorktree = store::setDraftUseWorktree,
                    onChangeWorktreeBranch = store::setDraftWorktreeBranch,
                    onBrowseWorkspaceFiles = { path ->
                        store.switchBrowseWorkspace(path)
                        showWorkspaceSheet = false
                        showFilesSheet = true
                    },
                    onStartNewInWorkspace = { path ->
                        store.startNewDraftInWorkspace(path)
                        showWorkspaceSheet = false
                    },
                    onAddDirectory = if (!state.isFamilyMemberRole) {
                        {
                            showWorkspaceSheet = false
                            store.openAddDirectoryFlow(selectAfterAdd = state.activeSessionId == null)
                        }
                    } else {
                        null
                    },
                    onRemoveWorkspace = if (!state.isFamilyMemberRole) {
                        { ws -> store.removeWorkspaceDirectory(ws.path) }
                    } else {
                        null
                    },
                    onMoveActiveSessionWorkspace = state.activeSession
                        ?.takeIf { state.canMoveActiveSessionWorkspace && it.worktree == null }
                        ?.let { sess ->
                            {
                                showWorkspaceSheet = false
                                movingSessionId = sess.id
                                movingSessionHostId = state.effectiveActiveHostId
                            }
                        },
                    onDismissWorkspaceFeedback = store::clearWorkspaceActionFeedback,
                    onDone = { showWorkspaceSheet = false },
                )
            }
        }

        if (state.hostDirBrowserOpen) {
            ModalBottomSheet(
                onDismissRequest = store::closeHostDirectoryBrowser,
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                HostDirectoryBrowserContent(
                    state = state,
                    onNavigateToPath = { target -> store.browseHostDirectories(target) },
                    onNavigateUp = {
                        state.hostDirBrowserParentPath?.let { parent ->
                            store.browseHostDirectories(parent)
                        }
                    },
                    onConfirmAddPath = { target ->
                        store.addWorkspaceDirectory(
                            path = target,
                            selectAfterAdd = state.hostDirBrowserSelectAfterAdd,
                        )
                    },
                    onDismiss = store::closeHostDirectoryBrowser,
                )
            }
        }

        if (showFilesSheet) {
            ModalBottomSheet(
                onDismissRequest = { showFilesSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                WorkspaceFileTreeSheet(
                    state = state,
                    onNavigateUp = store::navigateUpDirectory,
                    onOpenEntry = store::openEntry,
                    onCloseFile = store::closeOpenedFile,
                    onSelectActiveWorkspaceTab = store::switchBrowseWorkspace,
                    onSwitchWorkspace = {
                        showFilesSheet = false
                        showWorkspaceSheet = true
                    },
                    onCreateDirectory = if (state.canCreateWorkspaceSubdirectory) {
                        { parent, name, onDone ->
                            store.createWorkspaceSubdirectory(parent, name, onDone)
                        }
                    } else {
                        null
                    },
                    onRetryFs = store::retryLastFsOperation,
                )
            }
        }

        if (showUsageSheet) {
            ModalBottomSheet(
                onDismissRequest = { showUsageSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                UsageDashboardSheet(
                    state = state,
                    onSelectDays = { days -> store.refreshUsageDashboard(days = days) },
                    onRefresh = { store.refreshUsageDashboard(forceRefresh = true) },
                    onSelectHostScope = store::selectUsageHostScope,
                )
            }
        }

        if (showAutomationsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showAutomationsSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                AutomationsSheet(
                    state = state,
                    onSelectHostScope = store::selectAutomationHostScope,
                    onRefresh = { hostId -> store.refreshAutomations(hostId = hostId) },
                    onUpsertAutomation = { hostId, input, onDone ->
                        store.upsertAutomation(input = input, hostId = hostId, onSuccess = onDone)
                    },
                    onMigrateAutomation = { srcHostId, srcId, dstHostId, input, delSrc, onDone ->
                        store.migrateAutomationToHost(
                            sourceHostId = srcHostId,
                            sourceAutomationId = srcId,
                            targetHostId = dstHostId,
                            input = input,
                            deleteSourceAfterSuccess = delSrc,
                            onSuccess = onDone,
                        )
                    },
                    onDeleteAutomation = { hostId, id -> store.deleteAutomation(id, hostId = hostId) },
                    onToggleAutomation = { hostId, id, enabled -> store.toggleAutomation(id, enabled, hostId = hostId) },
                    onRunNow = { hostId, id -> store.runAutomationNow(id, hostId = hostId) },
                    onCancelRun = { hostId, runId -> store.cancelAutomationRun(runId, hostId = hostId) },
                    onMarkRunReviewed = { hostId, runId, all ->
                        store.markAutomationRunReviewed(runId = runId, all = all, hostId = hostId)
                    },
                    onOpenRunSession = { hostId, sid ->
                        showAutomationsSheet = false
                        store.selectSession(sid, hostId = hostId)
                    },
                    onClearError = store::clearAutomationError,
                )
            }
        }

        if (showNotificationsSheet) {
            ModalBottomSheet(
                onDismissRequest = {
                    store.clearNotificationFeedback()
                    showNotificationsSheet = false
                },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                NotificationSettingsSheet(
                    state = state.notificationCenter,
                    hostDisplayName = state.activeHostDisplayName,
                    isConnected = state.connectionStatus == ConnectionStatus.CONNECTED,
                    onRefresh = store::refreshNotificationConfig,
                    onSetLocalEnabled = store::setLocalNotificationsEnabled,
                    onSetNotifyFocusedOther = store::setNotifyWhenFocusedOtherSession,
                    onRequestLocalPermission = store::requestLocalNotificationAccess,
                    onTestLocalNotification = store::sendLocalNotificationTest,
                    onUpdateHubSettings = store::updateHubNotificationSettings,
                    onUpsertChannel = store::upsertHubNotificationChannel,
                    onRemoveChannel = store::removeHubNotificationChannel,
                    onTestHubNotification = store::testHubNotification,
                    onClearFeedback = store::clearNotificationFeedback,
                    onDismiss = { showNotificationsSheet = false },
                )
            }
        }

        if (showDiffSheet) {
            ModalBottomSheet(
                onDismissRequest = { showDiffSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                DiffAndCheckpointsSheet(
                    state = state,
                    onSelectWorkspace = store::switchDiffWorkspace,
                    onRefresh = { store.refreshDiffAndCheckpoints() },
                    onOpenFileDiff = store::openGitDiff,
                    onCloseDiff = store::closeGitDiff,
                    onCreateCheckpoint = store::createManualCheckpoint,
                    onRestoreCheckpoint = store::restoreCheckpoint,
                    onStageFiles = store::stageGitFiles,
                    onUnstageFiles = store::unstageGitFiles,
                    onDiscardFile = store::discardGitFile,
                    onCommitChanges = store::commitGitChanges,
                    onPushBranch = store::pushGitBranch,
                    onCreatePullRequest = store::createPullRequest,
                    onApplyWorktree = store::applyActiveWorktreeToBase,
                    onAddReviewComment = store::addDiffReviewComment,
                    onUpdateReviewComment = store::updateDiffReviewComment,
                    onRemoveReviewComment = store::removeDiffReviewComment,
                    onClearReviewComments = store::clearDiffReviewComments,
                    onSendReviewComments = {
                        if (store.submitDiffReviewComments(sendImmediately = true)) {
                            val nextDraft = store.state.value.activeDraftText
                            if (nextDraft.isNotEmpty()) {
                                promptField = TextFieldValue(nextDraft, TextRange(nextDraft.length))
                            }
                            showDiffSheet = false
                        }
                    },
                    onFillReviewComments = {
                        if (store.submitDiffReviewComments(sendImmediately = false)) {
                            val nextDraft = store.state.value.activeDraftText
                            promptField = TextFieldValue(nextDraft, TextRange(nextDraft.length))
                            showDiffSheet = false
                        }
                    },
                    onDismissGitError = store::clearGitFeedback,
                    onOpenPullRequests = if (state.githubPr.isGitHubReady) {
                        {
                            showDiffSheet = false
                            store.refreshGitHubPrList(autoSelectCurrent = true)
                            showGitHubPrSheet = true
                        }
                    } else {
                        null
                    },
                )
            }
        }

        if (showGitHubPrSheet) {
            ModalBottomSheet(
                onDismissRequest = { showGitHubPrSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                GitHubPrSheet(
                    state = state,
                    onRefreshList = { store.refreshGitHubPrList() },
                    onSelectStateFilter = store::setGitHubPrStateFilter,
                    onSelectPr = { num -> store.selectGitHubPr(num) },
                    onBackToList = store::backToGitHubPrList,
                    onSelectSubTab = store::setGitHubPrSubTab,
                    onOpenPrDiff = store::openGitHubPrDiff,
                    onLoadCheckLog = store::loadGitHubCheckLog,
                    onCloseCheckLog = store::closeGitHubCheckLog,
                    onRerunFailed = store::rerunGitHubFailedJobs,
                    onSendCiFailureToAgent = { check, log, sendNow ->
                        if (store.sendCiFailureToAgent(check, log, sendNow)) {
                            val nextDraft = store.state.value.activeDraftText
                            if (nextDraft.isNotEmpty()) {
                                promptField = TextFieldValue(nextDraft, TextRange(nextDraft.length))
                            }
                            showGitHubPrSheet = false
                        }
                    },
                    onSubmitReview = store::submitGitHubPrReview,
                    onReplyThread = store::replyGitHubReviewThread,
                    onToggleThreadResolved = store::toggleGitHubReviewThreadResolved,
                    onSendThreadsToAgent = { threads, sendNow ->
                        if (store.sendGitHubReviewThreadsToAgent(threads, sendNow)) {
                            val nextDraft = store.state.value.activeDraftText
                            if (nextDraft.isNotEmpty()) {
                                promptField = TextFieldValue(nextDraft, TextRange(nextDraft.length))
                            }
                            showGitHubPrSheet = false
                        }
                    },
                    onMergePr = store::mergeGitHubPr,
                    onAddPrDraftComment = store::addPrDraftReviewComment,
                    onUpdatePrDraftComment = store::updatePrDraftReviewComment,
                    onRemovePrDraftComment = store::removePrDraftReviewComment,
                    onClearPrDraftComments = store::clearPrDraftReviewComments,
                    onSendPrDraftCommentsToAgent = { sendNow ->
                        if (store.sendPrDraftReviewCommentsToAgent(sendNow)) {
                            val nextDraft = store.state.value.activeDraftText
                            if (nextDraft.isNotEmpty()) {
                                promptField = TextFieldValue(nextDraft, TextRange(nextDraft.length))
                            }
                            showGitHubPrSheet = false
                        }
                    },
                    onDismissFeedback = store::clearGitHubPrFeedback,
                )
            }
        }

        if (showArtifactsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showArtifactsSheet = false },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                ArtifactsInspectorSheet(
                    state = state,
                    onRefresh = { store.refreshSessionArtifacts() },
                    onOpenArtifact = store::openArtifact,
                    onCloseArtifact = store::closeOpenedArtifact,
                    onApprovePlan = { title ->
                        store.approveAndExecutePlan(title)
                        showArtifactsSheet = false
                    },
                    onRevisePlan = { title ->
                        val prefix = "关于方案《$title》，请调整以下部分："
                        promptField = TextFieldValue(prefix, TextRange(prefix.length))
                        store.updateSessionDraft(prefix, prefix.length, updateMentions = false)
                        showArtifactsSheet = false
                    },
                )
            }
        }

        if (state.topicsUi.inspectedTopicId != null) {
            ModalBottomSheet(
                onDismissRequest = store.topicController::closeTopicInspector,
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                TopicInspectorSheet(
                    topicsUi = state.topicsUi,
                    activeSession = state.activeSession,
                    onRefresh = { store.topicController.refreshInspectedTopic() },
                    onNewSessionInTopic = { topic, intent ->
                        store.topicController.closeTopicInspector()
                        store.topicController.startNewDraftInTopic(
                            topic = topic,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                            intent = intent,
                        )
                    },
                    onOpenSession = { sid ->
                        store.topicController.closeTopicInspector()
                        store.selectSession(sid, state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onUnbindSession = { sid ->
                        store.topicController.bindSessionToTopic(
                            sessionId = sid,
                            topicId = null,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                        )
                    },
                    onOpenDistillSession = { sid, tid ->
                        store.topicController.openDistillDialog(
                            sessionId = sid,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                            targetTopicId = tid,
                        )
                    },
                    onSyncToActiveSession = { tid, sid ->
                        store.topicController.syncTopicToSession(
                            topicId = tid,
                            sessionId = sid,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                        )
                        store.topicController.closeTopicInspector()
                    },
                    onOpenBriefFile = { path ->
                        store.openLinkedFilePreview(rawTarget = path, baseDirectory = null)
                    },
                    onEditTopic = { detail ->
                        topicEditorRequest = TopicEditorRequest(
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                            editingTopic = detail,
                        )
                    },
                    onTogglePin = { detail ->
                        store.topicController.updateTopic(
                            topicId = detail.id,
                            pinned = !detail.pinned,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                        )
                    },
                    onToggleArchive = { detail ->
                        store.topicController.updateTopic(
                            topicId = detail.id,
                            status = if (detail.status == TopicStatus.ARCHIVED) TopicStatus.ACTIVE else TopicStatus.ARCHIVED,
                            hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                        )
                    },
                    onRequestDeleteTopic = { detail ->
                        deletingTopicTarget = detail.toTopicSummary() to (state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onUpsertItem = { tid, input ->
                        store.topicController.upsertItem(tid, input, state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onDeleteItem = { tid, iid ->
                        store.topicController.deleteItem(tid, iid, state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onUpsertDecision = { tid, input ->
                        store.topicController.upsertDecision(tid, input, state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onDeleteDecision = { tid, did ->
                        store.topicController.deleteDecision(tid, did, state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                    },
                    onDismissFeedback = store.topicController::clearFeedback,
                    showHeaderTitle = true,
                    modifier = Modifier.heightIn(max = 620.dp),
                )
            }
        }

        val mobileTopicEditor = topicEditorRequest
        if (mobileTopicEditor != null) {
            ModalBottomSheet(
                onDismissRequest = { topicEditorRequest = null },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                TopicEditorDialogContent(
                    request = mobileTopicEditor,
                    discoveredBriefs = state.topicsUi.discoveredBriefs,
                    discoveringBriefs = state.topicsUi.discoveringBriefs,
                    busy = state.topicsUi.busy,
                    onDiscoverBriefs = { ws -> store.topicController.discoverBriefs(ws, mobileTopicEditor.hostId) },
                    onConfirmCreate = { title, ws, goal, brief, linked ->
                        store.topicController.createTopic(
                            title = title,
                            primaryWorkspace = ws,
                            goal = goal,
                            briefPath = brief,
                            linkedWorkspaces = linked.takeIf { it.isNotEmpty() },
                            bindSessionId = mobileTopicEditor.promoteSessionId,
                            hostId = mobileTopicEditor.hostId,
                            onCreated = { topicEditorRequest = null },
                        )
                    },
                    onConfirmUpdate = { tid, title, goal, brief, clearBrief, linked ->
                        store.topicController.updateTopic(
                            topicId = tid,
                            title = title,
                            goal = goal,
                            briefPath = brief,
                            clearBriefPath = clearBrief.takeIf { it },
                            linkedWorkspaces = linked,
                            hostId = mobileTopicEditor.hostId,
                            onUpdated = { topicEditorRequest = null },
                        )
                    },
                    onDismiss = { topicEditorRequest = null },
                )
            }
        }

        val mobileAssignTarget = assigningTopicTarget
        if (mobileAssignTarget != null) {
            val (sess, hostId) = mobileAssignTarget
            ModalBottomSheet(
                onDismissRequest = { assigningTopicTarget = null },
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                AssignSessionTopicDialogContent(
                    session = sess,
                    topics = state.topicsForHost(hostId),
                    busy = state.topicsUi.busy,
                    onBind = { tid, role, clearRole ->
                        store.topicController.bindSessionToTopic(
                            sessionId = sess.id,
                            topicId = tid,
                            role = role,
                            clearRole = clearRole,
                            hostId = hostId,
                            onDone = { assigningTopicTarget = null },
                        )
                    },
                    onCreateNewFromSession = {
                        assigningTopicTarget = null
                        topicEditorRequest = TopicEditorRequest(
                            hostId = hostId,
                            initialPrimaryWorkspace = sess.worktree?.baseRepoPath
                                ?: sess.workspaces?.firstOrNull()
                                ?: sess.cwd,
                            initialTitle = sess.title,
                            promoteSessionId = sess.id,
                        )
                    },
                    onDismiss = { assigningTopicTarget = null },
                )
            }
        }

        if (state.topicsUi.isDistillOpen) {
            val distillHostId = state.topicsUi.distillHostId ?: state.effectiveActiveHostId
            val distillSid = state.topicsUi.distillSessionId
            val distillSess = distillSid?.let { sid ->
                distillHostId?.let { hid -> state.connectedHosts[hid]?.sessions?.firstOrNull { it.id == sid } }
                    ?: state.sessions.firstOrNull { it.id == sid }
            }
            val alreadyBound = distillSess?.topicId != null && distillSess.topicId == state.topicsUi.distillTargetTopicId
            ModalBottomSheet(
                onDismissRequest = store.topicController::closeDistillDialog,
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                DistillToTopicDialogContent(
                    topicsUi = state.topicsUi,
                    topics = state.topicsForHost(distillHostId),
                    sessionIsBoundToTarget = alreadyBound,
                    onSelectTopic = store.topicController::selectDistillTargetTopic,
                    onApply = { tid, decs, items, alsoBind ->
                        store.topicController.applyDistilledUpdates(
                            topicId = tid,
                            decisions = decs,
                            items = items,
                            alsoBindSession = alsoBind,
                            onApplied = {
                                store.topicController.openTopicInspector(tid, distillHostId)
                            },
                        )
                    },
                    onDismiss = store.topicController::closeDistillDialog,
                )
            }
        }

        val mobileDeleteTarget = deletingTopicTarget
        if (mobileDeleteTarget != null) {
            val (topic, hostId) = mobileDeleteTarget
            DeleteTopicConfirmDialog(
                topicTitle = topic.title,
                onConfirm = {
                    deletingTopicTarget = null
                    store.topicController.deleteTopic(topic.id, hostId)
                },
                onDismiss = { deletingTopicTarget = null },
            )
        }

        val inspectedSub = state.inspectedSubagent
        if (inspectedSub != null) {
            SubagentInspectorDialog(
                subagent = inspectedSub,
                transcript = state.inspectedSubagentTranscript,
                loading = state.inspectedSubagentLoading,
                error = state.inspectedSubagentError,
                onRefresh = store::refreshInspectedSubagent,
                onClose = store::closeSubagentInspector,
            )
        }

        val activePreview = state.activeFilePreview
        if (activePreview != null) {
            ModalBottomSheet(
                onDismissRequest = store::closeFilePreview,
                containerColor = Everforest.Bg1,
                contentColor = Everforest.Fg,
            ) {
                FileLinkPreviewContent(
                    entry = activePreview,
                    canNavigateBack = state.canNavigateBackFilePreview,
                    showCloseButton = false,
                    onNavigateBack = store::navigateBackFilePreview,
                    onOpenNestedLink = { rawTarget, baseDir ->
                        store.openLinkedFilePreview(
                            rawTarget = rawTarget,
                            baseDirectory = baseDir,
                            pushToStack = true,
                        )
                    },
                    onClose = store::closeFilePreview,
                )
            }
        }

        if (state.appUpdate.showUpdateDialog) {
            AppUpdateDialog(
                updateState = state.appUpdate,
                onCheckAgain = { store.checkForAppUpdates(manual = true, openDialog = true) },
                onStartUpdate = store::startAppUpdateAction,
                onCancelInstall = store::cancelAppUpdateInstall,
                onOpenReleasePage = store::openLatestReleasePage,
                onDismissVersion = store::dismissAppUpdateReminder,
                onMinimize = {
                    store.minimizeAppUpdateDialog()
                    if (drawerState.isOpen || drawerState.targetValue == DrawerValue.Open) {
                        scope.launch { drawerState.close() }
                    }
                },
                onClose = store::closeAppUpdateDialog,
            )
        }
        }
    }

    val pendingPair = state.pendingDeepLinkPairing
    if (pendingPair != null) {
        PendingDeepLinkPairingDialog(
            pendingPair = pendingPair,
            onConfirm = store::confirmPendingDeepLinkPairing,
            onDismiss = store::dismissPendingDeepLinkPairing,
        )
    }

    dev.lework.ui.PluginDialogs(state, store)
    ConversationShareDialog(store, state)
    ForkSessionDialog(store, state)

    val renamingTarget = renamingSessionId?.let { targetId ->
        val hostSessions = renamingSessionHostId?.let { hid -> state.connectedHosts[hid]?.sessions }
        hostSessions?.firstOrNull { it.id == targetId }
            ?: state.sessions.firstOrNull { it.id == targetId }
            ?: state.connectedHosts.values.firstNotNullOfOrNull { h -> h.sessions.firstOrNull { it.id == targetId } }
    }
    if (renamingTarget != null) {
        val targetHostId = renamingSessionHostId
        RenameSessionDialog(
            session = renamingTarget,
            isRegeneratingTitle = state.regeneratingTitleSessionId == renamingTarget.id,
            onRegenerateTitle = {
                renamingSessionId = null
                renamingSessionHostId = null
                store.regenerateSessionTitle(renamingTarget.id, hostId = targetHostId)
            },
            onDismiss = {
                renamingSessionId = null
                renamingSessionHostId = null
            },
            onConfirm = { nextTitle ->
                renamingSessionId = null
                renamingSessionHostId = null
                store.renameSession(renamingTarget.id, nextTitle, hostId = targetHostId)
            },
        )
    }

    val movingTarget = movingSessionId?.let { targetId ->
        val hostSessions = movingSessionHostId?.let { hid -> state.connectedHosts[hid]?.sessions }
        hostSessions?.firstOrNull { it.id == targetId }
            ?: state.sessions.firstOrNull { it.id == targetId }
            ?: state.connectedHosts.values.firstNotNullOfOrNull { h -> h.sessions.firstOrNull { it.id == targetId } }
    }
    if (movingTarget != null) {
        val targetHostId = movingSessionHostId
        ModalBottomSheet(
            onDismissRequest = {
                movingSessionId = null
                movingSessionHostId = null
            },
            containerColor = Everforest.Bg1,
            contentColor = Everforest.Fg,
        ) {
            MoveSessionWorkspaceContent(
                session = movingTarget,
                hostId = targetHostId,
                state = state,
                onSelectWorkspace = { targetCwd ->
                    movingSessionId = null
                    movingSessionHostId = null
                    store.moveSessionToWorkspace(movingTarget.id, targetCwd, hostId = targetHostId)
                },
                onRestoreOriginalWorkspace = {
                    movingSessionId = null
                    movingSessionHostId = null
                    store.moveSessionToWorkspace(movingTarget.id, "", hostId = targetHostId)
                },
                onBrowseHostDir = { path ->
                    store.browseHostDirectories(path = path, hostId = targetHostId)
                },
                onDismiss = {
                    movingSessionId = null
                    movingSessionHostId = null
                },
            )
        }
    }
}

@Composable
internal fun PendingDeepLinkPairingDialog(
    pendingPair: PendingDeepLinkPairing,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalEscapeEffect(onDismiss = onDismiss)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        title = {
            Text(
                text = "确认配对新主机？",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "外部链接请求将当前客户端配对至以下主机，请核对名称与证书指纹：",
                    fontSize = 13.sp,
                    color = Everforest.Grey2,
                )
                Text(
                    text = "主机名称：${pendingPair.hostName}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                )
                Text(
                    text = "连接地址：${pendingPair.primaryUrl}",
                    fontSize = 12.sp,
                    color = Everforest.Grey1,
                )
                if (!pendingPair.shortFingerprint.isNullOrBlank()) {
                    Text(
                        text = "证书指纹：${pendingPair.shortFingerprint}",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Green,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Everforest.Green,
                    contentColor = Everforest.BgDim,
                ),
            ) {
                Text("确认配对", fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = Everforest.Grey1)
            }
        },
    )
}

@Composable
private fun ActiveSessionTitleStrip(
    session: SessionMeta,
    activeHostDisplayName: String? = null,
    artifactCount: Int = 0,
    onOpenArtifacts: () -> Unit = {},
    onFork: (() -> Unit)? = null,
    onShare: (() -> Unit)?,
    onRename: () -> Unit,
    onToggleArchive: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .clickable { onRename() }
                .padding(vertical = 3.dp, horizontal = 2.dp)
                .testTag("active_session_rename_trigger"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (!activeHostDisplayName.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.Bg1,
                    border = BorderStroke(0.8.dp, Everforest.Aqua.copy(alpha = 0.35f)),
                ) {
                    Text(
                        text = activeHostDisplayName,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Aqua,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .testTag("topbar_active_host_badge")
                            .widthIn(max = 96.dp)
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            if (session.archived) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.Bg2,
                ) {
                    Text(
                        text = "已归档",
                        fontSize = 10.sp,
                        color = Everforest.BoldGold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            session.worktree?.let { wt ->
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.BgGreen,
                    border = BorderStroke(0.8.dp, Everforest.Aqua.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AccountTree,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(10.dp),
                        )
                        Text(
                            text = wt.branch.removePrefix("lework/"),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Aqua,
                            maxLines = 1,
                        )
                    }
                }
            }
            Text(
                text = session.title,
                fontSize = 12.sp,
                color = Everforest.Grey2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = "重命名当前会话",
                tint = Everforest.CommentGrey,
                modifier = Modifier.size(13.dp),
            )
        }

        Spacer(Modifier.width(8.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (onFork != null) {
                Icon(
                    imageVector = Icons.Rounded.AccountTree,
                    contentDescription = "分叉新会话",
                    tint = Everforest.Aqua,
                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onFork).testTag("active_session_fork").padding(7.dp),
                )
            }
            if (onShare != null) {
                Icon(
                    imageVector = Icons.Rounded.Share,
                    contentDescription = "分享对话",
                    tint = Everforest.Aqua,
                    modifier = Modifier.size(32.dp).clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onShare).testTag("active_session_share").padding(7.dp),
                )
            }
            if (artifactCount > 0) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onOpenArtifacts() }
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                        .testTag("mobile_btn_artifacts"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Description,
                        contentDescription = "会话产物",
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(13.5.dp),
                    )
                    Text(
                        text = "产物($artifactCount)",
                        fontSize = 11.5.sp,
                        color = Everforest.BoldGold,
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { onToggleArchive() }
                    .padding(horizontal = 6.dp, vertical = 3.dp)
                    .testTag("active_session_archive_btn"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (session.archived) Icons.Rounded.Unarchive else Icons.Rounded.Inventory2,
                    contentDescription = if (session.archived) "移出归档" else "归档会话",
                    tint = if (session.archived) Everforest.Green else Everforest.CommentGrey,
                    modifier = Modifier.size(13.5.dp),
                )
                Text(
                    text = if (session.archived) "移出归档" else "归档",
                    fontSize = 11.5.sp,
                    color = if (session.archived) Everforest.Green else Everforest.CommentGrey,
                )
            }
        }
    }
}

@Composable
private fun MinimalTopBar(
    state: ConsoleUiState,
    onOpenDrawer: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onOpenDiffSheet: () -> Unit,
    onOpenGitHubPrSheet: () -> Unit = {},
    onOpenFilesSheet: () -> Unit,
) {
    val engineLabel = shortEngineLabel(state.selectedEngineId)
    val activeModelSpec = state.selectedModelSpec
    val modelLabel = activeModelSpec?.name
        ?.removeSuffix(" (Proxy)")
        ?.let { if (it.length > 24) it.take(23) + "…" else it }
        ?: "默认模型"
    val externalSourceLabel = activeModelSpec?.externalProviderLabel(state.providers)
    val waitingCount = state.totalWaitingPermissionCount
    val unreadCount = state.allHostsUnreadCount
    val hasActiveTasks = state.runningSessions.isNotEmpty()
    val hasUpdateDot = waitingCount == 0 && unreadCount == 0 && !hasActiveTasks && state.appUpdate.hasVisibleBanner

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Box {
            IconButton(
                onClick = onOpenDrawer,
                modifier = Modifier.testTag("topbar_btn_menu"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Menu,
                    contentDescription = when {
                        waitingCount > 0 -> "菜单（$waitingCount 个待审批）"
                        unreadCount > 0 -> "菜单（$unreadCount 条未读回复）"
                        else -> "菜单"
                    },
                    tint = Everforest.Fg,
                )
            }
            if (waitingCount > 0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 10.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Everforest.BoldGold)
                        .testTag("topbar_waiting_badge_dot"),
                )
            } else if (unreadCount > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.Blue,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 6.dp, end = 5.dp)
                        .heightIn(min = 15.dp)
                        .widthIn(min = 15.dp)
                        .testTag("topbar_unread_badge_dot"),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    ) {
                        Text(
                            text = if (unreadCount > 99) "99+" else "$unreadCount",
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.BgDim,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            } else if (hasActiveTasks) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 10.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Everforest.Orange),
                )
            } else if (hasUpdateDot) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 10.dp)
                        .size(7.5.dp)
                        .clip(CircleShape)
                        .background(Everforest.Green)
                        .testTag("topbar_update_badge_dot"),
                )
            }
        }

        Surface(
            shape = RoundedCornerShape(999.dp),
            color = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .clickable { onOpenModelSheet() },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                EngineGlyphIcon(
                    engineId = state.selectedEngineId,
                    engineFamily = state.selectedEngineFamily,
                    size = 14.dp,
                )
                Text(
                    text = buildAnnotatedString {
                        withStyle(SpanStyle(color = Everforest.Fg, fontWeight = FontWeight.SemiBold)) {
                            append(engineLabel)
                        }
                        withStyle(SpanStyle(color = Everforest.CommentGrey)) {
                            append(" · $modelLabel")
                        }
                        if (!externalSourceLabel.isNullOrBlank()) {
                            withStyle(SpanStyle(color = Everforest.Aqua, fontWeight = FontWeight.Medium)) {
                                append(" · $externalSourceLabel")
                            }
                        }
                    },
                    fontSize = 13.sp,
                    maxLines = 1,
                )
                Icon(
                    imageVector = Icons.Rounded.KeyboardArrowDown,
                    contentDescription = null,
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        if (state.canBrowseActiveWorkspaceFiles || state.canInspectScopedGitDiff || (!state.isFamilyMemberRole && state.selectedEngineRequiresWorkspace)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!state.isFamilyMemberRole && state.selectedEngineRequiresWorkspace && state.githubPr.isGitHubReady) {
                    val curPr = state.githubPr.currentBranchPr
                    val dotColor = when {
                        curPr == null -> null
                        curPr.checks.failed > 0 || curPr.mergeable == GitHubMergeableState.CONFLICTING -> Everforest.Red
                        curPr.checks.pending > 0 -> Everforest.BoldGold
                        curPr.checks.total > 0 && curPr.checks.passed == curPr.checks.total -> Everforest.Green
                        else -> Everforest.Aqua
                    }
                    Box {
                        IconButton(
                            onClick = onOpenGitHubPrSheet,
                            modifier = Modifier.size(36.dp).testTag("topbar_btn_github_pr"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.MergeType,
                                contentDescription = "GitHub 拉取请求",
                                tint = if (curPr != null) Everforest.BoldGold else Everforest.Grey2,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        if (dotColor != null) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 6.dp, end = 6.dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                            )
                        }
                    }
                }
                if (state.canInspectScopedGitDiff) {
                    IconButton(
                        onClick = onOpenDiffSheet,
                        modifier = Modifier.size(36.dp).testTag("topbar_btn_diff"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.CompareArrows,
                            contentDescription = if (state.isFamilyMemberRole) "工作区变更" else "变更与快照",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                if (state.canBrowseActiveWorkspaceFiles) {
                    IconButton(
                        onClick = onOpenFilesSheet,
                        modifier = Modifier.size(36.dp).testTag("topbar_btn_files"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.FolderOpen,
                            contentDescription = "浏览文件",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        } else {
            Spacer(modifier = Modifier.width(36.dp))
        }
    }
}

@Composable
internal fun CalmHomeEmptyState(
    state: ConsoleUiState,
    onOpenRunningSession: (String) -> Unit,
    onQuickPrompt: ((String) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = CircleShape,
            color = Everforest.BgGreen,
            modifier = Modifier.size(52.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Terminal,
                    contentDescription = null,
                    tint = Everforest.Green,
                    modifier = Modifier.size(26.dp),
                )
            }
        }

        Spacer(Modifier.height(18.dp))

        Text(
            text = "今天想推进哪项工作？",
            fontSize = 21.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.Fg,
        )

        Spacer(Modifier.height(6.dp))

        Text(
            text = if (isDesktopPlatform()) {
                "输入消息或 / 命令直接开始，也可从左侧切换本机与远程主机会话"
            } else {
                "输入消息或 / 命令直接开始，也可从左上角切换主机会话"
            },
            fontSize = 12.5.sp,
            color = Everforest.CommentGrey,
            textAlign = TextAlign.Center,
        )

        val activeList = state.runningSessions.take(3)
        if (activeList.isEmpty() && onQuickPrompt != null) {
            Spacer(Modifier.height(18.dp))
            val starters = remember(
                state.selectedEngineId,
                state.selectedEngine?.slashCommands,
                state.availableEfforts,
                state.availableModes,
            ) {
                val availableNames = buildAvailableSlashCommands(state).map { it.name }.toSet()
                buildList {
                    if ("plan" in availableNames) add("/plan " to "/plan 规划方案")
                    if ("goal" in availableNames) {
                        add("/goal " to "/goal 目标推进")
                    } else if ("review" in availableNames) {
                        add("/review " to "/review 代码审查")
                    }
                    add("/diff" to "/diff 查看变更")
                    if (size < 3) add("/files" to "/files 浏览文件")
                }.take(3)
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((cmdText, label) in starters) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Everforest.Bg1,
                        border = BorderStroke(1.dp, Everforest.Bg3),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable { onQuickPrompt(cmdText) }
                            .testTag("home_starter_${cmdText.trim().removePrefix("/")}"),
                    ) {
                        Text(
                            text = label,
                            fontSize = 12.sp,
                            color = Everforest.Grey2,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
        if (activeList.isNotEmpty()) {
            Spacer(Modifier.height(20.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                for (running in activeList) {
                    val isWaiting = running.state == SessionState.WAITING_PERMISSION
                    val bannerText = when {
                        isWaiting -> "${shortEngineLabel(running.engineId)} 待审批 · ${running.title}"
                        !running.liveStatusText.isNullOrBlank() ->
                            "${shortEngineLabel(running.engineId)} · ${running.title} (${running.liveStatusText})"
                        else -> "${shortEngineLabel(running.engineId)} 进行中 · ${running.title}"
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Everforest.BgYellow,
                        border = BorderStroke(1.dp, Everforest.Yellow.copy(alpha = if (isWaiting) 0.65f else 0.4f)),
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onOpenRunningSession(running.id) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (isWaiting) Icons.Rounded.Shield else Icons.Rounded.PlayCircle,
                                contentDescription = null,
                                tint = Everforest.Yellow,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = bannerText,
                                fontSize = 12.sp,
                                color = Everforest.Fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            Icon(
                                imageVector = Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = Everforest.Yellow,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ConversationLoadingSkeleton(title: String?) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.Bottom),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Box(
                modifier = Modifier
                    .width(210.dp)
                    .height(38.dp)
                    .clip(RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp))
                    .background(Everforest.Bg2.copy(alpha = 0.55f)),
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.42f)
                    .height(14.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Everforest.Bg1.copy(alpha = 0.7f)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.92f)
                    .height(16.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Everforest.Bg1.copy(alpha = 0.55f)),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.76f)
                    .height(16.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Everforest.Bg1.copy(alpha = 0.45f)),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(top = 2.dp),
        ) {
            CircularProgressIndicator(
                color = Everforest.CommentGrey,
                strokeWidth = 1.6.dp,
                modifier = Modifier.size(12.dp),
            )
            Text(
                text = if (!title.isNullOrBlank()) "正在同步「${title.take(24)}」…" else "正在同步会话上下文…",
                fontSize = 12.sp,
                color = Everforest.CommentGrey,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MobileActiveConversationSection(
    store: ConsoleStore,
    state: ConsoleUiState,
    activeSubagents: List<SubagentSummary>,
    dismissKeyboard: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onOpenDiffSheet: () -> Unit,
    onOpenFilesSheet: () -> Unit,
    onOpenArtifactsSheet: () -> Unit,
    onOpenUsageSheet: () -> Unit,
    onOpenAutomationsSheet: () -> Unit,
    onOpenSearchInDrawer: (String) -> Unit,
    onPrefillStarter: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Isolated transcript subscription: streaming token deltas recompose ONLY this region.
    val transcript by store.activeTranscript.collectAsState()
    val activeKey = state.activeSessionId ?: "draft"
    val activeSess = state.activeSession?.takeIf { it.id == state.activeSessionId }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val approvalMaxHeight = computeInlineApprovalMaxHeight(maxHeight)
        Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(dismissKeyboard) {
                    detectTapGestures { dismissKeyboard() }
                },
        ) {
            if (state.activeSessionId == null && transcript.items.isEmpty()) {
                val activeForkOrigin = state.activeDraftForkOrigin
                if (activeForkOrigin != null) {
                    ForkDraftEmptyState(
                        state = state,
                        origin = activeForkOrigin,
                        onOpenParent = {
                            dismissKeyboard()
                            store.selectSession(activeForkOrigin.parentSessionId, activeForkOrigin.parentHostId)
                        },
                        onPreviewMemory = {
                            dismissKeyboard()
                            store.openDraftForkMemoryPreview()
                        },
                        onClear = store::clearDraftForkOrigin,
                    )
                } else {
                CalmHomeEmptyState(
                    state = state,
                    onOpenRunningSession = { sid ->
                        dismissKeyboard()
                        store.selectSession(sid)
                    },
                    onQuickPrompt = { starter ->
                        val localAct = parseLocalSlashAction(starter, state)
                        if (localAct != null) {
                            dismissKeyboard()
                            executeLocalSlashAction(
                                action = localAct,
                                state = state,
                                onNewSession = store::startNewDraftSession,
                                onOpenModelPicker = onOpenModelSheet,
                                onOpenDiff = onOpenDiffSheet,
                                onOpenFiles = onOpenFilesSheet,
                                onOpenArtifacts = onOpenArtifactsSheet,
                                onOpenUsage = onOpenUsageSheet,
                                onOpenAutomations = onOpenAutomationsSheet,
                                onOpenSearch = onOpenSearchInDrawer,
                                onRenameSession = {},
                                onSelectMode = store::selectMode,
                                onSelectEffort = store::selectEffort,
                                onShowNotice = store::showPromptNotice,
                            )
                        } else {
                            onPrefillStarter(starter)
                        }
                    },
                )
                }
            } else if (
                state.activeSessionId != null &&
                transcript.items.isEmpty() &&
                state.loadingSessionId == state.activeSessionId
            ) {
                ConversationLoadingSkeleton(title = activeSess?.title)
            } else {
                val sessRunning = activeSess != null &&
                    (activeSess.state == SessionState.RUNNING || activeSess.state == SessionState.WAITING_PERMISSION)
                val planArtifact = state.activeSessionArtifacts.firstOrNull {
                    it.actionable || it.kind == ArtifactKind.PLAN
                }
                val awaitingPlanApproval = !sessRunning && (
                    state.selectedMode == SessionMode.PLAN ||
                        (planArtifact != null &&
                            activeSess?.state == SessionState.IDLE &&
                            transcript.planEntries.isNotEmpty() &&
                            transcript.planEntries.all { it.status == "pending" })
                )
                key(activeKey) {
                    ConversationStreamView(
                        sessionKey = activeKey,
                        activeSession = activeSess,
                        transcript = transcript,
                        isSessionRunning = sessRunning,
                        onLoadOlder = { store.loadOlderHistory(activeKey) },
                        questionHostId = state.effectiveActiveHostId,
                        onAnswerQuestion = store::answerQuestion,
                        onCancelQueuedPrompt = store::cancelQueuedPrompt,
                        onClearQueuedPrompts = store::clearQueuedPrompts,
                        onEditQueuedPrompt = store::editQueuedPrompt,
                        onSendQueuedPromptNow = store::sendQueuedPromptNow,
                        sendingQueuedPromptIndex = state.sendingQueuedPromptIndex.takeIf {
                            state.sendingQueuedPromptSessionId == activeKey
                        },
                        onDismissKeyboard = dismissKeyboard,
                        showInlineErrorRetry = state.turnRecoveryBanner == null,
                        onRetryLastTurn = {
                            dismissKeyboard()
                            store.retryLastTurn()
                        },
                        onOpenPlanArtifact = planArtifact?.let { art ->
                            {
                                dismissKeyboard()
                                store.openArtifact(art.id)
                                onOpenArtifactsSheet()
                            }
                        },
                        onApprovePlan = if (awaitingPlanApproval) {
                            { store.approveAndExecutePlan(planArtifact?.title) }
                        } else {
                            null
                        },
                        subagents = activeSubagents,
                        onOpenSubagent = { sub ->
                            dismissKeyboard()
                            store.openSubagentInspector(sub)
                        },
                        onOpenParentSession = { parentId ->
                            dismissKeyboard()
                            store.selectSession(parentId, state.effectiveActiveHostId)
                        },
                        pendingJumpSeq = state.pendingJumpSeq,
                        pendingJumpNonce = state.pendingJumpNonce,
                        highlightedSeq = state.highlightedSeq,
                        highlightedQuery = state.highlightedQuery,
                        onJumpHandled = store::consumePendingJump,
                        onClearHighlight = store::clearHighlightedSeq,
                        onJumpToLatest = { store.jumpBackToLatest(activeKey) },
                    )
                }
            }
        }

        val pendingPerm = transcript.pendingPermissions
            .lastOrNull { it.sessionId == state.activeSessionId }
            ?: if (activeSess?.state == SessionState.WAITING_PERMISSION) {
                AgentEvent.PermissionRequested(
                    seq = transcript.lastSeq,
                    sessionId = activeSess.id,
                    ts = 0L,
                    requestId = "fallback_waiting_${activeSess.id}",
                    title = "正在等待你的确认\n正在同步操作选项，若未显示按钮请点击右侧刷新或回主机终端确认。",
                    options = emptyList(),
                )
            } else {
                null
            }
        if (pendingPerm != null) {
            InlineApprovalBanner(
                permission = pendingPerm,
                isSubmitting = state.submittingApprovalRequestId == pendingPerm.requestId,
                errorText = state.approvalErrorText,
                onRefresh = {
                    pendingPerm.sessionId.takeIf { it.isNotBlank() }?.let { store.selectSession(it) }
                },
                onDecision = { reqId, optId, sessId ->
                    store.respondApproval(reqId, optId, sessId)
                },
                onCustomAnswer = { reqId, customInput, sessId ->
                    store.respondApproval(reqId, "__custom__", sessId, customInput)
                },
                onMultiSelectSubmit = { reqId, optionIds, customInput, sessId ->
                    store.respondApproval(
                        requestId = reqId,
                        optionId = optionIds.firstOrNull() ?: if (!customInput.isNullOrBlank()) "__custom__" else null,
                        sessionId = sessId,
                        customInput = customInput,
                        optionIds = optionIds,
                    )
                },
                maxHeight = approvalMaxHeight,
            )
        }

        if (state.activeSessionId != null) {
            SessionContextStatusStrip(
                sessionUsage = state.activeSessionUsage?.takeIf { it.sessionId == state.activeSessionId },
                fallbackInputTokens = transcript.inputTokens,
                fallbackOutputTokens = transcript.outputTokens,
                onClick = {
                    dismissKeyboard()
                    onOpenUsageSheet()
                },
            )
        }
        }
    }
}
