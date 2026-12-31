package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.TopicSyncComposerStrip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class TopicChangesTest {
    private val topic = TopicSummary(
        id = "t1", title = "专题一", primaryWorkspace = "/project",
        status = TopicStatus.ACTIVE, createdAt = 1, updatedAt = 5,
    )
    private val session = SessionMeta(
        id = "s1", engineId = "codex", title = "主线", cwd = "/project",
        state = SessionState.IDLE, lastSeq = 0, createdAt = 1, updatedAt = 5,
    )
    private val preview = TopicContextPreview(
        topicId = "t1", topicTitle = "专题一", intent = TopicIntent.GENERAL,
        promptPrefix = "<topic_context>delta</topic_context>",
        incremental = true, hasChanges = true, revision = "revision-1",
    )

    @Test
    fun manualChoiceBeatsLinkedWorkspacesAndAmbiguityNeverDependsOnOrdering() {
        val first = topic.copy(id = "a", linkedWorkspaces = listOf("/project/worktrees/shared"))
        val second = topic.copy(id = "b", linkedWorkspaces = listOf("/project/worktrees/shared"))
        fun match(session: SessionMeta, vararg topics: TopicSummary) =
            resolveEffectiveTopicForSession(session, topics.toList())?.id
        assertEquals("a", match(session.copy(cwd = "/project/worktrees/shared"), first))
        assertEquals("b", match(session.copy(cwd = "/project/worktrees/shared", topicId = "b"), first, second))
        assertNull(match(session.copy(cwd = "/project/worktrees/shared", topicExcluded = true), first))
        assertNull(match(session.copy(cwd = "/project/worktrees/shared"), first, second))
        assertNull(match(session.copy(cwd = "/project/worktrees/shared"), second, first))
        assertNull(match(session.copy(cwd = "/home/alice"), first.copy(linkedWorkspaces = listOf("/home/alice"))))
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
    fun saveTopicBriefAndCopyLegacyTrackedPreserveAllFollowUpItemsAndEvidence() = runTest {
        val evidence = listOf(
            TopicEvidenceRef(
                sessionId = "fixture-source",
                sessionTitle = "验收会话",
                messageSeq = 37,
                note = "复测须保留手工草稿",
            ),
        )
        val legacyDetail = TopicDetail(
            id = topic.id,
            title = topic.title,
            goal = "统一简报为唯一真相",
            primaryWorkspace = "/project",
            briefPath = "/project/BRIEF.md",
            briefContent = "# 专题一\n\n既有背景说明。",
            decisions = listOf(
                TopicDecision(
                    id = "d1",
                    title = "采用控制面 MCP",
                    summary = "移除后台正则自动同步",
                    status = TopicDecisionStatus.ACTIVE,
                    rationale = "零后台烧 Token",
                    evidence = evidence,
                    createdAt = 1,
                    updatedAt = 2,
                ),
            ),
            items = listOf(
                TopicItem(
                    id = "i1",
                    title = "补齐并发写保护",
                    summary = "避免多会话同时改写同一文件",
                    kind = TopicItemKind.RISK,
                    priority = TopicItemPriority.P0,
                    status = TopicItemStatus.IN_PROGRESS,
                    acceptanceCriteria = "单测覆盖",
                    evidence = evidence,
                    createdAt = 1,
                    updatedAt = 2,
                ),
                TopicItem(
                    id = "i2",
                    title = "清理旧接口",
                    kind = TopicItemKind.CLEANUP,
                    priority = TopicItemPriority.P1,
                    status = TopicItemStatus.WAITING,
                    waitingFor = "夜班反馈",
                    blockedByIds = listOf("i1"),
                    acceptanceCriteria = "历史草稿可恢复",
                    evidence = evidence,
                    createdAt = 1,
                    updatedAt = 2,
                ),
            ),
            links = listOf(TopicExternalLink(label = "PR #234", url = "https://github.com/letrahoo/lework/pull/234")),
            createdAt = 5,
            updatedAt = 9,
        )
        val fake = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY)
            fakeTopics.add(legacyDetail)
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, fake)
            store.bootstrapOrConnect()
            runCurrent()
            store.topicController.openTopicInspector(topic.id)
            runCurrent()

            store.topicController.consolidateLegacyTrackedToBrief(legacyDetail)
            runCurrent()

            val updated = store.state.value.topicsUi.inspectedTopic!!
            // Non-destructive: original structured records stay intact and readable.
            assertEquals(1, updated.decisions.size)
            assertEquals(2, updated.items.size)
            val brief = updated.briefContent.orEmpty()
            assertTrue(brief.contains("既有背景说明"))
            assertTrue(brief.contains("采用控制面 MCP"))
            assertTrue(brief.contains("补齐并发写保护"))
            val secondLine = brief.lineSequence().firstOrNull { it.contains("清理旧接口") }
            assertTrue(secondLine != null)
            assertTrue(secondLine.contains("依赖：补齐并发写保护"))
            assertTrue(secondLine.contains("等待：夜班反馈"))
            assertTrue(secondLine.contains("验收：历史草稿可恢复"))
            assertTrue(secondLine.contains("验收会话 (fixture-source)#37：复测须保留手工草稿"))
            assertTrue(brief.contains("PR #234"))

            // Idempotent: calling again does not duplicate already-copied legacy sections.
            val secondPass = buildConsolidatedTopicBriefMarkdown(updated)
            assertEquals(brief.trimEnd(), secondPass.trimEnd())
        } finally {
            scope.cancel()
        }
    }
}
