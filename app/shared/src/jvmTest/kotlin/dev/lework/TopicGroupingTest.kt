package dev.lework

import dev.lework.protocol.IncomingRpcFrame
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.SessionForkOrigin
import dev.lework.protocol.SessionForkStrategy
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicRole
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.WORK_TOPICS_CAPABILITY
import dev.lework.protocol.decodeIncomingRpcFrame
import dev.lework.store.ProjectSidebarEntry
import dev.lework.store.buildProjectTopicBreakdowns
import dev.lework.store.buildSessionProjectGroups
import dev.lework.store.isCollapsibleNoiseSession
import dev.lework.store.topicRoleLabel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class TopicGroupingTest {

    private fun session(
        id: String,
        cwd: String,
        title: String,
        engineId: String = "agy",
        state: SessionState = SessionState.IDLE,
        topicId: String? = null,
        topicRole: TopicRole? = null,
        model: String? = "gemini-neon",
        lastSeq: Int = 10,
        updatedAt: Long = 1000L,
        forkedFrom: SessionForkOrigin? = null,
        artifactCount: Int? = null,
    ) = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        title = title,
        state = state,
        createdAt = updatedAt - 100L,
        updatedAt = updatedAt,
        lastSeq = lastSeq,
        topicId = topicId,
        topicRole = topicRole,
        model = model,
        forkedFrom = forkedFrom,
        artifactCount = artifactCount,
    )

    @Test
    fun `folds cross-directory worktree sessions and multi-engine sessions into parent topic`() {
        val topic = TopicSummary(
            id = "topic_ugc",
            title = "AI UGC 私有预览与发布",
            primaryWorkspace = "/work/sample-app",
            linkedWorkspaces = listOf("/work/sample-app/home-repo/workspaces/online-private-preview"),
            status = TopicStatus.ACTIVE,
            pinned = true,
            sessionCount = 3,
            openItemCount = 4,
            needsConfirmationCount = 1,
            p0Count = 2,
            waitingCount = 1,
            decisionCount = 3,
            createdAt = 1000L,
            updatedAt = 5000L,
        )

        val mainSess = session(
            id = "s_main",
            cwd = "/work/sample-app",
            title = "AI UGC 需求主线",
            engineId = "agy",
            state = SessionState.RUNNING,
            topicId = "topic_ugc",
            topicRole = TopicRole.MAIN,
            updatedAt = 5000L,
        )
        val designSess = session(
            id = "s_design",
            cwd = "/work/sample-app",
            title = "AI UGC 技术方案",
            engineId = "codex",
            state = SessionState.RUNNING,
            topicId = "topic_ugc",
            topicRole = TopicRole.DESIGN,
            updatedAt = 4800L,
        )
        // Resides in a linked sub-worktree directory WITHOUT an explicit topicId
        val reviewSess = session(
            id = "s_review",
            cwd = "/work/sample-app/home-repo/workspaces/online-private-preview",
            title = "上线前代码与设计深度评审",
            engineId = "claude",
            updatedAt = 4900L,
        )
        val adHocSess = session(
            id = "s_adhoc",
            cwd = "/work/sample-app",
            title = "发布冻结窗口规定",
            updatedAt = 4000L,
        )
        val noiseSess = session(
            id = "s_probe",
            cwd = "/work/sample-app",
            title = "Simple Connectivity Test",
            engineId = "claude",
            lastSeq = 2,
            updatedAt = 4500L,
        )

        val breakdowns = buildProjectTopicBreakdowns(
            sessions = listOf(mainSess, designSess, reviewSess, adHocSess, noiseSess),
            topics = listOf(topic),
        )

        // Sub-worktree review session folded into `/work/sample-app` instead of spawning a split project node!
        assertEquals(1, breakdowns.size)
        val sampleApp = breakdowns.single()
        assertEquals("/work/sample-app", sampleApp.projectGroup.fullPath)
        assertTrue(sampleApp.hasTopics)
        assertEquals(1, sampleApp.topics.size)

        val topicBucket = sampleApp.topics.single()
        assertEquals("topic_ugc", topicBucket.topic.id)
        assertEquals(setOf("s_main", "s_design", "s_review"), topicBucket.sessions.map { it.id }.toSet())
        assertEquals(2, topicBucket.runningCount)
        assertTrue(topicBucket.hasConcurrentWriters)

        assertEquals(listOf("s_adhoc"), sampleApp.otherSessions.map { it.id })
        assertEquals(listOf("s_probe"), sampleApp.collapsibleNoiseSessions.map { it.id })
        assertEquals("主线", topicRoleLabel(TopicRole.MAIN))
        assertEquals("评审", topicRoleLabel(TopicRole.REVIEW))
    }

    @Test
    fun `never collapses active, draft, artifact-bearing, or topic-bound sessions as noise`() {
        val syntheticErr = session(id = "s1", cwd = "/w", title = "Query", model = "<synthetic>", lastSeq = 2)
        assertTrue(isCollapsibleNoiseSession(syntheticErr))

        val emptyFork = session(
            id = "s2",
            cwd = "/w",
            title = "空分支",
            lastSeq = 1,
            forkedFrom = SessionForkOrigin(parentSessionId = "s0", strategy = SessionForkStrategy.MEMORY),
        )
        assertTrue(isCollapsibleNoiseSession(emptyFork))

        // Protected cases
        assertFalse(isCollapsibleNoiseSession(syntheticErr, hasDraft = true))
        assertFalse(isCollapsibleNoiseSession(syntheticErr.copy(topicId = "topic_1")))
        assertFalse(isCollapsibleNoiseSession(syntheticErr.copy(state = SessionState.RUNNING)))
        assertFalse(isCollapsibleNoiseSession(syntheticErr.copy(artifactCount = 1)))
    }

    @Test
    fun `decodes topics updated notification frame and preserves capability constant`() {
        assertEquals("feature.work-topics.v1", WORK_TOPICS_CAPABILITY)
        val raw = """
            {
              "jsonrpc": "2.0",
              "method": "topics.updated",
              "params": {
                "topics": [
                  {
                    "id": "topic_1",
                    "title": "AI UGC 私有预览",
                    "primaryWorkspace": "/work/sample-app",
                    "linkedWorkspaces": [],
                    "status": "active",
                    "pinned": true,
                    "sessionCount": 4,
                    "openItemCount": 3,
                    "needsConfirmationCount": 1,
                    "p0Count": 2,
                    "waitingCount": 1,
                    "decisionCount": 2,
                    "createdAt": 1700000000000,
                    "updatedAt": 1700000002000
                  }
                ]
              }
            }
        """.trimIndent()
        val frame = decodeIncomingRpcFrame(raw)
        assertIs<IncomingRpcFrame.TopicsUpdated>(frame)
        assertEquals(1, frame.topics.size)
        assertEquals("AI UGC 私有预览", frame.topics.single().title)
        assertEquals(2, frame.topics.single().p0Count)
        assertTrue(ProtocolJson.encodeToString(TopicSummary.serializer(), frame.topics.single()).contains("topic_1"))
    }

    @Test
    fun `interleaves topics and standalone sessions as equal siblings sorted by pinned then recency`() {
        val pinnedTopic = TopicSummary(
            id = "topic_pinned",
            title = "长期置顶专题",
            primaryWorkspace = "/work/demo",
            status = TopicStatus.ACTIVE,
            pinned = true,
            createdAt = 100L,
            updatedAt = 200L,
        )
        val unpinnedTopic = TopicSummary(
            id = "topic_regular",
            title = "普通活跃专题",
            primaryWorkspace = "/work/demo",
            status = TopicStatus.ACTIVE,
            pinned = false,
            createdAt = 100L,
            updatedAt = 300L,
        )
        val topicChild = session(
            id = "s_in_topic",
            cwd = "/work/demo",
            title = "专题内子会话",
            topicId = "topic_regular",
            updatedAt = 500L,
        )
        val newerStandalone = session(
            id = "s_newer",
            cwd = "/work/demo",
            title = "刚刚聊过的独立会话",
            updatedAt = 900L,
        )
        val olderStandalone = session(
            id = "s_older",
            cwd = "/work/demo",
            title = "较早的独立会话",
            updatedAt = 400L,
        )

        val groups = buildSessionProjectGroups(
            sessions = listOf(topicChild, newerStandalone, olderStandalone),
            topics = listOf(pinnedTopic, unpinnedTopic),
        )
        assertEquals(1, groups.size)
        val breakdown = groups.single().topicBreakdown
        assertTrue(breakdown != null && breakdown.hasTopics)

        // Expected sibling order:
        // 1. Pinned topic (always first)
        // 2. Newer standalone session (updatedAt = 900)
        // 3. Unpinned topic (effective latestUpdatedAt = max(300, child 500) = 500)
        // 4. Older standalone session (updatedAt = 400)
        assertEquals(
            listOf("topic_topic_pinned", "sess_s_newer", "topic_topic_regular", "sess_s_older"),
            breakdown.entries.map { it.stableKey },
        )
        assertIs<ProjectSidebarEntry.TopicEntry>(breakdown.entries[0])
        assertIs<ProjectSidebarEntry.SessionEntry>(breakdown.entries[1])
        assertIs<ProjectSidebarEntry.TopicEntry>(breakdown.entries[2])
        assertIs<ProjectSidebarEntry.SessionEntry>(breakdown.entries[3])
    }

    @Test
    fun `keeps project group completely unchanged with null topicBreakdown when no topics exist`() {
        val standalone = session(id = "s_1", cwd = "/work/plain", title = "普通会话", updatedAt = 1000L)
        val groups = buildSessionProjectGroups(sessions = listOf(standalone), topics = emptyList())
        assertEquals(1, groups.size)
        assertEquals(null, groups.single().topicBreakdown)
        assertEquals(listOf("s_1"), groups.single().sessions.map { it.id })
    }
}
