package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.store.ConsoleUiState
import dev.lework.store.compactProjectDisplayPath
import dev.lework.store.normalizeProjectPath

@Composable
internal fun HostDirectoryBrowserContent(
    state: ConsoleUiState,
    onNavigateToPath: (String) -> Unit,
    onNavigateUp: () -> Unit,
    onConfirmAddPath: (String) -> Unit,
    onDismiss: () -> Unit,
    hostDisplayName: String = state.activeHostDisplayName,
    titleText: String = "选择「$hostDisplayName」上的项目目录",
    subtitleText: String = "通过当前主机连接浏览远程目录，添加后立即出现在左侧项目列表",
    confirmButtonLabel: String = "添加此目录",
    busyButtonLabel: String = "正在添加…",
    actionVerb: String = "将添加",
    emptyHintText: String = "当前目录下没有子目录，可直接点下方「$confirmButtonLabel」",
    allowAlreadyPinned: Boolean = false,
    dismissButtonLabel: String = "取消",
    onCreateDirectory: ((String, String, (String) -> Unit) -> Unit)? = null,
) {
    var pathInput by remember(state.hostDirBrowserPath) {
        mutableStateOf(state.hostDirBrowserPath)
    }
    val currentPath = state.hostDirBrowserPath.trim()
    val canOfferCreate = onCreateDirectory != null && state.canCreateHostDirectory
    var namingDirectory by remember(state.effectiveActiveHostId, state.hostDirBrowserPath) { mutableStateOf(false) }
    val normCurrent = normalizeProjectPath(currentPath)
    val normHome = normalizeProjectPath(state.hostDirBrowserHomePath)
    val isHomeOrRoot = normCurrent.isEmpty() || normCurrent == "/" || (normHome.isNotEmpty() && normCurrent == normHome)
    val alreadyPinned = !allowAlreadyPinned && state.workspaces.any { it.pinned && normalizeProjectPath(it.path) == normCurrent }
    val currentBaseName = normCurrent.substringAfterLast('/').ifBlank { normCurrent.ifEmpty { "~" } }
    val canAddCurrent = currentPath.isNotBlank() &&
        !isHomeOrRoot &&
        !alreadyPinned &&
        !state.hostDirBrowserLoading &&
        !state.workspaceActionBusy

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp, vertical = 14.dp)
            .testTag("host_dir_browser_content"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = titleText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitleText,
                    fontSize = 11.5.sp,
                    color = Everforest.CommentGrey,
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(30.dp)
                    .testTag("host_dir_browser_close_btn"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = Everforest.Grey1,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        // Quick-jump chips (`~` + configured workspace roots)
        if (state.hostDirBrowserQuickPaths.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (qp in state.hostDirBrowserQuickPaths) {
                    val active = normalizeProjectPath(qp.path) == normCurrent
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = if (active) Everforest.BgGreen else Everforest.Bg2.copy(alpha = 0.7f),
                        border = BorderStroke(
                            1.dp,
                            if (active) Everforest.CodeGreen.copy(alpha = 0.55f) else Everforest.Bg3,
                        ),
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .clickable(enabled = !state.hostDirBrowserLoading) {
                                onNavigateToPath(qp.path)
                            }
                            .testTag("host_dir_quick_${qp.name}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (qp.name == "~") Icons.Rounded.Home else Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = if (active) Everforest.CodeGreen else Everforest.Aqua,
                                modifier = Modifier.size(12.5.dp),
                            )
                            Text(
                                text = qp.name,
                                fontSize = 11.5.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) Everforest.CodeGreen else Everforest.Fg,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }

        // Direct path bar (`~` / absolute path jump)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (state.hostDirBrowserParentPath != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Everforest.Bg2,
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = !state.hostDirBrowserLoading) { onNavigateUp() }
                        .testTag("host_dir_browser_up_btn"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回上级目录",
                            tint = Everforest.Fg,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.Bg0,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .weight(1f)
                    .height(34.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (pathInput.isEmpty()) {
                        Text(
                            text = "输入远程主机路径（支持 ~/...）后回车",
                            fontSize = 12.sp,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = pathInput,
                        onValueChange = { pathInput = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(
                            onGo = {
                                if (pathInput.trim().isNotEmpty()) {
                                    onNavigateToPath(pathInput.trim())
                                }
                            },
                        ),
                        textStyle = TextStyle(
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Everforest.Fg,
                        ),
                        cursorBrush = SolidColor(Everforest.CodeGreen),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("host_dir_browser_path_input"),
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Everforest.Bg2,
                border = BorderStroke(1.dp, Everforest.Bg3),
                modifier = Modifier
                    .height(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !state.hostDirBrowserLoading && pathInput.trim().isNotEmpty()) {
                        onNavigateToPath(pathInput.trim())
                    }
                    .testTag("host_dir_browser_go_btn"),
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "前往",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.Fg,
                    )
                }
            }
            if (canOfferCreate) {
                OutlinedButton(
                    onClick = { namingDirectory = true },
                    enabled = !state.hostDirBrowserLoading && !state.workspaceActionBusy && pathInput == state.hostDirBrowserPath,
                    shape = RoundedCornerShape(8.dp),
                    border = BorderStroke(1.dp, Everforest.Bg3),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Everforest.CodeGreen),
                    contentPadding = PaddingValues(horizontal = 9.dp),
                    modifier = Modifier.height(34.dp).testTag("host_dir_new_btn"),
                ) {
                    Icon(Icons.Rounded.CreateNewFolder, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("新建目录", fontSize = 12.sp, maxLines = 1)
                }
            }
        }

        // Error banner (including old-Hub compatibility upgrade guidance)
        val errText = state.hostDirBrowserError
        if (!errText.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = Everforest.BgRed,
                border = BorderStroke(1.dp, Everforest.SoftRed.copy(alpha = 0.45f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("host_dir_browser_error"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = Everforest.SoftRed,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = errText,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = Everforest.Fg,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = { onNavigateToPath(pathInput.trim().ifEmpty { currentPath }) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("重试", fontSize = 12.sp, color = Everforest.BoldGold)
                    }
                }
            }
        }

        // Subdirectory list
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = Everforest.Bg0,
            border = BorderStroke(1.dp, Everforest.Bg2),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 300.dp),
        ) {
            when {
                state.hostDirBrowserLoading -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            CircularProgressIndicator(
                                color = Everforest.CodeGreen,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(16.dp),
                            )
                            Text("正在读取主机目录…", fontSize = 12.5.sp, color = Everforest.Grey1)
                        }
                    }
                }
                state.hostDirBrowserEntries.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = when {
                                errText != null -> "无法读取当前目录"
                                canAddCurrent -> emptyHintText
                                canOfferCreate -> "这里还没有子目录，可点「新建目录」创建一个"
                                else -> "当前目录下没有可选择的子目录"
                            },
                            fontSize = 12.sp,
                            color = Everforest.CommentGrey,
                        )
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(state.hostDirBrowserEntries, key = { it.path }) { entry ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onNavigateToPath(entry.path) }
                                    .padding(horizontal = 12.dp, vertical = 8.dp)
                                    .testTag("host_dir_entry_${entry.name}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = if (entry.isGitRepo == true) Everforest.CodeGreen else Everforest.Aqua,
                                    modifier = Modifier.size(17.dp),
                                )
                                Text(
                                    text = entry.name,
                                    fontSize = 13.sp,
                                    color = Everforest.Fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (entry.isGitRepo == true) {
                                    Surface(
                                        shape = RoundedCornerShape(4.dp),
                                        color = Everforest.BgGreen,
                                        border = BorderStroke(0.6.dp, Everforest.CodeGreen.copy(alpha = 0.4f)),
                                    ) {
                                        Text(
                                            text = "Git",
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = Everforest.CodeGreen,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                    contentDescription = "进入目录",
                                    tint = Everforest.CommentGrey,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // Bottom confirmation strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (isHomeOrRoot) {
                            "请进入具体项目目录后再继续"
                        } else {
                            "$actionVerb：$currentBaseName"
                        },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (isHomeOrRoot) Everforest.CommentGrey else Everforest.Fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!isHomeOrRoot && state.hostDirBrowserIsGitRepo) {
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Everforest.BgGreen,
                        ) {
                            Text(
                                text = "Git",
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.CodeGreen,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                            )
                        }
                    }
                }
                if (normCurrent.isNotEmpty()) {
                    Text(
                        text = compactProjectDisplayPath(normCurrent),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !state.workspaceActionBusy,
                ) {
                    Text(dismissButtonLabel, color = Everforest.Grey1, fontSize = 12.5.sp)
                }
                Button(
                    onClick = { onConfirmAddPath(currentPath) },
                    enabled = canAddCurrent,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Everforest.CodeGreen,
                        contentColor = Everforest.BgDim,
                        disabledContainerColor = Everforest.Bg2,
                        disabledContentColor = Everforest.CommentGrey,
                    ),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 7.dp),
                    modifier = Modifier.testTag("host_dir_browser_confirm_btn"),
                ) {
                    if (state.workspaceActionBusy) {
                        CircularProgressIndicator(
                            color = Everforest.BgDim,
                            strokeWidth = 1.8.dp,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(busyButtonLabel, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                    } else {
                        Text(
                            text = if (alreadyPinned) "已在列表中" else confirmButtonLabel,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    if (namingDirectory && canOfferCreate) {
        NewHostDirectoryDialog(
            parentPath = state.hostDirBrowserPath,
            busy = state.hostDirBrowserLoading,
            onCreate = { name, onError -> onCreateDirectory(state.hostDirBrowserPath, name, onError) },
            onDismiss = { namingDirectory = false },
        )
    }
}

@Composable
private fun NewHostDirectoryDialog(
    parentPath: String,
    busy: Boolean,
    onCreate: (String, (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember { mutableStateOf(TextFieldValue()) }
    var serverError by remember { mutableStateOf<String?>(null) }
    val name = draft.text.trim()
    val nameError = when {
        name.startsWith('.') -> "目录名称不能以点开头"
        name.any { it == '/' || it == '\\' || it.isISOControl() } -> "请输入单个目录名称，不要包含路径或控制字符"
        name.length > 120 -> "目录名称不能超过 120 个字符"
        else -> null
    }
    val canSubmit = !busy && draft.composition == null && name.isNotEmpty() && nameError == null
    val submit = {
        if (canSubmit) {
            serverError = null
            onCreate(name) { serverError = it }
        }
    }
    val dismiss = { if (!busy && draft.composition == null) onDismiss() }
    ModalEscapeEffect(onDismiss = dismiss)
    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        title = { Text("新建目录", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("创建位置：$parentPath", fontSize = 12.sp, color = Everforest.Grey1)
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        serverError = null
                    },
                    readOnly = busy,
                    singleLine = true,
                    label = { Text("目录名称") },
                    isError = nameError != null || serverError != null,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Everforest.Fg, unfocusedTextColor = Everforest.Fg,
                        focusedBorderColor = Everforest.CodeGreen, unfocusedBorderColor = Everforest.Bg3,
                        focusedLabelColor = Everforest.CodeGreen, unfocusedLabelColor = Everforest.Grey1,
                        cursorColor = Everforest.CodeGreen, errorTextColor = Everforest.Fg,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && (event.key == Key.Enter || event.key == Key.NumPadEnter) && draft.composition == null) {
                            submit()
                            true
                        } else false
                    }.testTag("host_dir_new_name"),
                )
                (nameError ?: serverError)?.let { Text(it, fontSize = 12.sp, color = Everforest.SoftRed) }
            }
        },
        confirmButton = {
            Button(
                onClick = submit,
                enabled = canSubmit,
                colors = ButtonDefaults.buttonColors(containerColor = Everforest.CodeGreen, contentColor = Everforest.BgDim),
                modifier = Modifier.testTag("host_dir_new_confirm"),
            ) { Text(if (busy) "正在创建…" else "创建并进入") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消", color = Everforest.Grey1) } },
    )
}

@Composable
internal fun RemoveProjectDirectoryDialog(
    displayName: String,
    fullPath: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    ModalEscapeEffect(onDismiss = onDismiss)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Everforest.Bg1,
        titleContentColor = Everforest.Fg,
        textContentColor = Everforest.Grey2,
        title = {
            Text(
                text = "移除项目目录？",
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.Fg,
            )
        },
        text = {
            Text(
                text = "将从当前 Lework Hub 主机的项目列表中移除「$displayName」（${compactProjectDisplayPath(normalizeProjectPath(fullPath))}）。\n\n不会删除磁盘上的任何代码文件或历史会话记录。",
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = Everforest.Grey2,
            )
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_remove_project_dir_btn"),
            ) {
                Text("移除", color = Everforest.SoftRed, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = Everforest.Grey1)
            }
        },
    )
}

@Composable
internal fun WorkspaceActionFeedbackBanner(
    errorText: String?,
    noticeText: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isError = !errorText.isNullOrBlank()
    val text = errorText?.takeIf { it.isNotBlank() } ?: noticeText?.takeIf { it.isNotBlank() } ?: return
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (isError) Everforest.BgRed else Everforest.BgGreen,
        border = BorderStroke(
            0.8.dp,
            if (isError) Everforest.SoftRed.copy(alpha = 0.45f) else Everforest.CodeGreen.copy(alpha = 0.45f),
        ),
        modifier = modifier
            .fillMaxWidth()
            .testTag(if (isError) "workspace_action_error_banner" else "workspace_action_notice_banner"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircleOutline,
                contentDescription = null,
                tint = if (isError) Everforest.SoftRed else Everforest.CodeGreen,
                modifier = Modifier.size(13.5.dp),
            )
            Text(
                text = text,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = Everforest.Fg,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "关闭提示",
                tint = Everforest.CommentGrey,
                modifier = Modifier
                    .size(13.dp)
                    .clickable(onClick = onDismiss),
            )
        }
    }
}
