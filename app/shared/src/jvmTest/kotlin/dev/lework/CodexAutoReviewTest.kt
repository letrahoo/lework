package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.protocol.*
import dev.lework.store.ConsoleUiState
import dev.lework.store.forEngine
import dev.lework.store.modeToWire
import dev.lework.store.parseMode
import dev.lework.ui.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(ExperimentalTestApi::class)
class CodexAutoReviewTest {
    private val codex = EngineInfo(
        id = "codex", displayName = "Codex", kind = EngineKind.SERVER,
        status = EngineStatus(installed = true, ready = true),
        capabilities = EngineCapabilities(
            permissions = true, images = true, modelSwitch = true, modes = true, history = true, cancel = true,
        ),
        supportedModes = listOf(SessionMode.AUTO, SessionMode.AUTO_REVIEW, SessionMode.BYPASS_PERMISSIONS),
    )
    private val state = ConsoleUiState(engines = listOf(codex), selectedEngineId = "codex")

    @Test
    fun menuDistinguishesManualAutomaticAndBlockedEscalations() = runComposeUiTest {
        var selected: SessionMode? = null
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                ExecutionModeDropdownMenu(
                    expanded = true, state = state, onRestartWithMode = null,
                    onSelectMode = { selected = it }, onDismiss = {},
                )
            }
        }
        onNodeWithText("由我审批").assertIsDisplayed()
        onNodeWithText("免审批").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_auto_review").performClick()
        assertEquals(SessionMode.AUTO_REVIEW, selected)
        assertEquals("由 Codex 审批", state.copy(selectedMode = selected!!).composerModeLabel())
    }

    @Test
    fun explicitSelectionRoundTripsAndRequiresHostSupport() {
        assertEquals("autoReview", modeToWire(SessionMode.AUTO_REVIEW))
        assertEquals(SessionMode.AUTO_REVIEW, parseMode("autoReview"))
        assertEquals(SessionMode.AUTO_REVIEW, ProtocolJson.decodeFromString<SessionMode>("\"autoReview\""))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.AUTO_REVIEW), parseLocalSlashAction("/mode approve-for-me", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.BYPASS_PERMISSIONS), parseLocalSlashAction("/mode 免审批", state))
        val old = state.copy(engines = listOf(codex.copy(supportedModes = listOf(SessionMode.AUTO))))
        assertFalse(SessionMode.AUTO_REVIEW in old.availableModes)
        assertEquals(SessionMode.DEFAULT, SessionMode.AUTO_REVIEW.forEngine(old.selectedEngine))
        assertEquals(SessionMode.AUTO_REVIEW, SessionMode.AUTO_REVIEW.forEngine(codex))
        assertEquals(SessionMode.BYPASS_PERMISSIONS, SessionMode.BYPASS_PERMISSIONS.forEngine(old.selectedEngine))
        for (id in listOf("claude", "agy", "pi", "dsh")) {
            val other = state.copy(engines = listOf(codex.copy(id = id)), selectedEngineId = id)
            assertFalse(SessionMode.AUTO_REVIEW in other.availableModes)
            assertEquals(SessionMode.DEFAULT, SessionMode.AUTO_REVIEW.forEngine(other.selectedEngine))
            assertEquals("自动模式", other.composerModeLabel())
        }
    }
}
