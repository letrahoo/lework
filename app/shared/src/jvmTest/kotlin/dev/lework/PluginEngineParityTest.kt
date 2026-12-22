package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ReasoningEffort
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionMode
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.store.canReviewWithCodex
import dev.lework.store.forEngine
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.ExecutionModeDropdownMenu
import dev.lework.ui.OfficialAntigravityMonoIcon
import dev.lework.ui.OfficialOpenAiCodexIcon
import dev.lework.ui.buildAvailableSlashCommands
import dev.lework.ui.composerModeLabel
import dev.lework.ui.modeDisplayLabel
import dev.lework.ui.officialEngineMonoVector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PluginEngineParityTest {

    private fun pluginCodexEngine(): EngineInfo = EngineInfo(
        id = "sandbox-codex",
        displayName = "Codex · 隔离沙盒",
        kind = EngineKind.EMBEDDED,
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
            requiresWorkspace = false,
        ),
        models = listOf(
            EngineModelSpec(
                id = "gpt-6.3-astra",
                name = "GPT-6.3-Astra",
                efforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                    ReasoningEffort.MAX,
                    ReasoningEffort.ULTRA,
                    ReasoningEffort.PERSISTENT,
                ),
                defaultEffort = ReasoningEffort.MEDIUM,
            ),
            EngineModelSpec(
                id = "gpt-6-luna",
                name = "GPT-6-Luna",
                efforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                    ReasoningEffort.MAX,
                ),
                defaultEffort = ReasoningEffort.MEDIUM,
            ),
        ),
        defaultModel = "gpt-6.3-astra",
        defaultMode = SessionMode.AUTO_REVIEW,
        defaultEffort = ReasoningEffort.MEDIUM,
        supportedModes = listOf(
            SessionMode.AUTO,
            SessionMode.AUTO_REVIEW,
            SessionMode.FULL_ACCESS,
            SessionMode.DEFAULT,
            SessionMode.ACCEPT_EDITS,
            SessionMode.PLAN,
            SessionMode.BYPASS_PERMISSIONS,
        ),
        isPlugin = true,
        engineFamily = "codex",
    )

    private fun pluginAgyEngine(): EngineInfo = EngineInfo(
        id = "sandbox-agy",
        displayName = "AGY · 隔离沙盒",
        kind = EngineKind.EMBEDDED,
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
            requiresWorkspace = false,
        ),
        models = listOf(
            EngineModelSpec(
                id = "gemini-4-neon",
                name = "Gemini Neon",
                efforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                ),
                defaultEffort = ReasoningEffort.HIGH,
            ),
            EngineModelSpec(
                id = "gemini-pro-orchestrator-neon",
                name = "Orchestrator (Neon)",
            ),
        ),
        defaultModel = "gemini-4-neon",
        defaultMode = SessionMode.AUTO,
        defaultEffort = ReasoningEffort.HIGH,
        supportedModes = listOf(
            SessionMode.AUTO,
            SessionMode.DEFAULT,
            SessionMode.BYPASS_PERMISSIONS,
        ),
        isPlugin = true,
        engineFamily = "agy",
    )

    @Test
    fun pluginCodexEngineInheritsAutoReviewModesEffortsAndNextTurnRestart() = runComposeUiTest {
        val codex = pluginCodexEngine()
        assertTrue(codex.canReviewWithCodex)
        assertEquals(SessionMode.AUTO_REVIEW, SessionMode.AUTO_REVIEW.forEngine(codex))
        assertEquals(SessionMode.FULL_ACCESS, SessionMode.FULL_ACCESS.forEngine(codex))

        val runningSession = SessionMeta(
            id = "sess_1",
            engineId = codex.id,
            cwd = "/workspace",
            title = "Sandbox Codex",
            state = SessionState.RUNNING,
            createdAt = 1000L,
            updatedAt = 2000L,
            lastSeq = 0,
            mode = SessionMode.AUTO_REVIEW,
            turnStartedAt = 1500L,
        )
        val state = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(codex),
            sessions = listOf(runningSession),
            activeSessionId = runningSession.id,
            selectedEngineId = codex.id,
            selectedModelId = "gpt-6.3-astra",
            selectedMode = SessionMode.AUTO_REVIEW,
            selectedEffort = ReasoningEffort.ULTRA,
        )

        assertEquals(
            listOf(SessionMode.AUTO, SessionMode.AUTO_REVIEW, SessionMode.FULL_ACCESS),
            state.availableModes,
        )
        assertEquals(
            listOf(
                ReasoningEffort.LOW,
                ReasoningEffort.MEDIUM,
                ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH,
                ReasoningEffort.MAX,
                ReasoningEffort.ULTRA,
                ReasoningEffort.PERSISTENT,
            ),
            state.availableEfforts,
        )
        assertEquals("下条 · 由 Codex 审批", state.composerModeLabel())
        assertTrue(state.codexModeForNextMessage)
        assertTrue(state.canRestartCodexTurn)

        var restartedMode: SessionMode? = null
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                ExecutionModeDropdownMenu(
                    expanded = true,
                    state = state,
                    onRestartWithMode = { restartedMode = it },
                    onSelectMode = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithText("由我审批").assertIsDisplayed()
        onNodeWithText("由 Codex 审批").assertIsDisplayed()
        onNodeWithText("完全访问").assertIsDisplayed()

        onNodeWithTag("composer_mode_option_full_access").performClick()
        waitForIdle()
        onNodeWithText("允许免审批执行？").assertIsDisplayed()
        onNodeWithTag("composer_mode_restart").performClick()
        assertEquals(SessionMode.FULL_ACCESS, restartedMode)
    }

    @Test
    fun pluginAgyEngineInheritsOfficialPresetsPerModelEffortsSlashCommandsAndIcons() {
        val agy = pluginAgyEngine()
        val neonState = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(agy),
            selectedEngineId = agy.id,
            selectedModelId = "gemini-4-neon",
            selectedMode = SessionMode.DEFAULT,
            selectedEffort = ReasoningEffort.XHIGH,
        )
        assertEquals(
            listOf(SessionMode.AUTO, SessionMode.DEFAULT, SessionMode.BYPASS_PERMISSIONS),
            neonState.availableModes,
        )
        assertEquals("请求确认", neonState.composerModeLabel())
        assertEquals("Turbo 免审批", modeDisplayLabel(SessionMode.BYPASS_PERMISSIONS, agy.id, agy.engineFamily))
        assertEquals(
            listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH, ReasoningEffort.XHIGH),
            neonState.availableEfforts,
        )

        val orchState = neonState.copy(selectedModelId = "gemini-pro-orchestrator-neon")
        assertEquals(emptyList(), orchState.availableEfforts)

        val commands = buildAvailableSlashCommands(neonState)
        assertTrue(commands.any { it.name == "goal" }, "Plugin AGY engine should inherit AGY fallback slash commands")
        assertTrue(commands.any { it.name == "boost" })

        assertEquals(OfficialAntigravityMonoIcon, officialEngineMonoVector("sandbox-agy"))
        assertEquals(OfficialAntigravityMonoIcon, officialEngineMonoVector("custom-wrapper", "agy"))
        assertEquals(OfficialOpenAiCodexIcon, officialEngineMonoVector("sandbox-codex"))
        assertEquals(OfficialOpenAiCodexIcon, officialEngineMonoVector("custom-wrapper", "codex"))
    }
}
