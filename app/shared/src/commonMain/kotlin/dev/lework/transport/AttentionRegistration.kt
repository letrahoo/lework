package dev.lework.transport

import dev.lework.platform.AttentionEndpoint
import dev.lework.platform.logRuntimeEvent
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.ViewerRole
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun HubHelloResult.supportsClientAttention() =
    "client.attention.v1" in capabilities &&
        viewerRole != null &&
        viewerRole != ViewerRole.VIEWER

/** Owned by one authenticated socket. Closing a transient connection must not revoke APNs. */
internal class AttentionRegistration(
    private val send: suspend (String, JsonObject) -> Unit,
) {
    private var changes: Job? = null
    private var last: AttentionEndpoint? = null

    fun start(scope: CoroutineScope, endpoints: () -> Flow<AttentionEndpoint?>) {
        changes = scope.launch {
            try {
                endpoints().collect { endpoint ->
                    if (endpoint == last) return@collect
                    try {
                        if (endpoint == null) {
                            revoke()
                        } else {
                            // Track the attempt before sending: logout may race an in-flight ACK.
                            last = endpoint
                            send("client.registerAttention", endpoint.params())
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        // A rejected or timed-out registration must not swallow a later token refresh.
                        logRuntimeEvent("ATTENTION", "endpoint update unavailable; connection preserved")
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                logRuntimeEvent("ATTENTION", "registration unavailable; connection preserved")
            }
        }
    }

    /** No revoke on socket loss, route changes or app suspension. */
    fun socketClosed() { changes?.cancel() }

    /** Stop token refresh before revoking so a late OS callback cannot re-register this socket. */
    suspend fun userDisconnected() {
        changes?.cancelAndJoin()
        revoke()
    }

    private suspend fun revoke() {
        val endpoint = last ?: return
        send("client.unregisterAttention", buildJsonObject { endpoint.token?.let { put("token", it) } })
        last = null
    }
}
