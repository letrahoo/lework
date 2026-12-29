package dev.lework

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.TopicsUiState
import dev.lework.ui.Everforest
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.TopicInspectorPanel
import dev.lework.ui.TopicInspectorSheet
import dev.lework.ui.progress
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TopicProgressTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private val main = SessionMeta(
        id = "main", title = "设计主线", cwd = "/project", engineId = "mock", state = SessionState.IDLE,
        createdAt = 1, updatedAt = 10, lastSeq = 24, topicId = "topic", topicRole = TopicRole.MAIN,
    )
    private val source = TopicEvidenceRef(sessionId = "main", sessionTitle = "设计主线", messageSeq = 0)
    private val next = TopicItem(
        id = "verify", title = "回归", status = TopicItemStatus.PENDING_VERIFY, priority = TopicItemPriority.P1,
        kind = TopicItemKind.VERIFICATION, createdAt = 1, updatedAt = 10, evidence = listOf(source),
    )
    private val done = next.copy(id = "done", title = "迁移", status = TopicItemStatus.DONE, completedAt = 30)
    private val pending = TopicDecision(
        id = "draft", title = "发布策略", summary = "是否需要灰度？", status = TopicDecisionStatus.NEEDS_CONFIRMATION,
        createdAt = 1, updatedAt = 10, evidence = listOf(source.copy(messageSeq = null)),
    )
    private val detail = TopicDetail(
        id = "topic", title = "多端迁移", primaryWorkspace = "/project", createdAt = 1, updatedAt = 20,
        decisions = listOf(pending), items = listOf(next, done), sessions = listOf(main),
    )
    private val ui = TopicsUiState(inspectedTopicId = detail.id, inspectedTopic = detail, inspectedTopicHostId = "b")

    @Test
    fun nextRequiresCompletedDependenciesAndResumeUsesExplicitNonArchivedMain() {
        val blocked = next.copy(id = "cleanup", priority = TopicItemPriority.P0, blockedByIds = listOf(next.id))
        val waiting = next.copy(id = "wait", priority = TopicItemPriority.P0, status = TopicItemStatus.WAITING)
        val recent = main.copy(id = "recent", updatedAt = 42, topicRole = TopicRole.REVIEW)
        val considered = detail.copy(
            sessions = listOf(recent, main.copy(id = "old", archived = true, updatedAt = 100), main),
            items = listOf(
                next.copy(blockedByIds = listOf(done.id)), done, blocked, waiting,
                done.copy(id = "older", updatedAt = 100, completedAt = 15),
                next.copy(id = "proposal", priority = TopicItemPriority.P0, status = TopicItemStatus.NEEDS_CONFIRMATION),
            ),
        )
        val progress = considered.progress()
        assertEquals(main, progress.resume)
        assertEquals(recent, considered.copy(sessions = listOf(recent)).progress().resume)
        assertEquals(next.id, progress.next?.id)
        assertEquals(blocked, progress.blocked)
        assertEquals(next.title, progress.blocker)
        assertEquals(done, progress.completed)
        assertEquals(pending, progress.pendingDecision)
        assertEquals("proposal", progress.pendingItem?.id)
        assertNull(considered.copy(items = listOf(blocked, waiting)).progress().next)
    }

    @Test
    fun narrowPanelShowsSourcesAndRequiresExplicitDecisionChangesAndDelete() = runComposeUiTest {
        var session: String? = null
        var openedSource: TopicEvidenceRef? = null
        var status: TopicDecisionStatus? = null
        var deleted: String? = null
        setContent {
            MaterialTheme {
                TopicInspectorSheet(
                    topicsUi = ui, activeSession = null, onRefresh = {},
                    onNewSessionInTopic = { _, _ -> }, onOpenSession = { session = it },
                    onOpenEvidence = { openedSource = it }, onUnbindSession = {},
                    onOpenDistillSession = { _, _ -> }, onOpenBriefFile = {}, onEditTopic = {},
                    onTogglePin = {}, onToggleArchive = {}, onRequestDeleteTopic = {},
                    onUpsertItem = { _, _ -> }, onDeleteItem = { _, id -> deleted = id },
                    onUpsertDecision = { _, input -> status = input.status },
                    onDeleteDecision = { _, id -> deleted = id },
                    onDismissFeedback = {}, modifier = Modifier.size(300.dp, 400.dp),
                )
            }
        }
        onNodeWithTag("topic_progress_resume").performScrollTo().performClick()
        assertEquals("main", session)
        onNodeWithTag("topic_progress_waiting").assertDoesNotExist()
        onNodeWithTag("topic_progress_next").performScrollTo().performClick()
        onNodeWithText("查看原话 · 设计主线").performScrollTo().performClick()
        assertEquals(source, openedSource)
        onNodeWithContentDescription("删除待跟进").performScrollTo().performClick()
        onNodeWithText("取消").performClick()
        assertNull(deleted)
        onNodeWithTag("topic_progress_completed").performScrollTo().performClick()
        onNodeWithTag("topic_item_done").assertExists()
        onNodeWithTag("topic_progress_decision").performScrollTo().performClick()
        onNodeWithText("查看来源会话 · 设计主线").performScrollTo().performClick()
        assertEquals(source.copy(messageSeq = null), openedSource)
        onNodeWithTag("topic_decision_status_draft").performScrollTo().performClick()
        assertNull(status)
        onNodeWithText("设为已拍板").performClick()
        assertEquals(TopicDecisionStatus.ACTIVE, status)
        onNodeWithContentDescription("删除决策").performScrollTo().performClick()
        assertNull(deleted)
        onNodeWithTag("topic_record_confirm_delete").performClick()
        assertEquals("draft", deleted)
    }

    @Test
    fun inspectingAnotherHostDoesNotExposeItsChatActionsOnTheCurrentHost() = runComposeUiTest {
        val example = detail.copy(
            title = "多端草稿同步",
            goal = "在电脑和手机间切换时，保留未发送的内容。",
            primaryWorkspace = "/workspace/console",
            briefPath = "/workspace/console/BRIEF.md",
            items = listOf(
                next.copy(title = "跨端切换后恢复草稿", acceptanceCriteria = "正文和附件均能恢复，无重复内容。"),
                done.copy(title = "统一桌面与移动端的草稿格式"),
            ),
            decisions = listOf(pending.copy(title = "是否分批开放同步功能？", evidence = listOf(source))),
        )
        val state = ConsoleUiState(
            activeSessionHostId = "a", sessions = listOf(main), activeSessionId = main.id,
            topicsUi = ui.copy(inspectedTopic = example),
        )
        assertEquals(main, state.activeSession)
        setContent {
            val scope = rememberCoroutineScope()
            val store = remember { ConsoleStore(scope, FakeHubTransport()) }
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(Modifier.size(360.dp, 700.dp).background(Everforest.Bg1).testTag("topic_progress_preview")) {
                    TopicInspectorPanel(
                        state = state, store = store, onNewSessionInTopic = { _, _ -> },
                        onEditTopic = {}, onRequestDeleteTopic = {},
                    )
                }
            }
        }
        onNodeWithTag("topic_inspector_sync_active").assertDoesNotExist()
        onNodeWithTag("topic_inspector_distill_active").assertDoesNotExist()
        onNodeWithTag("topic_progress_resume").assertExists()
        onNodeWithText("查看原话 · 设计主线").assertExists()

        fun capture(name: String) {
            val dir = System.getenv("LEWORK_TOPIC_CAPTURE_DIR")?.takeIf { it.isNotBlank() } ?: return
            waitForIdle()
            val bitmap = onNodeWithTag("topic_progress_preview").captureToImage().asSkiaBitmap()
            val data = checkNotNull(org.jetbrains.skia.Image.makeFromBitmap(bitmap).encodeToData())
            java.io.File(dir).mkdirs()
            java.io.File(dir, "$name.png").writeBytes(data.bytes)
        }
        capture("topic_progress")
        onNodeWithTag("topic_tab_decisions").performClick()
        onNodeWithTag("topic_decision_draft").assertExists()
        capture("topic_decision_evidence")
    }
}
