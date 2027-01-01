package dev.lework.ui.desktop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupPositionProvider
import dev.lework.platform.copyTextToClipboard
import dev.lework.ui.Everforest
import dev.lework.ui.MarkdownTableCopyFormat
import dev.lework.ui.MdBlock
import dev.lework.ui.copyMarkdownTable
import dev.lework.ui.formatMarkdownBlockAsMarkdown
import dev.lework.ui.formatQuoteAsPlainText
import dev.lework.ui.formatTableRowAsTsv
import dev.lework.ui.normalizedTableColumnCount
import dev.lework.ui.stripInlineMarkdownToPlainText
import kotlinx.coroutines.delay

internal sealed interface LeworkContextMenuEntry {
    data class Action(
        val id: String,
        val label: String,
        val shortcut: String? = null,
        val icon: ImageVector? = null,
        val accent: Boolean = false,
        val destructive: Boolean = false,
        val enabled: Boolean = true,
        /** Optional capability check, evaluated only while this specific menu is on screen. */
        val availableOnOpen: (suspend () -> Boolean)? = null,
        val onClick: () -> Unit,
    ) : LeworkContextMenuEntry

    data object Divider : LeworkContextMenuEntry

    data class SectionHeader(val title: String) : LeworkContextMenuEntry
}

/**
 * Lightweight, non-blocking copy confirmation toast controller shared across context menus,
 * keyboard copy shortcuts (`⌘C` / `⇧⌘C`), and block copy actions.
 */
internal class CopyFeedbackController {
    var message by mutableStateOf<String?>(null)
        private set
    var nonce by mutableIntStateOf(0)
        private set

    fun showCopied(label: String = "已复制") {
        message = label
        nonce++
    }

    fun clear() {
        message = null
    }
}

internal val LocalCopyFeedbackController = compositionLocalOf<CopyFeedbackController?> { null }

