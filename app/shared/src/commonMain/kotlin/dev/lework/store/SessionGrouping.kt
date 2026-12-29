package dev.lework.store

import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.Workspace

enum class SidebarGroupingMode {
    PROJECT,
    TIME,
}

const val FALLBACK_PROJECT_GROUP_KEY = "__other_workspace__"
const val HOST_SECTION_KEY_PREFIX = "__host_section__::"
private const val HOME_PROJECT_GROUP_NAME = "~"

internal fun hostSectionCollapseKey(hostId: String): String =
    "$HOST_SECTION_KEY_PREFIX${hostId.trim()}"

data class SessionHostSection(
    val hostId: String,
    val displayName: String,
    val phase: HostConnectionPhase,
    val isLocalHost: Boolean = false,
    val isActiveHost: Boolean = false,
    val projectGroups: List<SessionProjectGroup>,
    val totalSessionCount: Int,
    val runningCount: Int,
    val waitingPermissionCount: Int,
    val unreadCount: Int = 0,
    val draftCount: Int = 0,
) {
    val collapseKey: String
        get() = hostSectionCollapseKey(hostId)

    val isOnline: Boolean
        get() = phase == HostConnectionPhase.CONNECTED
}

data class SessionProjectGroup(
    val key: String,
    val displayName: String,
    val fullPath: String,
    val compactPath: String,
    val isFallback: Boolean,
    val isPinnedProject: Boolean = false,
    val sessions: List<SessionMeta>,
    val latestUpdatedAt: Long,
    val runningCount: Int,
    val waitingPermissionCount: Int,
    val draftCount: Int,
    val unreadCount: Int = 0,
    val hostId: String = "",
    val hostDisplayName: String? = null,
    val topicBreakdown: ProjectTopicBreakdown? = null,
)

internal fun normalizeProjectPath(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val unified = trimmed.replace('\\', '/').replace(Regex("/+"), "/")
    if (unified == "/") return "/"
    return unified.trimEnd('/')
}

/**
 * Returns true only for empty paths, filesystem root (`/`), or a user's home root itself
 * (`~`, `/Users/<name>`, `/home/<name>`, `/data00/home/<name>`, `/root`, `C:/Users/<name>`).
 *
 * Concrete subdirectories directly under home (e.g. `~/Desktop`, `~/my-projects`, `~/work`,
 * `~/personal`) return false so sessions split strictly by their actual launch directory.
 */
internal fun isHomeOrRootProjectPath(normalizedPath: String): Boolean {
    if (normalizedPath.isEmpty() || normalizedPath == "/" || normalizedPath == "~") return true
    val parts = normalizedPath.trimStart('/').split('/').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return true
    if (parts.size == 1 && parts[0].equals("root", ignoreCase = true)) return true
    // Locate the home-root marker (`/Users/<name>`, `/home/<name>`, `C:/Users/<name>`, or mounted
    // variants such as `/data00/home/<name>`); only inspect the first few segments so deep project
    // paths containing a `users` or `home` directory remain unaffected.
    val homeIdx = parts.take(3).indexOfFirst {
        it.equals("users", ignoreCase = true) || it.equals("home", ignoreCase = true)
    }
    if (homeIdx >= 0) {
        val afterHome = parts.size - (homeIdx + 2) // segments below `<home>/<name>`
        if (afterHome <= 0) return true
    }
    return false
}

internal fun compactProjectDisplayPath(normalizedPath: String): String {
    if (normalizedPath.isEmpty()) return ""
    if (normalizedPath == "~" || normalizedPath == "/root") return "~"
    if (normalizedPath.startsWith("/root/")) return "~${normalizedPath.removePrefix("/root")}"
    val match = Regex("^(?:/[^/]+|[A-Za-z]:)?/(?:Users|home)/[^/]+(/.*)?$").matchEntire(normalizedPath)
    if (match != null) {
        val rest = match.groupValues.getOrNull(1).orEmpty()
        return if (rest.isEmpty()) "~" else "~$rest"
    }
    return normalizedPath
}

internal fun projectDirectoryShortLabel(rawPath: String, emptyFallback: String = "~"): String {
    val norm = normalizeProjectPath(rawPath)
    if (norm.isEmpty()) return emptyFallback
    if (isHomeOrRootProjectPath(norm)) return if (norm == "/") "/" else HOME_PROJECT_GROUP_NAME
    return norm.substringAfterLast('/').ifBlank { norm }
}

