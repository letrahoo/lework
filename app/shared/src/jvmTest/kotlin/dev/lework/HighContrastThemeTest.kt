package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.loadSessionPrefs
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.ui.ConsoleApp
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.Everforest
import dev.lework.ui.EverforestPalette
import dev.lework.ui.HighContrastDarkPalette
import dev.lework.ui.HighContrastLightPalette
import dev.lework.ui.LocalConsolePalette
import dev.lework.ui.ProvideConsoleTheme
import dev.lework.ui.TasksSidebarContent
import dev.lework.ui.wcagContrastRatio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class HighContrastThemeTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        Everforest.activePalette = EverforestPalette
    }

    @AfterTest
    fun tearDown() {
        Everforest.activePalette = EverforestPalette
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun highContrastPalettesSatisfyWcagContrastThresholds() {
        val dark = ConsoleThemeMode.HIGH_CONTRAST_DARK.palette
        val light = ConsoleThemeMode.HIGH_CONTRAST_LIGHT.palette

        assertFalse(dark.isLight)
        assertTrue(light.isLight)

        // Primary body copy vs primary background >= 14.0
        val darkBodyContrast = wcagContrastRatio(dark.fg, dark.bg0)
        val lightBodyContrast = wcagContrastRatio(light.fg, light.bg0)
        assertTrue(darkBodyContrast >= 14.0, "Expected HIGH_CONTRAST_DARK fg/bg0 >= 14.0, got $darkBodyContrast")
        assertTrue(lightBodyContrast >= 14.0, "Expected HIGH_CONTRAST_LIGHT fg/bg0 >= 14.0, got $lightBodyContrast")

        // Secondary commentGrey & grey0 vs bg0 >= 7.0 (WCAG AAA)
        val darkCommentContrast = wcagContrastRatio(dark.commentGrey, dark.bg0)
        val lightCommentContrast = wcagContrastRatio(light.commentGrey, light.bg0)
        assertTrue(darkCommentContrast >= 7.0, "Expected HIGH_CONTRAST_DARK commentGrey/bg0 >= 7.0, got $darkCommentContrast")
        assertTrue(lightCommentContrast >= 7.0, "Expected HIGH_CONTRAST_LIGHT commentGrey/bg0 >= 7.0, got $lightCommentContrast")
        assertTrue(wcagContrastRatio(dark.grey0, dark.bg0) >= 7.0)
        assertTrue(wcagContrastRatio(light.grey0, light.bg0) >= 7.0)

        // Bg0 on Green button contrast >= 7.0 for both high-contrast themes (>9.5:1 on light),
        // and Material primary button (onPrimary on primary) & BgDim on Green >= 7.0 across ALL 3 themes!
        assertTrue(wcagContrastRatio(dark.bg0, dark.green) >= 7.0)
        assertTrue(wcagContrastRatio(light.bg0, light.green) >= 9.5)
        for (mode in ConsoleThemeMode.entries) {
            val palette = mode.palette
            val scheme = palette.toMaterialColorScheme()
            val primaryBtnContrast = wcagContrastRatio(scheme.onPrimary, scheme.primary)
            val bgDimBtnContrast = wcagContrastRatio(palette.bgDim, palette.green)
            assertTrue(
                primaryBtnContrast >= 7.0,
                "Expected ${mode.name} onPrimary/primary >= 7.0, got $primaryBtnContrast",
            )
            assertTrue(
                bgDimBtnContrast >= 7.0,
                "Expected ${mode.name} bgDim/green >= 7.0, got $bgDimBtnContrast",
            )
            assertEquals(mode, ConsoleThemeMode.fromWire(mode.wireId))
        }

        assertEquals(ConsoleThemeMode.EVERFOREST, ConsoleThemeMode.fromWire(null))
        assertEquals(ConsoleThemeMode.EVERFOREST, ConsoleThemeMode.fromWire("unknown_theme"))
    }

    @Test
    fun consoleStorePersistsThemeModeAcrossNewStoreInstances() = runTest {
        val scope1 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val scope2 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val scope3 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store1 = ConsoleStore(scope1, FakeHubTransport())
            assertEquals(ConsoleThemeMode.EVERFOREST, store1.state.value.themeMode)
            assertEquals(ConsoleThemeMode.EVERFOREST, store1.chromeState.value.themeMode)

            store1.setThemeMode(ConsoleThemeMode.HIGH_CONTRAST_DARK)
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, store1.state.value.themeMode)
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, store1.chromeState.value.themeMode)
            assertEquals("high_contrast_dark", loadSessionPrefs().themeMode)

            val store2 = ConsoleStore(scope2, FakeHubTransport())
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, store2.state.value.themeMode)
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, store2.chromeState.value.themeMode)

            store2.setThemeMode(ConsoleThemeMode.HIGH_CONTRAST_LIGHT)
            assertEquals("high_contrast_light", loadSessionPrefs().themeMode)

            val store3 = ConsoleStore(scope3, FakeHubTransport())
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_LIGHT, store3.state.value.themeMode)
            assertEquals(ConsoleThemeMode.HIGH_CONTRAST_LIGHT, store3.chromeState.value.themeMode)
        } finally {
            scope1.cancel()
            scope2.cancel()
            scope3.cancel()
        }
    }

    @Test
    fun desktopConsoleAppSwitchesHighContrastThemesLiveInSettings() = runDesktopComposeUiTest(
        width = 1280,
        height = 800,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        lateinit var storeRef: ConsoleStore
        var observedMaterialBg: Color = Color.Unspecified
        var settingsSignal by mutableIntStateOf(0)

        setContent {
            val scope = rememberCoroutineScope()
            val transport = remember { FakeHubTransport() }
            val store = remember { ConsoleStore(scope, transport).also { storeRef = it } }
            val chrome by store.chromeState.collectAsState()
            ConsoleApp(
                externalStore = store,
                autoBootstrap = true,
                openSettingsSignal = settingsSignal,
            )
            ProvideConsoleTheme(mode = chrome.themeMode) {
                observedMaterialBg = MaterialTheme.colorScheme.background
            }
        }

        waitUntil(timeoutMillis = 5_000L) { storeRef.state.value.hasEnteredWorkspace }
        runOnIdle { settingsSignal = 1 }
        waitForIdle()

        onNodeWithTag("desktop_settings_dialog").assertIsDisplayed()
        onNodeWithTag("settings_tab_appearance").performScrollTo().performClick()
        onNodeWithTag("theme_mode_selector").performScrollTo().assertIsDisplayed()
        onNodeWithTag("theme_chip_everforest").assertIsSelected()
        assertEquals(EverforestPalette.bg0, Everforest.Bg0)

        // Switch to High-Contrast Dark
        onNodeWithTag("theme_chip_high_contrast_dark").performScrollTo().performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, storeRef.state.value.themeMode)
        assertEquals(HighContrastDarkPalette.bg0, Everforest.Bg0)
        assertEquals(HighContrastDarkPalette.fg, Everforest.Fg)
        assertFalse(Everforest.isLight)
        onNodeWithTag("theme_chip_high_contrast_dark").assertIsSelected()
        onNodeWithTag("theme_chip_everforest").assertIsNotSelected()

        // Switch to High-Contrast Light
        onNodeWithTag("theme_chip_high_contrast_light").performScrollTo().performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.HIGH_CONTRAST_LIGHT, storeRef.state.value.themeMode)
        assertEquals(HighContrastLightPalette.bg0, Everforest.Bg0)
        assertEquals(HighContrastLightPalette.fg, Everforest.Fg)
        assertEquals(HighContrastLightPalette.bg0, observedMaterialBg)
        assertTrue(Everforest.isLight)
        onNodeWithTag("theme_chip_high_contrast_light").assertIsSelected()

        // Switch back to Everforest Dark
        onNodeWithTag("theme_chip_everforest").performScrollTo().performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.EVERFOREST, storeRef.state.value.themeMode)
        assertEquals(EverforestPalette.bg0, Everforest.Bg0)
        assertFalse(Everforest.isLight)
        onNodeWithTag("theme_chip_everforest").assertIsSelected()
    }

    @Test
    fun mobileSettingsSwitchesThemesInOneTap() = runDesktopComposeUiTest(
        width = 390,
        height = 844,
    ) {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        var uiState by mutableStateOf(
            ConsoleUiState(
                hasEnteredWorkspace = true,
                connectionStatus = ConnectionStatus.CONNECTED,
            ),
        )
        var observedLocalPaletteBg = Color.Unspecified

        setContent {
            ProvideConsoleTheme(mode = uiState.themeMode) {
                observedLocalPaletteBg = LocalConsolePalette.current.bg0
                Box(modifier = Modifier.width(316.dp)) {
                    TasksSidebarContent(
                        state = uiState,
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = {},
                        onSelectThemeMode = { next -> uiState = uiState.copy(themeMode = next) },
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("theme_mode_selector").assertDoesNotExist()
        onNodeWithTag("drawer_btn_settings").performClick()
        onNodeWithText("外观主题").assertIsDisplayed()
        onNodeWithTag("theme_mode_selector").assertIsDisplayed()
        onNodeWithTag("theme_chip_everforest").assertIsSelected()

        onNodeWithTag("theme_chip_high_contrast_dark").performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.HIGH_CONTRAST_DARK, uiState.themeMode)
        assertEquals(HighContrastDarkPalette.bg0, observedLocalPaletteBg)
        onNodeWithTag("theme_chip_high_contrast_dark").assertIsSelected()

        onNodeWithTag("theme_chip_high_contrast_light").performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.HIGH_CONTRAST_LIGHT, uiState.themeMode)
        assertEquals(HighContrastLightPalette.bg0, observedLocalPaletteBg)
        assertTrue(Everforest.isLight)
        onNodeWithTag("theme_chip_high_contrast_light").assertIsSelected()

        onNodeWithTag("theme_chip_everforest").performClick()
        waitForIdle()
        assertEquals(ConsoleThemeMode.EVERFOREST, uiState.themeMode)
        assertEquals(EverforestPalette.bg0, observedLocalPaletteBg)
        onNodeWithTag("theme_chip_everforest").assertIsSelected()
    }
}
