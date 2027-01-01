package dev.lework.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.SelectAll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.hypot
import kotlin.math.min

internal enum class MobileSelectionDragRole {
    START_HANDLE,
    END_HANDLE,
    LONG_PRESS_DRAG,
}

internal data class MobileActiveDragState(
    val role: MobileSelectionDragRole,
    val pointerLocalPos: Offset,
    val aimRootPos: Offset,
    val autoScrollDirection: Int, // +1 = UP toward older, -1 = DOWN toward newer, 0 = none
)

internal const val MOBILE_HANDLE_RADIUS_DP = 10f
internal const val MOBILE_HANDLE_HIT_RADIUS_DP = 28f
internal const val MOBILE_EDGE_SCROLL_ZONE_DP = 76f

/**
 * Progressive frame-rate-independent edge auto-scroll velocity (in dp/sec) for mobile
 * `LazyColumn(reverseLayout = true)`:
 * - Positive values scroll visually UP toward older content.
 * - Negative values scroll visually DOWN toward newer content.
 */
internal fun computeMobileEdgeAutoScrollDpPerSec(
    localY: Float,
    viewportHeight: Float,
    density: Float,
): Float {
    if (viewportHeight <= 0f || density <= 0f) return 0f
    val zonePx = min(MOBILE_EDGE_SCROLL_ZONE_DP * density, viewportHeight * 0.24f).coerceAtLeast(1f)
    return when {
        localY < zonePx -> {
            val t = ((zonePx - localY) / zonePx).coerceIn(0f, 1.45f)
            (140f + 910f * t * t).coerceAtMost(1450f)
        }
        localY > viewportHeight - zonePx -> {
            val t = ((localY - (viewportHeight - zonePx)) / zonePx).coerceIn(0f, 1.45f)
            -(140f + 910f * t * t).coerceAtMost(1450f)
        }
        else -> 0f
    }
}

internal fun mobileTeardropBulbCenter(
    geo: SelectionHandleGeometry,
    isEndHandle: Boolean,
    radiusPx: Float,
): Offset {
    val xDir = if (isEndHandle) 1f else -1f
    return Offset(
        x = geo.bottomInRoot.x + xDir * radiusPx * 0.85f,
        y = geo.bottomInRoot.y + radiusPx * 1.15f,
    )
}

internal fun hitTestMobileSelectionHandle(
    downRoot: Offset,
    startGeo: SelectionHandleGeometry?,
    endGeo: SelectionHandleGeometry?,
    radiusPx: Float,
    hitRadiusPx: Float,
): MobileSelectionDragRole? {
    fun scoreFor(geo: SelectionHandleGeometry?, isEnd: Boolean): Float {
        if (geo == null) return Float.MAX_VALUE
        val bulb = mobileTeardropBulbCenter(geo, isEndHandle = isEnd, radiusPx = radiusPx)
        val bulbDist = hypot(downRoot.x - bulb.x, downRoot.y - bulb.y)
        val stemMid = Offset(geo.bottomInRoot.x, (geo.topInRoot.y + geo.bottomInRoot.y) * 0.5f)
        // Slight preference for bulb center keeps adjacent start/end handles unambiguous.
        val stemDist = hypot(downRoot.x - stemMid.x, downRoot.y - stemMid.y) + radiusPx * 0.45f
        return min(bulbDist, stemDist)
    }

    val startScore = scoreFor(startGeo, isEnd = false)
    val endScore = scoreFor(endGeo, isEnd = true)
    val best = min(startScore, endScore)
    if (best > hitRadiusPx) return null
    return if (startScore <= endScore) {
        MobileSelectionDragRole.START_HANDLE
    } else {
        MobileSelectionDragRole.END_HANDLE
    }
}

