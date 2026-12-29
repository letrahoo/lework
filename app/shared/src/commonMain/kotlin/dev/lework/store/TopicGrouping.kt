package dev.lework.store

import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicDecisionStatus
import dev.lework.protocol.TopicIntent
import dev.lework.protocol.TopicItemKind
import dev.lework.protocol.TopicItemPriority
import dev.lework.protocol.TopicItemStatus
import dev.lework.protocol.TopicRole
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.Workspace

data class TopicSidebarGroup(
    val topic: TopicSummary,
    val sessions: List<SessionMeta>,
    val latestUpdatedAt: Long = maxOf(topic.updatedAt, sessions.maxOfOrNull { it.updatedAt } ?: 0L),
    val runningCount: Int,
    val waitingPermissionCount: Int,
    val draftCount: Int,
    val unreadCount: Int,
    val hasConcurrentWriters: Boolean,
)

/**
 * First-class sibling entry inside a Project directory: a collapsible [TopicEntry] sits at the
 * exact same visual indentation and sorting level as a standalone [SessionEntry], ordered by
 * pinned-first then latest activity timestamp.
 */
sealed interface ProjectSidebarEntry {
    val stableKey: String
    val isPinned: Boolean
    val sortTimestamp: Long

    data class TopicEntry(val group: TopicSidebarGroup) : ProjectSidebarEntry {
        override val stableKey: String
            get() = "topic_${group.topic.id}"
        override val isPinned: Boolean
            get() = group.topic.pinned
        override val sortTimestamp: Long
            get() = group.latestUpdatedAt
    }

    data class SessionEntry(val session: SessionMeta) : ProjectSidebarEntry {
        override val stableKey: String
            get() = "sess_${session.id}"
        override val isPinned: Boolean
            get() = false
        override val sortTimestamp: Long
            get() = sidebarSessionSortTimestamp(session)
    }
}

data class ProjectTopicBreakdown(
    val projectGroup: SessionProjectGroup,
    val topics: List<TopicSidebarGroup>,
    val otherSessions: List<SessionMeta>,
    val collapsibleNoiseSessions: List<SessionMeta>,
    val entries: List<ProjectSidebarEntry> = buildSiblingEntries(topics, otherSessions),
) {
    val hasTopics: Boolean
        get() = topics.isNotEmpty()

    val totalP0Count: Int
        get() = topics.sumOf { it.topic.p0Count }

    val totalNeedsConfirmationCount: Int
        get() = topics.sumOf { it.topic.needsConfirmationCount }
}

internal fun topicCollapseKey(hostId: String?, topicId: String): String =
    hostScopedKey(hostId, "topic::$topicId")

internal fun topicRoleLabel(role: TopicRole?): String? = when (role) {
    TopicRole.MAIN -> "主线"
    TopicRole.DESIGN -> "方案"
    TopicRole.RESEARCH -> "调研"
    TopicRole.REVIEW -> "评审"
    TopicRole.DEBUG -> "排障"
    TopicRole.OPS -> "运维"
    null -> null
}

private val ROLE_MAIN_REGEX = Regex("主线|总控|全链路", RegexOption.IGNORE_CASE)
private val ROLE_REVIEW_REGEX = Regex("评审|审阅|代码审核|架构审核|安全评估|隔离性评估|code\\s*review|\\breview\\b|\\baudit\\b", RegexOption.IGNORE_CASE)
private val ROLE_DEBUG_REGEX = Regex("排障|排查|定位|报错|异常|崩溃|故障|超时|失败|\\b(403|404|500|502|503)\\b|\\bdebug\\b|bugfix|\\bcrash\\b|troubleshoot", RegexOption.IGNORE_CASE)
private val ROLE_DESIGN_REGEX = Regex("技术方案|架构方案|方案设计|设计方案|方案概览|方案校准|选型|\\brfc\\b|\\bspec\\b|\\bdesign\\b|画板|改造链路|原型", RegexOption.IGNORE_CASE)
private val ROLE_RESEARCH_REGEX = Regex("调研|研究|对比|原理|机制|分析|探索|\\bresearch\\b|\\binvestigate\\b|\\bbenchmark\\b|\\bopenapi\\b", RegexOption.IGNORE_CASE)
private val ROLE_OPS_REGEX = Regex("发布|上线|部署|运维|封网|回滚|灰度|\\bdeploy\\b|\\brelease\\b|\\brollout\\b|\\bops\\b", RegexOption.IGNORE_CASE)

