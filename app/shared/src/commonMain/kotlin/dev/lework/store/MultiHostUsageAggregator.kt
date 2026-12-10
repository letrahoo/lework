package dev.lework.store

import dev.lework.platform.epochMillis
import dev.lework.platform.localDateTimeParts
import dev.lework.protocol.DailyUsageEntry
import dev.lework.protocol.EngineUsageEntry
import dev.lework.protocol.HourlyUsageEntry
import dev.lework.protocol.ModelUsageEntry
import dev.lework.protocol.ProxyUsageResult
import dev.lework.protocol.QuotaWindowInfo
import dev.lework.protocol.TodayUsageSummary
import dev.lework.protocol.UsageQuotaResult
import dev.lework.protocol.UsageSummaryResult
import dev.lework.protocol.UsageTotals
import kotlin.math.roundToLong

/**
 * Per-host usage telemetry snapshot fetched independently from each connected Lework Hub host.
 */
data class HostUsageSnapshot(
    val hubId: String,
    val hostDisplayName: String,
    val isOnline: Boolean = true,
    val summary: UsageSummaryResult? = null,
    val quota: UsageQuotaResult? = null,
    val proxy: ProxyUsageResult? = null,
    val fetchedDays: Int = 0,
    val error: String? = null,
)

/**
 * Selectable host option shown in the Usage Dashboard scope pill bar when multiple hosts are present.
 */
data class UsageHostOption(
    val hubId: String,
    val displayName: String,
    val isOnline: Boolean,
    val hasData: Boolean,
)

/**
 * Per-host contribution row displayed inside the "All Hosts" aggregated dashboard view.
 */
data class HostUsageBreakdownItem(
    val hubId: String,
    val displayName: String,
    val isOnline: Boolean,
    val totalTokens: Long,
    val requests: Int,
    val estimatedCostUsd: Double?,
    val sharePercent: Double,
    val statusNote: String? = null,
)

/**
 * Quota window paired with an optional source host badge (used in multi-host mode for official
 * account-level reported windows that cannot be blindly summed across hosts).
 */
data class ScopedQuotaWindow(
    val window: QuotaWindowInfo,
    val hostLabel: String? = null,
)

/**
 * Local model proxy telemetry paired with an optional source host badge in multi-host mode.
 */
data class ScopedProxyUsage(
    val hubId: String,
    val hostLabel: String?,
    val proxy: ProxyUsageResult,
)

/**
 * Pre-computed UI projection for the Usage Dashboard, cleanly decoupling multi-host aggregation
 * and single-host filtering from Compose rendering.
 */
data class ResolvedUsageDashboardView(
    /** `null` = aggregated across all hosts; non-null = focused on a single Hub host ID. */
    val effectiveScopeHostId: String?,
    val isMultiHostMode: Boolean,
    val hostOptions: List<UsageHostOption>,
    val onlineHostCount: Int,
    val totalHostCount: Int,
    val includedHostCount: Int,
    val scopeHeaderSubtitle: String,
    val summary: UsageSummaryResult?,
    val quotaWindows: List<ScopedQuotaWindow>,
    val proxies: List<ScopedProxyUsage>,
    val unavailableProxyHostCount: Int,
    val hostBreakdown: List<HostUsageBreakdownItem>,
    val todayHostBreakdown: List<HostUsageBreakdownItem>,
    val showActiveSessionContext: Boolean,
    val activeSessionHostLabel: String?,
    val selectedHostOfflineNote: String? = null,
)

