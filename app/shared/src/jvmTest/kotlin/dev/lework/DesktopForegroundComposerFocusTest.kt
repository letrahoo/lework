package dev.lework

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.GitChangedFileEntry
import dev.lework.protocol.GitStatusResult
import dev.lework.protocol.InteractionKind
import dev.lework.protocol.PermissionOption
import dev.lework.protocol.PermissionOptionKind
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TerminalExitedNotification
import dev.lework.protocol.TerminalLaunchMode
import dev.lework.protocol.TerminalOpenParams
import dev.lework.protocol.TerminalOpenResult
import dev.lework.protocol.TerminalOutputNotification
import dev.lework.protocol.TerminalSessionInfo
import dev.lework.protocol.TerminalTargetKind
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import dev.lework.ui.LocalModalEscapeDispatcher
import dev.lework.ui.ModalEscapeDispatcher
import dev.lework.ui.desktop.DesktopComposerFocusContext
import dev.lework.ui.desktop.DesktopNonComposerFocusRegion
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import dev.lework.ui.desktop.isNonComposerRegionStillEligible
import dev.lework.ui.desktop.resolveActiveNonComposerFocusRegion
import dev.lework.ui.desktop.shouldAutoFocusComposerOnForeground
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private class ForegroundFocusTerminalTransport(
    val base: FakeHubTransport = FakeHubTransport(),
) : HubTransport by base {
    private val _outputs = MutableSharedFlow<TerminalOutputNotification>(extraBufferCapacity = 32)
    override val terminalOutputs: SharedFlow<TerminalOutputNotification> = _outputs.asSharedFlow()

    private val _exits = MutableSharedFlow<TerminalExitedNotification>(extraBufferCapacity = 8)
    override val terminalExits: SharedFlow<TerminalExitedNotification> = _exits.asSharedFlow()

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun openTerminal(params: TerminalOpenParams): TerminalOpenResult {
        val isEngine = params.mode != TerminalLaunchMode.SHELL && params.sessionId != null
        return TerminalOpenResult(
            terminal = TerminalSessionInfo(
                terminalId = "term_fg_1",
                sessionId = params.sessionId,
                engineId = if (isEngine) "agy" else null,
                targetKind = if (isEngine) TerminalTargetKind.ENGINE_CLI else TerminalTargetKind.SHELL,
                title = "zsh · lework",
                cwd = params.cwd ?: "/workspace/lework",
                commandPreview = "zsh",
                cols = params.cols ?: 100,
                rows = params.rows ?: 24,
                running = true,
                createdAt = 1_760_000_000_000L,
            ),
            replayDataBase64 = Base64.encode("lework% \r\n".encodeToByteArray()),
            replaySeq = 1,
        )
    }

    override suspend fun writeTerminal(terminalId: String, data: String, isBase64: Boolean) = Unit
    override suspend fun resizeTerminal(terminalId: String, cols: Int, rows: Int) = Unit
    override suspend fun closeTerminal(terminalId: String) = Unit
}

