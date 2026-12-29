package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.DesktopTopicSidebarRow
import dev.lework.ui.MobileTopicSidebarRow
import dev.lework.ui.TopicInspectorSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class TopicAutoProgressUiTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private fun makeTopicDetail(
        doneCount: Int = 2,
        openCount: Int = 2,
        autoSyncSummary: String? = "已从 BRIEF.md 自动同步：2 项已完成",
        sessions: List<SessionMeta> = emptyList(),
    ): TopicDetail {
        val items = buildList {
            repeat(doneCount) { idx ->
                add(
                    TopicItem(
                        id = "done_$idx",
                        title = "P0-${idx + 1} 已完成事项",
                        kind = TopicItemKind.RISK,
                        priority = TopicItemPriority.P0,
                        status = TopicItemStatus.DONE,
                        createdAt = 100L,
                        updatedAt = 200L,
                        completedAt = 200L,
                    ),
                )
            }
            repeat(openCount) { idx ->
                add(
                    TopicItem(
                        id = "open_$idx",
                        title = "P1-${idx + 1} 进行中事项",
                        kind = TopicItemKind.FOLLOWUP,
                        priority = TopicItemPriority.P1,
                        status = TopicItemStatus.IN_PROGRESS,
                        createdAt = 100L,
                        updatedAt = 200L,
                    ),
                )
            }
        }
        return TopicDetail(
            id = "topic_auto",
            title = "线上发布收口",
            goal = "实时进度自动同步",
            primaryWorkspace = "/workspace/demo",
            briefPath = "/workspace/demo/BRIEF.md",
            status = TopicStatus.ACTIVE,
            pinned = true,
            sessionCount = sessions.size,
            openItemCount = openCount,
            doneItemCount = doneCount,
            pendingVerifyCount = 0,
            needsConfirmationCount = 0,
            p0Count = 0,
            waitingCount = 0,
            decisionCount = 1,
            lastAutoSyncAt = if (autoSyncSummary != null) 300L else null,
            lastAutoSyncSummary = autoSyncSummary,
            createdAt = 100L,
            updatedAt = 300L,
            items = items,
            sessions = sessions,
        )
    }

    @Test
    fun topicsUpdatedPushRefreshesInspectorAndDraftPreviewAutomatically() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY)
            fakeTopics.add(makeTopicDetail(doneCount = 1, openCount = 3, autoSyncSummary = null))
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Inspect topic and start a draft bound to it
            store.topicController.openTopicInspector("topic_auto")
            store.topicController.startNewDraftInTopic(store.state.value.topics.first(), intent = TopicIntent.CODING)
            runCurrent()
            assertEquals(1, store.state.value.topicsUi.inspectedTopic?.doneItemCount)
            val initialComposeCalls = transport.composeTopicContextCalls.size

            // Hub pushes topics.updated after BRIEF.md or turn.done auto-sync (no manual click!)
            transport.fakeTopics[0] = makeTopicDetail(
                doneCount = 3,
                openCount = 1,
                autoSyncSummary = "已从 BRIEF.md 自动同步：2 项已完成",
            )
            transport.emitTopicsUpdate()
            runCurrent()

            assertEquals(3, store.state.value.topics.first().doneItemCount)
            assertEquals(1, store.state.value.topics.first().openItemCount)
            assertEquals(3, store.state.value.topicsUi.inspectedTopic?.doneItemCount)
            assertEquals(
                "已从 BRIEF.md 自动同步：2 项已完成",
                store.state.value.topicsUi.inspectedTopic?.lastAutoSyncSummary,
            )
            // Draft context preview automatically re-composed with fresh topic state
            assertTrue(transport.composeTopicContextCalls.size > initialComposeCalls)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sidebarCardsShowProgressTrackOnlyWhenItemsExist() = runComposeUiTest {
        val activeSummary = TopicSummary(
            id = "topic_prog",
            title = "发布收口",
            primaryWorkspace = "/workspace/demo",
            status = TopicStatus.ACTIVE,
            openItemCount = 1,
            doneItemCount = 3,
            decisionCount = 2,
            createdAt = 100L,
            updatedAt = 200L,
        )
        val emptySummary = TopicSummary(
            id = "topic_empty",
            title = "纯方案探讨",
            primaryWorkspace = "/workspace/demo",
            status = TopicStatus.ACTIVE,
            openItemCount = 0,
            doneItemCount = 0,
            createdAt = 100L,
            updatedAt = 200L,
        )
        val activeGroup = TopicSidebarGroup(
            topic = activeSummary,
            sessions = emptyList(),
            runningCount = 0,
            waitingPermissionCount = 0,
            draftCount = 0,
            unreadCount = 0,
            hasConcurrentWriters = false,
        )
        val emptyGroup = TopicSidebarGroup(
            topic = emptySummary,
            sessions = emptyList(),
            runningCount = 0,
            waitingPermissionCount = 0,
            draftCount = 0,
            unreadCount = 0,
            hasConcurrentWriters = false,
        )

        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(320.dp, 260.dp)) {
                    Column {
                        DesktopTopicSidebarRow(
                            group = activeGroup,
                            collapsed = false,
                            inspected = false,
                            onToggleCollapse = {},
                            onInspectTopic = {},
                            onNewSessionInTopic = {},
                            onTogglePin = {},
                            onEditTopic = {},
                            onToggleArchive = {},
                            onDeleteTopic = {},
                        )
                        DesktopTopicSidebarRow(
                            group = emptyGroup,
                            collapsed = false,
                            inspected = false,
                            onToggleCollapse = {},
                            onInspectTopic = {},
                            onNewSessionInTopic = {},
                            onTogglePin = {},
                            onEditTopic = {},
                            onToggleArchive = {},
                            onDeleteTopic = {},
                        )
                        MobileTopicSidebarRow(
                            group = activeGroup,
                            collapsed = false,
                            inspected = false,
                            onToggleCollapse = {},
                            onInspectTopic = {},
                            onNewSessionInTopic = {},
                            onTogglePin = {},
                            onEditTopic = {},
                            onToggleArchive = {},
                            onDeleteTopic = {},
                        )
                    }
                }
            }
        }

        onNodeWithTag("topic_progress_bar_topic_prog", useUnmergedTree = true).assertExists()
        onNodeWithTag("mobile_topic_progress_bar_topic_prog", useUnmergedTree = true).assertExists()
        onNodeWithTag("topic_progress_bar_topic_empty", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun topicInspectorDisplaysLiveProgressBarAndAutoSyncSummary() = runComposeUiTest {
        val detail = makeTopicDetail(
            doneCount = 2,
            openCount = 2,
            autoSyncSummary = "已从 BRIEF.md 自动同步：2 项已完成",
        )
        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(380.dp, 680.dp)) {
                    TopicInspectorSheet(
                        topicsUi = TopicsUiState(
                            inspectedTopicId = detail.id,
                            inspectedTopic = detail,
                        ),
                        activeSession = null,
                        onRefresh = {},
                        onNewSessionInTopic = { _, _ -> },
                        onOpenSession = {},
                        onUnbindSession = {},
                        onOpenDistillSession = { _, _ -> },
                        onOpenBriefFile = {},
                        onEditTopic = {},
                        onTogglePin = {},
                        onToggleArchive = {},
                        onRequestDeleteTopic = {},
                        onUpsertItem = { _, _ -> },
                        onDeleteItem = { _, _ -> },
                        onUpsertDecision = { _, _ -> },
                        onDeleteDecision = { _, _ -> },
                        onDismissFeedback = {},
                    )
                }
            }
        }

        onNodeWithTag("topic_inspector_progress_card").assertIsDisplayed()
        onNodeWithText("2/4 (50%)").assertIsDisplayed()
        onNodeWithTag("topic_inspector_autosync_status").assertIsDisplayed()
        onNodeWithText("已从 BRIEF.md 自动同步：2 项已完成").assertIsDisplayed()
    }
}
