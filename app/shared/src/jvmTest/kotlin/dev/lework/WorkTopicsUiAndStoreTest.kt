package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.*
import dev.lework.ui.desktop.DesktopComposer
import dev.lework.ui.desktop.DesktopSidebar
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class WorkTopicsUiAndStoreTest {
    @BeforeTest fun setUp() = JvmPlatformTestHooks.reset()
    @AfterTest fun tearDown() = JvmPlatformTestHooks.reset()

    private fun sampleTopicDetail(
        id: String = "topic_alpha",
        title: String = "多端同步重构",
        workspace: String = "/workspace/lework",
        pinned: Boolean = false,
        updatedAt: Long = 2000L,
    ) = TopicDetail(
        id = id,
        title = title,
        goal = "打通专题简报与跨会话待跟进",
        primaryWorkspace = workspace,
        briefPath = "$workspace/BRIEF.md",
        status = TopicStatus.ACTIVE,
        pinned = pinned,
        openItemCount = 1,
        p0Count = 1,
        decisionCount = 1,
        createdAt = 1000L,
        updatedAt = updatedAt,
        decisions = listOf(
            TopicDecision(
                id = "dec_1",
                title = "目录内专题与独立会话并列",
                summary = "按最近活跃时间平权混排，置顶优先",
                status = TopicDecisionStatus.ACTIVE,
                createdAt = 1000L,
                updatedAt = 1500L,
            ),
        ),
        items = listOf(
            TopicItem(
                id = "item_1",
                title = "补齐移动端与桌面端 UI 验收",
                kind = TopicItemKind.VERIFICATION,
                priority = TopicItemPriority.P0,
                status = TopicItemStatus.IN_PROGRESS,
                createdAt = 1000L,
                updatedAt = 1800L,
            ),
        ),
    )

    @Test
    fun topicDraftComposesIntentContextAndStandaloneDraftStaysUnbound() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY)
            fakeTopics.add(sampleTopicDetail())
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            assertTrue(store.state.value.activeHubSupportsTopics)
            assertEquals(1, store.state.value.topics.size)
            val topicSummary = store.state.value.topics.single()

            // Start draft bound to Topic -> composes CODING context
            store.topicController.startNewDraftInTopic(topicSummary, intent = TopicIntent.CODING)
            runCurrent()
            val binding = store.state.value.activeDraftTopicBinding
            assertNotNull(binding)
            assertEquals("topic_alpha", binding.topicId)
            assertEquals(TopicIntent.CODING, binding.intent)
            assertNotNull(binding.preview)
            assertTrue(binding.preview.promptPrefix.contains("coding"))

            // Switch intent -> re-composes REVIEW context
            store.topicController.setDraftTopicIntent(TopicIntent.REVIEW)
            runCurrent()
            assertEquals(TopicIntent.REVIEW, store.state.value.activeDraftTopicBinding?.intent)
            assertTrue(store.state.value.activeDraftTopicBinding?.preview?.promptPrefix.orEmpty().contains("review"))

            // Sending prompt creates session bound to Topic and clears draftBinding
            store.sendPrompt("请帮我评审当前改动")
            runCurrent()
            assertEquals(1, transport.createSessionInTopicCalls.size)
            assertEquals("topic_alpha", transport.createSessionInTopicCalls.single().first)
            assertEquals(TopicIntent.REVIEW, transport.createSessionInTopicCalls.single().third)
            assertNull(store.state.value.activeDraftTopicBinding)

            // Normal new draft session stays completely standalone (does not bind to any Topic)
            store.startNewDraftSession()
            runCurrent()
            assertNull(store.state.value.activeDraftTopicBinding)
            store.sendPrompt("临时查一个独立问题")
            runCurrent()
            assertEquals(1, transport.createSessionInTopicCalls.size)
            assertNull(store.state.value.activeSession?.topicId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun topicStoreBindUnbindDistillAndUnlockNoticeWorkEndToEnd() = runTest {
        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY)
            fakeTopics.add(sampleTopicDetail())
            fakeUnlockedItemIdsOnUpsert = listOf("item_cleanup_1")
            sessions.add(
                SessionMeta(
                    id = "sess_standalone",
                    engineId = "claude",
                    cwd = "/workspace/lework",
                    title = "独立排查会话",
                    state = SessionState.IDLE,
                    createdAt = 100L,
                    updatedAt = 5000L,
                    lastSeq = 5,
                ),
            )
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Bind standalone session -> joins Topic; unbind -> returns to standalone
            store.topicController.bindSessionToTopic("sess_standalone", "topic_alpha", TopicRole.DEBUG)
            runCurrent()
            assertEquals("topic_alpha", store.state.value.sessions.first { it.id == "sess_standalone" }.topicId)
            assertEquals(TopicRole.DEBUG, store.state.value.sessions.first { it.id == "sess_standalone" }.topicRole)

            store.topicController.bindSessionToTopic("sess_standalone", null, null)
            runCurrent()
            assertNull(store.state.value.sessions.first { it.id == "sess_standalone" }.topicId)

            // Completing blocker surfaces unlocked-items notice
            store.topicController.openTopicInspector("topic_alpha")
            runCurrent()
            store.topicController.upsertItem(
                topicId = "topic_alpha",
                input = TopicItemInput(id = "item_1", title = "补齐验收", status = TopicItemStatus.DONE),
            )
            runCurrent()
            assertTrue(store.state.value.topicsUi.noticeText.orEmpty().contains("解锁 1 项"))

            // Distill session extracts drafts & applies selected items/decisions
            store.topicController.openDistillDialog("sess_standalone", targetTopicId = "topic_alpha")
            runCurrent()
            val extracted = store.state.value.topicsUi.distillResult
            assertNotNull(extracted)
            assertEquals(1, extracted.decisions.size)
            assertEquals(1, extracted.items.size)
            store.topicController.applyDistilledUpdates(
                topicId = "topic_alpha",
                decisions = extracted.decisions,
                items = extracted.items,
                alsoBindSession = true,
            )
            runCurrent()
            assertFalse(store.state.value.topicsUi.isDistillOpen)
            assertEquals("topic_alpha", store.state.value.sessions.first { it.id == "sess_standalone" }.topicId)
            assertEquals(2, transport.fakeTopics.single().decisions.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun desktopSidebarRendersTopicAndStandaloneSessionAsSiblings() = runComposeUiTest {
        val topic = TopicSummary(
            id = "topic_geo",
            title = "核心预览能力",
            primaryWorkspace = "/workspace/demo",
            status = TopicStatus.ACTIVE,
            openItemCount = 2,
            p0Count = 1,
            createdAt = 100L,
            updatedAt = 2000L,
        )
        val childSess = SessionMeta(
            id = "sess_in_topic",
            engineId = "claude",
            cwd = "/workspace/demo",
            title = "专题主线开发",
            state = SessionState.IDLE,
            topicId = "topic_geo",
            topicRole = TopicRole.MAIN,
            createdAt = 100L,
            updatedAt = 2000L,
            lastSeq = 3,
        )
        val peerSess = SessionMeta(
            id = "sess_peer",
            engineId = "claude",
            cwd = "/workspace/demo",
            title = "临时独立排障",
            state = SessionState.IDLE,
            createdAt = 100L,
            updatedAt = 3000L,
            lastSeq = 2,
        )
        var inspectedId: String? = null
        var toggledTopicId: String? = null

        val uiState = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hubCapabilities = setOf("stream", WORK_TOPICS_CAPABILITY),
            sessions = listOf(childSess, peerSess),
            topics = listOf(topic),
        )

        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(300.dp, 640.dp)) {
                    DesktopSidebar(
                        state = uiState,
                        onNewSession = {},
                        onOpenUsage = {},
                        onOpenSettings = {},
                        onCollapseSidebar = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onSwitchHost = {},
                        onPairAnotherHost = {},
                        onSearchQueryChange = {},
                        onToggleArchivedView = {},
                        onTogglePinSession = {},
                        onRequestRenameSession = {},
                        onToggleArchiveSession = { _, _ -> },
                        onInspectTopic = { tid, _ -> inspectedId = tid },
                        onToggleTopicCollapsed = { tid, _ -> toggledTopicId = tid },
                    )
                }
            }
        }

        // Both Topic row and standalone peer session render under the same project
        onNodeWithTag("topic_row_topic_geo").assertExists()
        onNodeWithTag("session_row_sess_peer").assertExists()
        onNodeWithTag("session_row_sess_in_topic").assertExists()

        onNodeWithTag("topic_toggle_topic_geo").performClick()
        assertEquals("topic_geo", toggledTopicId)

        onNodeWithTag("topic_row_topic_geo").performClick()
        assertEquals("topic_geo", inspectedId)
    }

    @Test
    fun composerTopicStripExpandsContextPreviewAndInspectorAddsItem() = runComposeUiTest {
        val detail = sampleTopicDetail()
        var selectedIntent: TopicIntent? = null
        var includeFlag: Boolean? = null
        var cleared = false
        var addedItemTitle: String? = null

        val draftState = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hubCapabilities = setOf("stream", WORK_TOPICS_CAPABILITY),
            topicsUi = TopicsUiState(
                inspectedTopicId = detail.id,
                inspectedTopic = detail,
                draftBinding = DraftTopicBinding(
                    topicId = detail.id,
                    topicTitle = detail.title,
                    hostId = null,
                    primaryWorkspace = detail.primaryWorkspace,
                    intent = TopicIntent.CODING,
                    includeContext = true,
                    preview = TopicContextPreview(
                        topicId = detail.id,
                        topicTitle = detail.title,
                        intent = TopicIntent.CODING,
                        promptPrefix = "<topic_context>\n# 多端同步重构\n</topic_context>",
                        decisionCount = 1,
                        itemCount = 1,
                    ),
                ),
            ),
        )

        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(640.dp, 720.dp)) {
                    DesktopComposer(
                        state = draftState,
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
                        onSelectDraftTopicIntent = { selectedIntent = it },
                        onToggleDraftTopicIncludeContext = { includeFlag = it },
                        onClearDraftTopicBinding = { cleared = true },
                    )
                }
            }
        }

        onNodeWithTag("draft_topic_composer_strip").assertExists()
        onNodeWithTag("draft_topic_preview_toggle").performClick()
        onNodeWithTag("draft_topic_context_preview_box").assertExists()
        onNodeWithTag("draft_topic_intent_review").performClick()
        assertEquals(TopicIntent.REVIEW, selectedIntent)
        onNodeWithTag("draft_topic_include_toggle").performClick()
        assertEquals(false, includeFlag)
        onNodeWithTag("draft_topic_clear_btn").performClick()
        assertTrue(cleared)

        // Verify TopicInspectorSheet renders and allows adding an item
        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(420.dp, 700.dp)) {
                    TopicInspectorSheet(
                        topicsUi = draftState.topicsUi,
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
                        onUpsertItem = { _, input -> addedItemTitle = input.title },
                        onDeleteItem = { _, _ -> },
                        onUpsertDecision = { _, _ -> },
                        onDeleteDecision = { _, _ -> },
                        onDismissFeedback = {},
                    )
                }
            }
        }

        onNodeWithTag("topic_item_item_1").assertExists()
        onNodeWithTag("topic_btn_add_item").performClick()
        onNodeWithTag("topic_add_item_title").performTextInput("发布前确认权限配置")
        onNodeWithTag("topic_add_item_submit").performClick()
        assertEquals("发布前确认权限配置", addedItemTitle)
    }

    @Test
    fun mobileDrawerRendersTopicAndStandaloneSessionAsSiblings() = runComposeUiTest {
        val topic = TopicSummary(
            id = "topic_mob",
            title = "移动端离线队列",
            primaryWorkspace = "/workspace/demo",
            status = TopicStatus.ACTIVE,
            openItemCount = 1,
            createdAt = 100L,
            updatedAt = 2000L,
        )
        val childSess = SessionMeta(
            id = "sess_mob_in_topic",
            engineId = "claude",
            cwd = "/workspace/demo",
            title = "专题内移动端调试",
            state = SessionState.IDLE,
            topicId = "topic_mob",
            topicRole = TopicRole.DEBUG,
            createdAt = 100L,
            updatedAt = 2000L,
            lastSeq = 3,
        )
        val peerSess = SessionMeta(
            id = "sess_mob_peer",
            engineId = "claude",
            cwd = "/workspace/demo",
            title = "普通独立问答",
            state = SessionState.IDLE,
            createdAt = 100L,
            updatedAt = 3000L,
            lastSeq = 2,
        )
        var inspectedId: String? = null

        val uiState = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hubCapabilities = setOf("stream", WORK_TOPICS_CAPABILITY),
            sessions = listOf(childSess, peerSess),
            topics = listOf(topic),
        )

        setContent {
            MaterialTheme {
                Box(modifier = Modifier.size(340.dp, 680.dp)) {
                    TasksSidebarContent(
                        state = uiState,
                        onNewSession = {},
                        onOpenUsage = {},
                        onSelectFilter = {},
                        onSelectSession = {},
                        onRefresh = {},
                        onLogout = {},
                        onInspectTopic = { tid, _ -> inspectedId = tid },
                    )
                }
            }
        }

        onNodeWithTag("mobile_topic_row_topic_mob").assertExists()
        onNodeWithTag("session_row_sess_mob_peer").assertExists()
        onNodeWithTag("session_row_sess_mob_in_topic").assertExists()
        onNodeWithTag("mobile_topic_row_topic_mob").performClick()
        assertEquals("topic_mob", inspectedId)
    }

    @Test
    fun skipTopicContextMidSessionSyncAndRoleHintWorkEndToEnd() = runTest {
        assertEquals(TopicRole.REVIEW, inferTopicRoleFromTitleHint("上线前代码与设计深度评审"))
        assertEquals(TopicRole.DEBUG, inferTopicRoleFromTitleHint("排查创建 Channel 403 权限问题"))
        assertEquals(TopicRole.DESIGN, inferTopicRoleFromTitleHint("AI UGC 需求技术方案"))
        assertEquals(TopicRole.MAIN, inferTopicRoleFromTitleHint("AI UGC 需求主线"))
        assertNull(inferTopicRoleFromTitleHint("今天吃什么"))

        val transport = FakeHubTransport().apply {
            customCapabilities = listOf("stream", "approvals", WORK_TOPICS_CAPABILITY)
            fakeTopics.add(sampleTopicDetail())
            sessions.add(
                SessionMeta(
                    id = "sess_existing",
                    engineId = "claude",
                    cwd = "/workspace/lework",
                    title = "已有老会话",
                    state = SessionState.IDLE,
                    topicId = "topic_alpha",
                    createdAt = 100L,
                    updatedAt = 2000L,
                    lastSeq = 5,
                ),
            )
        }
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // 1. Disabling includeContext sends skipTopicContext = true
            val summary = store.state.value.topics.single()
            store.topicController.startNewDraftInTopic(summary, intent = TopicIntent.CODING)
            runCurrent()
            store.topicController.setDraftTopicIncludeContext(false)
            runCurrent()
            store.sendPrompt("跳过上下文注入")
            runCurrent()
            assertEquals(true, transport.createSessionSkipContextCalls.lastOrNull())

            // 2. Mid-session sync queues banner, clears on cancel, and auto-consumes on sendPrompt
            store.selectSession("sess_existing")
            runCurrent()
            store.topicController.syncTopicToSession("topic_alpha", "sess_existing")
            runCurrent()
            assertNotNull(store.state.value.activePendingTopicSync)
            assertEquals("topic_alpha", store.state.value.activePendingTopicSync?.topicId)

            store.topicController.clearPendingTopicSync("topic_alpha", "sess_existing")
            runCurrent()
            assertNull(store.state.value.activePendingTopicSync)
            assertEquals(true, transport.syncTopicToSessionCalls.lastOrNull()?.third)

            store.topicController.syncTopicToSession("topic_alpha", "sess_existing")
            runCurrent()
            assertNotNull(store.state.value.activePendingTopicSync)
            store.sendPrompt("按最新专题状态继续")
            runCurrent()
            assertNull(store.state.value.activePendingTopicSync)
        } finally {
            scope.cancel()
        }
    }
}