/**
 * Touch-first mobile conversation selection modifier:
 * - Preserves normal tap (links/buttons), vertical `LazyColumn` scroll, and horizontal code/table scroll.
 * - Long-press on any selectable text enters document-anchored selection with haptic feedback and
 *   supports immediate long-press-and-drag with smooth edge auto-scroll.
 * - Dragging either generous 56dp teardrop handle smoothly extends across Markdown blocks,
 *   virtualized `AssistantBlock`s, and message boundaries with progressive upward/downward auto-scroll.
 * - Quick tap on non-interactive message area clears selection and dismisses soft keyboard.
 */
internal fun Modifier.mobileConversationSelection(
    sessionKey: String,
    controller: ConversationSelectionController,
    density: Density,
    hapticFeedback: HapticFeedback,
    containerCoordsProvider: () -> LayoutCoordinates?,
    onDismissKeyboard: () -> Unit,
    onDragStateChange: (MobileActiveDragState?) -> Unit,
    onAutoScrollVelocityChange: (Float) -> Unit,
    onUpdateAutoScrollTarget: (fixedAnchor: DocTextPosition?, baseSpan: Pair<DocTextPosition, DocTextPosition>?, aimRoot: Offset?) -> Unit,
    onHeldUserBubble: ((String?) -> Unit)? = null,
): Modifier = this.pointerInput(sessionKey, controller, density.density, onHeldUserBubble) {
    val pxDensity = density.density.coerceAtLeast(1f)
    val handleRadiusPx = MOBILE_HANDLE_RADIUS_DP * pxDensity
    val handleHitRadiusPx = MOBILE_HANDLE_HIT_RADIUS_DP * pxDensity
    val maxSightlineOffsetPx = 42f * pxDensity
    val longPressDragDeadzonePx = 6f * pxDensity

    fun toRoot(local: Offset): Offset {
        val coords = containerCoordsProvider()
        return if (coords != null && coords.isAttached) {
            coords.localToRoot(local)
        } else {
            local
        }
    }

    fun updateAutoScroll(localY: Float): Int {
        val speedDpPerSec = computeMobileEdgeAutoScrollDpPerSec(
            localY = localY,
            viewportHeight = size.height.toFloat(),
            density = pxDensity,
        )
        val speedPxPerSec = speedDpPerSec * pxDensity
        onAutoScrollVelocityChange(speedPxPerSec)
        return when {
            speedPxPerSec > 0f -> 1
            speedPxPerSec < 0f -> -1
            else -> 0
        }
    }

    fun clearDrag() {
        onAutoScrollVelocityChange(0f)
        onUpdateAutoScrollTarget(null, null, null)
        onDragStateChange(null)
    }

    awaitPointerEventScope {
        while (true) {
            val pressEvent = awaitPointerEvent(PointerEventPass.Initial)
            if (pressEvent.type != PointerEventType.Press) continue
            val pressedChanges = pressEvent.changes.filter { it.pressed }
            if (pressedChanges.size != 1) continue
            val down = pressedChanges.first()
            val downRoot = toRoot(down.position)
            onHeldUserBubble?.invoke(null)
            if (controller.isPointInExcludedRegion(downRoot)) continue

            // Path A: Active selection handle drag (consumed immediately in Initial pass so
            // LazyColumn scroll & ModalNavigationDrawer edge swipe never steal the handle).
            val currentBounds = controller.orderedBounds()
            if (currentBounds != null) {
                val (orderedStart, orderedEnd) = currentBounds
                val startGeo = controller.resolveHandleGeometry(orderedStart, isEndHandle = false)
                val endGeo = controller.resolveHandleGeometry(orderedEnd, isEndHandle = true)
                val hitHandle = hitTestMobileSelectionHandle(
                    downRoot = downRoot,
                    startGeo = startGeo,
                    endGeo = endGeo,
                    radiusPx = handleRadiusPx,
                    hitRadiusPx = handleHitRadiusPx,
                )
                if (hitHandle != null) {
                    down.consume()
                    runCatching { hapticFeedback.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                    val draggedGeo = if (hitHandle == MobileSelectionDragRole.START_HANDLE) startGeo else endGeo
                    val fixedAnchor = if (hitHandle == MobileSelectionDragRole.START_HANDLE) orderedEnd else orderedStart
                    val sightlineOffset = if (draggedGeo != null) {
                        val refPt = Offset(
                            x = draggedGeo.bottomInRoot.x,
                            y = (draggedGeo.topInRoot.y + draggedGeo.bottomInRoot.y) * 0.5f,
                        )
                        Offset(
                            x = (refPt.x - downRoot.x).coerceIn(-maxSightlineOffsetPx, maxSightlineOffsetPx),
                            y = (refPt.y - downRoot.y).coerceIn(-maxSightlineOffsetPx, maxSightlineOffsetPx),
                        )
                    } else {
                        Offset.Zero
                    }
                    val initialAimRoot = downRoot + sightlineOffset
                    onUpdateAutoScrollTarget(fixedAnchor, null, initialAimRoot)
                    onDragStateChange(
                        MobileActiveDragState(
                            role = hitHandle,
                            pointerLocalPos = down.position,
                            aimRootPos = initialAimRoot,
                            autoScrollDirection = 0,
                        ),
                    )
                    try {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: ev.changes.firstOrNull() ?: break
                            if (ch.changedToUpIgnoreConsumed() || !ch.pressed) {
                                ch.consume()
                                break
                            }
                            if (ev.changes.count { it.pressed } > 1) {
                                ch.consume()
                                break
                            }
                            val curRoot = toRoot(ch.position)
                            val aimRoot = curRoot + sightlineOffset
                            val scrollDir = updateAutoScroll(ch.position.y)
                            onUpdateAutoScrollTarget(fixedAnchor, null, aimRoot)
                            val target = controller.hitTestPosition(aimRoot)
                            if (target != null) {
                                controller.updateHandleDrag(fixedAnchor = fixedAnchor, movingFocus = target)
                            }
                            onDragStateChange(
                                MobileActiveDragState(
                                    role = hitHandle,
                                    pointerLocalPos = ch.position,
                                    aimRootPos = aimRoot,
                                    autoScrollDirection = scrollDir,
                                ),
                            )
                            ch.consume()
                        }
                    } finally {
                        clearDrag()
                    }
                    continue
                }
            }

            // Path B: Press outside handles — never consume Press so links, buttons, and scrolls
            // behave natively; escalate into selection mode only on confirmed long-press.
            val directHit = controller.hitTestPosition(downRoot, strictDirectHitOnly = true)
            val bubbleKey = if (directHit == null && onHeldUserBubble != null) {
                controller.hitTestMessageKey(downRoot)?.takeIf(ConversationSelectionKeys::isUserMessage)
            } else null
            val touchSlop = viewConfiguration.touchSlop
            val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
            val downTime = down.uptimeMillis
            var lastSeenTime = downTime
            var longPressTriggered = false

            if (directHit != null || bubbleKey != null) {
                while (true) {
                    val elapsed = (lastSeenTime - downTime).coerceAtLeast(0L)
                    val remaining = longPressTimeoutMs - elapsed
                    if (remaining <= 0L) {
                        longPressTriggered = true
                        break
                    }
                    val ev = withTimeoutOrNull(remaining) {
                        awaitPointerEvent(PointerEventPass.Initial)
                    }
                    if (ev == null) {
                        longPressTriggered = true
                        break
                    }
                    if (ev.changes.count { it.pressed } > 1) break
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    lastSeenTime = ch.uptimeMillis
                    if (ch.changedToUpIgnoreConsumed() || !ch.pressed) {
                        val mainEv = awaitPointerEvent(PointerEventPass.Main)
                        val mainCh = mainEv.changes.firstOrNull { it.id == down.id } ?: ch
                        if (!mainCh.isConsumed) {
                            if (controller.hasSelection) {
                                controller.clearSelection()
                                mainCh.consume()
                            }
                            onDismissKeyboard()
                        }
                        break
                    }
                    val dist = hypot(ch.position.x - down.position.x, ch.position.y - down.position.y)
                    if (dist >= touchSlop) break
                }
            } else {
                // Non-text tap check so tapping whitespace clears active selection & dismisses keyboard.
                while (true) {
                    val ev = awaitPointerEvent(PointerEventPass.Initial)
                    if (ev.changes.count { it.pressed } > 1) break
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (ch.changedToUpIgnoreConsumed() || !ch.pressed) {
                        val mainEv = awaitPointerEvent(PointerEventPass.Main)
                        val mainCh = mainEv.changes.firstOrNull { it.id == down.id } ?: ch
                        if (!mainCh.isConsumed) {
                            if (controller.hasSelection) {
                                controller.clearSelection()
                                mainCh.consume()
                            }
                            onDismissKeyboard()
                        }
                        break
                    }
                    val dist = hypot(ch.position.x - down.position.x, ch.position.y - down.position.y)
                    if (dist >= touchSlop) break
                }
            }

            if (longPressTriggered && bubbleKey != null) {
                // Padding and attachment-only bubbles have no text hit; the bubble still has an exact message ID.
                controller.clearSelection()
                runCatching { hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress) }
                onDismissKeyboard()
                if (!controller.selectEntireMessage(bubbleKey)) onHeldUserBubble?.invoke(bubbleKey)
                do {
                    val ch = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                    ch.consume()
                } while (ch.pressed)
            }
            if (longPressTriggered && directHit != null) {
                val baseSpan = controller.selectTouchWordAt(directHit)
                if (baseSpan != null) {
                    runCatching { hapticFeedback.performHapticFeedback(HapticFeedbackType.LongPress) }
                    onDismissKeyboard()
                    var dragExtended = false
                    onUpdateAutoScrollTarget(null, baseSpan, downRoot)
                    try {
                        while (true) {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: ev.changes.firstOrNull() ?: break
                            if (ch.changedToUpIgnoreConsumed() || !ch.pressed) {
                                ch.consume()
                                break
                            }
                            if (ev.changes.count { it.pressed } > 1) {
                                ch.consume()
                                break
                            }
                            val dist = hypot(ch.position.x - down.position.x, ch.position.y - down.position.y)
                            if (dragExtended || dist >= longPressDragDeadzonePx) {
                                dragExtended = true
                                val curRoot = toRoot(ch.position)
                                val scrollDir = updateAutoScroll(ch.position.y)
                                onUpdateAutoScrollTarget(null, baseSpan, curRoot)
                                val target = controller.hitTestPosition(curRoot)
                                if (target != null) {
                                    controller.extendSelectionFromBaseSpan(baseSpan = baseSpan, target = target)
                                }
                                onDragStateChange(
                                    MobileActiveDragState(
                                        role = MobileSelectionDragRole.LONG_PRESS_DRAG,
                                        pointerLocalPos = ch.position,
                                        aimRootPos = curRoot,
                                        autoScrollDirection = scrollDir,
                                    ),
                                )
                            }
                            ch.consume()
                        }
                    } finally {
                        clearDrag()
                    }
                }
            }
        }
    }
}

