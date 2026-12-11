package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.epochMillis
import dev.lework.platform.localDateTimeParts
import dev.lework.protocol.*
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostUsageBreakdownItem
import dev.lework.store.resolveUsageDashboardView
import kotlin.math.roundToInt

private const val HOURS_PER_DAY = 24
private val USAGE_RANGE_PRESETS = listOf(1, 7, 14, 30)

internal data class ResolvedTodayUsage(
    val date: String,
    val totals: UsageTotals,
    val yesterdayTotals: UsageTotals? = null,
    val activeSessions: Int? = null,
    val byEngine: List<EngineUsageEntry> = emptyList(),
    val byModel: List<ModelUsageEntry> = emptyList(),
    val hourly: List<HourlyUsageEntry> = emptyList(),
)

internal fun formatLocalDateString(epochMs: Long): String {
    val parts = localDateTimeParts(epochMs)
    val y = parts.year.toString().padStart(4, '0')
    val m = parts.month.toString().padStart(2, '0')
    val d = parts.day.toString().padStart(2, '0')
    return "$y-$m-$d"
}

internal fun formatUsageRangeLabel(days: Int): String =
    if (days <= 1) "今日" else "近 $days 天"

internal fun formatHourLabel(hour: Int): String =
    "${hour.coerceIn(0, 23).toString().padStart(2, '0')}:00"

internal fun formatHourRangeLabel(hour: Int): String {
    val start = hour.coerceIn(0, 23)
    val end = (start + 1) % HOURS_PER_DAY
    return "${start.toString().padStart(2, '0')}:00-${end.toString().padStart(2, '0')}:00"
}

internal fun formatDeltaComparisonLabel(
    todayTokens: Long,
    yesterdayTotals: UsageTotals?,
): String? {
    val yesterdayTokens = yesterdayTotals?.totalTokens ?: return null
    if (yesterdayTokens <= 0L && todayTokens <= 0L) return null
    if (yesterdayTokens <= 0L) return "昨日无消耗"
    if (todayTokens <= 0L) return "昨日 ${formatTokenCompact(yesterdayTokens)}"
    val pct = (((todayTokens - yesterdayTokens).toDouble() / yesterdayTokens.toDouble()) * 100.0).roundToInt()
    return when {
        pct > 0 -> "较昨日 +$pct%"
        pct < 0 -> "较昨日 $pct%"
        else -> "与昨日持平"
    }
}

internal fun resolveTodayUsage(
    summary: UsageSummaryResult,
    nowMs: Long = epochMillis(),
): ResolvedTodayUsage {
    summary.today?.let { t ->
        return ResolvedTodayUsage(
            date = t.date,
            totals = t.totals,
            yesterdayTotals = t.yesterdayTotals,
            activeSessions = t.activeSessions,
            byEngine = t.byEngine,
            byModel = t.byModel,
            hourly = t.hourly,
        )
    }

    val resolvedDate = summary.todayDate?.takeIf { it.isNotBlank() } ?: formatLocalDateString(nowMs)
    if (summary.days <= 1) {
        return ResolvedTodayUsage(
            date = resolvedDate,
            totals = summary.totals,
            byEngine = summary.byEngine,
            byModel = summary.byModel,
        )
    }

    val todayEntry = summary.daily.lastOrNull { it.date == resolvedDate }
    val todayTotals = if (todayEntry != null) {
        UsageTotals(
            inputTokens = todayEntry.inputTokens,
            outputTokens = todayEntry.outputTokens,
            cacheReadTokens = todayEntry.cacheReadTokens,
            cacheWriteTokens = todayEntry.cacheWriteTokens,
            totalTokens = todayEntry.totalTokens,
            requests = todayEntry.requests,
            estimatedCostUsd = todayEntry.estimatedCostUsd,
        )
    } else {
        UsageTotals(estimatedCostUsd = 0.0)
    }

    val yesterdayDate = formatLocalDateString(nowMs - 86_400_000L)
    val yesterdayEntry = summary.daily.lastOrNull { it.date == yesterdayDate }
    val yesterdayTotals = yesterdayEntry?.let { y ->
        UsageTotals(
            inputTokens = y.inputTokens,
            outputTokens = y.outputTokens,
            cacheReadTokens = y.cacheReadTokens,
            cacheWriteTokens = y.cacheWriteTokens,
            totalTokens = y.totalTokens,
            requests = y.requests,
            estimatedCostUsd = y.estimatedCostUsd,
        )
    }

    return ResolvedTodayUsage(
        date = resolvedDate,
        totals = todayTotals,
        yesterdayTotals = yesterdayTotals,
    )
}

/**
 * Sleek Claude-CLI-inspired status strip shown above the composer when viewing an active session.
 * Surfaces context window occupancy %, cache hit %, and cumulative session cost at a glance.
 */
