package dev.lework.store

import dev.lework.platform.ClientDiagnosticInfo
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.ViewerRole

/**
 * Capability-based compatibility hint for an older Lework Hub host.
 * Always derived strictly from `hub.hello` `capabilities[]` — never brittle Hub version parsing.
 */
data class HubCapabilityHint(
    val missingCapabilities: List<String>,
    val missingLabelsZh: List<String>,
    val summaryZh: String,
)

private val OBSERVED_MODERN_CAPABILITIES: List<Pair<String, String>> = listOf(
    "feature.automations.v1" to "定时任务",
    "workspace.git-workflow.v1" to "代码变更与提交",
    "feature.artifacts.v1" to "会话产物",
    "feature.search.v1" to "全局全文搜索",
    "hub.observability.v1" to "客户端连接观测",
)

fun evaluateHubCapabilityHint(
    capabilities: Set<String>,
    viewerRole: ViewerRole = ViewerRole.OWNER,
): HubCapabilityHint? {
    if (viewerRole != ViewerRole.OWNER || capabilities.isEmpty()) return null
    val missing = OBSERVED_MODERN_CAPABILITIES.filter { (cap, _) -> cap !in capabilities }
    if (missing.isEmpty()) return null
    val caps = missing.map { it.first }
    val labels = missing.map { it.second }
    val shown = labels.take(3).joinToString("、")
    val suffix = if (labels.size > 3) " 等 ${labels.size} 项新能力" else ""
    return HubCapabilityHint(
        missingCapabilities = caps,
        missingLabelsZh = labels,
        summaryZh = "当前主机暂不支持$shown$suffix，可按需在主机拉取最新代码并重启 hubd 升级。",
    )
}

fun buildChannelLabelZh(channel: String): String = when (channel.trim().lowercase()) {
    "release" -> "正式版"
    "dev", "beta" -> "Dev 预览"
    "local", "debug" -> "本地构建"
    else -> channel.ifBlank { "本地构建" }
}

fun formatHubVersionBadge(version: String?): String? {
    val clean = version?.trim()?.removePrefix("v")?.takeIf { it.isNotEmpty() } ?: return null
    return "v$clean"
}

/**
 * Formats a secret-free diagnostic summary for one-click copying in Settings (Desktop & Mobile).
 */
fun formatClientDiagnosticReport(
    diagnostics: ClientDiagnosticInfo,
    state: ConsoleUiState,
    channelLabel: String? = null,
): String = buildString {
    appendLine("Lework 诊断摘要")
    appendLine("客户端版本：${diagnostics.appVersion}（${buildChannelLabelZh(diagnostics.buildChannel)} / ${diagnostics.buildChannel}）")
    val platformLine = listOf(diagnostics.platform, diagnostics.osDetail)
        .filter { it.isNotBlank() }
        .distinct()
        .joinToString(" · ")
    if (platformLine.isNotBlank()) {
        appendLine("运行平台：$platformLine")
    }
    diagnostics.bundleId?.takeIf { it.isNotBlank() }?.let {
        appendLine("应用标识：$it")
    }
    if (diagnostics.signingSummary.isNotBlank()) {
        appendLine("应用签名：${diagnostics.signingSummary}")
    }
    diagnostics.signingDetail?.takeIf { it.isNotBlank() }?.let {
        appendLine("签名详情：$it")
    }

    val activeHub = state.hub
    if (activeHub != null) {
        val ver = formatHubVersionBadge(activeHub.version) ?: activeHub.version
        val chPart = channelLabel?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        appendLine("当前 Lework Hub 主机：${state.activeHostDisplayName}（$ver · 协议 v${state.hubProtocolVersion} · ${activeHub.platform.name.lowercase()}$chPart）")
        evaluateHubCapabilityHint(state.hubCapabilities, state.viewerRole)?.let { hint ->
            appendLine("主机能力差异：缺少 ${hint.missingLabelsZh.joinToString("、")}")
        }
        val clients = state.connectedClients
        if (clients.isNotEmpty()) {
            appendLine("当前主机活跃客户端（${clients.size}）：")
            for (c in clients.take(10)) {
                appendLine("  - ${c.name} [${c.platform}] v${c.version} · proto v${c.protocolVersion} · ${c.channel}")
            }
        }
    } else {
        appendLine("当前 Lework Hub 主机：未连接")
    }

    if (state.pairedHosts.isNotEmpty()) {
        appendLine("已配对主机（${state.pairedHosts.size}）：")
        for (host in state.pairedHosts) {
            val conn = state.connectedHosts[host.hubId]
            val ver = formatHubVersionBadge(conn?.hub?.version ?: host.lastKnownVersion) ?: "未知版本"
            val status = when {
                conn?.phase == HostConnectionPhase.CONNECTED || host.hubId == activeHub?.id -> "在线"
                conn?.phase == HostConnectionPhase.RECONNECTING || conn?.phase == HostConnectionPhase.CONNECTING -> "重连中"
                else -> "离线"
            }
            val proto = conn?.protocolVersion?.takeIf { it != PROTOCOL_VERSION }?.let { " · proto v$it" }.orEmpty()
            appendLine("  - ${host.displayName}：$ver（$status$proto）")
        }
    }
}.trimEnd()
