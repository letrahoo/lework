@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)

package dev.lework.ui.desktop

import androidx.compose.foundation.ContextMenuArea
import androidx.compose.foundation.ContextMenuItem
import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.foundation.LocalContextMenuRepresentation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.foundation.text.TextContextMenu
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalLocalization
import androidx.compose.ui.platform.PlatformLocalization
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import dev.lework.platform.copyTextToClipboard
import dev.lework.platform.createPlainTextClipEntry
import dev.lework.ui.INLINE_CODE_THIN_SPACE
import dev.lework.ui.cleanInlineCopyText
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val IsMacOsDesktop: Boolean by lazy {
    System.getProperty("os.name").orEmpty().lowercase().contains("mac")
}

internal actual fun desktopPrimaryShortcutSymbol(): String =
    if (IsMacOsDesktop) "⌘" else "Ctrl+"

private val LocalLastSecondaryClickRootOffset =
    compositionLocalOf<MutableState<Offset?>> { mutableStateOf(null) }

private object EverforestPlatformLocalization : PlatformLocalization {
    override val copy: String = "复制"
    override val cut: String = "剪切"
    override val paste: String = "粘贴"
    override val selectAll: String = "全选"
}

private class RichContextMenuItem(
    val entry: LeworkContextMenuEntry,
    label: String = (entry as? LeworkContextMenuEntry.Action)?.label.orEmpty(),
    onClick: () -> Unit = (entry as? LeworkContextMenuEntry.Action)?.onClick ?: {},
) : ContextMenuItem(label = label, onClick = onClick)

private fun ContextMenuItem.toLeworkEntry(modKey: String): LeworkContextMenuEntry {
    if (this is RichContextMenuItem) return entry
    val normalized = label.trim()
    return when (normalized) {
        "复制", "Copy" -> LeworkContextMenuEntry.Action(
            id = "copy",
            label = "复制",
            shortcut = "${modKey}C",
            icon = Icons.Rounded.ContentCopy,
            accent = true,
            onClick = onClick,
        )
        "剪切", "Cut" -> LeworkContextMenuEntry.Action(
            id = "cut",
            label = "剪切",
            shortcut = "${modKey}X",
            icon = Icons.Rounded.ContentCut,
            onClick = onClick,
        )
        "粘贴", "Paste" -> LeworkContextMenuEntry.Action(
            id = "paste",
            label = "粘贴",
            shortcut = "${modKey}V",
            icon = Icons.Rounded.ContentPaste,
            onClick = onClick,
        )
        "全选", "Select All" -> LeworkContextMenuEntry.Action(
            id = "select_all",
            label = "全选",
            shortcut = "${modKey}A",
            icon = Icons.Rounded.SelectAll,
            onClick = onClick,
        )
        else -> LeworkContextMenuEntry.Action(
            id = "item_${normalized.hashCode()}",
            label = normalized,
            onClick = onClick,
        )
    }
}

private object EverforestContextMenuRepresentation : ContextMenuRepresentation {
    @Composable
    override fun Representation(
        state: ContextMenuState,
        items: () -> List<ContextMenuItem>,
    ) {
        val status = state.status
        if (status !is ContextMenuState.Status.Open) return

        val modKey = remember { desktopPrimaryShortcutSymbol() }
        val entries = remember(status, items) {
            items().map { it.toLeworkEntry(modKey) }
        }
        val sanitized = remember(entries) { sanitizeMenuEntries(entries) }
        if (sanitized.isEmpty()) {
            LaunchedEffect(status) {
                state.status = ContextMenuState.Status.Closed
            }
            return
        }

        val anchorOffset = IntOffset(
            x = status.rect.left.roundToInt(),
            y = status.rect.top.roundToInt(),
        )

        DisableSelection {
            Popup(
                popupPositionProvider = CursorContextMenuPositionProvider(anchorOffset),
                onDismissRequest = { state.status = ContextMenuState.Status.Closed },
                properties = PopupProperties(focusable = true),
            ) {
                EverforestContextMenuPopupContent(
                    entries = sanitized,
                    onDismiss = { state.status = ContextMenuState.Status.Closed },
                )
            }
        }
    }
}

