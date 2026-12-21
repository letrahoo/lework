package dev.lework.store

import dev.lework.platform.*
import dev.lework.protocol.OAuthPollResponse
import dev.lework.protocol.OAuthStartResult
import dev.lework.protocol.ProtocolJson
import dev.lework.security.HubTrust
import dev.lework.security.isSafeExternalLink
import dev.lework.security.isTrustedOAuthUrl
import dev.lework.transport.HubTransport
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

@Serializable
private class StoredOAuthSession(
    val fingerprint: String,
    val provider: String,
    val name: String,
    val token: String,
)

internal fun clearRemovedOAuthSessions(previous: List<PairedHost>, next: List<PairedHost>) {
    for (host in previous) {
        if (next.none { it.hubId == host.hubId && it.fingerprint == host.fingerprint }) {
            saveMobileOAuthSession(host.hubId, null)
        }
    }
}

internal data class AccountHost(val id: String, val base: String, val fingerprint: String)

internal val ConsoleUiState.accountHost: AccountHost?
    get() {
        val id = hub?.id ?: return null
        if (!hasEnteredWorkspace || isFamilyMemberRole || effectiveActiveHostId != id || discoveredBaseUrl.isBlank()) return null
        val fp = pairedHosts.firstOrNull { it.hubId == id }?.fingerprint ?: return null
        return AccountHost(id, discoveredBaseUrl, fp)
    }

internal data class OAuthAccount(
    val provider: String,
    val label: String,
    val name: String? = null,
    val usedForConnection: Boolean = false,
    val message: String? = null,
)

/** Settings jobs are scoped to the visible host. Never replace its connection token or start host discovery. */
internal class MobileAccounts(
    private val state: MutableStateFlow<ConsoleUiState>,
    private val transport: (String) -> HubTransport,
) {
    private suspend fun checkTarget(target: AccountHost) {
        currentCoroutineContext().ensureActive()
        check(state.value.accountHost == target && target.fingerprint.length == 64)
        check(HubTrust.isPinned(target.fingerprint) && HubTrust.observedFor(target.base) == target.fingerprint)
    }

    suspend fun inspect(target: AccountHost): OAuthAccount? {
        val client = transport(target.id)
        val info = checkNotNull(client.probeDirectEndpoint(target.base, timeoutMs = 4_500L)).discover
        check(info.ok && info.hub.id == target.id)
        if (!info.oauthEnabled || info.isTailscaleAllowlisted) return null
        checkTarget(target)
        val provider = info.oauthProvider.orEmpty()
        val account = OAuthAccount(provider, info.oauthDisplayName?.takeIf { it.isNotBlank() } ?: "SSO")
        val saved = loadMobileOAuthSession(target.id)?.let {
            runCatching { ProtocolJson.decodeFromString(StoredOAuthSession.serializer(), it) }.getOrNull()
        }?.takeIf { it.provider == provider && it.fingerprint == target.fingerprint }
        // A workspace originally entered via OAuth already has a Hub-issued OAuth token.
        val primary = loadHostAccessToken(target.id)?.takeIf { it.startsWith("lework_oa.") }
        if (primary != null) {
            val active = client.checkOAuthSession(target.base, target.id, target.fingerprint, primary)
            checkTarget(target)
            if (active) {
                return account.copy(name = state.value.authUserName ?: "本人", usedForConnection = true)
            }
        }
        if (saved != null) {
            val active = client.checkOAuthSession(target.base, target.id, target.fingerprint, saved.token)
            checkTarget(target)
            if (active) return account.copy(name = saved.name)
            saveMobileOAuthSession(target.id, null)
        }
        return if (saved == null && primary == null) account else account.copy(message = "登录已失效，请重新登录")
    }

    suspend fun signIn(
        target: AccountHost,
        account: OAuthAccount,
        onChallenge: (OAuthStartResult) -> Unit,
    ): OAuthAccount {
        checkTarget(target)
        val client = transport(target.id)
        val challenge = client.startOAuthDeviceFlow(target.base)
        checkTarget(target)
        val url = challenge.appLaunchUrl.ifBlank { challenge.verifyUrl }
        check(isTrustedOAuthUrl(url, account.provider))
        onChallenge(challenge)
        if (observeAppForeground().value) openExternalUrl(url)
        val interval = challenge.interval.coerceIn(2, 60) * 1_000L
        val result = withTimeout(challenge.expiresIn.coerceIn(1, 900) * 1_000L) {
            var reply: OAuthPollResponse
            do {
                delay(interval)
                checkTarget(target)
                reply = client.pollOAuthDeviceFlow(target.base, challenge.sid)
                checkTarget(target)
            } while (reply.status == "pending")
            reply
        }
        when (result.status) {
            "forbidden" -> return account.copy(message = "此账号无权访问当前主机")
            "expired" -> return account.copy(message = "授权已过期，请重新登录")
            "ok" -> Unit
            else -> error("Unexpected OAuth status")
        }
        checkTarget(target)
        val token = checkNotNull(result.accessToken?.takeIf { it.isNotBlank() })
        val name = result.user?.name?.takeIf { it.isNotBlank() } ?: "本人"
        val session = StoredOAuthSession(target.fingerprint, account.provider, name, token)
        val encoded = ProtocolJson.encodeToString(StoredOAuthSession.serializer(), session)
        saveMobileOAuthSession(target.id, encoded)
        check(loadMobileOAuthSession(target.id) == encoded)
        return account.copy(name = name, message = null)
    }

    fun signOut(target: AccountHost) {
        if (state.value.accountHost == target) saveMobileOAuthSession(target.id, null)
    }

    suspend fun refreshTailscale() {
        if (!isMobileTsnetAvailable() || !loadSavedTsnetEnabled()) return
        val status = queryMobileTsnetStatus()
        currentCoroutineContext().ensureActive()
        state.update { it.copy(tsnetStatus = status) }
    }

    suspend fun signInTailscale() = withTimeout(300_000L) {
        check(isMobileTsnetAvailable())
        val controlUrl = loadSavedTsnetControlUrl()
        saveTsnetEnabled(true, controlUrl)
        var status = loginMobileTsnet(controlUrl)
        currentCoroutineContext().ensureActive()
        state.update { it.copy(tsnetStatus = status) }
        if (status.backendState == "Running") return@withTimeout
        val url = checkNotNull(status.authUrl?.takeIf { isSafeExternalLink(it) })
        if (observeAppForeground().value) openExternalUrl(url)
        while (status.backendState != "Running") {
            delay(2_000L)
            status = queryMobileTsnetStatus()
            currentCoroutineContext().ensureActive()
            state.update { it.copy(tsnetStatus = status) }
        }
    }
}
