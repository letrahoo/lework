package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.DailyUsageEntry
import dev.lework.protocol.EngineUsageEntry
import dev.lework.protocol.HourlyUsageEntry
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.ModelUsageEntry
import dev.lework.protocol.PlatformType
import dev.lework.protocol.ProxyUsageResult
import dev.lework.protocol.QuotaWindowInfo
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.SessionUsageResult
import dev.lework.protocol.TodayUsageSummary
import dev.lework.protocol.UsageQuotaResult
import dev.lework.protocol.UsageSummaryResult
import dev.lework.protocol.UsageTotals
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.HostUsageSnapshot
import dev.lework.store.aggregateHostUsageSummaries
import dev.lework.store.resolveAggregatedTodayTokensHint
import dev.lework.store.resolveUsageDashboardView
import dev.lework.ui.UsageDashboardSheet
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MultiHostUsageAggregationTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun buildSummary(
        days: Int,
        todayDate: String = "2026-12-10",
        yesterdayDate: String = "2026-12-09",
        todayTokens: Long,
        yesterdayTokens: Long,
        requestsToday: Int,
        requestsYesterday: Int,
        costToday: Double,
        costYesterday: Double,
        activeSessions: Int,
        engineId: String = "claude",
        model: String = "claude-opus-4-6",
        hour: Int = 14,
    ): UsageSummaryResult {
        val todayTotals = UsageTotals(
            inputTokens = todayTokens / 10,
            outputTokens = todayTokens / 20,
            cacheReadTokens = todayTokens - (todayTokens / 10) - (todayTokens / 20),
            cacheWriteTokens = 0L,
            totalTokens = todayTokens,
            requests = requestsToday,
            estimatedCostUsd = costToday,
        )
        val yesterdayTotals = UsageTotals(
            inputTokens = yesterdayTokens / 10,
            outputTokens = yesterdayTokens / 20,
            cacheReadTokens = yesterdayTokens - (yesterdayTokens / 10) - (yesterdayTokens / 20),
            cacheWriteTokens = 0L,
            totalTokens = yesterdayTokens,
            requests = requestsYesterday,
            estimatedCostUsd = costYesterday,
        )
        val totalTokens = if (days <= 1) todayTokens else todayTokens + yesterdayTokens
        val totalReqs = if (days <= 1) requestsToday else requestsToday + requestsYesterday
        val totalCost = if (days <= 1) costToday else costToday + costYesterday

        val windowTotals = UsageTotals(
            inputTokens = totalTokens / 10,
            outputTokens = totalTokens / 20,
            cacheReadTokens = totalTokens - (totalTokens / 10) - (totalTokens / 20),
            cacheWriteTokens = 0L,
            totalTokens = totalTokens,
            requests = totalReqs,
            estimatedCostUsd = totalCost,
        )
        val todaySummary = TodayUsageSummary(
            date = todayDate,
            totals = todayTotals,
            yesterdayTotals = yesterdayTotals,
            activeSessions = activeSessions,
            byEngine = listOf(
                EngineUsageEntry(
                    engineId = engineId,
                    supported = true,
                    inputTokens = todayTotals.inputTokens,
                    outputTokens = todayTotals.outputTokens,
                    cacheReadTokens = todayTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = todayTotals.totalTokens,
                    requests = requestsToday,
                    estimatedCostUsd = costToday,
                ),
            ),
            byModel = listOf(
                ModelUsageEntry(
                    model = model,
                    engineId = engineId,
                    inputTokens = todayTotals.inputTokens,
                    outputTokens = todayTotals.outputTokens,
                    cacheReadTokens = todayTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = todayTotals.totalTokens,
                    requests = requestsToday,
                    estimatedCostUsd = costToday,
                ),
            ),
            hourly = listOf(
                HourlyUsageEntry(
                    hour = hour,
                    inputTokens = todayTotals.inputTokens,
                    outputTokens = todayTotals.outputTokens,
                    cacheReadTokens = todayTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = todayTotals.totalTokens,
                    requests = requestsToday,
                    estimatedCostUsd = costToday,
                ),
            ),
        )
        val dailyEntries = buildList {
            if (days > 1 && yesterdayTokens > 0L) {
                add(
                    DailyUsageEntry(
                        date = yesterdayDate,
                        inputTokens = yesterdayTotals.inputTokens,
                        outputTokens = yesterdayTotals.outputTokens,
                        cacheReadTokens = yesterdayTotals.cacheReadTokens,
                        cacheWriteTokens = 0L,
                        totalTokens = yesterdayTokens,
                        requests = requestsYesterday,
                        estimatedCostUsd = costYesterday,
                    ),
                )
            }
            add(
                DailyUsageEntry(
                    date = todayDate,
                    inputTokens = todayTotals.inputTokens,
                    outputTokens = todayTotals.outputTokens,
                    cacheReadTokens = todayTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = todayTokens,
                    requests = requestsToday,
                    estimatedCostUsd = costToday,
                ),
            )
        }
        return UsageSummaryResult(
            days = days,
            generatedAt = 1_796_880_000_000L,
            todayDate = todayDate,
            totals = windowTotals,
            today = todaySummary,
            daily = dailyEntries,
            byEngine = listOf(
                EngineUsageEntry(
                    engineId = engineId,
                    supported = true,
                    inputTokens = windowTotals.inputTokens,
                    outputTokens = windowTotals.outputTokens,
                    cacheReadTokens = windowTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = windowTotals.totalTokens,
                    requests = totalReqs,
                    estimatedCostUsd = totalCost,
                ),
            ),
            byModel = listOf(
                ModelUsageEntry(
                    model = model,
                    engineId = engineId,
                    inputTokens = windowTotals.inputTokens,
                    outputTokens = windowTotals.outputTokens,
                    cacheReadTokens = windowTotals.cacheReadTokens,
                    cacheWriteTokens = 0L,
                    totalTokens = windowTotals.totalTokens,
                    requests = totalReqs,
                    estimatedCostUsd = totalCost,
                ),
            ),
        )
    }

    private fun hostConn(
        hubId: String,
        name: String,
        phase: HostConnectionPhase = HostConnectionPhase.CONNECTED,
    ): HostConnectionState = HostConnectionState(
        hubId = hubId,
        hub = HubInfo(id = hubId, name = name, role = HubRole.STANDALONE, platform = PlatformType.DARWIN, version = "0.10.5"),
        displayName = name,
        phase = phase,
    )

    @Test
    fun `aggregateHostUsageSummaries merges totals, daily, hourly, engines, and models across hosts`() {
        val mac = buildSummary(
            days = 14,
            todayTokens = 300_000L,
            yesterdayTokens = 200_000L,
            requestsToday = 10,
            requestsYesterday = 6,
            costToday = 0.60,
            costYesterday = 0.40,
            activeSessions = 2,
            engineId = "claude",
            model = "claude-opus-4-6",
            hour = 14,
        )
        val devbox = buildSummary(
            days = 14,
            todayTokens = 500_000L,
            yesterdayTokens = 100_000L,
            requestsToday = 15,
            requestsYesterday = 4,
            costToday = 1.00,
            costYesterday = 0.20,
            activeSessions = 3,
            engineId = "claude",
            model = "claude-opus-4-6",
            hour = 14,
        )
        val cloud = buildSummary(
            days = 14,
            todayTokens = 200_000L,
            yesterdayTokens = 0L,
            requestsToday = 8,
            requestsYesterday = 0,
            costToday = 0.25,
            costYesterday = 0.0,
            activeSessions = 1,
            engineId = "codex",
            model = "gpt-5.4",
            hour = 16,
        )

        val merged = aggregateHostUsageSummaries(listOf(mac, devbox, cloud), selectedDays = 14)

        assertEquals(1_300_000L, merged.totals.totalTokens)
        assertEquals(43, merged.totals.requests)
        assertEquals(2.45, merged.totals.estimatedCostUsd)

        val today = merged.today!!
        assertEquals(1_000_000L, today.totals.totalTokens)
        assertEquals(300_000L, today.yesterdayTotals?.totalTokens)
        assertEquals(6, today.activeSessions)
        assertEquals(2, today.hourly.size)
        assertEquals(800_000L, today.hourly.first { it.hour == 14 }.totalTokens)
        assertEquals(200_000L, today.hourly.first { it.hour == 16 }.totalTokens)

        assertEquals(2, merged.daily.size)
        assertEquals(300_000L, merged.daily.first { it.date == "2026-12-09" }.totalTokens)
        assertEquals(1_000_000L, merged.daily.first { it.date == "2026-12-10" }.totalTokens)

        assertEquals(2, merged.byEngine.size)
        assertEquals("claude", merged.byEngine[0].engineId)
        assertEquals(1_100_000L, merged.byEngine[0].totalTokens)
        assertEquals("codex", merged.byEngine[1].engineId)
        assertEquals(200_000L, merged.byEngine[1].totalTokens)

        assertEquals(2, merged.byModel.size)
        assertEquals("claude-opus-4-6", merged.byModel[0].model)
        assertEquals(1_100_000L, merged.byModel[0].totalTokens)
    }

    @Test
    fun `resolveUsageDashboardView merges estimated windows, preserves per-host reported percentages, and collapses offline proxies`() {
        val macQuota = UsageQuotaResult(
            generatedAt = 1_796_880_000_000L,
            windows = listOf(
                QuotaWindowInfo(
                    id = "claude:5h",
                    engineId = "claude",
                    windowKind = "five_hour",
                    label = "Claude · 5 小时窗口",
                    source = "estimated",
                    active = true,
                    usedTokens = 400_000L,
                    estimatedCostUsd = 0.80,
                    burnRateTokensPerMin = 2_000.0,
                    windowMinutes = 300,
                    startedAt = 1_000L,
                    resetsAt = 20_000L,
                ),
                QuotaWindowInfo(
                    id = "codex:7d",
                    engineId = "codex",
                    windowKind = "weekly",
                    label = "Codex · 周额度",
                    source = "reported",
                    active = true,
                    usedPercent = 32.0,
                    usedTokens = 300_000L,
                    windowMinutes = 10_080,
                ),
            ),
        )
        val devboxQuota = UsageQuotaResult(
            generatedAt = 1_796_880_000_000L,
            windows = listOf(
                QuotaWindowInfo(
                    id = "claude:5h",
                    engineId = "claude",
                    windowKind = "five_hour",
                    label = "Claude · 5 小时窗口",
                    source = "estimated",
                    active = true,
                    usedTokens = 600_000L,
                    estimatedCostUsd = 1.20,
                    burnRateTokensPerMin = 3_000.0,
                    windowMinutes = 300,
                    startedAt = 2_000L,
                    resetsAt = 25_000L,
                ),
                QuotaWindowInfo(
                    id = "codex:7d",
                    engineId = "codex",
                    windowKind = "weekly",
                    label = "Codex · 周额度",
                    source = "reported",
                    active = true,
                    usedPercent = 45.0,
                    usedTokens = 500_000L,
                    windowMinutes = 10_080,
                ),
            ),
        )

        val offlineProxy = ProxyUsageResult(
            endpoint = "http://127.0.0.1:8317",
            reachable = false,
            exposedModels = 0,
            managementEnabled = false,
            note = "本地代理未启动或无法连接",
        )

        val state = ConsoleUiState(
            connectedHosts = linkedMapOf(
                "hub_mac" to hostConn("hub_mac", "MacBook"),
                "hub_devbox" to hostConn("hub_devbox", "Devbox"),
            ),
            activeSessionHostId = "hub_mac",
            usageHostScopeId = null,
            usageByHost = linkedMapOf(
                "hub_mac" to HostUsageSnapshot(
                    hubId = "hub_mac",
                    hostDisplayName = "MacBook",
                    summary = buildSummary(14, todayTokens = 100_000L, yesterdayTokens = 0L, requestsToday = 4, requestsYesterday = 0, costToday = 0.2, costYesterday = 0.0, activeSessions = 1),
                    quota = macQuota,
                    proxy = offlineProxy,
                    fetchedDays = 14,
                ),
                "hub_devbox" to HostUsageSnapshot(
                    hubId = "hub_devbox",
                    hostDisplayName = "Devbox",
                    summary = buildSummary(14, todayTokens = 300_000L, yesterdayTokens = 0L, requestsToday = 8, requestsYesterday = 0, costToday = 0.6, costYesterday = 0.0, activeSessions = 2),
                    quota = devboxQuota,
                    proxy = offlineProxy,
                    fetchedDays = 14,
                ),
            ),
        )

        val view = resolveUsageDashboardView(state)
        assertTrue(view.isMultiHostMode)
        assertNull(view.effectiveScopeHostId)

        // Estimated Claude 5h window merged into one total entry (400k + 600k = 1M)
        val claudeWindows = view.quotaWindows.filter { it.window.id == "claude:5h" }
        assertEquals(1, claudeWindows.size)
        assertEquals(1_000_000L, claudeWindows.first().window.usedTokens)
        assertEquals(5_000.0, claudeWindows.first().window.burnRateTokensPerMin)
        assertNull(claudeWindows.first().hostLabel)

        // Reported Codex official percentages kept separate with host labels (never summed to 77%)
        val codexWindows = view.quotaWindows.filter { it.window.id == "codex:7d" }
        assertEquals(2, codexWindows.size)
        assertEquals(setOf("MacBook", "Devbox"), codexWindows.mapNotNull { it.hostLabel }.toSet())
        assertEquals(setOf(32.0, 45.0), codexWindows.mapNotNull { it.window.usedPercent }.toSet())

        // All-offline proxies collapsed into single compact count
        assertTrue(view.proxies.isEmpty())
        assertEquals(2, view.unavailableProxyHostCount)

        // Host breakdown sorted by totalTokens descending with accurate share %
        assertEquals(listOf("hub_devbox", "hub_mac"), view.hostBreakdown.map { it.hubId })
        assertEquals(75.0, view.hostBreakdown[0].sharePercent)
        assertEquals(25.0, view.hostBreakdown[1].sharePercent)

        // Sidebar hint reflects aggregated multi-host today tokens
        val hint = resolveAggregatedTodayTokensHint(state)
        assertEquals(400_000L to 2, hint)
    }

    @Test
    fun `ConsoleStore concurrently fetches 3 hosts, tolerates one host failure, and switches scope without interrupting active session`() = runTest {
        val macTransport = FakeHubTransport().apply {
            customHubId = "hub_mac"
            customHubName = "MacBook Pro"
            customBaseUrl = "https://127.0.0.1:64450"
            sessions.clear()
            sessions.add(
                SessionMeta(
                    id = "host:claude:mac_s1",
                    engineId = "claude",
                    cwd = "/Users/dev/lework",
                    title = "Mac 会话",
                    state = SessionState.IDLE,
                    createdAt = 1_000L,
                    updatedAt = 2_000L,
                    lastSeq = 0,
                ),
            )
            customUsageSummaryProvider = { days ->
                buildSummary(days, todayTokens = 200_000L, yesterdayTokens = 100_000L, requestsToday = 5, requestsYesterday = 3, costToday = 0.40, costYesterday = 0.20, activeSessions = 1)
            }
        }
        val devboxTransport = FakeHubTransport().apply {
            customHubId = "hub_devbox"
            customHubName = "Devbox"
            customBaseUrl = "https://100.88.1.9:64450"
            sessions.clear()
            customUsageSummaryProvider = { days ->
                buildSummary(days, todayTokens = 600_000L, yesterdayTokens = 400_000L, requestsToday = 15, requestsYesterday = 10, costToday = 1.20, costYesterday = 0.80, activeSessions = 2)
            }
        }
        val cloudTransport = FakeHubTransport().apply {
            customHubId = "hub_cloud"
            customHubName = "Cloud Node"
            customBaseUrl = "https://100.88.1.10:64450"
            sessions.clear()
            failUsageSummary = true
        }

        val spawned = ArrayDeque(listOf(devboxTransport, cloudTransport))
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(
                scope = storeScope,
                rpc = macTransport,
                transportFactory = { spawned.removeFirst() },
            )
            store.bootstrapOrConnect()
            runCurrent()
            store.selectSession("host:claude:mac_s1", "hub_mac")
            runCurrent()

            assertTrue(
                store.connectAdditionalHost(
                    hubId = "hub_devbox",
                    baseUrl = "https://100.88.1.9:64450",
                    token = "tok_devbox",
                    activateAfterConnect = false,
                ),
            )
            assertTrue(
                store.connectAdditionalHost(
                    hubId = "hub_cloud",
                    baseUrl = "https://100.88.1.10:64450",
                    token = "tok_cloud",
                    activateAfterConnect = false,
                ),
            )
            runCurrent()

            assertEquals(3, store.state.value.connectedHosts.size)
            assertEquals("hub_mac", store.state.value.effectiveActiveHostId)
            assertEquals("host:claude:mac_s1", store.state.value.activeSessionId)

            // Fetch all 3 hosts concurrently (cloud fails gracefully; mac + devbox aggregate)
            store.refreshUsageDashboard(days = 14)
            runCurrent()

            val afterFetch = store.state.value
            assertFalse(afterFetch.usageLoading)
            assertNull(afterFetch.usageHostScopeId)
            assertEquals(3, afterFetch.usageByHost.size)
            assertEquals(1_300_000L, afterFetch.usageSummary?.totals?.totalTokens)
            assertEquals(800_000L, afterFetch.usageSummary?.today?.totals?.totalTokens)
            assertTrue(afterFetch.usageByHost["hub_cloud"]?.error != null)

            // Switch usage scope to Devbox: 0ms in-memory projection, active session stays untouched on Mac!
            store.selectUsageHostScope("hub_devbox")
            runCurrent()
            val devboxScope = store.state.value
            assertEquals("hub_devbox", devboxScope.usageHostScopeId)
            assertEquals(1_000_000L, devboxScope.usageSummary?.totals?.totalTokens)
            assertEquals(600_000L, devboxScope.usageSummary?.today?.totals?.totalTokens)
            assertEquals("hub_mac", devboxScope.effectiveActiveHostId)
            assertEquals("host:claude:mac_s1", devboxScope.activeSessionId)

            // Switch back to All Hosts
            store.selectUsageHostScope(null)
            runCurrent()
            assertNull(store.state.value.usageHostScopeId)
            assertEquals(1_300_000L, store.state.value.usageSummary?.totals?.totalTokens)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `UsageDashboardSheet hides host scope bar in single-host mode and supports drill-down in multi-host mode`() = runComposeUiTest {
        val macSummary = buildSummary(14, todayTokens = 200_000L, yesterdayTokens = 100_000L, requestsToday = 6, requestsYesterday = 3, costToday = 0.40, costYesterday = 0.20, activeSessions = 1)
        val devboxSummary = buildSummary(14, todayTokens = 800_000L, yesterdayTokens = 400_000L, requestsToday = 20, requestsYesterday = 10, costToday = 1.60, costYesterday = 0.80, activeSessions = 2)

        val macSessionUsage = SessionUsageResult(
            sessionId = "host:claude:mac_1",
            engineId = "claude",
            model = "claude-opus-4-6",
            supported = true,
            contextTokens = 50_000L,
            contextWindow = 200_000L,
            contextPercent = 25.0,
            lastInputTokens = 1_000L,
            lastOutputTokens = 500L,
            totals = UsageTotals(totalTokens = 50_000L, requests = 3),
        )

        var uiState by mutableStateOf(
            ConsoleUiState(
                hub = HubInfo(id = "hub_mac", name = "MacBook Pro", role = HubRole.STANDALONE, platform = PlatformType.DARWIN, version = "0.10.5"),
                connectedHosts = linkedMapOf("hub_mac" to hostConn("hub_mac", "MacBook Pro")),
                activeSessionHostId = "hub_mac",
                usageSelectedDays = 14,
                usageByHost = linkedMapOf(
                    "hub_mac" to HostUsageSnapshot("hub_mac", "MacBook Pro", summary = macSummary, fetchedDays = 14),
                ),
                usageSummary = macSummary,
                activeSessionUsage = macSessionUsage,
            ),
        )

        setContent {
            MaterialTheme {
                UsageDashboardSheet(
                    state = uiState,
                    onSelectDays = { d -> uiState = uiState.copy(usageSelectedDays = d) },
                    onRefresh = {},
                    onSelectHostScope = { hostId -> uiState = uiState.copy(usageHostScopeId = hostId) },
                )
            }
        }

        // 1. Single-host mode: no redundant host switcher bar or host breakdown card, clear host subtitle
        onAllNodesWithTag("usage_host_scope_row").assertCountEquals(0)
        onAllNodesWithTag("usage_host_breakdown_card").assertCountEquals(0)
        onNodeWithTag("usage_scope_subtitle").assertTextContains("MacBook Pro", substring = true)

        // 2. Upgrade state to 2 connected hosts: host scope bar + breakdown card appear immediately
        uiState = uiState.copy(
            connectedHosts = linkedMapOf(
                "hub_mac" to hostConn("hub_mac", "MacBook Pro"),
                "hub_devbox" to hostConn("hub_devbox", "Remote Devbox"),
            ),
            usageByHost = linkedMapOf(
                "hub_mac" to HostUsageSnapshot("hub_mac", "MacBook Pro", summary = macSummary, fetchedDays = 14),
                "hub_devbox" to HostUsageSnapshot("hub_devbox", "Remote Devbox", summary = devboxSummary, fetchedDays = 14),
            ),
        )
        waitForIdle()

        onNodeWithTag("usage_host_scope_row").assertIsDisplayed()
        onNodeWithTag("usage_host_pill_all").assertIsDisplayed()
        onNodeWithTag("usage_scope_subtitle").assertTextContains("已汇总 2 台主机", substring = true)
        onNodeWithText("当前会话上下文").assertIsDisplayed()
        onNodeWithTag("usage_host_breakdown_card").assertExists()

        // 3. Click Devbox pill -> single-host detail; Mac's active session card is hidden to avoid confusion
        onNodeWithTag("usage_host_pill_hub_devbox").performClick()
        waitForIdle()

        assertEquals("hub_devbox", uiState.usageHostScopeId)
        onNodeWithTag("usage_scope_subtitle").assertTextContains("Remote Devbox", substring = true)
        onAllNodesWithTag("usage_host_breakdown_card").assertCountEquals(0)
        assertTrue(onAllNodesWithTag("usage_host_pill_all").fetchSemanticsNodes().isNotEmpty())

        // 4. Click "全部主机" pill -> returns to aggregated view
        onNodeWithTag("usage_host_pill_all").performClick()
        waitForIdle()

        assertNull(uiState.usageHostScopeId)
        onNodeWithTag("usage_scope_subtitle").assertTextContains("已汇总 2 台主机", substring = true)
    }
}
