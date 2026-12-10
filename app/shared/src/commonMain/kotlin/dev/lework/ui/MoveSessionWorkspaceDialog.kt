package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.protocol.SessionMeta
import dev.lework.store.ConsoleUiState
import dev.lework.store.compactProjectDisplayPath
import dev.lework.store.isGenericOrHomeProjectPath
import dev.lework.store.normalizeProjectPath
import dev.lework.store.resolveSessionPrimaryProjectPath

internal data class MoveWorkspaceCandidate(
    val path: String,
    val displayName: String,
    val compactPath: String,
    val isGitRepo: Boolean,
    val isPinned: Boolean,
)

internal fun collectMoveWorkspaceCandidates(
    state: ConsoleUiState,
    targetHostId: String?,
): List<MoveWorkspaceCandidate> {
    val hostState = targetHostId?.takeIf { it.isNotBlank() }?.let { state.connectedHosts[it] }
    val workspaces = hostState?.workspaces ?: state.workspaces
    val sessions = hostState?.sessions ?: state.sessions

    data class RawEntry(
        val path: String,
        val isGitRepo: Boolean,
        val isPinned: Boolean,
    )

    val byPath = LinkedHashMap<String, RawEntry>()
    for (ws in workspaces) {
        val norm = normalizeProjectPath(ws.path)
        if (norm.isEmpty() || isGenericOrHomeProjectPath(norm)) continue
        val prev = byPath[norm]
        byPath[norm] = RawEntry(
            path = norm,
            isGitRepo = (prev?.isGitRepo == true) || (ws.isGitRepo == true),
            isPinned = (prev?.isPinned == true) || ws.pinned,
        )
    }
    for (sess in sessions) {
        val norm = resolveSessionPrimaryProjectPath(sess)
        if (norm.isEmpty() || isGenericOrHomeProjectPath(norm)) continue
        if (!byPath.containsKey(norm)) {
            byPath[norm] = RawEntry(
                path = norm,
                isGitRepo = false,
                isPinned = false,
            )
        }
    }

    val baseCounts = mutableMapOf<String, Int>()
    for (path in byPath.keys) {
        val base = path.substringAfterLast('/').lowercase()
        baseCounts[base] = (baseCounts[base] ?: 0) + 1
    }

    return byPath.values.map { entry ->
        val base = entry.path.substringAfterLast('/').ifBlank { entry.path }
        val displayName = if ((baseCounts[base.lowercase()] ?: 0) > 1) {
            val parent = entry.path.substringBeforeLast('/', "").substringAfterLast('/')
            if (parent.isNotBlank()) "$parent/$base" else base
        } else {
            base
        }
        MoveWorkspaceCandidate(
            path = entry.path,
            displayName = displayName,
            compactPath = compactProjectDisplayPath(entry.path),
            isGitRepo = entry.isGitRepo,
            isPinned = entry.isPinned,
        )
    }.sortedWith(
        compareByDescending<MoveWorkspaceCandidate> { it.isPinned }
            .thenBy { it.displayName.lowercase() }
            .thenBy { it.path },
    )
}

