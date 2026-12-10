package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.runDesktopComposeUiTest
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
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.hostScopedKey
import dev.lework.ui.ConsoleApp
import dev.lework.ui.desktop.DesktopSidebar
import dev.lework.ui.desktop.DesktopSidebarResizeTestHooks
import dev.lework.ui.desktop.DesktopSidebarScrollSyncState
import dev.lework.ui.desktop.LocalWindowChromeLeadingInset
import dev.lework.ui.desktop.resolveDesktopSidebarActiveItemTarget
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSidebarScrollStabilityTest {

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

    private fun makeSession(
        id: String,
        cwd: String,
        title: String,
        state: SessionState = SessionState.IDLE,
        updatedAt: Long,
        archived: Boolean = false,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "claude",
        cwd = cwd,
        title = title,
        state = state,
        createdAt = updatedAt - 1_000L,
        updatedAt = updatedAt,
        lastSeq = 1,
        archived = archived,
    )

    private fun buildTransportWithRealisticGroups(): FakeHubTransport {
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
                    defaultModel = "claude-sonnet-4-6",
                ),
            )
            // Pinned sessions (3)
            sessions.add(makeSession("pin_1", "/work/pin", "置顶任务 1", updatedAt = 1_700_000_900_000L))
            sessions.add(makeSession("pin_2", "/work/pin", "置顶任务 2", updatedAt = 1_700_000_899_000L))
            sessions.add(makeSession("pin_3", "/work/pin", "置顶任务 3", updatedAt = 1_700_000_898_000L))

            // 6 project groups above letra/lework (alphabetically sorted before letra/lework)
            for (i in 1..9) {
                sessions.add(
                    makeSession(
                        id = "gecko_$i",
                        cwd = "/work/gecko",
                        title = "Gecko 会话 $i",
                        updatedAt = 1_700_000_800_000L - i * 1_000L,
                    ),
                )
            }
            sessions.add(makeSession("gecko_home_1", "/work/gecko-home-repo", "Gecko Home", updatedAt = 1_700_000_750_000L))
            sessions.add(makeSession("gecko_ex_1", "/work/gecko_ex_app", "Gecko Ex App", updatedAt = 1_700_000_740_000L))
            sessions.add(makeSession("gh_pano_1", "/work/github-30k-pano", "GitHub Pano", updatedAt = 1_700_000_730_000L))
            sessions.add(makeSession("go_1", "/work/go", "Go Sandbox", updatedAt = 1_700_000_720_000L))
            sessions.add(makeSession("infra_1", "/work/infra", "Infra Check", updatedAt = 1_700_000_710_000L))

            // Expanded group 1: letra (5 sessions)
            for (i in 1..5) {
                sessions.add(
                    makeSession(
                        id = "letra_$i",
                        cwd = "/work/letra",
                        title = "Letra 会话 $i",
                        updatedAt = 1_700_000_600_000L - i * 1_000L,
                    ),
                )
            }

            // Expanded group 2: lework (active session is first in lework -> session index 5, LazyColumn index > 10)
            sessions.add(
                makeSession(
                    id = "lework_version",
                    cwd = "/work/lework",
                    title = "版本升级能力",
                    state = SessionState.RUNNING,
                    updatedAt = 1_700_000_599_000L,
                ),
            )
            sessions.add(
                makeSession(
                    id = "lework_hotkey",
                    cwd = "/work/lework",
                    title = "修改应用唤起快捷键",
                    updatedAt = 1_700_000_598_000L,
                ),
            )
            sessions.add(
                makeSession(
                    id = "lework_iphone",
                    cwd = "/work/lework",
                    title = "iPhone 未显示主机名排查",
                    updatedAt = 1_700_000_597_000L,
                ),
            )
        }
    }

    @Test
    fun resolveActiveItemTargetComputesExactLazyColumnIndexAcrossHeadersAndCollapsedGroups() {
        val hub = HubInfo(id = "hub-local", name = "letra-mbp", role = HubRole.MASTER, platform = PlatformType.DARWIN, version = "0.9.23")
        val transport = buildTransportWithRealisticGroups()
        val baseState = ConsoleUiState(
            hub = hub,
            sessions = transport.sessions.toList(),
            pinnedSessionIds = listOf("pin_1", "pin_2", "pin_3"),
            pinnedSectionCollapsed = true,
            sidebarGroupingMode = SidebarGroupingMode.PROJECT,
            activeSessionId = "lework_version",
        )
        val groups = baseState.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
        val collapsedKeys = groups
            .filter { it.displayName != "letra" && it.displayName != "lework" }
            .map { it.key }
            .toSet()
        val state = baseState.copy(collapsedProjectGroupKeys = collapsedKeys)

        val pinnedList = state.unifiedPinnedSidebarSessions()
        val waitingList = state.unifiedFloatingWaitingSessions(excludePinned = true)
        val projectGroups = state.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
        val flatTimeList = state.unifiedFlatTimeSidebarSessions(excludePinned = true, excludeFloatingWaiting = true)
        val archivedList = state.unifiedArchivedSessions()
        val archivedGroups = state.archivedProjectGroups

        // Verify the old bug condition: session index in unifiedVisibleSidebarSessions != LazyColumn index
        val visibleSessionIdx = state.unifiedVisibleSidebarSessions.indexOfFirst { it.session.id == "lework_version" }
        val target = resolveDesktopSidebarActiveItemTarget(
            state = state,
            isGroupedByProject = true,
            collapsedGroupKeys = state.effectiveCollapsedProjectGroupKeys,
            pinnedCollapsed = state.effectivePinnedSectionCollapsed,
            pinnedList = pinnedList,
            waitingList = waitingList,
            projectGroups = projectGroups,
            flatTimeList = flatTimeList,
            archivedList = archivedList,
            archivedGroups = archivedGroups,
        )
        assertNotNull(target)
        assertEquals(hostScopedKey("hub-local", "lework_version"), target.key)

        // Expected LazyColumn layout before `lework_version`:
        // 0: hdr_pinned, 1: sp_pinned,
        // then every preceding group header (+ sessions for expanded groups before lework),
        // then grp_lework itself.
        var expectedLazyIndex = 2 // hdr_pinned + sp_pinned
        for (group in projectGroups) {
            expectedLazyIndex++ // grp_${group.key}
            if (group.displayName == "lework") break
            if (group.key !in collapsedKeys) {
                expectedLazyIndex += group.sessions.size
            }
        }
        assertEquals(expectedLazyIndex, target.lazyIndex)
        assertTrue(
            target.lazyIndex > visibleSessionIdx,
            "LazyColumn index (${target.lazyIndex}) must include headers/spacers beyond session index ($visibleSessionIdx)",
        )

        // When active session is inside a collapsed group, target should be null (do not scroll to a bogus index)
        val leworkKey = projectGroups.first { it.displayName == "lework" }.key
        val collapsedActiveTarget = resolveDesktopSidebarActiveItemTarget(
            state = state.copy(collapsedProjectGroupKeys = collapsedKeys + leworkKey),
            isGroupedByProject = true,
            collapsedGroupKeys = collapsedKeys + leworkKey,
            pinnedCollapsed = true,
            pinnedList = pinnedList,
            waitingList = waitingList,
            projectGroups = projectGroups,
            flatTimeList = flatTimeList,
            archivedList = archivedList,
            archivedGroups = archivedGroups,
        )
        assertNull(collapsedActiveTarget)

        // When active session is in expanded pinned section, key is pin_* and index is right after hdr_pinned (1)
        val pinnedState = state.copy(
            activeSessionId = "pin_2",
            pinnedSectionCollapsed = false,
        )
        val pinnedTarget = resolveDesktopSidebarActiveItemTarget(
            state = pinnedState,
            isGroupedByProject = true,
            collapsedGroupKeys = pinnedState.effectiveCollapsedProjectGroupKeys,
            pinnedCollapsed = pinnedState.effectivePinnedSectionCollapsed,
            pinnedList = pinnedState.unifiedPinnedSidebarSessions(),
            waitingList = waitingList,
            projectGroups = projectGroups,
            flatTimeList = flatTimeList,
            archivedList = archivedList,
            archivedGroups = archivedGroups,
        )
        assertNotNull(pinnedTarget)
        assertEquals("pin_${hostScopedKey("hub-local", "pin_2")}", pinnedTarget.key)
        assertEquals(2, pinnedTarget.lazyIndex) // 0: hdr_pinned, 1: pin_1, 2: pin_2

        // Flat time mode adds hdr_history before flatTimeList items
        val timeState = state.copy(sidebarGroupingMode = SidebarGroupingMode.TIME)
        val timeFlat = timeState.unifiedFlatTimeSidebarSessions(excludePinned = true, excludeFloatingWaiting = true)
        val flatTarget = resolveDesktopSidebarActiveItemTarget(
            state = timeState,
            isGroupedByProject = false,
            collapsedGroupKeys = emptySet(),
            pinnedCollapsed = true,
            pinnedList = pinnedList,
            waitingList = waitingList,
            projectGroups = projectGroups,
            flatTimeList = timeFlat,
            archivedList = archivedList,
            archivedGroups = archivedGroups,
        )
        assertNotNull(flatTarget)
        val flatPos = timeFlat.indexOfFirst { it.session.id == "lework_version" }
        assertEquals(2 + 1 + flatPos, flatTarget.lazyIndex) // hdr_pinned + sp_pinned + hdr_history + flatPos
    }

    @Test
    fun initialMountWithVisibleActiveSessionDoesNotJumpToSessionIndex() =
        runDesktopComposeUiTest(width = 360, height = 980) {
            val hub = HubInfo(id = "hub-local", name = "letra-mbp", role = HubRole.MASTER, platform = PlatformType.DARWIN, version = "0.9.23")
            val transport = buildTransportWithRealisticGroups()
            val baseState = ConsoleUiState(
                hub = hub,
                sessions = transport.sessions.toList(),
                pinnedSessionIds = listOf("pin_1", "pin_2", "pin_3"),
                pinnedSectionCollapsed = true,
                sidebarGroupingMode = SidebarGroupingMode.PROJECT,
                activeSessionId = "lework_version",
            )
            val groups = baseState.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
            val collapsedKeys = groups
                .filter { it.displayName != "letra" && it.displayName != "lework" }
                .map { it.key }
                .toSet()
            val uiState = baseState.copy(collapsedProjectGroupKeys = collapsedKeys)
            val listState = LazyListState()

            setContent {
                Box(modifier = Modifier.width(300.dp).fillMaxHeight()) {
                    DesktopSidebar(
                        state = uiState,
                        listState = listState,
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
            waitForIdle()

            // Before the fix, LaunchedEffect saw empty visibleItemsInfo on first mount and called
            // scrollToItem(activeSessionIndex = 5), jumping LazyColumn from index 0 (`已置顶`) to item 5 (`gecko_ex_app`).
            assertEquals(
                0,
                listState.firstVisibleItemIndex,
                "Initial mount with an already-visible active session must stay at index 0 instead of jumping",
            )
            onNodeWithTag("drawer_hdr_pinned").assertIsDisplayed()
            onNodeWithTag("session_row_lework_version").assertIsDisplayed()
        }

    @Test
    fun reopeningCollapsedSidebarDoesNotJumpWhenActiveSessionIsAlreadyVisible() =
        runDesktopComposeUiTest(width = 1360, height = 980) {
            val transport = buildTransportWithRealisticGroups()
            lateinit var store: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val created = remember { ConsoleStore(scope, transport) }
                store = created
                CompositionLocalProvider(LocalWindowChromeLeadingInset provides 68.dp) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            runOnIdle {
                store.togglePinSession("pin_1")
                store.togglePinSession("pin_2")
                store.togglePinSession("pin_3")
                store.togglePinnedSectionCollapsed()
                val groups = store.state.value.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
                for (group in groups) {
                    if (group.displayName != "letra" && group.displayName != "lework") {
                        store.toggleProjectGroupCollapsed(group.key)
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("desktop_sidebar_session_list").performScrollToIndex(0)
            waitForIdle()
            // Select `lework_version`, which is already visible lower down in the same 980dp viewport
            runOnIdle {
                store.selectSession("lework_version")
            }
            waitForIdle()

            // Initial state: top pinned header and active lework_version are both visible without any bogus scroll jump
            val pinnedBefore = onNodeWithTag("drawer_hdr_pinned")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            onNodeWithTag("session_row_lework_version").assertIsDisplayed()

            // Collapse sidebar via `[|]`
            onNodeWithTag("drawer_btn_collapse_sidebar").performClick()
            waitForIdle()
            onAllNodesWithTag("desktop_permanent_sidebar").assertCountEquals(0)

            // Re-open sidebar via `[|]` -> must stay at exact same scroll position (zero jump to gecko_ex_app!)
            onNodeWithTag("desktop_btn_expand_sidebar").performClick()
            waitForIdle()
            onNodeWithTag("desktop_permanent_sidebar").assertIsDisplayed()
            val pinnedAfterFirstReopen = onNodeWithTag("drawer_hdr_pinned")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            onNodeWithTag("session_row_lework_version").assertIsDisplayed()
            assertEquals(
                pinnedBefore.top,
                pinnedAfterFirstReopen.top,
                1.0f,
                "Reopening sidebar must not jump or shift the sidebar list vertically",
            )

            // Repeat collapse & re-open a second time to verify stability
            onNodeWithTag("drawer_btn_collapse_sidebar").performClick()
            waitForIdle()
            onNodeWithTag("desktop_btn_expand_sidebar").performClick()
            waitForIdle()
            val pinnedAfterSecondReopen = onNodeWithTag("drawer_hdr_pinned")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            assertEquals(
                pinnedBefore.top,
                pinnedAfterSecondReopen.top,
                1.0f,
                "Repeated sidebar toggles must preserve exact scroll position",
            )
        }

    @Test
    fun expandingCollapsedGroupAboveActiveSessionDoesNotYankSidebarScroll() =
        runDesktopComposeUiTest(width = 1360, height = 820) {
            val transport = buildTransportWithRealisticGroups()
            lateinit var store: ConsoleStore
            var geckoGroupKey = ""
            setContent {
                val scope = rememberCoroutineScope()
                val created = remember { ConsoleStore(scope, transport) }
                store = created
                CompositionLocalProvider(LocalWindowChromeLeadingInset provides 68.dp) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            runOnIdle {
                store.togglePinSession("pin_1")
                store.togglePinnedSectionCollapsed()
                val groups = store.state.value.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
                for (group in groups) {
                    if (group.displayName == "gecko") {
                        geckoGroupKey = group.key
                    }
                    if (group.displayName != "letra" && group.displayName != "lework") {
                        store.toggleProjectGroupCollapsed(group.key)
                    }
                }
                store.selectSession("lework_version")
            }
            waitForIdle()

            assertTrue(geckoGroupKey.isNotBlank())
            val geckoHeaderBefore = onNodeWithTag("project_group_header_$geckoGroupKey")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot

            // Click collapsed `gecko` header near top -> expands 9 sessions, pushing `lework_version` below viewport.
            // Sidebar must NOT yank scroll away from `gecko` back down to `lework_version`.
            onNodeWithTag("project_group_header_$geckoGroupKey").performClick()
            waitForIdle()

            val geckoHeaderAfter = onNodeWithTag("project_group_header_$geckoGroupKey")
                .assertIsDisplayed()
                .fetchSemanticsNode().boundsInRoot
            onNodeWithTag("session_row_gecko_1").assertIsDisplayed()
            assertEquals(
                geckoHeaderBefore.top,
                geckoHeaderAfter.top,
                1.0f,
                "Expanding a collapsed group must keep that group anchored under the pointer instead of jumping back to the active session",
            )
        }

    @Test
    fun reopeningCollapsedSidebarPreservesManualScrollOffset() =
        runDesktopComposeUiTest(width = 360, height = 540) {
            val hub = HubInfo(id = "hub-local", name = "letra-mbp", role = HubRole.MASTER, platform = PlatformType.DARWIN, version = "0.9.23")
            val sessions = (1..25).map { i ->
                makeSession(
                    id = "s_$i",
                    cwd = "/work/proj_$i",
                    title = "独立会话 $i",
                    updatedAt = 1_700_000_000_000L - i * 1_000L,
                )
            }
            val uiState = ConsoleUiState(
                hub = hub,
                sessions = sessions,
                sidebarGroupingMode = SidebarGroupingMode.TIME,
                activeSessionId = "s_1",
            )
            val hoistedListState = LazyListState()
            val hoistedSyncState = DesktopSidebarScrollSyncState()
            var showSidebar by mutableStateOf(true)

            setContent {
                if (showSidebar) {
                    Box(modifier = Modifier.width(300.dp).fillMaxHeight()) {
                        DesktopSidebar(
                            state = uiState,
                            listState = hoistedListState,
                            scrollSyncState = hoistedSyncState,
                            onNewSession = {},
                            onOpenUsage = {},
                            onOpenSettings = {},
                            onCollapseSidebar = { showSidebar = false },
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
            waitForIdle()

            runOnIdle {
                hoistedListState.requestScrollToItem(index = 7, scrollOffset = 18)
            }
            waitForIdle()
            assertEquals(7, hoistedListState.firstVisibleItemIndex)
            assertEquals(18, hoistedListState.firstVisibleItemScrollOffset)

            // Collapse and re-open sidebar
            runOnIdle { showSidebar = false }
            waitForIdle()
            runOnIdle { showSidebar = true }
            waitForIdle()

            assertEquals(
                7,
                hoistedListState.firstVisibleItemIndex,
                "Manual scroll index must survive sidebar collapse & expand",
            )
            assertEquals(
                18,
                hoistedListState.firstVisibleItemScrollOffset,
                "Manual scroll pixel offset must survive sidebar collapse & expand",
            )
        }

    @Test
    fun switchingToOffscreenSessionAfterManyCollapsedGroupsScrollsExactRowIntoView() =
        runDesktopComposeUiTest(width = 360, height = 420) {
            val hub = HubInfo(id = "hub-local", name = "letra-mbp", role = HubRole.MASTER, platform = PlatformType.DARWIN, version = "0.9.23")
            val sessions = buildList {
                // 12 separate collapsed project groups before target project `zzz_target`
                for (g in 1..12) {
                    val prefix = g.toString().padStart(2, '0')
                    add(
                        makeSession(
                            id = "g_${prefix}_1",
                            cwd = "/work/group_$prefix",
                            title = "分组 $prefix 会话",
                            updatedAt = 1_700_000_500_000L - g * 1_000L,
                        ),
                    )
                }
                for (i in 1..6) {
                    add(
                        makeSession(
                            id = "target_$i",
                            cwd = "/work/zzz_target",
                            title = "目标会话 $i",
                            updatedAt = 1_700_000_400_000L - i * 1_000L,
                        ),
                    )
                }
            }
            val initialState = ConsoleUiState(
                hub = hub,
                sessions = sessions,
                sidebarGroupingMode = SidebarGroupingMode.PROJECT,
                activeSessionId = "target_1",
            )
            val allGroups = initialState.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
            val collapsedKeys = allGroups
                .filter { it.displayName != "zzz_target" }
                .map { it.key }
                .toSet()

            val hoistedListState = LazyListState()
            val hoistedSyncState = DesktopSidebarScrollSyncState()
            var uiState by mutableStateOf(
                initialState.copy(
                    collapsedProjectGroupKeys = collapsedKeys,
                    activeSessionId = null,
                ),
            )

            setContent {
                Box(modifier = Modifier.width(300.dp).fillMaxHeight()) {
                    DesktopSidebar(
                        state = uiState,
                        listState = hoistedListState,
                        scrollSyncState = hoistedSyncState,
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
            waitForIdle()

            // Start at top (index 0): target_6 is far below the 420dp viewport behind 12 collapsed group headers
            assertEquals(0, hoistedListState.firstVisibleItemIndex)
            onAllNodesWithTag("session_row_target_6").assertCountEquals(0)

            // Switch active session programmatically (like `⌥↓` / `⌘[` / Global Search)
            runOnIdle {
                uiState = uiState.copy(activeSessionId = "target_6")
            }
            waitForIdle()

            // Exact LazyColumn index brings `target_6` directly into view (previously scrollToItem(5) missed it completely!)
            onNodeWithTag("session_row_target_6").assertIsDisplayed()
        }
}
