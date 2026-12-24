package dev.lework.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.window.WindowDraggableArea
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.lework.platform.DesktopNotificationDispatcher
import dev.lework.platform.JvmDesktopRuntime
import dev.lework.platform.appVersionLabel
import dev.lework.platform.logRuntimeEvent
import dev.lework.platform.runtimeLogFilePath
import dev.lework.store.ConsoleStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import dev.lework.ui.ConsoleApp
import dev.lework.ui.LocalModalEscapeDispatcher
import dev.lework.ui.ModalEscapeDispatcher
import dev.lework.ui.rememberLeworkBrandPainter
import java.awt.Desktop
import java.awt.Dimension
import java.awt.Taskbar
import dev.lework.ui.desktop.LocalWindowChromeLeadingInset
import dev.lework.ui.desktop.LocalWindowDragArea
import dev.lework.ui.desktop.LocalMacDesktop
import java.awt.Frame
import java.awt.desktop.AppReopenedEvent
import java.awt.desktop.AppReopenedListener
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import javax.swing.SwingUtilities

fun main(args: Array<String>) {
    if (System.getProperty("java.net.useSystemProxies").isNullOrBlank()) {
        System.setProperty("java.net.useSystemProxies", "true")
    }
    val isDevPreview = JvmDesktopRuntime.detectDevPreviewMode()
    System.setProperty("apple.awt.application.name", if (isDevPreview) "Lework Dev" else "Lework")
    System.setProperty("apple.awt.application.appearance", "NSAppearanceNameDarkAqua")

    JvmDesktopRuntime.initialize()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        val stack = throwable.stackTrace.take(12).joinToString(" <- ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
        logRuntimeEvent(
            "CRASH",
            "uncaught thread=${thread.name} err=${throwable::class.simpleName}:${throwable.message} stack=$stack",
        )
    }
    logRuntimeEvent(
        "APP",
        "desktop start version=${appVersionLabel()} argsCount=${args.size} logPath=${runtimeLogFilePath().orEmpty()}",
    )
    args.firstOrNull { it.startsWith("lework://", ignoreCase = true) }?.let { rawUri ->
        JvmDesktopRuntime.emitIncomingPairingUri(rawUri)
    }

    application {
        val appScope = rememberCoroutineScope()
        val store = remember { ConsoleStore(appScope) }
        val uiState by store.state.collectAsState()
        val incomingPairingUri by JvmDesktopRuntime.incomingPairingUri.collectAsState()
        var isWindowVisible by remember { mutableStateOf(true) }
        var globalHotkeyActive by remember { mutableStateOf(false) }
        var openSettingsSignal by remember { mutableIntStateOf(0) }
        var toggleSidebarSignal by remember { mutableIntStateOf(0) }
        var toggleTerminalSignal by remember { mutableIntStateOf(0) }
        var openGlobalSearchSignal by remember { mutableIntStateOf(0) }
        var openInSessionFindSignal by remember { mutableIntStateOf(0) }
        var registerGlobalCliSignal by remember { mutableIntStateOf(0) }
        val toggleDebouncer = remember { ToggleHotkeyDebouncer() }
        val modalEscapeDispatcher = remember { ModalEscapeDispatcher() }
        var windowRef by remember { mutableStateOf<ComposeWindow?>(null) }

        val baseTitle = uiState.hub?.let {
            uiState.activeHostDisplayName.takeIf { name -> name.isNotBlank() }
        }?.let { "Lework — $it" } ?: "Lework"
        val hostTitle = if (JvmDesktopRuntime.isDevPreviewMode) "[DEV] $baseTitle" else baseTitle

        val windowState = rememberWindowState(
            position = WindowPosition.Aligned(Alignment.Center),
            size = DpSize(1320.dp, 860.dp),
        )
        val appIcon = rememberLeworkBrandPainter()
        var beforeFullscreen by remember { mutableStateOf(WindowPlacement.Floating) }

        fun toggleFullscreen() {
            val win = windowRef ?: return
            if (win.placement == WindowPlacement.Fullscreen) {
                // Compose's Maximized setter alone leaves the full-screen mode active.
                if (beforeFullscreen == WindowPlacement.Maximized) win.placement = WindowPlacement.Floating
                windowState.placement = beforeFullscreen
            } else {
                beforeFullscreen = win.placement
                windowState.placement = WindowPlacement.Fullscreen
            }
        }

        fun ensureComposeContentFocused(win: ComposeWindow) {
            val owner = win.focusOwner
            if (owner != null && owner !== win && SwingUtilities.isDescendingFrom(owner, win.contentPane)) {
                return
            }
            val target = win.mostRecentFocusOwner?.takeIf {
                it !== win && it.isShowing && it.isFocusable && SwingUtilities.isDescendingFrom(it, win.contentPane)
            } ?: win.focusTraversalPolicy?.getDefaultComponent(win)
            target?.requestFocusInWindow()
        }

        fun showAndFocusWindow(reason: String) {
            logRuntimeEvent("WINDOW", "show requested reason=$reason")
            isWindowVisible = true
            val awtWindow = windowRef
            if (awtWindow != null) {
                if ((awtWindow.extendedState and Frame.ICONIFIED) != 0) {
                    awtWindow.extendedState = awtWindow.extendedState and Frame.ICONIFIED.inv()
                }
                if (!awtWindow.isVisible) {
                    awtWindow.isVisible = true
                }
                awtWindow.toFront()
                awtWindow.requestFocus()
            }
            MacGlobalHotkeyBridge.activateApp()
            SwingUtilities.invokeLater {
                val win = windowRef ?: return@invokeLater
                if (win.isVisible) {
                    win.toFront()
                    win.requestFocus()
                    ensureComposeContentFocused(win)
                }
            }
        }

        fun hideWindow(reason: String, keepComposeVisible: Boolean) {
            logRuntimeEvent("WINDOW", "hide requested reason=$reason keepComposeVisible=$keepComposeVisible")
            JvmDesktopRuntime.onWindowFocusChanged(false)
            if (!keepComposeVisible) {
                isWindowVisible = false
            }
            if (MacGlobalHotkeyBridge.isMacOs && MacGlobalHotkeyBridge.hideApp()) {
                return
            }
            val awtWindow = windowRef ?: return
            if (keepComposeVisible) {
                awtWindow.extendedState = awtWindow.extendedState or Frame.ICONIFIED
            } else {
                awtWindow.isVisible = false
            }
        }

        fun handleToggleWindow(appIsActive: Boolean, appIsHidden: Boolean, source: String) {
            if (!toggleDebouncer.shouldAccept()) return
            val awtWindow = windowRef
            val minimized = awtWindow != null && (awtWindow.extendedState and Frame.ICONIFIED) != 0
            val visible = isWindowVisible && (awtWindow?.isVisible != false)
            val action = DesktopWindowTogglePolicy.decide(
                DesktopWindowSnapshot(
                    appIsActive = appIsActive,
                    appIsHidden = appIsHidden,
                    windowIsVisible = visible,
                    windowIsMinimized = minimized,
                ),
            )
            when (action) {
                WindowToggleAction.HIDE -> hideWindow(reason = source, keepComposeVisible = true)
                WindowToggleAction.SHOW -> showAndFocusWindow(reason = source)
            }
        }

        val dockAttentionCount = if (uiState.hasEnteredWorkspace) {
            uiState.allHostsUnreadCount + uiState.totalWaitingPermissionCount
        } else {
            0
        }
        LaunchedEffect(dockAttentionCount) {
            updateDesktopDockBadge(dockAttentionCount)
        }

        // Bring window to foreground when a pairing deep link (`lework://...`) arrives while hidden.
        LaunchedEffect(incomingPairingUri) {
            if (!incomingPairingUri.isNullOrBlank()) {
                showAndFocusWindow(reason = "deep-link")
            }
        }

        // Politely check GitHub Releases for newer Lework builds on launch and every 2 hours while open.
        // Skip background auto-checks in local Dev preview mode so testing isn't distracted by release prompts.
        LaunchedEffect(store) {
            if (JvmDesktopRuntime.isDevPreviewMode) return@LaunchedEffect
            delay(3_500L)
            while (isActive) {
                store.checkForAppUpdates(manual = false)
                delay(ConsoleStore.APP_UPDATE_CHECK_INTERVAL_MS)
            }
        }

        DisposableEffect(Unit) {
            val isMac = MacGlobalHotkeyBridge.isMacOs
            if (isMac) {
                MacNotificationBridge.initialize { deepLink ->
                    showAndFocusWindow(reason = "notification-click")
                    if (!deepLink.isNullOrBlank()) {
                        JvmDesktopRuntime.emitIncomingPairingUri(deepLink)
                    }
                }
                DesktopNotificationDispatcher.registerNativeBridge(MacNotificationBridge)
            }
            if (isMac && !JvmDesktopRuntime.isGlobalHotkeyDisabledInDevMode()) {
                MacGlobalHotkeyBridge.registerToggleHotKeyAsync(
                    onTriggered = { appIsActive, appIsHidden ->
                        handleToggleWindow(
                            appIsActive = appIsActive,
                            appIsHidden = appIsHidden,
                            source = "hotkey-cmd-shift-e",
                        )
                    },
                    onResult = { ok ->
                        globalHotkeyActive = ok
                    },
                )
            }

            var reopenListener: AppReopenedListener? = null
            runCatching {
                if (Desktop.isDesktopSupported()) {
                    val desktop = Desktop.getDesktop()
                    if (isMac && desktop.isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
                        val listener = object : AppReopenedListener {
                            override fun appReopened(e: AppReopenedEvent?) {
                                SwingUtilities.invokeLater {
                                    showAndFocusWindow(reason = "dock-reopen")
                                }
                            }
                        }
                        desktop.addAppEventListener(listener)
                        reopenListener = listener
                    }
                    if (isMac && desktop.isSupported(Desktop.Action.APP_QUIT_HANDLER)) {
                        desktop.setQuitHandler { _, response ->
                            logRuntimeEvent("APP", "macOS quit requested")
                            MacGlobalHotkeyBridge.unregister()
                            JvmDesktopRuntime.shutdown()
                            response.performQuit()
                        }
                    }
                }
            }

            onDispose {
                updateDesktopDockBadge(0)
                DesktopNotificationDispatcher.registerNativeBridge(null)
                MacGlobalHotkeyBridge.unregister()
                reopenListener?.let { listener ->
                    runCatching {
                        if (Desktop.isDesktopSupported()) {
                            Desktop.getDesktop().removeAppEventListener(listener)
                        }
                    }
                }
            }
        }

        Window(
            onCloseRequest = {
                if (MacGlobalHotkeyBridge.isMacOs) {
                    // Match macOS WeChat/Slack convention: closing the window hides to Dock so
                    // `Cmd + Shift + E` or clicking the Dock icon brings Lework back immediately.
                    hideWindow(reason = "close-button", keepComposeVisible = false)
                } else {
                    logRuntimeEvent("APP", "window close requested")
                    MacGlobalHotkeyBridge.unregister()
                    JvmDesktopRuntime.shutdown()
                    exitApplication()
                }
            },
            visible = isWindowVisible,
            state = windowState,
            title = hostTitle,
            icon = appIcon,
            onPreviewKeyEvent = { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                    modalEscapeDispatcher.dispatchEscape()
                } else {
                    false
                }
            },
        ) {
            DisposableEffect(window) {
                windowRef = window
                window.minimumSize = Dimension(760, 520)
                if (MacGlobalHotkeyBridge.isMacOs) {
                    // Unified title strip: drop the native title bar line, keep the traffic lights floating
                    // over Lework's own top bar (sidebar entry / session switcher / inspector drawer).
                    window.rootPane.putClientProperty("apple.awt.fullWindowContent", true)
                    window.rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
                    window.rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
                }
                val listener = object : WindowFocusListener {
                    override fun windowGainedFocus(e: WindowEvent?) {
                        JvmDesktopRuntime.onWindowFocusChanged(true)
                        SwingUtilities.invokeLater {
                            if (window.isVisible && window.isFocused) {
                                ensureComposeContentFocused(window)
                            }
                        }
                    }

                    override fun windowLostFocus(e: WindowEvent?) {
                        JvmDesktopRuntime.onWindowFocusChanged(false)
                    }
                }
                window.addWindowFocusListener(listener)
                onDispose {
                    window.removeWindowFocusListener(listener)
                    if (windowRef === window) {
                        windowRef = null
                    }
                }
            }

            MenuBar {
                Menu("会话") {
                    Item(
                        text = "新建会话",
                        shortcut = KeyShortcut(Key.N, meta = true),
                        onClick = store::startNewDraftSession,
                    )
                    Item(
                        text = "上一个会话 (⌥↑)",
                        onClick = { store.selectAdjacentSession(-1) },
                    )
                    Item(
                        text = "下一个会话 (⌥↓)",
                        onClick = { store.selectAdjacentSession(+1) },
                    )
                    Item(
                        text = "返回上一个访问会话 (⌘[)",
                        onClick = { store.navigateSessionHistory(-1) },
                    )
                    Item(
                        text = "前进到下一个访问会话 (⌘])",
                        onClick = { store.navigateSessionHistory(+1) },
                    )
                    Item(
                        text = "刷新会话列表",
                        shortcut = KeyShortcut(Key.R, meta = true),
                        onClick = store::refreshHostSessions,
                    )
                    if (uiState.totalUnreadCount > 0) {
                        Item(
                            text = "全部标为已读 (${uiState.totalUnreadCount})",
                            onClick = store::markAllSessionsRead,
                        )
                    }
                    Item(
                        text = "收起 / 展开侧边栏",
                        shortcut = KeyShortcut(Key.B, meta = true),
                        onClick = { toggleSidebarSignal++ },
                    )
                    Item(
                        text = "打开 / 收起内置终端 (⌃`)",
                        shortcut = KeyShortcut(Key.J, meta = true),
                        onClick = { toggleTerminalSignal++ },
                    )
                    Separator()
                    Item(
                        text = "全文搜索历史对话…",
                        shortcut = KeyShortcut(Key.F, meta = true, shift = true),
                        onClick = { openGlobalSearchSignal++ },
                    )
                    Item(
                        text = "在当前会话中查找…",
                        shortcut = KeyShortcut(Key.F, meta = true),
                        onClick = { openInSessionFindSignal++ },
                    )
                    Separator()
                    Item(
                        text = "设置…",
                        shortcut = KeyShortcut(Key.Comma, meta = MacGlobalHotkeyBridge.isMacOs, ctrl = !MacGlobalHotkeyBridge.isMacOs),
                        enabled = uiState.hasEnteredWorkspace,
                        onClick = { openSettingsSignal++ },
                    )
                    Item(
                        text = if (uiState.appUpdate.hasUpdate && uiState.appUpdate.latestRelease != null) {
                            "检查更新（发现 ${uiState.appUpdate.latestRelease?.tagName}）…"
                        } else {
                            "检查更新…"
                        },
                        onClick = { store.checkForAppUpdates(manual = true, openDialog = true) },
                    )
                    Item(
                        text = "注册全局命令行 (lework)…",
                        onClick = { registerGlobalCliSignal++ },
                    )
                    Separator()
                    Item(
                        text = "连接其他 Lework Hub 主机…",
                        shortcut = KeyShortcut(Key.P, meta = true, shift = true),
                        onClick = store::preparePairAnotherHost,
                    )
                    Item(
                        text = "从剪贴板粘贴配对链接",
                        shortcut = KeyShortcut(Key.V, meta = true, shift = true),
                        onClick = store::pastePairingFromClipboard,
                    )
                    if (uiState.pairedHosts.size > 1) {
                        Separator()
                        Menu("切换 Lework Hub 主机") {
                            for (host in uiState.pairedHosts) {
                                val label = if (host.hubId == uiState.hub?.id) "✓ ${host.displayName}" else host.displayName
                                Item(
                                    text = label,
                                    onClick = { store.switchPairedHost(host.hubId) },
                                )
                            }
                        }
                    }
                }
                Menu("窗口") {
                    Item(
                        text = if (windowState.placement == WindowPlacement.Fullscreen) "退出全屏" else "进入全屏",
                        shortcut = if (MacGlobalHotkeyBridge.isMacOs) {
                            KeyShortcut(Key.F, ctrl = true, meta = true)
                        } else {
                            KeyShortcut(Key.F11)
                        },
                        onClick = ::toggleFullscreen,
                    )
                    // When the macOS Carbon global hotkey is active, omit the AWT menu accelerator
                    // to prevent double-firing; keep the visual shortcut hint in the label.
                    Item(
                        text = if (globalHotkeyActive) "显示 / 隐藏 Lework (⇧⌘E)" else "显示 / 隐藏 Lework",
                        shortcut = if (globalHotkeyActive) null else KeyShortcut(Key.E, meta = true, shift = true),
                        onClick = {
                            val focused = windowRef?.isFocused == true
                            handleToggleWindow(
                                appIsActive = focused,
                                appIsHidden = !isWindowVisible,
                                source = "menu-toggle",
                            )
                        },
                    )
                    if (MacGlobalHotkeyBridge.isMacOs) {
                        Item(
                            text = "关闭窗口到后台",
                            shortcut = KeyShortcut(Key.W, meta = true),
                            onClick = { hideWindow(reason = "menu-close-window", keepComposeVisible = false) },
                        )
                    }
                }
            }

            CompositionLocalProvider(
                LocalModalEscapeDispatcher provides modalEscapeDispatcher,
                LocalWindowChromeLeadingInset provides windowChromeLeadingInset(
                    isMacOs = MacGlobalHotkeyBridge.isMacOs,
                    placement = windowState.placement,
                ),
                LocalMacDesktop provides MacGlobalHotkeyBridge.isMacOs,
                LocalWindowDragArea provides { mod, content ->
                    val titleBar = mod.titleBarDoubleClick(::toggleFullscreen)
                    if (windowState.placement == WindowPlacement.Floating) {
                        WindowDraggableArea(modifier = titleBar) { content() }
                    } else {
                        Box(modifier = titleBar) { content() }
                    }
                },
            ) {
                ConsoleApp(
                    externalStore = store,
                    openSettingsSignal = openSettingsSignal,
                    toggleSidebarSignal = toggleSidebarSignal,
                    toggleTerminalSignal = toggleTerminalSignal,
                    openGlobalSearchSignal = openGlobalSearchSignal,
                    openInSessionFindSignal = openInSessionFindSignal,
                    registerGlobalCliSignal = registerGlobalCliSignal,
                )
            }
        }
    }
}

private fun updateDesktopDockBadge(count: Int) {
    runCatching {
        if (!Taskbar.isTaskbarSupported()) return
        val taskbar = Taskbar.getTaskbar()
        val label = when {
            count <= 0 -> null
            count > 99 -> "99+"
            else -> count.toString()
        }
        if (taskbar.isSupported(Taskbar.Feature.ICON_BADGE_TEXT)) {
            taskbar.setIconBadge(label)
        } else if (taskbar.isSupported(Taskbar.Feature.ICON_BADGE_NUMBER)) {
            taskbar.setIconBadge(if (count <= 0) null else count.coerceAtMost(99).toString())
        }
    }
}