internal fun resolveUsageDashboardView(
    state: ConsoleUiState,
    nowMs: Long = epochMillis(),
): ResolvedUsageDashboardView {
    val hostEntries = collectOrderedHostEntries(state)
    val isMultiHostMode = hostEntries.size > 1

    if (!isMultiHostMode) {
        val singleEntry = hostEntries.firstOrNull()
        val singleSnapshot = singleEntry?.snapshot
        val summary = singleSnapshot?.summary ?: state.usageSummary
        val quota = singleSnapshot?.quota ?: state.usageQuota
        val proxy = singleSnapshot?.proxy ?: state.proxyUsage
        val singleName = singleEntry?.displayName
            ?.takeIf { it.isNotBlank() }
            ?: state.activeHostDisplayName?.takeIf { it.isNotBlank() }
        val subtitle = if (!singleName.isNullOrBlank()) {
            "$singleName · 今日消耗 · 上下文容量 · 5小时/周窗口"
        } else {
            "今日消耗 · 上下文容量 · 5小时/周窗口 · 多引擎账单估算"
        }
        return ResolvedUsageDashboardView(
            effectiveScopeHostId = singleEntry?.hubId ?: state.effectiveActiveHostId,
            isMultiHostMode = false,
            hostOptions = emptyList(),
            onlineHostCount = if (singleEntry?.isOnline != false && (singleEntry != null || summary != null)) 1 else 0,
            totalHostCount = if (singleEntry != null || summary != null) 1 else 0,
            includedHostCount = if (summary != null) 1 else 0,
            scopeHeaderSubtitle = subtitle,
            summary = summary,
            quotaWindows = quota?.windows.orEmpty().map { ScopedQuotaWindow(window = it) },
            proxies = proxy?.let {
                listOf(
                    ScopedProxyUsage(
                        hubId = singleEntry?.hubId ?: state.effectiveActiveHostId.orEmpty(),
                        hostLabel = null,
                        proxy = it,
                    ),
                )
            }.orEmpty(),
            unavailableProxyHostCount = 0,
            hostBreakdown = emptyList(),
            todayHostBreakdown = emptyList(),
            showActiveSessionContext = state.activeSessionUsage != null,
            activeSessionHostLabel = null,
            selectedHostOfflineNote = if (singleEntry != null && !singleEntry.isOnline && summary == null) {
                "${singleEntry.displayName} 当前离线，恢复连接后自动同步用量"
            } else {
                null
            },
        )
    }

    val hostOptions = hostEntries.map { entry ->
        UsageHostOption(
            hubId = entry.hubId,
            displayName = entry.displayName,
            isOnline = entry.isOnline,
            hasData = entry.snapshot?.summary != null,
        )
    }
    val onlineCount = hostEntries.count { it.isOnline }
    val requestedScope = state.usageHostScopeId?.trim()?.takeIf { it.isNotEmpty() }
    val selectedEntry = requestedScope?.let { id -> hostEntries.firstOrNull { it.hubId == id } }
    val activeSessionHostId = state.effectiveActiveHostId
    val activeSessionHostName = state.hostDisplayNameFor(activeSessionHostId)

    if (selectedEntry != null) {
        val snap = selectedEntry.snapshot
        val fallbackToTopLevel = selectedEntry.hubId == activeSessionHostId
        val summary = snap?.summary ?: if (fallbackToTopLevel && state.usageByHost.isEmpty()) state.usageSummary else null
        val quota = snap?.quota ?: if (fallbackToTopLevel && state.usageByHost.isEmpty()) state.usageQuota else null
        val proxy = snap?.proxy ?: if (fallbackToTopLevel && state.usageByHost.isEmpty()) state.proxyUsage else null
        val subtitle = if (selectedEntry.isOnline) {
            "${selectedEntry.displayName} · 单主机明细 · 上下文与额度"
        } else if (summary != null) {
            "${selectedEntry.displayName} · 主机离线（展示上次同步缓存）"
        } else {
            "${selectedEntry.displayName} · 主机离线"
        }
        val offlineNote = when {
            !selectedEntry.isOnline && summary == null ->
                "${selectedEntry.displayName} 当前离线，恢复连接后将自动同步用量"
            snap?.error != null && summary == null ->
                "${selectedEntry.displayName} 用量获取失败：${snap.error}"
            else -> null
        }
        return ResolvedUsageDashboardView(
            effectiveScopeHostId = selectedEntry.hubId,
            isMultiHostMode = true,
            hostOptions = hostOptions,
            onlineHostCount = onlineCount,
            totalHostCount = hostEntries.size,
            includedHostCount = if (summary != null) 1 else 0,
            scopeHeaderSubtitle = subtitle,
            summary = summary,
            quotaWindows = quota?.windows.orEmpty().map { ScopedQuotaWindow(window = it) },
            proxies = proxy?.let {
                listOf(ScopedProxyUsage(hubId = selectedEntry.hubId, hostLabel = null, proxy = it))
            }.orEmpty(),
            unavailableProxyHostCount = 0,
            hostBreakdown = emptyList(),
            todayHostBreakdown = emptyList(),
            showActiveSessionContext = state.activeSessionUsage != null && activeSessionHostId == selectedEntry.hubId,
            activeSessionHostLabel = null,
            selectedHostOfflineNote = offlineNote,
        )
    }

    // Aggregated "All Hosts" view
    val summariesToMerge = hostEntries.mapNotNull { it.snapshot?.summary }
    val aggregatedSummary = if (summariesToMerge.isNotEmpty()) {
        aggregateHostUsageSummaries(
            summaries = summariesToMerge,
            selectedDays = state.usageSelectedDays,
            nowMs = nowMs,
        )
    } else {
        null
    }

    val quotaWindows = aggregateHostQuotaWindows(hostEntries)
    val (activeProxies, unavailableProxyCount) = aggregateHostProxies(hostEntries)
    val windowHostBreakdown = buildHostBreakdownItems(hostEntries, todayOnly = false, nowMs = nowMs)
    val todayHostBreakdown = buildHostBreakdownItems(hostEntries, todayOnly = true, nowMs = nowMs)

    val subtitle = when {
        onlineCount < hostEntries.size ->
            "已汇总 $onlineCount/${hostEntries.size} 台在线主机 · 全局合值与分主机分布"
        else ->
            "已汇总 ${hostEntries.size} 台主机 · 全局合值与分主机分布"
    }

    return ResolvedUsageDashboardView(
        effectiveScopeHostId = null,
        isMultiHostMode = true,
        hostOptions = hostOptions,
        onlineHostCount = onlineCount,
        totalHostCount = hostEntries.size,
        includedHostCount = summariesToMerge.size,
        scopeHeaderSubtitle = subtitle,
        summary = aggregatedSummary,
        quotaWindows = quotaWindows,
        proxies = activeProxies,
        unavailableProxyHostCount = unavailableProxyCount,
        hostBreakdown = windowHostBreakdown,
        todayHostBreakdown = todayHostBreakdown,
        showActiveSessionContext = state.activeSessionUsage != null,
        activeSessionHostLabel = activeSessionHostName,
    )
}

