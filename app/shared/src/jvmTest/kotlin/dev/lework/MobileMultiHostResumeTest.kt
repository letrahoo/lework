package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubStatusResult
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.HostConnectionPhase
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MobileMultiHostResumeTest {
    private val first = FakeHubTransport().apply { customBaseUrl = "https://192.168.1.2:64450" }
    private val second = FakeHubTransport().apply {
        customHubId = "second"
        customBaseUrl = "https://127.0.0.1:48001"
        sessions.add(
            SessionMeta(
                id = "s", engineId = "claude", cwd = "/workspace", title = "继续",
                state = SessionState.IDLE, createdAt = 1L, updatedAt = 1L, lastSeq = 0,
            ),
        )
        sessionEventsMap["s"] = mutableListOf(AgentEvent.UserMessage(0, "s", 1L, "u", "开始"))
    }
    private var stallDiscovery = false
    private var stallStatus = false
    private var helloDelay = 0L
    private var helloCount = 0
    private val active = object : HubTransport by second {
        override suspend fun discoverIntranetHub(
            candidates: List<String>,
            dynamicCandidates: StateFlow<List<String>>?,
            waitWindowMs: Long,
            preferredHubId: String?,
        ): DiscoveredEndpoint? {
            // The selected host is reachable through its local forwarder only.
            if (second.customBaseUrl !in candidates) return null
            if (stallDiscovery) {
                stallDiscovery = false
                awaitCancellation()
            }
            return second.discoverIntranetHub(candidates, dynamicCandidates, waitWindowMs, preferredHubId)
        }

        override suspend fun connectAndHello(wsUrl: String, token: String, platformName: String): HubHelloResult {
            helloCount++
            delay(helloDelay)
            return second.connectAndHello(wsUrl, token, platformName)
        }

        override suspend fun fetchStatus(): HubStatusResult {
            if (stallStatus) {
                stallStatus = false
                awaitCancellation()
            }
            return second.fetchStatus()
        }
    }

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private suspend fun TestScope.sleepWithTwoHosts(): ConsoleStore {
        val store = ConsoleStore(backgroundScope + UnconfinedTestDispatcher(testScheduler), first) { active }
        store.bootstrapOrConnect()
        runCurrent()
        assertTrue(store.connectAdditionalHost("second", second.customBaseUrl!!, "second-token"))
        JvmPlatformTestHooks.setBonjourUrls(listOf(first.customBaseUrl!!, second.customBaseUrl!!))
        store.selectSession("s", hostId = "second")
        runCurrent()
        store.updateSessionDraft("未发送")
        assertEquals(2, store.state.value.onlineHostCount)
        JvmPlatformTestHooks.setForeground(false)
        first.emitDisconnected()
        second.emitDisconnected()
        runCurrent()
        assertEquals(0, store.state.value.onlineHostCount)
        second.sessionEventsMap.getValue("s").add(AgentEvent.AssistantDelta(1, "s", 2L, "a", "已完成"))
        return store
    }

    private fun assertRestored(store: ConsoleStore) {
        val state = store.state.value
        assertEquals(ConnectionStatus.CONNECTED, state.connectionStatus)
        assertEquals(2, state.onlineHostCount)
        assertEquals("second", state.effectiveActiveHostId)
        assertEquals("s", state.activeSessionId)
        assertEquals(1, state.activeTranscript.lastSeq)
        assertEquals("未发送", state.activeDraftText)
        assertTrue(first.sentPrompts.isEmpty() && second.sentPrompts.isEmpty())
        assertNull(state.turnRecoveryBanner)
    }

    @Test
    fun reachableHostRecoversWhileSelectedHostIsStillUnavailable() = runTest {
        val store = sleepWithTwoHosts()
        second.discoverNullRemaining = 2
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        assertEquals(ConnectionStatus.RECONNECTING, store.state.value.connectionStatus)
        assertEquals(HostConnectionPhase.CONNECTED, store.state.value.connectedHosts[first.hubInfo.id]?.phase)
        assertEquals("second", store.state.value.effectiveActiveHostId)
        advanceTimeBy(8_000)
        assertRestored(store)
    }

    @Test
    fun staleDiscoveryCannotBlockTheNextWake() = runTest {
        val store = sleepWithTwoHosts()
        stallDiscovery = true
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        assertRestored(store)
    }

    @Test
    fun stuckDiscoveryIsReplacedWithoutAnotherLifecycleOrNetworkEvent() = runTest {
        val store = sleepWithTwoHosts()
        stallDiscovery = true
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(30_000)
        assertRestored(store)
        assertEquals(2, helloCount)
    }

    @Test
    fun logoutStopsBothRecoveryJobs() = runTest {
        val store = sleepWithTwoHosts()
        stallDiscovery = true
        first.connectHelloException = IllegalStateException("offline")
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        store.logout()
        first.connectHelloException = null
        advanceTimeBy(40_000)
        assertTrue(store.state.value.connectedHosts.isEmpty())
        assertEquals(ConnectionStatus.NEEDS_AUTH, store.state.value.connectionStatus)
        assertEquals(1, helloCount)
    }

    @Test
    fun backgroundRediscoveryNeverAcceptsAnotherHub() = runTest {
        val store = sleepWithTwoHosts()
        first.customHubId = "different"
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        assertEquals(1, store.state.value.onlineHostCount)
        assertTrue("different" !in store.state.value.connectedHosts)
        first.customHubId = null
        advanceTimeBy(4_000)
        assertRestored(store)
    }

    @Test
    fun hungStatusAfterHelloCannotBlockFutureRetries() = runTest {
        val store = sleepWithTwoHosts()
        stallStatus = true
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(15_000)
        assertRestored(store)
    }

    @Test
    fun repeatedPathChangesDoNotStarveTheHandshake() = runTest {
        val store = sleepWithTwoHosts()
        helloDelay = 1_500
        JvmPlatformTestHooks.setForeground(true)
        repeat(5) {
            JvmPlatformTestHooks.bumpNetworkEpoch()
            advanceTimeBy(1_000)
        }
        assertRestored(store)
        assertEquals(2, helloCount)
    }

    @Test
    fun secondaryHostRediscoversChangedAddressAndRetriesAfterFailure() = runTest {
        val store = sleepWithTwoHosts()
        first.customBaseUrl = "https://127.0.0.1:49002"
        JvmPlatformTestHooks.setBonjourUrls(listOf(first.customBaseUrl!!, second.customBaseUrl!!))
        first.connectHelloException = IllegalStateException("Network is waking up")
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        first.connectHelloException = null
        advanceTimeBy(7_000)
        assertRestored(store)
        assertEquals(first.customBaseUrl, store.state.value.connectedHosts[first.hubInfo.id]?.baseUrl)
    }

    @Test
    fun cancelledSecondarySocketDoesNotStopItsRetryLoop() = runTest {
        val store = sleepWithTwoHosts()
        first.connectHelloException = CancellationException("Channel was cancelled")
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        assertEquals(1, store.state.value.onlineHostCount)
        first.connectHelloException = null
        advanceTimeBy(4_000)
        assertRestored(store)
    }

    @Test
    fun changingHostsDuringRecoveryKeepsBothConnectionsAndTheOriginalDraft() = runTest {
        val store = sleepWithTwoHosts()
        stallDiscovery = true
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(100)
        store.switchDraftTargetHost(first.hubInfo.id)
        advanceTimeBy(5_000)
        assertEquals(first.hubInfo.id, store.state.value.effectiveActiveHostId)
        assertEquals(2, store.state.value.onlineHostCount)
        store.selectSession("s", hostId = "second")
        runCurrent()
        assertRestored(store)
    }

    @Test
    fun unreachableSecondaryHostKeepsLookingBeyondInitialBackoff() = runTest {
        val store = sleepWithTwoHosts()
        first.discoverNullRemaining = 6
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(125_000)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        assertEquals(1, store.state.value.onlineHostCount)
        advanceTimeBy(60_000)
        assertRestored(store)
    }

    @Test
    fun validHostTokenSurvivesAMissingLegacyToken() = runTest {
        val store = sleepWithTwoHosts()
        JvmPlatformTestHooks.savedToken = null
        JvmPlatformTestHooks.setForeground(true)
        advanceTimeBy(1_000)
        assertRestored(store)
    }
}
