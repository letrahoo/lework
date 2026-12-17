package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MAX_PERSISTED_PINNED_PORTALS
import dev.lework.platform.PersistedDesktopState
import dev.lework.platform.PinnedPortal
import dev.lework.platform.SavedSessionPrefs
import dev.lework.platform.decodePinnedPortals
import dev.lework.platform.encodePinnedPortals
import dev.lework.platform.loadSessionPrefs
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.store.togglePinnedPortal
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import dev.lework.ui.ConsoleThemeMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
class PinnedPortalPersistenceTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class PortalFakeTransport(
        hubId: String,
        baseUrl: String = "https://127.0.0.1:64450",
        var viewerRole: ViewerRole = ViewerRole.OWNER,
        var portalsList: List<PortalItem> = samplePortals,
        private val base: FakeHubTransport = FakeHubTransport().apply {
            customHubId = hubId
            customHubName = hubId
            customBaseUrl = baseUrl
        },
    ) : HubTransport by base {
        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val baseHello = base.connectAndHello(wsUrl, token, platformName)
            return baseHello.copy(
                capabilities = (baseHello.capabilities + HUB_PLUGINS_CAPABILITY).distinct(),
                brand = HubBrand(title = "Levi"),
                viewerRole = viewerRole,
            )
        }

        override suspend fun fetchStatus(): HubStatusResult = base.fetchStatus().copy(
            engines = listOf(leviEngine),
            brand = HubBrand(title = "Levi"),
            viewerRole = viewerRole,
            portals = portalsList,
        )
    }

    companion object {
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
            isPlugin = true,
        )

        private val monee = PortalItem(
            id = "monee",
            title = "Monee",
            url = "https://monee.example/",
            category = "我的日常",
            channel = PortalChannel.CUSTOMTAB,
            roles = listOf(ViewerRole.OWNER, ViewerRole.FAMILY_MEMBER),
        )

        private val thoughts = PortalItem(
            id = "thoughts",
            title = "思考流",
            url = "https://thoughts.example/",
            category = "我的日常",
            channel = PortalChannel.TAILNET,
            roles = listOf(ViewerRole.OWNER, ViewerRole.FAMILY_MEMBER),
        )

        private val health = PortalItem(
            id = "health-dashboard",
            title = "健康看板",
            url = "https://health.example/",
            category = "我的日常",
            channel = PortalChannel.TAILNET,
            roles = listOf(ViewerRole.OWNER),
        )

        private val samplePortals = listOf(monee, thoughts, health)
    }

    @Test
    fun pinnedPortalsPersistAcrossStoreRestartAndUnpin() = runTest {
        val scope1 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val scope2 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val scope3 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store1 = ConsoleStore(scope1, PortalFakeTransport("hub_levi"))
            store1.bootstrapOrConnect()
            runCurrent()

            store1.togglePinnedPortal("thoughts")
            store1.togglePinnedPortal("monee")
            assertEquals(setOf("thoughts", "monee"), store1.state.value.pluginPanel.pinned)
            assertEquals(
                listOf(
                    PinnedPortal("hub_levi", ViewerRole.OWNER.name, "monee"),
                    PinnedPortal("hub_levi", ViewerRole.OWNER.name, "thoughts"),
                ),
                loadSessionPrefs().pinnedPortals,
            )

            val store2 = ConsoleStore(scope2, PortalFakeTransport("hub_levi"))
            store2.bootstrapOrConnect()
            runCurrent()
            assertEquals(setOf("thoughts", "monee"), store2.state.value.pluginPanel.pinned)

            store2.togglePinnedPortal("monee")
            store2.togglePinnedPortal("thoughts")
            assertTrue(store2.state.value.pluginPanel.pinned.isEmpty())
            assertTrue(loadSessionPrefs().pinnedPortals.isEmpty())

            val store3 = ConsoleStore(scope3, PortalFakeTransport("hub_levi"))
            store3.bootstrapOrConnect()
            runCurrent()
            assertTrue(store3.state.value.pluginPanel.pinned.isEmpty())
        } finally {
            scope1.cancel()
            scope2.cancel()
            scope3.cancel()
        }
    }

    @Test
    fun pinnedPortalsStayScopedByHostAndRoleAndCleanUpOnHostRemovalOrReset() = runTest {
        val scope1 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val scope2 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val macTransport = PortalFakeTransport("hub_mac", "https://127.0.0.1:64450")
            val labTransport = PortalFakeTransport("hub_lab", "https://100.88.1.9:64450")
            val store1 = ConsoleStore(
                scope = scope1,
                rpc = macTransport,
                transportFactory = { labTransport },
            )
            store1.bootstrapOrConnect()
            runCurrent()

            store1.togglePinnedPortal("monee")
            store1.togglePinnedPortal("health-dashboard")
            assertEquals(setOf("monee", "health-dashboard"), store1.state.value.pluginPanel.pinned)

            val added = store1.connectAdditionalHost(
                hubId = "hub_lab",
                baseUrl = "https://100.88.1.9:64450",
                token = "tok_lab",
                activateAfterConnect = true,
            )
            runCurrent()
            assertTrue(added)
            assertEquals("hub_lab", store1.state.value.effectiveActiveHostId)
            assertTrue(store1.state.value.pluginPanel.pinned.isEmpty())

            store1.togglePinnedPortal("thoughts")
            assertEquals(setOf("thoughts"), store1.state.value.pluginPanel.pinned)

            store1.switchPairedHost("hub_mac")
            runCurrent()
            assertEquals(setOf("monee", "health-dashboard"), store1.state.value.pluginPanel.pinned)

            // Same host as a family member must not expose owner pins or allow pinning owner-only portals.
            val familyStore = ConsoleStore(
                scope2,
                PortalFakeTransport("hub_mac", viewerRole = ViewerRole.FAMILY_MEMBER),
            )
            familyStore.bootstrapOrConnect()
            runCurrent()
            assertTrue(familyStore.state.value.pluginPanel.pinned.isEmpty())

            familyStore.togglePinnedPortal("health-dashboard")
            assertTrue(familyStore.state.value.pluginPanel.pinned.isEmpty())

            familyStore.togglePinnedPortal("monee")
            assertEquals(setOf("monee"), familyStore.state.value.pluginPanel.pinned)
            assertTrue(
                PinnedPortal("hub_mac", ViewerRole.OWNER.name, "health-dashboard") in
                    loadSessionPrefs().pinnedPortals,
            )

            // Removing an unpaired/secondary host drops only that host's pinned portals.
            familyStore.removePairedHost("hub_lab")
            assertTrue(loadSessionPrefs().pinnedPortals.none { it.hostId == "hub_lab" })
            assertTrue(loadSessionPrefs().pinnedPortals.any { it.hostId == "hub_mac" })

            // Resetting all credentials clears persisted portal pins.
            familyStore.resetCredentialsAndReconnect()
            assertTrue(familyStore.state.value.pluginPanel.pinned.isEmpty())
            assertTrue(loadSessionPrefs().pinnedPortals.isEmpty())
        } finally {
            scope1.cancel()
            scope2.cancel()
        }
    }

    @Test
    fun pinnedPortalsSerializationHandlesDelimitersMalformedAndLegacyDesktopState() {
        val raw = encodePinnedPortals(
            listOf(
                PinnedPortal(" hub::a|1 ", " OWNER ", " portal:x|y "),
                PinnedPortal("hub::a|1", "OWNER", "portal:x|y"),
                PinnedPortal("", "OWNER", "missing-host"),
                PinnedPortal("hub_a", "", "missing-role"),
                PinnedPortal("hub_a", "OWNER", "   "),
            ),
        )
        assertEquals(
            listOf(PinnedPortal("hub::a|1", "OWNER", "portal:x|y")),
            decodePinnedPortals(raw),
        )
        assertNull(decodePinnedPortals(null))
        assertNull(decodePinnedPortals("{not-json"))
        assertEquals(emptyList(), decodePinnedPortals("[]"))

        val overflowed = (1..(MAX_PERSISTED_PINNED_PORTALS + 5)).fold(emptyList<PinnedPortal>()) { acc, idx ->
            acc.togglePinnedPortal("hub_1", ViewerRole.OWNER, "portal_$idx")
        }
        assertEquals(MAX_PERSISTED_PINNED_PORTALS, overflowed.size)
        assertEquals("portal_${MAX_PERSISTED_PINNED_PORTALS + 5}", overflowed.first().portalId)

        val legacy = ProtocolJson.decodeFromString(
            PersistedDesktopState.serializer(),
            """{"savedPrefs":{"engineId":"claude","mode":"auto"}}""",
        )
        assertTrue(legacy.savedPrefs.pinnedPortals.isEmpty())

        val persisted = PersistedDesktopState(
            savedPrefs = SavedSessionPrefs(
                pinnedPortals = listOf(PinnedPortal("hub_levi", ViewerRole.OWNER.name, "monee")),
            ),
        )
        val roundTripped = ProtocolJson.decodeFromString(
            PersistedDesktopState.serializer(),
            ProtocolJson.encodeToString(PersistedDesktopState.serializer(), persisted),
        )
        assertEquals(persisted.savedPrefs.pinnedPortals, roundTripped.savedPrefs.pinnedPortals)
    }

    @Test
    fun pinnedPortalsSurvivePreConnectPrefsWriteAndRenderAtTopOfLeviHome() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val seeded = listOf(PinnedPortal("hub_levi", ViewerRole.OWNER.name, "health-dashboard"))
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(pinnedPortals = seeded)

        lateinit var store: ConsoleStore
        val transport = PortalFakeTransport("hub_levi")
        setContent {
            val scope = rememberCoroutineScope()
            store = remember {
                ConsoleStore(scope, transport).also {
                    // Saving an unrelated preference before connect finishes must not erase stored pins.
                    it.setThemeMode(ConsoleThemeMode.HIGH_CONTRAST_DARK)
                }
            }
            Box(Modifier.size(420.dp, 860.dp)) { ConsoleApp(externalStore = store) }
        }
        waitForIdle()
        assertEquals(seeded, loadSessionPrefs().pinnedPortals)

        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()

        onNodeWithText("已置顶").assertIsDisplayed()
        val pinnedTop = onNodeWithTag("home_portal_health-dashboard").getUnclippedBoundsInRoot().top
        val unpinnedTop = onNodeWithTag("home_portal_monee").getUnclippedBoundsInRoot().top
        assertTrue(pinnedTop < unpinnedTop, "Expected pinned portal above unpinned portal")
    }
}