/**
 * Resolves the total "today" tokens across all connected hosts (or the single active host)
 * for lightweight hints such as the desktop sidebar tooltip.
 */
internal fun resolveAggregatedTodayTokensHint(
    state: ConsoleUiState,
    nowMs: Long = epochMillis(),
): Pair<Long, Int>? {
    val hostEntries = collectOrderedHostEntries(state)
    val summaries = hostEntries.mapNotNull { it.snapshot?.summary }
    if (summaries.isNotEmpty()) {
        val total = summaries.sumOf { resolveTodayTotalsOnly(it, nowMs).totalTokens }
        return total to summaries.size
    }
    val fallback = state.usageSummary ?: return null
    return resolveTodayTotalsOnly(fallback, nowMs).totalTokens to 1
}

/**
 * Pure aggregation of multiple per-host [UsageSummaryResult] payloads into one unified summary.
 */
internal fun aggregateHostUsageSummaries(
    summaries: List<UsageSummaryResult>,
    selectedDays: Int,
    nowMs: Long = epochMillis(),
): UsageSummaryResult {
    require(summaries.isNotEmpty()) { "summaries must not be empty" }
    if (summaries.size == 1) return summaries.first()

    val totalAcc = MutableUsageAccumulator()
    val dailyMap = LinkedHashMap<String, MutableUsageAccumulator>()
    val engineMap = LinkedHashMap<String, MutableEngineAccumulator>()
    val modelMap = LinkedHashMap<String, MutableModelAccumulator>()

    val todayTotalAcc = MutableUsageAccumulator()
    val yesterdayTotalAcc = MutableUsageAccumulator()
    var hasYesterdayData = false
    var activeSessionsSum = 0
    var hasActiveSessionsCount = false
    val todayEngineMap = LinkedHashMap<String, MutableEngineAccumulator>()
    val todayModelMap = LinkedHashMap<String, MutableModelAccumulator>()
    val hourlyMap = LinkedHashMap<Int, MutableUsageAccumulator>()

    var latestGeneratedAt = 0L
    var resolvedTodayDate: String? = null

    for (summary in summaries) {
        if (summary.generatedAt > latestGeneratedAt) {
            latestGeneratedAt = summary.generatedAt
        }
        val todaySlice = extractNormalizedTodaySlice(summary, nowMs)
        if (resolvedTodayDate == null || todaySlice.date > resolvedTodayDate) {
            resolvedTodayDate = todaySlice.date
        }

        totalAcc.addTotals(summary.totals)

        for (d in summary.daily) {
            dailyMap.getOrPut(d.date) { MutableUsageAccumulator() }.addRaw(
                inputTokens = d.inputTokens,
                outputTokens = d.outputTokens,
                cacheReadTokens = d.cacheReadTokens,
                cacheWriteTokens = d.cacheWriteTokens,
                totalTokens = d.totalTokens,
                requests = d.requests,
                estimatedCostUsd = d.estimatedCostUsd,
            )
        }
        for (e in summary.byEngine) {
            engineMap.getOrPut(e.engineId) { MutableEngineAccumulator(e.engineId) }.add(e)
        }
        for (m in summary.byModel) {
            val key = "${m.engineId}\u0000${m.model}"
            modelMap.getOrPut(key) { MutableModelAccumulator(m.engineId, m.model) }.add(m)
        }

        todayTotalAcc.addTotals(todaySlice.totals)
        todaySlice.yesterdayTotals?.let { y ->
            hasYesterdayData = true
            yesterdayTotalAcc.addTotals(y)
        }
        todaySlice.activeSessions?.let { s ->
            hasActiveSessionsCount = true
            activeSessionsSum += s.coerceAtLeast(0)
        }
        for (e in todaySlice.byEngine) {
            todayEngineMap.getOrPut(e.engineId) { MutableEngineAccumulator(e.engineId) }.add(e)
        }
        for (m in todaySlice.byModel) {
            val key = "${m.engineId}\u0000${m.model}"
            todayModelMap.getOrPut(key) { MutableModelAccumulator(m.engineId, m.model) }.add(m)
        }
        for (h in todaySlice.hourly) {
            hourlyMap.getOrPut(h.hour) { MutableUsageAccumulator() }.addRaw(
                inputTokens = h.inputTokens,
                outputTokens = h.outputTokens,
                cacheReadTokens = h.cacheReadTokens,
                cacheWriteTokens = h.cacheWriteTokens,
                totalTokens = h.totalTokens,
                requests = h.requests,
                estimatedCostUsd = h.estimatedCostUsd,
            )
        }
    }

    val effectiveTodayDate = resolvedTodayDate ?: formatIsoLocalDate(nowMs)
    val mergedDaily = dailyMap.entries
        .sortedBy { it.key }
        .map { (date, acc) ->
            DailyUsageEntry(
                date = date,
                inputTokens = acc.inputTokens,
                outputTokens = acc.outputTokens,
                cacheReadTokens = acc.cacheReadTokens,
                cacheWriteTokens = acc.cacheWriteTokens,
                totalTokens = acc.totalTokens,
                requests = acc.requests,
                estimatedCostUsd = acc.resolvedCostOrNull(),
            )
        }
    val mergedHourly = hourlyMap.entries
        .sortedBy { it.key }
        .map { (hour, acc) ->
            HourlyUsageEntry(
                hour = hour,
                inputTokens = acc.inputTokens,
                outputTokens = acc.outputTokens,
                cacheReadTokens = acc.cacheReadTokens,
                cacheWriteTokens = acc.cacheWriteTokens,
                totalTokens = acc.totalTokens,
                requests = acc.requests,
                estimatedCostUsd = acc.resolvedCostOrNull(),
            )
        }

    return UsageSummaryResult(
        days = selectedDays.coerceIn(1, 90),
        generatedAt = if (latestGeneratedAt > 0L) latestGeneratedAt else nowMs,
        todayDate = effectiveTodayDate,
        totals = totalAcc.toUsageTotals(),
        today = TodayUsageSummary(
            date = effectiveTodayDate,
            totals = todayTotalAcc.toUsageTotals(),
            yesterdayTotals = if (hasYesterdayData) yesterdayTotalAcc.toUsageTotals() else null,
            activeSessions = if (hasActiveSessionsCount) activeSessionsSum else null,
            byEngine = finalizeEngineEntries(todayEngineMap),
            byModel = finalizeModelEntries(todayModelMap),
            hourly = mergedHourly,
        ),
        daily = mergedDaily,
        byEngine = finalizeEngineEntries(engineMap),
        byModel = finalizeModelEntries(modelMap),
    )
}