/** Conservative client-side mirror of Hub `inferTopicRoleFromText` for instant UI suggestions. */
internal fun inferTopicRoleFromTitleHint(title: String): TopicRole? {
    val s = title.trim()
    if (s.isEmpty()) return null
    return when {
        ROLE_MAIN_REGEX.containsMatchIn(s) -> TopicRole.MAIN
        ROLE_REVIEW_REGEX.containsMatchIn(s) -> TopicRole.REVIEW
        ROLE_DEBUG_REGEX.containsMatchIn(s) -> TopicRole.DEBUG
        ROLE_DESIGN_REGEX.containsMatchIn(s) -> TopicRole.DESIGN
        ROLE_RESEARCH_REGEX.containsMatchIn(s) -> TopicRole.RESEARCH
        ROLE_OPS_REGEX.containsMatchIn(s) -> TopicRole.OPS
        else -> null
    }
}

internal fun topicIntentLabel(intent: TopicIntent): String = when (intent) {
    TopicIntent.CODING -> "开发"
    TopicIntent.DESIGN -> "方案"
    TopicIntent.REVIEW -> "评审"
    TopicIntent.DEBUG -> "排障"
    TopicIntent.VERIFY -> "验收"
    TopicIntent.GENERAL -> "通用"
}

internal fun topicItemStatusLabel(status: TopicItemStatus): String = when (status) {
    TopicItemStatus.NEEDS_CONFIRMATION -> "待确认"
    TopicItemStatus.IN_PROGRESS -> "进行中"
    TopicItemStatus.WAITING -> "等待中"
    TopicItemStatus.PENDING_VERIFY -> "待验收"
    TopicItemStatus.DONE -> "已完成"
}

internal fun topicItemPriorityLabel(priority: TopicItemPriority): String = when (priority) {
    TopicItemPriority.P0 -> "P0"
    TopicItemPriority.P1 -> "P1"
    TopicItemPriority.P2 -> "P2"
}

internal fun topicItemKindLabel(kind: TopicItemKind): String = when (kind) {
    TopicItemKind.RISK -> "风险"
    TopicItemKind.REQUIREMENT -> "诉求"
    TopicItemKind.DECISION -> "决策"
    TopicItemKind.FOLLOWUP -> "跟进"
    TopicItemKind.CLEANUP -> "清理"
    TopicItemKind.VERIFICATION -> "验收"
}

internal fun topicDecisionStatusLabel(status: TopicDecisionStatus): String = when (status) {
    TopicDecisionStatus.ACTIVE -> "已拍板"
    TopicDecisionStatus.NEEDS_CONFIRMATION -> "待确认"
    TopicDecisionStatus.SUPERSEDED -> "已取代"
}

private val NOISE_TITLE_PATTERNS = listOf(
    Regex("^simple connectivity test$", RegexOption.IGNORE_CASE),
    Regex("^query exact model id string$", RegexOption.IGNORE_CASE),
    Regex("^reply with (?:only:?)?\\s*ok$", RegexOption.IGNORE_CASE),
    Regex("^(?:模型测试|测试模型|连通性测试)$"),
)

/**
 * Identifies low-value probe / synthetic error / empty stub sessions that can be safely folded
 * into a collapsible "杂项" bucket without hiding any active, topic-bound, or multi-turn work.
 */
internal fun isCollapsibleNoiseSession(
    session: SessionMeta,
    hasDraft: Boolean = false,
): Boolean {
    if (session.archived || hasDraft) return false
    if (!session.topicId.isNullOrBlank()) return false
    if (session.state == SessionState.RUNNING || session.state == SessionState.WAITING_PERMISSION) {
        return false
    }
    if ((session.artifactCount ?: 0) > 0) return false
    val title = session.title.trim()
    if (session.model == "<synthetic>") return true
    if (NOISE_TITLE_PATTERNS.any { it.matches(title) }) return true
    if (session.lastSeq <= 1 && session.customTitle.isNullOrBlank() && session.forkedFrom != null) {
        return true
    }
    return false
}

/**
 * Resolves the effective project directory key for a session when Work Topics are active.
 *
 * Sessions explicitly bound to a Topic—or residing inside one of a Topic's `linkedWorkspaces`
 * (e.g. a sparse task worktree directory under a multi-repo home repo)—fold into the Topic's
 * `primaryWorkspace` so a single Topic is never split across multiple sidebar project nodes.
 */
