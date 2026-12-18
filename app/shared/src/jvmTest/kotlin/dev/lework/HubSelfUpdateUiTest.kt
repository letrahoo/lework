package dev.lework

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import dev.lework.platform.CliInstallerEnv
import dev.lework.platform.DesktopCliInstaller
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.PairedHost
import dev.lework.protocol.AgentEvent
import dev.lework.protocol.CheckpointInfo
import dev.lework.protocol.FsListResult
import dev.lework.protocol.FsReadResult
import dev.lework.protocol.GitDiffResult
import dev.lework.protocol.GitStatusResult
import dev.lework.protocol.HUB_SELF_UPDATE_CAPABILITY
import dev.lework.protocol.HubDiscoverResult
import dev.lework.protocol.HubHelloResult
import dev.lework.protocol.HubInfo
import dev.lework.protocol.HubRole
import dev.lework.protocol.HubRuntimeMode
import dev.lework.protocol.HubStatusResult
import dev.lework.protocol.HubUpdateApplyMode
import dev.lework.protocol.HubUpdatePhase
import dev.lework.protocol.HubUpdateStatus
import dev.lework.protocol.IncomingRpcFrame
import dev.lework.protocol.OAuthPollResponse
import dev.lework.protocol.OAuthStartResult
import dev.lework.protocol.PROTOCOL_VERSION
import dev.lework.protocol.PlatformType
import dev.lework.protocol.ProfileInfo
import dev.lework.protocol.PromptFileAttachment
import dev.lework.protocol.PromptImageAttachment
import dev.lework.protocol.ProxyUsageResult
import dev.lework.protocol.ReasoningEffort
import dev.lework.protocol.SessionCancelQueuedResult
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionMode
import dev.lework.protocol.SessionUsageResult
import dev.lework.protocol.StreamSubscribeResult
import dev.lework.protocol.UsageQuotaResult
import dev.lework.protocol.UsageSummaryResult
import dev.lework.protocol.Workspace
import dev.lework.protocol.decodeIncomingRpcFrame
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.HostConnectionPhase
import dev.lework.store.HostConnectionState
import dev.lework.store.HostHubUpdateUiState
import dev.lework.transport.DiscoveredEndpoint
import dev.lework.transport.HubTransport
import dev.lework.ui.desktop.DesktopSettingsDialog
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class HubSelfUpdateUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun `decodeIncomingRpcFrame parses hub update changed notification`() {
        val raw = """
            {
              "jsonrpc": "2.0",
              "method": "hub.update.changed",
              "params": {
                "status": {
                  "supported": true,
                  "runtimeMode": "managed",
                  "currentVersion": "0.9.23",
                  "platform": "darwin",
                  "arch": "arm64",
                  "autoUpdateOnIdle": true,
                  "phase": "downloading",
                  "hasUpdate": true,
                  "latestVersion": "0.9.24",
                  "latestTag": "v0.9.24",
                  "progressFraction": 0.65,
                  "busyTaskCount": 0,
                  "message": "正在下载 v0.9.24…"
                }
              }
            }
        """.trimIndent()
        val decoded = decodeIncomingRpcFrame(raw)
        val note = assertIs<IncomingRpcFrame.HubUpdateChanged>(decoded)
        assertEquals(HubUpdatePhase.DOWNLOADING, note.status.phase)
        assertEquals("0.9.24", note.status.latestVersion)
        assertEquals(0.65, note.status.progressFraction)
    }

    @Test
    fun `DesktopCliInstaller resolves zero-source managed runtime launcher before source repo`() {
        val tmpHome = Files.createTempDirectory("lework-cli-managed-test").toFile()
        try {
            val managedHubJs = File(tmpHome, ".lework/runtime/current/hub/bin/hub.js")
            managedHubJs.parentFile.mkdirs()
            managedHubJs.writeText("#!/usr/bin/env node\n")

            val env = CliInstallerEnv(
                osName = "Mac OS X",
                userHome = tmpHome,
                userDir = tmpHome,
                env = emptyMap(),
                systemBinDirs = emptyList(),
            )
            val resolved = DesktopCliInstaller.resolveCliLauncherTarget(env)
            assertNotNull(resolved)
            assertEquals(managedHubJs.canonicalFile.absolutePath, resolved.canonicalFile.absolutePath)
        } finally {
            tmpHome.deleteRecursively()
        }
    }

    @Test
    fun `ConsoleStore tracks remote Hub update lifecycle and reconciles upgraded version on reconnect`() = runTest {
        val transport = FakeSelfUpdateTransport(
            hubVersion = "0.9.23",
            initialStatus = HubUpdateStatus(
                supported = true,
                runtimeMode = HubRuntimeMode.MANAGED,
                currentVersion = "0.9.23",
                platform = "linux",
                arch = "x64",
                autoUpdateOnIdle = false,
                phase = HubUpdatePhase.IDLE,
                hasUpdate = false,
                busyTaskCount = 0,
            ),
        )
        JvmPlatformTestHooks.savedToken = "valid-test-token-12345"
        JvmPlatformTestHooks.lastGoodUrl = "https://127.0.0.1:64450"
        JvmPlatformTestHooks.pairedHosts = mutableListOf(
            PairedHost(
                hubId = "hub_linux",
                name = "Linux Devbox",
                endpoints = listOf("https://127.0.0.1:64450"),
                lastKnownVersion = "0.9.23",
            ),
        )

        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val store = ConsoleStore(scope = storeScope, rpc = transport)
            store.bootstrapOrConnect()
            runCurrent()

            assertTrue(store.state.value.activeHubSupportsSelfUpdate)
            assertEquals(HubUpdatePhase.IDLE, store.state.value.activeHubUpdateState.status?.phase)

            // 1. Check for updates
            store.checkForHubUpdate(force = true)
            runCurrent()
            assertEquals(HubUpdatePhase.AVAILABLE, store.state.value.activeHubUpdateState.status?.phase)
            assertEquals("0.9.24", store.state.value.activeHubUpdateState.status?.latestVersion)

            // 2. Toggle auto-update on idle
            store.configureHubAutoUpdate(enabled = true)
            runCurrent()
            assertEquals(true, store.state.value.activeHubUpdateState.status?.autoUpdateOnIdle)

            // 3. Apply update & observe live push transition to RESTARTING
            store.applyHubUpdate(mode = HubUpdateApplyMode.NOW, forceWhenBusy = false)
            runCurrent()
            transport.emitUpdate(
                transport.currentStatus.copy(
                    phase = HubUpdatePhase.RESTARTING,
                    progressFraction = 1.0,
                    message = "正在重启主机并切换至 v0.9.24，连接将自动恢复…",
                ),
            )
            runCurrent()
            assertTrue(store.state.value.activeHubUpdateState.isRestartingForUpgrade)
            assertEquals("0.9.24", store.state.value.activeHubUpdateState.restartingToVersion)

            // 4. Simulate Hub coming back online on v0.9.24
            transport.hubVersion = "0.9.24"
            transport.currentStatus = transport.currentStatus.copy(
                currentVersion = "0.9.24",
                phase = HubUpdatePhase.UP_TO_DATE,
                hasUpdate = false,
                previousVersion = "0.9.23",
                message = "已成功升级至 v0.9.24",
            )
            store.bootstrapOrConnect()
            runCurrent()

            assertEquals("0.9.24", store.state.value.hub?.version)
            assertFalse(store.state.value.activeHubUpdateState.isRestartingForUpgrade)
            assertNull(store.state.value.activeHubUpdateState.restartingToVersion)
            assertTrue(store.state.value.activeHubUpdateState.actionNotice.orEmpty().contains("0.9.24"))
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun `DesktopSettingsDialog renders busy guardrail dialog and triggers on_idle update safely`() = runDesktopComposeUiTest {
        val hub = HubInfo(
            id = "hub_prod",
            name = "Prod Mac",
            role = HubRole.SLAVE,
            platform = PlatformType.DARWIN,
            version = "0.9.23",
        )
        val status = HubUpdateStatus(
            supported = true,
            runtimeMode = HubRuntimeMode.MANAGED,
            currentVersion = "0.9.23",
            platform = "darwin",
            arch = "arm64",
            autoUpdateOnIdle = false,
            phase = HubUpdatePhase.AVAILABLE,
            hasUpdate = true,
            latestVersion = "0.9.24",
            latestTag = "v0.9.24",
            assetSizeBytes = 12_500_000L,
            busyTaskCount = 2,
        )
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            hub = hub,
            activeHostId = hub.id,
            hubCapabilities = setOf(HUB_SELF_UPDATE_CAPABILITY),
            pairedHosts = listOf(PairedHost(hubId = hub.id, name = hub.name, lastKnownVersion = "0.9.23")),
            connectedHosts = mapOf(
                hub.id to HostConnectionState(
                    hubId = hub.id,
                    hub = hub,
                    displayName = hub.name,
                    phase = HostConnectionPhase.CONNECTED,
                    capabilities = setOf(HUB_SELF_UPDATE_CAPABILITY),
                    hubUpdateStatus = status,
                ),
            ),
            hubUpdateStates = mapOf(hub.id to HostHubUpdateUiState(status = status)),
        )

        var appliedMode: HubUpdateApplyMode? = null
        var appliedForce: Boolean? = null

        setContent {
            DesktopSettingsDialog(
                state = state,
                onDismiss = {},
                onSwitchHost = {},
                onRemoveHost = {},
                onPairAnotherHost = {},
                onApplyHubUpdate = { id, mode, force ->
                    assertEquals(hub.id, id)
                    appliedMode = mode
                    appliedForce = force
                },
                onLogout = {},
            )
        }

        onNodeWithTag("settings_tab_updates").performScrollTo().performClick()
        onNodeWithTag("hub_self_update_card").assertDoesNotExist()
        onNodeWithTag("settings_tab_hub_updates").performScrollTo().performClick()
        onNodeWithTag("hub_self_update_card").performScrollTo().assertIsDisplayed()
        onNodeWithTag("hub_update_apply_btn").performScrollTo().performClick()
        onNodeWithTag("hub_update_busy_confirm_dialog").assertIsDisplayed()
        onNodeWithTag("hub_update_confirm_on_idle_btn").performClick()

        assertEquals(HubUpdateApplyMode.ON_IDLE, appliedMode)
        assertEquals(false, appliedForce)
    }

    @Test
    fun `DesktopSettingsDialog shows source-mode migration guidance and hides auto-update toggle`() = runDesktopComposeUiTest {
        val hub = HubInfo(
            id = "hub_dev",
            name = "Dev Mac",
            role = HubRole.STANDALONE,
            platform = PlatformType.DARWIN,
            version = "0.9.23-dev+abc1234",
        )
        val status = HubUpdateStatus(
            supported = false,
            runtimeMode = HubRuntimeMode.SOURCE,
            currentVersion = "0.9.23-dev+abc1234",
            platform = "darwin",
            arch = "arm64",
            autoUpdateOnIdle = false,
            phase = HubUpdatePhase.IDLE,
            hasUpdate = false,
            busyTaskCount = 0,
            unsupportedReason = "当前主机以源码目录模式运行，请先切换为独立运行时。",
        )
        val state = ConsoleUiState(
            hasEnteredWorkspace = true,
            hub = hub,
            activeHostId = hub.id,
            hubCapabilities = setOf(HUB_SELF_UPDATE_CAPABILITY),
            hubUpdateStates = mapOf(hub.id to HostHubUpdateUiState(status = status)),
        )

        setContent {
            DesktopSettingsDialog(
                state = state,
                onDismiss = {},
                onSwitchHost = {},
                onRemoveHost = {},
                onPairAnotherHost = {},
                onLogout = {},
            )
        }

        onNodeWithTag("settings_tab_updates").performScrollTo().performClick()
        onNodeWithTag("hub_self_update_card").assertDoesNotExist()
        onNodeWithTag("settings_tab_hub_updates").performScrollTo().performClick()
        onNodeWithTag("hub_self_update_card").performScrollTo().assertIsDisplayed()
        onNodeWithTag("hub_update_unsupported_reason").performScrollTo().assertIsDisplayed()
        onNodeWithTag("hub_update_copy_install_cmd_btn").performScrollTo().assertIsDisplayed()
        onNodeWithTag("hub_update_auto_idle_switch").assertDoesNotExist()
    }
}

