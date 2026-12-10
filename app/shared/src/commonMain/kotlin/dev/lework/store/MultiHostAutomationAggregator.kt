package dev.lework.store

import dev.lework.platform.localTimezoneId
import dev.lework.protocol.AutomationDefinition
import dev.lework.protocol.AutomationRun
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.PlatformType
import dev.lework.protocol.Workspace

/**
 * Per-host summary row shown in the Automations host filter bar and target-host picker.
 */
data class AutomationHostOption(
    val hubId: String,
    val displayName: String,
    val platform: PlatformType,
    val isOnline: Boolean,
    val supported: Boolean,
    val hostTimezone: String,
    val taskCount: Int,
    val enabledTaskCount: Int,
    val inboxCount: Int,
    val runningCount: Int,
    val workspaces: List<Workspace>,
    val engines: List<EngineInfo>,
)

/**
 * Automation definition paired with its owning Lework Hub host metadata.
 */
data class HostScopedAutomation(
    val hubId: String,
    val hostDisplayName: String,
    val hostPlatform: PlatformType,
    val hostIsOnline: Boolean,
    val hostTimezone: String,
    val definition: AutomationDefinition,
) {
    val compositeId: String
        get() = hostScopedKey(hubId, definition.id)
}

/**
 * Automation run record paired with its owning Lework Hub host metadata.
 */
data class HostScopedAutomationRun(
    val hubId: String,
    val hostDisplayName: String,
    val hostPlatform: PlatformType,
    val hostIsOnline: Boolean,
    val hostTimezone: String,
    val run: AutomationRun,
) {
    val compositeId: String
        get() = hostScopedKey(hubId, run.id)
}

/**
 * Cross-host badge counters surfaced on the desktop sidebar and mobile drawer.
 */
data class AggregatedAutomationBadgeSummary(
    val totalEnabledCount: Int,
    val totalInboxCount: Int,
    val totalRunningCount: Int,
    val hostCount: Int,
    val onlineHostCount: Int,
)

/**
 * Pre-computed multi-host projection for [dev.lework.ui.AutomationsSheet].
 * Keeps multi-host aggregation, scope filtering, and default target host selection pure and
 * unit-testable outside Compose.
 */
data class ResolvedAutomationsView(
    /** `null` = aggregated across all hosts; non-null = focused on a single Hub host ID. */
    val effectiveScopeHostId: String?,
    val isMultiHostMode: Boolean,
    val hostOptions: List<AutomationHostOption>,
    val selectedHost: AutomationHostOption?,
    val defaultTargetHostId: String?,
    val clientTimezone: String,
    val totalHostCount: Int,
    val onlineHostCount: Int,
    val supportedHostCount: Int,
    val headerSubtitle: String,
    val automations: List<HostScopedAutomation>,
    val runs: List<HostScopedAutomationRun>,
    val inboxRuns: List<HostScopedAutomationRun>,
    val inboxCount: Int,
    val runningCount: Int,
    val anyHostSupported: Boolean,
    val selectedHostUnsupported: Boolean,
    val selectedHostOffline: Boolean,
)

internal fun resolveAggregatedAutomationBadges(state: ConsoleUiState): AggregatedAutomationBadgeSummary {
    val hosts = collectOrderedAutomationHosts(state)
    if (hosts.isEmpty()) {
        return AggregatedAutomationBadgeSummary(
            totalEnabledCount = state.automations.count { it.enabled },
            totalInboxCount = state.automationInboxCount,
            totalRunningCount = state.automationRunningCount,
            hostCount = if (state.hub != null || state.automations.isNotEmpty() || state.automationRuns.isNotEmpty()) 1 else 0,
            onlineHostCount = if (state.connectionStatus == ConnectionStatus.CONNECTED) 1 else 0,
        )
    }
    return AggregatedAutomationBadgeSummary(
        totalEnabledCount = hosts.sumOf { host -> host.automations.count { it.enabled } },
        totalInboxCount = hosts.sumOf { it.inboxCount },
        totalRunningCount = hosts.sumOf { it.runningCount },
        hostCount = hosts.size,
        onlineHostCount = hosts.count { it.isOnline },
    )
}

