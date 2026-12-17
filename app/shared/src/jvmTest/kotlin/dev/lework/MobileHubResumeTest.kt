package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubRpcClient
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MobileHubResumeTest {
    private val hub = FakeHubTransport()
    private var helloCount = 0
    private var hangNextHello = false
    private var helloDelayMs = 0L
    private var hangNextList = false

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private fun TestScope.connectedStore(): ConsoleStore {
        val transport = object : HubTransport by hub {
            override suspend fun listSessions(engineId: String?): List<SessionMeta> {
                if (hangNextList) {
                    hangNextList = false
                    awaitCancellation()
                }
                return hub.listSessions(engineId)
            }

            override suspend fun connectAndHello(wsUrl: String, token: String, platformName: String): HubHelloResult {
                helloCount++
                if (hangNextHello) {
                    hangNextHello = false
                    awaitCancellation()
                }
                delay(helloDelayMs)
                return hub.connectAndHello(wsUrl, token, platformName)
            }
        }
        val store = ConsoleStore(backgroundScope + UnconfinedTestDispatcher(testScheduler), transport)
        store.bootstrapOrConnect()
        runCurrent()
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        store.updateSessionDraft("还没发出")
        return store
    }

    @Test
    fun healthySocketCatchesUpWithoutReconnecting() = runTest {
        val sid = "host:agy:resume"
        hub.sessions.add(
            SessionMeta(
                id = sid, engineId = "agy", cwd = "/workspace", title = "继续",
                state = SessionState.IDLE, createdAt = 1L, updatedAt = 1L, lastSeq = 0,
            ),
        )
        hub.sessionEventsMap[sid] = mutableListOf(AgentEvent.UserMessage(0, sid, 1L, "u", "开始"))
        val store = connectedStore()
        store.selectSession(sid)
        runCurrent()
        store.updateSessionDraft("继续写")
        JvmPlatformTestHooks.setForeground(false)
        advanceTimeBy(240_000)
        hub.sessionEventsMap.getValue(sid).add(AgentEvent.AssistantDelta(1, sid, 2L, "a", "已完成"))
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()

        assertEquals(1, helloCount)
        assertEquals(1, store.state.value.activeTranscript.lastSeq)
        assertEquals("继续写", store.state.value.activeDraftText)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
    }

    @Test
    fun halfOpenSocketTimesOutAndRecoversWithoutAnotherForegroundEvent() = runTest {
        val store = connectedStore()
        JvmPlatformTestHooks.setForeground(false)
        hangNextList = true
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertTrue(!hangNextList)
        advanceTimeBy(2_500)

        assertEquals(2, helloCount)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        assertEquals("还没发出", store.state.value.activeDraftText)
    }

    @Test
    fun cancelledSocketChannelStillRecoversWhenTheCallerIsActive() = runTest {
        val store = connectedStore()
        hub.listSessionsException = CancellationException("Channel was cancelled")
        helloDelayMs = 50
        store.verifyAndResumeForegroundSession()
        runCurrent()
        hub.listSessionsException = null
        advanceTimeBy(100)

        assertEquals(2, helloCount)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
    }

    @Test
    fun stalledReconnectReleasesTheRetryLoop() = runTest {
        val store = connectedStore()
        JvmPlatformTestHooks.setForeground(false)
        hub.emitDisconnected()
        hangNextHello = true
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(ConnectionStatus.RECONNECTING, store.state.value.connectionStatus)
        advanceTimeBy(12_000)

        assertEquals(3, helloCount)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        assertEquals("还没发出", store.state.value.activeDraftText)
    }

    @Test
    fun sendingDuringWakeSharesTheConnectionAttempt() = runTest {
        val store = connectedStore()
        JvmPlatformTestHooks.setForeground(false)
        hub.emitDisconnected()
        helloDelayMs = 500
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        store.sendPrompt("稍后发送")
        advanceTimeBy(1_000)

        assertEquals(2, helloCount)
        assertEquals(listOf("稍后发送"), hub.sentPrompts.map { it.second })
    }

    @Test
    fun recoveryWaitsForTheOriginalHubWhenOnlyAnotherHostIsReachable() = runTest {
        val store = connectedStore()
        JvmPlatformTestHooks.setForeground(false)
        hub.emitDisconnected()
        hub.customHubId = "other"
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(ConnectionStatus.RECONNECTING, store.state.value.connectionStatus)
        assertEquals(1, helloCount)
        assertEquals(hub.hubInfo.id, store.state.value.hub?.id)

        hub.customHubId = null
        advanceTimeBy(4_000)
        assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
        assertEquals("还没发出", store.state.value.activeDraftText)
    }

    @Test
    fun cancellingDiscoveryStopsListeningForNewAddresses() = runTest {
        val addresses = MutableStateFlow(emptyList<String>())
        val client = HubRpcClient(backgroundScope)
        val attempt = launch { client.discoverIntranetHub(emptyList(), addresses) }
        runCurrent()
        assertEquals(1, addresses.subscriptionCount.value)
        attempt.cancel()
        runCurrent()
        assertEquals(0, addresses.subscriptionCount.value)
    }

    @Test
    fun logoutCancelsPendingProbeWithoutStartingAReconnect() = runTest {
        val store = connectedStore()
        hangNextList = true
        store.verifyAndResumeForegroundSession()
        runCurrent()
        store.logout()
        advanceTimeBy(15_000)

        assertEquals(1, helloCount)
        assertEquals(ConnectionStatus.NEEDS_AUTH, store.state.value.connectionStatus)
    }
}