private fun linkedTopicIndex(topics: List<TopicSummary>): Map<String, TopicSummary?> {
    val index = mutableMapOf<String, TopicSummary?>()
    for (topic in topics) {
        if (topic.status != TopicStatus.ACTIVE) continue
        for (linked in topic.linkedWorkspaces) {
            val path = normalizeProjectPath(linked)
            if (path.isEmpty() || isHomeOrRootProjectPath(path) || path == normalizeProjectPath(topic.primaryWorkspace)) continue
            // A null entry means multiple topics claim the same directory.
            index[path] = if (path !in index || index[path]?.id == topic.id) topic else null
        }
    }
    return index
}

private fun resolveEffectiveTopicForSession(
    session: SessionMeta,
    topicsById: Map<String, TopicSummary>,
    topicsByLinkedWorkspace: Map<String, TopicSummary?>,
): TopicSummary? {
    session.topicId?.trim()?.takeIf { it.isNotEmpty() }?.let { return topicsById[it] }
    if (session.topicExcluded == true || topicsByLinkedWorkspace.isEmpty()) return null
    var match: TopicSummary? = null
    val paths = listOfNotNull(session.cwd, session.worktree?.baseRepoPath) + session.workspaces.orEmpty()
    for (raw in paths) {
        val path = normalizeProjectPath(raw)
        if (path !in topicsByLinkedWorkspace) continue
        val candidate = topicsByLinkedWorkspace[path] ?: return null
        if (match != null && candidate.id != match.id) return null
        match = candidate
    }
    return match
}

internal fun resolveEffectiveTopicForSession(
    session: SessionMeta,
    topics: List<TopicSummary>,
    includeArchived: Boolean = true,
): TopicSummary? {
    val visible = if (includeArchived) topics else topics.filter { it.status == TopicStatus.ACTIVE }
    if (visible.isEmpty()) return null
    val byId = visible.associateBy { it.id }
    val byLinked = linkedTopicIndex(visible)
    return resolveEffectiveTopicForSession(session, byId, byLinked)
}

/**
 * Builds the unified sibling list of Topics and standalone Sessions inside a Project directory:
 * 1. Pinned Topics come first (sorted by latest activity desc).
 * 2. Remaining Topics and standalone Sessions are merged as equal peers, sorted strictly by
 *    latest activity timestamp descending (`updatedAt` for idle items, stable `createdAt` for
 *    actively streaming sessions, and `max(topic.updatedAt, child sessions' updatedAt)` for Topics).
 */
internal fun buildSiblingEntries(
    topics: List<TopicSidebarGroup>,
    otherSessions: List<SessionMeta>,
): List<ProjectSidebarEntry> {
    if (topics.isEmpty() && otherSessions.isEmpty()) return emptyList()
    val merged = ArrayList<ProjectSidebarEntry>(topics.size + otherSessions.size)
    for (t in topics) {
        merged.add(ProjectSidebarEntry.TopicEntry(t))
    }
    for (s in otherSessions) {
        merged.add(ProjectSidebarEntry.SessionEntry(s))
    }
    return merged.sortedWith(
        compareByDescending<ProjectSidebarEntry> { it.isPinned }
            .thenByDescending { it.sortTimestamp }
            .thenBy { it.stableKey },
    )
}