internal fun resolveSessionPrimaryProjectPath(session: SessionMeta): String {
    val raw = session.worktree?.baseRepoPath?.trim()?.takeIf { it.isNotEmpty() }
        ?: session.workspaces?.firstOrNull { it.isNotBlank() }?.trim()
        ?: session.cwd.trim()
    return normalizeProjectPath(raw)
}

internal fun resolveSessionProjectGroupKey(
    session: SessionMeta,
    knownProjectRoots: Set<String> = emptySet(),
): String {
    val normalized = resolveSessionPrimaryProjectPath(session)
    if (isHomeOrRootProjectPath(normalized)) {
        return FALLBACK_PROJECT_GROUP_KEY
    }
    // Keep exact launch directory per project so subdirectory sessions (e.g. `.../lework/hub`
    // or `~/my-projects`) form their own project group instead of being merged or swallowed.
    // (`knownProjectRoots` is preserved in the signature for API compatibility.)
    @Suppress("UNUSED_EXPRESSION")
    knownProjectRoots
    return normalized
}

internal fun collectKnownProjectRoots(
    sessions: List<SessionMeta>,
    workspaces: List<Workspace>,
): Set<String> {
    val out = LinkedHashSet<String>()
    for (ws in workspaces) {
        val norm = normalizeProjectPath(ws.path)
        if (!isHomeOrRootProjectPath(norm)) {
            out.add(norm)
        }
    }
    for (sess in sessions) {
        val norm = resolveSessionPrimaryProjectPath(sess)
        if (!isHomeOrRootProjectPath(norm)) {
            out.add(norm)
        }
    }
    return out
}

