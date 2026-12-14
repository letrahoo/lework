package dev.lework

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import dev.lework.platform.GlobalCliInstallStatus
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.BROWSER_CAPABILITY
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.PlatformType
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.SidebarGroupingMode
import dev.lework.ui.ConsoleApp
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.ProvideConsoleTheme
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP
import dev.lework.ui.desktop.DesktopSettingsDialog
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsNavigationTest {
    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.globalCliStatus = GlobalCliInstallStatus(supported = true)
    }

    @AfterTest
    fun cleanup() {
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.reset()
    }

    private val state = ConsoleUiState(
        hasEnteredWorkspace = true,
        hub = HubInfo("local", "MacBook Pro", HubRole.STANDALONE, PlatformType.DARWIN, "0.11.0"),
        pairedHosts = listOf(PairedHost(hubId = "local", name = "MacBook Pro")),
        discoveredBaseUrl = "https://127.0.0.1:64450",
        hubCapabilities = setOf(BROWSER_CAPABILITY),
    )

    @Composable
    private fun Settings(state: ConsoleUiState, cliRequest: Int = 0, onDismiss: () -> Unit = {}) {
        ProvideConsoleTheme(mode = ConsoleThemeMode.EVERFOREST) {
            DesktopSettingsDialog(
                state = state,
                onDismiss = onDismiss,
                onSwitchHost = {},
                onRemoveHost = {},
                onPairAnotherHost = {},
                autoInstallGlobalCliNonce = cliRequest,
                onLogout = {},
            )
        }
    }

    private fun ComposeUiTest.capture(name: String) {
        val dir = System.getenv("LEWORK_CAPTURE_DIR")?.let(::File) ?: return
        dir.mkdirs()
        val image = onNodeWithTag("desktop_settings_dialog").captureToImage()
        val png = SkiaImage.makeFromBitmap(image.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)
        if (png != null) File(dir, "settings_$name.png").writeBytes(png.bytes)
    }

    @Test
    fun searchAndKeyboardNavigationRespectSelectionAndEscape() = runDesktopComposeUiTest(width = 1280, height = 800) {
        var dismissed = false
        setContent { Settings(state, onDismiss = { dismissed = true }) }
        val search = onNodeWithTag("settings_search")
        search.assertIsFocused()
        onNodeWithTag("settings_tab_general").assertIsSelected()
        onNodeWithTag("settings_providers_section").assertDoesNotExist()
        capture("general")
        search.performTextInput("Appearance")
        onNodeWithTag("settings_appearance_section").assertIsDisplayed()
        onNodeWithTag("settings_tab_general").assertDoesNotExist()
        search.performKeyInput { pressKey(Key.Enter) }
        onNodeWithTag("settings_tab_appearance").assertIsSelected()
        onNodeWithTag("settings_tab_general").assertIsDisplayed()
        capture("appearance")
        search.performTextInput("版本")
        onNodeWithTag("settings_tab_updates").assertIsSelected()
        search.performKeyInput { pressKey(Key.DirectionDown) }
        onNodeWithTag("settings_tab_about").assertIsSelected()
        onNodeWithTag("settings_diagnostic_summary_card").assertIsDisplayed()
        search.performKeyInput { pressKey(Key.Escape) }
        onNodeWithTag("settings_tab_appearance").assertIsSelected()
        search.performTextInput("定时任务")
        onNodeWithText("⇧⌘T").assertIsDisplayed()
        onNodeWithText("新建会话").assertDoesNotExist()
        search.performTextReplacement("模型")
        onNodeWithTag("settings_tab_providers").assertIsSelected()
        search.performTextReplacement("no such setting")
        onNodeWithText("没有匹配的设置").assertIsDisplayed()
        onNodeWithTag("settings_clear_search").performClick()
        onNodeWithTag("settings_tab_appearance").assertIsSelected()
        search.assertIsFocused()
        onNodeWithTag("desktop_settings_dialog").performKeyInput { pressKey(Key.Escape) }
        runOnIdle { assertTrue(dismissed) }
    }

    @Test
    fun smallWindowSupportsScrollingAndLiveCapabilityChanges() = runDesktopComposeUiTest(width = 760, height = 520) {
        var current by mutableStateOf(state)
        setContent { Settings(current) }
        onNodeWithTag("settings_manage_hosts").performScrollTo().performClick()
        onNodeWithTag("settings_tab_hosts").assertIsSelected()
        capture("hosts")
        onNodeWithTag("settings_btn_logout").performScrollTo().assertIsDisplayed()
        onNodeWithTag("settings_tab_browser").performClick()
        onNodeWithTag("browser_settings_section").assertIsDisplayed()
        runOnIdle { current = current.copy(hubCapabilities = emptySet()) }
        onNodeWithTag("settings_tab_browser").assertDoesNotExist()
        onNodeWithTag("settings_tab_general").assertIsSelected()
        onNodeWithTag("settings_tab_shortcuts").performClick()
        onNodeWithText("换行").performScrollTo().assertIsDisplayed()
        onNodeWithTag("settings_tab_about").performScrollTo().performClick()
        onNodeWithTag("settings_diagnostic_summary_card").assertIsDisplayed()
        onNodeWithTag("settings_tab_shortcuts").performScrollTo().performClick()
        onNodeWithText("换行").assertIsDisplayed()
        capture("compact")
    }

    @Test
    fun menuRegistrationOpensCliOnceEvenWhenNavigatingAwayAndBack() = runDesktopComposeUiTest {
        var calls = 0
        JvmPlatformTestHooks.onInstallGlobalCli = {
            calls++
            Result.success(GlobalCliInstallStatus(supported = true, installed = true, inShellPath = true))
        }
        var request by mutableIntStateOf(0)
        setContent { Settings(state, request) }
        onNodeWithTag("settings_search").performTextInput("主题")
        runOnIdle { request++ }
        onNodeWithTag("settings_tab_cli").assertIsSelected()
        onNodeWithTag("settings_global_cli_badge").assertTextContains("已注册")
        onNodeWithTag("settings_tab_providers").performClick()
        onNodeWithTag("settings_tab_cli").performClick()
        waitForIdle()
        assertEquals(1, calls)
    }

    @Test
    fun generalControlsUpdateTheWorkspaceAndRestoreSidebarDefaults() = runDesktopComposeUiTest(width = 1280, height = 800) {
        lateinit var store: ConsoleStore
        DesktopSidebarResizeTestHooks.savedSidebarWidthDp = 380f
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, FakeHubTransport()) }
            ConsoleApp(externalStore = store, autoBootstrap = true)
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithTag("settings_sidebar_width").performTouchInput { click(androidx.compose.ui.geometry.Offset(width * 0.25f, center.y)) }
        waitForIdle()
        assertTrue((DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: 380f) < 380f)
        onNodeWithTag("settings_group_time").performClick()
        waitForIdle()
        assertEquals(SidebarGroupingMode.TIME, store.state.value.sidebarGroupingMode)
        onNodeWithTag("settings_sidebar_visible").performClick()
        onNodeWithTag("desktop_permanent_sidebar").assertDoesNotExist()
        onNodeWithTag("settings_restore_defaults").performClick()
        onNodeWithTag("settings_group_project").assertIsSelected()
        onNodeWithTag("desktop_permanent_sidebar").assertExists()
        assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, DesktopSidebarResizeTestHooks.savedSidebarWidthDp)
        onNodeWithTag("settings_restore_defaults").assertDoesNotExist()
    }
}