/**
 * Draw-phase-only selection handles overlay: renders crisp Everforest teardrop handles synchronized
 * with live `LazyColumn` scroll positions with zero recompositions while dragging or scrolling.
 */
@Composable
internal fun MobileSelectionHandlesOverlay(
    controller: ConversationSelectionController,
    listState: LazyListState,
    containerCoordsProvider: () -> LayoutCoordinates?,
    activeDragRole: MobileSelectionDragRole?,
    modifier: Modifier = Modifier,
) {
    val handleColor = EverforestTextSelectionColors.handleColor
    val outlineColor = Everforest.Bg0

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .testTag("mobile_selection_handles_overlay"),
    ) {
        // Subscribe purely in Draw phase to selection, mounted layouts, and scroll offsets.
        @Suppress("UNUSED_VARIABLE")
        val rev = controller.layoutRevision
        @Suppress("UNUSED_VARIABLE")
        val firstIdx = listState.firstVisibleItemIndex
        @Suppress("UNUSED_VARIABLE")
        val firstOff = listState.firstVisibleItemScrollOffset

        val (orderedStart, orderedEnd) = controller.orderedBounds() ?: return@Canvas
        val containerCoords = containerCoordsProvider()?.takeIf { it.isAttached } ?: return@Canvas
        val containerOrigin = runCatching { containerCoords.localToRoot(Offset.Zero) }.getOrNull() ?: return@Canvas

        val startGeo = controller.resolveHandleGeometry(orderedStart, isEndHandle = false)
        val endGeo = controller.resolveHandleGeometry(orderedEnd, isEndHandle = true)

        val baseRadius = MOBILE_HANDLE_RADIUS_DP.dp.toPx()
        val stemWidth = 2.2.dp.toPx()
        val outlineWidth = 1.25.dp.toPx()

        fun drawTeardropHandle(
            geo: SelectionHandleGeometry,
            isEndHandle: Boolean,
            emphasized: Boolean,
        ) {
            val topLocal = geo.topInRoot - containerOrigin
            val bottomLocal = geo.bottomInRoot - containerOrigin
            if (bottomLocal.y < -baseRadius * 3f || topLocal.y > size.height + baseRadius * 3f) return

            val r = if (emphasized) baseRadius * 1.14f else baseRadius
            val xDir = if (isEndHandle) 1f else -1f
            val bulbCenter = Offset(
                x = bottomLocal.x + xDir * r * 0.85f,
                y = bottomLocal.y + r * 1.15f,
            )

            // Vertical caret stem along the selected line height
            drawLine(
                color = handleColor,
                start = topLocal,
                end = bottomLocal,
                strokeWidth = stemWidth,
                cap = StrokeCap.Round,
            )

            // Subtle halo while actively dragging this handle
            if (emphasized) {
                drawCircle(
                    color = handleColor.copy(alpha = 0.24f),
                    radius = r * 1.55f,
                    center = bulbCenter,
                )
            }

            // Teardrop droplet pointing cleanly at bottomLocal
            val dropPath = Path().apply {
                moveTo(bottomLocal.x, bottomLocal.y)
                lineTo(bulbCenter.x + xDir * r * 0.62f, bulbCenter.y - r * 0.78f)
                lineTo(bulbCenter.x - xDir * r * 0.62f, bulbCenter.y + r * 0.78f)
                close()
            }
            drawPath(path = dropPath, color = outlineColor, style = Stroke(width = outlineWidth * 2f))
            drawCircle(color = outlineColor, radius = r + outlineWidth, center = bulbCenter)
            drawPath(path = dropPath, color = handleColor)
            drawCircle(color = handleColor, radius = r, center = bulbCenter)
        }

        if (startGeo != null) {
            drawTeardropHandle(
                geo = startGeo,
                isEndHandle = false,
                emphasized = activeDragRole == MobileSelectionDragRole.START_HANDLE,
            )
        }
        if (endGeo != null) {
            drawTeardropHandle(
                geo = endGeo,
                isEndHandle = true,
                emphasized = activeDragRole == MobileSelectionDragRole.END_HANDLE,
            )
        }
    }
}