internal fun projectTopLevelUsageForScope(
    state: ConsoleUiState,
    usageByHost: Map<String, HostUsageSnapshot>,
    usageHostScopeId: String?,
    selectedDays: Int,
    nowMs: Long = epochMillis(),
): Triple<UsageSummaryResult?, UsageQuotaResult?, ProxyUsageResult?> {
    val projectedState = state.copy(
        usageByHost = usageByHost,
        usageHostScopeId = usageHostScopeId,
        usageSelectedDays = selectedDays,
    )
    val view = resolveUsageDashboardView(projectedState, nowMs)
    val quotaResult = if (view.quotaWindows.isNotEmpty()) {
        UsageQuotaResult(
            generatedAt = nowMs,
            windows = view.quotaWindows.map { it.window },
        )
    } else {
        null
    }
    val proxyResult = view.proxies.firstOrNull()?.proxy
        ?: usageByHost[state.effectiveActiveHostId]?.proxy
        ?: state.proxyUsage
    return Triple(view.summary, quotaResult, proxyResult)
}

// ---------------------------------------------------------------------------
// Internal Aggregation Helpers
// ---------------------------------------------------------------------------

private data class OrderedHostUsageEntry(
    val hubId: String,
    val displayName: String,
    val isOnline: Boolean,
    val snapshot: HostUsageSnapshot?,
)