internal fun resolveAutomationsView(
    state: ConsoleUiState,
    clientTimezone: String = localTimezoneId(),
): ResolvedAutomationsView {
    val cleanClientTz = clientTimezone.trim().ifEmpty { "UTC" }
    val hosts = collectOrderedAutomationHosts(state)
    val isMultiHostMode = hosts.size > 1
    val hostOptions = hosts.map { h ->
        AutomationHostOption(
            hubId = h.hubId,
            displayName = h.displayName,
            platform = h.platform,
            isOnline = h.isOnline,
            supported = h.supported,
            hostTimezone = h.hostTimezone,
            taskCount = h.automations.size,
            enabledTaskCount = h.automations.count { it.enabled },
            inboxCount = h.inboxCount,
            runningCount = h.runningCount,
            workspaces = h.workspaces,
            engines = h.engines,
        )
    }

    val onlineCount = hostOptions.count { it.isOnline }
    val supportedCount = hostOptions.count { it.supported }
    val anySupported = hostOptions.isEmpty() || hostOptions.any { it.supported }

    val requestedScope = state.automationHostScopeId?.trim()?.takeIf { it.isNotEmpty() }
    val scopedHost = if (isMultiHostMode) {
        requestedScope?.let { id -> hosts.firstOrNull { it.hubId == id } }
    } else {
        hosts.firstOrNull()
    }
    val selectedOption = scopedHost?.let { sh -> hostOptions.firstOrNull { it.hubId == sh.hubId } }

    val activeHostId = state.effectiveActiveHostId
    val defaultTargetHostId = pickDefaultTargetHostId(
        options = hostOptions,
        scopedHostId = if (isMultiHostMode) scopedHost?.hubId else null,
        activeHostId = activeHostId,
    )

    val includedHosts = if (scopedHost != null) listOf(scopedHost) else hosts
    val scopedAutomations = includedHosts.flatMap { h ->
        h.automations.map { def ->
            HostScopedAutomation(
                hubId = h.hubId,
                hostDisplayName = h.displayName,
                hostPlatform = h.platform,
                hostIsOnline = h.isOnline,
                hostTimezone = h.hostTimezone,
                definition = def,
            )
        }
    }.sortedWith(
        compareBy<HostScopedAutomation> { if (it.definition.enabled) 0 else 1 }
            .thenBy { it.definition.nextRunAt ?: Long.MAX_VALUE }
            .thenByDescending { it.definition.updatedAt }
            .thenBy { it.hostDisplayName.lowercase() },
    )

    val scopedRuns = includedHosts.flatMap { h ->
        h.runs.map { run ->
            HostScopedAutomationRun(
                hubId = h.hubId,
                hostDisplayName = h.displayName,
                hostPlatform = h.platform,
                hostIsOnline = h.isOnline,
                hostTimezone = h.hostTimezone,
                run = run,
            )
        }
    }.sortedByDescending { it.run.startedAt }

    val scopedInboxRuns = scopedRuns.filter { it.run.needsReview && it.run.reviewedAt == null }
    val inboxCount = includedHosts.sumOf { it.inboxCount }
    val runningCount = includedHosts.sumOf { it.runningCount }

    val headerSubtitle = buildAutomationsHeaderSubtitle(
        isMultiHostMode = isMultiHostMode,
        selectedOption = selectedOption,
        onlineHostCount = onlineCount,
        totalHostCount = hostOptions.size,
        clientTimezone = cleanClientTz,
        fallbackHostName = state.activeHostDisplayName,
        fallbackHostTimezone = state.automationHostTimezone,
    )

    val selectedUnsupported = if (selectedOption != null) {
        !selectedOption.supported
    } else {
        !anySupported
    }
    val selectedOffline = selectedOption != null && !selectedOption.isOnline

    return ResolvedAutomationsView(
        effectiveScopeHostId = if (isMultiHostMode) scopedHost?.hubId else hosts.firstOrNull()?.hubId,
        isMultiHostMode = isMultiHostMode,
        hostOptions = hostOptions,
        selectedHost = selectedOption,
        defaultTargetHostId = defaultTargetHostId,
        clientTimezone = cleanClientTz,
        totalHostCount = hostOptions.size,
        onlineHostCount = onlineCount,
        supportedHostCount = supportedCount,
        headerSubtitle = headerSubtitle,
        automations = scopedAutomations,
        runs = scopedRuns,
        inboxRuns = scopedInboxRuns,
        inboxCount = inboxCount,
        runningCount = runningCount,
        anyHostSupported = anySupported,
        selectedHostUnsupported = selectedUnsupported,
        selectedHostOffline = selectedOffline,
    )
}

internal fun isSameTimezoneId(a: String?, b: String?): Boolean {
    val cleanA = a?.trim().orEmpty()
    val cleanB = b?.trim().orEmpty()
    if (cleanA.isEmpty() || cleanB.isEmpty()) return true
    if (cleanA.equals(cleanB, ignoreCase = true)) return true
    val utcAliases = setOf("utc", "etc/utc", "gmt", "etc/gmt", "z")
    return cleanA.lowercase() in utcAliases && cleanB.lowercase() in utcAliases
}

