package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleUiState
import dev.lework.ui.*
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ClaudeModeAlignmentTest {

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private fun claudeEngine(
        supportedModes: List<SessionMode> = listOf(
            SessionMode.AUTO,
            SessionMode.DEFAULT,
            SessionMode.PLAN,
            SessionMode.BYPASS_PERMISSIONS,
        ),
        defaultMode: SessionMode = SessionMode.AUTO,
    ): EngineInfo = EngineInfo(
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
        ),
        models = listOf(EngineModelSpec(id = "claude-sonnet-4-6", name = "Claude Sonnet 4.6")),
        defaultModel = "claude-sonnet-4-6",
        defaultMode = defaultMode,
        supportedModes = supportedModes,
    )

    @Test
    fun menuExposesOnlyFourCuratedClaudeModesInOrderEvenOnLegacyFiveModeHost() = runComposeUiTest {
        val legacyHostClaude = claudeEngine(
            supportedModes = listOf(
                SessionMode.AUTO,
                SessionMode.ACCEPT_EDITS,
                SessionMode.PLAN,
                SessionMode.DEFAULT,
                SessionMode.BYPASS_PERMISSIONS,
            ),
        )
        val state = ConsoleUiState(engines = listOf(legacyHostClaude), selectedEngineId = "claude")
        assertEquals(
            listOf(
                SessionMode.AUTO,
                SessionMode.DEFAULT,
                SessionMode.PLAN,
                SessionMode.BYPASS_PERMISSIONS,
            ),
            state.availableModes,
        )

        var selected: SessionMode? = null
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                ExecutionModeDropdownMenu(
                    expanded = true,
                    state = state,
                    onRestartWithMode = null,
                    onSelectMode = { selected = it },
                    onDismiss = {},
                )
            }
        }

        onNodeWithText("自动模式").assertIsDisplayed()
        onNodeWithText("逐步确认").assertIsDisplayed()
        onNodeWithText("仅规划").assertIsDisplayed()
        onNodeWithText("免审批").assertIsDisplayed()
        onNodeWithText("自动改码").assertDoesNotExist()

        onNodeWithTag("composer_mode_option_plan").performClick()
        assertEquals(SessionMode.PLAN, selected)
        assertEquals("仅规划", state.copy(selectedMode = selected!!).composerModeLabel())
    }

    @Test
    fun menuHonorsHostDisabledAutoOrBypassModesAndSlashCycleNeverEscalatesToBypass() {
        val noAuto = ConsoleUiState(
            engines = listOf(
                claudeEngine(
                    supportedModes = listOf(SessionMode.DEFAULT, SessionMode.PLAN, SessionMode.BYPASS_PERMISSIONS),
                    defaultMode = SessionMode.DEFAULT,
                ),
            ),
            selectedEngineId = "claude",
            selectedMode = SessionMode.DEFAULT,
        )
        assertEquals(
            listOf(SessionMode.DEFAULT, SessionMode.PLAN, SessionMode.BYPASS_PERMISSIONS),
            noAuto.availableModes,
        )

        val fullState = ConsoleUiState(
            engines = listOf(claudeEngine()),
            selectedEngineId = "claude",
            selectedMode = SessionMode.AUTO,
        )
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.DEFAULT), parseLocalSlashAction("/mode manual", fullState))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.ACCEPT_EDITS), parseLocalSlashAction("/mode accept-edits", fullState))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.BYPASS_PERMISSIONS), parseLocalSlashAction("/mode bypass", fullState))

        // Bare `/mode` on Claude cycles through AUTO -> DEFAULT -> PLAN -> AUTO, never into BYPASS_PERMISSIONS.
        val picked = mutableListOf<SessionMode>()
        var current = fullState
        repeat(4) {
            executeLocalSlashAction(
                action = LocalSlashAction.SwitchMode(null),
                state = current,
                onNewSession = {},
                onOpenModelPicker = {},
                onOpenDiff = {},
                onOpenFiles = {},
                onOpenArtifacts = {},
                onOpenUsage = {},
                onOpenAutomations = {},
                onToggleTerminal = {},
                onOpenSearch = {},
                onRenameSession = {},
                onCompactSession = {},
                onForkSession = {},
                onSelectMode = { next ->
                    picked.add(next)
                    current = current.copy(selectedMode = next)
                },
                onSelectEffort = {},
                onShowNotice = {},
            )
        }
        assertEquals(
            listOf(SessionMode.DEFAULT, SessionMode.PLAN, SessionMode.AUTO, SessionMode.DEFAULT),
            picked,
        )
    }
}
