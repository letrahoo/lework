package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.ui.ConsoleApp
import dev.lework.ui.LocalModalEscapeDispatcher
import dev.lework.ui.ModalEscapeDispatcher
import dev.lework.ui.TasksSidebarContent
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileSettingsTest {
    @Test
    fun connectAnotherHostFromSettingsKeepsCurrentConnectionAndDraft() = runDesktopComposeUiTest(width = 360, height = 740) {
        JvmPlatformTestHooks.reset()
        val transport = FakeHubTransport()
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store)
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        val disconnects = runOnIdle {
            store.updateSessionDraft("稍后继续")
            transport.disconnectCallCount
        }
        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithTag("settings_btn_pair_another")
            .assertIsDisplayed()
            .assertTextContains("连接其他", substring = true)
            .performClick()
        onNodeWithTag("mobile_settings_dialog").assertDoesNotExist()
        onNodeWithText("连接其他 Lework Hub 主机").assertIsDisplayed()
        onNodeWithTag("auth_btn_return_workspace").performClick()
        onNodeWithTag("topbar_btn_menu").assertIsDisplayed()
        runOnIdle {
            assertEquals(disconnects, transport.disconnectCallCount)
            assertEquals(transport.hubInfo.id, store.state.value.hub?.id)
            assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
            assertEquals("稍后继续", store.state.value.activeDraftText)
        }
    }

    @Test
    fun settingsFollowHostCapabilitiesAndDismissOneLevelAtATime() = runDesktopComposeUiTest(width = 360, height = 740) {
        JvmPlatformTestHooks.reset()
        val escape = ModalEscapeDispatcher()
        var logouts = 0
        var state by mutableStateOf(
            ConsoleUiState(
                hasEnteredWorkspace = true,
                connectionStatus = ConnectionStatus.CONNECTED,
                hub = HubInfo("home", "工作室", HubRole.SLAVE, PlatformType.DARWIN, "0.11.0"),
                hubFingerprint = "ABCD-1234-ABCD-1234",
                hubCapabilities = setOf(BROWSER_CAPABILITY, HUB_SELF_UPDATE_CAPABILITY),
            ),
        )
        setContent {
            CompositionLocalProvider(LocalModalEscapeDispatcher provides escape) {
                Box(Modifier.width(316.dp)) {
                    TasksSidebarContent(
                        state = state,
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = { logouts++ },
                    )
                }
            }
        }
        onNodeWithTag("drawer_btn_logout").assertDoesNotExist()
        onNodeWithTag("drawer_diagnostics_btn").assertDoesNotExist()
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithTag("drawer_browser_btn").assertIsDisplayed()
        onNodeWithTag("drawer_hub_update_btn").assertIsDisplayed()
        System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
            val image = Image.makeFromBitmap(captureToImage().asSkiaBitmap())
            File(File(dir).apply { mkdirs() }, "mobile_settings.png")
                .writeBytes(requireNotNull(image.encodeToData(EncodedImageFormat.PNG)).bytes)
        }
        onNodeWithTag("drawer_diagnostics_btn").performClick()
        onNodeWithTag("mobile_diagnostics_dialog").assertIsDisplayed()
        runOnIdle { assertTrue(escape.dispatchEscape()) }
        onNodeWithTag("mobile_diagnostics_dialog").assertDoesNotExist()
        onNodeWithTag("mobile_settings_dialog").assertIsDisplayed()
        onNodeWithTag("drawer_hub_update_btn").performClick()
        onNodeWithTag("mobile_hub_update_dialog").assertIsDisplayed()
        runOnIdle { assertTrue(escape.dispatchEscape()) }
        onNodeWithTag("drawer_btn_logout").performScrollTo().performClick()
        onNodeWithTag("drawer_confirm_logout_btn").assertIsDisplayed()
        runOnIdle { assertTrue(escape.dispatchEscape()) }
        assertEquals(0, logouts)
        runOnIdle { state = state.copy(hubCapabilities = emptySet()) }
        onNodeWithTag("drawer_browser_btn").assertDoesNotExist()
        onNodeWithTag("drawer_hub_update_btn").assertDoesNotExist()
        onNodeWithTag("mobile_settings_close_btn").performClick()
        onNodeWithTag("mobile_settings_dialog").assertDoesNotExist()
        onNodeWithTag("drawer_btn_settings").assertIsDisplayed()
    }
}
