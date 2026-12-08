package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.SavedSessionPrefs
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.SidebarGroupingMode
import dev.lework.store.buildSessionProjectGroups
import dev.lework.ui.ConsoleApp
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

class SidebarSessionOrderStabilityTest {

    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_token_order"
        JvmPlatformTestHooks.savedUserName = "Tester"
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(
            mode = "auto",
            sidebarGroupByProject = true,
            collapsedProjectGroupKeys = emptyList(),
        )
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun makeSession(
        id: String,
        title: String,
        state: SessionState,
        createdAt: Long,
        updatedAt: Long,
        cwd: String = "/workspace/lework",
        turnStartedAt: Long? = if (state == SessionState.RUNNING) createdAt else null,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "agy",
        cwd = cwd,
        workspaces = listOf(cwd),
        title = title,
        state = state,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastSeq = 3,
        turnStartedAt = turnStartedAt,
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun clickingAnyRunningSessionWithFresherSubscribeUpdatedAtNeverJumpsItToFirst() = runTest {
        val base = 1_796_700_000_000L
        val transport = FakeHubTransport()
        transport.sessions.addAll(
            listOf(
                makeSession(
                    id = "s_run_newest",
                    title = "优化更新弹窗与重签 iOS 应用",
                    state = SessionState.RUNNING,
                    createdAt = base - 102_000L,
                    updatedAt = base - 10_000L,
                ),
                makeSession(
                    id = "s_run_middle",
                    title = "优化更新弹窗与重装 iOS 应用",
                    state = SessionState.RUNNING,
                    createdAt = base - 105_000L,
                    updatedAt = base - 12_000L,
                ),
                makeSession(
                    id = "s_run_oldest",
                    title = "排查 Changelog 自动更新失败",
                    state = SessionState.RUNNING,
                    createdAt = base - 377_000L,
                    updatedAt = base - 15_000L,
                ),
                makeSession(
                    id = "s_idle_1",
                    title = "历史已完成任务",
                    state = SessionState.IDLE,
                    createdAt = base - 900_000L,
                    updatedAt = base - 500_000L,
                ),
            ),
        )

        val expectedOrder = listOf("s_run_newest", "s_run_middle", "s_run_oldest", "s_idle_1")
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            fun assertAllSidebarViewsKeepOrder(step: String) {
                val projectIds = store.state.value.sidebarProjectGroups()
                    .single { it.key == "/workspace/lework" }
                    .sessions.map { it.id }
                val flatIds = store.state.value.flatTimeSidebarSessions().map { it.id }
                val visibleIds = store.state.value.visibleSidebarSessions.map { it.id }
                val runningIds = store.state.value.runningSessions.map { it.id }

                assertEquals(expectedOrder, projectIds, "project group order drifted at: $step")
                assertEquals(expectedOrder, flatIds, "flat time order drifted at: $step")
                assertEquals(expectedOrder, visibleIds, "visible sidebar order drifted at: $step")
                assertEquals(expectedOrder.take(3), runningIds, "running sessions order drifted at: $step")
            }

            assertAllSidebarViewsKeepOrder("initial")

            // Simulate Hub advancing updatedAt in memory/on disk for whichever running session is clicked
            var tick = base + 5_000L
            for (clickedId in listOf("s_run_oldest", "s_run_middle", "s_run_newest", "s_run_oldest")) {
                tick += 5_000L
                val idx = transport.sessions.indexOfFirst { it.id == clickedId }
                transport.sessions[idx] = transport.sessions[idx].copy(
                    updatedAt = tick,
                    liveStatusText = "执行中 $tick",
                )
                store.selectSession(clickedId)
                runCurrent()
                assertAllSidebarViewsKeepOrder("after clicking $clickedId")

                // Also simulate async terminal/status session.updated broadcast with even fresher updatedAt
                tick += 2_000L
                transport.emitSessionUpdate(
                    transport.sessions[idx].copy(updatedAt = tick, liveStatusText = "分析中 $tick"),
                )
                runCurrent()
                assertAllSidebarViewsKeepOrder("after session.updated on $clickedId")
            }

            // Once a running session finishes, it moves cleanly to the top of the idle tier
            val finishedAt = tick + 10_000L
            val midIdx = transport.sessions.indexOfFirst { it.id == "s_run_middle" }
            transport.emitSessionUpdate(
                transport.sessions[midIdx].copy(
                    state = SessionState.IDLE,
                    updatedAt = finishedAt,
                    liveStatusText = null,
                    turnStartedAt = null,
                ),
            )
            runCurrent()
            assertEquals(
                listOf("s_run_newest", "s_run_oldest", "s_run_middle", "s_idle_1"),
                store.state.value.sidebarProjectGroups().single().sessions.map { it.id },
            )
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun selectingIdleSessionWithDraftOrTypingDraftNeverReordersList() {
        val base = 1_796_700_000_000L
        val newerIdle = makeSession(
            id = "s_idle_newer",
            title = "较新的空闲会话",
            state = SessionState.IDLE,
            createdAt = base - 60_000L,
            updatedAt = base - 10_000L,
        )
        val olderDraftIdle = makeSession(
            id = "s_idle_older_draft",
            title = "较旧的带草稿会话",
            state = SessionState.IDLE,
            createdAt = base - 120_000L,
            updatedAt = base - 50_000L,
        )

        val stateSelectingNewer = ConsoleUiState(
            activeSessionId = "s_idle_newer",
            sessions = listOf(newerIdle, olderDraftIdle),
            sessionDrafts = mapOf("s_idle_older_draft" to "未发送草稿"),
        )
        val groupWhenNewerActive = stateSelectingNewer.sidebarProjectGroups().single()
        assertEquals(
            listOf("s_idle_newer", "s_idle_older_draft"),
            groupWhenNewerActive.sessions.map { it.id },
        )
        assertEquals(1, groupWhenNewerActive.draftCount)

        // Clicking the session that holds a draft must not reorder it
        val stateSelectingOlder = stateSelectingNewer.copy(activeSessionId = "s_idle_older_draft")
        val groupWhenOlderActive = stateSelectingOlder.sidebarProjectGroups().single()
        assertEquals(
            listOf("s_idle_newer", "s_idle_older_draft"),
            groupWhenOlderActive.sessions.map { it.id },
        )
        assertEquals(0, groupWhenOlderActive.draftCount)
    }

    @Test
    fun waitingPermissionAndTieBreakOrderRemainDeterministicAcrossUpdatedAtChanges() {
        val base = 1_796_700_000_000L
        val waitNewer = makeSession(
            id = "s_wait_a",
            title = "待审批较新",
            state = SessionState.WAITING_PERMISSION,
            createdAt = base - 30_000L,
            updatedAt = base - 20_000L,
        )
        val waitOlder = makeSession(
            id = "s_wait_b",
            title = "待审批较旧",
            state = SessionState.WAITING_PERMISSION,
            createdAt = base - 90_000L,
            updatedAt = base + 99_000L, // fresher updatedAt must NOT promote it above waitNewer
        )
        val tieA = makeSession(
            id = "s_run_a",
            title = "同时创建 A",
            state = SessionState.RUNNING,
            createdAt = base - 50_000L,
            updatedAt = base - 40_000L,
        )
        val tieB = makeSession(
            id = "s_run_b",
            title = "同时创建 B",
            state = SessionState.RUNNING,
            createdAt = base - 50_000L,
            updatedAt = base + 50_000L,
        )

        val groups = buildSessionProjectGroups(listOf(tieB, waitOlder, tieA, waitNewer))
        assertEquals(
            listOf("s_wait_a", "s_wait_b", "s_run_a", "s_run_b"),
            groups.single().sessions.map { it.id },
        )

        // Flat-time mode and unifiedRunningSessions share identical active ordering
        val uiState = ConsoleUiState(
            sidebarGroupingMode = SidebarGroupingMode.TIME,
            sessions = listOf(tieB, waitOlder, tieA, waitNewer),
        )
        assertEquals(
            listOf("s_wait_a", "s_wait_b", "s_run_a", "s_run_b"),
            uiState.runningSessions.map { it.id },
        )
        assertEquals(
            listOf("s_wait_a", "s_wait_b"),
            uiState.floatingWaitingSessions().map { it.id },
        )
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun desktopSidebarVisualRowPositionsStayFixedWhenClickingRunningSessions() = runComposeUiTest {
        val base = 1_796_700_000_000L
        val transport = FakeHubTransport()
        transport.sessions.addAll(
            listOf(
                makeSession(
                    id = "s_run_1",
                    title = "优化更新弹窗与重签 iOS 应用",
                    state = SessionState.RUNNING,
                    createdAt = base - 102_000L,
                    updatedAt = base - 10_000L,
                ),
                makeSession(
                    id = "s_run_2",
                    title = "优化更新弹窗与重装 iOS 应用",
                    state = SessionState.RUNNING,
                    createdAt = base - 105_000L,
                    updatedAt = base - 12_000L,
                ),
                makeSession(
                    id = "s_run_3",
                    title = "排查 Changelog 自动更新失败",
                    state = SessionState.RUNNING,
                    createdAt = base - 377_000L,
                    updatedAt = base - 15_000L,
                ),
            ),
        )
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, transport) }
            store = created
            Box(modifier = Modifier.size(width = 1280.dp, height = 840.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        waitForIdle()

        fun assertVisualOrder() {
            val y1 = onNodeWithTag("session_row_s_run_1").getUnclippedBoundsInRoot().top
            val y2 = onNodeWithTag("session_row_s_run_2").getUnclippedBoundsInRoot().top
            val y3 = onNodeWithTag("session_row_s_run_3").getUnclippedBoundsInRoot().top
            assertTrue(y1 < y2, "Expected s_run_1 ($y1) above s_run_2 ($y2)")
            assertTrue(y2 < y3, "Expected s_run_2 ($y2) above s_run_3 ($y3)")
        }

        assertVisualOrder()

        // Click bottom running session whose Hub snapshot has a brand-new updatedAt
        transport.sessions[2] = transport.sessions[2].copy(updatedAt = base + 60_000L)
        onNodeWithTag("session_row_s_run_3").performClick()
        waitUntil(timeoutMillis = 3_000L) { store.state.value.activeSessionId == "s_run_3" }
        waitForIdle()
        assertVisualOrder()

        // Click middle running session with an even newer updatedAt
        transport.sessions[1] = transport.sessions[1].copy(updatedAt = base + 120_000L)
        onNodeWithTag("session_row_s_run_2").performClick()
        waitUntil(timeoutMillis = 3_000L) { store.state.value.activeSessionId == "s_run_2" }
        waitForIdle()
        assertVisualOrder()
    }
}
