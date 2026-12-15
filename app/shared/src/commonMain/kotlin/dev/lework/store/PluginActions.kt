package dev.lework.store

import dev.lework.protocol.*
import dev.lework.security.isSafeExternalLink

// Transient UI only. Never persist private content in preferences or a transcript.
data class PluginPanel(
    val homeOpen: Boolean = false,
    val receipt: ActionReceipt? = null,
    val pinned: Set<String> = emptySet(),
    val recent: List<String> = emptyList(),
    val refreshFailed: Boolean = false,
    val submitting: Any? = null,
)

data class ActionReceipt(
    val title: String,
    val result: QuickActionInvokeResult,
)

// A draft can change from a raw to a scoped key when another Hub connects.
// A grant always belongs to exactly one host, viewer and conversation.
internal fun ConsoleUiState.grantKeyFor(sessionId: String?): String =
    hostScopedKey(effectiveActiveHostId.orEmpty(), "${viewerRole.name}:${sessionDraftKey(sessionId)}")

internal val ConsoleUiState.hasLeviHome: Boolean
    get() = (quickActions.any { it.id.startsWith("levi.") } || engines.any { it.id == "levi" }) &&
        (quickActions.isNotEmpty() || portals.isNotEmpty())

internal fun ConsoleUiState.visiblePortal(id: String?): PortalItem? =
    portals.singleOrNull { it.id == id && (it.roles.isEmpty() || viewerRole in it.roles) }

private val resultPath = Regex("(/[A-Za-z0-9_-]+)+")
private val portalOrigin = Regex("^https://[A-Za-z0-9.-]+(:[0-9]+)?(?=/|$)")

internal fun ConsoleUiState.receiptTarget(result: QuickActionInvokeResult): PortalItem? {
    if (!result.ok) return null
    val item = visiblePortal(result.portalId) ?: return null
    if (!isSafeExternalLink(item.url)) return null
    val path = result.portalPath ?: return item
    if (item.embeddedOnly) return null
    if (path.length > 512 || !resultPath.matches(path)) return null
    val origin = portalOrigin.find(item.url)?.value ?: return null
    return item.copy(url = origin + path)
}

internal fun PluginPanel.recordVisit(id: String): PluginPanel =
    copy(recent = (listOf(id) + (recent - id)).take(3))

internal fun PluginPanel.togglePin(id: String): PluginPanel =
    copy(pinned = if (id in pinned) pinned - id else pinned + id)