private class FakeSelfUpdateTransport(
    var hubVersion: String,
    initialStatus: HubUpdateStatus,
) : HubTransport {
    var currentStatus: HubUpdateStatus = initialStatus

    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 32)
    override val events: SharedFlow<AgentEvent> = _events.asSharedFlow()

    private val _sessionUpdates = MutableSharedFlow<SessionMeta>(extraBufferCapacity = 32)
    override val sessionUpdates: SharedFlow<SessionMeta> = _sessionUpdates.asSharedFlow()

    private val _hubUpdateChanges = MutableSharedFlow<HubUpdateStatus>(extraBufferCapacity = 32)
    override val hubUpdateChanges: SharedFlow<HubUpdateStatus> = _hubUpdateChanges.asSharedFlow()

    private val _disconnected = MutableSharedFlow<String>(extraBufferCapacity = 8)
    override val disconnected: SharedFlow<String> = _disconnected.asSharedFlow()

    fun emitUpdate(status: HubUpdateStatus) {
        currentStatus = status
        _hubUpdateChanges.tryEmit(status)
    }

    private fun hubInfo() = HubInfo(
        id = "hub_linux",
        name = "Linux Devbox",
        role = HubRole.STANDALONE,
        platform = PlatformType.LINUX,
        version = hubVersion,
    )

    override suspend fun discoverIntranetHub(
        candidates: List<String>,
        dynamicCandidates: StateFlow<List<String>>?,
        waitWindowMs: Long,
        preferredHubId: String?,
    ): DiscoveredEndpoint = DiscoveredEndpoint(
        baseUrl = "https://127.0.0.1:64450",
        wsUrl = "wss://127.0.0.1:64450/v1/ws",
        discover = HubDiscoverResult(ok = true, hub = hubInfo()),
    )

    override suspend fun startOAuthDeviceFlow(baseUrl: String): OAuthStartResult =
        OAuthStartResult(sid = "s", userCode = "c", verifyUrl = "https://example.com")

    override suspend fun pollOAuthDeviceFlow(baseUrl: String, sid: String): OAuthPollResponse =
        OAuthPollResponse(status = "pending")

    override suspend fun connectAndHello(wsUrl: String, token: String, platformName: String): HubHelloResult =
        HubHelloResult(
            protocolVersion = PROTOCOL_VERSION,
            hub = hubInfo(),
            capabilities = listOf(HUB_SELF_UPDATE_CAPABILITY, "hub.observability.v1"),
        )

    override suspend fun fetchStatus(): HubStatusResult = HubStatusResult(
        hub = hubInfo(),
        slaves = emptyList(),
        engines = emptyList(),
        providers = emptyList(),
        profiles = emptyList(),
    )

    override suspend fun fetchHubUpdateStatus(): HubUpdateStatus = currentStatus

    override suspend fun checkHubUpdate(force: Boolean): HubUpdateStatus {
        currentStatus = currentStatus.copy(
            phase = HubUpdatePhase.AVAILABLE,
            hasUpdate = true,
            latestVersion = "0.9.24",
            latestTag = "v0.9.24",
            message = "发现新版本 v0.9.24",
        )
        return currentStatus
    }

    override suspend fun applyHubUpdate(mode: HubUpdateApplyMode, forceWhenBusy: Boolean): HubUpdateStatus {
        currentStatus = currentStatus.copy(
            phase = HubUpdatePhase.DOWNLOADING,
            pendingApplyMode = mode,
            progressFraction = 0.25,
            message = "正在下载 v0.9.24…",
        )
        return currentStatus
    }

    override suspend fun cancelHubUpdate(): HubUpdateStatus {
        currentStatus = currentStatus.copy(
            phase = HubUpdatePhase.AVAILABLE,
            pendingApplyMode = null,
            progressFraction = null,
        )
        return currentStatus
    }

    override suspend fun configureHubUpdate(autoUpdateOnIdle: Boolean): HubUpdateStatus {
        currentStatus = currentStatus.copy(autoUpdateOnIdle = autoUpdateOnIdle)
        return currentStatus
    }

    override suspend fun listWorkspaces(): List<Workspace> = emptyList()
    override suspend fun listDirectory(path: String): FsListResult = FsListResult(path = path, entries = emptyList())
    override suspend fun readFile(path: String): FsReadResult = FsReadResult(path = path, content = "", truncated = false)
    override suspend fun upsertProfile(profile: ProfileInfo): List<ProfileInfo> = emptyList()
    override suspend fun listSessions(engineId: String?): List<SessionMeta> = emptyList()
    override suspend fun createSession(
        engineId: String,
        cwd: String,
        workspaces: List<String>?,
        useWorktree: Boolean?,
        worktreeBranch: String?,
        title: String?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta = error("unused")
    override suspend fun sendPrompt(
        sessionId: String,
        text: String,
        images: List<PromptImageAttachment>?,
        files: List<PromptFileAttachment>?,
        providerId: String?,
        modelId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
        engineId: String?,
    ): String = "t1"
    override suspend fun answerQuestion(sessionId: String, messageId: String, text: String) = Unit
    override suspend fun cancelSession(sessionId: String) = Unit
    override suspend fun cancelQueuedPrompt(sessionId: String, index: Int?, all: Boolean): SessionCancelQueuedResult =
        SessionCancelQueuedResult(ok = true, removedCount = 0)
    override suspend fun setSessionModel(
        sessionId: String,
        modelId: String,
        providerId: String?,
        reasoningEffort: ReasoningEffort?,
        mode: SessionMode?,
    ): SessionMeta = error("unused")
    override suspend fun renameSession(sessionId: String, title: String): SessionMeta = error("unused")
    override suspend fun archiveSession(sessionId: String, archived: Boolean): SessionMeta = error("unused")
    override suspend fun subscribeSession(
        sessionId: String,
        afterSeq: Int,
        beforeSeq: Int?,
        aroundSeq: Int?,
        limit: Int?,
    ): StreamSubscribeResult = error("unused")
    override suspend fun unsubscribeSession(sessionId: String) = Unit
    override suspend fun respondApproval(
        sessionId: String,
        requestId: String,
        optionId: String?,
        customInput: String?,
        optionIds: List<String>?,
    ) = Unit
    override suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo> = emptyList()
    override suspend fun createCheckpoint(sessionId: String, label: String?): CheckpointInfo = error("unused")
    override suspend fun restoreCheckpoint(sessionId: String, checkpointId: String) = Unit
    override suspend fun fetchUsageSummary(days: Int, engineId: String?, forceRefresh: Boolean): UsageSummaryResult =
        error("unused")
    override suspend fun fetchUsageQuota(forceRefresh: Boolean): UsageQuotaResult = error("unused")
    override suspend fun fetchSessionUsage(sessionId: String): SessionUsageResult = error("unused")
    override suspend fun fetchProxyUsage(): ProxyUsageResult = error("unused")
    override suspend fun fetchGitStatus(path: String): GitStatusResult = error("unused")
    override suspend fun fetchGitDiff(path: String, filePath: String?, baseCommitSha: String?): GitDiffResult = error("unused")
    override suspend fun disconnect() = Unit
}
