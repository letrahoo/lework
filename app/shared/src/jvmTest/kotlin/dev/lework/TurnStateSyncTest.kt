package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TurnStateSyncTest {
    private val idle = SessionMeta(
        id = "sess_turn", engineId = "codex", cwd = "/workspace/lework", title = "Turn",
        state = SessionState.IDLE, createdAt = 100L, updatedAt = 100L, lastSeq = 0,
        source = SessionSource.HUB,
    )
    private val sid = idle.id
    private val start = AgentEvent.SessionStateChanged(1, sid, 200L, SessionState.RUNNING)
    private val done = AgentEvent.TurnDone(4, sid, 400L, "t1", "end_turn")

    @Test
    fun liveEventsRepairMissedNotificationsAndIgnoreDelayedUpdates() = runTest {
        JvmPlatformTestHooks.reset()
        val transport = FakeHubTransport()
        transport.sessions.add(idle)
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()
            transport.emitEvent(start)
            runCurrent()
            assertEquals(SessionState.RUNNING, store.state.value.activeSession?.state)
            assertEquals(200L, store.state.value.activeSession?.turnStartedAt)
            transport.emitSessionUpdate(idle)
            runCurrent()
            assertEquals(SessionState.RUNNING, store.state.value.activeSession?.state)

            transport.emitEvent(AgentEvent.SessionStateChanged(2, sid, 220L, SessionState.WAITING_PERMISSION))
            transport.emitEvent(AgentEvent.PermissionRequested(3, sid, 230L, "perm_test", title = "Test", options = emptyList()))
            runCurrent()
            assertEquals(1, store.state.value.activeTranscript.pendingPermissions.size)
            transport.emitEvent(done)
            runCurrent()
            assertEquals(SessionState.IDLE, store.state.value.activeSession?.state)
            assertNull(store.state.value.activeSession?.turnStartedAt)
            assertTrue(store.state.value.activeTranscript.pendingPermissions.isEmpty())

            transport.emitSessionUpdate(idle.applyTurnEvent(start))
            runCurrent()
            assertEquals(SessionState.IDLE, store.state.value.activeSession?.state)
            val next = start.copy(seq = 5, ts = 500L)
            transport.emitEvent(next)
            transport.emitEvent(done)
            runCurrent()
            val state = store.state.value
            assertEquals(SessionState.RUNNING, state.activeSession?.state)
            assertEquals(500L, state.activeSession?.turnStartedAt)
            assertEquals(state.activeSession, state.connectedHosts[state.effectiveActiveHostId]?.sessions?.first { it.id == sid })
        } finally {
            scope.cancel()
            JvmPlatformTestHooks.reset()
        }
    }

    @Test
    fun acknowledgedPromptWithoutEitherStartNotificationRecoversWithoutResending() = runTest {
        JvmPlatformTestHooks.reset()
        val transport = FakeHubTransport()
        transport.sessions.add(idle)
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()
            store.sendPrompt("continue")
            runCurrent()
            transport.sessions[0] = idle.applyTurnEvent(start)
            transport.sessionEventsMap[sid] = mutableListOf(start)
            advanceTimeBy(600L)
            runCurrent()
            assertEquals(SessionState.RUNNING, store.state.value.activeSession?.state)
            assertEquals(listOf(sid to "continue"), transport.sentPrompts)
        } finally {
            scope.cancel()
            JvmPlatformTestHooks.reset()
        }
    }

    @Test
    fun staleSnapshotsCannotStartOrStopAnotherTurnButRestartMayResetSequence() {
        val running = idle.applyTurnEvent(start)
        val finished = running.applyTurnEvent(done)
        assertEquals(running, idle.reconcileSnapshot(idle, running))
        assertEquals(finished, running.reconcileSnapshot(running, finished))
        assertEquals(listOf(finished), listOf(running).reconcileSnapshots(listOf(running), listOf(finished)))
        assertEquals(idle, idle.reconcileSnapshot(finished, finished))
        assertEquals(running, running.applyTurnEvent(done.copy(sessionId = "other")))
        assertEquals(finished, finished.applyTurnEvent(start))
    }

    @Test
    fun cancelledAndCompletedHistoryNeverKeepsAnOldApproval() {
        val request = AgentEvent.PermissionRequested(3, sid, 230L, "perm_old", title = "Test", options = emptyList())
        val concurrent = request.copy(seq = 6, requestId = "perm_next")
        val pending = SessionTranscript(pendingPermissions = listOf(request, concurrent))
        assertEquals(listOf(concurrent), pending.clearFinishedPermissions(idle.applyTurnEvent(done)).pendingPermissions)
        assertEquals(pending, pending.clearFinishedPermissions(idle.applyTurnEvent(start)))
        for (end in listOf(done, done.copy(stopReason = "cancelled"), start.copy(seq = 4, state = SessionState.IDLE))) {
            val events = listOf(start, request, end, start.copy(seq = 5, ts = 500L))
            assertTrue(reduceTranscriptBatch(SessionTranscript(), events).pendingPermissions.isEmpty())
            assertTrue(events.fold(SessionTranscript(), ::reduceTranscript).pendingPermissions.isEmpty())
        }
    }
}
