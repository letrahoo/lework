package dev.lework

import dev.lework.protocol.AgentEvent
import dev.lework.store.ChatTimelineItem
import dev.lework.store.SessionTranscript
import dev.lework.store.reduceTranscript
import dev.lework.store.reduceTranscriptBatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClaudeTurnLimitTest {
    @Test
    fun requestLimitIsVisibleInBothLiveAndReplayedTurns() {
        val done = AgentEvent.TurnDone(seq = 1, sessionId = "s", ts = 2, turnId = "t", stopReason = "max_turn_requests")
        val live = reduceTranscript(SessionTranscript(), done)
        val replay = reduceTranscriptBatch(SessionTranscript(), listOf(done))
        assertEquals(live.items, replay.items)
        assertTrue((live.items.single() as ChatTimelineItem.Notice).text.contains("尚未完成"))
    }
}