internal fun buildSessionProjectGroups(
    sessions: List<SessionMeta>,
    workspaces: List<Workspace> = emptyList(),
    topics: List<TopicSummary> = emptyList(),
    hasDraftForSession: (String) -> Boolean = { false },
    isUnreadForSession: (String) -> Boolean = { false },
    prioritizeActiveProjects: Boolean = true,
    includePinnedWorkspaces: Boolean = false,
    pinnedWorkspaceSearchQuery: String = "",
    includeArchivedTopics: Boolean = false,
    requireTopicMatchesFilter: Boolean = false,
): List<SessionProjectGroup> {
    if (topics.isNotEmpty()) {
        return buildProjectTopicBreakdowns(
            sessions = sessions,
            topics = topics,
            workspaces = workspaces,
            hasDraftForSession = hasDraftForSession,
            isUnreadForSession = isUnreadForSession,
            includeArchivedTopics = includeArchivedTopics,
            includePinnedWorkspaces = includePinnedWorkspaces,
            pinnedWorkspaceSearchQuery = pinnedWorkspaceSearchQuery,
            topicSearchQuery = pinnedWorkspaceSearchQuery,
            requireTopicMatchesFilter = requireTopicMatchesFilter,
        ).map { it.projectGroup }
    }
    val pinnedPaths = LinkedHashSet<String>()
    for (ws in workspaces) {
        if (!ws.pinned) continue
        val norm = normalizeProjectPath(ws.path)
        if (norm.isNotEmpty() && !isHomeOrRootProjectPath(norm)) {
            pinnedPaths.add(norm)
        }
    }
    if (sessions.isEmpty() && (!includePinnedWorkspaces || pinnedPaths.isEmpty())) {
        return emptyList()
    }
    val knownRoots = collectKnownProjectRoots(sessions, workspaces)
    val buckets = LinkedHashMap<String, MutableList<SessionMeta>>()
    for (sess in sessions) {
        val key = resolveSessionProjectGroupKey(sess, knownRoots)
        buckets.getOrPut(key) { mutableListOf() }.add(sess)
    }
    if (includePinnedWorkspaces && pinnedPaths.isNotEmpty()) {
        val q = pinnedWorkspaceSearchQuery.trim().lowercase()
        for (pinnedPath in pinnedPaths) {
            if (pinnedPath in buckets) continue
            if (q.isNotEmpty()) {
                val base = pinnedPath.substringAfterLast('/').lowercase()
                val compact = compactProjectDisplayPath(pinnedPath).lowercase()
                if (!base.contains(q) && !pinnedPath.lowercase().contains(q) && !compact.contains(q)) {
                    continue
                }
            }
            buckets[pinnedPath] = mutableListOf()
        }
    }
    if (buckets.isEmpty()) return emptyList()

    // Disambiguate colliding basenames across distinct project paths (e.g. `work/app` vs `personal/app`)
    val baseNameCounts = mutableMapOf<String, Int>()
    for (key in buckets.keys) {
        if (key == FALLBACK_PROJECT_GROUP_KEY) continue
        val base = key.substringAfterLast('/').lowercase()
        baseNameCounts[base] = (baseNameCounts[base] ?: 0) + 1
    }

    return buckets.entries.map { (key, list) ->
        val isFallback = key == FALLBACK_PROJECT_GROUP_KEY
        val isPinnedProject = !isFallback && key in pinnedPaths
        val sortedSessions = list.sortedWith(sidebarSessionComparator)
        val displayName = if (isFallback) {
            HOME_PROJECT_GROUP_NAME
        } else {
            val base = key.substringAfterLast('/').ifBlank { key }
            val count = baseNameCounts[base.lowercase()] ?: 0
            if (count > 1) {
                val parent = key.substringBeforeLast('/', "").substringAfterLast('/')
                if (parent.isNotBlank()) "$parent/$base" else base
            } else {
                base
            }
        }
        val runningCount = sortedSessions.count { it.state == SessionState.RUNNING }
        val waitingCount = sortedSessions.count { it.state == SessionState.WAITING_PERMISSION }
        val draftCount = sortedSessions.count { hasDraftForSession(it.id) }
        val unreadCount = sortedSessions.count {
            !it.archived &&
                it.state != SessionState.RUNNING &&
                it.state != SessionState.WAITING_PERMISSION &&
                isUnreadForSession(it.id)
        }
        SessionProjectGroup(
            key = key,
            displayName = displayName,
            fullPath = if (isFallback) "" else key,
            compactPath = if (isFallback) HOME_PROJECT_GROUP_NAME else compactProjectDisplayPath(key),
            isFallback = isFallback,
            isPinnedProject = isPinnedProject,
            sessions = sortedSessions,
            latestUpdatedAt = sortedSessions.maxOfOrNull { it.updatedAt } ?: 0L,
            runningCount = runningCount,
            waitingPermissionCount = waitingCount,
            draftCount = draftCount,
            unreadCount = unreadCount,
        )
    }.sortedWith(
        compareBy<SessionProjectGroup> { if (it.isFallback) 1 else 0 }
            // Stable, deterministic order: project positions never shift when sessions run / update.
            // (`prioritizeActiveProjects` is kept for API compatibility but intentionally ignored.)
            .thenBy { it.displayName.lowercase() }
            .thenBy { it.key },
    )
}

internal fun buildMultiHostSessionHostSections(
    hosts: List<HostConnectionState>,
    sessionsByHost: Map<String, List<SessionMeta>>,
    displayNameForHost: (HostConnectionState) -> String = { it.displayName },
    isLocalHost: (HostConnectionState) -> Boolean = { false },
    activeHostId: String? = null,
    hasDraftForSession: (hostId: String, sessionId: String) -> Boolean = { _, _ -> false },
    isUnreadForSession: (hostId: String, sessionId: String) -> Boolean = { _, _ -> false },
    prioritizeActiveProjects: Boolean = true,
    includePinnedWorkspaces: Boolean = false,
    pinnedWorkspaceSearchQuery: String = "",
    includeArchivedTopics: Boolean = false,
    requireTopicMatchesFilter: Boolean = false,
): List<SessionHostSection> {
    if (hosts.isEmpty()) return emptyList()
    // Deterministic, stable host block order (local host first, then alphabetical by display name):
    // clicking sessions on another host or background reconnects must never reorder host blocks.
    val orderedHosts = hosts.sortedWith(
        compareBy<HostConnectionState> { if (isLocalHost(it)) 0 else 1 }
            .thenBy { displayNameForHost(it).trim().lowercase() }
            .thenBy { it.hubId },
    )
    val sections = mutableListOf<SessionHostSection>()
    for (host in orderedHosts) {
        val resolvedName = displayNameForHost(host).trim().ifEmpty { host.displayName }
        val hostSessions = sessionsByHost[host.hubId].orEmpty()
        val perHostGroups = buildSessionProjectGroups(
            sessions = hostSessions,
            workspaces = host.workspaces,
            topics = host.topics,
            hasDraftForSession = { sid -> hasDraftForSession(host.hubId, sid) },
            isUnreadForSession = { sid -> isUnreadForSession(host.hubId, sid) },
            prioritizeActiveProjects = prioritizeActiveProjects,
            includePinnedWorkspaces = includePinnedWorkspaces,
            pinnedWorkspaceSearchQuery = pinnedWorkspaceSearchQuery,
            includeArchivedTopics = includeArchivedTopics,
            requireTopicMatchesFilter = requireTopicMatchesFilter,
        ).map { g ->
            g.copy(
                key = multiHostProjectGroupKey(host.hubId, g.key),
                hostId = host.hubId,
                hostDisplayName = resolvedName,
            )
        }
        if (perHostGroups.isEmpty()) continue
        sections.add(
            SessionHostSection(
                hostId = host.hubId,
                displayName = resolvedName,
                phase = host.phase,
                isLocalHost = isLocalHost(host),
                isActiveHost = activeHostId != null && host.hubId == activeHostId,
                projectGroups = perHostGroups,
                totalSessionCount = perHostGroups.sumOf { it.sessions.size },
                runningCount = perHostGroups.sumOf { it.runningCount },
                waitingPermissionCount = perHostGroups.sumOf { it.waitingPermissionCount },
                unreadCount = perHostGroups.sumOf { it.unreadCount },
                draftCount = perHostGroups.sumOf { it.draftCount },
            ),
        )
    }
    return sections
}