private object EverforestTextContextMenu : TextContextMenu {
    @Composable
    override fun Area(
        textManager: TextContextMenu.TextManager,
        state: ContextMenuState,
        content: @Composable () -> Unit,
    ) {
        val localization = LocalLocalization.current
        val targetRegistry = LocalMarkdownContextTargetRegistry.current
        val copyFeedback = LocalCopyFeedbackController.current
        val lastClickState = LocalLastSecondaryClickRootOffset.current
        val clipboard = LocalClipboard.current
        val scope = rememberCoroutineScope()
        val modKey = remember { desktopPrimaryShortcutSymbol() }

        val itemsProvider = remember(textManager, localization, targetRegistry, copyFeedback, lastClickState, clipboard, scope) {
            {
                buildList<ContextMenuItem> {
                    textManager.cut?.let { cutAction ->
                        add(
                            RichContextMenuItem(
                                entry = LeworkContextMenuEntry.Action(
                                    id = "cut",
                                    label = localization.cut,
                                    shortcut = "${modKey}X",
                                    icon = Icons.Rounded.ContentCut,
                                    onClick = cutAction,
                                ),
                            ),
                        )
                    }
                    textManager.copy?.let { copyAction ->
                        add(
                            RichContextMenuItem(
                                entry = LeworkContextMenuEntry.Action(
                                    id = "copy",
                                    label = localization.copy,
                                    shortcut = "${modKey}C",
                                    icon = Icons.Rounded.ContentCopy,
                                    accent = true,
                                    onClick = {
                                        val selected = textManager.selectedText.text
                                        if (selected.indexOf(INLINE_CODE_THIN_SPACE) >= 0) {
                                            val cleaned = cleanInlineCopyText(selected)
                                            copyTextToClipboard(cleaned)
                                            createPlainTextClipEntry(cleaned)?.let { entry ->
                                                scope.launch {
                                                    runCatching { clipboard.setClipEntry(entry) }
                                                }
                                            }
                                        } else {
                                            copyAction()
                                        }
                                        copyFeedback?.showCopied("已复制")
                                    },
                                ),
                            ),
                        )
                    }
                    textManager.paste?.let { pasteAction ->
                        add(
                            RichContextMenuItem(
                                entry = LeworkContextMenuEntry.Action(
                                    id = "paste",
                                    label = localization.paste,
                                    shortcut = "${modKey}V",
                                    icon = Icons.Rounded.ContentPaste,
                                    onClick = pasteAction,
                                ),
                            ),
                        )
                    }
                    textManager.selectAll?.let { selectAllAction ->
                        add(
                            RichContextMenuItem(
                                entry = LeworkContextMenuEntry.Action(
                                    id = "select_all",
                                    label = localization.selectAll,
                                    shortcut = "${modKey}A",
                                    icon = Icons.Rounded.SelectAll,
                                    onClick = selectAllAction,
                                ),
                            ),
                        )
                    }

                    // For read-only Markdown / code regions (not editable TextFields), enrich the
                    // context menu with block-aware table/cell/code/math/mermaid/quote actions.
                    if (textManager.paste == null) {
                        val hitOffset = lastClickState.value
                        val target = if (hitOffset != null) targetRegistry?.hitTest(hitOffset) else null
                        if (target != null) {
                            val blockEntries = buildContextMenuEntriesForTarget(target) { toast ->
                                copyFeedback?.showCopied(toast)
                            }
                            if (blockEntries.isNotEmpty()) {
                                if (isNotEmpty()) {
                                    add(RichContextMenuItem(LeworkContextMenuEntry.Divider))
                                }
                                for (entry in blockEntries) {
                                    add(RichContextMenuItem(entry))
                                }
                            }
                        }
                    }
                }
            }
        }

        ContextMenuArea(
            items = itemsProvider,
            state = state,
            content = content,
        )
    }
}

