package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.epochMillis
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.*
import dev.lework.ui.desktop.DesktopComposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class SessionMemoryForkTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private fun dshNoNativeForkEngine(): EngineInfo = EngineInfo(
        id = "dsh",
        displayName = "DeepSeek Shell",
        kind = EngineKind.CLI,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(
            permissions = true,
            images = false,
            modelSwitch = true,
            modes = false,
            history = true,
            cancel = true,
            compact = true,
            fork = false,
        ),
        defaultModel = "deepseek-chat",
    )

    private fun codexNativeForkEngine(): EngineInfo = EngineInfo(
        id = "codex",
        displayName = "Codex",
        kind = EngineKind.SERVER,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
            compact = true,
            fork = true,
        ),
        defaultModel = "gpt-5.4",
    )

    @Test
    fun memoryForkCapabilityUnlocksSlashForkForAllEngines() {
        val dsh = dshNoNativeForkEngine()
        val session = SessionMeta(
            id = "sess_dsh_1",
            engineId = "dsh",
            cwd = "/tmp/demo",
            title = "DSH 任务",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
        )

        val stateWithCap = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hubCapabilities = setOf(SESSION_MEMORY_FORK_CAPABILITY),
            engines = listOf(dsh),
            sessions = listOf(session),
            activeSessionId = session.id,
            selectedEngineId = "dsh",
        )
        assertTrue(stateWithCap.hubSupportsMemoryFork)
        assertTrue(stateWithCap.canForkSession(session))
        val commands = buildAvailableSlashCommands(stateWithCap)
        val forkCmd = commands.firstOrNull { it.name == "fork" }
        assertNotNull(forkCmd)
        assertTrue(forkCmd.description.contains("压缩记忆"))
        assertEquals(
            LocalSlashAction.ForkSession("聚焦鉴权重构"),
            parseLocalSlashAction("/fork 聚焦鉴权重构", stateWithCap),
        )
    }

    @Test
    fun lazyForkDraftBindsWithoutRpcAndCompressesOnSend() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", SESSION_MEMORY_FORK_CAPABILITY)
            customEngines = listOf(dshNoNativeForkEngine(), codexNativeForkEngine())
        }
        val parent = SessionMeta(
            id = "sess_parent_lazy",
            engineId = "dsh",
            cwd = "/tmp/repo",
            title = "排查重连超时",
            state = SessionState.IDLE,
            createdAt = 10L,
            updatedAt = 20L,
            lastSeq = 2,
        )
        transport.sessions.add(parent)

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(parent.id)
            runCurrent()

            // Clicking Fork binds client-side draft with ZERO RPCs and ZERO token compression!
            store.startForkDraft(sessionId = parent.id)
            runCurrent()
            assertNull(store.state.value.activeSessionId)
            assertEquals(parent.id, store.state.value.activeDraftForkOrigin?.parentSessionId)
            assertTrue(transport.forkPreviewCalls.isEmpty())
            assertTrue(transport.forkCalls.isEmpty())

            // Cancelling the fork draft preserves any typed text with ZERO RPCs
            store.updateSessionDraft("先保留这段输入")
            store.clearDraftForkOrigin()
            runCurrent()
            assertNull(store.state.value.activeDraftForkOrigin)
            assertEquals("先保留这段输入", store.state.value.activeDraftText)
            assertTrue(transport.forkPreviewCalls.isEmpty())
            assertTrue(transport.forkCalls.isEmpty())

            // Re-bind via /fork with prefilled text and switch target engine to Codex
            store.startForkDraft(sessionId = parent.id, initialPromptText = "把重连超时改成 8 秒并补单测")
            runCurrent()
            assertEquals("把重连超时改成 8 秒并补单测", store.state.value.activeDraftText)
            store.selectEngineAndModel("codex")
            runCurrent()
            assertEquals("codex", store.state.value.selectedEngineId)
            assertEquals(SessionForkStrategy.MEMORY, store.state.value.activeDraftForkOrigin?.strategy)
            assertTrue(transport.forkPreviewCalls.isEmpty())
            assertTrue(transport.forkCalls.isEmpty())

            // Failure during send-time fork must preserve draftForkOrigin for retry
            transport.forkSessionException = RuntimeException("主机短暂不可达")
            store.sendPrompt("把重连超时改成 8 秒并补单测")
            runCurrent()
            assertEquals(parent.id, store.state.value.activeDraftForkOrigin?.parentSessionId)
            assertFalse(store.state.value.draftForkingInProgress)

            // Sending succeeds: Hub compresses parent on-demand using the exact outgoing message as focus
            transport.forkSessionException = null
            store.sendPrompt("把重连超时改成 8 秒并补单测")
            runCurrent()

            assertTrue(transport.forkPreviewCalls.isEmpty())
            val lastFork = transport.forkCalls.last()
            assertEquals(parent.id, lastFork.sessionId)
            assertEquals(SessionForkStrategy.MEMORY, lastFork.strategy)
            assertEquals("codex", lastFork.engineId)
            assertEquals("把重连超时改成 8 秒并补单测", lastFork.focus)
            assertNull(lastFork.memory)

            val createdId = store.state.value.activeSessionId
            assertNotNull(createdId)
            assertTrue(createdId.startsWith("sess_fork_"))
            assertNull(store.state.value.activeDraftForkOrigin)
            assertFalse(store.state.value.draftForkingInProgress)
            assertEquals(createdId to "把重连超时改成 8 秒并补单测", transport.sentPrompts.last())
            // Both parent and forked child remain two independent conversations in sidebar state
            assertTrue(store.state.value.sessions.any { it.id == parent.id })
            assertTrue(store.state.value.sessions.any { it.id == createdId })
            // Seeded ForkMemoryCard is hydrated immediately into active transcript on send
            assertTrue(
                store.activeTranscript.value.items
                    .filterIsInstance<ChatTimelineItem.Tool>()
                    .any(::isForkMemoryTool),
            )
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun smartDefaultRoutesWarmHealthySessionToNativeAndHeavyOrColdToMemory() = runTest {
        val now = 1_700_000_000_000L
        val warmHealthy = SessionMeta(
            id = "sess_warm",
            engineId = "codex",
            cwd = "/tmp/repo",
            title = "热会话",
            state = SessionState.IDLE,
            createdAt = now - 60_000L,
            updatedAt = now - 30_000L,
            lastSeq = 16,
        )
        val lightUsage = SessionUsageResult(
            sessionId = "sess_warm",
            engineId = "codex",
            supported = true,
            contextTokens = 20_000L,
            contextWindow = 200_000L,
            contextPercent = 10.0,
            lastInputTokens = 18_000L,
            lastOutputTokens = 2_000L,
            totals = UsageTotals(),
        )
        val heavyUsage = lightUsage.copy(contextTokens = 140_000L, contextPercent = 70.0)

        // Warm + healthy + native-capable -> NATIVE (reuses Prompt Cache, 0 compression stall)
        assertEquals(
            SessionForkStrategy.NATIVE,
            resolveDefaultForkStrategy(warmHealthy, nativeForkSupported = true, sessionUsage = lightUsage, nowMs = now),
        )
        // Heavy context (>= 60%) -> MEMORY (sheds bloated history)
        assertEquals(
            SessionForkStrategy.MEMORY,
            resolveDefaultForkStrategy(warmHealthy, nativeForkSupported = true, sessionUsage = heavyUsage, nowMs = now),
        )
        // Long timeline (lastSeq >= 160) without telemetry -> MEMORY
        assertEquals(
            SessionForkStrategy.MEMORY,
            resolveDefaultForkStrategy(
                warmHealthy.copy(lastSeq = SMART_NATIVE_FORK_MAX_LAST_SEQ),
                nativeForkSupported = true,
                sessionUsage = null,
                nowMs = now,
            ),
        )
        // Cold / stale session (> 15 min, Prompt Cache expired) -> MEMORY
        assertEquals(
            SessionForkStrategy.MEMORY,
            resolveDefaultForkStrategy(
                warmHealthy.copy(updatedAt = now - SMART_NATIVE_FORK_CACHE_WINDOW_MS - 60_000L),
                nativeForkSupported = true,
                sessionUsage = lightUsage,
                nowMs = now,
            ),
        )
        // Engine without native fork -> MEMORY
        assertEquals(
            SessionForkStrategy.MEMORY,
            resolveDefaultForkStrategy(warmHealthy, nativeForkSupported = false, sessionUsage = lightUsage, nowMs = now),
        )
    }

    @Test
    fun warmCodexForkDefaultsToNativeHydratesHistoryAndKeepsTwoIndependentConversations() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", SESSION_MEMORY_FORK_CAPABILITY)
            customEngines = listOf(dshNoNativeForkEngine(), codexNativeForkEngine())
        }
        val recentTs = epochMillis() - 15_000L
        val parent = SessionMeta(
            id = "sess_warm_codex",
            engineId = "codex",
            cwd = "/tmp/repo",
            title = "实现限流器",
            state = SessionState.IDLE,
            createdAt = recentTs - 30_000L,
            updatedAt = recentTs,
            lastSeq = 1,
        )
        transport.sessions.add(parent)
        transport.sessionEventsMap[parent.id] = mutableListOf(
            AgentEvent.UserMessage(seq = 0, sessionId = parent.id, ts = recentTs - 20_000L, messageId = "u1", text = "先梳理限流接口"),
            AgentEvent.AssistantDelta(seq = 1, sessionId = parent.id, ts = recentTs - 10_000L, messageId = "a1", text = "已梳理令牌桶和滑动窗口两种实现"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(parent.id)
            runCurrent()

            // Clicking Fork on a warm, healthy Codex session defaults to instant NATIVE fork (0 RPC on click)
            store.startForkDraft(sessionId = parent.id)
            runCurrent()
            val origin = store.state.value.activeDraftForkOrigin
            assertNotNull(origin)
            assertEquals(SessionForkStrategy.NATIVE, origin.strategy)
            assertTrue(origin.nativeForkSupported)
            assertTrue(transport.forkPreviewCalls.isEmpty())
            assertTrue(transport.forkCalls.isEmpty())

            // Sending dispatches native fork (with focus for fallback/title), hydrates cloned history, and sends turn 1
            store.sendPrompt("直接写滑动窗口限流原型")
            runCurrent()

            val lastFork = transport.forkCalls.last()
            assertEquals(parent.id, lastFork.sessionId)
            assertEquals(SessionForkStrategy.NATIVE, lastFork.strategy)
            assertEquals("直接写滑动窗口限流原型", lastFork.focus)
            assertNull(lastFork.memory)

            val childId = store.state.value.activeSessionId
            assertNotNull(childId)
            assertTrue(childId != parent.id)
            // Both parent and child appear as two independent conversations in Lework
            assertTrue(store.state.value.sessions.any { it.id == parent.id })
            assertTrue(store.state.value.sessions.any { it.id == childId })
            // Cloned parent history was hydrated immediately before turn 1
            assertTrue(
                store.activeTranscript.value.items
                    .filterIsInstance<ChatTimelineItem.User>()
                    .any { it.text.contains("先梳理限流接口") },
            )
            assertEquals(childId to "直接写滑动窗口限流原型", transport.sentPrompts.last())
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun lazyForkDraftExplicitPreviewPassesTypedDraftAsFocus() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", SESSION_MEMORY_FORK_CAPABILITY)
            customEngines = listOf(dshNoNativeForkEngine(), codexNativeForkEngine())
        }
        val parent = SessionMeta(
            id = "sess_parent_preview",
            engineId = "codex",
            cwd = "/tmp/repo",
            title = "接口重构",
            state = SessionState.IDLE,
            createdAt = 10L,
            updatedAt = 20L,
            lastSeq = 2,
        )
        transport.sessions.add(parent)

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.startForkDraft(sessionId = parent.id, initialPromptText = "聚焦错误码收敛")
            runCurrent()
            assertTrue(transport.forkPreviewCalls.isEmpty())

            store.openDraftForkMemoryPreview()
            runCurrent()
            assertEquals(1, transport.forkPreviewCalls.size)
            assertEquals("聚焦错误码收敛", transport.forkPreviewCalls.first().focus)
            assertTrue(store.sessionFork.panel.value is ForkSessionPanel.Ready)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun forkDraftStripAndEmptyStateRenderLazyControls() =
        runDesktopComposeUiTest(width = 860, height = 560) {
            val origin = DraftForkOrigin(
                parentSessionId = "sess_origin_1",
                parentTitle = "排查断连问题",
                parentEngineId = "codex",
                parentHostId = "hub_1",
                parentCwd = "/tmp/repo",
                strategy = SessionForkStrategy.MEMORY,
                nativeForkSupported = true,
            )
            var cleared = false
            var previewed = false
            var toggledTo: SessionForkStrategy? = null
            val state = ConsoleUiState(
                hasEnteredWorkspace = true,
                connectionStatus = ConnectionStatus.CONNECTED,
                engines = listOf(codexNativeForkEngine()),
                selectedEngineId = "codex",
                activeSessionId = null,
                draftForkOrigin = origin,
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(860.dp, 560.dp)) {
                        DesktopComposer(
                            state = state,
                            text = "把超时改成 8 秒",
                            onTextChange = {},
                            onOpenWorkspaceDialog = {},
                            onOpenModelPicker = {},
                            onSelectMode = {},
                            onSend = {},
                            onCancel = {},
                            onPickImage = {},
                            onRemoveImage = {},
                            onSelectMentionFile = {},
                            onDismissMention = {},
                            onClearForkOrigin = { cleared = true },
                            onToggleForkStrategy = { toggledTo = it },
                            onPreviewForkMemory = { previewed = true },
                        )
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("draft_fork_composer_strip").assertIsDisplayed()
            onNodeWithTag("draft_fork_strategy_toggle").performClick()
            assertEquals(SessionForkStrategy.NATIVE, toggledTo)
            onNodeWithTag("draft_fork_preview_btn").performClick()
            assertTrue(previewed)
            onNodeWithTag("draft_fork_clear_btn").performClick()
            assertTrue(cleared)
        }

    @Test
    fun controllerPreviewsRegeneratesAndCreatesCrossEngineMemoryFork() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", SESSION_MEMORY_FORK_CAPABILITY)
            customEngines = listOf(dshNoNativeForkEngine(), codexNativeForkEngine())
        }
        val parent = SessionMeta(
            id = "sess_parent_dsh",
            engineId = "dsh",
            cwd = "/tmp/repo",
            title = "排查内存泄漏",
            state = SessionState.IDLE,
            createdAt = 10L,
            updatedAt = 20L,
            lastSeq = 1,
        )
        transport.sessions.add(parent)

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(parent.id)
            runCurrent()

            store.openForkSessionDialog(initialFocus = "定位图片缓存")
            runCurrent()

            assertEquals(1, transport.forkPreviewCalls.size)
            assertEquals("定位图片缓存", transport.forkPreviewCalls.first().focus)
            val ready = store.sessionFork.panel.value as? ForkSessionPanel.Ready
            assertNotNull(ready)
            assertFalse(ready.preview.nativeForkSupported)
            assertTrue(ready.preview.memory.contains("定位图片缓存"))

            // Regenerate with updated focus
            store.sessionFork.regenerate("聚焦缓存淘汰策略")
            runCurrent()
            assertEquals(2, transport.forkPreviewCalls.size)
            assertEquals("聚焦缓存淘汰策略", transport.forkPreviewCalls.last().focus)

            // Submit failure must preserve the panel and surface an inline error
            transport.forkSessionException = RuntimeException("网络暂时抖动")
            store.sessionFork.submit(
                strategy = SessionForkStrategy.MEMORY,
                title = "缓存淘汰改造（续）",
                memory = "## 核心目标\n- 修复缓存淘汰",
                focus = "聚焦缓存淘汰策略",
                engineId = "codex",
                initialPrompt = null,
            )
            runCurrent()
            val afterError = store.sessionFork.panel.value as? ForkSessionPanel.Ready
            assertNotNull(afterError)
            assertFalse(afterError.creating)
            assertTrue(afterError.errorMessage?.contains("网络暂时抖动") == true)

            // Retry submit succeeds, dismisses dialog, switches to new session with fork_memory card
            transport.forkSessionException = null
            store.sessionFork.submit(
                strategy = SessionForkStrategy.MEMORY,
                title = "缓存淘汰改造（续）",
                memory = "## 核心目标\n- 修复缓存淘汰",
                focus = "聚焦缓存淘汰策略",
                engineId = "codex",
                initialPrompt = "开始实现 LRU 淘汰",
            )
            runCurrent()

            assertNull(store.sessionFork.panel.value)
            assertEquals("sess_fork_2", store.state.value.activeSessionId)
            val lastCall = transport.forkCalls.last()
            assertEquals(SessionForkStrategy.MEMORY, lastCall.strategy)
            assertEquals("codex", lastCall.engineId)
            assertEquals("缓存淘汰改造（续）", lastCall.title)
            assertEquals("## 核心目标\n- 修复缓存淘汰", lastCall.memory)
            assertEquals("开始实现 LRU 淘汰", lastCall.initialPrompt)

            val activeItems = store.activeTranscript.value.items
            val memTool = activeItems.filterIsInstance<ChatTimelineItem.Tool>().firstOrNull(::isForkMemoryTool)
            assertNotNull(memTool)
            assertEquals("## 核心目标\n- 修复缓存淘汰", memTool.output)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun forkDialogRendersAdaptiveControlsAndForkMemoryCardLinksParent() =
        runDesktopComposeUiTest(width = 900, height = 820) {
            val transport = FakeHubTransport().apply {
                customCapabilities = listOf("stream", "approvals", SESSION_MEMORY_FORK_CAPABILITY)
                customEngines = listOf(dshNoNativeForkEngine(), codexNativeForkEngine())
            }
            val parent = SessionMeta(
                id = "sess_ui_1",
                engineId = "codex",
                cwd = "/tmp/repo",
                title = "接口重构",
                state = SessionState.IDLE,
                createdAt = 10L,
                updatedAt = 20L,
                lastSeq = 1,
            )
            transport.sessions.add(parent)

            val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            val store = ConsoleStore(storeScope, transport)
            try {
                store.bootstrapOrConnect()
                store.selectSession(parent.id)
                store.openForkSessionDialog()

                setContent {
                    MaterialTheme(colorScheme = EverforestColorScheme) {
                        Box(modifier = Modifier.size(900.dp, 820.dp)) {
                            ForkSessionDialog(store = store, state = store.state.value)
                        }
                    }
                }
                waitForIdle()

                onNodeWithTag("fork_session_dialog").assertIsDisplayed()
                // Native fork toggle is shown for Codex (capabilities.fork == true)
                onNodeWithTag("fork_strategy_memory").assertIsDisplayed()
                onNodeWithTag("fork_strategy_native").assertIsDisplayed()
                onNodeWithTag("fork_memory_editor").assertIsDisplayed()
                onNodeWithTag("fork_target_engine_dsh").assertIsDisplayed()
                onNodeWithTag("fork_target_engine_codex").assertIsDisplayed()
                onNodeWithTag("fork_confirm_btn").assertIsDisplayed()

                // Click confirm to create the memory-forked session
                onNodeWithTag("fork_confirm_btn").performClick()
                waitForIdle()

                assertNull(store.sessionFork.panel.value)
                assertEquals("sess_fork_1", store.state.value.activeSessionId)
            } finally {
                storeScope.cancel()
            }
        }

    @Test
    fun forkMemoryCardExpandsAndTriggersParentNavigation() =
        runDesktopComposeUiTest(width = 720, height = 420) {
            var openedParentId: String? = null
            val tool = ChatTimelineItem.Tool(
                id = "fork_memory_abc",
                title = "已继承压缩记忆 · 来自「原会话」",
                kind = ToolKind.THINK,
                status = ToolStatus.COMPLETED,
                input = """{"parentSessionId":"sess_origin","parentTitle":"原会话","parentEngineId":"claude","targetEngineId":"codex","sourceMessageCount":18,"sourceCharCount":9600,"compressedCharCount":360,"focus":"接口重构","touchedFiles":["hub/src/server.ts"]}""",
                output = "## 核心目标\n- 继续接口重构",
                seq = 0,
            )

            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(720.dp, 420.dp)) {
                        ForkMemoryCard(
                            item = tool,
                            defaultExpanded = true,
                            onOpenParentSession = { openedParentId = it },
                        )
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("fork_memory_card_fork_memory_abc").assertIsDisplayed()
            onNodeWithTag("fork_memory_parent_link_fork_memory_abc").performClick()
            waitForIdle()
            assertEquals("sess_origin", openedParentId)
        }
}
