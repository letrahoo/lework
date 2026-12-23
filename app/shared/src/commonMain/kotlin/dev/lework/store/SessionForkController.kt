package dev.lework.store

import dev.lework.platform.epochMillis
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.SESSION_MEMORY_FORK_CAPABILITY
import dev.lework.protocol.SessionForkParams
import dev.lework.protocol.SessionForkPreviewResult
import dev.lework.protocol.SessionForkResult
import dev.lework.protocol.SessionForkStrategy
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionUsageResult
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal const val SMART_NATIVE_FORK_CACHE_WINDOW_MS = 15L * 60L * 1000L
internal const val SMART_NATIVE_FORK_MAX_CONTEXT_PERCENT = 60.0
internal const val SMART_NATIVE_FORK_MAX_LAST_SEQ = 160

/**
 * Smart default strategy selector for lazy Fork drafts:
 * - Warm, healthy same-engine sessions with native fork support default to [SessionForkStrategy.NATIVE]
 *   (instant, zero compression latency, reuses engine Prompt/KV cache).
 * - Heavy/bloated contexts, cold/stale sessions (cache expired), or engines without native fork
 *   default to [SessionForkStrategy.MEMORY] (parallelized on-demand compression).
 */
internal fun resolveDefaultForkStrategy(
    targetSession: SessionMeta,
    nativeForkSupported: Boolean,
    sessionUsage: SessionUsageResult?,
    nowMs: Long = epochMillis(),
): SessionForkStrategy {
    if (!nativeForkSupported) return SessionForkStrategy.MEMORY

    val matchingUsage = sessionUsage?.takeIf { it.supported && it.sessionId == targetSession.id }
    if (matchingUsage != null && matchingUsage.contextPercent >= SMART_NATIVE_FORK_MAX_CONTEXT_PERCENT) {
        return SessionForkStrategy.MEMORY
    }

    if (targetSession.lastSeq >= SMART_NATIVE_FORK_MAX_LAST_SEQ) {
        return SessionForkStrategy.MEMORY
    }

    val ageMs = nowMs - targetSession.updatedAt
    if (targetSession.updatedAt > 0L && ageMs in 0L..SMART_NATIVE_FORK_CACHE_WINDOW_MS) {
        return SessionForkStrategy.NATIVE
    }

    return SessionForkStrategy.MEMORY
}

internal sealed interface ForkSessionPanel {
    val sessionId: String
    val hostId: String?
    val sourceTitle: String
    val sourceEngineId: String
    val focus: String

    data class Loading(
        override val sessionId: String,
        override val hostId: String?,
        override val sourceTitle: String,
        override val sourceEngineId: String,
        override val focus: String = "",
    ) : ForkSessionPanel

    data class Ready(
        override val sessionId: String,
        override val hostId: String?,
        override val sourceTitle: String,
        override val sourceEngineId: String,
        val preview: SessionForkPreviewResult,
        override val focus: String = "",
        val regenerating: Boolean = false,
        val creating: Boolean = false,
        val errorMessage: String? = null,
    ) : ForkSessionPanel

    data class Error(
        override val sessionId: String,
        override val hostId: String?,
        override val sourceTitle: String,
        override val sourceEngineId: String,
        override val focus: String = "",
        val message: String,
    ) : ForkSessionPanel
}

/**
 * Coordinates the two-step Memory-Compressed Session Fork flow:
 * 1. Preview & compress source session context memory (with optional goal/focus steering).
 * 2. Allow the user to inspect/edit the memory, pick target engine/title/strategy, and create the new session.
 */
