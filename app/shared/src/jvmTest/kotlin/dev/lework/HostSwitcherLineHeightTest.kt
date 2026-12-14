package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.hostScopedKey
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.Everforest
import dev.lework.ui.LocalModalEscapeDispatcher
import dev.lework.ui.ModalEscapeDispatcher
import dev.lework.ui.ProvideConsoleTheme
import dev.lework.ui.TasksSidebarContent
import dev.lework.ui.desktop.DesktopSettingsDialog
import dev.lework.ui.desktop.DesktopSidebar
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class HostSwitcherLineHeightTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun multiHostUiState(): ConsoleUiState {
        val mbpHub = HubInfo("hub_mbp", "letra-mbp-m5pro", HubRole.MASTER, PlatformType.DARWIN, "0.10.21")
        val devboxHub = HubInfo("hub_devbox", "Devbox", HubRole.MASTER, PlatformType.LINUX, "0.9.0")
        val leviHub = HubInfo("hub_levi", "test.letra.xin", HubRole.MASTER, PlatformType.LINUX, "0.10.21")

        fun runningSession(id: String): SessionMeta = SessionMeta(
            id = id,
            engineId = "claude",
            cwd = "/workspace",
            title = "Task $id",
            state = SessionState.RUNNING,
            archived = false,
            createdAt = 1000L,
            updatedAt = 2000L,
            lastSeq = 1,
        )

        val mbpSessions = (1..3).map { runningSession("mbp_$it") }
        val devboxSessions = listOf(runningSession("dev_1"))
        val leviSessions = (1..4).map { runningSession("levi_$it") }

        return ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = mbpHub,
            activeHostId = mbpHub.id,
            activeSessionHostId = mbpHub.id,
            sidebarHostFilterId = leviHub.id,
            discoveredBaseUrl = "https://127.0.0.1:64450",
            pairedHosts = listOf(
                PairedHost(
                    hubId = mbpHub.id,
                    name = mbpHub.name,
                    customName = "bytedance-mbp",
                    endpoints = listOf("https://127.0.0.1:64450"),
                    lastKnownVersion = mbpHub.version,
                ),
                PairedHost(
                    hubId = devboxHub.id,
                    name = devboxHub.name,
                    customName = "devbox-cn",
                    endpoints = listOf("https://10.37.34.14:64450"),
                    lastKnownVersion = devboxHub.version,
                ),
                PairedHost(
                    hubId = leviHub.id,
                    name = leviHub.name,
                    customName = "Levi",
                    endpoints = listOf("https://test.letra.xin:64450"),
                    lastKnownVersion = leviHub.version,
                ),
            ),
            connectedHosts = linkedMapOf(
                mbpHub.id to HostConnectionState(
                    hubId = mbpHub.id,
                    hub = mbpHub,
                    displayName = "bytedance-mbp",
                    baseUrl = "https://127.0.0.1:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    sessions = mbpSessions,
                ),
                devboxHub.id to HostConnectionState(
                    hubId = devboxHub.id,
                    hub = devboxHub,
                    displayName = "devbox-cn",
                    baseUrl = "https://10.37.34.14:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    sessions = devboxSessions,
                ),
                leviHub.id to HostConnectionState(
                    hubId = leviHub.id,
                    hub = leviHub,
                    displayName = "Levi",
                    baseUrl = "https://test.letra.xin:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    sessions = leviSessions,
                ),
            ),
            sessions = mbpSessions + devboxSessions + leviSessions,
            unreadSessionKeys = setOf(hostScopedKey(leviHub.id, "levi_1")),
        )
    }

    @Test
    fun desktopHostSwitcherUsesCompactLineHeightBetweenHostNameAndSubtitle() = runComposeUiTest {
        val dispatcher = ModalEscapeDispatcher()
        val state = multiHostUiState()

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                CompositionLocalProvider(LocalModalEscapeDispatcher provides dispatcher) {
                    Surface(
                        color = Everforest.BgDim,
                        modifier = Modifier
                            .size(width = 320.dp, height = 520.dp)
                            .testTag("host_switcher_spacing_desktop_root"),
                    ) {
                        DesktopSidebar(
                            state = state,
                            onNewSession = {},
                            onOpenUsage = {},
                            onOpenSettings = {},
                            onCollapseSidebar = {},
                            onSelectFilter = {},
                            onSelectSession = {},
                            onRefresh = {},
                            onSwitchHost = {},
                            onPairAnotherHost = {},
                            onSearchQueryChange = {},
                            onToggleArchivedView = {},
                            onTogglePinSession = {},
                            onRequestRenameSession = {},
                            onToggleArchiveSession = { _, _ -> },
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()

        val titleBounds = onNode(
            hasText("Levi") and hasAnyAncestor(hasTestTag("host_switcher_item_hub_levi")),
            useUnmergedTree = true,
        ).getBoundsInRoot()
        val subtitleBounds = onNode(
            hasText("test.letra.xin · v0.10.21") and hasAnyAncestor(hasTestTag("host_switcher_item_hub_levi")),
            useUnmergedTree = true,
        ).getBoundsInRoot()
        val rowBounds = onNodeWithTag("host_switcher_item_hub_levi").getBoundsInRoot()

        System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
            val outDir = File(dir).apply { mkdirs() }
            SkiaImage.makeFromBitmap(
                onNodeWithTag("desktop_host_switcher_panel").captureToImage().asSkiaBitmap(),
            )
                .encodeToData(EncodedImageFormat.PNG)
                ?.let { File(outDir, "desktop_host_switcher_spacing.png").writeBytes(it.bytes) }
        }

        // Before the fix, Text inherited Material3 bodyLarge's 24.sp lineHeight, making each line 24.dp
        // tall and pushing the row height to ~59.dp with a wide visual gap between title and subtitle.
        assertTrue(
            titleBounds.height <= 18.dp,
            "Expected compact host title height <= 18.dp, was ${titleBounds.height}",
        )
        assertTrue(
            subtitleBounds.height <= 15.dp,
            "Expected compact host subtitle height <= 15.dp, was ${subtitleBounds.height}",
        )
        val verticalGap = subtitleBounds.top - titleBounds.bottom
        assertTrue(
            verticalGap in 0.dp..3.dp,
            "Expected tight gap between title and subtitle boxes (0..3.dp), was $verticalGap",
        )
        assertTrue(
            rowBounds.height <= 46.dp,
            "Expected compact host switcher row height <= 46.dp, was ${rowBounds.height}",
        )
    }

    @Test
    fun mobileHostSwitcherUsesCompactLineHeightBetweenHostNameAndSubtitle() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val state = multiHostUiState()

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(modifier = Modifier.size(width = 340.dp, height = 640.dp)) {
                    TasksSidebarContent(
                        state = state,
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = {},
                        onPairAnotherHost = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()

        val titleBounds = onNode(
            hasText("Levi") and hasAnyAncestor(hasTestTag("host_switcher_item_hub_levi")),
            useUnmergedTree = true,
        ).getBoundsInRoot()
        val subtitleBounds = onNode(
            hasText("test.letra.xin · v0.10.21") and hasAnyAncestor(hasTestTag("host_switcher_item_hub_levi")),
            useUnmergedTree = true,
        ).getBoundsInRoot()
        val rowBounds = onNodeWithTag("host_switcher_item_hub_levi").getBoundsInRoot()

        assertTrue(
            titleBounds.height <= 18.dp,
            "Expected compact mobile host title height <= 18.dp, was ${titleBounds.height}",
        )
        assertTrue(
            subtitleBounds.height <= 15.dp,
            "Expected compact mobile host subtitle height <= 15.dp, was ${subtitleBounds.height}",
        )
        assertTrue(
            rowBounds.height <= 48.dp,
            "Expected compact mobile host switcher row height <= 48.dp, was ${rowBounds.height}",
        )
    }

    @Test
    fun desktopSettingsPairedHostRowUsesCompactLineHeight() = runComposeUiTest {
        val state = multiHostUiState()

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(modifier = Modifier.size(width = 760.dp, height = 620.dp)) {
                    DesktopSettingsDialog(
                        state = state,
                        onDismiss = {},
                        onSwitchHost = {},
                        onRemoveHost = {},
                        onPairAnotherHost = {},
                        onLogout = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("settings_tab_hosts_hub_levi").performScrollTo().performClick()
        onNodeWithText("默认名称：test.letra.xin", useUnmergedTree = true).performScrollTo()
        waitForIdle()

        val titleBounds = onNode(
            hasText("Levi") and hasAnyAncestor(hasTestTag("settings_tab_hosts_hub_levi")),
            useUnmergedTree = true,
        ).getBoundsInRoot()
        val aliasBounds = onNodeWithText("默认名称：test.letra.xin", useUnmergedTree = true).getBoundsInRoot()
        val endpointBounds = onNodeWithText("https://test.letra.xin:64450", useUnmergedTree = true).getBoundsInRoot()

        assertTrue(
            titleBounds.height <= 18.dp,
            "Expected compact settings host title height <= 18.dp, was ${titleBounds.height}",
        )
        assertTrue(
            aliasBounds.height <= 16.dp,
            "Expected compact settings default-name height <= 16.dp, was ${aliasBounds.height}",
        )
        assertTrue(
            endpointBounds.height <= 16.dp,
            "Expected compact settings endpoint height <= 16.dp, was ${endpointBounds.height}",
        )
    }
}
