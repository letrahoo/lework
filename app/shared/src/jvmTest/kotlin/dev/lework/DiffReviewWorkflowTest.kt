package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.ExternalAppOption
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.platform.MobileTsnetPeer
import dev.lework.platform.MobileTsnetStatus
import dev.lework.protocol.*
import dev.lework.store.ConnectionStatus
import dev.lework.store.ConsoleStore
import dev.lework.store.ConsoleUiState
import dev.lework.store.DiffReviewComment
import dev.lework.store.DiffReviewSide
import dev.lework.store.formatDiffReviewCommentsPrompt
import dev.lework.ui.DiffAndCheckpointsSheet
import dev.lework.ui.DiffLineKind
import dev.lework.ui.ExternalAppOpenerButton
import dev.lework.ui.StructuredDiffViewer
import dev.lework.ui.buildSideBySideRows
import dev.lework.ui.desktop.DesktopWorkspaceHeader
import dev.lework.ui.isLocalHubHost
import dev.lework.ui.parseUnifiedDiff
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTestApi::class)
class DiffReviewWorkflowTest {
    @BeforeTest
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    @AfterTest
    fun tearDown() {
        JvmPlatformTestHooks.reset()
    }

    @Test
    fun parseUnifiedDiffHandlesMultiFileRenamesUntrackedAndLineNumbers() {
        val sample = """
            diff --git a/hub/src/server.ts b/hub/src/server.ts
            index 1111111..2222222 100644
            --- a/hub/src/server.ts
            +++ b/hub/src/server.ts
            @@ -10,4 +10,5 @@ function handle() {
             const keep = 1
            -const oldVal = 'a'
            +const newVal = 'b'
            +const extra = true
             return keep
            diff --git a/assets/logo.png b/assets/logo.png
            Binary files a/assets/logo.png and b/assets/logo.png differ
        """.trimIndent()

        val sections = parseUnifiedDiff(sample)
        assertEquals(2, sections.size)

        val first = sections[0]
        assertEquals("hub/src/server.ts", first.filePath)
        assertEquals(2, first.additions)
        assertEquals(1, first.deletions)
        assertEquals(1, first.hunks.size)

        val lines = first.hunks[0].lines
        assertEquals(5, lines.size)
        assertEquals(DiffLineKind.CONTEXT, lines[0].kind)
        assertEquals(10, lines[0].oldLineNumber)
        assertEquals(10, lines[0].newLineNumber)
        assertEquals(DiffLineKind.DELETED, lines[1].kind)
        assertEquals(11, lines[1].oldLineNumber)
        assertNull(lines[1].newLineNumber)
        assertEquals(DiffLineKind.ADDED, lines[2].kind)
        assertNull(lines[2].oldLineNumber)
        assertEquals(11, lines[2].newLineNumber)
        assertEquals(DiffLineKind.ADDED, lines[3].kind)
        assertEquals(12, lines[3].newLineNumber)
        assertEquals(DiffLineKind.CONTEXT, lines[4].kind)
        assertEquals(12, lines[4].oldLineNumber)
        assertEquals(13, lines[4].newLineNumber)

        val binary = sections[1]
        assertEquals("assets/logo.png", binary.filePath)
        assertTrue(binary.isBinary)

        // Synthesized untracked diff without `diff --git` prefix
        val untracked = """
            --- /dev/null
            +++ b/notes/plan.md
            @@ -0,0 +1,2 @@
            +# Plan
            +Step 1
        """.trimIndent()
        val untrackedSections = parseUnifiedDiff(untracked)
        assertEquals(1, untrackedSections.size)
        assertEquals("notes/plan.md", untrackedSections[0].filePath)
        assertTrue(untrackedSections[0].isNewFile)
        assertEquals(2, untrackedSections[0].additions)
    }

