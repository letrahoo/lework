package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.ui.ConversationStreamView
import dev.lework.ui.desktop.ProvideEverforestContextMenu
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class MessageForkActionsTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()
    @Test fun desktopRightClickUsesTheClickedPromptNotIdenticalTextOrTheWholeSession() = exercise(true)
    @Test fun mobileLongPressKeepsCopyAndForksAtTheWholePromptNotTheSelectedWord() = exercise(false)
    @Test fun attachmentOnlyBubbleCanForkWithoutSeedingSyntheticTextOrOpeningTheImage() = exercise(false, attachment = true)

    private fun exercise(desktop: Boolean, attachment: Boolean = false) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val id = "source"
        val parent = SessionMeta(id = id, title = "会话", engineId = "claude", cwd = "/tmp/workspace", state = SessionState.IDLE,
            createdAt = 1, updatedAt = 9, lastSeq = 3)
        val full = "Compare search results and keep older notes visible."
        val fake = FakeHubTransport().apply {
            customCapabilities = listOf(SESSION_MEMORY_FORK_CAPABILITY, SESSION_CURSOR_FORK_CAPABILITY)
            customEngines = listOf(EngineInfo(id = "claude", displayName = "Claude Code", kind = EngineKind.CLI,
                status = EngineStatus(installed = true, ready = true), capabilities = EngineCapabilities(
                    permissions = true, images = true, modelSwitch = true, modes = true, history = true, cancel = true, fork = true)))
            sessions.add(parent)
            sessionEventsMap[id] = mutableListOf(AgentEvent.UserMessage(0, id, 1, "first", full),
                AgentEvent.AssistantDelta(1, id, 2, "reply", "A reply, not a prompt."), AgentEvent.UserMessage(2, id, 3, "second", full),
                AgentEvent.UserMessage(3, id, 4, "photo", "（已发送 1 张图片）", imageCount = 1))
        }
        val requests = mutableListOf<String>()
        var wait: CompletableDeferred<Unit>? = null
        val transport = object : HubTransport by fake {
            override suspend fun listForkPoints(sessionId: String): List<String> {
                requests += sessionId; wait?.await(); return listOf("second", "photo")
            }
        }
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope(); store = remember { ConsoleStore(scope, transport) }
            val state by store.state.collectAsState()
            MaterialTheme { ProvideEverforestContextMenu { Box(Modifier.size(if (desktop) 780.dp else 355.dp, 650.dp)) {
                if (state.activeSessionId == id) ConversationStreamView(
                    sessionKey = id, activeSession = state.activeSession, transcript = state.activeTranscript,
                    isSessionRunning = false, onLoadOlder = {}, questionHostId = state.effectiveActiveHostId,
                    forkPointStore = store.takeIf { state.canForkActiveMessage },
                )
            } } }
        }
        runOnIdle { store.bootstrapOrConnect() }; waitUntil(timeoutMillis = 5000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle { store.selectSession(id); store.updateSessionDraft("原会话草稿") }; waitForIdle()
        onNodeWithTag("user_bubble_second", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithText("从这里开分支").assertDoesNotExist()
        assertTrue(requests.isEmpty(), "Reading a conversation must not query native cursors")
        fun openAt(pt: Offset) {
            if (desktop) onRoot().performMouseInput { moveTo(pt); press(MouseButton.Secondary); release(MouseButton.Secondary) }
            else onRoot().performTouchInput { down(pt); advanceEventTime(700L); up() }
            waitForIdle()
        }
        fun closeMenu() {
            if (desktop) onNodeWithTag("everforest_context_menu").performKeyInput { pressKey(Key.Escape) }
            else onNodeWithTag("mobile_selection_clear_btn").performClick()
            waitForIdle()
        }
        fun forkTag(target: String) = if (desktop) "context_menu_item_fork_before_$target" else "mobile_fork_message"
        val reply = onNodeWithText("A reply, not a prompt.", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        openAt(Offset(reply.left + 5f, reply.center.y)); onNodeWithText("从这里开分支").assertDoesNotExist()
        closeMenu(); assertTrue(requests.isEmpty(), "Assistant replies never request a fork point")
        val first = onNodeWithTag("user_bubble_first", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        openAt(first.center); onNodeWithText("从这里开分支").assertDoesNotExist(); closeMenu()
        assertEquals(listOf(id), requests)
        val target = if (attachment) "photo" else "second"
        val bubble = onNodeWithTag("user_bubble_$target", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        if (desktop) {
            // Outside the actual bubble, in what used to be its full-width row bounds.
            openAt(Offset(20f, bubble.center.y)); onNodeWithText("从这里开分支").assertDoesNotExist(); closeMenu()
            assertEquals(1, requests.size)
        }
        val gate = CompletableDeferred<Unit>(); wait = gate
        openAt(if (attachment) bubble.center else Offset(bubble.left + 23f, bubble.top + 20f))
        onNodeWithTag(forkTag(target)).assertDoesNotExist()
        if (!attachment) {
            onNodeWithTag(if (desktop) "context_menu_item_copy_message" else "mobile_selection_copy_btn").assertIsDisplayed()
            closeMenu() // dismiss before the Hub finishes; the late answer must not open a draft or leave an action
        }
        runOnIdle { gate.complete(Unit) }; waitForIdle()
        if (!attachment) {
            onNodeWithTag(forkTag(target)).assertDoesNotExist()
            assertEquals(id, store.state.value.activeSessionId)
            openAt(Offset(bubble.left + 23f, bubble.top + 20f))
        }
        onNodeWithTag(forkTag(target), useUnmergedTree = true).assertIsDisplayed().performClick(); waitForIdle()
        assertEquals(target, store.state.value.activeDraftForkOrigin?.beforeMessageId)
        assertEquals(if (attachment) "" else full, store.state.value.activeDraftText)
        assertEquals("原会话草稿", store.state.value.draftTextFor(id))
        assertEquals(List(if (attachment) 2 else 3) { id }, requests)
        assertTrue(fake.forkCalls.isEmpty(), "Choosing a message only opens a draft; sending creates the branch")
    }
}
