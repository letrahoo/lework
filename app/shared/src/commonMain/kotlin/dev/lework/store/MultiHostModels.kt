package dev.lework.store

import dev.lework.platform.MobileTsnetStatus
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.AutomationDefinition
import dev.lework.protocol.AutomationRun
import dev.lework.protocol.BrowserStateResult
import dev.lework.protocol.ConnectedClientInfo
import dev.lework.protocol.EngineInfo
import dev.lework.protocol.HubBrand
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubUpdateStatus
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PortalItem
import dev.lework.protocol.ProviderInfo
import dev.lework.protocol.QuickActionSpec
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.SlaveInfo
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.ViewerRole
import dev.lework.protocol.Workspace

const val DESKTOP_MAX_CONCURRENT_HOSTS = 6
const val MOBILE_MAX_CONCURRENT_HOSTS = 2
const val DESKTOP_MAX_WARM_RUNNING_SESSIONS = 3
const val MAX_CACHED_TRANSCRIPTS_DESKTOP = 24
const val MAX_CACHED_TRANSCRIPTS_MOBILE = 8
const val STREAM_DELTA_BATCH_WINDOW_MS = 33L

enum class HostConnectionPhase {
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    OFFLINE,
}

/**
 * Immutable snapshot of one connected (or tracked) Lework Hub host inside the multi-host workspace.
 * Kept lightweight so the sidebar and cross-host router can project any host in 0ms without
 * reconnecting or discarding drafts.
 */
data class HostConnectionState(
    val hubId: String,
    val hub: HubInfo,
    val displayName: String,
    val baseUrl: String = "",
    val wsUrl: String = "",
    val fingerprint: String? = null,
    val userName: String = "Owner",
    val phase: HostConnectionPhase = HostConnectionPhase.CONNECTED,
    val lastError: String? = null,
    val slaves: List<SlaveInfo> = emptyList(),
    val engines: List<EngineInfo> = emptyList(),
    val providers: List<ProviderInfo> = emptyList(),
    val workspaces: List<Workspace> = emptyList(),
    val sessions: List<SessionMeta> = emptyList(),
    val topics: List<TopicSummary> = emptyList(),
    val automations: List<AutomationDefinition> = emptyList(),
    val automationRuns: List<AutomationRun> = emptyList(),
    val automationInboxCount: Int = 0,
    val automationRunningCount: Int = 0,
    val automationHostTimezone: String = "UTC",
    val automationSupported: Boolean = true,
    val protocolVersion: Int = PROTOCOL_VERSION,
    val capabilities: Set<String> = emptySet(),
    val connectedClients: List<ConnectedClientInfo> = emptyList(),
    val hubUpdateStatus: HubUpdateStatus? = null,
    val brand: HubBrand? = null,
    val viewerRole: ViewerRole = ViewerRole.OWNER,
    val portals: List<PortalItem> = emptyList(),
    val quickActions: List<QuickActionSpec> = emptyList(),
    val browserState: BrowserStateResult? = null,
    val lastConnectedAtMs: Long = 0L,
    val lastActivityAtMs: Long = 0L,
) {
    val isOnline: Boolean
        get() = phase == HostConnectionPhase.CONNECTED

    val runningSessionCount: Int
        get() = sessions.count {
            !it.archived && (it.state == SessionState.RUNNING || it.state == SessionState.WAITING_PERMISSION)
        }

    val waitingPermissionCount: Int
        get() = sessions.count { !it.archived && it.state == SessionState.WAITING_PERMISSION }

    fun isLocalHost(tsnetStatus: MobileTsnetStatus? = null): Boolean =
        isLocalHubHostEndpoint(baseUrl = baseUrl, tsnetStatus = tsnetStatus, hubId = hubId)
}

/**
 * Composite identifier preventing session ID / draft / transcript collisions across distinct Hub hosts.
 */
data class HostSessionKey(
    val hubId: String,
    val sessionId: String,
) {
    fun toStorageKey(): String = hostScopedKey(hubId, sessionId)
}

internal const val HOST_KEY_SEPARATOR = "::"

internal fun hostScopedKey(hubId: String?, rawKey: String): String {
    val cleanHost = hubId?.trim().orEmpty()
    if (cleanHost.isEmpty()) return rawKey
    if (rawKey.startsWith("$cleanHost$HOST_KEY_SEPARATOR")) return rawKey
    return "$cleanHost$HOST_KEY_SEPARATOR$rawKey"
}

internal fun parseHostScopedKey(storageKey: String): Pair<String?, String> {
    val idx = storageKey.indexOf(HOST_KEY_SEPARATOR)
    if (idx <= 0) return null to storageKey
    return storageKey.substring(0, idx) to storageKey.substring(idx + HOST_KEY_SEPARATOR.length)
}

internal fun multiHostProjectGroupKey(hostId: String, projectKey: String): String =
    hostScopedKey(hostId, projectKey)

/**
 * Sidebar row descriptor pairing a [SessionMeta] with its owning Hub host metadata so unified
 * multi-host lists can render compact host badges and route clicks in 0ms.
 */
data class SidebarSessionItem(
    val hostId: String,
    val hostDisplayName: String,
    val session: SessionMeta,
) {
    val compositeId: String
        get() = hostScopedKey(hostId, session.id)
}

