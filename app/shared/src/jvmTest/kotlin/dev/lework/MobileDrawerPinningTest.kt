package dev.lework

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.FALLBACK_PROJECT_GROUP_KEY
import dev.lework.store.SidebarGroupingMode
import dev.lework.ui.ConsoleApp
import dev.lework.ui.Everforest
import dev.lework.ui.TasksSidebarContent
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MobileDrawerPinningTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = false
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun testEngines(): List<EngineInfo> = listOf(
        EngineInfo(
            id = "claude",
            displayName = "Claude",
            kind = EngineKind.CLI,
            capabilities = EngineCapabilities(
                permissions = true,
                images = true,
                modelSwitch = true,
                modes = true,
                history = true,
                cancel = true,
            ),
            status = EngineStatus(installed = true, ready = true),
        ),
    )

    private fun session(
        id: String,
        title: String,
        cwd: String,
        updatedAt: Long,
        state: SessionState = SessionState.IDLE,
        archived: Boolean = false,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "claude",
        cwd = cwd,
        title = title,
        state = state,
        archived = archived,
        createdAt = updatedAt - 100L,
        updatedAt = updatedAt,
        lastSeq = 1,
    )

    private fun baseState(
        sessions: List<SessionMeta>,
        pinnedSessionIds: List<String> = emptyList(),
        drawerShowArchived: Boolean = false,
    ): ConsoleUiState = ConsoleUiState(
        hasEnteredWorkspace = true,
        connectionStatus = ConnectionStatus.CONNECTED,
        hub = HubInfo(
            id = "hub_test",
            name = "Mac Mini",
            role = HubRole.MASTER,
            platform = PlatformType.DARWIN,
            version = "0.9.8",
        ),
        engines = testEngines(),
        sessions = sessions,
        pinnedSessionIds = pinnedSessionIds,
        sidebarGroupingMode = SidebarGroupingMode.PROJECT,
        drawerShowArchived = drawerShowArchived,
    )

    @Test
    fun pinningHomeDirectorySessionPromotesItAboveProjectGroupsAndDeduplicates() = runComposeUiTest {
        val initial = baseState(
            sessions = listOf(
                session("s_lework", "Lework 移动端优化", "/workspace/lework", 10_000L),
                session("s_dot", "Dotfiles 配置整理", "/workspace/dotfiles", 9_000L),
                session("s_health", "身体饮食调理", "/Users/letra", 8_000L),
            ),
        )

        setContent {
            var uiState by remember { mutableStateOf(initial) }
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .size(width = 320.dp, height = 740.dp)
                        .background(Everforest.BgDim),
                ) {
                    TasksSidebarContent(
                        state = uiState,
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = {},
                        onTogglePinSession = { sid ->
                            uiState = uiState.copy(
                                pinnedSessionIds = if (sid in uiState.pinnedSessionIds) {
                                    uiState.pinnedSessionIds - sid
                                } else {
                                    listOf(sid) + uiState.pinnedSessionIds
                                },
                            )
                        },
                    )
                }
            }
        }

        waitForIdle()

        // Initially: no pinned section, home-directory session sits at the bottom under 通用 / 主目录
        assertEquals(0, onAllNodesWithTag("drawer_hdr_pinned", useUnmergedTree = true).fetchSemanticsNodes().size)
        onNodeWithTag("project_group_header_$FALLBACK_PROJECT_GROUP_KEY").assertIsDisplayed()
        val projectTopBefore = onNodeWithTag("session_row_s_lework").getUnclippedBoundsInRoot().top
        val healthTopBefore = onNodeWithTag("session_row_s_health").getUnclippedBoundsInRoot().top
        assertTrue(healthTopBefore > projectTopBefore, "Expected home-directory session below project sessions before pinning")

        // Open row overflow menu and pin the global home-directory session
        onNodeWithTag("session_more_s_health").performClick()
        waitForIdle()
        onNodeWithTag("session_menu_pin_s_health").assertIsDisplayed()
        onNodeWithText("置顶会话").assertIsDisplayed()
        onNodeWithTag("session_menu_pin_s_health").performClick()
        waitForIdle()

        // Now pinned header appears, session floats above all project groups, appears once, and empty fallback group disappears
        onNodeWithTag("drawer_hdr_pinned", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(1, onAllNodesWithTag("session_row_s_health").fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithTag("project_group_header_$FALLBACK_PROJECT_GROUP_KEY").fetchSemanticsNodes().size)
        val pinnedTopAfter = onNodeWithTag("session_row_s_health").getUnclippedBoundsInRoot().top
        val projectTopAfter = onNodeWithTag("session_row_s_lework").getUnclippedBoundsInRoot().top
        assertTrue(pinnedTopAfter < projectTopAfter, "Expected pinned session above project sessions")

        // Unpin from menu restores original layout cleanly
        onNodeWithTag("session_more_s_health").performClick()
        waitForIdle()
        onNodeWithText("取消置顶").assertIsDisplayed()
        onNodeWithTag("session_menu_pin_s_health").performClick()
        waitForIdle()

        assertEquals(0, onAllNodesWithTag("drawer_hdr_pinned", useUnmergedTree = true).fetchSemanticsNodes().size)
        onNodeWithTag("project_group_header_$FALLBACK_PROJECT_GROUP_KEY").assertIsDisplayed()
        assertEquals(1, onAllNodesWithTag("session_row_s_health").fetchSemanticsNodes().size)
    }

    @Test
    fun pinningOnlySessionHidesEmptyPlaceholderAndArchivedMenuHidesPinAction() = runComposeUiTest {
        val initial = baseState(
            sessions = listOf(
                session("s_only", "身体饮食调理", "/Users/letra", 10_000L),
                session("s_arch", "旧归档会话", "/workspace/lework", 5_000L, archived = true),
            ),
            pinnedSessionIds = listOf("s_only"),
        )

        var showArchived by mutableStateOf(false)
        setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .size(width = 320.dp, height = 740.dp)
                        .background(Everforest.BgDim),
                ) {
                    TasksSidebarContent(
                        state = initial.copy(drawerShowArchived = showArchived),
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = {},
                    )
                }
            }
        }

        waitForIdle()

        // Only active session is pinned: pinned section shows, no misleading empty-history placeholder
        onNodeWithTag("drawer_hdr_pinned", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("session_row_s_only").assertIsDisplayed()
        onNodeWithText("还没有历史会话，发一条消息即可开始").assertDoesNotExist()

        // Archived sessions must not offer a pin menu action
        runOnIdle { showArchived = true }
        waitForIdle()
        onNodeWithTag("session_more_s_arch").performClick()
        waitForIdle()
        assertEquals(0, onAllNodesWithTag("session_menu_pin_s_arch").fetchSemanticsNodes().size)
        onNodeWithText("移出归档").assertIsDisplayed()
    }

    @Test
    fun mobileConsoleAppWiresDrawerPinActionToStoreAndPersistsPrefs() = runComposeUiTest {
        val transport = FakeHubTransport().apply {
            customEngines = testEngines()
        }
        transport.sessions.addAll(
            listOf(
                session("s_proj", "项目任务", "/workspace/lework", 10_000L),
                session("s_global", "身体饮食调理", "/Users/letra", 8_000L),
            ),
        )

        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, transport) }
            store = created
            Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        waitForIdle()

        // Open mobile drawer
        onNodeWithTag("topbar_btn_menu").assertIsDisplayed().performClick()
        waitForIdle()

        // Pin via overflow menu
        onNodeWithTag("session_more_s_global").assertIsDisplayed().performClick()
        waitForIdle()
        onNodeWithTag("session_menu_pin_s_global").assertIsDisplayed().performClick()
        waitForIdle()

        assertTrue("s_global" in store.state.value.pinnedSessionIds)
        assertTrue("s_global" in JvmPlatformTestHooks.savedPrefs.pinnedSessionIds)
        onNodeWithTag("drawer_hdr_pinned", useUnmergedTree = true).assertIsDisplayed()

        // Unpin via overflow menu
        onNodeWithTag("session_more_s_global").performClick()
        waitForIdle()
        onNodeWithTag("session_menu_pin_s_global").performClick()
        waitForIdle()

        assertFalse("s_global" in store.state.value.pinnedSessionIds)
        assertFalse("s_global" in JvmPlatformTestHooks.savedPrefs.pinnedSessionIds)
        assertEquals(0, onAllNodesWithTag("drawer_hdr_pinned", useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
