package dev.lework

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.epochMillis
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.buildConversationSelectableDoc
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CodexMessageBoundariesTest {
    private val progress = AssistantMessagePhase.COMMENTARY
    private val final = AssistantMessagePhase.FINAL_ANSWER
    private val markdown = "## 检查通过\n\n**结果** 保留原有格式。\n\n- 协议通过\n- 客户端通过"

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    private fun delta(seq: Int, id: String, text: String, phase: AssistantMessagePhase? = null) =
        AgentEvent.AssistantDelta(seq, "test", 1000L + seq, id, text, phase)

    @Test
    fun streamingBatchReconnectAndPrependingKeepTheSameElevenMessages() {
        val events = buildList {
            repeat(10) { i ->
                add(delta(i * 2, "p$i", "核对", progress))
                add(delta(i * 2 + 1, "p$i", "第 ${i + 1} 项"))
            }
            add(delta(20, "answer", markdown.take(5)))
            add(delta(21, "answer", markdown.drop(5), final))
        }
        val live = events.fold(SessionTranscript(), ::reduceTranscript)
        val batch = reduceTranscriptBatch(SessionTranscript(), events)
        assertEquals(live.items, batch.items)
        assertEquals(11, live.items.size)
        assertEquals(10, live.items.filterIsInstance<ChatTimelineItem.Assistant>().count { it.isProgress })
        val answer = live.items.last() as ChatTimelineItem.Assistant
        assertEquals(markdown, answer.text)
        assertEquals(final, answer.phase)
        val copyable = buildConversationSelectableDoc(live.items).messages.filter { it.includeInCrossMessageRange }
        assertEquals((1..10).map { "核对第 $it 项" } + markdown, copyable.map { it.rawMarkdown })
        for (cut in 1 until events.size) {
            val older = reduceTranscriptBatch(SessionTranscript(), events.take(cut))
            val newer = reduceTranscriptBatch(SessionTranscript(), events.drop(cut))
            assertEquals(live.items, mergePrependedOlderItems(older.items, newer.items))
            assertEquals(live.items, reduceTranscriptBatch(older, events.drop(cut - 1)).items)
        }
    }

    @Test
    fun latePhaseDoesNotDuplicateTextAndLegacyRepliesStayVisible() {
        val legacy = ProtocolJson.decodeFromString<AgentEvent>(
            """{"type":"message.assistant.delta","messageId":"m","text":"old","ts":1,"sessionId":"test","seq":0}""",
        ) as AgentEvent.AssistantDelta
        assertNull(legacy.phase)
        val events = listOf(
            legacy, delta(1, "p", "进度"), delta(2, "p", "", progress),
            delta(3, "partial", "部分答复", AssistantMessagePhase.PARTIAL_ANSWER),
        )
        val items = reduceTranscriptBatch(SessionTranscript(), events).items.filterIsInstance<ChatTimelineItem.Assistant>()
        assertEquals(listOf(false, true, false), items.map { it.isProgress })
        assertEquals(listOf("old", "进度", "部分答复"), items.map { it.text })
    }

    @Test
    fun desktopAppendsProgressAndRetainsItAfterFinalAnswer() = exerciseTimeline(true)

    @Test
    fun mobileAppendsProgressAndRetainsItAfterFinalAnswer() = exerciseTimeline(false)

    private fun exerciseTimeline(desktop: Boolean) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val now = epochMillis()
        val session = SessionMeta(
            id = "test", engineId = "codex", cwd = "/test", title = "Codex",
            state = SessionState.RUNNING, createdAt = now, updatedAt = now, lastSeq = 4,
            turnStartedAt = now - 15_000,
        )
        val events = listOf(
            delta(0, "first", "我会先核对提交。", progress).copy(ts = now - 15_000),
            AgentEvent.ReasoningDelta(1, "test", now - 10_000, "step", "检查构建状态"),
            delta(2, "second", "构建已完成，").copy(ts = now - 6_000),
            delta(3, "second", "正在核对测试结果。", progress).copy(ts = now - 5_000),
            delta(4, "answer", markdown, final).copy(ts = now),
        )
        var transcript by mutableStateOf(reduceTranscript(SessionTranscript(), events.first()))
        var running by mutableStateOf(true)
        var highlighted by mutableStateOf<Int?>(null)
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(Modifier.size(if (desktop) 720.dp else 360.dp, 530.dp).background(MaterialTheme.colorScheme.background).testTag("screen")) {
                    ConversationStreamView(
                        sessionKey = session.id, activeSession = if (running) session else session.copy(state = SessionState.IDLE),
                        transcript = transcript, isSessionRunning = running, onLoadOlder = {}, highlightedSeq = highlighted,
                    )
                }
            }
        }
        fun capture(name: String) {
            val dir = System.getenv("LEWORK_CAPTURE_DIR")?.takeIf { it.isNotBlank() } ?: return
            waitForIdle()
            val image = onNodeWithTag("screen").captureToImage().asSkiaBitmap()
            org.jetbrains.skia.Image.makeFromBitmap(image).encodeToData()?.let {
                java.io.File(dir).mkdirs()
                java.io.File(dir, "codex_${if (desktop) "desktop" else "mobile"}_$name.png").writeBytes(it.bytes)
            }
        }
        fun message(id: String) = onNodeWithTag("msg_copy_assistant_$id", useUnmergedTree = true)
        val trace = onNodeWithTag("process_trace_toggle_step", useUnmergedTree = true)
        fun assertProgress() {
            onNodeWithText("我会先核对提交。", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("构建已完成，正在核对测试结果。", useUnmergedTree = true).assertIsDisplayed()
            val first = message("first").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val between = trace.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val second = message("second").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(first.bottom <= between.top && between.bottom <= second.top)
        }
        message("first").assertIsDisplayed()
        for (event in events.subList(1, events.lastIndex)) {
            runOnIdle { transcript = reduceTranscript(transcript, event) }
            message("first").assertIsDisplayed()
        }
        assertProgress()
        capture("live")
        runOnIdle { transcript = reduceTranscript(transcript, events.last()) }
        assertProgress()
        runOnIdle { running = false }
        assertProgress()
        val answer = message("answer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(message("second").fetchSemanticsNode().boundsInRoot.bottom <= answer.top)
        onNodeWithTag("msg_time_assistant_second", useUnmergedTree = true)
            .assertTextContains("进度", substring = true)
        onNodeWithTag("msg_time_assistant_answer", useUnmergedTree = true)
            .assertTextContains("回复", substring = true)
        capture("final")
        trace.performClick()
        assertProgress()
        capture("expanded")
        trace.performClick()
        assertProgress()
        runOnIdle { highlighted = 2 }
        onNodeWithTag("timeline_highlighted_segment_2", useUnmergedTree = true).assertIsDisplayed()
        assertProgress()
    }
}
