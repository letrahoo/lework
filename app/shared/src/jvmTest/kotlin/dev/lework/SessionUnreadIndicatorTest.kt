package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.platform.SavedSessionPrefs
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.PlatformType
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.Workspace
import dev.lework.store.ConsoleStore
import dev.lework.store.hostScopedKey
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class SessionUnreadIndicatorTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_token_unread"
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
        state: SessionState = SessionState.IDLE,
        cwd: String = "/workspace/lework",
        createdAt: Long = 1_796_700_000_000L,
        updatedAt: Long = 1_796_700_100_000L,
        lastSeq: Int = 4,
        archived: Boolean = false,
        engineId: String = "claude",
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        workspaces = listOf(cwd),
        title = title,
        state = state,
        createdAt = createdAt,
        updatedAt = updatedAt,
        lastSeq = lastSeq,
        archived = archived,
        turnStartedAt = if (state == SessionState.RUNNING) updatedAt else null,
    )

    @Test
    fun backgroundCompletionMarksUnreadAndSelectingClearsWhileActiveForegroundStaysRead() = runTest {
        val transport = FakeHubTransport()
        val sActive = makeSession("s_active", "正在查看的会话", state = SessionState.RUNNING, updatedAt = 10_000L)
        val sBgDone = makeSession("s_bg_done", "后台重构任务", state = SessionState.RUNNING, updatedAt = 20_000L)
        val sBgErr = makeSession("s_bg_err", "后台报错任务", state = SessionState.RUNNING, updatedAt = 30_000L)
        val sOldIdle = makeSession("s_old_idle", "昨天已完成的老会话", state = SessionState.IDLE, updatedAt = 5_000L)
        transport.sessions.addAll(listOf(sActive, sBgDone, sBgErr, sOldIdle))

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Pre-existing idle history is never falsely marked unread on initial load
            assertEquals(0, store.state.value.totalUnreadCount)
            assertFalse(store.state.value.isSessionUnread("s_old_idle"))

            // User is actively viewing s_active in foreground
            store.selectSession("s_active")
            runCurrent()

            // Active session finishes while user watches it -> NOT unread
            transport.emitSessionUpdate(sActive.copy(state = SessionState.IDLE, updatedAt = 40_000L, turnStartedAt = null))
            runCurrent()
            assertFalse(store.state.value.isSessionUnread("s_active"))
            assertEquals(0, store.state.value.totalUnreadCount)

            // Background sessions finish (IDLE & ERROR) -> both marked unread
            transport.emitSessionUpdate(sBgDone.copy(state = SessionState.IDLE, updatedAt = 50_000L, turnStartedAt = null))
            transport.emitSessionUpdate(sBgErr.copy(state = SessionState.ERROR, updatedAt = 60_000L, turnStartedAt = null))
            runCurrent()

            assertTrue(store.state.value.isSessionUnread("s_bg_done"))
            assertTrue(store.state.value.isSessionUnread("s_bg_err"))
            assertFalse(store.state.value.isSessionUnread("s_old_idle"))
            assertEquals(2, store.state.value.totalUnreadCount)
            assertEquals(2, store.state.value.allHostsUnreadCount)

            // Selecting s_bg_done clears only s_bg_done
            store.selectSession("s_bg_done")
            runCurrent()
            assertFalse(store.state.value.isSessionUnread("s_bg_done"))
            assertTrue(store.state.value.isSessionUnread("s_bg_err"))
            assertEquals(1, store.state.value.totalUnreadCount)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun unfocusedWindowMarksCurrentSessionUnreadAndAutoClearsOnReturnToForeground() = runTest {
        val transport = FakeHubTransport()
        val sCurrent = makeSession("s_curr", "当前聚焦会话", state = SessionState.RUNNING)
        val sOther = makeSession("s_other", "另一个后台会话", state = SessionState.RUNNING)
        transport.sessions.addAll(listOf(sCurrent, sOther))

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession("s_curr")
            runCurrent()

            // User switches away to another app (window loses focus / app enters background)
            JvmPlatformTestHooks.setForeground(false)
            runCurrent()

            // Both current session and other session complete while user is away
            transport.emitSessionUpdate(sCurrent.copy(state = SessionState.IDLE, turnStartedAt = null))
            transport.emitSessionUpdate(sOther.copy(state = SessionState.IDLE, turnStartedAt = null))
            runCurrent()

            assertTrue(store.state.value.isSessionUnread("s_curr"))
            assertTrue(store.state.value.isSessionUnread("s_other"))
            assertEquals(2, store.state.value.totalUnreadCount)

            // User returns to Lework window -> currently visible s_curr auto-clears, s_other remains unread
            JvmPlatformTestHooks.setForeground(true)
            runCurrent()

            assertFalse(store.state.value.isSessionUnread("s_curr"))
            assertTrue(store.state.value.isSessionUnread("s_other"))
            assertEquals(1, store.state.value.totalUnreadCount)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun manualCancelRenameAndArchiveNeverProduceFalseUnreadBadges() = runTest {
        val transport = FakeHubTransport()
        val sCancel = makeSession("s_cancel", "手动停止任务", state = SessionState.RUNNING)
        val sIdle = makeSession("s_idle", "空闲会话", state = SessionState.IDLE, lastSeq = 6)
        val sUnread = makeSession("s_unread", "待归档未读会话", state = SessionState.RUNNING)
        transport.sessions.addAll(listOf(sCancel, sIdle, sUnread))

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Manually cancel s_cancel and immediately switch away before Hub emits IDLE / TurnDone(cancelled)
            store.selectSession("s_cancel")
            runCurrent()
            store.cancelActiveTurn()
            runCurrent()
            store.selectSession("s_idle")
            runCurrent()
            transport.emitEvent(
                AgentEvent.TurnDone(
                    seq = 5,
                    sessionId = "s_cancel",
                    ts = 100_000L,
                    turnId = "t_cancel",
                    stopReason = "cancelled",
                ),
            )
            transport.emitSessionUpdate(sCancel.copy(state = SessionState.IDLE, lastSeq = 5, turnStartedAt = null))
            runCurrent()
            assertFalse(store.state.value.isSessionUnread("s_cancel"))

            // Renaming an idle session does not mark it unread
            store.renameSession("s_idle", "重命名后的会话")
            runCurrent()
            assertFalse(store.state.value.isSessionUnread("s_idle"))

            // Background session finishes -> unread; archiving it immediately clears unread
            transport.emitSessionUpdate(sUnread.copy(state = SessionState.IDLE, turnStartedAt = null))
            runCurrent()
            assertTrue(store.state.value.isSessionUnread("s_unread"))
            store.archiveSession("s_unread", archived = true)
            runCurrent()
            assertFalse(store.state.value.isSessionUnread("s_unread"))
            assertEquals(0, store.state.value.totalUnreadCount)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun offlineCompletionAcrossAppRestartIsRecoveredFromPersistedActiveTracking() = runTest {
        val sRunning = makeSession("s_restart", "长耗时编译任务", state = SessionState.RUNNING)
        val sOld = makeSession("s_old", "陈旧历史", state = SessionState.IDLE)

        // Session 1: Client observes s_restart as RUNNING, persists trackedActiveSessionKeys, then closes
        val transport1 = FakeHubTransport()
        transport1.sessions.addAll(listOf(sRunning, sOld))
        val scope1 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store1 = ConsoleStore(scope1, transport1)
            store1.bootstrapOrConnect()
            runCurrent()
            assertTrue(
                JvmPlatformTestHooks.savedPrefs.trackedActiveSessionKeys.any { it.endsWith("s_restart") },
                "Expected running session to be persisted in trackedActiveSessionKeys",
            )
        } finally {
            scope1.cancel()
        }

        // Session 2: App restarts after s_restart finished while offline -> detected & persisted as unread
        val transport2 = FakeHubTransport()
        transport2.sessions.addAll(
            listOf(
                sRunning.copy(state = SessionState.IDLE, updatedAt = 999_000L, turnStartedAt = null),
                sOld,
            ),
        )
        val scope2 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store2 = ConsoleStore(scope2, transport2)
            store2.bootstrapOrConnect()
            runCurrent()

            assertTrue(store2.state.value.isSessionUnread("s_restart"))
            assertFalse(store2.state.value.isSessionUnread("s_old"))
            assertEquals(1, store2.state.value.totalUnreadCount)
            assertTrue(
                JvmPlatformTestHooks.savedPrefs.unreadSessionKeys.any { it.endsWith("s_restart") },
                "Expected unread session to be persisted across restart",
            )
        } finally {
            scope2.cancel()
        }

        // Session 3: App restarts again before user reads s_restart -> unread badge survives restart
        val transport3 = FakeHubTransport()
        transport3.sessions.addAll(
            listOf(
                sRunning.copy(state = SessionState.IDLE, updatedAt = 999_000L, turnStartedAt = null),
                sOld,
            ),
        )
        val scope3 = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store3 = ConsoleStore(scope3, transport3)
            store3.bootstrapOrConnect()
            runCurrent()

            assertTrue(store3.state.value.isSessionUnread("s_restart"))
            assertEquals(1, store3.state.value.totalUnreadCount)
        } finally {
            scope3.cancel()
        }
    }

    @Test
    fun multiHostBackgroundCompletionTracksPerHostUnreadAndClearsOnCrossHostSelect() = runTest {
        val macTransport = FakeHubTransport().apply {
            customHubId = "hub_mac"
            customHubName = "MacBook"
            customHubPlatform = PlatformType.DARWIN
            customBaseUrl = "https://127.0.0.1:64450"
            sessions.add(makeSession("s_mac", "本机会话", state = SessionState.IDLE, cwd = "/Users/dev/lework"))
        }
        val devboxTransport = FakeHubTransport().apply {
            customHubId = "hub_devbox"
            customHubName = "Devbox"
            customHubPlatform = PlatformType.LINUX
            customBaseUrl = "https://10.0.0.8:64450"
            workspacesList.clear()
            workspacesList.add(Workspace(id = "ws_db", path = "/home/dev/lework", name = "lework", pinned = true))
            sessions.add(makeSession("s_devbox", "远程压测任务", state = SessionState.RUNNING, cwd = "/home/dev/lework"))
        }
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(hubId = "hub_mac", name = "MacBook", endpoints = listOf("https://127.0.0.1:64450")),
            PairedHost(hubId = "hub_devbox", name = "Devbox", endpoints = listOf("https://10.0.0.8:64450")),
        )
        JvmPlatformTestHooks.activeHostId = "hub_mac"
        JvmPlatformTestHooks.hostTokens["hub_mac"] = "tok_mac"
        JvmPlatformTestHooks.hostTokens["hub_devbox"] = "tok_devbox"

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = macTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()
            assertTrue(
                store.connectAdditionalHost(
                    hubId = "hub_devbox",
                    baseUrl = "https://10.0.0.8:64450",
                    token = "tok_devbox",
                    activateAfterConnect = false,
                ),
            )
            runCurrent()

            store.selectSession("s_mac", "hub_mac")
            runCurrent()

            // Remote Devbox background task finishes -> tracked cleanly on hub_devbox
            devboxTransport.emitSessionUpdate(
                devboxTransport.sessions.first().copy(state = SessionState.IDLE, turnStartedAt = null),
            )
            runCurrent()

            assertEquals(1, store.state.value.allHostsUnreadCount)
            assertEquals(1, store.state.value.unreadCountForHost("hub_devbox"))
            assertEquals(0, store.state.value.unreadCountForHost("hub_mac"))
            assertTrue(store.state.value.isSessionUnread("s_devbox", "hub_devbox"))
            assertTrue(hostScopedKey("hub_devbox", "s_devbox") in store.state.value.unreadSessionKeys)

            // Clicking the Devbox session switches host & clears its unread indicator
            store.selectSession("s_devbox", "hub_devbox")
            runCurrent()
            assertEquals(0, store.state.value.allHostsUnreadCount)
            assertEquals(0, store.state.value.unreadCountForHost("hub_devbox"))
            assertFalse(store.state.value.isSessionUnread("s_devbox", "hub_devbox"))
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun desktopSidebarShowsUnreadDotCollapsedGroupBadgeFilterAndMarkAllRead() = runComposeUiTest {
        val transport = FakeHubTransport()
        val s1 = makeSession("s_u1", "架构评审结论", state = SessionState.RUNNING, cwd = "/workspace/alpha")
        val s2 = makeSession("s_u2", "性能分析报告", state = SessionState.RUNNING, cwd = "/workspace/beta")
        val sRead = makeSession("s_read", "已读历史对话", state = SessionState.IDLE, cwd = "/workspace/alpha")
        transport.sessions.addAll(listOf(s1, s2, sRead))
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(
            mode = "auto",
            sidebarGroupByProject = true,
            collapsedProjectGroupKeys = listOf("/workspace/beta"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val store = ConsoleStore(storeScope, transport)
        try {
            setContent {
                Box(modifier = Modifier.size(1280.dp, 820.dp)) {
                    ConsoleApp(externalStore = store, autoBootstrap = true)
                }
            }
            waitForIdle()
            store.selectSession("s_read")
            waitForIdle()

            // No unread bar while nothing is unread
            onAllNodesWithTag("drawer_unread_summary_bar").assertCountEquals(0)

            // Both background tasks complete
            transport.emitSessionUpdate(s1.copy(state = SessionState.IDLE, turnStartedAt = null))
            transport.emitSessionUpdate(s2.copy(state = SessionState.IDLE, turnStartedAt = null))
            waitForIdle()

            // Unread summary bar, expanded row dot, and collapsed project group badge all appear
            onNodeWithTag("drawer_unread_summary_bar").assertIsDisplayed()
            onNodeWithTag("drawer_btn_filter_unread").assertTextContains("2 条未读回复")
            onNodeWithTag("session_unread_dot_s_u1", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("project_group_unread_/workspace/beta", useUnmergedTree = true).assertIsDisplayed()

            // Toggle unread-only filter -> auto-expands collapsed beta group and hides already-read session
            onNodeWithTag("drawer_btn_filter_unread").performClick()
            waitForIdle()
            onNodeWithTag("session_unread_dot_s_u2", useUnmergedTree = true).assertIsDisplayed()
            onAllNodesWithTag("session_row_s_read").assertCountEquals(0)

            // Clicking s_u1 marks it read, leaving 1 unread still filtered
            onNodeWithTag("session_row_s_u1").performClick()
            waitForIdle()
            onAllNodesWithTag("session_unread_dot_s_u1", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithTag("drawer_btn_filter_unread").assertTextContains("仅看未读 (1)")

            // Mark all read clears remaining unread and exits unread-only filter cleanly
            onNodeWithTag("drawer_btn_mark_all_read").performClick()
            waitForIdle()
            onAllNodesWithTag("drawer_unread_summary_bar").assertCountEquals(0)
            onNodeWithTag("session_row_s_read").assertIsDisplayed()

            // Manual mark-as-unread brings badge back
            store.markSessionUnread("s_u1")
            waitForIdle()
            onNodeWithTag("session_unread_dot_s_u1", useUnmergedTree = true).assertIsDisplayed()
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun mobileTopBarShowsUnreadCountBadgeAndClearsWhenOpenedFromDrawer() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val transport = FakeHubTransport()
        val sCurrent = makeSession("s_mob_cur", "移动端当前对话", state = SessionState.IDLE)
        val sBg = makeSession("s_mob_bg", "后台已回复任务", state = SessionState.RUNNING)
        transport.sessions.addAll(listOf(sCurrent, sBg))

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val store = ConsoleStore(storeScope, transport)
        try {
            setContent {
                Box(modifier = Modifier.size(390.dp, 844.dp)) {
                    ConsoleApp(externalStore = store, autoBootstrap = true)
                }
            }
            waitForIdle()
            store.selectSession("s_mob_cur")
            waitForIdle()

            onAllNodesWithTag("topbar_unread_badge_dot").assertCountEquals(0)

            // Background task finishes while user is in s_mob_cur
            transport.emitSessionUpdate(sBg.copy(state = SessionState.IDLE, turnStartedAt = null))
            waitForIdle()

            // Top-left menu icon shows numeric unread badge
            onNodeWithTag("topbar_unread_badge_dot").assertIsDisplayed()
            onNodeWithText("1").assertIsDisplayed()

            // Open drawer -> unread summary bar & row dot are visible
            onNodeWithTag("topbar_btn_menu").performClick()
            waitForIdle()
            onNodeWithTag("drawer_unread_summary_bar", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithTag("session_unread_dot_s_mob_bg", useUnmergedTree = true).assertIsDisplayed()

            // Tap unread session -> clears unread badge on topbar
            onNodeWithTag("session_row_s_mob_bg", useUnmergedTree = true).performClick()
            waitForIdle()
            onAllNodesWithTag("topbar_unread_badge_dot", useUnmergedTree = true).assertCountEquals(0)
        } finally {
            storeScope.cancel()
        }
    }
}
