package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.SearchMatchRole
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionSearchHit
import dev.lework.protocol.SessionSearchMatch
import dev.lework.protocol.SessionSearchParams
import dev.lework.protocol.SessionSearchResult
import dev.lework.protocol.SessionState
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.FALLBACK_PROJECT_GROUP_KEY
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.hostScopedKey
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.MobileDrawerScrollSyncState
import dev.lework.ui.TasksSidebarContent
import dev.lework.ui.resolveMobileDrawerActiveItemTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class MobileDrawerLocateAndSearchTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = false
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun makeSession(
        id: String,
        cwd: String,
        title: String,
        engineId: String = "agy",
        updatedAt: Long,
        archived: Boolean = false,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        title = title,
        state = SessionState.IDLE,
        createdAt = updatedAt - 1_000L,
        updatedAt = updatedAt,
        lastSeq = 4,
        archived = archived,
    )

    @Test
    fun resolveMobileDrawerActiveItemTargetComputesExactIndexAcrossModes() {
        val sessions = buildList {
            for (i in 1..6) {
                add(makeSession("alpha_$i", "/work/alpha", "Alpha 任务 $i", updatedAt = 1_700_000_900_000L - i * 1_000L))
            }
            for (i in 1..4) {
                add(makeSession("zeta_$i", "/work/zeta", "Zeta 任务 $i", updatedAt = 1_700_000_700_000L - i * 1_000L))
            }
            add(makeSession("home_target", "/Users/alice", "日常记录助手", updatedAt = 1_700_000_500_000L))
            add(makeSession("arch_target", "/work/alpha", "已归档旧任务", updatedAt = 1_700_000_400_000L, archived = true))
        }

        val stateProject = ConsoleUiState(
            hasEnteredWorkspace = true,
            activeHostId = "hub_1",
            activeSessionId = "home_target",
            activeSessionHostId = "hub_1",
            sessions = sessions,
            sidebarGroupingMode = SidebarGroupingMode.PROJECT,
        )
        val projectGroups = stateProject.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
        val targetProject = resolveMobileDrawerActiveItemTarget(
            state = stateProject,
            isGroupedByProject = true,
            collapsedGroupKeys = stateProject.effectiveCollapsedProjectGroupKeys,
            pinnedList = emptyList(),
            waitingList = emptyList(),
            projectGroups = projectGroups,
            flatTimeList = emptyList(),
            archivedList = emptyList(),
            archivedGroups = emptyList(),
        )
        assertNotNull(targetProject)
        // hdr_history (0) + grp_alpha (1) + 6 rows (2..7) + grp_zeta (8) + 4 rows (9..12) + grp_fallback (13) + home_target (14)
        assertEquals(hostScopedKey("hub_1", "home_target"), targetProject.key)
        assertEquals(14, targetProject.lazyIndex)

        val stateArchived = stateProject.copy(
            activeSessionId = "arch_target",
            drawerShowArchived = true,
            sidebarGroupingMode = SidebarGroupingMode.TIME,
        )
        val archivedList = stateArchived.unifiedArchivedSessions()
        val targetArch = resolveMobileDrawerActiveItemTarget(
            state = stateArchived,
            isGroupedByProject = false,
            collapsedGroupKeys = emptySet(),
            pinnedList = emptyList(),
            waitingList = emptyList(),
            projectGroups = emptyList(),
            flatTimeList = emptyList(),
            archivedList = archivedList,
            archivedGroups = emptyList(),
        )
        assertNotNull(targetArch)
        // hdr_archived_hint (0) + arch_target (1)
        assertEquals(1, targetArch.lazyIndex)
    }

    @Test
    fun openingMobileDrawerExpandsCollapsedGroupAndScrollsActiveSessionIntoView() = runDesktopComposeUiTest {
        val sessions = buildList {
            for (i in 1..8) {
                add(makeSession("alpha_$i", "/work/alpha", "Alpha 任务 $i", updatedAt = 1_700_000_900_000L - i * 1_000L))
            }
            for (i in 1..8) {
                add(makeSession("beta_$i", "/work/beta", "Beta 任务 $i", updatedAt = 1_700_000_800_000L - i * 1_000L))
            }
            add(makeSession("home_deep", "/Users/alice", "通用深层会话", updatedAt = 1_700_000_500_000L))
        }

        val listState = LazyListState()
        val syncState = MobileDrawerScrollSyncState()
        var drawerVisible by mutableStateOf(false)
        var uiState by mutableStateOf(
            ConsoleUiState(
                hasEnteredWorkspace = true,
                activeHostId = "hub_1",
                activeSessionId = "home_deep",
                activeSessionHostId = "hub_1",
                sessions = sessions,
                sidebarGroupingMode = SidebarGroupingMode.PROJECT,
                collapsedProjectGroupKeys = setOf(FALLBACK_PROJECT_GROUP_KEY),
            ),
        )
        var ensureCalls = 0

        setContent {
            Box(modifier = Modifier.width(316.dp).height(420.dp)) {
                TasksSidebarContent(
                    state = uiState,
                    isDrawerVisible = drawerVisible,
                    drawerListState = listState,
                    scrollSyncState = syncState,
                    onNewSession = {},
                    onOpenUsage = {},
                    onSelectFilter = {},
                    onSelectSession = {},
                    onRefresh = {},
                    onLogout = {},
                    onEnsureActiveSessionVisible = {
                        ensureCalls++
                        uiState = uiState.copy(
                            collapsedProjectGroupKeys = uiState.collapsedProjectGroupKeys - FALLBACK_PROJECT_GROUP_KEY,
                        )
                    },
                    onToggleProjectGroupCollapsed = { key ->
                        val next = if (key in uiState.collapsedProjectGroupKeys) {
                            uiState.collapsedProjectGroupKeys - key
                        } else {
                            uiState.collapsedProjectGroupKeys + key
                        }
                        uiState = uiState.copy(collapsedProjectGroupKeys = next)
                    },
                )
            }
        }

        waitForIdle()
        assertEquals(0, ensureCalls)

        // Open drawer -> auto-expands collapsed fallback group and scrolls directly to `home_deep`
        drawerVisible = true
        waitForIdle()
        mainClock.advanceTimeBy(100L)
        waitForIdle()

        assertEquals(1, ensureCalls)
        assertFalse(FALLBACK_PROJECT_GROUP_KEY in uiState.collapsedProjectGroupKeys)
        val expectedKey = hostScopedKey("hub_1", "home_deep")
        assertTrue(
            listState.layoutInfo.visibleItemsInfo.any { it.key == expectedKey },
            "Expected active session $expectedKey to be scrolled into mobile drawer viewport, visible=${listState.layoutInfo.visibleItemsInfo.map { it.key }}",
        )
    }

    @Test
    fun storeDrawerContentSearchFindsRenamedAndArchivedSessionsAndJumpsToSeq() = runTest {
        val transport = FakeHubTransport().apply {
            customEngines = listOf(
                EngineInfo(
                    id = "agy",
                    displayName = "AGY",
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
                    defaultModel = "gemini-4-neon",
                ),
            )
            sessions.add(
                makeSession(
                    id = "sess_renamed",
                    cwd = "/Users/alice",
                    title = "日常记录助手",
                    updatedAt = 1_700_000_900_000L,
                ),
            )
            sessions.add(
                makeSession(
                    id = "sess_archived",
                    cwd = "/work/notes",
                    title = "旧笔记整理",
                    updatedAt = 1_700_000_800_000L,
                    archived = true,
                ),
            )
            sessionEventsMap["sess_renamed"] = mutableListOf(
                AgentEvent.UserMessage(
                    seq = 1,
                    sessionId = "sess_renamed",
                    ts = 1_700_000_890_000L,
                    messageId = "u_1",
                    text = "鱼油和维生素D怎么搭配吃",
                ),
                AgentEvent.AssistantDelta(
                    seq = 2,
                    sessionId = "sess_renamed",
                    ts = 1_700_000_895_000L,
                    messageId = "a_1",
                    text = "随餐吃吸收更好。",
                ),
            )
            sessionEventsMap["sess_archived"] = mutableListOf(
                AgentEvent.UserMessage(
                    seq = 1,
                    sessionId = "sess_archived",
                    ts = 1_700_000_790_000L,
                    messageId = "u_arch_1",
                    text = "之前记的鱼油品牌清单",
                ),
            )
        }

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Collapse fallback group to verify jumping to a search hit auto-expands it
            store.toggleProjectGroupCollapsed(FALLBACK_PROJECT_GROUP_KEY)
            assertTrue(FALLBACK_PROJECT_GROUP_KEY in store.state.value.collapsedProjectGroupKeys)

            // Search by message content that does NOT appear in the renamed title "日常记录助手"
            store.setDrawerSearchQuery("鱼油", searchContent = true)
            advanceTimeBy(300L)
            runCurrent()

            val stateAfterSearch = store.state.value
            assertFalse(stateAfterSearch.drawerContentSearchLoading)
            assertNull(stateAfterSearch.drawerContentSearchError)
            assertEquals(2, stateAfterSearch.drawerContentSearchHits.size)
            // Non-archived session appears ahead of archived session
            assertEquals("sess_renamed", stateAfterSearch.drawerContentSearchHits[0].sessionId)
            assertEquals("sess_archived", stateAfterSearch.drawerContentSearchHits[1].sessionId)

            // Toggle archived-only filter while searching -> restricts content hits to archived sessions
            store.setDrawerShowArchived(true)
            runCurrent()
            assertEquals(listOf("sess_archived"), store.state.value.drawerContentSearchHits.map { it.sessionId })

            // Switch back to active view and jump to matched message seq=1 of renamed session
            store.setDrawerShowArchived(false)
            runCurrent()
            store.jumpToSearchHit(sessionId = "sess_renamed", targetSeq = 1, highlightQuery = "鱼油")
            runCurrent()

            val afterJump = store.state.value
            assertEquals("sess_renamed", afterJump.activeSessionId)
            assertEquals(1, afterJump.pendingJumpSeq)
            assertEquals(1, afterJump.highlightedSeq)
            assertEquals("鱼油", afterJump.highlightedQuery)
            assertFalse(FALLBACK_PROJECT_GROUP_KEY in afterJump.collapsedProjectGroupKeys)

            // Clearing search query clears content hits immediately
            store.setDrawerSearchQuery("", searchContent = true)
            runCurrent()
            assertTrue(store.state.value.drawerContentSearchHits.isEmpty())
            assertFalse(store.state.value.drawerContentSearchLoading)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun storeDrawerContentSearchSilentlyDegradesWhenHubLacksSearchMethod() = runTest {
        val delegate = FakeHubTransport()
        val transport = object : HubTransport by delegate {
            override suspend fun searchSessions(params: SessionSearchParams): SessionSearchResult {
                throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "session.search not supported")
            }
        }
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            store.setDrawerSearchQuery("任意词", searchContent = true)
            advanceTimeBy(300L)
            runCurrent()

            val st = store.state.value
            assertFalse(st.drawerContentSearchLoading)
            assertNull(st.drawerContentSearchError)
            assertTrue(st.drawerContentSearchHits.isEmpty())
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun mobileDrawerRendersContentSearchMatchesAndDispatchesJumpCallback() = runDesktopComposeUiTest {
        val hit = SessionSearchHit(
            sessionId = "host:agy:demo-1",
            engineId = "agy",
            title = "日常记录助手",
            cwd = "/Users/alice",
            updatedAt = 1_700_000_900_000L,
            archived = false,
            matchCount = 1,
            matches = listOf(
                SessionSearchMatch(
                    seq = 12,
                    role = SearchMatchRole.USER,
                    ts = 1_700_000_890_000L,
                    snippet = "鱼油随餐吃吸收更好吗",
                ),
            ),
        )
        val uiState = ConsoleUiState(
            hasEnteredWorkspace = true,
            activeHostId = "hub_1",
            drawerSearchQuery = "鱼油",
            drawerContentSearchQuery = "鱼油",
            drawerContentSearchHits = listOf(hit),
            drawerContentSearchHitHostIds = mapOf("host:agy:demo-1" to "hub_1"),
            sessions = listOf(
                makeSession("host:agy:demo-1", "/Users/alice", "日常记录助手", updatedAt = 1_700_000_900_000L),
            ),
        )
        var jumped: Triple<String, Int, String?>? = null

        setContent {
            Box(modifier = Modifier.width(316.dp).fillMaxHeight()) {
                TasksSidebarContent(
                    state = uiState,
                    onNewSession = {},
                    onOpenUsage = {},
                    onSelectFilter = {},
                    onSelectSession = {},
                    onRefresh = {},
                    onLogout = {},
                    onJumpToSearchHit = { sid, seq, hostId, _ ->
                        jumped = Triple(sid, seq, hostId)
                    },
                )
            }
        }

        waitForIdle()
        onNodeWithTag("drawer_hdr_content_search", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_content_hit_host:agy:demo-1", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("drawer_content_match_host:agy:demo-1_12", useUnmergedTree = true).assertIsDisplayed().performClick()
        waitForIdle()

        assertEquals(Triple("host:agy:demo-1", 12, "hub_1"), jumped)
        // Must not show misleading empty-state text when content search returned hits
        assertEquals(0, onAllNodesWithTag("empty_history", useUnmergedTree = true).fetchSemanticsNodes().size)
    }
}
