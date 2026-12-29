package dev.lework.store

import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.TopicRole
import dev.lework.protocol.TopicStatus
import dev.lework.protocol.TopicSummary

data class TopicSidebarGroup(
    val topic: TopicSummary,
    val sessions: List<SessionMeta>,
    val runningCount: Int,
    val waitingPermissionCount: Int,
    val draftCount: Int,
    val unreadCount: Int,
    val hasConcurrentWriters: Boolean,
)

data class ProjectTopicBreakdown(
    val projectGroup: SessionProjectGroup,
    val topics: List<TopicSidebarGroup>,
    val otherSessions: List<SessionMeta>,
    val collapsibleNoiseSessions: List<SessionMeta>,
) {
    val hasTopics: Boolean
        get() = topics.isNotEmpty()
}

internal fun topicRoleLabel(role: TopicRole?): String? = when (role) {
    TopicRole.MAIN -> "主线"
    TopicRole.DESIGN -> "方案"
    TopicRole.RESEARCH -> "调研"
    TopicRole.REVIEW -> "评审"
    TopicRole.DEBUG -> "排障"
    TopicRole.OPS -> "运维"
    null -> null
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
internal fun resolveEffectiveTopicForSession(
    session: SessionMeta,
    topicsById: Map<String, TopicSummary>,
    topicsByLinkedWorkspace: Map<String, TopicSummary>,
): TopicSummary? {
    val explicitId = session.topicId?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitId != null) {
        topicsById[explicitId]?.let { return it }
    }
    val primaryPath = resolveSessionPrimaryProjectPath(session)
    if (primaryPath.isNotEmpty()) {
        topicsByLinkedWorkspace[primaryPath]?.let { return it }
    }
    return null
}

internal fun buildProjectTopicBreakdowns(
    sessions: List<SessionMeta>,
    topics: List<TopicSummary>,
    hasDraftForSession: (String) -> Boolean = { false },
    isUnreadForSession: (String) -> Boolean = { false },
    includeArchivedTopics: Boolean = false,
): List<ProjectTopicBreakdown> {
    val visibleTopics = topics.filter { includeArchivedTopics || it.status == TopicStatus.ACTIVE }
    val topicsById = visibleTopics.associateBy { it.id }
    val topicsByLinkedWorkspace = LinkedHashMap<String, TopicSummary>()
    for (topic in visibleTopics) {
        for (linked in topic.linkedWorkspaces) {
            val norm = normalizeProjectPath(linked)
            if (norm.isNotEmpty() && !isHomeOrRootProjectPath(norm) && norm !in topicsByLinkedWorkspace) {
                topicsByLinkedWorkspace[norm] = topic
            }
        }
    }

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

    // Ensure active Topics without sessions yet still surface under their primaryWorkspace.
    val topicsByProjectKey = LinkedHashMap<String, MutableList<TopicSummary>>()
    for (topic in visibleTopics) {
        val normPrimary = normalizeProjectPath(topic.primaryWorkspace)
        val projectKey = if (isHomeOrRootProjectPath(normPrimary)) FALLBACK_PROJECT_GROUP_KEY else normPrimary
        topicsByProjectKey.getOrPut(projectKey) { mutableListOf() }.add(topic)
        sessionsByProjectKey.getOrPut(projectKey) { mutableListOf() }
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
                TopicSidebarGroup(
                    topic = topic,
                    sessions = list,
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
                    .thenByDescending { it.topic.p0Count }
                    .thenByDescending { it.topic.needsConfirmationCount }
                    .thenByDescending { it.topic.updatedAt }
                    .thenBy { it.topic.title.lowercase() },
            )

        val noise = mutableListOf<SessionMeta>()
        val regularOthers = mutableListOf<SessionMeta>()
        for (sess in unassigned) {
            if (isCollapsibleNoiseSession(sess, hasDraft = hasDraftForSession(sess.id))) {
                noise.add(sess)
            } else {
                regularOthers.add(sess)
            }
        }

        val group = SessionProjectGroup(
            key = key,
            displayName = displayName,
            fullPath = if (isFallback) "" else key,
            compactPath = if (isFallback) "~" else compactProjectDisplayPath(key),
            isFallback = isFallback,
            sessions = sortedAll,
            latestUpdatedAt = sortedAll.maxOfOrNull { it.updatedAt }
                ?: topicGroups.maxOfOrNull { it.topic.updatedAt }
                ?: 0L,
            runningCount = sortedAll.count { it.state == SessionState.RUNNING },
            waitingPermissionCount = sortedAll.count { it.state == SessionState.WAITING_PERMISSION },
            draftCount = sortedAll.count { hasDraftForSession(it.id) },
            unreadCount = sortedAll.count {
                !it.archived &&
                    it.state != SessionState.RUNNING &&
                    it.state != SessionState.WAITING_PERMISSION &&
                    isUnreadForSession(it.id)
            },
        )
        ProjectTopicBreakdown(
            projectGroup = group,
            topics = topicGroups,
            otherSessions = regularOthers,
            collapsibleNoiseSessions = noise,
        )
    }.sortedWith(
        compareBy<ProjectTopicBreakdown> { if (it.projectGroup.isFallback) 1 else 0 }
            .thenBy { it.projectGroup.displayName.lowercase() }
            .thenBy { it.projectGroup.key },
    )
}