private fun pickDefaultTargetHostId(
    options: List<AutomationHostOption>,
    scopedHostId: String?,
    activeHostId: String?,
): String? {
    if (options.isEmpty()) return activeHostId
    if (!scopedHostId.isNullOrBlank()) {
        val scoped = options.firstOrNull { it.hubId == scopedHostId }
        if (scoped != null && scoped.isOnline && scoped.supported) return scoped.hubId
    }
    if (!activeHostId.isNullOrBlank()) {
        val active = options.firstOrNull { it.hubId == activeHostId }
        if (active != null && active.isOnline && active.supported) return active.hubId
    }
    // Prefer an online, supported Linux host (24/7 always-on) if active host is unavailable
    options.firstOrNull { it.isOnline && it.supported && it.platform == PlatformType.LINUX }?.let { return it.hubId }
    options.firstOrNull { it.isOnline && it.supported }?.let { return it.hubId }
    return scopedHostId ?: activeHostId ?: options.first().hubId
}

private fun buildAutomationsHeaderSubtitle(
    isMultiHostMode: Boolean,
    selectedOption: AutomationHostOption?,
    onlineHostCount: Int,
    totalHostCount: Int,
    clientTimezone: String,
    fallbackHostName: String,
    fallbackHostTimezone: String,
): String {
    if (!isMultiHostMode) {
        val hostName = selectedOption?.displayName?.takeIf { it.isNotBlank() } ?: fallbackHostName
        val hostTz = selectedOption?.hostTimezone?.takeIf { it.isNotBlank() } ?: fallbackHostTimezone
        return if (!isSameTimezoneId(clientTimezone, hostTz)) {
            "运行于 $hostName · 按当前时间 $clientTimezone 设定，主机（$hostTz）自动换算"
        } else {
            "由 $hostName 后台常驻调度 · 时区 $clientTimezone"
        }
    }
    if (selectedOption != null) {
        if (!selectedOption.isOnline) {
            return "${selectedOption.displayName} 当前离线（展示上次同步缓存）"
        }
        return if (!isSameTimezoneId(clientTimezone, selectedOption.hostTimezone)) {
            "运行于 ${selectedOption.displayName} · 按当前时间 $clientTimezone 设定，主机（${selectedOption.hostTimezone}）自动换算"
        } else {
            "运行于 ${selectedOption.displayName} · 后台常驻调度 · 时区 $clientTimezone"
        }
    }
    val hostSummary = if (onlineHostCount < totalHostCount) {
        "已汇总 $onlineHostCount/$totalHostCount 台在线主机"
    } else {
        "已汇总 $totalHostCount 台主机"
    }
    return "$hostSummary · 按当前时间 $clientTimezone 设定，各主机自动换算"
}

private data class OrderedAutomationHostEntry(
    val hubId: String,
    val displayName: String,
    val platform: PlatformType,
    val isOnline: Boolean,
    val supported: Boolean,
    val hostTimezone: String,
    val automations: List<AutomationDefinition>,
    val runs: List<AutomationRun>,
    val inboxCount: Int,
    val runningCount: Int,
    val workspaces: List<Workspace>,
    val engines: List<EngineInfo>,
)

private fun collectOrderedAutomationHosts(state: ConsoleUiState): List<OrderedAutomationHostEntry> {
    val ordered = state.orderedConnectedHosts
    if (ordered.isNotEmpty()) {
        return ordered.map { host ->
            val resolvedName = state.hostDisplayNameFor(host.hubId)
                ?.takeIf { it.isNotBlank() }
                ?: host.displayName.takeIf { it.isNotBlank() }
                ?: host.hub.name.takeIf { it.isNotBlank() }
                ?: host.hubId
            OrderedAutomationHostEntry(
                hubId = host.hubId,
                displayName = resolvedName,
                platform = host.hub.platform,
                isOnline = host.isOnline,
                supported = host.automationSupported,
                hostTimezone = host.automationHostTimezone.ifBlank { "UTC" },
                automations = host.automations,
                runs = host.automationRuns,
                inboxCount = host.automationInboxCount,
                runningCount = host.automationRunningCount,
                workspaces = host.workspaces,
                engines = host.engines,
            )
        }
    }

    // Fallback for single-host states or tests that don't populate `connectedHosts` directly
    val fallbackId = state.effectiveActiveHostId ?: state.hub?.id ?: "__active__"
    val hasAnySingleHostSignal = state.hub != null ||
        state.connectionStatus == ConnectionStatus.CONNECTED ||
        state.automations.isNotEmpty() ||
        state.automationRuns.isNotEmpty() ||
        !state.automationSupported
    if (!hasAnySingleHostSignal) return emptyList()

    return listOf(
        OrderedAutomationHostEntry(
            hubId = fallbackId,
            displayName = state.activeHostDisplayName,
            platform = state.hub?.platform ?: PlatformType.DARWIN,
            isOnline = state.connectionStatus == ConnectionStatus.CONNECTED,
            supported = state.automationSupported,
            hostTimezone = state.automationHostTimezone.ifBlank { "UTC" },
            automations = state.automations,
            runs = state.automationRuns,
            inboxCount = state.automationInboxCount,
            runningCount = state.automationRunningCount,
            workspaces = state.workspaces,
            engines = state.engines,
        ),
    )
}
