package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.platform.ExternalAppOption
import dev.lework.platform.canOpenPathInExternalApp
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.detectInstalledExternalApps
import dev.lework.platform.isDesktopPlatform
import dev.lework.platform.openPathInExternalApp
import dev.lework.protocol.GitHubDiffSide
import dev.lework.protocol.GitHubReviewThread
import dev.lework.store.ConsoleUiState
import dev.lework.store.DiffReviewComment
import dev.lework.store.DiffReviewSide
import dev.lework.ui.desktop.DesktopControlSize
import dev.lework.ui.desktop.LeworkContextMenuEntry
import dev.lework.ui.desktop.LeworkDesktopContextMenuHost
import dev.lework.ui.desktop.LeworkIconActionButton
import dev.lework.ui.desktop.LeworkTooltip
import dev.lework.ui.desktop.LocalCopyFeedbackController

// ---------------------------------------------------------------------------
// Structured Unified Diff Data Model & Parser
// ---------------------------------------------------------------------------

enum class DiffLineKind {
    CONTEXT,
    ADDED,
    DELETED,
    META,
}

data class DiffLine(
    val kind: DiffLineKind,
    val content: String,
    val oldLineNumber: Int?,
    val newLineNumber: Int?,
)

data class DiffHunk(
    val header: String,
    val oldStart: Int,
    val newStart: Int,
    val lines: List<DiffLine>,
)

data class DiffFileSection(
    val filePath: String,
    val oldPath: String? = null,
    val isNewFile: Boolean = false,
    val isDeletedFile: Boolean = false,
    val isBinary: Boolean = false,
    val additions: Int = 0,
    val deletions: Int = 0,
    val hunks: List<DiffHunk> = emptyList(),
)

data class SideBySideDiffRow(
    val left: DiffLine?,
    val right: DiffLine?,
)

enum class DiffViewMode {
    UNIFIED,
    SIDE_BY_SIDE,
}

private val HUNK_HEADER_REGEX = Regex("""^@@\s+-(\d+)(?:,(\d+))?\s+\+(\d+)(?:,(\d+))?\s+@@(.*)$""")
private val DIFF_GIT_HEADER_REGEX = Regex("""^diff --git\s+(?:"a/(.+?)"|a/(\S+))\s+(?:"b/(.+?)"|b/(.+))$""")

private fun cleanDiffPath(raw: String): String {
    val trimmed = raw.trim().substringBefore('\t').trim()
    val unquoted = if (trimmed.startsWith("\"") && trimmed.endsWith("\"") && trimmed.length >= 2) {
        trimmed.substring(1, trimmed.length - 1)
    } else {
        trimmed
    }
    return unquoted
        .removePrefix("a/")
        .removePrefix("b/")
}

private class MutableFileSectionBuilder(
    var filePath: String,
    var oldPath: String? = null,
    var isNewFile: Boolean = false,
    var isDeletedFile: Boolean = false,
    var isBinary: Boolean = false,
) {
    var additions: Int = 0
    var deletions: Int = 0
    val hunks: MutableList<DiffHunk> = mutableListOf()

    fun build(): DiffFileSection = DiffFileSection(
        filePath = filePath.ifBlank { "diff" },
        oldPath = oldPath,
        isNewFile = isNewFile,
        isDeletedFile = isDeletedFile,
        isBinary = isBinary,
        additions = additions,
        deletions = deletions,
        hunks = hunks.toList(),
    )
}

