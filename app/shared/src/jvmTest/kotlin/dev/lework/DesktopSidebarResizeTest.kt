package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PersistedDesktopState
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.ReasoningEffort
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConsoleStore
import dev.lework.ui.ConsoleApp
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_MAX_WIDTH_DP
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_MIN_WIDTH_DP
import dev.lework.ui.desktop.DESKTOP_SIDEBAR_REEXPAND_THRESHOLD_DP
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import dev.lework.ui.desktop.SidebarResizeDragState
import dev.lework.ui.desktop.commitSidebarResizeDrag
import dev.lework.ui.desktop.computeEffectiveMaxSidebarWidthDp
import dev.lework.ui.desktop.sanitizeDesktopSidebarWidthDp
import dev.lework.ui.desktop.updateSidebarResizeDrag
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSidebarResizeTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        DesktopSidebarResizeTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        DesktopSidebarResizeTestHooks.reset()
        JvmPlatformTestHooks.reset()
    }

    private fun buildDesktopTransport(): FakeHubTransport {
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
                        id = "sess_resize_1",
                        engineId = "claude",
                        cwd = "/Users/dev/projects/lework",
                        title = "支持桌面端左侧任务栏拖动调宽与最小宽度自动收起",
                        state = SessionState.IDLE,
                        createdAt = 1_000L,
                        updatedAt = 3_000L,
                        lastSeq = 0,
                    ),
                    SessionMeta(
                        id = "sess_resize_2",
                        engineId = "codex",
                        cwd = "/Users/dev/projects/lework",
                        title = "后台执行构建与单测校验",
                        state = SessionState.RUNNING,
                        liveStatusText = "正在运行 jvmTest",
                        createdAt = 1_000L,
                        updatedAt = 2_500L,
                        lastSeq = 0,
                    ),
                ),
            )
        }
    }

    @Test
    fun sanitizeAndDynamicMaxSidebarWidthRespectBoundsAndDockedInspector() {
        assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, sanitizeDesktopSidebarWidthDp(null))
        assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, sanitizeDesktopSidebarWidthDp(Float.NaN))
        assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, sanitizeDesktopSidebarWidthDp(Float.POSITIVE_INFINITY))
        assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, sanitizeDesktopSidebarWidthDp(120f))
        assertEquals(DESKTOP_SIDEBAR_MAX_WIDTH_DP, sanitizeDesktopSidebarWidthDp(720f))
        assertEquals(335f, sanitizeDesktopSidebarWidthDp(334.7f))

        // Standard 1320dp desktop window allows full 480dp max whether inspector is docked or not
        assertEquals(480f, computeEffectiveMaxSidebarWidthDp(1320f, inspectorDocked = false))
        assertEquals(480f, computeEffectiveMaxSidebarWidthDp(1320f, inspectorDocked = true))

        // Compact 1040dp window with 420dp docked inspector reserves >= 320dp center -> 300dp max
        assertEquals(300f, computeEffectiveMaxSidebarWidthDp(1040f, inspectorDocked = true))

        // Very narrow container never produces max < min
        assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, computeEffectiveMaxSidebarWidthDp(460f, inspectorDocked = true))
    }

    @Test
    fun dragStateMachineClampsAtMinWidthAndAppliesCollapseReexpandHysteresis() {
        val start = SidebarResizeDragState(
            startSavedWidthDp = 340f,
            rawTargetWidthDp = 340f,
            previewCollapsed = false,
        )

        // Normal resize within bounds
        val mid = updateSidebarResizeDrag(start, 250f)
        assertFalse(mid.previewCollapsed)
        assertEquals(250f, mid.renderedWidthDp(480f))
        assertEquals(0f, mid.collapseApproachProgress)

        // Drag slightly below min width (between collapse threshold and min): holds at 220dp with visual cue
        val resistTarget = (DESKTOP_SIDEBAR_MIN_WIDTH_DP + DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP) * 0.5f
        val resisting = updateSidebarResizeDrag(mid, resistTarget)
        assertFalse(resisting.previewCollapsed)
        assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, resisting.renderedWidthDp(480f))
        assertTrue(abs(resisting.collapseApproachProgress - 0.5f) < 0.01f)

        // Releasing in resistance zone keeps sidebar open at min width (no accidental collapse)
        val commitMin = commitSidebarResizeDrag(resisting, maxWidthDp = 480f)
        assertTrue(commitMin.expanded)
        assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, commitMin.persistedWidthDp)

        // Drag past collapse threshold -> collapses immediately
        val collapsed = updateSidebarResizeDrag(resisting, DESKTOP_SIDEBAR_COLLAPSE_THRESHOLD_DP - 5f)
        assertTrue(collapsed.previewCollapsed)
        assertEquals(0f, collapsed.renderedWidthDp(480f))
        assertEquals(1f, collapsed.collapseApproachProgress)

        // Hysteresis: small jitter back above collapse threshold (< re-expand threshold) stays collapsed
        val stillCollapsed = updateSidebarResizeDrag(collapsed, DESKTOP_SIDEBAR_REEXPAND_THRESHOLD_DP - 4f)
        assertTrue(stillCollapsed.previewCollapsed)

        // Pulling clearly back right (>= re-expand threshold) pops sidebar open at min width
        val reexpanded = updateSidebarResizeDrag(stillCollapsed, DESKTOP_SIDEBAR_REEXPAND_THRESHOLD_DP + 2f)
        assertFalse(reexpanded.previewCollapsed)
        assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, reexpanded.renderedWidthDp(480f))

        // Releasing while collapsed preserves the pre-drag comfortable width (340dp) for next expand
        val commitCollapsed = commitSidebarResizeDrag(collapsed, maxWidthDp = 480f)
        assertFalse(commitCollapsed.expanded)
        assertEquals(340f, commitCollapsed.persistedWidthDp)
    }

    @Test
    fun desktopSidebarCanDragWiderClampToMinWidthAndDoubleClickReset() =
        runDesktopComposeUiTest(width = 1320, height = 860) {
            val transport = buildDesktopTransport()
            var densityValue = 1f

            setContent {
                densityValue = LocalDensity.current.density
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, transport) }
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
            waitForIdle()

            // Initial default width = 292dp
            val initialWidthDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, initialWidthDp, 2.0f)

            // 1. Drag right by +88dp -> ~380dp and persisted
            onNodeWithTag("desktop_sidebar_resize_handle").assertIsDisplayed().performTouchInput {
                down(center)
                moveBy(Offset(88f * densityValue, 0f))
                up()
            }
            waitForIdle()

            val widenedDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(380f, widenedDp, 3.0f)
            assertEquals(380f, DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: -1f, 3.0f)

            // 2. Drag left to ~195dp (below min 220dp but above collapse threshold 160dp) -> clamps at 220dp without collapsing
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                down(center)
                moveBy(Offset(-185f * densityValue, 0f))
                up()
            }
            waitForIdle()

            val clampedMinDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, clampedMinDp, 2.0f)
            assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: -1f, 2.0f)
            onAllNodesWithTag("desktop_btn_expand_sidebar").assertCountEquals(0)

            // Verify all core sidebar controls fit cleanly inside 220dp width with zero horizontal overflow
            val minBounds = onNodeWithTag("desktop_permanent_sidebar").fetchSemanticsNode().boundsInRoot
            val controlTags = listOf(
                "drawer_host_switcher_btn",
                "drawer_btn_collapse_sidebar",
                "desktop_sidebar_search_box",
                "drawer_btn_filter",
                "drawer_tab_archived",
                "drawer_btn_new_session",
                "drawer_btn_settings",
                "drawer_btn_usage",
                "drawer_btn_refresh",
            )
            for (tag in controlTags) {
                val b = onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(b.left >= minBounds.left - 1f, "Expected $tag left >= sidebar left at min width")
                assertTrue(b.right <= minBounds.right + 1f, "Expected $tag right <= sidebar right at min width")
            }

            // 3. Double-click the resize handle resets sidebar width back to 292dp
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                down(center)
                up()
                advanceEventTime(80L)
                down(center)
                up()
            }
            waitForIdle()

            val resetDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, resetDp, 2.0f)
            assertEquals(DESKTOP_SIDEBAR_DEFAULT_WIDTH_DP, DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: -1f, 2.0f)
        }

    @Test
    fun draggingBelowMinimumThresholdAutoCollapsesAndReexpandingRestoresPreviousWidth() =
        runDesktopComposeUiTest(width = 1320, height = 860) {
            DesktopSidebarResizeTestHooks.savedSidebarWidthDp = 336f
            val transport = buildDesktopTransport()
            var densityValue = 1f

            setContent {
                densityValue = LocalDensity.current.density
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, transport) }
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
            waitForIdle()

            // Restored persisted width = 336dp
            val initialDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(336f, initialDp, 2.0f)

            // Drag left past collapse threshold (336 -> ~116dp < 160dp) without releasing first: collapses live!
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                down(center)
                moveBy(Offset(-220f * densityValue, 0f))
            }
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)
            onNodeWithTag("desktop_btn_expand_sidebar").assertIsDisplayed()

            // Release while collapsed -> stays collapsed, handle unmounts, saved width remains 336dp
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                up()
            }
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)
            onAllNodesWithTag("desktop_sidebar_resize_handle").assertCountEquals(0)
            assertEquals(336f, DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: -1f, 2.0f)

            // Clicking expand sidebar restores the comfortable 336dp pre-collapse width
            onNodeWithTag("desktop_btn_expand_sidebar").performClick()
            waitForIdle()
            val restoredDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(336f, restoredDp, 2.0f)
        }

    @Test
    fun liveCollapseCanBeReversedByDraggingRightBeforeRelease() =
        runDesktopComposeUiTest(width = 1320, height = 860) {
            val transport = buildDesktopTransport()
            var densityValue = 1f

            setContent {
                densityValue = LocalDensity.current.density
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, transport) }
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
            waitForIdle()

            // Drag from 292dp -> 122dp (collapses live)
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                down(center)
                moveBy(Offset(-170f * densityValue, 0f))
            }
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)

            // Before releasing, pull right by +148dp -> target ~270dp: pops right back open and commits 270dp!
            onNodeWithTag("desktop_sidebar_resize_handle").performTouchInput {
                moveBy(Offset(148f * densityValue, 0f))
                up()
            }
            waitForIdle()

            val finalDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(270f, finalDp, 3.0f)
            assertEquals(270f, DesktopSidebarResizeTestHooks.savedSidebarWidthDp ?: -1f, 3.0f)
        }

    @Test
    fun incrementalFrameByFrameMouseDragRemainsStableAcrossLayoutRepositionsAndCollapseBoundary() =
        runDesktopComposeUiTest(width = 1320, height = 860) {
            val transport = buildDesktopTransport()
            var densityValue = 1f

            setContent {
                densityValue = LocalDensity.current.density
                val scope = rememberCoroutineScope()
                val store = remember { ConsoleStore(scope, transport) }
                ConsoleApp(externalStore = store, autoBootstrap = true)
            }
            waitForIdle()

            // Press mouse button on resize handle center (x ≈ 292dp)
            onNodeWithTag("desktop_sidebar_resize_handle").performMouseInput {
                moveTo(center)
                press()
            }
            waitForIdle()

            // Drag right in 8 frame-by-frame steps (+10dp each => 292 -> ~372dp)
            repeat(8) {
                onNodeWithTag("desktop_sidebar_resize_handle").performMouseInput {
                    moveBy(Offset(10f * densityValue, 0f))
                }
                waitForIdle()
            }
            val afterWidenDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(372f, afterWidenDp, 4.0f)

            // Drag left in 18 frame-by-frame steps (-10dp each => 372 -> ~192dp, clamped at 220dp)
            repeat(18) {
                onNodeWithTag("desktop_sidebar_resize_handle").performMouseInput {
                    moveBy(Offset(-10f * densityValue, 0f))
                }
                waitForIdle()
            }
            val clampedDp = onNodeWithTag("desktop_permanent_sidebar")
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot.width / densityValue
            assertEquals(DESKTOP_SIDEBAR_MIN_WIDTH_DP, clampedDp, 3.0f)

            // Drag 5 more steps (-10dp each => ~142dp < 160dp): collapses cleanly without oscillation!
            repeat(5) {
                onNodeWithTag("desktop_sidebar_resize_handle").performMouseInput {
                    moveBy(Offset(-10f * densityValue, 0f))
                }
                waitForIdle()
            }
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)

            // Release mouse -> committed collapsed
            onNodeWithTag("desktop_sidebar_resize_handle").performMouseInput {
                release()
            }
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)
            onNodeWithTag("desktop_btn_expand_sidebar").assertIsDisplayed()
        }

    @Test
    fun persistedDesktopStateSerializesAndRestoresSidebarWidthBackwardsCompatibly() {
        val legacyJson = """{"lastGoodUrl":"https://127.0.0.1:64450"}"""
        val legacyDecoded = ProtocolJson.decodeFromString(PersistedDesktopState.serializer(), legacyJson)
        assertEquals(null, legacyDecoded.desktopSidebarWidthDp)

        val saved = PersistedDesktopState(desktopSidebarWidthDp = 356f)
        val encoded = ProtocolJson.encodeToString(PersistedDesktopState.serializer(), saved)
        val decoded = ProtocolJson.decodeFromString(PersistedDesktopState.serializer(), encoded)
        assertEquals(356f, decoded.desktopSidebarWidthDp)
    }
}
