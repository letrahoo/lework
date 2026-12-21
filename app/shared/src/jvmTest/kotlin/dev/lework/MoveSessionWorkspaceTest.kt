package dev.lework

import androidx.compose.material3.Surface
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.SavedSessionPrefs
import dev.lework.protocol.ErrorCode
import dev.lework.protocol.HostDirEntry
import dev.lework.protocol.ProtocolJson
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionSetWorkspaceResult
import dev.lework.protocol.SessionState
import dev.lework.protocol.Workspace
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.FALLBACK_PROJECT_GROUP_KEY
import dev.lework.store.buildSessionProjectGroups
import dev.lework.transport.RpcCallException
import dev.lework.ui.Everforest
import dev.lework.ui.MoveSessionWorkspaceContent
import dev.lework.ui.collectMoveWorkspaceCandidates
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoveSessionWorkspaceTest {

    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_token_move_session_ws"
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
    fun protocolWireCompatibilityForCustomCwdAndSetWorkspaceResult() {
        val decoded = ProtocolJson.decodeFromString(
            SessionSetWorkspaceResult.serializer(),
            """{
              "session": {
                "id": "host:agy:move-1",
                "engineId": "agy",
                "cwd": "/Users/dev/letra",
                "customCwd": "/Users/dev/letra",
                "workspaces": ["/Users/dev/letra"],
                "title": "健身与饮食",
                "state": "idle",
                "createdAt": 1000,
                "updatedAt": 2000,
                "lastSeq": 1
              },
              "workspaces": [
                {"id": "ws_1", "name": "letra", "path": "/Users/dev/letra", "pinned": true}
              ]
            }""",
        )
        assertEquals("/Users/dev/letra", decoded.session.customCwd)
        assertEquals(1, decoded.workspaces?.size)
        assertTrue(decoded.workspaces?.single()?.pinned == true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun moveSessionOutOfFallbackGroupAutoAddsExternalProjectRestoresAndRollsBackOnError() = runTest {
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val transport = FakeHubTransport().apply {
                workspacesList = mutableListOf(
                    Workspace(id = "ws_lework", name = "lework", path = "/Users/dev/my-projects/lework", isGitRepo = true),
                )
                sessions.clear()
                sessions.add(
                    SessionMeta(
                        id = "host:agy:home-chat-1",
                        engineId = "agy",
                        cwd = "/Users/dev",
                        workspaces = listOf("/Users/dev"),
                        title = "健身与日常计划",
                        state = SessionState.IDLE,
                        createdAt = 1_000L,
                        updatedAt = 2_000L,
                        lastSeq = 3,
                    ),
                )
            }
            JvmPlatformTestHooks.candidateUrls = listOf("https://127.0.0.1:64450")

            val store = ConsoleStore(storeScope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            // Initially in `~` home directory group
            val initialGroups = buildSessionProjectGroups(
                sessions = store.state.value.sessions,
                workspaces = store.state.value.workspaces,
                includePinnedWorkspaces = true,
            )
            assertEquals(listOf(FALLBACK_PROJECT_GROUP_KEY), initialGroups.map { it.key })
            assertEquals(listOf("~"), initialGroups.map { it.displayName })

            // Collapse target group first to verify move automatically expands it
            store.toggleProjectGroupCollapsed("/Users/dev/my-projects/lework")
            assertTrue("/Users/dev/my-projects/lework" in store.state.value.collapsedProjectGroupKeys)

            // 1. Move to existing workspace
            store.moveSessionToWorkspace("host:agy:home-chat-1", "/Users/dev/my-projects/lework")
            runCurrent()

            val afterExisting = store.state.value.sessions.single { it.id == "host:agy:home-chat-1" }
            assertEquals("/Users/dev/my-projects/lework", afterExisting.cwd)
            assertEquals("/Users/dev/my-projects/lework", afterExisting.customCwd)
            assertFalse("/Users/dev/my-projects/lework" in store.state.value.collapsedProjectGroupKeys)
            assertEquals("已将会话归类到「lework」", store.state.value.workspaceActionNotice)
            assertNull(store.state.value.workspaceActionError)

            // 2. Move to external host directory -> auto-registers pinned workspace
            store.moveSessionToWorkspace("host:agy:home-chat-1", "/Users/dev/letra")
            runCurrent()

            val afterExternal = store.state.value.sessions.single { it.id == "host:agy:home-chat-1" }
            assertEquals("/Users/dev/letra", afterExternal.cwd)
            assertEquals("/Users/dev/letra", afterExternal.customCwd)
            assertTrue(store.state.value.workspaces.any { it.path == "/Users/dev/letra" && it.pinned })
            assertEquals("已将会话归类到「letra」", store.state.value.workspaceActionNotice)

            // 3. Restore original directory with empty cwd
            store.moveSessionToWorkspace("host:agy:home-chat-1", "")
            runCurrent()

            val restored = store.state.value.sessions.single { it.id == "host:agy:home-chat-1" }
            assertEquals("/Users/dev", restored.cwd)
            assertNull(restored.customCwd)
            assertEquals("已恢复会话原始目录", store.state.value.workspaceActionNotice)

            // 4. Error rollback (old Hub returning METHOD_NOT_FOUND shows friendly Chinese upgrade guidance)
            transport.setSessionWorkspaceException = RpcCallException(ErrorCode.METHOD_NOT_FOUND, "Unknown method")
            store.moveSessionToWorkspace("host:agy:home-chat-1", "/Users/dev/my-projects/lework")
            runCurrent()

            val rolledBack = store.state.value.sessions.single { it.id == "host:agy:home-chat-1" }
            assertEquals("/Users/dev", rolledBack.cwd)
            assertNull(rolledBack.customCwd)
            val err = store.state.value.workspaceActionError
            assertNotNull(err)
            assertTrue(err.contains("版本过旧"))
        } finally {
            storeScope.cancel()
        }
    }

    @Test
    fun collectMoveWorkspaceCandidatesFiltersHomeRootPreservesConcreteSubdirsAndPrioritizesPinned() {
        val state = ConsoleUiState(
            workspaces = listOf(
                Workspace(id = "ws_home", name = "dev", path = "/Users/dev"),
                Workspace(id = "ws_container", name = "my-projects", path = "/Users/dev/my-projects"),
                Workspace(id = "ws_repo", name = "lework", path = "/Users/dev/my-projects/lework", isGitRepo = true),
                Workspace(id = "ws_pin", name = "letra", path = "/Users/dev/letra", pinned = true),
            ),
            sessions = listOf(
                SessionMeta(
                    id = "s1",
                    engineId = "agy",
                    cwd = "/Users/dev/ai/about-letra",
                    title = "自我介绍",
                    state = SessionState.IDLE,
                    createdAt = 1L,
                    updatedAt = 2L,
                    lastSeq = 1,
                ),
            ),
        )
        val candidates = collectMoveWorkspaceCandidates(state = state, targetHostId = null)
        assertEquals(
            listOf(
                "/Users/dev/letra",
                "/Users/dev/ai/about-letra",
                "/Users/dev/my-projects/lework",
                "/Users/dev/my-projects",
            ),
            candidates.map { it.path },
        )
        assertTrue(candidates.first().isPinned)
        assertTrue(candidates.any { it.path == "/Users/dev/my-projects/lework" && it.isGitRepo })
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun moveSessionWorkspaceDialogSingleClickMoveConditionalRestoreAndInlineHostBrowser() = runComposeUiTest {
        val selectedPaths = mutableListOf<String>()
        var restoreCount = 0
        var browsedInitial = false

        val homeSession = SessionMeta(
            id = "host:agy:home-1",
            engineId = "agy",
            cwd = "/Users/dev",
            title = "健身计划讨论",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 1,
        )
        val baseState = ConsoleUiState(
            workspaces = listOf(
                Workspace(id = "ws_pin", name = "letra", path = "/Users/dev/letra", pinned = true),
                Workspace(id = "ws_repo", name = "lework", path = "/Users/dev/my-projects/lework", isGitRepo = true),
            ),
            hostDirBrowserPath = "/Users/dev/letra",
            hostDirBrowserHomePath = "/Users/dev",
            hostDirBrowserParentPath = "/Users/dev",
            hostDirBrowserEntries = listOf(
                HostDirEntry(name = "docs", path = "/Users/dev/letra/docs", isGitRepo = false),
            ),
        )

        setContent {
            Surface(color = Everforest.Bg1) {
                MoveSessionWorkspaceContent(
                    session = homeSession,
                    hostId = null,
                    state = baseState,
                    onSelectWorkspace = { selectedPaths.add(it) },
                    onRestoreOriginalWorkspace = { restoreCount++ },
                    onBrowseHostDir = { browsedInitial = true },
                    onDismiss = {},
                )
            }
        }

        // Restore button hidden when session has no customCwd
        onNodeWithTag("move_session_workspace_dialog").assertIsDisplayed()
        onAllNodesWithTag("move_session_workspace_restore_btn").assertCountEquals(0)
        onNodeWithText("~ (用户主目录)").assertIsDisplayed()

        // Single click candidate moves immediately
        onNodeWithTag("move_session_workspace_item_/Users/dev/letra").performClick()
        assertEquals(listOf("/Users/dev/letra"), selectedPaths)

        // Switching to inline host browser allows confirming even an already-pinned directory
        onNodeWithTag("move_session_workspace_browse_btn").performClick()
        assertTrue(browsedInitial)
        onNodeWithTag("host_dir_browser_content").assertIsDisplayed()
        onNodeWithTag("host_dir_browser_confirm_btn").performClick()
        assertEquals(listOf("/Users/dev/letra", "/Users/dev/letra"), selectedPaths)
        assertEquals(0, restoreCount)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun moveSessionWorkspaceDialogShowsRestoreButtonWhenCustomCwdIsSet() = runComposeUiTest {
        var restored = false
        val movedSession = SessionMeta(
            id = "host:agy:home-2",
            engineId = "agy",
            cwd = "/Users/dev/letra",
            customCwd = "/Users/dev/letra",
            title = "已归类的会话",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 1,
        )
        val state = ConsoleUiState(
            workspaces = listOf(
                Workspace(id = "ws_pin", name = "letra", path = "/Users/dev/letra", pinned = true),
            ),
        )

        setContent {
            Surface(color = Everforest.Bg1) {
                MoveSessionWorkspaceContent(
                    session = movedSession,
                    hostId = null,
                    state = state,
                    onSelectWorkspace = {},
                    onRestoreOriginalWorkspace = { restored = true },
                    onBrowseHostDir = {},
                    onDismiss = {},
                )
            }
        }

        onNodeWithTag("move_session_workspace_restore_btn").assertIsDisplayed().performClick()
        assertTrue(restored)
    }
}
