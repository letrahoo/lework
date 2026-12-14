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
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class CodexAutoReviewTest {
    private val codex = EngineInfo(
        id = "codex", displayName = "Codex", kind = EngineKind.SERVER,
        status = EngineStatus(installed = true, ready = true),
        capabilities = EngineCapabilities(
            permissions = true, images = true, modelSwitch = true, modes = true, history = true, cancel = true,
        ),
        supportedModes = SessionMode.entries.toList(),
    )
    private val state = ConsoleUiState(engines = listOf(codex), selectedEngineId = "codex")

    @Test
    fun menuShowsCodexPresetsAndConfirmsFullAccess() = runComposeUiTest {
        assertEquals(listOf(SessionMode.AUTO, SessionMode.AUTO_REVIEW, SessionMode.FULL_ACCESS), state.availableModes)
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
        onNodeWithText("由 Codex 审批").assertIsDisplayed()
        onNodeWithText("完全访问").assertIsDisplayed()
        onNodeWithText("免审批").assertDoesNotExist()
        onNodeWithTag("composer_mode_option_full_access").performClick()
        assertNull(selected)
        onNodeWithTag("composer_mode_back").performClick()
        assertNull(selected)
        onNodeWithTag("composer_mode_option_auto_review").performClick()
        assertEquals(SessionMode.AUTO_REVIEW, selected)
        assertEquals("由 Codex 审批", state.copy(selectedMode = selected!!).composerModeLabel())
        onNodeWithTag("composer_mode_option_full_access").performClick()
        assertEquals(SessionMode.AUTO_REVIEW, selected)
        onNodeWithText("开启完全访问").performClick()
        assertEquals(SessionMode.FULL_ACCESS, selected)
    }

    @Test
    fun explicitSelectionRoundTripsAndRequiresHostSupport() {
        assertEquals("fullAccess", modeToWire(SessionMode.FULL_ACCESS))
        assertEquals(SessionMode.FULL_ACCESS, parseMode("fullAccess"))
        assertEquals(SessionMode.FULL_ACCESS, ProtocolJson.decodeFromString<SessionMode>("\"fullAccess\""))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.FULL_ACCESS), parseLocalSlashAction("/mode full access", state))
        assertEquals("autoReview", modeToWire(SessionMode.AUTO_REVIEW))
        assertEquals(SessionMode.AUTO_REVIEW, parseMode("autoReview"))
        assertEquals(SessionMode.AUTO_REVIEW, ProtocolJson.decodeFromString<SessionMode>("\"autoReview\""))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.AUTO_REVIEW), parseLocalSlashAction("/mode approve-for-me", state))
        assertEquals(LocalSlashAction.SwitchMode(SessionMode.BYPASS_PERMISSIONS), parseLocalSlashAction("/mode 免审批", state))
        val old = state.copy(engines = listOf(codex.copy(supportedModes = listOf(SessionMode.AUTO))))
        assertFalse(SessionMode.AUTO_REVIEW in old.availableModes)
        assertFalse(SessionMode.FULL_ACCESS in old.availableModes)
        assertEquals(SessionMode.DEFAULT, SessionMode.FULL_ACCESS.forEngine(old.selectedEngine))
        assertEquals(SessionMode.FULL_ACCESS, SessionMode.FULL_ACCESS.forEngine(codex))
        assertEquals(SessionMode.DEFAULT, SessionMode.AUTO_REVIEW.forEngine(old.selectedEngine))
        assertEquals(SessionMode.AUTO_REVIEW, SessionMode.AUTO_REVIEW.forEngine(codex))
        assertEquals(SessionMode.BYPASS_PERMISSIONS, SessionMode.BYPASS_PERMISSIONS.forEngine(old.selectedEngine))
        for (id in listOf("claude", "agy", "pi", "dsh")) {
            val other = state.copy(engines = listOf(codex.copy(id = id)), selectedEngineId = id)
            assertFalse(SessionMode.AUTO_REVIEW in other.availableModes)
            assertFalse(SessionMode.FULL_ACCESS in other.availableModes)
            assertEquals(SessionMode.DEFAULT, SessionMode.FULL_ACCESS.forEngine(other.selectedEngine))
            assertEquals(SessionMode.DEFAULT, SessionMode.AUTO_REVIEW.forEngine(other.selectedEngine))
            assertEquals("自动模式", other.composerModeLabel())
        }
    }
}
