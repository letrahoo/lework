@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.SessionEditQueuedParams
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionSendQueuedNowParams
import dev.lework.protocol.SessionState
import dev.lework.store.ConsoleStore
import dev.lework.transport.RpcCallException
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QueuedPromptActionsTest {
    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun editQueuedPromptOptimisticallyUpdatesReconcilesAndRollsBackOnError() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val sid = "sess_edit_queue"
            val transport = FakeHubTransport().apply {
                sessions.add(
                    SessionMeta(
                        id = sid,
                        engineId = "claude",
                        cwd = "/Users/dev/project",
                        title = "编辑队列单测",
                        state = SessionState.RUNNING,
                        createdAt = 1_000L,
                        updatedAt = 1_000L,
                        lastSeq = 0,
                        queuedPrompts = listOf("第一条排队", "第二条排队"),
                        queuedPromptsEditable = true,
                    ),
                )
            }
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()

            // Blank or unchanged edits are ignored cleanly
            store.editQueuedPrompt(0, "   ")
            store.editQueuedPrompt(0, "第一条排队")
            runCurrent()
            assertEquals(0, transport.editQueuedCalls.size)

            // Optimistic update while RPC is in-flight
            transport.editQueuedDelayMs = 150L
            store.editQueuedPrompt(1, "第二条已编辑")
            assertEquals(
                listOf("第一条排队", "第二条已编辑"),
                store.state.value.sessions.first { it.id == sid }.queuedPrompts,
            )

            advanceTimeBy(200L)
            runCurrent()
            assertEquals(
                listOf(
                    SessionEditQueuedParams(
                        sessionId = sid,
                        index = 1,
                        text = "第二条已编辑",
                        expectedText = "第二条排队",
                    ),
                ),
                transport.editQueuedCalls.toList(),
            )
            assertEquals("已更新排队消息", store.state.value.promptNoticeText)

            // Error rolls back optimistic text and exposes clear inline error
            transport.editQueuedDelayMs = 0L
            transport.editQueuedException = RpcCallException(ErrorCode.INTERNAL, "网络超时")
            store.editQueuedPrompt(0, "不会成功")
            runCurrent()
            assertEquals(
                listOf("第一条排队", "第二条已编辑"),
                store.state.value.sessions.first { it.id == sid }.queuedPrompts,
            )
            assertEquals("编辑排队消息未成功: 网络超时", store.state.value.promptErrorText)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sendQueuedPromptNowDispatchesTargetPreservesSiblingsGuardsDoubleTapAndRollsBackOnError() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val sid = "sess_send_now"
            val transport = FakeHubTransport().apply {
                sessions.add(
                    SessionMeta(
                        id = sid,
                        engineId = "codex",
                        cwd = "/Users/dev/project",
                        title = "立即发送队列单测",
                        state = SessionState.RUNNING,
                        createdAt = 1_000L,
                        updatedAt = 1_000L,
                        lastSeq = 0,
                        queuedPrompts = listOf("排队一", "排队二", "排队三"),
                        queuedPromptsEditable = true,
                    ),
                )
            }
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sid)
            runCurrent()

            // Shows loading on index 1 without shifting items prematurely, and guards against duplicate clicks while in flight
            transport.sendQueuedNowDelayMs = 200L
            store.sendQueuedPromptNow(1)
            assertEquals(sid, store.state.value.sendingQueuedPromptSessionId)
            assertEquals(1, store.state.value.sendingQueuedPromptIndex)
            assertEquals(
                listOf("排队一", "排队二", "排队三"),
                store.state.value.sessions.first { it.id == sid }.queuedPrompts,
            )

            // Duplicate tap while in flight is ignored
            store.sendQueuedPromptNow(0)
            advanceTimeBy(100L)
            runCurrent()
            assertEquals(1, transport.sendQueuedNowCalls.size)

            advanceTimeBy(150L)
            runCurrent()
            assertNull(store.state.value.sendingQueuedPromptSessionId)
            assertNull(store.state.value.sendingQueuedPromptIndex)
            assertEquals(
                listOf(
                    SessionSendQueuedNowParams(
                        sessionId = sid,
                        index = 1,
                        expectedText = "排队二",
                    ),
                ),
                transport.sendQueuedNowCalls.toList(),
            )
            assertEquals("已中止当前轮次并立即发送", store.state.value.promptNoticeText)
            assertEquals(
                listOf("排队一", "排队三"),
                store.state.value.sessions.first { it.id == sid }.queuedPrompts,
            )

            // Error restores full queue and reports failure
            transport.sendQueuedNowDelayMs = 0L
            transport.sendQueuedNowException = RpcCallException(ErrorCode.INTERNAL, "中断超时")
            store.sendQueuedPromptNow(0)
            runCurrent()
            assertEquals(
                listOf("排队一", "排队三"),
                store.state.value.sessions.first { it.id == sid }.queuedPrompts,
            )
            assertEquals("立即发送排队消息未成功: 中断超时", store.state.value.promptErrorText)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun uiSupportsInlineEditAndSendNowAndHidesActionsForReadOnlyHostQueue() = runComposeUiTest {
        val sid = "sess_ui_queue_actions"
        val transport = FakeHubTransport()
        val editableMeta = SessionMeta(
            id = sid,
            engineId = "claude",
            cwd = "/Users/dev/project",
            title = "UI 队列操作验证",
            state = SessionState.RUNNING,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 0,
            queuedPrompts = listOf("排队消息 Alpha", "排队消息 Beta"),
            queuedPromptsEditable = true,
        )
        transport.sessions.add(editableMeta)
        transport.sessionEventsMap[sid] = mutableListOf(
            AgentEvent.UserMessage(0, sid, 1_000L, "u_0", "当前主任务"),
        )

        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, transport) }
            store = created
            Box(modifier = Modifier.size(width = 402.dp, height = 874.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }
        waitForIdle()
        runOnIdle { store.selectSession(sid) }
        waitForIdle()

        // Action buttons are visible for Hub-managed queues
        onNodeWithTag("queued_prompts_card", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("queued_prompt_send_now_0").assertIsDisplayed()
        onNodeWithTag("queued_prompt_edit_0").assertIsDisplayed()
        onNodeWithTag("queued_prompt_send_now_1").assertIsDisplayed()
        onNodeWithTag("queued_prompt_edit_1").assertIsDisplayed()
        onNodeWithTag("composer_send_queued_now_btn").assertIsDisplayed()

        // 1. Open inline editor on item 1, cancel -> zero RPC calls
        onNodeWithTag("queued_prompt_edit_1").performClick()
        waitForIdle()
        onNodeWithTag("queued_prompt_edit_input_1").assertIsDisplayed()
        onNodeWithTag("queued_prompt_edit_cancel_1").performClick()
        waitForIdle()
        onNodeWithTag("queued_prompt_edit_input_1").assertDoesNotExist()
        assertEquals(0, transport.editQueuedCalls.size)

        // 2. Re-open inline editor on item 1, modify text, save -> updates card & sends RPC
        onNodeWithTag("queued_prompt_edit_1").performClick()
        waitForIdle()
        onNodeWithTag("queued_prompt_edit_input_1").performTextClearance()
        onNodeWithTag("queued_prompt_edit_input_1").performTextInput("排队消息 Beta 修正版")
        onNodeWithTag("queued_prompt_edit_save_1").performClick()
        waitForIdle()
        onNodeWithTag("queued_prompt_edit_input_1").assertDoesNotExist()
        onNodeWithText("排队消息 Beta 修正版", substring = true, useUnmergedTree = true).assertIsDisplayed()
        assertEquals(1, transport.editQueuedCalls.size)
        assertEquals("排队消息 Beta 修正版", transport.editQueuedCalls.first().text)
        assertEquals("排队消息 Beta", transport.editQueuedCalls.first().expectedText)

        // 3. Click send-now on item 1 -> dispatches item 1 while preserving item 0
        onNodeWithTag("queued_prompt_send_now_1").performClick()
        waitForIdle()
        assertEquals(1, transport.sendQueuedNowCalls.size)
        assertEquals(1, transport.sendQueuedNowCalls.first().index)
        assertEquals("排队消息 Beta 修正版", transport.sendQueuedNowCalls.first().expectedText)
        onNodeWithText("排队消息 Alpha", substring = true, useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("排队消息 Beta 修正版", substring = true, useUnmergedTree = true).assertDoesNotExist()

        // 4. Click composer shortcut "立即发送" -> dispatches remaining item 0
        onNodeWithTag("composer_send_queued_now_btn").performClick()
        waitForIdle()
        assertEquals(2, transport.sendQueuedNowCalls.size)
        assertEquals(0, transport.sendQueuedNowCalls.last().index)
        onNodeWithTag("queued_prompts_card", useUnmergedTree = true).assertDoesNotExist()

        // 5. Passive host terminal queue (`queuedPromptsEditable = false`) hides edit/send-now cleanly
        transport.emitSessionUpdate(
            editableMeta.copy(
                queuedPrompts = listOf("终端托管排队"),
                queuedPromptsEditable = false,
            ),
        )
        waitForIdle()
        onNodeWithTag("queued_prompts_card", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("queued_prompt_cancel_0").assertIsDisplayed()
        onNodeWithTag("queued_prompt_edit_0").assertDoesNotExist()
        onNodeWithTag("queued_prompt_send_now_0").assertDoesNotExist()
        onNodeWithTag("composer_send_queued_now_btn").assertDoesNotExist()
    }
}
