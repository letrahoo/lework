package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.*
import dev.lework.ui.desktop.DesktopComposer
import dev.lework.ui.desktop.DesktopModelPickerDialog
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
class CapabilityGatingAndControlsTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private fun dshNoImageNoForkEngine(): EngineInfo = EngineInfo(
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
        models = listOf(
            EngineModelSpec(
                id = "deepseek-chat",
                name = "DeepSeek Chat",
                efforts = emptyList(),
            ),
        ),
        defaultModel = "deepseek-chat",
        supportedModes = emptyList(),
    )

    private fun claudeFullEngine(): EngineInfo = EngineInfo(
        id = "claude",
        displayName = "Claude Code",
        kind = EngineKind.CLI,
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
            steer = true,
        ),
        models = listOf(
            EngineModelSpec(
                id = "claude-opus-4-6",
                name = "Claude Opus 4.6",
                efforts = listOf(ReasoningEffort.OFF, ReasoningEffort.MINIMAL, ReasoningEffort.LOW, ReasoningEffort.HIGH),
                defaultEffort = ReasoningEffort.HIGH,
            ),
        ),
        defaultModel = "claude-opus-4-6",
        defaultEffort = ReasoningEffort.HIGH,
        supportedModes = listOf(SessionMode.AUTO, SessionMode.PLAN, SessionMode.DEFAULT),
    )

    @Test
    fun capabilitiesStrictlyGateModesEffortsAndSlashCommands() {
        val noModesEngine = dshNoImageNoForkEngine()
        val session = SessionMeta(
            id = "sess_dsh_1",
            engineId = "dsh",
            cwd = "/tmp/demo",
            title = "DSH 会话",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
        )
        val gatedState = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(noModesEngine),
            sessions = listOf(session),
            activeSessionId = session.id,
            selectedEngineId = "dsh",
            selectedModelId = "deepseek-chat",
        )

        assertTrue(gatedState.availableModes.isEmpty())
        assertTrue(gatedState.availableEfforts.isEmpty())
        assertFalse(gatedState.selectedEngineSupportsModes)
        assertFalse(gatedState.selectedEngineSupportsImages)
        assertTrue(gatedState.selectedEngineSupportsCompact)
        assertFalse(gatedState.selectedEngineSupportsFork)

        val dshCommands = buildAvailableSlashCommands(gatedState).map { it.name }.toSet()
        assertFalse("mode" in dshCommands)
        assertFalse("effort" in dshCommands)
        assertTrue("compact" in dshCommands)
        assertFalse("fork" in dshCommands)
        assertNull(parseLocalSlashAction("/fork 分支", gatedState))
        assertEquals(LocalSlashAction.CompactSession("精简日志"), parseLocalSlashAction("/compact 精简日志", gatedState))

        val fullEngine = claudeFullEngine()
        val claudeSession = session.copy(id = "sess_claude_1", engineId = "claude")
        val fullState = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(fullEngine),
            sessions = listOf(claudeSession),
            activeSessionId = claudeSession.id,
            selectedEngineId = "claude",
            selectedModelId = "claude-opus-4-6",
        )
        assertEquals(
            listOf(ReasoningEffort.OFF, ReasoningEffort.MINIMAL, ReasoningEffort.LOW, ReasoningEffort.HIGH),
            fullState.availableEfforts,
        )
        assertEquals("关闭", effortDisplayLabel(ReasoningEffort.OFF))
        assertEquals("极简", effortDisplayLabel(ReasoningEffort.MINIMAL))
        assertEquals(LocalSlashAction.SwitchEffort(ReasoningEffort.OFF), parseLocalSlashAction("/effort 关闭", fullState))
        assertEquals(LocalSlashAction.SwitchEffort(ReasoningEffort.MINIMAL), parseLocalSlashAction("/effort minimal", fullState))
        assertEquals(LocalSlashAction.ForkSession("方案B"), parseLocalSlashAction("/fork 方案B", fullState))
    }

    @Test
    fun desktopModelPickerHidesReasoningColumnWhenModelHasNoEfforts() = runDesktopComposeUiTest(width = 760, height = 500) {
        val state = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(dshNoImageNoForkEngine()),
            selectedEngineId = "dsh",
            selectedModelId = "deepseek-chat",
        )
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                DesktopModelPickerDialog(
                    state = state,
                    onSelectEngineAndModel = { _, _, _ -> },
                    onSelectEffort = {},
                    onToggleFavoriteModel = { _, _, _ -> },
                    onDismiss = {},
                )
            }
        }
        waitForIdle()
        onNodeWithTag("picker_reasoning_header", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun desktopComposerHidesImageAndModeControlsWhenEngineCapabilitiesDisableThem() =
        runDesktopComposeUiTest(width = 860, height = 320) {
            val state = ConsoleUiState(
                hasEnteredWorkspace = true,
                connectionStatus = ConnectionStatus.CONNECTED,
                engines = listOf(dshNoImageNoForkEngine()),
                selectedEngineId = "dsh",
                selectedModelId = "deepseek-chat",
            )
            setContent {
                MaterialTheme(colorScheme = EverforestColorScheme) {
                    Box(modifier = Modifier.size(860.dp, 320.dp)) {
                        DesktopComposer(
                            state = state,
                            text = "",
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
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("composer_add_image_btn").assertDoesNotExist()
            onNodeWithTag("composer_mode_btn").assertDoesNotExist()
            onNodeWithTag("composer_add_file_btn").assertIsDisplayed()
        }

    @Test
    fun consoleStoreDispatchesCompactAndForkAndSwitchesToForkedSession() = runTest {
        val transport = FakeHubTransport()
        val parent = SessionMeta(
            id = "sess_parent_1",
            engineId = "claude",
            cwd = "/tmp/demo",
            title = "主对话",
            state = SessionState.IDLE,
            createdAt = 10L,
            updatedAt = 20L,
            lastSeq = 0,
        )
        transport.sessions.add(0, parent)
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(parent.id)
            runCurrent()

            store.compactActiveSession("聚焦构建脚本")
            runCurrent()
            assertEquals(1, transport.compactCalls.size)
            assertEquals("sess_parent_1", transport.compactCalls.first().sessionId)
            assertEquals("聚焦构建脚本", transport.compactCalls.first().instructions)

            store.forkActiveSession("分支验证")
            runCurrent()
            assertEquals(1, transport.forkCalls.size)
            assertEquals("sess_fork_1", store.state.value.activeSessionId)
            assertNotNull(store.state.value.sessions.firstOrNull { it.id == "sess_fork_1" && it.title == "分支验证" })
        } finally {
            storeScope.cancel()
        }
    }
}
