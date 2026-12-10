package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.openExternalUrl
import dev.lework.protocol.*
import dev.lework.store.*
import kotlinx.coroutines.delay

/**
 * Compact header status pill showing the current branch's GitHub PR and CI health.
 * Hidden automatically when the active workspace is not a GitHub repo or `gh` is unavailable.
 */
@Composable
internal fun GitHubPrStatusPill(
    ghState: GitHubPrUiState,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!ghState.isGitHubReady) return
    val pr = ghState.currentBranchPr
    val openCount = ghState.prs.count { it.state == GitHubPrState.OPEN }
    if (pr == null && openCount == 0) return

    val statusColor = when {
        pr == null -> Everforest.Aqua
        pr.checks.failed > 0 || pr.mergeable == GitHubMergeableState.CONFLICTING || pr.reviewDecision == GitHubReviewDecision.CHANGES_REQUESTED ->
            Everforest.Red
        pr.checks.pending > 0 -> Everforest.BoldGold
        pr.state == GitHubPrState.MERGED -> Everforest.Purple
        pr.reviewDecision == GitHubReviewDecision.APPROVED || (pr.checks.total > 0 && pr.checks.passed == pr.checks.total) ->
            Everforest.Green
        else -> Everforest.Aqua
    }

    val label = if (pr != null) {
        val tail = when {
            pr.mergeable == GitHubMergeableState.CONFLICTING -> "有冲突"
            pr.checks.failed > 0 -> "CI 失败"
            pr.checks.pending > 0 -> "CI ${pr.checks.passed}/${pr.checks.total}"
            pr.reviewDecision == GitHubReviewDecision.CHANGES_REQUESTED -> "需修改"
            pr.reviewDecision == GitHubReviewDecision.APPROVED -> "已通过"
            pr.checks.total > 0 -> "CI ${pr.checks.passed}/${pr.checks.total}"
            pr.isDraft -> "草稿"
            else -> "开放中"
        }
        "PR #${pr.number} · $tail"
    } else {
        "PR ($openCount)"
    }

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = if (active) statusColor.copy(alpha = 0.18f) else Everforest.Bg2.copy(alpha = 0.85f),
        border = BorderStroke(
            width = 1.dp,
            color = if (active) statusColor.copy(alpha = 0.65f) else statusColor.copy(alpha = 0.35f),
        ),
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .testTag("topbar_github_pr_pill"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.5.dp)
                    .clip(CircleShape)
                    .background(statusColor),
            )
            Text(
                text = label,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = if (active) statusColor else Everforest.Fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun GitHubPrSheet(
    state: ConsoleUiState,
    onRefreshList: () -> Unit,
    onSelectStateFilter: (GitHubPrListStateFilter) -> Unit,
    onSelectPr: (Int) -> Unit,
    onBackToList: () -> Unit,
    onSelectSubTab: (GitHubPrSubTab) -> Unit,
    onOpenPrDiff: (number: Int, filePath: String?) -> Unit,
    onLoadCheckLog: (runId: String, jobId: String?, checkName: String) -> Unit,
    onCloseCheckLog: () -> Unit,
    onRerunFailed: (runId: String) -> Unit,
    onSendCiFailureToAgent: (checkRun: GitHubPrCheckRun, log: String, sendImmediately: Boolean) -> Unit,
    onSubmitReview: (number: Int, event: GitHubReviewEvent, body: String, includeDraftComments: Boolean, onSuccess: () -> Unit) -> Unit,
    onReplyThread: (threadId: String, body: String, onSuccess: () -> Unit) -> Unit,
    onToggleThreadResolved: (threadId: String, resolved: Boolean) -> Unit,
    onSendThreadsToAgent: (threads: List<GitHubReviewThread>, sendImmediately: Boolean) -> Unit,
    onMergePr: (number: Int, method: GitHubMergeMethod, deleteBranch: Boolean, auto: Boolean, onSuccess: () -> Unit) -> Unit,
    onAddPrDraftComment: (filePath: String, lineNumber: Int, side: DiffReviewSide, codeSnippet: String, comment: String) -> Unit,
    onUpdatePrDraftComment: (commentId: String, comment: String) -> Unit,
    onRemovePrDraftComment: (commentId: String) -> Unit,
    onClearPrDraftComments: () -> Unit,
    onSendPrDraftCommentsToAgent: (sendImmediately: Boolean) -> Unit,
    onDismissFeedback: () -> Unit,
    showHeaderTitle: Boolean = true,
    fillHeight: Boolean = false,
) {
    val gh = state.githubPr
    val selectedPrNum = gh.selectedPrNumber
    val detail = gh.selectedPrDetail
    val busy = gh.actionBusy || gh.listLoading || gh.detailLoading

    // Smart low-frequency polling ONLY while PR panel is open and selected PR has pending CI checks.
    LaunchedEffect(selectedPrNum, gh.hasPendingChecks, state.connectionStatus) {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@LaunchedEffect
        if (selectedPrNum != null && gh.hasPendingChecks) {
            while (true) {
                delay(20_000L)
                onSelectPr(selectedPrNum)
            }
        }
    }

    val containerModifier = if (fillHeight) {
        Modifier
            .fillMaxSize()
            .padding(horizontal = 14.dp)
            .padding(bottom = 14.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .heightIn(min = 440.dp, max = 680.dp)
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp)
    }

    Column(
        modifier = containerModifier.testTag("github_pr_sheet"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header strip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (selectedPrNum != null) {
                    IconButton(
                        onClick = onBackToList,
                        modifier = Modifier
                            .size(28.dp)
                            .testTag("gh_pr_btn_back_list"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回 PR 列表",
                            tint = Everforest.Fg,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    if (showHeaderTitle) {
                        Text(
                            text = if (selectedPrNum != null) "拉取请求 #$selectedPrNum" else "GitHub 拉取请求",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.Fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    val subtitle = buildString {
                        gh.repoSlug?.let { append(it) }
                        gh.currentBranch?.let {
                            if (isNotEmpty()) append(" · ")
                            append(it)
                        }
                        if (gh.hasPendingChecks && selectedPrNum != null) {
                            if (isNotEmpty()) append(" · ")
                            append("自动追踪 CI 中")
                        }
                    }.ifBlank { "当前工作区" }
                    Text(
                        text = subtitle,
                        fontSize = 11.5.sp,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val activeUrl = detail?.summary?.url
                    ?: gh.selectedPrSummary?.url
                if (!activeUrl.isNullOrBlank()) {
                    IconButton(
                        onClick = { openExternalUrl(activeUrl) },
                        modifier = Modifier
                            .size(30.dp)
                            .testTag("gh_pr_btn_open_external"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = "在 GitHub 打开",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                IconButton(
                    onClick = {
                        if (selectedPrNum != null) onSelectPr(selectedPrNum) else onRefreshList()
                    },
                    enabled = !busy,
                    modifier = Modifier
                        .size(30.dp)
                        .testTag("gh_pr_btn_refresh"),
                ) {
                    if (gh.listLoading || gh.detailLoading) {
                        CircularProgressIndicator(
                            color = Everforest.Green,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(15.dp),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "刷新",
                            tint = Everforest.Grey2,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }

        // Inline feedback banners
        if (!gh.actionNotice.isNullOrBlank()) {
            GitHubFeedbackBanner(
                text = gh.actionNotice,
                isError = false,
                onDismiss = onDismissFeedback,
            )
        }
        if (!gh.actionError.isNullOrBlank()) {
            GitHubFeedbackBanner(
                text = gh.actionError,
                isError = true,
                onDismiss = onDismissFeedback,
            )
        }

        when {
            !gh.probed && gh.listLoading -> {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            color = Everforest.Green,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(22.dp),
                        )
                        Text("正在同步 GitHub 拉取请求…", fontSize = 12.sp, color = Everforest.CommentGrey)
                    }
                }
            }
            !gh.isGitHubReady -> {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(horizontal = 20.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.MergeType,
                            contentDescription = null,
                            tint = Everforest.CommentGrey,
                            modifier = Modifier.size(30.dp),
                        )
                        Text(
                            text = gh.unavailableReason ?: "当前工作区暂未检测到可用的 GitHub 拉取请求",
                            fontSize = 12.5.sp,
                            color = Everforest.Grey2,
                        )
                        if (gh.isGitHubRepo) {
                            Text(
                                text = "请在宿主机终端执行 gh auth login 登录后点击刷新",
                                fontSize = 11.5.sp,
                                color = Everforest.CommentGrey,
                            )
                        }
                    }
                }
            }
            selectedPrNum != null -> {
                GitHubPrDetailView(
                    state = state,
                    gh = gh,
                    detail = detail,
                    busy = busy,
                    onSelectSubTab = onSelectSubTab,
                    onOpenPrDiff = onOpenPrDiff,
                    onLoadCheckLog = onLoadCheckLog,
                    onCloseCheckLog = onCloseCheckLog,
                    onRerunFailed = onRerunFailed,
                    onSendCiFailureToAgent = onSendCiFailureToAgent,
                    onSubmitReview = onSubmitReview,
                    onReplyThread = onReplyThread,
                    onToggleThreadResolved = onToggleThreadResolved,
                    onSendThreadsToAgent = onSendThreadsToAgent,
                    onMergePr = onMergePr,
                    onAddPrDraftComment = onAddPrDraftComment,
                    onUpdatePrDraftComment = onUpdatePrDraftComment,
                    onRemovePrDraftComment = onRemovePrDraftComment,
                    onClearPrDraftComments = onClearPrDraftComments,
                    onSendPrDraftCommentsToAgent = onSendPrDraftCommentsToAgent,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
            else -> {
                GitHubPrListView(
                    gh = gh,
                    onSelectStateFilter = onSelectStateFilter,
                    onSelectPr = onSelectPr,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun GitHubFeedbackBanner(
    text: String,
    isError: Boolean,
    onDismiss: () -> Unit,
) {
    val accent = if (isError) Everforest.Red else Everforest.Green
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = accent.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.4f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(if (isError) "gh_pr_error_banner" else "gh_pr_notice_banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = text,
                fontSize = 11.5.sp,
                color = accent,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss, modifier = Modifier.size(22.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭提示",
                    tint = accent,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

@Composable
private fun GitHubPrListView(
    gh: GitHubPrUiState,
    onSelectStateFilter: (GitHubPrListStateFilter) -> Unit,
    onSelectPr: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // State Filter Chips
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            listOf(
                GitHubPrListStateFilter.OPEN to "开放中",
                GitHubPrListStateFilter.MERGED to "已合并",
                GitHubPrListStateFilter.CLOSED to "已关闭",
            ).forEach { (filter, label) ->
                val selected = gh.stateFilter == filter
                GitHubFilterChip(
                    label = label,
                    selected = selected,
                    testTag = "gh_pr_filter_${filter.name.lowercase()}",
                    onClick = { onSelectStateFilter(filter) },
                )
            }
        }

        if (gh.prs.isEmpty()) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = when {
                        gh.listLoading -> "正在加载拉取请求列表…"
                        gh.stateFilter == GitHubPrListStateFilter.OPEN -> "当前仓库没有开放中的拉取请求"
                        gh.stateFilter == GitHubPrListStateFilter.MERGED -> "暂无已合并的拉取请求"
                        else -> "暂无已关闭的拉取请求"
                    },
                    fontSize = 12.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("gh_pr_list"),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                items(gh.prs, key = { it.number }) { pr ->
                    GitHubPrSummaryCard(
                        pr = pr,
                        isCurrentBranch = pr.number == gh.currentPrNumber,
                        onClick = { onSelectPr(pr.number) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GitHubPrSummaryCard(
    pr: GitHubPrSummary,
    isCurrentBranch: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.8f),
        border = BorderStroke(
            width = 1.dp,
            color = if (isCurrentBranch) Everforest.BoldGold.copy(alpha = 0.5f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .testTag("gh_pr_item_${pr.number}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "#${pr.number}",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldGold,
                    )
                    if (isCurrentBranch) {
                        GitHubTinyBadge(text = "当前分支", color = Everforest.BoldGold)
                    }
                    if (pr.isDraft) {
                        GitHubTinyBadge(text = "草稿", color = Everforest.Grey2)
                    } else if (pr.state == GitHubPrState.MERGED) {
                        GitHubTinyBadge(text = "已合并", color = Everforest.Purple)
                    } else if (pr.state == GitHubPrState.CLOSED) {
                        GitHubTinyBadge(text = "已关闭", color = Everforest.Red)
                    }
                }
                Text(
                    text = "+${pr.additions} / -${pr.deletions}",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey2,
                )
            }

            Text(
                text = pr.title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = "@${pr.author} · ${pr.headRefName} → ${pr.baseRefName} · ${pr.changedFiles} 个文件",
                fontSize = 11.sp,
                color = Everforest.CommentGrey,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (pr.checks.total > 0) {
                    val ciColor = when {
                        pr.checks.failed > 0 -> Everforest.Red
                        pr.checks.pending > 0 -> Everforest.BoldGold
                        else -> Everforest.Green
                    }
                    GitHubTinyBadge(text = pr.checks.shortBadgeLabel(), color = ciColor)
                }
                if (pr.reviewDecision != GitHubReviewDecision.NONE) {
                    val revColor = when (pr.reviewDecision) {
                        GitHubReviewDecision.APPROVED -> Everforest.Green
                        GitHubReviewDecision.CHANGES_REQUESTED -> Everforest.Red
                        else -> Everforest.Aqua
                    }
                    GitHubTinyBadge(text = pr.reviewDecision.displayLabel(), color = revColor)
                }
                if (pr.mergeable == GitHubMergeableState.CONFLICTING) {
                    GitHubTinyBadge(text = "存在合并冲突", color = Everforest.Red)
                }
                val unresolved = pr.unresolvedThreadCount ?: 0
                if (unresolved > 0) {
                    GitHubTinyBadge(text = "$unresolved 条未解决讨论", color = Everforest.BoldGold)
                }
            }
        }
    }
}

@Composable
private fun GitHubPrDetailView(
    state: ConsoleUiState,
    gh: GitHubPrUiState,
    detail: GitHubPrDetail?,
    busy: Boolean,
    onSelectSubTab: (GitHubPrSubTab) -> Unit,
    onOpenPrDiff: (number: Int, filePath: String?) -> Unit,
    onLoadCheckLog: (runId: String, jobId: String?, checkName: String) -> Unit,
    onCloseCheckLog: () -> Unit,
    onRerunFailed: (runId: String) -> Unit,
    onSendCiFailureToAgent: (checkRun: GitHubPrCheckRun, log: String, sendImmediately: Boolean) -> Unit,
    onSubmitReview: (number: Int, event: GitHubReviewEvent, body: String, includeDraftComments: Boolean, onSuccess: () -> Unit) -> Unit,
    onReplyThread: (threadId: String, body: String, onSuccess: () -> Unit) -> Unit,
    onToggleThreadResolved: (threadId: String, resolved: Boolean) -> Unit,
    onSendThreadsToAgent: (threads: List<GitHubReviewThread>, sendImmediately: Boolean) -> Unit,
    onMergePr: (number: Int, method: GitHubMergeMethod, deleteBranch: Boolean, auto: Boolean, onSuccess: () -> Unit) -> Unit,
    onAddPrDraftComment: (filePath: String, lineNumber: Int, side: DiffReviewSide, codeSnippet: String, comment: String) -> Unit,
    onUpdatePrDraftComment: (commentId: String, comment: String) -> Unit,
    onRemovePrDraftComment: (commentId: String) -> Unit,
    onClearPrDraftComments: () -> Unit,
    onSendPrDraftCommentsToAgent: (sendImmediately: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val summary = detail?.summary ?: gh.selectedPrSummary
    if (summary == null) {
        Box(modifier = modifier, contentAlignment = Alignment.Center) {
            if (gh.detailLoading) {
                CircularProgressIndicator(
                    color = Everforest.Green,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(22.dp),
                )
            } else {
                Text("未找到该 PR 的详细信息", fontSize = 12.5.sp, color = Everforest.CommentGrey)
            }
        }
        return
    }

    val unresolvedThreads = remember(detail?.reviewThreads) {
        detail?.reviewThreads?.filter { !it.isResolved }.orEmpty()
    }

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Compact PR summary + readiness card
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg2.copy(alpha = 0.72f),
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = summary.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "@${summary.author} · ${summary.headRefName} → ${summary.baseRefName} · +${summary.additions}/-${summary.deletions} (${summary.changedFiles} 文件)",
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val stateColor = when {
                        summary.isDraft -> Everforest.Grey2
                        summary.state == GitHubPrState.MERGED -> Everforest.Purple
                        summary.state == GitHubPrState.CLOSED -> Everforest.Red
                        else -> Everforest.Green
                    }
                    val stateText = when {
                        summary.isDraft -> "草稿"
                        summary.state == GitHubPrState.MERGED -> "已合并"
                        summary.state == GitHubPrState.CLOSED -> "已关闭"
                        else -> "开放中"
                    }
                    GitHubTinyBadge(text = stateText, color = stateColor)

                    val ciColor = when {
                        summary.checks.failed > 0 -> Everforest.Red
                        summary.checks.pending > 0 -> Everforest.BoldGold
                        summary.checks.total > 0 -> Everforest.Green
                        else -> Everforest.Grey2
                    }
                    GitHubTinyBadge(text = summary.checks.shortBadgeLabel(), color = ciColor)

                    val revColor = when (summary.reviewDecision) {
                        GitHubReviewDecision.APPROVED -> Everforest.Green
                        GitHubReviewDecision.CHANGES_REQUESTED -> Everforest.Red
                        GitHubReviewDecision.REVIEW_REQUIRED -> Everforest.BoldGold
                        GitHubReviewDecision.NONE -> Everforest.Grey2
                    }
                    GitHubTinyBadge(text = summary.reviewDecision.displayLabel(), color = revColor)

                    val mergeColor = when (summary.mergeable) {
                        GitHubMergeableState.MERGEABLE -> Everforest.Green
                        GitHubMergeableState.CONFLICTING -> Everforest.Red
                        GitHubMergeableState.UNKNOWN -> Everforest.CommentGrey
                    }
                    GitHubTinyBadge(text = summary.mergeable.displayLabel(), color = mergeColor)
                }
            }
        }

        // Sub-tabs: Checks / Reviews / Diff
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val checksLabel = buildString {
                append("检查与合入")
                if (summary.checks.failed > 0) append(" (${summary.checks.failed} 失败)")
                else if (summary.checks.pending > 0) append(" (${summary.checks.pending} 运行中)")
            }
            val reviewsLabel = buildString {
                append("评审讨论")
                val totalBadge = unresolvedThreads.size + gh.prDraftReviewComments.size
                if (totalBadge > 0) append(" ($totalBadge)")
            }
            val diffLabel = "变更对比 (${summary.changedFiles})"

            GitHubFilterChip(
                label = checksLabel,
                selected = gh.activeSubTab == GitHubPrSubTab.CHECKS,
                testTag = "gh_pr_subtab_checks",
                onClick = { onSelectSubTab(GitHubPrSubTab.CHECKS) },
            )
            GitHubFilterChip(
                label = reviewsLabel,
                selected = gh.activeSubTab == GitHubPrSubTab.REVIEWS,
                testTag = "gh_pr_subtab_reviews",
                onClick = { onSelectSubTab(GitHubPrSubTab.REVIEWS) },
            )
            GitHubFilterChip(
                label = diffLabel,
                selected = gh.activeSubTab == GitHubPrSubTab.DIFF,
                testTag = "gh_pr_subtab_diff",
                onClick = { onSelectSubTab(GitHubPrSubTab.DIFF) },
            )
        }

        when (gh.activeSubTab) {
            GitHubPrSubTab.CHECKS -> GitHubPrChecksTab(
                state = state,
                gh = gh,
                detail = detail,
                summary = summary,
                busy = busy,
                unresolvedCount = unresolvedThreads.size,
                onLoadCheckLog = onLoadCheckLog,
                onCloseCheckLog = onCloseCheckLog,
                onRerunFailed = onRerunFailed,
                onSendCiFailureToAgent = onSendCiFailureToAgent,
                onMergePr = onMergePr,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            GitHubPrSubTab.REVIEWS -> GitHubPrReviewsTab(
                state = state,
                gh = gh,
                detail = detail,
                summary = summary,
                busy = busy,
                onSubmitReview = onSubmitReview,
                onReplyThread = onReplyThread,
                onToggleThreadResolved = onToggleThreadResolved,
                onSendThreadsToAgent = onSendThreadsToAgent,
                onClearPrDraftComments = onClearPrDraftComments,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
            GitHubPrSubTab.DIFF -> GitHubPrDiffTab(
                state = state,
                gh = gh,
                detail = detail,
                summary = summary,
                busy = busy,
                onOpenPrDiff = onOpenPrDiff,
                onAddPrDraftComment = onAddPrDraftComment,
                onUpdatePrDraftComment = onUpdatePrDraftComment,
                onRemovePrDraftComment = onRemovePrDraftComment,
                onClearPrDraftComments = onClearPrDraftComments,
                onSendPrDraftCommentsToAgent = onSendPrDraftCommentsToAgent,
                onSendThreadToAgent = { thread -> onSendThreadsToAgent(listOf(thread), true) },
                onToggleThreadResolved = onToggleThreadResolved,
                onSwitchToReviewsTab = { onSelectSubTab(GitHubPrSubTab.REVIEWS) },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GitHubPrChecksTab(
    state: ConsoleUiState,
    gh: GitHubPrUiState,
    detail: GitHubPrDetail?,
    summary: GitHubPrSummary,
    busy: Boolean,
    unresolvedCount: Int,
    onLoadCheckLog: (runId: String, jobId: String?, checkName: String) -> Unit,
    onCloseCheckLog: () -> Unit,
    onRerunFailed: (runId: String) -> Unit,
    onSendCiFailureToAgent: (checkRun: GitHubPrCheckRun, log: String, sendImmediately: Boolean) -> Unit,
    onMergePr: (number: Int, method: GitHubMergeMethod, deleteBranch: Boolean, auto: Boolean, onSuccess: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    val checkRuns = detail?.checkRuns.orEmpty()
    val failedRunId = remember(checkRuns) {
        checkRuns.firstOrNull { (it.bucket == GitHubCheckBucket.FAIL || it.bucket == GitHubCheckBucket.CANCEL) && !it.runId.isNullOrBlank() }?.runId
    }
    var showBody by remember(summary.number) { mutableStateOf(false) }
    var showCommits by remember(summary.number) { mutableStateOf(false) }
    var mergeMethod by remember(summary.number) { mutableStateOf(GitHubMergeMethod.SQUASH) }
    var deleteBranch by remember(summary.number) { mutableStateOf(true) }
    var confirmingMerge by remember(summary.number) { mutableStateOf(false) }
    var logCopyCount by remember { mutableIntStateOf(0) }
    var copiedLog by remember { mutableStateOf(false) }

    LaunchedEffect(logCopyCount) {
        if (logCopyCount > 0) {
            copiedLog = true
            delay(1_600L)
            copiedLog = false
        }
    }

    LazyColumn(
        modifier = modifier.testTag("gh_pr_checks_list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Inline Check Log Viewer when user clicked "查看失败日志"
        if (gh.activeCheckLogRunId != null) {
            item(key = "active_check_log_card") {
                val activeCheckRun = checkRuns.firstOrNull {
                    it.runId == gh.activeCheckLogRunId &&
                        (gh.activeCheckLogJobId == null || it.jobId == gh.activeCheckLogJobId)
                } ?: GitHubPrCheckRun(
                    name = gh.activeCheckLogCheckName ?: "CI 任务",
                    status = "completed",
                    bucket = GitHubCheckBucket.FAIL,
                    runId = gh.activeCheckLogRunId,
                    jobId = gh.activeCheckLogJobId,
                )

                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.BgDim,
                    border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth().testTag("gh_pr_check_log_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "任务日志 · ${gh.activeCheckLogCheckName ?: "CI"}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.Red,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                val logText = gh.activeCheckLogContent.orEmpty()
                                if (logText.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            if (copyTextToClipboard(logText)) logCopyCount++
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                    ) {
                                        Text(
                                            text = if (copiedLog) "已复制" else "复制日志",
                                            fontSize = 11.sp,
                                            color = if (copiedLog) Everforest.Green else Everforest.Grey2,
                                        )
                                    }
                                }
                                IconButton(onClick = onCloseCheckLog, modifier = Modifier.size(24.dp)) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "关闭日志",
                                        tint = Everforest.Grey2,
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                        }

                        if (gh.checkLogLoading) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(vertical = 8.dp),
                            ) {
                                CircularProgressIndicator(
                                    color = Everforest.BoldGold,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text("正在拉取任务失败日志…", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                            }
                        } else {
                            val logContent = gh.activeCheckLogContent.orEmpty()
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 90.dp, max = 230.dp)
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(Everforest.Bg0)
                                    .verticalScroll(rememberScrollState())
                                    .horizontalScroll(rememberScrollState())
                                    .padding(8.dp),
                            ) {
                                Text(
                                    text = logContent.ifBlank { "（无日志输出）" },
                                    fontSize = 10.5.sp,
                                    lineHeight = 15.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Everforest.Fg,
                                )
                            }
                            if (gh.activeCheckLogTruncated) {
                                Text(
                                    text = "日志较长，已保留尾部 48 KB 关键报错",
                                    fontSize = 10.5.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedButton(
                                    onClick = { onSendCiFailureToAgent(activeCheckRun, logContent, false) },
                                    enabled = !busy && logContent.isNotBlank(),
                                    border = BorderStroke(1.dp, Everforest.Bg4),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Text("填入输入框", fontSize = 11.5.sp, color = Everforest.Fg)
                                }
                                Spacer(Modifier.width(8.dp))
                                Button(
                                    onClick = { onSendCiFailureToAgent(activeCheckRun, logContent, true) },
                                    enabled = !busy && logContent.isNotBlank(),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Everforest.Green,
                                        contentColor = Everforest.BgDim,
                                    ),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("gh_pr_btn_fix_ci_with_agent"),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.Send,
                                        contentDescription = null,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = if (state.activeSessionId != null) "让助手修复 CI" else "填入修复提示",
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // CI Checks header + rerun failed button
        item(key = "ci_section_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "CI 检查任务 (${checkRuns.size})",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.BoldFg,
                )
                if (failedRunId != null) {
                    OutlinedButton(
                        onClick = { onRerunFailed(failedRunId) },
                        enabled = !busy,
                        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(7.dp),
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 3.dp),
                        modifier = Modifier.testTag("gh_pr_btn_rerun_failed"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Replay,
                            contentDescription = null,
                            tint = Everforest.BoldGold,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("重跑失败任务", fontSize = 11.sp, color = Everforest.BoldGold)
                    }
                }
            }
        }

        if (checkRuns.isEmpty()) {
            item(key = "ci_empty") {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg2.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (gh.detailLoading) "正在加载 CI 任务…" else "该拉取请求暂无 CI 检查记录",
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        } else {
            items(checkRuns, key = { "${it.workflow.orEmpty()}:${it.name}:${it.jobId.orEmpty()}" }) { check ->
                GitHubCheckRunRow(
                    check = check,
                    busy = busy,
                    onInspectLog = {
                        check.runId?.let { rid -> onLoadCheckLog(rid, check.jobId, check.name) }
                    },
                )
            }
        }

        // Collapsible PR Description
        if (!detail?.body.isNullOrBlank()) {
            item(key = "pr_body_card") {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg2.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showBody = !showBody },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("PR 说明", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = Everforest.Fg)
                            Icon(
                                imageVector = if (showBody) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (showBody) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = detail?.body.orEmpty().trim(),
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp,
                                color = Everforest.Fg,
                            )
                        }
                    }
                }
            }
        }

        // Collapsible Commits list
        val commits = detail?.commits.orEmpty()
        if (commits.isNotEmpty()) {
            item(key = "pr_commits_card") {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg2.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { showCommits = !showCommits },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "提交记录 (${commits.size})",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.Fg,
                            )
                            Icon(
                                imageVector = if (showCommits) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = Everforest.Grey2,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (showCommits) {
                            commits.forEach { c ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = c.oid,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Everforest.BoldGold,
                                    )
                                    Text(
                                        text = c.messageHeadline,
                                        fontSize = 11.5.sp,
                                        color = Everforest.Fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Safe PR Merge Section (shown only for OPEN PRs)
        if (summary.state == GitHubPrState.OPEN) {
            item(key = "pr_merge_card") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.Bg2.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth().testTag("gh_pr_merge_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "合入目标分支（${summary.baseRefName}）",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldFg,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            listOf(
                                GitHubMergeMethod.SQUASH to "Squash 压缩",
                                GitHubMergeMethod.MERGE to "Merge 合并",
                                GitHubMergeMethod.REBASE to "Rebase 变基",
                            ).forEach { (method, label) ->
                                GitHubFilterChip(
                                    label = label,
                                    selected = mergeMethod == method,
                                    testTag = "gh_pr_merge_method_${method.name.lowercase()}",
                                    onClick = { mergeMethod = method },
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.clickable { deleteBranch = !deleteBranch },
                        ) {
                            Checkbox(
                                checked = deleteBranch,
                                onCheckedChange = { deleteBranch = it },
                                colors = CheckboxDefaults.colors(
                                    checkedColor = Everforest.Green,
                                    uncheckedColor = Everforest.Grey1,
                                    checkmarkColor = Everforest.BgDim,
                                ),
                                modifier = Modifier.size(18.dp),
                            )
                            Text("合并后自动删除远端源分支", fontSize = 11.5.sp, color = Everforest.Fg)
                        }

                        if (summary.isDraft) {
                            Text(
                                text = "当前为草稿 PR，请先在 GitHub 标记为 Ready for Review 后再合并",
                                fontSize = 11.sp,
                                color = Everforest.CommentGrey,
                            )
                        } else if (confirmingMerge) {
                            val warnings = buildList {
                                if (summary.mergeable == GitHubMergeableState.CONFLICTING) add("存在合并冲突")
                                if (summary.checks.failed > 0) add("仍有 ${summary.checks.failed} 项 CI 检查失败")
                                if (summary.checks.pending > 0) add("仍有 ${summary.checks.pending} 项 CI 正在运行")
                                if (unresolvedCount > 0) add("仍有 $unresolvedCount 条未解决评审讨论")
                            }
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Everforest.BgYellow,
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
                                modifier = Modifier.fillMaxWidth().testTag("gh_pr_merge_confirm_box"),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = "确认将 PR #${summary.number} 合并至 ${summary.baseRefName}？",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Everforest.BoldGold,
                                    )
                                    if (warnings.isNotEmpty()) {
                                        Text(
                                            text = "风险提示：${warnings.joinToString("、")}",
                                            fontSize = 11.sp,
                                            color = Everforest.Red,
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        TextButton(
                                            onClick = { confirmingMerge = false },
                                            enabled = !busy,
                                        ) {
                                            Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                                        }
                                        Spacer(Modifier.width(6.dp))
                                        Button(
                                            onClick = {
                                                onMergePr(summary.number, mergeMethod, deleteBranch, false) {
                                                    confirmingMerge = false
                                                }
                                            },
                                            enabled = !busy,
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Everforest.Green,
                                                contentColor = Everforest.BgDim,
                                            ),
                                            shape = RoundedCornerShape(8.dp),
                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                            modifier = Modifier.testTag("gh_pr_btn_confirm_merge"),
                                        ) {
                                            Text("确认合并", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        } else {
                            Button(
                                onClick = { confirmingMerge = true },
                                enabled = !busy && summary.mergeable != GitHubMergeableState.CONFLICTING,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Everforest.Green,
                                    contentColor = Everforest.BgDim,
                                ),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
                                modifier = Modifier.fillMaxWidth().testTag("gh_pr_btn_merge"),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.MergeType,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = if (summary.mergeable == GitHubMergeableState.CONFLICTING) {
                                        "请先解决合并冲突"
                                    } else {
                                        "合并 PR #${summary.number}"
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        } else if (summary.state == GitHubPrState.MERGED) {
            val activeWorktree = state.activeSession?.worktree?.takeIf { it.cleanedUp != true }
            if (activeWorktree != null) {
                item(key = "post_merge_worktree_hint") {
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = Everforest.Purple.copy(alpha = 0.12f),
                        border = BorderStroke(1.dp, Everforest.Purple.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "该 PR 已合并。当前会话关联独立分支「${activeWorktree.branch}」，归档会话后将自动清理对应工作区目录。",
                            fontSize = 11.5.sp,
                            color = Everforest.Fg,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubCheckRunRow(
    check: GitHubPrCheckRun,
    busy: Boolean,
    onInspectLog: () -> Unit,
) {
    val color = when (check.bucket) {
        GitHubCheckBucket.PASS -> Everforest.Green
        GitHubCheckBucket.FAIL, GitHubCheckBucket.CANCEL -> Everforest.Red
        GitHubCheckBucket.PENDING -> Everforest.BoldGold
        GitHubCheckBucket.SKIPPING -> Everforest.CommentGrey
    }
    val icon = when (check.bucket) {
        GitHubCheckBucket.PASS -> Icons.Rounded.CheckCircle
        GitHubCheckBucket.FAIL, GitHubCheckBucket.CANCEL -> Icons.Rounded.Cancel
        GitHubCheckBucket.PENDING -> Icons.Rounded.Schedule
        GitHubCheckBucket.SKIPPING -> Icons.Rounded.RemoveCircleOutline
    }

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Everforest.Bg2.copy(alpha = 0.65f),
        border = BorderStroke(
            width = 1.dp,
            color = if (check.bucket == GitHubCheckBucket.FAIL) Everforest.Red.copy(alpha = 0.4f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("gh_pr_check_row_${check.name}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = color,
                    modifier = Modifier.size(16.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = check.name,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        check.workflow?.let { append(it).append(" · ") }
                        append(check.bucket.displayLabel())
                    }
                    Text(
                        text = meta,
                        fontSize = 10.5.sp,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!check.runId.isNullOrBlank()) {
                    val isFailed = check.bucket == GitHubCheckBucket.FAIL || check.bucket == GitHubCheckBucket.CANCEL
                    TextButton(
                        onClick = onInspectLog,
                        enabled = !busy,
                        contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                        modifier = Modifier.testTag("gh_pr_btn_check_log_${check.runId}_${check.jobId.orEmpty()}"),
                    ) {
                        Text(
                            text = if (isFailed) "失败日志" else "日志",
                            fontSize = 11.sp,
                            fontWeight = if (isFailed) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isFailed) Everforest.Red else Everforest.Aqua,
                        )
                    }
                }
                if (!check.link.isNullOrBlank()) {
                    IconButton(
                        onClick = { openExternalUrl(check.link) },
                        modifier = Modifier.size(24.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = "在 GitHub 打开检查详情",
                            tint = Everforest.Grey1,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubPrReviewsTab(
    state: ConsoleUiState,
    gh: GitHubPrUiState,
    detail: GitHubPrDetail?,
    summary: GitHubPrSummary,
    busy: Boolean,
    onSubmitReview: (number: Int, event: GitHubReviewEvent, body: String, includeDraftComments: Boolean, onSuccess: () -> Unit) -> Unit,
    onReplyThread: (threadId: String, body: String, onSuccess: () -> Unit) -> Unit,
    onToggleThreadResolved: (threadId: String, resolved: Boolean) -> Unit,
    onSendThreadsToAgent: (threads: List<GitHubReviewThread>, sendImmediately: Boolean) -> Unit,
    onClearPrDraftComments: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val allThreads = detail?.reviewThreads.orEmpty()
    val unresolvedThreads = remember(allThreads) { allThreads.filter { !it.isResolved } }
    val reviews = remember(detail?.reviews) {
        detail?.reviews?.filter { it.body.isNotBlank() || it.state == "APPROVED" || it.state == "CHANGES_REQUESTED" }.orEmpty()
    }

    var onlyUnresolved by remember(summary.number) { mutableStateOf(true) }
    val displayedThreads = if (onlyUnresolved) unresolvedThreads else allThreads

    var reviewEvent by remember(summary.number) { mutableStateOf(GitHubReviewEvent.COMMENT) }
    var reviewBody by remember(summary.number) { mutableStateOf("") }
    var includeDraftComments by remember(summary.number, gh.prDraftReviewComments.size) {
        mutableStateOf(gh.prDraftReviewComments.isNotEmpty())
    }
    var confirmingReviewSubmit by remember(summary.number) { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier.testTag("gh_pr_reviews_list"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Filter + "Send all unresolved to Agent" bar
        item(key = "threads_header_bar") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    GitHubFilterChip(
                        label = "未解决 (${unresolvedThreads.size})",
                        selected = onlyUnresolved,
                        testTag = "gh_pr_threads_filter_unresolved",
                        onClick = { onlyUnresolved = true },
                    )
                    GitHubFilterChip(
                        label = "全部 (${allThreads.size})",
                        selected = !onlyUnresolved,
                        testTag = "gh_pr_threads_filter_all",
                        onClick = { onlyUnresolved = false },
                    )
                }

                if (unresolvedThreads.isNotEmpty()) {
                    Button(
                        onClick = { onSendThreadsToAgent(unresolvedThreads, true) },
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Green,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("gh_pr_btn_send_all_threads"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            modifier = Modifier.size(12.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = if (state.activeSessionId != null) "全部交给助手" else "填入输入框",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }

        // Top-level Review verdicts
        if (reviews.isNotEmpty()) {
            item(key = "reviews_verdict_title") {
                Text(
                    text = "评审记录 (${reviews.size})",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.CommentGrey,
                )
            }
            items(reviews, key = { "rev:${it.id}" }) { rev ->
                val badgeColor = when (rev.state) {
                    "APPROVED" -> Everforest.Green
                    "CHANGES_REQUESTED" -> Everforest.Red
                    else -> Everforest.Aqua
                }
                val badgeLabel = when (rev.state) {
                    "APPROVED" -> "批准通过"
                    "CHANGES_REQUESTED" -> "要求修改"
                    else -> "评论"
                }
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg2.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "@${rev.author}",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Everforest.BoldFg,
                            )
                            GitHubTinyBadge(text = badgeLabel, color = badgeColor)
                        }
                        if (rev.body.isNotBlank()) {
                            Text(
                                text = rev.body.trim(),
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = Everforest.Fg,
                            )
                        }
                    }
                }
            }
        }

        // Inline Review Threads
        if (displayedThreads.isEmpty()) {
            item(key = "threads_empty") {
                Surface(
                    shape = RoundedCornerShape(9.dp),
                    color = Everforest.Bg2.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (onlyUnresolved && allThreads.isNotEmpty()) {
                            "所有行内评审讨论均已解决"
                        } else {
                            "暂无行内评审讨论"
                        },
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        } else {
            items(displayedThreads, key = { "thread:${it.id}" }) { thread ->
                GitHubReviewThreadCard(
                    thread = thread,
                    busy = busy,
                    hasActiveSession = state.activeSessionId != null,
                    onSendToAgent = { onSendThreadsToAgent(listOf(thread), true) },
                    onReply = { body, onDone -> onReplyThread(thread.id, body, onDone) },
                    onToggleResolved = { onToggleThreadResolved(thread.id, !thread.isResolved) },
                )
            }
        }

        // Submit Review Form
        if (summary.state == GitHubPrState.OPEN) {
            item(key = "submit_review_card") {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Everforest.Bg2.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier.fillMaxWidth().testTag("gh_pr_submit_review_card"),
                ) {
                    Column(
                        modifier = Modifier.padding(11.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "提交 GitHub 评审",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.BoldFg,
                        )

                        if (gh.prDraftReviewComments.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Everforest.BgYellow,
                                border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 9.dp, vertical = 6.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clickable { includeDraftComments = !includeDraftComments },
                                    ) {
                                        Checkbox(
                                            checked = includeDraftComments,
                                            onCheckedChange = { includeDraftComments = it },
                                            colors = CheckboxDefaults.colors(
                                                checkedColor = Everforest.BoldGold,
                                                uncheckedColor = Everforest.Grey1,
                                                checkmarkColor = Everforest.BgDim,
                                            ),
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = "附带 ${gh.prDraftReviewComments.size} 条变更行内批注",
                                            fontSize = 11.5.sp,
                                            color = Everforest.BoldGold,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                    Text(
                                        text = "清空",
                                        fontSize = 11.sp,
                                        color = Everforest.CommentGrey,
                                        modifier = Modifier
                                            .clickable(onClick = onClearPrDraftComments)
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                GitHubReviewEvent.COMMENT to "仅评论",
                                GitHubReviewEvent.APPROVE to "批准通过",
                                GitHubReviewEvent.REQUEST_CHANGES to "要求修改",
                            ).forEach { (ev, label) ->
                                GitHubFilterChip(
                                    label = label,
                                    selected = reviewEvent == ev,
                                    testTag = "gh_pr_review_event_${ev.name.lowercase()}",
                                    onClick = {
                                        reviewEvent = ev
                                        confirmingReviewSubmit = false
                                    },
                                )
                            }
                        }

                        OutlinedTextField(
                            value = reviewBody,
                            onValueChange = { reviewBody = it },
                            placeholder = {
                                Text(
                                    text = when (reviewEvent) {
                                        GitHubReviewEvent.APPROVE -> "可选：补充批准说明…"
                                        GitHubReviewEvent.REQUEST_CHANGES -> "说明需要修改的问题…"
                                        GitHubReviewEvent.COMMENT -> "输入评审意见…"
                                    },
                                    fontSize = 12.sp,
                                    color = Everforest.CommentGrey,
                                )
                            },
                            textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                            minLines = 2,
                            maxLines = 5,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Everforest.Aqua,
                                unfocusedBorderColor = Everforest.Bg4,
                                cursorColor = Everforest.Aqua,
                                focusedContainerColor = Everforest.BgDim,
                                unfocusedContainerColor = Everforest.BgDim,
                            ),
                            modifier = Modifier.fillMaxWidth().testTag("gh_pr_input_review_body"),
                        )

                        val hasInline = includeDraftComments && gh.prDraftReviewComments.isNotEmpty()
                        val canSubmit = !busy && (
                            reviewEvent == GitHubReviewEvent.APPROVE ||
                                reviewBody.isNotBlank() ||
                                hasInline
                            )
                        val needsConfirm = reviewEvent != GitHubReviewEvent.COMMENT

                        if (confirmingReviewSubmit && needsConfirm) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = if (reviewEvent == GitHubReviewEvent.APPROVE) {
                                        "确认批准此 PR？"
                                    } else {
                                        "确认提交「要求修改」？"
                                    },
                                    fontSize = 11.5.sp,
                                    color = Everforest.BoldGold,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { confirmingReviewSubmit = false }, enabled = !busy) {
                                    Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                                }
                                Button(
                                    onClick = {
                                        onSubmitReview(summary.number, reviewEvent, reviewBody, hasInline) {
                                            reviewBody = ""
                                            confirmingReviewSubmit = false
                                        }
                                    },
                                    enabled = canSubmit,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (reviewEvent == GitHubReviewEvent.APPROVE) Everforest.Green else Everforest.Red,
                                        contentColor = Everforest.BgDim,
                                    ),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                    modifier = Modifier.testTag("gh_pr_btn_confirm_submit_review"),
                                ) {
                                    Text("确认提交", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                Button(
                                    onClick = {
                                        if (needsConfirm) {
                                            confirmingReviewSubmit = true
                                        } else {
                                            onSubmitReview(summary.number, reviewEvent, reviewBody, hasInline) {
                                                reviewBody = ""
                                            }
                                        }
                                    },
                                    enabled = canSubmit,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = when (reviewEvent) {
                                            GitHubReviewEvent.APPROVE -> Everforest.Green
                                            GitHubReviewEvent.REQUEST_CHANGES -> Everforest.Red
                                            GitHubReviewEvent.COMMENT -> Everforest.Aqua
                                        },
                                        contentColor = Everforest.BgDim,
                                    ),
                                    shape = RoundedCornerShape(8.dp),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                                    modifier = Modifier.testTag("gh_pr_btn_submit_review"),
                                ) {
                                    Text(
                                        text = when (reviewEvent) {
                                            GitHubReviewEvent.APPROVE -> "批准通过"
                                            GitHubReviewEvent.REQUEST_CHANGES -> "提交修改要求"
                                            GitHubReviewEvent.COMMENT -> "发表评审评论"
                                        },
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubReviewThreadCard(
    thread: GitHubReviewThread,
    busy: Boolean,
    hasActiveSession: Boolean,
    onSendToAgent: () -> Unit,
    onReply: (body: String, onDone: () -> Unit) -> Unit,
    onToggleResolved: () -> Unit,
) {
    var replying by remember(thread.id) { mutableStateOf(false) }
    var replyDraft by remember(thread.id) { mutableStateOf("") }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2.copy(alpha = 0.7f),
        border = BorderStroke(
            width = 1.dp,
            color = if (thread.isResolved) Everforest.Bg3 else Everforest.Aqua.copy(alpha = 0.45f),
        ),
        modifier = Modifier.fillMaxWidth().testTag("gh_pr_thread_card_${thread.id}"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val lineNum = thread.line ?: thread.originalLine
                Text(
                    text = if (lineNum != null) "${thread.path}:$lineNum" else thread.path,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.BoldGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (thread.isOutdated) {
                        GitHubTinyBadge(text = "已过期", color = Everforest.CommentGrey)
                    }
                    GitHubTinyBadge(
                        text = if (thread.isResolved) "已解决" else "未解决",
                        color = if (thread.isResolved) Everforest.Green else Everforest.BoldGold,
                    )
                }
            }

            thread.comments.forEachIndexed { idx, comment ->
                if (idx > 0) {
                    HorizontalDivider(color = Everforest.Bg3.copy(alpha = 0.6f))
                }
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "@${comment.author}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldFg,
                    )
                    Text(
                        text = comment.body.trim(),
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                        color = Everforest.Fg,
                    )
                }
            }

            // Action row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!thread.isResolved) {
                    OutlinedButton(
                        onClick = onSendToAgent,
                        enabled = !busy,
                        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(7.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 3.dp),
                        modifier = Modifier.testTag("gh_pr_thread_send_agent_${thread.id}"),
                    ) {
                        Text(
                            text = if (hasActiveSession) "交给助手处理" else "填入输入框",
                            fontSize = 11.sp,
                            color = Everforest.Green,
                        )
                    }
                }
                TextButton(
                    onClick = { replying = !replying },
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("gh_pr_thread_reply_btn_${thread.id}"),
                ) {
                    Text(if (replying) "收起回复" else "回复", fontSize = 11.sp, color = Everforest.Aqua)
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = onToggleResolved,
                    enabled = !busy,
                    contentPadding = PaddingValues(horizontal = 7.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("gh_pr_thread_resolve_btn_${thread.id}"),
                ) {
                    Text(
                        text = if (thread.isResolved) "重新打开" else "标记已解决",
                        fontSize = 11.sp,
                        color = Everforest.Grey2,
                    )
                }
            }

            if (replying) {
                OutlinedTextField(
                    value = replyDraft,
                    onValueChange = { replyDraft = it },
                    placeholder = { Text("回复该评审讨论…", fontSize = 11.5.sp, color = Everforest.CommentGrey) },
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                    minLines = 2,
                    maxLines = 4,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Everforest.Aqua,
                        unfocusedBorderColor = Everforest.Bg4,
                        cursorColor = Everforest.Aqua,
                        focusedContainerColor = Everforest.BgDim,
                        unfocusedContainerColor = Everforest.BgDim,
                    ),
                    modifier = Modifier.fillMaxWidth().testTag("gh_pr_thread_reply_input_${thread.id}"),
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Button(
                        onClick = {
                            onReply(replyDraft) {
                                replyDraft = ""
                                replying = false
                            }
                        },
                        enabled = !busy && replyDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Aqua,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(7.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("gh_pr_thread_reply_send_${thread.id}"),
                    ) {
                        Text("发送回复", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun GitHubPrDiffTab(
    state: ConsoleUiState,
    gh: GitHubPrUiState,
    detail: GitHubPrDetail?,
    summary: GitHubPrSummary,
    busy: Boolean,
    onOpenPrDiff: (number: Int, filePath: String?) -> Unit,
    onAddPrDraftComment: (filePath: String, lineNumber: Int, side: DiffReviewSide, codeSnippet: String, comment: String) -> Unit,
    onUpdatePrDraftComment: (commentId: String, comment: String) -> Unit,
    onRemovePrDraftComment: (commentId: String) -> Unit,
    onClearPrDraftComments: () -> Unit,
    onSendPrDraftCommentsToAgent: (sendImmediately: Boolean) -> Unit,
    onSendThreadToAgent: (GitHubReviewThread) -> Unit,
    onToggleThreadResolved: (threadId: String, resolved: Boolean) -> Unit,
    onSwitchToReviewsTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val changedFiles = detail?.files.orEmpty()

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (changedFiles.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GitHubFilterChip(
                    label = "全部文件 (${changedFiles.size})",
                    selected = gh.diffFilePath == null,
                    testTag = "gh_pr_diff_file_all",
                    onClick = { onOpenPrDiff(summary.number, null) },
                )
                changedFiles.forEach { file ->
                    val shortName = file.path.substringAfterLast('/')
                    GitHubFilterChip(
                        label = "$shortName (+${file.additions}/-${file.deletions})",
                        selected = gh.diffFilePath == file.path,
                        testTag = "gh_pr_diff_file_${file.path}",
                        onClick = { onOpenPrDiff(summary.number, file.path) },
                    )
                }
            }
        }

        if (gh.diffLoading && gh.diffContent == null) {
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = Everforest.Green,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp),
                    )
                    Text("正在拉取 PR #${summary.number} 变更对比…", fontSize = 12.sp, color = Everforest.CommentGrey)
                }
            }
        } else {
            StructuredDiffViewer(
                rawDiff = gh.diffContent.orEmpty(),
                fallbackFilePath = gh.diffFilePath,
                truncated = gh.diffTruncated,
                reviewComments = gh.prDraftReviewComments,
                hasActiveSession = state.activeSessionId != null,
                busy = busy || gh.diffLoading,
                onAddComment = onAddPrDraftComment,
                onUpdateComment = onUpdatePrDraftComment,
                onRemoveComment = onRemovePrDraftComment,
                onClearComments = onClearPrDraftComments,
                onSendReviewComments = { onSendPrDraftCommentsToAgent(true) },
                onFillReviewComments = { onSendPrDraftCommentsToAgent(false) },
                githubReviewThreads = detail?.reviewThreads.orEmpty(),
                onSendThreadToAgent = onSendThreadToAgent,
                onToggleThreadResolved = onToggleThreadResolved,
                onSubmitCommentsToGitHub = if (summary.state == GitHubPrState.OPEN) onSwitchToReviewsTab else null,
                truncatedHint = "… PR 变更较长，已展示前 192 KB；点击上方单个文件标签可查看该文件完整差异",
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun GitHubFilterChip(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(7.dp),
        color = if (selected) Everforest.BgGreen else Everforest.Bg2,
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) Everforest.Green.copy(alpha = 0.55f) else Everforest.Bg3,
        ),
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) Everforest.Green else Everforest.Grey2,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun GitHubTinyBadge(
    text: String,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(5.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.4f)),
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = color,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