/**
 * Bounded LRU tracker for cached [SessionTranscript] entries across hosts.
 * Keeps memory capped (24 on Desktop, 8 on Mobile) while strictly protecting the active session
 * and any sessions awaiting user permission from eviction.
 */
internal class TranscriptLruTracker(
    private val maxEntriesProvider: () -> Int,
) {
    private val order = LinkedHashSet<String>()

    fun touch(key: String) {
        order.remove(key)
        order.add(key)
    }

    fun remove(key: String) {
        order.remove(key)
    }

    fun clear() {
        order.clear()
    }

    fun size(): Int = order.size

    fun computeEvictions(protectedKeys: Set<String>): List<String> {
        val maxEntries = maxEntriesProvider().coerceAtLeast(1)
        if (order.size <= maxEntries) return emptyList()
        val evicted = mutableListOf<String>()
        val iter = order.iterator()
        while (order.size > maxEntries && iter.hasNext()) {
            val candidate = iter.next()
            if (candidate in protectedKeys) continue
            iter.remove()
            evicted.add(candidate)
        }
        return evicted
    }
}

/**
 * Leading-edge + trailing frame-coalescing batcher for high-frequency streaming deltas.
 * - First delta after >= [windowMs] flushes immediately (0ms TTFT and deterministic single-step tests).
 * - Rapid subsequent deltas within [windowMs] are coalesced into a single batch flush (<= ~30fps).
 * - Non-delta structural events (UserMessage, ToolCall, PermissionRequested, TurnDone, Error, etc.)
 *   always bypass batching and flush any queued deltas for that session first to preserve strict order.
 */
internal class DeltaThrottleController(
    private val windowMs: Long = STREAM_DELTA_BATCH_WINDOW_MS,
) {
    private val lastFlushMsByKey = mutableMapOf<String, Long>()
    private val lastMessageIdByKey = mutableMapOf<String, String>()
    private val pendingByKey = LinkedHashMap<String, MutableList<AgentEvent>>()

    fun isCoalescable(event: AgentEvent): Boolean =
        event is AgentEvent.AssistantDelta || event is AgentEvent.ReasoningDelta

    private fun deltaStreamKey(event: AgentEvent): String? = when (event) {
        is AgentEvent.AssistantDelta -> "a:${event.messageId}"
        is AgentEvent.ReasoningDelta -> "r:${event.messageId}"
        else -> null
    }

    /**
     * Records an incoming event. Returns events that must be applied immediately, or an empty list
     * if [event] was buffered for the next trailing flush.
     */
    fun accept(key: String, event: AgentEvent, nowMs: Long): List<AgentEvent> {
        if (!isCoalescable(event)) {
            val pending = pendingByKey.remove(key)
            // Structural events reset the leading-edge window so the first token of the next reply
            // always flushes with 0ms TTFT.
            lastFlushMsByKey.remove(key)
            lastMessageIdByKey.remove(key)
            return if (pending.isNullOrEmpty()) listOf(event) else pending + event
        }
        val streamKey = deltaStreamKey(event)
        val prevStreamKey = lastMessageIdByKey[key]
        val lastFlush = lastFlushMsByKey[key]
        val hasPending = !pendingByKey[key].isNullOrEmpty()
        if (streamKey != null && prevStreamKey != null && streamKey != prevStreamKey) {
            val pending = pendingByKey.remove(key)
            lastFlushMsByKey[key] = nowMs
            lastMessageIdByKey[key] = streamKey
            return if (pending.isNullOrEmpty()) listOf(event) else pending + event
        }
        if (!hasPending && (lastFlush == null || nowMs - lastFlush >= windowMs)) {
            lastFlushMsByKey[key] = nowMs
            if (streamKey != null) {
                lastMessageIdByKey[key] = streamKey
            }
            return listOf(event)
        }
        pendingByKey.getOrPut(key) { mutableListOf() }.add(event)
        return emptyList()
    }

    fun hasPending(): Boolean = pendingByKey.isNotEmpty()

    fun hasPendingFor(key: String): Boolean = !pendingByKey[key].isNullOrEmpty()

    fun resetWindowFor(key: String) {
        lastFlushMsByKey.remove(key)
        lastMessageIdByKey.remove(key)
    }

    fun drainFor(key: String, nowMs: Long): List<AgentEvent> {
        val list = pendingByKey.remove(key) ?: return emptyList()
        lastFlushMsByKey[key] = nowMs
        list.lastOrNull()?.let { deltaStreamKey(it) }?.let { lastMessageIdByKey[key] = it }
        return list
    }

    fun drainAll(nowMs: Long): Map<String, List<AgentEvent>> {
        if (pendingByKey.isEmpty()) return emptyMap()
        val snapshot = LinkedHashMap<String, List<AgentEvent>>(pendingByKey.size)
        for ((k, v) in pendingByKey) {
            val copy = v.toList()
            snapshot[k] = copy
            lastFlushMsByKey[k] = nowMs
            copy.lastOrNull()?.let { deltaStreamKey(it) }?.let { lastMessageIdByKey[k] = it }
        }
        pendingByKey.clear()
        return snapshot
    }

    fun clearFor(key: String) {
        pendingByKey.remove(key)
        lastFlushMsByKey.remove(key)
        lastMessageIdByKey.remove(key)
    }

    fun clearAll() {
        pendingByKey.clear()
        lastFlushMsByKey.clear()
        lastMessageIdByKey.clear()
    }
}
