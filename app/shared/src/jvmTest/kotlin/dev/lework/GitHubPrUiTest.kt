@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    androidx.compose.ui.test.ExperimentalTestApi::class,
)

package dev.lework

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import dev.lework.platform.JvmPlatformTestHooks
import dev.lework.protocol.*
import dev.lework.store.*
import dev.lework.transport.HubTransport
import dev.lework.transport.RpcCallException
import dev.lework.ui.EverforestColorScheme
import dev.lework.ui.GitHubPrSheet
import dev.lework.ui.GitHubPrStatusPill
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GitHubPrUiTest {

    @Before
    fun setUp() {
        JvmPlatformTestHooks.reset()
    }

    private fun samplePrSummary(
        number: Int = 105,
        failedChecks: Int = 1,
        passedChecks: Int = 2,
    ): GitHubPrSummary = GitHubPrSummary(
        number = number,
        title = "feat: integrate GitHub PR review, diff and CI checks",
        state = GitHubPrState.OPEN,
        isDraft = false,
        url = "https://github.com/letrahoo/lework/pull/$number",
        headRefName = "feat/github-pr-integration",
        baseRefName = "main",
        author = "letrahoo",
        updatedAt = "2026-12-10T05:00:00Z",
        additions = 320,
        deletions = 18,
        changedFiles = 2,
        reviewDecision = GitHubReviewDecision.CHANGES_REQUESTED,
        mergeable = GitHubMergeableState.MERGEABLE,
        checks = GitHubCheckSummary(
            total = failedChecks + passedChecks,
            passed = passedChecks,
            failed = failedChecks,
            pending = 0,
            skipped = 0,
        ),
        unresolvedThreadCount = 1,
    )

    private fun samplePrDetail(number: Int = 105): GitHubPrDetail = GitHubPrDetail(
        summary = samplePrSummary(number = number),
        body = "Adds native GitHub PR checks, reviews, diff and merge support.",
        files = listOf(
            GitHubPrChangedFile(path = "hub/src/github/github-service.ts", additions = 280, deletions = 0, status = "added"),
            GitHubPrChangedFile(path = "hub/src/server.ts", additions = 40, deletions = 18, status = "modified"),
        ),
        checkRuns = listOf(
            GitHubPrCheckRun(
                name = "Protocol, Hub & Go tsnet (Linux)",
                workflow = "CI",
                status = "completed",
                conclusion = "failure",
                bucket = GitHubCheckBucket.FAIL,
                link = "https://github.com/letrahoo/lework/actions/runs/555/job/666",
                runId = "555",
                jobId = "666",
            ),
            GitHubPrCheckRun(
                name = "KMP Shared & Android APK",
                workflow = "CI",
                status = "completed",
                conclusion = "success",
                bucket = GitHubCheckBucket.PASS,
                link = "https://github.com/letrahoo/lework/actions/runs/555/job/667",
                runId = "555",
                jobId = "667",
            ),
        ),
        reviews = listOf(
            GitHubPrReview(
                id = "PRR_1",
                author = "alice",
                state = "CHANGES_REQUESTED",
                body = "Please verify ANSI stripping edge cases.",
                submittedAt = "2026-12-10T05:01:00Z",
            ),
        ),
        reviewThreads = listOf(
            GitHubReviewThread(
                id = "PRRT_1",
                path = "hub/src/github/github-service.ts",
                line = 2,
                originalLine = 2,
                diffSide = GitHubDiffSide.RIGHT,
                isResolved = false,
                isOutdated = false,
                comments = listOf(
                    GitHubReviewComment(
                        id = "PRRC_1",
                        author = "alice",
                        body = "Guard empty stdout before parsing JSON",
                        createdAt = "2026-12-10T05:01:00Z",
                    ),
                ),
            ),
        ),
        commits = listOf(
            GitHubPrCommit(
                oid = "abc1234",
                messageHeadline = "feat: add GitHubService",
                author = "letrahoo",
                committedDate = "2026-12-10T04:55:00Z",
            ),
        ),
        canMerge = true,
        viewerLogin = "letrahoo",
    )

    @Test
    fun formattersBuildStructuredPromptsForCiFailuresAndReviewThreads() {
        val detail = samplePrDetail()
        val ciPrompt = formatFixCiPrompt(
            pr = detail.summary,
            checkName = "Protocol, Hub & Go tsnet (Linux)",
            workflow = "CI",
            log = "FAIL hub/test/github-service.test.ts\nAssertionError: expected 1 to be 2",
        )
        assertTrue(ciPrompt.contains("PR #105"))
        assertTrue(ciPrompt.contains("Protocol, Hub & Go tsnet (Linux)"))
        assertTrue(ciPrompt.contains("AssertionError: expected 1 to be 2"))

        val reviewPrompt = formatAddressReviewThreadsPrompt(detail.summary, detail.reviewThreads)
        assertTrue(reviewPrompt.contains("hub/src/github/github-service.ts:2"))
        assertTrue(reviewPrompt.contains("@alice"))
        assertTrue(reviewPrompt.contains("Guard empty stdout before parsing JSON"))

        assertEquals("CI 失败 1/3", detail.summary.checks.shortBadgeLabel())
        val inline = DiffReviewComment(
            id = "c1",
            filePath = "hub/src/server.ts",
            lineNumber = 42,
            side = DiffReviewSide.OLD,
            codeSnippet = "old line",
            comment = "Use helper",
        ).toGitHubInlineComment()
        assertEquals(GitHubDiffSide.LEFT, inline.side)
        assertEquals(42, inline.line)
    }

    @Test
    fun storeHandlesPrLifecycleMutationsAndLegacyHubFallback() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val detail = samplePrDetail()
            var submittedReviewCommentsCount = -1
            var mergedMethod: GitHubMergeMethod? = null
            var resolvedThreadCall: Pair<String, Boolean>? = null
            var repliedThreadCall: Pair<String, String>? = null
            var rerunRunId: String? = null

            val transport = object : HubTransport by FakeHubTransport() {
                override suspend fun fetchGitHubPrList(
                    path: String,
                    state: GitHubPrListStateFilter?,
                    limit: Int?,
                ): GitHubPrListResult = GitHubPrListResult(
                    available = true,
                    isGitHubRepo = true,
                    repoSlug = "letrahoo/lework",
                    currentBranch = "feat/github-pr-integration",
                    currentPrNumber = 105,
                    prs = listOf(detail.summary),
                )

                override suspend fun fetchGitHubPrDetail(
                    path: String,
                    number: Int?,
                ): GitHubPrDetailResult = GitHubPrDetailResult(
                    pr = detail,
                    repoSlug = "letrahoo/lework",
                    currentBranch = "feat/github-pr-integration",
                )

                override suspend fun fetchGitHubPrDiff(
                    path: String,
                    number: Int,
                    filePath: String?,
                ): GitHubPrDiffResult = GitHubPrDiffResult(
                    number = number,
                    filePath = filePath,
                    diff = "diff --git a/hub/src/github/github-service.ts b/hub/src/github/github-service.ts\n@@ -1,1 +1,2 @@\n const a = 1\n+const b = 2\n",
                    truncated = false,
                )

                override suspend fun fetchGitHubCheckLog(
                    path: String,
                    runId: String,
                    jobId: String?,
                ): GitHubCheckLogResult = GitHubCheckLogResult(
                    runId = runId,
                    jobId = jobId,
                    log = "AssertionError: boom",
                    truncated = false,
                )

                override suspend fun rerunGitHubFailedJobs(path: String, runId: String): GitHubActionResult {
                    rerunRunId = runId
                    return GitHubActionResult(ok = true, message = "已重跑 Run #$runId")
                }

                override suspend fun submitGitHubPrReview(
                    path: String,
                    number: Int,
                    event: GitHubReviewEvent,
                    body: String?,
                    comments: List<GitHubInlineReviewCommentInput>?,
                ): GitHubActionResult {
                    submittedReviewCommentsCount = comments?.size ?: 0
                    return GitHubActionResult(ok = true, message = "已提交评审")
                }

                override suspend fun replyGitHubReviewThread(
                    path: String,
                    threadId: String,
                    body: String,
                ): GitHubActionResult {
                    repliedThreadCall = threadId to body
                    return GitHubActionResult(ok = true, message = "已回复")
                }

                override suspend fun setGitHubReviewThreadResolved(
                    path: String,
                    threadId: String,
                    resolved: Boolean,
                ): GitHubActionResult {
                    resolvedThreadCall = threadId to resolved
                    return GitHubActionResult(ok = true, message = "已标记解决")
                }

                override suspend fun mergeGitHubPr(
                    path: String,
                    number: Int,
                    method: GitHubMergeMethod?,
                    deleteBranch: Boolean?,
                    auto: Boolean?,
                ): GitHubActionResult {
                    mergedMethod = method
                    return GitHubActionResult(ok = true, message = "已合并 PR #$number")
                }
            }

            val store = ConsoleStore(scope, transport)
            store.bootstrapOrConnect()
            runCurrent()

            store.refreshGitHubPrList(workspacePath = "/Users/dev/lework", autoSelectCurrent = true)
            runCurrent()

            val gh1 = store.state.value.githubPr
            assertTrue(gh1.isGitHubReady)
            assertEquals(105, gh1.currentPrNumber)
            assertEquals(105, gh1.selectedPrNumber)
            assertEquals(2, gh1.selectedPrDetail?.checkRuns?.size)

            // Load check log and hand off to composer draft (no active session -> fills draft)
            store.loadGitHubCheckLog("555", "666", "Protocol, Hub & Go tsnet (Linux)")
            runCurrent()
            assertEquals("AssertionError: boom", store.state.value.githubPr.activeCheckLogContent)
            assertTrue(store.sendCiFailureToAgent(detail.checkRuns[0], "AssertionError: boom", sendImmediately = true))
            assertTrue(store.state.value.activeDraftText.contains("AssertionError: boom"))

            // Rerun failed jobs
            store.rerunGitHubFailedJobs("555")
            runCurrent()
            assertEquals("555", rerunRunId)

            // Reply & resolve review thread
            store.replyGitHubReviewThread("PRRT_1", "Fixed!")
            runCurrent()
            assertEquals("PRRT_1" to "Fixed!", repliedThreadCall)

            store.toggleGitHubReviewThreadResolved("PRRT_1", true)
            runCurrent()
            assertEquals("PRRT_1" to true, resolvedThreadCall)

            // Draft inline PR diff comment & submit atomically with GitHub review
            store.setGitHubPrSubTab(GitHubPrSubTab.DIFF)
            runCurrent()
            assertTrue(store.state.value.githubPr.diffContent.orEmpty().contains("+const b = 2"))

            store.addPrDraftReviewComment("hub/src/github/github-service.ts", 2, DiffReviewSide.NEW, "const b = 2", "Add null check")
            assertEquals(1, store.state.value.githubPr.prDraftReviewComments.size)
            store.submitGitHubPrReview(105, GitHubReviewEvent.COMMENT, "Reviewed", includeDraftComments = true)
            runCurrent()
            assertEquals(1, submittedReviewCommentsCount)
            assertTrue(store.state.value.githubPr.prDraftReviewComments.isEmpty())

            // Merge PR
            store.mergeGitHubPr(105, GitHubMergeMethod.SQUASH, deleteBranch = true)
            runCurrent()
            assertEquals(GitHubMergeMethod.SQUASH, mergedMethod)

            // Legacy Hub returning METHOD_NOT_FOUND degrades silently without error banner
            val legacyTransport = object : HubTransport by FakeHubTransport() {
                override suspend fun fetchGitHubPrList(
                    path: String,
                    state: GitHubPrListStateFilter?,
                    limit: Int?,
                ): GitHubPrListResult {
                    throw RpcCallException(ErrorCode.METHOD_NOT_FOUND, "Unknown method: github.prList")
                }
            }
            val legacyStore = ConsoleStore(scope, legacyTransport)
            legacyStore.bootstrapOrConnect()
            runCurrent()
            legacyStore.probeGitHubPrForWorkspace("/Users/dev/lework", force = true)
            runCurrent()
            assertFalse(legacyStore.state.value.githubPr.isGitHubReady)
            assertNull(legacyStore.state.value.githubPr.actionError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun gitHubPrSheetRendersChecksReviewsInlineDiffThreadsAndGuardsMerge() = runComposeUiTest {
        val detail = samplePrDetail()
        val sampleDiff = """
            diff --git a/hub/src/github/github-service.ts b/hub/src/github/github-service.ts
            --- a/hub/src/github/github-service.ts
            +++ b/hub/src/github/github-service.ts
            @@ -1,1 +1,2 @@
             const a = 1
            +const b = 2
        """.trimIndent()

        var fixCiClicked = false
        var mergedCalled = false
        var sentThreadsCount = 0

        var uiState by mutableStateOf(
            ConsoleUiState(
                hasEnteredWorkspace = true,
                connectionStatus = ConnectionStatus.CONNECTED,
                activeSessionId = "sess_1",
                githubPr = GitHubPrUiState(
                    workspacePath = "/Users/dev/lework",
                    probed = true,
                    available = true,
                    isGitHubRepo = true,
                    repoSlug = "letrahoo/lework",
                    currentBranch = "feat/github-pr-integration",
                    currentPrNumber = 105,
                    prs = listOf(detail.summary),
                    selectedPrNumber = 105,
                    selectedPrDetail = detail,
                    activeSubTab = GitHubPrSubTab.CHECKS,
                    activeCheckLogRunId = "555",
                    activeCheckLogJobId = "666",
                    activeCheckLogCheckName = "Protocol, Hub & Go tsnet (Linux)",
                    activeCheckLogContent = "AssertionError: expected 1 to be 2",
                    diffForPrNumber = 105,
                    diffContent = sampleDiff,
                ),
            ),
        )

        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                Box(modifier = Modifier.size(720.dp, 760.dp)) {
                    GitHubPrSheet(
                        state = uiState,
                        onRefreshList = {},
                        onSelectStateFilter = {},
                        onSelectPr = {},
                        onBackToList = {},
                        onSelectSubTab = { tab ->
                            uiState = uiState.copy(githubPr = uiState.githubPr.copy(activeSubTab = tab))
                        },
                        onOpenPrDiff = { _, _ -> },
                        onLoadCheckLog = { _, _, _ -> },
                        onCloseCheckLog = {},
                        onRerunFailed = {},
                        onSendCiFailureToAgent = { _, _, _ -> fixCiClicked = true },
                        onSubmitReview = { _, _, _, _, onDone -> onDone() },
                        onReplyThread = { _, _, onDone -> onDone() },
                        onToggleThreadResolved = { _, _ -> },
                        onSendThreadsToAgent = { threads, _ -> sentThreadsCount = threads.size },
                        onMergePr = { _, _, _, _, onDone ->
                            mergedCalled = true
                            onDone()
                        },
                        onAddPrDraftComment = { _, _, _, _, _ -> },
                        onUpdatePrDraftComment = { _, _ -> },
                        onRemovePrDraftComment = {},
                        onClearPrDraftComments = {},
                        onSendPrDraftCommentsToAgent = {},
                        onDismissFeedback = {},
                        fillHeight = true,
                    )
                }
            }
        }

        // 1. Checks tab: inline check log + Fix CI with Agent + two-step Merge confirmation
        onNodeWithTag("gh_pr_check_log_card").assertIsDisplayed()
        onNodeWithTag("gh_pr_btn_fix_ci_with_agent").performClick()
        assertTrue(fixCiClicked)

        onNodeWithTag("gh_pr_btn_merge").performScrollTo().performClick()
        onNodeWithTag("gh_pr_merge_confirm_box").performScrollTo().assertIsDisplayed()
        assertFalse(mergedCalled)
        onNodeWithTag("gh_pr_btn_confirm_merge").performScrollTo().performClick()
        assertTrue(mergedCalled)

        // 2. Reviews tab: unresolved thread + send all to Agent
        onNodeWithTag("gh_pr_subtab_reviews").performClick()
        onNodeWithTag("gh_pr_thread_card_PRRT_1").assertIsDisplayed()
        onNodeWithTag("gh_pr_btn_send_all_threads").performClick()
        assertEquals(1, sentThreadsCount)

        // 3. Diff tab: PR diff + inline GitHub review thread rendered under line 2
        onNodeWithTag("gh_pr_subtab_diff").performClick()
        onNodeWithTag("structured_diff_list").assertIsDisplayed()
        onNodeWithTag("diff_inline_gh_thread_PRRT_1").assertIsDisplayed()
    }

    @Test
    fun statusPillHidesForNonGitHubReposAndShowsCiFailureForCurrentPr() = runComposeUiTest {
        var ghState by mutableStateOf(GitHubPrUiState(probed = true, available = false, isGitHubRepo = false))
        setContent {
            MaterialTheme(colorScheme = EverforestColorScheme) {
                GitHubPrStatusPill(ghState = ghState, active = false, onClick = {})
            }
        }
        onAllNodesWithTag("topbar_github_pr_pill").assertCountEquals(0)

        val pr = samplePrSummary(number = 105, failedChecks = 1, passedChecks = 2)
        ghState = GitHubPrUiState(
            probed = true,
            available = true,
            isGitHubRepo = true,
            currentPrNumber = 105,
            prs = listOf(pr),
        )
        onNodeWithTag("topbar_github_pr_pill").assertIsDisplayed()
        onNodeWithText("PR #105 · CI 失败").assertIsDisplayed()
    }
}