internal fun buildMultiHostSessionProjectGroups(
    hosts: List<HostConnectionState>,
    sessionsByHost: Map<String, List<SessionMeta>>,
    displayNameForHost: (HostConnectionState) -> String = { it.displayName },
    isLocalHost: (HostConnectionState) -> Boolean = { false },
    hasDraftForSession: (hostId: String, sessionId: String) -> Boolean = { _, _ -> false },
    isUnreadForSession: (hostId: String, sessionId: String) -> Boolean = { _, _ -> false },
    prioritizeActiveProjects: Boolean = true,
    includePinnedWorkspaces: Boolean = false,
    pinnedWorkspaceSearchQuery: String = "",
): List<SessionProjectGroup> = buildMultiHostSessionHostSections(
    hosts = hosts,
    sessionsByHost = sessionsByHost,
    displayNameForHost = displayNameForHost,
    isLocalHost = isLocalHost,
    hasDraftForSession = hasDraftForSession,
    isUnreadForSession = isUnreadForSession,
    prioritizeActiveProjects = prioritizeActiveProjects,
    includePinnedWorkspaces = includePinnedWorkspaces,
    pinnedWorkspaceSearchQuery = pinnedWorkspaceSearchQuery,
).flatMap { it.projectGroups }

internal fun sidebarSessionStatePriority(state: SessionState): Int = when (state) {
    SessionState.WAITING_PERMISSION -> 0
    SessionState.RUNNING -> 1
    else -> 2
}

/**
 * Returns a stable timestamp used to order sessions within the same state bucket.
 *
 * Active sessions (`RUNNING` / `WAITING_PERMISSION`) continuously advance `updatedAt` on the Hub
 * while streaming deltas or reading transcripts, and clicking a running session fetches a fresher
 * `updatedAt` than non-clicked running sessions. Ordering active sessions by their immutable
 * `createdAt` prevents sessions from jumping to the top on click, streaming, or refresh.
 */
internal fun sidebarSessionSortTimestamp(session: SessionMeta): Long = when {
    session.archived -> session.archivedAt ?: session.updatedAt
    session.state == SessionState.RUNNING || session.state == SessionState.WAITING_PERMISSION ->
        session.createdAt.takeIf { it > 0L } ?: session.updatedAt
    else -> session.updatedAt
}

internal val sidebarSessionComparator: Comparator<SessionMeta> =
    compareBy<SessionMeta> { sidebarSessionStatePriority(it.state) }
        .thenByDescending { sidebarSessionSortTimestamp(it) }
        .thenByDescending { it.createdAt }
        .thenBy { it.id }

internal val sidebarItemComparator: Comparator<SidebarSessionItem> =
    compareBy<SidebarSessionItem, SessionMeta>(sidebarSessionComparator) { it.session }
        .thenBy { it.compositeId }
