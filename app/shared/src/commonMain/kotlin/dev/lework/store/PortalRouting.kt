package dev.lework.store

import dev.lework.platform.InAppPortalRequest
import dev.lework.platform.PortalProxyRulePayload
import dev.lework.protocol.PortalChannel
import dev.lework.protocol.PortalItem
import dev.lework.protocol.ViewerRole

/** The only handoff to the system browser is a same-origin, single-use login ticket. */
object EmbeddedPortalNavigation {
    private val ticket = Regex("[A-Za-z0-9_-]{43}")

    fun isAuthentication(entry: String, target: String): Boolean {
        parseHttpsAuthority(entry) ?: return false
        val origin = entry.take(8) + entry.drop(8).substringBefore('/').substringBefore('?').substringBefore('#')
        val prefix = "$origin/auth/begin?ticket="
        return target.startsWith(prefix) && ticket.matches(target.removePrefix(prefix))
    }
}

internal data class ParsedHttpsAuthority(
    val host: String,
    val port: Int,
)

/**
 * Parses an `https://` URL's host and port in pure Kotlin (`commonMain`-safe, no `java.net.*`).
 * Rejects userinfo (`@`), whitespace, non-HTTPS schemes, and invalid ports.
 */
internal fun parseHttpsAuthority(rawUrl: String): ParsedHttpsAuthority? {
    val trimmed = rawUrl.trim()
    if (!trimmed.startsWith("https://", ignoreCase = true)) return null
    val afterScheme = trimmed.substring(8)
    val authorityEnd = afterScheme.indexOfAny(charArrayOf('/', '?', '#')).let {
        if (it < 0) afterScheme.length else it
    }
    val authority = afterScheme.substring(0, authorityEnd).trim()
    if (authority.isEmpty() || '@' in authority || authority.any { it.isWhitespace() || it.code < 0x20 }) {
        return null
    }
    return parseHostPortToken(authority, defaultPort = 443)
}

internal fun parseHostPortToken(rawToken: String, defaultPort: Int = 443): ParsedHttpsAuthority? {
    val token = rawToken.trim()
    if (token.isEmpty() || '/' in token || '@' in token || token.any { it.isWhitespace() || it.code < 0x20 }) {
        return null
    }
    val hostRaw: String
    val port: Int
    if (token.startsWith('[')) {
        val closing = token.indexOf(']')
        if (closing <= 1) return null
        hostRaw = token.substring(1, closing)
        val rest = token.substring(closing + 1)
        port = when {
            rest.isEmpty() -> defaultPort
            rest.startsWith(':') -> rest.substring(1).toIntOrNull() ?: return null
            else -> return null
        }
    } else {
        val firstColon = token.indexOf(':')
        val lastColon = token.lastIndexOf(':')
        if (firstColon > 0 && firstColon == lastColon) {
            hostRaw = token.substring(0, firstColon)
            port = token.substring(firstColon + 1).toIntOrNull() ?: return null
        } else if (firstColon < 0) {
            hostRaw = token
            port = defaultPort
        } else {
            return null
        }
    }

    if (port !in 1..65535) return null
    val normalizedHost = normalizeSafePortalHost(hostRaw) ?: return null
    return ParsedHttpsAuthority(host = normalizedHost, port = port)
}

internal fun normalizeSafePortalHost(rawHost: String): String? {
    val clean = rawHost.trim().trimStart('[').trimEnd(']').trimEnd('.').lowercase()
    if (clean.isEmpty() || clean.length > 253) return null
    if (clean == "localhost" || clean.endsWith(".localhost")) return null
    if (clean == "127.0.0.1" || clean == "::1" || clean.startsWith("127.")) return null
    for (ch in clean) {
        val valid = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '.' || ch == '-' || ch == ':'
        if (!valid) return null
    }
    return clean
}

/**
 * Builds deduplicated loopback HTTP CONNECT proxy rules for opening [item] via embedded `tsnet`.
 * Includes the target portal's host/port, its declared `companionHosts` (e.g., internal SSO IdP),
 * and sibling `tailnet` portals from the same Hub so cross-links between internal apps work seamlessly.
 */
internal fun buildPortalProxyRules(
    item: PortalItem,
    siblingPortals: List<PortalItem>,
): List<PortalProxyRulePayload> {
    val ordered = LinkedHashMap<Pair<String, Int>, PortalProxyRulePayload>()

    fun addPortalRules(portal: PortalItem) {
        if (portal.channel != PortalChannel.TAILNET) return
        val authority = parseHttpsAuthority(portal.url) ?: return
        val dialHost = portal.tailnetDialHost?.let(::normalizeSafePortalHost)
        val primaryKey = authority.host to authority.port
        if (primaryKey !in ordered) {
            ordered[primaryKey] = PortalProxyRulePayload(
                host = authority.host,
                port = authority.port,
                dialHost = dialHost,
            )
        }
        if (portal.embeddedOnly) return
        for (rawCompanion in portal.companionHosts) {
            val comp = parseHostPortToken(rawCompanion, defaultPort = 443) ?: continue
            val key = comp.host to comp.port
            if (key !in ordered) {
                ordered[key] = PortalProxyRulePayload(
                    host = comp.host,
                    port = comp.port,
                    dialHost = dialHost,
                )
            }
        }
    }

    addPortalRules(item)
    for (sibling in siblingPortals) {
        if (!item.embeddedOnly && !sibling.embeddedOnly && sibling.id != item.id) {
            addPortalRules(sibling)
        }
    }
    return ordered.values.toList()
}

internal fun buildInAppPortalRequest(
    item: PortalItem,
    siblingPortals: List<PortalItem>,
    viewerRole: ViewerRole = ViewerRole.OWNER,
): InAppPortalRequest? {
    val cleanUrl = item.url.trim()
    parseHttpsAuthority(cleanUrl) ?: return null
    val useTailnetProxy = item.channel == PortalChannel.TAILNET
    val rules = if (useTailnetProxy) {
        buildPortalProxyRules(item = item, siblingPortals = siblingPortals)
    } else {
        emptyList()
    }
    return InAppPortalRequest(
        portalId = item.id,
        title = item.title.trim().ifEmpty { item.id },
        url = cleanUrl,
        useTailnetProxy = useTailnetProxy,
        proxyRules = rules,
        embeddedOnly = item.embeddedOnly,
        healthArchive = if (viewerRole == ViewerRole.OWNER) item.healthArchive else null,
    )
}