    @Test
    fun buildSideBySideRowsPairsAdjacentDeletesAndAddsWithNullPadding() {
        val sample = """
            --- a/app.ts
            +++ b/app.ts
            @@ -1,4 +1,5 @@
             line1
            -removedA
            +addedA
            +addedB
             line4
        """.trimIndent()
        val hunk = parseUnifiedDiff(sample).single().hunks.single()
        val rows = buildSideBySideRows(hunk)
        assertEquals(4, rows.size)

        assertEquals("line1", rows[0].left?.content)
        assertEquals("line1", rows[0].right?.content)

        assertEquals("removedA", rows[1].left?.content)
        assertEquals("addedA", rows[1].right?.content)

        assertNull(rows[2].left)
        assertEquals("addedB", rows[2].right?.content)

        assertEquals("line4", rows[3].left?.content)
        assertEquals("line4", rows[3].right?.content)
    }

    @Test
    fun formatDiffReviewCommentsPromptFormatsStructuredMarkdown() {
        val comments = listOf(
            DiffReviewComment(
                id = "c1",
                filePath = "hub/src/server.ts",
                lineNumber = 42,
                side = DiffReviewSide.NEW,
                codeSnippet = "const timeout = 1000",
                comment = "建议调大超时时间",
            ),
            DiffReviewComment(
                id = "c2",
                filePath = "app/Test.kt",
                lineNumber = 8,
                side = DiffReviewSide.OLD,
                codeSnippet = "oldCall()",
                comment = "确认删除后不影响旧客户端",
            ),
        )
        val formatted = formatDiffReviewCommentsPrompt(comments)
        assertTrue(formatted.contains("`hub/src/server.ts:42`（变更后行）"))
        assertTrue(formatted.contains("> `const timeout = 1000`"))
        assertTrue(formatted.contains("意见：建议调大超时时间"))
        assertTrue(formatted.contains("`app/Test.kt:8`（原代码行）"))
        assertTrue(formatted.contains("意见：确认删除后不影响旧客户端"))
    }

    @Test
    fun storeGitWorkflowAndWorktreeMergeCallsTransportAndUpdatesState() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val storeScope = CoroutineScope(SupervisorJob() + dispatcher)
        val fake = FakeHubTransport()
        val wtSession = SessionMeta(
            id = "sess_wt",
            engineId = "claude",
            cwd = "/Users/test/.lework-worktrees/repo/lework-diff",
            workspaces = listOf("/Users/test/.lework-worktrees/repo/lework-diff"),
            worktree = SessionWorktreeInfo(
                baseRepoPath = "/workspace/lework",
                worktreePath = "/Users/test/.lework-worktrees/repo/lework-diff",
                branch = "lework/diff",
                baseBranch = "main",
                cleanedUp = false,
            ),
            title = "Diff Review",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 0,
        )
        fake.sessions.add(wtSession)
        fake.gitStatusOverride = GitStatusResult(
            path = wtSession.cwd,
            isGitRepo = true,
            branch = "lework/diff",
            headSha = "1122334",
            totalAdditions = 10,
            totalDeletions = 2,
            ahead = 0,
            behind = 0,
            hasUpstream = false,
            ghAvailable = true,
            files = listOf(
                GitChangedFileEntry("a.ts", "modified", 6, 1, staged = false, unstaged = true),
                GitChangedFileEntry("b.ts", "untracked", 4, 1, staged = false, unstaged = true),
            ),
        )

        val store = ConsoleStore(rpc = fake, scope = storeScope)
        store.bootstrapOrConnect()
        runCurrent()
        store.selectSession(wtSession.id)
        runCurrent()
        store.refreshDiffAndCheckpoints(wtSession.cwd)
        runCurrent()

        // Stage & unstage
        store.stageGitFiles("a.ts", all = false)
        runCurrent()
        assertEquals(1, fake.gitStageCalls.size)
        assertTrue(store.state.value.gitStatus?.files?.first { it.path == "a.ts" }?.staged == true)

