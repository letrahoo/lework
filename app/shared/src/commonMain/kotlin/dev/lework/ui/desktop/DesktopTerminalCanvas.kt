package dev.lework.ui.desktop

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ClearAll
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.lework.terminal.TERMINAL_ATTR_BOLD
import dev.lework.terminal.TERMINAL_ATTR_DIM
import dev.lework.terminal.TERMINAL_ATTR_INVERSE
import dev.lework.terminal.TERMINAL_ATTR_ITALIC
import dev.lework.terminal.TERMINAL_ATTR_STRIKETHROUGH
import dev.lework.terminal.TERMINAL_ATTR_UNDERLINE
import dev.lework.terminal.TERMINAL_COLOR_DEFAULT
import dev.lework.terminal.TerminalGridCoord
import dev.lework.terminal.TerminalKeyEncoder
import dev.lework.terminal.TerminalSearchMatch
import dev.lework.terminal.TerminalTabRuntime
import dev.lework.ui.Everforest
import kotlin.math.floor
import kotlin.math.roundToInt

private const val HORIZONTAL_PAD_DP = 10f
private const val VERTICAL_PAD_DP = 6f

@Composable
internal fun DesktopTerminalCanvas(
    localTabId: String,
    runtime: TerminalTabRuntime,
    renderTick: Long,
    fontSizeSp: Float,
    findOpen: Boolean,
    findMatches: List<TerminalSearchMatch>,
    activeFindIndex: Int,
    focusRequestNonce: Int,
    onFocusStateChanged: (Boolean) -> Unit,
    onSendInput: (String) -> Unit,
    onPaste: () -> Unit,
    onCopySelection: () -> Boolean,
    onClearScreen: () -> Unit,
    onOpenFind: () -> Unit,
    onNewShellTab: () -> Unit,
    onToggleDock: () -> Unit,
    onZoom: (Float) -> Unit,
    onGridResize: (cols: Int, rows: Int) -> Unit,
    onScrollByLines: (Int) -> Unit,
    onScrollToBottom: () -> Unit,
    onSelectionChange: (TerminalGridCoord?, TerminalGridCoord?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer(cacheSize = 512)
    val inputFocusRequester = remember { FocusRequester() }
    val copyFeedback = LocalCopyFeedbackController.current
    var isFocused by remember { mutableStateOf(false) }
    var imeValue by remember(localTabId) { mutableStateOf(TextFieldValue("")) }
    var canvasSizePx by remember { mutableStateOf(IntSize.Zero) }

    val baseTextStyle = remember(fontSizeSp) {
        TextStyle(
            fontFamily = FontFamily.Monospace,
            fontSize = fontSizeSp.sp,
            lineHeight = (fontSizeSp * 1.32f).sp,
            color = Everforest.Fg,
        )
    }

    val cellMetrics = remember(textMeasurer, baseTextStyle, density) {
        val sample = textMeasurer.measure("MMMMMMMMMM", style = baseTextStyle)
        val cw = (sample.size.width / 10f).coerceAtLeast(6f)
        val ch = (sample.size.height * 1.08f).coerceAtLeast(12f)
        cw to ch
    }
    val cellWidthPx = cellMetrics.first
    val cellHeightPx = cellMetrics.second
    val padXPx = with(density) { HORIZONTAL_PAD_DP.dp.toPx() }
    val padYPx = with(density) { VERTICAL_PAD_DP.dp.toPx() }

    LaunchedEffect(canvasSizePx, cellWidthPx, cellHeightPx, localTabId) {
        if (canvasSizePx.width > 0 && canvasSizePx.height > 0) {
            val usableW = (canvasSizePx.width - padXPx * 2f - 8f).coerceAtLeast(cellWidthPx * 20f)
            val usableH = (canvasSizePx.height - padYPx * 2f).coerceAtLeast(cellHeightPx * 5f)
            val cols = floor(usableW / cellWidthPx).toInt().coerceIn(20, 400)
            val rows = floor(usableH / cellHeightPx).toInt().coerceIn(5, 200)
            onGridResize(cols, rows)
        }
    }

    LaunchedEffect(localTabId, focusRequestNonce) {
        if (!findOpen) {
            withFrameNanos {}
            runCatching { inputFocusRequester.requestFocus() }
        }
    }

    val emulator = runtime.emulator
    // Read renderTick so streaming PTY chunks invalidate Canvas draw scope deterministically
    val currentTick = renderTick + emulator.renderVersion
    val scrollbackSize = emulator.scrollbackSize
    val scrollOffset = runtime.scrollOffsetLines.coerceIn(0, scrollbackSize)
    val viewportTopAbs = (scrollbackSize - scrollOffset).coerceAtLeast(0)

    val latestRuntime by rememberUpdatedState(runtime)
    val latestViewportTopAbs by rememberUpdatedState(viewportTopAbs)
    val latestCellWidth by rememberUpdatedState(cellWidthPx)
    val latestCellHeight by rememberUpdatedState(cellHeightPx)

    fun pixelToGridCoord(pos: Offset): TerminalGridCoord {
        val emu = latestRuntime.emulator
        val col = floor((pos.x - padXPx) / latestCellWidth).toInt().coerceIn(0, (emu.cols - 1).coerceAtLeast(0))
        val visRow = floor((pos.y - padYPx) / latestCellHeight).toInt().coerceIn(0, (emu.rows - 1).coerceAtLeast(0))
        val absLine = (latestViewportTopAbs + visRow).coerceIn(0, (emu.totalLines - 1).coerceAtLeast(0))
        return TerminalGridCoord(absLine, col)
    }

    val shortcutSym = remember { desktopPrimaryShortcutSymbol() }

    LeworkDesktopContextMenuHost(
        modifier = modifier
            .fillMaxSize()
            .background(Everforest.BgDim)
            .testTag("desktop_terminal_canvas_host"),
        entriesProvider = {
            val hasSel = latestRuntime.hasSelection
            listOf(
                LeworkContextMenuEntry.Action(
                    id = "term_copy",
                    label = "复制选中内容",
                    shortcut = "${shortcutSym}C",
                    icon = Icons.Rounded.ContentCopy,
                    enabled = hasSel,
                    onClick = {
                        if (onCopySelection()) {
                            copyFeedback?.showCopied("已复制终端内容")
                        }
                    },
                ),
                LeworkContextMenuEntry.Action(
                    id = "term_paste",
                    label = "粘贴到终端",
                    shortcut = "${shortcutSym}V",
                    icon = Icons.Rounded.ContentPaste,
                    onClick = onPaste,
                ),
                LeworkContextMenuEntry.Divider,
                LeworkContextMenuEntry.Action(
                    id = "term_find",
                    label = "在终端输出中查找…",
                    shortcut = "${shortcutSym}F",
                    icon = Icons.Rounded.Search,
                    onClick = onOpenFind,
                ),
                LeworkContextMenuEntry.Action(
                    id = "term_select_all",
                    label = "全选终端输出",
                    shortcut = "${shortcutSym}A",
                    icon = Icons.Rounded.SelectAll,
                    onClick = {
                        val emu = latestRuntime.emulator
                        onSelectionChange(
                            TerminalGridCoord(0, 0),
                            TerminalGridCoord(
                                (emu.totalLines - 1).coerceAtLeast(0),
                                (emu.cols - 1).coerceAtLeast(0),
                            ),
                        )
                    },
                ),
                LeworkContextMenuEntry.Divider,
                LeworkContextMenuEntry.Action(
                    id = "term_clear",
                    label = "清屏",
                    icon = Icons.Rounded.ClearAll,
                    onClick = onClearScreen,
                ),
            )
        },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clipToBounds()
                .onSizeChanged { canvasSizePx = it }
                .pointerInput(localTabId) {
                    var dragAnchor: TerminalGridCoord? = null
                    var accumulatorScrollY = 0f
                    awaitEachGesture {
                        while (true) {
                            val event = awaitPointerEvent()
                            when (event.type) {
                                PointerEventType.Scroll -> {
                                    val deltaY = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                                    if (deltaY != 0f) {
                                        accumulatorScrollY += deltaY * 2.5f
                                        val lines = accumulatorScrollY.toInt()
                                        if (lines != 0) {
                                            // Positive scrollDelta.y on Compose Desktop means wheel down (towards bottom -> negative up-offset)
                                            onScrollByLines(-lines)
                                            accumulatorScrollY -= lines
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                PointerEventType.Press -> {
                                    runCatching { inputFocusRequester.requestFocus() }
                                    if (event.buttons.isPrimaryPressed) {
                                        val pos = event.changes.firstOrNull()?.position ?: continue
                                        val coord = pixelToGridCoord(pos)
                                        dragAnchor = coord
                                        onSelectionChange(null, null)
                                    }
                                }
                                PointerEventType.Move -> {
                                    val anchor = dragAnchor
                                    if (anchor != null && event.buttons.isPrimaryPressed) {
                                        val pos = event.changes.firstOrNull()?.position ?: continue
                                        val cur = pixelToGridCoord(pos)
                                        if (cur != anchor) {
                                            onSelectionChange(anchor, cur)
                                        }
                                    }
                                }
                                PointerEventType.Release -> {
                                    dragAnchor = null
                                    break
                                }
                                else -> Unit
                            }
                        }
                    }
                },
        ) {
            // Position zero-chrome IME input anchor at the active terminal cursor so macOS Pinyin
            // candidate windows pop up directly underneath the live cursor.
            val cursorVisRow = (scrollbackSize + emulator.cursorRow) - viewportTopAbs
            val imeOffsetX = (padXPx + emulator.cursorCol * cellWidthPx).roundToInt().coerceAtLeast(0)
            val imeOffsetY = (padYPx + cursorVisRow.coerceIn(0, emulator.rows - 1) * cellHeightPx)
                .roundToInt()
                .coerceAtLeast(0)

            BasicTextField(
                value = imeValue,
                onValueChange = { next ->
                    if (next.composition != null) {
                        imeValue = next
                    } else {
                        val committed = next.text
                        imeValue = TextFieldValue("")
                        if (committed.isNotEmpty()) {
                            onSelectionChange(null, null)
                            onSendInput(committed)
                        }
                    }
                },
                textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                cursorBrush = SolidColor(Color.Transparent),
                modifier = Modifier
                    .offset { IntOffset(imeOffsetX, imeOffsetY) }
                    .size(2.dp, (cellHeightPx / density.density).dp)
                    .focusRequester(inputFocusRequester)
                    .onFocusChanged { fs ->
                        isFocused = fs.isFocused
                        onFocusStateChanged(fs.isFocused)
                    }
                    .testTag("desktop_terminal_ime_input")
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        // Never intercept keys while OS IME composition (e.g. Chinese Pinyin candidate bar) is active
                        if (imeValue.composition != null) return@onPreviewKeyEvent false

                        if (ev.isCtrlPressed && !ev.isMetaPressed && !ev.isAltPressed && ev.key == Key.Grave) {
                            onToggleDock()
                            return@onPreviewKeyEvent true
                        }

                        if (ev.isMetaPressed && !ev.isAltPressed) {
                            when {
                                ev.key == Key.C && !ev.isShiftPressed -> {
                                    if (latestRuntime.hasSelection) {
                                        if (onCopySelection()) {
                                            copyFeedback?.showCopied("已复制终端内容")
                                        }
                                        return@onPreviewKeyEvent true
                                    }
                                    return@onPreviewKeyEvent false
                                }
                                ev.key == Key.V && !ev.isShiftPressed -> {
                                    onSelectionChange(null, null)
                                    onPaste()
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.F && !ev.isShiftPressed -> {
                                    onOpenFind()
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.T && !ev.isShiftPressed -> {
                                    onNewShellTab()
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.J && !ev.isShiftPressed -> {
                                    onToggleDock()
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.A && !ev.isShiftPressed -> {
                                    val emu = latestRuntime.emulator
                                    onSelectionChange(
                                        TerminalGridCoord(0, 0),
                                        TerminalGridCoord(
                                            (emu.totalLines - 1).coerceAtLeast(0),
                                            (emu.cols - 1).coerceAtLeast(0),
                                        ),
                                    )
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.K && !ev.isShiftPressed -> {
                                    onClearScreen()
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.Equals || ev.key == Key.Plus || ev.key == Key.NumPadAdd -> {
                                    onZoom(+1f)
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.Minus || ev.key == Key.NumPadSubtract -> {
                                    onZoom(-1f)
                                    return@onPreviewKeyEvent true
                                }
                                ev.key == Key.Zero || ev.key == Key.NumPad0 -> {
                                    onZoom(0f)
                                    return@onPreviewKeyEvent true
                                }
                            }
                            return@onPreviewKeyEvent false
                        }

                        if (ev.isShiftPressed && !ev.isCtrlPressed && !ev.isAltPressed) {
                            val pageLines = (latestRuntime.emulator.rows - 2).coerceAtLeast(1)
                            if (ev.key == Key.PageUp) {
                                onScrollByLines(pageLines)
                                return@onPreviewKeyEvent true
                            }
                            if (ev.key == Key.PageDown) {
                                onScrollByLines(-pageLines)
                                return@onPreviewKeyEvent true
                            }
                        }

                        val encoded = TerminalKeyEncoder.encodeSpecialKey(
                            event = ev,
                            applicationCursorKeys = latestRuntime.emulator.applicationCursorKeys,
                        )
                        if (encoded != null) {
                            onSelectionChange(null, null)
                            onSendInput(encoded)
                            true
                        } else {
                            false
                        }
                    },
            )

            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("desktop_terminal_canvas"),
            ) {
                if (currentTick < 0L) return@Canvas
                val cols = emulator.cols
                val rows = emulator.rows
                val defaultBg = Everforest.BgDim
                val defaultFg = Everforest.Fg
                val boldDefaultFg = Everforest.BoldFg

                val selRawA = runtime.selectionStart
                val selRawB = runtime.selectionEnd
                val (selStart, selEnd) = if (selRawA != null && selRawB != null && selRawA != selRawB) {
                    if (selRawA <= selRawB) selRawA to selRawB else selRawB to selRawA
                } else {
                    null to null
                }

                val matchesByAbsLine = if (findMatches.isNotEmpty()) {
                    findMatches.withIndex().groupBy { it.value.absoluteLine }
                } else {
                    emptyMap()
                }

                for (visRow in 0 until rows) {
                    val absLine = viewportTopAbs + visRow
                    val line = emulator.lineAtAbsolute(absLine) ?: continue
                    val rowTopY = padYPx + visRow * cellHeightPx
                    val maxCol = minOf(cols, line.length)

                    // 1. Cell background pass (batched contiguous spans)
                    var bgSpanStart = -1
                    var bgSpanColor = Color.Unspecified
                    for (c in 0 until maxCol) {
                        val attr = line.flags[c]
                        val inverse = (attr and TERMINAL_ATTR_INVERSE) != 0
                        val rawBg = line.bgColors[c]
                        val rawFg = line.fgColors[c]
                        val cellBg = if (inverse) {
                            if (rawFg == TERMINAL_COLOR_DEFAULT) defaultFg else Color(rawFg)
                        } else {
                            if (rawBg == TERMINAL_COLOR_DEFAULT) Color.Unspecified else Color(rawBg)
                        }
                        if (cellBg != bgSpanColor) {
                            if (bgSpanStart >= 0 && bgSpanColor != Color.Unspecified) {
                                drawRect(
                                    color = bgSpanColor,
                                    topLeft = Offset(padXPx + bgSpanStart * cellWidthPx, rowTopY),
                                    size = Size((c - bgSpanStart) * cellWidthPx, cellHeightPx + 0.5f),
                                )
                            }
                            bgSpanStart = c
                            bgSpanColor = cellBg
                        }
                    }
                    if (bgSpanStart >= 0 && bgSpanColor != Color.Unspecified) {
                        drawRect(
                            color = bgSpanColor,
                            topLeft = Offset(padXPx + bgSpanStart * cellWidthPx, rowTopY),
                            size = Size((maxCol - bgSpanStart) * cellWidthPx, cellHeightPx + 0.5f),
                        )
                    }

                    // 2. Search match highlights on this line
                    val lineMatches = matchesByAbsLine[absLine]
                    if (lineMatches != null) {
                        for (indexed in lineMatches) {
                            val m = indexed.value
                            val isCurrent = indexed.index == activeFindIndex
                            val highlightColor = if (isCurrent) {
                                Everforest.BoldGold.copy(alpha = 0.42f)
                            } else {
                                Everforest.Yellow.copy(alpha = 0.20f)
                            }
                            val mStart = m.startCol.coerceIn(0, cols)
                            val mEnd = m.endColExclusive.coerceIn(mStart, cols)
                            if (mEnd > mStart) {
                                drawRect(
                                    color = highlightColor,
                                    topLeft = Offset(padXPx + mStart * cellWidthPx, rowTopY),
                                    size = Size((mEnd - mStart) * cellWidthPx, cellHeightPx),
                                )
                                if (isCurrent) {
                                    drawRect(
                                        color = Everforest.BoldGold,
                                        topLeft = Offset(padXPx + mStart * cellWidthPx, rowTopY),
                                        size = Size((mEnd - mStart) * cellWidthPx, cellHeightPx),
                                        style = Stroke(width = 1.2f),
                                    )
                                }
                            }
                        }
                    }

                    // 3. Mouse selection highlight
                    if (selStart != null && selEnd != null && absLine in selStart.absoluteLine..selEnd.absoluteLine) {
                        val sCol = if (absLine == selStart.absoluteLine) selStart.col.coerceIn(0, cols) else 0
                        val eCol = if (absLine == selEnd.absoluteLine) (selEnd.col + 1).coerceIn(sCol, cols) else cols
                        if (eCol > sCol) {
                            drawRect(
                                color = Everforest.Blue.copy(alpha = 0.34f),
                                topLeft = Offset(padXPx + sCol * cellWidthPx, rowTopY),
                                size = Size((eCol - sCol) * cellWidthPx, cellHeightPx),
                            )
                        }
                    }

                    // 4. Foreground glyph pass: batch pure-ASCII single-width runs; snap CJK & box-drawing to exact grid cell X
                    var c = 0
                    while (c < maxCol) {
                        val w = line.widths[c]
                        if (w == 0) {
                            c++
                            continue
                        }
                        val chStr = line.chars[c]
                        if (chStr.isEmpty() || chStr == " ") {
                            val attr = line.flags[c]
                            if ((attr and TERMINAL_ATTR_UNDERLINE) != 0) {
                                val fg = resolveForegroundColor(line.fgColors[c], line.bgColors[c], attr, defaultFg, boldDefaultFg, defaultBg)
                                drawLine(
                                    color = fg,
                                    start = Offset(padXPx + c * cellWidthPx, rowTopY + cellHeightPx - 1.5f),
                                    end = Offset(padXPx + (c + 1) * cellWidthPx, rowTopY + cellHeightPx - 1.5f),
                                    strokeWidth = 1f,
                                )
                            }
                            c++
                            continue
                        }

                        val fgInt = line.fgColors[c]
                        val bgInt = line.bgColors[c]
                        val attr = line.flags[c]
                        val fgColor = resolveForegroundColor(fgInt, bgInt, attr, defaultFg, boldDefaultFg, defaultBg)
                        val style = buildCellTextStyle(baseTextStyle, fgColor, attr)
                        val isPureAsciiRunCandidate = w == 1 && chStr.length == 1 && chStr[0].code in 0x21..0x7E

                        if (isPureAsciiRunCandidate) {
                            val runSb = StringBuilder()
                            val startCol = c
                            while (c < maxCol) {
                                val nw = line.widths[c]
                                val ng = line.chars[c]
                                if (
                                    nw != 1 ||
                                    line.fgColors[c] != fgInt ||
                                    line.bgColors[c] != bgInt ||
                                    line.flags[c] != attr ||
                                    ng.length != 1 ||
                                    ng[0].code !in 0x20..0x7E
                                ) {
                                    break
                                }
                                runSb.append(ng[0])
                                c++
                            }
                            val runStr = runSb.toString().trimEnd(' ')
                            if (runStr.isNotEmpty()) {
                                val layout = textMeasurer.measure(runStr, style = style, softWrap = false, maxLines = 1)
                                drawText(
                                    textLayoutResult = layout,
                                    topLeft = Offset(padXPx + startCol * cellWidthPx, rowTopY),
                                )
                            }
                        } else {
                            // Exact cell-aligned draw for CJK wide chars, Braille spinners, Box-drawing & Emoji
                            val layout = textMeasurer.measure(chStr, style = style, softWrap = false, maxLines = 1)
                            val targetSlotWidth = w * cellWidthPx
                            val centerShiftX = if (w == 2 && layout.size.width < targetSlotWidth) {
                                (targetSlotWidth - layout.size.width) * 0.5f
                            } else {
                                0f
                            }
                            drawText(
                                textLayoutResult = layout,
                                topLeft = Offset(padXPx + c * cellWidthPx + centerShiftX, rowTopY),
                            )
                            c += w.coerceAtLeast(1)
                        }
                    }
                }

                // 5. Terminal cursor & active IME composition preedit preview (only when live bottom cursor is visible)
                if (emulator.cursorVisible && cursorVisRow in 0 until rows) {
                    val cCol = emulator.cursorCol.coerceIn(0, cols - 1)
                    val curLine = emulator.screenLineAt(emulator.cursorRow)
                    val curWidth = curLine.widths.getOrElse(cCol) { 1 }.coerceAtLeast(1)
                    val cursorX = padXPx + cCol * cellWidthPx
                    val cursorY = padYPx + cursorVisRow * cellHeightPx
                    val cursorW = curWidth * cellWidthPx

                    val preedit = imeValue.text.takeIf { imeValue.composition != null && it.isNotEmpty() }
                    if (preedit != null) {
                        val preLayout = textMeasurer.measure(
                            preedit,
                            style = baseTextStyle.copy(color = Everforest.BoldGold),
                            softWrap = false,
                            maxLines = 1,
                        )
                        val boxW = preLayout.size.width + 4f
                        drawRect(
                            color = Everforest.Bg1,
                            topLeft = Offset(cursorX, cursorY),
                            size = Size(boxW, cellHeightPx),
                        )
                        drawText(preLayout, topLeft = Offset(cursorX + 2f, cursorY))
                        drawLine(
                            color = Everforest.BoldGold,
                            start = Offset(cursorX, cursorY + cellHeightPx - 1.5f),
                            end = Offset(cursorX + boxW, cursorY + cellHeightPx - 1.5f),
                            strokeWidth = 1.6f,
                        )
                    } else if (isFocused) {
                        drawRect(
                            color = Everforest.BoldGold.copy(alpha = 0.86f),
                            topLeft = Offset(cursorX, cursorY),
                            size = Size(cursorW, cellHeightPx),
                        )
                        val underGlyph = curLine.chars.getOrElse(cCol) { " " }
                        if (underGlyph.isNotBlank()) {
                            val invLayout = textMeasurer.measure(
                                underGlyph,
                                style = baseTextStyle.copy(color = Everforest.BgDim, fontWeight = FontWeight.SemiBold),
                                softWrap = false,
                                maxLines = 1,
                            )
                            drawText(invLayout, topLeft = Offset(cursorX, cursorY))
                        }
                    } else {
                        drawRect(
                            color = Everforest.BoldGold.copy(alpha = 0.65f),
                            topLeft = Offset(cursorX + 0.5f, cursorY + 0.5f),
                            size = Size((cursorW - 1f).coerceAtLeast(2f), (cellHeightPx - 1f).coerceAtLeast(2f)),
                            style = Stroke(width = 1.2f),
                        )
                    }
                }

                // 6. Subtle right-edge scrollback indicator thumb
                if (scrollbackSize > 0) {
                    val total = emulator.totalLines.toFloat()
                    val trackH = (size.height - 8f).coerceAtLeast(16f)
                    val thumbH = ((rows / total) * trackH).coerceIn(18f, trackH)
                    val maxOffset = scrollbackSize.toFloat().coerceAtLeast(1f)
                    val ratioFromTop = ((scrollbackSize - scrollOffset) / maxOffset).coerceIn(0f, 1f)
                    val thumbY = 4f + ratioFromTop * (trackH - thumbH)
                    drawRoundRect(
                        color = Everforest.Grey0.copy(alpha = if (scrollOffset > 0) 0.55f else 0.24f),
                        topLeft = Offset(size.width - 6f, thumbY),
                        size = Size(3.5f, thumbH),
                    )
                }
            }

            // Floating "Jump to Latest Output" pill when scrolled up into scrollback
            if (scrollOffset > 0) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Everforest.Bg1.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.45f)),
                    shadowElevation = 6.dp,
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 16.dp, bottom = 10.dp)
                        .clickable(onClick = onScrollToBottom)
                        .testTag("desktop_terminal_jump_bottom_btn"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ArrowDownward,
                            contentDescription = "回到底部最新输出",
                            tint = Everforest.BoldGold,
                            modifier = Modifier.size(12.5.dp),
                        )
                        Text(
                            text = "回到最新输出",
                            fontSize = 11.sp,
                            color = Everforest.BoldGold,
                        )
                    }
                }
            }
        }
    }
}

private fun resolveForegroundColor(
    fgInt: Int,
    bgInt: Int,
    attr: Int,
    defaultFg: Color,
    boldDefaultFg: Color,
    defaultBg: Color,
): Color {
    val inverse = (attr and TERMINAL_ATTR_INVERSE) != 0
    val bold = (attr and TERMINAL_ATTR_BOLD) != 0
    val dim = (attr and TERMINAL_ATTR_DIM) != 0
    val base = if (inverse) {
        if (bgInt == TERMINAL_COLOR_DEFAULT) defaultBg else Color(bgInt)
    } else {
        when {
            fgInt != TERMINAL_COLOR_DEFAULT -> Color(fgInt)
            bold -> boldDefaultFg
            else -> defaultFg
        }
    }
    return if (dim) base.copy(alpha = 0.65f) else base
}

private fun buildCellTextStyle(
    base: TextStyle,
    fgColor: Color,
    attr: Int,
): TextStyle {
    val bold = (attr and TERMINAL_ATTR_BOLD) != 0
    val italic = (attr and TERMINAL_ATTR_ITALIC) != 0
    val underline = (attr and TERMINAL_ATTR_UNDERLINE) != 0
    val strike = (attr and TERMINAL_ATTR_STRIKETHROUGH) != 0
    val decoration = when {
        underline && strike -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
        underline -> TextDecoration.Underline
        strike -> TextDecoration.LineThrough
        else -> TextDecoration.None
    }
    return base.copy(
        color = fgColor,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
        textDecoration = decoration,
    )
}
