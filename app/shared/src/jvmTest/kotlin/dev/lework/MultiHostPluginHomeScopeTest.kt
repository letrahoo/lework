package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineModelSpec
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.GrantSpec
import dev.lework.protocol.HUB_PLUGINS_CAPABILITY
import dev.lework.protocol.HubBrand
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.HubStatusResult
import dev.lework.protocol.PlatformType
import dev.lework.protocol.PortalChannel
import dev.lework.protocol.PortalHealthState
import dev.lework.protocol.PortalItem
import dev.lework.protocol.QuickActionField
import dev.lework.protocol.QuickActionFieldKind
import dev.lework.protocol.QuickActionFieldOption
import dev.lework.protocol.QuickActionSpec
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.ViewerRole
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.sidebarPluginScope
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class MultiHostPluginHomeScopeTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private val leviHub = HubInfo("hub_mini", "Mac mini", HubRole.SLAVE, PlatformType.DARWIN, "0.12.1")
    private val laptopHub = HubInfo("hub_laptop", "MacBook Pro", HubRole.MASTER, PlatformType.DARWIN, "0.12.1")
    private val devboxHub = HubInfo("hub_devbox", "Devbox", HubRole.MASTER, PlatformType.LINUX, "0.12.1")

    private val leviEngine = EngineInfo(
        id = "levi",
        displayName = "Levi",
        kind = EngineKind.EMBEDDED,
        status = EngineStatus(installed = true, ready = true),
        capabilities = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = false,
            history = true,
            cancel = true,
            requiresWorkspace = false,
        ),
        models = listOf(EngineModelSpec(id = "gpt-5.4-mini", name = "GPT-5.4 Mini")),
        defaultModel = "gpt-5.4-mini",
        grantSpecs = listOf(
            GrantSpec(id = "sandbox", label = "Docker 沙盒"),
            GrantSpec(id = "health_sync", label = "同步训记", ownerOnly = true),
        ),
        isPlugin = true,
    )

    private val codingEngine = EngineInfo(
        id = "claude",
        displayName = "Claude Code",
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

    private val leviPortals = listOf(
        PortalItem(
            id = "monee",
            title = "Monee",
            subtitle = "家庭记账",
            url = "https://monee.example.test",
            channel = PortalChannel.CUSTOMTAB,
            health = PortalHealthState.ONLINE,
        ),
    )

    private val healthSyncAction = QuickActionSpec(
        id = "levi.health.sync",
        title = "同步训记",
        submitLabel = "开始同步",
        roles = listOf(ViewerRole.OWNER),
        fields = listOf(
            QuickActionField(
                id = "days",
                label = "训练回溯范围",
                kind = QuickActionFieldKind.SELECT,
                required = true,
                defaultValue = "14",
                options = listOf(QuickActionFieldOption(value = "14", label = "近 14 天")),
            ),
        ),
    )

    private val leviQuickActions = listOf(
        QuickActionSpec(
            id = "levi.thoughts.capture",
            title = "随手记",
            submitLabel = "记下",
            roles = listOf(ViewerRole.OWNER, ViewerRole.FAMILY_MEMBER),
            fields = listOf(
                QuickActionField(
                    id = "content",
                    label = "内容",
                    kind = QuickActionFieldKind.TEXTAREA,
                    required = true,
                ),
            ),
        ),
        healthSyncAction,
    )

    private class PluginHostTransport(
        private val base: FakeHubTransport,
        private val brand: HubBrand? = null,
        private val portals: List<PortalItem> = emptyList(),
        private val quickActions: List<QuickActionSpec> = emptyList(),
    ) : HubTransport by base {
        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val res = base.connectAndHello(wsUrl, token, platformName)
            val caps = if (brand != null || portals.isNotEmpty() || quickActions.isNotEmpty()) {
                (res.capabilities + HUB_PLUGINS_CAPABILITY).distinct()
            } else {
                res.capabilities
            }
            return res.copy(capabilities = caps, brand = brand, viewerRole = ViewerRole.OWNER)
        }

        override suspend fun fetchStatus(): HubStatusResult =
            base.fetchStatus().copy(
                brand = brand,
                viewerRole = ViewerRole.OWNER,
                portals = portals,
                quickActions = quickActions,
            )
    }

    private fun makeSession(
        id: String,
        engineId: String,
        cwd: String,
        title: String,
        updatedAt: Long,
        state: SessionState = SessionState.IDLE,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        title = title,
        state = state,
        createdAt = updatedAt - 100L,
        updatedAt = updatedAt,
        lastSeq = 1,
    )

    private fun leviTransport(sessions: List<SessionMeta>): HubTransport {
        val base = FakeHubTransport().apply {
            customHubId = leviHub.id
            customHubName = leviHub.name
            customHubPlatform = leviHub.platform
            customBaseUrl = "https://100.64.0.10:64450"
            customEngines = listOf(leviEngine, codingEngine)
            workspacesList.clear()
            this.sessions.addAll(sessions)
        }
        return PluginHostTransport(
            base = base,
            brand = HubBrand(title = "Levi"),
            portals = leviPortals,
            quickActions = leviQuickActions,
        )
    }

    private fun plainTransport(hub: HubInfo, baseUrl: String, sessions: List<SessionMeta>): FakeHubTransport =
        FakeHubTransport().apply {
            customHubId = hub.id
            customHubName = hub.name
            customHubPlatform = hub.platform
            customBaseUrl = baseUrl
            customEngines = listOf(codingEngine)
            this.sessions.addAll(sessions)
        }

    @Test
    fun desktopSidebarHidesLeviHomeWhenFilteredToPlainHostAndOpensForLeviHost() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        val leviSession = makeSession(
            id = "s_levi_wait",
            engineId = "levi",
            cwd = "",
            title = "整理周报",
            updatedAt = 3_000L,
            state = SessionState.WAITING_PERMISSION,
        )
        val laptopSession = makeSession(
            id = "s_laptop",
            engineId = "claude",
            cwd = "/work/app",
            title = "修复测试",
            updatedAt = 2_000L,
        )
        val miniRpc = leviTransport(listOf(leviSession))
        val laptopRpc = plainTransport(laptopHub, "https://127.0.0.1:64450", listOf(laptopSession))

        lateinit var store: ConsoleStore
        lateinit var uiScope: CoroutineScope
        setContent {
            val scope = rememberCoroutineScope()
            uiScope = scope
            val created = remember {
                ConsoleStore(scope = scope, rpc = miniRpc, transportFactory = { laptopRpc })
            }
            store = created
            Box(Modifier.size(1280.dp, 800.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            uiScope.launch {
                store.connectAdditionalHost(laptopHub.id, "https://127.0.0.1:64450", "tok_laptop")
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.isMultiHostActive }

        // Open a Levi session so sidebarHostFilter switches sidebar without replacing the active session.
        runOnIdle { store.selectSession(leviSession.id, leviHub.id) }
        waitForIdle()
        onNodeWithTag("plugin_home_button").assertIsDisplayed()
        onNodeWithTag("sidebar_quick_action_levi.thoughts.capture").assertExists()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertExists()
        onNodeWithTag("turn_grant_chip_health_sync").assertExists()

        // Filter sidebar to the non-Levi laptop: active session stays on Mac mini, Levi & health sync hide.
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()
        onNodeWithTag("host_switcher_item_${laptopHub.id}").performClick()
        waitForIdle()
        assertEquals(leviHub.id, store.state.value.effectiveActiveHostId)
        assertEquals(leviSession.id, store.state.value.activeSessionId)
        assertEquals(laptopHub.id, store.state.value.sidebarHostFilterId)
        onNodeWithTag("plugin_home_button").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.thoughts.capture").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()
        runOnIdle { store.setDrawerSearchQuery("训记") }
        waitForIdle()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()
        runOnIdle { store.setDrawerSearchQuery("") }
        waitForIdle()

        // Direct open request targeting a non-Levi host neither switches hosts nor opens Levi home.
        runOnIdle { store.showPluginHome(true, hostId = laptopHub.id) }
        waitForIdle()
        assertEquals(leviHub.id, store.state.value.effectiveActiveHostId)
        assertFalse(store.state.value.pluginPanel.homeOpen)
        onNodeWithTag("plugin_home").assertDoesNotExist()

        // Starting a new session from the filtered laptop sidebar switches to the laptop and drops health_sync grant.
        onNodeWithTag("drawer_btn_new_session").performClick()
        waitForIdle()
        assertEquals(laptopHub.id, store.state.value.effectiveActiveHostId)
        assertNull(store.state.value.activeSessionId)
        onNodeWithTag("turn_grant_chip_health_sync").assertDoesNotExist()
        onNodeWithTag("composer_turn_grant_bar").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()
        runOnIdle { store.openQuickAction(healthSyncAction) }
        waitForIdle()
        assertNull(store.state.value.activeQuickAction)

        // Switch active session to the laptop under All Hosts: Levi & health sync remain hidden.
        runOnIdle {
            store.selectSession(laptopSession.id, laptopHub.id)
            store.setSidebarHostFilter(null)
        }
        waitForIdle()
        assertEquals(laptopHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("plugin_home_button").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.thoughts.capture").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()
        onNodeWithTag("turn_grant_chip_health_sync").assertDoesNotExist()

        // Filter sidebar to Mac mini while laptop session stays active: Levi entry shows waiting badge & opens.
        runOnIdle { store.setSidebarHostFilter(leviHub.id) }
        waitForIdle()
        assertEquals(laptopHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("plugin_home_button")
            .assertIsDisplayed()
            .assertTextContains("1 待确认", substring = true)
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertExists()
        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()
        assertEquals(leviHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("plugin_home").assertIsDisplayed()
        onNodeWithTag("plugin_home_close").performClick()
        waitForIdle()

        // Clicking a quick action (同步训记) while filtered to Mac mini focuses Mac mini and opens the modal.
        runOnIdle {
            store.selectSession(laptopSession.id, laptopHub.id)
            store.setSidebarHostFilter(leviHub.id)
        }
        waitForIdle()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").performClick()
        waitForIdle()
        assertEquals(leviHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("quick_action_modal_levi.health.sync").assertIsDisplayed()
    }

    @Test
    fun mobileDrawerHidesLeviHomeAndPortalsOnPlainHostFilter() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val leviSession = makeSession("s_mini", "levi", "", "日常计划", 3_000L)
        val devSession = makeSession("s_dev", "claude", "/srv/app", "后端构建", 2_000L)
        val miniRpc = leviTransport(listOf(leviSession))
        val devRpc = plainTransport(devboxHub, "https://100.64.0.20:64450", listOf(devSession))

        lateinit var store: ConsoleStore
        lateinit var uiScope: CoroutineScope
        setContent {
            val scope = rememberCoroutineScope()
            uiScope = scope
            val created = remember {
                ConsoleStore(scope = scope, rpc = miniRpc, transportFactory = { devRpc })
            }
            store = created
            Box(Modifier.size(420.dp, 860.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            uiScope.launch {
                store.connectAdditionalHost(devboxHub.id, "https://100.64.0.20:64450", "tok_dev")
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.isMultiHostActive }
        runOnIdle { store.selectSession(leviSession.id, leviHub.id) }
        waitForIdle()

        onNodeWithTag("topbar_btn_menu").performClick()
        waitForIdle()
        onNodeWithTag("plugin_home_button").assertIsDisplayed()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertIsDisplayed()
        onNodeWithTag("sidebar_portal_header").assertIsDisplayed()

        // Filter mobile drawer to Devbox while Mac mini session remains open.
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()
        onNodeWithTag("host_switcher_item_${devboxHub.id}").performClick()
        waitForIdle()
        onNodeWithTag("plugin_home_button").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()
        onNodeWithTag("sidebar_portal_header").assertDoesNotExist()
        onNodeWithTag("sidebar_plugin_portal_section").assertDoesNotExist()

        // Tap New Session from the filtered Devbox drawer -> switches to Devbox and drops health_sync grant.
        onNodeWithTag("drawer_btn_new_session").performClick()
        waitForIdle()
        assertEquals(devboxHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("turn_grant_chip_health_sync").assertDoesNotExist()

        // Re-open drawer under All Hosts -> stays hidden.
        onNodeWithTag("topbar_btn_menu").performClick()
        waitForIdle()
        runOnIdle {
            store.selectSession(devSession.id, devboxHub.id)
            store.setSidebarHostFilter(null)
        }
        waitForIdle()
        onNodeWithTag("plugin_home_button").assertDoesNotExist()
        onNodeWithTag("sidebar_quick_action_levi.health.sync").assertDoesNotExist()

        // Filter back to Mac mini while Devbox session is open -> Levi home & portal return and open.
        runOnIdle { store.setSidebarHostFilter(leviHub.id) }
        waitForIdle()
        onNodeWithTag("plugin_home_button").assertIsDisplayed()
        onNodeWithTag("sidebar_portal_item_monee").assertIsDisplayed()
        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()
        assertEquals(leviHub.id, store.state.value.effectiveActiveHostId)
        onNodeWithTag("plugin_home").assertIsDisplayed()
    }

    @Test
    fun logoutAndColdSwitchClearPluginStateAndCloseLeviHome() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(hubId = leviHub.id, name = leviHub.name),
            PairedHost(hubId = devboxHub.id, name = devboxHub.name),
        )
        val miniBase = FakeHubTransport().apply {
            customHubId = leviHub.id
            customHubName = leviHub.name
            customHubPlatform = leviHub.platform
            customBaseUrl = "https://100.64.0.10:64450"
            customEngines = listOf(leviEngine, codingEngine)
            workspacesList.clear()
        }
        val miniRpc = PluginHostTransport(
            base = miniBase,
            brand = HubBrand(title = "Levi"),
            portals = leviPortals,
            quickActions = leviQuickActions,
        )
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope = scope, rpc = miniRpc) }
            store = created
            Box(Modifier.size(1280.dp, 800.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            store.setSidebarHostFilter(leviHub.id)
            store.showPluginHome(true)
        }
        waitForIdle()
        onNodeWithTag("plugin_home").assertIsDisplayed()

        // Cold-switch to unconnected non-Levi host clears stale plugin state while discovery is pending.
        runOnIdle {
            miniBase.discoverNullRemaining = 10
            store.switchPairedHost(devboxHub.id)
        }
        waitForIdle()
        val switching = store.state.value
        assertNull(switching.hubBrand)
        assertNull(switching.sidebarHostFilterId)
        assertTrue(switching.portals.isEmpty())
        assertTrue(switching.quickActions.isEmpty())
        assertTrue(switching.activeGrantSpecs.isEmpty())
        assertFalse(switching.pluginPanel.homeOpen)
        assertFalse(switching.sidebarPluginScope().hasPluginHome)
        runOnIdle { store.openQuickAction(healthSyncAction) }
        waitForIdle()
        assertNull(store.state.value.activeQuickAction)
        onNodeWithTag("plugin_home").assertDoesNotExist()

        // Re-bootstrap Mac mini and verify logout also clears plugin state and closes Levi home.
        runOnIdle {
            miniBase.discoverNullRemaining = 0
            JvmPlatformTestHooks.activeHostId = leviHub.id
            store.bootstrapOrConnect()
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle { store.showPluginHome(true) }
        waitForIdle()
        onNodeWithTag("plugin_home").assertIsDisplayed()

        runOnIdle { store.logout() }
        waitForIdle()
        val loggedOut = store.state.value
        assertNull(loggedOut.hubBrand)
        assertTrue(loggedOut.portals.isEmpty())
        assertTrue(loggedOut.quickActions.isEmpty())
        assertTrue(loggedOut.activeGrantSpecs.isEmpty())
        assertFalse(loggedOut.pluginPanel.homeOpen)
        assertFalse(loggedOut.sidebarPluginScope().hasPluginHome)
        runOnIdle { store.openQuickAction(healthSyncAction) }
        waitForIdle()
        assertNull(store.state.value.activeQuickAction)
        onNodeWithTag("plugin_home").assertDoesNotExist()
    }

    @Test
    fun sidebarPluginScopeRejectsMismatchedTopLevelAndEvictedFilterHosts() {
        val base = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = leviHub,
            activeHostId = leviHub.id,
            activeSessionHostId = leviHub.id,
            topLevelWorkspaceHostId = leviHub.id,
            selectedEngineId = leviEngine.id,
            engines = listOf(leviEngine),
            portals = leviPortals,
            quickActions = leviQuickActions,
            connectedHosts = mapOf(
                leviHub.id to HostConnectionState(
                    hubId = leviHub.id,
                    hub = leviHub,
                    displayName = "Levi",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = listOf(leviEngine),
                    portals = leviPortals,
                    quickActions = leviQuickActions,
                ),
            ),
        )
        assertTrue(base.sidebarPluginScope().hasPluginHome)

        val staleOwnerWithoutSnapshot = base.copy(
            topLevelWorkspaceHostId = laptopHub.id,
            connectedHosts = emptyMap(),
        )
        assertFalse(staleOwnerWithoutSnapshot.sidebarPluginScope().hasPluginHome)

        val staleLeviTopLevelOnLaptop = base.copy(
            hub = laptopHub,
            activeHostId = laptopHub.id,
            activeSessionHostId = laptopHub.id,
            topLevelWorkspaceHostId = leviHub.id,
            connectedHosts = base.connectedHosts + (
                laptopHub.id to HostConnectionState(
                    hubId = laptopHub.id,
                    hub = laptopHub,
                    displayName = "MacBook Pro",
                    phase = HostConnectionPhase.CONNECTED,
                    engines = listOf(codingEngine),
                )
            ),
        )
        assertFalse(staleLeviTopLevelOnLaptop.sidebarPluginScope().hasPluginHome)
        assertTrue(staleLeviTopLevelOnLaptop.sidebarPluginScope().quickActions.isEmpty())
        assertTrue(staleLeviTopLevelOnLaptop.activeGrantSpecs.isEmpty())

        val familyOnLevi = base.copy(viewerRole = ViewerRole.FAMILY_MEMBER)
        assertEquals(listOf("levi.thoughts.capture"), familyOnLevi.sidebarPluginScope().quickActions.map { it.id })
        assertEquals(listOf("sandbox"), familyOnLevi.activeGrantSpecs.map { it.id })

        val mismatchedActive = base.copy(activeSessionHostId = laptopHub.id, topLevelWorkspaceHostId = null)
        assertFalse(mismatchedActive.sidebarPluginScope().hasPluginHome)

        val evictedFilter = base.copy(sidebarHostFilterId = "hub_evicted")
        val evictedScope = evictedFilter.sidebarPluginScope()
        assertEquals("hub_evicted", evictedScope.hostId)
        assertFalse(evictedScope.hasPluginHome)
        assertTrue(evictedScope.portals.isEmpty())
        assertTrue(evictedScope.quickActions.isEmpty())
    }
}
