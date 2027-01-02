package dev.lework.ui.desktop

import dev.lework.protocol.BROWSER_CAPABILITY
import dev.lework.protocol.HUB_SELF_UPDATE_CAPABILITY
import dev.lework.protocol.ViewerRole
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.workspaceOwnerId

/** A settings destination stays bound to its host across workspace focus and display name changes. */
internal data class SettingsDestination(val page: SettingsPage, val hostId: String? = null)

internal data class SettingsHost(
    val id: String,
    val name: String,
    val phase: HostConnectionPhase,
    val canManage: Boolean,
    val browser: Boolean,
    val updates: Boolean,
    val updateAvailable: Boolean,
) {
    val pages get() = buildList {
        add(SettingsPage.HOSTS)
        if (canManage) {
            add(SettingsPage.PROVIDERS)
            if (browser) add(SettingsPage.BROWSER)
        }
        if (updates) add(SettingsPage.HUB_UPDATES)
    }
}

private val ConsoleUiState.hasActiveHubSession: Boolean
    get() = hub != null && !oauthEnabled

internal fun ConsoleUiState.settingsHosts(): List<SettingsHost> {
    val ids = buildSet {
        if (hasActiveHubSession) {
            hub?.id?.let { add(it) }
        }
        addAll(connectedHosts.keys)
        pairedHosts.forEach { add(it.hubId) }
    }
    return ids.map { id ->
        val host = connectedHosts[id]
        val active = hasActiveHubSession && !canReturnToWorkspace && id == workspaceOwnerId && hub?.id == id
        val phase = host?.phase ?: if (active) HostConnectionPhase.CONNECTED else HostConnectionPhase.OFFLINE
        val role = if (active) viewerRole else host?.viewerRole
        val capabilities = if (active) hubCapabilities else host?.capabilities.orEmpty()
        val browserState = if (active) activeBrowserState else host?.browserState
        val canManage = phase == HostConnectionPhase.CONNECTED && role == ViewerRole.OWNER
        val update = hubUpdateStateFor(id)
        // The Hub temporarily drops its connection while applying an upgrade.
        val updates = HUB_SELF_UPDATE_CAPABILITY in capabilities && role == ViewerRole.OWNER &&
            (canManage || update.isRestartingForUpgrade)
        SettingsHost(
            id, hostDisplayNameFor(id) ?: id, phase, canManage,
            browser = BROWSER_CAPABILITY in capabilities || browserState != null,
            updates = updates,
            updateAvailable = updates && (update.status?.hasUpdate == true || update.isRestartingForUpgrade),
        )
    }
}

/** Read-only projection for the existing host cards. Never installed in the workspace store. */
internal fun ConsoleUiState.forSettingsHost(id: String): ConsoleUiState {
    if (hasActiveHubSession && !canReturnToWorkspace && id == workspaceOwnerId && id == hub?.id) return this
    val host = connectedHosts[id]
    return copy(
        activeHostId = id, activeSessionHostId = id, topLevelWorkspaceHostId = id,
        hub = host?.hub, hubBrand = host?.brand, viewerRole = host?.viewerRole ?: ViewerRole.VIEWER,
        discoveredBaseUrl = host?.baseUrl.orEmpty(), hubFingerprint = host?.fingerprint,
        authUserName = host?.userName, hubProtocolVersion = host?.protocolVersion ?: 0,
        hubCapabilities = host?.capabilities.orEmpty(), connectedClients = host?.connectedClients.orEmpty(),
        engines = host?.engines.orEmpty(), providers = host?.providers.orEmpty(), browserState = host?.browserState,
    )
}

internal fun settingsDestinations(
    hosts: List<SettingsHost>,
    expandedId: String?,
    cliSupported: Boolean,
    query: String,
): List<SettingsDestination> = buildList {
    fun global(page: SettingsPage) {
        if (query.isEmpty() || page.matches(query)) add(SettingsDestination(page))
    }
    global(SettingsPage.GENERAL)
    global(SettingsPage.APPEARANCE)
    global(SettingsPage.NOTIFICATIONS)
    global(SettingsPage.SHORTCUTS)
    for (host in hosts) {
        for (page in host.pages) {
            if (query.isEmpty()) {
                if (page != SettingsPage.HOSTS && host.id != expandedId) continue
            } else if (!page.matchesPage(query, host.name)) continue
            add(SettingsDestination(page, host.id))
        }
    }
    if (cliSupported) global(SettingsPage.CLI)
    global(SettingsPage.UPDATES)
    global(SettingsPage.ABOUT)
}
