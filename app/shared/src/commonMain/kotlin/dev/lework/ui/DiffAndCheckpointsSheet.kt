package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CompareArrows
import androidx.compose.material.icons.automirrored.rounded.MergeType
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.epochMillis
import dev.lework.platform.openExternalUrl
import dev.lework.protocol.*
import dev.lework.store.ConsoleUiState
import dev.lework.store.DiffReviewSide
import dev.lework.store.projectDirectoryShortLabel
import dev.lework.store.shortBadgeLabel
import kotlinx.coroutines.delay

@Composable
internal fun DiffAndCheckpointsSheet(
    state: ConsoleUiState,
    onSelectWorkspace: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpenFileDiff: (filePath: String?, baseCommitSha: String?, title: String) -> Unit,
    onCloseDiff: () -> Unit,
    onCreateCheckpoint: (String?) -> Unit,
    onRestoreCheckpoint: (CheckpointInfo) -> Unit,
    showHeaderTitle: Boolean = true,
    fillHeight: Boolean = false,
    onStageFiles: (filePath: String?, all: Boolean) -> Unit = { _, _ -> },
    onUnstageFiles: (filePath: String?, all: Boolean) -> Unit = { _, _ -> },
    onDiscardFile: (filePath: String) -> Unit = {},
    onCommitChanges: (message: String, stageAll: Boolean, onSuccess: () -> Unit) -> Unit = { _, _, _ -> },
    onPushBranch: (setUpstream: Boolean) -> Unit = {},
    onCreatePullRequest: (title: String, body: String, base: String?, draft: Boolean, onSuccess: () -> Unit) -> Unit = { _, _, _, _, _ -> },
    onApplyWorktree: (mode: GitApplyWorktreeMode) -> Unit = {},
    onAddReviewComment: (filePath: String, lineNumber: Int, side: DiffReviewSide, codeSnippet: String, comment: String) -> Unit = { _, _, _, _, _ -> },
    onUpdateReviewComment: (commentId: String, comment: String) -> Unit = { _, _ -> },
    onRemoveReviewComment: (commentId: String) -> Unit = {},
    onClearReviewComments: () -> Unit = {},
    onSendReviewComments: () -> Unit = {},
    onFillReviewComments: () -> Unit = {},
    onDismissGitError: () -> Unit = {},
    onOpenPullRequests: (() -> Unit)? = null,
) {
    var activeTab by remember { mutableStateOf(0) } // 0 = 变更对比, 1 = 快照回退
    var confirmingRestoreId by remember { mutableStateOf<String?>(null) }
    var confirmingDiscardPath by remember { mutableStateOf<String?>(null) }
    var confirmingWorktreeMerge by remember { mutableStateOf(false) }
    var worktreeMergeMode by remember { mutableStateOf(GitApplyWorktreeMode.MERGE) }
    var commitMessage by remember { mutableStateOf("") }
    var showPrForm by remember { mutableStateOf(false) }
    var prTitle by remember { mutableStateOf("") }
    var prBody by remember { mutableStateOf("") }
    var prDraft by remember { mutableStateOf(false) }
    var diffCopyCount by remember { mutableIntStateOf(0) }
    var copiedDiff by remember { mutableStateOf(false) }
    var prCopyCount by remember { mutableIntStateOf(0) }
    var copiedPrUrl by remember { mutableStateOf(false) }

    val readOnlyGit = state.isFamilyMemberRole
    val gitStatus = state.gitStatus
    val isNonGitRepo = gitStatus != null && !gitStatus.isGitRepo
    val activeWsList = state.activeWorkspaces
    val currentDiffPath = state.currentDiffWorkspacePath.ifBlank { activeWsList.firstOrNull().orEmpty() }
    val openedDiff = state.openedDiffContent
    val activeWorktree = if (readOnlyGit) null else state.activeSession?.worktree?.takeIf { it.cleanedUp != true }
    val busy = state.gitLoading || state.gitActionBusy

    LaunchedEffect(diffCopyCount) {
        if (diffCopyCount > 0) {
            copiedDiff = true
            delay(1_600L)
            copiedDiff = false
        }
    }

    LaunchedEffect(prCopyCount) {
        if (prCopyCount > 0) {
            copiedPrUrl = true
            delay(1_600L)
            copiedPrUrl = false
        }
    }

    // Automatically switch to diff tab when user clicks "对比改动" from a checkpoint row
    LaunchedEffect(openedDiff, isNonGitRepo, readOnlyGit) {
        if (openedDiff != null || isNonGitRepo || readOnlyGit) {
            activeTab = 0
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
            .heightIn(min = 420.dp, max = 660.dp)
            .padding(horizontal = 16.dp)
            .padding(bottom = 24.dp)
    }

    Column(
        modifier = containerModifier,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (showHeaderTitle) {
                    Text(
                        text = if (readOnlyGit) "工作区变更" else "变更与快照",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.Fg,
                    )
                }
                val subText = buildString {
                    val shortWs = projectDirectoryShortLabel(currentDiffPath, emptyFallback = "当前工作区")
                    append(shortWs)
                    gitStatus?.branch?.let { append(" · $it") }
                    if (gitStatus != null && gitStatus.isGitRepo) {
                        val ahead = gitStatus.ahead ?: 0
                        val behind = gitStatus.behind ?: 0
                        if (ahead > 0) append(" ↑$ahead")
                        if (behind > 0) append(" ↓$behind")
                        if (gitStatus.files.isNotEmpty()) {
                            append(" · +${gitStatus.totalAdditions} / -${gitStatus.totalDeletions}")
                        }
                    }
                }
                Text(
                    text = subText,
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (busy) {
                    CircularProgressIndicator(
                        color = Everforest.Green,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(16.dp),
                    )
                }
                IconButton(onClick = onRefresh, enabled = !busy) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = "刷新变更",
                        tint = Everforest.Grey2,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }

        // Optional multi-workspace switcher
        if (activeWsList.size > 1) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (wsPath in activeWsList) {
                    val wsName = projectDirectoryShortLabel(wsPath, emptyFallback = wsPath)
                    SidebarFilterPill(
                        label = wsName,
                        selected = currentDiffPath == wsPath,
                        onClick = { onSelectWorkspace(wsPath) },
                    )
                }
            }
        }

        // Top Segmented Tabs (hide when directory is not a Git repository or viewer is read-only)
        if (!isNonGitRepo && !readOnlyGit) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("diff_segmented_tabs"),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val fileCount = gitStatus?.files?.size ?: 0
                SidebarFilterPill(
                    label = if (fileCount > 0) "未提交改动 ($fileCount)" else "未提交改动",
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                )
                SidebarFilterPill(
                    label = if (state.checkpoints.isNotEmpty()) "版本快照 (${state.checkpoints.size})" else "版本快照",
                    selected = activeTab == 1,
                    onClick = {
                        onCloseDiff()
                        activeTab = 1
                    },
                )
            }
        }

        // Inline success / error feedback banners
        state.checkpointNotice?.let { notice ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.BgGreen,
                border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.35f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("git_notice_banner"),
            ) {
                Text(
                    text = notice,
                    fontSize = 11.5.sp,
                    color = Everforest.Green,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }

        state.gitActionError?.let { errText ->
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.BgRed,
                border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("git_error_banner"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = errText,
                        fontSize = 11.5.sp,
                        color = Everforest.SoftRed,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "关闭提示",
                        tint = Everforest.SoftRed,
                        modifier = Modifier
                            .size(15.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .clickable(onClick = onDismissGitError),
                    )
                }
            }
        }

        if (activeTab == 0) {
            if (openedDiff != null) {
                // Detailed Structured Diff Viewer Header
                val absFileTarget = remember(currentDiffPath, state.openedDiffFilePath) {
                    val rel = state.openedDiffFilePath?.trim().orEmpty()
                    if (rel.isNotEmpty() && currentDiffPath.isNotBlank()) {
                        "${currentDiffPath.trimEnd('/')}/${rel.trimStart('/')}"
                    } else {
                        currentDiffPath
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { onCloseDiff() }
                            .padding(vertical = 4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回列表",
                            tint = Everforest.Green,
                            modifier = Modifier.size(17.dp),
                        )
                        Text(
                            text = state.openedDiffTitle ?: "返回变更列表",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.BoldFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (!readOnlyGit && absFileTarget.isNotBlank()) {
                            ExternalAppOpenerButton(
                                targetPath = absFileTarget,
                                isLocalHost = isLocalHubHost(state),
                                compact = true,
                                testTag = "diff_btn_open_external_app",
                            )
                        }
                        TextButton(
                            onClick = {
                                if (copyTextToClipboard(openedDiff)) {
                                    diffCopyCount++
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = if (copiedDiff) "已复制" else "复制差异",
                                fontSize = 11.5.sp,
                                color = if (copiedDiff) Everforest.Green else Everforest.Grey2,
                            )
                        }
                    }
                }

                StructuredDiffViewer(
                    rawDiff = openedDiff,
                    fallbackFilePath = state.openedDiffFilePath,
                    truncated = state.openedDiffTruncated,
                    reviewComments = state.diffReviewComments,
                    hasActiveSession = state.activeSessionId != null,
                    busy = busy,
                    onAddComment = onAddReviewComment,
                    onUpdateComment = onUpdateReviewComment,
                    onRemoveComment = onRemoveReviewComment,
                    onClearComments = onClearReviewComments,
                    onSendReviewComments = onSendReviewComments,
                    onFillReviewComments = onFillReviewComments,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                )
            } else {
                // Current-branch GitHub PR quick jump banner
                val linkedBranchPr = state.githubPr.currentBranchPr
                if (linkedBranchPr != null && onOpenPullRequests != null && !isNonGitRepo) {
                    val prColor = when {
                        linkedBranchPr.checks.failed > 0 || linkedBranchPr.mergeable == GitHubMergeableState.CONFLICTING -> Everforest.Red
                        linkedBranchPr.checks.pending > 0 -> Everforest.BoldGold
                        linkedBranchPr.checks.total > 0 && linkedBranchPr.checks.passed == linkedBranchPr.checks.total -> Everforest.Green
                        else -> Everforest.Aqua
                    }
                    Surface(
                        shape = RoundedCornerShape(9.dp),
                        color = prColor.copy(alpha = 0.1f),
                        border = BorderStroke(1.dp, prColor.copy(alpha = 0.4f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(9.dp))
                            .clickable(onClick = onOpenPullRequests)
                            .testTag("diff_current_pr_banner"),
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
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.MergeType,
                                    contentDescription = null,
                                    tint = prColor,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = "PR #${linkedBranchPr.number} · ${linkedBranchPr.checks.shortBadgeLabel()}",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Everforest.Fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "查看评审与检查 →",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = prColor,
                            )
                        }
                    }
                }

                // Worktree Merge Banner (shown ONLY for active sessions using an isolated branch worktree)
                if (activeWorktree != null && !isNonGitRepo) {
                    WorktreeMergeBanner(
                        worktree = activeWorktree,
                        busy = busy,
                        confirming = confirmingWorktreeMerge,
                        selectedMode = worktreeMergeMode,
                        onSelectMode = { worktreeMergeMode = it },
                        onAskConfirm = { confirmingWorktreeMerge = true },
                        onCancelConfirm = { confirmingWorktreeMerge = false },
                        onConfirmMerge = {
                            confirmingWorktreeMerge = false
                            onApplyWorktree(worktreeMergeMode)
                        },
                    )
                }

                // Changed Files List + Git Workflow Controls
                if (isNonGitRepo) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "当前目录不是 Git 仓库，无法查看代码变更或版本快照",
                            fontSize = 12.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                } else {
                    val files = gitStatus?.files.orEmpty()
                    val stagedFiles = remember(files) { files.filter { it.staged == true } }
                    val unstagedFiles = remember(files) { files.filter { it.unstaged != false || it.staged != true } }
                    val hasPublishableState = !readOnlyGit && gitStatus != null && gitStatus.isGitRepo && (
                        files.isNotEmpty() ||
                            gitStatus.hasUpstream == false ||
                            (gitStatus.ahead ?: 0) > 0 ||
                            state.lastCreatedPrUrl != null
                        )

                    if (files.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircleOutline,
                                    contentDescription = null,
                                    tint = Everforest.Green,
                                    modifier = Modifier.size(28.dp),
                                )
                                Text(
                                    text = if (state.gitLoading) "正在扫描工作区变更…" else "当前工作区很干净，没有未提交的代码改动",
                                    fontSize = 12.5.sp,
                                    color = Everforest.CommentGrey,
                                )
                            }
                        }
                    } else {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Everforest.Bg2,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { onOpenFileDiff(null, null, "全部未提交改动 (${files.size} 个文件)") },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.CompareArrows,
                                        contentDescription = null,
                                        tint = Everforest.Green,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = "查看全部改动 (${files.size} 个文件)",
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Everforest.Fg,
                                    )
                                }
                                Text(
                                    text = "+${gitStatus?.totalAdditions ?: 0} / -${gitStatus?.totalDeletions ?: 0}",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Everforest.Grey2,
                                )
                            }
                        }

                        LazyColumn(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (stagedFiles.isNotEmpty()) {
                                item(key = "section_staged_header") {
                                    GitFileGroupHeader(
                                        title = "已暂存 (${stagedFiles.size})",
                                        actionLabel = if (readOnlyGit) null else "全部取消暂存",
                                        actionTestTag = "btn_unstage_all",
                                        enabled = !busy,
                                        onAction = { onUnstageFiles(null, true) },
                                    )
                                }
                                items(stagedFiles, key = { "staged:${it.path}" }) { f ->
                                    ChangedFileRow(
                                        file = f,
                                        isStagedSection = true,
                                        readOnly = readOnlyGit,
                                        busy = busy,
                                        isConfirmingDiscard = false,
                                        onClick = { onOpenFileDiff(f.path, null, f.path) },
                                        onStage = {},
                                        onUnstage = { onUnstageFiles(f.path, false) },
                                        onAskDiscard = {},
                                        onCancelDiscard = {},
                                        onConfirmDiscard = {},
                                    )
                                }
                            }

                            if (unstagedFiles.isNotEmpty()) {
                                item(key = "section_unstaged_header") {
                                    GitFileGroupHeader(
                                        title = "未暂存 (${unstagedFiles.size})",
                                        actionLabel = if (readOnlyGit) null else "全部暂存",
                                        actionTestTag = "btn_stage_all",
                                        enabled = !busy,
                                        onAction = { onStageFiles(null, true) },
                                    )
                                }
                                items(unstagedFiles, key = { "unstaged:${it.path}" }) { f ->
                                    ChangedFileRow(
                                        file = f,
                                        isStagedSection = false,
                                        readOnly = readOnlyGit,
                                        busy = busy,
                                        isConfirmingDiscard = !readOnlyGit && confirmingDiscardPath == f.path,
                                        onClick = { onOpenFileDiff(f.path, null, f.path) },
                                        onStage = { onStageFiles(f.path, false) },
                                        onUnstage = {},
                                        onAskDiscard = { confirmingDiscardPath = f.path },
                                        onCancelDiscard = { confirmingDiscardPath = null },
                                        onConfirmDiscard = {
                                            confirmingDiscardPath = null
                                            onDiscardFile(f.path)
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Sticky review bar remains reachable from file list if user annotated multiple files
                    if (state.diffReviewComments.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Everforest.Bg2,
                            border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "已批注 ${state.diffReviewComments.size} 条",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Everforest.BoldGold,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    TextButton(
                                        onClick = onFillReviewComments,
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) {
                                        Text("填入输入框", fontSize = 11.5.sp, color = Everforest.Fg)
                                    }
                                    Button(
                                        onClick = onSendReviewComments,
                                        enabled = !busy,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = Everforest.Green,
                                            contentColor = Everforest.BgDim,
                                        ),
                                        shape = RoundedCornerShape(8.dp),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.Send,
                                            contentDescription = null,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            text = if (state.activeSessionId != null) "发送评审意见" else "填入评审意见",
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Commit / Push / Create PR Section
                    if (hasPublishableState) {
                        GitCommitAndPublishCard(
                            gitStatus = gitStatus,
                            stagedCount = stagedFiles.size,
                            totalFileCount = files.size,
                            busy = busy,
                            commitMessage = commitMessage,
                            onCommitMessageChange = { commitMessage = it },
                            onCommit = {
                                val stageAll = stagedFiles.isEmpty()
                                onCommitChanges(commitMessage, stageAll) {
                                    commitMessage = ""
                                }
                            },
                            onPush = {
                                onPushBranch(gitStatus.hasUpstream == false)
                            },
                            showPrForm = showPrForm,
                            onTogglePrForm = {
                                showPrForm = !showPrForm
                                if (showPrForm && prTitle.isBlank()) {
                                    prTitle = commitMessage.lineSequence().firstOrNull()?.trim().orEmpty()
                                        .ifBlank { gitStatus.branch?.removePrefix("lework/").orEmpty() }
                                }
                            },
                            prTitle = prTitle,
                            onPrTitleChange = { prTitle = it },
                            prBody = prBody,
                            onPrBodyChange = { prBody = it },
                            prDraft = prDraft,
                            onPrDraftChange = { prDraft = it },
                            onSubmitPr = {
                                onCreatePullRequest(prTitle, prBody, null, prDraft) {
                                    showPrForm = false
                                    prTitle = ""
                                    prBody = ""
                                    prDraft = false
                                }
                            },
                            lastCreatedPrUrl = state.lastCreatedPrUrl,
                            copiedPrUrl = copiedPrUrl,
                            onCopyPrUrl = { url ->
                                if (copyTextToClipboard(url)) {
                                    prCopyCount++
                                }
                            },
                        )
                    }
                }
            }
        } else {
            // Checkpoints / Snapshot Rollback Tab
            val canOperateSession = state.activeSessionId != null
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (canOperateSession) {
                        "每次发消息前会自动保存快照，回退前也会自动备份"
                    } else {
                        "发起或选择一个会话后，即可保存与回退版本快照"
                    },
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    modifier = Modifier.weight(1f),
                )
                if (canOperateSession) {
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { onCreateCheckpoint(null) },
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Green,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("btn_create_checkpoint"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text("保存快照", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (state.checkpoints.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (canOperateSession) {
                            "暂无快照，点击上方「保存快照」即可记录当前版本"
                        } else {
                            "当前为新会话草稿，发送第一条消息后将自动记录快照"
                        },
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            } else {
                val nowMs = remember(state.checkpoints) { epochMillis() }
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.checkpoints, key = { it.id }) { ckpt ->
                        CheckpointRowCard(
                            checkpoint = ckpt,
                            nowMs = nowMs,
                            isConfirming = confirmingRestoreId == ckpt.id,
                            onDiff = {
                                onOpenFileDiff(null, ckpt.commitSha, "对比快照 · ${ckpt.label}")
                            },
                            onAskRestore = { confirmingRestoreId = ckpt.id },
                            onCancelRestore = { confirmingRestoreId = null },
                            onConfirmRestore = {
                                confirmingRestoreId = null
                                onRestoreCheckpoint(ckpt)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GitFileGroupHeader(
    title: String,
    actionLabel: String?,
    actionTestTag: String,
    enabled: Boolean,
    onAction: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 2.dp, start = 2.dp, end = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.Grey2,
        )
        if (!actionLabel.isNullOrBlank()) {
            Text(
                text = actionLabel,
                fontSize = 11.sp,
                color = if (enabled) Everforest.Aqua else Everforest.Grey0,
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .clickable(enabled = enabled, onClick = onAction)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
                    .testTag(actionTestTag),
            )
        }
    }
}

@Composable
private fun WorktreeMergeBanner(
    worktree: SessionWorktreeInfo,
    busy: Boolean,
    confirming: Boolean,
    selectedMode: GitApplyWorktreeMode,
    onSelectMode: (GitApplyWorktreeMode) -> Unit,
    onAskConfirm: () -> Unit,
    onCancelConfirm: () -> Unit,
    onConfirmMerge: () -> Unit,
) {
    val shortBranch = worktree.branch.removePrefix("lework/")
    val baseBranch = worktree.baseBranch?.ifBlank { null } ?: "main"

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgGreen.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("worktree_merge_banner"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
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
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MergeType,
                        contentDescription = null,
                        tint = Everforest.Aqua,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        text = "独立分支 $shortBranch → $baseBranch",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.BoldFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!confirming) {
                    Button(
                        onClick = onAskConfirm,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Aqua,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("btn_worktree_merge_open"),
                    ) {
                        Text("合并回主分支", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (confirming) {
                Text(
                    text = "确认将独立分支「${worktree.branch}」的已提交改动合并回「$baseBranch」？若遇到冲突将自动中止合并，不会破坏主仓库。",
                    fontSize = 11.sp,
                    color = Everforest.Fg,
                    lineHeight = 16.sp,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SidebarFilterPill(
                            label = "普通合并",
                            selected = selectedMode == GitApplyWorktreeMode.MERGE,
                            onClick = { onSelectMode(GitApplyWorktreeMode.MERGE) },
                        )
                        SidebarFilterPill(
                            label = "压缩合并",
                            selected = selectedMode == GitApplyWorktreeMode.SQUASH,
                            onClick = { onSelectMode(GitApplyWorktreeMode.SQUASH) },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = onCancelConfirm) {
                            Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                        }
                        Button(
                            onClick = onConfirmMerge,
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Everforest.Aqua,
                                contentColor = Everforest.BgDim,
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("btn_worktree_merge_confirm"),
                        ) {
                            Text("确认合并", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GitCommitAndPublishCard(
    gitStatus: GitStatusResult,
    stagedCount: Int,
    totalFileCount: Int,
    busy: Boolean,
    commitMessage: String,
    onCommitMessageChange: (String) -> Unit,
    onCommit: () -> Unit,
    onPush: () -> Unit,
    showPrForm: Boolean,
    onTogglePrForm: () -> Unit,
    prTitle: String,
    onPrTitleChange: (String) -> Unit,
    prBody: String,
    onPrBodyChange: (String) -> Unit,
    prDraft: Boolean,
    onPrDraftChange: (Boolean) -> Unit,
    onSubmitPr: () -> Unit,
    lastCreatedPrUrl: String?,
    copiedPrUrl: Boolean,
    onCopyPrUrl: (String) -> Unit,
) {
    val canPush = gitStatus.hasUpstream == false || (gitStatus.ahead ?: 0) > 0
    val canCreatePr = gitStatus.ghAvailable == true

    Surface(
        shape = RoundedCornerShape(11.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, Everforest.Bg2),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("git_commit_publish_card"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (totalFileCount > 0) {
                OutlinedTextField(
                    value = commitMessage,
                    onValueChange = onCommitMessageChange,
                    placeholder = {
                        Text(
                            text = "输入提交说明，例如：feat: 完善代码评审体验",
                            fontSize = 11.5.sp,
                            color = Everforest.CommentGrey,
                        )
                    },
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Everforest.Green,
                        unfocusedBorderColor = Everforest.Bg3,
                        cursorColor = Everforest.Green,
                        focusedContainerColor = Everforest.Bg0,
                        unfocusedContainerColor = Everforest.Bg0,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_commit_message"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (totalFileCount > 0) {
                    val commitLabel = if (stagedCount > 0) {
                        "提交已暂存 ($stagedCount)"
                    } else {
                        "提交全部 ($totalFileCount)"
                    }
                    Button(
                        onClick = onCommit,
                        enabled = commitMessage.isNotBlank() && !busy,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Green,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 6.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_git_commit"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Check,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(commitLabel, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                if (canPush) {
                    val pushLabel = if (gitStatus.hasUpstream == false) {
                        "推送分支"
                    } else {
                        "推送分支 (↑${gitStatus.ahead ?: 0})"
                    }
                    OutlinedButton(
                        onClick = onPush,
                        enabled = !busy,
                        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("btn_git_push"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudUpload,
                            contentDescription = null,
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(pushLabel, fontSize = 11.5.sp, color = Everforest.Aqua)
                    }
                }

                if (canCreatePr) {
                    OutlinedButton(
                        onClick = onTogglePrForm,
                        enabled = !busy,
                        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("btn_git_open_pr_form"),
                    ) {
                        Text(
                            text = if (showPrForm) "收起 PR" else "创建 PR",
                            fontSize = 11.5.sp,
                            color = Everforest.BoldGold,
                        )
                    }
                }
            }

            if (canCreatePr && showPrForm) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("git_pr_form"),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    HorizontalDivider(color = Everforest.Bg2)
                    OutlinedTextField(
                        value = prTitle,
                        onValueChange = onPrTitleChange,
                        placeholder = {
                            Text("PR 标题", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                        },
                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Everforest.BoldGold,
                            unfocusedBorderColor = Everforest.Bg3,
                            cursorColor = Everforest.BoldGold,
                            focusedContainerColor = Everforest.Bg0,
                            unfocusedContainerColor = Everforest.Bg0,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_pr_title"),
                    )
                    OutlinedTextField(
                        value = prBody,
                        onValueChange = onPrBodyChange,
                        placeholder = {
                            Text("PR 说明（可选）", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                        },
                        textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                        minLines = 2,
                        maxLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Everforest.BoldGold,
                            unfocusedBorderColor = Everforest.Bg3,
                            cursorColor = Everforest.BoldGold,
                            focusedContainerColor = Everforest.Bg0,
                            unfocusedContainerColor = Everforest.Bg0,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("input_pr_body"),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onPrDraftChange(!prDraft) }
                                .padding(end = 6.dp),
                        ) {
                            Checkbox(
                                checked = prDraft,
                                onCheckedChange = onPrDraftChange,
                                colors = CheckboxDefaults.colors(
                                    checkedColor = Everforest.BoldGold,
                                    checkmarkColor = Everforest.BgDim,
                                ),
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("草稿 PR", fontSize = 11.5.sp, color = Everforest.Grey2)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = onTogglePrForm) {
                                Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                            }
                            Button(
                                onClick = onSubmitPr,
                                enabled = prTitle.isNotBlank() && !busy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Everforest.BoldGold,
                                    contentColor = Everforest.BgDim,
                                ),
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                modifier = Modifier.testTag("btn_git_submit_pr"),
                            ) {
                                Text("创建 PR", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            lastCreatedPrUrl?.let { prUrl ->
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.BgBlue.copy(alpha = 0.55f),
                    border = BorderStroke(1.dp, Everforest.Blue.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("git_created_pr_banner"),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 9.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(5.dp))
                                .clickable { openExternalUrl(prUrl) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = "打开 PR 链接",
                                tint = Everforest.Blue,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = prUrl,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.Blue,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = if (copiedPrUrl) "已复制" else "复制",
                            fontSize = 11.sp,
                            color = if (copiedPrUrl) Everforest.Green else Everforest.Grey2,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable { onCopyPrUrl(prUrl) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChangedFileRow(
    file: GitChangedFileEntry,
    isStagedSection: Boolean,
    readOnly: Boolean = false,
    busy: Boolean,
    isConfirmingDiscard: Boolean,
    onClick: () -> Unit,
    onStage: () -> Unit,
    onUnstage: () -> Unit,
    onAskDiscard: () -> Unit,
    onCancelDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
) {
    val (badgeText, badgeColor) = when (file.status) {
        "added" -> "新增" to Everforest.SoftSage
        "untracked" -> "新建" to Everforest.SoftSage
        "deleted" -> "删除" to Everforest.SoftRed
        "renamed" -> "重命名" to Everforest.Aqua
        else -> "修改" to Everforest.BoldGold
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.BgDim,
        border = BorderStroke(
            width = 1.dp,
            color = if (isConfirmingDiscard) Everforest.SoftRed.copy(alpha = 0.65f) else Everforest.Bg2,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onClick)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Surface(
                        shape = RoundedCornerShape(5.dp),
                        color = badgeColor.copy(alpha = 0.16f),
                    ) {
                        Text(
                            text = badgeText,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium,
                            color = badgeColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    Text(
                        text = file.path,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (file.additions > 0) {
                        Text(
                            text = "+${file.additions}",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.SoftSage,
                        )
                    }
                    if (file.deletions > 0) {
                        Text(
                            text = "-${file.deletions}",
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.SoftRed,
                        )
                    }

                    if (!readOnly) {
                        if (isStagedSection) {
                            SmallFileActionChip(
                                icon = Icons.Rounded.Remove,
                                contentDescription = "取消暂存 ${file.path}",
                                tint = Everforest.Grey2,
                                enabled = !busy,
                                testTag = "btn_unstage_${file.path}",
                                onClick = onUnstage,
                            )
                        } else {
                            SmallFileActionChip(
                                icon = Icons.Rounded.Add,
                                contentDescription = "暂存 ${file.path}",
                                tint = Everforest.Green,
                                enabled = !busy,
                                testTag = "btn_stage_${file.path}",
                                onClick = onStage,
                            )
                            SmallFileActionChip(
                                icon = Icons.AutoMirrored.Rounded.Undo,
                                contentDescription = "放弃 ${file.path} 的修改",
                                tint = Everforest.SoftRed,
                                enabled = !busy,
                                testTag = "btn_discard_${file.path}",
                                onClick = onAskDiscard,
                            )
                        }
                    }

                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = Everforest.Grey0,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }

            if (isConfirmingDiscard) {
                HorizontalDivider(color = Everforest.SoftRed.copy(alpha = 0.25f))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val warnText = if (file.status == "untracked") {
                        "确认永久删除未跟踪文件「${file.path}」？此操作不可撤销。"
                    } else {
                        "确认放弃「${file.path}」的所有未提交改动？未保存的修改将不可撤销地丢失。"
                    }
                    Text(
                        text = warnText,
                        fontSize = 11.sp,
                        color = Everforest.SoftRed,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = onCancelDiscard,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("btn_cancel_discard_${file.path}"),
                        ) {
                            Text("取消", fontSize = 11.sp, color = Everforest.CommentGrey)
                        }
                        Button(
                            onClick = onConfirmDiscard,
                            enabled = !busy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Everforest.Red,
                                contentColor = Everforest.BgDim,
                            ),
                            shape = RoundedCornerShape(7.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("btn_confirm_discard_${file.path}"),
                        ) {
                            Text("确认放弃", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallFileActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (enabled) tint else Everforest.Grey0.copy(alpha = 0.5f),
            modifier = Modifier.size(15.dp),
        )
    }
}

@Composable
private fun CheckpointRowCard(
    checkpoint: CheckpointInfo,
    nowMs: Long,
    isConfirming: Boolean,
    onDiff: () -> Unit,
    onAskRestore: () -> Unit,
    onCancelRestore: () -> Unit,
    onConfirmRestore: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Everforest.BgDim,
        border = BorderStroke(1.dp, if (isConfirming) Everforest.BoldGold.copy(alpha = 0.55f) else Everforest.Bg2),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = checkpoint.label,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${checkpoint.commitSha.take(8)} · ${formatRelativeAgo(checkpoint.createdAt, nowMs)}",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.CommentGrey,
                    )
                }

                if (!isConfirming) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onDiff) {
                            Text("对比改动", fontSize = 11.5.sp, color = Everforest.Grey2)
                        }
                        TextButton(onClick = onAskRestore) {
                            Text("回退到此快照", fontSize = 11.5.sp, color = Everforest.BoldGold)
                        }
                    }
                }
            }

            if (isConfirming) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "确认将工作区已跟踪文件回退到此快照？（回退前会自动备份）",
                        fontSize = 11.sp,
                        color = Everforest.BoldGold,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onCancelRestore) {
                            Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                        }
                        Button(
                            onClick = onConfirmRestore,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Everforest.BoldGold,
                                contentColor = Everforest.BgDim,
                            ),
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("确认回退", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

private fun formatRelativeAgo(ts: Long, nowMs: Long): String {
    val diffSec = ((nowMs - ts) / 1_000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "刚刚"
        diffSec < 3_600L -> "${diffSec / 60L} 分钟前"
        diffSec < 86_400L -> "${diffSec / 3_600L} 小时前"
        else -> "${diffSec / 86_400L} 天前"
    }
}
