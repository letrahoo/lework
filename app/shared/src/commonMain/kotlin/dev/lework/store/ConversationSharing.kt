package dev.lework.store

import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.isDesktopPlatform
import dev.lework.platform.observeAppForeground
import dev.lework.platform.probeClipboardMetadata
import dev.lework.platform.readTextFromClipboard
import dev.lework.protocol.ShareCreateParams
import dev.lework.protocol.SharePreview
import dev.lework.protocol.SharePreviewParams
import dev.lework.protocol.ShareRef
import dev.lework.protocol.SharedConversation
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal const val SHARE_CAPABILITY = "feature.conversation-share.v1"
private const val SHARE_URI = "lework://share"
private const val MAX_CLIPBOARD_SHARE_SCAN_CHARS = 4096
private val shareIdPattern = Regex("[0-9a-f]{32}")
private val embeddedShareLinkPattern = Regex("lework://share\\?[^\\s<>\"'）)」】\\]}]+", RegexOption.IGNORE_CASE)
private val trailingLinkPunctuation = charArrayOf('.', ',', ';', ':', '!', '?', '。', '，', '；', '：', '！', '？')

internal fun isShareLink(raw: String) = raw.trimStart().startsWith(SHARE_URI, ignoreCase = true)

internal fun ShareRef.link() = "$SHARE_URI?hubId=${hubId.encodeURLParameter()}&id=$shareId"

internal data class DetectedClipboardShare(
    val rawLink: String,
    val ref: ShareRef,
)

internal fun parseShareLink(raw: String): ShareRef? {
    val uri = raw.trim()
    if (uri.length > 3200 || !uri.startsWith("$SHARE_URI?", ignoreCase = true) || '#' in uri) return null
    val fields = uri.substringAfter('?').split('&')
    if (fields.size != 2) return null
    val id = fields.singleOrNull { it.startsWith("id=") }?.substringAfter('=') ?: return null
    if (!shareIdPattern.matches(id)) return null
    val encoded = fields.singleOrNull { it.startsWith("hubId=") }?.substringAfter('=') ?: return null
    val hubId = runCatching { encoded.decodeURLQueryComponent() }.getOrNull() ?: return null
    if (hubId.isBlank() || hubId.length > 256 || hubId.any { it.isISOControl() } || hubId.encodeURLParameter() != encoded) return null
    return ShareRef(hubId, id)
}

internal fun extractClipboardShareCandidate(raw: String): DetectedClipboardShare? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty() || trimmed.length > MAX_CLIPBOARD_SHARE_SCAN_CHARS) return null
    parseShareLink(trimmed)?.let { return DetectedClipboardShare(trimmed, it) }
    val validMatches = embeddedShareLinkPattern.findAll(trimmed)
        .mapNotNull { match ->
            val cleaned = match.value.trimEnd(*trailingLinkPunctuation)
            parseShareLink(cleaned)?.let { ref -> DetectedClipboardShare(cleaned, ref) }
        }
        .distinctBy { it.ref }
        .toList()
    return validMatches.singleOrNull()
}

internal sealed interface SharePanel {
    data object Loading : SharePanel
    data class Preview(val source: SharePreviewParams, val data: SharePreview, val creating: Boolean = false) : SharePanel
    data class Snapshot(
        val ref: ShareRef,
        val data: SharedConversation,
        val revoking: Boolean = false,
        val copied: Boolean = false,
        val copyFailed: Boolean = false,
    ) : SharePanel
    data class Error(val message: String, val retry: (() -> Unit)? = null) : SharePanel
    data object Revoked : SharePanel
}

