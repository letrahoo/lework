package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.PlatformType
import dev.lework.protocol.PromptFileAttachment
import dev.lework.protocol.PromptImageAttachment
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.Workspace
import dev.lework.store.ConsoleStore
import dev.lework.transport.RpcCallException
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class MultiHostDraftSendLifecycleTest {

    private val tinyPngB64 =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private fun makeHostTransport(
        hubId: String,
        hubName: String,
        platform: PlatformType,
        baseUrl: String,
        workspacePath: String,
        sessions: List<SessionMeta>,
    ): FakeHubTransport {
        val transport = FakeHubTransport()
        transport.customHubId = hubId
        transport.customHubName = hubName
        transport.customHubPlatform = platform
        transport.customBaseUrl = baseUrl
        transport.workspacesList.clear()
        transport.workspacesList.add(
            Workspace(
                id = "ws_${hubId}_${workspacePath.substringAfterLast('/')}",
                path = workspacePath,
                name = workspacePath.substringAfterLast('/'),
                pinned = true,
            ),
        )
        transport.sessions.clear()
        transport.sessions.addAll(sessions)
        return transport
    }

    private fun sessionMeta(
        id: String,
        title: String,
        cwd: String,
        updatedAt: Long = 2_000L,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "claude",
        cwd = cwd,
        title = title,
        state = SessionState.IDLE,
        createdAt = 1_000L,
        updatedAt = updatedAt,
        lastSeq = 0,
    )

    private fun sampleImage(name: String) = PromptImageAttachment(
        mimeType = "image/png",
        dataBase64 = tinyPngB64,
        fileName = name,
    )

    private fun sampleFile(name: String) = PromptFileAttachment(
        fileName = name,
        mimeType = "text/plain",
        dataBase64 = "aGVsbG8=",
        sizeBytes = 5,
    )

    @Test
    fun multiHostSendFromNewSessionClearsScopedDraftAndAttachmentsWithoutTouchingOtherHost() = runTest {
        val macSess = sessionMeta("sess_mac_1", "Mac 原会话", "/Users/dev/lework")
        val devSess = sessionMeta("sess_dev_1", "Devbox 原会话", "/home/dev/lework")
        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devSess),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            assertTrue(
                store.connectAdditionalHost(
                    hubId = "hub_devbox",
                    baseUrl = "https://100.88.1.9:64450",
                    token = "tok_devbox",
                    activateAfterConnect = false,
                ),
            )
            runCurrent()
            assertTrue(store.state.value.isMultiHostActive)

            // Leave an independent unsent new-session draft on Devbox
            store.startNewDraftSession(hostId = "hub_devbox")
            runCurrent()
            store.updateSessionDraft("Devbox 未发送新会话草稿")
            assertEquals("Devbox 未发送新会话草稿", store.state.value.draftTextFor(null, "hub_devbox"))

            // Draft & attach media on Mac's new session, then send
            store.startNewDraftSession(hostId = "hub_mac")
            runCurrent()
            store.updateSessionDraft("有个 Bug，每次发消息上面多草稿")
            store.attachImage(sampleImage("bug.png"))
            store.attachFiles(listOf(sampleFile("trace.log")))
            assertTrue(store.state.value.hasDraft(null, "hub_mac"))

            store.sendPrompt(store.state.value.activeDraftText)
            runCurrent()

            val afterSend = store.state.value
            assertNotNull(afterSend.activeSessionId)
            assertEquals("hub_mac", afterSend.effectiveActiveHostId)
            assertNull(afterSend.draftPreviewFor(null, "hub_mac"))
            assertFalse(afterSend.hasDraft(null, "hub_mac"))
            assertEquals("", afterSend.draftTextFor(null, "hub_mac"))
            assertTrue(afterSend.attachedImagesFor(null, "hub_mac").isEmpty())
            assertTrue(afterSend.attachedFilesFor(null, "hub_mac").isEmpty())
            assertEquals("", afterSend.activeDraftText)
            assertEquals(1, macTransport.sentPrompts.size)

            // Devbox's independent new-session draft must remain completely untouched
            assertEquals("Devbox 未发送新会话草稿", afterSend.draftTextFor(null, "hub_devbox"))
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun multiHostSendFromExistingSessionClearsScopedDraftAndAttachmentsWithoutLeaking() = runTest {
        val macSess = sessionMeta("sess_shared", "Mac 会话", "/Users/dev/lework")
        val devSess = sessionMeta("sess_shared", "Devbox 会话", "/home/dev/lework")
        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devSess),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost("hub_devbox", "https://100.88.1.9:64450", "tok_dev")
            runCurrent()

            // Write drafts on the same sessionId across both hosts
            store.selectSession("sess_shared", hostId = "hub_devbox")
            runCurrent()
            store.updateSessionDraft("Devbox 同 ID 会话草稿")

            store.selectSession("sess_shared", hostId = "hub_mac")
            runCurrent()
            store.updateSessionDraft("Mac 要发送的消息")
            store.attachImage(sampleImage("mac.png"))
            store.attachFiles(listOf(sampleFile("mac.txt")))

            store.sendPrompt(store.state.value.activeDraftText)
            runCurrent()

            val afterSend = store.state.value
            assertEquals("", afterSend.activeDraftText)
            assertFalse(afterSend.hasDraft("sess_shared", "hub_mac"))
            assertNull(afterSend.draftPreviewFor("sess_shared", "hub_mac"))
            assertTrue(afterSend.attachedImagesFor("sess_shared", "hub_mac").isEmpty())
            assertTrue(afterSend.attachedFilesFor("sess_shared", "hub_mac").isEmpty())

            // Devbox's draft for the same raw sessionId must stay intact
            assertEquals("Devbox 同 ID 会话草稿", afterSend.draftTextFor("sess_shared", "hub_devbox"))
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun multiHostRecoveryBannerDismissRestoresScopedDraftAndRetryCleansScopedAttachments() = runTest {
        val macSess = sessionMeta("sess_mac_1", "Mac 会话", "/Users/dev/lework")
        val devSess = sessionMeta("sess_dev_1", "Devbox 会话", "/home/dev/lework")
        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devSess),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(storeScope, macTransport) { devTransport }
            store.bootstrapOrConnect()
            runCurrent()
            store.connectAdditionalHost("hub_devbox", "https://100.88.1.9:64450", "tok_dev")
            runCurrent()

            store.startNewDraftSession(hostId = "hub_mac")
            runCurrent()
            val img = sampleImage("err.png")
            val file = sampleFile("err.txt")
            store.updateSessionDraft("断网时没发出去的草稿")
            store.attachImage(img)
            store.attachFiles(listOf(file))

            macTransport.sendPromptException = RpcCallException(ErrorCode.ENGINE_ERROR, "upstream timeout")
            store.sendPrompt(store.state.value.activeDraftText)
            runCurrent()

            assertNotNull(store.state.value.turnRecoveryBanner)
            assertEquals("", store.state.value.activeDraftText)

            // Dismissing the banner must restore text + attachments into the host-scoped key
            store.dismissTurnRecoveryBanner()
            runCurrent()
            assertNull(store.state.value.turnRecoveryBanner)
            assertEquals("断网时没发出去的草稿", store.state.value.activeDraftText)
            assertEquals(listOf(img), store.state.value.composerAttachedImages)
            assertEquals(listOf(file), store.state.value.composerAttachedFiles)

            // Fail once more, then retry successfully and verify no leftover draft or attachments
            store.sendPrompt(store.state.value.activeDraftText)
            runCurrent()
            assertNotNull(store.state.value.turnRecoveryBanner)

            macTransport.sendPromptException = null
            store.retryLastTurn()
            runCurrent()

            assertNull(store.state.value.turnRecoveryBanner)
            assertFalse(store.state.value.hasDraft(null, "hub_mac"))
            assertNull(store.state.value.draftPreviewFor(null, "hub_mac"))
            assertTrue(store.state.value.attachedImagesFor(null, "hub_mac").isEmpty())
            assertTrue(store.state.value.attachedFilesFor(null, "hub_mac").isEmpty())
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun desktopMultiHostNewSessionSendDoesNotLeaveTopDraftRowInSidebar() = runComposeUiTest {
        val macSess = sessionMeta("sess_mac_1", "Mac 已有会话", "/Users/dev/lework")
        val devSess = sessionMeta("sess_dev_1", "Devbox 已有会话", "/home/dev/lework")
        val macTransport = makeHostTransport(
            hubId = "hub_mac",
            hubName = "MacBook Pro",
            platform = PlatformType.DARWIN,
            baseUrl = "https://127.0.0.1:64450",
            workspacePath = "/Users/dev/lework",
            sessions = listOf(macSess),
        )
        val devTransport = makeHostTransport(
            hubId = "hub_devbox",
            hubName = "Remote Devbox",
            platform = PlatformType.LINUX,
            baseUrl = "https://100.88.1.9:64450",
            workspacePath = "/home/dev/lework",
            sessions = listOf(devSess),
        )

        lateinit var store: ConsoleStore
        lateinit var uiScope: CoroutineScope
        setContent {
            val scope = rememberCoroutineScope()
            val created = remember { ConsoleStore(scope, macTransport) { devTransport } }
            store = created
            uiScope = scope
            Box(modifier = Modifier.size(width = 1280.dp, height = 820.dp)) {
                ConsoleApp(externalStore = created, autoBootstrap = true)
            }
        }

        waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
        runOnIdle {
            store.startNewDraftSession()
        }
        // Connect second host so unified multi-host workspace is active
        waitUntil(timeoutMillis = 5_000L) { store.state.value.effectiveActiveHostId == "hub_mac" }
        var secondHostConnected = false
        runOnIdle {
            uiScope.launch {
                secondHostConnected = store.connectAdditionalHost(
                    hubId = "hub_devbox",
                    baseUrl = "https://100.88.1.9:64450",
                    token = "tok_dev",
                    activateAfterConnect = false,
                )
            }
        }
        waitUntil(timeoutMillis = 5_000L) { secondHostConnected && store.state.value.isMultiHostActive }

        // Type into the new-session composer and click send
        onNodeWithTag("composer_input").performTextInput("有个 Bug，每次发消息上面多草稿")
        waitUntil(timeoutMillis = 3_000L) {
            store.state.value.activeDraftText == "有个 Bug，每次发消息上面多草稿"
        }

        onNodeWithTag("composer_send_btn").performClick()
        waitUntil(timeoutMillis = 5_000L) {
            store.state.value.activeSessionId != null && macTransport.sentPrompts.size == 1
        }
        waitForIdle()

        // The just-sent message must NOT reappear as a top "新会话 [草稿]" card in the sidebar
        assertNull(store.state.value.draftPreviewFor(null, "hub_mac"))
        assertEquals("", store.state.value.activeDraftText)
        assertTrue(
            onAllNodesWithTag("session_row_new_draft", useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty(),
        )
    }
}
