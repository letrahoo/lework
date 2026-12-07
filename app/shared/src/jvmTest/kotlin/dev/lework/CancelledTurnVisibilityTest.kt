package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.EngineCapabilities
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.EngineKind
import dev.lework.protocol.EngineStatus
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ChatTimelineItem
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.SessionTranscript
import dev.lework.store.TURN_CANCELLED_NOTICE_TEXT
import dev.lework.store.TimelineNoticeKind
import dev.lework.store.mergePrependedOlderItems
import dev.lework.store.reduceTranscript
import dev.lework.store.reduceTranscriptBatch
import dev.lework.ui.ClaudeStyleComposer
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.buildConversationSelectableDoc
import dev.lework.ui.desktop.DesktopComposer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class CancelledTurnVisibilityTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `reduceTranscript and reduceTranscriptBatch append deduped cancelled notice with full parity`() {
        val sid = "s_cancel_parity"
        val events = listOf<AgentEvent>(
            AgentEvent.UserMessage(seq = 1, sessionId = sid, ts = 1_730_000_001_000L, messageId = "u1", text = "帮我发版"),
            AgentEvent.AssistantDelta(seq = 2, sessionId = sid, ts = 1_730_000_002_000L, messageId = "a1", text = "正在准备发版…"),
            AgentEvent.TurnDone(seq = 3, sessionId = sid, ts = 1_730_000_005_000L, turnId = "t1", stopReason = "cancelled"),
            // Duplicate cancelled event for same turn must collapse cleanly
            AgentEvent.TurnDone(seq = 4, sessionId = sid, ts = 1_730_000_006_000L, turnId = "t1", stopReason = "cancelled"),
            // Normal follow-up turn ends with end_turn (must NOT append a notice)
            AgentEvent.UserMessage(seq = 5, sessionId = sid, ts = 1_730_000_010_000L, messageId = "u2", text = "改为只跑单测"),
            AgentEvent.AssistantDelta(seq = 6, sessionId = sid, ts = 1_730_000_011_000L, messageId = "a2", text = "单测全部通过。"),
            AgentEvent.TurnDone(seq = 7, sessionId = sid, ts = 1_730_000_012_000L, turnId = "t2", stopReason = "end_turn"),
            // Third turn cancelled again -> distinct second cancelled notice at tail
            AgentEvent.UserMessage(seq = 8, sessionId = sid, ts = 1_730_000_020_000L, messageId = "u3", text = "执行清理脚本"),
            AgentEvent.TurnDone(seq = 9, sessionId = sid, ts = 1_730_000_025_000L, turnId = "t3", stopReason = "cancelled"),
        )

        val sequential = events.fold(SessionTranscript()) { acc, ev -> reduceTranscript(acc, ev) }
        val batched = reduceTranscriptBatch(SessionTranscript(), events)
        assertEquals(sequential, batched)

        val cancelledNotices = batched.items.filterIsInstance<ChatTimelineItem.Notice>()
            .filter { it.kind == TimelineNoticeKind.CANCELLED }
        assertEquals(2, cancelledNotices.size)
        assertFalse(cancelledNotices[0].isError)
        assertEquals(TURN_CANCELLED_NOTICE_TEXT, cancelledNotices[0].text)
        assertEquals(1_730_000_006_000L, cancelledNotices[0].ts)
        assertEquals(1_730_000_025_000L, cancelledNotices[1].ts)
        assertTrue(batched.endsWithCancelledTurn)

        // Reverse pagination merge preserves historical cancelled notices in chronological order
        val olderSlice = reduceTranscriptBatch(SessionTranscript(), events.subList(0, 4)).items
        val newerSlice = reduceTranscriptBatch(SessionTranscript(), events.subList(4, events.size)).items
        val merged = mergePrependedOlderItems(olderSlice, newerSlice)
        val mergedCancels = merged.filterIsInstance<ChatTimelineItem.Notice>()
            .filter { it.kind == TimelineNoticeKind.CANCELLED }
        assertEquals(2, mergedCancels.size)
    }

    @Test
    fun `cancelActiveTurn shows optimistic cancelled notice immediately and upgrades cleanly on server TurnDone without duplicate`() = runTest {
        val transport = FakeHubTransport()
        val sid = "sess_optimistic_cancel"
        transport.sessions.add(
            SessionMeta(
                id = sid,
                engineId = "claude",
                cwd = "/workspace/lework",
                title = "Deploy Task",
                state = SessionState.RUNNING,
                createdAt = 1_730_000_000_000L,
                updatedAt = 1_730_000_002_000L,
                lastSeq = 1,
            ),
        )
        transport.sessionEventsMap[sid] = mutableListOf(
            AgentEvent.UserMessage(0, sid, 1_730_000_001_000L, "u0", "帮我部署到线上"),
            AgentEvent.AssistantDelta(1, sid, 1_730_000_002_000L, "a0", "正在检查构建产物…"),
        )

        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()

            store.cancelActiveTurn()
            runCurrent()

            // Immediately shows one optimistic CANCELLED notice even before server emits TurnDone
            val afterOptimistic = store.state.value.activeTranscript
            assertTrue(afterOptimistic.endsWithCancelledTurn)
            val notices1 = afterOptimistic.items.filterIsInstance<ChatTimelineItem.Notice>()
            assertEquals(1, notices1.size)
            assertEquals(TimelineNoticeKind.CANCELLED, notices1[0].kind)
            assertFalse(notices1[0].isError)
            assertNull(store.state.value.turnRecoveryBanner)

            // Server emits authoritative TurnDone(stopReason = "cancelled") -> upgrades in place, still 1 notice!
            transport.emitEvent(
                AgentEvent.TurnDone(
                    seq = 2,
                    sessionId = sid,
                    ts = 1_730_000_009_000L,
                    turnId = "turn_deploy",
                    stopReason = "cancelled",
                ),
            )
            runCurrent()

            val afterServer = store.state.value.activeTranscript
            val notices2 = afterServer.items.filterIsInstance<ChatTimelineItem.Notice>()
            assertEquals(1, notices2.size)
            assertEquals("cancel_2", notices2[0].id)
            assertEquals(2, notices2[0].seq)
            assertEquals(TimelineNoticeKind.CANCELLED, notices2[0].kind)
            assertNull(store.state.value.turnRecoveryBanner)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `ConversationStreamView renders prominent tail card for latest cancelled turn without retry button, and compact strip for historical cancel`() = runComposeUiTest {
        val sid = "sess_ui_cancel"
        val idleSession = SessionMeta(
            id = sid,
            engineId = "agy",
            cwd = "/workspace/lework",
            title = "Release Check",
            state = SessionState.IDLE,
            createdAt = 1_730_000_000_000L,
            updatedAt = 1_730_000_020_000L,
            lastSeq = 5,
        )

        // 1. Tail cancelled turn -> prominent warning card + reminder subtitle + NO "重试继续" button
        val tailCancelledTranscript = reduceTranscriptBatch(
            SessionTranscript(),
            listOf(
                AgentEvent.UserMessage(0, sid, 1_730_000_001_000L, "u1", "帮我发布新版本"),
                AgentEvent.AssistantDelta(1, sid, 1_730_000_002_000L, "a1", "准备执行发布脚本…"),
                AgentEvent.TurnDone(2, sid, 1_730_000_005_000L, "t1", "cancelled"),
            ),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(640.dp, 480.dp)) {
                    ConversationStreamView(
                        sessionKey = sid,
                        activeSession = idleSession,
                        transcript = tailCancelledTranscript,
                        isSessionRunning = false,
                        showInlineErrorRetry = true,
                        onRetryLastTurn = {},
                        onLoadOlder = {},
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("timeline_turn_cancelled_card", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(TURN_CANCELLED_NOTICE_TEXT, useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("该轮任务由你主动停止；如需继续，请确认后再发送指令", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, onAllNodesWithTag("timeline_turn_cancelled_strip", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithText("重试继续", useUnmergedTree = true).fetchSemanticsNodes().size)

        // Verify Desktop selection engine includes cancelled notice text cleanly
        val doc = buildConversationSelectableDoc(tailCancelledTranscript.items)
        assertTrue(doc.allNodes.any { it.renderedText == TURN_CANCELLED_NOTICE_TEXT })
    }

    @Test
    fun `historical cancelled turn collapses to compact strip once newer turn follows`() = runComposeUiTest {
        val sid = "sess_ui_cancel_hist"
        val idleSession = SessionMeta(
            id = sid,
            engineId = "claude",
            cwd = "/workspace/lework",
            title = "Followup Session",
            state = SessionState.IDLE,
            createdAt = 1_730_000_000_000L,
            updatedAt = 1_730_000_030_000L,
            lastSeq = 5,
        )
        val historicalTranscript = reduceTranscriptBatch(
            SessionTranscript(),
            listOf(
                AgentEvent.UserMessage(0, sid, 1_730_000_001_000L, "u1", "先暂停这个迁移"),
                AgentEvent.TurnDone(1, sid, 1_730_000_005_000L, "t1", "cancelled"),
                AgentEvent.UserMessage(2, sid, 1_730_000_010_000L, "u2", "改成只看 git diff"),
                AgentEvent.AssistantDelta(3, sid, 1_730_000_012_000L, "a2", "已查看 diff。"),
                AgentEvent.TurnDone(4, sid, 1_730_000_015_000L, "t2", "end_turn"),
            ),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(640.dp, 480.dp)) {
                    ConversationStreamView(
                        sessionKey = sid,
                        activeSession = idleSession,
                        transcript = historicalTranscript,
                        isSessionRunning = false,
                        onLoadOlder = {},
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("timeline_turn_cancelled_strip", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText(TURN_CANCELLED_NOTICE_TEXT, useUnmergedTree = true).assertIsDisplayed()
        assertEquals(0, onAllNodesWithTag("timeline_turn_cancelled_card", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test
    fun `mobile and desktop composers show cancelled-turn reminder placeholder when last turn was manually cancelled`() = runComposeUiTest {
        val sid = "sess_composer_cancel"
        val idleSession = SessionMeta(
            id = sid,
            engineId = "claude",
            cwd = "/workspace/lework",
            title = "Composer Hint",
            state = SessionState.IDLE,
            createdAt = 1_730_000_000_000L,
            updatedAt = 1_730_000_010_000L,
            lastSeq = 2,
        )
        val cancelledTranscript = reduceTranscriptBatch(
            SessionTranscript(),
            listOf(
                AgentEvent.UserMessage(0, sid, 1_730_000_001_000L, "u1", "重构核心存储"),
                AgentEvent.TurnDone(1, sid, 1_730_000_005_000L, "t1", "cancelled"),
            ),
        )
        val uiState = ConsoleUiState(
            activeSessionId = sid,
            selectedEngineId = "claude",
            sessions = listOf(idleSession),
            engines = listOf(
                EngineInfo(
                    id = "claude",
                    displayName = "Claude Code",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = EngineCapabilities(
                        permissions = true,
                        images = true,
                        modelSwitch = true,
                        modes = true,
                        history = true,
                        cancel = true,
                    ),
                ),
            ),
            transcripts = mapOf(sid to cancelledTranscript),
        )

        JvmPlatformTestHooks.simulateDesktopLayout = false
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.fillMaxSize()) {
                    ClaudeStyleComposer(
                        state = uiState,
                        value = TextFieldValue(""),
                        onValueChange = {},
                        onOpenWorkspaceSheet = {},
                        onSelectMode = {},
                        onCycleEffort = {},
                        onSend = {},
                        onCancel = {},
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithTag("composer_placeholder").assertTextEquals("上一轮任务已手动取消，输入新指令…")
    }

    @Test
    fun `desktop composer shows cancelled-turn reminder placeholder when last turn was manually cancelled`() = runComposeUiTest {
        val sid = "sess_desktop_composer_cancel"
        val idleSession = SessionMeta(
            id = sid,
            engineId = "agy",
            cwd = "/workspace/lework",
            title = "Desktop Composer Hint",
            state = SessionState.IDLE,
            createdAt = 1_730_000_000_000L,
            updatedAt = 1_730_000_010_000L,
            lastSeq = 2,
        )
        val cancelledTranscript = reduceTranscriptBatch(
            SessionTranscript(),
            listOf(
                AgentEvent.UserMessage(0, sid, 1_730_000_001_000L, "u1", "执行发布流水线"),
                AgentEvent.TurnDone(1, sid, 1_730_000_005_000L, "t1", "cancelled"),
            ),
        )
        val uiState = ConsoleUiState(
            activeSessionId = sid,
            selectedEngineId = "agy",
            sessions = listOf(idleSession),
            engines = listOf(
                EngineInfo(
                    id = "agy",
                    displayName = "AGY",
                    kind = EngineKind.CLI,
                    status = EngineStatus(installed = true, ready = true),
                    capabilities = EngineCapabilities(
                        permissions = true,
                        images = true,
                        modelSwitch = true,
                        modes = true,
                        history = true,
                        cancel = true,
                    ),
                ),
            ),
            transcripts = mapOf(sid to cancelledTranscript),
        )

        JvmPlatformTestHooks.simulateDesktopLayout = true
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(840.dp, 320.dp)) {
                    DesktopComposer(
                        state = uiState,
                        text = "",
                        onTextChange = {},
                        onOpenWorkspaceDialog = {},
                        onOpenModelPicker = {},
                        onSelectMode = {},
                        onSend = {},
                        onCancel = {},
                        onPickImage = {},
                        onRemoveImage = {},
                        onSelectMentionFile = {},
                        onDismissMention = {},
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithTag("desktop_composer_placeholder", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains("上一轮任务已手动取消，输入新指令", substring = true)
    }
}
