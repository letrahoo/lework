package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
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
import dev.lework.protocol.SessionMeta
import dev.lework.protocol.SessionState
import dev.lework.protocol.SessionWorktreeInfo
import dev.lework.protocol.ViewerRole
import dev.lework.protocol.Workspace
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.FALLBACK_PROJECT_GROUP_KEY
import dev.lework.store.buildSessionProjectGroups
import dev.lework.store.projectDirectoryShortLabel
import dev.lework.ui.ConsoleApp
import dev.lework.ui.Everforest
import dev.lework.ui.WorkspacePickerSheet
import dev.lework.ui.desktop.DesktopWorkspaceHeader
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExactLaunchDirGroupingTest {

    @BeforeTest
    fun setup() {
        JvmPlatformTestHooks.reset()
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.savedToken = "test_token_exact_dir"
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

    private fun session(
        id: String,
        cwd: String,
        title: String,
        updatedAt: Long,
        customCwd: String? = null,
        worktree: SessionWorktreeInfo? = null,
    ): SessionMeta = SessionMeta(
        id = id,
        engineId = "agy",
        cwd = cwd,
        customCwd = customCwd,
        workspaces = listOf(cwd),
        worktree = worktree,
        title = title,
        state = SessionState.IDLE,
        createdAt = updatedAt - 100L,
        updatedAt = updatedAt,
        lastSeq = 2,
    )

    @Test
    fun splitsTopLevelLaunchDirsIndependentlyAndShowsHomeAsTildeWithoutCollidingWithSameNameChild() {
        val sessions = listOf(
            session("s_desktop", "/Users/alice/Desktop", "桌面临时任务", 5_000L),
            session("s_myproj", "/Users/alice/my-projects", "项目根目录总览", 4_000L),
            session("s_work", "/Users/alice/work", "工作目录任务", 3_000L),
            session("s_personal_dir", "/Users/alice/alice", "个人资料目录", 2_500L),
            session("s_repo", "/Users/alice/my-projects/app", "应用开发", 2_000L),
            session("s_home", "/Users/alice", "主目录或无工作区会话", 1_000L),
        )

        val groups = buildSessionProjectGroups(sessions)
        assertEquals(
            listOf("alice", "app", "Desktop", "my-projects", "work", "~"),
            groups.map { it.displayName },
        )
        assertEquals(
            listOf(
                "/Users/alice/alice",
                "/Users/alice/my-projects/app",
                "/Users/alice/Desktop",
                "/Users/alice/my-projects",
                "/Users/alice/work",
                FALLBACK_PROJECT_GROUP_KEY,
            ),
            groups.map { it.key },
        )

        // Concrete top-level dirs are first-class project groups (not fallback)
        for (group in groups.dropLast(1)) {
            assertFalse(group.isFallback, "Expected ${group.key} not to be fallback")
            assertEquals(group.key, group.fullPath)
        }
        // Only `$HOME` uses `~` fallback label and sorts at the bottom
        val homeGroup = groups.last()
        assertTrue(homeGroup.isFallback)
        assertEquals("~", homeGroup.displayName)
        assertEquals("~", homeGroup.compactPath)
        assertEquals(listOf("s_home"), homeGroup.sessions.map { it.id })

        // Consistent short labels across topbar / search / workspace sheet
        assertEquals("~", projectDirectoryShortLabel("/Users/alice"))
        assertEquals("~", projectDirectoryShortLabel("/data00/home/alice"))
        assertEquals("~", projectDirectoryShortLabel("/root"))
        assertEquals("alice", projectDirectoryShortLabel("/Users/alice/alice"))
        assertEquals("Desktop", projectDirectoryShortLabel("/Users/alice/Desktop"))
        assertEquals("my-projects", projectDirectoryShortLabel("/Users/alice/my-projects"))

        // ConsoleUiState.workspaceDisplayName renders `~` instead of raw username for home sessions
        val homeState = ConsoleUiState(
            sessions = listOf(session("s_home", "/Users/alice", "主目录会话", 1_000L)),
            activeSessionId = "s_home",
        )
        assertEquals("~", homeState.workspaceDisplayName)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun desktopSidebarHoverAndTopBarDropdownOpenMoveSessionWorkspaceDialog() {
        val transport = FakeHubTransport().apply {
            workspacesList = mutableListOf(
                Workspace(id = "ws_1", name = "app", path = "/Users/alice/my-projects/app", isGitRepo = true),
                Workspace(id = "ws_2", name = "notes", path = "/Users/alice/notes", pinned = true),
            )
            sessions.clear()
            sessions.addAll(
                listOf(
                    session("s_home", "/Users/alice", "主目录日常对话", 5_000L),
                    session("s_desktop", "/Users/alice/Desktop", "桌面草稿", 4_000L),
                ),
            )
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

            // Both `Desktop` and `~` render cleanly without "通用 / 主目录"
            onNodeWithTag("project_group_header_/Users/alice/Desktop").assertIsDisplayed()
            onNodeWithTag("project_group_header_$FALLBACK_PROJECT_GROUP_KEY").assertIsDisplayed()
            onNodeWithText("~").assertIsDisplayed()
            onNodeWithText("Desktop").assertIsDisplayed()

            // Hovering a session row exposes direct move-workspace action and opens move dialog
            onNodeWithTag("session_row_s_home").performMouseInput { enter(center) }
            waitForIdle()
            onNodeWithTag("session_move_workspace_s_home").assertIsDisplayed().performClick()
            waitForIdle()
            onNodeWithTag("desktop_move_session_workspace_dialog").assertIsDisplayed()
            onNodeWithText("~ (用户主目录)").assertIsDisplayed()

            // Move session to `/Users/alice/notes` in one click
            onNodeWithTag("move_session_workspace_item_/Users/alice/notes").performClick()
            waitForIdle()
            assertEquals(0, onAllNodesWithTag("desktop_move_session_workspace_dialog").fetchSemanticsNodes().size)
            assertEquals(
                "/Users/alice/notes",
                store.state.value.sessions.first { it.id == "s_home" }.cwd,
            )
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun workspacePickerSheetAndTopBarExposeMoveActionAndHideForWorktreeOrRestrictedRole() = runComposeUiTest {
        var movedFromSheet = 0
        var movedFromHeader = 0

        val homeSession = session("s_home", "/Users/alice", "主目录会话", 2_000L)
        val ownerState = ConsoleUiState(
            sessions = listOf(homeSession),
            activeSessionId = "s_home",
            workspaces = listOf(
                Workspace(id = "ws_notes", name = "notes", path = "/Users/alice/notes", pinned = true),
            ),
        )

        setContent {
            Surface(color = Everforest.Bg1) {
                Box(modifier = Modifier.size(width = 760.dp, height = 640.dp)) {
                    androidx.compose.foundation.layout.Column {
                        DesktopWorkspaceHeader(
                            state = ownerState,
                            activeSession = homeSession,
                            showExpandSidebarButton = false,
                            activeInspectorTab = null,
                            onExpandSidebar = {},
                            onToggleInspector = {},
                            onSelectSession = {},
                            onNewSession = {},
                            onOpenWorkspaceDialog = {},
                            onRenameSession = {},
                            onMoveSessionWorkspace = { movedFromHeader++ },
                            onToggleArchiveSession = {},
                        )
                        WorkspacePickerSheet(
                            state = ownerState,
                            onSelectPrimary = {},
                            onToggleExtra = {},
                            onBrowseWorkspaceFiles = {},
                            onStartNewInWorkspace = {},
                            onMoveActiveSessionWorkspace = { movedFromSheet++ },
                            onDone = {},
                        )
                    }
                }
            }
        }

        // WorkspacePickerSheet displays `~` and exposes "修改归属目录" button
        onNodeWithTag("workspace_btn_move_session_dir").assertIsDisplayed().performClick()
        assertEquals(1, movedFromSheet)

        // DesktopWorkspaceHeader switcher dropdown exposes "归类到项目目录…"
        onNodeWithTag("topbar_session_switcher").performClick()
        waitForIdle()
        onNodeWithTag("active_session_move_workspace_btn").assertIsDisplayed().performClick()
        assertEquals(1, movedFromHeader)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun workspacePickerSheetHidesMoveButtonForWorktreeAndFamilyMember() = runComposeUiTest {
        val worktreeSession = session(
            id = "s_wt",
            cwd = "/Users/alice/.lework-worktrees/app/feat-1",
            title = "独立分支会话",
            updatedAt = 2_000L,
            worktree = SessionWorktreeInfo(
                baseRepoPath = "/Users/alice/my-projects/app",
                worktreePath = "/Users/alice/.lework-worktrees/app/feat-1",
                branch = "lework/feat-1",
            ),
        )
        val familyHomeSession = session("s_fam", "/Users/alice", "受限会话", 2_000L)

        setContent {
            Surface(color = Everforest.Bg1) {
                androidx.compose.foundation.layout.Column {
                    WorkspacePickerSheet(
                        state = ConsoleUiState(
                            sessions = listOf(worktreeSession),
                            activeSessionId = "s_wt",
                        ),
                        onSelectPrimary = {},
                        onToggleExtra = {},
                        onBrowseWorkspaceFiles = {},
                        onStartNewInWorkspace = {},
                        onMoveActiveSessionWorkspace = {},
                        onDone = {},
                    )
                    WorkspacePickerSheet(
                        state = ConsoleUiState(
                            sessions = listOf(familyHomeSession),
                            activeSessionId = "s_fam",
                            viewerRole = ViewerRole.FAMILY_MEMBER,
                        ),
                        onSelectPrimary = {},
                        onToggleExtra = {},
                        onBrowseWorkspaceFiles = {},
                        onStartNewInWorkspace = {},
                        onMoveActiveSessionWorkspace = {},
                        onDone = {},
                    )
                }
            }
        }

        onAllNodesWithTag("workspace_btn_move_session_dir").assertCountEquals(0)
    }
}
