package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.installGlobalCliCommand
import dev.lework.platform.observeAppForeground
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionMode
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary
import dev.lework.store.*
import dev.lework.terminal.DesktopTerminalController
import dev.lework.ui.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@Composable
internal fun DesktopConsoleApp(
    store: ConsoleStore,
    state: ConsoleUiState,
    openSettingsSignal: Int = 0,
    toggleSidebarSignal: Int = 0,
    toggleTerminalSignal: Int = 0,
    openGlobalSearchSignal: Int = 0,
    openInSessionFindSignal: Int = 0,
    registerGlobalCliSignal: Int = 0,
) {
    val terminalScope = rememberCoroutineScope()
    val terminalController = remember(store) { DesktopTerminalController(terminalScope, store) }
    val terminalState by terminalController.state.collectAsState()
    var terminalFocused by remember { mutableStateOf(false) }
    var terminalFocusNonce by remember { mutableIntStateOf(0) }
    var showModelPicker by remember { mutableStateOf(false) }
    var showWorkspaceDialog by remember { mutableStateOf(false) }
    var showUsageDialog by remember { mutableStateOf(false) }
    var showAutomationsDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var autoInstallGlobalCliNonce by remember { mutableIntStateOf(0) }
    var showGlobalSearchDialog by remember { mutableStateOf(false) }
    var globalSearchOpenNonce by remember { mutableIntStateOf(0) }
    var inSessionFindOpenNonce by remember { mutableIntStateOf(0) }
    var activeInspectorTab by remember { mutableStateOf<DesktopInspectorTab?>(null) }
    var lastInspectorTab by remember { mutableStateOf<DesktopInspectorTab?>(null) }
    var sidebarExpanded by remember { mutableStateOf(true) }
    var savedSidebarWidthDp by remember {
        mutableFloatStateOf(sanitizeDesktopSidebarWidthDp(loadDesktopSidebarWidthDp()))
    }
    var sidebarDragState by remember { mutableStateOf<SidebarResizeDragState?>(null) }
    var workspaceRootLeftPx by remember { mutableFloatStateOf(0f) }
    var renamingSessionId by remember { mutableStateOf<String?>(null) }
    var renamingSessionHostId by remember { mutableStateOf<String?>(null) }
    var movingSessionId by remember { mutableStateOf<String?>(null) }
    var movingSessionHostId by remember { mutableStateOf<String?>(null) }
    var topicEditorRequest by remember { mutableStateOf<TopicEditorRequest?>(null) }
    var assigningTopicTarget by remember { mutableStateOf<Pair<SessionMeta, String?>?>(null) }
    var deletingTopicTarget by remember { mutableStateOf<Pair<TopicSummary, String?>?>(null) }
    var focusComposerNonce by remember { mutableIntStateOf(0) }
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
        val targetHostId = item.hostId.takeIf { it.isNotBlank() }
        if (!item.sessionId.isNullOrBlank()) {
            waitingTriageOrigin = captureWaitingTriageOrigin(state, waitingTriageOrigin)
            store.selectSession(item.sessionId, targetHostId)
        } else {
            if (state.orderedConnectedHosts.size > 1) {
                store.selectAutomationHostScope(targetHostId)
            }
            store.refreshAutomations(hostId = targetHostId)
            showAutomationsDialog = true
        }
    }
    fun returnToWaitingTriageOrigin() {
        val origin = waitingAttentionSnapshot.returnOrigin ?: return
        waitingTriageOrigin = null
        if (!origin.sessionId.isNullOrBlank()) {
            store.selectSession(origin.sessionId, origin.hostId)
        } else {
            store.startNewDraftSession(hostId = origin.hostId)
        }
        focusComposerNonce++
    }
    val composerFocusRequester = remember { FocusRequester() }
    val promptText = state.activeDraftText
    val escapeDispatcher = LocalModalEscapeDispatcher.current ?: remember { ModalEscapeDispatcher() }
    val appForegroundFlow = remember { observeAppForeground() }
    val isAppForeground by appForegroundFlow.collectAsState()
    var wasInBackground by remember { mutableStateOf(false) }
    var backgroundedFocusRegion by remember { mutableStateOf<DesktopNonComposerFocusRegion?>(null) }
    var sidebarSearchFocused by remember { mutableStateOf(false) }
    var inspectorHasFocus by remember { mutableStateOf(false) }
    var approvalBannerHasFocus by remember { mutableStateOf(false) }
    var approvalBannerVisible by remember { mutableStateOf(false) }
    val anyModalBlockingComposerFocus =
        showGlobalSearchDialog || showModelPicker || showWorkspaceDialog ||
            showUsageDialog || showAutomationsDialog || showSettingsDialog || state.hostDirBrowserOpen ||
            state.inSessionFindOpen || state.inspectedSubagent != null ||
            state.activeFilePreview != null || state.pendingDeepLinkPairing != null ||
            state.appUpdate.showUpdateDialog || state.activeQuickAction != null ||
            state.pluginPanel.receipt != null || (state.pluginPanel.homeOpen && state.hasPluginHome) ||
            renamingSessionId != null || movingSessionId != null ||
            topicEditorRequest != null || assigningTopicTarget != null ||
            deletingTopicTarget != null || state.topicsUi.isDistillOpen
    val latestHasEnteredWorkspace by rememberUpdatedState(state.hasEnteredWorkspace)
    val latestAnyModalBlockingComposerFocus by rememberUpdatedState(anyModalBlockingComposerFocus)

    fun updateNonComposerFocus(
        region: DesktopNonComposerFocusRegion,
        wasFocused: Boolean,
        isFocused: Boolean,
        setter: (Boolean) -> Unit,
    ) {
        setter(isFocused)
        if (isFocused) {
            if (backgroundedFocusRegion == region) {
                backgroundedFocusRegion = null
            }
        } else if (wasFocused && !appForegroundFlow.value) {
            // Focus was released while transitioning to background (e.g. hiding window with Cmd+W).
            // Remember the region so returning to foreground does not steal focus to the composer.
            backgroundedFocusRegion = region
        }
    }

    LaunchedEffect(state.activeSessionId) {
        if (state.activeSessionId == null && activeInspectorTab == DesktopInspectorTab.ARTIFACTS) {
            activeInspectorTab = null
        }
    }

    LaunchedEffect(activeInspectorTab) {
        activeInspectorTab?.let { lastInspectorTab = it }
    }

    LaunchedEffect(
        state.hasEnteredWorkspace,
        state.activeDraftKey,
        focusComposerNonce,
        anyModalBlockingComposerFocus,
    ) {
        if (state.hasEnteredWorkspace && !anyModalBlockingComposerFocus && !terminalFocused) {
            withFrameNanos {}
            if (
                latestHasEnteredWorkspace &&
                !latestAnyModalBlockingComposerFocus &&
                !terminalFocused &&
                !escapeDispatcher.hasBlockingModals()
            ) {
                runCatching { composerFocusRequester.requestFocus() }
            }
        }
    }

    LaunchedEffect(isAppForeground) {
        if (!isAppForeground) {
            wasInBackground = true
            if (backgroundedFocusRegion == null) {
                backgroundedFocusRegion = resolveActiveNonComposerFocusRegion(
                    sidebarSearchFocused = sidebarSearchFocused,
                    terminalOpenAndFocused = terminalState.isOpen && terminalFocused,
                    inspectorOpenAndFocused = activeInspectorTab != null && inspectorHasFocus,
                    approvalBannerFocused = approvalBannerHasFocus,
                )
            }
            return@LaunchedEffect
        }
        if (!wasInBackground) return@LaunchedEffect
        withFrameNanos {}
        withFrameNanos {}
        if (!appForegroundFlow.value) return@LaunchedEffect
        wasInBackground = false
        val priorNonComposerRegion = backgroundedFocusRegion
        backgroundedFocusRegion = null
        val stillActivePriorRegion = isNonComposerRegionStillEligible(
            region = priorNonComposerRegion,
            sidebarExpanded = sidebarExpanded,
            terminalOpen = terminalState.isOpen,
            inspectorOpen = activeInspectorTab != null,
            approvalBannerVisible = approvalBannerVisible,
        )
        val focusCtx = DesktopComposerFocusContext(
            hasEnteredWorkspace = latestHasEnteredWorkspace,
            hasBlockingModal = latestAnyModalBlockingComposerFocus,
            hasActiveEscapeOverlay = escapeDispatcher.hasBlockingModals(),
            hasOtherFocusedInput =
                sidebarSearchFocused ||
                    inspectorHasFocus ||
                    approvalBannerHasFocus,
            hadNonComposerFocusBeforeBackground = stillActivePriorRegion,
            terminalOpenAndFocusedOrMaximized =
                terminalState.isOpen && (terminalFocused || terminalState.isMaximized),
            isDraggingSidebar = sidebarDragState != null,
        )
        if (shouldAutoFocusComposerOnForeground(focusCtx)) {
            runCatching { composerFocusRequester.requestFocus() }
        }
    }

    LaunchedEffect(state.activeSessionId, state.effectiveActiveHostId) {
        if (state.hasEnteredWorkspace) {
            terminalController.onActiveSessionChanged(state)
        }
    }

    LaunchedEffect(toggleTerminalSignal) {
        if (toggleTerminalSignal > 0 && state.hasEnteredWorkspace) {
            terminalController.toggleDock(state)
            if (terminalController.state.value.isOpen) {
                terminalFocusNonce++
            } else {
                terminalFocused = false
                focusComposerNonce++
            }
        }
    }

    fun openGlobalSearchPalette(prefill: String? = null) {
        val nextQuery = prefill?.trim()
            ?: state.drawerSearchQuery.trim().takeIf { it.isNotEmpty() }
            ?: state.searchQuery
        showGlobalSearchDialog = true
        globalSearchOpenNonce++
        if (nextQuery.isNotBlank()) {
            store.searchConversations(query = nextQuery, immediate = true)
        }
    }

    LaunchedEffect(openSettingsSignal) {
        if (openSettingsSignal > 0 && state.hasEnteredWorkspace) {
            showSettingsDialog = true
        }
    }

    LaunchedEffect(registerGlobalCliSignal) {
        if (registerGlobalCliSignal > 0) {
            if (state.hasEnteredWorkspace) {
                showSettingsDialog = true
                autoInstallGlobalCliNonce++
            } else {
                installGlobalCliCommand()
            }
        }
    }

    LaunchedEffect(toggleSidebarSignal) {
        if (toggleSidebarSignal > 0 && state.hasEnteredWorkspace) {
            sidebarDragState = null
            sidebarExpanded = !sidebarExpanded
        }
    }

    LaunchedEffect(openGlobalSearchSignal) {
        if (openGlobalSearchSignal > 0 && state.hasEnteredWorkspace) {
            openGlobalSearchPalette()
        }
    }

    LaunchedEffect(openInSessionFindSignal) {
        if (openInSessionFindSignal > 0 && state.hasEnteredWorkspace) {
            if (state.activeSessionId != null) {
                inSessionFindOpenNonce++
                store.openInSessionFind()
            } else {
                openGlobalSearchPalette()
            }
        }
    }

    LaunchedEffect(state.activeSessionId) {
        if (state.activeSessionId == null && activeInspectorTab == DesktopInspectorTab.ARTIFACTS) {
            activeInspectorTab = null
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

    val activeGitHubProbePath = state.activeSession?.cwd?.takeIf { it.isNotBlank() }
        ?: state.activeWorkspaces.firstOrNull()?.takeIf { it.isNotBlank() }
        ?: state.selectedWorkspacePath
    LaunchedEffect(state.connectionStatus, state.effectiveActiveHostId, activeGitHubProbePath) {
        if (state.connectionStatus == ConnectionStatus.CONNECTED && activeGitHubProbePath.isNotBlank()) {
            store.probeGitHubPrForWorkspace(activeGitHubProbePath)
        }
    }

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
        LocalModalEscapeDispatcher provides escapeDispatcher,
        LocalFileLinkClickHandler provides { rawTarget ->
            store.openLinkedFilePreview(rawTarget)
        },
        LocalMarkdownImageThumbnailHost provides markdownImageThumbnailHost,
    ) {
    ModalEscapeEffect(
        enabled = state.inSessionFindOpen,
        onDismiss = store::closeInSessionFind,
    )
    if (!state.hasEnteredWorkspace) {
        DesktopAuthScreen(
            state = state,
            onLaunchOAuth = store::launchOAuthApp,
            onOpenBrowser = store::openOAuthBrowserFallback,
            onManualConnect = store::connectManualEndpoint,
            onRetry = store::bootstrapOrConnect,
            onResetCredentials = store::resetCredentialsAndReconnect,
            onPasteClipboardPairing = store::pastePairingFromClipboard,
            onConfirmClipboardPairing = store::confirmClipboardPairing,
            onDismissClipboardPairing = store::dismissClipboardPairing,
            onPairViaSsh = store::pairViaSshHost,
            onStartTsnetLogin = store::startMobileTsnetLogin,
            onSearchTsnetPeers = store::searchAndConnectViaTsnet,
            onSelectTsnetHub = store::selectDiscoveredTsnetHub,
            onLogoutTsnet = store::logoutMobileTsnetAccount,
            onSelectPairedHost = store::switchPairedHost,
            onCancelPairAnotherHost = store::cancelPairAnotherHost,
        )
    } else {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Everforest.Bg0)
                .onGloballyPositioned { coords ->
                    workspaceRootLeftPx = coords.positionInRoot().x
                }
                .then(
                    if (sidebarDragState != null) {
                        Modifier.pointerHoverIcon(
                            icon = desktopHorizontalResizePointerIcon(),
                            overrideDescendants = true,
                        )
                    } else {
                        Modifier
                    },
                )
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    if (ev.key == Key.Escape) {
                        if (escapeDispatcher.dispatchEscape()) {
                            return@onPreviewKeyEvent true
                        }
                        if (state.inSessionFindOpen) {
                            store.closeInSessionFind()
                            return@onPreviewKeyEvent true
                        }
                    }
                    // Option + ↑ / ↓: switch adjacent session in visible sidebar order (no conflict with macOS ⌘↑/⌘↓ cursor jump)
                    if (
                        ev.isAltPressed &&
                        !ev.isMetaPressed &&
                        !ev.isCtrlPressed &&
                        !ev.isShiftPressed &&
                        !anyModalBlockingComposerFocus
                    ) {
                        when (ev.key) {
                            Key.DirectionUp -> {
                                store.selectAdjacentSession(-1)
                                focusComposerNonce++
                                return@onPreviewKeyEvent true
                            }
                            Key.DirectionDown -> {
                                store.selectAdjacentSession(+1)
                                focusComposerNonce++
                                return@onPreviewKeyEvent true
                            }
                            else -> Unit
                        }
                    }
                    // Ctrl + ` (Grave): universal toggle for integrated bottom Terminal dock
                    if (
                        ev.isCtrlPressed &&
                        !ev.isMetaPressed &&
                        !ev.isAltPressed &&
                        !ev.isShiftPressed &&
                        ev.key == Key.Grave &&
                        !anyModalBlockingComposerFocus
                    ) {
                        terminalController.toggleDock(state)
                        if (terminalController.state.value.isOpen) {
                            terminalFocusNonce++
                        } else {
                            terminalFocused = false
                            focusComposerNonce++
                        }
                        return@onPreviewKeyEvent true
                    }
                    // When the integrated Terminal has keyboard focus, preserve raw Ctrl+<letter>
                    // sequences (Ctrl+C, Ctrl+R, Ctrl+B tmux prefix, Ctrl+N, Ctrl+K, etc.) for the PTY!
                    if (terminalFocused && ev.isCtrlPressed && !ev.isMetaPressed) {
                        return@onPreviewKeyEvent false
                    }
                    // Leave the native macOS full-screen shortcut to the window menu.
                    if (ev.isMetaPressed && ev.isCtrlPressed && ev.key == Key.F) return@onPreviewKeyEvent false
                    val cmdOrCtrl = ev.isMetaPressed || ev.isCtrlPressed
                    if (!cmdOrCtrl || ev.isAltPressed) return@onPreviewKeyEvent false
                    if (!ev.isShiftPressed && !anyModalBlockingComposerFocus) {
                        val quickIndex = when (ev.key) {
                            Key.One -> 0
                            Key.Two -> 1
                            Key.Three -> 2
                            Key.Four -> 3
                            Key.Five -> 4
                            Key.Six -> 5
                            Key.Seven -> 6
                            Key.Eight -> 7
                            Key.Nine -> 8
                            else -> -1
                        }
                        if (quickIndex >= 0) {
                            store.selectSessionByIndex(quickIndex)
                            focusComposerNonce++
                            return@onPreviewKeyEvent true
                        }
                        if (ev.key == Key.LeftBracket) {
                            store.navigateSessionHistory(-1)
                            focusComposerNonce++
                            return@onPreviewKeyEvent true
                        }
                        if (ev.key == Key.RightBracket) {
                            store.navigateSessionHistory(+1)
                            focusComposerNonce++
                            return@onPreviewKeyEvent true
                        }
                    }
                    when {
                        ev.key == Key.J && !ev.isShiftPressed -> {
                            terminalController.toggleDock(state)
                            if (terminalController.state.value.isOpen) {
                                terminalFocusNonce++
                            } else {
                                terminalFocused = false
                                focusComposerNonce++
                            }
                            true
                        }
                        ev.key == Key.F && ev.isShiftPressed -> {
                            openGlobalSearchPalette()
                            true
                        }
                        ev.key == Key.F && !ev.isShiftPressed -> {
                            if (terminalState.isOpen && (terminalFocused || terminalState.findOpen)) {
                                terminalController.openFind()
                            } else if (state.activeSessionId != null) {
                                inSessionFindOpenNonce++
                                store.openInSessionFind()
                            } else {
                                openGlobalSearchPalette()
                            }
                            true
                        }
                        ev.key == Key.N && !ev.isShiftPressed -> {
                            store.startNewDraftSession()
                            focusComposerNonce++
                            true
                        }
                        ev.key == Key.B && !ev.isShiftPressed -> {
                            sidebarDragState = null
                            sidebarExpanded = !sidebarExpanded
                            true
                        }
                        ev.key == Key.R && !ev.isShiftPressed -> {
                            store.refreshHostSessions()
                            true
                        }
                        ev.key == Key.Comma && !ev.isShiftPressed -> {
                            showSettingsDialog = true
                            true
                        }
                        ev.key == Key.K && !ev.isShiftPressed -> {
                            showModelPicker = true
                            true
                        }
                        ev.key == Key.D && ev.isShiftPressed && state.canInspectScopedGitDiff -> {
                            if (activeInspectorTab == DesktopInspectorTab.DIFF) {
                                activeInspectorTab = null
                            } else {
                                store.refreshDiffAndCheckpoints()
                                activeInspectorTab = DesktopInspectorTab.DIFF
                            }
                            true
                        }
                        ev.key == Key.G && ev.isShiftPressed && !state.isFamilyMemberRole && state.selectedEngineRequiresWorkspace -> {
                            if (activeInspectorTab == DesktopInspectorTab.PULL_REQUESTS) {
                                activeInspectorTab = null
                            } else {
                                store.refreshGitHubPrList(autoSelectCurrent = true)
                                activeInspectorTab = DesktopInspectorTab.PULL_REQUESTS
                            }
                            true
                        }
                        ev.key == Key.A && ev.isShiftPressed -> {
                            if (activeInspectorTab == DesktopInspectorTab.ARTIFACTS) {
                                activeInspectorTab = null
                            } else if (state.activeSessionId != null) {
                                store.refreshSessionArtifacts()
                                activeInspectorTab = DesktopInspectorTab.ARTIFACTS
                            }
                            true
                        }
                        ev.key == Key.T && ev.isShiftPressed && (!state.isFamilyMemberRole || state.automationSupported) -> {
                            if (showAutomationsDialog) {
                                showAutomationsDialog = false
                            } else {
                                store.refreshAutomations()
                                showAutomationsDialog = true
                            }
                            true
                        }
                        ev.key == Key.I && ev.isShiftPressed && !anyModalBlockingComposerFocus -> {
                            val top = waitingAttentionSnapshot.topItem
                            if (top != null) {
                                openWaitingAttentionItem(top)
                                true
                            } else if (waitingAttentionSnapshot.returnOrigin != null) {
                                returnToWaitingTriageOrigin()
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                },
        ) {
            val canDockInspector = maxWidth >= 1040.dp
            val containerHeightDp = maxHeight.value
            val topActiveSess = state.activeSession?.takeIf { it.id == state.activeSessionId }
            val maxSidebarWidthDp = computeEffectiveMaxSidebarWidthDp(
                containerWidthDp = maxWidth.value,
                inspectorDocked = activeInspectorTab != null && canDockInspector,
            )
            val activeDrag = sidebarDragState
            val showSidebar = if (activeDrag != null) !activeDrag.previewCollapsed else sidebarExpanded
            val sidebarListState = rememberLazyListState()
            val sidebarScrollSyncState = remember { DesktopSidebarScrollSyncState() }
            val renderedSidebarWidthDp = when {
                activeDrag != null -> activeDrag.renderedWidthDp(maxSidebarWidthDp)
                sidebarExpanded -> savedSidebarWidthDp.coerceIn(DESKTOP_SIDEBAR_MIN_WIDTH_DP, maxSidebarWidthDp)
                else -> 0f
            }
            val collapseApproachProgress = activeDrag?.collapseApproachProgress ?: 0f

            Row(modifier = Modifier.fillMaxSize()) {
                // ── Left Permanent Collapsible & Resizable Sidebar ──
                if (showSidebar) {
                    Surface(
                        color = Everforest.BgDim,
                        contentColor = Everforest.Fg,
                        modifier = Modifier
                            .width(renderedSidebarWidthDp.dp)
                            .fillMaxHeight()
                            .graphicsLayer {
                                alpha = 1f - (0.28f * collapseApproachProgress)
                            }
                            .testTag("desktop_permanent_sidebar"),
                    ) {
                        Column(modifier = Modifier.fillMaxSize()) {
                            DesktopSidebarTopChrome(
                                canNavigateBack = state.canNavigateSessionHistoryBack,
                                canNavigateForward = state.canNavigateSessionHistoryForward,
                                onCollapseSidebar = {
                                    sidebarDragState = null
                                    sidebarExpanded = false
                                },
                                onNavigateBack = {
                                    store.navigateSessionHistory(-1)
                                    focusComposerNonce++
                                },
                                onNavigateForward = {
                                    store.navigateSessionHistory(+1)
                                    focusComposerNonce++
                                },
                            )
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                            ) {
                                DesktopSidebar(
                                    state = state,
                                    listState = sidebarListState,
                                    scrollSyncState = sidebarScrollSyncState,
                                    showCollapseButton = false,
                                    topPadding = 2.dp,
                                    onNewSession = {
                                        store.startNewDraftSession(hostId = store.state.value.sidebarHostFilterId)
                                        focusComposerNonce++
                                    },
                                    onNewSessionInWorkspace = { path ->
                                        store.startNewDraftInWorkspace(path)
                                        focusComposerNonce++
                                    },
                                    onNewSessionInHostWorkspace = { path, hostId ->
                                        store.startNewDraftInWorkspace(path, hostId)
                                        focusComposerNonce++
                                    },
                                    onOpenPluginHome = {
                                        store.showPluginHome(true, hostId = store.state.value.sidebarPluginScope().hostId)
                                    },
                                    onOpenUsage = {
                                        store.refreshUsageDashboard()
                                        showUsageDialog = true
                                    },
                                    onOpenAutomations = {
                                        store.refreshAutomations()
                                        showAutomationsDialog = true
                                    },
                                    onOpenSettings = { showSettingsDialog = true },
                                    onCollapseSidebar = {
                                        sidebarDragState = null
                                        sidebarExpanded = false
                                    },
                                    onSelectFilter = store::setDrawerEngineFilter,
                                    onSelectSession = { sid ->
                                        store.selectSession(sid)
                                        focusComposerNonce++
                                    },
                                    onSelectSessionOnHost = { sid, hostId ->
                                        store.selectSession(sid, hostId)
                                        focusComposerNonce++
                                    },
                                    onRefresh = store::refreshHostSessions,
                                    onSwitchHost = store::switchPairedHost,
                                    onSelectHostFilter = store::setSidebarHostFilter,
                                    onReconnectHost = store::reconnectHost,
                                    onRenameHost = store::renamePairedHost,
                                    onPairAnotherHost = store::preparePairAnotherHost,
                                    onSearchQueryChange = store::setDrawerSearchQuery,
                                    onSearchFocusChanged = { focused ->
                                        updateNonComposerFocus(
                                            region = DesktopNonComposerFocusRegion.SIDEBAR_SEARCH,
                                            wasFocused = sidebarSearchFocused,
                                            isFocused = focused,
                                            setter = { sidebarSearchFocused = it },
                                        )
                                    },
                                    onOpenGlobalSearch = { query -> openGlobalSearchPalette(query) },
                                    onToggleArchivedView = store::setDrawerShowArchived,
                                    onToggleOnlyRunning = store::toggleDrawerOnlyRunning,
                                    onToggleOnlyUnread = store::toggleDrawerOnlyUnread,
                                    onMarkSessionRead = store::markSessionRead,
                                    onMarkSessionUnread = store::markSessionUnread,
                                    onMarkAllSessionsRead = store::markAllSessionsRead,
                                    onTogglePinnedCollapsed = store::togglePinnedSectionCollapsed,
                                    onToggleGroupingMode = store::toggleSidebarGroupingMode,
                                    onToggleProjectGroupCollapsed = store::toggleProjectGroupCollapsed,
                                    onSetAllProjectGroupsCollapsed = store::setAllProjectGroupsCollapsed,
                                    onAddDirectory = { store.openAddDirectoryFlow(selectAfterAdd = false) },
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
                                        store.startForkDraft(sessionId = sess.id, hostId = hostId)
                                        focusComposerNonce++
                                    },
                                    onToggleArchiveSession = store::archiveSession,
                                    onToggleArchiveSessionOnHost = store::archiveSession,
                                    onToggleTopicCollapsed = { tid, hid ->
                                        store.topicController.toggleTopicCollapsed(tid, hid)
                                    },
                                    onInspectTopic = { tid, hid ->
                                        store.topicController.expandTopic(tid, hid)
                                        store.topicController.openTopicInspector(tid, hid)
                                        activeInspectorTab = DesktopInspectorTab.TOPIC
                                    },
                                    onNewSessionInTopic = { topic, hid ->
                                        store.topicController.startNewDraftInTopic(topic, hostId = hid)
                                        focusComposerNonce++
                                    },
                                    onRequestCreateTopicInWorkspace = { wsPath, hid ->
                                        topicEditorRequest = TopicEditorRequest(
                                            hostId = hid,
                                            initialPrimaryWorkspace = wsPath,
                                        )
                                    },
                                    onRequestPromoteSessionToTopic = { sess, hid ->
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
                                        assigningTopicTarget = sess to hid
                                    },
                                    onRequestDistillSessionToTopic = { sess, hid ->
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
                                        val cached = state.topicsUi.inspectedTopic?.takeIf { it.id == topic.id }
                                        topicEditorRequest = TopicEditorRequest(
                                            hostId = hid,
                                            editingTopic = cached ?: dev.lework.protocol.TopicDetail(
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
                                        deletingTopicTarget = topic to hid
                                    },
                                    onToggleNoiseExpanded = store.topicController::toggleNoiseProjectExpanded,
                                    onOpenAppUpdate = store::openAppUpdateDialog,
                                    onDismissAppUpdate = store::dismissAppUpdateReminder,
                                )
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(Everforest.Bg2.copy(alpha = 0.65f)),
                    )
                }

                // ── Center Conversation Workspace ──
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .background(Everforest.Bg0),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    DesktopWorkspaceHeader(
                        state = state,
                        activeSession = topActiveSess,
                        showExpandSidebarButton = !showSidebar,
                        onOpenSettings = { showSettingsDialog = true },
                        activeInspectorTab = activeInspectorTab,
                        showInspectorToggle = !(activeInspectorTab != null && canDockInspector),
                        terminalOpen = terminalState.isOpen,
                        hasActiveTerminals = terminalState.tabs.any { it.running },
                        onExpandSidebar = {
                            sidebarDragState = null
                            sidebarExpanded = true
                        },
                        onToggleTerminal = {
                            terminalController.toggleDock(state)
                            if (terminalController.state.value.isOpen) {
                                terminalFocusNonce++
                            } else {
                                terminalFocused = false
                                focusComposerNonce++
                            }
                        },
                        onToggleInspector = {
                            if (activeInspectorTab != null) {
                                activeInspectorTab = null
                            } else {
                                val hasArtifacts = state.activeSessionId != null &&
                                    (state.activeSessionArtifacts.isNotEmpty() ||
                                        ((topActiveSess?.artifactCount ?: 0) > 0))
                                val fallbackTab = when {
                                    hasArtifacts -> DesktopInspectorTab.ARTIFACTS
                                    state.canBrowseActiveWorkspaceFiles -> DesktopInspectorTab.FILES
                                    state.canInspectScopedGitDiff -> DesktopInspectorTab.DIFF
                                    else -> DesktopInspectorTab.ARTIFACTS
                                }
                                val lastCandidate = lastInspectorTab?.takeIf { candidate ->
                                    when (candidate) {
                                        DesktopInspectorTab.TOPIC -> state.activeHubSupportsTopics &&
                                            (state.topicsUi.inspectedTopicId != null || state.activeSessionTopic != null)
                                        DesktopInspectorTab.PULL_REQUESTS -> !state.isFamilyMemberRole
                                        DesktopInspectorTab.DIFF -> state.canInspectScopedGitDiff
                                        DesktopInspectorTab.FILES -> state.canBrowseActiveWorkspaceFiles
                                        DesktopInspectorTab.ARTIFACTS -> state.activeSessionId != null
                                    }
                                }
                                val next = lastCandidate ?: fallbackTab
                                when (next) {
                                    DesktopInspectorTab.TOPIC -> {
                                        val tid = state.topicsUi.inspectedTopicId ?: state.activeSessionTopic?.id
                                        if (tid != null) store.topicController.openTopicInspector(tid, state.effectiveActiveHostId)
                                    }
                                    DesktopInspectorTab.DIFF -> store.refreshDiffAndCheckpoints()
                                    DesktopInspectorTab.PULL_REQUESTS -> store.refreshGitHubPrList(autoSelectCurrent = true)
                                    DesktopInspectorTab.FILES -> store.browseDirectory()
                                    DesktopInspectorTab.ARTIFACTS -> store.refreshSessionArtifacts()
                                }
                                activeInspectorTab = next
                            }
                        },
                        onOpenPullRequests = {
                            if (activeInspectorTab == DesktopInspectorTab.PULL_REQUESTS) {
                                activeInspectorTab = null
                            } else {
                                store.refreshGitHubPrList(autoSelectCurrent = true)
                                activeInspectorTab = DesktopInspectorTab.PULL_REQUESTS
                            }
                        },
                        onOpenActiveTopic = {
                            val activeTopic = state.activeSessionTopic
                            if (activeTopic != null) {
                                if (activeInspectorTab == DesktopInspectorTab.TOPIC && state.topicsUi.inspectedTopicId == activeTopic.id) {
                                    activeInspectorTab = null
                                } else {
                                    store.topicController.openTopicInspector(activeTopic.id, state.effectiveActiveHostId)
                                    activeInspectorTab = DesktopInspectorTab.TOPIC
                                }
                            }
                        },
                        onSelectSession = { sid ->
                            store.selectSession(sid)
                            focusComposerNonce++
                        },
                        onSelectSessionOnHost = { sid, hostId ->
                            store.selectSession(sid, hostId)
                            focusComposerNonce++
                        },
                        onNewSession = {
                            store.startNewDraftSession()
                            focusComposerNonce++
                        },
                        onOpenWorkspaceDialog = { showWorkspaceDialog = true },
                        onRenameSession = {
                            if (topActiveSess != null) {
                                renamingSessionId = topActiveSess.id
                                renamingSessionHostId = state.effectiveActiveHostId
                            }
                        },
                        onForkSession = if (
                            topActiveSess != null &&
                            state.connectionStatus == ConnectionStatus.CONNECTED &&
                            state.canForkSession(topActiveSess, state.effectiveActiveHostId)
                        ) {
                            {
                                store.startForkDraft(sessionId = topActiveSess.id, hostId = state.effectiveActiveHostId)
                                focusComposerNonce++
                            }
                        } else {
                            null
                        },
                        onShareSession = rememberShareAction(store, state),
                        onMoveSessionWorkspace = if (topActiveSess != null && state.canMoveActiveSessionWorkspace && topActiveSess.worktree == null) {
                            {
                                movingSessionId = topActiveSess.id
                                movingSessionHostId = state.effectiveActiveHostId
                            }
                        } else {
                            null
                        },
                        onAssignSessionTopic = if (topActiveSess != null && state.activeHubSupportsTopics) {
                            { assigningTopicTarget = topActiveSess to state.effectiveActiveHostId }
                        } else {
                            null
                        },
                        onDistillSessionToTopic = if (
                            topActiveSess != null &&
                            state.activeHubSupportsTopics &&
                            state.topicsForHost(state.effectiveActiveHostId).isNotEmpty()
                        ) {
                            {
                                store.topicController.openDistillDialog(
                                    sessionId = topActiveSess.id,
                                    hostId = state.effectiveActiveHostId,
                                    targetTopicId = state.activeSessionTopic?.id,
                                )
                            }
                        } else {
                            null
                        },
                        onSyncActiveTopicToSession = if (
                            topActiveSess != null &&
                            state.activeHubSupportsTopics &&
                            state.activeSessionTopic != null
                        ) {
                            {
                                state.activeSessionTopic?.let { topic ->
                                    store.topicController.syncTopicToSession(
                                        topicId = topic.id,
                                        sessionId = topActiveSess.id,
                                        hostId = state.effectiveActiveHostId,
                                    )
                                }
                            }
                        } else {
                            null
                        },
                        onToggleArchiveSession = {
                            if (topActiveSess != null) {
                                store.archiveSession(topActiveSess.id, !topActiveSess.archived)
                            }
                        },
                    )

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 980.dp)
                                .fillMaxSize(),
                        ) {
                        if (state.connectionStatus == ConnectionStatus.RECONNECTING) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Everforest.Bg1,
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.35f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 4.dp),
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

                        WaitingAttentionStrip(
                            snapshot = waitingAttentionSnapshot,
                            onOpenItem = { openWaitingAttentionItem(it) },
                            onMarkAutomationReviewed = { hostId, runId ->
                                store.markAutomationRunReviewed(runId = runId, hostId = hostId)
                            },
                            onReturnToOrigin = { returnToWaitingTriageOrigin() },
                            onDismissReturnOrigin = { waitingTriageOrigin = null },
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                        )

                        ArtifactsQuickBar(
                            state = state,
                            onOpenArtifacts = { artId ->
                                store.refreshSessionArtifacts()
                                if (artId != null) store.openArtifact(artId)
                                activeInspectorTab = DesktopInspectorTab.ARTIFACTS
                            },
                        )

                        val activeSubagents = topActiveSess?.subagents.orEmpty()
                        if (topActiveSess != null && activeSubagents.isNotEmpty()) {
                            SubagentStatusStrip(
                                sessionId = topActiveSess.id,
                                subagents = activeSubagents,
                                onSelectSubagent = store::openSubagentInspector,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                            )
                        }

                        DesktopActiveConversationSection(
                            store = store,
                            state = state,
                            topActiveSess = topActiveSess,
                            activeSubagents = activeSubagents,
                            inSessionFindOpenNonce = inSessionFindOpenNonce,
                            onFocusComposer = { focusComposerNonce++ },
                            onOpenModelPicker = { showModelPicker = true },
                            onOpenInspectorTab = { tab -> activeInspectorTab = tab },
                            onOpenUsageDialog = {
                                store.refreshUsageDashboard()
                                showUsageDialog = true
                            },
                            onToggleTerminal = {
                                terminalController.toggleDock(state)
                                if (terminalController.state.value.isOpen) {
                                    terminalFocusNonce++
                                }
                            },
                            onOpenGlobalSearch = { q -> openGlobalSearchPalette(q) },
                            onApprovalBannerVisibleChanged = { visible -> approvalBannerVisible = visible },
                            onApprovalBannerFocusChanged = { focused ->
                                updateNonComposerFocus(
                                    region = DesktopNonComposerFocusRegion.APPROVAL_BANNER,
                                    wasFocused = approvalBannerHasFocus,
                                    isFocused = focused,
                                    setter = { approvalBannerHasFocus = it },
                                )
                            },
                            modifier = Modifier.weight(1f),
                        )

                        if (!state.promptNoticeText.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Everforest.BoldGold.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 2.dp)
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
                                onRetry = store::retryLastTurn,
                                onDismiss = store::dismissTurnRecoveryBanner,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                            )
                        } else if (!state.promptErrorText.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = Everforest.Red.copy(alpha = 0.12f),
                                border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.4f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 2.dp),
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

                        val runDesktopLocalSlash: (LocalSlashAction) -> Unit = { localAct ->
                            executeLocalSlashAction(
                                action = localAct,
                                state = state,
                                onNewSession = {
                                    store.startNewDraftSession()
                                    focusComposerNonce++
                                },
                                onOpenModelPicker = { showModelPicker = true },
                                onOpenDiff = {
                                    store.refreshDiffAndCheckpoints()
                                    activeInspectorTab = DesktopInspectorTab.DIFF
                                },
                                onOpenFiles = {
                                    store.browseDirectory()
                                    activeInspectorTab = DesktopInspectorTab.FILES
                                },
                                onOpenArtifacts = {
                                    store.refreshSessionArtifacts()
                                    activeInspectorTab = DesktopInspectorTab.ARTIFACTS
                                },
                                onOpenUsage = {
                                    store.refreshUsageDashboard()
                                    showUsageDialog = true
                                },
                                onOpenAutomations = {
                                    store.refreshAutomations()
                                    showAutomationsDialog = true
                                },
                                onToggleTerminal = {
                                    terminalController.toggleDock(state)
                                    if (terminalController.state.value.isOpen) {
                                        terminalFocusNonce++
                                    } else {
                                        terminalFocused = false
                                        focusComposerNonce++
                                    }
                                },
                                onOpenSearch = { q -> openGlobalSearchPalette(q.ifBlank { null }) },
                                onRenameSession = { title ->
                                    val sid = state.activeSessionId
                                    if (sid != null) {
                                        if (!title.isNullOrBlank()) {
                                            store.renameSession(sid, title)
                                            store.showPromptNotice("已将当前会话重命名为「$title」")
                                        } else {
                                            renamingSessionId = sid
                                        }
                                    }
                                },
                                onCompactSession = store::compactActiveSession,
                                onForkSession = { arg ->
                                    store.startForkDraft(initialPromptText = arg)
                                    focusComposerNonce++
                                },
                                onSelectMode = store::selectMode,
                                onSelectEffort = store::selectEffort,
                                onShowNotice = store::showPromptNotice,
                            )
                        }

                        val currentDraftKey = state.activeDraftKey
                        val desktopLastTurnCancelled by remember(store) {
                            store.activeTranscript.map { it.endsWithCancelledTurn }.distinctUntilChanged()
                        }.collectAsState(initial = false)
                        DesktopComposer(
                            state = state,
                            lastTurnCancelled = desktopLastTurnCancelled,
                            draftKey = currentDraftKey,
                            composerFocusRequester = composerFocusRequester,
                            text = promptText,
                            onTextChange = { next ->
                                store.updateSessionDraft(next, expectedDraftKey = currentDraftKey)
                            },
                            onOpenWorkspaceDialog = { showWorkspaceDialog = true },
                            onSwitchDraftTargetHost = store::switchDraftTargetHost,
                            onOpenModelPicker = { showModelPicker = true },
                            onSelectMode = store::selectMode,
                            onRestartWithMode = store::restartCodexTurn,
                            onSend = {
                                val latestState = store.state.value
                                val raw = latestState.activeDraftText
                                val localAct = if (!latestState.composerHasAttachments) {
                                    parseLocalSlashAction(raw, latestState)
                                } else {
                                    null
                                }
                                if (localAct != null) {
                                    store.updateSessionDraft("", updateMentions = false)
                                    runDesktopLocalSlash(localAct)
                                } else {
                                    store.sendPrompt(raw)
                                }
                            },
                            onCancel = store::cancelActiveTurn,
                            onClearQueuedPrompts = store::clearQueuedPrompts,
                            onSendFirstQueuedNow = { store.sendQueuedPromptNow(0) },
                            onPickImage = { store.pickAndAttachImage() },
                            onPickFiles = { store.pickAndAttachFiles() },
                            onPasteClipboardImages = { store.pasteImagesFromClipboard(notifyWhenEmpty = false) },
                            onRemoveImage = store::removeAttachedImage,
                            onRemoveFile = store::removeAttachedFile,
                            onSelectMentionFile = { relPath ->
                                val replaced = replaceTrailingMention(state.activeDraftText, relPath)
                                store.updateSessionDraft(replaced, updateMentions = false)
                                store.dismissMentionSuggestions()
                            },
                            onDismissMention = store::dismissMentionSuggestions,
                            onSelectSlashCommand = { cmd ->
                                val cur = state.activeDraftText
                                val isTypingCommand = extractSlashCommandQuery(cur) != null
                                if (cmd.executeImmediatelyOnSelect) {
                                    val localAct = parseLocalSlashAction("/${cmd.name}", state)
                                    if (localAct != null) {
                                        if (isTypingCommand) {
                                            store.updateSessionDraft("", updateMentions = false)
                                        }
                                        runDesktopLocalSlash(localAct)
                                    }
                                } else if (!cmd.isLocal || isTypingCommand || cur.isBlank()) {
                                    val nextText = if (isTypingCommand || cur.isBlank()) {
                                        "/${cmd.name} "
                                    } else {
                                        "/${cmd.name} ${cur.trimStart()}"
                                    }
                                    store.updateSessionDraft(nextText, updateMentions = false)
                                    focusComposerNonce++
                                }
                            },
                            onToggleTurnGrant = store::toggleTurnGrant,
                            onUpdateTurnGrantSelections = store::setTurnGrantSelections,
                            onOpenForkParent = {
                                state.activeDraftForkOrigin?.let { origin ->
                                    store.selectSession(origin.parentSessionId, origin.parentHostId)
                                }
                            },
                            onClearForkOrigin = store::clearDraftForkOrigin,
                            onToggleForkStrategy = store::setDraftForkStrategy,
                            onPreviewForkMemory = store::openDraftForkMemoryPreview,
                            onSelectDraftTopicIntent = store.topicController::setDraftTopicIntent,
                            onToggleDraftTopicIncludeContext = store.topicController::setDraftTopicIncludeContext,
                            onOpenDraftTopicInspector = {
                                state.activeDraftTopicBinding?.let { b ->
                                    store.topicController.openTopicInspector(b.topicId, b.hostId)
                                    activeInspectorTab = DesktopInspectorTab.TOPIC
                                }
                            },
                            onClearDraftTopicBinding = store.topicController::clearDraftTopicBinding,
                            onOpenPendingTopicSyncInspector = {
                                state.activePendingTopicSync?.let { sync ->
                                    store.topicController.openTopicInspector(sync.topicId, sync.hostId)
                                    activeInspectorTab = DesktopInspectorTab.TOPIC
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
                        )
                        }
                        if (state.appUpdate.showMinimizedProgress) {
                            MinimizedAppUpdateBar(
                                updateState = state.appUpdate,
                                onExpand = store::openAppUpdateDialog,
                                onDismiss = store::dismissMinimizedAppUpdateBar,
                                floating = true,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 10.dp, end = 14.dp),
                            )
                        }
                    }

                    DesktopTerminalDock(
                        controller = terminalController,
                        terminalState = terminalState,
                        consoleState = state,
                        availableHeightDp = (containerHeightDp - DesktopHeaderHeight.value).coerceAtLeast(240f),
                        focusNonce = terminalFocusNonce,
                        onTerminalFocusChanged = { focused ->
                            updateNonComposerFocus(
                                region = DesktopNonComposerFocusRegion.TERMINAL,
                                wasFocused = terminalFocused,
                                isFocused = focused,
                                setter = { terminalFocused = it },
                            )
                        },
                    )
                }

                // ── Right Docked Inspector Pane (Unified Top Chrome Side Drawer) ──
                val inspectorTab = activeInspectorTab
                if (inspectorTab != null && canDockInspector) {
                    DisposableEffect(Unit) {
                        onDispose {
                            inspectorHasFocus = false
                            if (backgroundedFocusRegion == DesktopNonComposerFocusRegion.INSPECTOR) {
                                backgroundedFocusRegion = null
                            }
                        }
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(Everforest.Bg2.copy(alpha = 0.65f)),
                    )
                    DesktopRightInspectorPane(
                        tab = inspectorTab,
                        state = state,
                        onSelectTab = { nextTab ->
                            activeInspectorTab = nextTab
                            when (nextTab) {
                                DesktopInspectorTab.TOPIC -> {
                                    val tid = state.topicsUi.inspectedTopicId ?: state.activeSessionTopic?.id
                                    if (tid != null) {
                                        store.topicController.openTopicInspector(tid, state.effectiveActiveHostId)
                                    }
                                }
                                DesktopInspectorTab.DIFF -> store.refreshDiffAndCheckpoints()
                                DesktopInspectorTab.PULL_REQUESTS -> store.refreshGitHubPrList(autoSelectCurrent = true)
                                DesktopInspectorTab.FILES -> store.browseDirectory()
                                DesktopInspectorTab.ARTIFACTS -> store.refreshSessionArtifacts()
                            }
                        },
                        onClose = { activeInspectorTab = null },
                        onOpenWorkspaceDialog = { showWorkspaceDialog = true },
                        onPrefillRevisePrompt = { title ->
                            store.updateSessionDraft("关于方案《$title》，请调整以下部分：", updateMentions = false)
                        },
                        onEditTopic = { detail ->
                            topicEditorRequest = TopicEditorRequest(
                                hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                                editingTopic = detail,
                            )
                        },
                        onRequestDeleteTopic = { detail ->
                            deletingTopicTarget = detail.toTopicSummary() to (state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId)
                        },
                        onNewSessionInTopic = { topic, intent ->
                            store.topicController.startNewDraftInTopic(
                                topic = topic,
                                hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                                intent = intent,
                            )
                            focusComposerNonce++
                        },
                        store = store,
                        modifier = Modifier.onFocusChanged { fs ->
                            updateNonComposerFocus(
                                region = DesktopNonComposerFocusRegion.INSPECTOR,
                                wasFocused = inspectorHasFocus,
                                isFocused = fs.hasFocus,
                                setter = { inspectorHasFocus = it },
                            )
                        },
                    )
                }
            }

            if (sidebarExpanded || activeDrag != null) {
                DesktopSidebarResizeHandle(
                    sidebarVisible = showSidebar,
                    renderedSidebarWidthDp = renderedSidebarWidthDp,
                    isDragging = activeDrag != null,
                    collapseApproachProgress = collapseApproachProgress,
                    rootLeftPx = workspaceRootLeftPx,
                    onDragStart = { startWidthDp ->
                        sidebarDragState = SidebarResizeDragState(
                            startSavedWidthDp = savedSidebarWidthDp,
                            rawTargetWidthDp = startWidthDp,
                            previewCollapsed = false,
                        )
                    },
                    onDragTargetWidth = { rawTargetWidthDp ->
                        val current = sidebarDragState ?: SidebarResizeDragState(
                            startSavedWidthDp = savedSidebarWidthDp,
                            rawTargetWidthDp = renderedSidebarWidthDp,
                        )
                        sidebarDragState = updateSidebarResizeDrag(
                            current = current,
                            rawTargetWidthDp = rawTargetWidthDp,
                        )
                    },
                    onDragEnd = {
                        val finished = sidebarDragState
                        sidebarDragState = null
                        if (finished != null) {
                            val committed = commitSidebarResizeDrag(
                                drag = finished,
                                maxWidthDp = maxSidebarWidthDp,
                            )
                            sidebarExpanded = committed.expanded
                            savedSidebarWidthDp = committed.persistedWidthDp
                            saveDesktopSidebarWidthDp(committed.persistedWidthDp)
                        }
                    },
                    onDragCancel = {
                        sidebarDragState = null
                    },
                    onDoubleClickReset = {
                        sidebarDragState = null
                        val resetWidth = DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP.coerceIn(
                            DESKTOP_SIDEBAR_MIN_WIDTH_DP,
                            maxSidebarWidthDp,
                        )
                        savedSidebarWidthDp = resetWidth
                        saveDesktopSidebarWidthDp(resetWidth)
                    },
                )
            }

            // Narrow desktop window fallback: render Inspector in DesktopModalFrame instead of mobile sheet
            val modalInspectorTab = activeInspectorTab
            if (modalInspectorTab != null && !canDockInspector) {
                DesktopModalFrame(
                    onDismiss = { activeInspectorTab = null },
                    maxWidth = 760.dp,
                    testTag = "desktop_right_inspector_pane",
                ) {
                    when (modalInspectorTab) {
                        DesktopInspectorTab.TOPIC -> TopicInspectorSheet(
                            topicsUi = state.topicsUi,
                            activeSession = state.activeSession,
                            onRefresh = { store.topicController.refreshInspectedTopic() },
                            onNewSessionInTopic = { topic, intent ->
                                activeInspectorTab = null
                                store.topicController.startNewDraftInTopic(
                                    topic = topic,
                                    hostId = state.topicsUi.inspectedTopicHostId ?: state.effectiveActiveHostId,
                                    intent = intent,
                                )
                                focusComposerNonce++
                            },
                            onOpenSession = { sid ->
                                activeInspectorTab = null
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
                        )
                        DesktopInspectorTab.DIFF -> DiffAndCheckpointsSheet(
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
                                    activeInspectorTab = null
                                }
                            },
                            onFillReviewComments = {
                                if (store.submitDiffReviewComments(sendImmediately = false)) {
                                    activeInspectorTab = null
                                }
                            },
                            onDismissGitError = store::clearGitFeedback,
                            onOpenPullRequests = if (!state.isFamilyMemberRole && state.githubPr.isGitHubReady) {
                                {
                                    store.refreshGitHubPrList(autoSelectCurrent = true)
                                    activeInspectorTab = DesktopInspectorTab.PULL_REQUESTS
                                }
                            } else {
                                null
                            },
                        )
                        DesktopInspectorTab.PULL_REQUESTS -> GitHubPrSheet(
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
                                    activeInspectorTab = null
                                }
                            },
                            onSubmitReview = store::submitGitHubPrReview,
                            onReplyThread = store::replyGitHubReviewThread,
                            onToggleThreadResolved = store::toggleGitHubReviewThreadResolved,
                            onSendThreadsToAgent = { threads, sendNow ->
                                if (store.sendGitHubReviewThreadsToAgent(threads, sendNow)) {
                                    activeInspectorTab = null
                                }
                            },
                            onMergePr = store::mergeGitHubPr,
                            onAddPrDraftComment = store::addPrDraftReviewComment,
                            onUpdatePrDraftComment = store::updatePrDraftReviewComment,
                            onRemovePrDraftComment = store::removePrDraftReviewComment,
                            onClearPrDraftComments = store::clearPrDraftReviewComments,
                            onSendPrDraftCommentsToAgent = { sendNow ->
                                if (store.sendPrDraftReviewCommentsToAgent(sendNow)) {
                                    activeInspectorTab = null
                                }
                            },
                            onDismissFeedback = store::clearGitHubPrFeedback,
                        )
                        DesktopInspectorTab.FILES -> WorkspaceFileTreeSheet(
                            state = state,
                            onNavigateUp = store::navigateUpDirectory,
                            onOpenEntry = store::openEntry,
                            onCloseFile = store::closeOpenedFile,
                            onSelectActiveWorkspaceTab = store::switchBrowseWorkspace,
                            onSwitchWorkspace = {
                                activeInspectorTab = null
                                showWorkspaceDialog = true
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
                        DesktopInspectorTab.ARTIFACTS -> ArtifactsInspectorSheet(
                            state = state,
                            onRefresh = { store.refreshSessionArtifacts() },
                            onOpenArtifact = store::openArtifact,
                            onCloseArtifact = store::closeOpenedArtifact,
                            onApprovePlan = { title ->
                                store.approveAndExecutePlan(title)
                                activeInspectorTab = null
                            },
                            onRevisePlan = { title ->
                                store.updateSessionDraft("关于方案《$title》，请调整以下部分：", updateMentions = false)
                                activeInspectorTab = null
                            },
                        )
                    }
                }
            }
        }

        // ── Native Desktop Modal Dialogs (Zero Mobile ModalBottomSheets!) ──
        if (showGlobalSearchDialog) {
            DesktopSearchDialog(
                state = state,
                openNonce = globalSearchOpenNonce,
                onSearch = { q, eng, role, curWs, archived, immediate ->
                    if (isShareLink(q)) showGlobalSearchDialog = false
                    store.searchConversations(
                        query = q,
                        engineFilter = eng,
                        roleFilter = role,
                        scopeCurrentWorkspace = curWs,
                        includeArchived = archived,
                        immediate = immediate,
                    )
                },
                onJumpToHit = { sid, seq ->
                    store.jumpToSearchHit(sid, seq)
                },
                onDismiss = { showGlobalSearchDialog = false },
            )
        }

        if (showModelPicker) {
            DesktopModelPickerDialog(
                state = state,
                onSelectEngineAndModel = { engId, modelSpec, effort ->
                    store.selectEngineAndModel(engId, modelSpec, effort)
                },
                onSelectEffort = store::selectEffort,
                onToggleFavoriteModel = { engId, modelId, providerId ->
                    store.toggleFavoriteModel(engId, modelId, providerId)
                },
                onDismiss = { showModelPicker = false },
            )
        }

        if (showWorkspaceDialog) {
            DesktopModalFrame(
                onDismiss = { showWorkspaceDialog = false },
                maxWidth = 560.dp,
                testTag = "desktop_workspace_dialog",
            ) {
                WorkspacePickerSheet(
                    state = state,
                    onSelectPrimary = { path ->
                        store.selectWorkspace(path)
                        if (state.selectedExtraWorkspaces.isEmpty() && !state.draftUseWorktree) {
                            showWorkspaceDialog = false
                        }
                    },
                    onToggleExtra = store::toggleExtraWorkspace,
                    onToggleUseWorktree = store::setDraftUseWorktree,
                    onChangeWorktreeBranch = store::setDraftWorktreeBranch,
                    onBrowseWorkspaceFiles = { path ->
                        store.switchBrowseWorkspace(path)
                        showWorkspaceDialog = false
                        activeInspectorTab = DesktopInspectorTab.FILES
                    },
                    onStartNewInWorkspace = { path ->
                        store.startNewDraftInWorkspace(path)
                        showWorkspaceDialog = false
                    },
                    onAddDirectory = if (!state.isFamilyMemberRole) {
                        {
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
                                showWorkspaceDialog = false
                                movingSessionId = sess.id
                                movingSessionHostId = state.effectiveActiveHostId
                            }
                        },
                    onDismissWorkspaceFeedback = store::clearWorkspaceActionFeedback,
                    onDone = { showWorkspaceDialog = false },
                )
            }
        }

        if (state.hostDirBrowserOpen) {
            DesktopModalFrame(
                onDismiss = store::closeHostDirectoryBrowser,
                maxWidth = 580.dp,
                testTag = "desktop_host_dir_browser_dialog",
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

        if (showUsageDialog) {
            DesktopModalFrame(
                onDismiss = { showUsageDialog = false },
                maxWidth = 680.dp,
                testTag = "desktop_usage_dialog",
            ) {
                UsageDashboardSheet(
                    state = state,
                    onSelectDays = { days -> store.refreshUsageDashboard(days = days) },
                    onRefresh = { store.refreshUsageDashboard(forceRefresh = true) },
                    onSelectHostScope = store::selectUsageHostScope,
                )
            }
        }

        if (showAutomationsDialog) {
            DesktopModalFrame(
                onDismiss = { showAutomationsDialog = false },
                maxWidth = 760.dp,
                testTag = "desktop_automations_dialog",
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
                        showAutomationsDialog = false
                        store.selectSession(sid, hostId = hostId)
                        focusComposerNonce++
                    },
                    onClearError = store::clearAutomationError,
                )
            }
        }

        if (showSettingsDialog) {
            DesktopSettingsDialog(
                state = state,
                onDismiss = {
                    store.hostServices.clearFeedback()
                    store.clearNotificationFeedback()
                    autoInstallGlobalCliNonce = 0
                    showSettingsDialog = false
                },
                onSwitchHost = store::switchPairedHost,
                onRenameHost = store::renamePairedHost,
                onRemoveHost = store::removePairedHost,
                onPairAnotherHost = store::preparePairAnotherHost,
                onRefreshProviders = store.hostServices::refreshProviders,
                onProbeProviderDraft = store.hostServices::probeProviderDraft,
                onUpsertProvider = store.hostServices::upsertProvider,
                onRemoveProvider = store.hostServices::removeProvider,
                onClearProviderFeedback = store.hostServices::clearProviderFeedback,
                onRefreshBrowser = { store.hostServices.refreshBrowser(it) },
                onSelectBrowser = store.hostServices::selectBrowser,
                onUpsertCustomBrowser = store.hostServices::upsertCustomBrowser,
                onRemoveCustomBrowser = store.hostServices::removeCustomBrowser,
                onClearBrowserFeedback = store.hostServices::clearBrowserFeedback,
                onCheckForUpdates = { store.checkForAppUpdates(manual = true) },
                onOpenAppUpdateDialog = {
                    autoInstallGlobalCliNonce = 0
                    showSettingsDialog = false
                    store.openAppUpdateDialog()
                },
                onCheckHubUpdate = { store.checkForHubUpdate(it, force = true) },
                onApplyHubUpdate = store::applyHubUpdate,
                onCancelHubUpdate = store::cancelHubUpdate,
                onToggleHubAutoUpdate = store::configureHubAutoUpdate,
                onSelectThemeMode = store::setThemeMode,
                sidebarExpanded = sidebarExpanded,
                onExpandSidebar = { expanded ->
                    sidebarDragState = null
                    sidebarExpanded = expanded
                },
                onSelectGrouping = store::setSidebarGroupingMode,
                sidebarWidth = savedSidebarWidthDp,
                onSetSidebarWidth = { width ->
                    savedSidebarWidthDp = width
                    saveDesktopSidebarWidthDp(width)
                },
                onRefreshNotifications = store::refreshNotificationConfig,
                onSetLocalNotificationsEnabled = store::setLocalNotificationsEnabled,
                onSetNotifyFocusedOtherSession = store::setNotifyWhenFocusedOtherSession,
                onRequestLocalNotificationPermission = store::requestLocalNotificationAccess,
                onTestLocalNotification = store::sendLocalNotificationTest,
                onUpdateHubNotificationSettings = store::updateHubNotificationSettings,
                onUpsertHubNotificationChannel = store::upsertHubNotificationChannel,
                onRemoveHubNotificationChannel = store::removeHubNotificationChannel,
                onTestHubNotification = store::testHubNotification,
                autoInstallGlobalCliNonce = autoInstallGlobalCliNonce,
                onLogout = store::logout,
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
            DesktopFilePreviewDialog(
                entry = activePreview,
                canNavigateBack = state.canNavigateBackFilePreview,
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

        if (state.appUpdate.showUpdateDialog) {
            AppUpdateDialog(
                updateState = state.appUpdate,
                onCheckAgain = { store.checkForAppUpdates(manual = true, openDialog = true) },
                onStartUpdate = store::startAppUpdateAction,
                onCancelInstall = store::cancelAppUpdateInstall,
                onOpenReleasePage = store::openLatestReleasePage,
                onDismissVersion = store::dismissAppUpdateReminder,
                onMinimize = store::minimizeAppUpdateDialog,
                onClose = store::closeAppUpdateDialog,
            )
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
        DesktopModalFrame(
            onDismiss = {
                movingSessionId = null
                movingSessionHostId = null
            },
            maxWidth = 560.dp,
            testTag = "desktop_move_session_workspace_dialog",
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

    val editorReq = topicEditorRequest
    if (editorReq != null) {
        DesktopModalFrame(
            onDismiss = { topicEditorRequest = null },
            maxWidth = 560.dp,
            testTag = "desktop_topic_editor_modal",
        ) {
            TopicEditorDialogContent(
                request = editorReq,
                discoveredBriefs = state.topicsUi.discoveredBriefs,
                discoveringBriefs = state.topicsUi.discoveringBriefs,
                busy = state.topicsUi.busy,
                onDiscoverBriefs = { ws -> store.topicController.discoverBriefs(ws, editorReq.hostId) },
                onConfirmCreate = { title, ws, goal, brief, linked ->
                    store.topicController.createTopic(
                        title = title,
                        primaryWorkspace = ws,
                        goal = goal,
                        briefPath = brief,
                        linkedWorkspaces = linked.takeIf { it.isNotEmpty() },
                        bindSessionId = editorReq.promoteSessionId,
                        hostId = editorReq.hostId,
                        onCreated = {
                            topicEditorRequest = null
                            activeInspectorTab = DesktopInspectorTab.TOPIC
                        },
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
                        hostId = editorReq.hostId,
                        onUpdated = { topicEditorRequest = null },
                    )
                },
                onDismiss = { topicEditorRequest = null },
            )
        }
    }

    val assignTarget = assigningTopicTarget
    if (assignTarget != null) {
        val (sess, hostId) = assignTarget
        DesktopModalFrame(
            onDismiss = { assigningTopicTarget = null },
            maxWidth = 520.dp,
            testTag = "desktop_assign_topic_modal",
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
        DesktopModalFrame(
            onDismiss = store.topicController::closeDistillDialog,
            maxWidth = 580.dp,
            testTag = "desktop_distill_topic_modal",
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
                            activeInspectorTab = DesktopInspectorTab.TOPIC
                        },
                    )
                },
                onDismiss = store.topicController::closeDistillDialog,
            )
        }
    }

    val deleteTarget = deletingTopicTarget
    if (deleteTarget != null) {
        val (topic, hostId) = deleteTarget
        DeleteTopicConfirmDialog(
            topicTitle = topic.title,
            onConfirm = {
                deletingTopicTarget = null
                store.topicController.deleteTopic(topic.id, hostId) {
                    if (activeInspectorTab == DesktopInspectorTab.TOPIC && state.topicsUi.inspectedTopicId == topic.id) {
                        activeInspectorTab = null
                    }
                }
            },
            onDismiss = { deletingTopicTarget = null },
        )
    }
    }
}

