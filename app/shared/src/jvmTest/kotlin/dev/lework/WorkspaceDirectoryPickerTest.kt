package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.SavedSessionPrefs
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.HostDirBrowseResult
import dev.lework.protocol.HostDirEntry
import dev.lework.protocol.IncomingRpcFrame
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.Workspace
import dev.lework.protocol.decodeIncomingRpcFrame
import dev.lework.store.ConsoleStore
import dev.lework.store.buildSessionProjectGroups
import dev.lework.transport.RpcCallException
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkspaceDirectoryPickerTest {

    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_token_ws_picker"
        JvmPlatformTestHooks.savedUserName = "Tester"
        JvmPlatformTestHooks.savedPrefs = SavedSessionPrefs(
            mode = "auto",
            sidebarGroupByProject = true,
            collapsedProjectGroupKeys = emptyList(),
        )
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun forwardAndBackwardWireCompatibilityForWorkspaceAndNotifications() {
        // Legacy Hub payload without optional `pinned` / `isGitRepo` fields decodes cleanly
        val legacyWorkspace = ProtocolJson.decodeFromString(
            Workspace.serializer(),
            """{"id":"ws_old","name":"gecko","path":"/data00/home/dev/work/gecko"}""",
        )
        assertEquals("ws_old", legacyWorkspace.id)
        assertFalse(legacyWorkspace.pinned)
        assertNull(legacyWorkspace.isGitRepo)

        // Newer Hub payload with extra unknown future fields decodes cleanly
        val futureWorkspace = ProtocolJson.decodeFromString(
            Workspace.serializer(),
            """{"id":"ws_new","name":"hub","path":"/work/lework/hub","pinned":true,"isGitRepo":true,"futureField":123}""",
        )
        assertTrue(futureWorkspace.pinned)
        assertEquals(true, futureWorkspace.isGitRepo)

        // `workspaces.updated` notification decodes cleanly
        val frame = decodeIncomingRpcFrame(
            """{"jsonrpc":"2.0","method":"workspaces.updated","params":{"workspaces":[{"id":"ws_new","name":"hub","path":"/work/lework/hub","pinned":true}]}}""",
        )
        assertTrue(frame is IncomingRpcFrame.WorkspacesNotification)
        assertEquals("/work/lework/hub", frame.workspaces.single().path)
        assertTrue(frame.workspaces.single().pinned)
    }

    @Test
    fun pinnedZeroSessionProjectsAppearInSidebarAndSubdirectoriesSplitCleanly() {
        val parentSession = SessionMeta(
            id = "s_parent",
            engineId = "agy",
            cwd = "/Users/dev/personal/lework",
            workspaces = listOf("/Users/dev/personal/lework"),
            title = "主仓库会话",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 2,
        )
        val childSession = SessionMeta(
            id = "s_child",
            engineId = "agy",
            cwd = "/Users/dev/personal/lework/hub",
            workspaces = listOf("/Users/dev/personal/lework/hub"),
            title = "子目录 AGY 会话",
            state = SessionState.IDLE,
            createdAt = 1_500L,
            updatedAt = 3_000L,
            lastSeq = 2,
        )
        val pinnedEmpty = Workspace(
            id = "ws_pin_1",
            name = "new-service",
            path = "/Users/dev/custom/new-service",
            pinned = true,
            isGitRepo = true,
        )

        val groups = buildSessionProjectGroups(
            sessions = listOf(parentSession, childSession),
            workspaces = listOf(pinnedEmpty),
            includePinnedWorkspaces = true,
        )
        assertEquals(3, groups.size)
        assertEquals(listOf("hub", "lework", "new-service"), groups.map { it.displayName })
        assertEquals(listOf("s_child"), groups[0].sessions.map { it.id })
        assertEquals(listOf("s_parent"), groups[1].sessions.map { it.id })
        assertTrue(groups[2].isPinnedProject)
        assertTrue(groups[2].sessions.isEmpty())

        // Search filters out unrelated 0-session pinned projects
        val filtered = buildSessionProjectGroups(
            sessions = listOf(parentSession),
            workspaces = listOf(pinnedEmpty),
            includePinnedWorkspaces = true,
            pinnedWorkspaceSearchQuery = "new-serv",
        )
        assertEquals(listOf("lework", "new-service"), filtered.map { it.displayName })
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun autoSelectsLocalNativePickerForLocalHubAndRemoteBrowserForSshOrCloudHub() = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            // 1. Desktop + Local loopback Hub -> triggers native local directory picker directly
            val localTransport = FakeHubTransport()
            JvmPlatformTestHooks.candidateUrls = listOf("https://127.0.0.1:64450")
            JvmPlatformTestHooks.nextPickedLocalDirectory = "/Users/dev/custom/local-app"
            val localStore = ConsoleStore(storeScope, localTransport)
            localStore.bootstrapOrConnect()
            runCurrent()

            assertTrue(localStore.state.value.isLocalHubHost)
            localStore.openAddDirectoryFlow(selectAfterAdd = true)
            runCurrent()

            assertEquals(1, JvmPlatformTestHooks.localDirectoryPickCallCount)
            assertFalse(localStore.state.value.hostDirBrowserOpen)
            assertEquals(listOf("/Users/dev/custom/local-app"), localTransport.addedWorkspacePaths)
            assertTrue(localStore.state.value.workspaces.any { it.path == "/Users/dev/custom/local-app" && it.pinned })

            // 2. Desktop + SSH-tunneled remote Hub (loopback port marked as remote tunnel) -> opens remote Hub browser
            JvmPlatformTestHooks.localDirectoryPickCallCount = 0
            JvmPlatformTestHooks.candidateUrls = listOf("https://127.0.0.1:59123")
            JvmPlatformTestHooks.remoteTunnelBaseUrls.add("https://127.0.0.1:59123")
            val remoteTransport = FakeHubTransport()
            val remoteStore = ConsoleStore(storeScope, remoteTransport)
            remoteStore.bootstrapOrConnect()
            runCurrent()

            assertFalse(remoteStore.state.value.isLocalHubHost)
            remoteStore.openAddDirectoryFlow(selectAfterAdd = false)
            runCurrent()

            assertEquals(0, JvmPlatformTestHooks.localDirectoryPickCallCount)
            assertTrue(remoteStore.state.value.hostDirBrowserOpen)
            assertEquals("/home/dev", remoteStore.state.value.hostDirBrowserPath)

            // 3. Old Hub compatibility: METHOD_NOT_FOUND surfaces actionable upgrade hint without crashing
            val oldHubTransport = FakeHubTransport().apply {
                browseHostDirectoriesException = RpcCallException(
                    ErrorCode.METHOD_NOT_FOUND,
                    "Method not found: host.browseDirs",
                )
            }
            val oldHubStore = ConsoleStore(storeScope, oldHubTransport)
            oldHubStore.bootstrapOrConnect()
            runCurrent()

            oldHubStore.openAddDirectoryFlow()
            runCurrent()
            assertTrue(oldHubStore.state.value.hostDirBrowserOpen)
            assertTrue(
                oldHubStore.state.value.hostDirBrowserError.orEmpty().contains("升级并重启 Hub"),
            )
        } finally {
            storeScope.cancel()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun desktopRemoteHostBrowserAddsZeroSessionProjectAndRemovesWithConfirmation() {
        JvmPlatformTestHooks.candidateUrls = listOf("https://100.88.12.34:64450")
        val transport = FakeHubTransport().apply {
            customHubName = "CloudDevbox"
            browseHostDirectoriesHandler = { reqPath ->
                when (reqPath) {
                    null, "/data00/home/dev" -> HostDirBrowseResult(
                        path = "/data00/home/dev",
                        parentPath = "/data00/home",
                        homePath = "/data00/home/dev",
                        quickPaths = listOf(HostDirEntry("~", "/data00/home/dev")),
                        entries = listOf(
                            HostDirEntry("work", "/data00/home/dev/work"),
                        ),
                    )
                    "/data00/home/dev/work" -> HostDirBrowseResult(
                        path = "/data00/home/dev/work",
                        parentPath = "/data00/home/dev",
                        homePath = "/data00/home/dev",
                        quickPaths = listOf(HostDirEntry("~", "/data00/home/dev")),
                        entries = listOf(
                            HostDirEntry("gecko", "/data00/home/dev/work/gecko", isGitRepo = true),
                        ),
                    )
                    else -> HostDirBrowseResult(
                        path = "/data00/home/dev/work/gecko",
                        parentPath = "/data00/home/dev/work",
                        homePath = "/data00/home/dev",
                        isGitRepo = true,
                        quickPaths = listOf(HostDirEntry("~", "/data00/home/dev")),
                        entries = emptyList(),
                    )
                }
            }
        }

        runComposeUiTest {
            lateinit var store: ConsoleStore
            setContent {
                val scope = rememberCoroutineScope()
                val created = remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 1280.dp, height = 820.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitUntil(timeoutMillis = 5_000L) { store.state.value.hasEnteredWorkspace }
            waitForIdle()

            // Click add-directory in Desktop Sidebar on a remote host -> opens remote directory browser
            onNodeWithTag("drawer_btn_add_directory").assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithTag("desktop_host_dir_browser_dialog").assertIsDisplayed()

            // Navigate home -> work -> gecko and confirm adding
            onNodeWithTag("host_dir_entry_work").assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithTag("host_dir_entry_gecko").assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithTag("host_dir_browser_confirm_btn").assertIsDisplayed().performClick()
            waitForIdle()

            // Dialog closes and 0-session pinned project immediately appears in the left sidebar
            assertEquals(0, onAllNodesWithTag("desktop_host_dir_browser_dialog").fetchSemanticsNodes().size)
            onNodeWithTag("project_group_header_/data00/home/dev/work/gecko").assertIsDisplayed()

            // Hover project header -> click remove -> confirmation dialog -> confirm removes it
            onNodeWithTag("project_group_header_/data00/home/dev/work/gecko").performMouseInput { enter(center) }
            waitForIdle()
            onNodeWithTag("project_group_remove_/data00/home/dev/work/gecko").assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithText("移除项目目录？").assertIsDisplayed()
            onNodeWithTag("confirm_remove_project_dir_btn").performClick()
            waitForIdle()

            assertEquals(listOf("/data00/home/dev/work/gecko"), transport.removedWorkspacePaths)
            assertEquals(
                0,
                onAllNodesWithTag("project_group_header_/data00/home/dev/work/gecko").fetchSemanticsNodes().size,
            )
        }
    }
}