@OptIn(ExperimentalTestApi::class)
class DesktopForegroundComposerFocusTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        DesktopSidebarResizeTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun policyOnlyAllowsAutoFocusWhenWorkspaceIsClean() {
        val clean = DesktopComposerFocusContext(
            hasEnteredWorkspace = true,
            hasBlockingModal = false,
            hasActiveEscapeOverlay = false,
            hasOtherFocusedInput = false,
            hadNonComposerFocusBeforeBackground = false,
            terminalOpenAndFocusedOrMaximized = false,
            isDraggingSidebar = false,
        )
        assertTrue(shouldAutoFocusComposerOnForeground(clean))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(hasEnteredWorkspace = false)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(hasBlockingModal = true)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(hasActiveEscapeOverlay = true)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(hasOtherFocusedInput = true)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(hadNonComposerFocusBeforeBackground = true)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(terminalOpenAndFocusedOrMaximized = true)))
        assertFalse(shouldAutoFocusComposerOnForeground(clean.copy(isDraggingSidebar = true)))
    }

    @Test
    fun nonComposerFocusRegionResolutionAndEligibilityRespectLifecycle() {
        assertNull(
            resolveActiveNonComposerFocusRegion(
                sidebarSearchFocused = false,
                terminalOpenAndFocused = false,
                inspectorOpenAndFocused = false,
                approvalBannerFocused = false,
            ),
        )
        assertEquals(
            DesktopNonComposerFocusRegion.TERMINAL,
            resolveActiveNonComposerFocusRegion(
                sidebarSearchFocused = false,
                terminalOpenAndFocused = true,
                inspectorOpenAndFocused = false,
                approvalBannerFocused = false,
            ),
        )
        assertEquals(
            DesktopNonComposerFocusRegion.SIDEBAR_SEARCH,
            resolveActiveNonComposerFocusRegion(
                sidebarSearchFocused = true,
                terminalOpenAndFocused = false,
                inspectorOpenAndFocused = false,
                approvalBannerFocused = false,
            ),
        )
        assertEquals(
            DesktopNonComposerFocusRegion.INSPECTOR,
            resolveActiveNonComposerFocusRegion(
                sidebarSearchFocused = false,
                terminalOpenAndFocused = false,
                inspectorOpenAndFocused = true,
                approvalBannerFocused = false,
            ),
        )
        assertEquals(
            DesktopNonComposerFocusRegion.APPROVAL_BANNER,
            resolveActiveNonComposerFocusRegion(
                sidebarSearchFocused = false,
                terminalOpenAndFocused = false,
                inspectorOpenAndFocused = false,
                approvalBannerFocused = true,
            ),
        )

        assertFalse(
            isNonComposerRegionStillEligible(
                region = DesktopNonComposerFocusRegion.TERMINAL,
                sidebarExpanded = true,
                terminalOpen = false,
                inspectorOpen = true,
                approvalBannerVisible = true,
            ),
        )
        assertTrue(
            isNonComposerRegionStillEligible(
                region = DesktopNonComposerFocusRegion.SIDEBAR_SEARCH,
                sidebarExpanded = true,
                terminalOpen = false,
                inspectorOpen = false,
                approvalBannerVisible = false,
            ),
        )
        assertFalse(
            isNonComposerRegionStillEligible(
                region = DesktopNonComposerFocusRegion.SIDEBAR_SEARCH,
                sidebarExpanded = false,
                terminalOpen = true,
                inspectorOpen = true,
                approvalBannerVisible = true,
            ),
        )
    }

    @Test
    fun modalEscapeDispatcherDistinguishesBlockingOverlaysFromComposerPopups() {
        val dispatcher = ModalEscapeDispatcher()
        assertFalse(dispatcher.hasActiveModals())
        assertFalse(dispatcher.hasBlockingModals())

        val slashId = dispatcher.push(blocksComposerFocus = false) {}
        assertTrue(dispatcher.hasActiveModals())
        assertFalse(dispatcher.hasBlockingModals())

        val dialogId = dispatcher.push(blocksComposerFocus = true) {}
        assertTrue(dispatcher.hasBlockingModals())

        dispatcher.remove(dialogId)
        assertFalse(dispatcher.hasBlockingModals())
        assertTrue(dispatcher.hasActiveModals())

        dispatcher.remove(slashId)
        assertFalse(dispatcher.hasActiveModals())
    }

    @Test
    fun returnsToForegroundAfterFocusClearedAutoFocusesComposerAndPreservesDraft() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val sid = "host:agy:conv_fg_basic"
        val transport = FakeHubTransport().apply {
            sessions.add(
                SessionMeta(
                    id = sid,
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "前台自动聚焦测试",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 3_000L,
                    lastSeq = 2,
                ),
            )
            sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 1_000L, "u0", "排查桌面端切回聚焦问题"),
                AgentEvent.AssistantDelta(1, sid, 2_000L, "a0", "好的，我先检查窗口焦点监听链路。"),
            )
        }
        lateinit var focusManager: FocusManager
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            focusManager = LocalFocusManager.current
            ConsoleApp(externalStore = store)
        }
        waitForIdle()
        storeRef.selectSession(sid)
        waitForIdle()
        storeRef.updateSessionDraft("继续排查", updateMentions = false)
        waitForIdle()

        // Simulate focus released when hiding window / clicking outside composer.
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Switch away to another app and come back to foreground.
        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()

        onNodeWithTag("composer_input").assertIsFocused()
        assertEquals("继续排查", storeRef.state.value.activeDraftText)
    }

    @Test
    fun returnsToForegroundAfterClearingTimelineSelectionAutoFocusesComposer() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val sid = "host:agy:conv_fg_timeline"
        val transport = FakeHubTransport().apply {
            sessions.add(
                SessionMeta(
                    id = sid,
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "清除选区后切回",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 3_000L,
                    lastSeq = 2,
                ),
            )
            sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 1_000L, "u0", "第一条问题"),
                AgentEvent.AssistantDelta(1, sid, 2_000L, "a0", "AlphaToken BetaToken GammaToken"),
            )
        }
        val dispatcher = ModalEscapeDispatcher()
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            CompositionLocalProvider(LocalModalEscapeDispatcher provides dispatcher) {
                ConsoleApp(externalStore = store)
            }
        }
        waitForIdle()
        storeRef.selectSession(sid)
        waitForIdle()

        // Drag-select in the timeline (moves focus to conversationFocusRequester), then click once to clear selection
        // so conversationFocusRequester holds passive focus while no selection/modal remains active.
        val bounds = onNodeWithText("AlphaToken", substring = true, useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val startPt = Offset(bounds.left + 2f, bounds.center.y)
        val endPt = Offset(bounds.right - 2f, bounds.center.y)
        onRoot().performMouseInput {
            moveTo(startPt)
            press()
            for (step in 1..6) {
                val f = step.toFloat() / 6f
                moveTo(Offset(startPt.x + (endPt.x - startPt.x) * f, startPt.y), delayMillis = 16L)
            }
            release()
        }
        waitForIdle()
        assertTrue(dispatcher.hasBlockingModals())
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Single click clears the active selection while leaving passive focus on the timeline container.
        onRoot().performMouseInput {
            moveTo(bounds.center)
            press()
            release()
        }
        waitForIdle()
        assertFalse(dispatcher.hasBlockingModals())
        onNodeWithTag("composer_input").assertIsNotFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()

        onNodeWithTag("composer_input").assertIsFocused()
    }

    @Test
    fun returnsToForegroundWithActiveConversationSelectionDoesNotStealFocus() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val sid = "host:agy:conv_fg_selection"
        val transport = FakeHubTransport().apply {
            sessions.add(
                SessionMeta(
                    id = sid,
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "选区保护测试",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 3_000L,
                    lastSeq = 2,
                ),
            )
            sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 1_000L, "u0", "选中我"),
                AgentEvent.AssistantDelta(1, sid, 2_000L, "a0", "DiagnosticCopyToken with details"),
            )
        }
        val dispatcher = ModalEscapeDispatcher()
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            CompositionLocalProvider(LocalModalEscapeDispatcher provides dispatcher) {
                ConsoleApp(externalStore = store)
            }
        }
        waitForIdle()
        storeRef.selectSession(sid)
        waitForIdle()

        val bounds = onNodeWithText("DiagnosticCopyToken", substring = true, useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode()
            .boundsInRoot
        val startPt = Offset(bounds.left + 2f, bounds.center.y)
        val endPt = Offset(bounds.right - 2f, bounds.center.y)
        onRoot().performMouseInput {
            moveTo(startPt)
            press()
            for (step in 1..6) {
                val f = step.toFloat() / 6f
                moveTo(Offset(startPt.x + (endPt.x - startPt.x) * f, startPt.y), delayMillis = 16L)
            }
            release()
        }
        waitForIdle()
        assertTrue(dispatcher.hasBlockingModals(), "Active conversation text selection should register blocking escape state")
        onNodeWithTag("composer_input").assertIsNotFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()

        onNodeWithTag("composer_input").assertIsNotFocused()
        // Cmd+C must still copy the active timeline selection after returning to foreground.
        onRoot().performKeyInput {
            withKeyDown(Key.MetaLeft) { pressKey(Key.C) }
        }
        waitForIdle()
        assertTrue(
            JvmPlatformTestHooks.clipboardText.contains("DiagnosticCopyToken"),
            "Expected timeline selection copy to keep working after foreground return, got: '${JvmPlatformTestHooks.clipboardText}'",
        )
    }

    @Test
    fun returnsToForegroundWithSidebarSearchFocusedDoesNotStealFocusEvenAfterBackgroundRelease() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val transport = FakeHubTransport()
        lateinit var focusManager: FocusManager

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            focusManager = LocalFocusManager.current
            ConsoleApp(externalStore = store)
        }
        waitForIdle()

        onNodeWithTag("drawer_search_input").performClick()
        waitForIdle()
        onNodeWithTag("drawer_search_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // 1. Standard Cmd+Tab away & back (temporary focus loss: search still focused).
        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("drawer_search_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // 2. Cmd+W hide window: foreground=false followed by Compose releaseFocus() clearing focus.
        JvmPlatformTestHooks.setForeground(false)
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()
    }

    @Test
    fun returnsToForegroundWithSettingsDialogOrInSessionFindDoesNotStealFocus() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val sid = "host:agy:conv_fg_modals"
        val transport = FakeHubTransport().apply {
            sessions.add(
                SessionMeta(
                    id = sid,
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "弹窗保护测试",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 3_000L,
                    lastSeq = 1,
                ),
            )
            sessionEventsMap[sid] = mutableListOf(
                AgentEvent.AssistantDelta(1, sid, 2_000L, "a0", "搜索目标文本"),
            )
        }
        var openSettingsSignal by mutableIntStateOf(0)
        var openFindSignal by mutableIntStateOf(0)
        lateinit var focusManager: FocusManager
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            focusManager = LocalFocusManager.current
            ConsoleApp(
                externalStore = store,
                openSettingsSignal = openSettingsSignal,
                openInSessionFindSignal = openFindSignal,
            )
        }
        waitForIdle()
        storeRef.selectSession(sid)
        waitForIdle()

        // Clear main-scene focus first (Dialog renders in its own Compose layer), then open Settings.
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Open Settings dialog -> foreground bounce must not focus composer behind it.
        openSettingsSignal++
        waitForIdle()
        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Close Settings via Escape -> open in-session find bar -> foreground bounce must keep find input focused.
        onNodeWithTag("desktop_settings_dialog").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        openFindSignal++
        waitForIdle()
        onNodeWithTag("desktop_in_session_find_input").assertIsFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("desktop_in_session_find_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()
    }

    @Test
    fun returnsToForegroundRespectsFocusedTerminalAndRestoresComposerWhenTerminalIsPassive() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val transport = ForegroundFocusTerminalTransport()
        var toggleTerminalSignal by mutableIntStateOf(0)
        lateinit var focusManager: FocusManager

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            focusManager = LocalFocusManager.current
            ConsoleApp(
                externalStore = store,
                toggleTerminalSignal = toggleTerminalSignal,
            )
        }
        waitForIdle()

        // Open terminal dock -> terminal receives focus.
        toggleTerminalSignal++
        waitForIdle()
        onNodeWithTag("desktop_terminal_ime_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Switching out & back while terminal is focused must NOT steal focus to composer.
        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("desktop_terminal_ime_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Leave terminal open passively at bottom after focusing composer then losing focus in foreground.
        onNodeWithTag("composer_input").performClick()
        waitForIdle()
        onNodeWithTag("composer_input").assertIsFocused()
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Switching out & back when terminal is merely open passively MUST auto-focus composer.
        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("composer_input").assertIsFocused()
    }

    @Test
    fun returnsToForegroundWithApprovalCustomInputFocusedDoesNotStealFocus() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val sid = "host:agy:conv_fg_approval"
        val transport = FakeHubTransport().apply {
            sessions.add(
                SessionMeta(
                    id = sid,
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "问答输入保护测试",
                    state = SessionState.WAITING_PERMISSION,
                    createdAt = 1_000L,
                    updatedAt = 3_000L,
                    lastSeq = 2,
                ),
            )
            sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 1_000L, "u0", "帮我选择方案"),
                AgentEvent.PermissionRequested(
                    seq = 1,
                    sessionId = sid,
                    ts = 2_000L,
                    requestId = "elicit_fg_1",
                    title = "请选择方案",
                    interactionKind = InteractionKind.QUESTION,
                    allowCustomInput = true,
                    options = listOf(
                        PermissionOption("opt_a", "方案 A", PermissionOptionKind.ALLOW_ONCE),
                    ),
                ),
            )
        }
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            ConsoleApp(externalStore = store)
        }
        waitForIdle()
        storeRef.selectSession(sid)
        waitForIdle()

        onNodeWithTag("approval_custom_input").performClick()
        waitForIdle()
        onNodeWithTag("approval_custom_input").assertIsFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()

        onNodeWithTag("approval_custom_input").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()
    }

    @Test
    fun returnsToForegroundWithComposerSlashPopupOpenStillRestoresComposerFocus() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val transport = FakeHubTransport()
        val dispatcher = ModalEscapeDispatcher()
        lateinit var focusManager: FocusManager

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            focusManager = LocalFocusManager.current
            CompositionLocalProvider(LocalModalEscapeDispatcher provides dispatcher) {
                ConsoleApp(externalStore = store)
            }
        }
        waitForIdle()

        onNodeWithTag("composer_input").performClick()
        onNodeWithTag("composer_input").performTextInput("/")
        waitForIdle()
        assertTrue(dispatcher.hasActiveModals(), "Slash popup should still be Esc-dismissible")
        assertFalse(dispatcher.hasBlockingModals(), "Slash popup belongs to composer and must not block composer focus")

        JvmPlatformTestHooks.setForeground(false)
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("composer_input").assertIsFocused()
    }

    @Test
    fun returnsToForegroundRespectsFocusedInspectorInputAndRestoresComposerWhenInspectorIsPassive() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val transport = FakeHubTransport().apply {
            gitStatusOverride = GitStatusResult(
                path = "/workspace/lework",
                isGitRepo = true,
                branch = "feat/test-branch",
                headSha = "1122334",
                totalAdditions = 4,
                totalDeletions = 1,
                files = listOf(
                    GitChangedFileEntry(
                        path = "src/App.kt",
                        status = "modified",
                        additions = 4,
                        deletions = 1,
                        staged = true,
                        unstaged = false,
                    ),
                ),
            )
        }
        lateinit var focusManager: FocusManager

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            focusManager = LocalFocusManager.current
            ConsoleApp(externalStore = store)
        }
        waitForIdle()

        // Open right docked inspector on Diff tab via Shift+Cmd+D.
        onRoot().performKeyInput {
            withKeyDown(Key.MetaLeft) {
                withKeyDown(Key.ShiftLeft) {
                    pressKey(Key.D)
                }
            }
        }
        waitForIdle()
        onNodeWithTag("desktop_right_inspector_pane").assertIsDisplayed()
        onNodeWithTag("input_commit_message").assertIsDisplayed()

        // Focus commit message input inside docked inspector -> foreground bounce must NOT steal focus.
        onNodeWithTag("input_commit_message").performClick()
        waitForIdle()
        onNodeWithTag("input_commit_message").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("input_commit_message").assertIsFocused()
        onNodeWithTag("composer_input").assertIsNotFocused()

        // Clear focus while in foreground (inspector stays passively open on the right) -> returning to foreground focuses composer.
        runOnUiThread { focusManager.clearFocus(force = true) }
        waitForIdle()
        onNodeWithTag("composer_input").assertIsNotFocused()

        JvmPlatformTestHooks.setForeground(false)
        waitForIdle()
        JvmPlatformTestHooks.setForeground(true)
        waitForIdle()
        onNodeWithTag("composer_input").assertIsFocused()
    }
}
