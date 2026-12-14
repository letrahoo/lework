package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.ClientDiagnosticInfo
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.ConnectedClientInfo
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.HubStatusResult
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PlatformType
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.evaluateHubCapabilityHint
import dev.lework.store.formatClientDiagnosticReport
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import dev.lework.ui.desktop.DesktopSettingsDialog
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class VersionGovernanceTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `evaluateHubCapabilityHint probes strictly by capabilities without brittle version parsing`() {
        assertNull(evaluateHubCapabilityHint(emptySet()))
        assertNull(
            evaluateHubCapabilityHint(
                setOf(
                    "feature.automations.v1",
                    "workspace.git-workflow.v1",
                    "feature.artifacts.v1",
                    "feature.search.v1",
                    "hub.observability.v1",
                ),
            ),
        )

        val hint = evaluateHubCapabilityHint(setOf("engine.claude.v1", "feature.search.v1"))
        assertNotNull(hint)
        assertTrue("feature.automations.v1" in hint.missingCapabilities)
        assertTrue("hub.observability.v1" in hint.missingCapabilities)
        assertTrue(hint.summaryZh.contains("定时任务"))
    }

    @Test
    fun `formatClientDiagnosticReport includes client channel signing hub version and active clients`() {
        val diag = ClientDiagnosticInfo(
            appVersion = "v0.9.22-dev+db77f9e",
            buildChannel = "local",
            platform = "macOS Desktop",
            osDetail = "Mac OS X 15.2 (aarch64)",
            signingSummary = "Developer ID（Team ABC1234567）",
            bundleId = "com.letra.lework.desktop",
        )
        val hub = HubInfo(
            id = "hub_mac",
            name = "MacBook Pro",
            role = HubRole.STANDALONE,
            platform = PlatformType.DARWIN,
            version = "0.9.22-dev+db77f9e",
        )
        val state = ConsoleUiState(
            hub = hub,
            hubProtocolVersion = PROTOCOL_VERSION,
            hubCapabilities = setOf("engine.claude.v1"),
            connectedClients = listOf(
                ConnectedClientInfo(
                    id = "c_1",
                    name = "Lework Desktop",
                    platform = "macOS Desktop",
                    version = "0.9.22-dev+db77f9e",
                    protocolVersion = PROTOCOL_VERSION,
                    channel = "loopback",
                    connectedAt = 1_000L,
                    lastActiveAt = 2_000L,
                ),
            ),
            pairedHosts = listOf(
                PairedHost(hubId = "hub_mac", name = "MacBook Pro", lastKnownVersion = "0.9.22-dev+db77f9e"),
                PairedHost(hubId = "hub_devbox", name = "Devbox", lastKnownVersion = "0.9.10"),
            ),
            connectedHosts = mapOf(
                "hub_mac" to HostConnectionState(
                    hubId = "hub_mac",
                    hub = hub,
                    displayName = "MacBook Pro",
                    phase = HostConnectionPhase.CONNECTED,
                ),
            ),
        )

        val report = formatClientDiagnosticReport(diag, state, channelLabel = "本机直连")
        assertTrue(report.contains("v0.9.22-dev+db77f9e"))
        assertTrue(report.contains("本地构建"))
        assertTrue(report.contains("Developer ID（Team ABC1234567）"))
        assertTrue(report.contains("MacBook Pro"))
        assertTrue(report.contains("Devbox：v0.9.10（离线）"))
        assertTrue(report.contains("Lework Desktop [macOS Desktop]"))
        assertTrue(report.contains("主机能力差异"))
    }

    @Test
    fun `desktop settings displays hub versions capability hint and copies diagnostic summary`() = runDesktopComposeUiTest(
        width = 1280,
        height = 900,
    ) {
        JvmPlatformTestHooks.clientDiagnosticsOverride = ClientDiagnosticInfo(
            appVersion = "v0.9.22",
            buildChannel = "release",
            platform = "macOS Desktop",
            signingSummary = "Developer ID（Team PAIDTEAM99）",
        )
        val hub = HubInfo(
            id = "hub_old",
            name = "Legacy Devbox",
            role = HubRole.STANDALONE,
            platform = PlatformType.LINUX,
            version = "0.9.5",
        )
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            hub = hub,
            hubProtocolVersion = PROTOCOL_VERSION,
            hubCapabilities = setOf("engine.claude.v1"),
            connectedClients = listOf(
                ConnectedClientInfo(
                    id = "c_1",
                    name = "Lework Desktop",
                    platform = "macOS Desktop",
                    version = "0.9.22",
                    protocolVersion = PROTOCOL_VERSION,
                    channel = "tailscale",
                    connectedAt = 1_000L,
                    lastActiveAt = 2_000L,
                ),
            ),
            pairedHosts = listOf(
                PairedHost(hubId = "hub_old", name = "Legacy Devbox", lastKnownVersion = "0.9.5"),
                PairedHost(hubId = "hub_new", name = "MacBook", lastKnownVersion = "0.9.22"),
            ),
            connectedHosts = mapOf(
                "hub_old" to HostConnectionState(
                    hubId = "hub_old",
                    hub = hub,
                    displayName = "Legacy Devbox",
                    phase = HostConnectionPhase.CONNECTED,
                ),
            ),
        )

        setContent {
            DesktopSettingsDialog(
                state = state,
                onDismiss = {},
                onSwitchHost = {},
                onRemoveHost = {},
                onPairAnotherHost = {},
                onLogout = {},
            )
        }
        waitForIdle()

        onNodeWithTag("settings_tab_hosts").performScrollTo().performClick()
        onNodeWithTag("settings_hub_upgrade_hint").assertIsDisplayed()
        onNodeWithTag("settings_host_version_hub_old").assertIsDisplayed()
        onNodeWithTag("settings_tab_hosts_hub_new").performScrollTo().performClick()
        onNodeWithTag("settings_host_version_hub_new").assertIsDisplayed()
        onNodeWithTag("settings_tab_about").performScrollTo().performClick()
        onNodeWithTag("settings_btn_copy_diagnostic_summary").performScrollTo().performClick()
        waitForIdle()

        assertTrue(JvmPlatformTestHooks.clipboardText.contains("Developer ID（Team PAIDTEAM99）"))
        assertTrue(JvmPlatformTestHooks.clipboardText.contains("Legacy Devbox"))
        assertTrue(JvmPlatformTestHooks.clipboardText.contains("v0.9.5"))
    }

    @Test
    fun `console store populates hub capabilities and connected clients from hello and status`() = runDesktopComposeUiTest(
        width = 1200,
        height = 800,
    ) {
        val delegate = FakeHubTransport()
        val transport = object : HubTransport by delegate {
            override suspend fun connectAndHello(
                wsUrl: String,
                token: String,
                platformName: String,
            ): HubHelloResult = HubHelloResult(
                protocolVersion = PROTOCOL_VERSION,
                hub = HubInfo(
                    id = "hub_gov",
                    name = "Gov Hub",
                    role = HubRole.STANDALONE,
                    platform = PlatformType.DARWIN,
                    version = "0.9.22-dev+abc1234",
                ),
                capabilities = listOf("engine.claude.v1", "hub.observability.v1"),
            )

            override suspend fun fetchStatus(): HubStatusResult = delegate.fetchStatus().copy(
                hub = HubInfo(
                    id = "hub_gov",
                    name = "Gov Hub",
                    role = HubRole.STANDALONE,
                    platform = PlatformType.DARWIN,
                    version = "0.9.22-dev+abc1234",
                ),
                connectedClients = listOf(
                    ConnectedClientInfo(
                        id = "c_7",
                        name = "Lework iOS",
                        platform = "iOS 18.2",
                        version = "0.9.22",
                        protocolVersion = PROTOCOL_VERSION,
                        channel = "lan",
                        connectedAt = 100L,
                        lastActiveAt = 200L,
                    ),
                ),
            )
        }

        var capturedStore: ConsoleStore? = null
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, transport).also { capturedStore = it } }
            ConsoleApp(externalStore = store, autoBootstrap = true)
        }
        waitForIdle()

        val ui = capturedStore!!.state.value
        assertTrue("hub.observability.v1" in ui.hubCapabilities)
        assertTrue(ui.connectedClients.any { it.name == "Lework iOS" && it.channel == "lan" })
    }
}
