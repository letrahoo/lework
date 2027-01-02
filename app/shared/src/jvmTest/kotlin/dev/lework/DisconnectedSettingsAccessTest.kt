package dev.lework

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import dev.lework.platform.GitHubReleaseFetchPayload
import dev.lework.platform.GlobalCliInstallStatus
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import dev.lework.ui.ConsoleThemeMode
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage

@OptIn(ExperimentalTestApi::class)
class DisconnectedSettingsAccessTest {
    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.globalCliStatus = GlobalCliInstallStatus(
            supported = true,
            installed = false,
            installDirectory = "/opt/homebrew/bin",
            detail = "点击按钮将 lework 注册到全局命令行目录",
        )
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun DesktopComposeUiTest.captureIfEnabled(fileName: String) {
        val dir = System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() } ?: return
        val outDir = File(dir).apply { mkdirs() }
        SkiaImage.makeFromBitmap(captureToImage().asSkiaBitmap())
            .encodeToData(EncodedImageFormat.PNG)
            ?.let { File(outDir, fileName).writeBytes(it.bytes) }
    }

    @Test
    fun desktopDisconnectedScreenOpensSettingsAndRegistersGlobalLeworkCli() = runDesktopComposeUiTest(
        width = 1120,
        height = 760,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.appVersionOverride = "Lework Desktop v0.15.1"
        var installCalls = 0
        JvmPlatformTestHooks.onInstallGlobalCli = {
            installCalls++
            val next = GlobalCliInstallStatus(
                supported = true,
                installed = true,
                installedPath = "/opt/homebrew/bin/lework",
                launcherTargetPath = "/Users/dev/lework/hub/bin/hub.js",
                inShellPath = true,
                installDirectory = "/opt/homebrew/bin",
                detail = "已注册到 /opt/homebrew/bin/lework，重开或当前终端可直接运行 lework",
            )
            JvmPlatformTestHooks.globalCliStatus = next
            Result.success(next)
        }

        lateinit var storeRef: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, FakeHubTransport()).also { storeRef = it } }
            ConsoleApp(externalStore = store, autoBootstrap = false)
        }

        waitForIdle()
        assertFalse(storeRef.state.value.hasEnteredWorkspace)
        onNodeWithTag("auth_splash_container").assertIsDisplayed()
        onNodeWithTag("auth_btn_settings").assertIsDisplayed()
        captureIfEnabled("desktop_disconnected_splash.png")

        onNodeWithTag("auth_btn_settings").performClick()
        waitForIdle()
        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onAllNodesWithTag("settings_btn_pair_another").assertCountEquals(0)
        onAllNodesWithTag("settings_manage_hosts").assertCountEquals(0)
        captureIfEnabled("desktop_disconnected_settings_general.png")

        onNodeWithTag("settings_tab_cli").performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag("settings_global_cli_badge").assertTextContains("未注册")
        captureIfEnabled("desktop_disconnected_settings_cli.png")

        onNodeWithTag("settings_btn_install_global_cli").performScrollTo().performClick()
        waitForIdle()
        assertEquals(1, installCalls)
        onNodeWithTag("settings_global_cli_badge").assertTextContains("已注册")
        onNodeWithTag("settings_global_cli_path").assertTextContains("/opt/homebrew/bin/lework", substring = true)

        onNodeWithTag("desktop_settings_dialog").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onAllNodesWithTag("desktop_settings_dialog").assertCountEquals(0)
        onNodeWithTag("auth_btn_settings").assertIsDisplayed()
    }

    @Test
    fun desktopDisconnectedMenuSignalsOpenSettingsAndAutoRegisterCli() = runDesktopComposeUiTest(
        width = 1120,
        height = 760,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        var installCalls = 0
        JvmPlatformTestHooks.onInstallGlobalCli = {
            installCalls++
            val next = GlobalCliInstallStatus(
                supported = true,
                installed = true,
                installedPath = "/opt/homebrew/bin/lework",
                inShellPath = true,
                installDirectory = "/opt/homebrew/bin",
                detail = "已注册到 /opt/homebrew/bin/lework",
            )
            JvmPlatformTestHooks.globalCliStatus = next
            Result.success(next)
        }

        var openSettingsSignal by mutableIntStateOf(0)
        var registerCliSignal by mutableIntStateOf(0)
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, FakeHubTransport()) }
            ConsoleApp(
                externalStore = store,
                autoBootstrap = false,
                openSettingsSignal = openSettingsSignal,
                registerGlobalCliSignal = registerCliSignal,
            )
        }

        waitForIdle()
        runOnIdle { openSettingsSignal++ }
        waitForIdle()
        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onNodeWithTag("settings_tab_general").assertIsSelected()

        onNodeWithTag("desktop_settings_close_btn").performClick()
        waitForIdle()
        onAllNodesWithTag("desktop_settings_dialog").assertCountEquals(0)

        runOnIdle { registerCliSignal++ }
        waitForIdle()
        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onNodeWithTag("settings_tab_cli").assertIsSelected()
        onNodeWithTag("settings_global_cli_badge").assertTextContains("已注册")
        assertEquals(1, installCalls)
    }

    @Test
    fun desktopDisconnectedSettingsShowsOfflinePairedHostsWithoutLogoutAndSupportsAppUpdateDialog() =
        runDesktopComposeUiTest(
            width = 1120,
            height = 760,
        ) {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            JvmPlatformTestHooks.appVersionOverride = "0.15.0"
            JvmPlatformTestHooks.pairedHosts = listOf(
                PairedHost(
                    hubId = "hub_mini",
                    name = "Mac Mini",
                    endpoints = listOf("https://192.168.31.213:64450"),
                    lastKnownVersion = "0.15.1",
                ),
            )
            JvmPlatformTestHooks.activeHostId = "hub_mini"
            JvmPlatformTestHooks.onFetchLatestRelease = { _, _ ->
                Result.success(
                    GitHubReleaseFetchPayload(
                        jsonBody = """
                            {
                              "tag_name": "v0.16.0",
                              "name": "v0.16.0",
                              "body": "### What's New\n- Disconnected settings support",
                              "html_url": "https://github.com/letrahoo/lework/releases/tag/v0.16.0",
                              "published_at": "2027-01-02T00:00:00Z",
                              "assets": []
                            }
                        """.trimIndent(),
                    ),
                )
            }

            lateinit var storeRef: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, FakeHubTransport()).also { storeRef = it } }
                ConsoleApp(externalStore = store, autoBootstrap = false)
            }

            waitForIdle()
            // Switch to card mode so we also cover auth_btn_settings and Ctrl+, shortcut outside splash mode.
            onNodeWithTag("auth_btn_toggle_manual").performClick()
            waitForIdle()
            onNodeWithTag("auth_manual_host_input").performScrollTo().assertIsDisplayed()
            captureIfEnabled("desktop_disconnected_card.png")

            onNodeWithTag("auth_manual_host_input").performClick()
            onNodeWithTag("auth_manual_host_input").performKeyInput {
                withKeyDown(Key.CtrlLeft) { pressKey(Key.Comma) }
            }
            waitForIdle()
            onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
            onNodeWithTag("desktop_settings_close_btn").performClick()
            waitForIdle()
            onAllNodesWithTag("desktop_settings_dialog").assertCountEquals(0)

            onNodeWithTag("auth_btn_settings").performClick()
            waitForIdle()
            onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
            onAllNodesWithTag("settings_btn_pair_another").assertCountEquals(0)
            onAllNodesWithTag("settings_manage_hosts").assertCountEquals(0)

            onNodeWithTag("settings_tab_hosts").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("未连接").assertIsDisplayed()
            onAllNodesWithTag("settings_btn_logout").assertCountEquals(0)
            onAllNodesWithTag("settings_tab_providers").assertCountEquals(0)
            onAllNodesWithTag("settings_tab_browser").assertCountEquals(0)
            onAllNodesWithTag("settings_tab_hub_updates").assertCountEquals(0)
            onNodeWithTag("settings_btn_remove_host_hub_mini").performScrollTo().assertIsDisplayed()
            onNodeWithTag("settings_switch_host_hub_mini").performScrollTo().assertIsDisplayed()

            onNodeWithTag("settings_tab_notifications").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("仅本机设置").assertIsDisplayed()

            onNodeWithTag("settings_tab_updates").performScrollTo().performClick()
            waitForIdle()
            runOnIdle { storeRef.checkForAppUpdates(manual = true, openDialog = true) }
            waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.appUpdate.showUpdateDialog }
            onNodeWithText("发现新版本 v0.16.0", substring = true).assertIsDisplayed()
        }

    @Test
    fun desktopPairAnotherHostEscapeClosesSettingsFirstAndStaysOnPicker() = runDesktopComposeUiTest(
        width = 1120,
        height = 760,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        lateinit var storeRef: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, FakeHubTransport()).also { storeRef = it } }
            ConsoleApp(externalStore = store, autoBootstrap = true)
        }

        waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.hasEnteredWorkspace }
        runOnIdle { storeRef.preparePairAnotherHost() }
        waitUntil(timeoutMillis = 5_000L) {
            !storeRef.state.value.hasEnteredWorkspace && storeRef.state.value.canReturnToWorkspace
        }

        onNodeWithTag("auth_btn_return_workspace").assertIsDisplayed()
        onNodeWithTag("auth_btn_settings").performClick()
        waitForIdle()
        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onAllNodesWithTag("settings_btn_pair_another").assertCountEquals(0)

        onNodeWithTag("desktop_settings_dialog").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onAllNodesWithTag("desktop_settings_dialog").assertCountEquals(0)
        assertFalse(storeRef.state.value.hasEnteredWorkspace)
        onNodeWithTag("auth_btn_return_workspace").assertIsDisplayed()

        onNodeWithTag("auth_btn_return_workspace").performClick()
        waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.hasEnteredWorkspace }
    }

    @Test
    fun desktopDisconnectedSettingsStaysOpenWhenBackgroundConnectSucceeds() = runDesktopComposeUiTest(
        width = 1120,
        height = 760,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        lateinit var storeRef: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, FakeHubTransport()).also { storeRef = it } }
            ConsoleApp(externalStore = store, autoBootstrap = false)
        }

        waitForIdle()
        onNodeWithTag("auth_btn_settings").performClick()
        waitForIdle()
        onNodeWithTag("settings_tab_cli").performScrollTo().performClick()
        onNodeWithTag("settings_tab_cli").assertIsSelected()

        runOnIdle { storeRef.bootstrapOrConnect() }
        waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.hasEnteredWorkspace }
        waitForIdle()

        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onNodeWithTag("settings_tab_cli").assertIsSelected()

        onNodeWithTag("desktop_settings_close_btn").performClick()
        waitForIdle()
        onAllNodesWithTag("desktop_settings_dialog").assertCountEquals(0)
        onNodeWithTag("drawer_btn_settings").assertIsDisplayed()
    }

    @Test
    fun mobileDisconnectedScreenOpensSettingsWithoutHostSectionAndSupportsThemeAndDiagnostics() =
        runDesktopComposeUiTest(
            width = 393,
            height = 852,
        ) {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            JvmPlatformTestHooks.appVersionOverride = "v0.15.1"
            lateinit var storeRef: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, FakeHubTransport()).also { storeRef = it } }
                ConsoleApp(externalStore = store, autoBootstrap = false)
            }

            waitForIdle()
            assertFalse(storeRef.state.value.hasEnteredWorkspace)
            onNodeWithTag("auth_splash_container", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("auth_btn_settings").assertIsDisplayed()
            captureIfEnabled("mobile_disconnected_splash.png")

            onNodeWithTag("auth_btn_settings").performClick()
            waitForIdle()
            onNodeWithTag("mobile_settings_dialog").assertIsDisplayed()
            onAllNodesWithTag("settings_btn_pair_another").assertCountEquals(0)
            onAllNodesWithTag("drawer_btn_logout").assertCountEquals(0)
            onAllNodesWithTag("drawer_hub_update_btn").assertCountEquals(0)
            onAllNodesWithTag("drawer_browser_btn").assertCountEquals(0)
            captureIfEnabled("mobile_disconnected_settings.png")

            onNodeWithTag("theme_chip_high_contrast_dark").performScrollTo().performClick()
            waitForIdle()
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, storeRef.state.value.themeMode)

            onNodeWithTag("drawer_diagnostics_btn").performScrollTo().performClick()
            waitForIdle()
            onNodeWithTag("mobile_diagnostics_dialog").assertIsDisplayed()
            onNodeWithTag("mobile_btn_copy_diagnostic_summary").performClick()
            waitForIdle()
            assertTrue(JvmPlatformTestHooks.clipboardText.contains("当前 Lework Hub 主机：未连接"))

            onNodeWithText("关闭").performClick()
            waitForIdle()
            onNodeWithTag("mobile_settings_close_btn").performClick()
            waitForIdle()
            onAllNodesWithTag("mobile_settings_dialog").assertCountEquals(0)

            onNodeWithTag("auth_btn_toggle_manual", useUnmergedTree = true).performClick()
            waitForIdle()
            onNodeWithTag("auth_btn_settings").assertIsDisplayed()
            captureIfEnabled("mobile_disconnected_card.png")
        }
}