@Composable
internal fun MoveSessionWorkspaceContent(
    session: SessionMeta,
    hostId: String?,
    state: ConsoleUiState,
    onSelectWorkspace: (String) -> Unit,
    onRestoreOriginalWorkspace: () -> Unit,
    onBrowseHostDir: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    var browsingHost by remember(session.id, hostId) { mutableStateOf(false) }
    var filterQuery by remember(session.id, hostId) { mutableStateOf("") }

    val targetHostName = remember(hostId, state.connectedHosts, state.pairedHosts, state.hub, state.activeHostDisplayName) {
        hostId?.takeIf { it.isNotBlank() }?.let { state.hostDisplayNameFor(it) }
            ?: state.activeHostDisplayName
    }

    ModalEscapeEffect(
        enabled = browsingHost,
        onDismiss = { browsingHost = false },
    )

    if (browsingHost) {
        HostDirectoryBrowserContent(
            state = state,
            onNavigateToPath = { target -> onBrowseHostDir(target) },
            onNavigateUp = {
                state.hostDirBrowserParentPath?.let { parent ->
                    onBrowseHostDir(parent)
                }
            },
            onConfirmAddPath = { target ->
                onSelectWorkspace(target)
            },
            onDismiss = { browsingHost = false },
            hostDisplayName = targetHostName,
            titleText = "为会话选择「$targetHostName」上的目录",
            subtitleText = "确认后立即归类到此目录，若尚未加入项目列表会自动添加",
            confirmButtonLabel = "归类到此目录",
            busyButtonLabel = "正在归类…",
            actionVerb = "将归类到",
            emptyHintText = "当前目录下没有子目录，可直接点下方「归类到此目录」",
            allowAlreadyPinned = true,
            dismissButtonLabel = "返回列表",
        )
        return
    }

    val candidates = remember(state.workspaces, state.sessions, state.connectedHosts, hostId) {
        collectMoveWorkspaceCandidates(state = state, targetHostId = hostId)
    }
    val currentNorm = remember(session.cwd, session.workspaces, session.worktree) {
        resolveSessionPrimaryProjectPath(session)
    }
    val currentLocationLabel = remember(currentNorm) {
        val compact = compactProjectDisplayPath(currentNorm).ifEmpty { "~" }
        if (isGenericOrHomeProjectPath(currentNorm)) {
            "通用 / 主目录 ($compact)"
        } else {
            compact
        }
    }
    val trimmedQuery = filterQuery.trim().lowercase()
    val filteredCandidates = remember(candidates, trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            candidates
        } else {
            candidates.filter {
                it.displayName.lowercase().contains(trimmedQuery) ||
                    it.compactPath.lowercase().contains(trimmedQuery) ||
                    it.path.lowercase().contains(trimmedQuery)
            }
        }
    }
    val hasCustomOverride = !session.customCwd.isNullOrBlank()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag("move_session_workspace_dialog"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = "归类会话到项目目录",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                )
                Text(
                    text = "只调整会话在 Lework 中的项目归属，不会修改电脑上的原始记录文件",
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(30.dp)
                    .testTag("move_session_workspace_close_btn"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Session summary strip
        Surface(
            shape = RoundedCornerShape(9.dp),
            color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = session.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "当前位置：",
                        fontSize = 11.sp,
                        color = Everforest.CommentGrey,
                    )
                    Text(
                        text = currentLocationLabel,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.Aqua,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (hasCustomOverride) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Everforest.BgYellow,
                        ) {
                            Text(
                                text = "已自定义",
                                fontSize = 9.5.sp,
                                color = Everforest.BoldGold,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
            }
        }

        // Filter input only appears when the host has more than 5 candidate directories
        if (candidates.size > 5) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.Bg0,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(15.dp),
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (filterQuery.isEmpty()) {
                            Text(
                                text = "筛选「$targetHostName」上的项目目录…",
                                fontSize = 12.sp,
                                color = Everforest.CommentGrey,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = filterQuery,
                            onValueChange = { filterQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                fontSize = 12.5.sp,
                                color = Everforest.Fg,
                            ),
                            cursorBrush = SolidColor(Everforest.CodeGreen),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("move_session_workspace_search_input"),
                        )
                    }
                    if (filterQuery.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "清空筛选",
                            tint = Everforest.CommentGrey,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { filterQuery = "" },
                        )
                    }
                }
            }
        }

        // Candidate directory list
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 120.dp, max = 300.dp),
        ) {
            if (filteredCandidates.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(120.dp)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (trimmedQuery.isNotEmpty()) {
                            "未找到匹配「${filterQuery.trim()}」的项目目录"
                        } else {
                            "当前主机还没有可选的项目目录，可点击下方按钮浏览主机目录选择"
                        },
                        fontSize = 12.sp,
                        color = Everforest.CommentGrey,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    items(filteredCandidates, key = { it.path }) { item ->
                        val isCurrent = item.path == currentNorm
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isCurrent && !state.workspaceActionBusy) {
                                    onSelectWorkspace(item.path)
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp)
                                .testTag("move_session_workspace_item_${item.path}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(9.dp),
                        ) {
                            Icon(
                                imageVector = if (isCurrent) Icons.Rounded.FolderOpen else Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = when {
                                    isCurrent -> Everforest.BoldGold
                                    item.isGitRepo -> Everforest.CodeGreen
                                    else -> Everforest.Aqua
                                },
                                modifier = Modifier.size(17.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Text(
                                        text = item.displayName,
                                        fontSize = 13.sp,
                                        fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (isCurrent) Everforest.BoldGold else Everforest.Fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (item.isGitRepo) {
                                        Surface(
                                            shape = RoundedCornerShape(4.dp),
                                            color = Everforest.BgGreen,
                                            border = BorderStroke(0.6.dp, Everforest.CodeGreen.copy(alpha = 0.4f)),
                                        ) {
                                            Text(
                                                text = "Git",
                                                fontSize = 9.5.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = Everforest.CodeGreen,
                                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 0.5.dp),
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = item.compactPath,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = Everforest.CommentGrey,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isCurrent) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Check,
                                        contentDescription = "当前目录",
                                        tint = Everforest.BoldGold,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = "当前",
                                        fontSize = 11.sp,
                                        color = Everforest.BoldGold,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom actions: Browse host dirs + optional Restore original + Cancel
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.Bg2.copy(alpha = 0.75f),
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !state.workspaceActionBusy) {
                        browsingHost = true
                        onBrowseHostDir(null)
                    }
                    .testTag("move_session_workspace_browse_btn"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CreateNewFolder,
                        contentDescription = null,
                        tint = Everforest.CodeGreen,
                        modifier = Modifier.size(14.5.dp),
                    )
                    Text(
                        text = "浏览主机选择其他目录…",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (hasCustomOverride) {
                    TextButton(
                        onClick = onRestoreOriginalWorkspace,
                        enabled = !state.workspaceActionBusy,
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                        modifier = Modifier.testTag("move_session_workspace_restore_btn"),
                    ) {
                        Text(
                            text = "恢复原目录",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.BoldGold,
                        )
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    enabled = !state.workspaceActionBusy,
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text("取消", fontSize = 12.sp, color = Everforest.Grey1)
                }
            }
        }
    }
}
