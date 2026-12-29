package dev.lework.store

import dev.lework.protocol.AgentEvent
import dev.lework.protocol.AutomationRunUpdatedNotification
import dev.lework.protocol.AutomationUpdatedNotification
import dev.lework.protocol.BrowserStateResult
import dev.lework.protocol.HubUpdateStatus
import dev.lework.protocol.NotificationAlert
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.TopicSummary
import dev.lework.protocol.Workspace
import dev.lework.transport.HubTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Manages concurrent [HubTransport] connections and their scoped collector jobs across multiple
 * Lework Hub hosts. Each host runs isolated event/session/disconnect listeners tagged with its
 * [hubId] so background hosts never interfere with the active workspace.
 */
internal class MultiHostConnectionPool(
    private val scope: CoroutineScope,
    private val createTransport: (CoroutineScope) -> HubTransport,
) {
    interface Listener {
        fun onHostEvent(hubId: String, event: AgentEvent)
        suspend fun onHostAlert(hubId: String, alert: NotificationAlert) = Unit
        fun onHostSessionUpdated(hubId: String, session: SessionMeta)
        fun onHostAutomationUpdated(hubId: String, notification: AutomationUpdatedNotification)
        fun onHostAutomationRunUpdated(hubId: String, notification: AutomationRunUpdatedNotification)
        fun onHostWorkspacesUpdated(hubId: String, workspaces: List<Workspace>)
        fun onHostTopicsUpdated(hubId: String, topics: List<TopicSummary>) = Unit
        fun onHostHubUpdateChanged(hubId: String, status: HubUpdateStatus)
        fun onHostBrowserUpdated(hubId: String, state: BrowserStateResult) = Unit
        fun onHostDisconnected(hubId: String, reason: String)
    }

    internal class ManagedSlot(
        val hubId: String,
        val transport: HubTransport,
        val isPrimaryInjected: Boolean,
    ) {
        var collectorJob: Job? = null
        var reconnectJob: Job? = null
        var reconnectAttempts: Int = 0
        var lastAccessMs: Long = 0L
        val subscribedSessionIds: MutableSet<String> = LinkedHashSet()
    }

    private val slots = LinkedHashMap<String, ManagedSlot>()
    private var listener: Listener? = null

    fun setListener(listener: Listener) {
        this.listener = listener
    }

    fun slotFor(hubId: String): ManagedSlot? = slots[hubId]

    fun transportFor(hubId: String): HubTransport? = slots[hubId]?.transport

    fun allHubIds(): Set<String> = slots.keys.toSet()

    fun allSlots(): List<ManagedSlot> = slots.values.toList()

    fun size(): Int = slots.size

    fun registerExisting(
        hubId: String,
        transport: HubTransport,
        isPrimaryInjected: Boolean,
        nowMs: Long,
    ): ManagedSlot {
        val existingBySameTransport = slots.entries.firstOrNull { it.value.transport === transport }
        if (existingBySameTransport != null && existingBySameTransport.key != hubId) {
            val moved = slots.remove(existingBySameTransport.key)
            moved?.collectorJob?.cancel()
            moved?.reconnectJob?.cancel()
        }
        val existing = slots[hubId]
        if (existing != null && existing.transport === transport) {
            existing.lastAccessMs = nowMs
            if (existing.collectorJob?.isActive != true) {
                startCollectors(existing)
            }
            return existing
        }
        if (existing != null) {
            existing.collectorJob?.cancel()
            existing.reconnectJob?.cancel()
            val oldTransport = existing.transport
            if (!existing.isPrimaryInjected) {
                scope.launch { runCatching { oldTransport.disconnect() } }
            }
        }
        val slot = ManagedSlot(
            hubId = hubId,
            transport = transport,
            isPrimaryInjected = isPrimaryInjected,
        ).also {
            it.lastAccessMs = nowMs
        }
        slots[hubId] = slot
        startCollectors(slot)
        return slot
    }

    fun getOrCreateTransport(hubId: String, nowMs: Long): ManagedSlot {
        slots[hubId]?.let { existing ->
            existing.lastAccessMs = nowMs
            if (existing.collectorJob?.isActive != true) {
                startCollectors(existing)
            }
            return existing
        }
        val transport = createTransport(scope)
        val slot = ManagedSlot(
            hubId = hubId,
            transport = transport,
            isPrimaryInjected = false,
        ).also {
            it.lastAccessMs = nowMs
        }
        slots[hubId] = slot
        startCollectors(slot)
        return slot
    }

    fun touch(hubId: String, nowMs: Long) {
        slots[hubId]?.lastAccessMs = nowMs
    }

    fun resetReconnectBackoff(hubId: String) {
        slots[hubId]?.let {
            it.reconnectAttempts = 0
            it.reconnectJob?.cancel()
            it.reconnectJob = null
        }
    }

    fun nextReconnectDelayMs(hubId: String, keepLooking: Boolean = false): Long? {
        val slot = slots[hubId] ?: return null
        val delays = longArrayOf(3_000L, 6_000L, 15_000L, 30_000L, 60_000L)
        val idx = slot.reconnectAttempts
        if (idx >= delays.size) return if (keepLooking) delays.last() else null
        slot.reconnectAttempts = idx + 1
        return delays[idx]
    }

    fun setReconnectJob(hubId: String, job: Job?) {
        val slot = slots[hubId] ?: return
        slot.reconnectJob?.cancel()
        slot.reconnectJob = job
    }

    fun markSubscribed(hubId: String, sessionId: String) {
        slots[hubId]?.subscribedSessionIds?.add(sessionId)
    }

    fun markUnsubscribed(hubId: String, sessionId: String) {
        slots[hubId]?.subscribedSessionIds?.remove(sessionId)
    }

    fun clearSubscriptions(hubId: String): List<String> {
        val slot = slots[hubId] ?: return emptyList()
        val copy = slot.subscribedSessionIds.toList()
        slot.subscribedSessionIds.clear()
        return copy
    }

    fun releaseExcessHosts(maxHosts: Int, protectedHubIds: Set<String>): List<String> {
        if (slots.size <= maxHosts) return emptyList()
        val evictCandidates = slots.values
            .filter { it.hubId !in protectedHubIds && !it.isPrimaryInjected }
            .sortedBy { it.lastAccessMs }
        val evicted = mutableListOf<String>()
        var currentCount = slots.size
        for (slot in evictCandidates) {
            if (currentCount <= maxHosts) break
            removeAndDisconnect(slot.hubId)
            evicted.add(slot.hubId)
            currentCount--
        }
        return evicted
    }

    fun removeAndDisconnect(hubId: String, forgetAttention: Boolean = false) {
        val slot = slots.remove(hubId) ?: return
        slot.collectorJob?.cancel()
        slot.reconnectJob?.cancel()
        slot.subscribedSessionIds.clear()
        scope.launch {
            if (forgetAttention) runCatching { slot.transport.unregisterAttention() }
            runCatching { slot.transport.disconnect() }
        }
    }

    suspend fun disconnectAll() {
        val all = slots.values.toList()
        slots.clear()
        for (slot in all) {
            slot.collectorJob?.cancel()
            slot.reconnectJob?.cancel()
            slot.subscribedSessionIds.clear()
            runCatching { slot.transport.unregisterAttention() }
            runCatching { slot.transport.disconnect() }
        }
    }

    private fun startCollectors(slot: ManagedSlot) {
        slot.collectorJob?.cancel()
        val hubId = slot.hubId
        val transport = slot.transport
        slot.collectorJob = scope.launch {
            launch {
                transport.events.collect { ev ->
                    listener?.onHostEvent(hubId, ev)
                }
            }
            launch {
                transport.alerts.collect { alert ->
                    listener?.onHostAlert(hubId, alert)
                }
            }
            launch {
                transport.sessionUpdates.collect { meta ->
                    listener?.onHostSessionUpdated(hubId, meta)
                }
            }
            launch {
                transport.automationUpdates.collect { note ->
                    listener?.onHostAutomationUpdated(hubId, note)
                }
            }
            launch {
                transport.automationRunUpdates.collect { note ->
                    listener?.onHostAutomationRunUpdated(hubId, note)
                }
            }
            launch {
                transport.workspaceUpdates.collect { workspaces ->
                    listener?.onHostWorkspacesUpdated(hubId, workspaces)
                }
            }
            launch {
                transport.topicUpdates.collect { topics ->
                    listener?.onHostTopicsUpdated(hubId, topics)
                }
            }
            launch {
                transport.hubUpdateChanges.collect { status ->
                    listener?.onHostHubUpdateChanged(hubId, status)
                }
            }
            launch {
                transport.browserUpdates.collect { browserState ->
                    listener?.onHostBrowserUpdated(hubId, browserState)
                }
            }
            launch {
                transport.disconnected.collect { reason ->
                    listener?.onHostDisconnected(hubId, reason)
                }
            }
        }
    }
}
