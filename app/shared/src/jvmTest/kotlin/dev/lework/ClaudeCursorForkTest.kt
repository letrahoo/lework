package dev.lework

import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ClaudeCursorForkTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    @Test fun exactBranchDraftDoesNotReplaceOtherDraftsOrRetryAnAmbiguousFork() = runTest {
        val parent = SessionMeta(id = "source", title = "Source", engineId = "claude", cwd = "/tmp/repo",
            state = SessionState.IDLE, createdAt = 1, updatedAt = 2, lastSeq = 1)
        val engine = EngineInfo(id = "claude", displayName = "Claude", kind = EngineKind.CLI,
            status = EngineStatus(installed = true, ready = true),
            capabilities = EngineCapabilities(permissions = true, images = true, modelSwitch = true, modes = true,
                history = true, cancel = true, fork = true))
        val fake = FakeHubTransport().apply {
            customCapabilities = listOf(SESSION_MEMORY_FORK_CAPABILITY, SESSION_CURSOR_FORK_CAPABILITY)
            customEngines = listOf(engine, engine.copy(id = "other"))
            sessions.add(parent)
            sessionEventsMap[parent.id] = mutableListOf(
                AgentEvent.UserMessage(0, parent.id, 1, "first", "same"), AgentEvent.UserMessage(1, parent.id, 2, "second", "same"))
        }
        val rpc = object : HubTransport by fake { override suspend fun listForkPoints(sessionId: String) = listOf("second") }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, rpc)
            store.bootstrapOrConnect(); runCurrent()
            store.startNewDraftSession(); store.updateSessionDraft("unrelated new session draft")
            store.selectSession(parent.id); runCurrent()
            store.updateSessionDraft("unsent parent draft")
            val host = store.state.value.effectiveActiveHostId
            assertEquals(setOf("second"), store.messageForkPoints(host, parent.id))
            assertTrue(store.messageForkPoints("other-host", parent.id).isEmpty())
            store.startForkDraft(parent.id, host, "same", "second")
            assertEquals("same", store.state.value.activeDraftText)
            store.updateSessionDraft("new question")
            store.setDraftForkStrategy(SessionForkStrategy.MEMORY); store.selectEngineAndModel("other")
            assertEquals("claude", store.state.value.selectedEngineId)
            assertEquals(SessionForkStrategy.NATIVE, store.state.value.activeDraftForkOrigin?.strategy)
            assertTrue(fake.forkCalls.isEmpty())
            fake.forkSessionException = RuntimeException("no longer available")
            store.sendPrompt("new question"); runCurrent()
            assertEquals(1, fake.forkCalls.size)
            assertTrue(fake.sentPrompts.isEmpty())
            assertEquals("new question", store.state.value.activeDraftText)
            assertNotNull(store.state.value.promptErrorText)
            store.selectSession(parent.id); runCurrent()
            assertEquals("unsent parent draft", store.state.value.activeDraftText)
            store.startNewDraftSession(); assertEquals("unrelated new session draft", store.state.value.activeDraftText)
            store.selectSession(parent.id); runCurrent(); store.startForkDraft(parent.id, host, "same", "second")
            assertEquals("new question", store.state.value.activeDraftText)
            fake.forkSessionException = null
            fake.sendPromptException = RuntimeException("lost confirmation")
            store.sendPrompt("new question"); runCurrent()
            val child = assertNotNull(store.state.value.activeSessionId)
            assertNotEquals(parent.id, child)
            assertEquals("new question", store.state.value.activeDraftText)
            assertEquals(2, fake.forkCalls.size)
            assertEquals("second", fake.forkCalls.last().beforeMessageId)
            fake.sendPromptException = null
            store.sendPrompt("new question"); runCurrent()
            assertEquals(2, fake.forkCalls.size)
            assertEquals(listOf(child to "new question"), fake.sentPrompts)
        } finally { scope.cancel() }
    }
}