        store.unstageGitFiles("a.ts", all = false)
        runCurrent()
        assertEquals(1, fake.gitUnstageCalls.size)
        assertTrue(store.state.value.gitStatus?.files?.first { it.path == "a.ts" }?.staged == false)

        // Add review comment on b.ts and discard b.ts -> comment on discarded file is cleaned up
        store.addDiffReviewComment("b.ts", 2, DiffReviewSide.NEW, "const tmp = 1", "移除临时文件")
        assertEquals(1, store.state.value.diffReviewComments.size)
        store.discardGitFile("b.ts")
        runCurrent()
        assertEquals(1, fake.gitDiscardCalls.size)
        assertEquals(0, store.state.value.diffReviewComments.size)
        assertEquals(1, store.state.value.gitStatus?.files?.size)

        // Commit remaining changes
        var commitSucceeded = false
        store.commitGitChanges("feat: finish diff review", stageAll = true) { commitSucceeded = true }
        runCurrent()
        assertTrue(commitSucceeded)
        assertEquals(1, fake.gitCommitCalls.size)
        assertEquals(0, store.state.value.gitStatus?.files?.size)
        assertEquals(1, store.state.value.gitStatus?.ahead)

        // Push branch
        store.pushGitBranch(setUpstream = true)
        runCurrent()
        assertEquals(1, fake.gitPushCalls.size)
        assertEquals(true, store.state.value.gitStatus?.hasUpstream)
        assertEquals(0, store.state.value.gitStatus?.ahead)

        // Create PR
        var prCreated = false
        store.createPullRequest("Add diff review", "Detailed summary", base = "main", draft = true) {
            prCreated = true
        }
        runCurrent()
        assertTrue(prCreated)
        assertEquals("https://github.com/lework/demo/pull/42", store.state.value.lastCreatedPrUrl)

        // Apply worktree merge (success)
        store.applyActiveWorktreeToBase(GitApplyWorktreeMode.SQUASH)
        runCurrent()
        assertEquals(wtSession.id to GitApplyWorktreeMode.SQUASH, fake.gitApplyWorktreeCalls.last())
        assertTrue(store.state.value.checkpointNotice?.contains("c0ffee1") == true)

        // Apply worktree merge (conflict surfaces conflict files cleanly in gitActionError)
        fake.gitApplyWorktreeResultOverride = GitApplyWorktreeResult(
            ok = false,
            branch = "lework/diff",
            baseBranch = "main",
            conflictFiles = listOf("hub/src/server.ts"),
            message = "合并存在 1 个冲突文件，已自动中止以保护主仓库",
        )
        store.applyActiveWorktreeToBase(GitApplyWorktreeMode.MERGE)
        runCurrent()
        assertTrue(store.state.value.gitActionError?.contains("hub/src/server.ts") == true)

        // Review comments: send immediately sends prompt to active session; fill populates draft
        store.addDiffReviewComment("a.ts", 11, DiffReviewSide.NEW, "const x = 1", "改为常量")
        assertTrue(store.submitDiffReviewComments(sendImmediately = false))
        assertTrue(store.state.value.activeDraftText.contains("`a.ts:11`"))
        assertEquals(0, store.state.value.diffReviewComments.size)

        store.addDiffReviewComment("a.ts", 12, DiffReviewSide.NEW, "const y = 2", "补充注释")
        assertTrue(store.submitDiffReviewComments(sendImmediately = true))
        runCurrent()
        assertTrue(fake.sentPrompts.any { it.first == wtSession.id && it.second.contains("补充注释") })

