package dev.lework

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.SearchMatchRole
import dev.lework.protocol.SearchRoleFilter
import dev.lework.protocol.SessionSearchHit
import dev.lework.protocol.SessionSearchMatch
import dev.lework.store.ConsoleUiState
import dev.lework.ui.ConsoleThemeMode
import dev.lework.ui.Everforest
import dev.lework.ui.ProvideConsoleTheme
import dev.lework.ui.desktop.DesktopSearchDialogPanel
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image as SkiaImage
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSearchDialogUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    private fun testEngine(id: String, displayName: String): EngineInfo = EngineInfo(
        id = id,
        displayName = displayName,
        kind = EngineKind.CLI,
        status = EngineStatus(installed = true, ready = true),
        capabilities = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
        ),
    )

    private fun sixEngines(): List<EngineInfo> = listOf(
        testEngine("claude", "Claude"),
        testEngine("pi", "Pi"),
        testEngine("codex", "Codex"),
        testEngine("agy", "AGY"),
        testEngine("dsh", "DSH"),
        testEngine("acp", "ACP"),
    )

    private fun captureIfRequested(name: String, bitmap: org.jetbrains.skia.Bitmap) {
        System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let { dir ->
            val outDir = File(dir).apply { mkdirs() }
            SkiaImage.makeFromBitmap(bitmap)
                .encodeToData(EncodedImageFormat.PNG)
                ?.let { File(outDir, name).writeBytes(it.bytes) }
        }
    }

    @Test
    fun `multi-engine filter bar keeps workspace and archived toggles single-line and unclipped even at min width`() =
        runComposeUiTest {
            val state = ConsoleUiState(
                hasEnteredWorkspace = true,
                engines = sixEngines(),
                selectedWorkspacePath = "/Users/demo/workspace/lework",
            )

            setContent {
                ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                    Box(
                        modifier = Modifier
                            .size(740.dp, 560.dp)
                            .background(Everforest.BgDim)
                            .padding(20.dp)
                            .testTag("search_capture_empty_wide"),
                        contentAlignment = Alignment.Center,
                    ) {
                        DesktopSearchDialogPanel(
                            state = state,
                            onSearch = { _, _, _, _, _, _ -> },
                            onJumpToHit = { _, _ -> },
                            onDismiss = {},
                            modifier = Modifier.size(680.dp, 500.dp),
                        )
                    }
                }
            }
            waitForIdle()

            val dialogBounds = onNodeWithTag("desktop_global_search_dialog").fetchSemanticsNode().boundsInRoot
            val filterBarBounds = onNodeWithTag("desktop_global_search_filter_bar").fetchSemanticsNode().boundsInRoot
            val wsBounds = onNodeWithTag("search_filter_current_ws").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val archivedBounds = onNodeWithTag("search_filter_archived").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            // Both scope toggles must stay completely inside the dialog bounds (never clipped off the right edge)
            assertTrue(
                wsBounds.right <= dialogBounds.right - 1f,
                "Current workspace chip must stay within dialog right edge: ws=${wsBounds.right}, dialog=${dialogBounds.right}",
            )
            assertTrue(
                archivedBounds.right <= dialogBounds.right - 1f,
                "Include archived chip must stay within dialog right edge: archived=${archivedBounds.right}, dialog=${dialogBounds.right}",
            )
            // Single-line chip height (~26dp) — must never wrap onto 2+ lines
            assertTrue(
                wsBounds.height <= 32f,
                "Current workspace chip must remain single-line, got height=${wsBounds.height}",
            )
            assertTrue(
                archivedBounds.height <= 32f,
                "Include archived chip must remain single-line, got height=${archivedBounds.height}",
            )
            // Compact two-tier filter bar without vertical void bloat
            assertTrue(
                filterBarBounds.height <= 90f,
                "Two-tier filter bar should stay compact (<=90px at 1x density), got ${filterBarBounds.height}",
            )

            // All 6 engines (including 6th engine `acp`, previously dropped by .take(5)) must be reachable
            onNodeWithTag("desktop_global_search_engine_row").assertIsDisplayed()
            onNodeWithTag("search_filter_engine_all").assertIsDisplayed()
            onNodeWithTag("search_filter_engine_claude").assertIsDisplayed()
            onNodeWithTag("search_filter_engine_dsh").assertIsDisplayed()
            onNodeWithTag("search_filter_engine_acp").performScrollTo().assertIsDisplayed()

            captureIfRequested(
                "search_dialog_empty_680.png",
                onNodeWithTag("search_capture_empty_wide").captureToImage().asSkiaBitmap(),
            )
        }

    @Test
    fun `narrow 560dp dialog still renders all role segments, workspace, archived, and reset button unclipped`() =
        runComposeUiTest {
            var resetCalls = 0
            var lastEngine: String? = "claude"
            var lastRole = SearchRoleFilter.USER
            var lastCurWs = true
            var lastArchived = true

            val state = ConsoleUiState(
                hasEnteredWorkspace = true,
                engines = sixEngines(),
                selectedWorkspacePath = "/Users/demo/workspace/lework",
                searchEngineFilter = "claude",
                searchRoleFilter = SearchRoleFilter.USER,
                searchScopeCurrentWorkspace = true,
                searchIncludeArchived = true,
            )

            setContent {
                ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                    Box(
                        modifier = Modifier
                            .size(600.dp, 500.dp)
                            .background(Everforest.BgDim)
                            .padding(20.dp)
                            .testTag("search_capture_narrow_560"),
                        contentAlignment = Alignment.Center,
                    ) {
                        DesktopSearchDialogPanel(
                            state = state,
                            onSearch = { _, eng, role, curWs, archived, _ ->
                                resetCalls++
                                lastEngine = eng
                                lastRole = role
                                lastCurWs = curWs
                                lastArchived = archived
                            },
                            onJumpToHit = { _, _ -> },
                            onDismiss = {},
                            modifier = Modifier.size(560.dp, 460.dp),
                        )
                    }
                }
            }
            waitForIdle()

            val dialogBounds = onNodeWithTag("desktop_global_search_dialog").fetchSemanticsNode().boundsInRoot
            val resetBounds = onNodeWithTag("search_filter_reset").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val archivedBounds = onNodeWithTag("search_filter_archived").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val wsBounds = onNodeWithTag("search_filter_current_ws").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

            assertTrue(resetBounds.right <= dialogBounds.right - 1f, "Reset button must not clip at 560dp")
            assertTrue(archivedBounds.height <= 32f && wsBounds.height <= 32f, "Scope chips must stay single-line at 560dp")

            captureIfRequested(
                "search_dialog_narrow_560.png",
                onNodeWithTag("search_capture_narrow_560").captureToImage().asSkiaBitmap(),
            )

            onNodeWithTag("search_filter_reset").performClick()
            waitForIdle()
            assertEquals(1, resetCalls)
            assertEquals(null, lastEngine)
            assertEquals(SearchRoleFilter.ALL, lastRole)
            assertEquals(false, lastCurWs)
            assertEquals(false, lastArchived)
        }

    @Test
    fun `single-engine environment hides redundant engine filter strip per UX Principle 2`() = runComposeUiTest {
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            engines = listOf(testEngine("claude", "Claude")),
            selectedWorkspacePath = "/Users/demo/workspace/lework",
        )

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(modifier = Modifier.fillMaxSize()) {
                    DesktopSearchDialogPanel(
                        state = state,
                        onSearch = { _, _, _, _, _, _ -> },
                        onJumpToHit = { _, _ -> },
                        onDismiss = {},
                        modifier = Modifier.size(640.dp, 460.dp),
                    )
                }
            }
        }
        waitForIdle()

        onAllNodesWithTag("desktop_global_search_engine_row").assertCountEquals(0)
        onNodeWithTag("search_filter_role_all").assertIsDisplayed()
        onNodeWithTag("search_filter_current_ws").assertIsDisplayed()
        onNodeWithTag("search_filter_archived").assertIsDisplayed()
    }

    @Test
    fun `results and no-results states render cleanly and wire one-click filter recovery actions`() = runComposeUiTest {
        val nowMs = 1_760_000_000_000L
        val hits = listOf(
            SessionSearchHit(
                sessionId = "host:agy:s1",
                engineId = "agy",
                title = "优化全局搜索对话框与筛选栏排版",
                cwd = "/Users/demo/personal/lework",
                updatedAt = nowMs - 600_000L,
                matchCount = 2,
                matches = listOf(
                    SessionSearchMatch(
                        seq = 12,
                        role = SearchMatchRole.USER,
                        snippet = "全局搜索的筛选栏右侧「当前工作区」换行了，帮我优化下排版和视觉层级。",
                        ts = nowMs - 900_000L,
                    ),
                    SessionSearchMatch(
                        seq = 13,
                        role = SearchMatchRole.ASSISTANT,
                        snippet = "已拆分为角色分段控件与横向可滚动的引擎筛选条，所有筛选标签保持单行显示。",
                        ts = nowMs - 600_000L,
                    ),
                ),
            ),
            SessionSearchHit(
                sessionId = "host:claude:s2",
                engineId = "claude",
                title = "排查桌面端快捷键与全局搜索焦点同步",
                cwd = "/Users/demo/personal/lework",
                updatedAt = nowMs - 86_400_000L,
                archived = true,
                matchCount = 1,
                matches = listOf(
                    SessionSearchMatch(
                        seq = 4,
                        role = SearchMatchRole.ASSISTANT,
                        snippet = "重新打开全局搜索弹窗时会自动全选上次的检索词，确保继续输入立即替换。",
                        ts = nowMs - 86_400_000L,
                    ),
                ),
            ),
        )

        val resultsState = ConsoleUiState(
            hasEnteredWorkspace = true,
            engines = sixEngines(),
            selectedWorkspacePath = "/Users/demo/personal/lework",
            searchQuery = "全局搜索 筛选",
            searchIncludeArchived = true,
            searchHits = hits,
            searchTotalSessions = 48,
        )

        setContent {
            ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                Box(
                    modifier = Modifier
                        .size(740.dp, 620.dp)
                        .background(Everforest.BgDim)
                        .padding(20.dp)
                        .testTag("search_capture_results"),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopSearchDialogPanel(
                        state = resultsState,
                        onSearch = { _, _, _, _, _, _ -> },
                        onJumpToHit = { _, _ -> },
                        onDismiss = {},
                        modifier = Modifier.size(680.dp, 560.dp),
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("desktop_global_search_results").assertIsDisplayed()
        onNodeWithText("2 会话 · 3 条").assertIsDisplayed()
        onNodeWithTag("search_hit_host:agy:s1_12").assertIsDisplayed()
        onNodeWithTag("search_hit_host:claude:s2_4").assertIsDisplayed()

        captureIfRequested(
            "search_dialog_results_680.png",
            onNodeWithTag("search_capture_results").captureToImage().asSkiaBitmap(),
        )
    }

    @Test
    fun `no-results state shows contextual recovery buttons and dispatches reset and include-archived actions`() =
        runComposeUiTest {
            var resetTriggered = false
            var includeArchivedTriggered = false

            val emptyResultsState = ConsoleUiState(
                hasEnteredWorkspace = true,
                engines = sixEngines(),
                selectedWorkspacePath = "/Users/demo/personal/lework",
                searchQuery = "不存在的关键词",
                searchRoleFilter = SearchRoleFilter.USER,
                searchEngineFilter = "claude",
                searchIncludeArchived = false,
                searchHits = emptyList(),
                searchTotalSessions = 24,
            )

            setContent {
                ProvideConsoleTheme(ConsoleThemeMode.EVERFOREST) {
                    Box(
                        modifier = Modifier
                            .size(740.dp, 560.dp)
                            .background(Everforest.BgDim)
                            .padding(20.dp)
                            .testTag("search_capture_no_results"),
                        contentAlignment = Alignment.Center,
                    ) {
                        DesktopSearchDialogPanel(
                            state = emptyResultsState,
                            onSearch = { _, eng, role, curWs, archived, _ ->
                                if (eng == null && role == SearchRoleFilter.ALL && !curWs) {
                                    resetTriggered = true
                                }
                                if (archived) {
                                    includeArchivedTriggered = true
                                }
                            },
                            onJumpToHit = { _, _ -> },
                            onDismiss = {},
                            modifier = Modifier.size(680.dp, 500.dp),
                        )
                    }
                }
            }
            waitForIdle()

            onNodeWithTag("search_empty_reset_filters").assertIsDisplayed()
            onNodeWithTag("search_empty_include_archived").assertIsDisplayed()

            captureIfRequested(
                "search_dialog_no_results_680.png",
                onNodeWithTag("search_capture_no_results").captureToImage().asSkiaBitmap(),
            )

            onNodeWithTag("search_empty_reset_filters").performClick()
            onNodeWithTag("search_empty_include_archived").performClick()
            waitForIdle()

            assertTrue(resetTriggered, "Clicking '清除筛选条件' should reset role/engine/workspace filters")
            assertTrue(includeArchivedTriggered, "Clicking '包含已归档重试' should enable includeArchived")
        }
}
