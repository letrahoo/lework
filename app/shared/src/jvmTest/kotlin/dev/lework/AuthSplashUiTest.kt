package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PairedHost
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.ui.AuthEntryView
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.ProvideConsoleTheme
import dev.lework.ui.desktop.DesktopAuthScreen
import dev.lework.ui.isAuthSplashMode
import dev.lework.ui.splashDiscoveryChannels
import dev.lework.ui.wcagContrastRatio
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
class AuthSplashUiTest {
    @BeforeTest
    @AfterTest
    fun resetHooks() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun splashModePredicateAndDiscoveryChannelsMatchState() {
        val discovering = ConsoleUiState(
            hasEnteredWorkspace = false,
            connectionStatus = ConnectionStatus.DISCOVERING,
            tsnetStatus = MobileTsnetStatus(available = true),
            pairedHosts = listOf(
                PairedHost(
                    hubId = "hub_mini",
                    name = "Mac Mini",
                    endpoints = listOf("https://192.168.31.213:64450"),
                ),
            ),
        )
        assertTrue(isAuthSplashMode(discovering, showManualForm = false))
        assertFalse(isAuthSplashMode(discovering, showManualForm = true))
        assertFalse(isAuthSplashMode(discovering.copy(canReturnToWorkspace = true), showManualForm = false))
        assertFalse(isAuthSplashMode(discovering.copy(connectionStatus = ConnectionStatus.ERROR), showManualForm = false))
        assertFalse(isAuthSplashMode(discovering.copy(connectionStatus = ConnectionStatus.NEEDS_AUTH), showManualForm = false))

        assertEquals(listOf("局域网", "Tailscale", "已配对主机"), splashDiscoveryChannels(discovering, isDesktop = false))
        assertEquals(listOf("本机服务", "局域网", "Tailscale"), splashDiscoveryChannels(discovering, isDesktop = true))
        assertEquals(
            listOf("局域网"),
            splashDiscoveryChannels(
                discovering.copy(tsnetStatus = MobileTsnetStatus(available = false), pairedHosts = emptyList()),
                isDesktop = false,
            ),
        )
        assertEquals(
            emptyList(),
            splashDiscoveryChannels(discovering.copy(connectionStatus = ConnectionStatus.CONNECTING), isDesktop = false),
        )
    }

    @Test
    fun splashTypographyContrastPassesWcagAcrossAllThemes() {
        for (mode in ConsoleThemeMode.entries) {
            val palette = mode.palette
            assertTrue(
                wcagContrastRatio(palette.boldFg, palette.bg0) >= 7.0,
                "$mode brand title contrast must meet WCAG AAA",
            )
            assertTrue(
                wcagContrastRatio(palette.fg, palette.bg1) >= 6.5,
                "$mode status capsule & manual pill contrast must exceed WCAG AA+",
            )
            assertTrue(
                wcagContrastRatio(palette.grey2, palette.bg0) >= 4.5,
                "$mode subtitle & discovery channel contrast must meet WCAG AA",
            )
        }
    }

