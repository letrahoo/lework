package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.ExecutionModeDropdownMenu
import dev.lework.ui.composerModeLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class CodexModeSwitchTest {
    private val session = SessionMeta(
        id = "sess_test", engineId = "codex", cwd = "/project", title = "Codex",
        state = SessionState.WAITING_PERMISSION, createdAt = 1, updatedAt = 2,
        lastSeq = 0, model = "gpt-5", mode = SessionMode.DEFAULT,
    )

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private val engine = EngineInfo(
        id = "codex", displayName = "Codex", kind = EngineKind.SERVER,
        status = EngineStatus(installed = true, ready = true),
        capabilities = EngineCapabilities(
            permissions = true, images = true, modelSwitch = true, modes = true, history = true, cancel = true,
        ),
        supportedModes = SessionMode.entries.toList(),
    )

    @Test
    fun draftUsesHostReviewerWhenSwitchingToCodexAndKeepsManualChoiceForModelChanges() = runTest {
        val codex = engine.copy(
            defaultMode = SessionMode.AUTO_REVIEW,
            models = listOf(EngineModelSpec(id = "first", name = "First"), EngineModelSpec(id = "second", name = "Second")),
        )
        val other = engine.copy(id = "claude", defaultMode = SessionMode.AUTO)
        val transport = FakeHubTransport().apply { enginesOverride = listOf(other, codex) }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectEngineAndModel(other.id)
            store.startNewDraftSession()
            assertEquals(SessionMode.AUTO, store.state.value.selectedMode)
            store.selectEngineAndModel(codex.id, codex.models.first())
            assertEquals("由 Codex 审批", store.state.value.composerModeLabel())
            store.selectMode(SessionMode.AUTO)
            store.selectEngineAndModel(codex.id, codex.models.last())
            assertEquals("由我审批", store.state.value.composerModeLabel())
            store.startNewDraftSession()
            assertEquals(SessionMode.AUTO_REVIEW, store.state.value.selectedMode)
            store.sendPrompt("测试默认审批")
            runCurrent()
            assertEquals(SessionMode.AUTO_REVIEW, transport.sentPromptParams.single().mode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun runningCodexRequiresExplicitRestartAndProtectsQueuedMessages() = runComposeUiTest {
        val state = ConsoleUiState(
            engines = listOf(engine), sessions = listOf(session), activeSessionId = session.id, selectedEngineId = "codex",
            connectionStatus = ConnectionStatus.CONNECTED, selectedMode = SessionMode.AUTO_REVIEW,
        )
        assertEquals("下条 · 由 Codex 审批", state.composerModeLabel())
        assertFalse(state.copy(sessions = listOf(session.copy(queuedPrompts = listOf("keep")))).canRestartCodexTurn)
        assertFalse(state.copy(selectedEngineId = "agy").codexModeForNextMessage)
        assertFalse(state.copy(sessions = listOf(session.copy(state = SessionState.IDLE))).codexModeForNextMessage)
        var restart: SessionMode? = null
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                ExecutionModeDropdownMenu(
                    expanded = true, state = state, onSelectMode = { fail("unexpected mode change") },
                    onRestartWithMode = { restart = it }, onDismiss = {},
                )
            }
        }
        fun capture(name: String) {
            val dir = System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() } ?: return
            waitForIdle()
            val image = onNodeWithTag("composer_mode_menu").captureToImage().asSkiaBitmap()
            org.jetbrains.skia.Image.makeFromBitmap(image).encodeToData()?.let {
                java.io.File(dir).mkdirs()
                java.io.File(dir, "codex_$name.png").writeBytes(it.bytes)
            }
        }
        capture("modes")
        onNodeWithTag("composer_mode_option_full_access").performClick()
        capture("switch")
        assertNull(restart)
        onNodeWithTag("composer_mode_restart").performClick()
        assertEquals(SessionMode.FULL_ACCESS, restart)
    }

    @Test
    fun restartWaitsForCancelAndDoesNotSendDraftOrApproveAnything() = runTest {
        val transport = FakeHubTransport().apply {
            enginesOverride = listOf(engine)
            sessions.add(session)
            cancelSessionDelayMs = 100
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.updateSessionDraft("unsent")
            store.selectMode(SessionMode.AUTO)
            assertTrue(transport.cancelledSessionIds.isEmpty())
            assertTrue(transport.sentPrompts.isEmpty())
            store.restartCodexTurn(SessionMode.FULL_ACCESS)
            store.restartCodexTurn(SessionMode.PLAN)
            assertTrue(transport.sentPrompts.isEmpty())
            testScheduler.advanceTimeBy(101)
            runCurrent()
            assertEquals(listOf(session.id), transport.cancelledSessionIds)
            assertTrue(transport.respondedApprovals.isEmpty())
            val prompt = transport.sentPromptParams.single()
            assertEquals(session.id, prompt.sessionId)
            assertEquals(SessionMode.FULL_ACCESS, prompt.mode)
            assertFalse(prompt.text.contains("unsent"))
            assertEquals("unsent", store.state.value.activeDraftText)
            store.startNewDraftSession()
            assertEquals(SessionMode.AUTO, store.state.value.selectedMode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun interruptedContinuationPreservesDraftAndReportsSendFailure() = runTest {
        val transport = FakeHubTransport().apply {
            sessions.add(session)
            sendPromptException = CancellationException("request interrupted")
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.updateSessionDraft("keep this draft")
            store.restartCodexTurn(SessionMode.BYPASS_PERMISSIONS)
            runCurrent()
            assertEquals(listOf(session.id), transport.cancelledSessionIds)
            assertTrue(transport.respondedApprovals.isEmpty())
            assertTrue(transport.sentPrompts.isEmpty())
            assertEquals("keep this draft", store.state.value.activeDraftText)
            assertEquals("本轮已停止，未能继续。请检查会话进度后再发送。", store.state.value.promptErrorText)
            assertNull(store.state.value.cancellingSessionId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellingStoreDuringContinuationDoesNotReportSendFailure() = runTest {
        val transport = FakeHubTransport().apply {
            sessions.add(session)
            sendPromptDelayMs = 100
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.restartCodexTurn(SessionMode.PLAN)
            runCurrent()
            assertEquals(session.id, store.state.value.cancellingSessionId)
            scope.cancel()
            runCurrent()
            assertEquals(listOf(session.id), transport.cancelledSessionIds)
            assertTrue(transport.sentPrompts.isEmpty())
            assertNull(store.state.value.promptErrorText)
            assertNull(store.state.value.cancellingSessionId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedCancellationDoesNotSendAnotherTurn() = runTest {
        val transport = FakeHubTransport().apply {
            sessions.add(session)
            cancelSessionException = IllegalStateException("停止失败")
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.restartCodexTurn(SessionMode.BYPASS_PERMISSIONS)
            runCurrent()
            assertEquals(listOf(session.id), transport.cancelledSessionIds)
            assertTrue(transport.sentPrompts.isEmpty())
            assertEquals("停止失败", store.state.value.promptErrorText)
        } finally {
            scope.cancel()
        }
    }
}