/**
 * Computes whether the mobile action bar should dock at the top instead of the default
 * thumb-friendly bottom dock so it never obscures a visible selection handle near the bottom edge.
 */
internal fun shouldDockMobileSelectionBarAtTop(
    controller: ConversationSelectionController,
    containerCoords: LayoutCoordinates?,
    bottomDockZonePx: Float,
    topClearancePx: Float,
): Boolean {
    val coords = containerCoords?.takeIf { it.isAttached } ?: return false
    val (orderedStart, orderedEnd) = controller.orderedBounds() ?: return false
    val containerOrigin = runCatching { coords.localToRoot(Offset.Zero) }.getOrNull() ?: return false
    val viewportH = coords.size.height.toFloat()
    if (viewportH <= bottomDockZonePx + topClearancePx) return false

    val startGeo = controller.resolveHandleGeometry(orderedStart, isEndHandle = false)
    val endGeo = controller.resolveHandleGeometry(orderedEnd, isEndHandle = true)
    val startBottomLocalY = startGeo?.let { it.bottomInRoot.y - containerOrigin.y }
    val endBottomLocalY = endGeo?.let { it.bottomInRoot.y - containerOrigin.y }
    val startTopLocalY = startGeo?.let { it.topInRoot.y - containerOrigin.y }

    val anyHandleInBottomDock =
        (startBottomLocalY != null && startBottomLocalY >= viewportH - bottomDockZonePx) ||
            (endBottomLocalY != null && endBottomLocalY >= viewportH - bottomDockZonePx)
    if (!anyHandleInBottomDock) return false

    val topIsClear = startTopLocalY == null || startTopLocalY >= topClearancePx
    return topIsClear
}