private fun collectOrderedHostEntries(state: ConsoleUiState): List<OrderedHostUsageEntry> {
    val result = mutableListOf<OrderedHostUsageEntry>()
    val seen = LinkedHashSet<String>()

    for (host in state.orderedConnectedHosts) {
        val snap = state.usageByHost[host.hubId]
        val resolvedName = state.hostDisplayNameFor(host.hubId)
            ?.takeIf { it.isNotBlank() }
            ?: host.displayName.takeIf { it.isNotBlank() }
            ?: snap?.hostDisplayName?.takeIf { it.isNotBlank() }
            ?: host.hubId
        result += OrderedHostUsageEntry(
            hubId = host.hubId,
            displayName = resolvedName,
            isOnline = host.isOnline,
            snapshot = snap,
        )
        seen += host.hubId
    }

    // Preserve snapshots for hosts that were fetched directly (e.g., single-host mode before
    // `connectedHosts` is populated or unit tests populating `usageByHost` directly).
    for ((hubId, snap) in state.usageByHost) {
        if (hubId in seen) continue
        val resolvedName = state.hostDisplayNameFor(hubId)
            ?.takeIf { it.isNotBlank() }
            ?: snap.hostDisplayName.takeIf { it.isNotBlank() }
            ?: hubId
        result += OrderedHostUsageEntry(
            hubId = hubId,
            displayName = resolvedName,
            isOnline = snap.isOnline,
            snapshot = snap,
        )
        seen += hubId
    }

    return result
}

