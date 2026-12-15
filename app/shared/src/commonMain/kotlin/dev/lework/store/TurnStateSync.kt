package dev.lework.store

import dev.lework.protocol.AgentEvent
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState

// Permission events may already belong to a newer turn on the other flow.
// Terminal prompts are synthetic and do not participate in sequence replay.
internal fun SessionTranscript.clearFinishedPermissions(meta: SessionMeta): SessionTranscript {
    if (!meta.state.isInactiveTurnState() || pendingPermissions.isEmpty()) return this
    val kept = pendingPermissions.filterNot {
        it.sessionId == meta.id && (it.seq <= meta.lastSeq || it.requestId.startsWith("tty_perm_"))
    }
    return if (kept.size == pendingPermissions.size) this else copy(pendingPermissions = kept)
}

// The session and event streams are collected separately. A live lifecycle
// event can repair a lost notification, but must never rewind newer metadata.
internal fun SessionMeta.applyTurnEvent(event: AgentEvent): SessionMeta {
    if (id != event.sessionId || event.seq <= lastSeq) return this
    val next = when (event) {
        is AgentEvent.SessionStateChanged -> event.state
        is AgentEvent.TurnDone -> SessionState.IDLE
        else -> return this
    }
    return copy(
        state = next,
        lastSeq = event.seq,
        updatedAt = maxOf(updatedAt, event.ts),
        turnStartedAt = if (next.isInactiveTurnState()) null else turnStartedAt ?: event.ts,
        liveStatusText = if (next == state && !next.isInactiveTurnState()) liveStatusText else null,
    )
}

// A restart can legitimately reset the sequence. Only protect updates that
// arrived while this RPC was outstanding, not the previous high-water mark.
internal fun SessionMeta.reconcileSnapshot(before: SessionMeta?, current: SessionMeta?): SessionMeta =
    if (current != null && current !== before && current.id == id &&
        current.lastSeq >= lastSeq && current.updatedAt >= updatedAt
    ) current else this

internal fun List<SessionMeta>.reconcileSnapshots(
    before: List<SessionMeta>,
    current: List<SessionMeta>,
): List<SessionMeta> {
    if (before === current) return this
    val original = before.associateBy { it.id }
    val latest = current.associateBy { it.id }
    return map { it.reconcileSnapshot(original[it.id], latest[it.id]) }
}
