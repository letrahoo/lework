package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PairedHost
import dev.lework.platform.isMobileClientNode
import dev.lework.platform.prioritizeTsnetPeers
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PlatformType
import dev.lework.protocol.Workspace
import dev.lework.store.ConsoleStore
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopTsnetMultiHostTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class TsnetAwareFakeTransport(
        val delegate: FakeHubTransport,
        private val allowedBases: Set<String>,
        private val advertisedEndpoints: List<String>,
    ) : HubTransport by delegate {
        val seenDiscoveryCandidates = mutableListOf<List<String>>()

        override suspend fun discoverIntranetHub(
            candidates: List<String>,
            dynamicCandidates: StateFlow<List<String>>?,
            waitWindowMs: Long,
            preferredHubId: String?,
        ): DiscoveredEndpoint? {
            seenDiscoveryCandidates.add(candidates)
            val matched = candidates.firstOrNull { it in allowedBases } ?: return null
            delegate.customBaseUrl = matched
            return delegate.discoverIntranetHub(listOf(matched), dynamicCandidates, waitWindowMs, preferredHubId)
        }

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val base = delegate.connectAndHello(wsUrl, token, platformName)
            return base.copy(
                protocolVersion = PROTOCOL_VERSION,
                endpoints = advertisedEndpoints,
            )
        }
    }

    @Test
    fun `lework-desktop client-only peers are classified as client nodes and ranked after real Hub hosts`() {
        val rawPeers = listOf(
            MobileTsnetPeer(
                hostName = "lework-desktop-macbook-pro",
                dnsName = "lework-desktop-macbook-pro.tail.ts.net",
                tailscaleIp = "100.64.0.50",
                os = "macOS",
                online = true,
                isLeworkNode = false,
                localProxyUrl = "https://127.0.0.1:52050",
            ),
            MobileTsnetPeer(
                hostName = "lework-hub-devbox",
                dnsName = "lework-hub-devbox.tail.ts.net",
                tailscaleIp = "100.64.0.99",
                os = "linux",
                online = true,
                isLeworkNode = true,
                localProxyUrl = "https://127.0.0.1:52099",
            ),
        )

        assertTrue(rawPeers[0].isMobileClientNode())
        assertFalse(rawPeers[1].isMobileClientNode())

        val sorted = prioritizeTsnetPeers(rawPeers)
        assertEquals("lework-hub-devbox", sorted.first().hostName)
        assertEquals("lework-desktop-macbook-pro", sorted.last().hostName)
    }

    @Test
    fun `desktop warms tsnet for background multi-host connect and avoids persisting ephemeral tsnet proxy ports`() = runTest {
        val localMacTransport = FakeHubTransport().apply {
            customHubId = "hub_local_mac"
            customHubName = "Local Mac"
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList = mutableListOf(Workspace("ws_mac", "/Users/dev/lework", "lework", pinned = true))
        }

        val tsnetProxyUrl = "https://127.0.0.1:54321"
        val devboxDelegate = FakeHubTransport().apply {
            customHubId = "hub_devbox"
            customHubName = "devbox"
            customHubPlatform = PlatformType.LINUX
            workspacesList = mutableListOf(Workspace("ws_devbox", "/home/dev/lework", "lework", pinned = true))
        }
        val devboxTransport = TsnetAwareFakeTransport(
            delegate = devboxDelegate,
            allowedBases = setOf(tsnetProxyUrl),
            advertisedEndpoints = listOf("https://10.37.34.14:64450", "https://100.88.1.9:64450"),
        )

        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = true
        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(
            available = true,
            backendState = "Running",
            loginName = "owner@example.com",
            peers = listOf(
                MobileTsnetPeer(
                    hostName = "lework-hub-devbox",
                    dnsName = "lework-hub-devbox.tail.ts.net",
                    tailscaleIp = "100.88.1.9",
                    os = "linux",
                    online = true,
                    isLeworkNode = true,
                    localProxyUrl = tsnetProxyUrl,
                ),
            ),
        )
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(
                hubId = "hub_local_mac",
                name = "Local Mac",
                endpoints = listOf("https://127.0.0.1:64450"),
            ),
            PairedHost(
                hubId = "hub_devbox",
                name = "devbox",
                endpoints = listOf("https://10.37.34.14:64450"),
            ),
        )
        JvmPlatformTestHooks.activeHostId = "hub_local_mac"
        JvmPlatformTestHooks.hostTokens["hub_local_mac"] = "tok_local_mac"
        JvmPlatformTestHooks.hostTokens["hub_devbox"] = "tok_devbox"
        JvmPlatformTestHooks.savedToken = "tok_local_mac"

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = localMacTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()

            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals("hub_local_mac", store.state.value.effectiveActiveHostId)
            assertTrue(
                devboxTransport.seenDiscoveryCandidates.any { tsnetProxyUrl in it },
                "Background multi-host discovery should include the warmed tsnet proxy URL; saw=${devboxTransport.seenDiscoveryCandidates}",
            )
            assertTrue(
                "hub_devbox" in store.state.value.connectedHosts,
                "Expected devbox to auto-connect in background via embedded tsnet",
            )
            val savedDevbox = JvmPlatformTestHooks.pairedHosts.first { it.hubId == "hub_devbox" }
            assertFalse(
                tsnetProxyUrl in savedDevbox.endpoints,
                "Ephemeral tsnet loopback forwarder port must not be persisted into PairedHost.endpoints: ${savedDevbox.endpoints}",
            )
            assertTrue("https://100.88.1.9:64450" in savedDevbox.endpoints)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `desktop switchPairedHost warms tsnet when peers are not yet loaded and switches without dropping current host`() = runTest {
        val localMacTransport = FakeHubTransport().apply {
            customHubId = "hub_local_mac"
            customHubName = "Local Mac"
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList = mutableListOf(Workspace("ws_mac", "/Users/dev/lework", "lework", pinned = true))
        }

        val tsnetProxyUrl = "https://127.0.0.1:55111"
        val devboxDelegate = FakeHubTransport().apply {
            customHubId = "hub_devbox"
            customHubName = "devbox"
            customHubPlatform = PlatformType.LINUX
            workspacesList = mutableListOf(Workspace("ws_devbox", "/home/dev/lework", "lework", pinned = true))
        }
        val devboxTransport = TsnetAwareFakeTransport(
            delegate = devboxDelegate,
            allowedBases = setOf(tsnetProxyUrl),
            advertisedEndpoints = listOf("https://100.88.1.9:64450"),
        )

        // Start with tsnet disabled during initial Mac connect so peers are empty when workspace opens.
        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = false
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(
                hubId = "hub_local_mac",
                name = "Local Mac",
                endpoints = listOf("https://127.0.0.1:64450"),
            ),
            PairedHost(
                hubId = "hub_devbox",
                name = "devbox",
                endpoints = listOf("https://100.88.1.9:64450"),
            ),
        )
        JvmPlatformTestHooks.activeHostId = "hub_local_mac"
        JvmPlatformTestHooks.hostTokens["hub_local_mac"] = "tok_local_mac"
        JvmPlatformTestHooks.hostTokens["hub_devbox"] = "tok_devbox"
        JvmPlatformTestHooks.savedToken = "tok_local_mac"

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = localMacTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()
            assertEquals("hub_local_mac", store.state.value.effectiveActiveHostId)
            assertTrue(store.state.value.tsnetStatus.peers.isEmpty())

            // Now tsnet is enabled and daemon reports Running with devbox peer on demand.
            JvmPlatformTestHooks.tsnetEnabled = true
            JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(
                available = true,
                backendState = "Running",
                loginName = "owner@example.com",
                peers = listOf(
                    MobileTsnetPeer(
                        hostName = "lework-hub-devbox",
                        dnsName = "lework-hub-devbox.tail.ts.net",
                        tailscaleIp = "100.88.1.9",
                        os = "linux",
                        online = true,
                        isLeworkNode = true,
                        localProxyUrl = tsnetProxyUrl,
                    ),
                ),
            )

            val macDisconnectsBefore = localMacTransport.disconnectCallCount
            store.switchPairedHost("hub_devbox")
            runCurrent()

            assertEquals(macDisconnectsBefore, localMacTransport.disconnectCallCount)
            assertEquals("hub_devbox", store.state.value.effectiveActiveHostId)
            assertTrue(tsnetProxyUrl in devboxTransport.seenDiscoveryCandidates.last())
        } finally {
            storeScope.cancel()
        }
    }
}
