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
import dev.lework.store.*
import dev.lework.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class AgyModePresetsTest {

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private fun agyEngine(
        supportedModes: List<SessionMode> = listOf(
            SessionMode.AUTO,
            SessionMode.DEFAULT,
            SessionMode.BYPASS_PERMISSIONS,
        ),
        defaultMode: SessionMode = SessionMode.AUTO,
    ): EngineInfo = EngineInfo(
        id = "agy",
        displayName = "Google Antigravity (AGY)",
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
        models = listOf(
            EngineModelSpec(id = "gemini-4-neon", name = "Gemini 4 Neon", providerId = "sub_agy"),
            EngineModelSpec(id = "gemini-4-carbon", name = "Gemini 4 Carbon", providerId = "sub_agy"),
        ),
        defaultModel = "gemini-4-neon",
        defaultMode = defaultMode,
        supportedModes = supportedModes,
    )

    private fun claudeEngine(): EngineInfo = EngineInfo(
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
        defaultMode = SessionMode.ACCEPT_EDITS,
        supportedModes = listOf(
            SessionMode.AUTO,
            SessionMode.ACCEPT_EDITS,
            SessionMode.PLAN,
            SessionMode.DEFAULT,
            SessionMode.BYPASS_PERMISSIONS,
        ),
    )

    @Test
    fun menuShowsOnlyOfficialThreeAgyPresetsEvenOnLegacyFiveModeHost() = runComposeUiTest {
        val legacyHostAgy = agyEngine(
            supportedModes = listOf(
                SessionMode.AUTO,
                SessionMode.ACCEPT_EDITS,
                SessionMode.PLAN,
                SessionMode.DEFAULT,
                SessionMode.BYPASS_PERMISSIONS,
            ),
        )
        val state = ConsoleUiState(engines = listOf(legacyHostAgy), selectedEngineId = "agy")
        assertEquals(
            listOf(SessionMode.AUTO, SessionMode.DEFAULT, SessionMode.BYPASS_PERMISSIONS),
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
        onNodeWithText("请求确认").assertIsDisplayed()
        onNodeWithText("Turbo 免审批").assertIsDisplayed()
        onNodeWithText("自动改码").assertDoesNotExist()
        onNodeWithText("仅规划").assertDoesNotExist()

        onNodeWithTag("composer_mode_option_default").performClick()
        assertEquals(SessionMode.DEFAULT, selected)
        assertEquals("请求确认", state.copy(selectedMode = selected!!).composerModeLabel())

        onNodeWithTag("composer_mode_option_bypass_permissions").performClick()
        assertEquals(SessionMode.BYPASS_PERMISSIONS, selected)
        assertEquals("Turbo 免审批", state.copy(selectedMode = selected!!).composerModeLabel())
    }

    @Test
    fun slashModeAliasesAndSafeCyclingAlignWithAgyPresets() {
        val agy = agyEngine()
        val state = ConsoleUiState(engines = listOf(agy), selectedEngineId = "agy", selectedMode = SessionMode.AUTO)

        assertEquals(LocalSlashAction.SwitchMode(SessionMode.DEFAULT), parseLocalSlashAction("/mode request review", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.DEFAULT), parseLocalSlashAction("/mode review-request", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.DEFAULT), parseLocalSlashAction("/mode 请求确认", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.BYPASS_PERMISSIONS), parseLocalSlashAction("/mode turbo", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.AUTO), parseLocalSlashAction("/mode auto", state))

        // Bare `/mode` cycles safely between Auto and Request review and never escalates to Turbo.
        val picked = mutableListOf<SessionMode>()
        val notices = mutableListOf<String>()
        var current = state
        repeat(3) {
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
                onShowNotice = { notices.add(it) },
            )
        }
        assertEquals(listOf(SessionMode.DEFAULT, SessionMode.AUTO, SessionMode.DEFAULT), picked)
        assertEquals("已切换执行模式为「请求确认」", notices.first())
    }

    @Test
    fun switchingDraftFromClaudeToAgyResetsToAgyPresetAndPreservesChoiceAcrossAgyModels() = runTest {
        val claude = claudeEngine()
        val agy = agyEngine()
        val transport = FakeHubTransport().apply { enginesOverride = listOf(claude, agy) }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            store.selectEngineAndModel(claude.id)
            store.startNewDraftSession()
            assertEquals(SessionMode.ACCEPT_EDITS, store.state.value.selectedMode)

            // Switching draft from Claude (ACCEPT_EDITS) to AGY must adopt AGY's default (AUTO).
            store.selectEngineAndModel(agy.id, agy.models.first())
            assertEquals(SessionMode.AUTO, store.state.value.selectedMode)
            assertEquals("自动模式", store.state.value.composerModeLabel())

            // Switching models within AGY preserves the user's explicit Request review choice.
            store.selectMode(SessionMode.DEFAULT)
            store.selectEngineAndModel(agy.id, agy.models.last())
            assertEquals(SessionMode.DEFAULT, store.state.value.selectedMode)
            assertEquals("请求确认", store.state.value.composerModeLabel())

            // Coercing legacy ACCEPT_EDITS directly onto AGY falls back to AUTO.
            assertEquals(SessionMode.AUTO, SessionMode.ACCEPT_EDITS.forEngine(agy))
        } finally {
            scope.cancel()
        }
    }
}
