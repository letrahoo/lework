package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class ConversationSharingTest {
    private val ref = ShareRef("hub_a", "ab".repeat(16))
    private val messages = listOf(SharedMessage(SearchMatchRole.USER, "原问题"), SharedMessage(SearchMatchRole.ASSISTANT, "回复正文"))

    @BeforeTest fun setup() = JvmPlatformTestHooks.reset()
    @AfterTest fun teardown() = JvmPlatformTestHooks.reset()

    private inner class ShareRpc(val id: String, val base: FakeHubTransport = FakeHubTransport()) : HubTransport by base {
        val reads = mutableListOf<ShareRef>()
        val creates = mutableListOf<ShareCreateParams>()
        val revoked = mutableListOf<ShareRef>()
        var gate: CompletableDeferred<Unit>? = null

        init {
            base.customHubId = id
            base.customCapabilities = listOf(SHARE_CAPABILITY)
            base.customBaseUrl = if (id == ref.hubId) "https://127.0.0.1:64450" else "https://100.80.0.2:64450"
        }

        override suspend fun previewShare(params: SharePreviewParams) = SharePreview(7, "1".repeat(64), messages, false)
        override suspend fun createShare(params: ShareCreateParams): ShareCreated {
            creates += params
            return ShareCreated(ref.shareId, 1_900_000_000_000L)
        }
        override suspend fun readShare(ref: ShareRef): SharedConversation {
            reads += ref
            gate?.await()
            return SharedConversation(messages, 1_900_000_000_000L, canRevoke = false)
        }
        override suspend fun revokeShare(ref: ShareRef) { revoked += ref }
    }

    @Test
    fun linkHasOnlyOpaqueSnapshotAndHubAndRejectsAmbiguousInput() {
        val encoded = ref.copy(hubId = "主机 A:/&+🐾")
        assertEquals(encoded, parseShareLink(encoded.link()))
        assertEquals("lework://share?hubId=hub_a&id=${ref.shareId}", ref.link())
        listOf(
            "lework://share?id=${ref.shareId}", "lework://share?hubId=hub_a&id=bad",
            ref.link() + "&hubId=hub_b", ref.link() + "&token=test", ref.link() + "#fragment",
            ref.link().replace("hub_a", "%xx"), ref.link().replace("share?", "share/else?"),
            ref.link().replace("share?", "session?"), ref.link().replace("hub_a", ""),
        ).forEach { assertNull(parseShareLink(it), it) }
    }

    @Test
    fun coldLinkWaitsForAuthenticatedWorkspaceAndNeverSubscribes() = runTest {
        val rpc = ShareRpc(ref.hubId)
        JvmPlatformTestHooks.pairedHosts = listOf(PairedHost(ref.hubId, "A", endpoints = listOf(rpc.base.customBaseUrl!!)))
        JvmPlatformTestHooks.activeHostId = ref.hubId
        JvmPlatformTestHooks.hostTokens[ref.hubId] = "test-only-token"
        JvmPlatformTestHooks.emitIncomingPairingUri(ref.link())
        val store = ConsoleStore(backgroundScope, rpc)
        store.bootstrapOrConnect()
        runCurrent()
        assertEquals(listOf(ref), rpc.reads)
        assertEquals(messages, assertIs<SharePanel.Snapshot>(store.sharing.panel.value).data.messages)
        assertNull(store.state.value.activeSessionId)
        assertNull(store.state.value.pendingDeepLinkPairing)
        assertEquals(0, rpc.base.subscribeSessionCount)
        store.sharing.revoke()
        assertTrue(rpc.revoked.isEmpty())
        store.resetCredentialsAndReconnect()
        runCurrent()
        assertFalse(store.sharing.panel.value is SharePanel.Snapshot)
    }

    @Test
    fun pasteUsesOnlyExactOnlineBackgroundHostPreservesDraftAndDropsStaleLoads() = runTest {
        val a = ShareRpc(ref.hubId)
        val b = ShareRpc("hub_b")
        val store = ConsoleStore(backgroundScope, a, transportFactory = { b })
        store.bootstrapOrConnect()
        runCurrent()
        store.updateSessionDraft("未发送的草稿")
        val remote = ref.copy(hubId = b.id)
        JvmPlatformTestHooks.emitIncomingPairingUri(remote.link())
        runCurrent()
        assertIs<SharePanel.Error>(store.sharing.panel.value)
        assertTrue(a.reads.isEmpty() && b.reads.isEmpty())
        assertTrue(store.connectAdditionalHost(b.id, b.base.customBaseUrl!!, "test-token", activateAfterConnect = false))
        b.gate = CompletableDeferred()
        store.setDrawerSearchQuery(remote.link(), searchContent = true)
        runCurrent()
        assertEquals(listOf(remote), b.reads)
        assertEquals("", store.state.value.drawerSearchQuery)
        assertIs<SharePanel.Loading>(store.sharing.panel.value)
        store.searchConversations(ref.link())
        runCurrent()
        b.gate!!.complete(Unit)
        runCurrent()
        assertEquals(ref, assertIs<SharePanel.Snapshot>(store.sharing.panel.value).ref)
        assertEquals(listOf(ref), a.reads)
        assertEquals("", store.state.value.searchQuery)
        assertEquals(a.id, store.state.value.effectiveActiveHostId)
        assertEquals("未发送的草稿", store.state.value.activeDraftText)
        assertEquals(0, b.base.subscribeSessionCount)
        JvmPlatformTestHooks.emitIncomingPairingUri(remote.link() + "&id=bad")
        runCurrent()
        assertIs<SharePanel.Error>(store.sharing.panel.value)
        assertNull(store.state.value.pendingDeepLinkPairing)
        assertEquals(1, b.reads.size)
    }

    @Test fun mobileSelectCopyRetryRevokeAndReadOnlyOpen() = exerciseSharing(desktop = false)
    @Test fun desktopSelectCopyRetryRevokeAndReadOnlyOpen() = exerciseSharing(desktop = true)

    private fun exerciseSharing(desktop: Boolean) = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = desktop
        val rpc = ShareRpc(ref.hubId)
        val session = SessionMeta("private", "claude", "/private", title = "私有会话", state = SessionState.IDLE,
            createdAt = 1L, updatedAt = 2L, lastSeq = 0)
        rpc.base.sessions.add(session)
        rpc.base.sessionEventsMap[session.id] = mutableListOf(AgentEvent.UserMessage(0, session.id, 1L, "u", "原问题"))
        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, rpc) }
            Box(Modifier.size(if (desktop) 1280.dp else 390.dp, 844.dp)) { ConsoleApp(externalStore = store) }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle { store.selectSession(session.id) }
        if (desktop) onNodeWithTag("topbar_session_switcher").performClick()
        waitUntil(timeoutMillis = 5_000L) { onAllNodesWithTag("active_session_share").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("active_session_share").performClick()
        onNodeWithTag("share_message_0").performClick()
        JvmPlatformTestHooks.clipboardWriteSucceeds = false
        onNodeWithTag("share_create").performClick()
        waitForIdle()
        assertEquals(listOf(1), rpc.creates.single().indexes)
        assertTrue(JvmPlatformTestHooks.clipboardText.isEmpty())
        onNodeWithText("复制失败", substring = true).assertExists()
        JvmPlatformTestHooks.clipboardWriteSucceeds = true
        onNodeWithTag("share_copy").performClick()
        assertEquals(ref.link(), JvmPlatformTestHooks.clipboardText)
        onNodeWithText("撤销分享").performClick()
        assertTrue(rpc.revoked.isEmpty())
        onNodeWithText("确认撤销").performClick()
        waitForIdle()
        assertEquals(listOf(ref), rpc.revoked)
        onNodeWithTag("share_close").performClick()
        runOnIdle { JvmPlatformTestHooks.emitIncomingPairingUri(ref.link()) }
        waitForIdle()
        onNodeWithText("回复正文").assertExists()
        onNodeWithTag("share_create").assertDoesNotExist()
        onNodeWithText("撤销分享").assertDoesNotExist()
    }
}
