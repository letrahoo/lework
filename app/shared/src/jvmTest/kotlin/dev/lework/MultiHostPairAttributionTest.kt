@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.MobileTsnetStatus
import dev.lework.protocol.DirectTokenAuthResult
import dev.lework.protocol.HubDiscoverResult
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.OAuthUser
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.StreamSubscribeResult
import dev.lework.protocol.Workspace
import dev.lework.security.hubWsUrlOf
import dev.lework.store.ConsoleStore
import dev.lework.store.HostConnectionPhase
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import kotlin.io.encoding.Base64
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class MultiHostPairAttributionTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class RoutedEndpointTransport(
        val delegate: FakeHubTransport,
        private val endpointCatalog: Map<String, HubInfo>,
        private val endpointsForHello: List<String>,
    ) : HubTransport by delegate {
        val subscribedSessionIds = mutableListOf<String>()

        override suspend fun probeDirectEndpoint(baseUrl: String, timeoutMs: Long): DiscoveredEndpoint? {
            val hub = endpointCatalog[baseUrl] ?: return null
            return DiscoveredEndpoint(
                baseUrl = baseUrl,
                wsUrl = hubWsUrlOf(baseUrl),
                discover = HubDiscoverResult(
                    ok = true,
                    hub = hub,
                    oauthEnabled = false,
                    tailscaleSameUser = true,
                    tailscaleUser = "Letra Hu",
                ),
            )
        }

        override suspend fun discoverIntranetHub(
            candidates: List<String>,
            dynamicCandidates: StateFlow<List<String>>?,
            waitWindowMs: Long,
            preferredHubId: String?,
        ): DiscoveredEndpoint? {
            val hit = candidates.firstNotNullOfOrNull { url ->
                endpointCatalog[url]?.let { url to it }
            } ?: return null
            return DiscoveredEndpoint(
                baseUrl = hit.first,
                wsUrl = hubWsUrlOf(hit.first),
                discover = HubDiscoverResult(
                    ok = true,
                    hub = hit.second,
                    oauthEnabled = false,
                    tailscaleSameUser = true,
                    tailscaleUser = "Letra Hu",
                ),
            )
        }

        override suspend fun authenticateViaTailscale(baseUrl: String, deviceName: String): DirectTokenAuthResult {
            val hub = endpointCatalog[baseUrl] ?: error("Unexpected tailscale auth endpoint: $baseUrl")
            return DirectTokenAuthResult(
                ok = true,
                accessToken = "tok_${hub.id}",
                user = OAuthUser(subject = "ts:${hub.id}", name = "Letra Hu"),
                fingerprint = if (hub.id == "hub_test_letra") "e".repeat(64) else "a".repeat(64),
                proof = "b".repeat(64),
                hub = hub,
                endpoints = listOf("https://192.168.31.213:64450", "https://100.127.91.124:64450"),
            )
        }

        override suspend fun redeemPairingCode(
            baseUrl: String,
            pairCode: String?,
            staticToken: String?,
            expectedFingerprint: String?,
            deviceName: String,
        ): DirectTokenAuthResult {
            val hub = endpointCatalog[baseUrl] ?: error("Unexpected pair endpoint: $baseUrl")
            return DirectTokenAuthResult(
                ok = true,
                accessToken = "tok_${hub.id}",
                user = OAuthUser(subject = "pair:${hub.id}", name = "Letra Hu"),
                fingerprint = expectedFingerprint ?: "f".repeat(64),
                proof = "c".repeat(64),
                hub = hub,
                endpoints = listOf(baseUrl),
            )
        }

        override suspend fun connectAndHello(wsUrl: String, token: String, platformName: String): HubHelloResult =
            delegate.connectAndHello(wsUrl, token, platformName).copy(
                protocolVersion = PROTOCOL_VERSION,
                endpoints = endpointsForHello,
            )

        override suspend fun subscribeSession(
            sessionId: String,
            afterSeq: Int,
            beforeSeq: Int?,
            aroundSeq: Int?,
            limit: Int?,
        ): StreamSubscribeResult {
            subscribedSessionIds.add(sessionId)
            return delegate.subscribeSession(sessionId, afterSeq, beforeSeq, aroundSeq, limit)
        }
    }

    @Test
    fun `pairing second host via tsnet from active Mac workspace never attributes local Mac directories or sessions to remote host`() = runTest {
        val localHub = HubInfo(
            id = "hub_5ed770f3550a",
            name = "letra-mbp-m5pro",
            role = HubRole.SLAVE,
            platform = PlatformType.DARWIN,
            version = "0.10.0",
        )
        val remoteHub = HubInfo(
            id = "hub_723edf786ba8",
            name = "test.letra.xin",
            role = HubRole.SLAVE,
            platform = PlatformType.DARWIN,
            version = "0.10.0",
        )
        val catalog = mapOf(
            "https://127.0.0.1:64450" to localHub,
            "https://127.0.0.1:55001" to remoteHub,
        )

        val localRunningSession = SessionMeta(
            id = "sess_local_mac_running",
            engineId = "agy",
            cwd = "/Users/bytedance/work/gecko/gecko_ex_app",
            title = "本机 Gecko 容器调试",
            state = SessionState.RUNNING,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 5,
        )
        val localIdleSession = SessionMeta(
            id = "sess_local_mac_lework",
            engineId = "claude",
            cwd = "/Users/bytedance/personal/lework",
            title = "本机 Lework 开发",
            state = SessionState.IDLE,
            createdAt = 1_100L,
            updatedAt = 2_100L,
            lastSeq = 3,
        )

        val remoteSession = SessionMeta(
            id = "sess_remote_letra_1",
            engineId = "claude",
            cwd = "/Users/letra/projects/homelab",
            title = "远端 Homelab 部署",
            state = SessionState.IDLE,
            createdAt = 1_500L,
            updatedAt = 2_500L,
            lastSeq = 2,
        )

        val localDelegate = FakeHubTransport().apply {
            customHubId = localHub.id
            customHubName = localHub.name
            customHubPlatform = localHub.platform
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList = mutableListOf(
                Workspace(id = "ws_mac_1", name = "lework", path = "/Users/bytedance/personal/lework", pinned = true),
                Workspace(id = "ws_mac_2", name = "gecko_ex_app", path = "/Users/bytedance/work/gecko/gecko_ex_app", pinned = true),
            )
            sessions = mutableListOf(localRunningSession, localIdleSession)
        }
        val remoteDelegate = FakeHubTransport().apply {
            customHubId = remoteHub.id
            customHubName = remoteHub.name
            customHubPlatform = remoteHub.platform
            customBaseUrl = "https://127.0.0.1:55001"
            workspacesList = mutableListOf(
                Workspace(id = "ws_remote_1", name = "homelab", path = "/Users/letra/projects/homelab", pinned = true),
            )
            sessions = mutableListOf(remoteSession)
        }

        val localTransport = RoutedEndpointTransport(
            delegate = localDelegate,
            endpointCatalog = catalog,
            endpointsForHello = listOf("https://127.0.0.1:64450"),
        )
        val remoteTransport = RoutedEndpointTransport(
            delegate = remoteDelegate,
            endpointCatalog = catalog,
            endpointsForHello = listOf("https://192.168.31.213:64450", "https://100.127.91.124:64450"),
        )

        JvmPlatformTestHooks.candidateUrls = listOf("https://127.0.0.1:64450")
        JvmPlatformTestHooks.savedToken = "tok_local_mac"
        JvmPlatformTestHooks.hostTokens[localHub.id] = "tok_local_mac"
        JvmPlatformTestHooks.tsnetAvailable = true
        JvmPlatformTestHooks.tsnetEnabled = true
        JvmPlatformTestHooks.tsnetStatus = MobileTsnetStatus(
            available = true,
            backendState = "Running",
            loginName = "letrahu99@gmail.com",
            peers = listOf(
                MobileTsnetPeer(
                    hostName = "lework-hub-letra-mbp-m5pro",
                    dnsName = "lework-hub-letra-mbp-m5pro.tail.ts.net",
                    tailscaleIp = "100.83.139.64",
                    os = "macOS",
                    online = true,
                    isLeworkNode = true,
                    localProxyUrl = "https://127.0.0.1:64450",
                ),
                MobileTsnetPeer(
                    hostName = "lework-hub-test-letra-xin",
                    dnsName = "lework-hub-test-letra-xin.tail.ts.net",
                    tailscaleIp = "100.127.91.124",
                    os = "macOS",
                    online = true,
                    isLeworkNode = true,
                    localProxyUrl = "https://127.0.0.1:55001",
                ),
            ),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = localTransport,
                transportFactory = { remoteTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()

            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals(localHub.id, store.state.value.effectiveActiveHostId)
            assertEquals(2, store.state.value.sessions.size)

            // Reproduce exact user flow: open "连接其他主机", search tsnet peers, select test.letra.xin
            store.preparePairAnotherHost()
            runCurrent()
            store.searchAndConnectViaTsnet()
            runCurrent()

            assertEquals(2, store.state.value.discoveredTsnetHubs.size)
            store.selectDiscoveredTsnetHub(remoteHub.id)
            runCurrent()

            val st = store.state.value
            assertTrue(st.hasEnteredWorkspace)
            assertEquals(remoteHub.id, st.effectiveActiveHostId)

            // 1. Remote host MUST ONLY own its own homelab workspace and session — NEVER /Users/bytedance/...!
            val remoteState = st.connectedHosts.getValue(remoteHub.id)
            assertEquals(listOf("/Users/letra/projects/homelab"), remoteState.workspaces.map { it.path })
            assertEquals(listOf("sess_remote_letra_1"), remoteState.sessions.map { it.id })
            assertEquals(listOf("/Users/letra/projects/homelab"), st.workspaces.map { it.path })
            assertEquals(listOf("sess_remote_letra_1"), st.sessions.map { it.id })

            // 2. Local Mac host MUST remain CONNECTED in the multi-host pool with all local directories & sessions!
            val localState = st.connectedHosts.getValue(localHub.id)
            assertEquals(HostConnectionPhase.CONNECTED, localState.phase)
            assertEquals(
                listOf("/Users/bytedance/personal/lework", "/Users/bytedance/work/gecko/gecko_ex_app"),
                localState.workspaces.map { it.path },
            )
            assertEquals(
                listOf("sess_local_mac_running", "sess_local_mac_lework"),
                localState.sessions.map { it.id },
            )

            // 3. Unified sidebar project groups MUST strictly attribute /Users/bytedance/... to local Mac!
            val groups = st.sidebarProjectGroups(excludePinned = false, excludeFloatingWaiting = false)
            val remoteGroups = groups.filter { it.hostId == remoteHub.id }
            val localGroups = groups.filter { it.hostId == localHub.id }
            assertEquals(listOf("/Users/letra/projects/homelab"), remoteGroups.map { it.fullPath })
            assertTrue(remoteGroups.none { it.fullPath.startsWith("/Users/bytedance") })
            assertEquals(
                setOf("/Users/bytedance/personal/lework", "/Users/bytedance/work/gecko/gecko_ex_app"),
                localGroups.map { it.fullPath }.toSet(),
            )

            // 4. Local Mac's running session must NEVER be subscribed on remoteTransport!
            assertFalse("sess_local_mac_running" in remoteTransport.subscribedSessionIds)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `redeeming pairing link for second host from draft screen preserves first host workspaces and sessions`() = runTest {
        val localHub = HubInfo(
            id = "hub_local_mac",
            name = "Local Mac",
            role = HubRole.SLAVE,
            platform = PlatformType.DARWIN,
            version = "0.10.0",
        )
        val devboxHub = HubInfo(
            id = "hub_devbox",
            name = "devbox-cn",
            role = HubRole.SLAVE,
            platform = PlatformType.LINUX,
            version = "0.10.0",
        )
        val catalog = mapOf(
            "https://127.0.0.1:64450" to localHub,
            "https://10.37.34.14:64451" to devboxHub,
        )

        val localDelegate = FakeHubTransport().apply {
            customHubId = localHub.id
            customHubName = localHub.name
            customHubPlatform = localHub.platform
            customBaseUrl = "https://127.0.0.1:64450"
            workspacesList = mutableListOf(
                Workspace(id = "ws_mac", name = "lework", path = "/Users/bytedance/personal/lework", pinned = true),
            )
            sessions = mutableListOf(
                SessionMeta(
                    id = "sess_mac_1",
                    engineId = "agy",
                    cwd = "/Users/bytedance/personal/lework",
                    title = "Mac 任务",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 2_000L,
                    lastSeq = 1,
                ),
            )
        }
        val devboxDelegate = FakeHubTransport().apply {
            customHubId = devboxHub.id
            customHubName = devboxHub.name
            customHubPlatform = devboxHub.platform
            customBaseUrl = "https://10.37.34.14:64451"
            workspacesList = mutableListOf(
                Workspace(id = "ws_devbox", name = "gecko", path = "/data00/home/huxingqiu.99/work/gecko", pinned = true),
            )
            sessions = mutableListOf(
                SessionMeta(
                    id = "sess_devbox_1",
                    engineId = "claude",
                    cwd = "/data00/home/huxingqiu.99/work/gecko",
                    title = "Devbox 任务",
                    state = SessionState.IDLE,
                    createdAt = 1_200L,
                    updatedAt = 2_200L,
                    lastSeq = 1,
                ),
            )
        }

        val localTransport = RoutedEndpointTransport(localDelegate, catalog, listOf("https://127.0.0.1:64450"))
        val devboxTransport = RoutedEndpointTransport(devboxDelegate, catalog, listOf("https://10.37.34.14:64451"))

        JvmPlatformTestHooks.candidateUrls = listOf("https://127.0.0.1:64450")
        JvmPlatformTestHooks.savedToken = "tok_local"
        JvmPlatformTestHooks.hostTokens[localHub.id] = "tok_local"

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = localTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()
            store.startNewDraftSession()
            runCurrent()

            store.preparePairAnotherHost()
            runCurrent()

            val fp = "d".repeat(64)
            val pairJson = """{"v":1,"url":"https://10.37.34.14:64451","code":"PAIR123","fp":"$fp","name":"devbox-cn"}"""
            val pairLink = "lework://pair?d=${Base64.UrlSafe.encode(pairJson.encodeToByteArray()).trimEnd('=')}"
            store.redeemPairingInput(pairLink)
            runCurrent()

            val st = store.state.value
            assertTrue(st.hasEnteredWorkspace)
            assertEquals(devboxHub.id, st.effectiveActiveHostId)
            assertEquals(
                listOf("/data00/home/huxingqiu.99/work/gecko"),
                st.connectedHosts.getValue(devboxHub.id).workspaces.map { it.path },
            )
            assertEquals(
                listOf("sess_devbox_1"),
                st.connectedHosts.getValue(devboxHub.id).sessions.map { it.id },
            )
            assertEquals(
                listOf("/Users/bytedance/personal/lework"),
                st.connectedHosts.getValue(localHub.id).workspaces.map { it.path },
            )
            assertEquals(
                listOf("sess_mac_1"),
                st.connectedHosts.getValue(localHub.id).sessions.map { it.id },
            )
        } finally {
            storeScope.cancel()
        }
    }
}