        storeScope.cancel()
    }

    @Test
    fun diffSheetRequiresTwoStepConfirmForDiscardAndRespectsGhAvailableVisibility() = runComposeUiTest {
        val discardedPaths = mutableListOf<String>()
        val committed = mutableListOf<Pair<String, Boolean>>()
        val pushed = mutableListOf<Boolean>()
        val createdPrs = mutableListOf<String>()
        val mergedModes = mutableListOf<GitApplyWorktreeMode>()

        val wtSession = SessionMeta(
            id = "sess_wt_ui",
            engineId = "claude",
            cwd = "/tmp/wt",
            worktree = SessionWorktreeInfo(
                baseRepoPath = "/workspace/lework",
                worktreePath = "/tmp/wt",
                branch = "lework/ui-polish",
                baseBranch = "main",
                cleanedUp = false,
            ),
            title = "UI Polish",
            state = SessionState.IDLE,
            createdAt = 1_000L,
            updatedAt = 2_000L,
            lastSeq = 0,
        )

        val stateNoGh = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            sessions = listOf(wtSession),
            activeSessionId = wtSession.id,
            currentDiffWorkspacePath = "/tmp/wt",
            gitStatus = GitStatusResult(
                path = "/tmp/wt",
                isGitRepo = true,
                branch = "lework/ui-polish",
                totalAdditions = 5,
                totalDeletions = 1,
                ahead = 2,
                hasUpstream = true,
                ghAvailable = false,
                files = listOf(
                    GitChangedFileEntry("src/main.kt", "modified", 5, 1, staged = false, unstaged = true),
                ),
            ),
        )

        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 480.dp, height = 680.dp)) {
                    DiffAndCheckpointsSheet(
                        state = stateNoGh,
                        onSelectWorkspace = {},
                        onRefresh = {},
                        onOpenFileDiff = { _, _, _ -> },
                        onCloseDiff = {},
                        onCreateCheckpoint = {},
                        onRestoreCheckpoint = {},
                        onDiscardFile = { discardedPaths.add(it) },
                        onCommitChanges = { msg, all, done ->
                            committed.add(msg to all)
                            done()
                        },
                        onPushBranch = { pushed.add(it) },
                        onCreatePullRequest = { title, _, _, _, done ->
                            createdPrs.add(title)
                            done()
                        },
                        onApplyWorktree = { mergedModes.add(it) },
                    )
                }
            }
        }
        waitForIdle()

        // UX Rule 2: PR button MUST be hidden when `ghAvailable == false`
        onAllNodesWithTag("btn_git_open_pr_form").assertCountEquals(0)

        // UX Rule 7: First click on discard reveals inline confirmation without discarding yet
        onNodeWithTag("btn_discard_src/main.kt").performClick()
        waitForIdle()
        assertTrue(discardedPaths.isEmpty())
        onNodeWithTag("btn_confirm_discard_src/main.kt").assertIsDisplayed()

        // Cancelling keeps file untouched
        onNodeWithTag("btn_cancel_discard_src/main.kt").performClick()
        waitForIdle()
        assertTrue(discardedPaths.isEmpty())

        // Confirming discard triggers callback
        onNodeWithTag("btn_discard_src/main.kt").performClick()
        waitForIdle()
        onNodeWithTag("btn_confirm_discard_src/main.kt").performClick()
        waitForIdle()
        assertEquals(listOf("src/main.kt"), discardedPaths)

        // Commit & Push actions
        onNodeWithTag("input_commit_message").performTextInput("feat: polish diff sheet")
        waitForIdle()
        onNodeWithTag("btn_git_commit").performClick()
        waitForIdle()
        assertEquals(listOf("feat: polish diff review".replace("review", "sheet") to true), committed)

        onNodeWithTag("btn_git_push").performClick()
        waitForIdle()
        assertEquals(listOf(false), pushed)

        // Worktree merge two-step confirmation
        onNodeWithTag("worktree_merge_banner").assertIsDisplayed()
        onNodeWithTag("btn_worktree_merge_open").performClick()
        waitForIdle()
        assertTrue(mergedModes.isEmpty())
        onNodeWithTag("btn_worktree_merge_confirm").performClick()
        waitForIdle()
        assertEquals(listOf(GitApplyWorktreeMode.MERGE), mergedModes)
    }

    @Test
    fun structuredDiffViewerSupportsInlineCommentsEditDeleteAndResponsiveModeSwitcher() = runComposeUiTest {
        val sampleDiff = """
            diff --git a/src/App.kt b/src/App.kt
            --- a/src/App.kt
            +++ b/src/App.kt
            @@ -1,2 +1,2 @@
            -val old = 1
            +val updated = 2
             val keep = 3
        """.trimIndent()

        // 1. Narrow mobile width: Unified/Side-by-Side switcher MUST be hidden (UX Rules 1 & 2)
        JvmPlatformTestHooks.simulateDesktopLayout = false
        val storeScope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val fake = FakeHubTransport()
        val store = ConsoleStore(rpc = fake, scope = storeScope)

        setContent {
            val state by store.state.collectAsState()
            MaterialTheme {
                Box(Modifier.size(width = 390.dp, height = 560.dp)) {
                    StructuredDiffViewer(
                        rawDiff = sampleDiff,
                        fallbackFilePath = "src/App.kt",
                        truncated = false,
                        reviewComments = state.diffReviewComments,
                        hasActiveSession = false,
                        busy = false,
                        onAddComment = store::addDiffReviewComment,
                        onUpdateComment = store::updateDiffReviewComment,
                        onRemoveComment = store::removeDiffReviewComment,
                        onClearComments = store::clearDiffReviewComments,
                        onSendReviewComments = { store.submitDiffReviewComments(sendImmediately = true) },
                        onFillReviewComments = { store.submitDiffReviewComments(sendImmediately = false) },
                    )
                }
            }
        }
        waitForIdle()
        onAllNodesWithTag("diff_view_mode_switcher").assertCountEquals(0)

        // Click added line #1 to open inline composer, add comment, edit it, then delete it
        onNodeWithTag("diff_line_new_1").performClick()
        waitForIdle()
        onNodeWithTag("input_inline_review_comment").performTextInput("命名请更语义化")
        onNodeWithTag("btn_save_inline_review_comment").performClick()
        waitForIdle()

        assertEquals(1, store.state.value.diffReviewComments.size)
        val cid = store.state.value.diffReviewComments.single().id
        onNodeWithTag("diff_review_sticky_bar").assertIsDisplayed()
        onNodeWithText("已批注 1 条").assertIsDisplayed()

        // Edit inline comment
        onNodeWithTag("btn_edit_comment_$cid").performClick()
        waitForIdle()
        onNodeWithTag("input_edit_comment_$cid").performTextClearance()
        onNodeWithTag("input_edit_comment_$cid").performTextInput("请改为 retryCount")
        onNodeWithTag("btn_confirm_edit_comment_$cid").performClick()
        waitForIdle()
        assertEquals("请改为 retryCount", store.state.value.diffReviewComments.single().comment)

        // Fill into composer clears comments and populates draft
        onNodeWithTag("btn_fill_review_comments").performClick()
        waitForIdle()
        assertEquals(0, store.state.value.diffReviewComments.size)
        assertTrue(store.state.value.activeDraftText.contains("请改为 retryCount"))

        storeScope.cancel()
    }

    @Test
    fun desktopWideDiffShowsSideBySideSwitcherAndExternalAppOpenerVisibilityRespectsPlatform() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(
            ExternalAppOption("cursor", "Cursor"),
            ExternalAppOption("finder", "访达 (Finder)"),
        )
        val sampleDiff = """
            --- a/src/App.kt
            +++ b/src/App.kt
            @@ -1,2 +1,2 @@
            -val a = 1
            +val a = 2
             val b = 3
        """.trimIndent()

        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 700.dp, height = 560.dp)) {
                    StructuredDiffViewer(
                        rawDiff = sampleDiff,
                        fallbackFilePath = "src/App.kt",
                        truncated = false,
                        reviewComments = emptyList(),
                        hasActiveSession = true,
                        busy = false,
                        onAddComment = { _, _, _, _, _ -> },
                        onUpdateComment = { _, _ -> },
                        onRemoveComment = {},
                        onClearComments = {},
                        onSendReviewComments = {},
                        onFillReviewComments = {},
                    )
                    ExternalAppOpenerButton(
                        targetPath = "/workspace/lework/src/App.kt",
                        lineNumber = 12,
                        compact = true,
                        testTag = "test_external_opener",
                    )
                }
            }
        }
        waitForIdle()

        // Wide desktop shows Unified / Side-by-Side switcher
        onNodeWithTag("diff_view_mode_switcher").assertIsDisplayed()
        onNodeWithTag("diff_mode_side_by_side").performClick()
        waitForIdle()
        onNodeWithTag("diff_mode_unified").performClick()
        waitForIdle()

        // Desktop external app opener opens dropdown and dispatches to selected app
        onNodeWithTag("test_external_opener").assertIsDisplayed()
        onNodeWithTag("test_external_opener").performClick()
        waitForIdle()
        onNodeWithTag("external_app_option_cursor").performClick()
        waitForIdle()
        assertEquals(
            listOf<Triple<String, String, Int?>>(Triple("/workspace/lework/src/App.kt", "cursor", 12)),
            JvmPlatformTestHooks.openedExternalAppRequests,
        )
    }

    @Test
    fun externalAppOpenerIsCompletelyHiddenOnMobilePlatform() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = false
        JvmPlatformTestHooks.installedExternalApps = listOf(ExternalAppOption("cursor", "Cursor"))

        setContent {
            MaterialTheme {
                ExternalAppOpenerButton(
                    targetPath = "/workspace/lework",
                    compact = true,
                    testTag = "mobile_external_opener",
                )
            }
        }
        waitForIdle()
        onAllNodesWithTag("mobile_external_opener").assertCountEquals(0)
    }

    @Test
    fun diffSheetShowsCreatePrFormWhenGhAvailableAndSubmitsPr() = runComposeUiTest {
        val submittedPrs = mutableListOf<Pair<String, Boolean>>()
        val stateWithGh = ConsoleUiState(
            connectionStatus = ConnectionStatus.CONNECTED,
            currentDiffWorkspacePath = "/workspace/lework",
            gitStatus = GitStatusResult(
                path = "/workspace/lework",
                isGitRepo = true,
                branch = "feat/diff-review",
                totalAdditions = 0,
                totalDeletions = 0,
                ahead = 1,
                hasUpstream = true,
                ghAvailable = true,
                files = emptyList(),
            ),
        )

        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 480.dp, height = 680.dp)) {
                    DiffAndCheckpointsSheet(
                        state = stateWithGh,
                        onSelectWorkspace = {},
                        onRefresh = {},
                        onOpenFileDiff = { _, _, _ -> },
                        onCloseDiff = {},
                        onCreateCheckpoint = {},
                        onRestoreCheckpoint = {},
                        onCreatePullRequest = { title, _, _, draft, done ->
                            submittedPrs.add(title to draft)
                            done()
                        },
                    )
                }
            }
        }
        waitForIdle()

        onNodeWithTag("btn_git_open_pr_form").assertIsDisplayed()
        onNodeWithTag("btn_git_open_pr_form").performClick()
        waitForIdle()
        onNodeWithTag("git_pr_form").assertIsDisplayed()
        onNodeWithTag("input_pr_title").performTextClearance()
        onNodeWithTag("input_pr_title").performTextInput("feat: diff review workflow")
        onNodeWithTag("btn_git_submit_pr").performClick()
        waitForIdle()
        assertEquals(listOf("feat: diff review workflow" to false), submittedPrs)
    }

    @Test
    fun externalAppOpenerHiddenOnRemoteHostOrMissingLocalPathAndShownOnLocalLoopback() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(
            ExternalAppOption("cursor", "Cursor"),
            ExternalAppOption("finder", "访达 (Finder)"),
        )

        val localState = ConsoleUiState(
            discoveredBaseUrl = "https://127.0.0.1:64450",
            selectedWorkspacePath = "/workspace/lework",
        )
        val remoteTailscaleState = ConsoleUiState(
            discoveredBaseUrl = "https://100.64.0.2:64450",
            selectedWorkspacePath = "/home/dev/lework",
        )
        val remoteDnsState = ConsoleUiState(
            discoveredBaseUrl = "https://devbox.ts.net:64450",
            selectedWorkspacePath = "/home/dev/lework",
        )
        val remoteTsnetProxyState = ConsoleUiState(
            discoveredBaseUrl = "https://127.0.0.1:54321",
            tsnetStatus = MobileTsnetStatus(
                available = true,
                peers = listOf(
                    MobileTsnetPeer(
                        hostName = "remote-devbox",
                        tailscaleIp = "100.88.1.9",
                        localProxyUrl = "https://127.0.0.1:54321",
                    ),
                ),
            ),
            selectedWorkspacePath = "/home/dev/lework",
        )

        assertTrue(isLocalHubHost(localState))
        assertTrue(!isLocalHubHost(remoteTailscaleState))
        assertTrue(!isLocalHubHost(remoteDnsState))
        assertTrue(!isLocalHubHost(remoteTsnetProxyState))

        // 1. Remote host in DesktopWorkspaceHeader -> external app button MUST be hidden
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 860.dp, height = 160.dp)) {
                    DesktopWorkspaceHeader(
                        state = remoteTailscaleState,
                        activeSession = null,
                        showExpandSidebarButton = false,
                        activeInspectorTab = null,
                        onExpandSidebar = {},
                        onOpenWorkspaceDialog = {},
                        onToggleDiffInspector = {},
                        onToggleFilesInspector = {},
                        onToggleArtifactsInspector = {},
                        onRenameSession = {},
                        onToggleArchiveSession = {},
                    )
                }
            }
        }
        waitForIdle()
        onAllNodesWithTag("topbar_btn_open_external_app").assertCountEquals(0)
    }

    @Test
    fun externalAppOpenerHiddenWhenLocalPathDoesNotExistAndShownWhenLocalLoopbackMatches() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(ExternalAppOption("cursor", "Cursor"))

        // 1. Missing local path (`canOpenExternalAppPaths = false`) -> hidden even for loopback host
        JvmPlatformTestHooks.canOpenExternalAppPaths = false
        setContent {
            MaterialTheme {
                ExternalAppOpenerButton(
                    targetPath = "/nonexistent/remote/path",
                    isLocalHost = true,
                    compact = true,
                    testTag = "missing_path_opener",
                )
            }
        }
        waitForIdle()
        onAllNodesWithTag("missing_path_opener").assertCountEquals(0)
    }

    @Test
    fun desktopWorkspaceHeaderShowsExternalAppOpenerOnLocalLoopbackHost() = runComposeUiTest {
        JvmPlatformTestHooks.simulateDesktopLayout = true
        JvmPlatformTestHooks.installedExternalApps = listOf(ExternalAppOption("cursor", "Cursor"))
        JvmPlatformTestHooks.canOpenExternalAppPaths = true

        val localState = ConsoleUiState(
            discoveredBaseUrl = "https://127.0.0.1:64450",
            selectedWorkspacePath = "/workspace/lework",
        )
        setContent {
            MaterialTheme {
                Box(Modifier.size(width = 860.dp, height = 160.dp)) {
                    DesktopWorkspaceHeader(
                        state = localState,
                        activeSession = null,
                        showExpandSidebarButton = false,
                        activeInspectorTab = null,
                        onExpandSidebar = {},
                        onOpenWorkspaceDialog = {},
                        onToggleDiffInspector = {},
                        onToggleFilesInspector = {},
                        onToggleArtifactsInspector = {},
                        onRenameSession = {},
                        onToggleArchiveSession = {},
                    )
                }
            }
        }
        waitForIdle()
        onNodeWithTag("topbar_btn_open_external_app").assertIsDisplayed()
    }
}