@Composable
internal fun CopyFeedbackToastOverlay(
    controller: CopyFeedbackController,
    modifier: Modifier = Modifier,
) {
    val activeMessage = controller.message
    val activeNonce = controller.nonce
    LaunchedEffect(activeNonce, activeMessage) {
        if (activeMessage != null) {
            delay(1_600L)
            if (controller.nonce == activeNonce) {
                controller.clear()
            }
        }
    }

    AnimatedVisibility(
        visible = activeMessage != null,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
        modifier = modifier,
    ) {
        val text = activeMessage.orEmpty()
        Surface(
            shape = RoundedCornerShape(999.dp),
            color = Everforest.Bg2,
            border = BorderStroke(1.dp, Everforest.SoftSage.copy(alpha = 0.55f)),
            shadowElevation = 10.dp,
            modifier = Modifier.testTag("copy_feedback_toast"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = Everforest.SoftSage,
                    modifier = Modifier.size(13.5.dp),
                )
                Text(
                    text = text,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.BoldFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Markdown Block Context Hit-Test Registry (Tables, Cells, Code, Math, Mermaid, Quotes)
// ---------------------------------------------------------------------------

internal sealed interface MarkdownContextTarget {
    val priority: Int

    data class Table(val table: MdBlock.Table) : MarkdownContextTarget {
        override val priority: Int = 10
    }

    data class TableCell(
        val table: MdBlock.Table,
        val rowIndex: Int, // 0 = header, 1..N = body rows
        val colIndex: Int,
        val rawCellText: String,
    ) : MarkdownContextTarget {
        override val priority: Int = 20
    }

    data class CodeBlock(
        val lang: String,
        val code: String,
    ) : MarkdownContextTarget {
        override val priority: Int = 15
    }

    data class MathBlock(val latex: String) : MarkdownContextTarget {
        override val priority: Int = 15
    }

    data class MermaidDiagram(val code: String) : MarkdownContextTarget {
        override val priority: Int = 15
    }

    data class QuoteBlock(val quote: MdBlock.Quote) : MarkdownContextTarget {
        override val priority: Int = 10
    }
}

internal class MarkdownContextTargetRegistry {
    private class Entry(
        var target: MarkdownContextTarget,
        var coords: LayoutCoordinates? = null,
    )

    private val entries = LinkedHashMap<Any, Entry>()

    fun update(key: Any, target: MarkdownContextTarget, coords: LayoutCoordinates?) {
        val existing = entries[key]
        if (existing != null) {
            existing.target = target
            existing.coords = coords
        } else {
            entries[key] = Entry(target = target, coords = coords)
        }
    }

    fun unregister(key: Any) {
        entries.remove(key)
    }

    fun hitTest(rootOffset: Offset): MarkdownContextTarget? {
        var best: MarkdownContextTarget? = null
        var bestArea = Float.MAX_VALUE
        for (entry in entries.values) {
            val coords = entry.coords ?: continue
            if (!coords.isAttached) continue
            val bounds: Rect = runCatching { coords.boundsInRoot() }.getOrNull() ?: continue
            if (bounds.contains(rootOffset)) {
                val area = bounds.width * bounds.height
                val currentBest = best
                if (currentBest == null ||
                    entry.target.priority > currentBest.priority ||
                    (entry.target.priority == currentBest.priority && area < bestArea)
                ) {
                    best = entry.target
                    bestArea = area
                }
            }
        }
        return best
    }
}

internal val LocalMarkdownContextTargetRegistry =
    compositionLocalOf<MarkdownContextTargetRegistry?> { null }

@Composable
internal fun Modifier.registerMarkdownContextTarget(
    target: MarkdownContextTarget,
): Modifier {
    val registry = LocalMarkdownContextTargetRegistry.current ?: return this
    val token = remember { Any() }
    val latestTarget by rememberUpdatedState(target)
    var latestCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    DisposableEffect(registry, token) {
        onDispose { registry.unregister(token) }
    }
    SideEffect {
        val coords = latestCoords
        if (coords != null && coords.isAttached) {
            registry.update(token, latestTarget, coords)
        }
    }
    return this.onGloballyPositioned { coords ->
        latestCoords = coords
        registry.update(token, latestTarget, coords)
    }
}

internal fun buildContextMenuEntriesForTarget(
    target: MarkdownContextTarget,
    onFeedback: (String) -> Unit,
): List<LeworkContextMenuEntry> = when (target) {
    is MarkdownContextTarget.Table -> buildTableContextMenuEntries(
        table = target.table,
        rowIndex = null,
        rawCellText = null,
        onFeedback = onFeedback,
    )
    is MarkdownContextTarget.TableCell -> buildTableContextMenuEntries(
        table = target.table,
        rowIndex = target.rowIndex,
        rawCellText = target.rawCellText,
        onFeedback = onFeedback,
    )
    is MarkdownContextTarget.CodeBlock -> listOf(
        LeworkContextMenuEntry.Action(
            id = "copy_code_raw",
            label = "复制代码",
            icon = Icons.Rounded.ContentCopy,
            onClick = {
                if (copyTextToClipboard(target.code)) {
                    onFeedback("已复制代码")
                }
            },
        ),
        LeworkContextMenuEntry.Action(
            id = "copy_code_markdown",
            label = "复制为 Markdown 代码块",
            icon = Icons.Rounded.Code,
            onClick = {
                val md = formatMarkdownBlockAsMarkdown(MdBlock.CodeFence(target.lang, target.code))
                if (copyTextToClipboard(md)) {
                    onFeedback("已复制 Markdown 代码块")
                }
            },
        ),
    )
    is MarkdownContextTarget.MathBlock -> listOf(
        LeworkContextMenuEntry.Action(
            id = "copy_math_latex",
            label = "复制 LaTeX 源码",
            icon = Icons.Rounded.Functions,
            onClick = {
                if (copyTextToClipboard(target.latex)) {
                    onFeedback("已复制 LaTeX 源码")
                }
            },
        ),
        LeworkContextMenuEntry.Action(
            id = "copy_math_markdown",
            label = "复制为 Markdown 公式块",
            icon = Icons.Rounded.Code,
            onClick = {
                if (copyTextToClipboard("$$\n${target.latex}\n$$")) {
                    onFeedback("已复制 Markdown 公式块")
                }
            },
        ),
    )
    is MarkdownContextTarget.MermaidDiagram -> listOf(
        LeworkContextMenuEntry.Action(
            id = "copy_mermaid_source",
            label = "复制 Mermaid 源码",
            icon = Icons.Rounded.AccountTree,
            onClick = {
                if (copyTextToClipboard(target.code)) {
                    onFeedback("已复制 Mermaid 源码")
                }
            },
        ),
        LeworkContextMenuEntry.Action(
            id = "copy_mermaid_markdown",
            label = "复制为 Markdown 图表块",
            icon = Icons.Rounded.Code,
            onClick = {
                if (copyTextToClipboard("```mermaid\n${target.code}\n```")) {
                    onFeedback("已复制 Markdown 图表块")
                }
            },
        ),
    )
    is MarkdownContextTarget.QuoteBlock -> listOf(
        LeworkContextMenuEntry.Action(
            id = "copy_quote_plain",
            label = "复制引用内容",
            icon = Icons.Rounded.FormatQuote,
            onClick = {
                if (copyTextToClipboard(formatQuoteAsPlainText(target.quote))) {
                    onFeedback("已复制引用内容")
                }
            },
        ),
        LeworkContextMenuEntry.Action(
            id = "copy_quote_markdown",
            label = "复制为 Markdown 引用",
            icon = Icons.Rounded.Code,
            onClick = {
                if (copyTextToClipboard(formatMarkdownBlockAsMarkdown(target.quote))) {
                    onFeedback("已复制 Markdown 引用")
                }
            },
        ),
    )
}

private fun buildTableContextMenuEntries(
    table: MdBlock.Table,
    rowIndex: Int?,
    rawCellText: String?,
    onFeedback: (String) -> Unit,
): List<LeworkContextMenuEntry> = buildList {
    add(
        LeworkContextMenuEntry.Action(
            id = "copy_table_universal",
            label = "复制表格（Excel / 飞书）",
            icon = Icons.Rounded.TableChart,
            onClick = {
                if (copyMarkdownTable(table, MarkdownTableCopyFormat.UNIVERSAL)) {
                    onFeedback(MarkdownTableCopyFormat.UNIVERSAL.toastLabel)
                }
            },
        ),
    )
    add(
        LeworkContextMenuEntry.Action(
            id = "copy_table_markdown",
            label = "复制表格为 Markdown",
            icon = Icons.Rounded.Code,
            onClick = {
                if (copyMarkdownTable(table, MarkdownTableCopyFormat.MARKDOWN)) {
                    onFeedback(MarkdownTableCopyFormat.MARKDOWN.toastLabel)
                }
            },
        ),
    )
    add(
        LeworkContextMenuEntry.Action(
            id = "copy_table_csv",
            label = "复制表格为 CSV",
            icon = Icons.Rounded.GridOn,
            onClick = {
                if (copyMarkdownTable(table, MarkdownTableCopyFormat.CSV)) {
                    onFeedback(MarkdownTableCopyFormat.CSV.toastLabel)
                }
            },
        ),
    )
    if (rowIndex != null) {
        val rowCells = if (rowIndex == 0) table.headers else table.rows.getOrNull(rowIndex - 1)
        val plainCell = rawCellText?.let(::stripInlineMarkdownToPlainText)?.trim().orEmpty()
        if (rowCells != null || plainCell.isNotEmpty()) {
            add(LeworkContextMenuEntry.Divider)
        }
        if (rowCells != null) {
            val colCount = normalizedTableColumnCount(table)
            add(
                LeworkContextMenuEntry.Action(
                    id = "copy_table_row",
                    label = if (rowIndex == 0) "复制表头行" else "复制当前行",
                    icon = Icons.Rounded.ViewStream,
                    onClick = {
                        if (copyTextToClipboard(formatTableRowAsTsv(rowCells, colCount))) {
                            onFeedback(if (rowIndex == 0) "已复制表头行" else "已复制当前行")
                        }
                    },
                ),
            )
        }
        if (plainCell.isNotEmpty()) {
            add(
                LeworkContextMenuEntry.Action(
                    id = "copy_table_cell",
                    label = "复制单元格内容",
                    icon = Icons.Rounded.ContentCopy,
                    onClick = {
                        if (copyTextToClipboard(plainCell)) {
                            onFeedback("已复制单元格")
                        }
                    },
                ),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Everforest Dark Context Menu Surface (Shared Visual Component)
// ---------------------------------------------------------------------------

internal class CursorContextMenuPositionProvider(
    private val anchorInParent: IntOffset,
    private val marginPx: Int = 8,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val desiredX = anchorBounds.left + anchorInParent.x + 2
        val desiredY = anchorBounds.top + anchorInParent.y + 2
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val maxY = (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx)
        val x = if (desiredX > maxX && anchorBounds.left + anchorInParent.x - popupContentSize.width >= marginPx) {
            anchorBounds.left + anchorInParent.x - popupContentSize.width - 2
        } else {
            desiredX.coerceIn(marginPx, maxX)
        }
        val y = if (desiredY > maxY && anchorBounds.top + anchorInParent.y - popupContentSize.height >= marginPx) {
            anchorBounds.top + anchorInParent.y - popupContentSize.height - 2
        } else {
            desiredY.coerceIn(marginPx, maxY)
        }
        return IntOffset(x, y)
    }
}

@Composable
internal fun LeworkContextMenuEntry.Action.availabilityInMenu(): Boolean? {
    val check = availableOnOpen ?: return true
    // null is pending. A new target must not reuse the previous message's confirmed action.
    return key(check) { produceState<Boolean?>(null) { value = check() }.value }
}

@Composable
internal fun EverforestContextMenuPopupContent(
    entries: List<LeworkContextMenuEntry>,
    onDismiss: () -> Unit,
) {
    var pending = false
    val visible = entries.filter { entry ->
        if (entry !is LeworkContextMenuEntry.Action) true else {
            val available = entry.availabilityInMenu()
            if (available == null) pending = true
            available == true
        }
    }
    val sanitized = sanitizeMenuEntries(visible).ifEmpty {
        if (pending) listOf(LeworkContextMenuEntry.SectionHeader("正在确认消息操作…")) else emptyList()
    }
    if (sanitized.isEmpty()) {
        LaunchedEffect(entries) { onDismiss() }
        return
    }
    val actions = remember(sanitized) { sanitized.filterIsInstance<LeworkContextMenuEntry.Action>().filter { it.enabled } }
    var focusedActionId by remember(entries) { mutableStateOf<String?>(null) }
    val focusedIndex = actions.indexOfFirst { it.id == focusedActionId }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Bg3),
        shadowElevation = 16.dp,
        modifier = Modifier
            .widthIn(min = 196.dp, max = 300.dp)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.key) {
                    Key.Escape -> {
                        onDismiss()
                        true
                    }
                    Key.DirectionDown -> {
                        if (actions.isNotEmpty()) focusedActionId = actions[(focusedIndex + 1) % actions.size].id
                        true
                    }
                    Key.DirectionUp -> {
                        if (actions.isNotEmpty()) focusedActionId = actions[if (focusedIndex <= 0) actions.lastIndex else focusedIndex - 1].id
                        true
                    }
                    Key.Enter, Key.NumPadEnter -> {
                        val target = actions.getOrNull(focusedIndex)
                        if (target != null) {
                            onDismiss()
                            target.onClick()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
            .testTag("everforest_context_menu"),
    ) {
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .padding(5.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            sanitized.forEach { entry ->
                when (entry) {
                    LeworkContextMenuEntry.Divider -> {
                        HorizontalDivider(
                            color = Everforest.Bg2,
                            thickness = 0.8.dp,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                    is LeworkContextMenuEntry.SectionHeader -> {
                        Text(
                            text = entry.title,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = Everforest.CommentGrey,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                        )
                    }
                    is LeworkContextMenuEntry.Action -> {
                        EverforestContextMenuRow(
                            action = entry,
                            keyboardFocused = entry.id == focusedActionId,
                            onActivate = {
                                onDismiss()
                                entry.onClick()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EverforestContextMenuRow(
    action: LeworkContextMenuEntry.Action,
    keyboardFocused: Boolean,
    onActivate: () -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val highlighted = action.enabled && (hovered || keyboardFocused)

    val rowBg = when {
        !action.enabled -> Color.Transparent
        highlighted && action.destructive -> Everforest.BgRed
        highlighted && action.accent -> Everforest.Green.copy(alpha = 0.20f)
        highlighted -> Everforest.Bg2
        else -> Color.Transparent
    }
    val labelColor = when {
        !action.enabled -> Everforest.CommentGrey.copy(alpha = 0.55f)
        action.destructive -> Everforest.SoftRed
        action.accent && highlighted -> Everforest.CodeGreen
        action.accent -> Everforest.Green
        highlighted -> Everforest.BoldFg
        else -> Everforest.Fg
    }
    val iconTint = when {
        !action.enabled -> Everforest.CommentGrey.copy(alpha = 0.45f)
        action.destructive -> Everforest.SoftRed
        action.accent -> Everforest.Green
        highlighted -> Everforest.BoldGold
        else -> Everforest.Grey2
    }
    val shortcutColor = when {
        !action.enabled -> Everforest.CommentGrey.copy(alpha = 0.4f)
        highlighted -> Everforest.Grey2
        else -> Everforest.CommentGrey
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(rowBg)
            .hoverable(interactionSource = interactionSource, enabled = action.enabled)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = action.enabled,
                onClick = onActivate,
            )
            .padding(horizontal = 9.dp, vertical = 6.dp)
            .testTag("context_menu_item_${action.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (action.icon != null) {
            Icon(
                imageVector = action.icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(14.5.dp),
            )
        }
        Text(
            text = action.label,
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = if (action.accent) FontWeight.Medium else FontWeight.Normal,
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = true),
        )
        if (!action.shortcut.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = action.shortcut,
                fontSize = 11.sp,
                lineHeight = 14.sp,
                fontFamily = FontFamily.Monospace,
                color = shortcutColor,
                maxLines = 1,
            )
        }
    }
}

internal fun sanitizeMenuEntries(entries: List<LeworkContextMenuEntry>): List<LeworkContextMenuEntry> {
    val out = mutableListOf<LeworkContextMenuEntry>()
    for (entry in entries) {
        if (entry is LeworkContextMenuEntry.Divider && (out.isEmpty() || out.last() is LeworkContextMenuEntry.Divider)) {
            continue
        }
        out.add(entry)
    }
    while (out.isNotEmpty() && out.last() is LeworkContextMenuEntry.Divider) {
        out.removeAt(out.lastIndex)
    }
    return out
}

internal expect fun desktopPrimaryShortcutSymbol(): String

@Composable
internal expect fun ProvideEverforestContextMenu(
    content: @Composable () -> Unit,
)

@Composable
internal expect fun LeworkDesktopContextMenuHost(
    modifier: Modifier = Modifier,
    entriesProvider: (rootOffset: Offset) -> List<LeworkContextMenuEntry>,
    content: @Composable () -> Unit,
)
