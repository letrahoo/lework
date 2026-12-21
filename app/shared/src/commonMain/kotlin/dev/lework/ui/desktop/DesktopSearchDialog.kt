package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.lework.platform.epochMillis
import dev.lework.platform.localDateTimeParts
import dev.lework.protocol.SearchMatchRole
import dev.lework.protocol.SearchRoleFilter
import dev.lework.protocol.SessionSearchHit
import dev.lework.protocol.SessionSearchMatch
import dev.lework.store.ConsoleUiState
import dev.lework.store.projectDirectoryShortLabel
import dev.lework.ui.EngineGlyphIcon
import dev.lework.ui.Everforest
import dev.lework.ui.ExternalTextSelectionMode
import dev.lework.ui.engineAccentColor
import dev.lework.ui.highlightPlainTextForSearch
import dev.lework.ui.rememberImeSafeTextFieldSync
import dev.lework.ui.shortEngineLabel

private data class FlattenedSearchRow(
    val hit: SessionSearchHit,
    val match: SessionSearchMatch,
    val isFirstInSession: Boolean,
)

@Composable
internal fun DesktopSearchDialog(
    state: ConsoleUiState,
    openNonce: Int = 0,
    onSearch: (
        query: String,
        engineFilter: String?,
        roleFilter: SearchRoleFilter,
        scopeCurrentWorkspace: Boolean,
        includeArchived: Boolean,
        immediate: Boolean,
    ) -> Unit,
    onJumpToHit: (sessionId: String, seq: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val querySync = rememberImeSafeTextFieldSync(
        externalText = state.searchQuery,
        initialSelectionMode = ExternalTextSelectionMode.SelectAll,
        externalSelectionMode = ExternalTextSelectionMode.SelectAll,
    )

    dev.lework.ui.ModalEscapeEffect(
        enabled = querySync.fieldValue.composition == null,
        onDismiss = onDismiss,
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        DesktopSearchDialogPanel(
            state = state,
            querySync = querySync,
            openNonce = openNonce,
            onSearch = onSearch,
            onJumpToHit = onJumpToHit,
            onDismiss = onDismiss,
            modifier = Modifier
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .widthIn(min = 560.dp, max = 740.dp)
                .fillMaxWidth(0.84f)
                .heightIn(min = 420.dp, max = 600.dp),
        )
    }
}

@Composable
internal fun DesktopSearchDialogPanel(
    state: ConsoleUiState,
    querySync: dev.lework.ui.ImeSafeTextFieldSyncState = rememberImeSafeTextFieldSync(
        externalText = state.searchQuery,
        initialSelectionMode = ExternalTextSelectionMode.SelectAll,
        externalSelectionMode = ExternalTextSelectionMode.SelectAll,
    ),
    openNonce: Int = 0,
    onSearch: (
        query: String,
        engineFilter: String?,
        roleFilter: SearchRoleFilter,
        scopeCurrentWorkspace: Boolean,
        includeArchived: Boolean,
        immediate: Boolean,
    ) -> Unit,
    onJumpToHit: (sessionId: String, seq: Int) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val nowMs = remember(state.searchHits) { epochMillis() }
    val queryFieldValue = querySync.fieldValue

    val flatRows = remember(state.searchHits) {
        buildList {
            for (hit in state.searchHits) {
                if (hit.matches.isEmpty()) continue
                hit.matches.forEachIndexed { idx, m ->
                    add(FlattenedSearchRow(hit = hit, match = m, isFirstInSession = idx == 0))
                }
            }
        }
    }
    var selectedFlatIdx by remember(flatRows) { mutableIntStateOf(0) }

    LaunchedEffect(openNonce) {
        withFrameNanos {}
        runCatching { focusRequester.requestFocus() }
        if (querySync.fieldValue.text.isNotEmpty()) {
            withFrameNanos {}
            querySync.updateSelection(TextRange(0, querySync.fieldValue.text.length))
        }
    }

    LaunchedEffect(selectedFlatIdx, flatRows.size) {
        if (selectedFlatIdx in flatRows.indices) {
            listState.animateScrollToItem(selectedFlatIdx)
        }
    }

    val engineOptions = remember(state.engines, state.sessions) {
        val fromStatus = state.engines.filterNot { it.id == "mock" }.map { it.id }
        val fromSessions = state.sessions.map { it.engineId }.filterNot { it == "mock" }
        (fromStatus + fromSessions).distinct()
    }

    val activeWorkspacePath = state.activeSession?.cwd?.takeIf { it.isNotBlank() }
        ?: state.selectedWorkspacePath.takeIf { it.isNotBlank() }

    val hasNarrowingFilters = state.searchRoleFilter != SearchRoleFilter.ALL ||
        state.searchEngineFilter != null ||
        state.searchScopeCurrentWorkspace
    val hasAnyCustomFilter = hasNarrowingFilters || state.searchIncludeArchived

    fun dispatchSearch(
        query: String = state.searchQuery,
        engineFilter: String? = state.searchEngineFilter,
        roleFilter: SearchRoleFilter = state.searchRoleFilter,
        scopeCurrentWorkspace: Boolean = state.searchScopeCurrentWorkspace,
        includeArchived: Boolean = state.searchIncludeArchived,
        immediate: Boolean = true,
    ) {
        onSearch(query, engineFilter, roleFilter, scopeCurrentWorkspace, includeArchived, immediate)
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        shadowElevation = 24.dp,
        modifier = modifier
            .testTag("desktop_global_search_dialog")
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || querySync.fieldValue.composition != null) {
                    return@onPreviewKeyEvent false
                }
                when (ev.key) {
                    Key.Escape -> {
                        onDismiss()
                        true
                    }
                    Key.DirectionDown -> {
                        if (flatRows.isNotEmpty()) {
                            selectedFlatIdx = (selectedFlatIdx + 1).coerceAtMost(flatRows.lastIndex)
                        }
                        true
                    }
                    Key.DirectionUp -> {
                        if (flatRows.isNotEmpty()) {
                            selectedFlatIdx = (selectedFlatIdx - 1).coerceAtLeast(0)
                        }
                        true
                    }
                    Key.Enter, Key.NumPadEnter -> {
                        val chosen = flatRows.getOrNull(selectedFlatIdx)
                        if (chosen != null) {
                            onDismiss()
                            onJumpToHit(chosen.hit.sessionId, chosen.match.seq)
                        } else if (querySync.fieldValue.text.isNotBlank()) {
                            dispatchSearch(query = querySync.fieldValue.text, immediate = true)
                        }
                        true
                    }
                    else -> false
                }
            },
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // ── 1. Spotlight Search Input Header ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = "全文搜索",
                    tint = Everforest.Green,
                    modifier = Modifier.size(19.dp),
                )
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (queryFieldValue.text.isEmpty()) {
                        Text(
                            text = "搜索历史对话内容、提问或工作区（空格分隔多词）…",
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = Everforest.Grey0,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = queryFieldValue,
                        onValueChange = { next ->
                            if (querySync.onLocalValueChange(next)) {
                                dispatchSearch(query = next.text, immediate = false)
                            }
                        },
                        singleLine = true,
                        textStyle = TextStyle(
                            fontSize = 14.sp,
                            lineHeight = 20.sp,
                            color = Everforest.Fg,
                            fontWeight = FontWeight.Normal,
                        ),
                        cursorBrush = SolidColor(Everforest.Green),
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .testTag("desktop_global_search_input"),
                    )
                }

                if (state.searchLoading || state.searchIndexing) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Everforest.Bg2.copy(alpha = 0.72f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            CircularProgressIndicator(
                                color = Everforest.BoldGold,
                                strokeWidth = 1.8.dp,
                                modifier = Modifier.size(12.dp),
                            )
                            Text(
                                text = if (state.searchIndexing && state.searchTotalSessions > 0) {
                                    "索引 ${state.searchIndexedSessions}/${state.searchTotalSessions}"
                                } else {
                                    "检索中"
                                },
                                fontSize = 11.sp,
                                lineHeight = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Everforest.BoldGold,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                } else if (state.searchQuery.isNotBlank() && (state.searchHits.isNotEmpty() || state.searchTotalSessions > 0)) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Everforest.Bg2.copy(alpha = 0.72f),
                    ) {
                        Text(
                            text = if (state.searchHits.isNotEmpty()) {
                                "${state.searchHits.size} 会话 · ${flatRows.size} 条"
                            } else {
                                "0 条命中"
                            },
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = if (state.searchHits.isNotEmpty()) Everforest.Grey2 else Everforest.CommentGrey,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }

                if (queryFieldValue.text.isNotEmpty()) {
                    LeworkIconActionButton(
                        icon = Icons.Rounded.Close,
                        tooltip = "清空搜索词",
                        size = 24.dp,
                        iconSize = 14.dp,
                        idleTint = Everforest.CommentGrey,
                        hoverTint = Everforest.Fg,
                        testTag = "desktop_global_search_clear",
                        onClick = {
                            querySync.applyProgrammaticEdit(TextFieldValue(""))
                            dispatchSearch(query = "", immediate = true)
                            runCatching { focusRequester.requestFocus() }
                        },
                    )
                }

                SearchEscDismissChip(
                    onClick = onDismiss,
                    testTag = "desktop_global_search_close",
                )
            }

            if (state.searchLoading && flatRows.isNotEmpty()) {
                LinearProgressIndicator(
                    color = Everforest.Green,
                    trackColor = Everforest.Bg2,
                    modifier = Modifier.fillMaxWidth().height(1.5.dp),
                )
            } else {
                HorizontalDivider(color = Everforest.Bg2)
            }

            // ── 2. Structured Two-Tier Filter Bar (Zero Wrapping / Zero Clipping) ──
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Everforest.Bg0.copy(alpha = 0.52f))
                    .padding(horizontal = 16.dp, vertical = 9.dp)
                    .testTag("desktop_global_search_filter_bar"),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                // Tier 1: Role Segmented Control (Left) + Scope Toggles & Reset (Right)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = Everforest.BgDim.copy(alpha = 0.78f),
                        border = BorderStroke(1.dp, Everforest.Bg2),
                    ) {
                        Row(
                            modifier = Modifier.padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            SearchRoleSegment(
                                label = "全部消息",
                                selected = state.searchRoleFilter == SearchRoleFilter.ALL,
                                accentColor = Everforest.Green,
                                testTag = "search_filter_role_all",
                                onClick = { dispatchSearch(roleFilter = SearchRoleFilter.ALL) },
                            )
                            SearchRoleSegment(
                                label = "仅我的提问",
                                selected = state.searchRoleFilter == SearchRoleFilter.USER,
                                accentColor = Everforest.Aqua,
                                testTag = "search_filter_role_user",
                                onClick = { dispatchSearch(roleFilter = SearchRoleFilter.USER) },
                            )
                            SearchRoleSegment(
                                label = "仅 AI 回复",
                                selected = state.searchRoleFilter == SearchRoleFilter.ASSISTANT,
                                accentColor = Everforest.Green,
                                testTag = "search_filter_role_assistant",
                                onClick = { dispatchSearch(roleFilter = SearchRoleFilter.ASSISTANT) },
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (activeWorkspacePath != null) {
                            LeworkTooltip(
                                label = "仅当前工作区",
                                subtitle = activeWorkspacePath,
                            ) {
                                SearchScopeToggleChip(
                                    label = "当前工作区",
                                    icon = Icons.Rounded.FolderOpen,
                                    selected = state.searchScopeCurrentWorkspace,
                                    accentColor = Everforest.BoldGold,
                                    testTag = "search_filter_current_ws",
                                    onClick = {
                                        dispatchSearch(scopeCurrentWorkspace = !state.searchScopeCurrentWorkspace)
                                    },
                                )
                            }
                        }

                        LeworkTooltip(
                            label = "包含已归档会话",
                            subtitle = "默认仅搜索未归档的活跃会话",
                        ) {
                            SearchScopeToggleChip(
                                label = "含已归档",
                                icon = Icons.Rounded.Inventory2,
                                selected = state.searchIncludeArchived,
                                accentColor = Everforest.BoldGold,
                                testTag = "search_filter_archived",
                                onClick = {
                                    dispatchSearch(includeArchived = !state.searchIncludeArchived)
                                },
                            )
                        }

                        if (hasAnyCustomFilter) {
                            SearchFilterResetButton(
                                testTag = "search_filter_reset",
                                onClick = {
                                    dispatchSearch(
                                        engineFilter = null,
                                        roleFilter = SearchRoleFilter.ALL,
                                        scopeCurrentWorkspace = false,
                                        includeArchived = false,
                                    )
                                },
                            )
                        }
                    }
                }

                // Tier 2: Engine Filter Strip (hidden when <= 1 engine per UX Principle #2;
                // horizontally scrollable so any number of engines remains accessible without wrapping)
                if (engineOptions.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("desktop_global_search_engine_row"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "引擎",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            softWrap = false,
                        )
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            SearchEngineChip(
                                label = "全部",
                                engineId = null,
                                selected = state.searchEngineFilter == null,
                                accentColor = Everforest.Green,
                                testTag = "search_filter_engine_all",
                                onClick = { dispatchSearch(engineFilter = null) },
                            )
                            for (engId in engineOptions) {
                                SearchEngineChip(
                                    label = shortEngineLabel(engId),
                                    engineId = engId,
                                    selected = state.searchEngineFilter == engId,
                                    accentColor = engineAccentColor(engId),
                                    testTag = "search_filter_engine_$engId",
                                    onClick = {
                                        val nextEng = if (state.searchEngineFilter == engId) null else engId
                                        dispatchSearch(engineFilter = nextEng)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = Everforest.Bg2)

            // ── 3. Main Results / State Body ──
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                when {
                    !state.searchError.isNullOrBlank() -> {
                        SearchErrorState(
                            message = state.searchError.orEmpty(),
                            onRetry = { dispatchSearch(immediate = true) },
                        )
                    }
                    state.searchQuery.isBlank() -> {
                        SearchInitialEmptyState(
                            hasMultipleEngines = engineOptions.size > 1,
                        )
                    }
                    flatRows.isEmpty() && state.searchLoading -> {
                        SearchLoadingState(
                            indexing = state.searchIndexing,
                            indexedSessions = state.searchIndexedSessions,
                            totalSessions = state.searchTotalSessions,
                        )
                    }
                    flatRows.isEmpty() && !state.searchLoading -> {
                        SearchNoResultsState(
                            query = state.searchQuery.trim(),
                            hasNarrowingFilters = hasNarrowingFilters,
                            includeArchived = state.searchIncludeArchived,
                            onResetFilters = {
                                dispatchSearch(
                                    engineFilter = null,
                                    roleFilter = SearchRoleFilter.ALL,
                                    scopeCurrentWorkspace = false,
                                )
                            },
                            onIncludeArchived = {
                                dispatchSearch(includeArchived = true)
                            },
                        )
                    }
                    else -> {
                        LazyColumn(
                            state = listState,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("desktop_global_search_results"),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            itemsIndexed(
                                items = flatRows,
                                key = { idx, row -> "${row.hit.sessionId}_${row.match.seq}_$idx" },
                            ) { idx, row ->
                                val selected = idx == selectedFlatIdx
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    if (row.isFirstInSession) {
                                        if (idx > 0) {
                                            Spacer(Modifier.height(8.dp))
                                        }
                                        val hitHostName = if (state.isMultiHostActive) {
                                            state.hostDisplayNameFor(state.searchHitHostIds[row.hit.sessionId])
                                        } else {
                                            null
                                        }
                                        SearchSessionGroupHeader(
                                            hit = row.hit,
                                            query = state.searchQuery,
                                            nowMs = nowMs,
                                            hostDisplayName = hitHostName,
                                        )
                                    }
                                    SearchHitRowCard(
                                        row = row,
                                        query = state.searchQuery,
                                        nowMs = nowMs,
                                        selected = selected,
                                        onClick = {
                                            onDismiss()
                                            onJumpToHit(row.hit.sessionId, row.match.seq)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            HorizontalDivider(color = Everforest.Bg2)

            // ── 4. Footer Keyboard Hints ──
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Everforest.BgDim.copy(alpha = 0.72f))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SearchFooterKeyHint(keys = "↑↓", label = "选择")
                    SearchFooterKeyHint(keys = "↵", label = "定位原消息")
                    SearchFooterKeyHint(keys = "Esc", label = "关闭")
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    SearchFooterKeyHint(keys = "⇧⌘F", label = "全局搜索")
                    SearchFooterKeyHint(keys = "⌘F", label = "会话内查找")
                }
            }
        }
    }
}

@Composable
private fun SearchEscDismissChip(
    onClick: () -> Unit,
    testTag: String,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    LeworkTooltip(label = "关闭全局搜索", shortcut = "Esc") {
        Surface(
            shape = RoundedCornerShape(6.dp),
            color = if (hovered) Everforest.Bg3 else Everforest.Bg2.copy(alpha = 0.78f),
            border = BorderStroke(1.dp, if (hovered) Everforest.Bg4 else Everforest.Bg3),
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .hoverable(hoverSource)
                .clickable(onClick = onClick)
                .testTag(testTag),
        ) {
            Text(
                text = "ESC",
                fontSize = 10.sp,
                lineHeight = 13.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                color = if (hovered) Everforest.Fg else Everforest.Grey2,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun SearchRoleSegment(
    label: String,
    selected: Boolean,
    accentColor: Color,
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    Surface(
        shape = RoundedCornerShape(6.dp),
        color = when {
            selected -> accentColor.copy(alpha = 0.17f)
            hovered -> Everforest.Bg2.copy(alpha = 0.72f)
            else -> Color.Transparent
        },
        border = if (selected) {
            BorderStroke(1.dp, accentColor.copy(alpha = 0.48f))
        } else {
            null
        },
        modifier = Modifier
            .height(24.dp)
            .clip(RoundedCornerShape(6.dp))
            .hoverable(hoverSource)
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 9.dp),
        ) {
            Text(
                text = label,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    selected -> accentColor
                    hovered -> Everforest.Fg
                    else -> Everforest.Grey2
                },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchScopeToggleChip(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    accentColor: Color,
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = when {
            selected -> accentColor.copy(alpha = 0.16f)
            hovered -> Everforest.Bg2.copy(alpha = 0.85f)
            else -> Everforest.Bg1.copy(alpha = 0.78f)
        },
        border = BorderStroke(
            1.dp,
            when {
                selected -> accentColor.copy(alpha = 0.56f)
                hovered -> Everforest.Bg3
                else -> Everforest.Bg2
            },
        ),
        modifier = Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(7.dp))
            .hoverable(hoverSource)
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = when {
                    selected -> accentColor
                    hovered -> Everforest.Fg
                    else -> Everforest.CommentGrey
                },
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    selected -> accentColor
                    hovered -> Everforest.Fg
                    else -> Everforest.Grey2
                },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchEngineChip(
    label: String,
    engineId: String?,
    selected: Boolean,
    accentColor: Color,
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    Surface(
        shape = RoundedCornerShape(7.dp),
        color = when {
            selected -> accentColor.copy(alpha = 0.16f)
            hovered -> Everforest.Bg2.copy(alpha = 0.85f)
            else -> Everforest.Bg1.copy(alpha = 0.65f)
        },
        border = BorderStroke(
            1.dp,
            when {
                selected -> accentColor.copy(alpha = 0.56f)
                hovered -> Everforest.Bg3
                else -> Everforest.Bg2
            },
        ),
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(7.dp))
            .hoverable(hoverSource)
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            if (engineId != null) {
                EngineGlyphIcon(
                    engineId = engineId,
                    size = 12.5.dp,
                )
            }
            Text(
                text = label,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    selected -> accentColor
                    hovered -> Everforest.Fg
                    else -> Everforest.Grey2
                },
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchFilterResetButton(
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    LeworkTooltip(label = "重置全部筛选条件") {
        Surface(
            shape = RoundedCornerShape(7.dp),
            color = if (hovered) Everforest.Bg2 else Color.Transparent,
            modifier = Modifier
                .height(28.dp)
                .clip(RoundedCornerShape(7.dp))
                .hoverable(hoverSource)
                .clickable(onClick = onClick)
                .testTag(testTag),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Refresh,
                    contentDescription = "重置筛选",
                    tint = if (hovered) Everforest.Fg else Everforest.CommentGrey,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = "重置",
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = if (hovered) Everforest.Fg else Everforest.CommentGrey,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun SearchInitialEmptyState(
    hasMultipleEngines: Boolean,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Everforest.Bg2.copy(alpha = 0.6f),
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier.size(46.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.History,
                    contentDescription = null,
                    tint = Everforest.Green,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = "跨引擎全文检索历史对话",
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold,
            color = Everforest.HeadingWarm,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "输入任意关键词或空格分隔多词，命中后直达并高亮原消息",
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = Everforest.Grey1,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SearchHintPill(title = "多词组合", detail = "空格分隔缩小范围")
            SearchHintPill(title = "按角色筛选", detail = "仅提问或 AI 回复")
            SearchHintPill(
                title = if (hasMultipleEngines) "跨引擎检索" else "精准跳转",
                detail = if (hasMultipleEngines) "统一检索全部引擎" else "自动定位并高亮",
            )
        }
    }
}

@Composable
private fun SearchHintPill(
    title: String,
    detail: String,
) {
    Surface(
        shape = RoundedCornerShape(9.dp),
        color = Everforest.Bg0.copy(alpha = 0.58f),
        border = BorderStroke(1.dp, Everforest.Bg2),
    ) {
        Column(
            modifier = Modifier
                .widthIn(min = 122.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.Medium,
                color = Everforest.Fg,
                maxLines = 1,
                softWrap = false,
            )
            Text(
                text = detail,
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                color = Everforest.CommentGrey,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchLoadingState(
    indexing: Boolean,
    indexedSessions: Int,
    totalSessions: Int,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator(
            color = Everforest.Green,
            strokeWidth = 2.2.dp,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "正在检索历史对话…",
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Fg,
        )
        if (indexing && totalSessions > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                text = "正在建立索引（$indexedSessions / $totalSessions 个会话）",
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
                color = Everforest.BoldGold,
            )
        }
    }
}

@Composable
private fun SearchNoResultsState(
    query: String,
    hasNarrowingFilters: Boolean,
    includeArchived: Boolean,
    onResetFilters: () -> Unit,
    onIncludeArchived: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 28.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Everforest.Bg2.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, Everforest.Bg3),
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Search,
                    contentDescription = null,
                    tint = Everforest.CommentGrey,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = "未找到包含「$query」的历史消息",
            fontSize = 13.5.sp,
            lineHeight = 19.sp,
            fontWeight = FontWeight.Medium,
            color = Everforest.Fg,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = when {
                hasNarrowingFilters && !includeArchived -> "当前筛选范围较窄，可清除筛选或纳入已归档会话重试"
                hasNarrowingFilters -> "当前筛选条件可能过滤了匹配结果，可尝试清除筛选"
                !includeArchived -> "可尝试缩短关键词，或纳入已归档会话一起检索"
                else -> "可尝试减少关键词、更换同义词或检查拼写"
            },
            fontSize = 11.5.sp,
            lineHeight = 16.sp,
            color = Everforest.CommentGrey,
            textAlign = TextAlign.Center,
        )
        if (hasNarrowingFilters || !includeArchived) {
            Spacer(Modifier.height(14.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasNarrowingFilters) {
                    SearchInlineActionButton(
                        label = "清除筛选条件",
                        icon = Icons.Rounded.Refresh,
                        accentColor = Everforest.Green,
                        testTag = "search_empty_reset_filters",
                        onClick = onResetFilters,
                    )
                }
                if (!includeArchived) {
                    SearchInlineActionButton(
                        label = "包含已归档重试",
                        icon = Icons.Rounded.Inventory2,
                        accentColor = Everforest.BoldGold,
                        testTag = "search_empty_include_archived",
                        onClick = onIncludeArchived,
                    )
                }
            }
        }
    }
}

@Composable
private fun SearchErrorState(
    message: String,
    onRetry: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Everforest.BgRed.copy(alpha = 0.65f),
            border = BorderStroke(1.dp, Everforest.Red.copy(alpha = 0.45f)),
            modifier = Modifier.size(44.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = Everforest.Red,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            text = message,
            fontSize = 12.5.sp,
            lineHeight = 18.sp,
            color = Everforest.SoftRed,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        SearchInlineActionButton(
            label = "重新检索",
            icon = Icons.Rounded.Refresh,
            accentColor = Everforest.Green,
            testTag = "desktop_global_search_retry",
            onClick = onRetry,
        )
    }
}

@Composable
private fun SearchInlineActionButton(
    label: String,
    icon: ImageVector,
    accentColor: Color,
    testTag: String,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()

    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (hovered) accentColor.copy(alpha = 0.22f) else accentColor.copy(alpha = 0.13f),
        border = BorderStroke(1.dp, accentColor.copy(alpha = if (hovered) 0.7f else 0.45f)),
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .hoverable(hoverSource)
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accentColor,
                modifier = Modifier.size(13.dp),
            )
            Text(
                text = label,
                fontSize = 11.5.sp,
                lineHeight = 15.sp,
                fontWeight = FontWeight.Medium,
                color = accentColor,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchHitRowCard(
    row: FlattenedSearchRow,
    query: String,
    nowMs: Long,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val isUser = row.match.role == SearchMatchRole.USER

    Surface(
        shape = RoundedCornerShape(9.dp),
        color = when {
            selected -> Everforest.BgGreen.copy(alpha = 0.8f)
            hovered -> Everforest.Bg2.copy(alpha = 0.72f)
            else -> Everforest.Bg0.copy(alpha = 0.65f)
        },
        border = BorderStroke(
            1.dp,
            when {
                selected -> Everforest.Green.copy(alpha = 0.62f)
                hovered -> Everforest.Bg3
                else -> Everforest.Bg2
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp)
            .clip(RoundedCornerShape(9.dp))
            .hoverable(hoverSource)
            .clickable(onClick = onClick)
            .testTag("search_hit_${row.hit.sessionId}_${row.match.seq}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .width(2.5.dp)
                    .height(14.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (selected) Everforest.Green else Color.Transparent),
            )
            Surface(
                shape = RoundedCornerShape(5.dp),
                color = if (isUser) {
                    Everforest.Aqua.copy(alpha = 0.16f)
                } else {
                    Everforest.Green.copy(alpha = 0.14f)
                },
                modifier = Modifier
                    .padding(top = 0.5.dp)
                    .widthIn(min = 24.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = if (isUser) "我" else "AI",
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isUser) Everforest.Aqua else Everforest.Green,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Text(
                text = buildHighlightedSearchText(
                    text = row.match.snippet,
                    query = query,
                ),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = Everforest.Fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                modifier = Modifier.padding(top = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (row.match.ts > 0L) {
                    Text(
                        text = formatSearchShortTime(row.match.ts, nowMs),
                        fontSize = 10.5.sp,
                        lineHeight = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                if (selected) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Everforest.Green.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, Everforest.Green.copy(alpha = 0.4f)),
                    ) {
                        Text(
                            text = "↵",
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = Everforest.Green,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(horizontal = 4.5.dp, vertical = 1.5.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchSessionGroupHeader(
    hit: SessionSearchHit,
    query: String,
    nowMs: Long,
    hostDisplayName: String? = null,
) {
    val wsShort = projectDirectoryShortLabel(hit.cwd, emptyFallback = hit.cwd)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 2.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            EngineGlyphIcon(engineId = hit.engineId, size = 15.dp)
            if (!hostDisplayName.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.Bg2,
                ) {
                    Text(
                        text = hostDisplayName,
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp,
                        color = Everforest.Aqua,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 84.dp)
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = buildHighlightedSearchText(hit.title.ifBlank { "未命名会话" }, query),
                fontSize = 12.5.sp,
                lineHeight = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.HeadingWarm,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (hit.archived == true) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.Bg2,
                ) {
                    Text(
                        text = "已归档",
                        fontSize = 9.5.sp,
                        lineHeight = 13.sp,
                        color = Everforest.CommentGrey,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (wsShort.isNotBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = null,
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = buildHighlightedSearchText(wsShort, query),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = Everforest.Grey0,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 120.dp),
                    )
                }
            }
            if (hit.matchCount > 1) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = Everforest.BoldGold.copy(alpha = 0.14f),
                ) {
                    Text(
                        text = "${hit.matchCount} 处",
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Everforest.BoldGold,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                text = formatSearchShortTime(hit.updatedAt, nowMs),
                fontSize = 10.5.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.CommentGrey,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun SearchFooterKeyHint(
    keys: String,
    label: String,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(4.dp),
            color = Everforest.Bg2.copy(alpha = 0.85f),
            border = BorderStroke(1.dp, Everforest.Bg3),
        ) {
            Text(
                text = keys,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                fontFamily = FontFamily.Monospace,
                color = Everforest.Grey2,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Text(
            text = label,
            fontSize = 11.sp,
            lineHeight = 14.sp,
            color = Everforest.CommentGrey,
            maxLines = 1,
            softWrap = false,
        )
    }
}

internal fun buildHighlightedSearchText(
    text: String,
    query: String,
): AnnotatedString = highlightPlainTextForSearch(
    text = text,
    query = query,
    primary = true,
)

private fun formatSearchShortTime(tsMs: Long, nowMs: Long): String {
    if (tsMs <= 0L) return ""
    val p = localDateTimeParts(tsMs)
    val nowP = localDateTimeParts(nowMs)
    val hh = p.hour.toString().padStart(2, '0')
    val mm = p.minute.toString().padStart(2, '0')
    return if (p.year == nowP.year && p.month == nowP.month && p.day == nowP.day) {
        "$hh:$mm"
    } else if (p.year == nowP.year) {
        "${p.month.toString().padStart(2, '0')}-${p.day.toString().padStart(2, '0')} $hh:$mm"
    } else {
        "${p.year}-${p.month.toString().padStart(2, '0')}-${p.day.toString().padStart(2, '0')}"
    }
}