private fun aggregateHostQuotaWindows(entries: List<OrderedHostUsageEntry>): List<ScopedQuotaWindow> {
    data class HostWindowPair(val hostName: String, val window: QuotaWindowInfo)

    val byWindowId = LinkedHashMap<String, MutableList<HostWindowPair>>()
    for (entry in entries) {
        val windows = entry.snapshot?.quota?.windows.orEmpty()
        for (w in windows) {
            byWindowId.getOrPut(w.id) { mutableListOf() }.add(HostWindowPair(entry.displayName, w))
        }
    }
    if (byWindowId.isEmpty()) return emptyList()

    val out = mutableListOf<ScopedQuotaWindow>()
    for ((_, pairs) in byWindowId) {
        val reportedPairs = pairs.filter { it.window.source == "reported" }
        val estimatedPairs = pairs.filter { it.window.source != "reported" }

        if (reportedPairs.isNotEmpty()) {
            // Never blindly sum official percentage limits across hosts (they may share one account).
            val meaningful = reportedPairs.filter { p ->
                p.window.active || p.window.usedTokens > 0L || (p.window.usedPercent ?: 0.0) > 0.0
            }
            if (meaningful.isNotEmpty()) {
                for (p in meaningful) {
                    out += ScopedQuotaWindow(window = p.window, hostLabel = p.hostName)
                }
            } else {
                // Collapse multiple identical inactive placeholder windows into a single clean row.
                out += ScopedQuotaWindow(window = reportedPairs.first().window, hostLabel = null)
            }
            // If some other hosts only had estimated local data for the same window id, include if non-zero.
            val activeEstimated = estimatedPairs.filter { it.window.active || it.window.usedTokens > 0L }
            if (activeEstimated.isNotEmpty()) {
                out += ScopedQuotaWindow(
                    window = mergeEstimatedQuotaWindows(activeEstimated.map { it.window }),
                    hostLabel = if (activeEstimated.size == 1) activeEstimated.first().hostName else "其余主机估算",
                )
            }
        } else if (estimatedPairs.isNotEmpty()) {
            out += ScopedQuotaWindow(
                window = mergeEstimatedQuotaWindows(estimatedPairs.map { it.window }),
                hostLabel = null,
            )
        }
    }
    return out
}

private fun mergeEstimatedQuotaWindows(windows: List<QuotaWindowInfo>): QuotaWindowInfo {
    if (windows.size == 1) return windows.first()
    val template = windows.first()
    val activeWindows = windows.filter { it.active }
    val anyActive = activeWindows.isNotEmpty()
    val usedTokens = windows.sumOf { it.usedTokens }
    var costSum = 0.0
    var hasCost = false
    for (w in windows) {
        w.estimatedCostUsd?.let {
            costSum += it
            hasCost = true
        }
    }
    val burnRates = activeWindows.mapNotNull { it.burnRateTokensPerMin }
    val burnRateSum = if (burnRates.isNotEmpty()) round1Decimal(burnRates.sum()) else null
    val projectedList = activeWindows.mapNotNull { it.projectedTokens }
    val projectedSum = if (projectedList.isNotEmpty()) projectedList.sum() else null
    val startedAt = (if (anyActive) activeWindows else windows).mapNotNull { it.startedAt }.minOrNull()
    val resetsAt = (if (anyActive) activeWindows else windows).mapNotNull { it.resetsAt }.maxOrNull()

    return QuotaWindowInfo(
        id = template.id,
        engineId = template.engineId,
        windowKind = template.windowKind,
        label = template.label,
        source = "estimated",
        active = anyActive,
        usedPercent = null,
        usedTokens = usedTokens,
        estimatedCostUsd = if (hasCost) roundUsd4(costSum) else null,
        burnRateTokensPerMin = burnRateSum,
        projectedTokens = projectedSum,
        windowMinutes = template.windowMinutes,
        startedAt = startedAt,
        resetsAt = resetsAt,
    )
}

private fun aggregateHostProxies(entries: List<OrderedHostUsageEntry>): Pair<List<ScopedProxyUsage>, Int> {
    val active = mutableListOf<ScopedProxyUsage>()
    var unavailableCount = 0
    for (entry in entries) {
        val proxy = entry.snapshot?.proxy ?: continue
        if (proxy.reachable || (proxy.managementEnabled && proxy.totalRequests != null)) {
            active += ScopedProxyUsage(
                hubId = entry.hubId,
                hostLabel = entry.displayName,
                proxy = proxy,
            )
        } else {
            unavailableCount++
        }
    }
    return active to unavailableCount
}