fun parseUnifiedDiff(
    rawDiff: String,
    fallbackFilePath: String? = null,
): List<DiffFileSection> {
    if (rawDiff.isBlank()) return emptyList()
    val normalized = rawDiff.replace("\r\n", "\n")
    val rawLines = normalized.split('\n')

    val sections = mutableListOf<DiffFileSection>()
    var currentFile: MutableFileSectionBuilder? = null
    var currentHunkHeader: String? = null
    var currentHunkOldStart = 1
    var currentHunkNewStart = 1
    var currentHunkLines = mutableListOf<DiffLine>()
    var oldLine = 1
    var newLine = 1

    fun flushHunk() {
        val header = currentHunkHeader ?: return
        val file = currentFile ?: MutableFileSectionBuilder(fallbackFilePath.orEmpty()).also { currentFile = it }
        file.hunks.add(
            DiffHunk(
                header = header,
                oldStart = currentHunkOldStart,
                newStart = currentHunkNewStart,
                lines = currentHunkLines.toList(),
            ),
        )
        currentHunkHeader = null
        currentHunkLines = mutableListOf()
    }

    fun flushFile() {
        flushHunk()
        currentFile?.let { sections.add(it.build()) }
        currentFile = null
    }

    fun ensureFile(): MutableFileSectionBuilder =
        currentFile ?: MutableFileSectionBuilder(fallbackFilePath.orEmpty()).also { currentFile = it }

    for (lineIdx in rawLines.indices) {
        val line = rawLines[lineIdx]
        // Drop single trailing empty split element after final newline when not inside a hunk
        if (lineIdx == rawLines.lastIndex && line.isEmpty() && currentHunkHeader == null) {
            continue
        }

        if (line.startsWith("diff --git ")) {
            flushFile()
            val match = DIFF_GIT_HEADER_REGEX.find(line)
            val oldP = match?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
            val newP = match?.let { it.groupValues[3].ifEmpty { it.groupValues[4] } }
            currentFile = MutableFileSectionBuilder(
                filePath = newP ?: oldP ?: fallbackFilePath.orEmpty(),
                oldPath = oldP?.takeIf { it != newP },
            )
            continue
        }

        if (currentHunkHeader == null) {
            when {
                line.startsWith("new file mode") -> {
                    ensureFile().isNewFile = true
                    continue
                }
                line.startsWith("deleted file mode") -> {
                    ensureFile().isDeletedFile = true
                    continue
                }
                line.startsWith("rename from ") -> {
                    ensureFile().oldPath = cleanDiffPath(line.removePrefix("rename from "))
                    continue
                }
                line.startsWith("rename to ") -> {
                    ensureFile().filePath = cleanDiffPath(line.removePrefix("rename to "))
                    continue
                }
                line.startsWith("Binary files ") || line == "GIT binary patch" -> {
                    ensureFile().isBinary = true
                    continue
                }
                line.startsWith("--- ") -> {
                    val pathPart = line.removePrefix("--- ").trim()
                    val file = ensureFile()
                    if (pathPart == "/dev/null") {
                        file.isNewFile = true
                    } else {
                        val cleaned = cleanDiffPath(pathPart)
                        if (file.filePath.isBlank()) file.filePath = cleaned
                        if (file.oldPath == null && cleaned != file.filePath) file.oldPath = cleaned
                    }
                    continue
                }
                line.startsWith("+++ ") -> {
                    val pathPart = line.removePrefix("+++ ").trim()
                    val file = ensureFile()
                    if (pathPart == "/dev/null") {
                        file.isDeletedFile = true
                    } else {
                        val cleaned = cleanDiffPath(pathPart)
                        if (cleaned.isNotBlank()) file.filePath = cleaned
                    }
                    continue
                }
            }
        }

        val hunkMatch = HUNK_HEADER_REGEX.find(line)
        if (hunkMatch != null) {
            flushHunk()
            ensureFile()
            currentHunkHeader = line
            currentHunkOldStart = hunkMatch.groupValues[1].toIntOrNull() ?: 1
            currentHunkNewStart = hunkMatch.groupValues[3].toIntOrNull() ?: 1
            oldLine = currentHunkOldStart
            newLine = currentHunkNewStart
            continue
        }

        if (currentHunkHeader != null) {
            // Skip trailing split artifact at EOF
            if (lineIdx == rawLines.lastIndex && line.isEmpty()) continue
            val file = ensureFile()
            when {
                line.startsWith("+") -> {
                    file.additions++
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.ADDED,
                            content = line.drop(1),
                            oldLineNumber = null,
                            newLineNumber = newLine++,
                        ),
                    )
                }
                line.startsWith("-") -> {
                    file.deletions++
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.DELETED,
                            content = line.drop(1),
                            oldLineNumber = oldLine++,
                            newLineNumber = null,
                        ),
                    )
                }
                line.startsWith(" ") -> {
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.CONTEXT,
                            content = line.drop(1),
                            oldLineNumber = oldLine++,
                            newLineNumber = newLine++,
                        ),
                    )
                }
                line.startsWith("\\") -> {
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.META,
                            content = line,
                            oldLineNumber = null,
                            newLineNumber = null,
                        ),
                    )
                }
                line.isEmpty() -> {
                    // Empty context line inside a hunk (some patch producers strip trailing space)
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.CONTEXT,
                            content = "",
                            oldLineNumber = oldLine++,
                            newLineNumber = newLine++,
                        ),
                    )
                }
                else -> {
                    currentHunkLines.add(
                        DiffLine(
                            kind = DiffLineKind.META,
                            content = line,
                            oldLineNumber = null,
                            newLineNumber = null,
                        ),
                    )
                }
            }
        }
    }

    flushFile()
    return sections
}

fun buildSideBySideRows(hunk: DiffHunk): List<SideBySideDiffRow> {
    val rows = mutableListOf<SideBySideDiffRow>()
    val lines = hunk.lines
    var idx = 0
    while (idx < lines.size) {
        val current = lines[idx]
        when (current.kind) {
            DiffLineKind.CONTEXT -> {
                rows.add(SideBySideDiffRow(left = current, right = current))
                idx++
            }
            DiffLineKind.META -> {
                rows.add(SideBySideDiffRow(left = current, right = null))
                idx++
            }
            DiffLineKind.DELETED, DiffLineKind.ADDED -> {
                val deleted = mutableListOf<DiffLine>()
                val added = mutableListOf<DiffLine>()
                while (idx < lines.size && lines[idx].kind == DiffLineKind.DELETED) {
                    deleted.add(lines[idx])
                    idx++
                }
                while (idx < lines.size && lines[idx].kind == DiffLineKind.ADDED) {
                    added.add(lines[idx])
                    idx++
                }
                val pairCount = maxOf(deleted.size, added.size)
                for (i in 0 until pairCount) {
                    rows.add(
                        SideBySideDiffRow(
                            left = deleted.getOrNull(i),
                            right = added.getOrNull(i),
                        ),
                    )
                }
            }
        }
    }
    return rows
}

// ---------------------------------------------------------------------------
// Desktop External App Opener ("在外部打开")
// ---------------------------------------------------------------------------

internal fun isLocalHubHost(state: ConsoleUiState): Boolean = state.isLocalHubHost

