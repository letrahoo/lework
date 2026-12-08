package dev.lework

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.DailyUsageEntry
import dev.lework.protocol.EngineUsageEntry
import dev.lework.protocol.HourlyUsageEntry
import dev.lework.protocol.ModelUsageEntry
import dev.lework.protocol.ProxyUsageResult
import dev.lework.protocol.TodayUsageSummary
import dev.lework.protocol.UsageSummaryResult
import dev.lework.protocol.UsageTotals
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.ui.UsageDashboardSheet
import dev.lework.ui.formatDeltaComparisonLabel
import dev.lework.ui.formatHourLabel
import dev.lework.ui.formatHourRangeLabel
import dev.lework.ui.formatLocalDateString
import dev.lework.ui.formatUsageRangeLabel
import dev.lework.ui.resolveTodayUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class UsageTodayDimensionTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `resolveTodayUsage prefers Hub today payload and gracefully falls back for legacy Hubs`() {
        val modernSummary = UsageSummaryResult(
            days = 14,
            generatedAt = 1_796_716_800_000L,
            todayDate = "2026-12-08",
            totals = UsageTotals(totalTokens = 900_000L, requests = 30, estimatedCostUsd = 2.0),
            today = TodayUsageSummary(
                date = "2026-12-08",
                totals = UsageTotals(
                    inputTokens = 20_000L,
                    outputTokens = 5_000L,
                    cacheReadTokens = 100_000L,
                    cacheWriteTokens = 10_000L,
                    totalTokens = 135_000L,
                    requests = 6,
                    estimatedCostUsd = 0.35,
                ),
                yesterdayTotals = UsageTotals(totalTokens = 100_000L, requests = 4, estimatedCostUsd = 0.25),
                activeSessions = 2,
                hourly = listOf(
                    HourlyUsageEntry(
                        hour = 14,
                        inputTokens = 20_000L,
                        outputTokens = 5_000L,
                        cacheReadTokens = 100_000L,
                        cacheWriteTokens = 10_000L,
                        totalTokens = 135_000L,
                        requests = 6,
                        estimatedCostUsd = 0.35,
                    ),
                ),
            ),
        )

        val resolvedModern = resolveTodayUsage(modernSummary, nowMs = 1_796_716_800_000L)
        assertEquals("2026-12-08", resolvedModern.date)
        assertEquals(135_000L, resolvedModern.totals.totalTokens)
        assertEquals(100_000L, resolvedModern.yesterdayTotals?.totalTokens)
        assertEquals(2, resolvedModern.activeSessions)
        assertEquals(1, resolvedModern.hourly.size)

        // Legacy Hub without `today` field on a 14-day query matches today's entry in `daily`
        val fallbackNowMs = 1_796_716_800_000L
        val localToday = formatLocalDateString(fallbackNowMs)
        val legacyMultiDay = UsageSummaryResult(
            days = 14,
            generatedAt = fallbackNowMs,
            totals = UsageTotals(totalTokens = 500_000L, requests = 20),
            daily = listOf(
                DailyUsageEntry(
                    date = localToday,
                    inputTokens = 12_000L,
                    outputTokens = 3_000L,
                    cacheReadTokens = 45_000L,
                    cacheWriteTokens = 0L,
                    totalTokens = 60_000L,
                    requests = 4,
                    estimatedCostUsd = 0.14,
                ),
            ),
        )
        val resolvedLegacyMulti = resolveTodayUsage(legacyMultiDay, nowMs = fallbackNowMs)
        assertEquals(localToday, resolvedLegacyMulti.date)
        assertEquals(60_000L, resolvedLegacyMulti.totals.totalTokens)
        assertEquals(4, resolvedLegacyMulti.totals.requests)

        // Legacy Hub without `today` field on a 1-day query uses top-level totals/byEngine/byModel directly
        val legacyOneDay = UsageSummaryResult(
            days = 1,
            generatedAt = fallbackNowMs,
            totals = UsageTotals(totalTokens = 42_000L, requests = 3, estimatedCostUsd = 0.09),
            byEngine = listOf(
                EngineUsageEntry(
                    engineId = "codex",
                    supported = true,
                    inputTokens = 10_000L,
                    outputTokens = 2_000L,
                    cacheReadTokens = 30_000L,
                    cacheWriteTokens = 0L,
                    totalTokens = 42_000L,
                    requests = 3,
                    estimatedCostUsd = 0.09,
                ),
            ),
        )
        val resolvedLegacyOneDay = resolveTodayUsage(legacyOneDay, nowMs = fallbackNowMs)
        assertEquals(42_000L, resolvedLegacyOneDay.totals.totalTokens)
        assertEquals(1, resolvedLegacyOneDay.byEngine.size)
        assertEquals("codex", resolvedLegacyOneDay.byEngine.first().engineId)
    }

    @Test
    fun `formatting helpers cover range labels, hourly labels and yesterday delta comparisons`() {
        assertEquals("今日", formatUsageRangeLabel(1))
        assertEquals("近 7 天", formatUsageRangeLabel(7))
        assertEquals("近 14 天", formatUsageRangeLabel(14))
        assertEquals("09:00", formatHourLabel(9))
        assertEquals("14:00-15:00", formatHourRangeLabel(14))
        assertEquals("23:00-00:00", formatHourRangeLabel(23))

        assertNull(formatDeltaComparisonLabel(0L, null))
        assertNull(formatDeltaComparisonLabel(0L, UsageTotals(totalTokens = 0L)))
        assertEquals("昨日无消耗", formatDeltaComparisonLabel(50_000L, UsageTotals(totalTokens = 0L)))
        assertEquals("昨日 200k", formatDeltaComparisonLabel(0L, UsageTotals(totalTokens = 200_000L)))
        assertEquals("较昨日 +26%", formatDeltaComparisonLabel(315_000L, UsageTotals(totalTokens = 250_000L)))
        assertEquals("较昨日 -20%", formatDeltaComparisonLabel(200_000L, UsageTotals(totalTokens = 250_000L)))
        assertEquals("与昨日持平", formatDeltaComparisonLabel(250_000L, UsageTotals(totalTokens = 250_000L)))
    }

    @Test
    fun `ConsoleStore refreshes today dimension (days=1) and forwards forceRefresh flag`() = runTest {
        val transport = FakeHubTransport()
        val storeScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            store.refreshUsageDashboard(days = 1)
            runCurrent()

            assertEquals(1, store.state.value.usageSelectedDays)
            assertEquals(1, transport.lastUsageSummaryDays)
            assertEquals(false, transport.lastUsageSummaryForceRefresh)
            assertEquals(315_000L, store.state.value.usageSummary?.today?.totals?.totalTokens)
            assertEquals(2, store.state.value.usageSummary?.today?.hourly?.size)

            store.refreshUsageDashboard(days = 1, forceRefresh = true)
            runCurrent()

            assertTrue(transport.lastUsageSummaryForceRefresh)
            assertTrue(transport.lastUsageQuotaForceRefresh)
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `UsageDashboardSheet renders Today Spotlight in multi-day mode and switches to Today Hourly Detail on click`() = runComposeUiTest {
        val todayTotals = UsageTotals(
            inputTokens = 40_000L,
            outputTokens = 10_000L,
            cacheReadTokens = 250_000L,
            cacheWriteTokens = 15_000L,
            totalTokens = 315_000L,
            requests = 12,
            estimatedCostUsd = 0.62,
        )
        val todaySummary = TodayUsageSummary(
            date = "2026-12-08",
            totals = todayTotals,
            yesterdayTotals = UsageTotals(totalTokens = 250_000L, requests = 10, estimatedCostUsd = 0.48),
            activeSessions = 3,
            byEngine = listOf(
                EngineUsageEntry(
                    engineId = "claude",
                    supported = true,
                    inputTokens = 40_000L,
                    outputTokens = 10_000L,
                    cacheReadTokens = 250_000L,
                    cacheWriteTokens = 15_000L,
                    totalTokens = 315_000L,
                    requests = 12,
                    estimatedCostUsd = 0.62,
                ),
            ),
            byModel = listOf(
                ModelUsageEntry(
                    model = "claude-opus-4-6",
                    engineId = "claude",
                    inputTokens = 40_000L,
                    outputTokens = 10_000L,
                    cacheReadTokens = 250_000L,
                    cacheWriteTokens = 15_000L,
                    totalTokens = 315_000L,
                    requests = 12,
                    estimatedCostUsd = 0.62,
                ),
            ),
            hourly = listOf(
                HourlyUsageEntry(
                    hour = 10,
                    inputTokens = 15_000L,
                    outputTokens = 4_000L,
                    cacheReadTokens = 90_000L,
                    cacheWriteTokens = 6_000L,
                    totalTokens = 115_000L,
                    requests = 5,
                    estimatedCostUsd = 0.22,
                ),
                HourlyUsageEntry(
                    hour = 14,
                    inputTokens = 25_000L,
                    outputTokens = 6_000L,
                    cacheReadTokens = 160_000L,
                    cacheWriteTokens = 9_000L,
                    totalTokens = 200_000L,
                    requests = 7,
                    estimatedCostUsd = 0.40,
                ),
            ),
        )
        val summary14 = UsageSummaryResult(
            days = 14,
            generatedAt = 1_796_716_800_000L,
            todayDate = "2026-12-08",
            totals = UsageTotals(
                inputTokens = 120_000L,
                outputTokens = 30_000L,
                cacheReadTokens = 850_000L,
                cacheWriteTokens = 40_000L,
                totalTokens = 1_040_000L,
                requests = 42,
                estimatedCostUsd = 1.86,
            ),
            today = todaySummary,
            daily = listOf(
                DailyUsageEntry(
                    date = "2026-12-07",
                    inputTokens = 80_000L,
                    outputTokens = 20_000L,
                    cacheReadTokens = 600_000L,
                    cacheWriteTokens = 25_000L,
                    totalTokens = 725_000L,
                    requests = 30,
                    estimatedCostUsd = 1.24,
                ),
                DailyUsageEntry(
                    date = "2026-12-08",
                    inputTokens = 40_000L,
                    outputTokens = 10_000L,
                    cacheReadTokens = 250_000L,
                    cacheWriteTokens = 15_000L,
                    totalTokens = 315_000L,
                    requests = 12,
                    estimatedCostUsd = 0.62,
                ),
            ),
            byEngine = todaySummary.byEngine,
            byModel = todaySummary.byModel,
        )

        var uiState by mutableStateOf(
            ConsoleUiState(
                usageSelectedDays = 14,
                usageSummary = summary14,
                proxyUsage = ProxyUsageResult(
                    endpoint = "http://127.0.0.1:8317",
                    reachable = true,
                    exposedModels = 4,
                    managementEnabled = true,
                    totalRequests = 50,
                    successCount = 48,
                    failureCount = 2,
                    totalTokens = 1_200_000L,
                    todayRequests = 12,
                    todayTokens = 315_000L,
                ),
            ),
        )
        val selectedDaysLog = mutableListOf<Int>()
        var refreshCount = 0

        setContent {
            MaterialTheme {
                UsageDashboardSheet(
                    state = uiState,
                    onSelectDays = { d ->
                        selectedDaysLog.add(d)
                        uiState = uiState.copy(
                            usageSelectedDays = d,
                            usageSummary = summary14.copy(
                                days = d,
                                totals = if (d <= 1) todayTotals else summary14.totals,
                            ),
                        )
                    },
                    onRefresh = { refreshCount++ },
                )
            }
        }

        // All 4 range pills exist including "今日"
        onNodeWithTag("usage_range_pill_1").assertIsDisplayed()
        onNodeWithTag("usage_range_pill_7").assertIsDisplayed()
        onNodeWithTag("usage_range_pill_14").assertIsDisplayed()
        onNodeWithTag("usage_range_pill_30").assertIsDisplayed()

        // Multi-day view shows Today Spotlight card with today's tokens & yesterday delta
        onNodeWithTag("usage_today_spotlight_card").assertIsDisplayed()
        onNodeWithText("315k Token").assertIsDisplayed()
        onNodeWithText("较昨日 +26%").assertIsDisplayed()

        // Clicking Today Spotlight drills into the Today view (days = 1)
        onNodeWithTag("usage_today_spotlight_card").performClick()
        waitForIdle()

        assertEquals(listOf(1), selectedDaysLog)
        onNodeWithTag("usage_today_detail_header").assertIsDisplayed()
        onNodeWithTag("usage_today_hourly_card").assertIsDisplayed()
        onNodeWithText("今日分时段分布").assertIsDisplayed()
        onNodeWithText("峰值 14:00 · 200k").assertIsDisplayed()
        onNodeWithText("14:00-15:00").assertIsDisplayed()

        // Refresh button invokes onRefresh callback
        onNodeWithTag("usage_refresh_btn").performClick()
        waitForIdle()
        assertEquals(1, refreshCount)
    }

    @Test
    fun `UsageDashboardSheet today view shows helpful empty state with one-click fallback to 7 days`() = runComposeUiTest {
        val emptyToday = TodayUsageSummary(
            date = "2026-12-08",
            totals = UsageTotals(estimatedCostUsd = 0.0),
            yesterdayTotals = UsageTotals(totalTokens = 180_000L, requests = 6, estimatedCostUsd = 0.32),
            activeSessions = 0,
            byEngine = emptyList(),
            byModel = emptyList(),
            hourly = emptyList(),
        )
        val summary1 = UsageSummaryResult(
            days = 1,
            generatedAt = 1_796_716_800_000L,
            todayDate = "2026-12-08",
            totals = UsageTotals(estimatedCostUsd = 0.0),
            today = emptyToday,
            daily = emptyList(),
            byEngine = emptyList(),
            byModel = emptyList(),
        )
        val selectedDaysLog = mutableListOf<Int>()

        setContent {
            MaterialTheme {
                UsageDashboardSheet(
                    state = ConsoleUiState(
                        usageSelectedDays = 1,
                        usageSummary = summary1,
                    ),
                    onSelectDays = { d -> selectedDaysLog.add(d) },
                    onRefresh = {},
                )
            }
        }

        onNodeWithTag("usage_today_detail_header").assertIsDisplayed()
        onNodeWithTag("usage_today_hourly_card").assertIsDisplayed()
        onNodeWithTag("usage_today_empty_switch_week").assertIsDisplayed()
        onNodeWithTag("usage_today_empty_switch_week").performClick()
        waitForIdle()

        assertEquals(listOf(7), selectedDaysLog)
    }
}