internal fun buildProjectTopicBreakdowns(
    sessions: List<SessionMeta>,
    topics: List<TopicSummary>,
    workspaces: List<Workspace> = emptyList(),
    hasDraftForSession: (String) -> Boolean = { false },
    isUnreadForSession: (String) -> Boolean = { false },
    includeArchivedTopics: Boolean = false,
    includePinnedWorkspaces: Boolean = false,
    pinnedWorkspaceSearchQuery: String = "",
    topicSearchQuery: String = "",
    requireTopicMatchesFilter: Boolean = false,
): List<ProjectTopicBreakdown> {
    val pinnedPaths = LinkedHashSet<String>()
    for (ws in workspaces) {
        if (!ws.pinned) continue
        val norm = normalizeProjectPath(ws.path)
        if (norm.isNotEmpty() && !isHomeOrRootProjectPath(norm)) {
            pinnedPaths.add(norm)
        }
    }

    val visibleTopics = topics.filter { includeArchivedTopics || it.status == TopicStatus.ACTIVE }
    val topicsById = visibleTopics.associateBy { it.id }
    val topicsByLinkedWorkspace = linkedTopicIndex(visibleTopics)

    // Re-key sessions belonging to a Topic onto that Topic's primaryWorkspace so cross-directory
    // worktrees stay grouped with their parent Project and Topic.
    val sessionsByProjectKey = LinkedHashMap<String, MutableList<SessionMeta>>()
    val resolvedTopicBySessionId = HashMap<String, TopicSummary>(sessions.size)
    for (sess in sessions) {
        val matchedTopic = resolveEffectiveTopicForSession(sess, topicsById, topicsByLinkedWorkspace)
        val projectKey = if (matchedTopic != null) {
            val normPrimary = normalizeProjectPath(matchedTopic.primaryWorkspace)
            if (isHomeOrRootProjectPath(normPrimary)) FALLBACK_PROJECT_GROUP_KEY else normPrimary
        } else {
            resolveSessionProjectGroupKey(sess)
        }
        if (matchedTopic != null) {
            resolvedTopicBySessionId[sess.id] = matchedTopic
        }
        sessionsByProjectKey.getOrPut(projectKey) { mutableListOf() }.add(sess)
    }

    // Ensure active Topics surface under their primaryWorkspace (when they match active filters
    // or have visible matching child sessions).
    val cleanTopicQuery = topicSearchQuery.trim().lowercase()
    val topicsByProjectKey = LinkedHashMap<String, MutableList<TopicSummary>>()
    for (topic in visibleTopics) {
        val normPrimary = normalizeProjectPath(topic.primaryWorkspace)
        val projectKey = if (isHomeOrRootProjectPath(normPrimary)) FALLBACK_PROJECT_GROUP_KEY else normPrimary
        val hasMatchingSession = sessionsByProjectKey[projectKey]?.any { resolvedTopicBySessionId[it.id]?.id == topic.id } == true
        val queryMatchesTopic = cleanTopicQuery.isEmpty() ||
            topic.title.lowercase().contains(cleanTopicQuery) ||
            topic.goal.orEmpty().lowercase().contains(cleanTopicQuery) ||
            normPrimary.lowercase().contains(cleanTopicQuery)
        val shouldIncludeTopic = if (requireTopicMatchesFilter) {
            hasMatchingSession
        } else {
            hasMatchingSession || queryMatchesTopic
        }
        if (!shouldIncludeTopic) continue
        topicsByProjectKey.getOrPut(projectKey) { mutableListOf() }.add(topic)
        sessionsByProjectKey.getOrPut(projectKey) { mutableListOf() }
    }

    if (includePinnedWorkspaces && pinnedPaths.isNotEmpty()) {
        val q = pinnedWorkspaceSearchQuery.trim().lowercase()
        for (pinnedPath in pinnedPaths) {
            if (pinnedPath in sessionsByProjectKey) continue
            if (q.isNotEmpty()) {
                val base = pinnedPath.substringAfterLast('/').lowercase()
                val compact = compactProjectDisplayPath(pinnedPath).lowercase()
                if (!base.contains(q) && !pinnedPath.lowercase().contains(q) && !compact.contains(q)) {
                    continue
                }
            }
            sessionsByProjectKey[pinnedPath] = mutableListOf()
        }
    }

    if (sessionsByProjectKey.isEmpty()) return emptyList()

    val baseNameCounts = mutableMapOf<String, Int>()
    for (key in sessionsByProjectKey.keys) {
        if (key == FALLBACK_PROJECT_GROUP_KEY) continue
        val base = key.substringAfterLast('/').lowercase()
        baseNameCounts[base] = (baseNameCounts[base] ?: 0) + 1
    }

    return sessionsByProjectKey.entries.map { (key, projectSessions) ->
        val isFallback = key == FALLBACK_PROJECT_GROUP_KEY
        val isPinnedProject = !isFallback && key in pinnedPaths
        val sortedAll = projectSessions.sortedWith(sidebarSessionComparator)
        val displayName = if (isFallback) {
            "~"
        } else {
            val base = key.substringAfterLast('/').ifBlank { key }
            if ((baseNameCounts[base.lowercase()] ?: 0) > 1) {
                val parent = key.substringBeforeLast('/', "").substringAfterLast('/')
                if (parent.isNotBlank()) "$parent/$base" else base
            } else {
                base
            }
        }

        val sessionsByTopicId = LinkedHashMap<String, MutableList<SessionMeta>>()
        val unassigned = mutableListOf<SessionMeta>()
        for (sess in sortedAll) {
            val matched = resolvedTopicBySessionId[sess.id]
            if (matched != null) {
                sessionsByTopicId.getOrPut(matched.id) { mutableListOf() }.add(sess)
            } else {
                unassigned.add(sess)
            }
        }

        val topicGroups = topicsByProjectKey[key].orEmpty()
            .map { topic ->
                val list = sessionsByTopicId[topic.id].orEmpty().sortedWith(sidebarSessionComparator)
                val running = list.count { it.state == SessionState.RUNNING }
                val waiting = list.count { it.state == SessionState.WAITING_PERMISSION }
                val drafts = list.count { hasDraftForSession(it.id) }
                val unread = list.count {
                    !it.archived &&
                        it.state != SessionState.RUNNING &&
                        it.state != SessionState.WAITING_PERMISSION &&
                        isUnreadForSession(it.id)
                }
                val latestTs = maxOf(
                    topic.updatedAt,
                    list.maxOfOrNull { sidebarSessionSortTimestamp(it) } ?: 0L,
                )
                TopicSidebarGroup(
                    topic = topic,
                    sessions = list,
                    latestUpdatedAt = latestTs,
                    runningCount = running,
                    waitingPermissionCount = waiting,
                    draftCount = drafts,
                    unreadCount = unread,
                    hasConcurrentWriters = (running + waiting) >= 2,
                )
            }
            .sortedWith(
                compareByDescending<TopicSidebarGroup> { it.topic.pinned }
                    .thenBy { if (it.topic.status == TopicStatus.ACTIVE) 0 else 1 }
                    .thenByDescending { it.latestUpdatedAt }
                    .thenBy { it.topic.title.lowercase() },
            )

        val noise = mutableListOf<SessionMeta>()
        val regularOthers = mutableListOf<SessionMeta>()
        for (sess in unassigned) {
            if (topicGroups.isNotEmpty() && isCollapsibleNoiseSession(sess, hasDraft = hasDraftForSession(sess.id))) {
                noise.add(sess)
            } else {
                regularOthers.add(sess)
            }
        }

        val siblingEntries = buildSiblingEntries(topicGroups, regularOthers)
        val orderedSessions = if (topicGroups.isEmpty()) {
            sortedAll
        } else {
            buildList(sortedAll.size) {
                for (entry in siblingEntries) {
                    when (entry) {
                        is ProjectSidebarEntry.TopicEntry -> addAll(entry.group.sessions)
                        is ProjectSidebarEntry.SessionEntry -> add(entry.session)
                    }
                }
                addAll(noise)
            }
        }

        val baseGroup = SessionProjectGroup(
            key = key,
            displayName = displayName,
            fullPath = if (isFallback) "" else key,
            compactPath = if (isFallback) "~" else compactProjectDisplayPath(key),
            isFallback = isFallback,
            isPinnedProject = isPinnedProject,
            sessions = orderedSessions,
            latestUpdatedAt = orderedSessions.maxOfOrNull { it.updatedAt }
                ?: topicGroups.maxOfOrNull { it.latestUpdatedAt }
                ?: 0L,
            runningCount = orderedSessions.count { it.state == SessionState.RUNNING },
            waitingPermissionCount = orderedSessions.count { it.state == SessionState.WAITING_PERMISSION },
            draftCount = orderedSessions.count { hasDraftForSession(it.id) },
            unreadCount = orderedSessions.count {
                !it.archived &&
                    it.state != SessionState.RUNNING &&
                    it.state != SessionState.WAITING_PERMISSION &&
                    isUnreadForSession(it.id)
            },
        )
        val breakdown = ProjectTopicBreakdown(
            projectGroup = baseGroup,
            topics = topicGroups,
            otherSessions = regularOthers,
            collapsibleNoiseSessions = noise,
            entries = siblingEntries,
        )
        breakdown.copy(
            projectGroup = baseGroup.copy(
                topicBreakdown = if (topicGroups.isNotEmpty()) breakdown else null,
            ),
        )
    }.sortedWith(
        compareBy<ProjectTopicBreakdown> { if (it.projectGroup.isFallback) 1 else 0 }
            .thenBy { it.projectGroup.displayName.lowercase() }
            .thenBy { it.projectGroup.key },
    )
}
