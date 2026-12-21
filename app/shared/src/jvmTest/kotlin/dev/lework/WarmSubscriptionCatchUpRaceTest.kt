package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.AssistantMessagePhase
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionSource
import dev.lework.protocol.SessionState
import dev.lework.protocol.StreamSubscribeResult
import dev.lework.store.ChatTimelineItem
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class WarmSubscriptionCatchUpRaceTest {

    private fun codexSession(
        id: String,
        state: SessionState,
        lastSeq: Int,
        updatedAt: Long,
        queuedPrompts: List<String>? = null,
    ) = SessionMeta(
        id = id,
        engineId = "codex",
        cwd = "/workspace/gecko",
        title = "今日重点工作与接入安排",
        state = state,
        createdAt = 1_797_821_618_000L,
        updatedAt = updatedAt,
        lastSeq = lastSeq,
        source = SessionSource.HUB,
        queuedPrompts = queuedPrompts,
    )

    @Test
    fun desktopWarmResubscribeBuffersLiveEventsUntilCatchUpSnapshotApplies() = runBlocking {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        try {
            val sid = "sess_warm_queued_race"
            val base = FakeHubTransport()
            base.sessions.add(codexSession(sid, SessionState.RUNNING, lastSeq = 1, updatedAt = 10_000L))
            base.sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 10_000L, "u1", "小程序 CDN 异常这个事情是什么"),
                AgentEvent.AssistantDelta(1, sid, 10_100L, "a1", "今天无需专门处理。", AssistantMessagePhase.FINAL_ANSWER),
            )

            val resubscribeEntered = CompletableDeferred<Unit>()
            val releaseResubscribe = CompletableDeferred<Unit>()
            var gateNextSubscribe = false

            val transport = object : HubTransport by base {
                override suspend fun subscribeSession(
                    sessionId: String,
                    afterSeq: Int,
                    beforeSeq: Int?,
                    aroundSeq: Int?,
                    limit: Int?,
                ): StreamSubscribeResult {
                    if (sessionId == sid && gateNextSubscribe) {
                        gateNextSubscribe = false
                        resubscribeEntered.complete(Unit)
                        releaseResubscribe.await()
                    }
                    return base.subscribeSession(sessionId, afterSeq, beforeSeq, aroundSeq, limit)
                }
            }

            val scopeJob = SupervisorJob()
            val scope = CoroutineScope(Dispatchers.Default + scopeJob)
            val store = ConsoleStore(scope, transport)
            try {
                store.bootstrapOrConnect()
                var tries = 0
                while ((store.state.value.connectionStatus != ConnectionStatus.CONNECTED ||
                        store.state.value.transcripts[sid]?.lastSeq != 1) && tries++ < 100
                ) {
                    delay(15L)
                }
                assertEquals(1, store.state.value.transcripts[sid]?.lastSeq)
                assertEquals(null, store.state.value.activeSessionId)

                // Simulate an unpatched Hub flashing IDLE without queuedPrompts -> warm sub drops.
                val turnDone = AgentEvent.TurnDone(2, sid, 10_200L, "turn1", "end_turn")
                val stateIdle = AgentEvent.SessionStateChanged(3, sid, 10_201L, SessionState.IDLE)
                val queuedUser = AgentEvent.UserMessage(4, sid, 10_202L, "u2", "还有个重要的任务，新人串讲，这个别忘了啊")
                val stateRunning = AgentEvent.SessionStateChanged(5, sid, 10_203L, SessionState.RUNNING)
                val nextProgress = AgentEvent.AssistantDelta(
                    6,
                    sid,
                    10_500L,
                    "a2",
                    "我会把新人串讲补进今天的重点，再用飞书技能核对时间。",
                    AssistantMessagePhase.COMMENTARY,
                )
                base.sessionEventsMap[sid]!!.addAll(listOf(turnDone, stateIdle, queuedUser, stateRunning))

                base.emitEvent(turnDone)
                tries = 0
                while (store.state.value.transcripts[sid]?.lastSeq != 2 && tries++ < 100) {
                    delay(15L)
                }

                // Transient IDLE evicts the warm subscription; queuedUser arrives before RUNNING and is dropped.
                base.emitSessionUpdate(codexSession(sid, SessionState.IDLE, lastSeq = 3, updatedAt = 10_201L))
                tries = 0
                while (sid !in base.unsubscribedIds && tries++ < 100) {
                    delay(15L)
                }
                base.emitEvent(stateIdle)
                base.emitEvent(queuedUser)

                // Now RUNNING triggers warm resubscribe (gated in-flight), while seq 5 & seq 6 race ahead!
                gateNextSubscribe = true
                base.emitSessionUpdate(codexSession(sid, SessionState.RUNNING, lastSeq = 4, updatedAt = 10_203L))
                resubscribeEntered.await()

                base.emitEvent(stateRunning)
                base.emitEvent(nextProgress)
                delay(50L)

                // While catch-up snapshot is still in flight, live seq 5/6 MUST NOT jump lastSeq past seq 4!
                assertEquals(2, store.state.value.transcripts[sid]?.lastSeq)

                // Release catch-up snapshot -> seq 4 (UserMessage) applies first, then buffered seq 6 replays!
                releaseResubscribe.complete(Unit)
                tries = 0
                while (store.state.value.transcripts[sid]?.lastSeq != 6 && tries++ < 100) {
                    delay(15L)
                }

                val items = store.state.value.transcripts[sid]?.items.orEmpty()
                val userTexts = items.filterIsInstance<ChatTimelineItem.User>().map { it.text }
                val assistantTexts = items.filterIsInstance<ChatTimelineItem.Assistant>().map { it.text }
                assertEquals(
                    listOf("小程序 CDN 异常这个事情是什么", "还有个重要的任务，新人串讲，这个别忘了啊"),
                    userTexts,
                )
                assertEquals(
                    listOf("今天无需专门处理。", "我会把新人串讲补进今天的重点，再用飞书技能核对时间。"),
                    assistantTexts,
                )
                // Strict chronological order: User1, Assistant1, User2, Assistant2
                assertEquals(
                    listOf("u1", "a1", "u2", "a2"),
                    items.map { it.id },
                )
            } finally {
                releaseResubscribe.complete(Unit)
                scopeJob.cancelAndJoin()
            }
        } finally {
            JvmPlatformTestHooks.reset()
        }
    }

    @Test
    fun desktopWarmSubscriptionStaysAliveWhenSessionHasQueuedPrompts() = runTest {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        val sid = "sess_warm_queued_alive"
        val transport = FakeHubTransport()
        transport.sessions.add(
            codexSession(
                id = sid,
                state = SessionState.RUNNING,
                lastSeq = 1,
                updatedAt = 20_000L,
                queuedPrompts = listOf("排队跟进消息"),
            ),
        )
        transport.sessionEventsMap[sid] = mutableListOf(
            AgentEvent.UserMessage(0, sid, 20_000L, "u1", "首轮消息"),
            AgentEvent.AssistantDelta(1, sid, 20_100L, "a1", "首轮回复"),
        )
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Even if an older Hub transiently reports IDLE while queuedPrompts is still non-empty,
            // Desktop keeps the warm subscription alive instead of unsubscribing and dropping user events.
            transport.emitSessionUpdate(
                codexSession(
                    id = sid,
                    state = SessionState.IDLE,
                    lastSeq = 2,
                    updatedAt = 20_200L,
                    queuedPrompts = listOf("排队跟进消息"),
                ),
            )
            runCurrent()
            assertFalse(sid in transport.unsubscribedIds)

            transport.emitEvent(AgentEvent.UserMessage(3, sid, 20_300L, "u2", "排队跟进消息"))
            runCurrent()
            val userTexts = store.state.value.transcripts[sid]?.items
                ?.filterIsInstance<ChatTimelineItem.User>()
                ?.map { it.text }
            assertEquals(listOf("首轮消息", "排队跟进消息"), userTexts)
        } finally {
            scope.cancel()
            JvmPlatformTestHooks.reset()
        }
    }

    @Test
    fun selectSessionCatchUpBuffersLiveEventsToPreventSkippingQueuedUserMessage() = runBlocking {
        JvmPlatformTestHooks.reset()
        try {
            val sid = "sess_select_race"
            val otherSid = "sess_other"
            val base = FakeHubTransport()
            base.sessions.addAll(
                listOf(
                    codexSession(sid, SessionState.RUNNING, lastSeq = 1, updatedAt = 30_000L),
                    codexSession(otherSid, SessionState.IDLE, lastSeq = 0, updatedAt = 30_001L),
                ),
            )
            base.sessionEventsMap[sid] = mutableListOf(
                AgentEvent.UserMessage(0, sid, 30_000L, "u1", "第一轮"),
                AgentEvent.AssistantDelta(1, sid, 30_100L, "a1", "第一轮回复"),
            )
            base.sessionEventsMap[otherSid] = mutableListOf(
                AgentEvent.UserMessage(0, otherSid, 30_001L, "uo", "其他会话"),
            )

            val catchUpEntered = CompletableDeferred<Unit>()
            val releaseCatchUp = CompletableDeferred<Unit>()
            var gateNext = false

            val transport = object : HubTransport by base {
                override suspend fun subscribeSession(
                    sessionId: String,
                    afterSeq: Int,
                    beforeSeq: Int?,
                    aroundSeq: Int?,
                    limit: Int?,
                ): StreamSubscribeResult {
                    if (sessionId == sid && gateNext) {
                        gateNext = false
                        catchUpEntered.complete(Unit)
                        releaseCatchUp.await()
                    }
                    return base.subscribeSession(sessionId, afterSeq, beforeSeq, aroundSeq, limit)
                }
            }

            val scopeJob = SupervisorJob()
            val scope = CoroutineScope(Dispatchers.Default + scopeJob)
            val store = ConsoleStore(scope, transport)
            try {
                store.bootstrapOrConnect()
                var tries = 0
                while (store.state.value.connectionStatus != ConnectionStatus.CONNECTED && tries++ < 80) {
                    delay(15L)
                }
                store.selectSession(sid)
                tries = 0
                while (store.state.value.activeTranscript.lastSeq != 1 && tries++ < 80) {
                    delay(15L)
                }

                // Switch away to otherSid, then advance sid on Hub with seq 2 (UserMessage) + seq 3 (AssistantDelta)
                store.selectSession(otherSid)
                tries = 0
                while (store.state.value.activeSessionId != otherSid && tries++ < 80) {
                    delay(15L)
                }

                val missedUser = AgentEvent.UserMessage(2, sid, 30_200L, "u2", "切回前发出的消息")
                val liveReply = AgentEvent.AssistantDelta(3, sid, 30_300L, "a2", "第二轮回复")
                base.sessionEventsMap[sid]!!.addAll(listOf(missedUser, liveReply))

                // Switch back to sid with subscribeSession gated, and deliver live seq 3 before snapshot returns!
                gateNext = true
                store.selectSession(sid)
                catchUpEntered.await()
                base.emitEvent(liveReply)
                delay(40L)
                assertEquals(1, store.state.value.transcripts[sid]?.lastSeq)

                releaseCatchUp.complete(Unit)
                tries = 0
                while (store.state.value.activeTranscript.lastSeq != 3 && tries++ < 80) {
                    delay(15L)
                }

                assertEquals(
                    listOf("u1", "a1", "u2", "a2"),
                    store.state.value.activeTranscript.items.map { it.id },
                )
            } finally {
                releaseCatchUp.complete(Unit)
                scopeJob.cancelAndJoin()
            }
        } finally {
            JvmPlatformTestHooks.reset()
        }
    }

    @Test
    fun sequenceGapInLiveStreamTriggersOneShotRepairRecoveringMissingUserMessage() = runTest {
        JvmPlatformTestHooks.reset()
        val sid = "sess_gap_repair"
        val transport = FakeHubTransport()
        transport.sessions.add(codexSession(sid, SessionState.RUNNING, lastSeq = 1, updatedAt = 40_000L))
        transport.sessionEventsMap[sid] = mutableListOf(
            AgentEvent.UserMessage(0, sid, 40_000L, "u1", "第一轮"),
            AgentEvent.AssistantDelta(1, sid, 40_100L, "a1", "第一轮回答"),
        )
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()
            assertEquals(1, store.state.value.activeTranscript.lastSeq)

            // Server has seq 2 (UserMessage) and seq 3 (AssistantDelta), but client misses seq 2 in live stream
            val droppedUser = AgentEvent.UserMessage(2, sid, 40_200L, "u2", "被跳号漏掉的用户消息")
            val jumpedReply = AgentEvent.AssistantDelta(3, sid, 40_300L, "a2", "紧接其后的回复")
            transport.sessionEventsMap[sid]!!.addAll(listOf(droppedUser, jumpedReply))

            // Only seq 3 arrives over live WebSocket -> gap (2) detected and repaired automatically!
            transport.emitEvent(jumpedReply)
            runCurrent()

            val items = store.state.value.activeTranscript.items
            assertEquals(listOf("u1", "a1", "u2", "a2"), items.map { it.id })
            assertEquals(
                listOf("第一轮", "被跳号漏掉的用户消息"),
                items.filterIsInstance<ChatTimelineItem.User>().map { it.text },
            )
            assertTrue(store.state.value.activeTranscript.lastSeq == 3)
        } finally {
            scope.cancel()
            JvmPlatformTestHooks.reset()
        }
    }
}
