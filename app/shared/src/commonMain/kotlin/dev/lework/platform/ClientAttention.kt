package dev.lework.platform

import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A non-null endpoint means the OS can actually present reminders on this device. */
internal data class AttentionEndpoint(
    val kind: String,
    val token: String? = null,
    val environment: String? = null,
    val foreground: Boolean? = null,
) {
    fun params() = buildJsonObject {
        put("kind", kind)
        token?.let { put("token", it) }
        foreground?.let { put("foreground", it) }
        environment?.let { put("environment", it) }
    }
}

/** Collected only after an owner handshake with a Hub that supports client attention. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal fun observeAttentionEndpoint(enabled: Flow<Boolean>, capabilities: Collection<String>): Flow<AttentionEndpoint?> =
    enabled.flatMapLatest { allowed ->
        when {
            !allowed -> flowOf(null)
            isDesktopPlatform() -> flowOf(AttentionEndpoint("desktop"))
            platformName().startsWith("Android") -> flowOf(AttentionEndpoint("android"))
            capabilities.none { it.startsWith("client.apns.") } -> flowOf(AttentionEndpoint("iosLocal"))
            else -> observeApnsEndpoint().combine(observeAppForeground()) { endpoint, foreground ->
                endpoint?.takeIf { "client.apns.${it.environment}" in capabilities }
                    ?.copy(foreground = foreground) ?: AttentionEndpoint("iosLocal")
            }
        }
    }

internal expect fun observeApnsEndpoint(): Flow<AttentionEndpoint?>
