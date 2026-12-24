package dev.lework

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.ExternalAppOption
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ReasoningEffort
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.SessionWorktreeInfo
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import dev.lework.ui.desktop.LocalWindowChromeLeadingInset
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
class DesktopUnifiedTopChromeTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(ExternalAppOption("cursor", "Cursor"))
        JvmPlatformTestHooks.canOpenExternalAppPaths = true
        DesktopSidebarResizeTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.reset()
    }

    private fun buildTransport(): FakeHubTransport {
        val caps = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
        )
        return FakeHubTransport().apply {
            customEngines = listOf(
                EngineInfo(
                    id = "claude",
                    displayName = "Claude Code",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = caps,
                    models = listOf(
                        EngineModelSpec(
                            id = "claude-sonnet-4-6",
                            name = "Claude Sonnet 4.6",
                            efforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                        ),
                    ),
                    defaultModel = "claude-sonnet-4-6",
                ),
                EngineInfo(
                    id = "codex",
                    displayName = "Codex",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = caps,
                    models = listOf(
                        EngineModelSpec(
                            id = "gpt-5.4",
                            name = "GPT-5.4",
                            efforts = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                        ),
                    ),
                    defaultModel = "gpt-5.4",
                ),
            )
            sessions.addAll(
                listOf(
                    SessionMeta(
                        id = "sess_alpha",
                        engineId = "claude",
                        cwd = "/workspace/lework",
                        title = "统一桌面顶栏与右侧抽屉布局优化",
                        state = SessionState.IDLE,
                        createdAt = 1_700_000_000_000L,
                        updatedAt = 1_700_000_003_000L,
                        lastSeq = 2,
                        artifactCount = 1,
                    ),
                    SessionMeta(
                        id = "sess_beta",
                        engineId = "codex",
                        cwd = "/workspace/lework",
                        worktree = SessionWorktreeInfo(
                            baseRepoPath = "/workspace/lework",
                            worktreePath = "/workspace/lework-wt",
                            branch = "lework/diff-review",
                        ),
                        title = "结构化代码变更与行内评审",
                        state = SessionState.RUNNING,
                        createdAt = 1_700_000_000_000L,
                        updatedAt = 1_700_000_002_000L,
                        lastSeq = 1,
                    ),
                    SessionMeta(
                        id = "sess_gamma",
                        engineId = "claude",
                        cwd = "/workspace/tsnet-bridge",
                        title = "修复内嵌 Tailscale 握手超时",
                        state = SessionState.IDLE,
                        createdAt = 1_700_000_000_000L,
                        updatedAt = 1_700_000_001_000L,
                        lastSeq = 1,
                    ),
                ),
            )
        }
    }

    @Test
    fun unifiedTopChromeZeroJumpSidebarAndInspectorToggles() =
        runDesktopComposeUiTest(width = 1360, height = 820) {
            val transport = buildTransport()
            val leadingInset = mutableStateOf(68.dp)
            lateinit var store: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val created = remember { ConsoleStore(scope, transport) }
                store = created
                CompositionLocalProvider(LocalWindowChromeLeadingInset provides leadingInset.value) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()
            runOnIdle { store.selectSession("sess_alpha") }
            waitForIdle()

            val screenshotDir = (
                System.getProperty("lework.ui.screenshots")
                    ?: System.getenv("LEWORK_CAPTURE_DIR")
                )?.takeIf { it.isNotBlank() }?.let(::File)
            fun capture(name: String) {
                if (screenshotDir == null) return
                screenshotDir.mkdirs()
                val png = SkiaImage.makeFromBitmap(captureToImage().asSkiaBitmap())
                    .encodeToData(EncodedImageFormat.PNG)
                if (png != null) {
                    File(screenshotDir, name).writeBytes(png.bytes)
                }
            }

            // 1. Expanded sidebar + closed right drawer
            onNodeWithTag("desktop_sidebar_top_chrome").assertIsDisplayed()
            onNodeWithTag("desktop_workspace_header").assertIsDisplayed()
            onNodeWithTag("topbar_session_switcher").assertIsDisplayed()
            onNodeWithTag("topbar_btn_open_external_app").assertIsDisplayed()
            val collapseBounds = onNodeWithTag("drawer_btn_collapse_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            val inspectorOpenBounds = onNodeWithTag("topbar_btn_inspector")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            capture("top_chrome_1_default.png")

            // Enter and leave fullscreen without moving the pointer or changing the active session.
            val collapse = onNodeWithTag("drawer_btn_collapse_sidebar")
            val windowedLeft = collapse.getUnclippedBoundsInRoot().left
            runOnIdle { leadingInset.value = 0.dp }
            waitForIdle()
            val fullscreenBounds = collapse.getUnclippedBoundsInRoot()
            assertEquals(68.dp, windowedLeft - fullscreenBounds.left)
            capture("top_chrome_fullscreen.png")
            runOnIdle { leadingInset.value = 68.dp }
            waitForIdle()
            assertEquals(windowedLeft, collapse.getUnclippedBoundsInRoot().left)

            // 2. Collapse sidebar -> expand icon sits at the EXACT same pixel coordinates
            onNodeWithTag("drawer_btn_collapse_sidebar").performClick()
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)
            val expandBounds = onNodeWithTag("desktop_btn_expand_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            assertEquals(collapseBounds.left, expandBounds.left, 1.0f, "Expand button X must match collapse button X")
            assertEquals(collapseBounds.top, expandBounds.top, 1.0f, "Expand button Y must match collapse button Y")
            assertEquals(collapseBounds.right, expandBounds.right, 1.0f, "Expand button width must match collapse button")
            assertEquals(collapseBounds.bottom, expandBounds.bottom, 1.0f, "Expand button height must match collapse button")

            // The settings entry follows the sidebar without duplicating the button.
            onAllNodesWithTag("drawer_btn_settings").assertCountEquals(0)
            onNodeWithTag("desktop_header_settings").assertIsDisplayed().performClick()
            onNodeWithTag("settings_tab_appearance").performClick()
            onNodeWithTag("settings_appearance_section").assertIsDisplayed()
            onNodeWithTag("settings_tab_hosts").performClick()
            onAllNodesWithTag("settings_appearance_section").assertCountEquals(0)
            onNodeWithTag("desktop_settings_close_btn").performClick()
            onNodeWithTag("desktop_btn_expand_sidebar").assertIsDisplayed()

            // Open centered session switcher while sidebar is collapsed
            onNodeWithTag("topbar_session_switcher").performClick()
            waitForIdle()
            onNodeWithTag("switcher_session_sess_beta").assertIsDisplayed()
            capture("top_chrome_2_collapsed_switcher.png")
            onNodeWithTag("switcher_session_sess_beta").performClick()
            waitForIdle()
            assertEquals("sess_beta", store.state.value.activeSessionId)

            // Enter fullscreen with the sidebar collapsed, expand in place, then exit fullscreen.
            runOnIdle { leadingInset.value = 0.dp }
            waitForIdle()
            val fullscreenExpand = onNodeWithTag("desktop_btn_expand_sidebar").getUnclippedBoundsInRoot()
            assertEquals(fullscreenBounds, fullscreenExpand)
            onNodeWithTag("desktop_btn_expand_sidebar").performClick()
            waitForIdle()
            onNodeWithTag("desktop_permanent_sidebar").assertIsDisplayed()
            assertEquals(fullscreenBounds, collapse.getUnclippedBoundsInRoot())
            runOnIdle { leadingInset.value = 68.dp }
            waitForIdle()
            assertEquals(windowedLeft, collapse.getUnclippedBoundsInRoot().left)

            onAllNodesWithTag("desktop_header_settings").assertCountEquals(0)
            onNodeWithTag("drawer_btn_settings").assertIsDisplayed()

            // 3. Open docked right inspector -> center header omits duplicate toggle; close button sits at EXACT same far-right spot
            onNodeWithTag("topbar_btn_inspector").performClick()
            waitForIdle()
            onNodeWithTag("desktop_right_inspector_pane").assertIsDisplayed()
            onAllNodesWithTag("topbar_btn_inspector").assertCountEquals(0)
            val inspectorCloseBounds = onNodeWithTag("desktop_inspector_close_btn")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            assertEquals(inspectorOpenBounds.left, inspectorCloseBounds.left, 1.0f, "Right drawer close X must match open X")
            assertEquals(inspectorOpenBounds.top, inspectorCloseBounds.top, 1.0f, "Right drawer close Y must match open Y")
            assertEquals(inspectorOpenBounds.right, inspectorCloseBounds.right, 1.0f, "Right drawer close right must match open right")
            assertEquals(inspectorOpenBounds.bottom, inspectorCloseBounds.bottom, 1.0f, "Right drawer close bottom must match open bottom")
            capture("top_chrome_3_right_drawer.png")

            // Close right drawer -> center toggle reappears
            onNodeWithTag("desktop_inspector_close_btn").performClick()
            waitForIdle()
            onAllNodesWithTag("desktop_right_inspector_pane").assertCountEquals(0)
            onNodeWithTag("topbar_btn_inspector").assertIsDisplayed()
        }

    @Test
    fun sessionSwitcherDropdownAndHistoryNavigationWorkEndToEnd() =
        runDesktopComposeUiTest(width = 1280, height = 780) {
            val transport = buildTransport()
            lateinit var store: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val created = remember { ConsoleStore(scope, transport) }
                store = created
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
            waitForIdle()
            runOnIdle { store.selectSession("sess_alpha") }
            waitForIdle()

            // Initially no back/forward history
            onNodeWithTag("drawer_btn_history_back").assertIsNotEnabled()
            onNodeWithTag("drawer_btn_history_forward").assertIsNotEnabled()

            // Switch to sess_beta via top switcher dropdown
            onNodeWithTag("topbar_session_switcher").performClick()
            waitForIdle()
            onNodeWithTag("switcher_session_sess_beta").performClick()
            waitForIdle()
            assertEquals("sess_beta", store.state.value.activeSessionId)

            // Back button is now enabled and returns to sess_alpha
            onNodeWithTag("drawer_btn_history_back").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals("sess_alpha", store.state.value.activeSessionId)

            // Forward button is now enabled and moves forward to sess_beta
            onNodeWithTag("drawer_btn_history_forward").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals("sess_beta", store.state.value.activeSessionId)

            // Switcher can open workspace picker dialog
            onNodeWithTag("topbar_session_switcher").performClick()
            waitForIdle()
            onNodeWithTag("switcher_open_workspace").performClick()
            waitForIdle()
            onNodeWithTag("desktop_workspace_dialog")
                .assertIsDisplayed()
                .performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onAllNodesWithTag("desktop_workspace_dialog").assertCountEquals(0)

            // Switcher "新会话" clears active session, and Back jumps straight back to sess_beta
            onNodeWithTag("topbar_session_switcher").performClick()
            waitForIdle()
            onNodeWithTag("switcher_new_session").performClick()
            waitForIdle()
            assertNull(store.state.value.activeSessionId)
            onNodeWithTag("drawer_btn_history_back").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals("sess_beta", store.state.value.activeSessionId)
        }
}
