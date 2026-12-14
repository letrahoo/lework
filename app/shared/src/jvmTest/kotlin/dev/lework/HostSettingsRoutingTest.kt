package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import dev.lework.ui.desktop.forSettingsHost
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class HostSettingsRoutingTest {
    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun cleanup() = JvmPlatformTestHooks.reset()

    @Test
    fun backgroundSettingsKeepWorkspaceAndDraftAndRejectUnknownTargets() = runTest {
        val local = FakeHubTransport().apply {
            customHubId = "local"
            browserState = BrowserStateResult()
        }
        val remote = FakeHubTransport().apply {
            customHubId = "remote"
            customHubName = "DevBox"
            customCapabilities = listOf(BROWSER_CAPABILITY, HUB_SELF_UPDATE_CAPABILITY)
            browserState = BrowserStateResult()
        }
        val gate = CompletableDeferred<Unit>()
        val transport = object : HubTransport by remote {
            override suspend fun selectBrowser(enabled: Boolean, providerId: String?): BrowserStateResult {
                gate.await()
                return remote.selectBrowser(enabled, providerId)
            }

            override suspend fun fetchHubUpdateStatus() = HubUpdateStatus(true, currentVersion = "0.11.1")
            override suspend fun configureHubUpdate(autoUpdateOnIdle: Boolean) =
                fetchHubUpdateStatus().copy(autoUpdateOnIdle = autoUpdateOnIdle)
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, local, transportFactory = { transport })
            store.bootstrapOrConnect()
            runCurrent()
            assertTrue(store.connectAdditionalHost("remote", "https://devbox:64450", "remote-token", activateAfterConnect = false))
            runCurrent()
            store.updateSessionDraft("本机未发送的草稿")
            val original = store.state.value
            assertEquals("local", original.effectiveActiveHostId)
            val actions = store.hostServices
            actions.selectBrowser("remote", true, "ego")
            assertTrue(store.state.value.forSettingsHost("remote").browserBusy)
            assertFalse(store.state.value.browserBusy)
            actions.upsertProvider("remote", ProviderConfigInput(name = "Only DevBox", baseUrl = "https://example.org")) {}
            store.configureHubAutoUpdate("remote", enabled = true)
            runCurrent()
            val updated = store.state.value
            assertEquals("Only DevBox", remote.upsertedProviders.single().name)
            assertTrue(local.upsertedProviders.isEmpty())
            assertTrue(updated.forSettingsHost("remote").externalProviders.any { it.name == "Only DevBox" })
            assertTrue(updated.hubUpdateStateFor("remote").status?.autoUpdateOnIdle == true)
            assertNull(updated.activeHubUpdateState.status)
            assertEquals(original.providers, updated.providers)
            assertEquals(original.engines, updated.engines)
            assertEquals(original.selectedModelId, updated.selectedModelId)
            assertNull(updated.providerActionNotice)
            remote.probeProviderHandler = { _, _ -> error("DevBox offline") }
            actions.refreshProviders("remote", null)
            runCurrent()
            assertEquals("DevBox offline", store.state.value.forSettingsHost("remote").providerActionError)
            assertNull(store.state.value.providerActionError)
            actions.selectBrowser("unknown", true, "ego")
            actions.removeProvider("unknown", "test")
            store.configureHubAutoUpdate("unknown", enabled = true)
            gate.complete(Unit)
            runCurrent()
            val result = store.state.value
            assertTrue(local.selectBrowserCalls.isEmpty())
            assertTrue(local.removedProviderIds.isEmpty())
            assertTrue(remote.removedProviderIds.isEmpty())
            assertEquals(1, remote.selectBrowserCalls.size)
            assertFalse(result.activeBrowserState!!.enabled)
            assertNull(result.browserActionNotice)
            assertTrue(result.forSettingsHost("remote").activeBrowserState!!.enabled)
            assertFalse(result.forSettingsHost("remote").browserBusy)
            assertEquals("local", result.effectiveActiveHostId)
            assertEquals(original.activeSessionId, result.activeSessionId)
            assertEquals("本机未发送的草稿", result.activeDraftText)
            assertEquals(0, remote.subscribeSessionCount)
        } finally {
            scope.cancel()
        }
    }
}
