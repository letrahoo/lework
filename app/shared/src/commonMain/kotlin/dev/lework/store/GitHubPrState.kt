package dev.lework.store

import dev.lework.protocol.GitHubCheckBucket
import dev.lework.protocol.GitHubCheckSummary
import dev.lework.protocol.GitHubDiffSide
import dev.lework.protocol.GitHubInlineReviewCommentInput
import dev.lework.protocol.GitHubMergeableState
import dev.lework.protocol.GitHubPrDetail
import dev.lework.protocol.GitHubPrListStateFilter
import dev.lework.protocol.GitHubPrSummary
import dev.lework.protocol.GitHubReviewDecision
import dev.lework.protocol.GitHubReviewThread

enum class GitHubPrSubTab {
    CHECKS,
    REVIEWS,
    DIFF,
}

data class GitHubPrUiState(
    val workspacePath: String = "",
    val probed: Boolean = false,
    val available: Boolean = false,
    val isGitHubRepo: Boolean = false,
    val repoSlug: String? = null,
    val currentBranch: String? = null,
    val currentPrNumber: Int? = null,
    val unavailableReason: String? = null,
    val stateFilter: GitHubPrListStateFilter = GitHubPrListStateFilter.OPEN,
    val prs: List<GitHubPrSummary> = emptyList(),
    val listLoading: Boolean = false,
    val selectedPrNumber: Int? = null,
    val selectedPrDetail: GitHubPrDetail? = null,
    val detailLoading: Boolean = false,
    val activeSubTab: GitHubPrSubTab = GitHubPrSubTab.CHECKS,
    val diffLoading: Boolean = false,
    val diffFilePath: String? = null,
    val diffContent: String? = null,
    val diffTruncated: Boolean = false,
    val diffForPrNumber: Int? = null,
    val prDraftReviewComments: List<DiffReviewComment> = emptyList(),
    val activeCheckLogRunId: String? = null,
    val activeCheckLogJobId: String? = null,
    val activeCheckLogCheckName: String? = null,
    val activeCheckLogContent: String? = null,
    val activeCheckLogTruncated: Boolean = false,
    val checkLogLoading: Boolean = false,
    val actionBusy: Boolean = false,
    val actionNotice: String? = null,
    val actionError: String? = null,
) {
    val isGitHubReady: Boolean
        get() = available && isGitHubRepo

    val currentBranchPr: GitHubPrSummary?
        get() = currentPrNumber?.let { num ->
            prs.firstOrNull { it.number == num }
                ?: selectedPrDetail?.summary?.takeIf { it.number == num }
        }

    val selectedPrSummary: GitHubPrSummary?
        get() = selectedPrDetail?.summary
            ?: selectedPrNumber?.let { num -> prs.firstOrNull { it.number == num } }

    val hasPendingChecks: Boolean
        get() = (selectedPrDetail?.summary?.checks?.pending
            ?: currentBranchPr?.checks?.pending
            ?: 0) > 0
}

fun GitHubCheckSummary.shortBadgeLabel(): String = when {
    total <= 0 -> "无检查"
    failed > 0 -> "CI 失败 $failed/$total"
    pending > 0 -> "CI 运行中 $passed/$total"
    else -> "CI 通过 $passed/$total"
}

fun GitHubReviewDecision.displayLabel(): String = when (this) {
    GitHubReviewDecision.APPROVED -> "已通过评审"
    GitHubReviewDecision.CHANGES_REQUESTED -> "需要修改"
    GitHubReviewDecision.REVIEW_REQUIRED -> "待评审"
    GitHubReviewDecision.NONE -> "未要求评审"
}

fun GitHubMergeableState.displayLabel(): String = when (this) {
    GitHubMergeableState.MERGEABLE -> "无合并冲突"
    GitHubMergeableState.CONFLICTING -> "存在合并冲突"
    GitHubMergeableState.UNKNOWN -> "冲突状态检查中"
}

fun GitHubCheckBucket.displayLabel(): String = when (this) {
    GitHubCheckBucket.PASS -> "通过"
    GitHubCheckBucket.FAIL -> "失败"
    GitHubCheckBucket.PENDING -> "运行中"
    GitHubCheckBucket.SKIPPING -> "已跳过"
    GitHubCheckBucket.CANCEL -> "已取消"
}

fun DiffReviewComment.toGitHubInlineComment(): GitHubInlineReviewCommentInput =
    GitHubInlineReviewCommentInput(
        path = filePath,
        line = lineNumber.coerceAtLeast(1),
        side = if (side == DiffReviewSide.OLD) GitHubDiffSide.LEFT else GitHubDiffSide.RIGHT,
        body = comment.trim(),
    )

fun formatFixCiPrompt(
    pr: GitHubPrSummary,
    checkName: String,
    workflow: String?,
    log: String,
): String {
    val trimmedLog = log.trim().let { raw ->
        if (raw.length > 12_000) "…（前文已省略）\n" + raw.takeLast(12_000) else raw
    }
    return buildString {
        appendLine("请帮我排查并修复 PR #${pr.number}（${pr.title}，分支 `${pr.headRefName}` → `${pr.baseRefName}`）中失败的 CI 任务：")
        appendLine()
        val workflowSuffix = workflow?.takeIf { it.isNotBlank() }?.let { "（工作流：$it）" }.orEmpty()
        appendLine("- 失败任务：**$checkName**$workflowSuffix")
        if (trimmedLog.isNotEmpty()) {
            appendLine()
            appendLine("失败日志：")
            appendLine("```text")
            appendLine(trimmedLog)
            appendLine("```")
        }
        appendLine()
        append("请定位根因、完成代码修复，并在本地运行对应检查验证通过。")
    }
}

fun formatAddressReviewThreadsPrompt(
    pr: GitHubPrSummary,
    threads: List<GitHubReviewThread>,
): String {
    if (threads.isEmpty()) return ""
    return buildString {
        appendLine("请处理 PR #${pr.number}（${pr.title}，分支 `${pr.headRefName}`）的以下 GitHub 代码评审意见：")
        appendLine()
        threads.forEachIndexed { idx, thread ->
            val lineNum = thread.line ?: thread.originalLine
            val location = if (lineNum != null) "`${thread.path}:$lineNum`" else "`${thread.path}`"
            val outdatedTag = if (thread.isOutdated) "（行号已变动）" else ""
            appendLine("${idx + 1}. $location$outdatedTag")
            for (comment in thread.comments) {
                val body = comment.body.trim().replace("\r\n", "\n")
                if (body.isNotEmpty()) {
                    appendLine("   - **@${comment.author}**：${body.replace("\n", "\n     ")}")
                }
            }
            if (idx != threads.lastIndex) {
                appendLine()
            }
        }
        appendLine()
        append("请逐项确认并修改对应代码，如某条意见有更好替代方案或无需修改，也请说明原因。")
    }
}
