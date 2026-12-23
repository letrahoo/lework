package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.store.evaluateHubCapabilityHint
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class FamilyMemberCorePipelineTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class FamilyPipelineFakeTransport(
        val base: FakeHubTransport = FakeHubTransport(),
        var viewerRole: ViewerRole = ViewerRole.FAMILY_MEMBER,
        var viewerSubject: String = "tailscale:member@family.test",
        var engines: List<EngineInfo> = emptyList(),
        var workspaces: List<Workspace> = emptyList(),
        var portals: List<PortalItem> = emptyList(),
        var capabilities: List<String> = listOf(
            "stream.seq-resume.v1",
            "approval.interactive.v1",
            "workspace.fs-readonly.v1",
            "session.moveWorkspace.v1",
            "session.organize.v1",
            "session.auto-title.v1",
            "feature.artifacts.v1",
            "feature.search.v1",
            "feature.conversation-share.v1",
            SESSION_MEMORY_FORK_CAPABILITY,
            HUB_PLUGINS_CAPABILITY,
        ),
        var rejectArtifactsUnauthorized: Boolean = false,
    ) : HubTransport by base {
        var checkpointListCalls: Int = 0
        var gitStatusCalls: Int = 0
        var hubUpdateStatusCalls: Int = 0
        var sessionUsageCalls: Int = 0
        var artifactListCalls: Int = 0
        var forkPreviewCalls: Int = 0

        private val _automationUpdates = MutableSharedFlow<AutomationUpdatedNotification>(
            replay = 0,
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        override val automationUpdates: SharedFlow<AutomationUpdatedNotification> =
            _automationUpdates.asSharedFlow()

        private val _hubUpdateChanges = MutableSharedFlow<HubUpdateStatus>(
            replay = 0,
            extraBufferCapacity = 16,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
        override val hubUpdateChanges: SharedFlow<HubUpdateStatus> =
            _hubUpdateChanges.asSharedFlow()

        fun emitAutomationUpdate(notification: AutomationUpdatedNotification) {
            _automationUpdates.tryEmit(notification)
        }

        fun emitHubUpdateChanged(status: HubUpdateStatus) {
            _hubUpdateChanges.tryEmit(status)
        }

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val hello = base.connectAndHello(wsUrl, token, platformName)
            return hello.copy(
                capabilities = capabilities,
                brand = HubBrand(title = "Family Hub"),
                viewerRole = viewerRole,
                viewerSubject = viewerSubject,
            )
        }

        override suspend fun fetchStatus(): HubStatusResult {
            val st = base.fetchStatus()
            return st.copy(
                engines = engines,
                brand = HubBrand(title = "Family Hub"),
                viewerRole = viewerRole,
                viewerSubject = viewerSubject,
                portals = portals,
                providers = emptyList(),
                profiles = emptyList(),
            )
        }

        override suspend fun listWorkspaces(): List<Workspace> = workspaces

        override suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo> {
            checkpointListCalls++
            throw RpcCallException(ErrorCode.UNAUTHORIZED, "当前身份无权访问主机开发目录或管理接口")
        }

        override suspend fun fetchGitStatus(path: String): GitStatusResult {
            gitStatusCalls++
            throw RpcCallException(ErrorCode.UNAUTHORIZED, "当前身份无权访问主机开发目录或管理接口")
        }

        override suspend fun fetchHubUpdateStatus(): HubUpdateStatus {
            hubUpdateStatusCalls++
            throw RpcCallException(ErrorCode.UNAUTHORIZED, "当前身份无权访问主机开发目录或管理接口")
        }

        override suspend fun fetchSessionUsage(sessionId: String): SessionUsageResult {
            sessionUsageCalls++
            return SessionUsageResult(
                sessionId = sessionId,
                engineId = "family-sandbox-cli",
                model = "gpt-6.3-astra",
                supported = true,
                contextTokens = 4200,
                contextWindow = 200_000,
                contextPercent = 2.1,
                lastInputTokens = 3000,
                lastOutputTokens = 1200,
                totals = UsageTotals(
                    inputTokens = 3000,
                    outputTokens = 1200,
                    cacheReadTokens = 0,
                    cacheWriteTokens = 0,
                    totalTokens = 4200,
                    requests = 1,
                ),
            )
        }

        override suspend fun listArtifacts(sessionId: String): List<ArtifactInfo> {
            artifactListCalls++
            if (rejectArtifactsUnauthorized) {
                throw RpcCallException(ErrorCode.UNAUTHORIZED, "Unauthorized: 当前身份无权访问接口 artifact.list")
            }
            return base.artifactsBySession[sessionId]?.toList().orEmpty()
        }

        override suspend fun previewForkSession(
            sessionId: String,
            focus: String?,
        ): SessionForkPreviewResult {
            forkPreviewCalls++
            return SessionForkPreviewResult(
                sessionId = sessionId,
                sourceTitle = "每日学习知识点记录与梳理",
                sourceEngineId = "family-sandbox-cli",
                suggestedTitle = "每日学习知识点记录与梳理（分支）",
                memory = "## 已梳理要点\n- Caption 模型从 1.0 到 2.0 的演进",
                source = SessionForkMemorySource.STRUCTURED,
                sourceMessageCount = 4,
                sourceCharCount = 520,
                compressedCharCount = 48,
                nativeForkSupported = true,
            )
        }
    }

    private fun assistantPluginEngine(): EngineInfo = EngineInfo(
        id = "family-assistant",
        displayName = "家庭助理",
        kind = EngineKind.EMBEDDED,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(
            permissions = false,
            images = true,
            modelSwitch = true,
            modes = false,
            history = true,
            cancel = true,
            requiresWorkspace = false,
        ),
        models = listOf(EngineModelSpec(id = "gemini-4-neon", name = "Gemini Neon")),
        defaultModel = "gemini-4-neon",
        grantSpecs = listOf(
            GrantSpec(id = "sandbox", label = "隔离沙盒", defaultEnabled = false),
            GrantSpec(id = "owner_notes", label = "主人笔记", defaultEnabled = true, ownerOnly = true),
        ),
        isPlugin = true,
    )

    private fun sandboxCodingPluginEngine(): EngineInfo = EngineInfo(
        id = "family-sandbox-cli",
        displayName = "Codex · 隔离沙盒",
        kind = EngineKind.CLI,
        status = EngineStatus(installed = true, ready = true, authStatus = "authenticated"),
        capabilities = EngineCapabilities(
            permissions = true,
            images = true,
            modelSwitch = true,
            modes = true,
            history = true,
            cancel = true,
            compact = true,
            fork = true,
            requiresWorkspace = true,
        ),
        models = listOf(EngineModelSpec(id = "gpt-6.3-astra", name = "GPT-6.3-Astra")),
        defaultModel = "gpt-6.3-astra",
        isPlugin = true,
        engineFamily = "codex",
    )

    @Test
    fun `family member session lifecycle avoids owner-only RPCs, suppresses legacy artifact 401s, and ignores owner WS broadcasts`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            val assistant = assistantPluginEngine()
            val sandbox = sandboxCodingPluginEngine()
            val wsRoot = Workspace(id = "ws_root", name = "workspace", path = "/family/alice/workspace", pinned = true)
            val wsNotes = Workspace(id = "ws_notes", name = "daily-notes", path = "/family/alice/workspace/daily-notes", pinned = false)

            val session1 = SessionMeta(
                id = "sess_journal_1",
                engineId = assistant.id,
                cwd = "",
                title = "每日学习知识点记录与梳理",
                state = SessionState.IDLE,
                createdAt = 1_000L,
                updatedAt = 2_000L,
                lastSeq = 2,
            )
            val session2 = SessionMeta(
                id = "sess_sandbox_2",
                engineId = sandbox.id,
                cwd = wsNotes.path,
                workspaces = listOf(wsNotes.path),
                title = "Apple 面试进展英文跟进邮件",
                state = SessionState.IDLE,
                createdAt = 1_500L,
                updatedAt = 3_000L,
                lastSeq = 2,
            )

            val base = FakeHubTransport().apply {
                sessions.addAll(listOf(session2, session1))
                sessionEventsMap[session1.id] = mutableListOf(
                    AgentEvent.UserMessage(seq = 0, sessionId = session1.id, ts = 1_100L, messageId = "u1", text = "今天梳理 Caption 演进"),
                    AgentEvent.AssistantDelta(seq = 1, sessionId = session1.id, ts = 1_200L, messageId = "m1", text = "已为你整理好知识点卡片"),
                    AgentEvent.TurnDone(seq = 2, sessionId = session1.id, ts = 1_300L, turnId = "t1", stopReason = "end_turn"),
                )
                sessionEventsMap[session2.id] = mutableListOf(
                    AgentEvent.UserMessage(seq = 0, sessionId = session2.id, ts = 2_100L, messageId = "u2", text = "帮我起草委婉英文跟进邮件"),
                    AgentEvent.AssistantDelta(seq = 1, sessionId = session2.id, ts = 2_200L, messageId = "m2", text = "Subject: Quick Check-in"),
                    AgentEvent.TurnDone(seq = 2, sessionId = session2.id, ts = 2_300L, turnId = "t2", stopReason = "end_turn"),
                )
                artifactsBySession[session2.id] = mutableListOf(
                    ArtifactInfo(
                        id = "virtual:session_plan",
                        sessionId = session2.id,
                        kind = ArtifactKind.TASK_LIST,
                        title = "执行计划清单",
                        summary = "已完成 1/1 项",
                        mimeType = "text/markdown",
                        sizeBytes = 64L,
                        updatedAt = 2_300L,
                        source = ArtifactSource.SESSION_PLAN,
                    ),
                )
            }

            val transport = FamilyPipelineFakeTransport(
                base = base,
                engines = listOf(assistant, sandbox),
                workspaces = listOf(wsRoot, wsNotes),
                // Start by simulating an older plugin build that still rejects artifact.list with -32001
                rejectArtifactsUnauthorized = true,
            )

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 412.dp, height = 892.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            // Verify role flags, hub capability hint suppression, and owner-only grant filtering
            val connectedState = store.state.value
            assertTrue(connectedState.isFamilyMemberRole)
            assertFalse(connectedState.activeHubSupportsSelfUpdate)
            assertFalse(connectedState.activeHubSupportsBrowser)
            assertNull(
                evaluateHubCapabilityHint(
                    capabilities = setOf("feature.artifacts.v1", "feature.search.v1"),
                    viewerRole = ViewerRole.FAMILY_MEMBER,
                ),
            )

            // Select session 1 (virtual assistant): zero checkpoint/git/hubUpdate calls, zero artifactError pollution!
            store.selectSession(session1.id)
            waitForIdle()
            assertEquals(0, transport.checkpointListCalls, "Family member must never invoke owner-only checkpoint.list")
            assertEquals(0, transport.gitStatusCalls, "Family member must never invoke owner-only git.status")
            assertEquals(0, transport.hubUpdateStatusCalls, "Family member must never invoke owner-only hub.update.status")
            assertNull(store.state.value.artifactError, "Legacy plugin -32001 on background artifact.list must not pollute UI state")
            assertEquals(listOf("sandbox"), store.state.value.activeGrantSpecs.map { it.id })

            //Even calling refreshDiffAndCheckpoints explicitly is a safe no-op for family members
            store.refreshDiffAndCheckpoints(wsNotes.path)
            waitForIdle()
            assertEquals(0, transport.gitStatusCalls)
            assertEquals(0, transport.checkpointListCalls)

            // Now enable artifact.list (updated plugin), select session 2 (jailed sandbox), and stream a new TurnDone
            transport.rejectArtifactsUnauthorized = false
            store.selectSession(session2.id)
            waitForIdle()
            assertEquals(listOf("virtual:session_plan"), store.state.value.activeSessionArtifacts.map { it.id })
            assertEquals(4200, store.state.value.activeSessionUsage?.totals?.totalTokens)

            transport.base.emitEvent(
                AgentEvent.TurnDone(
                    seq = 3,
                    sessionId = session2.id,
                    ts = 3_500L,
                    turnId = "t3",
                    stopReason = "end_turn",
                ),
            )
            waitForIdle()
            assertEquals(0, transport.checkpointListCalls)
            assertNull(store.state.value.artifactError)

            // Inbound owner-only WS notifications must be ignored on the client as defense-in-depth
            transport.emitAutomationUpdate(
                AutomationUpdatedNotification(
                    automations = emptyList(),
                    inboxCount = 5,
                    runningCount = 2,
                ),
            )
            transport.emitHubUpdateChanged(
                HubUpdateStatus(
                    supported = true,
                    currentVersion = "0.14.6",
                    latestVersion = "0.14.7",
                    hasUpdate = true,
                    phase = HubUpdatePhase.AVAILABLE,
                ),
            )
            waitForIdle()
            assertFalse(store.state.value.automationSupported)
            assertEquals(0, store.state.value.automationInboxCount)
            assertNull(store.state.value.activeHubUpdateState.status)
        }

    @Test
    fun `family member scoped workspace UI exposes jailed file browser and workspace move while hiding worktree, diff, PR, and directory mutation`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            val sandbox = sandboxCodingPluginEngine()
            val wsRoot = Workspace(id = "ws_root", name = "workspace", path = "/family/alice/workspace", pinned = true)
            val wsSub = Workspace(id = "ws_sub", name = "study-notes", path = "/family/alice/workspace/study-notes", pinned = false)
            val activeSess = SessionMeta(
                id = "sess_scoped_1",
                engineId = sandbox.id,
                cwd = wsRoot.path,
                workspaces = listOf(wsRoot.path),
                title = "沙盒学习目录",
                state = SessionState.IDLE,
                createdAt = 1_000L,
                updatedAt = 2_000L,
                lastSeq = 0,
            )
            val base = FakeHubTransport().apply {
                sessions.add(activeSess)
            }
            val transport = FamilyPipelineFakeTransport(
                base = base,
                engines = listOf(sandbox),
                workspaces = listOf(wsRoot, wsSub),
            )

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 412.dp, height = 892.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            // Draft mode (no active session yet): TopBar shows jailed file browser, hides Diff & GitHub PR
            assertTrue(store.state.value.canBrowseActiveWorkspaceFiles)
            assertTrue(store.state.value.canMoveActiveSessionWorkspace)
            onNodeWithTag("topbar_btn_files").assertIsDisplayed()
            onNodeWithTag("topbar_btn_diff").assertDoesNotExist()
            onNodeWithTag("topbar_btn_github_pr").assertDoesNotExist()

            // Open WorkspacePickerSheet in draft mode: hides Add Directory, Remove Directory, and Git Worktree toggle!
            onNodeWithTag("composer_workspace_chip").performClick()
            waitForIdle()
            onNodeWithTag("workspace_btn_add_directory").assertDoesNotExist()
            onNodeWithTag("workspace_remove_ws_root").assertDoesNotExist()
            onNodeWithTag("workspace_worktree_toggle_card").assertDoesNotExist()
            onNodeWithText("完成").performClick()
            waitForIdle()

            // Select active session and reopen WorkspacePickerSheet: jailed Move Session Directory IS available!
            store.selectSession(activeSess.id)
            waitForIdle()
            onNodeWithTag("composer_workspace_chip").performClick()
            waitForIdle()
            onNodeWithTag("workspace_btn_move_session_dir").assertIsDisplayed()
            onNodeWithTag("workspace_btn_add_directory").assertDoesNotExist()
            onNodeWithText("完成").performClick()
            waitForIdle()

            // Open Fork preview on family member session: controller loads preview cleanly
            store.openForkSessionDialog(activeSess.id)
            waitForIdle()
            assertEquals(1, transport.forkPreviewCalls)
        }
}