@Composable
internal fun MobileSelectionDragPreviewPill(
    dragState: MobileActiveDragState,
    controller: ConversationSelectionController,
    modifier: Modifier = Modifier,
) {
    val sel = controller.selection ?: return
    val bounds = controller.orderedBounds() ?: return
    val stats = controller.summaryStats() ?: return
    val isMovingStart = controller.doc.comparePositions(sel.focus, sel.anchor) < 0
    val edgePos = if (isMovingStart) bounds.first else bounds.second
    val snippet = remember(edgePos, isMovingStart) {
        controller.boundaryPreviewSnippet(edgePos, isStart = isMovingStart, maxChars = 16)
    }

    Surface(
        shape = RoundedCornerShape(999.dp),
        color = Everforest.Bg1.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, Everforest.BoldGold.copy(alpha = 0.55f)),
        shadowElevation = 10.dp,
        modifier = modifier
            .widthIn(max = 336.dp)
            .testTag("mobile_selection_drag_preview"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (dragState.autoScrollDirection != 0) {
                Icon(
                    imageVector = if (dragState.autoScrollDirection > 0) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                    contentDescription = null,
                    tint = Everforest.BoldGold,
                    modifier = Modifier.size(13.5.dp),
                )
            }
            val prefix = when {
                dragState.autoScrollDirection > 0 -> "向上滚动选择"
                dragState.autoScrollDirection < 0 -> "向下滚动选择"
                dragState.role == MobileSelectionDragRole.START_HANDLE -> "开头"
                dragState.role == MobileSelectionDragRole.END_HANDLE -> "结尾"
                else -> "拖动选择"
            }
            Text(
                text = prefix,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = Everforest.BoldGold,
                maxLines = 1,
            )
            if (snippet.isNotEmpty()) {
                Text(
                    text = "「$snippet」",
                    fontSize = 11.5.sp,
                    color = Everforest.Fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            val countText = if (stats.spansMultipleMessages) {
                "${stats.messageCount} 条 · ${stats.charCount} 字"
            } else {
                "${stats.charCount} 字"
            }
            Text(
                text = countText,
                fontSize = 11.sp,
                color = Everforest.CommentGrey,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun MobileSelectionActionBar(
    controller: ConversationSelectionController,
    stats: SelectionSummaryStats?,
    onCopySmart: () -> Boolean,
    onCopyMarkdown: () -> Boolean,
    onSelectEntireMessage: (String) -> Unit,
    onSelectAllConversation: () -> Unit,
    onClear: () -> Unit,
    onForkBefore: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val primaryMsg = controller.primarySelectedMessage()
    val isEntirePrimaryMsgSelected = primaryMsg != null && controller.isEntireMessageSelected(primaryMsg.messageKey)
    val isEntireConversationSelected = controller.isEntireConversationSelected()
    val showMarkdownCopy = controller.selectionContainsAssistantMarkdown()
    val showSelectEntireMsg = primaryMsg != null && !isEntirePrimaryMsgSelected
    val showSelectAllConversation = stats != null && !showSelectEntireMsg &&
        !isEntireConversationSelected &&
        controller.selectableMessageCount > 1

    val summaryCaption = when {
        stats == null -> null
        stats.spansMultipleMessages -> "已选 ${stats.messageCount} 条对话 · ${stats.charCount} 字"
        isEntirePrimaryMsgSelected -> {
            val roleLabel = when (primaryMsg.role) {
                ConversationMessageRole.USER -> "整条消息"
                ConversationMessageRole.ASSISTANT -> "整条回复"
                ConversationMessageRole.NOTICE -> "整条提示"
                ConversationMessageRole.EXECUTION_STEPS -> "全部执行步骤"
                ConversationMessageRole.QUEUED_PROMPTS -> "全部排队消息"
            }
            "已选$roleLabel · ${stats.charCount} 字"
        }
        stats.hasOffScreenEndpoint -> "已选 ${stats.charCount} 字"
        else -> null
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = Everforest.Bg1,
        border = BorderStroke(1.dp, Everforest.Blue.copy(alpha = 0.55f)),
        shadowElevation = 12.dp,
        modifier = modifier
            .padding(horizontal = 12.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {}
            .testTag("mobile_selection_action_bar"),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (summaryCaption != null) {
                Text(
                    text = summaryCaption,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Everforest.CommentGrey,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("mobile_selection_summary"),
                )
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (stats != null) {
                    MobileSelectionBarButton(
                        icon = Icons.Rounded.ContentCopy, label = "复制", accent = true,
                        testTag = "mobile_selection_copy_btn", onClick = { if (onCopySmart()) onClear() },
                    )
                }
                if (onForkBefore != null) {
                    MobileSelectionBarButton(
                        icon = Icons.Rounded.AccountTree, label = "从这里开分支", accent = false,
                        testTag = "mobile_fork_message", onClick = onForkBefore,
                    )
                }

                if (showMarkdownCopy) {
                    MobileSelectionBarButton(
                        icon = Icons.Rounded.Code,
                        label = "Markdown",
                        accent = false,
                        testTag = "mobile_selection_copy_md_btn",
                        onClick = {
                            if (onCopyMarkdown()) {
                                onClear()
                            }
                        },
                    )
                }

                if (showSelectEntireMsg) {
                    val targetMsgKey = primaryMsg.messageKey
                    MobileSelectionBarButton(
                        icon = Icons.Rounded.SelectAll,
                        label = "全选本条",
                        accent = false,
                        testTag = "mobile_selection_select_msg_btn",
                        onClick = { onSelectEntireMessage(targetMsgKey) },
                    )
                } else if (showSelectAllConversation) {
                    MobileSelectionBarButton(
                        icon = Icons.Rounded.SelectAll,
                        label = "全选对话",
                        accent = false,
                        testTag = "mobile_selection_select_all_btn",
                        onClick = onSelectAllConversation,
                    )
                }

                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onClear)
                        .testTag("mobile_selection_clear_btn"),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "取消选择",
                        tint = Everforest.CommentGrey,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun MobileSelectionBarButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    accent: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val bg = if (accent) Everforest.Green.copy(alpha = 0.18f) else Everforest.Bg2.copy(alpha = 0.65f)
    val fg = if (accent) Everforest.Green else Everforest.BoldFg
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
            .testTag(testTag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = fg,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Medium,
            color = fg,
            maxLines = 1,
        )
    }
}