@Composable
private fun DesktopRightInspectorPane(
    tab: DesktopInspectorTab,
    state: ConsoleUiState,
    onSelectTab: (DesktopInspectorTab) -> Unit,
    onClose: () -> Unit,
    onOpenWorkspaceDialog: () -> Unit,
    onPrefillRevisePrompt: (String) -> Unit,
    onEditTopic: (dev.lework.protocol.TopicDetail) -> Unit = {},
    onRequestDeleteTopic: (dev.lework.protocol.TopicDetail) -> Unit = {},
    onNewSessionInTopic: (TopicSummary, dev.lework.protocol.TopicIntent) -> Unit = { _, _ -> },
    store: ConsoleStore,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Everforest.BgDim,
        contentColor = Everforest.Fg,
        modifier = modifier
            .width(420.dp)
            .fillMaxHeight()
            .testTag("desktop_right_inspector_pane"),
    ) {
        val dragArea = LocalWindowDragArea.current
        Column(modifier = Modifier.fillMaxSize()) {
            dragArea(
                Modifier
                    .fillMaxWidth()
                    .height(DesktopHeaderHeight),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        if (
                            state.activeHubSupportsTopics &&
                            (state.topicsUi.inspectedTopicId != null || state.activeSessionTopic != null || tab == DesktopInspectorTab.TOPIC)
                        ) {
                            val topicAlertDot = (state.topicsUi.inspectedTopic?.p0Count ?: state.activeSessionTopic?.p0Count ?: 0) > 0
                            LeworkIconActionButton(
                                icon = LeworkTopicIcon,
                                tooltip = "专题概览",
                                active = tab == DesktopInspectorTab.TOPIC,
                                activeTint = Everforest.Aqua,
                                showBadgeDot = topicAlertDot,
                                badgeColor = Everforest.SoftRed,
                                size = DesktopControlSize,
                                iconSize = 16.dp,
                                testTag = "inspector_tab_topic",
                                onClick = { onSelectTab(DesktopInspectorTab.TOPIC) },
                            )
                        }
                        if (state.activeSessionId != null) {
                            LeworkIconActionButton(
                                icon = Icons.Rounded.Description,
                                tooltip = "会话产物",
                                shortcut = "⇧⌘A",
                                active = tab == DesktopInspectorTab.ARTIFACTS,
                                activeTint = Everforest.BoldGold,
                                showBadgeDot = state.activeSessionArtifacts.isNotEmpty(),
                                badgeColor = Everforest.BoldGold,
                                size = DesktopControlSize,
                                iconSize = 16.dp,
                                testTag = "inspector_tab_artifacts",
                                onClick = { onSelectTab(DesktopInspectorTab.ARTIFACTS) },
                            )
                        }
                        if (state.canInspectScopedGitDiff) {
                            LeworkIconActionButton(
                                icon = Icons.AutoMirrored.Rounded.CompareArrows,
                                tooltip = if (state.isFamilyMemberRole) "工作区变更" else "代码变更与快照",
                                shortcut = "⇧⌘D",
                                active = tab == DesktopInspectorTab.DIFF,
                                activeTint = Everforest.Green,
                                size = DesktopControlSize,
                                iconSize = 16.5.dp,
                                testTag = "inspector_tab_diff",
                                onClick = { onSelectTab(DesktopInspectorTab.DIFF) },
                            )
                        }
                        if (!state.isFamilyMemberRole && (state.githubPr.isGitHubReady || tab == DesktopInspectorTab.PULL_REQUESTS)) {
                            val prCur = state.githubPr.currentBranchPr
                            val prAlertDot = prCur != null && (
                                prCur.checks.failed > 0 ||
                                    prCur.checks.pending > 0 ||
                                    (prCur.unresolvedThreadCount ?: 0) > 0
                                )
                            val prDotColor = when {
                                prCur != null && prCur.checks.failed > 0 -> Everforest.Red
                                else -> Everforest.BoldGold
                            }
                            LeworkIconActionButton(
                                icon = Icons.AutoMirrored.Rounded.MergeType,
                                tooltip = "GitHub 拉取请求",
                                shortcut = "⇧⌘G",
                                active = tab == DesktopInspectorTab.PULL_REQUESTS,
                                activeTint = Everforest.BoldGold,
                                showBadgeDot = prAlertDot,
                                badgeColor = prDotColor,
                                size = DesktopControlSize,
                                iconSize = 16.5.dp,
                                testTag = "inspector_tab_pull_requests",
                                onClick = { onSelectTab(DesktopInspectorTab.PULL_REQUESTS) },
                            )
                        }
                        if (state.canBrowseActiveWorkspaceFiles) {
                            LeworkIconActionButton(
                                icon = Icons.Rounded.FolderOpen,
                                tooltip = "工作区文件",
                                active = tab == DesktopInspectorTab.FILES,
                                activeTint = Everforest.Aqua,
                                size = DesktopControlSize,
                                iconSize = 16.dp,
                                testTag = "inspector_tab_files",
                                onClick = { onSelectTab(DesktopInspectorTab.FILES) },
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = when (tab) {
                                DesktopInspectorTab.TOPIC -> "专题概览"
                                DesktopInspectorTab.ARTIFACTS -> "会话产物"
                                DesktopInspectorTab.DIFF -> if (state.isFamilyMemberRole) "工作区变更" else "代码变更与快照"
                                DesktopInspectorTab.PULL_REQUESTS -> "GitHub 拉取请求"
                                DesktopInspectorTab.FILES -> "工作区文件"
                            },
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                    }

                    // Mirrors `topbar_btn_inspector` at the exact same far top-right window pixel.
                    LeworkIconActionButton(
                        icon = LeworkPanelRightIcon,
                        tooltip = "收起右侧面板",
                        active = true,
                        activeTint = Everforest.Fg,
                        size = DesktopControlSize,
                        iconSize = 16.dp,
                        testTag = "desktop_inspector_close_btn",
                        onClick = onClose,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 6.dp),
            ) {
                when (tab) {
                    DesktopInspectorTab.TOPIC -> TopicInspectorSheet(
                        topicsUi = state.topicsUi,
                        activeSession = state.activeSession,
                        onRefresh = { store.topicController.refreshInspectedTopic() },
                        onNewSessionInTopic = onNewSessionInTopic,
                        onOpenSession = { sid ->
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
                        },
                        onOpenBriefFile = { path ->
                            store.openLinkedFilePreview(rawTarget = path, baseDirectory = null)
                        },
                        onEditTopic = onEditTopic,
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
                        onRequestDeleteTopic = onRequestDeleteTopic,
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
                        showHeaderTitle = false,
                    )
                    DesktopInspectorTab.DIFF -> DiffAndCheckpointsSheet(
                        state = state,
                        onSelectWorkspace = store::switchDiffWorkspace,
                        onRefresh = { store.refreshDiffAndCheckpoints() },
                        onOpenFileDiff = store::openGitDiff,
                        onCloseDiff = store::closeGitDiff,
                        onCreateCheckpoint = store::createManualCheckpoint,
                        onRestoreCheckpoint = store::restoreCheckpoint,
                        showHeaderTitle = false,
                        fillHeight = true,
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
                        onSendReviewComments = { store.submitDiffReviewComments(sendImmediately = true) },
                        onFillReviewComments = { store.submitDiffReviewComments(sendImmediately = false) },
                        onDismissGitError = store::clearGitFeedback,
                        onOpenPullRequests = if (!state.isFamilyMemberRole && state.githubPr.isGitHubReady) {
                            { onSelectTab(DesktopInspectorTab.PULL_REQUESTS) }
                        } else {
                            null
                        },
                    )
                    DesktopInspectorTab.PULL_REQUESTS -> GitHubPrSheet(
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
                            store.sendCiFailureToAgent(check, log, sendNow)
                        },
                        onSubmitReview = store::submitGitHubPrReview,
                        onReplyThread = store::replyGitHubReviewThread,
                        onToggleThreadResolved = store::toggleGitHubReviewThreadResolved,
                        onSendThreadsToAgent = { threads, sendNow ->
                            store.sendGitHubReviewThreadsToAgent(threads, sendNow)
                        },
                        onMergePr = store::mergeGitHubPr,
                        onAddPrDraftComment = store::addPrDraftReviewComment,
                        onUpdatePrDraftComment = store::updatePrDraftReviewComment,
                        onRemovePrDraftComment = store::removePrDraftReviewComment,
                        onClearPrDraftComments = store::clearPrDraftReviewComments,
                        onSendPrDraftCommentsToAgent = { sendNow ->
                            store.sendPrDraftReviewCommentsToAgent(sendNow)
                        },
                        onDismissFeedback = store::clearGitHubPrFeedback,
                        showHeaderTitle = false,
                        fillHeight = true,
                    )
                    DesktopInspectorTab.FILES -> WorkspaceFileTreeSheet(
                        state = state,
                        onNavigateUp = store::navigateUpDirectory,
                        onOpenEntry = store::openEntry,
                        onCloseFile = store::closeOpenedFile,
                        onSelectActiveWorkspaceTab = store::switchBrowseWorkspace,
                        onSwitchWorkspace = onOpenWorkspaceDialog,
                        onCreateDirectory = if (state.canCreateWorkspaceSubdirectory) {
                            { parent, name, onDone ->
                                store.createWorkspaceSubdirectory(parent, name, onDone)
                            }
                        } else {
                            null
                        },
                        onRetryFs = store::retryLastFsOperation,
                    )
                    DesktopInspectorTab.ARTIFACTS -> ArtifactsInspectorSheet(
                        state = state,
                        onRefresh = { store.refreshSessionArtifacts() },
                        onOpenArtifact = store::openArtifact,
                        onCloseArtifact = store::closeOpenedArtifact,
                        onApprovePlan = { title -> store.approveAndExecutePlan(title) },
                        onRevisePlan = onPrefillRevisePrompt,
                        showHeaderTitle = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopActiveConversationSection(
    store: ConsoleStore,
    state: ConsoleUiState,
    topActiveSess: dev.lework.protocol.SessionMeta?,
    activeSubagents: List<dev.lework.protocol.SubagentSummary>,
    inSessionFindOpenNonce: Int,
    onFocusComposer: () -> Unit,
    onOpenModelPicker: () -> Unit,
    onOpenInspectorTab: (DesktopInspectorTab) -> Unit,
    onOpenUsageDialog: () -> Unit,
    onToggleTerminal: () -> Unit = {},
    onOpenGlobalSearch: (String?) -> Unit,
    onApprovalBannerVisibleChanged: (Boolean) -> Unit = {},
    onApprovalBannerFocusChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    // Isolated transcript subscription: streaming token deltas recompose ONLY this region,
    // leaving DesktopSidebar, DesktopWorkspaceHeader, and DesktopComposer at 0 recompositions.
    val transcript by store.activeTranscript.collectAsState()
    val activeKey = state.activeSessionId ?: "draft"
    val latestOnApprovalBannerVisibleChanged by rememberUpdatedState(onApprovalBannerVisibleChanged)
    val latestOnApprovalBannerFocusChanged by rememberUpdatedState(onApprovalBannerFocusChanged)

    DisposableEffect(Unit) {
        onDispose {
            latestOnApprovalBannerVisibleChanged(false)
            latestOnApprovalBannerFocusChanged(false)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val approvalMaxHeight = computeInlineApprovalMaxHeight(maxHeight)
        Column(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (state.activeSessionId == null && transcript.items.isEmpty()) {
                val activeForkOrigin = state.activeDraftForkOrigin
                if (activeForkOrigin != null) {
                    ForkDraftEmptyState(
                        state = state,
                        origin = activeForkOrigin,
                        onOpenParent = {
                            store.selectSession(activeForkOrigin.parentSessionId, activeForkOrigin.parentHostId)
                        },
                        onPreviewMemory = store::openDraftForkMemoryPreview,
                        onClear = store::clearDraftForkOrigin,
                    )
                } else {
                CalmHomeEmptyState(
                    state = state,
                    onOpenRunningSession = store::selectSession,
                    onQuickPrompt = { starter ->
                        val localAct = parseLocalSlashAction(starter, state)
                        if (localAct != null) {
                            executeLocalSlashAction(
                                action = localAct,
                                state = state,
                                onNewSession = {
                                    store.startNewDraftSession()
                                    onFocusComposer()
                                },
                                onOpenModelPicker = onOpenModelPicker,
                                onOpenDiff = {
                                    store.refreshDiffAndCheckpoints()
                                    onOpenInspectorTab(DesktopInspectorTab.DIFF)
                                },
                                onOpenFiles = {
                                    store.browseDirectory()
                                    onOpenInspectorTab(DesktopInspectorTab.FILES)
                                },
                                onOpenArtifacts = {
                                    store.refreshSessionArtifacts()
                                    onOpenInspectorTab(DesktopInspectorTab.ARTIFACTS)
                                },
                                onOpenUsage = onOpenUsageDialog,
                                onToggleTerminal = onToggleTerminal,
                                onOpenSearch = { q -> onOpenGlobalSearch(q.ifBlank { null }) },
                                onRenameSession = {},
                                onSelectMode = store::selectMode,
                                onSelectEffort = store::selectEffort,
                                onShowNotice = store::showPromptNotice,
                            )
                        } else {
                            store.updateSessionDraft(starter, updateMentions = false)
                            onFocusComposer()
                        }
                    },
                )
                }
            } else if (
                state.activeSessionId != null &&
                transcript.items.isEmpty() &&
                state.loadingSessionId == state.activeSessionId
            ) {
                ConversationLoadingSkeleton(title = topActiveSess?.title)
            } else {
                val sessRunning = topActiveSess != null &&
                    (topActiveSess.state == SessionState.RUNNING || topActiveSess.state == SessionState.WAITING_PERMISSION)
                val planArtifact = state.activeSessionArtifacts.firstOrNull {
                    it.actionable || it.kind == dev.lework.protocol.ArtifactKind.PLAN
                }
                val awaitingPlanApproval = !sessRunning && (
                    state.selectedMode == SessionMode.PLAN ||
                        (planArtifact != null &&
                            topActiveSess?.state == SessionState.IDLE &&
                            transcript.planEntries.isNotEmpty() &&
                            transcript.planEntries.all { it.status == "pending" })
                )
                key(activeKey) {
                    ConversationStreamView(
                        sessionKey = activeKey,
                        activeSession = topActiveSess,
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
                        onDismissKeyboard = {},
                        showInlineErrorRetry = state.turnRecoveryBanner == null,
                        onRetryLastTurn = store::retryLastTurn,
                        onOpenPlanArtifact = planArtifact?.let { art ->
                            {
                                store.openArtifact(art.id)
                                onOpenInspectorTab(DesktopInspectorTab.ARTIFACTS)
                            }
                        },
                        onApprovePlan = if (awaitingPlanApproval) {
                            { store.approveAndExecutePlan(planArtifact?.title) }
                        } else {
                            null
                        },
                        subagents = activeSubagents,
                        onOpenSubagent = store::openSubagentInspector,
                        onOpenParentSession = { parentId ->
                            store.selectSession(parentId, state.effectiveActiveHostId)
                        },
                        pendingJumpSeq = state.pendingJumpSeq,
                        pendingJumpNonce = state.pendingJumpNonce,
                        highlightedSeq = state.highlightedSeq,
                        highlightedQuery = state.highlightedQuery,
                        keepHighlightPersistent = state.inSessionFindOpen,
                        onJumpHandled = store::consumePendingJump,
                        onClearHighlight = store::clearHighlightedSeq,
                        onJumpToLatest = { store.jumpBackToLatest(activeKey) },
                    )
                }
            }
            if (state.inSessionFindOpen && state.activeSessionId != null) {
                DesktopInSessionFindBar(
                    state = state,
                    openNonce = inSessionFindOpenNonce,
                    onQueryChange = { q -> store.updateInSessionFindQuery(q) },
                    onPrevMatch = { store.navigateInSessionFind(-1) },
                    onNextMatch = { store.navigateInSessionFind(+1) },
                    onClose = store::closeInSessionFind,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 10.dp, end = 16.dp),
                )
            }
        }

        val pendingPerm = transcript.pendingPermissions
            .lastOrNull { it.sessionId == state.activeSessionId }
            ?: if (topActiveSess?.state == SessionState.WAITING_PERMISSION) {
                AgentEvent.PermissionRequested(
                    seq = transcript.lastSeq,
                    sessionId = topActiveSess.id,
                    ts = 0L,
                    requestId = "fallback_waiting_${topActiveSess.id}",
                    title = "正在等待你的确认\n正在同步操作选项，若未显示按钮请点击右侧刷新或回主机终端确认。",
                    options = emptyList(),
                )
            } else {
                null
            }
        val approvalBannerShown = pendingPerm != null
        LaunchedEffect(approvalBannerShown) {
            latestOnApprovalBannerVisibleChanged(approvalBannerShown)
            if (!approvalBannerShown) {
                latestOnApprovalBannerFocusChanged(false)
            }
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
                modifier = Modifier.onFocusChanged { fs ->
                    latestOnApprovalBannerFocusChanged(fs.hasFocus)
                },
            )
        }

        if (state.activeSessionId != null) {
            SessionContextStatusStrip(
                sessionUsage = state.activeSessionUsage?.takeIf { it.sessionId == state.activeSessionId },
                fallbackInputTokens = transcript.inputTokens,
                fallbackOutputTokens = transcript.outputTokens,
                onClick = onOpenUsageDialog,
            )
        }
        }
    }
}
