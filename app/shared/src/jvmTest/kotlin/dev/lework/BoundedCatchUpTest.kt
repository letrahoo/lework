package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.StreamSubscribeResult
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class BoundedCatchUpTest {
    @Test
    fun reconnectTailCanPageBackAcrossMissingEvents() = runTest {
        JvmPlatformTestHooks.reset()
        val base = FakeHubTransport()
        val sid = "photos"
        fun user(seq: Int) = AgentEvent.UserMessage(seq, sid, 1000L + seq, "u$seq", "图片 $seq")
        for (id in listOf(sid, "other")) {
            base.sessions.add(SessionMeta(
                id = id, engineId = "agy", cwd = "/workspace", title = id, state = SessionState.IDLE,
                createdAt = 1000L, updatedAt = 1000L, lastSeq = 0,
            ))
        }
        base.sessionEventsMap[sid] = mutableListOf(user(0))
        val transport = object : HubTransport by base {
            override suspend fun subscribeSession(
                sessionId: String, afterSeq: Int, beforeSeq: Int?, aroundSeq: Int?, limit: Int?,
            ): StreamSubscribeResult {
                val snap = base.subscribeSession(sessionId, afterSeq, beforeSeq, aroundSeq, limit)
                if (sessionId != sid || afterSeq != 0 || snap.events.size < 2) return snap
                return snap.copy(events = listOf(user(2)), truncated = true, earliestSeq = 2, hasMoreBefore = true)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()
            assertEquals(0, store.state.value.activeTranscript.lastSeq)
            store.selectSession("other")
            runCurrent()
            base.sessionEventsMap[sid]!!.addAll(listOf(user(1), user(2)))
            store.selectSession(sid)
            runCurrent()
            assertTrue(store.state.value.activeTranscript.hasMoreBefore)
            assertEquals(2, store.state.value.activeTranscript.earliestSeq)
            store.loadOlderHistory()
            runCurrent()
            assertEquals(listOf("u0", "u1", "u2"), store.state.value.activeTranscript.items.map { it.id })
        } finally {
            scope.cancel()
            JvmPlatformTestHooks.reset()
        }
    }
}
