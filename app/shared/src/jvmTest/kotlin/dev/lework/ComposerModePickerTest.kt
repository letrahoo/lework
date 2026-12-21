package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ReasoningEffort
import dev.lework.protocol.SessionMode
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.ui.ClaudeStyleComposer
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.desktop.DesktopComposer
import dev.lework.ui.desktop.DesktopModelPickerDialog
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class ComposerModePickerTest {

    private fun testEngine(
        supportedModes: List<SessionMode> = listOf(
            SessionMode.AUTO,
            SessionMode.ACCEPT_EDITS,
            SessionMode.PLAN,
            SessionMode.DEFAULT,
            SessionMode.BYPASS_PERMISSIONS,
        ),
    ): EngineInfo = EngineInfo(
        id = "agy",
        displayName = "AGY",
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
            EngineModelSpec(
                id = "gemini-4-neon",
                name = "Gemini 4 Neon",
                providerId = "sub_agy",
                efforts = listOf(
                    ReasoningEffort.LOW,
                    ReasoningEffort.MEDIUM,
                    ReasoningEffort.HIGH,
                    ReasoningEffort.XHIGH,
                ),
            ),
        ),
        defaultModel = "gemini-4-neon",
        defaultMode = SessionMode.AUTO,
        defaultEffort = ReasoningEffort.XHIGH,
        supportedModes = supportedModes,
    )

    @Test
    fun desktopModelPickerDialogOmitsExecutionModeSwitcher() = runComposeUiTest {
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(testEngine()),
            selectedEngineId = "agy",
            selectedProviderId = "sub_agy",
            selectedModelId = "gemini-4-neon",
            selectedEffort = ReasoningEffort.XHIGH,
            selectedMode = SessionMode.AUTO,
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
        onNodeWithTag("desktop_model_picker_dialog").assertIsDisplayed()
        onNodeWithTag("picker_footer_mode_btn").assertDoesNotExist()
        onNodeWithTag("composer_mode_menu").assertDoesNotExist()
    }

    @Test
    fun desktopComposerModePillShowsLabelAndSelectsModeDirectlyFromMenu() = runComposeUiTest {
        var pickedMode: SessionMode? = null

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                var selectedMode by remember { mutableStateOf(SessionMode.AUTO) }
                val state = ConsoleUiState(
                    hasEnteredWorkspace = true,
                    connectionStatus = ConnectionStatus.CONNECTED,
                    engines = listOf(testEngine()),
                    selectedEngineId = "agy",
                    selectedProviderId = "sub_agy",
                    selectedModelId = "gemini-4-neon",
                    selectedEffort = ReasoningEffort.XHIGH,
                    selectedMode = selectedMode,
                )
                Box(modifier = Modifier.size(860.dp, 360.dp)) {
                    DesktopComposer(
                        state = state,
                        text = "",
                        onTextChange = {},
                        onOpenWorkspaceDialog = {},
                        onOpenModelPicker = {},
                        onSelectMode = { next ->
                            selectedMode = next
                            pickedMode = next
                        },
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
        onNodeWithTag("composer_mode_btn").assertIsDisplayed()
        onNode(hasText("自动模式"), useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("composer_mode_menu").assertDoesNotExist()

        // Open direct mode selection menu from the composer bar pill
        onNodeWithTag("composer_mode_btn").performClick()
        waitForIdle()
        onNodeWithTag("composer_mode_menu").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_auto").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_default").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_bypass_permissions").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_accept_edits").assertDoesNotExist()
        onNodeWithTag("composer_mode_option_plan").assertDoesNotExist()

        // Directly jump to DEFAULT (Request review) without cycling through intermediate modes
        onNodeWithTag("composer_mode_option_default").performClick()
        waitForIdle()

        assertEquals(SessionMode.DEFAULT, pickedMode)
        onNodeWithTag("composer_mode_menu").assertDoesNotExist()
        onNodeWithText("请求确认", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun desktopComposerSingleModeDoesNotOpenMenu() = runComposeUiTest {
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            engines = listOf(testEngine(supportedModes = listOf(SessionMode.AUTO))),
            selectedEngineId = "agy",
            selectedProviderId = "sub_agy",
            selectedModelId = "gemini-4-neon",
            selectedMode = SessionMode.AUTO,
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(860.dp, 360.dp)) {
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
        onNodeWithTag("composer_mode_btn").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithTag("composer_mode_menu").assertDoesNotExist()
    }

    @Test
    fun mobileComposerModeChipOpensDirectModeMenu() = runComposeUiTest {
        var pickedMode: SessionMode? = null

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                var selectedMode by remember { mutableStateOf(SessionMode.AUTO) }
                val state = ConsoleUiState(
                    hasEnteredWorkspace = true,
                    connectionStatus = ConnectionStatus.CONNECTED,
                    engines = listOf(testEngine()),
                    selectedEngineId = "agy",
                    selectedProviderId = "sub_agy",
                    selectedModelId = "gemini-4-neon",
                    selectedMode = selectedMode,
                )
                Box(modifier = Modifier.size(420.dp, 360.dp)) {
                    ClaudeStyleComposer(
                        state = state,
                        value = TextFieldValue(""),
                        onValueChange = {},
                        onOpenWorkspaceSheet = {},
                        onSelectMode = { next ->
                            selectedMode = next
                            pickedMode = next
                        },
                        onCycleEffort = {},
                        onSend = {},
                        onCancel = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("composer_mode_btn").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithTag("composer_mode_menu").assertIsDisplayed()
        onNodeWithTag("composer_mode_option_bypass_permissions").performClick()
        waitForIdle()

        assertEquals(SessionMode.BYPASS_PERMISSIONS, pickedMode)
        onNodeWithTag("composer_mode_menu").assertDoesNotExist()
        onNodeWithText("Turbo 免审批", useUnmergedTree = true).assertIsDisplayed()
    }
}
