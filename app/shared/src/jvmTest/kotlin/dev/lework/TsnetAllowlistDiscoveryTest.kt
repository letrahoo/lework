package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.MobileTsnetStatus
import dev.lework.platform.PairedHost
import dev.lework.protocol.DirectTokenAuthResult
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.HubDiscoverResult
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.HubStatusResult
import dev.lework.protocol.OAuthUser
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PlatformType
import dev.lework.protocol.ViewerRole
import dev.lework.security.hubWsUrlOf
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TsnetAllowlistDiscoveryTest {
    private val sharedHub = HubInfo(
        id = "hub_home_mac",
        name = "Home Mac mini",
        role = HubRole.STANDALONE,
        platform = PlatformType.DARWIN,
        version = "0.12.14",
    )
    private val proxyUrl = "https://127.0.0.1:54321"
    private val pinnedFp = "a".repeat(64)
    private val spoofedFp = "b".repeat(64)

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = true
        JvmPlatformTestHooks.savedToken = null
        JvmPlatformTestHooks.candidateUrls = listOf(proxyUrl)
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun buildTransport(
        fake: FakeHubTransport,
        returnedFingerprint: String = pinnedFp,
        rejectExpiredTokens: Set<String> = emptySet(),
        handshakeCalls: MutableList<String> = mutableListOf(),
    ): HubTransport = object : HubTransport by fake {
        private val discover = HubDiscoverResult(
            ok = true,
            hub = sharedHub,
            tailscaleSameUser = false,
            tailscaleAccess = "allowlisted",
            tailscaleRole = ViewerRole.FAMILY_MEMBER,
            tailscaleUser = "Family Member",
            tsnetAvailable = true,
        )

        override suspend fun discoverIntranetHub(
            candidates: List<String>,
            dynamicCandidates: kotlinx.coroutines.flow.StateFlow<List<String>>?,
            waitWindowMs: Long,
            preferredHubId: String?,
        ): DiscoveredEndpoint? = DiscoveredEndpoint(
            baseUrl = proxyUrl,
            wsUrl = hubWsUrlOf(proxyUrl),
            discover = discover,
        )

        override suspend fun probeDirectEndpoint(baseUrl: String, timeoutMs: Long): DiscoveredEndpoint? =
            if (baseUrl == proxyUrl) {
                DiscoveredEndpoint(baseUrl = proxyUrl, wsUrl = hubWsUrlOf(proxyUrl), discover = discover)
            } else {
                null
            }

        override suspend fun authenticateViaTailscale(baseUrl: String, deviceName: String): DirectTokenAuthResult {
            handshakeCalls.add(baseUrl)
            return DirectTokenAuthResult(
                ok = true,
                accessToken = "lework_dt.renewed_family_token_123456",
                role = ViewerRole.FAMILY_MEMBER,
                user = OAuthUser(
                    subject = "tailscale:member@example.com",
                    name = "Family Member",
                    email = "member@example.com",
                ),
                fingerprint = returnedFingerprint,
                proof = "0".repeat(64),
                hub = sharedHub,
                endpoints = listOf("https://100.84.60.99:64450"),
            )
        }

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            if (token in rejectExpiredTokens) {
                throw RpcCallException(ErrorCode.UNAUTHORIZED, "Invalid or expired access token")
            }
            fake.connectAndHello(wsUrl, token, platformName)
            return HubHelloResult(
                protocolVersion = PROTOCOL_VERSION,
                hub = sharedHub,
                capabilities = listOf("hub.plugins.v1"),
                endpoints = listOf("https://100.84.60.99:64450"),
                viewerRole = ViewerRole.FAMILY_MEMBER,
                viewerSubject = "tailscale:member@example.com",
            )
        }

        override suspend fun fetchStatus(): HubStatusResult = fake.fetchStatus().copy(
            hub = sharedHub,
            viewerRole = ViewerRole.FAMILY_MEMBER,
            viewerSubject = "tailscale:member@example.com",
        )
    }

    @Test
    fun unpairedCrossAccountAllowlistedHostRequiresManualConfirmationBeforeHandshake() = runTest {
        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(
            available = true,
            backendState = "Running",
            loginName = "member@example.com",
            displayName = "Family Member",
            peers = listOf(
                MobileTsnetPeer(
                    hostName = "lework-hub-home-mac",
                    tailscaleIp = "100.84.60.99",
                    os = "darwin",
                    online = true,
                    isLeworkNode = true,
                    sameUser = false,
                    ownerLoginName = "owner@example.com",
                    ownerDisplayName = "Owner",
                    localProxyUrl = proxyUrl,
                ),
            ),
        )

        val handshakeCalls = mutableListOf<String>()
        val fake = FakeHubTransport()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, buildTransport(fake, handshakeCalls = handshakeCalls))
            store.searchAndConnectViaTsnet()
            runCurrent()

            // SECURITY: First-time cross-account shared host MUST NOT silently auto-handshake!
            assertEquals(emptyList(), handshakeCalls)
            assertEquals(ConnectionStatus.NEEDS_AUTH, store.state.value.connectionStatus)
            assertEquals(1, store.state.value.discoveredTsnetHubs.size)
            val card = store.state.value.discoveredTsnetHubs.single()
            assertTrue(card.isAllowlistedSharedHost)
            assertEquals(ViewerRole.FAMILY_MEMBER, card.tailscaleRole)
            assertEquals("Owner", card.sharedByDisplay)
            assertFalse(store.state.value.hasEnteredWorkspace)

            // Explicit user click confirms trust, performs handshake, pins fingerprint, and enters workspace
            store.selectDiscoveredTsnetHub(card.selectionKey)
            runCurrent()

            assertEquals(listOf(proxyUrl), handshakeCalls)
            assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals(ViewerRole.FAMILY_MEMBER, store.state.value.viewerRole)
            assertEquals(pinnedFp, JvmPlatformTestHooks.pairedHosts.single().fingerprint)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pinnedCrossAccountAllowlistedHostSilentlyRenewsOnExpiredToken() = runTest {
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(
                hubId = sharedHub.id,
                name = sharedHub.name,
                fingerprint = pinnedFp,
                endpoints = listOf("https://100.84.60.99:64450"),
                userName = "Family Member",
            ),
        )
        JvmPlatformTestHooks.activeHostId = sharedHub.id
        JvmPlatformTestHooks.hostTokens[sharedHub.id] = "lework_dt.expired_token_000000"

        val handshakeCalls = mutableListOf<String>()
        val fake = FakeHubTransport()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope,
                buildTransport(
                    fake,
                    returnedFingerprint = pinnedFp,
                    rejectExpiredTokens = setOf("lework_dt.expired_token_000000"),
                    handshakeCalls = handshakeCalls,
                ),
            )
            store.bootstrapOrConnect()
            runCurrent()

            assertEquals(listOf(proxyUrl), handshakeCalls)
            assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
            assertEquals("lework_dt.renewed_family_token_123456", JvmPlatformTestHooks.hostTokens[sharedHub.id])
            assertEquals(ViewerRole.FAMILY_MEMBER, store.state.value.viewerRole)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun pinnedCrossAccountAllowlistedHostRejectsMismatchedFingerprintDuringSilentRenewal() = runTest {
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(
                hubId = sharedHub.id,
                name = sharedHub.name,
                fingerprint = pinnedFp,
                endpoints = listOf("https://100.84.60.99:64450"),
                userName = "Family Member",
            ),
        )
        JvmPlatformTestHooks.activeHostId = sharedHub.id
        JvmPlatformTestHooks.hostTokens[sharedHub.id] = "lework_dt.expired_token_000000"

        val fake = FakeHubTransport()
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope,
                buildTransport(
                    fake,
                    returnedFingerprint = spoofedFp,
                    rejectExpiredTokens = setOf("lework_dt.expired_token_000000"),
                ),
            )
            store.bootstrapOrConnect()
            runCurrent()

            assertEquals(ConnectionStatus.ERROR, store.state.value.connectionStatus)
            assertFalse(store.state.value.hasEnteredWorkspace)
            assertTrue(store.state.value.connectionError.orEmpty().contains("指纹"))
        } finally {
            scope.cancel()
        }
    }
}
