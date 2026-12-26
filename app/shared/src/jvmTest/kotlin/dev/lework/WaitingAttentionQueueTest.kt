@file:OptIn(
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.AutomationRun
import dev.lework.protocol.AutomationRunStatus
import dev.lework.protocol.AutomationTriggerSource
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.WaitingAttentionItem
import dev.lework.store.WaitingAttentionKind
import dev.lework.store.WaitingTriageOrigin
import dev.lework.store.captureWaitingTriageOrigin
import dev.lework.store.reconcileWaitingTriageOrigin
import dev.lework.store.resolveWaitingAttentionSnapshot
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.LocalModalEscapeDispatcher
import dev.lework.ui.ModalEscapeDispatcher
import dev.lework.ui.WaitingAttentionStrip
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WaitingAttentionQueueTest {

    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @After
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun testHub(id: String, name: String, platform: PlatformType = PlatformType.DARWIN) = HubInfo(
        id = id,
        name = name,
        version = "0.14.15",
        role = HubRole.STANDALONE,
        platform = platform,
    )

    private fun testSession(
        id: String,
        title: String,
        state: SessionState = SessionState.IDLE,
        engineId: String = "claude",
        cwd: String = "/Users/dev/lework",
        updatedAt: Long = 1_000L,
        archived: Boolean = false,
        liveStatusText: String? = null,
    ) = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        title = title,
        state = state,
        createdAt = updatedAt - 100L,
        updatedAt = updatedAt,
        lastSeq = 0,
        archived = archived,
        liveStatusText = liveStatusText,
    )

    private fun testRun(
        id: String,
        automationId: String,
        name: String,
        sessionId: String? = null,
        summary: String? = "发现 2 个需要关注的变更",
        needsReview: Boolean = true,
        reviewedAt: Long? = null,
        startedAt: Long = 2_000L,
        finishedAt: Long? = 2_500L,
        status: AutomationRunStatus = AutomationRunStatus.NEEDS_ATTENTION,
    ) = AutomationRun(
        id = id,
        automationId = automationId,
        automationName = name,
        trigger = AutomationTriggerSource.SCHEDULE,
        status = status,
        cwd = "/Users/dev/lework",
        engineId = "codex",
        sessionId = sessionId,
        summary = summary,
        needsReview = needsReview,
        reviewedAt = reviewedAt,
        startedAt = startedAt,
        finishedAt = finishedAt,
    )

    @Test
    fun emptyOrOnlyCurrentSessionWaitingStaysCompletelyHidden() {
        val activeWaiting = testSession(
            id = "sess_active",
            title = "当前审批中会话",
            state = SessionState.WAITING_PERMISSION,
        )
        val idleSession = testSession(id = "sess_idle", title = "已完成会话", state = SessionState.IDLE)

        // Idle workspace -> invisible
        val idleState = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = testHub("hub_mac", "Mac Mini"),
            activeHostId = "hub_mac",
            activeSessionId = "sess_idle",
            sessions = listOf(idleSession),
        )
        val idleSnap = resolveWaitingAttentionSnapshot(idleState)
        assertFalse(idleSnap.isVisible)
        assertTrue(idleSnap.items.isEmpty())
        assertFalse(idleSnap.isCurrentSessionWaiting)

        // Only active session is waiting -> strip stays hidden to avoid duplicating InlineApprovalBanner
        val selfOnlyState = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = testHub("hub_mac", "Mac Mini"),
            activeHostId = "hub_mac",
            activeSessionId = "sess_active",
            sessions = listOf(activeWaiting, idleSession),
        )
        val selfSnap = resolveWaitingAttentionSnapshot(selfOnlyState)
        assertFalse(selfSnap.isVisible)
        assertTrue(selfSnap.items.isEmpty())
        assertTrue(selfSnap.isCurrentSessionWaiting)
    }

    @Test
    fun aggregatesAcrossHostsPrioritizesOnlineApprovalsDeduplicatesAutomationAndAddsSummaryFallback() {
        val macHub = testHub("hub_mac", "Mac Mini")
        val linuxHub = testHub("hub_linux", "Linux Devbox", PlatformType.LINUX)
        val offlineHub = testHub("hub_off", "Offline Box", PlatformType.LINUX)

        val activeSess = testSession(id = "s_work", title = "主开发会话", state = SessionState.RUNNING, updatedAt = 9_000L)
        val macPerm = testSession(
            id = "s_perm_mac",
            title = "修复权限弹窗",
            state = SessionState.WAITING_PERMISSION,
            updatedAt = 5_000L,
            liveStatusText = "等待确认 pnpm test",
        )
        val archivedPerm = testSession(
            id = "s_archived_perm",
            title = "已归档不应显示",
            state = SessionState.WAITING_PERMISSION,
            archived = true,
            updatedAt = 9_999L,
        )
        val linuxPerm = testSession(
            id = "s_perm_linux",
            title = "Linux 构建审批",
            state = SessionState.WAITING_PERMISSION,
            engineId = "codex",
            updatedAt = 7_000L,
        )
        val offlinePerm = testSession(
            id = "s_perm_off",
            title = "离线主机审批",
            state = SessionState.WAITING_PERMISSION,
            updatedAt = 9_500L,
        )

        // Duplicate run referencing linuxPerm.id must be deduplicated against SESSION_APPROVAL
        val dupRun = testRun(
            id = "run_dup",
            automationId = "auto_1",
            name = "与审批重复的定时任务",
            sessionId = "s_perm_linux",
            finishedAt = 8_000L,
        )
        val reviewRun = testRun(
            id = "run_ci",
            automationId = "auto_ci",
            name = "每周 CI 耗时体检",
            sessionId = "s_auto_ci",
            finishedAt = 6_000L,
        )
        val alreadyReviewedRun = testRun(
            id = "run_done",
            automationId = "auto_old",
            name = "已查看任务",
            needsReview = false,
            reviewedAt = 3_000L,
        )

        val hosts = linkedMapOf(
            macHub.id to HostConnectionState(
                hubId = macHub.id,
                hub = macHub,
                displayName = "Mac Mini",
                phase = HostConnectionPhase.CONNECTED,
                sessions = listOf(activeSess, macPerm, archivedPerm),
                automationRuns = listOf(reviewRun, alreadyReviewedRun),
                // Inbox count is 3 while only 1 unreviewed run is loaded -> 2 unlisted summary
                automationInboxCount = 3,
            ),
            linuxHub.id to HostConnectionState(
                hubId = linuxHub.id,
                hub = linuxHub,
                displayName = "Linux Devbox",
                phase = HostConnectionPhase.CONNECTED,
                sessions = listOf(linuxPerm),
                automationRuns = listOf(dupRun),
                automationInboxCount = 1,
            ),
            offlineHub.id to HostConnectionState(
                hubId = offlineHub.id,
                hub = offlineHub,
                displayName = "Offline Box",
                phase = HostConnectionPhase.OFFLINE,
                sessions = listOf(offlinePerm),
            ),
        )

        val state = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHub,
            activeHostId = macHub.id,
            activeSessionId = activeSess.id,
            sessions = hosts.getValue(macHub.id).sessions,
            connectedHosts = hosts,
        )

        val snap = resolveWaitingAttentionSnapshot(state)
        assertTrue(snap.isVisible)
        assertTrue(snap.showHostBadges)
        assertEquals(5, snap.items.size)

        // 1. Online approvals sorted by updatedAt descending
        assertEquals("s_perm_linux", snap.items[0].sessionId)
        assertEquals(WaitingAttentionKind.SESSION_APPROVAL, snap.items[0].kind)
        assertEquals("Linux Devbox", snap.items[0].hostDisplayName)

        assertEquals("s_perm_mac", snap.items[1].sessionId)
        assertEquals(WaitingAttentionKind.SESSION_APPROVAL, snap.items[1].kind)
        assertEquals("等待确认 pnpm test", snap.items[1].subtitle)

        // 2. Online automation review run (duplicate run_dup excluded)
        assertEquals("run_ci", snap.items[2].runId)
        assertEquals(WaitingAttentionKind.AUTOMATION_REVIEW, snap.items[2].kind)
        assertEquals("s_auto_ci", snap.items[2].sessionId)

        // 3. Unlisted automation inbox summary for remaining 2 items on Mac Mini
        assertEquals(WaitingAttentionKind.AUTOMATION_INBOX_SUMMARY, snap.items[3].kind)
        assertTrue(snap.items[3].title.contains("2"))

        // 4. Offline host items placed last
        assertEquals("s_perm_off", snap.items[4].sessionId)
        assertFalse(snap.items[4].hostIsOnline)
    }

    @Test
    fun activeAutomationSessionSurfacesInlineReviewBannerInsteadOfSelfJump() {
        val hub = testHub("hub_mac", "Mac Mini")
        val autoSess = testSession(id = "s_auto_ci", title = "定时 · 每周 CI 体检", state = SessionState.IDLE)
        val otherPerm = testSession(id = "s_perm", title = "另一个待审批会话", state = SessionState.WAITING_PERMISSION)
        val run = testRun(
            id = "run_ci",
            automationId = "auto_ci",
            name = "每周 CI 体检",
            sessionId = "s_auto_ci",
        )

        val state = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = hub,
            activeHostId = hub.id,
            activeSessionId = autoSess.id,
            sessions = listOf(autoSess, otherPerm),
            automationRuns = listOf(run),
            automationInboxCount = 1,
        )

        val snap = resolveWaitingAttentionSnapshot(state)
        assertNotNull(snap.activeSessionReviewRun)
        assertEquals("run_ci", snap.activeSessionReviewRun?.runId)
        assertEquals("每周 CI 体检", snap.activeSessionReviewRun?.automationName)
        // Only the OTHER session approval remains in jump items (no self-jump for run_ci)
        assertEquals(1, snap.items.size)
        assertEquals("s_perm", snap.items.first().sessionId)
    }

    @Test
    fun triageOriginChainsAcrossMultipleHopsAndClearsWhenReturningToOrigin() {
        val hub = testHub("hub_mac", "Mac Mini")
        val sessA = testSession(id = "s_a", title = "原开发任务 A", state = SessionState.IDLE)
        val sessB = testSession(id = "s_b", title = "审批任务 B", state = SessionState.WAITING_PERMISSION)
        val sessC = testSession(id = "s_c", title = "审批任务 C", state = SessionState.WAITING_PERMISSION)

        val onA = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = hub,
            activeHostId = hub.id,
            activeSessionId = sessA.id,
            sessions = listOf(sessA, sessB, sessC),
        )
        val originFromA = captureWaitingTriageOrigin(onA, existingOrigin = null)
        assertNotNull(originFromA)
        assertEquals("s_a", originFromA.sessionId)
        assertEquals("原开发任务 A", originFromA.title)

        // Jump to B, then chain to C -> origin must stay A (not overwritten by B)
        val onB = onA.copy(activeSessionId = sessB.id)
        val chainedOrigin = captureWaitingTriageOrigin(onB, existingOrigin = originFromA)
        assertNotNull(chainedOrigin)
        assertEquals("s_a", chainedOrigin.sessionId)

        // If A gets renamed while user is triaging on C, reconciled origin reflects the latest title
        val onCWithRenamedA = onA.copy(
            activeSessionId = sessC.id,
            sessions = listOf(sessA.copy(title = "原开发任务 A（重命名）"), sessB.copy(state = SessionState.RUNNING), sessC.copy(state = SessionState.RUNNING)),
        )
        val snapCleared = resolveWaitingAttentionSnapshot(onCWithRenamedA, rawOrigin = chainedOrigin)
        assertTrue(snapCleared.items.isEmpty())
        assertTrue(snapCleared.isVisible)
        assertEquals("原开发任务 A（重命名）", snapCleared.returnOrigin?.title)

        // Returning back to A automatically clears returnOrigin -> strip hides completely
        val backOnA = onCWithRenamedA.copy(activeSessionId = sessA.id)
        assertNull(reconcileWaitingTriageOrigin(backOnA, chainedOrigin))
        assertFalse(resolveWaitingAttentionSnapshot(backOnA, rawOrigin = chainedOrigin).isVisible)

        // Blank home screen without draft does not capture a bogus return origin
        val emptyHome = onA.copy(activeSessionId = null)
        assertNull(captureWaitingTriageOrigin(emptyHome))

        // Home screen WITH an active draft captures "新会话草稿"
        val draftHome = emptyHome.copy(sessionDrafts = mapOf(emptyHome.activeDraftKey to "先帮我检查一下"))
        val draftOrigin = captureWaitingTriageOrigin(draftHome)
        assertNotNull(draftOrigin)
        assertNull(draftOrigin.sessionId)
        assertEquals("新会话草稿", draftOrigin.title)
    }

    @Test
    fun waitingStripUiExpandsQueueDismissesOnEscapeMarksAutomationReviewedAndReturnsToOrigin() = runComposeUiTest {
        val hub = testHub("hub_mac", "Mac Mini")
        val sessA = testSession(id = "s_a", title = "重构协议层", state = SessionState.IDLE)
        val sessB = testSession(id = "s_b", title = "执行发布前检查", state = SessionState.WAITING_PERMISSION, updatedAt = 5_000L)
        val runC = testRun(id = "run_c", automationId = "auto_c", name = "每周死代码清理", sessionId = "s_auto_c", finishedAt = 4_000L)

        var uiState by mutableStateOf(
            ConsoleUiState(
                connectionStatus = ConnectionStatus.CONNECTED,
                hub = hub,
                activeHostId = hub.id,
                activeSessionId = sessA.id,
                sessions = listOf(sessA, sessB),
                automationRuns = listOf(runC),
                automationInboxCount = 1,
            ),
        )
        var triageOrigin by mutableStateOf<WaitingTriageOrigin?>(null)
        val openedItems = mutableListOf<WaitingAttentionItem>()
        val markedRuns = mutableListOf<Pair<String?, String>>()
        var returnedCount = 0
        val escapeDispatcher = ModalEscapeDispatcher()

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                CompositionLocalProvider(LocalModalEscapeDispatcher provides escapeDispatcher) {
                    Box(modifier = Modifier.size(width = 760.dp, height = 420.dp)) {
                        val snap = resolveWaitingAttentionSnapshot(uiState, triageOrigin)
                        WaitingAttentionStrip(
                            snapshot = snap,
                            onOpenItem = { item ->
                                triageOrigin = captureWaitingTriageOrigin(uiState, triageOrigin)
                                openedItems += item
                                if (item.sessionId != null) {
                                    uiState = uiState.copy(activeSessionId = item.sessionId)
                                }
                            },
                            onMarkAutomationReviewed = { hostId, runId ->
                                markedRuns += hostId to runId
                                uiState = uiState.copy(
                                    automationRuns = uiState.automationRuns.map { r ->
                                        if (r.id == runId) r.copy(needsReview = false, reviewedAt = 9_999L) else r
                                    },
                                    automationInboxCount = 0,
                                )
                            },
                            onReturnToOrigin = {
                                val origin = triageOrigin
                                triageOrigin = null
                                returnedCount++
                                uiState = uiState.copy(activeSessionId = origin?.sessionId)
                            },
                            onDismissReturnOrigin = { triageOrigin = null },
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithTag("waiting_attention_strip").assertIsDisplayed()
        onNodeWithText("待你处理 (2)").assertIsDisplayed()
        onNodeWithText("去处理").assertIsDisplayed()

        // Expand inline queue to see both waiting items
        onNodeWithTag("waiting_attention_expand_btn").performClick()
        waitForIdle()
        onNodeWithTag("waiting_attention_queue_list").assertIsDisplayed()
        onNodeWithText("1 个待审批 · 1 条定时任务待查看").assertIsDisplayed()

        // Pressing Esc collapses the queue cleanly (UX Principle 5)
        assertTrue(escapeDispatcher.dispatchEscape())
        waitForIdle()
        onAllNodesWithTag("waiting_attention_queue_list").assertCountEquals(0)

        // Re-expand and mark the automation run reviewed directly inline
        onNodeWithTag("waiting_attention_expand_btn").performClick()
        waitForIdle()
        onNodeWithTag("waiting_attention_mark_reviewed_auto:hub_mac::run_c").performClick()
        waitForIdle()
        assertEquals(listOf(("hub_mac" as String?) to "run_c"), markedRuns)

        // Queue auto-collapses since only 1 item remains; click primary action "去处理" to jump to sessB
        onAllNodesWithTag("waiting_attention_queue_list").assertCountEquals(0)
        onNodeWithTag("waiting_attention_primary_action").performClick()
        waitForIdle()
        assertEquals(1, openedItems.size)
        assertEquals("s_b", openedItems.first().sessionId)
        assertEquals("s_b", uiState.activeSessionId)

        // Approve sessB -> no waiting items left, strip turns into calm green return-to-origin bar!
        uiState = uiState.copy(
            sessions = uiState.sessions.map { s ->
                if (s.id == "s_b") s.copy(state = SessionState.RUNNING) else s
            },
        )
        waitForIdle()
        onNodeWithTag("waiting_attention_return_bar").assertIsDisplayed()
        onNodeWithText("待处理已清空").assertIsDisplayed()

        // One click returns straight back to original session A and hides the strip to 0 nodes
        onNodeWithTag("waiting_attention_return_origin_btn").performClick()
        waitForIdle()
        assertEquals(1, returnedCount)
        assertEquals("s_a", uiState.activeSessionId)
        onAllNodesWithTag("waiting_attention_container").assertCountEquals(0)
    }

    @Test
    fun activeAutomationReviewStripAllowsMarkingReviewedInlineAndReturnsHome() = runComposeUiTest {
        val hub = testHub("hub_mac", "Mac Mini")
        val sessA = testSession(id = "s_a", title = "常规编码会话", state = SessionState.IDLE)
        val autoSess = testSession(id = "s_auto", title = "定时 · 依赖巡检", state = SessionState.IDLE)
        val run = testRun(id = "run_dep", automationId = "auto_dep", name = "依赖巡检", sessionId = "s_auto")

        var uiState by mutableStateOf(
            ConsoleUiState(
                connectionStatus = ConnectionStatus.CONNECTED,
                hub = hub,
                activeHostId = hub.id,
                activeSessionId = autoSess.id,
                sessions = listOf(sessA, autoSess),
                automationRuns = listOf(run),
                automationInboxCount = 1,
            ),
        )
        var triageOrigin by mutableStateOf<WaitingTriageOrigin?>(
            WaitingTriageOrigin(hostId = hub.id, sessionId = sessA.id, title = sessA.title),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(width = 760.dp, height = 240.dp)) {
                    val snap = resolveWaitingAttentionSnapshot(uiState, triageOrigin)
                    WaitingAttentionStrip(
                        snapshot = snap,
                        onOpenItem = {},
                        onMarkAutomationReviewed = { _, runId ->
                            uiState = uiState.copy(
                                automationRuns = uiState.automationRuns.map { r ->
                                    if (r.id == runId) r.copy(needsReview = false, reviewedAt = 12_000L) else r
                                },
                                automationInboxCount = 0,
                            )
                        },
                        onReturnToOrigin = {
                            val origin = triageOrigin
                            triageOrigin = null
                            uiState = uiState.copy(activeSessionId = origin?.sessionId)
                        },
                        onDismissReturnOrigin = { triageOrigin = null },
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("waiting_attention_active_review_strip").assertIsDisplayed()
        onNodeWithTag("waiting_attention_mark_active_reviewed").performClick()
        waitForIdle()

        // Immediately transitions to cleared return bar
        onNodeWithTag("waiting_attention_return_bar").assertIsDisplayed()
        onNodeWithTag("waiting_attention_dismiss_return_btn").performClick()
        waitForIdle()
        onAllNodesWithTag("waiting_attention_container").assertCountEquals(0)
    }

    @Test
    fun mobileCompactViewportShowsNextItemWhileCurrentSessionWaitsAndKeepsReturnLinkInQueue() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val macHub = testHub("hub_mac", "Mac Mini")
        val linuxHub = testHub("hub_linux", "Linux Devbox", PlatformType.LINUX)
        val originSess = testSession(id = "s_origin", title = "主工作流会话", state = SessionState.IDLE)
        val curWaiting = testSession(
            id = "s_wait_1",
            title = "当前审批会话",
            state = SessionState.WAITING_PERMISSION,
            updatedAt = 8_000L,
        )
        val secondWaiting = testSession(
            id = "s_wait_2",
            title = "跨主机待审批",
            state = SessionState.WAITING_PERMISSION,
            updatedAt = 7_000L,
        )
        val thirdRun = testRun(
            id = "run_3",
            automationId = "auto_3",
            name = "夜间回归巡检",
            sessionId = null,
            finishedAt = 6_000L,
        )

        val hosts = linkedMapOf(
            macHub.id to HostConnectionState(
                hubId = macHub.id,
                hub = macHub,
                displayName = "Mac Mini",
                phase = HostConnectionPhase.CONNECTED,
                sessions = listOf(originSess, curWaiting),
            ),
            linuxHub.id to HostConnectionState(
                hubId = linuxHub.id,
                hub = linuxHub,
                displayName = "Linux Devbox",
                phase = HostConnectionPhase.CONNECTED,
                sessions = listOf(secondWaiting),
                automationRuns = listOf(thirdRun),
                automationInboxCount = 1,
            ),
        )
        val state = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHub,
            activeHostId = macHub.id,
            activeSessionId = curWaiting.id,
            sessions = hosts.getValue(macHub.id).sessions,
            connectedHosts = hosts,
        )
        val origin = WaitingTriageOrigin(
            hostId = macHub.id,
            sessionId = originSess.id,
            title = originSess.title,
            hostDisplayName = "Mac Mini",
        )
        var returned = false
        var openedTarget: WaitingAttentionItem? = null

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(width = 360.dp, height = 420.dp)) {
                    WaitingAttentionStrip(
                        snapshot = resolveWaitingAttentionSnapshot(state, origin),
                        onOpenItem = { openedTarget = it },
                        onMarkAutomationReviewed = { _, _ -> },
                        onReturnToOrigin = { returned = true },
                        onDismissReturnOrigin = {},
                        desktopShortcutHint = null,
                    )
                }
            }
        }

        waitForIdle()
        onNodeWithTag("waiting_attention_strip").assertIsDisplayed()
        onNodeWithText("还有 2 项待处理").assertIsDisplayed()
        onNodeWithText("下一项").assertIsDisplayed()

        // Expand on mobile -> reveals multi-host items AND mobile quick-return row
        onNodeWithTag("waiting_attention_expand_btn").performClick()
        waitForIdle()
        onNodeWithTag("waiting_attention_queue_list").assertIsDisplayed()
        onNodeWithTag("waiting_attention_return_origin_btn").assertIsDisplayed()
        onNodeWithTag("waiting_attention_return_origin_btn").performClick()
        waitForIdle()
        assertTrue(returned)

        // Primary action picks highest-priority cross-host approval
        onNodeWithTag("waiting_attention_primary_action").performClick()
        waitForIdle()
        assertEquals("s_wait_2", openedTarget?.sessionId)
        assertEquals("hub_linux", openedTarget?.hostId)
    }

    @Test
    fun edgeCasesDisconnectedBlankHugeTitlesAndOfflineAutomationHideOrDegradeGracefully() {
        val hub = testHub("hub_mac", "Mac Mini")
        val blankTitleWaiting = testSession(
            id = "s_blank",
            title = "   ",
            state = SessionState.WAITING_PERMISSION,
        )
        val hugeTitleWaiting = testSession(
            id = "s_huge",
            title = "超长标题".repeat(80),
            state = SessionState.WAITING_PERMISSION,
            updatedAt = 2_000L,
        )
        val offlineRun = testRun(
            id = "run_off",
            automationId = "auto_off",
            name = "   ",
            sessionId = "s_off_auto",
        )

        // Disconnected / auth screen must suppress strip completely even if stale sessions/origin exist
        val authState = ConsoleUiState(
            connectionStatus = ConnectionStatus.NEEDS_AUTH,
            hub = hub,
            activeHostId = hub.id,
            sessions = listOf(blankTitleWaiting),
        )
        val staleOrigin = WaitingTriageOrigin(hostId = hub.id, sessionId = "s_blank", title = "stale")
        assertFalse(resolveWaitingAttentionSnapshot(authState, rawOrigin = staleOrigin).isVisible)
        assertNull(reconcileWaitingTriageOrigin(authState, staleOrigin))

        // Blank titles get human-readable Chinese fallbacks; offline active automation disables mark-reviewed
        val connectedWithOfflineHost = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = hub,
            activeHostId = hub.id,
            activeSessionId = "s_off_auto",
            connectedHosts = linkedMapOf(
                hub.id to HostConnectionState(
                    hubId = hub.id,
                    hub = hub,
                    displayName = "Mac Mini",
                    phase = HostConnectionPhase.OFFLINE,
                    sessions = listOf(blankTitleWaiting, hugeTitleWaiting),
                    automationRuns = listOf(offlineRun),
                    automationInboxCount = 1,
                ),
            ),
        )
        val snap = resolveWaitingAttentionSnapshot(connectedWithOfflineHost)
        assertNotNull(snap.activeSessionReviewRun)
        assertEquals("定时任务", snap.activeSessionReviewRun?.automationName)
        assertFalse(snap.activeSessionReviewRun?.hostIsOnline == true)
        assertEquals(2, snap.items.size)
        assertEquals("待审批会话", snap.items.first { it.sessionId == "s_blank" }.title)
        assertTrue(snap.items.first { it.sessionId == "s_huge" }.title.length > 200)
    }
}
