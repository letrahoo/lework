package dev.lework.store

import dev.lework.platform.PinnedPortal
import dev.lework.platform.sanitizePinnedPortals
import dev.lework.protocol.*
import dev.lework.security.isSafeExternalLink

// Transient UI only (`pinned` mirrors the active host/role slice of persisted `pinnedPortals`).
// Never persist private content (such as receipts or drafts) in preferences or a transcript.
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

internal fun List<PinnedPortal>.pinnedIdsFor(hostId: String?, viewerRole: ViewerRole): Set<String> {
    val cleanHost = hostId?.trim().orEmpty()
    if (cleanHost.isEmpty()) return emptySet()
    val role = viewerRole.name
    return asSequence()
        .filter { it.hostId == cleanHost && it.viewerRole == role && it.portalId.isNotBlank() }
        .mapTo(LinkedHashSet()) { it.portalId }
}

internal fun List<PinnedPortal>.togglePinnedPortal(
    hostId: String,
    viewerRole: ViewerRole,
    portalId: String,
): List<PinnedPortal> {
    val cleanHost = hostId.trim()
    val cleanPortal = portalId.trim()
    if (cleanHost.isEmpty() || cleanPortal.isEmpty()) return this
    val entry = PinnedPortal(hostId = cleanHost, viewerRole = viewerRole.name, portalId = cleanPortal)
    return if (any { it == entry }) {
        filterNot { it == entry }
    } else {
        sanitizePinnedPortals(listOf(entry) + this)
    }
}