/** Separate from live transcripts: a share never switches hosts, selects a session, or subscribes. */
internal class ConversationSharing(
    private val scope: CoroutineScope,
    private val workspace: StateFlow<ConsoleUiState>,
    private val transportFor: (String) -> HubTransport?,
) {
    private val current = MutableStateFlow<SharePanel?>(null)
    val panel = current.asStateFlow()
    private val detected = MutableStateFlow<DetectedClipboardShare?>(null)
    val detectedClipboardShare = detected.asStateFlow()
    private var lastCheckedClipboardToken: String? = null
    private var lastSelfCopiedRef: ShareRef? = null
    private var lastHandledClipboardRef: ShareRef? = null
    private var lastDirectOpenedRef: ShareRef? = null
    private var lastDirectOpenedClipboardToken: String? = null
    private var task: Job? = null
    private var feedback: Job? = null

    fun dismiss() {
        task?.cancel()
        feedback?.cancel()
        current.value = null
    }

    fun clearDetectedClipboardShare() {
        detected.value = null
    }

    fun dismissDetectedClipboardShare() {
        detected.value?.let { lastHandledClipboardRef = it.ref }
        detected.value = null
    }

    fun confirmDetectedClipboardShare() {
        val hit = detected.value ?: return
        lastHandledClipboardRef = hit.ref
        detected.value = null
        openLink(hit.rawLink)
    }

    fun checkClipboardForShareLink() {
        if (isDesktopPlatform()) return
        val st = workspace.value
        if (!st.autoDetectClipboardShare || !st.hasEnteredWorkspace || st.pendingDeepLinkPairing != null) return
        if (current.value != null) return
        val probe = probeClipboardMetadata()
        if (!probe.readableNow) return
        val token = probe.changeToken
        if (token != null && token == lastCheckedClipboardToken) return
        if (probe.fromSelf) {
            if (token != null) lastCheckedClipboardToken = token
            return
        }
        if (!probe.hasText) {
            if (token != null) lastCheckedClipboardToken = token
            lastSelfCopiedRef = null
            lastHandledClipboardRef = null
            return
        }
        // Record the clipboard token before reading so an iOS 16+ system paste confirmation sheet
        // re-firing UIApplicationDidBecomeActive never loops on the same clipboard entry.
        if (token != null) lastCheckedClipboardToken = token
        val raw = runCatching { readTextFromClipboard() }.getOrNull().orEmpty()
        val hit = extractClipboardShareCandidate(raw)
        if (hit == null) {
            if (raw.isNotBlank()) {
                lastSelfCopiedRef = null
                lastHandledClipboardRef = null
            }
            return
        }
        if (hit.ref == lastSelfCopiedRef) return
        if (hit.ref == lastDirectOpenedRef && (token == null || token == lastDirectOpenedClipboardToken)) return
        if (token == null && hit.ref == lastHandledClipboardRef) return
        detected.value = hit
    }

    fun openLink(raw: String) {
        detected.value = null
        val ref = parseShareLink(raw)
        if (ref == null) {
            dismiss()
            current.value = SharePanel.Error("分享链接不完整，请重新复制完整链接。")
            return
        }
        lastDirectOpenedRef = ref
        lastDirectOpenedClipboardToken = probeClipboardMetadata().changeToken
        lastHandledClipboardRef = ref
        read(ref)
    }

    private fun read(ref: ShareRef): Unit = request(ref.hubId, retry = { read(ref) }) { rpc ->
        SharePanel.Snapshot(ref, rpc.readShare(ref))
    }

    fun preview(source: SharePreviewParams): Unit = request(source.hubId, retry = { preview(source) }) { rpc ->
        SharePanel.Preview(source, rpc.previewShare(source))
    }

    fun create(indexes: Set<Int>) {
        val p = current.value as? SharePanel.Preview ?: return
        if (p.creating || indexes.isEmpty() || indexes.any { it !in p.data.messages.indices }) return
        val source = p.source
        val selection = indexes.sorted()
        request(source.hubId, p.copy(creating = true), retry = { preview(source) }, copyAfterCreate = true) { rpc ->
            val created = rpc.createShare(ShareCreateParams(
                source.hubId, source.sessionId, p.data.throughSeq, p.data.revision, selection,
            ))
            SharePanel.Snapshot(
                ShareRef(source.hubId, created.shareId),
                SharedConversation(selection.map { p.data.messages[it] }, created.expiresAt, canRevoke = true),
            )
        }
    }

    fun copyLink() {
        val p = current.value as? SharePanel.Snapshot ?: return
        if (p.revoking) return
        val copied = copyTextToClipboard(p.ref.link())
        if (copied) {
            lastSelfCopiedRef = p.ref
            probeClipboardMetadata().changeToken?.let { lastCheckedClipboardToken = it }
        }
        current.value = p.copy(copied = copied, copyFailed = !copied)
        feedback?.cancel()
        if (copied) feedback = scope.launch {
            delay(1600)
            val active = current.value as? SharePanel.Snapshot ?: return@launch
            if (active.ref == p.ref) current.value = active.copy(copied = false)
        }
    }

    fun revoke() {
        val p = current.value as? SharePanel.Snapshot ?: return
        if (!p.data.canRevoke || p.revoking) return
        request(p.ref.hubId, p.copy(revoking = true), retry = { read(p.ref) }) { rpc ->
            rpc.revokeShare(p.ref)
            SharePanel.Revoked
        }
    }

    private fun ConsoleUiState.connected(hubId: String): Boolean {
        val host = connectedHosts[hubId] ?: return false
        if (!hasEnteredWorkspace || !host.isOnline || host.hub.id != hubId || host.hubId != hubId) return false
        return effectiveActiveHostId != hubId || connectionStatus == ConnectionStatus.CONNECTED
    }

    private fun request(
        hubId: String,
        pending: SharePanel = SharePanel.Loading,
        retry: () -> Unit,
        copyAfterCreate: Boolean = false,
        fetch: suspend (HubTransport) -> SharePanel,
    ) {
        task?.cancel()
        feedback?.cancel()
        current.value = pending
        task = scope.launch {
            // Cold starts may still be restoring a paired host in the background. Never dial a URL
            // from a link, pair automatically, or fall back to the foreground host's transport.
            val initial = workspace.value
            if (pending == SharePanel.Loading && !initial.connected(hubId) && initial.pairedHosts.any { it.hubId == hubId }) {
                withTimeoutOrNull(20_000) {
                    workspace.first { it.connected(hubId) || it.connectedHosts[hubId]?.phase == HostConnectionPhase.OFFLINE ||
                        (!it.hasEnteredWorkspace && it.connectionStatus in setOf(ConnectionStatus.ERROR, ConnectionStatus.NEEDS_AUTH)) }
                }
            }
            val state = workspace.value
            val rpc = if (state.connected(hubId)) transportFor(hubId) else null
            val hostName = state.hostDisplayNameFor(hubId)
            val offline = if (hostName == null) {
                SharePanel.Error("尚未连接分享所在的 Lework Hub 主机。请先在 Lework 中连接这台主机，再打开链接。")
            } else {
                SharePanel.Error("请先连接主机「$hostName」，再试一次。", retry)
            }
            if (rpc == null) {
                current.value = offline
                return@launch
            }
            if (SHARE_CAPABILITY !in state.connectedHosts.getValue(hubId).capabilities) {
                current.value = SharePanel.Error("这台主机尚不支持分享对话，请先更新 Lework Hub。", retry)
                return@launch
            }
            val result = try {
                fetch(rpc)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = when ((e as? RpcCallException)?.code) {
                    -32001 -> "当前账号无权执行此操作。"
                    -32002 -> "找不到这份分享或原会话，链接可能已撤销或已过期。"
                    -32003 -> e.message ?: "会话内容有变化，请重新预览。"
                    -32601 -> "请更新 Lework Hub 后再试。"
                    else -> "暂时无法完成操作，请检查与主机的连接后重试。"
                }
                SharePanel.Error(message, retry)
            }
            currentCoroutineContext().ensureActive()
            fun stillConnected() = workspace.value.connected(hubId) && transportFor(hubId) === rpc
            current.value = if (stillConnected()) result else offline
            if (result is SharePanel.Preview || result is SharePanel.Snapshot) {
                if (copyAfterCreate && observeAppForeground().value) copyLink()
                workspace.first { !stillConnected() }
                current.value = offline
            }
        }
    }
}
