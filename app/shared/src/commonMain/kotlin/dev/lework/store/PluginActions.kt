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
internal fun ConsoleUiState.grantKeyFor(sessionId: String?): String {
    val cursorDraft = if (sessionId == null) activeDraftForkOrigin?.cursorDraftKey else null
    return hostScopedKey(effectiveActiveHostId, "${viewerRole.name}:${cursorDraft ?: sessionDraftKey(sessionId)}")
}

internal data class SidebarPluginScope(
    val hostId: String?,
    val hasPluginHome: Boolean,
    val homeTitle: String,
    val pluginEngineIds: Set<String>,
    val portals: List<PortalItem>,
    val quickActions: List<QuickActionSpec>,
    val sessions: List<SessionMeta>,
    val portalsRefreshing: Boolean,
)

private fun emptySidebarPluginScope(hostId: String?): SidebarPluginScope = SidebarPluginScope(
    hostId = hostId,
    hasPluginHome = false,
    homeTitle = DEFAULT_PLUGIN_HOME_TITLE,
    pluginEngineIds = emptySet(),
    portals = emptyList(),
    quickActions = emptyList(),
    sessions = emptyList(),
    portalsRefreshing = false,
)

internal const val DEFAULT_PLUGIN_HOME_TITLE = "应用首页"

internal fun pluginHomeTitleFor(brand: HubBrand?): String =
    brand?.title?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it 首页" } ?: DEFAULT_PLUGIN_HOME_TITLE

internal fun pluginEngineIdsOf(engines: List<EngineInfo>): Set<String> =
    engines.asSequence().filter { it.isPlugin }.mapTo(LinkedHashSet()) { it.id }

internal fun hasPluginHomeCapabilities(
    portals: List<PortalItem>,
    quickActions: List<QuickActionSpec>,
    viewerRole: ViewerRole = ViewerRole.OWNER,
): Boolean =
    portals.any { it.roles.isEmpty() || viewerRole in it.roles } ||
        quickActions.any { it.roles.isEmpty() || viewerRole in it.roles }

internal val ConsoleUiState.hasPluginHome: Boolean
    get() = hasPluginHomeCapabilities(portals, quickActions, viewerRole)

internal fun ConsoleUiState.pluginHomeTitle(): String = pluginHomeTitleFor(hubBrand)

internal fun ConsoleUiState.pluginEngineIds(): Set<String> = pluginEngineIdsOf(engines)

internal fun ConsoleUiState.withoutPluginState(): ConsoleUiState = copy(
    hubBrand = null,
    viewerRole = ViewerRole.OWNER,
    portals = emptyList(),
    portalsRefreshing = false,
    quickActions = emptyList(),
    pluginPanel = PluginPanel(),
    activeQuickAction = null,
    quickActionBusy = false,
    quickActionError = null,
    enabledTurnGrantsByDraft = emptyMap(),
    turnGrantSelectionsByDraft = emptyMap(),
)

internal fun ConsoleUiState.hasMatchingTopLevelHost(): Boolean {
    val activeId = effectiveActiveHostId
    val ownerId = topLevelWorkspaceHostId?.trim()?.takeIf { it.isNotEmpty() }
    if (ownerId != null && activeId != null && ownerId != activeId) return false
    if (hub != null && activeId != null && hub.id != activeId) return false
    if (hub != null && ownerId != null && hub.id != ownerId) return false
    return true
}

/**
 * Resolves plugin entries (plugin home, quick actions, portals) for the host currently displayed in
 * the sidebar so filtering to a non-plugin host while keeping a plugin-host session open never
 * leaks the active host's plugin entries across hosts.
 */
internal fun ConsoleUiState.sidebarPluginScope(): SidebarPluginScope {
    val activeId = effectiveActiveHostId
    val filter = sidebarHostFilterId?.trim()?.takeIf { it.isNotEmpty() }
    val targetId = filter ?: activeId
    if (targetId == activeId && hasMatchingTopLevelHost()) {
        val role = viewerRole
        val visiblePortals = portals.filter { it.roles.isEmpty() || role in it.roles }
        val visibleActions = quickActions.filter { it.roles.isEmpty() || role in it.roles }
        return SidebarPluginScope(
            hostId = targetId,
            hasPluginHome = visiblePortals.isNotEmpty() || visibleActions.isNotEmpty(),
            homeTitle = pluginHomeTitleFor(hubBrand),
            pluginEngineIds = pluginEngineIdsOf(engines),
            portals = visiblePortals,
            quickActions = visibleActions,
            sessions = sessions,
            portalsRefreshing = portalsRefreshing,
        )
    }
    if (targetId == null) return emptySidebarPluginScope(null)
    val host = effectiveSidebarHosts.firstOrNull { it.hubId == targetId }
        ?: connectedHosts[targetId]
        ?: return emptySidebarPluginScope(targetId)
    val role = host.viewerRole
    val visiblePortals = host.portals.filter { it.roles.isEmpty() || role in it.roles }
    val visibleActions = host.quickActions.filter { it.roles.isEmpty() || role in it.roles }
    return SidebarPluginScope(
        hostId = host.hubId,
        hasPluginHome = visiblePortals.isNotEmpty() || visibleActions.isNotEmpty(),
        homeTitle = pluginHomeTitleFor(host.brand),
        pluginEngineIds = pluginEngineIdsOf(host.engines),
        portals = visiblePortals,
        quickActions = visibleActions,
        sessions = host.sessions,
        portalsRefreshing = false,
    )
}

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
