package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.ConsoleStore
import dev.lework.transport.HubTransport
import dev.lework.ui.ConsoleApp
import kotlinx.coroutines.CoroutineScope
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ScopedFamilyWorkspaceUiTest {

    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    private class ScopedFamilyTransport(
        private val base: FakeHubTransport = FakeHubTransport(),
        val rootPath: String = "/tmp/scoped-member/workspace",
        val notesPath: String = "/tmp/scoped-member/workspace/notes",
    ) : HubTransport by base {
        val createdDirectories = mutableListOf<Pair<String, String>>()
        val upsertedAutomations = mutableListOf<AutomationInput>()
        val listCheckpointsCalls = mutableListOf<String>()

        private val mutableWorkspaces = mutableListOf(
            Workspace(id = "ws_root", name = "workspace", path = rootPath, pinned = true),
            Workspace(id = "ws_notes", name = "notes", path = notesPath, isGitRepo = true),
        )

        private val rootEntries = mutableListOf(
            FsEntry(name = "notes", path = notesPath, isDirectory = true, size = 0),
            FsEntry(name = "ABOUT.md", path = "$rootPath/ABOUT.md", isDirectory = false, size = 128),
        )

        private val notesEntries = mutableListOf(
            FsEntry(name = "journal.md", path = "$notesPath/journal.md", isDirectory = false, size = 64),
        )

        private val storedAutomations = mutableListOf<AutomationDefinition>()

        private val sandboxEngine = EngineInfo(
            id = "isolated-agy",
            displayName = "Isolated Agy",
            kind = EngineKind.EMBEDDED,
            engineFamily = "agy",
            status = EngineStatus(installed = true, ready = true),
            capabilities = EngineCapabilities(
                permissions = true,
                images = true,
                modelSwitch = true,
                modes = true,
                history = true,
                cancel = true,
                requiresWorkspace = true,
            ),
            models = listOf(EngineModelSpec(id = "gemini-pro", name = "Gemini Pro")),
            defaultModel = "gemini-pro",
            isPlugin = true,
        )

        override suspend fun connectAndHello(
            wsUrl: String,
            token: String,
            platformName: String,
        ): HubHelloResult {
            val h = base.connectAndHello(wsUrl, token, platformName)
            return h.copy(
                viewerRole = ViewerRole.FAMILY_MEMBER,
                brand = HubBrand(title = "Home"),
                capabilities = listOf(
                    "stream.seq-resume.v1",
                    "approval.interactive.v1",
                    "workspace.fs-readonly.v1",
                    "workspace.fs-mkdir.v1",
                    "workspace.git-readonly.v1",
                    "session.moveWorkspace.v1",
                    "feature.artifacts.v1",
                    "feature.automations.v1",
                    "client.attention.v1",
                    HUB_PLUGINS_CAPABILITY,
                ),
            )
        }

        override suspend fun fetchStatus(): HubStatusResult {
            val s = base.fetchStatus()
            return s.copy(
                viewerRole = ViewerRole.FAMILY_MEMBER,
                brand = HubBrand(title = "Home"),
                engines = listOf(sandboxEngine),
            )
        }

        override suspend fun listWorkspaces(): List<Workspace> = mutableWorkspaces.toList()

        override suspend fun listDirectory(path: String): FsListResult {
            val normalized = path.trimEnd('/')
            return when (normalized) {
                notesPath -> FsListResult(path = notesPath, entries = notesEntries.toList())
                else -> FsListResult(path = rootPath, entries = rootEntries.toList())
            }
        }

        override suspend fun createDirectory(path: String, name: String): FsMkdirResult {
            createdDirectories.add(path to name)
            val createdPath = "${path.trimEnd('/')}/$name"
            val entry = FsEntry(name = name, path = createdPath, isDirectory = true, size = 0)
            if (path.trimEnd('/') == rootPath) {
                rootEntries.add(entry)
                mutableWorkspaces.add(Workspace(id = "ws_$name", name = name, path = createdPath))
            } else if (path.trimEnd('/') == notesPath) {
                notesEntries.add(entry)
            }
            return FsMkdirResult(
                path = createdPath,
                entry = entry,
                workspaces = mutableWorkspaces.toList(),
            )
        }

        override suspend fun fetchGitStatus(path: String): GitStatusResult = GitStatusResult(
            path = path,
            isGitRepo = true,
            branch = "main",
            files = listOf(
                GitChangedFileEntry(
                    path = "journal.md",
                    status = "modified",
                    staged = false,
                    unstaged = true,
                    additions = 3,
                    deletions = 1,
                ),
            ),
            totalAdditions = 3,
            totalDeletions = 1,
            ghAvailable = false,
        )

        override suspend fun listCheckpoints(sessionId: String): List<CheckpointInfo> {
            listCheckpointsCalls.add(sessionId)
            return emptyList()
        }

        override suspend fun listAutomations(): AutomationListResult = AutomationListResult(
            automations = storedAutomations.toList(),
            inboxCount = 0,
            runningCount = 0,
            hostTimezone = "Asia/Shanghai",
        )

        override suspend fun listAutomationRuns(
            automationId: String?,
            onlyInbox: Boolean?,
            limit: Int?,
        ): AutomationRunsResult = AutomationRunsResult(runs = emptyList(), inboxCount = 0)

        override suspend fun upsertAutomation(input: AutomationInput): AutomationUpsertResult {
            upsertedAutomations.add(input)
            val created = AutomationDefinition(
                id = "auto_${storedAutomations.size + 1}",
                name = input.name,
                prompt = input.prompt,
                enabled = input.enabled ?: true,
                schedule = input.schedule,
                cwd = input.cwd,
                engineId = input.engineId,
                mode = input.mode ?: SessionMode.AUTO,
                workspaceStrategy = input.workspaceStrategy ?: AutomationWorkspaceStrategy.DIRECT,
                createdAt = 1_000L,
                updatedAt = 1_000L,
            )
            storedAutomations.add(created)
            return AutomationUpsertResult(automation = created, automations = storedAutomations.toList())
        }
    }

    @Test
    fun `desktop scoped family member unlocks inspector files, mkdir, read-only diff, and direct automations while keeping host controls hidden`() =
        runDesktopComposeUiTest(width = 1320, height = 840) {
            JvmPlatformTestHooks.simulateDesktopLayout = true
            val transport = ScopedFamilyTransport()

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 1280.dp, height = 800.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            // Capabilities enabled for scoped family member, owner-only chrome stays hidden
            assertTrue(store.state.value.isFamilyMemberRole)
            assertTrue(store.state.value.canBrowseActiveWorkspaceFiles)
            assertTrue(store.state.value.canCreateWorkspaceSubdirectory)
            assertTrue(store.state.value.canInspectScopedGitDiff)
            assertTrue(store.state.value.automationSupported)

            onNodeWithTag("topbar_btn_inspector").assertExists()
            onNodeWithTag("drawer_btn_automations").assertExists()
            onNodeWithTag("topbar_btn_terminal").assertDoesNotExist()
            onNodeWithTag("drawer_btn_usage").assertDoesNotExist()

            // Open Inspector -> defaults to Files tab, at jail root no up-arrow!
            onNodeWithTag("topbar_btn_inspector").performClick()
            waitForIdle()
            onNodeWithTag("inspector_tab_files").assertExists()
            onNodeWithTag("inspector_tab_diff").assertExists()
            onNodeWithTag("inspector_tab_pull_requests").assertDoesNotExist()
            assertFalse(store.state.value.canNavigateUpInFileBrowser)
            onNodeWithTag("files_btn_navigate_up").assertDoesNotExist()

            // Create subdirectory inside jail root via UI dialog
            onNodeWithTag("files_btn_new_folder").performClick()
            waitForIdle()
            onNodeWithTag("files_new_folder_dialog").assertIsDisplayed()
            onNodeWithTag("files_new_folder_input").performTextInput("health-notes")
            onNodeWithTag("files_new_folder_confirm").performClick()
            waitForIdle()

            assertEquals(listOf(transport.rootPath to "health-notes"), transport.createdDirectories)
            onNodeWithTag("files_new_folder_dialog").assertDoesNotExist()

            // Navigate into child folder -> up-arrow appears; clicking it returns to jail root and stops
            runOnIdle { store.browseDirectory(transport.notesPath) }
            waitForIdle()
            assertTrue(store.state.value.canNavigateUpInFileBrowser)
            onNodeWithTag("files_btn_navigate_up").assertExists().performClick()
            waitForIdle()
            assertEquals(transport.rootPath, store.state.value.currentBrowsePath)
            assertFalse(store.state.value.canNavigateUpInFileBrowser)
            onNodeWithTag("files_btn_navigate_up").assertDoesNotExist()

            // Switch to Diff tab -> read-only mode (no commit/stage/checkpoints, zero checkpoint.list RPCs)
            onNodeWithTag("inspector_tab_diff").performClick()
            waitForIdle()
            onNodeWithTag("diff_segmented_tabs").assertDoesNotExist()
            onNodeWithTag("git_commit_publish_card").assertDoesNotExist()
            onNodeWithTag("btn_stage_all").assertDoesNotExist()
            assertTrue(transport.listCheckpointsCalls.isEmpty())

            // Open Automations dialog -> editor hides worktree strategy and submits DIRECT automation
            onNodeWithTag("drawer_btn_automations").performClick()
            waitForIdle()
            onNodeWithTag("automations_sheet").assertIsDisplayed()
            onNodeWithTag("automations_empty_btn_create").performClick()
            waitForIdle()
            onNodeWithTag("automation_toggle_advanced").performClick()
            waitForIdle()
            onNodeWithTag("automation_strategy_worktree").assertDoesNotExist()

            onNodeWithTag("automation_input_name").performTextInput("晨间计划")
            onNodeWithTag("automation_input_prompt").performTextInput("帮我整理今天日程")
            onNodeWithTag("automation_editor_save").performClick()
            waitForIdle()

            assertEquals(1, transport.upsertedAutomations.size)
            assertEquals(AutomationWorkspaceStrategy.DIRECT, transport.upsertedAutomations.single().workspaceStrategy)
        }

    @Test
    fun `mobile scoped family member unlocks files, read-only diff, notifications, and automations while keeping usage and PR hidden`() =
        runComposeUiTest {
            JvmPlatformTestHooks.simulateDesktopLayout = false
            val transport = ScopedFamilyTransport()

            lateinit var store: ConsoleStore
            setContent {
                val scope: CoroutineScope = rememberCoroutineScope()
                val created = androidx.compose.runtime.remember { ConsoleStore(scope, transport) }
                store = created
                Box(modifier = Modifier.size(width = 420.dp, height = 860.dp)) {
                    ConsoleApp(externalStore = created, autoBootstrap = true)
                }
            }
            waitForIdle()

            onNodeWithTag("topbar_btn_files").assertExists()
            onNodeWithTag("topbar_btn_diff").assertExists()
            onNodeWithTag("topbar_btn_github_pr").assertDoesNotExist()

            onNodeWithTag("topbar_btn_menu").performClick()
            waitForIdle()
            onNodeWithTag("drawer_btn_notifications").assertExists()
            onNodeWithTag("drawer_btn_automations").assertExists()
            onNodeWithTag("drawer_btn_usage").assertDoesNotExist()
        }
}