@Composable
internal fun ExternalAppOpenerButton(
    targetPath: String,
    isLocalHost: Boolean = true,
    lineNumber: Int? = null,
    compact: Boolean = false,
    testTag: String = "btn_open_external_app",
) {
    if (!isDesktopPlatform() || !isLocalHost || targetPath.isBlank()) return
    val pathAvailable = remember(targetPath) { canOpenPathInExternalApp(targetPath) }
    if (!pathAvailable) return
    val apps = remember { detectInstalledExternalApps() }
    if (apps.isEmpty()) return

    var expanded by remember { mutableStateOf(false) }

    Box {
        if (compact) {
            LeworkTooltip(
                label = "在外部应用中打开",
                subtitle = targetPath,
            ) {
                Surface(
                    shape = RoundedCornerShape(7.dp),
                    color = Everforest.Bg2,
                    border = BorderStroke(0.8.dp, Everforest.Bg3),
                    modifier = Modifier
                        .testTag(testTag)
                        .clip(RoundedCornerShape(7.dp))
                        .clickable { expanded = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = "在外部打开",
                            tint = Everforest.Aqua,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = "在外部打开",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Fg,
                        )
                    }
                }
            }
        } else {
            LeworkIconActionButton(
                icon = Icons.AutoMirrored.Rounded.OpenInNew,
                tooltip = "在外部应用中打开",
                subtitle = targetPath,
                active = expanded,
                activeTint = Everforest.Aqua,
                size = DesktopControlSize,
                iconSize = 16.5.dp,
                testTag = testTag,
                onClick = { expanded = true },
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = Everforest.Bg1,
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            for (app in apps) {
                DropdownMenuItem(
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = externalAppIcon(app),
                                contentDescription = null,
                                tint = Everforest.Aqua,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = app.name,
                                fontSize = 12.5.sp,
                                color = Everforest.Fg,
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        openPathInExternalApp(
                            path = targetPath,
                            appId = app.id,
                            lineNumber = lineNumber,
                        )
                    },
                    modifier = Modifier.testTag("external_app_option_${app.id}"),
                )
            }
        }
    }
}

private fun externalAppIcon(app: ExternalAppOption) = when (app.id) {
    "cursor", "vscode", "goland", "xcode" -> Icons.Rounded.Code
    "rex", "iterm", "terminal" -> Icons.Rounded.Terminal
    else -> Icons.Rounded.FolderOpen
}

// ---------------------------------------------------------------------------
// High-Contrast Everforest Dark Diff Viewer & Inline Review Comments
// ---------------------------------------------------------------------------

private val DiffAddedRowBg: Color
    get() = if (Everforest.isLight) Color(0xFFECFDF5) else Color(0xFF2B3E33)
private val DiffAddedGutterBg: Color
    get() = if (Everforest.isLight) Color(0xFFD1FAE5) else Color(0xFF344D3E)
private val DiffDeletedRowBg: Color
    get() = if (Everforest.isLight) Color(0xFFFEF2F2) else Color(0xFF442E33)
private val DiffDeletedGutterBg: Color
    get() = if (Everforest.isLight) Color(0xFFFEE2E2) else Color(0xFF54373E)
private val DiffHunkHeaderBg: Color
    get() = if (Everforest.isLight) Everforest.BgBlue else Color(0xFF2D3E48)
private val DiffCommentCardBg: Color
    get() = if (Everforest.isLight) Everforest.Bg1 else Color(0xFF2B343A)
private val DiffSideBySideMinWidth = 560.dp

private data class DiffCommentAnchor(
    val filePath: String,
    val lineNumber: Int,
    val side: DiffReviewSide,
    val codeSnippet: String,
)

