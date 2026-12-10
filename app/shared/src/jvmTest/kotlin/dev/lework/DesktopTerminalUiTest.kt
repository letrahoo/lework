package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.ExternalAppOption
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ReasoningEffort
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
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private class TerminalRecordingTransport(
    val base: FakeHubTransport = FakeHubTransport(),
) : HubTransport by base {
    val openedRequests = mutableListOf<TerminalOpenParams>()
    val writtenInputs = mutableListOf<Pair<String, String>>()
    val closedTerminalIds = mutableListOf<String>()
    private var nextTermSeq = 1
    private var nextOutputSeq = 10

    private val _outputs = MutableSharedFlow<TerminalOutputNotification>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val terminalOutputs: SharedFlow<TerminalOutputNotification> = _outputs.asSharedFlow()

    private val _exits = MutableSharedFlow<TerminalExitedNotification>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val terminalExits: SharedFlow<TerminalExitedNotification> = _exits.asSharedFlow()

    @OptIn(ExperimentalEncodingApi::class)
    override suspend fun openTerminal(params: TerminalOpenParams): TerminalOpenResult {
        openedRequests += params
        val id = "term_${nextTermSeq++}"
        val isEngine = params.mode != TerminalLaunchMode.SHELL && params.sessionId != null
        val targetKind = if (isEngine) TerminalTargetKind.ENGINE_CLI else TerminalTargetKind.SHELL
        val title = if (isEngine) "AGY · lework" else "zsh · lework"
        val banner = if (isEngine) {
            "Resumed AGY conversation conv-777\r\nBUILD_MARKER_ONE\r\n"
        } else {
            "lework% \r\n"
        }
        return TerminalOpenResult(
            terminal = TerminalSessionInfo(
                terminalId = id,
                sessionId = params.sessionId,
                engineId = if (isEngine) "agy" else null,
                targetKind = targetKind,
                title = title,
                cwd = params.cwd ?: "/workspace/lework",
                commandPreview = if (isEngine) "agy --conversation conv-777" else "zsh",
                cols = params.cols ?: 100,
                rows = params.rows ?: 24,
                running = true,
                createdAt = 1_760_000_000_000L,
            ),
            replayDataBase64 = Base64.encode(banner.encodeToByteArray()),
            replaySeq = 1,
        )
    }

    override suspend fun writeTerminal(terminalId: String, data: String, isBase64: Boolean) {
        writtenInputs += terminalId to data
    }

    override suspend fun resizeTerminal(terminalId: String, cols: Int, rows: Int) = Unit

    override suspend fun closeTerminal(terminalId: String) {
        closedTerminalIds += terminalId
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun pushTextOutput(terminalId: String, text: String) {
        _outputs.tryEmit(
            TerminalOutputNotification(
                terminalId = terminalId,
                seq = nextOutputSeq++,
                dataBase64 = Base64.encode(text.encodeToByteArray()),
            ),
        )
    }
}

@OptIn(ExperimentalTestApi::class)
class DesktopTerminalUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(
            ExternalAppOption("rex", "Rex"),
            ExternalAppOption("iterm", "iTerm2"),
        )
        JvmPlatformTestHooks.canOpenExternalAppPaths = true
        DesktopSidebarResizeTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun opensDefaultEngineTaskTerminalSupportsSidecarShellTabAndInTerminalFind() = runDesktopComposeUiTest(
        width = 1320,
        height = 860,
    ) {
        val caps = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
        )
        val fakeBase = FakeHubTransport().apply {
            customEngines = listOf(
                EngineInfo(
                    id = "agy",
                    displayName = "Google Antigravity (AGY)",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = caps,
                    models = listOf(
                        EngineModelSpec(
                            id = "gemini-2.5-pro",
                            name = "Gemini 2.5 Pro",
                            efforts = listOf(ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                        ),
                    ),
                    defaultModel = "gemini-2.5-pro",
                ),
            )
            sessions = mutableListOf(
                SessionMeta(
                    id = "host:agy:conv-777",
                    engineId = "agy",
                    cwd = "/workspace/lework",
                    title = "桌面内置终端开发",
                    state = SessionState.IDLE,
                    createdAt = 1_760_000_000_000L,
                    updatedAt = 1_760_000_010_000L,
                    lastSeq = 1,
                ),
            )
        }
        val transport = TerminalRecordingTransport(fakeBase)
        lateinit var storeRef: ConsoleStore

        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport) }
            storeRef = store
            ConsoleApp(externalStore = store)
        }

        waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.hasEnteredWorkspace }
        runOnIdle { storeRef.selectSession("host:agy:conv-777") }
        waitForIdle()

        // 1. Topbar terminal toggle button is visible; clicking it opens the bottom terminal dock
        //    and defaults to AUTO mode bound to the active AGY session.
        onNodeWithTag("topbar_btn_terminal").assertIsDisplayed().performClick()
        waitForIdle()

        onNodeWithTag("desktop_terminal_dock").assertIsDisplayed()
        assertEquals(1, transport.openedRequests.size)
        assertEquals("host:agy:conv-777", transport.openedRequests.first().sessionId)
        assertEquals(TerminalLaunchMode.AUTO, transport.openedRequests.first().mode)
        onNodeWithTag("desktop_terminal_tab_tab_1")
            .assertIsDisplayed()
            .assertTextContains("AGY · lework")

        // 2. Stream live output into the engine terminal and verify in-terminal Find (`⌘F` / find button)
        transport.pushTextOutput("term_1", " compiling...\r\nBUILD_MARKER_TWO\r\n")
        waitForIdle()

        onNodeWithTag("desktop_terminal_btn_find").performClick()
        waitForIdle()
        onNodeWithTag("desktop_terminal_find_bar").assertIsDisplayed()
        onNodeWithTag("desktop_terminal_find_input").performTextReplacement("BUILD_MARKER")
        waitForIdle()
        onNodeWithText("2/2").assertIsDisplayed()

        onNodeWithTag("desktop_terminal_find_prev").performClick()
        waitForIdle()
        onNodeWithText("1/2").assertIsDisplayed()

        onNodeWithTag("desktop_terminal_find_close").performClick()
        waitForIdle()
        onAllNodesWithTag("desktop_terminal_find_bar").assertCountEquals(0)

        // 3. Clicking `+` opens a sidecar interactive workspace Shell tab right alongside the engine task
        onNodeWithTag("desktop_terminal_new_shell_btn").performClick()
        waitForIdle()
        assertEquals(2, transport.openedRequests.size)
        assertEquals(TerminalLaunchMode.SHELL, transport.openedRequests[1].mode)
        onNodeWithTag("desktop_terminal_tab_tab_2")
            .assertIsDisplayed()
            .assertTextContains("zsh · lework")

        // 4. Collapsing the dock hides the bottom panel while keeping terminals alive; closing tabs sends terminal.close
        onNodeWithTag("desktop_terminal_btn_collapse").performClick()
        waitForIdle()
        onAllNodesWithTag("desktop_terminal_dock").assertCountEquals(0)

        onNodeWithTag("topbar_btn_terminal").performClick()
        waitForIdle()
        onNodeWithTag("desktop_terminal_dock").assertIsDisplayed()

        onNodeWithTag("desktop_terminal_tab_close_tab_2").performClick()
        waitForIdle()
        assertTrue(transport.closedTerminalIds.contains("term_2"))
    }
}
