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
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class CodexAsyncQuestionTest {
    private val now = epochMillis()
    private val session = SessionMeta(
        id = "s", engineId = "codex", cwd = "/test", title = "Codex",
        state = SessionState.RUNNING, createdAt = now, updatedAt = now, lastSeq = 0,
    )
    private val question = AsyncUserInputQuestion(
        "构建任务已启动。要停止旧任务并重新构建吗？已发布的文件会保留。",
        listOf("停止旧任务，重新构建", "保留原任务"),
    )
    private val event = AgentEvent.AssistantDelta(
        0, "s", now, "question", question.title + "\n- " + question.options.joinToString("\n- "),
        AssistantMessagePhase.FINAL_ANSWER, "async", listOf(question),
    )

    @BeforeTest
    fun reset() = JvmPlatformTestHooks.reset()

    @Test
    fun lateMetadataSurvivesReplayAndOnlyTheLatestUnansweredPromptIsActive() {
        val text = event.copy(delivery = null, questions = null)
        val metadata = ProtocolJson.decodeFromString<AgentEvent>(
            ProtocolJson.encodeToString<AgentEvent>(event.copy(seq = 1, text = "")),
        )
        val a = reduceTranscript(SessionTranscript(), text)
        assertNull(a.pendingQuestion)
        val live = reduceTranscript(a, metadata)
        val batch = reduceTranscriptBatch(SessionTranscript(), listOf(text, metadata))
        assertEquals(live.items, batch.items)
        assertEquals(live.items, mergePrependedOlderItems(a.items, reduceTranscript(SessionTranscript(), metadata).items))
        assertEquals(event.text, live.pendingQuestion?.text)
        assertEquals(event.questions, live.pendingQuestion?.questions)
        assertNull(live.copy(hasMoreAfter = true).pendingQuestion)
        assertNull(live.withOptimisticTurnCancelledNotice(now).pendingQuestion)
        assertEquals("q2", reduceTranscript(live, event.copy(messageId = "q2", seq = 2)).pendingQuestion?.id)
        assertNull(reduceTranscript(live, AgentEvent.UserMessage(2, "s", now, "u", "保留原任务")).pendingQuestion)
    }

    @Test
    fun inlineAnswerPreservesDraftAndTargetsOnlyTheOriginalHost() = runTest {
        val transport = FakeHubTransport().apply {
            sessions.add(session)
            sessionEventsMap[session.id] = mutableListOf(event)
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.updateSessionDraft("下一条草稿")
            assertFails { store.answerQuestion("other", "s", "question", "不发送") }
            store.answerQuestion(store.state.value.effectiveActiveHostId, "s", "question", "保留原任务")
            assertEquals(SessionPromptParams("s", "保留原任务", answerTo = "question"), transport.sentPromptParams.single())
            assertEquals("下一条草稿", store.state.value.activeDraftText)
            assertTrue(transport.cancelledSessionIds.isEmpty())
            assertTrue(transport.respondedApprovals.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun mobileChoicesAndRetry() = exercise(false)

    @Test
    fun desktopMultipleQuestionsAndFreeText() = exercise(true)

    private fun exercise(desktop: Boolean) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val start = if (desktop) event.copy(questions = listOf(question, AsyncUserInputQuestion("补充说明"))) else event
        var transcript by mutableStateOf(reduceTranscript(SessionTranscript(), start))
        val answers = mutableListOf<String>()
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(Modifier.size(if (desktop) 720.dp else 360.dp, 620.dp).background(MaterialTheme.colorScheme.background).testTag("screen")) {
                    ConversationStreamView(
                        sessionKey = session.id, activeSession = session, transcript = transcript,
                        isSessionRunning = true, onLoadOlder = {},
                        onAnswerQuestion = { _, sid, id, text ->
                            assertEquals("s", sid)
                            assertEquals("question", id)
                            answers.add(text)
                            if (answers.size == 1) error("请重试")
                        },
                    )
                }
            }
        }
        onNodeWithTag("async_submit").assertIsNotEnabled()
        onNodeWithTag("async_option_0_1").performClick().assertIsSelected()
        runOnIdle {
            transcript = reduceTranscript(transcript, AgentEvent.AssistantDelta(1, "s", now, "next", "正在检查其余项目。"))
        }
        onNodeWithTag("async_option_0_1").assertIsSelected()
        if (desktop) {
            onNodeWithTag("async_submit").assertIsNotEnabled()
            onNodeWithTag("async_custom_1").performTextInput("稍后再试")
        }
        System.getenv("LEWORK_CAPTURE_DIR")?.let { dir ->
            waitForIdle()
            val image = onNodeWithTag("screen").captureToImage().asSkiaBitmap()
            java.io.File(dir).mkdirs()
            java.io.File(dir, "async-${if (desktop) "desktop" else "mobile"}.png")
                .writeBytes(org.jetbrains.skia.Image.makeFromBitmap(image).encodeToData()!!.bytes)
        }
        val expected = if (desktop) "1. ${question.title}\n保留原任务\n2. 补充说明\n稍后再试" else "保留原任务"
        onNodeWithTag("async_submit").performClick()
        onNodeWithText("请重试").assertExists()
        onNodeWithTag("async_option_0_2").performClick()
        onNodeWithTag("async_custom_0").performTextInput("自定义回答")
        onNodeWithTag("async_submit").performClick().assertIsNotEnabled()
        runOnIdle {
            assertEquals(listOf(expected, expected.replace("保留原任务", "自定义回答")), answers)
            transcript = reduceTranscript(transcript, AgentEvent.UserMessage(2, "s", now, "u", answers.last()))
        }
        onNodeWithTag("async_submit").assertDoesNotExist()
    }
}