    @Test
    fun mobileSplashTransitionsCleanlyToManualFormAndSurvivesStatusChange() = runDesktopComposeUiTest(width = 393, height = 852) {
        JvmPlatformTestHooks.appVersionOverride = "v0.14.17 (202612261518)"
        val submitted = mutableListOf<Pair<String, String>>()
        var uiState by mutableStateOf(
            ConsoleUiState(
                hasEnteredWorkspace = false,
                connectionStatus = ConnectionStatus.DISCOVERING,
                authStatusText = "正在连接「Mac Mini」…",
                tsnetStatus = MobileTsnetStatus(available = true),
                pairedHosts = listOf(
                    PairedHost(
                        hubId = "hub_mini",
                        name = "Mac Mini",
                        endpoints = listOf("https://192.168.31.213:64450"),
                    ),
                ),
            ),
        )

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AuthEntryView(
                        state = uiState,
                        onLaunchOAuth = {},
                        onOpenBrowser = {},
                        onManualConnect = { host, token -> submitted += host to token },
                        onRetry = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("auth_splash_container", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("auth_splash_status_pill", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("正在连接「Mac Mini」…", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("auth_splash_channels", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("局域网", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("Tailscale", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("已配对主机", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("auth_version_label", useUnmergedTree = true).assertTextContains("v0.14.17", substring = true)

        captureIfEnabled("mobile_splash_everforest.png")

        // Tap manual connect pill -> exits splash mode into card with manual form open
        onNodeWithTag("auth_btn_toggle_manual", useUnmergedTree = true).performClick()
        waitForIdle()
        onAllNodesWithTag("auth_splash_container", useUnmergedTree = true).assertCountEquals(0)
        onNodeWithTag("auth_manual_host_input", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        // Background discovery failing while user is typing must NOT collapse the manual form
        uiState = uiState.copy(
            connectionStatus = ConnectionStatus.ERROR,
            connectionError = "未发现可用主机：请确认与主机处于同一 Wi‑Fi，或使用下方「扫码配对」/「Tailscale 同账号组网」接入",
        )
        waitForIdle()
        onNodeWithTag("auth_error_callout", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("auth_manual_host_input", useUnmergedTree = true).performScrollTo().assertIsDisplayed()

        captureIfEnabled("mobile_error_and_manual_everforest.png")

        onNodeWithTag("auth_manual_host_input", useUnmergedTree = true)
            .performScrollTo()
            .performTextInput("lework://pair?host=https://192.168.31.213:64450&code=abc")
        waitForIdle()
        onAllNodesWithTag("auth_manual_token_input", useUnmergedTree = true).assertCountEquals(0)
        onNodeWithTag("auth_manual_submit_btn", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertEquals(listOf("lework://pair?host=https://192.168.31.213:64450&code=abc" to ""), submitted)
    }

    @Test
    fun mobileSplashRendersCleanlyInHighContrastThemes() = runDesktopComposeUiTest(width = 393, height = 852) {
        JvmPlatformTestHooks.appVersionOverride = "v0.14.17 (202612261518)"
        var themeMode by mutableStateOf(ConsoleThemeMode.HIGH_CONTRAST_DARK)
        val uiState = ConsoleUiState(
            hasEnteredWorkspace = false,
            connectionStatus = ConnectionStatus.DISCOVERING,
            authStatusText = "正在自动发现可用主机…",
            tsnetStatus = MobileTsnetStatus(available = true),
        )

        setContent {
            ProvideConsoleTheme(themeMode) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AuthEntryView(
                        state = uiState,
                        onLaunchOAuth = {},
                        onOpenBrowser = {},
                        onManualConnect = { _, _ -> },
                        onRetry = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("auth_splash_container", useUnmergedTree = true).assertIsDisplayed()
        captureIfEnabled("mobile_splash_hc_dark.png")

        themeMode = ConsoleThemeMode.HIGH_CONTRAST_LIGHT
        waitForIdle()
        onNodeWithTag("auth_splash_container", useUnmergedTree = true).assertIsDisplayed()
        captureIfEnabled("mobile_splash_hc_light.png")
    }

    @Test
    fun desktopSplashRendersCleanlyAndSwitchesToManualForm() = runDesktopComposeUiTest(width = 960, height = 640) {
        JvmPlatformTestHooks.appVersionOverride = "Lework Desktop v0.14.17"
        val uiState = ConsoleUiState(
            hasEnteredWorkspace = false,
            connectionStatus = ConnectionStatus.DISCOVERING,
            authStatusText = "正在连接「Mac Mini」…",
            tsnetStatus = MobileTsnetStatus(available = true),
        )

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(modifier = Modifier.fillMaxSize()) {
                    DesktopAuthScreen(
                        state = uiState,
                        onLaunchOAuth = {},
                        onOpenBrowser = {},
                        onManualConnect = { _, _ -> },
                        onRetry = {},
                        onResetCredentials = {},
                        onPasteClipboardPairing = {},
                        onPairViaSsh = {},
                        onStartTsnetLogin = {},
                        onSearchTsnetPeers = {},
                        onLogoutTsnet = {},
                        onSelectPairedHost = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("auth_splash_container").assertIsDisplayed()
        onNodeWithText("Lework Desktop").assertIsDisplayed()
        onNodeWithText("正在连接「Mac Mini」…").assertIsDisplayed()
        onNodeWithText("本机服务").assertIsDisplayed()
        onNodeWithText("局域网").assertIsDisplayed()
        onNodeWithText("Tailscale").assertIsDisplayed()
        captureIfEnabled("desktop_splash_everforest.png")

        onNodeWithTag("auth_btn_toggle_manual").performClick()
        waitForIdle()
        onAllNodesWithTag("auth_splash_container").assertCountEquals(0)
        onNodeWithTag("auth_manual_host_input").performScrollTo().assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.ComposeUiTest.captureIfEnabled(fileName: String) {
        val dir = System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() } ?: return
        val outDir = File(dir).apply { mkdirs() }
        SkiaImage.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
            .encodeToData(EncodedImageFormat.PNG)
            ?.let { File(outDir, fileName).writeBytes(it.bytes) }
    }
}
