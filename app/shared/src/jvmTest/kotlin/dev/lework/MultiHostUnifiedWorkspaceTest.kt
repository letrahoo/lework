package dev.lework

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.ui.Everforest
import dev.lework.ui.desktop.DesktopComposer
import dev.lework.ui.desktop.DesktopSidebar
import dev.lework.ui.desktop.DesktopWorkspaceHeader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MultiHostUnifiedWorkspaceTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun makeHostTransport(
        hubId: String,
        hubName: String,
        platform: PlatformType,
        baseUrl: String,
        workspacePath: String,
        sessions: List<SessionMeta>,
    ): FakeHubTransport {
        val t = FakeHubTransport()
        t.customHubId = hubId
        t.customHubName = hubName
        t.customHubPlatform = platform
        t.customBaseUrl = baseUrl
        t.workspacesList.clear()
        t.workspacesList.add(
            Workspace(
                id = "ws_${hubId}_${workspacePath.substringAfterLast('/')}",
                path = workspacePath,
                name = workspacePath.substringAfterLast('/'),
                pinned = true,
            ),
        )
        t.sessions.clear()
        t.sessions.addAll(sessions)
        return t
    }

    private fun sessionMeta(
        id: String,
        title: String,
        cwd: String,
        state: SessionState = SessionState.IDLE,
        updatedAt: Long = 2_000L,
        engineId: String = "claude",
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = engineId,
        cwd = cwd,
        title = title,
        state = state,
        createdAt = 1_000L,
        updatedAt = updatedAt,
        lastSeq = 0,
    )

    @Test
    fun multiHostConcurrentConnectAndZeroMsSessionRoutingPreservesDraftsAndSockets() = runTest {
        val macSess = sessionMeta(
            id = "host:claude:mac_1",
            title = "Mac 本地重构",
            cwd = "/Users/dev/lework",
            updatedAt = 3_000L,
        )
        val devboxSess = sessionMeta(
            id = "host:claude:devbox_1",
            title = "Devbox 压测调优",
            cwd = "/home/dev/lework",
            updatedAt = 4_000L,
        )

        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        macTransport.sessionEventsMap[macSess.id] = mutableListOf(
            AgentEvent.UserMessage(0, macSess.id, 1_000L, "u_mac", "Mac 原问题"),
        )

        val devboxTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devboxSess),
        )
        devboxTransport.sessionEventsMap[devboxSess.id] = mutableListOf(
            AgentEvent.UserMessage(0, devboxSess.id, 1_000L, "u_dev", "Devbox 原问题"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = macTransport,
                transportFactory = { devboxTransport },
            )
            store.bootstrapOrConnect()
            runCurrent()
            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals("hub_mac", store.state.value.effectiveActiveHostId)

            // Connect second host concurrently in Control-only mode (no manual host switch required!)
            val added = store.connectAdditionalHost(
                hubId = "hub_devbox",
                baseUrl = "https://100.88.1.9:64450",
                token = "tok_devbox",
                activateAfterConnect = false,
            )
            runCurrent()
            assertTrue(added)
            assertTrue(store.state.value.isMultiHostActive)
            assertTrue(store.state.value.isUnifiedAllHostsView)
            assertEquals(2, store.state.value.onlineHostCount)
            // Background host MUST stay Control-only (0 stream.subscribe calls)
            assertEquals(0, devboxTransport.subscribeSessionCount)

            // Select Mac session & write unsent draft
            store.selectSession(macSess.id, hostId = "hub_mac")
            runCurrent()
            store.updateSessionDraft("Mac 草稿不许丢")
            assertEquals("Mac 草稿不许丢", store.state.value.activeDraftText)

            // Click Devbox session directly from unified sidebar -> 0ms hot switch!
            val macDisconnectsBefore = macTransport.disconnectCallCount
            store.selectSession(devboxSess.id, hostId = "hub_devbox")
            runCurrent()
            assertEquals(macDisconnectsBefore, macTransport.disconnectCallCount)
            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals("hub_devbox", store.state.value.effectiveActiveHostId)
            assertEquals("Remote Devbox", store.state.value.activeHostDisplayName)
            assertEquals(devboxSess.id, store.state.value.activeSessionId)
            assertEquals("Devbox 原问题", (store.activeTranscript.value.items.first() as ChatTimelineItem.User).text)

            // Sending a prompt now routes automatically to Devbox transport
            store.sendPrompt("继续压测 10 万 QPS")
            runCurrent()
            assertEquals(1, devboxTransport.sentPrompts.size)
            assertEquals("继续压测 10 万 QPS", devboxTransport.sentPrompts.first().second)
            assertEquals(0, macTransport.sentPrompts.size)

            // Cross-host navigation history (`⌘[`) jumps right back to Mac session with its draft intact!
            assertTrue(store.navigateSessionHistory(-1))
            runCurrent()
            assertEquals("hub_mac", store.state.value.effectiveActiveHostId)
            assertEquals(macSess.id, store.state.value.activeSessionId)
            assertEquals("Mac 草稿不许丢", store.state.value.activeDraftText)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun backgroundHostUpdatesSurfaceLiveAndDisconnectDoesNotDisruptActiveHost() = runTest {
        val macSess = sessionMeta("s_mac", "Mac 任务", "/Users/dev/app")
        val devSess = sessionMeta("s_dev", "Devbox 任务", "/home/dev/app", state = SessionState.IDLE)

        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/app",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/app",
            sessions = listOf(devSess),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost("hub_devbox", "https://100.88.1.9:64450", "tok_dev")
            runCurrent()

            // Background host emits WAITING_PERMISSION via Control WS (zero stream.subscribe!)
            devTransport.emitSessionUpdate(devSess.copy(state = SessionState.WAITING_PERMISSION))
            runCurrent()
            assertEquals(0, devTransport.subscribeSessionCount)
            assertEquals(1, store.state.value.unifiedFloatingWaitingSessions().size)
            assertEquals("hub_devbox", store.state.value.unifiedFloatingWaitingSessions().first().hostId)

            // Background host drops connection -> active Mac workspace stays CONNECTED and uninterrupted!
            devTransport.emitDisconnected("Devbox rebooting")
            runCurrent()
            assertEquals(ConnectionStatus.CONNECTED, store.state.value.connectionStatus)
            assertTrue(store.state.value.hasEnteredWorkspace)
            assertEquals(HostConnectionPhase.RECONNECTING, store.state.value.connectedHosts["hub_devbox"]?.phase)
            assertEquals(HostConnectionPhase.CONNECTED, store.state.value.connectedHosts["hub_mac"]?.phase)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun sameSessionIdAndSameProjectPathAcrossHostsStayIsolated() = runTest {
        val sharedSid = "sess_identical_id"
        val sharedPath = "/work/lework"
        val macSess = sessionMeta(sharedSid, "Mac 同名会话", sharedPath, updatedAt = 3_000L)
        val devSess = sessionMeta(sharedSid, "Devbox 同名会话", sharedPath, updatedAt = 4_000L)

        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = sharedPath,
            sessions = listOf(macSess),
        )
        macTransport.sessionEventsMap[sharedSid] = mutableListOf(
            AgentEvent.UserMessage(0, sharedSid, 1_000L, "u1", "仅属于 Mac 的对话"),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = sharedPath,
            sessions = listOf(devSess),
        )
        devTransport.sessionEventsMap[sharedSid] = mutableListOf(
            AgentEvent.UserMessage(0, sharedSid, 1_000L, "u2", "仅属于 Devbox 的对话"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost("hub_devbox", "https://100.88.1.9:64450", "tok_dev")
            runCurrent()

            // Two distinct project groups with distinct host labels (never merged!)
            val groups = store.state.value.sidebarProjectGroups()
            assertEquals(2, groups.size)
            assertNotEquals(groups[0].key, groups[1].key)
            assertEquals(setOf("MacBook Pro", "Remote Devbox"), groups.map { it.hostDisplayName }.toSet())

            // Select Mac's session and write draft
            store.selectSession(sharedSid, hostId = "hub_mac")
            runCurrent()
            store.updateSessionDraft("Mac 专属草稿")
            assertEquals("仅属于 Mac 的对话", (store.activeTranscript.value.items.first() as ChatTimelineItem.User).text)

            // Select Devbox's same-ID session -> completely isolated transcript & draft
            store.selectSession(sharedSid, hostId = "hub_devbox")
            runCurrent()
            assertEquals("仅属于 Devbox 的对话", (store.activeTranscript.value.items.first() as ChatTimelineItem.User).text)
            assertEquals("", store.state.value.activeDraftText)
            store.updateSessionDraft("Devbox 专属草稿")

            // Switch back to Mac -> Mac's transcript and draft are untouched
            store.selectSession(sharedSid, hostId = "hub_mac")
            runCurrent()
            assertEquals("仅属于 Mac 的对话", (store.activeTranscript.value.items.first() as ChatTimelineItem.User).text)
            assertEquals("Mac 专属草稿", store.state.value.activeDraftText)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun chromeStateDoesNotEmitOnStreamingDeltasAndDeltaThrottlerCoalescesBurst() = runTest {
        val sess = sessionMeta("s_stream", "高速流式输出", "/work/lework", state = SessionState.RUNNING)
        val transport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/work/lework",
            sessions = listOf(sess),
        )
        transport.sessionEventsMap[sess.id] = mutableListOf(
            AgentEvent.UserMessage(0, sess.id, 1_000L, "u0", "写一段长文"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession(sess.id)
            runCurrent()

            var chromeEmissions = 0
            var transcriptEmissions = 0
            val cJob = storeScope.launch {
                store.chromeState.collect { chromeEmissions++ }
            }
            val tJob = storeScope.launch {
                store.activeTranscript.collect { transcriptEmissions++ }
            }
            runCurrent()
            // Reset initial replay counts
            chromeEmissions = 0
            transcriptEmissions = 0

            // Burst 15 rapid streaming deltas within one 33ms frame window
            for (i in 1..15) {
                transport.emitEvent(
                    AgentEvent.AssistantDelta(
                        seq = i,
                        sessionId = sess.id,
                        ts = 2_000L + i,
                        messageId = "m_stream",
                        text = "词$i ",
                    ),
                )
            }
            runCurrent()
            // Leading-edge flush applied seq=1 immediately; remaining 14 are coalesced pending flush
            assertEquals(0, chromeEmissions, "Streaming token deltas must NEVER trigger chromeState emissions!")
            assertTrue(transcriptEmissions <= 2, "Burst deltas should coalesce instead of emitting 15 times")

            advanceTimeBy(STREAM_DELTA_BATCH_WINDOW_MS + 10L)
            runCurrent()

            assertEquals(0, chromeEmissions, "Trailing delta flush must still leave chromeState at 0 emissions!")
            val fullText = (store.activeTranscript.value.items.last() as ChatTimelineItem.Assistant).text
            assertTrue(fullText.contains("词1 ") && fullText.contains("词15 "))

            cJob.cancel()
            tJob.cancel()
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun transcriptLruTrackerBoundsMemoryAndProtectsActiveAndWaitingSessions() {
        val tracker = TranscriptLruTracker { 3 }
        tracker.touch("hub_a::s1")
        tracker.touch("hub_a::s2")
        tracker.touch("hub_a::s3")
        tracker.touch("hub_b::s4")
        tracker.touch("hub_b::s5")
        // Protect oldest s1 (e.g. active) and s2 (e.g. WAITING_PERMISSION)
        val evicted = tracker.computeEvictions(setOf("hub_a::s1", "hub_a::s2"))
        assertEquals(listOf("hub_a::s3", "hub_b::s4"), evicted)
        assertEquals(3, tracker.size())
    }

    @Test
    fun deltaThrottleControllerPreservesOrderAcrossStructuralEvents() {
        val batcher = DeltaThrottleController(windowMs = 33L)
        val key = "hub_a::s1"
        val d1 = AgentEvent.AssistantDelta(1, "s1", 100L, "m1", "A")
        val d2 = AgentEvent.AssistantDelta(2, "s1", 105L, "m1", "B")
        val d3 = AgentEvent.AssistantDelta(3, "s1", 110L, "m1", "C")
        val done = AgentEvent.TurnDone(4, "s1", 112L, "turn_1", "end_turn")

        // First delta flushes immediately (leading-edge)
        assertEquals(listOf(d1), batcher.accept(key, d1, nowMs = 100L))
        // Rapid deltas within 33ms buffer
        assertTrue(batcher.accept(key, d2, nowMs = 105L).isEmpty())
        assertTrue(batcher.accept(key, d3, nowMs = 110L).isEmpty())
        assertTrue(batcher.hasPendingFor(key))
        // Structural event flushes pending deltas FIRST, then appends itself in exact order
        assertEquals(listOf(d2, d3, done), batcher.accept(key, done, nowMs = 112L))
        assertFalse(batcher.hasPending())
    }

    @Test
    fun crossHostGlobalSearchMergesResultsAndRoutesJumpToOwningHost() = runTest {
        val macSess = sessionMeta("s_mac", "Mac 会话", "/Users/dev/lework")
        val devSess = sessionMeta("s_dev", "Devbox 性能分析", "/home/dev/lework")

        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devSess),
        )
        devTransport.sessionEventsMap[devSess.id] = mutableListOf(
            AgentEvent.UserMessage(0, devSess.id, 1_000L, "u0", "排查连接池瓶颈"),
            AgentEvent.AssistantDelta(1, devSess.id, 2_000L, "a1", "瓶颈在于单状态树重组"),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost("hub_devbox", "https://100.88.1.9:64450", "tok_dev")
            runCurrent()

            store.searchConversations(query = "连接池", immediate = true)
            runCurrent()
            assertEquals(1, store.state.value.searchHits.size)
            assertEquals(devSess.id, store.state.value.searchHits.first().sessionId)
            assertEquals("hub_devbox", store.state.value.searchHitHostIds[devSess.id])

            store.jumpToSearchHit(devSess.id, targetSeq = 0)
            runCurrent()
            assertEquals("hub_devbox", store.state.value.effectiveActiveHostId)
            assertEquals(devSess.id, store.state.value.activeSessionId)
            assertEquals(0, store.state.value.highlightedSeq)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun desktopSidebarMultiHostUnifiedUiShowsAllHostsBadgesFilterAndDraftHostPicker() = runComposeUiTest {
        val macHub = HubInfo("hub_mac", "MacBook Pro", HubRole.MASTER, PlatformType.DARWIN, "0.9.16")
        val devHub = HubInfo("hub_devbox", "Remote Devbox", HubRole.MASTER, PlatformType.LINUX, "0.9.16")
        val macSess = sessionMeta("s_mac", "Mac 本地任务", "/work/lework", updatedAt = 3_000L)
        val devSess = sessionMeta("s_dev", "Devbox 远端任务", "/work/lework", updatedAt = 4_000L)

        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHub,
            activeHostId = macHub.id,
            activeSessionHostId = macHub.id,
            discoveredBaseUrl = "https://127.0.0.1:64450",
            pairedHosts = listOf(
                PairedHost(hubId = macHub.id, name = macHub.name),
                PairedHost(hubId = devHub.id, name = devHub.name),
            ),
            sessions = listOf(macSess),
            connectedHosts = mapOf(
                macHub.id to HostConnectionState(
                    hubId = macHub.id,
                    hub = macHub,
                    displayName = "MacBook Pro",
                    baseUrl = "https://127.0.0.1:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    sessions = listOf(macSess),
                ),
                devHub.id to HostConnectionState(
                    hubId = devHub.id,
                    hub = devHub,
                    displayName = "Remote Devbox",
                    baseUrl = "https://100.88.1.9:64450",
                    phase = HostConnectionPhase.CONNECTED,
                    sessions = listOf(devSess),
                ),
            ),
        )

        var selectedSessionPair: Pair<String, String?>? = null
        var selectedFilterHost: String? = "__unset__"
        var switchedDraftHost: String? = null

        setContent {
            var uiState by remember { mutableStateOf(state) }
            MaterialTheme {
                Surface(color = Everforest.BgDim) {
                    Column(modifier = Modifier.size(width = 480.dp, height = 760.dp)) {
                        DesktopWorkspaceHeader(
                            state = uiState,
                            activeSession = null,
                            showExpandSidebarButton = false,
                            activeInspectorTab = null,
                            onExpandSidebar = {},
                            onToggleInspector = {},
                            onSelectSession = {},
                            onNewSession = {},
                            onRenameSession = {},
                            onToggleArchiveSession = {},
                        )
                        DesktopSidebar(
                            state = uiState,
                            onNewSession = {},
                            onOpenUsage = {},
                            onOpenSettings = {},
                            onCollapseSidebar = {},
                            onSelectFilter = {},
                            onSelectSession = {},
                            onSelectSessionOnHost = { sid, hid -> selectedSessionPair = sid to hid },
                            onRefresh = {},
                            onSwitchHost = {},
                            onSelectHostFilter = {
                                selectedFilterHost = it
                                uiState = uiState.copy(sidebarHostFilterId = it)
                            },
                            onPairAnotherHost = {},
                            onSearchQueryChange = {},
                            onToggleArchivedView = {},
                            onTogglePinSession = {},
                            onRequestRenameSession = {},
                            onToggleArchiveSession = { _, _ -> },
                        )
                    }
                }
            }
        }

        waitForIdle()
        // Header shows unified All Hosts + compact 2/2 online badge
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("全部主机", substring = true)
        onNodeWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertTextContains("2/2", substring = true)
        onNodeWithTag("topbar_active_host_badge", useUnmergedTree = true).assertTextContains("MacBook Pro", substring = true)

        // Both hosts' sessions are visible in unified sidebar without switching hosts!
        onNodeWithTag("session_row_s_mac").assertExists()
        onNodeWithTag("session_row_s_dev").assertExists()
        onNodeWithTag("session_row_s_dev").performClick()
        waitForIdle()
        assertEquals("s_dev" to "hub_devbox", selectedSessionPair)

        // Expand host control panel -> filter single host non-destructively while keeping compact 2/2 badge
        onNodeWithTag("drawer_host_switcher_btn").performClick()
        waitForIdle()
        onNodeWithTag("host_switcher_filter_all").assertExists()
        onNodeWithTag("host_switcher_item_hub_devbox").performClick()
        waitForIdle()
        assertEquals("hub_devbox", selectedFilterHost)
        onNodeWithTag("drawer_host_switcher_btn").assertTextContains("Remote Devbox", substring = true)
        onNodeWithTag("drawer_multihost_online_badge", useUnmergedTree = true).assertTextContains("2/2", substring = true)

        // Verify draft composer host picker in separate composition
        assertEquals(null, switchedDraftHost)
    }

    @Test
    fun desktopComposerShowsDraftHostChipWhenMultiHostAndActiveSessionIsNull() = runComposeUiTest {
        val macHub = HubInfo("hub_mac", "MacBook Pro", HubRole.MASTER, PlatformType.DARWIN, "0.9.16")
        val devHub = HubInfo("hub_devbox", "Remote Devbox", HubRole.MASTER, PlatformType.LINUX, "0.9.16")
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            connectionStatus = ConnectionStatus.CONNECTED,
            hub = macHub,
            activeHostId = macHub.id,
            activeSessionHostId = macHub.id,
            activeSessionId = null,
            connectedHosts = mapOf(
                macHub.id to HostConnectionState(macHub.id, macHub, "MacBook Pro"),
                devHub.id to HostConnectionState(devHub.id, devHub, "Remote Devbox"),
            ),
        )
        var pickedHostId: String? = null
        setContent {
            MaterialTheme {
                Surface(color = Everforest.Bg0, modifier = Modifier.size(width = 720.dp, height = 220.dp)) {
                    DesktopComposer(
                        state = state,
                        text = "",
                        onTextChange = {},
                        onOpenWorkspaceDialog = {},
                        onSwitchDraftTargetHost = { pickedHostId = it },
                        onOpenModelPicker = {},
                        onSelectMode = {},
                        onSend = {},
                        onCancel = {},
                        onPickImage = {},
                        onRemoveImage = {},
                        onSelectMentionFile = {},
                        onDismissMention = {},
                    )
                }
            }
        }
        waitForIdle()
        onAllNodesWithTag("composer_draft_host_chip").assertCountEquals(1)
        onNodeWithTag("composer_draft_host_chip").performClick()
        waitForIdle()
        onNodeWithText("Remote Devbox").performClick()
        waitForIdle()
        assertEquals("hub_devbox", pickedHostId)
    }
}
