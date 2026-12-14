package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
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
import dev.lework.ui.ClaudeStyleComposer
import dev.lework.ui.ConsoleApp
import dev.lework.ui.Everforest
import dev.lework.ui.TasksSidebarContent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MobileMultiHostDrawerTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = false
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private val macHub = HubInfo("hub_mac", "MacBook Pro", HubRole.MASTER, PlatformType.DARWIN, "0.9.23")
    private val devHub = HubInfo("hub_devbox", "Remote Devbox", HubRole.MASTER, PlatformType.LINUX, "0.9.23")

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

    private fun sessionMeta(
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

    private fun multiHostState(
        macSessions: List<SessionMeta>,
        devSessions: List<SessionMeta>,
        groupingMode: SidebarGroupingMode = SidebarGroupingMode.PROJECT,
        sidebarHostFilterId: String? = null,
        pinnedSessionIds: List<String> = emptyList(),
        drawerShowArchived: Boolean = false,
        activeSessionId: String? = null,
    ): ConsoleUiState = ConsoleUiState(
        hasEnteredWorkspace = true,
        connectionStatus = ConnectionStatus.CONNECTED,
        hub = macHub,
        activeHostId = macHub.id,
        activeSessionHostId = macHub.id,
        activeSessionId = activeSessionId,
        discoveredBaseUrl = "https://127.0.0.1:64450",
        engines = testEngines(),
        pairedHosts = listOf(
            PairedHost(hubId = macHub.id, name = macHub.name),
            PairedHost(hubId = devHub.id, name = devHub.name),
        ),
        sessions = macSessions,
        connectedHosts = mapOf(
            macHub.id to HostConnectionState(
                hubId = macHub.id,
                hub = macHub,
                displayName = "MacBook Pro",
                baseUrl = "https://127.0.0.1:64450",
                phase = HostConnectionPhase.CONNECTED,
                engines = testEngines(),
                sessions = macSessions,
            ),
            devHub.id to HostConnectionState(
                hubId = devHub.id,
                hub = devHub,
                displayName = "Remote Devbox",
                baseUrl = "https://100.88.1.9:64450",
                phase = HostConnectionPhase.CONNECTED,
                engines = testEngines(),
                sessions = devSessions,
            ),
        ),
        sidebarGroupingMode = groupingMode,
        sidebarHostFilterId = sidebarHostFilterId,
        pinnedSessionIds = pinnedSessionIds,
        drawerShowArchived = drawerShowArchived,
    )

    @Test
    fun mobileDrawerProjectGroupedMultiHostShowsHostBadgesAndRoutesCrossHostActions() = runComposeUiTest {
        val macSess = sessionMeta("s_mac", "Mac 本地任务", "/work/lework", updatedAt = 3_000L)
        val devSess = sessionMeta("s_dev", "Devbox 远端任务", "/work/lework", updatedAt = 4_000L)
        val devPinned = sessionMeta("s_dev_pin", "Devbox 置顶任务", "/work/api", updatedAt = 5_000L)
        val devWaiting = sessionMeta(
            id = "s_dev_wait",
            title = "Devbox 待审批任务",
            cwd = "/work/api",
            updatedAt = 6_000L,
            state = SessionState.WAITING_PERMISSION,
        )

        val initial = multiHostState(
            macSessions = listOf(macSess),
            devSessions = listOf(devSess, devPinned, devWaiting),
            groupingMode = SidebarGroupingMode.PROJECT,
            pinnedSessionIds = listOf(hostScopedKey(devHub.id, devPinned.id)),
        )
        val groups = initial.sidebarProjectGroups(excludePinned = true, excludeFloatingWaiting = true)
        val macGroup = groups.first { it.hostId == macHub.id }
        val devGroup = groups.first { it.hostId == devHub.id }

        var selectedSessionPair: Pair<String, String?>? = null
        var newSessionInWorkspacePair: Pair<String, String?>? = null
        var pinnedTogglePair: Pair<String, String?>? = null
        var renameRequestPair: Pair<String, String?>? = null
        var archiveToggleTriple: Triple<String, Boolean, String?>? = null

        setContent {
            var uiState by remember { mutableStateOf(initial) }
            MaterialTheme {
                Surface(color = Everforest.BgDim) {
                    Box(modifier = Modifier.size(width = 320.dp, height = 780.dp)) {
                        TasksSidebarContent(
                            state = uiState,
                            onNewSession = {},
                            onNewSessionInHostWorkspace = { path, hostId ->
                                newSessionInWorkspacePair = path to hostId
                            },
                            onOpenUsage = {},
                            onSelectFilter = {},
                            onSelectSession = {},
                            onSelectSessionOnHost = { sid, hostId ->
                                selectedSessionPair = sid to hostId
                            },
                            onRefresh = {},
                            onLogout = {},
                            onSelectHostFilter = { nextFilter ->
                                uiState = uiState.copy(sidebarHostFilterId = nextFilter)
                            },
                            onTogglePinSessionOnHost = { sid, hostId ->
                                pinnedTogglePair = sid to hostId
                            },
                            onRequestRenameSessionOnHost = { sess, hostId ->
                                renameRequestPair = sess.id to hostId
                            },
                            onToggleArchiveSessionOnHost = { sid, archived, hostId ->
                                archiveToggleTriple = Triple(sid, archived, hostId)
                            },
                        )
                    }
                }
            }
        }

        waitForIdle()
        // Header shows unified All Hosts + compact 2/2 online badge without redundant second-line active host subtitle
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("全部主机", substring = true)
        onNodeWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertTextContains("2/2", substring = true)
        onAllNodesWithText("台在线 · 当前", substring = true).assertCountEquals(0)

        // Pinned and waiting rows outside project groups display host name in subtitle
        onNodeWithTag("session_row_s_dev_pin")
            .assertTextContains("Remote Devbox", substring = true)
        onNodeWithTag("session_row_s_dev_wait")
            .assertTextContains("Remote Devbox", substring = true)

        // Both hosts are isolated into distinct Host Sections (and per-project redundant host pills are omitted)
        onNodeWithTag("host_section_header_${macHub.id}")
            .assertTextContains("MacBook Pro", substring = true)
        onNodeWithTag("host_section_header_${devHub.id}")
            .assertTextContains("Remote Devbox", substring = true)
        onNodeWithTag("project_group_header_${macGroup.key}").assertExists()
        onNodeWithTag("project_group_header_${devGroup.key}").assertExists()
        onAllNodesWithTag("project_group_host_badge_${macGroup.key}", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_${devGroup.key}", useUnmergedTree = true).assertCountEquals(0)

        // Clicking a remote session & project "+" routes with remote hostId
        onNodeWithTag("session_row_s_dev").performClick()
        waitForIdle()
        assertEquals("s_dev" to devHub.id, selectedSessionPair)

        onNodeWithTag("project_group_new_${devGroup.key}").performClick()
        waitForIdle()
        assertEquals("/work/lework" to devHub.id, newSessionInWorkspacePair)

        // Row overflow actions on remote host preserve hostId
        onNodeWithTag("session_more_s_dev").performClick()
        waitForIdle()
        onNodeWithTag("session_menu_pin_s_dev").performClick()
        waitForIdle()
        assertEquals("s_dev" to devHub.id, pinnedTogglePair)

        onNodeWithTag("session_more_s_dev").performClick()
        waitForIdle()
        onNodeWithText("重命名会话").performClick()
        waitForIdle()
        assertEquals("s_dev" to devHub.id, renameRequestPair)

        onNodeWithTag("session_more_s_dev").performClick()
        waitForIdle()
        onNodeWithText("归档会话").performClick()
        waitForIdle()
        assertEquals(Triple("s_dev", true, devHub.id), archiveToggleTriple)

        // Filter to a single host -> hides host section headers & redundant host filter chip, keeps compact 2/2 badge
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()
        onNodeWithTag("host_switcher_filter_all").assertExists()
        onNodeWithTag("host_switcher_item_${devHub.id}").performClick()
        waitForIdle()

        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("Remote Devbox", substring = true)
        onNodeWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertTextContains("2/2", substring = true)
        onAllNodesWithTag("drawer_active_host_filter_chip").assertCountEquals(0)
        onAllNodesWithText("台在线 · 当前", substring = true).assertCountEquals(0)
        onAllNodesWithTag("host_section_header_${macHub.id}").assertCountEquals(0)
        onAllNodesWithTag("host_section_header_${devHub.id}").assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_${devGroup.key}", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("session_row_s_mac").assertCountEquals(0)
        onNodeWithTag("session_row_s_dev").assertExists()

        // Re-open host switcher and select All Hosts to restore isolated host sections
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()
        onNodeWithTag("host_switcher_filter_all").performClick()
        waitForIdle()
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("全部主机", substring = true)
        onNodeWithTag("host_section_header_${macHub.id}").assertExists()
        onNodeWithTag("host_section_header_${devHub.id}").assertExists()
        onAllNodesWithTag("project_group_host_badge_${macGroup.key}", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_${devGroup.key}", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun mobileDrawerFlatTimeAndArchivedMultiHostShowHostNamesOnRowsAndGroups() = runComposeUiTest {
        val macSess = sessionMeta("s_mac_t", "Mac 时间流会话", "/work/lework", updatedAt = 3_000L)
        val devSess = sessionMeta("s_dev_t", "Devbox 时间流会话", "/work/lework", updatedAt = 4_000L)
        val devArch = sessionMeta("s_dev_arch", "Devbox 归档会话", "/work/lework", updatedAt = 2_000L, archived = true)

        val flatState = multiHostState(
            macSessions = listOf(macSess),
            devSessions = listOf(devSess, devArch),
            groupingMode = SidebarGroupingMode.TIME,
        )

        setContent {
            var uiState by remember { mutableStateOf(flatState) }
            MaterialTheme {
                Surface(color = Everforest.BgDim) {
                    Box(modifier = Modifier.size(width = 320.dp, height = 740.dp)) {
                        TasksSidebarContent(
                            state = uiState,
                            onNewSession = {},
                            onOpenUsage = {},
                            onSelectFilter = {},
                            onSelectSession = {},
                            onRefresh = {},
                            onLogout = {},
                            onToggleArchivedView = { archived ->
                                uiState = uiState.copy(drawerShowArchived = archived)
                            },
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithTag("session_row_s_mac_t")
            .assertTextContains("MacBook Pro", substring = true)
        onNodeWithTag("session_row_s_dev_t")
            .assertTextContains("Remote Devbox", substring = true)

        // Switch to archived flat list -> archived row also shows host name
        onNodeWithTag("drawer_tab_archived").performClick()
        waitForIdle()
        onNodeWithTag("session_row_s_dev_arch")
            .assertTextContains("Remote Devbox", substring = true)
    }

    @Test
    fun mobileDrawerSingleHostHidesMultiHostBadgesAndAllHostsHeader() = runComposeUiTest {
        val macSess = sessionMeta("s_only", "单主机任务", "/work/lework", updatedAt = 3_000L)
        val singleState = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHub,
            activeHostId = macHub.id,
            activeSessionHostId = macHub.id,
            engines = testEngines(),
            pairedHosts = listOf(PairedHost(hubId = macHub.id, name = macHub.name)),
            sessions = listOf(macSess),
            connectedHosts = mapOf(
                macHub.id to HostConnectionState(
                    hubId = macHub.id,
                    hub = macHub,
                    displayName = "MacBook Pro",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = testEngines(),
                    sessions = listOf(macSess),
                ),
            ),
            sidebarGroupingMode = SidebarGroupingMode.PROJECT,
        )
        val groupKey = singleState.sidebarProjectGroups().first().key

        setContent {
            MaterialTheme {
                Surface(color = Everforest.BgDim) {
                    Box(modifier = Modifier.size(width = 320.dp, height = 640.dp)) {
                        TasksSidebarContent(
                            state = singleState,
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
        }

        waitForIdle()
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("MacBook Pro", substring = true)
        onAllNodesWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertCountEquals(0)
        onAllNodesWithTag("project_group_host_badge_$groupKey", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun mobileMainScreenAndComposerSurfaceActiveHostBadgeAndDraftHostSwitcherInMultiHostMode() = runComposeUiTest {
        val macSess = sessionMeta("s_mac_open", "Mac 活跃对话", "/work/lework", updatedAt = 3_000L)
        val devSess = sessionMeta("s_dev_open", "Devbox 活跃对话", "/work/lework", updatedAt = 4_000L)
        val macTransport = FakeHubTransport().apply {
            customHubId = macHub.id
            customHubName = macHub.name
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            customEngines = testEngines()
            sessions.add(macSess)
        }
        val devTransport = FakeHubTransport().apply {
            customHubId = devHub.id
            customHubName = devHub.name
            customHubPlatform = PlatformType.LINUX
            customBaseUrl = "https://100.88.1.9:64450"
            customEngines = testEngines()
            sessions.add(devSess)
        }

        lateinit var store: ConsoleStore
        lateinit var uiScope: CoroutineScope
        setContent {
            val scope = rememberCoroutineScope()
            uiScope = scope
            val created = remember {
                ConsoleStore(scope = scope, rpc = macTransport, transportFactory = { devTransport })
            }
            store = created
            Box(modifier = Modifier.size(width = 390.dp, height = 844.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            uiScope.launch {
                store.connectAdditionalHost(devHub.id, "https://100.88.1.9:64450", "tok_dev")
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.isMultiHostActive }

        // On new draft screen: composer exposes target host switcher chip
        onAllNodesWithTag("composer_draft_host_chip").assertCountEquals(1)
        onNodeWithTag("composer_draft_host_chip").assertTextContains("MacBook Pro", substring = true)

        // Selecting a remote session shows Remote Devbox badge in the active session strip
        runOnIdle { store.selectSession(devSess.id, devHub.id) }
        waitForIdle()
        onNodeWithTag("topbar_active_host_badge", useUnmergedTree = true)
            .assertTextContains("Remote Devbox", substring = true)
        onAllNodesWithTag("composer_draft_host_chip").assertCountEquals(0)
    }

    @Test
    fun mobileComposerDraftHostChipSwitchesTargetHostOnSelection() = runComposeUiTest {
        val state = multiHostState(
            macSessions = emptyList(),
            devSessions = emptyList(),
            activeSessionId = null,
        )
        var pickedHostId: String? = null

        setContent {
            MaterialTheme {
                Surface(color = Everforest.Bg0, modifier = Modifier.size(width = 390.dp, height = 220.dp)) {
                    ClaudeStyleComposer(
                        state = state,
                        value = TextFieldValue(""),
                        onValueChange = {},
                        onOpenWorkspaceSheet = {},
                        onSwitchDraftTargetHost = { pickedHostId = it },
                        onSelectMode = {},
                        onCycleEffort = {},
                        onSend = {},
                        onCancel = {},
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("composer_draft_host_chip").performClick()
        waitForIdle()
        onNodeWithText("Remote Devbox").performClick()
        waitForIdle()
        assertEquals(devHub.id, pickedHostId)
    }

    @Test
    fun regenerateSessionTitleRoutesToNonActiveHostTransportAndUpdatesHostSessions() = runTest {
        val macSess = sessionMeta("s_mac_regen", "Mac 原标题", "/Users/dev/lework", updatedAt = 3_000L)
        val devSess = sessionMeta("s_dev_regen", "Devbox 原标题", "/home/dev/lework", updatedAt = 4_000L)

        val macTransport = FakeHubTransport().apply {
            customHubId = macHub.id
            customHubName = macHub.name
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList.clear()
            workspacesList.add(Workspace("ws_mac", "/Users/dev/lework", "lework", pinned = true))
            sessions.add(macSess)
        }
        val devTransport = FakeHubTransport().apply {
            customHubId = devHub.id
            customHubName = devHub.name
            customHubPlatform = PlatformType.LINUX
            customBaseUrl = "https://100.88.1.9:64450"
            workspacesList.clear()
            workspacesList.add(Workspace("ws_dev", "/home/dev/lework", "lework", pinned = true))
            sessions.add(devSess)
            regenerateTitleHandler = { "Devbox 远端新标题" }
        }

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = macTransport,
                transportFactory = { devTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()
            assertTrue(store.connectAdditionalHost(devHub.id, "https://100.88.1.9:64450", "tok_dev"))
            runCurrent()

            store.regenerateSessionTitle(devSess.id, hostId = devHub.id)
            runCurrent()

            assertEquals(emptyList(), macTransport.regeneratedTitleSessionIds)
            assertEquals(listOf(devSess.id), devTransport.regeneratedTitleSessionIds)
            assertEquals(
                "Devbox 远端新标题",
                store.state.value.connectedHosts[devHub.id]?.sessions?.first { it.id == devSess.id }?.title,
            )
            assertNull(store.state.value.promptErrorText)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun multiHostHeaderBadgeShowsPartialOnlineRatioWithoutRedundantSubtitleOrChip() = runComposeUiTest {
        val base = multiHostState(
            macSessions = listOf(sessionMeta("s_mac_1", "Mac 任务", "/work/lework", updatedAt = 3_000L)),
            devSessions = listOf(sessionMeta("s_dev_1", "Dev 任务", "/work/lework", updatedAt = 4_000L)),
            sidebarHostFilterId = macHub.id,
        )
        val partialOnlineState = base.copy(
            connectedHosts = base.connectedHosts.mapValues { (id, conn) ->
                if (id == devHub.id) conn.copy(phase = HostConnectionPhase.RECONNECTING) else conn
            },
        )

        setContent {
            MaterialTheme {
                Surface(color = Everforest.BgDim) {
                    Box(modifier = Modifier.size(width = 320.dp, height = 740.dp)) {
                        TasksSidebarContent(
                            state = partialOnlineState,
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
        }

        waitForIdle()
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("MacBook Pro", substring = true)
        onNodeWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertTextContains("1/2", substring = true)
        onAllNodesWithTag("drawer_active_host_filter_chip").assertCountEquals(0)
        onAllNodesWithText("台在线 · 当前", substring = true).assertCountEquals(0)
    }
}
