package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.isMobileClientNode
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.DEFAULT_QUICK_ACTION_TIMEOUT_MS
import dev.lework.transport.HubTransport
import dev.lework.transport.MAX_QUICK_ACTION_TIMEOUT_MS
import dev.lework.ui.ConsoleApp
import dev.lework.ui.Everforest
import dev.lework.ui.engineAccentColor
import dev.lework.ui.quickActionIcon
import dev.lework.ui.shortEngineLabel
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class GenericPluginHostBoundaryTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class AlicePluginTransport(
        var viewerRole: ViewerRole = ViewerRole.OWNER,
        var brand: HubBrand? = HubBrand(title = "Alice"),
        var portalsList: List<PortalItem> = listOf(journalPortal),
        var actionsList: List<QuickActionSpec> = listOf(syncAction, noteAction),
        private val base: FakeHubTransport = FakeHubTransport().apply {
            customHubId = "hub_alice"
            customHubName = "Alice Box"
        },
    ) : HubTransport by base {
        val recordedTimeouts = mutableListOf<Pair<String, Long>>()

        override suspend fun connectAndHello(wsUrl: String, token: String, platformName: String): HubHelloResult {
            val res = base.connectAndHello(wsUrl, token, platformName)
            return res.copy(
                capabilities = (res.capabilities + HUB_PLUGINS_CAPABILITY).distinct(),
                brand = brand,
                viewerRole = viewerRole,
            )
        }

        override suspend fun fetchStatus(): HubStatusResult = base.fetchStatus().copy(
            engines = listOf(aliceEngine),
            brand = brand,
            viewerRole = viewerRole,
            portals = portalsList,
            quickActions = actionsList,
        )

        override suspend fun invokeQuickAction(
            actionId: String,
            values: Map<String, String>,
            timeoutMs: Long,
        ): QuickActionInvokeResult {
            recordedTimeouts.add(actionId to timeoutMs)
            return QuickActionInvokeResult(
                ok = true,
                message = "Saved entry",
                portalId = journalPortal.id,
                actionLabel = if (actionId == syncAction.id) "Open Custom Label" else null,
            )
        }
    }

    companion object {
        private val aliceEngine = EngineInfo(
            id = "alice",
            displayName = "Alice",
            kind = EngineKind.EMBEDDED,
            status = EngineStatus(installed = true, ready = true),
            capabilities = EngineCapabilities(
                permissions = true,
                images = false,
                modelSwitch = false,
                modes = false,
                history = true,
                cancel = true,
                requiresWorkspace = false,
            ),
            isPlugin = true,
        )

        private val sampleArchive = PortalHealthArchiveSpec(
            sessionPath = "/v2/session",
            missingPath = "/v2/missing",
            ingestPath = "/v2/ingest",
            groups = listOf(
                PortalHealthArchiveGroup(
                    id = "steps",
                    label = "Daily Steps",
                    metrics = listOf("StepCount"),
                    defaultEnabled = true,
                ),
            ),
            utcOffsetMinutes = -300,
            timeZoneLabel = "EST",
            dayStartOffsetMinutesByKind = mapOf("StepCount" to 240),
        )

        private val journalPortal = PortalItem(
            id = "custom-journal",
            title = "Journal",
            url = "https://alice-box.tail9999.ts.net:9443/app",
            channel = PortalChannel.TAILNET,
            roles = listOf(ViewerRole.OWNER),
            healthArchive = sampleArchive,
        )

        private val syncAction = QuickActionSpec(
            id = "alice.sync",
            title = "Sync Data",
            icon = "sync",
            timeoutMs = 123_456,
            fields = listOf(QuickActionField(id = "note", label = "Note", kind = QuickActionFieldKind.TEXT, required = false)),
            roles = listOf(ViewerRole.OWNER),
        )

        private val noteAction = QuickActionSpec(
            id = "alice.note",
            title = "Quick Note",
            icon = "unknown-future-icon",
            fields = listOf(QuickActionField(id = "note", label = "Note", kind = QuickActionFieldKind.TEXT, required = false)),
            roles = listOf(ViewerRole.OWNER),
        )
    }

    @Test
    fun arbitraryPluginGetsGenericHomeTitleIconsTimeoutsAndReceiptLabels() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val transport = AlicePluginTransport()
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            Box(Modifier.size(420.dp, 860.dp)) { ConsoleApp(externalStore = store) }
        }
        waitForIdle()

        assertTrue(store.state.value.hasPluginHome)
        assertEquals("Alice 首页", store.state.value.pluginHomeTitle())
        assertEquals(DEFAULT_PLUGIN_HOME_TITLE, pluginHomeTitleFor(null))
        assertEquals(setOf("alice"), store.state.value.pluginEngineIds())

        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithText("Alice 首页").assertIsDisplayed()
        onNodeWithTag("plugin_home_button").performClick()
        waitForIdle()
        onNodeWithTag("plugin_home").assertIsDisplayed()

        // Action with explicit timeoutMs and receipt actionLabel.
        onNodeWithTag("home_action_alice.sync").performClick()
        onNodeWithTag("quick_action_submit_btn").performClick()
        waitForIdle()
        assertEquals("alice.sync" to 123_456L, transport.recordedTimeouts.last())
        onNodeWithText("Open Custom Label").assertIsDisplayed()
        onNodeWithText("返回首页").performClick()

        // Action without timeoutMs uses default; without actionLabel falls back to "打开${portal.title}".
        onNodeWithTag("home_action_alice.note").performClick()
        onNodeWithTag("quick_action_submit_btn").performClick()
        waitForIdle()
        assertEquals("alice.note" to DEFAULT_QUICK_ACTION_TIMEOUT_MS, transport.recordedTimeouts.last())
        onNodeWithText("打开Journal").assertIsDisplayed()
    }

    @Test
    fun timeoutClampingRoleHidingAndHealthArchiveOwnerGate() = runTest {
        val hugeAction = syncAction.copy(id = "alice.huge", timeoutMs = 999_999)
        val transport = AlicePluginTransport(actionsList = listOf(hugeAction))
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.openQuickAction(hugeAction)
            store.submitQuickAction(hugeAction.id, emptyMap())
            runCurrent()
            assertEquals(MAX_QUICK_ACTION_TIMEOUT_MS, transport.recordedTimeouts.single().second)
        } finally {
            scope.cancel()
        }

        // Member with zero visible portals or quick actions sees no plugin home.
        assertFalse(hasPluginHomeCapabilities(listOf(journalPortal), listOf(syncAction), ViewerRole.FAMILY_MEMBER))
        assertTrue(hasPluginHomeCapabilities(listOf(journalPortal), listOf(syncAction), ViewerRole.OWNER))

        // Health archive config is forwarded whenever the plugin explicitly declared it for this viewer.
        val ownerReq = assertNotNull(buildInAppPortalRequest(journalPortal, emptyList(), ViewerRole.OWNER))
        assertEquals(sampleArchive, ownerReq.healthArchive)
        val memberReq = assertNotNull(buildInAppPortalRequest(journalPortal, emptyList(), ViewerRole.FAMILY_MEMBER))
        assertEquals(sampleArchive, memberReq.healthArchive)
        val plainPortalReq = assertNotNull(
            buildInAppPortalRequest(journalPortal.copy(healthArchive = null), emptyList(), ViewerRole.FAMILY_MEMBER),
        )
        assertNull(plainPortalReq.healthArchive)

        // Generic icon mapping, engine formatting, and no legacy levi-remote peer prefix.
        assertEquals(Icons.Rounded.Refresh, quickActionIcon("sync"))
        assertEquals(Icons.Rounded.Refresh, quickActionIcon("refresh"))
        assertEquals(Icons.Rounded.EditNote, quickActionIcon("unknown-future-icon"))
        assertEquals("Alice", shortEngineLabel("alice"))
        assertEquals(Everforest.CodeGreen, engineAccentColor("alice"))
        assertEquals(Everforest.Grey2, engineAccentColor(""))
        assertFalse(MobileTsnetPeer(hostName = "levi-remote-old", os = "linux").isMobileClientNode())
        assertTrue(MobileTsnetPeer(hostName = "any-phone", os = "ios").isMobileClientNode())
    }
}
