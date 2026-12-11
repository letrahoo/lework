package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.lework.protocol.DailyUsageEntry
import dev.lework.protocol.HourlyUsageEntry
import dev.lework.protocol.TodayUsageSummary
import dev.lework.protocol.UsageSummaryResult
import dev.lework.protocol.UsageTotals
import dev.lework.store.ConsoleUiState
import dev.lework.ui.UsageDashboardSheet
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class UsageHourlyLabelLayoutTest {

    private fun SemanticsNodeInteraction.assertSingleLineNoOverflow(label: String) {
        performScrollTo()
        assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        val action = fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action
        assertTrue(action != null && action(layouts) && layouts.isNotEmpty(), "Expected text layout result for '$label'")
        val result = layouts.first()
        assertEquals(1, result.lineCount, "Expected '$label' to stay on a single line, got ${result.lineCount} lines")
        val lineRight = result.getLineRight(0)
        assertTrue(
            lineRight <= result.size.width + 1f,
            "Expected '$label' text width ($lineRight) to fit within layout width (${result.size.width}); " +
                "didOverflowWidth=${result.didOverflowWidth}, didOverflowHeight=${result.didOverflowHeight}, " +
                "mpWidth=${result.multiParagraph.width}, mpHeight=${result.multiParagraph.height}, size=${result.size}",
        )
        assertFalse(
            result.didOverflowHeight,
            "Expected '$label' not to overflow height: mpHeight=${result.multiParagraph.height}, size=${result.size}",
        )
    }

    @Test
    fun `TodayHourlyUsageCard keeps HH_00-HH_00 labels on one line without overflow`() = runComposeUiTest {
        val hourly = listOf(
            HourlyUsageEntry(hour = 11, inputTokens = 10_000_000L, outputTokens = 9_800_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 19_800_000L, requests = 93, estimatedCostUsd = 8.66),
            HourlyUsageEntry(hour = 16, inputTokens = 8_000_000L, outputTokens = 6_300_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 14_300_000L, requests = 60, estimatedCostUsd = 4.11),
            HourlyUsageEntry(hour = 17, inputTokens = 50_000_000L, outputTokens = 30_100_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 80_100_000L, requests = 454, estimatedCostUsd = 26.87),
        )
        val totals = UsageTotals(
            inputTokens = 68_000_000L,
            outputTokens = 46_200_000L,
            totalTokens = 114_200_000L,
            requests = 607,
            estimatedCostUsd = 39.64,
        )
        val summary = UsageSummaryResult(
            days = 1,
            generatedAt = 1_796_982_768_000L,
            todayDate = "2026-12-11",
            totals = totals,
            today = TodayUsageSummary(
                date = "2026-12-11",
                totals = totals,
                activeSessions = 5,
                byEngine = emptyList(),
                byModel = emptyList(),
                hourly = hourly,
            ),
            daily = emptyList(),
            byEngine = emptyList(),
            byModel = emptyList(),
        )

        setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                MaterialTheme {
                    Box(modifier = Modifier.width(520.dp)) {
                        UsageDashboardSheet(
                            state = ConsoleUiState(
                                usageSelectedDays = 1,
                                usageSummary = summary,
                            ),
                            onSelectDays = {},
                            onRefresh = {},
                        )
                    }
                }
            }
        }

        onNodeWithText("17:00-18:00").assertSingleLineNoOverflow("17:00-18:00")
        onNodeWithText("16:00-17:00").assertSingleLineNoOverflow("16:00-17:00")
        onNodeWithText("11:00-12:00").assertSingleLineNoOverflow("11:00-12:00")

        val b17 = onNodeWithText("17:00-18:00").fetchSemanticsNode().boundsInRoot
        val b16 = onNodeWithText("16:00-17:00").fetchSemanticsNode().boundsInRoot
        val b11 = onNodeWithText("11:00-12:00").fetchSemanticsNode().boundsInRoot
        assertEquals(b17.width, b16.width, 1f, "Expected hourly range labels to share aligned column width")
        assertEquals(b17.width, b11.width, 1f, "Expected hourly range labels to share aligned column width")
    }

    @Test
    fun `DailyUsageBarsCard keeps date labels on one line without overflow`() = runComposeUiTest {
        val daily = listOf(
            DailyUsageEntry(date = "2026-12-09", inputTokens = 1_000_000L, outputTokens = 500_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 1_500_000L, requests = 20, estimatedCostUsd = 1.25),
            DailyUsageEntry(date = "2026-12-10", inputTokens = 2_000_000L, outputTokens = 1_000_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 3_000_000L, requests = 40, estimatedCostUsd = 2.50),
            DailyUsageEntry(date = "2026-12-11", inputTokens = 4_000_000L, outputTokens = 2_000_000L, cacheReadTokens = 0L, cacheWriteTokens = 0L, totalTokens = 6_000_000L, requests = 80, estimatedCostUsd = 5.00),
        )
        val totals = UsageTotals(
            inputTokens = 7_000_000L,
            outputTokens = 3_500_000L,
            totalTokens = 10_500_000L,
            requests = 140,
            estimatedCostUsd = 8.75,
        )
        val summary = UsageSummaryResult(
            days = 7,
            generatedAt = 1_796_982_768_000L,
            todayDate = "2026-12-11",
            totals = totals,
            daily = daily,
            byEngine = emptyList(),
            byModel = emptyList(),
        )

        setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.3f),
            ) {
                MaterialTheme {
                    Box(modifier = Modifier.width(420.dp)) {
                        UsageDashboardSheet(
                            state = ConsoleUiState(
                                usageSelectedDays = 7,
                                usageSummary = summary,
                            ),
                            onSelectDays = {},
                            onRefresh = {},
                        )
                    }
                }
            }
        }

        onNodeWithText("12-10").assertSingleLineNoOverflow("12-10")
        onNodeWithText("12-09").assertSingleLineNoOverflow("12-09")
    }
}
