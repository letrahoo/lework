package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.TopicSyncComposerStrip
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class TopicChangesTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private val topic = TopicSummary(
        id = "one", title = "迁移", primaryWorkspace = "/project", linkedWorkspaces = listOf("/task"),
        createdAt = 5, updatedAt = 9,
    )
    private val session = SessionMeta(
        id = "s", title = "设计", engineId = "claude", cwd = "/task", state = SessionState.IDLE,
        createdAt = 100, updatedAt = 200, lastSeq = 1,
    )
    private val preview = TopicContextPreview(
        topicId = topic.id, topicTitle = topic.title, intent = TopicIntent.GENERAL, promptPrefix = "本轮新增验收事项",
        hasChanges = true, incremental = true, revision = "revision-1", itemCount = 1,
    )

    @Test
    fun manualChoiceBeatsLinkedWorkspacesAndAmbiguityNeverDependsOnOrdering() {
        val other = topic.copy(id = "two")
        fun match(s: SessionMeta, vararg topics: TopicSummary) = resolveEffectiveTopicForSession(s, topics.toList())?.id
        assertEquals(topic.id, match(session, topic))
        assertNull(match(session, topic, other))
        assertNull(match(session, other, topic))
        assertNull(match(session.copy(topicExcluded = true), topic))
        assertNull(match(session.copy(topicId = "missing"), topic))
        assertEquals(topic.id, match(session.copy(topicId = topic.id), other, topic))
        assertEquals(topic.id, match(session.copy(cwd = "/other", workspaces = listOf("/other", "/task")), topic))
        assertNull(match(session, topic.copy(status = TopicStatus.ARCHIVED)))
    }

    @Test
    fun changesCanBePreviewedDismissedOrApplied() = runComposeUiTest {
        var applied = false
        var dismissed = false
        setContent {
            MaterialTheme {
                TopicSyncComposerStrip(
                    PendingTopicSyncState(topic.id, topic.title, session.id, null, preview),
                    onOpenTopicInspector = {}, onApply = { applied = true }, onClear = { dismissed = true },
                )
            }
        }
        onNodeWithTag("topic_changes_strip").assertExists()
        onNodeWithText("预览").performClick()
        onNodeWithText(preview.promptPrefix).assertExists()
        assertFalse(applied)
        onNodeWithContentDescription("忽略本次变化").performClick()
        assertTrue(dismissed)
        onNodeWithTag("topic_changes_apply").performClick()
        assertTrue(applied)
    }

    @Test
    fun previewIsReadOnlyAndSelectionTravelsWithTheActualPrompt() = runTest {
        val fake = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY, TOPIC_CHANGES_CAPABILITY)
            sessions.add(session.copy(topicId = topic.id))
            fakeTopics.add(TopicDetail(id = topic.id, title = topic.title, primaryWorkspace = "/project", createdAt = 5, updatedAt = 9))
        }
        val sent = mutableListOf<SessionPromptParams>()
        var current = preview
        val transport = object : HubTransport by fake {
            override suspend fun previewTopicChanges(topicId: String, sessionId: String, intent: TopicIntent) = current
            override suspend fun sendPromptWithTopic(params: SessionPromptParams): String {
                sent += params
                current = current.copy(hasChanges = false)
                return "t"
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            assertNotNull(store.state.value.activeSuggestedTopicSync)
            assertNull(store.state.value.activePendingTopicSync)
            store.topicController.dismissSuggestedChanges()
            assertNull(store.state.value.activeSuggestedTopicSync)
            current = current.copy(revision = "revision-2")
            store.topicController.onHostTopicsUpdated(store.state.value.effectiveActiveHostId.orEmpty(), listOf(topic.copy(updatedAt = 10)))
            runCurrent()
            store.topicController.applySuggestedChanges()
            runCurrent()
            assertEquals(current, store.state.value.activePendingTopicSync?.preview)
            store.topicController.clearPendingTopicSync(topic.id, session.id)
            runCurrent()
            assertNull(store.state.value.activePendingTopicSync)
            assertTrue(fake.syncTopicToSessionCalls.isEmpty())
            store.topicController.syncTopicToSession(topic.id, session.id)
            runCurrent()
            store.sendPrompt("继续")
            runCurrent()
            assertEquals("revision-2", sent.single().topicSync?.revision)
            assertEquals("继续", sent.single().text)
            assertNull(store.state.value.activePendingTopicSync)
            assertNull(store.state.value.activeSuggestedTopicSync)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun slowAcknowledgementPreservesTheNextChoiceAndConflictRequiresNewApproval() = runTest {
        val fake = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY, TOPIC_CHANGES_CAPABILITY)
            sessions.add(session.copy(topicId = topic.id))
            fakeTopics.add(TopicDetail(id = topic.id, title = topic.title, primaryWorkspace = "/project", createdAt = 5, updatedAt = 9))
        }
        val sent = mutableListOf<SessionPromptParams>()
        val firstResponse = CompletableDeferred<Unit>()
        var current = preview.copy(incremental = false)
        val transport = object : HubTransport by fake {
            override suspend fun previewTopicChanges(topicId: String, sessionId: String, intent: TopicIntent) =
                current.copy(intent = intent)

            override suspend fun sendPromptWithTopic(params: SessionPromptParams): String {
                sent += params
                when (sent.size) {
                    1 -> firstResponse.await()
                    2 -> {
                        current = current.copy(revision = "revision-3", promptPrefix = "需要重新确认的变更")
                        throw RpcCallException(ErrorCode.CONFLICT, "专题内容已变化，请重新预览后同步。")
                    }
                    else -> current = current.copy(hasChanges = false)
                }
                return "t"
            }
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(session.id)
            runCurrent()
            store.topicController.syncTopicToSession(topic.id, session.id)
            runCurrent()
            store.sendPrompt("第一条")
            runCurrent()
            assertEquals("revision-1", sent.single().topicSync?.revision)
            current = current.copy(revision = "revision-2")
            store.topicController.syncTopicToSession(topic.id, session.id, intent = TopicIntent.REVIEW)
            runCurrent()
            firstResponse.complete(Unit)
            runCurrent()
            assertEquals("revision-2", store.state.value.activePendingTopicSync?.preview?.revision)
            store.sendPrompt("第二条")
            runCurrent()
            assertEquals("revision-2", sent.last().topicSync?.revision)
            assertEquals("第二条", store.state.value.turnRecoveryBanner?.failedPromptText)
            assertNull(store.state.value.activePendingTopicSync)
            val fresh = assertNotNull(store.state.value.activeSuggestedTopicSync)
            assertEquals("revision-3", fresh.preview.revision)
            assertEquals(TopicIntent.REVIEW, fresh.preview.intent)
            assertEquals(2, sent.size)
            store.topicController.applySuggestedChanges()
            store.retryLastTurn()
            runCurrent()
            assertEquals("第二条", sent.last().text)
            assertEquals("revision-3", sent.last().topicSync?.revision)
            assertNull(store.state.value.activePendingTopicSync)
            assertNull(store.state.value.turnRecoveryBanner)
        } finally {
            scope.cancel()
        }
    }
}