@Composable
internal fun SessionContextStatusStrip(
    sessionUsage: SessionUsageResult?,
    fallbackInputTokens: Int,
    fallbackOutputTokens: Int,
    onClick: () -> Unit,
) {
    val hasRichUsage = sessionUsage != null && (sessionUsage.supported || sessionUsage.totals.requests > 0)
    val fallbackTotal = fallbackInputTokens.toLong() + fallbackOutputTokens.toLong()
    if (!hasRichUsage && fallbackTotal <= 0L) return

    val pct = sessionUsage?.contextPercent?.coerceIn(0.0, 100.0) ?: 0.0
    val barColor = when {
        pct >= 88.0 -> Everforest.Red
        pct >= 70.0 -> Everforest.BoldGold
        else -> Everforest.Green
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .testTag("session_context_strip"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                if (sessionUsage != null && sessionUsage.supported && sessionUsage.contextWindow > 0) {
                    // Mini context window progress bar
                    Box(
                        modifier = Modifier
                            .width(42.dp)
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Everforest.Bg3),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth((pct.toFloat() / 100f).coerceIn(0.03f, 1f))
                                .clip(RoundedCornerShape(999.dp))
                                .background(barColor),
                        )
                    }
                    Text(
                        text = buildString {
                            append("上下文 ${formatOneDecimal(pct)}%")
                            append(" (${formatTokenCompact(sessionUsage.contextTokens)}/${formatTokenCompact(sessionUsage.contextWindow)})")
                            sessionUsage.cacheHitPercent?.takeIf { it > 0.5 }?.let { ch ->
                                append(" · 缓存 ${ch.roundToInt()}%")
                            }
                            sessionUsage.totals.estimatedCostUsd?.takeIf { it > 0.0005 }?.let { cost ->
                                append(" · ${formatUsd(cost)}")
                            }
                        },
                        fontSize = 11.sp,
                        color = if (pct >= 85.0) barColor else Everforest.Grey2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else if (sessionUsage != null && !sessionUsage.supported) {
                    Icon(
                        imageVector = Icons.Rounded.QueryStats,
                        contentDescription = null,
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "已对话 ${sessionUsage.totals.requests} 轮 · 查看用量与额度",
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.QueryStats,
                        contentDescription = null,
                        tint = Everforest.Green,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "本会话累计 ${formatTokenCompact(fallbackTotal)} Token · 查看详情",
                        fontSize = 11.sp,
                        color = Everforest.Grey2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = "展开用量看板",
                tint = Everforest.Grey0,
                modifier = Modifier.size(15.dp),
            )
        }
    }
}

@Composable
internal fun UsageDashboardSheet(
    state: ConsoleUiState,
    onSelectDays: (Int) -> Unit,
    onRefresh: () -> Unit,
    onSelectHostScope: (String?) -> Unit = {},
) {
    val nowMs = remember(state.usageSummary, state.usageQuota, state.usageByHost) { epochMillis() }
    val view = remember(
        state.usageByHost,
        state.usageHostScopeId,
        state.usageSelectedDays,
        state.connectedHosts,
        state.pairedHosts,
        state.hub,
        state.effectiveActiveHostId,
        state.usageSummary,
        state.usageQuota,
        state.proxyUsage,
        state.activeSessionUsage,
        nowMs,
    ) {
        resolveUsageDashboardView(state, nowMs)
    }
    val summary = view.summary
    val sessionUsage = state.activeSessionUsage

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 420.dp, max = 640.dp)
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Header + Refresh
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "用量与额度",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                Text(
                    text = view.scopeHeaderSubtitle,
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("usage_scope_subtitle"),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (state.usageLoading) {
                    CircularProgressIndicator(
                        color = Everforest.Green,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("usage_refresh_btn"),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新用量",
                        tint = Everforest.Grey2,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }

        // Compact host scope bar (shown ONLY when 2+ hosts are connected) + Day range pills
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (view.isMultiHostMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .testTag("usage_host_scope_row"),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(modifier = Modifier.testTag("usage_host_pill_all")) {
                        SidebarFilterPill(
                            label = "全部主机 (${view.totalHostCount})",
                            selected = view.effectiveScopeHostId == null,
                            onClick = { onSelectHostScope(null) },
                        )
                    }
                    for (host in view.hostOptions) {
                        val pillLabel = if (host.isOnline) host.displayName else "${host.displayName} · 离线"
                        Box(modifier = Modifier.testTag("usage_host_pill_${host.hubId}")) {
                            SidebarFilterPill(
                                label = pillLabel,
                                selected = view.effectiveScopeHostId == host.hubId,
                                onClick = { onSelectHostScope(host.hubId) },
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (d in USAGE_RANGE_PRESETS) {
                    Box(modifier = Modifier.testTag("usage_range_pill_$d")) {
                        SidebarFilterPill(
                            label = formatUsageRangeLabel(d),
                            selected = state.usageSelectedDays == d,
                            onClick = { onSelectDays(d) },
                        )
                    }
                }
            }
        }

        val resolvedToday = remember(summary, nowMs) {
            summary?.let { resolveTodayUsage(it, nowMs) }
        }
        val isTodayView = state.usageSelectedDays <= 1

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Active Session Context Card (hidden when inspecting another host's single-host view)
            if (view.showActiveSessionContext && sessionUsage != null) {
                SessionContextCard(
                    u = sessionUsage,
                    hostLabel = view.activeSessionHostLabel,
                )
            }

            if (view.selectedHostOfflineNote != null && summary == null && !state.usageLoading) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = view.selectedHostOfflineNote,
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            } else if (isTodayView) {
                // Today-focused primary view: full today KPIs, hourly distribution, host/engine/model breakdown
                if (summary != null && resolvedToday != null) {
                    val deltaLabel = formatDeltaComparisonLabel(
                        todayTokens = resolvedToday.totals.totalTokens,
                        yesterdayTotals = resolvedToday.yesterdayTotals,
                    )
                    SectionHeaderRow(
                        title = "今日 Token 消耗",
                        trailing = buildString {
                            append(resolvedToday.date)
                            if (deltaLabel != null) append(" · $deltaLabel")
                        },
                        modifier = Modifier.testTag("usage_today_detail_header"),
                    )
                    SummaryKpiGrid(
                        totals = resolvedToday.totals,
                        isToday = true,
                        yesterdayTotals = resolvedToday.yesterdayTotals,
                        activeSessions = resolvedToday.activeSessions,
                    )
                    TodayHourlyUsageCard(
                        hourly = resolvedToday.hourly,
                        hasAnyTodayActivity = resolvedToday.totals.totalTokens > 0L || resolvedToday.totals.requests > 0,
                        onSwitchToWeek = { onSelectDays(7) },
                    )
                    if (view.todayHostBreakdown.isNotEmpty()) {
                        HostBreakdownCard(
                            hosts = view.todayHostBreakdown,
                            title = "今日按主机分布",
                            onSelectHost = { onSelectHostScope(it) },
                        )
                    }
                    val todayEngines = if (resolvedToday.byEngine.isNotEmpty()) {
                        resolvedToday.byEngine
                    } else if (summary.days <= 1) {
                        summary.byEngine
                    } else {
                        emptyList()
                    }
                    if (todayEngines.isNotEmpty()) {
                        EngineBreakdownCard(
                            engines = todayEngines,
                            title = "今日按引擎汇总",
                        )
                    }
                    val todayModels = if (resolvedToday.byModel.isNotEmpty()) {
                        resolvedToday.byModel
                    } else if (summary.days <= 1) {
                        summary.byModel
                    } else {
                        emptyList()
                    }
                    if (todayModels.isNotEmpty()) {
                        ModelRankingCard(
                            models = todayModels.take(8),
                            title = "今日模型排行",
                        )
                    }
                } else if (!state.usageLoading) {
                    Text(
                        text = "正在等待主机日志汇总数据…",
                        fontSize = 12.5.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }

                // Subscription Quota Windows (5h / Weekly)
                if (view.quotaWindows.isNotEmpty()) {
                    SectionHeader("订阅窗口与重置倒计时")
                    for (scoped in view.quotaWindows) {
                        QuotaWindowCard(
                            window = scoped.window,
                            nowMs = nowMs,
                            hostLabel = scoped.hostLabel,
                        )
                    }
                }
            } else {
                // Multi-day overview: surface Today Spotlight at top so today's burn is visible in 0 clicks
                if (resolvedToday != null) {
                    TodaySpotlightCard(
                        today = resolvedToday,
                        onOpenTodayDetail = { onSelectDays(1) },
                    )
                }

                // 2. Subscription Quota Windows (5h / Weekly)
                if (view.quotaWindows.isNotEmpty()) {
                    SectionHeader("订阅窗口与重置倒计时")
                    for (scoped in view.quotaWindows) {
                        QuotaWindowCard(
                            window = scoped.window,
                            nowMs = nowMs,
                            hostLabel = scoped.hostLabel,
                        )
                    }
                }

                // 3. Summary KPIs + Daily Bars + Host/Engine/Model Breakdown
                if (summary != null && summary.days > 1) {
                    val activeDaysCount = summary.daily.count { it.totalTokens > 0L || it.requests > 0 }
                    val avgPerActiveDay = if (activeDaysCount > 1 && summary.totals.totalTokens > 0L) {
                        summary.totals.totalTokens / activeDaysCount.toLong()
                    } else {
                        null
                    }
                    SectionHeaderRow(
                        title = if (view.isMultiHostMode && view.effectiveScopeHostId == null) {
                            "近 ${summary.days} 天全部主机合计"
                        } else {
                            "近 ${summary.days} 天全局消耗"
                        },
                        trailing = avgPerActiveDay?.let { "活跃日均 ${formatTokenCompact(it)} Token" },
                    )
                    SummaryKpiGrid(totals = summary.totals)

                    val recentDays = summary.daily.filter { it.totalTokens > 0 || it.requests > 0 }.takeLast(10)
                    if (recentDays.isNotEmpty()) {
                        DailyUsageBarsCard(
                            days = recentDays,
                            todayDate = resolvedToday?.date,
                            onClickToday = { onSelectDays(1) },
                        )
                    }

                    if (view.hostBreakdown.isNotEmpty()) {
                        HostBreakdownCard(
                            hosts = view.hostBreakdown,
                            title = "按主机分布",
                            onSelectHost = { onSelectHostScope(it) },
                        )
                    }

                    if (summary.byEngine.isNotEmpty()) {
                        EngineBreakdownCard(engines = summary.byEngine)
                    }

                    if (summary.byModel.isNotEmpty()) {
                        ModelRankingCard(models = summary.byModel.take(8))
                    }
                } else if (state.usageLoading) {
                    Text(
                        text = "正在加载近 ${state.usageSelectedDays} 天消耗统计…",
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    Text(
                        text = "正在等待主机日志汇总数据…",
                        fontSize = 12.5.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            }

            // 4. Local API Proxy
            if (view.proxies.isNotEmpty()) {
                SectionHeader("本机模型代理")
                for (item in view.proxies) {
                    ProxyStatsCard(proxy = item.proxy, hostLabel = item.hostLabel)
                }
            } else if (view.unavailableProxyHostCount > 0) {
                SectionHeader("本机模型代理")
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Bg2),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(Everforest.Grey0),
                        )
                        Text(
                            text = "已检查 ${view.unavailableProxyHostCount} 台在线主机，均未启动本机模型代理",
                            fontSize = 11.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(
        text = title,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = Everforest.BoldFg,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@Composable
private fun SectionHeaderRow(
    title: String,
    trailing: String? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.BoldFg,
        )
        if (!trailing.isNullOrBlank()) {
            Text(
                text = trailing,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.CommentGrey,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun TodaySpotlightCard(
    today: ResolvedTodayUsage,
    onOpenTodayDetail: () -> Unit,
) {
    val totals = today.totals
    val hasActivity = totals.totalTokens > 0L || totals.requests > 0
    val promptSide = totals.inputTokens + totals.cacheReadTokens + totals.cacheWriteTokens
    val cachePct = if (promptSide > 0L) {
        ((totals.cacheReadTokens.toDouble() / promptSide.toDouble()) * 100.0).roundToInt()
    } else {
        0
    }
    val deltaLabel = formatDeltaComparisonLabel(totals.totalTokens, today.yesterdayTotals)
    val activeEngines = today.byEngine.filter { it.totalTokens > 0L || it.requests > 0 }
    val tokenEngines = activeEngines.filter { it.totalTokens > 0L }
    val engineTokenSum = tokenEngines.sumOf { it.totalTokens }.coerceAtLeast(1L)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Everforest.Bg2,
        border = BorderStroke(
            width = 1.dp,
            color = if (hasActivity) Everforest.Green.copy(alpha = 0.32f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onOpenTodayDetail() }
            .testTag("usage_today_spotlight_card"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (hasActivity) Everforest.Green else Everforest.Grey0),
                    )
                    Text(
                        text = "今日消耗",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldFg,
                    )
                    Text(
                        text = today.date.takeLast(5),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.CommentGrey,
                    )
                    today.activeSessions?.takeIf { it > 0 }?.let { sessions ->
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Everforest.Bg1,
                        ) {
                            Text(
                                text = "$sessions 个会话",
                                fontSize = 9.5.sp,
                                color = Everforest.Grey2,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "今日明细",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Green,
                    )
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = "查看今日明细",
                        tint = Everforest.Green,
                        modifier = Modifier.size(14.dp),
                    )
                }
            }

            if (hasActivity) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "${formatTokenCompact(totals.totalTokens)} Token",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.BoldFg,
                        )
                        totals.estimatedCostUsd?.takeIf { it > 0.0 }?.let { cost ->
                            Text(
                                text = "约 ${formatUsd(cost)}",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.BoldGold,
                                modifier = Modifier.padding(bottom = 1.dp),
                            )
                        }
                    }
                    if (deltaLabel != null) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = Everforest.Bg1,
                        ) {
                            Text(
                                text = deltaLabel,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.Grey2,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                Text(
                    text = "输入 ${formatTokenCompact(totals.inputTokens)} · 输出 ${formatTokenCompact(totals.outputTokens)} · 缓存命中 $cachePct% · ${totals.requests} 次请求",
                    fontSize = 11.sp,
                    color = Everforest.Grey2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                if (tokenEngines.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(5.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Everforest.Bg0),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (eng in tokenEngines) {
                            val share = (eng.totalTokens.toFloat() / engineTokenSum.toFloat()).coerceAtLeast(0.05f)
                            Box(
                                modifier = Modifier
                                    .weight(share)
                                    .fillMaxHeight()
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(engineAccentColor(eng.engineId).copy(alpha = 0.9f)),
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        for (eng in activeEngines) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(engineAccentColor(eng.engineId)),
                                )
                                Text(
                                    text = if (eng.totalTokens > 0L) {
                                        "${shortEngineLabel(eng.engineId)} ${formatTokenCompact(eng.totalTokens)}"
                                    } else {
                                        "${shortEngineLabel(eng.engineId)} ${eng.requests} 轮"
                                    },
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Everforest.CommentGrey,
                                )
                            }
                        }
                    }
                }
            } else {
                Text(
                    text = buildString {
                        append("今日暂无 Token 消耗记录")
                        val yTokens = today.yesterdayTotals?.totalTokens ?: 0L
                        if (yTokens > 0L) {
                            append(" · 昨日共消耗 ${formatTokenCompact(yTokens)} Token")
                        }
                    },
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
        }
    }
}

@Composable
private fun TodayHourlyUsageCard(
    hourly: List<HourlyUsageEntry>,
    hasAnyTodayActivity: Boolean,
    onSwitchToWeek: () -> Unit,
) {
    val byHour = remember(hourly) { hourly.associateBy { it.hour } }
    val activeHours = remember(hourly) {
        hourly.filter { it.totalTokens > 0L || it.requests > 0 }.sortedBy { it.hour }
    }
    val peakEntry = remember(activeHours) {
        activeHours.maxWithOrNull(
            compareBy<HourlyUsageEntry> { it.totalTokens }.thenBy { it.requests },
        )
    }
    val maxTokens = (peakEntry?.totalTokens ?: 1L).coerceAtLeast(1L)

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("usage_today_hourly_card"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "今日分时段分布",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                )
                if (peakEntry != null && peakEntry.totalTokens > 0L) {
                    Text(
                        text = "峰值 ${formatHourLabel(peakEntry.hour)} · ${formatTokenCompact(peakEntry.totalTokens)}",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.BoldGold,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }

            if (activeHours.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (hasAnyTodayActivity) {
                            "当前主机暂未提供今日分时段明细（升级 Hub 后自动展示）"
                        } else {
                            "今日暂未产生 Token 消耗，开始对话后将自动按时段统计"
                        },
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.weight(1f),
                    )
                    if (!hasAnyTodayActivity) {
                        Text(
                            text = "查看近 7 天",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Green,
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onSwitchToWeek() }
                                .padding(horizontal = 6.dp, vertical = 3.dp)
                                .testTag("usage_today_empty_switch_week"),
                        )
                    }
                }
            } else {
                // 24-hour compact vertical bar histogram (00..23)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    for (h in 0 until HOURS_PER_DAY) {
                        val entry = byHour[h]
                        val tokens = entry?.totalTokens ?: 0L
                        val hasData = tokens > 0L || (entry?.requests ?: 0) > 0
                        val isPeak = peakEntry != null && peakEntry.hour == h && tokens > 0L
                        val heightFraction = if (tokens > 0L) {
                            (tokens.toFloat() / maxTokens.toFloat()).coerceIn(0.12f, 1f)
                        } else if (hasData) {
                            0.12f
                        } else {
                            0.06f
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(heightFraction)
                                .clip(RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp, bottomStart = 1.dp, bottomEnd = 1.dp))
                                .background(
                                    when {
                                        isPeak -> Everforest.BoldGold
                                        hasData -> Everforest.Green.copy(alpha = 0.82f)
                                        else -> Everforest.Bg2
                                    },
                                ),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    for (tick in listOf("00:00", "06:00", "12:00", "18:00", "23:00")) {
                        Text(
                            text = tick,
                            fontSize = 9.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey0,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }

                HorizontalDivider(color = Everforest.Bg2, thickness = 0.5.dp)

                val recentActiveHours = activeHours.asReversed().take(6)
                for (entry in recentActiveHours) {
                    val isPeak = peakEntry != null && peakEntry.hour == entry.hour && entry.totalTokens > 0L
                    val ratio = (entry.totalTokens.toFloat() / maxTokens.toFloat()).coerceIn(0.04f, 1f)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = formatHourRangeLabel(entry.hour),
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (isPeak) Everforest.BoldGold else Everforest.CommentGrey,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.widthIn(min = 84.dp),
                        )
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(6.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Everforest.Bg2),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(ratio)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(if (isPeak) Everforest.BoldGold else Everforest.Green.copy(alpha = 0.85f)),
                            )
                        }
                        Text(
                            text = buildString {
                                append(formatTokenCompact(entry.totalTokens))
                                append(" · ${entry.requests}次")
                                entry.estimatedCostUsd?.takeIf { it >= 0.01 }?.let { c ->
                                    append(" · ${formatUsd(c)}")
                                }
                            },
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (isPeak) Everforest.BoldFg else Everforest.Grey2,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionContextCard(
    u: SessionUsageResult,
    hostLabel: String? = null,
) {
    val pct = u.contextPercent.coerceIn(0.0, 100.0)
    val accent = when {
        pct >= 88.0 -> Everforest.Red
        pct >= 70.0 -> Everforest.BoldGold
        else -> Everforest.Green
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Everforest.Bg2,
        border = BorderStroke(1.dp, Everforest.Bg3),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = "当前会话上下文",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldFg,
                    )
                    if (!hostLabel.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Everforest.Bg1,
                        ) {
                            Text(
                                text = hostLabel,
                                fontSize = 9.5.sp,
                                color = Everforest.Grey2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    u.model?.takeIf { it.isNotBlank() }?.let { m ->
                        Text(
                            text = "· $m",
                            fontSize = 11.sp,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (u.supported && u.contextWindow > 0) {
                    Text(
                        text = "${formatOneDecimal(pct)}%",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                    )
                }
            }

            if (u.supported && u.contextWindow > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(7.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Everforest.Bg0),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth((pct.toFloat() / 100f).coerceIn(0.02f, 1f))
                            .clip(RoundedCornerShape(999.dp))
                            .background(accent),
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "已占用 ${formatTokenCompact(u.contextTokens)} / 容量 ${formatTokenCompact(u.contextWindow)}",
                        fontSize = 11.sp,
                        color = Everforest.Grey2,
                    )
                    Text(
                        text = buildString {
                            u.cacheHitPercent?.let { append("缓存命中 ${it.roundToInt()}%") }
                            u.totals.estimatedCostUsd?.let { c ->
                                if (isNotEmpty()) append(" · ")
                                append("约 ${formatUsd(c)}")
                            }
                        },
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                    )
                }
                Text(
                    text = "累计 ${formatTokenCompact(u.totals.totalTokens)} Token (${u.totals.requests} 轮) · 最近一轮 ↑${formatTokenCompact(u.lastInputTokens)} ↓${formatTokenCompact(u.lastOutputTokens)}",
                    fontSize = 10.5.sp,
                    color = Everforest.CommentGrey,
                )
            } else {
                Text(
                    text = u.note ?: "已记录 ${u.totals.requests} 轮交互",
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
        }
    }
}

@Composable
private fun QuotaWindowCard(
    window: QuotaWindowInfo,
    nowMs: Long,
    hostLabel: String? = null,
) {
    val pct = window.usedPercent?.coerceIn(0.0, 100.0)
    val barColor = when {
        (pct ?: 0.0) >= 85.0 -> Everforest.Red
        (pct ?: 0.0) >= 65.0 -> Everforest.BoldGold
        else -> engineAccentColor(window.engineId)
    }

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    EngineGlyphIcon(engineId = window.engineId, size = 14.dp)
                    Text(
                        text = window.label,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!hostLabel.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Everforest.Bg2,
                        ) {
                            Text(
                                text = hostLabel,
                                fontSize = 9.5.sp,
                                color = Everforest.Green,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Bg2,
                    ) {
                        Text(
                            text = if (window.source == "reported") "官方额度" else "窗口统计",
                            fontSize = 9.5.sp,
                            color = Everforest.CommentGrey,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                Text(
                    text = formatResetCountdown(window.resetsAt, window.active, nowMs),
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }

            if (pct != null) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Everforest.Bg2),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth((pct.toFloat() / 100f).coerceIn(0.01f, 1f))
                            .clip(RoundedCornerShape(999.dp))
                            .background(barColor),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = buildString {
                        if (pct != null) {
                            append("已用 ${formatOneDecimal(pct)}%")
                            if (window.usedTokens > 0) append(" · ")
                        }
                        if (window.usedTokens > 0 || pct == null) {
                            append("${formatTokenCompact(window.usedTokens)} Token")
                        }
                        window.estimatedCostUsd?.takeIf { it > 0.001 }?.let { c ->
                            append(" (${formatUsd(c)})")
                        }
                    },
                    fontSize = 11.sp,
                    color = Everforest.Grey2,
                )
                val burn = window.burnRateTokensPerMin
                if (burn != null && burn > 1.0 && window.active) {
                    Text(
                        text = "速率 ${formatTokenCompact(burn.toLong())}/分",
                        fontSize = 10.5.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            }
        }
    }
}

@Composable
private fun SummaryKpiGrid(
    totals: UsageTotals,
    isToday: Boolean = false,
    yesterdayTotals: UsageTotals? = null,
    activeSessions: Int? = null,
) {
    val promptSide = totals.inputTokens + totals.cacheReadTokens + totals.cacheWriteTokens
    val cachePct = if (promptSide > 0) ((totals.cacheReadTokens.toDouble() / promptSide) * 100.0).roundToInt() else 0

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KpiTile(
                title = if (isToday) "今日 Token" else "累计 Token",
                value = formatTokenCompact(totals.totalTokens),
                sub = "输入 ${formatTokenCompact(totals.inputTokens)} · 输出 ${formatTokenCompact(totals.outputTokens)}",
                modifier = Modifier.weight(1f),
            )
            val costSub = if (isToday) {
                val yCost = yesterdayTotals?.estimatedCostUsd
                if (yCost != null && yCost >= 0.005) {
                    "昨日 ${formatUsd(yCost)}"
                } else {
                    "按公开 API 单价折算"
                }
            } else {
                "按公开 API 单价折算"
            }
            KpiTile(
                title = if (isToday) "今日预估账单" else "预估账单",
                value = formatUsd(totals.estimatedCostUsd),
                sub = costSub,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            KpiTile(
                title = "缓存命中",
                value = "$cachePct%",
                sub = "读取 ${formatTokenCompact(totals.cacheReadTokens)}",
                modifier = Modifier.weight(1f),
            )
            val reqSub = if (isToday && activeSessions != null && activeSessions > 0) {
                "$activeSessions 个活跃会话 · 写入 ${formatTokenCompact(totals.cacheWriteTokens)}"
            } else {
                "缓存写入 ${formatTokenCompact(totals.cacheWriteTokens)}"
            }
            KpiTile(
                title = "请求与交互",
                value = "${totals.requests}",
                sub = reqSub,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun KpiTile(
    title: String,
    value: String,
    sub: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(title, fontSize = 11.sp, color = Everforest.CommentGrey)
            Text(
                text = value,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.BoldFg,
                fontFamily = FontFamily.Monospace,
            )
            Text(sub, fontSize = 10.sp, color = Everforest.Grey1, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun DailyUsageBarsCard(
    days: List<DailyUsageEntry>,
    todayDate: String? = null,
    onClickToday: (() -> Unit)? = null,
) {
    val maxTokens = (days.maxOfOrNull { it.totalTokens } ?: 1L).coerceAtLeast(1L)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text("按日消耗趋势", fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
            for (d in days.asReversed()) {
                val isToday = !todayDate.isNullOrBlank() && d.date == todayDate
                val ratio = (d.totalTokens.toFloat() / maxTokens.toFloat()).coerceIn(0.03f, 1f)
                val rowModifier = if (isToday && onClickToday != null) {
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { onClickToday() }
                        .padding(vertical = 1.dp)
                        .testTag("usage_daily_today_row")
                } else {
                    Modifier.fillMaxWidth()
                }
                Row(
                    modifier = rowModifier,
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (isToday) "今日" else d.date.takeLast(5),
                        fontSize = 11.sp,
                        fontWeight = if (isToday) FontWeight.SemiBold else FontWeight.Normal,
                        fontFamily = if (isToday) FontFamily.Default else FontFamily.Monospace,
                        color = if (isToday) Everforest.BoldGold else Everforest.CommentGrey,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 48.dp),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(7.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Everforest.Bg2),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(ratio)
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (isToday) {
                                        Everforest.BoldGold.copy(alpha = 0.9f)
                                    } else {
                                        Everforest.Green.copy(alpha = 0.85f)
                                    },
                                ),
                        )
                    }
                    Text(
                        text = buildString {
                            append(formatTokenCompact(d.totalTokens))
                            d.estimatedCostUsd?.takeIf { it >= 0.01 }?.let { c ->
                                append(" · ${formatUsd(c)}")
                            }
                        },
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (isToday) Everforest.BoldFg else Everforest.Grey2,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

@Composable
private fun EngineBreakdownCard(
    engines: List<EngineUsageEntry>,
    title: String = "按引擎汇总",
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
            for (e in engines) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        EngineGlyphIcon(engineId = e.engineId, size = 15.dp)
                        Column {
                            Text(
                                text = shortEngineLabel(e.engineId),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Everforest.Fg,
                            )
                            if (!e.note.isNullOrBlank()) {
                                Text(
                                    text = e.note,
                                    fontSize = 10.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                        }
                    }
                    Text(
                        text = if (e.supported || e.totalTokens > 0) {
                            buildString {
                                append("${formatTokenCompact(e.totalTokens)} · ${e.requests} 次")
                                e.estimatedCostUsd?.takeIf { it >= 0.01 }?.let { append(" · ${formatUsd(it)}") }
                            }
                        } else {
                            "${e.requests} 轮交互"
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Grey2,
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelRankingCard(
    models: List<ModelUsageEntry>,
    title: String = "常用模型排行",
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
            for (m in models) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = m.model,
                            fontSize = 11.5.sp,
                            color = Everforest.Fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${shortEngineLabel(m.engineId)} · ${m.requests} 次请求",
                            fontSize = 10.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                    Text(
                        text = buildString {
                            append(formatTokenCompact(m.totalTokens))
                            m.estimatedCostUsd?.takeIf { it >= 0.01 }?.let { append(" · ${formatUsd(it)}") }
                        },
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Grey2,
                    )
                }
            }
        }
    }
}

@Composable
private fun HostBreakdownCard(
    hosts: List<HostUsageBreakdownItem>,
    title: String = "按主机分布",
    onSelectHost: (String) -> Unit,
) {
    val maxTokens = (hosts.maxOfOrNull { it.totalTokens } ?: 1L).coerceAtLeast(1L)
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("usage_host_breakdown_card"),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = Everforest.Fg)
                Text(
                    text = "点击查看单主机",
                    fontSize = 10.sp,
                    color = Everforest.CommentGrey,
                )
            }
            for (h in hosts) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onSelectHost(h.hubId) }
                        .padding(vertical = 3.dp, horizontal = 2.dp)
                        .testTag("usage_host_row_${h.hubId}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(if (h.isOnline) Everforest.Green else Everforest.Grey0),
                            )
                            Text(
                                text = h.displayName,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = if (h.isOnline || h.totalTokens > 0L) Everforest.Fg else Everforest.CommentGrey,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (!h.statusNote.isNullOrBlank()) {
                                Text(
                                    text = h.statusNote,
                                    fontSize = 10.sp,
                                    color = Everforest.CommentGrey,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = if (h.totalTokens > 0L || h.requests > 0) {
                                    buildString {
                                        append(formatTokenCompact(h.totalTokens))
                                        if (h.sharePercent >= 0.5) {
                                            append(" (${h.sharePercent.roundToInt()}%)")
                                        }
                                        h.estimatedCostUsd?.takeIf { it >= 0.01 }?.let { c ->
                                            append(" · ${formatUsd(c)}")
                                        }
                                    }
                                } else {
                                    "0 Token"
                                },
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (h.totalTokens > 0L) Everforest.Grey2 else Everforest.CommentGrey,
                            )
                            Icon(
                                imageVector = Icons.Rounded.ChevronRight,
                                contentDescription = "查看 ${h.displayName} 用量明细",
                                tint = Everforest.Grey0,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    if (h.totalTokens > 0L) {
                        val barRatio = (h.totalTokens.toFloat() / maxTokens.toFloat()).coerceIn(0.04f, 1f)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .background(Everforest.Bg2),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(barRatio)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Everforest.Green.copy(alpha = 0.85f)),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProxyStatsCard(
    proxy: ProxyUsageResult,
    hostLabel: String? = null,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (proxy.reachable) Everforest.Green else Everforest.Grey0),
                    )
                    Text(
                        text = buildString {
                            if (!hostLabel.isNullOrBlank()) {
                                append("$hostLabel · ")
                            }
                            append(if (proxy.reachable) "在线 (${proxy.exposedModels} 个模型)" else "未启动或未连接")
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = proxy.endpoint.removePrefix("http://").removePrefix("https://"),
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }

            if (proxy.managementEnabled && proxy.totalRequests != null) {
                if (proxy.todayRequests != null || proxy.todayTokens != null) {
                    Text(
                        text = "今日代理 ${proxy.todayRequests ?: 0} 次 · ${formatTokenCompact(proxy.todayTokens ?: 0)} Token",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Green,
                    )
                }
                Text(
                    text = "累计请求 ${proxy.totalRequests} 次 · 成功 ${proxy.successCount ?: 0} · 失败 ${proxy.failureCount ?: 0} · 代理总计 ${formatTokenCompact(proxy.totalTokens ?: 0)} Token",
                    fontSize = 11.sp,
                    color = Everforest.Grey2,
                )
                for (pm in proxy.byModel.take(5)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(pm.model, fontSize = 10.5.sp, color = Everforest.CommentGrey, maxLines = 1)
                        Text(
                            "${pm.requests} 次 · ${formatTokenCompact(pm.totalTokens)}",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Grey2,
                        )
                    }
                }
            } else if (!proxy.note.isNullOrBlank()) {
                Text(proxy.note, fontSize = 11.sp, color = Everforest.CommentGrey)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Compact Human-Friendly Formatting Helpers
// ---------------------------------------------------------------------------

internal fun formatTokenCompact(tokens: Long): String = when {
    tokens >= 1_000_000_000L -> "${formatOneDecimal(tokens / 1_000_000_000.0)}B"
    tokens >= 1_000_000L -> "${formatOneDecimal(tokens / 1_000_000.0)}M"
    tokens >= 1_000L -> "${formatOneDecimal(tokens / 1_000.0)}k"
    else -> tokens.toString()
}

internal fun formatOneDecimal(v: Double): String {
    val tenths = (v * 10.0).roundToInt()
    val whole = tenths / 10
    val frac = kotlin.math.abs(tenths % 10)
    return if (frac == 0) "$whole" else "$whole.$frac"
}

internal fun formatUsd(usd: Double?): String {
    if (usd == null) return "—"
    if (usd < 0.005) return "<$0.01"
    val cents = (usd * 100.0).roundToInt()
    val dollars = cents / 100
    val rem = (cents % 100).toString().padStart(2, '0')
    return "$$dollars.$rem"
}

private fun formatResetCountdown(resetsAt: Long?, active: Boolean, nowMs: Long): String {
    if (resetsAt == null || resetsAt <= nowMs) {
        return if (active) "即将重置" else "当前无活跃计费窗口"
    }
    val diffMin = ((resetsAt - nowMs) / 60_000L).coerceAtLeast(1L)
    val days = diffMin / (60 * 24)
    val hours = (diffMin % (60 * 24)) / 60
    val mins = diffMin % 60
    return when {
        days > 0 -> "${days}天 ${hours}小时后重置"
        hours > 0 -> "${hours}小时 ${mins}分后重置"
        else -> "${mins}分后重置"
    }
}
