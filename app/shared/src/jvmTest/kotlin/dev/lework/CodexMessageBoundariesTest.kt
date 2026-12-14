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
        assertEquals(listOf(markdown), copyable.map { it.rawMarkdown })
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
    fun desktopShowsLatestProgressThenFoldsItAwayFromFinalAnswer() = exerciseTimeline(true)

    @Test
    fun mobileShowsLatestProgressThenFoldsItAwayFromFinalAnswer() = exerciseTimeline(false)

    private fun exerciseTimeline(desktop: Boolean) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val now = epochMillis()
        val session = SessionMeta(
            id = "test", engineId = "codex", cwd = "/test", title = "Codex",
            state = SessionState.RUNNING, createdAt = now, updatedAt = now, lastSeq = 3,
            turnStartedAt = now - 15_000,
        )
        val events = listOf(
            delta(0, "first", "我会先核对提交。", progress),
            AgentEvent.ReasoningDelta(1, "test", 1001, "step", "检查构建状态"),
            delta(2, "second", "构建已完成，正在核对测试结果。", progress),
        )
        var transcript by mutableStateOf(reduceTranscriptBatch(SessionTranscript(), events))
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
        fun progressNode(id: String) = onNodeWithTag("progress_message_$id", useUnmergedTree = true)
        progressNode("first").assertDoesNotExist()
        progressNode("second").assertIsDisplayed()
        capture("live")
        runOnIdle { transcript = reduceTranscript(transcript, delta(3, "answer", markdown, final)) }
        progressNode("second").assertDoesNotExist()
        runOnIdle { running = false }
        onNodeWithTag("msg_copy_assistant_answer", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("msg_copy_assistant_first", useUnmergedTree = true).assertDoesNotExist()
        capture("final")
        onNodeWithTag("process_trace_toggle_first", useUnmergedTree = true).performClick()
        progressNode("first").assertIsDisplayed()
        progressNode("second").assertIsDisplayed()
        capture("expanded")
        onNodeWithTag("process_trace_toggle_first", useUnmergedTree = true).performClick()
        progressNode("second").assertDoesNotExist()
        runOnIdle { highlighted = 2 }
        progressNode("second").assertIsDisplayed()
    }
}
