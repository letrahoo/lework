package dev.lework

import dev.lework.platform.AttentionEndpoint
import dev.lework.protocol.*
import dev.lework.transport.AttentionRegistration
import dev.lework.transport.supportsClientAttention
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class ClientAttentionTest {
    @Test fun capabilityAndSupportedRoleAreRequired() {
        val hello = HubHelloResult(PROTOCOL_VERSION, HubInfo("h", "Host", HubRole.STANDALONE, PlatformType.DARWIN, "1"), listOf("client.attention.v1"), viewerRole = ViewerRole.OWNER)
        assertTrue(hello.supportsClientAttention())
        assertTrue(hello.copy(viewerRole = ViewerRole.FAMILY_MEMBER).supportsClientAttention())
        assertTrue(hello.copy(viewerRole = ViewerRole.MEMBER).supportsClientAttention())
        assertFalse(hello.copy(capabilities = emptyList()).supportsClientAttention())
        assertFalse(hello.copy(capabilities = emptyList(), viewerRole = ViewerRole.FAMILY_MEMBER).supportsClientAttention())
        for (role in listOf(null, ViewerRole.VIEWER)) {
            assertFalse(hello.copy(viewerRole = role).supportsClientAttention())
        }
    }

    @Test fun delayedAndRotatedTokenRegisterOnlyOnLiveAuthenticatedSocket() = runTest {
        val endpoints = MutableStateFlow<AttentionEndpoint?>(null)
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val socket = AttentionRegistration { method, params -> calls.add(method to params) }
        socket.start(backgroundScope) { endpoints }
        runCurrent()
        assertTrue(calls.isEmpty())
        val first = AttentionEndpoint("ios", "aa", "sandbox")
        val next = first.copy(token = "bb")
        endpoints.value = first; runCurrent()
        endpoints.value = next; runCurrent()
        endpoints.value = next; runCurrent()
        socket.userDisconnected()
        endpoints.value = first; runCurrent()
        assertEquals(listOf("client.registerAttention", "client.registerAttention", "client.unregisterAttention"), calls.map { it.first })
        assertEquals("""{"kind":"ios","token":"aa","environment":"sandbox"}""", calls[0].second.toString())
        assertEquals(next.params(), calls[1].second)
        assertEquals("""{"token":"bb"}""", calls.last().second.toString())
    }

    @Test fun transientCloseKeepsFallbackAndReconnectReplaysCurrentEndpoint() = runTest {
        val endpoint = MutableStateFlow<AttentionEndpoint?>(AttentionEndpoint("ios", "ab", "production"))
        val calls = mutableListOf<String>()
        fun open() = AttentionRegistration { method, _ -> calls.add(method) }.also { it.start(backgroundScope) { endpoint } }
        val first = open(); runCurrent(); first.socketClosed()
        val second = open(); runCurrent()
        assertEquals(listOf("client.registerAttention", "client.registerAttention"), calls)
        endpoint.value = null; runCurrent(); second.userDisconnected()
        assertEquals("client.unregisterAttention", calls[2]); assertEquals(3, calls.size)
    }

    @Test fun rejectedRegistrationDoesNotPreventALaterTokenRefresh() = runTest {
        val initial = AttentionEndpoint("ios", "aa", "sandbox")
        val endpoint = MutableStateFlow(initial)
        val calls = mutableListOf<JsonObject>()
        val socket = AttentionRegistration { _, params ->
            calls.add(params)
            if (calls.size == 1) error("Rejected")
        }
        socket.start(backgroundScope) { endpoint }; runCurrent()
        endpoint.value = initial.copy(token = "bb"); runCurrent()
        assertEquals(listOf(initial.params(), endpoint.value.params()), calls)
        socket.socketClosed()
    }

    @Test fun explicitDisconnectRevokesEvenAnUnacknowledgedRegistration() = runTest {
        val endpoint = MutableStateFlow(AttentionEndpoint("ios", "ab", "production"))
        val calls = mutableListOf<String>()
        val socket = AttentionRegistration { method, _ ->
            calls.add(method)
            if (method == "client.registerAttention") awaitCancellation()
        }
        socket.start(backgroundScope) { endpoint }; runCurrent(); socket.userDisconnected()
        assertEquals(listOf("client.registerAttention", "client.unregisterAttention"), calls)
        for (kind in listOf("desktop", "android")) assertEquals("""{"kind":"$kind"}""", AttentionEndpoint(kind).params().toString())
    }
}