@Composable
internal fun StructuredDiffViewer(
    rawDiff: String,
    fallbackFilePath: String?,
    truncated: Boolean,
    reviewComments: List<DiffReviewComment>,
    hasActiveSession: Boolean,
    busy: Boolean,
    onAddComment: (filePath: String, lineNumber: Int, side: DiffReviewSide, codeSnippet: String, comment: String) -> Unit,
    onUpdateComment: (commentId: String, comment: String) -> Unit,
    onRemoveComment: (commentId: String) -> Unit,
    onClearComments: () -> Unit,
    onSendReviewComments: () -> Unit,
    onFillReviewComments: () -> Unit,
    modifier: Modifier = Modifier,
    githubReviewThreads: List<GitHubReviewThread> = emptyList(),
    onSendThreadToAgent: ((GitHubReviewThread) -> Unit)? = null,
    onToggleThreadResolved: ((threadId: String, resolved: Boolean) -> Unit)? = null,
    onSubmitCommentsToGitHub: (() -> Unit)? = null,
    truncatedHint: String = "… 差异内容较长，已展示前 96 KB",
) {
    val sections = remember(rawDiff, fallbackFilePath) {
        parseUnifiedDiff(rawDiff, fallbackFilePath)
    }
    var viewMode by remember { mutableStateOf(DiffViewMode.UNIFIED) }
    var composingAnchor by remember(rawDiff) { mutableStateOf<DiffCommentAnchor?>(null) }
    var editingCommentId by remember { mutableStateOf<String?>(null) }

    BoxWithConstraints(modifier = modifier) {
        val canShowSideBySide = isDesktopPlatform() && maxWidth >= DiffSideBySideMinWidth
        val effectiveMode = if (canShowSideBySide) viewMode else DiffViewMode.UNIFIED

        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (canShowSideBySide && sections.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diff_view_mode_switcher"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "点击任意代码行添加行内评审批注",
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        DiffModeChip(
                            label = "单栏",
                            selected = effectiveMode == DiffViewMode.UNIFIED,
                            testTag = "diff_mode_unified",
                            onClick = { viewMode = DiffViewMode.UNIFIED },
                        )
                        DiffModeChip(
                            label = "双栏",
                            selected = effectiveMode == DiffViewMode.SIDE_BY_SIDE,
                            testTag = "diff_mode_side_by_side",
                            onClick = { viewMode = DiffViewMode.SIDE_BY_SIDE },
                        )
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Everforest.BgDim,
                border = BorderStroke(1.dp, Everforest.Bg2),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    rawDiff.isBlank() -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "该目标与基准版本无代码差异",
                                fontSize = 12.5.sp,
                                color = Everforest.CommentGrey,
                            )
                        }
                    }
                    sections.isEmpty() -> {
                        val palette = Everforest.activePalette
                        val styledFallback = remember(rawDiff, palette) {
                            highlightEverforestCode(rawDiff, "diff")
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp),
                        ) {
                            Text(
                                text = styledFallback,
                                fontSize = 11.5.sp,
                                lineHeight = 17.sp,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                    else -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("structured_diff_list"),
                            contentPadding = PaddingValues(vertical = 6.dp),
                        ) {
                            for (section in sections) {
                                item(key = "hdr:${section.filePath}") {
                                    DiffFileSectionHeader(section = section)
                                }
                                if (section.isBinary) {
                                    item(key = "bin:${section.filePath}") {
                                        Text(
                                            text = "二进制文件变更，暂不支持逐行差异预览",
                                            fontSize = 11.5.sp,
                                            color = Everforest.CommentGrey,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        )
                                    }
                                    continue
                                }
                                section.hunks.forEachIndexed { hunkIdx, hunk ->
                                    item(key = "hunk:${section.filePath}:$hunkIdx") {
                                        DiffHunkHeaderRow(header = hunk.header)
                                    }
                                    if (effectiveMode == DiffViewMode.SIDE_BY_SIDE) {
                                        val sbsRows = buildSideBySideRows(hunk)
                                        sbsRows.forEachIndexed { rowIdx, row ->
                                            item(key = "sbs:${section.filePath}:$hunkIdx:$rowIdx") {
                                                SideBySideDiffLineRow(
                                                    filePath = section.filePath,
                                                    row = row,
                                                    reviewComments = reviewComments,
                                                    githubReviewThreads = githubReviewThreads,
                                                    busy = busy,
                                                    composingAnchor = composingAnchor,
                                                    editingCommentId = editingCommentId,
                                                    onStartComment = { anchor ->
                                                        editingCommentId = null
                                                        composingAnchor = anchor
                                                    },
                                                    onCancelCompose = { composingAnchor = null },
                                                    onSaveCompose = { anchor, text ->
                                                        onAddComment(
                                                            anchor.filePath,
                                                            anchor.lineNumber,
                                                            anchor.side,
                                                            anchor.codeSnippet,
                                                            text,
                                                        )
                                                        composingAnchor = null
                                                    },
                                                    onStartEdit = { id ->
                                                        composingAnchor = null
                                                        editingCommentId = id
                                                    },
                                                    onCancelEdit = { editingCommentId = null },
                                                    onSaveEdit = { id, text ->
                                                        onUpdateComment(id, text)
                                                        editingCommentId = null
                                                    },
                                                    onDeleteComment = onRemoveComment,
                                                    onSendThreadToAgent = onSendThreadToAgent,
                                                    onToggleThreadResolved = onToggleThreadResolved,
                                                )
                                            }
                                        }
                                    } else {
                                        hunk.lines.forEachIndexed { lineIdx, diffLine ->
                                            item(key = "uni:${section.filePath}:$hunkIdx:$lineIdx") {
                                                UnifiedDiffLineItem(
                                                    filePath = section.filePath,
                                                    line = diffLine,
                                                    reviewComments = reviewComments,
                                                    githubReviewThreads = githubReviewThreads,
                                                    busy = busy,
                                                    composingAnchor = composingAnchor,
                                                    editingCommentId = editingCommentId,
                                                    onStartComment = { anchor ->
                                                        editingCommentId = null
                                                        composingAnchor = anchor
                                                    },
                                                    onCancelCompose = { composingAnchor = null },
                                                    onSaveCompose = { anchor, text ->
                                                        onAddComment(
                                                            anchor.filePath,
                                                            anchor.lineNumber,
                                                            anchor.side,
                                                            anchor.codeSnippet,
                                                            text,
                                                        )
                                                        composingAnchor = null
                                                    },
                                                    onStartEdit = { id ->
                                                        composingAnchor = null
                                                        editingCommentId = id
                                                    },
                                                    onCancelEdit = { editingCommentId = null },
                                                    onSaveEdit = { id, text ->
                                                        onUpdateComment(id, text)
                                                        editingCommentId = null
                                                    },
                                                    onDeleteComment = onRemoveComment,
                                                    onSendThreadToAgent = onSendThreadToAgent,
                                                    onToggleThreadResolved = onToggleThreadResolved,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (truncated) {
                                item(key = "diff_truncated_footer") {
                                    Text(
                                        text = truncatedHint,
                                        fontSize = 11.sp,
                                        color = Everforest.CommentGrey,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Sticky Review Summary Bar
            if (reviewComments.isNotEmpty()) {
                DiffReviewSummaryBar(
                    commentCount = reviewComments.size,
                    hasActiveSession = hasActiveSession,
                    busy = busy,
                    onClear = onClearComments,
                    onFillComposer = onFillReviewComments,
                    onSendReview = onSendReviewComments,
                    onSubmitToGitHub = onSubmitCommentsToGitHub,
                )
            }
        }
    }
}

@Composable
private fun DiffModeChip(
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
            .testTag(testTag)
            .clip(RoundedCornerShape(7.dp))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) Everforest.Green else Everforest.Grey2,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun DiffFileSectionHeader(section: DiffFileSection) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Everforest.Bg1)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                tint = Everforest.Grey1,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = if (section.oldPath != null && section.oldPath != section.filePath) {
                    "${section.oldPath} → ${section.filePath}"
                } else {
                    section.filePath
                },
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = Everforest.BoldFg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (section.additions > 0) {
                Text(
                    text = "+${section.additions}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Green,
                )
            }
            if (section.deletions > 0) {
                Text(
                    text = "-${section.deletions}",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Red,
                )
            }
        }
    }
}

@Composable
private fun DiffHunkHeaderRow(header: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(DiffHunkHeaderBg)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = header,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            color = Everforest.Blue,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun anchorForLine(filePath: String, line: DiffLine): DiffCommentAnchor? {
    return when (line.kind) {
        DiffLineKind.ADDED, DiffLineKind.CONTEXT -> {
            val ln = line.newLineNumber ?: return null
            DiffCommentAnchor(filePath = filePath, lineNumber = ln, side = DiffReviewSide.NEW, codeSnippet = line.content)
        }
        DiffLineKind.DELETED -> {
            val ln = line.oldLineNumber ?: return null
            DiffCommentAnchor(filePath = filePath, lineNumber = ln, side = DiffReviewSide.OLD, codeSnippet = line.content)
        }
        DiffLineKind.META -> null
    }
}

private fun matchesGitHubThread(
    thread: GitHubReviewThread,
    anchor: DiffCommentAnchor,
): Boolean {
    if (thread.path != anchor.filePath) return false
    val threadLine = thread.line ?: thread.originalLine ?: return false
    if (threadLine != anchor.lineNumber) return false
    val threadSide = when (thread.diffSide) {
        GitHubDiffSide.LEFT -> DiffReviewSide.OLD
        GitHubDiffSide.RIGHT, null -> DiffReviewSide.NEW
    }
    return threadSide == anchor.side
}

@Composable
private fun UnifiedDiffLineItem(
    filePath: String,
    line: DiffLine,
    reviewComments: List<DiffReviewComment>,
    githubReviewThreads: List<GitHubReviewThread> = emptyList(),
    busy: Boolean = false,
    composingAnchor: DiffCommentAnchor?,
    editingCommentId: String?,
    onStartComment: (DiffCommentAnchor) -> Unit,
    onCancelCompose: () -> Unit,
    onSaveCompose: (DiffCommentAnchor, String) -> Unit,
    onStartEdit: (String) -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: (String, String) -> Unit,
    onDeleteComment: (String) -> Unit,
    onSendThreadToAgent: ((GitHubReviewThread) -> Unit)? = null,
    onToggleThreadResolved: ((threadId: String, resolved: Boolean) -> Unit)? = null,
) {
    val anchor = anchorForLine(filePath, line)
    val hoverSource = remember { MutableInteractionSource() }
    val isHovered by hoverSource.collectIsHoveredAsState()

    val rowBg = when (line.kind) {
        DiffLineKind.ADDED -> DiffAddedRowBg
        DiffLineKind.DELETED -> DiffDeletedRowBg
        DiffLineKind.CONTEXT -> if (isHovered && anchor != null) Everforest.Bg1.copy(alpha = 0.65f) else Color.Transparent
        DiffLineKind.META -> Everforest.Bg0.copy(alpha = 0.5f)
    }
    val gutterBg = when (line.kind) {
        DiffLineKind.ADDED -> DiffAddedGutterBg
        DiffLineKind.DELETED -> DiffDeletedGutterBg
        else -> Everforest.Bg0.copy(alpha = 0.45f)
    }
    val prefix = when (line.kind) {
        DiffLineKind.ADDED -> "+"
        DiffLineKind.DELETED -> "-"
        DiffLineKind.CONTEXT -> " "
        DiffLineKind.META -> " "
    }
    val prefixColor = when (line.kind) {
        DiffLineKind.ADDED -> Everforest.Green
        DiffLineKind.DELETED -> Everforest.Red
        else -> Everforest.Grey0
    }
    val textColor = when (line.kind) {
        DiffLineKind.ADDED -> Everforest.BoldFg
        DiffLineKind.DELETED -> Everforest.Fg
        DiffLineKind.CONTEXT -> Everforest.Fg.copy(alpha = 0.90f)
        DiffLineKind.META -> Everforest.CommentGrey
    }

    val matchingComments = remember(reviewComments, anchor) {
        if (anchor == null) {
            emptyList()
        } else {
            reviewComments.filter {
                it.filePath == anchor.filePath &&
                    it.lineNumber == anchor.lineNumber &&
                    it.side == anchor.side
            }
        }
    }
    val isComposingHere = anchor != null &&
        composingAnchor != null &&
        composingAnchor.filePath == anchor.filePath &&
        composingAnchor.lineNumber == anchor.lineNumber &&
        composingAnchor.side == anchor.side

    val rowModifier = if (anchor != null) {
        Modifier
            .fillMaxWidth()
            .background(rowBg)
            .hoverable(hoverSource)
            .clickable { onStartComment(anchor) }
            .testTag("diff_line_${anchor.side.name.lowercase()}_${anchor.lineNumber}")
    } else {
        Modifier
            .fillMaxWidth()
            .background(rowBg)
    }

    val copyFeedback = LocalCopyFeedbackController.current
    val isDesktop = isDesktopPlatform()
    val lineContextMenuEntries: () -> List<LeworkContextMenuEntry> = {
        buildList {
            if (line.content.isNotEmpty()) {
                add(
                    LeworkContextMenuEntry.Action(
                        id = "diff_copy_line",
                        label = "复制当前行代码",
                        icon = Icons.Rounded.ContentCopy,
                        accent = true,
                        onClick = {
                            if (copyTextToClipboard(line.content)) {
                                copyFeedback?.showCopied("已复制当前行")
                            }
                        },
                    ),
                )
            }
            val location = anchor?.let { "${it.filePath}:${it.lineNumber}" } ?: filePath
            if (location.isNotBlank()) {
                add(
                    LeworkContextMenuEntry.Action(
                        id = "diff_copy_location",
                        label = if (anchor != null) "复制文件路径与行号" else "复制文件路径",
                        icon = Icons.Rounded.Description,
                        onClick = {
                            if (copyTextToClipboard(location)) {
                                copyFeedback?.showCopied("已复制位置")
                            }
                        },
                    ),
                )
            }
            if (anchor != null) {
                add(LeworkContextMenuEntry.Divider)
                add(
                    LeworkContextMenuEntry.Action(
                        id = "diff_add_comment",
                        label = "在此行添加批注",
                        icon = Icons.Rounded.AddComment,
                        onClick = { onStartComment(anchor) },
                    ),
                )
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        LeworkDesktopContextMenuHost(
            modifier = Modifier.fillMaxWidth(),
            entriesProvider = { if (isDesktop) lineContextMenuEntries() else emptyList() },
        ) {
            Row(
                modifier = rowModifier,
                verticalAlignment = Alignment.Top,
            ) {
            // Line number gutter (old + new)
            Row(
                modifier = Modifier
                    .background(gutterBg)
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (anchor != null && isHovered) {
                    Icon(
                        imageVector = Icons.Rounded.AddComment,
                        contentDescription = "添加批注",
                        tint = Everforest.BoldGold,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(2.dp))
                } else {
                    Spacer(Modifier.width(15.dp))
                }
                Text(
                    text = line.oldLineNumber?.toString().orEmpty(),
                    fontSize = 10.5.sp,
                    lineHeight = 16.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey0,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(30.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = line.newLineNumber?.toString().orEmpty(),
                    fontSize = 10.5.sp,
                    lineHeight = 16.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Everforest.Grey0,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(30.dp),
                )
            }

            Text(
                text = prefix,
                fontSize = 11.5.sp,
                lineHeight = 16.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = prefixColor,
                modifier = Modifier.padding(start = 6.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
            )

            Text(
                text = line.content,
                fontSize = 11.5.sp,
                lineHeight = 16.5.sp,
                fontFamily = FontFamily.Monospace,
                color = textColor,
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState())
                    .padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
            )
            }
        }

        // Inline GitHub PR review threads anchored on this line
        val matchingThreads = remember(githubReviewThreads, anchor) {
            if (anchor == null || githubReviewThreads.isEmpty()) {
                emptyList()
            } else {
                githubReviewThreads.filter { matchesGitHubThread(it, anchor) }
            }
        }
        for (thread in matchingThreads) {
            InlineGitHubReviewThreadCard(
                thread = thread,
                busy = busy,
                onSendToAgent = onSendThreadToAgent,
                onToggleResolved = onToggleThreadResolved,
            )
        }

        // Inline review comments anchored on this line
        for (comment in matchingComments) {
            InlineReviewCommentCard(
                comment = comment,
                isEditing = editingCommentId == comment.id,
                onStartEdit = { onStartEdit(comment.id) },
                onCancelEdit = onCancelEdit,
                onSaveEdit = { updated -> onSaveEdit(comment.id, updated) },
                onDelete = { onDeleteComment(comment.id) },
            )
        }

        val activeAnchor = if (isComposingHere) anchor else null
        if (activeAnchor != null) {
            InlineReviewCommentComposer(
                anchor = activeAnchor,
                onCancel = onCancelCompose,
                onSubmit = { text -> onSaveCompose(activeAnchor, text) },
            )
        }
    }
}

@Composable
private fun SideBySideDiffLineRow(
    filePath: String,
    row: SideBySideDiffRow,
    reviewComments: List<DiffReviewComment>,
    githubReviewThreads: List<GitHubReviewThread> = emptyList(),
    busy: Boolean = false,
    composingAnchor: DiffCommentAnchor?,
    editingCommentId: String?,
    onStartComment: (DiffCommentAnchor) -> Unit,
    onCancelCompose: () -> Unit,
    onSaveCompose: (DiffCommentAnchor, String) -> Unit,
    onStartEdit: (String) -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: (String, String) -> Unit,
    onDeleteComment: (String) -> Unit,
    onSendThreadToAgent: ((GitHubReviewThread) -> Unit)? = null,
    onToggleThreadResolved: ((threadId: String, resolved: Boolean) -> Unit)? = null,
) {
    val leftAnchor = row.left?.takeIf { it.kind == DiffLineKind.DELETED }?.let { anchorForLine(filePath, it) }
    val rightAnchor = row.right?.let { anchorForLine(filePath, it) }
    val anchors = listOfNotNull(leftAnchor, rightAnchor)

    val matchingComments = remember(reviewComments, leftAnchor, rightAnchor) {
        if (anchors.isEmpty()) {
            emptyList()
        } else {
            reviewComments.filter { c ->
                anchors.any { a ->
                    c.filePath == a.filePath && c.lineNumber == a.lineNumber && c.side == a.side
                }
            }
        }
    }
    val activeComposeAnchor = composingAnchor?.takeIf { c ->
        anchors.any { a ->
            c.filePath == a.filePath && c.lineNumber == a.lineNumber && c.side == a.side
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
            SideBySideCell(
                line = row.left,
                isLeftPane = true,
                anchor = leftAnchor ?: row.left?.let { anchorForLine(filePath, it) },
                onStartComment = onStartComment,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .fillMaxHeight()
                    .background(Everforest.Bg2),
            )
            SideBySideCell(
                line = row.right,
                isLeftPane = false,
                anchor = rightAnchor,
                onStartComment = onStartComment,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }

        val matchingThreads = remember(githubReviewThreads, leftAnchor, rightAnchor) {
            if (anchors.isEmpty() || githubReviewThreads.isEmpty()) {
                emptyList()
            } else {
                githubReviewThreads.filter { t -> anchors.any { a -> matchesGitHubThread(t, a) } }
            }
        }
        for (thread in matchingThreads) {
            InlineGitHubReviewThreadCard(
                thread = thread,
                busy = busy,
                onSendToAgent = onSendThreadToAgent,
                onToggleResolved = onToggleThreadResolved,
            )
        }

        for (comment in matchingComments) {
            InlineReviewCommentCard(
                comment = comment,
                isEditing = editingCommentId == comment.id,
                onStartEdit = { onStartEdit(comment.id) },
                onCancelEdit = onCancelEdit,
                onSaveEdit = { updated -> onSaveEdit(comment.id, updated) },
                onDelete = { onDeleteComment(comment.id) },
            )
        }

        if (activeComposeAnchor != null) {
            InlineReviewCommentComposer(
                anchor = activeComposeAnchor,
                onCancel = onCancelCompose,
                onSubmit = { text -> onSaveCompose(activeComposeAnchor, text) },
            )
        }
    }
}

@Composable
private fun SideBySideCell(
    line: DiffLine?,
    isLeftPane: Boolean,
    anchor: DiffCommentAnchor?,
    onStartComment: (DiffCommentAnchor) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (line == null) {
        Box(modifier = modifier.background(Everforest.Bg0.copy(alpha = 0.25f)))
        return
    }
    val hoverSource = remember { MutableInteractionSource() }
    val isHovered by hoverSource.collectIsHoveredAsState()

    val bg = when {
        isLeftPane && line.kind == DiffLineKind.DELETED -> DiffDeletedRowBg
        !isLeftPane && line.kind == DiffLineKind.ADDED -> DiffAddedRowBg
        isHovered && anchor != null -> Everforest.Bg1.copy(alpha = 0.65f)
        else -> Color.Transparent
    }
    val gutterBg = when {
        isLeftPane && line.kind == DiffLineKind.DELETED -> DiffDeletedGutterBg
        !isLeftPane && line.kind == DiffLineKind.ADDED -> DiffAddedGutterBg
        else -> Everforest.Bg0.copy(alpha = 0.4f)
    }
    val lineNum = if (isLeftPane) line.oldLineNumber else line.newLineNumber
    val prefix = when {
        isLeftPane && line.kind == DiffLineKind.DELETED -> "-"
        !isLeftPane && line.kind == DiffLineKind.ADDED -> "+"
        else -> " "
    }
    val prefixColor = when {
        isLeftPane && line.kind == DiffLineKind.DELETED -> Everforest.Red
        !isLeftPane && line.kind == DiffLineKind.ADDED -> Everforest.Green
        else -> Everforest.Grey0
    }

    val cellModifier = if (anchor != null) {
        modifier
            .background(bg)
            .hoverable(hoverSource)
            .clickable { onStartComment(anchor) }
    } else {
        modifier.background(bg)
    }

    Row(
        modifier = cellModifier,
        verticalAlignment = Alignment.Top,
    ) {
        Row(
            modifier = Modifier
                .background(gutterBg)
                .padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = lineNum?.toString().orEmpty(),
                fontSize = 10.sp,
                lineHeight = 16.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.Grey0,
                textAlign = TextAlign.End,
                modifier = Modifier.width(30.dp),
            )
        }
        Text(
            text = prefix,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            color = prefixColor,
            modifier = Modifier.padding(start = 4.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
        )
        Text(
            text = line.content,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            fontFamily = FontFamily.Monospace,
            color = if (line.kind == DiffLineKind.ADDED) Everforest.BoldFg else Everforest.Fg,
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(end = 6.dp, top = 2.dp, bottom = 2.dp),
        )
    }
}

@Composable
private fun InlineReviewCommentComposer(
    anchor: DiffCommentAnchor,
    onCancel: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    var draft by remember(anchor) { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(anchor) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = DiffCommentCardBg,
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("inline_review_composer"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.RateReview,
                    contentDescription = null,
                    tint = Everforest.BoldGold,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = "批注 ${anchor.filePath}:${anchor.lineNumber}",
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.BoldGold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = {
                    Text(
                        text = "写下代码修改建议或问题…",
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                    )
                },
                textStyle = LocalTextStyle.current.copy(
                    fontSize = 12.sp,
                    color = Everforest.Fg,
                ),
                minLines = 2,
                maxLines = 4,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Everforest.BoldGold,
                    unfocusedBorderColor = Everforest.Bg3,
                    cursorColor = Everforest.BoldGold,
                    focusedContainerColor = Everforest.BgDim,
                    unfocusedContainerColor = Everforest.BgDim,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("input_inline_review_comment"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onCancel) {
                    Text("取消", fontSize = 11.5.sp, color = Everforest.CommentGrey)
                }
                Spacer(Modifier.width(6.dp))
                Button(
                    onClick = { onSubmit(draft) },
                    enabled = draft.isNotBlank(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.BoldGold,
                        contentColor = Everforest.BgDim,
                    ),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                    modifier = Modifier.testTag("btn_save_inline_review_comment"),
                ) {
                    Text("添加批注", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun InlineReviewCommentCard(
    comment: DiffReviewComment,
    isEditing: Boolean,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: (String) -> Unit,
    onDelete: () -> Unit,
) {
    var editDraft by remember(comment.id, isEditing) { mutableStateOf(comment.comment) }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = DiffCommentCardBg,
        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("inline_review_card_${comment.id}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ChatBubbleOutline,
                        contentDescription = null,
                        tint = Everforest.Aqua,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "第 ${comment.lineNumber} 行批注",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Aqua,
                    )
                }
                if (!isEditing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "编辑",
                            fontSize = 11.sp,
                            color = Everforest.Grey2,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable(onClick = onStartEdit)
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                                .testTag("btn_edit_comment_${comment.id}"),
                        )
                        Text(
                            text = "删除",
                            fontSize = 11.sp,
                            color = Everforest.SoftRed,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable(onClick = onDelete)
                                .padding(horizontal = 5.dp, vertical = 2.dp)
                                .testTag("btn_delete_comment_${comment.id}"),
                        )
                    }
                }
            }

            if (isEditing) {
                OutlinedTextField(
                    value = editDraft,
                    onValueChange = { editDraft = it },
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, color = Everforest.Fg),
                    minLines = 2,
                    maxLines = 4,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Everforest.Aqua,
                        unfocusedBorderColor = Everforest.Bg3,
                        cursorColor = Everforest.Aqua,
                        focusedContainerColor = Everforest.BgDim,
                        unfocusedContainerColor = Everforest.BgDim,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("input_edit_comment_${comment.id}"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onCancelEdit) {
                        Text("取消", fontSize = 11.sp, color = Everforest.CommentGrey)
                    }
                    Button(
                        onClick = { onSaveEdit(editDraft) },
                        enabled = editDraft.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Everforest.Aqua,
                            contentColor = Everforest.BgDim,
                        ),
                        shape = RoundedCornerShape(7.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("btn_confirm_edit_comment_${comment.id}"),
                    ) {
                        Text("保存", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                Text(
                    text = comment.comment,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                    color = Everforest.Fg,
                )
            }
        }
    }
}

@Composable
private fun InlineGitHubReviewThreadCard(
    thread: GitHubReviewThread,
    busy: Boolean,
    onSendToAgent: ((GitHubReviewThread) -> Unit)?,
    onToggleResolved: ((threadId: String, resolved: Boolean) -> Unit)?,
) {
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Everforest.Bg1,
        border = BorderStroke(
            width = 1.dp,
            color = if (thread.isResolved) Everforest.Bg3 else Everforest.Aqua.copy(alpha = 0.55f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp)
            .testTag("diff_inline_gh_thread_${thread.id}"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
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
                    Icon(
                        imageVector = Icons.Rounded.Forum,
                        contentDescription = null,
                        tint = if (thread.isResolved) Everforest.CommentGrey else Everforest.Aqua,
                        modifier = Modifier.size(13.dp),
                    )
                    Text(
                        text = "GitHub 评审讨论 · 第 ${thread.line ?: thread.originalLine ?: "?"} 行",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (thread.isResolved) Everforest.CommentGrey else Everforest.Aqua,
                    )
                    if (thread.isResolved) {
                        Text(
                            text = "已解决",
                            fontSize = 10.sp,
                            color = Everforest.Green,
                        )
                    }
                    if (thread.isOutdated) {
                        Text(
                            text = "已过期",
                            fontSize = 10.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (onSendToAgent != null && !thread.isResolved) {
                        Text(
                            text = "交给助手",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Green,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .clickable(enabled = !busy) { onSendToAgent(thread) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    if (onToggleResolved != null) {
                        Text(
                            text = if (thread.isResolved) "重新打开" else "标记已解决",
                            fontSize = 11.sp,
                            color = Everforest.Grey2,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .clickable(enabled = !busy) { onToggleResolved(thread.id, !thread.isResolved) }
                                .padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            for (comment in thread.comments) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "@${comment.author}",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Everforest.BoldFg,
                    )
                    Text(
                        text = comment.body.trim(),
                        fontSize = 11.5.sp,
                        lineHeight = 16.5.sp,
                        color = Everforest.Fg,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiffReviewSummaryBar(
    commentCount: Int,
    hasActiveSession: Boolean,
    busy: Boolean,
    onClear: () -> Unit,
    onFillComposer: () -> Unit,
    onSendReview: () -> Unit,
    onSubmitToGitHub: (() -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg2,
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("diff_review_sticky_bar"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "已批注 $commentCount 条",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.BoldGold,
                )
                Text(
                    text = "清空",
                    fontSize = 11.sp,
                    color = Everforest.CommentGrey,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .clickable(onClick = onClear)
                        .padding(horizontal = 4.dp, vertical = 2.dp)
                        .testTag("btn_clear_review_comments"),
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onSubmitToGitHub != null) {
                    OutlinedButton(
                        onClick = onSubmitToGitHub,
                        enabled = !busy,
                        border = BorderStroke(1.dp, Everforest.Aqua.copy(alpha = 0.65f)),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                        modifier = Modifier.testTag("btn_submit_diff_comments_github"),
                    ) {
                        Text(
                            text = "提交到 GitHub 评审",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.Aqua,
                        )
                    }
                }

                OutlinedButton(
                    onClick = onFillComposer,
                    enabled = !busy,
                    border = BorderStroke(1.dp, Everforest.Bg4),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp),
                    modifier = Modifier.testTag("btn_fill_review_comments"),
                ) {
                    Text(
                        text = "填入输入框",
                        fontSize = 11.5.sp,
                        color = Everforest.Fg,
                    )
                }

                Button(
                    onClick = onSendReview,
                    enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.Green,
                        contentColor = Everforest.BgDim,
                    ),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 11.dp, vertical = 5.dp),
                    modifier = Modifier.testTag("btn_send_review_comments"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.Send,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = if (hasActiveSession) "发送评审意见" else "填入评审意见",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}