private fun buildHostBreakdownItems(
    entries: List<OrderedHostUsageEntry>,
    todayOnly: Boolean,
    nowMs: Long,
): List<HostUsageBreakdownItem> {
    data class RawHostRow(
        val entry: OrderedHostUsageEntry,
        val tokens: Long,
        val requests: Int,
        val cost: Double?,
        val statusNote: String?,
    )

    val rows = entries.map { entry ->
        val snap = entry.snapshot
        val summary = snap?.summary
        if (summary != null) {
            val totals = if (todayOnly) resolveTodayTotalsOnly(summary, nowMs) else summary.totals
            val note = if (!entry.isOnline) "离线 · 上次同步" else null
            RawHostRow(
                entry = entry,
                tokens = totals.totalTokens,
                requests = totals.requests,
                cost = totals.estimatedCostUsd,
                statusNote = note,
            )
        } else {
            val note = when {
                !entry.isOnline -> "离线"
                snap?.error != null -> "暂未获取"
                else -> "同步中"
            }
            RawHostRow(
                entry = entry,
                tokens = 0L,
                requests = 0,
                cost = null,
                statusNote = note,
            )
        }
    }

    val totalTokensAll = rows.sumOf { it.tokens }.coerceAtLeast(0L)
    return rows
        .sortedWith(
            compareByDescending<RawHostRow> { it.tokens }
                .thenByDescending { it.requests }
                .thenBy { if (it.entry.isOnline) 0 else 1 }
                .thenBy { it.entry.displayName.lowercase() },
        )
        .map { row ->
            val share = if (totalTokensAll > 0L && row.tokens > 0L) {
                (row.tokens.toDouble() / totalTokensAll.toDouble()) * 100.0
            } else {
                0.0
            }
            HostUsageBreakdownItem(
                hubId = row.entry.hubId,
                displayName = row.entry.displayName,
                isOnline = row.entry.isOnline,
                totalTokens = row.tokens,
                requests = row.requests,
                estimatedCostUsd = row.cost,
                sharePercent = share,
                statusNote = row.statusNote,
            )
        }
}

private data class NormalizedTodaySlice(
    val date: String,
    val totals: UsageTotals,
    val yesterdayTotals: UsageTotals?,
    val activeSessions: Int?,
    val byEngine: List<EngineUsageEntry>,
    val byModel: List<ModelUsageEntry>,
    val hourly: List<HourlyUsageEntry>,
)

