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
import dev.lework.platform.copyTextToClipboard
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MobileClipboardShareDetectionTest {
    private val ref = ShareRef("hub_a", "ab".repeat(16))
    private val ref2 = ShareRef("hub_a", "cd".repeat(16))
    private val messages = listOf(
        SharedMessage(SearchMatchRole.USER, "原问题"),
        SharedMessage(SearchMatchRole.ASSISTANT, "回复正文"),
    )

    @BeforeTest fun setup() = JvmPlatformTestHooks.reset()
    @AfterTest fun teardown() = JvmPlatformTestHooks.reset()

    private inner class ShareRpc(val id: String, val base: FakeHubTransport = FakeHubTransport()) : HubTransport by base {
        val reads = mutableListOf<ShareRef>()

        init {
            base.customHubId = id
            base.customCapabilities = listOf(SHARE_CAPABILITY)
            base.customBaseUrl = "https://127.0.0.1:64450"
        }

        override suspend fun previewShare(params: SharePreviewParams) = SharePreview(7, "1".repeat(64), messages, false)
        override suspend fun createShare(params: ShareCreateParams) = ShareCreated(ref.shareId, 1_900_000_000_000L)
        override suspend fun readShare(ref: ShareRef): SharedConversation {
            reads += ref
            return SharedConversation(messages, 1_900_000_000_000L, canRevoke = false)
        }
    }

    @Test
    fun extractClipboardShareCandidateAcceptsValidExactOrEmbeddedLinksAndRejectsInvalid() {
        val exact = extractClipboardShareCandidate(ref.link())
        assertEquals(DetectedClipboardShare(ref.link(), ref), exact)

        val wrapped = extractClipboardShareCandidate("  \n${ref.link()}\n ")
        assertEquals(DetectedClipboardShare(ref.link(), ref), wrapped)

        val wechatMessage = extractClipboardShareCandidate("看看这段对话 ${ref.link()}。")
        assertEquals(DetectedClipboardShare(ref.link(), ref), wechatMessage)

        val duplicateSameLink = extractClipboardShareCandidate("${ref.link()} 重复一次 ${ref.link()}")
        assertEquals(DetectedClipboardShare(ref.link(), ref), duplicateSameLink)

        listOf(
            "",
            "明天中午吃什么",
            "https://github.com/letrahoo/lework",
            "lework://pair?d=eyJ1cmwiOiJodHRwczovLzEyNy4wLjAuMTo2NDQ1MCJ9",
            "lework://share?id=${ref.shareId}",
            "lework://share?hubId=hub_a&id=bad",
            "${ref.link()}&token=secret",
            "${ref.link()}#frag",
            "${ref.link()} ${ref2.link()}",
            "a".repeat(5000) + " " + ref.link(),
        ).forEach { raw ->
            assertNull(extractClipboardShareCandidate(raw), "Should reject: $raw")
        }
    }

    @Test
    fun mobileForegroundResumePromptsOnlyForValidNewLinksAndDeduplicatesReads() = runTest {
        val rpc = ShareRpc(ref.hubId)
        val store = ConsoleStore(backgroundScope, rpc)
        store.bootstrapOrConnect()
        runCurrent()

        // Empty clipboard -> 0 reads, no prompt.
        assertEquals(0, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)

        // Non-text (image-only) clipboard -> 0 reads, no prompt.
        JvmPlatformTestHooks.clipboardChangeCount += 1L
        JvmPlatformTestHooks.clipboardHasTextOverride = false
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(0, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)
        JvmPlatformTestHooks.clipboardHasTextOverride = null

        // Ordinary text -> read once, no popup, no error; unchanged return triggers 0 extra reads.
        JvmPlatformTestHooks.setExternalClipboardText("普通聊天文字")
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(1, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)
        assertNull(store.sharing.panel.value)

        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(1, JvmPlatformTestHooks.clipboardReadCount)

        // Malformed share link -> silently ignored (never shows error dialog).
        JvmPlatformTestHooks.setExternalClipboardText("lework://share?hubId=hub_a&id=not_hex")
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(2, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)
        assertNull(store.sharing.panel.value)

        // Valid share link copied externally -> detected and prompts.
        JvmPlatformTestHooks.setExternalClipboardText(ref.link())
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(3, JvmPlatformTestHooks.clipboardReadCount)
        assertEquals(DetectedClipboardShare(ref.link(), ref), store.sharing.detectedClipboardShare.value)

        // Dismiss -> unchanged foreground switch does NOT re-read or re-prompt.
        store.sharing.dismissDetectedClipboardShare()
        assertNull(store.sharing.detectedClipboardShare.value)
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(3, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)

        // Explicitly copying the link again in another app (new changeCount) re-detects it.
        JvmPlatformTestHooks.setExternalClipboardText(ref.link())
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(4, JvmPlatformTestHooks.clipboardReadCount)
        assertEquals(DetectedClipboardShare(ref.link(), ref), store.sharing.detectedClipboardShare.value)
    }

    @Test
    fun androidFocusGateDefersReadUntilFocusedAndSelfCopiedLinksNeverPrompt() = runTest {
        val rpc = ShareRpc(ref.hubId)
        val store = ConsoleStore(backgroundScope, rpc)
        store.bootstrapOrConnect()
        runCurrent()

        // Simulate Android 10+ onResume arriving before onWindowFocusChanged(true).
        JvmPlatformTestHooks.setExternalClipboardText(ref.link())
        JvmPlatformTestHooks.clipboardReadableNow = false
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(0, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)

        // Window gains focus -> now readable and detects without losing the changeToken.
        JvmPlatformTestHooks.clipboardReadableNow = true
        JvmPlatformTestHooks.bumpClipboardFocusEpoch()
        runCurrent()
        assertEquals(1, JvmPlatformTestHooks.clipboardReadCount)
        assertEquals(DetectedClipboardShare(ref.link(), ref), store.sharing.detectedClipboardShare.value)
        store.sharing.dismissDetectedClipboardShare()

        // Self-copied share link inside Lework never triggers a prompt or clipboard read on return.
        assertTrue(copyTextToClipboard(ref2.link()))
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(1, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)

        // Fallback without changeToken (e.g. Android < 8): creating/copying share link in-app still suppressed.
        JvmPlatformTestHooks.clipboardChangeTokenOverride = null
        val session = SessionMeta("s1", "claude", "/ws", title = "T", state = SessionState.IDLE, createdAt = 1L, updatedAt = 2L, lastSeq = 0)
        rpc.base.sessions.add(session)
        store.sharing.preview(SharePreviewParams(ref.hubId, session.id))
        runCurrent()
        store.sharing.create(setOf(0))
        runCurrent()
        store.sharing.dismiss()
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertNull(store.sharing.detectedClipboardShare.value)
    }

    @Test
    fun coldLaunchDetectsShareLinkAndDesktopOrDisabledToggleSkipsReading() = runTest {
        // 1. Mobile cold launch with valid link already on clipboard detects upon entering workspace.
        JvmPlatformTestHooks.setExternalClipboardText(ref.link())
        val rpc = ShareRpc(ref.hubId)
        val store = ConsoleStore(backgroundScope, rpc)
        store.bootstrapOrConnect()
        runCurrent()
        assertEquals(DetectedClipboardShare(ref.link(), ref), store.sharing.detectedClipboardShare.value)

        // Disabling setting clears prompt, persists pref, and skips future clipboard reads.
        store.setAutoDetectClipboardShare(false)
        assertNull(store.sharing.detectedClipboardShare.value)
        assertFalse(JvmPlatformTestHooks.savedPrefs.autoDetectClipboardShare)
        val readsBefore = JvmPlatformTestHooks.clipboardReadCount
        JvmPlatformTestHooks.setExternalClipboardText(ref2.link())
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(readsBefore, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(store.sharing.detectedClipboardShare.value)

        // 2. Desktop never auto-reads clipboard for share links.
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.setExternalClipboardText(ref.link())
        val desktopStore = ConsoleStore(backgroundScope, ShareRpc(ref.hubId))
        desktopStore.bootstrapOrConnect()
        runCurrent()
        JvmPlatformTestHooks.setForeground(false)
        JvmPlatformTestHooks.setForeground(true)
        runCurrent()
        assertEquals(0, JvmPlatformTestHooks.clipboardReadCount)
        assertNull(desktopStore.sharing.detectedClipboardShare.value)
    }

    @Test
    fun mobileUiPromptsOnlyForValidShareOpensSnapshotPreservingDraftAndSupportsToggle() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val rpc = ShareRpc(ref.hubId)
        val session = SessionMeta(
            id = "sess_active",
            engineId = "claude",
            cwd = "/workspace",
            title = "当前会话",
            state = SessionState.IDLE,
            createdAt = 1L,
            updatedAt = 2L,
            lastSeq = 0,
        )
        rpc.base.sessions.add(session)
        JvmPlatformTestHooks.pairedHosts = listOf(
            PairedHost(ref.hubId, "测试主机", customName = "测试主机", endpoints = listOf("https://127.0.0.1:64450")),
        )
        JvmPlatformTestHooks.activeHostId = ref.hubId
        JvmPlatformTestHooks.hostTokens[ref.hubId] = "test-token"

        lateinit var store: ConsoleStore
        setContent {
            val scope = rememberCoroutineScope()
            store = remember { ConsoleStore(scope, rpc) }
            Box(Modifier.size(390.dp, 844.dp)) { ConsoleApp(externalStore = store) }
        }
        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            store.selectSession(session.id)
            store.updateSessionDraft("未发送的草稿")
        }

        // Ordinary text -> no prompt dialog.
        runOnIdle {
            JvmPlatformTestHooks.setExternalClipboardText("普通消息，不是分享链接")
            JvmPlatformTestHooks.setForeground(false)
            JvmPlatformTestHooks.setForeground(true)
        }
        waitForIdle()
        onAllNodesWithTag("clipboard_share_prompt_dialog").assertCountEquals(0)

        // Valid share link embedded in copied chat message -> prompt appears with host name.
        runOnIdle {
            JvmPlatformTestHooks.setExternalClipboardText("你看下这个对话：${ref.link()}！")
            JvmPlatformTestHooks.setForeground(false)
            JvmPlatformTestHooks.setForeground(true)
        }
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithTag("clipboard_share_prompt_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("检测到对话分享").assertExists()
        onNodeWithText("测试主机", substring = true).assertExists()

        // Confirm opens read-only snapshot without disturbing active session or draft.
        onNodeWithTag("clipboard_share_open_btn").performClick()
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithTag("conversation_share_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("回复正文").assertExists()
        assertEquals(session.id, store.state.value.activeSessionId)
        assertEquals("未发送的草稿", store.state.value.activeDraftText)
        onNodeWithTag("share_close").performClick()
        waitForIdle()

        // Unpaired host share link shows pair action and dismisses cleanly.
        val unknownHostRef = ShareRef("hub_unpaired_xyz", "ef".repeat(16))
        runOnIdle {
            JvmPlatformTestHooks.setExternalClipboardText(unknownHostRef.link())
            JvmPlatformTestHooks.setForeground(false)
            JvmPlatformTestHooks.setForeground(true)
        }
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithTag("clipboard_share_prompt_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("clipboard_share_pair_btn").assertExists()
        onNodeWithTag("clipboard_share_dismiss_btn").performClick()
        waitForIdle()
        onAllNodesWithTag("clipboard_share_prompt_dialog").assertCountEquals(0)

        // Toggle setting in Mobile Settings dialog.
        onNodeWithTag("topbar_btn_menu").performClick()
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithTag("drawer_btn_settings").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_btn_settings").performClick()
        waitUntil(timeoutMillis = 5_000L) {
            onAllNodesWithTag("drawer_clipboard_share_toggle").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("drawer_clipboard_share_toggle").performScrollTo().performClick()
        waitForIdle()
        assertFalse(store.state.value.autoDetectClipboardShare)
    }
}
