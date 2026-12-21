package dev.lework

import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.test.*
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.OAuthPollResponse
import dev.lework.protocol.OAuthStartResult
import dev.lework.protocol.OAuthUser
import dev.lework.security.HubTrust
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MobileOAuthLoginTest {
    @BeforeTest
    @AfterTest
    fun reset() {
        JvmPlatformTestHooks.reset()
        HubTrust.resetForTests()
    }

    @Test
    fun pairingOffersFeishuWithoutOpeningItUntilTappedAndCanReturnToDraft() = runDesktopComposeUiTest(width = 360, height = 740) {
        val transport = FakeHubTransport()
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, transport) }
            ConsoleApp(externalStore = store)
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle { store.updateSessionDraft("继续编辑") }
        onNodeWithTag("topbar_btn_menu").performClick()
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        onNodeWithTag("host_switcher_btn_connect_other").performClick()
        onNodeWithTag("auth_btn_oauth").assertIsDisplayed().assertTextContains("飞书登录")
            .assertTextContains("TestMacBook", substring = true)
        assertNull(store.state.value.oauthChallenge)
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
        onNodeWithTag("auth_btn_oauth").performClick()
        assertEquals(listOf("https://applink.feishu.cn/client/web_url/open?mode=window"), JvmPlatformTestHooks.openedUrls)
        onNodeWithText("在浏览器中打开授权页", substring = true).assertIsDisplayed()
        onNodeWithTag("auth_btn_return_workspace").performClick()
        runOnIdle {
            assertTrue(store.state.value.hasEnteredWorkspace)
            assertNull(store.state.value.oauthChallenge)
            assertEquals("继续编辑", store.state.value.activeDraftText)
        }
    }

    @Test
    fun onlyOffersAdvertisedHostsAndDeduplicatesAddressesWithoutBypassingPins() = runTest {
        val fake = FakeHubTransport()
        val trusted = "b".repeat(64)
        val starts = mutableListOf<String>()
        val transport = object : HubTransport by fake {
            override suspend fun probeDirectEndpoint(baseUrl: String, timeoutMs: Long): DiscoveredEndpoint {
                val ep = requireNotNull(fake.discoverIntranetHub(listOf(baseUrl)))
                val id = when (baseUrl) {
                    "https://new.local:64450" -> "unpaired"
                    "https://office.local:64450", "https://relay.local:64450" -> "office"
                    else -> "disabled"
                }
                return ep.copy(discover = ep.discover.copy(hub = ep.discover.hub.copy(id = id), oauthEnabled = id != "disabled"))
            }

            override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult {
                starts += baseUrl
                return fake.startOAuthDeviceFlow(baseUrl)
            }
        }
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        HubTrust.resetForTests(setOf(trusted))
        HubTrust.recordObserved("office.local", 64450, trusted)
        store.preparePairAnotherHost()
        runCurrent()
        assertTrue(store.state.value.oauthLoginHosts.isEmpty())
        JvmPlatformTestHooks.setBonjourUrls(listOf("new.local", "relay.local", "office.local"))
        runCurrent()
        val hosts = store.state.value.oauthLoginHosts
        assertEquals(2, hosts.size)
        assertTrue(hosts.single { it.hub.id == "unpaired" }.requiresPairing)
        assertEquals("https://office.local:64450", hosts.single { it.hub.id == "office" }.baseUrl)
        store.selectOAuthLoginHost("unpaired")
        runCurrent()
        assertTrue(starts.isEmpty())
        store.selectOAuthLoginHost("office")
        store.selectOAuthLoginHost("office")
        runCurrent()
        assertEquals(listOf("https://office.local:64450"), starts)
        assertEquals("office", store.state.value.hub?.id)
        assertEquals(ConnectionStatus.NEEDS_AUTH, store.state.value.connectionStatus)
    }

    @Test
    fun successfulLoginKeepsTheOriginalHostAndSavesTheNewTokenForTheSelectedHost() = runTest {
        val current = FakeHubTransport()
        val office = FakeHubTransport().apply {
            customHubId = "office"
            customHubName = "Office"
            customBaseUrl = "https://office.local:64450"
        }
        val polls = mutableListOf<String>()
        val transport = object : HubTransport by current {
            override suspend fun probeDirectEndpoint(baseUrl: String, timeoutMs: Long): DiscoveredEndpoint? =
                if (baseUrl == office.customBaseUrl) office.discoverIntranetHub(listOf(baseUrl)) else null

            override suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse {
                polls += baseUrl
                return OAuthPollResponse("ok", user = OAuthUser(name = "Office user"), accessToken = "office-token")
            }
        }
        val store = ConsoleStore(backgroundScope, transport, transportFactory = { office })
        store.bootstrapOrConnect()
        runCurrent()
        val originalToken = JvmPlatformTestHooks.hostTokens.getValue(current.hubInfo.id)
        JvmPlatformTestHooks.setBonjourUrls(listOf("office.local"))
        store.preparePairAnotherHost()
        runCurrent()
        store.selectOAuthLoginHost("office")
        advanceTimeBy(2_001L)
        runCurrent()
        assertEquals(listOf("https://office.local:64450"), polls)
        assertTrue(store.state.value.hasEnteredWorkspace)
        assertEquals("office", store.state.value.activeHostId)
        assertEquals("Office user", store.state.value.authUserName)
        assertEquals("office-token", JvmPlatformTestHooks.hostTokens["office"])
        assertEquals(originalToken, JvmPlatformTestHooks.hostTokens[current.hubInfo.id])
        assertTrue(current.hubInfo.id in store.state.value.connectedHosts)
    }

    @Test
    fun failedInitialAuthorizationCanRetryWithoutRestartingDiscovery() = runTest {
        JvmPlatformTestHooks.savedToken = null
        val fake = FakeHubTransport()
        var attempts = 0
        val transport = object : HubTransport by fake {
            override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult {
                if (++attempts == 1) error("temporarily unavailable")
                return fake.startOAuthDeviceFlow(baseUrl)
            }
        }
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        assertFalse(store.state.value.oauthStarting)
        assertNull(store.state.value.oauthChallenge)
        assertTrue(store.state.value.authStatusText.contains("重试"))
        store.launchOAuthApp()
        store.launchOAuthApp()
        runCurrent()
        assertEquals(2, attempts)
        assertNotNull(store.state.value.oauthChallenge)
        assertEquals(1, JvmPlatformTestHooks.openedUrls.size)
    }

    @Test
    fun timeoutStopsLoadingAndRetryStillValidatesFeishuLinks() = runTest {
        JvmPlatformTestHooks.savedToken = null
        val fake = FakeHubTransport()
        var attempts = 0
        val transport = object : HubTransport by fake {
            override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult {
                if (++attempts == 1) withTimeout(100L) { awaitCancellation() }
                return fake.startOAuthDeviceFlow(baseUrl).copy(
                    appLaunchUrl = "https://example.org/authorize",
                    verifyUrl = "https://example.org/verify",
                )
            }
        }
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        assertTrue(store.state.value.oauthStarting)
        advanceTimeBy(101L)
        runCurrent()
        assertFalse(store.state.value.oauthStarting)
        assertTrue(store.state.value.authStatusText.contains("超时"))
        store.launchOAuthApp()
        runCurrent()
        assertEquals(2, attempts)
        store.openOAuthBrowserFallback()
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
    }

    @Test
    fun cancellingWhileWaitingForAuthorizationNeverLaunchesFeishu() = runTest {
        val fake = FakeHubTransport()
        val gate = CompletableDeferred<Unit>()
        val transport = object : HubTransport by fake {
            override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult {
                gate.await()
                return fake.startOAuthDeviceFlow(baseUrl)
            }
        }
        val store = ConsoleStore(backgroundScope, transport)
        store.bootstrapOrConnect()
        runCurrent()
        store.preparePairAnotherHost()
        runCurrent()
        store.selectOAuthLoginHost(fake.hubInfo.id)
        runCurrent()
        assertTrue(store.state.value.oauthStarting)
        store.cancelPairAnotherHost()
        gate.complete(Unit)
        runCurrent()
        assertTrue(store.state.value.hasEnteredWorkspace)
        assertFalse(store.state.value.oauthStarting)
        assertTrue(JvmPlatformTestHooks.openedUrls.isEmpty())
    }
}
