@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.lework.transport

import dev.lework.security.HubTrust
import dev.lework.security.sha256
import dev.lework.security.toHex
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import platform.CoreFoundation.CFDataGetBytePtr
import platform.CoreFoundation.CFDataGetLength
import platform.CoreFoundation.CFRelease
import platform.Foundation.NSURLAuthenticationMethodServerTrust
import platform.Foundation.NSURLCredential
import platform.Foundation.NSURLSessionAuthChallengeCancelAuthenticationChallenge
import platform.Foundation.NSURLSessionAuthChallengePerformDefaultHandling
import platform.Foundation.NSURLSessionAuthChallengeUseCredential
import platform.Foundation.credentialForTrust
import platform.Foundation.serverTrust
import platform.Security.SecCertificateCopyData
import platform.Security.SecTrustGetCertificateAtIndex
import platform.Security.SecTrustRef

/** SHA-256 (hex) of the DER-encoded leaf certificate presented by the server. */
@Suppress("DEPRECATION")
private fun leafFingerprint(trust: SecTrustRef): String? {
    val cert = SecTrustGetCertificateAtIndex(trust, 0) ?: return null
    val data = SecCertificateCopyData(cert) ?: return null
    return try {
        val len = CFDataGetLength(data).toInt()
        val ptr = CFDataGetBytePtr(data) ?: return null
        sha256(ptr.reinterpret<ByteVar>().readBytes(len)).toHex()
    } finally {
        CFRelease(data)
    }
}

actual fun createHubHttpClient(pinnedOnly: Boolean): HttpClient = HttpClient(Darwin) {
    // Do NOT set Ktor software `pingIntervalMillis` on Darwin: `NSURLSessionWebSocketTask` consumes
    // incoming WebSocket Pong frames at the C layer without surfacing `Frame.Pong` to Ktor, which
    // would cause Ktor's software pinger to cancel the channel ("Channel was cancelled") after 2x interval!
    // Server-side `ws.ping()` from `hubd` already triggers native Darwin Pong keepalives automatically.
    // Match the Hub's 32 MiB limit on Darwin. OkHttp rejects a custom maxFrameSize.
    install(WebSockets) {
        maxFrameSize = 32L * 1024 * 1024
    }
    followRedirects = false
    engine {
        configureSession {
            // Embedded `tsnet` forwards every Tailscale peer over `127.0.0.1:<ephemeralPort>`;
            // raise Darwin's default 4-per-host limit so multi-node tailnets never queue behind offline peers.
            HTTPMaximumConnectionsPerHost = 32
        }
        handleChallenge { _, _, challenge, completionHandler ->
            val space = challenge.protectionSpace
            if (space.authenticationMethod != NSURLAuthenticationMethodServerTrust) {
                completionHandler(NSURLSessionAuthChallengePerformDefaultHandling, null)
                return@handleChallenge
            }
            val trust = space.serverTrust
            val fp = trust?.let { leafFingerprint(it) }
            if (trust == null || fp == null || (pinnedOnly && !HubTrust.isPinned(fp))) {
                // Unknown certificate on a token-carrying connection: abort the handshake.
                completionHandler(NSURLSessionAuthChallengeCancelAuthenticationChallenge, null)
                return@handleChallenge
            }
            HubTrust.recordObserved(space.host, space.port.toInt(), fp)
            // CA / hostname validation is replaced by SHA-256 certificate pinning (self-signed Hub cert).
            completionHandler(NSURLSessionAuthChallengeUseCredential, NSURLCredential.credentialForTrust(trust))
        }
    }
}
