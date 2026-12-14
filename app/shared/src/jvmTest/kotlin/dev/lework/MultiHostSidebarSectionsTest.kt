package dev.lework

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.Workspace
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.hostScopedKey
import dev.lework.store.hostSectionCollapseKey
import dev.lework.store.multiHostProjectGroupKey
import dev.lework.ui.Everforest
import dev.lework.ui.TasksSidebarContent
import dev.lework.ui.desktop.DesktopSidebar
import dev.lework.ui.desktop.resolveDesktopSidebarActiveItemTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MultiHostSidebarSectionsTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private val localHub = HubInfo("hub_bytedance", "bytedance-macbook", HubRole.MASTER, PlatformType.DARWIN, "0.11.2")
    private val devboxHub = HubInfo("hub_devbox", "devbox-cn", HubRole.MASTER, PlatformType.LINUX, "0.11.2")
    private val leviHub = HubInfo("hub_levi", "Levi", HubRole.MASTER, PlatformType.DARWIN, "0.11.2")

    private fun testEngines(): List<EngineInfo> = listOf(
        EngineInfo(
            id = "claude",
            displayName = "Claude Code",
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

    private fun threeHostState(
        activeHostId: String = localHub.id,
        activeSessionId: String? = null,
        collapsedKeys: Set<String> = emptySet(),
        unreadKeys: Set<String> = emptySet(),
        drawerShowArchived: Boolean = false,
        drawerSearchQuery: String = "",
        drawerOnlyRunning: Boolean = false,
        sidebarHostFilterId: String? = null,
    ): ConsoleUiState {
        val localSessions = listOf(
            session("s_bd_gecko", "BD Gecko 任务", "/work/gecko", 9_000L, state = SessionState.RUNNING),
            session("s_bd_lework", "BD Lework 任务", "/work/lework", 8_000L),
            session("s_bd_arch", "BD 归档", "/work/gecko", 2_000L, archived = true),
        )
        val devboxSessions = listOf(
            session("s_dev_gecko", "Devbox Gecko 任务", "/home/dev/gecko", 9_500L, state = SessionState.RUNNING),
            session("s_dev_mono", "Devbox Mono 任务", "/home/dev/mono", 7_000L),
        )
        val leviSessions = listOf(
            session("s_levi_lework", "Levi Lework 任务", "/Users/levi/lework", 8_500L),
            session("s_levi_arch", "Levi 归档", "/Users/levi/lework", 3_000L, archived = true),
        )
        return ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = when (activeHostId) {
                devboxHub.id -> devboxHub
                leviHub.id -> leviHub
                else -> localHub
            },
            activeHostId = activeHostId,
            activeSessionHostId = activeHostId,
            activeSessionId = activeSessionId,
            discoveredBaseUrl = when (activeHostId) {
                devboxHub.id -> "https://100.88.0.3:64450"
                leviHub.id -> "https://100.88.0.2:64450"
                else -> "https://127.0.0.1:64450"
            },
            engines = testEngines(),
            pairedHosts = listOf(
                PairedHost(hubId = localHub.id, name = localHub.name),
                PairedHost(hubId = devboxHub.id, name = devboxHub.name),
                PairedHost(hubId = leviHub.id, name = leviHub.name),
            ),
            sessions = when (activeHostId) {
                devboxHub.id -> devboxSessions
                leviHub.id -> leviSessions
                else -> localSessions
            },
            connectedHosts = mapOf(
                leviHub.id to HostConnectionState(
                    hubId = leviHub.id,
                    hub = leviHub,
                    displayName = "Levi",
                    baseUrl = "https://100.88.0.2:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = testEngines(),
                    sessions = leviSessions,
                ),
                devboxHub.id to HostConnectionState(
                    hubId = devboxHub.id,
                    hub = devboxHub,
                    displayName = "devbox-cn",
                    baseUrl = "https://100.88.0.3:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = testEngines(),
                    sessions = devboxSessions,
                ),
                localHub.id to HostConnectionState(
                    hubId = localHub.id,
                    hub = localHub,
                    displayName = "bytedance-macbook",
                    baseUrl = "https://127.0.0.1:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = testEngines(),
                    sessions = localSessions,
                ),
            ),
            sidebarGroupingMode = SidebarGroupingMode.PROJECT,
            collapsedProjectGroupKeys = collapsedKeys,
            unreadSessionKeys = unreadKeys,
            drawerShowArchived = drawerShowArchived,
            drawerSearchQuery = drawerSearchQuery,
            drawerOnlyRunning = drawerOnlyRunning,
            sidebarHostFilterId = sidebarHostFilterId,
        )
    }

    @Test
    fun hostSectionsIsolateSameNameProjectsWithStableLocalFirstOrdering() {
        val stateLocalActive = threeHostState(activeHostId = localHub.id)
        val sectionsWhenLocalActive = stateLocalActive.sidebarHostSections()
        assertEquals(
            listOf(localHub.id, devboxHub.id, leviHub.id),
            sectionsWhenLocalActive.map { it.hostId },
            "Local host must come first, followed by remote hosts alphabetically",
        )
        assertTrue(sectionsWhenLocalActive[0].isLocalHost)
        assertFalse(sectionsWhenLocalActive[1].isLocalHost)
        assertFalse(sectionsWhenLocalActive[2].isLocalHost)
        assertEquals(listOf("gecko", "lework"), sectionsWhenLocalActive[0].projectGroups.map { it.displayName })
        assertEquals(listOf("gecko", "mono"), sectionsWhenLocalActive[1].projectGroups.map { it.displayName })
        assertEquals(listOf("lework"), sectionsWhenLocalActive[2].projectGroups.map { it.displayName })

        // Switching activeHostId to Levi must NOT jump Levi to the top!
        val stateLeviActive = threeHostState(activeHostId = leviHub.id)
        val sectionsWhenLeviActive = stateLeviActive.sidebarHostSections()
        assertEquals(
            sectionsWhenLocalActive.map { it.hostId },
            sectionsWhenLeviActive.map { it.hostId },
            "Host section order must stay stable when switching active host",
        )

        // Archived sections only include hosts that have archived sessions (devbox-cn has 0 -> omitted)
        val archivedSections = stateLocalActive.archivedHostSections
        assertEquals(listOf(localHub.id, leviHub.id), archivedSections.map { it.hostId })
    }

    @Test
    fun visibleSidebarSessionsAndScrollTargetRespectHostHeadersAndCollapsedHostSections() {
        val collapsedLeviKey = hostSectionCollapseKey(leviHub.id)
        val collapsedBdGecko = multiHostProjectGroupKey(localHub.id, "/work/gecko")
        val state = threeHostState(
            activeHostId = devboxHub.id,
            activeSessionId = "s_dev_mono",
            collapsedKeys = setOf(collapsedLeviKey, collapsedBdGecko),
        )

        // Levi is collapsed, BD gecko is collapsed -> visible order is strictly BD lework -> Devbox gecko -> Devbox mono
        assertEquals(
            listOf("s_bd_lework", "s_dev_gecko", "s_dev_mono"),
            state.unifiedVisibleSidebarSessions.map { it.session.id },
        )

        // Exact LazyColumn index for `s_dev_mono`:
        // 0: host_hub_bytedance
        // 1: grp_hub_bytedance::/work/gecko (collapsed)
        // 2: grp_hub_bytedance::/work/lework
        // 3: s_bd_lework
        // 4: host_hub_devbox
        // 5: grp_hub_devbox::/home/dev/gecko
        // 6: s_dev_gecko
        // 7: grp_hub_devbox::/home/dev/mono
        // 8: s_dev_mono
        val sections = state.sidebarHostSections()
        val target = resolveDesktopSidebarActiveItemTarget(
            state = state,
            isGroupedByProject = true,
            collapsedGroupKeys = state.effectiveCollapsedProjectGroupKeys,
            pinnedCollapsed = state.effectivePinnedSectionCollapsed,
            pinnedList = state.unifiedPinnedSidebarSessions(),
            waitingList = state.unifiedFloatingWaitingSessions(excludePinned = true),
            projectGroups = sections.flatMap { it.projectGroups },
            flatTimeList = emptyList(),
            archivedList = emptyList(),
            archivedGroups = emptyList(),
            useHostSections = true,
            hostSections = sections,
            archivedHostSections = emptyList(),
        )
        assertNotNull(target)
        assertEquals(hostScopedKey(devboxHub.id, "s_dev_mono"), target.key)
        assertEquals(8, target.lazyIndex)

        // Active session inside a collapsed host section returns null (no bogus scroll jump)
        val hiddenTarget = resolveDesktopSidebarActiveItemTarget(
            state = state.copy(activeHostId = leviHub.id, activeSessionHostId = leviHub.id, activeSessionId = "s_levi_lework"),
            isGroupedByProject = true,
            collapsedGroupKeys = state.effectiveCollapsedProjectGroupKeys,
            pinnedCollapsed = state.effectivePinnedSectionCollapsed,
            pinnedList = emptyList(),
            waitingList = emptyList(),
            projectGroups = sections.flatMap { it.projectGroups },
            flatTimeList = emptyList(),
            archivedList = emptyList(),
            archivedGroups = emptyList(),
            useHostSections = true,
            hostSections = sections,
            archivedHostSections = emptyList(),
        )
        assertNull(hiddenTarget)

        // Search auto-expands collapsed host sections & project groups
        val searching = state.copy(drawerSearchQuery = "Levi")
        assertEquals(listOf("s_levi_lework"), searching.unifiedVisibleSidebarSessions.map { it.session.id })
    }

    @Test
    fun storeCollapseAllPreservesHostSectionsAndSelectSessionAutoExpandsCollapsedHost() = runTest {
        val macSess = session("s_mac", "Mac 会话", "/work/lework", 3_000L)
        val devSess = session("s_dev", "Dev 会话", "/home/dev/lework", 4_000L)

        val macTransport = FakeHubTransport().apply {
            customHubId = localHub.id
            customHubName = localHub.name
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList.clear()
            workspacesList.add(Workspace("ws_mac", "/work/lework", "lework", pinned = true))
            sessions.add(macSess)
        }
        val devTransport = FakeHubTransport().apply {
            customHubId = devboxHub.id
            customHubName = devboxHub.name
            customHubPlatform = PlatformType.LINUX
            customBaseUrl = "https://100.88.0.3:64450"
            workspacesList.clear()
            workspacesList.add(Workspace("ws_dev", "/home/dev/lework", "lework", pinned = true))
            sessions.add(devSess)
        }

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost(devboxHub.id, "https://100.88.0.3:64450", "tok_dev")
            runCurrent()

            val devHostCollapseKey = hostSectionCollapseKey(devboxHub.id)
            // Collapse Devbox host section
            store.toggleProjectGroupCollapsed(devHostCollapseKey)
            assertTrue(devHostCollapseKey in store.state.value.collapsedProjectGroupKeys)

            // Collapse all projects -> keeps expanded local host open (only its project folds) and keeps Devbox collapsed
            store.setAllProjectGroupsCollapsed(true)
            assertTrue(devHostCollapseKey in store.state.value.collapsedProjectGroupKeys)
            assertFalse(hostSectionCollapseKey(localHub.id) in store.state.value.collapsedProjectGroupKeys)
            assertTrue(multiHostProjectGroupKey(localHub.id, "/work/lework") in store.state.value.collapsedProjectGroupKeys)

            // Selecting a session inside collapsed Devbox auto-expands BOTH the Devbox host section and its project group,
            // while keeping host section display order completely stable!
            val hostOrderBeforeSelect = store.state.value.sidebarHostSections().map { it.hostId }
            store.selectSession(devSess.id, hostId = devboxHub.id)
            runCurrent()
            assertEquals(devboxHub.id, store.state.value.effectiveActiveHostId)
            assertEquals(hostOrderBeforeSelect, store.state.value.sidebarHostSections().map { it.hostId })
            assertFalse(devHostCollapseKey in store.state.value.collapsedProjectGroupKeys)
            assertFalse(multiHostProjectGroupKey(devboxHub.id, "/home/dev/lework") in store.state.value.collapsedProjectGroupKeys)

            // Expand all clears remaining collapsed project groups
            store.setAllProjectGroupsCollapsed(false)
            assertTrue(store.state.value.collapsedProjectGroupKeys.isEmpty())
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun desktopSidebarRendersIsolatedHostBlocksWithCollapseBadgesAndHoverQuickFilter() = runComposeUiTest {
        val initial = threeHostState(
            unreadKeys = setOf(hostScopedKey(leviHub.id, "s_levi_lework")),
        )
        val sections = initial.sidebarHostSections()
        val bdGeckoKey = sections[0].projectGroups.first { it.displayName == "gecko" }.key
        val devGeckoKey = sections[1].projectGroups.first { it.displayName == "gecko" }.key
        val leviLeworkKey = sections[2].projectGroups.first { it.displayName == "lework" }.key

        var filteredHostId: String? = "__unset__"

        setContent {
            var uiState by remember { mutableStateOf(initial) }
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .size(width = 280.dp, height = 840.dp)
                        .background(Everforest.BgDim),
                ) {
                    DesktopSidebar(
                        state = uiState,
                        onNewSession = {},
                        onOpenUsage = {},
                        onOpenSettings = {},
                        onCollapseSidebar = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onSwitchHost = {},
                        onSelectHostFilter = { next ->
                            filteredHostId = next
                            uiState = uiState.copy(sidebarHostFilterId = next)
                        },
                        onPairAnotherHost = {},
                        onSearchQueryChange = {},
                        onToggleArchivedView = {},
                        onToggleProjectGroupCollapsed = { key ->
                            val next = if (key in uiState.collapsedProjectGroupKeys) {
                                uiState.collapsedProjectGroupKeys - key
                            } else {
                                uiState.collapsedProjectGroupKeys + key
                            }
                            uiState = uiState.copy(collapsedProjectGroupKeys = next)
                        },
                        onTogglePinSession = {},
                        onRequestRenameSession = {},
                        onToggleArchiveSession = { _, _ -> },
                    )
                }
            }
        }

        waitForIdle()

        // All 3 host headers exist in strict vertical block order without redundant per-project host pills
        val bdHostBounds = onNodeWithTag("host_section_header_${localHub.id}").assertIsDisplayed().getUnclippedBoundsInRoot()
        val bdGeckoBounds = onNodeWithTag("project_group_header_$bdGeckoKey").assertIsDisplayed().getUnclippedBoundsInRoot()
        val devHostBounds = onNodeWithTag("host_section_header_${devboxHub.id}").assertIsDisplayed().getUnclippedBoundsInRoot()
        val devGeckoBounds = onNodeWithTag("project_group_header_$devGeckoKey").assertIsDisplayed().getUnclippedBoundsInRoot()
        val leviHostBounds = onNodeWithTag("host_section_header_${leviHub.id}").assertIsDisplayed().getUnclippedBoundsInRoot()
        val leviLeworkBounds = onNodeWithTag("project_group_header_$leviLeworkKey").assertIsDisplayed().getUnclippedBoundsInRoot()

        assertTrue(bdHostBounds.top < bdGeckoBounds.top, "BD gecko must appear under BD host header")
        assertTrue(bdGeckoBounds.bottom < devHostBounds.top, "Devbox host block must start below BD projects")
        assertTrue(devHostBounds.top < devGeckoBounds.top, "Devbox gecko must appear under Devbox host header")
        assertTrue(devGeckoBounds.bottom < leviHostBounds.top, "Levi host block must start below Devbox projects")
        assertTrue(leviHostBounds.top < leviLeworkBounds.top, "Levi lework must appear under Levi host header")

        // No redundant per-project host badges
        onAllNodesWithTag("project_group_host_badge_$bdGeckoKey", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_$devGeckoKey", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_$leviLeworkKey", useUnmergedTree = true).assertCountEquals(0)

        // Expanded Levi host header does not duplicate unread badge (shown on its project row)
        onAllNodesWithTag("host_section_unread_${leviHub.id}", useUnmergedTree = true).assertCountEquals(0)

        // Collapsing Levi hides its projects/sessions and surfaces its unread badge on the host header
        onNodeWithTag("host_section_header_${leviHub.id}").performClick()
        waitForIdle()
        onAllNodesWithTag("project_group_header_$leviLeworkKey").assertCountEquals(0)
        onAllNodesWithTag("session_row_s_levi_lework").assertCountEquals(0)
        onNodeWithTag("host_section_unread_${leviHub.id}", useUnmergedTree = true).assertExists()

        // Hovering Devbox host header reveals "仅看" quick filter without shifting header height
        onNodeWithTag("host_section_header_${devboxHub.id}").performMouseInput { enter(center) }
        waitForIdle()
        val hoveredDevHostBounds = onNodeWithTag("host_section_header_${devboxHub.id}").getUnclippedBoundsInRoot()
        assertTrue(
            abs(devHostBounds.height.value - hoveredDevHostBounds.height.value) <= 1f,
            "Hovering host header must not shift row height",
        )
        onNodeWithTag("host_section_filter_${devboxHub.id}").assertIsDisplayed().performClick()
        waitForIdle()

        assertEquals(devboxHub.id, filteredHostId)
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("devbox-cn", substring = true)
        onAllNodesWithTag("host_section_header_${devboxHub.id}").assertCountEquals(0)
        onAllNodesWithTag("session_row_s_bd_gecko").assertCountEquals(0)
        onNodeWithTag("session_row_s_dev_gecko").assertExists()
    }

    @Test
    fun mobileDrawerCollapsesAndExpandsHostSectionCleanly() = runDesktopComposeUiTest(width = 390, height = 960) {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val initial = threeHostState()
        val leviLeworkKey = initial.sidebarHostSections()
            .first { it.hostId == leviHub.id }
            .projectGroups.first().key

        setContent {
            var uiState by remember { mutableStateOf(initial) }
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .size(width = 320.dp, height = 920.dp)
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
        }

        waitForIdle()
        onNodeWithTag("host_section_header_${localHub.id}").assertIsDisplayed()
        onNodeWithTag("host_section_header_${devboxHub.id}").assertIsDisplayed()
        onNodeWithTag("host_section_header_${leviHub.id}").assertIsDisplayed()
        onNodeWithTag("project_group_header_$leviLeworkKey").assertIsDisplayed()

        // Tap Levi host header -> collapses its block
        onNodeWithTag("host_section_header_${leviHub.id}").performClick()
        waitForIdle()
        onAllNodesWithTag("project_group_header_$leviLeworkKey").assertCountEquals(0)

        // Tap Levi host header again -> expands its block
        onNodeWithTag("host_section_header_${leviHub.id}").performClick()
        waitForIdle()
        onNodeWithTag("project_group_header_$leviLeworkKey").assertIsDisplayed()
    }
}