private fun extractNormalizedTodaySlice(
    summary: UsageSummaryResult,
    nowMs: Long,
): NormalizedTodaySlice {
    summary.today?.let { t ->
        return NormalizedTodaySlice(
            date = t.date,
            totals = t.totals,
            yesterdayTotals = t.yesterdayTotals,
            activeSessions = t.activeSessions,
            byEngine = t.byEngine,
            byModel = t.byModel,
            hourly = t.hourly,
        )
    }

    val resolvedDate = summary.todayDate?.takeIf { it.isNotBlank() } ?: formatIsoLocalDate(nowMs)
    if (summary.days <= 1) {
        return NormalizedTodaySlice(
            date = resolvedDate,
            totals = summary.totals,
            yesterdayTotals = null,
            activeSessions = null,
            byEngine = summary.byEngine,
            byModel = summary.byModel,
            hourly = emptyList(),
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

    val yesterdayDate = formatIsoLocalDate(nowMs - 86_400_000L)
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

    return NormalizedTodaySlice(
        date = resolvedDate,
        totals = todayTotals,
        yesterdayTotals = yesterdayTotals,
        activeSessions = null,
        byEngine = emptyList(),
        byModel = emptyList(),
        hourly = emptyList(),
    )
}

private fun resolveTodayTotalsOnly(
    summary: UsageSummaryResult,
    nowMs: Long,
): UsageTotals = extractNormalizedTodaySlice(summary, nowMs).totals

private class MutableUsageAccumulator {
    var inputTokens: Long = 0L
    var outputTokens: Long = 0L
    var cacheReadTokens: Long = 0L
    var cacheWriteTokens: Long = 0L
    var totalTokens: Long = 0L
    var requests: Int = 0
    var costUsd: Double = 0.0
    var hasCost: Boolean = false

    fun addTotals(t: UsageTotals) {
        addRaw(
            inputTokens = t.inputTokens,
            outputTokens = t.outputTokens,
            cacheReadTokens = t.cacheReadTokens,
            cacheWriteTokens = t.cacheWriteTokens,
            totalTokens = t.totalTokens,
            requests = t.requests,
            estimatedCostUsd = t.estimatedCostUsd,
        )
    }

    fun addRaw(
        inputTokens: Long,
        outputTokens: Long,
        cacheReadTokens: Long,
        cacheWriteTokens: Long,
        totalTokens: Long,
        requests: Int,
        estimatedCostUsd: Double?,
    ) {
        this.inputTokens += inputTokens
        this.outputTokens += outputTokens
        this.cacheReadTokens += cacheReadTokens
        this.cacheWriteTokens += cacheWriteTokens
        this.totalTokens += totalTokens
        this.requests += requests
        if (estimatedCostUsd != null && estimatedCostUsd.isFinite()) {
            this.costUsd += estimatedCostUsd
            this.hasCost = true
        }
    }

    fun resolvedCostOrNull(): Double? = if (hasCost) roundUsd4(costUsd) else null

    fun toUsageTotals(): UsageTotals = UsageTotals(
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        totalTokens = totalTokens,
        requests = requests,
        estimatedCostUsd = resolvedCostOrNull(),
    )
}

private class MutableEngineAccumulator(val engineId: String) {
    val acc = MutableUsageAccumulator()
    var supported: Boolean = false
    var fallbackNote: String? = null

    fun add(entry: EngineUsageEntry) {
        if (entry.supported) supported = true
        if (fallbackNote == null && !entry.note.isNullOrBlank()) {
            fallbackNote = entry.note
        }
        acc.addRaw(
            inputTokens = entry.inputTokens,
            outputTokens = entry.outputTokens,
            cacheReadTokens = entry.cacheReadTokens,
            cacheWriteTokens = entry.cacheWriteTokens,
            totalTokens = entry.totalTokens,
            requests = entry.requests,
            estimatedCostUsd = entry.estimatedCostUsd,
        )
    }
}

private class MutableModelAccumulator(val engineId: String, val model: String) {
    val acc = MutableUsageAccumulator()

    fun add(entry: ModelUsageEntry) {
        acc.addRaw(
            inputTokens = entry.inputTokens,
            outputTokens = entry.outputTokens,
            cacheReadTokens = entry.cacheReadTokens,
            cacheWriteTokens = entry.cacheWriteTokens,
            totalTokens = entry.totalTokens,
            requests = entry.requests,
            estimatedCostUsd = entry.estimatedCostUsd,
        )
    }
}

private fun finalizeEngineEntries(
    map: Map<String, MutableEngineAccumulator>,
): List<EngineUsageEntry> = map.values
    .map { e ->
        EngineUsageEntry(
            engineId = e.engineId,
            supported = e.supported,
            inputTokens = e.acc.inputTokens,
            outputTokens = e.acc.outputTokens,
            cacheReadTokens = e.acc.cacheReadTokens,
            cacheWriteTokens = e.acc.cacheWriteTokens,
            totalTokens = e.acc.totalTokens,
            requests = e.acc.requests,
            estimatedCostUsd = e.acc.resolvedCostOrNull(),
            note = if (!e.supported) e.fallbackNote else null,
        )
    }
    .sortedWith(
        compareByDescending<EngineUsageEntry> { it.totalTokens }
            .thenByDescending { it.requests }
            .thenBy { it.engineId },
    )

private fun finalizeModelEntries(
    map: Map<String, MutableModelAccumulator>,
): List<ModelUsageEntry> = map.values
    .map { m ->
        ModelUsageEntry(
            model = m.model,
            engineId = m.engineId,
            inputTokens = m.acc.inputTokens,
            outputTokens = m.acc.outputTokens,
            cacheReadTokens = m.acc.cacheReadTokens,
            cacheWriteTokens = m.acc.cacheWriteTokens,
            totalTokens = m.acc.totalTokens,
            requests = m.acc.requests,
            estimatedCostUsd = m.acc.resolvedCostOrNull(),
        )
    }
    .sortedWith(
        compareByDescending<ModelUsageEntry> { it.totalTokens }
            .thenByDescending { it.requests }
            .thenBy { it.model },
    )

private fun formatIsoLocalDate(epochMs: Long): String {
    val parts = localDateTimeParts(epochMs)
    val y = parts.year.toString().padStart(4, '0')
    val m = parts.month.toString().padStart(2, '0')
    val d = parts.day.toString().padStart(2, '0')
    return "$y-$m-$d"
}

private fun roundUsd4(value: Double): Double {
    if (!value.isFinite()) return 0.0
    return (value * 10_000.0).roundToLong() / 10_000.0
}

private fun round1Decimal(value: Double): Double {
    if (!value.isFinite()) return 0.0
    return (value * 10.0).roundToLong() / 10.0
}
