package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.EngineKind
import dev.lework.protocol.SessionState
import dev.lework.protocol.TerminalTargetKind
import dev.lework.store.ConsoleUiState
import dev.lework.terminal.DESKTOP_TERMINAL_MAX_HEIGHT_FRACTION
import dev.lework.terminal.DESKTOP_TERMINAL_MIN_HEIGHT_DP
import dev.lework.terminal.DesktopTerminalController
import dev.lework.terminal.DesktopTerminalUiState
import dev.lework.terminal.TerminalTabItem
import dev.lework.ui.EngineGlyphIcon
import dev.lework.ui.Everforest
import dev.lework.ui.ExternalAppOpenerButton
import dev.lework.ui.ExternalTextSelectionMode
import dev.lework.ui.ModalEscapeEffect
import dev.lework.ui.isLocalHubHost
import dev.lework.ui.rememberImeSafeTextFieldSync
import dev.lework.ui.shortEngineLabel

@Composable
internal fun DesktopTerminalDock(
    controller: DesktopTerminalController,
    terminalState: DesktopTerminalUiState,
    consoleState: ConsoleUiState,
    availableHeightDp: Float,
    focusNonce: Int,
    onTerminalFocusChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!terminalState.isOpen) return

    val density = LocalDensity.current
    val maxDockHeightDp = (availableHeightDp * DESKTOP_TERMINAL_MAX_HEIGHT_FRACTION)
        .coerceAtLeast(DESKTOP_TERMINAL_MIN_HEIGHT_DP)
    val renderedHeight: Dp = if (terminalState.isMaximized) {
        maxDockHeightDp.dp
    } else {
        terminalState.dockHeightDp.coerceIn(DESKTOP_TERMINAL_MIN_HEIGHT_DP, maxDockHeightDp).dp
    }

    var localFocusNonce by remember { mutableIntStateOf(0) }
    val activeTab = terminalState.activeTab
    val activeRuntime = controller.runtimeFor(activeTab?.localTabId)

    ModalEscapeEffect(
        enabled = terminalState.findOpen,
        onDismiss = {
            controller.closeFind()
            localFocusNonce++
        },
    )

    DisposableEffect(Unit) {
        onDispose {
            onTerminalFocusChanged(false)
        }
    }

    val activeSess = consoleState.activeSession?.takeIf { it.id == consoleState.activeSessionId }
    val activeSessEngine = activeSess?.let { s -> consoleState.engines.firstOrNull { it.id == s.engineId } }
    val canAttachEngineCli = activeSess != null &&
        (activeSess.engineId in setOf("claude", "agy", "codex", "dsh") || activeSessEngine?.kind == EngineKind.CLI) &&
        terminalState.tabs.none {
            it.running &&
                it.sessionId == activeSess.id &&
                (it.targetKind == TerminalTargetKind.ENGINE_CLI || it.targetKind == TerminalTargetKind.TMUX_ATTACH)
        }
    val sessionBusy = activeSess != null &&
        (activeSess.state == SessionState.RUNNING || activeSess.state == SessionState.WAITING_PERMISSION)

    Surface(
        color = Everforest.BgDim,
        contentColor = Everforest.Fg,
        modifier = modifier
            .fillMaxWidth()
            .height(renderedHeight)
            .testTag("desktop_terminal_dock"),
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ── Top Vertical Resize Handle ──
            val dragHover = remember { MutableInteractionSource() }
            val isDragHovered by dragHover.collectIsHoveredAsState()
            val currentDockHeight by rememberUpdatedState(terminalState.dockHeightDp)
            val currentMaxHeight by rememberUpdatedState(maxDockHeightDp)

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .hoverable(dragHover)
                    .pointerHoverIcon(desktopVerticalResizePointerIcon())
                    .pointerInput(Unit) {
                        var dragHeight = currentDockHeight
                        detectVerticalDragGestures(
                            onDragStart = {
                                dragHeight = currentDockHeight
                            },
                            onVerticalDrag = { change, dragAmountPx ->
                                change.consume()
                                val deltaDp = dragAmountPx / density.density
                                dragHeight = (dragHeight - deltaDp).coerceIn(
                                    DESKTOP_TERMINAL_MIN_HEIGHT_DP,
                                    currentMaxHeight,
                                )
                                controller.updateDockHeightDp(dragHeight, currentMaxHeight)
                            },
                        )
                    }
                    .testTag("desktop_terminal_resize_handle"),
                contentAlignment = Alignment.TopCenter,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (isDragHovered) 2.dp else 1.dp)
                        .background(
                            if (isDragHovered) {
                                Everforest.CodeGreen.copy(alpha = 0.7f)
                            } else {
                                Everforest.Bg2.copy(alpha = 0.85f)
                            },
                        ),
                )
            }

            // ── Terminal Header Chrome (Tabs + Engine Handoff + Search / Actions) ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .background(Everforest.Bg0)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (tab in terminalState.tabs) {
                        TerminalTabChip(
                            tab = tab,
                            selected = tab.localTabId == activeTab?.localTabId,
                            showHostBadge = consoleState.isMultiHostActive && tab.hostDisplayName.isNotBlank(),
                            onSelect = {
                                controller.selectTab(tab.localTabId)
                                localFocusNonce++
                            },
                            onClose = { controller.closeTab(tab.localTabId) },
                        )
                    }

                    LeworkIconActionButton(
                        icon = Icons.Rounded.Add,
                        tooltip = "新建工作区终端",
                        shortcut = "⌘T",
                        size = 26.dp,
                        iconSize = 15.dp,
                        testTag = "desktop_terminal_new_shell_btn",
                        onClick = {
                            controller.openFreshShellTab(consoleState)
                            localFocusNonce++
                        },
                    )

                    if (canAttachEngineCli) {
                        val engineName = shortEngineLabel(activeSess.engineId)
                        LeworkTooltip(
                            label = if (sessionBusy) {
                                "当前对话正在生成回复，结束后可切入 $engineName 交互终端"
                            } else {
                                "在内置终端中续连当前 $engineName 对话"
                            },
                        ) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = if (sessionBusy) Everforest.Bg1 else Everforest.BgGreen.copy(alpha = 0.72f),
                                border = BorderStroke(
                                    0.8.dp,
                                    if (sessionBusy) Everforest.Bg3 else Everforest.CodeGreen.copy(alpha = 0.45f),
                                ),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .clickable(enabled = !sessionBusy && !terminalState.opening) {
                                        controller.openEngineTaskTab(consoleState)
                                        localFocusNonce++
                                    }
                                    .testTag("desktop_terminal_open_engine_btn"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    EngineGlyphIcon(engineId = activeSess.engineId, size = 12.dp)
                                    Text(
                                        text = if (sessionBusy) "等待生成后切入 $engineName" else "切入 $engineName 终端",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (sessionBusy) Everforest.CommentGrey else Everforest.CodeGreen,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.width(8.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    val targetPath = activeTab?.cwd?.takeIf { it.isNotBlank() }.orEmpty()
                    if (targetPath.isNotBlank() && isLocalHubHost(consoleState)) {
                        ExternalAppOpenerButton(
                            targetPath = targetPath,
                            isLocalHost = true,
                            compact = false,
                            testTag = "desktop_terminal_btn_external_app",
                        )
                    }

                    LeworkIconActionButton(
                        icon = Icons.Rounded.Search,
                        tooltip = "在终端输出中查找",
                        shortcut = "⌘F",
                        active = terminalState.findOpen,
                        activeTint = Everforest.BoldGold,
                        size = 26.dp,
                        iconSize = 15.dp,
                        enabled = activeTab != null,
                        testTag = "desktop_terminal_btn_find",
                        onClick = {
                            if (terminalState.findOpen) {
                                controller.closeFind()
                                localFocusNonce++
                            } else {
                                controller.openFind()
                            }
                        },
                    )

                    LeworkIconActionButton(
                        icon = Icons.Rounded.CleaningServices,
                        tooltip = "清空屏幕",
                        shortcut = "⌘K",
                        size = 26.dp,
                        iconSize = 14.5.dp,
                        enabled = activeTab != null,
                        testTag = "desktop_terminal_btn_clear",
                        onClick = {
                            activeTab?.let { controller.clearActiveScreen(it.localTabId) }
                            localFocusNonce++
                        },
                    )

                    LeworkIconActionButton(
                        icon = if (terminalState.isMaximized) {
                            Icons.Rounded.CloseFullscreen
                        } else {
                            Icons.Rounded.OpenInFull
                        },
                        tooltip = if (terminalState.isMaximized) "还原终端面板高度" else "最大化终端面板",
                        size = 26.dp,
                        iconSize = 14.dp,
                        testTag = "desktop_terminal_btn_maximize",
                        onClick = controller::toggleMaximized,
                    )

                    LeworkIconActionButton(
                        icon = Icons.Rounded.KeyboardArrowDown,
                        tooltip = "收起终端面板（后台保持运行）",
                        shortcut = "⌃`",
                        size = 26.dp,
                        iconSize = 17.dp,
                        testTag = "desktop_terminal_btn_collapse",
                        onClick = controller::collapseDock,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(Everforest.Bg2.copy(alpha = 0.65f)),
            )

            // ── Non-blocking Inline Error Strip ──
            if (!terminalState.errorText.isNullOrBlank()) {
                Surface(
                    color = Everforest.Red.copy(alpha = 0.14f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("desktop_terminal_error_banner"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = Everforest.Red,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = terminalState.errorText,
                            fontSize = 12.sp,
                            color = Everforest.Fg,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "新建工作区终端",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.CodeGreen,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .clickable { controller.openFreshShellTab(consoleState) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "关闭错误提示",
                            tint = Everforest.CommentGrey,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable(onClick = controller::dismissError),
                        )
                    }
                }
            }

            // ── Active Terminal Canvas + Floating Find Bar ──
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Everforest.BgDim),
            ) {
                if (activeTab != null && activeRuntime != null) {
                    DesktopTerminalCanvas(
                        localTabId = activeTab.localTabId,
                        runtime = activeRuntime,
                        renderTick = terminalState.renderTick,
                        fontSizeSp = terminalState.fontSizeSp,
                        findOpen = terminalState.findOpen,
                        findMatches = terminalState.findMatches,
                        activeFindIndex = terminalState.activeFindIndex,
                        focusRequestNonce = focusNonce + localFocusNonce,
                        onFocusStateChanged = onTerminalFocusChanged,
                        onSendInput = { text -> controller.sendInput(activeTab.localTabId, text) },
                        onPaste = { controller.pasteFromClipboard(activeTab.localTabId) },
                        onCopySelection = { controller.copySelectionToClipboard(activeTab.localTabId) },
                        onClearScreen = { controller.clearActiveScreen(activeTab.localTabId) },
                        onOpenFind = controller::openFind,
                        onNewShellTab = { controller.openFreshShellTab(consoleState) },
                        onToggleDock = controller::collapseDock,
                        onZoom = controller::adjustFontSize,
                        onGridResize = { cols, rows -> controller.updateGridSize(activeTab.localTabId, cols, rows) },
                        onScrollByLines = { delta -> controller.scrollByLines(activeTab.localTabId, delta) },
                        onScrollToBottom = { controller.scrollToOffset(activeTab.localTabId, 0) },
                        onSelectionChange = { s, e -> controller.updateSelection(activeTab.localTabId, s, e) },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else if (terminalState.opening) {
                    Row(
                        modifier = Modifier.align(Alignment.Center),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            color = Everforest.CodeGreen,
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = "正在连接主机终端…",
                            fontSize = 12.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "当前暂无打开的终端标签页",
                            fontSize = 12.5.sp,
                            color = Everforest.CommentGrey,
                        )
                        Surface(
                            shape = RoundedCornerShape(7.dp),
                            color = Everforest.Bg1,
                            border = BorderStroke(1.dp, Everforest.Bg3),
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .clickable { controller.openFreshShellTab(consoleState) },
                        ) {
                            Text(
                                text = "＋ 新建工作区终端",
                                fontSize = 12.sp,
                                color = Everforest.CodeGreen,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            )
                        }
                    }
                }

                if (terminalState.findOpen) {
                    DesktopTerminalFindBar(
                        query = terminalState.findQuery,
                        matchCount = terminalState.findMatches.size,
                        activeIndex = terminalState.activeFindIndex,
                        onQueryChange = controller::updateFindQuery,
                        onPrev = { controller.navigateFindMatch(-1) },
                        onNext = { controller.navigateFindMatch(+1) },
                        onClose = {
                            controller.closeFind()
                            localFocusNonce++
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 8.dp, end = 14.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun TerminalTabChip(
    tab: TerminalTabItem,
    selected: Boolean,
    showHostBadge: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val bgColor = when {
        selected -> Everforest.Bg2
        hovered -> Everforest.Bg1
        else -> Color.Transparent
    }
    val borderColor = if (selected) Everforest.Bg3 else Color.Transparent

    LeworkTooltip(
        label = tab.displayTitle,
        subtitle = listOfNotNull(
            tab.commandPreview?.takeIf { it.isNotBlank() },
            tab.cwd.takeIf { it.isNotBlank() },
        ).joinToString(" · "),
    ) {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = bgColor,
            border = BorderStroke(0.8.dp, borderColor),
            modifier = Modifier
                .height(26.dp)
                .clip(RoundedCornerShape(6.dp))
                .hoverable(hoverSource)
                .clickable(interactionSource = hoverSource, indication = null, onClick = onSelect)
                .testTag("desktop_terminal_tab_${tab.localTabId}"),
        ) {
            Row(
                modifier = Modifier.padding(start = 8.dp, end = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                if (tab.targetKind != TerminalTargetKind.SHELL && !tab.engineId.isNullOrBlank()) {
                    EngineGlyphIcon(engineId = tab.engineId, size = 12.5.dp)
                } else {
                    Icon(
                        imageVector = Icons.Rounded.Terminal,
                        contentDescription = null,
                        tint = if (selected) Everforest.CodeGreen else Everforest.CommentGrey,
                        modifier = Modifier.size(13.dp),
                    )
                }

                Box(
                    modifier = Modifier
                        .size(5.5.dp)
                        .clip(CircleShape)
                        .background(
                            if (tab.running) Everforest.CodeGreen else Everforest.Grey0,
                        ),
                )

                if (showHostBadge) {
                    Text(
                        text = tab.hostDisplayName,
                        fontSize = 10.sp,
                        color = Everforest.Aqua,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 72.dp),
                    )
                }

                Text(
                    text = tab.displayTitle,
                    fontSize = 11.5.sp,
                    fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
                    color = if (selected) Everforest.BoldFg else Everforest.Grey2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp),
                )

                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭终端标签页",
                    tint = if (hovered || selected) Everforest.Grey2 else Everforest.Grey0,
                    modifier = Modifier
                        .size(14.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .clickable(onClick = onClose)
                        .padding(1.dp)
                        .testTag("desktop_terminal_tab_close_${tab.localTabId}"),
                )
            }
        }
    }
}

@Composable
private fun DesktopTerminalFindBar(
    query: String,
    matchCount: Int,
    activeIndex: Int,
    onQueryChange: (String) -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val findSync = rememberImeSafeTextFieldSync(
        externalText = query,
        initialSelectionMode = ExternalTextSelectionMode.SelectAll,
        externalSelectionMode = ExternalTextSelectionMode.CursorAtEnd,
    )
    val fieldValue = findSync.fieldValue

    LaunchedEffect(Unit) {
        withFrameNanos {}
        runCatching { focusRequester.requestFocus() }
    }

    val humanIdx = if (matchCount > 0) (activeIndex.coerceIn(0, matchCount - 1) + 1) else 0

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        shadowElevation = 10.dp,
        modifier = modifier
            .widthIn(min = 280.dp, max = 360.dp)
            .testTag("desktop_terminal_find_bar")
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || findSync.fieldValue.composition != null) {
                    return@onPreviewKeyEvent false
                }
                when (ev.key) {
                    Key.Escape -> {
                        onClose()
                        true
                    }
                    Key.Enter, Key.NumPadEnter -> {
                        if (ev.isShiftPressed) onPrev() else onNext()
                        true
                    }
                    else -> false
                }
            },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = "终端内查找",
                tint = Everforest.BoldGold,
                modifier = Modifier.size(14.dp),
            )
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (fieldValue.text.isEmpty()) {
                    Text(
                        text = "查找终端输出…",
                        fontSize = 11.5.sp,
                        color = Everforest.Grey0,
                        maxLines = 1,
                    )
                }
                BasicTextField(
                    value = fieldValue,
                    onValueChange = { next ->
                        if (findSync.onLocalValueChange(next)) {
                            onQueryChange(next.text)
                        }
                    },
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Fg,
                    ),
                    cursorBrush = SolidColor(Everforest.BoldGold),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .testTag("desktop_terminal_find_input"),
                )
            }
            if (fieldValue.text.isNotBlank()) {
                Text(
                    text = if (matchCount > 0) "$humanIdx/$matchCount" else "无匹配",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = if (matchCount > 0) Everforest.BoldGold else Everforest.CommentGrey,
                    modifier = Modifier.testTag("desktop_terminal_find_counter"),
                )
            }
            LeworkIconActionButton(
                icon = Icons.Rounded.KeyboardArrowUp,
                tooltip = "上一处匹配",
                shortcut = "⇧↵",
                size = 22.dp,
                iconSize = 15.dp,
                enabled = matchCount > 0,
                testTag = "desktop_terminal_find_prev",
                onClick = onPrev,
            )
            LeworkIconActionButton(
                icon = Icons.Rounded.KeyboardArrowDown,
                tooltip = "下一处匹配",
                shortcut = "↵",
                size = 22.dp,
                iconSize = 15.dp,
                enabled = matchCount > 0,
                testTag = "desktop_terminal_find_next",
                onClick = onNext,
            )
            LeworkIconActionButton(
                icon = Icons.Rounded.Close,
                tooltip = "关闭查找",
                shortcut = "Esc",
                size = 22.dp,
                iconSize = 13.dp,
                testTag = "desktop_terminal_find_close",
                onClick = onClose,
            )
        }
    }
}