@Composable
internal actual fun ProvideEverforestContextMenu(
    content: @Composable () -> Unit,
) {
    val copyFeedback = remember { CopyFeedbackController() }
    val targetRegistry = remember { MarkdownContextTargetRegistry() }
    val lastSecondaryClickRoot = remember { mutableStateOf<Offset?>(null) }
    var rootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    CompositionLocalProvider(
        LocalLocalization provides EverforestPlatformLocalization,
        LocalContextMenuRepresentation provides EverforestContextMenuRepresentation,
        LocalTextContextMenu provides EverforestTextContextMenu,
        LocalCopyFeedbackController provides copyFeedback,
        LocalMarkdownContextTargetRegistry provides targetRegistry,
        LocalLastSecondaryClickRootOffset provides lastSecondaryClickRoot,
    ) {
        ProvideDesktopImeBatching {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onGloballyPositioned { coords -> rootCoords = coords }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type == PointerEventType.Press) {
                                    val isSecondaryTrigger = event.buttons.isSecondaryPressed ||
                                        (IsMacOsDesktop && event.buttons.isPrimaryPressed && event.keyboardModifiers.isCtrlPressed)
                                    if (isSecondaryTrigger) {
                                        val firstChange = event.changes.firstOrNull()
                                        if (firstChange != null) {
                                            val coords = rootCoords
                                            val rootPos = if (coords != null && coords.isAttached) {
                                                coords.localToRoot(firstChange.position)
                                            } else {
                                                firstChange.position
                                            }
                                            lastSecondaryClickRoot.value = rootPos
                                        }
                                    }
                                }
                            }
                        }
                    },
            ) {
                content()
                CopyFeedbackToastOverlay(
                    controller = copyFeedback,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 26.dp),
                )
            }
        }
    }
}

@Composable
internal actual fun LeworkDesktopContextMenuHost(
    modifier: Modifier,
    entriesProvider: (rootOffset: Offset) -> List<LeworkContextMenuEntry>,
    content: @Composable () -> Unit,
) {
    var openMenuOffset by remember { mutableStateOf<IntOffset?>(null) }
    var openMenuEntries by remember { mutableStateOf<List<LeworkContextMenuEntry>>(emptyList()) }
    var hostCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val latestProvider by rememberUpdatedState(entriesProvider)

    Box(
        modifier = modifier
            .onGloballyPositioned { coords -> hostCoords = coords }
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.type != PointerEventType.Press) continue
                        val isSecondaryTrigger = event.buttons.isSecondaryPressed ||
                            (IsMacOsDesktop && event.buttons.isPrimaryPressed && event.keyboardModifiers.isCtrlPressed)
                        if (!isSecondaryTrigger) continue
                        val change = event.changes.firstOrNull() ?: continue
                        if (change.isConsumed) continue

                        val coords = hostCoords
                        val rootPos = if (coords != null && coords.isAttached) {
                            coords.localToRoot(change.position)
                        } else {
                            change.position
                        }
                        val entries = sanitizeMenuEntries(latestProvider(rootPos))
                        if (entries.isNotEmpty()) {
                            change.consume()
                            openMenuEntries = entries
                            openMenuOffset = IntOffset(
                                x = change.position.x.roundToInt(),
                                y = change.position.y.roundToInt(),
                            )
                        }
                    }
                }
            },
    ) {
        content()
        val anchor = openMenuOffset
        if (anchor != null && openMenuEntries.isNotEmpty()) {
            DisableSelection {
                Popup(
                    popupPositionProvider = CursorContextMenuPositionProvider(anchor),
                    onDismissRequest = { openMenuOffset = null },
                    properties = PopupProperties(focusable = true),
                ) {
                    EverforestContextMenuPopupContent(
                        entries = openMenuEntries,
                        onDismiss = { openMenuOffset = null },
                    )
                }
            }
        }
    }
}