internal class SessionForkController(
    private val scope: CoroutineScope,
    private val workspace: StateFlow<ConsoleUiState>,
    private val transportForHost: (String?) -> HubTransport,
    private val ensureConnected: suspend (String?) -> Unit,
    private val onForkCreated: (result: SessionForkResult, targetHostId: String?) -> Unit,
    private val onLegacyFork: (session: SessionMeta, hostId: String?, title: String?) -> Unit,
) {
    private val current = MutableStateFlow<ForkSessionPanel?>(null)
    val panel: StateFlow<ForkSessionPanel?> = current.asStateFlow()
    private var activeJob: Job? = null

    fun dismiss() {
        activeJob?.cancel()
        activeJob = null
        current.value = null
    }

    fun open(
        session: SessionMeta,
        hostId: String? = null,
        initialFocus: String? = null,
    ) {
        val state = workspace.value
        val resolvedHostId = hostId?.takeIf { it.isNotBlank() } ?: state.effectiveActiveHostId
        val caps = resolvedHostId?.let { state.connectedHosts[it]?.capabilities } ?: state.hubCapabilities
        if (SESSION_MEMORY_FORK_CAPABILITY !in caps) {
            onLegacyFork(session, resolvedHostId, initialFocus)
            return
        }
        val cleanFocus = initialFocus?.trim().orEmpty()
        loadPreview(
            sessionId = session.id,
            hostId = resolvedHostId,
            sourceTitle = session.title,
            sourceEngineId = session.engineId,
            focus = cleanFocus,
            keepExistingPreview = false,
        )
    }

    fun regenerate(focus: String) {
        val cur = current.value ?: return
        if (cur is ForkSessionPanel.Ready && cur.creating) return
        val cleanFocus = focus.trim()
        loadPreview(
            sessionId = cur.sessionId,
            hostId = cur.hostId,
            sourceTitle = cur.sourceTitle,
            sourceEngineId = cur.sourceEngineId,
            focus = cleanFocus,
            keepExistingPreview = cur is ForkSessionPanel.Ready,
        )
    }

    fun retry() {
        val cur = current.value ?: return
        loadPreview(
            sessionId = cur.sessionId,
            hostId = cur.hostId,
            sourceTitle = cur.sourceTitle,
            sourceEngineId = cur.sourceEngineId,
            focus = cur.focus,
            keepExistingPreview = false,
        )
    }

    private fun loadPreview(
        sessionId: String,
        hostId: String?,
        sourceTitle: String,
        sourceEngineId: String,
        focus: String,
        keepExistingPreview: Boolean,
    ) {
        activeJob?.cancel()
        val prevReady = current.value as? ForkSessionPanel.Ready
        current.value = if (keepExistingPreview && prevReady != null && prevReady.sessionId == sessionId) {
            prevReady.copy(focus = focus, regenerating = true, errorMessage = null)
        } else {
            ForkSessionPanel.Loading(
                sessionId = sessionId,
                hostId = hostId,
                sourceTitle = sourceTitle,
                sourceEngineId = sourceEngineId,
                focus = focus,
            )
        }

        activeJob = scope.launch {
            try {
                ensureConnected(hostId)
                val rpc = transportForHost(hostId)
                val preview = rpc.previewForkSession(
                    sessionId = sessionId,
                    focus = focus.takeIf { it.isNotEmpty() },
                )
                currentCoroutineContext().ensureActive()
                current.value = ForkSessionPanel.Ready(
                    sessionId = sessionId,
                    hostId = hostId,
                    sourceTitle = preview.sourceTitle.ifBlank { sourceTitle },
                    sourceEngineId = preview.sourceEngineId.ifBlank { sourceEngineId },
                    preview = preview,
                    focus = focus,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                val msg = formatForkError(t, fallback = "压缩会话记忆失败，请检查与主机的连接后重试。")
                if (keepExistingPreview && prevReady != null && prevReady.sessionId == sessionId) {
                    current.value = prevReady.copy(
                        focus = focus,
                        regenerating = false,
                        errorMessage = msg,
                    )
                } else {
                    current.value = ForkSessionPanel.Error(
                        sessionId = sessionId,
                        hostId = hostId,
                        sourceTitle = sourceTitle,
                        sourceEngineId = sourceEngineId,
                        focus = focus,
                        message = msg,
                    )
                }
            }
        }
    }

    fun submit(
        strategy: SessionForkStrategy,
        title: String?,
        memory: String?,
        focus: String?,
        engineId: String?,
        initialPrompt: String? = null,
    ) {
        val ready = current.value as? ForkSessionPanel.Ready ?: return
        if (ready.creating || ready.regenerating) return
        activeJob?.cancel()
        current.value = ready.copy(creating = true, errorMessage = null)

        val cleanTitle = title?.trim()?.takeIf { it.isNotEmpty() }
        val cleanFocus = focus?.trim()?.takeIf { it.isNotEmpty() }
        val cleanMemory = if (strategy == SessionForkStrategy.MEMORY) memory?.trim() else null
        val targetEngine = if (strategy == SessionForkStrategy.MEMORY) {
            engineId?.trim()?.takeIf { it.isNotEmpty() && it != ready.sourceEngineId }
        } else {
            null
        }
        val cleanInitialPrompt = if (strategy == SessionForkStrategy.MEMORY) {
            initialPrompt?.trim()?.takeIf { it.isNotEmpty() }
        } else {
            null
        }

        activeJob = scope.launch {
            try {
                ensureConnected(ready.hostId)
                val rpc = transportForHost(ready.hostId)
                val result = rpc.forkSession(
                    SessionForkParams(
                        sessionId = ready.sessionId,
                        title = cleanTitle,
                        strategy = strategy,
                        memory = cleanMemory,
                        focus = cleanFocus,
                        engineId = targetEngine,
                        initialPrompt = cleanInitialPrompt,
                    ),
                )
                currentCoroutineContext().ensureActive()
                current.value = null
                onForkCreated(result, ready.hostId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                currentCoroutineContext().ensureActive()
                current.value = ready.copy(
                    creating = false,
                    errorMessage = formatForkError(t, fallback = "创建分叉会话失败，请重试。"),
                )
            }
        }
    }

    private fun formatForkError(t: Throwable, fallback: String): String {
        val rpc = t as? RpcCallException
        return when (rpc?.code) {
            ErrorCode.UNAUTHORIZED -> rpc.message.ifBlank { "当前账号无权分叉到该引擎或工作区。" }
            ErrorCode.NOT_FOUND -> "找不到源会话，可能已被移除。"
            ErrorCode.CONFLICT -> rpc.message.ifBlank { "当前会话正在执行任务，请稍后再试。" }
            ErrorCode.METHOD_NOT_FOUND -> "当前 Lework Hub 版本暂不支持压缩记忆分叉，请先更新主机。"
            else -> t.message?.takeIf { it.isNotBlank() } ?: fallback
        }
    }
}
